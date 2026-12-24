package com.heifviewer

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.Executors

/**
 * 把视频直接接在 JPEG 后面的"实况照片"。
 *
 * 这不是 JPEG 的动图特性，而是**一个容器**：前面是一张完整 JPEG，后面紧跟一段视频，
 * 文件头部的 XMP 用 `Container:Directory` 把两段声明出来：
 *
 * ```
 * GCamera:MotionPhoto="1"
 * <Container:Directory>
 *   <Item:Mime="image/jpeg"  Item:Semantic="Primary"/>
 *   <Item:Mime="video/quicktime" Item:Semantic="MotionPhoto" Item:Length="2583955"/>
 * </Container:Directory>
 * ```
 *
 * 所以视频起点 = 文件长度 − Item:Length（Item:Length 把 4 字节 box 头也算进去了）。
 * 相册只读前半段当静图，播放器按这条声明去文件尾取视频 —— 大疆导出到安卓、
 * OPPO 的 OLive 实况、Google 相机拍的动态照片都是这一个格式。
 *
 * 更老的 Google 规范（2018 前后）只写 `GCamera:MicroVideo="1"` + `MicroVideoOffset`，
 * 偏移同样是"从文件尾倒数的字节数"，两种都认。
 *
 * 对上层只暴露一个伪路径 [SCHEME] + 视频字节数：它塞进 `Photo.motionPath`，
 * 于是网格的 LIVE 角标、查看器的长按播放、Stage 的传递全部沿用现成那条链路，
 * 只有真正要播的那一刻才需要把这段视频抠到缓存里。
 *
 * 注意：Ultra HDR 的 jpg 用的是**同一套** Container 机制，但第二段语义是 GainMap，
 * 所以判定必须落在 `MotionPhoto` / `MicroVideo` 上，不能见 Container 就当实况。
 */
object MotionPhoto {

    const val SCHEME = "motion-photo:"

    /** 只读这么多就够：XMP 永远在 SOI 后面紧接着的几个 APP 段里（实测 800~2600 字节）。
     *  32KB 是给"XMP 排在 ICC 之后"的异常文件留的余量，也让几万张照片的扫盘不至于太重。 */
    private const val HEAD_BYTES = 32 * 1024

    private const val CACHE_MAX = 4096

    fun isEmbedded(path: String?): Boolean = path != null && path.startsWith(SCHEME)

    fun lengthOf(path: String): Long = path.removePrefix(SCHEME).toLongOrNull() ?: 0L

    fun tag(length: Long): String = SCHEME + length

    fun isJpegName(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith(".jpg") || n.endsWith(".jpeg")
    }

    // ------------------------------------------------------------------ 探测

    /** path|size|mtime -> 视频字节数（0 = 不是）。扫盘会反复跑，缓存住别每次重读 */
    private val seen = HashMap<String, Long>()

    /** 真实文件系统那一版：图库走 [PhotoLibrary.walkFiles] 时逐张读一下文件头 */
    fun detect(file: File): Long {
        if (!isJpegName(file.name)) return 0
        val size = file.length()
        if (size <= 0) return 0
        val key = file.absolutePath + "|" + size + "|" + file.lastModified()
        seen[key]?.let { return it }
        val head = runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val b = ByteArray(minOf(HEAD_BYTES.toLong(), size).toInt())
                raf.readFully(b)
                b
            }
        }.getOrNull()
        return remember(key, head, size)
    }

    /** 拿不到大小（部分 SAF 文档树不返回 COLUMN_SIZE）时自己查一次，不能因此把内嵌实况当静图 */
    private fun sizeOfUri(context: Context, uri: Uri): Long {
        if (uri.scheme == "file") {
            val f = uri.path?.let { File(it) }
            if (f != null && f.isFile) return f.length()
        }
        val viaPfd = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                if (pfd.statSize > 0) pfd.statSize else null
            }
        }.getOrNull()
        if (viaPfd != null) return viaPfd
        return runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L }
        }.getOrNull() ?: 0L
    }

    /** 只有 URI 时的入口（查看器兜底、SAF 拿不到 size）：自己解析文件大小再探测 */
    fun detect(context: Context, uri: Uri): Long {
        val size = sizeOfUri(context, uri)
        if (size <= 0) return 0
        return detect(context, uri, size)
    }

    /** SAF 那一版：拿不到 File，只能开流读前 64KB */
    fun detect(context: Context, uri: Uri, size: Long): Long {
        val actual = if (size > 0) size else sizeOfUri(context, uri)
        if (actual <= 0) return 0
        val name = uri.lastPathSegment.orEmpty()
        if (name.isNotEmpty() && !isJpegName(name)) return 0
        val key = uri.toString() + "|" + actual
        seen[key]?.let { return it }
        val head = runCatching {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                val b = ByteArray(minOf(HEAD_BYTES.toLong(), actual).toInt())
                var off = 0
                while (off < b.size) {
                    val r = ins.read(b, off, b.size - off)
                    if (r <= 0) break
                    off += r
                }
                if (off == b.size) b else b.copyOf(off)
            }
        }.getOrNull()
        return remember(key, head, actual)
    }

    private fun remember(key: String, head: ByteArray?, size: Long): Long {
        val v = if (head == null) 0L else parse(String(head, Charsets.ISO_8859_1), size)
        if (seen.size > CACHE_MAX) seen.clear()
        seen[key] = v
        return v
    }

    /** 从 XMP 里抠出视频字节数；不是实况就 0 */
    private fun parse(text: String, size: Long): Long {
        // 老规范：MicroVideo=1 + MicroVideoOffset，直接就是视频字节数
        if (text.contains("MicroVideoOffset")) {
            val off = attr(text, "MicroVideoOffset", 0, text.length)
            if (off > 0 && off < size) return off
        }
        if (!text.contains("MotionPhoto")) return 0
        val sem = text.indexOf("Item:Semantic=\"MotionPhoto\"")
        if (sem >= 0) {
            // 属性顺序各家不同（大疆：Mime / Semantic / Length），前找后找各兜一次
            val len = attr(text, "Item:Length", sem, minOf(text.length, sem + 600))
                .takeIf { it > 0 }
                ?: attr(text, "Item:Length", maxOf(0, sem - 400), sem)
            if (len > 0 && len < size) return len
        }
        // 只剩 Item:Length 但语义行被写坏的情况：不信，宁可当静图
        return 0
    }

    private fun attr(s: String, name: String, from: Int, to: Int): Long {
        val i = s.indexOf("$name=\"", from)
        if (i < 0 || i >= to) return 0
        val st = i + name.length + 2
        val en = s.indexOf('"', st)
        if (en < 0 || en > to) return 0
        return s.substring(st, en).toLongOrNull() ?: 0
    }

    // ------------------------------------------------------------------ 抠视频

    private val io = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "motion-photo").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    /** 同一段正在抽时的等待者：去重，避免并发写同一个 .part */
    private val pending = HashMap<String, ArrayList<(File?) -> Unit>>()

    /** 已经抠好就直接给（长按时走这条，零延迟） */
    fun cachedVideo(context: Context, uri: Uri, length: Long): File? {
        val f = fileFor(context, uri, length)
        return if (f.isFile && f.length() == length) f else null
    }

    /**
     * 抠视频到缓存；好了在主线程回调。
     *
     * 一张 2.6MB 的片段拷一次十几毫秒，进页面时先抽好，长按就是即时的；
     * 真碰上没抽完就按下去，也只会晚个几十毫秒。
     */
    fun ensure(context: Context, uri: Uri, length: Long, onReady: (File?) -> Unit) {
        cachedVideo(context, uri, length)?.let { onReady(it); return }
        val app = context.applicationContext
        val key = fileFor(app, uri, length).absolutePath
        synchronized(pending) {
            val list = pending[key]
            if (list != null) {
                list.add(onReady)
                return
            }
            pending[key] = arrayListOf(onReady)
        }
        io.execute {
            val f = runCatching { extract(app, uri, length) }.getOrNull()
            val cbs = synchronized(pending) { pending.remove(key) } ?: emptyList()
            main.post { cbs.forEach { it(f) } }
        }
    }

    private fun fileFor(context: Context, uri: Uri, length: Long): File {
        val key = Integer.toHexString((uri.toString() + "|" + length).hashCode())
        return File(File(context.cacheDir, "motion"), "$key.mov")
    }

    private fun extract(context: Context, uri: Uri, length: Long): File? {
        val out = fileFor(context, uri, length)
        if (out.isFile && out.length() == length) return out
        val total = sizeOf(context, uri) ?: return null
        val start = total - length
        if (start <= 0) return null
        out.parentFile?.mkdirs()
        prune(out.parentFile)
        val tmp = File(out.parentFile, out.name + ".part")
        tmp.delete()
        var copied = 0L
        val src = openAt(context, uri, start) ?: return null
        try {
            src.use { ins ->
                FileOutputStream(tmp).use { fos ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val r = ins.read(buf)
                        if (r <= 0) break
                        fos.write(buf, 0, r)
                        copied += r
                    }
                }
            }
        } catch (t: Throwable) {
            tmp.delete()
            return null
        }
        if (copied != length) {
            tmp.delete()
            return null
        }
        if (!tmp.renameTo(out)) {
            tmp.delete()
            return null
        }
        return out
    }


    // ------------------------------------------------------------------ 苹果实况 MOV 重封装

    /**
     * 苹果相机直出的同名 .mov 有些开头没有 ftyp，moov 里还塞了多个 QuickTime 元数据轨
     * （mebx）和 trak 级别 meta，ColorOS / 原生 MPEG4Extractor 识别不了整段文件，
     * MediaPlayer 在 prepare 阶段直接报错 (1, -2147483648)，实况就按不下去。
     *
     * 这里把视频轨单独抽出来重封装成一个标准 MOV：ftyp + moov(只有视频轨) + 原始 mdat。
     * 视频样本数据原样拷贝，只按新的位置平移 stco/co64 偏移；音频仍由 PcmAudio 从原文件抽。
     * 其它格式（或重封装失败）原样返回，不影响普通视频。
     */
    fun videoOnly(context: Context, uri: Uri): Uri {
        if (uri.scheme != "file") return uri
        val src = uri.path?.let { File(it) } ?: return uri
        if (!src.isFile || !src.name.lowercase().endsWith(".mov")) return uri
        val out = videoOnlyFileFor(context, src)
        if (out.isFile && out.length() > 0) return Uri.fromFile(out)
        val ok = runCatching { remuxVideoOnly(src, out) }.getOrDefault(false)
        return if (ok) Uri.fromFile(out) else uri
    }

    private fun videoOnlyFileFor(context: Context, src: File): File {
        val key = Integer.toHexString(
            (src.absolutePath + "|" + src.length() + "|" + src.lastModified()).hashCode()
        )
        return File(File(context.cacheDir, "motion"), "v_$key.mov")
    }

    private class MovBox(val type: String, val start: Long, val payload: Long, val end: Long)

    private fun movBoxes(raf: RandomAccessFile, start: Long, end: Long): List<MovBox> {
        val out = ArrayList<MovBox>()
        var pos = start
        val hdr = ByteArray(16)
        while (pos + 8 <= end) {
            raf.seek(pos)
            raf.readFully(hdr, 0, 8)
            var size = beU32(hdr, 0).toLong()
            val type = String(hdr, 4, 4, Charsets.US_ASCII)
            var payload = pos + 8
            if (size == 1L) {
                if (pos + 16 > end) break
                raf.readFully(hdr, 8, 8)
                size = beU64(hdr, 8)
                payload = pos + 16
            } else if (size == 0L) {
                size = end - pos
            }
            if (size < payload - pos || pos + size > end) break
            out.add(MovBox(type, pos, payload, pos + size))
            pos += size
        }
        return out
    }

    private fun movRead(raf: RandomAccessFile, b: MovBox, max: Int = 32 * 1024 * 1024): ByteArray? {
        val n = b.end - b.start
        if (n <= 0 || n > max) return null
        val buf = ByteArray(n.toInt())
        raf.seek(b.start)
        raf.readFully(buf)
        return buf
    }

    private fun beU32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun beU64(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }

    private fun putBe32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }

    private fun putBe64(b: ByteArray, o: Int, v: Long) {
        for (i in 0 until 8) b[o + i] = (v ushr (56 - i * 8)).toByte()
    }

    private fun movBox(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        putBe32(out, 0, out.size)
        val t = type.toByteArray(Charsets.US_ASCII)
        System.arraycopy(t, 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun movCat(vararg parts: ByteArray?): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) if (p != null) out.write(p)
        return out.toByteArray()
    }

    private fun remuxVideoOnly(src: File, out: File): Boolean {
        if (!src.isFile || out.absolutePath == src.absolutePath) return false
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile, out.name + ".part")
        tmp.delete()
        val ok = runCatching {
            RandomAccessFile(src, "r").use { raf ->
                val len = raf.length()
                val top = movBoxes(raf, 0, len)
                val moov = top.firstOrNull { it.type == "moov" } ?: return@runCatching false
                val mdat = top.firstOrNull { it.type == "mdat" } ?: return@runCatching false
                val moovKids = movBoxes(raf, moov.payload, moov.end)
                val mvhd = moovKids.firstOrNull { it.type == "mvhd" } ?: return@runCatching false
                val mvhdRaw = movRead(raf, mvhd) ?: return@runCatching false

                for (trak in moovKids.filter { it.type == "trak" }) {
                    val tbs = movBoxes(raf, trak.payload, trak.end)
                    val mdia = tbs.firstOrNull { it.type == "mdia" } ?: continue
                    val mbs = movBoxes(raf, mdia.payload, mdia.end)
                    val hdlr = mbs.firstOrNull { it.type == "hdlr" } ?: continue
                    val hb = movRead(raf, hdlr) ?: continue
                    if (hb.size < 20 || String(hb, 16, 4, Charsets.US_ASCII) != "vide") continue

                    val tkhd = tbs.firstOrNull { it.type == "tkhd" }?.let { movRead(raf, it) }
                        ?: continue
                    val edts = tbs.firstOrNull { it.type == "edts" }?.let { movRead(raf, it) }
                    val mdhd = mbs.firstOrNull { it.type == "mdhd" }?.let { movRead(raf, it) }
                        ?: continue
                    val mdiaHdlr = movRead(raf, hdlr) ?: continue
                    val minf = mbs.firstOrNull { it.type == "minf" } ?: continue
                    val nbs = movBoxes(raf, minf.payload, minf.end)
                    val vmhd = nbs.firstOrNull { it.type == "vmhd" }?.let { movRead(raf, it) }
                    val minfHdlr = nbs.firstOrNull { it.type == "hdlr" }?.let { movRead(raf, it) }
                    val dinf = nbs.firstOrNull { it.type == "dinf" }?.let { movRead(raf, it) }
                    val stbl = nbs.firstOrNull { it.type == "stbl" } ?: continue
                    val sbs = movBoxes(raf, stbl.payload, stbl.end)
                    // 白名单：stsd/stts/ctts/cslg/stss/sdtp/stsc/stsz/stco/co64 + HEVC 分组的 sgpd/sbgp。
                    // 直接丢掉 trak 级 tapt/meta 等苹果私有 box，它们是系统解析器报错的根源。
                    val keep = setOf(
                        "stsd", "stts", "ctts", "cslg", "stss", "sdtp", "stsc", "stsz",
                        "stco", "co64", "sgpd", "sbgp"
                    )
                    val tables = sbs.filter { it.type in keep }
                    if (tables.none { it.type == "stco" || it.type == "co64" }) return@runCatching false
                    val tableRaws = tables.map { movRead(raf, it) ?: return@runCatching false }

                    fun buildMoov(delta: Long): ByteArray? {
                        val parts = ArrayList<ByteArray>(tables.size)
                        for (idx in tables.indices) {
                            val tag = tables[idx].type
                            val base = tableRaws[idx]
                            if (tag != "stco" && tag != "co64") {
                                parts.add(base)
                                continue
                            }
                            val raw = base.copyOf()
                            val n = beU32(raw, 12)
                            var pos = 16
                            for (i in 0 until n) {
                                if (tag == "stco") {
                                    val old = beU32(raw, pos).toLong()
                                    val nv = old + delta
                                    if (nv < 0 || nv > 0xFFFFFFFFL) return null
                                    putBe32(raw, pos, nv.toInt())
                                    pos += 4
                                } else {
                                    val old = beU64(raw, pos)
                                    val nv = old + delta
                                    if (nv < 0) return null
                                    putBe64(raw, pos, nv)
                                    pos += 8
                                }
                            }
                            parts.add(raw)
                        }
                        val stblPayload = movCat(*parts.toTypedArray())
                        val stblBox = movBox("stbl", stblPayload)
                        val minfBox = movBox("minf", movCat(vmhd, minfHdlr, dinf, stblBox))
                        val mdiaBox = movBox("mdia", movCat(mdhd, mdiaHdlr, minfBox))
                        val trakBox = movBox("trak", movCat(tkhd, edts, mdiaBox))
                        return movBox("moov", movCat(mvhdRaw, trakBox))
                    }

                    val moov0 = buildMoov(0) ?: return@runCatching false
                    val ftypPayload = "qt  ".toByteArray(Charsets.US_ASCII) +
                        ByteArray(4) +
                        "qt  ".toByteArray(Charsets.US_ASCII) +
                        "qt  ".toByteArray(Charsets.US_ASCII)
                    val ftyp = movBox("ftyp", ftypPayload)
                    val newMdatPayload = ftyp.size.toLong() + moov0.size.toLong() + 8L
                    val delta = newMdatPayload - mdat.payload
                    val moovFinal = buildMoov(delta) ?: return@runCatching false
                    if (moovFinal.size != moov0.size) return@runCatching false

                    FileOutputStream(tmp).use { fos ->
                        fos.write(ftyp)
                        fos.write(moovFinal)
                        val mdatPayloadLen = mdat.end - mdat.payload
                        if (mdatPayloadLen > 0xFFFFFFFFL) return@runCatching false
                        val mdatHdr = ByteArray(8)
                        putBe32(mdatHdr, 0, (mdatPayloadLen + 8).toInt())
                        System.arraycopy("mdat".toByteArray(Charsets.US_ASCII), 0, mdatHdr, 4, 4)
                        fos.write(mdatHdr)
                        raf.seek(mdat.payload)
                        val buf = ByteArray(256 * 1024)
                        var left = mdatPayloadLen
                        while (left > 0) {
                            val r = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (r <= 0) break
                            fos.write(buf, 0, r)
                            left -= r
                        }
                        if (left != 0L) return@runCatching false
                    }
                    out.delete()
                    if (!tmp.renameTo(out)) return@runCatching false
                    prune(out.parentFile)
                    return@runCatching true
                }
                false
            }
        }.getOrDefault(false)
        if (!ok) tmp.delete()
        return ok
    }


    private fun sizeOf(context: Context, uri: Uri): Long? {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: return null)
            return if (f.isFile) f.length() else null
        }
        runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                if (pfd.statSize > 0) return pfd.statSize
            }
        }
        return runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
        }.getOrNull()
    }

    private fun openAt(context: Context, uri: Uri, start: Long): java.io.InputStream? {
        if (uri.scheme == "file") {
            val raf = runCatching { RandomAccessFile(File(uri.path!!), "r") }.getOrNull() ?: return null
            runCatching { raf.seek(start) }.onFailure { raf.close(); return null }
            return object : java.io.InputStream() {
                override fun read(): Int = raf.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = raf.read(b, off, len)
                override fun close() = raf.close()
            }
        }
        val pfd: ParcelFileDescriptor =
            runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
        val fis = FileInputStream(pfd.fileDescriptor)
        runCatching { fis.channel.position(start) }.onFailure { fis.close(); return null }
        return fis
    }

    /**
     * 缓存目录别无限长：一段 4K 实况就是二十几兆，光按条数限会吃掉几百兆。
     * 口径是"总量 120MB、最多 40 段"，按最近使用时间从旧的开始丢。
     */
    private fun prune(dir: File?) {
        val files = dir?.listFiles() ?: return
        if (files.size <= 8) return
        var total = files.sumOf { it.length() }
        val byAge = files.sortedByDescending { it.lastModified() }
        var kept = 0
        for (f in byAge) {
            kept++
            if (kept > 40 || total > 120L * 1024 * 1024) {
                total -= f.length()
                f.delete()
            }
        }
    }
}
