package com.heifviewer.ui.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.ViewGroup
import com.heifviewer.ui.FrameLoop
import com.heifviewer.ui.Spring
import com.heifviewer.ui.dp
import com.heifviewer.ui.rubberBand
import com.heifviewer.ui.rubberBandInverse
import kotlin.math.abs

/**
 * 横向翻页层：三页常驻，只维护"第几张 + 位移"。
 *
 * 不接触摸：[ViewerRoot] 把手指位移换算成 [beginDrag] / [drag] / [endDrag]。
 * 翻页吸附用带初速的弹簧，快速轻扫也能顺着速度滑过去，而不是固定时长动画。
 */
class PhotoDeck @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ViewGroup(context, attrs) {

    /**
     * 每画一帧 +1。给压在上面的玻璃壳当"背板变了"的签名：查看器里没有网格的滚动位置可读，
     * 照片一平移/翻页/换档就靠这个数让玻璃重新抓一帧。
     */
    var drawStamp: Long = 0L
        private set

    /**
     * 只在"看这一页停稳"时前进的绘制序号，给叠在上面的玻璃壳当背板签名。
     *
     * 翻页拖动/回弹中照片在动，但玻璃壳压在屏幕上下留白区，背后的底色根本没变；
     * 以前跟着 [drawStamp] 每帧重抓 5~6 份软件背板，主线程每帧多花 3ms 左右。
     * 拖动期间签名冻结，停稳那一帧再前进一次，玻璃只补抓一帧。
     */
    var settledStamp: Long = 0L
        private set

    override fun dispatchDraw(c: Canvas) {
        drawStamp++
        if (c.isHardwareAccelerated && !dragging && abs(shift) < 0.5f) settledStamp = drawStamp
        super.dispatchDraw(c)
    }

    interface Provider {
        fun photoCount(): Int
        fun bindPage(index: Int, surface: PhotoSurface, primary: Boolean)
        fun onPageSettled(index: Int)
        fun onShiftChanged(shiftPx: Float)
        fun requestDetail(surface: PhotoSurface, src: Rect, dstW: Int, dstH: Int, scale: Float)

        /** 补丁长边上限，由外层按屏幕算（查看器里是 detailCap()） */
        fun detailMaxEdge(): Int = 0
    }

    var provider: Provider? = null
        set(value) {
            field = value
            syncPages()
        }

    var index = 0
        private set

    /** 页面整体位移（px）。0 = 当前页居中，-stride = 下一张，+stride = 上一张 */
    var shift = 0f
        private set

    /**
     * 页与页之间的空隙。iOS 相册翻页时两张照片不是贴在一起的，
     * 中间留一条黑缝（约 20pt），翻到一半能看清这是"两张照片"而不是一整张。
     */
    private val pageGap = context.dp(20f)

    /** 相邻两页的中心距 = 屏宽 + 空隙。详情卡的卡片间距必须跟着它走，不能只按屏宽摆 */
    val stride: Float get() = width.toFloat() + pageGap

    private val pages = HashMap<Int, PhotoSurface>()
    private var onlyCurrentVisible = false

    /** 缩略条硬切期间换过页：抬手那一刻补一次 [PhotoProvider.onPageSettled] */
    private var cutNotify = false

    /** 正在被缩略条硬切驱动：此时主图不产生位移，也不允许把 shift 反写回条 */
    private var hardScrub = false

    /** 手指累计的位移（含越界部分），吸附必须从这里算 */
    private var rawShift = 0f

    /**
     * 这一次拖动是不是由 [beginDrag] 起头的。
     *
     * 放大态下翻页层是被"接力"进来的：手指先平移照片，到边之后溢出的那部分才交给
     * 翻页层（[ViewerRoot.panBoth]），这条路径不经过 [beginDrag]。
     * 于是 [rawShift] 可能还停在上一次回弹之前的数值 —— 只要它和 [shift] 差着一段，
     * 接手的第一帧就会把整段差值当成手指位移一次性走完，页面"啪"地跳一段。
     * [drag] 里靠这个标记补一次基准同步，从结构上让"跳变"不成立。
     */
    private var dragging = false

    /**
     * 拖拽中翻页层自己的速度采样（px/s）。
     *
     * 松手判定只能认"页真的走了多少"，不能认手指速度：放大态下手指的位移绝大部分
     * 被照片平移吃掉，最后一帧手指很快、页可能只挪了 8dp，用 vx 判定就会"轻轻一扫就翻页"。
     */
    private var velT = 0L
    private var velS = 0f
    private var velV = 0f
    private var velSeeded = false
    private var settleTarget = 0f
    private var settleDone: (() -> Unit)? = null
    private val spring = Spring(omega = 24f, zeta = 0.88f, posEps = 0.35f, velEps = 16f)
    private val settleLoop = FrameLoop(this) { dt -> stepSettle(dt) }

    private val surfaceHost = object : PhotoSurface.Host {
        override fun requestDetail(surface: PhotoSurface, src: Rect, dstW: Int, dstH: Int, scale: Float) {
            provider?.requestDetail(surface, src, dstW, dstH, scale)
        }

        override fun isCurrentPage(surface: PhotoSurface): Boolean = surface.pageIndex == index

        override fun detailMaxEdge(): Int = provider?.detailMaxEdge() ?: 0
    }

    init {
        clipChildren = true
    }

    // ------------------------------------------------------------------ 对外

    /** 只留当前页的高清补丁，邻居的立即还掉 */
    fun releasePatchesExcept(current: Int) {
        for ((idx, s) in pages) if (idx != current) s.releaseIdlePatch()
    }

    fun setIndex(newIndex: Int, notify: Boolean) {
        if (newIndex == index && pages.isNotEmpty()) {
            shift = 0f
            rawShift = 0f
            applyPositions()
            return
        }
        index = newIndex
        shift = 0f
        rawShift = 0f
        dragging = false
        velSeeded = false
        syncPages()
        applyPositions()
        if (notify) provider?.onPageSettled(index)
    }

    /**
     * 缩略条点选：保留当前页在屏幕上的位置，把页号切到目标页，再用同一套弹簧
     * 把目标页滑进来。以前这里直接 setIndex 硬切，和左右滑翻页完全是两种手感。
     */
    fun jumpTo(newIndex: Int, animate: Boolean = true) {
        val n = provider?.photoCount() ?: 0
        if (newIndex !in 0 until n) return
        if (newIndex == index) {
            snapHome()
            return
        }
        val delta = newIndex - index
        // 跨多张时中间页并不在 pages 里，硬做位移转场会先删掉旧页、新页从屏外滑入，中间露空。
        // 跨一张（相邻）才用同一套弹簧滑动；更远的跳转直接落位（缩略条自身仍平滑滑动）。
        if (!animate || stride <= 0f || abs(delta) != 1) {
            stopSettle()
            hardScrub = false
            setIndex(newIndex, notify = true)
            return
        }
        stopSettle()
        hardScrub = false
        index = newIndex
        // 改 index 后用 shift 抵消当前页的版面坐标，让画面一像素都不跳，再从当前速度 0 滑入目标
        shift += delta * stride
        rawShift = shift
        dragging = false
        velSeeded = false
        syncPages()
        applyPositions()
        provider?.onPageSettled(index)
        startSettle(0f, 0f, null)
    }

    /**
     * 名单本身变了（删掉一张）：索引可能原地不动，但页面绑的是"新的那一张"。
     * setIndex 在索引相同时会早退，所以这里强制重建三页、重新绑定。
     */
    fun refreshList(newIndex: Int) {
        index = newIndex.coerceAtLeast(0)
        shift = 0f
        rawShift = 0f
        dragging = false
        velSeeded = false
        syncPages()
        applyPositions()
    }

    fun currentSurface(): PhotoSurface? = pages[index]

    fun surfaceAt(i: Int): PhotoSurface? = pages[i]

    fun allSurfaces(): Collection<PhotoSurface> = pages.values

    fun rebindAll() {
        for ((i, s) in pages) provider?.bindPage(i, s, i == index)
    }

    val currentZoomed: Boolean get() = currentSurface()?.isZoomed == true

    fun currentPhotoRect(out: RectF): Boolean {
        val s = currentSurface() ?: return false
        s.photoRect(out)
        return true
    }

    fun canGo(dir: Int): Boolean {
        val n = provider?.photoCount() ?: return false
        val t = index + dir
        return t in 0 until n
    }

    fun stopSettle() {
        settleLoop.stop()
        settleDone = null
        // 吸附被打断＝这一轮拖拽结束；下次接手必须先重新对齐基准
        dragging = false
        velSeeded = false
    }

    fun beginDrag() {
        stopSettle()
        hardScrub = false
        dragging = true
        val n = provider?.photoCount() ?: 1
        val st = stride
        val atEdge = (shift > 0f && index <= 0) || (shift < 0f && index >= n - 1)
        rawShift = if (atEdge && st > 0f) rubberBandInverse(shift, st * 0.55f) else shift
        seedVelocity()
    }

    /**
     * 直接设定位移，返回被吃掉的位移（用于把手指的 dx 精确分给图片和翻页）。
     * 首尾两侧用 Apple 橡皮筋，越拉越沉。
     */
    fun dragTo(v: Float): Float {
        val before = shift
        rawShift = v
        shift = limitShift(rawShift)
        applyPositions()
        sampleVelocity()
        return shift - before
    }

    fun drag(dx: Float): Float {
        // 放大态的接力路径（照片平移溢出才交给翻页层）没有 beginDrag 打头，
        // 这里补一次：把 rawShift 对齐到当前 shift，第一帧只走这一帧的手指位移。
        if (!dragging) beginDrag()
        return dragTo(rawShift + dx)
    }

    fun endDrag(vx: Float) {
        val st = stride
        val v = endVelocity(vx)
        dragging = false
        velSeeded = false
        if (st <= 0f) return
        val flickV = 360f * resources.displayMetrics.density // 360dp/s
        val d4 = context.dp(4f)
        // 顺着这次拖拽方向的松手速度；反方向快扫可以把刚过线的位移"拽回去"
        val along = if (shift > 0f) v else -v
        // 对标 iOS：拖过约 44% 屏宽即可翻页；不到 44% 时中等速度顺势轻扫也翻。
        // 只有反方向快速甩回才取消（手停在半路不算）
        val decides = (abs(shift) > st * 0.44f && along > -flickV) ||
                (abs(shift) > d4 && along > flickV)
        var dir = 0
        if (decides && shift > 0f && canGo(-1)) dir = -1
        if (decides && shift < 0f && canGo(1)) dir = 1

        /*
         * 纯速度：画面几乎没被拖动（位移在 4dp 以内），但这一甩够快 —— 也翻一张。
         * 手指刚碰屏就甩出去时，位移往往还没攒起来，只按位移判会让"甩一下"完全没反应。
         */
        if (dir == 0 && abs(shift) <= d4 && abs(vx) > flickV) {
            val d = if (vx < 0f) 1 else -1
            if (canGo(d)) dir = d
        }

        // 判定一出来就把页号推进，别等吸附跑完：连滑的第二下才不用"等一会"。
        if (dir != 0) commitNow(dir)
        startSettle(0f, v, null)
    }

    /**
     * 当场推进一页，画面一像素都不许动。
     *
     * 位置 = (页号 - index) * stride + shift，所以"index 加一、shift 加一个 stride"
     * 算出来的坐标和之前完全一样：只是从"正在滑向下一页"变成"从上一页滑过来"。
     * 好处是判定基准立刻变成新的一张，第二次快滑直接在新页上继续，不必等上一段吸附结束。
     */
    private fun commitNow(dir: Int, notify: Boolean = true) {
        index += dir
        shift += dir * stride
        rawShift = shift
        dragging = false
        velSeeded = false
        syncPages()
        applyPositions()
        for ((i, s) in pages) {
            if (i != index) s.resetToFit()
        }
        if (notify) provider?.onPageSettled(index)
    }

    // ------------------------------------------------------------------ 缩略条拖拽

    /**
     * 把"连续页号"直接落成某一张，供底部缩略条拖动使用。
     *
     * 这里是**硬切**：页号取最近的整数，主图位移恒为 0，跨一张就换一张，中间不留滑动过渡。
     * 以前是 `shift = 零头 × stride`，拖着条横移时照片会跟着一张张滑过去，扫十几张就是连晕；
     * 缩略条本身仍在连续跟手（那是条自己的 pos），只有主图不做动画。
     * 页号一变就 [syncPages]，相邻页跟着换人，画面不会露空。
     * 拖擦过程中的页号变化先攒着，抬手时统一通知一次（[scrubCutEnd]），
     * 免得一次扫十几张、每张都触发一遍元数据/抽屉同步。
     */
    fun scrubCutTo(p: Float) {
        stopSettle()
        val n = provider?.photoCount() ?: return
        if (n <= 0 || stride <= 0f) return
        val t = p.coerceIn(0f, (n - 1).toFloat())
        val want = Math.round(t).coerceIn(0, n - 1)
        if (want != index) {
            index = want
            syncPages()
            cutNotify = true
        }
        if (shift != 0f || rawShift != 0f) {
            shift = 0f
            rawShift = 0f
        }
        hardScrub = true
        applyPositions(notifyShift = false)
    }

    /** 缩略条松手：已经硬切到位，不再吸附、不再补一页，只把攒下的那次通知发出去 */
    fun scrubCutEnd() {
        stopSettle()
        shift = 0f
        rawShift = 0f
        dragging = false
        velSeeded = false
        hardScrub = false
        applyPositions()
        if (cutNotify) {
            cutNotify = false
            provider?.onPageSettled(index)
        }
    }

    /** 松手后立刻回到当前页（手势被取消时用） */
    fun settleBack() {
        dragging = false
        velSeeded = false
        startSettle(0f, 0f, null)
    }

    /** 直接把整层钉在当前页，用于双指落下前清理半翻页状态 */
    fun snapHome() {
        stopSettle()
        hardScrub = false
        shift = 0f
        rawShift = 0f
        dragging = false
        velSeeded = false
        applyPositions()
    }

    fun pageBy(dir: Int, animate: Boolean = true) {
        if (dir == 0 || !canGo(dir)) return
        commitNow(dir)
        if (animate) startSettle(0f, 0f, null)
    }

    /** 打开 / 退出转场时只画当前页，避免缩放时邻页从边上露出来 */
    fun setOnlyCurrentVisible(only: Boolean) {
        onlyCurrentVisible = only
        applyAlphas()
    }

    // ------------------------------------------------------------------ 吸附

    private fun startSettle(target: Float, v0: Float, done: (() -> Unit)?) {
        stopSettle()
        if (abs(target - shift) < 0.35f) {
            shift = target
            rawShift = target
            applyPositions()
            done?.invoke()
            return
        }
        settleTarget = target
        settleDone = done
        spring.reset(shift, v0, target)
        settleLoop.start()
    }

    private fun stepSettle(dtMs: Float): Boolean {
        val alive = spring.step(dtMs)
        shift = spring.value
        // 回弹途中 rawShift 必须跟着走：手指半路落下接着拖时，两者一旦差着一段，
        // 接手的第一帧就会把差值一次性补上（页面"啪"地跳一段）。
        rawShift = shift
        applyPositions()
        if (!alive) {
            shift = settleTarget
            rawShift = settleTarget
            applyPositions()
            val done = settleDone
            settleDone = null
            done?.invoke()
        }
        return alive
    }

    // ------------------------------------------------------------------ 速度

    private fun seedVelocity() {
        velT = SystemClock.uptimeMillis()
        velS = shift
        velV = 0f
        velSeeded = true
    }

    /**
     * 采一帧翻页层自身的速度。同一帧里的历史点时间戳相同（dt≈0），跳过就行，
     * 下一帧的 dt 会把这段位移一起算进去。
     */
    private fun sampleVelocity() {
        if (!velSeeded) {
            seedVelocity()
            return
        }
        val now = SystemClock.uptimeMillis()
        val dt = now - velT
        if (dt < 4L) return
        val inst = (shift - velS) * 1000f / dt
        // 一阶低通：单帧抖动不至于把"慢慢拖"判成快扫
        velV = if (dt < 40L) velV * 0.45f + inst * 0.55f else inst
        velT = now
        velS = shift
    }

    /** 松手瞬间翻页层的速度；手指已经停住（>90ms 没有新样本）按 0 算 */
    private fun endVelocity(fallback: Float): Float {
        if (!velSeeded) return fallback
        if (SystemClock.uptimeMillis() - velT > 90L) return 0f
        return velV
    }

    // ------------------------------------------------------------------ 页面管理

    private fun syncPages() {
        val count = provider?.photoCount() ?: 0
        if (count == 0) {
            for (s in pages.values) removeView(s)
            pages.clear()
            return
        }
        val want = (index - 1)..(index + 1)
        val it = pages.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key !in want || e.key !in 0 until count) {
                removeView(e.value)
                it.remove()
            }
        }
        for (i in want) {
            if (i < 0 || i >= count) continue
            if (pages.containsKey(i)) continue
            val s = PhotoSurface(context)
            s.pageIndex = i
            s.host = surfaceHost
            pages[i] = s
            addView(s)
            provider?.bindPage(i, s, i == index)
        }
        requestLayout()
        applyPositions()
    }

    private fun applyPositions(notifyShift: Boolean = true) {
        val st = stride
        for ((i, s) in pages) {
            s.translationX = (i - index) * st + shift
        }
        applyAlphas()
        // 硬切拖缩略条时**不能**回写 onShiftChanged：那条链会把 strip.pos 按 index 重设，
        // 手指这一帧推进的零头下一帧就被抹掉，条永远推不动（会看到 pos 在 index 上下抖）。
        if (notifyShift && !hardScrub) provider?.onShiftChanged(shift)
    }

    private fun applyAlphas() {
        for ((i, s) in pages) {
            val want = if (!onlyCurrentVisible || i == index) 1f else 0f
            if (s.alpha != want) s.alpha = want
        }
    }

    private fun limitShift(v: Float): Float {
        val n = provider?.photoCount() ?: 1
        val st = stride
        if (st <= 0f) return 0f
        return when {
            v > 0f && index <= 0 -> rubberBand(v, st * 0.55f)
            v < 0f && index >= n - 1 -> rubberBand(v, st * 0.55f)
            else -> v.coerceIn(-st, st)
        }
    }

    // ------------------------------------------------------------------ 布局

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        for (i in 0 until childCount) {
            getChildAt(i).measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
            )
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            getChildAt(i).layout(0, 0, r - l, b - t)
        }
        applyPositions()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 只有真换了视口才重置翻页：宽度变了（旋转 / 分屏 / 折叠展开），
        // 或者高度变了 20% 以上（分屏拖分隔条）。
        // 系统栏显隐只动高度的百分之几，翻到一半的页不该被打断。
        val dw = abs(w - oldw)
        val dh = abs(h - oldh)
        val real = oldw > 0 && (dw > maxOf(1f, oldw * 0.01f) || dh > oldh * 0.20f)
        if (real) {
            shift = 0f
            rawShift = 0f
            dragging = false
            velSeeded = false
            stopSettle()
        }
        applyPositions()
    }
}
