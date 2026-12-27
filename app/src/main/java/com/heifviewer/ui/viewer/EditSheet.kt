package com.heifviewer.ui.viewer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import android.widget.Toast
import com.heifviewer.R
import com.heifviewer.ui.ButtonKind
import com.heifviewer.ui.Curves
import com.heifviewer.ui.Frost
import com.heifviewer.ui.GlassButton
import com.heifviewer.ui.GlassShell
import com.heifviewer.ui.Material
import com.heifviewer.ui.Press
import com.heifviewer.ui.Theme
import com.heifviewer.ui.btnH
import com.heifviewer.ui.dp
import com.heifviewer.ui.dpi
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt


enum class EditTab {
    FILTER, CROP, TONE;

    /** 影调页（阴影 / 中间调 / 高光三分区合并在同一页） */
    val isTone: Boolean get() = this == TONE
    /** 影调页（三分区） */
    val isToneAdjust: Boolean get() = isTone
}

private enum class AdjustKind { NONE, ANGLE }

/** 裁剪底部的三个可调参数：拉直 / 垂直透视 / 水平透视 */
private enum class CropTool(val iconRes: Int, val desc: String) {
    STRAIGHTEN(R.drawable.ic_crop_straighten, "拉直"),
    VERTICAL(R.drawable.ic_perspective_vertical, "垂直透视"),
    HORIZONTAL(R.drawable.ic_perspective_horizontal, "水平透视");

    val maxAbs: Float get() = if (this == STRAIGHTEN) 45f else 100f
    val step: Float get() = if (this == STRAIGHTEN) 0.1f else 1f
}

/** 裁剪参数回显：负值红、正值蓝（与主题强调蓝一致） */
private fun cropEchoColor(v: Float): Int =
    if (v < 0f) 0xFFFF453A.toInt() else Theme.palette.accent

/** 已到最小缩放后继续缩小的阻尼曲线：越缩越沉，最大额外缩 24%，滤镜/裁剪共用同一手感 */
private fun dampedUnderShrink(t: Float): Float =
    (1f - exp(-t.coerceAtLeast(0f) * 0.55f)).coerceIn(0f, 0.24f)

/**
 * 统一图片编辑层（裁切 + 滤镜强度）。
 * 覆盖查看器全屏：照片预览自己绘制（带裁切几何/长按原图对比），底部为「滤镜 | 裁剪」双 tab。
 */
private data class DetailShot(val src: Rect, val dw: Int, val dh: Int)

class EditSheet @JvmOverloads constructor(
    context: Context,
    attrs: android.util.AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        /**
         * 编辑页按钮统一玻璃配方：背板压掉饱和度 + 中性灰染色，不做高光/折射。
         * 深色用 72% 冷灰（压在黑底上仍约 #2A2C30，压在亮照片上也不会被染成彩色），
         * 浅色与相册顶栏同一档半透明白灰玻璃。
         */
        private const val EDIT_GLASS_TINT = 0xB83A3C40.toInt()
        private const val EDIT_GLASS_TINT_LIGHT = 0x9CFBFBFC.toInt()
        /** 编辑页浮在照片上的按钮不跟随照片提饱和，只保留中性灰阶磨砂 */
        private const val EDIT_GLASS_SAT = 0.22f
        /** 主操作（导出）用同一块毛玻璃，染色换成 75% 强调色 */
        private fun editPrimaryTint(accent: Int): Int = (accent and 0x00FFFFFF) or 0xC0000000.toInt()
    }

    private fun editGlassTint(): Int = if (Theme.isDark) EDIT_GLASS_TINT else EDIT_GLASS_TINT_LIGHT

    var onCancel: (() -> Unit)? = null
    /** 导出浮层里选「保存成片」 */
    var onDone: (() -> Unit)? = null
    /** 导出浮层里选「接力编辑」：保存成片后交给系统相册继续编辑 */
    var onRelayEdit: (() -> Unit)? = null
    /** 滤镜有变化：preset 0=原图，intensity 固定 100，final=true 表示点选，要出高清 */
    var onFilterChanged: ((preset: Int, intensity: Int, final: Boolean) -> Unit)? = null
    /** 影调参数有变化：final=false 跟手 480，final=true 松手补 1600 并更新完整底图 */
    var onToneChanged: ((ToneSettings, Boolean) -> Unit)? = null
    /** 进入滤镜 / 影调页：裁剪后提前解一份高分辨率裁切底图，拖动时不再靠低清底图放大 */
    var onDetailTabShown: (() -> Unit)? = null
    /** 请求生成当前页「参数归零」对比基准：sel/inten/tone 为归零后的状态，key 用于防止过期结果覆盖 */
    var onCompareBaselineRequest: ((sel: Int, inten: Int, tone: ToneSettings, key: String) -> Unit)? = null
    /** 切换页面 / 关闭时取消尚未完成的对比基准渲染 */
    var onCompareBaselineCancel: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val thumbWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "edit-thumb") }
    private val tfMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val tfRegular = Typeface.create("sans-serif", Typeface.NORMAL)

    private val topScrim = View(context)
    private val bottomScrim = View(context)
    private val topBar = FrameLayout(context)
    private val closeBtn = GlassButton(context)
    private val title = TextView(context)
    private val topActions = FrameLayout(context)
    private val cropResetBtn = GlassButton(context)
    private val cropAspectBtn = GlassButton(context)
    private val doneBtn = GlassButton(context)
    private var topInsetPx = 0
    private var bottomInsetPx = 0

    private val aspectScrim = View(context)
    private val cropToolsRow = FrameLayout(context)
    private val aspectPanel = AspectPanel(context)
    private var aspectOptions = ArrayList<Pair<AspectMode, TextView>>()
    private val aspectOrientButtons = ArrayList<ImageView>() // 0 横向 / 1 纵向
    private val aspectOrientTiles = ArrayList<FrameLayout>()
    private val toolLeafIcons = ArrayList<ImageView>()
    private var aspectLandscapeRow: HorizontalScrollView? = null
    private var aspectPortraitRow: HorizontalScrollView? = null
    private var aspectOrientation = 0 // 0 横向比例 / 1 纵向比例

    private val previewView = EditPreviewView(context)
    private val bottomPanel = LinearLayout(context)
    private val filterPane = LinearLayout(context)
    private val cropPane = LinearLayout(context)
    private val tonePane = LinearLayout(context)
    private val hScroll = FilterStrip(context)
    private val chips = LinearLayout(context)
    private val angleRuler = AngleRuler(context)
    private val cropSubRow = CropToolStrip(context)
    private val toolButtons = ArrayList<CropToolButton>()
    private var cropTool = CropTool.STRAIGHTEN
    private val toneReadout = TextView(context)
    private val cropSizeReadout = TextView(context)
    private val cropSizeReadoutHide = Runnable { fadeCropSizeReadout() }
    private var lastCropOutW = -1
    private var lastCropOutH = -1
    private var fullSrcW = 0
    private var fullSrcH = 0
    private val toneWheel = ToneWheelView(context)
    private val toneWheelWrap = FrameLayout(context)
    private val toneResetBtn = GlassButton(context)
    private val toneHistoryPill = GlassShell(context)
    private val toneZonePill = GlassShell(context)
    private val toneZoneSegs = ArrayList<TextView>()
    private var toneUndoBtn: ImageView? = null
    private var toneRedoBtn: ImageView? = null
    /** 仅记录影调参数变化：拖动松手 / 重置入栈，切换分区不入栈 */
    private val toneHistory = ArrayList<ToneSettings>()
    private var toneHistoryIndex = -1
    /** 当前正在调整的影调分区：0 阴影 / 1 中间调 / 2 高光 */
    private var toneZone = 0
    private var toneWheelSize = 0
    /** 当前正在拖的控件：圆环 / 饱和度弧条 / 亮度弧条，决定顶部只显示对应参数 */
    private var toneAdjustMode = ToneWheelView.MODE_WHEEL
    private val toneReadoutHide = Runnable { fadeToneReadout() }
    private val ringPx = context.dpi(44f)
    private val ringView = ParamRingView(context)
    private var adjustKind = AdjustKind.NONE
    private val hiddenByAdjust = ArrayList<View>()
    private var zoomUiFadeActive = false
    private var zoomUiHidden = false
    private var zoomUiFadeBase = 1f
    private var zoomUiFadeAlpha = 1f
    private val modeBar = GlassShell(context)
    private val tabFilter = LinearLayout(context)
    private val tabCrop = LinearLayout(context)
    private val tabTone = LinearLayout(context)

    private var tab: EditTab = EditTab.FILTER
    private var selection = 0
    private var preSelection = 0
    private var intensity = 100
    private var crop = CropState()
    private var preCrop = CropState()
    private var tone = ToneSettings()
    private var preTone = ToneSettings()
    private var toneAvailable = true

    private var baseBmp: Bitmap? = null
    private var filteredBmp: Bitmap? = null
    private var filterPreviewBmp: Bitmap? = null
    private var filteredOwned = false
    private var filterPreviewOwned = false
    /**
     * 当前编辑页「原图」的对比基准：只把当前页参数归零后的效果
     * （滤镜页＝无滤镜；阴影/中间调/高光页＝只归零当前这一路，其余参数、滤镜、裁剪保持）。
     * 非空时按已渲染好的输出图显示；为空且 ready 时回落到 baseBmp + compareBaseCrop。
     */
    private var compareBaseBmp: Bitmap? = null
    private var compareBaseCrop = CropState()
    private var compareBaseKey: String? = null
    private var compareBaseLoadingKey: String? = null
    private var compareBaseReady = false

    private var comparing = false
    /** 真正可以显示对比基线（按下原图且基准已就绪） */
    private val compareShowing: Boolean get() = comparing && compareBaseReady
    private var baseThumb: Bitmap? = null
    private var sdrThumb: Bitmap? = null
    /** 当前照片是 HDR 时才提供 SDR 滤镜芯片 */
    private var sdrAvailable = false
    private var stripThumb: Bitmap? = null
    private val retiredThumbs = ArrayList<Bitmap>()
    private var cropStripDirty = false
    private var chipsCropDirty = false
    private var sdrSource: Bitmap? = null
    private var linearSource: FujiLuts.LinearImage? = null
    private var openGen = 0

    /** 高清细节补丁回调：把当前放大视口对应的原图区域解码并套当前滤镜 */
    var onDetailRequest: ((android.graphics.Rect, Int, Int, Int, Boolean) -> Unit)? = null
    var onDetailCancel: (() -> Unit)? = null

    private class Chip(val wrap: View, val box: FrameLayout, val image: ImageView, val ring: View, val label: TextView, val sel: Int)
    private val chipViews = ArrayList<Chip>()

    /**
     * 编辑页的玻璃按钮共用同一套查询：只抓「预览 + 顶栏遮罩 + 底部面板」这一层，
     * 不抓按钮自己（否则会镜中镜）；面板/遮罩变化时推进 stamp 让玻璃重新抓背板。
     */
    private val editGlasses = ArrayList<GlassShell>()
    private var editGlassStamp = 0L
    private var glassBound = false
    private val backdropSource = object : View(context) {
        override fun onDraw(c: Canvas) {
            c.drawColor(Theme.palette.bg)
            previewView.draw(c)
            drawBg(c, bottomScrim)
            drawBg(c, topScrim)
            drawBg(c, bottomPanel)
        }
    }
    private fun drawBg(c: Canvas, v: View) {
        val bg = v.background ?: return
        if (v.width <= 0 || v.height <= 0) return
        c.save()
        c.translate(v.left.toFloat(), v.top.toFloat())
        bg.setBounds(0, 0, v.width, v.height)
        bg.draw(c)
        c.restore()
    }
    /** 编辑页统一毛玻璃：随深浅主题取中性染色/发丝边；主按钮另染强调色 */
    private fun prepareGlass(g: GlassShell, primary: Boolean = false) {
        g.forceDarkMaterial = false
        g.saturationOverride = EDIT_GLASS_SAT
        g.tintOverride = if (primary) editPrimaryTint(Theme.palette.accent) else editGlassTint()
        g.clipChildren = false
        g.clipToPadding = false
        if (!editGlasses.contains(g)) editGlasses.add(g)
        if (glassBound) g.bindBackdrop(backdropSource) { editGlassStamp }
    }

    /** 底部悬浮控件下的柔和渐变：不再使用实心底板，图片可以铺满整屏从控件下方透出 */
    private fun bottomScrimBg(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        if (Theme.isDark) intArrayOf(0x00000000, 0x99000000.toInt(), 0xCC000000.toInt())
        else intArrayOf(0x00FFFFFF, 0xB3FFFFFF.toInt(), 0xE0FFFFFF.toInt())
    )

    private fun updateBottomScrimHeight() {
        val lp = bottomScrim.layoutParams as? LayoutParams ?: return
        val h = if (bottomPanel.height > 0) bottomPanel.height + context.dpi(72f) else context.dpi(260f)
        if (lp.height != h) {
            lp.height = h
            bottomScrim.layoutParams = lp
        }
    }

    private fun topScrimBg(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        if (Theme.isDark) intArrayOf(0xB3000000.toInt(), 0x00000000)
        else intArrayOf(0xD9FFFFFF.toInt(), 0x00FFFFFF)
    )
    private fun bumpGlass() {
        editGlassStamp++
    }

    // 放弃确认层（复用 DeleteSheet）
    private var confirmSheet: DeleteSheet? = null
    private var exportSheet: ExportSheet? = null

    init {
        visibility = GONE
        isClickable = true
        clipChildren = false
        setBackgroundColor(Theme.palette.bg)

        // 只作为玻璃背板来源，不参与显示/触摸；alpha=0 时框架跳过绘制，手动 draw 仍可取到内容
        backdropSource.alpha = 0f
        backdropSource.isClickable = false
        backdropSource.isFocusable = false
        backdropSource.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(backdropSource, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        previewView.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        previewView.onBackdropDirty = { bumpGlass() }
        addView(previewView)

        // 底部渐变遮罩：滤镜缩略图与底栏直接悬浮在图片上方，仅用渐变保证可读性
        bottomScrim.background = bottomScrimBg()
        addView(bottomScrim, LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(260f), Gravity.BOTTOM))

        // 顶部渐变遮罩，保证亮照片上白字可读
        topScrim.background = topScrimBg()
        addView(topScrim, LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(120f), Gravity.TOP))

        // ---- 顶栏
        topBar.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(36f), Gravity.TOP).apply {
            topMargin = context.dpi(12f)
        }
        closeBtn.iconRes = R.drawable.ic_close_x
        closeBtn.iconTint(Color.WHITE)
        closeBtn.setPadding(context.dpi(8f), context.dpi(8f), context.dpi(8f), context.dpi(8f))
        closeBtn.contentDescription = "关闭"
        closeBtn.setOnClickListener { if (visibility == VISIBLE && confirmSheet == null && exportSheet == null) onCancel?.invoke() }
        prepareGlass(closeBtn)
        Press.attach(closeBtn, ButtonKind.SMALL)
        topBar.addView(closeBtn, LayoutParams(context.dpi(36f), context.dpi(36f), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = context.dpi(16f)
        })

        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        title.typeface = tfMedium
        title.setTextColor(Color.WHITE)
        title.text = "滤镜"
        topBar.addView(title, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        doneBtn.text = "导出"
        doneBtn.labelColor = Color.WHITE
        doneBtn.minimumWidth = context.dpi(64f)
        doneBtn.setPadding(context.dpi(14f), 0, context.dpi(14f), 0)
        prepareGlass(doneBtn, primary = true)
        doneBtn.setOnClickListener {
            if (visibility == VISIBLE && confirmSheet == null && exportSheet == null && canExport()) showExportOptions()
        }
        Press.attach(doneBtn, ButtonKind.SMALL)

        val rightActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rightActions.addView(doneBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.dpi(36f)))
        topBar.addView(rightActions, LayoutParams(LayoutParams.WRAP_CONTENT, context.dpi(36f), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = context.dpi(16f)
        })
        addView(topBar)

        buildCropToolsRow()
        // 比例面板遮罩：点外部收起；不拦截面板自身触摸
        aspectScrim.setBackgroundColor(Color.BLACK)
        aspectScrim.alpha = 0f
        aspectScrim.visibility = GONE
        aspectScrim.isClickable = true
        aspectScrim.setOnClickListener { closeAspectPanel(animated = true) }
        addView(aspectScrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        buildAspectPanel()
        buildBottomPanel()
        buildTopActions()
        // 参数胶囊：平时隐藏，只在调节导致数值变化时浮在控件上方、照片下方之间
        prepareReadoutPill(toneReadout)
        addView(toneReadout, LayoutParams(LayoutParams.WRAP_CONTENT, context.dpi(30f), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = 0
        })
        prepareReadoutPill(cropSizeReadout)
        addView(cropSizeReadout, LayoutParams(LayoutParams.WRAP_CONTENT, context.dpi(30f), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = 0
        })
        ringView.visibility = INVISIBLE
        ringView.alpha = 0f
        ringView.isClickable = false
        addView(ringView, LayoutParams(ringPx, ringPx, Gravity.TOP or Gravity.START))
        configureRulerForTool()
        updateToolButtons(false)
        toneWheelWrap.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionToneReadout() }
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            previewView.invalidate()
            updateStripInsets(width)
            updateBottomScrimHeight()
            positionAspectPanel()
            positionToneReadout()
            positionCropSizeReadout()
        }
    }

    /**
     * 顶栏下方统一动作区：
     * 裁剪＝左重置 / 中镜像旋转 / 右比例；
     * 影调＝左撤销+重做胶囊 / 中阴影·中间调·高光胶囊 / 右重置。
     * 全部复用玻璃胶囊与统一按钮规格；滤镜页不放按钮。
     */
    private fun buildTopActions() {
        val size = context.dpi(36f)
        val edge = context.dpi(16f)
        topActions.removeAllViews()
        topActions.addView(cropToolsRow, LayoutParams(LayoutParams.MATCH_PARENT, size))

        // 左：撤销 + 重做，共用一整颗玻璃胶囊（与裁剪中段胶囊同一套组件）
        toneHistoryPill.orientation = LinearLayout.HORIZONTAL
        toneHistoryPill.gravity = Gravity.CENTER_VERTICAL
        toneHistoryPill.setPadding(context.dpi(1f), 0, context.dpi(1f), 0)
        prepareGlass(toneHistoryPill)
        val undo = toolLeaf(R.drawable.ic_restore_sf, "撤销") {
            stepToneHistory(-1)
            haptic()
        }
        val redo = toolLeaf(R.drawable.ic_redo_sf, "重做") {
            stepToneHistory(1)
            haptic()
        }
        toneUndoBtn = undo
        toneRedoBtn = redo
        toneHistoryPill.addView(undo, LinearLayout.LayoutParams(context.dpi(34f), context.dpi(34f)))
        toneHistoryPill.addView(redo, LinearLayout.LayoutParams(context.dpi(34f), context.dpi(34f)))
        Press.attach(undo, toneHistoryPill, ButtonKind.SMALL)
        Press.attach(redo, toneHistoryPill, ButtonKind.SMALL)
        topActions.addView(toneHistoryPill, LayoutParams(LayoutParams.WRAP_CONTENT, size, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = edge
        })

        // 中：阴影 / 中间调 / 高光分段胶囊；按下立即切区并持续显示对应分区反色，松手淡出
        toneZonePill.orientation = LinearLayout.HORIZONTAL
        toneZonePill.gravity = Gravity.CENTER_VERTICAL
        toneZonePill.setPadding(context.dpi(2f), context.dpi(2f), context.dpi(2f), context.dpi(2f))
        prepareGlass(toneZonePill)
        toneZoneSegs.clear()
        val labels = arrayOf("阴影", "中间调", "高光")
        for (i in labels.indices) {
            val tv = TextView(context).apply {
                text = labels[i]
                textSize = 12.5f
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                typeface = tfMedium
                isClickable = true
                isFocusable = true
                contentDescription = labels[i]
                setOnTouchListener { _, ev ->
                    Press.feed(toneZonePill, ev, ButtonKind.SEGMENTED.pressScale)
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            if (tab.isTone) {
                                // 按下立即切到该分区并保持反色区域，直到松手才淡出
                                selectToneZone(i, showHint = false)
                                previewView.holdToneZoneHint(i)
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (tab.isTone) previewView.releaseToneZoneHint()
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            if (tab.isTone) previewView.releaseToneZoneHint()
                            true
                        }
                        else -> true
                    }
                }
                setOnClickListener {
                    if (tab.isTone) {
                        selectToneZone(i)
                    }
                }
            }
            toneZoneSegs.add(tv)
            toneZonePill.addView(tv, LinearLayout.LayoutParams(0, context.dpi(32f), 1f))
        }
        topActions.addView(toneZonePill, LayoutParams(context.dpi(178f), size, Gravity.CENTER))

        // 右：重置当前影调
        topActions.addView(toneResetBtn, LayoutParams(size, size, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = edge
        })
        cropToolsRow.visibility = GONE
        toneHistoryPill.visibility = GONE
        toneZonePill.visibility = GONE
        toneResetBtn.visibility = GONE
        addView(topActions, LayoutParams(LayoutParams.MATCH_PARENT, size, Gravity.TOP).apply {
            topMargin = topInsetPx + context.dpi(56f)
        })
    }

    // ------------------------------------------------------------------ UI 构建

    private fun pillBg(radiusDp: Float = 18f, color: Int = 0x99000000.toInt(), stroke: Int = 0x30FFFFFF): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = context.dp(radiusDp)
            setColor(color)
            if (stroke != 0) setStroke(context.dpi(1f).coerceAtLeast(1), stroke)
        }

    /** 工具条圆形叶子：44dp 触控，24dp SF 光学图标；按下去胀的是整颗胶囊（CAPSULE_SCALE） */
    private fun toolLeaf(res: Int, desc: String, onClick: () -> Unit): ImageView =
        ImageView(context).apply {
            setImageResource(res)
            setColorFilter(Theme.palette.textBright)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(context.dpi(7f), context.dpi(7f), context.dpi(7f), context.dpi(7f))
            background = null
            contentDescription = desc
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            toolLeafIcons.add(this)
        }

    private fun glassPill(): GlassShell =
        GlassShell(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpi(1f), 0, context.dpi(1f), 0)
            prepareGlass(this)
        }

    private fun buildCropToolsRow() {
        // 与顶栏 / 三路动作按钮同尺寸（36dp）同玻璃样式；左比例、中镜像旋转、右重置
        cropToolsRow.visibility = GONE

        fun styleCircle(btn: GlassButton, icon: Int, desc: String) {
            btn.iconRes = icon
            btn.iconTint(Color.WHITE)
            btn.iconInset(7.5f)
            btn.isClickable = true
            btn.contentDescription = desc
            prepareGlass(btn)
            Press.attach(btn, ButtonKind.SMALL)
        }

        // 左：比例（面板跟着左对齐放在按钮正下方）
        styleCircle(cropAspectBtn, R.drawable.ic_aspectratio, "裁切比例")
        cropAspectBtn.setOnClickListener { toggleAspectPanel() }
        aspectBtnRef = cropAspectBtn
        cropToolsRow.addView(cropAspectBtn, LayoutParams(context.dpi(36f), context.dpi(36f), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = context.dpi(16f)
        })

        // 中：镜像 + 旋转胶囊
        val centerPill = glassPill()
        val flip = toolLeaf(R.drawable.ic_flip_horizontal, "水平翻转") {
            updateCrop(crop.copy(flipH = !crop.flipH))
            haptic()
        }
        val rotate = toolLeaf(R.drawable.ic_rotate_left, "逆时针旋转 90°") {
            updateCrop(CropMath.rotate270(crop), forceReadout = true)
            haptic()
        }
        centerPill.addView(flip, LinearLayout.LayoutParams(context.dpi(34f), context.dpi(34f)))
        centerPill.addView(rotate, LinearLayout.LayoutParams(context.dpi(34f), context.dpi(34f)))
        Press.attach(flip, centerPill, ButtonKind.SMALL)
        Press.attach(rotate, centerPill, ButtonKind.SMALL)
        cropToolsRow.addView(centerPill, LayoutParams(LayoutParams.WRAP_CONTENT, context.dpi(36f), Gravity.CENTER))

        // 右：重置
        styleCircle(cropResetBtn, R.drawable.ic_reset, "重置裁剪")
        cropResetBtn.setOnClickListener {
            updateCrop(CropState())
            closeAspectPanel(animated = false)
            haptic()
        }
        cropToolsRow.addView(cropResetBtn, LayoutParams(context.dpi(36f), context.dpi(36f), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = context.dpi(16f)
        })
    }

    private fun buildAspectPanel() {
        aspectPanel.orientation = LinearLayout.VERTICAL
        aspectPanel.gravity = Gravity.CENTER_HORIZONTAL
        aspectPanel.setPadding(context.dpi(8f), context.dpi(8f), context.dpi(8f), context.dpi(8f))
        aspectPanel.visibility = GONE

        // 第一行：纵 / 横方向切换（官方 SF Symbols：实心矩形 / 带对勾矩形）
        val orientRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        for (orient in 0..1) {
            val btn = FrameLayout(context).apply {
                isClickable = true
                isFocusable = true
                contentDescription = if (orient == 0) "横向比例" else "纵向比例"
                setOnClickListener { setAspectOrientation(orient, fromUser = true) }
            }
            val iv = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            btn.addView(iv, LayoutParams(context.dpi(26f), context.dpi(26f), Gravity.CENTER))
            Press.attach(btn, ButtonKind.SMALL)
            orientRow.addView(btn, LinearLayout.LayoutParams(context.dpi(52f), context.btnH(ButtonKind.SMALL)).apply {
                leftMargin = context.dpi(4f); rightMargin = context.dpi(4f)
            })
            aspectOrientButtons.add(iv)
            aspectOrientTiles.add(btn)
        }
        aspectPanel.addView(orientRow, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.btnH(ButtonKind.SMALL)))

        // 第二行：只显示当前方向（横 / 纵）的比例，绝不把横纵数字混排
        val chipStyle = { tv: TextView ->
            tv.gravity = Gravity.CENTER
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            tv.includeFontPadding = false
            tv.maxLines = 1
        }
        fun addChip(row: LinearLayout, m: AspectMode, width: Int, marginH: Int) {
            val tv = TextView(context).apply {
                text = m.label
                chipStyle(this)
                setTextColor(Theme.palette.textBright)
                setOnClickListener {
                    val o = currentOrientedSize()
                    updateCrop(CropMath.withAspect(crop, m, o[0], o[1]))
                    closeAspectPanel(animated = true)
                    haptic()
                }
                Press.attach(this, ButtonKind.CHIP)
            }
            row.addView(tv, LinearLayout.LayoutParams(width, context.dpi(36f)).apply {
                leftMargin = marginH; rightMargin = marginH
            })
            aspectOptions.add(m to tv)
        }

        fun buildRatioRow(modes: List<AspectMode>): HorizontalScrollView {
            val scroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = OVER_SCROLL_NEVER
                clipToPadding = false
                clipChildren = false
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                clipChildren = false
                clipToPadding = false
            }
            for (m in modes) addChip(row, m, context.dpi(44f), context.dpi(1f))
            // 比例行宽度小于滚动视图时水平居中，修复内容偏左、右侧留白过大的问题
            scroll.addView(row, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            })
            return scroll
        }

        // 横向比例顺序对照参考图：16:9 / 5:4 / 7:5 / 4:3 / 5:3 / 3:2
        val land = buildRatioRow(listOf(
            AspectMode.R16_9, AspectMode.R5_4, AspectMode.R7_5,
            AspectMode.R4_3, AspectMode.R5_3, AspectMode.R3_2
        ))
        // 纵向比例为其旋转对应：9:16 / 4:5 / 5:7 / 3:4 / 3:5 / 2:3
        val port = buildRatioRow(listOf(
            AspectMode.R9_16, AspectMode.R4_5, AspectMode.R5_7,
            AspectMode.R3_4, AspectMode.R3_5, AspectMode.R2_3
        ))
        aspectLandscapeRow = land
        aspectPortraitRow = port
        // 同一容器里放纵横两套比例，切换方向只切 visibility
        val ratioHost = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        ratioHost.addView(port, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(40f)))
        ratioHost.addView(land, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(40f)))
        aspectPanel.addView(ratioHost, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(40f)).apply {
            topMargin = context.dpi(2f)
        })

        // 第三行：原始 / 自由 / 1:1（不属于横纵方向的中性选项单独一排）
        val utilRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
        }
        for (m in listOf(AspectMode.ORIGINAL, AspectMode.FREE, AspectMode.R1_1)) {
            addChip(utilRow, m, context.dpi(72f), context.dpi(2f))
        }
        aspectPanel.addView(utilRow, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.dpi(36f)).apply {
            topMargin = context.dpi(4f)
        })
        aspectPanel.clipChildren = false
        aspectPanel.clipToPadding = false

        val panelW = min(context.dpi(332f), resources.displayMetrics.widthPixels - context.dpi(32f)).coerceAtLeast(context.dpi(280f))
        // 比例按钮在左侧，面板跟着左对齐放在按钮正下方，展开原点才对得上按钮
        addView(aspectPanel, LayoutParams(panelW, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = context.dpi(16f)
        })
    }

    private fun buildBottomPanel() {
        bottomPanel.orientation = LinearLayout.VERTICAL
        bottomPanel.gravity = Gravity.CENTER_HORIZONTAL
        bottomPanel.setPadding(0, context.dpi(10f), 0, context.dpi(12f))
        // 面板自带上下内边距；默认 clipToPadding 会沿内边距裁掉滤镜芯片向上胀出的那一圈
        bottomPanel.clipChildren = false
        bottomPanel.clipToPadding = false
        bottomPanel.background = null
        bottomPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            previewView.invalidate()
            updateBottomScrimHeight()
            bumpGlass()
        }

        // ---- 滤镜面板
        filterPane.orientation = LinearLayout.VERTICAL
        filterPane.gravity = Gravity.CENTER_HORIZONTAL
        hScroll.isHorizontalScrollBarEnabled = false
        hScroll.overScrollMode = OVER_SCROLL_NEVER
        hScroll.clipChildren = false
        hScroll.clipToPadding = false
        chips.orientation = LinearLayout.HORIZONTAL
        chips.clipChildren = false
        chips.clipToPadding = false
        filterPane.clipChildren = false
        filterPane.clipToPadding = false
        hScroll.addView(chips, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        filterPane.addView(hScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // ---- 裁切面板：选中的子工具永远居中，左右是相邻工具
        cropPane.orientation = LinearLayout.VERTICAL
        cropPane.gravity = Gravity.CENTER_HORIZONTAL
        cropPane.visibility = GONE
        cropSubRow.clipChildren = false
        for ((i, tool) in CropTool.values().withIndex()) {
            val b = CropToolButton(tool.iconRes, tool.desc)
            b.contentDescription = tool.desc
            b.setOnClickListener { selectCropTool(tool) }
            // 44dp 圆形工具钮：按紧凑芯片档 1.06（放大后约 46.6），不跟顶栏 36dp 档混用
            Press.attach(b, ButtonKind.CHIP)
            cropSubRow.addView(b, FrameLayout.LayoutParams(ringPx, ringPx, Gravity.CENTER))
            toolButtons.add(b)
        }
        cropSubRow.items = toolButtons
        cropSubRow.onNearest = { idx ->
            val t = CropTool.values()[idx]
            if (cropTool != t && adjustKind == AdjustKind.NONE) {
                cropTool = t
                configureRulerForTool()
                haptic()
                updateToolEchoes()
            }
        }
        cropPane.addView(cropSubRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, ringPx))
        cropSubRow.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (l != ol || t != ot || r != or || b != ob) positionCropSizeReadout()
        }

        angleRuler.onChangeStart = { beginAdjust(AdjustKind.ANGLE) }
        angleRuler.onChange = { v ->
            val cur = toolValue(cropTool)
            if (abs(v - cur) >= cropTool.step * 0.5f) {
                val next = when (cropTool) {
                    CropTool.STRAIGHTEN -> crop.copy(straighten = v)
                    CropTool.VERTICAL -> crop.copy(vPersp = v)
                    CropTool.HORIZONTAL -> crop.copy(hPersp = v)
                }
                // 拉直 / 垂直透视 / 水平透视都会参与几何变形与重采样，读数需要跟随实时显示
                updateCrop(next, forceReadout = true)
                if (adjustKind == AdjustKind.ANGLE) {
                    ringView.setValue(formatNoUnit(v), progressFor(cropTool, v))
                }
                angleRuler.setValue(v, notify = false)
            }
        }
        angleRuler.onChangeEnd = {
            haptic()
            endAdjust()
        }
        cropPane.addView(angleRuler, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(32f)).apply {
            topMargin = context.dpi(10f)
        })

        // ---- 影调面板：阴影 / 中间调 / 高光共用「色相圆盘 + 左右弧形拉条」
        tonePane.orientation = LinearLayout.VERTICAL
        tonePane.gravity = Gravity.CENTER_HORIZONTAL
        tonePane.visibility = GONE

        val screenW = resources.displayMetrics.widthPixels
        // 再收紧一档：圆环直径约 192dp、触控半径仍约 96dp，既放大预览图又保证拖动容错
        toneWheelSize = minOf((screenW * 0.48f).toInt(), context.dpi(180f))
        toneWheel.onChangeStart = { mode -> showToneReadout(mode) }
        toneWheel.onChange = { lum, sat, hue, amt -> onWheelChanged(lum, sat, hue, amt) }
        toneWheel.onChangeEnd = {
            scheduleToneReadoutHide()
            haptic()
            pushToneHistory()
            onToneChanged?.invoke(tone, true)
        }
        toneWheelWrap.removeAllViews()
        toneWheelWrap.addView(toneWheel, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // 重置：与顶栏同款圆形玻璃按钮，放在上部工具栏右侧
        toneResetBtn.iconRes = R.drawable.ic_reset
        toneResetBtn.iconTint(Color.WHITE)
        toneResetBtn.iconInset(7.5f)
        toneResetBtn.isClickable = true
        toneResetBtn.contentDescription = "重置当前影调"
        prepareGlass(toneResetBtn)
        Press.attach(toneResetBtn, ButtonKind.SMALL)
        toneResetBtn.setOnClickListener {
            if (!tab.isTone) return@setOnClickListener
            haptic()
            resetToneZone()
        }
        tonePane.addView(toneWheelWrap, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, toneWheelSize + context.dpi(20f)))

        bottomPanel.addView(filterPane, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bottomPanel.addView(cropPane, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bottomPanel.addView(tonePane, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // ---- 底部模式胶囊：48dp 高、44dp 触控、24dp SF 图标；按在图标上胀的是整颗胶囊
        modeBar.orientation = LinearLayout.HORIZONTAL
        modeBar.gravity = Gravity.CENTER_VERTICAL
        modeBar.setPadding(context.dpi(2f), 0, context.dpi(2f), 0)
        prepareGlass(modeBar)
        fun setupTab(t: LinearLayout, iconRes: Int, desc: String, onClick: () -> Unit) {
            t.removeAllViews()
            t.orientation = LinearLayout.VERTICAL
            t.gravity = Gravity.CENTER
            t.isClickable = true
            t.contentDescription = desc
            // 选中高亮用内缩 2dp 的正圆（视觉 46dp），与外胶囊/图标同心
            t.background = InsetDrawable(
                GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT) },
                context.dpi(2f)
            )
            val iv = ImageView(context).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            t.addView(iv, LinearLayout.LayoutParams(context.dpi(22f), context.dpi(22f)).apply {
                topMargin = context.dpi(4f)
            })
            val tv = TextView(context).apply {
                text = desc
                textSize = 10f
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                typeface = tfRegular
            }
            t.addView(tv, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dpi(3f)
            })
            t.setOnClickListener { onClick() }
        }
        setupTab(tabFilter, R.drawable.ic_camera_filters, "滤镜") { switchTab(EditTab.FILTER) }
        setupTab(tabCrop, R.drawable.ic_crop_rotate, "裁剪") { switchTab(EditTab.CROP) }
        setupTab(tabTone, R.drawable.ic_tone_half_sf, "影调") { switchTab(EditTab.TONE) }
        val allTabs = listOf(tabFilter, tabCrop, tabTone)
        for (t in allTabs) {
            Press.attach(t, modeBar, ButtonKind.BOTTOM_NAV)
            modeBar.addView(t, LinearLayout.LayoutParams(context.dpi(64f), context.dpi(50f)))
        }
        bottomPanel.addView(modeBar, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.dpi(54f)).apply {
            topMargin = context.dpi(8f)
        })

        addView(bottomPanel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
    }

    // ------------------------------------------------------------------ 状态与生命周期

    fun open(base: Bitmap, initialSel: Int = 0, initialCrop: CropState = CropState(), hdr: Boolean = false,
             initialTone: ToneSettings = ToneSettings(), toneAvailable: Boolean = !hdr) {
        hideInternal()
        bumpGlass()
        sdrSource = base
        baseBmp = base
        filteredBmp = null
        comparing = false
        sdrAvailable = hdr
        selection = initialSel.coerceIn(0, FujiLuts.sdrSelection)
        if (!sdrAvailable && selection == FujiLuts.sdrSelection) selection = 0
        preSelection = selection
        intensity = 100
        crop = initialCrop
        preCrop = initialCrop
        hideCropSizeReadout(immediate = true)
        resetCropSizeTracking()
        this.toneAvailable = toneAvailable
        tone = if (toneAvailable) initialTone else ToneSettings()
        preTone = tone
        toneZone = 0
        resetToneHistory()
        clearCompareBaseline()
        syncToneControls()
        updateToneTabVisibility()
        linearSource = null
        baseThumb = makeThumb(base, 160)
        previewView.resetFilterZoom()
        previewView.resetCropView()
        previewView.resetDetail()
        cropTool = CropTool.STRAIGHTEN
        configureRulerForTool()
        updateToolButtons(false)
        buildChips(selection)
        switchTab(EditTab.FILTER, animate = false)
        prepareCompareBaseline()
        refreshTheme()
        updateDoneState()
        visibility = VISIBLE
        alpha = 0f
        bottomPanel.translationY = context.dp(24f)
        animate().cancel()
        animate().alpha(1f).setDuration(180).start()
        bottomPanel.animate().translationY(0f).setDuration(220).setInterpolator(Curves.Decel).start()
        topBar.alpha = 0f
        topBar.animate().alpha(1f).setDuration(180).start()
        hScroll.post { scrollToSelected(false) }
        previewView.invalidate()
    }

    private fun hideInternal() {
        openGen++
        main.removeCallbacksAndMessages(null)
        restoreZoomUi(animated = false)
        adjustKind = AdjustKind.NONE
        ringView.animate().cancel()
        ringView.visibility = INVISIBLE
        ringView.alpha = 0f
        restoreHiddenUi(animated = false)
        hScroll.stopMotion()
        angleRuler.cancelInteraction()
        cropSubRow.stopMotion()
        toolButtons.forEach { it.animate().cancel() }
        toneWheel.cancelInteraction()
        hideToneReadout(immediate = true)
        hideCropSizeReadout(immediate = true)
        previewView.cancelToneZoneHint()
        confirmSheet?.let { runCatching { it.closeQuietly() } }
        confirmSheet = null
        exportSheet?.let { runCatching { it.closeQuietly() } }
        exportSheet = null
        comparing = false
        previewView.resetCropView()
        previewView.resetDetail()
        recycleFiltered()
        sdrThumb?.takeIf { !it.isRecycled }?.recycle()
        sdrThumb = null
        stripThumb?.takeIf { it !== baseThumb && !it.isRecycled }?.recycle()
        stripThumb = null
        for (t in retiredThumbs) t.takeIf { it !== baseThumb && !it.isRecycled }?.recycle()
        retiredThumbs.clear()
        baseThumb?.let { if (!it.isRecycled) it.recycle() }
        baseThumb = null
        cropStripDirty = false
        chipsCropDirty = false
        sdrSource = null
        baseBmp = null
        clearCompareBaseline()
        linearSource = null
        chipViews.clear()
        chips.removeAllViews()
        aspectOpenAnim?.cancel()
        aspectPanel.animate().cancel()
        aspectPanel.visibility = GONE
        aspectPanel.alpha = 1f
        aspectPanel.scaleX = 1f
        aspectPanel.scaleY = 1f
        aspectPanel.translationY = 0f
        aspectPanel.releaseFrost()
        aspectScrim.animate().cancel()
        aspectScrim.visibility = GONE
        aspectScrim.alpha = 0f
    }

    fun hide() {
        animate().cancel()
        animate().alpha(0f).setDuration(120).withEndAction { visibility = GONE }.start()
        hideInternal()
    }

    fun isOpen() = visibility == VISIBLE
    fun currentCrop(): CropState = crop
    fun currentSelection(): Int = selection
    fun currentIntensity(): Int = intensity
    fun currentTone(): ToneSettings = tone
    fun isFilterTab(): Boolean = tab == EditTab.FILTER
    fun isToneTab(): Boolean = tab.isToneAdjust
    fun isDetailTab(): Boolean = tab == EditTab.FILTER || tab == EditTab.CROP || tab.isToneAdjust

    /** 手指是否正按住三路影调滚轮连续调节 */
    fun isToneDragging(): Boolean = previewView.isToneDragging()
    fun isComparing(): Boolean = comparing
    fun hasChanges(): Boolean = selection != preSelection || crop != preCrop || tone != preTone

    /** 始终保持可导出：未编辑时导出相当于格式转换并存为新片 */
    private fun canExport(): Boolean = true
    fun isConfirming() = confirmSheet != null || exportSheet != null
    fun dismissConfirm() {
        confirmSheet?.let {
            confirmSheet = null
            it.dismiss()
            return
        }
        exportSheet?.dismiss()
    }

    fun setInsets(topPx: Int, bottomPx: Int) {
        topInsetPx = topPx
        bottomInsetPx = bottomPx
        (topBar.layoutParams as? LayoutParams)?.let {
            it.topMargin = topPx + context.dpi(12f)
            topBar.layoutParams = it
        }
        (topScrim.layoutParams as? LayoutParams)?.let {
            it.height = topPx + context.dpi(120f)
            topScrim.layoutParams = it
        }
        (topActions.layoutParams as? LayoutParams)?.let {
            it.topMargin = topPx + context.dpi(56f)
            topActions.layoutParams = it
        }
        bottomPanel.setPadding(0, context.dpi(10f), 0, bottomPx + context.dpi(10f))
        post {
            positionAspectPanel()
            positionToneReadout()
        }
        bumpGlass()
        previewView.invalidate()
    }

    fun bindGlass() {
        if (glassBound) return
        glassBound = true
        for (g in editGlasses) g.bindBackdrop(backdropSource) { editGlassStamp }
        bumpGlass()
    }

    fun refreshTheme() {
        val p = Theme.palette
        setBackgroundColor(p.bg)
        topScrim.background = topScrimBg()
        bottomScrim.background = bottomScrimBg()
        bottomPanel.background = null
        title.setTextColor(p.textBright)
        closeBtn.iconTint(p.textBright)
        cropResetBtn.iconTint(p.textBright)
        cropAspectBtn.iconTint(p.textBright)
        toneResetBtn.iconTint(p.textBright)
        doneBtn.labelColor = Color.WHITE
        val neutralTint = editGlassTint()
        for (g in editGlasses) {
            g.forceDarkMaterial = false
            g.saturationOverride = EDIT_GLASS_SAT
            g.tintOverride = if (g === doneBtn) editPrimaryTint(p.accent) else neutralTint
            g.invalidate()
        }
        closeBtn.refreshTheme()
        for (iv in toolLeafIcons) iv.setColorFilter(p.textBright)
        angleRuler.accent = p.accent
        angleRuler.refreshTheme()
        ringView.accent = p.accent
        ringView.refreshTheme()
        previewView.refreshTheme()
        for (b in toolButtons) b.refreshTone()
        updateToolButtons(false)
        toneWheel.refreshTheme()
        refreshReadoutPillTheme(toneReadout)
        refreshReadoutPillTheme(cropSizeReadout)
        updateToneReadout()
        updateToneZoneVisual()
        updateSelectedVisual()
        updateAspectLabel()
        updateTabVisual()
        aspectPanel.refreshTheme()
        if (aspectPanel.visibility == VISIBLE) aspectPanel.captureBackdrop()
        bumpGlass()
        previewView.invalidate()
    }

    /** 点「导出」先弹三选一：保存成片 / 接力编辑 / 取消 */
    private fun showExportOptions() {
        if (!isOpen() || confirmSheet != null || exportSheet != null) return
        val sheet = ExportSheet(context)
        sheet.onCancel = { if (exportSheet === sheet) exportSheet = null }
        sheet.onSave = {
            if (exportSheet === sheet) exportSheet = null
            onDone?.invoke()
        }
        sheet.onRelay = {
            if (exportSheet === sheet) exportSheet = null
            onRelayEdit?.invoke()
        }
        addView(sheet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        exportSheet = sheet
        sheet.open(parent as? android.view.ViewGroup)
    }

    fun showDiscardConfirm(onDiscard: () -> Unit) {
        if (!isOpen() || confirmSheet != null) return
        val sheet = DeleteSheet(context)
        sheet.titleText = "放弃本次调整？"
        sheet.bodyText = when {
            tab == EditTab.CROP -> "当前裁剪与滤镜调整不会保留"
            tab.isToneAdjust -> "当前滤镜与影调调整不会保留"
            else -> "当前滤镜调整不会保留"
        }
        sheet.cancelText = "继续编辑"
        sheet.confirmText = "放弃"
        sheet.confirmTint = null
        sheet.confirmCountdownSeconds = 0
        sheet.onCancel = { if (confirmSheet === sheet) confirmSheet = null }
        sheet.onConfirm = {
            if (confirmSheet === sheet) confirmSheet = null
            sheet.closeQuietly()
            onDiscard()
        }
        addView(sheet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        confirmSheet = sheet
        sheet.open(parent as? android.view.ViewGroup)
    }

    // ------------------------------------------------------------------ 外部预览回调

    private fun compareDesiredParams(): Triple<Int, Int, ToneSettings>? = when (tab) {
        EditTab.FILTER -> Triple(0, 0, tone)
        EditTab.TONE -> Triple(selection, intensity, tone.resetZone(toneZone))
        else -> null
    }

    private fun compareKeyFor(sel: Int, inten: Int, t: ToneSettings, stateCrop: CropState): String =
        "$sel|$inten|${t.encode()}|$stateCrop"

    private fun releaseCompareBase(notifyCancel: Boolean) {
        compareBaseBmp?.takeIf { !it.isRecycled }?.recycle()
        compareBaseBmp = null
        compareBaseKey = null
        compareBaseLoadingKey = null
        compareBaseReady = false
        compareBaseCrop = crop
        if (notifyCancel) onCompareBaselineCancel?.invoke()
    }

    private fun clearCompareBaseline() {
        if (comparing) previewView.setComparing(false)
        releaseCompareBase(notifyCancel = true)
    }

    /**
     * 准备当前页的对比基准：把当前页参数归零后重新渲染一张预览。
     * 基准与当前页正在拖动的参数无关，所以进入页面 / 切页时算一次即可，按住时直接切换显示。
     */
    private fun prepareCompareBaseline() {
        val p = compareDesiredParams()
        if (p == null) {
            clearCompareBaseline()
            return
        }
        val key = compareKeyFor(p.first, p.second, p.third, crop)
        if (key == compareBaseKey && compareBaseReady) return
        if (key == compareBaseLoadingKey) return
        releaseCompareBase(notifyCancel = false)
        compareBaseCrop = crop
        compareBaseLoadingKey = key
        onCompareBaselineRequest?.invoke(p.first, p.second, p.third, key)
    }

    /** 底图 / 线性源更新后强制重算当前页对比基准 */
    fun refreshCompareBaseline() {
        if (!isOpen() || tab == EditTab.CROP) return
        releaseCompareBase(notifyCancel = false)
        prepareCompareBaseline()
    }

    /** ViewerActivity 渲染完成后回填对比基准；key 过期则直接丢弃 */
    fun acceptCompareBaseline(bmp: Bitmap?, key: String, stateCrop: CropState) {
        if (!isOpen() || compareBaseLoadingKey != key) {
            bmp?.takeIf { !it.isRecycled }?.recycle()
            return
        }
        compareBaseLoadingKey = null
        compareBaseKey = key
        compareBaseCrop = stateCrop
        compareBaseBmp?.takeIf { !it.isRecycled && it !== bmp }?.recycle()
        compareBaseBmp = bmp?.takeIf { !it.isRecycled }
        compareBaseReady = true
        if (comparing) {
            previewView.resetDetail()
            previewView.invalidate()
        }
    }

    private fun renderCroppedAny(src: Bitmap, state: CropState): Bitmap? =
        if (src.config == Bitmap.Config.RGBA_F16) CropMath.renderCroppedF16(src, state)
        else CropMath.renderCropped(src, state)

    /** 裁切/旋转返回滤镜或影调页时，先用旧的完整画面滤镜图按新裁切同步出帧，避免等异步重算时错位/闪烁 */
    private fun rebuildCroppedPreviewFromFull() {
        if (crop.isIdentity) return
        val full = filteredBmp?.takeIf { !it.isRecycled } ?: return
        val cut = renderCroppedAny(full, crop) ?: return
        val oldC = filterPreviewBmp
        val oldCO = filterPreviewOwned
        filterPreviewBmp = cut
        filterPreviewOwned = true
        if (oldCO && oldC != null && oldC !== cut && oldC !== filteredBmp && oldC !== baseBmp && !oldC.isRecycled) oldC.recycle()
    }

    private fun recycleFiltered() {
        val f = filteredBmp
        val c = filterPreviewBmp
        val fo = filteredOwned
        val co = filterPreviewOwned
        filteredBmp = null
        filterPreviewBmp = null
        filteredOwned = false
        filterPreviewOwned = false
        if (fo && f != null && f !== baseBmp && f !== c && !f.isRecycled) f.recycle()
        if (co && c != null && c !== baseBmp && !c.isRecycled) c.recycle()
    }

    private fun dropCroppedPreview() {
        val c = filterPreviewBmp
        val co = filterPreviewOwned
        filterPreviewBmp = null
        filterPreviewOwned = false
        if (co && c != null && c !== baseBmp && c !== filteredBmp && !c.isRecycled) c.recycle()
    }

    /** ViewerActivity 渲染好的滤镜预览（owned=true 表示可以交给本层回收） */
    fun setPreview(bmp: Bitmap?, owned: Boolean = true) {
        setPreviewPair(bmp, null, owned)
    }

    /** 清空滤镜预览（选回原图 / 强度 0） */
    fun clearPreview() {
        recycleFiltered()
        previewView.invalidate()
        previewView.scheduleDetailRefresh()
        bumpGlass()
    }

    /**
     * full = 完整画面的滤镜结果（裁切页移动裁切框时仍能看到滤镜）；
     * cropped = 先裁切再渲染滤镜的结果（滤镜页直接按图显示，不再二次几何裁切）。
     */
    fun setPreviewPair(
        full: Bitmap?,
        cropped: Bitmap?,
        owned: Boolean = true,
        ownedFull: Boolean = owned,
        ownedCropped: Boolean = owned
    ) {
        if (!isOpen()) {
            if (ownedFull) full?.takeIf { it !== baseBmp && !it.isRecycled }?.recycle()
            if (ownedCropped && cropped != null && cropped !== full && cropped !== baseBmp && !cropped.isRecycled) cropped.recycle()
            return
        }
        val oldF = filteredBmp
        val oldC = filterPreviewBmp
        val oldFO = filteredOwned
        val oldCO = filterPreviewOwned
        filteredBmp = if (full === baseBmp) null else full
        filterPreviewBmp = if (cropped === baseBmp) null else cropped
        filteredOwned = ownedFull && filteredBmp != null
        filterPreviewOwned = ownedCropped && filterPreviewBmp != null
        if (oldFO && oldF != null && oldF !== filteredBmp && oldF !== filterPreviewBmp && oldF !== baseBmp && !oldF.isRecycled) {
            oldF.recycle()
        }
        if (oldCO && oldC != null && oldC !== filteredBmp && oldC !== filterPreviewBmp && oldC !== oldF && oldC !== baseBmp && !oldC.isRecycled) {
            oldC.recycle()
        }
        previewView.invalidate()
        previewView.scheduleDetailRefresh()
        bumpGlass()
    }

    /** 高清完整画面滤镜图（后台补算，供裁切页显示）：不覆盖当前滤镜页裁切预览 */
    fun setFullPreview(full: Bitmap?, owned: Boolean = true) {
        if (!isOpen()) {
            if (owned && full != null && full !== baseBmp && full !== filterPreviewBmp && !full.isRecycled) full.recycle()
            return
        }
        val oldF = filteredBmp
        val oldFO = filteredOwned
        filteredBmp = if (full === baseBmp) null else full
        filteredOwned = owned && filteredBmp != null
        bumpGlass()
        if (oldFO && oldF != null && oldF !== filteredBmp && oldF !== filterPreviewBmp && oldF !== baseBmp && !oldF.isRecycled) {
            oldF.recycle()
        }
        previewView.invalidate()
        previewView.scheduleDetailRefresh()
    }

    /** 跟手阶段只更新「裁切后滤镜」预览，不影响裁切页用的完整滤镜底图 */
    fun setCroppedPreview(cropped: Bitmap?, owned: Boolean = true) {
        if (!isOpen()) {
            if (owned && cropped != null && cropped !== baseBmp && !cropped.isRecycled) cropped.recycle()
            return
        }
        val oldC = filterPreviewBmp
        val oldCO = filterPreviewOwned
        filterPreviewBmp = if (cropped === baseBmp) null else cropped
        filterPreviewOwned = owned && filterPreviewBmp != null
        if (oldCO && oldC != null && oldC !== filterPreviewBmp && oldC !== filteredBmp && oldC !== baseBmp && !oldC.isRecycled) {
            oldC.recycle()
        }
        previewView.invalidate()
        previewView.scheduleDetailRefresh()
    }

    fun setBase(source: Bitmap) {
        if (!isOpen()) return
        sdrSource = source
        baseBmp = source
        baseThumb = makeThumb(source, 160)
        val keep = selection
        val sx = hScroll.scrollX
        buildChips(keep)
        hScroll.post { hScroll.scrollX = sx }
        previewView.invalidate()
    }

    fun setSourceSize(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            fullSrcW = w
            fullSrcH = h
            previewView.setSourceSize(w, h)
        }
    }

    /** HDR 源的 SDR 缩略图（SDR 滤镜芯片用）；由 ViewerActivity 异步解码后交来 */
    fun setSdrThumb(bmp: Bitmap?) {
        if (bmp == null) return
        if (!isOpen()) {
            if (!bmp.isRecycled) bmp.recycle()
            return
        }
        sdrThumb?.takeIf { !it.isRecycled && it !== bmp }?.recycle()
        sdrThumb = bmp
        val shown = if (crop.isIdentity) bmp else
            CropMath.renderCropped(bmp, crop)?.also { if (it !== bmp) retiredThumbs.add(it) } ?: bmp
        chipViews.firstOrNull { it.sel == FujiLuts.sdrSelection }?.image?.setImageBitmap(shown)
    }

    /** 接收 ViewerActivity 解码并套好当前滤镜的 1:1 细节补丁 */
    fun setDetailPatch(bmp: Bitmap?, src: android.graphics.Rect, dstW: Int, dstH: Int,
                       seq: Int, sel: Int, raw: Boolean, owned: Boolean = true) {
        if (!isOpen() || !isDetailTab() || selection != sel) {
            if (owned && bmp != null && !bmp.isRecycled) bmp.recycle()
            return
        }
        previewView.acceptDetail(bmp, src, dstW, dstH, seq, raw, owned)
    }

    /** 退出编辑时释放补丁引用（复用缓冲由 Activity 回收） */
    fun releaseDetailPatch() {
        previewView.resetDetail()
    }

    fun setLinear(linear: FujiLuts.LinearImage) {
        if (!isOpen()) return
        linearSource = linear
        val keep = selection
        val sx = hScroll.scrollX
        buildChips(keep)
        hScroll.post { hScroll.scrollX = sx }
    }

    private fun displayBmp(): Bitmap? {
        if (compareShowing) {
            return compareBaseBmp?.takeIf { !it.isRecycled } ?: baseBmp
        }
        return filteredBmp?.takeIf { !it.isRecycled } ?: baseBmp
    }

    // ------------------------------------------------------------------ 滤镜条 / 强度

    private fun applyStripInsets(stripWidth: Int): Boolean {
        if (stripWidth <= 0) return false
        val half = ((stripWidth - context.dpi(68f)) / 2).coerceAtLeast(0)
        val right = half + context.dpi(10f)
        if (chips.paddingLeft == half && chips.paddingRight == right) return false
        chips.setPadding(half, 0, right, 0)
        return true
    }

    private fun updateStripInsets(w: Int) {
        if (w > 0 && applyStripInsets(w)) {
            if (isOpen() && hScroll.width > 0) hScroll.post { scrollToSelected(false) }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyStripInsets(w)
        if (w != oldw && isOpen()) hScroll.post { scrollToSelected(false) }
    }

    private fun buildChips(initial: Int) {
        val gen = ++openGen
        selection = initial.coerceIn(0, FujiLuts.sdrSelection)
        if (!sdrAvailable && selection == FujiLuts.sdrSelection) selection = 0
        chips.removeAllViews()
        chipViews.clear()
        cropStripDirty = false
        chipsCropDirty = false
        val cropSnap = crop
        val cropped = if (cropSnap.isIdentity) baseThumb
            else baseThumb?.let { CropMath.renderCropped(it, cropSnap) }
        stripThumb?.takeIf { it !== baseThumb && !it.isRecycled }?.let { retiredThumbs.add(it) }
        stripThumb = cropped?.takeIf { it !== baseThumb }
        val displayThumb = stripThumb ?: baseThumb
        // 第一格固定为「原图」；仅 HDR 照片再多一格「SDR」；其余为全部滤镜
        val origChip = addChip("原图", displayThumb, 0)
        origChip.box.setOnClickListener { pick(0) }
        origChip.label.setOnClickListener { pick(0) }
        origChip.box.tag = 0
        if (sdrAvailable) {
            val sdrIdx = FujiLuts.sdrSelection
            val sdrRaw = sdrThumb
            val sdrShown = if (sdrRaw == null) displayThumb
                else if (cropSnap.isIdentity) sdrRaw
                else CropMath.renderCropped(sdrRaw, cropSnap)?.also { if (it !== sdrRaw) retiredThumbs.add(it) } ?: displayThumb
            val sdrChip = addChip("SDR", sdrShown, sdrIdx)
            sdrChip.box.setOnClickListener { pick(sdrIdx) }
            sdrChip.label.setOnClickListener { pick(sdrIdx) }
            sdrChip.box.tag = sdrIdx
        }
        val lin = linearSource
        val linThumb = lin?.let { runCatching { FujiLuts.scaled(it, 240) }.getOrNull() }
        for ((i, p) in FujiLuts.presets.withIndex()) {
            val idx = i + 1
            val chip = addChip(chipLabel(p), null, idx)
            thumbWorker.execute {
                val out = runCatching {
                    val lut = FujiLuts.load(context, p)
                    val raw = if (linThumb != null) FujiLuts.applyLinear(linThumb, lut, maxDim = 240)
                    else baseThumb?.let { FujiLuts.apply(it, lut, maxDim = 200) }
                    if (raw != null && !cropSnap.isIdentity) {
                        val cut = CropMath.renderCropped(raw, cropSnap)
                        if (cut != null) {
                            if (cut !== raw) raw.recycle()
                            cut
                        } else raw
                    } else raw
                }.getOrNull()
                post {
                    if (gen != openGen || !isOpen()) {
                        if (out != null && !out.isRecycled) out.recycle()
                        return@post
                    }
                    if (out != null && !out.isRecycled) chip.image.setImageBitmap(out)
                }
            }
            chip.box.setOnClickListener { pick(idx) }
            chip.label.setOnClickListener { pick(idx) }
            chip.box.tag = idx
        }
        updateSelectedVisual()
    }

    private fun chipLabel(p: FujiPreset): String = when (p.id) {
        "eterna_bb" -> "Bleach Bypass"
        "pro_neg_std" -> "PRO Neg Std"
        else -> p.name
    }

    private fun addChip(name: String, thumb: Bitmap?, sel: Int): Chip {
        val accent = Theme.palette.accent
        val chipWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
        }
        val box = FrameLayout(context).apply {
            clipToOutline = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(9f)
                setColor(if (Theme.isDark) 0x22FFFFFF else 0x14000000)
            }
        }
        val img = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            if (thumb != null) setImageBitmap(thumb)
        }
        box.addView(img, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val ring = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(9f)
                setColor(Color.TRANSPARENT)
                setStroke(context.dpi(2f).coerceAtLeast(2), accent)
            }
            visibility = INVISIBLE
        }
        box.addView(ring, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val label = TextView(context).apply {
            text = name
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Theme.palette.textBright)
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 2
            setLineSpacing(0f, 1.05f)
            setPadding(context.dpi(2f), 0, context.dpi(2f), 0)
            typeface = tfRegular
        }
        chipWrap.addView(box, LinearLayout.LayoutParams(context.dpi(60f), context.dpi(60f)))
        chipWrap.addView(label, LinearLayout.LayoutParams(context.dpi(68f), context.dpi(24f)).apply {
            topMargin = context.dpi(4f)
        })
        chips.addView(chipWrap, LinearLayout.LayoutParams(context.dpi(68f), LayoutParams.WRAP_CONTENT).apply {
            rightMargin = context.dpi(10f)
        })
        val chip = Chip(chipWrap, box, img, ring, label, sel)
        img.setOnClickListener { box.performClick() }
        chipWrap.setOnClickListener { box.performClick() }
        // 触摸实际落在可点击的缩略图 img 或整颗 chipWrap 上：按压必须挂在它们身上，
        // 挂在不可点击的 box / label 上不会收到手势，整颗滤镜芯片就没有 Q 弹反馈。
        Press.attach(img, chipWrap, ButtonKind.CHIP, unclip = false)
        Press.attach(chipWrap, chipWrap, ButtonKind.CHIP, unclip = false)
        chipViews.add(chip)
        return chip
    }

    private fun pick(idx: Int, fromStrip: Boolean = false, final: Boolean = true) {
        if (idx == selection) return
        selection = idx
        previewView.onFilterSwitched()
        runCatching { chipViews.firstOrNull { it.sel == idx }?.box?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
        updateSelectedVisual()
        if (!fromStrip) scrollToSelected(true)
        updateDoneState()
        onFilterChanged?.invoke(selection, if (selection > 0) 100 else 0, final)
    }

    private fun updateSelectedVisual() {
        val p = Theme.palette
        val accent = p.accent
        val placeholder = if (p.isDark) 0x22FFFFFF else 0x14000000
        chipViews.forEach { c ->
            val on = c.sel == selection
            c.ring.visibility = if (on) VISIBLE else INVISIBLE
            c.label.setTextColor(if (on) accent else p.textBright)
            c.label.typeface = if (on) tfMedium else tfRegular
            (c.box.background as? GradientDrawable)?.setColor(placeholder)
        }
    }

    private fun scrollToSelected(animate: Boolean) {
        hScroll.snapToSelected(animate)
    }

    private fun updateDoneState() {
        val active = canExport()
        doneBtn.isEnabled = active
        doneBtn.alpha = if (active) 1f else 0.35f
    }

    private fun updateAspectLabel() {
        val a = crop.aspect
        if (a.isLandscape) aspectOrientation = 0 else if (a.isPortrait) aspectOrientation = 1
        aspectLandscapeRow?.visibility = if (aspectOrientation == 0) VISIBLE else GONE
        aspectPortraitRow?.visibility = if (aspectOrientation == 1) VISIBLE else GONE
        val p = Theme.palette
        val accent = p.accent
        for ((i, iv) in aspectOrientButtons.withIndex()) {
            val on = i == aspectOrientation
            iv.setImageResource(when (i) {
                0 -> if (on) R.drawable.ic_orient_landscape_on else R.drawable.ic_orient_landscape_off
                else -> if (on) R.drawable.ic_orient_portrait_on else R.drawable.ic_orient_portrait_off
            })
            iv.setColorFilter(if (on) accent else p.textSecondary)
            // 横 / 竖切换按钮只保留图标选中态，不画胶囊衬底
            aspectOrientTiles.getOrNull(i)?.background = null
        }
        aspectOptions.forEach { (m, tv) ->
            val on = m == crop.aspect
            // 选中背景用组件最大圆角：36dp 高 → 18dp 全胶囊，不再是方角圆角矩形
            tv.background = if (on) pillBg(18f, p.knobFill, 0) else null
            tv.setPadding(context.dpi(6f), 0, context.dpi(6f), 0)
            tv.setTextColor(if (on) accent else p.textBright)
            tv.typeface = if (on) tfMedium else tfRegular
        }
    }

    /** 纵 / 横切换：只显示对应方向的比例；若当前是另一方向的固定比例则顺手翻转成对应档位 */
    private fun setAspectOrientation(orient: Int, fromUser: Boolean) {
        val changed = aspectOrientation != orient
        aspectOrientation = orient
        if (fromUser) {
            val cur = crop.aspect
            val flip = if (orient == 0) cur.isPortrait else cur.isLandscape
            if (flip) {
                val o = currentOrientedSize()
                updateCrop(CropMath.withAspect(crop, CropMath.rotateAspect(cur), o[0], o[1]))
                haptic()
            } else {
                updateAspectLabel()
                if (changed) haptic()
            }
        } else {
            updateAspectLabel()
        }
    }

    private var aspectOpenAnim: ValueAnimator? = null
    private var aspectBtnRef: View? = null

    /** 比例面板贴在比例按钮下方展开（工具条已移到顶栏下方动作区） */
    private fun positionAspectPanel() {
        if (width <= 0 || height <= 0 || aspectPanel.parent == null || cropToolsRow.width <= 0) return
        val loc = IntArray(2); val root = IntArray(2)
        cropToolsRow.getLocationInWindow(loc)
        getLocationInWindow(root)
        val lp = aspectPanel.layoutParams as? LayoutParams ?: return
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = context.dpi(16f)
        val top = (loc[1] - root[1]) + cropToolsRow.height + context.dpi(8f)
        lp.topMargin = top.coerceAtLeast(topInsetPx + context.dpi(100f))
        aspectPanel.layoutParams = lp
    }

    private fun toggleAspectPanel() {
        if (aspectPanel.visibility == VISIBLE) closeAspectPanel(animated = true) else openAspectPanel()
    }

    private fun openAspectPanel() {
        val a = crop.aspect
        if (a.isLandscape) aspectOrientation = 0
        else if (a.isPortrait) aspectOrientation = 1
        else {
            // 原始 / 自由 / 1:1 时按当前裁剪框实际纵横决定默认显示哪一栏
            val o = currentOrientedSize()
            val cw = (crop.right - crop.left) * o[0]
            val ch = (crop.bottom - crop.top) * o[1]
            aspectOrientation = if (ch > cw * 1.001f) 1 else 0
        }
        updateAspectLabel()
        aspectOpenAnim?.cancel()
        aspectPanel.animate().cancel()
        aspectScrim.animate().cancel()
        aspectPanel.alpha = 0f
        aspectPanel.scaleX = 0.28f
        aspectPanel.scaleY = 0.28f
        aspectPanel.translationX = 0f
        aspectPanel.translationY = 0f
        aspectPanel.visibility = VISIBLE
        aspectScrim.visibility = VISIBLE
        aspectScrim.alpha = 0f
        aspectScrim.bringToFront()
        aspectPanel.bringToFront()
        aspectPanel.captureBackdrop()
        aspectPanel.post {
            if (aspectPanel.visibility != VISIBLE) return@post
            aspectPanel.warmCache()
            positionAspectPanel()
            // 展开原点 = 左上角比例按钮中心（换算到面板局部坐标），视觉上从按钮里往外长
            val btn = aspectBtnRef
            if (btn != null && btn.width > 0) {
                val a = IntArray(2); val b = IntArray(2)
                btn.getLocationInWindow(a)
                aspectPanel.getLocationInWindow(b)
                aspectPanel.pivotX = (a[0] + btn.width / 2f) - b[0]
                aspectPanel.pivotY = (a[1] + btn.height / 2f) - b[1]
            } else {
                aspectPanel.pivotX = 0f
                aspectPanel.pivotY = 0f
            }
            val scrimA = Theme.palette.scrim / 255f
            aspectScrim.animate().alpha(scrimA).setDuration(180L).setInterpolator(Curves.Decel).start()
            aspectPanel.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(340L).setInterpolator(OvershootInterpolator(1.8f)).start()
        }
    }

    private fun closeAspectPanel(animated: Boolean = true) {
        if (aspectPanel.visibility != VISIBLE) return
        aspectOpenAnim?.cancel()
        aspectPanel.animate().cancel()
        aspectScrim.animate().cancel()
        if (!animated) {
            aspectPanel.visibility = GONE
            aspectPanel.alpha = 1f
            aspectPanel.scaleX = 1f
            aspectPanel.scaleY = 1f
            aspectPanel.translationX = 0f
            aspectPanel.translationY = 0f
            aspectPanel.releaseFrost()
            aspectScrim.visibility = GONE
            aspectScrim.alpha = 0f
            return
        }
        aspectScrim.animate().alpha(0f).setDuration(150L).setInterpolator(Curves.Decel).start()
        aspectPanel.animate().alpha(0f).scaleX(0.45f).scaleY(0.45f)
            .setDuration(160L).setInterpolator(Curves.Decel)
            .withEndAction {
                if (aspectPanel.alpha <= 0.01f) {
                    aspectPanel.visibility = GONE
                    aspectPanel.alpha = 1f
                    aspectPanel.scaleX = 1f
                    aspectPanel.scaleY = 1f
                    aspectPanel.translationY = 0f
                    aspectPanel.releaseFrost()
                    aspectScrim.animate().cancel()
                    aspectScrim.visibility = GONE
                    aspectScrim.alpha = 0f
                }
            }.start()
    }

    private fun currentOrientedSize(): IntArray {
        val b = baseBmp ?: return intArrayOf(1, 1)
        return CropMath.orientedSize(b.width, b.height, crop.quarter)
    }

    private fun updateCrop(state: CropState, forceReadout: Boolean = false) {
        crop = state
        cropStripDirty = true
        chipsCropDirty = true
        updateAspectLabel()
        updateToolEchoes()
        previewView.onCropChanged(animate = adjustKind == AdjustKind.NONE)
        previewView.invalidate()
        bumpGlass()
        angleRuler.setValue(toolValue(cropTool), notify = false)
        updateDoneState()
        if (forceReadout) showCurrentCropSizeReadout() else noteCropOutputMaybeChanged()
    }

    private fun toolValue(t: CropTool, c: CropState = crop): Float = when (t) {
        CropTool.STRAIGHTEN -> c.straighten
        CropTool.VERTICAL -> c.vPersp
        CropTool.HORIZONTAL -> c.hPersp
    }

    /** 0 为无进度；正数顺时针、负数逆时针，按量程占比回显圆环 */
    private fun progressFor(t: CropTool, v: Float): Float {
        val m = t.maxAbs
        return (v / m).coerceIn(-1f, 1f)
    }

    /** 刻度条与按钮回显统一用无单位数值；整数不补 .0（如 17 / -8.1） */
    private fun formatNoUnit(v: Float): String {
        val av = abs(v)
        if (av < 0.05f) return "0"
        return if (abs(av - av.roundToInt()) < 0.05f) v.roundToInt().toString()
        else String.format(java.util.Locale.US, "%.1f", v)
    }

    private fun echoTextFor(t: CropTool): String? {
        val v = toolValue(t)
        val threshold = if (t == CropTool.STRAIGHTEN) 0.05f else 0.5f
        return if (abs(v) >= threshold) formatNoUnit(v) else null
    }

    private fun configureRulerForTool() {
        val t = cropTool
        val max = t.maxAbs
        val tick = if (t == CropTool.STRAIGHTEN) 1f else 2f
        val major = if (t == CropTool.STRAIGHTEN) 5f else 10f
        val zeroHold = if (t == CropTool.STRAIGHTEN) 0.35f else 0.8f
        val zeroRelease = if (t == CropTool.STRAIGHTEN) 0.8f else 2f
        angleRuler.configure(-max, max, t.step, tick, major, zeroHold, zeroRelease, toolValue(t))
    }

    private fun selectCropTool(tool: CropTool) {
        if (adjustKind != AdjustKind.NONE) return
        if (cropTool != tool) {
            cropTool = tool
            configureRulerForTool()
            haptic()
        }
        updateToolEchoes()
        cropSubRow.snapTo(tool.ordinal, animate = true)
    }

    private fun updateToolEchoes() {
        val accent = Theme.palette.accent
        for ((i, b) in toolButtons.withIndex()) {
            val t = CropTool.values()[i]
            b.refresh(accent, i == cropTool.ordinal, toolValue(t), t.maxAbs, echoTextFor(t))
        }
    }

    private fun updateToolButtons(animate: Boolean) {
        updateToolEchoes()
        cropSubRow.snapTo(cropTool.ordinal, animate)
    }

    // ------------------------------------------------------------ 影调参数（阴影 / 中间调 / 高光：色相圆盘 + 饱和度/亮度竖条）

    private fun signedText(v: Int): String = if (v > 0) "+$v" else v.toString()

    private fun toneHasValue(z: Int): Boolean =
        tone.get(z, 0) != 0 || tone.get(z, 1) != 0 || tone.get(z, 3) > 0

    private fun showToneReadout(mode: Int) {
        if (!tab.isTone) return
        toneAdjustMode = mode
        updateToneReadout()
        main.removeCallbacks(toneReadoutHide)
        toneReadout.animate().cancel()
        positionToneReadout()
        toneReadout.visibility = VISIBLE
        toneReadout.alpha = 1f
    }

    /** 统一参数读数胶囊外观（影调参数 / 裁剪分辨率共用） */
    private fun prepareReadoutPill(tv: TextView) {
        tv.textSize = 12.5f
        tv.gravity = Gravity.CENTER
        tv.includeFontPadding = false
        tv.maxLines = 1
        tv.typeface = tfMedium
        tv.setTextColor(Theme.palette.textBright)
        tv.setPadding(context.dpi(14f), 0, context.dpi(14f), 0)
        tv.isClickable = false
        tv.visibility = INVISIBLE
        tv.alpha = 0f
    }

    private fun refreshReadoutPillTheme(tv: TextView) {
        val p = Theme.palette
        tv.background = pillBg(
            15f,
            if (p.isDark) 0xE8101012.toInt() else 0xF2FFFFFF.toInt(),
            if (p.isDark) 0x38FFFFFF else 0x24000000
        )
        tv.setTextColor(p.textBright)
    }

    /** 参数胶囊固定在圆环正上方（照片下沿与圆环之间的空隙） */
    private fun positionToneReadout() {
        if (width <= 0 || height <= 0 || toneWheelWrap.visibility != VISIBLE) return
        val loc = IntArray(2)
        val rootLoc = IntArray(2)
        toneWheelWrap.getLocationInWindow(loc)
        getLocationInWindow(rootLoc)
        val wrapTop = loc[1] - rootLoc[1]
        if (wrapTop <= 0) return
        val lp = toneReadout.layoutParams as? LayoutParams ?: return
        val h = lp.height.takeIf { it > 0 } ?: context.dpi(30f)
        val want = (wrapTop - h - context.dpi(8f)).coerceAtLeast(context.dpi(8f))
        if (lp.topMargin != want) {
            lp.topMargin = want
            toneReadout.layoutParams = lp
        }
    }

    /** 松手后参数先停留可读的一小段时间，再缓慢淡出；再次触摸会重新计时 */
    private fun scheduleToneReadoutHide() {
        if (!tab.isTone) {
            hideToneReadout(immediate = true)
            return
        }
        main.removeCallbacks(toneReadoutHide)
        main.postDelayed(toneReadoutHide, 1300L)
    }

    private fun fadeToneReadout() {
        if (!tab.isTone || toneReadout.visibility != VISIBLE) return
        toneReadout.animate().cancel()
        toneReadout.animate().alpha(0f).setDuration(480L).setInterpolator(Curves.Decel)
            .withEndAction {
                toneReadout.visibility = INVISIBLE
                toneReadout.alpha = 0f
            }.start()
    }

    private fun hideToneReadout(immediate: Boolean = false) {
        main.removeCallbacks(toneReadoutHide)
        toneReadout.animate().cancel()
        if (immediate || toneReadout.visibility != VISIBLE) {
            toneReadout.visibility = INVISIBLE
            toneReadout.alpha = 0f
            return
        }
        fadeToneReadout()
    }

    /** 裁剪后输出像素尺寸（基于原始完整分辨率与当前裁剪/旋转状态） */
    private fun cropOutputSize(state: CropState = crop): IntArray {
        val sw = if (fullSrcW > 0) fullSrcW else baseBmp?.width ?: 0
        val sh = if (fullSrcH > 0) fullSrcH else baseBmp?.height ?: 0
        if (sw <= 0 || sh <= 0) return intArrayOf(0, 0)
        val o = CropMath.orientedSize(sw, sh, state.quarter)
        return CropMath.outputSize(state, o[0], o[1])
    }

    /** 进入裁剪页 / 打开编辑时以当前尺寸为基准，不改分辨率不弹读数 */
    private fun resetCropSizeTracking() {
        val sz = cropOutputSize()
        lastCropOutW = sz[0]
        lastCropOutH = sz[1]
    }

    private fun noteCropOutputMaybeChanged() {
        if (!isOpen() || tab != EditTab.CROP) return
        val sz = cropOutputSize()
        if (sz[0] <= 0 || sz[1] <= 0) return
        if (sz[0] == lastCropOutW && sz[1] == lastCropOutH) return
        lastCropOutW = sz[0]
        lastCropOutH = sz[1]
        showCropSizeReadout(sz[0], sz[1])
    }

    private fun showCurrentCropSizeReadout() {
        if (!isOpen() || tab != EditTab.CROP) return
        val sz = cropOutputSize()
        if (sz[0] <= 0 || sz[1] <= 0) return
        lastCropOutW = sz[0]
        lastCropOutH = sz[1]
        showCropSizeReadout(sz[0], sz[1])
    }

    private fun showCropSizeReadout(w: Int, h: Int) {
        if (!isOpen() || tab != EditTab.CROP) return
        main.removeCallbacks(cropSizeReadoutHide)
        cropSizeReadout.animate().cancel()
        cropSizeReadout.text = "$w × $h"
        positionCropSizeReadout()
        cropSizeReadout.visibility = VISIBLE
        cropSizeReadout.alpha = 1f
        main.postDelayed(cropSizeReadoutHide, 1300L)
    }

    /** 裁剪分辨率读数固定在裁剪工具行正上方（图片下沿与控制区之间） */
    private fun positionCropSizeReadout() {
        if (width <= 0 || height <= 0 || cropPane.visibility != VISIBLE || cropSubRow.visibility != VISIBLE) return
        val loc = IntArray(2)
        val rootLoc = IntArray(2)
        cropSubRow.getLocationInWindow(loc)
        getLocationInWindow(rootLoc)
        val rowTop = loc[1] - rootLoc[1]
        if (rowTop <= 0) return
        val lp = cropSizeReadout.layoutParams as? LayoutParams ?: return
        val h = lp.height.takeIf { it > 0 } ?: context.dpi(30f)
        val want = (rowTop - h - context.dpi(8f)).coerceAtLeast(context.dpi(8f))
        if (lp.topMargin != want) {
            lp.topMargin = want
            cropSizeReadout.layoutParams = lp
        }
    }

    private fun fadeCropSizeReadout() {
        if (tab != EditTab.CROP || cropSizeReadout.visibility != VISIBLE) return
        cropSizeReadout.animate().cancel()
        cropSizeReadout.animate().alpha(0f).setDuration(480L).setInterpolator(Curves.Decel)
            .withEndAction {
                cropSizeReadout.visibility = INVISIBLE
                cropSizeReadout.alpha = 0f
            }.start()
    }

    private fun hideCropSizeReadout(immediate: Boolean = false) {
        main.removeCallbacks(cropSizeReadoutHide)
        cropSizeReadout.animate().cancel()
        if (immediate || cropSizeReadout.visibility != VISIBLE) {
            cropSizeReadout.visibility = INVISIBLE
            cropSizeReadout.alpha = 0f
            return
        }
        fadeCropSizeReadout()
    }

    private fun updateToneReadout() {
        if (!tab.isTone) return
        val p = Theme.palette
        val z = toneZone
        val l = tone.get(z, 0); val sa = tone.get(z, 1); val hu = tone.get(z, 2); val am = tone.get(z, 3)
        toneReadout.text = when (toneAdjustMode) {
            ToneWheelView.MODE_SAT -> "饱和度 ${signedText(sa)}"
            ToneWheelView.MODE_LUM -> "亮度 ${signedText(l)}"
            else -> {
                val hueText = if (am > 0) "$hu°" else "--"
                "色相 $hueText   强度 $am%"
            }
        }
        val hasValue = toneHasValue(z)
        toneReadout.setTextColor(p.textBright)
        toneResetBtn.contentAlpha = if (hasValue) 1f else 0.35f
    }

    private fun syncToneControls() {
        if (tab.isTone) {
            val z = toneZone
            toneWheel.setValue(z, tone.get(z, 0), tone.get(z, 1), tone.get(z, 2), tone.get(z, 3))
        }
        updateToneReadout()
    }

    private fun updateToneZoneVisual() {
        val p = Theme.palette
        val accent = p.accent
        val idle = if (p.isDark) 0xCCFFFFFF.toInt() else p.segMuted
        // 浅色玻璃底色接近白，选中块若再用纯白 knobFill 会与胶囊融在一起；改用 on 态发丝底
        val onFill = if (p.isDark) p.knobFill else p.barButtonOn
        for ((i, tv) in toneZoneSegs.withIndex()) {
            val on = i == toneZone
            tv.background = if (on) GradientDrawable().apply {
                cornerRadius = context.dp(16f)
                setColor(onFill)
            } else null
            tv.setTextColor(if (on) accent else idle)
            tv.typeface = if (on) tfMedium else tfRegular
        }
    }

    /** 切换阴影 / 中间调 / 高光分区：不重走整页 switchTab，控件与高清细节原地刷新 */
    private fun selectToneZone(z: Int, showHint: Boolean = true) {
        if (!tab.isTone || z !in 0..2) return
        val changed = toneZone != z
        if (changed) {
            toneWheel.cancelInteraction()
            hideToneReadout(immediate = true)
            toneZone = z
            updateToneZoneVisual()
            syncToneControls()
            prepareCompareBaseline()
            previewView.scheduleDetailRefresh()
            haptic()
        }
        // 非按住路径（如无障碍点击）仍按原样短暂显示分区反色区域
        if (showHint) previewView.showToneZoneHint(z)
    }

    private fun resetToneHistory() {
        toneHistory.clear()
        toneHistory.add(tone)
        toneHistoryIndex = 0
        updateToneHistoryButtons()
    }

    private fun pushToneHistory() {
        if (toneHistoryIndex < 0 || toneHistory.isEmpty()) {
            resetToneHistory()
            return
        }
        if (toneHistory[toneHistoryIndex] == tone) {
            updateToneHistoryButtons()
            return
        }
        while (toneHistory.size > toneHistoryIndex + 1) toneHistory.removeAt(toneHistory.size - 1)
        toneHistory.add(tone)
        toneHistoryIndex = toneHistory.size - 1
        updateToneHistoryButtons()
    }

    private fun updateToneHistoryButtons() {
        val canUndo = toneHistoryIndex > 0
        val canRedo = toneHistoryIndex >= 0 && toneHistoryIndex < toneHistory.size - 1
        toneUndoBtn?.let {
            it.isEnabled = canUndo
            it.alpha = if (canUndo) 1f else 0.35f
        }
        toneRedoBtn?.let {
            it.isEnabled = canRedo
            it.alpha = if (canRedo) 1f else 0.35f
        }
    }

    /** 撤销 / 重做只回放影调参数历史；当前所在分区保持不变 */
    private fun stepToneHistory(delta: Int) {
        if (!tab.isTone || toneHistory.isEmpty()) return
        val ni = (toneHistoryIndex + delta).coerceIn(0, toneHistory.size - 1)
        if (ni == toneHistoryIndex) return
        toneHistoryIndex = ni
        toneWheel.cancelInteraction()
        hideToneReadout(immediate = true)
        tone = toneHistory[ni]
        syncToneControls()
        updateToneHistoryButtons()
        previewView.onToneChanged(true)
        updateDoneState()
        prepareCompareBaseline()
        onToneChanged?.invoke(tone, true)
    }

    private fun commitToneChanged(final: Boolean) {
        previewView.onToneChanged(final)
        updateToneReadout()
        updateDoneState()
        onToneChanged?.invoke(tone, final)
    }

    private fun onWheelChanged(lum: Int, sat: Int, hue: Int, amt: Int) {
        if (!tab.isTone) return
        val z = toneZone
        var next = tone
        if (next.get(z, 0) != lum) next = next.with(z, 0, lum)
        if (next.get(z, 1) != sat) next = next.with(z, 1, sat)
        if (next.get(z, 2) != hue) next = next.with(z, 2, hue)
        if (next.get(z, 3) != amt) next = next.with(z, 3, amt)
        if (next == tone) return
        tone = next
        commitToneChanged(false)
    }

    private fun resetToneZone() {
        if (!tab.isTone) return
        val z = toneZone
        if (tone.get(z, 0) == 0 && tone.get(z, 1) == 0 && tone.get(z, 3) == 0) return
        tone = tone.resetZone(z)
        syncToneControls()
        commitToneChanged(true)
        pushToneHistory()
    }

    /**
     * 长按图片对比仍沿用「当前页参数归零」：滤镜页看是否有可见滤镜，
     * 影调页看当前这一路是否调过。
     */
    private fun compareActive(): Boolean = when (tab) {
        EditTab.FILTER -> selection > 0 && intensity > 0
        EditTab.TONE -> tone.zoneActive(toneZone)
        else -> false
    }

    private fun updateToneTabVisibility() {
        tabTone.visibility = if (toneAvailable) VISIBLE else GONE
    }

    // ------------------------------------------------------------------ Tab 切换 / 公共

    private fun switchTab(t: EditTab, animate: Boolean = true) {
        if (t.isToneAdjust && !toneAvailable) return
        if (zoomUiFadeActive || zoomUiHidden || zoomUiFadeAlpha < 0.999f) restoreZoomUi(animated = false)
        val prev = tab
        val changed = prev != t
        tab = t
        if (changed) {
            previewView.setComparing(false)
            val crossCrop = (prev == EditTab.CROP) != (t == EditTab.CROP)
            if (crossCrop) previewView.resetFilterZoom()
        }
        bottomScrim.visibility = if (t == EditTab.CROP) GONE else VISIBLE
        updateBottomScrimHeight()
        title.text = when (t) {
            EditTab.FILTER -> "滤镜"
            EditTab.CROP -> "裁剪"
            EditTab.TONE -> "影调"
        }
        cropToolsRow.visibility = if (t == EditTab.CROP) VISIBLE else GONE
        toneHistoryPill.visibility = if (t.isTone) VISIBLE else GONE
        toneZonePill.visibility = if (t.isTone) VISIBLE else GONE
        toneResetBtn.visibility = if (t.isTone) VISIBLE else GONE
        if (!t.isTone) {
            previewView.setComparing(false)
            toneWheel.cancelInteraction()
        }
        hideToneReadout(immediate = true)
        hideCropSizeReadout(immediate = true)
        if (t == EditTab.CROP) {
            // 裁切编辑只认完整画面（filteredBmp / baseBmp），不能把已裁好的小图再当整图裁一次
            dropCroppedPreview()
            resetCropSizeTracking()
        } else if (cropStripDirty) {
            // 从裁切返回滤镜 / 影调：先用旧的完整滤镜图按新裁切同步出帧，再异步重算高清
            dropCroppedPreview()
            rebuildCroppedPreviewFromFull()
            cropStripDirty = false
            if (selection > 0 || !tone.isNeutral) onFilterChanged?.invoke(selection, intensity, true)
        }
        if (t == EditTab.FILTER && chipsCropDirty) {
            val keep = selection
            val sx = hScroll.scrollX
            buildChips(keep)
            hScroll.post { hScroll.scrollX = sx }
        }
        if (changed) {
            if (t == EditTab.CROP) clearCompareBaseline() else prepareCompareBaseline()
        }
        filterPane.visibility = if (t == EditTab.FILTER) VISIBLE else GONE
        cropPane.visibility = if (t == EditTab.CROP) VISIBLE else GONE
        tonePane.visibility = if (t.isTone) VISIBLE else GONE
        if (!t.isTone) previewView.cancelToneZoneHint()
        if (t != EditTab.CROP) closeAspectPanel(animated = false)
        updateTabVisual()
        updateDoneState()
        bumpGlass()
        if (t == EditTab.CROP) {
            updateAspectLabel()
            configureRulerForTool()
            updateToolButtons(false)
            previewView.enterCropIdleMask()
            previewView.scheduleCropFit(140L)
            previewView.scheduleDetailRefresh()
            post { positionCropSizeReadout() }
        } else if (t.isTone) {
            updateToneZoneVisual()
            updateToneHistoryButtons()
            syncToneControls()
            post { positionToneReadout() }
            if (changed) previewView.showToneZoneHint(toneZone)
            if (!crop.isIdentity) onDetailTabShown?.invoke()
            previewView.scheduleDetailRefresh()
        } else {
            if (!crop.isIdentity) onDetailTabShown?.invoke()
            previewView.scheduleDetailRefresh()
        }
        if (animate && isOpen()) {
            bottomPanel.animate().cancel()
            bottomPanel.animate().alpha(0.7f).setDuration(70).withEndAction {
                bottomPanel.animate().alpha(1f).setDuration(110).start()
                previewView.invalidate()
            }.start()
        }
        previewView.invalidate()
    }

    private fun updateTabVisual() {
        val p = Theme.palette
        val accent = p.accent
        val idle = if (p.isDark) 0xCCFFFFFF.toInt() else p.segMuted
        fun style(tabView: LinearLayout, on: Boolean) {
            ((tabView.background as? InsetDrawable)?.drawable as? GradientDrawable)
                ?.setColor(if (on) p.knobFill else Color.TRANSPARENT)
            for (i in 0 until tabView.childCount) {
                val c = tabView.getChildAt(i)
                if (c is ImageView) c.setColorFilter(if (on) accent else idle)
                if (c is TextView) {
                    c.setTextColor(if (on) accent else idle)
                    c.typeface = if (on) tfMedium else tfRegular
                }
            }
        }
        style(tabFilter, tab == EditTab.FILTER)
        style(tabCrop, tab == EditTab.CROP)
        style(tabTone, tab == EditTab.TONE)
    }

    private fun haptic() {
        runCatching { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
    }

    // ------------------------------------------------------------------ 参数调节沉浸态

    private fun beginAdjust(kind: AdjustKind) {
        if (!isOpen() || adjustKind != AdjustKind.NONE || kind == AdjustKind.NONE) return
        adjustKind = kind
        previewView.setCropRulerActive(true)
        val v = toolValue(cropTool)
        ringView.setValue(formatNoUnit(v), progressFor(cropTool, v))
        positionRingAtSubRow(cropSubRow)
        closeAspectPanel(animated = false)
        ringView.accent = Theme.palette.accent
        ringView.animate().cancel()
        ringView.visibility = VISIBLE
        ringView.alpha = 0f
        ringView.animate().alpha(1f).setDuration(100).start()

        hiddenByAdjust.clear()
        val targets = listOf<View>(
            topBar, topScrim, cropToolsRow, modeBar,
            hScroll, cropSubRow
        )
        for (view in targets) {
            if (view.visibility == VISIBLE) {
                hiddenByAdjust.add(view)
                view.animate().cancel()
                view.animate().alpha(0f).setDuration(100).withEndAction {
                    if (adjustKind != AdjustKind.NONE && hiddenByAdjust.contains(view)) {
                        view.visibility = INVISIBLE
                    }
                }.start()
            }
        }
        previewView.invalidate()
    }

    /** 沉浸数值环与选中的子工具按钮同点、同直径，视觉上按钮原地变成进度环 */
    private fun positionRingAtSubRow(strip: View) {
        if (width <= 0 || height <= 0) return
        val loc = IntArray(2)
        val rootLoc = IntArray(2)
        strip.getLocationInWindow(loc)
        getLocationInWindow(rootLoc)
        val cx = width / 2f
        val cy = (loc[1] - rootLoc[1]) + ringPx / 2f
        val lp = ringView.layoutParams as LayoutParams
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = (cx - ringPx / 2f).toInt()
        lp.topMargin = (cy - ringPx / 2f).toInt()
        ringView.layoutParams = lp
    }

    private fun endAdjust() {
        if (adjustKind == AdjustKind.NONE) return
        val was = adjustKind
        adjustKind = AdjustKind.NONE
        ringView.animate().cancel()
        ringView.animate().alpha(0f).setDuration(130).withEndAction {
            if (adjustKind == AdjustKind.NONE) ringView.visibility = INVISIBLE
        }.start()
        restoreHiddenUi(animated = true)
        if (was == AdjustKind.ANGLE) {
            previewView.setCropRulerActive(false)
            previewView.scheduleCropFit(360L)
        }
        previewView.invalidate()
    }

    // ---- 双指缩放图片：先保持不动，继续放大/缩小才逐渐淡出；松手较快淡入
    private fun beginZoomUiFade(baseRaw: Float) {
        if (!isOpen() || (tab != EditTab.FILTER && !tab.isTone)) return
        zoomUiFadeBase = baseRaw.coerceAtLeast(0.2f)
        zoomUiFadeActive = true
        hideToneReadout(immediate = true)
    }

    private fun updateZoomUiFade(raw: Float) {
        if (!zoomUiFadeActive) return
        val p = abs(ln((raw / zoomUiFadeBase).coerceAtLeast(0.01f)))
        val t = ((p - 0.06f) / 0.20f).coerceIn(0f, 1f)
        val alpha = 1f - t
        if (abs(alpha - zoomUiFadeAlpha) < 0.002f && (alpha > 0.001f || zoomUiHidden)) return
        zoomUiFadeAlpha = alpha
        applyZoomUiFadeAlpha(alpha)
    }

    private fun applyZoomUiFadeAlpha(alpha: Float) {
        val targets = listOf<View>(topBar, topScrim, bottomScrim, bottomPanel, topActions)
        for (v in targets) {
            v.animate().cancel()
            if (alpha <= 0.001f) {
                v.alpha = 0f
                v.visibility = INVISIBLE
            } else {
                if (v.visibility != VISIBLE) v.visibility = VISIBLE
                v.alpha = alpha
            }
        }
        zoomUiHidden = alpha <= 0.001f
    }

    private fun finishZoomUiFade() {
        if (!zoomUiFadeActive) return
        val changed = zoomUiFadeAlpha < 0.999f || zoomUiHidden
        zoomUiFadeActive = false
        if (!changed) {
            zoomUiFadeAlpha = 1f
            zoomUiHidden = false
            return
        }
        restoreZoomUi(animated = true)
    }

    private fun restoreZoomUi(animated: Boolean) {
        zoomUiFadeActive = false
        zoomUiFadeAlpha = 1f
        zoomUiHidden = false
        val always = listOf<View>(topBar, topScrim, bottomScrim, bottomPanel, topActions)
        for (v in always) {
            v.animate().cancel()
            v.visibility = VISIBLE
            if (animated) {
                v.alpha = 0f
                v.animate().alpha(1f).setDuration(140L).start()
            } else {
                v.alpha = 1f
            }
        }
        bumpGlass()
        previewView.invalidate()
    }

    private fun restoreHiddenUi(animated: Boolean) {
        if (hiddenByAdjust.isEmpty()) return
        val list = ArrayList(hiddenByAdjust)
        hiddenByAdjust.clear()
        for (v in list) {
            v.animate().cancel()
            v.visibility = VISIBLE
            if (animated) {
                v.alpha = 0f
                v.animate().alpha(1f).setDuration(160).start()
            } else {
                v.alpha = 1f
            }
        }
    }

    private fun makeThumb(src: Bitmap, maxDim: Int): Bitmap? = runCatching {
        val m = maxOf(src.width, src.height)
        val s = if (m > maxDim) maxDim.toFloat() / m else 1f
        val w = (src.width * s + 0.5f).toInt().coerceAtLeast(1)
        val h = (src.height * s + 0.5f).toInt().coerceAtLeast(1)
        if (s < 1f) Bitmap.createScaledBitmap(src, w, h, true)
        else Bitmap.createBitmap(src, 0, 0, w, h)
    }.getOrNull()

    // ------------------------------------------------------------------ 滤镜条（iOS 居中吸附）

    private inner class FilterStrip(ctx: Context) : HorizontalScrollView(ctx) {
        private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
        private val maxFlingV = ViewConfiguration.get(ctx).scaledMaximumFlingVelocity.toFloat()
        private var touching = false
        private var dragging = false
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var velocity: VelocityTracker? = null
        private var animator: ValueAnimator? = null
        private var animating = false
        private var suppressPick = false
        /** 拖动 / 吸附过程中只出 480 跟手预览，落位后再补 1600 高清 */
        private var lowResPending = false

        private fun maxScroll(): Int = (chips.width - width).coerceAtLeast(0)

        private fun scrollToClamped(x: Float) {
            scrollTo(x.roundToInt().coerceIn(0, maxScroll()), 0)
        }

        private fun recycleVelocity() {
            velocity?.recycle()
            velocity = null
        }

        private fun cancelAnim() {
            val a = animator
            animator = null
            animating = false
            suppressPick = false
            a?.cancel()
        }

        fun stopMotion() {
            cancelAnim()
            recycleVelocity()
            touching = false
            dragging = false
            lowResPending = false
        }

        private fun chipPitch(): Float {
            if (chipViews.size >= 2) {
                return abs((chipViews[1].wrap.left - chipViews[0].wrap.left).toFloat()).coerceAtLeast(1f)
            }
            return context.dpi(78f).toFloat()
        }

        private fun targetScrollFor(sel: Int): Float {
            val c = chipViews.firstOrNull { it.sel == sel } ?: return scrollX.toFloat()
            val max = maxScroll().toFloat()
            return (c.wrap.left + c.wrap.width / 2f - width / 2f).coerceIn(0f, max)
        }

        /** 返回 chipViews 下标；调用方需再用 chipViews[i].sel 映射回滤镜选择值 */
        private fun nearestIndex(scrollX: Float): Int {
            if (chipViews.isEmpty() || width <= 0) return 0
            val center = scrollX + width / 2f
            var best = 0
            var bestD = Float.MAX_VALUE
            for (i in chipViews.indices) {
                val w = chipViews[i].wrap
                val d = abs(w.left + w.width / 2f - center)
                if (d < bestD) { bestD = d; best = i }
            }
            return best
        }

        /** 松手 / 动画结束后：选中最终档位，补齐高清渲染，并精确落到槽中心 */
        private fun finalizeSelection() {
            if (!isOpen() || tab != EditTab.FILTER || chipViews.isEmpty() || width <= 0) return
            val idx = nearestIndex(scrollX.toFloat())
            val sel = chipViews.getOrNull(idx)?.sel ?: selection
            if (sel != selection) {
                lowResPending = true
                pick(sel, fromStrip = true, final = true)
                lowResPending = false
            } else if (lowResPending) {
                lowResPending = false
                onFilterChanged?.invoke(selection, if (selection > 0) 100 else 0, true)
            }
            val target = targetScrollFor(selection).roundToInt()
            if (scrollX != target) {
                suppressPick = true
                scrollTo(target.coerceIn(0, maxScroll()), 0)
                suppressPick = false
            }
        }

        /**
         * 连续滚动到目标槽中心：ValueAnimator 逐帧驱动滚动位置，减速收尾，
         * 中途经过的档位由 onScrollChanged 实时高亮，不出现停住后再跳一下。
         */
        private fun animateScrollTo(target: Float, suppress: Boolean) {
            cancelAnim()
            val cur = scrollX.toFloat()
            val t = target.coerceIn(0f, maxScroll().toFloat())
            if (abs(t - cur) < 0.5f) {
                if (!suppress) finalizeSelection()
                return
            }
            val step = chipPitch()
            val dur = (220f + 65f * min(4f, abs(t - cur) / step)).toLong().coerceIn(210L, 460L)
            val anim = ValueAnimator.ofFloat(cur, t)
            anim.duration = dur
            anim.interpolator = Curves.Decel
            anim.addUpdateListener { a -> scrollToClamped((a.animatedValue as Float)) }
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator !== animation) return
                    animator = null
                    animating = false
                    val wasSuppress = suppressPick
                    suppressPick = false
                    if (!wasSuppress) finalizeSelection()
                }
            })
            animator = anim
            animating = true
            suppressPick = suppress
            anim.start()
        }

        /** 松手后按当前滚动位置 + 速度投影选出落点，再丝滑滚动吸附到该档位中心 */
        private fun snapAfterRelease(vx: Float) {
            if (!isOpen() || tab != EditTab.FILTER || chipViews.isEmpty() || width <= 0) return
            val cur = scrollX.toFloat()
            val max = maxScroll().toFloat()
            val step = chipPitch()
            var projected = cur
            if (abs(vx) > step * 1.2f) {
                projected = (cur - vx * 0.14f).coerceIn(0f, max)
            }
            val idx = nearestIndex(projected)
            val sel = chipViews.getOrNull(idx)?.sel ?: selection
            animateScrollTo(targetScrollFor(sel), suppress = false)
        }

        fun snapToSelected(animate: Boolean) {
            if (chipViews.isEmpty() || width <= 0) return
            cancelAnim()
            val target = targetScrollFor(selection)
            if (!animate) {
                suppressPick = true
                scrollToClamped(target)
                suppressPick = false
                return
            }
            animateScrollTo(target, suppress = true)
        }

        private fun startVelocityTracking(ev: MotionEvent) {
            recycleVelocity()
            velocity = VelocityTracker.obtain().also { it.addMovement(ev) }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!isOpen() || tab != EditTab.FILTER) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelAnim()
                    touching = true
                    dragging = false
                    downX = ev.x
                    downY = ev.y
                    lastX = ev.x
                    startVelocityTracking(ev)
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (touching && !dragging) {
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                            dragging = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                    }
                    return false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) {
                        touching = false
                        recycleVelocity()
                    }
                    return false
                }
            }
            return false
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!isOpen() || tab != EditTab.FILTER) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelAnim()
                    touching = true
                    dragging = true
                    downX = ev.x
                    downY = ev.y
                    lastX = ev.x
                    startVelocityTracking(ev)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return false
                    velocity?.addMovement(ev)
                    val dx = lastX - ev.x
                    lastX = ev.x
                    if (dx != 0f) scrollToClamped(scrollX + dx)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) {
                        touching = false
                        recycleVelocity()
                        return true
                    }
                    var vx = 0f
                    if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        velocity?.addMovement(ev)
                        velocity?.computeCurrentVelocity(1000, maxFlingV)
                        vx = velocity?.xVelocity ?: 0f
                    }
                    dragging = false
                    touching = false
                    recycleVelocity()
                    snapAfterRelease(vx)
                    return true
                }
            }
            return false
        }

        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            if (suppressPick || !isOpen() || tab != EditTab.FILTER || chipViews.isEmpty() || width <= 0) return
            if (l == oldl) return
            val idx = nearestIndex(l.toFloat())
            val sel = chipViews.getOrNull(idx)?.sel ?: return
            if (sel != selection) {
                lowResPending = true
                pick(sel, fromStrip = true, final = false)
            }
        }

        override fun onDetachedFromWindow() {
            stopMotion()
            super.onDetachedFromWindow()
        }
    }

    // ------------------------------------------------------------------ 裁剪子工具横条：居中选中 + 左右拖动选择

    private inner class CropToolStrip(ctx: Context) : FrameLayout(ctx) {
        var onNearest: ((Int) -> Unit)? = null
        /** 由外部注入的三个圆钮（裁剪子工具 / 影调子工具共用同一套拖动吸附条） */
        var items: List<View> = emptyList()
        private var gapPx = context.dpi(64f)
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var pos = 0f
        private var anim: ValueAnimator? = null
        private var tracking = false
        private var dragging = false
        private var downX = 0f
        private var downY = 0f
        private var startPos = 0f
        private var lastNearest = 0
        private val velocity = VelocityTracker.obtain()

        init {
            setChildrenDrawingOrderEnabled(true)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateGap(w)
        }

        /** 三颗变换圆钮等距排开，选中项始终居中 */
        fun updateGap(w: Int) {
            if (w <= 0) return
            gapPx = context.dpi(64f).toInt()
            applyPositions()
        }

        override fun getChildDrawingOrder(childCount: Int, drawingPosition: Int): Int {
            var pressed = -1
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.scaleX > 1.001f || c.scaleY > 1.001f) {
                    pressed = i
                    break
                }
            }
            if (pressed < 0) return drawingPosition
            if (drawingPosition == childCount - 1) return pressed
            return if (drawingPosition >= pressed) drawingPosition + 1 else drawingPosition
        }

        fun snapTo(index: Int, animate: Boolean) {
            val maxPos = (items.size - 1).coerceAtLeast(0).toFloat()
            val target = index.toFloat().coerceIn(0f, maxPos)
            anim?.cancel()
            anim = null
            if (!animate) {
                pos = target
                lastNearest = index
                applyPositions()
                return
            }
            val from = pos
            if (abs(from - target) < 0.001f) {
                pos = target
                lastNearest = index
                applyPositions()
                return
            }
            val a = ValueAnimator.ofFloat(from, target)
            a.duration = (170 + 70 * abs(target - from)).toLong()
            a.interpolator = Curves.Decel
            a.addUpdateListener {
                pos = it.animatedValue as Float
                applyPositions()
                notifyNearest()
            }
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (anim === animation) anim = null
                    pos = target
                    lastNearest = index
                    applyPositions()
                }
            })
            anim = a
            a.start()
        }

        fun stopMotion() {
            anim?.cancel()
            anim = null
            tracking = false
            dragging = false
            velocity.clear()
        }

        private fun applyPositions() {
            for ((i, b) in items.withIndex()) {
                b.translationX = (i - pos) * gapPx
            }
        }

        private fun notifyNearest() {
            if (items.isEmpty()) return
            val n = pos.roundToInt().coerceIn(0, items.size - 1)
            if (n != lastNearest) {
                lastNearest = n
                onNearest?.invoke(n)
            }
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    anim?.cancel()
                    anim = null
                    tracking = true
                    dragging = false
                    downX = ev.x
                    downY = ev.y
                    startPos = pos
                    lastNearest = pos.roundToInt().coerceIn(0, (items.size - 1).coerceAtLeast(0))
                    velocity.clear()
                    velocity.addMovement(ev)
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (tracking && !dragging) {
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        if (abs(dx) > slop && abs(dx) > abs(dy)) {
                            dragging = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                    }
                    return false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracking = false
                    return false
                }
            }
            return false
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!tracking) {
                        anim?.cancel()
                        anim = null
                        tracking = true
                        dragging = false
                        downX = ev.x
                        downY = ev.y
                        startPos = pos
                        lastNearest = pos.roundToInt().coerceIn(0, (items.size - 1).coerceAtLeast(0))
                        velocity.clear()
                    }
                    velocity.addMovement(ev)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!tracking) return false
                    velocity.addMovement(ev)
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (!dragging && abs(dx) > slop && abs(dx) > abs(dy)) {
                        dragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging && items.size > 1) {
                        val maxPos = (items.size - 1).toFloat()
                        pos = (startPos - dx / gapPx).coerceIn(0f, maxPos)
                        applyPositions()
                        notifyNearest()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!tracking) return true
                    tracking = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (dragging && items.size > 1) {
                        velocity.addMovement(ev)
                        velocity.computeCurrentVelocity(1000)
                        val vx = velocity.xVelocity
                        val maxPos = (items.size - 1).toFloat()
                        val projected = (pos - vx / gapPx * 0.12f).coerceIn(0f, maxPos)
                        val target = projected.roundToInt().coerceIn(0, items.size - 1)
                        dragging = false
                        snapTo(target, animate = true)
                        performClick()
                    } else {
                        dragging = false
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    tracking = false
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    velocity.clear()
                    return true
                }
            }
            return true
        }
    }

    // ------------------------------------------------------------------ 调节数值圆形进度环（与选中子按钮同直径 48dp / 同字号 13sp）

    class ParamRingView(ctx: Context) : View(ctx) {
        var accent: Int = Theme.palette.accent
        private var text = ""
        private var progress = 0f
        private var textPx = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Theme.palette.textBright
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val arcRect = RectF()
        private var darkTheme = Theme.isDark
        private var textColor = Theme.palette.textBright

        init {
            textPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
        }

        fun setValue(t: String, p: Float) {
            text = t
            progress = p.coerceIn(-1f, 1f)
            invalidate()
        }

        fun refreshTheme() {
            darkTheme = Theme.isDark
            textColor = Theme.palette.textBright
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            val stroke = context.dp(2.4f)
            val radius = min(w, h) / 2f - stroke * 0.9f
            paint.style = Paint.Style.FILL
            paint.color = if (darkTheme) 0x66000000 else 0x1F000000
            canvas.drawCircle(cx, cy, radius - stroke * 0.1f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.BUTT
            paint.strokeWidth = stroke
            val active = abs(progress) > 0.002f
            val echo = if (active) cropEchoColor(progress) else accent
            paint.color = if (active) (echo and 0x00FFFFFF) or (if (darkTheme) 0x66000000 else 0x33000000)
            else if (darkTheme) 0x66FFFFFF else 0x33000000
            canvas.drawCircle(cx, cy, radius, paint)
            if (active) {
                paint.color = echo
                arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                val sweep = 360f * abs(progress)
                val start = if (progress > 0f) -90f else -90f - sweep
                canvas.drawArc(arcRect, start, sweep, false, paint)
            }
            textPaint.color = if (active) echo else textColor
            textPaint.textSize = textPx
            val maxTextW = (radius * 2f - context.dp(8f)).coerceAtLeast(1f)
            val tw = textPaint.measureText(text)
            if (tw > maxTextW) textPaint.textSize = textPx * maxTextW / tw
            val baseline = cy - (textPaint.ascent() + textPaint.descent()) / 2f
            canvas.drawText(text, cx, baseline, textPaint)
        }
    }

    // ------------------------------------------------------------------ 裁剪子工具圆钮（拉直 / 垂直 / 水平）

    private inner class CropToolButton(private val iconRes: Int, private val desc: String) : GlassShell(context) {
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val arcRect = RectF()
        private val icon = ImageView(context)
        private var accentColor = Theme.palette.accent
        private var iconTintColor = Theme.palette.textBright
        private var trackColor = if (Theme.isDark) 0x30FFFFFF else 0x33000000
        private var progress = 0f
        private var selected = false

        init {
            isClickable = true
            isFocusable = true
            prepareGlass(this)
            // 圆钮外圈由自绘进度环统一承担，玻璃不再叠第二道发丝边
            showHairline = false
            gravity = Gravity.CENTER
            icon.setImageResource(iconRes)
            icon.scaleType = ImageView.ScaleType.FIT_CENTER
            icon.setColorFilter(iconTintColor)
            addView(icon, LinearLayout.LayoutParams(context.dpi(22f), context.dpi(22f)).apply {
                gravity = Gravity.CENTER
            })
        }

        /** value 为当前参数值，maxAbs 为量程；圆环进度按 0 居中的有向占比回显，icon 始终显示 */
        fun refresh(accent: Int, on: Boolean, value: Float, maxAbs: Float, echoText: String?) {
            accentColor = accent
            selected = on
            progress = if (maxAbs > 0f) (value / maxAbs).coerceIn(-1f, 1f) else 0f
            icon.setColorFilter(iconTintColor)
            contentDescription = if (!echoText.isNullOrEmpty()) "$desc $echoText" else desc
            isSelected = on
            invalidate()
        }

        fun refreshTone() {
            iconTintColor = Theme.palette.textBright
            trackColor = if (Theme.isDark) 0x30FFFFFF else 0x33000000
            icon.setColorFilter(iconTintColor)
            invalidate()
        }

        override fun dispatchDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w > 0f && h > 0f) {
                val cx = w / 2f
                val cy = h / 2f
                val stroke = context.dp(1.5f)
                val radius = min(w, h) / 2f - stroke / 2f - context.dp(0.5f)
                ringPaint.style = Paint.Style.STROKE
                ringPaint.strokeCap = Paint.Cap.ROUND
                ringPaint.strokeWidth = stroke
                val active = abs(progress) > 0.002f
                ringPaint.color = trackColor
                canvas.drawCircle(cx, cy, radius, ringPaint)
                if (active) {
                    val echo = cropEchoColor(progress)
                    ringPaint.strokeWidth = context.dp(2f)
                    ringPaint.color = echo
                    arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                    val sweep = 360f * abs(progress)
                    val start = if (progress > 0f) -90f else -90f - sweep
                    canvas.drawArc(arcRect, start, sweep, false, ringPaint)
                }
            }
            super.dispatchDraw(canvas)
        }
    }

    // ------------------------------------------------------------------ 比例面板：与相册设置菜单同款毛玻璃卡片（Frost 模糊背板 + 染色 + 薄亮 + 厚度 + 发丝边）

    private inner class AspectPanel(ctx: Context) : LinearLayout(ctx) {
        private var frost: Bitmap? = null
        private var frostShader: BitmapShader? = null
        private var frostShaderFor: Bitmap? = null
        private val cardPath = Path()
        private val cardRect = RectF()
        private val frostMap = Matrix()
        private val frostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            isFilterBitmap = true
            colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(Material.FROST_DESAT) })
        }
        private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        // 整张卡底（阴影 + 毛玻璃 + 染色 + 薄亮 + 内阴影 + 发丝边）预渲染成一张位图，
        // 展开动画每帧只贴图，避免每帧重算双层模糊阴影和多个渐变导致掉帧
        private var bgCache: Bitmap? = null
        private var bgPad = 0
        private val bgDrawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

        init {
            setWillNotDraw(false)
            clipChildren = false
            clipToPadding = false
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            clearBgCache()
        }

        private fun clearBgCache() {
            bgCache?.let { if (!it.isRecycled) runCatching { it.recycle() } }
            bgCache = null
        }

        fun warmCache() {
            val w = width.toFloat(); val h = height.toFloat()
            if (w > 0f && h > 0f) ensureBgCache(w, h)
        }

        fun captureBackdrop() {
            releaseFrost()
            val scrimVis = aspectScrim.visibility
            aspectScrim.visibility = INVISIBLE
            frost = Frost.backdrop(this@EditSheet, exclude = this)
            aspectScrim.visibility = scrimVis
            invalidate()
        }

        fun releaseFrost() {
            clearBgCache()
            frostShader = null
            frostShaderFor = null
            val b = frost ?: return
            frost = null
            if (!b.isRecycled) runCatching { b.recycle() }
        }

        fun refreshTheme() {
            clearBgCache()
            frostShader = null
            frostShaderFor = null
            invalidate()
        }

        override fun onDetachedFromWindow() {
            releaseFrost()
            super.onDetachedFromWindow()
        }

        private fun ensureFrostShader(fr: Bitmap, w: Float, h: Float) {
            if (frostShaderFor === fr && frostShader != null) return
            val loc = IntArray(2)
            getLocationInWindow(loc)
            val rootLoc = IntArray(2)
            this@EditSheet.getLocationInWindow(rootLoc)
            val left = (loc[0] - rootLoc[0]).toFloat()
            val top = (loc[1] - rootLoc[1]).toFloat()
            val sx = left * Frost.SCALE
            val sy = top * Frost.SCALE
            val sw = (w * Frost.SCALE).coerceAtLeast(1f)
            val sh = (h * Frost.SCALE).coerceAtLeast(1f)
            val kx = w / sw
            val ky = h / sh
            // 本视图画布原点是面板左上角（不是窗口原点）：取背板中面板位置，但映射到局部 0..w/0..h
            frostMap.setScale(kx, ky)
            frostMap.postTranslate(-sx * kx, -sy * ky)
            frostShader = BitmapShader(fr, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(frostMap)
            }
            frostShaderFor = fr
        }

        private fun ensureBgCache(w: Float, h: Float): Bitmap? {
            bgCache?.let { if (!it.isRecycled) return it }
            val wi = w.roundToInt().coerceAtLeast(1)
            val hi = h.roundToInt().coerceAtLeast(1)
            val pad = context.dpi(48f)
            val bw = wi + pad * 2
            val bh = hi + pad * 2
            val bmp = runCatching { Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return null
            val cc = Canvas(bmp)
            cc.translate(pad.toFloat(), pad.toFloat())
            val radius = context.dp(Material.RADIUS_MENU)
            val p = Path()
            p.addRoundRect(RectF(0f, 0f, w, h), radius, radius, Path.Direction.CW)
            Material.shadowPair(Paint(Paint.ANTI_ALIAS_FLAG), this, p, cc, 255)
            val fr = frost
            if (fr != null && !fr.isRecycled) {
                ensureFrostShader(fr, w, h)
                frostPaint.shader = frostShader
                cc.drawPath(p, frostPaint)
                frostPaint.shader = null
                tintPaint.shader = Material.tintShader(0f, h)
                cc.drawPath(p, tintPaint)
                tintPaint.shader = null
                sheenPaint.shader = Material.sheenShader(0f, h)
                cc.drawPath(p, sheenPaint)
                sheenPaint.shader = null
                innerPaint.shader = Material.bottomInnerShader(0f, h)
                cc.drawPath(p, innerPaint)
                innerPaint.shader = null
            } else {
                fallbackPaint.shader = Material.fallbackShader(0f, h)
                cc.drawPath(p, fallbackPaint)
                fallbackPaint.shader = null
                sheenPaint.shader = Material.sheenShader(0f, h)
                cc.drawPath(p, sheenPaint)
                sheenPaint.shader = null
            }
            cc.drawPath(p, Material.rimPaint(this, RectF(0f, 0f, w, h)))
            bgCache = bmp
            bgPad = pad
            return bmp
        }

        override fun dispatchDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w > 0f && h > 0f) {
                val bmp = ensureBgCache(w, h)
                if (bmp != null) {
                    canvas.drawBitmap(bmp, -bgPad.toFloat(), -bgPad.toFloat(), bgDrawPaint)
                }
            }
            super.dispatchDraw(canvas)
        }
    }

    // ------------------------------------------------------------------ 拉直 / 透视共用刻度条（拖动条，生效刻度固定在中心）

    class AngleRuler(ctx: Context) : View(ctx) {
        var onChange: ((Float) -> Unit)? = null
        var onChangeStart: (() -> Unit)? = null
        var onChangeEnd: (() -> Unit)? = null
        var accent: Int = Theme.palette.accent
        private var value = 0f
        /** 上一次触发轻震的整刻度编号（按 tickStep 计） */
        private var lastTickIdx = Int.MIN_VALUE
        private var minV = -45f
        private var maxV = 45f
        private var step = 0.1f
        private var tickStep = 1f
        private var majorStep = 5f
        private var zeroHold = 0.35f
        private var zeroRelease = 0.8f
        /** 色相刻度：刻度线替换为彩虹色带；其他工具/裁剪仍为刻度线 */
        var colorBand = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val hueWheelBmp: Bitmap by lazy {
            val bw = 720
            val bh = 2
            val px = IntArray(bw * bh)
            for (x in 0 until bw) {
                val c = Color.HSVToColor(floatArrayOf(x * 360f / bw, 0.82f, 0.98f))
                for (y in 0 until bh) px[y * bw + x] = c
            }
            Bitmap.createBitmap(px, bw, bh, Bitmap.Config.ARGB_8888)
        }
        private val hueShader: BitmapShader by lazy {
            BitmapShader(hueWheelBmp, Shader.TileMode.REPEAT, Shader.TileMode.CLAMP)
        }
        private val hueMatrix = Matrix()
        private val padH = context.dp(14f)
        private val scroller = OverScroller(context)
        private val velocity = VelocityTracker.obtain()
        private var scroll = 0f
        private var lastX = 0f
        private var started = false
        private var touching = false
        private var animating = false
        private var darkTheme = Theme.isDark
        private val vibrator: Vibrator? =
            runCatching { ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator }.getOrNull()

        init { isFocusable = true; isClickable = true }

        /** 刻度震动：用系统振动器直接输出强度，避免部分机型忽略 View 触感反馈；strong=true 用于回零 */
        private fun hapticTick(strong: Boolean) {
            val v = vibrator
            if (v != null && v.hasVibrator()) {
                runCatching {
                    v.cancel()
                    val dur = if (strong) 30L else 8L
                    val amp = if (strong) 255 else 150
                    v.vibrate(VibrationEffect.createOneShot(dur, amp))
                }
                return
            }
            runCatching {
                performHapticFeedback(
                    if (strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.CLOCK_TICK,
                    HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                )
            }
        }

        fun refreshTheme() { darkTheme = Theme.isDark; invalidate() }

        private val settleRunnable = object : Runnable {
            override fun run() {
                if (scroller.computeScrollOffset()) {
                    applyScroll(scroller.currX.toFloat())
                    postOnAnimation(this)
                } else {
                    animating = false
                    finishAdjust()
                }
            }
        }

        fun configure(minVal: Float, maxVal: Float, quantStep: Float,
                      tick: Float, major: Float, holdZero: Float, releaseZero: Float, current: Float) {
            scroller.abortAnimation()
            removeCallbacks(settleRunnable)
            animating = false
            touching = false
            started = false
            velocity.clear()
            minV = minVal; maxV = maxVal; step = quantStep
            tickStep = tick; majorStep = major
            zeroHold = holdZero; zeroRelease = releaseZero
            value = current.coerceIn(minV, maxV)
            lastTickIdx = (value / tickStep).roundToInt()
            scroll = valueToScroll(value)
            invalidate()
        }

        fun setValue(v: Float, notify: Boolean = true) {
            val nv = v.coerceIn(minV, maxV)
            if (abs(nv - value) < 0.001f) return
            value = nv
            scroll = valueToScroll(value)
            invalidate()
            if (notify) onChange?.invoke(value)
        }

        fun cancelInteraction() {
            scroller.abortAnimation()
            removeCallbacks(settleRunnable)
            animating = false
            touching = false
            started = false
            velocity.clear()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            scroll = valueToScroll(value)
        }

        private fun maxScroll(): Float = max(1f, width - 2f * padH)
        private fun valueToScroll(v: Float): Float = maxScroll() * (v - minV) / (maxV - minV)

        private fun applyScroll(s: Float) {
            val maxS = maxScroll()
            val ns = s.coerceIn(0f, maxS)
            scroll = ns
            val raw = minV + ns / maxS * (maxV - minV)
            var q = (raw / step).roundToInt() * step
            if (abs(q) <= zeroHold) q = 0f
            if (abs(q - value) >= step * 0.5f) {
                val prev = value
                value = q
                invalidate()
                onChange?.invoke(q)
                val atZero = (q == 0f && prev != 0f) || (prev < 0f && q > 0f) || (prev > 0f && q < 0f)
                if (atZero) {
                    // 仅在回中到 0 时震动；经过整刻度不震动
                    hapticTick(true)
                    lastTickIdx = 0
                }
            }
        }

        private fun finishAdjust() {
            animating = false
            if (started) {
                started = false
                onChangeEnd?.invoke()
            }
        }

        private fun animateScrollTo(target: Float) {
            val d = (target - scroll).roundToInt()
            if (abs(d) <= 1) {
                applyScroll(target)
                finishAdjust()
                return
            }
            scroller.startScroll(scroll.roundToInt(), 0, d, 0, 160)
            animating = true
            postOnAnimation(settleRunnable)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h * 0.52f
            val range = maxV - minV
            val pxPerUnit = maxScroll() / range
            if (colorBand) {
                // 色带：固定铺满全宽的循环色相环，按当前色相值平移色环，中心固定刻度选色
                val scale = maxScroll() / hueWheelBmp.width
                val bmpXAtCenter = (value + 180f) / 360f * hueWheelBmp.width
                hueMatrix.reset()
                hueMatrix.setScale(scale, 1f)
                hueMatrix.postTranslate(cx - bmpXAtCenter * scale, 0f)
                hueShader.setLocalMatrix(hueMatrix)
                bandPaint.shader = hueShader
                val half = context.dp(5f)
                canvas.drawRoundRect(padH, cy - half, w - padH, cy + half, half, half, bandPaint)
                bandPaint.shader = null
            } else {
                // 只画量程内的刻度：最大刻度线以外的刻度直接不生成、不绘制
                val firstIdx = kotlin.math.ceil((minV - 0.001f) / tickStep).toInt()
                val lastIdx = kotlin.math.floor((maxV + 0.001f) / tickStep).toInt()
                val zeroColor = if (darkTheme) 0xCCFFFFFF.toInt() else 0xCC000000.toInt()
                val tickColor = if (darkTheme) 0x66FFFFFF else 0x55000000
                for (i in firstIdx..lastIdx) {
                    val tv = i * tickStep
                    val x = cx + (tv - value) * pxPerUnit
                    if (x < -context.dp(6f) || x > w + context.dp(6f)) continue
                    paint.strokeCap = Paint.Cap.ROUND
                    if (abs(tv) < 0.001f) {
                        // 0 刻度：随刻度尺移动的明显长竖线（与中心生效刻度区分）
                        paint.color = zeroColor
                        paint.strokeWidth = context.dp(1.6f)
                        val half = context.dp(6.5f)
                        canvas.drawLine(x, cy - half, x, cy + half, paint)
                    } else {
                        paint.color = tickColor
                        paint.strokeWidth = context.dp(1.1f)
                        val half = context.dp(4f)
                        canvas.drawLine(x, cy - half, x, cy + half, paint)
                    }
                }
            }
            // 中心固定生效刻度
            paint.color = accent
            paint.strokeWidth = context.dp(2.4f)
            paint.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(cx, cy - context.dpi(11f), cx, cy + context.dpi(11f), paint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    scroller.abortAnimation()
                    removeCallbacks(settleRunnable)
                    animating = false
                    touching = true
                    lastX = event.x
                    velocity.clear()
                    velocity.addMovement(event)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!touching) return true
                    velocity.addMovement(event)
                    val dx = event.x - lastX
                    if (abs(dx) >= 0.5f) {
                        lastX = event.x
                        if (!started) {
                            started = true
                            onChangeStart?.invoke()
                        }
                        applyScroll(scroll - dx)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!touching) return true
                    touching = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    // 快速拖动时最后一段位移可能只落在 UP 事件里：补上，避免松手丢位移
                    val dx = event.x - lastX
                    if (abs(dx) >= 0.5f) {
                        lastX = event.x
                        if (!started) {
                            started = true
                            onChangeStart?.invoke()
                        }
                        applyScroll(scroll - dx)
                    }
                    if (!started) {
                        performClick()
                        return true
                    }
                    // 不做惯性甩动：松手即停在手指位置；靠近 0 时平滑吸附到 0
                    val snapTarget = if (abs(value) <= zeroRelease) valueToScroll(0f) else null
                    if (snapTarget != null) {
                        animateScrollTo(snapTarget)
                    } else {
                        finishAdjust()
                    }
                    performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (touching) {
                        touching = false
                        scroller.abortAnimation()
                        removeCallbacks(settleRunnable)
                        animating = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                        finishAdjust()
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                    if (touching) {
                        touching = false
                        scroller.abortAnimation()
                        removeCallbacks(settleRunnable)
                        animating = false
                        finishAdjust()
                    }
                }
            }
            return true
        }
    }

    private inner class EditPreviewView(ctx: Context) : View(ctx) {
        private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (Theme.isDark) Color.WHITE else 0xE6000000.toInt()
            style = Paint.Style.STROKE
            strokeWidth = context.dp(2f)
            strokeJoin = Paint.Join.MITER
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (Theme.isDark) 0xAAFFFFFF.toInt() else 0x88000000.toInt()
            style = Paint.Style.STROKE
            strokeWidth = context.dp(1f)
        }
        private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (Theme.isDark) 0x99000000.toInt() else 0x8CFFFFFF.toInt()
            style = Paint.Style.FILL
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (Theme.isDark) Color.WHITE else 0xE6000000.toInt()
            style = Paint.Style.STROKE
            strokeWidth = context.dp(4f)
            strokeCap = Paint.Cap.ROUND
        }
        private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt(); style = Paint.Style.FILL }
        private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = context.dp(13f); typeface = tfMedium; textAlign = Paint.Align.CENTER
        }

        // 裁切拖拽状态：命中/偏移/吸附/固定比例缩放逻辑来自 CanHub CropWindowMoveHandler
        private val cropTouch = CanHubCropTouch(ctx)
        private var dragging = false

        // 裁切预览的自动适配变换：base 屏幕坐标 → 显示坐标（scale + translate）
        private var cropViewScale = 1f
        private var cropViewTx = 0f
        private var cropViewTy = 0f
        private var cropFitAnim: ValueAnimator? = null
        private val cropFitIdle = Runnable { fitCropAnimated() }
        // 裁剪框外遮罩：调整中轻（露出全屏图片），静置适配后变重（框外几乎不透视）
        private var cropDimT = 1f
        private var cropDimAnim: ValueAnimator? = null
        private var rulerActive = false
        private var cropPinching = false
        private var cropOverShrink = 0f
        private var cropOverAnim: ValueAnimator? = null
        private var pinchStartDist = 1f
        private var pinchStartCrop = CropState()
        private var pinchStartS = 1f
        private var pinchStartTx = 0f
        private var pinchStartTy = 0f
        private var pinchStartFocusX = 0f
        private var pinchStartFocusY = 0f
        private val pinchViewport = RectF()
        // 单指平移图片：裁剪框屏幕位置不动，图片在框下跟手平移
        private var cropPanning = false
        private var panStartCrop = CropState()
        private var panViewport = RectF()
        private var panStartX = 0f
        private var panStartY = 0f

        // 当前帧的“正立图 → 屏幕”基础适配参数（不包含拉直放大）
        private var fitScale = 1f
        private var fitTx = 0f
        private var fitTy = 0f
        private var orientW = 1f
        private var orientH = 1f

        // 滤镜模式长按对比
        private var downX = 0f
        private var downY = 0f
        private var moved = false
        private val compareHold = Runnable {
            if (tab != EditTab.CROP && compareActive() && !moved && !comparing && !zoomMulti) {
                setComparing(true)
            }
        }

        /** 背板发生结构性变化（遮罩档位、缩放结束、裁剪适配等）时通知外层刷新玻璃衬底 */
        var onBackdropDirty: (() -> Unit)? = null

        // 滤镜预览双指缩放 / 放大后单指平移
        private var zoomScale = 1f
        private var zoomTx = 0f
        private var zoomTy = 0f
        private var zoomMulti = false
        // 连续缩放：raw>=1 直接映射；raw<1 只做最小适配下方的阻尼回弹，不设其他档位
        private var rawZoomScale = 1f
        private var zoomSettleAnim: ValueAnimator? = null

        private fun softZoom(raw: Float): Float =
            if (raw >= 1f) raw.coerceAtMost(maxZoom)
            else (1f - dampedUnderShrink(1f - raw)).coerceAtLeast(0.7f)

        // 放大后的 1:1 高清细节补丁（从原图解码当前可见区域并套同一滤镜）
        private var srcW = 0
        private var srcH = 0
        private var detailBmp: Bitmap? = null
        private var detailSrc: Rect? = null
        private var detailReqSeq = 0
        private var detailShownSeq = -1
        private var lastDetailKey = ""
        private var detailRaw = false
        private var detailOwned = true
        // 三路影调拖动：同一视口的高清瓦片会话，几何只请求一次，后续只换影调参数
        private var toneDragging = false
        private var toneSessionActive = false
        private val detailRefresh = Runnable { requestDetailNow() }
        private var lastSingleX = 0f
        private var lastSingleY = 0f
        private var lastFocusX = 0f
        private var lastFocusY = 0f
        private val maxZoom = 64f
        // 进入三路影调时的区域提示：对应分区的像素做反色，短暂停留后快速淡出；按住分区按钮时持续显示
        private val zoneHintPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        private var zoneHintBmp: Bitmap? = null
        private var zoneHintSrc: Bitmap? = null
        private var zoneHintZone = 0
        private var zoneHintAlpha = 0f
        private var zoneHintAnim: ValueAnimator? = null
        private val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                zoomMulti = true
                moved = true
                main.removeCallbacks(compareHold)
                if (comparing) setComparing(false)
                cancelZoomSettle()
                if (zoomScale < 1f) { zoomScale = 1f; zoomTx = 0f; zoomTy = 0f }
                rawZoomScale = zoomScale.coerceAtLeast(1f)
                beginZoomUiFade(rawZoomScale)
                lastFocusX = detector.focusX
                lastFocusY = detector.focusY
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val dest = filterPreviewArea()
                val focusX = detector.focusX
                val focusY = detector.focusY
                val factor = detector.scaleFactor.coerceIn(0.5f, 2f)
                val oldScale = zoomScale
                val newRaw = (rawZoomScale * factor).coerceIn(0.2f, maxZoom)
                val newScale = softZoom(newRaw)
                rawZoomScale = newRaw
                val applied = if (oldScale > 0.0001f) newScale / oldScale else 1f
                if (applied != 1f) {
                    // 以双指焦点为中心连续缩放，全程无档位吸附
                    val fx = focusX - dest.centerX()
                    val fy = focusY - dest.centerY()
                    zoomTx = fx - (fx - zoomTx) * applied
                    zoomTy = fy - (fy - zoomTy) * applied
                    zoomScale = newScale
                }
                // 双指整体移动时同步平移
                zoomTx += focusX - lastFocusX
                zoomTy += focusY - lastFocusY
                lastFocusX = focusX
                lastFocusY = focusY
                clampFilterZoom()
                updateZoomUiFade(rawZoomScale)
                invalidate()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                // 两指中先抬起一指时仍可能有手指留在屏上，回弹统一等最后一指抬起（ACTION_UP）
                if (zoomScale >= 1f) {
                    rawZoomScale = zoomScale
                    clampFilterZoom()
                    scheduleDetailRefresh()
                    onBackdropDirty?.invoke()
                }
                invalidate()
            }
        })

        private fun cancelZoomSettle() {
            zoomSettleAnim?.cancel()
            zoomSettleAnim = null
        }

        /** 松手后在最小适配下方回弹；连续过渡到 1，不设额外吸附档位 */
        private fun settleZoomToFit() {
            cancelZoomSettle()
            val fromScale = zoomScale
            val fromTx = zoomTx
            val fromTy = zoomTy
            val fromRaw = rawZoomScale
            if (fromScale >= 0.9995f && abs(fromTx) < 0.5f && abs(fromTy) < 0.5f) {
                resetFilterZoom()
                return
            }
            val a = ValueAnimator.ofFloat(0f, 1f)
            a.duration = 260L
            a.interpolator = Curves.Spring
            a.addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                zoomScale = fromScale + (1f - fromScale) * t
                rawZoomScale = fromRaw + (1f - fromRaw) * t
                zoomTx = fromTx * (1f - t)
                zoomTy = fromTy * (1f - t)
                clampFilterZoom()
                invalidate()
            }
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (zoomSettleAnim === animation) {
                        zoomSettleAnim = null
                        resetFilterZoom()
                        onBackdropDirty?.invoke()
                    }
                }
            })
            zoomSettleAnim = a
            a.start()
        }

        fun refreshTheme() {
            val dark = Theme.isDark
            borderPaint.color = if (dark) Color.WHITE else 0xE6000000.toInt()
            gridPaint.color = if (dark) 0xAAFFFFFF.toInt() else 0x88000000.toInt()
            applyCropDimColor()
            handlePaint.color = if (dark) Color.WHITE else 0xE6000000.toInt()
            invalidate()
        }

        private fun applyCropDimColor() {
            val t = cropDimT.coerceIn(0f, 1f)
            dimPaint.color = if (Theme.isDark) {
                Color.argb((0x66 + (0xE0 - 0x66) * t).toInt(), 0, 0, 0)
            } else {
                Color.argb((0x80 + (0xF2 - 0x80) * t).toInt(), 255, 255, 255)
            }
        }

        private fun cancelCropDimAnim() {
            cropDimAnim?.cancel()
            cropDimAnim = null
        }

        private fun animateCropDim(target: Float, duration: Long) {
            cancelCropDimAnim()
            val from = cropDimT
            if (abs(target - from) < 0.001f) {
                cropDimT = target
                applyCropDimColor()
                invalidate()
                onBackdropDirty?.invoke()
                return
            }
            val a = ValueAnimator.ofFloat(from, target)
            a.duration = duration
            a.interpolator = Curves.Decel
            a.addUpdateListener { anim ->
                cropDimT = anim.animatedValue as Float
                applyCropDimColor()
                invalidate()
            }
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (cropDimAnim === animation) {
                        cropDimAnim = null
                        onBackdropDirty?.invoke()
                    }
                }
            })
            cropDimAnim = a
            a.start()
            onBackdropDirty?.invoke()
        }

        /** 手势或刻度开始：遮罩立刻变轻，全屏图片透出；UI 元素悬浮在图上 */
        fun setCropAdjusting() {
            cancelCropFitAnim()
            animateCropDim(0f, 110L)
        }

        fun setCropRulerActive(active: Boolean) {
            rulerActive = active
            if (active) {
                cancelCropFitAnim()
                animateCropDim(0f, 110L)
            }
            invalidate()
        }

        /** 切进裁剪页 / 打开编辑页时直接呈静置态：框外重遮罩 */
        fun enterCropIdleMask() {
            cancelCropDimAnim()
            cropDimT = 1f
            applyCropDimColor()
            invalidate()
            onBackdropDirty?.invoke()
        }

        fun resetFilterZoom() {
            val had = zoomScale != 1f || zoomTx != 0f || zoomTy != 0f || zoomMulti || comparing ||
                zoomSettleAnim != null || rawZoomScale != 1f
            cancelZoomSettle()
            zoomScale = 1f
            zoomTx = 0f
            zoomTy = 0f
            zoomMulti = false
            rawZoomScale = 1f
            main.removeCallbacks(compareHold)
            comparing = false
            resetDetail()
            if (had) {
                invalidate()
                onBackdropDirty?.invoke()
            }
        }

        fun setSourceSize(w: Int, h: Int) {
            if (srcW == w && srcH == h) return
            srcW = w; srcH = h
            resetDetail()
        }

        fun setComparing(show: Boolean) {
            if (tab == EditTab.CROP) return
            if (show && !compareActive()) return
            if (comparing == show) return
            comparing = show
            if (show) {
                main.removeCallbacks(compareHold)
                if (!compareBaseReady) prepareCompareBaseline()
                runCatching { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
            }
            resetDetail()
            if (needsDetailPatch()) scheduleDetailRefresh()
            invalidate()
        }

        fun onFilterSwitched() {
            resetDetail()
            if (needsDetailPatch()) scheduleDetailRefresh()
        }

        fun isToneDragging(): Boolean = toneDragging

        /**
         * 影调参数变化（final=false 为手指按住持续调节）：
         * 若当前视口需要高清补丁，则开启/沿用一次视口高清瓦片会话，保留上一帧补丁直到新帧覆盖，
         * 由 ViewerActivity 在每次参数变化时只重套影调，避免每帧重新解码原图。
         */
        fun onToneChanged(final: Boolean) {
            if (final) {
                toneDragging = false
                toneSessionActive = false
                main.removeCallbacks(detailRefresh)
                if (!needsDetailPatch()) resetDetail()
                return
            }
            toneDragging = true
            main.removeCallbacks(detailRefresh)
            if (!needsDetailPatch()) {
                if (detailBmp != null || toneSessionActive) resetDetail()
                return
            }
            if (!toneSessionActive) {
                if (requestToneSessionGeometry()) toneSessionActive = true
            }
        }

        private fun stopZoneHintAnim() {
            val a = zoneHintAnim
            zoneHintAnim = null
            a?.cancel()
        }

        private fun prepareToneZoneHint(zone: Int) {
            val z = zone.coerceIn(0, 2)
            stopZoneHintAnim()
            if (zoneHintZone != z) {
                zoneHintBmp?.takeIf { !it.isRecycled }?.recycle()
                zoneHintBmp = null
                zoneHintSrc = null
            }
            zoneHintZone = z
            zoneHintAlpha = 1f
            invalidate()
        }

        private fun fadeToneZoneHint(startDelay: Long) {
            stopZoneHintAnim()
            val from = zoneHintAlpha
            if (from <= 0.001f) {
                zoneHintAlpha = 0f
                zoneHintBmp?.takeIf { !it.isRecycled }?.recycle()
                zoneHintBmp = null
                zoneHintSrc = null
                invalidate()
                return
            }
            val a = ValueAnimator.ofFloat(from, 0f)
            a.startDelay = startDelay
            a.duration = 380L
            a.interpolator = Curves.Decel
            a.addUpdateListener { anim ->
                zoneHintAlpha = anim.animatedValue as Float
                invalidate()
            }
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (zoneHintAnim === animation) {
                        zoneHintAnim = null
                        zoneHintAlpha = 0f
                        zoneHintBmp?.takeIf { !it.isRecycled }?.recycle()
                        zoneHintBmp = null
                        zoneHintSrc = null
                        invalidate()
                    }
                }
            })
            zoneHintAnim = a
            a.start()
        }

        /** 进入影调页或切换分区时，短暂反色标出当前影调实际作用的像素区域 */
        fun showToneZoneHint(zone: Int) {
            prepareToneZoneHint(zone)
            fadeToneZoneHint(340L)
        }

        /** 按住阴影 / 中间调 / 高光按钮期间：反色区域持续显示，不自动淡出 */
        fun holdToneZoneHint(zone: Int) {
            prepareToneZoneHint(zone)
        }

        /** 松手：停留一小段可读时间后淡出 */
        fun releaseToneZoneHint() {
            fadeToneZoneHint(300L)
        }

        fun cancelToneZoneHint() {
            stopZoneHintAnim()
            zoneHintAlpha = 0f
            zoneHintBmp?.takeIf { !it.isRecycled }?.recycle()
            zoneHintBmp = null
            zoneHintSrc = null
            invalidate()
        }

        private fun zoneSmoother(e0: Float, e1: Float, x: Float): Float {
            val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
            return t * t * t * (t * (t * 6f - 15f) + 10f)
        }

        /** 按与成片相同的 C2 三区权重生成低分辨率分区蒙版：白色 + 权重透明度，配合 DIFFERENCE 只做反色、不染色 */
        private fun buildToneZoneMask(src: Bitmap, zone: Int): Bitmap? {
            if (src.isRecycled || src.width <= 0 || src.height <= 0) return null
            val maxSide = 144
            val sc = min(1f, maxSide.toFloat() / max(src.width, src.height))
            val mw = max(1, (src.width * sc).roundToInt())
            val mh = max(1, (src.height * sc).roundToInt())
            // 统一落到低分辨率 ARGB_8888 再取像素：预览可能是 RGBA_F16 线性 HDR，直接 getPixels 兼容性不稳
            val small = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
            Canvas(small).drawBitmap(
                src, null, Rect(0, 0, mw, mh),
                Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            )
            val px = IntArray(mw * mh)
            small.getPixels(px, 0, mw, 0, 0, mw, mh)
            if (!small.isRecycled) small.recycle()
            val lin = FloatArray(256) { i ->
                val v = i / 255f
                if (v <= 0.04045f) v / 12.92f else Math.pow(((v + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
            }
            val maxAlpha = 255
            for (i in px.indices) {
                val c = px[i]
                val r = lin[(c shr 16) and 255]
                val g = lin[(c shr 8) and 255]
                val b = lin[c and 255]
                val l_ = Math.cbrt((0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b).toDouble()).toFloat()
                val m_ = Math.cbrt((0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b).toDouble()).toFloat()
                val s_ = Math.cbrt((0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b).toDouble()).toFloat()
                val L = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_
                val t1 = zoneSmoother(0.30f, 0.46f, L)
                val t2 = zoneSmoother(0.60f, 0.76f, L)
                val w = when (zone) {
                    0 -> 1f - t1
                    1 -> t1 * (1f - t2)
                    else -> t1 * t2
                }
                val a = (w * maxAlpha).roundToInt().coerceIn(0, 255)
                px[i] = if (a <= 1) 0 else (a shl 24) or 0x00FFFFFF
            }
            val out = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
            out.setPixels(px, 0, mw, 0, 0, mw, mh)
            return out
        }

        private fun drawToneZoneHint(canvas: Canvas, src: Bitmap, m: Matrix) {
            if (zoneHintAlpha <= 0.001f || comparing) return
            if (zoneHintSrc !== src || zoneHintBmp == null || zoneHintBmp?.isRecycled == true) {
                zoneHintBmp?.takeIf { !it.isRecycled }?.recycle()
                zoneHintBmp = buildToneZoneMask(src, zoneHintZone)
                zoneHintSrc = src
            }
            val mask = zoneHintBmp ?: return
            // m 是按原图像素尺寸建立的；蒙版已降采样，需把蒙版四角映射到原图四角的屏幕位置
            val dstPts = floatArrayOf(
                0f, 0f, src.width.toFloat(), 0f,
                src.width.toFloat(), src.height.toFloat(), 0f, src.height.toFloat()
            )
            m.mapPoints(dstPts)
            val srcPts = floatArrayOf(
                0f, 0f, mask.width.toFloat(), 0f,
                mask.width.toFloat(), mask.height.toFloat(), 0f, mask.height.toFloat()
            )
            val mm = Matrix()
            if (!mm.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) return
            zoneHintPaint.alpha = (zoneHintAlpha * 255f).roundToInt().coerceIn(0, 255)
            // 用 DIFFERENCE 对蒙版覆盖的现有画面直接反色，边界按权重平滑过渡，不叠加任何色调
            zoneHintPaint.blendMode = BlendMode.DIFFERENCE
            canvas.drawBitmap(mask, mm, zoneHintPaint)
            zoneHintPaint.blendMode = null
        }

        fun resetDetail() {
            main.removeCallbacks(detailRefresh)
            toneDragging = false
            toneSessionActive = false
            detailReqSeq++
            detailShownSeq = -1
            lastDetailKey = ""
            if (detailOwned) detailBmp?.takeIf { !it.isRecycled }?.recycle()
            detailBmp = null
            detailSrc = null
            detailRaw = false
            detailOwned = true
            onDetailCancel?.invoke()
        }

        fun acceptDetail(bmp: Bitmap?, src: Rect, dstW: Int, dstH: Int, seq: Int, raw: Boolean, owned: Boolean = true) {
            if (bmp == null) return
            if (seq != detailReqSeq || !isDetailTab() || !isOpen() ||
                (tab != EditTab.CROP && !needsDetailPatch())) {
                if (owned && !bmp.isRecycled) bmp.recycle()
                return
            }
            if (detailOwned) detailBmp?.takeIf { !it.isRecycled && it !== bmp }?.recycle()
            detailBmp = bmp
            detailOwned = owned
            detailSrc = Rect(src)
            detailShownSeq = seq
            detailRaw = raw
            invalidate()
        }

        /**
         * 滤镜 / 影调页是否需要 1:1 原图补丁：看的是「当前预览像素被放大多少倍」，
         * 而不是单看双指 zoomScale。裁剪框选得很小后，zoomScale 仍是 1，但低分辨率裁切预览
         * 已经被铺满屏幕放大数倍，同样要请求原图补丁，否则裁剪后预览会发糊。
         */
        private fun needsDetailPatch(): Boolean {
            if (!isOpen() || comparing) return false
            if (tab != EditTab.FILTER && !tab.isToneAdjust) return false
            if (srcW <= 0 || srcH <= 0) return false
            val dest = filterPreviewArea()
            if (dest.width() <= 1f || dest.height() <= 1f) return false
            val o = CropMath.orientedSize(srcW, srcH, crop.quarter)
            val outSz = CropMath.outputSize(crop, o[0], o[1])
            val outW = outSz[0].toFloat()
            val outH = outSz[1].toFloat()
            if (outW <= 0f || outH <= 0f) return false
            val cropped = filterPreviewBmp?.takeIf { !it.isRecycled }
            if (cropped != null) {
                // 裁切后的滤镜预览：屏幕像素 / 预览像素 = fit * zoomScale
                val fit = filterFit(dest, cropped.width.toFloat(), cropped.height.toFloat())[0]
                if (fit * zoomScale <= 1.12f) return false
                // 预览本身已接近原图分辨率时没有更高细节可补
                return cropped.width < outW * 0.98f || cropped.height < outH * 0.98f
            }
            // 无滤镜预览时按完整底图 + 裁切矩阵显示：同样按「底图像素被放大多少倍」判断
            val bmp = displayBmp()?.takeIf { !it.isRecycled } ?: return false
            val oBase = CropMath.orientedSize(bmp.width, bmp.height, crop.quarter)
            // 底图已接近原图分辨率时没有更高细节可补
            if (oBase[0] >= o[0] * 0.98f && oBase[1] >= o[1] * 0.98f) return false
            val szBase = CropMath.outputSize(crop, oBase[0], oBase[1])
            val fit = min(
                dest.width() / szBase[0].coerceAtLeast(1).toFloat(),
                dest.height() / szBase[1].coerceAtLeast(1).toFloat()
            )
            return fit * zoomScale > 1.12f
        }

        fun scheduleDetailRefresh() {
            // 影调拖动期间由连续影调瓦片会话接管，避免 140ms 防抖把高清补丁清掉
            if (toneDragging) return
            main.removeCallbacks(detailRefresh)
            val need = isOpen() && (tab == EditTab.CROP || needsDetailPatch())
            if (need) main.postDelayed(detailRefresh, if (comparing) 30L else 140L)
            else if (isOpen() && tab != EditTab.CROP) resetDetail()
        }

        /** 按当前裁剪 / 缩放 / 平移反算屏幕可见区域对应的原图块与目标像素尺寸 */
        private fun computeDetailShot(toneFast: Boolean = false): DetailShot? {
            val dest = filterPreviewArea()
            if (dest.width() <= 1f || dest.height() <= 1f) return null
            val cropSnap = crop
            val o = CropMath.orientedSize(srcW, srcH, cropSnap.quarter)
            val outSz = CropMath.outputSize(cropSnap, o[0], o[1])
            val outW = outSz[0].toFloat(); val outH = outSz[1].toFloat()
            if (outW <= 0f || outH <= 0f) return null
            val ff = filterFit(dest, outW, outH)
            val fit = ff[0]; val tx = ff[1]; val ty = ff[2]
            val screenOut = Matrix()
            screenOut.postScale(fit, fit)
            screenOut.postTranslate(tx, ty)
            screenOut.postScale(zoomScale, zoomScale, dest.centerX(), dest.centerY())
            screenOut.postTranslate(zoomTx, zoomTy)
            val invScreen = Matrix()
            if (!screenOut.invert(invScreen)) return null
            // 只补实际可见区域：未放大时画面被限制在中间预览区，放大后才铺满整屏
            val visible = if (zoomScale > 1.0005f) fullScreenArea() else filterPreviewArea()
            val outPts = floatArrayOf(
                visible.left, visible.top, visible.right, visible.top,
                visible.right, visible.bottom, visible.left, visible.bottom
            )
            invScreen.mapPoints(outPts)
            val ox0 = max(0f, min(min(outPts[0], outPts[2]), min(outPts[4], outPts[6]))).coerceAtMost(outW)
            val ox1 = min(outW, max(max(outPts[0], outPts[2]), max(outPts[4], outPts[6]))).coerceAtLeast(ox0)
            val oy0 = max(0f, min(min(outPts[1], outPts[3]), min(outPts[5], outPts[7]))).coerceAtMost(outH)
            val oy1 = min(outH, max(max(outPts[1], outPts[3]), max(outPts[5], outPts[7]))).coerceAtLeast(oy0)
            if (ox1 - ox0 < 1f || oy1 - oy0 < 1f) return null

            val orientM = CropMath.sourceToOrientedMatrix(srcW, srcH, cropSnap.quarter, cropSnap.flipH)
            val outM = CropMath.orientedToOutputMatrix(cropSnap, o[0], o[1])
            val srcToOut = Matrix()
            srcToOut.setConcat(outM, orientM)
            val invOut = Matrix()
            if (!srcToOut.invert(invOut)) return null
            val srcPts = floatArrayOf(ox0, oy0, ox1, oy0, ox1, oy1, ox0, oy1)
            invOut.mapPoints(srcPts)
            var sx0 = min(min(srcPts[0], srcPts[2]), min(srcPts[4], srcPts[6]))
            var sx1 = max(max(srcPts[0], srcPts[2]), max(srcPts[4], srcPts[6]))
            var sy0 = min(min(srcPts[1], srcPts[3]), min(srcPts[5], srcPts[7]))
            var sy1 = max(max(srcPts[1], srcPts[3]), max(srcPts[5], srcPts[7]))
            // 影调拖动期间视口不动，只需留少量边缘余量；同时按 1:1 屏幕像素出块，避免无效超采样
            val margin = if (toneFast) 0.04f else 0.10f
            val mx = (sx1 - sx0) * margin + 4f
            val my = (sy1 - sy0) * margin + 4f
            sx0 = (sx0 - mx).coerceIn(0f, srcW - 1f)
            sx1 = (sx1 + mx).coerceIn(sx0 + 1f, srcW.toFloat())
            sy0 = (sy0 - my).coerceIn(0f, srcH - 1f)
            sy1 = (sy1 + my).coerceIn(sy0 + 1f, srcH.toFloat())
            val rect = Rect(floor(sx0).toInt().coerceIn(0, srcW - 1),
                floor(sy0).toInt().coerceIn(0, srcH - 1),
                ceil(sx1).toInt().coerceIn(1, srcW),
                ceil(sy1).toInt().coerceIn(1, srcH))
            if (rect.width() <= 0 || rect.height() <= 0) return null

            val srcToScreen = Matrix()
            srcToScreen.setConcat(outM, orientM)
            srcToScreen.postConcat(screenOut)
            val mv = FloatArray(9)
            srcToScreen.getValues(mv)
            val pxScale = max(hypot(mv[0], mv[3]), hypot(mv[1], mv[4]))
            val over = if (toneFast) 1.0f else 1.12f
            val needW = rect.width() * pxScale * over
            val needH = rect.height() * pxScale * over
            val cap = (max(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 1.25f)
                .coerceIn(2176f, 4096f)
            var k = min(1f, cap / max(needW, needH))
            if (needW > 0f) k = min(k, rect.width() / needW)
            if (needH > 0f) k = min(k, rect.height() / needH)
            val dstW = max(1, (needW * k).roundToInt())
            val dstH = max(1, (needH * k).roundToInt())
            return DetailShot(rect, dstW, dstH)
        }

        private fun requestDetailNow() {
            if (tab == EditTab.CROP) {
                requestCropDetailNow()
                return
            }
            // 对比态使用进入编辑时的快照，不请求原图补丁，避免放大后又露出最开始的图
            if (comparing) return
            if ((tab != EditTab.FILTER && !tab.isToneAdjust) || !isOpen()) return
            if (!needsDetailPatch()) return
            val shot = computeDetailShot() ?: return
            val key = "flt|${selection}|${intensity}|${tone.encode()}|${crop}|" +
                "${shot.src.left},${shot.src.top},${shot.src.right},${shot.src.bottom}|${shot.dw}x${shot.dh}"
            if (key == lastDetailKey) return
            val cb = onDetailRequest ?: return
            lastDetailKey = key
            val seq = ++detailReqSeq
            cb(shot.src, shot.dw, shot.dh, seq, false)
        }

        /** 影调拖动会话只申请一次视口几何；后续帧由 Activity 直接对缓存底片重套影调 */
        private fun requestToneSessionGeometry(): Boolean {
            if (comparing) return false
            if ((tab != EditTab.FILTER && !tab.isToneAdjust) || !isOpen()) return false
            if (!needsDetailPatch()) return false
            val shot = computeDetailShot(toneFast = true) ?: return false
            val key = "tone|${selection}|${intensity}|${crop}|" +
                "${shot.src.left},${shot.src.top},${shot.src.right},${shot.src.bottom}|${shot.dw}x${shot.dh}"
            val cb = onDetailRequest ?: return false
            lastDetailKey = key
            val seq = ++detailReqSeq
            cb(shot.src, shot.dw, shot.dh, seq, false)
            return true
        }

        /**
         * 裁剪页 1:1 细节补丁：裁剪框被放大（cropViewScale 变大）或双指放大图片时，
         * 按当前屏幕可见区域反算原图坐标，解码对应原图补丁叠在预览上，还原原始细节。
         */
        private fun requestCropDetailNow() {
            if (tab != EditTab.CROP || !isOpen()) return
            val src = displayBmp()?.takeIf { !it.isRecycled } ?: return
            if (srcW <= 0 || srcH <= 0) return
            if (cropPinching || cropPanning || dragging || rulerActive) return
            // 底图本身已是原始分辨率时没有更高细节可解，跳过
            val kx = src.width.toFloat() / srcW
            val ky = src.height.toFloat() / srcH
            if (kx >= 0.98f && ky >= 0.98f) return
            val baseFrame = cropFrameScreen() ?: return
            val frame = mapBaseRect(baseFrame)
            val baseTotal = cropTotalMatrix(src, frame)
            val bv = FloatArray(9)
            baseTotal.getValues(bv)
            val pxScaleBase = max(hypot(bv[0], bv[3]), hypot(bv[1], bv[4]))
            // 只有底图被明显放大到超过 1:1 才需要补丁
            if (pxScaleBase < 1.12f) return
            val origToScreen = Matrix()
            origToScreen.setScale(src.width.toFloat() / srcW, src.height.toFloat() / srcH)
            origToScreen.postConcat(baseTotal)
            val invScreen = Matrix()
            if (!origToScreen.invert(invScreen)) return
            val full = fullScreenArea()
            val pts = floatArrayOf(
                full.left, full.top, full.right, full.top,
                full.right, full.bottom, full.left, full.bottom
            )
            invScreen.mapPoints(pts)
            var sx0 = min(min(pts[0], pts[2]), min(pts[4], pts[6]))
            var sx1 = max(max(pts[0], pts[2]), max(pts[4], pts[6]))
            var sy0 = min(min(pts[1], pts[3]), min(pts[5], pts[7]))
            var sy1 = max(max(pts[1], pts[3]), max(pts[5], pts[7]))
            if (sx1 - sx0 < 1f || sy1 - sy0 < 1f) return
            val mx = (sx1 - sx0) * 0.10f + 6f
            val my = (sy1 - sy0) * 0.10f + 6f
            sx0 = (sx0 - mx).coerceIn(0f, srcW - 1f)
            sx1 = (sx1 + mx).coerceIn(sx0 + 1f, srcW.toFloat())
            sy0 = (sy0 - my).coerceIn(0f, srcH - 1f)
            sy1 = (sy1 + my).coerceIn(sy0 + 1f, srcH.toFloat())
            val rect = Rect(
                floor(sx0).toInt().coerceIn(0, srcW - 1),
                floor(sy0).toInt().coerceIn(0, srcH - 1),
                ceil(sx1).toInt().coerceIn(1, srcW),
                ceil(sy1).toInt().coerceIn(1, srcH)
            )
            if (rect.width() <= 0 || rect.height() <= 0) return
            val ov = FloatArray(9)
            origToScreen.getValues(ov)
            val pxScaleOrig = max(hypot(ov[0], ov[3]), hypot(ov[1], ov[4]))
            val needW = rect.width() * pxScaleOrig * 1.12f
            val needH = rect.height() * pxScaleOrig * 1.12f
            val cap = (max(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 1.25f)
                .coerceIn(2176f, 4096f)
            var k = min(1f, cap / max(needW, needH))
            if (needW > 0f) k = min(k, rect.width() / needW)
            if (needH > 0f) k = min(k, rect.height() / needH)
            val dstW = max(1, (needW * k).roundToInt())
            val dstH = max(1, (needH * k).roundToInt())
            val wantRaw = (selection <= 0 || intensity <= 0) && tone.isNeutral
            val key = "crop|${if (wantRaw) "raw" else "flt"}|${selection}|${intensity}|${tone.encode()}|${crop}|" +
                "${rect.left},${rect.top},${rect.right},${rect.bottom}|${dstW}x${dstH}"
            if (key == lastDetailKey) return
            val cb = onDetailRequest ?: return
            lastDetailKey = key
            val seq = ++detailReqSeq
            cb(rect, dstW, dstH, seq, wantRaw)
        }

        /** 裁剪页当前显示用的 底图正立坐标 → 屏幕坐标 矩阵（与 drawCropEditor 完全一致） */
        private fun cropTotalMatrix(src: Bitmap, frame: RectF): Matrix {
            val o = CropMath.orientedSize(src.width, src.height, crop.quarter)
            val cropPx = CropMath.cropPx(crop, o[0], o[1])
            val orientM = CropMath.sourceToOrientedMatrix(src.width, src.height, crop.quarter, crop.flipH)
            // 裁剪编辑视图按「裁剪框在正立图中的像素坐标」绘制，不能用真实输出分辨率的小画布矩阵
            val outM = CropMath.orientedToCropSpaceMatrix(crop, o[0], o[1])
            val cropLeftPx = fitTx + cropPx.left * fitScale
            val cropTopPx = fitTy + cropPx.top * fitScale
            val toScreen = Matrix()
            toScreen.postScale(fitScale, fitScale)
            toScreen.postTranslate(cropLeftPx, cropTopPx)
            toScreen.postScale(cropViewScale, cropViewScale)
            toScreen.postTranslate(cropViewTx, cropViewTy)
            val totalOrient = Matrix()
            totalOrient.setConcat(outM, orientM)
            val total = Matrix()
            total.setConcat(toScreen, totalOrient)
            if (cropOverShrink > 0.0005f) {
                val k = 1f - cropOverShrink
                total.postScale(k, k, frame.centerX(), frame.centerY())
            }
            return total
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (tab != EditTab.CROP) return handleFilterTouch(event)
            return handleCropTouch(event)
        }

        private fun handleFilterTouch(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y; moved = false
                    zoomMulti = false
                    lastSingleX = event.x; lastSingleY = event.y
                    main.removeCallbacks(compareHold)
                    main.postDelayed(compareHold, 300L)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    zoomMulti = true
                    moved = true
                    main.removeCallbacks(compareHold)
                    if (comparing) setComparing(false)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount >= 2) {
                        moved = true
                        main.removeCallbacks(compareHold)
                        return true
                    }
                    val slop = context.dp(8f)
                    val dist = hypot(event.x - downX, event.y - downY)
                    if (zoomScale > 1.0005f) {
                        // 放大后：静止按住仍要能触发原图对比；超过 slop 才进入拖动/退出对比
                        if (comparing) {
                            if (dist > slop) {
                                setComparing(false)
                                moved = true
                                main.removeCallbacks(compareHold)
                            } else {
                                lastSingleX = event.x; lastSingleY = event.y
                            }
                        } else if (!moved && dist <= slop) {
                            lastSingleX = event.x; lastSingleY = event.y
                        } else {
                            main.removeCallbacks(compareHold)
                            moved = true
                            val dx = event.x - lastSingleX
                            val dy = event.y - lastSingleY
                            lastSingleX = event.x; lastSingleY = event.y
                            if (dx != 0f || dy != 0f) {
                                zoomTx += dx; zoomTy += dy
                                clampFilterZoom()
                                invalidate()
                                scheduleDetailRefresh()
                            }
                        }
                    } else {
                        lastSingleX = event.x; lastSingleY = event.y
                        if (dist > slop) {
                            moved = true
                            main.removeCallbacks(compareHold)
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    main.removeCallbacks(compareHold)
                    val remaining = if (event.actionIndex == 0) 1 else 0
                    if (remaining < event.pointerCount) {
                        lastSingleX = event.getX(remaining)
                        lastSingleY = event.getY(remaining)
                    }
                    zoomMulti = true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(compareHold)
                    zoomMulti = false
                    if (comparing) setComparing(false)
                    finishZoomUiFade()
                    if (rawZoomScale < 0.9995f) {
                        settleZoomToFit()
                    } else if (zoomScale <= 1.0005f) {
                        resetFilterZoom()
                    } else {
                        rawZoomScale = zoomScale
                        clampFilterZoom()
                        invalidate()
                        scheduleDetailRefresh()
                        onBackdropDirty?.invoke()
                    }
                }
            }
            return true
        }

        /** 当前滤镜底图在未缩放时适配到预览区的居中矩形（用于缩放边界约束） */
        private fun filterBaseRect(dest: RectF): RectF? {
            val compareOn = compareShowing
            val cropped = if (!compareOn) filterPreviewBmp?.takeIf { !it.isRecycled } else null
            val compareSnap = if (compareOn) compareBaseBmp?.takeIf { !it.isRecycled } else null
            val w: Int
            val h: Int
            if (cropped != null) {
                w = cropped.width; h = cropped.height
            } else if (compareSnap != null) {
                w = compareSnap.width; h = compareSnap.height
            } else {
                val src = displayBmp() ?: return null
                val c = if (compareOn) compareBaseCrop else crop
                val o = CropMath.orientedSize(src.width, src.height, c.quarter)
                val sz = CropMath.outputSize(c, o[0], o[1])
                w = sz[0]; h = sz[1]
            }
            if (w <= 0 || h <= 0) return null
            val ff = filterFit(dest, w.toFloat(), h.toFloat())
            val fit = ff[0]
            val cw = w * fit
            val ch = h * fit
            return RectF(ff[1], ff[2], ff[1] + cw, ff[2] + ch)
        }

        /** 连续边界约束：最小适配时居中(0,0)，放大/回弹过程平滑衔接，不产生位置吸附跳变 */
        private fun clampFilterZoom() {
            if (zoomSettleAnim != null) return
            val dest = filterPreviewArea()
            val base = filterBaseRect(dest) ?: return
            val full = fullScreenArea()
            val cx = dest.centerX()
            val cy = dest.centerY()
            val s = zoomScale
            fun clampAxis(baseLen: Float, c0: Float, fullA: Float, fullB: Float, t: Float): Float {
                val len = baseLen * s
                val screenLen = fullB - fullA
                val fullCenter = (fullA + fullB) * 0.5f
                if (len >= screenLen) {
                    val mid = fullCenter - c0
                    val half = (len - screenLen) * 0.5f
                    return t.coerceIn(mid - half, mid + half)
                }
                if (screenLen <= baseLen + 0.5f) {
                    val mid = fullCenter - c0
                    val half = (screenLen - len) * 0.5f
                    return t.coerceIn(mid - half, mid + half)
                }
                // 最小适配(baseLen) 时只允许 0；随着放大连续放开到整屏边界
                val k = ((len - baseLen) / (screenLen - baseLen)).coerceIn(0f, 1f)
                val mid = (fullCenter - c0) * k
                val half = ((screenLen - len) * 0.5f) * k
                return t.coerceIn(mid - half, mid + half)
            }
            zoomTx = clampAxis(base.width(), cx, full.left, full.right, zoomTx)
            zoomTy = clampAxis(base.height(), cy, full.top, full.bottom, zoomTy)
        }

        private fun cropFrameScreen(): RectF? {
            val src = displayBmp() ?: return null
            val o = CropMath.orientedSize(src.width, src.height, crop.quarter)
            // 基准适配整块屏幕：调整裁剪框/图片时图片不被中间视窗裁掉，可铺满全屏并从悬浮 UI 下方透出
            val full = RectF(0f, 0f, width.toFloat().coerceAtLeast(1f), height.toFloat().coerceAtLeast(1f))
            fitScale = min(full.width() / o[0], full.height() / o[1])
            fitTx = full.left + (full.width() - o[0] * fitScale) / 2f
            fitTy = full.top + (full.height() - o[1] * fitScale) / 2f
            orientW = o[0].toFloat(); orientH = o[1].toFloat()
            val c = CropMath.cropPx(crop, o[0], o[1])
            return RectF(
                fitTx + c.left * fitScale, fitTy + c.top * fitScale,
                fitTx + c.right * fitScale, fitTy + c.bottom * fitScale
            )
        }

        /**
         * 编辑页统一预览区：左右贴屏幕边，纵向位于顶栏动作区与底部面板之间。
         * 影调页与滤镜页一致，图片完整容纳在底部面板上方，不与三路圆环交叠。
         */
        private fun filterPreviewArea(): RectF {
            val top = (topInsetPx + context.dpi(104f)).toFloat()
            val panelTop = (if (bottomPanel.height > 0) height - bottomPanel.height else height - context.dpi(300f)).toFloat()
            val bottom = panelTop - context.dp(8f)
            return RectF(0f, top, width.toFloat(), max(top + 1f, bottom))
        }

        /** 滤镜页统一适配：按最小缩放完整容纳在预览容器内并居中 */
        private fun filterFit(dest: RectF, w: Float, h: Float): FloatArray {
            val fit = min(dest.width() / w.coerceAtLeast(1f), dest.height() / h.coerceAtLeast(1f))
            val tx = dest.left + (dest.width() - w * fit) / 2f
            val ty = dest.top + (dest.height() - h * fit) / 2f
            return floatArrayOf(fit, tx, ty)
        }

        private fun previewArea(): RectF {
            // 裁剪框静置适配落点；顶部避开顶栏动作区，底部避开底部面板
            val top = (topInsetPx + context.dpi(104f)).toFloat()
            val panelTop = (if (bottomPanel.height > 0) height - bottomPanel.height else height - context.dpi(300f)).toFloat()
            // 裁剪页此区域也是静置后裁剪框自动适配的安全落点；调整中图片可铺满全屏
            val bottom = panelTop - context.dp(8f)
            val pad = context.dp(12f)
            return RectF(pad, top, width.toFloat() - pad, max(top + 1f, bottom))
        }

        private fun fullScreenArea(): RectF =
            RectF(0f, 0f, width.toFloat().coerceAtLeast(1f), height.toFloat().coerceAtLeast(1f))

        private fun mapBaseRect(r: RectF, out: RectF = RectF()): RectF {
            out.set(
                r.left * cropViewScale + cropViewTx, r.top * cropViewScale + cropViewTy,
                r.right * cropViewScale + cropViewTx, r.bottom * cropViewScale + cropViewTy
            )
            return out
        }

        private fun cancelCropFitAnim() {
            cropFitAnim?.cancel()
            cropFitAnim = null
        }

        private fun cancelCropOverAnim() {
            cropOverAnim?.cancel()
            cropOverAnim = null
        }

        /** 双指缩小超过最小缩放：阻尼缩图，松手弹回最小适配 */
        private fun settleCropOverShrink() {
            cancelCropOverAnim()
            if (cropOverShrink <= 0.0005f) {
                cropOverShrink = 0f
                invalidate()
                return
            }
            val from = cropOverShrink
            val a = ValueAnimator.ofFloat(from, 0f)
            a.duration = 320L
            a.interpolator = Curves.Spring
            a.addUpdateListener { anim ->
                cropOverShrink = (anim.animatedValue as Float).coerceAtLeast(0f)
                invalidate()
            }
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (cropOverAnim === animation) {
                        cropOverAnim = null
                        cropOverShrink = 0f
                        invalidate()
                        scheduleDetailRefresh()
                    }
                }
            })
            cropOverAnim = a
            a.start()
        }

        fun resetCropView() {
            cancelCropFitAnim()
            cancelCropDimAnim()
            cancelCropOverAnim()
            cropOverShrink = 0f
            rulerActive = false
            cropDimT = 1f
            applyCropDimColor()
            main.removeCallbacks(cropFitIdle)
            cropTouch.up()
            dragging = false
            cropPinching = false
            cropPanning = false
            cropViewScale = 1f
            cropViewTx = 0f
            cropViewTy = 0f
        }

        /** 裁剪状态被外部改动（比例/旋转/重置/刻度条）：无手势时直接平滑适配 */
        fun onCropChanged(animate: Boolean) {
            if (tab != EditTab.CROP) return
            cancelCropFitAnim()
            main.removeCallbacks(cropFitIdle)
            if (animate) main.post { fitCropAnimated() } else scheduleCropFit(380L)
            scheduleDetailRefresh()
        }

        fun scheduleCropFit(delayMs: Long) {
            main.removeCallbacks(cropFitIdle)
            if (!isOpen() || tab != EditTab.CROP) return
            main.postDelayed(cropFitIdle, delayMs)
        }

        private fun fitCropTarget(frame: RectF, avail: RectF): FloatArray {
            // 静置后裁剪结果自适应安全格窗：框大于格窗时缩小、小于格窗时放大铺满
            val s = min(avail.width() / max(1f, frame.width()), avail.height() / max(1f, frame.height()))
                .coerceIn(0.05f, 20f)
            return floatArrayOf(s, avail.centerX() - frame.centerX() * s, avail.centerY() - frame.centerY() * s)
        }

        /** 拖完裁剪框静置一小会后：裁剪结果自适应预览格窗 */
        private fun fitCropAnimated() {
            if (!isOpen() || tab != EditTab.CROP || rulerActive || dragging || cropPanning || cropPinching || adjustKind != AdjustKind.NONE) return
            // 调整结束静置一小会儿后：框外遮罩加深到静置档，框外内容只留很淡的影子
            animateCropDim(1f, 280L)
            val frame = cropFrameScreen() ?: return
            val t = fitCropTarget(frame, previewArea())
            val ds = abs(t[0] - cropViewScale)
            val dx = abs(t[1] - cropViewTx)
            val dy = abs(t[2] - cropViewTy)
            if (ds < 0.0005f && dx < 0.5f && dy < 0.5f) {
                scheduleDetailRefresh()
                return
            }
            cancelCropFitAnim()
            val s0 = cropViewScale; val tx0 = cropViewTx; val ty0 = cropViewTy
            val a = ValueAnimator.ofFloat(0f, 1f)
            a.duration = 260L
            a.interpolator = Curves.Decel
            a.addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                cropViewScale = s0 + (t[0] - s0) * f
                cropViewTx = tx0 + (t[1] - tx0) * f
                cropViewTy = ty0 + (t[2] - ty0) * f
                invalidate()
            }
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (cropFitAnim === animation) {
                        cropFitAnim = null
                        scheduleDetailRefresh()
                    }
                }
            })
            cropFitAnim = a
            a.start()
        }

        private fun pointerDistance(ev: MotionEvent): Float {
            if (ev.pointerCount < 2) return 1f
            var sum = 0f
            val sx = ev.getX(0); val sy = ev.getY(0)
            for (i in 1 until ev.pointerCount) {
                sum += hypot(ev.getX(i) - ev.getX(i - 1), ev.getY(i) - ev.getY(i - 1))
            }
            return sum.coerceAtLeast(1f)
        }

        private fun pointerFocusX(ev: MotionEvent): Float {
            if (ev.pointerCount <= 0) return 0f
            var x = 0f
            for (i in 0 until ev.pointerCount) x += ev.getX(i)
            return x / ev.pointerCount
        }

        private fun pointerFocusY(ev: MotionEvent): Float {
            if (ev.pointerCount <= 0) return 0f
            var y = 0f
            for (i in 0 until ev.pointerCount) y += ev.getY(i)
            return y / ev.pointerCount
        }

        /** 双指：围绕双指重心缩放，并跟随双指整体平移；裁剪框屏幕位置保持不动 */
        private fun startCropPinch(ev: MotionEvent) {
            cancelCropFitAnim()
            cancelCropOverAnim()
            cropOverShrink = 0f
            main.removeCallbacks(cropFitIdle)
            val frame = cropFrameScreen() ?: return
            cropTouch.up()
            dragging = false
            cropPanning = false
            cropPinching = true
            pinchStartCrop = crop
            pinchStartDist = pointerDistance(ev)
            pinchStartS = cropViewScale
            pinchStartTx = cropViewTx
            pinchStartTy = cropViewTy
            pinchStartFocusX = pointerFocusX(ev)
            pinchStartFocusY = pointerFocusY(ev)
            mapBaseRect(frame, pinchViewport)
        }

        private fun updateCropPinch(ev: MotionEvent) {
            if (!cropPinching || ev.pointerCount < 2) return
            val factor = (pointerDistance(ev) / pinchStartDist).coerceIn(0.05f, 20f)
            val focusX = pointerFocusX(ev)
            val focusY = pointerFocusY(ev)
            val dxFocus = focusX - pinchStartFocusX
            val dyFocus = focusY - pinchStartFocusY
            // 以双指初始重心为缩放中心：S1(p) = f*S0(p) + 重心位移
            val s1 = (pinchStartS * factor).coerceIn(0.2f, 20f)
            val fEff = s1 / pinchStartS.coerceAtLeast(0.0001f)
            val tx1 = pinchStartFocusX + fEff * (pinchStartTx - pinchStartFocusX) + dxFocus
            val ty1 = pinchStartFocusY + fEff * (pinchStartTy - pinchStartFocusY) + dyFocus
            val oW = orientW.coerceAtLeast(1f)
            val oH = orientH.coerceAtLeast(1f)
            val baseW = fitScale * oW
            val baseH = fitScale * oH
            // 新视图下、固定视口 pinchViewport 对应的正立图归一化裁剪区域
            val baseLeft = (pinchViewport.left - tx1) / s1
            val baseTop = (pinchViewport.top - ty1) / s1
            val baseRight = (pinchViewport.right - tx1) / s1
            val baseBottom = (pinchViewport.bottom - ty1) / s1
            var nw = (baseRight - baseLeft) / baseW
            var nh = (baseBottom - baseTop) / baseH
            var cx = ((baseLeft + baseRight) * 0.5f - fitTx) / baseW
            var cy = ((baseTop + baseBottom) * 0.5f - fitTy) / baseH
            if (!nw.isFinite() || !nh.isFinite() || !cx.isFinite() || !cy.isFinite()) return
            // 超过原图范围的部分不改变裁剪区域，只给画面叠加阻尼缩小（橡皮筋），松手回弹
            val rawOvershoot = (max(nw, nh) - 1f).coerceAtLeast(0f)
            if (rawOvershoot > 0.001f) {
                val t = rawOvershoot / (1f + rawOvershoot)
                cropOverShrink = dampedUnderShrink(t)
            } else {
                cropOverShrink = 0f
            }
            val minW = (context.dp(24f) / baseW).coerceAtLeast(0.0005f)
            val minH = (context.dp(24f) / baseH).coerceAtLeast(0.0005f)
            // 保持裁剪框纵横比：只做统一比例约束
            var k = 1f
            if (nw > 1f || nh > 1f) k = min(k, 1f / max(nw, nh))
            if (nw < minW || nh < minH) k = max(k, max(minW / max(nw, 0.00001f), minH / max(nh, 0.00001f)))
            nw *= k
            nh *= k
            nw = nw.coerceIn(minW, 1f)
            nh = nh.coerceIn(minH, 1f)
            cx = cx.coerceIn(nw / 2f, 1f - nw / 2f)
            cy = cy.coerceIn(nh / 2f, 1f - nh / 2f)
            val next = crop.copy(
                left = (cx - nw / 2f).coerceIn(0f, 1f),
                top = (cy - nh / 2f).coerceIn(0f, 1f),
                right = (cx + nw / 2f).coerceIn(0f, 1f),
                bottom = (cy + nh / 2f).coerceIn(0f, 1f)
            )
            // 把最终裁剪框重新投影到固定视口（裁剪框屏幕位置不动）
            val bL = fitTx + next.left * baseW
            val bT = fitTy + next.top * baseH
            val bR = fitTx + next.right * baseW
            val bB = fitTy + next.bottom * baseH
            val sNew = (pinchViewport.width() / max(1f, bR - bL)).coerceIn(0.2f, 20f)
            val txNew = pinchViewport.left - bL * sNew
            val tyNew = pinchViewport.top - bT * sNew
            cropViewScale = sNew
            cropViewTx = txNew
            cropViewTy = tyNew
            if (next != crop) {
                crop = next
                cropStripDirty = true
                chipsCropDirty = true
                updateDoneState()
                noteCropOutputMaybeChanged()
            }
            invalidate()
            scheduleDetailRefresh()
        }

        private fun orientedToScreen(x: Float, y: Float): FloatArray =
            floatArrayOf(fitTx + x * fitScale, fitTy + y * fitScale)

        private fun screenToOriented(x: Float, y: Float): FloatArray =
            floatArrayOf((x - fitTx) / fitScale, (y - fitTy) / fitScale)

        /** 单指在裁剪框内拖动：固定裁剪框，按手指位移平移图片（即移动取景窗口在原图上的位置） */
        private fun updateCropPan(ev: MotionEvent) {
            if (!cropPanning) return
            val sc = panStartCrop
            val dxScreen = ev.x - panStartX
            val dyScreen = ev.y - panStartY
            val oW = orientW.coerceAtLeast(1f)
            val oH = orientH.coerceAtLeast(1f)
            val baseW = fitScale * oW
            val baseH = fitScale * oH
            val s = cropViewScale.coerceAtLeast(0.0001f)
            val dl = -(dxScreen / s) / baseW
            val dt = -(dyScreen / s) / baseH
            val w = sc.right - sc.left
            val h = sc.bottom - sc.top
            val nl = (sc.left + dl).coerceIn(0f, max(0f, 1f - w))
            val nt = (sc.top + dt).coerceIn(0f, max(0f, 1f - h))
            val next = sc.copy(left = nl, top = nt, right = nl + w, bottom = nt + h)
            // 新裁剪框反向对齐到固定视口 panViewport，画面在裁剪框内跟手平移
            val bL = fitTx + next.left * baseW
            val bT = fitTy + next.top * baseH
            val bR = fitTx + next.right * baseW
            val bB = fitTy + next.bottom * baseH
            val sNew = (panViewport.width() / max(1f, bR - bL)).coerceIn(0.2f, 20f)
            cropViewScale = sNew
            cropViewTx = panViewport.left - bL * sNew
            cropViewTy = panViewport.top - bT * sNew
            if (next != crop) {
                crop = next
                cropStripDirty = true
                chipsCropDirty = true
                updateDoneState()
                noteCropOutputMaybeChanged()
            }
            invalidate()
            scheduleDetailRefresh()
        }

        private fun handleCropTouch(event: MotionEvent): Boolean {
            val frame = cropFrameScreen() ?: return false
            val bounds = RectF(fitTx, fitTy, fitTx + orientW * fitScale, fitTy + orientH * fitScale)
            val ratio = crop.aspect.fixedRatio ?: if (crop.aspect.isOriginal) {
                (orientW / orientH).coerceAtLeast(0.01f)
            } else 0f
            val fixed = ratio > 0f
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelCropFitAnim()
                    cancelCropOverAnim()
                    main.removeCallbacks(cropFitIdle)
                    setCropAdjusting()
                    cropPinching = false
                    cropPanning = false
                    val bx = (event.x - cropViewTx) / cropViewScale
                    val by = (event.y - cropViewTy) / cropViewScale
                    // 只有角/边手柄用于改裁剪框；框内单指改为平移图片
                    if (cropTouch.down(frame, bx, by, bounds, centerMoveEnabled = false)) {
                        dragging = true
                        invalidate()
                        return true
                    }
                    val inside = event.x >= frame.left && event.x <= frame.right &&
                        event.y >= frame.top && event.y <= frame.bottom
                    if (inside) {
                        cropPanning = true
                        panStartCrop = crop
                        panStartX = event.x
                        panStartY = event.y
                        mapBaseRect(frame, panViewport)
                    }
                    invalidate()
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount >= 2) {
                        if (cropTouch.active) {
                            cropTouch.up()
                            dragging = false
                        }
                        cropPanning = false
                        setCropAdjusting()
                        startCropPinch(event)
                        invalidate()
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (cropPinching) {
                        if (event.pointerCount >= 2) updateCropPinch(event)
                        return true
                    }
                    if (cropPanning) {
                        if (event.pointerCount == 1) updateCropPan(event)
                        return true
                    }
                    if (!cropTouch.active) return true
                    val bx = (event.x - cropViewTx) / cropViewScale
                    val by = (event.y - cropViewTy) / cropViewScale
                    cropTouch.move(frame, bx, by, bounds, width, height, fixed, ratio)
                    // 屏幕裁剪框 → 正立图归一化坐标（导出仍走 CropState + CropMath）
                    val l = ((frame.left - fitTx) / (fitScale * orientW)).coerceIn(0f, 1f)
                    val t = ((frame.top - fitTy) / (fitScale * orientH)).coerceIn(0f, 1f)
                    val r = ((frame.right - fitTx) / (fitScale * orientW)).coerceIn(l, 1f)
                    val b = ((frame.bottom - fitTy) / (fitScale * orientH)).coerceIn(t, 1f)
                    crop = crop.copy(left = l, top = t, right = r, bottom = b)
                    cropStripDirty = true
                    chipsCropDirty = true
                    updateDoneState()
                    noteCropOutputMaybeChanged()
                    invalidate()
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    // 双指缩放过程中抬起一根手指：保持缩放态直到最后一指抬起，避免误触
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (cropPinching) {
                        cropPinching = false
                        dragging = false
                        cropPanning = false
                        settleCropOverShrink()
                        runCatching { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
                        scheduleCropFit(320L)
                        invalidate()
                    } else if (cropPanning) {
                        cropPanning = false
                        runCatching { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
                        scheduleCropFit(380L)
                        invalidate()
                    } else if (cropTouch.active || dragging) {
                        cropTouch.up()
                        dragging = false
                        runCatching { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
                        scheduleCropFit(380L)
                        invalidate()
                    }
                }
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (tab == EditTab.CROP) scheduleDetailRefresh()
            }
            return true
        }

        /** 系统手势排除区（对应 CanHub setSystemGestureExclusionRects）：避免拖边缘手柄触发系统返回 */
        private fun updateGestureExclusion(frame: RectF) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
            val r = context.dp(24f)
            val maxV = context.dp(200f)
            val old = systemGestureExclusionRects
            val topRect = old.getOrNull(0) ?: Rect()
            val midRect = old.getOrNull(1) ?: Rect()
            val bottomRect = old.getOrNull(2) ?: Rect()
            val left = (frame.left - r).toInt().coerceIn(0, width)
            val right = (frame.right + r).toInt().coerceIn(0, width)
            val topEdge = (frame.top - r).toInt().coerceIn(0, height)
            val bottomEdge = (frame.bottom + r).toInt().coerceIn(0, height)
            topRect.set(left, topEdge, right, (topEdge + maxV * 0.3f).toInt().coerceIn(0, height))
            val midTop = (((frame.top + frame.bottom) / 2f) - maxV * 0.2f).toInt().coerceIn(0, height)
            midRect.set(left, midTop, right, (midTop + maxV * 0.4f).toInt().coerceIn(0, height))
            bottomRect.set(left, (bottomEdge - maxV * 0.3f).toInt().coerceIn(0, height), right, bottomEdge)
            systemGestureExclusionRects = listOf(topRect, midRect, bottomRect)
        }

        private fun clearGestureExclusion() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && systemGestureExclusionRects.isNotEmpty()) {
                systemGestureExclusionRects = emptyList()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Theme.palette.bg)
            val src = displayBmp() ?: return
            if (src.isRecycled) return
            if (tab != EditTab.CROP) {
                clearGestureExclusion()
                drawFilterPreview(canvas, src)
            } else {
                drawCropEditor(canvas, src)
            }
        }

        /** 把原图区域的细节补丁按当前裁切几何 / 显示适配 / 缩放平移到同一屏幕位置 */
        private fun detailPatchMatrix(patch: Bitmap, srcRect: Rect, dest: RectF): Matrix? {
            if (srcW <= 0 || srcH <= 0 || patch.width <= 0 || patch.height <= 0) return null
            val o = CropMath.orientedSize(srcW, srcH, crop.quarter)
            val outSz = CropMath.outputSize(crop, o[0], o[1])
            val outW = outSz[0].toFloat(); val outH = outSz[1].toFloat()
            if (outW <= 0f || outH <= 0f) return null
            val ff = filterFit(dest, outW, outH)
            val fit = ff[0]; val tx = ff[1]; val ty = ff[2]
            val screenOut = Matrix()
            screenOut.postScale(fit, fit)
            screenOut.postTranslate(tx, ty)
            screenOut.postScale(zoomScale, zoomScale, dest.centerX(), dest.centerY())
            screenOut.postTranslate(zoomTx, zoomTy)
            val orientM = CropMath.sourceToOrientedMatrix(srcW, srcH, crop.quarter, crop.flipH)
            val outM = CropMath.orientedToOutputMatrix(crop, o[0], o[1])
            val pm = Matrix()
            pm.setScale(srcRect.width().toFloat() / patch.width, srcRect.height().toFloat() / patch.height)
            pm.postTranslate(srcRect.left.toFloat(), srcRect.top.toFloat())
            pm.postConcat(orientM)
            pm.postConcat(outM)
            pm.postConcat(screenOut)
            return pm
        }

        private fun drawFilterPreview(canvas: Canvas, src: Bitmap) {
            val dest = filterPreviewArea()
            if (dest.width() <= 1f || dest.height() <= 1f) return
            val compareOn = compareShowing
            val compareSnap = if (compareOn) compareBaseBmp?.takeIf { !it.isRecycled } else null
            val effCrop = if (compareOn) compareBaseCrop else crop
            val cropped = if (!compareOn) filterPreviewBmp?.takeIf { !it.isRecycled } else null
            val fitDraw = cropped != null || compareSnap != null
            val m: Matrix
            val bmp: Bitmap
            if (fitDraw) {
                // 已按目标裁切结果渲染好的图（含本页入口快照）：按比例适配预览区，不再二次裁切
                bmp = cropped ?: compareSnap ?: src
                val ff = filterFit(dest, bmp.width.toFloat(), bmp.height.toFloat())
                m = Matrix()
                m.postScale(ff[0], ff[0])
                m.postTranslate(ff[1], ff[2])
            } else {
                // 原图 / 长按对比（进入编辑时状态）/ 裁切后尚未拿到新滤镜图时：按对应裁切矩阵显示
                bmp = src
                m = CropMath.displayMatrix(src.width, src.height, effCrop, dest, fitWidth = false)
            }
            if (zoomScale != 1f || zoomTx != 0f || zoomTy != 0f) {
                m.postScale(zoomScale, zoomScale, dest.centerX(), dest.centerY())
                m.postTranslate(zoomTx, zoomTy)
            }
            val full = fullScreenArea()
            canvas.save()
            // 未放大时严格限制在中间预览区；放大后才允许铺满整屏
            if (zoomScale <= 1.0005f) canvas.clipRect(dest) else canvas.clipRect(full)
            if (!fitDraw) {
                // 完整底图只显示裁剪后的输出区域，裁掉的部分不能露出来（对比态 / 原图滤镜）
                val o = CropMath.orientedSize(src.width, src.height, effCrop.quarter)
                val sz = CropMath.outputSize(effCrop, o[0], o[1])
                val pts = floatArrayOf(0f, 0f, sz[0].toFloat(), 0f, sz[0].toFloat(), sz[1].toFloat(), 0f, sz[1].toFloat())
                val f1 = filterFit(dest, sz[0].toFloat(), sz[1].toFloat())
                val clipM = Matrix()
                clipM.postScale(f1[0], f1[0])
                clipM.postTranslate(f1[1], f1[2])
                if (zoomScale != 1f || zoomTx != 0f || zoomTy != 0f) {
                    clipM.postScale(zoomScale, zoomScale, dest.centerX(), dest.centerY())
                    clipM.postTranslate(zoomTx, zoomTy)
                }
                clipM.mapPoints(pts)
                val clip = Path().apply {
                    moveTo(pts[0], pts[1]); lineTo(pts[2], pts[3]); lineTo(pts[4], pts[5]); lineTo(pts[6], pts[7]); close()
                }
                canvas.clipPath(clip)
            } else {
                // 裁切结果图与 1:1 细节补丁都只能显示在裁切输出范围内，补丁外扩的解码余量不能露出被裁掉的内容
                val bmpClip = Path().apply {
                    addRect(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat(), Path.Direction.CW)
                    transform(m)
                }
                canvas.clipPath(bmpClip)
            }
            canvas.drawBitmap(bmp, m, bmpPaint)
            if (!compareOn) {
                val patch = detailBmp?.takeIf { !it.isRecycled }
                val pSrc = detailSrc
                // 普通态直接叠当前原图补丁（滤镜/影调处理结果，或无滤镜时的原图）；
                // 裁切很小或放大后即使没有滤镜预览也要补清晰度
                if (patch != null && pSrc != null && srcW > 0 && srcH > 0) {
                    val pm = detailPatchMatrix(patch, pSrc, dest)
                    if (pm != null) canvas.drawBitmap(patch, pm, bmpPaint)
                }
            }
            if (!compareOn) drawToneZoneHint(canvas, bmp, m)
            canvas.restore()
            if (compareOn) {
                val cx = dest.centerX()
                val ty = dest.top + context.dp(10f)
                val w = context.dp(64f)
                val h = context.dp(30f)
                val rr = RectF(cx - w / 2f, ty, cx + w / 2f, ty + h)
                canvas.drawRoundRect(rr, h / 2f, h / 2f, badgePaint)
                val baseline = ty + h / 2f - (badgeText.ascent() + badgeText.descent()) / 2f
                canvas.drawText("原图", cx, baseline, badgeText)
            }
        }

        private fun drawCropEditor(canvas: Canvas, src: Bitmap) {
            val baseFrame = cropFrameScreen() ?: return
            val frame = mapBaseRect(baseFrame)
            val total = cropTotalMatrix(src, frame)

            val w = width.toFloat()
            val h = height.toFloat()
            canvas.save()
            canvas.clipRect(0f, 0f, w, h)
            canvas.drawBitmap(src, total, bmpPaint)
            // 放大后叠加原图 1:1 细节补丁（与原底图共用同一套裁剪/拉直/透视/缩放矩阵）
            val patch = detailBmp?.takeIf { !it.isRecycled }
            val pSrc = detailSrc
            val wantRaw = (selection <= 0 || intensity <= 0) && tone.isNeutral
            if (patch != null && pSrc != null && srcW > 0 && srcH > 0 && detailRaw == wantRaw) {
                val kx = src.width.toFloat() / srcW
                val ky = src.height.toFloat() / srcH
                val pm = Matrix()
                pm.setScale(pSrc.width().toFloat() / patch.width * kx, pSrc.height().toFloat() / patch.height * ky)
                pm.postTranslate(pSrc.left * kx, pSrc.top * ky)
                pm.postConcat(total)
                canvas.drawBitmap(patch, pm, bmpPaint)
            }
            canvas.restore()

            // 裁剪框外遮罩（全屏四块，避开框内）：调整中轻透、静置后重遮
            if (frame.top > 0) canvas.drawRect(0f, 0f, w, frame.top, dimPaint)
            if (frame.bottom < h) canvas.drawRect(0f, frame.bottom, w, h, dimPaint)
            if (frame.left > 0) canvas.drawRect(0f, frame.top, frame.left, frame.bottom, dimPaint)
            if (frame.right < w) canvas.drawRect(frame.right, frame.top, w, frame.bottom, dimPaint)

            // 九宫格：拖裁剪框 / 平移 / 双指缩放 / 调节拉直时显示
            if (dragging || cropPanning || cropPinching || adjustKind == AdjustKind.ANGLE) {
                for (i in 1..2) {
                    val x = frame.left + frame.width() * i / 3f
                    val y = frame.top + frame.height() * i / 3f
                    canvas.drawLine(x, frame.top, x, frame.bottom, gridPaint)
                    canvas.drawLine(frame.left, y, frame.right, y, gridPaint)
                }
            }
            // 外框
            canvas.drawRect(frame, borderPaint)
            // 四角 L 手柄
            val arm = context.dp(22f)
            val p = handlePaint
            canvas.drawLine(frame.left, frame.top, frame.left + arm, frame.top, p)
            canvas.drawLine(frame.left, frame.top, frame.left, frame.top + arm, p)
            canvas.drawLine(frame.right, frame.top, frame.right - arm, frame.top, p)
            canvas.drawLine(frame.right, frame.top, frame.right, frame.top + arm, p)
            canvas.drawLine(frame.left, frame.bottom, frame.left + arm, frame.bottom, p)
            canvas.drawLine(frame.left, frame.bottom, frame.left, frame.bottom - arm, p)
            canvas.drawLine(frame.right, frame.bottom, frame.right - arm, frame.bottom, p)
            canvas.drawLine(frame.right, frame.bottom, frame.right, frame.bottom - arm, p)
            updateGestureExclusion(frame)
        }
    }
}
