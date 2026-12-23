package com.heifviewer.ui.viewer

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.heifviewer.ui.Curves
import com.heifviewer.ui.DialogButton
import com.heifviewer.ui.GlassCard
import com.heifviewer.ui.Material
import com.heifviewer.ui.Theme
import com.heifviewer.ui.dialogWidth

/**
 * 删除确认层。
 *
 * 形状照系统相册那种"磨砂卡片"：整屏压一层淡遮罩，画面中间浮一张圆角卡片，
 * 背后是**模糊过的照片**（不是纯色）—— 深色照片下是深灰玻璃，浅色照片下是浅灰玻璃，
 * 和 iOS 那张一样"透"。
 *
 * 内容三段：问句（删哪张）→ 后果（去哪找回）→ 两颗等宽按钮（取消 / 删除）。
 * 删除那颗是红字，取消是常规字色；两颗同一个浅底，谁都不会比另一颗更"重"。
 */
class DeleteSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        // 对齐 iOS alert 的手机比例：约 280dp，窄屏两侧至少留 24dp；
        // 不再按平板尺寸铺到 356dp，避免在手机上像一块面板。
        private const val CARD_MAX = 280f
        private const val CARD_SIDE = 24f
        private const val CARD_PAD_H = 20f
    }

    var onConfirm: (() -> Unit)? = null
    var onCancel: (() -> Unit)? = null

    /** 文案可换：查看器里是"从文件夹里删除"，回收站里是"彻底删除"。不设就走默认 */
    var titleText: String? = null
    var bodyText: String? = null
    var confirmText: String? = null
    var cancelText: String? = null

    /** 确认那颗的字色。不设就是破坏性的红；恢复这类"不算坏事"的动作传蓝色 */
    var confirmTint: Int? = null

    /** >0 时确认按钮先锁定倒计时（秒），走完才能按。用于永久删除这类不可撤销操作 */
    var confirmCountdownSeconds: Int = 0

    private var countdownLeft = 0

    private val countdownTick = object : Runnable {
        override fun run() {
            if (visibility != VISIBLE || countdownLeft <= 0) return
            countdownLeft--
            applyConfirmState()
            if (countdownLeft > 0) postDelayed(this, 1000L)
        }
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val scrim = View(context)
    private val card = GlassCard(context)
    private val title = TextView(context)
    private val body = TextView(context)
    private val cancel = DialogButton(context)
    private val confirm = DialogButton(context)

    init {
        visibility = GONE
        isClickable = true
        clipChildren = false

        scrim.setOnClickListener { dismiss() }
        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.setPadding(dp(CARD_PAD_H).toInt(), dp(24f).toInt(), dp(CARD_PAD_H).toInt(), dp(20f).toInt())
        card.elevation = dp(24f)
        addView(card, LayoutParams(context.dialogWidth(), LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 19f)
        title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        title.gravity = Gravity.CENTER
        title.includeFontPadding = false
        card.addView(title, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        body.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f)
        body.gravity = Gravity.CENTER
        body.setLineSpacing(dp(4f), 1f)
        body.includeFontPadding = false
        card.addView(
            body,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10f).toInt() }
        )

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            // 按压时按钮会轻微胀大（紧凑动作档），父容器不能裁切，否则圆角上下会被切平
            clipChildren = false
            clipToPadding = false
        }
        cancel.variant = DialogButton.Variant.GLASS
        confirm.variant = DialogButton.Variant.GLASS
        cancel.setOnClickListener { dismiss() }
        confirm.setOnClickListener {
            if (countdownLeft > 0 || !confirm.isEnabled) return@setOnClickListener
            onConfirm?.invoke()
        }
        row.addView(cancel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(confirm, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12f).toInt() })
        card.addView(
            row,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(22f).toInt() }
        )

        paintSkin()
        setOnClickListener { /* 卡片外的点击由 scrim 接，这里只挡住穿透 */ }
    }

    /** 深浅两套皮肤：卡片磨砂、标题、说明、两颗按钮各取 palette 里的对应档 */
    fun paintSkin() {
        val p = Theme.palette
        title.setTextColor(p.textBright)
        title.text = titleText ?: "删除照片？"
        body.setTextColor(p.textDim)
        body.text = bodyText ?: "可在 30 天内从“最近删除”中恢复。"
        cancel.text = cancelText ?: "取消"
        cancel.textTint = p.textBright
        confirm.textTint = confirmTint ?: 0xFFFF453A.toInt()
        applyConfirmState()
        cancel.applySkin()
        confirm.applySkin()
        scrim.setBackgroundColor(Color.argb(p.scrim, 0, 0, 0))
        card.applyGlassSkin(Material.RADIUS_DIALOG)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val w = context.dialogWidth(MeasureSpec.getSize(widthMeasureSpec))
        val lp = card.layoutParams as LayoutParams
        if (lp.width != w) {
            lp.width = w
            card.layoutParams = lp
        }
    }

    fun isOpen() = visibility == VISIBLE

    /** 确认按钮的倒计时态：数字递减、不可点、字色压暗；归零后恢复正常 */
    private fun applyConfirmState() {
        val base = confirmText ?: "删除"
        confirm.text = if (countdownLeft > 0) "$base（$countdownLeft）" else base
        confirm.isEnabled = countdownLeft <= 0
        confirm.alpha = if (countdownLeft > 0) 0.35f else 1f
    }

    /**
     * @param backdropRoot 卡片的模糊背板从哪一层抓。传 null 就退化成纯色卡面。
     * 抓的是**打开瞬间**的画（照片、网格），所以卡面永远跟着背后的内容走。
     */
    fun open(backdropRoot: ViewGroup? = null) {
        if (visibility == VISIBLE) return
        removeCallbacks(countdownTick)
        countdownLeft = confirmCountdownSeconds.coerceAtLeast(0)
        paintSkin()
        if (countdownLeft > 0) postDelayed(countdownTick, 1000L)
        card.attachBackdrop(backdropRoot, exclude = this)
        visibility = VISIBLE
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.alpha = 0f
        card.alpha = 0f
        card.scaleX = 0.92f
        card.scaleY = 0.92f
        scrim.animate().alpha(1f).setDuration(200).setInterpolator(Curves.Decel).start()
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(240)
            .setInterpolator(Curves.Spring).start()
    }

    fun dismiss() {
        if (visibility != VISIBLE) return
        removeCallbacks(countdownTick)
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.animate().alpha(0f).setDuration(180).setInterpolator(Curves.Decel).start()
        card.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(180)
            .setInterpolator(Curves.Decel)
            .withEndAction {
                visibility = GONE
                card.releaseBackdrop()
                onCancel?.invoke()
            }.start()
    }

    /** 系统那边授权结束（删成或没删成）后收掉这一层 */
    fun closeQuietly() {
        if (visibility != VISIBLE) return
        removeCallbacks(countdownTick)
        scrim.animate().cancel()
        card.animate().cancel()
        scrim.animate().alpha(0f).setDuration(150).start()
        card.animate().alpha(0f).setDuration(150).withEndAction {
            visibility = GONE
            card.releaseBackdrop()
        }.start()
    }
}
