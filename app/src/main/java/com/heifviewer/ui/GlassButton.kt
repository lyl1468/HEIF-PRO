package com.heifviewer.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 顶栏上的按钮：壳是 [GlassShell] 那套玻璃，里面要么一行字、要么一颗图标。
 *
 * 特意做成"壳 + 内容"两颗子 View，而不是给 ImageButton/TextView 换背景：
 * 玻璃要抓背板、要按梯度淡出，都得是一个真正的 View 才能做；
 * 而字和图标必须**不**跟着壳的淡出被一起擦掉，所以内容得是壳的子级。
 *
 * 交互照旧：点、按（[Press]）、enabled、alpha、visibility 全按 View 走。
 */
class GlassButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GlassShell(context, attrs) {

    private val label = TextView(context)
    private val glyph = ImageView(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        label.gravity = Gravity.CENTER
        label.includeFontPadding = false
        label.textSize = 13f
        label.typeface = android.graphics.Typeface.create("sans-serif-medium", 0)
        label.visibility = GONE
        glyph.scaleType = ImageView.ScaleType.FIT_CENTER
        glyph.visibility = GONE
        addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        addView(glyph, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** 壳里那行字。写它就自动收起图标 —— 一颗壳只有一种内容 */
    var text: CharSequence
        get() = label.text
        set(v) {
            label.text = v
            label.visibility = VISIBLE
            glyph.visibility = GONE
        }

    /** 壳里那颗图标 */
    var iconRes: Int
        get() = 0
        set(v) {
            glyph.setImageResource(v)
            glyph.visibility = VISIBLE
            label.visibility = GONE
        }

    /** 图标四周留白：壳是 40dp 的圆、图标素材本身是 24dp 光学框，直接铺满会顶到边上 */
    fun iconInset(dp: Float) {
        glyph.setPadding(
            (dp * resources.displayMetrics.density).toInt(), (dp * resources.displayMetrics.density).toInt(),
            (dp * resources.displayMetrics.density).toInt(), (dp * resources.displayMetrics.density).toInt()
        )
    }

    fun iconTint(color: Int) {
        glyph.setColorFilter(color)
    }

    var labelColor: Int
        get() = label.currentTextColor
        set(v) {
            label.setTextColor(v)
        }

    /**
     * 只把**内容**调暗：按钮不可点时玻璃壳留在原地、字/图标变淡。
     * 整颗 shell 一起淡（`alpha`）留给"进出多选"那种真的在换脸的场合。
     */
    var contentAlpha: Float
        get() = label.alpha
        set(v) {
            label.alpha = v
            glyph.alpha = v
        }
}
