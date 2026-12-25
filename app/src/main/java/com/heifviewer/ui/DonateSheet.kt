package com.heifviewer.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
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
 * 赞赏作者卡：顶部是作者心意，中间一条分段胶囊切换支付宝 / 微信个人付款码，底部是小红书私信入口。
 *
 * 壳和检查更新共用同一套：居中 [GlassCard] 毛玻璃 + 应用图标置顶 + 右上角圆形关闭。
 * 二维码保留纯白底保证可扫；卡片只放码，下方一枚「个人付款码」小标签，不重复品牌。
 */
class DonateSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        /** 作者小红书账号首页 */
        const val XHS_URL = "https://xhslink.com/o/2SFMmGvcozg"
        private const val CARD_PAD_H = 20f
        private const val QR_CARD_DP = 200f
        private const val QR_PAD = 8f
        private const val TRACK_H = 44f
        private const val TRACK_PAD = 3f
        private const val ALIPAY = 0xFF1677FF.toInt()
        private const val WECHAT = 0xFF07C160.toInt()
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
    private val thanks = TextView(context)

    private val payTrack = FrameLayout(context)
    private val payThumb = View(context)
    private val thumbDrawable = GradientDrawable()
    private val alipayTab = LinearLayout(context)
    private val wechatTab = LinearLayout(context)
    private val alipayBadge = TextView(context)
    private val wechatBadge = TextView(context)
    private val alipayLabel = TextView(context)
    private val wechatLabel = TextView(context)

    private val payStage = FrameLayout(context)
    private val alipayCard = FrameLayout(context)
    private val wechatCard = FrameLayout(context)
    private val alipayImg = ImageView(context)
    private val wechatImg = ImageView(context)
    private val hint = TextView(context)
    private val divider = View(context)
    private val xhsWrap = FrameLayout(context)
    private val xhsIcon = ImageView(context)
    private val xhsTitle = TextView(context)
    private val xhsSub = TextView(context)
    private val xhsChevron = ImageView(context)

    private var pay = 0
    private var thumbColor = ALIPAY
    private var thumbAnim: ValueAnimator? = null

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

        // 作者心意：图标、标题、两行有层级的文案
        hero.orientation = LinearLayout.VERTICAL
        hero.gravity = Gravity.CENTER_HORIZONTAL
        appIcon.setImageResource(R.drawable.ic_app_profile)
        appIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        appIcon.clipToOutline = true
        appIcon.outlineProvider = roundedOutline(dp(16f))
        appIcon.contentDescription = "HEIF PRO"
        hero.addView(appIcon, LinearLayout.LayoutParams(dp(60f).roundToInt(), dp(60f).roundToInt()))

        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.letterSpacing = 0.02f
        title.text = "赞赏作者"
        hero.addView(
            title,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(12f).roundToInt() }
        )

        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        subtitle.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        subtitle.gravity = Gravity.CENTER
        subtitle.includeFontPadding = false
        subtitle.text = "你按下快门的心情，值得被好好留住。"
        hero.addView(
            subtitle,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8f).roundToInt() }
        )

        thanks.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        thanks.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        thanks.gravity = Gravity.CENTER
        thanks.includeFontPadding = false
        thanks.text = "谢谢你的支持"
        hero.addView(
            thanks,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(5f).roundToInt() }
        )
        column.addView(hero, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 支付方式：一条分段胶囊轨道 + 品牌色滑块，两个等宽 tab
        payTrack.clipChildren = false
        payTrack.clipToPadding = false
        payTrack.setPadding(
            dp(TRACK_PAD).roundToInt(), dp(TRACK_PAD).roundToInt(),
            dp(TRACK_PAD).roundToInt(), dp(TRACK_PAD).roundToInt()
        )
        thumbDrawable.shape = GradientDrawable.RECTANGLE
        thumbDrawable.cornerRadius = dp((TRACK_H - TRACK_PAD * 2f) / 2f)
        thumbDrawable.setColor(ALIPAY)
        thumbDrawable.setStroke(max(1, (0.5f * density).roundToInt()), 0x33FFFFFF)
        payThumb.background = thumbDrawable
        payTrack.addView(payThumb, FrameLayout.LayoutParams(0, LayoutParams.MATCH_PARENT))

        buildPayTab(alipayTab, alipayBadge, alipayLabel, "支", "支付宝")
        buildPayTab(wechatTab, wechatBadge, wechatLabel, "微", "微信支付")
        alipayTab.setOnClickListener { selectPay(0) }
        wechatTab.setOnClickListener { selectPay(1) }
        payTrack.addView(alipayTab, FrameLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, Gravity.START))
        payTrack.addView(wechatTab, FrameLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, Gravity.START))
        // FrameLayout 里用左右两半：靠 onLayout 把宽度设成各占一半，并让滑块落到当前档位
        payTrack.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) {
                val half = ((r - l - dp(TRACK_PAD * 2f)) / 2f).roundToInt().coerceAtLeast(0)
                for (tab in arrayOf(alipayTab, wechatTab)) {
                    val lp = tab.layoutParams as FrameLayout.LayoutParams
                    if (lp.width != half) {
                        lp.width = half
                        tab.layoutParams = lp
                    }
                }
                alipayTab.translationX = 0f
                wechatTab.translationX = half.toFloat()
                placeThumb(animate = false)
            }
        }
        column.addView(
            payTrack,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(TRACK_H).roundToInt())
                .apply { topMargin = dp(18f).roundToInt() }
        )

        // 二维码：一次只露出一张，白底卡片只放码
        payStage.layoutParams = LinearLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, dp(QR_CARD_DP).roundToInt()
        ).apply { topMargin = dp(16f).roundToInt() }
        buildQrCard(alipayCard, alipayImg, R.drawable.donate_alipay, "支付宝个人付款码")
        buildQrCard(wechatCard, wechatImg, R.drawable.donate_wechat, "微信个人付款码")
        payStage.addView(alipayCard, FrameLayout.LayoutParams(dp(QR_CARD_DP).roundToInt(), dp(QR_CARD_DP).roundToInt(), Gravity.CENTER))
        payStage.addView(wechatCard, FrameLayout.LayoutParams(dp(QR_CARD_DP).roundToInt(), dp(QR_CARD_DP).roundToInt(), Gravity.CENTER))
        column.addView(payStage, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 二维码下方的小标签：只标「个人付款码」
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        hint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        hint.gravity = Gravity.CENTER
        hint.includeFontPadding = false
        hint.text = "个人付款码"
        hint.setPadding(dp(11f).roundToInt(), dp(5f).roundToInt(), dp(11f).roundToInt(), dp(5f).roundToInt())
        column.addView(
            hint,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(12f).roundToInt() }
        )

        divider.setBackgroundColor(Theme.palette.divider)
        column.addView(
            divider,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, max(1, dp(0.5f).roundToInt()))
                .apply {
                    topMargin = dp(18f).roundToInt()
                    bottomMargin = dp(12f).roundToInt()
                    leftMargin = dp(2f).roundToInt()
                    rightMargin = dp(2f).roundToInt()
                }
        )

        // 小红书入口：整行交给系统浏览器打开作者账号首页
        xhsWrap.isClickable = true
        xhsWrap.isFocusable = true
        xhsWrap.clipChildren = false
        xhsWrap.clipToPadding = false
        xhsWrap.contentDescription = "在小红书私信反馈问题"
        Press.attach(xhsWrap, ButtonKind.LIST_ROW)
        xhsWrap.setOnClickListener { openXhs() }

        xhsIcon.setImageResource(R.drawable.ic_xhs)
        xhsIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        xhsIcon.clipToOutline = true
        xhsIcon.outlineProvider = roundedOutline(dp(8f))
        xhsWrap.addView(
            xhsIcon,
            LayoutParams(dp(30f).roundToInt(), dp(30f).roundToInt(), Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { leftMargin = dp(12f).roundToInt() }
        )

        xhsTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        xhsTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        xhsTitle.includeFontPadding = false
        xhsTitle.gravity = Gravity.CENTER_VERTICAL
        xhsTitle.text = "私信反馈问题"
        xhsWrap.addView(
            xhsTitle,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER_VERTICAL)
                .apply {
                    leftMargin = dp(52f).roundToInt()
                    rightMargin = dp(76f).roundToInt()
                }
        )

        xhsSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        xhsSub.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        xhsSub.includeFontPadding = false
        xhsSub.gravity = Gravity.CENTER_VERTICAL
        xhsSub.text = "小红书"
        xhsWrap.addView(
            xhsSub,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT, Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { rightMargin = dp(29f).roundToInt() }
        )

        xhsChevron.setImageResource(R.drawable.ic_chevron_right)
        xhsChevron.scaleType = ImageView.ScaleType.FIT_CENTER
        xhsWrap.addView(
            xhsChevron,
            LayoutParams(dp(7f).roundToInt(), dp(12f).roundToInt(), Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { rightMargin = dp(13f).roundToInt() }
        )
        column.addView(
            xhsWrap,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(54f).roundToInt())
        )

        paintSkin()
        selectPay(0, animate = false)
        setOnClickListener { /* 卡片外由 scrim 接，这里只挡穿透 */ }
    }

    private fun buildPayTab(box: LinearLayout, badge: TextView, label: TextView, glyph: String, text: String) {
        box.orientation = LinearLayout.HORIZONTAL
        box.gravity = Gravity.CENTER
        box.isClickable = true
        box.isFocusable = true
        box.clipChildren = false
        box.clipToPadding = false
        Press.attach(box, ButtonKind.CHIP)

        badge.gravity = Gravity.CENTER
        badge.includeFontPadding = false
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        badge.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        badge.text = glyph
        badge.setTextColor(Color.WHITE)
        box.addView(badge, LinearLayout.LayoutParams(dp(18f).roundToInt(), dp(18f).roundToInt()))

        label.includeFontPadding = false
        label.isSingleLine = true
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        label.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        label.text = text
        box.addView(
            label,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(6f).roundToInt() }
        )
    }

    private fun buildQrCard(box: FrameLayout, img: ImageView, res: Int, desc: String) {
        box.clipChildren = false
        box.clipToPadding = false
        box.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22f)
            setColor(Color.WHITE)
            setStroke(max(1, (0.6f * density).roundToInt()), 0x14000000)
        }
        box.elevation = dp(10f)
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
        payThumb.animate().translationX(target).setDuration(210)
            .setInterpolator(Curves.Spring).start()
    }

    private fun applyThumbColor(color: Int) {
        thumbColor = color
        thumbDrawable.setColor(color)
    }

    private fun animateThumbColor(target: Int, animate: Boolean) {
        thumbAnim?.cancel()
        if (!animate || thumbColor == target) {
            applyThumbColor(target)
            return
        }
        val anim = ValueAnimator.ofObject(ArgbEvaluator(), thumbColor, target)
        anim.duration = 190
        anim.interpolator = Curves.Decel
        anim.addUpdateListener { applyThumbColor(it.animatedValue as Int) }
        thumbAnim = anim
        anim.start()
    }

    private fun selectPay(index: Int, animate: Boolean = true) {
        val changed = pay != index
        pay = index
        val show = if (index == 0) alipayCard else wechatCard
        val hide = if (index == 0) wechatCard else alipayCard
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
            show.translationY = dp(5f)
            show.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(220L).setInterpolator(Curves.Decel).start()
        }
        placeThumb(animate)
        animateThumbColor(if (index == 0) ALIPAY else WECHAT, animate)
        paintTabs()
    }

    private fun paintTabs() {
        val p = Theme.palette
        paintTab(alipayTab, alipayBadge, alipayLabel, pay == 0, ALIPAY, p)
        paintTab(wechatTab, wechatBadge, wechatLabel, pay == 1, WECHAT, p)
    }

    private fun paintTab(box: LinearLayout, badge: TextView, label: TextView, active: Boolean, brand: Int, p: ThemePalette) {
        if (active) {
            label.setTextColor(Color.WHITE)
            badge.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(5.5f)
                setColor(0x47FFFFFF)
            }
        } else {
            label.setTextColor(p.textSecondary)
            badge.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(5.5f)
                setColor(brand)
            }
        }
        if (box.background == null) box.background = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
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
        thanks.setTextColor(p.textFaint)
        payTrack.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(TRACK_H / 2f)
            setColor(p.trackFill)
            setStroke(max(1, (0.6f * density).roundToInt()), p.trackRim)
        }
        hint.setTextColor(p.textFaint)
        hint.background = Chip.glass(context, 12f)
        divider.setBackgroundColor(p.divider)
        xhsTitle.setTextColor(p.textBright)
        xhsSub.setTextColor(p.textFaint)
        xhsWrap.background = Chip.glass(context, 16f)
        xhsChevron.colorFilter = PorterDuffColorFilter(p.textSecondary, PorterDuff.Mode.SRC_IN)
        xhsChevron.alpha = 0.72f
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