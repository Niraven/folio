package dev.kiri.session

import dev.kiri.protocol.FoldPosture
import dev.kiri.protocol.ResizeRequest
import kotlin.math.roundToInt

/**
 * User-selectable stream quality preset.
 *
 * Intentionally deterministic per viewport so network jitter never triggers mid-session
 * `RESIZE_DISPLAY` decoder/capture restarts; host-side AIMD bitrate and pacing adapt in-place.
 *
 * - [AUTO]: Balanced 1920 px max long edge at 60 fps — crisp on Fold with compact keyframes.
 * - [CRISP]: Full native viewport resolution at 60 fps for LAN text clarity.
 * - [SMOOTH]: 1440 px max long edge at 60 fps for weak cellular/hotel Wi-Fi.
 */
enum class StreamQualityMode(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    CRISP("crisp", "Crisp (LAN)"),
    SMOOTH("smooth", "Smooth (WAN)");

    fun next(): StreamQualityMode = when (this) {
        AUTO -> CRISP
        CRISP -> SMOOTH
        SMOOTH -> AUTO
    }

    companion object {
        fun fromId(id: String?): StreamQualityMode =
            entries.firstOrNull { it.id == id } ?: AUTO
    }
}

/**
 * Pure sizing and IDR-cooldown helpers (unit-tested on the JVM).
 */
object StreamAdaptation {
    const val AUTO_MAX_LONG_EDGE = 1920
    const val SMOOTH_MAX_LONG_EDGE = 1440

    /**
     * Compute the effective [ResizeRequest] for the given viewport and preset.
     * Preserves aspect ratio and always returns even pixel dimensions >= 64 at 60 fps.
     */
    fun effectiveResizeRequest(
        viewportWidth: Int,
        viewportHeight: Int,
        scaleX100: Int,
        posture: FoldPosture,
        mirror: Boolean,
        mode: StreamQualityMode
    ): ResizeRequest {
        val rawW = (viewportWidth and -2).coerceAtLeast(64)
        val rawH = (viewportHeight and -2).coerceAtLeast(64)
        val maxLongEdge = when (mode) {
            StreamQualityMode.CRISP -> Int.MAX_VALUE
            StreamQualityMode.AUTO -> AUTO_MAX_LONG_EDGE
            StreamQualityMode.SMOOTH -> SMOOTH_MAX_LONG_EDGE
        }
        val longEdge = maxOf(rawW, rawH)
        if (longEdge <= maxLongEdge) {
            return ResizeRequest(rawW, rawH, scaleX100, 60, posture, mirror = mirror)
        }
        val factor = maxLongEdge.toDouble() / longEdge.toDouble()
        val scaledW = ((rawW * factor).roundToInt() and -2).coerceAtLeast(64)
        val scaledH = ((rawH * factor).roundToInt() and -2).coerceAtLeast(64)
        return ResizeRequest(scaledW, scaledH, scaleX100, 60, posture, mirror = mirror)
    }

    /**
     * RTT-aware cooldown between loss-triggered REQUEST_IDR frames.
     * Prevents firing overlapping keyframe bursts faster than 1 WAN round-trip + IDR delivery.
     */
    fun lossIdrCooldownMs(rttMs: Float): Long {
        if (rttMs <= 0f) return 450L
        return maxOf(450L, (rttMs * 3.5f).toLong()).coerceAtMost(1_500L)
    }
}
