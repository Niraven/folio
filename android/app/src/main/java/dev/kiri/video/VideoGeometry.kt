package dev.kiri.video

import kotlin.math.roundToInt

data class VideoSize(val width: Int, val height: Int) {
    fun fit(viewport: VideoSize): VideoSize {
        val scale = minOf(viewport.width.toDouble() / width, viewport.height.toDouble() / height)
        return VideoSize((width * scale).roundToInt(), (height * scale).roundToInt())
    }
}

internal fun visibleSize(
    width: Int, height: Int, left: Int? = null, top: Int? = null, right: Int? = null, bottom: Int? = null
): VideoSize? {
    if (width <= 0 || height <= 0) return null
    if (left == null || top == null || right == null || bottom == null ||
        left !in 0..right || top !in 0..bottom || right >= width || bottom >= height
    ) return VideoSize(width, height)
    return VideoSize(right - left + 1, bottom - top + 1)
}

internal data class Panes(val videoHeight: Int, val deckTop: Int)

internal fun panes(height: Int, windowY: Int, hingeTop: Int, hingeBottom: Int): Panes {
    val top = hingeTop - windowY
    val bottom = hingeBottom - windowY
    return if (top in 1 until height && bottom in top until height) Panes(top, bottom)
    else Panes(height, height)
}