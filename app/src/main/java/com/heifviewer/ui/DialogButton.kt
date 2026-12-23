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
 * 弹窗 / 浮层里的标准文字按钮（**大按钮**，规格见 [ButtonKind.LARGE]）。
 *
 * 尺寸、圆角、按压倍率全部由组件自己决定，调用方不要也不需要再手填高度：
 * - 高度固定 50dp，圆角 25dp，字号 15sp；
 * - 按下按 [ButtonKind.LARGE] 放大到 1.05（50 → 52.5，上限 53），回弹共用 [Press.BOUNCE]；
 * - 父容器到 [GlassCard] 之间的裁切会由 [Press] 自动放开，卡片内边距负责兜住放大余量。
 *
 * 宽度由调用方决定：通栏用 `MATCH_PARENT`，两颗并排用 `weight = 1f`，文字按钮用
 * `WRAP_CONTENT` + 左右 padding。高度一律不要传，组件会强制按规格测量。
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

    companion object {
        /** 标准高度（dp）；外部写容器高度时用 [ButtonKind.LARGE] 或本常量，不要另填数字 */
        const val HEIGHT_DP = 50f
    }

    var cornerRadiusDp: Float = ButtonKind.LARGE.radiusDp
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
        minimumHeight = context.btnH(ButtonKind.LARGE)
        // 全站弹窗按钮统一走大按钮档；unclip 会自动放开行容器、停在卡片前
        Press.attach(this, ButtonKind.LARGE)
        applySkin()
    }

    /** 高度由组件锁死，调用方只决定宽度，永远不会再出现 44 / 46 / 48 / 50 混用 */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val exact = android.view.View.MeasureSpec.makeMeasureSpec(
            context.btnH(ButtonKind.LARGE),
            android.view.View.MeasureSpec.EXACTLY
        )
        super.onMeasure(widthMeasureSpec, exact)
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