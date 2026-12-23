package com.heifviewer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout

/**
 * 全站统一的**毛玻璃卡片**：弹窗、浮层、进度卡、新建文件夹小卡都用它。
 *
 * 之前每张卡各自复制一份 `BlurCard`（DeleteSheet / ExportSheet），还有几处直接刷纯色
 * `GradientDrawable`，导致改一次材质要翻好几个文件。这里只保留这一份：
 *
 * 1. [attachBackdrop] 把宿主画面抓成模糊背板，按卡片所在位置取源区域绘制；
 * 2. 沿用 [Material] 的统一玻璃染色（主题切换后自然生效）；
 * 3. 0.5dp 发丝边，圆角由 [cornerRadiusDp] 控制；
 * 4. 卡片保留裁切，按钮放大余量由卡片内边距消化；按钮到卡片之间的行容器由 [Press] 自动放开裁切。
 *
 * 使用方式：
 * ```
 * card.applyGlassSkin(Material.RADIUS_SHEET)
 * card.attachBackdrop(root, exclude = this@SomeDialog)
 * ```
 */
open class GlassCard @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    var cornerRadiusDp: Float = Material.RADIUS_DIALOG

    private var tintTop: Int = Theme.palette.tintTop
    private var tintBottom: Int = Theme.palette.tintBottom
    private var fallbackTop: Int = Theme.palette.fallbackTop
    private var fallbackBottom: Int = Theme.palette.fallbackBottom
    private var rimColor: Int = Theme.palette.hairline

    private var bmp: Bitmap? = null
    private var rootRef: ViewGroup? = null

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val clip = Path()
    private val src = Rect()
    private val dst = RectF()

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        isClickable = true
        // 卡片内边距是给子按钮按压放大留的余量：不能让 ViewGroup 按 padding 或自身 bounds
        // 再裁一刀。边界统一由 dispatchDraw 的圆角路径裁剪：既放进内边距又不冲出弹窗。
        clipChildren = false
        clipToPadding = false
    }

    /** 从当前主题取玻璃染色与描边；圆角单独传，因为不同弹窗形状不同 */
    fun applyGlassSkin(radiusDp: Float = cornerRadiusDp) {
        val p = Theme.palette
        cornerRadiusDp = radiusDp
        tintTop = p.tintTop
        tintBottom = p.tintBottom
        fallbackTop = p.fallbackTop
        fallbackBottom = p.fallbackBottom
        rimColor = p.hairline
        invalidate()
    }

    /**
     * 抓 [root] 的当前画面作为模糊背板。
     *
     * @param exclude 不想拍进背板的视图，一般传**整个弹窗根层**（含遮罩），
     *        这样即使弹窗已经可见也能得到干净的背板。
     */
    fun attachBackdrop(root: ViewGroup?, exclude: View? = this) {
        releaseBackdrop()
        rootRef = root
        bmp = root?.let { runCatching { Frost.backdrop(it, exclude = exclude) }.getOrNull() }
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

        val r = cornerRadiusDp * density
        clip.reset()
        clip.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)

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
            fill.shader = LinearGradient(
                0f, 0f, 0f, h, tintTop, tintBottom, Shader.TileMode.CLAMP
            )
        } else {
            fill.shader = LinearGradient(
                0f, 0f, 0f, h, fallbackTop, fallbackBottom, Shader.TileMode.CLAMP
            )
        }
        c.drawRect(0f, 0f, w, h, fill)
        fill.shader = null
        c.restoreToCount(save)

        rim.color = rimColor
        rim.strokeWidth = 0.5f * density
        val inset = rim.strokeWidth / 2f
        c.drawRoundRect(inset, inset, w - inset, h - inset, r, r, rim)
    }

    /** 子视图可以画进 padding（按钮按压放大的余量），但只能是卡片圆角以内的范围 */
    override fun dispatchDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) {
            super.dispatchDraw(canvas)
            return
        }
        val r = cornerRadiusDp * density
        clip.reset()
        clip.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(clip)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }
}