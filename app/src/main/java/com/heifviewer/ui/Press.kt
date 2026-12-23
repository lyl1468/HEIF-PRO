package com.heifviewer.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.TimeInterpolator
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.animation.OvershootInterpolator
import java.util.WeakHashMap

/**
 * 按压回弹：全应用所有按钮共用的一下"duang"。
 *
 * 按钮的尺寸和按压倍率统一看 [ButtonKind]；按下时按对应档位从中心等比放大
 * （小按钮 1.10、大按钮 1.05、整行 1.02、底栏 1.10、分段 1.04、芯片 1.06），
 * 松开后用 [OvershootInterpolator] 带过冲地回到 1.0 —— 就是 iOS 那种
 * "按一下，果冻抖一下"的手感，而不是线性缩放的死板动画。
 *
 * 只动 scaleX / scaleY，不动 alpha、不动背景：颜色归各按钮自己的状态管。
 */
object Press {

    /**
     * 旧档位常量只留给非按钮的特殊控件（例如导出层的接力卡片）做兼容。
     * 新按钮一律用 [ButtonKind]，不要再自己填倍率，见 `ButtonSpec.kt`。
     */
    const val DOWN_SCALE = 1.2f
    const val CAPSULE_SCALE = 1.1f
    const val CHIP_SCALE = 1.06f
    const val DOWN_MS = 70L
    const val UP_MS = 340L

    /** 张力给到 2.6：回弹越过原尺寸约 10%，看得见，但不会晃成弹簧门 */
    val BOUNCE = OvershootInterpolator(2.6f)

    /** 每颗 View 自己的缩放动画，换下一帧前先把老的停掉 */
    private val running = WeakHashMap<View, ObjectAnimator>()

    /** 已经放开裁切的 View（爬一遍父链只做一次） */
    private val unclipped = WeakHashMap<View, Boolean>()

    /**
     * 给任何 View 喂一个触摸事件：按下胀、抬起回弹。返回原判，不吞事件。
     *
     * @param downScale 这一颗自己的按下倍率，默认就是全站的 1.2；
     *        特别宽/特别靠边的控件可以传小一点（比如底栏胶囊 1.1）
     */
    fun feed(v: View, e: MotionEvent, downScale: Float = DOWN_SCALE, unclip: Boolean = true) {
        if (!v.isEnabled) return
        if (unclip) unclip(v)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> scale(v, downScale, DOWN_MS, Curves.Decel)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> scale(v, 1f, UP_MS, BOUNCE)
        }
    }

    /**
     * 用 [ObjectAnimator] 而不是 `v.animate()`。
     *
     * `v.animate()` 是每颗 View **唯一**的 ViewPropertyAnimator：界面别的地方（比如顶栏
     * 进出多选时的淡出淡入）随手 `v.animate().alpha(0f)`，就会把正在跑的回弹动画 cancel 掉，
     * 于是 scale 停在 1.2 —— 「选择」按完不回弹就是这个原因。ObjectAnimator 是独立的一路，
     * 只碰 scale，和谁都不抢。
     */
    private fun scale(v: View, target: Float, ms: Long, interp: TimeInterpolator) {
        running.remove(v)?.cancel()
        val a = ObjectAnimator.ofPropertyValuesHolder(
            v,
            PropertyValuesHolder.ofFloat(View.SCALE_X, v.scaleX, target),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, v.scaleY, target)
        )
        a.duration = ms
        a.interpolator = interp
        a.start()
        running[v] = a
    }

    /**
     * 叶子按钮（图标按钮、文字按钮）直接挂上：点击照旧，手感多一层。
     *
     * @param downScale 这一颗自己的按下倍率；弹窗里那两颗（取消 / 删除）只给 1.05，
     *        弹窗本体不动，按钮抖太狠会显得整张卡片在晃
     */
    fun attach(v: View, downScale: Float = DOWN_SCALE, unclip: Boolean = true) =
        leaf(v, v, downScale, unclip)

    /**
     * 手指落在 [leaf] 上，胀大的是 [animated] —— 一颗胶囊里包着两个图标按钮时用这条：
     * 按在信息上，胀的是整个胶囊壳（而不是图标自己在小框里变形，那样看着像错位）。
     */
    fun attach(leaf: View, animated: View, downScale: Float = DOWN_SCALE, unclip: Boolean = true) =
        leaf(leaf, animated, downScale, unclip)

    /** 新按钮统一入口：只传 [ButtonKind]，尺寸和倍率都由规格表决定 */
    fun attach(v: View, kind: ButtonKind, unclip: Boolean = true) =
        attach(v, kind.pressScale, unclip)

    /** 一颗胶囊里包着多颗图标按钮时：按在叶子上，整颗胶囊按 [kind] 放大 */
    fun attach(leaf: View, animated: View, kind: ButtonKind, unclip: Boolean = true) =
        attach(leaf, animated, kind.pressScale, unclip)

    private fun leaf(leaf: View, animated: View, downScale: Float, unclip: Boolean) {
        leaf.setOnTouchListener { _, e ->
            feed(animated, e, downScale, unclip)
            false
        }
    }

    /**
     * 从这颗 View 往上把容器裁切放开，但停在 [GlassCard] 之前。
     *
     * 按钮放大后超出自身 bounds，行容器（LinearLayout / FrameLayout）默认
     * `clipChildren=true` 会把它切掉，所以按钮到卡片之间的父容器必须放开裁切。
     * 卡片本身仍保留裁切：按钮规格已经给卡片内边距留足了放大空间，卡片这一层
     * 只负责兜底，防止异常情况下真的冲出弹窗圆角。
     */
    fun unclip(v: View) {
        if (unclipped[v] == true) return
        var p: ViewParent? = v.parent
        if (p == null) return
        while (p is ViewGroup) {
            // 卡片自身不放开：按钮的放大余量靠卡片内边距消化，不能涨出弹窗边界
            // （GlassCard 已设 clipToPadding=false，并在 dispatchDraw 按圆角裁剪兜底）
            if (p is GlassCard) break
            if (p.clipChildren) p.clipChildren = false
            if (p.clipToPadding) p.clipToPadding = false
            p = p.parent
        }
        unclipped[v] = true
    }
}
