package com.heifviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import android.view.Display
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.sqrt
import com.heifviewer.ui.viewer.FujiLuts

data class HeifInfo(
    val width: Int,
    val height: Int,
    val chroma: String,
    val bitDepth: Int,
    val colorSpace: String,
    val transfer: String,
    val fullRange: Boolean,
    /** 内嵌缩略图尺寸；预览态下 width/height 仍是原图尺寸，只是底图用的是缩略图 */
    val thumbW: Int = 0,
    val thumbH: Int = 0,
    /** 苹果那种"8bit 底图 + 增益图"的 HDR：transfer 看不出来，只有这个标记能说明有 HDR */
    val hasGainMap: Boolean = false
) {
    val summary: String
        get() = "$width × $height · $chroma ${bitDepth}bit · $colorSpace · $transfer"
}

class Decoded(
    val info: HeifInfo,
    val bitmap: Bitmap,
    val millis: Long,
    val hdr: Boolean = false,
    val preview: Boolean = false
) {
    val downscaled: Boolean get() = bitmap.width != info.width || bitmap.height != info.height
}

/**
 * 解码入口。主解码单线程串行（避免多张大图同时吃内存），
 * 预取和元数据用各自的线程池。
 */
object HeifLoader {
    /**
     * 增益图滤镜线性母版的合成峰值：给足够大的目标峰值让增益图满血展开（W=1）、
     * ToneCurve 恒等，不做屏幕余量打折，与 HLG 直通底图（内容峰值 4.926）同一口径。
     * 实际高光上限由增益图自身 ratioMax/capMax 决定。
     */
    const val FILTER_GAIN_PEAK = 64f

    class FilterGainLinear(val bitmap: Bitmap, val gamut: Int)

    /** 局部解码热路径日志开关：release 关闭，调试排查时再打开 */
    private const val REGION_DEBUG = false

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "heif-decode") }
    private val previewWorker = Executors.newFixedThreadPool(2) { r -> Thread(r, "heif-preview") }
    /** 1:1 局部解码自己一条线程：它是"用户正在等"的活，不能排在邻居预览后面 */
    private val regionWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "heif-region") }
    private val prefetchWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "heif-prefetch") }
    private val metaWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "heif-meta") }

    /**
     * 网格缩略图单独一条优先级队列（不与全尺寸 load 共用 worker）。
     *
     * 优先级 = 这张图离视口的行数距离：可见格是 0，越靠上/下离视口越远，优先级越大。
     * 单线程守护消费，永远先解屏幕上能看到的；屏外的靠后排队，图量大了也不会把
     * 可见格堵在队尾。同一 key 重复请求只提权、不重复入队。
     */
    private class ThumbTask(
        val context: Context,
        val key: String,
        val uri: Uri,
        val sizePx: Int,
        val wanted: (() -> Boolean)?,
        val onReady: (Bitmap?) -> Unit,
        var priority: Int,
        val seq: Int
    )

    private val thumbLock = Object()
    private val thumbQueue = java.util.PriorityQueue<ThumbTask>(
        Comparator { a, b ->
            val c = a.priority.compareTo(b.priority)
            if (c != 0) c else a.seq.compareTo(b.seq)
        }
    )
    private var thumbSeq = 0
    private var thumbWorkerStarted = false

    /**
     * 缩略图消费线程数：预览解码是纯 CPU 活（一张 1616×1080 的 10bit 4:2:2 约 30~120ms），
     * 多开几条才能真正并行。按核数给：8 核给 4 条，小机器至少 2 条。
     * 每条的峰值内存就是一张预览位图（1616×1080 ARGB ≈ 7MB）+ 缩到目标尺寸那一张，撑得住。
     */
    private val THUMB_WORKERS =
        (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

    /** 临时计时日志（THUMBTIME）：测完改回 false */
    private const val THUMB_DEBUG = false

    /** 捏合/滚动/回弹进行中：屏外（priority>0）的缩略图任务暂缓，线程让给可见格 */
    @Volatile
    var thumbBusy = false

    private fun ensureThumbWorker() {
        synchronized(thumbLock) {
            if (thumbWorkerStarted) return
            thumbWorkerStarted = true
            for (n in 1..THUMB_WORKERS) startThumbWorker()
        }
    }

    private fun startThumbWorker() {
        thumbWorkerNo++
        Thread({
            while (true) {
                    val task: ThumbTask
                    synchronized(thumbLock) {
                        // 繁忙时先找一个可见格（priority==0）；没有就整块等待，屏外任务留队
                        val head = if (thumbQueue.any { it.priority == 0 }) {
                            thumbQueue.first { it.priority == 0 }
                        } else {
                            thumbQueue.peek()
                        }
                        if (head == null || (thumbBusy && head.priority > 0)) {
                            thumbLock.wait()
                            continue
                        }
                        task = head
                        thumbQueue.remove(head)
                    }
                    runThumbTask(task)
                }
            }, "heif-thumb-$thumbWorkerNo").start()
    }

    private var thumbWorkerNo = 0

    /** 全尺寸解码的最新请求号：见 load()，用来丢掉被翻页顶掉的排队任务 */
    private val loadTicket = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 局部补丁的最新请求号。
     *
     * regionWorker 是单线程：手指一路平推时，一次补丁要解 6 个 3520×1600 图块（1~2 秒），
     * 队列里堆三个就等于"排到我的时候我早就不要了"，还白占 CPU 让动画掉帧。
     * 开跑前对一次号，不是最新的直接作废 —— 永远只做最后要的那一块。
     */
    private val regionTicket = java.util.concurrent.atomic.AtomicInteger(0)

    /** load 的回调里用这个字符串表示"被更新的请求顶掉了，不是失败" */
    const val SUPERSEDED = "superseded"
    /**
     * 缩略图内存缓存。两列大格子一屏就要 8~10 张 1500px 的图（每张约 9MB），
     * 72MB 会在边缘反复抖，提到 120MB；byte-based LRU，小档位多了也挤不掉。
     */
    private val memCache = object : LruCache<String, Bitmap>(192 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * 内嵌预览位图。翻页时反复重建页面，如果每次都重新解一遍缩略图，
     * 快速连扫就会不停排队、页面一直停在网格小图上（看着就是"糊"）。
     */
    private val previewCache = object : LruCache<String, Decoded>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Decoded): Int = value.bitmap.byteCount
    }

    /**
     * 主显示用的整图（按屏幕所需尺寸解），按字节上限，比"1 张"宽松、比"全存"安全。
     *
     * 从 96MB 收到 64MB：查看器窗口里同时活着 3 页，HDR 的 F16 整图一张就是 20~25MB，
     * 96MB 加上三页纹理足够把显存顶到极限；显存耗尽时进程是被驱动直接杀的、没有栈。
     * 64MB 刚好够"当前页 + 左右各一页"的水位，退出后再回来仍能命中。
     */
    private val fullCache = object : LruCache<String, Decoded>(64 * 1024 * 1024) {
        // 增益图是挂在大图外面的另一张位图（1920×1080 ≈ 8MB），以前完全没计入，
        // 三页就是 24MB 的隐形占用 —— 只算主图会低估 1/3，水位数着够、实际早就顶到上限。
        override fun sizeOf(key: String, value: Decoded): Int {
            val g = runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    val c = value.bitmap.gainmap?.gainmapContents
                    if (c != null && !c.isRecycled) c.byteCount else 0
                } else 0
            }.getOrDefault(0)
            return value.bitmap.byteCount + g
        }
        // 淘汰时故意不 recycle：图可能正被某个 PhotoSurface 画着，回收会崩。
        // 只是不再持有引用，交给 GC。
    }

    fun cachedPreview(uri: Uri): Decoded? = previewCache.get(uri.toString())

    /**
     * HDR/SDR 切换、或者内存吃紧时整批丢弃（解出来的色彩空间已经不一样了，绝不能复用）。
     *
     * [gainMapOnly] 为 true 时只丢"真的带增益图"的那些：对普通 SDR 照片，HDR 和 SDR
     * 解出来的像素一模一样，切一次药丸就把三页全清掉重解，纯属白等。
     */
    // 每个 Decoded 像素值是否依赖 HDR/SDR 模式：增益图、HLG/PQ 直出、以及
    // 已经合成过增益图的 Adaptive HDR 都要随模式切换丢弃重解。
    // 只看 hasGainMap 会漏掉索尼 HIF（HLG、无增益图）——切药丸不生效的根因。
    private fun Decoded.dependsOnHdr(): Boolean {
        if (info.hasGainMap) return true
        val t = info.transfer
        return t == "HLG" || t == "PQ" || t.contains("HDR", ignoreCase = true)
    }

    /** 清缓存代数：每次清缓存 +1，用于拦住在途的旧模式解码结果回写/回调 */
    @Volatile
    private var cacheGen = 0L

    // HDR/SDR 成对缓存：当前页在显示一种模式时，后台把另一种模式也渲染好。
    // 切换按钮直接换位图，不再重新解码/重跑色调映射；同一份图块原始平面。
    private val companionLock = Object()
    private var companionKey: String? = null
    private var companionDecoded: Decoded? = null
    private var companionToken = 0L
    private val companionWorker =
        Executors.newSingleThreadExecutor { r -> Thread(r, "heif-companion") }

    private fun companionKeyOf(uri: Uri, maxDim: Int, hdr: Boolean): String =
        "${uri}|$maxDim|${if (hdr) "H" else "S"}"

    fun dropCompanion() {
        synchronized(companionLock) {
            companionToken++
            companionKey = null
            companionDecoded = null
        }
    }

    /** 取出当前已备好的另一模式位图（取走即清空，随后由新的 current 页再备下一张） */
    fun takeCompanion(uri: Uri, maxDim: Int, hdr: Boolean): Decoded? {
        val key = companionKeyOf(uri, maxDim, hdr)
        synchronized(companionLock) {
            val d = companionDecoded
            if (companionKey == key && d != null && d.hdr == hdr && !d.bitmap.isRecycled) {
                companionToken++
                companionKey = null
                companionDecoded = null
                return d
            }
        }
        return null
    }

    fun hasCompanion(uri: Uri, maxDim: Int, hdr: Boolean): Boolean {
        val key = companionKeyOf(uri, maxDim, hdr)
        synchronized(companionLock) {
            return companionKey == key && companionDecoded?.bitmap?.isRecycled == false
        }
    }

    /** 只看不取：编辑页需要 HDR 底图时直接借用已备好的另一模式，不破坏查看器的换档缓存 */
    fun peekCompanion(uri: Uri, maxDim: Int, hdr: Boolean): Decoded? {
        val key = companionKeyOf(uri, maxDim, hdr)
        synchronized(companionLock) {
            val d = companionDecoded
            if (companionKey == key && d != null && d.hdr == hdr && !d.bitmap.isRecycled) return d
        }
        return null
    }

    /**
     * 后台准备另一种模式的同尺寸位图。只对 HLG/PQ（需要现场色调映射的格式）有意义；
     * Apple / DJI 的增益图格式由平台直接给 SDR 底图，不走这条。
     */
    fun prepareCompanion(context: Context, uri: Uri, maxDim: Int, hdr: Boolean) {
        if (maxDim <= 0) return
        // HLG/PQ 需要现场色调映射；Apple HEIC / Ultra HDR JPEG 现在查看器都是
        // 「平台 SDR 底图 + 挂 Gainmap」，另一种模式只需再解一张同尺寸底图，
        // 提前备好后药丸切换直接换位图（与 HLG/PQ 同一套成对缓存）。
        val hdrTransfer = runCatching { isHdrTransfer(context, uri) }.getOrDefault(false)
        val gainMapHdr = !hdrTransfer &&
            runCatching { isGainMapHdr(context, uri) }.getOrDefault(false)
        if (!hdrTransfer && !gainMapHdr) return
        val key = companionKeyOf(uri, maxDim, hdr)
        val token: Long
        synchronized(companionLock) {
            val d = companionDecoded
            if (companionKey == key && d != null && !d.bitmap.isRecycled) return
            token = ++companionToken
        }
        val gen = cacheGen
        val app = context.applicationContext
        companionWorker.execute {
            val d = runCatching { decode(app, uri, maxDim, hdr) }.getOrNull() ?: return@execute
            synchronized(companionLock) {
                if (token != companionToken || gen != cacheGen) return@execute
                companionKey = key
                companionDecoded = d
            }
        }
    }

    fun clearImageCaches(gainMapOnly: Boolean = false) {
        cacheGen++
        if (!gainMapOnly) {
            dropCompanion()
            dropHeicFullCache()
            previewCache.evictAll()
            fullCache.evictAll()
            return
        }
        for ((k, v) in fullCache.snapshot()) if (v?.dependsOnHdr() == true) fullCache.remove(k)
        for ((k, v) in previewCache.snapshot()) if (v?.dependsOnHdr() == true) previewCache.remove(k)
    }

    /** 进程内存吃紧时回收查看器级别的位图缓存；缩略图缓存在后台保留，回桌面再进网格不闪 */
    fun trimMemory(level: Int) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            cacheGen++
            dropHeicFullCache()
            previewCache.evictAll()
            fullCache.evictAll()
        }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            memCache.evictAll()
        }
    }

    /**
     * 另存原分辨率副本前主动腾内存：输出位图 7008×4672 本身就要 131MB，
     * 再加上增益图/条带缓冲，低内存机型容易在 compress 前触发 OOM。
     * 这里先放掉预览/整图缓存，并把缩略图 LRU 压到 48MB；查看器当前正在画的位图
     * 仍由 PhotoSurface 自己持有，不受影响，回到网格时按需重解即可。
     */
    fun prepareForExport() {
        dropCompanion()
        dropHeicFullCache()
        previewCache.evictAll()
        fullCache.evictAll()
        memCache.trimToSize(48 * 1024 * 1024)
        // 提示 VM 尽早回收刚被淘汰的位图，避免 131MB 输出分配时再被 GC 卡住
        System.gc()
    }

    fun cachedFull(uri: Uri): Decoded? = fullCache.get(uri.toString())

    fun putFull(uri: Uri, d: Decoded) {
        if (!d.preview) fullCache.put(uri.toString(), d)
    }

    /**
     * 预取"翻过去就要看"的那一页。走独立线程，不会把当前页的解码挤到后面。
     * 命中缓存直接回调，等于只剩一次主线程 post。
     */
    fun prefetchFull(context: Context, uri: Uri, maxDim: Int, hdr: Boolean,
                     onDone: ((Decoded?) -> Unit)? = null) {
        fullCache.get(uri.toString())?.let { d ->
            if (onDone != null) main.post { onDone(d) }
            return
        }
        if (prefetchPaused) {
            if (onDone != null) main.post { onDone(null) }
            return
        }
        // 和当前页的 load() 共用一份"在途"表：手指滑过去时 upgrade() 再要同一张，
        // 挂在已经开跑的那次解码上等结果，不再开第二条线程把整张 8K 再解一遍。
        enqueueFull(context, uri, maxDim, hdr, isLoad = false, executor = prefetchWorker) { d, _ ->
            if (onDone != null) onDone(d)
        }
    }

    /** 同一张图同时在解的时候，后来的请求挂在这里等结果（key = uri） */
    private class FullJob(val uri: String) {
        val waiters = ArrayList<(Decoded?, String?) -> Unit>()
    }

    private val fullJobs = HashMap<String, FullJob>()

    private fun enqueueFull(context: Context, uri: Uri, maxDim: Int, hdr: Boolean,
                            isLoad: Boolean, executor: java.util.concurrent.Executor,
                            cb: (Decoded?, String?) -> Unit) {
        val k = uri.toString()
        // 在途表按 uri + 模式分桶：HDR 切换后旧模式还在解的那次不能把新请求挂上去等错像素
        val jobKey = k + (if (hdr) "|H" else "|S")
        fullCache.get(k)?.let { d -> main.post { cb(d, null) }; return }
        val fresh = FullJob(jobKey)
        var starter = false
        synchronized(fullJobs) {
            val prev = fullJobs[jobKey]
            if (prev == null) {
                fullJobs[jobKey] = fresh
                starter = true
            } else {
                prev.waiters.add(cb)
            }
        }
        if (!starter) return
        fresh.waiters.add(cb)
        val ticket = if (isLoad) loadTicket.incrementAndGet() else -1
        val gen = cacheGen
        executor.execute {
            if (isLoad && ticket != loadTicket.get()) {
                finishFull(jobKey, null, SUPERSEDED)
                return@execute
            }
            var decoded: Decoded? = null
            var error: String? = null
            try {
                decoded = decode(context, uri, maxDim, hdr)
            } catch (t: Throwable) {
                error = t.message ?: t.toString()
            }
            val d = decoded
            val e = error
            if (gen != cacheGen) {
                // 解到一半用户切了 HDR/SDR：这份旧模式的像素作废，不回写、不回调
                finishFull(jobKey, null, SUPERSEDED)
                return@execute
            }
            if (d != null) fullCache.put(k, d)
            finishFull(jobKey, d, e)
        }
    }

    private fun finishFull(k: String, d: Decoded?, e: String?) {
        val cbs: List<(Decoded?, String?) -> Unit>
        synchronized(fullJobs) {
            cbs = fullJobs.remove(k)?.waiters ?: emptyList()
        }
        for (cb in cbs) main.post { cb(d, e) }
    }

    /** 手势进行中时暂停预取：解码是纯 CPU 活，抢核心就会掉帧 */
    @Volatile
    var prefetchPaused = false

    /**
     * 屏幕的 HDR 余量，单位是"多少个 203nit 参考白"（1.0 = SDR 白）。
     *
     * 203nit 是 BT.2408 的图形白，也是 HLG 内容的参考白；HLG 标称峰值
     * 1000nit 换算过来就是 4.93。本机这块屏 SurfaceFlinger 给的余量是
     * 5 倍（desiredHdrSdrRatio=5），所以 HDR 基本可以"原样还原"，
     * 只留 7% 余量给顶端软肩，避免被硬截断。
     */
    @Volatile
    private var cachedPeak = 0f

    fun hdrPeak(context: Context): Float {
        cachedPeak.takeIf { it > 0f }?.let { return it }
        val nits = runCatching {
            val dm = context.getSystemService(DisplayManager::class.java)
            dm?.getDisplay(Display.DEFAULT_DISPLAY)?.hdrCapabilities?.desiredMaxLuminance ?: 0f
        }.getOrDefault(0f)
        val peak = if (nits > 250f) (min(nits, 1000f) / 203f) * 0.93f else 4.6f
        val v = peak.coerceIn(1.8f, 4.7f)
        cachedPeak = v
        return v
    }

    /** 面板上显示的"≈多少 nit" */
    fun peakNits(peak: Float): Int = (peak * 203f * 0.93f).toInt()

    /**
     * @param maxDim 长边上限，<= 0 表示原始尺寸
     * @param hdr 为 true 时解成 RGBA_F16 线性扩展 sRGB，交给系统做 HDR 显示
     */
    /**
     * 打开一个 HEIF。file:// 直接用 ParcelFileDescriptor.open ——
     * 网格里列出来的条目来自 File 遍历（见 MainActivity.enumerate），不是 SAF 文档。
     */
    // 容器 probe 结果缓存：同一次查看里 decode / preview / region / 尺寸查询
    // 会对同一个 URI 反复打开文件解析 ISO-BMFF 盒子和 hvcC。file:// 的 key 带上
    // 长度 + mtime，测试时覆盖写同名文件也能立刻失效。
    private val probeCache = object : LinkedHashMap<String, IntArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IntArray>?): Boolean =
            size > 64
    }

    private fun probeKey(uri: Uri): String {
        if (uri.scheme == "file") {
            val f = uri.path?.let { File(it) }
            if (f != null) return "${uri}|${f.length()}|${f.lastModified()}"
        }
        return uri.toString()
    }

    fun probeOf(context: Context, uri: Uri): IntArray? {
        val key = probeKey(uri)
        synchronized(probeCache) { probeCache[key]?.let { return it } }
        val pfd = openFd(context, uri) ?: return null
        val raw = pfd.use { fd -> HeifNative.probe(fd.fd) }
        if (raw != null) synchronized(probeCache) { probeCache[key] = raw }
        return raw
    }

    fun openFd(context: Context, uri: Uri): ParcelFileDescriptor? =
        if (uri.scheme == "file") {
            val f = uri.path?.let { File(it) }
            if (f == null) null
            else runCatching {
                ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            }.getOrNull()
        } else {
            context.contentResolver.openFileDescriptor(uri, "r")
        }

    /**
     * 所有解码路径共用的容器信息构造：正立尺寸、像素格式、位深、色彩、transfer。
     * 只此一处 —— 之前预览和全图各拼一遍 HeifInfo，预览那版还把 width 误填成缩略图尺寸，
     * 导致高清补丁按错的坐标系换算、取到原图左上角一小块。同类口径不能再有两份。
     */
    private fun infoOf(raw: IntArray, thumbW: Int = 0, thumbH: Int = 0): HeifInfo {
        val srcW = raw[0]
        val srcH = raw[1]
        val rot = if (raw.size > 8) raw[8] else 0
        val swap = rot % 2 == 1
        val pixFmt = HeifNative.pixFmtName(raw[2])
        return HeifInfo(
            width = if (swap) srcH else srcW,
            height = if (swap) srcW else srcH,
            chroma = chromaOf(pixFmt),
            bitDepth = bitDepthOf(pixFmt, raw[7]),
            colorSpace = colorSpaceName(raw[4]),
            transfer = transferName(raw[5]),
            fullRange = raw[6] == 1,
            thumbW = if (swap) thumbH else thumbW,
            thumbH = if (swap) thumbW else thumbH
        )
    }

    fun decode(context: Context, uri: Uri, maxDim: Int, hdr: Boolean = false): Decoded {
        // JPEG（含 Ultra HDR）走平台解码，HEIF 那条 native 线一点不动
        if (JpegImage.isJpeg(context, uri)) {
            return JpegImage.decode(context, uri, maxDim, hdr, hdrPeak(context))
        }
        val pfd = openFd(context, uri)
            ?: throw IllegalStateException("打不开文件")

        pfd.use { fd ->
            val start = System.currentTimeMillis()
            val raw = probeOf(context, uri)
            // 手机直出的 8bit SDR .heic 走平台解码器（见 usePlatformCodec 的实测依据）。
            // 这里不看 hdr：8bit 的 HEIC 本来就没有 HDR 信息，以前一开 HDR 药丸就掉回原生管线，
            // 预览是容器里那张 2016 的图、还被塞进 HLG 曲线 —— 用户看到的就是"解析错误"。
            if (usePlatformCodec(context, raw, uri)) {
                val fast = platformDecode(context, uri, maxDim)
                if (fast != null) {
                    // 容器探不通（probe 失败）时不报错：平台解出来了就按它的尺寸现拼一份信息
                    val base = if (raw != null) infoOf(raw) else platformInfo(fast, uri)
                    val gp = AppleGain.params(context, uri)
                    val info = if (gp != null) base.copy(transfer = "Adaptive HDR", hasGainMap = true) else base
                    if (hdr && gp != null) {
                        JpegImage.syncDisplayHdr(context)
                        // GPU 实时合成：底图挂平台 Gainmap，HWUI/Skia 绘制时按屏幕 headroom 合成 HDR，
                        // 不再在 CPU 产出整张 RGBA_F16。失败/低版本回退原 CPU 合成。
                        if (AppleHdrGpu.attach(context, uri, fast, gp, raw)) {
                            return Decoded(info, fast, System.currentTimeMillis() - start, true)
                        }
                        val g = if (raw != null) AppleGain.oriented(
                            context, uri, gp,
                            if (raw.size > 8) raw[8] else 0,
                            if (raw.size > 9) raw[9] else 0
                        ) else AppleGain.gainBitmap(context, uri, gp)
                        val merged = if (g != null) JpegImage.composeApple(fast, g, gp, hdrPeak(context)) else null
                        if (merged != null) {
                            fast.recycle()
                            return Decoded(info, merged, System.currentTimeMillis() - start, true)
                        }
                    }
                    return Decoded(info, fast, System.currentTimeMillis() - start, false)
                }
            }
            if (raw == null) throw IllegalStateException(HeifNative.lastError().ifEmpty { "解析 HEIF 失败" })

            val srcW = raw[0]
            val srcH = raw[1]
            val rot = if (raw.size > 8) raw[8] else 0
            val mirror = if (raw.size > 9) raw[9] else 0
            val info = infoOf(raw)
            // 富士 X-T5 等机内直出的 HIF 是 sRGB（transfer=SDR），不是 HLG/PQ。
            // 之前只要页面开着 HDR 就把它送进 HDR 解码器，被 native 拒绝后整图失败，只剩缩略图。
            val hdrDecode = hdr && (info.transfer == "HLG" || info.transfer == "PQ")

            var (tw, th) = scaleTo(srcW, srcH, maxDim)
            // 像素上限：再大只是拿内存换心理安慰（61MP 全尺寸 ARGB_8888 要 244MB）
            val maxPixels = if (hdrDecode) 14_000_000.0 else 40_000_000.0
            val pixels = tw.toDouble() * th.toDouble()
            if (pixels > maxPixels) {
                val s = sqrt(maxPixels / pixels)
                tw = maxOf(1, (tw * s).toInt())
                th = maxOf(1, (th * s).toInt())
            }

            val bitmap = if (hdrDecode) {
                // 必须是 LINEAR_EXTENDED_SRGB：EXTENDED_SRGB 的传递函数是 sRGB 伽马，
                // 把线性光写进去会被当成编码值再解码一次，暗部死黑、高光爆掉。
                Bitmap.createBitmap(
                    tw, th, Bitmap.Config.RGBA_F16, true,
                    ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)
                )
            } else {
                Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            }

            val ret = if (hdrDecode) {
                HeifNative.decodeToBitmapHdr(fd.fd, bitmap, hdrPeak(context), false)
            } else {
                HeifNative.decodeToBitmap(fd.fd, bitmap)
            }
            val cost = System.currentTimeMillis() - start
            if (ret != 0) {
                bitmap.recycle()
                throw IllegalStateException(HeifNative.lastError().ifEmpty { "解码失败（$ret）" })
            }
            val upright = if (rot != 0 || mirror != 0) applyIrot(bitmap, rot, mirror) else bitmap
            return Decoded(info, upright, cost, hdrDecode)
        }
    }

    /** 解内嵌缩略图，几十毫秒就能出来，先顶上再换全尺寸 */
    private val gainGamutCache = HashMap<String, Int>()
    private val gainScaleCache = HashMap<String, Float>()

    /** 增益图 HDR 线性母版的曝光归一化系数（预览解码时算好并缓存，补丁/另存复用） */
    fun gainNormScale(context: Context, uri: Uri): Float {
        synchronized(gainScaleCache) { gainScaleCache[uri.toString()]?.let { return it } }
        return 1f
    }

    /** 增益图 HDR 的底图原色种类（sRGB / Display P3），决定线性母版进 LUT 前用的转换矩阵 */
    fun gainMapGamut(context: Context, uri: Uri): Int {
        val key = uri.toString()
        synchronized(gainGamutCache) { gainGamutCache[key]?.let { return it } }
        val k = if (JpegImage.isJpeg(context, uri)) {
            val c = JpegImage.head(context, uri)?.color ?: ""
            if (c.contains("P3", ignoreCase = true)) FujiLuts.GAMUT_P3 else FujiLuts.GAMUT_709
        } else {
            val b = platformDecode(context, uri, 64)
            val kk = if (b != null) {
                val g = FujiLuts.gamutKindOf(b)
                if (!b.isRecycled) b.recycle()
                if (g < 0) FujiLuts.GAMUT_709 else g
            } else FujiLuts.GAMUT_P3
            kk
        }
        synchronized(gainGamutCache) { gainGamutCache[key] = k }
        return k
    }

    /** Apple HEIC 的增益图参数 + 已转正增益图（只在滤镜线性母版 / 另存里用） */
    fun appleGainOriented(context: Context, uri: Uri): Pair<AppleGain.Params, Bitmap>? {
        val gp = AppleGain.params(context, uri) ?: return null
        val raw = probeOf(context, uri)
        val g = if (raw != null) AppleGain.oriented(
            context, uri, gp,
            if (raw.size > 8) raw[8] else 0,
            if (raw.size > 9) raw[9] else 0
        ) else AppleGain.gainBitmap(context, uri, gp)
        return if (g != null) gp to g else null
    }

    /** Ultra HDR JPG 满血显示倍率（displayRatioForFullHdr，线性倍数）；拿不到就按 1 处理 */
    fun jpegGainFullPeak(context: Context, uri: Uri): Float {
        return runCatching { JpegImage.gainFullPeak(context, uri) }.getOrDefault(1f).coerceAtLeast(1f)
    }

    /**
     * 增益图 HDR 的滤镜线性母版（预览 / 缩略图用）：
     * - Ultra HDR JPG：JpegImage 以满血增益合成 RGBA_F16 线性（sRGB/P3 原色保留在值里）；
     * - Apple HEIC：平台 SDR 底图 + oriented 增益图 → composeApple 满血 → RGBA_F16 线性。
     * 调用方需按返回的 [FilterGainLinear.gamut] 做 →F-Gamut 矩阵，再直接编 F-Log2 进 LUT。
     */
    fun decodeFilterGainLinear(context: Context, uri: Uri, maxDim: Int = 1600,
                               cancelled: () -> Boolean = { false }): FilterGainLinear? {
        if (cancelled()) return null
        if (JpegImage.isJpeg(context, uri)) {
            if (JpegImage.head(context, uri)?.gainMap != true) return null
            // 优先走自带的 Ultra HDR 解析（MPF + 增益图 XMP + 强制 F16 合成）：
            // 不依赖 Android 14 平台 Gainmap API，也不受 sdrTonemap 把输出压回 8bit 的影响。
            var bmp: Bitmap? = runCatching {
                JpegImage.decodeUltraHdrLinear(context, uri, maxDim, FILTER_GAIN_PEAK)
            }.getOrNull()
            if (bmp == null) {
                val d = runCatching {
                    JpegImage.decode(context, uri, maxDim, hdr = true, peak = FILTER_GAIN_PEAK)
                }.getOrNull()
                bmp = d?.bitmap
            }
            if (bmp == null || cancelled()) {
                bmp?.takeIf { !it.isRecycled }?.recycle()
                return null
            }
            if (bmp.config != Bitmap.Config.RGBA_F16) {
                if (!bmp.isRecycled) bmp.recycle()
                return null
            }
            android.util.Log.d("JpegPhase", "gainLinear f16=${bmp.width}x${bmp.height}")
            // 增益图滤镜的线性母版：SDR 底图做骨架，高光只叠加增益图 > SDR 白 的部分。
            // 不再用整图均值系数（那会把暗部一起乘小 —— DJI 实测 norm≈0.51，死黑 +10.9%）。
            val gamut0 = gainMapGamut(context, uri)
            if (cancelled()) {
                if (!bmp.isRecycled) bmp.recycle()
                return null
            }
            val sdrBase = runCatching { decodeFilterSdrBase(context, uri, maxDim) }.getOrNull()
            if (sdrBase != null) {
                if (cancelled()) {
                    if (!sdrBase.isRecycled) sdrBase.recycle()
                    if (!bmp.isRecycled) bmp.recycle()
                    return null
                }
                val anchored = runCatching {
                    JpegImage.anchorGainScene(sdrBase, bmp, gamut0 == FujiLuts.GAMUT_P3)
                }.getOrNull()
                if (!sdrBase.isRecycled) sdrBase.recycle()
                if (anchored != null) {
                    if (!bmp.isRecycled) bmp.recycle()
                    synchronized(gainScaleCache) { gainScaleCache[uri.toString()] = 0f }
                    return FilterGainLinear(anchored, gamut0)
                }
            }
            // 锚定失败：不再退回旧的整图均值缩放 + knee 口径，直接返回 null，
            // 由调用方统一退回同源 SDR 底图（预览/另存/补丁口径一致，不出现突然偏色）。
            if (!bmp.isRecycled) bmp.recycle()
            synchronized(gainScaleCache) { gainScaleCache[uri.toString()] = 0f }
            return null
        }
        if (isHeicUri(context, uri)) {
            val pg = appleGainOriented(context, uri) ?: return null
            if (cancelled()) {
                pg.second.takeIf { !it.isRecycled }?.recycle()
                return null
            }
            val base = platformDecode(context, uri, maxDim)
            if (base == null || cancelled()) {
                base?.takeIf { !it.isRecycled }?.recycle()
                pg.second.takeIf { !it.isRecycled }?.recycle()
                return null
            }
            val kind = FujiLuts.gamutKindOf(base)
            if (kind < 0) {
                if (!base.isRecycled) base.recycle()
                pg.second.takeIf { !it.isRecycled }?.recycle()
                return null
            }
            val pp = pg.first
            val pk = FILTER_GAIN_PEAK
            val merged = JpegImage.composeApple(base, pg.second, pp, pk)
            if (merged == null) {
                if (!base.isRecycled) base.recycle()
                pg.second.takeIf { !it.isRecycled }?.recycle()
                return null
            }
            if (cancelled()) {
                if (!base.isRecycled) base.recycle()
                if (!merged.isRecycled) merged.recycle()
                return null
            }
            // 与 Ultra HDR JPG 同一口径：SDR 底图锚定 + 只叠增益图高于 SDR 白的高光层，
            // 不做整图均值缩放/knee，否则高光会被再放大一档，颜色发白发硬。
            val anchored = runCatching {
                JpegImage.anchorGainScene(base, merged, kind == FujiLuts.GAMUT_P3, 1f)
            }.getOrNull()
            if (anchored != null) {
                if (!base.isRecycled) base.recycle()
                if (!merged.isRecycled) merged.recycle()
                synchronized(gainGamutCache) { gainGamutCache[uri.toString()] = kind }
                synchronized(gainScaleCache) { gainScaleCache[uri.toString()] = 0f }
                return FilterGainLinear(anchored, kind)
            }
            // 锚定失败：与 JPEG 一致，返回 null 让调用方退回 SDR 底图，不再做整图均值缩放
            if (!base.isRecycled) base.recycle()
            if (!merged.isRecycled) merged.recycle()
            synchronized(gainGamutCache) { gainGamutCache[uri.toString()] = kind }
            synchronized(gainScaleCache) { gainScaleCache[uri.toString()] = 0f }
            return null
        }
        return null
    }

    /**
     * 带增益图的 HDR（Ultra HDR JPEG / Apple Adaptive HDR HEIC）：主图是 SDR 底图 + 独立增益图。
     * 这类图不是 HLG/PQ 直通格式，但也不能把显示用的 HDR 合成 F16 当成 SDR 滤镜底图。
     */
    fun isGainMapHdr(context: Context, uri: Uri): Boolean {
        if (JpegImage.isJpeg(context, uri)) {
            return JpegImage.head(context, uri)?.gainMap == true
        }
        if (isHeicUri(context, uri)) {
            return runCatching { AppleGain.params(context, uri) != null }.getOrDefault(false)
        }
        return false
    }

    /**
     * 滤镜编辑用的 SDR 底图（与 1:1 补丁、另存副本同源同色域）：
     * - JPEG / Ultra HDR：平台解出的主图 SDR 底图（不带增益图）；
     * - Apple HEIC：平台解出的 SDR 底图（P3 / sRGB 跟随源图，不叠增益图）；
     * - 其它 HEIF：普通 SDR 解码。
     * 增益图只负责 HDR 显示的额外亮度，LUT 滤镜最终输出 8bit SDR，三者必须从同一张 SDR 底图出发。
     */
    fun decodeFilterSdrBase(context: Context, uri: Uri, maxDim: Int = 1600): Bitmap? {
        if (JpegImage.isJpeg(context, uri)) {
            return runCatching {
                val d = JpegImage.decode(context, uri, maxDim, hdr = false, peak = 1f)
                d.bitmap
            }.getOrNull()
        }
        if (isHeicUri(context, uri) && usePlatformCodec(context, probeOf(context, uri), uri)) {
            return platformDecode(context, uri, maxDim)
        }
        return runCatching { decode(context, uri, maxDim, hdr = false).bitmap }.getOrNull()
    }

    /** 滤镜直通底图只对 HLG / PQ（HDR transfer）有意义；SDR JPG/HEIC 仍走显示底图 */
    fun isHdrTransfer(context: Context, uri: Uri): Boolean {
        val raw = probeOf(context, uri) ?: return false
        val t = transferName(raw[5])
        return t == "HLG" || t == "PQ"
    }

    /** 滤镜直通管线用的内容峰值倍率（HLG 4.926 / PQ 49.26）：解线性原图时必须用内容峰值而不是屏幕峰值，
     *  否则 native ToneCurve 会把 1.0 以上的高光再压一次，预览和另存也会不一致。 */
    fun filterLinearPeak(context: Context, uri: Uri): Float {
        val raw = probeOf(context, uri) ?: return 4.926f
        return if (raw.size > 5 && raw[5] == 16) 49.26f else 4.926f
    }

    /**
     * 滤镜底图（直通管线）：把 HLG/PQ 原始像素解成 RGBA_F16 线性 F-Gamut（BT.2020 原色），
     * 1.0 = 203nit，高光保留到 1000nit（4.926），不经 SDR 色调映射、不量化成 8bit，
     * 也不先折 BT.709 裁掉广色域（native 直接输出 F-Gamut，与官方 F-Log2 LUT 同原色）。
     * peak 直接给内容峰值（HLG 4.926 / PQ 49.26），曲线在 anchor=1.0、
     * dstPeak=srcPeak 时是恒等映射 —— 拿到的就是原始线性光。
     * 优先用内嵌预览（1620×1080，几十毫秒），没有预览才解整图缩到 [maxDim]。
     * 返回的位图是容器方向的原始排布，调用方需要按 probe 的 irot/mirror 处理（看 [orientF16]）。
     */
    fun decodeFilterLinear(context: Context, uri: Uri, maxDim: Int = 1600,
                           preferPreview: Boolean = true, orient: Boolean = true): Bitmap? {
        val pfd = openFd(context, uri) ?: return null
        pfd.use { fd ->
            val raw = probeOf(context, uri) ?: return null
            val srcW = raw[0]
            val srcH = raw[1]
            val rot = if (raw.size > 8) raw[8] else 0
            val mirror = if (raw.size > 9) raw[9] else 0
            val cs = ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)
            val pw = if (raw.size > 11) raw[10] else 0
            val ph = if (raw.size > 11) raw[11] else 0
            val peak = if (raw.size > 5 && raw[5] == 16) 49.26f else 4.926f
            // 内嵌预览：分辨率对滤镜预览（1600）已经够用，速度比整图快一个数量级
            if (preferPreview && pw > 0 && ph > 0) {
                val s = min(1f, maxDim.toFloat() / maxOf(pw, ph))
                val tw = maxOf(1, (pw * s + 0.5f).toInt())
                val th = maxOf(1, (ph * s + 0.5f).toInt())
                val b = runCatching { Bitmap.createBitmap(tw, th, Bitmap.Config.RGBA_F16, false, cs) }.getOrNull()
                if (b != null) {
                    val ret = HeifNative.decodePreviewHdr(fd.fd, b, peak, true)
                    if (ret == 0) return orientF16(b, rot, mirror)
                    b.recycle()
                }
            }
            val s = min(1f, maxDim.toFloat() / maxOf(srcW, srcH))
            val tw = maxOf(1, (srcW * s + 0.5f).toInt())
            val th = maxOf(1, (srcH * s + 0.5f).toInt())
            val b = runCatching { Bitmap.createBitmap(tw, th, Bitmap.Config.RGBA_F16, false, cs) }.getOrNull()
                ?: return null
            val ret = HeifNative.decodeToBitmapHdr(fd.fd, b, peak, true)
            if (ret != 0) {
                b.recycle()
                return null
            }
            return if (orient) orientF16(b, rot, mirror) else b
        }
    }

    /** 容器方向 [irot, mirror]：整图 HDR 导出时把方向换算并进条带处理，不再生成第二张整图 F16 */
    fun orientationOf(context: Context, uri: Uri): IntArray {
        val raw = runCatching { probeOf(context, uri) }.getOrNull()
        val rot = if (raw != null && raw.size > 8) raw[8] else 0
        val mirror = if (raw != null && raw.size > 9) raw[9] else 0
        return intArrayOf(rot, mirror)
    }

    /**
     * RGBA_F16 位图的 irot/mirror 重排。不用 Bitmap.createBitmap(matrix)：
     * 那条路走 Canvas 会做色彩管理，线性浮点像素会被转成 sRGB 8bit，滤镜底图就废了。
     */
    private fun orientF16(src: Bitmap, rot: Int, mirror: Int): Bitmap {
        if (rot == 0 && mirror == 0) return src
        val w = src.width
        val h = src.height
        val buf = ByteBuffer.allocateDirect(w * h * 8).order(ByteOrder.nativeOrder())
        src.copyPixelsToBuffer(buf)
        buf.rewind()
        val sp = ShortArray(w * h * 4)
        buf.asShortBuffer().get(sp)
        val swap = rot % 2 == 1
        val dw = if (swap) h else w
        val dh = if (swap) w else h
        val dp = ShortArray(dw * dh * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val mx = if (mirror == 1) w - 1 - x else x
                val my = y
                val dx: Int; val dy: Int
                when (rot) {
                    1 -> { dx = my; dy = w - 1 - mx }
                    2 -> { dx = w - 1 - mx; dy = h - 1 - my }
                    3 -> { dx = h - 1 - my; dy = mx }
                    else -> { dx = mx; dy = my }
                }
                val si = (y * w + x) * 4
                val di = (dy * dw + dx) * 4
                dp[di] = sp[si]; dp[di + 1] = sp[si + 1]; dp[di + 2] = sp[si + 2]; dp[di + 3] = sp[si + 3]
            }
        }
        val cs = ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)
        val out = Bitmap.createBitmap(dw, dh, Bitmap.Config.RGBA_F16, false, cs)
        val ob = ByteBuffer.allocateDirect(dw * dh * 8).order(ByteOrder.nativeOrder())
        ob.asShortBuffer().put(dp)
        ob.rewind()
        out.copyPixelsFromBuffer(ob)
        src.recycle()
        return out
    }

    fun decodePreview(context: Context, uri: Uri, hdr: Boolean = false, peak: Float = 4.6f): Decoded? {
        if (JpegImage.isJpeg(context, uri)) return JpegImage.preview(context, uri, hdr, peak)
        val pfd = openFd(context, uri) ?: return null
        pfd.use { fd ->
            val raw = probeOf(context, uri) ?: return null
            if (usePlatformCodec(context, raw, uri)) {
                val start = System.currentTimeMillis()
                // 1500：网格最大那档（1500）直接吃它，查看器首帧也够用
                val fast = platformDecode(context, uri, 1500) ?: return null
                val base = infoOf(raw)
                val gp = AppleGain.params(context, uri)
                val info = if (gp != null) base.copy(transfer = "Adaptive HDR", hasGainMap = true) else base
                // 预览也走增益图：否则首帧是 SDR、换全图才亮，用户看到的就是"亮一下"
                if (hdr && gp != null) {
                    JpegImage.syncDisplayHdr(context)
                    if (AppleHdrGpu.attach(context, uri, fast, gp, raw)) {
                        return Decoded(info, fast, System.currentTimeMillis() - start, true, true)
                    }
                    val g = AppleGain.oriented(
                        context, uri, gp,
                        if (raw.size > 8) raw[8] else 0,
                        if (raw.size > 9) raw[9] else 0
                    )
                    val merged = if (g != null) JpegImage.composeApple(fast, g, gp, peak) else null
                    if (merged != null) {
                        fast.recycle()
                        return Decoded(info, merged, System.currentTimeMillis() - start, true, true)
                    }
                }
                return Decoded(info, fast, System.currentTimeMillis() - start, false, true)
            }
            // 10bit / HLG / PQ 的 HEIC 不走平台解码，但容器里的内嵌预览在原生链路里可能是坏的
            // （iPhone HEIC 实测是黑底+斜白带，缩略图整格发黑/发白）：直接按 1500 解主图当预览，
            // 颜色曲线和查看器一致，只是首帧慢一点，缓存后不再重复解。
            if (isHeicUri(context, uri)) {
                val full = runCatching { decode(context, uri, 1500, hdr) }.getOrNull()
                if (full != null) {
                    return Decoded(full.info, full.bitmap, full.millis, hdr, true)
                }
            }
            val pw = if (raw.size > 11) raw[10] else 0
            val ph = if (raw.size > 11) raw[11] else 0
            if (pw <= 0 || ph <= 0) return null
            val rot = if (raw.size > 8) raw[8] else 0
            val mirror = if (raw.size > 9) raw[9] else 0
            // width/height 一律是**原图**尺寸（infoOf 保证）：高清补丁要按它把视口换算回原图坐标。
            val info = infoOf(raw, pw, ph)
            // 与整图同一口径：非 HLG/PQ 的 HIF（富士/松下 SDR 直出）走 SDR 预览解码
            val hdrPreview = hdr && (info.transfer == "HLG" || info.transfer == "PQ")
            val start = System.currentTimeMillis()
            // 预览也用同一套色调映射：换成全尺寸时只变清晰度，亮度不跳
            val bmp = if (hdrPreview) {
                Bitmap.createBitmap(
                    pw, ph, Bitmap.Config.RGBA_F16, true,
                    ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)
                )
            } else {
                Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
            }
            val ret = if (hdrPreview) {
                HeifNative.decodePreviewHdr(fd.fd, bmp, peak, false)
            } else {
                HeifNative.decodePreview(fd.fd, bmp)
            }
            if (ret != 0) {
                bmp.recycle()
                return null
            }
            val cost = System.currentTimeMillis() - start
            val upright = if (rot != 0 || mirror != 0) applyIrot(bmp, rot, mirror) else bmp
            return Decoded(info, upright, cost, hdrPreview, true)
        }
    }

    /**
     * 局部（1:1）解码：取正立坐标系里 (x,y,w,h) 这一块原图，解到 dstW×dstH 的 bitmap。
     *
     * 坐标按**正立（已应用 irot）**给，容器是旋转过的就先把矩形换回容器坐标，
     * 解完再把这一小块转正 —— 竖拍的图也能对得上位置。
     */
    fun decodeRegion(context: Context, uri: Uri, x: Int, y: Int, w: Int, h: Int,
                     dstW: Int, dstH: Int, hdr: Boolean = false,
                     onStart: ((Bitmap) -> Unit)? = null, onTile: Runnable? = null,
                     peakOverride: Float = -1f, fgamut: Boolean = false): Bitmap {
        val pfd = openFd(context, uri)
            ?: throw IllegalStateException("打不开文件")
        pfd.use { fd ->
            val raw = probeOf(context, uri)
                ?: throw IllegalStateException(HeifNative.lastError().ifEmpty { "解析 HEIF 失败" })
            val cw = raw[0]
            val ch = raw[1]
            val rot = if (raw.size > 8) raw[8] else 0
            val mirror = if (raw.size > 9) raw[9] else 0
            val odd = rot % 2 == 1
            // 非 HLG/PQ（富士/松下 SDR 直出）即使页面全局开着 HDR，局部补丁也必须走 SDR
            val hdrDecode = hdr && (transferName(raw[5]) == "HLG" || transferName(raw[5]) == "PQ")

            // 正立矩形 -> 容器矩形（只涉及 90° 的整数倍，映射后仍是轴对齐矩形）
            var cx = x
            var cy = y
            var cwid = w
            var chei = h
            when (rot) {
                1 -> { cx = cw - y - h; cy = x; cwid = h; chei = w }
                2 -> { cx = cw - x - w; cy = ch - y - h }
                3 -> { cx = y; cy = ch - x - w; cwid = h; chei = w }
            }

            // 解出来的是容器方向的块，转 90° 的图要按"横过来"申请临时位图
            val tmpW = if (odd) dstH else dstW
            val tmpH = if (odd) dstW else dstH
            val tmp = if (hdrDecode) {
                Bitmap.createBitmap(tmpW, tmpH, Bitmap.Config.RGBA_F16, true,
                    ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB))
            } else {
                Bitmap.createBitmap(tmpW, tmpH, Bitmap.Config.ARGB_8888)
            }
            // 位图先交出去：调用方可以立刻把它摆到位图上显示，后面每解完一块就往里填。
            // **只有容器本身就是正立的图才能这么干** —— 竖拍图这块 tmp 是"躺在容器方向"的，
            // 先贴上去就会看到一块转过 90° 的图压在正立底图上（就是那个"放大直接显示 bug"）。
            // 这类图只能等 applyIrot 转正之后再整块交出去（onDone）。
            if (rot == 0 && mirror == 0) onStart?.invoke(tmp)
            if (REGION_DEBUG) android.util.Log.d("HeifRegion", "region rot=$rot mirror=$mirror 容器块 ${cwid}x${chei}@($cx,$cy)")
            val ret = if (hdrDecode) {
                val pk = if (peakOverride > 0f) peakOverride else hdrPeak(context)
                HeifNative.decodeRegion(fd.fd, tmp, cx, cy, cwid, chei, true, pk, onTile, 0, fgamut)
            } else {
                HeifNative.decodeRegion(fd.fd, tmp, cx, cy, cwid, chei, false, 1f, onTile, 0, false)
            }
            if (ret != 0) {
                tmp.recycle()
                throw IllegalStateException(HeifNative.lastError().ifEmpty { "局部解码失败（$ret）" })
            }
            if (rot == 0 && mirror == 0) return tmp
            return applyIrot(tmp, rot, mirror)
        }
    }

    /** 异步局部解码，走自己的线程：绝不和整图/预览解码抢，手势才不卡 */
    fun region(context: Context, uri: Uri, x: Int, y: Int, w: Int, h: Int,
               dstW: Int, dstH: Int, hdr: Boolean,
               onStart: (Bitmap) -> Unit, onTile: () -> Unit, onDone: (Bitmap?) -> Unit,
               peakOverride: Float = -1f, fgamut: Boolean = false,
               filterGainAnchor: Boolean = false, filterGainP3: Boolean = false,
               cancellable: Boolean = true) {
        val ticket = regionTicket.incrementAndGet()
        regionWorker.execute {
            // 排到我时已经有人要更新的那块了：连解码都不做，直接空手回去
            if (cancellable && ticket != regionTicket.get()) {
                main.post { onDone(null) }
                return@execute
            }
            val t0 = SystemClock.uptimeMillis()
            if (REGION_DEBUG) {
                android.util.Log.d("HeifRegion", "req jpeg=" + JpegImage.isJpeg(context, uri) +
                    " plat=" + platformRegionUri(context, uri) + " " + w + "x" + h + "->" + dstW + "x" + dstH)
            }
            val bmp = runCatching {
                // JPEG 走 BitmapRegionDecoder 只解这一块；HEIF 走 native 那套
                if (JpegImage.isJpeg(context, uri)) {
                    val pk = if (peakOverride > 0f) peakOverride else hdrPeak(context)
                    val p3 = filterGainP3 || (filterGainAnchor && gainMapGamut(context, uri) == FujiLuts.GAMUT_P3)
                    JpegImage.decodeRegion(context, uri, x, y, w, h, dstW, dstH, hdr, pk,
                        filterAnchor = filterGainAnchor, p3 = p3)
                } else if (platformRegionUri(context, uri)) {
                    platformRegion(context, uri, x, y, w, h, dstW, dstH, hdr,
                        if (peakOverride > 0f) peakOverride else hdrPeak(context),
                        filterAnchor = filterGainAnchor, p3 = filterGainP3)
                } else {
                    decodeRegion(context, uri, x, y, w, h, dstW, dstH, hdr,
                        onStart = { b -> main.post { onStart(b) } },
                        onTile = Runnable { main.post(onTile) },
                        peakOverride = peakOverride, fgamut = fgamut)
                }
            }
                .onFailure { if (REGION_DEBUG) android.util.Log.w("HeifRegion", "局部解码失败：" + it.javaClass.simpleName + " / ${it.message}", it) }
                .getOrNull()
            val t1 = SystemClock.uptimeMillis()
            // 一块 1:1 补丁是 36MB F16。第一次 drawBitmap 时渲染线程要同步把它上传成纹理，
            // 那一帧能卡 90~100ms —— 正好落在"平移换块"和"双击动画结束"上，看起来就是顿一下。
            // 先 copy 成 HARDWARE：上传发生在 copy 里，也就是这个后台线程，绘制时零上传。
            val gpu = bmp?.let { b ->
                // TEMP 关闭羽化做实验
                b
            }
            main.post { onDone(gpu) }
            if (REGION_DEBUG) {
                android.util.Log.d("HeifRegion", "done hdr=" + hdr + " decode=" + (t1 - t0) +
                    "ms gpu=" + (SystemClock.uptimeMillis() - t1) + "ms "
                    + (gpu?.let { "${it.width}x${it.height}" } ?: "null"))
            }
        }
    }

    /**
     * 补丁边缘羽化：把这块补丁的**矩形边界**做成一条十几像素的 alpha 渐变。
     *
     * 补丁是 1:1 的原图像素，底图是缩过的（1358 宽被放大 2.8 倍），两者亮度实测完全一致
     * （同内容采样差 ≤0.2/255），肉眼能看到的"贴图边界"其实只是**解析力台阶**：
     * 一条笔直的、跟着手指动的硬边。平移时补丁还停在旧位置，那条硬边扫过画面，
     * 看起来就像贴了一张图上去。
     *
     * 羽化只动补丁最外圈，中间一个像素都不碰；补丁盖满视口时边缘在屏外，等于没改。
     * 走 DST_IN + 线性渐变，四次 drawRect 只碰边框条，1943×2995 上不到 1ms。
     */
    private fun featherEdges(b: Bitmap) {
        if (b.isRecycled || !b.isMutable) return
        val w = b.width
        val h = b.height
        val f = (min(w, h) * 0.012f).coerceIn(8f, 40f)
        if (w <= f * 3f || h <= f * 3f) return
        runCatching {
            val c = Canvas(b)
            val p = Paint(Paint.FILTER_BITMAP_FLAG)
            p.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            val clear = 0x00000000
            val solid = 0xFF000000.toInt()
            val fw = w.toFloat()
            val fh = h.toFloat()
            // 左
            p.shader = LinearGradient(0f, 0f, f, 0f, clear, solid, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, f, fh, p)
            // 右
            p.shader = LinearGradient(fw - f, 0f, fw, 0f, solid, clear, Shader.TileMode.CLAMP)
            c.drawRect(fw - f, 0f, fw, fh, p)
            // 上
            p.shader = LinearGradient(0f, 0f, 0f, f, clear, solid, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, fw, f, p)
            // 下
            p.shader = LinearGradient(0f, fh - f, 0f, fh, solid, clear, Shader.TileMode.CLAMP)
            c.drawRect(0f, fh - f, fw, fh, p)
            p.shader = null
            p.xfermode = null
        }
    }

    /**
 * 原图正立尺寸（宽×高）：HEIF 读容器 irot，JPEG 读 EXIF 方向。
 * 另存副本按这个尺寸出图，保证分辨率与原图一致。
 */
    fun originalUprightSize(context: Context, uri: Uri): IntArray? {
        if (JpegImage.isJpeg(context, uri)) return JpegImage.bounds(context, uri)
        val raw = probeOf(context, uri) ?: return null
        val rot = if (raw.size > 8) raw[8] else 0
        val swap = rot % 2 == 1
        return intArrayOf(if (swap) raw[1] else raw[0], if (swap) raw[0] else raw[1])
    }

    /** 这张 8bit HEIC 要不要走平台解码（另存副本时平台管线整图一次出） */
    fun saveUsesPlatform(context: Context, uri: Uri): Boolean {
        if (!isHeicUri(context, uri)) return false
        return usePlatformCodec(context, probeOf(context, uri), uri)
    }

    /** 平台管线整图解码（正立、原色域），仅供另存副本兜底用 */
    fun decodePlatformFull(context: Context, uri: Uri, maxDim: Int): Bitmap? =
        platformDecode(context, uri, maxDim)

    /**
     * 另存副本的 SDR 横向条带解码（正立坐标）：JPEG 走 BitmapRegionDecoder，HEIF 走 native 局部解码。
     * 只解这一条，不把 7008 级整图拉进内存。
     */
    fun decodeSdrStrip(context: Context, uri: Uri, x: Int, y: Int, w: Int, h: Int): Bitmap? =
        if (JpegImage.isJpeg(context, uri)) {
            JpegImage.decodeRegion(context, uri, x, y, w, h, w, h, hdr = false, peak = 1f)
        } else {
            decodeRegion(context, uri, x, y, w, h, w, h, hdr = false)
        }

    /** irot：先按轴镜像，再逆时针转 rot*90° */    private fun applyIrot(src: Bitmap, rot: Int, mirror: Int): Bitmap {
        val m = Matrix()
        if (mirror == 1) m.postScale(-1f, 1f)
        if (rot != 0) m.postRotate(-90f * rot)
        return runCatching {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
                .also { if (it !== src) src.recycle() }
        }.getOrDefault(src)
    }

    /** 异步解码，回调在主线程 */
    fun load(context: Context, uri: Uri, maxDim: Int, hdr: Boolean = false,
             onDone: (Decoded?, String?) -> Unit) {
        // 全尺寸解码是单线程排队的。连续快翻时前面几张还没解完，
        // 当前页就要在队尾等 N×300ms —— 用户看到的就是"黑屏很久 / 一直是糊的预览"。
        // 每次请求领一个号，轮到自己时号已经不是最新就直接作废：
        // 队列里永远只剩"最后一次请求"这一单真正去做。
        // 若同一张已经在解（比如上一步的预取），直接搭车，不重复解一遍。
        enqueueFull(context, uri, maxDim, hdr, isLoad = true, executor = worker, cb = onDone)
    }

    /**
     * 打开一张图：一个入口，先给内嵌缩略图（几十毫秒），再给全尺寸。
     * 两条路径共用同一份 [infoOf] 口径、同一份 peak，调用方只需要接两个回调。
     */
    fun open(context: Context, uri: Uri, maxDim: Int, hdr: Boolean = false, peak: Float = 4.6f,
             loadFull: Boolean = true, fallbackDim: Int = 0,
             onPreview: (Decoded?) -> Unit,
             onFull: (Decoded?, String?) -> Unit) {
        preview(context, uri, hdr, peak, fallbackDim, onPreview)
        if (loadFull) load(context, uri, maxDim, hdr, onFull)
    }

    /**
     * 异步解缩略图，回调在主线程。走独立线程池：绝不能被全尺寸解码堵在后面。
     *
     * 有缓存直接给，不再重解（连扫时这一条最关键）。
     * 有些 HEIF 没有内嵌缩略图，这时退回"小尺寸整图解码"（[fallbackDim] 长边，
     * 约等于屏幕尺寸的一半到三分之二），比直接等整图快得多，也不至于糊成一团。
     */
    fun preview(context: Context, uri: Uri, hdr: Boolean = false, peak: Float = 4.6f,
                fallbackDim: Int = 0, onDone: (Decoded?) -> Unit) {
        previewCache.get(uri.toString())?.let {
            main.post { onDone(it) }
            return
        }
        val gen = cacheGen
        previewWorker.execute {
            var d = runCatching { decodePreview(context, uri, hdr, peak) }.getOrNull()
            if (d == null && fallbackDim > 0) {
                d = runCatching { decode(context, uri, fallbackDim, hdr) }.getOrNull()
            }
            if (gen != cacheGen) {
                main.post { onDone(null) }
                return@execute
            }
            if (d != null) previewCache.put(uri.toString(), d)
            main.post { onDone(d) }
        }
    }

    /** 预取相邻页的预览图：一张几十毫秒，翻过去就能直接看到 */
    fun prefetchPreview(context: Context, uri: Uri, hdr: Boolean = false, peak: Float = 4.6f,
                        onDone: (Decoded?) -> Unit) {
        previewCache.get(uri.toString())?.let {
            main.post { onDone(it) }
            return
        }
        if (prefetchPaused) {
            main.post { onDone(null) }
            return
        }
        val gen = cacheGen
        previewWorker.execute {
            if (prefetchPaused) {
                main.post { onDone(null) }
                return@execute
            }
            val d = runCatching { decodePreview(context, uri, hdr, peak) }.getOrNull()
            if (gen != cacheGen) {
                main.post { onDone(null) }
                return@execute
            }
            if (d != null) previewCache.put(uri.toString(), d)
            main.post { onDone(d) }
        }
    }

    /**
     * 异步取元数据（相机参数 + 容器信息），回调在主线程。
     *
     * 两条线合起来：容器那条（libheif，索尼 HIF 的编码参数只有它准）+ 平台 EXIF
     * （JPEG / 手机 HEIC 的拍摄参数只有它读得到）。合并规则见 [PhotoMeta]。
     */
    fun metadata(context: Context, uri: Uri, onDone: (Array<String>?) -> Unit) {
        metaWorker.execute {
            val r = runCatching {
                val native = runCatching {
                    val pfd = openFd(context, uri) ?: return@runCatching null
                    pfd.use { fd -> HeifNative.metadata(fd.fd) }
                }.getOrNull()
                val info = cachedFull(uri)?.info ?: cachedPreview(uri)?.info
                PhotoMeta.build(context, uri, native, info)
            }.getOrNull()
            main.post { onDone(r) }
        }
    }

    /**
     * 预取相邻图片。用单独的线程池，避免把正在等的这一次解码挤到后面。
     */
    fun prefetch(context: Context, uri: Uri, maxDim: Int, hdr: Boolean,
                 onDone: (Decoded?) -> Unit) {
        prefetchWorker.execute {
            if (prefetchPaused) {
                main.post { onDone(null) }
                return@execute
            }
            val d = runCatching { decode(context, uri, maxDim, hdr) }.getOrNull()
            main.post { onDone(d) }
        }
    }

    /** 网格里已经解过的内存缩略图：打开查看器时先拿它顶上，做到"零等待" */
    fun cachedThumb(uri: Uri, sizePx: Int): Bitmap? = memCache.get("thumb:$THUMB_VER:${uri}@$sizePx")

    /**
     * 同一张照片**别的档位**的缩略图（挑最大的一张）。
     *
     * 换档/刚滑动到位那几帧，目标档位还排在解码队列里没出来，`cachedThumb` 直接落空，
     * 格子就会画成深色占位块 —— 实测换档那一帧顶上整行发黑、整屏亮度掉三成。
     * 手上明明有这张照片的其他尺寸，先拿大的顶上、糊两帧，比一块黑强得多。
     * 只在真正没图时才走（miss 路径本来就有分配，这里的 snapshot 不算额外负担）。
     */
    private val thumbAnySizes = intArrayOf(
        com.heifviewer.ui.ThumbTier.SMALL,
        com.heifviewer.ui.ThumbTier.MID,
        com.heifviewer.ui.ThumbTier.LARGE
    )

    fun cachedThumbAny(uri: Uri): Bitmap? {
        // 缩略图只有这三档：直接按 key 查，别再 snapshot 复制整张 120MB 的 LRU 表
        var best: Bitmap? = null
        var bestW = -1
        for (size in thumbAnySizes) {
            val b = cachedThumb(uri, size) ?: continue
            if (b.isRecycled) continue
            if (b.width > bestW) { bestW = b.width; best = b }
        }
        return best
    }

    /** 网格缩略图：内存缓存 -> 磁盘缓存 -> 解码 */
    fun thumbnail(context: Context, uri: Uri, sizePx: Int, onReady: (Bitmap?) -> Unit) {
        thumbnailUnless(context, uri, sizePx, null, onReady)
    }

    /**
     * 带"还要不要"检查的缩略图请求。
     * 快速滑动时格子会被复用，排在前面的旧请求全是废活；解码线程只有一个，
     * 让它先去解一堆已经滚出屏幕的图，屏幕上的格子就只能干等着 —— 这就是"划过去一片空白"。
     *
     * [priority] 越小越优先：可见格传 0，视口外按距离递增；队列里已有同图时只提权。
     */
    fun thumbnailUnless(
        context: Context,
        uri: Uri,
        sizePx: Int,
        wanted: (() -> Boolean)?,
        onReady: (Bitmap?) -> Unit,
        priority: Int = Int.MAX_VALUE
    ) {
        val key = "thumb:$THUMB_VER:${uri}@$sizePx"
        memCache.get(key)?.let {
            if (wanted == null || wanted()) onReady(it)
            return
        }
        ensureThumbWorker()
        synchronized(thumbLock) {
            val existing = thumbQueue.find { it.key == key }
            if (existing != null) {
                if (priority < existing.priority) existing.priority = priority
                thumbLock.notifyAll()
                return
            }
            thumbQueue.add(ThumbTask(context, key, uri, sizePx, wanted, onReady, priority, thumbSeq++))
            thumbLock.notifyAll()
        }
    }

    private fun runThumbTask(t: ThumbTask) {
        if (t.wanted != null && !t.wanted()) {
            // 被甩出视野的活：照样回调 null，让调用方清掉 pending，别把这个格子永久卡在"等待中"
            main.post { t.onReady(null) }
            return
        }
        val started = System.currentTimeMillis()
        var via = "disk"
        val bmp = readDiskThumb(t.context, t.key) ?: runCatching {
            // 先用容器里那张内嵌缩略图（Sony HIF 是 1620×1080，比 61MP 的主图小 20 倍）：
            // 同一条色调映射曲线、同一个 irot 处理，只是分辨率低一档 —— 600/900/1500 三档都够用，
            // 解码只要几十毫秒，而整图解码要几百毫秒。没有内嵌缩略图（或小得离谱）才退回整图。
            val fast = decodeThumbFast(t.context, t.uri, t.sizePx)
            via = if (fast != null) "preview" else "full"
            val b = normalizeThumbSrgb(fast ?: decode(t.context, t.uri, t.sizePx).bitmap)
            writeDiskThumb(t.context, t.key, b)
            b
        }.getOrNull()
        if (THUMB_DEBUG) {
            android.util.Log.d("THUMBTIME", "$via ${t.sizePx}px ${System.currentTimeMillis() - started}ms ${t.uri.lastPathSegment}")
        }
        if (bmp != null) {
            memCache.put(t.key, bmp)
        }
        main.post { if (t.wanted == null || t.wanted()) t.onReady(bmp) }
    }

    /**
     * 网格缩略图的快速路径：解内嵌缩略图再缩到目标尺寸。
     *
     * 内嵌缩略图比目标尺寸还小（小得离谱）时返回 null —— 放大会糊，还不如让调用方去解整图。
     */
    private fun decodeThumbFast(context: Context, uri: Uri, sizePx: Int): Bitmap? {
        // 查看器刚解过这张的预览，直接拿来缩，不必再解一遍主图 ——
        // 否则"打开大图 → 退出 → 条带/网格要缩略图"会把同一张 8K 又解一次（400ms/次）。
        // 只复用 SDR 预览：HDR 预览是 F16 线性光位图，直接当 SDR 缩略图用会发灰/发白，
        // 写进磁盘缓存后还会长期污染这一档的颜色。
        val cached = previewCache.get(uri.toString())
            ?.takeIf { !it.hdr && !it.bitmap.isRecycled }?.bitmap
        val own = cached == null
        val s = cached ?: runCatching { decodePreview(context, uri, false, 1f) }
            .getOrNull()?.bitmap?.takeIf { !it.isRecycled } ?: return null
        val maxDim = maxOf(s.width, s.height)
        if (maxDim < sizePx * 0.75f) {
            if (own) s.recycle()
            return null
        }
        // 缓存那份不能交给调用方（它还要给查看器用）：同尺寸时得复制一张出去
        if (maxDim <= sizePx * 1.05f) {
            if (own) return s
            return runCatching { s.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        }
        val k = sizePx.toFloat() / maxDim
        val w = maxOf(1, (s.width * k).toInt())
        val h = maxOf(1, (s.height * k).toInt())
        val out = runCatching { Bitmap.createScaledBitmap(s, w, h, true) }.getOrNull()
        if (own) {
            if (out == null || out === s) return s
            s.recycle()
            return out
        }
        return out
    }

    // ---------------------------------------------------------------- 缓存

    // ------------------------------------------------- 手机直出的 .heic：交给平台解码器

    /**
     * 手机直出 .heic（iPhone / 安卓）改走平台解码器，不进原生管线。三条实测依据：
     *
     * 1) 容器里 thmb 指的那张"预览"，我们这套取法在 iPhone 的 HEIC 上解出来是
     *    "黑底 + 一道斜白带"（2016×1512 的预览 avg 28、亮部只占 12%；同一张图全尺寸 avg 117）——
     *    相册里那格缩略图整块发黑就是这么来的。
     * 2) 这类文件的色彩是 Display P3，容器里 color_primaries 写 0（未指定），原生管线只能按
     *    BT.709 当基色 → 颜色偏；平台解码器带着 P3 表述，画到屏幕上由系统转，跟系统相册一致。
     * 3) 平台解 24MP 约 400ms，和原生一样快；10bit / HLG / PQ 不在此列（平台解不了或解错曲线）。
     */
    private fun isHeicUri(context: Context, uri: Uri): Boolean {
        val seg = uri.lastPathSegment.orEmpty().lowercase()
        if (seg.endsWith(".heic")) return true
        // file:// 或 SAF 文档 URI 的路径段通常已经带扩展名，避免为每张图都去查一次 provider
        if (seg.endsWith(".heif") || seg.endsWith(".hif") || seg.endsWith(".jpg") ||
            seg.endsWith(".jpeg") || seg.endsWith(".png") || seg.endsWith(".webp")
        ) return false
        if (uri.scheme != "content") return false
        val name = runCatching {
            context.contentResolver.query(
                uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull().orEmpty().lowercase()
        return name.endsWith(".heic")
    }

    private fun usePlatformCodec(context: Context, raw: IntArray?, uri: Uri): Boolean {
        if (!isHeicUri(context, uri)) return false
        if (raw == null) return true
        val bit = bitDepthOf(HeifNative.pixFmtName(raw[2]), raw[7])
        val trc = if (raw.size > 5) raw[5] else 0
        return bit <= 8 && trc != 16 && trc != 18
    }

    /** 平台解码看到的原图正立尺寸（probe 失败时也用它当坐标系基准） */
    private val platformSizeLock = Any()
    private val platformSizeCache = HashMap<String, Pair<Int, Int>>()

    private fun rememberPlatformSize(uri: Uri, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        synchronized(platformSizeLock) {
            if (platformSizeCache.size > 12) platformSizeCache.clear()
            platformSizeCache[uri.toString()] = w to h
        }
    }

    private fun platformSizeOf(uri: Uri): Pair<Int, Int>? =
        synchronized(platformSizeLock) { platformSizeCache[uri.toString()] }

    /** 平台解码：只给目标尺寸，方向和色彩都由系统处理（irot 已应用，位图是正立的） */
    private fun platformDecode(context: Context, uri: Uri, maxDim: Int): Bitmap? = runCatching {
        val src = android.graphics.ImageDecoder.createSource(context.contentResolver, uri)
        val bmp = android.graphics.ImageDecoder.decodeBitmap(src) { d, info, _ ->
            rememberPlatformSize(uri, info.size.width, info.size.height)
            val (w, h) = scaleTo(info.size.width, info.size.height, maxDim)
            d.setTargetSize(w, h)
            d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            d.isMutableRequired = false
        }
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            val gm: android.graphics.Gainmap? = runCatching { bmp.gainmap }.getOrNull()
            val desc = if (gm == null) "null" else "gm=" + gm.gainmapContents.width + "x" +
                gm.gainmapContents.height + " ratio=" + gm.ratioMin + "," + gm.ratioMax +
                " dispFull=" + runCatching { gm.displayRatioForFullHdr }.getOrNull() +
                " gamma=" + gm.gamma + " eps=" + gm.epsilonSdr + "," + gm.epsilonHdr
        }
        bmp
    }.getOrNull()

    /** 容器探不通、只有平台位图时用来兜底的容器信息（8bit HEIC，色彩跟位图走） */
    private fun platformInfo(bmp: Bitmap, uri: Uri): HeifInfo {
        val cs = runCatching { bmp.colorSpace?.name }.getOrNull()
        val label = when {
            cs == null -> "sRGB"
            cs.contains("P3") || cs.contains("DCIP3") -> "Display P3"
            cs.contains("2020") -> "BT.2020"
            else -> "sRGB"
        }
        // 底图可能是按屏幕尺寸缩过的；原图尺寸必须用解码器给的 info.size，
        // 否则 info.width 变成屏幕长边，会误判成"底图已经等于原图"而不再请求 1:1 补丁。
        val orig = platformSizeOf(uri)
        return HeifInfo(
            width = orig?.first ?: bmp.width, height = orig?.second ?: bmp.height,
            chroma = "4:2:0", bitDepth = 8,
            colorSpace = label, transfer = "SDR", fullRange = true
        )
    }

    /** 这条 URI 的 1:1 补丁要不要走平台那条（要探一次容器，探不通就当不是） */
    private fun platformRegionUri(context: Context, uri: Uri): Boolean {
        if (!isHeicUri(context, uri)) return false
        val pfd = openFd(context, uri) ?: return false
        return usePlatformCodec(context, probeOf(context, uri), uri)
    }

    /**
     * 平台版"局部解码"。
     *
     * 平台解码器没有"只解一块"的接口，只能整张解出来再裁 —— 但补丁是要和底图**同色**的：
     * 底图已经是平台解出来的 P3 位图，补丁若走原生那条线（按 BT.709 解），换上去的瞬间
     * 颜色会跳一下。所以宁可多解一次整图，也要同源。
     * 整图存一份单条缓存，平移换块时不用重解。
     *
     * 长边 6000 只作为兜底：48MP iPhone HEIC（8064×6048）等超过 6000 的原图如果还压在
     * 6000，补丁只有 0.74× 原图采样，放到最大永远少一档细节。内存够时按原图尺寸解；
     * 内存不够或原图过大（>5500 万像素）再退回 6000，不赌 OOM。
     */
    private var heicFullUri: String? = null
    private var heicFullBmp: Bitmap? = null
    private val heicFullLock = Any()

    private fun platformOriginalSize(uri: Uri, raw: IntArray?): Pair<Int, Int>? {
        if (raw != null) {
            val rot = if (raw.size > 8) raw[8] else 0
            return if (rot % 2 == 1) raw[1] to raw[0] else raw[0] to raw[1]
        }
        return platformSizeOf(uri)
    }

    private fun platformRegionDecodeDim(orig: Pair<Int, Int>?): Int {
        if (orig == null) return 6000
        val (w, h) = orig
        val long = maxOf(w, h)
        if (long <= 6000) return 6000
        val px = w.toLong() * h.toLong()
        val bytes = px * 4L
        val budget = Runtime.getRuntime().maxMemory() * 42L / 100L
        return if (px <= 55_000_000L && bytes <= budget) long else 6000
    }

    /** 离开查看器/内存吃紧时只断引用，不 recycle：正在裁的那一帧还可能用着它，交给 GC 收 */
    private fun dropHeicFullCache() {
        synchronized(heicFullLock) {
            heicFullBmp = null
            heicFullUri = null
        }
    }

    private fun platformRegionFull(context: Context, uri: Uri): Bitmap? {
        val key = uri.toString()
        synchronized(heicFullLock) {
            val cur = heicFullBmp
            if (cur != null && !cur.isRecycled && heicFullUri == key) return cur
            heicFullBmp = null
            heicFullUri = null
            // 换图前先放掉上一张，避免两张 48MP 整图同时驻留；regionWorker 单线程，不会误伤在用的缓存
            if (cur != null && !cur.isRecycled) cur.recycle()
        }
        val orig = platformOriginalSize(uri, probeOf(context, uri))
        val dim = platformRegionDecodeDim(orig)
        val bmp = platformDecode(context, uri, dim)
            ?: if (dim > 6000) platformDecode(context, uri, 6000) else null
            ?: return null
        synchronized(heicFullLock) {
            val old = heicFullBmp
            if (old != null && old !== bmp && !old.isRecycled) old.recycle()
            heicFullUri = key
            heicFullBmp = bmp
        }
        return bmp
    }

    private fun platformRegion(context: Context, uri: Uri, x: Int, y: Int, w: Int, h: Int,
                               dstW: Int, dstH: Int, hdr: Boolean, peak: Float = hdrPeak(context),
                               filterAnchor: Boolean = false, p3: Boolean = false): Bitmap {
        val full = platformRegionFull(context, uri) ?: throw IllegalStateException("平台解码失败")
        // 补丁坐标是"正立原图坐标"，整图可能被 cap 缩过：按比例换过来
        val w0 = maxOf(1, w0Of(context, uri, full))
        val k = full.width.toFloat() / w0
        val sx = (x * k).toInt().coerceIn(0, maxOf(0, full.width - 1))
        val sy = (y * k).toInt().coerceIn(0, maxOf(0, full.height - 1))
        val sw = (w * k).toInt().coerceIn(1, full.width - sx)
        val sh = (h * k).toInt().coerceIn(1, full.height - sy)
        val crop = Bitmap.createBitmap(full, sx, sy, sw, sh)
        val scaled = if (crop.width == dstW && crop.height == dstH) crop else {
            val o = Bitmap.createScaledBitmap(crop, dstW, dstH, true)
            if (o !== crop) crop.recycle()
            o
        }
        if (!hdr) return scaled
        JpegImage.syncDisplayHdr(context)
        // 有增益图的图，补丁也必须是 HDR，否则放大后那块是 SDR、一圈是 HDR
        val gp = AppleGain.params(context, uri) ?: return scaled
        // 补丁路线最容易露馅：增益图是原始方向，补丁是"正立原图坐标"里裁的，
        // 不转一下，放大的那片 HDR 就整体错位（亮处不亮、暗处发亮，看着像"反了"）。
        val (irot, imir) = orientOf(context, uri)
        val g = AppleGain.oriented(context, uri, gp, irot, imir) ?: return scaled
        // 查看器 HDR 补丁：GPU 实时合成（补丁底图挂裁切后的 Gainmap），
        // 滤镜补丁仍走下方 CPU 锚定 F16，口径不能混。
        if (!filterAnchor && AppleHdrGpu.attachCrop(context, uri, scaled, gp, probeOf(context, uri),
                x, y, w, h, w0, maxOf(1, h0Of(context, uri, full)))) {
            return scaled
        }
        val gx = g.width.toFloat() / w0
        val gy = g.height.toFloat() / maxOf(1, h0Of(context, uri, full))
        // 注意 gOrigin 的符号约定：composeCore 里是 fx = x*sx - gOrigin，
        // 这里要的是"采样起点往前推"，所以必须取负 —— 传正数会把补丁的增益
        // 采样整体错位到增益图左上角（放大后补丁那块整体偏亮/发灰，边界一条直线）。
        val merged = JpegImage.composeApple(
            scaled, g, gp, peak,
            gOriginX = -sx.toFloat() / k * gx,
            gOriginY = -sy.toFloat() / k * gy,
            gScaleX = w.toFloat() * gx / dstW,
            gScaleY = h.toFloat() * gy / dstH
        )
        if (merged != null) {
            if (filterAnchor) {
                // Apple HEIC 滤镜补丁：与预览/另存同口径，SDR 底图锚定后再出场景线性值
                val anchored = runCatching {
                    JpegImage.anchorGainScene(scaled, merged, p3, 1f)
                }.getOrNull()
                if (anchored != null) {
                    if (!merged.isRecycled) merged.recycle()
                    if (!scaled.isRecycled) scaled.recycle()
                    return anchored
                }
                // 锚定失败：退回 SDR 底图补丁，与预览/另存的统一兜底一致
                if (!merged.isRecycled) merged.recycle()
                return scaled
            }
            scaled.recycle()
            return merged
        }
        return scaled
    }

    /** 这张图的正立原高 */
    private fun h0Of(context: Context, uri: Uri, fallback: Bitmap): Int {
        probeOf(context, uri)?.let { raw ->
            val rot = if (raw.size > 8) raw[8] else 0
            return if (rot % 2 == 1) raw[0] else raw[1]
        }
        return platformSizeOf(uri)?.second ?: fallback.height
    }

    /** 这张图的正立原宽（补丁坐标系的基准） */
    private var orientKey: String? = null
    private var orientVal: Pair<Int, Int> = 0 to 0

    /** irot/imir 只读一次容器 */
    private fun orientOf(context: Context, uri: Uri): Pair<Int, Int> {
        val key = uri.toString()
        if (key == orientKey) return orientVal
        val pfd = openFd(context, uri) ?: return 0 to 0
        val v = pfd.use { fd ->
            val raw = probeOf(context, uri)
            if (raw == null) 0 to 0
            else (if (raw.size > 8) raw[8] else 0) to (if (raw.size > 9) raw[9] else 0)
        }
        orientKey = key
        orientVal = v
        return v
    }

    private fun w0Of(context: Context, uri: Uri, fallback: Bitmap): Int {
        probeOf(context, uri)?.let { raw ->
            val rot = if (raw.size > 8) raw[8] else 0
            return if (rot % 2 == 1) raw[1] else raw[0]
        }
        return platformSizeOf(uri)?.first ?: fallback.width
    }

    /**
     * 缩略图缓存版本。换了解码路径（比如 .heic 从原生预览改成平台解码）就必须升一号：
     * 磁盘上那批旧 jpg 是按老路径解的，会让用户升级后继续看到那张黑图。
     */
    private const val THUMB_VER = "v8"

    private fun thumbFile(context: Context, key: String): File {
        val dir = File(context.cacheDir, "thumbs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, key.hashCode().toString() + ".jpg")
    }

    private fun readDiskThumb(context: Context, key: String): Bitmap? {
        val f = thumbFile(context, key)
        if (!f.exists()) return null
        // 写入时进程被杀会留下半截 jpg：解出来只有上面几条、下面透明，留在缓存里就会一直显示半张图
        if (!jpegComplete(f)) { f.delete(); return null }
        val b = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
        if (b != null && b.width > 0 && b.height > 0 && isOpaqueThumb(b)) return b
        b?.recycle()
        f.delete()
        return null
    }

    private fun jpegComplete(f: File): Boolean = runCatching {
        java.io.RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            if (len < 4) return@use false
            raf.seek(len - 2)
            raf.read() == 0xFF && raf.read() == 0xD9
        }
    }.getOrDefault(false)

    /** 缩略图缓存是 JPEG，必须整张不透明；抽查若干点，出现透明像素就是未解完的半截图 */
    private fun isOpaqueThumb(b: Bitmap): Boolean {
        if (!b.hasAlpha()) return true
        val stepX = maxOf(1, b.width / 12)
        val stepY = maxOf(1, b.height / 12)
        var y = 0
        while (y < b.height) {
            var x = 0
            while (x < b.width) {
                if (android.graphics.Color.alpha(b.getPixel(x, y)) != 255) return false
                x += stepX
            }
            y += stepY
        }
        return true
    }

    /**
     * 缩略图统一转成 sRGB ARGB_8888 再进内存/磁盘缓存。
     *
     * 平台解码的 Apple HEIC 是 Display P3 位图；内存里靠系统色彩管理显示没问题，
     * 但写 JPEG 缓存会丢 P3 标记，下次读回被当 sRGB 解释，颜色就偏了。
     * 统一在这里转一次，命中内存和命中磁盘看到的是同一套颜色。
     */
    private fun normalizeThumbSrgb(b: Bitmap): Bitmap {
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        val cs = runCatching { b.colorSpace }.getOrNull()
        if (b.config == Bitmap.Config.ARGB_8888 && (cs == null || cs == srgb)) return b
        return runCatching {
            val dst = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888, false, srgb)
            val c = Canvas(dst)
            c.drawBitmap(b, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            dst
        }.getOrDefault(b)
    }

    private fun writeDiskThumb(context: Context, key: String, bitmap: Bitmap) {
        runCatching {
            val f = thumbFile(context, key)
            val tmp = File(f.parentFile, f.name + ".tmp")
            val ok = runCatching {
                java.io.FileOutputStream(tmp).use { out ->
                    val r = bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    out.flush()
                    runCatching { out.fd.sync() }
                    r
                }
            }.getOrDefault(false)
            if (ok && tmp.length() > 0) {
                // 先写临时文件再改名：原子替换，写到一半被杀也不会污染正式缓存
                if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            } else {
                tmp.delete()
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun scaleTo(w: Int, h: Int, maxDim: Int): Pair<Int, Int> {
        if (maxDim <= 0 || (w <= maxDim && h <= maxDim)) return w to h
        val s = maxDim.toFloat() / maxOf(w, h)
        return maxOf(1, (w * s).toInt()) to maxOf(1, (h * s).toInt())
    }

    private fun chromaOf(pixFmt: String): String = when {
        pixFmt.contains("422") -> "4:2:2"
        pixFmt.contains("444") -> "4:4:4"
        pixFmt.contains("420") -> "4:2:0"
        else -> "4:2:0"
    }

    private fun bitDepthOf(pixFmt: String, reported: Int): Int {
        if (reported > 0) return reported
        Regex("(\\d{2})le$").find(pixFmt)?.let { return it.groupValues[1].toInt() }
        return 8
    }

    // AVColorSpace
    private fun colorSpaceName(v: Int): String = when (v) {
        1 -> "BT.709"
        5 -> "BT.470BG"
        6 -> "SMPTE170M"
        9 -> "BT.2020"
        10 -> "BT.2020(c)"
        else -> "BT.709"
    }

    // AVColorTransferCharacteristic
    private fun transferName(v: Int): String = when (v) {
        16 -> "PQ"
        18 -> "HLG"
        1 -> "SDR"
        6 -> "SDR"
        else -> "SDR"
    }
}
