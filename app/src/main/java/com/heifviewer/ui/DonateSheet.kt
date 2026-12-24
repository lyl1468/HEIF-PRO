package com.heifviewer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.R
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 赞赏作者卡：支付宝 / 微信收款码 + 小红书入口 + 关闭。
 *
 * 和图库其它弹窗共用同一张 [GlassCard]（毛玻璃 + 发丝边 + 模糊背板），
 * 两张收款码保留纯白底保证可扫；小红书一行是可点的玻璃行，点开直接跳到作者主页私信反馈。
 */
class DonateSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        const val XHS_URL = "https://xhslink.com/o/2SFMmGvcozg"
        private const val CARD_PAD_H = 20f
        /** 收款码本体边长（dp）。白底盒再各留 6dp 内边距，两列加间距正好落在卡片内宽里 */
        private const val QR_DP = 108f
        private const val QR_PAD = 6f
    }

    var onOpenXhs: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val scrim = View(context)
    private val card = GlassCard(context)
    private val title = TextView(context)
    private val subtitle = TextView(context)
    private val qrRow = LinearLayout(context)
    private val alipayLabel = TextView(context)
    private val wechatLabel = TextView(context)
    private val hint = TextView(context)
    private val xhsWrap = FrameLayout(context)
    private val xhsTitle = TextView(context)
    private val xhsSub = TextView(context)
    private val xhsChevron = ImageView(context)
    private val closeBtn = DialogButton(context)

    init {
        visibility = GONE
        isClickable = true
        clipChildren = false

        scrim.setOnClickListener { dismiss() }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.setPadding(
            dp(CARD_PAD_H).roundToInt(), dp(24f).roundToInt(),
            dp(CARD_PAD_H).roundToInt(), dp(18f).roundToInt()
        )
        card.elevation = dp(24f)
        addView(card, LayoutParams(context.dialogWidth(), LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.text = "赞赏作者"
        card.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        subtitle.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        subtitle.gravity = Gravity.CENTER
        subtitle.includeFontPadding = false
        subtitle.text = "如果它帮到了你，欢迎请作者喝杯咖啡"
        card.addView(
            subtitle,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(7f).roundToInt() }
        )

        // 两张收款码并排；纯白底盒是扫码必需的，不加染色
        qrRow.orientation = LinearLayout.HORIZONTAL
        qrRow.gravity = Gravity.CENTER
        qrRow.addView(buildQr(R.drawable.donate_alipay, "支付宝收款码", alipayLabel))
        qrRow.addView(
            buildQr(R.drawable.donate_wechat, "微信支付收款码", wechatLabel),
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(12f).roundToInt() }
        )
        card.addView(
            qrRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(18f).roundToInt() }
        )

        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        hint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        hint.gravity = Gravity.CENTER
        hint.includeFontPadding = false
        hint.text = "长按识别二维码 · 赞赏不限金额"
        card.addView(
            hint,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10f).roundToInt() }
        )

        // 小红书入口：关注作者 / 私信反馈 Bug
        xhsWrap.isClickable = true
        xhsWrap.isFocusable = true
        xhsWrap.clipChildren = false
        xhsWrap.clipToPadding = false
        xhsWrap.contentDescription = "打开小红书，私信反馈 Bug"
        Press.attach(xhsWrap, ButtonKind.LIST_ROW)
        xhsWrap.setOnClickListener { openXhs() }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        xhsTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        xhsTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        xhsTitle.includeFontPadding = false
        xhsTitle.text = "小红书 · 私信反馈 Bug"
        textCol.addView(xhsTitle, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        xhsSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        xhsSub.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        xhsSub.includeFontPadding = false
        xhsSub.text = "关注作者，直接私信开发者"
        textCol.addView(
            xhsSub,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(3f).roundToInt() }
        )
        xhsWrap.addView(
            textCol,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL)
                .apply {
                    leftMargin = dp(14f).roundToInt()
                    rightMargin = dp(34f).roundToInt()
                }
        )

        xhsChevron.setImageResource(R.drawable.ic_chevron_right)
        xhsChevron.scaleType = ImageView.ScaleType.FIT_CENTER
        xhsWrap.addView(
            xhsChevron,
            LayoutParams(dp(8f).roundToInt(), dp(14f).roundToInt(), Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { rightMargin = dp(14f).roundToInt() }
        )
        card.addView(
            xhsWrap,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(58f).roundToInt())
                .apply { topMargin = dp(16f).roundToInt() }
        )

        closeBtn.text = "关闭"
        closeBtn.variant = DialogButton.Variant.GLASS
        closeBtn.setOnClickListener { dismiss() }
        card.addView(
            closeBtn,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(12f).roundToInt() }
        )

        paintSkin()
        setOnClickListener { /* 卡片外的点击由 scrim 接，这里只挡住穿透 */ }
    }

    /** 白底圆角盒 + 收款码 + 下方银行名，一列 */
    private fun buildQr(res: Int, desc: String, label: TextView): LinearLayout {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val box = FrameLayout(context)
        val boxSide = dp(QR_DP + QR_PAD * 2f).roundToInt()
        box.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16f)
            setColor(Color.WHITE)
            setStroke(max(1, (0.5f * density).roundToInt()), 0x14000000)
        }
        val img = ImageView(context)
        img.setImageResource(res)
        img.scaleType = ImageView.ScaleType.FIT_CENTER
        img.contentDescription = desc
        box.addView(img, LayoutParams(dp(QR_DP).roundToInt(), dp(QR_DP).roundToInt(), Gravity.CENTER))
        col.addView(box, LinearLayout.LayoutParams(boxSide, boxSide))

        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        label.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        label.gravity = Gravity.CENTER
        label.includeFontPadding = false
        label.text = if (res == R.drawable.donate_alipay) "支付宝" else "微信支付"
        col.addView(
            label,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8f).roundToInt() }
        )
        return col
    }

    fun paintSkin() {
        val p = Theme.palette
        title.setTextColor(p.textBright)
        subtitle.setTextColor(p.textSecondary)
        hint.setTextColor(p.textFaint)
        alipayLabel.setTextColor(p.textSecondary)
        wechatLabel.setTextColor(p.textSecondary)
        xhsTitle.setTextColor(p.textBright)
        xhsSub.setTextColor(p.textSecondary)
        xhsWrap.background = Chip.glass(context, 16f)
        xhsChevron.colorFilter = PorterDuffColorFilter(p.textSecondary, PorterDuff.Mode.SRC_IN)
        xhsChevron.alpha = 0.78f
        closeBtn.textTint = p.textSecondary
        closeBtn.applySkin()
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

    fun isOpen(): Boolean = visibility == VISIBLE

    private fun openXhs() {
        if (visibility != VISIBLE) return
        closeQuietly()
        onOpenXhs?.invoke()
    }

    fun open(backdropRoot: ViewGroup?) {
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