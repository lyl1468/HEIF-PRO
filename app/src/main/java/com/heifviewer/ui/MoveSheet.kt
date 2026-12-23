package com.heifviewer.ui

import android.content.Context
import android.graphics.Color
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
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.heifviewer.R
import java.io.File

/**
 * 「添加到精选集」的目录卡 —— 居中弹窗，选好目标再决定移动还是复制。
 *
 * 两层：
 *
 * ```
 *  第一层  ✕   添加到精选集              ← 只有进了文件夹才有"新建"
 *         sony HIF            ›
 *         莫文蔚               ›
 *         全部文件             ›        ← 这一行才是入口，不再把根目录的子文件夹全摊开
 *
 *  第二层  ‹   Download        新建
 *         全部文件 › Download
 *         (只有子文件夹)
 * ```
 *
 * 底部两颗蓝色按钮：**移动到此处** / **复制到此处**。停在这一批照片原本的目录时
 * 移动是灰的（原地移动没意义），复制始终可用。点卡片外面 = 关闭。
 */
class MoveSheet @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        /** 弹窗高度 = 屏高的这个比例：进目录、行数变多都不再伸缩 */
        private const val SHEET_HEIGHT_RATIO = 0.62f
    }

    /** 按下「移动到此处」：回调当前层目录 */
    var onMove: ((File) -> Unit)? = null
    /** 按下「复制到此处」：回调当前层目录 */
    var onCopy: ((File) -> Unit)? = null
    /** 收起（不管哪种收法）：外面靠这个把浮层重新亮起来 */
    var onClosed: (() -> Unit)? = null
    /** 在这里新建了一个文件夹：外面负责把它登记进精选集（别再让用户自己去找一遍） */
    var onNewFolder: ((File) -> Unit)? = null
    /**
     * 打开时直接落到「所有文件」根层（跳过精选集那层）：
     * 查看器的分享面板点「其他文件夹…」进来时用，用户要的就是挑任意目录。
     */
    var startAtRoot: Boolean = false

    /** 已经按过按钮：手势一快能把同一批搬两遍，锁一次，open() 时解锁 */
    private var fired = false

    private val scrim = View(context)
    private val card = GlassCard(context)
    private val backBtn = GlassButton(context)
    private val title = TextView(context)
    private val newBtn = GlassButton(context)
    private val crumbScroll = android.widget.HorizontalScrollView(context)
    private val crumbRow = LinearLayout(context)
    private val scroll = BouncyScrollView(context)
    private val rows = LinearLayout(context)
    /** 第一层固定在最下面的「全部文件」：分隔线 + 一行。不跟着上面的相簿列表滚 */
    private val allBlock = LinearLayout(context)
    private val allRow = LinearLayout(context)
    private val moveBtn = DialogButton(context)
    private val copyBtn = DialogButton(context)

    /** 新建文件夹的小卡：自己画一层，不借系统对话框（那套跟相册的两套皮肤对不上） */
    private val newDim = View(context)
    private val newCard = GlassCard(context)
    private val newInput = EditText(context)

    /** "所有文件"的根 */
    private val storageRoot: File = Environment.getExternalStorageDirectory()

    /**
     * 现在在哪一层。
     * `null` = 第一层（精选集里的文件夹 + 「全部文件」入口）；否则就是一个真实目录。
     */
    private var cur: File? = null

    /** 这个精选集里登记的文件夹（已去重、去嵌套） */
    private var collection: List<Pair<String, File>> = emptyList()
    /** 这一批照片现在各自躺在哪些目录（移动时"已经在目标里"的要跳过） */
    private var sourceDirs: Set<String> = emptySet()

    init {
        visibility = GONE
        isClickable = true
        noFocusFrame()
        clipChildren = false

        // 只认"点一下"：普通 View 收到 DOWN+UP 就当点击，手指划过去也会把卡关掉
        var downY = 0f
        scrim.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> downY = e.rawY
                android.view.MotionEvent.ACTION_UP ->
                    if (kotlin.math.abs(e.rawY - downY) < context.dp(12f)) dismiss()
            }
            true
        }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 整层抬到最高：底栏胶囊 / 垃圾桶的阴影比这张卡高，不抬就会压在蓝色按钮上
        elevation = context.dp(40f)

        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.noFocusFrame()
        card.elevation = context.dp(26f)
        card.clipChildren = false
        card.clipToPadding = false
        val screenW = resources.displayMetrics.widthPixels
        val w = context.dialogWidth(screenW, wide = true)
        // 高度锁死成屏高的固定比例：列表长短只影响内部滚动，卡片本身不跟着伸缩
        val h = (resources.displayMetrics.heightPixels * SHEET_HEIGHT_RATIO).toInt()
        addView(
            card,
            LayoutParams(w, h, Gravity.CENTER).apply {
                leftMargin = context.dpi(24f)
                rightMargin = context.dpi(24f)
            }
        )

        // ---- 头一行：‹ ｜ 居中标题 ｜ 新建
        // 和 ShareSheet 同一套：36dp 小按钮 + 四边 12dp 等边距，不再贴圆角做共圆心。
        val head = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        backBtn.isClickable = true
        backBtn.setOnClickListener { if (cur == null) dismiss() else goUp() }
        backBtn.iconInset(9f)
        Press.attach(backBtn, ButtonKind.SMALL)
        head.addView(
            backBtn,
            FrameLayout.LayoutParams(context.btnH(ButtonKind.SMALL), context.btnH(ButtonKind.SMALL), Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { leftMargin = context.dpi(12f) }
        )
        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        title.maxLines = 1
        title.ellipsize = TextUtils.TruncateAt.MIDDLE
        head.addView(
            title,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, context.btnH(ButtonKind.SMALL), Gravity.CENTER_VERTICAL)
                .apply {
                    leftMargin = context.dpi(80f)
                    rightMargin = context.dpi(80f)
                }
        )
        newBtn.isClickable = true
        newBtn.minimumWidth = context.dpi(64f)
        newBtn.setPadding(context.dpi(14f), 0, context.dpi(14f), 0)
        newBtn.setOnClickListener { askNewFolder() }
        Press.attach(newBtn, ButtonKind.SMALL)
        head.addView(
            newBtn,
            FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, context.btnH(ButtonKind.SMALL), Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { rightMargin = context.dpi(12f) }
        )
        card.addView(head, LinearLayout.LayoutParams(-1, context.dpi(12f + ButtonKind.SMALL.heightDp + 12f)))

        crumbRow.orientation = LinearLayout.HORIZONTAL
        crumbRow.gravity = Gravity.CENTER_VERTICAL
        crumbScroll.isHorizontalScrollBarEnabled = false
        crumbScroll.overScrollMode = View.OVER_SCROLL_NEVER
        crumbScroll.addView(crumbRow, FrameLayout.LayoutParams(-2, -2))
        crumbScroll.setPadding(context.dpi(18f), 0, context.dpi(18f), context.dpi(4f))
        card.addView(crumbScroll, LinearLayout.LayoutParams(-1, context.dpi(34f)))

        rows.orientation = LinearLayout.VERTICAL
        rows.setPadding(0, context.dpi(4f), 0, context.dpi(8f))
        scroll.addView(rows, FrameLayout.LayoutParams(-1, -2))
        scroll.isFillViewport = false
        scroll.clipToPadding = false
        card.addView(
            scroll,
            LinearLayout.LayoutParams(-1, 0).apply { weight = 1f }
        )

        allBlock.orientation = LinearLayout.VERTICAL
        allBlock.visibility = View.GONE
        // 高度写死一行 + 1px 线：它是钉在列表下面的，不能跟着列表一起被压
        card.addView(allBlock, LinearLayout.LayoutParams(-1, context.dpi(51f)))

        // ---- 底部两颗：移动到此处 / 复制到此处（统一 50dp 大按钮，高度由组件锁死）
        val foot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpi(14f), context.dpi(12f), context.dpi(14f), context.dpi(14f))
            clipChildren = false
            clipToPadding = false
        }
        moveBtn.text = "移动到这里"
        copyBtn.text = "复制到这里"
        moveBtn.variant = DialogButton.Variant.PRIMARY
        copyBtn.variant = DialogButton.Variant.SECONDARY
        moveBtn.setOnClickListener { fire(true) }
        copyBtn.setOnClickListener { fire(false) }
        // 左边复制、右边移动（移动是主操作，落在拇指更好够的右侧）
        foot.addView(
            copyBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = context.dpi(8f) }
        )
        foot.addView(
            moveBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = context.dpi(8f) }
        )
        card.addView(foot, LinearLayout.LayoutParams(-1, -2))

        // ---- 新建文件夹：一张更小的居中卡，压在这张卡上面
        newDim.visibility = GONE
        newDim.setOnClickListener { hideNew() }
        addView(newDim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        newCard.orientation = LinearLayout.VERTICAL
        newCard.visibility = GONE
        newDim.elevation = context.dp(28f)
        newCard.elevation = context.dp(30f)
        newCard.clipChildren = false
            newCard.clipToPadding = false
        newCard.isClickable = true
        val nw = context.dialogWidth(screenW)
        addView(newCard, LayoutParams(nw, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(widthMeasureSpec)
        if (avail > 0) {
            val cw = context.dialogWidth(avail, wide = true)
            (card.layoutParams as? LayoutParams)?.let {
                if (it.width != cw) it.width = cw
            }
            val nw = context.dialogWidth(avail)
            (newCard.layoutParams as? LayoutParams)?.let {
                if (it.width != nw) it.width = nw
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    // ---------------------------------------------------------------- 打开 / 收起

    /**
     * @param sourceDirs 这批文件现在各自所在的目录（绝对路径）
     * @param imported 这个精选集登记的文件夹（已去重、去嵌套）
     */
    fun prepare(sourceDirs: Set<String>, imported: List<Pair<String, File>>) {
        this.sourceDirs = sourceDirs
        this.collection = imported
    }

    fun isOpen() = visibility == VISIBLE

    fun open() {
        if (visibility == VISIBLE) return
        cur = if (startAtRoot) storageRoot else null
        fired = false
        paintSkin()
        rebuildRows()
        scroll.scrollTo(0, 0)
        card.attachBackdrop(parent as? ViewGroup, exclude = this)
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
                card.releaseBackdrop()
                newCard.releaseBackdrop()
                onClosed?.invoke()
            }.start()
    }

    /** 搬完 / 被别处关掉：不滑出，直接淡掉 */
    fun closeQuietly() {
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
                card.releaseBackdrop()
                newCard.releaseBackdrop()
                onClosed?.invoke()
            }.start()
    }

    // ---------------------------------------------------------------- 皮肤

    private fun paintSkin() {
        val p = Theme.palette
        card.applyGlassSkin(Material.RADIUS_SHEET)
        scrim.setBackgroundColor(Color.argb(p.scrim, 0, 0, 0))

        backBtn.iconRes = if (cur == null) R.drawable.ic_close_x else R.drawable.ic_chevron_left
        backBtn.iconTint(p.icon)
        backBtn.refreshTheme()
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        title.setTextColor(p.textBright)
        newBtn.text = "新建"
        newBtn.labelColor = p.accent
        newBtn.refreshTheme()
        paintButton(moveBtn)
        paintButton(copyBtn)
    }

    /** 操作按钮与删除确认弹窗一致：玻璃胶囊；移动用蓝字强调，复制用主字色 */
    private fun paintButton(b: DialogButton) {
        val p = Theme.palette
        b.textTint = if (b === moveBtn) p.accent else p.textBright
        b.variant = DialogButton.Variant.GLASS
        b.alpha = if (b.isEnabled) 1f else 0.35f
        b.applySkin()
    }

    // ---------------------------------------------------------------- 目录

    private fun goUp() {
        val c = cur ?: return
        if (c.absolutePath == storageRoot.absolutePath) {
            // 从「所有文件」根退回精选集那一层；直接落在根层的（从分享面板进来）就收起
            if (startAtRoot) dismiss() else cur = null
            if (!startAtRoot) rebuildRows()
            return
        }
        go(c.parentFile ?: storageRoot)
    }

    private fun go(d: File) {
        cur = d
        rebuildRows()
        scroll.scrollTo(0, 0)
    }

    private fun rebuildRows() {
        val p = Theme.palette
        rows.removeAllViews()
        // 底部那块只建一次的话，切换深浅色后会残留上一套配色，这里每次重建；
        // allRow 是复用字段，也要清子视图，否则每次重建都往里再塞一套图标文字
        allBlock.removeAllViews()
        allRow.removeAllViews()
        val atList = cur == null

        if (atList) {
            // 精选集里摆着哪几张文件夹卡，这里就列哪几个 —— 图标用相簿那一枚（堆叠的相片）
            collection.filter { it.second.isDirectory }.forEach { (name, dir) ->
                addRow(R.drawable.ic_photo_stack, name, chevron = true) { go(dir) }
            }
            if (collection.isEmpty()) {
                val hint = TextView(context).apply {
                    text = "精选集中没有文件夹"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(p.textFaint)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }
                rows.addView(hint, LinearLayout.LayoutParams(-1, context.dpi(56f)))
            }
            buildAllFilesBlock()
        } else {
            val c = cur!!
            val subs = c.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
                ?: emptyList()
            // 和「全部文件」同一枚文件夹符号，只是颜色跟普通行一样（灰），不抢主入口的蓝
            subs.forEach { d -> addRow(R.drawable.ic_folder_sf, d.name, chevron = true) { go(d) } }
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

        allBlock.visibility = if (atList) View.VISIBLE else View.GONE

        val inside = cur
        title.text = when {
            inside == null -> "添加至精选集"
            inside.absolutePath == storageRoot.absolutePath -> "所有文件"
            else -> inside.name
        }
        val atTop = inside == null ||
            (startAtRoot && inside.absolutePath == storageRoot.absolutePath)
        backBtn.iconRes = if (atTop) R.drawable.ic_close_x else R.drawable.ic_chevron_left
        backBtn.iconTint(p.icon)
        backBtn.refreshTheme()
        backBtn.contentDescription = if (atTop) "关闭" else "上一级"
        // 第一层没有"当前目录"，新建没有落点：进了文件夹才给这颗
        newBtn.visibility = if (inside == null) View.GONE else View.VISIBLE
        buildCrumbs(inside)
        syncButtons()
    }

    /**
     * 面包屑：从「全部文件」一路到当前这一层，每一段都能点，点了直接跳回那一层。
     * 根层不画（标题已经写了"所有文件"）。
     */
    private fun buildCrumbs(inside: File?) {
        val p = Theme.palette
        crumbRow.removeAllViews()
        if (inside == null || inside.absolutePath == storageRoot.absolutePath) {
            crumbScroll.visibility = View.GONE
            return
        }
        val chain = ArrayList<File>()
        var f: File? = inside
        while (f != null && f.absolutePath.startsWith(storageRoot.absolutePath)) {
            chain.add(0, f)
            if (f.absolutePath == storageRoot.absolutePath) break
            f = f.parentFile
        }
        crumbScroll.visibility = View.VISIBLE
        chain.forEachIndexed { i, dir ->
            val label = if (dir.absolutePath == storageRoot.absolutePath) "所有文件" else dir.name
            val tv = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                includeFontPadding = false
                maxLines = 1
                isClickable = true
                setPadding(context.dpi(4f), 0, context.dpi(4f), 0)
                gravity = Gravity.CENTER_VERTICAL
                // 最后一段是"你现在在这里"，不再可点
                if (i == chain.lastIndex) setTextColor(p.textDim) else setTextColor(p.accent)
                if (i != chain.lastIndex) setOnClickListener { go(dir) }
            }
            crumbRow.addView(tv, LinearLayout.LayoutParams(-2, LinearLayout.LayoutParams.MATCH_PARENT))
            if (i != chain.lastIndex) {
                val sep = TextView(context).apply {
                    text = "›"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    includeFontPadding = false
                    setTextColor(p.textFaint)
                    gravity = Gravity.CENTER
                }
                crumbRow.addView(sep, LinearLayout.LayoutParams(context.dpi(14f), LinearLayout.LayoutParams.MATCH_PARENT))
            }
        }
        crumbScroll.post { crumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    /** 「全部文件」：一条分割线（左边缩进、贴内容宽）+ 一行可点的入口，钉在列表下方 */
    private fun buildAllFilesBlock() {
        if (allBlock.childCount > 0) return
        val p = Theme.palette
        val line = View(context).apply { setBackgroundColor(p.hairline) }
        allBlock.addView(
            line,
            LinearLayout.LayoutParams(-1, 1).apply {
                leftMargin = context.dpi(18f)
                rightMargin = context.dpi(18f)
            }
        )
        allRow.orientation = LinearLayout.HORIZONTAL
        allRow.gravity = Gravity.CENTER_VERTICAL
        allRow.setPadding(context.dpi(18f), 0, context.dpi(16f), 0)
        allRow.isClickable = true
        allRow.background = rowSkin()
        allRow.setOnClickListener { go(storageRoot) }
        val ic = ImageView(context).apply {
            // 「全部文件」是这一页的主入口，用主题蓝点一下；进去以后的子目录保持原来的图标色
            setImageResource(R.drawable.ic_folder_sf)
            setColorFilter(p.accent)
        }
        val tv = TextView(context).apply {
            text = "所有文件"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(p.text)
            includeFontPadding = false
            maxLines = 1
        }
        val chev = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_left)
            setColorFilter(p.textFaint)
            rotation = 180f
        }
        allRow.addView(ic, LinearLayout.LayoutParams(context.dpi(20f), context.dpi(20f)))
        allRow.addView(
            tv,
            LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = context.dpi(13f) }
        )
        allRow.addView(chev, LinearLayout.LayoutParams(context.dpi(13f), context.dpi(13f)))
        allBlock.addView(allRow, LinearLayout.LayoutParams(-1, context.dpi(50f)))
    }

    private fun addRow(
        icon: Int,
        label: String,
        chevron: Boolean,
        secondary: Boolean = false,
        onClick: () -> Unit
    ) {
        val p = Theme.palette
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpi(18f), 0, context.dpi(16f), 0)
            isClickable = true
            background = rowSkin()
            setOnClickListener { onClick() }
        }
        val ic = ImageView(context).apply {
            setImageResource(icon)
            setColorFilter(if (secondary) p.textDim else p.icon)
            layoutParams = LinearLayout.LayoutParams(context.dpi(20f), context.dpi(20f))
        }
        val tv = TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(if (secondary) p.textDim else p.text)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = context.dpi(13f) }
        }
        row.addView(ic)
        row.addView(tv)
        if (chevron) {
            val chev = ImageView(context).apply {
                setImageResource(R.drawable.ic_chevron_left)
                setColorFilter(p.textFaint)
                rotation = 180f
                layoutParams = LinearLayout.LayoutParams(context.dpi(13f), context.dpi(13f))
            }
            row.addView(chev)
        }
        rows.addView(row, LinearLayout.LayoutParams(-1, context.dpi(50f)))
    }

    private fun rowSkin(): StateListDrawable {
        val pressed = GradientDrawable().apply {
            cornerRadius = context.dp(10f)
            setColor(Theme.palette.pressFill)
        }
        val normal = GradientDrawable().apply { setColor(Color.TRANSPARENT) }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    /** 移动：停在原地不能按；复制：停在原地是"原地复制一份"，合法 */
    private fun syncButtons() {
        val here = cur?.let { f -> runCatching { f.canonicalPath }.getOrNull() ?: f.absolutePath }
        val same = here != null && sourceDirs.size == 1 &&
            runCatching { File(sourceDirs.first()).canonicalPath == here }.getOrDefault(false)
        moveBtn.isEnabled = here != null && !same
        copyBtn.isEnabled = here != null
        paintButton(moveBtn)
        paintButton(copyBtn)
    }

    private fun fire(move: Boolean) {
        if (fired) return
        val target = cur ?: return
        if (move && !moveBtn.isEnabled) return
        if (!move && !copyBtn.isEnabled) return
        fired = true
        moveBtn.isEnabled = false
        copyBtn.isEnabled = false
        paintButton(moveBtn)
        paintButton(copyBtn)
        if (move) onMove?.invoke(target) else onCopy?.invoke(target)
    }

    // ---------------------------------------------------------------- 新建

    /** 在当前这一层建文件夹，建完直接进去（顺手就当目标） */
    private fun askNewFolder() {
        if (cur == null) return
        if (newCard.childCount == 0) buildNewCard()
        newCard.attachBackdrop(parent as? ViewGroup, exclude = this)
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
            val im = context.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager
            im?.showSoftInput(newInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        // 键盘顶起来时整张小卡往上抬一半，输入框不被吃掉
        setOnApplyWindowInsetsListener { _, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val ime = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
                newCard.translationY = -ime / 2f
            }
            insets
        }
    }

    private fun hideNew() {
        if (newCard.visibility != View.VISIBLE) return
        val im = context.getSystemService(Context.INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager
        im?.hideSoftInputFromWindow(newInput.windowToken, 0)
        newDim.animate().alpha(0f).setDuration(140).start()
        newCard.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(160)
            .withEndAction {
                newCard.visibility = GONE
                newDim.visibility = GONE
                newCard.translationY = 0f
                newCard.releaseBackdrop()
            }.start()
    }

    private fun buildNewCard() {
        val p = Theme.palette
        newDim.setBackgroundColor(Color.argb(0x80, 0, 0, 0))
        newCard.applyGlassSkin(22f)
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
            clipChildren = false
            clipToPadding = false
        }
        val cancel = DialogButton(context).apply {
            text = "取消"
            variant = DialogButton.Variant.TEXT
            textTint = p.textDim
            setPadding(context.dpi(16f), 0, context.dpi(16f), 0)
            setOnClickListener { hideNew() }
        }
        val ok = DialogButton(context).apply {
            text = "新建"
            variant = DialogButton.Variant.TEXT
            textTint = p.accent
            setPadding(context.dpi(16f), 0, context.dpi(16f), 0)
            setOnClickListener { commitNew() }
        }
        bar.addView(cancel, LinearLayout.LayoutParams(-2, -2))
        bar.addView(ok, LinearLayout.LayoutParams(-2, -2))
        newCard.addView(bar, LinearLayout.LayoutParams(-1, -2))
    }

    /** 建目录：撞名就说一声，建好直接进去 */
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
                go(dest)
                onNewFolder?.invoke(dest)
            }
            else -> Toast.makeText(context, "无法创建：此位置没有写入权限", Toast.LENGTH_SHORT).show()
        }
    }
}