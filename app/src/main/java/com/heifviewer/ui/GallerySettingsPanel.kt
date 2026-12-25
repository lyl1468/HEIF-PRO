package com.heifviewer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Drawable
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import com.heifviewer.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 顶部设置按钮弹出的小菜单（深浅两套毛玻璃）。
 *
 * 四条硬规矩（都是用户明确提过的）：
 * 1. **不铺满**：宽 268dp，右边缘对齐设置按钮，高只够行内容 —— 是个临时浮层，不是抽屉；
 * 2. **就地弹出**：从按钮那一侧"长"出来（scale 0.90 → 1 + 一点下落），
 *    不用淡入淡出；透明度只在前 90ms 快速补上；
 * 3. 图标/文字全部线性、低饱和，随主题走灰阶或近黑；
 * 4. 手势、背板抓拍、选中块滑动动画与配色解耦：换主题只换色值，不动动效路径。
 *
 * 视觉规范（对齐 iOS 弹窗）：
 * - **整屏遮罩 = 压暗**：背景退一档，内容依然可辨识，玻璃感只留给卡片本身；
 * - 卡面 = 背板快照（按卡片位置取源矩形）+ 染色 + 顶部薄亮 + 下沿内阴影；
 * - 双层柔影：远层环境影 + 近层关键影；0.6dp 发丝描边；行与行之间只留空白，不画分隔线；
 * - 每行左标签 + 右侧分段控件。布局 / 时间 / 排序 / 底栏两档（或三档），「外观」三档（系统 / 浅色 / 深色）。
 * 文件夹弹窗（[FolderDialog]）复用同一套材质与遮罩，两套浮层不各画各的。
 */
class GallerySettingsPanel @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        private const val ROW_H = 44f
        private const val ENTRY_H = 50f
        private const val GROUP_GAP = 12f
        private const val PAD_H = 14f
        private const val PAD_V = 9f
        private const val DIV = 0.7f
        /** 轨道相对整行上下各收这么多：胶囊不贴行与行之间的分割线 */
        private const val TRACK_V = 5f
        /** 选中块相对轨道再收一圈，保持同心 */
        private const val PILL_IN = 3f
        private const val RADIUS = Material.RADIUS_MENU
        private const val W = 268f
        /** pressIdx 的特殊值：按在「赞赏作者」这一行上（普通行是 0..3，-1 是没按在控件上） */
        private const val DONATE_PRESS = -2
        /** pressIdx 的特殊值：按在「检查更新」这一行上 */
        private const val UPDATE_PRESS = -3
    }

    /** 一行配置：左标签 + 右侧分段选项（两档或三档） */
    private class RowDef(val label: String, val options: List<String>)

    private val rowDefs = listOf(
        RowDef("布局", listOf("正方形", "原始比例")),
        RowDef("时间", listOf("拍摄时间", "添加时间")),
        RowDef("排序", listOf("最新在下方", "最旧在下方")),
        RowDef("外观", listOf("系统", "浅色", "深色")),
        RowDef("底栏", listOf("靠左", "居中", "靠右")),
    )

    var onThumbMode: ((ThumbMode) -> Unit)? = null
    var onSortField: ((SortField) -> Unit)? = null
    /** 排序方向：false = 最新在下方（默认），true = 最旧在下方 */
    var onSortDir: ((Boolean) -> Unit)? = null
    var onAppearance: ((Appearance) -> Unit)? = null
    /** 底部切换胶囊的横向对齐：靠左 / 居中 / 靠右（[ModeSwitchBar] 的那三个常量） */
    var onTabAlign: ((Int) -> Unit)? = null
    var onDismiss: (() -> Unit)? = null
    /** 点「赞赏作者」：由 Activity 收起面板并打开赞赏卡 */
    var onDonate: (() -> Unit)? = null
    /** 点「检查更新」：由 Activity 收起面板并打开更新卡 */
    var onCheckUpdate: (() -> Unit)? = null

    /** 抓背板时要一起排除的兄弟层（设置遮罩、文件夹弹窗等），避免把遮罩拍进玻璃里 */
    var extraBackdropExclude: ((MutableList<View>) -> Unit)? = null

    private var thumb = ThumbMode.FILL
    private var field = SortField.TAKEN
    /** 排序方向：默认最新在下方；true = 最旧在下方 */
    private var newestAtTop = false
    private var appearance = Appearance.SYSTEM
    /** 底栏对齐：靠左 / 居中 / 靠右（默认居中） */
    private var tabAlign = ModeSwitchBar.CENTER

    private val card = RectF()
    private val segs = Array(rowDefs.size) { RectF() }
    /** 各行整行矩形（分割线按它算，不跟胶囊绑在一起） */
    private val rowsRect = Array(rowDefs.size) { RectF() }
    /** 入口分组：赞赏作者 + 检查更新 */
    private val groupRect = RectF()
    /** 分组第一行「赞赏作者」：整行可点 */
    private val donateRect = RectF()
    /** 分组第二行「检查更新」：整行可点，右侧带版本号 / 红点和箭头 */
    private val updateRect = RectF()
    private val segPos = FloatArray(rowDefs.size)
    /** 每一档正在滑向的目标；用来判断"是不是同一趟滑动"，避免被外部同步打断 */
    private val segTarget = FloatArray(rowDefs.size)
    private val segAnim = arrayOfNulls<android.animation.ValueAnimator>(rowDefs.size)

    private var closing = false
    private var animating = false

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val scrimPaint = Paint()
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.5f * density
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(14f)
        isSubpixelText = true
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(14f)
        isSubpixelText = true
    }
    private val selTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(14f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isSubpixelText = true
    }

    private val r = Path()
    private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(1.7f)
    }
    private val chevronPath = Path()

    /** 展开起点：设置按钮在父容器里的矩形，由 Activity 传入；让菜单从按钮里"长"出来 */
    private val anchor = RectF()
    private var anchorReady = false
    /** 当前帧的窗口矩形（按钮框 → 卡片框的插值），阴影 / 卡面 / 描边 / 内容共用它 */
    private val openRect = RectF()
    private val tmp = RectF()
    private var tintShader: LinearGradient? = null

    /** 预渲染缓存：阴影与卡面各一张位图，展开时每帧只贴图，不再每帧做模糊阴影/建渐变 */
    private var shadowCache: Bitmap? = null
    private var shadowPad = 0
    private var faceCache: Bitmap? = null
    private var faceCacheForFrost: Bitmap? = null
    private val shadowDrawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val faceDrawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val faceSrc = Rect()

    /** 毛玻璃背板：展开那一刻从相册画面抓的一张模糊快照 */
    private var frost: Bitmap? = null
    private val frostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = true
        // 透上来的背板先去饱和：玻璃底下只该有淡淡的色相，不该是原色
        colorFilter = android.graphics.ColorMatrixColorFilter(
            android.graphics.ColorMatrix().apply { setSaturation(Material.FROST_DESAT) }
        )
    }
    private val frostMap = Matrix()
    private var frostShader: BitmapShader? = null
    private var frostShaderFor: Bitmap? = null
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // 手势
    private var downIn = false
    private var downX = 0f
    private var downY = 0f
    /** 按下时命中的分段行（-1 = 没按在控件上），只用来给整颗横条胶囊按压反馈 */
    private var pressIdx = -1

    /** 检查更新那一行右侧的版本号；有新版时换成最新版本号并亮红点 */
    private var updateHint: String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")
    private var updateHasNew = false
    private val groupPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val groupRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.6f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 0.7f * density
    }
    private val heartIcon: Drawable? = context.getDrawable(R.drawable.ic_heart_fill_sf)
    private val updateIcon: Drawable? = context.getDrawable(R.drawable.ic_reload_sf)

    fun setUpdateState(versionName: String?, hasNew: Boolean) {
        val hint = versionName?.trim().orEmpty()
        if (hint.isEmpty()) return
        if (hint == updateHint && hasNew == updateHasNew) return
        updateHint = hint
        updateHasNew = hasNew
        invalidate()
    }

    /**
     * 分段胶囊的按压缩放：按全站分段档 [ButtonKind.SEGMENTED] 只放大 1.04
     * （34 → 35.36，上限 36），比底栏胶囊克制得多；整条轨道 / 选中片 / 文字一起放大。
     *
     * 这颗控件是自己画的，没有 View 可以 animate，所以缩放值也自己驱动：
     * 缩的是整颗胶囊，不是其中某一格；放大后仍落在本行上下留白与卡片内边距内，
     * 不会压到上下相邻的胶囊，也不会被卡片裁切。
     */
    private var pressK = 1f
    private var pressAnim: android.animation.ValueAnimator? = null

    private fun pressKTo(target: Float, ms: Long, ip: android.animation.TimeInterpolator) {
        pressAnim?.cancel()
        if (pressK == target) return
        val a = android.animation.ValueAnimator.ofFloat(pressK, target)
        a.duration = ms
        a.interpolator = ip
        a.addUpdateListener {
            pressK = it.animatedValue as Float
            invalidate()
        }
        a.start()
        pressAnim = a
    }

    private fun pressDown() = pressKTo(ButtonKind.SEGMENTED.pressScale, Press.DOWN_MS, Curves.Decel)

    private fun pressUp() = pressKTo(1f, Press.UP_MS, Press.BOUNCE)
    /** 整屏换肤淡化期间，选中块先钉在原处（否则旧帧淡出的那 280ms 会和滑走的新帧叠成双影） */
    private var pillHold = false

    init {
        isClickable = true
        visibility = GONE
    }

    fun setState(t: ThumbMode, f: SortField, newestTop: Boolean, appearance: Appearance, align: Int) {
        thumb = t
        field = f
        newestAtTop = newestTop
        this.appearance = appearance
        tabAlign = when (align) {
            ModeSwitchBar.START -> ModeSwitchBar.START
            ModeSwitchBar.END -> ModeSwitchBar.END
            else -> ModeSwitchBar.CENTER
        }
        syncSeg(0, if (t == ThumbMode.FIT) 1f else 0f)
        syncSeg(1, if (f == SortField.ADDED) 1f else 0f)
        syncSeg(2, if (newestTop) 1f else 0f)
        syncSeg(3, appearance.ordinal.toFloat())
        // 底栏三档：靠左 / 居中 / 靠右
        syncSeg(4, alignSlot(tabAlign))
        invalidate()
    }

    /** 对齐值 → 这一行里的格位：靠左 0、居中 1、靠右 2 */
    private fun alignSlot(a: Int): Float = when (a) {
        ModeSwitchBar.CENTER -> 1f
        ModeSwitchBar.END -> 2f
        else -> 0f
    }

    /** 这一行的格位 → 对齐值 */
    private fun slotAlign(j: Int): Int = when (j) {
        1 -> ModeSwitchBar.CENTER
        2 -> ModeSwitchBar.END
        else -> ModeSwitchBar.START
    }

    /**
     * 把某一行的选中块对到目标格。
     *
     * 用户刚点完那一刻，[slide] 已经在往同一个目标滑了：这时不能硬拽回原位再让它重滑，
     * 否则点「深色」会看到胶囊先弹回「浅色」再滑过去。只有目标真的不一致（外部改主题）
     * 才中断动画、直接落位。
     */
    private fun syncSeg(i: Int, target: Float) {
        // 整屏淡化的那 280ms 里胶囊钉在原处：两帧位置一致才不会有双影
        if (pillHold && i == 3) return
        val anim = segAnim[i]
        val running = anim != null && anim.isRunning
        // 已经在往同一个目标滑（或刚点完、马上要滑）→ 别抢，让动画自己走过去。
        // 否则"系统(深) → 深色"这种不改明暗的切换，胶囊会被这里先钉死，看着是硬跳。
        if (abs(segTarget[i] - target) < 0.01f &&
            (running || abs(segPos[i] - target) > 0.01f)
        ) return
        anim?.cancel()
        segTarget[i] = target
        segPos[i] = target
    }

    /** 整屏换肤淡化开始：这段时间选中块原地不动，等 [releasePill] */
    fun holdPill() {
        pillHold = true
    }

    /** 淡化结束：把攒下的那一档滑过去 */
    fun releasePill() {
        pillHold = false
        val want = segTarget[3]
        if (abs(segPos[3] - want) > 0.01f) {
            slide(3, want)
        } else {
            segPos[3] = want
            invalidate()
        }
    }

    fun isOpen(): Boolean = visibility == VISIBLE && !closing

    /**
     * 主题就地切换：
     * - 染色渐变是建卡时按旧主题建的缓存，必须重建，否则浅色主题下卡片还是深色玻璃；
     * - 背板重抓一张新主题下的画面；
     * - 文字/轨道/选中块颜色每帧从调色板读，重绘一帧即可。
     */
    fun refreshTheme() {
        clearFaceCache()
        // 还没量过尺寸时 card 是空的，渐变建出来是退化的，等 layoutCard 再建
        if (card.height() > 0f) tintShader = Material.tintShader(card.top, card.bottom)
        grabFrost()
        frostShaderFor = null
        invalidate()
    }

    private var pendingLayoutListener: View.OnLayoutChangeListener? = null

    fun open() {
        animate().cancel()
        pendingLayoutListener?.let { removeOnLayoutChangeListener(it) }
        pendingLayoutListener = null
        closing = false
        // 打开就要看到确定的状态：万一上一次换肤的收尾回调被打断（比如切到后台），
        // 这里把"淡化期间先别动"的锁解开，否则胶囊会一直冻在旧档
        pillHold = false
        // 必须在 visibility=VISIBLE 之前抓：拍的是"面板还没出现时"的相册画面
        grabFrost()
        visibility = VISIBLE
        // 先以几乎不可见的状态等待布局，避免首帧闪一下完整卡片
        scaleX = 0.28f
        scaleY = 0.28f
        alpha = 0f
        invalidate()

        val begin = {
            if (visibility == VISIBLE && !closing) {
                // 首帧前预热阴影 / 卡面缓存，动画过程只做 RenderNode 的缩放与透明度属性变化
                ensureShadowCache()
                ensureFaceCache()
                var px = card.right
                if (anchorReady) {
                    val pv = parent as? View
                    if (pv != null) {
                        val a = IntArray(2); val b = IntArray(2)
                        getLocationInWindow(a)
                        pv.getLocationInWindow(b)
                        px = anchor.centerX() - (a[0] - b[0])
                    } else {
                        px = anchor.centerX()
                    }
                }
                // 横向以按钮中心为原点，纵向从卡片上沿（按钮正下方）向外展开
                val py = 0f
                pivotX = px
                pivotY = py
                // 动画期间不画大面积的柔影纹理，只画卡面，减轻 GPU 混合带宽
                animating = true
                invalidate()
                // 原点 = 设置按钮中心：从按钮里向外弹出，回弹也绕按钮
                animate()
                    .alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(320L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.8f))
                    .withEndAction {
                        if (!closing && visibility == VISIBLE) {
                            animating = false
                            invalidate()
                        }
                    }
                    .start()
            }
        }
        if (width > 0 && card.width() > dp(8f)) {
            begin()
        } else {
            val l = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (width > 0 && card.width() > dp(8f)) {
                    pendingLayoutListener?.let { removeOnLayoutChangeListener(it) }
                    pendingLayoutListener = null
                    begin()
                }
            }
            pendingLayoutListener = l
            addOnLayoutChangeListener(l)
        }
    }

    fun close() {
        if (visibility != VISIBLE || closing) return
        pendingLayoutListener?.let { removeOnLayoutChangeListener(it) }
        pendingLayoutListener = null
        animate().cancel()
        closing = true
        animating = true
        invalidate()
        animate()
            .alpha(0f).scaleX(0.45f).scaleY(0.45f)
            .setDuration(170L)
            .setInterpolator(Curves.Decel)
            .withEndAction {
                if (closing) {
                    visibility = GONE
                    closing = false
                    animating = false
                    alpha = 1f
                    scaleX = 1f
                    scaleY = 1f
                    releaseFrost()
                }
            }
            .start()
    }

    // ---------------------------------------------------------------- 背板

    /**
     * 抓一张相册画面的模糊背板。
     *
     * 抓的是**父容器的画面**而不是自己：面板收起时是 GONE，自身 width/height 为 0；
     * 同时把 this 排除掉，否则拍到的是上一轮还没消失的面板。
     */
    private fun grabFrost() {
        releaseFrost()
        val host = parent as? ViewGroup ?: return
        val excludes = mutableListOf<View>(this)
        extraBackdropExclude?.invoke(excludes)
        frost = Frost.backdrop(host, excludes)
    }

    private fun clearFaceCache() {
        faceCache?.let { if (!it.isRecycled) runCatching { it.recycle() } }
        faceCache = null
        faceCacheForFrost = null
    }

    private fun releaseFrost() {
        clearFaceCache()
        val b = frost ?: return
        frost = null
        frostShader = null
        frostShaderFor = null
        if (!b.isRecycled) runCatching { b.recycle() }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        releaseFrost()
        shadowCache?.let { if (!it.isRecycled) runCatching { it.recycle() } }
        shadowCache = null
    }

    // ---------------------------------------------------------------- 几何

    /** 卡片顶边：由 Activity 给（顶栏底边再往下 6dp），状态栏高度变化也不会压到状态栏底下 */
    private var topOffset = dp(64f)

    private fun measureCardWidth(): Float =
        context.dialogWidth(resources.displayMetrics.widthPixels, wide = true).toFloat()
    private fun measureCardHeight(): Float =
        // 上：第一行胶囊轨道到卡片顶 = PAD_V + TRACK_V = PAD_H；左右 = PAD_H；下：入口分组到底 = PAD_H
        // 四边留白等距，入口分组不能再贴着卡片底边
        dp(PAD_V) + (dp(ROW_H) + dp(DIV)) * rowDefs.size +
            dp(GROUP_GAP) + dp(ENTRY_H) * 2 + dp(DIV) + dp(PAD_H)

    fun setTopOffset(px: Float) {
        if (abs(px - topOffset) < 0.5f) return
        topOffset = px
        applyPosition()
        invalidate()
    }

    private fun applyPosition() {
        val dm = resources.displayMetrics
        val cw = measureCardWidth()
        // 面板 view 就是卡片本体（不含上方阴影留边），整块位于顶栏之下；动画不压顶栏，避免整条毛玻璃顶栏每帧重绘
        translationX = dm.widthPixels - dp(16f) - cw
        translationY = topOffset
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cw = measureCardWidth().roundToInt().coerceAtLeast(1)
        val ch = measureCardHeight().roundToInt().coerceAtLeast(1)
        setMeasuredDimension(cw, ch)
    }

    private fun layoutCard() {
        clearFaceCache()
        shadowCache?.let { if (!it.isRecycled) runCatching { it.recycle() } }
        shadowCache = null
        val w = measureCardWidth()
        val h = measureCardHeight()
        card.set(0f, 0f, w, h)

        val segR = card.right - dp(PAD_H)
        for (i in rowDefs.indices) {
            val labelW = labelPaint.measureText(rowDefs[i].label)
            val segL = card.left + dp(PAD_H) + labelW + dp(14f)
            val t = card.top + dp(PAD_V) + (dp(ROW_H) + dp(DIV)) * i
            rowsRect[i].set(segL, t, segR, t + dp(ROW_H))
            segs[i].set(segL, t + dp(TRACK_V), segR, t + dp(ROW_H) - dp(TRACK_V))
        }
        val dt = card.top + dp(PAD_V) + (dp(ROW_H) + dp(DIV)) * rowDefs.size + dp(GROUP_GAP)
        groupRect.set(card.left + dp(PAD_H), dt, card.right - dp(PAD_H), dt + dp(ENTRY_H) * 2 + dp(DIV))
        donateRect.set(groupRect.left, dt, groupRect.right, dt + dp(ENTRY_H))
        val ut = dt + dp(ENTRY_H) + dp(DIV)
        updateRect.set(groupRect.left, ut, groupRect.right, ut + dp(ENTRY_H))
        tintShader = Material.tintShader(card.top, card.bottom)
        frostShaderFor = null
        applyPosition()
    }

    /**
     * Activity 在 open() 之前把设置按钮的矩形（同一父容器坐标）交进来。
     * 取不到（按钮还没布局完）就退回"卡片整体展开"，不能因为没有锚点就丢动画。
     */
    fun setAnchor(rect: RectF) {
        anchor.set(rect)
        anchorReady = rect.width() > dp(8f) &&
            rect.height() > dp(8f) &&
            card.width() > dp(8f)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutCard()
    }

    // ---------------------------------------------------------------- 绘制

    override fun onDraw(c: Canvas) {
        if (card.width() <= dp(8f) || card.height() <= dp(8f)) return
        val rad = dp(RADIUS)
        r.reset()
        r.addRoundRect(card, rad, rad, Path.Direction.CW)

        if (!animating) drawShadowCache(c, card, 255)
        drawFaceCache(c, card, 255)

        c.save()
        c.clipPath(r)
        drawRows(c, 255)
        c.restore()
    }

    private fun drawRows(c: Canvas, contentA: Int) {
        val fm = textPaint.fontMetrics
        for (i in rowDefs.indices) {
            val def = rowDefs[i]
            val s2 = segs[i]
            val count = def.options.size
            val segW = s2.width() / count
            val ty = (s2.top + s2.bottom) / 2f - (fm.ascent + fm.descent) / 2f

            labelPaint.color = scaledColor(Theme.palette.label, contentA)
            c.drawText(def.label, card.left + dp(PAD_H), ty, labelPaint)

            // 按下某一行时整颗横条胶囊（轨道、选中片、文字）按分段档 1.04 一起放大；
            // 轨道本来就上下各留 5dp，1.04 只多 0.68dp，不会压到上下相邻的胶囊，也不会被卡片裁切。
            // 不画单格按压高亮：放大的对象只有整条胶囊，不是其中的某一颗按钮。
            val pressedRow = pressIdx == i
            if (pressedRow) {
                c.save()
                c.scale(pressK, pressK, s2.centerX(), s2.centerY())
            }

            val trackRad = s2.height() / 2f
            trackPaint.color = scaledColor(Theme.palette.trackFill, contentA)
            c.drawRoundRect(s2, trackRad, trackRad, trackPaint)
            trackRimPaint.color = scaledColor(Theme.palette.trackRim, contentA)
            c.drawRoundRect(s2, trackRad, trackRad, trackRimPaint)

            val pos = segPos[i].coerceIn(0f, (count - 1).toFloat())
            val pillIn = dp(PILL_IN)
            tmp.set(
                s2.left + segW * pos + pillIn, s2.top + pillIn,
                s2.left + segW * (pos + 1) - pillIn, s2.bottom - pillIn
            )
            knobPaint.color = scaledColor(Theme.palette.knobFill, contentA)
            c.drawRoundRect(tmp, tmp.height() / 2f, tmp.height() / 2f, knobPaint)

            val selIdx = Math.round(pos)
            for (j in 0 until count) {
                val cx = s2.left + segW * (j + 0.5f)
                val selected = j == selIdx
                val p = if (selected) selTextPaint else textPaint
                p.color = if (selected) {
                    scaledColor(Theme.palette.segSelected, contentA)
                } else {
                    scaledColor(Theme.palette.segMuted, contentA)
                }
                val tw = p.measureText(def.options[j])
                c.drawText(def.options[j], cx - tw / 2f, ty, p)
            }

            if (pressedRow) c.restore()
        }

        // 入口分组：赞赏作者 + 检查更新（毛玻璃分组底 + 发丝边）
        groupPaint.color = scaledColor(Theme.palette.rowFill, contentA)
        c.drawRoundRect(groupRect, dp(16f), dp(16f), groupPaint)
        groupRimPaint.color = scaledColor(Theme.palette.hairline, contentA)
        c.drawRoundRect(groupRect, dp(16f), dp(16f), groupRimPaint)

        drawEntryRow(
            c, donateRect, "赞赏作者", heartIcon, 0xFFFF375F.toInt(),
            0x26FF375F, "", false,
            pressIdx == DONATE_PRESS, contentA, fm
        )
        drawEntryRow(
            c, updateRect, "检查更新", updateIcon, Theme.palette.accent,
            (Theme.palette.accent and 0x00FFFFFF) or 0x26000000,
            updateHint, updateHasNew,
            pressIdx == UPDATE_PRESS, contentA, fm
        )

        // 两行之间的发丝分隔线
        dividerPaint.color = scaledColor(Theme.palette.divider, contentA)
        val divY = donateRect.bottom
        c.drawLine(groupRect.left, divY, groupRect.right, divY, dividerPaint)
    }

    private fun drawEntryRow(
        c: Canvas,
        row: RectF,
        title: String,
        icon: Drawable?,
        iconTint: Int,
        iconBg: Int,
        hint: String,
        showDot: Boolean,
        pressed: Boolean,
        contentA: Int,
        fm: Paint.FontMetrics,
    ) {
        val cy = row.centerY()
        val ty = cy - (fm.ascent + fm.descent) / 2f
        if (pressed) {
            c.save()
            c.scale(pressK, pressK, row.centerX(), row.centerY())
        }

        // 30dp 圆角图标底
        val icoSize = dp(30f)
        val iconRect = RectF(row.left + dp(12f), cy - icoSize / 2f, row.left + dp(12f) + icoSize, cy + icoSize / 2f)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        bgPaint.color = scaledColor(iconBg, contentA)
        c.drawRoundRect(iconRect, dp(9f), dp(9f), bgPaint)
        if (icon != null) {
            // SF 符号本身不是正方形（heart.fill 26×24.13、更新箭头 24×20.15）：
            // 按原始宽高比等比缩放到 17dp 框内居中，不能直接塞进正方形 bounds 拉变形
            val maxSide = dp(17f)
            val iw = icon.intrinsicWidth.coerceAtLeast(1)
            val ih = icon.intrinsicHeight.coerceAtLeast(1)
            val scale = maxSide / max(iw, ih)
            val w = (iw * scale).roundToInt().coerceAtLeast(1)
            val h = (ih * scale).roundToInt().coerceAtLeast(1)
            val cx = iconRect.centerX().roundToInt()
            val cyi = cy.roundToInt()
            icon.setBounds(cx - w / 2, cyi - h / 2, cx - w / 2 + w, cyi - h / 2 + h)
            icon.colorFilter = PorterDuffColorFilter(scaledColor(iconTint, contentA), PorterDuff.Mode.SRC_IN)
            icon.draw(c)
            icon.colorFilter = null
        }

        labelPaint.color = scaledColor(Theme.palette.textBright, contentA)
        c.drawText(title, row.left + dp(52f), ty, labelPaint)

        val arrowW = dp(6f)
        val arrowRight = row.right - dp(12f)
        val arrowGap = dp(6f)
        textPaint.color = scaledColor(Theme.palette.segMuted, contentA)
        val hintW = if (hint.isNotEmpty()) textPaint.measureText(hint) else 0f
        val hintRight = arrowRight - arrowW - arrowGap
        var hintLeft = hintRight
        if (hint.isNotEmpty()) {
            hintLeft = hintRight - hintW
            c.drawText(hint, hintLeft, ty, textPaint)
        }
        if (showDot) {
            val r = dp(3.5f)
            val cx = hintLeft - dp(6f) - r
            dotPaint.color = scaledColor(if (Theme.isDark) 0xFFFF453A.toInt() else 0xFFFF3B30.toInt(), contentA)
            c.drawCircle(cx, cy, r, dotPaint)
        }

        chevronPaint.color = scaledColor(Theme.palette.segMuted, contentA)
        val ax = arrowRight - arrowW
        chevronPath.reset()
        chevronPath.moveTo(ax, cy - dp(5f))
        chevronPath.lineTo(ax + dp(4.6f), cy)
        chevronPath.lineTo(ax, cy + dp(5f))
        c.drawPath(chevronPath, chevronPaint)

        if (pressed) c.restore()
    }

    /** 基础 ARGB 色按面板入场透明度 a(0..255) 缩 alpha，RGB 不变 */
    private fun scaledColor(argb: Int, a: Int): Int {
        val base = Color.alpha(argb)
        return Color.argb(
            (base * a / 255f).toInt().coerceIn(0, 255),
            Color.red(argb), Color.green(argb), Color.blue(argb)
        )
    }

    private fun ensureShadowCache(): Bitmap? {
        val cw = card.width()
        val ch = card.height()
        if (cw <= dp(8f) || ch <= dp(8f)) return null
        shadowCache?.let { if (!it.isRecycled) return it }
        val pad = dp(48f).roundToInt()
        val bw = cw.roundToInt().coerceAtLeast(1) + pad * 2
        val bh = ch.roundToInt().coerceAtLeast(1) + pad * 2
        val bmp = runCatching { Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return null
        val cc = Canvas(bmp)
        val p = Path()
        p.addRoundRect(RectF(pad.toFloat(), pad.toFloat(), pad + cw, pad + ch), dp(RADIUS), dp(RADIUS), Path.Direction.CW)
        val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
        Material.shadowPair(shadow, this, p, cc, 255)
        shadowCache = bmp
        shadowPad = pad
        return bmp
    }

    private fun drawShadowCache(c: Canvas, rect: RectF, a: Int) {
        val bmp = ensureShadowCache() ?: return
        val sx = rect.width() / card.width().coerceAtLeast(1f)
        val sy = rect.height() / card.height().coerceAtLeast(1f)
        shadowDrawPaint.alpha = a.coerceIn(0, 255)
        c.save()
        c.translate(rect.left - shadowPad * sx, rect.top - shadowPad * sy)
        c.scale(sx, sy)
        c.drawBitmap(bmp, 0f, 0f, shadowDrawPaint)
        c.restore()
    }

    /** 卡面整张预渲染（毛玻璃 + 染色 + 薄亮 + 厚度 + 发丝边），尺寸/主题/背板变化才重建 */
    private fun ensureFaceCache(): Bitmap? {
        val fr = frost
        val validFrost = fr != null && !fr.isRecycled
        if (faceCache != null && !faceCache!!.isRecycled && faceCacheForFrost === (if (validFrost) fr else null)) {
            return faceCache
        }
        val cw = card.width()
        val ch = card.height()
        if (cw <= dp(8f) || ch <= dp(8f)) return null
        clearFaceCache()
        val bw = cw.roundToInt().coerceAtLeast(1)
        val bh = ch.roundToInt().coerceAtLeast(1)
        val bmp = runCatching { Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return null
        val cc = Canvas(bmp)
        cc.translate(-card.left, -card.top)
        val cp = Path()
        cp.addRoundRect(card, dp(RADIUS), dp(RADIUS), Path.Direction.CW)
        if (validFrost) {
            ensureFrostShader(fr!!)
            frostPaint.shader = frostShader
            frostPaint.alpha = 255
            cc.drawPath(cp, frostPaint)
            frostPaint.shader = null
            tintShader = Material.tintShader(card.top, card.bottom)
            tintPaint.shader = tintShader
            tintPaint.alpha = 255
            cc.drawPath(cp, tintPaint)
            tintPaint.shader = null
            sheenPaint.shader = Material.sheenShader(card.top, card.bottom)
            sheenPaint.alpha = 255
            cc.drawPath(cp, sheenPaint)
            sheenPaint.shader = null
            innerPaint.shader = Material.bottomInnerShader(card.top, card.bottom)
            innerPaint.alpha = 255
            cc.drawPath(cp, innerPaint)
            innerPaint.shader = null
        } else {
            val bg = Paint(Paint.ANTI_ALIAS_FLAG)
            bg.shader = Material.fallbackShader(card.top, card.bottom)
            bg.alpha = 255
            cc.drawPath(cp, bg)
            sheenPaint.shader = Material.sheenShader(card.top, card.bottom)
            sheenPaint.alpha = 255
            cc.drawPath(cp, sheenPaint)
            sheenPaint.shader = null
        }
        cc.drawPath(cp, Material.rimPaint(this, card))
        faceCache = bmp
        faceCacheForFrost = if (validFrost) fr else null
        faceSrc.set(0, 0, bw, bh)
        return faceCache
    }

    private fun drawFaceCache(c: Canvas, rect: RectF, a: Int) {
        val bmp = ensureFaceCache() ?: return
        faceDrawPaint.alpha = a.coerceIn(0, 255)
        c.drawBitmap(bmp, faceSrc, rect, faceDrawPaint)
    }

    /** 把背板上卡片那一块映射到卡片矩形，缓存到 frost 换为止 */
    private fun ensureFrostShader(fr: Bitmap) {
        if (frostShaderFor === fr && frostShader != null) return
        frostShaderFor = fr
        val sx = card.left * Frost.SCALE
        val sy = card.top * Frost.SCALE
        val sw = (card.width() * Frost.SCALE).coerceAtLeast(1f)
        val sh = (card.height() * Frost.SCALE).coerceAtLeast(1f)
        val kx = card.width() / sw
        val ky = card.height() / sh
        frostMap.setScale(kx, ky)
        frostMap.postTranslate(card.left - sx * kx, card.top - sy * ky)
        frostShader = BitmapShader(fr, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(frostMap)
        }
    }

    /** 卡片顶部那一条薄亮，玻璃反光感的来源 */
    private fun applySheen(c: Canvas, a: Int) {
        sheenPaint.shader = Material.sheenShader(card.top, card.bottom)
        sheenPaint.alpha = a
        c.drawPath(r, sheenPaint)
        sheenPaint.shader = null
    }

    /** 下沿内阴影：玻璃有厚度，不是一张压在画面上的不干胶 */
    private fun applyThickness(c: Canvas, a: Int) {
        innerPaint.shader = Material.bottomInnerShader(card.top, card.bottom)
        innerPaint.alpha = a
        c.drawPath(r, innerPaint)
        innerPaint.shader = null
    }

    /** 平滑阶跃 0..1：内容淡入用它，端点导数为 0，不会突然冒出来 */
    private fun smooth(x: Float): Float {
        val u = x.coerceIn(0f, 1f)
        return u * u * (3f - 2f * u)
    }

    /** 展开时"先冲后收"的位移曲线，和 Open 那条是同一个脾气 */
    private fun easeOutCubic(x: Float): Float {
        val u = 1f - x
        return 1f - u * u * u
    }

    // ---------------------------------------------------------------- 交互

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (visibility != VISIBLE || closing) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downIn = card.contains(e.x, e.y)
                downX = e.x
                downY = e.y
                val segIdx = (0 until rowDefs.size).firstOrNull { segs[it].contains(e.x, e.y) } ?: -1
                pressIdx = when {
                    segIdx >= 0 -> segIdx
                    donateRect.contains(e.x, e.y) -> DONATE_PRESS
                    updateRect.contains(e.x, e.y) -> UPDATE_PRESS
                    else -> -1
                }
                if (pressIdx != -1) pressDown()
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val segIdx = (0 until rowDefs.size).firstOrNull { segs[it].contains(e.x, e.y) } ?: -1
                val idx = when {
                    segIdx >= 0 -> segIdx
                    donateRect.contains(e.x, e.y) -> DONATE_PRESS
                    updateRect.contains(e.x, e.y) -> UPDATE_PRESS
                    else -> -1
                }
                if (idx != pressIdx) {
                    pressIdx = idx
                    if (idx != -1) pressDown() else pressUp()
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val hadPress = pressIdx != -1
                val wasDonate = pressIdx == DONATE_PRESS
                val wasUpdate = pressIdx == UPDATE_PRESS
                pressIdx = -1
                pressUp()
                invalidate()
                if (!downIn || !card.contains(e.x, e.y) ||
                    abs(e.x - downX) > dp(12f) || abs(e.y - downY) > dp(12f)
                ) {
                    onDismiss?.invoke()
                    return true
                }
                val idx = (0 until rowDefs.size).firstOrNull { segs[it].contains(e.x, e.y) } ?: -1
                when {
                    idx >= 0 -> {
                        val want = segIndexAt(idx, e.x)
                        if (abs(segPos[idx] - want) > 0.01f) pick(idx, want)
                    }
                    wasDonate && donateRect.contains(e.x, e.y) -> {
                        onDonate?.invoke()
                    }
                    wasUpdate && updateRect.contains(e.x, e.y) -> {
                        onCheckUpdate?.invoke()
                    }
                    !hadPress -> {
                        // 按在卡面空白处松手 → 收起；按在控件上、只是没改变选择 → 保持打开
                        onDismiss?.invoke()
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressIdx = -1
                pressUp()
                invalidate()
                return true
            }
        }
        return true
    }

    /** 某一行里 x 落在哪一档（0..count-1） */
    private fun segIndexAt(idx: Int, x: Float): Int {
        val s2 = segs[idx]
        val count = rowDefs[idx].options.size
        val segW = s2.width() / count
        return ((x - s2.left) / segW).toInt().coerceIn(0, count - 1)
    }

    private fun pick(idx: Int, want: Int) {
        // 外观行的滑动要等换肤淡化结束才开始，交给下面的分支决定
        if (idx != 3) slide(idx, want.toFloat())
        when (idx) {
            0 -> {
                thumb = if (want > 0) ThumbMode.FIT else ThumbMode.FILL
                onThumbMode?.invoke(thumb)
            }
            1 -> {
                field = if (want > 0) SortField.ADDED else SortField.TAKEN
                onSortField?.invoke(field)
            }
            2 -> {
                newestAtTop = want > 0
                onSortDir?.invoke(newestAtTop)
            }
            3 -> {
                appearance = Appearance.entries[want]
                // 先把目标记下：可能要等整屏淡化结束才真正滑过去
                segTarget[3] = want.toFloat()
                onAppearance?.invoke(appearance)
                if (!pillHold) slide(3, want.toFloat())
            }
            else -> {
                tabAlign = slotAlign(want)
                onTabAlign?.invoke(tabAlign)
            }
        }
    }

    /** 选中块滑过去：190ms，带一点过冲，和网格那边的弹簧是一个脾气 */
    private fun slide(idx: Int, want: Float) {
        segAnim[idx]?.cancel()
        val from = segPos[idx]
        segTarget[idx] = want
        val anim = android.animation.ValueAnimator.ofFloat(from, want)
        anim.duration = 190
        anim.interpolator = Curves.Spring
        anim.addUpdateListener {
            segPos[idx] = it.animatedValue as Float
            invalidate()
        }
        // 过冲收尾时把落点钉死：弹簧曲线最后一帧偶尔差千分之几，肉眼是"没贴齐"
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: android.animation.Animator) {
                if (segAnim[idx] === a) {
                    segPos[idx] = want
                    segTarget[idx] = want
                    invalidate()
                }
            }
        })
        anim.start()
        segAnim[idx] = anim
    }
}
