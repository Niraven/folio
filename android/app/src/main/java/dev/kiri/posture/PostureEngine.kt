package dev.kiri.posture

import android.graphics.Rect
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowLayoutInfo
import dev.kiri.protocol.FoldPosture

data class PostureGeometry(
    val posture: FoldPosture,
    val layoutRev: Int,
    val targetWidthPx: Int,
    val targetHeightPx: Int,
    val scaleX100: Int,
    val hingeBoundsPx: Rect?,
    val dockStrictlyAboveCrease: Boolean
)

/**
 * Jetpack WindowManager FoldingFeature posture state machine for Android foldables.
 * Computes exact usable Mac virtual display dimensions per posture and enforces monotonic layout_rev
 * so positional taps are suspended until the host confirms the resized frame.
 */
class PostureEngine {
    private var currentRev: Int = 0
    private var lastSignature: String = ""

    fun evaluate(
        layoutInfo: WindowLayoutInfo,
        windowWidthPx: Int,
        windowHeightPx: Int,
        density: Float,
        isInMultiWindowMode: Boolean,
        isExternalDisplay: Boolean = false
    ): PostureGeometry? {
        val fold = layoutInfo.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()

        val posture: FoldPosture
        val macW: Int
        val macH: Int
        val aboveCrease: Boolean

        when {
            isExternalDisplay -> {
                posture = FoldPosture.EXTERNAL_MONITOR
                macW = windowWidthPx.coerceIn(1280, 3840)
                macH = windowHeightPx.coerceIn(720, 2160)
                aboveCrease = false
            }
            isInMultiWindowMode -> {
                posture = FoldPosture.SPLIT_SCREEN
                macW = windowWidthPx.coerceAtLeast(360)
                macH = windowHeightPx.coerceAtLeast(360)
                aboveCrease = false
            }
            fold != null &&
                fold.state == FoldingFeature.State.HALF_OPENED &&
                fold.orientation == FoldingFeature.Orientation.HORIZONTAL -> {
                // Flex-Laptop mode: Mac virtual display fills strictly above the hinge crease (Dock stays above crease!)
                posture = FoldPosture.FLEX_LAPTOP
                macW = windowWidthPx.coerceAtLeast(640)
                macH = (fold.bounds.top).coerceAtLeast(360)
                aboveCrease = true
            }
            windowWidthPx.toFloat() / density >= 600f -> {
                posture = FoldPosture.UNFOLDED
                macW = windowWidthPx.coerceAtLeast(720)
                macH = windowHeightPx.coerceAtLeast(720)
                aboveCrease = false
            }
            else -> {
                posture = FoldPosture.COVER
                macW = windowWidthPx.coerceAtLeast(360)
                macH = windowHeightPx.coerceAtLeast(640)
                aboveCrease = false
            }
        }

        // Round to even dimensions required by VideoToolbox / MediaCodec 4:2:0 encoders
        val evenW = (macW and 1.inv()).coerceAtLeast(360)
        val evenH = (macH and 1.inv()).coerceAtLeast(360)
        val scaleX100 = (density * 100f).toInt().coerceIn(100, 300)
        val sig = "${posture.code}:$evenW:$evenH:$scaleX100:${fold?.bounds}"
        if (sig == lastSignature) return null

        lastSignature = sig
        currentRev += 1
        return PostureGeometry(
            posture = posture,
            layoutRev = currentRev,
            targetWidthPx = evenW,
            targetHeightPx = evenH,
            scaleX100 = scaleX100,
            hingeBoundsPx = fold?.bounds,
            dockStrictlyAboveCrease = aboveCrease
        )
    }

    fun currentRevision(): Int = currentRev
}