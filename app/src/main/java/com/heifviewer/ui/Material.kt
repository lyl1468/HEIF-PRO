package com.heifviewer.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View

/**
 * iOS 深色模式毛玻璃卡片的共享材质。
 *
 * 两套浮层（设置菜单、文件夹弹窗）共用同一份配方，避免各自画一套阴影/描边/配色
 * 导致的"粗糙感"。一层浮层从上到下叠五层：
 *
 * 0. **整屏背板**：不是"压黑"，而是把背后的相册画面抓一张快照、模糊之后贴回去
 *    （`Frost`），只再压一层 20% 近黑。深色相册里纯黑遮罩会把玻璃衬成一坨灰，
 *    模糊背板才能把"玻璃是透明的"这件事说出来 —— iOS 的 alert / menu 都是这么做的；
 * 1. 卡面背板模糊（同一张快照，按卡片所在位置取源矩形，玻璃里透出的内容和背景严格对得上）；
 * 2. 轻染色：上 42%、下 52% 的近黑，把照片细节压下去，只留色场；
 * 3. 顶部薄亮：白 3% 在卡片上沿往下淡出，像玻璃上沿的反光；
 * 4. 底部内阴影：最后 18% 高度压一层 11% 黑，给玻璃一点厚度；
 * 5. 发丝边：0.6dp，上亮下暗。
 *
 * 阴影走"环境影 + 关键影"两层：远而淡的一层托住悬浮感，近而稍深的一层压轮廓。
 *
 * ⚠️ 颜色字面量规则（1.4.21 的闪退就是踩在这里）：
 * alpha ≥ 0x80 的 ARGB 常量（如 0x860E0E12）**超出 Int 范围，Kotlin 会推断成 Long**，
 * 于是 `LinearGradient` 会去匹配 Android 10+ 的 ColorLong 重载 `(…, long, long, …)`，
 * 而这些值不是合法 ColorLong，渲染时抛
 * `IllegalArgumentException: colorSpace must be an RGB color space`。
 * 所有高位色值必须显式 `.toInt()`，别指望编译期能拦住 —— 它编译得过。
 */
object Material {

    /**
     * 浮层圆角统一按这套同心半径走：
     *
     * 卡片 18dp → 卡内元素一律"外圆角 − 内缩"（[concentric]），这样边角的
     * 曲率是同心的，不会出现"卡片圆一点、里面那块方一点"的错位感。
     */
    const val RADIUS_CARD = 18f
    const val RADIUS_MENU = RADIUS_CARD
    const val RADIUS_DIALOG = RADIUS_CARD

    /** 底部抽屉（详情卡）圆角：比居中弹窗大一档，贴合 iOS 底部 sheet 常规 */
    const val RADIUS_SHEET = 24f

    /** 卡内分组块圆角：与外卡同心（外卡 − 内缩 6dp） */
    const val RADIUS_GROUP = 12f

    /** 同心圆角：内层元素 = 外层圆角 − 内缩距离 */
    fun concentric(outerDp: Float, insetDp: Float): Float =
        (outerDp - insetDp).coerceAtLeast(0f)

    /** 遮罩强度（0..255 黑），深浅主题各取一档，见 [ThemePalette.scrim]。 */
    val SCRIM: Int get() = Theme.palette.scrim

    // ---------------------------------------------------------------- 毛玻璃（唯一一套参数）

    /**
     * 顶栏、设置菜单、文件夹弹窗共用这一套 —— 三处的玻璃必须是同一种材质，
     * 否则一眼就能看出来"这块糊得粗、那块糊得细"。
     *
     * 抓背板缩到屏幕的 [FROST_SCALE]：0.30 是"接近三分之一分辨率"，
     * 58dp 高的顶栏带子还有 432×75，放大回屏幕不出方格；
     * 再小的比例（0.12 那档）每条像素会被拉成七八个像素的方块，就是之前的"颗粒粗"。
     */
    const val FROST_SCALE = 0.30f

    /** 盒式模糊半径（按缩小后的像素算）。除以 [FROST_SCALE] ≈ 屏幕上 20px 的扩散 */
    const val FROST_RADIUS = 6

    /** 背板饱和度：1 = 不提色。提过头玻璃会发灰发脏，1.0 让颜色保持原样 */
    const val FROST_SAT = 1.0f

    /**
     * 绘入时的一次去饱和：顶栏带子与卡片卡面共用。
     * 1.0 是原色（玻璃会像塑料），0.45 又太灰 —— 0.60 是"颜色还在、但明显被玻璃压过一层"。
     */
    const val FROST_DESAT = 0.60f

    /**
     * 卡面染色：上浅下深。深色是近黑偏冷的深灰玻璃；浅色是半透明白灰玻璃。
     * 具体色值按当前主题取（[ThemePalette.tintTop] / [ThemePalette.tintBottom]）。
     *
     * ⚠️ 高位色值都已在 [ThemePalette] 里 `.toInt()`，别在这里直接写 0xAARRGGBB 字面量。
     */
    fun tintShader(top: Float, bottom: Float): LinearGradient = LinearGradient(
        0f, top, 0f, bottom,
        Theme.palette.tintTop, Theme.palette.tintBottom, Shader.TileMode.CLAMP
    )

    /** 背板抓不到时的兜底渐变，色温与当前主题的毛玻璃一致 */
    fun fallbackShader(top: Float, bottom: Float): LinearGradient = LinearGradient(
        0f, top, 0f, bottom,
        Theme.palette.fallbackTop, Theme.palette.fallbackBottom, Shader.TileMode.CLAMP
    )

    /** 顶部薄亮：上沿一点白，在卡片上 22% 高度内淡出 */
    fun sheenShader(top: Float, bottom: Float): LinearGradient = LinearGradient(
        0f, top, 0f, top + (bottom - top) * 0.22f,
        0x08FFFFFF.toInt(), 0x00FFFFFF.toInt(), Shader.TileMode.CLAMP
    )

    /** 底部内阴影：最后 18% 高度压一层黑，让卡片下沿往里"收"一点 */
    fun bottomInnerShader(top: Float, bottom: Float): LinearGradient = LinearGradient(
        0f, bottom - (bottom - top) * 0.18f, 0f, bottom,
        0x00000000.toInt(), 0x1C000000.toInt(), Shader.TileMode.CLAMP
    )

    /**
     * 双层柔影：远层宽而淡（环境光），近层窄而稍深（关键影）。
     *
     * @param alphaScale 当前卡片整体不透明度 0..255，两层阴影按它一起收
     */
    fun shadowPair(
        paint: Paint, view: View, path: Path, c: Canvas, alphaScale: Int
    ) {
        val d = view.resources.displayMetrics.density
        val s = alphaScale.coerceIn(0, 255) / 255f
        // 环境影：宽、下移多、很淡
        paint.setShadowLayer(
            30f * d, 0f, 16f * d,
            Color.argb((16 * s).toInt(), 0, 0, 0)
        )
        c.drawPath(path, paint)
        // 关键影：窄、下移少、压轮廓
        paint.setShadowLayer(
            14f * d, 0f, 6f * d,
            Color.argb((18 * s).toInt(), 0, 0, 0)
        )
        c.drawPath(path, paint)
        paint.setShadowLayer(0f, 0f, 0f, 0)
    }

    /** 描边用完即应清掉 shadowLayer，否则会污染后面的普通图形 */
    fun clearShadow(paint: Paint) = paint.setShadowLayer(0f, 0f, 0f, 0)

    /** 上亮下暗的发丝描边画笔（iOS 玻璃卡的那道边）；描边颜色随主题取白 / 黑 */
    fun rimPaint(view: View, rect: RectF, alphaTop: Int = -1, alphaBottom: Int = -1): Paint {
        val d = view.resources.displayMetrics.density
        val p = Theme.palette
        val at = if (alphaTop >= 0) alphaTop else p.rimTop
        val ab = if (alphaBottom >= 0) alphaBottom else p.rimBottom
        val rgb = p.rimRgb
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        return Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.6f * d
            shader = LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                Color.argb(at.coerceIn(0, 255), r, g, b),
                Color.argb(ab.coerceIn(0, 255), r, g, b),
                Shader.TileMode.CLAMP
            )
        }
    }
}