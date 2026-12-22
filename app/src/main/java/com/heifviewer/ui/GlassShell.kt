package com.heifviewer.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View

/**
 * 一颗浮在内容上的玻璃：HDR 药丸 / 工具排胶囊 / 删除圆钮 / 顶栏几颗按钮共用这一颗。
 *
 * 材料和底栏（[GlassBar]）是**同一套参数**，不另配：同一个 `BLUR_DP`、同一组 `TINT`、
 * 同一道 0.6dp 发丝边，只是背后压的东西从"网格"换成"照片"或"这一条网格"。
 *
 * 形状只有一种算法：圆角 = 高度的一半 —— 48 高的胶囊是端头全圆的药丸，
 * 36×36 的按钮自动就是正圆，不需要第二个参数。
 */
open class GlassShell @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GlassBar(context, attrs) {

    /** 固定圆角（dp）；<0 时保持"圆角 = 高度一半"的胶囊/正圆规则 */
    var fixedCornerDp: Float = -1f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cornerRadius = if (fixedCornerDp >= 0f) fixedCornerDp * resources.displayMetrics.density else h / 2f
    }

    /**
     * 告诉这颗壳：你背后压的是谁，以及它的"变了没"怎么读。
     *
     * 网格有 `behindSignature()` 自己算；查看器压住的是一张照片，没有"滚动位置"这种东西，
     * 就由照片层注入一个绘制序号（[com.heifviewer.ui.viewer.PhotoDeck.drawStamp]）。
     */
    fun bindBackdrop(v: View, signature: (() -> Long)? = null) {
        attach(v)
        signatureProvider = signature
    }
}
