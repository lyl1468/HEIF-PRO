package com.heifviewer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import com.heifviewer.HeifLoader
import com.heifviewer.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 一张相簿卡片：**一个物理目录里的那批照片**。
 *
 * 不做"新建相簿"、不做"把照片拖进去"—— 分组就是扫盘时看到的那棵树，
 * 目录在哪儿照片就在哪儿，所以这张卡片永远不需要自己维护成员列表。
 *
 * @param key 相对扫盘根目录的路径（分组键，根目录是空串）
 * @param name 卡片上的名字（目录最后一段；根目录由相册页补成所选文件夹的名字）
 * @param count 这个目录里有几张
 * @param cover 封面：这个目录里排在最前的那张（跟当前排序一致，换排序封面就换）；
 *              一张照片都没有的目录（空文件夹 / 只放了别的格式）为 null，卡上画一枚文件夹符号
 */
/** 精选集「媒体类型」那一组的三类：实况照片 / 视频 / 图片，互不重叠 */
enum class MediaCategory(val label: String) {
    LIVE("实况照片"),
    VIDEO("视频"),
    IMAGE("图片");

    val key: String get() = "media:$name"

    companion object {
        fun ofKey(key: String): MediaCategory? = values().firstOrNull { it.key == key }
    }
}

class Album(
    val key: String,
    val name: String,
    val count: Int,
    val cover: Photo?,
    /** 非空 = 这是「媒体类型」的智能相簿，不对应真实目录，不能改名 / 隐藏 */
    val media: MediaCategory? = null
)

/** 精选集里的一格：文件夹卡 / 媒体类型卡 / 末尾那颗「＋」/ 最近删除 */
sealed class AlbumCell {
    class Folder(val album: Album) : AlbumCell()
    class Media(val album: Album) : AlbumCell()
    object Add : AlbumCell()
    /** 最近删除：只有 [count] 和最新一张的封面（空回收站时封面为 null） */
    class Trash(val count: Int, val cover: Photo?) : AlbumCell()
}

/**
 * 「精选集」这一页：iOS 相簿那种两列的文件夹卡片，**按组别分段**。
 *
 * 只有一件事要做 —— 把一组组卡片竖着排下来、能滚、点开进相簿。
 * 所以它没有捏合、没有多选、没有扫选：这些都属于"挑照片"，而这一页挑的是文件夹。
 *
 * 版式（对齐 iOS 相簿）：
 * ```
 *  文件夹                      ← 组别标题：20sp medium
 * ┌────────┐  ┌────────┐
 * │ 封面    │  │ 封面    │   ← 正方形，圆角 20dp，满格裁切
 * └────────┘  └────────┘
 *  100MSDCF    101MSDCF      ← 15sp medium，单行，中间省略
 *  128 张      64 张          ← 12.5sp，次级灰
 *
 *  最近删除                    ← 另一组，永远排在最后
 * ┌────────┐
 * │ 封面    │
 * └────────┘
 *  最近删除    12 张
 * ```
 * 列数不是写死的 2：按卡片最小 150dp 算，平板横过来会自己变成 3 列 ——
 * 屏幕宽了就多摆几张，和网格那套"格宽决定列数"是同一个思路，只是这里下限是 2。
 */
class AlbumGridView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 点开一张相簿卡（文件夹 / 媒体类型） */
    var onOpen: ((Album) -> Unit)? = null

    /** 末尾那张「＋」被点：去设备里挑一个文件夹导进来 */
    var onAdd: (() -> Unit)? = null

    /** 「最近删除」那一格被点：进回收站 */
    var onTrash: (() -> Unit)? = null

    /** 点卡片标题栏：直接改这个文件夹的名字 */
    var onRename: ((Album) -> Unit)? = null

    /** 长按卡片：弹重命名 / 删除浮窗；第二个参数是卡片在窗口里的矩形，浮窗贴着它展开 */
    var onLongPress: ((Album, RectF) -> Unit)? = null

    /** 顶栏 / 底栏的玻璃要跟着这一页重画（和网格同一个约定） */
    var onRedrawNeeded: (() -> Unit)? = null

    override fun invalidate() {
        behindVer++
        onRedrawNeeded?.invoke()
        super.invalidate()
    }

    override fun invalidate(dirty: android.graphics.Rect) {
        behindVer++
        onRedrawNeeded?.invoke()
        super.invalidate(dirty)
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    // ---- 版式（每次尺寸变化重算）
    private val SIDE = 16f       // 左右留白
    private val COL_GAP = 16f    // 卡片之间横向缝
    private val ROW_GAP = 26f    // 一行卡片到下一行的距离（名字 + 张数已经算在里面）
    private val MIN_CARD = 150f  // 卡片最小宽：小于它就减列数
    private val NAME_GAP = 9f    // 封面到名字
    private val COUNT_GAP = 2f   // 名字到张数
    private val SECTION_TOP = 6f     // 第一组标题离内容顶
    private val SECTION_GAP = 30f    // 上一组最后一行到下一组标题
    private val HEAD_GAP = 12f       // 组别标题到第一排卡片
    private val MEDIA_TITLE = "媒体类型"
    private val FOLDER_TITLE = "文件夹"
    private val TRASH_TITLE = "最近删除"
    private val ADD_LABEL = "添加文件夹"

    /** 当前这一页的文件夹分组（按目录，已排好序） */
    private var albums: List<Album> = emptyList()
    /** 媒体类型那一组：实况照片 / 视频 / 图片 */
    private var media: List<Album> = emptyList()
    /** 最近删除那一组的张数 / 最新一张封面 */
    private var trashCount = 0
    private var trashCover: Photo? = null

    /** 已经算好位置的格子 / 组别标题（内容坐标，绘制和命中都用它） */
    private class Placed(val cell: AlbumCell, val left: Float, val top: Float)
    private class Head(val title: String, val top: Float)

    private var cells: List<Placed> = emptyList()
    private val heads = ArrayList<Head>()
    private var contentH = 0f
    /** 卡片名过长时中间省略后的样子，按 Album 实例存（重扫换实例自然失效） */
    private val displayNames = HashMap<Album, String>()

    private var cols = 2
    private var card = 0f
    private var rowH = 0f

    private val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(15f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isSubpixelText = true
    }
    private val countPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(12.5f)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        isSubpixelText = true
    }
    /** 组别标题：iOS 相簿那一行 20sp medium，正体、不跟卡片名混 */
    private val headPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(20f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isSubpixelText = true
    }
    /** 空回收站那张卡里的垃圾桶符号（官方 icon_trash_sf，按卡片比例缩、按主题染色） */
    private val trashGlyph = context.getDrawable(R.drawable.ic_trash_sf)
    /** 0 张照片的文件夹卡里那枚文件夹符号（和「全部文件」同一个源） */
    private val folderGlyph = context.getDrawable(R.drawable.ic_folder_sf)
    /** 媒体类型空卡：实况 / 视频 / 图片各用一枚同语言符号 */
    private val liveGlyph = context.getDrawable(R.drawable.ic_livephoto_light)
    private val videoGlyph = context.getDrawable(R.drawable.ic_video_sf)
    private val imageGlyph = context.getDrawable(R.drawable.ic_photo_sf)
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val plusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val clip = Path()
    private val coverRect = RectF()
    private val srcRect = android.graphics.Rect()

    // ---- 滚动
    private val scroller = OverScroller(context)
    private var scrollY = 0f
    private var velocity: VelocityTracker? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    /** 起手时手指对应的滚动位置：橡皮筋要按"手指走了多远"算，不能一帧一帧累加 */
    private var downScroll = 0f
    private var dragging = false

    /** 越界回弹的弹簧，和网格 / 查看器同一套参数 */
    private val bounce = Spring(omega = 20f, zeta = 0.78f, posEps = 0.6f, velEps = 24f)
    private var bouncing = false
    private var lastTickMs = 0L
    private val bounceTick = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.uptimeMillis()
            val dt = if (lastTickMs == 0L) 16f else (now - lastTickMs).toFloat().coerceIn(1f, 40f)
            lastTickMs = now
            val alive = bounce.step(dt)
            scrollY = bounce.value
            postInvalidateOnAnimation()
            if (alive) {
                postOnAnimation(this)
            } else {
                scrollY = bounce.target
                bouncing = false
                lastTickMs = 0L
                postInvalidateOnAnimation()
                syncFrameRate()
            }
        }
    }

    private fun stopBounce() {
        if (!bouncing) return
        removeCallbacks(bounceTick)
        bouncing = false
        lastTickMs = 0L
    }

    // ------------------------------------------------------------------ 帧率

    private var hiRate = false

    /** 画面是不是真的在动：手势、惯性滑行、越界弹簧、按压动画 */
    private fun movingNow(): Boolean {
        if (dragging || bouncing) return true
        if (!scroller.isFinished) return true
        if (pressAnim?.isRunning == true) return true
        return false
    }

    /**
     * 动起来才向系统要 120Hz，停了就把票收回去（和网格同一套做法）。
     *
     * `setRequestedFrameRate(0)` / `preferredRefreshRate = 0` 都表示"不投票"，
     * 平台按默认策略自己决定，所以我们不写死低帧率，只在高刷和"不管"之间切。
     * 只在"动/静"翻转那一帧落一次，不每帧改窗口属性。
     */
    private fun syncFrameRate() {
        val want = movingNow()
        if (want == hiRate) return
        hiRate = want
        if (Build.VERSION.SDK_INT >= 35) runCatching { setRequestedFrameRate(if (want) 120f else 0f) }
        val win = (context as? android.app.Activity)?.window ?: return
        runCatching {
            val lp = win.attributes
            lp.preferredRefreshRate = if (want) 120f else 0f
            win.attributes = lp
        }
    }

    /** 用弹簧把 scrollY 送到 [target]，带上手指/惯性留下的速度 */
    private fun springScrollTo(target: Float, velocity: Float = 0f, omega: Float = 20f) {
        scroller.forceFinished(true)
        bounce.omega = omega
        bounce.reset(scrollY, velocity, target)
        bouncing = true
        lastTickMs = 0L
        removeCallbacks(bounceTick)
        postOnAnimation(bounceTick)
    }

    /**
     * 玻璃背板指纹：内容 / 滚动 / 尺寸 / 明暗任何一样变了，顶栏和底部胶囊都该重录一帧。
     * 少了它，底下这条胶囊会永远贴着"第一次进来时"那一帧，滚起来就是一层错的糊影。
     */
    private var behindVer = 0L

    fun behindSignature(): Long {
        val s = scrollY * 512f + width * 131f + height * 77f + cols * 17f + (if (Theme.isDark) 3f else 0f)
        return behindVer * 1_000_000_007L + s.toLong()
    }

    // ---- 按压：点中的那张封面轻轻收一下（大卡片不能用全站那套 1.2 的"胀"，会顶到邻居）
    private var pressIdx = -1
    private var pressT = 0f
    private var pressAnim: android.animation.ValueAnimator? = null

    // ---- 长按：450ms 按住不动 → 弹浮窗（和 iOS 相簿长按同一条时序）
    private var longPressRunnable: Runnable? = null
    private var longFired = false
    private var downIdx = -1

    private val pending = HashSet<String>()

    // ------------------------------------------------------------------ 对外

    fun setAlbums(
        list: List<Album>,
        trashCount: Int = 0,
        trashCover: Photo? = null,
        keepScroll: Boolean = false,
        media: List<Album> = emptyList()
    ) {
        stopBounce()
        val keep = if (keepScroll) scrollY else 0f
        albums = list
        this.media = media
        this.trashCount = trashCount
        this.trashCover = trashCover
        pending.clear()
        relayout()
        scrollY = keep.coerceIn(0f, maxScroll())
        invalidate()
    }

    fun itemCount(): Int = albums.size

    /** 顶栏高度 / 底部胶囊高度变了：留白跟着改，滚动位置按新范围钳一次 */
    fun onInsetChanged() {
        stopBounce()
        relayout()
        scrollY = scrollY.coerceIn(0f, maxScroll())
        invalidate()
    }

    fun refreshTheme() {
        invalidate()
    }

    /** 记位置时一定拿界内的值：回弹到一半切页，记下来的负数会把下次进来顶到屏幕外 */
    fun scrollTop(): Float = scrollY.coerceIn(0f, maxScroll())

    fun restoreScrollTop(y: Float) {
        stopBounce()
        scrollY = y.coerceIn(0f, maxScroll())
        invalidate()
    }

    // ------------------------------------------------------------------ 版式

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        relayout()
    }

    private fun relayout() {
        val avail = width - paddingLeft - paddingRight - dp(SIDE) * 2f
        if (avail <= 0f) return
        val minCard = dp(MIN_CARD)
        val gap = dp(COL_GAP)
        cols = max(2, ((avail + gap) / (minCard + gap)).toInt())
        card = (avail - gap * (cols - 1)) / cols
        val nameH = namePaint.fontMetrics.let { it.descent - it.ascent }
        val countH = countPaint.fontMetrics.let { it.descent - it.ascent }
        rowH = card + dp(NAME_GAP) + nameH + dp(COUNT_GAP) + countH + dp(ROW_GAP)
        displayNames.clear()
        (albums + media).forEach {
            displayNames[it] =
                TextUtils.ellipsize(it.name, namePaint, card, TextUtils.TruncateAt.MIDDLE).toString()
        }
        buildLayout()
    }

    /**
     * 把"两组格子"排成一条竖列：组别标题自己占一行，组内还是那套网格。
     *
     * 位置在这里一次算完（[cells] / [heads]），绘制时只做平移、命中时只比矩形 ——
     * 滚动 120Hz 下不该每帧重算布局。
     */
    private fun buildLayout() {
        heads.clear()
        val out = ArrayList<Placed>()
        contentH = 0f
        if (card <= 0f) {
            cells = out
            return
        }
        val gap = dp(COL_GAP)
        val left0 = paddingLeft + dp(SIDE)
        val headH = headPaint.fontMetrics.let { it.descent - it.ascent }
        var y = paddingTop.toFloat()
        var first = true

        fun section(title: String, items: List<AlbumCell>) {
            y += if (first) dp(SECTION_TOP) else dp(SECTION_GAP)
            heads.add(Head(title, y))
            y += headH + dp(HEAD_GAP)
            first = false
            var i = 0
            while (i < items.size) {
                for (col in 0 until cols) {
                    val item = items.getOrNull(i + col) ?: break
                    out.add(Placed(item, left0 + col * (card + gap), y))
                }
                i += cols
                y += rowH
            }
        }

        // 组序：文件夹 → 媒体类型 → 最近删除
        section(FOLDER_TITLE, albums.map { AlbumCell.Folder(it) } + AlbumCell.Add)
        section(MEDIA_TITLE, media.map { AlbumCell.Media(it) })
        // 最近删除永远单独成组、永远排最后
        section(TRASH_TITLE, listOf(AlbumCell.Trash(trashCount, trashCover)))

        // 最后一行的 rowH 里带着"到下一行的缝"，收尾要把它减掉
        contentH = y - dp(ROW_GAP) + paddingBottom
        cells = out
    }

    private fun contentHeight(): Float = contentH

    private fun maxScroll(): Float = max(0f, contentHeight() - height)

    // ------------------------------------------------------------------ 绘制

    override fun onDraw(c: Canvas) {
        syncFrameRate()
        val pal = Theme.palette
        c.drawColor(pal.bg)
        if (card <= 0f) return

        val nameH = namePaint.fontMetrics.let { it.descent - it.ascent }
        val rad = min(dp(20f), card * 0.12f)

        // 组别标题：和卡片同一列左边线，正体 medium
        headPaint.color = pal.text
        for (h in heads) {
            val top = h.top - scrollY
            if (top > height - paddingBottom || top + dp(40f) < paddingTop) continue
            c.drawText(h.title, paddingLeft + dp(SIDE), top - headPaint.fontMetrics.ascent, headPaint)
        }

        cells.forEachIndexed { i, p ->
            val left = p.left
            val top = p.top - scrollY
            if (top > height - paddingBottom || top + rowH < paddingTop) return@forEachIndexed

            // 按压时封面按 0.96 收一下：只动图，不动字 —— 字跟着抖会显得整块在跳
            val s = if (i == pressIdx) 1f - 0.04f * pressT else 1f
            coverRect.set(left, top, left + card, top + card)
            if (s != 1f) {
                val cx = coverRect.centerX()
                val cy = coverRect.centerY()
                val hw = card * s / 2f
                coverRect.set(cx - hw, cy - hw, cx + hw, cy + hw)
            }

            when (val cell = p.cell) {
                AlbumCell.Add -> {
                    // 末尾的「＋」：和封面同样大小的圆角块，中间一个大加号，下面一行提示
                    fillPaint.color = pal.cell
                    c.drawRoundRect(coverRect, rad, rad, fillPaint)
                    val arm = min(card * 0.13f, dp(34f))
                    val stroke = min(card * 0.05f, dp(6f))
                    plusPaint.color = pal.textAux
                    plusPaint.strokeWidth = stroke
                    plusPaint.strokeCap = Paint.Cap.ROUND
                    val cx = coverRect.centerX()
                    val cy = coverRect.centerY()
                    c.drawLine(cx - arm / 2f, cy, cx + arm / 2f, cy, plusPaint)
                    c.drawLine(cx, cy - arm / 2f, cx, cy + arm / 2f, plusPaint)
                    namePaint.color = pal.textSecondary
                    val base = top + card + dp(NAME_GAP) - namePaint.fontMetrics.ascent
                    c.drawText(ADD_LABEL, left, base, namePaint)
                }

                is AlbumCell.Trash -> {
                    val cover = cell.cover
                    val bitmap = if (cover != null) coverOf(cover) else null
                    if (bitmap != null && !bitmap.isRecycled) {
                        drawCover(c, bitmap, coverRect, rad)
                    } else {
                        // 空回收站：同尺寸圆角块 + 中间一枚垃圾桶符号
                        fillPaint.color = pal.cell
                        c.drawRoundRect(coverRect, rad, rad, fillPaint)
                        trashGlyph?.let { g ->
                            drawGlyphFitted(c, g, (card * 0.26f).roundToInt(), coverRect.centerX(), coverRect.centerY(), pal.textAux)
                        }
                    }
                    namePaint.color = pal.text
                    countPaint.color = pal.textAux
                    val nameBase = top + card + dp(NAME_GAP) - namePaint.fontMetrics.ascent
                    c.drawText(TRASH_TITLE, left, nameBase, namePaint)
                    c.drawText("${cell.count} 张", left, nameBase + nameH + dp(COUNT_GAP), countPaint)
                }

                is AlbumCell.Folder, is AlbumCell.Media -> {
                    val a = when (cell) {
                        is AlbumCell.Folder -> cell.album
                        is AlbumCell.Media -> cell.album
                        else -> return@forEachIndexed
                    }
                    val bitmap = a.cover?.let { coverOf(it) }
                    if (bitmap != null && !bitmap.isRecycled) {
                        drawCover(c, bitmap, coverRect, rad)
                        // 媒体类型卡右上角叠一枚小图标：封面再像，也能一眼认出这是实况 / 视频 / 图片
                        a.media?.let { drawMediaBadge(c, it, coverRect) }
                    } else {
                        // 空目录 / 空媒体类型：同尺寸圆角块 + 中间一枚对应符号
                        fillPaint.color = pal.cell
                        c.drawRoundRect(coverRect, rad, rad, fillPaint)
                        val glyph = when (a.media) {
                            MediaCategory.LIVE -> liveGlyph
                            MediaCategory.VIDEO -> videoGlyph
                            MediaCategory.IMAGE -> imageGlyph
                            null -> folderGlyph
                        }
                        glyph?.let { g ->
                            drawGlyphFitted(c, g, (card * 0.26f).roundToInt(), coverRect.centerX(), coverRect.centerY(), pal.textAux)
                        }
                    }
                    namePaint.color = pal.text
                    countPaint.color = pal.textAux
                    val nameBase = top + card + dp(NAME_GAP) - namePaint.fontMetrics.ascent
                    c.drawText(displayNames[a] ?: a.name, left, nameBase, namePaint)
                    c.drawText("${a.count} 张", left, nameBase + nameH + dp(COUNT_GAP), countPaint)
                }
            }
        }
    }

    /** 媒体类型封面右上角的小圆标：和网格里的实况角标同一套深浅色语言 */
    private fun drawMediaBadge(c: Canvas, kind: MediaCategory, box: RectF) {
        val g = when (kind) {
            MediaCategory.LIVE -> liveGlyph
            MediaCategory.VIDEO -> videoGlyph
            MediaCategory.IMAGE -> imageGlyph
        } ?: return
        val dark = Theme.isDark
        val r = dp(14f)
        val cx = box.right - dp(8f) - r
        val cy = box.top + dp(8f) + r
        fillPaint.color = if (dark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        fillPaint.alpha = if (dark) 158 else 214
        c.drawCircle(cx, cy, r, fillPaint)
        fillPaint.alpha = 255
        // 比例对齐 Apple 官方 video.circle.fill：内图形最大边 / 圆直径 ≈ 35.8 / 58.76 ≈ 60.9%
        val ink = dp(17f)
        drawGlyphFitted(c, g, ink.roundToInt(), cx, cy, if (dark) 0xFFFFFFFF.toInt() else Theme.palette.text)
    }

    /** 按矢量图标的原始宽高比等比缩放后居中绘制，避免非方形符号被 setBounds 拉伸变形 */
    private fun drawGlyphFitted(c: Canvas, g: Drawable, maxSide: Int, centerX: Float, centerY: Float, tint: Int) {
        val iw = g.intrinsicWidth.coerceAtLeast(1)
        val ih = g.intrinsicHeight.coerceAtLeast(1)
        val scale = maxSide.toFloat() / max(iw, ih)
        val w = (iw * scale).roundToInt().coerceAtLeast(1)
        val h = (ih * scale).roundToInt().coerceAtLeast(1)
        val cx = centerX.roundToInt()
        val cy = centerY.roundToInt()
        g.setBounds(cx - w / 2, cy - h / 2, cx - w / 2 + w, cy - h / 2 + h)
        g.setTint(tint)
        g.draw(c)
    }

    private fun drawCover(c: Canvas, bmp: Bitmap, dst: RectF, rad: Float) {
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val side = min(bw, bh)
        val s0 = ((bw - side) / 2f).roundToInt()
        val t0 = ((bh - side) / 2f).roundToInt()
        srcRect.set(s0, t0, s0 + side.roundToInt(), t0 + side.roundToInt())
        clip.reset()
        clip.addRoundRect(dst, rad, rad, Path.Direction.CW)
        val save = c.save()
        c.clipPath(clip)
        c.drawBitmap(bmp, srcRect, dst, bmpPaint)
        c.restoreToCount(save)
    }

    /**
     * 封面图：命中缓存就直接给，没命中就排一次解码。
     *
     * `wanted` 里校验的是"这张相簿还在不在、封面还没换" —— 用户快滑过去之后，
     * 排在队里的旧活就不必再解了，把解码线程留给眼前这几张。
     */
    /** 这张封面还在不在当前相簿列表里：文件夹 / 媒体类型 / 最近删除任一命中就继续解码 */
    private fun wantedCover(uri: android.net.Uri): Boolean =
        albums.any { it.cover?.uri == uri } || media.any { it.cover?.uri == uri } || trashCover?.uri == uri

    private fun coverOf(cover: Photo): Bitmap? {
        val uri = cover.uri
        // 文件夹封面可能是视频：走视频抽帧缓存，不然 HEIF 解码会失败，纯视频文件夹就只剩文件夹图标
        if (cover.isVideo) {
            com.heifviewer.ui.viewer.VideoThumbs.cachedForTier(uri, ThumbTier.MID)?.let { return it }
            val key = uri.toString() + "#v" + ThumbTier.MID
            if (pending.add(key)) {
                com.heifviewer.ui.viewer.VideoThumbs.request(
                    context, uri, ThumbTier.MID,
                    wanted = {
                        wantedCover(uri)
                    },
                    priority = 0
                ) {
                    pending.remove(key)
                    invalidate()
                }
            }
            return com.heifviewer.ui.viewer.VideoThumbs.cached(uri)
        }
        HeifLoader.cachedThumb(uri, ThumbTier.MID)?.let { return it }
        val key = uri.toString()
        if (pending.add(key)) {
            HeifLoader.thumbnailUnless(
                context, uri, ThumbTier.MID,
                wanted = {
                    wantedCover(uri)
                },
                priority = 0,
                onReady = {
                    pending.remove(key)
                    invalidate()
                }
            )
        }
        return HeifLoader.cachedThumbAny(uri)
    }

    // ------------------------------------------------------------------ 手势

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (velocity == null) velocity = VelocityTracker.obtain()
        velocity?.addMovement(e)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                stopBounce()
                dragging = false
                downX = e.x
                downY = e.y
                downScroll = scrollY
                pressAt(e.x, e.y)
                armLongPress(pressIdx)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    if (abs(e.y - downY) > touchSlop || abs(e.x - downX) > touchSlop) {
                        dragging = true
                        dropLongPress()
                        // 手指先走了一小段才判定成拖动：把这段补齐，起手才不会"掉一格"
                        downScroll = scrollY
                        downY = e.y
                        pressAt(-1f, -1f)
                    }
                }
                if (dragging) {
                    scrollY = rubberScroll(downScroll - (e.y - downY))
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                dropLongPress()
                val v = velocity
                if (dragging) {
                    val vy = v?.apply { computeCurrentVelocity(1000) }?.yVelocity ?: 0f
                    val maxS = maxScroll()
                    // 越界就交给弹簧（带上手指速度），界内继续交给 OverScroller
                    if (scrollY < 0f) {
                        springScrollTo(0f, -vy, omega = 18f)
                    } else if (scrollY > maxS) {
                        springScrollTo(maxS, -vy, omega = 19f)
                    } else if (abs(vy) > dp(30f)) {
                        scroller.fling(
                            0, scrollY.roundToInt(), 0, -vy.toInt(),
                            0, 0, 0, maxS.roundToInt(), 0, context.dpi(52f)
                        )
                    }
                    invalidate()
                } else if (pressIdx >= 0) {
                    if (!longFired) {
                        when (val cell = cells.getOrNull(pressIdx)?.cell) {
                            is AlbumCell.Folder -> onOpen?.invoke(cell.album)
                            is AlbumCell.Media -> onOpen?.invoke(cell.album)
                            AlbumCell.Add -> onAdd?.invoke()
                            is AlbumCell.Trash -> onTrash?.invoke()
                            null -> Unit
                        }
                    }
                } else if (!longFired) {
                    // 点名字 / 张数那一块：直接进重命名（封面仍然是点进相簿）
                    val ni = nameIndexAt(e.x, e.y)
                    if (ni >= 0) (cells.getOrNull(ni)?.cell as? AlbumCell.Folder)?.let { onRename?.invoke(it.album) }
                }
                pressAt(-1f, -1f)
                dragging = false
                longFired = false
                v?.recycle()
                velocity = null
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                dropLongPress()
                if (scrollY < 0f) springScrollTo(0f, 0f, omega = 18f)
                else if (scrollY > maxScroll()) springScrollTo(maxScroll(), 0f, omega = 19f)
                pressAt(-1f, -1f)
                dragging = false
                longFired = false
                velocity?.recycle()
                velocity = null
                return true
            }
        }
        return true
    }

    override fun computeScroll() {
        if (bouncing) return
        if (!scroller.computeScrollOffset()) {
            // 滑行停下来的那一帧不会再触发绘制，得在这里把高刷票收回来
            syncFrameRate()
            return
        }
        val y = scroller.currY.toFloat()
        scrollY = y
        // 惯性滑行必须贴 vsync 走：invalidate() 是即时的，会在同一个 vsync 里多排一帧，
        // 120Hz 上就变成"画两帧只显示一帧"
        postInvalidateOnAnimation()
        val maxS = maxScroll()
        val v = scroller.currVelocity
        // 惯性冲过边界：先让它把冲出去那一段走完，速度掉下来再接弹簧（和网格同一套）
        if (y < -0.5f || y > maxS + 0.5f) {
            if (abs(v) < 1500f) {
                scroller.forceFinished(true)
                val edge = if (y < 0f) 0f else maxS
                springScrollTo(edge, v, omega = if (y < 0f) 17f else 19f)
            }
            return
        }
        // 滑到边界：把剩下的速度交给弹簧（和网格一样，不用 OverScroller 自带的过冲）
        if (y <= 0f && v < -60f) {
            scroller.forceFinished(true)
            springScrollTo(0f, v, omega = 17f)
        } else if (y >= maxS && v > 60f) {
            scroller.forceFinished(true)
            springScrollTo(maxS, v, omega = 19f)
        }
    }

    /**
     * iOS 的橡皮筋：界内 1:1 跟手，越过去越拉越沉（最多拉出半屏的 55%），
     * 松手由 [springScrollTo] 弹回 —— 和网格是同一个函数、同一套手感。
     */
    private fun rubberScroll(v: Float): Float {
        val maxS = maxScroll()
        val dim = height * 0.55f
        return when {
            v < 0f -> -rubberBand(-v, dim)
            v > maxS -> maxS + rubberBand(v - maxS, dim)
            else -> v
        }
    }

    private fun indexAt(x: Float, y: Float): Int {
        if (card <= 0f) return -1
        val cy = y + scrollY
        // 只比封面那一块：落在名字 / 组别标题上不算点中（iOS 也是点封面进相簿）
        for (i in cells.indices) {
            val p = cells[i]
            if (cy < p.top || cy > p.top + card) continue
            if (x < p.left || x > p.left + card) continue
            return i
        }
        return -1
    }

    /** 名字 + 张数那一块（比 [indexAt] 低一截）：点它就是改名 */
    private fun nameIndexAt(x: Float, y: Float): Int {
        if (card <= 0f) return -1
        val cy = y + scrollY
        val nameH = namePaint.fontMetrics.let { it.descent - it.ascent }
        val countH = countPaint.fontMetrics.let { it.descent - it.ascent }
        val gap = dp(NAME_GAP)
        val h = nameH + dp(COUNT_GAP) + countH
        for (i in cells.indices) {
            val p = cells[i]
            if (p.cell !is AlbumCell.Folder) continue
            val y0 = p.top + card + gap - dp(4f)
            if (cy < y0 || cy > y0 + h + dp(8f)) continue
            if (x < p.left - dp(6f) || x > p.left + card + dp(6f)) continue
            return i
        }
        return -1
    }

    /** 卡片在窗口里的矩形：浮窗要靠它定位 */
    private fun cardRectInWindow(p: Placed): RectF {
        val loc = IntArray(2)
        getLocationInWindow(loc)
        val top = loc[1] + (p.top - scrollY)
        return RectF(loc[0] + p.left, top, loc[0] + p.left + card, top + card)
    }

    private fun armLongPress(idx: Int) {
        dropLongPress()
        downIdx = idx
        if (idx < 0) return
        if (cells.getOrNull(idx)?.cell !is AlbumCell.Folder) return
        val run = Runnable {
            longPressRunnable = null
            val p = cells.getOrNull(downIdx) ?: return@Runnable
            val cell = p.cell as? AlbumCell.Folder ?: return@Runnable
            longFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            pressAt(-1f, -1f)
            onLongPress?.invoke(cell.album, cardRectInWindow(p))
        }
        longPressRunnable = run
        postDelayed(run, 450)
    }

    private fun dropLongPress() {
        longPressRunnable?.let { removeCallbacks(it) }
        longPressRunnable = null
    }

    private fun pressAt(x: Float, y: Float) {
        val i = if (x < 0f) -1 else indexAt(x, y)
        if (i == pressIdx) {
            if (i < 0) animatePress(0f)
            return
        }
        pressIdx = i
        animatePress(if (i >= 0) 1f else 0f)
    }

    private fun animatePress(to: Float) {
        pressAnim?.cancel()
        if (pressT == to) return
        if (to == 0f) {
            val anim = android.animation.ValueAnimator.ofFloat(pressT, 0f)
            anim.duration = 220
            anim.interpolator = Curves.Decel
            anim.addUpdateListener {
                pressT = it.animatedValue as Float
                invalidate()
            }
            anim.start()
            pressAnim = anim
            return
        }
        pressT = to
        invalidate()
    }

    override fun onDetachedFromWindow() {
        pressAnim?.cancel()
        // 离场把高刷票收回，别让下一屏替我们顶着 120
        hiRate = true
        syncFrameRate()
        stopBounce()
        scroller.forceFinished(true)
        velocity?.recycle()
        velocity = null
        super.onDetachedFromWindow()
    }
}