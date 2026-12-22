package com.heifviewer.ui.viewer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.animation.ValueAnimator
import android.view.animation.Interpolator
import com.heifviewer.ui.lerpRect

/**
 * 开合转场用的"照片本体"层：只负责把一张位图画在指定矩形里，
 * 矩形从网格格子插值到全屏（或反过来）。
 */
class TransitionLayer @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bitmap: Bitmap? = null
    private val rect = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private var anim: ValueAnimator? = null

    fun show(bmp: Bitmap, from: RectF) {
        anim?.cancel()
        anim = null
        bitmap = bmp
        rect.set(from)
        visibility = VISIBLE
        invalidate()
    }

    fun moveTo(r: RectF) {
        rect.set(r)
        invalidate()
    }

    fun animateTo(to: RectF, duration: Long, interp: Interpolator, done: (() -> Unit)? = null) {
        anim?.cancel()
        val from = RectF(rect)
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = duration
        a.interpolator = interp
        val tmp = RectF()
        a.addUpdateListener {
            lerpRect(tmp, from, to, it.animatedValue as Float)
            moveTo(tmp)
        }
        a.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(a2: android.animation.Animator) {
                if (anim !== a2) return
                anim = null
                done?.invoke()
            }
        })
        anim = a
        a.start()
    }

    fun cancel() {
        anim?.cancel()
        anim = null
    }

    fun hide() {
        anim?.cancel()
        anim = null
        bitmap = null
        visibility = GONE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        if (rect.isEmpty) return
        canvas.drawBitmap(b, null, rect, paint)
    }
}