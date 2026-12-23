package com.heifviewer.ui.viewer

import com.heifviewer.ui.ButtonKind
import com.heifviewer.ui.Chip
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.OverScroller
import android.widget.TextView
import android.widget.Toast
import com.heifviewer.R
import com.heifviewer.ui.FrameLoop
import com.heifviewer.ui.Material
import com.heifviewer.ui.Palette
import com.heifviewer.ui.Press
import com.heifviewer.ui.Theme
import com.heifviewer.ui.Spring
import com.heifviewer.ui.dp
import com.heifviewer.ui.dpi
import com.heifviewer.ui.rubberBand
import com.heifviewer.ui.rubberBandInverse
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 单行自动滚动文字：文字宽度超过可用宽度时才启动，左移到底停顿后从头循环；
 * 未超出时就是普通左对齐单行，不占帧不做动画。只在详情卡可见时才跑。
 */
private class MarqueeTextView(context: Context) : TextView(context) {
    private var overflowPx = 0f
    private var offsetPx = 0f
    private var active = false
    private var running = false
    private var cycleStart = 0L
    private val gapPx = context.dp(56f)
    private val speedPxPerSec = context.dp(60f).coerceAtLeast(36f)
    private val startPauseMs = 650L
    private val endPauseMs = 900L

    private val ticker = object : Runnable {
        override fun run() {
            if (!canRun()) {
                running = false
                return
            }
            val dist = overflowPx
            val scrollMs = max(500L, (dist / speedPxPerSec * 1000f).toLong())
            val cycle = startPauseMs + scrollMs + endPauseMs
            val t = (SystemClock.uptimeMillis() - cycleStart) % cycle
            offsetPx = when {
                t < startPauseMs -> 0f
                t < startPauseMs + scrollMs -> dist * ((t - startPauseMs).toFloat() / scrollMs)
                else -> dist
            }
            val tx = offsetPx.roundToInt()
            if (scrollX != tx) scrollTo(tx, 0)
            postOnAnimation(this)
        }
    }

    init {
        isSingleLine = true
        setHorizontallyScrolling(true)
        ellipsize = null
    }

    fun setMarqueeActive(on: Boolean) {
        if (active == on) return
        active = on
        if (on) restart() else stop()
    }

    private fun canRun(): Boolean =
        active && overflowPx > 0.5f && isAttachedToWindow && windowVisibility == VISIBLE && isShown

    private fun stop() {
        removeCallbacks(ticker)
        running = false
        if (offsetPx != 0f) {
            offsetPx = 0f
            if (scrollX != 0) scrollTo(0, 0)
        }
    }

    private fun restart() {
        removeCallbacks(ticker)
        offsetPx = 0f
        if (scrollX != 0) scrollTo(0, 0)
        cycleStart = SystemClock.uptimeMillis()
        running = canRun()
        if (running) postOnAnimation(ticker)
    }

    private fun recalc() {
        val l = layout
        val lineW = if (l != null && l.lineCount > 0) l.getLineWidth(0) else 0f
        val avail = (width - compoundPaddingLeft - compoundPaddingRight).coerceAtLeast(0).toFloat()
        val ov = max(0f, lineW - avail)
        if (abs(ov - overflowPx) > 0.5f) {
            overflowPx = ov
            if (canRun()) restart() else stop()
        } else if (ov <= 0.5f && offsetPx != 0f) {
            stop()
        } else if (active && canRun() && !running) {
            restart()
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        recalc()
    }

    override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        overflowPx = 0f
        offsetPx = 0f
        post { recalc() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { recalc() }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        running = false
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            if (active) post { recalc() }
        } else {
            stop()
        }
    }

}

/**
 * 底部详情卡：三档（收起 / 半开 / 全开），三张卡横排，跟着照片一起横移。
 *
 * 竖滑"到底归谁"这套逻辑全部收在本类内部，外部只喂三件事：
 * [beginVertical] → [dragVertical]（每帧） → [endVertical]。
 *
 * **唯一规则：内容优先，越过边界才轮到抽屉。**
 *
 *     每一帧 dz
 *       ├─ 内容还能往这个方向滚 → 内容吃满整段 dz（不足 1px 的残量攒到下一帧）
 *       └─ 吃不下 → 剩多少给抽屉多少，再按"抽屉这个方向还能不能动"决定跟手或停住
 *
 * 于是下面这些行为都不需要单独写判断，是规则的自然结果：
 *
 *   - 正文滚到一半 → 只有正文动，卡片纹丝不动；
 *   - 正文滚到底继续上滑 → 抽屉已经贴在全开，这个方向"不能动"，于是谁都不动
 *     （不会橡皮筋弹一下，也不会把卡片拖走）；
 *   - 正文在顶继续下滑 → 抽屉接手往下收，收到 0 就是关卡片；
 *   - 卡片停在半开、正文又在顶、手指往上 → 抽屉接手推回全开，
 *     否则半开档是个死区：怎么推都推不上去。
 *
 * 起手不再做任何方向判定。手指刚落下那 2px 往哪边抖一下，都不能决定整段手势
 * 的归属——那是上一版"正文滚不动"的根因。
 */
class DetailSheet @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        /** iOS 蓝：收藏是这张卡上唯一一个有情绪的颜色（取调色板强调色） */
        val FAV_ACCENT: Int get() = Theme.palette.accent
    }

    /** 起手落点：把手/标题区只拖抽屉，正文区内容优先 */
    enum class Target { DRAWER, CONTENT }

    /** 这次竖滑此刻在动谁 */
    private enum class Phase { IDLE, DRAWER, CONTENT }

    inner class Card(val slot: Int) {
        val root: LinearLayout
        val title: TextView
        val subtitle: TextView
        /** 文件地址右侧的小按钮：点击用系统文件管理器打开所在位置 */
        val openDir: android.widget.ImageButton
        /** 卡片右上角的爱心：收藏入口之一（另一个是查看器底部常驻的那颗） */
        val fav: android.widget.ImageButton
        val scroll: ScrollView
        val content: LinearLayout
        /** 元数据还没回来时占位用的骨架，形状照着正文排 */
        val skeleton: LinearLayout
        var sig: String = ""
        var boundIndex: Int = -1
        private var pulse: android.animation.ValueAnimator? = null

        init {
            root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = context.dp(Material.RADIUS_SHEET)
                    setColor(Palette.CARD)
                    // 浅色主题下画布是纯白，白卡片会"融"进背景：
                    // 一圈发丝边 + 一点投影，才看得出这是一张浮在上面的卡
                    setStroke(context.dpi(0.7f).coerceAtLeast(1), Palette.HAIRLINE)
                }
                elevation = context.dp(18f)
                clipToOutline = true
            }
            val grabber = View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = context.dp(2.5f)
                    setColor(Theme.palette.grabber)
                }
                layoutParams = LinearLayout.LayoutParams(context.dpi(40f), context.dpi(5f)).also {
                    it.gravity = Gravity.CENTER_HORIZONTAL
                    it.topMargin = context.dpi(10f)
                }
            }
            title = MarqueeTextView(context).apply {
                setTextColor(Palette.TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTypeface(typeface, Typeface.BOLD)
                // 固定单行：标题从"文件名"换成"日期"时高度不能变，
                // 否则元数据晚到的那一下，整张卡的内容会跟着上下跳一格
                maxLines = 1
                minLines = 1
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            subtitle = MarqueeTextView(context).apply {
                setTextColor(Palette.TEXT_DIM)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 1
                // 空着也要占一行：副标题从无到有那一下，正文不能整体往下挪
                minLines = 1
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            openDir = android.widget.ImageButton(context).apply {
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setPadding(context.dpi(6f), context.dpi(6f), context.dpi(6f), context.dpi(6f))
                setImageResource(R.drawable.ic_folder_sf)
                setColorFilter(Theme.palette.icon, android.graphics.PorterDuff.Mode.SRC_IN)
                background = Chip.glass(context, 13f)
                layoutParams = LinearLayout.LayoutParams(context.dpi(26f), context.dpi(26f)).also {
                    it.gravity = Gravity.CENTER_VERTICAL
                    it.rightMargin = context.dpi(8f)
                }
                contentDescription = "打开所在位置"
            }
            // 26dp 内联小圆钮：按紧凑芯片档 1.06，放大后四周仍留在正文内边距里
            Press.attach(openDir, ButtonKind.CHIP)
            val subRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).also {
                    it.topMargin = context.dpi(6f)
                }
                addView(openDir)
                addView(subtitle)
            }
            content = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dpi(18f), 0, context.dpi(18f), context.dpi(26f))
            }
            // 滚动条只能通过 XML 属性给出（setScrollbarThumbVertical 不是公开 API），
            // 所以这一个 ScrollView 从布局里拿。胶囊的圆角、宽度、离边距离都在
            // res/layout/sheet_scroll.xml + res/drawable/sheet_scroll_thumb.xml 里，
            // 系统默认那条 thumb 是 9-patch，圆角只有 1-2px，在 3x 屏上就是一根方头矩形。
            scroll = LayoutInflater.from(context)
                .inflate(R.layout.sheet_scroll, root, false) as ScrollView
            scroll.isFillViewport = false
            scroll.addView(content, FrameLayout.LayoutParams(-1, -2))
            scroll.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).also {
                it.topMargin = context.dpi(12f)
            }
            // 标题区：左边日期 + 机型，右边一颗爱心。中间那两个 blank margin 都在这一行里，
            // 所以爱心的位置不跟着标题长短变 —— 卡片横移时它是一块"固定装饰"
            // 36dp 圆底 + 20dp 描线图标：外面那圈圆是"按钮"的来源，
            // 和查看器底部那颗爱心用同一套中性底/描边（trackFill + trackRim），
            // 所以两处的爱心看起来是同一类控件。
            // 右边距 18dp 与正文表格左右各 18dp 的 padding 对齐 —— 一颗圆的右边缘
            // 压在同一条竖线上，卡片右侧才是"一条线"下去，而不是圆比表格多凸出来一截。
            fav = android.widget.ImageButton(context).apply {
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                // 内边距 8 → 7：同一颗 36dp 圆底，爱心从 20 长到 22
                setPadding(context.dpi(7f), context.dpi(7f), context.dpi(7f), context.dpi(7f))
                layoutParams = LinearLayout.LayoutParams(context.dpi(36f), context.dpi(36f)).also {
                    it.gravity = Gravity.CENTER_VERTICAL
                    it.leftMargin = context.dpi(4f)
                    it.rightMargin = context.dpi(18f)
                }
                contentDescription = "收藏"
            }
            Press.attach(fav, ButtonKind.SMALL)
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also {
                    it.leftMargin = context.dpi(22f)
                }
                addView(title)
                addView(subRow)
            }
            val head = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).also {
                    it.topMargin = context.dpi(14f)
                    it.bottomMargin = context.dpi(2f)
                }
                addView(texts)
                addView(fav)
            }
            root.addView(grabber)
            root.addView(head)
            root.addView(scroll)

            // 骨架：两组"小标题 + 三行"，和真实正文的节奏一致，回来时不会突然变样
            skeleton = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = GONE
                setPadding(context.dpi(18f), context.dpi(16f), context.dpi(18f), context.dpi(26f))
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).also {
                    it.topMargin = context.dpi(12f)
                }
            }
            for (g in 0 until 2) {
                skeleton.addView(bone(context.dpi(64f), context.dpi(11f), if (g == 0) 0f else 24f))
                for (r in 0 until 3) skeleton.addView(bone(-1, context.dpi(13f), 12f))
            }
            root.addView(skeleton)
            addView(root)
            setFav(false)
        }

        /** 一根骨条：圆角矩形，颜色走主题的半透明填充 */
        private fun bone(w: Int, h: Int, topDp: Float): View = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = context.dp(6f)
                setColor(Palette.PILL_FILL)
            }
            layoutParams = LinearLayout.LayoutParams(w, h).also {
                it.topMargin = context.dpi(topDp)
            }
        }

        /** 这张现在收没收藏：换图标 + 换颜色 + 换圆底，形状不变 */
        fun setFav(on: Boolean) {
            fav.setImageResource(
                if (on) com.heifviewer.R.drawable.ic_heart_fill_sf
                else com.heifviewer.R.drawable.ic_heart_sf
            )
            // 和查看器底部那颗爱心同一个图标色（Theme.palette.icon），
            // 两处看起来才是同一个控件，而不是"一个详设、一个另画"
            fav.setColorFilter(
                if (on) FAV_ACCENT else Theme.palette.icon,
                android.graphics.PorterDuff.Mode.SRC_IN
            )
            fav.contentDescription = if (on) "取消收藏" else "收藏"
            applyFavSkin(on)
        }

        /**
         * 爱心外面那一圈圆。未收藏是中性底（浅色黑 7% / 深色白 9%）+ 半像素描边，
         * 收藏后整圈染成淡蓝、芯子变实心蓝 —— 状态是"整颗按钮"在变，不是只换图标。
         */
        private fun applyFavSkin(on: Boolean) {
            // 和查看器底部那颗爱心同一颗壳（Chip.glass，36dp → 18dp 正圆）；
            // 收藏后只把颜色换成强调蓝，壳的厚度/内衬照样在
            fav.background = if (on) Chip.glass(context, 18f, accent = Theme.palette.accent)
            else Chip.glass(context, 18f)
        }

        /**
         * 载入中：正文让位给骨架，并做一次缓慢呼吸。
         * 呼吸只跑几个来回就停在常亮 —— 元数据万一取不到（损坏文件），
         * 也不能让一个动画永远占着帧。
         */
        /** 回收站里预览时不让人收藏一张已经删掉的照片 */
        fun setFavVisible(v: Boolean) {
            fav.visibility = if (v) View.VISIBLE else View.GONE
        }

        fun setMarqueeActive(on: Boolean) {
            (title as? MarqueeTextView)?.setMarqueeActive(on)
            (subtitle as? MarqueeTextView)?.setMarqueeActive(on)
        }

        fun setLoading(loading: Boolean) {
            if (loading) {
                if (skeleton.visibility == VISIBLE) return
                skeleton.visibility = VISIBLE
                scroll.visibility = GONE
                pulse?.cancel()
                skeleton.alpha = 1f
                val a = android.animation.ValueAnimator.ofFloat(0.42f, 1f)
                a.duration = 760
                a.repeatCount = 6
                a.repeatMode = android.animation.ValueAnimator.REVERSE
                a.addUpdateListener { skeleton.alpha = it.animatedValue as Float }
                a.start()
                pulse = a
            } else {
                if (skeleton.visibility != VISIBLE) return
                pulse?.cancel()
                pulse = null
                skeleton.alpha = 1f
                skeleton.visibility = GONE
                scroll.visibility = VISIBLE
            }
        }
    }

    val cards: List<Card> = listOf(Card(-1), Card(0), Card(1))
    val current: Card get() = cards[1]

    /**
     * 这一点（屏幕坐标）是不是落在某张卡的爱心上。
     *
     * 抽屉是靠 translationY 挪的，卡片又是手动 layout 的，自己算坐标很容易差一截；
     * 直接问系统"这个 View 在屏幕上的矩形"最稳（getLocationOnScreen 会把所有祖先的
     * translation / scroll 一起算进去）。
     *
     * 为什么需要：ViewerRoot 默认把所有触摸都收走用来做翻页/下拉退场，
     * 不在它上面放行，卡片上的收藏按钮永远点不到。
     */
    /** 整张卡上的爱心一起藏/显（回收站预览时关掉） */
    var favVisible = true
        set(value) {
            field = value
            cards.forEach { it.setFavVisible(value) }
        }

    fun favHit(screenX: Float, screenY: Float): Boolean {
        if (offset <= 1f || !favVisible) return false
        val p = IntArray(2)
        for (c in cards) {
            if (c.fav.width <= 0 || c.root.visibility != View.VISIBLE) continue
            if (c.fav.visibility != View.VISIBLE) continue
            c.fav.getLocationOnScreen(p)
            if (screenX >= p[0] && screenX <= p[0] + c.fav.width &&
                screenY >= p[1] && screenY <= p[1] + c.fav.height
            ) return true
        }
        return false
    }

    /** 文件地址右侧那颗小图标：落在上面就放行给子 View 接 click */
    fun pathHit(screenX: Float, screenY: Float): Boolean {
        if (offset <= 1f) return false
        val p = IntArray(2)
        for (c in cards) {
            if (c.openDir.width <= 0 || c.root.visibility != View.VISIBLE) continue
            if (c.openDir.visibility != View.VISIBLE || !c.openDir.isEnabled) continue
            c.openDir.getLocationOnScreen(p)
            if (screenX >= p[0] && screenX <= p[0] + c.openDir.width &&
                screenY >= p[1] && screenY <= p[1] + c.openDir.height
            ) return true
        }
        return false
    }

    private fun hits(v: View, sx: Float, sy: Float): Boolean {
        if (v.width <= 0 || v.height <= 0 || v.visibility != View.VISIBLE) return false
        val p = IntArray(2)
        v.getLocationOnScreen(p)
        return sx >= p[0] && sx <= p[0] + v.width && sy >= p[1] && sy <= p[1] + v.height
    }

    /** 长按点是否落在文件名/地址文字上（ViewerRoot 用来决定要不要起长按计时） */
    fun hasCopyTextAt(sx: Float, sy: Float): Boolean {
        if (offset <= 1f) return false
        for (c in cards) {
            if (c.root.visibility != View.VISIBLE) continue
            if (hits(c.title, sx, sy) || hits(c.subtitle, sx, sy)) return true
        }
        return false
    }

    /** 长按文件名/地址：复制完整文本并给一次轻震动 + 提示 */
    fun copyTextAt(sx: Float, sy: Float): Boolean {
        if (offset <= 1f) return false
        for (c in cards) {
            if (c.root.visibility != View.VISIBLE) continue
            val label: String
            val value: String
            when {
                hits(c.title, sx, sy) -> {
                    label = "文件名"
                    value = c.title.text?.toString().orEmpty()
                }
                hits(c.subtitle, sx, sy) -> {
                    label = "地址"
                    value = c.subtitle.text?.toString().orEmpty()
                }
                else -> continue
            }
            if (value.isEmpty()) return false
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            runCatching { cm.setPrimaryClip(ClipData.newPlainText(label, value)) }
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            // 所有系统都给明确提示：部分 ROM 的剪贴板浮层会被关掉，只震动会让人以为没复制成功
            Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
            return true
        }
        return false
    }

    /** 外部注册：点地址旁的小图标时回调当前这张的 uri */
    var onReveal: ((android.net.Uri) -> Unit)? = null

    // ------------------------------------------------------------------ 几何

    /** 抽屉位移每帧回调：外面靠它把底部缩略条收起来/放回来 */
    var onOffsetChanged: (() -> Unit)? = null

    /** 正文惯性滚动仍活跃时每帧回调：让查看器持续维持高刷新率投票 */
    var onMotionActive: (() -> Unit)? = null

    var fullPx = 0f
        private set
    var peekPx = 0f
        private set
    var offset = 0f
        private set

    private var shiftPx = 0f
    /**
     * 卡片间距。必须等于 PhotoDeck 的 stride（屏宽 + 页间隙），
     * 不能只用本 View 的宽度：照片按 stride 走、卡片按屏宽摆，差的就是那条缝，
     * 翻页落位那一下卡片会横着跳过去。
     */
    private var stridePx = 0f
    private val inset = context.dp(12f)

    /** 导航栏高度：edge-to-edge 后卡片要让开，否则底部一行字被导航条盖住 */
    private var bottomInsetPx = 0

    fun setBottomInset(px: Int) {
        if (px == bottomInsetPx) return
        bottomInsetPx = px
        requestLayout()
    }

    // ------------------------------------------------------------------ 状态

    /** 手指累计的目标高度。橡皮筋必须从它算，不能对已经压过的值反复压 */
    private var rawOffset = 0f

    /** 这段竖滑里抽屉动过没有（决定松手后该吸附还是该给正文甩惯性） */
    private var drawerMoved = false

    /** 正文滚动的亚像素残量：手指慢慢滑时，每帧不足 1px 的部分攒起来 */
    private var residual = 0f

    private var phase = Phase.IDLE
    private var settleTarget = 0f

    /** 从低档拉到全开时才把正文滚回顶部；在全开档内侧滑一下不能重置用户滚到的位置 */
    private var resetScrollOnSettle = false

    private val bandDim: Float get() = max(1f, fullPx * 0.6f)

    /** 全开之后还能往上拉出多少（渐近上限）：0.075×full ≈ 151px @2520 */
    private val stretchCap: Float get() = max(1f, fullPx * 0.075f)

    /**
     * 已经贴底还要继续上滑的阻尼：起手 1:1 跟手，越往上越紧，最多拉出 [stretchCap]。
     * 用 exp 饱和而不是线性衰减——线性在手指快拉时仍会跑很远，exp 到后段基本不动。
     */
    private fun stretchOf(over: Float): Float =
        stretchCap * (1f - exp(-over / stretchCap))

    /** [stretchOf] 的反函数：把压过的 offset 还原成手指累计的目标高度 */
    private fun stretchInverse(d: Float): Float {
        val cap = stretchCap
        val x = (d / cap).coerceIn(0f, 0.995f)
        return -cap * ln(1f - x)
    }
    // 吸附弹簧：ω18/ζ0.88 ≈ 510ms 收干净、95% 在 224ms，
    // 过冲约 0.3%（1000px 行程 ≈ 3px）——快而不飘，尾部够长才显得"贵"。
    // 原来的 ω24 只有 313ms，观感就是"啪"一下到位，太急。
    private val spring = Spring(omega = 18f, zeta = 0.88f, posEps = 0.4f, velEps = 20f)
    private val settleLoop = FrameLoop(this) { dt -> stepSettle(dt) }

    // 正文自己的惯性滚动：不复用 ScrollView.fling —— 它由子 View 内部状态驱动，
    // 我们这里整条手势被 ViewerRoot 接管，自己驱动 OverScroller 更可控，也能在
    // 松手/再按下时精确中断，不会出现"抬手就停、要一直拖着走"的费劲感。
    private val contentScroller = OverScroller(context)
    private val contentLoop = FrameLoop(this) { stepContentFling() }

    init {
        // 始终 VISIBLE：收起靠 translationY 挪到屏幕外，布局一直有效
        translationY = fullPx
    }

    fun configure(full: Float, peek: Float) {
        fullPx = full
        peekPx = peek
        if (offset > fullPx) offset = fullPx
        rawOffset = offset
        translationY = fullPx - offset
        requestLayout()
    }

    fun card(slot: Int): Card = cards[slot + 1]

    val top: Float get() = y
    val isClosed: Boolean get() = offset <= 0.5f
    val isFullyOpen: Boolean get() = fullPx > 0 && offset >= fullPx - 1f

    /** 是否停在一个稳定档位（0 / peek / full）；被打断的吸附要重新归位 */
    fun isAtDetent(): Boolean =
        abs(offset) < 1f || abs(offset - peekPx) < 1f || abs(offset - fullPx) < 1f

    fun coversY(ty: Float): Boolean = ty >= y

    /** 手指是否落在把手/标题区（这以上只拖抽屉，不滚正文） */
    fun isHeaderY(ty: Float): Boolean = ty < y + current.scroll.top

    /** 起手落点决定这个方向：把手 → 抽屉，正文 → 内容优先 */
    fun targetAt(ty: Float): Target = if (isHeaderY(ty)) Target.DRAWER else Target.CONTENT

    fun setShift(px: Float) {
        if (abs(px - shiftPx) < 0.01f) return
        shiftPx = px
        // 抽屉关着时三张卡都在屏幕外，位置等真正拉开前再补（applyOffset 里补一次）。
        // 打开状态横移不再每帧对 3 张卡 layout()：卡片只排一次，横移交给 translationX，
        // 既不影响 getLocationOnScreen 命中，也避免了翻页时每帧刷新整棵布局。
        if (!isClosed) applyCardShift()
    }

    /** 由查看器把 PhotoDeck 的页间距喂进来；变了才重排 */
    fun setStride(px: Float) {
        if (px <= 0f || abs(px - stridePx) < 0.01f) return
        stridePx = px
        layoutCards()
    }

    // ------------------------------------------------------------------ 竖滑：唯一入口

    /** 手指按下、越过 slop：把状态归零，准备接这一整段竖滑 */
    fun beginVertical(target: Target) {
        stopSnap()
        stopContentScroll()
        residual = 0f
        drawerMoved = false
        phase = if (target == Target.DRAWER) Phase.DRAWER else Phase.CONTENT
        rawOffset = when {
            offset < 0f -> rubberBandInverse(offset, bandDim)
            offset > fullPx -> fullPx + stretchInverse(offset - fullPx)
            else -> offset
        }
    }

    /**
     * 每一帧的竖向位移（手指坐标，上滑为负）。
     *
     * 这是整个抽屉的核心：**内容先吃满，剩下的才交给抽屉**。
     */
    fun dragVertical(dz: Float) {
        if (dz == 0f) return
        if (phase == Phase.IDLE) phase = Phase.CONTENT

        if (phase == Phase.DRAWER) {
            // 全开后从把手/标题区往上滑：正文优先，让用户随手一滑就能往下看，
            // 而不是只能拉出 7.5% 的橡皮筋。往下滑仍保持"拖抽屉收起"。
            if (dz < 0f && isFullyOpen) {
                phase = Phase.CONTENT
                val used = scrollContent(dz)
                val left = dz - used
                if (abs(left) > 0.01f) dragDrawer(left)
                return
            }
            dragDrawer(dz)
            return
        }

        // 没全开之前，竖滑只属于抽屉：拖动把卡片推到全开，正文一动不动。
        // 半开档只有 42% 高，正文可视区就一条窄缝，这时候让它跟着滚，
        // 用户会觉得"卡片还没拉起来，字先跑了"——iOS 的 medium detent 也是先展开再滚。
        // 只有当卡片到了全开，正文才接管（见下面"内容优先"）。
        if (offset < fullPx - 0.5f) {
            val need = fullPx - rawOffset          // 还差多少到全开
            if (-dz > need) {
                // 一帧就推过头：这一帧精确停在全开，多出来的立刻转给正文，
                // 卡片既不会冲过全开再回弹，交接也没有一帧断档
                dragDrawer(-need)
                val rest = dz + need
                val used = scrollContent(rest)
                val left = rest - used
                if (abs(left) > 0.01f) dragDrawer(left)
                return
            }
            dragDrawer(dz)
            return
        }

        // 已经被拉过全开（到底继续上滑拉出来的那段）：往回拉先把超量还完，再轮到正文。
        // 否则卡片会一直悬在半空、手指却在滚正文，松手才突然弹回去。
        if (offset > fullPx) {
            dragDrawer(dz)
            return
        }

        val used = scrollContent(dz)
        val left = dz - used
        if (abs(left) > 0.01f) dragDrawer(left)
    }

    /**
     * 松手。[vy] 是手指竖直速度（往下为正）。
     *
     * 这段手势最后一帧如果交给了抽屉，就按位置 + 速度吸附到最近档；
     * 否则把速度交给正文做惯性滑动——和 iOS 里"内容还在自己滚，卡片不动"一致。
     */
    fun endVertical(vy: Float) {
        val p = phase
        phase = Phase.IDLE
        // 正文手势、或这一下刚好把抽屉推到全开并继续往上带：都交给正文惯性，
        // 不再在抬手那一下突然刹住让用户重新划一次。
        if (p == Phase.CONTENT && isAtDetent() && (!drawerMoved || (isFullyOpen && vy < 0f))) {
            flingContent(vy)
        } else {
            release(vy)
        }
    }

    /** 手势被系统打断：停住惯性，抽屉不留在半截 */
    fun cancelVertical() {
        phase = Phase.IDLE
        stopContentScroll()
        if (!isAtDetent()) release(0f)
    }

    // ------------------------------------------------------------------ 抽屉

    /** [dz] 是手指位移：上滑为负 → 卡片往上开（offset 变大） */
    private fun dragDrawer(dz: Float) {
        // 收到 0 就到底了，别再往下拽（卡片那时已经在屏幕外）
        if (dz > 0f && offset <= 0f) return
        // 往上不硬停：全开之后继续上滑走 stretchOf 的阻尼，松手回弹
        rawOffset -= dz
        drawerMoved = true
        applyOffset(rawOffset)
    }

    fun setOffset(v: Float) {
        rawOffset = v
        applyOffset(v)
    }

    private var marqueeActive = false

    private fun updateMarquee() {
        val on = offset > 2f
        if (on == marqueeActive) return
        marqueeActive = on
        cards.forEach { it.setMarqueeActive(on) }
    }

    private fun applyOffset(v: Float) {
        val wasClosed = isClosed
        offset = when {
            v < 0f -> -rubberBand(-v, bandDim)
            v > fullPx -> fullPx + stretchOf(v - fullPx)
            else -> v
        }
        translationY = fullPx - offset
        if (wasClosed && offset > 0.5f) layoutCards()
        updateMarquee()
        invalidate()
        onOffsetChanged?.invoke()
    }

    fun openPeek() = snapTo(peekPx)
    fun openFull() = snapTo(fullPx)
    fun close() = snapTo(0f)

    fun stopSnap() {
        settleLoop.stop()
    }

    /**
     * 吸附到某一档。[v0] 是 offset 方向上的初速（手指速度取反），
     * 所以快速甩一下会顺着惯性越过一档，而不是固定 200ms 动画。
     */
    fun snapTo(target: Float, v0: Float = 0f) {
        stopSnap()
        val to = target.coerceIn(0f, fullPx)
        if (abs(to - offset) < 0.4f && abs(v0) < 20f) {
            applyOffset(to)
            onSettled()
            return
        }
        settleTarget = to
        resetScrollOnSettle = to >= fullPx - 1f && offset < fullPx - 1f
        // 大位移走得更紧一点（ω 18→22），小位移保持柔和；避免半开到全开拖沓、
        // 又不会让轻碰一下变成硬吸。
        val travel = (abs(to - offset) / max(1f, fullPx)).coerceIn(0f, 1f)
        spring.omega = 18f + 4f * travel
        spring.reset(offset, v0, to)
        settleLoop.start()
    }

    private fun stepSettle(dtMs: Float): Boolean {
        val alive = spring.step(dtMs)
        applyOffsetRaw(spring.value)
        if (!alive) {
            applyOffsetRaw(settleTarget)
            onSettled()
        }
        return alive
    }

    private fun applyOffsetRaw(v: Float) {
        offset = v
        translationY = fullPx - v
        updateMarquee()
        invalidate()
        onOffsetChanged?.invoke()
    }

    private fun onSettled() {
        if (resetScrollOnSettle && isFullyOpen) {
            stopContentScroll()
            current.scroll.scrollTo(0, 0)
            residual = 0f
        }
        resetScrollOnSettle = false
    }

    /** 松手：按"当前位置 + 速度投影"找落点，快扫则直接跨一档 */
    fun release(vy: Float) {
        phase = Phase.IDLE
        stopContentScroll()
        // 投影窗口 0.22s：轻甩一下也愿意走完这一段，而不是只挪一点点再停下
        val projected = offset - vy * 0.22f
        val targets = floatArrayOf(0f, peekPx, fullPx)
        var best = targets[0]
        var bestD = Float.MAX_VALUE
        for (t in targets) {
            val d = abs(projected - t)
            if (d < bestD) {
                bestD = d
                best = t
            }
        }

        val flick = 900f * context.dp(1f)
        if (vy < -flick && best < fullPx) {
            // 从"完全收起"往上快甩也要能开：只要手指确实往上带了 20dp
            if (offset > peekPx * 0.55f || (offset > context.dp(20f) && best <= 0f)) {
                best = if (best >= peekPx - 1f) fullPx else peekPx
            }
        } else if (vy > flick && best > 0f && offset < fullPx * 0.92f) {
            best = if (best <= peekPx + 1f) 0f else peekPx
        }
        snapTo(best, -vy)
    }

    fun resetScroll() {
        stopContentScroll()
        current.scroll.scrollTo(0, 0)
        residual = 0f
    }

    // ------------------------------------------------------------------ 正文

    val contentScroll: ScrollView get() = current.scroll

    private fun viewportOf(s: ScrollView): Int =
        (s.height - s.paddingTop - s.paddingBottom).coerceAtLeast(0)

    /** 还能往下滚多少整像素（内容剩余量，向下 = scrollY 增大） */
    private fun roomDown(s: ScrollView): Int {
        val child = s.getChildAt(0) ?: return 0
        return (child.height - viewportOf(s) - s.scrollY).coerceAtLeast(0)
    }

    /**
     * 把这段 dz 先给正文，返回正文实际吃掉的量（与 dz 同号；吃不下的返回 0 给抽屉留余量）。
     *
     * 亚像素处理：不足 1px 的位移攒在 [residual] 里。没有这一步，慢慢滑（每帧 0.5px）
     * 会被 `toInt()` 全部丢掉，用户感知就是"手指动了、字不动"。
     */
    private fun scrollContent(dz: Float): Float {
        val s = current.scroll
        val delta = -dz                                   // 期望的 scrollY 增量
        val room = if (delta > 0f) roomDown(s).toFloat() else s.scrollY.toFloat()
        if (room <= 0f) {
            residual = 0f
            return 0f
        }

        val want = residual + delta
        val clamped = want.coerceIn(-room, room)
        val step = clamped.roundToInt()
        if (step != 0) s.scrollBy(0, step)
        // 被边界截断时残量一律丢掉，免得反向那一刻先补一段"欠账"，看着像跳一下
        residual = if (clamped != want) 0f else want - step

        // 没有碰到边界：内容吃满整段 dz（那点亚像素已经记在 residual 里，不能算成余量）
        return if (clamped == want) dz else -step.toFloat()
    }

    private fun maxScrollOf(s: ScrollView): Int {
        val child = s.getChildAt(0) ?: return 0
        return (child.height - viewportOf(s)).coerceAtLeast(0)
    }

    fun flingContent(vy: Float) {
        val s = current.scroll
        val max = maxScrollOf(s)
        if (max <= 0) return
        val minV = android.view.ViewConfiguration.get(context).scaledMinimumFlingVelocity
        // 手指上滑 vy 为负，正文要往下滚（scrollY 增大），所以速度要取反。
        val v = -vy * 1.12f
        if (abs(v) <= minV) return
        stopContentScroll()
        contentScroller.fling(0, s.scrollY, 0, v.roundToInt(), 0, 0, 0, max, 0, 0)
        if (!contentScroller.isFinished) contentLoop.start()
    }

    private fun stepContentFling(): Boolean {
        val more = contentScroller.computeScrollOffset()
        if (more) {
            val s = current.scroll
            val y = contentScroller.currY.coerceIn(0, maxScrollOf(s))
            if (y != s.scrollY) s.scrollTo(0, y)
            onMotionActive?.invoke()
        }
        return more && !contentScroller.isFinished
    }

    fun stopContentScroll() {
        contentLoop.stop()
        contentScroller.abortAnimation()
    }

    // ------------------------------------------------------------------ 布局

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = if (fullPx > 0f) fullPx.roundToInt() else MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        // 卡片自己摆放，必须按整卡尺寸 EXACTLY 测；AT_MOST 会让 match_parent 退化成 0 宽
        val cardW = (w - inset * 2).toInt().coerceAtLeast(1)
        val cardH = (h - inset - bottomInsetPx).toInt().coerceAtLeast(1)
        for (i in 0 until childCount) {
            getChildAt(i).measure(
                MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(cardH, MeasureSpec.EXACTLY)
            )
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        layoutCards()
    }

    /**
     * 正文换过之后，把卡片内部强制重排一遍。
     *
     * 卡片是手动摆放的（位置由 [layoutCards] 直接 `layout()`），而 `View.layout()`
     * 在"位置没变"那一帧不会回落 `onLayout` —— 于是刷新正文后，卡片标题变了、
     * 正文却停在"一个子 View 都没排"的状态，整片空白。
     * `measure()` 末尾会把 PFLAG_LAYOUT_REQUIRED 置上，所以"先 measure 再 layout"
     * 一定排得动，且不受上层 layout 请求有没有被吃掉影响。
     */
    fun refreshCards() = layoutCards(force = true)

    /** 只改三张卡的 translationX，不触发布局/重绘，拖动翻页时每帧可安全调用 */
    private fun applyCardShift() {
        if (width == 0 || height == 0) return
        for (c in cards) c.root.translationX = shiftPx
    }

    private fun layoutCards(force: Boolean = false) {
        val w = width
        val h = height
        if (w == 0 || h == 0) return
        val cardW = (w - inset * 2).toInt()
        val cardH = (h - inset - bottomInsetPx).toInt().coerceAtLeast(1)
        // 间距跟照片一致（width + 页间隙），落位那一刻卡片和照片才是同一个位置。
        // 布局位置固定在"该卡自己的槽位"，整组横移统一用 translationX 叠加。
        val step = if (stridePx > 0f) stridePx else w.toFloat()
        val wSpec = MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY)
        val hSpec = MeasureSpec.makeMeasureSpec(cardH, MeasureSpec.EXACTLY)
        for (c in cards) {
            val x = (c.slot * step + inset).roundToInt()
            // 只在正文刚换过时多花这一次测量：光横移的帧不再走 layout
            if (force) c.root.measure(wSpec, hSpec)
            c.root.layout(x, 0, x + cardW, cardH)
            c.root.translationX = shiftPx
        }
    }
}
