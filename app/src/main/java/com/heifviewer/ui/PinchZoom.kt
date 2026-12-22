package com.heifviewer.ui

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.PI

/**
 * 相册网格双指缩放：棋盘缩放 + 手势状态机 + 松手磁吸回弹，全部状态集中在这一个类里。
 *
 * ## 模型：照片嵌在一块无限方格纸上
 *
 * 棋盘是等距的格子平面，一格一张照片，按索引顺序填；屏幕只是这块棋盘上截出来的一扇窗口。
 * 捏合缩的不是"某几张照片"，而是棋盘本身：格宽 `cellW` 随双指间距连续变，列数 `columns(w)`
 * 由格宽反推（一行永远顶到右边缘），整块棋盘围着双指冻结的原点伸缩。
 *
 * 横向锚点只有三个：起手那一刻按双指落点在屏宽的左/中/右三分之一里定死（见 `anchorFrac`），
 * 贴左 = 左边缘钉死向右长，贴右 = 右边缘钉死向左长，居中 = 以本排中心为轴两边对称长。
 * 纵向由宿主决定钉哪一排：宿主起手算好"双指那一横排"并把当前行号传进来（`originScrollY`），
 * 这一类只负责把那一排钉回起手的屏幕高度。其余照片跟着自己的格子走。
 *
 * 于是"换档"只是"一行能放几格变了"：照片仍嵌在同一块方格纸上，只是换了格子。换格那一下由
 * 宿主做交叉淡化（旧格原位淡出 / 新格原位淡入），棋盘本身的缩放不需要任何插值。
 *
 * 一次捏合是一个事务：
 * `begin` →（`dragSpan` / `dragCell` 反复）→ `release` → `startSettle` →（`stepSettle` 直到收敛）→ `finish`
 *
 * ## 明确不做
 * - 整屏双层交叉淡化：白底上就是"整屏闪一下"；
 * - 逐格矩形插值滑动：换档时照片互相压盖、格间露白条；
 * - 换档时冻结列数、只缩格宽：缩到更多列时右侧必然留白。
 */
class PinchZoom(
    private val gap: Float,
    private val minCols: Int,
    private val maxCols: Int,
    /**
     * 可停的档位表（如 3 / 5 / 7 / 9）。手势期列数仍然连续（4、6、8 也会被画出来），
     * 松手时只吸附到表里最近的那一档；空表则退化为"每个整数列都算一档"。
     */
    private val stops: IntArray = IntArray(0)
) {

    /**
     * 起手阈值：手势在某个方向上走满这么多"档位坐标"（相邻两档之间记 1.0）才锁定换档。
     * 0.20：走满两档之间 20% 的跨度就锁下一档——换档意图优先，手指不用非捏到中点。
     */
    private val LOCK_START = 0.20f

    /**
     * 捏合增益：格宽按 (span/span0)^SPAN_GAIN 变，等于 1 就是"手指张多少、格子大多少"（1:1 跟手）。
     *
     * 以前是 0.60（手指走得多、格子动得少）。代价是 9 列一路捏到 3 列要双指张开 6 倍多：
     * 平板屏宽 1680px，等于两指从相距 200px 张到 1260px，真人张不开 ——
     * 用户反馈"放大很费劲、到不了 3 列"主要就是这个。1:1 之后 3 倍出头就能走完全程。
     */
    private val SPAN_GAIN = 1.00f

    /**
     * 松手落定：**不是弹簧**。3/5/7/9 之间只做单向缓出（`easeOutCubic`），
     * 从松手那一帧的格宽一路单调走到目标档，中途不回弹、不过冲、不反向。
     * 用户口径："3/5/7/9 这几种档位之间不采用回弹机制，检测到手势趋势就顺势往下一个档位丝滑过渡"。
     * 只有撞到 3 档可撑量 / 9 档下界时，那一小段才是真的往回弹（同样走这条曲线）。
     */
    private var settleFrom = 0f
    private var settleTo = 0f
    private var settleT = 0f
    private var settleDur = 0f
    /** 落定已经走了多少毫秒（只在日志里用，验"回弹 450ms"这类口径） */
    private var settleMs = 0f

    /** 可视内容宽，随 onSizeChanged 更新 */
    var contentW = 0f

    /** 连续格宽：手势期跟双指间距，回弹期跟弹簧；0 表示静止（此时按整数档铺满格宽绘制） */
    var cellW = 0f
        private set

    /** 双指按着（手势进行中） */
    var active = false
        private set

    /** 松手后正在磁吸回弹 */
    var settling = false
        private set

    /** 起手时的整数档，用来算回弹上限、也给宿主做统计 */
    var baseCols = 0
        private set

    /** 本次捏合最终吸附到的整数档 */
    var targetCols = 0
        private set

    /** 正在过渡（手势中或回弹中）：绘制要用连续格宽而不是整数档格宽 */
    val busy: Boolean get() = active || settling

    /** 起手档格距（含缝），纵向缩放轴 [originScrollY] 用它把"双指那一横排"钉回起手高度 */
    private var baseStep = 0f

    /**
     * 这一横排的网格锚在哪一侧。**起手那一刻定下来，整段手势不再改**：
     * 0 = 贴左边缘，0.5 = 居中，1 = 贴右边缘。
     */
    var anchorFrac = 0.5f
        private set

    /**
     * 这一帧的横向原点，即"第 0 格"的左边缘。
     *
     * 把网格当成**一张无限延伸的方格纸**，屏幕只是它的一扇窗：锚点那条格线钉死在
     * 屏幕的某个位置，格距一变，格子就从锚点往另一侧长，对面那一侧被窗户裁掉。
     * 因为方格纸是无限的，锚点可以真的钉住 —— 不需要"先让位、再拉回来"，
     * 横移不是被调小的，而是构造上不存在。
     *
     * 一档的两端，`n×格宽 + (n−1)×缝` 正好等于屏宽，此时 `over = 0`，三个锚点给的
     * 偏移都是 0 —— 到档那一刻自然就是干净的 n 列，撒手不需要再"落位"滑一下。
     *
     * - 贴左（anchorFrac=0）：左边缘钉死，偏移恒为 0，格子向右长；
     * - 居中（0.5）：中间那格的中心钉死，向两边对称长，偏移 = −over/2；
     * - 贴右（1）：右边缘钉死，格子向左长，偏移 = −over（盘面宽出来的部分全甩到左边去）。
     *
     * `over` 只在档内非零、且随格距单调变，所以手势里没有来回：一个方向让到底，换档时
     * 新盘正好 `over = 0` 落地。
     */
    fun originX(n: Int, w: Float): Float {
        if (w <= 0f || n <= 0) return 0f
        if (anchorFrac <= 0f) return 0f
        val wall = n * w + (n - 1) * gap
        val over = wall - contentW
        // 盘面比屏宽：锚点那条格线钉死，宽出来的部分甩到对面一侧（居中 = 两边平分）
        if (over > 0f) return -over * anchorFrac
        // 盘面比屏窄：只有 9 档撞到下限、继续往里捏那一段才会出现（外围留白）。
        // 这一段也按同一个锚点对齐 —— 居中时两边留白平分，原点仍是那一横排网格的中心；
        // 别的档位（drawRows 迟滞导致盘面暂时窄一点）照旧贴左，不跟着滑。
        if (n >= maxCols) return -over * anchorFrac
        return 0f
    }

    /**
     * 这一帧的纵向滚动：以**双指所在那一横排的中心线**为轴。
     *
     * 那一排的中心在 `(row0 + 0.5) × 格距 − 滚动`，让它保持在起手的屏幕位置：
     * `sy = 起手 sy + (row0 + 0.5) × (格距 − 起手格距)`。
     * 同样只跟格距有关，换档不产生纵向阶跃。
     */
    fun originScrollY(w: Float, rowNow: Int): Float {
        if (w <= 0f || baseStep <= 0f) return sy0
        val step = w + gap
        // 现在装着锚点照片的那一行，整格顶端钉回它起手时的屏幕位置。
        // 以前用的是"起手那一行的行号"，可一行几格一变，同一张照片的行号就变了
        // （9 列第 27 行 → 3 列第 76 行），按老行号算出来的滚动位置差了上万像素 ——
        // 手指底下那张照片被甩到屏幕外，松手再一夹，整面墙最后落在相册中段。
        return sy0 + rowNow * step - rowC * baseStep
    }
    private var span0 = 1f
    private var w0 = 0f
    /** 起手那一刻的滚动：缩放只绕冻结的原点/轴线做，不依赖列数 */
    private var sy0 = 0f
    /** 双指所在那一横排的行号 —— 纵向缩放轴（取这一排的中心线） */
    private var rowC = 0
    /** 格宽速度（px/秒），松手时作为弹簧初速 */
    private var vel = 0f
    private var prevW = 0f
    private var prevMs = 0L
    // --- 换档意图：只记"最远到过哪"，回来一点不取消 ---
    /** 起手档在档位表里的下标 */
    private var baseIdx = 0
    /** 手势里到过的最高 / 最低"档位坐标"（0 = 第一档，1 = 第二档…） */
    private var qMax = 0f
    private var qMin = 0f

    // ------------------------------------------------------------------ 布局

    /** 整数档 n 列时铺满可视宽的格宽 */
    fun fitCell(n: Int): Float =
        if (n <= 0 || contentW <= 0f) 0f else (contentW - gap * (n - 1)) / n

    /**
     * 连续格宽 [w] 下一行能放**整**几格：`floor`，保证 n 个格子（含缝）一定不超出可视宽。
     *
     * 这里必须是 floor 不能是 ceil：ceil 会在格宽刚比"n 列铺满"小一点点时就把列数抬到 n+1，
     * 那一帧多出来的第 n+1 列有三分之一被裁在屏幕外（1068px 的 4 列硬塞进 1080 宽）。
     * floor 的话，右边空出来的白条随捏合从 0 长到"刚好一格"，再长满那一刻列数 +1、
     * 新的一列正好填进那条白条 —— 几何上是连续的，没有"跳"。
     */
    fun columns(w: Float = cellW): Int {
        if (w <= 0f || contentW <= 0f) return baseCols.coerceIn(minCols, maxCols)
        // +0.5px：正好铺满那一档（w = fitCell(n)）时 (contentW+gap)/step 是 n.0，
        // 浮点误差会算成 n−0.0001，floor 之后少一列 —— 落定那一帧就会"少一列再补一列"
        return floor((contentW + gap + 0.5f) / (w + gap)).toInt().coerceIn(minCols, maxCols)
    }

    /**
     * 宿主这一帧实际按几列铺格子（会带换档迟滞，可能比 [columns] 少一列）。
     * 锚点必须和绘制用同一套列数：否则锚点按 n+1 列算出的横向偏移
     * （可以是 −1 个格距）配到 n 列的铺法上，整盘会左移一格、右边空出一条。
     */
    var drawCols = 0

    // ------------------------------------------------------------------ 手势

    /**
     * 起手。
     * @param cx 质心相对内容左缘的 x
     * @param cy 质心相对内容上缘的 y（未扣滚动）
     * @param span 第二指落下时的双指间距
     * @param count 当前照片总数（用于判断质心是否压在真实照片上）
     */
    fun begin(cols: Int, cell: Float, scrollY: Float, cx: Float, cy: Float, span: Float) {
        active = true
        settling = false
        baseCols = cols.coerceIn(minCols, maxCols)
        targetCols = baseCols
        w0 = cell.coerceAtLeast(1f)
        cellW = w0
        baseStep = w0 + gap
        sy0 = scrollY
        span0 = if (span > 1f) span else 1f

        // 横向锚点：起手就定死，整段手势不换（左 1/3 贴左、右 1/3 贴右、中间居中）
        val fRaw = cx / contentW.coerceAtLeast(1f)
        anchorFrac = when {
            fRaw < 1f / 3f -> 0f
            fRaw > 2f / 3f -> 1f
            else -> 0.5f
        }
        // 纵向缩放轴：双指所在那一横排。宿主的 lockBand 与这里用同一个 cy/scrollY 反查，
        // 起手那一帧 bandRowOf(baseCols) 恰好等于 rowC，纵向不跳
        rowC = floor((cy + scrollY) / baseStep).toInt().coerceAtLeast(0)

        baseIdx = if (stops.isEmpty()) 0 else stops.indexOf(baseCols).let { if (it < 0) 0 else it }
        qMax = 0f
        qMin = 0f

        vel = 0f
        prevW = cellW
        prevMs = 0L
    }

    /**
     * 双指间距变化。质心位置一并更新。
     */
    fun dragSpan(span: Float, nowMs: Long) {
        if (!active) return
        val f = span / span0
        if (f > 0f && f.isFinite()) {
            // 非线性增益：手指位移的指数被压到 SPAN_GAIN 次，缩放幅度小于手指位移
            val g = f.pow(SPAN_GAIN)
            dragCell(w0 * g, nowMs)
        } else clampCell(w0)
    }

    /**
     * 直接把格宽定成 [w]（真实手势与程序化模拟共用同一条后续处理）。
     */
    fun dragCell(w: Float, nowMs: Long) {
        if (!active) return
        clampCell(w)
        trackProgress()
        if (prevMs > 0L && nowMs > prevMs) {
            val inst = (cellW - prevW) * 1000f / (nowMs - prevMs).toFloat()
            vel = vel + (inst - vel) * 0.55f
        }
        prevW = cellW
        prevMs = nowMs
    }

    /**
     * 撞到两端以后还能再拽出来的总量（px，按**盘面宽**算，不是格宽）。
     *
     * - 3 档（最小列数）往上：盘面宽出去 200px，3 格均摊 ≈ 每格再撑 67px，
     *   多出来的被屏幕裁掉；锚点还是按 [originX] 的规则走（贴左往右撑、贴右往左撑、居中两边平分）。
     * - 9 档（最大列数）往下：盘面窄出来 200px，9 格均摊 ≈ 每格再缩 22px，
     *   外围就是空的（user 口径），不补画格子（见 GalleryGridView.boardOf）。
     */
    private val WALL_GIVE = 200f

    /** 3 档往后最多能撑到的格宽 */
    val cellCeil: Float get() = fitCell(minCols) + WALL_GIVE / minCols.coerceAtLeast(1)

    /** 9 档往后最多能缩到的格宽 */
    val cellFloor: Float get() = (fitCell(maxCols) - WALL_GIVE / maxCols.coerceAtLeast(1)).coerceAtLeast(24f)

    /**
     * 夹格宽：两端各有规矩。
     *
     * - 3 档（最小列数）往上：还能再撑 [OVER_GROW]，用 [rubberBand] 越拉越紧，
     *   拉到极限就基本不动了；松手按落定曲线弹回 3 档的格宽。
     * - 9 档（最大列数）往下：硬停。格宽再小一行就填不满，右侧会露背景，
     *   所以这里不给可拉量，靠"贴到就停"表达下界（用户：9 档以后不能再缩小）。
     */
    private fun clampCell(w: Float) {
        val lo = fitCell(maxCols).coerceAtLeast(1f)
        val hi = fitCell(minCols).coerceAtLeast(lo)
        val over = WALL_GIVE / minCols.coerceAtLeast(1)
        val under = WALL_GIVE / maxCols.coerceAtLeast(1)
        cellW = when {
            w > hi -> hi + rubberBand(w - hi, over)
            w < lo -> lo - rubberBand(lo - w, under)
            else -> w
        }
    }

    // ------------------------------------------------------------------ 松手

    /**
     * 松手：定档。**按手势趋势定，不按这一帧画到哪定** —— 手指已经走满 [LOCK_START] 就顺势
     * 收进下一档，哪怕画面上那一档还没铺到位，剩下的由落定曲线补齐（单向、不回弹）。
     * 没有任何趋势（qMax/qMin 都没过阈值）才落回起手那一档。
     */
    fun release(target: Int = 0): Int {
        targetCols = if (stops.isEmpty()) columns().coerceIn(minCols, maxCols) else lockedCols()
        return targetCols
    }

    /**
     * 手势进行中的"意图档位"：**跟着当前的格宽走**，不记"最远走到哪"。
     *
     * 规则是方向 + 阈值：往某方向从当前位置走满 [LOCK_START] 个档位坐标就进一档，之后每多满一档再进一档；
     * 反向走回来同样满阈值就退回上一档。两个方向各留 0.2 档死区，停在两档中间来回抖不会改档。
     *
     * （旧版记 qMax/qMin 极值，"过线后回退不撤"：手指捏到 9 又慢慢缩回 5，落定还是会跳到 9。
     * 用户口径要求中途跟手回去，所以这里改成按当前位置算。）
     */
    fun lockedCols(): Int {
        if (stops.isEmpty()) return columns().coerceIn(minCols, maxCols)
        val q = stopCoord(cellW) - baseIdx
        val fwd = if (q > 0f) stepsFrom(q) else 0
        val bwd = if (q < 0f) stepsFrom(-q) else 0
        val idx = (baseIdx + fwd - bwd).coerceIn(0, stops.size - 1)
        return stops[idx]
    }

    /**
     * 往某方向走了 [x] 个档位坐标时该进几档：走满 [LOCK_START] 进一档，之后每满一档再多进一档。
     * 起手阈值调高后，"轻轻捏一下"不会被判成换档，得真有点位移才走。
     */
    private fun stepsFrom(x: Float): Int {
        if (x < LOCK_START) return 0
        return floor(x - LOCK_START + 1.0).toInt().coerceAtLeast(1)
    }

    /**
     * 档位坐标：0 = 第一档、1 = 第二档……按格宽的对数线性映射，
     * 每一档的视觉跨度被拉成 1.0，换档阈值在任何两档之间都是同一段手指位移。
     */
    private fun stopCoord(w: Float): Float {
        val n = stops.size
        if (n < 2 || w <= 0f) return baseIdx.toFloat()
        val a0 = fitCell(stops[0])
        if (a0 <= 0f) return baseIdx.toFloat()
        if (w >= a0) return 0f
        for (i in 0 until n - 1) {
            val a = fitCell(stops[i])
            val b = fitCell(stops[i + 1])
            if (b <= 0f) break
            if (w > b) {
                val d = ln(a / b)
                return if (d > 0f) (i + (ln(a / w) / d).coerceIn(0f, 1f)) else i.toFloat()
            }
        }
        return (n - 1).toFloat()
    }

    /** 记录手势最远走到的档位坐标（正向 / 反向各一个极值） */
    private fun trackProgress() {
        if (stops.size < 2) return
        val q = stopCoord(cellW) - baseIdx
        if (q > qMax) qMax = q
        if (q < qMin) qMin = q
    }

    /**
     * 格宽 [w] 最近的那个档位。
     *
     * 用"格宽比的对数距离"而不是列数差：3→5 与 7→9 的视觉跨度是一样的，
     * 按列数取整会让档位越往后越容易跨过去，捏合手感忽轻忽重。
     */
    fun stopOf(w: Float = cellW): Int {
        if (stops.isEmpty()) return columns(w).coerceIn(minCols, maxCols)
        val usable = if (w > 0f) w else fitCell(targetCols)
        if (usable <= 0f) return stops.first().coerceIn(minCols, maxCols)
        var best = stops.first()
        var bestD = Float.MAX_VALUE
        for (s in stops) {
            val fs = fitCell(s)
            if (fs <= 0f) continue
            val d = abs(ln(usable / fs))
            if (d < bestD) {
                bestD = d
                best = s
            }
        }
        return best.coerceIn(minCols, maxCols)
    }

    /** 回弹起点：过冲要夹在 [起手格宽, 目标格宽] 这一段里，不能让格宽反弹回去反推出多一列 */
    /**
     * 起落定。返回 false 表示本来就贴在目标档上，可以立即落定。
     */
    fun startSettle(animate: Boolean = true, minDurMs: Float = 0f): Boolean {
        val tw = fitCell(targetCols)
        active = false
        if (!animate || (tw <= 0f) || abs(cellW - tw) < 0.5f) {
            cellW = 0f
            settling = false
            return false
        }
        settleFrom = cellW
        settleTo = tw
        settleT = 0f
        settleMs = 0f
        // 距离越远走得越久；松手越快收得越利落（顺势，不是黏住）
        val d = abs(tw - cellW)
        // 撞到 3 档以后撑出来的那一段（回弹）单独走一条慢曲线：整体 450ms，收得从容一点；
        // 档与档之间的落定仍按距离/松手速度走 140~340ms，那是"顺势进下一档"，不该拖。
        // 两端拽出去的那一段（3 档撑出来 / 9 档缩进去）都算回弹，统一 450ms
        val overPull = cellW > fitCell(minCols) + 0.5f || cellW < fitCell(maxCols) - 0.5f
        settleDur = if (overPull) 450f
        else (150f + d * 0.55f + abs(vel) * 0.04f).coerceIn(140f, 340f)
        // 一次换档的过渡过程不少于 minDurMs（口径："从起手到落定至少 300ms"）。
        // 手一抖就抬起来时，140~340ms 的回弹收得太快，整墙"啪"一下换完，快得看不出在动。
        if (minDurMs > settleDur) settleDur = minDurMs
        settling = true
        return true
    }

    /**
     * 落定步进；返回 false 表示已经停在目标档上（此时 [cellW] 归 0，改按整数档格宽绘制）。
     *
     * 单调缓出：`t` 只增、`easeOutCubic` 只增，所以格宽单向收敛，永远不越过目标，
     * 也就不会在收尾那两帧多推出一列再退回去。
     */
    fun stepSettle(dtMs: Float): Boolean {
        if (!settling) return false
        val dur = if (settleDur <= 1f) 1f else settleDur
        settleMs += dtMs
        settleT = (settleT + dtMs / dur).coerceIn(0f, 1f)
        val k = 1f - settleT
        val e = 1f - k * k * k
        cellW = settleFrom + (settleTo - settleFrom) * e
        if (settleT >= 1f) {
            settling = false
            cellW = 0f
            return false
        }
        return true
    }

    /** 收拾干净（落定或被打断），不动布局 */
    fun finish() {
        active = false
        settling = false
        cellW = 0f
    }
}
