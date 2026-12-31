package dev.kiri.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import android.view.Surface
import dev.kiri.audio.PcmFrameAccumulator
import dev.kiri.audio.MicUplink
import dev.kiri.audio.MicRoute
import dev.kiri.audio.OpusAudioDecoder
import dev.kiri.audio.PcmPlayback
import dev.kiri.audio.openPcmPlayback
import dev.kiri.protocol.*
import dev.kiri.ui.DeckKey
import dev.kiri.ui.DeckKeycode
import dev.kiri.ui.DeckModifier
import dev.kiri.ui.DeckWire
import dev.kiri.ui.textKeys
import dev.kiri.video.LowLatencyVideoDecoder
import dev.kiri.video.VideoSize
import java.io.IOException
import java.net.PortUnreachableException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** High-frequency stream statistics collected only inside the expanded controls popover or waiting panel. */
data class StreamStats(
    val rttMs: Float = 0f,
    val fps: Int = 0,
    val videoPackets: Long = 0,
    val assembledFrames: Long = 0,
    val lostFrames: Int = 0,
    val renderedFrames: Long = 0,
    val fecRecoveredFrames: Int = 0
)

/** Live instrument telemetry surfaced to the Compose status strip. */
data class SessionTelemetry(
    val connectionId: Int = 0,
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val videoPackets: Long = 0,
    val assembledFrames: Long = 0,
    val lostFrames: Int = 0,
    val renderedFrames: Long = 0,
    val visibleSize: VideoSize? = null,
    val videoStalled: Boolean = false,
    val hostAddress: String = "",
    val rttMs: Float = 0f,
    val fps: Int = 0,
    val fecRecoveredFrames: Int = 0,
    val activeLayoutRev: Int = 0,
    val decodedLayoutRev: Int = 0,
    val micTransmitting: Boolean = false,
    val audioPlaying: Boolean = false,
    val agentState: String = "Idle",
    val windowCount: Int = 0,
    val frontmostAppName: String = "",
    val micError: String? = null,
    val micRoute: MicRoute = MicRoute.OFF,
    val macAccessibilityMissing: Boolean = false,
    val skydiveArming: Boolean = false,
    val hostCaps: HostCapabilities = HostCapabilities.DEFAULT_MACOS,
    val pongReceived: Boolean = false
)

/** Serialized by the service; a double tap cancels a wait or is ignored just after firing. */
internal class SkydiveRequest {
    enum class Result { WAIT, FIRE, DROP }
    private data class Pending(val atNs: Long, val rev: Int, val alreadyRouted: Boolean)
    private var pending: Pending? = null
    private var lastTapNs: Long? = null

    fun tap(nowNs: Long, rev: Int, routed: Boolean): Boolean {
        val repeat = lastTapNs?.let { nowNs - it < 350_000_000L } == true
        lastTapNs = nowNs
        if (pending != null || repeat) {
            cancel()
            return false
        }
        pending = Pending(nowNs, rev, routed)
        return true
    }

    fun poll(nowNs: Long, rev: Int, inputReady: Boolean, routed: Boolean): Result {
        val request = pending ?: return Result.DROP
        if (rev != request.rev || nowNs - request.atNs >= MicUplink.ROUTE_TIMEOUT_NS ||
            (request.alreadyRouted && !routed)) {
            cancel()
            return Result.DROP
        }
        if (!routed || !inputReady) return Result.WAIT
        cancel()
        lastTapNs = nowNs
        return Result.FIRE
    }

    fun cancel() { pending = null }
}

internal fun audioLayoutReady(state: SessionTelemetry): Boolean =
    state.connected && state.activeLayoutRev != 0 && state.renderedFrames > 0 &&
        !state.videoStalled && state.decodedLayoutRev == state.activeLayoutRev

private const val RTT_STALE_AFTER_NS = 2_000_000_000L

internal fun canDictate(start: SessionTelemetry, live: SessionTelemetry, inboundNs: Long, nowNs: Long) =
    start.connectionId == live.connectionId && start.activeLayoutRev == live.activeLayoutRev &&
        audioLayoutReady(live) && !live.micTransmitting && inboundNs != 0L &&
        nowNs - inboundNs in 0..RTT_STALE_AFTER_NS

internal fun systemAudioControl(enabled: Boolean, rev: Int, seq: Int) =
    ControlFrame(ControlType.SYSTEM_AUDIO_ENABLE, layoutRev = rev, seq = seq,
        payload = byteArrayOf(if (enabled) 1 else 0))

internal fun acceptsSystemAudio(state: SessionTelemetry, packet: MediaPacket): Boolean =
    audioLayoutReady(state) && state.audioPlaying && !state.micTransmitting &&
        packet.kind == MediaKind.AUDIO_DOWN && packet.layoutRev == state.activeLayoutRev &&
        packet.sliceIdx == 0 && packet.sliceCount == 1

/** Accessed under the service lock; publish with other counters, not per recovery. */
internal class VideoRecoveryCounter {
    private var recovered = 0
    val count: Int get() = recovered
    fun record() { recovered++ }
    fun publish(state: SessionTelemetry): SessionTelemetry = state.copy(fecRecoveredFrames = recovered)
}

/**
 * Bounded auto-retry budget for a session the user never asked to close (link lost, Mac asleep,
 * network flap). The UI arms exactly one window per loss with [open] and asks for the next retry
 * time; nothing here ever regenerates a window on its own.
 *
 * Invariants this encodes for the caller:
 * - One window per drop: [close] ends it for good, so an explicit cancel cannot be overtaken by a
 *   retry that was already scheduled.
 * - Bounded to [windowMs] (60 s) of wall-clock time from the loss: a retry whose slot would land
 *   past the deadline is never handed out, and an expired window stays expired until the user
 *   connects again — returning to the app later cannot fire a late retry.
 * - Absolute slot times (offsets from the loss, not from the previous attempt), so a foreground
 *   pause only costs the pending wait: the caller resumes with [delayMs] instead of restarting the
 *   ladder. Foreground gating itself is the caller's job; the clock is passed in.
 *
 * No Android types and an injected clock keep this state machine testable on the JVM
 * (`ReconnectWindowTest`). Callers must use a single thread (the activity's main thread).
 */
internal class ReconnectWindow(
    private val delaysMs: List<Long> = DEFAULT_DELAYS_MS,
    private val windowMs: Long = DEFAULT_WINDOW_MS
) {
    internal companion object {
        /** Wait before retry n; sums to [DEFAULT_WINDOW_MS] so the ladder fills the window. */
        val DEFAULT_DELAYS_MS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 10_000L, 15_000L, 20_000L)
        const val DEFAULT_WINDOW_MS = 60_000L
    }

    /** True while the budget can still fund a retry the caller asked about. */
    var isOpen = false
        private set

    /** Retries already fired inside this window. */
    var attempts = 0
        private set

    private var openedAtMs = 0L

    val deadlineAtMs: Long get() = openedAtMs + windowMs

    /** Arm a fresh window at [nowMs]; returns the first due time, or null when nothing fits. */
    fun open(nowMs: Long): Long? {
        openedAtMs = nowMs
        attempts = 0
        isOpen = true
        val due = dueAtMs()
        if (due == null) isOpen = false
        return due
    }

    /** End the window for good: explicit cancel, manual connect, or a live session. */
    fun close() {
        isOpen = false
        attempts = 0
    }

    /** Absolute time of the upcoming retry, or null once the window cannot fund another attempt. */
    fun dueAtMs(): Long? {
        if (!isOpen || attempts !in delaysMs.indices) return null
        val due = openedAtMs + delaysMs.subList(0, attempts + 1).sum()
        return due.takeIf { it <= deadlineAtMs }
    }

    /**
     * Wait before the upcoming retry, or null when there is none to offer — no slot left, or the
     * window's [deadlineAtMs] already passed at [nowMs]. Refusing a past-due slot is what makes a
     * late foreground return inert instead of an immediate retry.
     */
    fun delayMs(nowMs: Long): Long? {
        if (!isOpen || nowMs > deadlineAtMs) return null
        val due = dueAtMs() ?: return null
        return (due - nowMs).coerceAtLeast(0L)
    }

    /** Record a retry the caller just fired; the next one moves to the following slot. */
    fun onRetryFired() {
        if (isOpen && attempts < delaysMs.size) attempts++
    }

    /** Wall-clock budget left, never negative. */
    fun remainingMs(nowMs: Long): Long = (deadlineAtMs - nowMs).coerceAtLeast(0L)
}

/**
 * One entry of the macOS host's `WindowSnapshot` (KiriHost/WindowController.swift, `WindowEntry`).
 * Mirrors the Swift `JSONEncoder` payload delivered in a `WINDOW_LIST_RESP` control frame.
 */
data class WindowEntry(
    val windowId: Long,
    val pid: Int,
    val appName: String,
    val bundleId: String,
    val title: String,
    val onTargetDisplay: Boolean
)

/**
 * Decoded `WINDOW_LIST_RESP` payload. The Swift host JSON-encodes `WindowSnapshot` with its
 * default key names (`frontmostBundleID`, `frontmostAppName`, `windows`) and `WindowEntry`
 * key names (`windowID`, `pid`, `appName`, `bundleID`, `title`, `onTargetDisplay`).
 * `windowID` is a `UInt32` on the wire, so it is widened to [Long] here to stay positive.
 */
data class WindowSnapshot(
    val frontmostBundleId: String,
    val frontmostAppName: String,
    val windows: List<WindowEntry>
) {
    companion object {
        fun fromJson(payload: ByteArray): WindowSnapshot? = try {
            val root = JSONObject(String(payload, Charsets.UTF_8))
            val array = root.optJSONArray("windows")
            val count = array?.length() ?: 0
            val windows = ArrayList<WindowEntry>(count)
            for (i in 0 until count) {
                val o = array?.optJSONObject(i) ?: continue
                windows.add(
                    WindowEntry(
                        windowId = o.optLong("windowID", 0L) and 0xFFFF_FFFFL,
                        pid = o.optInt("pid", 0),
                        appName = o.optString("appName", ""),
                        bundleId = o.optString("bundleID", ""),
                        title = o.optString("title", ""),
                        onTargetDisplay = o.optBoolean("onTargetDisplay", false)
                    )
                )
            }
            WindowSnapshot(
                frontmostBundleId = root.optString("frontmostBundleID", ""),
                frontmostAppName = root.optString("frontmostAppName", ""),
                windows = windows
            )
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Microphone uplink format carried in `MediaKind.AUDIO_UP` media packets (UDP 7714).
 * Raw little-endian PCM16 @ 16 kHz mono, 20 ms frames (640 B) so every frame fits in one
 * MTU-safe datagram with the 24-byte media header.
 */
object KiriAudio {
    const val SAMPLE_RATE: Int = 16_000
    const val CHANNEL_COUNT: Int = 1
    const val BYTES_PER_SAMPLE: Int = 2
    const val FRAME_MS: Int = 20
    const val FRAME_BYTES: Int = SAMPLE_RATE / 1000 * FRAME_MS * CHANNEL_COUNT * BYTES_PER_SAMPLE
}

/**
 * Foreground service holding the live TCP 7710 + UDP 7713 Kiri session across
 * Activity recreations, fold/unfold transitions, rotations, and Android Split-Screen changes.
 * Automatically mutes the microphone and releases held keys when backgrounded.
 *
 * Wire duties implemented here:
 * - TCP control read loop with magic resync, heartbeat RTT (PING -> PONG echo of `seq`) telemetry.
 * - `WINDOW_LIST_REQ` -> `WINDOW_LIST_RESP` (JSON `WindowSnapshot`) and `BRING_WINDOW` (4B BE windowID).
 * - Video FPS telemetry from reassembled UDP frames.
 * - Microphone capture uplinked as sliced `AUDIO_UP` media packets; `AUDIO_DOWN` playback hook.
 */
class KiriSessionService : Service() {
    inner class LocalBinder : Binder() {
        fun getService(): KiriSessionService = this@KiriSessionService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _telemetry = MutableStateFlow(SessionTelemetry())
    val telemetry: StateFlow<SessionTelemetry> = _telemetry.asStateFlow()

    private val _streamStats = MutableStateFlow(StreamStats())
    /** High-frequency volatile stats (RTT, FPS, packet/frame counters) kept out of root [telemetry]. */
    val streamStats: StateFlow<StreamStats> = _streamStats.asStateFlow()

    private val _windowSnapshot = MutableStateFlow<WindowSnapshot?>(null)
    /** Latest host macOS window list, refreshed by [requestWindowList]. */
    val windowSnapshot: StateFlow<WindowSnapshot?> = _windowSnapshot.asStateFlow()

    private val writer = Dispatchers.IO.limitedParallelism(1)
    // A replacement must never configure against a surface still owned by the previous codec.
    private val videoThread = HandlerThread("folio-video").apply { start() }
    private val videoHandler = Handler(videoThread.looper)
    private val startup = VideoStartup()
    private val windowResponseGate = WindowResponseGate()
    private var target: Surface? = null
    @Volatile private var decoder: LowLatencyVideoDecoder? = null

    private class Link(val tcp: Socket, val udp: DatagramSocket) {
        val out = tcp.getOutputStream()
        @Volatile var inputEpoch = 0L
        val packets = AtomicLong()
        val rxBytes = AtomicLong()
        @Volatile var framesStarted = 0L
        val assembled = AtomicLong()
        val rendered = AtomicLong()
        val recovery = VideoRecoveryCounter()
        @Volatile var lost = 0
        var lastReportMs = 0L
        var lastFeedbackMs = 0L
    }

    private var attempt = 0
    private var pendingSocket: Socket? = null
    @Volatile private var link: Link? = null
    private val udpSocket get() = link?.udp
    private val seqCounter = AtomicInteger(0)

    // Heartbeat RTT bookkeeping: control seq -> monotonic send time (ns).
    private val inflightPings = ConcurrentHashMap<Int, Long>()
    private val lastInboundAtNs = AtomicLong(0L)

    // Video FPS window.
    private val frameWindowStartNs = AtomicLong(0L)
    private val framesInWindow = AtomicInteger(0)

    // Uplink audio.
    private val audioSeq = AtomicInteger(0)
    @Volatile private var audioRecord: AudioRecord? = null
    private var micUplink: MicUplink? = null
    private var micRecordingCallback: AudioManager.AudioRecordingCallback? = null
    private var micRouteJob: Job? = null
    private val skydive = SkydiveRequest()
    private var skydiveJob: Job? = null

    private var playback: PcmPlayback? = null
    private var opusDecoder: OpusAudioDecoder? = null
    private val opusExecutor = Executors.newSingleThreadExecutor {
        Thread(it, "kiri-opus-decode").apply { isDaemon = true }
    }
    private val opusPending = AtomicInteger(0)

    @Synchronized
    fun setSystemAudio(enabled: Boolean): Boolean {
        if (!enabled) {
            disableSystemAudio()
            return true
        }
        val current = link ?: return false
        val state = telemetry.value
        if (!audioLayoutReady(state) || state.micTransmitting) return false
        if (playback != null) return true
        val player = openPcmPlayback() ?: return false
        playback = player
        _telemetry.update { it.copy(audioPlaying = true) }
        val rev = startup.rev
        scope.launch(writer) {
            val frame = synchronized(this@KiriSessionService) {
                if (link === current && playback === player && startup.rev == rev && audioLayoutReady(telemetry.value)) {
                    systemAudioControl(true, rev, seqCounter.incrementAndGet())
                } else null
            }
            if (frame != null) {
                writeControlNow(current, frame)
            }
        }
        return true
    }

    @Synchronized
    private fun disableSystemAudio(revision: Int = startup.rev) {
        val opus = opusDecoder
        opusDecoder = null
        val player = playback
        playback = null
        if (player == null && opus == null) return
        if (player != null) {
            _telemetry.update { it.copy(audioPlaying = false) }
            sendControl(systemAudioControl(false, revision, seqCounter.incrementAndGet()))
        }
        scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            player?.mute()
            player?.stop()
            opus?.close()
        }
    }

    /**
     * Every decoded inbound TCP control frame (after the service's own handling). Wire it to
     * `WindowSwitcherController.onControlFrame` to route `WINDOW_LIST_RESP` replies, etc.
     */
    @Volatile var onControlFrame: ((ControlFrame) -> Unit)? = null

    /** Invoked when the Mac host sends a UTF-8 clipboard update via `CLIPBOARD_SYNC`. */
    @Volatile var onClipboardFromMac: ((String) -> Unit)? = null

    /**
     * The session's connected UDP media socket (`connected` to host:[KiriWire.MEDIA_PORT]).
     * Used for video and other session media. Null while disconnected.
     */
    val mediaSocket: DatagramSocket?
        get() = udpSocket

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    /**
     * Start one connection attempt. Supersedes any live session and any attempt still in flight:
     * [disconnect] bumps the attempt id, so a late-arriving failure from an older attempt can never
     * publish state or steal the new link. Mutes the microphone on the way in (a fresh session never
     * inherits a hot uplink).
     */
    @Synchronized
    fun connect(host: String, initialCaps: HostCapabilities = HostCapabilities.DEFAULT_MACOS) {
        val address = tailscaleIpv4(host) ?: return
        disconnect()
        val id = attempt
        _streamStats.value = StreamStats()
        _telemetry.update { it.copy(connecting = true, hostAddress = host, hostCaps = initialCaps, pongReceived = false) }
        scope.launch {
            var socket: Socket? = null
            var media: DatagramSocket? = null
            try {
                val tcp = Socket().also { socket = it }
                synchronized(this@KiriSessionService) {
                    if (id != attempt) return@launch
                    pendingSocket = tcp
                }
                tcp.tcpNoDelay = true
                // A black-holed link never reports EOF. Use the normal teardown/retry path.
                tcp.soTimeout = 3_000
                tcp.connect(InetSocketAddress(address, KiriWire.CONTROL_PORT), 3_000)
                val udp = DatagramSocket().also { media = it }
                // An IDR can arrive as hundreds of back-to-back 1360-byte slices.
                udp.receiveBufferSize = 4 * 1024 * 1024
                udp.connect(tcp.inetAddress, KiriWire.MEDIA_PORT)
                Log.i(TAG, "UDP SO_RCVBUF=" + udp.receiveBufferSize)
                val current = Link(tcp, udp)
                synchronized(this@KiriSessionService) {
                    if (id != attempt) return@launch
                    link = current
                    pendingSocket = null
                    startup.connect()
                    _telemetry.update { it.copy(connectionId = id, connected = true, connecting = false) }
                    bindDecoder()
                }
                launch { heartbeatLoop(current) }
                launch { udpReceiveLoop(current) }
                launch(writer) {
                    if (decoder == null) prime(current)
                    videoMaintenanceLoop(current)
                }
                tcpReceiveLoop(tcp)
            } catch (e: Exception) {
                // Whatever the transport threw, the auto-retry loop owns the next move: swallow it,
                // publish a clean disconnected state below, and never let one failure kill the process.
                if (socket?.isClosed != true) Log.w(TAG, "Connection failed", e)
            } finally {
                synchronized(this@KiriSessionService) { if (id == attempt) disconnect() }
                media?.close()
                runCatching { socket?.close() }
            }
        }
    }

    @Synchronized
    fun measureViewport(req: ResizeRequest) {
        val previousRev = startup.rev
        if (!startup.measure(req)) return
        cancelSkydive()
        disableSystemAudio(previousRev)
        _telemetry.update { it.copy(activeLayoutRev = startup.rev, decodedLayoutRev = 0) }
        bindDecoder()
    }

    @Synchronized
    fun attachSurface(surface: Surface) {
        if (!surface.isValid || (target === surface && decoder != null)) return
        target = surface
        bindDecoder()
    }

    @Synchronized
    fun detachSurface(surface: Surface) {
        if (surface !== target) return
        target = null
        bindDecoder()
    }

    @Synchronized
    fun retryVideo() {
        if (link == null) return
        startup.retry()
        bindDecoder()
    }

    private fun bindDecoder() {
        decoder?.release()
        decoder = null
        startup.restart()
        _streamStats.update {
            it.copy(videoPackets = 0, assembledFrames = 0, lostFrames = 0, renderedFrames = 0, fecRecoveredFrames = 0)
        }
        _telemetry.update {
            it.copy(
                decodedLayoutRev = 0,
                videoPackets = 0,
                assembledFrames = 0,
                renderedFrames = 0,
                visibleSize = null,
                videoStalled = false
            )
        }
        val current = link ?: return
        current.packets.set(0)
        current.assembled.set(0)
        current.rendered.set(0)
        val surface = target?.takeIf { it.isValid } ?: return
        val req = startup.viewport ?: return
        lateinit var next: LowLatencyVideoDecoder
        next = LowLatencyVideoDecoder(
            videoHandler,
            surface,
            VideoSize(req.widthPx, req.heightPx),
            startup.rev,
            targetFps = req.fps,
            onRendered = { rev, size ->
                synchronized(this) {
                    if (decoder === next) {
                        startup.rendered(rev, current.framesStarted)
                        val count = current.rendered.incrementAndGet()
                        val waitingForResize = rev != startup.rev && startup.exhausted
                        if (count == 1L || rev != telemetry.value.decodedLayoutRev ||
                            size != telemetry.value.visibleSize || telemetry.value.videoStalled != waitingForResize) {
                            Log.i(TAG, "Rendered rev=$rev visible=$size packets=${current.packets.get()}")
                            _telemetry.update {
                                it.copy(decodedLayoutRev = rev, visibleSize = size, renderedFrames = count,
                                    videoStalled = waitingForResize)
                            }
                        }
                    }
                }
            },
            onFailure = {
                synchronized(this) {
                    if (decoder === next) {
                        startup.failed(System.nanoTime() / 1_000_000)
                        _telemetry.update { it.copy(decodedLayoutRev = 0, videoStalled = true) }
                    }
                }
            },
            onRequestIdr = {
                sendControl(ControlFrame(ControlType.REQUEST_IDR, layoutRev = startup.rev, seq = seqCounter.incrementAndGet()))
            })
        decoder = next
    }

    @Synchronized
    fun sendPointer(ev: PointerEvent) {
        val state = telemetry.value
        if (!state.connected || state.videoStalled || state.renderedFrames == 0L ||
            state.decodedLayoutRev != state.activeLayoutRev) return
        sendControl(ControlFrame(ControlType.INPUT_POINTER, layoutRev = state.activeLayoutRev,
            seq = 0, payload = ev.encode()))
    }

    @Synchronized
    fun releaseAllInput() {
        link?.let { it.inputEpoch++ }
        val rev = _telemetry.value.activeLayoutRev
        sendControl(ControlFrame(ControlType.RELEASE_ALL_INPUT, layoutRev = rev, seq = seqCounter.incrementAndGet()))
    }

    /** Ask the host for its macOS window list; the reply lands in [windowSnapshot]. */
    fun requestWindowList() {
        sendControl(
            ControlFrame(
                ControlType.WINDOW_LIST_REQ,
                layoutRev = _telemetry.value.activeLayoutRev,
                seq = seqCounter.incrementAndGet()
            )
        )
    }

    /**
     * Ask the host to move the given macOS `CGWindowID` onto Kiri's virtual display.
     * Payload is the 4-byte big-endian `UInt32` windowID parsed by `KiriHost/main.swift`.
     */
    fun bringWindow(windowId: Long) {
        val payload = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN)
            .putInt((windowId and 0xFFFF_FFFFL).toInt())
            .array()
        sendControl(
            ControlFrame(
                ControlType.BRING_WINDOW,
                layoutRev = _telemetry.value.activeLayoutRev,
                seq = seqCounter.incrementAndGet(),
                payload = payload
            )
        )
    }

    /** Start AUDIO_UP only on a foreground user action. Callers own runtime permission. */
    @Synchronized
    fun startMicCapture() {
        if (audioRecord != null) return
        val current = link ?: return
        dismissMicError()
        disableSystemAudio()
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                KiriAudio.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            check(minBuf > 0)
            val rec = AudioRecord.Builder()
                // Use the speech-recognition path instead of the OEM's VoIP processing.
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setPrivacySensitive(true)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(KiriAudio.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, KiriAudio.FRAME_BYTES * 2))
                .build()
            audioRecord = rec
            check(rec.state == AudioRecord.STATE_INITIALIZED)
            val callback = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                    synchronized(this@KiriSessionService) {
                        if (audioRecord !== rec) return
                        if (configs.any { it.clientAudioSessionId == rec.audioSessionId && it.isClientSilenced }) {
                            stopMicCapture(MIC_SILENCED)
                        }
                    }
                }
            }
            micRecordingCallback = callback
            rec.registerAudioRecordingCallback(mainExecutor, callback)
            rec.startRecording()
            check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            if (rec.activeRecordingConfiguration?.isClientSilenced == true) {
                stopMicCapture(MIC_SILENCED)
                return
            }
            val uplink = MicUplink(current.tcp.inetAddress, audioSeq)
            micUplink = uplink
            _telemetry.update { it.copy(micTransmitting = true, micRoute = MicRoute.STARTING) }
            micRouteJob = scope.launch {
                while (isActive) {
                    synchronized(this@KiriSessionService) {
                        if (micUplink !== uplink) return@launch
                        _telemetry.update { it.copy(micRoute = uplink.routeState()) }
                    }
                    delay(50)
                }
            }
            Thread({ audioPump(rec, current, uplink) }, "kiri-mic-uplink").apply {
                isDaemon = true
                priority = Thread.MAX_PRIORITY
            }.start()
        } catch (e: Exception) {
            Log.w(TAG, "Could not start microphone uplink", e)
            stopMicCapture("Microphone could not start. Check access and try again.")
        }
    }

    /** Stop and release the microphone uplink. Idempotent. */
    @Synchronized
    fun stopMicCapture() = stopMicCapture(null)

    private fun stopMicCapture(error: String?) {
        cancelSkydive()
        micRouteJob?.cancel()
        micRouteJob = null
        val rec = audioRecord
        audioRecord = null
        micUplink?.close()
        micUplink = null
        val callback = micRecordingCallback
        micRecordingCallback = null
        if (rec != null) {
            if (callback != null) runCatching { rec.unregisterAudioRecordingCallback(callback) }
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        _telemetry.update { it.copy(micTransmitting = false, micError = error, micRoute = MicRoute.OFF) }
    }

    @Synchronized
    internal fun requestSkydive() {
        val current = link ?: return
        val uplink = micUplink ?: return
        val now = System.nanoTime()
        val revision = startup.rev
        skydiveJob?.cancel()
        if (!skydive.tap(now, revision, uplink.hasFreshRoute(now))) {
            _telemetry.update { it.copy(skydiveArming = false) }
            return
        }
        _telemetry.update { it.copy(skydiveArming = true, micError = null) }
        skydiveJob = scope.launch(writer) {
            try {
                while (isActive) {
                    val keyPair = synchronized(this@KiriSessionService) {
                        if (!isActive || link !== current || micUplink !== uplink) return@launch
                        val live = telemetry.value
                        val at = System.nanoTime()
                        when (skydive.poll(at, startup.rev, audioLayoutReady(live), uplink.hasFreshRoute(at))) {
                            SkydiveRequest.Result.DROP -> {
                                _telemetry.update {
                                    it.copy(
                                        skydiveArming = false,
                                        micError = "Skydive timed out waiting for Mac mic route — check FolioMicBridge on Mac"
                                    )
                                }
                                return@launch
                            }
                            SkydiveRequest.Result.WAIT -> null
                            SkydiveRequest.Result.FIRE -> {
                                val (down, up) = DeckKey(DeckKeycode.SPACE, DeckModifier.CTRL).taps().map {
                                    DeckWire.keyFrame(it, revision, seqCounter.incrementAndGet()).encode()
                                }
                                down to up
                            }
                        }
                    }
                    if (keyPair != null) {
                        val (downBytes, upBytes) = keyPair
                        var sentDown = false
                        // Recheck after any wait for the socket writer. Never hold the session lock over TCP.
                        writeControlBytesNow(current, downBytes) {
                            val live = telemetry.value
                            val at = System.nanoTime()
                            val ok = isActive && live.activeLayoutRev == revision && audioLayoutReady(live) &&
                                at - now < MicUplink.ROUTE_TIMEOUT_NS && uplink.hasFreshRoute(at)
                            if (ok) sentDown = true
                            ok
                        }
                        if (sentDown) {
                            try {
                                delay(25L)
                            } finally {
                                writeControlBytesNow(current, upBytes)
                            }
                        }
                        _telemetry.update { it.copy(skydiveArming = false) }
                        return@launch
                    }
                    delay(40)
                }
            } finally {
                _telemetry.update { it.copy(skydiveArming = false) }
            }
        }
    }

    private fun cancelSkydive() {
        skydive.cancel()
        skydiveJob?.cancel()
        skydiveJob = null
        _telemetry.update { it.copy(skydiveArming = false) }
    }

    fun dismissMicError() {
        _telemetry.update { it.copy(micError = null) }
    }

    fun onAppBackgrounded() {
        // PRD rule: always mute microphone and release all held keys on backgrounding
        stopMicCapture()
        setSystemAudio(false)
        releaseAllInput()
    }

    fun sendControlFrame(frame: ControlFrame) = sendControl(frame)

    @Synchronized
    fun sendClipboard(text: String) {
        if (text.isEmpty()) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        val payload = bytes.copyOf(minOf(bytes.size, MAX_CLIPBOARD_BYTES))
        sendControl(
            ControlFrame(
                ControlType.CLIPBOARD_SYNC,
                layoutRev = startup.rev,
                seq = seqCounter.incrementAndGet(),
                payload = payload
            )
        )
    }

    @Synchronized
    fun pullMacClipboard() {
        sendControl(
            ControlFrame(
                ControlType.CLIPBOARD_SYNC,
                flags = 1,
                layoutRev = startup.rev,
                seq = seqCounter.incrementAndGet()
            )
        )
    }

    internal fun dictationReady(start: SessionTelemetry) =
        canDictate(start, telemetry.value, lastInboundAtNs.get(), System.nanoTime())

    @Synchronized
    internal fun sendDictation(start: SessionTelemetry, text: String) {
        val current = link ?: return
        if (text.isBlank() || !dictationReady(start)) return
        val epoch = current.inputEpoch
        scope.launch(writer) {
            for (key in textKeys(text)) {
                // Recheck at write time, but always finish a started pair on this link.
                if (link !== current || (key.isDown && (epoch != current.inputEpoch || !dictationReady(start)))) break
                writeControlNow(current, DeckWire.keyFrame(key, start.activeLayoutRev, seqCounter.incrementAndGet()))
            }
        }
    }

    @Synchronized
    private fun sendControl(frame: ControlFrame) {
        val current = link ?: return
        val input = frame.type == ControlType.INPUT_KEY || frame.type == ControlType.INPUT_POINTER
        val epoch = current.inputEpoch
        val outgoing = if (input) {
            val state = telemetry.value
            if (!audioLayoutReady(state) || frame.layoutRev != state.activeLayoutRev) return
            frame.copy(seq = seqCounter.incrementAndGet())
        } else if (frame.type == ControlType.WINDOW_LIST_REQ) {
            val wireSeq = seqCounter.incrementAndGet()
            windowResponseGate.requested(wireSeq, frame.seq)
            _windowSnapshot.value = null
            frame.copy(seq = wireSeq)
        } else if (frame.type == ControlType.BRING_WINDOW || frame.type == ControlType.REQUEST_IDR) {
            frame.copy(seq = seqCounter.incrementAndGet())
        } else frame
        scope.launch(writer) {
            val live = telemetry.value
            if (input && (epoch != current.inputEpoch || !audioLayoutReady(live) || frame.layoutRev != live.activeLayoutRev)) return@launch
            writeControlNow(current, outgoing)
        }
    }

    private fun writeControlNow(current: Link, frame: ControlFrame) = writeControlBytesNow(current, frame.encode())

    private fun writeControlBytesNow(current: Link, bytes: ByteArray, allowed: (() -> Boolean)? = null) {
        if (link !== current) return
        try {
            // Heartbeats bypass the writer backlog, never interleave bytes within a frame.
            synchronized(current.out) {
                if (link !== current || allowed?.invoke() == false) return
                current.out.write(bytes)
                current.out.flush()
            }
        } catch (e: IOException) {
            synchronized(this) { if (link === current) disconnect() }
        }
    }

    private fun tcpReceiveLoop(sock: Socket) {
        val input = sock.getInputStream()
        val chunk = ByteArray(16 * 1024)
        val reader = HostControlReader()
        while (scope.isActive && link?.tcp === sock && !sock.isClosed) {
            val n = input.read(chunk)
            if (n <= 0) break
            for (frame in reader.read(chunk, n)) {
                synchronized(this) {
                    if (link?.tcp !== sock) return
                    lastInboundAtNs.set(System.nanoTime())
                    handleControlFrame(frame)
                }
            }
        }
    }

    private fun handleControlFrame(frame: ControlFrame) {
        var forwarded = frame
        when (frame.type) {
            ControlType.PAIR_ACK -> {
                val parsed = HostCapabilities.fromPairAckJson(frame.payload)
                _telemetry.update { it.copy(hostCaps = parsed) }
            }

            ControlType.HEARTBEAT_PONG -> onHeartbeatPong(frame.seq, frame.flags)

            // Symmetric liveness: answer pings if a host ever probes us first.
            ControlType.HEARTBEAT_PING -> sendControl(
                ControlFrame(
                    ControlType.HEARTBEAT_PONG,
                    layoutRev = frame.layoutRev,
                    seq = frame.seq,
                    payload = frame.payload
                )
            )

            ControlType.WINDOW_LIST_RESP -> {
                val originalSeq = windowResponseGate.accept(frame.seq) ?: return
                forwarded = frame.copy(seq = originalSeq)
                val snapshot = WindowSnapshot.fromJson(frame.payload)
                if (snapshot != null) {
                    _windowSnapshot.value = snapshot
                    _telemetry.update {
                        it.copy(
                            windowCount = snapshot.windows.size,
                            frontmostAppName = snapshot.frontmostAppName
                        )
                    }
                }
            }

            ControlType.AGENT_STOP_ACK -> _telemetry.update { it.copy(agentState = "Stopped") }

            // AGENT_STATE has no defined payload in the v1 host; accept a short printable label if sent.
            ControlType.AGENT_STATE -> {
                val label = String(frame.payload, Charsets.UTF_8)
                if (label.length in 1..64 && label.all { it.code in 32..126 }) {
                    _telemetry.update { it.copy(agentState = label) }
                }
            }

            ControlType.CLIPBOARD_SYNC -> {
                if (frame.payload.isNotEmpty()) {
                    val len = minOf(frame.payload.size, MAX_CLIPBOARD_BYTES)
                    val text = String(frame.payload, 0, len, Charsets.UTF_8)
                    if (text.isNotEmpty()) {
                        onClipboardFromMac?.invoke(text)
                    }
                }
            }

            else -> Unit
        }

        // Outward seam: UI controllers (window switcher) consume replies they asked for.
        onControlFrame?.invoke(forwarded)
    }

    private fun onHeartbeatPong(seq: Int, flags: Byte) {
        val axMissing = (flags.toInt() and 1) != 0
        val sentAtNs = inflightPings.remove(seq)
        if (sentAtNs == null) {
            if (_telemetry.value.macAccessibilityMissing != axMissing) {
                _telemetry.update { it.copy(macAccessibilityMissing = axMissing) }
            }
            return
        }
        val sampleMs = (System.nanoTime() - sentAtNs) / 1_000_000f
        if (sampleMs < 0f || sampleMs > 5_000f) {
            if (_telemetry.value.macAccessibilityMissing != axMissing) {
                _telemetry.update { it.copy(macAccessibilityMissing = axMissing) }
            }
            return
        }
        _streamStats.update {
            val smoothed = if (it.rttMs <= 0f) sampleMs else it.rttMs * 0.8f + sampleMs * 0.2f
            it.copy(rttMs = smoothed.coerceAtLeast(0.1f))
        }
        val current = _telemetry.value
        if (!current.pongReceived || current.macAccessibilityMissing != axMissing) {
            _telemetry.update {
                it.copy(
                    pongReceived = true,
                    macAccessibilityMissing = axMissing
                )
            }
        }
    }

    private fun prime(current: Link) {
        val hello = MediaPacket(MediaKind.AUDIO_UP, 0, 0, 0, 0, 1,
            System.nanoTime() / 1000L, ByteArray(0)).encode()
        try {
            current.udp.send(DatagramPacket(hello, hello.size))
        } catch (e: IOException) {
            if (!current.udp.isClosed) Log.w(TAG, "UDP prime failed", e)
        }
    }

    private fun udpReceiveLoop(current: Link) {
        val assembler = VideoAssembler()
        val buf = ByteArray(2048)
        val dp = DatagramPacket(buf, buf.size)
        var lastLost = 0
        var lastLossIdrMs = 0L
        while (scope.isActive && link === current) {
            try {
                dp.length = buf.size
                current.udp.receive(dp)
            } catch (_: PortUnreachableException) {
                continue
            } catch (e: IOException) {
                synchronized(this) { if (link === current) disconnect() }
                return
            }
            val pkt = MediaPacket.decode(buf, dp.length) ?: continue
            if (pkt.kind == MediaKind.AUDIO_DOWN) {
                val isOpus = (pkt.flags and MediaFlags.OPUS) != 0
                var player: PcmPlayback? = null
                var dec: OpusAudioDecoder? = null
                synchronized(this) {
                    if (link === current && acceptsSystemAudio(telemetry.value, pkt)) {
                        val activePlayer = playback
                        if (activePlayer != null) {
                            player = activePlayer
                            if (isOpus) {
                                dec = opusDecoder ?: OpusAudioDecoder().also { opusDecoder = it }
                            }
                        }
                    }
                }
                val activePlayer = player
                if (activePlayer != null) {
                    if (isOpus) {
                        val activeDec = dec
                        if (activeDec != null) {
                            val payloadCopy = pkt.payload.copyOf()
                            val ts = pkt.timestampUs
                            if (opusPending.incrementAndGet() <= MAX_OPUS_PENDING) {
                                try {
                                    opusExecutor.execute {
                                        try {
                                            if (!activePlayer.isStopped) {
                                                activeDec.decode(payloadCopy, ts) { pcmChunk, chunkTs ->
                                                    activePlayer.submit(pcmChunk, chunkTs)
                                                }
                                            }
                                        } finally {
                                            opusPending.decrementAndGet()
                                        }
                                    }
                                } catch (_: RejectedExecutionException) {
                                    opusPending.decrementAndGet()
                                }
                            } else {
                                opusPending.decrementAndGet()
                            }
                        }
                    } else {
                        activePlayer.submit(pkt)
                    }
                }
                continue
            }
            if (pkt.kind != MediaKind.VIDEO_SLICE && pkt.kind != MediaKind.VIDEO_FEC_PARITY) continue
            current.packets.incrementAndGet()
            current.rxBytes.addAndGet(dp.length.toLong())
            val frame = assembler.accept(pkt)
            current.framesStarted = assembler.framesStarted
            current.lost = assembler.lost
            if (assembler.lost > lastLost) {
                lastLost = assembler.lost
                decoder?.invalidateUntilKeyframe()
                val nowMs = System.nanoTime() / 1_000_000L
                val cooldownMs = StreamAdaptation.lossIdrCooldownMs(_streamStats.value.rttMs)
                if (nowMs - lastLossIdrMs >= cooldownMs) {
                    lastLossIdrMs = nowMs
                    sendControl(ControlFrame(ControlType.REQUEST_IDR, layoutRev = startup.rev))
                }
            }
            if (frame == null) continue
            current.assembled.incrementAndGet()
            synchronized(this) {
                if (link !== current) return
                if (frame.recovered) current.recovery.record()
                recordVideoFrame()
                decoder?.submit(frame)
            }
        }
    }

    /** Count one delivered video frame and publish FPS once per ~1s window. */
    private fun recordVideoFrame() {
        val now = System.nanoTime()
        val start = frameWindowStartNs.get()
        if (start == 0L) {
            frameWindowStartNs.compareAndSet(0L, now)
            return
        }
        val count = framesInWindow.incrementAndGet()
        val elapsed = now - start
        if (elapsed >= 1_000_000_000L) {
            val fps = (count * 1_000_000_000L / elapsed).toInt()
            framesInWindow.set(0)
            frameWindowStartNs.set(now)
            _streamStats.update { it.copy(fps = fps) }
        }
    }

    private suspend fun heartbeatLoop(current: Link) {
        while (scope.isActive && link === current) {
            val seq = seqCounter.incrementAndGet()
            inflightPings[seq] = System.nanoTime()
            writeControlNow(current, ControlFrame(ControlType.HEARTBEAT_PING,
                layoutRev = telemetry.value.activeLayoutRev, seq = seq))
            delay(HEARTBEAT_INTERVAL_MS)
        }
    }

    private data class TelemetrySample(val atMs: Long, val rxBytes: Long, val assembled: Long, val lost: Int)

    private suspend fun videoMaintenanceLoop(current: Link) {
        val sampleWindow = ArrayDeque<TelemetrySample>()
        while (scope.isActive && link === current) {
            val now = System.nanoTime() / 1_000_000
            val curBytes = current.rxBytes.get()
            val curAssembled = current.assembled.get()
            val curLost = current.lost
            if (sampleWindow.isNotEmpty()) {
                val prev = sampleWindow.last()
                if (curBytes < prev.rxBytes || curAssembled < prev.assembled || curLost < prev.lost) {
                    sampleWindow.clear()
                }
            }
            sampleWindow.addLast(TelemetrySample(now, curBytes, curAssembled, curLost))
            while (sampleWindow.size > 1 && now - sampleWindow.first().atMs > 1_000L) {
                sampleWindow.removeFirst()
            }
            val oldest = sampleWindow.first()
            val dtMs = now - oldest.atMs
            val rxKbps = if (dtMs > 0L) (((curBytes - oldest.rxBytes) * 8L) / dtMs).toInt().coerceAtLeast(0) else 0
            val dAssembled = (curAssembled - oldest.assembled).coerceAtLeast(0L)
            val dLost = (curLost - oldest.lost).coerceAtLeast(0)
            val dTotal = dAssembled + dLost
            val lossPermille = if (dTotal > 0L) ((dLost * 1000L) / dTotal).toInt().coerceIn(0, 1000) else 0

            var feedbackFrame: ControlFrame? = null
            val request = synchronized(this) {
                if (link !== current) return
                // A Surface can become valid again without a new attach callback.
                if (decoder != null && target?.isValid != true) bindDecoder()
                if (decoder == null && target?.isValid == true && startup.viewport != null) bindDecoder()
                if (decoder != null && startup.shouldRecreate(now)) {
                    startup.retry()
                    bindDecoder()
                }
                val action = if (decoder != null) startup.poll(now, current.framesStarted) else null
                if (action != null || now - current.lastReportMs >= 1000) {
                    current.lastReportMs = now
                    val packets = current.packets.get()
                    val assembled = current.assembled.get()
                    val rendered = current.rendered.get()
                    val lost = current.lost
                    val fec = current.recovery.count
                    _streamStats.update {
                        it.copy(
                            videoPackets = packets,
                            assembledFrames = assembled,
                            lostFrames = lost,
                            renderedFrames = rendered,
                            fecRecoveredFrames = fec
                        )
                    }
                    if (startup.exhausted && !_telemetry.value.videoStalled) {
                        _telemetry.update { it.copy(videoStalled = true) }
                    }
                    Log.d(TAG, "packets=$packets assembled=$assembled lost=$lost fec=$fec rendered=$rendered")
                }
                if (decoder != null && current.rendered.get() > 0 && now - current.lastFeedbackMs >= STREAM_FEEDBACK_INTERVAL_MS) {
                    current.lastFeedbackMs = now
                    val stats = _streamStats.value
                    val fb = StreamFeedback(
                        rttMs = stats.rttMs.toInt().coerceIn(0, 0xFFFF),
                        lossPermille = lossPermille,
                        fps = stats.fps.coerceIn(0, 0xFFFF),
                        jitterMs = 0,
                        rxKbps = rxKbps
                    )
                    feedbackFrame = ControlFrame(
                        ControlType.STREAM_FEEDBACK,
                        layoutRev = startup.rev,
                        seq = seqCounter.incrementAndGet(),
                        payload = fb.encode()
                    )
                }
                action
            }
            if (request != null) {
                Log.i(TAG, "Priming UDP and requesting IDR rev=${request.rev} resize=${request.resize}")
                prime(current)
                request.controls(seqCounter::incrementAndGet).forEach { writeControlNow(current, it) }
            }
            feedbackFrame?.let { writeControlNow(current, it) }
            if (link !== current) return
            pruneStaleRttAndFps()
            delay(HEARTBEAT_INTERVAL_MS)
        }
    }

    /** Drop unanswered pings (RTT unknown) and zero FPS when the host stops delivering frames. */
    private fun pruneStaleRttAndFps() {
        val now = System.nanoTime()
        val cutoff = now - RTT_STALE_AFTER_NS
        var dropped = false
        for ((seq, sentAt) in inflightPings) {
            if (sentAt < cutoff && inflightPings.remove(seq) != null) dropped = true
        }
        // Control channel silent past the heartbeat budget -> latency is unknown, not stale.
        val lastInbound = lastInboundAtNs.get()
        val silent = lastInbound != 0L && now - lastInbound > RTT_STALE_AFTER_NS
        if ((dropped && inflightPings.isEmpty() || silent) && _streamStats.value.rttMs != 0f) {
            _streamStats.update { it.copy(rttMs = 0f) }
        }

        synchronized(this) {
            val start = frameWindowStartNs.get()
            if (start != 0L && now - start > FPS_IDLE_AFTER_NS) {
                framesInWindow.set(0)
                frameWindowStartNs.set(now)
                if (_streamStats.value.fps != 0) _streamStats.update { it.copy(fps = 0) }
            }
        }
    }

    /** Capture clock drives 20 ms PCM16 frames; each fits in one AUDIO_UP datagram. */
    private fun audioPump(rec: AudioRecord, current: Link, uplink: MicUplink) {
        val frame = PcmFrameAccumulator(KiriAudio.FRAME_BYTES / KiriAudio.BYTES_PER_SAMPLE)
        val maxPartialAgeNs = 2L * KiriAudio.FRAME_MS * 1_000_000L
        var error = "Microphone capture stopped. Tap Mic to retry."
        while (scope.isActive && audioRecord === rec && link === current) {
            val read = try {
                rec.read(frame.samples, frame.filled, frame.remaining, AudioRecord.READ_BLOCKING)
            } catch (_: RuntimeException) { AudioRecord.ERROR }
            if (read <= 0) break
            val nowNs = System.nanoTime()
            // A blocking read can outlive the partial frame. Keep only the new samples.
            if (frame.isStale(nowNs, maxPartialAgeNs)) {
                frame.samples.copyInto(frame.samples, 0, frame.filled, frame.filled + read)
                frame.reset()
            }
            if (!frame.advance(read, nowNs)) continue
            val payload = frame.encode()
            if (payload == null) {
                error = "No microphone signal. Check Android mic access, then tap Mic to retry."
                break
            }
            // Closing the per-capture socket invalidates sends without waiting on the control writer.
            if (audioRecord !== rec || link !== current) return
            if (!uplink.send(payload, nowNs / 1_000L)) {
                error = "Could not send microphone audio. Tap Mic to retry."
                break
            }
            frame.reset()
        }
        synchronized(this) { if (audioRecord === rec && link === current) stopMicCapture(error) }
    }

    /**
     * End the session: the single teardown path for accidental loss, an explicit cancel, a
     * superseding [connect], and service shutdown.
     *
     * Contract:
     * - Idempotent and safe to call from any thread; bumps the attempt id first, so a connect still
     *   in flight cannot finish afterwards and no retry can revive this link.
     * - Mutes the microphone and closes the uplink socket before the media/control sockets go away,
     *   so no captured audio can outlive the session it belonged to.
     * - Publishes a fresh disconnected [SessionTelemetry] (keeping the last host for the retry UI).
     */
    @Synchronized
    fun disconnect() {
        attempt++
        runCatching { pendingSocket?.close() }
        pendingSocket = null
        val previous = link
        disableSystemAudio()
        link = null
        stopMicCapture()
        startup.disconnect()
        windowResponseGate.reset()
        bindDecoder()
        previous?.udp?.close()
        runCatching { previous?.tcp?.close() }
        inflightPings.clear()
        framesInWindow.set(0)
        frameWindowStartNs.set(0L)
        lastInboundAtNs.set(0)
        _windowSnapshot.value = null
        _streamStats.value = StreamStats()
        _telemetry.value = SessionTelemetry(activeLayoutRev = startup.rev, hostAddress = telemetry.value.hostAddress)
    }

    override fun onDestroy() {
        disconnect()
        scope.cancel()
        opusExecutor.shutdownNow()
        videoThread.quitSafely()
        super.onDestroy()
    }

    private fun startForegroundNotification() {
        val channelId = "kiri_session"
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(
            NotificationChannel(channelId, "Folio Active Mac Session", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = Notification.Builder(this, channelId)
            .setContentTitle("Folio")
            .setContentText("Mac session service running")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .build()
        startForeground(1001, notif)
    }

    private companion object {
        const val TAG = "FolioSession"
        const val MIC_SILENCED = "Android silenced the microphone. Check mic access or close other recording apps, then tap Mic to retry."
        const val HEARTBEAT_INTERVAL_MS = 200L // matches host 500ms watchdog budget
        const val FPS_IDLE_AFTER_NS = 1_500_000_000L
        const val MAX_CLIPBOARD_BYTES = 65_536
        const val MAX_OPUS_PENDING = 8
        const val STREAM_FEEDBACK_INTERVAL_MS = 300L
    }
}