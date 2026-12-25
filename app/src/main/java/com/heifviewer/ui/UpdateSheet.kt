package com.heifviewer.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.heifviewer.update.UpdateCancelledException
import com.heifviewer.update.UpdateCenter
import com.heifviewer.update.UpdateHttpException
import com.heifviewer.update.UpdateManifest
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 「检查更新」浮层：检查中 / 已是最新 / 发现新版本 / 下载中 / 需要安装权限 / 失败。
 *
 * 视觉与 [DonateSheet] 保持同一套：整屏遮罩 + 居中 [GlassCard] 毛玻璃卡 + DialogButton 大胶囊。
 * 网络请求与 APK 下载都在工作线程；主按钮默认走 GitHub Releases 直链下载，副按钮跳百度网盘。
 * 下载完成后的权限检查与拉起系统安装器交给 Activity 处理（普通应用不能静默安装）。
 */
class UpdateSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private enum class Mode { CHECKING, UP_TO_DATE, AVAILABLE, DOWNLOADING, INSTALL_READY, NEED_PERMISSION, ERROR }

    private companion object {
        const val CARD_PAD_H = 20f
        const val NOTES_MAX_H = 150f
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
    private val title = TextView(context)
    private val subtitle = TextView(context)
    private val notesScroll: ScrollView
    private val notesText = TextView(context)
    private val spinner = ProgressBar(context)
    private val bar = UpdateProgressBar(context)
    private val metrics = LinearLayout(context)
    private val metricLeft = TextView(context)
    private val metricRight = TextView(context)
    private val primaryBtn = DialogButton(context)
    private val buttonRow = LinearLayout(context)
    private val fallbackBtn = DialogButton(context)
    private val closeBtn = DialogButton(context)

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
        card.gravity = Gravity.CENTER_HORIZONTAL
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
        title.text = "检查更新"
        card.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        subtitle.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        subtitle.gravity = Gravity.CENTER
        subtitle.includeFontPadding = false
        subtitle.setLineSpacing(dp(2f), 1f)
        subtitle.text = "正在连接更新服务…"
        card.addView(
            subtitle,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(7f).roundToInt() }
        )

        notesScroll = CappedScrollView(context, dp(NOTES_MAX_H).roundToInt())
        notesScroll.isFillViewport = false
        notesScroll.isVerticalScrollBarEnabled = false
        notesScroll.overScrollMode = View.OVER_SCROLL_NEVER
        notesScroll.background = Chip.glass(context, 16f)
        notesScroll.setPadding(dp(14f).roundToInt(), dp(12f).roundToInt(), dp(14f).roundToInt(), dp(12f).roundToInt())
        notesScroll.clipToPadding = false
        notesText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        notesText.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        notesText.includeFontPadding = false
        notesText.setLineSpacing(dp(3f), 1f)
        notesText.gravity = Gravity.START
        notesScroll.addView(
            notesText,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        card.addView(
            notesScroll,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(14f).roundToInt() }
        )

        spinner.indeterminateTintList = ColorStateList.valueOf(Theme.palette.accent)
        card.addView(
            spinner,
            LinearLayout.LayoutParams(dp(28f).roundToInt(), dp(28f).roundToInt())
                .apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(18f).roundToInt()
                }
        )

        card.addView(
            bar,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(6f).roundToInt())
                .apply { topMargin = dp(18f).roundToInt() }
        )

        metrics.orientation = LinearLayout.HORIZONTAL
        metrics.gravity = Gravity.CENTER_VERTICAL
        metricLeft.gravity = Gravity.START
        metricLeft.includeFontPadding = false
        metricLeft.maxLines = 1
        metricLeft.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        metricLeft.fontFeatureSettings = "tnum"
        metricRight.gravity = Gravity.END
        metricRight.includeFontPadding = false
        metricRight.maxLines = 1
        metricRight.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        metricRight.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        metricRight.fontFeatureSettings = "tnum"
        metrics.addView(metricLeft, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        metrics.addView(metricRight, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        card.addView(
            metrics,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(9f).roundToInt() }
        )

        primaryBtn.variant = DialogButton.Variant.PRIMARY
        primaryBtn.text = "立即更新"
        card.addView(
            primaryBtn,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(18f).roundToInt() }
        )

        buttonRow.orientation = LinearLayout.HORIZONTAL
        buttonRow.gravity = Gravity.CENTER_VERTICAL
        fallbackBtn.variant = DialogButton.Variant.GLASS
        fallbackBtn.text = "百度网盘下载"
        closeBtn.variant = DialogButton.Variant.GLASS
        closeBtn.text = "稍后"
        buttonRow.addView(fallbackBtn, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        buttonRow.addView(
            closeBtn,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(10f).roundToInt() }
        )
        card.addView(
            buttonRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10f).roundToInt() }
        )

        paintSkin()
    }

    fun isOpen(): Boolean = visibility == VISIBLE

    fun paintSkin() {
        val p = Theme.palette
        title.setTextColor(p.textBright)
        subtitle.setTextColor(p.textSecondary)
        notesText.setTextColor(p.textSecondary)
        notesScroll.background = Chip.glass(context, 16f)
        metricLeft.setTextColor(p.textDim)
        metricRight.setTextColor(p.textSecondary)
        bar.trackColor = p.cell
        bar.fillColor = p.accent
        bar.invalidate()
        spinner.indeterminateTintList = ColorStateList.valueOf(p.accent)
        scrim.setBackgroundColor(Color.argb(p.scrim, 0, 0, 0))
        card.applyGlassSkin(Material.RADIUS_DIALOG)
        primaryBtn.applySkin()
        fallbackBtn.applySkin()
        closeBtn.applySkin()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val avail = MeasureSpec.getSize(widthMeasureSpec)
        val w = if (avail > 0) context.dialogWidth(avail) else context.dialogWidth()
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
                    // GitHub 仓库还没有发布任何 Release 时清单就是 404，对用户而言等价于“暂无更新”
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
        spinner.visibility = if (mode == Mode.CHECKING) VISIBLE else GONE

        val showNotes = mode == Mode.AVAILABLE && !m?.notes.isNullOrBlank()
        notesScroll.visibility = if (showNotes) VISIBLE else GONE
        if (showNotes) {
            notesText.text = m!!.notes.trim()
            notesScroll.scrollTo(0, 0)
        }

        val showBar = mode == Mode.DOWNLOADING || mode == Mode.INSTALL_READY
        bar.visibility = if (showBar) VISIBLE else GONE
        metrics.visibility = if (showBar) VISIBLE else GONE

        var primary: String? = null
        var primaryVariant = DialogButton.Variant.PRIMARY
        var primaryEnabled = true
        var primaryClick: (() -> Unit)? = null
        var showRow = false
        var showFallback = false
        var closeText = "稍后"

        when (mode) {
            Mode.CHECKING -> {
                title.text = "检查更新"
                subtitle.text = "正在连接更新服务…"
                primary = "取消"
                primaryVariant = DialogButton.Variant.GLASS
                primaryClick = { dismiss() }
            }
            Mode.UP_TO_DATE -> {
                title.text = "已是最新版本"
                subtitle.text = "当前版本 ${currentVersionName.ifEmpty { "—" }}"
                primary = "关闭"
                primaryVariant = DialogButton.Variant.GLASS
                primaryClick = { dismiss() }
            }
            Mode.AVAILABLE -> {
                val mm = m
                title.text = "发现新版本 ${mm?.versionName.orEmpty()}"
                val sizeText = if (mm != null && mm.sizeBytes > 0) " · 安装包 ${formatBytes(mm.sizeBytes)}" else ""
                subtitle.text = "当前 ${currentVersionName.ifEmpty { "—" }}$sizeText"
                primary = "立即更新"
                primaryVariant = DialogButton.Variant.PRIMARY
                primaryClick = { startDownload() }
                showRow = true
                showFallback = fallbackUrl().isNotEmpty()
                closeText = "稍后"
            }
            Mode.DOWNLOADING -> {
                val mm = m
                title.text = "正在下载更新"
                subtitle.text = "新版本 ${mm?.versionName.orEmpty()} · 请保持网络连接"
                primary = "取消下载"
                primaryVariant = DialogButton.Variant.GLASS
                primaryClick = { cancelDownload() }
                bar.fraction = fraction
                bar.invalidate()
                metricLeft.text = progressLeftText()
                metricRight.text = progressRightText()
            }
            Mode.INSTALL_READY -> {
                title.text = "下载完成"
                subtitle.text = "正在打开系统安装器…"
                bar.fraction = 1f
                bar.invalidate()
                metricLeft.text = "安装包已校验"
                metricRight.text = "100%"
            }
            Mode.NEED_PERMISSION -> {
                title.text = "需要安装权限"
                subtitle.text = "请允许 HEIF PRO 安装未知应用，返回后将自动继续安装"
                primary = "前往设置"
                primaryVariant = DialogButton.Variant.PRIMARY
                primaryClick = { onRequestPermission?.invoke() }
                showRow = true
                showFallback = false
                closeText = "取消"
            }
            Mode.ERROR -> {
                title.text = if (errorHasManifest) "下载失败" else "检查更新失败"
                subtitle.text = errorText.ifEmpty { "请稍后重试" }
                primary = "重试"
                primaryVariant = DialogButton.Variant.PRIMARY
                primaryClick = {
                    if (errorHasManifest && manifest != null) startDownload() else startCheck()
                }
                showRow = true
                showFallback = fallbackUrl().isNotEmpty()
                closeText = "关闭"
            }
        }

        if (primary == null) {
            primaryBtn.visibility = GONE
        } else {
            primaryBtn.visibility = VISIBLE
            primaryBtn.variant = primaryVariant
            primaryBtn.text = primary
            primaryBtn.isEnabled = primaryEnabled
            primaryBtn.setOnClickListener { primaryClick?.invoke() }
            primaryBtn.applySkin()
        }

        buttonRow.visibility = if (showRow) VISIBLE else GONE
        fallbackBtn.visibility = if (showFallback) VISIBLE else GONE
        fallbackBtn.setOnClickListener { openFallback() }
        fallbackBtn.applySkin()
        closeBtn.text = closeText
        closeBtn.setOnClickListener { dismiss() }
        val lp = closeBtn.layoutParams as LinearLayout.LayoutParams
        lp.leftMargin = if (showFallback) dp(10f).roundToInt() else 0
        closeBtn.layoutParams = lp
        closeBtn.applySkin()
    }

    /** 下载进度只刷新数字和进度条，避免整张表重新走一遍状态机 */
    private fun renderProgress() {
        if (mode != Mode.DOWNLOADING) return
        bar.fraction = fraction
        bar.invalidate()
        metricLeft.text = progressLeftText()
        metricRight.text = progressRightText()
    }

    private fun progressLeftText(): String {
        return if (totalBytes > 0) {
            "${formatBytes(downloadedBytes)} / ${formatBytes(totalBytes)}"
        } else {
            formatBytes(downloadedBytes)
        }
    }

    private fun progressRightText(): String {
        return if (totalBytes > 0) {
            "${(fraction * 100f).toInt().coerceIn(0, 100)}%"
        } else {
            "下载中"
        }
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

    private class CappedScrollView(context: Context, private val maxHeight: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    private class UpdateProgressBar(context: Context) : View(context) {
        var fraction: Float = 0f
        var trackColor: Int = 0xFF2C2C2E.toInt()
        var fillColor: Int = 0xFF0A84FF.toInt()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h / 2f
            paint.color = trackColor
            canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)
            val fw = w * fraction.coerceIn(0f, 1f)
            if (fw > 0f) {
                paint.color = fillColor
                canvas.drawRoundRect(0f, 0f, maxOf(fw, h), h, r, r, paint)
            }
        }
    }
}