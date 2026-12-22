package com.heifviewer.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.heifviewer.ui.Theme
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Photomator 风格三路影调控件：
 * - 中央色轮：角度 = 目标色相，半径 = 影响强度（越靠边越强、越靠中心越弱）
 * - 左侧弧形拉条：饱和度（红灰渐变刻度）；右侧弧形拉条：亮度（黑白渐变刻度）
 * - 圆点跟随拖动位移，中心区域保持虚拟向量累积，不会卡在圆心
 */
class ToneWheelView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var onChangeStart: ((mode: Int) -> Unit)? = null
    var onChange: ((lum: Int, sat: Int, hue: Int, amt: Int) -> Unit)? = null
    var onChangeEnd: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private var cx = 0f
    private var cy = 0f
    private var radius = 0f
    private var arcR = 0f
    private var arcSpanDeg = 55f

    private val knobR = dp(8.5f)
    private val trackW = dp(7.2f)

    private var satPoint = 0f to 0f
    private var lumPoint = 0f to 0f

    // 与 ToneSettings 同口径：lum/sat -100..100，hue 0..359，amt 0..100
    private var lum = 0
    private var sat = 0
    private var hue = 0
    private var amt = 0

    // 色轮的虚拟向量（单位：色轮半径），用指数软限位产生边缘阻尼
    private var vx = 0f
    private var vy = 0f
    private var lastX = 0f
    private var lastY = 0f
    // 三路分区各自保留圆点原始位置：轻微移动后切走再切回，圆点不会跳动或回中
    private var zone = 0
    private val zoneVx = FloatArray(3)
    private val zoneVy = FloatArray(3)
    private val zoneHasPointer = BooleanArray(3)

    private var active = MODE_NONE

    private val wheelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wheelMaskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private var wheelLayer: Bitmap? = null
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = trackW
    }
    // 浅色模式亮度弧顶端是白色，靠一圈极淡的描边在白底上保住轮廓
    private val trackOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val knobFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val knobStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val knobShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40000000 }
    private val indicatorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val indicatorStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        color = 0x88000000.toInt()
    }

    private val arcRect = RectF()
    private var wheelShader: SweepGradient? = null
    private var satShader: SweepGradient? = null
    private var lumShader: SweepGradient? = null

    init {
        isClickable = true
        isFocusable = true
        refreshTheme()
    }

    fun refreshTheme() {
        val p = Theme.palette
        // 浅色白底上的白色圆形按钮改用很淡的发丝描边 + 轻投影，避免一圈发黑显脏
        knobStroke.color = if (p.isDark) 0x66000000 else 0x1F000000
        indicatorStroke.color = if (p.isDark) 0x88000000.toInt() else 0x24000000
        knobShadow.color = if (p.isDark) 0x40000000 else 0x1C000000
        if (radius > 0f) wheelShader = buildWheelShader()
        buildArcShaders()
        wheelLayer?.recycle()
        wheelLayer = null
        invalidate()
    }

    /** 供外层把玻璃按钮对齐到色轮顶部 */
    fun wheelTopInView(): Float = if (radius > 0f) cy - radius else 0f

    fun cancelInteraction() {
        if (active == MODE_WHEEL || active == MODE_SAT || active == MODE_LUM) {
            active = MODE_NONE
            onChangeEnd?.invoke()
        }
        active = MODE_NONE
        invalidate()
    }

    fun setValue(zone: Int, l: Int, s: Int, h: Int, a: Int) {
        this.zone = zone.coerceIn(0, 2)
        lum = l.coerceIn(-100, 100)
        sat = s.coerceIn(-100, 100)
        val nh = ((h % 360) + 360) % 360
        val hueChanged = nh != hue
        hue = nh
        amt = a.coerceIn(0, 100)
        if (hueChanged && radius > 0f) buildArcShaders()
        if (active != MODE_WHEEL) {
            if (amt <= 0) {
                vx = 0f
                vy = 0f
                zoneHasPointer[this.zone] = false
            } else if (zoneHasPointer[this.zone]) {
                vx = zoneVx[this.zone]
                vy = zoneVy[this.zone]
            } else {
                val vm = vmForAmt(amt)
                val ang = Math.toRadians((-hue - 90).toDouble())
                vx = (vm * cos(ang)).toFloat()
                vy = (vm * sin(ang)).toFloat()
            }
        }
        // 切换分区时把饱和度 / 亮度旋钮同步到该分区自己的数值，避免沿用上一路的位置
        updatePointers()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cx = w / 2f
        cy = h / 2f
        radius = minOf(w * 0.26f, dp(118f), h * 0.48f)
        // 参考图比例：弧条与色轮留出明显间隙；弧条端点上下与色轮上下平齐
        arcR = radius * 1.28f
        val spanSin = ((radius - trackW * 0.5f) / arcR).coerceIn(0.2f, 0.95f)
        arcSpanDeg = Math.toDegrees(kotlin.math.asin(spanSin.toDouble())).toFloat().coerceIn(38f, 58f)
        arcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
        wheelShader = buildWheelShader()
        buildArcShaders()
        wheelLayer?.recycle()
        wheelLayer = null
        updatePointers()
    }

    /**
     * 预生成带透明度渐变的色轮图层：中心完全透明（alpha=0，透出下方图片/背景），
     * 越靠边越实（alpha = 1 - f^4），强度由透明度表达而不是用底色填充。
     */
    private fun ensureWheelLayer(): Bitmap? {
        wheelLayer?.let { return it }
        if (radius <= 0f) return null
        val size = ceil(radius * 2f).toInt().coerceAtLeast(4) + 2
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val off = size / 2f
        c.translate(off - cx, off - cy)
        wheelPaint.shader = wheelShader ?: buildWheelShader()
        c.drawCircle(cx, cy, radius, wheelPaint)
        wheelPaint.shader = null

        val stops = 12
        val maskColors = IntArray(stops + 1)
        val maskPos = FloatArray(stops + 1)
        for (i in 0..stops) {
            val f = i / stops.toFloat()
            // alpha 随半径 r^4 增长：中心完全透明，边缘最实
            val a = f.pow(RADIUS_GAMMA).coerceIn(0f, 1f)
            maskColors[i] = Color.argb((a * 255f).roundToInt(), 255, 255, 255)
            maskPos[i] = f
        }
        wheelMaskPaint.shader = RadialGradient(cx, cy, radius, maskColors, maskPos, Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, radius, wheelMaskPaint)
        wheelMaskPaint.shader = null
        wheelLayer = bmp
        return bmp
    }

    private fun buildWheelShader(): SweepGradient {
        // 顶部红 0°，顺时针色相递减：右紫、下青、左黄绿
        val n = 96
        val colors = IntArray(n + 1)
        // 深色底用低亮度 0.64 的彩色不刺眼；浅色白底必须提亮加饱和，否则外圈发灰发暗
        val isDark = Theme.palette.isDark
        val sat = if (isDark) 0.64f else 0.80f
        val value = if (isDark) 0.64f else 0.96f
        for (i in 0..n) {
            val deg = i * 360f / n
            val h = ((270f - deg) % 360f + 360f) % 360f
            colors[i] = Color.HSVToColor(floatArrayOf(h, sat, value))
        }
        return SweepGradient(cx, cy, colors, null)
    }

    private fun buildArcShaders() {
        if (radius <= 0f) return
        val p = Theme.palette
        // 左弧：低饱和灰 → 当前色相的低饱和 → 当前色相的高饱和
        val h = hue.toFloat()
        satShader = SweepGradient(
            cx, cy,
            intArrayOf(satLowColor(h), satLowColor(h), satMidColor(h), satHighColor(h), satLowColor(h)),
            floatArrayOf(0f, 125f / 360f, 180f / 360f, 235f / 360f, 1f)
        )
        // 亮度弧：下（-，压暗）→ 上（+，提亮）。浅色模式同样是黑 → 灰 → 白，不能为了在浅底上显眼而反色
        val lumLow = if (p.isDark) 0x44FFFFFF.toInt() else 0xFF1C1C1E.toInt()
        val lumMid = if (p.isDark) 0x99C8C8C8.toInt() else 0xFF6C6C70.toInt()
        val lumHigh = 0xFFFFFFFF.toInt()
        // 右弧 55°(下) → 0° → 305°(上)：暗 → 亮
        lumShader = SweepGradient(
            cx, cy,
            intArrayOf(lumMid, lumLow, lumLow, lumMid, lumHigh, lumMid),
            floatArrayOf(0f, 55f / 360f, 180f / 360f, 260f / 360f, 305f / 360f, 1f)
        )
    }

    private fun satHighColor(h: Float): Int =
        Color.HSVToColor(floatArrayOf(h, 0.92f, if (Theme.palette.isDark) 0.95f else 0.88f))

    private fun satMidColor(h: Float): Int =
        Color.HSVToColor(floatArrayOf(h, 0.50f, if (Theme.palette.isDark) 0.82f else 0.78f))

    private fun satLowColor(h: Float): Int =
        Color.HSVToColor(floatArrayOf(h, 0.14f, if (Theme.palette.isDark) 0.58f else 0.72f))

    private fun updatePointers() {
        // 左弧：180° 为 0，+ 方向朝上（235°），- 方向朝下（125°）
        val satAng = Math.toRadians(180.0 + sat / 100.0 * arcSpanDeg).toFloat()
        satPoint = (cx + arcR * cos(satAng)) to (cy + arcR * sin(satAng))
        // 右弧：0° 为 0，+ 方向朝上（-55°），- 方向朝下（55°）
        val lumAng = Math.toRadians(-lum / 100.0 * arcSpanDeg).toFloat()
        lumPoint = (cx + arcR * cos(lumAng)) to (cy + arcR * sin(lumAng))
    }

    private fun wheelPoint(): Pair<Float, Float> {
        val vm = hypot(vx, vy)
        if (vm <= 1e-5f) return cx to cy
        val r = 1f - exp(-vm)
        val ang = atan2(vy, vx)
        val rr = r * (radius - knobR - dp(2f))
        return (cx + rr * cos(ang)) to (cy + rr * sin(ang))
    }

    override fun onDraw(canvas: Canvas) {
        if (radius <= 0f) return
        val p = Theme.palette

        // 中心透明、边缘渐实的色轮图层（强度以 alpha 表达，可透出下方图片）
        val layer = ensureWheelLayer()
        if (layer != null) {
            canvas.drawBitmap(layer, cx - layer.width / 2f, cy - layer.height / 2f, null)
        } else {
            wheelPaint.shader = wheelShader ?: buildWheelShader()
            canvas.drawCircle(cx, cy, radius, wheelPaint)
            wheelPaint.shader = null
        }

        ringPaint.color = if (p.isDark) 0x33FFFFFF else 0x1A000000
        canvas.drawCircle(cx, cy, radius, ringPaint)
        // 中心淡淡小圆点
        dotPaint.color = if (p.isDark) 0x55FFFFFF else 0x44000000
        canvas.drawCircle(cx, cy, dp(2.1f), dotPaint)

        drawArc(canvas, left = true)
        drawArc(canvas, left = false)

        // 色轮指示点（不画连线）
        val (wx, wy) = wheelPoint()
        canvas.drawCircle(wx, wy + dp(1f), knobR + dp(0.6f), knobShadow)
        canvas.drawCircle(wx, wy, knobR, indicatorFill)
        canvas.drawCircle(wx, wy, knobR, indicatorStroke)
    }

    private fun drawArc(canvas: Canvas, left: Boolean) {
        trackPaint.shader = if (left) satShader else lumShader
        val startWhole = if (left) 180f - arcSpanDeg else -arcSpanDeg
        if (!left && !Theme.palette.isDark) {
            trackOutlinePaint.strokeWidth = trackW + dp(1.8f)
            trackOutlinePaint.color = 0x1F000000
            canvas.drawArc(arcRect, startWhole, arcSpanDeg * 2f, false, trackOutlinePaint)
        }
        canvas.drawArc(arcRect, startWhole, arcSpanDeg * 2f, false, trackPaint)
        trackPaint.shader = null
        val (px, py) = if (left) satPoint else lumPoint
        canvas.drawCircle(px, py + dp(1f), knobR + dp(0.5f), knobShadow)
        canvas.drawCircle(px, py, knobR, knobFill)
        canvas.drawCircle(px, py, knobR, knobStroke)
    }

    private fun dist(x1: Float, y1: Float, x2: Float, y2: Float): Float = hypot(x1 - x2, y1 - y2)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (radius <= 0f) return super.onTouchEvent(event)
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val dx = x - cx
                val dy = y - cy
                val rr = hypot(dx, dy)
                if (abs(rr - arcR) <= dp(24f)) {
                    val deg = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
                    val leftDelta = normDelta(deg - 180f)
                    val rightDelta = normDelta(deg)
                    if (leftDelta in (-arcSpanDeg - 8f)..(arcSpanDeg + 8f)) {
                        active = MODE_SAT
                        parent?.requestDisallowInterceptTouchEvent(true)
                        onChangeStart?.invoke(MODE_SAT)
                        updateSat(leftDelta / arcSpanDeg * 100f)
                        return true
                    }
                    if (rightDelta in (-arcSpanDeg - 8f)..(arcSpanDeg + 8f)) {
                        active = MODE_LUM
                        parent?.requestDisallowInterceptTouchEvent(true)
                        onChangeStart?.invoke(MODE_LUM)
                        updateLum(-rightDelta / arcSpanDeg * 100f)
                        return true
                    }
                }
                if (rr <= radius + dp(4f)) {
                    active = MODE_WHEEL
                    lastX = x
                    lastY = y
                    parent?.requestDisallowInterceptTouchEvent(true)
                    onChangeStart?.invoke(MODE_WHEEL)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                when (active) {
                    MODE_WHEEL -> {
                        // 中心区保持虚拟向量累积（低于吸附阈值也不清零），保证圆点能随手移动
                        val dx = (x - lastX) / radius * WHEEL_GAIN
                        val dy = (y - lastY) / radius * WHEEL_GAIN
                        lastX = x
                        lastY = y
                        vx += dx
                        vy += dy
                        val raw = hypot(vx, vy)
                        if (raw > MAX_VM) {
                            val k = MAX_VM / raw
                            vx *= k
                            vy *= k
                        }
                        val vm = hypot(vx, vy)
                        zoneVx[zone] = vx
                        zoneVy[zone] = vy
                        zoneHasPointer[zone] = vm > 1e-5f
                        val r = 1f - exp(-vm)
                        val nextAmt = amtFromRadius(r)
                        val nextHue = normHue(-Math.toDegrees(atan2(vy, vx).toDouble()) - 90.0)
                        // 不设回弹死区：轻微移动也保留在当前位置，不再自动弹回圆心
                        applyValues(hue = nextHue, amt = nextAmt)
                        invalidate()
                        return true
                    }
                    MODE_SAT -> {
                        val dx = x - cx
                        val dy = y - cy
                        val deg = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
                        val delta = normDelta(deg - 180f)
                        updateSat(delta / arcSpanDeg * 100f)
                        return true
                    }
                    MODE_LUM -> {
                        val dx = x - cx
                        val dy = y - cy
                        val deg = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
                        val delta = normDelta(deg)
                        updateLum(-delta / arcSpanDeg * 100f)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                when (active) {
                    MODE_WHEEL, MODE_SAT, MODE_LUM -> {
                        active = MODE_NONE
                        onChangeEnd?.invoke()
                        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                        return true
                    }
                }
                active = MODE_NONE
            }
        }
        return active != MODE_NONE || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updateSat(v: Float) {
        val nv = v.roundToInt().coerceIn(-100, 100)
        if (nv != sat) {
            sat = nv
            updatePointers()
            onChange?.invoke(lum, sat, hue, amt)
            invalidate()
        }
    }

    private fun updateLum(v: Float) {
        val nv = v.roundToInt().coerceIn(-100, 100)
        if (nv != lum) {
            lum = nv
            updatePointers()
            onChange?.invoke(lum, sat, hue, amt)
            invalidate()
        }
    }

    private fun applyValues(hue: Int, amt: Int) {
        if (hue == this.hue && amt == this.amt) return
        val hueChanged = hue != this.hue
        this.hue = hue
        this.amt = amt
        if (hueChanged && radius > 0f) buildArcShaders()
        updatePointers()
        onChange?.invoke(lum, sat, this.hue, this.amt)
        invalidate()
    }

    private fun normDelta(v: Float): Float {
        var d = v
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        return d
    }

    private fun normHue(v: Double): Int = (((v % 360.0) + 360.0) % 360.0).roundToInt().coerceIn(0, 359)

    private fun vmForAmt(a: Int): Float {
        if (a <= 0) return 0f
        val r = (a / 100f).pow(1f / RADIUS_GAMMA).coerceIn(0f, 0.9985f)
        return (-ln(1f - r)).coerceAtMost(MAX_VM)
    }

    private fun amtFromRadius(r: Float): Int {
        if (r <= 0f) return 0
        // 只要圆点离开圆心就至少记 1%，轻微移动不会因为四舍五入变成 0 而看起来回弹
        val raw = r.pow(RADIUS_GAMMA) * 100f
        return if (raw > 0f) raw.toInt().coerceAtLeast(1).coerceAtMost(100) else 0
    }

    companion object {
        /** 强度随半径非线性：中心更弱、边缘更强 */
        private const val RADIUS_GAMMA = 4.0f
        /** 色轮拖动整体增益：越小阻尼越强 */
        private const val WHEEL_GAIN = 0.74f
        private const val MAX_VM = 7.0f
        private const val MODE_NONE = 0
        const val MODE_WHEEL = 1
        const val MODE_SAT = 2
        const val MODE_LUM = 3
    }
}