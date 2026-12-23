package com.heifviewer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.R
import kotlin.math.roundToInt

/**
 * 左下角分享钮展开的四个功能按钮：分享 / 复制 / 移动 / 导出 JPG / HDR。
 *
 * 形制沿用 [AlbumMenu]：一张毛玻璃小卡（四行 48dp 整行按钮、按压 1.02），
 * 贴着入口按钮上方弹出，从按钮中心 Spring 展开；点空白处收起。
 */
class ShareActionMenu @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var onShare: (() -> Unit)? = null
    var onCopy: (() -> Unit)? = null
    var onMove: (() -> Unit)? = null
    var onExport: (() -> Unit)? = null

    private val scrim = View(context)
    private val card = GlassCard(context)
    private val divider = View(context)
    private val dividerWrap = FrameLayout(context)
    private val labels = ArrayList<TextView>(4)
    private val icons = ArrayList<ImageView>()

    init {
        visibility = GONE
        isClickable = true
        noFocusFrame()
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        scrim.setOnClickListener { dismiss() }

        card.orientation = LinearLayout.VERTICAL
        card.setPadding(context.dpi(6f), context.dpi(6f), context.dpi(6f), context.dpi(6f))
        card.elevation = context.dp(18f)
        card.noFocusFrame()

        addRow("分享", R.drawable.ic_share_line) { onShare?.invoke() }
        addRow("复制", R.drawable.ic_copy_line) { onCopy?.invoke() }
        addRow("移动", R.drawable.ic_move_line) { onMove?.invoke() }

        // 导出合并回同一张菜单卡，只用一条分割线与上面三项隔开，不填色、不加衬底
        dividerWrap.noFocusFrame()
        dividerWrap.addView(
            divider,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, 1, Gravity.CENTER_VERTICAL
            ).apply {
                leftMargin = context.dpi(12f)
                rightMargin = context.dpi(12f)
            }
        )
        card.addView(dividerWrap, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, context.dpi(13f)
        ))

        addRow("导出 JPG / HDR", R.drawable.ic_export_line) { onExport?.invoke() }

        addView(card, LayoutParams(context.dialogWidth(compact = true), LayoutParams.WRAP_CONTENT))
    }

    private fun addRow(text: String, iconRes: Int = 0, onClick: () -> Unit) {
        // 四个 SF 符号统一 26dp 光学框：分享铺满框；复制 / 移动 / 导出 24/1.6 外接盒更大，内收 3dp
        // 可见图形都落在约 14dp，粗细与视觉大小一致
        val iconBox = context.dpi(26f)
        val gap = context.dpi(10f)
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            // 有图标：左 14 + 图标；没有图标：留出同样的图标列，所有文案左对齐到同一列
            setPadding(
                if (iconRes != 0) context.dpi(14f) else context.dpi(14f) + iconBox + gap,
                0, context.dpi(14f), 0
            )
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(ButtonKind.LIST_ROW.radiusDp)
                setColor(Color.TRANSPARENT)
            }
            setOnClickListener { dismiss(); onClick() }
            // 整行菜单按钮：高 48、按压 1.02；卡片四周 6dp 内边距足够兜住放大余量
            Press.attach(this, ButtonKind.LIST_ROW)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, context.btnH(ButtonKind.LIST_ROW)
            )
        }
        if (iconRes != 0) {
            val insetDp = when (iconRes) {
                R.drawable.ic_copy_line,
                R.drawable.ic_move_line,
                R.drawable.ic_export_line -> 3f
                else -> 0f
            }
            val inset = context.dpi(insetDp)
            val ic = ImageView(context).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(inset, inset, inset, inset)
                setColorFilter(Theme.palette.text)
                layoutParams = LinearLayout.LayoutParams(iconBox, iconBox).apply { rightMargin = gap }
            }
            icons.add(ic)
            row.addView(ic)
        }
        val label = TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Theme.palette.text)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        labels.add(label)
        row.addView(label)
        card.addView(row)
    }

    fun isOpen() = visibility == VISIBLE

    /** [anchor] 是发起这次展开的入口按钮（左下角分享钮），调用前浮层必须已经铺满屏幕 */
    fun show(anchor: View) {
        if (visibility == VISIBLE) return
        card.attachBackdrop(parent as? ViewGroup, exclude = this)
        visibility = VISIBLE
        scrim.alpha = 0f
        card.alpha = 0f
        post { if (visibility == VISIBLE) place(anchor) }
    }

    private fun place(anchor: View) {
        if (width <= 0 || height <= 0) return
        paint()
        val w = context.dialogWidth(resources.displayMetrics.widthPixels, compact = true).toFloat()
        val h = (context.btnH(ButtonKind.LIST_ROW) * 4 + context.dpi(13f) + context.dpi(6f) * 2).toFloat()
        val m = context.dp(12f)
        val topInset = if (android.os.Build.VERSION.SDK_INT >= 30)
            rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top ?: 0 else 0
        val minTop = topInset + m

        // 把入口按钮的屏幕坐标换算到本浮层坐标系，菜单左边对齐按钮左边
        val aLoc = IntArray(2)
        val sLoc = IntArray(2)
        anchor.getLocationOnScreen(aLoc)
        getLocationOnScreen(sLoc)
        val ax = (aLoc[0] - sLoc[0]).toFloat()
        val ay = (aLoc[1] - sLoc[1]).toFloat()
        val ah = anchor.height.toFloat()

        var x = ax
        x = x.coerceIn(m, (width - w - m).coerceAtLeast(m))
        var y = ay - h - context.dp(10f)
        val below = y < minTop
        if (below) y = ay + ah + context.dp(10f)
        if (y + h > height - m) y = height - h - m
        if (y < m) y = m

        card.layoutParams = (card.layoutParams as LayoutParams).apply {
            width = w.toInt()
            leftMargin = x.roundToInt()
            topMargin = y.roundToInt()
        }
        card.pivotX = (ax + anchor.width / 2f - x).coerceIn(0f, w)
        card.pivotY = if (below) 0f else h

        scrim.animate().alpha(1f).setDuration(120).start()
        card.scaleX = 0.86f
        card.scaleY = 0.86f
        card.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(210).setInterpolator(Curves.Spring).start()
    }

    fun dismiss() {
        if (visibility != VISIBLE) return
        scrim.animate().cancel()
        card.animate().cancel()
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

    private fun paint() {
        val p = Theme.palette
        scrim.setBackgroundColor(Color.argb(0x40, 0, 0, 0))
        card.applyGlassSkin(18f)
        labels.forEach {
            it.setTextColor(p.text)
            it.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        icons.forEach { it.setColorFilter(p.text) }
        divider.setBackgroundColor(p.hairline)
    }
}