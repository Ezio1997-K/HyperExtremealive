package com.frederic22.hyperextreme.vivo

import kotlin.math.max
import kotlin.math.min

/** 归一化居中裁切取景器（x/y 为视口中心 [0,1]，zoom 为放大倍率 [1,8]）。 */
class VivoPhotoViewport {
    private var imageAspect = 1f
    private var viewAspect = 1f
    private var zoom = 1f
    private var x = 0.5f
    private var y = 0.5f
    private var measured = false

    fun dimensions(imageWidth: Int, imageHeight: Int, viewWidth: Int, viewHeight: Int) {
        require(imageWidth >= 1 && imageHeight >= 1 && viewWidth >= 1 && viewHeight >= 1) {
            "Empty viewport"
        }
        imageAspect = imageWidth.toFloat() / imageHeight.toFloat()
        viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        measured = true
        clamp()
    }

    fun width(): Float = min(1f, viewAspect / imageAspect) / zoom
    fun height(): Float = min(1f, imageAspect / viewAspect) / zoom
    fun left(): Float = x - width() / 2f
    fun top(): Float = y - height() / 2f
    fun zoom(): Float = zoom
    fun centerX(): Float = x
    fun centerY(): Float = y

    fun restore(cx: Float, cy: Float, scale: Float) {
        x = if (cx.isFinite()) cx else 0.5f
        y = if (cy.isFinite()) cy else 0.5f
        zoom = (if (scale.isFinite()) scale else 1f).coerceIn(1f, 8f)
        clamp()
    }

    fun reset() = restore(0.5f, 0.5f, 1f)

    fun drag(dx: Float, dy: Float) {
        if (dx.isFinite()) x -= dx * width()
        if (dy.isFinite()) y -= dy * height()
        clamp()
    }

    fun scale(factor: Float, focusX: Float, focusY: Float) {
        if (!factor.isFinite() || factor <= 0f || !focusX.isFinite() || !focusY.isFinite()) return
        val oldW = width()
        val oldH = height()
        zoom = (zoom * factor).coerceIn(1f, 8f)
        x += (focusX - 0.5f) * (oldW - width())
        y += (focusY - 0.5f) * (oldH - height())
        clamp()
    }

    private fun clamp() {
        if (!measured) return
        val halfW = width() / 2f
        val halfH = height() / 2f
        x = max(halfW, min(1f - halfW, x))
        y = max(halfH, min(1f - halfH, y))
    }
}
