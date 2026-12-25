package com.heifviewer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import com.heifviewer.HeifLoader
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 相册网格：等大方格、照片按原比例完整显示，捏合改列数（2~7）后吸附。
 *
 * 触摸只在本层处理：单击打开、上下拖惯性滚动、双指连续缩放改列数（同时可双指拖动滚动）。
 * 捏合用自己算的 span/质心，第二根手指一落下就响应，不等 ScaleGestureDetector 的 slop。
 */
/** 缩略图两种排法：正方形填充（裁切） / 原比例完整（留白） */
enum class ThumbMode { FILL, FIT }

class GalleryGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        /** 双指缩放只停这四档：3 / 5 / 7 / 9。中间列数（4、6、8）只作为手势过渡被画出来，不停留 */
        val PINCH_STOPS = intArrayOf(3, 5, 7, 9)
        const val MIN_COLS = 3
        const val MAX_COLS = 9
        /** 逐帧打印棋盘几何 / 缩略图请求（排换档错位时改成 true，`adb logcat -s GRIDGEO THUMBREQ`） */
        private const val DEBUG_GEO = false
        /** 换档时统计"新盘还有多少格没有位图"（查缩小/放大时整片空格的闪屏，`adb logcat -s BLANK`） */
        private const val DEBUG_BLANK = false
        /** 逐帧打印"双指那一横排"的现场（查"这一排照片是否原地不动"，`adb logcat -s BANDPOS`） */
        private const val DEBUG_BAND = false

        /** 把任意列数归到最近的合法档位上（按格宽比取整，和捏合吸附同一套口径） */
        fun snapCols(n: Int): Int {
            if (n <= 0) return PINCH_STOPS.first()
            var best = PINCH_STOPS.first()
            var bestD = Double.MAX_VALUE
            for (st in PINCH_STOPS) {
                val d = abs(kotlin.math.ln(st.toDouble() / n))
                if (d < bestD) {
                    bestD = d
                    best = st
                }
            }
            return best
        }
    }

    var onOpen: ((Int) -> Unit)? = null
    var onColumnsChanged: ((Int) -> Unit)? = null

    // ------------------------------------------------------------------ 选择模式

    /** 选择模式开着的时候，点格子是"选中 / 取消"，不是打开照片 */
    var selecting = false
        private set
    private val picked = LinkedHashSet<Int>()

    /** 选中数量变了（0 张也要回调：按钮该变灰） */
    var onSelectionChanged: ((Int) -> Unit)? = null
    /** 长按一张就进选择模式（宿主负责切顶栏、切底栏） */
    var onLongPress: ((Int) -> Unit)? = null

    /**
     * 收藏过的那些（URI 集合）。
     *
     * 只当**状态标记**用：格子左下角点一颗小爱心，告诉人"这张已经在精选集里了"。
     * 不是按钮 —— 收藏的入口在查看器和多选后的工具条，格子里点它没有意义。
     * 宿主每次换列表时灌一份快照进来，网格这边不碰存储（逐格读 prefs 会把滚动拖垮）。
     */
    /** 收藏键集合（[Photo.favKey] 那一套）：图库 / 精选集 / 最近删除 三页共用 */
    var favUris: Set<String> = emptySet()
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }

    fun beginSelection(first: Int = -1) {
        selecting = true
        picked.clear()
        if (first in photos.indices) {
            picked.add(first)
            // 长按圈上的这一张不算"起手就选中"：手指不抬接着拖，直接进入序列多选（加选），
            // 不能一上手就把刚圈的那张减掉。
            anchorIndex = first
            holdPickAnchor = first
            pickStartPicked = false
            pickSnapshot.clear()
            pickSnapshot.addAll(picked)
            pickSpan.clear()
            pickSpanNext.clear()
        } else {
            anchorIndex = -1
            holdPickAnchor = -1
            pickStartPicked = false
        }
        invalidate()
        onSelectionChanged?.invoke(picked.size)
    }

    fun endSelection() {
        if (!selecting && picked.isEmpty()) return
        selecting = false
        picked.clear()
        stopEdgeRunner()
        scrollPick = false
        holdPickAnchor = -1
        anchorIndex = -1
        pickSnapshot.clear()
        pickSpan.clear()
        pickSpanNext.clear()
        invalidate()
        onSelectionChanged?.invoke(0)
    }

    fun selectedIndices(): List<Int> = picked.sorted()

    fun selectionCount(): Int = picked.size

    /** 全选：一次把当前这一页的每一张都圈上 */
    fun selectAll() {
        if (photos.isEmpty()) return
        picked.clear()
        picked.addAll(photos.indices)
        invalidate()
        onSelectionChanged?.invoke(picked.size)
    }

    /** 取消全选：留在多选态，只是一个都不圈 */
    fun clearPicks() {
        if (picked.isEmpty()) return
        picked.clear()
        invalidate()
        onSelectionChanged?.invoke(0)
    }

    fun allSelected(): Boolean = photos.isNotEmpty() && picked.size == photos.size

    /** 选中项被外部删掉后，把越界的那几个剔掉 */
    fun pruneSelection() {
        if (picked.isEmpty()) return
        val keep = picked.filter { it in photos.indices }
        if (keep.size != picked.size) {
            picked.clear()
            picked.addAll(keep)
            onSelectionChanged?.invoke(picked.size)
        }
        invalidate()
    }

    private fun togglePick(i: Int) {
        if (!picked.remove(i)) picked.add(i)
        invalidate()
        onSelectionChanged?.invoke(picked.size)
    }
    /**
     * 静息状态下允许的最小 scrollY，恒为 0（第 0 行贴顶）。
     * 捏合期间为了把焦点照片钉在质心，内容会整体下移、scrollY 临时为负；
     * 手指一离开就必须收回到 [0, maxScroll]，不允许把顶部留白常驻下来。
     */
    private var restFloor = 0f
    /** 捏合期间推来的新列表先存着：手势还没收尾就换列表，会把重排和滚动位置一起打回标准布局 */
    private var pendingPhotos: List<Photo>? = null

    /**
     * 越界回弹用的弹簧。翻页/缩放那几处也是这一套（[Spring]），
     * 所以网格的"顶一下再弹回来"和查看器里是同一个手感，不会一软一硬。
     */
    private val bounce = Spring(omega = 20f, zeta = 0.78f, posEps = 0.6f, velEps = 24f)
    private var bouncing = false
    private var lastTickMs = 0L
    private val bounceTick = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val dt = if (lastTickMs == 0L) 16f else (now - lastTickMs).toFloat().coerceIn(1f, 40f)
            lastTickMs = now
            val alive = bounce.step(dt)
            scrollY = bounce.value
            invalidate()
            if (alive) {
                postOnAnimation(this)
            } else {
                scrollY = bounce.target
                bouncing = false
                lastTickMs = 0L
                invalidate()
            }
        }
    }

    private fun stopBounce() {
        if (!bouncing) return
        removeCallbacks(bounceTick)
        bouncing = false
        lastTickMs = 0L
    }

    /** 用弹簧把 scrollY 送到 [target]，带上手指/惯性留下的速度 */
    private fun springScrollTo(target: Float, velocity: Float = 0f, omega: Float = 20f) {
        scroller.forceFinished(true)
        bounce.omega = omega
        bounce.reset(scrollY, velocity, target)
        bouncing = true
        lastTickMs = 0L
        removeCallbacks(bounceTick)
        postOnAnimation(bounceTick)
    }

    private val gap = context.dp(2f).coerceAtLeast(1f)
    private val cellPaint = Paint().apply { color = Palette.CELL }
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pickPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 收藏角标：一颗纯几何的小心形（单位尺寸 1×0.92，画的时候按格子大小缩放） */
    private val favPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val heartUnit = Path().apply {
        moveTo(0.5f, 0.92f)
        cubicTo(0.12f, 0.66f, 0f, 0.47f, 0f, 0.31f)
        cubicTo(0f, 0.13f, 0.14f, 0f, 0.31f, 0f)
        cubicTo(0.41f, 0f, 0.47f, 0.06f, 0.5f, 0.13f)
        cubicTo(0.53f, 0.06f, 0.59f, 0f, 0.69f, 0f)
        cubicTo(0.86f, 0f, 1f, 0.13f, 1f, 0.31f)
        cubicTo(1f, 0.47f, 0.88f, 0.66f, 0.5f, 0.92f)
        close()
    }
    private val pressPaint = Paint().apply { color = Theme.palette.pressCell }
    /** 多选时压在已选照片上的那层暗纱：选中与否一眼能分开，不用去数那颗小勾 */
    private val veilPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 换档收尾时把"这一档没有格子"的位置按进度抹回页面底色，见 [drawBoard] */
    private val holePaint = Paint().apply { color = Palette.BG }
    /** 旧图自己退场时用的"同色底"（每次画前把颜色刷成当前格底），见 [drawContent] */
    private val fadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 原比例模式下照片的圆角路径（复用，避免每格每帧新建 Path） */
    private val cornerPath = Path()
    /** 配方本身的不透明度（约 5%/6%）。不能从 paint 回读：setAlpha 会改掉 paint 的颜色 alpha */
    private var pressBase = Color.alpha(Theme.palette.pressCell)

    // ---- 帧率自检（标题栏长按开关），只在排查刷新率时用，平时一行都不画 ----
    private var hudOn = false
    private var hudFrames = 0
    private var hudWindowAt = 0L
    private var hudText = ""
    private var hudRefresh = 0f
    private val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.dp(11f)
        typeface = android.graphics.Typeface.MONOSPACE
    }

    /**
     * 视频时长角标：右下角一行 0:35。
     *
     * 走 iOS 相册的做法 —— 不加胶囊底、不给整块蒙版，只让字带一层很淡的投影，
     * 压在亮画面上也读得清，又不把照片本身盖掉一块。
     */
    private val videoTimePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = context.dp(11.5f)
        typeface = android.graphics.Typeface.create(
            android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD
        )
        textAlign = Paint.Align.RIGHT
        setShadowLayer(context.dp(2.2f), 0f, context.dp(0.6f), 0x73000000)
    }

    /** 实况角标：很淡的黑色正圆衬底 + SF Symbols 官方 livephoto 图标，压在亮画面上也认得出 */
    private val livePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() }
    private val liveIconDrawable: android.graphics.drawable.Drawable? by lazy {
        context.getDrawable(com.heifviewer.R.drawable.ic_livephoto_light)?.mutate()
    }
    private val liveBg = RectF()

    /** 标题栏长按：角上显示"屏幕多少 Hz / 实际画了多少帧" */
    fun toggleFrameHud() {
        hudOn = !hudOn
        hudRefresh = runCatching {
            @Suppress("DEPRECATION")
            display?.refreshRate ?: 0f
        }.getOrDefault(0f)
        hudFrames = 0
        hudWindowAt = 0L
        hudText = ""
        invalidate()
    }

    private var photos: List<Photo> = emptyList()

    /**
     * 背后画面的"版本号"。顶栏毛玻璃靠它判断要不要重拍那一条带子 ——
     * 只认滚动位置的话，换文件夹、换缩略图排法、新缩略图解码出来这些都会漏掉。
     */
    private var behindVer = 0

    /**
     * 静止时的布局真源：整数 [cols] + 铺满格宽 [cell]。
     * 捏合与磁吸回弹中的连续格宽、连续列数由 [pinch] 提供，这里不再重复记账。
     */
    private var cols = 3
    private var cell = 0f
    private var scrollY = 0f
    private var savedCell = 0f

    /**
     * 位置钉在底端（默认：最新那一头）。
     *
     * 顺序是 iOS 那一套：最早的在左上、最新的在右下，所以"一进来该看什么"就是最底那一行。
     * 只要人还站在底部（或者刚换了文件夹/换了排序，压根没自己动过），就一帧一帧把
     * scrollY 钉在 maxScroll() 上 —— 排版晚到、刷新多出几张、新拍的照片从底部挤进来，
     * 都不会把人从"最新"那一头甩走。用户自己一上手（ACTION_DOWN）就交还给他。
     */
    private var stickBottom = true

    /**
     * 顺序方向：false = 默认的「下方最新」（最早在最上、最新在最底）；true = 「上方最新」。
     *
     * 打开「上方最新」后列表本身倒过来（最新在第 0 张），所以钉边也跟着换成顶端 [stickTop]：
     * 进相册、换排序、新照片从顶部挤进来，都停在最新那一头；底排也不再做"铺满"相位。
     */
    var newestAtTop = false
        private set
    private var stickTop = false

    fun setNewestAtTop(top: Boolean) {
        if (newestAtTop == top) return
        newestAtTop = top
        stickBottom = !top
        stickTop = top
        invalidate()
    }

    /**
     * 第 0 行第 0 列放第几张照片（相对偏移，只取 0 与负数）。
     *
     * 捏合时以"双指质心下的那张照片"为基准重排：那张照片永远落在质心所在的列，
     * 其余照片在它两侧按顺序排开 —— 同一张照片在换档前后列号不变，屏幕位置就不跳。
     * 代价是照片 0 不再落在左上角，第 0 行左边会空出 [-leadOff] 个格子。
     */
    private var leadOff = 0

    /** 照片 i 在当前行宽下的列（考虑重排偏移） */
    private fun colOf(i: Int, n: Int): Int {
        val r = i - leadOff
        return ((r % n) + n) % n
    }

    /** 照片 i 在当前行宽下的行（leadOff<=0 时不会小于 0） */
    private fun rowOf(i: Int, n: Int): Int {
        val r = i - leadOff
        return if (r >= 0) r / n else -((-r + n - 1) / n)
    }

    /**
     * 起手那一刻，双指所在**那一横排**的第一张照片的序号（整段手势 + 落定后都不变）。
     *
     * 钉的是"这一排这串照片"，不是某一帧的某一张：之后每一档都让**锁定组**
     * （[groupStart] 起 [groupSize] 张）落在算好的列位上（`leadOff = bandPad(n)`），
     * 于是这一组每一格都是同一张照片、连列序都不变 —— 换档时这组内容不重排、
     * 不换图、位置也不跳，只有上下那些排跟着新的列数重新折行（由溶解交代）。
     *
     * -1 表示还没锁定（没捏合过，或者列表/布局整个换过了）。
     */
    private var bandStart = -1

    /** 起手时双指质心落在屏宽哪一侧：0 贴左 / 0.5 居中 / 1 贴右（与网格三锚点同一套分界） */
    private var bandZone = 0.5f

    /** 起手那一档的列数（3/5/7/9）。组的大小按 `min(它, 当前列数)` 算，跨两档就跟着缩 */
    private var bandCols = 0

    /** 锁定组的大小：放大锁**下一档**列数、缩小锁**当前档**列数，即两档里小的那一个 */
    private fun groupSize(n: Int): Int = if (bandCols <= 0) 0 else min(bandCols, n)

    /**
     * 锁定组**在起手那一档里**从这一排第几张开始 —— 由双指落在左/中/右哪一侧决定。
     *
     * 这就是"哪几张照片要嵌在格子里跟着一起缩"：左侧取这一排最左那几张，右侧取最右那几张，
     * 中间取最中间那几张（偶数差半格不会出现：档位全是奇数，`bandCols` 和 `n` 都是奇数）。
     */
    private fun groupOffOld(g: Int): Int = when {
        bandZone <= 0f -> 0
        bandZone >= 1f -> bandCols - g
        else -> (bandCols - g) / 2
    }

    /** 锁定组在**当前这一档**里放到第几列：贴左 0、贴右 n-g、居中两边均分 */
    private fun groupOffNow(n: Int, g: Int): Int = when {
        bandZone <= 0f -> 0
        bandZone >= 1f -> n - g
        else -> (n - g) / 2
    }

    /**
     * 锁定组的第一张照片序号（全局顺序里的绝对下标，整段手势不变）。
     *
     * 贴在相册末尾起手时组会伸到列表外，这里夹一下，保证这一组至少都在列表里
     * （代价是末尾那一组相位会差一两格，只在最后一张上捏合才碰得到）。
     */
    private fun groupStart(n: Int): Int {
        if (bandStart < 0) return -1
        val g = groupSize(n)
        return (bandStart + groupOffOld(g)).coerceIn(0, max(0, photos.size - g))
    }

    /**
     * 双指那一横排（锁定组）现在落在第几行。
     *
     * 纵向唯一的参照：换档会让同一组照片的行号变（一行几格变了），每帧都按它把这一组
     * 钉回起手的屏幕高度，手指底下那几张照片才不会飞走。
     */
    private fun bandRowOf(rows: Int): Int {
        if (rows <= 0 || bandStart < 0) return 0
        return rowOf(groupStart(rows), rows)
    }

    /**
     * 让锁定组正好落在 [groupOffNow] 那一列上的相位（第 0 行左边空 [-leadOff] 格）。
     *
     * 取负数一侧（0 ~ -(n-1)），照片 0 仍然在第 0 行，最上面那一行左边留几格空；
     * 不用正数一侧是为了不在换档时额外挪一整行（正数会让第 0 行右边空、第 0 行不满）。
     *
     * 这一档的格线（`originX`）和内容相位是解耦的：格线由网格层的三锚点给出，
     * 相位只决定"哪张照片进哪格"。
     */
    private fun bandPad(n: Int): Int {
        if (n <= 1 || bandStart < 0) return 0
        val g = groupSize(n)
        val gs = groupStart(n)
        // 这一排第 0 列是哪张照片：组的第一张往左退 off 格
        val rowAnchor = gs - groupOffNow(n, g)
        return -((n - (rowAnchor % n + n) % n) % n)
    }

    /**
     * 起手时反查手指落在内容里的那一排，记下这一排的第一张序号和双指落在哪一侧。
     *
     * `cy` 是扣掉 paddingTop 的内容坐标，加上此刻的 `scrollY` 才是内容里的位置。
     * [bandZone] 直接取 `pinch.anchorFrac`，保证"锁组"和"网格锚点"用的是同一条分界线。
     */
    private fun lockBand(cy: Float, n: Int) {
        if (photos.isEmpty() || n <= 0) { bandStart = -1; bandCols = 0; clearHold(); return }
        val step = cellFor(n) + gap
        if (step <= 0f) { bandStart = -1; bandCols = 0; clearHold(); return }
        val row = floor((cy + scrollY) / step).toInt().coerceIn(0, rowCount(n) - 1)
        bandCols = n
        bandZone = pinch.anchorFrac
        bandStart = (leadOff + row * n).coerceIn(0, photos.size - 1)
        // 锁定这一档的相位等于原来那个（bandStart 本来就开一行），所以起手不会跳一下
        leadOff = bandPad(n)
        // 整段手势内容就按这一盘画（起手这一档的列数/相位/组所在那一行）：
        // 手势里只缩格子、不换图，换图要等布局定下来那一刻（见 drawHold / drawFade）
        holdCols = n
        holdLead = leadOff
        holdRow0 = rowOf(bandStart, n)
        fadeToCols = 0
        fadeFromCols = 0
        fadeAt = 0L
    }

    /** 整盘按 [n] 列重排后，一行放 [n] 个格子时一共有几行（含第 0 行左边那几个空格） */
    private fun rowCount(n: Int): Int = ((photos.size - leadOff + n - 1) / n).coerceAtLeast(1)

    /**
     * 让**最底那一行铺满**要往右挪几格。
     *
     * 照片数不是列数的整数倍时，多出来的空格不能落在右下角：一进来第一眼就是底部，
     * 最新那一头缺一格太显眼（也正好是 iOS 相册不吃的那口）。把整盘往右挪 pad 格 ——
     * 照片 0（最早那张）从第 0 行第 pad 列开始，空格全部退到**最上面一行**的左边，
     * 底部从左边线到右边线一整排都是照片。
     */
    private fun restPad(n: Int): Int =
        if (newestAtTop || !flushBottomRow || photos.isEmpty() || n <= 1) 0
        else (n - photos.size % n) % n

    /**
     * 底排要不要"铺满"。
     *
     * 图库要：照片从底排左线一直排到右线，空格全退到最上面一行左边（用户的 240 口径）。
     * 精选集不要：那里只有几张，照"铺满"摆会让唯一的一张贴到最右边 —— iOS 的精选集
     * 是从左上角开始排的。切换 tab 时由相册页改这一位。
     */
    var flushBottomRow = true

    /** 缩略图：正方形填充 / 原比例完整。0 = FILL，1 = FIT，中间值是切换动画 */
    private var thumbMode = ThumbMode.FILL
    private var modeMix = 0f
    private var modeAnim: android.animation.ValueAnimator? = null
    /**
     * 格子底色。原比例模式下没被照片占满的那一圈，就是这张画布的留白，
     * 所以它跟着 modeMix 从"占位灰"过渡到"纯黑/纯白"（与页面底色同一个值）。
     */
    private var cellFill = Palette.CELL

    private val scroller = OverScroller(context)
    private val tracker = VelocityTracker.obtain()

    // ---------------------------------------------------- 帧率：只有画面在动才要高刷

    private var hiRate = false

    /** 画面是不是真的在动：手势、回弹、越界弹簧、刷新转圈、惯性滑行、溶解过渡 */
    private fun movingNow(): Boolean {
        if (pinch.busy || bouncing) return true
        if (!scroller.isFinished) return true
        if (fadeAt > 0L && SystemClock.uptimeMillis() - fadeAt < fadeDurMs + 32f) return true
        return false
    }

    /**
     * 动起来才向系统要 120Hz，停了就把票收回去。
     *
     * `setRequestedFrameRate(0)` / `preferredRefreshRate = 0` 都表示"不投票"，
     * 由平台按安卓的默认策略（静止画面降到常规帧率、省电）自行决定，
     * 所以我们不写死低帧率，只在高刷和"不管"之间切。
     *
     * 只在"动/静"翻转的那一帧真正落一次，不每帧改窗口属性。
     */
    private fun syncFrameRate() {
        val want = movingNow()
        if (want == hiRate) return
        hiRate = want
        if (Build.VERSION.SDK_INT >= 35) runCatching { setRequestedFrameRate(if (want) 120f else 0f) }
        val win = (context as? android.app.Activity)?.window ?: return
        runCatching {
            val lp = win.attributes
            lp.preferredRefreshRate = if (want) 120f else 0f
            win.attributes = lp
        }
    }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var downScroll = 0f
    private var pressedIndex = -1
    /** 捏合结束后残留的 UP 不能再当成单击打开 */
    private var suppressTap = false
    /**
     * 多选态：本轮手指是否已锁定为"扫选"。
     * 锁定条件跟 iOS 相册一样，只看**起手那一下的方向**：横向位移过 slop 且压过竖向才起扫。
     * 起手是竖的，这一下就是滚网格，中途拐横向也不再改判，必须抬手重来。
     */
    private var scrollPick = false
    /** 长按刚落下的那一下：手指没抬之前接着拖，直接进入序列多选（加选模式） */
    private var holdPickAnchor = -1
    /** 扫选方向：true=加选，false=减选；起手落在已选格上即本轮减选（减选时不顺手加选） */
    private var scrollPickAdd = true
    /** DOWN 起手那一刻，落点格是否本来就已选中 */
    private var pickStartPicked = false
    /** 扫选锚点格（DOWN 命中） */
    private var anchorIndex = -1
    /** DOWN 那一刻的选中快照：每帧用"快照 ± 矩形"重算，往回拖才会把多扫的原样退掉 */
    private val pickSnapshot = HashSet<Int>()
    /** 上一帧矩形盖到的格子 / 本帧要算的格子：只对进出矩形的那几格动手 */
    private val pickSpan = HashSet<Int>()
    private val pickSpanNext = HashSet<Int>()
    /** 边缘自动滚动：方向 -1 上 / +1 下 / 0 关，手指最后一帧坐标 */
    private var edgeDir = 0
    private var edgeRunning = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    /** 边缘滚动上一帧时间戳（ms），用于按帧间隔折算位移，避免高刷/低刷速度不一致 */
    private var lastFrameMs = 0L
    private val edgeChoreographer = Choreographer.getInstance()
    private val edgeFrame = Choreographer.FrameCallback { onEdgeFrame() }

    private val pending = HashSet<String>()
    private val pendingPrio = HashMap<String, Int>()
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val tmpRect = RectF()

    private var focusX = 0f
    private var focusY = 0f

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (dragging || suppressTap || pinch.active) return false
            val i = indexAt(e.x, e.y)
            if (i >= 0) {
                pressedIndex = -1
                if (selecting) togglePick(i) else onOpen?.invoke(i)
                invalidate()
            }
            return i >= 0
        }

        override fun onLongPress(e: MotionEvent) {
            if (dragging || pinch.active || selecting) return
            val i = indexAt(e.x, e.y)
            if (i < 0) return
            pressedIndex = -1
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongPress?.invoke(i)
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean = false
    })

    init {
        isClickable = true
    }

    // onSizeChanged 之后 width 才有值，applyColumns 要在那时候再跑一次

    // ------------------------------------------------------------------ 对外

    /**
     * 顶栏毛玻璃用：背后画面的指纹。有变化才重拍，静止时一次都不拍。
     *
     * 拼三样东西：版本号（换列表/换布局/缩略图解码）、滚动位置、缩放与排法过渡值。
     */
    /** 顶栏高度变了（状态栏显隐、刘海高度）：重新夹一下滚动位置再用新边距画 */
    fun onInsetChanged() {
        scrollY = scrollY.coerceIn(0f, maxScroll())
        invalidate()
    }

    /**
     * 顶栏玻璃不会自己变脏，得跟着网格一起重画。
     * 这里重写三个 `invalidate` 入口：网格所有重绘路径（滚动、惯性、捏合、缩略图到货）
     * 都从这儿走，逐处加回调是漏一个就"玻璃停在上一帧"。
     */
    var onRedrawNeeded: (() -> Unit)? = null

    override fun invalidate() {
        onRedrawNeeded?.invoke()
        super.invalidate()
    }

    override fun invalidate(dirty: android.graphics.Rect) {
        onRedrawNeeded?.invoke()
        super.invalidate(dirty)
    }

    fun behindSignature(): Long {
        // 捏合期间格宽由 [pinch] 连续驱动，[cell] 还停在起手档：
        // 不把连续格宽算进来，顶栏玻璃会在整段捏合里纹丝不动（照片已经缩了，玻璃还是旧的）
        val w = if (pinch.busy && pinch.cellW > 0f) pinch.cellW else cell
        val s = scrollY * 512f + modeMix * 977f + w * 131f
        return behindVer.toLong() * 1_000_000_007L + s.toLong()
    }

    fun setPhotos(list: List<Photo>, keepScroll: Boolean = false) {
        // 捏合/回弹进行中：列表先挂起。此时换列表会 leadOff 归零、scrollY 归位，
        // 用户看到的就是"缩放过程中文件夹自己刷新了一轮、照片全跳了"。
        if (pinch.active || pinch.busy || pinch.settling) {
            pendingPhotos = list
            return
        }
        // keepScroll 是"像素位置不动"：删掉一张后剩下的图各自上移一格，但用户眼前那一行不变
        val keep = if (keepScroll) scrollY else 0f
        // 换列表之前先问一句"人还站在最新那一头吗"：刷新往最新那头塞了新照片，
        // 站在那一头的人得跟着一起走，不然刚拍的那张就在屏幕外看不见；站在中间的人一格都不许动。
        val atTop = scrollY <= 2f
        val atBottom = scrollY >= maxScroll() - 2f
        photos = list
        stickBottom = !newestAtTop && (!keepScroll || atBottom)
        stickTop = newestAtTop && (!keepScroll || atTop)
        // 列表换了（刷新/换排序/换文件夹）：重排偏移作废，回到标准布局 ——
        // 默认方向让最底那一排铺满（空格退到最上面一行左边）；「上方最新」从左上角起排；
        // 捏合时锁住的那一排（bandStart）也随之作废，下次上手重新锁。
        bandStart = -1
        bandCols = 0
        leadOff = -restPad(cols)
        clearHold()
        if (picked.isNotEmpty()) {
            picked.clear()
            onSelectionChanged?.invoke(0)
        }
        restOx = 0f
        restFloor = 0f
        behindVer++
        pressedIndex = -1
        // 刷新 / 换排序 / 静默重扫都只换列表，不动布局：列数和格子宽度原样留着，
        // 由 onSizeChanged 负责"屏幕尺寸真的变了"那种情况。这里要是每次都重算一遍
        // 列数，用户捏出来的 2 列会在刷新那一刻被打回默认。
        // 唯一例外：还一次都没排过版（cell 没算出来），那就补一次。
        if (width > 0 && cell <= 0f) applyColumns(preferredColumns(), keepScroll = false)
        // 换列表只换内容，位置尽量按像素留住（keepScroll）；但绝不把顶部留白常驻下来
        scrollY = keep.coerceIn(0f, maxScroll())
        // 站在钉边那一头的人：新列表进来就地落到新的最新那张，不做任何滚动动画
        if (stickBottom) scrollY = maxScroll()
        if (stickTop) scrollY = 0f
        invalidate()
    }

    fun itemCount(): Int = photos.size

    /**
     * 当前位置（内容像素）。
     *
     * 只给"两个 tab 各自记住自己滚到哪"用：切走之前存一份，切回来按像素放回原处。
     * 按像素而不是按"第几张"是有意的 —— 列数不变时像素就是最准的坐标。
     */
    fun scrollTop(): Float = scrollY

    /** 放回某个像素位置；找不到对应内容时会被钳到 [0, maxScroll] */
    fun restoreScrollTop(y: Float) {
        stickBottom = false
        stickTop = false
        scrollY = y.coerceIn(0f, maxScroll())
        invalidate()
    }

    /**
     * 切缩略图模式。不是"换一套布局重画"：每个格子里那张图的绘制矩形会从
     * 满格裁切连续插值到内切，200ms 收尾，中途每一帧都能看出它在变形。
     */
    fun setThumbMode(mode: ThumbMode, animate: Boolean = true) {
        if (mode == thumbMode) return
        thumbMode = mode
        val target = if (mode == ThumbMode.FILL) 0f else 1f
        modeAnim?.cancel()
        if (!animate || width == 0) {
            modeMix = target
            invalidate()
            return
        }
        val from = modeMix
        val anim = android.animation.ValueAnimator.ofFloat(from, target)
        anim.duration = 260
        anim.interpolator = Curves.Decel
        anim.addUpdateListener {
            modeMix = it.animatedValue as Float
            invalidate()
        }
        anim.start()
        modeAnim = anim
    }

    fun currentThumbMode(): ThumbMode = thumbMode

    /**
     * 主题就地切换：刷新初始化时缓存的画笔颜色。
     * 滚动位置、弹簧 / 捏合 / 淡化等动画状态全部保留，这里只换色并重绘。
     */
    fun refreshTheme() {
        val p = Theme.palette
        cellPaint.color = p.cell
        // 补洞用的底色是构造时抓下来的：换肤不清它，浅色模式滚到底会把"相册末尾"的格子
        // 用旧主题的深色补出来，看起来就是网格闪一下黑
        holePaint.color = p.bg
        pressPaint.color = p.pressCell
        pressBase = Color.alpha(p.pressCell)
        invalidate()
    }

    fun restoreCellWidth(px: Float) {
        savedCell = px
        if (width > 0) applyColumns(preferredColumns(keepSaved = true), keepScroll = false)
    }

    fun currentCellWidth(): Float = cell

    /** 第 i 张照片本体在窗口里的矩形；拿不到返回 null */
    /**
     * 屏幕绝对坐标。必须用 getLocationOnScreen 而不是 getLocationInWindow：
     * 相册页和查看器是两个 Activity 窗口，查看器是全屏 edge-to-edge、相册不是，
     * 两者的"窗口原点"差一个状态栏高度，混用会让退场动画整体上移一条状态栏。
     */
    fun rectOnScreen(i: Int): FloatArray? {
        if (width <= 0 || i !in photos.indices) return null
        val r = rectOf(i) ?: return null
        val c = cropOf(i)
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        return floatArrayOf(
            loc[0] + r.left, loc[1] + r.top, r.width(), r.height(), c[0], c[1]
        )
    }

    /**
     * 退出查看器时用：把这一张滚进可视区（瞬间到位，此刻被转场盖着），
     * 再把滚完之后的位置交出去。
     */
    fun anchorRectOnScreen(i: Int): FloatArray? {
        if (width <= 0 || i !in photos.indices) return null
        ensureVisible(i)
        return rectOnScreen(i)
    }

    fun rectsOnScreen(): FloatArray {
        val out = FloatArray(photos.size * 6)
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        for (i in photos.indices) {
            val r = rectOf(i) ?: continue
            val c = cropOf(i)
            out[i * 6] = loc[0] + r.left
            out[i * 6 + 1] = loc[1] + r.top
            out[i * 6 + 2] = r.width()
            out[i * 6 + 3] = r.height()
            out[i * 6 + 4] = c[0]
            out[i * 6 + 5] = c[1]
        }
        return out
    }

    /**
     * 这张在格子里"看得见整图的多少"（cx, cy ∈ (0, 1]），与 [drawCell] 的 src 裁切同源：
     * 正方形填充取位图中间的方形，原比例模式整图都在。
     *
     * 转场要复现网格那一帧，就必须知道这个比例——否则会把整张图压进方形格子，
     * 进入/退出的首末帧和网格里的画面完全不是一回事（就是"衔接不上"）。
     */
    private fun cropOf(i: Int): FloatArray {
        val a = photos[i].aspect.coerceIn(0.05f, 20f)
        val fillX = if (a >= 1f) 1f / a else 1f
        val fillY = if (a >= 1f) 1f else a
        val m = modeMix
        return floatArrayOf(lerp(fillX, 1f, m), lerp(fillY, 1f, m))
    }

    // ------------------------------------------------------------------ 布局与绘制

    private val viewportH: Float
        get() = (height - paddingTop - paddingBottom).toFloat().coerceAtLeast(1f)

    /**
     * 逐格裁剪的**下边界**：整屏高度，不是"底栏上面那条线"。
     *
     * 底栏是一条悬在照片上的毛玻璃胶囊，照片本来就该从它底下滚过去（iOS 原样）。
     * 以前这里给的是 `paddingTop + viewportH`（= 底栏上沿），底栏那一条里的照片
     * 一滚进这块就被判定"屏外"直接不画 —— 观感就是滚到一半那一排照片突然消失。
     * paddingBottom 只用来保证滚到底时最后一行能完整露出来，不参与裁剪。
     */
    private val vpBottom: Float
        get() = height.toFloat()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0) return
        // 冷启动第一次排版也要认 savedCell：用户上次捏到 5 列，再进来还得是 5 列。
        // （savedCell 为 0 时 preferredColumns 自己会退回默认 3 列，不会误继承）
        applyColumns(
            preferredColumns(keepSaved = oldw > 0 || savedCell > 0f),
            keepScroll = oldw > 0 && oldh > 0
        )
    }

    private fun cellFor(c: Float): Float =
        if (c <= 0f) 0f else (width - paddingLeft - paddingRight - gap * (c - 1)) / c

    private fun cellFor(c: Int): Float = cellFor(c.toFloat())

    private fun contentHeight(): Float {
        if (photos.isEmpty() || cell <= 0f) return 0f
        val rows = rowCount(cols)
        return rows * cell + (rows - 1) * gap
    }

    /**
     * 原比例档里，最后一行照片底下那半截"上下的空白"。
     *
     * 原比例（FIT）把整张图装进正方形格子里，横图就上下各空出一截。空格本身没问题，
     * 但滚到底时它是**跟在最后一行照片下面**的：留白 + 半格空白 ≈ 一条 30dp 的白带，
     * 就是"到底栏之间空了一大块"的来处。所以这里把这一截也算进可滚动范围 ——
     * 多滚这么多，照片底边就正好压在留白线上（离底栏只剩呼吸）。
     * 取最后一行里**最小**的那一截：竖图本来就贴满格子，再多滚它就会被底栏压住。
     */
    private fun tailFitOverlap(): Float {
        if (photos.isEmpty() || cell <= 0f || modeMix <= 0f) return 0f
        val n = cols.coerceAtLeast(1)
        val first = ((photos.size - 1) / n) * n
        var pad = Float.MAX_VALUE
        for (i in first until photos.size) {
            val a = photos[i].aspect.coerceIn(0.05f, 20f)
            val drawn = if (a >= 1f) cell / a else cell
            val half = (cell - drawn) * 0.5f
            if (half < pad) pad = half
        }
        return if (pad == Float.MAX_VALUE || pad <= 0f) 0f else pad * modeMix
    }

    private fun maxScroll(): Float = max(0f, contentHeight() + tailFitOverlap() - viewportH)

    /** 过渡期按当前格宽和一行格数算内容高度：捏合时滚动上限只增不减，靠它放宽夹取范围 */
    /**
     * 捏合中允许内容整体下移、顶部留空的上限。
     *
     * 顶部留白是"以双指那一横排为缩放中心"的必要代价（缩放中心要兑现，上方内容就会往下退），
     * 但**不能留出大片空白**——留到 0.9 格时屏幕顶上会出现一条近一行的黑带，
     * 看着就是照片墙破了个洞。收到 0.35 格：够让缩放中心兑现，又不成片。
     * 松手由弹簧收回贴顶。
     */
    private fun topSlack(w: Float): Float = (w + gap) * 0.35f

    private fun maxScrollFor(rows: Int, w: Float): Float {
        if (photos.isEmpty() || rows <= 0 || w <= 0f) return 0f
        val r = rowCount(rows)
        return max(0f, r * w + (r - 1) * gap - viewportH)
    }

    /**
     * [keepSaved] = true 时按记下的格宽还原当前档（屏幕旋转、Activity 重建回来用），
     * 否则一律回到默认档（3 列）——冷启动不继承上次捏到的档位。
     */
    private fun preferredColumns(keepSaved: Boolean = false): Int {
        if (width <= 0) return cols
        val unit = if (keepSaved && savedCell > 0f) savedCell else width / defaultColumns().toFloat()
        return snapCols((width / unit).roundToInt())
    }

    /**
     * 冷启动的默认档位：固定 3 列（所有机型一致），不再按屏幕短边分档。
     * 必须落在 3 / 5 / 7 / 9 上，否则会停在一个"手势到不了的档"。
     */
    private fun defaultColumns(): Int = MIN_COLS

    private fun applyColumns(n: Int, keepScroll: Boolean) {
        val oldCell = cell
        val oldH = contentHeight()
        val ratio = if (oldH > 0f) scrollY / oldH else 0f
        cols = snapCols(n)
        // 换档后重新算"铺满底"的相位：列数一变，多出来的那几格也跟着变；
        // 换档（设置里改布局、旋转）也是"重新开始"，捏合锁住的那一排作废
        bandStart = -1
        bandCols = 0
        leadOff = -restPad(cols)
        clearHold()
        behindVer++
        lastDrawnRows = cols
        settleTargetY = 0f
        restOx = 0f
        cell = if (width > 0) cellFor(cols) else 0f
        scrollY = if (keepScroll && oldH > 0f) {
            (ratio * contentHeight()).coerceIn(0f, maxScroll())
        } else {
            scrollY.coerceIn(0f, maxScroll())
        }
        if (oldCell != cell) notifyColumns()
        // 记下"当前格子有多宽"：只由捏合和屏幕尺寸写的那一份 savedCell 不够用 ——
        // 下拉刷新时 setPhotos 会再算一次 preferredColumns()，它读的就是这里，
        // 不写回的话每次都退回默认列数（用户捏到 2 列，刷新一下变回 4 列）
        if (cell > 0f) savedCell = cell
        // 第一次排版才拿到格宽：这时候 maxScroll() 才有意义，落到钉边那一头就是落对了
        if (stickBottom) scrollY = maxScroll()
        if (stickTop) scrollY = 0f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (photos.isEmpty() || cell <= 0f) {
            drawHud(canvas)
            syncFrameRate()
            return
        }
        drawScene(canvas)
        drawHud(canvas)
        syncFrameRate()
    }

    /**
     * 帧率自检。不进 [drawScene]，所以不会被拍进淡化快照。
     * 每 500ms 结算一次：这段时间里 onDraw 被调了几次，就是真实绘制帧率。
     */
    private fun drawHud(c: Canvas) {
        if (!hudOn) return
        val now = SystemClock.uptimeMillis()
        if (hudWindowAt == 0L) hudWindowAt = now
        hudFrames++
        val span = now - hudWindowAt
        if (span >= 500) {
            val fps = hudFrames * 1000f / span
            hudText = "屏幕 " + hudRefresh.roundToInt() + "Hz · 绘制 " + fps.roundToInt() + "fps"
            hudFrames = 0
            hudWindowAt = now
        }
        if (hudText.isEmpty()) return
        hudPaint.color = if (Theme.isDark) 0xFF6CFF8A.toInt() else 0xFF0A7A34.toInt()
        hudPaint.alpha = 220
        c.drawText(hudText, context.dp(10f), height - context.dp(10f), hudPaint)
    }

    /**
     * 一帧画面。单层实心棋盘：捏合/回弹期间格宽连续跟手，锚点钉在冻结原点；
     * 不叠第二层、不做交叉淡化，进出格直接实心落位。
     */
    private fun drawScene(c: Canvas) {
        // 捏合/拖拽/回弹进行中：屏外缩略图任务暂缓，线程让给当前可见格
        HeifLoader.thumbBusy = pinch.busy || dragging || bouncing
        com.heifviewer.ui.viewer.VideoThumbs.busy = HeifLoader.thumbBusy
        drawGrid(c, 255)
    }

    /** 可视内容宽（左右 padding 扣除后） */
    private val contentW: Float
        get() = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)

    // ------------------------------------------------ 棋盘模型

    /**
     * 一帧的棋盘。
     *
     * 照片不是"排成几列的列表"，而是嵌在一块无限大的棋盘里：从棋盘 (0,0) 起一格一张、
     * 按索引顺序填，屏幕只是这块棋盘上截出来的一扇窗口。捏合缩的是棋盘本身——格宽连续变、
     * 整块棋盘平移，照片跟着自己那格走；换档只是"一行能放几格变了"，照片换了格子。
     *
     * [leadOff] 是照片 0 相对棋盘第 0 列的偏移（≤0）：为了让质心那张照片正好落在质心列，
     * 第 0 行左边会空出几格——那几格棋盘上没有照片，画底色。
     */
    private class Board(
        var cols: Int, var cellW: Float, var step: Float,
        var ox: Float, var oy: Float, var leadOff: Int,
        /** 这一帧要画的列号范围：锚点把盘面推到屏幕外时，两侧要多画几列才盖得住 */
        var colFrom: Int = 0, var colTo: Int = cols - 1
    ) {
        /** 照片 i 在第几列；落在第 0 行左侧的空格区（i < leadOff）返回 -1 */
        fun colOf(i: Int): Int { val r = i - leadOff; return if (r >= 0) r % cols else -1 }
        fun rowOf(i: Int): Int { val r = i - leadOff; return if (r >= 0) r / cols else -1 }
        fun left(col: Int): Float = ox + col * step
        fun top(row: Int): Float = oy + row * step
    }

    /**
     * 这一帧的棋盘：几列、连续格宽、当前横向偏移；纵向由 [scrollY] 给出。
     *
     * 列号范围按"屏幕被盖满"反推：锚点（贴右 / 居中）会把盘面往左推出屏幕，
     * 左边那几列也要画出来，否则边缘会露一条底色。越界的格号由
     * `leadOff + row×cols + col` 自然折到上一行/下一行去，只有最顶/最底那一角会空 ——
     * 就是用户说的"左上角、右下角留空不用管"。
     */
    /**
     * 复用的棋盘对象：每帧只画这一盘，不需要每帧 new 一个（几何值在 [boardOf] 里原地更新）。
     * 只在绘制路径同步使用，不跨帧持有。
     */
    private val frameBoard = Board(0, 0f, 0f, 0f, 0f, 0, 0, 0)

    private fun boardOf(cols: Int, w: Float, ox: Float, sy: Float = scrollY): Board {
        val step = w + gap
        val wall = cols * w + (cols - 1) * gap
        val extraL = if (ox < 0f) ceil(-ox / step).toInt() else 0
        // 撞到 9 档继续往里捏时盘面会窄出来一段：那一圈就是空的（用户口径），不补画格子
        val extraR = if (ox + wall < contentW && cols < MAX_COLS) ceil((contentW - ox - wall) / step).toInt() else 0
        return frameBoard.apply {
            this.cols = cols; this.cellW = w; this.step = step
            this.ox = ox; this.oy = -sy; this.leadOff = this@GalleryGridView.leadOff
            this.colFrom = -extraL; this.colTo = cols - 1 + extraR
        }
    }

    // ------------------------------------------------ 布局落点

    /** 松手后的纵向落点（顶部整排空回弹 / 底部越界纠正），落定时认成静息下界 */
    private var settleTargetY = 0f

    /** 上一帧真正画出去的列数：换相位/底排铺满的判定以它为准 */
    private var lastDrawnRows = 0

    /**
     * 当前绘制列数：**连续列数**。
     *
     * 格宽跟手连续变，一行能放几格由它反推（`columns()` 向上取整），所以捏合过程中
     * 会实实在在地经过 4 / 6 / 8 列 —— 不再是"3 列一直缩到 7 列的格宽再一下跳过去"。
     * 3 / 5 / 7 / 9 只是**松手落定的档位**，不是画出来的唯一布局。
     *
     * 这是"换档不生硬"的关键：跳档那一下发生在新旧两档都刚好铺满屏宽的时刻，
     * 旧档不会只剩 3/7 屏宽、右边露出一大片白底。
     */
    private fun drawRows(): Int {
        if (!pinch.busy || pinch.cellW <= 0f) {
            liveTier = 0
            return cols
        }
        // 手势期和回弹期都按"格宽到没到档"定档。
        // 以前回弹期直接跳 `targetCols`：松手那一刻档位就变了，盘面宽度跟着突变，
        // 整面墙会横着滑一大段（用户："缩放后网格不要自动平移"）。
        // 改成跟手势一样，等格宽真的走到"新档刚好铺满"那一帧才换 —— 那一帧 ox=0，
        // 换档前后屏幕上看到的是同一片格线，位置不跳；换完继续只有缩放，没有平移。
        return tierForCellW(pinch.cellW).also { liveTier = it }
    }

    /** 这一帧整面墙用几列（只可能在 3 / 5 / 7 / 9 里，捏合中的当前档） */
    private var liveTier = 0

    /**
     * 捏合这一帧的列数，同时把"底排铺满"的相位对齐（-restPad，最多 1~2 格）。
     *
     * 相位必须在**算滚动位置之前**就位：纵向是按"锚点照片在第几行"反算的，
     * leadOff 差一格，算出来的行就可能差一行 —— 那一行就是松手前后的一次纵向抖动。
     */
    private fun layoutRows(): Int {
        val n = drawRows()
        // 相位：只要有锁定组，一律按它算（手势里、回弹里、落定之后都一样）；
        // 锁在落定后**故意不撤**：撤了就要把整盘相位挪回"底排铺满"，那一挪就是
        // 用户说的"缩放完照片又乱跑"。只有换列表 / 改布局（setPhotos / applyColumns）才作废。
        if (bandStart >= 0) leadOff = bandPad(n)
        else if (n != lastDrawnRows) leadOff = -restPad(n)
        return n
    }

    /**
     * 整面墙这一帧用几列。列数只在 3/5/7/9 里挑，换档时刻由**方向**决定：
     *
     * - 放大（格宽在长）：先不换，整面墙按旧档撑大、两边伸出屏幕外，照片一张张被推出去；
     *   撑到"这一档正好铺满屏宽"那一刻才换档 —— 换档那一帧整面墙刚好对得上，不会露白。
     * - 缩小（格宽在缩）：一缩就放开，立刻换到更多张一行的档位，让屏外那几张提前排好，
     *   跟着手指滑进来（格宽还在连续缩，所以两边永远盖得住屏幕）。
     *
     * 于是"屏幕里看到 4 列 / 6 列"只是墙被撑开时的过路尺寸，不是一次重排，
     * 照片顺序仍是旧档的序列，也不需要为它做任何淡化。
     */
    private fun tierForCellW(cw: Float): Int {
        var t = snapCols(if (liveTier > 0) liveTier else cols).coerceIn(MIN_COLS, MAX_COLS)
        // 放大方向（列数变少）要真的"撑到新档铺满再多 8px"才换，防门限附近抖动；
        // 8px 是绝对值、不按比例——按比例算时最少那一档的门限会超出格宽上限，永远进不去。
        while (t > MIN_COLS) {
            val up = t - 2
            // 撑到"新档正好铺满屏宽"就换（+2px 只防浮点抖动）。以前留 8px，
            // 而格宽上界只比标准宽多 4%，等于要手指数再多撑一截才进得去——用户反馈"到不了 3 列"。
            if (cw >= cellFor(up) - 0.5f) t = up else break
        }
        while (t < MAX_COLS) {
            // 缩小方向不留迟滞：格宽一缩到"这一档刚好铺满"就换档，否则这一档的盘面
            // 会比屏宽窄出一条，屏边露底色。回弹的防护交给放大方向那条迟滞带。
            if (cw <= cellFor(t) - 0.5f) t += 2 else break
        }
        return t
    }

    /**
     * 画出去的行宽：**只在 3/5/7/9 这四档里跳**，绝不出现 4/6/8。
     *
     * 格宽捏合期是连续值，格子缩到"n 格比屏还窄"时整排就盖不满屏宽，
     * 于是往**下一档奇数**跳（3→5→7→9），多出来的那一截被屏幕右边裁掉 ——
     * 看着就是墙伸出画面、边缘有半格，而不是屏幕边上露一条底色。
     * 以前是逐列补（3→4→5→6→7），捏合中会真的停在 4/6/8 列上，用户明确要只有 3/5/7/9。
     * 顺带好处：换档次数少了（3→7 只换两次而不是四次），错位也少两次。
     */
    private fun fillCols(n: Int, w: Float): Int {
        if (w <= 0f) return n
        val step = w + gap
        var k = n.coerceIn(MIN_COLS, MAX_COLS)
        // 容差 0.1 格：格子宽在档位边界上抖动（松手前 cellW 比落定格宽差几 px）时，
        // 3 列只差十几 px 就会被判成"没盖满"而跳档，落定那一刻再跳回来，
        // 看着就是松手时整面墙重排。差十几 px 留着，肉眼看不见；真差半格以上才跳档。
        val tol = step * 0.1f
        while (k < MAX_COLS && k * step < contentW - tol) k += 2
        return min(k, MAX_COLS)
    }

    /**
     * 当前绘制格宽：**本档的标准宽**，不跟手指连续变。
     *
     * 3 列就是 `(屏宽 − 2×缝) / 3 = 556`，5 列就是 332，7 列 236，9 列 172。
     * 以前这里返回手指驱动的连续值，于是 5 列那一段里格宽从 537 一路缩到 324，
     * 屏幕上第 4 列会一点点从右边缘挤进来、中间有几帧正好是"整整齐齐 4 列铺满屏"
     * —— 用户要的是 4/6/8 **连布局都不出现**，所以格宽必须钉死在档位上：
     * n 个格子 + n−1 个缝永远正好等于屏宽，屏内永远是 n 列，不多也不少。
     * 换来的是"捏合按档跳"：档内画面不动，跨档那一下由 280ms 溶解盖住
     * （旧盘按它自己的格宽停在原位淡出，新盘按新格宽淡入，视觉上是一次缩放溶解）。
     */
    private fun drawCellW(): Float {
        if (!pinch.busy || pinch.cellW <= 0f) return cellFor(cols)
        // 整面墙一起跟手：格宽就是手指这一帧的连续格宽，不是档位标准宽。
        // （0.14 试过"档内钉在 fit 上"换取零横移，代价是档内网格不再跟手，用户否决：
        //   网格层要保住这一版的行、连续缩放的手感，缩放期的稳定交给内容排序那一层。）
        return pinch.cellW.coerceIn(pinch.cellFloor, pinch.cellCeil)
    }

    /**
     * 画这一帧的棋盘。
     *
     * 1. 格子跟手 —— 捏合期格宽是 `pinch.cellW` 连续值；
     * 2. 列数也连续 —— 一行能放几格由格宽反推（[drawRows]），捏合中会真的经过 4/6/8 列，
     *    而 3/5/7/9 只是松手落定的档位。这样"换档"那一下发生在新旧两档都刚好铺满屏宽的时刻，
     *    不会出现"旧档只剩 3/7 屏宽、右边一大片白底"；
     * 3. 仍然是**单层**棋盘：没有第二盘垫底，缝隙里不存在"另一层的照片"这回事；
     *    跨越列数那一刻只是照片换一个槽位（位移小半格），不叠加任何整屏/逐格淡化。
     */
    private fun drawGrid(c: Canvas, alpha: Int) {
        if (photos.isEmpty()) return
        // 手势一捕捉到"到底往哪一档去"（意图离开起手档），内容层就写下目标档并开始这段淡化。
        // 放在绘制里而不是某个触摸回调里：真实手势和程序化捏合走的是同一条路径，
        // 谁先到都一样 —— 只要是这一帧刚锁定方向，这一帧就开始换图，不等落定。
        if (pinch.active && holdCols > 0) {
            if (fadeFromCols <= 0) fadeFromCols = holdCols
            // 上一段淡完了：进来的那一版就是屏幕上的内容，从此它就是垫底 —— 必须先落账，
            // 否则手指又缩回原来那一档时会被当成"回到当前这一版"，直接实心跳回去（又闪一下）。
            commitFadeIfDone()
            val intent = pinch.lockedCols()
            if (intent > 0) {
                val from = fadeFromCols
                val to = if (fadeToCols > 0) fadeToCols else from
                if (intent != to) {
                    val running = to != from && fadeT() < 1f
                    when {
                        // 一段淡化还在跑：只换"正在淡入的那一张"，时间轴不动 —— 不重启动画，
                        // 所以这一格不会先跳回最初那张再淡一遍（快捏连跨几档时那一串闪就是它）
                        running -> fadeToCols = intent
                        // 回到屏幕上当前这一版：本来就在这一版，实心收掉不用再淡
                        intent == from -> { fadeToCols = 0; fadeAt = 0L }
                        // 上一段已经淡完：屏幕上这一版成为新的垫底，重新起一段
                        else -> {
                            fadeToCols = intent
                            fadeAt = SystemClock.uptimeMillis()
                        }
                    }
                }
            }
        }
        // 钉边（默认最新在最底 / 上方最新时最新在最顶）：在算这一帧位置之前就落到对应端点。
        // 这样"列表到货 → 排版算出格宽 → 第一帧"中间不会出现一次从顶部滑到底（或反向）的跳。
        if (stickBottom) {
            val bottom = maxScroll()
            if (scrollY != bottom) scrollY = bottom
        } else if (stickTop && scrollY != 0f) {
            scrollY = 0f
        }
        // 原比例：格子没被填满的部分要和页面底色同色（深色纯黑、浅色纯白），
        // 这样照片像是直接浮在画布上，而不是贴在一块灰色方块里。
        cellFill = mixArgb(Palette.CELL, Palette.BG, modeMix)
        cellPaint.color = cellFill
        val rows = layoutRows()
        // 锚点按绘制列数算，不按连续格宽推出来的列数：两者差一列时锚点会给出 −1 个格距的横移
        pinch.drawCols = if (pinch.busy) rows else 0
        val w = drawCellW()
        // 位置完全由"绕冻结原点的缩放"给出：手指底下这一盘一张照片都还没换，
        // 格子只是跟着格宽连续缩放（换"哪张照片进哪格"要等布局定下来那一下，见 drawFade）
        val oxFx = if (pinch.busy) pinch.originX(rows, w) else restOx
        val syFx = scrollY
        lastDrawnRows = rows

        // 缩略图档位按"落定后的列数"取：手势里格宽一直在变，跟着它换档会让整屏格子
        // 反复被派去解新尺寸，一屏图半天都到不齐（每次换档都要重解一遍）
        val tier = ThumbTier.forCell(cellFor(if (pinch.busy) cols else rows))

        val b = boardOf(rows, w, oxFx, syFx)
        // 屏幕上永远只有**一盘**、只有一套几何：
        // · 手势期/回弹期：内容按起手那一档画（[holdCols]），格宽/格距/原点全用这一帧的真实值，
        //   满不透明、不做任何淡化 —— 格子必然对齐，缝里只有底色，照片不可能透到格缝里；
        // · 落定之后：换成新档那一盘，边界上"同一格换了图"的几格做一次同槽交叉淡化；
        // · 其余时候：正常一盘，进出格直接实心落位。
        when {
            // 手势期 / 回弹期 / 手上还留着一段淡化：内容层自己的那一盘（见 drawContent）
            pinch.busy || holdCols > 0 -> {
                drawContent(c, b, alpha, tier)
                if (!pinch.busy && fadeT() >= 1f) clearHold()
            }
            else -> drawBoard(c, b, alpha, 1f, tier)
        }
        if (DEBUG_BAND && bandStart >= 0) {
            // 锁定组的现场：这一组是哪几张、落在第几列/第几行、第一格的屏幕位置
            val g = groupSize(rows)
            val gs = groupStart(rows)
            val off = groupOffNow(rows, g)
            val r = rowOf(gs, rows)
            val stepB = w + gap
        }
    }

    // ------------------------------------------------ 内容层：手势期保持 + 落定后同槽淡化

    /**
     * 手势起手那一档的排法（列数 / 相位 / 锁定组在那一档里的行号）。
     *
     * 整段手势（连松手回弹）内容都按这一套画：格子跟着格宽连续缩放，一张图都不换、
     * 不做任何淡化。这是"屏幕上只有一盘、只有一套几何"的来源 —— 格子必然对齐，
     * 格缝里也永远只有底色，别的照片不可能从缝里透出来。
     *
     * 落定之后（[finishPinchLayout]）才把内容换成新档，而且只对"同一格里换了图"的格子
     * 做一次同槽交叉淡化，见 [drawHold] / [drawFade]。
     */
    private var holdCols = -1
    private var holdLead = 0
    private var holdRow0 = 0

    /**
     * 淡化目标档（0 = 还没定方向）。
     *
     * 手势一捕捉到"到底是缩小还是放大"（`lockedCols` 离开起手档）就写上目标档并开始这段淡化，
     * 不再等布局落定：格宽还在连续缩/撑，格子里的图已经开始在这一格里换人。
     */
    private var fadeToCols = 0
    /**
     * 垫底层是哪一档（0 = 还没起过淡化，垫底就是锁定的起手盘）。
     *
     * 一段淡化跑完之后，"进来的那一版"就成了屏幕上的内容，下一次换档它要变成垫底层 ——
     * 只有这样才不会在每次换档时把这一格拽回最初那张照片再重淡一遍（那才是"闪一下"的根）。
     */
    private var fadeFromCols = 0
    /** 这次同槽淡化的起点（0 = 没在淡化）；时长可由 `--ef ds` 现场调 */
    private var fadeAt = 0L
    private var fadeDurMs = 300f

    private fun smooth(x: Float): Float = x * x * (3f - 2f * x)

    /**
     * 新图压上来的进度：0–300ms smoothstep 从 0 到 100%，之后一直实心（用户口径 238）。
     *
     * 两层各走各的曲线：
     * - 新图 0–300ms 升到 100%（先立住）；
     * - 旧图 75–375ms 自己退到 0%（见 [fadeOld]，在底下被新图盖着退）。
     * 300ms 之后新图已经全实心，旧图那 75ms 的尾巴被整个盖住，看不见。
     */
    private fun fadeT(): Float {
        if (fadeAt <= 0L) return 1f
        val raw = ((SystemClock.uptimeMillis() - fadeAt) / fadeDurMs).coerceIn(0f, 1f)
        return smooth(raw)
    }

    /** 旧图自己退场的进度：75ms 才开始动、375ms 退干净（0 = 还是原样满不透明） */
    private fun fadeOld(): Float {
        if (fadeAt <= 0L) return 0f
        val raw = ((SystemClock.uptimeMillis() - fadeAt) / fadeDurMs).coerceIn(0f, 1f)
        return smooth(((raw - 0.25f) / 0.75f).coerceIn(0f, 1f))
    }

    /** 一段淡化跑完了：进来的那一版正式成为屏幕上的内容（也就是下一段的垫底） */
    private fun commitFadeIfDone() {
        if (fadeToCols > 0 && fadeToCols != fadeFromCols && fadeT() >= 1f) {
            fadeFromCols = fadeToCols
            fadeToCols = 0
            fadeAt = 0L
        }
    }

    /** 内容层回到"没有保持、没有淡化"的状态 */
    private fun clearHold() {
        holdCols = -1
        holdLead = 0
        holdRow0 = 0
        fadeToCols = 0
        fadeFromCols = 0
        fadeAt = 0L
    }

    /**
     * 手势期这一格该放哪张：按"起手那一盘"的排法。
     *
     * 起手那一盘和当前网格共用同一套格距（格宽连续、缝一样），只是盘面宽出去（放大方向）
     * 或窄进来（缩小方向），所以两者差**整数个格距**：横向差 `dc` 格、纵向差 `dr` 行，
     * 每一格都能整数反查回起手那一盘里的那张照片。
     *
     * 落到起手那一盘外面（缩小方向两侧新露出来的那几格）：这一格没有"旧照片"，
     * 返回 -1，由调用方按新档顺序补上 —— 它本来就是这一档新生的格子。
     */
    private fun holdIndex(b: Board, row: Int, col: Int): Int {
        if (holdCols <= 0 || b.step <= 0f) return -1
        // 起手那一盘的"理论原点"：按同一个锚点算，但**不套用"盘面比屏窄就贴左"那条夹取**。
        // 那条夹取会让窄盘从 ox=0 起、宽盘从 −over×锚点 起，两者之差不再是整数格距，
        // 缩小过程中内容会整盘跳一格。这里一律按锚点算，差值才始终是整数格距。
        val wallOld = holdCols * b.cellW + (holdCols - 1) * gap
        val oxOld = if (pinch.anchorFrac <= 0f) 0f else -(wallOld - contentW) * pinch.anchorFrac
        val dc = ((b.ox - oxOld) / b.step).roundToInt()
        val dr = holdRow0 - bandRowOf(b.cols)
        val hc = col + dc
        val hr = row + dr
        if (hc < 0 || hc >= holdCols || hr < 0) return -1
        val j = holdLead + hr * holdCols + hc
        return if (j in photos.indices) j else -1
    }

    /** 照片 i 在 [n] 列、相位 [lead] 那一盘里是第几行（相位可以是负数，行号不夹取） */
    private fun rowOfL(i: Int, n: Int, lead: Int): Int {
        if (n <= 0) return 0
        val r = i - lead
        return if (r >= 0) r / n else -((-r + n - 1) / n)
    }

    /**
     * 这一格在 [t] 列那一档里该放哪张（用当前这一帧的真实几何反查）。
     *
     * 目标盘和当前网格共用同一套格距（缝一样、格宽连续），只是列数/相位不同，
     * 所以两者差**整数个格距**：横向差 `dc` 格、纵向差 `dr` 行。
     * 落定那一帧 `b.ox = 0`、列数正好等于目标列数，`dc`/`dr` 都归零 —— 手势里算出来的
     * "这一格是谁"和落定后那一盘逐格一致。
     *
     * [t] 等于起手档时不走这套反查，直接问锁定的起手盘（[holdIndex]）：那一盘的相位是手势开始时
     * 钉死的，重新按 bandPad 算可能和钉的那一版差一格，会让"回到起手档"那一下错一格。
     */
    private fun indexAt(t: Int, b: Board, row: Int, col: Int): Int {
        if (t <= 0) return -1
        if (t == holdCols) return holdIndex(b, row, col)
        if (b.step <= 0f || bandStart < 0 || b.cols <= 0) return -1
        val leadT = bandPad(t)
        val wallT = t * b.cellW + (t - 1) * gap
        val oxT = if (pinch.anchorFrac <= 0f) 0f else -(wallT - contentW) * pinch.anchorFrac
        val dc = ((b.ox - oxT) / b.step).roundToInt()
        val gs = groupStart(t)
        val dr = rowOfL(gs, t, leadT) - rowOfL(gs, b.cols, leadOff)
        val i = leadT + (row + dr) * t + (col + dc)
        return if (i in photos.indices) i else -1
    }

    /**
     * 内容层这一帧：手势里一直按起手那一盘铺，方向一确定（[fadeToCols] 写上）就开始
     * 把"这一格最终是谁"压上去。
     *
     * 屏幕上永远只有**一盘**、只有一套几何：格宽/格距/原点全用这一帧的真实值，
     * 每张图都裁在自己的格子里，缝里只有底色。前后不是同一张的格子在这一格里做
     * 同槽交叉淡化（旧图满不透明垫底、新图按 300ms 曲线压上去）；锁定组那几张
     * 前后是同一个人，一点不淡；目标档里没有照片的格子只做旧图淡出。
     */
    private fun drawContent(c: Canvas, b: Board, alpha: Int, tier: Int) {
        if (holdCols <= 0) { drawBoard(c, b, alpha, 1f, tier); return }
        if (photos.isEmpty() || b.cols <= 0 || b.cellW <= 0f) return
        val from = if (fadeFromCols > 0) fadeFromCols else holdCols
        val to = if (fadeToCols > 0) fadeToCols else from
        // 只有"进来的这一版"和"垫底的这一版"不是同一档时才淡；回到当前这一版就实心收掉
        val fading = to != from
        val f = if (fading) fadeT() else 0f
        // 旧图自己的退场进度（0=原样，1=退干净）：75ms 才动，等新图先立住
        val g = if (fading) fadeOld() else 0f
        val rowFirst = max(0, floor((-b.oy - paddingTop) / b.step).toInt() - 1)
        // 行范围按**整屏高度**算，不按 viewportH（后者已经扣掉了底部留白）：
        // 留白只是"滚到底能滚多远"，不是"画到哪儿为止"。9 列时一行的步长远小于留白，
        // 按 viewportH 算正好少铺一行 —— 照片滚到留白那一条里就凭空消失，像被刀切了。
        val rowLast = ceil((height - paddingTop - b.oy) / b.step).toInt() + 1
        for (row in rowFirst..rowLast) {
            val top = paddingTop + b.top(row)
            if (top >= vpBottom || top + b.cellW <= 0f) continue
            for (col in b.colFrom..b.colTo) {
                val left = paddingLeft + b.left(col)
                if (left >= paddingLeft + contentW || left + b.cellW <= paddingLeft) continue
                // 垫底层：方向上还没定的时候就是锁定的起手盘；定过之后是"上一版"
                val j = indexAt(from, b, row, col)
                val o = if (j >= 0) j else b.leadOff + row * b.cols + col
                val hasOld = o in photos.indices
                val i = if (to != from) indexAt(to, b, row, col) else o
                val hasNew = i in photos.indices
                if (!hasOld && !hasNew) continue
                if (!fading) {
                    // 没在淡：屏幕上这一版实心铺满（起手盘 / 已经落定的那一版）
                    if (hasOld) drawCell(c, o, left, top, b.cellW, tier, alpha, 1f, col, b.cols)
                    else if (hasNew) drawCell(c, i, left, top, b.cellW, tier, alpha, 1f, col, b.cols)
                    continue
                }
                if (!hasNew) {
                    // 新档里这一格没照片（相册末尾）：旧图按新图那条进度（300ms 到 1）淡回底色，
                    // 必须和"落账"同一个节拍，否则会在 300ms 那一帧从半透明突然消失
                    if (hasOld) {
                        drawCell(c, o, left, top, b.cellW, tier, alpha, 1f, col, b.cols)
                        if (f > 0f) {
                            holePaint.alpha = (alpha * f).roundToInt().coerceIn(0, 255)
                            c.drawRect(left, top, left + b.cellW, top + b.cellW, holePaint)
                        }
                    }
                    continue
                }
                if (!hasOld || i == o || f >= 1f) {
                    // 没换图 / 新生的格 / 新图已经全实心：实心落位
                    drawCell(c, i, left, top, b.cellW, tier, alpha, 1f, col, b.cols)
                    continue
                }
                // 换了图：旧图满不透明垫住这一格（缝里始终只有底色，旧照片不会从缝里露出来），
                // 新图按 f 从 0 压上去。旧图自己那条曲线（g）用同色底兑一次：
                // 旧图 75ms 起在底下退场、300ms 退干净，新图 225ms 就到 100% ——
                // 旧图双影最浓只剩 ~19%，被新图完全盖住的那段尾巴（225–300ms）看不见。
                drawCell(c, o, left, top, b.cellW, tier, alpha, 1f, col, b.cols)
                if (g > 0f) {
                    fadePaint.color = cellFill
                    fadePaint.alpha = (alpha * g).roundToInt().coerceIn(0, 255)
                    c.drawRect(left, top, left + b.cellW, top + b.cellW, fadePaint)
                }
                // 新图要按目标档重新解：没到就先只留旧图，到了再跟着进度压上去
                if (thumbFor(i, tier) == null) continue
                drawCell(c, i, left, top, b.cellW, tier, (alpha * f).roundToInt(), -1f, col, b.cols)
            }
        }
        // 淡化期间自己驱动帧，跑完就停（没有任何别的动画在同时跑）
        if (fading && f < 1f) postInvalidateOnAnimation()
    }

    /** 一整块棋盘：按可见行铺格子，照片按索引顺序填进格子 */
    private fun drawBoard(
        c: Canvas, b: Board, alpha: Int, bgAlpha: Float,
        tier: Int = ThumbTier.forCell(b.cellW)
    ) {
        if (photos.isEmpty() || b.cols <= 0 || b.cellW <= 0f) return
        val rowFirst = max(0, floor((-b.oy - paddingTop) / b.step).toInt() - 1)
        // 行范围按**整屏高度**算，不按 viewportH（后者已经扣掉了底部留白）：
        // 留白只是"滚到底能滚多远"，不是"画到哪儿为止"。9 列时一行的步长远小于留白，
        // 按 viewportH 算正好少铺一行 —— 照片滚到留白那一条里就凭空消失，像被刀切了。
        val rowLast = ceil((height - paddingTop - b.oy) / b.step).toInt() + 1
        for (row in rowFirst..rowLast) {
            for (col in b.colFrom..b.colTo) {
                val i = b.leadOff + row * b.cols + col
                if (i < 0 || i >= photos.size) continue
                drawAt(c, i, b, col, row, tier, alpha, bgAlpha)
            }
        }
    }

    /**
     * adb 现场调"落定后那次同槽淡化"的时长：`--ef ds 260`（默认 260ms）。
     * 其余三个参数只为兼容旧的调试广播保留，已经没有作用。
     */
    fun tuneReflow(durGesture: Float, durSettle: Float, curve: Int, stagger: Float, carry: Int = 1) {
        if (durSettle > 0f) fadeDurMs = durSettle
        if (durGesture > 0f) fadeDurMs = durGesture
        invalidate()
    }

    /** 按棋盘落格画一张照片；bgAlpha=0 时不铺格子底色 */
    private fun drawAt(
        c: Canvas, i: Int, b: Board, col: Int, row: Int, tier: Int, alpha: Int, bgAlpha: Float
    ) {
        if (alpha <= 3) return
        if (row < 0) return
        val left = paddingLeft + b.left(col)
        val top = paddingTop + b.top(row)
        if (top >= vpBottom || top + b.cellW <= 0f) return
        drawCell(c, i, left, top, b.cellW, tier, alpha, bgAlpha, col, b.cols)
    }

    /**
     * 原比例模式下，照片四周再让出来多少（叠在格子自带的 [gap] 上，所以两格照片之间
     * 的实际缝隙是 `gap + 2×fitPad`）。按格宽的比例走：对齐 iOS 相册里"缝约占照片宽 4.8%"，
     * 3 列时约 10px、9 列时约 3px，大小格看起来是同一个比例。
     */
    private fun fitPad(cellSize: Float): Float =
        (cellSize * 0.0185f).coerceIn(context.dp(1f), context.dp(5f))

    /** 原比例模式的小圆角半径：同比例缩放（3 列约 30px、9 列约 10px），像 iOS 缩略图那样圆而不夸张 */
    private fun fitRad(cellSize: Float): Float =
        (cellSize * 0.055f).coerceIn(context.dp(3f), context.dp(14f))

    /**
     * 一个格子。两种缩略图模式共用这一条路径：
     * FILL 是"整格填满 + 居中方形裁切"，FIT 是"整张图内切在格子里"。
     * `modeMix` 从 0 走到 1 时，src 裁切框和 dst 矩形同时插值 ——
     * 视觉上是那一小块裁切区域"张开"到整张图，而不是旧图淡出、新图淡入。
     */
    private fun drawCell(
        c: Canvas, i: Int, left: Float, top: Float, size: Float, tier: Int,
        alpha: Int = 255, bgAlpha: Float = 1f,
        colIdx: Int = -1, colCount: Int = 0
    ) {
        val pa = alpha.coerceIn(0, 255)
        val bmp = thumbFor(i, tier)
        // 有图就铺底色当照片的底（原比例模式那圈留白靠它），没图就是占位灰。
        // bgAlpha < 0 是"自动"：有图不铺底、没图铺占位灰——溶解过渡里新盘要按 fade
        // 直接盖住底下的旧照片，多铺一层白底会把画面兑成灰白（实测中间帧整屏发白）。
        val bg = (if (bgAlpha < 0f) (if (bmp == null) 1f else 0f) else bgAlpha).coerceIn(0f, 1f)
        // 还没解出来的格子仍用占位灰（否则整片空白，看不出在加载）；
        // 已经有图了，底色就退回画布留白，原比例时四周那圈和页面同色
        // 还没解出来的格子：用**页面底色**，不用比底色浅一档的"占位灰"。
        // 缩小方向落定时，屏幕下方可能正好是刚露出、还没解过的照片，一屏格子会同时
        // 变成一块块浅一号的灰色方块（实测整屏亮度 91→60 再爬回来），看着像闪了一下。
        // 用底色就"看不见"这些格子，照片到了直接浮出来，和 iOS 一样是内容慢慢填满屏幕。
        val fill = if (bmp == null) Palette.BG else cellFill
        cellPaint.color = fill
        cellPaint.alpha = (Color.alpha(fill) * pa * bg).roundToInt().coerceIn(0, 255)
        bmpPaint.alpha = pa
        if (bg > 0f) c.drawRect(left, top, left + size, top + size, cellPaint)
        // 还没图时占位灰格子没有"照片那块"，反馈铺满整格才看得出来；
        // 有图的话反馈贴到照片自己那一块上，见函数末尾（不能整格铺，否则原比例模式下
        // 格子四周的白/黑留白会被一起染色，看上去就是在照片边上镶了一圈深/浅方框）
        if (bmp == null && i == pressedIndex) {
            pressPaint.alpha = pressAlpha(pa, bg)
            c.drawRect(left, top, left + size, top + size, pressPaint)
        }
        if (bmp == null) {
            cellPaint.alpha = Color.alpha(fill)
            bmpPaint.alpha = 255
            return
        }
        val p = photos[i]
        val mix = modeMix
        // 到货即实心显示，不做淡入。换档时会有一屏图同时解码完成，
        // 一起淡入就是"整屏亮度掉到 1/4 再爬回来"（实测 124→32→138），比直接落格难看得多。
        val paBmp = pa

        // 原比例（iOS 相册那种）照片之间留出更宽的缝、加小圆角；方形铺满模式一条都不用，
        // 两者按 modeMix 连续插值，切换模式时是"缝和角一起长出来/收回去"，不是硬跳。
        val pad = fitPad(size) * mix
        val rad = fitRad(size) * mix
        // 贴屏幕边的格子：外侧再让出 `gap + pad`，让"屏幕到照片"的距离和"照片到照片"一样大
        // （照片之间是 `gap + 2×pad`，边缘这边原本只有 `pad`）。
        // 按"这一格离屏幕边有多近"连续给，不按列号硬切：落定那一帧列号一变就会硬跳 15px，
        // 那正是换档最后几帧"闪一下"的来源。离边 0 时让满、离开 3 个缝的距离让完，中间线性。
        val edgeMax = gap + pad
        val ramp = edgeMax * 3f
        val dL = (left - paddingLeft).coerceIn(0f, ramp)
        val dR = (paddingLeft + contentW - (left + size)).coerceIn(0f, ramp)
        val edgeL = if (mix > 0f) edgeMax * (1f - dL / ramp) else 0f
        val edgeR = if (mix > 0f) edgeMax * (1f - dR / ramp) else 0f
        val boxL = pad + edgeL
        val boxR = size - pad - edgeR
        fitRect(tmpRect, boxR - boxL, size - 2f * pad, p.aspect)
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val side = min(bw, bh)
        val sl = (bw - side) / 2f
        val st = (bh - side) / 2f

        dstRect.set(
            lerp(left, left + boxL + tmpRect.left, mix),
            lerp(top, top + pad + tmpRect.top, mix),
            lerp(left + size, left + boxL + tmpRect.right, mix),
            lerp(top + size, top + pad + tmpRect.bottom, mix)
        )
        // 到货即实心显示，不做淡入；图到位就完整铺在格子里
        srcRect.set(
            lerp(sl, 0f, mix).roundToInt(), lerp(st, 0f, mix).roundToInt(),
            lerp(sl + side, bw, mix).roundToInt(), lerp(st + side, bh, mix).roundToInt()
        )
        bmpPaint.alpha = paBmp
        if (rad > 0.6f) {
            cornerPath.reset()
            cornerPath.addRoundRect(dstRect, rad, rad, Path.Direction.CW)
            val save = c.save()
            c.clipPath(cornerPath)
            c.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
            c.restoreToCount(save)
        } else {
            c.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
        }
        cellPaint.alpha = Color.alpha(fill)
        // 按压反馈：正好落在照片本身那块（dstRect 已经带着 modeMix 插值，方形/原比例都对得上），
        // 一层很淡的中性灰，只是"照片被手指压了一下"，不改动周围留白
        if (i == pressedIndex) {
            pressPaint.alpha = pressAlpha(pa, bg)
            c.drawRect(dstRect, pressPaint)
        }
        // 多选态：选中的照片本身压一层暗纱（不是整格压，原比例模式下四周留白保持干净），
        // 再叠那颗小勾。之前只有一颗勾，一屏照片里真要盯一会儿才找得出选了哪几张。
        if (selecting && picked.contains(i)) {
            // 深浅两档：深色主题压黑纱，浅色主题上白纱（照片整体"褪"下去）；
            // 两种都比上一版厚一档，一屏照片里扫一眼就知道选了哪几张
            val dark = Theme.isDark
            veilPaint.color = if (dark) 0x80000000.toInt() else 0x73FFFFFF
            val base = if (dark) 0x80 else 0x73
            veilPaint.alpha = (base * pa / 255f).roundToInt()
            c.drawRoundRect(dstRect, rad, rad, veilPaint)
        }
        if (favUris.isNotEmpty() && favUris.contains(p.favKey)) drawFavMark(c, dstRect, pa)
        if (p.isVideo) {
            val d = if (p.durationMs > 0L) p.durationMs
            else com.heifviewer.ui.viewer.VideoMeta.duration(p.uri)
            drawVideoBadge(c, dstRect, pa, d)
        }
        if (p.motionPath.isNotEmpty()) drawLiveBadge(c, dstRect, pa)
        drawPick(c, i, left, top, size)
    }

    /**
     * 收藏角标：照片左下角一颗小白心。
     *
     * 先画一颗略大、往下偏一像素的暗心当影子，再盖白的 —— 白照片上白心会消失，
     * 深照片上白心又太扎眼，一层 30% 的暗边把这枚标记在任何底上都能"浮"起来。
     * 用几何画，不走位图：格子在缩放/过渡里尺寸一直在变，位图缩放会糊。
     */
    private fun drawFavMark(c: Canvas, box: RectF, alpha: Int) {
        if (alpha <= 8) return
        val w = context.dp(13f)
        val h = w * 0.92f
        val x = box.left + context.dp(8f)
        val y = box.bottom - context.dp(8f) - h

        favPaint.color = 0x4D000000
        c.save()
        c.translate(x, y + context.dp(0.9f))
        c.scale(w, h)
        c.drawPath(heartUnit, favPaint)
        c.restore()

        favPaint.color = 0xFFFFFFFF.toInt()
        favPaint.alpha = (255 * (alpha / 255f)).roundToInt().coerceIn(0, 255)
        c.save()
        c.translate(x, y)
        c.scale(w, h)
        c.drawPath(heartUnit, favPaint)
        c.restore()
        favPaint.alpha = 255
    }

    /** 视频格子的时长角标（右下角）。没读到时长就先不画，别留一个 "0:00" 骗人。 */
    private fun drawVideoBadge(c: Canvas, box: RectF, alpha: Int, ms: Long) {
        if (alpha <= 8 || ms <= 0) return
        val s = ms / 1000
        val t = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
        videoTimePaint.alpha = alpha
        c.drawText(t, box.right - context.dp(7f), box.bottom - context.dp(6f), videoTimePaint)
        videoTimePaint.alpha = 255
    }

    /**
     * 实况照片的角标：左上角一颗透明黑胶囊，里面是 SF Symbols 官方 livephoto 图标。
     *
     * 和视频时长分开放在两个角 —— 一张实况照片两样都有（能长按播、也有一段时长），
     * 挤在一个角上就会互相盖住。
     */
    private fun drawLiveBadge(c: Canvas, box: RectF, alpha: Int) {
        if (alpha <= 8) return
        val icon = liveIconDrawable ?: return
        val dark = Theme.isDark
        val bgSize = context.dp(18f)
        val iconSize = context.dp(12f)
        liveBg.set(box.left + context.dp(7f), box.top + context.dp(7f),
            box.left + context.dp(7f) + bgSize, box.top + context.dp(7f) + bgSize)
        // 深色模式：黑底白标；浅色模式：白底深标，跟随系统深浅色 UI
        livePaint.color = if (dark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        livePaint.alpha = (alpha * if (dark) 0.62f else 0.82f).toInt().coerceIn(0, 255)
        c.drawCircle(liveBg.centerX(), liveBg.centerY(), bgSize / 2f, livePaint)
        livePaint.alpha = 255
        val l = (liveBg.centerX() - iconSize / 2f).roundToInt()
        val t = (liveBg.centerY() - iconSize / 2f).roundToInt()
        icon.setBounds(l, t, l + iconSize.roundToInt(), t + iconSize.roundToInt())
        icon.setTint(if (dark) 0xFFFFFFFF.toInt() else Theme.palette.text)
        icon.alpha = alpha.coerceIn(0, 255)
        icon.draw(c)
    }

    /**
     * 选择态的角标：右上角一颗圆。     *
     * 没选中是一圈白环（底下垫一层极淡的暗，压在白墙照片上也看得见）；
     * 选中是实心蓝 + 白勾 —— iOS 相册多选那颗的同一个意思。
     * 它画在照片之上、不受淡入淡出影响：选择是"我对这一格做的操作"，不是照片内容。
     */
    private fun drawPick(c: Canvas, i: Int, left: Float, top: Float, size: Float) {
        if (!selecting) return
        val on = picked.contains(i)
        val r = context.dp(8.5f)
        val cx = left + size - context.dp(7f) - r
        val cy = top + context.dp(7f) + r
        if (on) {
            pickPaint.style = Paint.Style.FILL
            pickPaint.color = Theme.palette.accent
            c.drawCircle(cx, cy, r, pickPaint)
            pickPaint.style = Paint.Style.STROKE
            pickPaint.strokeWidth = context.dp(1.9f)
            pickPaint.strokeCap = Paint.Cap.ROUND
            pickPaint.color = 0xFFFFFFFF.toInt()
            val k = r * 0.92f
            c.drawLine(cx - k * 0.5f, cy + k * 0.02f, cx - k * 0.1f, cy + k * 0.4f, pickPaint)
            c.drawLine(cx - k * 0.1f, cy + k * 0.4f, cx + k * 0.52f, cy - k * 0.42f, pickPaint)
            pickPaint.strokeCap = Paint.Cap.BUTT
        } else {
            // 没选中的格子一个标记都不画：满屏灰点会把照片墙糊掉，iOS 也不画
            return
        }
        pickPaint.style = Paint.Style.FILL
    }

    /**
     * 按压层的实际不透明度：配方里的 alpha（约 5%/7%）按格子的淡入淡出再缩一档。
     * 注意 pa 是 0..255，必须除以 255 再乘，否则 18 × 255 = 4590 会被 clamp 成 255，
     * 按压层变成整块不透明的纯黑/纯白（这就是之前点一下照片就跳出一个黑/白方框的原因）。
     */
    private fun pressAlpha(pa: Int, bg: Float): Int =
        (pressBase * (pa / 255f) * bg).roundToInt().coerceIn(0, 255)

    /** 两个 ARGB 按 t 混合（含 alpha），用来让格子底色随布局模式过渡 */
    private fun mixArgb(a: Int, b: Int, t: Float): Int {
        if (t <= 0f) return a
        if (t >= 1f) return b
        fun ch(ai: Int, bi: Int) = lerp(ai.toFloat(), bi.toFloat(), t).roundToInt().coerceIn(0, 255)
        return Color.argb(
            ch(Color.alpha(a), Color.alpha(b)),
            ch(Color.red(a), Color.red(b)),
            ch(Color.green(a), Color.green(b)),
            ch(Color.blue(a), Color.blue(b))
        )
    }

    private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun easeOut(t: Float): Float {
        val u = 1f - t
        return 1f - u * u * u
    }

    private fun easeOutBack(t: Float): Float {
        val c = 1.70158f
        val u = t - 1f
        return 1f + (c + 1f) * u * u * u + c * u * u
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        // 离场时把高刷票收回去，别让下一屏替我们顶着 120
        hiRate = true
        syncFrameRate()
        removeCallbacks(bounceTick)
        removeCallbacks(settleTick)
        pinch.finish()
        modeAnim?.cancel()
        bouncing = false
    }

    /**
     * 视频格子的封面。
     *
     * 时长要等 MediaMetadataRetriever 读完才有，所以顺手 ensure 一次，
     * 读到之后 invalidate 让角标补上 —— 首帧出现时角标还是空的，几十毫秒后才长出来，
     * 这比"整排格子等元数据"要好得多。
     */
    private fun videoThumbFor(i: Int, p: Photo, tier: Int): Bitmap? {
        if (p.thumbTier == tier) {
            val t = p.thumb
            if (t != null && !t.isRecycled) return t
            p.thumb = null
            p.thumbTier = -1
        }
        com.heifviewer.ui.viewer.VideoThumbs.cachedForTier(p.uri, tier)?.let {
            p.thumbTier = tier
            p.thumb = it
            return it
        }
        val key = p.uri.toString() + "#v" + tier
        val prio = rowDist(i)
        if (pending.add(key)) {
            pendingPrio[key] = prio
            com.heifviewer.ui.viewer.VideoThumbs.request(
                context, p.uri, tier,
                wanted = { photos.getOrNull(i) === p && nearViewport(i) },
                priority = prio
            ) { bmp ->
                pending.remove(key)
                pendingPrio.remove(key)
                if (bmp != null && !bmp.isRecycled && photos.getOrNull(i) === p) {
                    p.thumbTier = tier
                    p.thumb = bmp
                    p.arrivedAt = SystemClock.uptimeMillis()
                }
                behindVer++
                invalidate()
            }
        } else {
            // 从预取行滑进屏幕：把排队的任务提成可见优先级，别让它排在别的屏外任务后面
            val old = pendingPrio[key]
            if (old == null || prio < old) {
                pendingPrio[key] = prio
                com.heifviewer.ui.viewer.VideoThumbs.promote(p.uri, tier, prio)
            }
        }
        // 时长：读到之后把角标补上（这张照片的 durationMs 是 data class 的 val，
        // 更新走"换成一份时长已知的副本"，格子里拿到的就一直是最终值）
        if (p.durationMs <= 0L) {
            com.heifviewer.ui.viewer.VideoMeta.ensure(context, p.uri) {
                // 时长落在 VideoMeta 的缓存里，画角标时直接查它 —— Photo 是不可变清单，
                // 每帧复制一份换进去只会让缓存全部失效
                invalidate()
            }
        }
        return p.thumb?.takeIf { !it.isRecycled }
            ?: com.heifviewer.ui.viewer.VideoThumbs.cached(p.uri)?.takeIf { !it.isRecycled }
    }

    private fun thumbFor(i: Int, tier: Int): Bitmap? {
        val p = photos[i]
        // 视频：走抽帧缓存，不进 HEIF 那条解码队（一多就会把照片的缩略图全堵在后面）
        if (p.isVideo) return videoThumbFor(i, p, tier)
        // 快路径：这一张已经按同一档解出来了，直接给。
        // 绘制每帧每格都会走这里，所以这条路径上不能有任何分配、也不能查 LRU。
        if (p.thumbTier == tier) {
            val t = p.thumb
            if (t != null && !t.isRecycled) return t
            p.thumb = null
            p.thumbTier = -1
        }
        HeifLoader.cachedThumb(p.uri, tier)?.let {
            p.thumbTier = tier
            p.thumb = it
            return it
        }
        val key = p.uri.toString() + "#" + tier
        if (pending.add(key)) {
            // "还要不要"：不只校验是不是同一张，还要看它有没有被甩出视野。
            // 解码线程只有一条，快速滑动时排在队里的活如果已经滚出屏幕了还照解，
            // 屏幕上真正需要的格子就只能排队等 —— 表现出来就是"一边划一边掉帧"。
            // priority = 到视口的行距离：可见格 0 最先解，屏外按距离靠后。
            HeifLoader.thumbnailUnless(
                context, p.uri, tier,
                wanted = { photos.getOrNull(i) === p && nearViewport(i) },
                priority = rowDist(i),
                onReady = { bmp ->
                pending.remove(key)
                // 解出来的图当场挂到这张照片上：下一帧就是快路径，不再走一遍查表
                if (bmp != null && !bmp.isRecycled && photos.getOrNull(i) === p) {
                    p.thumbTier = tier
                    p.thumb = bmp
                    // 记下"解码完成"的时刻：这张如果正好在屏幕上，就淡进来 250ms
                    p.arrivedAt = SystemClock.uptimeMillis()
                }
                behindVer++
                invalidate()
                }
            )
        }
        // 新档还没到：先用这张身上现成的位图顶着（任意一档都比灰底强），再退到小档缓存
        p.thumb?.takeIf { !it.isRecycled }?.let { return it }
        if (tier != ThumbTier.SMALL) HeifLoader.cachedThumb(p.uri, ThumbTier.SMALL)?.let { return it }
        // 最后一道兜底：这张照片别的档位还有图就先顶上（换档那几帧别让整格发黑）
        // 兜底只借用显示，不把别的档位写成本档缓存（否则新档到了之前会一直用错档）
        HeifLoader.cachedThumbAny(p.uri)?.let { return it }
        return null
    }

    /** 当前视口覆盖的行号区间（含半行），按当前棋盘算，捏合中格宽在变也能判准 */
    private fun viewportRows(): Pair<Int, Int> {
        val w = drawCellW()
        val n = drawRows()
        val step = w + gap
        val first = floor((scrollY - paddingTop) / step).toInt()
        val last = ceil((scrollY + viewportH - paddingTop) / step).toInt()
        return first to last
    }

    /** 第 i 张到视口的行数距离：可见=0，之上/之下递增；cell 未定返回 0 */
    /** 预载多解几行（屏幕外上下各一行） */
    private val PREFETCH_ROWS = 1

    private fun rowDist(i: Int): Int {
        if (cell <= 0f) return 0
        val row = rowOf(i, drawRows())
        val (first, last) = viewportRows()
        return when {
            row < first -> first - row
            row > last -> row - last
            else -> 0
        }
    }

    /**
     * 还要不要这张：**只认屏幕里那几行**。
     *
     * 上下各留 1 行预取在 HIF 上很贵（一张要几十毫秒到几百毫秒，解码只有一条线程），
     * 滑一下就把屏外的活排进来，屏幕上真正等着的格子反而被堵住 —— 表现就是"图一直在转，
     * 半屏灰格"。这里干脆只解看得见的，滚到哪解到哪。
     */
    /**
     * 预载范围：屏幕内那几行 **+ 上下各一行**。
     *
     * 多解出来的这一圈是给"进屏幕"用的：往下滑、往外捏，格子是先从边上进来再被看见的。
     * 这一圈早就解完在内存里，进屏幕第一帧就有图，直接实心落格 —— 不占位、不淡入，
     * 看上去像它本来就在那儿。真没赶上（连续快捏跨了两档、或刚扫完盘）也是一帧落格，
     * 不再做 250ms 淡入：换档时一屏同时到货，一起淡就是整屏闪一下黑。
     */
    private fun nearViewport(i: Int): Boolean = rowDist(i) <= PREFETCH_ROWS

    // ------------------------------------------------------------------ 命中与定位

    /** 这一张现在真正占了屏幕上的哪一块（转场拿它当起点，必须和画出来的一致） */
    private fun rectOf(i: Int): RectF? {
        if (i !in photos.indices || cell <= 0f) return null
        val step = cell + gap
        val anchor = restOx
        val left = paddingLeft + colOf(i, cols) * step + anchor
        val top = paddingTop + rowOf(i, cols) * step - scrollY
        val fit = RectF()
        val mix = modeMix
        // 和 [drawCell] 用同一套"原比例让缝"的算法，转场起点才落得和画出来的一致
        val pad = fitPad(cell) * mix
        val edgeMax = gap + pad
        val ramp = edgeMax * 3f
        val dL = (left - paddingLeft).coerceIn(0f, ramp)
        val dR = (paddingLeft + contentW - (left + cell)).coerceIn(0f, ramp)
        val edgeL = if (mix > 0f) edgeMax * (1f - dL / ramp) else 0f
        val edgeR = if (mix > 0f) edgeMax * (1f - dR / ramp) else 0f
        val boxL = pad + edgeL
        val boxR = cell - pad - edgeR
        fitRect(fit, boxR - boxL, cell - 2f * pad, photos[i].aspect)
        return RectF(
            lerp(left, left + boxL + fit.left, mix), lerp(top, top + pad + fit.top, mix),
            lerp(left + cell, left + boxL + fit.right, mix), lerp(top + cell, top + pad + fit.bottom, mix)
        )
    }

    /** 列数是整数了，直接反查行列。落在右下间隙上仍然算这一格（差一点不该点不中） */
    private fun indexAt(x: Float, y: Float): Int {
        if (cell <= 0f || photos.isEmpty()) return -1
        val step = cell + gap
        val cx = floor((x - paddingLeft - restOx) / step).toInt()
        val cy = floor((y - paddingTop + scrollY) / step).toInt()
        if (cx < 0 || cy < 0 || cx >= cols) return -1
        val i = leadOff + cy * cols + cx
        if (i !in photos.indices) return -1
        return i
    }

    /** 屏幕坐标 → 棋盘行 / 列。不校验越界：手指跑到屏幕外时区间还要继续长 */
    private fun cellRowOf(y: Float): Int = floor((y - paddingTop + scrollY) / (cell + gap)).toInt()
    private fun cellColOf(x: Float): Int = floor((x - paddingLeft - restOx) / (cell + gap)).toInt()

    /**
     * 扫选区间：锚点格到当前格按**列表顺序的连续区间**（同 Windows Shift 点选），
     * 中间整行一并补齐，整段按本轮模式加 / 减选。
     *
     * 当前格按屏幕可视范围钳一下：手指压到顶栏/底栏或跑出屏幕外时，只认到最上/最下一排可见格，
     * 不会一下把整个图库都圈进去；贴边自动滚起来之后，可视范围跟着走，区间才继续长。
     * 每帧都从 [pickSnapshot] 重算，往回拖多扫的格子会原样退回去，来回拖不闪。
     * 减选模式下扫过没选的格子不动它（不顺手加选）。
     */
    private fun applyPickSpan(curX: Float, curY: Float) {
        if (anchorIndex !in photos.indices || cols <= 0 || cell <= 0f) return
        val topEdge = paddingTop.toFloat()
        val y = curY.coerceIn(topEdge, topEdge + viewportH - 1f)
        val row = cellRowOf(y)
        val col = cellColOf(curX).coerceIn(0, cols - 1)
        val cur = (leadOff + row * cols + col).coerceIn(0, photos.size - 1)
        val lo = minOf(anchorIndex, cur)
        val hi = maxOf(anchorIndex, cur)

        val next = pickSpanNext
        next.clear()
        for (i in lo..hi) next.add(i)
        if (next == pickSpan) return

        // 退出区间：回到起手前的状态 —— 快照里有就补回，没有就撤掉
        for (i in pickSpan) {
            if (i in next || i !in photos.indices) continue
            if (i in pickSnapshot) picked.add(i) else picked.remove(i)
        }
        // 进入区间：按本轮模式加 / 减
        for (i in next) {
            if (i in pickSpan) continue
            if (scrollPickAdd) picked.add(i) else picked.remove(i)
        }
        pickSpan.clear()
        pickSpan.addAll(next)
        invalidate()
        onSelectionChanged?.invoke(picked.size)
    }

    /** 边缘自动滚动：上下各一条感应带 */
    private fun edgeBand(): Float = (cell * 0.6f).coerceAtLeast(context.dp(56f))

    /**
     * 贴边自动滚的速度，按"每秒滚过几行"给（跟格宽走）：3 列和 9 列滚起来是同一个行速率，
     * 不会缩到 9 列就慢成蜗牛。刚进感应带约 0.9 行/秒（还能精挑），
     * 越贴边越快，贴死时约 5 行/秒。
     */
    private fun edgeMinPxS(): Float = ((cell + gap) * 0.9f).coerceAtLeast(context.dp(40f))
    private fun edgeMaxPxS(): Float = ((cell + gap) * 5.0f).coerceAtLeast(context.dp(220f))

    private fun updateEdgeDir() {
        val band = edgeBand()
        val top = paddingTop.toFloat()
        val bottom = paddingTop + viewportH
        edgeDir = when {
            lastTouchY < top + band -> -1
            lastTouchY > bottom - band -> 1
            else -> 0
        }
    }

    private fun ensureEdgeRunner() {
        if (edgeDir != 0 && !edgeRunning) {
            edgeRunning = true
            lastFrameMs = 0L
            edgeChoreographer.postFrameCallback(edgeFrame)
        }
    }

    private fun onEdgeFrame() {
        if (!scrollPick || edgeDir == 0) {
            edgeRunning = false
            lastFrameMs = 0L
            return
        }
        // 已滚到顶 / 底：这一方向不再动，停帧
        val atTop = edgeDir == -1 && scrollY <= restFloor + 0.5f
        val atBottom = edgeDir == 1 && scrollY >= maxScroll() - 0.5f
        if (atTop || atBottom) {
            edgeRunning = false
            lastFrameMs = 0L
            return
        }
        val now = System.nanoTime() / 1_000_000L
        val dt = if (lastFrameMs == 0L) 16.7f
        else (now - lastFrameMs).coerceIn(1L, 50L).toFloat()
        lastFrameMs = now

        val band = edgeBand()
        // prog：0=刚进感应带（慢），1=贴最边（快）。线性给：手指往边上推一点就能感觉到变快，
        // 原来平方曲线前 2/3 段几乎不动，推到底才突然窜一下，手感是"没加速"。
        val prog = when (edgeDir) {
            -1 -> ((paddingTop + band) - lastTouchY) / band
            else -> (lastTouchY - (paddingTop + viewportH - band)) / band
        }.coerceIn(0f, 1f)
        val speedPxS = edgeMinPxS() + (edgeMaxPxS() - edgeMinPxS()) * prog
        val step = edgeDir * speedPxS * (dt / 1000f)
        scrollY = (scrollY + step).coerceIn(restFloor, maxScroll())

        applyPickSpan(lastTouchX, lastTouchY)
        invalidate()
        edgeChoreographer.postFrameCallback(edgeFrame)
    }

    private fun stopEdgeRunner() {
        edgeChoreographer.removeFrameCallback(edgeFrame)
        edgeRunning = false
        edgeDir = 0
        lastFrameMs = 0L
    }

    /**
     * 只做"补到刚好可见"，绝不居中。
     * 之前无条件把目标格子滚到屏幕正中：用户点开一张本来就在屏幕下方的照片，
     * 手指刚往下一拖，背后的网格就整体滚一大段——那就是退场时"闪现跳一下"。
     */
    private fun ensureVisible(i: Int) {
        if (i !in photos.indices) return
        val r = rectOf(i) ?: return
        val bandTop = paddingTop.toFloat()
        val bandBottom = paddingTop + viewportH
        var delta = 0f
        if (r.top < bandTop) delta = r.top - bandTop
        else if (r.bottom > bandBottom) delta = r.bottom - bandBottom
        if (delta != 0f) {
            scrollY = (scrollY + delta).coerceIn(0f, maxScroll())
        }
        invalidate()
    }

    // ------------------------------------------------------------------ 手势

    /** 调试用：网格此刻手上这份清单（原样，不做任何过滤） */
    fun currentPhotos(): List<Photo> = photos

    /** 调试用：当前列数 */
    fun columnsNow(): Int = cols

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 正在惯性滚动时点一下只该"刹住"，不该顺手打开某张照片
                if (!scroller.isFinished) suppressTap = true
                scroller.forceFinished(true)
                stopBounce()
                interruptPinchSettle()
                // 手一碰就交还位置：钉边只是"进来先站在最新那一头"，不是把人锁在底部/顶部
                stickBottom = false
                stickTop = false
                tracker.clear()
                tracker.addMovement(ev)
                dragging = false
                suppressTap = false
                downX = ev.x
                downY = ev.y
                downScroll = scrollY
                postPinchHold = false
                holdPickAnchor = -1
                pressedIndex = indexAt(ev.x, ev.y)
                if (selecting) {
                    scrollPick = false
                    scrollPickAdd = true
                    anchorIndex = pressedIndex
                    pickStartPicked = pressedIndex >= 0 && picked.contains(pressedIndex)
                    // 起手快照：本轮所有增删都是相对它重算的
                    pickSnapshot.clear()
                    pickSnapshot.addAll(picked)
                    pickSpan.clear()
                    pickSpanNext.clear()
                }
                invalidate()
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (photos.isEmpty()) return true
                scroller.forceFinished(true)
                interruptPinchSettle()
                // 第二根手指落下：扫选这一轮到此为止（已圈上的保持），交给捏合，
                // 免得格宽一变，矩形还按老的行列去盖。
                if (scrollPick) {
                    scrollPick = false
                    pickSpan.clear()
                    pickSpanNext.clear()
                    stopEdgeRunner()
                }
                holdPickAnchor = -1
                beginPinch(ev)
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                tracker.addMovement(ev)
                if (pinch.active && ev.pointerCount >= 2) {
                    updatePinch(ev)
                    return true
                }
                // 多选态：只有**横向起手**才起扫（跟 iOS 相册一致）——竖向起手仍旧滚网格，
                // 否则选择态里根本没法滚。锁定后本轮不再改判：竖向移动由矩形张面积 + 贴边自动滚承接。
                if (selecting && !dragging && !postPinchHold) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    // 长按后手指不抬：不管往哪个方向拖都直接进入序列多选（加选），
                    // 不再要求先横移；普通多选态里仍沿用"横向起手才扫选"的规则。
                    val holdStart = holdPickAnchor >= 0 && holdPickAnchor in photos.indices &&
                        Math.hypot(dx.toDouble(), dy.toDouble()) > slop * 0.7
                    if (!scrollPick && ((holdStart) || (pressedIndex >= 0 &&
                            abs(dx) > slop && abs(dx) > abs(dy)))
                    ) {
                        scrollPick = true
                        scrollPickAdd = if (holdStart) true else !pickStartPicked
                        suppressTap = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (scrollPick) {
                        lastTouchX = ev.x
                        lastTouchY = ev.y
                        applyPickSpan(ev.x, ev.y)
                        updateEdgeDir()
                        ensureEdgeRunner()
                        return true
                    }
                }
                if (!dragging && !scrollPick && !postPinchHold) {
                    val dy = ev.y - downY
                    val dx = ev.x - downX
                    if (abs(dy) > slop && abs(dy) > abs(dx) * 1.05f) {
                        dragging = true
                        pressedIndex = -1
                        parent?.requestDisallowInterceptTouchEvent(true)
                        downY = ev.y
                        downX = ev.x
                        downScroll = scrollY
                    }
                }
                if (dragging) {
                    scrollY = rubberScroll(downScroll - (ev.y - downY))
                    invalidate()
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (!pinch.active) return true
                tracker.clear()
                tracker.addMovement(ev)
                val remaining = ev.pointerCount - 1
                suppressTap = true
                if (remaining > 0) {
                    // 还留一指：**不**把滚动交给它。捏合刚结束，剩下那根手指还在收手、
                    // 有几十 px 的滑动，一接管整面墙就跟着它上下滚一段。
                    // 基准照样记在"留下的那根手指"上，只用来判下一次抬手，不起拖。
                    val idx = if (ev.actionIndex == 0) 1 else 0
                    val i2 = idx.coerceAtMost(ev.pointerCount - 1)
                    dragging = false
                    postPinchHold = true
                    downX = ev.getX(i2)
                    downY = ev.getY(i2)
                    downScroll = scrollY
                } else {
                    dragging = false
                }
                // 不管还剩几指，格宽都走弹簧收敛。原来"还剩一指就直接落定"会在这一帧
                // 把连续格宽一刀切回铺满宽（最多差半档，80px 上下），抬一根手指就看见一次跳
                endPinch(animate = true)
            }

            MotionEvent.ACTION_CANCEL -> {
                if (pinch.active) endPinch(animate = false)
                dragging = false
                stopEdgeRunner()
                scrollPick = false
                holdPickAnchor = -1
                anchorIndex = -1
                pickSnapshot.clear()
                pickSpan.clear()
                pickSpanNext.clear()
                pressedIndex = -1
                if (scrollY < restFloor) springScrollTo(restFloor, 0f, omega = 18f)
                else if (scrollY > maxScroll()) springScrollTo(maxScroll(), 0f, omega = 19f)
                invalidate()
            }

            MotionEvent.ACTION_UP -> {
                if (pinch.active) {
                    endPinch(animate = true)
                    suppressTap = true
                }
                tracker.addMovement(ev)
                tracker.computeCurrentVelocity(1000)
                val vy = tracker.yVelocity
                if (dragging) {
                    val max = maxScroll()
                    if (scrollY < restFloor) {
                        // 顶部只是橡皮筋：带着手指的速度弹回静息下界，带一点点过冲，就是 iOS 那个"顶回来"
                        springScrollTo(restFloor, -vy, omega = 18f)
                    } else if (scrollY > max) {
                        springScrollTo(max, -vy, omega = 19f)
                    } else if (abs(vy) > 30f) {
                        // 界内滑行仍交给 OverScroller（曲线成熟）；撞到边界由 computeScroll 接手
                        scroller.fling(
                            0, scrollY.roundToInt(), 0, (-vy).roundToInt(),
                            0, 0, 0, max.roundToInt(), 0, overshootPx()
                        )
                    }
                    postInvalidateOnAnimation()
                }
                dragging = false
                postPinchHold = false
                stopEdgeRunner()
                scrollPick = false
                holdPickAnchor = -1
                anchorIndex = -1
                pickSnapshot.clear()
                pickSpan.clear()
                pickSpanNext.clear()
                pressedIndex = -1
                invalidate()
            }
        }
        return true
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) {
            // 滑行停下来的那一帧不会再触发绘制，得在这里把高刷票收回来
            syncFrameRate()
            return
        }
        val y = scroller.currY.toFloat()
        scrollY = y
        // 惯性滑行必须贴着 vsync 走：invalidate() 是即时的，会在同一个 vsync 周期里
        // 多排一帧，120Hz 上很容易变成"画两帧只显示一帧"
        postInvalidateOnAnimation()
        val max = maxScroll()
        val v = scroller.currVelocity
        // 惯性已经冲过边界（fling 时留了 overshootPx 的越界量）：
        // 让它先把这段冲出去走完，等速度掉下来再接自己的弹簧。
        // 这样快速一甩到顶/到底会先"滑过头一点"再顶回来，就是 iOS 那个手感；
        // 太早接管只有一帧位移，看着像硬停。
        if (y < restFloor - 0.5f || y > max + 0.5f) {
            if (abs(v) < 1500f) {
                scroller.forceFinished(true)
                val edge = if (y < restFloor) restFloor else max
                springScrollTo(edge, v, omega = if (y < restFloor) 17f else 19f)
            }
            return
        }
        // 惯性滑到边界：把剩下的速度交给自己的弹簧。
        // OverScroller 自带的过冲是先冲出去再 springBack，两段曲线拼在一起，
        // 还带一个它自己的过冲距离常数；换成一套弹簧后，和查看器、抽屉是同一个手感。
        if (y <= restFloor && v < -60f) {
            scroller.forceFinished(true)
            springScrollTo(restFloor, v, omega = 17f)
        } else if (y >= max && v > 60f) {
            scroller.forceFinished(true)
            springScrollTo(max, v, omega = 19f)
        }
    }

    /** 惯性撞到边界时允许冲出去的那一段（dp→px），越界的上限 */
    private fun overshootPx(): Int = context.dpi(52f)

    /** iOS 的橡皮筋：阈值以内 1:1 跟手，越过去才开始变沉；回弹交给弹簧 */
    private fun rubberScroll(v: Float): Float {
        val max = maxScroll()
        if (v < restFloor) {
            // 顶部跟底部同一套橡皮筋：拉多少跟多少，越拉越沉，最多到半屏的 55%，松手弹回
            return restFloor - rubberBand(restFloor - v, viewportH * 0.55f)
        }
        if (v > max) return max + rubberBand(v - max, viewportH * 0.55f)
        return v
    }

    // ------------------------------------------------------------------ 捏合

    /** 双指缩放的全部状态与计算都在这里，View 只负责触摸分发和绘制 */
    private val pinch = PinchZoom(
        gap = gap, minCols = MIN_COLS, maxCols = MAX_COLS, stops = PINCH_STOPS
    )
    /** 上一帧所在的整数档，跨档时给一次触感；[lastTickAt] 用来节流 */
    private var pinchTickCol = 0
    private var lastTickAt = 0L
    /** 程序化捏合的帧循环：新一轮触发前先取消上一轮，避免两个循环互相覆盖格宽 */
    private var pinchSimTick: Runnable? = null
    private var settleLast = 0L

    private fun spanOf(ev: MotionEvent): Float =
        if (ev.pointerCount < 2) 0f
        else hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))

    private fun focusXOf(ev: MotionEvent): Float =
        if (ev.pointerCount < 2) ev.x else (ev.getX(0) + ev.getX(1)) / 2f

    private fun focusYOf(ev: MotionEvent): Float =
        if (ev.pointerCount < 2) ev.y else (ev.getY(0) + ev.getY(1)) / 2f

    /** 起手允许的滚动上限：起手档、当前档都算一遍，取最宽的那个 */
    /** 新按下/打断：把没走完的磁吸回弹就地收掉，避免两套格宽打架 */
    private fun interruptPinchSettle() {
        if (!pinch.settling) return
        removeCallbacks(settleTick)
        finishPinchLayout()
    }

    /** 把布局落到目标列数（捏合是唯一绕开 applyColumns 直接改布局的路径） */
    private fun applyArrangement(n: Int) {
        if (n == cols || width <= 0) return
        cols = n
        cell = cellFor(n)
        restFloor = 0f
        // 漏了这一句，捏到 2 列之后 savedCell 还停在旧值，下拉刷新一反推就跳回默认列数。
        if (cell > 0f) savedCell = cell
        notifyColumns()
    }

    private fun beginPinch(ev: MotionEvent) {
        if (photos.isEmpty()) return
        pinchBeginAt = SystemClock.uptimeMillis()
        // 捏合就是"我上手了"：钉边立刻交还（正常手势 ACTION_DOWN 已经交过一次，
        // 这里是给程序化捏合留的同一条保险）
        stickBottom = false
        stickTop = false
        pinch.contentW = contentW
        // 先让手势状态机定下横向锚点（左/中/右三分之一），再按同一个锚点锁"锁定组"
        // —— 锁组用哪几张、网格从哪一边长，必须是同一条分界线，否则两边各说各话。
        pinch.begin(
            cols = cols, cell = cellFor(cols), scrollY = scrollY,
            cx = focusXOf(ev) - paddingLeft,
            cy = focusYOf(ev) - paddingTop,
            span = spanOf(ev)
        )
        lockBand(focusYOf(ev) - paddingTop, cols)
        pinchTickCol = cols
        // 迟滞以"上一帧画出去的布局"为基准，起手先对齐到当前整数档
        lastDrawnRows = cols
        settleTargetY = scrollY
        suppressTap = true
        dragging = false
        pressedIndex = -1
        invalidate()
    }

    private fun updatePinch(ev: MotionEvent) {
        pinch.contentW = contentW
        pinch.dragSpan(
            span = spanOf(ev),
            nowMs = SystemClock.uptimeMillis()
        )
        // 用和绘制同一个"稳定后的列数"：迟滞挡住了的抖动，不该在这里震一下
        val n = layoutRows()
        // 触感按"意图档位"走：和松手落定同一套判定，锁定下一档的那一刻就震，不等捏到中点
        val stopNow = pinch.lockedCols()
        // 上限就是这一帧布局的真实上限，不再"只增不减"：
        // 抬着上限只会把这截越界拖到松手那一刻才收，用户看到的就是"松手后照片又动了一下"。
        // 贴着真实上限夹，越界在手指底下就收完了，松手不再有位移。
        // 夹在真实上限里，越界在手指底下就收完了，松手不再有位移。
        // 纵向：现在装着锚点照片的那一行钉回起手高度。换档会让它的行号跳（9 列第 27 行 → 3 列第 76 行），
        // 滚动位置跟着一起跳 —— 这是必须的：不跳，手指底下那张照片就被甩到屏幕外去了。
        val cap = maxScrollFor(n, pinch.cellW)
        // 纵向只夹在 [0, 上限]：以前允许到 −topSlack（顶部留白），松手再把它收回 0，
        // 那一下就是用户说的"缩放后上下抖一下"。留白从源头就不产生，松手就没有要收的东西。
        scrollY = pinch.originScrollY(pinch.cellW, bandRowOf(n)).coerceIn(0f, cap)
        if (stopNow != pinchTickCol) {
            pinchTickCol = stopNow
            // 快速捏合一次能连跨四五档，每档都震一下会连成一片"嗡嗡"；
            // 70ms 以内的第二下吞掉，只保留"一格一响"的节奏
            val now = SystemClock.uptimeMillis()
            if (now - lastTickAt >= 70L) {
                lastTickAt = now
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
        }
        invalidate()
    }

    /**
     * 松手。[animate]=false 表示还剩一指：不起回弹，直接把滚动交还给那根手指。
     *
     * 换列数的重排**只在抬手这一刻做一次**：此后弹簧只收敛格宽、不再改映射，收尾就不会再跳。
     * 纵向落定无条件收进新档的合法范围 [0, maxScroll]：捏合中钉住焦点留下的顶部留白，
     * 手指离开后一律回弹贴顶，不常驻。
     */
    /**
     * 一次换档的过渡过程保底时长：从双指起手到布局落定，不少于这么多毫秒。
     *
     * 快速捏一下就抬手时，回弹本来 140~340ms 收完，整墙会"啪"一下换完；给这段过渡兜个底，
     * 快捏也能看出缩放/换档的过程，慢捏完全不受影响（本来就走得比这久）。
     */
    private val MIN_SWITCH_MS = 300f
    /** 双指起手时刻（[MIN_SWITCH_MS] 的计时起点） */
    private var pinchBeginAt = 0L

    private fun endPinch(animate: Boolean) {
        if (!pinch.active) return
        val target = pinch.release(drawRows())
        // 起手到落定至少 MIN_SWITCH_MS：手势已经花掉的时间先从这段里扣，剩下的补给回弹
        val elapsed = if (pinchBeginAt > 0L)
            (SystemClock.uptimeMillis() - pinchBeginAt).toFloat() else MIN_SWITCH_MS
        val springing = pinch.startSettle(animate, minDurMs = (MIN_SWITCH_MS - elapsed).coerceAtLeast(0f))
        // 档位不在这里落：落在这儿等于松手瞬间换盘，盘面宽度突变 → 整墙横移。
        // 真正的 applyArrangement 放到 finishPinchLayout（格宽收敛到新档、盘面刚好铺满那一刻）。
        val capY = maxScrollFor(target, cellFor(target))
        // 纵向不再起第二条弹簧：弹簧和 settleTick 里的连续纵向曲线会互相覆盖，
        // 表现出来就是落定尾巴上"抖一下"。纵向只留 settleTick 一条驱动。
        settleTargetY = scrollY.coerceIn(0f, capY)
        if (springing) {
            settleLast = 0L
            removeCallbacks(settleTick)
            postOnAnimation(settleTick)
        } else {
            finishPinchLayout()
        }
    }

    /** 磁吸回弹的帧循环：只动格宽，不动映射 */
    private val settleTick = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val dt = if (settleLast == 0L) 16f else (now - settleLast).toFloat().coerceIn(1f, 40f)
            settleLast = now
            pinch.contentW = contentW
            val alive = pinch.stepSettle(dt)
            // 格宽还在往目标档收敛，锚点要跟着新格宽重算：只在松手那一刻算一次，
            // 后面格宽一变（150 → 150.4 那种也好、cellTarget 差得多也好）焦点照片就整体漂一格。
            // 只在"还在收敛"的帧里重算纵向。收敛结束那一帧 pinch.cellW 已归零，
            // drawCellW 会退回旧档的 cell —— 拿它算 originScrollY 得到的是 sy0 附近的假位置，
            // 整盘会在一帧里纵向跳几千 px（= 用户说的"缩放后上下抖一下"）。
            if (!bouncing && !dragging && alive) {
                val n = layoutRows()
                val w = drawCellW()
                if (n > 0 && w > 0f) {
                    scrollY = pinch.originScrollY(w, bandRowOf(n)).coerceIn(0f, maxScrollFor(n, w))
                }
            }
            invalidate()
            if (alive) postOnAnimation(this) else finishPinchLayout()
        }
    }

    private var restOx = 0f
    private var oxLast = 0L

    /**
     * 捏合后还剩一根手指在屏上：这段不接管滚动。
     *
     * 抬掉一根手指时剩下那根往往还在滑（收手动作的一部分），
     * 旧代码在这里 [dragging] = true 把滚动直接交给它 —— 手一抖整面墙就跟着上下跑，
     * 看着像"缩放完画面自己滚了一段"。同一次触摸里不再起拖，想滚就抬手重按。
     */
    private var postPinchHold = false

    /** 把落定瞬间那点横向补偿（不到一格）滑回 0，接手松手后的横向位置，避免硬跳 */
    private val oxSettleTick = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val dt = if (oxLast == 0L) 16f else (now - oxLast).toFloat().coerceIn(1f, 40f)
            oxLast = now
            // 指数收敛，约 200ms 收到亚像素
            restOx *= exp(-dt / 70f)
            if (abs(restOx) < 0.5f) {
                restOx = 0f
                oxLast = 0L
                invalidate()
                return
            }
            invalidate()
            postOnAnimation(this)
        }
    }

    /** 落定：清掉交互态，滚动收进整数档布局的合法范围 [0, maxScroll]（越界交给弹簧，不硬拉一下） */
    private fun finishPinchLayout() {
        // 横向：落定那一刻盘面正好铺满，原点必为 0（originX 在盘宽=屏宽时返回 0）
        val carry = pinch.originX(cols, cellFor(cols))
        // 让位偏移**落定后原样留着**，不再"归零 + 起一段强制淡化"把它盖回去。
        // 用户口径：折法变的那一刻最前面几张会让位、内容错位几张是设计本身，不是要修的问题，
        // 不要为它打补丁。所以松手就是松手，墙不再多错一次；相册最前面那几张在下一段手势
        // 起手时由 lockBand 重新按手指落点锁排，自然回到墙上。
        val want = pinch.targetCols.coerceIn(MIN_COLS, MAX_COLS)
        val changed = want != cols
        pinch.finish()
        // 格宽已经收敛到目标档（盘面正好铺满），这时候换盘不会再有任何横移
        if (changed) applyArrangement(want)
        // 内容层：整段手势一直按起手那一盘画，到这一刻（布局真正定下来）才换成新档。
        // 只有"同一格里换了图"的格子做一次同槽交叉淡化，其余格子一点都不淡 ——
        // 淡入淡出因此只在布局完成之后发生，捏的过程中屏幕上永远是实心的。
        // 内容层：方向一确定就已经在手势里换图了（见 updatePinch），这里只兜底
        // "手势中途方向又变了 / 少了一档"的情况 —— 目标档必须等于最终档，不等就对不上了
        if (holdCols > 0) {
            if (fadeFromCols <= 0) fadeFromCols = holdCols
            commitFadeIfDone()
            val from = fadeFromCols
            val to = if (fadeToCols > 0) fadeToCols else from
            if (want != to) {
                if (to != from && fadeT() < 1f) {
                    // 一段淡化正在跑：目标换成最终档，时间轴不动 —— 落定这一下不再重起一段
                    fadeToCols = want
                } else {
                    fadeToCols = want
                    fadeAt = SystemClock.uptimeMillis()
                }
            } else if (fadeT() >= 1f) {
                clearHold()
            }
        } else {
            clearHold()
        }
        settleLast = 0L
        removeCallbacks(settleTick)
        // 静止下界恒为顶部：捏合留下的负偏移不常驻
        restFloor = 0f
        // 横向：接手落定那一刻的补偿量，几百毫秒内滑回 0（不做硬跳）
        restOx = carry
        removeCallbacks(oxSettleTick)
        if (abs(restOx) >= 0.5f) {
            oxLast = 0L
            postOnAnimation(oxSettleTick)
        } else {
            restOx = 0f
        }
        // 手指还在（捏完留一指接着滚）：滚动归手指管，这里再起弹簧会跟手指抢 scrollY；
        // 纵向回弹还在跑时也不能重置弹簧，否则会把它拽回原位
        if (!dragging && !bouncing) {
            val top = maxScroll()
            if (scrollY > top) springScrollTo(top, 0f, omega = 20f)
            else if (scrollY < 0f) springScrollTo(0f, 0f, omega = 20f)
        }
        // 手势彻底结束后，再把挂起的列表放进来
        val queued = pendingPhotos
        if (queued != null) {
            pendingPhotos = null
            // 挂起的列表只可能是刷新/静默重扫（它们都带 keepScroll），别在这儿退回"换文件夹"
            // 那一套（换文件夹会把人送到最底那一行）
            setPhotos(queued, keepScroll = true)
        }
        invalidate()
    }

    /**
     * 调试用：在屏幕中心程序化地做一次"捏合到 [target] 列"，走真实手势同一条代码路径
     * （[beginPinch] → [updatePinch] → [endPinch]），只是格宽由时间曲线驱动而不是双指间距。
     * 只有 debuggable 包能进来（入口在 GalleryActivity 的调试广播里）。
     */
    /**
     * 模拟真实双指：两指间距从 1000px 变到 1000*[ratio]，走 dragSpan 的增益映射。
     * 用来验证"手指位移多一点、网格缩放幅度小一点"。
     */
    fun simulateSpanTo(ratio: Float, durMs: Long) {
        if (photos.isEmpty() || width == 0 || ratio <= 0f) return
        val cx = contentW / 2f
        val cy = viewportH / 2f
        pinchSimTick?.let { removeCallbacks(it) }
        pinchSimTick = null
        if (pinch.settling) interruptPinchSettle()
        pinch.contentW = contentW
        pinchBeginAt = SystemClock.uptimeMillis()
        val span0 = 1000f
        pinch.begin(
            cols = cols, cell = cellFor(cols), scrollY = scrollY,
            cx = cx, cy = cy, span = span0
        )
        pinchTickCol = cols
        lastDrawnRows = cols
        val dur = durMs.coerceAtLeast(1L)
        var last = 0L
        val tick = object : Runnable {
            override fun run() {
                val now = SystemClock.uptimeMillis()
                if (last == 0L) last = now
                val p = ((now - last).toFloat() / dur).coerceIn(0f, 1f)
                val e = 0.5f - 0.5f * cos(p * 3.1415927f)
                pinch.contentW = contentW
                pinch.dragSpan(span0 * lerp(1f, ratio, e), now)
                val n = layoutRows()
                val wantY = pinch.originScrollY(pinch.cellW, bandRowOf(n))
                val cap = maxScrollFor(n, pinch.cellW)
                scrollY = wantY.coerceIn(0f, cap)
                invalidate()
                if (p < 1f) postOnAnimation(this)
                else { pinchSimTick = null; endPinch(true) }
            }
        }
        pinchSimTick = tick
        postOnAnimation(tick)
    }

    /**
     * 调试用：用真实 [MotionEvent] 走一遍"两指张开 → 抬掉一指 → 剩下那指下滑"。
     *
     * 走的就是 [onTouchEvent]，所以能真的验到 ACTION_POINTER_UP 之后那根手指会不会把墙拖走。
     * 只有 debuggable 包能触发（入口在 GalleryActivity 的调试广播里）。
     */
    fun simulateLiftOneFinger(durMs: Long = 1600L) {
        if (photos.isEmpty() || width == 0) return
        if (pinch.settling) interruptPinchSettle()
        val downTime = SystemClock.uptimeMillis()
        val cy = paddingTop + viewportH / 2f
        val cx = paddingLeft + contentW / 2f
        val half0 = contentW * 0.20f
        val half1 = contentW * 0.34f
        fun send(action: Int, idx: Int, pts: List<Pair<Float, Float>>) {
            val props = Array(pts.size) { i ->
                MotionEvent.PointerProperties().apply {
                    id = i
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coords = Array(pts.size) { i ->
                MotionEvent.PointerCoords().apply {
                    x = pts[i].first
                    y = pts[i].second
                    pressure = 1f
                    size = 1f
                }
            }
            val act = if (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_POINTER_DOWN)
                action or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT) else action
            val ev = MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), act, pts.size, props, coords,
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
            )
            onTouchEvent(ev)
            ev.recycle()
        }
        val start = SystemClock.uptimeMillis()
        var last = 0L
        val tick = object : Runnable {
            override fun run() {
                val now = SystemClock.uptimeMillis()
                val p = ((now - start).toFloat() / durMs).coerceIn(0f, 1f)
                when {
                    p < 0.02f -> send(MotionEvent.ACTION_DOWN, 0, listOf(cx - half0 to cy))
                    p < 0.04f -> send(MotionEvent.ACTION_POINTER_DOWN, 1, listOf(cx - half0 to cy, cx + half0 to cy))
                    p < 0.40f -> {
                        val k = (p - 0.04f) / 0.36f
                        val h = half0 + (half1 - half0) * k
                        send(MotionEvent.ACTION_MOVE, 0, listOf(cx - h to cy, cx + h to cy))
                    }
                    p < 0.42f -> {
                        send(MotionEvent.ACTION_POINTER_UP, 1, listOf(cx - half1 to cy, cx + half1 to cy))
                    }
                    p < 0.70f -> {
                        // 指头停在原地：这段时间画面不该动（回弹该走完）
                        if (last == 0L) last = now
                    }
                    else -> {
                        // 单指下滑 400px
                        val k = (p - 0.70f) / 0.30f
                        val y = cy + 400f * k
                        send(MotionEvent.ACTION_MOVE, 0, listOf(cx - half1 to y))
                    }
                }
                invalidate()
                if (p < 1f) postOnAnimation(this)
                else {
                    send(MotionEvent.ACTION_UP, 0, listOf(cx - half1 to cy + 400f))
                }
            }
        }
        postOnAnimation(tick)
    }

    fun simulatePinchTo(
        target: Int, durMs: Long, cellTarget: Float = 0f, cellBack: Float = 0f,
        px: Float = -1f, py: Float = -1f
    ) {
        if (photos.isEmpty() || width == 0) return
        val to = snapCols(if (target > 0) target else cols)
        // 手势中心：默认屏幕正中，传了 px/py 就在那个点捏（验不同点位的跟手性）。
        // 注意这里要和真实触摸一样换成"棋盘坐标"（扣掉 paddingLeft/Top），
        // 否则锚点会整块偏一个 padding，测出来的"漂移"是假的。
        val cx = (if (px >= 0f) px else paddingLeft + contentW / 2f) - paddingLeft
        val cy = (if (py >= 0f) py else paddingTop + viewportH / 2f) - paddingTop
        // 取消上一轮还没跑完的程序化循环；上一次回弹也一并打断（和真实触摸 DOWN 路径一致）
        pinchSimTick?.let { removeCallbacks(it) }
        pinchSimTick = null
        if (pinch.settling) interruptPinchSettle()
        // 和真实按下同一套前置：捏合就是"我上手了"，钉边立刻交还
        stickBottom = false
        stickTop = false
        pinchBeginAt = SystemClock.uptimeMillis()
        pinch.contentW = contentW
        // 和真实手势同一条路：先定横向锚点，再锁"双指那一横排"，整段模拟都按它排序
        pinch.begin(
            cols = cols, cell = cellFor(cols), scrollY = scrollY,
            cx = cx, cy = cy, span = 1f
        )
        lockBand(cy, cols)
        pinchTickCol = cols
        lastDrawnRows = cols
        val from = pinch.cellW
        // cellTarget > 0 时改捏到"某个格宽"而不是整数档：用来验"没捏到位也算换档"
        val toW = if (cellTarget > 0f) cellTarget else pinch.fitCell(to)
        val dur = durMs.coerceAtLeast(1L)
        var last = 0L
        val tick = object : Runnable {
            override fun run() {
                val now = SystemClock.uptimeMillis()
                if (last == 0L) last = now
                val p = ((now - last).toFloat() / dur).coerceIn(0f, 1f)
                // 首尾平滑的位移曲线：模拟手指匀速张开，避免线性起停的顿感
                val e = 0.5f - 0.5f * cos(p * 3.1415927f)
                // cellBack > 0：前半捏到 toW，后半又往回带到 cellBack 才松手（验"过线后回退不撤销"）
                val wNow = if (cellBack > 0f) {
                    if (p < 0.55f) lerp(from, toW, 0.5f - 0.5f * cos((p / 0.55f) * 3.1415927f))
                    else lerp(toW, cellBack, 0.5f - 0.5f * cos(((p - 0.55f) / 0.45f) * 3.1415927f))
                } else lerp(from, toW, e)
                pinch.contentW = contentW
                pinch.dragCell(wNow, now)
                val n = layoutRows()
                val cap = maxScrollFor(n, pinch.cellW)
                scrollY = pinch.originScrollY(pinch.cellW, bandRowOf(n)).coerceIn(0f, cap)
                invalidate()
                if (p < 1f) {
                    postOnAnimation(this)
                } else {
                    pinchSimTick = null
                    endPinch(true)
                }
            }
        }
        pinchSimTick = tick
        postOnAnimation(tick)
    }

    private fun notifyColumns() = onColumnsChanged?.invoke(cols)

}

