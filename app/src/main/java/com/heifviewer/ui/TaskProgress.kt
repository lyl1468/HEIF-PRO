package com.heifviewer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Environment
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * 导出 / 复制 / 移动的进度浮层：居中一张毛玻璃小卡，整屏遮罩不可点，返回键由宿主拦住。
 *
 * 信息只保留：标题、目标文件夹名、进度条、`已完成张数 / 总张数`、百分比、取消按钮。
 * 百分比与进度条按「已完成文件数 + 当前文件进度」合成，单张导出也能连续推进。
 */
class TaskProgress @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var onCancel: (() -> Unit)? = null

    private val scrim = View(context)
    private val card = GlassCard(context)
    private val title = TextView(context)
    private val folder = TextView(context)
    private val bar = RoundedProgressView(context)
    private val metrics = LinearLayout(context)
    private val count = TextView(context)
    private val percent = TextView(context)
    private val cancelBtn = DialogButton(context)

    private var active = false
    private var cancelRequested = false
    private var totalCount = 0
    private var unitText = "张"
    private var titleText = "正在导出"
    private var cancelText = "取消导出"
    private var folderText = ""

    private val showRunnable = Runnable { if (active) showNow() }

    /** 分享与整理面板收起动画期间先抓到的背板可能带残影，等它退干净再刷新一次 */
    private val refreshBackdrop = Runnable {
        if (active && visibility == VISIBLE) {
            card.attachBackdrop(parent as? ViewGroup, exclude = this)
        }
    }

    init {
        visibility = GONE
        isClickable = true
        noFocusFrame()
        elevation = context.dp(46f)

        scrim.noFocusFrame()
        scrim.setOnClickListener { /* 进度中不可通过点遮罩关闭 */ }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.gravity = Gravity.CENTER_HORIZONTAL
        card.isClickable = true
        card.noFocusFrame()
        card.elevation = context.dp(30f)
        card.clipChildren = false
        card.clipToPadding = false
        card.setPadding(context.dpi(24f), context.dpi(20f), context.dpi(24f), context.dpi(20f))
        val screenW = resources.displayMetrics.widthPixels
        val w = context.dialogWidth(screenW)
        addView(
            card,
            LayoutParams(w, LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                leftMargin = context.dpi(24f)
                rightMargin = context.dpi(24f)
            }
        )

        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.maxLines = 1
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        card.addView(title, LinearLayout.LayoutParams(-1, -2))

        folder.gravity = Gravity.CENTER
        folder.includeFontPadding = false
        folder.maxLines = 1
        folder.ellipsize = TextUtils.TruncateAt.MIDDLE
        folder.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        card.addView(
            folder,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dpi(5f) }
        )

        card.addView(
            bar,
            LinearLayout.LayoutParams(-1, context.dpi(5f)).apply { topMargin = context.dpi(19f) }
        )

        count.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        count.includeFontPadding = false
        count.maxLines = 1
        count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        count.fontFeatureSettings = "tnum"
        percent.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        percent.includeFontPadding = false
        percent.maxLines = 1
        percent.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        percent.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        percent.fontFeatureSettings = "tnum"
        metrics.orientation = LinearLayout.HORIZONTAL
        metrics.gravity = Gravity.CENTER_VERTICAL
        metrics.noFocusFrame()
        metrics.addView(count, LinearLayout.LayoutParams(0, -2, 1f))
        metrics.addView(percent, LinearLayout.LayoutParams(-2, -2))
        card.addView(
            metrics,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dpi(10f) }
        )

        cancelBtn.variant = DialogButton.Variant.SECONDARY
        cancelBtn.setOnClickListener {
            if (cancelRequested || !active) return@setOnClickListener
            cancelRequested = true
            cancelBtn.isEnabled = false
            cancelBtn.text = "正在取消…"
            paintCancel()
            onCancel?.invoke()
        }
        card.addView(
            cancelBtn,
            LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dpi(16f)
            }
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(widthMeasureSpec)
        if (avail > 0) {
            val cw = context.dialogWidth(avail)
            (card.layoutParams as? LayoutParams)?.let { if (it.width != cw) it.width = cw }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun isActive(): Boolean = active

    /**
     * @param delayMs 复制 / 移动用 300ms 延迟：少量很快完成就不弹，避免闪一下
     */
    fun show(
        titleText: String,
        cancelText: String,
        target: File,
        total: Int,
        unit: String,
        delayMs: Long = 0L
    ) {
        active = true
        cancelRequested = false
        this.titleText = titleText
        this.cancelText = cancelText
        this.folderText = folderNameOf(target)
        totalCount = total
        unitText = unit
        removeCallbacks(showRunnable)
        if (delayMs > 0L) {
            postDelayed(showRunnable, delayMs)
        } else {
            showNow()
        }
    }

    /**
     * @param done 已处理完的文件数
     * @param fileFraction 当前文件的完成比例（0..1）；复制 / 移动没有文件内进度时保持默认 0
     */
    @JvmOverloads
    fun update(done: Int, fileFraction: Float = 0f) {
        if (!active) return
        val d = done.coerceIn(0, maxOf(0, totalCount))
        val f = if (fileFraction.isFinite()) fileFraction.coerceIn(0f, 1f) else 0f
        val overall = if (totalCount > 0) {
            ((d + f) / totalCount.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        count.text = "$d / $totalCount $unitText"
        val pct = if (overall >= 0.9999f) 100 else (overall * 100f).toInt().coerceIn(0, 99)
        percent.text = "$pct%"
        bar.fraction = overall
        bar.invalidate()
    }

    fun finish() {
        active = false
        removeCallbacks(showRunnable)
        removeCallbacks(refreshBackdrop)
        if (visibility != VISIBLE) {
            visibility = GONE
            card.releaseBackdrop()
            return
        }
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.animate().alpha(0f).setDuration(140).setInterpolator(Curves.Decel).start()
        card.animate().alpha(0f).scaleX(0.98f).scaleY(0.98f).setDuration(140)
            .setInterpolator(Curves.Decel)
            .withEndAction {
                if (!active) {
                    visibility = GONE
                    card.alpha = 1f
                    card.scaleX = 1f
                    card.scaleY = 1f
                    scrim.alpha = 1f
                    card.releaseBackdrop()
                }
            }.start()
    }

    private fun showNow() {
        if (!active) return
        paintSkin()
        title.text = titleText
        folder.text = folderText
        cancelBtn.text = cancelText
        cancelBtn.isEnabled = true
        paintCancel()
        update(0, 0f)
        scrim.animate().cancel()
        card.animate().cancel()
        card.attachBackdrop(parent as? ViewGroup, exclude = this)
        visibility = VISIBLE
        removeCallbacks(refreshBackdrop)
        postDelayed(refreshBackdrop, 190L)
        scrim.alpha = 0f
        card.alpha = 0f
        card.scaleX = 0.94f
        card.scaleY = 0.94f
        scrim.animate().alpha(1f).setDuration(180).setInterpolator(Curves.Decel).start()
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(240)
            .setInterpolator(Curves.Spring).start()
    }

    private fun paintSkin() {
        val p = Theme.palette
        card.applyGlassSkin(30f)
        scrim.setBackgroundColor(Color.argb(maxOf(p.scrim, 0x55), 0, 0, 0))
        title.setTextColor(p.textBright)
        folder.setTextColor(p.textDim)
        count.setTextColor(p.textDim)
        percent.setTextColor(p.textSecondary)
        bar.trackColor = p.cell
        bar.fillColor = p.accent
        bar.invalidate()
        paintCancel()
    }

    private fun paintCancel() {
        cancelBtn.applySkin()
    }

    /** 只显示目标文件夹名；根目录显示「内部存储」，不再显示完整路径 */
    private fun folderNameOf(dir: File): String {
        val root = Environment.getExternalStorageDirectory()
        val p = runCatching { dir.canonicalPath }.getOrNull() ?: dir.absolutePath
        val rp = runCatching { root.canonicalPath }.getOrNull() ?: root.absolutePath
        if (p == rp || p == root.absolutePath) return "内部存储"
        return dir.name.ifEmpty { p.substringAfterLast('/').ifEmpty { "当前文件夹" } }
    }

    private class RoundedProgressView(context: Context) : View(context) {
        var fraction: Float = 0f
        var trackColor: Int = 0xFFE9E9EE.toInt()
        var fillColor: Int = 0xFF007AFF.toInt()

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