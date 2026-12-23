package com.heifviewer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView

/**
 * 弹窗 / 浮层里的标准文字按钮。
 *
 * 以前每张弹窗各自 new TextView、各自写圆角背景和 Press 倍率：
 * 有的 1.2 会胀出弹窗、有的 1.06、有的干脆没有按压；改一次样式要翻 7 个文件。
 * 现在所有弹窗按钮都走这一颗：
 *
 * - 样式只有几种 [Variant]：主按钮、次按钮、玻璃壳、文字按钮；
 * - 默认按压走紧凑档 [Press.CHIP_SCALE]（1.06），并关闭 `unclip`，不会把父链裁切放开；
 * - 禁用态、主题色、圆角、点击热区都在这里统一处理。
 *
 * 尺寸（宽高）由调用方用 LayoutParams 决定，按钮本身只负责外观与按压。
 */
class DialogButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextView(context, attrs) {

    enum class Variant {
        /** 强调色实底 + 白字：弹窗主操作 */
        PRIMARY,
        /** 普通灰底 + 主字色：次要操作 */
        SECONDARY,
        /** 玻璃壳 + 主字色：压在毛玻璃卡上的动作按钮 */
        GLASS,
        /** 无底色文字按钮：底部「取消 / 确定」等轻动作 */
        TEXT
    }

    var variant: Variant = Variant.SECONDARY
        set(v) {
            field = v
            applySkin()
        }

    /** [Variant.TEXT] / [Variant.GLASS] 等需要单独指定字色时使用；不设则按样式取默认色 */
    var textTint: Int? = null
        set(v) {
            field = v
            applySkin()
        }

    var cornerRadiusDp: Float = 25f
        set(v) {
            field = v
            applySkin()
        }

    private val density = resources.displayMetrics.density

    init {
        gravity = Gravity.CENTER
        includeFontPadding = false
        isSingleLine = true
        isClickable = true
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        // 弹窗按钮统一紧凑档：1.06 的胀幅在卡片内边距里，不会顶出圆角边界
        Press.attach(this, Press.CHIP_SCALE, unclip = false)
        applySkin()
    }

    /** 主题切换 / 状态变化后重新刷一遍；调用方只需要调这一句 */
    fun applySkin() {
        val p = Theme.palette
        val tint = textTint
        val radius = cornerRadiusDp * density
        when (variant) {
            Variant.PRIMARY -> {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radius
                    setColor(if (isEnabled) p.accent else p.cell)
                }
                setTextColor(if (isEnabled) Color.WHITE else p.textFaint)
            }
            Variant.SECONDARY -> {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radius
                    setColor(p.cell)
                }
                setTextColor(if (isEnabled) p.textBright else p.textFaint)
            }
            Variant.GLASS -> {
                background = Chip.glass(context, 25f)
                setTextColor(
                    when {
                        !isEnabled -> p.textFaint
                        tint != null -> tint
                        else -> p.textBright
                    }
                )
            }
            Variant.TEXT -> {
                background = null
                setTextColor(
                    when {
                        !isEnabled -> p.textFaint
                        tint != null -> tint
                        else -> p.textDim
                    }
                )
            }
        }
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        applySkin()
    }
}