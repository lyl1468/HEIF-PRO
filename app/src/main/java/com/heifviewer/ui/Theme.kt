package com.heifviewer.ui

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration

/**
 * 外观三档：跟随系统 / 浅色 / 深色。
 *
 * 设置面板里那一行的分段控件直接对应这三个枚举值，持久化在同名 prefs 里。
 */
enum class Appearance { SYSTEM, LIGHT, DARK }

/**
 * 一套具体配色。
 *
 * - **深色**：沿用现有冷黑底 + 灰阶文字（1.4.x 一路调下来的那套，不改动色相与层级）；
 * - **浅色**：独立的浅灰白玻璃 + 深色字 + 浅底描边，是另一套配方，
 *   不是把深色反色、也不是简单提亮。层级对齐 iOS 原生相册：
 *   分组底 #F2F2F7、卡片白、主文近黑、次级灰、发丝线淡黑。
 *
 * 字段全部是绘制期读取的普通 `Int`，不是编译期常量；主题切换后下一帧自然生效。
 *
 * ⚠️ ARGB 高位陷阱（见 [Material] 类注释）：alpha ≥ 0x80 的色值必须显式 `.toInt()`，
 * 否则 Kotlin 推断成 Long，命中 ColorLong 重载会在首帧崩。
 */
data class ThemePalette(
    val isDark: Boolean,
    /** 页面底色（网格缝隙、空态背后） */
    val bg: Int,
    /** 照片未解码时格子里的占位色 */
    val cell: Int,
    /** 详情卡 / 弹窗卡片底色 */
    val card: Int,
    /** 主文字：正文、取值、副标题同级 */
    val text: Int,
    /** 亮一档主文字：卡片大标题、弹窗标题/主按钮、选中段 */
    val textBright: Int,
    /** 次级文字：面板左标签、弹窗路径 */
    val textSecondary: Int,
    /** 次级偏暗：详情卡副标题、信息行左标签 */
    val textDim: Int,
    /** 辅助文字：分组小标题等弱信息 */
    val textFaint: Int,
    /** 更弱一档：计数等 */
    val textAux: Int,
    /** 弹窗次要按钮文字 */
    val secButton: Int,
    /** 信息卡内分组行的半透明底 */
    val rowFill: Int,
    /** 行分隔发丝线 */
    val hairline: Int,
    /** 药丸填充（HDR 开关等） */
    val pillFill: Int,
    /** 玻璃卡面染色渐变（上 → 下） */
    val tintTop: Int,
    val tintBottom: Int,
    /** 背板抓不到时的兜底渐变 */
    val fallbackTop: Int,
    val fallbackBottom: Int,
    /** 发丝描边 RGB（深色白、浅色黑） */
    val rimRgb: Int,
    val rimTop: Int,
    val rimBottom: Int,
    /** 分段控件轨道填充 / 描边 */
    val trackFill: Int,
    val trackRim: Int,
    /** 分段控件选中块 */
    val knobFill: Int,
    val segSelected: Int,
    val segMuted: Int,
    /** 面板行分隔线 */
    val divider: Int,
    /** 面板左标签 */
    val label: Int,
    /** 按压反馈层 */
    val pressFill: Int,
    /** 网格缩略图按压反馈：只贴在照片上的一层柔和加灰（不铺格子留白） */
    val pressCell: Int,
    /** 弹窗整屏遮罩（0..255 黑） */
    val scrim: Int,
    /** 线性图标颜色 */
    val icon: Int,
    /** 偏亮一档的图标（弹窗线性符号） */
    val iconBright: Int,
    /** 顶栏背后无内容时的兜底色 */
    val barFallback: Int,
    /** 抽屉把手条 */
    val grabber: Int,
    /** 顶栏按钮"面板开着"的选中填充 */
    val barButtonOn: Int,
    /** 强调色：选中圈、底栏选中态、链接主操作 */
    val accent: Int,
)

/** 深色：现有冷黑 + 灰阶，数值与 1.4.34 保持一致。 */
private val DarkPalette = ThemePalette(
    isDark = true,
    bg = 0xFF000000.toInt(),
    cell = 0xFF141416.toInt(),
    card = 0xFF1C1C1E.toInt(),
    text = 0xFFEDEDF2.toInt(),
    textBright = 0xFFF2F2F6.toInt(),
    textSecondary = 0xFFB9B9C2.toInt(),
    textDim = 0xFF94949E.toInt(),
    textFaint = 0xFF8C8C96.toInt(),
    textAux = 0xFF8A8A94.toInt(),
    secButton = 0xFFC2C2CC.toInt(),
    rowFill = 0x0FFFFFFF,
    hairline = 0x12FFFFFF,
    pillFill = 0x2EFFFFFF,
    tintTop = 0xA60E0E12.toInt(),
    tintBottom = 0xBC0E0E12.toInt(),
    fallbackTop = 0xFF1E1E24.toInt(),
    fallbackBottom = 0xFF121215.toInt(),
    rimRgb = 0xFFFFFF,
    rimTop = 30,
    rimBottom = 12,
    trackFill = 0x18FFFFFF,
    trackRim = 0x24FFFFFF,
    knobFill = 0x29FFFFFF,
    segSelected = 0xFFF2F2F6.toInt(),
    segMuted = 0xFF9A9AA4.toInt(),
    divider = 0x0EFFFFFF,
    label = 0xFFB9B9C2.toInt(),
    pressFill = 0x12FFFFFF,
    pressCell = 0x0FFFFFFF,
    scrim = 0x66,
    icon = 0xFFD8D8E0.toInt(),
    iconBright = 0xFFE4E4EC.toInt(),
    barFallback = 0xFF101014.toInt(),
    grabber = 0x40FFFFFF,
    barButtonOn = 0x2CFFFFFF,
    accent = 0xFF0A84FF.toInt(),
)

/** 浅色：iOS 相册风格的浅灰白玻璃，独立配方。 */
private val LightPalette = ThemePalette(
    isDark = false,
    // 照片的"画布"用纯白：和深色下的纯黑对称，照片才是画面上唯一有颜色的东西
    bg = 0xFFFFFFFF.toInt(),
    cell = 0xFFE9E9EE.toInt(),
    card = 0xFFFFFFFF.toInt(),
    text = 0xFF1C1C1E.toInt(),
    textBright = 0xFF1C1C1E.toInt(),
    textSecondary = 0xFF8E8E93.toInt(),
    textDim = 0xFF8E8E93.toInt(),
    textFaint = 0xFF98989F.toInt(),
    textAux = 0xFF98989F.toInt(),
    secButton = 0xFF8E8E93.toInt(),
    rowFill = 0x14000000,
    hairline = 0x1F000000,
    pillFill = 0x1A000000,
    tintTop = 0xB6F7F7F9.toInt(),
    tintBottom = 0xC8EDEDF1.toInt(),
    fallbackTop = 0xFFF2F2F5.toInt(),
    fallbackBottom = 0xFFE7E7EC.toInt(),
    rimRgb = 0x000000,
    rimTop = 26,
    rimBottom = 12,
    trackFill = 0x12000000,
    trackRim = 0x1F000000,
    knobFill = 0xFFFFFFFF.toInt(),
    segSelected = 0xFF1C1C1E.toInt(),
    segMuted = 0xFF8E8E93.toInt(),
    divider = 0x1A000000,
    label = 0xFF8E8E93.toInt(),
    pressFill = 0x0F000000,
    pressCell = 0x0D000000,
    scrim = 0x33,
    icon = 0xFF3C3C43.toInt(),
    iconBright = 0xFF3C3C43.toInt(),
    barFallback = 0xFFFDFDFE.toInt(),
    grabber = 0x33000000,
    barButtonOn = 0x1F000000,
    accent = 0xFF007AFF.toInt(),
)

/**
 * 进程内当前外观的真源。
 *
 * Activity 在 `onCreate` 里 [attach] 读 prefs 解析；改档走 [apply]，
 * 调用方就地换肤（整屏快照交叉淡化，不重建 Activity，保留滚动位置与手势状态）。
 * 跟随系统时，`onResume` 重新解析一次，系统深浅色切换后回来能跟上。
 */
object Theme {
    private const val PREF = "appearance"

    var appearance: Appearance = Appearance.SYSTEM
        private set
    var isDark: Boolean = true
        private set

    val palette: ThemePalette get() = if (isDark) DarkPalette else LightPalette

    /** 启动时调用：读偏好并解析出实际明暗。 */
    fun attach(context: Context, prefs: SharedPreferences) {
        appearance = runCatching {
            Appearance.valueOf(prefs.getString(PREF, Appearance.SYSTEM.name)!!)
        }.getOrDefault(Appearance.SYSTEM)
        isDark = resolve(context, appearance)
    }

    /** 把三档设置解析成实际明暗；跟随系统读当前夜模式。 */
    fun resolve(context: Context, a: Appearance): Boolean = when (a) {
        Appearance.LIGHT -> false
        Appearance.DARK -> true
        Appearance.SYSTEM -> (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    /** 改档：更新内存态并落盘，不主动重建界面。 */
    fun apply(context: Context, prefs: SharedPreferences, a: Appearance) {
        appearance = a
        isDark = resolve(context, a)
        prefs.edit().putString(PREF, a.name).apply()
    }

    /**
     * 跟随系统时重新解析一次系统明暗；变了就更新内存态并返回 true。
     * 不落盘（档位仍是"系统"），由调用方做就地换肤。
     */
    fun refreshSystem(context: Context): Boolean {
        if (appearance != Appearance.SYSTEM) return false
        val dark = resolve(context, Appearance.SYSTEM)
        if (dark == isDark) return false
        isDark = dark
        return true
    }
}
