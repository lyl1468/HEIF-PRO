package com.heifviewer.ui

import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.OverScroller
import android.widget.ScrollView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 带 iOS 橡皮筋的 ScrollView（给「添加到精选集」弹窗里那列文件夹用）。
 *
 * 系统 ScrollView 越界只有一条发光弧，关掉 overScrollMode 之后就彻底死板；
 * iOS 那边到顶/到底继续拉，内容是跟着手走的，松手才弹回去。这里自己实现：
 *
 * - 越界那一段不让系统滚，改成把内容整块平移，位移走 iOS 那条阻尼公式
 *   （拉得越深增量越小，最多 56dp），所以手感是"越拉越沉"；
 * - 松手按手指速度回弹（[Curves.Spring]，和全站同一套曲线）；
 * - 列表本来就没滚满一屏时，上下都能拉出来，一样回弹；
 * - **快速甩（fling）冲到顶/底也照样冲出去再弹回来**：系统的 fling 一撞边就硬停，
 *   这里抬手后把系统那段 fling 停掉，自己用同一份速度跑一条带越界的轨迹。
 */
class BouncyScrollView @JvmOverloads constructor(
    context: Context
) : ScrollView(context) {

    /** 越界最多拉出这么多，再多也不动 */
    private val maxPull = context.dp(56f)

    /** 当前越界位移：正 = 顶部往下拉，负 = 底部往上推 */
    private var pull = 0f
    private var downY = 0f
    /** 这次手势是不是已经认定在"越界拉扯" */
    private var pulling = false
    private var tracker: VelocityTracker? = null
    private var settleAnim: android.animation.ValueAnimator? = null

    /** 自己接管的那条 fling 轨迹：允许越过 [0, max] 各 [maxPull]，越出去的部分交给橡皮筋 */
    private val flingScroller = OverScroller(context)
    private var flinging = false
    /** 上一帧落在哪：越界之后 OverScroller 会"钉"在边界上耗完剩余时间，不能再等它 */
    private var lastFlingY = Int.MIN_VALUE
    private val flingTick = object : Runnable {
        override fun run() {
            if (!flinging) return
            if (!flingScroller.computeScrollOffset()) {
                flinging = false
                // 冲出去的那一段收回来
                settle(0f)
                return
            }
            val y = flingScroller.currY
            val max = scrollRange()
            // 钉在边界不动的下一帧就直接收尾：否则会在越界位置上僵几百毫秒才弹回来
            if (y == lastFlingY && (y < 0 || y > max)) {
                flinging = false
                flingScroller.abortAnimation()
                settle(0f)
                return
            }
            lastFlingY = y
            when {
                y < 0 -> {
                    scrollTo(0, 0)
                    applyPull(rubber(-y.toFloat()))
                }
                y > max -> {
                    scrollTo(0, max)
                    applyPull(-rubber((y - max).toFloat()))
                }
                else -> {
                    scrollTo(0, y)
                    applyPull(0f)
                }
            }
            postOnAnimation(this)
        }
    }

    init {
        overScrollMode = View.OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = ev.y
                pulling = false
                settleAnim?.cancel()
                stopFling()
                tracker?.recycle()
                tracker = VelocityTracker.obtain().apply { addMovement(ev) }
            }

            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(ev)
                if (!pulling) {
                    val dy = ev.y - downY
                    // 只有"已经到头还继续往外拉"才算越界；界内一律交给系统滚
                    if (dy > 0 && !canScrollVertically(-1)) pulling = true
                    else if (dy < 0 && !canScrollVertically(1)) pulling = true
                }
            }
        }
        return pulling || super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(ev)
                if (pulling) {
                    val dy = ev.y - downY
                    // 手往回带的时候，橡皮筋跟着收，不用等松手
                    applyPull(rubber(dy))
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pulling) {
                    var vy = 0f
                    tracker?.let {
                        it.computeCurrentVelocity(1000)
                        vy = it.yVelocity
                    }
                    settle(vy)
                    tracker?.recycle()
                    tracker = null
                    pulling = false
                    return true
                }
                // 界内抬手：先让系统照常收尾，再把它的 fling 停掉、换成带越界的那条
                var vy = 0f
                tracker?.let {
                    it.computeCurrentVelocity(1000)
                    vy = it.yVelocity
                }
                val handled = super.onTouchEvent(ev)
                // smoothScrollBy(0,0) 会把系统刚起的那条 fling 顶掉（ScrollView 内部 startScroll），
                // 换成我们这条带越界的轨迹；位移是 0，不会自己动
                smoothScrollBy(0, 0)
                stopFling()
                if (abs(vy) > MIN_FLING) startFling(-vy)
                tracker?.recycle()
                tracker = null
                return handled
            }
        }
        return super.onTouchEvent(ev)
    }

    /** 内容能滚多远（不够一屏就是 0） */
    private fun scrollRange(): Int {
        val child = getChildAt(0) ?: return 0
        return (child.height + paddingTop + paddingBottom - height).coerceAtLeast(0)
    }

    /**
     * 用自己的轨迹跑这一下甩动。
     *
     * 起点是当前滚动位置，可跑区间向两边各放 3 倍 [maxPull]：OverScroller 在越界区间里
     * 是一路减速的，1 倍不够冲，甩得狠的时候视觉上只能露出十几 dp。给 3 倍的余量，
     * 再由 [rubber] 压到 56dp 上限 —— 冲出去的深度跟着速度走，但最多就是这一档。
     */
    private fun startFling(velocityY: Float) {
        val max = scrollRange()
        val over = maxPull.roundToInt() * 3
        flingScroller.fling(0, scrollY, 0, velocityY.roundToInt(), 0, 0, -over, max + over)
        flinging = true
        lastFlingY = Int.MIN_VALUE
        postOnAnimation(flingTick)
    }

    private fun stopFling() {
        if (flinging) {
            flinging = false
            flingScroller.abortAnimation()
        }
    }

    /** iOS 那条阻尼：x 越大增量越小，极限正好是 [maxPull] */
    private fun rubber(raw: Float): Float {
        if (raw == 0f) return 0f
        val c = 0.55f
        val d = maxPull / c
        val dragged = (1f - 1f / (abs(raw) * c / d + 1f)) * d
        return if (raw > 0) dragged else -dragged
    }

    private fun applyPull(v: Float) {
        pull = v
        getChildAt(0)?.translationY = v
    }

    private fun settle(velocity: Float) {
        settleAnim?.cancel()
        if (pull == 0f) return
        val from = pull
        val anim = android.animation.ValueAnimator.ofFloat(from, 0f)
        // 甩得越快弹得越短促；上限压住，别让"轻轻一拉"拖成一秒
        anim.duration = (320f - abs(velocity) * 0.08f).toLong().coerceIn(200L, 340L)
        anim.interpolator = Curves.Spring
        anim.addUpdateListener { applyPull(it.animatedValue as Float) }
        anim.start()
        settleAnim = anim
    }

    override fun onDetachedFromWindow() {
        settleAnim?.cancel()
        stopFling()
        tracker?.recycle()
        tracker = null
        super.onDetachedFromWindow()
    }

    private companion object {
        /** 低于这个速度就当没甩，普通抬手会让列表自然停住 */
        const val MIN_FLING = 600f
    }
}