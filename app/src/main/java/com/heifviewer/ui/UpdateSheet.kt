package com.heifviewer.ui

import android.content.Context
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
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
import com.heifviewer.update.UpdateCancelledException
import com.heifviewer.update.UpdateCenter
import com.heifviewer.update.UpdateHttpException
import com.heifviewer.update.UpdateManifest
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 「检查更新」浮层（2026-12 苹果式改版）：检查中 / 发现新版本 / 下载中 / 已是最新 /
 * 需要安装权限 / 连接失败 / 下载失败。
 *
 * 和 [DonateSheet] 共用一套外壳：24dp 应用图标 + 左对齐小号身份行 + 右上角圆形关闭 + 毛玻璃卡。
 * 所有状态左对齐；下载中隐藏左上身份行（只保留圆环包住的应用图标），且不显示关闭按钮。
 * 底部始终保留「百度云备用下载」入口行：发丝分割线 + 24dp 官方百度网盘图标 + 右箭头，
 * 按压衬底为 999px 大圆角胶囊。
 */
class UpdateSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private enum class Mode { CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, INSTALL_READY, NEED_PERMISSION, ERROR }

    private companion object {
        const val CARD_PAD_H = 20f
        const val GREEN_DARK = 0xFF30D158.toInt()
        const val GREEN_LIGHT = 0xFF34C759.toInt()
        const val AMBER_DARK = 0xFFFF9F0A.toInt()
        const val AMBER_LIGHT = 0xFFFF9500.toInt()
        const val BLUE_DARK = 0xFF0A84FF.toInt()
        const val BLUE_LIGHT = 0xFF007AFF.toInt()
    }

    /** 打开外部链接（百度网盘备用入口） */
    var onOpenUrl: ((String) -> Unit)? = null
    /** APK 下载并校验完成，交给 Activity 检查安装权限 / 拉起安装器 */
    var onReadyToInstall: ((File) -> Unit)? = null
    /** 用户点「前往设置」：Activity 跳到“安装未知应用”授权页 */
    var onRequestPermission: (() -> Unit)? = null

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

    private val checkingBlock = LinearLayout(context)
    private val spinner = SpinnerView(context)
    private val checkingText = TextView(context)

    private val availableBlock = LinearLayout(context)
    private val kicker = TextView(context)
    private val bigVer = TextView(context)
    private val meta = TextView(context)
    private val changelogSection = LinearLayout(context)
    private val changelogLine = View(context)
    private val changelogLabel = TextView(context)
    private val notesColumn = LinearLayout(context)

    private val dlBlock = LinearLayout(context)
    private val ring = RingView(context)
    private val dlIcon = ImageView(context)
    private val dlTitle = TextView(context)
    private val dlMeta = TextView(context)
    private val cancelLink = TextView(context)

    private val stateBlock = LinearLayout(context)
    private val stateHead = LinearLayout(context)
    private val stateBadge = FrameLayout(context)
    private val badgeIcon = ImageView(context)
    private val stateTitle = TextView(context)
    private val stateSub = TextView(context)

    private val actions = LinearLayout(context)
    private val primaryBtn = DialogButton(context)

    private val footerWrap = LinearLayout(context)
    private val footerLine = View(context)
    private val fallbackRow = LinearLayout(context)
    private val fallbackIcon = ImageView(context)
    private val fallbackTitle = TextView(context)
    private val fallbackChevron = ImageView(context)

    private var mode = Mode.CHECKING
    private var manifest: UpdateManifest? = null
    private var currentCode = 0
    private var currentVersionName = ""
    private var errorText = ""
    private var errorHasManifest = false
    private var downloadedBytes = 0L
    private var totalBytes = 0L
    private var fraction = 0f
    private var closing = false

    private var worker: Thread? = null
    @Volatile private var cancelRequested = false
    private var sessionId = 0

    init {
        visibility = GONE
        isClickable = true
        clipChildren = false

        scrim.setOnClickListener {
            if (mode != Mode.INSTALL_READY) dismiss()
        }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.elevation = dp(24f)
        addView(card, LayoutParams(context.dialogWidth(wide = true), LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // 内容层：右上角关闭浮在正文之上
        content.clipChildren = false
        content.clipToPadding = false
        column.orientation = LinearLayout.VERTICAL
        column.gravity = Gravity.START
        column.clipChildren = false
        column.clipToPadding = false
        column.setPadding(
            dp(CARD_PAD_H).roundToInt(), dp(22f).roundToInt(),
            dp(CARD_PAD_H).roundToInt(), dp(16f).roundToInt()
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

        // 顶部身份行：24dp 应用图标 + 小号「检查更新」，左对齐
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
            text = "检查更新"
            gravity = Gravity.CENTER_VERTICAL
        }
        identityRow.addView(
            identityTitle,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(8f).roundToInt() }
        )
        column.addView(identityRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(30f).roundToInt()))

        // 检查中：细圆环转圈 + 居中提示
        checkingBlock.orientation = LinearLayout.VERTICAL
        checkingBlock.gravity = Gravity.CENTER_HORIZONTAL
        checkingBlock.setPadding(0, dp(26f).roundToInt(), 0, dp(8f).roundToInt())
        checkingBlock.addView(spinner, LinearLayout.LayoutParams(dp(26f).roundToInt(), dp(26f).roundToInt()))
        checkingText.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = sans(450)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setLineSpacing(dp(2f), 1f)
        }
        checkingBlock.addView(
            checkingText,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(14f).roundToInt() }
        )
        column.addView(checkingBlock, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 发现新版本：左对齐版本信息 + 分割线更新内容
        availableBlock.orientation = LinearLayout.VERTICAL
        availableBlock.gravity = Gravity.START
        kicker.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = sans(600)
            includeFontPadding = false
            letterSpacing = 0.05f
            text = "发现新版本"
        }
        availableBlock.addView(kicker, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        bigVer.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = sans(650)
            includeFontPadding = false
            letterSpacing = -0.03f
            fontFeatureSettings = "tnum"
        }
        availableBlock.addView(
            bigVer,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(5f).roundToInt() }
        )
        meta.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = sans(450)
            includeFontPadding = false
            setLineSpacing(dp(2f), 1f)
        }
        availableBlock.addView(
            meta,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8f).roundToInt() }
        )

        changelogSection.orientation = LinearLayout.VERTICAL
        changelogLine.setBackgroundColor(Theme.palette.hairline)
        changelogSection.addView(
            changelogLine,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, max(1, dp(0.5f).roundToInt()))
        )
        changelogLabel.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = sans(650)
            includeFontPadding = false
            letterSpacing = 0.09f
            text = "更新内容"
        }
        changelogSection.addView(
            changelogLabel,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(16f).roundToInt() }
        )
        notesColumn.orientation = LinearLayout.VERTICAL
        changelogSection.addView(
            notesColumn,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(9f).roundToInt() }
        )
        availableBlock.addView(
            changelogSection,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(20f).roundToInt() }
        )
        column.addView(
            availableBlock,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(18f).roundToInt() }
        )

        // 下载中：圆环进度包住应用图标（不再重复左上角图标）
        dlBlock.orientation = LinearLayout.VERTICAL
        dlBlock.gravity = Gravity.CENTER_HORIZONTAL
        dlBlock.setPadding(0, dp(14f).roundToInt(), 0, 0)
        val ringWrap = FrameLayout(context)
        ringWrap.addView(ring, FrameLayout.LayoutParams(dp(92f).roundToInt(), dp(92f).roundToInt(), Gravity.CENTER))
        dlIcon.setImageResource(R.drawable.ic_app_profile)
        dlIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        dlIcon.clipToOutline = true
        dlIcon.outlineProvider = roundedOutline(dp(15f))
        ringWrap.addView(dlIcon, FrameLayout.LayoutParams(dp(56f).roundToInt(), dp(56f).roundToInt(), Gravity.CENTER))
        dlBlock.addView(ringWrap, LinearLayout.LayoutParams(dp(92f).roundToInt(), dp(92f).roundToInt()))
        dlTitle.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = sans(650)
            includeFontPadding = false
            gravity = Gravity.CENTER
            letterSpacing = -0.01f
        }
        dlBlock.addView(
            dlTitle,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(16f).roundToInt() }
        )
        dlMeta.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = sans(450)
            includeFontPadding = false
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        dlBlock.addView(
            dlMeta,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(7f).roundToInt() }
        )
        cancelLink.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = sans(650)
            includeFontPadding = false
            gravity = Gravity.CENTER
            isSingleLine = true
            text = "取消下载"
            contentDescription = "取消下载"
            setPadding(dp(14f).roundToInt(), 0, dp(14f).roundToInt(), 0)
            isClickable = true
            isFocusable = true
            Press.attach(this, ButtonKind.CHIP)
            setOnClickListener { cancelDownload() }
        }
        dlBlock.addView(
            cancelLink,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(36f).roundToInt())
                .apply { topMargin = dp(16f).roundToInt() }
        )
        column.addView(dlBlock, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 状态页：小状态圆点 + 左对齐标题 + 说明
        stateBlock.orientation = LinearLayout.VERTICAL
        stateBlock.gravity = Gravity.START
        stateHead.orientation = LinearLayout.HORIZONTAL
        stateHead.gravity = Gravity.CENTER_VERTICAL
        stateBadge.addView(badgeIcon, FrameLayout.LayoutParams(dp(12f).roundToInt(), dp(12f).roundToInt(), Gravity.CENTER))
        badgeIcon.scaleType = ImageView.ScaleType.FIT_CENTER
        stateHead.addView(stateBadge, LinearLayout.LayoutParams(dp(22f).roundToInt(), dp(22f).roundToInt()))
        stateTitle.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            typeface = sans(650)
            includeFontPadding = false
            letterSpacing = -0.02f
        }
        stateHead.addView(
            stateTitle,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(9f).roundToInt() }
        )
        stateBlock.addView(stateHead, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        stateSub.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = sans(450)
            includeFontPadding = false
            setLineSpacing(dp(2f), 1f)
        }
        stateBlock.addView(
            stateSub,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8f).roundToInt() }
        )
        column.addView(
            stateBlock,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(18f).roundToInt() }
        )

        // 主动作：唯一蓝胶囊
        actions.orientation = LinearLayout.VERTICAL
        actions.gravity = Gravity.START
        primaryBtn.variant = DialogButton.Variant.PRIMARY
        primaryBtn.text = "立即更新"
        actions.addView(primaryBtn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        column.addView(
            actions,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(22f).roundToInt() }
        )

        // 底部常驻入口：发丝分割线 + 百度网盘官方图标 + 右箭头（大圆角胶囊衬底）
        footerWrap.orientation = LinearLayout.VERTICAL
        footerLine.setBackgroundColor(Theme.palette.hairline)
        footerWrap.addView(
            footerLine,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, max(1, dp(0.5f).roundToInt()))
                .apply {
                    leftMargin = dp(2f).roundToInt()
                    rightMargin = dp(2f).roundToInt()
                }
        )
        fallbackRow.orientation = LinearLayout.HORIZONTAL
        fallbackRow.gravity = Gravity.CENTER_VERTICAL
        fallbackRow.setPadding(dp(8f).roundToInt(), 0, dp(8f).roundToInt(), 0)
        fallbackRow.isClickable = true
        fallbackRow.isFocusable = true
        fallbackRow.clipChildren = false
        fallbackRow.clipToPadding = false
        fallbackRow.contentDescription = "百度云备用下载"
        Press.attach(fallbackRow, ButtonKind.LIST_ROW)
        fallbackRow.setOnClickListener { openFallback() }

        fallbackIcon.setImageResource(R.drawable.ic_baidu_pan)
        fallbackIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        fallbackIcon.clipToOutline = true
        fallbackIcon.outlineProvider = roundedOutline(dp(7f))
        fallbackRow.addView(fallbackIcon, LinearLayout.LayoutParams(dp(24f).roundToInt(), dp(24f).roundToInt()))

        fallbackTitle.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = sans(550)
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            text = "百度云备用下载"
            isSingleLine = true
        }
        fallbackRow.addView(
            fallbackTitle,
            LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
                .apply { leftMargin = dp(9f).roundToInt() }
        )

        fallbackChevron.setImageResource(R.drawable.ic_chevron_right)
        fallbackChevron.scaleType = ImageView.ScaleType.FIT_CENTER
        fallbackRow.addView(
            fallbackChevron,
            LinearLayout.LayoutParams(dp(10f).roundToInt(), dp(16f).roundToInt())
                .apply { leftMargin = dp(6f).roundToInt() }
        )
        footerWrap.addView(
            fallbackRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(44f).roundToInt())
                .apply { topMargin = dp(6f).roundToInt() }
        )
        column.addView(
            footerWrap,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(18f).roundToInt() }
        )

        paintSkin()
    }

    private fun roundedOutline(radius: Float) = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }

    fun isOpen(): Boolean = visibility == VISIBLE

    private fun pillRowBackground(p: ThemePalette, radiusDp: Float): StateListDrawable {
        val pill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp)
            setColor(p.rowFill)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pill)
            addState(intArrayOf(android.R.attr.state_hovered), pill)
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
    }

    private fun orange(p: ThemePalette) = if (p.isDark) AMBER_DARK else AMBER_LIGHT
    private fun green(p: ThemePalette) = if (p.isDark) GREEN_DARK else GREEN_LIGHT

    private fun colored(text: CharSequence, color: Int, bold: Boolean = false, boldColor: Int = color): CharSequence {
        val sb = SpannableStringBuilder(text)
        if (bold) {
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(boldColor), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else {
            sb.setSpan(ForegroundColorSpan(color), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    private fun spanParts(parts: List<Pair<String, Boolean>>, normalColor: Int, boldColor: Int): CharSequence {
        val sb = SpannableStringBuilder()
        for ((text, bold) in parts) {
            val start = sb.length
            sb.append(text)
            val end = sb.length
            if (end > start) {
                if (bold) {
                    sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(boldColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                } else {
                    sb.setSpan(ForegroundColorSpan(normalColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        return sb
    }

    private fun checkingPhrase(p: ThemePalette): CharSequence =
        spanParts(listOf("正在从 " to false, "GitHub" to true, " 检查更新…" to false), p.textSecondary, p.textBright)

    fun paintSkin() {
        val p = Theme.palette
        closeBtn.background = Chip.glass(context, 16f)
        closeBtn.colorFilter = PorterDuffColorFilter(p.textSecondary, PorterDuff.Mode.SRC_IN)
        identityTitle.setTextColor(p.textBright)

        spinner.accentColor = p.accent
        spinner.invalidate()
        checkingText.text = checkingPhrase(p)

        kicker.setTextColor(p.textFaint)
        bigVer.setTextColor(p.textBright)
        meta.setTextColor(p.textSecondary)
        changelogLine.setBackgroundColor(p.hairline)
        changelogLabel.setTextColor(p.textFaint)
        paintNotesColors(p)

        dlTitle.setTextColor(p.textBright)
        dlMeta.setTextColor(p.textSecondary)
        cancelLink.setTextColor(p.accent)
        cancelLink.background = pillRowBackground(p, 18f)

        stateTitle.setTextColor(p.textBright)
        stateSub.setTextColor(p.textSecondary)
        primaryBtn.applySkin()

        ring.trackColor = p.trackFill
        ring.fillColor = p.accent
        ring.invalidate()

        footerLine.setBackgroundColor(p.hairline)
        fallbackRow.background = pillRowBackground(p, 22f)
        fallbackTitle.setTextColor(p.textBright)
        fallbackChevron.colorFilter = PorterDuffColorFilter(p.textBright, PorterDuff.Mode.SRC_IN)
        fallbackChevron.alpha = 0.62f

        scrim.setBackgroundColor(Color.argb(p.scrim, 0, 0, 0))
        card.applyGlassSkin(26f)
        paintStateBadge()
    }

    private fun paintNotesColors(p: ThemePalette) {
        for (i in 0 until notesColumn.childCount) {
            val row = notesColumn.getChildAt(i) as? LinearLayout ?: continue
            val dot = row.getChildAt(0)
            val text = row.getChildAt(1) as? TextView
            if (dot?.background is GradientDrawable) {
                (dot.background as GradientDrawable).setColor(p.textFaint)
            }
            text?.setTextColor(p.textSecondary)
        }
    }

    private fun paintStateBadge() {
        val p = Theme.palette
        val color = when (mode) {
            Mode.UP_TO_DATE -> green(p)
            Mode.NEED_PERMISSION -> p.accent
            else -> orange(p)
        }
        stateBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        badgeIcon.colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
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

    private val refreshBackdrop = Runnable {
        if (visibility == VISIBLE) {
            card.attachBackdrop(parent as ViewGroup?, exclude = this)
        }
    }

    fun open(backdropRoot: ViewGroup?) {
        if (visibility == VISIBLE) return
        closing = false
        cancelWork()
        manifest = null
        errorText = ""
        errorHasManifest = false
        downloadedBytes = 0L
        totalBytes = 0L
        fraction = 0f
        val inst = UpdateCenter.installedVersion(context)
        currentCode = inst.versionCode
        currentVersionName = inst.versionName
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
        removeCallbacks(refreshBackdrop)
        postDelayed(refreshBackdrop, 190L)
        startCheck()
    }

    fun dismiss() {
        if (visibility != VISIBLE) return
        if (closing) return
        closing = true
        cancelWork()
        removeCallbacks(refreshBackdrop)
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.animate().alpha(0f).setDuration(180).setInterpolator(Curves.Decel).start()
        card.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(180)
            .setInterpolator(Curves.Decel)
            .withEndAction {
                if (closing) {
                    visibility = GONE
                    closing = false
                    alpha = 1f
                    card.alpha = 1f
                    card.scaleX = 1f
                    card.scaleY = 1f
                    scrim.alpha = 1f
                    card.releaseBackdrop()
                }
            }.start()
    }

    fun closeQuietly() {
        if (visibility != VISIBLE) return
        closing = true
        cancelWork()
        removeCallbacks(refreshBackdrop)
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.animate().alpha(0f).setDuration(150).start()
        card.animate().alpha(0f).setDuration(150).withEndAction {
            visibility = GONE
            closing = false
            alpha = 1f
            card.alpha = 1f
            card.scaleX = 1f
            card.scaleY = 1f
            scrim.alpha = 1f
            card.releaseBackdrop()
        }.start()
    }

    /** APK 已下载并校验通过，但系统还没授予「安装未知应用」权限 */
    fun showNeedPermission() {
        if (visibility != VISIBLE) return
        mode = Mode.NEED_PERMISSION
        render()
    }

    private fun cancelWork() {
        cancelRequested = true
        worker?.interrupt()
        worker = null
        sessionId++
    }

    private fun postFor(id: Int, action: () -> Unit) {
        post {
            if (id == sessionId && visibility == VISIBLE && !closing) action()
        }
    }

    private fun startCheck() {
        cancelWork()
        cancelRequested = false
        val id = sessionId
        manifest = null
        errorText = ""
        errorHasManifest = false
        mode = Mode.CHECKING
        render()
        val t = Thread {
            try {
                val m = UpdateCenter.fetchManifest(context)
                postFor(id) {
                    manifest = m
                    mode = if (m.versionCode > currentCode) Mode.AVAILABLE else Mode.UP_TO_DATE
                    render()
                }
            } catch (e: Throwable) {
                if (e is UpdateCancelledException) return@Thread
                postFor(id) {
                    if (e is UpdateHttpException && e.code == 404) {
                        errorText = ""
                        errorHasManifest = false
                        mode = Mode.UP_TO_DATE
                    } else {
                        errorText = UpdateCenter.describeError(e, downloading = false)
                        errorHasManifest = false
                        mode = Mode.ERROR
                    }
                    render()
                }
            }
        }
        t.isDaemon = true
        worker = t
        t.start()
    }

    private fun startDownload() {
        val m = manifest ?: return
        cancelWork()
        cancelRequested = false
        val id = sessionId
        downloadedBytes = 0L
        totalBytes = m.sizeBytes
        fraction = 0f
        mode = Mode.DOWNLOADING
        render()
        val t = Thread {
            try {
                val file = UpdateCenter.downloadApk(
                    context = context,
                    manifest = m,
                    onProgress = { done, total ->
                        postFor(id) {
                            if (mode == Mode.DOWNLOADING) {
                                downloadedBytes = done
                                if (total > 0) totalBytes = total
                                fraction = if (totalBytes > 0) {
                                    (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                } else 0f
                                renderProgress()
                            }
                        }
                    },
                    cancelled = { cancelRequested || Thread.currentThread().isInterrupted }
                )
                postFor(id) {
                    if (mode == Mode.DOWNLOADING || mode == Mode.INSTALL_READY) {
                        downloadedBytes = file.length()
                        if (totalBytes <= 0) totalBytes = file.length()
                        fraction = 1f
                        mode = Mode.INSTALL_READY
                        render()
                        onReadyToInstall?.invoke(file)
                    }
                }
            } catch (e: Throwable) {
                if (e is UpdateCancelledException) return@Thread
                postFor(id) {
                    errorText = UpdateCenter.describeError(e, downloading = true)
                    errorHasManifest = true
                    mode = Mode.ERROR
                    render()
                }
            }
        }
        t.isDaemon = true
        worker = t
        t.start()
    }

    private fun cancelDownload() {
        cancelWork()
        cancelRequested = false
        mode = Mode.AVAILABLE
        downloadedBytes = 0L
        fraction = 0f
        render()
    }

    private fun fallbackUrl(): String {
        return manifest?.fallbackUrl?.takeIf { it.isNotBlank() }
            ?: UpdateCenter.configuredFallbackUrl()
    }

    private fun openFallback() {
        val url = fallbackUrl()
        if (url.isEmpty()) return
        closeQuietly()
        onOpenUrl?.invoke(url)
    }

    private fun buildNotes(notes: String) {
        notesColumn.removeAllViews()
        val p = Theme.palette
        val lines = notes.lines()
            .map { it.trim().trimStart('•', '·', '-', ' ').trim() }
            .filter { it.isNotEmpty() }
        lines.forEachIndexed { index, line ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(p.textFaint)
                }
            }
            row.addView(
                dot,
                LinearLayout.LayoutParams(dp(4f).roundToInt(), dp(4f).roundToInt())
                    .apply { topMargin = dp(7f).roundToInt() }
            )
            val tv = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = sans(450)
                includeFontPadding = false
                setLineSpacing(dp(2f), 1f)
                setTextColor(p.textSecondary)
                text = line
            }
            row.addView(
                tv,
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                    .apply { leftMargin = dp(10f).roundToInt() }
            )
            notesColumn.addView(
                row,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                    .apply { if (index < lines.lastIndex) bottomMargin = dp(7f).roundToInt() }
            )
        }
    }

    private fun render() {
        val p = Theme.palette
        val m = manifest
        val showAvailable = mode == Mode.AVAILABLE
        val showDownloading = mode == Mode.DOWNLOADING || mode == Mode.INSTALL_READY
        val showState = mode == Mode.UP_TO_DATE || mode == Mode.NEED_PERMISSION || mode == Mode.ERROR

        identityRow.visibility = if (showDownloading) GONE else VISIBLE
        closeBtn.visibility = if (showDownloading) INVISIBLE else VISIBLE
        checkingBlock.visibility = if (mode == Mode.CHECKING) VISIBLE else GONE
        availableBlock.visibility = if (showAvailable) VISIBLE else GONE

        val notes = m?.notes?.trim().orEmpty()
        if (showAvailable && notes.isNotEmpty()) {
            buildNotes(notes)
            changelogSection.visibility = VISIBLE
        } else {
            changelogSection.visibility = GONE
        }

        dlBlock.visibility = if (showDownloading) VISIBLE else GONE
        stateBlock.visibility = if (showState) VISIBLE else GONE

        paintSkin()

        if (showAvailable) {
            bigVer.text = m?.versionName.orEmpty()
            val size = m?.sizeBytes ?: 0L
            val metaText = if (size > 0) " · ${formatBytes(size)}" else ""
            meta.text = spanParts(
                listOf("GitHub Releases" to true, metaText to false),
                p.textSecondary, p.textBright
            )
        }

        if (showDownloading) {
            dlTitle.text = "正在从 GitHub 下载 ${m?.versionName.orEmpty()}".trim()
            ring.fraction = if (mode == Mode.INSTALL_READY) 1f else fraction
            ring.invalidate()
            dlMeta.text = downloadMetaText()
        }

        if (showState) {
            when (mode) {
                Mode.UP_TO_DATE -> {
                    badgeIcon.setImageResource(R.drawable.ic_sf_checkmark)
                    stateTitle.text = "已是最新版本"
                    val ver = currentVersionName.ifEmpty { "—" }
                    stateSub.text = spanParts(
                        listOf("当前 " to false, ver to true, " · 来自 GitHub Releases" to false),
                        p.textSecondary, p.textBright
                    )
                }
                Mode.NEED_PERMISSION -> {
                    badgeIcon.setImageResource(R.drawable.ic_sf_lock_open_fill)
                    stateTitle.text = "需要安装权限"
                    stateSub.text = "允许安装未知应用后自动继续"
                }
                else -> {
                    badgeIcon.setImageResource(R.drawable.ic_sf_exclamationmark)
                    stateTitle.text = if (errorHasManifest) "GitHub 下载失败" else "无法连接 GitHub"
                    stateSub.text = if (errorHasManifest) {
                        "下载中断，可改用百度云备用下载"
                    } else {
                        "请检查网络，或使用下方百度云备用下载"
                    }
                }
            }
        }

        var primaryText: String? = null
        var primaryClick: (() -> Unit)? = null
        when (mode) {
            Mode.AVAILABLE -> {
                primaryText = "立即更新"
                primaryClick = { startDownload() }
            }
            Mode.NEED_PERMISSION -> {
                primaryText = "前往设置"
                primaryClick = { onRequestPermission?.invoke() }
            }
            Mode.ERROR -> {
                primaryText = "重试"
                primaryClick = {
                    if (errorHasManifest && manifest != null) startDownload() else startCheck()
                }
            }
            else -> Unit
        }

        if (primaryText == null) {
            actions.visibility = GONE
        } else {
            actions.visibility = VISIBLE
            primaryBtn.text = primaryText
            primaryBtn.setOnClickListener { primaryClick?.invoke() }
            primaryBtn.applySkin()
        }
        // 底部入口在所有状态常驻
        footerWrap.visibility = VISIBLE
        footerWrap.setOnClickListener(null)
        fallbackRow.setOnClickListener { openFallback() }
        paintStateBadge()
    }

    private fun renderProgress() {
        if (mode != Mode.DOWNLOADING) return
        ring.fraction = fraction
        ring.invalidate()
        dlMeta.text = downloadMetaText()
    }

    private fun downloadMetaText(): String {
        val done = formatBytes(downloadedBytes)
        val total = formatBytes(totalBytes)
        val pct = (fraction * 100f).toInt().coerceIn(0, 100)
        return "$done / $total · $pct%"
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) {
            String.format(Locale.US, "%.1f MB", mb)
        } else {
            "${(bytes / 1024L).coerceAtLeast(1L)} KB"
        }
    }

    override fun onDetachedFromWindow() {
        cancelWork()
        removeCallbacks(refreshBackdrop)
        card.releaseBackdrop()
        super.onDetachedFromWindow()
    }

    /** 检查中：2.6dp 细圆环 + 蓝色圆头弧，匀速旋转 */
    private class SpinnerView(context: Context) : View(context) {
        var accentColor: Int = 0xFF0A84FF.toInt()
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * density
            strokeCap = Paint.Cap.ROUND
        }
        private var angle = 0f
        private val anim = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 850L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                angle = it.animatedValue as Float
                invalidate()
            }
        }

        init {
            addOnAttachStateChangeListener(object : OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (!anim.isStarted) anim.start()
                }
                override fun onViewDetachedFromWindow(v: View) {
                    anim.cancel()
                }
            })
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val inset = paint.strokeWidth / 2f
            val r = (minOf(w, h) - paint.strokeWidth) / 2f
            val cx = w / 2f
            val cy = h / 2f
            paint.color = accentColor
            paint.alpha = 66
            canvas.drawCircle(cx, cy, r, paint)
            paint.alpha = 255
            canvas.drawArc(cx - r, cy - r, cx + r, cy + r, -90f + angle, 82f, false, paint)
        }
    }

    /** 下载中环形进度：4.5dp 圆环 + 圆头进度弧 */
    private class RingView(context: Context) : View(context) {
        var fraction: Float = 0f
        var trackColor: Int = 0xFF2C2C2E.toInt()
        var fillColor: Int = 0xFF0A84FF.toInt()
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.5f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val inset = paint.strokeWidth / 2f
            rect.set(inset, inset, w - inset, h - inset)
            paint.color = trackColor
            canvas.drawArc(rect, 0f, 360f, false, paint)
            val f = fraction.coerceIn(0f, 1f)
            if (f > 0f) {
                paint.color = fillColor
                canvas.drawArc(rect, -90f, 360f * f, false, paint)
            }
        }
    }
}
