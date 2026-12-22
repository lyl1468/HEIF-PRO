package com.heifviewer.ui

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 应用自己的回收站。
 *
 * 为什么不用系统的？系统那条（MediaStore.createTrashRequest）只认相册/媒体库维度，
 * 文件管理的"最近删除"是 OPPO 私有库，第三方写不进去 —— 两套都不归我们管。
 * 自己做一份，恢复/清空/过期全在手里，行为可预期。
 *
 * 存放位置：externalFilesDir/trash（和相册同分区，move 是 rename，8MB 的 HEIF 也是瞬间；
 * 又在 Android/data 里，媒体库扫不到，卸载随 App 一起清 —— 这正好是"最近删除"的语义）。
 */
object Trash {

    /** 保留 30 天，和 iOS 最近删除同一条规则 */
    const val KEEP_DAYS = 30
    private const val INDEX = "index.json"

    data class Entry(
        val id: String,
        val name: String,
        val origPath: String,
        val deletedAt: Long,
        val size: Long,
        /** 实况照片的动态片段（同批搬进回收站的 .MOV/.MP4）；没有实况时为空串 */
        val motionId: String = "",
        val motionOrigPath: String = "",
        /** 删除前这张照片在图库里的"添加时间"与来源：恢复时原样还回去，不让它变成恢复那一刻 */
        val addedAt: Long = 0L,
        val addedSrc: Int = ADDED_SRC_NONE
    ) {
        fun file(dir: File) = File(dir, id)
        fun motionFile(dir: File): File? =
            if (motionId.isNotEmpty()) File(dir, motionId) else null
    }

    private var ctx: Context? = null
    private var dir: File? = null
    private val entries = ArrayList<Entry>()
    private val listeners = ArrayList<() -> Unit>()

    fun attach(context: Context) {
        if (ctx != null) return
        val app = context.applicationContext
        ctx = app
        dir = (app.getExternalFilesDir(null) ?: app.filesDir).let { File(it, "trash") }
        dir?.let { if (!it.exists()) it.mkdirs() }
        load()
        prune()
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyChanged() = listeners.toList().forEach { it() }

    // ------------------------------------------------------------------ 读

    /**
     * 重新读一遍磁盘上的索引。
     *
     * 进「最近删除」这一页时调：文件可能被系统清理、被别的进程动过，
     * 内存里那份不一定还准；进程活着的时候改目录，只有重读才看得见。
     */
    fun refresh() {
        load()
        prune()
    }

    fun list(): List<Entry> = entries.toList()

    fun count(): Int = entries.size

    fun totalBytes(): Long = entries.sumOf { it.size }

    /** 某张照片在不在回收站里（按原路径判断，用于图库里的提示） */
    fun holds(origPath: String): Boolean = entries.any { it.origPath == origPath }

    /**
     * 回收站里的那份文件（绝对路径）原本住在哪儿。
     *
     * 收藏键要按"原路径"算：照片删进来之后 URI 变成 trash/<id>，
     * 只有顺着这一条找回 origPath，最近删除那页才能和图库认成同一张。
     */
    fun originOfPath(path: String): String? {
        val d = dir ?: return null
        if (!path.startsWith(d.absolutePath + "/")) return null
        val id = path.substringAfterLast('/')
        return entries.firstOrNull { it.id == id }?.origPath?.takeIf { it.isNotEmpty() }
    }

    fun uriOf(e: Entry): Uri? = dir?.let { Uri.fromFile(e.file(it)) }

    /** 这一条的实体文件（回收站里的那份） */
    fun fileOf(e: Entry): File? = dir?.let { e.file(it) }

    /** 这一条的实况片段（回收站里的那份）；没有或已丢失返回 null */
    fun motionFileOf(e: Entry): File? = dir?.let { d ->
        e.motionFile(d)?.takeIf { it.isFile && it.length() > 0 }
    }

    // ------------------------------------------------------------------ 写

    /**
     * 文件搬进来。同分区是 rename，跨分区退回"复制 + 删原件"，两种都算成功。
     * 失败返回 null —— 调用方不要在这种情况下把网格里那一格收掉，否则会"看着删了、其实还在"。
     */
    fun moveIn(file: File, addedAt: Long = 0L, addedSrc: Int = ADDED_SRC_NONE): Entry? {
        val d = dir ?: return null
        if (!file.isFile) return null
        if (!d.exists()) d.mkdirs()
        val ts = System.currentTimeMillis()
        val id = "$ts-${file.name}"
        val dst = File(d, id)
        if (dst.exists()) dst.delete()
        val ok = moveFile(file, dst)
        if (!ok) {
            runCatching { dst.delete() }
            return null
        }
        // 实况照片：同目录同基名的 .MOV/.MP4 一起搬进回收站，最近删除里才还能播
        var motionId = ""
        var motionOrig = ""
        val live = PhotoLibrary.liveSibling(file)
        if (live != null && live.isFile) {
            val mid = "$ts-${live.name}"
            val mdst = File(d, mid)
            if (mdst.exists()) mdst.delete()
            if (moveFile(live, mdst)) {
                motionId = mid
                motionOrig = live.absolutePath
            } else {
                runCatching { mdst.delete() }
            }
        }
        val e = Entry(id, file.name, file.absolutePath, ts, dst.length(), motionId, motionOrig, addedAt, addedSrc)
        entries.add(0, e)
        entries.sortByDescending { it.deletedAt }
        persist()
        notifyChanged()
        return e
    }

    /** 同分区 rename，跨分区退回复制 + 删原件 */
    private fun moveFile(src: File, dst: File): Boolean = runCatching {
        if (src.renameTo(dst)) return@runCatching true
        src.copyTo(dst, overwrite = true)
        src.delete()
        dst.isFile
    }.getOrDefault(false)

    /**
     * 把媒体库里对应的那一行摘掉。
     *
     * 文件已经被搬进回收站了，媒体库里那条记录还指着原路径 —— 系统相册里会留下
     * 一张点不开的灰块。按路径先查，路径查不到（老版本扫进来的行没写 DATA）再按文件名查。
     */
    fun detachFromMediaStore(ctx: Context, path: String, name: String, motionPath: String = "", motionName: String = "") {
        detachOne(ctx, android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, path, name)
        if (motionPath.isNotEmpty() || motionName.isNotEmpty()) {
            detachOne(ctx, android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, motionPath, motionName)
        }
    }

    private fun detachOne(ctx: Context, col: Uri, path: String, name: String) {
        @Suppress("DEPRECATION")
        val dataCol = android.provider.MediaStore.MediaColumns.DATA
        @Suppress("DEPRECATION")
        val nameCol = android.provider.MediaStore.MediaColumns.DISPLAY_NAME
        val idCol = arrayOf(android.provider.MediaStore.MediaColumns._ID)
        if (path.isNotEmpty()) {
            val byPath = runCatching {
                ctx.contentResolver.query(col, idCol, "$dataCol=?", arrayOf(path), null)
            }.getOrNull()
            byPath?.use { cur ->
                if (cur.moveToFirst()) {
                    val id = cur.getLong(0)
                    runCatching {
                        ctx.contentResolver.delete(
                            android.content.ContentUris.withAppendedId(col, id), null, null
                        )
                    }
                    return
                }
            }
        }
        if (name.isBlank()) return
        val byName = runCatching {
            ctx.contentResolver.query(
                col, idCol, "$nameCol=?", arrayOf(name), "${android.provider.MediaStore.MediaColumns._ID} DESC"
            )
        }.getOrNull() ?: return
        byName.use { cur ->
            if (cur.moveToFirst()) {
                val id = cur.getLong(0)
                runCatching {
                    ctx.contentResolver.delete(
                        android.content.ContentUris.withAppendedId(col, id), null, null
                    )
                }
            }
        }
    }

    /**
     * 放回原处。原目录没了、或原位置已经有一张同名的，就不动 —— 这两种覆盖都会丢照片。
     * 恢复之后立刻让媒体扫描器重新收一遍，相册里马上能看到。
     */
    fun restore(e: Entry): Boolean {
        val d = dir ?: return false
        val src = e.file(d)
        if (!src.isFile) return false
        val target = File(e.origPath)
        val parent = target.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        if (target.exists()) return false
        // 实况片段也先查冲突：两张任一位置被占都不动，避免只恢复一半
        val msrc = e.motionFile(d)?.takeIf { it.isFile }
        val mtarget = if (msrc != null && e.motionOrigPath.isNotEmpty()) File(e.motionOrigPath) else null
        if (mtarget != null && mtarget.exists()) return false
        if (mtarget != null && mtarget.parentFile?.exists() == false) mtarget.parentFile?.mkdirs()
        val ok = runCatching {
            src.renameTo(target) || run {
                src.copyTo(target, overwrite = false)
                src.delete()
            }
        }.getOrDefault(false)
        if (!ok) {
            runCatching { if (target.isFile && target.length() > 0) target.delete() }
            return false
        }
        if (msrc != null && mtarget != null) {
            val mok = runCatching {
                msrc.renameTo(mtarget) || run {
                    msrc.copyTo(mtarget, overwrite = false)
                    msrc.delete()
                }
            }.getOrDefault(false)
            if (!mok) {
                runCatching { if (mtarget.isFile) mtarget.delete() }
            }
        }
        // 先把原来的"添加时间"钉回原路径：恢复后的第一次扫描会看到媒体库重新入库，
        // 不钉住就会把添加时间刷成恢复这一刻
        ctx?.let { PhotoLibrary.pinAdded(it, target.absolutePath, e.addedAt, e.addedSrc) }
        entries.removeAll { it.id == e.id }
        persist()
        notifyChanged()
        val scan = ArrayList<String>()
        scan.add(target.absolutePath)
        if (mtarget != null && mtarget.isFile) scan.add(mtarget.absolutePath)
        ctx?.let { MediaScannerConnection.scanFile(it, scan.toTypedArray(), null, null) }
        return true
    }

    /** 彻底删掉这几张 */
    fun purge(list: List<Entry>) {
        val d = dir ?: return
        list.forEach { e ->
            runCatching { e.file(d).delete() }
            runCatching { e.motionFile(d)?.delete() }
            entries.removeAll { it.id == e.id }
        }
        persist()
        notifyChanged()
    }

    fun purgeAll() = purge(entries.toList())

    /**
     * 文件夹改名：最近删除里那些"原本在旧路径下"的条目，原路径跟着改。
     *
     * 不然改名之后从回收站还原，会原地重建一个旧名字的文件夹，
     * 用户看到的就是"有两个长得一样的相簿"。
     */
    fun remapOrigPaths(oldPrefix: String, newPrefix: String) {
        val o = oldPrefix.trimEnd('/')
        val n = newPrefix.trimEnd('/')
        if (o.isEmpty() || o == n) return
        var hit = false
        val out = entries.map { e ->
            val p = e.origPath
            if (p == o || p.startsWith(o + File.separator)) {
                hit = true
                e.copy(origPath = n + p.removePrefix(o))
            } else e
        }
        if (!hit) return
        entries.clear()
        entries.addAll(out)
        persist()
        notifyChanged()
    }

    /** 过期清理：30 天前删掉的那些，App 一起来就顺手清 */
    fun prune() {
        val d = dir ?: return
        val cut = System.currentTimeMillis() - KEEP_DAYS * 24L * 3600_000L
        val dead = entries.filter { it.deletedAt < cut }
        if (dead.isEmpty()) return
        dead.forEach {
            runCatching { it.file(d).delete() }
            runCatching { it.motionFile(d)?.delete() }
        }
        entries.removeAll(dead.toSet())
        persist()
        notifyChanged()
    }

    /** 还有几天到期（1..30），列表里给个"还剩 N 天"的提示 */
    fun daysLeft(e: Entry): Int {
        val keep = KEEP_DAYS * 24L * 3600_000L
        val left = e.deletedAt + keep - System.currentTimeMillis()
        return (left / (24L * 3600_000L)).toInt().coerceIn(0, KEEP_DAYS)
    }

    // ------------------------------------------------------------------ 索引

    private fun load() {
        entries.clear()
        val d = dir ?: return
        val f = File(d, INDEX)
        if (!f.isFile) return
        runCatching {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val e = Entry(
                    id = o.getString("id"),
                    name = o.optString("name"),
                    origPath = o.optString("path"),
                    deletedAt = o.optLong("at"),
                    size = o.optLong("size"),
                    motionId = o.optString("motionId"),
                    motionOrigPath = o.optString("motionPath"),
                    addedAt = o.optLong("added", 0L),
                    addedSrc = o.optInt("addedSrc", ADDED_SRC_NONE)
                )
                if (e.file(d).isFile) entries.add(e)
            }
        }
        entries.sortByDescending { it.deletedAt }
    }

    private fun persist() {
        val d = dir ?: return
        runCatching {
            val arr = JSONArray()
            entries.forEach { e ->
                arr.put(
                    JSONObject()
                        .put("id", e.id)
                        .put("name", e.name)
                        .put("path", e.origPath)
                        .put("at", e.deletedAt)
                        .put("size", e.size)
                        .put("motionId", e.motionId)
                        .put("motionPath", e.motionOrigPath)
                        .put("added", e.addedAt)
                        .put("addedSrc", e.addedSrc)
                )
            }
            File(d, INDEX).writeText(arr.toString())
        }
    }
}
