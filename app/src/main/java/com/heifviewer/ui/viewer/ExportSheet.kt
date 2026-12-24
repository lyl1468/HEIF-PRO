package com.heifviewer.ui.viewer

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.R
import com.heifviewer.ui.ButtonKind
import com.heifviewer.ui.Curves
import com.heifviewer.ui.DialogButton
import com.heifviewer.ui.GlassCard
import com.heifviewer.ui.Material
import com.heifviewer.ui.Press
import com.heifviewer.ui.Theme
import com.heifviewer.ui.dialogWidth

/**
 * 导出完成后的三选一浮层：存为新图 / 用系统相册编辑 / 取消。
 *
 * 沿用删除确认层那套磨砂卡片（背后是当前编辑画面的模糊版本）。
 * 三颗按钮全部走 [DialogButton]（ButtonKind.LARGE：50dp / R25 / 15sp / 按压 1.05×）：
 * 主操作「存为新图」强调色实底通栏；「用系统相册编辑」与「取消」用玻璃胶囊，
 * 前者在胶囊上叠左侧圆底图标与右侧 chevron，表达「跳转系统编辑」。
 */
class ExportSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        private const val CARD_PAD_H = 20f
    }

    var onSave: (() -> Unit)? = null
    var onRelay: (() -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val scrim = View(context)
    private val card = GlassCard(context)
    private val title = TextView(context)
    private val subtitle = TextView(context)
    private val saveBtn = DialogButton(context)
    private val relayWrap = FrameLayout(context)
    private val relayBtn = DialogButton(context)
    private val relayBadge = FrameLayout(context)
    private val relayIcon = ImageView(context)
    private val relayChevron = ImageView(context)
    private val cancelBtn = DialogButton(context)

    init {
        visibility = GONE
        isClickable = true
        clipChildren = false

        scrim.setOnClickListener { dismiss() }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.setPadding(dp(CARD_PAD_H).toInt(), dp(24f).toInt(), dp(CARD_PAD_H).toInt(), dp(18f).toInt())
        card.elevation = dp(24f)
        addView(card, LayoutParams(context.dialogWidth(), LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 19f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.text = "导出图片"
        card.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        subtitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
        subtitle.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        subtitle.gravity = Gravity.CENTER
        subtitle.includeFontPadding = false
        subtitle.text = "保存为 JPG / HDR 图片"
        card.addView(
            subtitle,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(7f).toInt() }
        )

        saveBtn.text = "存为新图"
        saveBtn.variant = DialogButton.Variant.PRIMARY
        saveBtn.setOnClickListener { choose(onSave) }
        card.addView(
            saveBtn,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(20f).toInt() }
        )

        // 用系统相册编辑：标准 DialogButton GLASS 胶囊上叠左右装饰，
        // wrapper 承接点击与 ButtonKind.LARGE 按压，三颗按钮手感一致
        relayWrap.isClickable = true
        relayWrap.isFocusable = true
        relayWrap.clipChildren = false
        relayWrap.clipToPadding = false
        relayWrap.contentDescription = "用系统相册编辑"
        relayWrap.setOnClickListener { choose(onRelay) }
        Press.attach(relayWrap, ButtonKind.LARGE)

        relayBtn.text = "用系统相册编辑"
        relayBtn.variant = DialogButton.Variant.GLASS
        relayBtn.isClickable = false
        relayBtn.isFocusable = false
        relayBtn.isLongClickable = false
        relayBtn.setOnTouchListener(null)
        relayBtn.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        relayWrap.addView(relayBtn, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        relayIcon.setImageResource(R.drawable.ic_relay_edit)
        relayIcon.scaleType = ImageView.ScaleType.FIT_CENTER
        relayBadge.addView(
            relayIcon,
            FrameLayout.LayoutParams(dp(13f).toInt(), dp(13f).toInt(), Gravity.CENTER)
        )
        relayWrap.addView(
            relayBadge,
            FrameLayout.LayoutParams(dp(28f).toInt(), dp(28f).toInt(), Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { leftMargin = dp(11f).toInt() }
        )

        relayChevron.setImageResource(R.drawable.ic_chevron_right)
        relayChevron.scaleType = ImageView.ScaleType.FIT_CENTER
        relayWrap.addView(
            relayChevron,
            FrameLayout.LayoutParams(dp(8f).toInt(), dp(14f).toInt(), Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { rightMargin = dp(16f).toInt() }
        )

        card.addView(
            relayWrap,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10f).toInt() }
        )

        cancelBtn.text = "取消"
        cancelBtn.variant = DialogButton.Variant.GLASS
        cancelBtn.setOnClickListener { dismiss() }
        card.addView(
            cancelBtn,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(12f).toInt() }
        )

        paintSkin()
        setOnClickListener { /* 卡片外的点击由 scrim 接，这里只挡住穿透 */ }
    }

    fun paintSkin() {
        val p = Theme.palette
        title.setTextColor(p.textBright)
        subtitle.setTextColor(p.textSecondary)
        relayBtn.applySkin()
        cancelBtn.textTint = p.textSecondary
        cancelBtn.applySkin()
        saveBtn.applySkin()
        relayBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (p.isDark) 0x21FFFFFF else 0x0F000000)
            setStroke(
                (0.6f * density).toInt().coerceAtLeast(1),
                if (p.isDark) 0x14FFFFFF else 0x12000000
            )
        }
        val accessoryTint = if (p.isDark) Color.WHITE else p.textBright
        relayIcon.colorFilter = PorterDuffColorFilter(accessoryTint, PorterDuff.Mode.SRC_IN)
        relayChevron.colorFilter = PorterDuffColorFilter(accessoryTint, PorterDuff.Mode.SRC_IN)
        relayChevron.alpha = 0.78f
        scrim.setBackgroundColor(Color.argb(p.scrim, 0, 0, 0))
        card.applyGlassSkin(Material.RADIUS_DIALOG)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val w = context.dialogWidth(MeasureSpec.getSize(widthMeasureSpec))
        val lp = card.layoutParams as LayoutParams
        if (lp.width != w) {
            lp.width = w
            card.layoutParams = lp
        }
    }

    fun isOpen() = visibility == VISIBLE

    private fun choose(action: (() -> Unit)?) {
        if (visibility != VISIBLE) return
        if (action == null) {
            dismiss()
            return
        }
        closeQuietly()
        action.invoke()
    }

    fun open(backdropRoot: ViewGroup? = null) {
        if (visibility == VISIBLE) return
        paintSkin()
        card.attachBackdrop(backdropRoot, exclude = this)
        visibility = VISIBLE
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.alpha = 0f
        card.alpha = 0f
        card.scaleX = 0.92f
        card.scaleY = 0.92f
        scrim.animate().alpha(1f).setDuration(200).setInterpolator(Curves.Decel).start()
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(240)
            .setInterpolator(Curves.Spring).start()
    }

    fun dismiss() {
        if (visibility != VISIBLE) return
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.animate().alpha(0f).setDuration(180).setInterpolator(Curves.Decel).start()
        card.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(180)
            .setInterpolator(Curves.Decel)
            .withEndAction {
                visibility = GONE
                card.releaseBackdrop()
                onCancel?.invoke()
            }.start()
    }

    fun closeQuietly() {
        if (visibility != VISIBLE) return
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.animate().alpha(0f).setDuration(150).start()
        card.animate().alpha(0f).setDuration(150).withEndAction {
            visibility = GONE
            card.releaseBackdrop()
        }.start()
    }
}
