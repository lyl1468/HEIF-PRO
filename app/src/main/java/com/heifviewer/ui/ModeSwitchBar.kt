package com.heifviewer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.R

/**
 * 相册页底部那颗"图库 / 收藏 / 精选集"切换胶囊。
 *
 * 材料直接复用 [GlassBar]：同一套背板抓拍 + GPU 模糊 + 染色，只是把四角收成圆角
 * （见 `GlassBar.cornerRadius`），并且下沿发丝线换成整圈细边。
 *
 * 结构就三层：
 * ```
 * 玻璃（父类 onDraw 画）
 * 选中片（本类 onDraw 画，在玻璃之上、标签之下）
 * 两个 tab（子 View，图标 + 文字）
 * ```
 * 选中片不是"跟着手指"的滑块 —— iOS 这里点一下才换，所以它只做一件事：
 * 190ms 带一点过冲地滑到另一格。三格之间切换也是同一条滑动路径，
 * 从"图库"直接点到"精选集"会连穿两格，而不是先跳一格再滑一格。
 *
 * 「最近删除」不在这颗胶囊里：它单独一颗圆钮挂到屏幕另一头（见 [TrashSwitchBar]）。
 * 停在最近删除那一页时，这颗胶囊里三个 tab 都回到未选色，选中片淡掉（`setSelected(-1)`）。
 *
 * 对齐（居中 / 靠左 / 靠右）不改布局，只改自身 translationX：
 * 这样换设置时胶囊是滑过去的，不是跳过去的。
 */
class ModeSwitchBar @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : GlassBar(context, attrs) {

    companion object {
        const val CENTER = 0
        const val START = 1
        const val END = 2

        // 高度 48、每格 84；端头圆角 = 高度一半（最大圆角）
        // 三格 = 84×3 + 两侧内缩 3.5×2 = 259dp：平板宽裕，手机上（411dp）也还留得住
        // 另一头那颗「最近删除」圆钮，不会撞上
        // 图标 22 / 字号 9.5，图标与文字之间留 3dp —— 比原先略收一圈，底栏更轻
        private const val TAB_W = 84f
        private const val BAR_H = 48f
        private const val PAD = 3.5f
        private const val ICON = 22f
        private const val GAP = 3f
        private const val LABEL = 9.5f
        private const val EDGE_MARGIN = 16f
        /** 这颗胶囊自己的按压倍率：统一走底栏档 [ButtonKind.BOTTOM_NAV]（1.10） */
        private val PRESS_SCALE = ButtonKind.BOTTOM_NAV.pressScale
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val slab = RectF()
    private val slabPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(LABEL)
        isSubpixelText = true
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    /** 当前选中：0 = 图库，1 = 收藏，2 = 精选集，-1 = 三个都不选（人停在最近删除那一页） */
    private var chosen = 0
    /** 选中片的位置（0..1 连续），滑动动画每帧改它 */
    private var pos = 0f
    /** 选中片的透明度：切进最近删除时淡掉，因为那一片已经不在这一组里了 */
    private var chipAlpha = 1f
    private var slideAnim: android.animation.ValueAnimator? = null
    private var chipAnim: android.animation.ValueAnimator? = null
    private var align = CENTER

    var onSelect: ((Int) -> Unit)? = null
    /** 再次点击已选中的 tab：不换页，但可以让页面做一次刷新 */
    var onReselect: ((Int) -> Unit)? = null

    private class Tab(ctx: Context) : LinearLayout(ctx) {
        val icon = ImageView(ctx)
        val label = TextView(ctx)

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            icon.scaleType = ImageView.ScaleType.FIT_CENTER
            label.gravity = Gravity.CENTER
            label.includeFontPadding = false
            // 字号写死在这里：不写就是 TextView 默认那档，会比另一头的「最近删除」大出一截
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, LABEL)
            layoutParams = LayoutParams(dpStatic(ctx, TAB_W), LayoutParams.MATCH_PARENT)
            addView(icon, LayoutParams(dpStatic(ctx, ICON), dpStatic(ctx, ICON)))
            addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpStatic(ctx, GAP)
            })
        }

        fun tint(color: Int) {
            icon.setColorFilter(color)
            label.setTextColor(color)
        }
    }

    private val tabs = arrayOf(
        Tab(context).apply { icon.setImageResource(R.drawable.ic_tab_gallery_fill); label.text = "图库" },
        Tab(context).apply { icon.setImageResource(R.drawable.ic_tab_heart_fill); label.text = "收藏" },
        Tab(context).apply { icon.setImageResource(R.drawable.ic_tab_collection_fill); label.text = "精选集" }
    )

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        cornerRadius = dp(BAR_H / 2f)
        setPadding(dp(PAD).toInt(), 0, dp(PAD).toInt(), 0)
        layoutParams = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            dp(BAR_H).toInt()
        )
        tabs.forEachIndexed { i, t ->
            // 按下只有整颗胶襄那一下（见 dispatchTouchEvent 里的 Press），
            // 不再让 tab 自己压暗 —— 全站按钮只缩/胀，不淡
            t.setOnClickListener { pick(i) }
            addView(t)
        }
        refreshTheme()
    }

    // ------------------------------------------------------------------ 对外

    /**
     * index 收 -1：三个 tab 都不选（这时候人是停在最近删除那一页，选中片整体淡掉）。
     */
    fun setSelected(index: Int, animate: Boolean = false) {
        val want = index.coerceIn(-1, tabs.size - 1)
        if (want == chosen && ((want >= 0) == (chipAlpha > 0.5f))) {
            paintTabs()
            return
        }
        chosen = want
        if (want >= 0) {
            animateSlide(want.toFloat(), animate)
            animateChip(1f, animate)
        } else {
            animateChip(0f, animate)
        }
        paintTabs()
    }

    /**
     * 0 居中 / 1 靠左 / 2 靠右。
     *
     * 只动 translationX：靠左就是左边留 [EDGE_MARGIN]，靠右就是右边缘留同样一条，
     * 居中就是两侧相等。换的时候 260ms 滑过去。
     */
    fun setAlign(a: Int, animate: Boolean = true) {
        align = a
        applyAlign(animate)
    }

    /**
     * 整颗胶囊按下胀一下再回弹：底栏是一块整体，手感不能只有格子有。
     * 它比别人轻一档（1.1，不是 1.2）—— 一条 168dp 宽的胶囊按 1.2 会一头顶到屏幕边，
     * 1.1 的位移刚好落在原本的 16dp 边距里。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        Press.feed(this, ev, PRESS_SCALE)
        return super.dispatchTouchEvent(ev)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        // 首次布局才知道父宽：对齐就在这一刻落位，不要动画
        if (changed) applyAlign(false)
        layoutSlab()
    }

    override fun refreshTheme() {
        super.refreshTheme()
        paintTabs()
        invalidate()
    }

    // ------------------------------------------------------------------ 内部

    private fun pick(i: Int) {
        if (i == chosen) {
            onReselect?.invoke(i)
            return
        }
        chosen = i
        animateSlide(i.toFloat(), true)
        paintTabs()
        onSelect?.invoke(i)
    }

    private fun animateSlide(to: Float, animate: Boolean) {
        slideAnim?.cancel()
        if (!animate) {
            pos = to
            layoutSlab()
            invalidate()
            return
        }
        val anim = android.animation.ValueAnimator.ofFloat(pos, to)
        anim.duration = 220
        anim.interpolator = Curves.Standard
        anim.addUpdateListener {
            pos = it.animatedValue as Float
            layoutSlab()
            invalidate()
        }
        anim.start()
        slideAnim = anim
    }

    private fun layoutSlab() {
        if (tabs[0].width <= 0) return
        // pos 可能停在 0..2（三格）之间任意一处：取它左右相邻的两格插值，
        // 停整档时 f = 0，正好就是那一格自己的矩形
        val from = pos.toInt().coerceIn(0, tabs.size - 1)
        val to = (from + 1).coerceAtMost(tabs.size - 1)
        val f = (pos - from).coerceIn(0f, 1f)
        val a = tabs[from]
        val b = tabs[to]
        val x = a.left + (b.left - a.left) * f
        val w = a.width + (b.width - a.width) * f
        // 选中片 = 药丸外框整体向内收 PAD：四个边距同一条缝（5dp）。
        // 之前上下 4dp、左右额外再缩 4dp，看上去像"贴偏了"，而不是从外框缩出来的一块衬底。
        val inset = dp(PAD)
        slab.set(x, inset, x + w, height.toFloat() - inset)
    }

    private fun animateChip(to: Float, animate: Boolean) {
        chipAnim?.cancel()
        if (!animate) {
            chipAlpha = to
            invalidate()
            return
        }
        val anim = android.animation.ValueAnimator.ofFloat(chipAlpha, to)
        anim.duration = 180
        anim.interpolator = Curves.Decel
        anim.addUpdateListener {
            chipAlpha = it.animatedValue as Float
            invalidate()
        }
        anim.start()
        chipAnim = anim
    }

    private fun applyAlign(animate: Boolean) {
        val parent = parent as? View ?: return
        val pw = parent.width
        if (pw <= 0 || width <= 0) return
        val m = dp(EDGE_MARGIN)
        val want = when (align) {
            START -> m
            END -> pw - width - m
            else -> (pw - width) / 2f
        }
        val dx = want - left
        if (!animate) {
            animate().cancel()
            translationX = dx
            return
        }
        animate().translationX(dx).setDuration(220)
            .setInterpolator(Curves.Decel)
            .start()
    }

    /**
     * 配色照 App Store 那颗底栏：未选中是清一色的近黑 / 纯白（不是一档灰），
     * 选中才上蓝；选中片是一块灰底（浅色比底浅一档、深色比底深一档），
     * 蓝色只落在字和图标上，不铺成一片淡蓝。
     */
    private fun paintTabs() {
        val on = Theme.palette.accent
        val off = if (Theme.isDark) 0xFFFFFFFF.toInt() else 0xFF0E0E0E.toInt()
        tabs.forEachIndexed { i, t -> t.tint(if (chosen >= 0 && i == chosen) on else off) }
        slabPaint.color = if (Theme.isDark) 0xFF0A0A0A.toInt() else 0xFFEBEBEB.toInt()
    }

    /**
     * 这颗胶囊的底：浅色近白（#FDFDFD）、深色近黑（#1F1F21），
     * 留一成透量给背后的网格 —— 观感是参考图那种实心胶囊，凑近看仍有一点玻璃的呼吸。
     */
    override fun barTint(): Int =
        if (Theme.isDark) 0xEE1F1F21.toInt() else 0xEFFDFDFE.toInt()

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        if (slab.width() > 0f && chipAlpha > 0.01f) {
            // 圆角直接取选中片高度的一半：它是胶囊，不是圆角矩形。
            // 写死一个 dp 值（原来 14dp）在大/小屏上都会比胶囊"方"一截。
            val r = slab.height() * 0.5f
            slabPaint.alpha = Math.round(255 * chipAlpha)
            c.drawRoundRect(slab, r, r, slabPaint)
        }
    }

    override fun onDetachedFromWindow() {
        slideAnim?.cancel()
        chipAnim?.cancel()
        super.onDetachedFromWindow()
    }
}

/** 构造期用的 dp（还没进 init 的实例方法，靠 ctx 的密度算） */
private fun dpStatic(ctx: Context, v: Float) = (v * ctx.resources.displayMetrics.density).toInt()
