package com.heifviewer.ui

import kotlin.math.abs
import kotlin.math.min

/**
 * 手感物理：只放"位移怎么变"的数学，不碰任何 View。
 *
 * 两个原语：
 *   - [rubberBand]：iOS 的橡皮筋函数，越拉越沉，小位移近似 1:1；
 *   - [Spring]：带初速的二阶弹簧，按 4ms 子步积分，掉帧也不会炸。
 *
 * 曲线只在这里定义，查看器、抽屉、网格共用一套手感，不会出现"翻页软、回弹硬"。
 */

/**
 * Apple 的橡皮筋（UIScrollView 的 `rubberBandDistance`）：
 * `f(x, d, c) = (1 - 1/(x*c/d + 1)) * d`。
 *
 * @param delta 手指越过边界的距离（px，可正可负）
 * @param dimension 允许被拉出的"维度"，一般给屏幕短边或内容高度的一半
 */
fun rubberBand(delta: Float, dimension: Float, c: Float = 0.55f): Float {
    if (dimension <= 0f) return delta * 0.08f
    val d = abs(delta)
    if (d < 0.01f) return 0f
    val sign = if (delta < 0f) -1f else 1f
    return sign * (1f - 1f / (d * c / dimension + 1f)) * dimension
}

/**
 * [rubberBand] 的反函数：`y = f(x)` 已知，求原来的手指位移 x。
 * 打断一次越界吸附时要靠它把"已经压过的位移"还原成手指真实走过的距离，
 * 否则继续拖会二次压缩，越拉越黏。
 */
fun rubberBandInverse(y: Float, dimension: Float, c: Float = 0.55f): Float {
    if (dimension <= 0f) return y * 12.5f
    val d = abs(y)
    if (d < 0.01f) return 0f
    val sign = if (y < 0f) -1f else 1f
    val capped = d.coerceAtMost(dimension * 0.999f)
    return sign * (dimension / (dimension - capped) - 1f) * dimension / c
}

/**
 * 二阶弹簧。`value` 是当前位置，`velocity` 是当前速度（单位/秒），`target` 是落点。
 *
 * ω 越大越快，ζ < 1 才有回弹；ζ = 1 临界阻尼，刚好不回弹。
 * 步进固定 4ms，保证 120Hz / 掉帧时都收敛。
 */
class Spring(
    var value: Float = 0f,
    var velocity: Float = 0f,
    var target: Float = 0f,
    var omega: Float = 24f,
    var zeta: Float = 0.88f,
    private val posEps: Float = 0.5f,
    private val velEps: Float = 20f
) {

    fun reset(value: Float, velocity: Float, target: Float) {
        this.value = value
        this.velocity = velocity
        this.target = target
    }

    /** 返回 false 表示已经停在 target 上。 */
    fun step(dtMs: Float): Boolean {
        var left = dtMs
        while (left > 0f) {
            val dt = min(left, 4f) / 1000f
            val accel = -omega * omega * (value - target) - 2f * zeta * omega * velocity
            velocity += accel * dt
            value += velocity * dt
            left -= 4f
        }
        if (abs(velocity) < velEps && abs(value - target) < posEps) {
            value = target
            velocity = 0f
            return false
        }
        return true
    }
}


/**
 * 从 0 到 1 的三次 Hermite 进度：起点速度 m0（归一化到全程单位），终点速度为 0。
 * 用来自手势松手后把当前速度直接交给收尾动画，避免"顿一下再走"。
 */
fun hermite01(t: Float, m0: Float): Float {
    val c = t.coerceIn(0f, 1f)
    val t2 = c * c
    val t3 = t2 * c
    return m0 * (t3 - 2f * t2 + c) + t2 * (3f - 2f * c)
}
