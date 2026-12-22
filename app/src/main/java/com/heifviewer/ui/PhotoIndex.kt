package com.heifviewer.ui

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import java.io.File

/**
 * 图库的本地持久化索引（SQLite）。
 *
 * 目的只有一个：冷启动先直接读索引把图库交给界面，不再每次逐张扫盘、读 EXIF / 原生元数据。
 * 后台只按目录修改时间做增量核对：没变的目录只 stat 一下，变了的目录才列文件；
 * 文件本身没变（大小 + mtime 相同）就复用索引里的宽高/拍摄/添加时间。
 *
 * 索引只保存"扫盘结果"，不保存缩略图位图；缩略图仍走 HeifLoader 的磁盘缓存。
 */
object PhotoIndex {

    private const val DB_NAME = "photo_index.db"
    private const val DB_VERSION = 2
    private const val PREFS = "photo_index_meta"
    private const val KEY_READY = "ready_roots"

    private const val T_ROOT = "roots"
    private const val T_DIR = "dirs"
    private const val T_ENTRY = "entries"

    private const val ENTRY_COLS =
        "uri,name,dir_key,dir_name,rel_dir,aspect,taken_at,added_at,added_src," +
            "fav_key,is_video,motion_path,duration_ms,size,mtime"

    private val prefLock = Any()

    private class RootCfg(
        val uri: Uri,
        val key: String,
        val dir: File?,
        val base: String?
    )

    private class StoredRoot(
        val complete: Boolean,
        val realFs: Boolean,
        val hotRel: String,
        val hotMtime: Long
    )

    private class Row(
        val photo: Photo,
        val relDir: String,
        val size: Long,
        val mtime: Long
    )

    private class Pending(
        val photo: Photo,
        val relDir: String,
        val size: Long,
        val mtime: Long
    )

    private class RootScan(
        val rows: List<Row>,
        val dirs: Map<String, Long>,
        val realFs: Boolean
    )

    // ------------------------------------------------------------------ DB

    private class DbHelper(context: Context) : SQLiteOpenHelper(
        context.applicationContext, DB_NAME, null, DB_VERSION
    ) {
        private val app = context.applicationContext

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            runCatching { db.enableWriteAheadLogging() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            createSchema(db)
            clearReadyPrefs(app)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $T_ENTRY")
            db.execSQL("DROP TABLE IF EXISTS $T_DIR")
            db.execSQL("DROP TABLE IF EXISTS $T_ROOT")
            createSchema(db)
            clearReadyPrefs(app)
        }
    }

    @Volatile
    private var helper: DbHelper? = null

    private fun dbHelper(context: Context): DbHelper {
        helper?.let { return it }
        synchronized(this) {
            helper?.let { return it }
            val h = DbHelper(context.applicationContext)
            helper = h
            return h
        }
    }

    private fun createSchema(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE $T_ROOT(" +
                "root_key TEXT PRIMARY KEY," +
                "tree_uri TEXT NOT NULL," +
                "complete INTEGER NOT NULL DEFAULT 0," +
                "real_fs INTEGER NOT NULL DEFAULT 0," +
                "hot_rel TEXT NOT NULL DEFAULT ''," +
                "hot_mtime INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE $T_DIR(" +
                "root_key TEXT NOT NULL," +
                "rel_dir TEXT NOT NULL," +
                "mtime INTEGER NOT NULL," +
                "PRIMARY KEY(root_key, rel_dir))"
        )
        db.execSQL(
            "CREATE TABLE $T_ENTRY(" +
                "root_key TEXT NOT NULL," +
                "uri TEXT NOT NULL," +
                "name TEXT NOT NULL," +
                "dir_key TEXT NOT NULL," +
                "dir_name TEXT NOT NULL," +
                "rel_dir TEXT NOT NULL," +
                "aspect REAL NOT NULL," +
                "taken_at INTEGER NOT NULL," +
                "added_at INTEGER NOT NULL," +
                "added_src INTEGER NOT NULL," +
                "fav_key TEXT NOT NULL," +
                "is_video INTEGER NOT NULL," +
                "motion_path TEXT NOT NULL," +
                "duration_ms INTEGER NOT NULL," +
                "size INTEGER NOT NULL," +
                "mtime INTEGER NOT NULL," +
                "PRIMARY KEY(root_key, uri))"
        )
        db.execSQL("CREATE INDEX idx_entry_root_name ON $T_ENTRY(root_key, name)")
        db.execSQL("CREATE INDEX idx_entry_root_mtime ON $T_ENTRY(root_key, mtime)")
    }

    // ------------------------------------------------------------------ prefs

    private fun readySet(context: Context): HashSet<String> {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return HashSet(p.getStringSet(KEY_READY, emptySet()) ?: emptySet())
    }

    private fun markReady(context: Context, rootKey: String) {
        synchronized(prefLock) {
            val app = context.applicationContext
            val set = readySet(app)
            if (set.add(rootKey)) {
                runCatching {
                    app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putStringSet(KEY_READY, set).commit()
                }
            }
        }
    }

    private fun clearReadyPrefs(context: Context) {
        synchronized(prefLock) {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_READY).apply()
        }
    }

    /** 主文件夹是否已有完整索引（轻量判断，不碰 SQLite）。 */
    fun hasCache(context: Context, roots: List<Uri>): Boolean {
        if (roots.isEmpty()) return false
        val main = PhotoLibrary.treeKey(roots[0])
        if (!readySet(context).contains(main)) return false
        return runCatching {
            File(context.applicationContext.getDatabasePath(DB_NAME).path).isFile
        }.getOrDefault(false)
    }

    // ------------------------------------------------------------------ public

    /**
     * 冷启动读缓存。返回 null 表示当前主文件夹还没有可用索引（需要走首次完整扫描）；
     * 返回 emptyList 表示索引完整且文件夹确实没有照片。
     */
    fun load(context: Context, roots: List<Uri>): List<Photo>? {
        val cfgs = configs(roots)
        if (cfgs.isEmpty()) return null
        val db = dbHelper(context).readableDatabase
        var any = false
        val out = ArrayList<Photo>()
        val seen = HashSet<String>()
        for (cfg in cfgs) {
            val root = rootInfo(db, cfg.key) ?: continue
            if (!root.complete) continue
            any = true
            val rows = readAllEntries(db, cfg.key).sortedBy { it.photo.name }
            for (r in rows) {
                if (seen.add(r.photo.favKey)) out.add(r.photo)
            }
        }
        return if (any) out else null
    }

    /** 首次安装 / 手动重载 / 目录改名删除后：整棵重建当前所有来源的索引。 */
    fun rebuildAll(context: Context, roots: List<Uri>): List<Photo> {
        val cfgs = configs(roots)
        if (cfgs.isEmpty()) return emptyList()
        for (cfg in cfgs) fullSaveRoot(context, cfg)
        return assembleFromDb(context, cfgs)
    }

    /**
     * 增量核对：只查目录变化，返回 null 表示没有任何变化（界面不用动）。
     * 单个来源索引异常时退回该来源的完整重建；完全失败由调用方兜底。
     */
    fun refresh(context: Context, roots: List<Uri>): List<Photo>? {
        val cfgs = configs(roots)
        if (cfgs.isEmpty()) return null
        var changed = false
        for (cfg in cfgs) {
            val res = try {
                incrementalRoot(context, cfg)
            } catch (_: Throwable) {
                false
            }
            when (res) {
                null -> Unit
                true -> changed = true
                false -> {
                    fullSaveRoot(context, cfg)
                    changed = true
                }
            }
        }
        return if (changed) assembleFromDb(context, cfgs) else null
    }

    /** 批量删除本地索引里的条目（移入最近删除后立刻生效，避免下次首帧闪一下已删照片）。 */
    fun removeUris(context: Context, uris: Collection<String>) {
        if (uris.isEmpty()) return
        val db = dbHelper(context).writableDatabase
        db.beginTransaction()
        try {
            for (u in uris) db.delete(T_ENTRY, "uri=?", arrayOf(u))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ------------------------------------------------------------------ roots

    private fun configs(roots: List<Uri>): List<RootCfg> {
        val seen = HashSet<String>()
        val out = ArrayList<RootCfg>()
        for (u in roots) {
            val key = PhotoLibrary.treeKey(u)
            if (!seen.add(key)) continue
            val dir = PhotoLibrary.dirOfTree(u)?.takeIf { it.isDirectory }
            val base = dir?.let {
                runCatching { it.canonicalPath }.getOrDefault(it.absolutePath).trimEnd('/')
            }
            out.add(RootCfg(u, key, dir, base))
        }
        return out
    }

    private fun absDirKey(cfg: RootCfg, rel: String): String =
        if (cfg.base != null) {
            if (rel.isEmpty()) cfg.base else "${cfg.base}/$rel"
        } else {
            "${cfg.key}|$rel"
        }

    private fun rootInfo(db: SQLiteDatabase, key: String): StoredRoot? {
        db.rawQuery(
            "SELECT complete,real_fs,hot_rel,hot_mtime FROM $T_ROOT WHERE root_key=?",
            arrayOf(key)
        ).use { c ->
            if (!c.moveToFirst()) return null
            return StoredRoot(
                complete = c.getInt(0) != 0,
                realFs = c.getInt(1) != 0,
                hotRel = c.getString(2) ?: "",
                hotMtime = c.getLong(3)
            )
        }
    }

    private fun assembleFromDb(context: Context, cfgs: List<RootCfg>): List<Photo> {
        val db = dbHelper(context).readableDatabase
        val out = ArrayList<Photo>()
        val seen = HashSet<String>()
        for (cfg in cfgs) {
            val root = rootInfo(db, cfg.key) ?: continue
            if (!root.complete) continue
            val rows = readAllEntries(db, cfg.key).sortedBy { it.photo.name }
            for (r in rows) {
                if (seen.add(r.photo.favKey)) out.add(r.photo)
            }
        }
        return out
    }

    // ------------------------------------------------------------------ full scan

    private fun fullSaveRoot(context: Context, cfg: RootCfg) {
        val scan = if (cfg.dir != null && cfg.dir.isDirectory) {
            scanFs(context, cfg, cfg.dir)
        } else {
            scanSaf(context, cfg)
        }
        val db = dbHelper(context).writableDatabase
        db.beginTransaction()
        try {
            db.delete(T_ENTRY, "root_key=?", arrayOf(cfg.key))
            db.delete(T_DIR, "root_key=?", arrayOf(cfg.key))
            val rc = ContentValues().apply {
                put("root_key", cfg.key)
                put("tree_uri", cfg.uri.toString())
                put("complete", 1)
                put("real_fs", if (scan.realFs) 1 else 0)
                put("hot_rel", "")
                put("hot_mtime", 0L)
            }
            db.insertWithOnConflict(T_ROOT, null, rc, SQLiteDatabase.CONFLICT_REPLACE)
            for (r in scan.rows) upsertEntry(db, cfg.key, r)
            for ((rel, mt) in scan.dirs) {
                val dv = ContentValues().apply {
                    put("root_key", cfg.key)
                    put("rel_dir", rel)
                    put("mtime", mt)
                }
                db.insertWithOnConflict(T_DIR, null, dv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            recomputeHot(db, cfg.key)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        markReady(context, cfg.key)
    }

    private fun scanFs(context: Context, cfg: RootCfg, rootDir: File): RootScan {
        val bases = ArrayList<Photo>()
        val dirs = HashMap<String, Long>()

        fun walk(dir: File, depth: Int, rel: String) {
            if (depth > 6) return
            // 先取修改时间再列目录：扫描过程中又有新变化时，下次核对能看到 mtime 不一致
            val mt = dir.lastModified()
            dirs[rel] = mt
            val kids = dir.listFiles() ?: return
            bases.addAll(PhotoLibrary.listFileEntries(kids, rel))
            for (k in kids) {
                if (k.isDirectory && !k.name.startsWith(".")) {
                    walk(k, depth + 1, if (rel.isEmpty()) k.name else "$rel/${k.name}")
                }
            }
        }
        walk(rootDir, 0, "")

        val relByUri = HashMap<String, String>(bases.size * 2)
        for (b in bases) relByUri[b.uri.toString()] = b.dirKey
        val finalBases = bases.map { b ->
            val abs = absDirKey(cfg, b.dirKey)
            b.copy(dirKey = abs, dirName = abs.substringAfterLast('/'))
        }
        val enriched = PhotoLibrary.enrichAll(context, finalBases)
        val rows = ArrayList<Row>(enriched.size)
        for (p in enriched) {
            val path = p.uri.path ?: continue
            val f = File(path)
            if (!f.isFile) continue
            rows.add(
                Row(
                    p,
                    relByUri[p.uri.toString()] ?: "",
                    f.length(),
                    f.lastModified()
                )
            )
        }
        return RootScan(rows, dirs, true)
    }

    private fun scanSaf(context: Context, cfg: RootCfg): RootScan {
        val raw = runCatching { PhotoLibrary.enumerate(context, cfg.uri) }.getOrDefault(emptyList())
        val rows = ArrayList<Row>(raw.size)
        for (p in raw) {
            val abs = absDirKey(cfg, p.dirKey)
            val q = p.copy(dirKey = abs, dirName = abs.substringAfterLast('/'))
            val f = if (q.uri.scheme == "file") q.uri.path?.let { File(it) } else null
            rows.add(Row(q, p.dirKey, f?.length() ?: 0L, f?.lastModified() ?: 0L))
        }
        return RootScan(rows, emptyMap(), false)
    }

    // ------------------------------------------------------------------ incremental

    /**
     * @return null = 无变化；true = 已更新；false = 需要退回完整扫描
     */
    private fun incrementalRoot(context: Context, cfg: RootCfg): Boolean? {
        val db = dbHelper(context).writableDatabase
        val root = rootInfo(db, cfg.key) ?: return false
        if (!root.complete || !root.realFs) return false
        val rootDir = cfg.dir
        if (rootDir == null || !rootDir.isDirectory) return false

        val storedDirs = queryDirs(db, cfg.key)
        if (storedDirs.isEmpty()) return false

        val queue = ArrayDeque<String>()
        val queued = HashSet<String>()
        fun enqueue(rel: String) {
            if (queued.add(rel)) queue.add(rel)
        }

        val missing = ArrayList<String>()
        for ((rel, oldMt) in storedDirs) {
            val d = dirFor(rootDir, rel)
            if (!d.isDirectory) {
                missing.add(rel)
                continue
            }
            val mt = d.lastModified()
            if (mt == 0L || mt != oldMt) enqueue(rel)
        }
        if (missing.contains("")) return false

        // 热点目录每次强制列一遍：防止部分外置盘/文件系统目录 mtime 粒度太粗，漏掉刚拍的照片
        if (root.hotRel.isNotEmpty()) {
            if (dirFor(rootDir, root.hotRel).isDirectory) enqueue(root.hotRel)
        }
        if (queue.isEmpty() && missing.isEmpty()) return null

        var changed = false
        val deletesUris = ArrayList<String>()
        val deletesDirs = ArrayList<String>()
        val dirUpserts = LinkedHashMap<String, Long>()
        val upserts = ArrayList<Row>()
        val pending = ArrayList<Pending>()
        val visited = HashSet<String>()
        var processed = 0

        if (missing.isNotEmpty()) {
            changed = true
            deletesDirs.addAll(missing)
        }

        while (queue.isNotEmpty()) {
            val rel = queue.removeFirst()
            if (!visited.add(rel)) continue
            if (++processed > 20000) return false
            val depth = if (rel.isEmpty()) 0 else rel.count { it == '/' } + 1
            if (depth > 6) continue
            val d = dirFor(rootDir, rel)
            if (!d.isDirectory) continue
            val mt = d.lastModified()
            val kids = d.listFiles() ?: return false

            if (!storedDirs.containsKey(rel) || storedDirs[rel] != mt) {
                dirUpserts[rel] = mt
                changed = true
            }

            if (depth < 6) {
                for (k in kids) {
                    if (!k.isDirectory || k.name.startsWith(".")) continue
                    val childRel = if (rel.isEmpty()) k.name else "$rel/${k.name}"
                    if (!storedDirs.containsKey(childRel)) enqueue(childRel)
                }
            }

            val bases = PhotoLibrary.listFileEntries(kids, rel)
            val storedRows = queryEntriesForDir(db, cfg.key, rel).associateBy { it.photo.name }
            val currentNames = HashSet<String>(bases.size * 2)
            val absDir = absDirKey(cfg, rel)
            for (base in bases) {
                val path = base.uri.path ?: continue
                val f = File(path)
                val size = f.length()
                val fm = f.lastModified()
                currentNames.add(base.name)
                val q = base.copy(dirKey = absDir, dirName = absDir.substringAfterLast('/'))
                val old = storedRows[base.name]
                if (old != null && old.size == size && old.mtime == fm) {
                    // 文件没变：宽高、两个时间直接复用，只刷新目录/实况等结构字段
                    val merged = q.copy(
                        aspect = old.photo.aspect,
                        takenAt = old.photo.takenAt,
                        addedAt = old.photo.addedAt,
                        addedSrc = old.photo.addedSrc,
                        favKey = old.photo.favKey
                    )
                    if (merged != old.photo) {
                        upserts.add(Row(merged, rel, size, fm))
                        changed = true
                    }
                } else {
                    pending.add(Pending(q, rel, size, fm))
                    changed = true
                }
            }
            for ((name, old) in storedRows) {
                if (!currentNames.contains(name)) {
                    deletesUris.add(old.photo.uri.toString())
                    changed = true
                }
            }
        }

        if (!changed) return null

        if (pending.isNotEmpty()) {
            val enriched = PhotoLibrary.enrichNew(context, pending.map { it.photo })
            val byUri = HashMap<String, Photo>(enriched.size * 2)
            for (p in enriched) byUri[p.uri.toString()] = p
            for (p in pending) {
                val ep = byUri[p.photo.uri.toString()] ?: p.photo
                upserts.add(Row(ep, p.relDir, p.size, p.mtime))
            }
        }

        db.beginTransaction()
        try {
            for (rel in deletesDirs) {
                db.delete(T_ENTRY, "root_key=? AND rel_dir=?", arrayOf(cfg.key, rel))
                db.delete(T_DIR, "root_key=? AND rel_dir=?", arrayOf(cfg.key, rel))
            }
            for (u in deletesUris) {
                db.delete(T_ENTRY, "root_key=? AND uri=?", arrayOf(cfg.key, u))
            }
            for ((rel, mt) in dirUpserts) {
                val dv = ContentValues().apply {
                    put("root_key", cfg.key)
                    put("rel_dir", rel)
                    put("mtime", mt)
                }
                db.insertWithOnConflict(T_DIR, null, dv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            for (r in upserts) upsertEntry(db, cfg.key, r)
            recomputeHot(db, cfg.key)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return true
    }

    private fun dirFor(rootDir: File, rel: String): File =
        if (rel.isEmpty()) rootDir else File(rootDir, rel)

    // ------------------------------------------------------------------ row io

    private fun rowFromCursor(c: Cursor): Row {
        val uriStr = c.getString(0)
        val fav = c.getString(9)
        val p = Photo(
            uri = Uri.parse(uriStr),
            name = c.getString(1),
            aspect = c.getFloat(5),
            takenAt = c.getLong(6),
            addedAt = c.getLong(7),
            addedSrc = c.getInt(8),
            favKey = if (fav.isNullOrEmpty()) Favorites.key(uriStr) else fav,
            dirKey = c.getString(2),
            dirName = c.getString(3),
            isVideo = c.getInt(10) != 0,
            motionPath = c.getString(11) ?: "",
            durationMs = c.getLong(12)
        )
        return Row(p, c.getString(4) ?: "", c.getLong(13), c.getLong(14))
    }

    private fun readAllEntries(db: SQLiteDatabase, rootKey: String): List<Row> {
        val out = ArrayList<Row>()
        db.rawQuery(
            "SELECT $ENTRY_COLS FROM $T_ENTRY WHERE root_key=?",
            arrayOf(rootKey)
        ).use { c ->
            while (c.moveToNext()) out.add(rowFromCursor(c))
        }
        return out
    }

    private fun queryEntriesForDir(db: SQLiteDatabase, rootKey: String, relDir: String): List<Row> {
        val out = ArrayList<Row>()
        db.rawQuery(
            "SELECT $ENTRY_COLS FROM $T_ENTRY WHERE root_key=? AND rel_dir=?",
            arrayOf(rootKey, relDir)
        ).use { c ->
            while (c.moveToNext()) out.add(rowFromCursor(c))
        }
        return out
    }

    private fun queryDirs(db: SQLiteDatabase, rootKey: String): HashMap<String, Long> {
        val out = HashMap<String, Long>()
        db.rawQuery(
            "SELECT rel_dir,mtime FROM $T_DIR WHERE root_key=?",
            arrayOf(rootKey)
        ).use { c ->
            while (c.moveToNext()) out[c.getString(0) ?: ""] = c.getLong(1)
        }
        return out
    }

    private fun upsertEntry(db: SQLiteDatabase, rootKey: String, r: Row) {
        val p = r.photo
        val cv = ContentValues().apply {
            put("root_key", rootKey)
            put("uri", p.uri.toString())
            put("name", p.name)
            put("dir_key", p.dirKey)
            put("dir_name", p.dirName)
            put("rel_dir", r.relDir)
            put("aspect", p.aspect)
            put("taken_at", p.takenAt)
            put("added_at", p.addedAt)
            put("added_src", p.addedSrc)
            put("fav_key", p.favKey)
            put("is_video", if (p.isVideo) 1 else 0)
            put("motion_path", p.motionPath)
            put("duration_ms", p.durationMs)
            put("size", r.size)
            put("mtime", r.mtime)
        }
        db.insertWithOnConflict(T_ENTRY, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun recomputeHot(db: SQLiteDatabase, rootKey: String) {
        var rel = ""
        var mt = 0L
        db.rawQuery(
            "SELECT rel_dir,mtime FROM $T_ENTRY WHERE root_key=? ORDER BY mtime DESC LIMIT 1",
            arrayOf(rootKey)
        ).use { c ->
            if (c.moveToFirst()) {
                rel = c.getString(0) ?: ""
                mt = c.getLong(1)
            }
        }
        db.execSQL(
            "UPDATE $T_ROOT SET hot_rel=?, hot_mtime=? WHERE root_key=?",
            arrayOf(rel, mt, rootKey)
        )
    }
}
