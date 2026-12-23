package com.heifviewer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * 长按文件夹卡弹出来的小浮窗：重命名 / 打开文件所在位置 / 移除文件夹。
 *
 * 位置贴着那张卡：优先浮在卡片上方，上面放不下就翻到下方；
 * 从卡片中心缩放展开（0.86 → 1，Spring），点空白处收起。
 */
class AlbumMenu @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    /** 移除那颗用系统同款破坏性红，跟其它行区分开 */
    private val danger = 0xFFFF453A.toInt()

    var onRename: (() -> Unit)? = null
    var onReveal: (() -> Unit)? = null
    var onHide: (() -> Unit)? = null

    private val scrim = View(context)
    private val card = GlassCard(context)
    private val renameRow: TextView
    private val revealRow: TextView
    private val hideRow: TextView

    init {
        visibility = GONE
        isClickable = true
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        scrim.setOnClickListener { dismiss() }

        card.orientation = LinearLayout.VERTICAL
        card.setPadding(context.dpi(6f), context.dpi(6f), context.dpi(6f), context.dpi(6f))
        card.elevation = context.dp(18f)

        renameRow = row("重命名") { dismiss(); onRename?.invoke() }
        revealRow = row("在文件管理中显示") { dismiss(); onReveal?.invoke() }
        hideRow = row("从图库中移除") { dismiss(); onHide?.invoke() }
        card.addView(renameRow)
        card.addView(revealRow)
        card.addView(hideRow)

        addView(
            card,
            LayoutParams(context.dialogWidth(compact = true), LayoutParams.WRAP_CONTENT)
        )
    }

    fun isOpen() = visibility == VISIBLE

    private fun row(text: String, onClick: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        setPadding(context.dpi(14f), 0, context.dpi(14f), 0)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(ButtonKind.LIST_ROW.radiusDp)
            setColor(Color.TRANSPARENT)
        }
        setOnClickListener { onClick() }
        // 整行菜单按钮：高 48、按压 1.02；卡片四周 6dp 内边距足够兜住放大余量
        Press.attach(this, ButtonKind.LIST_ROW)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, context.btnH(ButtonKind.LIST_ROW)
        )
    }

    /** [anchor] 是卡片在窗口里的矩形，调用前浮层必须已经铺满屏幕 */
    fun show(anchor: RectF) {
        // GONE 的视图不参与测量，宽高要等这一帧可见之后才有值
        card.attachBackdrop(parent as? ViewGroup, exclude = this)
        visibility = VISIBLE
        scrim.alpha = 0f
        card.alpha = 0f
        post { if (visibility == VISIBLE) place(anchor) }
    }

    private fun place(anchor: RectF) {
        if (width <= 0 || height <= 0) return
        paint()
        val w = context.dialogWidth(width, compact = true).toFloat()
        val h = (context.btnH(ButtonKind.LIST_ROW) * 3 + context.dpi(6f) * 2).toFloat()
        val m = context.dp(12f)
        val topInset = if (android.os.Build.VERSION.SDK_INT >= 30)
            rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top ?: 0 else 0
        val minTop = topInset + m

        var x = anchor.centerX() - w / 2f
        x = x.coerceIn(m, (width - w - m).coerceAtLeast(m))
        var y = anchor.top - h - context.dp(10f)
        val below = y < minTop
        if (below) y = anchor.bottom + context.dp(10f)
        if (y + h > height - m) y = height - h - m
        if (y < m) y = m

        card.layoutParams = (card.layoutParams as LayoutParams).apply {
            width = w.toInt()
            leftMargin = x.roundToInt()
            topMargin = y.roundToInt()
        }
        card.pivotX = (anchor.centerX() - x).coerceIn(0f, w)
        card.pivotY = if (below) 0f else h

        scrim.animate().alpha(1f).setDuration(120).start()
        card.scaleX = 0.86f
        card.scaleY = 0.86f
        card.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(210).setInterpolator(Curves.Spring).start()
    }

    fun dismiss() {
        if (visibility != VISIBLE) return
        scrim.animate().alpha(0f).setDuration(110).start()
        card.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f)
            .setDuration(130).setInterpolator(Curves.Decel)
            .withEndAction {
                visibility = GONE
                scrim.alpha = 1f
                card.alpha = 1f
                card.scaleX = 1f
                card.scaleY = 1f
                card.releaseBackdrop()
            }.start()
    }

    fun refreshTheme() {
        if (visibility == VISIBLE) paint()
    }

    private fun paint() {
        val p = Theme.palette
        scrim.setBackgroundColor(Color.argb(0x66, 0, 0, 0))
        card.applyGlassSkin(18f)
        listOf(renameRow, revealRow).forEach {
            it.setTextColor(p.text)
            it.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        hideRow.setTextColor(danger)
        hideRow.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
}