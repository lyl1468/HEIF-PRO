package com.heifviewer.ui

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * 按钮的"接手指的盒子"。
 *
 * 视觉上按钮还是 36dp，但手指实际能按到的范围往外多吃 4dp，凑到 44dp ——
 * 和 iOS 那条 44pt 的最小可点面积对齐。手指落在按钮外面的那圈空白里，
 * 事件会被转给最近的那颗按钮，按下去照样有按压反馈。
 *
 * 盒子本身比按钮高 44，靠上下各 -4dp 的负外边距把自己塞回原来的排版位置，
 * 所以加宽热区不会把顶栏撑高、也不会挪动标题基线。
 */
class HitFrame @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    /** 往外吃多少 dp。默认 4：36 的视觉 + 4×2 = 44 的手感 */
    var hitSlopDp = 4f

    private val r = Rect()
    private var target: View? = null
    private val slop get() = (hitSlopDp * resources.displayMetrics.density).roundToInt()

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) target = pick(ev.x, ev.y)
        val t = target
        if (t != null) {
            // 事件坐标还是这个盒子里的，转给子控件前要先平移到它自己的坐标
            val e = MotionEvent.obtain(ev)
            e.offsetLocation(-t.left.toFloat(), -t.top.toFloat())
            val handled = t.dispatchTouchEvent(e)
            e.recycle()
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                target = null
            }
            return handled || t.isClickable
        }
        return super.dispatchTouchEvent(ev)
    }

    /** 从最上面那层往下找：后面画的孩子压在前面，所以倒着遍历 */
    private fun pick(x: Float, y: Float): View? {
        for (i in childCount - 1 downTo 0) {
            val c = getChildAt(i)
            if (c.visibility != VISIBLE || !c.isEnabled) continue
            c.getHitRect(r)
            r.inset(-slop, -slop)
            if (r.contains(x.toInt(), y.toInt())) return c
        }
        return null
    }
}
