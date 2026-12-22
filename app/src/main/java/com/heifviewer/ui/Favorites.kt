package com.heifviewer.ui

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract

/**
 * 精选集 = 收藏过的那几张照片，只存一份"卷:相对路径"的字符串集合。
 *
 * 三件事刻意不做：
 * 1. **不存自己的顺序**：用户定了"精选集排序跟图库排序走"，所以这里只有"在不在"，没有"第几个"；
 * 2. **不存缩略图**：收藏只是个记号，照片本身还在原处，扫盘时重新出图即可；
 * 3. **不跨进程广播**：相册页和查看器在同一个进程里，一个共享的回调就够，不需要广播。
 *
 * 键为什么不是 URI 原文：同一张照片在不同页面会拿三种 URI —— 图库里是 SAF 的
 * `content://.../document/primary%3Asony%20HIF%2Fa.HEIF`，回收站里是 `file:///.../trash/<id>`，
 * 恢复前后又是绝对路径。按原文比，最近删除那页的爱心永远亮不起来。
 * 一律先抽成"卷:相对路径"（内部存储省掉卷名，和 SAF 的 primary: 对上），
 * 三个页面才认得出是同一张。
 */
object Favorites {

    private const val KEY = "favs"

    private var prefs: SharedPreferences? = null
    private val listeners = ArrayList<() -> Unit>()

    /** 进程内第一次用到时调一次；重复调没有副作用 */
    fun attach(ctx: Context) {
        if (prefs == null) {
            prefs = ctx.applicationContext.getSharedPreferences("viewer", Context.MODE_PRIVATE)
            migrate()
        }
    }

    /** 老版本存的是 URI 原文，第一次起来时一次性改写成新键 —— 幂等，认不出的键原样留着 */
    private fun migrate() {
        val p = prefs ?: return
        val raw = HashSet(p.getStringSet(KEY, emptySet()) ?: emptySet())
        val mapped = raw.map { key(it) }.toSet()
        if (mapped != raw) p.edit().putStringSet(KEY, mapped).apply()
    }

    private fun read(): MutableSet<String> {
        val p = prefs ?: return HashSet()
        // getStringSet 返回的是内部实例，直接改会污染缓存 —— 一律拷一份
        return HashSet(p.getStringSet(KEY, emptySet()) ?: emptySet())
    }

    fun isFav(uri: String): Boolean = read().contains(key(uri))

    /** 一次性拷一份出来给网格画角标用 —— 逐格调 isFav 等于每格拷一遍整个集合 */
    fun keys(): Set<String> = read()

    fun count(): Int = read().size

    /**
     * 收藏 / 取消收藏。
     * @return 收藏之后的真实状态（true = 现在在精选集里）
     */
    fun toggle(uri: String): Boolean {
        val p = prefs ?: return false
        val set = read()
        val k = key(uri)
        val on = if (set.contains(k)) {
            set.remove(k)
            false
        } else {
            set.add(k)
            true
        }
        p.edit().putStringSet(KEY, set).apply()
        listeners.forEach { it() }
        return on
    }

    /**
     * 明确设成"收藏"或"不收藏"，已经是对的就什么都不做。
     * 批量收藏要按一个方向统一走（不是逐张 toggle），否则一半会被反着点回去。
     */
    fun setFav(uri: String, on: Boolean) {
        val p = prefs ?: return
        val set = read()
        val k = key(uri)
        if (set.contains(k) == on) return
        if (on) set.add(k) else set.remove(k)
        p.edit().putStringSet(KEY, set).apply()
        listeners.forEach { it() }
    }

    /**
     * 批量设一个方向：**一次落盘、一次通知**。
     * 逐张 setFav 会触发 N 次列表重建，几十张就能把网格卡一下。
     */
    fun setFavs(uris: List<String>, on: Boolean) {
        val p = prefs ?: return
        val set = read()
        var changed = false
        uris.forEach { u ->
            val k = key(u)
            if (set.contains(k) != on) {
                if (on) set.add(k) else set.remove(k)
                changed = true
            }
        }
        if (!changed) return
        p.edit().putStringSet(KEY, set).apply()
        listeners.forEach { it() }
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    /**
     * 文件夹改名：把键前缀 [old] + "/" 的那些整批挪到 [new] + "/" 下面。
     *
     * 键本来就是"卷:相对路径"，改名只是路径换了一段，所以收藏不用丢 ——
     * 改完下一次扫盘，新路径算出来的键正好落在这批里，爱心还是亮的。
     */
    fun remapPrefix(old: String, new: String) {
        val p = prefs ?: return
        val o = old.trimEnd('/') + "/"
        val n = new.trimEnd('/') + "/"
        if (o == n) return
        val set = read()
        val moved = HashSet<String>()
        set.forEach { k -> if (k.startsWith(o)) moved.add(n + k.removePrefix(o)) }
        if (moved.isEmpty()) return
        set.removeAll { it.startsWith(o) }
        set.addAll(moved)
        p.edit().putStringSet(KEY, set).apply()
        listeners.toList().forEach { it() }
    }

    // ------------------------------------------------------------------ 键

    /**
     * 任意一种 URI / 路径 -> 收藏键。
     *
     * - SAF 的 document URI：取 documentId，`primary:a/b` 归成 `a/b`；
     * - file:// 或绝对路径：回收站里的那份先认回原路径，再按卷归一；
     * - 别的（媒体库的 content://media/... 之类）认不出版籍，原样留着当键。
     */
    fun key(raw: String): String {
        if (raw.isEmpty()) return raw
        val uri = runCatching { Uri.parse(raw) }.getOrNull()
        return when (uri?.scheme) {
            "file" -> pathKey(uri.path ?: return raw)
            "content" -> contentKey(uri)
            null -> pathKey(raw)
            else -> raw
        }
    }

    private fun contentKey(uri: Uri): String = runCatching {
        val id = DocumentsContract.getDocumentId(uri)
        when {
            id.isBlank() -> uri.toString()
            id.startsWith("primary:") -> id.removePrefix("primary:")
            else -> id
        }
    }.getOrDefault(uri.toString())

    /** 绝对路径 -> `卷:相对路径`；内部存储省掉卷名 */
    private fun pathKey(abs: String): String {
        val origin = Trash.originOfPath(abs) ?: abs
        val p = origin.replace('\\', '/')
        return when {
            p.startsWith("/storage/emulated/0/") -> p.removePrefix("/storage/emulated/0/")
            p.startsWith("/sdcard/") -> p.removePrefix("/sdcard/")
            p.startsWith("/storage/") -> {
                val rest = p.removePrefix("/storage/")
                val slash = rest.indexOf('/')
                if (slash <= 0) p else "${rest.substring(0, slash)}:${rest.substring(slash + 1)}"
            }
            else -> p
        }
    }
}
