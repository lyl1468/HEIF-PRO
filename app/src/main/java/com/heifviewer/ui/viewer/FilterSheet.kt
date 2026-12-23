package com.heifviewer.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.R
import com.heifviewer.ui.ButtonKind
import com.heifviewer.ui.GlassButton
import com.heifviewer.ui.Press
import com.heifviewer.ui.Theme
import com.heifviewer.ui.dpi
import com.heifviewer.ui.dp
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 滤镜编辑层：盖在查看器上的全屏透明浮层，只画顶栏 + 底部滤镜条 + 「原图」对比角标，
 * 中间透出下面的照片（实时预览由 ViewerActivity 套 LUT 后交给 PhotoSurface 画）。
 *
 * ```
 *  ✕                      富士滤镜                      完成
 *
 *                  （长按照片看原图）
 *
 *  ┌───────────────────────────────────────────────┐
 *  │ 胶片模拟                          长按对比原图 │
 *  │ [原图] [PROVIA] [Velvia] [ASTIA] [Classic…] … │
 *  └───────────────────────────────────────────────┘
 * ```
 */
class FilterSheet @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    /** 点了某一格：0 = 原图，1.. = presets 下标 + 1 */
    var onPick: ((Int) -> Unit)? = null
    var onCancel: (() -> Unit)? = null
    var onDone: (() -> Unit)? = null
    /** 长按对比原图：true = 按下开始看原图，false = 松手回到滤镜 */
    var onCompare: ((Boolean) -> Unit)? = null
    /** 照片层：滤镜编辑时双指缩放 / 放大后单指平移 / 双击缩放，直接复用查看器的缩放状态 */
    var surfaceProvider: (() -> PhotoSurface?)? = null

    private val main = Handler(Looper.getMainLooper())
    private val thumbWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "fuji-thumb") }

    private val topScrim = View(context)
    private val topBar = FrameLayout(context)
    private val closeBtn = GlassButton(context)
    private val title = TextView(context)
    private val doneBtn = TextView(context)
    private var topInsetPx = 0
    private var bottomInsetPx = 0
    private val bottomPanel = LinearLayout(context)
    private val hScroll = FilterStrip(context)
    private val chips = LinearLayout(context)
    private val compareBadge = TextView(context)

    private class Chip(val wrap: View, val box: FrameLayout, val image: ImageView, val ring: View, val label: TextView)

    private val chipViews = ArrayList<Chip>()
    private var selected = 0
    private var baseThumb: Bitmap? = null
    private var openGen = 0
    /** 当前底图：SDR 显示底图（做「原图」缩略图），linear 非空时各滤镜缩略图走直通管线 */
    private var sdrSource: Bitmap? = null
    private var linearSource: FujiLuts.LinearImage? = null
    private val tfMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val tfRegular = Typeface.create("sans-serif", Typeface.NORMAL)

    // 长按看原图 + 图片缩放 / 平移
    private var comparing = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private val compareHold = Runnable { startCompare() }
    private var photoGesture = false
    private var pinchActive = false
    private var panning = false
    private var moved = false
    private var pinchSpan0 = 0f
    private var lastMoveX = 0f
    private var lastMoveY = 0f
    private var compareStartedThisTouch = false
    private var lastTapUpMs = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private val velocity = VelocityTracker.obtain()

    // 放弃修改确认层：直接复用查看器/回收站的 DeleteSheet，保证弹窗材质、排版、按钮和动效完全一致
    private var confirmSheet: DeleteSheet? = null

    init {
        visibility = GONE
        isClickable = true
        clipChildren = false

        // ---- 顶栏底下的暗色渐变：照片顶部很亮时白字也看得清
        topScrim.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xB3000000.toInt(), 0x00000000)
        )
        addView(topScrim, LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(120f), Gravity.TOP))

        // ---- 顶栏：与查看器 / 图库顶栏同一套口径
        // 状态栏下方 12dp、高 36dp；返回 36dp 玻璃圆钮（内 20dp 图标）左 16dp；完成 36dp 胶囊右 16dp。
        topBar.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(36f), Gravity.TOP).apply {
            topMargin = context.dpi(12f)
        }
        closeBtn.iconRes = R.drawable.ic_chevron_left
        closeBtn.iconTint(Theme.palette.icon)
        closeBtn.setPadding(context.dpi(8f), context.dpi(8f), context.dpi(8f), context.dpi(8f))
        closeBtn.contentDescription = "返回"
        closeBtn.setOnClickListener { if (visibility == VISIBLE && confirmSheet == null) onCancel?.invoke() }
        Press.attach(closeBtn, ButtonKind.SMALL)
        topBar.addView(closeBtn, LayoutParams(context.dpi(36f), context.dpi(36f), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = context.dpi(16f)
        })

        title.text = "富士滤镜"
        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        title.typeface = tfMedium
        title.setTextColor(Color.WHITE)
        topBar.addView(title, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        doneBtn.text = "完成"
        doneBtn.gravity = Gravity.CENTER
        doneBtn.includeFontPadding = false
        doneBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        doneBtn.typeface = tfMedium
        doneBtn.setTextColor(Color.WHITE)
        doneBtn.minWidth = context.dpi(64f)
        doneBtn.setPadding(context.dpi(14f), 0, context.dpi(14f), 0)
        doneBtn.background = GradientDrawable().apply {
            cornerRadius = context.dp(18f)
            setColor(Theme.palette.accent)
        }
        doneBtn.setOnClickListener { if (visibility == VISIBLE && confirmSheet == null) onDone?.invoke() }
        Press.attach(doneBtn, ButtonKind.SMALL)
        topBar.addView(doneBtn, LayoutParams(LayoutParams.WRAP_CONTENT, context.dpi(36f), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = context.dpi(16f)
        })
        addView(topBar)

        // ---- 长按对比角标「原图」
        compareBadge.text = "原图"
        compareBadge.gravity = Gravity.CENTER
        compareBadge.includeFontPadding = false
        compareBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        compareBadge.typeface = tfMedium
        compareBadge.setTextColor(Color.WHITE)
        compareBadge.setPadding(context.dpi(14f), context.dpi(6f), context.dpi(14f), context.dpi(6f))
        compareBadge.background = GradientDrawable().apply {
            cornerRadius = context.dp(15f)
            setColor(0x99000000.toInt())
        }
        compareBadge.visibility = GONE
        compareBadge.alpha = 0f
        addView(compareBadge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = context.dpi(66f)
        })

        // ---- 底部滤镜条
        bottomPanel.orientation = LinearLayout.VERTICAL
        bottomPanel.setPadding(0, context.dpi(14f), 0, context.dpi(16f))
        bottomPanel.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(
                context.dp(22f), context.dp(22f),
                context.dp(22f), context.dp(22f),
                0f, 0f, 0f, 0f
            )
            setColor(0xF2000000.toInt())
        }
        // 小标题行：左「胶片模拟」，右「长按照片对比原图」提示
        val stripHeader = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val stripTitle = TextView(context).apply {
            text = "胶片模拟"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(0x99FFFFFF.toInt())
            includeFontPadding = false
            letterSpacing = 0.04f
        }
        val hint = TextView(context).apply {
            text = "长按照片对比原图"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(0x66FFFFFF)
            includeFontPadding = false
        }
        stripHeader.addView(stripTitle, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = context.dpi(16f) })
        stripHeader.addView(hint, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = context.dpi(16f) })
        bottomPanel.addView(stripHeader, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = context.dpi(10f)
        })
        hScroll.isHorizontalScrollBarEnabled = false
        hScroll.overScrollMode = OVER_SCROLL_NEVER
        chips.orientation = LinearLayout.HORIZONTAL
        // 左右留出半屏内边距：第一格 / 最后一格也能滚到正中间，和 iOS 滤镜条一样以中心为选中位
        applyStripInsets(resources.displayMetrics.widthPixels)
        hScroll.addView(chips, FrameLayout.LayoutParams(-2, -2))
        bottomPanel.addView(hScroll, LinearLayout.LayoutParams(-1, -2))
        addView(bottomPanel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyStripInsets(width) }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyStripInsets(w)
        if (w != oldw && isOpen()) hScroll.post { scrollToSelected(false) }
    }

    private fun applyStripInsets(stripWidth: Int) {
        if (stripWidth <= 0) return
        val half = ((stripWidth - context.dpi(68f)) / 2).coerceAtLeast(0)
        // 最后一格自带 10dp 右边距，右侧同样补回来，末格才能刚好停在正中间
        val right = half + context.dpi(10f)
        if (chips.paddingLeft == half && chips.paddingRight == right) return
        chips.setPadding(half, 0, right, 0)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (confirmSheet != null) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (inUi(event.x, event.y)) {
                    photoGesture = false
                    return false
                }
                photoGesture = true
                downX = event.x; downY = event.y
                lastMoveX = event.x; lastMoveY = event.y
                moved = false; pinchActive = false; panning = false
                compareStartedThisTouch = false
                velocity.clear()
                velocity.addMovement(event)
                main.removeCallbacks(compareHold)
                main.postDelayed(compareHold, 300L)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!photoGesture) return false
                main.removeCallbacks(compareHold)
                if (comparing) endCompare()
                if (event.pointerCount >= 2 && !pinchActive) startPinch(event)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!photoGesture) return false
                if (event.pointerCount >= 2) {
                    if (!pinchActive) startPinch(event)
                    if (pinchActive) {
                        val f = pointerSpan(event) / pinchSpan0
                        surfaceProvider?.invoke()?.pinchBy(f, focusX(event), focusY(event))
                    }
                    return true
                }
                val s = surfaceProvider?.invoke()
                val x = event.x
                val y = event.y
                if (!moved) {
                    val total = hypot(x - downX, y - downY)
                    if (total <= touchSlop) return true
                    moved = true
                    main.removeCallbacks(compareHold)
                    if (comparing) endCompare()
                    if (s != null && s.isZoomed) {
                        panning = true
                        s.beginPan()
                    }
                }
                velocity.addMovement(event)
                if (panning && s != null) {
                    val dx = x - lastMoveX
                    val dy = y - lastMoveY
                    if (abs(dx) > 0.01f || abs(dy) > 0.01f) s.panBy(dx, dy)
                }
                lastMoveX = x; lastMoveY = y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (!photoGesture) return false
                main.removeCallbacks(compareHold)
                if (comparing) endCompare()
                if (pinchActive) {
                    val s = surfaceProvider?.invoke()
                    val remaining = event.pointerCount - 1
                    if (remaining <= 0) {
                        s?.endPinch(true)
                        pinchActive = false
                    } else {
                        s?.endPinch(false)
                        pinchActive = false
                        val keep = (if (event.actionIndex == 0) 1 else 0)
                            .coerceAtMost(event.pointerCount - 1)
                        lastMoveX = event.getX(keep); lastMoveY = event.getY(keep)
                        downX = lastMoveX; downY = lastMoveY
                        moved = true
                        panning = true
                        s?.beginPan()
                        velocity.clear()
                        velocity.addMovement(event)
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!photoGesture) return false
                main.removeCallbacks(compareHold)
                val s = surfaceProvider?.invoke()
                val wasComparing = comparing
                if (comparing) endCompare()
                if (pinchActive) {
                    s?.endPinch(true)
                    pinchActive = false
                    panning = false
                } else if (panning) {
                    velocity.addMovement(event)
                    velocity.computeCurrentVelocity(1000)
                    s?.endPan(velocity.xVelocity, velocity.yVelocity)
                    panning = false
                } else if (!moved && !compareStartedThisTouch && !wasComparing && s != null) {
                    // 双击缩放（与查看器同一手势）；长按对比原图不受影响
                    val now = SystemClock.uptimeMillis()
                    if (now - lastTapUpMs in 0..280L &&
                        hypot(event.x - lastTapX, event.y - lastTapY) <= touchSlop * 2.5f) {
                        s.toggleZoom(event.x, event.y)
                        lastTapUpMs = 0L
                    } else {
                        lastTapUpMs = now
                        lastTapX = event.x; lastTapY = event.y
                    }
                }
                photoGesture = false
                moved = false
                pinchActive = false
                panning = false
                velocity.clear()
            }
            MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(compareHold)
                if (comparing) endCompare()
                val s = surfaceProvider?.invoke()
                if (pinchActive) {
                    s?.endPinch(true)
                    pinchActive = false
                } else if (panning) {
                    s?.endPan(0f, 0f)
                    panning = false
                }
                photoGesture = false
                moved = false
                velocity.clear()
            }
        }
        return true
    }

    private fun inUi(x: Float, y: Float): Boolean = inRect(topBar, x, y) || inRect(bottomPanel, x, y)

    private fun inRect(v: View, x: Float, y: Float): Boolean =
        v.visibility == VISIBLE && x >= v.left && x <= v.right && y >= v.top && y <= v.bottom

    private fun pointerSpan(ev: MotionEvent): Float =
        if (ev.pointerCount < 2) 0f
        else hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))

    private fun focusX(ev: MotionEvent): Float =
        if (ev.pointerCount < 2) ev.x else (ev.getX(0) + ev.getX(1)) / 2f

    private fun focusY(ev: MotionEvent): Float =
        if (ev.pointerCount < 2) ev.y else (ev.getY(0) + ev.getY(1)) / 2f

    private fun startPinch(ev: MotionEvent) {
        val s = surfaceProvider?.invoke() ?: return
        if (comparing) endCompare()
        moved = true
        panning = false
        pinchActive = true
        pinchSpan0 = pointerSpan(ev).coerceAtLeast(context.dp(14f))
        s.beginPinch(focusX(ev), focusY(ev))
    }

    /** 调试用（debuggable 包）：往本层注入一次真实双指捏合，验证缩放手势链路 */
    fun simulateZoomPinch(factor: Float = 1.8f, cx: Float = width / 2f, cy: Float = height * 0.45f) {
        if (width <= 0 || height <= 0) return
        val span0 = height * 0.10f
        val span1 = span0 * factor
        val down = SystemClock.uptimeMillis()

        fun one(action: Int, x: Float, y: Float): MotionEvent {
            val props = arrayOf(android.view.MotionEvent.PointerProperties().apply {
                id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER
            })
            val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply {
                this.x = x; this.y = y; pressure = 1f; size = 1f
            })
            return MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1, props, coords,
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        }

        fun two(action: Int, idx: Int, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val props = arrayOf(
                android.view.MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                android.view.MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER }
            )
            val coords = arrayOf(
                android.view.MotionEvent.PointerCoords().apply { this.x = x0; this.y = y0; pressure = 1f; size = 1f },
                android.view.MotionEvent.PointerCoords().apply { this.x = x1; this.y = y1; pressure = 1f; size = 1f }
            )
            return MotionEvent.obtain(down, SystemClock.uptimeMillis(),
                action or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, props, coords,
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        }

        dispatchTouchEvent(one(MotionEvent.ACTION_DOWN, cx - span0 / 2f, cy))
        dispatchTouchEvent(two(MotionEvent.ACTION_POINTER_DOWN, 1, cx - span0 / 2f, cy, cx + span0 / 2f, cy))
        val steps = 12
        for (i in 1..steps) {
            val f = span0 + (span1 - span0) * i / steps
            dispatchTouchEvent(two(MotionEvent.ACTION_MOVE, 0, cx - f / 2f, cy, cx + f / 2f, cy))
        }
        dispatchTouchEvent(two(MotionEvent.ACTION_POINTER_UP, 1, cx - span1 / 2f, cy, cx + span1 / 2f, cy))
        dispatchTouchEvent(one(MotionEvent.ACTION_UP, cx - span1 / 2f, cy))
    }

    private fun startCompare() {
        if (!isOpen() || confirmSheet != null || comparing) return
        if (!photoGesture || moved || pinchActive) return
        comparing = true
        compareStartedThisTouch = true
        runCatching { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
        onCompare?.invoke(true)
        compareBadge.visibility = VISIBLE
        compareBadge.animate().cancel()
        compareBadge.animate().alpha(1f).setDuration(120).start()
    }

    private fun endCompare() {
        if (!comparing) return
        comparing = false
        onCompare?.invoke(false)
        compareBadge.animate().cancel()
        compareBadge.animate().alpha(0f).setDuration(120).withEndAction {
            if (!comparing) compareBadge.visibility = GONE
        }.start()
    }

    fun isOpen() = visibility == VISIBLE

    /** 系统栏安全区：顶栏下移到状态栏下方，底部滤镜条让开导航栏 */
    fun setInsets(topPx: Int, bottomPx: Int) {
        if (topPx == topInsetPx && bottomPx == bottomInsetPx) return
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
        (compareBadge.layoutParams as? LayoutParams)?.let {
            it.topMargin = topPx + context.dpi(66f)
            compareBadge.layoutParams = it
        }
        bottomPanel.setPadding(0, context.dpi(14f), 0, bottomPx + context.dpi(16f))
    }

    /** 顶栏两颗玻璃钮跟着照片层抓背板（与查看器正常态的返回钮同一套材质） */
    fun bindGlass(behind: View, stamp: () -> Long) {
        closeBtn.bindBackdrop(behind, stamp)
    }

    /** 主题切换：同步玻璃材质与图标色 */
    fun refreshTheme() {
        closeBtn.iconTint(Theme.palette.icon)
        closeBtn.refreshTheme()
    }

    fun isConfirming() = confirmSheet != null

    /** 顶栏 ✕ / 返回键：有未保存调整时弹出确认层（与删除/恢复确认同一套组件与动效） */
    fun showDiscardConfirm(onDiscard: () -> Unit) {
        if (!isOpen() || confirmSheet != null) return
        val sheet = DeleteSheet(context)
        sheet.titleText = "放弃本次调整？"
        sheet.bodyText = "当前套用的滤镜不会保留"
        sheet.cancelText = "继续编辑"
        sheet.confirmText = "放弃"
        sheet.confirmTint = null   // 破坏性操作沿用标准红色
        sheet.confirmCountdownSeconds = 0
        sheet.onCancel = { if (confirmSheet === sheet) confirmSheet = null }
        sheet.onConfirm = {
            if (confirmSheet === sheet) confirmSheet = null
            sheet.closeQuietly()
            onDiscard()
        }
        addView(sheet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        confirmSheet = sheet
        // 背板抓外层 ViewerRoot：卡面磨砂透出当前滤镜画面
        sheet.open(parent as? android.view.ViewGroup)
    }

    fun dismissConfirm() {
        val sheet = confirmSheet ?: return
        confirmSheet = null
        sheet.dismiss()
    }

    /**
     * 打开并给每款滤镜生成小缩略图。
     * @param source 当前显示的 SDR 底图（「原图」格用）
     * @param linear HLG/PQ 的直通线性底图；非空时各滤镜缩略图也走直通管线，和最终预览一致
     */
    fun open(source: Bitmap, initial: Int = 0, linear: FujiLuts.LinearImage? = null) {
        photoGesture = false; pinchActive = false; panning = false; moved = false
        comparing = false; lastTapUpMs = 0L; velocity.clear()
        sdrSource = source
        linearSource = linear
        baseThumb = makeThumb(source, 160)
        bindChips(initial)
        visibility = VISIBLE
        alpha = 0f
        bottomPanel.translationY = context.dp(24f)
        animate().cancel()
        animate().alpha(1f).setDuration(180).start()
        bottomPanel.animate().translationY(0f).setDuration(220)
            .setInterpolator(com.heifviewer.ui.Curves.Decel).start()
        topBar.alpha = 0f
        topBar.animate().alpha(1f).setDuration(180).start()
        hScroll.post { scrollToSelected(false) }
    }

    /** 异步解出与补丁/另存同源的 SDR 底图：替换底图并重刷缩略图（不丢当前选中与滚动位置） */
    fun setBase(source: Bitmap) {
        if (!isOpen()) return
        sdrSource = source
        baseThumb = makeThumb(source, 160)
        val keepSel = selected
        val scrollX = hScroll.scrollX
        bindChips(keepSel)
        hScroll.post { hScroll.scrollX = scrollX }
    }

    /** 直通线性底图解码完成：重刷各滤镜缩略图（不动弹窗动画、不丢当前选中与滚动位置） */
    fun setLinear(linear: FujiLuts.LinearImage) {
        if (!isOpen()) return
        linearSource = linear
        val keepSel = selected
        val scrollX = hScroll.scrollX
        bindChips(keepSel)
        hScroll.post { hScroll.scrollX = scrollX }
    }

    private fun bindChips(initial: Int) {
        val gen = ++openGen
        selected = initial.coerceIn(0, FujiLuts.presets.size)
        chips.removeAllViews()
        chipViews.clear()
        addChip("原图", baseThumb)
        val lin = linearSource
        // 线性底图先缩到 240 给 10 款滤镜共用，别每款各自 downscale 一遍 1600
        val linThumb = lin?.let { runCatching { FujiLuts.scaled(it, 240) }.getOrNull() }
        for ((i, p) in FujiLuts.presets.withIndex()) {
            val idx = i + 1
            val chip = addChip(chipLabel(p), null)
            thumbWorker.execute {
                val out = runCatching {
                    val lut = FujiLuts.load(context, p)
                    if (linThumb != null) FujiLuts.applyLinear(linThumb, lut, maxDim = 240)
                    else baseThumb?.let { FujiLuts.apply(it, lut, maxDim = 200) }
                }.getOrNull()
                post {
                    if (gen != openGen || !isOpen()) return@post
                    if (out != null && !out.isRecycled) {
                        chip.image.setImageBitmap(out)
                    }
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

    private fun addChip(name: String, thumb: Bitmap?): Chip {
        val accent = Theme.palette.accent
        val chipWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            setPadding(0, 0, 0, 0)
        }
        val box = FrameLayout(context).apply {
            clipToOutline = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(9f)
                setColor(0x22FFFFFF)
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
            setTextColor(0xE6FFFFFF.toInt())
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 2
            setLineSpacing(0f, 1.05f)
            setPadding(context.dpi(2f), 0, context.dpi(2f), 0)
            typeface = tfRegular
        }
        chipWrap.addView(box, LinearLayout.LayoutParams(context.dpi(60f), context.dpi(60f)))
        chipWrap.addView(label, LinearLayout.LayoutParams(context.dpi(68f), context.dpi(28f)).apply {
            topMargin = context.dpi(5f)
        })
        chips.addView(chipWrap, LinearLayout.LayoutParams(context.dpi(68f), -2).apply {
            rightMargin = context.dpi(10f)
        })
        val chip = Chip(chipWrap, box, img, ring, label)
        // 整个 chip（图 + 名字）都可点
        img.setOnClickListener { box.performClick() }
        chipWrap.setOnClickListener { box.performClick() }
        chipViews.add(chip)
        return chip
    }

    private fun pick(idx: Int, fromStrip: Boolean = false) {
        if (idx == selected) return
        selected = idx
        runCatching { chipViews.getOrNull(idx)?.box?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
        updateSelectedVisual()
        if (!fromStrip) scrollToSelected(true)
        onPick?.invoke(idx)
    }

    private fun updateSelectedVisual() {
        val accent = Theme.palette.accent
        chipViews.forEachIndexed { i, c ->
            val on = i == selected
            c.ring.visibility = if (on) VISIBLE else INVISIBLE
            c.label.setTextColor(if (on) accent else 0xE6FFFFFF.toInt())
            c.label.typeface = if (on) tfMedium else tfRegular
        }
    }

    /** 把选中的滤镜滑到滤镜条正中间（打开时定位、点击切换、松手吸附都走这里） */
    private fun scrollToSelected(animate: Boolean) {
        hScroll.snapToSelected(animate)
    }

    /**
     * iOS 相册同款滤镜条：
     * - 中心就是选中位：左右拖动时，滚过中线的那一格立刻成为当前滤镜（轻震 + 实时预览）；
     * - 松手 / 惯性停下后自动吸附到最近一格的正中间；
     * - 点缩略图也是先选中再居中；首尾两格也能居中（靠 chips 左右半屏 padding）。
     */
    private inner class FilterStrip(ctx: Context) : HorizontalScrollView(ctx) {
        private var programmatic = false
        private var settleRunnable: Runnable? = null

        private fun cancelSettle() {
            settleRunnable?.let { main.removeCallbacks(it) }
            settleRunnable = null
        }

        private fun scheduleSettle(delayMs: Long = 120L) {
            cancelSettle()
            val r = Runnable { settleNow() }
            settleRunnable = r
            main.postDelayed(r, delayMs)
        }

        private fun nearestIndex(scrollX: Int): Int {
            if (chipViews.isEmpty() || width <= 0) return selected
            val center = scrollX + width / 2f
            var best = selected
            var bestD = Float.MAX_VALUE
            for (i in chipViews.indices) {
                val w = chipViews[i].wrap
                val d = abs(w.left + w.width / 2f - center)
                if (d < bestD) { bestD = d; best = i }
            }
            return best
        }

        private fun centerScrollX(idx: Int): Int {
            val c = chipViews.getOrNull(idx) ?: return scrollX
            val max = (chips.width - width).coerceAtLeast(0)
            return (c.wrap.left + c.wrap.width / 2 - width / 2).coerceIn(0, max)
        }

        private fun settleNow() {
            if (programmatic || !isOpen() || chipViews.isEmpty()) return
            val idx = nearestIndex(scrollX)
            if (idx != selected) pick(idx, fromStrip = true)
            val target = centerScrollX(selected)
            if (abs(target - scrollX) <= 1) return
            programmatic = true
            smoothScrollTo(target, 0)
            main.postDelayed({ programmatic = false }, 280L)
        }

        fun snapToSelected(animate: Boolean) {
            if (chipViews.isEmpty() || width <= 0) return
            cancelSettle()
            val target = centerScrollX(selected)
            if (!animate) {
                programmatic = true
                scrollTo(target, 0)
                programmatic = false
                return
            }
            if (abs(target - scrollX) <= 1) return
            programmatic = true
            smoothScrollTo(target, 0)
            main.postDelayed({ programmatic = false }, 280L)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            val action = ev.actionMasked
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    programmatic = false
                    cancelSettle()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val handled = super.onTouchEvent(ev)
                    scheduleSettle(120L)
                    return handled
                }
            }
            return super.onTouchEvent(ev)
        }

        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            if (programmatic || !isOpen() || chipViews.isEmpty() || width <= 0) return
            if (l == oldl) return
            val idx = nearestIndex(l)
            if (idx != selected) pick(idx, fromStrip = true)
            scheduleSettle(130L)
        }
    }

    /** 收起浮层（不回调，由宿主统一收尾） */
    fun hide() {
        openGen++
        main.removeCallbacks(compareHold)
        if (comparing) {
            comparing = false
            onCompare?.invoke(false)
        }
        compareBadge.animate().cancel()
        compareBadge.alpha = 0f
        compareBadge.visibility = GONE
        photoGesture = false
        pinchActive = false
        panning = false
        moved = false
        comparing = false
        velocity.clear()
        confirmSheet?.let { runCatching { it.closeQuietly() } }
        confirmSheet = null
        sdrSource = null
        linearSource = null
        animate().cancel()
        visibility = GONE
    }

    private fun makeThumb(src: Bitmap, maxDim: Int): Bitmap? = runCatching {
        val m = maxOf(src.width, src.height)
        val s = if (m > maxDim) maxDim.toFloat() / m else 1f
        val w = (src.width * s + 0.5f).toInt().coerceAtLeast(1)
        val h = (src.height * s + 0.5f).toInt().coerceAtLeast(1)
        if (s < 1f) Bitmap.createScaledBitmap(src, w, h, true)
        else Bitmap.createBitmap(src, 0, 0, w, h)
    }.getOrNull()
}