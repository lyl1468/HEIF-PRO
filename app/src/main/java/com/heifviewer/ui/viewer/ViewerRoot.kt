package com.heifviewer.ui.viewer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.InputDevice
import android.view.MotionEvent
import android.view.MotionEvent.PointerCoords
import android.view.MotionEvent.PointerProperties
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import com.heifviewer.HeifLoader
import com.heifviewer.ui.Curves
import com.heifviewer.ui.Motion
import com.heifviewer.ui.dp
import com.heifviewer.ui.hermite01
import com.heifviewer.ui.fitRect
import com.heifviewer.ui.lerp
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/**
 * 查看器唯一的手势仲裁者。
 *
 * 所有子 View（照片页、详情卡）都不接触摸；这里用一条状态机把一次手势分给
 * 翻页 / 图片平移 / 捏合 / 抽屉 / 下滑退出。屏幕坐标只在这里算一次，位移再往下发。
 *
 * 与上一版相比的关键改动：
 *   1. 放大态是"双轴平移"，不再因为先竖后横就丢掉横向位移；
 *   2. 捏合自己算 span/质心，第二根手指落下立刻响应，不吃 ScaleGestureDetector 的 slop；
 *   3. 捏合后留下一根手指，直接接着平移，不需要抬手重按；
 *   4. 松手交给 PhotoSurface / PhotoDeck / DetailSheet 的弹簧，带初速，不再固定时长；
 *   5. 下滑退出允许横向跟随，阈值按"位移 + 速度投影"判定。
 *
 * 状态机：
 *   IDLE → (横) PAGE / (竖) SHEET | DISMISS | PAN
 *   IDLE → (双指) PINCH → (留一指) PAN
 * 同一时刻只有一个状态在写位移。
 */
private const val LIVE_PRESS_MS = 280L

class ViewerRoot @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    interface Host {
        /** 问网格：这张照片现在在屏幕的哪个矩形里、以及格子里可见区域的占比；拿不到给 null */
        fun onGridAnchor(index: Int): FloatArray?
        /** 网格锚点拿不到时的兜底：返回入场时这张所在的格子矩形（入场源矩形） */
        fun onFallbackAnchor(index: Int): FloatArray?
        fun onTap()

        /**
         * 长按照片：实况照片在这一刻开始动。
         *
         * 由本层的手势机识别 —— 子 View 一律拿不到触摸，长按只能在这里判，
         * 计算量和「按下后不动 500ms」完全一致，不影响滑动 / 捏合。
         */
        fun onPhotoLongPress() {}
        /** 长按结束（抬手、滑走、被别的状态接管）：把动态收回去 */
        fun onPhotoLongPressEnd() {}
        /** 当前这一页到底有没有"动"可播：没有就别拦长按 */
        fun canLongPressPlay(): Boolean = false
        /** 视频播放中：上滑不拉详情抽屉（视频控件优先） */
        fun blocksSheet(): Boolean = false
        /** 上滑要拉开详情抽屉：视频此刻先停播回到海报，抽屉接管 */
        fun onSheetPullUp() {}

        /** 点了底部缩略条里的某一格，跳到那张 */
        fun onStripTap(index: Int)
        fun onChipTap()
        /** 手指按到 HDR 药丸：先把浮层自动隐藏计时往后推，别在抬手前把药丸淡没 */
        fun onChipPressDown() {}
        /** 点了实况药丸：播一遍 / 再点一下收 */
        fun onLiveChipTap() {}
        /** 手指按到实况药丸：同上，别让药丸在按下后消失 */
        fun onLiveChipPressDown() {}
        /** 手指落到照片上（不在药丸上）：按钮起播的那一份要就地收住 */
        fun onPhotoTouchDown() {}
        /** 双指或双击把照片放大：查看器收起全部浮层，渐隐进入沉浸模式 */
        fun onPhotoZoomIn() {}
        fun onDismissStarted()
        /** 有手指/动画在动：外层据此短暂升到 120Hz，静下来再收回 */
        fun onMotionActive() {}
        /** 退场被拽回来了：按钮要跟着回来（默认什么都不用做） */
        fun onDismissCancelled() {}
        fun finishViewer()
    }

    var host: Host? = null
    var deck: PhotoDeck? = null
    var sheet: DetailSheet? = null
    var scrim: View? = null
    var chip: View? = null
    /** 视频页不可点的 HDR 状态标识：点它不触发播放/显隐，只当展示 */
    var videoHdr: View? = null
    /** 实况药丸（左上角那颗 LIVE）：和 HDR 各有各的命中框 */
    var liveChip: View? = null
    var back: View? = null

    /** HDR 药丸这一串手势是不是从它身上起手的（根层独占触摸，回弹由本层喂） */
    private var chipPressed = false
    /** 实况药丸同上 */
    private var liveChipPressed = false
    /** 这一串手势已经变成"长按播放"（抬起时要负责收掉） */
    private var longPressed = false
    /**
     * 实况已经起播、手指还没抬起：整条手势流被锁死。
     *
     * 从按下判定成立那一刻起，到 UP/CANCEL 为止，MOVE 位移多大都不算数 ——
     * 不翻页、不缩放、不拖拽、不收 UI，第二根手指也一样。
     * 只有抬手才停播、才解锁，下一次接触才恢复正常。
     */
    private var liveLock = false
    /** 自管长按计时：系统默认 400~500ms 才触发，手感偏慢；这里 280ms 起播 */
    private var livePressRunnable: Runnable? = null
    var chrome: ChromeOverlay? = null

    /** 大图模式底部缩略条：只画，触摸由本层统一收 */
    var strip: FilmstripBar? = null

    /** 底部工具排（收藏 / 详情一组的玻璃胶囊）：整块不接手势，交给里面两颗真按钮 */
    var actions: View? = null

    /** 查看器里的详情信息钮：和爱心同一组 */
    var info: View? = null

    /** 底栏最左那颗分享钮：也是"真按钮"，触摸要放行给它自己 */
    var share: View? = null

    /** 视频播放控件层：落在它按钮/进度条上时整串放行给子 View */
    var videoUi: VideoControlsView? = null

    /** 常驻爱心：真按钮，这一层不接管它身上的触摸，否则永远点不到 */
    var heart: View? = null

    /** 常驻删除：同上，和爱心左右对称 */
    var trash: View? = null

    /** 盖在最上面的确认层（删除弹窗）：开着的时候整层不接手势，交给它自己 */
    var overlay: View? = null
    /** 第二个同类型的层（目录选择卡）：两张弹窗互斥，各check各的可见性 */
    var overlay2: View? = null
    /** 第三个同类型的层（分享与整理面板）：同样互斥，开着时本层不接手势 */
    var overlay3: View? = null
    /** 第四个同类型的层（滤镜编辑层）：开着时本层不接手势，由它自己处理 */
    var overlay4: View? = null
    /** 第五个同类型的层（导出/复制/移动进度层）：开着时本层不接手势，取消按钮才能点到 */
    var overlay5: View? = null
    /** 第六个同类型的层（分享钮展开的四功能菜单）：开着时本层不接手势 */
    var overlay6: View? = null

    /**
     * 顶部"让给系统"的条带高度（px）：状态栏那一条里落下的手指，本层一律不听。
     *
     * 查看器是全屏 edge-to-edge，状态栏区域也归这个 View，于是从最上面下拉
     * 控制中心/通知中心时，同一串事件既被系统拿去展开面板，又被这里当成
     * "下滑退出 / 上拉详情卡"，手感非常糟。留出一条不响应的带子，
     * 在它里面按下就整串手势都不参与，交给系统。
     */
    var topGuardPx = 0

    /** 底部同理：手势导航的 home 条、三键导航的按键区，上滑起手不该拽详情卡 */
    var bottomGuardPx = 0

    /**
     * 左右窄边框防误触：这条带子里落下的手指，整串手势都不参与。
     * 窄边框机型掌心/指腹贴到屏边时，本来不该被当成捏合或翻页起手。
     */
    var sideGuardPx: Float = context.dp(4f)

    /** 本次手势是从保留区起手的：整串（DOWN..UP）都不处理，宁可什么都不做 */
    private var systemEdgeStream = false

    /** 打开动画 / 退出动画期间关掉手势 */
    var gesturesEnabled = true
        set(value) {
            field = value
            if (!value) stopAllMotion()
        }

    private enum class Mode { NONE, PAGE, PAN, SHEET, DISMISS, PINCH, STRIP }


    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = resources.displayMetrics.density
    private val tracker = VelocityTracker.obtain()

    private var mode = Mode.NONE
    /**
     * 起手那根手指的 id。
     *
     * 手势全程只认它 —— 这是"下拉退场时另一根手指误触让照片跳一下"的根治办法：
     * MotionEvent 的 `x` / `y` 取的是**索引 0** 那个指针，而索引会随着手指抬起重排；
     * 只认 id，别的指针按下来、抬起来都和位置无关。
     */
    private var activeId = -1
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downInSheet = false
    private var downInStrip = false
    /** 这一串触摸交给了某个真按钮（爱心），本层全程不参与 */
    private var childStream = false
    private var moved = false
    /** 这一轮触摸已经变成多指，抬指后不能再派发单击/双击 */
    private var suppressGestures = false
    /** 手指落下时打断了翻页/抽屉的吸附，抬手后要重新归位 */
    private var interruptedMotion = false

    private var pinchActive = false
    /**
     * 这一轮捏合是不是从"已经放大"的状态起手的。
     *
     * 放大态缩回来时，适应屏幕是一道档位：这一次手势只把图缩到适应（再继续捏只是
     * 阻尼越来越大的橡皮筋），不直接连进退场；抬手回弹到适应后，下一次从适应态
     * 起手的捏合才允许退场。
     */
    private var pinchFromZoomed = false
    // 双指往外捏：不是"缩小照片"，是"退出大图"——照片朝着原来那个格子收，网格从底下透出来
    private var pinchOut = false
    private var pinchOutP = 0f
    // 退场的起算质心：双指一决定退场，就把那一刻的质心记成原点，位移从这里 0 开始
    private var pinchCx0 = 0f
    private var pinchCy0 = 0f
    private var pinchSpan0 = 1f

    private var openAnim: ValueAnimator? = null
    private var dismissAnim: ValueAnimator? = null

    private var dismissActive = false
    /**
     * 这条手势流是不是从本层真正接下的 ACTION_DOWN 开始的。
     *
     * 入场动画期间 DOWN 被拦、或者在系统保留区起手时，后续 MOVE/UP 仍会派发进来。
     * 这种"没有头的半截手势"一律不能用：downX/downY 还是上一串手势的值，
     * 一帧位移就能把照片甩到屏幕角落。
     */
    private var gestureArmed = false
    private var dismissTarget: RectF? = null
    private val dismissBase = RectF()
    private var dismissH = 1f
    private var dismissCx = 1f
    private var dismissCy = 1f

    // ---- 详情卡文件名/地址长按复制 ----
    private var copyPressRunnable: Runnable? = null
    private var copyPressX = 0f
    private var copyPressY = 0f

    // ---- 单击/双击自判定：单击不再等系统 300ms double-tap 超时 ----
    private var pendingTap: Runnable? = null
    private var lastTapUpMs = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    // 药丸点击不走 200ms 双击等待，直接兑现；短时间去重避免连点两下又切回原档
    private var lastChipTapUpMs = 0L
    private var lastLiveChipTapUpMs = 0L

    // 入场动画的可接管进度：按下手指时快速收尾，不再瞬间跳到终态
    private var openProgress = 0f
    private var openApply: ((Float) -> Unit)? = null
    private var openComplete: (() -> Unit)? = null

    private var lastMotionPing = 0L



    // ------------------------------------------------------------------ 单击 / 双击

    private companion object {
        /** 双击窗口：比系统 300ms 短，单击显隐控制不用再慢半拍 */
        const val DOUBLE_TAP_MS = 200L
    }

    private fun cancelPendingTap() {
        pendingTap?.let { removeCallbacks(it) }
        pendingTap = null
    }

    private fun scheduleSingleTap(x: Float, y: Float) {
        cancelPendingTap()
        lastTapUpMs = SystemClock.uptimeMillis()
        lastTapX = x
        lastTapY = y
        val r = Runnable {
            pendingTap = null
            performSingleTap(lastTapX, lastTapY)
        }
        pendingTap = r
        postDelayed(r, DOUBLE_TAP_MS)
    }

    /**
     * 药丸点击立即兑现（不经过 200ms 双击等待）。
     * 之前走单击队列：按下后要等 200ms，期间一旦浮层自动隐藏计时到点，
     * pillHit 就会判成"没点中"，表现为 HDR/SDR 按钮按下没反应；连点两下还会一开一关抵消。
     */
    private fun firePillTap(x: Float, y: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        if (chipHit(x, y)) {
            if (now - lastChipTapUpMs < 350L) return true
            lastChipTapUpMs = now
            cancelPendingTap()
            host?.onChipTap()
            return true
        }
        if (liveChipHit(x, y)) {
            if (now - lastLiveChipTapUpMs < 350L) return true
            lastLiveChipTapUpMs = now
            cancelPendingTap()
            host?.onLiveChipTap()
            return true
        }
        return false
    }

    private fun performSingleTap(x: Float, y: Float) {
        if (!gesturesEnabled || dismissActive || liveLock) return
        val sh0 = sheet
        if (sh0 != null && !sh0.isClosed && sh0.coversY(y)) return
        host?.onMotionActive()
        if (chipHit(x, y)) {
            host?.onChipTap()
            return
        }
        if (liveChipHit(x, y)) {
            host?.onLiveChipTap()
            return
        }
        host?.onTap()
    }

    private fun performDoubleTap(x: Float, y: Float): Boolean {
        if (!gesturesEnabled || dismissActive) return false
        if (chipHit(x, y)) return false
        if (liveChipHit(x, y)) return false
        val sh = sheet
        if (sh != null && !sh.isClosed && sh.coversY(y)) return false
        if (sh != null && !sh.isClosed) {
            sh.close()
            host?.onMotionActive()
            return true
        }
        if (sh != null && sh.coversY(y)) return false
        val d = deck ?: return false
        d.stopSettle()
        if (d.shift != 0f) d.snapHome()
        val zoomIn = d.currentSurface()?.toggleZoom(x, y) == true
        if (zoomIn) host?.onPhotoZoomIn()
        host?.onMotionActive()
        return true
    }

    private fun pingMotion(force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastMotionPing < 100L) return
        lastMotionPing = now
        host?.onMotionActive()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pingMotion(true)
            MotionEvent.ACTION_MOVE -> pingMotion(false)
        }
        return super.dispatchTouchEvent(ev)
    }

    // ------------------------------------------------------------------ 触摸

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        // 确认层开着：这一层整串手势都不接，弹窗自己处理（否则滑动条永远拖不动）
        // 必须放在 liveLock 之前：残留的实况锁不能把弹窗点击吞掉
        overlay?.let { if (it.visibility == View.VISIBLE) return false }
        overlay2?.let { if (it.visibility == View.VISIBLE) return false }
        overlay3?.let { if (it.visibility == View.VISIBLE) return false }
        overlay4?.let { if (it.visibility == View.VISIBLE) return false }
        overlay5?.let { if (it.visibility == View.VISIBLE) return false }
        overlay6?.let { if (it.visibility == View.VISIBLE) return false }
        // 实况锁定期间：整条流本层独占，谁也不发（含第二根手指）
        if (liveLock) return true
        // 起手在系统手势保留区（状态栏 / 导航条）：这一串不收，交给系统
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            systemEdgeStream = inSystemEdge(ev)
            if (systemEdgeStream) return false
            // 起手贴在"真按钮"上（底部常驻爱心 / 详情卡右上爱心）：这一串也不收，
            // 让按钮自己拿到 click。除此之外子 View 一律拿不到触摸。
            childStream = hitButton(ev.x, ev.y)
            if (childStream) return false
        } else if (systemEdgeStream || childStream) {
            return false
        }
        // 查看器内所有手势统一由本层处理，子 View 永远拿不到触摸
        return true
    }

    /**
     * 这一点是不是落在"真按钮"上：底部常驻爱心，或详情卡右上角那颗爱心。
     *
     * 一律换到屏幕坐标、问系统要按钮的实际矩形 —— 爱心被 bottom inset 抬过、
     * 抽屉又靠 translationY 挪，自己按 left/top 算必然差一截（第一版就是这么错的）。
     */
    private fun hitButton(x: Float, y: Float): Boolean {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val sx = loc[0] + x
        val sy = loc[1] + y
        val vu = videoUi
        if (vu != null && vu.visibility == View.VISIBLE && vu.interceptsTouch(sx, sy)) return true
        for (b in arrayOf<View?>(actions, heart, info, trash, back, share, videoHdr)) {
            if (b == null) continue
            if (b.visibility == View.VISIBLE && effAlpha(b) >= 0.4f) {
                b.getLocationOnScreen(loc)
                if (sx >= loc[0] && sx <= loc[0] + b.width && sy >= loc[1] && sy <= loc[1] + b.height) return true
            }
        }
        return sheet?.favHit(sx, sy) == true || sheet?.pathHit(sx, sy) == true
    }

    /**
     * 有效透明度：按钮自己 alpha 是 1，但整组胶囊是隐的 —— 只看自己的 alpha
     * 会在一整排看不见的按钮上把手指吞掉，所以往上把父层 alpha 一起乘进来。
     */
    private fun effAlpha(v: View): Float {
        var a = 1f
        var cur: View? = v
        while (cur != null) {
            a *= cur.alpha
            cur = cur.parent as? View
        }
        return a
    }

    /** 这一点是不是落在"让给系统/忽略"的条带里 */
    private fun inSystemEdge(ev: MotionEvent): Boolean =
        inEdgeStrip(ev.x, ev.y)

    /** 四边保留区：左右窄边框 + 上下系统栏；落在这里的触摸都不进手势 */
    private fun inEdgeStrip(x: Float, y: Float): Boolean {
        if (sideGuardPx > 0f && (x < sideGuardPx || x > width - sideGuardPx)) return true
        if (topGuardPx > 0 && y < topGuardPx) return true
        if (bottomGuardPx > 0 && y > height - bottomGuardPx) return true
        return false
    }

    /**
     * 外部强制解锁（切后台、来电、Activity 被暂停）：停播并回到可操作状态。
     * 别的情况不要调 —— 正常情况下锁只由抬手解开。
     */
    override fun onDetachedFromWindow() {
        cancelPendingTap()
        cancelLivePressTimer()
        super.onDetachedFromWindow()
    }

    fun dropLiveLock() {
        cancelPendingTap()
        cancelLivePressTimer()
        if (!liveLock) return
        liveLock = false
        longPressed = false
        chipPressed = false
        liveChipPressed = false
        gestureArmed = false
        host?.onPhotoLongPressEnd()
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        // 实况锁定：只认抬手。手指怎么动都吃掉，一切别的操作都不执行
        if (liveLock) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancelLivePressTimer()
                    liveLock = false
                    longPressed = false
                    chipPressed = false
                    liveChipPressed = false
                    suppressGestures = false
                    mode = Mode.NONE
                    pinchActive = false
                    gestureArmed = false
                    host?.onPhotoLongPressEnd()
                }
            }
            return true
        }
        // HDR 药丸 / 实况药丸的回弹：整串手势由本层拦截，子 View 永远拿不到 DOWN，
        // 所以就地把"按在药丸上"这一串喂给 Press —— 起手在药丸上时胀、抬手回弹。
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            chipPressed = chipHit(ev.x, ev.y)
            liveChipPressed = liveChipHit(ev.x, ev.y)
            // 落在照片上：按钮起播的那一份先收（落在药丸上不算，那颗药丸自己会派发）
            if (!chipPressed && !liveChipPressed) host?.onPhotoTouchDown()
        }
        if (chipPressed) {
            chip?.let { com.heifviewer.ui.Press.feed(it, ev, com.heifviewer.ui.ButtonKind.SMALL.pressScale) }
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) host?.onChipPressDown()
        }
        if (liveChipPressed) {
            liveChip?.let { com.heifviewer.ui.Press.feed(it, ev, com.heifviewer.ui.ButtonKind.SMALL.pressScale) }
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) host?.onLiveChipPressDown()
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            cancelLivePressTimer()
            cancelCopyPress()
            chipPressed = false
            liveChipPressed = false
            // 长按播放：抬手就地收回，动态片段不能跟着手指一直播下去
            if (longPressed) {
                longPressed = false
                host?.onPhotoLongPressEnd()
            }
        }
        // 保留区起手：DOWN 也不消费，后续事件不会再派发到这里
        if (systemEdgeStream) return false
        if (!gesturesEnabled) {
            /*
             * 入场动画（400ms）还没跑完时手指就落下来了：把入场当场收敛到全屏，
             * 让这条手势从这一刻开始算。
             *
             * 之前是直接 return true 把整串事件吞掉，但 openAnim 一结束 gesturesEnabled 就变 true，
             * 同一条手势后续的 MOVE 立刻开始被处理，而 downX/downY 还停在上一次手势（甚至是 0），
             * totalDy 直接是"屏幕顶到手指"的整段距离 —— 第一帧 updateDismiss 就把照片甩到右下角。
             * 真机复现日志：downX=0 downY=0 totalDy=922，upd#1 dx=683 dy=944。
             */
            val a = openAnim
            if (a != null && a.isRunning && ev.actionMasked == MotionEvent.ACTION_DOWN) quickFinishOpen()
            if (!gesturesEnabled) return true
        }

        if (ev.actionMasked == MotionEvent.ACTION_DOWN && ev.pointerCount == 1) {
            val pt = pendingTap
            val now = SystemClock.uptimeMillis()
            if (pt != null) {
                val near = hypot(ev.x - lastTapX, ev.y - lastTapY) <= slop * 2.5f
                if (now - lastTapUpMs in 0..DOUBLE_TAP_MS && near && performDoubleTap(ev.x, ev.y)) {
                    removeCallbacks(pt)
                    pendingTap = null
                    cancelLivePressTimer()
                    suppressGestures = true
                    gestureArmed = false
                    mode = Mode.NONE
                    pinchActive = false
                    return true
                }
                // 不是双击：上一拍单击立即兑现，不吞掉
                removeCallbacks(pt)
                pendingTap = null
                performSingleTap(lastTapX, lastTapY)
            }
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> onDown(ev)
            MotionEvent.ACTION_POINTER_DOWN -> onPointerDown(ev)
            MotionEvent.ACTION_MOVE -> onMove(ev)
            MotionEvent.ACTION_POINTER_UP -> onPointerUp(ev)
            MotionEvent.ACTION_UP -> onUp(ev)
            MotionEvent.ACTION_CANCEL -> onCancel()
        }

        return true
    }

    private fun cancelLivePressTimer() {
        livePressRunnable?.let { removeCallbacks(it) }
        livePressRunnable = null
    }

    private fun cancelCopyPress() {
        copyPressRunnable?.let { removeCallbacks(it) }
        copyPressRunnable = null
    }

    /** 手指落在详情卡文件名/地址上时起长按计时；移动超过 slop 会取消，不影响拖抽屉 */
    private fun armCopyPress(ev: MotionEvent) {
        cancelCopyPress()
        val sh = sheet ?: return
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val sx = loc[0] + ev.x
        val sy = loc[1] + ev.y
        if (!sh.hasCopyTextAt(sx, sy)) return
        copyPressX = sx
        copyPressY = sy
        val r = Runnable {
            copyPressRunnable = null
            if (!gestureArmed || moved || pinchActive || mode != Mode.NONE) return@Runnable
            if (!gesturesEnabled || suppressGestures || liveLock || longPressed) return@Runnable
            val sh2 = sheet ?: return@Runnable
            if (sh2.copyTextAt(copyPressX, copyPressY)) suppressGestures = true
        }
        copyPressRunnable = r
        postDelayed(r, ViewConfiguration.getLongPressTimeout().toLong())
    }

    private fun armLivePressTimer() {
        cancelLivePressTimer()
        val h = host ?: return
        if (!h.canLongPressPlay()) return
        val r = Runnable {
            livePressRunnable = null
            if (!gestureArmed || moved || pinchActive || mode != Mode.NONE) return@Runnable
            if (!gesturesEnabled || dismissActive || suppressGestures || liveLock || longPressed) return@Runnable
            val host2 = host ?: return@Runnable
            if (!host2.canLongPressPlay()) return@Runnable
            longPressed = true
            liveLock = true
            host2.onPhotoLongPress()
        }
        livePressRunnable = r
        postDelayed(r, LIVE_PRESS_MS)
    }

    private fun onDown(ev: MotionEvent) {
        cancelCopyPress()
        if (dismissActive) return
        val sh0 = sheet
        interruptedMotion = deck?.shift != 0f ||
                (sh0 != null && !sh0.isClosed && !sh0.isFullyOpen)
        stopAllMotion()
        // 只在真正"吃 CPU"的缩放手势里暂停预取（见 pausePrefetchForZoom）。
        // 翻页不再暂停：连滑时每落一次手指就掐一次预取，下一页永远只剩低清预览，
        // 观感就是"滑过去了还得等一会才清楚"。
        suppressGestures = false
        moved = false
        mode = Mode.NONE
        pinchActive = false
        activeId = ev.getPointerId(0)
        downX = ev.x
        downY = ev.y
        lastX = ev.x
        lastY = ev.y
        val sh = sheet
        downInSheet = sh != null && sh.offset > 1f && ev.y >= sh.top
        // strip 的 hit 用条自己的局部坐标，必须把整屏 y 折成条内 y
        downInStrip = strip?.let { it.hit(ev.x, ev.y - it.top) } == true
        if (downInStrip) strip?.stopPosAnim()
        tracker.clear()
        tracker.addMovement(ev)
        gestureArmed = true
        if (ev.pointerCount == 1) armCopyPress(ev)
        if (!chipPressed && !liveChipPressed && !downInSheet && !downInStrip) armLivePressTimer()
    }

    private fun onPointerDown(ev: MotionEvent) {
        cancelLivePressTimer()
        cancelCopyPress()
        if (dismissActive || !gesturesEnabled || pinchActive) return
        // 新手指落在边框误触带里：不接管、不起捏合
        val newIdx = ev.actionIndex
        if (inEdgeStrip(ev.getX(newIdx), ev.getY(newIdx))) return
        val s = deck?.currentSurface() ?: return
        val sh = sheet
        // 卡片全开时，双指落在卡片上不缩放
        if (sh != null && sh.isFullyOpen && ev.getY(0) >= sh.top && ev.getY(1) >= sh.top) return
        startPinch(ev, s)
    }

    private fun startPinch(ev: MotionEvent, s: PhotoSurface) {
        cancelLivePressTimer()
        if (dismissActive) return
        stopAllMotion()
        pausePrefetchForZoom()
        val sh = sheet
        if (sh != null && !sh.isClosed) sh.close()
        deck?.let { if (it.shift != 0f) it.snapHome() }
        mode = Mode.PINCH
        pinchActive = true
        pinchFromZoomed = s.isZoomed
        suppressGestures = true
        moved = true
        pinchSpan0 = pointerSpan(ev).coerceAtLeast(context.dp(14f))
        s.beginPinch(focusX(ev), focusY(ev))
        tracker.clear()
        tracker.addMovement(ev)
    }

    private fun onMove(ev: MotionEvent) {
        if (!gestureArmed) {
            // 没接到这条手势的 DOWN（入场动画期间按下的那一下）：基准刷到当前位置，什么也不做
            lastX = primaryX(ev)
            lastY = primaryY(ev)
            return
        }
        tracker.addMovement(ev)

        // 长按已经在播了：MOVE 一律吞掉，手指怎么动都不切到别的操作（见 liveLock）
        if (longPressed) return

        if (pinchActive) {
            if (ev.pointerCount >= 2) {
                val f = pointerSpan(ev) / pinchSpan0
                if (!pinchOut && !pinchFromZoomed && f < 0.95f) {
                    // 已经在 fit 上还要往外捏：这一下不是缩放，是"退出大图"。
                    // 从放大态起手缩回来的这一次手势不退场，先把适应当档位停住
                    val s0 = deck?.currentSurface()
                    if (s0 != null && !s0.isZoomed) {
                        if (beginDismiss()) {
                            // 起算质心：位移从这里 0 开始；同时把缩放支点搬到质心上，
                            // 照片就是"从两指中间被捏小"，而不是从屏幕正中缩。
                            pinchCx0 = focusX(ev)
                            pinchCy0 = focusY(ev)
                            deck?.pivotX = pinchCx0
                            deck?.pivotY = pinchCy0
                            pinchOut = true
                        }
                    }
                }
                if (pinchOut) {
                    updatePinchOut(f, focusX(ev), focusY(ev))
                } else {
                    val s = deck?.currentSurface()
                    s?.pinchBy(f, focusX(ev), focusY(ev))
                    // 双指正在把照片放大：浮层随缩放渐隐，直接进入沉浸模式
                    if (s != null && f > 1.03f && s.scale > 1.015f) host?.onPhotoZoomIn()
                }
            }
            return
        }
        if (ev.pointerCount > 1) {
            // 个别机器 POINTER_DOWN 丢帧：这一帧才发现有两根手指，就地起捏合
            if (!dismissActive && !extraPointerInStrip(ev)) {
                deck?.currentSurface()?.let { startPinch(ev, it) }
            }
            // 多指期间拖动按"主指"算，而且**必须**把基准刷到当前位置：
            // 不刷的话，误触那根手指抬起后的第一帧 dx 会把这期间主指走过的距离
            // 一次性补上，照片就"啪"地跳一段。
            lastX = primaryX(ev)
            lastY = primaryY(ev)
            return
        }
        if (mode == Mode.PINCH) return

        val totalDx = primaryX(ev) - downX
        val totalDy = primaryY(ev) - downY
        if (!moved) {
            val total = hypot(totalDx, totalDy)
            // 长按复制期间给更大的抖动容差：真手指按住不动也常有几毫米漂移，
            // 不能用普通拖动的 slop 把长按提前判成拖抽屉。
            val threshold = if (copyPressRunnable != null) slop * 2.2f else slop.toFloat()
            if (total <= threshold) return
            cancelLivePressTimer()
            cancelCopyPress()
            moved = true
            if (!chooseMode(totalDx, totalDy)) {
                mode = Mode.NONE
                return
            }
            /*
             * 只吃掉 touch slop，剩下的位移照常下发 —— 以前这一帧整段都被丢掉，
             * 而快速轻扫常常只有这一帧，翻页层拿到的位移是 0，松手判定就"看不见"这次甩动，
             * 只能再来一次、或者把手指放慢滑够距离。去掉这个死区，甩出去的第一帧就开始跟手。
             */
            val keep = (total - slop) / total
            lastX = primaryX(ev)
            lastY = primaryY(ev)
            applyDrag(totalDx * keep, totalDy * keep, totalDx, totalDy)
            return
        }

        // 120Hz 屏上系统会把两帧之间的采样合成一个事件；把历史点也走一遍，
        // 快速甩动时 1:1 跟手才不会"跳格子"
        val simple = mode == Mode.PAGE || mode == Mode.PAN ||
                mode == Mode.SHEET || mode == Mode.DISMISS || mode == Mode.STRIP
        var hx = lastX
        var hy = lastY
        if (mode == Mode.PAGE) {
            // 翻页只需要这一帧的最终位移：历史点累加后一次性下发，
            // 避免同帧内每个历史点都走一遍 applyPositions / onShiftChanged / invalidate。
            var sx = 0f
            var sy = 0f
            if (ev.historySize > 0) {
                for (i in 0 until ev.historySize) {
                    val x = ev.getHistoricalX(i)
                    val y = ev.getHistoricalY(i)
                    sx += x - hx
                    sy += y - hy
                    hx = x
                    hy = y
                }
            }
            val px = primaryX(ev)
            val py = primaryY(ev)
            lastX = px
            lastY = py
            applyDrag(sx + (px - hx), sy + (py - hy), totalDx, totalDy)
            return
        }
        if (mode == Mode.SHEET) {
            // 正文滚动同样只下发这一帧的最终位移：多点历史合并成一次 dragVertical，
            // 每帧只做一次 scrollTo + invalidate，滚起来更轻、更贴手。
            var sy = 0f
            var hx2 = hx
            var hy2 = hy
            if (ev.historySize > 0) {
                for (i in 0 until ev.historySize) {
                    val y = ev.getHistoricalY(i)
                    sy += y - hy2
                    hy2 = y
                }
            }
            val py = primaryY(ev)
            sy += py - hy2
            lastX = primaryX(ev)
            lastY = py
            if (abs(sy) > 0.01f) sheet?.dragVertical(sy)
            return
        }
        if (simple && ev.historySize > 0) {
            for (i in 0 until ev.historySize) {
                val x = ev.getHistoricalX(i)
                val y = ev.getHistoricalY(i)
                if (abs(x - hx) < 0.01f && abs(y - hy) < 0.01f) continue
                applyDrag(x - hx, y - hy, x - downX, y - downY)
                hx = x
                hy = y
            }
        }
        val dx = primaryX(ev) - hx
        val dy = primaryY(ev) - hy
        lastX = primaryX(ev)
        lastY = primaryY(ev)
        applyDrag(dx, dy, totalDx, totalDy)
    }

    /**
     * 横向意图判定：允许一点斜向容错（约 51° 内都算横滑）。
     * 竖屏单手横滑很少是绝对水平的；严格 |dx| > |dy| 会把带斜角的一甩吃掉。
     */
    private fun mostlyHorizontal(dx: Float, dy: Float): Boolean =
        abs(dx) * 1.25f > abs(dy)

    private fun chooseMode(dx: Float, dy: Float): Boolean {
        val sh = sheet
        val dec = deck

        // 落在缩略条上、又是横着走的：这一整串交给条（它自己换算成页号和主图位移）
        if (downInStrip && mostlyHorizontal(dx, dy)) {
            mode = Mode.STRIP
            return true
        }

        // 手指落下时打断了半翻页：横着继续拖就接着翻，竖着干别的就先归位
        if (dec != null && dec.shift != 0f) {
            if (mostlyHorizontal(dx, dy)) {
                dec.beginDrag()
                mode = Mode.PAGE
                return true
            }
            dec.snapHome()
        }
        // 打断的是抽屉吸附，且这次要横滑/退出：先把抽屉归到最近档
        if (sh != null && !sh.isClosed && !sh.isAtDetent() && mostlyHorizontal(dx, dy)) {
            sh.release(0f)
        }

        if (sh != null && sh.offset > 1f) {
            if (downInSheet) {
                // 竖滑全部交给抽屉：起手只告诉它"落在把手还是正文"，
                // 之后每一帧谁吃这段位移由 DetailSheet.dragVertical 自己算
                // （内容优先、越界余量才给抽屉）。这里不做任何方向锁死。
                if (!mostlyHorizontal(dx, dy)) {
                    sh.beginVertical(sh.targetAt(downY))
                    mode = Mode.SHEET
                    return true
                }
                if (dec != null && !dec.currentZoomed) {
                    dec.beginDrag()
                    mode = Mode.PAGE
                    return true
                }
                sh.beginVertical(DetailSheet.Target.DRAWER)
                mode = Mode.SHEET
                return true
            }
            // 手指落在照片上（卡片露着下半屏）：放大态就平移照片，否则竖拖抽屉、横滑翻页
            val s2 = dec?.currentSurface()
            if (s2 != null && s2.isZoomed) {
                pausePrefetchForZoom()
                s2.beginPan()
                mode = Mode.PAN
                return true
            }
            if (!mostlyHorizontal(dx, dy)) {
                sh.beginVertical(DetailSheet.Target.DRAWER)
                mode = Mode.SHEET
                return true
            }
            if (dec != null) {
                dec.beginDrag()
                mode = Mode.PAGE
                return true
            }
            return false
        }

        val s = dec?.currentSurface() ?: return false
        if (s.isZoomed) {
            pausePrefetchForZoom()
            s.beginPan()
            mode = Mode.PAN
            return true
        }
        if (mostlyHorizontal(dx, dy)) {
            dec.beginDrag()
            mode = Mode.PAGE
            return true
        }
        if (dy < 0f) {
            if (host?.blocksSheet() == true) return false
            host?.onSheetPullUp()
            sh?.beginVertical(DetailSheet.Target.DRAWER)
            mode = Mode.SHEET
            return true
        }
        if (beginDismiss()) {
            mode = Mode.DISMISS
            return true
        }
        return false
    }

    private fun applyDrag(dx: Float, dy: Float, totalDx: Float, totalDy: Float) {
        when (mode) {
            Mode.PAGE -> deck?.drag(dx)
            Mode.PAN -> panBoth(dx, dy)
            Mode.SHEET -> sheet?.dragVertical(dy)
            Mode.STRIP -> strip?.let { st ->
                val n = deck?.provider?.photoCount() ?: return
                if (n <= 0) return
                val np = (st.pos + st.posDeltaFor(dx)).coerceIn(0f, (n - 1).toFloat())
                st.pos = np
                deck?.scrubCutTo(st.pos)
            }
            Mode.DISMISS -> updateDismiss(totalDx, totalDy)
            else -> Unit
        }
    }

    /**
     * 放大态：先让画面自己平移，横向到边以后再把手势交给翻页层。
     * 横向移回时反过来先把翻页层退回 0，剩下的还给画面，不会卡在页缝里。
     */
    private fun panBoth(dx: Float, dy: Float) {
        val dec = deck ?: return
        val s = dec.currentSurface() ?: return

        var rest = dx
        if (dec.shift != 0f) {
            /*
             * 翻页层正停在半页上（放大态拖到照片边缘之后，溢出的位移交给了它）。
             *
             * 往回拖时它只能退到 0，剩下的必须还给照片 —— 否则这一帧它会越过 0
             * 直接滑到另一侧，观感就是"放大着轻轻往回一抖，跳到上一张"。
             */
            val before = dec.shift
            val toZero = -before
            val take = if (abs(dx) > abs(toZero) && sign(dx) == sign(toZero)) toZero else dx
            dec.drag(take)
            rest -= dec.shift - before
        }
        if (abs(rest) > 0.01f) {
            val overflow = s.panBy(rest, dy)
            if (overflow != 0f) dec.drag(overflow)
        } else if (abs(dy) > 0.01f) {
            s.panBy(0f, dy)
        }
    }

    /**
     * 拖抽屉。关键衔接：卡片一旦到达 full 档，手指不松继续上滑，就无缝转成滚正文，
     * 而不是让卡片继续进橡皮筋——否则"上滑展开后想接着往下看信息"会卡住，观感就是滚不动。
     * iOS 相册这里是一段连续的手势：先展开到顶，再继续滚内容。
     */
    // ------------------------------------------------------------------ 指针

    /** 起手那根手指现在在索引几。它已经抬起时退回 0，保证任何一帧都能取到坐标 */
    private fun primaryIndex(ev: MotionEvent): Int {
        val i = ev.findPointerIndex(activeId)
        return if (i in 0 until ev.pointerCount) i else 0
    }

    private fun primaryX(ev: MotionEvent): Float = ev.getX(primaryIndex(ev))
    private fun primaryY(ev: MotionEvent): Float = ev.getY(primaryIndex(ev))

    /** 非主指的那根手指是否落在边框误触带里 */
    private fun extraPointerInStrip(ev: MotionEvent): Boolean {
        val p = primaryIndex(ev)
        val other = if (p == 0) 1 else 0
        if (other >= ev.pointerCount) return false
        return inEdgeStrip(ev.getX(other), ev.getY(other))
    }

    private fun pointerSpan(ev: MotionEvent): Float {
        if (ev.pointerCount < 2) return 0f
        return hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))
    }

    private fun focusX(ev: MotionEvent): Float =
        if (ev.pointerCount < 2) ev.x else (ev.getX(0) + ev.getX(1)) / 2f

    private fun focusY(ev: MotionEvent): Float =
        if (ev.pointerCount < 2) ev.y else (ev.getY(0) + ev.getY(1)) / 2f

    private fun onPointerUp(ev: MotionEvent) {
        // 捏合退场：抬一根手指不算完，等最后一根离开再统一判定
        if (pinchOut) return
        if (!pinchActive) {
            // 退场进行中：**只认起手那根**。
            //   - 抬起的是起手那根 → 这次退场就地收尾，剩下那根按着也不接管；
            //   - 抬起的是误触那根 → 什么都不做，位置基准已经在 MOVE 里刷过了，不会跳。
            if (mode == Mode.DISMISS && ev.getPointerId(ev.actionIndex) == activeId) {
                val vy = tracker.yVelocity
                endDismiss(lastY - downY, vy, tracker.xVelocity)
                mode = Mode.NONE
                resumePrefetchSoon()
            }
            return
        }
        tracker.clear()
        tracker.addMovement(ev)
        if (ev.pointerCount - 1 <= 0) {
            pinchActive = false
            mode = Mode.NONE
            deck?.currentSurface()?.endPinch(true)
            return
        }
        // 还留着一根手指：立即钳住倍率，接着当平移用，不需要抬手重按
        deck?.currentSurface()?.endPinch(false)
        pinchActive = false
        mode = Mode.PAN
        // 留下的那根手指可能不是 0 号，用它的坐标做基准，否则第一帧会跳
        val idx = if (ev.actionIndex == 0) 1 else 0
        val keep = idx.coerceAtMost(ev.pointerCount - 1)
        // 留下的那根手指接管手势：id 也要跟着换，否则后面每一帧都按"已抬起"的 id 兜底
        activeId = ev.getPointerId(keep)
        lastX = ev.getX(keep)
        lastY = ev.getY(keep)
        suppressGestures = true
        tracker.clear()
        tracker.addMovement(ev)
        pausePrefetchForZoom()
        deck?.currentSurface()?.beginPan()
    }

    private fun onUp(ev: MotionEvent) {
        cancelCopyPress()
        if (pinchOut) {
            finishPinchOut()
            return
        }
        if (!gestureArmed) {
            mode = Mode.NONE
            pinchActive = false
            return
        }
        tracker.addMovement(ev)
        tracker.computeCurrentVelocity(1000)
        val vx = tracker.xVelocity
        val vy = tracker.yVelocity

        when (mode) {
            Mode.PAGE -> deck?.endDrag(vx)
            Mode.PAN -> {
                val dec = deck
                if (dec != null && dec.shift != 0f) {
                    dec.endDrag(vx)
                    dec.currentSurface()?.endPan(0f, vy)
                } else {
                    dec?.currentSurface()?.endPan(vx, vy)
                }
            }
            Mode.SHEET -> sheet?.endVertical(vy)
            Mode.DISMISS -> endDismiss(primaryY(ev) - downY, vy, vx)
            Mode.STRIP -> deck?.scrubCutEnd()
            Mode.PINCH -> deck?.currentSurface()?.endPinch(true)
            Mode.NONE -> {
                if (!moved && downInStrip) {
                    // 点在条上没动 = 选这张。这条手势已经归缩略条，别再让单击判定把模式切走
                    suppressGestures = true
                    strip?.let { host?.onStripTap(it.indexAt(primaryX(ev))) }
                }
                if (interruptedMotion) {
                    // 点了一下正在吸附的页面/抽屉，或者这次手势没归任何主人：
                    // 让它们回到最近档，别留在半截状态
                    settlePending()
                    if (!moved) suppressGestures = true
                }
                // 真正的单击：药丸立即兑现；照片按 180ms 短窗口区分双击
                if (!moved && !suppressGestures && !downInStrip && !longPressed && !liveLock) {
                    val x = primaryX(ev)
                    val y = primaryY(ev)
                    if (!firePillTap(x, y)) scheduleSingleTap(x, y)
                }
            }
        }
        mode = Mode.NONE
        pinchActive = false
        gestureArmed = false
        resumePrefetchSoon()
    }

    private fun onCancel() {
        cancelCopyPress()
        if (pinchOut) {
            finishPinchOut()
            return
        }
        gestureArmed = false
        when (mode) {
            Mode.PAGE -> deck?.settleBack()
            Mode.PAN -> {
                deck?.currentSurface()?.endPan(0f, 0f)
                if (deck?.shift != 0f) deck?.endDrag(0f)
            }
            Mode.SHEET -> sheet?.cancelVertical()
            Mode.DISMISS -> cancelDismiss()
            Mode.STRIP -> deck?.scrubCutEnd()
            Mode.PINCH -> deck?.currentSurface()?.endPinch(true)
            else -> Unit
        }
        mode = Mode.NONE
        pinchActive = false
        resumePrefetchSoon()
    }

    private fun settlePending() {
        val dec = deck
        if (dec != null && dec.shift != 0f) {
            dec.endDrag(0f)
            return
        }
        sheet?.release(0f)
    }

    private fun stopAllMotion() {
        deck?.stopSettle()
        deck?.currentSurface()?.stopMotion()
        sheet?.stopSnap()
    }

    /** 缩放/平移照片时暂停预取：解码是纯 CPU 活，抢核心就会掉帧 */
    private fun pausePrefetchForZoom() {
        HeifLoader.prefetchPaused = true
    }

    private fun resumePrefetchSoon() {
        postDelayed({ HeifLoader.prefetchPaused = false }, 200L)
    }

    // ------------------------------------------------------------------ 打开

    fun playOpening(src: RectF?, aspect: Float, crop: FloatArray?, done: () -> Unit) {
        if (width <= 0 || height <= 0) {
            post { playOpening(src, aspect, crop, done) }
            return
        }
        gesturesEnabled = false
        dismissActive = false
        sheet?.setOffset(0f)
        deck?.snapHome()
        val d = deck
        if (d == null) {
            done()
            return
        }
        d.stopSettle()
        d.setOnlyCurrentVisible(true)

        val target = RectF()
        val s = d.currentSurface()
        val hasTarget = if (s != null) {
            s.photoRect(target)
            target.width() > 1f
        } else {
            false
        }
        if (!hasTarget) fitRect(target, width.toFloat(), height.toFloat(), aspect)

        // 拿不到起点（没有网格矩形 / 尺寸不成立）：只淡出遮罩，不要构造假的位移
        if (src == null || src.width() <= 1f || src.height() <= 1f || target.width() <= 1f) {
            d.scaleX = 1f
            d.scaleY = 1f
            d.translationX = 0f
            d.translationY = 0f
            d.alpha = 1f
            s?.setTransitionFrame(0f, 0f, 0f)
            scrim?.alpha = 0f
            openApply = { t -> scrim?.alpha = t }
            openComplete = {
                scrim?.alpha = 1f
                d.setOnlyCurrentVisible(false)
                gesturesEnabled = true
                host?.onMotionActive()
                done()
            }
            openProgress = 0f
            host?.onMotionActive()
            startOpenAnim(0f, Motion.CONTROL_MS, Curves.Decel)
            return
        }

        /*
         * 几何（两种缩略图模式共用一套，差别只在"图在格子里被裁掉多少"）：
         *
         *   src    = 网格那一格（正方形填充时是方形）
         *   target = 查看器里照片的矩形（比例正确、整图）
         *
         * 转场只维护两个量，逐帧线性插值：
         *
         *   box(t)     这帧照片在屏幕上占的框 —— 从 src 长到 target
         *   px(t)      这帧"图的一个像素占多少屏幕像素"
         *
         * 源裁切直接用 box / px 算出来。两者同一条时间轴、同一个量纲，
         * 所以每一帧的宽高比都严格等于原图，中间不会出现"轻轻压扁"；
         * 框的边缘永远就是照片的边缘，不会有裁切线在画面里扫过。
         *
         * 原比例模式 cx=cy=1：px 恒定、源裁切恒为整图，退化成"整层等比缩放"，
         * 和之前调好的手感逐帧一致。
         */
        val cx = (crop?.getOrNull(0) ?: 1f).let { if (it in 0.01f..1f) it else 1f }
        val cy = (crop?.getOrNull(1) ?: 1f).let { if (it in 0.01f..1f) it else 1f }
        // 缩放原点统一钉在屏心（和退出、拖动那套一致），位移只负责把 target 的中心
        // 搬到 grid 格子的中心 —— 两种状态之间可以任意打断、接续，不会因为 pivot 换了而跳。
        d.pivotX = width / 2f
        d.pivotY = height / 2f
        val fromScaleX = src.width() / target.width()
        val fromScaleY = src.height() / target.height()
        val fromX = src.centerX() - d.pivotX - (target.centerX() - d.pivotX) * fromScaleX
        val fromY = src.centerY() - d.pivotY - (target.centerY() - d.pivotY) * fromScaleY

        // 帧函数：px 每帧按**当前**位图尺寸重算。动画途中位图从预览换成全图时，
        // 源裁切会跟着重新换算，不会突然跳一下或者裁到图外。
        val applyFrame: (Float) -> Unit = { t ->
            val iw = s?.imageWidth ?: 0f
            val px0 = if (iw > 1f) src.width() / (iw * cx) else 0f
            val px1 = if (iw > 1f) target.width() / iw else 0f
            val bw = lerp(src.width(), target.width(), t)
            val bh = lerp(src.height(), target.height(), t)
            d.scaleX = bw / target.width()
            d.scaleY = bh / target.height()
            d.translationX = lerp(fromX, 0f, t)
            d.translationY = lerp(fromY, 0f, t)
            s?.setTransitionFrame(bw, bh, lerp(px0, px1, t))
            // 背景比照片更早压暗到位：iOS 入场时遮罩先跟上，不会让照片悬在半透明底上
            scrim?.alpha = min(1f, t * 1.28f)
        }

        d.alpha = 1f
        openApply = applyFrame
        openComplete = {
            d.scaleX = 1f
            d.scaleY = 1f
            d.translationX = 0f
            d.translationY = 0f
            s?.setTransitionFrame(0f, 0f, 0f)
            scrim?.alpha = 1f
            d.setOnlyCurrentVisible(false)
            gesturesEnabled = true
            host?.onMotionActive()
            done()
        }
        openProgress = 0f
        applyFrame(0f)
        host?.onMotionActive()
        startOpenAnim(0f, Motion.HERO_MS, Curves.Open)
    }

    private fun startOpenAnim(from: Float, duration: Long, interp: android.view.animation.Interpolator) {
        val old = openAnim
        openAnim = null
        old?.cancel()
        val apply = openApply
        val complete = openComplete
        val a = ValueAnimator.ofFloat(from, 1f)
        a.duration = duration
        a.interpolator = interp
        a.addUpdateListener {
            val t = it.animatedValue as Float
            openProgress = t
            apply?.invoke(t)
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(anim: Animator) {
                if (openAnim !== anim) return
                openAnim = null
                openProgress = 1f
                openApply = null
                openComplete = null
                complete?.invoke()
            }
        })
        openAnim = a
        a.start()
    }

    /** 入场动画进行中手指落下：用一小段收尾加速到全屏，而不是瞬间跳到终态 */
    private fun quickFinishOpen() {
        if (openAnim == null || openProgress >= 0.999f) return
        startOpenAnim(openProgress, 110L, Curves.Decel)
    }

    // ------------------------------------------------------------------ 退出

    /**
     * 捏合退场：两个手指的**质心**带着照片走，和单指下滑是同一套几何。
     *
     * 之前这里是"按捏合比例把照片收向它在网格里的那一格"——手指只是扳机，
     * 照片自己挑好目的地飞过去，跟手感和下滑完全不是一回事。
     *
     * 现在两条输入各管一件事：
     *  - 捏合比例 f → 缩：捏到 0.55 走完全程（和下滑 85% 屏高同一个"进度"）
     *  - 质心位移 → 走：手指往哪挪照片往哪挪；横向随进度衰减，两轴都过 softLimit 橡皮筋，
     *    越接近出屏的硬上限越沉 —— 怎么甩都甩不出屏幕。
     * 进度取两者较大值，松手时按这个进度判去留。
     */
    private fun updatePinchOut(f: Float, fx: Float, fy: Float) {
        if (!dismissActive) return
        val d = deck ?: return
        val surf = d.currentSurface() ?: return
        // 缩：捏合本身推进进度（0.55 走完）
        val pinchP = ((1f - f) / 0.45f).coerceIn(0f, 1f)
        // 走：质心位移推进进度（0.85 屏高走完，跟单指下滑同一把尺子）
        val cdx = fx - pinchCx0
        val cdy = (fy - pinchCy0).coerceAtLeast(0f)
        val dragP = (cdy / (dismissH * 0.85f)).coerceIn(0f, 1f)
        val p = max(pinchP, dragP)
        pinchOutP = p

        // 0.45 这个数不是随手挑的：pinchP =（1-f）/0.45 时 1-0.45*pinchP 正好等于 f，
        // 也就是捏合主导时照片**严格 1:1 跟着两指走**（手指收多少，照片就小多少）。
        // 纯下滑主导时最多缩 45%，比单指下滑的 30% 更"收得起来"，因为双指手势本来就该更脆。
        val k = 1f - 0.45f * p
        val boxW = dismissBase.width() * k
        val boxH = dismissBase.height() * k
        // 上沿最多滑到"离屏底 42% 框高"处：照片至少还有一半多留在画面里
        val limitY = (dismissH - boxH * 0.42f) - (dismissBase.centerY() - boxH * 0.5f)
        val followX = 1f - 0.78f * min(1f, p)
        val limitX = width * 0.07f + boxW * 0.04f

        d.scaleX = k
        d.scaleY = k
        d.translationX = softLimit(cdx * followX, limitX)
        d.translationY = softLimit(cdy, limitY)
        // 整图整层缩放：清掉转场裁切，保证"看到的这张"就是退场基准那张
        surf.clearTransition()
        if (d.alpha != 1f) d.alpha = 1f

        scrim?.alpha = (1f - min(1f, p * 1.12f)).coerceIn(0f, 1f)
    }

    /** 两指离开：捏过三成就走，没捏够就弹回去 */
    private fun finishPinchOut() {
        val commit = pinchOutP > 0.26f
        pinchOut = false
        pinchActive = false
        moved = true
        mode = Mode.NONE
        gestureArmed = false
        val s0 = deck?.currentSurface()
        if (!commit) s0?.clearTransition()
        if (commit) commitDismiss() else cancelDismiss()
    }

    private fun beginDismiss(): Boolean {
        val d = deck ?: return false
        val s = d.currentSurface() ?: return false
        val sh = sheet
        if (sh != null && !sh.isClosed) return false
        if (s.isZoomed) return false
        d.stopSettle()
        if (d.shift != 0f) return false
        s.stopMotion()
        // 拖动全程用整图 + 整层缩放。这里直接把照片归位到 fit（清转场裁切、清缩放残留、
        // 清补丁）：上一段转场/回弹留下的 transSrc 或 scale/ox/oy 一旦带进来，
        // 退场基准矩形就不再等于屏幕上真正看到的那张图，飞回格子的几何会整段偏掉。
        s.resetToFit()
        s.photoRect(dismissBase)
        if (dismissBase.width() <= 1f || dismissBase.height() <= 1f) return false

        val g = host?.onGridAnchor(d.index) ?: host?.onFallbackAnchor(d.index)
        dismissTarget = if (g != null && g.size >= 6) {
            RectF(g[0], g[1], g[0] + g[2], g[1] + g[3])
        } else null
        dismissCx = (g?.getOrNull(4) ?: 1f).let { if (it in 0.01f..1f) it else 1f }
        dismissCy = (g?.getOrNull(5) ?: 1f).let { if (it in 0.01f..1f) it else 1f }
        dismissH = height.toFloat().coerceAtLeast(1f)
        d.pivotX = width / 2f
        d.pivotY = height / 2f
        d.scaleX = 1f
        d.scaleY = 1f
        d.translationX = 0f
        d.translationY = 0f
        d.setOnlyCurrentVisible(true)
        scrim?.alpha = 1f
        dismissActive = true
        host?.onDismissStarted()
        return true
    }

    private fun updateDismiss(dx: Float, dy: Float) {
        if (!dismissActive) return
        val d = deck ?: return
        val surf = d.currentSurface()
        val p = (dy / (dismissH * 0.85f)).coerceIn(0f, 1.4f)
        val k = 1f - 0.30f * min(1f, p * 1.05f)

        /*
         * 位移必须有上限。之前是 d.translationY = dy 直接给手指位移，
         * 而照片这根拖动里最多只缩 30% —— 一次快速下滑 1500px（屏高 2160）就能
         * 把整张照片推出屏幕下沿，此时遮罩也已淡成 0，屏幕上只剩网格：
         * 观感就是"照片突然消失"；松手后 commit 动画又从屏幕外把它飞回来，
         * 成了"突然出现、缩回格子"。这就是"飞出画面、不跟手"的真凶。
         *
         * 现在：前段仍然 1:1 跟手（iOS 的手感），越过 knee 之后走橡皮筋，
         * 渐近到一个由几何算出来的硬上限 —— 保证照片至少还有四成留在屏上。
         */
        val boxH = dismissBase.height() * k
        val boxW = dismissBase.width() * k
        // ty 使照片上沿最多滑到"离屏底 42% 框高"处，即至少露出 42%
        val limitY = (dismissH - boxH * 0.42f) - (dismissBase.centerY() - boxH * 0.5f)
        /*
         * 横向：这是"退场跳到屏幕右下角"的根因所在。
         *
         * 之前横向和纵向一样 1:1 跟手、上限给到 0.4 屏宽，斜着往下甩时照片会被
         * 带到侧下角（真机日志 from tx≈400 ty≈1030 → 渲染中心落在右下象限、
         * 一部分已经出屏），松手后 commit 再从那个角横穿回左侧格子，
         * 观感就是"不跟手、先跳到右下角再飞回来"。
         *
         * 现在横向跟手比例随下滑进度衰减（起手仍 1:1，拖深了只剩两成），
         * 硬上限收到 8.5% 屏宽：无论怎么斜甩，照片都贴着中线往下走。
         */
        val followX = 1f - 0.78f * min(1f, p)
        val limitX = width * 0.07f + boxW * 0.04f

        d.scaleX = k
        d.scaleY = k
        d.translationX = softLimit(dx * followX, limitX)
        val ty = softLimit(dy.coerceAtLeast(0f), limitY)
        d.translationY = ty
        // 兜底：退出拖动期间当前页必须是可见且未裁切的，任何残留状态都当场纠正
        if (surf != null) {
            if (surf.alpha != 1f) surf.alpha = 1f
            surf.clearTransition()
        }
        if (d.alpha != 1f) d.alpha = 1f
        scrim?.alpha = (1f - min(1f, p * 1.12f)).coerceIn(0f, 1f)
    }

    /**
     * 跟手到 [limit] 的六成多，之后橡皮筋：一阶连续（起步仍 1:1），越拉越沉，
     * 渐近但永远不超过 [limit]。位移为负时同样处理，保证左右对称。
     */
    private fun softLimit(x: Float, limit: Float): Float {
        if (limit <= 0.01f) return 0f
        val ax = abs(x)
        val knee = limit * 0.62f
        val out = if (ax <= knee) ax else {
            val rest = (limit - knee).coerceAtLeast(1f)
            knee + rest * (1f - exp(-(ax - knee) / rest))
        }
        return if (x < 0f) -out else out
    }

    private fun endDismiss(dy: Float, vy: Float, vx: Float = 0f) {
        if (!dismissActive) return
        val h = dismissH
        val projected = dy + vy * 0.18f
        val commit = when {
            // 快速下甩：位移不大也算退出（iOS 手一抖就收起）
            vy > 280f * density && dy > 0.03f * h && projected > 0.12f * h -> true
            // 拖过约 18% 屏高即可退出；除非用户正把它快速拽回来
            dy > 0.18f * h && vy > -350f * density -> true
            // 纯速度投影：中速顺势下滑到 20% 以上也算
            projected > 0.20f * h && dy > 0.04f * h -> true
            else -> false
        }
        if (commit) commitDismiss(vx, vy) else cancelDismiss(vx, vy)
    }

    private fun commitDismiss(vx: Float = 0f, vy: Float = 0f) {
        if (!dismissActive) return
        dismissActive = false
        gesturesEnabled = false
        val d = deck
        val sc = scrim
        val surf = d?.currentSurface()

        if (d == null || sc == null) {
            host?.finishViewer()
            return
        }
        if (dismissBase.width() <= 1f) {
            val a = ValueAnimator.ofFloat(0f, 1f)
            a.duration = 200
            a.interpolator = Curves.Decel
            val fromY = d.translationY
            val fromScale = d.scaleX
            a.addUpdateListener {
                val t = it.animatedValue as Float
                d.alpha = 1f - t
                d.translationY = fromY + (dismissH * 0.08f) * t
                d.scaleX = fromScale * (1f - 0.06f * t)
                d.scaleY = d.scaleX
                sc.alpha = 1f - t
            }
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(anim: Animator) { host?.finishViewer() }
            })
            dismissAnim = a
            a.start()
            return
        }

        /*
         * 网格没交回可靠格子（provider 为空 / 索引越界 / 进程重建丢了源矩形）时，
         * 不能停在拖动落点上原地淡出 —— 那样就是"残留在右下角慢慢消失"。
         * 兜底构造一个"屏底居中"的收尾框，照片照样往下收走。
         */
        val target = dismissTarget ?: run {
            val bw = width * 0.36f
            val bh = bw * (dismissBase.height() / dismissBase.width())
            RectF((width - bw) / 2f, dismissH - bh * 0.5f, (width + bw) / 2f, dismissH + bh * 0.5f)
        }

        // 与入场同一套几何，方向相反：框收到格子，源裁切收成"格子里看得见的那块"。
        // 起点用当前帧的真实框（拖动退出时照片已经缩小了），所以从 d.scaleX 反推。
        val toScaleX = target.width() / dismissBase.width()
        val toScaleY = target.height() / dismissBase.height()
        val fromScaleX = d.scaleX
        val fromScaleY = d.scaleY
        val fromTx = d.translationX
        val fromTy = d.translationY
        val toTx = target.centerX() - d.pivotX - (dismissBase.centerX() - d.pivotX) * toScaleX
        val toTy = target.centerY() - d.pivotY - (dismissBase.centerY() - d.pivotY) * toScaleY
        val fromScrim = sc.alpha
        // 缩回网格：位移远时给长一点，近时快收，避免"飞到一半停住"
        val dx = toTx - fromTx
        val dy = toTy - fromTy
        val dist = hypot(dx, dy)
        val dur = (220f + 80f * (dist / dismissH).coerceIn(0f, 1f)).toLong()
        val d2 = dx * dx + dy * dy
        val vProj = if (d2 > 1f) (vx * dx + vy * dy) / d2 else 0f
        val m0 = (vProj * dur / 1000f).coerceIn(-0.2f, 2.0f)

        val iw = surf?.imageWidth ?: 0f
        val pxTo = if (iw > 1f) target.width() / (iw * dismissCx) else 0f
        val pxFrom = if (iw > 1f) dismissBase.width() / iw else 0f
        val boxW0 = dismissBase.width() * fromScaleX
        val boxH0 = dismissBase.height() * fromScaleY
        surf?.setTransitionFrame(boxW0, boxH0, pxFrom)

        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = dur
        // 松手速度接续：起点斜率 = 手势投影速度，末速为 0；不会再"顿一下再飞"
        a.interpolator = LinearInterpolator()
        a.addUpdateListener {
            val t = hermite01(it.animatedValue as Float, m0)
            val bw = lerp(boxW0, target.width(), t)
            val bh = lerp(boxH0, target.height(), t)
            d.scaleX = bw / dismissBase.width()
            d.scaleY = bh / dismissBase.height()
            d.translationX = lerp(fromTx, toTx, t)
            d.translationY = lerp(fromTy, toTy, t)
            surf?.setTransitionFrame(bw, bh, lerp(pxFrom, pxTo, t))
            sc.alpha = lerp(fromScrim, 0f, t)
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(anim: Animator) {
                host?.finishViewer()
            }
        })
        host?.onMotionActive()
        dismissAnim = a
        a.start()
    }

    private fun cancelDismiss(vx: Float = 0f, vy: Float = 0f) {
        if (!dismissActive) return
        dismissActive = false
        gesturesEnabled = false
        val d = deck ?: return
        val sc = scrim
        val fromScale = d.scaleX
        val fromTx = d.translationX
        val fromTy = d.translationY
        val fromScrim = sc?.alpha ?: 1f
        val dx = -fromTx
        val dy = -fromTy
        val d2 = dx * dx + dy * dy
        val dur = 240L
        val vProj = if (d2 > 1f) (vx * dx + vy * dy) / d2 else 0f
        val m0 = (vProj * dur / 1000f).coerceIn(-0.25f, 1.6f)
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = dur
        a.interpolator = LinearInterpolator()
        a.addUpdateListener {
            val t = hermite01(it.animatedValue as Float, m0)
            val s = lerp(fromScale, 1f, t)
            d.scaleX = s
            d.scaleY = s
            d.translationX = lerp(fromTx, 0f, t)
            d.translationY = lerp(fromTy, 0f, t)
            sc?.alpha = lerp(fromScrim, 1f, t)
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(anim: Animator) {
                d.scaleX = 1f
                d.scaleY = 1f
                d.translationX = 0f
                d.translationY = 0f
                d.currentSurface()?.setTransitionFrame(0f, 0f, 0f)
                sc?.alpha = 1f
                d.setOnlyCurrentVisible(false)
                gesturesEnabled = true
                host?.onDismissCancelled()
                host?.onMotionActive()
            }
        })
        host?.onMotionActive()
        dismissAnim = a
        a.start()
    }

    // ------------------------------------------------------------------ 调试

    private var simTick: Runnable? = null

    /**
     * 程序化"双指捏合退场"（只有 debuggable 包会调）。
     *
     * 真机 adb 注入不了双指，所以这里直接构造两点 MotionEvent 走真实的 dispatchTouchEvent：
     * 两指一边收、质心一边往 [dx]/[dy] 挪，录屏逐帧看照片是不是跟着质心走、
     * 靠边时是不是变沉、有没有被甩出屏幕。
     *
     * @param spanRatio 捏到原来的几成（0.6 = 收 40%）
     */
    fun simulatePinchOut(
        durMs: Long = 1400L, px: Float = -1f, py: Float = -1f,
        dx: Float = 0f, dy: Float = 240f, spanRatio: Float = 0.62f
    ) {
        if (width <= 0 || height <= 0) return
        simTick?.let { removeCallbacks(it) }
        simTick = null
        val cx = if (px >= 0f) px else width / 2f
        val cy = if (py >= 0f) py else height * 0.42f
        val span0 = height * 0.20f
        val span1 = (span0 * spanRatio).coerceAtLeast(40f)
        val downTime = SystemClock.uptimeMillis()

        fun one(action: Int, x: Float, y: Float): MotionEvent {
            val props = arrayOf(PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
            val coords = arrayOf(PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
            return MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), action, 1, props, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
            )
        }

        fun two(action: Int, idx: Int, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val props = arrayOf(
                PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER }
            )
            val coords = arrayOf(
                PointerCoords().apply { this.x = x0; this.y = y0; pressure = 1f; size = 1f },
                PointerCoords().apply { this.x = x1; this.y = y1; pressure = 1f; size = 1f }
            )
            return MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(),
                action or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                2, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
            )
        }

        fun frame(p: Float) {
            val e = 0.5f - 0.5f * kotlin.math.cos(p * 3.1415927f)
            val span = lerp(span0, span1, e)
            val ccx = cx + dx * e
            val ccy = cy + dy * e
            dispatchTouchEvent(two(MotionEvent.ACTION_MOVE, 0, ccx - span / 2f, ccy, ccx + span / 2f, ccy))
        }

        dispatchTouchEvent(one(MotionEvent.ACTION_DOWN, cx - span0 / 2f, cy))
        dispatchTouchEvent(two(MotionEvent.ACTION_POINTER_DOWN, 1, cx - span0 / 2f, cy, cx + span0 / 2f, cy))
        val dur = durMs.coerceAtLeast(1L)
        var t0 = 0L
        val tick = object : Runnable {
            override fun run() {
                val now = SystemClock.uptimeMillis()
                if (t0 == 0L) t0 = now
                val p = ((now - t0).toFloat() / dur).coerceIn(0f, 1f)
                frame(p)
                if (p < 1f) {
                    postOnAnimation(this)
                } else {
                    simTick = null
                    val span = span1
                    dispatchTouchEvent(two(MotionEvent.ACTION_POINTER_UP, 1, cx + dx - span / 2f, cy + dy, cx + dx + span / 2f, cy + dy))
                    dispatchTouchEvent(one(MotionEvent.ACTION_UP, cx + span / 2f, cy + dy))
                }
            }
        }
        simTick = tick
        postOnAnimation(tick)
    }

    /** 返回键 / 系统返回：先收卡片，否则动画退回网格 */
    fun dismissWithAnimation() {
        if (dismissActive || !gesturesEnabled) return
        val sh = sheet
        if (sh != null && !sh.isClosed) {
            sh.close()
            return
        }
        val s = deck?.currentSurface()
        if (s != null && s.isZoomed) s.resetToFit()
        deck?.stopSettle()
        deck?.snapHome()
        if (!beginDismiss()) {
            host?.finishViewer()
            return
        }
        commitDismiss()
    }

    val isOpening: Boolean get() = openAnim != null
    val isDismissing: Boolean get() = dismissActive

    /** 页面已切换：把上一次转场可能留下的位移清干净 */
    fun resetTransientState() {
        val d = deck ?: return
        if (!dismissActive && openAnim == null) {
            d.scaleX = 1f
            d.scaleY = 1f
            d.translationX = 0f
            d.translationY = 0f
            d.alpha = 1f
            d.setOnlyCurrentVisible(false)
        }
        scrim?.alpha = 1f
    }


    private fun chipHit(x: Float, y: Float): Boolean = pillHit(x, y, chip)
    private fun liveChipHit(x: Float, y: Float): Boolean = pillHit(x, y, liveChip)

    /**
     * 药丸命中：两颗药丸同一套口径（显隐、浮层收起、状态栏避让的位移都要算）。
     */
    private fun pillHit(x: Float, y: Float, c: View?): Boolean {
        if (c == null) return false
        // 非 HDR 照片上这颗药丸是 GONE 的（见 ViewerActivity.updateChip）：
        // GONE 不影响 geometry，不显式挡一下，右上角那块还会继续吃点击
        if (c.visibility != View.VISIBLE) return false
        // 浮层已经收起（alpha 动画途中也算收起）时不该还能点中——alpha 不影响命中测试，
        // 所以这里必须问浮层自己的逻辑状态，而不是看 chip.alpha
        if (chrome?.isRevealed != true) return false
        val pad = context.dp(8f)
        // 药丸现在嵌在右上角并排容器里，且外层是靠 translationY 避让状态栏的：
        // 必须换算成相对 ViewerRoot 的窗口坐标，不能再直接用 c.left / c.top
        val loc = IntArray(2)
        c.getLocationInWindow(loc)
        val rootLoc = IntArray(2)
        getLocationInWindow(rootLoc)
        val left = (loc[0] - rootLoc[0]).toFloat()
        val top = (loc[1] - rootLoc[1]).toFloat()
        return x >= left - pad && x <= left + c.width + pad &&
                y >= top - pad && y <= top + c.height + pad
    }
}
