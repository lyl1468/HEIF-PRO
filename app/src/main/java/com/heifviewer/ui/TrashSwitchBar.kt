package com.heifviewer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.widget.ImageView
import android.widget.LinearLayout
import com.heifviewer.R

/**
 * 「最近删除」那颗独立圆钮。
 *
 * 它和图库/精选集那颗胶囊是同一套材料（[GlassBar]：同一份背板抓拍 + 模糊 + 染色 +
 * 整圈发丝边），同一圈圆角 —— 只是不跟它们连在一起，单独挂在屏幕另一头。
 * 壳只有一层，没有"向内收 5dp 的衬底"那层灰片（全站统一后已删）。
 *
 * 这一版做成**纯圆**（宽 = 高 = 48，圆角给满 24）：它是独立的一颗，不再是一条胶囊，
 * 所以不用去跟旁边的格子对齐宽度。**只留图标、不要字**：一颗 48 的圆钮里塞两行必然
 * 两样都看不清，字去掉之后图标放到 26dp，形状自己就能说明它是"回收站"。
 */
class TrashSwitchBar @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : GlassBar(context, attrs) {

    private companion object {
        // 纯圆：宽高同值，圆角 = 一半；高度和胶囊同档（48），视觉上还是一排
        const val W = 48f
        const val H = 48f
        const val PAD = 3f
        const val ICON = 26f
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val icon = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        // 苹果 SF Symbol「arrow.up.trash」：桶里一支朝上的箭头（不是文件压垃圾桶，也不是空桶）
        setImageResource(R.drawable.ic_arrow_up_trash)
    }

    private val slab = RectF()
    private val slabPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 选中时衬底亮起来；停在其他两页时它就是一颗安静的空药丸 */
    private var chip = 0f
    private var chipAnim: android.animation.ValueAnimator? = null

    var onSelect: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        cornerRadius = dp(H / 2f)
        // 内容整体居中，靠内边距把图标+字压在中间；衬底按同一圈内缩算，四边同缝
        setPadding(dp(PAD).toInt(), dp(PAD).toInt(), dp(PAD).toInt(), dp(PAD).toInt())
        layoutParams = LayoutParams(dp(W).toInt(), dp(H).toInt())
        // 这颗符号是竖长的（56.7×70.4），方框里按高度吃满、宽度自适应，形状比例不变
        addView(icon, LayoutParams(dp(ICON).toInt(), dp(ICON).toInt()))
        isClickable = true
        setOnClickListener { onSelect?.invoke() }
        refreshTheme()
    }

    /** 选中态（人正停在最近删除那一页） */
    fun setSelected(on: Boolean, animate: Boolean = false) {
        val to = if (on) 1f else 0f
        chipAnim?.cancel()
        if (!animate) {
            chip = to
            paintContent()
            invalidate()
            return
        }
        val anim = android.animation.ValueAnimator.ofFloat(chip, to)
        anim.duration = 140
        anim.interpolator = Curves.Decel
        anim.addUpdateListener {
            chip = it.animatedValue as Float
            paintContent()
            invalidate()
        }
        anim.start()
        chipAnim = anim
    }

    /** 按下时整颗圆钮跟着压一下，和胶囊、顶栏、查看器里的按钮同一种手感 */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        Press.feed(this, ev, ButtonKind.BOTTOM_NAV.pressScale)
        return super.dispatchTouchEvent(ev)
    }

    override fun refreshTheme() {
        super.refreshTheme()
        paintContent()
        invalidate()
    }

    private fun paintContent() {
        val on = Theme.palette.accent
        val off = Theme.palette.segMuted
        val half = chip > 0.5f
        val color = if (half) on else off
        icon.setColorFilter(color)
        slabPaint.color = on
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        if (chip <= 0.01f) return
        val inset = dp(PAD)
        slab.set(inset, inset, width.toFloat() - inset, height.toFloat() - inset)
        val r = slab.height() * 0.5f
        slabPaint.alpha = Math.round((if (Theme.isDark) 46 else 34) * chip)
        c.drawRoundRect(slab, r, r, slabPaint)
    }

    override fun onDetachedFromWindow() {
        chipAnim?.cancel()
        super.onDetachedFromWindow()
    }
}
