package com.heifviewer.ui.viewer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.media.AudioTrack
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import java.io.File
import java.util.PriorityQueue
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

/**
 * 视频 / 实况的元数据：时长、像素宽高。
 *
 * 走 MediaMetadataRetriever，一次 open 要 3~20ms，网格一屏就有十几格要画角标，
 * 每帧都去 open 会直接掉帧 —— 所以结果按 URI 缓存一份，解码放后台、主线程只查表。
 */
object VideoMeta {

    private val durations = HashMap<String, Long>()
    private val sizes = HashMap<String, IntArray>()
    private val rates = HashMap<String, Float>()
    private val hdrs = HashMap<String, Boolean>()
    private val hdrKnown = HashSet<String>()
    private val known = HashSet<String>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "video-meta") }
    private val main = Handler(Looper.getMainLooper())

    fun duration(uri: Uri): Long = synchronized(durations) { durations[key(uri)] ?: 0L }

    fun size(uri: Uri): IntArray? = synchronized(sizes) { sizes[key(uri)] }

    /** 视频帧率（fps），容器里读不到时返回 0 */
    fun frameRate(uri: Uri): Float = synchronized(rates) { rates[key(uri)] ?: 0f }

    /** 视频是不是 HDR（HLG / PQ）；只在查看器里按页探测，网格不额外开文件 */
    fun isHdr(uri: Uri): Boolean = synchronized(hdrs) { hdrs[key(uri)] ?: false }

    /** 后台探测视频轨道的 color transfer 是不是 HLG/PQ，结果缓存；读完回调主线程 */
    fun ensureHdr(context: Context, uri: Uri, onReady: (() -> Unit)? = null) {
        val k = key(uri)
        synchronized(hdrKnown) {
            if (!hdrKnown.add(k)) return
        }
        val app = context.applicationContext
        worker.execute {
            val hdr = probeHdr(app, uri)
            synchronized(hdrs) { hdrs[k] = hdr }
            if (onReady != null) main.post { onReady() }
        }
    }

    private fun probeHdr(app: Context, uri: Uri): Boolean {
        val ex = MediaExtractor()
        return try {
            when (uri.scheme) {
                "file" -> ex.setDataSource(uri.path ?: return false)
                "content" -> ex.setDataSource(app, uri, null)
                else -> ex.setDataSource(uri.toString(), null)
            }
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                if (!f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) continue
                val transfer = runCatching { f.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrDefault(-1)
                if (transfer == MediaFormat.COLOR_TRANSFER_HLG ||
                    transfer == MediaFormat.COLOR_TRANSFER_ST2084) return true
            }
            false
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { ex.release() }
        }
    }

    /** 后台读一次元数据；读完回调主线程。[onReady] 可能被调用多次，调用方自己判重。 */
    fun ensure(context: Context, uri: Uri, onReady: (() -> Unit)? = null) {
        val k = key(uri)
        synchronized(known) {
            if (!known.add(k)) return
        }
        val app = context.applicationContext
        worker.execute {
            var d = 0L
            var w = 0
            var h = 0
            var fps = 0f
            runCatching {
                retriever(app, uri)?.use { r ->
                    d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                    w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                        ?.toIntOrNull() ?: 0
                    h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                        ?.toIntOrNull() ?: 0
                    // 手机竖拍的视频把旋转角写在容器里，宽高要对调
                    val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                        ?.toIntOrNull() ?: 0
                    if (rot % 180 != 0) {
                        val t = w; w = h; h = t
                    }
                    runCatching {
                        fps = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                            ?.toFloatOrNull() ?: 0f
                    }
                }
            }
            synchronized(durations) { durations[k] = d }
            if (w > 0 && h > 0) synchronized(sizes) { sizes[k] = intArrayOf(w, h) }
            if (fps > 0f) synchronized(rates) { rates[k] = fps }
            synchronized(known) { if (d == 0L && w == 0) known.remove(k) }
            if (onReady != null) main.post { onReady() }
        }
    }

    internal fun retriever(context: Context, uri: Uri): MediaMetadataRetriever? {
        val r = MediaMetadataRetriever()
        val ok = runCatching {
            when (uri.scheme) {
                "file" -> r.setDataSource(uri.path)
                "content" -> r.setDataSource(context, uri)
                else -> r.setDataSource(uri.toString())
            }
            true
        }.getOrDefault(false)
        if (!ok) {
            runCatching { r.release() }
            return null
        }
        return r
    }

    private fun key(uri: Uri): String = uri.toString()
}

/**
 * 视频抽帧缩略图。
 *
 * 网格里视频格子的封面就是"第 0.1 秒那一帧"，取帧要走硬件解码，一张 4K 大概 30~80ms，
 * 所以：单线程、可丢弃（滚出屏幕就别做了）、按 URI 缓存一份降采样后的位图。
 */
object VideoThumbs {

    private const val CACHE_VER = "v1"
    private const val MAX_CACHE_BYTES = 64 * 1024 * 1024
    private val cache = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {}
    private var cacheBytes = 0

    private class Task(
        val context: Context,
        val key: String,
        val uri: Uri,
        val maxDim: Int,
        val wanted: () -> Boolean,
        val onReady: (Bitmap?) -> Unit,
        var priority: Int,
        val seq: Int
    )

    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private val queue = PriorityQueue<Task>(Comparator { a, b ->
        val c = a.priority.compareTo(b.priority)
        if (c != 0) c else a.seq.compareTo(b.seq)
    })
    private val inFlight = HashSet<String>()
    private var seq = 0
    private var workersStarted = false
    private val workerCount = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 3)

    /** 滑动/捏合期间屏外任务先让路，线程留给屏幕内正在等的视频格 */
    @Volatile var busy = false

    private fun keyOf(uri: Uri, maxDim: Int): String = uri.toString() + "#" + maxDim

    private fun sizeOf(b: Bitmap): Int =
        runCatching { b.allocationByteCount }.getOrDefault(b.width * b.height * 4)

    private fun putCache(key: String, bmp: Bitmap) {
        synchronized(cache) {
            cache.put(key, bmp)?.let { cacheBytes -= sizeOf(it) }
            cacheBytes += sizeOf(bmp)
            val it = cache.entries.iterator()
            while (cacheBytes > MAX_CACHE_BYTES && cache.size > 1) {
                val e = it.next()
                cacheBytes -= sizeOf(e.value)
                it.remove()
            }
        }
    }

    /** 任意尺寸里挑最大的一张（只用于当前档还没到时兜底占位） */
    fun cached(uri: Uri): Bitmap? = synchronized(cache) {
        val prefix = uri.toString() + "#"
        var best: Bitmap? = null
        var bestDim = -1
        for ((k, b) in cache) {
            if (!k.startsWith(prefix) || b.isRecycled) continue
            val d = max(b.width, b.height)
            if (d > bestDim) { bestDim = d; best = b }
        }
        best
    }

    /** 这一档能直接用的封面：优先精确档位；别的档位要够大（≥80%）才顶用，太小的只当占位 */
    fun cachedForTier(uri: Uri, tier: Int): Bitmap? = synchronized(cache) {
        val prefix = uri.toString() + "#"
        cache[prefix + tier]?.takeIf { !it.isRecycled }?.let { return it }
        var best: Bitmap? = null
        var bestDim = 0
        val need = tier * 4 / 5
        for ((k, b) in cache) {
            if (!k.startsWith(prefix) || b.isRecycled) continue
            val d = max(b.width, b.height)
            if (d >= need && d > bestDim) { bestDim = d; best = b }
        }
        best
    }

    private fun ensureWorkers() {
        synchronized(lock) {
            if (workersStarted) return
            workersStarted = true
        }
        for (i in 1..workerCount) {
            Thread({
                while (true) {
                    val t: Task
                    synchronized(lock) {
                        val head = if (queue.any { it.priority == 0 }) {
                            queue.first { it.priority == 0 }
                        } else {
                            queue.peek()
                        }
                        if (head == null || (busy && head.priority > 0)) {
                            lock.wait()
                            continue
                        }
                        queue.remove(head)
                        t = head
                    }
                    runTask(t)
                }
            }, "video-thumb-$i").apply { isDaemon = true }.start()
        }
    }

    fun promote(uri: Uri, maxDim: Int, priority: Int) {
        val k = keyOf(uri, maxDim)
        synchronized(lock) {
            val t = queue.firstOrNull { it.key == k } ?: return
            if (priority < t.priority) {
                t.priority = priority
                lock.notifyAll()
            }
        }
    }

    fun request(context: Context, uri: Uri, maxDim: Int, wanted: () -> Boolean,
                priority: Int = 0, onReady: (Bitmap?) -> Unit) {
        val k = keyOf(uri, maxDim)
        synchronized(cache) {
            cache[k]?.takeIf { !it.isRecycled }?.let { bmp ->
                main.post { onReady(if (wanted()) bmp else null) }
                return
            }
        }
        ensureWorkers()
        synchronized(lock) {
            if (!inFlight.add(k)) {
                val t = queue.firstOrNull { it.key == k }
                if (t != null && priority < t.priority) {
                    t.priority = priority
                    lock.notifyAll()
                }
                return
            }
            queue.add(Task(context.applicationContext, k, uri, maxDim, wanted, onReady, priority, seq++))
            lock.notifyAll()
        }
    }

    private fun runTask(t: Task) {
        if (!t.wanted()) {
            complete(t, null)
            return
        }
        val hit = synchronized(cache) { cache[t.key]?.takeIf { !it.isRecycled } }
        if (hit != null) {
            complete(t, hit)
            return
        }
        val disk = readDisk(t.context, t.key)
        val bmp = disk ?: runCatching {
            if (!t.wanted()) return@runCatching null
            extractFrame(t.context, t.uri, t.maxDim)
        }.getOrNull()
        if (bmp != null) {
            if (disk == null) writeDisk(t.context, t.key, bmp)
            putCache(t.key, bmp)
        }
        complete(t, bmp)
    }

    private fun complete(t: Task, bmp: Bitmap?) {
        synchronized(lock) { inFlight.remove(t.key) }
        main.post { t.onReady(bmp) }
    }

    /** 一次 open 同时读宽高并抽帧；尺寸已知就走 getScaledFrameAtTime，不再先解一张 4K 全幅再缩 */
    private fun extractFrame(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        return VideoMeta.retriever(context, uri)?.use { r ->
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            if (rot % 180 != 0) {
                val tmp = w; w = h; h = tmp
            }
            if (w <= 0 || h <= 0) {
                val sz = VideoMeta.size(uri)
                if (sz != null && sz.size >= 2) { w = sz[0]; h = sz[1] }
            }
            var scaled: Bitmap? = null
            if (w > 0 && h > 0) {
                val m = max(w, h)
                val k = if (m > maxDim) maxDim.toFloat() / m else 1f
                val dw = (w * k).toInt().coerceAtLeast(1)
                val dh = (h * k).toInt().coerceAtLeast(1)
                scaled = runCatching {
                    r.getScaledFrameAtTime(
                        100_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dw, dh
                    )
                }.getOrNull()
            }
            val f = scaled ?: runCatching {
                r.getFrameAtTime(100_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }.getOrNull()
            if (f == null) null else scaleDown(f, maxDim)
        }
    }

    private fun diskFile(context: Context, key: String): File {
        val dir = File(context.cacheDir, "video_thumbs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, Integer.toHexString((CACHE_VER + ":" + key).hashCode()) + ".jpg")
    }

    private fun readDisk(context: Context, key: String): Bitmap? {
        val f = diskFile(context, key)
        if (!f.exists() || f.length() == 0L) return null
        return runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
    }

    private fun writeDisk(context: Context, key: String, bitmap: Bitmap) {
        runCatching {
            val f = diskFile(context, key)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        }
    }

    /** 解一张"够屏幕上这张图用"的封面：查看器里当海报帧（最长边按屏宽给） */
    fun poster(context: Context, uri: Uri, maxDim: Int): Bitmap? =
        extractFrame(context, uri, maxDim)

    private fun scaleDown(src: Bitmap, maxDim: Int): Bitmap {
        val m = max(src.width, src.height)
        if (m <= maxDim) return src
        val k = maxDim.toFloat() / m
        val out = Bitmap.createScaledBitmap(
            src, (src.width * k).toInt().coerceAtLeast(1),
            (src.height * k).toInt().coerceAtLeast(1), true
        )
        if (out !== src) src.recycle()
        return out
    }
}

/**
 * 一块"会动的照片"：SurfaceView + MediaPlayer，几何由调用方给（就是照片在屏幕上那块矩形）。
 *
 * 两个场景共用：
 *  - 实况照片长按：盖在照片原位、静音、播一遍就停；
 *  - 视频：铺满查看器，带声音，播完回到首帧。
 *
 * 不用 ExoPlayer：整个工程零依赖，MediaPlayer 对本地文件/SAF 都够用，
 * HDR 视频（HLG/PQ 的 HEVC）也走系统硬解，能吃到屏幕的 HDR 能力。
 */
class MotionPlayer(context: Context, private val useTexture: Boolean = false) : FrameLayout(context) {

    private enum class Phase { IDLE, OPENING, PREPARED, WARMING, READY, SEEKING, PLAYING, PAUSED, ENDED }

    /**
     * 播放层用 SurfaceView + SurfaceControl 控制 alpha / 变换。
     *
     * 之前是 TextureView：视频帧要经过主线程 → RenderThread 合成，照片 HDR 绘制、
     * 浮层动画一忙就丢帧；而且 TextureView 不是独立硬件图层，HDR 元数据也带不出去。
     * SurfaceView 的画面走硬件图层直出，alpha 和几何用 SurfaceControl.Transaction 改，
     * 主线程只发一次事务，不参与每帧合成。
     */
    private val surfaceView: SurfaceView? = if (useTexture) null else SurfaceView(context)
    private val textureView: TextureView? = if (useTexture) TextureView(context) else null
    /** TextureView 模式下由 SurfaceTexture 包出来的输出面（SurfaceView 模式直接取 holder.surface） */
    private var videoSurface: Surface? = null
    private var surfaceOk = false
    private var layerAlpha = 1f
    private var alphaAnim: ValueAnimator? = null
    private var parking = false

    private val baseRect = RectF()
    private var basePlaced = false

    private var player: MediaPlayer? = null
    private var pendingUri: Uri? = null
    private var pendingMuted = true
    private var pendingLoop = false
    private var endListener: (() -> Unit)? = null
    private var prepared = false
    /** 当前播放器里装的是哪一段：预载之后按下只需 start()，不再重开一遍 */
    private var loadedUri: Uri? = null
    /** 预载拉起的那次 open 不自动起播，等按下再 start */
    private var pendingAutoStart = true
    private var wantPlay = false
    private var phase = Phase.IDLE
    /** 当前片段是否已经真的出过至少一帧（首帧闸门用） */
    private var renderedOnce = false
    /** 暂停后 seekTo(0) 是否还在路上：完成前不能当作 ready 标记 */
    private var waitSeek = false
    private var wake: AudioKeepAlive? = null
    /** 苹果实况的 lpcm 音轨（MediaPlayer 放不出来）：抽出的 PCM 数据，由静态 AudioTrack 同步出声 */
    private var pcmAudio: PcmAudio? = null
    private var pcmTrack: AudioTrack? = null

    /** 音量渐变（视频暂停/切后台/收层时做淡出，避免硬切） */
    private var volumeAnim: ValueAnimator? = null
    /** 当前实际输出增益（0..1）；静音时恒为 0 */
    private var currentGain = 1f
    /** 视频进度拖动松手后的 seek 完成回调（单次） */
    private var seekCb: (() -> Unit)? = null
    // 拖动进度条专用：拖动中只发关键帧级 seek（SEEK_PREVIOUS_SYNC），同一时间只允许一个在途，
    // 期间只保留最新目标位置；松手后再补一次精确 seek。避免每帧事件都排队做全 GOP 解码。
    private var scrubActive = false
    private var scrubLatestMs = Long.MIN_VALUE
    private var scrubSeekInFlight = false
    private var scrubInFlightExact = false
    private var scrubLastKeyframeMs = Long.MIN_VALUE
    private var scrubExactMs: Long? = null
    private var scrubExactDone: (() -> Unit)? = null
    /** 拖动时优先用独立 MediaCodec 逐帧解码；不可用时回退到 MediaPlayer seek */
    private var scrubDecoder: VideoScrubDecoder? = null
    private var scrubUsingDecoder = false
    private var scrubSurfaceDetached = false
    private var scrubToken = 0
    /** 视频帧率提示（30/60fps），0 = 不设置；避免 60fps 内容在 120Hz 屏上抖动 */
    private var preferredFps = 0f

    /**
     * 「首帧闸门」：按下之后先别把这一层亮出来，等新片段真的把第一帧送到屏幕上再淡入。
     * 否则复用 Surface 上残留的上一段画面（上一张照片）会在按下瞬间闪一下。
     */
    private var revealGate: (() -> Unit)? = null
    private val handler = Handler(Looper.getMainLooper())
    /** 建播放器 / setDataSource 专用（SAF 的同步 IO 不能压在主线程上） */
    private val opener = Executors.newSingleThreadExecutor { r ->
        Thread(r, "motion-open").apply { isDaemon = true }
    }
    /** 每次 open / release 都 +1：后台回来时对不上号的那一枪直接丢掉并释放 */
    private var openGen = 0
    /** 正在后台建播放器的那一段（避免按下和预载各开一个） */
    private var openingUri: Uri? = null
    private val gateTimeout = Runnable { onGateTimeout() }

    /** 闸门最多等多久（每档 320ms）：真等不到首帧也不能永远不亮 */
    private val gateStepMs = 320L
    private val gateMaxSteps = 6
    private var gateSteps = 0

    /** 预热超时兜底：个别机型不回调 VIDEO_RENDERING_START，到点也当作已就绪 */
    private val warmTimeout = Runnable {
        if (phase == Phase.WARMING) {
            val p = player ?: return@Runnable
            renderedOnce = true
            if (wantPlay) {
                phase = Phase.PLAYING
                isPlaying = true
                applyVolume(p, pendingMuted)
                pcmStartFrom(p.currentPosition.toLong())
                fireGate()
            } else {
                runCatching { p.pause() }
                isPlaying = false
                phase = Phase.READY
            }
        }
    }

    var isPlaying: Boolean = false
        private set

    init {
        isClickable = true
        setBackgroundColor(Color.TRANSPARENT)
        // 查看器里照片是窗口画布画的，SurfaceView 必须放到窗口之上；
        // 否则它会默认在窗口下挖洞，视频层一透明（收起时）露出的就是背后的桌面。
        // 视频页黑底全屏、控件压在视频上，保持默认层级。
        val tv = textureView
        if (tv != null) {
            // 实况层走 TextureView：它本身就是普通 View，跟着父容器层级走，
            // 把播放层放在 chrome / 按钮 / 缩略条下面，视频播放时控件不会被挖洞盖住。
            tv.isOpaque = false
            tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    videoSurface = Surface(st)
                    surfaceOk = true
                    applyLayerAlpha(layerAlpha)
                    applyFrameRateHint()
                    attach()
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                    surfaceOk = true
                    applyLayerAlpha(layerAlpha)
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    surfaceOk = false
                    player?.let { p -> runCatching { if (p.isPlaying) p.pause() } }
                    runCatching { player?.setSurface(null) }
                    videoSurface?.release()
                    videoSurface = null
                    prepared = false
                    if (phase == Phase.PLAYING || phase == Phase.WARMING) {
                        isPlaying = false
                        phase = Phase.PAUSED
                    }
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
            addView(tv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        } else {
            val sv = surfaceView!!
            sv.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    surfaceOk = true
                    applyLayerAlpha(layerAlpha)
                    applyFrameRateHint()
                    attach()
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    surfaceOk = true
                    applyLayerAlpha(layerAlpha)
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    surfaceOk = false
                    player?.let { p -> runCatching { if (p.isPlaying) p.pause() } }
                    runCatching { player?.setSurface(null) }
                    prepared = false
                    if (phase == Phase.PLAYING || phase == Phase.WARMING) {
                        isPlaying = false
                        phase = Phase.PAUSED
                    }
                }
            })
            addView(sv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    }

    private fun applyLayerAlpha(a: Float) {
        val v = a.coerceIn(0f, 1f)
        layerAlpha = v
        // 两层一起设：
        // 1) View.alpha 保证 updateSurface（布局变化、surface 重建）时新图层沿用同一透明度；
        // 2) 再直接给这个 Surface 图层发一次 setAlpha 事务 —— 部分 Android 11 机型
        //    （实测 realme Q3 5G / SDK 30）不把 View.alpha 同步到 ZOrderOnTop 的
        //    SurfaceView 图层上，结果预载后"藏起来"的实况层仍是全亮的不透明画面，
        //    盖在照片上；双指放大时下面照片在缩放、上面这层静止的实况首帧不动，
        //    看起来就是"照片不动 + 背景又叠一张"。
        val tv = textureView
        if (tv != null) {
            // 普通 View 透明度走 View.alpha，跟层级一起合成，不会盖过上层控件
            tv.alpha = v
            return
        }
        val sv = surfaceView ?: return
        sv.alpha = v
        if (!surfaceOk) return
        val sc = sv.surfaceControl ?: return
        if (!sc.isValid) return
        runCatching {
            SurfaceControl.Transaction().setAlpha(sc, v).apply()
        }
    }

    private fun cancelAlphaAnim() {
        val a = alphaAnim
        alphaAnim = null
        a?.cancel()
    }

    /** 只把首帧上屏前的这一层藏住（SurfaceView 的 alpha 独立于 View.alpha） */
    fun conceal() {
        cancelAlphaAnim()
        applyLayerAlpha(0f)
    }

    /** 设置视频帧率提示：30/60fps 内容按自身帧率送屏，减少 120Hz 面板上的 pulldown 抖动 */
    fun setPreferredFrameRate(fps: Float) {
        preferredFps = if (fps.isFinite() && fps > 0f) fps else 0f
        applyFrameRateHint()
    }

    private fun applyFrameRateHint() {
        if (!surfaceOk) return
        if (android.os.Build.VERSION.SDK_INT < 31) return
        val surf = if (useTexture) videoSurface else surfaceView?.holder?.surface
        if (surf == null || !surf.isValid) return
        runCatching {
            surf.setFrameRate(
                if (preferredFps > 0f) preferredFps else 0f,
                android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
            )
        }
    }

    private fun attach() {
        val surf = if (useTexture) videoSurface else surfaceView?.holder?.surface
        if (!surfaceOk || surf == null || !surf.isValid) return
        val p = player
        if (p != null) {
            runCatching { p.setSurface(surf) }
            // 预载时没有 surface：正被按下（wantPlay）就在此刻起播，等首帧到了再亮层
            if (wantPlay) resumeOnSurface(p)
            return
        }
        if (openingUri != null) return
        pendingUri?.let { open(it, pendingMuted, pendingLoop, pendingAutoStart) }
    }

    /** 隐藏预载的播放器拿到 surface 后起播；等首帧（或超时兜底）再放行闸门 */
    private fun resumeOnSurface(p: MediaPlayer) {
        when (phase) {
            Phase.READY, Phase.PAUSED -> startWarming(p)
            Phase.PLAYING -> {
                isPlaying = true
                applyVolume(p, pendingMuted)
                runCatching { if (!p.isPlaying) p.start() }
                pcmStartFrom(p.currentPosition.toLong())
                if (renderedOnce) fireGate()
            }
            else -> {}
        }
    }

    private fun startWarming(p: MediaPlayer) {
        phase = Phase.WARMING
        renderedOnce = false
        isPlaying = true
        applyVolume(p, pendingMuted)
        runCatching { p.start() }
        pcmStartFrom(p.currentPosition.toLong())
        handler.removeCallbacks(warmTimeout)
        handler.postDelayed(warmTimeout, 400L)
    }

    /**
     * 开始播放。几何（x/y/w/h）由调用方摆好，这里只管开始。
     * [muted] 实况用静音，视频用原声。
     * [onFirstFrame] 这一层真正可以亮相的时机：新片段的首帧已经上屏，或者等超时。
     */
    fun play(
        uri: Uri,
        muted: Boolean,
        loop: Boolean = false,
        onFirstFrame: (() -> Unit)? = null,
        onEnd: (() -> Unit)? = null
    ) {
        endListener = onEnd
        pendingUri = uri
        pendingMuted = muted
        pendingLoop = loop
        pendingAutoStart = true
        wantPlay = true
        armGate(onFirstFrame)
        val p = player
        if (p != null && loadedUri == uri) {
            applyVolume(p, muted)
            // 淡出收尾途中又按下了：取消淡出，从 0 重播（等 seek 完成再起播，避免从片尾继续）
            if (parking) {
                cancelAlphaAnim()
                applyLayerAlpha(0f)
                parking = false
                isPlaying = true
                phase = Phase.SEEKING
                waitSeek = true
                runCatching {
                    if (p.isPlaying) p.pause()
                    p.seekTo(0)
                }
                return
            }
            // 隐藏预载好的 player 此刻还没拿到 surface（TextureView 刚 VISIBLE）：
            // 等 onSurfaceTextureAvailable → attach() 里再起播
            if (!surfaceOk) {
                isPlaying = true
                return
            }
            when (phase) {
                Phase.READY -> {
                    isPlaying = true
                    if (renderedOnce) {
                        // 首帧已经画在 Surface 上（被 alpha 0 藏着）：按下就是一次 start + 立刻淡入
                        phase = Phase.PLAYING
                        runCatching { p.start() }
                        pcmStartFrom(p.currentPosition.toLong())
                        fireGate()
                    } else {
                        // 只 prepare 过、还没出过帧：起播并等首帧上屏再亮层
                        startWarming(p)
                    }
                }
                Phase.WARMING -> {
                    // 预热正在跑：别重新 start，等 VIDEO_RENDERING_START 回调后直接放行并出声
                    isPlaying = true
                    applyVolume(p, muted)
                }
                Phase.PLAYING, Phase.PREPARED -> {
                    isPlaying = true
                    if (!pcmTrack.let { it != null && it.playState == AudioTrack.PLAYSTATE_PLAYING }) {
                        pcmStartFrom(p.currentPosition.toLong())
                    }
                    if (renderedOnce) fireGate()
                }
                Phase.PAUSED -> {
                    isPlaying = true
                    phase = Phase.PLAYING
                    runCatching { p.start() }
                    pcmStartFrom(p.currentPosition.toLong())
                    if (renderedOnce) fireGate()
                }
                Phase.ENDED -> {
                    isPlaying = true
                    phase = Phase.SEEKING
                    waitSeek = true
                    runCatching { p.seekTo(0) }
                }
                Phase.SEEKING -> {
                    isPlaying = true
                }
                Phase.IDLE, Phase.OPENING -> {
                    isPlaying = true
                }
            }
            return
        }
        // 后台正在为这一段建播放器（setDataSource 还没回来）：别另开一个，
        // 直接把意图记下来，prepareAsync 完就起播
        if (openingUri == uri) {
            isPlaying = true
            return
        }
        isPlaying = true
        // Surface 还没 ready（刚 addView 的那一帧）：先记着，surfaceCreated 里再真开
        if (!surfaceOk) return
        open(uri, muted, loop, autoStart = true)
    }

    /** 装上闸门：等首帧，等不到就超时放行 */
    private fun armGate(cb: (() -> Unit)?) {
        revealGate = cb
        gateSteps = 0
        handler.removeCallbacks(gateTimeout)
        if (cb == null) return
        handler.postDelayed(gateTimeout, gateStepMs)
    }

    private fun cancelGate() {
        revealGate = null
        gateSteps = 0
        handler.removeCallbacks(gateTimeout)
    }

    private fun onGateTimeout() {
        if (revealGate == null) return
        if (!prepared && gateSteps < gateMaxSteps) {
            gateSteps++
            handler.postDelayed(gateTimeout, gateStepMs)
            return
        }
        fireGate()
    }

    private fun fireGate() {
        val cb = revealGate ?: return
        revealGate = null
        gateSteps = 0
        handler.removeCallbacks(gateTimeout)
        cb()
    }

    /**
     * 预载：把片段准备好、停在第一帧，但不起播（alpha 0 藏着）。
     * 查看器挂上来就调这个 —— 长按那一刻只差一次 start()。
     */
    fun preload(uri: Uri, muted: Boolean) {
        if (wake == null) wake = AudioKeepAlive().also { it.start() }
        if (loadedUri == uri && player != null) return
        if (openingUri == uri) return
        pendingUri = uri
        pendingMuted = muted
        pendingLoop = false
        pendingAutoStart = false
        wantPlay = false
        isPlaying = false
        endListener = null
        cancelGate()
        cancelAlphaAnim()
        parking = false
        applyLayerAlpha(0f)
        // 查看器隐藏着实况层预载时 surface 还没建好：MediaPlayer 不挂 surface 也能 prepareAsync，
        // 等按下亮出层、SurfaceTexture 可用后再 setSurface + start（见 attach）。
        open(uri, muted, false, autoStart = false)
    }

    /** 这一层里装着/正在装的是不是这一段 */
    fun holds(uri: Uri): Boolean = loadedUri == uri || openingUri == uri

    /** 收起来待命：surface 和播放器都留着，只是透明 */
    fun park(animated: Boolean = false, onDone: (() -> Unit)? = null) {
        cancelGate()
        cancelAlphaAnim()
        if (!animated) {
            parking = false
            applyLayerAlpha(0f)
            onDone?.invoke()
            return
        }
        parking = true
        val startA = layerAlpha
        val anim = ValueAnimator.ofFloat(startA, 0f)
        anim.duration = 170L
        anim.interpolator = AccelerateInterpolator()
        anim.addUpdateListener { applyLayerAlpha(it.animatedValue as Float) }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (alphaAnim === anim) {
                    alphaAnim = null
                    applyLayerAlpha(0f)
                    parking = false
                    onDone?.invoke()
                }
            }
        })
        alphaAnim = anim
        anim.start()
    }

    /**
     * 重新显示（首帧已上屏）。
     * 默认 140ms 淡入，和 iOS 按下实况的手感一致；
     * HDR 视频首次起播时海报是 SDR 帧、视频是 HDR 帧，亮度差较大，调用方传更长的时长做匀速交叉淡入，
     * 避免 140ms 的急缓出看起来像"啪"地一下闪亮起来。
     */
    fun reveal(animated: Boolean = true, durationMs: Long = 140L) {
        cancelAlphaAnim()
        if (!animated) {
            applyLayerAlpha(1f)
            return
        }
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = durationMs.coerceAtLeast(80L)
        anim.interpolator = if (durationMs > 200L) android.view.animation.LinearInterpolator() else DecelerateInterpolator()
        anim.addUpdateListener { applyLayerAlpha(it.animatedValue as Float) }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (alphaAnim === anim) {
                    alphaAnim = null
                    applyLayerAlpha(1f)
                }
            }
        })
        alphaAnim = anim
        anim.start()
    }

    /** 静音就是音量归零：保留音频轨（时钟照走，起播才快），只是听不见 */
    private fun applyVolume(p: MediaPlayer, muted: Boolean) {
        cancelVolumeAnim()
        currentGain = if (muted) 0f else 1f
        // lpcm 实况：系统 MediaPlayer 没有音频输出，声音由 AudioTrack 负责，视频播放器恒静音
        val nativeGain = if (pcmAudio != null) 0f else currentGain
        runCatching { p.setVolume(nativeGain, nativeGain) }
        pcmTrack?.let { t -> runCatching { t.setVolume(currentGain) } }
    }

    /** 建一条装好整段 lpcm 的静态音轨（懒建，失败就保持无声） */
    private fun ensurePcmTrack(): AudioTrack? {
        pcmTrack?.let { return it }
        val a = pcmAudio ?: return null
        val t = a.createTrack() ?: return null
        pcmTrack = t
        return t
    }

    private fun pcmStartFrom(positionMs: Long) {
        val a = pcmAudio ?: return
        if (pendingMuted) return
        val t = ensurePcmTrack() ?: return
        val frame = ((positionMs.coerceAtLeast(0L) * a.sampleRate) / 1000L).toInt()
            .coerceIn(0, a.pcm.size / (2 * a.channels))
        // 每一步单独兜：静态轨第一次还没 play 时 pause/stop 会抛，不能连坐后面的步
        runCatching { t.pause() }
        runCatching { t.stop() }
        runCatching { t.reloadStaticData() }
        runCatching { t.setVolume(currentGain) }
        runCatching { t.setPlaybackHeadPosition(frame) }
        runCatching { t.play() }
    }

    private fun pcmPause() {
        pcmTrack?.let { runCatching { it.pause() } }
    }

    private fun releasePcmTrack() {
        pcmTrack?.let { t ->
            runCatching { t.pause() }
            runCatching { t.stop() }
            runCatching { t.release() }
        }
        pcmTrack = null
    }

    private fun cancelVolumeAnim() {
        volumeAnim?.cancel()
        volumeAnim = null
    }

    /** 视频静音开关：立即生效，并记住供恢复播放时沿用 */
    fun setMuted(muted: Boolean) {
        pendingMuted = muted
        val p = player
        if (p == null) {
            currentGain = if (muted) 0f else 1f
            return
        }
        applyVolume(p, muted)
        if (!muted && (isPlaying || phase == Phase.PLAYING)) {
            val st = pcmTrack?.playState
            if (st != AudioTrack.PLAYSTATE_PLAYING) pcmStartFrom(p.currentPosition.toLong())
        }
    }

    private fun slideVolume(p: MediaPlayer, to: Float, ms: Long, onEnd: (() -> Unit)? = null) {
        cancelVolumeAnim()
        val from = currentGain
        if (ms <= 0L || abs(from - to) < 0.001f) {
            currentGain = to
            runCatching { p.setVolume(to, to) }
            onEnd?.invoke()
            return
        }
        val a = ValueAnimator.ofFloat(from, to)
        a.duration = ms
        a.interpolator = DecelerateInterpolator()
        a.addUpdateListener {
            currentGain = it.animatedValue as Float
            runCatching { p.setVolume(currentGain, currentGain) }
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (volumeAnim !== a) return
                volumeAnim = null
                currentGain = to
                runCatching { p.setVolume(to, to) }
                onEnd?.invoke()
            }
        })
        volumeAnim = a
        a.start()
    }

    /**
     * 开一段：**建播放器 + setDataSource 全部在后台线程**，主线程只做 setSurface + prepareAsync。
     * 后台回来时用 [openGen] 对号，晚到的旧片直接释放。
     */
    private fun open(uri: Uri, muted: Boolean, loop: Boolean, autoStart: Boolean) {
        release()
        handler.removeCallbacks(warmTimeout)
        phase = Phase.OPENING
        openingUri = uri
        val gen = openGen
        val app = context.applicationContext
        opener.execute {
            val p = runCatching { MediaPlayer() }.getOrNull()
            // 苹果实况的 MOV 可能带私有元数据轨导致系统解复用器整段拒收；
            // 实况层先拿只含视频轨的缓存副本给 MediaPlayer，音频仍从原文件抽（PcmAudio）。
            val playbackUri = if (useTexture) {
                runCatching { com.heifviewer.MotionPhoto.videoOnly(app, uri) }.getOrDefault(uri)
            } else uri
            val ok = p != null && runCatching {
                when (playbackUri.scheme) {
                    "file" -> p.setDataSource(playbackUri.path)
                    "content" -> p.setDataSource(app, playbackUri)
                    else -> p.setDataSource(playbackUri.toString())
                }
            }.isSuccess
            // 实况层顺手看是不是苹果 lpcm 音轨；普通视频不做这步
            val pcm = if (ok && useTexture) runCatching { PcmAudio.load(app, uri) }.getOrNull() else null
            handler.post {
                openingUri = null
                if (p == null || !ok || gen != openGen) {
                    p?.let { runCatching { it.release() } }
                    return@post
                }
                releasePcmTrack()
                pcmAudio = pcm
                player = p
                loadedUri = uri
                phase = Phase.PREPARED
                p.setOnPreparedListener {
                    prepared = true
                    it.isLooping = loop
                    it.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                    applyVolume(it, muted)
                    if (wantPlay || autoStart) {
                        if (wantPlay && !surfaceOk) {
                            // 隐藏预载还没亮层就被按下：等 surface 回调里唱起
                            phase = Phase.READY
                            isPlaying = true
                            applyVolume(it, pendingMuted)
                        } else {
                            phase = Phase.PLAYING
                            isPlaying = true
                            runCatching { it.start() }
                            pcmStartFrom(it.currentPosition.toLong())
                        }
                    } else {
                        // 预载：只 prepare，不挂 surface 也不渲染首帧。
                        // 渲染首帧/挂视频层会让部分系统把窗口识别为视频场景并锁 60Hz；
                        // 按下亮层后再 setSurface + start，等首帧上屏才淡入（见 attach/startWarming）。
                        phase = Phase.READY
                        renderedOnce = false
                        isPlaying = false
                        applyVolume(it, true)
                    }
                }
                p.setOnInfoListener { mp, what, _ ->
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) onFrameRendered(mp)
                    true
                }
                p.setOnCompletionListener {
                    isPlaying = false
                    wantPlay = false
                    phase = Phase.ENDED
                    endListener?.invoke()
                }
                p.setOnSeekCompleteListener {
                    onSeekComplete()
                }
                p.setOnErrorListener { _, what, extra ->
                    android.util.Log.w("MotionPlayer", "error what=$what extra=$extra")
                    // 错误不等于"播完"：回调 endListener 会让界面误以为播到结尾
                    isPlaying = false
                    prepared = false
                    phase = Phase.IDLE
                    renderGateOnError()
                    true
                }
                runCatching {
                    val s = if (useTexture) videoSurface else surfaceView?.holder?.surface
                    if (surfaceOk && s != null && s.isValid) p.setSurface(s)
                    p.prepareAsync()
                }.onFailure {
                    android.util.Log.w("MotionPlayer", "open failed: ${it.message}")
                    isPlaying = false
                    release()
                }
            }
        }
    }

    private fun renderGateOnError() {
        // 出错时也别让闸门卡死：直接把层放行，让调用方看到错误态/静态照片
        fireGate()
    }

    private fun onFrameRendered(mp: MediaPlayer) {
        renderedOnce = true
        handler.removeCallbacks(warmTimeout)
        when (phase) {
            Phase.WARMING -> {
                if (wantPlay) {
                    phase = Phase.PLAYING
                    isPlaying = true
                    applyVolume(mp, pendingMuted)
                    pcmStartFrom(mp.currentPosition.toLong())
                    fireGate()
                } else {
                    runCatching { mp.pause() }
                    isPlaying = false
                    phase = Phase.READY
                }
            }
            Phase.PLAYING -> fireGate()
            else -> {}
        }
    }

    private fun onSeekComplete() {
        onScrubSeekComplete()
        val cb = seekCb
        seekCb = null
        if (cb != null) {
            cb()
            if (phase != Phase.SEEKING || !waitSeek) return
        }
        if (phase != Phase.SEEKING || !waitSeek) return
        waitSeek = false
        val p = player ?: return
        if (wantPlay) {
            applyVolume(p, pendingMuted)
            runCatching { p.start() }
            pcmStartFrom(p.currentPosition.toLong())
            isPlaying = true
            phase = Phase.PLAYING
            fireGate()
        } else {
            isPlaying = false
            renderedOnce = true
            phase = Phase.READY
        }
    }

    /**
     * 播完/松手后的归零：暂停并 seek 到第 0 帧，等 seek 真正完成才标 ready。
     * 不能在 seek 还在路上时让用户按下就 start —— 那会从片尾/半路继续，看起来就是卡一下。
     */
    fun rewind() {
        cancelGate()
        wantPlay = false
        isPlaying = false
        pcmPause()
        val p = player ?: return
        runCatching { if (p.isPlaying) p.pause() }
        phase = Phase.SEEKING
        waitSeek = true
        runCatching { p.seekTo(0) }
    }

    fun pause(fadeMs: Long = 0L) {
        val p = player
        val wasPlaying = isPlaying || phase == Phase.PLAYING || phase == Phase.WARMING
        isPlaying = false
        wantPlay = false
        if (phase == Phase.PLAYING || phase == Phase.WARMING) phase = Phase.PAUSED
        pcmPause()
        if (p == null) return
        if (fadeMs > 0L && wasPlaying && !pendingMuted) {
            // 先让声音在百毫秒内淡掉，再真正停帧：硬切音量在安静段听起来像「咔」一下
            slideVolume(p, 0f, fadeMs) {
                if (!wantPlay && !isPlaying) runCatching { if (p.isPlaying) p.pause() }
            }
        } else {
            cancelVolumeAnim()
            runCatching { if (p.isPlaying) p.pause() }
        }
    }

    fun resume() {
        val p = player ?: return
        cancelVolumeAnim()
        applyVolume(p, pendingMuted)
        runCatching { if (!p.isPlaying) p.start() }
        pcmStartFrom(p.currentPosition.toLong())
        isPlaying = true
        wantPlay = true
        phase = Phase.PLAYING
    }

    fun stop() {
        cancelGate()
        cancelAlphaAnim()
        cancelVolumeAnim()
        seekCb = null
        preferredFps = 0f
        currentGain = 1f
        parking = false
        handler.removeCallbacks(warmTimeout)
        wake?.release()
        wake = null
        isPlaying = false
        wantPlay = false
        endListener = null
        pendingUri = null
        loadedUri = null
        phase = Phase.IDLE
        cancelScrub()
        scrubSeekInFlight = false
        scrubInFlightExact = false
        release()
    }

    private fun release() {
        // 在途的 open 全部作废：后台回来时会看到 gen 对不上，自己释放掉。
        openGen++
        scrubDecoder?.stop()
        scrubDecoder = null
        scrubUsingDecoder = false
        scrubSurfaceDetached = false
        openingUri = null
        handler.removeCallbacks(warmTimeout)
        releasePcmTrack()
        pcmAudio = null
        player?.let { p ->
            runCatching { p.setOnErrorListener(null) }
            runCatching { p.setOnCompletionListener(null) }
            runCatching { p.setOnPreparedListener(null) }
            runCatching { p.setOnInfoListener(null) }
            runCatching { p.setOnSeekCompleteListener(null) }
            runCatching { if (p.isPlaying) p.stop() }
            runCatching { p.reset() }
            runCatching { p.release() }
        }
        player = null
        loadedUri = null
        prepared = false
        renderedOnce = false
        waitSeek = false
        scrubSeekInFlight = false
        scrubInFlightExact = false
        scrubExactMs = null
        scrubExactDone = null
        scrubActive = false
        scrubLatestMs = Long.MIN_VALUE
        scrubLastKeyframeMs = Long.MIN_VALUE
        scrubToken++
        scrubUsingDecoder = false
        scrubSurfaceDetached = false
        phase = Phase.IDLE
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    /** 播到哪儿了（毫秒）与总长，给进度条用 */
    fun position(): Long = player?.let { runCatching { it.currentPosition.toLong() }.getOrDefault(0L) } ?: 0L
    fun duration(): Long = player?.let { runCatching { it.duration.toLong() }.getOrDefault(0L) } ?: 0L

    fun seekTo(ms: Long) {
        player?.let { runCatching { it.seekTo(ms.toInt()) } }
    }

    /** 开始拖动进度条：重置拖动 seek 状态；能直出 Surface 时启动独立逐帧解码器 */
    fun beginScrub() {
        scrubActive = true
        scrubLatestMs = Long.MIN_VALUE
        scrubLastKeyframeMs = Long.MIN_VALUE
        scrubExactMs = null
        scrubExactDone = null
        scrubToken++
        stopScrubDecoder(reattach = true)

        // TextureView（实况层）不参与视频拖动；普通视频页走独立硬解直出，跟手逐帧
        if (useTexture || !surfaceOk || !prepared) return
        val surf = surfaceView?.holder?.surface ?: return
        val p = player ?: return
        val u = loadedUri ?: return
        if (!surf.isValid) return
        val startMs = position()
        val detached = runCatching { p.setSurface(null) }.isSuccess
        if (!detached) return
        scrubSurfaceDetached = true
        val token = scrubToken
        val dec = VideoScrubDecoder(context, u, surf, startMs) {
            onScrubDecoderFailed(token)
        }
        scrubDecoder = dec
        scrubUsingDecoder = true
        runCatching { dec.start() }.onFailure {
            scrubDecoder = null
            scrubUsingDecoder = false
            reattachPlayerSurface()
        }
    }

    /** 拖动中：记录最新目标；逐帧解码器直接吃最新位置，回退路径串行发关键帧 seek */
    fun scrubTo(ms: Long) {
        if (!prepared) return
        val v = ms.coerceAtLeast(0L)
        scrubLatestMs = v
        if (scrubUsingDecoder) {
            scrubDecoder?.setTarget(v)
            return
        }
        pumpScrubSeek()
    }

    /** 松手：停掉拖动解码器、把 Surface 还给 MediaPlayer，再精确 seek 到位并回调 */
    fun endScrub(ms: Long, onDone: (() -> Unit)? = null) {
        val v = ms.coerceAtLeast(0L)
        scrubToken++
        scrubActive = false
        scrubLatestMs = v
        scrubExactMs = v
        scrubExactDone = onDone
        if (scrubUsingDecoder) {
            val dec = scrubDecoder
            scrubDecoder = null
            scrubUsingDecoder = false
            dec?.stop()
            reattachPlayerSurface()
        }
        pumpScrubSeek()
    }

    /** 取消拖动（ACTION_CANCEL）：丢掉未发出的拖动目标和精确回调 */
    fun cancelScrub() {
        scrubActive = false
        scrubLatestMs = Long.MIN_VALUE
        scrubLastKeyframeMs = Long.MIN_VALUE
        scrubExactMs = null
        scrubExactDone = null
        scrubToken++
        stopScrubDecoder(reattach = true)
    }

    private fun onScrubDecoderFailed(token: Int) {
        if (token != scrubToken) return
        val dec = scrubDecoder
        scrubDecoder = null
        scrubUsingDecoder = false
        dec?.stop()
        reattachPlayerSurface()
        scrubLastKeyframeMs = Long.MIN_VALUE
        if (!scrubActive && scrubExactMs == null) return
        pumpScrubSeek()
    }

    private fun stopScrubDecoder(reattach: Boolean) {
        val dec = scrubDecoder
        scrubDecoder = null
        scrubUsingDecoder = false
        dec?.stop()
        if (reattach) reattachPlayerSurface()
    }

    private fun reattachPlayerSurface() {
        if (!scrubSurfaceDetached) return
        scrubSurfaceDetached = false
        val p = player ?: return
        val surf = if (useTexture) videoSurface else surfaceView?.holder?.surface
        if (surf != null && surf.isValid && surfaceOk) {
            runCatching { p.setSurface(surf) }
        }
    }

    private fun pumpScrubSeek() {
        if (scrubUsingDecoder) return
        val p = player
        if (p == null || !prepared) {
            // 播放器还没准备好：松手回调也别卡死，直接通知调用方
            val cb = scrubExactDone
            scrubExactDone = null
            scrubExactMs = null
            cb?.invoke()
            return
        }
        if (scrubSeekInFlight) return
        val dur = duration().coerceAtLeast(0L)
        fun clamp(ms: Long): Long = if (dur > 0L) ms.coerceIn(0L, dur) else ms.coerceAtLeast(0L)
        val exact = scrubExactMs
        if (exact != null) {
            scrubExactMs = null
            scrubSeekInFlight = true
            scrubInFlightExact = true
            runCatching { p.seekTo(clamp(exact), MediaPlayer.SEEK_CLOSEST) }
                .onFailure {
                    scrubSeekInFlight = false
                    scrubInFlightExact = false
                    val cb = scrubExactDone
                    scrubExactDone = null
                    cb?.invoke()
                }
            return
        }
        if (!scrubActive) return
        val target = scrubLatestMs
        if (target == Long.MIN_VALUE) return
        scrubLatestMs = Long.MIN_VALUE
        if (target == scrubLastKeyframeMs) return
        scrubLastKeyframeMs = target
        scrubSeekInFlight = true
        scrubInFlightExact = false
        runCatching { p.seekTo(clamp(target), MediaPlayer.SEEK_PREVIOUS_SYNC) }
            .onFailure {
                scrubSeekInFlight = false
                scrubInFlightExact = false
                pumpScrubSeek()
            }
    }

    private fun onScrubSeekComplete() {
        if (!scrubSeekInFlight) return
        val wasExact = scrubInFlightExact
        scrubSeekInFlight = false
        scrubInFlightExact = false
        if (wasExact) {
            val cb = scrubExactDone
            scrubExactDone = null
            cb?.invoke()
        }
        if (!scrubUsingDecoder) pumpScrubSeek()
    }

    /** 带完成回调的 seek：拖完进度条再恢复播放时等帧真正落位 */
    fun seekTo(ms: Long, onDone: (() -> Unit)?) {
        val p = player
        if (p == null) {
            onDone?.invoke()
            return
        }
        seekCb = onDone
        runCatching { p.seekTo(ms.toInt()) }.onFailure {
            seekCb = null
            onDone?.invoke()
        }
    }

    /**
     * 把这块覆盖层摆到照片当前所在的屏幕矩形上。
     *
     * 基准矩形改变才改 layout（SurfaceView 尺寸跟着照片矩形走，缓冲区不频繁重分配）；
     * 按下实况那 1.8% 的微放大（<4% 的等比变化）走 SurfaceControl 的 scale/position 事务，
     * 不触发布局，也不打断视频输出。
     */
    fun placeAt(x: Float, y: Float, w: Float, h: Float) {
        if (w < 1f || h < 1f) return
        if (basePlaced && baseRect.width() > 1f && baseRect.height() > 1f &&
            abs(w - baseRect.width()) <= baseRect.width() * 0.04f &&
            abs(h - baseRect.height()) <= baseRect.height() * 0.04f &&
            abs(x - baseRect.left) <= baseRect.width() * 0.03f &&
            abs(y - baseRect.top) <= baseRect.height() * 0.03f
        ) {
            applySpatial(w / baseRect.width(), h / baseRect.height(), x, y)
            return
        }
        baseRect.set(x, y, x + w, y + h)
        basePlaced = true
        // 放大后照片矩形可能伸出屏幕外（left/top 为负，宽高大于屏）：不能把负坐标夹成 0，
        // 否则实况层会被摆到 (0,0)+w×h，和照片整体错开一个 -left/-top 的距离。
        // FrameLayout 支持负 margin，SurfaceView 图层会跟着摆到正确位置。
        val ix = Math.round(x)
        val iy = Math.round(y)
        val iw = Math.round(w).coerceAtLeast(1)
        val ih = Math.round(h).coerceAtLeast(1)
        val lp = (layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(iw, ih, Gravity.TOP or Gravity.START).also { layoutParams = it }
        lp.gravity = Gravity.TOP or Gravity.START
        if (lp.leftMargin != ix || lp.topMargin != iy || lp.width != iw || lp.height != ih) {
            lp.leftMargin = ix
            lp.topMargin = iy
            lp.width = iw
            lp.height = ih
            layoutParams = lp
        }
        // 换页/旋转后恢复恒等变换（等一帧拿到新位置再摆）
        post { applySpatial(1f, 1f, baseRect.left, baseRect.top) }
    }

    /** 视频播放时强制重设基准矩形（新视频开始/旋转后），不走「小变化走事务」那条捷径 */
    fun setBaseRect(x: Float, y: Float, w: Float, h: Float) {
        basePlaced = false
        baseRect.setEmpty()
        placeAt(x, y, w, h)
    }

    /**
     * 视频层专用：把 SurfaceView 自身布局到目标矩形（像素取整）。
     *
     * 不能用 SurfaceControl.setScale 缩放视频层：SurfaceView 在宿主窗口上是一个
     * 透明挖洞区域，窗口只会挖出 View 布局那么大的洞 —— 把图层放大后超出洞的部分
     * 会被窗口内容挡住（放大后上半/下半露的是背后的静态海报，和视频帧对不上，
     * 看起来就是横向断层/错位）。所以缩放/平移直接改 View 布局，让挖洞区域跟着走。
     */
    fun setVideoBounds(x: Float, y: Float, w: Float, h: Float) {
        if (w < 1f || h < 1f) return
        val ix = Math.round(x)
        val iy = Math.round(y)
        val iw = Math.round(w).coerceAtLeast(1)
        val ih = Math.round(h).coerceAtLeast(1)
        val lp = (layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(iw, ih, Gravity.TOP or Gravity.START)
        val same = lp.gravity == (Gravity.TOP or Gravity.START) &&
                lp.leftMargin == ix && lp.topMargin == iy &&
                lp.width == iw && lp.height == ih
        if (same) return
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = ix
        lp.topMargin = iy
        lp.width = iw
        lp.height = ih
        layoutParams = lp
        baseRect.set(x, y, x + w, y + h)
        basePlaced = true
    }

    /**
     * 视频播放中跟随照片的缩放/平移：基准矩形不动，只发 SurfaceControl 变换。
     * SurfaceView 缓冲区不重分配，所以捏合/双击缩放时视频帧不断、不掉帧。
     */
    fun transformTo(rect: RectF) {
        if (!basePlaced || baseRect.width() <= 1f || baseRect.height() <= 1f) return
        val sx = rect.width() / baseRect.width()
        val sy = rect.height() / baseRect.height()
        applySpatial(sx, sy, rect.left, rect.top)
    }

    fun resetTransform() {
        if (!basePlaced) return
        applySpatial(1f, 1f, baseRect.left, baseRect.top)
    }

    private fun applySpatial(sx: Float, sy: Float, x: Float, y: Float) {
        if (!basePlaced) return
        if (useTexture) {
            // TextureView 走普通 View 变换：以中心为轴缩放，再平移到目标矩形中心
            pivotX = width / 2f
            pivotY = height / 2f
            scaleX = sx
            scaleY = sy
            val lp = layoutParams as? FrameLayout.LayoutParams
            val left = lp?.leftMargin?.toFloat() ?: 0f
            val top = lp?.topMargin?.toFloat() ?: 0f
            val w = baseRect.width() * sx
            val h = baseRect.height() * sy
            translationX = (x + w / 2f) - (left + width / 2f)
            translationY = (y + h / 2f) - (top + height / 2f)
            return
        }
        val sc = (if (surfaceOk) surfaceView?.surfaceControl else null) ?: return
        if (!sc.isValid) return
        val loc = IntArray(2)
        getLocationInWindow(loc)
        // SC 以图层左上角为轴缩放：把缩放后的图层平移到目标屏幕位置
        val tx = loc[0] + (x - baseRect.left)
        val ty = loc[1] + (y - baseRect.top)
        runCatching {
            SurfaceControl.Transaction()
                .setScale(sc, sx, sy)
                .setPosition(sc, tx, ty)
                .apply()
        }
    }
}

/**
 * 常驻静音轨：给实况保一条开着的音频输出流。
 *
 * 实况是带声音的，而 MediaPlayer 的视频时钟跟着音频走。片段一切换播放状态，
 * 音频轨就被冲刷、音频 HAL 要重新 open（真机实测 137~175ms），画面因此在按下后
 * 固定冻结这么久。这里长期喂一条静音流，把输出流占住，HAL 不再关，
 * 真正播放时就没有这段空窗 —— 画面按下即动，声音也不用等。
 *
 * 只在查看器里有实况页时存在，离开就 release。
 */
private class AudioKeepAlive {
    private var at: android.media.AudioTrack? = null
    private var th: Thread? = null
    @Volatile private var run = true
    fun start() {
        val rate = 48000
        val min = android.media.AudioTrack.getMinBufferSize(rate, android.media.AudioFormat.CHANNEL_OUT_STEREO, android.media.AudioFormat.ENCODING_PCM_16BIT)
        val buf = (min.coerceAtLeast(4096) * 4)
        val t = runCatching {
            android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(buf)
                .setTransferMode(android.media.AudioTrack.MODE_STREAM).build()
        }.getOrNull() ?: return
        at = t
        t.play()
        val n = ByteArray(4800 * 4)
        th = Thread {
            while (run) {
                val w = runCatching { t.write(n, 0, n.size) }.getOrDefault(-1)
                if (w < 0) break
            }
        }.apply { isDaemon = true; name = "live-audio-keepalive"; start() }
    }
    fun release() {
        run = false
        runCatching { th?.join(200) }
        runCatching { at?.stop() }
        runCatching { at?.release() }
        at = null
    }
}


/**
 * 视频首帧过渡幕布：画在窗口 View 层（视频 SurfaceView 之上）。
 *
 * SurfaceView 是"挖洞透出"的独立图层，不能对它自己做 0→1 的 alpha 动画：
 * 半透明时洞下面透出来的不是窗口里的海报，而是查看器窗口后面的相册网格。
 * 所以视频层永远保持不透明，首帧前先用海报把洞盖住，首帧上来后把视频层直接置为不透明，
 * 再让这层海报幕布淡出——视觉上仍是海报→视频的交叉淡入，但不会再漏出相册。
 */
class VideoCurtainView(context: Context) : View(context) {
    private var poster: Bitmap? = null
    private val dst = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    fun show(bmp: Bitmap, rect: RectF) {
        animate().cancel()
        poster = bmp
        dst.set(rect)
        alpha = 1f
        visibility = VISIBLE
        invalidate()
    }

    fun updateRect(rect: RectF) {
        if (visibility != VISIBLE) return
        if (dst.left == rect.left && dst.top == rect.top && dst.right == rect.right && dst.bottom == rect.bottom) return
        dst.set(rect)
        invalidate()
    }

    fun fadeOut(durationMs: Long) {
        if (visibility != VISIBLE) return
        animate().cancel()
        val ms = durationMs.coerceAtLeast(80L)
        animate().alpha(0f).setDuration(ms)
            .setInterpolator(if (ms > 200L) android.view.animation.LinearInterpolator() else DecelerateInterpolator())
            .withEndAction {
                if (alpha < 0.02f) {
                    visibility = GONE
                    poster = null
                }
            }.start()
    }

    fun hideNow() {
        animate().cancel()
        alpha = 0f
        visibility = GONE
        poster = null
    }

    override fun onDraw(canvas: Canvas) {
        val b = poster ?: return
        if (b.isRecycled || dst.width() < 1f || dst.height() < 1f) return
        canvas.drawBitmap(b, null, dst, paint)
    }
}
