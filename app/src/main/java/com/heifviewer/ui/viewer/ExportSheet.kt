package com.heifviewer.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.R
import com.heifviewer.ui.Chip
import com.heifviewer.ui.Curves
import com.heifviewer.ui.Frost
import com.heifviewer.ui.Material
import com.heifviewer.ui.Press
import com.heifviewer.ui.Theme
import com.heifviewer.ui.dialogWidth

/**
 * 导出完成后的三选一浮层：接力编辑 / 存为新图 / 取消。
 *
 * 沿用删除确认层那套磨砂卡片（背后是当前编辑画面的模糊版本）。
 * 「接力编辑」自成一组，做成独立的渐变功能卡片（图标 + 标题 + 说明 + 箭头），一眼区别于普通按钮；
 * 「存为新图」（强调色实底主按钮）与「取消」并排成一组，放在功能卡片下方。
 */
class ExportSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        private const val CARD_PAD_H = 20f
        private val RELAY_END = 0xFF5E5CE6.toInt()
    }

    var onSave: (() -> Unit)? = null
    var onRelay: (() -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val scrim = View(context)
    private val card = BlurCard(context)
    private val title = TextView(context)
    private val subtitle = TextView(context)
    private val saveBtn = TextView(context)
    private val relayCard = LinearLayout(context)
    private val relayIcon = ImageView(context)
    private val relayTitle = TextView(context)
    private val relaySub = TextView(context)
    private val relayChevron = ImageView(context)
    private val cancelBtn = TextView(context)

    init {
        visibility = GONE
        isClickable = true
        clipChildren = false

        scrim.setOnClickListener { dismiss() }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.setPadding(dp(CARD_PAD_H).toInt(), dp(24f).toInt(), dp(CARD_PAD_H).toInt(), dp(20f).toInt())
        card.elevation = dp(24f)
        addView(card, LayoutParams(context.dialogWidth(), LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 19f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.text = "导出图片"
        card.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        subtitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
        subtitle.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        subtitle.gravity = Gravity.CENTER
        subtitle.includeFontPadding = false
        subtitle.text = "保存为 JPG / HDR 图片"
        card.addView(
            subtitle,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(7f).toInt() }
        )

        val btnH = dp(48f).toInt()
        val gap = dp(10f).toInt()
        val btnTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

        fun setupButton(btn: TextView, label: String) {
            btn.text = label
            btn.isClickable = true
            btn.gravity = Gravity.CENTER
            btn.includeFontPadding = false
            btn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            btn.typeface = btnTypeface
            Press.attach(btn, Press.CHIP_SCALE)
        }
        setupButton(saveBtn, "存为新图")
        setupButton(cancelBtn, "取消")
        saveBtn.setOnClickListener { choose(onSave) }
        cancelBtn.setOnClickListener { dismiss() }

        // 接力编辑：渐变功能卡片（不是普通胶囊按钮），自成一组放在最上方
        relayCard.orientation = LinearLayout.HORIZONTAL
        relayCard.gravity = Gravity.CENTER_VERTICAL
        relayCard.setPadding(dp(13f).toInt(), 0, dp(12f).toInt(), 0)
        relayCard.isClickable = true
        relayCard.setOnClickListener { choose(onRelay) }
        Press.attach(relayCard, Press.CHIP_SCALE)

        val badge = FrameLayout(context)
        val badgeBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x33FFFFFF)
        }
        badge.background = badgeBg
        relayIcon.setImageResource(R.drawable.ic_relay_edit)
        relayIcon.colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
        badge.addView(relayIcon, FrameLayout.LayoutParams(dp(22f).toInt(), dp(22f).toInt(), Gravity.CENTER))
        relayCard.addView(badge, LinearLayout.LayoutParams(dp(40f).toInt(), dp(40f).toInt()))

        val texts = LinearLayout(context)
        texts.orientation = LinearLayout.VERTICAL
        texts.gravity = Gravity.CENTER_VERTICAL
        relayTitle.text = "接力编辑"
        relayTitle.includeFontPadding = false
        relayTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15.5f)
        relayTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        relaySub.text = "交给系统相册继续精修"
        relaySub.includeFontPadding = false
        relaySub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11.5f)
        texts.addView(relayTitle, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        texts.addView(
            relaySub,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(2f).toInt() }
        )
        relayCard.addView(
            texts,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(11f).toInt() }
        )

        relayChevron.setImageResource(R.drawable.ic_chevron_right)
        relayChevron.colorFilter = PorterDuffColorFilter(0xD9FFFFFF.toInt(), PorterDuff.Mode.SRC_IN)
        relayCard.addView(
            relayChevron,
            LinearLayout.LayoutParams(dp(14f).toInt(), dp(14f).toInt())
                .apply { leftMargin = dp(6f).toInt() }
        )

        card.addView(
            relayCard,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(72f).toInt())
                .apply { topMargin = dp(18f).toInt() }
        )

        // 存为新图 + 取消：并排一组，放在功能卡片下方
        val actionRow = LinearLayout(context)
        actionRow.orientation = LinearLayout.HORIZONTAL
        actionRow.gravity = Gravity.CENTER_VERTICAL
        actionRow.addView(
            saveBtn,
            LinearLayout.LayoutParams(0, btnH, 1f)
        )
        actionRow.addView(
            cancelBtn,
            LinearLayout.LayoutParams(0, btnH, 1f)
                .apply { leftMargin = gap }
        )
        card.addView(
            actionRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, btnH)
                .apply { topMargin = dp(14f).toInt() }
        )

        paintSkin()
        setOnClickListener { /* 卡片外的点击由 scrim 接，这里只挡住穿透 */ }
    }

    fun paintSkin() {
        val p = Theme.palette
        title.setTextColor(p.textBright)
        subtitle.setTextColor(p.textSecondary)
        saveBtn.setTextColor(Color.WHITE)
        // 主操作：强调色实底
        saveBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24f)
            setColor(p.accent)
        }
        // 接力编辑：蓝 → 靛紫渐变卡片，带内高光描边
        relayCard.background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(p.accent, RELAY_END)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22f)
            setStroke(dp(0.8f).toInt(), 0x38FFFFFF)
        }
        relayCard.elevation = dp(6f)
        relayTitle.setTextColor(Color.WHITE)
        relaySub.setTextColor(0xD1FFFFFF.toInt())
        cancelBtn.setTextColor(p.textBright)
        cancelBtn.background = Chip.glass(context, 24f)
        scrim.setBackgroundColor(Color.argb(p.scrim, 0, 0, 0))
        card.overlayColor = if (p.isDark) 0xE81A1A1C.toInt() else 0xF0FFFFFF.toInt()
        card.rimColor = p.hairline
        card.invalidate()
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

    fun isOpen() = visibility == VISIBLE

    private fun choose(action: (() -> Unit)?) {
        if (visibility != VISIBLE) return
        if (action == null) {
            dismiss()
            return
        }
        closeQuietly()
        action.invoke()
    }

    fun open(backdropRoot: ViewGroup? = null) {
        if (visibility == VISIBLE) return
        paintSkin()
        card.attachBackdrop(backdropRoot)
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
                onCancel?.invoke()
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

    private class BlurCard(ctx: Context) : LinearLayout(ctx) {

        var overlayColor = 0xF0FFFFFF.toInt()
        var rimColor = 0x1F000000

        private val density = resources.displayMetrics.density
        private fun dp(v: Float) = v * density

        private var bmp: Bitmap? = null
        private var rootRef: ViewGroup? = null
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val solid = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val clip = Path()
        private val src = android.graphics.Rect()
        private val dst = RectF()
        private val radius = dp(Material.RADIUS_DIALOG)

        init {
            setWillNotDraw(false)
            clipChildren = false
            clipToPadding = false
        }

        fun attachBackdrop(root: ViewGroup?) {
            releaseBackdrop()
            rootRef = root
            bmp = root?.let { runCatching { Frost.backdrop(it, exclude = this) }.getOrNull() }
            invalidate()
        }

        fun releaseBackdrop() {
            bmp?.recycle()
            bmp = null
            rootRef = null
            invalidate()
        }

        override fun onDetachedFromWindow() {
            releaseBackdrop()
            super.onDetachedFromWindow()
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            clip.reset()
            clip.addRoundRect(0f, 0f, w, h, radius, radius, Path.Direction.CW)

            val save = c.save()
            c.clipPath(clip)

            val b = bmp
            val root = rootRef
            if (b != null && root != null && root.width > 0) {
                val me = IntArray(2)
                val top = IntArray(2)
                getLocationInWindow(me)
                root.getLocationInWindow(top)
                val s = b.width.toFloat() / root.width.toFloat()
                val dx = (me[0] - top[0]).toFloat() * s
                val dy = (me[1] - top[1]).toFloat() * s
                src.set(
                    dx.toInt(), dy.toInt(),
                    (dx + w * s).toInt(), (dy + h * s).toInt()
                )
                dst.set(0f, 0f, w, h)
                paint.alpha = 255
                c.drawBitmap(b, src, dst, paint)
            }

            solid.color = overlayColor
            c.drawRect(0f, 0f, w, h, solid)
            c.restoreToCount(save)

            rim.color = rimColor
            rim.strokeWidth = dp(0.5f)
            c.drawRoundRect(dp(0.25f), dp(0.25f), w - dp(0.25f), h - dp(0.25f), radius, radius, rim)
        }
    }
}