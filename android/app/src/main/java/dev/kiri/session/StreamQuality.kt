package dev.kiri.session

import dev.kiri.protocol.FoldPosture
import dev.kiri.protocol.ResizeRequest
import kotlin.math.roundToInt

/**
 * User-selectable stream quality preset.
 *
 * - [AUTO]: Full native viewport resolution on low-RTT LAN, automatically stepping down
 *   capture resolution (still at 60 fps) over WAN or packet loss so keyframes stay compact
 *   and never trigger incomplete-frame stalls.
 * - [CRISP]: Always full native viewport resolution at 60 fps.
 * - [SMOOTH]: Caps long edge to 1440 px at 60 fps for minimal keyframe bursts on mobile/WAN.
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
 * Pure adaptive sizing and IDR-cooldown helpers (unit-tested on the JVM).
 */
object StreamAdaptation {
    /** RTT above which AUTO mode treats the link as WAN and caps capture long edge. */
    const val WAN_RTT_THRESHOLD_MS = 30f
    const val AUTO_WAN_MAX_LONG_EDGE = 1600
    const val AUTO_CONSTRAINED_MAX_LONG_EDGE = 1280
    const val SMOOTH_MAX_LONG_EDGE = 1440

    /**
     * Compute the effective [ResizeRequest] for the given viewport and network conditions.
     * Preserves aspect ratio and always returns even pixel dimensions >= 64.
     */
    fun effectiveResizeRequest(
        viewportWidth: Int,
        viewportHeight: Int,
        scaleX100: Int,
        posture: FoldPosture,
        mirror: Boolean,
        mode: StreamQualityMode,
        rttMs: Float,
        wanConstrained: Boolean
    ): ResizeRequest {
        val rawW = (viewportWidth and -2).coerceAtLeast(64)
        val rawH = (viewportHeight and -2).coerceAtLeast(64)
        val maxLongEdge = when (mode) {
            StreamQualityMode.CRISP -> Int.MAX_VALUE
            StreamQualityMode.SMOOTH -> SMOOTH_MAX_LONG_EDGE
            StreamQualityMode.AUTO -> when {
                wanConstrained -> AUTO_CONSTRAINED_MAX_LONG_EDGE
                rttMs > WAN_RTT_THRESHOLD_MS -> AUTO_WAN_MAX_LONG_EDGE
                else -> Int.MAX_VALUE
            }
        }
        val targetFps = if (mode != StreamQualityMode.SMOOTH && !wanConstrained && rttMs in 0.1f..12f) 120 else 60
        val longEdge = maxOf(rawW, rawH)
        if (longEdge <= maxLongEdge) {
            return ResizeRequest(rawW, rawH, scaleX100, targetFps, posture, mirror = mirror)
        }
        val factor = maxLongEdge.toDouble() / longEdge.toDouble()
        val scaledW = ((rawW * factor).roundToInt() and -2).coerceAtLeast(64)
        val scaledH = ((rawH * factor).roundToInt() and -2).coerceAtLeast(64)
        return ResizeRequest(scaledW, scaledH, scaleX100, targetFps, posture, mirror = mirror)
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
