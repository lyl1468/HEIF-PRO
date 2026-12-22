package com.heifviewer.ui.viewer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.R
import kotlin.math.max

/**
 * 全屏播放一段视频。
 *
 * 为什么单开一个 Activity 而不是塞进查看器：
 *  - 查看器那一层是"照片的画布 + 手势"，视频要的是独占的 Surface 和音频焦点，
 *    合在一起会让双击缩放、补丁请求这些逻辑全部要为视频让路；
 *  - iOS 相册里点视频也是进一个"就为看这段视频"的全屏层，返回即回到照片流。
 *
 * 交互照 iOS 相册那一套来：
 *  - 进来就播（不再先给你一张海报等你点播放）；
 *  - 点画面 = 暂停/继续；暂停时中央给一颗大的播放键，顶/底控件常显 —— 这就是"暂停的状态提示"；
 *  - 播放中控件 2.5 秒自动隐，画面只剩视频本身；
 *  - 底部一条可拖的进度条，左已播右总长，拖动时画面跟着走（和 iOS 一样实时 seek）。
 */
class VideoActivity : Activity() {

    companion object {
        private const val EXTRA_URI = "uri"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_MUTED = "muted"

        fun intent(context: Context, uri: Uri, name: String, muted: Boolean = false): Intent =
            Intent(context, VideoActivity::class.java)
                .putExtra(EXTRA_URI, uri.toString())
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_MUTED, muted)
    }

    private lateinit var root: FrameLayout
    private lateinit var player: MotionPlayer
    private lateinit var topBar: FrameLayout
    private lateinit var bottom: LinearLayout
    private lateinit var scrubber: Scrubber
    private lateinit var elapsed: TextView
    private lateinit var total: TextView
    private lateinit var centerBtn: FrameLayout
    private lateinit var centerIcon: ImageView

    private var uri: Uri? = null
    private var muted = false
    private var playing = false
    private var ended = false
    private var scrubWasPlaying = false

    private val main = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            if (!scrubber.dragging) syncProgress()
            main.postDelayed(this, 100L)
        }
    }

    private val hideChrome = Runnable { setChrome(false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.requestFeature(Window.FEATURE_NO_TITLE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        uri = intent.getStringExtra(EXTRA_URI)?.let { Uri.parse(it) }
        muted = intent.getBooleanExtra(EXTRA_MUTED, false)
        val name = intent.getStringExtra(EXTRA_NAME) ?: ""

        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        player = MotionPlayer(this)
        root.addView(player, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START))

        // ---------------------------------------------------------------- 顶部
        topBar = FrameLayout(this).apply { layoutParams = FrameLayout.LayoutParams(-1, -2) }
        val back = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_left)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x59000000)
            }
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "返回"
            setOnClickListener { finish() }
        }
        topBar.addView(back, FrameLayout.LayoutParams(dp(44), dp(44)).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = dp(12)
            topMargin = dp(12)
        })
        val title = TextView(this).apply {
            text = name
            setTextColor(0xB3FFFFFF.toInt())
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        topBar.addView(title, FrameLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            leftMargin = dp(68)
            rightMargin = dp(20)
            topMargin = dp(12)
        })
        root.addView(topBar)

        // ---------------------------------------------------------------- 中央播放键
        centerBtn = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x66000000)
            }
            alpha = 0f
            scaleX = 0.86f
            scaleY = 0.86f
            contentDescription = "播放"
            setOnClickListener { if (!playing) resume() }
        }
        centerIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_play_fill)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        centerBtn.addView(centerIcon, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        root.addView(centerBtn, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))

        // ---------------------------------------------------------------- 底部：进度条 + 时间
        bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrubber = Scrubber(this)
        bottom.addView(scrubber, LinearLayout.LayoutParams(-1, dp(24)))
        val row = FrameLayout(this)
        elapsed = timeLabel(Gravity.START).apply { text = "0:00" }
        total = timeLabel(Gravity.END).apply { text = "0:00" }
        row.addView(elapsed, FrameLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        })
        row.addView(total, FrameLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        })
        bottom.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = dp(4)
            rightMargin = dp(4)
            topMargin = dp(2)
        })
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            leftMargin = dp(20)
            rightMargin = dp(20)
            bottomMargin = dp(28)
        })

        setContentView(root)

        // 沉浸：视频页和查看器一样不该看到状态栏，从边缘划出可临时唤出
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.apply {
                hide(android.view.WindowInsets.Type.systemBars())
                systemBarsBehavior =
                    android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }

        player.setOnClickListener { togglePlay() }
        root.setOnClickListener { togglePlay() }

        scrubber.onScrub = { f -> seekPreview(f) }
        scrubber.onSeek = { f ->
            val d = player.duration()
            if (d > 0) {
                val ms = (f * d).toLong().coerceIn(0L, d)
                ended = false
                elapsed.text = fmt(ms)
                total.text = fmt(d)
                val resumeAfter = scrubWasPlaying
                scrubWasPlaying = false
                if (resumeAfter) {
                    playing = true
                    player.endScrub(ms) {
                        if (isFinishing || isDestroyed || !playing) return@endScrub
                        player.resume()
                        syncProgress()
                        setChrome(true)
                    }
                } else {
                    player.endScrub(ms) {
                        if (!isFinishing && !isDestroyed) syncProgress()
                    }
                    setChrome(true, sticky = true)
                }
            }
        }
        scrubber.onDraggingChange = { dragging ->
            // 拖动时不要自动隐藏控件，否则手还按着 UI 就没了；
            // 播放中开始拖就先暂停，拖动期间只做关键帧级 seek
            if (dragging) {
                scrubWasPlaying = playing
                if (playing) {
                    player.pause()
                    playing = false
                    showCenter(false)
                }
                player.beginScrub()
                setChrome(true, sticky = true)
            } else if (playing) {
                setChrome(true)
            }
        }

        root.post {
            layoutPlayer()
            uri?.let { u ->
                player.play(u, muted, loop = false) {
                    // 播完：停在最后一帧，给出"可以重播"的状态（和暂停同一种提示）
                    playing = false
                    ended = true
                    scrubber.setFraction(1f)
                    syncProgress()
                    showCenter(true)
                    setChrome(true, sticky = true)
                }
                playing = true
                VideoMeta.ensure(this, u) { layoutPlayer() }
            }
            main.post(tick)
            setChrome(false)
            showCenter(false)
        }
    }

    /** 视频按"contain"铺在屏幕中央，多出来的地方留黑 —— 不裁掉画面 */
    private fun layoutPlayer() {
        val vw = root.width
        val vh = root.height
        if (vw <= 0 || vh <= 0) return
        val s = uri?.let { VideoMeta.size(it) }
        var ar = if (s != null && s[0] > 0 && s[1] > 0) s[0].toFloat() / s[1] else 16f / 9f
        var w = vw.toFloat()
        var h = w / ar
        if (h > vh) {
            h = vh.toFloat()
            w = h * ar
        }
        player.placeAt((vw - w) / 2f, (vh - h) / 2f, w, h)
    }

    // ------------------------------------------------------------------ 播放状态

    private fun togglePlay() {
        if (playing) pause() else resume()
    }

    private fun pause() {
        player.pause()
        playing = false
        showCenter(true)
        // 暂停 = 控件常显：iOS 暂停后进度条和返回键一直挂着，本身就是"现在停下了"的提示
        setChrome(true, sticky = true)
    }

    private fun resume() {
        if (ended) {
            player.seekTo(0)
            ended = false
        }
        player.resume()
        playing = true
        showCenter(false)
        setChrome(true)
    }

    private fun showCenter(visible: Boolean) {
        centerIcon.setImageResource(if (playing) R.drawable.ic_pause_fill else R.drawable.ic_play_fill)
        centerBtn.animate().cancel()
        if (visible) {
            centerBtn.visibility = View.VISIBLE
            centerBtn.alpha = 0f
            centerBtn.scaleX = 0.86f
            centerBtn.scaleY = 0.86f
            centerBtn.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160L).start()
        } else {
            if (centerBtn.visibility != View.VISIBLE) return
            // 播起来：中央键缩一下再淡出，和 iOS 那颗播放键消失的手感一致
            centerBtn.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f)
                .setDuration(140L)
                .withEndAction { if (centerBtn.alpha < 0.05f) centerBtn.visibility = View.GONE }
                .start()
        }
    }

    private fun syncProgress() {
        val d = player.duration()
        val p = player.position()
        if (d > 0) {
            scrubber.setFraction(p.toFloat() / d)
            elapsed.text = fmt(p)
            total.text = fmt(d)
        }
    }

    private fun seekPreview(f: Float) {
        val d = player.duration()
        if (d <= 0) return
        val ms = (f * d).toLong().coerceIn(0L, d)
        player.scrubTo(ms)
        elapsed.text = fmt(ms)
        total.text = fmt(d)
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }

    private fun timeLabel(g: Int): TextView = TextView(this).apply {
        setTextColor(0xCCFFFFFF.toInt())
        textSize = 12f
        gravity = g
        setShadowLayer(2f, 0f, 0f, 0x66000000)
    }

    private fun setChrome(visible: Boolean, sticky: Boolean = false) {
        main.removeCallbacks(hideChrome)
        val a = if (visible) 1f else 0f
        topBar.animate().alpha(a).setDuration(180L).start()
        bottom.animate().alpha(a).setDuration(180L).start()
        topBar.isClickable = visible
        if (visible && !sticky && playing) main.postDelayed(hideChrome, 2500L)
    }

    override fun onPause() {
        super.onPause()
        if (playing) {
            player.pause()
            playing = false
            showCenter(true)
            setChrome(true, sticky = true)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        main.removeCallbacks(hideChrome)
        player.stop()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    // ------------------------------------------------------------------ 进度条

    /**
     * 可拖的进度条。系统的 ProgressBar 不吃触摸，以前那条 3dp 高的东西
     * 既看不见也拖不动 —— 这一颗自己画：30dp 高的触摸区、4dp 的轨、12dp 的圆点。
     * 按下时圆点放大（"抓住了"的反馈），拖动过程实时 seek，松手落位。
     */
    private inner class Scrubber(ctx: Context) : View(ctx) {
        var onSeek: ((Float) -> Unit)? = null
        var onScrub: ((Float) -> Unit)? = null
        var onDraggingChange: ((Boolean) -> Unit)? = null

        var dragging = false
            private set
        private var fraction = 0f
        private var touchDown = false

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

        fun setFraction(f: Float) {
            val v = f.coerceIn(0f, 1f)
            if (v == fraction) return
            fraction = v
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val h = dp(3).toFloat()
            val cy = height / 2f
            val pad = dp(8).toFloat()
            val left = pad
            val right = width - pad
            r.set(left, cy - h / 2f, right, cy + h / 2f)
            canvas.drawRoundRect(r, h / 2f, h / 2f, trackPaint)
            val x = left + (right - left) * fraction
            if (x > left) {
                r.set(left, cy - h / 2f, x, cy + h / 2f)
                canvas.drawRoundRect(r, h / 2f, h / 2f, playedPaint)
            }
            canvas.drawCircle(x, cy, (if (dragging) 6.5f else 4f) * resources.displayMetrics.density, knobPaint)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val left = dp(8).toFloat()
            val span = max(1f, (width - dp(8)) - left)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    touchDown = true
                    dragging = true
                    onDraggingChange?.invoke(true)
                    seekToX(e.x, left, span)
                }
                MotionEvent.ACTION_MOVE -> if (touchDown) seekToX(e.x, left, span)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (touchDown) {
                        fraction = ((e.x - left) / span).coerceIn(0f, 1f)
                        touchDown = false
                        dragging = false
                        onDraggingChange?.invoke(false)
                        invalidate()
                        onSeek?.invoke(fraction)
                    }
                }
            }
            return true
        }

        private fun seekToX(x: Float, left: Float, span: Float) {
            fraction = ((x - left) / span).coerceIn(0f, 1f)
            invalidate()
            onScrub?.invoke(fraction)
        }
    }
}
