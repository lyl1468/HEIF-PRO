package com.heifviewer.ui.viewer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.util.DisplayMetrics
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import com.heifviewer.HeifInfo
import com.heifviewer.ui.FrameLoop
import com.heifviewer.ui.Spring
import com.heifviewer.ui.clamp
import com.heifviewer.ui.rubberBand
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** 一张照片的纯渲染层：底图 + 按需高清补丁，同一个 Canvas、同一个变换。
 *
 * 不接触摸。所有位移由 [ViewerRoot] 换算后写进来，状态只有一份：(scale, ox, oy)。
 *
 * 手感约定（与 iOS 相册对齐）：
 *   - 拖动 1:1 跟手；越过边界走 [rubberBand]，越拉越沉；
 *   - 松手后按落点/速度滑行（指数摩擦），撞到边界交给弹簧回弹；
 *   - 捏合以双指质心为锚，捏停手只做过界回收，不强制回到 1×。
 */class PhotoSurface @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Host {
        /** 当前视口需要一块原图细节；[dstW]/[dstH] 是按"屏幕 1:1"算出来的目标分辨率 */
        fun requestDetail(surface: PhotoSurface, src: Rect, dstW: Int, dstH: Int, scale: Float)

        /** 这一页此刻是不是用户正在看的那一页（邻居页不许预取，否则一次翻页三页一起解码） */
        fun isCurrentPage(surface: PhotoSurface): Boolean = false

        /** 补丁长边上限（外层按屏幕算好的）。预取和"放大时真正要的框"必须都按它夹，
         *  否则预取的框比上限高几像素，回来就被当成"不是 1:1"，白解一块。 */
        fun detailMaxEdge(): Int = 0
    }

    var host: Host? = null
    var pageIndex = -1
    var imageInfo: HeifInfo? = null
        private set

    private var bitmap: Bitmap? = null
    /** 滤镜预览层：非空时画它顶替原底图（几何/缩放全沿用原图；不参与 1:1 补丁） */
    private var filterBmp: Bitmap? = null
    /** 当前挂着的滤镜编号（0 = 无）；高清补丁按这个编号套同一款 LUT，放大后不发糊 */
    var filterPreset: Int = 0
        private set
    private var imgW = 1f
    private var imgH = 1f
    private var fitW = 0f
    private var fitH = 0f

    var scale = 1f
        private set
    private var ox = 0f
    private var oy = 0f

    val isZoomed: Boolean get() = scale > 1.008f

    /**
     * 按下实况时的即时回执：纯视觉的微放大（1 → 1.018），不参与几何、不参与命中。
     *
     * iOS 按下去那一下照片会轻轻"顶"一下，视频解码的这几十毫秒里眼睛有个着落；
     * 这里以前什么都没有，预载没赶上就是"按了没反应"。倍率只作用在绘制上，
     * 缩放/平移/补丁的全部状态一律不动，抬手回 1 也不改 [scale]。
     */
    var pressPulse = 1f
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    /** 1:1 且整像素落位时用：再过一遍双线性只会白糊一层 */
    private val dst = RectF()

    /**
     * 转场专用的源裁切：只画图中心 [transSrc] 这一块，铺满 [dst]。
     *
     * 这是"正方形填充 ↔ 全屏"转场唯一正确的方式：窗口（dst，由外层 deck 的非等比
     * 缩放决定）从方形长到全屏，同时源裁切从中央方区松到整图 —— 两边同步，
     * 画面永远是"这个框里的内容"，既不会被裁出黑边，也不会被拉扁。
     * null = 整图（正常显示 / 原比例模式转场）。
     */
    private var transSrc: Rect? = null
    private val patchDst = RectF()

    private var patch: Bitmap? = null
    private var patchSrc: Rect? = null
    private var patchScale = 0f
    /**
     * 补丁位图的采样密度：1 = 1:1 原图像素，<1 = 请求当时只解了半分辨率。
     * 用来判断旧补丁还跟不跟得上当前放大倍率，而不是按"倍率差"硬撤。
     */
    private var patchSample = 1f
    // 打开就预取：进查看器那一下，先把"中心 1:1 那块"解出来备着。
    // 用户真正放大时那块已经在内存里，抬手指就是清晰的，不用再等解码。
    private var prefetchWanted = false
    private var prefetchAtMs = 0L
    /** 本次待挂补丁请求时记下的采样密度，回调回来时带进 [applyDetail] */
    private var pendingSample = 1f
    private var detailGen = 0
    private var detailPending = false

    /**
     * 补丁淡入：从 0.5 亮到 1，约 110ms。
     *
     * 补丁是"突然变清楚"的一层，直接落屏就是一下"啪"——尤其在 120Hz 上很扎眼。
     * 从 0.5 起淡，下面那层底图透上来，眼睛读到的是"渐渐变清楚"，而不是跳变。
     * 只在 0→1 这一段做加法，不额外留一块旧补丁，峰值内存不涨。
     */
    private var patchFadeStart = 0L
    private var patchFadeMs = 0

    /**
     * 底图换代（内嵌预览 → 全尺寸）时的交叉淡化。
     *
     * 旧图属于预览缓存，**不能 recycle**，这里只借 160ms 画完就放手。
     */
    private var swapFrom: Bitmap? = null
    private var swapStart = 0L
    private var swapMs = 160
    /** 这一次换图要不要用"亮起来"的缓出曲线（HDR/SDR 换档专用） */
    private var swapEase = false

    /**
     * HDR/SDR 换档：同一张照片换一套像素，亮度差得远，160ms 的线性淡化在
     * 120Hz 上就是"啪"地亮一下。置上它，下一次 [setPhoto] 换成
     * 340ms + 缓出（先亮得快、后收得稳），眼睛读到的是"逐渐亮起来"。
     */
    var hdrRamp = false

    private val density = resources.displayMetrics.density

    // ---- 平移 ----
    /** 手指累计的"想去的位置"，橡皮筋要从这里算才不会越拉越黏 */
    private var rawPanX = 0f
    private var rawPanY = 0f
    private var panning = false
    private var glideVx = 0f
    private var glideVy = 0f
    private val springX = Spring(omega = 20f, zeta = 0.78f, posEps = 0.6f, velEps = 24f)
    private val springY = Spring(omega = 20f, zeta = 0.78f, posEps = 0.6f, velEps = 24f)

    // ---- 捏合 ----
    private var pinchBaseScale = 1f
    private var pinchImgX = 0f
    private var pinchImgY = 0f
    /** 最近一次双指质心（屏幕坐标）：松手回弹要以它当锚点，图像才在原处缩小 */
    private var lastPinchX = -1f
    private var lastPinchY = -1f
    /**
     * 捏合过程中的"倍率速度"（对 log 倍率求导，单位 1/秒）。
     *
     * 手指还在张开时松手，图应该**顺着这股劲再走一点点**再被弹簧拉回来——
     * 这就是 iOS 那个"Q 弹"的来源：不是纯粹的收尾动画，而是"接力"。
     * 用 EMA 平滑，避免单帧抖动被放大；停住不动超过 90ms 立刻归零，
     * 否则"捏到位置、按住想一下、再松手"会莫名其妙地被甩一下。
     */
    private var pinchVelLog = 0f
    private var pinchLastLog = 0f
    private var pinchLastMs = 0L

    private var zoomAnim: ValueAnimator? = null
    // ---- 回弹弹簧：对 log(scale) 做二阶弹簧，锚点每帧重算 ----
    private var settleActive = false
    /** ζ 0.92 → 0.62：落地时会有一次清清楚楚的"回弹"，而不是贴上去。这就是 Q 弹的来源 */
    private val scaleSpring = Spring(omega = 16.5f, zeta = 0.62f, posEps = 0.0006f, velEps = 0.07f)
    private var anchorSx = 0f
    private var anchorSy = 0f
    private var anchorImgX = 0f
    private var anchorImgY = 0f
    private val scaleLoop = FrameLoop(this) { dt -> stepScaleSpring(dt) }
    private val zoomCurve = PathInterpolator(0.21f, 0.88f, 0.29f, 1f)
    private val flinger = FrameLoop(this) { dt -> stepGlide(dt) }

    // ------------------------------------------------------------------ 内容

    fun setPhoto(bmp: Bitmap?, info: HeifInfo?) {
        val oldAspect = if (fitW > 0f && fitH > 0f) fitW / fitH else 0f
        val hadFit = oldAspect > 0f
        // 换底图：同一张、比例一致的才做淡化（缩略图→预览→全尺寸是这条路）。
        // 换的是另一张照片就没什么可淡的，直接切。
        val prev = bitmap
        if (bmp != null && prev != null && prev !== bmp && !prev.isRecycled &&
            prev.height > 0 && bmp.height > 0
        ) {
            val a0 = prev.width.toFloat() / prev.height
            val a1 = bmp.width.toFloat() / bmp.height
            if (abs(a1 - a0) / a0 < 0.02f) {
                swapFrom = prev
                swapStart = SystemClock.uptimeMillis()
                // 换档的那一次铺长一点、带缓出；普通换代（预览→全尺寸）还是 160 线性
                swapMs = if (hdrRamp) 340 else 160
                swapEase = hdrRamp
                hdrRamp = false
            } else {
                swapFrom = null
                swapEase = false
                hdrRamp = false
            }
        } else {
            swapFrom = null
            swapEase = false
            hdrRamp = false
        }
        bitmap = bmp
        // 首帧先让底图上屏，260ms 之后再开始预取 1:1 那块（错开，不抢首帧的带宽）。
        // 预取不在这里开：底图会连着换好几次（缩略 → 预览 → 全尺寸），
        // 每换一次就解一块 1:1 是纯浪费。由外层在"全尺寸落地/落页"时调 prefetchDetailOnce()。
        // 这里原来给底图开了 setHasMipMap(true)。代价是每张整图多占约 33% 的显存，
        // 而查看器同时活着 3 页（当前页 + 左右各一页）、HDR 补丁又是 F16 大图，
        // 1440×2160 的机器上显存很容易被顶爆 —— GPU 内存耗尽时进程是被驱动直接杀掉的，
        // 用户看到的就是"没有任何提示、突然闪退"。观感上三线性只比双线性锐一点点，
        // 而 1.4.10 之后放大已经靠补丁保证清晰度，所以这里撤掉 mipmap，换取显存余量。
        imageInfo = info
        imgW = (info?.width ?: bmp?.width ?: 1).toFloat()
        imgH = (info?.height ?: bmp?.height ?: 1).toFloat()
        patch?.takeIf { !it.isRecycled }?.recycle()
        patch = null
        patchSrc = null
        patchSample = 1f
        // 缩略图 → 预览 → 全尺寸，换的只是像素密度，比例可能有千分之几的取整误差。
        // 比例差在 2% 以内一律沿用旧 fit：视口尺寸、缩放、偏移一个像素都不动，
        // 换图时不会"整张图缩一下/挪一下"。底图按旧矩形铺、补丁按 imgW/imgH 铺，
        // 两者共用 k = fitW*scale/imgW，仍然严格对齐。
        val newAr = if (bmp != null && bmp.height > 0) bmp.width.toFloat() / bmp.height else 0f
        if (hadFit && newAr > 0f && abs(newAr - oldAspect) / oldAspect < 0.02f) {
            clampOffsets()
            invalidate()
            askDetailSoon()
            return
        }
        computeFit()
        val newAspect = if (fitW > 0f && fitH > 0f) fitW / fitH else 0f
        // 长宽比真的改了（横图换竖图之类）才复位倍率
        if (oldAspect > 0f && abs(newAspect - oldAspect) / oldAspect > 0.002f) {
            scale = 1f
            ox = 0f
            oy = 0f
        }
        clampOffsets()
        invalidate()
        askDetailSoon()
    }

    fun displayBitmap(): Bitmap? = bitmap

    fun setFilterBitmap(b: Bitmap?, preset: Int = 0) {
        val newPreset = if (b != null) preset else 0
        val samePreset = b != null && filterBmp != null && filterPreset == newPreset
        if (filterBmp === b && filterPreset == newPreset) return
        filterBmp = b
        filterPreset = newPreset
        // 换滤镜 / 摘滤镜：旧的高清补丁颜色已经不对，立刻撤掉；同一款滤镜的
        // 480→1600 预览换代则保留补丁（补丁直接由原图算出，密度比两者都高）。
        if (!samePreset) {
            clearPatch()
            detailPending = false
        }
        invalidate()
        // 当前处于放大态时，马上按新滤镜/当前倍率重新要一块锐利补丁
        if (isZoomed) askDetailSoon()
    }

    fun filterActive(): Boolean = filterBmp != null

    /** 滤镜层用的是哪张原图（底图换代后旧滤镜结果就作废） */
    fun hasFilterFor(): Bitmap? = filterBmp

    /** 调试用：此刻挂着的 1:1 补丁、它对应的采样密度与缩放 */
    fun debugPatch(): Bitmap? = patch
    fun debugPatchSample(): Float = patchSample
    /** 补丁在【原图坐标】里盖住的那块矩形；用来和 Mac 侧全解码的同一块做像素级对比 */
    fun debugPatchSrc(): Rect? = patchSrc
    fun debugImageView(): String =
        "scale=" + scale + " fitW=" + fitW + " imgW=" + imgW + " imgH=" + imgH +
            " centerX=" + centerX + " centerY=" + centerY + " ox=" + ox + " oy=" + oy +
            " vp=" + vpW + "x" + vpH
    fun debugScaleNow(): Float = scale
    fun debugBitmap(): Bitmap? = bitmap

    fun clearPhoto() {
        cancelZoomAnim()
        prefetchWanted = false
        stopMotion()
        bitmap = null
        filterBmp = null
        swapFrom = null
        imageInfo = null
        scale = 1f
        ox = 0f
        oy = 0f
        pressPulse = 1f
        patch?.takeIf { !it.isRecycled }?.recycle()
        patch = null
        patchSrc = null
        patchSample = 1f
        invalidate()
    }

    fun resetToFit() {
        cancelZoomAnim()
        stopMotion()
        scale = 1f
        ox = 0f
        oy = 0f
        clearPatch()
        invalidate()
    }

    // ------------------------------------------------------------------ 几何

    /**
     * 冻结视口。
     *
     * 这是"单击显示状态栏、图片不动"的结构性保证：所有几何（适屏尺寸 fit、
     * 平移边界、质心反算、绘制中心）只认这两个数，**不读 View 的实时 width/height**。
     *
     * 只有真正换了视口（旋转、分屏、折叠展开）才更新；系统栏那一两百像素的挤压
     * 一律不理——图就钉在屏幕上，状态栏和按钮浮在它上面。
     */
    private var vpW = 0
    private var vpH = 0

    private fun syncViewport() {
        if (vpW == 0 || vpH == 0) {
            syncScreenSize()
            vpW = width
            // 可见高度不可能超过整块屏幕（有的机器窗口会比屏幕多伸出几十像素）
            vpH = if (screenH > 0) minOf(height, screenH) else height
        }
    }

    /**
     * 屏幕锚点。
     *
     * 读的是**照片层（PhotoDeck）自己**在屏幕上的位置，不是本 View 的。
     * 这一点很关键：本 View 会被翻页横移，如果读它自己，翻页手势会被当成
     * "窗口挪动了"而反向抵消掉，翻页就完全失灵。照片层是铺满整块的那一层，
     * 翻页只在它下面横移页，它本身一动不动——所以它是最干净的参照系。
     *
     * 每次画之前读一次，照片中心就摆在"屏幕中心 − 照片层原点"。
     * 于是不管系统把窗口推到哪儿（给状态栏让位、给导航条让位、避让挖孔、
     * 边缘手势区、某些 OEM 往 DecorView 上加的安全区偏移），照片在屏幕上都是钉死的。
     * 这里没有任何机型相关常数，换手机一样成立。
     */
    private val ptmp = IntArray(2)
    private var anchorX = 0f
    private var anchorY = 0f

    /** 整块显示屏的尺寸：照片要钉在"屏幕中心"，而不是"窗口中心" */
    private var screenW = 0
    private var screenH = 0

    private fun syncScreenSize() {
        val wm = context.getSystemService(WindowManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            if (b.width() > 0 && b.height() > 0) {
                screenW = b.width()
                screenH = b.height()
            }
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                screenW = dm.widthPixels
                screenH = dm.heightPixels
            }
        }
    }

    private fun syncAnchor() {
        val layer = parent as? View ?: return
        // 开合动画那几百毫秒里照片层自己在缩放/位移，这期间不更新锚点：
        // 那段动画本来就是"从网格里长出来"，不需要额外锚定
        if (layer.scaleX != 1f || layer.scaleY != 1f ||
            layer.translationX != 0f || layer.translationY != 0f
        ) return
        layer.getLocationOnScreen(ptmp)
        anchorX = ptmp[0].toFloat()
        anchorY = ptmp[1].toFloat()
    }

    /**
     * 是否按"整个屏幕"来摆。
     *
     * 只看视口占屏幕的比例：铺满整屏（含系统栏显隐吃掉几十像素）都算，
     * 分屏 / 小窗（通常只有七成以下）不算，那时以自己窗口中心为准。
     */
    private val coversScreen: Boolean
        get() = screenH > 0 && screenW > 0 &&
            vpH >= screenH * 0.9f && vpW >= screenW * 0.9f

    /**
     * 绘制中心（本 View 坐标系）。
     *
     * 盖满整屏时钉在**屏幕**中心；分屏/小窗时钉在自己的窗口中心。
     * 窗口被系统挪了多少，这里就反向补多少。
     */
    private val centerX: Float
        get() {
            syncAnchor()
            return if (coversScreen) screenW / 2f - anchorX else vpW / 2f
        }

    private val centerY: Float
        get() {
            syncAnchor()
            return if (coversScreen) screenH / 2f - anchorY else vpH / 2f
        }

    private fun computeFit() {
        val b = bitmap
        syncViewport()
        if (b == null || vpW == 0 || vpH == 0) {
            fitW = 0f
            fitH = 0f
            return
        }
        val s = min(vpW.toFloat() / b.width, vpH.toFloat() / b.height)
        fitW = b.width * s
        fitH = b.height * s
        if (fitW <= 0f || fitH <= 0f) {
            fitW = vpW.toFloat()
            fitH = vpH.toFloat()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)

        // 判断"是不是真的换了视口"只看两件事：
        //  1) 宽度变了 —— 旋转、分屏、折叠展开一定会改宽度；
        //  2) 高度变了 20% 以上 —— 分屏拖分隔条。
        // 系统栏显隐**只动高度、幅度也就百分之几**，一律忽略：不重算 fit、不碰 offset，
        // 图自然一个像素都不动。这样判断不需要任何"百分比阈值去猜机型"。
        val dw = abs(w - oldw)
        val dh = abs(h - oldh)
        val real = oldw <= 0 || oldh <= 0 || dw > maxOf(1f, oldw * 0.01f) || dh > oldh * 0.20f
        if (!real) return

        // 真换了视口（旋转 / 分屏）：保证"屏幕中心看到的还是同一块原图"，
        // 放大态按 fit 比例补 scale，让图像的绝对显示尺寸不变。
        val oldFitW = fitW
        val kOld = if (fitW > 0f && imgW > 0f) fitW * scale / imgW else 0f
        val cxImg = if (kOld > 0f && oldw > 0) (-ox) / kOld + imgW / 2f else imgW / 2f
        val cyImg = if (kOld > 0f && oldh > 0) (-oy) / kOld + imgH / 2f else imgH / 2f

        syncScreenSize()
        vpW = w
        vpH = if (screenH > 0) minOf(h, screenH) else h
        computeFit()

        if (oldFitW > 0f && fitW > 0f && abs(fitW - oldFitW) / oldFitW > 0.002f && scale > 1.02f) {
            scale = (scale * fitW / oldFitW).coerceIn(1f, maxScale)
        }
        val kNew = if (fitW > 0f && imgW > 0f) fitW * scale / imgW else 0f
        if (kNew > 0f && kOld > 0f) {
            ox = -(cxImg - imgW / 2f) * kNew
            oy = -(cyImg - imgH / 2f) * kNew
            if (scale > maxScale) scale = maxScale
            if (scale < 1f) scale = 1f
        }
        clampOffsets()
    }

    /** 双击要放到的"填满屏幕"倍率 */
    val fillScale: Float
        get() = if (fitW <= 0f || fitH <= 0f) 1f else max(vpW / fitW, vpH / fitH)

    /**
     * 最大倍率：**1:1 的 3 倍**（对齐 iOS 相册主流：双击约 1:1 的 1.9 倍，继续捏合可到约 3 倍）。
     *
     * 1:1 那一档补丁是逐像素对齐画上去的，锐度就是原图的锐度；超过 1:1 后是双线性放大
     * （像素块变大、边缘变柔，但不会糊成一片）。
     *
     * 小图（1920 宽的导出图）1:1 只有 1.1×，下限仍保到"填满屏幕"。
     */
    val maxScale: Float
        get() {
            if (fitW <= 0f || imgW <= 0f) return (fillScale * 6f).coerceIn(3f, 48f)
            val oneToOne = imgW / fitW
            val cap = max(oneToOne * 3f, min(fillScale, oneToOne * 2.5f))
            // 小图（宽度小于屏幕）oneToOne*3 可能连“填满屏幕”都不到，至少保住 fillScale，否则双击放大几乎看不出变化
            return max(fillScale, min(fillScale * 8f, cap)).coerceIn(1f, 48f)
        }

    fun maxOffsetX(): Float = max(0f, (fitW * scale - vpW) / 2f)
    fun maxOffsetY(): Float = max(0f, (fitH * scale - vpH) / 2f)

    private fun bounceDimY(lim: Float): Float = max(lim, vpH * 0.35f)

    /**
     * 越界倍率的"软顶"。
     *
     * 越过最大倍率后不是硬停，而是**允许继续放大、但越来越沉**：
     * `f(x) = cap·(1 − e^(−x/cap))`。这个形状的关键是**起点斜率正好是 1**——
     * 刚过上限时手指捏开多少图就大多少（不会突然变闷），
     * 越往后斜率按 e 衰减：过 1 个 cap 只剩 37%，过 2 个 cap 只剩 13%，
     * 最后整体上限锁在"再多 14%"，怎么捏都不会跑远。松手回到最大倍率。
     */
    private val overCap: Float get() = maxScale * 0.14f

    private fun rubberScale(s: Float): Float = when {
        s < 1f -> 1f - rubberBand(1f - s, 0.35f)
        s > maxScale -> maxScale + overCap * (1f - exp(-(s - maxScale) / overCap))
        else -> s
    }

    private fun clampOffsets() {
        ox = clamp(ox, -maxOffsetX(), maxOffsetX())
        oy = clamp(oy, -maxOffsetY(), maxOffsetY())
    }

    private fun imagePointAt(x: Float, y: Float): FloatArray {
        if (fitW <= 0f || fitH <= 0f) return floatArrayOf(imgW / 2f, imgH / 2f)
        val k = fitW * scale / imgW
        return floatArrayOf(
            (x - centerX - ox) / k + imgW / 2f,
            (y - centerY - oy) / k + imgH / 2f
        )
    }

    /** 当前照片在屏幕（本 View）坐标系里的矩形 */
    fun photoRect(out: RectF) {
        val w = fitW * scale
        val h = fitH * scale
        val cx = centerX + ox
        val cy = centerY + oy
        out.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
    }

    /** 这张图未缩放、未平移时的适屏矩形（视频层缓冲区固定按这块大小，缩放只走图层变换） */
    fun fitRect(out: RectF) {
        if (fitW <= 0f || fitH <= 0f) {
            out.setEmpty()
            return
        }
        val cx = centerX
        val cy = centerY
        out.set(cx - fitW / 2f, cy - fitH / 2f, cx + fitW / 2f, cy + fitH / 2f)
    }

    /** 视频播放中用户缩放/平移了海报：每帧通知，让视频图层贴住照片矩形 */
    var onVideoGeometry: (() -> Unit)? = null

    private fun notifyVideoGeometry() {
        onVideoGeometry?.invoke()
    }

    // ------------------------------------------------------------------ 绘制

    override fun onDraw(canvas: Canvas) {
        // 每帧对一次"照片层在屏幕上有没有被挪动"（centerX/centerY 内部会同步锚点）：
        // 挪了就反向补，照片在屏幕上纹丝不动
        val fb = filterBmp
        val b = (if (fb != null && !fb.isRecycled) fb else bitmap) ?: return
        // 位图可能已经被别的路径回收（缓存清理/解码失败）。Canvas 画回收过的位图会直接抛
        // IllegalArgumentException 把进程带走 —— 宁可这一帧空着，也不能崩。
        if (b.isRecycled) return
        if (fitW <= 0f) return
        // 实况按下的微放大只乘在绘制尺寸上：几何（fit/scale/ox/oy/补丁原点）全部照旧，
        // 所以抬手回到 1 不会有任何状态残留，放大态下也不会和捏合打架。
        val pul = pressPulse
        val w = fitW * scale * pul
        val h = fitH * scale * pul
        val cx = centerX + ox
        val cy = centerY + oy
        dst.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        // 转场裁切只在开合动画里有效。任何时刻这份裁切退化（宽高掉到一个像素级）
        // 都当成"没有裁切"，绝不让一层错位的 src 把整张照片画成空白。
        val ts0 = transSrc
        val ts = if (ts0 != null && ts0.width() >= 2 && ts0.height() >= 2) ts0 else null
        // 转场里照片层自己在动，淡化没有意义，直接断掉
        if (ts != null) swapFrom = null

        // 底图换代（内嵌预览 → 全尺寸）：旧图先整张垫着，新图 0→1 淡上来。
        // 直接换位图就是"糊 → 清楚"的一下跳变，120Hz 上非常明显。
        var baseAlpha = 255
        val sf = if (fb != null) { swapFrom = null; null } else swapFrom
        if (sf != null && !sf.isRecycled && sf !== b) {
            val raw = ((SystemClock.uptimeMillis() - swapStart).toFloat() / swapMs).coerceIn(0f, 1f)
            // 缓出：0 → 1 走得"先快后慢"。换档要的是"亮起来"的感觉，
            // 线性会让最亮的那一段挤在最后几帧里，看起来还是一次跳。
            val t = if (swapEase) 1f - (1f - raw) * (1f - raw) * (1f - raw) else raw
            canvas.drawBitmap(sf, ts, dst, paint)
            if (t >= 1f) {
                swapFrom = null
            } else {
                baseAlpha = (255 * t).toInt()
                invalidate()
            }
        } else if (sf != null) {
            swapFrom = null
        }
        // 把绘制裁到视口：dst 可能有 4000+ 像素宽（8K 图放大后），远超屏幕。
        // Skia 在超大目标上会走分块/降采样，和"小目标"的采样结果对不上，
        // 补丁边界就会出现一条亮度缝。先 clip 到可见范围，两边走同一条路径。
        val sc = canvas.save()
        canvas.clipRect(0f, 0f, vpW.toFloat(), vpH.toFloat())
        if (baseAlpha < 255) {
            paint.alpha = baseAlpha
            canvas.drawBitmap(b, ts, dst, paint)
            paint.alpha = 255
        } else {
            canvas.drawBitmap(b, ts, dst, paint)
        }
        canvas.restoreToCount(sc)

        // 滤镜态也允许高清补丁叠在 1600 预览上：补丁同样套了当前 LUT，只负责把放大后的细节拉回原图清晰度
        val p = patch
        val src = patchSrc
        // 28%：越界回弹可能一次收 20%，容差太紧补丁会在动画中途被撤掉、
        // 容差太紧就会在这些瞬间把补丁撤掉、退回 2520 底图 —— 看起来就是"清晰→糊一下→又清晰"。
        // 补丁的落点永远用**当前** scale 重算，所以放宽容差只会让它略微不匹配分辨率，
        // 不会错位，也不会露缝。
        if (ts == null && p != null && !p.isRecycled && src != null) {
            val k = fitW * scale * pul / imgW
            // 预取的那块是 1:1 密度，适屏时它要缩小 3 倍多才铺上来 —— 双线性缩这么快
            // 会出锯齿和摩尔纹（比底图还难看）。密度富余太多就先不画，放大到
            // k ≈ 密度一半以上再让它上屏，那时它一定是"更清楚"的那张。
            if (patchSample > k * 2f + 0.02f) {
                return
            }
            patchDst.set(
                cx + (src.left - imgW / 2f) * k,
                cy + (src.top - imgH / 2f) * k,
                cx + (src.right - imgW / 2f) * k,
                cy + (src.bottom - imgH / 2f) * k
            )
            // 补丁的屏幕投影正好 1:1 时，把落点对齐到整像素 —— 浮点落点会让 Skia
            // 每次采样都插 0.5 个像素。注意：**滤波一直开着**。
            // 以前这里在 ±2% 范围内切成最近邻、出了范围又切回双线性，捏合时来回跨过
            // 这条线，画面上就会"锐一下、软一下"地跳，边缘还会突然出锯齿。
            // 1:1 时双线性本身就是原样取样，开不开滤波结果一样，没必要来回切。
            val exact = p.width > 0 && p.height > 0 &&
                abs(patchDst.width() / p.width - 1f) <= 0.002f &&
                abs(patchDst.height() / p.height - 1f) <= 0.002f
            if (exact) {
                val l = (patchDst.left + 0.5f).toInt().toFloat()
                val t = (patchDst.top + 0.5f).toInt().toFloat()
                patchDst.set(l, t, l + p.width, t + p.height)
            }
            // 新补丁从 0.5 淡到 1：底图透上来一点，"变清楚"是渐进的
            val a = patchFadeAlpha()
            if (a < 1f) {
                paint.alpha = (255 * a).toInt()
                canvas.drawBitmap(p, null, patchDst, paint)
                paint.alpha = 255
                invalidate()
            } else {
                canvas.drawBitmap(p, null, patchDst, paint)

            }
        }
    }

    /**
     * 照片此刻在屏幕上的矩形（view 坐标 = 屏幕坐标，这一层铺满整屏）。
     *
     * 实况播放要"盖在照片原位"，几何必须和照片一致；这里给出的就是 onDraw 用的 dst。
     */
    fun dstOnScreen(out: RectF) {
        out.set(dst)
    }

    /** 补丁淡入进度：0.5 → 1；没有在淡化就返回 1 */    private fun patchFadeAlpha(): Float {
        if (patchFadeMs <= 0) return 1f
        val t = ((SystemClock.uptimeMillis() - patchFadeStart).toFloat() / patchFadeMs).coerceIn(0f, 1f)
        if (t >= 1f) {
            patchFadeMs = 0
            return 1f
        }
        return 0.5f + 0.5f * t
    }

    /**
     * 退出拖动一旦插手，转场裁切必须立刻失效：这套裁切只属于开合动画，
     * 留在拖动里会把照片画成"图中间的一小块"，看起来就是整张不见了。
     */
    fun clearTransition() {
        if (transSrc != null) {
            transSrc = null
            invalidate()
        }
    }

    /**
     * 当前**位图**的像素宽高（不是原图尺寸 —— 预览态下位图可能只有几百像素，
     * 而 drawBitmap 的源矩形只认位图坐标，两者混用会裁到图外）。
     */
    val imageWidth: Float get() = (bitmap?.width ?: 1).toFloat()
    val imageHeight: Float get() = (bitmap?.height ?: 1).toFloat()

    /**
     * 转场：把"图中心的一块"铺满 [boxW] × [boxH]（屏幕尺寸，未算外层缩放）。
     *
     * [pxScale] 是"图的一个像素此刻占屏幕多少像素"，源裁切的宽高就由
     * `box / pxScale` 直接得出 —— 这样每一帧源和目标都是同一个缩放，
     * 内容既不会被拉扁，也不会因为"宽高各插各的"而在中间帧变形。
     * 传 pxScale <= 0 表示恢复整图。
     */
    fun setTransitionFrame(boxW: Float, boxH: Float, pxScale: Float) {
        val iw = imageWidth
        val ih = imageHeight
        if (pxScale <= 0f || boxW <= 1f || boxH <= 1f || iw <= 1f || ih <= 1f) {
            if (transSrc != null) {
                transSrc = null
                invalidate()
            }
            return
        }
        val sw = (boxW / pxScale).coerceAtMost(iw)
        val sh = (boxH / pxScale).coerceAtMost(ih)
        val r = transSrc ?: Rect().also { transSrc = it }
        r.set(
            (iw / 2f - sw / 2f).roundToInt(), (ih / 2f - sh / 2f).roundToInt(),
            (iw / 2f + sw / 2f).roundToInt(), (ih / 2f + sh / 2f).roundToInt()
        )
        invalidate()
    }

    // ------------------------------------------------------------------ 捏合

    fun beginPinch(focusX: Float, focusY: Float) {
        if (fitW <= 0f) return
        cancelZoomAnim()
        stopMotion()
        panning = false
        pinchBaseScale = scale
        lastPinchX = focusX
        lastPinchY = focusY
        pinchVelLog = 0f
        pinchLastLog = ln(scale)
        pinchLastMs = SystemClock.uptimeMillis()
        val p = imagePointAt(focusX, focusY)
        pinchImgX = p[0]
        pinchImgY = p[1]
    }

    /** factor 是相对 [beginPinch] 的累计倍率；focus 是当前双指质心 */
    /** 调试用：以"视口中心"为锚，把倍率设成绝对值（模拟用户在屏幕正中捏合） */
    fun debugZoomCentered(target: Float) {
        if (fitW <= 0f) return
        val k = fitW * scale / imgW
        if (k <= 0f) return
        pinchBaseScale = scale
        pinchImgX = (vpW / 2f - centerX - ox) / k + imgW / 2f
        pinchImgY = (vpH / 2f - centerY - oy) / k + imgH / 2f
        pinchBy(target / scale, vpW / 2f, vpH / 2f)
    }

    fun pinchBy(factor: Float, focusX: Float, focusY: Float) {
        if (fitW <= 0f || factor <= 0f || factor.isNaN() || factor.isInfinite()) return
        lastPinchX = focusX
        lastPinchY = focusY
        val s = rubberScale(pinchBaseScale * factor)
        val k = fitW * s / imgW
        scale = s
        ox = focusX - centerX - (pinchImgX - imgW / 2f) * k
        oy = focusY - centerY - (pinchImgY - imgH / 2f) * k
        clampOffsets()

        // 估一下"倍率现在涨得多快"。用 log 倍率的导数：捏开一倍和捏开两倍
        // 应该是同一种速度感。超过 90ms 没动过就当手指停住了，速度归零。
        val now = SystemClock.uptimeMillis()
        val dt = now - pinchLastMs
        val cur = ln(s)
        if (dt in 1..90) {
            val inst = (cur - pinchLastLog) / (dt / 1000f)
            pinchVelLog = pinchVelLog * 0.35f + inst * 0.65f
        } else if (dt > 90) {
            pinchVelLog = 0f
        }
        pinchLastLog = cur
        pinchLastMs = now

        invalidate()
        // 捏停手 160ms 后补高清块；还在动就一直往后推
        askDetailSoon()
    }

    /**
     * 松手回收：只处理"低于 1×"和"超过上限"，
     * 1×~max 之间停在用户捏到的倍率（iOS 不会一松手就弹回 1×）。
     *
     * @param animate false 用于还有一根手指留在屏上、马上要接着平移的情况
     */
    fun endPinch(animate: Boolean) {
        panning = false
        val ax = if (lastPinchX >= 0f) lastPinchX else centerX
        val ay = if (lastPinchY >= 0f) lastPinchY else centerY

        // 还留一根手指在屏上：倍率**什么都不动**（包括越过上限的那一点）。
        // 用户接下来是单指拖着看，等最后一根手指抬起再一次性收回。
        // 抬一根手指就变倍率会显得画面"被人拽了一下"。
        if (!animate) {
            if (scale < 0.999f) {
                springToScale(1f, ax, ay, v0 = pinchVelLog.coerceIn(-2.6f, 2.6f))
                return
            }
            clampOffsets()
            invalidate()
            return
        }

        // 最后一根手指抬起：越界（捏过上限 / 缩过 1×）就用弹簧收回，锚点是双指质心
        if (settleScaleIfNeeded()) return

        val target = if (abs(scale - 1f) < 0.015f) 1f else scale
        if (abs(target - scale) < 0.002f) {
            // 已经在合法倍率上，只把偏移收紧
            if (target <= 1.002f) {
                ox = 0f
                oy = 0f
            }
            clampOffsets()
            invalidate()
            askDetailSoon()
            return
        }
        springToScale(target, ax, ay)
    }

    /**
     * 倍率收尾的唯一入口：超过上限 → 弹回上限；缩过 1× → 弹回 1×。
     *
     * 必须收敛在一处，因为"松手"有两条路：
     *  - 两根手指一起抬起（`endPinch(true)`）；
     *  - 先抬一根（这时保持越界倍率不动），剩下那根当平移用，
     *    最后抬起时走的是 `endPan`。
     * 之前只有第一条路做了回弹，第二条路直接把越界倍率留在了屏幕上——
     * 表现就是"捏过极限以后松手，图停在放大的地方不回来"。
     *
     * @return true 表示已经接管，调用方不要再做别的收尾动作
     */
    private fun settleScaleIfNeeded(): Boolean {
        val ax = if (lastPinchX >= 0f) lastPinchX else centerX
        val ay = if (lastPinchY >= 0f) lastPinchY else centerY
        // 松手瞬间手指还在动的速度接力给弹簧（这就是"Q 弹"的来处），
        // 但幅度要钳住：有人能瞬间捏 8%/帧，不钳就会被甩出上限一大截。
        // 只有"刚松手"才接力：先抬一根手指、拖了两秒再抬最后一根时，
        // 那个速度早就过期了，硬塞给弹簧会凭空弹一下。
        val fresh = SystemClock.uptimeMillis() - pinchLastMs <= 90L
        val v = if (fresh) pinchVelLog.coerceIn(-2.6f, 2.6f) else 0f
        return when {
            scale > maxScale + 0.002f -> {
                springToScale(maxScale, ax, ay, v0 = v)
                true
            }
            scale < 0.999f -> {
                springToScale(1f, ax, ay, v0 = v)
                true
            }
            else -> false
        }
    }

    // ------------------------------------------------------------------ 平移

    fun beginPan() {
        if (fitW <= 0f) return
        // 低于 1× 的收回动画要让它跑完；此时这根手指已经在当翻页用
        if (scale >= 0.999f) cancelZoomAnim()
        panning = true
        rawPanX = ox
        rawPanY = oy
    }

    /**
     * 单指平移。返回横向没能吃掉的位移，交给翻页层；
     * 纵向到边只做橡皮筋，不翻页、不退出。
     */
    fun panBy(dx: Float, dy: Float): Float {
        if (fitW <= 0f) return dx
        if (scale <= 1.002f) {
            // 单指留在屏上、倍率还差一点点：短动画收回，不要跳帧
            if (scale < 0.999f) {
                if (zoomAnim == null) animateToScale(1f, centerX, centerY, 200L)
            } else if (abs(ox) > 0.5f || abs(oy) > 0.5f) {
                if (zoomAnim == null) animateToScale(1f, centerX, centerY, 200L)
            }
            return dx
        }
        if (!panning) beginPan()
        cancelZoomAnim()

        rawPanX += dx
        rawPanY += dy
        val limX = maxOffsetX()
        val limY = maxOffsetY()

        var overflow = 0f
        if (rawPanX > limX) {
            overflow = rawPanX - limX
            rawPanX = limX
            ox = limX
        } else if (rawPanX < -limX) {
            overflow = rawPanX + limX
            rawPanX = -limX
            ox = -limX
        } else {
            ox = rawPanX
        }

        oy = when {
            limY <= 0.5f -> {
                rawPanY = 0f
                0f
            }
            rawPanY > limY -> limY + rubberBand(rawPanY - limY, bounceDimY(limY))
            rawPanY < -limY -> -limY + rubberBand(rawPanY + limY, bounceDimY(limY))
            else -> rawPanY
        }

        invalidate()
        askDetailSoon()
        return overflow
    }

    fun endPan(vx: Float, vy: Float) {
        panning = false
        if (fitW <= 0f) return
        // 这一根手指是"双指里的最后一根"：倍率还越着界，先把它优雅收回，
        // 再谈滑行。之前漏了这一步，越界倍率就永久留在屏幕上了。
        if (settleScaleIfNeeded()) return
        if (scale <= 1.002f) {
            snapScaleToFit()
            return
        }
        val limX = maxOffsetX()
        val limY = maxOffsetY()
        val outside = ox > limX + 0.2f || ox < -limX - 0.2f ||
                oy > limY + 0.2f || oy < -limY - 0.2f
        if (outside) {
            startGlide(vx, vy)
            return
        }
        if (hypot(vx, vy) < 30f * density) {
            clampOffsets()
            invalidate()
            askDetailSoon()
            return
        }
        startGlide(vx, vy)
    }

    private fun startGlide(vx: Float, vy: Float) {
        val cap = 7200f
        val speed = hypot(vx, vy)
        val k = if (speed > cap) cap / speed else 1f
        glideVx = vx * k
        glideVy = vy * k
        flinger.start()
    }

    /**
     * 松手后的滑行：界内指数摩擦，撞边交给弹簧（保留速度，所以会有一下轻微回弹）。
     * 两个轴各自收敛，斜着甩也不会变成"先停 X 再停 Y"。
     */
    private fun stepGlide(dtMs: Float): Boolean {
        val dt = dtMs / 1000f
        val limX = maxOffsetX()
        val limY = maxOffsetY()
        var alive = false

        if (limX <= 0.5f) {
            // 这个倍率下横向根本没得移（比如宽幅照片还在屏幕上留白），别让滑行把它飘走
            ox = 0f
            glideVx = 0f
        }
        if (limY <= 0.5f) {
            oy = 0f
            glideVy = 0f
        }

        val atEdgeX = limX > 0.5f &&
                (abs(ox) > limX + 0.5f ||
                        (glideVx > 0f && ox >= limX - 0.01f) ||
                        (glideVx < 0f && ox <= -limX + 0.01f))
        if (atEdgeX) {
            springX.reset(ox, glideVx, if (ox >= 0f) limX else -limX)
            if (springX.step(dtMs)) alive = true
            ox = springX.value
            glideVx = springX.velocity
        } else if (abs(glideVx) > 24f) {
            val nx = ox + glideVx * dt
            glideVx *= exp(-3.4f * dt)
            if (limX > 0.5f && (nx > limX || nx < -limX)) {
                ox = if (nx > 0f) limX else -limX
            } else {
                ox = nx
            }
            alive = true
        } else {
            glideVx = 0f
        }

        val atEdgeY = limY > 0.5f &&
                (abs(oy) > limY + 0.5f ||
                        (glideVy > 0f && oy >= limY - 0.01f) ||
                        (glideVy < 0f && oy <= -limY + 0.01f))
        if (atEdgeY) {
            springY.reset(oy, glideVy, if (oy >= 0f) limY else -limY)
            if (springY.step(dtMs)) alive = true
            oy = springY.value
            glideVy = springY.velocity
        } else if (abs(glideVy) > 24f) {
            val ny = oy + glideVy * dt
            glideVy *= exp(-3.4f * dt)
            if (limY > 0.5f && (ny > limY || ny < -limY)) {
                oy = if (ny > 0f) limY else -limY
            } else {
                oy = ny
            }
            alive = true
        } else {
            glideVy = 0f
        }

        invalidate()
        if (!alive) {
            clampOffsets()
            invalidate()
            askDetailSoon()
        }
        return alive
    }

    private fun snapScaleToFit() {
        flinger.stop()
        glideVx = 0f
        glideVy = 0f
        scale = 1f
        ox = 0f
        oy = 0f
        invalidate()
        askDetailSoon()
    }

    // ------------------------------------------------------------------ 双击

    /**
     * 双击：未放大时，横屏照片（宽 > 高）直接放大到填满屏幕，竖屏照片放大 2×；
     * 已处于任何放大状态时双击回到适应屏幕；都以双击点为锚点缩放。
     */
    fun toggleZoom(tapX: Float, tapY: Float) {
        if (fitW <= 0f) return
        val upper = maxScale.coerceAtLeast(1f)
        val target = if (scale > 1.01f) {
            1f
        } else {
            val want = if (imgW > imgH) fillScale else 2f
            minOf(want, upper).let { if (it > 1.01f) it else 1f }
        }
        if (abs(target - scale) < 0.001f) return

        // 点到哪里就以哪里为锚放大，全程那块像素钉在手指下。
        // 走可中断的对数弹簧：约 300–340ms 收齐；双击中途再点会接住当前速度反向，
        // 不再像原来的 480ms 定长动画那样慢半拍、打断还会顿一下。
        springZoomTo(target, tapX, tapY)
    }

    /**
     * 双击/缩放的弹簧收尾：对数倍率域上的二阶弹簧，锚点像素每帧反算、始终钉住。
     * 如果上一次缩放弹簧还在跑，先把它当前的速度接过来，保证连续不顿。
     */
    private fun springZoomTo(target: Float, ax: Float, ay: Float, v0: Float = 0f) {
        if (fitW <= 0f || target <= 0f || scale <= 0f) return
        val carry = if (settleActive) scaleSpring.velocity else 0f
        cancelZoomAnim()
        flinger.stop()
        glideVx = 0f
        glideVy = 0f
        panning = false
        val p = imagePointAt(ax, ay)
        anchorSx = ax
        anchorSy = ay
        anchorImgX = p[0]
        anchorImgY = p[1]
        val dLog = abs(ln(target / scale)).coerceAtLeast(1e-4f)
        // 距离越远略快一点；ζ0.90 只留极轻收尾，不会像捏合回弹那样晃
        scaleSpring.omega = 16.5f * sqrt(0.45f / dLog).coerceIn(0.82f, 1.25f)
        scaleSpring.zeta = 0.90f
        scaleSpring.reset(ln(scale), (v0 + carry).coerceIn(-3.5f, 3.5f), ln(target))
        settleActive = true
        scaleLoop.start()
    }

    /**
     * 以 ([ax],[ay]) 为锚点，用二阶弹簧收回 [target] 倍率（松手回弹专用）。
     *
     * @param v0 初始速度（log 倍率/秒）：松手时手指还在张开/收拢，就把它接力给弹簧，
     *           图会先顺着这股劲走一点、再被拉回来。iOS 的"Q 弹"就是这一下。
     */
    private fun springToScale(
        target: Float,
        ax: Float,
        ay: Float,
        omegaOverride: Float = 0f,
        v0: Float = 0f
    ) {
        if (fitW <= 0f || target <= 0f || scale <= 0f) return
        cancelZoomAnim()
        flinger.stop()
        glideVx = 0f
        glideVy = 0f
        panning = false
        val p = imagePointAt(ax, ay)
        anchorSx = ax
        anchorSy = ay
        anchorImgX = p[0]
        anchorImgY = p[1]
        // 频率按 log 跨度自适应（omega 正比于 sqrt(参考跨度 / 实际跨度)）：
        // 越得多一点，收得就慢一点，不会"小越界也慢慢磨、大越界一下砸回来"。
        // 基准 15 / ζ0.62：14% 的越界约 500ms 收完，中途会缩到上限以下约 1% 再回来，
        // 这就是"Q 弹"——再低会晃成橡皮，再高就变成"贴上去"。
        val dLog = abs(ln(target / scale)).coerceAtLeast(1e-4f)
        scaleSpring.omega = if (omegaOverride > 0f) omegaOverride
        else 15f * sqrt(0.10f / dLog).coerceIn(0.82f, 1.20f)
        scaleSpring.zeta = 0.62f
        scaleSpring.reset(ln(scale), v0, ln(target))
        settleActive = true
        scaleLoop.start()
    }

    /**
     * 回弹的一帧。
     *
     * 弹簧跑在 log(scale) 上：倍率指数变化时人眼感知的速度才均匀，
     * 直接对 scale 做弹簧会"开头猛、结尾黏"。
     * 参数 base 16.5 / ζ0.72：收敛约 300ms，落地前有一次约 4% 的轻微过冲——
     * 这就是"Q 弹"；ζ 再低会晃、再高就变成"贴上去"。
     *
     * 位置不做插值：每帧用锚点反算 ox/oy，回弹全程不会有横向漂移。
     */
    private fun stepScaleSpring(dtMs: Float): Boolean {
        val alive = scaleSpring.step(dtMs)
        val s = exp(scaleSpring.value)
        if (s.isNaN() || s <= 0f || s.isInfinite()) {
            settleActive = false
            scaleLoop.stop()
            return false
        }
        scale = s
        applyAnchor(s)
        invalidate()
        if (!alive) {
            settleActive = false
            scale = exp(scaleSpring.target)
            applyAnchor(scale)
            clampOffsets()
            invalidate()
            askDetailSoon()
        }
        return alive
    }

    /** 把当前倍率下"锚点那块原图"摆回屏幕锚点位置，超界时钳住 */
    private fun applyAnchor(s: Float) {
        val k = fitW * s / imgW
        ox = clamp(anchorSx - centerX - (anchorImgX - imgW / 2f) * k,
            -maxOffsetX(), maxOffsetX())
        oy = clamp(anchorSy - centerY - (anchorImgY - imgH / 2f) * k,
            -maxOffsetY(), maxOffsetY())
    }

    /**
     * 以屏幕上的 ([anchorX],[anchorY]) 为锚点做缩放动画。
     *
     * 每一帧都"按锚点重新算位置"，而不是把位移插到某个目标值：
     * 锚点下面的那块原图始终钉在屏幕同一个像素上，倍率怎么变都不会横着滑。
     * 之前的写法锚点其实在屏幕中心，用户在某处放大、松手回弹时图像会朝中心错位一段，
     * 倍率越高错得越明显 —— 这就是"放大到极限再捏、回弹时跳动错位"的根。
     */
    private fun animateToScale(targetScale: Float, anchorX: Float, anchorY: Float, duration: Long) {
        if (fitW <= 0f || targetScale <= 0f) return
        cancelZoomAnim()
        flinger.stop()
        glideVx = 0f
        glideVy = 0f
        panning = false
        val fromScale = scale
        // 锚点对应的原图坐标：必须在动画开始前按当前 scale 算好
        val img = imagePointAt(anchorX, anchorY)
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = duration
        anim.interpolator = zoomCurve
        anim.addUpdateListener {
            val t = it.animatedValue as Float
            // 缩放走对数插值：视觉上速度均匀，慢速收尾时不会"先冲一下再顿住"
            scale = (fromScale.toDouble().pow((1 - t).toDouble()) *
                    targetScale.toDouble().pow(t.toDouble())).toFloat()
            val k = fitW * scale / imgW
            ox = anchorX - centerX - (img[0] - imgW / 2f) * k
            oy = anchorY - centerY - (img[1] - imgH / 2f) * k
            // 倍率变化时合法偏移范围也跟着变；钳一下，避免边缘露白
            ox = clamp(ox, -maxOffsetX(), maxOffsetX())
            oy = clamp(oy, -maxOffsetY(), maxOffsetY())
            invalidate()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: Animator) {
                if (zoomAnim !== a) return
                zoomAnim = null
                scale = targetScale
                val k = fitW * targetScale / imgW
                ox = anchorX - centerX - (img[0] - imgW / 2f) * k
                oy = anchorY - centerY - (img[1] - imgH / 2f) * k
                clampOffsets()
                invalidate()
                askDetailSoon()
            }
        })
        zoomAnim = anim
        anim.start()
    }

    private fun cancelZoomAnim() {
        val z = zoomAnim
        zoomAnim = null
        z?.cancel()
        if (settleActive) {
            settleActive = false
            scaleLoop.stop()
        }
    }

    /**
     * 停掉"惯性滑行"。缩放动画故意保留：
     * 手指落在正在双击放大的画面上时，让 340ms 的动画自然收尾，
     * 比停在 1.7× 这种半截倍率更像系统相册。
     */
    fun stopMotion() {
        flinger.stop()
        glideVx = 0f
        glideVy = 0f
        panning = false
    }

    // ------------------------------------------------------------------ 高清补丁

    private val detailTick = Runnable { maybeRequestDetail() }

    private fun askDetailSoon() {
        removeCallbacks(detailTick)
        postDelayed(detailTick, 90L)
    }

    private fun maybeRequestDetail() {
        val b = bitmap
        val info = imageInfo
        if (b == null) return
        if (info == null) return
        // 画面上真正铺着的位图：滤镜态是 1600 预览（不是底图），密度要按它来判
        val shown = filterBmp?.takeIf { !it.isRecycled } ?: b
        // 缩放动画（双击 340ms、回弹 220ms）期间倍率每帧都在变，
        // 这时候请求的补丁等回来倍率已经不对了，纯浪费解码；等动画收尾再要。
        if (zoomAnim != null || settleActive) {
            askDetailSoon()
            return
        }
        if (vpW == 0 || fitW <= 0f) return
        if (shown.width >= info.width) return
        if (maybePrefetchDetail()) return
        // kView = 原图 1 个 px 在屏幕上占多少 px（1.0 = 1:1 像素，>1 = 已经开始放大原图）。
        // 0.95 太晚：双击到 filling（约 2.25×，kView≈0.54）时画面已经在放大 2520 底图，
        // 那一刻就该上补丁，否则"双击后先糊一下再变清"。
        val kView = fitW * scale / imgW
        // 以前 0.38–0.45 是一段死区：清掉旧补丁、又不请求新的。
        // 捏合过程中只要经过这一段，屏幕上就是纯底图拉伸 —— 那就是"放大后解析力不足"。
        // 倍率太低 / 底图密度已经够用：都不该再要补丁。已有的 1:1 补丁（打开时预取的）
        // 留着备用，别清；其它密度不对的补丁清掉，免得叠影。
        if (kView < 0.36f) {
            if (patchSample < 0.99f) clearPatch()
            return
        }
        // 底图自己就有这个密度了，就别再叠一块"差不多密度的补丁"。
        // 典型场景：适屏（kView≈0.39）时底图 1811px 覆盖 4284px 原图，密度 0.423，
        // 而补丁会按 0.439 再解一遍整张 —— 两张密度只差 4% 却各自重采样一次，
        // 半透明淡入期间叠在一起，高频边缘就变成"两道"，也就是用户说的叠影。
        // 补丁只在"底图密度明显不够"（放大）时才要。
        if (shown.width > 0 && shown.width.toFloat() / imgW >= kView * 0.95f) {
            if (patchSample < 0.99f) clearPatch()
            return
        }
        val src = visibleSourceRect() ?: return
        val covered = patchSrc
        // 旧补丁既覆盖视口、采样密度又跟得上当前倍率，就不必再解一块。
        // 注意判断口径是"采样密度"，不是倍率差：补丁按原图坐标挂着，落点每帧
        // 随当前 scale 重算，倍率变大本身不会让它错位。
        if (covered != null && patch != null && covers(covered, src) &&
            patchSample * 1.15f >= kView
        ) return
        // 已经是 1:1 的补丁、又还盖着视口：再往上放大也没有更细的像素可取（上限卡在 1:1），
        // 这时候还去请求就是"每次都解一遍永远解不出更好的东西"，白烧 CPU 还掉帧。
        if (covered != null && patch != null && covers(covered, src) && patchSample >= 0.99f) return
        if (detailPending) return
        detailPending = true
        val gen = ++detailGen
        // 补丁只要"够这一档倍率的屏幕密度 + 12% 余量"就够，不再一律按原图 1:1 要。
        // 旧口径 1:1 在 1.4× 时等于 1.9 倍超采样、面积 3.6 倍的活：一块 3907×4320 的区域
        // 要解 1690 万像素、再合成 810 万像素（实测 1.1~1.3 秒），屏幕上真正用到的只有
        // 1680×2520。这就是"放大后滑动，补丁半天上不来、只能看被拉伸的底图"。
        // 按屏幕密度要之后，同一块只剩 1/2 到 1/3 的像素，BitmapRegionDecoder 还能顺带
        // 跳到 inSampleSize=2，解码本身再省 3/4；多出来的那点柔由落屏时的双线性吃掉。
        val covering = (kView).coerceIn(0.34f, 1f)
        pendingSample = covering
        val dstW = (src.width() * covering).roundToInt().coerceAtLeast(64)
        val dstH = (src.height() * covering).roundToInt().coerceAtLeast(64)
        host?.requestDetail(this, src, dstW, dstH, scale)
        // 350ms 不是"等它回来"，是失败兜底：真回来了 applyDetail/onDetailFailed 会立刻解锁。
        // 原来 1200ms 意味着一次请求超时后要干等 1.2 秒才允许重试，平移时就是"糊着不动"。
        postDelayed({
            if (gen == detailGen) detailPending = false
        }, 4000L)
    }

    private fun visibleSourceRect(): Rect? {
        if (imgW <= 0f || imgH <= 0f) return null
        val k = fitW * scale / imgW
        if (k <= 0f) return null
        val left = (0 - centerX - ox) / k + imgW / 2f
        val top = (0 - centerY - oy) / k + imgH / 2f
        val right = (vpW - centerX - ox) / k + imgW / 2f
        val bottom = (vpH - centerY - oy) / k + imgH / 2f
        return padRect(
            (left + right) / 2f, (top + bottom) / 2f,
            right - left, bottom - top,
            0.10f, 380f / k, 5_500_000L
        )
    }

    /**
     * 把"要看到的那一块"加上余量，再按像素预算和长边上限夹一次。
     *
     * 预取和放大时真正发出的请求**共用这一个函数**，所以两块框逐像素一致：
     * `covers(旧补丁, 新要的框)` 一次就能过，放大那一刻不需要再解一块。
     */
    private fun padRect(cxs: Float, cys: Float, vw: Float, vh: Float,
                        padFrac: Float, minMarginPx: Float, budgetPx: Long): Rect? {
        var padX = max(vw * padFrac, minMarginPx)
        var padY = max(vh * padFrac, minMarginPx)
        var bw = vw + 2f * padX
        var bh = vh + 2f * padY
        if (budgetPx > 0) {
            val area = bw.toDouble() * bh
            if (area > budgetPx) {
                val t = kotlin.math.sqrt(budgetPx / area).toFloat()
                bw *= t
                bh *= t
            }
        }
        // 长边上限（外层按屏幕 1.24 倍算，夹到 2176..3674）：超了这里先夹，
        // 否则解码侧会按 cap 缩一次，回来的采样密度就不是 1.0 了。
        val cap = host?.detailMaxEdge() ?: 0
        if (cap > 0) {
            val lg = max(bw, bh)
            if (lg > cap) {
                val t = cap / lg
                bw *= t
                bh *= t
            }
        }
        val w = min(bw, imgW)
        val h = min(bh, imgH)
        val l = (cxs - w / 2f).toInt().coerceIn(0, (imgW.toInt() - 1).coerceAtLeast(0))
        val t2 = (cys - h / 2f).toInt().coerceIn(0, (imgH.toInt() - 1).coerceAtLeast(0))
        val r = Rect(l, t2, (l + w.toInt()).coerceAtMost(imgW.toInt()), (t2 + h.toInt()).coerceAtMost(imgH.toInt()))
        if (r.width() < 8 || r.height() < 8) return null
        return r
    }

    /**
     * 打开时预取的矩形 = **放大到 1:1 时真正会要的那一块**（同一套余量/预算/上限）。
     */
    private fun prefetchRect(): Rect? {
        if (imgW <= 0f || imgH <= 0f || vpW == 0 || vpH == 0 || fitW <= 0f) return null
        val k = fitW * scale / imgW
        if (k <= 0f) return null
        val cxs = (vpW / 2f - centerX - ox) / k + imgW / 2f
        val cys = (vpH / 2f - centerY - oy) / k + imgH / 2f
        return padRect(cxs, cys, vpW.toFloat(), vpH.toFloat(), 0.10f, 380f, 5_500_000L)
    }

    /**
     * 打开即预取：把"中心那一屏的 1:1"先解出来备着。返回 true 表示这次发出了请求。
     *
     * 只在当前页开一次：解一块 1983×2973 要 200ms+，邻居页也解就是"滑一下三页一起烧"。
     */
    private fun maybePrefetchDetail(): Boolean {
        if (!prefetchWanted) return false
        val b = bitmap ?: return false
        val info = imageInfo ?: return false
        if (b.width >= info.width) { prefetchWanted = false; return false }
        if (imgW <= vpW + 8f) { prefetchWanted = false; return false }
        if (host?.isCurrentPage(this) != true) { prefetchWanted = false; return false }
        val now = SystemClock.uptimeMillis()
        if (now < prefetchAtMs) {
            // 还在等首帧稳住：到点了再来一次
            removeCallbacks(detailTick)
            postDelayed(detailTick, (prefetchAtMs - now).coerceAtLeast(16L))
            return false
        }
        if (zoomAnim != null || settleActive) {
            postDelayed(detailTick, 120L)
            return false
        }
        // 预取倍率 = 1:1（屏幕上 1 个原图像素 = 1 个屏幕像素），再留 18% 余量
        val r = prefetchRect()
        if (r == null) return false
        val curSrc = patchSrc
        if (patch != null && curSrc != null && patchSample >= 0.99f && covers(curSrc, r)) {
            prefetchWanted = false
            return false
        }
        if (detailPending) {
            postDelayed(detailTick, 120L)
            return false
        }
        prefetchWanted = false          // 只发一次；失败就走正常放大时的补丁逻辑
        detailPending = true
        val gen = ++detailGen
        pendingSample = 1f
        host?.requestDetail(this, r, r.width(), r.height(), scale)
        postDelayed({ if (gen == detailGen) detailPending = false }, 6000L)
        return true
    }

    /** 外层在对"当前页"打开/落页时调一次：先把 1:1 那块解出来备着。 */
    fun prefetchDetailOnce() {
        prefetchWanted = true
        prefetchAtMs = SystemClock.uptimeMillis() + 260L
        askDetailSoon()
    }

    private fun covers(a: Rect, b: Rect): Boolean {
        val overlapW = min(a.right, b.right) - max(a.left, b.left)
        val overlapH = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (overlapW <= 0 || overlapH <= 0) return false
        val area = overlapW.toFloat() * overlapH
        return area >= b.width().toFloat() * b.height() * 0.95f
    }

    private fun clearPatch() {
        patch?.takeIf { !it.isRecycled }?.recycle()
        patch = null
        patchSrc = null
        patchSample = 1f
        patchFadeMs = 0
        invalidate()
    }

    /**
     * 由外层解好一块原图后交回来。
     *
     * [sample] 是这块补丁**真实的采样密度**（外层按屏幕长边夹过之后的值）：
     * 以前这里写死 1.0，一块 0.69 采样的补丁被当成"已经 1:1"，`patchSample >= 0.99` 就把
     * 后面所有细化请求全挡掉了 —— 双击 2.67× 解一块 0.69 补丁，再捏到最大，补丁永远不换，
     * 屏幕上是 0.69 采样被放大 4 倍。这就是"放大到最大根本不清晰"的主因。
     */
    fun applyDetail(bmp: Bitmap, src: Rect, atScale: Float, sample: Float = 1f) {
        detailPending = false
        val current = bitmap ?: return
        // 以前"倍率差 >50% 就丢"：捏合过程中解出来的补丁基本都会被丢掉，
        // 于是整个过程露底图。补丁是按原图坐标挂着的，落点每帧重算，
        // 倍率变了只会略微欠采样 —— 收下永远比丢掉强，欠的部分下一次请求再补。
        if (current.width >= (imageInfo?.width ?: Int.MAX_VALUE)) {
            bmp.recycle()
            return
        }
        patch?.takeIf { !it.isRecycled && it !== bmp }?.recycle()
        val wasEmpty = patch == null
        // 补丁必须"归一"成一张全新的标准位图再上屏。
        // BitmapRegionDecoder 直出的那块（尤其是 1:1 直通返回的那块）在 GPU 上
        // 和底图走的是两条采样/色彩路径：同一处像素差 30 多级亮度，1:1 视图里
        // 补丁边界就是一块明显更亮的矩形。重画到一张同规格的新位图上，
        // 两者才真正同色（代价是一次 5.5MP 拷贝，只在补丁到达时发生）。
        // HDR 档补丁是 F16 线性扩展色域：必须保持 F16 + 自己的色彩空间重画，
        // 落到 ARGB_8888 会把 >1.0 的高光直接裁掉（1:1 时补丁比底图暗一截）。
        val nr = runCatching {
            val isF16 = bmp.config == Bitmap.Config.RGBA_F16
            val n = Bitmap.createBitmap(bmp.width.coerceAtLeast(1), bmp.height.coerceAtLeast(1),
                if (isF16) Bitmap.Config.RGBA_F16 else Bitmap.Config.ARGB_8888, true,
                bmp.colorSpace ?: android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
            Canvas(n).drawBitmap(bmp, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
            // HDR 增益图补丁：归一化重画后要把 Gainmap 一起带过去，否则平台合成的 HDR 补丁被折回 SDR
            runCatching { if (com.heifviewer.AppleHdrGpu.copyGainmap(bmp, n)) Unit }
            n
        }.getOrNull()
        patch = nr ?: bmp
        android.util.Log.d("JpegPhase", "detail apply srcGm=${runCatching { bmp.gainmap != null }.getOrDefault(false)} cfg=${bmp.config} cs=${bmp.colorSpace?.name} nGm=${runCatching { nr?.gainmap != null }.getOrDefault(false)} ${bmp.width}x${bmp.height}")
        if (nr != null && nr !== bmp) bmp.recycle()
        patchSrc = src
        patchScale = atScale
        // [sample] 只是外层按 cap 夹过的比例；请求时还乘过"够不够屏幕"的 [pendingSample]，
        // 两者相乘才是这块补丁真正的采样密度。少了这一步，按屏幕密度要来的补丁会被当成
        // 1:1，之后无论怎么放大都不再细化。
        patchSample = (sample * pendingSample).coerceIn(0.1f, 1f)
        // 只在"从没有补丁 → 有补丁"时淡入。已经在补丁上再换一块（更清楚的一块）
        // 硬切才对：两张都清楚，交叉淡化只会出现重影。
        if (wasEmpty) {
            patchFadeStart = SystemClock.uptimeMillis()
            patchFadeMs = 110
        }
        invalidate()
        // 这块可能还盖不住当前视口（倍率刚拉开），90ms 后再评估一次要不要更大的
        askDetailSoon()
    }

    /**
     * 换 HDR/SDR 模式时调用：旧模式的补丁（HDR 档带 Gainmap，或 F16）不能在另一档上继续显示，
     * 同时把本地请求代号 +1、解锁 detailPending，让新模式的补丁请求立刻能发出去。
     */
    fun resetDetailState() {
        detailGen++
        detailPending = false
        prefetchWanted = false
        clearPatch()
        askDetailSoon()
    }

    /** 这一页不是当前页了：把 1:1 补丁还掉。一块 F16 补丁 50MB+，三页同时挂着很容易 OOM。 */
    fun releaseIdlePatch() {
        if (patchSample >= 0.9f) clearPatch()
    }

    fun onDetailFailed() {
        detailPending = false
    }

    /** 手势还在动时只补一次就够；停手后 askDetailSoon 会再来一次 */
    fun isDetailPending(): Boolean = detailPending
}
