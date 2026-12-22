package com.heifviewer.ui

/**
 * 网格 → 查看器的唯一通道：问"第 i 张照片现在在屏幕上的哪儿"。
 *
 * 退出动画必须落在这一张**当前**所在的位置：用户可能在查看器里翻到了很后面，
 * 打开时记下的矩形早就过期了，只能让网格自己滚过去、再交回新矩形。
 */
object GridAnchor {
    /**
     * @return [l, t, w, h, cx, cy]：屏幕矩形 + 这张在网格里可见区域占整图的比例。
     *   cx/cy = 1 表示整图都在（fit 模式）；正方形填充时是中间方形裁切，cx 或 cy < 1。
     *   拿不到给 null。
     */
    var provider: ((index: Int) -> FloatArray?)? = null
}