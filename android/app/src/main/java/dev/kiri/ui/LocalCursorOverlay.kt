package dev.kiri.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.kiri.video.VideoSize
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest

private const val CURSOR_IDLE_FADE_MS = 2_500L

/**
 * High-frequency local cursor state for 120 Hz trackpad feedback.
 *
 * [position] is read only inside the [Canvas] draw lambda so 120 Hz cursor updates never trigger
 * Compose recomposition. [activityPulse] resets the idle fade timer without recomposing either.
 */
@Stable
internal class LocalCursorState {
    var position by mutableStateOf(Offset(0.5f, 0.5f))
        private set

    internal val activityPulse = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    fun onMove(nx: Float, ny: Float) {
        position = Offset(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f))
        activityPulse.tryEmit(Unit)
    }
}

/**
 * Zero-recomposition 120 Hz local cursor overlay mapped through [fitSize] and [zoom].
 *
 * Draws a crisp macOS-style vector pointer arrow (subtle drop shadow, pure white fill,
 * 1.5dp black outline) and smoothly fades to `0f` alpha after 2.5s of inactivity.
 */
@Composable
internal fun LocalCursorOverlay(
    state: LocalCursorState,
    enabled: Boolean,
    fitSize: VideoSize,
    zoom: ViewportTransform,
    modifier: Modifier = Modifier
) {
    var visible by remember { mutableStateOf(false) }

    LaunchedEffect(enabled, state) {
        if (!enabled) {
            visible = false
            return@LaunchedEffect
        }
        state.activityPulse.collectLatest {
            visible = true
            delay(CURSOR_IDLE_FADE_MS)
            visible = false
        }
    }

    val alphaState = animateFloatAsState(
        targetValue = if (enabled && visible) 1f else 0f,
        animationSpec = tween(durationMillis = if (visible) 75 else 260),
        label = "LocalCursorAlpha"
    )

    val density = LocalDensity.current.density
    val arrowPath = remember(density) {
        Path().apply {
            val s = density
            moveTo(0f, 0f)
            lineTo(0f, 17.5f * s)
            lineTo(4.2f * s, 13.6f * s)
            lineTo(7.2f * s, 20.0f * s)
            lineTo(9.8f * s, 18.8f * s)
            lineTo(6.8f * s, 12.4f * s)
            lineTo(12.4f * s, 12.4f * s)
            close()
        }
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        val currentAlpha = alphaState.value
        if (currentAlpha <= 0.005f) return@Canvas

        val norm = state.position
        val contentW = fitSize.width.toFloat().coerceAtLeast(1f)
        val contentH = fitSize.height.toFloat().coerceAtLeast(1f)
        val localX = norm.x * contentW
        val localY = norm.y * contentH
        val vx = (localX - contentW * 0.5f) * zoom.scale + size.width * 0.5f + zoom.panX
        val vy = (localY - contentH * 0.5f) * zoom.scale + size.height * 0.5f + zoom.panY

        val outlineStroke = Stroke(
            width = 1.5.dp.toPx(),
            join = StrokeJoin.Round,
            cap = StrokeCap.Round
        )

        // Subtle drop shadow
        translate(left = vx + 1.dp.toPx(), top = vy + 1.5.dp.toPx()) {
            drawPath(
                path = arrowPath,
                color = Color.Black.copy(alpha = 0.28f * currentAlpha)
            )
        }

        // Crisp white arrow with 1.5dp black outline
        translate(left = vx, top = vy) {
            drawPath(
                path = arrowPath,
                color = Color.White.copy(alpha = currentAlpha)
            )
            drawPath(
                path = arrowPath,
                color = Color.Black.copy(alpha = currentAlpha),
                style = outlineStroke
            )
        }
    }
}
