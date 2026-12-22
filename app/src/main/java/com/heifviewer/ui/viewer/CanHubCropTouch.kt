package com.heifviewer.ui.viewer

import android.content.Context
import android.graphics.RectF
import com.heifviewer.ui.dp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 裁剪框拖动/缩放交互，逻辑抽取并适配自 CanHub/Android-Image-Cropper（Apache-2.0）：
 * CropWindowHandler.getRectanglePressedMoveType 与 CropWindowMoveHandler。
 *
 * 保留 CanHub 的手感要点：
 * - 角 > 边 > 内部移动的 24dp 命中优先级，小框优先整框移动
 * - 按下时记录手指与手柄的偏移，拖动不跳
 * - 固定比例时对角拖动锚定对角、边拖动围绕中心等比缩放
 * - 贴近画面边界自动吸附，越界带阻尼回弹
 *
 * 坐标一律为屏幕 px；调用方负责把 RectF 换算回 CropState。
 */
internal class CanHubCropTouch(context: Context) {

    enum class Mode { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, LEFT, TOP, RIGHT, BOTTOM, CENTER }

    private val touchRadius = context.dp(24f)
    private val snapRadius = context.dp(3f)
    private val minCropWidth = context.dp(42f)
    private val minCropHeight = context.dp(42f)
    private val smallFrameThreshold = context.dp(72f)

    var mode: Mode? = null
        private set

    val active: Boolean get() = mode != null

    private var maxCropWidth = 0f
    private var maxCropHeight = 0f
    private var touchOffsetX = 0f
    private var touchOffsetY = 0f

    fun down(
        frame: RectF,
        x: Float,
        y: Float,
        bounds: RectF,
        centerMoveEnabled: Boolean = true
    ): Boolean {
        val picked = pickMode(frame, x, y, centerMoveEnabled) ?: return false
        mode = picked
        maxCropWidth = bounds.width()
        maxCropHeight = bounds.height()
        calculateTouchOffset(frame, x, y, picked)
        return true
    }

    fun move(
        frame: RectF,
        x: Float,
        y: Float,
        bounds: RectF,
        viewWidth: Int,
        viewHeight: Int,
        fixedAspectRatio: Boolean,
        aspectRatio: Float
    ) {
        val m = mode ?: return
        maxCropWidth = bounds.width()
        maxCropHeight = bounds.height()
        val adjX = x + touchOffsetX
        val adjY = y + touchOffsetY
        if (m == Mode.CENTER) {
            moveCenter(frame, adjX, adjY, bounds)
        } else if (fixedAspectRatio && aspectRatio > 0f) {
            moveSizeWithFixedAspectRatio(frame, adjX, adjY, bounds, viewWidth, viewHeight, aspectRatio)
        } else {
            moveSizeWithFreeAspectRatio(frame, adjX, adjY, bounds, viewWidth, viewHeight)
        }
    }

    fun up() {
        mode = null
    }

    private fun pickMode(frame: RectF, x: Float, y: Float, centerMove: Boolean): Mode? {
        fun near(px: Float, py: Float) = max(abs(x - px), abs(y - py)) <= touchRadius
        if (near(frame.left, frame.top)) return Mode.TOP_LEFT
        if (near(frame.right, frame.top)) return Mode.TOP_RIGHT
        if (near(frame.left, frame.bottom)) return Mode.BOTTOM_LEFT
        if (near(frame.right, frame.bottom)) return Mode.BOTTOM_RIGHT

        val small = frame.width() < smallFrameThreshold || frame.height() < smallFrameThreshold
        val inside = x > frame.left && x < frame.right && y > frame.top && y < frame.bottom
        if (centerMove && small && inside) return Mode.CENTER

        if (x > frame.left && x < frame.right && abs(y - frame.top) <= touchRadius) return Mode.TOP
        if (x > frame.left && x < frame.right && abs(y - frame.bottom) <= touchRadius) return Mode.BOTTOM
        if (abs(x - frame.left) <= touchRadius && y > frame.top && y < frame.bottom) return Mode.LEFT
        if (abs(x - frame.right) <= touchRadius && y > frame.top && y < frame.bottom) return Mode.RIGHT

        if (centerMove && inside) return Mode.CENTER
        return null
    }

    private fun calculateTouchOffset(rect: RectF, touchX: Float, touchY: Float, m: Mode) {
        touchOffsetX = 0f
        touchOffsetY = 0f
        when (m) {
            Mode.TOP_LEFT -> { touchOffsetX = rect.left - touchX; touchOffsetY = rect.top - touchY }
            Mode.TOP_RIGHT -> { touchOffsetX = rect.right - touchX; touchOffsetY = rect.top - touchY }
            Mode.BOTTOM_LEFT -> { touchOffsetX = rect.left - touchX; touchOffsetY = rect.bottom - touchY }
            Mode.BOTTOM_RIGHT -> { touchOffsetX = rect.right - touchX; touchOffsetY = rect.bottom - touchY }
            Mode.LEFT -> touchOffsetX = rect.left - touchX
            Mode.TOP -> touchOffsetY = rect.top - touchY
            Mode.RIGHT -> touchOffsetX = rect.right - touchX
            Mode.BOTTOM -> touchOffsetY = rect.bottom - touchY
            Mode.CENTER -> { touchOffsetX = rect.centerX() - touchX; touchOffsetY = rect.centerY() - touchY }
        }
    }

    private fun moveCenter(rect: RectF, x: Float, y: Float, bounds: RectF) {
        var dx = x - rect.centerX()
        var dy = y - rect.centerY()
        if (rect.left + dx < bounds.left || rect.right + dx > bounds.right) {
            dx /= 1.05f
            touchOffsetX -= dx / 2f
        }
        if (rect.top + dy < bounds.top || rect.bottom + dy > bounds.bottom) {
            dy /= 1.05f
            touchOffsetY -= dy / 2f
        }
        rect.offset(dx, dy)
        snapEdgesToBounds(rect, bounds, snapRadius)
        // 极端快速甩动兜底：保证整框仍在画面内
        if (rect.left < bounds.left) rect.offset(bounds.left - rect.left, 0f)
        if (rect.top < bounds.top) rect.offset(0f, bounds.top - rect.top)
        if (rect.right > bounds.right) rect.offset(bounds.right - rect.right, 0f)
        if (rect.bottom > bounds.bottom) rect.offset(0f, bounds.bottom - rect.bottom)
    }

    private fun moveSizeWithFreeAspectRatio(
        rect: RectF, x: Float, y: Float, bounds: RectF, viewWidth: Int, viewHeight: Int
    ) {
        when (mode) {
            Mode.TOP_LEFT -> {
                adjustTop(rect, y, bounds, 0f, false, false)
                adjustLeft(rect, x, bounds, 0f, false, false)
            }
            Mode.TOP_RIGHT -> {
                adjustTop(rect, y, bounds, 0f, false, false)
                adjustRight(rect, x, bounds, viewWidth, 0f, false, false)
            }
            Mode.BOTTOM_LEFT -> {
                adjustBottom(rect, y, bounds, viewHeight, 0f, false, false)
                adjustLeft(rect, x, bounds, 0f, false, false)
            }
            Mode.BOTTOM_RIGHT -> {
                adjustBottom(rect, y, bounds, viewHeight, 0f, false, false)
                adjustRight(rect, x, bounds, viewWidth, 0f, false, false)
            }
            Mode.LEFT -> adjustLeft(rect, x, bounds, 0f, false, false)
            Mode.TOP -> adjustTop(rect, y, bounds, 0f, false, false)
            Mode.RIGHT -> adjustRight(rect, x, bounds, viewWidth, 0f, false, false)
            Mode.BOTTOM -> adjustBottom(rect, y, bounds, viewHeight, 0f, false, false)
            Mode.CENTER, null -> Unit
        }
    }

    private fun moveSizeWithFixedAspectRatio(
        rect: RectF, x: Float, y: Float, bounds: RectF,
        viewWidth: Int, viewHeight: Int, aspectRatio: Float
    ) {
        when (mode) {
            Mode.TOP_LEFT -> if (ratio(x, y, rect.right, rect.bottom) < aspectRatio) {
                adjustTop(rect, y, bounds, aspectRatio, leftMoves = true, rightMoves = false)
                adjustLeftByAspectRatio(rect, aspectRatio)
            } else {
                adjustLeft(rect, x, bounds, aspectRatio, topMoves = true, bottomMoves = false)
                adjustTopByAspectRatio(rect, aspectRatio)
            }
            Mode.TOP_RIGHT -> if (ratio(rect.left, y, x, rect.bottom) < aspectRatio) {
                adjustTop(rect, y, bounds, aspectRatio, leftMoves = false, rightMoves = true)
                adjustRightByAspectRatio(rect, aspectRatio)
            } else {
                adjustRight(rect, x, bounds, viewWidth, aspectRatio, topMoves = true, bottomMoves = false)
                adjustTopByAspectRatio(rect, aspectRatio)
            }
            Mode.BOTTOM_LEFT -> if (ratio(x, rect.top, rect.right, y) < aspectRatio) {
                adjustBottom(rect, y, bounds, viewHeight, aspectRatio, leftMoves = true, rightMoves = false)
                adjustLeftByAspectRatio(rect, aspectRatio)
            } else {
                adjustLeft(rect, x, bounds, aspectRatio, topMoves = false, bottomMoves = true)
                adjustBottomByAspectRatio(rect, aspectRatio)
            }
            Mode.BOTTOM_RIGHT -> if (ratio(rect.left, rect.top, x, y) < aspectRatio) {
                adjustBottom(rect, y, bounds, viewHeight, aspectRatio, leftMoves = false, rightMoves = true)
                adjustRightByAspectRatio(rect, aspectRatio)
            } else {
                adjustRight(rect, x, bounds, viewWidth, aspectRatio, topMoves = false, bottomMoves = true)
                adjustBottomByAspectRatio(rect, aspectRatio)
            }
            Mode.LEFT -> {
                adjustLeft(rect, x, bounds, aspectRatio, topMoves = true, bottomMoves = true)
                adjustTopBottomByAspectRatio(rect, bounds, aspectRatio)
            }
            Mode.TOP -> {
                adjustTop(rect, y, bounds, aspectRatio, leftMoves = true, rightMoves = true)
                adjustLeftRightByAspectRatio(rect, bounds, aspectRatio)
            }
            Mode.RIGHT -> {
                adjustRight(rect, x, bounds, viewWidth, aspectRatio, topMoves = true, bottomMoves = true)
                adjustTopBottomByAspectRatio(rect, bounds, aspectRatio)
            }
            Mode.BOTTOM -> {
                adjustBottom(rect, y, bounds, viewHeight, aspectRatio, leftMoves = true, rightMoves = true)
                adjustLeftRightByAspectRatio(rect, bounds, aspectRatio)
            }
            Mode.CENTER, null -> Unit
        }
    }

    private fun snapEdgesToBounds(edges: RectF, bounds: RectF, margin: Float) {
        if (edges.left < bounds.left + margin) edges.offset(bounds.left - edges.left, 0f)
        if (edges.top < bounds.top + margin) edges.offset(0f, bounds.top - edges.top)
        if (edges.right > bounds.right - margin) edges.offset(bounds.right - edges.right, 0f)
        if (edges.bottom > bounds.bottom - margin) edges.offset(0f, bounds.bottom - edges.bottom)
    }

    private fun adjustLeft(
        rect: RectF, left: Float, bounds: RectF, aspectRatio: Float,
        topMoves: Boolean, bottomMoves: Boolean
    ) {
        var newLeft = left
        if (newLeft < bounds.left) {
            newLeft = bounds.left + (newLeft - bounds.left) / 1.05f
            touchOffsetX -= (newLeft - bounds.left) / 1.1f
        }
        if (newLeft < bounds.left) touchOffsetX -= (newLeft - bounds.left) / 2f
        if (newLeft - bounds.left < snapRadius) newLeft = bounds.left
        if (rect.right - newLeft < minCropWidth) newLeft = rect.right - minCropWidth
        if (rect.right - newLeft > maxCropWidth) newLeft = rect.right - maxCropWidth
        if (newLeft - bounds.left < snapRadius) newLeft = bounds.left
        if (aspectRatio > 0f) {
            var newHeight = (rect.right - newLeft) / aspectRatio
            if (newHeight < minCropHeight) {
                newLeft = max(bounds.left, rect.right - minCropHeight * aspectRatio)
                newHeight = (rect.right - newLeft) / aspectRatio
            }
            if (newHeight > maxCropHeight) {
                newLeft = max(bounds.left, rect.right - maxCropHeight * aspectRatio)
                newHeight = (rect.right - newLeft) / aspectRatio
            }
            if (topMoves && bottomMoves) {
                newLeft = max(newLeft, max(bounds.left, rect.right - bounds.height() * aspectRatio))
            } else {
                if (topMoves && rect.bottom - newHeight < bounds.top) {
                    newLeft = max(bounds.left, rect.right - (rect.bottom - bounds.top) * aspectRatio)
                    newHeight = (rect.right - newLeft) / aspectRatio
                }
                if (bottomMoves && rect.top + newHeight > bounds.bottom) {
                    newLeft = max(newLeft, max(bounds.left, rect.right - (bounds.bottom - rect.top) * aspectRatio))
                }
            }
        }
        rect.left = newLeft.coerceAtMost(rect.right - minCropWidth).coerceAtLeast(bounds.left)
    }

    private fun adjustRight(
        rect: RectF, right: Float, bounds: RectF, viewWidth: Int, aspectRatio: Float,
        topMoves: Boolean, bottomMoves: Boolean
    ) {
        var newRight = right
        if (newRight > viewWidth) {
            newRight = viewWidth + (newRight - viewWidth) / 1.05f
            touchOffsetX -= (newRight - viewWidth) / 1.1f
        }
        if (newRight > bounds.right) touchOffsetX -= (newRight - bounds.right) / 2f
        if (bounds.right - newRight < snapRadius) newRight = bounds.right
        if (newRight - rect.left < minCropWidth) newRight = rect.left + minCropWidth
        if (newRight - rect.left > maxCropWidth) newRight = rect.left + maxCropWidth
        if (bounds.right - newRight < snapRadius) newRight = bounds.right
        if (aspectRatio > 0f) {
            var newHeight = (newRight - rect.left) / aspectRatio
            if (newHeight < minCropHeight) {
                newRight = min(bounds.right, rect.left + minCropHeight * aspectRatio)
                newHeight = (newRight - rect.left) / aspectRatio
            }
            if (newHeight > maxCropHeight) {
                newRight = min(bounds.right, rect.left + maxCropHeight * aspectRatio)
                newHeight = (newRight - rect.left) / aspectRatio
            }
            if (topMoves && bottomMoves) {
                newRight = min(newRight, min(bounds.right, rect.left + bounds.height() * aspectRatio))
            } else {
                if (topMoves && rect.bottom - newHeight < bounds.top) {
                    newRight = min(bounds.right, rect.left + (rect.bottom - bounds.top) * aspectRatio)
                    newHeight = (newRight - rect.left) / aspectRatio
                }
                if (bottomMoves && rect.top + newHeight > bounds.bottom) {
                    newRight = min(newRight, min(bounds.right, rect.left + (bounds.bottom - rect.top) * aspectRatio))
                }
            }
        }
        rect.right = newRight.coerceAtLeast(rect.left + minCropWidth).coerceAtMost(bounds.right)
    }

    private fun adjustTop(
        rect: RectF, top: Float, bounds: RectF, aspectRatio: Float,
        leftMoves: Boolean, rightMoves: Boolean
    ) {
        var newTop = top
        if (newTop < bounds.top) {
            newTop = bounds.top + (newTop - bounds.top) / 1.05f
            touchOffsetY -= (newTop - bounds.top) / 1.1f
        }
        if (newTop < bounds.top) touchOffsetY -= (newTop - bounds.top) / 2f
        if (newTop - bounds.top < snapRadius) newTop = bounds.top
        if (rect.bottom - newTop < minCropHeight) newTop = rect.bottom - minCropHeight
        if (rect.bottom - newTop > maxCropHeight) newTop = rect.bottom - maxCropHeight
        if (newTop - bounds.top < snapRadius) newTop = bounds.top
        if (aspectRatio > 0f) {
            var newWidth = (rect.bottom - newTop) * aspectRatio
            if (newWidth < minCropWidth) {
                newTop = max(bounds.top, rect.bottom - minCropWidth / aspectRatio)
                newWidth = (rect.bottom - newTop) * aspectRatio
            }
            if (newWidth > maxCropWidth) {
                newTop = max(bounds.top, rect.bottom - maxCropWidth / aspectRatio)
                newWidth = (rect.bottom - newTop) * aspectRatio
            }
            if (leftMoves && rightMoves) {
                newTop = max(newTop, max(bounds.top, rect.bottom - bounds.width() / aspectRatio))
            } else {
                if (leftMoves && rect.right - newWidth < bounds.left) {
                    newTop = max(bounds.top, rect.bottom - (rect.right - bounds.left) / aspectRatio)
                    newWidth = (rect.bottom - newTop) * aspectRatio
                }
                if (rightMoves && rect.left + newWidth > bounds.right) {
                    newTop = max(newTop, max(bounds.top, rect.bottom - (bounds.right - rect.left) / aspectRatio))
                }
            }
        }
        rect.top = newTop.coerceAtMost(rect.bottom - minCropHeight).coerceAtLeast(bounds.top)
    }

    private fun adjustBottom(
        rect: RectF, bottom: Float, bounds: RectF, viewHeight: Int, aspectRatio: Float,
        leftMoves: Boolean, rightMoves: Boolean
    ) {
        var newBottom = bottom
        if (newBottom > viewHeight) {
            newBottom = viewHeight + (newBottom - viewHeight) / 1.05f
            touchOffsetY -= (newBottom - viewHeight) / 1.1f
        }
        if (newBottom > bounds.bottom) touchOffsetY -= (newBottom - bounds.bottom) / 2f
        if (bounds.bottom - newBottom < snapRadius) newBottom = bounds.bottom
        if (newBottom - rect.top < minCropHeight) newBottom = rect.top + minCropHeight
        if (newBottom - rect.top > maxCropHeight) newBottom = rect.top + maxCropHeight
        if (bounds.bottom - newBottom < snapRadius) newBottom = bounds.bottom
        if (aspectRatio > 0f) {
            var newWidth = (newBottom - rect.top) * aspectRatio
            if (newWidth < minCropWidth) {
                newBottom = min(bounds.bottom, rect.top + minCropWidth / aspectRatio)
                newWidth = (newBottom - rect.top) * aspectRatio
            }
            if (newWidth > maxCropWidth) {
                newBottom = min(bounds.bottom, rect.top + maxCropWidth / aspectRatio)
                newWidth = (newBottom - rect.top) * aspectRatio
            }
            if (leftMoves && rightMoves) {
                newBottom = min(newBottom, min(bounds.bottom, rect.top + bounds.width() / aspectRatio))
            } else {
                if (leftMoves && rect.right - newWidth < bounds.left) {
                    newBottom = min(bounds.bottom, rect.top + (rect.right - bounds.left) / aspectRatio)
                    newWidth = (newBottom - rect.top) * aspectRatio
                }
                if (rightMoves && rect.left + newWidth > bounds.right) {
                    newBottom = min(newBottom, min(bounds.bottom, rect.top + (bounds.right - rect.left) / aspectRatio))
                }
            }
        }
        rect.bottom = newBottom.coerceAtLeast(rect.top + minCropHeight).coerceAtMost(bounds.bottom)
    }

    private fun adjustLeftByAspectRatio(rect: RectF, aspectRatio: Float) {
        rect.left = rect.right - rect.height() * aspectRatio
    }

    private fun adjustTopByAspectRatio(rect: RectF, aspectRatio: Float) {
        rect.top = rect.bottom - rect.width() / aspectRatio
    }

    private fun adjustRightByAspectRatio(rect: RectF, aspectRatio: Float) {
        rect.right = rect.left + rect.height() * aspectRatio
    }

    private fun adjustBottomByAspectRatio(rect: RectF, aspectRatio: Float) {
        rect.bottom = rect.top + rect.width() / aspectRatio
    }

    private fun adjustLeftRightByAspectRatio(rect: RectF, bounds: RectF, aspectRatio: Float) {
        rect.inset((rect.width() - rect.height() * aspectRatio) / 2f, 0f)
        if (rect.left < bounds.left) rect.offset(bounds.left - rect.left, 0f)
        if (rect.right > bounds.right) rect.offset(bounds.right - rect.right, 0f)
    }

    private fun adjustTopBottomByAspectRatio(rect: RectF, bounds: RectF, aspectRatio: Float) {
        rect.inset(0f, (rect.height() - rect.width() / aspectRatio) / 2f)
        if (rect.top < bounds.top) rect.offset(0f, bounds.top - rect.top)
        if (rect.bottom > bounds.bottom) rect.offset(0f, bounds.bottom - rect.bottom)
    }

    private fun ratio(left: Float, top: Float, right: Float, bottom: Float): Float =
        (right - left) / (bottom - top)
}