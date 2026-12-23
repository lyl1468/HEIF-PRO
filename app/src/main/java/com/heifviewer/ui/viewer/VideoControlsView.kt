package com.heifviewer.ui.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.GradientDrawable as GD
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.R
import com.heifviewer.ui.Theme
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * 视频播放控件层（查看器内原地播放用）。
 *
 * 只负责浮在普通照片底栏 + 缩略条之上的播放胶囊（播放/暂停 + 进度条 + 静音）
 * 以及暂停时的中央大键；顶栏返回/信息药丸、底栏分享/工具排/删除、缩略条
 * 全部直接复用照片查看器那一套。
 *
 * 交互照 iOS 相册：
 *  - 播放中单击画面只显隐控件，不暂停；暂停/继续走播放胶囊左键或中央大键；
 *  - 暂停/播完控件常显，播完停在最后一帧显示重播；
 *  - 进度条拖动时暂停并显示帧预览，松手恢复原状态；
 *  - 静音键默认跟随系统静音状态。
 */
class VideoControlsView(context: Context) : FrameLayout(context) {

    interface Listener {
        fun onPlayPause()
        fun onMuteToggle()
        fun onScrubStart()
        fun onScrubPreview(fraction: Float)
        fun onScrubEnd(fraction: Float)
        fun onScrubCancel()
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    private lateinit var bottomPanel: LinearLayout
    private lateinit var playBtn: ImageView
    private lateinit var muteBtn: ImageView
    private lateinit var scrubber: ScrubberView
    private lateinit var elapsedText: TextView
    private lateinit var remainText: TextView
    private lateinit var leftSlot: FrameLayout
    private lateinit var rightSlot: FrameLayout

    private var insetTop = 0
    private var insetBottom = 0

    private var chromeShown = false
    private var dragging = false
    private var timeShown = false
    private var playing = false
    private var ended = false
    private var muted = false
    private var durationMs = 0L

    // 进度胶囊浮在普通照片底栏 + 缩略条之上：
    // 底栏 14 + 48，缩略条 80 + 64，再留 12 呼吸
    private val capsuleBottomDp = 156f
    // 更紧凑的悬浮胶囊：从 64dp 收到 44dp，减少对视频画面的遮挡
    private val capsuleHeightDp = 44f

    init {
        visibility = View.GONE
        isClickable = false
        clipChildren = false
        clipToPadding = false
        buildBottom()
        refreshTheme()
    }

    // ------------------------------------------------------------------ 构建 / 主题

    private val shellFill: Int get() = if (Theme.isDark) 0x8C000000.toInt() else 0xE6F7F7F9.toInt()
    private val rimColor: Int get() = if (Theme.isDark) 0x38FFFFFF else 0x1F000000
    private val iconColor: Int get() = if (Theme.isDark) Color.WHITE else 0xFF1C1C1E.toInt()
    private val labelColor: Int get() = if (Theme.isDark) 0xE6FFFFFF.toInt() else 0xFF1C1C1E.toInt()

    /** 跟随深浅模式：胶囊 / 图标 / 时间 / 进度条整套一起换 */
    fun refreshTheme() {
        if (!::bottomPanel.isInitialized) return
        bottomPanel.background = GD().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(capsuleHeightDp / 2f).toFloat()
            setColor(shellFill)
            setStroke(dp(0.8f).coerceAtLeast(1), rimColor)
        }
        // 播放/静音不再单独做圆形衬底，直接显示图标，减少控件面积
        playBtn.background = null
        muteBtn.background = null
        val tint = iconColor
        playBtn.setColorFilter(tint)
        muteBtn.setColorFilter(tint)
        elapsedText.setTextColor(labelColor)
        remainText.setTextColor(labelColor)
        scrubber.refreshTheme()
    }

    private fun iconBtn(res: Int, desc: String, onClick: () -> Unit): ImageView =
        ImageView(context).apply {
            setImageResource(res)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9f), dp(9f), dp(9f), dp(9f))
            background = null
            contentDescription = desc
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            // 40dp 图标钮放进 48dp 播放胶囊：统一走小按钮档 1.10，放大后 44dp 仍在胶囊内
            com.heifviewer.ui.Press.attach(this, com.heifviewer.ui.ButtonKind.SMALL)
        }

    /** 只有一条播放胶囊：播放/暂停 + 进度条 + 静音，复用普通照片的顶栏和底栏 */
    private fun buildBottom() {
        bottomPanel = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GD().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(capsuleHeightDp / 2f).toFloat()
                setColor(shellFill)
                setStroke(dp(0.8f).coerceAtLeast(1), rimColor)
            }
            setPadding(dp(4f), dp(2f), dp(4f), dp(2f))
            clipChildren = false
        }
        playBtn = iconBtn(R.drawable.ic_play_fill, "播放") { listener?.onPlayPause() }
        muteBtn = iconBtn(R.drawable.ic_volume_on, "静音") { listener?.onMuteToggle() }

        elapsedText = timeText(Gravity.CENTER)
        remainText = timeText(Gravity.CENTER)

        leftSlot = FrameLayout(context)
        leftSlot.addView(playBtn, FrameLayout.LayoutParams(dp(40f), dp(40f), Gravity.CENTER))
        leftSlot.addView(elapsedText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(40f), Gravity.CENTER))
        bottomPanel.addView(leftSlot, LinearLayout.LayoutParams(dp(40f), dp(40f)))

        scrubber = ScrubberView(context).apply {
            onScrubStart = { listener?.onScrubStart() }
            onScrubChange = { f -> listener?.onScrubPreview(f) }
            onScrubEnd = { f -> listener?.onScrubEnd(f) }
            onScrubCancel = { listener?.onScrubCancel() }
        }
        bottomPanel.addView(scrubber, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
            // 图标与进度条之间不留多余空隙，视觉上更紧凑
            marginStart = dp(0f)
            marginEnd = dp(0f)
        })

        rightSlot = FrameLayout(context)
        rightSlot.addView(muteBtn, FrameLayout.LayoutParams(dp(40f), dp(40f), Gravity.CENTER))
        rightSlot.addView(remainText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(40f), Gravity.CENTER))
        bottomPanel.addView(rightSlot, LinearLayout.LayoutParams(dp(40f), dp(40f)))

        addView(bottomPanel, LayoutParams(LayoutParams.MATCH_PARENT, dp(capsuleHeightDp)).apply {
            gravity = Gravity.BOTTOM
            leftMargin = dp(16f)
            rightMargin = dp(16f)
            bottomMargin = dp(capsuleBottomDp)
        })
    }

    private fun timeText(gravityValue: Int): TextView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(labelColor)
        includeFontPadding = false
        maxLines = 1
        gravity = gravityValue
        fontFeatureSettings = "tnum"
        alpha = 0f
        visibility = View.INVISIBLE
    }

    /** 拖动进度条时：左右时间淡入、播放/静音键淡出；松手反向切回 */
    private fun showTimeLabels(show: Boolean, animated: Boolean) {
        if (timeShown == show) return
        timeShown = show
        val btnA = if (show) 0f else 1f
        val txtA = if (show) 1f else 0f
        val btnVis = if (show) View.INVISIBLE else View.VISIBLE
        val txtVis = if (show) View.VISIBLE else View.INVISIBLE
        playBtn.animate().cancel()
        muteBtn.animate().cancel()
        elapsedText.animate().cancel()
        remainText.animate().cancel()
        playBtn.isEnabled = !show
        muteBtn.isEnabled = !show
        if (!animated) {
            playBtn.alpha = btnA; playBtn.visibility = btnVis
            muteBtn.alpha = btnA; muteBtn.visibility = btnVis
            elapsedText.alpha = txtA; elapsedText.visibility = txtVis
            remainText.alpha = txtA; remainText.visibility = txtVis
            return
        }
        val dur = 180L
        if (show) {
            elapsedText.visibility = View.VISIBLE
            remainText.visibility = View.VISIBLE
        } else {
            playBtn.visibility = View.VISIBLE
            muteBtn.visibility = View.VISIBLE
        }
        val interp = com.heifviewer.ui.Curves.Standard
        playBtn.animate().alpha(btnA).setDuration(dur).setInterpolator(interp)
            .withEndAction { if (!timeShown) playBtn.visibility = btnVis }.start()
        muteBtn.animate().alpha(btnA).setDuration(dur).setInterpolator(interp)
            .withEndAction { if (!timeShown) muteBtn.visibility = btnVis }.start()
        elapsedText.animate().alpha(txtA).setDuration(dur).setInterpolator(interp)
            .withEndAction { if (timeShown) elapsedText.visibility = txtVis }.start()
        remainText.animate().alpha(txtA).setDuration(dur).setInterpolator(interp)
            .withEndAction { if (timeShown) remainText.visibility = txtVis }.start()
    }

    // ------------------------------------------------------------------ 外部状态

    fun setInsets(top: Int, bottom: Int) {
        if (top == insetTop && bottom == insetBottom) return
        insetTop = top
        insetBottom = bottom
        (bottomPanel.layoutParams as LayoutParams).let {
            it.bottomMargin = dp(capsuleBottomDp) + bottom
            bottomPanel.layoutParams = it
        }
    }

    /** 新视频开始：重置所有状态并显示根层（控件本体的显隐由 showChrome/hideChrome 管） */
    fun begin(uri: Uri, muted: Boolean) {
        this.muted = muted
        this.playing = true
        this.ended = false
        this.dragging = false
        this.durationMs = VideoMeta.duration(uri)
        chromeShown = false
        alpha = 1f
        visibility = View.VISIBLE
        bottomPanel.visibility = View.INVISIBLE
        bottomPanel.alpha = 0f
        scrubber.setFraction(0f)
        updateTimeLabels(0L, durationMs)
        timeShown = true
        showTimeLabels(false, animated = false)
        applyPlayIcons()
        applyMuteIcon()
    }

    fun end() {
        cancelAnim()
        if (timeShown) {
            timeShown = true
            showTimeLabels(false, animated = false)
        }
        visibility = View.GONE
        chromeShown = false
        dragging = false
        bottomPanel.visibility = View.INVISIBLE
        bottomPanel.alpha = 0f
    }

    fun showChrome(animated: Boolean = true) {
        if (visibility != View.VISIBLE) return
        if (chromeShown && bottomPanel.visibility == View.VISIBLE && bottomPanel.alpha > 0.9f) return
        chromeShown = true
        val v: View = bottomPanel
        v.animate().cancel()
        v.visibility = View.VISIBLE
        if (!animated || v.alpha > 0.99f) {
            v.alpha = 1f
        } else {
            v.animate().alpha(1f).setDuration(200L)
                .setInterpolator(com.heifviewer.ui.Curves.Decel).start()
        }
    }

    fun hideChrome(animated: Boolean = true) {
        if (dragging) return
        chromeShown = false
        val v: View = bottomPanel
        v.animate().cancel()
        if (!animated) {
            v.alpha = 0f
            v.visibility = View.INVISIBLE
        } else {
            v.animate().alpha(0f).setDuration(200L)
                .setInterpolator(com.heifviewer.ui.Curves.Standard)
                .withEndAction { if (!chromeShown) v.visibility = View.INVISIBLE }
                .start()
        }
    }

    val isChromeShown: Boolean get() = chromeShown

    fun setPlaying(nowPlaying: Boolean, isEnded: Boolean, hideCenter: Boolean = false) {
        playing = nowPlaying
        ended = isEnded && !nowPlaying
        applyPlayIcons()
        if (ended && durationMs > 0) {
            scrubber.setFraction(1f)
            updateTimeLabels(durationMs, durationMs)
        }
    }

    fun setDragging(dragging: Boolean) {
        this.dragging = dragging
        showTimeLabels(dragging, animated = true)
        if (dragging) showChrome(animated = false)
    }

    fun setMuted(muted: Boolean) {
        this.muted = muted
        applyMuteIcon()
    }

    fun setProgress(posMs: Long, durMs: Long) {
        if (dragging) return
        if (durMs > 0) durationMs = durMs
        val d = durationMs
        if (d <= 0) return
        val p = posMs.coerceIn(0L, d)
        scrubber.setFraction(p.toFloat() / d)
        updateTimeLabels(p, d)
    }

    fun setScrubFraction(fraction: Float, posMs: Long, durMs: Long) {
        if (durMs > 0) durationMs = durMs
        scrubber.setFraction(fraction.coerceIn(0f, 1f))
        if (durationMs > 0) updateTimeLabels(posMs, durationMs)
    }

    private fun updateTimeLabels(posMs: Long, durMs: Long) {
        if (!::elapsedText.isInitialized) return
        val d = durMs.coerceAtLeast(0L)
        val p = posMs.coerceIn(0L, d)
        if (d <= 0L) {
            elapsedText.text = "--:--"
            remainText.text = "--:--"
        } else {
            elapsedText.text = formatTime(p)
            remainText.text = "-" + formatTime((d - p).coerceAtLeast(0L))
        }
    }

    private fun formatTime(ms: Long): String {
        val total = ms.coerceAtLeast(0L) / 1000L
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val sec = total % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.US, "%d:%02d", m, sec)
    }

    private fun applyPlayIcons() {
        val playRes = if (ended) R.drawable.ic_replay_fill else R.drawable.ic_play_fill
        playBtn.setImageResource(if (playing) R.drawable.ic_pause_fill else playRes)
        playBtn.contentDescription = if (playing) "暂停" else if (ended) "重播" else "播放"
    }

    private fun applyMuteIcon() {
        muteBtn.setImageResource(if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume_on)
        muteBtn.contentDescription = if (muted) "取消静音" else "静音"
    }

    private fun cancelAnim() {
        bottomPanel.animate().cancel()
        if (::playBtn.isInitialized) playBtn.animate().cancel()
        if (::muteBtn.isInitialized) muteBtn.animate().cancel()
        if (::elapsedText.isInitialized) elapsedText.animate().cancel()
        if (::remainText.isInitialized) remainText.animate().cancel()
    }

    // ------------------------------------------------------------------ 触摸仲裁

    /**
     * 屏幕坐标这一点是否落在控件上。ViewerRoot 拦截所有手势前先问这里：
     * 落在控件上就整串放行给子 View，否则仍然走查看器的翻页/缩放/下滑。
     */
    fun interceptsTouch(sx: Float, sy: Float): Boolean {
        if (visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val x = sx - loc[0]
        val y = sy - loc[1]
        if (!chromeShown) return false
        if (inside(bottomPanel, x, y)) return true
        return false
    }

    private fun inside(v: View, x: Float, y: Float): Boolean {
        if (v.visibility != View.VISIBLE || v.alpha < 0.3f) return false
        val a = IntArray(2)
        val b = IntArray(2)
        getLocationOnScreen(a)
        v.getLocationOnScreen(b)
        val vx = b[0] - a[0]
        val vy = b[1] - a[1]
        return x >= vx && x <= vx + v.width && y >= vy && y <= vy + v.height
    }

    // ------------------------------------------------------------------ 进度条

    private class ScrubberView(ctx: Context) : View(ctx) {
        var onScrubStart: (() -> Unit)? = null
        var onScrubChange: ((Float) -> Unit)? = null
        var onScrubEnd: ((Float) -> Unit)? = null
        var onScrubCancel: (() -> Unit)? = null

        private val d = resources.displayMetrics.density
        private fun dp(v: Float): Float = v * d

        private var fraction = 0f
        private var dragging = false
        private var down = false

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x40FFFFFF
            style = Paint.Style.FILL
        }
        private val playedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            style = Paint.Style.FILL
        }
        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            style = Paint.Style.FILL
        }
        private val r = RectF()

        init {
            isClickable = true
            refreshTheme()
        }

        fun refreshTheme() {
            val dark = Theme.isDark
            trackPaint.color = if (dark) 0x40FFFFFF else 0x26000000
            val fg = if (dark) 0xFFFFFFFF.toInt() else 0xFF1C1C1E.toInt()
            playedPaint.color = fg
            knobPaint.color = fg
            invalidate()
        }

        fun setFraction(f: Float) {
            if (dragging) return
            val v = f.coerceIn(0f, 1f)
            if (v == fraction) return
            fraction = v
            invalidate()
        }

        private fun forceFraction(f: Float) {
            val v = f.coerceIn(0f, 1f)
            if (v == fraction) return
            fraction = v
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val h = dp(3f)
            val cy = height / 2f
            val pad = dp(5f)
            val left = pad
            val right = width - pad
            r.set(left, cy - h / 2f, right, cy + h / 2f)
            canvas.drawRoundRect(r, h / 2f, h / 2f, trackPaint)
            val x = left + (right - left) * fraction
            if (x > left) {
                r.set(left, cy - h / 2f, x, cy + h / 2f)
                canvas.drawRoundRect(r, h / 2f, h / 2f, playedPaint)
            }
            canvas.drawCircle(x, cy, dp(if (dragging) 6f else 4f), knobPaint)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val left = dp(5f)
            val span = max(1f, (width - dp(5f)) - left)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    down = true
                    dragging = true
                    invalidate()
                    onScrubStart?.invoke()
                    seekToX(e.x, left, span)
                }
                MotionEvent.ACTION_MOVE -> if (down) seekToX(e.x, left, span)
                MotionEvent.ACTION_UP -> {
                    if (down) {
                        seekToX(e.x, left, span)
                        down = false
                        dragging = false
                        invalidate()
                        onScrubEnd?.invoke(fraction)
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (down) {
                        down = false
                        dragging = false
                        invalidate()
                        onScrubCancel?.invoke()
                    }
                }
            }
            return true
        }

        private fun seekToX(x: Float, left: Float, span: Float) {
            forceFraction((x - left) / span)
            onScrubChange?.invoke(fraction)
        }
    }
}
