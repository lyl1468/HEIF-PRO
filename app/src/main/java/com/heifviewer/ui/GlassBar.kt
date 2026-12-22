package com.heifviewer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.LinearGradient
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import kotlin.math.roundToInt

/**
 * 顶部标题栏的毛玻璃材料（重写版）。
 *
 * ## iOS 的导航栏材料其实是"三层"，这里照同一套拆：
 *
 * ```
 * 1. 背板：把网格被自己压住的那一条，按原分辨率做一次真高斯模糊
 * 2. 染色：一层几乎中性的薄色（浅色偏白、深色偏黑），把照片细节压成色场，但仍留色相
 * 3. 收边：下沿一条 1px 发丝线，给玻璃一个"有厚度"的边
 * ```
 *
 * ## 上一版为什么看着像白雾
 *
 * 1. **模糊过头**：抓拍缩到 0.30、盒式半径 6（换到屏幕上约 20px），三次叠完的扩散
 *    接近 iOS 的一倍半 —— 照片只剩两团色块，放回去再拉大 3.3 倍，边缘还是软的，
 *    于是整条像一层奶白色的雾；
 * 2. **在像素里调色**：先去饱和 60%、再往 #F2F7 提 50%，颜色在离屏阶段就被吃掉一半，
 *    玻璃看不见照片的色相，只剩灰；
 * 3. **没有边**：下沿是一条硬切，没有发丝线，玻璃和内容"糊在一起"；
 * 4. **顶上多压一层黑**：状态栏那 46dp 又叠 7% 黑，浅色下直接看出一条横向色带。
 *
 * 这一版的做法：
 * - **31+ 走 GPU**：把网格那一条录进 RenderNode，挂 `RenderEffect` 高斯模糊，
 *   直接合成到屏幕 —— 原分辨率、无降采样、无放大、每帧几乎零 CPU；
 * - **<31 兜底**：CPU 抓拍 + 盒式模糊，只做到"能看"，参数比旧版更收敛；
 * - **染色放在最外层**：模糊产物保持原色（不再去饱和），色调只用一层薄色叠上去，
 *   和 iOS 一样"先糊、后染"，颜色不会被两次加工吃掉；
 * - **收边**：下沿 1px 发丝线，深浅主题各一档；
 * - 顶部那条压黑删掉：状态栏区域和标题栏是同一块材料，不该有第二种颜色。
 */
open class GlassBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    companion object {
        /** GPU 模糊强度（dp）。iOS 导航栏材料是"字看不清、色块还认得出" */
        const val BLUR_DP = 6.0f

        /** 模糊之后的提饱和 —— iOS 材质的签名动作，不提就成了一层灰纱 */
        const val SAT_DARK = 1.65f
        const val SAT_LIGHT = 1.45f

        /** 染色：深色偏冷的黑、浅色偏冷的白 */
        val TINT_DARK = 0xA40C0C10.toInt()
        val TINT_LIGHT = 0x9CFBFBFC.toInt()

        /** CPU 兜底：抓拍缩放与盒式半径（缩放后像素） */
        const val CPU_SCALE = 0.34f
        const val CPU_RADIUS = 5

        /** 重录的最小间隔：120Hz 下最多一帧录一次，避免同帧录两遍 */
        const val MIN_MS = 8L
        /** 被限流那一帧的补偿延时 */
        const val RETRY_MS = 4L
        /**
         * API<31 走 CPU 抓背板时，全进程最少间隔多久才允许下一颗玻璃再抓一次。
         * 以前每颗玻璃各自为政，翻页停稳那一帧 5~6 颗同时抓，主线程瞬间多花 4ms+；
         * 共享节流后一帧最多抓一颗，几帧内补齐，把尖峰摊平。
         */
        const val CPU_RECORD_MS = 4L

        /** 全进程最近一次 CPU 抓背板的时间（只在主线程访问） */
        private var cpuRecordAt: Long = 0L
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    /** 背后那层：被标题栏压住的网格 */
    private var behind: View? = null

    /**
     * 背板帧签名。网格有 `behindSignature()` 自己算；查看器压住的是一张照片，
     * 没有"滚动位置"这种东西，就由照片层注入一个绘制序号。
     */
    var signatureProvider: (() -> Long)? = null

    /**
     * API<31 走 CPU 抓背板时的快速通道：返回非空 = 本控件背后此刻是纯色（查看器上下留白），
     * 直接用这个颜色铺玻璃，不再把整棵照片层用软件 Canvas 重画一遍。返回 null 才走真抓拍。
     */
    var flatBackdropColor: ((View) -> Int?)? = null

    private var frameSig = Long.MIN_VALUE
    private var lastRecordAt = 0L
    /** GPU 路径一旦抛异常就永久退回 CPU，不再每帧试一遍 */
    private var gpuDead = false

    // ---- GPU 记录节点（31+ 才有；只在这条路径上用得到）----
    private val gpu: GlassGpu? =
        if (Build.VERSION.SDK_INT >= 31) runCatching { GlassGpu() }.getOrNull() else null

    // ---- CPU 兜底缓冲（尺寸随标题栏变化才重建）----
    private var strip: Bitmap? = null
    private var glass: Bitmap? = null
    private var bufA: IntArray? = null
    private var bufB: IntArray? = null
    private var stripW = 0
    private var stripH = 0
    /** 软件画布跟随 strip 复用，避免每帧 new Canvas */
    private var softCanvas: Canvas? = null

    private val blitPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val tintPaint = Paint()
    private val hairPaint = Paint()
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dst = android.graphics.RectF()
    /** 圆角裁切用的临时路径与矩形（每帧复用，不新分配） */
    private val clipPath = Path()
    private val clipRect = android.graphics.RectF()

    init {
        setWillNotDraw(false)
    }

    // ------------------------------------------------------------------ 对外

    /** 告诉标题栏：你背后是谁。之后它每一帧自己去抓那一条。 */
    fun attach(view: View) {
        behind = view
        invalidateFrost()
    }

    /** 网格重绘时调它：标题栏不会自己变脏，得跟着一起重画 */
    fun onBehindRedrawn() {
        invalidateFrost()
    }

    /**
     * 圆角（px），0 = 原来的通栏矩形。
     *
     * 顶栏是贴着屏幕边的一条，不需要圆角；底部那颗胶囊是浮在照片上的独立材料，
     * 必须自己收成一个圆角矩形，否则"玻璃"的四个直角会露出来。
     * 圆角不为 0 时，下沿发丝线换成整圈细描边 —— 胶囊四面都是边。
     */
    var cornerRadius = 0f
        set(v) {
            if (field == v) return
            field = v
            invalidateFrost()
        }

    /**
     * 往下化开：贴着屏幕顶的那一侧是满的，越往下越淡，到底边完全消失。
     *
     * iOS 图库顶栏就是这种"没有下沿"的收口 —— 照片从玻璃里渐渐透出来，而不是被一条
     * 横杠切开。打开之后既不再画下沿发丝线（有边就成了横幅），也按同一条衰减曲线
     * 由浅到深地擦除材质，深浅两种主题共用这一套，不各配一版。
     */
    var fadeBottom = false
        set(v) {
            if (field == v) return
            field = v
            fadeShaderH = 0
            invalidateFrost()
        }

    /** 从条高的百分之几开始衰减（0 = 一进来就淡，1 = 完全不淡） */
    var fadeStart = 0.52f

    /** 编辑页等固定深色场景用：染色/发丝边不跟随浅色主题，始终是深色玻璃 */
    var forceDarkMaterial = false
        set(v) {
            if (field == v) return
            field = v
            refreshTheme()
        }

    /**
     * 覆盖模糊后背板的饱和度提升。编辑页浮在彩色照片上的小按钮关掉默认的 1.65× 提饱和，
     * 避免衬底被照片染成绿/蓝/黄等异常色块，只保留中性灰阶的柔和磨砂。
     */
    var saturationOverride: Float? = null

    /** 这一颗玻璃自己的染色（null = 用全站/主题配方）；用于强调主操作按钮 */
    var tintOverride: Int? = null
        set(v) {
            if (field == v) return
            field = v
            refreshTheme()
        }

    /** 是否画外圈发丝边；自绘进度环的圆钮关闭它，避免出现双层描边 */
    var showHairline = true
        set(v) {
            if (field == v) return
            field = v
            invalidateFrost()
        }

    /** 主题就地切换：材料配方换了一档，下一帧按新色调重染 */
    open fun refreshTheme() {
        tintPaint.color = barTint()
        hairPaint.color = hairColor()
        invalidateFrost()
    }

    private fun invalidateFrost() {
        frameSig = Long.MIN_VALUE
        invalidate()
    }

    // ------------------------------------------------------------------ 生命周期

    /**
     * 兜底：网格有些重绘走 `postInvalidateOnAnimation`（不经过 `invalidate()`），
     * 每帧比一次指纹，变了就自己脏一帧。代价是一次 Long 比较。
     */
    private val frameWatch = android.view.ViewTreeObserver.OnPreDrawListener {
        val v = behind
        if (v != null && v.visibility == View.VISIBLE && behindSignature(v) != frameSig) invalidate()
        true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(frameWatch)
        refreshTheme()
    }

    override fun onDetachedFromWindow() {
        runCatching { viewTreeObserver.removeOnPreDrawListener(frameWatch) }
        release()
        super.onDetachedFromWindow()
    }

    private fun release() {
        strip?.takeIf { !it.isRecycled }?.recycle()
        glass?.takeIf { !it.isRecycled }?.recycle()
        strip = null
        glass = null
        softCanvas = null
        bufA = null
        bufB = null
        stripW = 0
        stripH = 0
        gpu?.release()
        frameSig = Long.MIN_VALUE
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidateFrost()
    }

    // ------------------------------------------------------------------ 绘制

    override fun onDraw(c: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val round = cornerRadius
        if (round > 0f) {
            clipPath.reset()
            clipRect.set(0f, 0f, w.toFloat(), h.toFloat())
            clipPath.addRoundRect(clipRect, round, round, Path.Direction.CW)
            c.save()
            c.clipPath(clipPath)
        }

        // 淡出要作用在"整块材质"上（模糊 + 染色 + 边），所以先开一层离屏，画完再按梯度擦掉。
        // 子 View（按钮）是在 dispatchDraw 里画的，不进这层，不会被擦。
        val layer = fadeBottom
        if (layer) c.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), null)

        drawGlass(c, w, h)

        if (layer) {
            drawFadeOut(c, w, h)
            c.restore()
        }
        if (round > 0f) c.restore()
    }

    private fun drawGlass(c: Canvas, w: Int, h: Int) {
        val v = behind
        if (v == null || v.visibility != View.VISIBLE) {
            // 背后没有东西可透（还没选文件夹、或网格被隐藏）：一层主题兜底色
            c.drawColor(Theme.palette.barFallback)
            drawMaterial(c, w, h)
            return
        }

        val sig = behindSignature(v)
        if (sig != frameSig) {
            val now = SystemClock.uptimeMillis()
            if (now - lastRecordAt >= MIN_MS && recordBackdrop(v, w, h, c.isHardwareAccelerated)) {
                lastRecordAt = now
                frameSig = sig
            } else {
                // 这一帧先用上一张玻璃顶着；指纹还是旧的，稍后自己再要一帧补上，
                // 否则标题栏会一直把自己拉脏，白烧一个死循环
                postInvalidateDelayed(RETRY_MS)
            }
        }

        composite(c, w, h, c.isHardwareAccelerated)
        drawMaterial(c, w, h)
    }

    // ---- 往下淡出的梯度（按高度缓存，尺寸没变就不重造）----
    private var fadePaint: Paint? = null
    private var fadeShaderH = 0

    /**
     * 把已经画好的材质一路擦到透明：梯度本身当橡皮擦（DST_OUT），
     * 顶部 alpha 0（原样留着），底部 alpha 255（擦干净）。
     *
     * 停靠点用 0/0.33/0.66/1 的四档 alpha 近似一条"先慢后快"的曲线：
     * 上半段几乎不动，下半段一口气化没，像 iOS 那样不让人看见一条硬边。
     */
    private fun drawFadeOut(c: Canvas, w: Int, h: Int) {
        if (h <= 0) return
        val p = fadePaint ?: Paint().also { fadePaint = it }
        if (fadeShaderH != h) {
            val y0 = h * fadeStart.coerceIn(0f, 0.95f)
            p.shader = LinearGradient(
                0f, y0, 0f, h.toFloat(),
                intArrayOf(0x00000000, 0x30000000, 0x99000000.toInt(), 0xFF000000.toInt()),
                floatArrayOf(0f, 0.33f, 0.66f, 1f),
                Shader.TileMode.CLAMP
            )
            p.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
            fadeShaderH = h
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
    }

    /**
     * 玻璃本体：GPU 直接合成节点，CPU 把模糊位图放大贴回屏幕。
     *
     * 注意：`drawRenderNode` 只在硬件画布上支持。面板取背景（[Frost.capture]）是把整棵
     * 树画进一张 `Canvas(Bitmap)`，那是软件画布；在它上面画节点会直接抛
     * `IllegalArgumentException: Software rendering doesn't support drawRenderNode`。
     * 所以这里必须先判 `isHardwareAccelerated()`，软件画布退回位图；画节点失败也
     * 永久标记死亡，不再每帧重试。
     */
    private fun composite(c: Canvas, w: Int, h: Int, hw: Boolean) {
        val g = gpu
        if (g != null && !gpuDead && g.hasContent() && hw) {
            val ok = runCatching { g.draw(c) }.isSuccess
            if (ok) return
            gpuDead = true
        }
        val bmp = glass
        if (bmp != null && !bmp.isRecycled) {
            dst.set(0f, 0f, w.toFloat(), h.toFloat())
            c.drawBitmap(bmp, null, dst, blitPaint)
        }
    }

    /**
     * 染色 + 收边。
     *
     * 染色是一层几乎中性的薄色：浅色是偏白的纱（不是纯白，留一点灰免得和页面同白），
     * 深色是偏冷的黑。**只染一遍**，模糊产物保持原色，色相才留得住。
     */
    private fun drawMaterial(c: Canvas, w: Int, h: Int) {
        // 往下化开的那条不染色：模糊本身就够，再压一层白/黑就成了一块奶白或一块黑纱，
        // 照片的色相全被吃掉（参考图里标题底下还能认出是什么东西，就是因为没有这层色）
        if (!fadeBottom) {
            tintPaint.color = barTint()
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), tintPaint)
        }

        // 下沿发丝线：玻璃的"厚度"。1px 在 420dpi 上只有 0.38dp，
        // 所以按密度给到 0.6dp 起，太细在滚动的照片上根本看不见
        if (fadeBottom || !showHairline) return   // 往下化开 / 自绘环的按钮不画发丝边

        val t = dp(0.6f).coerceAtLeast(1f)
        hairPaint.color = hairColor()
        val round = cornerRadius
        if (round > 0f) {
            // 胶囊：下沿那条线换成整圈细边，向内收半个线宽，避免被裁掉半条
            rimPaint.color = hairColor()
            rimPaint.strokeWidth = t
            val inset = t / 2f
            clipRect.set(inset, inset, w.toFloat() - inset, h.toFloat() - inset)
            dst.set(clipRect)
            c.drawRoundRect(dst, round - inset, round - inset, rimPaint)
        } else {
            c.drawRect(0f, h - t, w.toFloat(), h.toFloat(), hairPaint)
        }
    }

    /**
     * 染色层。默认是那层薄纱（浅色偏白、深色偏黑），子类可以换成自己的配方 ——
     * 底部那颗切换胶囊要的是 App Store 底栏那种"近白 / 近黑"的实感，
     * 不是压在照片上的一层雾，所以它把这里盖掉了。
     */
    open fun barTint(): Int =
        tintOverride ?: if (forceDarkMaterial || Theme.isDark) TINT_DARK else TINT_LIGHT

    /** 下沿发丝线：iOS 那一条分隔线，是对比出来的（不是主题里那条更淡的通用细线） */
    private fun hairColor(): Int =
        if (forceDarkMaterial || Theme.isDark) 0x26FFFFFF else 0x33000000

    private fun behindSignature(v: View): Long =
        (v as? GalleryGridView)?.behindSignature() ?: signatureProvider?.invoke() ?: 0L

    // ------------------------------------------------------------------ 背板

    /**
     * 录/抓一帧背板。两条路径共用同一个"取样口径"：只取被自己压住的那一条。
     *
     * @return 是否拿到了可用的新背板（false 时保持旧帧，由下一帧补）
     */
    private fun recordBackdrop(v: View, w: Int, h: Int, hw: Boolean): Boolean {
        // 背板相对本控件左上角的偏移。用窗口绝对坐标算：顶栏/底栏和网格是同一父级下的兄弟，
        // 但查看器里的药丸挂在被 translation 挪过的浮层里（状态栏避让），按 left/top 减会差一截。
        val a = IntArray(2)
        val b = IntArray(2)
        getLocationInWindow(a)
        v.getLocationInWindow(b)
        val dx = (b[0] - a[0]).toFloat()
        val dy = (b[1] - a[1]).toFloat()

        val g = gpu
        if (g != null && !gpuDead && hw) {
            val sat = saturationOverride ?: if (Theme.isDark) SAT_DARK else SAT_LIGHT
            g.prepare(w, h, dp(BLUR_DP), sat)
            if (g.record(dx, dy, v)) return true
            gpuDead = true
        }
        val flat = flatBackdropColor?.invoke(this)
        if (flat != null) {
            if (!ensureBuffers(w, h)) return false
            glass?.eraseColor(flat)
            return true
        }
        val now = SystemClock.uptimeMillis()
        if (now - cpuRecordAt < CPU_RECORD_MS) return false
        val ok = recordCpu(v, w, h, dx, dy)
        if (ok) cpuRecordAt = now
        return ok
    }

    // ------------------------------------------------------------------ CPU 兜底

    private fun recordCpu(v: View, w: Int, h: Int, dx: Float, dy: Float): Boolean {
        if (!ensureBuffers(w, h)) return false
        val s = strip ?: return false
        val out = glass ?: return false

        val sc = softCanvas ?: Canvas(s).also { softCanvas = it }
        sc.drawColor(0, PorterDuff.Mode.CLEAR)
        sc.scale(CPU_SCALE, CPU_SCALE)
        sc.save()
        sc.translate(dx, dy)
        sc.clipRect(-dx, -dy, w - dx, h - dy)
        runCatching { v.draw(sc) }
        sc.restore()

        val a = bufA ?: return false
        val b = bufB ?: return false
        s.getPixels(a, 0, stripW, 0, 0, stripW, stripH)

        // 纯色背板（查看器上下留白、相册空白区）不用跑 6 遍模糊：直接铺满同一个像素。
        // 这一步把查看器翻页时绝大多数玻璃的 CPU 模糊开销直接降到接近 0。
        val n = stripW * stripH
        val first = a[0]
        var uniform = true
        var i = 1
        while (i < n) {
            if (a[i] != first) {
                uniform = false
                break
            }
            i++
        }
        if (uniform) {
            out.eraseColor(first)
            return true
        }

        blur(a, b, stripW, stripH, CPU_RADIUS)
        out.setPixels(a, 0, stripW, 0, 0, stripW, stripH)
        return true
    }

    /** 尺寸变了才重新建缓冲；建好了就用到底 */
    private fun ensureBuffers(w: Int, h: Int): Boolean {
        val nw = (w * CPU_SCALE).roundToInt().coerceAtLeast(2) + 1
        val nh = (h * CPU_SCALE).roundToInt().coerceAtLeast(2) + 1
        if (strip != null && !strip!!.isRecycled && stripW == nw && stripH == nh &&
            glass != null && !glass!!.isRecycled
        ) return true

        strip?.takeIf { !it.isRecycled }?.recycle()
        glass?.takeIf { !it.isRecycled }?.recycle()
        stripW = nw
        stripH = nh
        val s = runCatching { Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888) }.getOrNull()
            ?: return false
        val g = runCatching { Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888) }.getOrNull()
        if (g == null) {
            s.recycle()
            return false
        }
        strip = s
        glass = g
        softCanvas = null
        bufA = IntArray(nw * nh)
        bufB = IntArray(nw * nh)
        return true
    }

    /** 三次盒式模糊，逼近高斯（滑动窗口，代价与半径无关） */
    private fun blur(a: IntArray, b: IntArray, w: Int, h: Int, radius: Int) {
        if (w < 2 || h < 2) return
        val r = if (radius < 1) 1 else radius
        var n = 0
        while (n < 3) {
            pass(a, b, w, h, r, horizontal = true)
            pass(b, a, w, h, r, horizontal = false)
            n++
        }
    }

    /**
     * 单方向盒式模糊：滑动窗口求和，复杂度与半径无关。
     *
     * 这是 Android 11 及以下查看器/相册滚动时最热的函数（之前占主线程约 1/3 CPU），
     * 所以这里刻意不写 `coerceIn`、`/`、`..`：所有边界都用比较代替，除法换成
     * 16 位定点倒数乘法，避免 debug 包里每次像素都走 Kotlin 函数调用和整数除法。
     */
    private fun pass(src: IntArray, dstArr: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val len = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val step = if (horizontal) 1 else w
        val lineStep = if (horizontal) w else 1
        val win = 2 * r + 1
        // sum <= 255 * win，乘完约 255 << 16，不会溢出 Int
        val inv = (65536 + win / 2) / win
        val last = len - 1
        var y = 0
        while (y < lines) {
            val base = y * lineStep
            var al = 0
            var rr = 0
            var gg = 0
            var bb = 0
            var i = -r
            while (i <= r) {
                val idx = if (i < 0) 0 else if (i > last) last else i
                val p = src[base + idx * step]
                al += (p ushr 24) and 0xFF
                rr += (p shr 16) and 0xFF
                gg += (p shr 8) and 0xFF
                bb += p and 0xFF
                i++
            }
            i = 0
            while (i < len) {
                val a = (al * inv) ushr 16
                val rd = (rr * inv) ushr 16
                val g = (gg * inv) ushr 16
                val b = (bb * inv) ushr 16
                dstArr[base + i * step] = (a shl 24) or (rd shl 16) or (g shl 8) or b

                val oi = i - r
                val outIdx = if (oi < 0) 0 else oi
                val ni = i + r + 1
                val inIdx = if (ni > last) last else ni
                val out = src[base + outIdx * step]
                val inn = src[base + inIdx * step]
                al += ((inn ushr 24) and 0xFF) - ((out ushr 24) and 0xFF)
                rr += ((inn shr 16) and 0xFF) - ((out shr 16) and 0xFF)
                gg += ((inn shr 8) and 0xFF) - ((out shr 8) and 0xFF)
                bb += (inn and 0xFF) - (out and 0xFF)
                i++
            }
            y++
        }
    }
}

/**
 * GPU 背板：把网格那一条录进 [RenderNode]，挂一层 `RenderEffect` 高斯模糊。
 *
 * 为什么值得单独走这条路：
 * - 原分辨率模糊，没有"缩小 → 糊 → 放大"的方块感和二次取样损失；
 * - 模糊在 GPU 上做，CPU 每帧只多一次录制（且录制被裁剪到标题栏那一条，
 *   网格里滚出这一条的格子会被光栅化阶段剔掉）；
 * - 半径可以给到位，不必为了性能把半径压到"看不出是玻璃"。
 */
private class GlassGpu {

    private val node = RenderNode("glassBar")
    private var nodeW = 0
    private var nodeH = 0
    private var sigma = -1f
    private var sat = -1f
    private var content = false

    fun hasContent(): Boolean = content

    fun prepare(w: Int, h: Int, sigmaPx: Float, saturation: Float) {
        if (nodeW != w || nodeH != h) {
            node.setPosition(0, 0, w, h)
            nodeW = w
            nodeH = h
        }
        if (sigma != sigmaPx || sat != saturation) {
            val blur = RenderEffect.createBlurEffect(sigmaPx, sigmaPx, Shader.TileMode.CLAMP)
            // 模糊之后再把颜色"提一手"：iOS 材质的饱和度是往上推的，
            // 少了这一步，同样的模糊看起来就只是一层灰纱
            val boost = runCatching {
                RenderEffect.createColorFilterEffect(
                    ColorMatrixColorFilter(saturationMatrix(saturation)), blur
                )
            }.getOrNull()
            node.setRenderEffect(boost ?: blur)
            sigma = sigmaPx
            sat = saturation
        }
    }

    private fun saturationMatrix(s: Float): ColorMatrix {
        val lr = 0.2126f
        val lg = 0.7152f
        val lb = 0.0722f
        val m = ColorMatrix()
        m.setSaturation(s)
        // setSaturation 用的权重和 Rec.709 略有差别，这里按 Rec.709 收紧一点更接近 iOS
        val k = 1f - s
        m.set(floatArrayOf(
            lr * k + s, lg * k, lb * k, 0f, 0f,
            lr * k, lg * k + s, lb * k, 0f, 0f,
            lr * k, lg * k, lb * k + s, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        ))
        return m
    }

    /**
     * 录制。[dx]/[dy] 是被录视图相对本控件左上角的偏移，
     * 录完之后节点内容就正好是"标题栏这一条背后"。
     *
     * 任何异常（不支持的绘制指令、录制被系统打断）都返回 false，
     * 由调用方永久退回 CPU 路径。
     */
    fun record(dx: Float, dy: Float, view: View): Boolean {
        if (nodeW <= 0 || nodeH <= 0) return false
        var recording = false
        return try {
            val canvas = node.beginRecording(nodeW, nodeH)
            recording = true
            canvas.save()
            canvas.translate(dx, dy)
            canvas.clipRect(-dx, -dy, nodeW - dx, nodeH - dy)
            view.draw(canvas)
            canvas.restore()
            content = true
            true
        } catch (t: Throwable) {
            content = false
            false
        } finally {
            if (recording) runCatching { node.endRecording() }
        }
    }

    fun draw(c: Canvas) {
        if (!content) return
        c.drawRenderNode(node)
    }

    fun release() {
        content = false
        runCatching { node.discardDisplayList() }
    }
}
