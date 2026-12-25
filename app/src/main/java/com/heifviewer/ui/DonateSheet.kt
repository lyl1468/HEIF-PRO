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
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.R
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 赞赏作者卡：支付宝 / 微信两个胶囊切换一张个人付款码。
 *
 * 壳和检查更新共用同一套：居中 [GlassCard] 毛玻璃 + 应用图标置顶 + 右上角圆形关闭。
 * 二维码保留纯白底保证可扫；卡片只放码，下方一行「个人付款码」，不重复品牌。
 */
class DonateSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        /** 作者小红书账号首页 */
        const val XHS_URL = "https://xhslink.com/o/2SFMmGvcozg"
        private const val CARD_PAD_H = 20f
        private const val QR_CARD_DP = 212f
        private const val QR_PAD = 9f
    }

    var onOpenXhs: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val scrim = View(context)
    private val card = GlassCard(context)
    private val closeBtn = TextView(context)
    private val hero = LinearLayout(context)
    private val appIcon = ImageView(context)
    private val title = TextView(context)
    private val subtitle = TextView(context)
    private val payTabs = LinearLayout(context)
    private val alipayTab = LinearLayout(context)
    private val wechatTab = LinearLayout(context)
    private val alipayIco = TextView(context)
    private val wechatIco = TextView(context)
    private val alipayLabel = TextView(context)
    private val wechatLabel = TextView(context)
    private val payStage = FrameLayout(context)
    private val alipayCard = FrameLayout(context)
    private val wechatCard = FrameLayout(context)
    private val alipayImg = ImageView(context)
    private val wechatImg = ImageView(context)
    private val hint = TextView(context)
    private val xhsWrap = FrameLayout(context)
    private val xhsIcon = ImageView(context)
    private val xhsTitle = TextView(context)
    private val xhsChevron = ImageView(context)

    private var pay = 0

    init {
        visibility = GONE
        isClickable = true
        clipChildren = false

        scrim.setOnClickListener { dismiss() }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.elevation = dp(24f)
        addView(card, LayoutParams(context.dialogWidth(wide = true), LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // 卡片内容层：右上角关闭按钮浮在内容之上
        val content = FrameLayout(context)
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(CARD_PAD_H).roundToInt(), dp(24f).roundToInt(), dp(CARD_PAD_H).roundToInt(), dp(20f).roundToInt())
        }
        content.addView(column, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(content, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        closeBtn.gravity = Gravity.CENTER
        closeBtn.includeFontPadding = false
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        closeBtn.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_close_x, 0, 0, 0)
        closeBtn.compoundDrawablePadding = 0
        closeBtn.contentDescription = "关闭"
        Press.attach(closeBtn, ButtonKind.SMALL)
        closeBtn.setOnClickListener { dismiss() }
        content.addView(
            closeBtn,
            FrameLayout.LayoutParams(dp(32f).roundToInt(), dp(32f).roundToInt(), Gravity.END or Gravity.TOP)
                .apply {
                    topMargin = dp(14f).roundToInt()
                    rightMargin = dp(14f).roundToInt()
                }
        )

        hero.orientation = LinearLayout.VERTICAL
        hero.gravity = Gravity.CENTER_HORIZONTAL
        appIcon.setImageResource(R.drawable.ic_app_profile)
        appIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        appIcon.clipToOutline = true
        appIcon.outlineProvider = roundedOutline(dp(15f))
        appIcon.contentDescription = "HEIF PRO"
        hero.addView(appIcon, LinearLayout.LayoutParams(dp(58f).roundToInt(), dp(58f).roundToInt()))

        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.text = "赞赏作者"
        hero.addView(
            title,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(12f).roundToInt() }
        )

        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        subtitle.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        subtitle.gravity = Gravity.CENTER
        subtitle.includeFontPadding = false
        subtitle.setLineSpacing(dp(2f), 1f)
        subtitle.text = "你按下快门的心情，值得被好好留住。\n谢谢你的支持"
        hero.addView(
            subtitle,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6f).roundToInt() }
        )
        column.addView(hero, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 支付方式：一颗胶囊选一种，选中态用各自品牌色
        payTabs.orientation = LinearLayout.HORIZONTAL
        payTabs.gravity = Gravity.CENTER
        buildPayTab(alipayTab, alipayIco, alipayLabel, "支", "支付宝支付")
        buildPayTab(wechatTab, wechatIco, wechatLabel, "微", "微信支付")
        alipayTab.setOnClickListener { selectPay(0) }
        wechatTab.setOnClickListener { selectPay(1) }
        payTabs.addView(alipayTab, LinearLayout.LayoutParams(0, dp(42f).roundToInt(), 1f))
        payTabs.addView(
            wechatTab,
            LinearLayout.LayoutParams(0, dp(42f).roundToInt(), 1f)
                .apply { leftMargin = dp(10f).roundToInt() }
        )
        column.addView(
            payTabs,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(18f).roundToInt() }
        )

        // 二维码：一次只露出一张，白底卡片只放码
        payStage.layoutParams = LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, dp(QR_CARD_DP).roundToInt()
        ).apply { topMargin = dp(14f).roundToInt() }
        buildQrCard(alipayCard, alipayImg, R.drawable.donate_alipay, "支付宝个人付款码")
        buildQrCard(wechatCard, wechatImg, R.drawable.donate_wechat, "微信个人付款码")
        payStage.addView(alipayCard, FrameLayout.LayoutParams(dp(QR_CARD_DP).roundToInt(), dp(QR_CARD_DP).roundToInt(), Gravity.CENTER))
        payStage.addView(wechatCard, FrameLayout.LayoutParams(dp(QR_CARD_DP).roundToInt(), dp(QR_CARD_DP).roundToInt(), Gravity.CENTER))
        column.addView(payStage, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        hint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        hint.gravity = Gravity.CENTER
        hint.includeFontPadding = false
        hint.text = "个人付款码"
        column.addView(
            hint,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10f).roundToInt() }
        )

        // 小红书入口：整行跳到作者账号首页
        xhsWrap.isClickable = true
        xhsWrap.isFocusable = true
        xhsWrap.clipChildren = false
        xhsWrap.clipToPadding = false
        xhsWrap.contentDescription = "打开作者小红书账号首页"
        Press.attach(xhsWrap, ButtonKind.LIST_ROW)
        xhsWrap.setOnClickListener { openXhs() }

        xhsIcon.setImageResource(R.drawable.ic_xhs)
        xhsIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        xhsIcon.clipToOutline = true
        xhsIcon.outlineProvider = roundedOutline(dp(9f))
        xhsWrap.addView(
            xhsIcon,
            LayoutParams(dp(34f).roundToInt(), dp(34f).roundToInt(), Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { leftMargin = dp(13f).roundToInt() }
        )

        xhsTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        xhsTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        xhsTitle.includeFontPadding = false
        xhsTitle.gravity = Gravity.CENTER_VERTICAL
        xhsTitle.text = "联系作者"
        xhsWrap.addView(
            xhsTitle,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER_VERTICAL)
                .apply {
                    leftMargin = dp(58f).roundToInt()
                    rightMargin = dp(34f).roundToInt()
                }
        )

        xhsChevron.setImageResource(R.drawable.ic_chevron_right)
        xhsChevron.scaleType = ImageView.ScaleType.FIT_CENTER
        xhsWrap.addView(
            xhsChevron,
            LayoutParams(dp(8f).roundToInt(), dp(14f).roundToInt(), Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { rightMargin = dp(13f).roundToInt() }
        )
        column.addView(
            xhsWrap,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(58f).roundToInt())
                .apply { topMargin = dp(14f).roundToInt() }
        )

        paintSkin()
        selectPay(0, animate = false)
        setOnClickListener { /* 卡片外由 scrim 接，这里只挡穿透 */ }
    }

    private fun buildPayTab(box: LinearLayout, ico: TextView, label: TextView, glyph: String, text: String) {
        box.orientation = LinearLayout.HORIZONTAL
        box.gravity = Gravity.CENTER
        box.isClickable = true
        box.isFocusable = true
        box.clipChildren = false
        box.clipToPadding = false
        Press.attach(box, ButtonKind.CHIP)

        ico.gravity = Gravity.CENTER
        ico.includeFontPadding = false
        ico.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        ico.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        ico.text = glyph
        ico.setTextColor(Color.WHITE)
        box.addView(ico, LinearLayout.LayoutParams(dp(20f).roundToInt(), dp(20f).roundToInt()))

        label.includeFontPadding = false
        label.isSingleLine = true
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        label.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        label.text = text
        box.addView(
            label,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(7f).roundToInt() }
        )
    }

    private fun buildQrCard(box: FrameLayout, img: ImageView, res: Int, desc: String) {
        box.clipChildren = false
        box.clipToPadding = false
        box.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(19f)
            setColor(Color.WHITE)
            setStroke(max(1, (0.5f * density).roundToInt()), 0x0D000000)
        }
        box.elevation = dp(7f)
        img.setImageResource(res)
        img.scaleType = ImageView.ScaleType.FIT_CENTER
        img.contentDescription = desc
        img.setBackgroundColor(Color.WHITE)
        box.addView(
            img,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
                .apply { setMargins(dp(QR_PAD).roundToInt(), dp(QR_PAD).roundToInt(), dp(QR_PAD).roundToInt(), dp(QR_PAD).roundToInt()) }
        )
    }

    private fun selectPay(index: Int, animate: Boolean = true) {
        pay = index
        val show = if (index == 0) alipayCard else wechatCard
        val hide = if (index == 0) wechatCard else alipayCard
        hide.visibility = GONE
        if (show.visibility != VISIBLE || !animate) {
            show.visibility = VISIBLE
            show.alpha = 1f
            show.scaleX = 1f
            show.scaleY = 1f
            show.translationY = 0f
        } else {
            show.alpha = 0f
            show.scaleX = 0.985f
            show.scaleY = 0.985f
            show.translationY = dp(4f)
            show.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(200L).setInterpolator(Curves.Decel).start()
        }
        paintTabs()
    }

    private fun paintTabs() {
        val p = Theme.palette
        paintTab(alipayTab, alipayIco, alipayLabel, pay == 0, 0xFF1677FF.toInt(), p)
        paintTab(wechatTab, wechatIco, wechatLabel, pay == 1, 0xFF07C160.toInt(), p)
    }

    private fun paintTab(box: LinearLayout, ico: TextView, label: TextView, active: Boolean, brand: Int, p: ThemePalette) {
        if (active) {
            box.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(21f)
                setColor(brand)
                setStroke(max(1, (0.8f * density).roundToInt()), brand)
            }
            label.setTextColor(Color.WHITE)
            ico.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6f)
                setColor(Color.argb(56, 255, 255, 255))
            }
        } else {
            box.background = Chip.glass(context, 21f)
            label.setTextColor(p.textBright)
            ico.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6f)
                setColor(brand)
            }
        }
    }

    fun paintSkin() {
        val p = Theme.palette
        closeBtn.background = Chip.glass(context, 16f)
        closeBtn.setTextColor(p.textSecondary)
        closeBtn.compoundDrawables.forEach { d ->
            d?.colorFilter = PorterDuffColorFilter(p.textSecondary, PorterDuff.Mode.SRC_IN)
        }
        title.setTextColor(p.textBright)
        subtitle.setTextColor(p.textSecondary)
        hint.setTextColor(p.textFaint)
        xhsTitle.setTextColor(p.textBright)
        xhsWrap.background = Chip.glass(context, 16f)
        xhsChevron.colorFilter = PorterDuffColorFilter(p.textSecondary, PorterDuff.Mode.SRC_IN)
        xhsChevron.alpha = 0.78f
        paintTabs()
        scrim.setBackgroundColor(Color.argb(p.scrim, 0, 0, 0))
        card.applyGlassSkin(26f)
    }

    private fun roundedOutline(radius: Float) = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val avail = MeasureSpec.getSize(widthMeasureSpec)
        val w = context.dialogWidth(avail, wide = true)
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