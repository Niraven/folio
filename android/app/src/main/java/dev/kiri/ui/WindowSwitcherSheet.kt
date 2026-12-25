package dev.kiri.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.kiri.protocol.ControlFrame
import dev.kiri.protocol.ControlType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/*
 * Kiri — Mac Window Switcher (bottom sheet)
 * ============================================================================================
 * Wire protocol (KiriWire v1, authoritative on the Mac host):
 *
 *   WINDOW_LIST_REQ  (0x20)  Android -> Mac    payload: empty
 *   WINDOW_LIST_RESP (0x21)  Mac -> Android    payload: UTF-8 JSON `WindowSnapshot`
 *   BRING_WINDOW     (0x22)  Android -> Mac    payload: 4-byte big-endian UInt32 `windowID`
 *
 * `WindowSnapshot` JSON (Swift `WindowController.WindowSnapshot`, encoded with `JSONEncoder`):
 *
 *   {
 *     "frontmostBundleID": "org.example.Editor",
 *     "frontmostAppName":  "Editor",
 *     "windows": [
 *       { "windowID": 91234, "pid": 4812, "appName": "Editor",
 *         "bundleID": "org.example.Editor", "title": "Document",
 *         "onTargetDisplay": true }
 *     ]
 *   }
 *
 * Host behaviour worth knowing:
 *  - The response echoes the *request's* `seq`, which is how this file correlates replies.
 *  - The host clamps the list to 24 entries (layer-0 windows only, >=120x80 px).
 *  - `BRING_WINDOW` is fire-and-forget: the host never acks it, it just AX-raises and fits the
 *    window onto the virtual display. So the sheet closes on tap instead of awaiting a reply.
 *  - `ControlFrame.decode` for a bad frame returns null on the host side; any malformed payload
 *    here degrades to the `Failed` state rather than throwing.
 *
 * Wiring (the transport owner keeps the socket; this file owns no I/O):
 *
 *   val switcher = rememberWindowSwitcherController(
 *       send = { frame -> sessionService.sendControlFrame(frame) },   // your TCP control writer
 *       layoutRev = { telemetry.activeLayoutRev }
 *   )
 *   // forward every decoded inbound control frame:
 *   switcher.onControlFrame(frame)            // returns true when it consumed the frame
 *
 *   WindowSwitcherSheet(visible = sheetOpen, controller = switcher, onDismiss = { sheetOpen = false })
 *
 * `KiriSessionService` currently exposes only resize/pointer helpers, so the `send` lambda above is
 * intentionally the seam: the service needs a thin `sendControlFrame(frame: ControlFrame)` passthrough
 * (its private `sendControl` already does exactly this) — no other change is required here.
 */

// ---------------------------------------------------------------------------------------------
// Wire model
// ---------------------------------------------------------------------------------------------

/** One host window as advertised by the host (`WindowController.WindowEntry` / `HyprWindowController`). */
data class KiriWindowEntry(
    val windowID: Long,
    val pid: Int = 0,
    val appName: String = "",
    val bundleID: String = "",
    val title: String = "",
    val onTargetDisplay: Boolean = false,
    val workspaceId: Int = 0,
    val workspaceName: String = ""
) {
    /** Human label: the host already substitutes the app name for empty titles, keep that contract. */
    val label: String get() = title.ifBlank { appName.ifBlank { "Untitled window" } }
}

/** Live Hyprland workspace reported in `WINDOW_LIST_RESP` (empty on macOS). */
data class KiriWorkspaceEntry(
    val id: Int,
    val name: String,
    val active: Boolean = false,
    val windows: Int = 0
)

/** Result of `WINDOW_LIST_RESP` (`WindowController.WindowSnapshot`). */
data class KiriWindowSnapshot(
    val frontmostBundleID: String = "",
    val frontmostAppName: String = "",
    val windows: List<KiriWindowEntry> = emptyList(),
    val workspaces: List<KiriWorkspaceEntry> = emptyList()
) {
    fun isFrontmost(entry: KiriWindowEntry): Boolean =
        frontmostBundleID.isNotEmpty() && entry.bundleID == frontmostBundleID
}

/**
 * Bit-exact codec for the three window control messages.
 * Pure functions only — safe to call from any thread, no socket ownership.
 */
object KiriWindowWire {
    /** Host clamps to 24; mirror it so a hostile/oversized payload cannot blow up the sheet. */
    const val MAX_WINDOWS: Int = 24

    /** Host clamps live workspaces to 12. */
    const val MAX_WORKSPACES: Int = 12

    /** `windowID` is a CGWindowID (UInt32) and can exceed `Int.MAX_VALUE`. */
    const val WINDOW_ID_MASK: Long = 0xFFFF_FFFFL

    /** High bit of UInt32 `windowID` in `BRING_WINDOW` triggers a Hyprland workspace jump. */
    const val WORKSPACE_SWITCH_FLAG: Long = 0x8000_0000L

    const val BRING_WINDOW_PAYLOAD_SIZE: Int = 4

    fun listRequestFrame(seq: Int, layoutRev: Int = 0): ControlFrame =
        ControlFrame(ControlType.WINDOW_LIST_REQ, layoutRev = layoutRev, seq = seq)

    /** `BRING_WINDOW` payload is 4 bytes, big-endian, no length prefix — matches the host reader. */
    fun bringWindowFrame(windowID: Long, seq: Int, layoutRev: Int = 0): ControlFrame {
        require(windowID in 0..WINDOW_ID_MASK) { "windowID must fit UInt32: $windowID" }
        val payload = ByteBuffer.allocate(BRING_WINDOW_PAYLOAD_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(windowID.toInt())
            .array()
        return ControlFrame(ControlType.BRING_WINDOW, layoutRev = layoutRev, seq = seq, payload = payload)
    }

    /** Encodes a Hyprland workspace jump inside `BRING_WINDOW` using [WORKSPACE_SWITCH_FLAG]. */
    fun switchWorkspaceFrame(workspaceId: Int, seq: Int, layoutRev: Int = 0): ControlFrame {
        require(workspaceId > 0) { "workspaceId must be positive: $workspaceId" }
        val encodedId = WORKSPACE_SWITCH_FLAG or (workspaceId.toLong() and 0x7FFF_FFFFL)
        return bringWindowFrame(encodedId, seq = seq, layoutRev = layoutRev)
    }

    /** Decodes a `BRING_WINDOW` payload back to an unsigned window id (used by tests / loopback). */
    fun decodeBringWindowPayload(payload: ByteArray): Long? {
        if (payload.size < BRING_WINDOW_PAYLOAD_SIZE) return null
        val raw = ByteBuffer.wrap(payload, 0, BRING_WINDOW_PAYLOAD_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .int
        return raw.toLong() and WINDOW_ID_MASK
    }

    /** Returns the snapshot when [frame] is a well-formed `WINDOW_LIST_RESP`, else null. */
    fun decodeSnapshot(frame: ControlFrame): KiriWindowSnapshot? =
        if (frame.type == ControlType.WINDOW_LIST_RESP) decodeSnapshotPayload(frame.payload) else null

    /**
     * Tolerant JSON decode: unknown keys are ignored, missing keys fall back to defaults, malformed
     * JSON (or a truncated payload) yields null instead of throwing.
     */
    fun decodeSnapshotPayload(payload: ByteArray): KiriWindowSnapshot? {
        if (payload.isEmpty()) return null
        return try {
            val root = parseJsonObject(String(payload, Charsets.UTF_8)) ?: return null
            val array = root["windows"] as? List<*>
            val entries = ArrayList<KiriWindowEntry>(
                minOf(array?.size ?: 0, MAX_WINDOWS)
            )
            if (array != null) {
                var i = 0
                while (i < array.size && entries.size < MAX_WINDOWS) {
                    @Suppress("UNCHECKED_CAST")
                    val obj = array[i] as? Map<String, Any?>
                    if (obj != null) entries.add(decodeEntry(obj))
                    i++
                }
            }
            val wsArray = root["workspaces"] as? List<*>
            val workspaces = ArrayList<KiriWorkspaceEntry>(
                minOf(wsArray?.size ?: 0, MAX_WORKSPACES)
            )
            if (wsArray != null) {
                var i = 0
                while (i < wsArray.size && workspaces.size < MAX_WORKSPACES) {
                    @Suppress("UNCHECKED_CAST")
                    val obj = wsArray[i] as? Map<String, Any?>
                    if (obj != null) {
                        val wsId = obj.optInt("id", 0)
                        if (wsId > 0) {
                            val wsName = obj.optString("name", "").ifBlank { wsId.toString() }
                            workspaces.add(
                                KiriWorkspaceEntry(
                                    id = wsId,
                                    name = wsName,
                                    active = obj.optBoolean("active", false),
                                    windows = obj.optInt("windows", 0).coerceAtLeast(0)
                                )
                            )
                        }
                    }
                    i++
                }
            }
            KiriWindowSnapshot(
                frontmostBundleID = root.optString("frontmostBundleID", ""),
                frontmostAppName = root.optString("frontmostAppName", ""),
                windows = entries.distinctBy { it.windowID },
                workspaces = workspaces.distinctBy { it.id }
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeEntry(obj: Map<String, Any?>): KiriWindowEntry {
        val appName = obj.optString("appName", "")
        val title = obj.optString("title", "")
        return KiriWindowEntry(
            windowID = obj.optLong("windowID", 0L) and WINDOW_ID_MASK,
            pid = obj.optInt("pid", 0),
            appName = appName,
            bundleID = obj.optString("bundleID", ""),
            title = title.ifBlank { appName },
            onTargetDisplay = obj.optBoolean("onTargetDisplay", false),
            workspaceId = obj.optInt("workspaceId", 0),
            workspaceName = obj.optString("workspaceName", "")
        )
    }

    private fun Map<String, Any?>.optString(key: String, default: String): String =
        when (val v = this[key]) {
            is String -> v
            is Number, is Boolean -> v.toString()
            else -> default
        }

    private fun Map<String, Any?>.optInt(key: String, default: Int): Int =
        when (val v = this[key]) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: default
            else -> default
        }

    private fun Map<String, Any?>.optLong(key: String, default: Long): Long =
        when (val v = this[key]) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: default
            else -> default
        }

    private fun Map<String, Any?>.optBoolean(key: String, default: Boolean): Boolean =
        when (val v = this[key]) {
            is Boolean -> v
            is String -> v.toBooleanStrictOrNull() ?: default
            else -> default
        }

    @Suppress("UNCHECKED_CAST")
    private fun parseJsonObject(src: String): Map<String, Any?>? {
        val p = MiniJsonParser(src)
        val value = p.parseValue() ?: return null
        p.skipWs()
        if (!p.atEnd()) return null
        return value as? Map<String, Any?>
    }

    private class MiniJsonParser(private val s: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= s.length

        fun skipWs() {
            while (pos < s.length && s[pos] <= ' ') pos++
        }

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> if (s.startsWith("true", pos)) { pos += 4; true } else null
                'f' -> if (s.startsWith("false", pos)) { pos += 5; false } else null
                'n' -> if (s.startsWith("null", pos)) { pos += 4; NullSentinel } else null
                '-', in '0'..'9' -> parseNumber()
                else -> null
            }
        }

        private fun parseObject(): Map<String, Any?>? {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (pos < s.length) {
                skipWs()
                if (pos >= s.length || s[pos] != '"') return null
                val key = parseString() ?: return null
                skipWs()
                if (pos >= s.length || s[pos] != ':') return null
                pos++
                val v = parseValue() ?: return null
                map[key] = if (v === NullSentinel) null else v
                skipWs()
                if (pos >= s.length) return null
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> return null
                }
            }
            return null
        }

        private fun parseArray(): List<Any?>? {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (pos < s.length) {
                val v = parseValue() ?: return null
                list.add(if (v === NullSentinel) null else v)
                skipWs()
                if (pos >= s.length) return null
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> return null
                }
            }
            return null
        }

        private fun parseString(): String? {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) return null
                        when (val esc = s[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) return null
                                val code = s.substring(pos, pos + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> return null
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return null
        }

        private fun parseNumber(): Number? {
            val start = pos
            if (s[pos] == '-') pos++
            if (pos >= s.length || s[pos] !in '0'..'9') return null
            while (pos < s.length && s[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                if (pos >= s.length || s[pos] !in '0'..'9') return null
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                if (pos >= s.length || s[pos] !in '0'..'9') return null
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            val token = s.substring(start, pos)
            return if (isFloat) token.toDoubleOrNull() else token.toLongOrNull() ?: token.toDoubleOrNull()
        }

        private object NullSentinel
    }
}

// ---------------------------------------------------------------------------------------------
// Sheet state + controller
// ---------------------------------------------------------------------------------------------

/** UI state of the switcher sheet. Flat on purpose: partial updates are cheap `copy()` calls. */
data class WindowSwitcherState(
    val phase: Phase = Phase.Idle,
    val snapshot: KiriWindowSnapshot? = null,
    /** Window the user tapped, awaiting the host to raise it (host sends no ack). */
    val pendingWindowID: Long? = null,
    val failure: String? = null,
    val retryWindowID: Long? = null
) {
    enum class Phase { Idle, Loading, Ready, Failed }

    val windows: List<KiriWindowEntry> get() = snapshot?.windows.orEmpty()

    val workspaces: List<KiriWorkspaceEntry> get() = snapshot?.workspaces.orEmpty()

    val frontmostBundleID: String get() = snapshot?.frontmostBundleID.orEmpty()

    val frontmostAppName: String get() = snapshot?.frontmostAppName.orEmpty()

    val isBusy: Boolean get() = phase == Phase.Loading || pendingWindowID != null

    fun canBring(entry: KiriWindowEntry): Boolean =
        phase == Phase.Ready && pendingWindowID == null && windows.any { it == entry }

    fun moveFailed(windowID: Long): WindowSwitcherState = copy(
        pendingWindowID = null,
        failure = "Couldn’t confirm that the window moved. Try again or choose another window.",
        retryWindowID = windowID.takeIf { id -> phase == Phase.Ready && windows.any { it.windowID == id } }
    )

    fun withSnapshot(value: KiriWindowSnapshot): WindowSwitcherState =
        WindowSwitcherState(phase = Phase.Ready, snapshot = value)

    /** Retain the last known rows, but never treat them as current after dismissal. */
    fun closed(): WindowSwitcherState = WindowSwitcherState(snapshot = snapshot)
}

/**
 * Drives `WINDOW_LIST_REQ` / `WINDOW_LIST_RESP` / `BRING_WINDOW` over an injected control-frame sink.
 *
 * The controller never touches sockets or coroutines: it emits [ControlFrame]s through [send] and
 * consumes inbound frames via [onControlFrame]. All methods are safe from the UI thread.
 */
class WindowSwitcherController(
    private val send: (ControlFrame) -> Unit,
    private val layoutRev: () -> Int = { 0 }
) {
    private val seqCounter = AtomicInteger(0)
    private val _state = MutableStateFlow(WindowSwitcherState())
    val state: StateFlow<WindowSwitcherState> = _state.asStateFlow()

    /** `seq` of the outstanding list request, used to reject stale/unsolicited responses. */
    @Volatile
    private var outstandingSeq: Int? = null

    /** Asks the Mac for its current window list. Safe to call repeatedly (refresh). */
    fun requestWindowList() {
        val seq = seqCounter.incrementAndGet()
        outstandingSeq = seq
        _state.value = _state.value.copy(
            phase = WindowSwitcherState.Phase.Loading,
            pendingWindowID = null,
            failure = null,
            retryWindowID = null
        )
        send(KiriWindowWire.listRequestFrame(seq, layoutRev()))
    }

    /**
     * Asks the host to raise [windowID] onto the virtual display. Fire-and-forget: the Mac does not
     * ack `BRING_WINDOW`, so the UI marks the row pending and the caller dismisses the sheet.
     */
    fun bringToFront(windowID: Long) {
        if (windowID !in 0..KiriWindowWire.WINDOW_ID_MASK) return
        val current = _state.value
        if (current.windows.none { it.windowID == windowID && current.canBring(it) }) return
        _state.value = current.copy(pendingWindowID = windowID, failure = null, retryWindowID = null)
        send(KiriWindowWire.bringWindowFrame(windowID, seqCounter.incrementAndGet(), layoutRev()))
    }

    fun refreshPicture() {
        send(ControlFrame(ControlType.REQUEST_IDR, layoutRev = layoutRev(), seq = seqCounter.incrementAndGet()))
    }

    /** Jumps directly to a Hyprland workspace and closes the sheet cleanly. */
    fun switchWorkspace(workspaceId: Int) {
        if (workspaceId <= 0) return
        send(KiriWindowWire.switchWorkspaceFrame(workspaceId, seqCounter.incrementAndGet(), layoutRev()))
        close()
    }

    fun bringToFront(entry: KiriWindowEntry) = bringToFront(entry.windowID)

    /**
     * Feeds an inbound control frame into the switcher.
     * @return true when the frame belonged to the switcher (and was consumed), false to let other
     *         handlers see it.
     */
    fun onControlFrame(frame: ControlFrame): Boolean {
        if (frame.type != ControlType.WINDOW_LIST_RESP) return false
        val expected = outstandingSeq
        if (expected == null || frame.seq != expected) return false
        val snapshot = KiriWindowWire.decodeSnapshot(frame)
        outstandingSeq = null
        _state.value = if (snapshot == null) {
            _state.value.copy(
                phase = WindowSwitcherState.Phase.Failed,
                pendingWindowID = null,
                failure = "Unreadable window list from the host"
            )
        } else {
            _state.value.withSnapshot(snapshot)
        }
        return true
    }

    /** Surfaces an out-of-band failure (session drop, request timeout) in the sheet. */
    fun fail(reason: String) {
        outstandingSeq = null
        _state.value = _state.value.copy(
            phase = WindowSwitcherState.Phase.Failed,
            pendingWindowID = null,
            failure = reason,
            retryWindowID = null
        )
    }

    fun failMove(windowID: Long) {
        if (_state.value.phase != WindowSwitcherState.Phase.Ready) {
            fail("Couldn’t refresh the window list. Try again.")
        } else {
            _state.value = _state.value.moveFailed(windowID)
        }
    }

    /** Invalidate in-flight replies on dismissal while retaining a stale snapshot for reopening. */
    fun close() {
        outstandingSeq = null
        _state.value = _state.value.closed()
    }

    /** Clears everything back to `Idle`, e.g. when the session disconnects. */
    fun reset() {
        outstandingSeq = null
        _state.value = WindowSwitcherState()
    }
}

/**
 * Compose-friendly controller factory. [send] and [layoutRev] are captured through
 * `rememberUpdatedState`, so the controller identity stays stable across recompositions while the
 * lambdas keep seeing the latest values.
 */
@Composable
fun rememberWindowSwitcherController(
    send: (ControlFrame) -> Unit,
    key: Any = Unit,
    layoutRev: () -> Int = { 0 }
): WindowSwitcherController {
    val latestSend by rememberUpdatedState(send)
    val latestLayoutRev by rememberUpdatedState(layoutRev)
    return remember(key) {
        WindowSwitcherController(
            send = { frame -> latestSend(frame) },
            layoutRev = { latestLayoutRev() }
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Sheet UI
// ---------------------------------------------------------------------------------------------

private val WsSurface = Color(0xFF0D1017)
private val WsElevated = Color(0xFF141925)
private val WsInkPrimary = Color(0xFFF3F5F8)
private val WsInkSecondary = Color(0xFF98A2B3)
private val WsAccent = Color(0xFF4169E1)
private val WsSuccess = Color(0xFF22C55E)
private val WsDanger = Color(0xFFEF4444)

/**
 * Controller-driven window switcher sheet: requests the window list on open, raises a window on tap.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WindowSwitcherSheet(
    visible: Boolean,
    controller: WindowSwitcherController,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    hostLabel: String = "Mac",
    isLinux: Boolean = false,
    onLaunchCommand: (() -> Unit)? = null
) {
    if (!visible) return
    val state by controller.state.collectAsState()
    var selected by remember { mutableStateOf<Long?>(null) }
    val dismiss by rememberUpdatedState(onDismiss)
    DisposableEffect(controller) { onDispose { controller.close() } }
    LaunchedEffect(state.phase, selected, controller) {
        if (selected == null && state.phase == WindowSwitcherState.Phase.Loading) {
            kotlinx.coroutines.delay(1500L)
            if (controller.state.value.phase == WindowSwitcherState.Phase.Loading) {
                controller.fail("Couldn’t refresh the window list. Try again.")
            }
        }
    }
    LaunchedEffect(selected, controller) {
        val id = selected ?: return@LaunchedEffect
        // BRING_WINDOW has no ack. Query placement after AX and WindowServer settle.
        for (wait in listOf(180L, 400L, 800L)) {
            kotlinx.coroutines.delay(wait)
            controller.requestWindowList()
            val result = kotlinx.coroutines.withTimeoutOrNull(1500L) {
                controller.state.first { it.phase != WindowSwitcherState.Phase.Loading }
            } ?: continue
            if (result.phase == WindowSwitcherState.Phase.Ready && result.windows.any { it.windowID == id && it.onTargetDisplay }) {
                controller.refreshPicture()
                dismiss()
                return@LaunchedEffect
            }
        }
        selected = null
        controller.failMove(id)
    }
    WindowSwitcherSheet(
        visible = visible,
        state = if (selected == null) state else state.copy(pendingWindowID = selected),
        onRequestWindows = { if (selected == null) controller.requestWindowList() },
        onBringWindow = { entry ->
            if (selected == null && controller.state.value.canBring(entry)) {
                selected = entry.windowID
                controller.bringToFront(entry)
            }
        },
        onDismiss = onDismiss,
        modifier = modifier,
        hostLabel = hostLabel,
        isLinux = isLinux,
        onSwitchWorkspace = { workspace ->
            if (selected == null) {
                controller.switchWorkspace(workspace.id)
                controller.refreshPicture()
                dismiss()
            }
        },
        onLaunchCommand = onLaunchCommand?.let { launch ->
            {
                launch()
                dismiss()
            }
        }
    )
}

/**
 * Stateless window switcher sheet. Requests the window list once per open and
 * reports window taps through [onBringWindow]; the caller owns the transport and dismissal.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WindowSwitcherSheet(
    visible: Boolean,
    state: WindowSwitcherState,
    onRequestWindows: () -> Unit,
    onBringWindow: (KiriWindowEntry) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    hostLabel: String = "Mac",
    isLinux: Boolean = false,
    onSwitchWorkspace: (KiriWorkspaceEntry) -> Unit = {},
    onLaunchCommand: (() -> Unit)? = null
) {
    if (!visible) return

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember(visible) { mutableStateOf("") }
    val showFilter = state.windows.size > 4
    LaunchedEffect(showFilter) {
        if (!showFilter && query.isNotEmpty()) query = ""
    }

    // A previous snapshot is only a hint until a fresh reply arrives on this opening.
    LaunchedEffect(visible) {
        onRequestWindows()
    }

    val filtered = remember(state.snapshot, query, showFilter) {
        val q = if (showFilter) query.trim().lowercase() else ""
        if (q.isEmpty()) {
            state.windows
        } else {
            state.windows.filter { entry ->
                entry.appName.lowercase().contains(q) ||
                    entry.title.lowercase().contains(q) ||
                    entry.label.lowercase().contains(q)
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = WsSurface,
        scrimColor = Color(0xAA000000),
        dragHandle = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(36.dp)
                        .height(4.dp)
                        .background(WsInkSecondary.copy(alpha = 0.5f), RoundedCornerShape(2.dp))
                )
            }
        }
    ) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp)
        ) {
            SheetHeader(
                state = state,
                hostLabel = hostLabel,
                isLinux = isLinux,
                onLaunchCommand = onLaunchCommand,
                onRefresh = onRequestWindows
            )

            Spacer(Modifier.height(10.dp))

            when (state.phase) {
                WindowSwitcherState.Phase.Loading -> LoadingRow(hostLabel = hostLabel)
                WindowSwitcherState.Phase.Failed -> FailedRow(
                    reason = state.failure ?: "Could not load the window list",
                    onRetry = onRequestWindows
                )
                WindowSwitcherState.Phase.Idle -> HintRow("Open the switcher to load $hostLabel windows")
                WindowSwitcherState.Phase.Ready -> if (state.failure != null) {
                    FailedRow(reason = state.failure, onRetry = {
                        val entry = state.windows.firstOrNull { it.windowID == state.retryWindowID && state.canBring(it) }
                        if (entry == null) onRequestWindows() else onBringWindow(entry)
                    })
                }
            }
            if (state.snapshot != null) {
                if (state.phase != WindowSwitcherState.Phase.Ready || state.failure != null) Spacer(Modifier.height(10.dp))
                if (state.workspaces.isNotEmpty()) {
                    WorkspaceStrip(
                        workspaces = state.workspaces,
                        enabled = state.phase == WindowSwitcherState.Phase.Ready && !state.isBusy,
                        onSelect = onSwitchWorkspace
                    )
                    Spacer(Modifier.height(10.dp))
                }
                if (state.phase != WindowSwitcherState.Phase.Ready) {
                    HintRow("Last known windows — refresh to use")
                    Spacer(Modifier.height(10.dp))
                }
                if (state.windows.isEmpty()) {
                    HintRow(if (state.phase == WindowSwitcherState.Phase.Ready) "No windows are open on $hostLabel" else "No windows in the last list")
                } else {
                    if (showFilter) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            placeholder = {
                                Text(
                                    "Filter windows…",
                                    color = WsInkSecondary.copy(alpha = 0.7f),
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            },
                            trailingIcon = if (query.isNotEmpty()) {
                                {
                                    Box(
                                        modifier = Modifier
                                            .size(28.dp)
                                            .clip(CircleShape)
                                            .clickable { query = "" }
                                            .semantics { contentDescription = "Clear filter" },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            "×",
                                            color = WsInkSecondary,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }
                            } else null,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = LocalTextStyle.current.copy(
                                color = WsInkPrimary,
                                fontSize = 13.sp,
                                fontFamily = FontFamily.Monospace
                            ),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = WsInkPrimary,
                                unfocusedTextColor = WsInkPrimary,
                                cursorColor = WsAccent,
                                focusedBorderColor = WsAccent.copy(alpha = 0.75f),
                                unfocusedBorderColor = Color(0x22F3F5F8),
                                focusedContainerColor = WsElevated,
                                unfocusedContainerColor = WsElevated
                            )
                        )

                        Spacer(Modifier.height(10.dp))
                    }

                    if (filtered.isEmpty()) {
                        HintRow("No window matches \"${query.trim()}\"")
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 380.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = 4.dp)
                        ) {
                            items(filtered, key = { it.windowID }) { entry ->
                                WindowRow(
                                    entry = entry,
                                    frontmost = state.phase == WindowSwitcherState.Phase.Ready && state.snapshot?.isFrontmost(entry) == true,
                                    pending = state.pendingWindowID == entry.windowID,
                                    enabled = state.canBring(entry),
                                    showPlacement = state.phase == WindowSwitcherState.Phase.Ready,
                                    onClick = { if (state.canBring(entry)) onBringWindow(entry) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceStrip(
    workspaces: List<KiriWorkspaceEntry>,
    enabled: Boolean,
    onSelect: (KiriWorkspaceEntry) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (ws in workspaces) {
            val shape = RoundedCornerShape(10.dp)
            Row(
                modifier = Modifier
                    .widthIn(min = 44.dp)
                    .heightIn(min = 36.dp)
                    .clip(shape)
                    .background(
                        if (ws.active) WsAccent.copy(alpha = 0.22f) else WsElevated,
                        shape
                    )
                    .border(
                        width = 1.dp,
                        color = if (ws.active) WsAccent.copy(alpha = 0.80f) else Color(0x1FF3F5F8),
                        shape = shape
                    )
                    .clickable(enabled = enabled) { onSelect(ws) }
                    .semantics {
                        contentDescription = buildString {
                            append("Workspace ${ws.name}")
                            if (ws.active) append(", active")
                            if (ws.windows > 0) append(", ${ws.windows} windows")
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = ws.name,
                    color = if (ws.active) WsInkPrimary else WsInkSecondary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = if (ws.active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1
                )
                if (ws.windows > 0) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(if (ws.active) WsAccent else WsInkSecondary.copy(alpha = 0.65f))
                    )
                }
            }
        }
    }
}

@Composable
private fun SheetHeader(
    state: WindowSwitcherState,
    hostLabel: String,
    isLinux: Boolean,
    onLaunchCommand: (() -> Unit)?,
    onRefresh: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                "Switch",
                color = WsInkPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
            val subtitle = when {
                state.phase == WindowSwitcherState.Phase.Ready ->
                    buildString {
                        append("${state.windows.size} open on $hostLabel")
                        if (state.frontmostAppName.isNotBlank()) {
                            append(" · front ${state.frontmostAppName}")
                        }
                    }
                state.phase == WindowSwitcherState.Phase.Loading -> "Asking $hostLabel…"
                state.phase == WindowSwitcherState.Phase.Failed -> "Window list unavailable"
                else -> "$hostLabel window list"
            }
            Text(
                subtitle,
                color = WsInkSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (onLaunchCommand != null) {
            val launchLabel = if (isLinux) "Launcher" else "Spotlight"
            val chipShape = RoundedCornerShape(999.dp)
            Box(
                modifier = Modifier
                    .clip(chipShape)
                    .background(WsAccent.copy(alpha = 0.16f), chipShape)
                    .border(1.dp, WsAccent.copy(alpha = 0.45f), chipShape)
                    .clickable(onClick = onLaunchCommand)
                    .semantics { contentDescription = "Open $launchLabel on $hostLabel" }
                    .padding(horizontal = 11.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = launchLabel,
                    color = WsInkPrimary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
        TextButton(
            onClick = onRefresh,
            enabled = state.phase != WindowSwitcherState.Phase.Loading,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
        ) {
            Text(
                "Refresh",
                color = if (state.phase == WindowSwitcherState.Phase.Loading) {
                    WsInkSecondary.copy(alpha = 0.5f)
                } else {
                    WsAccent
                },
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun LoadingRow(hostLabel: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(WsElevated, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            color = WsAccent,
            strokeWidth = 2.dp
        )
        Text(
            "Reading open windows from $hostLabel",
            color = WsInkSecondary,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun FailedRow(reason: String, onRetry: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(WsElevated, RoundedCornerShape(12.dp))
            .border(1.dp, WsDanger.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            reason,
            color = WsInkPrimary,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onRetry) {
            Text("Retry", color = WsAccent, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun HintRow(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(WsElevated, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 16.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(text, color = WsInkSecondary, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun WindowRow(
    entry: KiriWindowEntry,
    frontmost: Boolean,
    pending: Boolean,
    enabled: Boolean,
    showPlacement: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(12.dp)
    val a11yLabel = if (entry.appName.isBlank() || entry.label.equals(entry.appName, ignoreCase = true)) {
        "Switch to ${entry.label}"
    } else {
        "Bring ${entry.appName} — ${entry.label}"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(WsElevated, shape)
            .border(
                1.dp,
                if (frontmost) WsAccent.copy(alpha = 0.55f) else Color(0x14F3F5F8),
                shape
            )
            .clickable(enabled = enabled, onClick = onClick)
            .semantics {
                contentDescription = a11yLabel
            }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    entry.appName.ifBlank { "Unknown app" },
                    color = WsInkPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (entry.workspaceName.isNotBlank()) {
                    WindowChip("WS ${entry.workspaceName}", WsInkSecondary)
                }
                if (frontmost) {
                    WindowChip("Frontmost", WsAccent)
                }
            }
            if (entry.label != entry.appName) {
                Text(
                    entry.label,
                    color = WsInkSecondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        when {
            pending -> CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                color = WsAccent,
                strokeWidth = 2.dp
            )
            showPlacement && entry.onTargetDisplay -> WindowChip("On display", WsSuccess)
            else -> Text(
                "Bring",
                color = if (enabled) WsAccent else WsInkSecondary.copy(alpha = 0.5f),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun WindowChip(text: String, tint: Color) {
    Box(
        modifier = Modifier
            .background(tint.copy(alpha = 0.16f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text,
            color = tint,
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium
        )
    }
}