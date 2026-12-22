package com.heifviewer.ui

import android.content.Context
import android.graphics.RectF
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sign

/**
 * 全局配色入口。实际值按当前主题（[Theme.isDark]）从 [ThemePalette] 取，
 * 调用方只认这套语义名，不关心深浅色具体数值。
 */
object Palette {
    val BG get() = Theme.palette.bg
    val CELL get() = Theme.palette.cell
    val CARD get() = Theme.palette.card
    val TEXT get() = Theme.palette.text
    val TEXT_BRIGHT get() = Theme.palette.textBright
    val TEXT_SECONDARY get() = Theme.palette.textSecondary
    val TEXT_DIM get() = Theme.palette.textDim
    val TEXT_FAINT get() = Theme.palette.textFaint
    val TEXT_AUX get() = Theme.palette.textAux
    val SEC_BUTTON get() = Theme.palette.secButton
    val ICON_BRIGHT get() = Theme.palette.iconBright
    val ROW get() = Theme.palette.rowFill
    val HAIRLINE get() = Theme.palette.hairline
    val PILL_FILL get() = Theme.palette.pillFill
}

fun Context.dp(v: Float): Float = v * resources.displayMetrics.density
fun Context.dpi(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

/**
 * 弹窗/浮层的响应式宽度：按当前窗口实际可用宽度算，不写死手机尺寸。
 *
 * - 手机：标准卡片上限 300dp、宽面板 340dp，两侧留足边距，不会顶满屏幕；
 * - 平板（可用宽度 ≥ 600dp）：标准卡片 320~400dp、宽面板 360~460dp、条形菜单 220~280dp，
 *   比手机宽松但封顶，不会因为屏幕很宽就继续拉长；分屏/小窗窄到手机宽度时自动按手机规则收。
 * - compact = true 用于条形菜单（如长按文件夹菜单）。
 */
fun Context.dialogWidth(availablePx: Int = 0, wide: Boolean = false, compact: Boolean = false): Int {
    val dm = resources.displayMetrics
    val avail = if (availablePx > 0) availablePx else dm.widthPixels
    val d = dm.density
    val availDp = avail / d
    val tablet = availDp >= 600f
    val targetDp = when {
        compact -> if (tablet) (availDp * 0.30f).coerceIn(220f, 280f)
        else (availDp * 0.62f).coerceAtMost(216f)
        wide -> if (tablet) (availDp * 0.56f).coerceIn(360f, 460f)
        else (availDp * 0.90f).coerceAtMost(340f)
        else -> if (tablet) (availDp * 0.48f).coerceIn(320f, 400f)
        else (availDp * 0.86f).coerceAtMost(300f)
    }
    val sideDp = when {
        compact -> if (tablet) 48f else 32f
        wide -> if (tablet) 80f else 48f
        else -> if (tablet) 64f else 40f
    }
    val maxFit = (avail - (sideDp * d).toInt()).coerceAtLeast(1)
    return (targetDp * d).toInt().coerceAtMost(maxFit)
}

/** 全站统一的动效时长档位（毫秒）：微交互 / 控件 / 浮层 / 主转场。 */
object Motion {
    const val MICRO_MS = 70L
    const val CONTROL_MS = 180L
    const val OVERLAY_MS = 220L
    const val HERO_MS = 320L
    const val CHROME_IN_MS = 200L
    const val CHROME_OUT_MS = 220L
}

/** 统一的曲线：进入快、收尾软。 */
object Curves {
    val Standard: Interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    val Decel: Interpolator = PathInterpolator(0.22f, 0.68f, 0.12f, 1f)
    val Open: Interpolator = PathInterpolator(0.25f, 0.62f, 0.25f, 1f)
    val Spring: Interpolator = PathInterpolator(0.34f, 1.3f, 0.64f, 1f)

    /**
     * 两端都缓的"柔"曲线：起步斜率 0.4（有一点反应但不弹），中段峰值约 1.6，末端收平。
     * 交叉淡化用它。Decel 那种 3.1 的起步斜率，一帧就推掉 20% 的画面，看着"闪"。
     */
    val Soft: Interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
}

/** 把一个值压进 [lo, hi]，越界部分按 0.35 的系数衰减（橡皮筋）。 */
fun rubber(v: Float, lo: Float, hi: Float, give: Float = 0.35f): Float = when {
    v < lo -> lo + (v - lo) * give
    v > hi -> hi + (v - hi) * give
    else -> v
}

/** 从 from 走到 to，越远越慢，返回下一步的位置（指数趋近，天然单调）。 */
fun approach(from: Float, to: Float, tauMs: Float, dtMs: Float): Float {
    if (tauMs <= 0f) return to
    val k = 1f - kotlin.math.exp(-dtMs / tauMs)
    return from + (to - from) * k
}

fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

fun lerpRect(out: RectF, a: RectF, b: RectF, t: Float) {
    out.set(
        lerp(a.left, b.left, t),
        lerp(a.top, b.top, t),
        lerp(a.right, b.right, t),
        lerp(a.bottom, b.bottom, t)
    )
}

/** 图片按 aspect 在 box 里居中完整显示（FIT_CENTER），返回实际矩形。 */
fun fitRect(out: RectF, boxW: Float, boxH: Float, aspect: Float) {
    val ar = if (aspect > 0.01f) aspect else 1.5f
    var w = boxW
    var h = w / ar
    if (h > boxH) {
        h = boxH
        w = h * ar
    }
    val l = (boxW - w) / 2f
    val t = (boxH - h) / 2f
    out.set(l, t, l + w, t + h)
}

/**
 * 一帧一帧跑物理的小引擎：本页的滑行、回弹都走它。
 * step(dtMs) 返回 true 表示还要下一帧。
 */
class FrameLoop(
    private val host: android.view.View,
    private val step: (dtMs: Float) -> Boolean
) : Runnable {

    private var last = 0L
    var isRunning = false
        private set

    fun start() {
        if (isRunning) return
        isRunning = true
        last = 0L
        host.postOnAnimation(this)
    }

    fun stop() {
        isRunning = false
        host.removeCallbacks(this)
    }

    override fun run() {
        if (!isRunning) return
        val now = android.os.SystemClock.uptimeMillis()
        // 首帧不能写死 16ms：120Hz 屏一帧只有约 8.3ms，按 16ms 起步会让动画第一帧多走一倍。
        val nominal = 1000f / (host.display?.refreshRate ?: 60f).let {
            if (it in 30f..240f) it else 60f
        }
        val dt = if (last == 0L) nominal.coerceIn(1f, 32f)
        else (now - last).toFloat().coerceIn(1f, 32f)
        last = now
        if (step(dt)) host.postOnAnimation(this) else isRunning = false
    }
}

/** 速度方向的符号，0 速度给 0。 */
fun signOrZero(v: Float): Float = if (abs(v) < 1e-4f) 0f else sign(v)

fun clamp(v: Float, lo: Float, hi: Float): Float = max(lo, kotlin.math.min(hi, v))