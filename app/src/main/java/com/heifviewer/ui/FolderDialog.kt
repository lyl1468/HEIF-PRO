package com.heifviewer.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import com.heifviewer.R
import android.view.WindowInsetsController
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.min

/**
 * 文件夹信息卡。
 *
 * 之前是系统 AlertDialog —— 在这个整屏纯黑的相册里就是一块白补丁，圆角、按钮、
 * 分割线全是另一套语言。这里整块自绘，按 iOS UIAlertController 的骨架来：
 *
 *   图标 → 标题 → 路径 → 计数 → [细分隔线] → 三行动作
 *
 *   "重新载入" / "选择文件夹" / "取消"
 *
 * 按钮不铺底色（iOS 的 alert 按钮一直是透明底 + 彩色字），只用字重和灰度分层：
 * 取消是灰，两件正事是白（重新载入用 medium 当主操作），
 * 不会像 Material 那样在整片黑里插一块亮白的实心块。
 *
 * 进场：从中心下方 10dp、0.92 倍放大浮起；出场 220ms 收回。
 */
class FolderDialog(
    context: Context,
    private val label: String,
    private val count: Int,
    private val backdrop: Bitmap?,
    private val onReload: () -> Unit,
    private val onPick: () -> Unit
) : Dialog(context, android.R.style.Theme_Translucent_NoTitleBar) {

    private val sheet = SheetView(context, label, count, backdrop)

    /** 卡收掉之后回调（宿主用来丢掉自己那份引用，免得扫完去操作一张已经不在的卡） */
    var onClosed: (() -> Unit)? = null

    /** 重扫已经跑完：把卡收掉（重扫期间按钮显示"载入中…"） */
    fun finishReload() {
        sheet.setBusy(false)
        sheet.exit { dismiss() }
    }

    init {
        sheet.onReload = {
            sheet.setBusy(true)
            onReload()
        }
        sheet.onPick = {
            sheet.exit {
                dismiss()
                onPick()
            }
        }
        sheet.onClose = { sheet.exit { dismiss() } }
        setContentView(
            sheet,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setCanceledOnTouchOutside(false)
        setOnDismissListener {
            sheet.releaseFrost()
            onClosed?.invoke()
        }
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0f)
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        applySystemBars()
        // Theme_Translucent_NoTitleBar 是浮窗，show 之后 window 尺寸会被重新算一次，
        // 这里再钉一遍 MATCH_PARENT，否则卡片会按内容宽度铺不满屏。
        setOnShowListener {
            window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            // show 之后 window 会重挂一次系统栏，这里再钉一遍（浅色下必须保持黑图标）
            applySystemBars()
            sheet.enter()
        }
    }

    /**
     * 系统栏跟着主题走。
     *
     * Dialog 自己的 window 默认是"深底浅字"：浅色主题下弹出来之后状态栏整片变黑、图标变白，
     * 和相册顶栏的白底黑字正好反过来（真机截图就是这个现象）。
     * 这里把状态栏/导航栏设成透明（露出自己画的全屏遮罩），图标明暗按主题给。
     */
    private fun applySystemBars() {
        val w = window ?: return
        // Theme_Translucent_NoTitleBar 自带 FLAG_TRANSLUCENT_STATUS：系统会在状态栏后面
        // 再压一层黑色 scrim，这时 statusBarColor 完全被忽略 —— 浅色下就变成"黑底白图标"。
        // 所以先把半透明 flags 摘掉，改成"自己画系统栏底色",再把两栏设成全透明，
        // 让本视图的全屏遮罩（浅色下是浅灰）自然铺到状态栏里去。
        w.clearFlags(
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION
        )
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        @Suppress("DEPRECATION")
        runCatching { w.statusBarColor = Color.TRANSPARENT }
        @Suppress("DEPRECATION")
        runCatching { w.navigationBarColor = Color.TRANSPARENT }
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching { w.setDecorFitsSystemWindows(false) }
        }
        // 图标明暗双保险：insetsController 是新接口，但国产 ROM 上偶尔不认 Dialog 的
        // insetsController（拿到 null 或不生效），legacy 的 systemUiVisibility 反而一直有效，
        // 两条都写，谁生效算谁。
        val wantLight = !Theme.isDark
        @Suppress("DEPRECATION")
        var v = w.decorView.systemUiVisibility or
            (View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        @Suppress("DEPRECATION")
        v = if (wantLight) {
            v or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        } else {
            v and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
        }
        @Suppress("DEPRECATION")
        w.decorView.systemUiVisibility = v
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching {
                val bars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                w.insetsController?.setSystemBarsAppearance(if (wantLight) bars else 0, bars)
            }
        }
    }

    override fun onBackPressed() {
        sheet.exit { dismiss() }
    }

    /** 整张卡：遮罩 + 卡面 + 内容 + 两个热区，一屏画完 */
    private class SheetView(
        ctx: Context,
        private val label: String,
        private val count: Int,
        private var frost: Bitmap?
    ) : View(ctx) {

        var onPick: (() -> Unit)? = null
        var onClose: (() -> Unit)? = null

        companion object {
            /**
             * 与 `res/drawable/ic_folder_line.xml` 等价的路径（24×24 视口，1.6 描边）。
             * 改那个矢量的时候这里要跟着改 —— 两处画的是同一个图标。
             */
            private val FOLDER_PATH: Path = Path().apply {
                moveTo(3.2f, 8.2f)
                lineTo(10f, 8.2f)
                lineTo(11.8f, 6.2f)
                lineTo(19.2f, 6.2f)
                // 右上圆角 r=1.3：圆心 (19.2, 7.5)，从 270° 扫 90°
                arcTo(17.9f, 6.2f, 20.5f, 8.8f, 270f, 90f, false)
                lineTo(20.5f, 17.2f)
                // 右下圆角：圆心 (19.2, 17.2)
                arcTo(17.9f, 15.9f, 20.5f, 18.5f, 0f, 90f, false)
                lineTo(4.5f, 18.5f)
                // 左下圆角：圆心 (4.5, 17.2)
                arcTo(3.2f, 15.9f, 5.8f, 18.5f, 90f, 90f, false)
                lineTo(3.2f, 8.2f)
                close()
            }

            private const val W = 280f          // 卡片宽 dp（窄屏按 屏宽-48 收）
            private const val H = 336f          // 卡片高 dp（内容 + 三行按钮）
            private const val RADIUS = Material.RADIUS_DIALOG
            private const val BTN_H = 52f
        }

        private val d = resources.displayMetrics.density
        private fun dp(v: Float) = v * d

        private var k = 0f
        private var anim: android.animation.ValueAnimator? = null
        private var closing = false

        private val card = RectF()
        private val btnReload = RectF()
        private val btnPick = RectF()
        private val btnCancel = RectF()
        private val iconBox = RectF()
        private val tmp = RectF()
        private val tmp2 = RectF()
        private val r = Path()
        private val clip = Path()

        private val scrimPaint = Paint()
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        /** 毛玻璃：背板快照 + 贴着卡片取的那块源矩形 */
        private val frostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            isFilterBitmap = true
            // 背板先去饱和：深灰玻璃底下只留淡淡的色相
            colorFilter = android.graphics.ColorMatrixColorFilter(
                android.graphics.ColorMatrix().apply { setSaturation(Material.FROST_DESAT) }
            )
        }
        private val frostMap = android.graphics.Matrix()
        private var frostShader: android.graphics.BitmapShader? = null
        private var frostShaderFor: Bitmap? = null
        private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var tintShader: LinearGradient? = null
        private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val hairPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        /** SF 符号位图缓存（按资源 id）和它的画笔（颜色靠 ColorFilter 染） */
        private val symCache = HashMap<Int, android.graphics.drawable.Drawable>()
        private val symPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.6f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(17f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSubpixelText = true
        }
        private val pathPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(13f)
            isSubpixelText = true
        }
        private val metaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(12f)
            letterSpacing = 0.02f
            isSubpixelText = true
        }
        private val mainPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isSubpixelText = true
        }
        private val secPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(15f)
            isSubpixelText = true
        }

        /** 0 = 无、1 = 重新载入、2 = 重新选择、3 = 取消 */
        private val ICON_RELOAD = 1
        private val ICON_FOLDER = 2
        private var pressed = 0

        /**
         * 动作行按下时那一下"果冻"：和全站 [Press] 同一组参数（0.92 / 90ms Decel，回 1.0 / 380ms 回弹）。
         * 缩的是**这一行的字**，不是整行底色 —— 全宽的底色缩 8% 会在卡里留下一块悬空的灰砖。
         * 底色照旧整行压暗（iOS alert 就是压暗），字负责抖那一下。
         */
        private var pressK = 1f
        private var pressAnim: android.animation.ValueAnimator? = null

        private fun pressKTo(target: Float, ms: Long, ip: android.animation.TimeInterpolator) {
            pressAnim?.cancel()
            if (pressK == target) return
            val anim = android.animation.ValueAnimator.ofFloat(pressK, target)
            anim.duration = ms
            anim.interpolator = ip
            anim.addUpdateListener {
                pressK = it.animatedValue as Float
                invalidate()
            }
            anim.start()
            pressAnim = anim
        }

        // 弹窗里的三个动作行按用户的意见**不缩放**：只有整行底色压暗一档。
        // 保留这两个空实现，是为了让 touch 逻辑里的调用点不用跟着改。
        private fun pressDown() {}

        private fun pressUp() {}
        private var downX = 0f
        private var downY = 0f

        var onReload: (() -> Unit)? = null
        /** 重扫中：第一行变"载入中…"，整张卡不再接受点击，旁边转一个小圈 */
        private var busy = false
        private var spinDeg = 0f
        private var spinAnim: android.animation.ValueAnimator? = null
        private val spinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.8f)
            strokeCap = Paint.Cap.ROUND
            color = Theme.palette.icon
        }
        /** 次操作那一行（重新选择）：白字常规字重，只比主操作轻一档 */
        private val actionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(15f)
            isSubpixelText = true
        }

        fun setBusy(on: Boolean) {
            if (busy == on) return
            busy = on
            pressed = 0
            pressUp()
            if (on) startSpin() else stopSpin()
            invalidate()
        }

        private fun startSpin() {
            spinAnim?.cancel()
            val a = android.animation.ValueAnimator.ofFloat(0f, 360f)
            a.duration = 800
            a.repeatCount = android.animation.ValueAnimator.INFINITE
            a.interpolator = android.view.animation.LinearInterpolator()
            a.addUpdateListener {
                spinDeg = it.animatedValue as Float
                invalidate()
            }
            a.start()
            spinAnim = a
        }

        private fun stopSpin() {
            spinAnim?.cancel()
            spinAnim = null
        }

        init {
            isClickable = true
        }

        // ------------------------------------------------------------ 几何

        private val titleRect = RectF()
        private val pathRect = RectF()
        private val metaRect = RectF()
        private var hairY = 0f

        private fun layoutCard() {
            val w = context.dialogWidth(width).toFloat()
            val h = dp(H)
            card.set(
                width / 2f - w / 2f, height / 2f - h / 2f - dp(10f),
                width / 2f + w / 2f, height / 2f + h / 2f - dp(10f)
            )

            var y = card.top + dp(25f)
            iconBox.set(card.centerX() - dp(24f), y, card.centerX() + dp(24f), y + dp(48f))
            y += dp(48f) + dp(16f)
            titleRect.set(card.left, y, card.right, y + dp(22f))
            y += dp(22f) + dp(6f)
            pathRect.set(card.left + dp(18f), y, card.right - dp(18f), y + dp(18f))
            y += dp(18f) + dp(12f)
            metaRect.set(card.left, y, card.right, y + dp(17f))
            y += dp(17f) + dp(16f)
            hairY = y
            // 三个动作竖着排（iOS alert 里动作超过两个就是这一套）：主操作 → 次操作 → 取消
            btnReload.set(card.left, hairY, card.right, hairY + dp(BTN_H))
            btnPick.set(card.left, hairY + dp(BTN_H), card.right, hairY + dp(BTN_H) * 2f)
            btnCancel.set(card.left, hairY + dp(BTN_H) * 2f, card.right, hairY + dp(BTN_H) * 3f)
            // 卡片位置变了，背板到卡面的映射要重算
            frostShaderFor = null
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            layoutCard()
            tintShader = Material.tintShader(card.top, card.bottom)
        }

        // ------------------------------------------------------------ 动画

        fun enter() {
            anim?.cancel()
            closing = false
            k = 0f
            val a = android.animation.ValueAnimator.ofFloat(0f, 1f)
            a.duration = 340
            a.interpolator = Curves.Open
            a.addUpdateListener {
                k = it.animatedValue as Float
                invalidate()
            }
            a.start()
            anim = a
        }

        fun exit(onEnd: () -> Unit) {
            if (closing) return
            closing = true
            anim?.cancel()
            val from = k
            val a = android.animation.ValueAnimator.ofFloat(from, 0f)
            a.duration = (110 + 170 * from).toLong()
            a.interpolator = Curves.Decel
            a.addUpdateListener {
                k = it.animatedValue as Float
                invalidate()
            }
            a.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    closing = false
                    onEnd()
                }
            })
            a.start()
            anim = a
        }

        // ------------------------------------------------------------ 绘制

        override fun onDraw(c: Canvas) {
            if (k <= 0f) return
            val a = (255f * (k * 1.45f).coerceAtMost(1f)).toInt().coerceIn(0, 255)
            val e = easeOutCubic(k)

            drawVeil(c, k)

            // 从中心下方 10dp、0.92 倍"托"上来。位移和缩放错开，读起来不是"放大"
            c.save()
            c.scale(lerp(0.92f, 1f, e), lerp(0.92f, 1f, e), card.centerX(), card.centerY())
            c.translate(0f, lerp(dp(10f), 0f, e))

            // 双层柔影：远层环境影 + 近层关键影
            shadowPaint.color = Color.argb(1, 0, 0, 0)
            r.reset()
            r.addRoundRect(card, dp(RADIUS), dp(RADIUS), Path.Direction.CW)
            Material.shadowPair(shadowPaint, this, r, c, a)

            // 卡面：毛玻璃（抓得到背板时）+ 染色；背板走 BitmapShader 填圆角路径，
            // 圆角由路径抗锯齿生成，不用无抗锯齿的 clipPath 硬裁
            r.reset()
            r.addRoundRect(card, dp(RADIUS), dp(RADIUS), Path.Direction.CW)
            val fr = frost
            if (fr != null && !fr.isRecycled) {
                ensureFrostShader(fr)
                frostPaint.shader = frostShader
                frostPaint.alpha = a
                c.drawPath(r, frostPaint)
                frostPaint.shader = null
                tintPaint.shader = tintShader
                tintPaint.alpha = a
                c.drawPath(r, tintPaint)
                tintPaint.shader = null
                applySheen(c, a)
                applyThickness(c, a)
            } else {
                bgPaint.shader = Material.fallbackShader(card.top, card.bottom)
                bgPaint.alpha = a
                c.drawPath(r, bgPaint)
                bgPaint.shader = null
                applySheen(c, a)
                applyThickness(c, a)
            }

            val rim = Material.rimPaint(this, card, (30 * a / 255f).toInt(), (12 * a / 255f).toInt())
            c.drawRoundRect(card, dp(RADIUS), dp(RADIUS), rim)

            // 内容全部裁进卡内：按钮按压的亮块、分割线都不会溢出圆角
            clip.reset()
            clip.addRoundRect(card, dp(RADIUS), dp(RADIUS), Path.Direction.CW)
            c.save()
            c.clipPath(clip)

            drawBody(c, a)
            c.restore()
            c.restore()
        }

        private fun drawBody(c: Canvas, a: Int) {
            // ---- 图标：圆形凹槽 + 线性文件夹
            chipPaint.color = scaled(Theme.palette.knobFill, a)
            c.drawCircle(iconBox.centerX(), iconBox.centerY(), dp(22f), chipPaint)
            drawFolder(c, iconBox.centerX(), iconBox.centerY() + dp(0.5f), dp(26f), a)

            // ---- 标题
            titlePaint.color = scaled(Theme.palette.textBright, a)
            center(titlePaint, "当前文件夹", card.centerX(), titleRect, c)

            // ---- 路径（中间省略，长路径也不会撞到卡边）
            pathPaint.color = scaled(Theme.palette.textSecondary, a)
            val shown = TextUtils.ellipsize(
                label, pathPaint, pathRect.width(), TextUtils.TruncateAt.MIDDLE
            ).toString()
            center(pathPaint, shown, card.centerX(), pathRect, c)

            // ---- 计数
            metaPaint.color = scaled(Theme.palette.textAux, a)
            center(metaPaint, "共 $count 张 HEIF（含子文件夹）", card.centerX(), metaRect, c)

            // ---- 按钮行：按下整段压暗 + 0.98 微缩，给一档确认感
            if (pressed != 0) {
                val b = when (pressed) {
                    1 -> btnReload
                    2 -> btnPick
                    else -> btnCancel
                }
                fillPaint.color = scaled(Theme.palette.pressFill, a)
                c.drawRect(b, fillPaint)
            }

            // ---- 三条横线：行与行之间不画竖线（三个动作是"选项列表"，不是并排的两个按钮）
            hairPaint.color = scaled(Theme.palette.hairline, a)
            val hair = dp(0.7f)
            c.drawRect(card.left, hairY, card.right, hairY + hair, hairPaint)
            c.drawRect(card.left, btnReload.bottom, card.right, btnReload.bottom + hair, hairPaint)
            c.drawRect(card.left, btnPick.bottom, card.right, btnPick.bottom + hair, hairPaint)

            // ---- 三行：透明底，只靠灰度与字重分层（iOS alert 的做法）
            val label = if (busy) "载入中…" else "重新载入"
            if (busy) {
                secPaint.color = scaled(Theme.palette.secButton, a)
                drawBusyRow(c, label, a)
            } else {
                mainPaint.color = scaled(Theme.palette.textBright, a)
                centerPressed(mainPaint, label, btnReload, 1, c, ICON_RELOAD, a)
            }

            actionPaint.color = scaled(Theme.palette.textBright, a)
            centerPressed(actionPaint, "选择文件夹", btnPick, 2, c, ICON_FOLDER, a)

            secPaint.color = scaled(Theme.palette.secButton, a)
            centerPressed(secPaint, "取消", btnCancel, 3, c, 0, a)
        }

        /** "载入中…" + 左边一个小转圈：文字和一个活的符号并排，用户才知道它真在做事 */
        private fun drawBusyRow(c: Canvas, label: String, a: Int) {
            val r = dp(7f)
            val gapW = dp(7f)
            val tw = secPaint.measureText(label)
            val total = r * 2f + gapW + tw
            val left = btnReload.centerX() - total / 2f
            val cy = btnReload.centerY()
            val box = tmp.apply { set(left, cy - r, left + r * 2f, cy + r) }

            secPaint.color = scaled(Theme.palette.secButton, a)
            val fm = secPaint.fontMetrics
            c.drawText(
                label, left + r * 2f + gapW,
                cy - (fm.ascent + fm.descent) / 2f, secPaint
            )
            spinPaint.alpha = (255f * a / 255f).toInt().coerceIn(0, 255)
            c.drawArc(box, spinDeg, 288f, false, spinPaint)
        }

        /**
         * 居中画一行"图标 + 字"；这一行正被按着时，图标和字作为**一组**跟着 [pressK] 胀/缩。
         *
         * 带图标时居中的是"图标 + 间距 + 字"这个整体，不是字 —— 否则图标一加，
         * 字就被挤偏，三行的字头对不齐。
         */
        private fun centerPressed(
            p: Paint, s: String, box: RectF, row: Int, c: Canvas,
            icon: Int = 0, a: Int = 255
        ) {
            val here = pressed == row
            if (here) {
                c.save()
                c.scale(pressK, pressK, box.centerX(), box.centerY())
            }
            if (icon == 0) {
                center(p, s, box.centerX(), box, c)
            } else {
                val size = dp(17f)
                val gap = dp(8f)
                val tw = p.measureText(s)
                // 两颗符号的宽高比不同（folder 24:19.41、reload 24:20.15），
                // 居中的"图标 + 字"整体要按各自真实宽度算，否则字头会偏一两个 dp
                val res = if (icon == ICON_FOLDER) R.drawable.ic_folder_sf else R.drawable.ic_reload_sf
                val iw = size * symAspect(res)
                val left = box.centerX() - (iw + gap + tw) / 2f
                val cy = box.centerY()
                if (icon == ICON_RELOAD) drawReload(c, left + iw / 2f, cy, size, a)
                else drawFolder(c, left + iw / 2f, cy, size, a)
                val fm = p.fontMetrics
                c.drawText(s, left + size + gap, cy - (fm.ascent + fm.descent) / 2f, p)
            }
            if (here) c.restore()
        }

        /** 重新载入：「双箭头绕圈」的 SF 符号，按高度对齐到文字 */
        private fun drawReload(c: Canvas, cx: Float, cy: Float, size: Float, a: Int) {
            drawSym(R.drawable.ic_reload_sf, c, cx, cy, size, a)
        }

        /** 基础 ARGB 色按入场透明度 a(0..255) 缩 alpha，RGB 不变 */
        private fun scaled(argb: Int, a: Int): Int {
            val base = Color.alpha(argb)
            return Color.argb(
                (base * a / 255f).toInt().coerceIn(0, 255),
                Color.red(argb), Color.green(argb), Color.blue(argb)
            )
        }

        /** 水平居中 + 垂直按字体度量居中（比 baseline 手算稳） */
        private fun center(p: Paint, s: String, cx: Float, box: RectF, c: Canvas) {
            val fm = p.fontMetrics
            c.drawText(
                s, cx - p.measureText(s) / 2f,
                box.centerY() - (fm.ascent + fm.descent) / 2f, p
            )
        }

        /**
         * 文件夹：SF 符号「folder」，和顶栏那颗文件夹钮同一个字形。
         * 直接画 SF 导出位图（640dpi 一份，512px），按高度对齐到文字/图标框。
         */
        private fun drawFolder(c: Canvas, cx: Float, cy: Float, size: Float, a: Int) {
            drawSym(R.drawable.ic_folder_sf, c, cx, cy, size, a)
        }

        /**
         * 画一个单色符号：按高度框住、宽度按符号自己的宽高比，颜色用主题的图标色染色。
         *
         * 必须走 Drawable，不能用 BitmapFactory.decodeResource —— 现在这些图标是
         * VectorDrawable（XML），decodeResource 只认位图，会返回 null，直接把整张卡画崩
         * （0.5.40 点文件夹崩的就是这一行）。矢量绘制本身也不吃亏：缩放不掉像素。
         */
        private fun drawSym(res: Int, c: Canvas, cx: Float, cy: Float, h: Float, a: Int) {
            val d = sym(res)
            val w = h * symAspect(res)
            d.colorFilter = android.graphics.PorterDuffColorFilter(
                scaled(Theme.palette.iconBright, a), android.graphics.PorterDuff.Mode.SRC_IN
            )
            d.setBounds(
                Math.round(cx - w / 2f), Math.round(cy - h / 2f),
                Math.round(cx + w / 2f), Math.round(cy + h / 2f)
            )
            d.draw(c)
        }

        private fun sym(res: Int): android.graphics.drawable.Drawable =
            symCache.getOrPut(res) {
                context.getDrawable(res)
                    ?: throw IllegalStateException("missing drawable: " + res)
            }

        /** 符号的宽高比（宽 / 高），排版算"图标 + 字"整体宽度时要用 */
        private fun symAspect(res: Int): Float {
            val d = sym(res)
            val iw = d.intrinsicWidth.toFloat()
            val ih = d.intrinsicHeight.toFloat()
            return if (ih > 0f) iw / ih else 1f
        }

        // ------------------------------------------------------------ 交互

        private fun hit(x: Float, y: Float): Int = when {
            btnReload.contains(x, y) -> 1
            btnPick.contains(x, y) -> 2
            btnCancel.contains(x, y) -> 3
            else -> 0
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            // 重扫进行中整张卡冻结（除了等它自己收掉，点哪儿都不响应）
            if (busy) {
                if (e.actionMasked == MotionEvent.ACTION_UP) pressed = 0
                return true
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    pressed = hit(e.x, e.y)
                    if (pressed != 0) pressDown()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val p = hit(e.x, e.y)
                    if (p != pressed) {
                        pressed = p
                        if (p != 0) pressDown() else pressUp()
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val moved = abs(e.x - downX) > dp(14f) || abs(e.y - downY) > dp(14f)
                    val row = if (moved) 0 else hit(e.x, e.y)
                    pressed = 0
                    pressUp()
                    invalidate()
                    when (row) {
                        1 -> onReload?.invoke()
                        2 -> onPick?.invoke()
                        // 3 是"取消"，点卡片外面也是取消
                        else -> onClose?.invoke()
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    pressed = 0
                    pressUp()
                    invalidate()
                    return true
                }
            }
            return true
        }

        /** 弹窗关掉后把背板还回去，别把一张全屏级的位图挂在已经不可见的 View 上 */
        fun releaseFrost() {
            stopSpin()
            val b = frost ?: return
            frost = null
            frostShader = null
            frostShaderFor = null
            if (!b.isRecycled) runCatching { b.recycle() }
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
            frostShader = android.graphics.BitmapShader(fr, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP).apply {
                setLocalMatrix(frostMap)
            }
        }

        /** 卡片顶部那条薄亮，玻璃反光感的来源 */
        private fun applySheen(c: Canvas, a: Int) {
            sheenPaint.shader = Material.sheenShader(card.top, card.bottom)
            sheenPaint.alpha = a
            c.drawPath(r, sheenPaint)
            sheenPaint.shader = null
        }

        /** 下沿内阴影：玻璃有厚度 */
        private fun applyThickness(c: Canvas, a: Int) {
            innerPaint.shader = Material.bottomInnerShader(card.top, card.bottom)
            innerPaint.alpha = a
            c.drawPath(r, innerPaint)
            innerPaint.shader = null
        }

        /** 整屏遮罩：只压暗，不模糊 —— 和设置菜单同一套 */
        private fun drawVeil(c: Canvas, k: Float) {
            val v = (k * 2.4f).coerceIn(0f, 1f)
            val scrim = Theme.palette.scrim
            scrimPaint.color = Color.argb((scrim * v).toInt().coerceIn(0, scrim), 0, 0, 0)
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        }

        private fun easeOutCubic(x: Float): Float {
            val u = 1f - x
            return 1f - u * u * u
        }
    }
}
