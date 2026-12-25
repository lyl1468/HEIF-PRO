package com.heifviewer.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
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
import android.widget.ProgressBar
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
 * 「检查更新」浮层：检查中 / 发现新版本 / 下载中 / 已是最新 / 需要安装权限 / 失败。
 *
 * 和 [DonateSheet] 共用一套 iOS 卡片外壳：应用图标置顶 + 右上角圆形关闭 + 毛玻璃卡。
 * 网络请求和 APK 下载在工作线程；下载完成后权限检查与拉起系统安装器交给 Activity。
 */
class UpdateSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private enum class Mode { CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, INSTALL_READY, NEED_PERMISSION, ERROR }

    private companion object {
        const val CARD_PAD_H = 20f
        const val BLUE = 0xFF0A84FF.toInt()
        const val AMBER = 0xFFFF9F0A.toInt()
    }

    /** 打开外部链接（百度网盘备用入口） */
    var onOpenUrl: ((String) -> Unit)? = null
    /** APK 下载并校验完成，交给 Activity 检查安装权限 / 拉起安装器 */
    var onReadyToInstall: ((File) -> Unit)? = null
    /** 用户点「前往设置」：Activity 跳到“安装未知应用”授权页 */
    var onRequestPermission: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val scrim = View(context)
    private val card = GlassCard(context)
    private val closeBtn = TextView(context)
    private val topbar = LinearLayout(context)
    private val appIcon = ImageView(context)
    private val brandCol = LinearLayout(context)
    private val appName = TextView(context)
    private val sourceLabel = TextView(context)

    private val checkingBlock = LinearLayout(context)
    private val spinner = ProgressBar(context)

    private val availableBlock = LinearLayout(context)
    private val eyebrow = TextView(context)
    private val bigVer = TextView(context)
    private val metaPill = TextView(context)
    private val changelogBox = LinearLayout(context)
    private val changelogTitle = TextView(context)
    private val notesText = TextView(context)

    private val dlBlock = LinearLayout(context)
    private val ring = RingView(context)
    private val dlIcon = ImageView(context)
    private val dlTitle = TextView(context)
    private val dlMeta = TextView(context)

    private val stateBlock = LinearLayout(context)
    private val stateBadge = FrameLayout(context)
    private val badgeIcon = ImageView(context)
    private val seal = SealView(context)
    private val stateTitle = TextView(context)
    private val stateSub = TextView(context)

    private val actions = LinearLayout(context)
    private val primaryBtn = DialogButton(context)
    private val backupBtn = DialogButton(context)
    private val cancelBtn = DialogButton(context)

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

        val content = FrameLayout(context)
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(CARD_PAD_H).roundToInt(), dp(20f).roundToInt(), dp(CARD_PAD_H).roundToInt(), dp(20f).roundToInt())
        }
        content.addView(column, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(content, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 右上角圆形关闭
        closeBtn.gravity = Gravity.CENTER
        closeBtn.includeFontPadding = false
        closeBtn.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_close_x, 0, 0, 0)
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

        // 顶栏：应用图标 + 应用名
        topbar.orientation = LinearLayout.HORIZONTAL
        topbar.gravity = Gravity.CENTER_VERTICAL
        appIcon.setImageResource(R.drawable.ic_app_profile)
        appIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        appIcon.clipToOutline = true
        appIcon.outlineProvider = roundedOutline(dp(11f))
        topbar.addView(appIcon, LinearLayout.LayoutParams(dp(40f).roundToInt(), dp(40f).roundToInt()))
        brandCol.orientation = LinearLayout.VERTICAL
        brandCol.gravity = Gravity.CENTER_VERTICAL
        appName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        appName.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        appName.includeFontPadding = false
        appName.text = "HEIF PRO"
        brandCol.addView(appName, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        // 来源说明常驻顶栏：明确更新来自 GitHub Releases
        sourceLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        sourceLabel.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        sourceLabel.includeFontPadding = false
        sourceLabel.text = "更新源 · GitHub Releases"
        brandCol.addView(
            sourceLabel,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(3f).roundToInt() }
        )
        topbar.addView(
            brandCol,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { leftMargin = dp(10f).roundToInt() }
        )
        column.addView(
            topbar,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { rightMargin = dp(40f).roundToInt() }
        )

        // 检查中：简单转圈，不撑高
        checkingBlock.orientation = LinearLayout.VERTICAL
        checkingBlock.gravity = Gravity.CENTER_HORIZONTAL
        spinner.indeterminateTintList = ColorStateList.valueOf(BLUE)
        checkingBlock.addView(spinner, LinearLayout.LayoutParams(dp(28f).roundToInt(), dp(28f).roundToInt()))
        val checkingText = TextView(context).apply {
            textSize = 12.5f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(Theme.palette.textSecondary)
            text = "正在从 GitHub 检查更新…"
        }
        checkingBlock.addView(
            checkingText,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10f).roundToInt() }
        )
        column.addView(
            checkingBlock,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(18f).roundToInt() }
        )

        // 发现新版本：眉题、版本号、大小胶囊
        availableBlock.orientation = LinearLayout.VERTICAL
        availableBlock.gravity = Gravity.CENTER_HORIZONTAL
        eyebrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        eyebrow.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        eyebrow.includeFontPadding = false
        eyebrow.letterSpacing = 0.1f
        eyebrow.gravity = Gravity.CENTER
        eyebrow.text = "GitHub 发现新版本"
        availableBlock.addView(eyebrow, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        bigVer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 31f)
        bigVer.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        bigVer.includeFontPadding = false
        bigVer.letterSpacing = -0.02f
        bigVer.gravity = Gravity.CENTER
        availableBlock.addView(
            bigVer,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(7f).roundToInt() }
        )
        metaPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        metaPill.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        metaPill.includeFontPadding = false
        metaPill.gravity = Gravity.CENTER
        metaPill.setPadding(dp(11f).roundToInt(), dp(6f).roundToInt(), dp(11f).roundToInt(), dp(6f).roundToInt())
        metaPill.fontFeatureSettings = "tnum"
        availableBlock.addView(
            metaPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10f).roundToInt() }
        )
        column.addView(
            availableBlock,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(16f).roundToInt() }
        )

        // 更新内容分组
        changelogBox.orientation = LinearLayout.VERTICAL
        changelogBox.setPadding(dp(14f).roundToInt(), dp(12f).roundToInt(), dp(14f).roundToInt(), dp(12f).roundToInt())
        changelogTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        changelogTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        changelogTitle.includeFontPadding = false
        changelogTitle.letterSpacing = 0.1f
        changelogTitle.text = "更新内容"
        changelogBox.addView(changelogTitle, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        notesText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        notesText.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        notesText.includeFontPadding = false
        notesText.setLineSpacing(dp(3f), 1f)
        notesText.gravity = Gravity.START
        changelogBox.addView(
            notesText,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8f).roundToInt() }
        )
        column.addView(
            changelogBox,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(16f).roundToInt() }
        )

        // 下载中：环形进度包住应用图标
        dlBlock.orientation = LinearLayout.VERTICAL
        dlBlock.gravity = Gravity.CENTER_HORIZONTAL
        val ringWrap = FrameLayout(context)
        ringWrap.addView(ring, FrameLayout.LayoutParams(dp(92f).roundToInt(), dp(92f).roundToInt(), Gravity.CENTER))
        dlIcon.setImageResource(R.drawable.ic_app_profile)
        dlIcon.scaleType = ImageView.ScaleType.CENTER_CROP
        dlIcon.clipToOutline = true
        dlIcon.outlineProvider = roundedOutline(dp(15f))
        ringWrap.addView(dlIcon, FrameLayout.LayoutParams(dp(58f).roundToInt(), dp(58f).roundToInt(), Gravity.CENTER))
        dlBlock.addView(ringWrap, LinearLayout.LayoutParams(dp(92f).roundToInt(), dp(92f).roundToInt()))
        dlTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
        dlTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        dlTitle.includeFontPadding = false
        dlTitle.gravity = Gravity.CENTER
        dlBlock.addView(
            dlTitle,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(15f).roundToInt() }
        )
        dlMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        dlMeta.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        dlMeta.includeFontPadding = false
        dlMeta.gravity = Gravity.CENTER
        dlMeta.fontFeatureSettings = "tnum"
        dlBlock.addView(
            dlMeta,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(7f).roundToInt() }
        )
        column.addView(
            dlBlock,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(24f).roundToInt() }
        )

        // 状态页：对勾 / 权限 / 警告
        stateBlock.orientation = LinearLayout.VERTICAL
        stateBlock.gravity = Gravity.CENTER_HORIZONTAL
        seal.visibility = GONE
        stateBlock.addView(seal, LinearLayout.LayoutParams(dp(66f).roundToInt(), dp(66f).roundToInt()))
        stateBadge.visibility = GONE
        stateBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(19f)
            setColor(0x1F0A84FF)
            setStroke(max(1, (0.6f * density).roundToInt()), 0x14000000)
        }
        badgeIcon.scaleType = ImageView.ScaleType.FIT_CENTER
        stateBadge.addView(badgeIcon, FrameLayout.LayoutParams(dp(34f).roundToInt(), dp(34f).roundToInt(), Gravity.CENTER))
        stateBlock.addView(stateBadge, LinearLayout.LayoutParams(dp(64f).roundToInt(), dp(64f).roundToInt()))
        stateTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
        stateTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        stateTitle.includeFontPadding = false
        stateTitle.gravity = Gravity.CENTER
        stateBlock.addView(
            stateTitle,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(16f).roundToInt() }
        )
        stateSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        stateSub.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        stateSub.includeFontPadding = false
        stateSub.gravity = Gravity.CENTER
        stateSub.setLineSpacing(dp(2f), 1f)
        stateBlock.addView(
            stateSub,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(7f).roundToInt() }
        )
        column.addView(
            stateBlock,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(24f).roundToInt() }
        )

        // 动作区：主按钮 + 常驻「百度云备用下载」+ 轻量取消
        actions.orientation = LinearLayout.VERTICAL
        actions.gravity = Gravity.CENTER_HORIZONTAL
        primaryBtn.variant = DialogButton.Variant.PRIMARY
        primaryBtn.text = "立即更新"
        actions.addView(primaryBtn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        // 百度云备用通道在所有状态下都保留
        backupBtn.variant = DialogButton.Variant.GLASS
        backupBtn.text = "百度云备用下载"
        backupBtn.setOnClickListener { openFallback() }
        actions.addView(
            backupBtn,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8f).roundToInt() }
        )
        cancelBtn.variant = DialogButton.Variant.TEXT
        cancelBtn.setPadding(dp(14f).roundToInt(), 0, dp(14f).roundToInt(), 0)
        actions.addView(
            cancelBtn,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(2f).roundToInt() }
        )
        column.addView(
            actions,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(16f).roundToInt() }
        )

        paintSkin()
    }

    private fun roundedOutline(radius: Float) = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }

    fun isOpen(): Boolean = visibility == VISIBLE

    fun paintSkin() {
        val p = Theme.palette
        closeBtn.background = Chip.glass(context, 16f)
        closeBtn.setTextColor(p.textSecondary)
        closeBtn.compoundDrawables.forEach { d ->
            d?.colorFilter = PorterDuffColorFilter(p.textSecondary, PorterDuff.Mode.SRC_IN)
        }
        appName.setTextColor(p.textBright)
        sourceLabel.setTextColor(p.textSecondary)
        eyebrow.setTextColor(p.accent)
        bigVer.setTextColor(p.textBright)
        metaPill.setTextColor(p.textSecondary)
        metaPill.background = Chip.glass(context, 999f)
        changelogTitle.setTextColor(p.textFaint)
        notesText.setTextColor(p.textSecondary)
        changelogBox.background = Chip.glass(context, 16f)
        dlTitle.setTextColor(p.textBright)
        dlMeta.setTextColor(p.textSecondary)
        stateTitle.setTextColor(p.textBright)
        stateSub.setTextColor(p.textSecondary)
        spinner.indeterminateTintList = ColorStateList.valueOf(p.accent)
        ring.trackColor = p.cell
        ring.fillColor = p.accent
        ring.invalidate()
        seal.accent = p.accent
        seal.invalidate()
        backupBtn.textTint = null
        backupBtn.applySkin()
        cancelBtn.textTint = p.textSecondary
        cancelBtn.applySkin()
        primaryBtn.applySkin()
        scrim.setBackgroundColor(Color.argb(p.scrim, 0, 0, 0))
        card.applyGlassSkin(26f)
        paintStateBadge()
    }

    private fun paintStateBadge() {
        val p = Theme.palette
        val amber = mode == Mode.ERROR
        val tint = if (amber) AMBER else p.accent
        val alphaFill = if (amber) 0x1FFFA80A else (tint and 0x00FFFFFF) or 0x22000000
        stateBadge.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(19f)
            setColor(alphaFill)
            setStroke(max(1, (0.6f * density).roundToInt()), p.hairline)
        }
        badgeIcon.colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.SRC_IN)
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

    private fun render() {
        val m = manifest
        val showAvailable = mode == Mode.AVAILABLE
        val showDownloading = mode == Mode.DOWNLOADING || mode == Mode.INSTALL_READY
        val showState = mode == Mode.UP_TO_DATE || mode == Mode.NEED_PERMISSION || mode == Mode.ERROR

        checkingBlock.visibility = if (mode == Mode.CHECKING) VISIBLE else GONE
        availableBlock.visibility = if (showAvailable) VISIBLE else GONE
        val notes = m?.notes?.trim().orEmpty()
        changelogBox.visibility = if (showAvailable && notes.isNotEmpty()) VISIBLE else GONE
        dlBlock.visibility = if (showDownloading) VISIBLE else GONE
        stateBlock.visibility = if (showState) VISIBLE else GONE
        // 动作区常驻：任何状态下都保留百度云备用下载通道
        actions.visibility = VISIBLE
        backupBtn.visibility = VISIBLE
        closeBtn.visibility = if (showDownloading) INVISIBLE else VISIBLE

        paintSkin()

        if (showAvailable) {
            bigVer.text = m?.versionName.orEmpty()
            val size = m?.sizeBytes ?: 0L
            metaPill.text = if (size > 0) "↓  ${formatBytes(size)}" else "安装包"
            if (notes.isNotEmpty()) {
                notesText.text = notes.lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString("\n") { "•  $it" }
            }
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
                    seal.visibility = VISIBLE
                    stateBadge.visibility = GONE
                    stateTitle.text = "已是最新版本"
                    stateSub.text = "当前 ${currentVersionName.ifEmpty { "—" }} · 来自 GitHub"
                }
                Mode.NEED_PERMISSION -> {
                    seal.visibility = GONE
                    stateBadge.visibility = VISIBLE
                    badgeIcon.setImageResource(R.drawable.ic_update_install)
                    stateTitle.text = "需要安装权限"
                    stateSub.text = "允许安装未知应用后自动继续"
                }
                else -> {
                    seal.visibility = GONE
                    stateBadge.visibility = VISIBLE
                    badgeIcon.setImageResource(R.drawable.ic_update_warning)
                    stateTitle.text = if (errorHasManifest) "GitHub 下载失败" else "无法连接 GitHub"
                    stateSub.text = if (errorHasManifest) "可改用下方百度网盘备用下载" else "请检查网络，或使用百度网盘备用下载"
                }
            }
        }

        var primaryText: String? = null
        var primaryClick: (() -> Unit)? = null
        var cancelText: String? = null
        var cancelClick: (() -> Unit)? = null
        when (mode) {
            Mode.AVAILABLE -> {
                primaryText = "立即更新"
                primaryClick = { startDownload() }
            }
            Mode.DOWNLOADING, Mode.INSTALL_READY -> {
                cancelText = "取消下载"
                cancelClick = { cancelDownload() }
            }
            Mode.NEED_PERMISSION -> {
                primaryText = "前往设置"
                primaryClick = { onRequestPermission?.invoke() }
                cancelText = "取消"
                cancelClick = { dismiss() }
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
            primaryBtn.visibility = GONE
        } else {
            primaryBtn.visibility = VISIBLE
            primaryBtn.text = primaryText
            primaryBtn.setOnClickListener { primaryClick?.invoke() }
            primaryBtn.applySkin()
        }
        // 百度云备用下载：始终显示，不随状态隐藏
        backupBtn.visibility = VISIBLE
        backupBtn.setOnClickListener { openFallback() }
        backupBtn.applySkin()
        if (cancelText == null) {
            cancelBtn.visibility = GONE
        } else {
            cancelBtn.visibility = VISIBLE
            cancelBtn.text = cancelText
            cancelBtn.setOnClickListener { cancelClick?.invoke() }
            cancelBtn.applySkin()
        }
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

    /** 下载中环形进度：5dp 圆环 + 圆头进度弧 */
    private class RingView(context: Context) : View(context) {
        var fraction: Float = 0f
        var trackColor: Int = 0xFF2C2C2E.toInt()
        var fillColor: Int = 0xFF0A84FF.toInt()
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f * density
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

    /** 已是最新的蓝色对勾印章 */
    private class SealView(context: Context) : View(context) {
        var accent: Int = 0xFF0A84FF.toInt()
        private val density = resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val check = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.6f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            val base = minOf(w, h) / 66f
            fill.color = (accent and 0x00FFFFFF) or 0x22000000
            canvas.drawCircle(cx, cy, 30f * base, fill)
            fill.color = accent
            canvas.drawCircle(cx, cy, 23f * base, fill)
            val path = android.graphics.Path().apply {
                moveTo(cx - 10.5f * base, cy + 0.8f * base)
                lineTo(cx - 3.3f * base, cy + 8f * base)
                lineTo(cx + 10.7f * base, cy - 7f * base)
            }
            canvas.drawPath(path, check)
        }
    }
}