package com.heifviewer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.HeifLoader
import com.heifviewer.R
import com.heifviewer.ui.viewer.VideoThumbs
import java.io.File

/**
 * 查看器底部唯一入口的「分享与整理」弹窗 —— 和原「添加至精选集」同一套居中卡片交互。
 *
 * ```
 *   ✕        分享与整理
 *   📁 1630675613383          10 项
 *   📁 Camera                277 项   ← 点一行 = 选中（不是直接执行）
 *   📁 Screenshots           255 项
 *   ────────────────────────────
 *   📁 其他文件夹…                  ›   ← 进「所有文件」目录树，挑任意目录
 *   ────────────────────────────
 *   ⬆  分享到其他应用               ›   ← 拉起系统分享
 *
 *   [ 复制到这里 ]    [ 移动到这里 ]     ← 两颗按钮，和上一版 MoveSheet 同一套逻辑
 * ```
 *
 * 设计口径：
 * - 延续上一版：移动 / 复制都用底部两颗按钮，不做 tab 切换；
 * - 精选集里登记的文件夹平铺成行，点一行选中它（选中行高亮），再按按钮执行；
 * - 「其他文件夹…」拉起现有 [MoveSheet] 目录树（落在「所有文件」根层），选目录后同样按那两颗按钮；
 * - 选中的项目全部已经在目标目录时「移动到这里」置灰（原地移动没有意义），「复制到这里」可用；
 * - 照片和视频共用同一套面板：查看器单张、图库多选都能复制 / 移动到精选集或任意文件夹，
 *   「分享到其他应用」支持单张 / 批量（含照片与视频混选）。
 */
class ShareSheet @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        /** 弹窗高度 = 屏高的这个比例（与 MoveSheet 一致）：列表长短只影响内部滚动，卡片不伸缩 */
        private const val SHEET_HEIGHT_RATIO = 0.62f
        private const val ROW_H = 50f
    }

    /** 按下「复制到这里」：回调选中的目标目录；弹窗已开始收起 */
    var onCopy: ((File) -> Unit)? = null
    /** 按下「移动到这里」：回调选中的目标目录；弹窗已开始收起 */
    var onMove: ((File) -> Unit)? = null
    /** 点「分享到其他应用」：回调拉起系统分享 */
    var onShare: (() -> Unit)? = null
    /** 点「其他文件夹…」：回调打开目录树 */
    var onOtherFolders: (() -> Unit)? = null
    /** 收起（不管哪种收法；[closeQuietly] 显式要求不回调的除外） */
    var onClosed: (() -> Unit)? = null

    /** 已经按过按钮：防连点把同一张搬两遍，open() 时解锁 */
    private var fired = false
    /** 这一批项目当前所在的目录集合：全部都在目标目录时，「移动到这里」才置灰 */
    private var sourceDirKeys: Set<String> = emptySet()
    private var collection: List<Pair<String, File>> = emptyList()
    private var showOrganize = true
    /** 当前选中的目标目录（点一行选中；null = 还没选） */
    private var selected: File? = null

    private val scrim = View(context)
    private val card = LinearLayout(context)
    private val backBtn = GlassButton(context)
    private val title = TextView(context)
    private val organizeBox = LinearLayout(context)
    private val listBox = FrameLayout(context)
    private val scroll = BouncyScrollView(context)
    private val rows = LinearLayout(context)
    private val otherDivider = View(context)
    private val otherRow = LinearLayout(context)
    private val shareDivider = View(context)
    private val shareRow = LinearLayout(context)
    private val foot = LinearLayout(context)
    private val copyBtn = TextView(context)
    private val moveBtn = TextView(context)

    init {
        visibility = GONE
        isClickable = true
        noFocusFrame()
        clipChildren = false
        elevation = context.dp(40f)

        scrim.noFocusFrame()
        scrim.setOnClickListener { if (!fired) dismiss() }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.noFocusFrame()
        card.elevation = context.dp(26f)
        card.clipToOutline = true
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val w = context.dialogWidth(screenW, wide = true)
        val h = (screenH * SHEET_HEIGHT_RATIO).toInt()
        addView(
            card,
            LayoutParams(w, h, Gravity.CENTER).apply {
                leftMargin = context.dpi(24f)
                rightMargin = context.dpi(24f)
            }
        )

        // ---- 头一行：✕ ｜ 标题 ｜ 占位（让标题真正居中）
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.setPadding(context.dpi(14f), context.dpi(12f), context.dpi(14f), context.dpi(4f))
        backBtn.isClickable = true
        backBtn.setOnClickListener { if (!fired) dismiss() }
        backBtn.iconInset(11f)
        Press.attach(backBtn, backBtn, 0.92f)
        title.text = "分享与整理"
        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.maxLines = 1
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        head.addView(backBtn, LinearLayout.LayoutParams(context.dpi(40f), context.dpi(40f)))
        head.addView(title, LinearLayout.LayoutParams(0, context.dpi(40f), 1f))
        // 和左边按钮同宽的空位，标题才落在正中
        head.addView(View(context), LinearLayout.LayoutParams(context.dpi(40f), context.dpi(40f)))
        card.addView(head, LinearLayout.LayoutParams(-1, -2))

        // ---- 整理区：精选集文件夹列表 + 其他文件夹
        organizeBox.orientation = LinearLayout.VERTICAL
        listBox.clipChildren = true
        listBox.clipToPadding = true
        rows.orientation = LinearLayout.VERTICAL
        rows.setPadding(context.dpi(8f), 0, context.dpi(8f), 0)
        scroll.addView(rows, FrameLayout.LayoutParams(-1, -2))
        scroll.isFillViewport = false
        scroll.isVerticalScrollBarEnabled = false
        scroll.clipChildren = true
        scroll.clipToPadding = true
        listBox.addView(
            scroll,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        organizeBox.addView(
            listBox,
            LinearLayout.LayoutParams(-1, 0).apply { weight = 1f }
        )

        otherDivider.setBackgroundColor(Theme.palette.hairline)
        organizeBox.addView(
            otherDivider,
            LinearLayout.LayoutParams(-1, 1).apply {
                leftMargin = context.dpi(18f)
                rightMargin = context.dpi(18f)
                topMargin = context.dpi(4f)
            }
        )

        otherRow.orientation = LinearLayout.HORIZONTAL
        otherRow.gravity = Gravity.CENTER_VERTICAL
        otherRow.setPadding(context.dpi(18f), 0, context.dpi(16f), 0)
        otherRow.isClickable = true
        otherRow.background = rowSkin(false)
        otherRow.setOnClickListener { openOther() }
        val otherIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_folder_sf)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(Theme.palette.accent, PorterDuff.Mode.SRC_IN)
        }
        val otherLabel = TextView(context).apply {
            text = "其他文件夹…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Theme.palette.text)
            includeFontPadding = false
            maxLines = 1
        }
        val otherChev = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_left)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(Theme.palette.textFaint, PorterDuff.Mode.SRC_IN)
            rotation = 180f
        }
        otherRow.addView(otherIcon, LinearLayout.LayoutParams(context.dpi(20f), context.dpi(20f)))
        otherRow.addView(
            otherLabel,
            LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = context.dpi(13f) }
        )
        otherRow.addView(otherChev, LinearLayout.LayoutParams(context.dpi(13f), context.dpi(13f)))
        organizeBox.addView(otherRow, LinearLayout.LayoutParams(-1, context.dpi(ROW_H)))
        card.addView(
            organizeBox,
            LinearLayout.LayoutParams(-1, 0).apply { weight = 1f }
        )

        // ---- 分享区：分隔线 + 「分享到其他应用」
        shareDivider.setBackgroundColor(Theme.palette.hairline)
        card.addView(
            shareDivider,
            LinearLayout.LayoutParams(-1, 1).apply {
                leftMargin = context.dpi(18f)
                rightMargin = context.dpi(18f)
            }
        )
        shareRow.orientation = LinearLayout.HORIZONTAL
        shareRow.gravity = Gravity.CENTER_VERTICAL
        shareRow.setPadding(context.dpi(18f), 0, context.dpi(16f), 0)
        shareRow.isClickable = true
        shareRow.background = rowSkin(false)
        shareRow.setOnClickListener { shareOut() }
        val shareIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_share_light)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
        }
        val shareLabel = TextView(context).apply {
            text = "分享到其他应用"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Theme.palette.text)
            includeFontPadding = false
            maxLines = 1
        }
        val shareChev = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_left)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(Theme.palette.textFaint, PorterDuff.Mode.SRC_IN)
            rotation = 180f
        }
        shareRow.addView(shareIcon, LinearLayout.LayoutParams(context.dpi(20f), context.dpi(20f)))
        shareRow.addView(
            shareLabel,
            LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = context.dpi(13f) }
        )
        shareRow.addView(shareChev, LinearLayout.LayoutParams(context.dpi(13f), context.dpi(13f)))
        card.addView(shareRow, LinearLayout.LayoutParams(-1, context.dpi(ROW_H)))

        // ---- 底部两颗：复制到这里 / 移动到这里（同上一版 MoveSheet）
        foot.orientation = LinearLayout.HORIZONTAL
        foot.gravity = Gravity.CENTER_VERTICAL
        foot.setPadding(context.dpi(14f), context.dpi(12f), context.dpi(14f), context.dpi(14f))
        listOf(copyBtn to "复制到这里", moveBtn to "移动到这里").forEach { (b, label) ->
            b.text = label
            b.gravity = Gravity.CENTER
            b.includeFontPadding = false
            b.isClickable = true
            Press.attach(b)
        }
        copyBtn.setOnClickListener { fire(copy = true) }
        moveBtn.setOnClickListener { fire(copy = false) }
        foot.addView(
            copyBtn,
            LinearLayout.LayoutParams(0, context.dpi(46f), 1f).apply { rightMargin = context.dpi(8f) }
        )
        foot.addView(
            moveBtn,
            LinearLayout.LayoutParams(0, context.dpi(46f), 1f).apply { leftMargin = context.dpi(8f) }
        )
        card.addView(foot, LinearLayout.LayoutParams(-1, -2))
    }

    /** 行底：普通透明；选中 / 按下给一块圆角底 */
    private fun rowSkin(selected: Boolean): StateListDrawable {
        val p = Theme.palette
        val pressed = GradientDrawable().apply {
            cornerRadius = context.dp(10f)
            setColor(p.pressFill)
        }
        val normal = if (selected) {
            GradientDrawable().apply {
                cornerRadius = context.dp(10f)
                setColor(p.rowFill)
            }
        } else {
            GradientDrawable().apply { setColor(Color.TRANSPARENT) }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(widthMeasureSpec)
        if (avail > 0) {
            val cw = context.dialogWidth(avail, wide = true)
            (card.layoutParams as? LayoutParams)?.let { if (it.width != cw) it.width = cw }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    // ---------------------------------------------------------------- 打开 / 收起

    fun prepare(sourceDir: File?, imported: List<Pair<String, File>>, organize: Boolean) {
        prepare(setOfNotNull(sourceDir), imported, organize)
    }

    /** 多选版：sourceDirs = 选中项目各自所在目录；其余口径与单张一致 */
    fun prepare(sourceDirs: Set<File>, imported: List<Pair<String, File>>, organize: Boolean) {
        sourceDirKeys = sourceDirs.mapTo(HashSet()) { canon(it) }
        collection = imported
        showOrganize = organize
    }

    fun isOpen() = visibility == VISIBLE

    fun open() {
        if (visibility == VISIBLE) return
        fired = false
        selected = null
        paintSkin()
        applyOrganizeVisibility()
        rebuildRows()
        syncButtons()
        visibility = VISIBLE
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.alpha = 0f
        card.alpha = 0f
        card.scaleX = 0.94f
        card.scaleY = 0.94f
        scrim.animate().alpha(1f).setDuration(200).setInterpolator(Curves.Decel).start()
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(240)
            .setInterpolator(Curves.Spring).start()
    }

    fun dismiss() {
        if (visibility != VISIBLE) return
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.animate().alpha(0f).setDuration(180).setInterpolator(Curves.Decel).start()
        card.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(180)
            .setInterpolator(Curves.Decel)
            .withEndAction {
                visibility = GONE
                card.alpha = 1f
                card.scaleX = 1f
                card.scaleY = 1f
                onClosed?.invoke()
            }.start()
    }

    /**
     * 点完就收：不做长动画，直接淡掉。
     * @param notify 是否回调 [onClosed]（紧接着要开下一张面板时传 false，避免底栏闪一下）
     */
    fun closeQuietly(notify: Boolean = true) {
        if (visibility != VISIBLE) return
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.animate().alpha(0f).setDuration(150).start()
        card.animate().alpha(0f).setDuration(150)
            .withEndAction {
                visibility = GONE
                card.alpha = 1f
                card.scaleX = 1f
                card.scaleY = 1f
                if (notify) onClosed?.invoke()
            }.start()
    }

    /** 居中弹窗不贴边，不需要避让底部导航栏；留着接口给宿主统一调用 */
    fun setBottomInset(@Suppress("UNUSED_PARAMETER") px: Int) {
    }

    // ---------------------------------------------------------------- 皮肤

    private fun paintSkin() {
        val p = Theme.palette
        card.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(Material.RADIUS_SHEET)
            setColor(p.card)
            setStroke(context.dpi(0.7f).coerceAtLeast(1), p.hairline)
        }
        scrim.setBackgroundColor(Color.argb(p.scrim, 0, 0, 0))
        backBtn.iconRes = R.drawable.ic_close_x
        backBtn.iconTint(p.icon)
        backBtn.refreshTheme()
        backBtn.contentDescription = "关闭"
        title.setTextColor(p.textBright)

        otherDivider.setBackgroundColor(p.hairline)
        shareDivider.setBackgroundColor(p.hairline)
        otherRow.background = rowSkin(false)
        shareRow.background = rowSkin(false)
        tintStaticRow(otherRow, p.accent)
        tintStaticRow(shareRow, p.icon)
        paintButton(copyBtn)
        paintButton(moveBtn)
    }

    private fun tintStaticRow(row: LinearLayout, iconColor: Int) {
        val p = Theme.palette
        (row.getChildAt(0) as? ImageView)?.setColorFilter(iconColor, PorterDuff.Mode.SRC_IN)
        (row.getChildAt(1) as? TextView)?.setTextColor(p.text)
        (row.getChildAt(2) as? ImageView)?.setColorFilter(p.textFaint, PorterDuff.Mode.SRC_IN)
    }

    /** 移动是这一屏唯一的主按钮（蓝），复制退成同底色的次要按钮 */
    private fun paintButton(b: TextView) {
        val p = Theme.palette
        val primary = b === moveBtn
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        b.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        b.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(23f)
            when {
                !b.isEnabled -> setColor(p.cell)
                primary -> setColor(p.accent)
                else -> {
                    setColor(p.cell)
                    setStroke(1, p.hairline)
                }
            }
        }
        b.setTextColor(
            when {
                !b.isEnabled -> p.textFaint
                primary -> Color.WHITE
                else -> p.text
            }
        )
    }

    private fun applyOrganizeVisibility() {
        organizeBox.visibility = if (showOrganize) VISIBLE else GONE
        foot.visibility = if (showOrganize) VISIBLE else GONE
        shareDivider.visibility = if (showOrganize) VISIBLE else GONE
        val lp = card.layoutParams as? LayoutParams
        if (lp != null) {
            val wantH = if (showOrganize) {
                (resources.displayMetrics.heightPixels * SHEET_HEIGHT_RATIO).toInt()
            } else {
                LayoutParams.WRAP_CONTENT
            }
            if (lp.height != wantH) {
                lp.height = wantH
                card.layoutParams = lp
            }
        }
    }

    // ---------------------------------------------------------------- 列表

    private fun rebuildRows() {
        rows.removeAllViews()
        val p = Theme.palette
        val dirs = collection.filter { it.second.isDirectory }
        if (!showOrganize) return
        if (dirs.isEmpty()) {
            val hint = TextView(context).apply {
                text = "精选集中没有文件夹"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(p.textFaint)
                gravity = Gravity.CENTER
                includeFontPadding = false
            }
            rows.addView(hint, LinearLayout.LayoutParams(-1, context.dpi(56f)))
            return
        }
        dirs.forEach { (name, dir) ->
            val on = selected != null && canon(dir) == canon(selected!!)
            rows.addView(makeFolderRow(name, dir, on), LinearLayout.LayoutParams(-1, context.dpi(ROW_H)))
        }
    }

    /** 文件夹封面：优先取最新的一张图片，没有图才退回最新的视频 */
    private class Cover(val file: File, val video: Boolean)

    private fun makeFolderRow(name: String, dir: File, selected: Boolean): LinearLayout {
        val p = Theme.palette
        val kids = dir.listFiles() ?: emptyArray()
        var count = 0
        var bestImg: File? = null
        var bestImgT = Long.MIN_VALUE
        var bestVid: File? = null
        var bestVidT = Long.MIN_VALUE
        for (f in kids) {
            if (f.isDirectory) continue
            val img = PhotoLibrary.isSupported(f.name) && !PhotoLibrary.isVideoName(f.name)
            val vid = !img && PhotoLibrary.isVideoName(f.name)
            if (!img && !vid) continue
            count++
            val t = f.lastModified()
            if (img && t > bestImgT) { bestImgT = t; bestImg = f }
            if (vid && t > bestVidT) { bestVidT = t; bestVid = f }
        }
        val cover = bestImg?.let { Cover(it, false) } ?: bestVid?.let { Cover(it, true) }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpi(10f), 0, context.dpi(8f), 0)
            isClickable = true
            background = rowSkin(selected)
            setOnClickListener {
                if (fired) return@setOnClickListener
                this@ShareSheet.selected = dir
                rebuildRows()
                syncButtons()
            }
        }
        val boxSize = context.dpi(36f)
        val radius = context.dp(7f)
        val thumbBox = FrameLayout(context).apply {
            clipToOutline = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radius
                setColor(p.cell)
            }
            // 选中描边用 foreground 画：之前单独叠一层带描边的 View，OPPO 上那层描边会被画到整屏四边
            if (selected) {
                foreground = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radius
                    setColor(Color.TRANSPARENT)
                    setStroke(context.dpi(1.5f).coerceAtLeast(1), p.accent)
                }
            }
        }
        val placeholder = ImageView(context).apply {
            setImageResource(R.drawable.ic_folder_sf)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(if (selected) p.accent else p.icon, PorterDuff.Mode.SRC_IN)
        }
        thumbBox.addView(placeholder, FrameLayout.LayoutParams(context.dpi(18f), context.dpi(18f), Gravity.CENTER))
        if (cover != null) {
            val path = cover.file.absolutePath
            val coverView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                tag = path
            }
            thumbBox.addView(coverView, FrameLayout.LayoutParams(-1, -1))
            val show: (android.graphics.Bitmap) -> Unit = { b ->
                if (coverView.tag == path) {
                    coverView.setImageBitmap(b)
                    placeholder.visibility = View.GONE
                }
            }
            val u = Uri.fromFile(cover.file)
            // 解码队列有“同图只留一个请求”的去重：撞上别的调用方排在前面时我们的回调会被丢掉，
            // 所以除了请求，再轮询一下内存缓存兜底（最多 ~3s）
            fun tryShow(): Boolean {
                if (coverView.tag != path) return true
                val b = if (cover.video) VideoThumbs.cached(u) else HeifLoader.cachedThumb(u, ThumbTier.SMALL)
                if (b != null && !b.isRecycled) { show(b); return true }
                return false
            }
            if (!tryShow()) {
                var tries = 0
                fun kick() {
                    if (coverView.tag != path || placeholder.visibility != View.VISIBLE) return
                    if (cover.video) {
                        VideoThumbs.request(
                            context, u, 240,
                            wanted = { coverView.tag == path && visibility == VISIBLE },
                            priority = 0
                        ) { b -> if (b != null && !b.isRecycled) show(b) }
                    } else {
                        HeifLoader.thumbnailUnless(
                            context, u, ThumbTier.SMALL,
                            wanted = { coverView.tag == path && visibility == VISIBLE },
                            onReady = { b -> if (b != null && !b.isRecycled) show(b) },
                            priority = 0
                        )
                    }
                    if (tries++ < 14) {
                        coverView.postDelayed({
                            if (coverView.tag == path && placeholder.visibility == View.VISIBLE && !tryShow()) kick()
                        }, 220L)
                    }
                }
                kick()
            }
        }
        val tv = TextView(context).apply {
            text = name
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(if (selected) p.accent else p.text)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val cnt = TextView(context).apply {
            text = "$count 项"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(if (selected) p.accent else p.textFaint)
            includeFontPadding = false
            maxLines = 1
        }
        row.addView(thumbBox, LinearLayout.LayoutParams(boxSize, boxSize))
        row.addView(tv, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = context.dpi(12f) })
        row.addView(cnt, LinearLayout.LayoutParams(-2, -2))
        return row
    }

    private fun canon(f: File): String =
        runCatching { f.canonicalPath }.getOrNull() ?: f.absolutePath

    // ---------------------------------------------------------------- 动作

    private fun syncButtons() {
        val sel = selected
        copyBtn.isEnabled = sel != null
        // 只有这一批项目全部已经躺在目标目录里时才禁用移动；混选多个目录时仍有东西可搬
        moveBtn.isEnabled = sel != null && (sourceDirKeys.isEmpty() || sourceDirKeys.any { it != canon(sel) })
        paintButton(copyBtn)
        paintButton(moveBtn)
    }

    private fun fire(copy: Boolean) {
        if (fired) return
        val target = selected ?: return
        if (copy && !copyBtn.isEnabled) return
        if (!copy && !moveBtn.isEnabled) return
        fired = true
        copyBtn.isEnabled = false
        moveBtn.isEnabled = false
        paintButton(copyBtn)
        paintButton(moveBtn)
        closeQuietly()
        if (copy) onCopy?.invoke(target) else onMove?.invoke(target)
    }

    private fun openOther() {
        if (fired) return
        fired = true
        // 紧接着就开目录树：不回调 onClosed，避免底栏闪一下再被盖住
        closeQuietly(notify = false)
        onOtherFolders?.invoke()
    }

    private fun shareOut() {
        if (fired) return
        fired = true
        closeQuietly()
        onShare?.invoke()
    }
}
/**
 * 关掉系统默认焦点高亮框：整屏透明容器 / 卡片本身可点，点击后如果被框架塞了焦点，
 * 系统会在 View 边界画一圈半透明蓝线（整屏四边那道蓝框就是这么来的）。
 */
internal fun View.noFocusFrame() {
    isFocusable = false
    isFocusableInTouchMode = false
    defaultFocusHighlightEnabled = false
}
