package com.heifviewer.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable

/**
 * 压在**已经磨砂过的卡片**上的按钮壳（删除确认层的取消/删除、详情卡那颗爱心）。
 *
 * 和 [GlassBar] 的真玻璃是同一套配方（同一组圆角算法、同一道发丝边、同一族染色），
 * 唯一区别是它不抓背板：卡片底下本来就是模糊过的照片，再在这里透一层，
 * 透出来的是卡片**外面**的东西 —— 那不是玻璃，是穿模。
 * 所以规则是：直接压在照片/网格上的控件用真玻璃，压在卡片上的用这块同配方的扁壳。
 *
 * 全应用只有这一种按钮壳：圆片 / 药丸。
 *
 * 底栏那颗「最近删除」圆钮定下来的配方，现在给所有按钮共用 —— 顶栏的设置 / 文件夹 / 选择 / 全选 / 叉、
 * 多选后的删除 / 收藏、查看器的爱心 / 删除 / HDR 药丸，都是这一套：
 *
 * ```
 * 一层半透明的面 + 一圈发丝边   ← 就是这层玻璃本身
 * ```
 *
 * 之前里面还压了一层向内收 5dp 的灰衬底，看上去像"玻璃上又贴了张小卡片"。
 * 按钮不该有两层：壳只有一层，读的是背后那块玻璃的厚度。
 *
 * 圆片和药丸只差半径：方按钮 36dp 给 18dp 就是正圆，宽一点的文字按钮给同样的 18dp 就是药丸。
 * 药丸和圆片因此是同一个材料的两副形状，不是两套设计。
 */
object Chip {

    /**
     * 玻璃壳。
     *
     * @param radiusDp 圆角。传高度的一半就是圆片/端头全圆的药丸
     * @param on 选中的那一档（设置面板打开时那颗按钮会亮一点）
     * @param accent 带上强调色时（收藏爱心、删除红钮）整颗壳染成这个色的淡档
     */
    fun glass(ctx: Context, radiusDp: Float, on: Boolean = false, accent: Int = 0): Drawable {
        val p = Theme.palette
        val d = ctx.resources.displayMetrics.density
        // 和真玻璃同一道 0.6dp 发丝边
        val rim = (0.6f * d).toInt().coerceAtLeast(1)

        val fill = when {
            accent != 0 -> (accent and 0x00FFFFFF) or (if (p.isDark) 0x33FFFFFF else 0x1FFFFFFF)
            on -> p.barButtonOn
            p.isDark -> 0x2EFFFFFF
            else -> 0xF2FFFFFF.toInt()
        }
        val rimColor = if (accent != 0) (accent and 0x00FFFFFF) or 0x4D000000 else p.hairline

        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * d
            setColor(fill)
            setStroke(rim, rimColor)
        }
    }
}
