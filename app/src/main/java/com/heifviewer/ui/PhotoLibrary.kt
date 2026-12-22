package com.heifviewer.ui

import android.content.Context
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import com.heifviewer.HeifLoader
import com.heifviewer.HeifNative
import java.io.File

data class Photo(
    val uri: Uri,
    val name: String,
    val aspect: Float = 1.5f,
    /** 拍摄时间：EXIF DateTimeOriginal（平台读不到时走原生元数据，见 [shotMillis]），未知为 0 */
    val takenAt: Long = 0L,
    /** 文件"进到这台设备/这个相册库"的时间，来源见 [addedSrc] */
    val addedAt: Long = 0L,
    /** [addedAt] 是哪一档给的，详情卡里跟着一起显示，出问题时一眼能看出断在哪一层 */
    val addedSrc: Int = ADDED_SRC_NONE,
    /**
     * 收藏键（[Favorites.key] 的那一套"卷:相对路径"）。
     *
     * 建实例时算好一次：图库给的是 SAF 的 content://，最近删除给的是 trash 里的 file://，
     * 两种都归到同一个键上，网格画爱心才是同一套判断，也不用每帧去解析 URI。
     */
    val favKey: String = Favorites.key(uri.toString()),
    /**
     * 这一张躺在哪个物理目录里（相对扫盘根目录的路径，根目录自己就是空串）。
     * 「精选集」直接把物理目录当组，就靠这个字段分组 —— 不去猜 URI 里的路径，
     * SAF 的 documentId、file:// 的绝对路径两种来源都在扫盘那一刻填好。
     */
    val dirKey: String = "",
    /** 上面那个目录的最后一段，拿来当相簿名字（根目录为空，由相册页补成所选文件夹的名字） */
    val dirName: String = "",
    /**
     * 这是不是一段视频（.mp4 / .mov / .livp 里抽出来的那段）。
     *
     * 视频和照片在相册里是同一等公民：同一个网格、同一个查看器、同一套左右滑。
     * 唯一的区别是格子右下角有"时长"、点开播而不是看。
     */
    val isVideo: Boolean = false,
    /**
     * 实况照片的动态片段绝对路径（没解到就是空串）。
     *
     * 两种来源都归到这里：
     *  - iPhone 直出的一对：`IMG_0001.HEIC` + `IMG_0001.MOV`（同目录同基名）；
     *  - iOS"导出未修改原片"给的单个 `.livp`（其实是个 zip，里面是同一对）。
     */
    val motionPath: String = "",
    /** 视频时长（毫秒），只有 [isVideo] 有意义；0 = 还没读到 */
    val durationMs: Long = 0L
) {
    /**
     * 这一张当前用哪一档缩略图、对应哪张位图。
     *
     * 是**每帧绘制路径上的缓存**：格子每帧都要取一次图，如果每次都去 LRU 里
     * 拼 key 查一遍，120Hz 下每秒就是几千次字符串分配，光 GC 就把帧吃掉。
     * 存在 Photo 上还有个好处：重新扫盘会生成新的 Photo 实例，缓存自然失效。
     */
    @Volatile
    var thumbTier: Int = -1
    @Volatile
    var thumb: android.graphics.Bitmap? = null

    /**
     * 这张图**解码完成**的时刻（uptimeMillis，0 = 还没好）。
     *
     * 只给"慢一格"用：图是当着用户的面解出来的，就淡进来 250ms，避免硬"啪"一下；
     * 而预载已经解好、进屏幕时早就过了这个窗口，就按原样直接落格 —— 看上去像它本来就在那儿。
     */
    @Volatile
    var arrivedAt: Long = 0L
}

/** [Photo.addedSrc]：添加时间到底是从哪一层拿到的 */
const val ADDED_SRC_NONE = 0
/** MediaStore 的 date_added —— 文件第一次被媒体库收录的时刻，唯一真正的"添加" */
const val ADDED_SRC_MEDIA = 1
/** 文件系统的落地时刻（ctime / birth），只在它确实晚于 mtime 时才采信 */
const val ADDED_SRC_STAT = 2
/** 本应用自己的账本：这张图第一次被我们扫到的时刻 */
const val ADDED_SRC_SELF = 3

/**
 * 相册数据源：只做"这个文件夹里有哪些 HEIF"和"每张的宽高比"两件事。
 *
 * 目录仍然是 SAF 选的，但部分 ROM 的目录树查询会返回 0 行，所以拿到路径后
 * 直接按文件系统遍历；拿不到真实路径时退回 SAF 递归。
 */
object PhotoLibrary {

    fun isSupported(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith(".hif") || n.endsWith(".heic") || n.endsWith(".heif") ||
            n.endsWith(".jpg") || n.endsWith(".jpeg")
    }

    /** 视频：和照片一起进网格，只是格子上多一个时长、点开就播 */
    fun isVideoName(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith(".mp4") || n.endsWith(".mov") || n.endsWith(".m4v") ||
            n.endsWith(".livp")
    }

    /** 这个 URI 指向的是不是视频：先看名字，SAF 的 content:// 没有扩展名时再问 mime */
    fun isVideoUri(context: Context, uri: Uri): Boolean {
        val n = uri.lastPathSegment.orEmpty()
        if (isVideoName(n)) return true
        return runCatching {
            context.contentResolver.getType(uri)?.startsWith("video/") == true
        }.getOrDefault(false)
    }

    /**
     * 实况照片的配对：同一目录里"同基名的 .MOV"。
     * iPhone 拍一张实况就是两个文件（HEIC + MOV），搬到安卓上这两个会一起被拷过来。
     * 这里只在**扫盘时**做一次同目录探测，命中就给这张照片挂上动态片段。
     */
    internal fun liveSibling(photo: File): File? {
        val base = photo.name.substringBeforeLast('.')
        val dir = photo.parentFile ?: return null
        for (ext in arrayOf("MOV", "mov", "MP4", "mp4")) {
            val f = File(dir, "$base.$ext")
            if (f.isFile && f.length() > 0) return f
        }
        return null
    }

    /** 反过来问一遍：这个视频是不是"某张照片的动态片段"（同目录同基名照片存在） */
    internal fun isMotionSibling(video: File): Boolean {
        val base = video.name.substringBeforeLast('.')
        val dir = video.parentFile ?: return false
        for (ext in arrayOf("HEIC", "heic", "HIF", "hif", "HEIF", "heif", "JPG", "jpg", "JPEG", "jpeg")) {
            if (File(dir, "$base.$ext").isFile) return true
        }
        return false
    }

    /**
     * `.livp` 解包：它就是个 zip，里面是 `IMG_0001.HEIC` 和 `IMG_0001.MOV`。
     *
     * 解到应用私有缓存（不能污染用户目录），按文件大小+名字做键，解过一次就复用。
     * 返回 (照片, 动态片段)；任一缺失返回 null。
     */
    fun unpackLivp(context: Context, livp: File): Pair<File, File?>? {
        val tag = Integer.toHexString((livp.absolutePath + livp.length()).hashCode())
        val out = File(context.cacheDir, "livp/$tag")
        val marker = File(out, ".done")
        if (!marker.isFile) {
            out.deleteRecursively()
            out.mkdirs()
            runCatching {
                java.util.zip.ZipInputStream(livp.inputStream().buffered()).use { zin ->
                    var e = zin.nextEntry
                    while (e != null) {
                        if (!e.isDirectory) {
                            // 只留下最外层的照片和视频，别让 zip 里的路径穿越出去
                            val name = e.name.substringAfterLast('/')
                            if (name.isNotEmpty()) {
                                File(out, name).outputStream().use { zin.copyTo(it) }
                            }
                        }
                        zin.closeEntry()
                        e = zin.nextEntry
                    }
                }
                marker.writeText("ok")
            }
        }
        val files = out.listFiles() ?: return null
        val pic = files.firstOrNull { isSupported(it.name) } ?: return null
        val mov = files.firstOrNull { it.name.lowercase().endsWith(".mov") }
        return pic to mov
    }

    /** 目录 URI -> 人能读的路径（"primary:Pictures/X" -> "内部存储/Pictures/X"） */
    fun folderLabel(tree: Uri): String = runCatching {
        val id = DocumentsContract.getTreeDocumentId(tree).trimEnd('/')
        when {
            id.startsWith("primary:") -> "内部存储/" + id.removePrefix("primary:")
            id.contains(':') -> id.substringBefore(':') + "/" + id.substringAfter(':')
            else -> id
        }
    }.getOrDefault(tree.toString())

    /**
     * 同一个物理文件夹的规范化键。
     *
     * 系统选择器对同一个目录可能给出不同的 tree URI：外部存储 provider 是
     * `primary:DCIM/X`，下载 / 其它 provider 可能是 `raw:/storage/emulated/0/DCIM/X`。
     * 字符串比不过去，但落到盘上是同一个目录 —— 精选集里"测试文件夹出现两次"就是这么来的。
     * 这里统一折成真实绝对路径（去尾斜杠、小写）；解析不到再退回 documentId。
     */
    fun treeKey(tree: Uri): String {
        dirOfTree(tree)?.let { f ->
            val p = runCatching { f.canonicalPath }.getOrNull() ?: f.absolutePath
            return p.trimEnd('/').lowercase()
        }
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
            ?.trimEnd('/') ?: return tree.toString().trimEnd('/').lowercase()
        val raw = if (id.startsWith("raw:")) id.removePrefix("raw:") else id
        return raw.trimEnd('/').lowercase()
    }

    /** 枚举文件夹（阻塞，放后台线程）。结果按文件名排序。 */
    fun enumerate(context: Context, tree: Uri): List<Photo> {
        val out = ArrayList<Photo>()
        val dir = realDirOf(tree)
        if (dir != null && dir.isDirectory) {
            walkFiles(dir, out, 0, "")
            if (out.isNotEmpty()) return enrichAll(context, out)
        }
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
        if (rootId != null) walkSaf(context, tree, rootId, rootId, out, 0)
        return enrichAll(context, out)
    }

    /** 整批补齐宽高比与两个时间：冷路径（首次扫描 / 手动重扫）用。 */
    internal fun enrichAll(context: Context, base: List<Photo>): List<Photo> {
        if (base.isEmpty()) return base
        val sorted = base.sortedBy { it.name }
        return sorted.map { it.copy(aspect = aspectOf(context, it.uri)) }
            .stampTimes(context, mediaStoreAdded(context))
    }

    /** 增量路径：只给新/变化的那几张补元数据，媒体库只查这几条路径。 */
    internal fun enrichNew(context: Context, base: List<Photo>): List<Photo> {
        if (base.isEmpty()) return base
        val sorted = base.sortedBy { it.name }
        val media = mediaStoreAddedForFiles(context, sorted)
        return sorted.map { it.copy(aspect = aspectOf(context, it.uri)) }
            .stampTimes(context, media)
    }

    /**
     * 只查给定路径在 MediaStore 里的 DATE_ADDED。
     * 增量刷新每次只新增几张，不能为了它们再扫一遍整机媒体库。
     */
    private fun mediaStoreAddedForFiles(context: Context, photos: List<Photo>): MediaAdded {
        val out = MediaAdded()
        val paths = photos.mapNotNull {
            if (it.uri.scheme == "file") it.uri.path else null
        }.distinct()
        if (paths.isEmpty()) return out
        runCatching {
            val uri = android.provider.MediaStore.Files.getContentUri("external")
            val proj = arrayOf(
                android.provider.MediaStore.MediaColumns.DATA,
                android.provider.MediaStore.MediaColumns.DATE_ADDED
            )
            for (chunk in paths.chunked(120)) {
                val sel = android.provider.MediaStore.MediaColumns.DATA + " IN (" +
                    chunk.joinToString(",") { "?" } + ")"
                context.contentResolver.query(uri, proj, sel, chunk.toTypedArray(), null)?.use { c ->
                    val di = c.getColumnIndex(proj[0])
                    val ai = c.getColumnIndex(proj[1])
                    if (di < 0 || ai < 0) return@use
                    while (c.moveToNext()) {
                        val path = runCatching { c.getString(di) }.getOrNull() ?: continue
                        val sec = runCatching { c.getLong(ai) }.getOrDefault(0L)
                        if (sec > 0L) out.byPath[path] = sec * 1000L
                    }
                }
            }
        }
        return out
    }

    /**
     * 整卷的"入库时间"：路径 -> MediaStore.date_added（毫秒）。
     *
     * 这是 Android 上唯一真正记录过"添加到设备"的时刻 —— 文件落到盘上之后，媒体扫描器
     * 第一次把它收进媒体库的那一下。文件系统的 stat 靠不住：模拟存储上 st_ctime 经常被
     * 抹成 mtime，而拷贝工具又会把 mtime 原样保留成拍摄时间，最后"添加"和"拍摄"读出来
     * 是同一个数 —— 那正是"切到添加时间排序，画面一点没动"的直接原因。
     *
     * 键给两份：绝对路径（最准）和文件名小写（DATA 为空或走了 SAF 时兜底）。
     * 同一秒内的多条再按 `_id` 拆开：`_id` 是入库顺序，把它折进毫秒位，
     * 整批文件就不会同值退化成文件名序。
     */
    private fun mediaStoreAdded(context: Context): MediaAdded {
        val out = MediaAdded()
        runCatching {
            val uri = android.provider.MediaStore.Files.getContentUri("external")
            val proj = arrayOf(
                android.provider.MediaStore.MediaColumns.DATA,
                android.provider.MediaStore.MediaColumns.DATE_ADDED,
                android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                android.provider.MediaStore.MediaColumns._ID
            )
            context.contentResolver.query(uri, proj, null, null, null)?.use { c ->
                val di = c.getColumnIndex(proj[0])
                val ai = c.getColumnIndex(proj[1])
                val ni = c.getColumnIndex(proj[2])
                val ii = c.getColumnIndex(proj[3])
                if (ai < 0) return@use
                // path, name, sec, id
                val rows = ArrayList<Array<Any>>()
                while (c.moveToNext()) {
                    val path = if (di >= 0) runCatching { c.getString(di) }.getOrNull() else null
                    val name = if (ni >= 0) runCatching { c.getString(ni) }.getOrNull() else null
                    val key = path ?: name ?: continue
                    if (!isSupported(key)) continue
                    val sec = runCatching { c.getLong(ai) }.getOrDefault(0L)
                    if (sec <= 0L) continue
                    val id = if (ii >= 0) runCatching { c.getLong(ii) }.getOrDefault(0L) else 0L
                    rows.add(arrayOf(path ?: "", name ?: "", sec, id))
                }
                out.rows = rows.size
                rows.sortWith(compareBy({ it[2] as Long }, { it[3] as Long }))
                var lastSec = -1L
                var rank = 0L
                val nameCount = HashMap<String, Int>()
                for (r in rows) {
                    val sec = r[2] as Long
                    rank = if (sec == lastSec) rank + 1 else 0L
                    lastSec = sec
                    val ms = sec * 1000L + minOf(rank, 999L)
                    val p = r[0] as String
                    val n = (r[1] as String).lowercase()
                    if (p.isNotEmpty()) out.byPath[p] = ms
                    if (n.isNotEmpty()) {
                        out.byName[n] = ms
                        nameCount[n] = (nameCount[n] ?: 0) + 1
                    }
                }
                // 同名文件（DCIM 下多个 100MSDCF、或另一台相机也拍 DSC00001）不能靠名字认，
                // 重名的整组从名字表里摘掉，宁可回落到下一档，也不要把时间张冠李戴
                out.byName.keys.filter { (nameCount[it] ?: 0) > 1 }.forEach { out.byName.remove(it) }
            }
        }
        return out
    }

    /** 媒体库那一次查询的结果，见 [mediaStoreAdded] */
    class MediaAdded {
        var rows = 0
        val byPath = HashMap<String, Long>()
        val byName = HashMap<String, Long>()

        fun get(path: String?, name: String): Long? {
            if (path != null) byPath[path]?.let { return it }
            return byName[name.lowercase()]
        }
    }

    /**
     * 补两个时间。
     *
     * addedAt 现在按四档取值，前面拿到了就不往下走：
     *
     * ① MediaStore 的 date_added —— 真正的"被相册库收录"，和拍摄时间天然是两个数；
     * ② 文件系统的落地时刻，**只在它确实晚于 mtime 时采信**（否则它就是被拷贝工具保留下来
     *    的 mtime，也就是拍摄时间）；
     * ③ 本应用自己的账本（见 [AddedIndex]）：这张图第一次被扫到的时刻。前两档都拿不到时，
     *    它是唯一还能把"添加"和"拍摄"分开的东西，而且进一次、以后一直不变；
     * ④ 实在没有（第一次见、又没有媒体库记录）：给一个严格递增的时间戳，保证这次的顺序
     *    稳定下来，并且下一次扫盘会把它写进账本。
     *
     * takenAt 走 [shotMillis]：平台 ExifInterface 读不到就用原生元数据（详情卡显示的那个"拍摄时间"
     * 就是它），两边都拿不到就留 0 —— 未知的照片由 [PhotoOrder] 排到末尾，不掺进时间序列。
     */
    private fun List<Photo>.stampTimes(
        context: Context, media: MediaAdded
    ): List<Photo> {
        val ledger = AddedIndex.load(context)
        val pinned = AddedPin.load(context)
        val fresh = HashMap<String, Long>()
        var drip = 0L
        var hitMedia = 0
        var hitStat = 0
        var hitSelf = 0
        val out = map { p ->
            val path = p.uri.path
            var added = 0L
            var src = ADDED_SRC_NONE

            // ⓪ 从最近删除恢复回来的：恢复前钉住的原添加时间，优先级最高
            if (path != null) pinned[path]?.let { pin ->
                if (pin.first > 0L) {
                    added = pin.first
                    src = pin.second
                }
            }
            // ① 媒体库
            val m = if (added == 0L) media.get(path, p.name) else null
            if (m != null && m > 0L) {
                added = m
                src = ADDED_SRC_MEDIA
                hitMedia++
            }
            // ② 文件系统落地时刻（只认确实晚于 mtime 的那种）
            if (added == 0L && p.uri.scheme == "file" && path != null) {
                val s = landedMillis(java.io.File(path))
                if (s != null) {
                    added = s
                    src = ADDED_SRC_STAT
                    hitStat++
                }
            }
            // ③ 自己的账本
            if (added == 0L && path != null) {
                val prev = ledger[path]
                if (prev != null && prev > 0L) {
                    added = prev
                    src = ADDED_SRC_SELF
                    hitSelf++
                }
            }
            // ④ 兜底：严格递增，别让整批文件同值
            if (added == 0L) {
                drip = maxOf(System.currentTimeMillis(), drip + 1)
                added = drip
                src = ADDED_SRC_SELF
                hitSelf++
                if (path != null) fresh[path] = added
            }
            if (added > drip) drip = added
            p.copy(
                addedAt = added,
                // 拍摄时间**绝不回落成添加时间**：那是两条独立的数据链，一旦串了，
                // 两档排序就变成同一个顺序，"拍摄时间"这档看着就失效了。
                takenAt = shotMillis(context, p.uri),
                addedSrc = src
            )
        }
        AddedIndex.save(context, fresh)
        return out
    }

    /**
     * 本应用自己的"入库账本"：imagePath -> 第一次被扫到的毫秒时刻。
     *
     * 为什么必须有它：索尼的 `.HIF` 在不少 ROM 上压根没进媒体库（MediaProvider 认不出这个
     * 扩展名，media_type 落到 0），date_added 查不到；而模拟存储的 st_ctime 又常被抹成
     * mtime —— mtime 从相机卡拷过来时就是拍摄时间。两条路都指向同一个数，排序自然没反应。
     * 账本记的是"我们第一次见到这张图"的时刻，是这台设备上唯一还能算作"添加"的时间。
     */
    // ------------------------------------------------------------------ 恢复照片的添加时间

    private const val PIN_PREFS = "photo_added_pin"

    /** 恢复时把删除前的添加时间钉回原路径（值 = 毫秒 << 4 | 来源档位） */
    fun pinAdded(context: Context, path: String, millis: Long, src: Int) {
        if (path.isEmpty() || millis <= 0L) return
        val v = (millis shl 4) or (src.toLong() and 0xF)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PIN_PREFS, Context.MODE_PRIVATE)
                .edit().putLong(path, v).apply()
        }
    }

    private object AddedPin {
        fun load(context: Context): HashMap<String, Pair<Long, Int>> {
            val out = HashMap<String, Pair<Long, Int>>()
            runCatching {
                val p = context.applicationContext
                    .getSharedPreferences(PIN_PREFS, Context.MODE_PRIVATE)
                for ((k, v) in p.all) {
                    if (v is Long && v > 0L) {
                        val src = (v and 0xF).toInt()
                        val ms = v ushr 4
                        if (ms > 0L) out[k] = ms to src
                    }
                }
            }
            return out
        }
    }

    private object AddedIndex {
        private const val PREFS = "photo_added_index"

        fun load(context: Context): HashMap<String, Long> {
            val out = HashMap<String, Long>()
            runCatching {
                val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                for ((k, v) in p.all) {
                    if (v is Long && v > 0L) out[k] = v
                }
            }
            return out
        }

        fun save(context: Context, fresh: Map<String, Long>) {
            if (fresh.isEmpty()) return
            runCatching {
                val e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                for ((k, v) in fresh) e.putLong(k, v)
                e.apply()
            }
        }
    }

    /**
     * 文件落地时间：见 [stampTimes] 第 ② 档。
     *
     * **只有候选值严格大于 mtime 才采信**，否则返回 null —— 返回 mtime 等于把拍摄时间
     * 冒充成添加时间，正是上一版"排序看不出变化"的根源。顺序上先看 st_ctime（目标盘上
     * 真实发生写入的时刻），再看 NIO 的 creationTime（Android 上它经常直接返回 mtime）。
     */
    private fun landedMillis(f: File): Long? {
        val mt = runCatching { f.lastModified() }.getOrDefault(0L)
        val ctime = runCatching {
            android.system.Os.stat(f.absolutePath).st_ctime * 1000L
        }.getOrDefault(0L)
        val birth = runCatching {
            java.nio.file.Files.readAttributes(
                f.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java
            ).creationTime().toMillis()
        }.getOrDefault(0L)
        val best = maxOf(ctime, birth)
        // 落地时间不可能早于拍摄/修改时间；相等也说明这个 stat 就是 mtime，不能当"添加"用
        return if (best > mt && best > 0L) best else null
    }

    /**
     * 对外的一口查询：某一张照片的"添加时间"。
     *
     * 只给兜底用（进程被回收后重建、名单没带过来）。走的是和扫盘同一套阶梯：
     * 文件系统的落地时刻 → 自己的账本。媒体库那一次整卷查询太重，这里现查单条不值当，
     * 所以单张查询落在后面两档，但不会再返回"mtime 冒充添加时间"。
     */
    fun addedMillis(context: Context, uri: Uri): Long = runCatching {
        val path = uri.path
        if (path != null) AddedPin.load(context)[path]?.let { if (it.first > 0L) return@runCatching it.first }
        if (uri.scheme == "file" && path != null) {
            landedMillis(java.io.File(path)) ?: AddedIndex.load(context)[path] ?: 0L
        } else {
            // SAF 的 lastModified 就是 mtime，不能当"添加时间"；只有账本里有才算数
            path?.let { AddedIndex.load(context)[it] } ?: 0L
        }
    }.getOrDefault(0L)

    /**
     * 拍摄时间：**必须和详情卡显示的那个数同源**。
     *
     * 详情卡的「拍摄时间」来自 `HeifNative.metadata()` 里的 `K|拍摄时间|`（libheif 解出来的
     * EXIF DateTimeOriginal）。而这里以前只走平台的 `android.media.ExifInterface` ——
     * 索尼相机写出来的 `.HIF` 在它眼里经常是"没有 EXIF"，返回 null。
     * 于是 takenAt 落到了 added 上，两档排序排的是同一列，看起来就是"拍摄时间排序无效"。
     *
     * 现在两级：平台 ExifInterface（便宜）→ 原生元数据（和详情卡完全同源）。
     * 逐张几十毫秒以内，在扫盘的后台线程里跑。
     */
    /** uri -> 拍摄时间。刷新、重进、换排序都会重新走一遍扫盘，别每次都去解容器 */
    private val shotCache = HashMap<String, Long>()

    fun shotMillis(context: Context, uri: Uri): Long {
        val k = uri.toString()
        shotCache[k]?.let { return it }
        val v = readShotMillis(context, uri)
        if (v > 0L) {
            if (shotCache.size > 8192) shotCache.clear()
            shotCache[k] = v
        }
        return v
    }

    private fun readShotMillis(context: Context, uri: Uri): Long {
        exifTaken(context, uri)?.let { if (it > 0L) return it }
        return runCatching {
            val pfd = HeifLoader.openFd(context, uri) ?: return@runCatching 0L
            pfd.use { fd ->
                val lines = HeifNative.metadata(fd.fd) ?: return@runCatching 0L
                // 直接找原生那份，不依赖 MetaFormat 的包依赖
                val raw = lines.firstOrNull { it.startsWith("K|拍摄时间|") }
                    ?.split('|')?.getOrNull(2) ?: return@runCatching 0L
                parseExifTime(raw) ?: 0L
            }
        }.getOrDefault(0L)
    }

    private fun exifTaken(context: Context, uri: Uri): Long? = runCatching {
        val ex = when (uri.scheme) {
            "file" -> uri.path?.let { ExifInterface(it) }
            else -> context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) }
        } ?: return null
        val raw = ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: ex.getAttribute(ExifInterface.TAG_DATETIME)
            ?: return null
        parseExifTime(raw)
    }.getOrNull()

    /**
     * 时间串 -> 毫秒。
     *
     * EXIF 写的是 `2026:12:04 21:15:11`，原生元数据给的是 `2026-12-04 21:15:11`，
     * 两种分隔符都认；日期和时间分开解析，不去动时间部分的冒号。
     */
    private fun parseExifTime(raw: String): Long? = runCatching {
        val f = raw.trim()
        if (f.length < 19) return null
        val d = f.substring(0, 10).split('-', ':')
        val t = f.substring(11, 19).split(':')
        if (d.size < 3 || t.size < 3) return null
        val y = d[0].trim().toInt()
        val mo = d[1].trim().toInt()
        val da = d[2].trim().toInt()
        val h = t[0].trim().toInt()
        val mi = t[1].trim().toInt()
        val se = t[2].trim().toInt()
        if (mo !in 1..12 || da !in 1..31 || h !in 0..23 || mi !in 0..59 || se !in 0..60) return null
        java.util.Calendar.getInstance().apply {
            clear()
            set(y, mo - 1, da, h, mi, se)
        }.timeInMillis
    }.getOrNull()

    fun needsAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()

    /** 只读容器头拿宽高（含 irot），几毫秒一张，不解码。 */
    fun aspectOf(context: Context, uri: Uri): Float = runCatching {
        // 视频：容器里就写着宽高，直接读；读不到按 16:9 摆，拿到真值再改
        if (isVideoUri(context, uri)) {
            val s = com.heifviewer.ui.viewer.VideoMeta.size(uri)
            return@runCatching if (s != null && s[0] > 0 && s[1] > 0) s[0].toFloat() / s[1]
            else 16f / 9f
        }
        if (com.heifviewer.JpegImage.isJpeg(context, uri)) {
            val b = com.heifviewer.JpegImage.bounds(context, uri)
            return@runCatching if (b != null && b[0] > 0 && b[1] > 0) b[0].toFloat() / b[1] else 1.5f
        }
        HeifLoader.openFd(context, uri)?.use { pfd ->
            val raw = HeifNative.probe(pfd.fd) ?: return@use 1.5f
            val rot = if (raw.size > 8) raw[8] else 0
            val swap = rot % 2 == 1
            val w = if (swap) raw[1] else raw[0]
            val h = if (swap) raw[0] else raw[1]
            if (w <= 0 || h <= 0) 1.5f else w.toFloat() / h.toFloat()
        } ?: 1.5f
    }.getOrDefault(1.5f)

    // ------------------------------------------------------------ 内部

    /**
     * tree URI -> 真实目录（给"移动 / 复制"列子文件夹用）。
     *
     * 拿不到（只有 SAF 权限、路径拼不出来）就返回 null —— 那时候连子文件夹都列不出来，
     * 移动 / 复制只能停用，不能拿一个猜出来的路径去搬文件。
     */
    fun dirOfTree(tree: Uri): File? = realDirOf(tree)

    // ------------------------------------------------------------ 从精选集移除

    /**
     * 「从精选集移除」过的目录（绝对路径）。
     *
     * 只影响**摆不摆卡**：照片本身还在原处，图库里照样看得到 ——
     * 这和 iOS 里"把照片从相簿里拿掉"是同一条语义，不是删文件。
     */
    fun hiddenDirs(context: Context): Set<String> {
        val raw = context.getSharedPreferences("viewer", Context.MODE_PRIVATE)
            .getStringSet("hidden_dirs", emptySet()) ?: emptySet()
        return raw.mapTo(HashSet()) { p ->
            runCatching { File(p).canonicalPath }.getOrDefault(p).trimEnd('/')
        }
    }

    fun setHiddenDirs(context: Context, set: Set<String>) {
        context.getSharedPreferences("viewer", Context.MODE_PRIVATE)
            .edit()
            .putStringSet("hidden_dirs", set.map { it.trimEnd('/') }.toSet())
            .apply()
    }

    /**
     * 这个目录自己被移除过。
     *
     * 只认精确相等：拍平之后每一层目录都是自己的卡，移除一棵树的根时，
     * 它下面的子文件夹要原样留着（等于各自变成独立的根），不能跟着一起消失。
     */
    fun isHidden(dir: File, hidden: Set<String>): Boolean {
        if (hidden.isEmpty()) return false
        val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath).trimEnd('/')
        return hidden.contains(canon)
    }

    /**
     * 这个精选集里登记的文件夹（主树 last_tree + 收藏 / 精选集里加的 extra_trees），
     * 只留能落到真实目录的那些。
     *
     * 「添加到精选集」弹窗第一层就用它：用户要搬去的就是自己当初选的那几个文件夹，
     * 一次点进去，不用从"全部文件"里一层层找。两条规矩：
     *
     * ① 按真实路径去重 —— 同一个目录被不同的 tree URI 引了两次，只算一个；
     * ② 被别的来源包住的丢掉 —— 选 sony HIF 的时候系统会顺手把里面的子目录也记进来，
     *    那些子目录是"能点进去的下一层"，不是并列的一个文件夹，摆出来只是重复。
     */
    fun importedRealDirs(context: Context): List<Pair<String, File>> {
        val prefs = context.getSharedPreferences("viewer", Context.MODE_PRIVATE)
        val all = ArrayList<Pair<String, File>>()
        val seen = HashSet<String>()
        fun take(raw: String?) {
            val uri = raw?.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
                ?: return
            val dir = dirOfTree(uri) ?: return
            if (!dir.isDirectory) return
            if (!seen.add(dir.absolutePath)) return
            val name = folderLabel(uri).trimEnd('/').substringAfterLast('/').ifEmpty { dir.name }
            all.add(name to dir)
        }
        take(prefs.getString("last_tree", null))
        prefs.getString("extra_trees", null)
            ?.split('\n')
            ?.forEach { take(it) }
        // 谁是别人的子目录，谁就不单独列
        return all.filter { (_, dir) ->
            val p = dir.canonicalPath
            all.none { (_, other) ->
                other !== dir && p.startsWith(other.canonicalPath.trimEnd('/') + File.separator)
            }
        }
    }

    /**
     * 「精选集」里现在摆着的那几张文件夹卡 —— 搬家弹窗的第一层就照这个列。
     *
     * 和相簿页同一套口径：主树按"有照片的目录"一张张分卡（根目录自己也是一张），
     * 额外导入的文件夹整棵压成一张卡。所以弹窗里看到什么，就是精选集里看到什么。
     */
    fun collectionFolders(context: Context): List<Pair<String, File>> {
        val prefs = context.getSharedPreferences("viewer", Context.MODE_PRIVATE)
        val hidden = hiddenDirs(context)
        // 所有登记着的来源（主树 + 单独导入的），按真实路径去重
        val roots = ArrayList<File>()
        fun take(raw: String?) {
            val uri = raw?.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
                ?: return
            val dir = dirOfTree(uri) ?: return
            if (!dir.isDirectory) return
            val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (roots.any { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) == canon }) return
            roots.add(dir)
        }
        take(prefs.getString("last_tree", null))
        prefs.getString("extra_trees", null)?.split('\n')?.forEach { take(it) }

        val out = ArrayList<Pair<String, File>>()
        val seen = HashSet<String>()
        fun walk(dir: File, depth: Int) {
            if (depth > 6) return
            val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath).trimEnd('/')
            val kids = dir.listFiles() ?: return
            // 来源根永远摆一张卡（哪怕是空文件夹）；子目录只在它自己有受支持文件时才算一张。
            // 被移除的目录自己不摆，但照样往下走 —— 它的子目录已经是独立的卡了
            val hasPhotos = kids.any { !it.isDirectory && isSupported(it.name) }
            if ((depth == 0 || hasPhotos) && !isHidden(dir, hidden)) {
                if (seen.add(canon)) out.add(dir.name to dir)
            }
            kids.filter { it.isDirectory && !it.name.startsWith(".") }
                .forEach { walk(it, depth + 1) }
        }
        roots.forEach { walk(it, 0) }
        return out.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.first })
    }

    /**
     * tree URI -> 能直接读的真实目录。
     *
     * primary 走内部存储；其它卷（SD 卡、OTG）的 documentId 前半段就是卷名
     * （如 "1B2C-3D4E:DCIM/100MSDCF"），拼成 /storage/<卷名>/<路径> 通常也能读到。
     * 能读到的话后续就能拿到真正的 creationTime / st_ctime，而不是 SAF 只给的
     * "最后修改时间"——那正是"添加时间"排序失真的根源。
     */
    private fun realDirOf(tree: Uri): File? {
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return null
        val vol = id.substringBefore(':', "")
        val rel = id.substringAfter(':', "")
        if (rel.isEmpty()) return null
        val dir = if (vol == "primary") {
            File(Environment.getExternalStorageDirectory(), rel)
        } else {
            File("/storage/$vol/$rel")
        }
        return if (dir.isDirectory && dir.canRead()) dir else null
    }

    /**
     * 走真实文件系统那一版枚举。
     *
     * `rel` 是"这一层相对于扫盘根目录的路径"：根目录是空串，子目录一层层接在后面。
     * 它同时是「精选集」的分组键 —— 同一个物理文件夹里的照片天然落进同一张相簿卡片。
     */
    private fun walkFiles(dir: File, out: MutableList<Photo>, depth: Int, rel: String) {
        if (depth > 6) return
        val kids = dir.listFiles() ?: return
        out.addAll(listFileEntries(kids, rel))
        for (f in kids) {
            if (f.isDirectory && !f.name.startsWith(".")) {
                walkFiles(f, out, depth + 1, if (rel.isEmpty()) f.name else "$rel/${f.name}")
            }
        }
    }

    /**
     * 把一个目录里的**直接文件**按扫盘口径转成 Photo（不递归、不读元数据）。
     *
     * [walkFiles] 和索引的增量扫描共用这一份：实况配对、内嵌实况、视频排除规则
     * 只能有一处实现，不然两条路径扫出来的名单会对不上。
     */
    internal fun listFileEntries(kids: Array<File>, rel: String): List<Photo> {
        val out = ArrayList<Photo>()
        for (f in kids) {
            if (f.isDirectory) continue
            if (isSupported(f.name)) {
                // 实况两种来源：
                //  1) 同目录同基名的 MOV（苹果直出那一对）；
                //  2) 视频直接接在 jpg 后面（大疆导出、OPPO OLive、Google 动态照片），
                //     目录里没有第二个文件，只能拆文件头里的 XMP 声明。
                val live = liveSibling(f)
                val embedded = if (live == null) com.heifviewer.MotionPhoto.detect(f) else 0L
                out.add(
                    Photo(
                        uri = Uri.fromFile(f), name = f.name,
                        dirKey = rel, dirName = rel.substringAfterLast('/'),
                        motionPath = live?.absolutePath
                            ?: if (embedded > 0) com.heifviewer.MotionPhoto.tag(embedded) else ""
                    )
                )
            } else if (isVideoName(f.name)) {
                // .livp 是"zip 里装一对照片+视频"，解包要落到缓存，删 / 移的口径会和
                // 原文件对不上 —— 先只认裸的 mp4 / mov，livp 单独再做。
                if (f.name.lowercase().endsWith(".livp")) continue
                // 实况的另一半：同目录里有同基名的照片，这段 MOV 是它的动态片段。
                // 不能单独占一格 —— 否则每张 iPhone 实况都会在相册里多出一段两秒的视频。
                if (isMotionSibling(f)) continue
                out.add(
                    Photo(
                        uri = Uri.fromFile(f), name = f.name,
                        dirKey = rel, dirName = rel.substringAfterLast('/'),
                        isVideo = true
                    )
                )
            }
        }
        return out
    }

    /**
     * SAF 递归枚举（拿不到真实路径时的退路）。
     *
     * 必须和 [walkFiles] 保持同一套口径：照片、视频、实况配对三件事一件不能少 ——
     * 之前只有照片分支，于是同一台机器上"申请了全盘权限走文件系统"能看到视频、
     * "退回 SAF"就只剩照片，表现成"相册里根本没有视频"。
     */
    private fun walkSaf(
        context: Context, tree: Uri, dirId: String, rootId: String,
        out: MutableList<Photo>, depth: Int
    ) {
        if (depth > 6) return
        // 当前目录相对扫盘根目录的路径（根目录自己 = ""）：SAF 的 documentId 是
        // "卷名:路径"，把根那一段切掉，剩下的就是相簿的分组键
        val rel = if (dirId.length > rootId.length) dirId.removePrefix("$rootId/") else ""
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId)
        val cursor = runCatching { context.contentResolver.query(children, null, null, null, null) }
            .getOrNull() ?: return

        val ids = ArrayList<String>()
        val names = ArrayList<String>()
        val mimes = ArrayList<String>()
        val sizes = ArrayList<Long>()
        cursor.use { c ->
            val iId = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val iName = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val iMime = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            // 只看大小：内嵌视频的 jpg 要靠"文件长 - Item:Length"定位视频起点
            val iSize = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            // COLUMN_LAST_MODIFIED 不再用（见下面 isSupported 分支的注释）
            while (c.moveToNext()) {
                val id = if (iId >= 0) c.getString(iId) else null
                val name = if (iName >= 0) c.getString(iName) else null
                if (id == null || name == null) continue
                ids.add(id)
                names.add(name)
                mimes.add(if (iMime >= 0) c.getString(iMime).orEmpty() else "")
                sizes.add(if (iSize >= 0 && !c.isNull(iSize)) c.getLong(iSize) else 0L)
            }
        }

        // 先按"本目录有哪些文件"建一张名字表：实况的两半要靠它认亲
        val byName = HashMap<String, Int>()
        for (i in names.indices) byName[names[i].lowercase()] = i

        for (i in ids.indices) {
            if (mimes[i] == DocumentsContract.Document.MIME_TYPE_DIR) {
                walkSaf(context, tree, ids[i], rootId, out, depth + 1)
            }
        }
        for (i in ids.indices) {
            val name = names[i]
            if (mimes[i] == DocumentsContract.Document.MIME_TYPE_DIR) continue
            val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, ids[i])
            if (isSupported(name)) {
                // SAF 只给 COLUMN_LAST_MODIFIED，而那就是 mtime —— 从相机卡拷进来的
                // 文件 mtime 通常还是拍摄时间，拿它当"添加时间"等于两列同值。
                // 所以这里不再抄它：时间统一交给 stampTimes 的阶梯去判。
                val base = name.substringBeforeLast('.').lowercase()
                var motion = ""
                for (ext in arrayOf("mov", "mp4")) {
                    val j = byName["$base.$ext"] ?: continue
                    motion = DocumentsContract.buildDocumentUriUsingTree(tree, ids[j]).toString()
                    break
                }
                // 没有同名视频：再看是不是"视频接在 jpg 后面"的内嵌实况
                if (motion.isEmpty() && com.heifviewer.MotionPhoto.isJpegName(name)) {
                    val len = com.heifviewer.MotionPhoto.detect(context, docUri, sizes[i])
                    if (len > 0) motion = com.heifviewer.MotionPhoto.tag(len)
                }
                out.add(
                    Photo(
                        uri = docUri, name = name,
                        dirKey = rel, dirName = rel.substringAfterLast('/'),
                        motionPath = motion
                    )
                )
            } else if (isVideoName(name)) {
                if (name.lowercase().endsWith(".livp")) continue
                // 实况的另一半：本目录里已有同基名的照片就不单独成格
                val base = name.substringBeforeLast('.').lowercase()
                var paired = false
                for (ext in arrayOf("heic", "hif", "heif", "jpg", "jpeg")) {
                    if (byName.containsKey("$base.$ext")) { paired = true; break }
                }
                if (paired) continue
                out.add(
                    Photo(
                        uri = docUri, name = name,
                        dirKey = rel, dirName = rel.substringAfterLast('/'),
                        isVideo = true
                    )
                )
            }
        }
    }

}

/**
 * 缩略图统一只用一档：三列网格的尺寸（900px）。
 *
 * 以前按格子大小分 600 / 900 / 1500 三档，各自独立解码、独立缓存；同一张照片
 * 在三列封面和密集网格里走了不同时间/不同来源的解码，颜色就对不上。
 * 现在全 App 共用同一张 900px 缩略图（封面、密集网格、分享面板、查看器占位），
 * 颜色和内容必然一致；代价是密集网格内存从 1.4MB/张 涨到 3.2MB/张。
 */
object ThumbTier {
    const val SMALL = 900
    const val MID = 900
    const val LARGE = 900

    fun forCell(cellPx: Float): Int = MID

    /** 打开查看器时先用网格里已经解好的那张顶着。 */
    fun cached(uri: Uri): android.graphics.Bitmap? =
        HeifLoader.cachedThumb(uri, MID)
}