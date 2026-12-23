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
import com.heifviewer.ui.Curves
import com.heifviewer.ui.DialogButton
import com.heifviewer.ui.GlassCard
import com.heifviewer.ui.Material
import com.heifviewer.ui.Press
import com.heifviewer.ui.Theme
import com.heifviewer.ui.dialogWidth

/**
 * 导出完成后的三选一浮层：接力编辑 / 存为新图 / 取消。
 *
 * 沿用删除确认层那套磨砂卡片（背后是当前编辑画面的模糊版本）。
 * 「接力编辑」自成一组，做成独立的渐变功能卡片（图标 + 标题 + 说明 + 箭头），一眼区别于普通按钮；
 * 「存为新图」（强调色实底主按钮）与「取消」并排成一组，放在功能卡片下方。
 */
class ExportSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        private const val CARD_PAD_H = 20f
        private val RELAY_END = 0xFF5E5CE6.toInt()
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
    private val relayCard = LinearLayout(context)
    private val relayIcon = ImageView(context)
    private val relayTitle = TextView(context)
    private val relaySub = TextView(context)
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
        card.setPadding(dp(CARD_PAD_H).toInt(), dp(24f).toInt(), dp(CARD_PAD_H).toInt(), dp(20f).toInt())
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

        val gap = dp(10f).toInt()

        saveBtn.text = "存为新图"
        saveBtn.variant = DialogButton.Variant.PRIMARY
        cancelBtn.text = "取消"
        cancelBtn.variant = DialogButton.Variant.GLASS
        saveBtn.setOnClickListener { choose(onSave) }
        cancelBtn.setOnClickListener { dismiss() }

        // 接力编辑：渐变功能卡片（不是普通胶囊按钮），自成一组放在最上方
        relayCard.orientation = LinearLayout.HORIZONTAL
        relayCard.gravity = Gravity.CENTER_VERTICAL
        relayCard.setPadding(dp(13f).toInt(), 0, dp(12f).toInt(), 0)
        relayCard.isClickable = true
        relayCard.setOnClickListener { choose(onRelay) }
        Press.attach(relayCard, Press.CHIP_SCALE, unclip = false)

        val badge = FrameLayout(context)
        val badgeBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x33FFFFFF)
        }
        badge.background = badgeBg
        relayIcon.setImageResource(R.drawable.ic_relay_edit)
        relayIcon.colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
        badge.addView(relayIcon, FrameLayout.LayoutParams(dp(22f).toInt(), dp(22f).toInt(), Gravity.CENTER))
        relayCard.addView(badge, LinearLayout.LayoutParams(dp(40f).toInt(), dp(40f).toInt()))

        val texts = LinearLayout(context)
        texts.orientation = LinearLayout.VERTICAL
        texts.gravity = Gravity.CENTER_VERTICAL
        relayTitle.text = "接力编辑"
        relayTitle.includeFontPadding = false
        relayTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15.5f)
        relayTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        relaySub.text = "交给系统相册继续精修"
        relaySub.includeFontPadding = false
        relaySub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11.5f)
        texts.addView(relayTitle, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        texts.addView(
            relaySub,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(2f).toInt() }
        )
        relayCard.addView(
            texts,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(11f).toInt() }
        )

        relayChevron.setImageResource(R.drawable.ic_chevron_right)
        relayChevron.colorFilter = PorterDuffColorFilter(0xD9FFFFFF.toInt(), PorterDuff.Mode.SRC_IN)
        relayCard.addView(
            relayChevron,
            LinearLayout.LayoutParams(dp(14f).toInt(), dp(14f).toInt())
                .apply { leftMargin = dp(6f).toInt() }
        )

        card.addView(
            relayCard,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(72f).toInt())
                .apply { topMargin = dp(18f).toInt() }
        )

        // 存为新图 + 取消：并排一组，放在功能卡片下方
        val actionRow = LinearLayout(context)
        actionRow.orientation = LinearLayout.HORIZONTAL
        actionRow.gravity = Gravity.CENTER_VERTICAL
        // 行高由组件决定，放开子视图裁切让 1.05 的按压胀幅完整显示；卡片内边距兜底
        actionRow.clipChildren = false
        actionRow.clipToPadding = false
        actionRow.addView(
            saveBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        actionRow.addView(
            cancelBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = gap }
        )
        card.addView(
            actionRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(14f).toInt() }
        )

        paintSkin()
        setOnClickListener { /* 卡片外的点击由 scrim 接，这里只挡住穿透 */ }
    }

    fun paintSkin() {
        val p = Theme.palette
        title.setTextColor(p.textBright)
        subtitle.setTextColor(p.textSecondary)
        saveBtn.applySkin()
        cancelBtn.applySkin()
        // 接力编辑：蓝 → 靛紫渐变卡片，带内高光描边
        relayCard.background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(p.accent, RELAY_END)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22f)
            setStroke(dp(0.8f).toInt(), 0x38FFFFFF)
        }
        relayCard.elevation = dp(6f)
        relayTitle.setTextColor(Color.WHITE)
        relaySub.setTextColor(0xD1FFFFFF.toInt())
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
