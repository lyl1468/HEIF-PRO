package com.heifviewer.ui.viewer

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout
import com.heifviewer.ui.Curves
import com.heifviewer.ui.Motion
import kotlin.math.abs

/**
 * 浮在照片之上的一层控件（状态栏区域的 HDR/SDR 药丸、以后的更多按钮）。
 *
 * 这一层的存在意义就是**绝不参与布局协商**——单击显示/隐藏时，
 * 照片连一帧都不能动。为此：
 *
 *  1. 自己是全屏的，从不消费 window insets，也不设 `fitsSystemWindows`；
 *  2. 避让系统栏用 `translationY`，改位置不触发布局（改 margin 会 requestLayout 整棵树）；
 *  3. 显隐只动自己的 `alpha`，**不碰 visibility**。GONE↔VISIBLE 会触发
 *     `requestLayout`，那一下整棵查看器就会重新布局，图片跟着跳一格——这是老 bug。
 *  4. 收起状态下 `isShown` 为 false，命中测试也据此短路，不会出现"看不见还能点"。
 */
class ChromeOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    /** 逻辑上的显隐（与 alpha 解耦：动画途中也算"已经显示"）。
     *  不能叫 isShown —— View 自带 `isShown()`，会撞 JVM 签名。 */
    var isRevealed: Boolean = false
        private set

    private var safeTopPx = 0

    init {
        // 全屏铺满，但永远不吃 insets
        isClickable = false
        isFocusable = false
        alpha = 0f
    }

    /**
     * 顶部安全区（状态栏 / 刘海高度）。用 translation 挪，不动 layoutParams。
     * 取"见过的最大值"由调用方负责，这里只管应用。
     */
    fun setSafeTop(px: Int) {
        if (px == safeTopPx) return
        safeTopPx = px
        for (i in 0 until childCount) {
            getChildAt(i).translationY = px.toFloat()
        }
    }

    override fun onViewAdded(child: android.view.View) {
        super.onViewAdded(child)
        // 后加进来的孩子也要立刻对齐安全区
        child.translationY = safeTopPx.toFloat()
    }

    /** 显示/隐藏。只动 alpha，不碰 visibility、不 requestLayout。 */
    fun setShown(shown: Boolean, animated: Boolean = true) {
        if (shown == isRevealed) return
        isRevealed = shown
        animate().cancel()
        val target = if (shown) 1f else 0f
        if (!animated || abs(alpha - target) < 0.01f) {
            alpha = target
            return
        }
        animate()
            .alpha(target)
            .setDuration(if (shown) Motion.CHROME_IN_MS else Motion.CHROME_OUT_MS)
            .setInterpolator(if (shown) Curves.Decel else Curves.Standard)
            .start()
    }

    /** 立刻收起，不留动画（打开/退出转场时用，避免半透明浮层跟着飞） */
    fun hideNow() {
        isRevealed = false
        animate().cancel()
        alpha = 0f
    }
}
