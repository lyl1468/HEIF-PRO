package com.heifviewer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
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
 * 赞赏作者卡（2026-12 苹果式改版）：顶部为小号应用身份行 + 两行主文案，
 * 中间是一条中性分段胶囊切换微信支付 / 支付宝付款码，底部为分割线 + 私信反馈入口行。
 *
 * 壳和检查更新共用：居中 [GlassCard] 毛玻璃 + 右上角圆形关闭。
 * 二维码保留纯白底保证可扫；卡片只放码，不再写「个人付款码」。
 */
class DonateSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        /** 作者小红书账号首页 */
        const val XHS_URL = "https://xhslink.com/o/2SFMmGvcozg"
        private const val CARD_PAD_H = 20f
        private const val QR_CARD_DP = 200f
        private const val QR_PAD = 16f
        private const val TRACK_H = 42f
        private const val TRACK_PAD = 3f
    }

    var onOpenXhs: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density
    private val sansBase = Typeface.create("sans-serif", Typeface.NORMAL)
    private fun sans(weight: Int) = Typeface.create(sansBase, weight, false)

    private val scrim = View(context)
    private val card = GlassCard(context)

    private val content = FrameLayout(context)
    private val column = LinearLayout(context)
    private val closeBtn = ImageView(context)

    private val identityRow = LinearLayout(context)
    private val identityIcon = ImageView(context)
    private val identityTitle = TextView(context)

    private val hero = LinearLayout(context)
    private val lead = TextView(context)
    private val thanks = TextView(context)

    private val payTrack = FrameLayout(context)
    private val payThumb = View(context)
    private val thumbDrawable = GradientDrawable()
    private val wechatTab = LinearLayout(context)
    private val alipayTab = LinearLayout(context)
    private val wechatIcon = ImageView(context)
    private val alipayIcon = ImageView(context)
    private val wechatLabel = TextView(context)
    private val alipayLabel = TextView(context)

    private val payStage = FrameLayout(context)
    private val wechatCard = FrameLayout(context)
    private val alipayCard = FrameLayout(context)
    private val wechatImg = ImageView(context)
    private val alipayImg = ImageView(context)

    private val divider = View(context)
    private val xhsRow = LinearLayout(context)
    private val xhsIcon = ImageView(context)
    private val xhsTitle = TextView(context)
    private val xhsChevron = ImageView(context)

    /** 0 = 微信支付（左，默认），1 = 支付宝（右） */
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
        content.clipChildren = false
        content.clipToPadding = false
        column.orientation = LinearLayout.VERTICAL
        column.gravity = Gravity.START
        column.clipChildren = false
        column.clipToPadding = false
        column.setPadding(
            dp(CARD_PAD_H).roundToInt(), dp(22f).roundToInt(),
            dp(CARD_PAD_H).roundToInt(), dp(14f).roundToInt()
        )
        content.addView(column, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(content, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 右上角关闭：SF xmark
        closeBtn.setImageResource(R.drawable.ic_sf_xmark)
        closeBtn.scaleType = ImageView.ScaleType.FIT_CENTER
        val closePad = dp(9.5f).roundToInt()
        closeBtn.setPadding(closePad, closePad, closePad, closePad)
        closeBtn.contentDescription = "关闭"
        closeBtn.isClickable = true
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

        // 顶部身份行：24dp 应用图标 + 小号「赞赏作者」
        identityRow.orientation = LinearLayout.HORIZONTAL
        identityRow.gravity = Gravity.CENTER_VERTICAL
        identityIcon.setImageResource(R.drawable.ic_app_profile)
        identityIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        identityIcon.clipToOutline = true
        identityIcon.outlineProvider = roundedOutline(dp(6.5f))
        identityIcon.contentDescription = "HEIF PRO"
        identityRow.addView(identityIcon, LinearLayout.LayoutParams(dp(24f).roundToInt(), dp(24f).roundToInt()))
        identityTitle.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = sans(650)
            includeFontPadding = false
            letterSpacing = 0.02f
            text = "赞赏作者"
            gravity = Gravity.CENTER_VERTICAL
        }
        identityRow.addView(
            identityTitle,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(8f).roundToInt() }
        )
        column.addView(identityRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(30f).roundToInt()))

        // 作者心意：两行主文案 + 一行副文案，全部左对齐
        hero.orientation = LinearLayout.VERTICAL
        hero.gravity = Gravity.START
        lead.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            typeface = sans(650)
            includeFontPadding = false
            letterSpacing = -0.02f
            setLineSpacing(dp(3f), 1f)
            text = "按下快门的现场，\n值得被更好呈现。"
        }
        hero.addView(lead, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        thanks.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = sans(450)
            includeFontPadding = false
            text = "谢谢你的支持"
        }
        hero.addView(
            thanks,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(7f).roundToInt() }
        )
        column.addView(
            hero,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(18f).roundToInt() }
        )

        // 支付方式：中性分段胶囊轨道 + 中性滑块，微信支付在左并默认选中
        payTrack.clipChildren = false
        payTrack.clipToPadding = false
        payTrack.setPadding(
            dp(TRACK_PAD).roundToInt(), dp(TRACK_PAD).roundToInt(),
            dp(TRACK_PAD).roundToInt(), dp(TRACK_PAD).roundToInt()
        )
        thumbDrawable.shape = GradientDrawable.RECTANGLE
        thumbDrawable.cornerRadius = dp((TRACK_H - TRACK_PAD * 2f) / 2f)
        payThumb.background = thumbDrawable
        payTrack.addView(payThumb, FrameLayout.LayoutParams(0, LayoutParams.MATCH_PARENT))

        buildPayTab(wechatTab, wechatIcon, wechatLabel, R.drawable.ic_pay_wechat, "微信支付", "微信支付")
        buildPayTab(alipayTab, alipayIcon, alipayLabel, R.drawable.ic_pay_alipay, "支付宝", "支付宝")
        wechatTab.setOnClickListener { selectPay(0) }
        alipayTab.setOnClickListener { selectPay(1) }
        payTrack.addView(wechatTab, FrameLayout.LayoutParams(0, LayoutParams.MATCH_PARENT))
        payTrack.addView(alipayTab, FrameLayout.LayoutParams(0, LayoutParams.MATCH_PARENT))
        payTrack.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) {
                val half = ((r - l - dp(TRACK_PAD * 2f)) / 2f).roundToInt().coerceAtLeast(0)
                for (tab in arrayOf(wechatTab, alipayTab)) {
                    val lp = tab.layoutParams as FrameLayout.LayoutParams
                    if (lp.width != half) {
                        lp.width = half
                        tab.layoutParams = lp
                    }
                }
                wechatTab.translationX = 0f
                alipayTab.translationX = half.toFloat()
                placeThumb(animate = false)
            }
        }
        column.addView(
            payTrack,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(TRACK_H).roundToInt())
                .apply { topMargin = dp(20f).roundToInt() }
        )

        // 二维码：通栏白卡，高度固定 200dp，只放码
        payStage.clipChildren = false
        payStage.clipToPadding = false
        buildQrCard(wechatCard, wechatImg, R.drawable.donate_wechat, "微信付款码")
        buildQrCard(alipayCard, alipayImg, R.drawable.donate_alipay, "支付宝付款码")
        payStage.addView(wechatCard, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        payStage.addView(alipayCard, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        column.addView(
            payStage,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(QR_CARD_DP).roundToInt())
                .apply { topMargin = dp(12f).roundToInt() }
        )

        // 底部入口：发丝分割线 + 大圆角胶囊行的「私信反馈问题」
        divider.setBackgroundColor(Theme.palette.hairline)
        column.addView(
            divider,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, max(1, dp(0.5f).roundToInt()))
                .apply {
                    topMargin = dp(18f).roundToInt()
                    leftMargin = dp(2f).roundToInt()
                    rightMargin = dp(2f).roundToInt()
                }
        )

        xhsRow.orientation = LinearLayout.HORIZONTAL
        xhsRow.gravity = Gravity.CENTER_VERTICAL
        xhsRow.setPadding(dp(8f).roundToInt(), 0, dp(8f).roundToInt(), 0)
        xhsRow.isClickable = true
        xhsRow.isFocusable = true
        xhsRow.clipChildren = false
        xhsRow.clipToPadding = false
        xhsRow.contentDescription = "在小红书私信反馈问题"
        Press.attach(xhsRow, ButtonKind.LIST_ROW)
        xhsRow.setOnClickListener { openXhs() }

        xhsIcon.setImageResource(R.drawable.ic_xhs)
        xhsIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        xhsIcon.clipToOutline = true
        xhsIcon.outlineProvider = roundedOutline(dp(7f))
        xhsRow.addView(xhsIcon, LinearLayout.LayoutParams(dp(24f).roundToInt(), dp(24f).roundToInt()))

        xhsTitle.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = sans(550)
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            text = "私信反馈问题"
            isSingleLine = true
        }
        xhsRow.addView(
            xhsTitle,
            LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
                .apply { leftMargin = dp(9f).roundToInt() }
        )

        xhsChevron.setImageResource(R.drawable.ic_chevron_right)
        xhsChevron.scaleType = ImageView.ScaleType.FIT_CENTER
        xhsRow.addView(
            xhsChevron,
            LinearLayout.LayoutParams(dp(10f).roundToInt(), dp(16f).roundToInt())
                .apply { leftMargin = dp(6f).roundToInt() }
        )
        column.addView(
            xhsRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(44f).roundToInt())
                .apply { topMargin = dp(6f).roundToInt() }
        )

        paintSkin()
        selectPay(0, animate = false)
        setOnClickListener { /* 卡片外由 scrim 接，这里只挡穿透 */ }
    }

    private fun buildPayTab(
        box: LinearLayout, icon: ImageView, label: TextView,
        iconRes: Int, text: String, desc: String
    ) {
        box.orientation = LinearLayout.HORIZONTAL
        box.gravity = Gravity.CENTER
        box.isClickable = true
        box.isFocusable = true
        box.clipChildren = false
        box.clipToPadding = false
        Press.attach(box, ButtonKind.CHIP)

        icon.setImageResource(iconRes)
        icon.scaleType = ImageView.ScaleType.CENTER_CROP
        icon.clipToOutline = true
        icon.outlineProvider = roundedOutline(dp(5f))
        icon.contentDescription = desc
        box.addView(icon, LinearLayout.LayoutParams(dp(18f).roundToInt(), dp(18f).roundToInt()))

        label.includeFontPadding = false
        label.isSingleLine = true
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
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

    /** 把滑块放到当前档位；宽度跟随轨道一半，按需带弹簧滑动 */
    private fun placeThumb(animate: Boolean) {
        val w = payTrack.width
        if (w <= 0) return
        val pad = dp(TRACK_PAD)
        val tabW = ((w - pad * 2f) / 2f).coerceAtLeast(0f)
        val lp = payThumb.layoutParams
        if (lp.width != tabW.roundToInt()) {
            lp.width = tabW.roundToInt()
            payThumb.layoutParams = lp
        }
        val target = tabW * pay
        payThumb.animate().cancel()
        if (!animate) {
            payThumb.translationX = target
            return
        }
        payThumb.animate().translationX(target).setDuration(230)
            .setInterpolator(Curves.Spring).start()
    }

    private fun selectPay(index: Int, animate: Boolean = true) {
        val changed = pay != index
        pay = index
        val show = if (index == 0) wechatCard else alipayCard
        val hide = if (index == 0) alipayCard else wechatCard
        hide.visibility = GONE
        if (show.visibility != VISIBLE || !animate || !changed) {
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
                .setDuration(220L).setInterpolator(Curves.Decel).start()
        }
        placeThumb(animate)
        paintTabs()
    }

    private fun paintTabs() {
        paintTab(wechatTab, wechatLabel, pay == 0)
        paintTab(alipayTab, alipayLabel, pay == 1)
    }

    private fun paintTab(box: LinearLayout, label: TextView, active: Boolean) {
        val p = Theme.palette
        label.setTextColor(if (active) p.textBright else p.textSecondary)
        label.typeface = sans(if (active) 650 else 550)
        box.background = pillRowBackground(p)
    }

    private fun pillRowBackground(p: ThemePalette): StateListDrawable {
        val pill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22f)
            setColor(p.rowFill)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pill)
            addState(intArrayOf(android.R.attr.state_hovered), pill)
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
    }

    fun paintSkin() {
        val p = Theme.palette
        closeBtn.background = Chip.glass(context, 16f)
        closeBtn.colorFilter = PorterDuffColorFilter(p.textSecondary, PorterDuff.Mode.SRC_IN)
        identityTitle.setTextColor(p.textBright)
        lead.setTextColor(p.textBright)
        thanks.setTextColor(p.textSecondary)

        payTrack.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(TRACK_H / 2f)
            setColor(if (p.isDark) 0x12FFFFFF else 0x1C787880)
            setStroke(max(1, (0.6f * density).roundToInt()), p.hairline)
        }
        thumbDrawable.setColor(if (p.isDark) 0x1BFFFFFF else 0xF0FFFFFF.toInt())
        thumbDrawable.setStroke(max(1, (0.6f * density).roundToInt()), if (p.isDark) 0x1CFFFFFF else 0x0F000000)

        for (cardView in arrayOf(wechatCard, alipayCard)) {
            cardView.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22f)
                setColor(Color.WHITE)
                setStroke(max(1, (0.6f * density).roundToInt()), 0x0D000000)
            }
            cardView.elevation = if (p.isDark) 0f else dp(3f)
        }

        divider.setBackgroundColor(p.hairline)
        xhsRow.background = pillRowBackground(p)
        xhsTitle.setTextColor(p.textBright)
        xhsChevron.colorFilter = PorterDuffColorFilter(p.textBright, PorterDuff.Mode.SRC_IN)
        xhsChevron.alpha = 0.62f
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
        val lp = card.layoutParams as? LayoutParams
        if (lp != null && lp.width != w) {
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
