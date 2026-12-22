package com.heifviewer.ui.viewer

/** 原生层给的元数据是 "S|分组" / "K|键|值"，这里整理成一张张分组表。 */
object MetaFormat {

    data class Section(val title: String, val rows: List<Pair<String, String>>)

    fun parse(lines: Array<String>?): List<Section> {
        if (lines == null) return emptyList()
        val out = ArrayList<Section>()
        var title = "参数"
        var rows = ArrayList<Pair<String, String>>()
        fun flush() {
            if (rows.isNotEmpty()) {
                out.add(Section(title, rows))
                rows = ArrayList()
            }
        }
        for (line in lines) {
            val p = line.split('|')
            when {
                p.size >= 2 && p[0] == "S" -> {
                    flush()
                    title = p[1]
                }
                p.size >= 3 && p[0] == "K" -> rows.add(p[1] to p[2])
            }
        }
        flush()
        return out
    }

    fun value(lines: Array<String>?, key: String): String? =
        lines?.firstOrNull { it.startsWith("K|$key|") }?.split('|')?.getOrNull(2)

    /** 毫秒时间戳 -> "2026年12月3日 16:13:48"，精确到秒，用来对比两个时间到底是不是同一个 */
    fun prettyDateSec(ms: Long): String {
        if (ms <= 0L) return ""
        val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        val mo = c.get(java.util.Calendar.MONTH) + 1
        val d = c.get(java.util.Calendar.DAY_OF_MONTH)
        val h = c.get(java.util.Calendar.HOUR_OF_DAY).toString().padStart(2, '0')
        val mi = c.get(java.util.Calendar.MINUTE).toString().padStart(2, '0')
        val se = c.get(java.util.Calendar.SECOND).toString().padStart(2, '0')
        return "${c.get(java.util.Calendar.YEAR)}年${mo}月${d}日 $h:$mi:$se"
    }

    /** 毫秒时间戳 -> "2026年12月3日 16:13"（添加时间这种系统时间用） */
    fun prettyDate(ms: Long): String {
        if (ms <= 0L) return ""
        val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        val mo = c.get(java.util.Calendar.MONTH) + 1
        val d = c.get(java.util.Calendar.DAY_OF_MONTH)
        val h = c.get(java.util.Calendar.HOUR_OF_DAY).toString().padStart(2, '0')
        val mi = c.get(java.util.Calendar.MINUTE).toString().padStart(2, '0')
        return "${c.get(java.util.Calendar.YEAR)}年${mo}月${d}日 $h:$mi"
    }

    /** "2026-12-03 16:13:48" -> "2026年12月3日 16:13" */
    fun prettyDate(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val parts = raw.trim().split(' ')
        val d = parts.getOrNull(0)?.split('-') ?: return raw
        if (d.size < 3) return raw
        val month = d[1].toIntOrNull()?.toString() ?: d[1]
        val day = d[2].toIntOrNull()?.toString() ?: d[2]
        val time = parts.getOrNull(1)?.split(':')?.let {
            if (it.size >= 2) " ${it[0]}:${it[1]}" else ""
        } ?: ""
        return "${d[0]}年${month}月${day}日$time"
    }
}