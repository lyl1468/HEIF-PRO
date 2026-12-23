package com.heifviewer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Environment
import android.text.TextUtils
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
import java.io.File

/**
 * 导出 / 复制 / 移动的进度浮层：居中一张小卡，整屏遮罩不可点，返回键由宿主拦住。
 * 信息保持克制：标题、目标目录（不带「导出到」）、进度条、`已完成 2 / 5 张`、取消。
 */
class TaskProgress @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var onCancel: (() -> Unit)? = null

    private val scrim = View(context)
    private val card = GlassCard(context)
    private val iconBox = FrameLayout(context)
    private val icon = ImageView(context)
    private val title = TextView(context)
    private val path = TextView(context)
    private val bar = RoundedProgressView(context)
    private val count = TextView(context)
    private val cancelBtn = DialogButton(context)

    private var active = false
    private var cancelRequested = false
    private var totalCount = 0
    private var unitText = "张"
    private var titleText = "正在导出"
    private var cancelText = "取消导出"
    private var dirText = ""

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
        val w = context.dialogWidth(screenW, wide = true)
        addView(
            card,
            LayoutParams(w, LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                leftMargin = context.dpi(24f)
                rightMargin = context.dpi(24f)
            }
        )

        iconBox.clipToOutline = true
        icon.setImageResource(R.drawable.ic_folder_sf)
        icon.scaleType = ImageView.ScaleType.FIT_CENTER
        iconBox.addView(
            icon,
            FrameLayout.LayoutParams(context.dpi(26f), context.dpi(26f), Gravity.CENTER)
        )
        card.addView(
            iconBox,
            LinearLayout.LayoutParams(context.dpi(52f), context.dpi(52f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        )

        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.maxLines = 1
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        card.addView(
            title,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dpi(14f) }
        )

        path.gravity = Gravity.CENTER
        path.includeFontPadding = false
        path.maxLines = 1
        path.ellipsize = TextUtils.TruncateAt.MIDDLE
        path.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        card.addView(
            path,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dpi(6f) }
        )

        card.addView(
            bar,
            LinearLayout.LayoutParams(-1, context.dpi(6f)).apply { topMargin = context.dpi(18f) }
        )

        count.gravity = Gravity.CENTER
        count.includeFontPadding = false
        count.maxLines = 1
        count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        card.addView(
            count,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dpi(9f) }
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
            LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dpi(16f) }
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(widthMeasureSpec)
        if (avail > 0) {
            val cw = context.dialogWidth(avail, wide = true)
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
        this.dirText = displayPath(target)
        totalCount = total
        unitText = unit
        removeCallbacks(showRunnable)
        if (delayMs > 0L) {
            postDelayed(showRunnable, delayMs)
        } else {
            showNow()
        }
    }

    fun update(done: Int) {
        if (!active) return
        val d = done.coerceIn(0, maxOf(0, totalCount))
        count.text = "已完成 $d / $totalCount $unitText"
        bar.fraction = if (totalCount > 0) d.toFloat() / totalCount.toFloat() else 0f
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
        path.text = dirText
        cancelBtn.text = cancelText
        cancelBtn.isEnabled = true
        cancelTextState()
        update(0)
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
        card.applyGlassSkin(34f)
        scrim.setBackgroundColor(Color.argb(maxOf(p.scrim, 0x55), 0, 0, 0))
        title.setTextColor(p.textBright)
        path.setTextColor(p.textDim)
        count.setTextColor(p.textDim)
        val a = p.accent
        iconBox.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(17f)
            setColor(Color.argb(31, Color.red(a), Color.green(a), Color.blue(a)))
        }
        icon.setColorFilter(a, PorterDuff.Mode.SRC_IN)
        bar.trackColor = p.cell
        bar.fillColor = a
        bar.invalidate()
        paintCancel()
    }

    private fun paintCancel() {
        cancelBtn.applySkin()
    }

    private fun cancelTextState() = paintCancel()

    private fun displayPath(dir: File): String {
        val root = Environment.getExternalStorageDirectory().absolutePath
        val p = runCatching { dir.canonicalPath }.getOrNull() ?: dir.absolutePath
        return when {
            p == root -> "内部存储"
            p.startsWith("$root/") -> p.removePrefix("$root/")
            else -> p
        }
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