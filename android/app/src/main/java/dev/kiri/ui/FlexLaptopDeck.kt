package dev.kiri.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kiri.protocol.ControlFrame
import dev.kiri.protocol.ControlType
import dev.kiri.protocol.PointerEvent
import dev.kiri.protocol.PointerKind
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/*
 * ============================================================================
 *  Kiri Flex-Laptop Deck  (lower half of a half-opened foldable)
 * ============================================================================
 *
 *  Everything that lives BELOW the hinge crease: a real multi-touch precision
 *  trackpad, the sticky-modifier + chord key bar, and the agent bar.
 *
 *  Wire contract (see dev.kiri.protocol):
 *    - pointer -> ControlType.INPUT_POINTER, payload = PointerEvent.encode()
 *    - key     -> ControlType.INPUT_KEY,     payload = DeckKey.encodePayload()
 *                 (macOS host parses keycode:u16, modifiers:u16, flags:u8, utf8 text)
 *    - agent   -> ControlType.AGENT_PAUSE / AGENT_STOP (host answers AGENT_STOP_ACK)
 *
 *  The deck is transport-agnostic: it only emits semantic events through
 *  callbacks, so the host can route them to KiriSessionService (or any future
 *  transport) without the deck knowing about sockets, revisions or postures.
 * ============================================================================
 */

// ---------------------------------------------------------------------------
// Palette (kept in sync with the app shell tokens in dev.kiri.app.MainActivity)
// ---------------------------------------------------------------------------

object DeckPalette {
    val Void = Color(0xFF07090D)
    val Surface = Color(0xFF0D1017)
    val Elevated = Color(0xFF141925)
    val Track = Color(0xFF0A0D14)
    val Hairline = Color(0x1FF3F5F8)
    val Ink = Color(0xFFF3F5F8)
    val InkDim = Color(0xFF98A2B3)
    val Cobalt = Color(0xFF4169E1)
    val Live = Color(0xFF22C55E)
    val Arm = Color(0xFFF59E0B)
    val Danger = Color(0xFFEF4444)
}

// ---------------------------------------------------------------------------
// Modifiers — bit layout is shared with the macOS InputInjector
// (bit0 = Cmd, bit1 = Opt, bit2 = Ctrl, bit3 = Shift)
// ---------------------------------------------------------------------------

object DeckModifier {
    const val NONE = 0
    const val CMD = 1 shl 0
    const val OPT = 1 shl 1
    const val CTRL = 1 shl 2
    const val SHIFT = 1 shl 3

    /** Human glyph strip, e.g. CMD|SHIFT -> "⇧⌘". */
    fun glyphs(mask: Int): String = buildString {
        if (mask and CTRL != 0) append('⌃')
        if (mask and OPT != 0) append('⌥')
        if (mask and SHIFT != 0) append('⇧')
        if (mask and CMD != 0) append('⌘')
    }

    fun has(mask: Int, bit: Int): Boolean = mask and bit != 0
}

// ---------------------------------------------------------------------------
// macOS HID virtual keycodes (CGKeyCode) — the host injects these verbatim
// ---------------------------------------------------------------------------

object DeckKeycode {
    const val A = 0
    const val S = 1
    const val F = 3
    const val Z = 6
    const val X = 7
    const val C = 8
    const val V = 9
    const val Q = 12
    const val W = 13
    const val T = 17
    const val N = 45
    const val P = 35
    const val SPACE = 49
    const val DELETE = 51
    const val ESC = 53
    const val CMD_KEY = 55
    const val SHIFT_KEY = 56
    const val OPT_KEY = 58
    const val CTRL_KEY = 59
    const val RIGHT_OPT_KEY = 61
    const val RETURN = 36
    const val TAB = 48
    const val LEFT_ARROW = 123
    const val RIGHT_ARROW = 124
    const val DOWN_ARROW = 125
    const val UP_ARROW = 126
}

// ---------------------------------------------------------------------------
// Key event
// ---------------------------------------------------------------------------

/**
 * A single keyboard event for `ControlType.INPUT_KEY`.
 *
 * [encodePayload] is bit-compatible with the Swift host parser:
 * payload = keycode:u16 | modifiers:u16 | flags:u8 (bit0 = down) | utf8 text.
 */
@Immutable
data class DeckKey(
    val keycode: Int,
    val modifiers: Int = DeckModifier.NONE,
    val isDown: Boolean = true,
    val text: String? = null
) {
    fun encodePayload(): ByteArray {
        val utf8 = text?.toByteArray(Charsets.UTF_8) ?: EMPTY
        val buf = ByteBuffer.allocate(5 + utf8.size).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(keycode.toShort())
        buf.putShort(modifiers.toShort())
        buf.put(if (isDown) 1 else 0)
        buf.put(utf8)
        return buf.array()
    }

    /** Down + up pair used by every one-shot deck key. */
    fun taps(): List<DeckKey> = listOf(copy(isDown = true), copy(isDown = false))

    private companion object {
        val EMPTY = ByteArray(0)
    }
}

/**
 * Thin frame builders so the shell never re-derives the wire contract:
 *
 * ```
 * session.send(DeckWire.keyFrame(key, rev, seq))
 * ```
 */
object DeckWire {
    fun keyFrame(key: DeckKey, layoutRev: Int, seq: Int): ControlFrame = ControlFrame(
        type = ControlType.INPUT_KEY,
        layoutRev = layoutRev,
        seq = seq,
        payload = key.encodePayload()
    )

    fun agentPauseFrame(layoutRev: Int, seq: Int): ControlFrame =
        ControlFrame(ControlType.AGENT_PAUSE, layoutRev = layoutRev, seq = seq)

    fun agentStopFrame(layoutRev: Int, seq: Int): ControlFrame =
        ControlFrame(ControlType.AGENT_STOP, layoutRev = layoutRev, seq = seq)
}

/** A physical key rendered on the deck's lower bar. */
@Immutable
data class DeckKeySpec(
    val label: String,
    val keycode: Int,
    val modifiers: Int = DeckModifier.NONE,
    val repeatable: Boolean = false,
    val width: Dp = 46.dp
)

object DeckKeySpecs {

    /** Sticky modifier keys: they arm, colour up, and colour the next event. */
    val modifiers: List<DeckKeySpec> = listOf(
        DeckKeySpec("⇧", DeckKeycode.SHIFT_KEY, DeckModifier.SHIFT),
        DeckKeySpec("⌃", DeckKeycode.CTRL_KEY, DeckModifier.CTRL),
        DeckKeySpec("⌥", DeckKeycode.OPT_KEY, DeckModifier.OPT),
        DeckKeySpec("⌘", DeckKeycode.CMD_KEY, DeckModifier.CMD)
    )

    /** The default chord / navigation row. */
    val keys: List<DeckKeySpec> = listOf(
        DeckKeySpec("esc", DeckKeycode.ESC),
        DeckKeySpec("tab", DeckKeycode.TAB),
        DeckKeySpec("⌫", DeckKeycode.DELETE, repeatable = true),
        DeckKeySpec("↵", DeckKeycode.RETURN, width = 54.dp),
        DeckKeySpec("←", DeckKeycode.LEFT_ARROW, repeatable = true),
        DeckKeySpec("↑", DeckKeycode.UP_ARROW, repeatable = true),
        DeckKeySpec("↓", DeckKeycode.DOWN_ARROW, repeatable = true),
        DeckKeySpec("→", DeckKeycode.RIGHT_ARROW, repeatable = true),
        DeckKeySpec("⌘C", DeckKeycode.C, DeckModifier.CMD, width = 52.dp),
        DeckKeySpec("⌘V", DeckKeycode.V, DeckModifier.CMD, width = 52.dp),
        DeckKeySpec("⌘X", DeckKeycode.X, DeckModifier.CMD, width = 52.dp),
        DeckKeySpec("⌘Z", DeckKeycode.Z, DeckModifier.CMD, width = 52.dp),
        DeckKeySpec("⌘⇧Z", DeckKeycode.Z, DeckModifier.CMD or DeckModifier.SHIFT, width = 60.dp),
        DeckKeySpec("⌘A", DeckKeycode.A, DeckModifier.CMD, width = 52.dp),
        DeckKeySpec("⌘S", DeckKeycode.S, DeckModifier.CMD, width = 52.dp),
        DeckKeySpec("⌘P", DeckKeycode.P, DeckModifier.CMD, width = 52.dp),
        DeckKeySpec("⌘␣", DeckKeycode.SPACE, DeckModifier.CMD, width = 52.dp),
        DeckKeySpec("⌘tab", DeckKeycode.TAB, DeckModifier.CMD, width = 58.dp),
        DeckKeySpec("⌃⌘Q", DeckKeycode.Q, DeckModifier.CTRL or DeckModifier.CMD, width = 60.dp)
    )
}

// ---------------------------------------------------------------------------
// Tunables
// ---------------------------------------------------------------------------

@Immutable
data class DeckConfig(
    val pointerGain: Float = 1f,
    val scrollGain: Float = 1f,
    val naturalScroll: Boolean = true,
    val tapSlopPx: Float = 16f,
    val twoFingerTapSlopPx: Float = 22f,
    val tapMaxDurationMs: Long = 260,
    val longPressDragMs: Long = 320,
    val pinchThresholdPx: Float = 7f,
    /** Coalescing window: many raw samples collapse into <= 120 events/second. */
    val coalesceIntervalUs: Long = 8_333L,
    val holdToTalk: Boolean = true,
    val armTimeoutMs: Long = 8_000L,
    val stopArmedMs: Long = 3_000L,
    val keyRepeatDelayMs: Long = 380,
    val keyRepeatIntervalMs: Long = 60,
    val fallbackDisplayWidthPoints: Int = 1440,
    val fallbackDisplayHeightPoints: Int = 900
)

/** Live state the shell pushes down into the deck. */
@Immutable
data class DeckState(
    val connected: Boolean = false,
    val agentState: String = "Idle",
    val agentRunning: Boolean = false,
    val stopAckPending: Boolean = false
)

enum class DeckMode { IDLE, POINT, DRAG, SCROLL, PINCH, CLICK }

/** Conversion helper for the resize contract (the host adds deltas in CG points). */
object DeckGeometry {
    fun pointsFromPixels(pixels: Int, scaleX100: Int): Int {
        val scale = if (scaleX100 <= 0) 100 else scaleX100
        return ((pixels.toLong() * 100L) / scale).toInt()
    }
}

// ---------------------------------------------------------------------------
// Cursor integrator
// ---------------------------------------------------------------------------

/**
 * Integrates relative pointer deltas into a normalized cursor estimate.
 *
 * The macOS host only honours `MOVE_RELATIVE` as a delta (`currentCursor + dx`)
 * and treats every other kind as an absolute normalized position. Keeping the
 * running estimate here lets a trackpad tap/click land on the cursor's real
 * position instead of snapping it somewhere else, as long as [widthPoints] /
 * [heightPoints] use the same unit the host clamps against (CG points).
 */
@Stable
class DeckCursor(widthPoints: Int = 0, heightPoints: Int = 0) {

    var widthPoints: Int = if (widthPoints > 0) widthPoints else 1440
        private set
    var heightPoints: Int = if (heightPoints > 0) heightPoints else 900
        private set

    var xNorm: Float = 0.5f
        private set
    var yNorm: Float = 0.5f
        private set

    /**
     * Re-sizes the coordinate space WITHOUT recentring: the macOS host keeps its
     * `currentCursor` across `updateDisplayBounds`, so the deck's estimate has to
     * survive a fold/unfold resize or the next click would snap to the middle.
     */
    fun updateDisplay(width: Int, height: Int) {
        if (width > 0) widthPoints = width
        if (height > 0) heightPoints = height
        xNorm = xNorm.coerceIn(0f, 1f)
        yNorm = yNorm.coerceIn(0f, 1f)
    }

    fun resetToCenter() {
        xNorm = 0.5f
        yNorm = 0.5f
    }

    /** Applies a relative delta, clamping at the display edges. Returns the applied delta. */
    fun applyRelative(dxPoints: Float, dyPoints: Float): Pair<Float, Float> {
        val w = widthPoints.toFloat().coerceAtLeast(1f)
        val h = heightPoints.toFloat().coerceAtLeast(1f)
        val nx = (xNorm + dxPoints / w).coerceIn(0f, 1f)
        val ny = (yNorm + dyPoints / h).coerceIn(0f, 1f)
        val appliedX = (nx - xNorm) * w
        val appliedY = (ny - yNorm) * h
        xNorm = nx
        yNorm = ny
        return appliedX to appliedY
    }
}

// ---------------------------------------------------------------------------
// 120 Hz coalescer
// ---------------------------------------------------------------------------

/**
 * Collapses all raw touch samples inside a [intervalUs] window into a single
 * pointer event, so a 120 Hz fold panel never floods the control socket.
 */
@Stable
class PointerCoalescer(private val intervalUs: Long = 8_333L) {

    private var moveX = 0f
    private var moveY = 0f
    private var scrollX = 0f
    private var scrollY = 0f
    private var pinch = 0f
    private var pending = false
    private var lastEmitUs = 0L

    fun addMove(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        moveX += dx
        moveY += dy
        pending = true
    }

    fun addScroll(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        scrollX += dx
        scrollY += dy
        pending = true
    }

    fun addPinch(delta: Float) {
        if (delta == 0f) return
        pinch += delta
        pending = true
    }

    val hasPending: Boolean get() = pending

    /**
     * Emits the accumulated batch when the window elapsed (or when [force]d).
     * The emit lambda receives (moveX, moveY, scrollX, scrollY, pinchDelta).
     */
    fun flush(
        nowUs: Long,
        force: Boolean,
        emit: (Float, Float, Float, Float, Float) -> Unit
    ) {
        if (!pending) return
        if (!force && lastEmitUs != 0L && nowUs - lastEmitUs < intervalUs) return

        val mx = moveX
        val my = moveY
        val sx = scrollX
        val sy = scrollY
        val pz = pinch
        moveX = 0f
        moveY = 0f
        scrollX = 0f
        scrollY = 0f
        pinch = 0f
        pending = false
        lastEmitUs = nowUs
        emit(mx, my, sx, sy, pz)
    }

    fun reset() {
        moveX = 0f
        moveY = 0f
        scrollX = 0f
        scrollY = 0f
        pinch = 0f
        pending = false
        lastEmitUs = 0L
    }
}

// ---------------------------------------------------------------------------
// Gesture recognizer (pure Kotlin, no Compose types -> unit-testable)
// ---------------------------------------------------------------------------

/**
 * macOS-trackpad gesture state machine.
 *
 * | gesture                | emits                                             |
 * |------------------------|---------------------------------------------------|
 * | 1 finger move          | MOVE_RELATIVE (accelerated-free 1:1 px)           |
 * | 1 finger tap           | LEFT_DOWN + LEFT_UP (click at tracked cursor)     |
 * | 1 finger hold + move   | LEFT_DOWN, MOVE_RELATIVE…, LEFT_UP (drag)         |
 * | 2 finger move          | SCROLL (pixel deltas, natural direction)          |
 * | 2 finger pinch         | PINCH (dy > 0 zooms in on the host)               |
 * | 2 finger tap           | RIGHT_DOWN + RIGHT_UP (context click)             |
 *
 * The Compose layer feeds it one sample per `PointerEvent`; it never blocks.
 */
@Stable
class TrackpadGestureRecognizer(
    private val config: DeckConfig,
    displayWidthPoints: Int = 0,
    displayHeightPoints: Int = 0,
    private val modifiersProvider: () -> Int = { DeckModifier.NONE },
    private val onMode: (DeckMode) -> Unit = {},
    private val onCursor: (Float, Float) -> Unit = { _, _ -> },
    private val sink: (PointerEvent) -> Unit
) {

    val cursor: DeckCursor = DeckCursor(
        widthPoints = if (displayWidthPoints > 0) displayWidthPoints else config.fallbackDisplayWidthPoints,
        heightPoints = if (displayHeightPoints > 0) displayHeightPoints else config.fallbackDisplayHeightPoints
    )

    private val coalescer = PointerCoalescer(config.coalesceIntervalUs)

    private var active = false
    private var startUs = 0L
    private var lastUs = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f
    private var lastPointers = 0
    private var maxPointers = 0
    private var travelPx = 0f
    private var sumDx = 0f
    private var sumDy = 0f
    private var pointing = false
    private var leftDown = false
    private var pinched = false
    private var scrolled = false
    private var spanTravelPx = 0f
    private var moveTravelPx = 0f
    private var twoSumDx = 0f
    private var twoSumDy = 0f

    // --- lifecycle -----------------------------------------------------------

    fun sample(x: Float, y: Float, span: Float, pointerCount: Int, tUs: Long) {
        if (!active) {
            active = true
            startUs = tUs
            lastUs = tUs
            lastX = x
            lastY = y
            lastSpan = span
            lastPointers = pointerCount
            maxPointers = pointerCount
            travelPx = 0f
            sumDx = 0f
            sumDy = 0f
            pointing = false
            leftDown = false
            pinched = false
            scrolled = false
            spanTravelPx = 0f
            moveTravelPx = 0f
            twoSumDx = 0f
            twoSumDy = 0f
            onMode(DeckMode.IDLE)
            return
        }

        val samePointerSet = pointerCount == lastPointers
        val dx = if (samePointerSet) x - lastX else 0f
        val dy = if (samePointerSet) y - lastY else 0f
        val spanDelta = if (samePointerSet && pointerCount >= 2) span - lastSpan else 0f

        travelPx += hypot(dx, dy)
        sumDx += dx
        sumDy += dy
        maxPointers = max(maxPointers, pointerCount)
        lastPointers = pointerCount

        if (pointerCount >= 2) twoFinger(dx, dy, spanDelta) else singleFinger(dx, dy, tUs)

        lastX = x
        lastY = y
        lastSpan = span
        lastUs = tUs

        coalescer.flush(tUs, force = false, emit = ::emitBatch)
        onCursor(cursor.xNorm, cursor.yNorm)
    }

    fun end(tUs: Long) {
        if (!active) {
            reset()
            return
        }
        lastUs = tUs
        coalescer.flush(tUs, force = true, emit = ::emitBatch)

        val durationUs = tUs - startUs
        val slop = if (maxPointers >= 2) config.twoFingerTapSlopPx else config.tapSlopPx
        val isTap = !pointing && !scrolled && !pinched &&
            travelPx <= slop && durationUs <= config.tapMaxDurationMs * 1_000L

        when {
            leftDown -> {
                sink(pointer(PointerKind.LEFT_UP))
                leftDown = false
                onMode(DeckMode.IDLE)
            }
            isTap && maxPointers >= 2 -> {
                sink(pointer(PointerKind.RIGHT_DOWN))
                sink(pointer(PointerKind.RIGHT_UP))
                onMode(DeckMode.CLICK)
            }
            isTap -> {
                sink(pointer(PointerKind.LEFT_DOWN))
                sink(pointer(PointerKind.LEFT_UP))
                onMode(DeckMode.CLICK)
            }
            else -> onMode(DeckMode.IDLE)
        }

        // Click feedback lingers until the next touch (sample() returns to IDLE).
        reset()
        onCursor(cursor.xNorm, cursor.yNorm)
    }

    /** Safety net for composition teardown / posture changes: never leave a button held. */
    fun cancel() {
        if (leftDown) {
            sink(pointer(PointerKind.LEFT_UP))
            leftDown = false
        }
        reset()
        onMode(DeckMode.IDLE)
    }

    fun syncCursorDisplay(width: Int, height: Int) = cursor.updateDisplay(width, height)

    private fun reset() {
        active = false
        coalescer.reset()
        pointing = false
        leftDown = false
        pinched = false
        scrolled = false
        lastPointers = 0
        maxPointers = 0
        travelPx = 0f
        sumDx = 0f
        sumDy = 0f
        spanTravelPx = 0f
        moveTravelPx = 0f
        twoSumDx = 0f
        twoSumDy = 0f
    }

    // --- recognition ---------------------------------------------------------

    private fun singleFinger(dx: Float, dy: Float, tUs: Long) {
        if (!pointing) {
            if (travelPx < config.tapSlopPx) return
            pointing = true
            // Press-and-a-half: a slow press that starts moving becomes a drag.
            if (tUs - startUs >= config.longPressDragMs * 1_000L) {
                leftDown = true
                sink(pointer(PointerKind.LEFT_DOWN))
                onMode(DeckMode.DRAG)
            } else {
                onMode(DeckMode.POINT)
            }
            // Replay the travel that opened the gesture so no motion is lost.
            coalescer.addMove(sumDx * config.pointerGain, sumDy * config.pointerGain)
            return
        }
        coalescer.addMove(dx * config.pointerGain, dy * config.pointerGain)
    }

    /**
     * Two-finger intent resolution.
     *
     * Pinch and scroll look identical for the first few samples, and a slow
     * pinch never moves a big distance in one frame — so the decision is made on
     * *accumulated* travel (span vs centroid) until one gesture is committed.
     * Whichever loses keeps its travel replayed, so no motion is dropped.
     */
    private fun twoFinger(dx: Float, dy: Float, spanDelta: Float) {
        val movement = hypot(dx, dy)
        spanTravelPx += abs(spanDelta)
        moveTravelPx += movement
        twoSumDx += dx
        twoSumDy += dy

        if (pinched) {
            coalescer.addPinch(spanDelta)
            return
        }
        if (scrolled) {
            pushScroll(dx, dy)
            return
        }

        val spanDominant = spanTravelPx >= config.pinchThresholdPx &&
            spanTravelPx > moveTravelPx * 1.2f
        if (spanDominant) {
            pinched = true
            onMode(DeckMode.PINCH)
            coalescer.addPinch(spanDelta)
            return
        }
        if (moveTravelPx >= config.twoFingerTapSlopPx * 0.5f) {
            scrolled = true
            onMode(DeckMode.SCROLL)
            pushScroll(twoSumDx, twoSumDy)
        }
    }

    private fun pushScroll(dx: Float, dy: Float) {
        val dir = if (config.naturalScroll) 1f else -1f
        coalescer.addScroll(
            dir * dx * config.scrollGain,
            dir * dy * config.scrollGain
        )
    }

    // --- emit ---------------------------------------------------------------

    private fun emitBatch(moveX: Float, moveY: Float, scrollX: Float, scrollY: Float, pinch: Float) {
        if (moveX != 0f || moveY != 0f) {
            val (appliedX, appliedY) = cursor.applyRelative(moveX, moveY)
            if (appliedX != 0f || appliedY != 0f) {
                sink(
                    PointerEvent(
                        kind = PointerKind.MOVE_RELATIVE,
                        xNorm = cursor.xNorm,
                        yNorm = cursor.yNorm,
                        dx = appliedX,
                        dy = appliedY,
                        modifiers = modifiersProvider()
                    )
                )
            }
        }
        if (scrollX != 0f || scrollY != 0f) {
            sink(
                PointerEvent(
                    kind = PointerKind.SCROLL,
                    xNorm = cursor.xNorm,
                    yNorm = cursor.yNorm,
                    dx = scrollX,
                    dy = scrollY,
                    modifiers = modifiersProvider()
                )
            )
        }
        if (pinch != 0f) {
            // Host maps dy >= 0 to zoom-in ("=" with Cmd) and dy < 0 to zoom-out.
            sink(
                PointerEvent(
                    kind = PointerKind.PINCH,
                    xNorm = cursor.xNorm,
                    yNorm = cursor.yNorm,
                    dx = pinch,
                    dy = pinch,
                    modifiers = modifiersProvider()
                )
            )
        }
    }

    private fun pointer(kind: PointerKind): PointerEvent = PointerEvent(
        kind = kind,
        xNorm = cursor.xNorm,
        yNorm = cursor.yNorm,
        dx = 0f,
        dy = 0f,
        modifiers = modifiersProvider()
    )
}

// ---------------------------------------------------------------------------
// Public deck API
// ---------------------------------------------------------------------------

/**
 * @param displayWidthPoints Mac virtual-display width in the unit the host adds
 *        `dx`/`dy` to (CG points, i.e. `targetWidthPx * 100 / scaleX100`).
 *        Used to keep tap/click positions glued to the tracked cursor.
 */
@Composable
fun FlexLaptopDeck(
    state: DeckState = DeckState(),
    modifier: Modifier = Modifier,
    config: DeckConfig = DeckConfig(),
    modifiers: List<DeckKeySpec> = DeckKeySpecs.modifiers,
    keys: List<DeckKeySpec> = DeckKeySpecs.keys,
    displayWidthPoints: Int = 0,
    displayHeightPoints: Int = 0,
    inputEnabled: Boolean = true,
    onPointer: (PointerEvent) -> Unit = {},
    onKey: (DeckKey) -> Unit = {},
    onReleaseAllInput: () -> Unit = {},
    onAgentPause: () -> Unit = {},
    onAgentStop: () -> Unit = {}
) {
    // Latest-value holders so recomposition never restarts the gesture pipeline.
    val latestPointer by rememberUpdatedState(onPointer)
    val latestKey by rememberUpdatedState(onKey)
    val latestRelease by rememberUpdatedState(onReleaseAllInput)

    var armed by remember { mutableStateOf(DeckModifier.NONE) }
    val armedSnapshot by rememberUpdatedState(armed)

    var mode by remember { mutableStateOf(DeckMode.IDLE) }

    // Read only inside draw lambdas: a 120 Hz cursor must never trigger recomposition.
    val cursorDot = remember { mutableStateOf(Offset(0.5f, 0.5f)) }

    val recognizer = remember(config) {
        TrackpadGestureRecognizer(
            config = config,
            displayWidthPoints = displayWidthPoints,
            displayHeightPoints = displayHeightPoints,
            modifiersProvider = { armedSnapshot },
            onMode = { m -> mode = m },
            onCursor = { x, y -> cursorDot.value = Offset(x, y) },
            sink = { ev -> latestPointer(ev) }
        )
    }

    // Display size is synced in place: rebuilding the recognizer mid-gesture
    // would drop a held button and recentre the cursor estimate.
    SideEffect { recognizer.syncCursorDisplay(displayWidthPoints, displayHeightPoints) }

    // Sticky modifiers disarm after a while so a stale Cmd can never linger.
    LaunchedEffect(armed, config.armTimeoutMs) {
        if (armed != DeckModifier.NONE) {
            delay(config.armTimeoutMs)
            armed = DeckModifier.NONE
        }
    }

    // Posture changes / leaving Flex mode must never leave a button or key held.
    DisposableEffect(recognizer) {
        onDispose {
            recognizer.cancel()
            armed = DeckModifier.NONE
            latestRelease()
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(DeckPalette.Surface)
            .drawBehind {
                drawLine(
                    color = DeckPalette.Hairline,
                    start = Offset(0f, 0f),
                    end = Offset(size.width, 0f),
                    strokeWidth = 1f
                )
            }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        DeckKeyBar(
            modifiers = modifiers,
            keys = keys,
            armed = armed,
            enabled = inputEnabled && state.connected,
            onToggleModifier = { bit ->
                armed = armed xor bit
            },
            onKey = { spec ->
                val chord = armed or spec.modifiers
                latestKey(DeckKey(spec.keycode, chord, isDown = true))
                latestKey(DeckKey(spec.keycode, chord, isDown = false))
                if (armed != DeckModifier.NONE) armed = DeckModifier.NONE
            },
            repeatConfig = config,
            onRepeatKey = { spec ->
                val chord = armed or spec.modifiers
                latestKey(DeckKey(spec.keycode, chord, isDown = true))
                latestKey(DeckKey(spec.keycode, chord, isDown = false))
            }
        )

        DeckTrackpad(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 96.dp)
                .weight(1f),
            recognizer = recognizer,
            config = config,
            mode = mode,
            enabled = inputEnabled && state.connected,
            armed = armed,
            cursorDot = cursorDot,
            connected = state.connected
        )

        DeckControlBar(
            state = state,
            config = config,
            armed = armed,
            enabled = inputEnabled && state.connected,
            onAgentPause = onAgentPause,
            onAgentStop = onAgentStop
        )
    }
}

// ---------------------------------------------------------------------------
// Key bar
// ---------------------------------------------------------------------------

@Composable
private fun DeckKeyBar(
    modifiers: List<DeckKeySpec>,
    keys: List<DeckKeySpec>,
    armed: Int,
    enabled: Boolean,
    repeatConfig: DeckConfig,
    onToggleModifier: (Int) -> Unit,
    onKey: (DeckKeySpec) -> Unit,
    onRepeatKey: (DeckKeySpec) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        modifiers.forEach { spec ->
            val bit = spec.modifiers
            KeyCap(
                label = spec.label,
                armed = DeckModifier.has(armed, bit),
                enabled = enabled,
                width = spec.width,
                onPress = { onToggleModifier(bit) }
            )
        }

        Box(
            modifier = Modifier
                .width(1.dp)
                .height(26.dp)
                .background(DeckPalette.Hairline)
        )

        keys.forEach { spec ->
            KeyCap(
                label = spec.label,
                armed = false,
                enabled = enabled,
                width = spec.width,
                repeatable = spec.repeatable,
                repeatConfig = repeatConfig,
                onPress = { onKey(spec) },
                onRepeat = { onRepeatKey(spec) }
            )
        }
    }
}

@Composable
private fun KeyCap(
    label: String,
    armed: Boolean,
    enabled: Boolean,
    width: Dp,
    repeatable: Boolean = false,
    repeatConfig: DeckConfig = DeckConfig(),
    onPress: () -> Unit,
    onRepeat: () -> Unit = onPress
) {
    val scope = rememberCoroutineScope()
    val latestPress by rememberUpdatedState(onPress)
    val latestRepeat by rememberUpdatedState(onRepeat)
    var held by remember { mutableStateOf(false) }

    val bg = when {
        !enabled -> DeckPalette.Elevated.copy(alpha = 0.4f)
        armed -> DeckPalette.Cobalt.copy(alpha = 0.85f)
        held -> DeckPalette.Cobalt.copy(alpha = 0.45f)
        else -> DeckPalette.Elevated
    }
    val ink = if (enabled) DeckPalette.Ink else DeckPalette.InkDim.copy(alpha = 0.5f)
    val border = if (armed) DeckPalette.Cobalt else DeckPalette.Hairline

    Box(
        modifier = Modifier
            .width(width)
            .height(44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .then(
                if (!enabled) Modifier
                else Modifier.pointerInput(label, enabled, repeatable) {
                    var repeatJob: Job? = null
                    detectTapGestures(
                        onPress = {
                            held = true
                            latestPress()
                            if (repeatable) {
                                repeatJob = scope.launch {
                                    delay(repeatConfig.keyRepeatDelayMs)
                                    while (isActive) {
                                        latestRepeat()
                                        delay(repeatConfig.keyRepeatIntervalMs)
                                    }
                                }
                            }
                            tryAwaitRelease()
                            repeatJob?.cancel()
                            repeatJob = null
                            held = false
                        }
                    )
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = ink,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (armed) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}

// ---------------------------------------------------------------------------
// Trackpad
// ---------------------------------------------------------------------------

@Composable
private fun DeckTrackpad(
    recognizer: TrackpadGestureRecognizer,
    config: DeckConfig,
    mode: DeckMode,
    enabled: Boolean,
    armed: Int,
    cursorDot: androidx.compose.runtime.State<Offset>,
    connected: Boolean,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    var hovered by remember { mutableStateOf(false) }

    val accent = when (mode) {
        DeckMode.DRAG -> DeckPalette.Arm
        DeckMode.SCROLL, DeckMode.PINCH -> DeckPalette.Cobalt
        DeckMode.POINT, DeckMode.CLICK -> DeckPalette.Live
        DeckMode.IDLE -> DeckPalette.Hairline
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(DeckPalette.Track)
            .border(width = 1.dp, color = accent, shape = RoundedCornerShape(12.dp))
            .drawBehind {
                val dot = cursorDot.value
                if (!hovered && mode == DeckMode.IDLE) return@drawBehind
                val cx = dot.x * size.width
                val cy = dot.y * size.height
                drawLine(
                    color = accent.copy(alpha = 0.28f),
                    start = Offset(cx, 0f),
                    end = Offset(cx, size.height),
                    strokeWidth = 1f
                )
                drawLine(
                    color = accent.copy(alpha = 0.28f),
                    start = Offset(0f, cy),
                    end = Offset(size.width, cy),
                    strokeWidth = 1f
                )
                drawCircle(
                    color = accent.copy(alpha = 0.9f),
                    radius = 4f * density.density,
                    center = Offset(cx, cy)
                )
            }
            .then(
                if (!enabled) Modifier
                else Modifier.pointerInput(recognizer) {
                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        first.consume()
                        recognizer.sample(
                            x = first.position.x,
                            y = first.position.y,
                            span = 0f,
                            pointerCount = 1,
                            tUs = first.uptimeMillis * 1_000L
                        )
                        hovered = true

                        while (true) {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                            val pressed = event.changes.filter { it.pressed }
                            val tUs = event.changes.firstOrNull()?.uptimeMillis?.times(1_000L)
                                ?: first.uptimeMillis * 1_000L

                            if (pressed.isEmpty()) {
                                recognizer.end(tUs)
                                hovered = false
                                break
                            }

                            val cx = pressed.sumOf { it.position.x.toDouble() }.toFloat() / pressed.size
                            val cy = pressed.sumOf { it.position.y.toDouble() }.toFloat() / pressed.size
                            val span = if (pressed.size < 2) 0f else pressed
                                .map { hypot(it.position.x - cx, it.position.y - cy) }
                                .average()
                                .toFloat()

                            recognizer.sample(cx, cy, span, pressed.size, tUs)
                        }
                    }
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = when (mode) {
                    DeckMode.IDLE -> "Folio Precision Trackpad"
                    DeckMode.POINT -> "POINT  ·  1F move"
                    DeckMode.DRAG -> "DRAG  ·  button held"
                    DeckMode.SCROLL -> "SCROLL  ·  pixel deltas"
                    DeckMode.PINCH -> "PINCH  ·  zoom"
                    DeckMode.CLICK -> "CLICK  ·  sent"
                },
                color = if (mode == DeckMode.IDLE) DeckPalette.InkDim else accent,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
            if (mode == DeckMode.IDLE) {
                Text(
                    text = "tap click · 2F scroll · pinch zoom · 2F tap right-click · hold-drag",
                    color = DeckPalette.InkDim.copy(alpha = 0.7f),
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace
                )
            } else {
                Text(
                    text = if (armed != DeckModifier.NONE) {
                        DeckModifier.glyphs(armed) + " armed"
                    } else {
                        "120 Hz coalesced"
                    },
                    color = DeckPalette.InkDim,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        if (!connected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .background(DeckPalette.Void.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "OFFLINE",
                    color = DeckPalette.InkDim,
                    fontSize = 8.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Agent bar
// ---------------------------------------------------------------------------

@Composable
private fun DeckControlBar(
    state: DeckState,
    config: DeckConfig,
    armed: Int,
    enabled: Boolean,
    onAgentPause: () -> Unit,
    onAgentStop: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AgentPill(
            state = state,
            modifier = Modifier.weight(1f)
        )

        if (armed != DeckModifier.NONE) {
            Text(
                text = DeckModifier.glyphs(armed),
                color = DeckPalette.Cobalt,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
        }

        if (state.agentRunning) {
            BarButton(label = "Pause", enabled = enabled, tint = DeckPalette.Cobalt, onClick = onAgentPause)
        }

        AgentStopButton(
            enabled = enabled,
            stopAckPending = state.stopAckPending,
            config = config,
            onStop = onAgentStop
        )
    }
}

@Composable
private fun AgentPill(state: DeckState, modifier: Modifier = Modifier) {
    val dot = when {
        !state.connected -> DeckPalette.InkDim.copy(alpha = 0.5f)
        state.agentRunning -> DeckPalette.Cobalt
        else -> DeckPalette.Live
    }
    Row(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(DeckPalette.Elevated)
            .border(1.dp, DeckPalette.Hairline, RoundedCornerShape(9.dp))
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dot)
        )
        Text(
            text = "agent",
            color = DeckPalette.InkDim,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = state.agentState,
            color = DeckPalette.Ink,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun AgentStopButton(
    enabled: Boolean,
    stopAckPending: Boolean,
    config: DeckConfig,
    onStop: () -> Unit
) {
    var armedStop by remember { mutableStateOf(false) }
    val latestStop by rememberUpdatedState(onStop)

    LaunchedEffect(armedStop) {
        if (armedStop) {
            delay(config.stopArmedMs)
            armedStop = false
        }
    }

    val label = when {
        stopAckPending -> "Stopping…"
        armedStop -> "Confirm?"
        else -> "Stop"
    }
    val bg = when {
        !enabled -> DeckPalette.Elevated.copy(alpha = 0.4f)
        armedStop || stopAckPending -> DeckPalette.Danger
        else -> DeckPalette.Elevated
    }
    val ink = if (armedStop || stopAckPending) DeckPalette.Ink else DeckPalette.InkDim

    Box(
        modifier = Modifier
            .height(34.dp)
            .widthIn(min = 78.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .border(
                1.dp,
                if (armedStop) DeckPalette.Danger else DeckPalette.Hairline,
                RoundedCornerShape(9.dp)
            )
            .then(
                if (!enabled || stopAckPending) Modifier
                else Modifier.pointerInput(stopAckPending) {
                    detectTapGestures {
                        if (armedStop) {
                            armedStop = false
                            latestStop()
                        } else {
                            armedStop = true
                        }
                    }
                }
            )
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = ink,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun BarButton(
    label: String,
    enabled: Boolean,
    tint: Color,
    onClick: () -> Unit
) {
    val latestClick by rememberUpdatedState(onClick)
    Box(
        modifier = Modifier
            .height(34.dp)
            .widthIn(min = 70.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (enabled) DeckPalette.Elevated else DeckPalette.Elevated.copy(alpha = 0.4f))
            .border(1.dp, DeckPalette.Hairline, RoundedCornerShape(9.dp))
            .then(
                if (!enabled) Modifier
                else Modifier.pointerInput(enabled) {
                    detectTapGestures { latestClick() }
                }
            )
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (enabled) tint else tint.copy(alpha = 0.4f),
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}