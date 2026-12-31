package dev.kiri.ui

import android.view.MotionEvent
import dev.kiri.protocol.PointerEvent
import dev.kiri.protocol.PointerKind
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure multi-touch and trackpad state machine for the remote Mac display surface.
 *
 * Designed to run on the JVM in unit tests without Android framework mocks, with
 * [onMotionEvent] as a thin adapter from Android [MotionEvent].
 *
 * Gestures:
 * - Direct mode:
 *   - 1-finger tap or drag: left click / drag (left-down deferred briefly so a
 *     second finger arriving for scroll/right-click never causes a stray click).
 *   - 2-finger pan: smooth pixel-accurate macOS scroll (natural direction).
 *   - 2-finger tap: macOS right-click at midpoint.
 *   - 2-finger pinch: zoom in/out (throttled discrete steps).
 * - Trackpad mode:
 *   - 1-finger move: velocity-scaled relative cursor movement.
 *   - 1-finger quick tap: left click at current cursor.
 *   - 1-finger double-tap-and-hold drag: left-button drag.
 *   - 2-finger pan / tap / pinch: scroll / right-click / zoom.
 */
internal class SurfaceTouchController(
    private val sink: (PointerEvent) -> Unit,
    private val coordMapper: (x: Float, y: Float, w: Float, h: Float) -> Pair<Float, Float> = { x, y, w, h ->
        (x / w).coerceIn(0f, 1f) to (y / h).coerceIn(0f, 1f)
    },
    private val isZoomed: () -> Boolean = { false },
    private val onViewportGesture: ((scaleFactor: Float, focusX: Float, focusY: Float, panDx: Float, panDy: Float) -> Unit)? = null,
    private val density: Float = 1f
) {
    private val d = density.coerceAtLeast(1f)
    private val directSlop = 8f * d
    private val trackpadTapSlop = 8f * d
    private val twoFingerScrollSlop = 8f * d
    private val localPinchTrigger = 14f * d
    enum class Action { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL }

    data class TouchPoint(val id: Int, val x: Float, val y: Float)

    var mode: SurfaceInputMode = SurfaceInputMode.DIRECT
        set(value) {
            if (field != value) {
                cancel()
                field = value
            }
        }

    private enum class Gesture {
        IDLE,
        DIRECT_PENDING,
        DIRECT_DRAG,
        TRACKPAD_MOVE,
        TRACKPAD_DRAG,
        TWO_FINGER
    }

    private var cursorX = 0.5f
    private var cursorY = 0.5f
    private var gesture = Gesture.IDLE
    private var primaryId = -1
    private var startX = 0f
    private var startY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downTimeMs = 0L
    private var lastTapUpMs = 0L
    private var movedBeyondSlop = false

    // Two-finger tracking
    private var twoFingerStartMs = 0L
    private var twoFingerMidX = 0f
    private var twoFingerMidY = 0f
    private var twoFingerLastMidX = 0f
    private var twoFingerLastMidY = 0f
    private var twoFingerStartSpan = 0f
    private var twoFingerLastPinchSpan = 0f
    private var twoFingerScrolled = false
    private var twoFingerPinched = false
    private var twoFingerNeedsReanchor = false
    private var lastPinchEmitMs = 0L

    fun onMotionEvent(event: MotionEvent, width: Int, height: Int) {
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> Action.DOWN
            MotionEvent.ACTION_POINTER_DOWN -> Action.POINTER_DOWN
            MotionEvent.ACTION_MOVE -> Action.MOVE
            MotionEvent.ACTION_POINTER_UP -> Action.POINTER_UP
            MotionEvent.ACTION_UP -> Action.UP
            MotionEvent.ACTION_CANCEL -> Action.CANCEL
            else -> return
        }
        val count = event.pointerCount
        val points = ArrayList<TouchPoint>(count)
        for (i in 0 until count) {
            points.add(TouchPoint(event.getPointerId(i), event.getX(i), event.getY(i)))
        }
        onTouch(action, points, event.actionIndex, event.eventTime, width, height)
    }

    fun onTouch(
        action: Action,
        points: List<TouchPoint>,
        actionIndex: Int,
        timeMs: Long,
        width: Int,
        height: Int
    ) {
        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()

        when (action) {
            Action.CANCEL -> cancel()

            Action.DOWN -> {
                val p = points.firstOrNull() ?: return
                primaryId = p.id
                startX = p.x
                startY = p.y
                lastX = p.x
                lastY = p.y
                downTimeMs = timeMs
                movedBeyondSlop = false

                if (mode == SurfaceInputMode.DIRECT) {
                    gesture = Gesture.DIRECT_PENDING
                } else {
                    val isDoubleTap = lastTapUpMs > 0L && (timeMs - lastTapUpMs) <= DOUBLE_TAP_WINDOW_MS
                    if (isDoubleTap) {
                        gesture = Gesture.TRACKPAD_DRAG
                        emit(atCursor(PointerKind.LEFT_DOWN))
                    } else {
                        gesture = Gesture.TRACKPAD_MOVE
                    }
                }
            }

            Action.POINTER_DOWN -> {
                if (points.size >= 2 && gesture != Gesture.TWO_FINGER) {
                    if (gesture == Gesture.DIRECT_DRAG || gesture == Gesture.TRACKPAD_DRAG) {
                        emit(atCursor(PointerKind.LEFT_UP))
                    }
                    lastTapUpMs = 0L
                    beginTwoFinger(points[0], points[1], timeMs)
                } else if (gesture == Gesture.TWO_FINGER && points.size == 2 && twoFingerNeedsReanchor) {
                    val a = points[0]
                    val b = points[1]
                    twoFingerLastMidX = (a.x + b.x) * 0.5f
                    twoFingerLastMidY = (a.y + b.y) * 0.5f
                    twoFingerLastPinchSpan = hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
                    twoFingerNeedsReanchor = false
                }
            }

            Action.MOVE -> {
                when (gesture) {
                    Gesture.DIRECT_PENDING -> {
                        val p = points.find { it.id == primaryId } ?: points.firstOrNull() ?: return
                        val dist = hypot((p.x - startX).toDouble(), (p.y - startY).toDouble()).toFloat()
                        if (dist >= directSlop) {
                            gesture = Gesture.DIRECT_DRAG
                            movedBeyondSlop = true
                            val (sx, sy) = norm(startX, startY, w, h)
                            val (nx, ny) = norm(p.x, p.y, w, h)
                            emit(PointerEvent(PointerKind.MOVE_ABSOLUTE, sx, sy))
                            emit(PointerEvent(PointerKind.LEFT_DOWN, sx, sy))
                            emit(PointerEvent(PointerKind.MOVE_ABSOLUTE, nx, ny))
                        }
                        lastX = p.x
                        lastY = p.y
                    }

                    Gesture.DIRECT_DRAG -> {
                        val p = points.find { it.id == primaryId } ?: points.firstOrNull() ?: return
                        lastX = p.x
                        lastY = p.y
                        val (nx, ny) = norm(p.x, p.y, w, h)
                        emit(PointerEvent(PointerKind.MOVE_ABSOLUTE, nx, ny))
                    }

                    Gesture.TRACKPAD_MOVE, Gesture.TRACKPAD_DRAG -> {
                        val p = points.find { it.id == primaryId } ?: points.firstOrNull() ?: return
                        val dx = p.x - lastX
                        val dy = p.y - lastY
                        val totalDist = hypot((p.x - startX).toDouble(), (p.y - startY).toDouble()).toFloat()
                        if (totalDist >= trackpadTapSlop) movedBeyondSlop = true
                        if (abs(dx) > 0.25f || abs(dy) > 0.25f) {
                            val gain = trackpadGain(hypot(dx.toDouble(), dy.toDouble()).toFloat())
                            emit(PointerEvent(PointerKind.MOVE_RELATIVE, 0f, 0f, dx = dx * gain, dy = dy * gain))
                            lastX = p.x
                            lastY = p.y
                        }
                    }

                    Gesture.TWO_FINGER -> {
                        if (points.size < 2) return
                        handleTwoFingerMove(points[0], points[1], timeMs, w, h)
                    }

                    Gesture.IDLE -> Unit
                }
            }

            Action.POINTER_UP -> {
                val remaining = points.size - 1
                if (gesture == Gesture.TWO_FINGER && remaining == 1) {
                    twoFingerNeedsReanchor = true
                }
                if (gesture == Gesture.TWO_FINGER && points.size <= 2) {
                    if (!twoFingerScrolled && !twoFingerPinched &&
                        (timeMs - twoFingerStartMs) <= TWO_FINGER_TAP_MS
                    ) {
                        if (mode == SurfaceInputMode.DIRECT) {
                            val (nx, ny) = norm(twoFingerMidX, twoFingerMidY, w, h)
                            emit(PointerEvent(PointerKind.MOVE_ABSOLUTE, nx, ny))
                            emit(PointerEvent(PointerKind.RIGHT_DOWN, nx, ny))
                            emit(PointerEvent(PointerKind.RIGHT_UP, nx, ny))
                        } else {
                            emit(atCursor(PointerKind.RIGHT_DOWN))
                            emit(atCursor(PointerKind.RIGHT_UP))
                        }
                        twoFingerScrolled = true // prevent firing twice on final UP
                    }
                }
            }

            Action.UP -> {
                val p = points.getOrNull(actionIndex) ?: points.firstOrNull()
                val ux = p?.x ?: lastX
                val uy = p?.y ?: lastY
                when (gesture) {
                    Gesture.DIRECT_PENDING -> {
                        val (nx, ny) = norm(ux, uy, w, h)
                        if (timeMs - downTimeMs >= LONG_PRESS_MS) {
                            emit(PointerEvent(PointerKind.MOVE_ABSOLUTE, nx, ny))
                            emit(PointerEvent(PointerKind.RIGHT_DOWN, nx, ny))
                            emit(PointerEvent(PointerKind.RIGHT_UP, nx, ny))
                        } else {
                            emit(PointerEvent(PointerKind.MOVE_ABSOLUTE, nx, ny))
                            emit(PointerEvent(PointerKind.LEFT_DOWN, nx, ny))
                            emit(PointerEvent(PointerKind.LEFT_UP, nx, ny))
                        }
                    }

                    Gesture.DIRECT_DRAG -> {
                        val (nx, ny) = norm(ux, uy, w, h)
                        emit(PointerEvent(PointerKind.LEFT_UP, nx, ny))
                    }

                    Gesture.TRACKPAD_MOVE -> {
                        if (!movedBeyondSlop && (timeMs - downTimeMs) <= TRACKPAD_TAP_MS) {
                            emit(atCursor(PointerKind.LEFT_DOWN))
                            emit(atCursor(PointerKind.LEFT_UP))
                            lastTapUpMs = timeMs
                        } else {
                            lastTapUpMs = 0L
                        }
                    }

                    Gesture.TRACKPAD_DRAG -> {
                        emit(atCursor(PointerKind.LEFT_UP))
                        lastTapUpMs = 0L
                    }

                    Gesture.TWO_FINGER, Gesture.IDLE -> Unit
                }
                reset()
            }
        }
    }

    fun cancel() {
        if (gesture == Gesture.DIRECT_DRAG || gesture == Gesture.TRACKPAD_DRAG) {
            emit(atCursor(PointerKind.LEFT_UP))
        }
        lastTapUpMs = 0L
        reset()
    }

    private fun beginTwoFinger(a: TouchPoint, b: TouchPoint, timeMs: Long) {
        gesture = Gesture.TWO_FINGER
        twoFingerStartMs = timeMs
        twoFingerMidX = (a.x + b.x) * 0.5f
        twoFingerMidY = (a.y + b.y) * 0.5f
        twoFingerLastMidX = twoFingerMidX
        twoFingerLastMidY = twoFingerMidY
        twoFingerStartSpan = hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
        twoFingerLastPinchSpan = twoFingerStartSpan
        twoFingerScrolled = false
        twoFingerPinched = false
        twoFingerNeedsReanchor = false
    }

    private fun handleTwoFingerMove(a: TouchPoint, b: TouchPoint, timeMs: Long, w: Float, h: Float) {
        val midX = (a.x + b.x) * 0.5f
        val midY = (a.y + b.y) * 0.5f
        val span = hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
        val dx = midX - twoFingerLastMidX
        val dy = midY - twoFingerLastMidY

        if (onViewportGesture != null) {
            if (!twoFingerPinched && !twoFingerScrolled && abs(span - twoFingerStartSpan) >= localPinchTrigger) {
                twoFingerPinched = true
                twoFingerLastPinchSpan = span
                twoFingerLastMidX = midX
                twoFingerLastMidY = midY
                return
            }
            if (twoFingerPinched) {
                val scaleFactor = if (twoFingerLastPinchSpan > 1f) span / twoFingerLastPinchSpan else 1f
                onViewportGesture.invoke(scaleFactor, midX, midY, dx, dy)
                twoFingerLastPinchSpan = span
                twoFingerLastMidX = midX
                twoFingerLastMidY = midY
                return
            }
            val totalPan = hypot((midX - twoFingerMidX).toDouble(), (midY - twoFingerMidY).toDouble()).toFloat()
            if (mode == SurfaceInputMode.DIRECT && isZoomed() && (twoFingerScrolled || totalPan >= twoFingerScrollSlop)) {
                twoFingerScrolled = true
                if (abs(dx) >= 0.25f || abs(dy) >= 0.25f) {
                    onViewportGesture.invoke(1f, midX, midY, dx, dy)
                    twoFingerLastMidX = midX
                    twoFingerLastMidY = midY
                    twoFingerLastPinchSpan = span
                }
                return
            }
        } else {
            val spanDelta = span - twoFingerLastPinchSpan
            if (!twoFingerScrolled && abs(span - twoFingerStartSpan) >= PINCH_TRIGGER_PX) {
                twoFingerPinched = true
            }
            if (twoFingerPinched && abs(spanDelta) >= PINCH_STEP_PX && (timeMs - lastPinchEmitMs) >= PINCH_THROTTLE_MS) {
                val pinchDy = if (spanDelta > 0f) 1f else -1f
                if (mode == SurfaceInputMode.DIRECT) {
                    val (nx, ny) = norm(midX, midY, w, h)
                    emit(PointerEvent(PointerKind.PINCH, nx, ny, dy = pinchDy))
                } else {
                    emit(atCursor(PointerKind.PINCH, dy = pinchDy))
                }
                twoFingerLastPinchSpan = span
                lastPinchEmitMs = timeMs
                return
            }
        }

        val totalPan = hypot((midX - twoFingerMidX).toDouble(), (midY - twoFingerMidY).toDouble()).toFloat()
        if (totalPan >= twoFingerScrollSlop) {
            twoFingerScrolled = true
        }
        if (twoFingerScrolled && (abs(dx) >= 0.5f || abs(dy) >= 0.5f)) {
            if (mode == SurfaceInputMode.DIRECT) {
                val (nx, ny) = norm(midX, midY, w, h)
                emit(
                    PointerEvent(
                        kind = PointerKind.SCROLL,
                        xNorm = nx,
                        yNorm = ny,
                        dx = dx * SCROLL_GAIN,
                        dy = dy * SCROLL_GAIN
                    )
                )
            } else {
                emit(atCursor(PointerKind.SCROLL, dx = dx * SCROLL_GAIN, dy = dy * SCROLL_GAIN))
            }
            twoFingerLastMidX = midX
            twoFingerLastMidY = midY
        }
    }

    private fun reset() {
        gesture = Gesture.IDLE
        primaryId = -1
        movedBeyondSlop = false
        twoFingerScrolled = false
        twoFingerPinched = false
        twoFingerNeedsReanchor = false
    }

    private fun norm(x: Float, y: Float, w: Float, h: Float): Pair<Float, Float> = coordMapper(x, y, w, h)

    // In TRACKPAD mode, (-1f, -1f) tells the host to act at the live Mac cursor without warping.
    private fun atCursor(kind: PointerKind, dx: Float = 0f, dy: Float = 0f): PointerEvent =
        if (mode == SurfaceInputMode.TRACKPAD) {
            PointerEvent(kind, CURRENT_CURSOR, CURRENT_CURSOR, dx = dx, dy = dy)
        } else {
            PointerEvent(kind, cursorX, cursorY, dx = dx, dy = dy)
        }

    private fun emit(event: PointerEvent) {
        if (event.xNorm >= 0f && event.yNorm >= 0f) {
            cursorX = event.xNorm.coerceIn(0f, 1f)
            cursorY = event.yNorm.coerceAtLeast(0f).coerceAtMost(1f)
        }
        sink(event)
    }

    private fun trackpadGain(speedPx: Float): Float {
        // Smooth macOS-like acceleration: precise at micro-speeds, brisk across wide displays.
        val dp = speedPx / d
        val t = ((dp - 0.8f) / 10f).coerceIn(0f, 1f)
        val smooth = t * t * (3f - 2f * t)
        return 0.65f + smooth * 1.45f
    }

    private companion object {
        const val CURRENT_CURSOR = -1f
        const val PINCH_TRIGGER_PX = 42f
        const val PINCH_STEP_PX = 36f
        const val PINCH_THROTTLE_MS = 120L
        const val TWO_FINGER_TAP_MS = 280L
        const val TRACKPAD_TAP_MS = 260L
        const val DOUBLE_TAP_WINDOW_MS = 300L
        const val LONG_PRESS_MS = 450L
        const val SCROLL_GAIN = 1.2f
    }
}