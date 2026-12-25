package com.heifviewer.ui

/**
 * 排序维度。
 *
 * TAKEN = 拍摄时间（EXIF DateTimeOriginal，取不到时走原生元数据，见
 * [PhotoLibrary.shotMillis]）；ADDED = 添加时间（媒体库 date_added / 文件系统 / 本应用账本，
 * 见 `PhotoLibrary.stampTimes`）。两者是**两条独立的数据链**，任何一边取不到都只影响自己，
 * 绝不允许拿另一边顶上 —— 之前两档排出来一模一样，根因就是拍摄时间读失败后回落成了添加时间。
 */
enum class SortField { TAKEN, ADDED }

/** 排序方向 */
enum class SortDir { NEWEST, OLDEST }

/**
 * 相册的顺序只由这里产生。
 *
 * 网格绘制、查看器清单、翻页、打开转场全都吃 [sorted] 的输出，别处不许再排一遍：
 * 一旦有第二个地方按自己的口径排，列表和缩略图就会错位（点 A 打开 B）。
 *
 * 三条规则：
 *
 * 1. **未知（<= 0）永远在末尾**，正序反序都一样。缺时间的照片混在中间会让人以为排序坏了；
 * 2. 时间相同按文件名兜底，**兜底也跟着方向走**。原来恒为升序，"新→旧"下同一秒的一批
 *    会反过来按文件名正序排，看着就像这个维度没生效；
 * 3. 全程稳定排序：同样的输入永远得到同样的顺序，刷新、重进、换方向再换回来都不会抖。
 */
object PhotoOrder {

    fun sorted(list: List<Photo>, field: SortField, dir: SortDir): List<Photo> {
        if (list.size < 2) return list
        val cmp = Comparator<Photo> { a, b ->
            val ka = key(a, field)
            val kb = key(b, field)
            val ua = ka <= 0L
            val ub = kb <= 0L
            when {
                ua && ub -> byName(a, b, dir)
                ua -> 1
                ub -> -1
                ka != kb -> if (dir == SortDir.NEWEST) kb.compareTo(ka) else ka.compareTo(kb)
                else -> byName(a, b, dir)
            }
        }
        return list.sortedWith(cmp)
    }

    /**
     * 墙上的摆放顺序（系统默认）：iOS 原生相册那一套 —— **最早的在左上角，最新的在右下角**。
     *
     * 所以入口一进来停在最底那一行（最新），往上翻才是更早的照片，翻到顶就是相册开头。
     * [newestAtTop] 打开时反过来：最新的在第一行，往下翻才是更早的照片。
     * 这里只把 [sorted] 的结果整个倒过来（或不倒），不参与排序本身：排序口径仍然只有一处，
     * 墙、查看器、翻页、打开转场吃的都是同一个数组，倒序也是一起倒，不会出现"点 A 开 B"。
     */
    fun forWall(sorted: List<Photo>, newestAtTop: Boolean = false): List<Photo> =
        if (newestAtTop || sorted.size < 2) sorted else sorted.asReversed()

    /** 两个时间轴各自的取值，只此一处 */
    private fun key(p: Photo, field: SortField): Long =
        if (field == SortField.TAKEN) p.takenAt else p.addedAt

    /** 索尼 DSC0xxxx 是定长数字，字典序就是拍摄序；连拍/同秒也能有稳定顺序 */
    private fun byName(a: Photo, b: Photo, dir: SortDir): Int {
        val n = a.name.compareTo(b.name, ignoreCase = true)
        return if (dir == SortDir.NEWEST) -n else n
    }
}
