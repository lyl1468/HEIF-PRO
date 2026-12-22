package com.heifviewer.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 改文件夹名的小卡：和「新建文件夹」同一款 —— 居中、圆角、标题 + 输入框 + 取消/确定。
 *
 * 键盘顶起来时整张卡往上抬一半，输入框不被吃掉；打开时文字全选，直接打字就是覆盖。
 */
class AlbumNameSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var onConfirm: ((String) -> Unit)? = null

    private val dim = View(context)
    private val card = LinearLayout(context)
    private val heading = TextView(context)
    private val input = EditText(context)
    private val cancelBtn = TextView(context)
    private val okBtn = TextView(context)
    private val bar = LinearLayout(context)

    init {
        visibility = GONE
        isClickable = true
        addView(dim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        dim.setOnClickListener { dismiss() }

        card.orientation = LinearLayout.VERTICAL
        card.elevation = context.dp(22f)

        heading.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            gravity = Gravity.CENTER
            text = "重命名文件夹"
        }
        card.addView(heading, LinearLayout.LayoutParams(-1, context.dpi(56f)))

        input.apply {
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            includeFontPadding = false
            setPadding(context.dpi(12f), 0, context.dpi(12f), 0)
            setSelectAllOnFocus(true)
        }
        card.addView(
            input,
            LinearLayout.LayoutParams(-1, context.dpi(42f)).apply {
                leftMargin = context.dpi(18f)
                rightMargin = context.dpi(18f)
            }
        )

        bar.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(0, context.dpi(8f), context.dpi(8f), context.dpi(8f))
            addView(cancelBtn, LinearLayout.LayoutParams(-2, context.dpi(44f)))
            addView(okBtn, LinearLayout.LayoutParams(-2, context.dpi(44f)))
        }
        cancelBtn.apply {
            text = "取消"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            setPadding(context.dpi(16f), 0, context.dpi(16f), 0)
            Press.attach(this)
            setOnClickListener { dismiss() }
        }
        okBtn.apply {
            text = "确定"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            setPadding(context.dpi(16f), 0, context.dpi(16f), 0)
            Press.attach(this)
            setOnClickListener { commit() }
        }
        card.addView(bar, LinearLayout.LayoutParams(-1, -2))
        addView(
            card,
            LayoutParams(context.dialogWidth(), LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            }
        )

        setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
                card.translationY = -ime / 2f
            }
            insets
        }
    }

    /**
     * 宽度按当前实际可用宽度算：分屏 / 折叠屏展开收起时会变，不能在 init 时只看一次
     * displayMetrics。留 24dp 边距，极窄时也不强行撑到 220dp 把卡片顶出屏幕。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        if (w > 0) {
            val cw = context.dialogWidth(w)
            val lp = card.layoutParams
            if (lp != null && lp.width != cw) lp.width = cw
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun isOpen() = visibility == VISIBLE

    fun open(name: String) {
        if (card.childCount > 0) paint()
        input.setText(name)
        input.setSelection(0, input.text.length)

        visibility = VISIBLE
        dim.alpha = 0f
        dim.animate().alpha(1f).setDuration(160).start()
        card.alpha = 0f
        card.scaleX = 0.94f
        card.scaleY = 0.94f
        card.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(210).setInterpolator(Curves.Spring).start()

        input.requestFocus()
        input.post {
            val im = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            im?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun dismiss() {
        if (visibility != VISIBLE) return
        val im = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        im?.hideSoftInputFromWindow(input.windowToken, 0)
        dim.animate().alpha(0f).setDuration(140).start()
        card.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f)
            .setDuration(160).setInterpolator(Curves.Decel)
            .withEndAction {
                visibility = GONE
                card.translationY = 0f
                dim.alpha = 1f
                card.alpha = 1f
                card.scaleX = 1f
                card.scaleY = 1f
            }.start()
    }

    fun refreshTheme() {
        if (visibility == VISIBLE) paint()
    }

    private fun commit() {
        val name = input.text.toString().trim()
        dismiss()
        onConfirm?.invoke(name)
    }

    private fun paint() {
        val p = Theme.palette
        dim.setBackgroundColor(Color.argb(0x80, 0, 0, 0))
        card.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(22f)
            setColor(p.card)
            setStroke(1, p.hairline)
        }
        heading.setTextColor(p.textBright)
        input.setTextColor(p.textBright)
        input.setHintTextColor(p.textFaint)
        input.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(10f)
            setColor(p.cell)
        }
        cancelBtn.setTextColor(p.textDim)
        okBtn.setTextColor(p.accent)
    }
}