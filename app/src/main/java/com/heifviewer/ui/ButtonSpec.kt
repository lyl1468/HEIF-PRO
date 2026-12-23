package com.heifviewer.ui

import android.content.Context
import android.view.ViewGroup
import android.widget.LinearLayout
import kotlin.math.ceil

/**
 * 全站按钮的唯一尺寸 / 按压规格。
 *
 * 以前尺寸散落在 32～52dp、按压倍率散落在 0.92～1.2，改一次按钮要翻十几个文件。
 * 现在所有按钮只从下面几档里选：
 *
 * | 类型 | 高度 | 按压倍率 | 放大后高度上限 |
 * |---|---|---|---|
 * | 小按钮（顶栏 / 弹窗头部） | 36dp | 1.10 | 40dp |
 * | 大按钮（弹窗操作） | 50dp | 1.05 | 53dp |
 * | 整行列表按钮（菜单行） | 48dp | 1.02 | 49dp |
 * | 底栏控件（导航 / 查看器底部） | 48dp | 1.10 | 53dp |
 * | 设置分段胶囊 | 34dp | 1.04 | 36dp |
 * | 选择芯片（滤镜 / 比例） | 36dp | 1.06 | 39dp |
 *
 * 按压是围绕控件中心等比放大，所以高度每边涨 [edgeGrowthDp]；容器预留的内边距
 * 至少要不小于这个值，按钮放大才不会撞到父容器边界被裁切。
 */
enum class ButtonKind(
    /** 未按压时的标准高度（dp） */
    val heightDp: Float,
    /** 按下时的缩放倍率；回到 1.0 仍由 [Press.BOUNCE] 负责回弹 */
    val pressScale: Float,
    /** 默认圆角（dp） */
    val radiusDp: Float
) {
    /** 顶栏返回 / 设置 / 选择 / 关闭，弹窗头部返回 / 新建 */
    SMALL(36f, 1.10f, 18f),

    /** 弹窗底部与正文里的操作按钮：复制 / 导出 / 移动 / 取消 / 删除 / 确定等 */
    LARGE(50f, 1.05f, 25f),

    /** 贴着卡片左右边的整行菜单按钮（相册长按菜单等） */
    LIST_ROW(48f, 1.02f, 12f),

    /** 图库底栏胶囊、最近删除圆钮、查看器底部工具胶囊 / 圆钮 */
    BOTTOM_NAV(48f, 1.10f, 24f),

    /** 设置面板里的内嵌横排分段胶囊（轨道高度，选中块再内缩） */
    SEGMENTED(34f, 1.04f, 17f),

    /** 滤镜缩略图、比例选项等选择芯片 */
    CHIP(36f, 1.06f, 18f);

    /** 按下后的实际高度（dp） */
    val pressedHeightDp: Float get() = heightDp * pressScale

    /** 按下后高度上限（dp，进位取整，便于验收） */
    val maxPressedHeightDp: Int get() = ceil(pressedHeightDp).toInt()

    /** 放大时上下左右各向外扩的距离（按高度算，dp） */
    val edgeGrowthDp: Float get() = (pressedHeightDp - heightDp) / 2f
}

/** 标准高度像素值，写布局时不要再手填数字 */
fun Context.btnH(kind: ButtonKind): Int = dpi(kind.heightDp)

/** 给按钮创建一个只认类型、不手填高度的横向 LayoutParams（weight > 0 时均分宽度） */
fun Context.btnLp(
    kind: ButtonKind,
    width: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
    weight: Float = 0f
): LinearLayout.LayoutParams =
    if (weight > 0f) {
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
    } else {
        LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT)
    }