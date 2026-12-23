package com.heifviewer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Environment
import android.text.InputType
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.heifviewer.R
import java.io.File

/**
 * 「分享与整理」—— 一个小型文件管理器。
 *
 * 顶层：精选集文件夹 + 「其他文件夹…」；点文件夹进入目录，顶部面包屑可跳回任意上级，
 * 右上角「新建」只在进入目录后可用；底部是复制 / 移动 / 导出（导出当前目录即目标）。
 * 所有按钮沿用全站 Press 的 Q 弹按压手感。
 */
class ShareSheet @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        private const val SHEET_HEIGHT_RATIO = 0.62f
        private const val ROW_H = 50f
    }

    var onCopy: ((File) -> Unit)? = null
    var onMove: ((File) -> Unit)? = null
    var onExport: ((File) -> Unit)? = null
    var onShare: (() -> Unit)? = null
    /** 兼容旧调用：新交互里「其他文件夹…」在面板内部进入根目录，不再回调外部的目录树 */
    var onOtherFolders: (() -> Unit)? = null
    var onClosed: (() -> Unit)? = null

    private var fired = false
    private var sourceDirKeys: Set<String> = emptySet()
    private var collection: List<Pair<String, File>> = emptyList()
    private var showOrganize = true

    /** null = 顶层（精选集文件夹列表）；否则是一个真实目录 */
    private var cur: File? = null

    private val storageRoot: File = Environment.getExternalStorageDirectory()

    private val scrim = View(context)
    private val card = LinearLayout(context)
    private val backBtn = GlassButton(context)
    private val title = TextView(context)
    private val newBtn = TextView(context)

    private val crumbBox = FrameLayout(context)
    private val crumbScroll = HorizontalScrollView(context)
    private val crumbRow = LinearLayout(context)
    private val crumbFade = View(context)

    private val listBox = FrameLayout(context)
    private val scroll = BouncyScrollView(context)
    private val rows = LinearLayout(context)

    private val shareDivider = View(context)
    private val shareRow = LinearLayout(context)

    private val foot = LinearLayout(context)
    private val copyBtn = TextView(context)
    private val moveBtn = TextView(context)
    private val exportBtn = TextView(context)

    /** 新建文件夹的小卡，和 MoveSheet 同一套做法 */
    private val newDim = View(context)
    private val newCard = LinearLayout(context)
    private val newInput = EditText(context)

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

        // ---- 顶栏：左关闭/返回 ｜ 居中标题 ｜ 右「新建」胶囊
        val header = FrameLayout(context)
        backBtn.isClickable = true
        backBtn.setOnClickListener { handleBack() }
        backBtn.iconInset(11f)
        Press.attach(backBtn, backBtn, 0.92f)
        header.addView(
            backBtn,
            FrameLayout.LayoutParams(context.dpi(40f), context.dpi(40f), Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { leftMargin = context.dpi(14f) }
        )

        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.MIDDLE
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        header.addView(
            title,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.dpi(40f), Gravity.CENTER_VERTICAL)
                .apply {
                    leftMargin = context.dpi(80f)
                    rightMargin = context.dpi(80f)
                }
        )

        newBtn.text = "新建"
        newBtn.gravity = Gravity.CENTER
        newBtn.includeFontPadding = false
        newBtn.maxLines = 1
        newBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        newBtn.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        newBtn.setPadding(context.dpi(13f), 0, context.dpi(13f), 0)
        newBtn.isClickable = true
        newBtn.setOnClickListener { askNewFolder() }
        Press.attach(newBtn, newBtn, 0.92f)
        header.addView(
            newBtn,
            FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.dpi(40f), Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { rightMargin = context.dpi(14f) }
        )
        card.addView(header, LinearLayout.LayoutParams(-1, context.dpi(56f)))

        // ---- 面包屑：单行横向滚动，长路径默认滚到最右，左侧淡出提示还能回滑
        crumbBox.visibility = GONE
        crumbRow.orientation = LinearLayout.HORIZONTAL
        crumbRow.gravity = Gravity.CENTER_VERTICAL
        crumbScroll.isHorizontalScrollBarEnabled = false
        crumbScroll.overScrollMode = View.OVER_SCROLL_NEVER
        crumbScroll.clipToPadding = false
        crumbScroll.setPadding(context.dpi(17f), 0, context.dpi(17f), 0)
        crumbScroll.addView(crumbRow, FrameLayout.LayoutParams(-2, -2))
        crumbBox.addView(
            crumbScroll,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        crumbFade.visibility = GONE
        crumbBox.addView(
            crumbFade,
            FrameLayout.LayoutParams(context.dpi(26f), LayoutParams.MATCH_PARENT, Gravity.START)
        )
        crumbScroll.setOnScrollChangeListener { _, scrollX, _, _, _ ->
            crumbFade.visibility = if (scrollX > 2) VISIBLE else GONE
        }
        card.addView(crumbBox, LinearLayout.LayoutParams(-1, context.dpi(34f)))

        // ---- 文件列表
        listBox.clipChildren = true
        listBox.clipToPadding = true
        rows.orientation = LinearLayout.VERTICAL
        rows.setPadding(0, context.dpi(2f), 0, context.dpi(6f))
        scroll.addView(rows, FrameLayout.LayoutParams(-1, -2))
        scroll.isFillViewport = false
        scroll.isVerticalScrollBarEnabled = false
        scroll.clipChildren = true
        scroll.clipToPadding = true
        listBox.addView(
            scroll,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        card.addView(
            listBox,
            LinearLayout.LayoutParams(-1, 0).apply { weight = 1f }
        )

        // ---- 分享到其他应用（保持原独立行）
        shareDivider.setBackgroundColor(Theme.palette.hairline)
        card.addView(shareDivider, LinearLayout.LayoutParams(-1, 1))
        shareRow.orientation = LinearLayout.HORIZONTAL
        shareRow.gravity = Gravity.CENTER_VERTICAL
        shareRow.setPadding(context.dpi(18f), 0, context.dpi(16f), 0)
        shareRow.isClickable = true
        shareRow.background = rowSkin()
        shareRow.setOnClickListener { shareOut() }
        val shareIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_share_light)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(Theme.palette.icon, PorterDuff.Mode.SRC_IN)
        }
        val shareLabel = TextView(context).apply {
            text = "分享到其他应用"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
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

        // ---- 底部：复制 | 移动（蓝）  下面单独一整排：导出 JPG / HDR
        foot.orientation = LinearLayout.VERTICAL
        foot.setPadding(context.dpi(14f), context.dpi(4f), context.dpi(14f), context.dpi(16f))
        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        listOf(copyBtn to "复制", moveBtn to "移动", exportBtn to "导出 JPG / HDR").forEach { (b, label) ->
            b.text = label
            b.gravity = Gravity.CENTER
            b.includeFontPadding = false
            b.isSingleLine = true
            b.isClickable = true
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            b.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            Press.attach(b)
        }
        copyBtn.setOnClickListener { fire(Action.COPY) }
        moveBtn.setOnClickListener { fire(Action.MOVE) }
        exportBtn.setOnClickListener { fire(Action.EXPORT) }
        actionRow.addView(
            copyBtn,
            LinearLayout.LayoutParams(0, context.dpi(46f), 1f).apply { rightMargin = context.dpi(4f) }
        )
        actionRow.addView(
            moveBtn,
            LinearLayout.LayoutParams(0, context.dpi(46f), 1f).apply { leftMargin = context.dpi(4f) }
        )
        foot.addView(actionRow, LinearLayout.LayoutParams(-1, context.dpi(46f)))
        foot.addView(
            exportBtn,
            LinearLayout.LayoutParams(-1, context.dpi(46f)).apply { topMargin = context.dpi(10f) }
        )
        card.addView(foot, LinearLayout.LayoutParams(-1, -2))

        // ---- 新建文件夹小卡（延迟构建）
        newDim.visibility = GONE
        newDim.isClickable = true
        newDim.setOnClickListener { hideNew() }
        addView(newDim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        newCard.orientation = LinearLayout.VERTICAL
        newCard.visibility = GONE
        newCard.isClickable = true
        newDim.elevation = context.dp(28f)
        newCard.elevation = context.dp(30f)
        newCard.clipToOutline = true
        val nw = context.dialogWidth(screenW)
        addView(newCard, LayoutParams(nw, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(widthMeasureSpec)
        if (avail > 0) {
            val cw = context.dialogWidth(avail, wide = true)
            (card.layoutParams as? LayoutParams)?.let { if (it.width != cw) it.width = cw }
            val nw = context.dialogWidth(avail)
            (newCard.layoutParams as? LayoutParams)?.let { if (it.width != nw) it.width = nw }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    // ---------------------------------------------------------------- 打开 / 收起

    fun prepare(sourceDir: File?, imported: List<Pair<String, File>>, organize: Boolean) {
        prepare(setOfNotNull(sourceDir), imported, organize)
    }

    fun prepare(sourceDirs: Set<File>, imported: List<Pair<String, File>>, organize: Boolean) {
        sourceDirKeys = sourceDirs.mapTo(HashSet()) { canon(it) }
        collection = imported
        showOrganize = organize
    }

    fun isOpen() = visibility == VISIBLE

    /** 返回键：先收新建小卡，再退上一级，最后才关面板。返回 true 表示这次返回已被消费。 */
    fun handleBack(): Boolean {
        if (visibility != VISIBLE) return false
        if (newCard.visibility == View.VISIBLE) {
            hideNew()
            return true
        }
        if (cur != null) {
            goUp()
            return true
        }
        dismiss()
        return true
    }

    fun open() {
        if (visibility == VISIBLE) return
        cur = null
        fired = false
        paintSkin()
        applyOrganize()
        rebuildRows()
        scroll.scrollTo(0, 0)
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
        if (newCard.visibility == View.VISIBLE) {
            hideNew()
            return
        }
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

    /** 居中弹窗不贴边；接口留给宿主统一调用 */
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
        title.setTextColor(p.textBright)

        shareDivider.setBackgroundColor(p.hairline)
        shareRow.background = rowSkin()
        (shareRow.getChildAt(0) as? ImageView)?.setColorFilter(p.icon, PorterDuff.Mode.SRC_IN)
        (shareRow.getChildAt(1) as? TextView)?.setTextColor(p.text)
        (shareRow.getChildAt(2) as? ImageView)?.setColorFilter(p.textFaint, PorterDuff.Mode.SRC_IN)

        crumbFade.background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(p.card, Color.argb(0, Color.red(p.card), Color.green(p.card), Color.blue(p.card)))
        )
        paintButton(copyBtn)
        paintButton(moveBtn)
        paintButton(exportBtn)
    }

    private fun paintButton(b: TextView) {
        val p = Theme.palette
        val primary = b === moveBtn
        b.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(23f)
            setColor(
                when {
                    !b.isEnabled -> p.cell
                    primary -> p.accent
                    else -> p.cell
                }
            )
        }
        b.setTextColor(
            when {
                !b.isEnabled -> p.textFaint
                primary -> Color.WHITE
                else -> p.text
            }
        )
    }

    private fun paintNewBtn() {
        val p = Theme.palette
        val on = cur != null
        newBtn.isEnabled = on
        newBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(20f)
            setColor(p.cell)
        }
        newBtn.setTextColor(if (on) p.accent else p.textFaint)
    }

    private fun applyOrganize() {
        val show = showOrganize
        listBox.visibility = if (show) VISIBLE else GONE
        foot.visibility = if (show) VISIBLE else GONE
        shareDivider.visibility = if (show) VISIBLE else GONE
        if (!show) crumbBox.visibility = GONE
        newBtn.visibility = if (show) VISIBLE else GONE
        val lp = card.layoutParams as? LayoutParams
        if (lp != null) {
            val wantH = if (show) {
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

    private fun rowSkin(selected: Boolean = false): StateListDrawable {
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

    // ---------------------------------------------------------------- 目录 / 列表

    private fun rebuildRows() {
        rows.removeAllViews()
        val p = Theme.palette
        val inside = cur
        if (inside == null) {
            val dirs = collection.filter { it.second.isDirectory }
            dirs.forEach { (name, dir) ->
                rows.addView(makeFolderRow(name, dir, showCount = true), LinearLayout.LayoutParams(-1, context.dpi(ROW_H)))
            }
            if (dirs.isEmpty()) {
                val hint = TextView(context).apply {
                    text = "精选集中没有文件夹"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(p.textFaint)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }
                rows.addView(hint, LinearLayout.LayoutParams(-1, context.dpi(56f)))
            }
            val line = View(context).apply { setBackgroundColor(p.hairline) }
            rows.addView(
                line,
                LinearLayout.LayoutParams(-1, 1).apply {
                    leftMargin = context.dpi(18f)
                    rightMargin = context.dpi(18f)
                    topMargin = context.dpi(4f)
                    bottomMargin = context.dpi(4f)
                }
            )
            rows.addView(makeOtherRow(), LinearLayout.LayoutParams(-1, context.dpi(ROW_H)))
        } else {
            val subs = inside.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
                ?: emptyList()
            subs.forEach { d ->
                rows.addView(makeFolderRow(d.name, d, showCount = false), LinearLayout.LayoutParams(-1, context.dpi(ROW_H)))
            }
            if (subs.isEmpty()) {
                val hint = TextView(context).apply {
                    text = "没有子文件夹"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(p.textFaint)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }
                rows.addView(hint, LinearLayout.LayoutParams(-1, context.dpi(56f)))
            }
        }
        updateChrome()
        syncButtons()
    }

    private fun makeFolderRow(name: String, dir: File, showCount: Boolean): LinearLayout {
        val p = Theme.palette
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpi(18f), 0, context.dpi(16f), 0)
            isClickable = true
            background = rowSkin()
            setOnClickListener { if (!fired) go(dir) }
        }
        val ic = ImageView(context).apply {
            setImageResource(R.drawable.ic_folder_sf)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(p.accent, PorterDuff.Mode.SRC_IN)
        }
        val tv = TextView(context).apply {
            text = name
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(p.text)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val chev = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_left)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(p.textFaint, PorterDuff.Mode.SRC_IN)
            rotation = 180f
        }
        row.addView(ic, LinearLayout.LayoutParams(context.dpi(22f), context.dpi(22f)))
        row.addView(
            tv,
            LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = context.dpi(13f) }
        )
        if (showCount) {
            val cnt = TextView(context).apply {
                text = "${countMedia(dir)} 项"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(p.textFaint)
                includeFontPadding = false
                maxLines = 1
            }
            row.addView(cnt, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = context.dpi(5f) })
        }
        row.addView(chev, LinearLayout.LayoutParams(context.dpi(13f), context.dpi(13f)))
        return row
    }

    private fun makeOtherRow(): LinearLayout {
        val p = Theme.palette
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpi(18f), 0, context.dpi(16f), 0)
            isClickable = true
            background = rowSkin()
            setOnClickListener { if (!fired) go(storageRoot) }
        }
        val ic = ImageView(context).apply {
            setImageResource(R.drawable.ic_folder_sf)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(p.accent, PorterDuff.Mode.SRC_IN)
        }
        val label = TextView(context).apply {
            text = "其他文件夹…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(p.text)
            includeFontPadding = false
            maxLines = 1
        }
        val chev = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_left)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(p.textFaint, PorterDuff.Mode.SRC_IN)
            rotation = 180f
        }
        row.addView(ic, LinearLayout.LayoutParams(context.dpi(22f), context.dpi(22f)))
        row.addView(
            label,
            LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = context.dpi(13f) }
        )
        row.addView(chev, LinearLayout.LayoutParams(context.dpi(13f), context.dpi(13f)))
        return row
    }

    private fun countMedia(dir: File): Int {
        var count = 0
        val kids = dir.listFiles() ?: return 0
        for (f in kids) {
            if (f.isDirectory) continue
            if (PhotoLibrary.isSupported(f.name) || PhotoLibrary.isVideoName(f.name)) count++
        }
        return count
    }

    private fun updateChrome() {
        val p = Theme.palette
        val inside = cur
        val atTop = inside == null
        title.text = when {
            atTop -> "分享与整理"
            inside!!.absolutePath == storageRoot.absolutePath -> "所有文件"
            else -> inside.name
        }
        backBtn.iconRes = if (atTop) R.drawable.ic_close_x else R.drawable.ic_chevron_left
        backBtn.iconTint(p.icon)
        backBtn.refreshTheme()
        backBtn.contentDescription = if (atTop) "关闭" else "上一级"
        paintNewBtn()
        buildCrumbs(inside)
    }

    /**
     * 面包屑：从「所有文件」到当前目录，上级蓝色可点直接跳转，当前层灰色不可点；
     * 路径很长时单行横向滚动，并自动滚到最右让当前目录可见。
     */
    private fun buildCrumbs(inside: File?) {
        val p = Theme.palette
        crumbRow.removeAllViews()
        if (inside == null || inside.absolutePath == storageRoot.absolutePath) {
            crumbBox.visibility = GONE
            return
        }
        val chain = ArrayList<File>()
        var f: File? = inside
        val rootPath = storageRoot.absolutePath
        while (f != null && f.absolutePath.startsWith(rootPath)) {
            chain.add(0, f)
            if (f.absolutePath == rootPath) break
            f = f.parentFile
        }
        if (chain.isEmpty()) {
            crumbBox.visibility = GONE
            return
        }
        crumbBox.visibility = VISIBLE
        val accent = p.accent
        val linkBg = Color.argb((0.085f * 255).toInt(), Color.red(accent), Color.green(accent), Color.blue(accent))
        chain.forEachIndexed { i, dir ->
            val label = if (dir.absolutePath == rootPath) "所有文件" else dir.name
            val last = i == chain.lastIndex
            val tv = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                includeFontPadding = false
                maxLines = 1
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dpi(4f), context.dpi(2f), context.dpi(4f), context.dpi(2f))
                if (last) {
                    setTextColor(p.textDim)
                } else {
                    setTextColor(p.accent)
                    background = GradientDrawable().apply {
                        cornerRadius = context.dp(5f)
                        setColor(linkBg)
                    }
                    isClickable = true
                    setOnClickListener { if (!fired) go(dir) }
                }
            }
            crumbRow.addView(
                tv,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                    .apply { gravity = Gravity.CENTER_VERTICAL }
            )
            if (!last) {
                val sep = TextView(context).apply {
                    text = "›"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    includeFontPadding = false
                    setTextColor(p.textFaint)
                    gravity = Gravity.CENTER
                }
                crumbRow.addView(
                    sep,
                    LinearLayout.LayoutParams(context.dpi(14f), context.dpi(24f))
                )
            }
        }
        crumbScroll.post {
            crumbScroll.fullScroll(View.FOCUS_RIGHT)
            crumbFade.visibility = if (crumbScroll.scrollX > 2) VISIBLE else GONE
        }
    }

    private fun canon(f: File): String =
        runCatching { f.canonicalPath }.getOrNull() ?: f.absolutePath

    private fun go(d: File) {
        if (fired) return
        cur = d
        rebuildRows()
        scroll.scrollTo(0, 0)
    }

    private fun goUp() {
        val c = cur ?: return
        val rootPath = storageRoot.absolutePath
        if (c.absolutePath == rootPath) {
            cur = null
            rebuildRows()
            scroll.scrollTo(0, 0)
            return
        }
        val parent = c.parentFile
        if (parent != null && c.absolutePath.startsWith(rootPath) && parent.absolutePath.startsWith(rootPath)) {
            go(parent)
        } else {
            cur = null
            rebuildRows()
            scroll.scrollTo(0, 0)
        }
    }

    // ---------------------------------------------------------------- 动作

    private enum class Action { COPY, MOVE, EXPORT }

    private fun syncButtons() {
        val here = cur
        val hereKey = here?.let { canon(it) }
        val inside = here != null
        copyBtn.isEnabled = inside
        moveBtn.isEnabled = inside && (sourceDirKeys.isEmpty() || sourceDirKeys.any { it != hereKey })
        exportBtn.isEnabled = inside
        paintButton(copyBtn)
        paintButton(moveBtn)
        paintButton(exportBtn)
    }

    private fun fire(action: Action) {
        if (fired) return
        val target = cur ?: return
        when (action) {
            Action.COPY -> if (!copyBtn.isEnabled) return
            Action.MOVE -> if (!moveBtn.isEnabled) return
            Action.EXPORT -> if (!exportBtn.isEnabled) return
        }
        fired = true
        copyBtn.isEnabled = false
        moveBtn.isEnabled = false
        exportBtn.isEnabled = false
        paintButton(copyBtn)
        paintButton(moveBtn)
        paintButton(exportBtn)
        closeQuietly()
        when (action) {
            Action.COPY -> onCopy?.invoke(target)
            Action.MOVE -> onMove?.invoke(target)
            Action.EXPORT -> onExport?.invoke(target)
        }
    }

    private fun shareOut() {
        if (fired) return
        fired = true
        closeQuietly()
        onShare?.invoke()
    }

    // ---------------------------------------------------------------- 新建文件夹

    private fun askNewFolder() {
        val dir = cur ?: return
        if (fired) return
        if (newCard.childCount == 0) buildNewCard()
        newInput.setText("")
        newDim.alpha = 0f
        newDim.visibility = View.VISIBLE
        newCard.alpha = 0f
        newCard.scaleX = 0.94f
        newCard.scaleY = 0.94f
        newCard.visibility = View.VISIBLE
        newDim.animate().alpha(1f).setDuration(160).start()
        newCard.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200)
            .setInterpolator(Curves.Spring).start()
        newInput.requestFocus()
        newInput.post {
            val im = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            im?.showSoftInput(newInput, InputMethodManager.SHOW_IMPLICIT)
        }
        setOnApplyWindowInsetsListener { _, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
                newCard.translationY = -ime / 2f
            }
            insets
        }
        // dir 只用于校验当前确实在目录里
        if (!dir.isDirectory) hideNew()
    }

    private fun hideNew() {
        if (newCard.visibility != View.VISIBLE) return
        val im = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        im?.hideSoftInputFromWindow(newInput.windowToken, 0)
        newDim.animate().alpha(0f).setDuration(140).start()
        newCard.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(160)
            .withEndAction {
                newCard.visibility = GONE
                newDim.visibility = GONE
                newCard.translationY = 0f
            }.start()
    }

    private fun buildNewCard() {
        val p = Theme.palette
        newDim.setBackgroundColor(Color.argb(0x80, 0, 0, 0))
        newCard.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(22f)
            setColor(p.card)
            setStroke(1, p.hairline)
        }
        val t = TextView(context).apply {
            text = "新建文件夹"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(p.textBright)
            includeFontPadding = false
            gravity = Gravity.CENTER
        }
        newCard.addView(t, LinearLayout.LayoutParams(-1, context.dpi(56f)))

        newInput.hint = "文件夹名称"
        newInput.isSingleLine = true
        newInput.inputType = InputType.TYPE_CLASS_TEXT
        newInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        newInput.includeFontPadding = false
        newInput.setTextColor(p.textBright)
        newInput.setHintTextColor(p.textFaint)
        newInput.setPadding(context.dpi(12f), 0, context.dpi(12f), 0)
        newInput.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(10f)
            setColor(p.cell)
        }
        newCard.addView(
            newInput,
            LinearLayout.LayoutParams(-1, context.dpi(42f)).apply {
                leftMargin = context.dpi(18f)
                rightMargin = context.dpi(18f)
            }
        )

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(0, context.dpi(8f), context.dpi(8f), context.dpi(8f))
        }
        val cancel = TextView(context).apply {
            text = "取消"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(p.textDim)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            setPadding(context.dpi(16f), 0, context.dpi(16f), 0)
            Press.attach(this)
            setOnClickListener { hideNew() }
        }
        val ok = TextView(context).apply {
            text = "新建"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(p.accent)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            setPadding(context.dpi(16f), 0, context.dpi(16f), 0)
            Press.attach(this)
            setOnClickListener { commitNew() }
        }
        bar.addView(cancel, LinearLayout.LayoutParams(-2, context.dpi(44f)))
        bar.addView(ok, LinearLayout.LayoutParams(-2, context.dpi(44f)))
        newCard.addView(bar, LinearLayout.LayoutParams(-1, -2))
    }

    private fun commitNew() {
        val dir = cur ?: return
        val name = newInput.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(context, "请输入名称", Toast.LENGTH_SHORT).show()
            return
        }
        val dest = File(dir, name)
        when {
            dest.exists() -> Toast.makeText(context, "名称已存在", Toast.LENGTH_SHORT).show()
            dest.mkdirs() -> {
                hideNew()
                fired = false
                go(dest)
            }
            else -> Toast.makeText(context, "无法创建：此位置没有写入权限", Toast.LENGTH_SHORT).show()
        }
    }
}
/**
 * 关掉系统默认焦点高亮框：整屏透明容器 / 卡片本身可点，点击后如果被框架塞了焦点，
 * 系统会在 View 边界画一圈半透明蓝线。
 */
internal fun View.noFocusFrame() {
    isFocusable = false
    isFocusableInTouchMode = false
    defaultFocusHighlightEnabled = false
}
