package com.heifviewer.ui

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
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
import android.widget.Toast
import com.heifviewer.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 赞赏作者卡（2026-12 苹果式改版）：顶部为小号身份行「谢谢你的支持」+ 居中主文案，
 * 中间是中性分段胶囊切换微信赞赏码 / 支付宝赞赏码，白卡内含扫一扫提示，
 * 下方是保存二维码按钮，底部为分割线 + 私信反馈入口行。
 *
 * 壳和检查更新共用：居中 [GlassCard] 毛玻璃 + 右上角圆形关闭。
 * 二维码保留纯白底保证可扫；白卡内只放码与「扫一扫 → 相册选码」提示。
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
    private val saveQrBtn = TextView(context)

    private val divider = View(context)
    private val xhsRow = LinearLayout(context)
    private val xhsIcon = ImageView(context)
    private val xhsTitle = TextView(context)
    private val xhsChevron = ImageView(context)

    /** 0 = 微信支付（左，默认），1 = 支付宝（右） */
    private var pay = 0
    private var saveFeedbackToken = 0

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

        // 顶部身份行：24dp 应用图标 + 小号「谢谢你的支持」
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
            text = "谢谢你的支持"
            gravity = Gravity.CENTER_VERTICAL
        }
        identityRow.addView(
            identityTitle,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(8f).roundToInt() }
        )
        column.addView(identityRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(30f).roundToInt()))

        // 主文案：居中、常规字重，位于支付 Tab 上方
        hero.orientation = LinearLayout.VERTICAL
        hero.gravity = Gravity.CENTER_HORIZONTAL
        lead.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            typeface = sans(400)
            includeFontPadding = false
            letterSpacing = -0.02f
            setLineSpacing(dp(3f), 1f)
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            text = "你按下快门的现场\n值得被更好呈现"
        }
        hero.addView(lead, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        column.addView(
            hero,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(14f).roundToInt() }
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
                .apply { topMargin = dp(14f).roundToInt() }
        )

        // 二维码：通栏白卡，高度固定 200dp，码下内嵌扫一扫相册提示
        payStage.clipChildren = false
        payStage.clipToPadding = false
        buildQrCard(wechatCard, wechatImg, R.drawable.donate_wechat, "微信赞赏码", "微信扫一扫 → 相册选码")
        buildQrCard(alipayCard, alipayImg, R.drawable.donate_alipay, "支付宝付款码", "支付宝扫一扫 → 相册选码")
        payStage.addView(wechatCard, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        payStage.addView(alipayCard, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        column.addView(
            payStage,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(QR_CARD_DP).roundToInt())
                .apply { topMargin = dp(12f).roundToInt() }
        )

        // 保存二维码：通栏毛玻璃胶囊，保存当前支付方式的纯二维码到相册
        saveQrBtn.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = sans(560)
            includeFontPadding = false
            letterSpacing = -0.01f
            gravity = Gravity.CENTER
            isSingleLine = true
            text = "保存二维码"
            contentDescription = "保存二维码到相册"
            isClickable = true
            isFocusable = true
            Press.attach(this, ButtonKind.LIST_ROW)
            setOnClickListener { saveCurrentQr() }
        }
        column.addView(
            saveQrBtn,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(44f).roundToInt())
                .apply { topMargin = dp(12f).roundToInt() }
        )

        // 底部入口：发丝分割线 + 大圆角胶囊行的「私信反馈问题」
        divider.setBackgroundColor(Theme.palette.hairline)
        column.addView(
            divider,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, max(1, dp(0.5f).roundToInt()))
                .apply {
                    topMargin = dp(16f).roundToInt()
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

    private fun buildQrCard(box: FrameLayout, img: ImageView, res: Int, desc: String, hintText: String) {
        box.clipChildren = false
        box.clipToPadding = false
        img.setImageResource(res)
        img.scaleType = ImageView.ScaleType.FIT_CENTER
        img.contentDescription = desc
        img.setBackgroundColor(Color.WHITE)
        // 下方留出提示文字高度：提示贴白卡底部，二维码在其上方居中
        val hintBottom = dp(10f).roundToInt()
        val hintGap = dp(6f).roundToInt()
        val hintHeight = dp(15f).roundToInt()
        box.addView(
            img,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
                .apply {
                    setMargins(
                        dp(QR_PAD).roundToInt(), dp(12f).roundToInt(),
                        dp(QR_PAD).roundToInt(), hintBottom + hintHeight + hintGap
                    )
                }
        )
        val hint = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = sans(500)
            includeFontPadding = false
            setTextColor(0xFF8E8E93.toInt())
            gravity = Gravity.CENTER
            isSingleLine = true
            text = hintText
        }
        box.addView(
            hint,
            FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = hintBottom }
        )
    }

    /** 保存当前支付方式的纯二维码图片到系统相册（Pictures/HEIF PRO） */
    private fun saveCurrentQr() {
        val appCtx = context.applicationContext
        val isWechat = pay == 0
        val res = if (isWechat) R.drawable.donate_wechat else R.drawable.donate_alipay
        val label = if (isWechat) "微信赞赏码" else "支付宝赞赏码"
        Thread {
            val ok = runCatching { saveQrToGallery(appCtx, res, label) }.getOrDefault(false)
            Handler(Looper.getMainLooper()).post {
                if (ok) {
                    val token = ++saveFeedbackToken
                    saveQrBtn.text = "已保存到相册"
                    saveQrBtn.postDelayed({
                        if (token == saveFeedbackToken) saveQrBtn.text = "保存二维码"
                    }, 1200L)
                } else {
                    Toast.makeText(appCtx, "保存二维码失败", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun saveQrToGallery(ctx: Context, res: Int, label: String): Boolean {
        val src = BitmapFactory.decodeResource(ctx.resources, res) ?: return false
        val bmp = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            drawColor(Color.WHITE)
            drawBitmap(src, 0f, 0f, null)
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "HEIF PRO_${label}_$stamp.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/HEIF PRO")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            src.recycle()
            bmp.recycle()
            return false
        }
        var ok = false
        try {
            resolver.openOutputStream(uri)?.use { out ->
                ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (ok) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
        } catch (_: Throwable) {
            ok = false
        } finally {
            if (!ok) runCatching { resolver.delete(uri, null, null) }
            src.recycle()
            bmp.recycle()
        }
        return ok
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

        saveQrBtn.setTextColor(p.textBright)
        saveQrBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22f)
            setColor(p.trackFill)
            setStroke(max(1, (0.6f * density).roundToInt()), p.trackRim)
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
