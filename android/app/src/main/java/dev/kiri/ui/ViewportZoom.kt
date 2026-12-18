package dev.kiri.ui

import kotlin.math.max

/**
 * Pure local viewport zoom and pan math for the mirrored Mac display surface.
 *
 * The video surface is centered at its aspect-fitted size `(contentW, contentH)` inside
 * `(viewportW, viewportH)` and rendered with `graphicsLayer(scaleX = scale, scaleY = scale,
 * translationX = panX, translationY = panY)`. Keeping this transform pure lets us map
 * untransformed touch coordinates back to exact normalized `[0, 1]` Mac display coordinates
 * without gesture feedback loops.
 */
internal data class ViewportTransform(
    val scale: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f
) {
    val isZoomed: Boolean
        get() = scale > ZOOMED_THRESHOLD

    fun clamp(viewportW: Float, viewportH: Float, contentW: Float, contentH: Float): ViewportTransform {
        val clampedScale = scale.coerceIn(MIN_SCALE, MAX_SCALE)
        if (clampedScale <= ZOOMED_THRESHOLD || viewportW <= 0f || viewportH <= 0f || contentW <= 0f || contentH <= 0f) {
            return Identity
        }
        val maxPanX = max(0f, (contentW * clampedScale - viewportW) * 0.5f)
        val maxPanY = max(0f, (contentH * clampedScale - viewportH) * 0.5f)
        return ViewportTransform(
            scale = clampedScale,
            panX = panX.coerceIn(-maxPanX, maxPanX),
            panY = panY.coerceIn(-maxPanY, maxPanY)
        )
    }

    fun zoomAndPan(
        scaleFactor: Float,
        focusX: Float,
        focusY: Float,
        panDx: Float,
        panDy: Float,
        viewportW: Float,
        viewportH: Float,
        contentW: Float,
        contentH: Float
    ): ViewportTransform {
        if (viewportW <= 0f || viewportH <= 0f || contentW <= 0f || contentH <= 0f) return Identity
        val safeFactor = if (scaleFactor.isFinite() && scaleFactor > 0f) scaleFactor else 1f
        val nextScale = (scale * safeFactor).coerceIn(MIN_SCALE, MAX_SCALE)
        val actualFactor = if (scale > 0f) nextScale / scale else 1f
        val cx = viewportW * 0.5f
        val cy = viewportH * 0.5f
        val nextPanX = (focusX - cx) * (1f - actualFactor) + panX * actualFactor + panDx
        val nextPanY = (focusY - cy) * (1f - actualFactor) + panY * actualFactor + panDy
        return ViewportTransform(nextScale, nextPanX, nextPanY).clamp(viewportW, viewportH, contentW, contentH)
    }

    fun viewportToNormalized(
        x: Float,
        y: Float,
        viewportW: Float,
        viewportH: Float,
        contentW: Float,
        contentH: Float
    ): Pair<Float, Float> {
        if (contentW <= 0f || contentH <= 0f || scale <= 0f) return 0.5f to 0.5f
        val cx = viewportW * 0.5f
        val cy = viewportH * 0.5f
        val localX = (x - cx - panX) / scale + contentW * 0.5f
        val localY = (y - cy - panY) / scale + contentH * 0.5f
        return (localX / contentW).coerceIn(0f, 1f) to (localY / contentH).coerceIn(0f, 1f)
    }

    companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 3.5f
        const val ZOOMED_THRESHOLD = 1.02f
        val Identity = ViewportTransform()

        fun fillScale(viewportW: Float, viewportH: Float, contentW: Float, contentH: Float): Float {
            if (viewportW <= 0f || viewportH <= 0f || contentW <= 0f || contentH <= 0f) return MIN_SCALE
            return max(viewportW / contentW, viewportH / contentH).coerceIn(MIN_SCALE, MAX_SCALE)
        }
    }
}
