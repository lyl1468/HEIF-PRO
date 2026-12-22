package com.heifviewer.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.ui.Chip
import com.heifviewer.ui.Curves
import com.heifviewer.ui.Frost
import com.heifviewer.ui.Material
import com.heifviewer.ui.Press
import com.heifviewer.ui.Theme
import com.heifviewer.ui.dialogWidth

/**
 * 删除确认层。
 *
 * 形状照系统相册那种"磨砂卡片"：整屏压一层淡遮罩，画面中间浮一张圆角卡片，
 * 背后是**模糊过的照片**（不是纯色）—— 深色照片下是深灰玻璃，浅色照片下是浅灰玻璃，
 * 和 iOS 那张一样"透"。
 *
 * 内容三段：问句（删哪张）→ 后果（去哪找回）→ 两颗等宽按钮（取消 / 删除）。
 * 删除那颗是红字，取消是常规字色；两颗同一个浅底，谁都不会比另一颗更"重"。
 */
class DeleteSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        // 对齐 iOS alert 的手机比例：约 280dp，窄屏两侧至少留 24dp；
        // 不再按平板尺寸铺到 356dp，避免在手机上像一块面板。
        private const val CARD_MAX = 280f
        private const val CARD_SIDE = 24f
        private const val CARD_PAD_H = 20f
    }

    var onConfirm: (() -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    /** 文案可换：查看器里是"从文件夹里删除"，回收站里是"彻底删除"。不设就走默认 */
    var titleText: String? = null
    var bodyText: String? = null
    var confirmText: String? = null
    var cancelText: String? = null

    /** 确认那颗的字色。不设就是破坏性的红；恢复这类"不算坏事"的动作传蓝色 */
    var confirmTint: Int? = null

    /** >0 时确认按钮先锁定倒计时（秒），走完才能按。用于永久删除这类不可撤销操作 */
    var confirmCountdownSeconds: Int = 0

    private var countdownLeft = 0

    private val countdownTick = object : Runnable {
        override fun run() {
            if (visibility != VISIBLE || countdownLeft <= 0) return
            countdownLeft--
            applyConfirmState()
            if (countdownLeft > 0) postDelayed(this, 1000L)
        }
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val scrim = View(context)
    private val card = BlurCard(context)
    private val title = TextView(context)
    private val body = TextView(context)
    private val cancel = TextView(context)
    private val confirm = TextView(context)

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
        card.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        body.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
        body.gravity = Gravity.CENTER
        body.setLineSpacing(dp(4f), 1f)
        body.includeFontPadding = false
        card.addView(
            body,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10f).toInt() }
        )

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            // 按压时按钮会轻微胀大（紧凑动作档），父容器不能裁切，否则圆角上下会被切平
            clipChildren = false
            clipToPadding = false
        }
        cancel.isClickable = true
        cancel.gravity = Gravity.CENTER
        cancel.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
        cancel.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        cancel.setOnClickListener { dismiss() }
        confirm.isClickable = true
        confirm.gravity = Gravity.CENTER
        confirm.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
        confirm.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        confirm.setOnClickListener {
            if (countdownLeft > 0 || !confirm.isEnabled) return@setOnClickListener
            onConfirm?.invoke()
        }
        // 弹窗动作按钮走紧凑档 1.06：卡片本身不动，胀 1.2 会像整张卡在抖
        Press.attach(cancel, Press.CHIP_SCALE)
        Press.attach(confirm, Press.CHIP_SCALE)
        val h = dp(50f).toInt()
        row.addView(cancel, LinearLayout.LayoutParams(0, h, 1f))
        row.addView(confirm, LinearLayout.LayoutParams(0, h, 1f).apply { marginStart = dp(12f).toInt() })
        card.addView(
            row,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(22f).toInt() }
        )

        paintSkin()
        setOnClickListener { /* 卡片外的点击由 scrim 接，这里只挡住穿透 */ }
    }

    /** 深浅两套皮肤：卡片磨砂、标题、说明、两颗按钮各取 palette 里的对应档 */
    fun paintSkin() {
        val p = Theme.palette
        title.setTextColor(p.textBright)
        title.text = titleText ?: "删除照片？"
        body.setTextColor(p.textDim)
        body.text = bodyText ?: "可在 30 天内从“最近删除”中恢复。"
        cancel.text = cancelText ?: "取消"
        cancel.setTextColor(p.textBright)
        confirm.setTextColor(confirmTint ?: 0xFFFF453A.toInt())
        applyConfirmState()
        // 两颗按钮不再自带一层灰底：卡本身已经是磨砂玻璃，按钮只要那层玻璃壳
        cancel.background = Chip.glass(context, 25f)
        confirm.background = Chip.glass(context, 25f)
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

    /** 确认按钮的倒计时态：数字递减、不可点、字色压暗；归零后恢复正常 */
    private fun applyConfirmState() {
        val base = confirmText ?: "删除"
        confirm.text = if (countdownLeft > 0) "$base（$countdownLeft）" else base
        confirm.isEnabled = countdownLeft <= 0
        confirm.alpha = if (countdownLeft > 0) 0.35f else 1f
    }

    /**
     * @param backdropRoot 卡片的模糊背板从哪一层抓。传 null 就退化成纯色卡面。
     * 抓的是**打开瞬间**的画（照片、网格），所以卡面永远跟着背后的内容走。
     */
    fun open(backdropRoot: ViewGroup? = null) {
        if (visibility == VISIBLE) return
        removeCallbacks(countdownTick)
        countdownLeft = confirmCountdownSeconds.coerceAtLeast(0)
        paintSkin()
        if (countdownLeft > 0) postDelayed(countdownTick, 1000L)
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
        removeCallbacks(countdownTick)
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

    /** 系统那边授权结束（删成或没删成）后收掉这一层 */
    fun closeQuietly() {
        if (visibility != VISIBLE) return
        removeCallbacks(countdownTick)
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.animate().alpha(0f).setDuration(150).start()
        card.animate().alpha(0f).setDuration(150).withEndAction {
            visibility = GONE
            card.releaseBackdrop()
        }.start()
    }

    /**
     * 卡面：圆角裁剪的模糊照片 + 一档半透明色 + 发丝边。
     *
     * 背板是整屏抓的（缩到 1/7），所以画的时候只取"卡片在屏幕上占的那一块"，
     * 看过去就是卡片自己在磨砂，而不是把一张整屏图压在卡片上。
     */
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
            // 子按钮按压放大时不能裁切（卡面圆角由 onDraw 自己画）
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
                // 卡片在 root 里的位置 → 换算到缩小后的背板坐标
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
