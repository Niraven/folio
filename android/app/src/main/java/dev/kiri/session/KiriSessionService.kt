package dev.kiri.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import android.view.Surface
import dev.kiri.audio.PcmFrameAccumulator
import dev.kiri.audio.MicUplink
import dev.kiri.audio.PcmPlayback
import dev.kiri.audio.openPcmPlayback
import dev.kiri.protocol.*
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    val frontmostAppName: String = ""
)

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
        @Volatile var framesStarted = 0L
        val assembled = AtomicLong()
        val rendered = AtomicLong()
        val recovery = VideoRecoveryCounter()
        @Volatile var lost = 0
        var lastReportMs = 0L
    }

    private var attempt = 0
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
    private var audioThread: Thread? = null

    private var playback: PcmPlayback? = null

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
            synchronized(this@KiriSessionService) {
                if (link === current && playback === player && startup.rev == rev && audioLayoutReady(telemetry.value)) {
                    writeControlNow(current, systemAudioControl(true, rev, seqCounter.incrementAndGet()))
                }
            }
        }
        return true
    }

    @Synchronized
    private fun disableSystemAudio(revision: Int = startup.rev) {
        val player = playback ?: return
        playback = null
        player.mute()
        player.stop()
        _telemetry.update { it.copy(audioPlaying = false) }
        sendControl(systemAudioControl(false, revision, seqCounter.incrementAndGet()))
    }

    /**
     * Every decoded inbound TCP control frame (after the service's own handling). Wire it to
     * `WindowSwitcherController.onControlFrame` to route `WINDOW_LIST_RESP` replies, etc.
     */
    @Volatile var onControlFrame: ((ControlFrame) -> Unit)? = null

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
    fun connect(host: String) {
        disconnect()
        val id = attempt
        _telemetry.update { it.copy(connecting = true, hostAddress = host) }
        scope.launch {
            var socket: Socket? = null
            var media: DatagramSocket? = null
            try {
                val tcp = Socket().also { socket = it }
                tcp.tcpNoDelay = true
                // A black-holed link never reports EOF. Use the normal teardown/retry path.
                tcp.soTimeout = 3_000
                tcp.connect(InetSocketAddress(host, KiriWire.CONTROL_PORT), 3_000)
                val udp = DatagramSocket().also { media = it }
                // An IDR can arrive as hundreds of back-to-back 1360-byte slices.
                udp.receiveBufferSize = 4 * 1024 * 1024
                udp.connect(tcp.inetAddress, KiriWire.MEDIA_PORT)
                Log.i(TAG, "UDP SO_RCVBUF=" + udp.receiveBufferSize)
                val current = Link(tcp, udp)
                synchronized(this@KiriSessionService) {
                    if (id != attempt) return@launch
                    link = current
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
        _telemetry.update { it.copy(decodedLayoutRev = 0, renderedFrames = 0, visibleSize = null, videoStalled = false) }
        val current = link ?: return
        current.rendered.set(0)
        val surface = target?.takeIf { it.isValid } ?: return
        val req = startup.viewport ?: return
        lateinit var next: LowLatencyVideoDecoder
        next = LowLatencyVideoDecoder(videoHandler, surface, VideoSize(req.widthPx, req.heightPx), startup.rev,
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

    /**
     * Start microphone uplink as `AUDIO_UP` packets to the companion audio port.
     * Returns false when there is no live session, no mic hardware, or RECORD_AUDIO is not granted.
     * Callers own the runtime permission request; this never prompts.
     */
    @Synchronized
    fun startMicCapture(): Boolean {
        if (_telemetry.value.micTransmitting) return true
        val current = link ?: return false
        disableSystemAudio()
        val minBuf = AudioRecord.getMinBufferSize(
            KiriAudio.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return false
        val bufferBytes = maxOf(minBuf, KiriAudio.FRAME_BYTES * 8)

        val rec = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(KiriAudio.SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .build()
            } else {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    KiriAudio.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
            }
        } catch (_: Throwable) {
            return false
        }

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            try { rec.release() } catch (_: Throwable) {}
            return false
        }
        try {
            rec.startRecording()
        } catch (_: Throwable) {
            try { rec.release() } catch (_: Throwable) {}
            return false
        }

        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            runCatching { rec.release() }
            return false
        }

        val uplink = try {
            MicUplink(current.tcp.inetAddress, audioSeq)
        } catch (_: IOException) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
            return false
        }
        micUplink = uplink
        audioRecord = rec
        _telemetry.update { it.copy(micTransmitting = true) }
        val worker = Thread({ audioPump(rec, current, uplink) }, "kiri-mic-uplink").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }
        audioThread = worker
        worker.start()
        return true
    }

    /** Stop and release the microphone uplink. Idempotent. */
    @Synchronized
    fun stopMicCapture() {
        val rec = audioRecord
        audioRecord = null
        micUplink?.close()
        micUplink = null
        audioThread = null
        if (rec != null) {
            try { rec.stop() } catch (_: Throwable) {}
            try { rec.release() } catch (_: Throwable) {}
        }
        _telemetry.update { it.copy(micTransmitting = false) }
    }

    fun onAppBackgrounded() {
        // PRD rule: always mute microphone and release all held keys on backgrounding
        stopMicCapture()
        setSystemAudio(false)
        releaseAllInput()
    }

    fun sendControlFrame(frame: ControlFrame) = sendControl(frame)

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
        } else if (frame.type == ControlType.WINDOW_LIST_REQ || frame.type == ControlType.BRING_WINDOW) {
            val wireSeq = seqCounter.incrementAndGet()
            windowResponseGate.requested(wireSeq, frame.seq)
            _windowSnapshot.value = null
            frame.copy(seq = wireSeq)
        } else frame
        scope.launch(writer) {
            val live = telemetry.value
            if (input && (epoch != current.inputEpoch || !audioLayoutReady(live) || frame.layoutRev != live.activeLayoutRev)) return@launch
            writeControlNow(current, outgoing)
        }
    }

    private fun writeControlNow(current: Link, frame: ControlFrame) {
        if (link !== current) return
        try {
            // Heartbeats bypass the writer backlog, never interleave bytes within a frame.
            synchronized(current.out) {
                if (link !== current) return
                current.out.write(frame.encode())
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
            ControlType.HEARTBEAT_PONG -> onHeartbeatPong(frame.seq)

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

            else -> Unit
        }

        // Outward seam: UI controllers (window switcher) consume replies they asked for.
        onControlFrame?.invoke(forwarded)
    }

    private fun onHeartbeatPong(seq: Int) {
        val sentAtNs = inflightPings.remove(seq) ?: return
        val sampleMs = (System.nanoTime() - sentAtNs) / 1_000_000f
        if (sampleMs < 0f || sampleMs > 5_000f) return
        _telemetry.update {
            val smoothed = if (it.rttMs <= 0f) sampleMs else it.rttMs * 0.8f + sampleMs * 0.2f
            it.copy(rttMs = smoothed.coerceAtLeast(0.1f))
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
                synchronized(this) {
                    if (link === current && acceptsSystemAudio(telemetry.value, pkt)) playback?.submit(pkt)
                }
                continue
            }
            if (pkt.kind != MediaKind.VIDEO_SLICE && pkt.kind != MediaKind.VIDEO_FEC_PARITY) continue
            current.packets.incrementAndGet()
            val frame = assembler.accept(pkt)
            current.framesStarted = assembler.framesStarted
            current.lost = assembler.lost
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
            _telemetry.update { it.copy(fps = fps) }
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

    private suspend fun videoMaintenanceLoop(current: Link) {
        while (scope.isActive && link === current) {
            val now = System.nanoTime() / 1_000_000
            val request = synchronized(this) {
                if (link !== current) return
                // A Surface can become valid again without a new attach callback.
                if (decoder != null && target?.isValid != true) bindDecoder()
                if (decoder == null && target?.isValid == true && startup.viewport != null) bindDecoder()
                if (decoder != null && startup.shouldRecreate(now)) bindDecoder()
                val action = if (decoder != null) startup.poll(now, current.framesStarted) else null
                if (action != null || now - current.lastReportMs >= 1000) {
                    current.lastReportMs = now
                    _telemetry.update {
                        current.recovery.publish(it).copy(videoPackets = current.packets.get(), assembledFrames = current.assembled.get(),
                            lostFrames = current.lost, renderedFrames = current.rendered.get(),
                            videoStalled = it.videoStalled || startup.exhausted)
                    }
                    val state = telemetry.value
                    Log.d(TAG, "packets=${state.videoPackets} assembled=${state.assembledFrames} " +
                        "lost=${state.lostFrames} fec=${state.fecRecoveredFrames} rendered=${state.renderedFrames}")
                }
                action
            }
            if (request != null) {
                Log.i(TAG, "Priming UDP and requesting IDR rev=${request.rev} resize=${request.resize}")
                prime(current)
                request.controls(seqCounter::incrementAndGet).forEach { writeControlNow(current, it) }
            }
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
        if ((dropped && inflightPings.isEmpty() || silent) && _telemetry.value.rttMs != 0f) {
            _telemetry.update { it.copy(rttMs = 0f) }
        }

        val start = frameWindowStartNs.get()
        if (start != 0L && now - start > FPS_IDLE_AFTER_NS) {
            framesInWindow.set(0)
            frameWindowStartNs.set(now)
            if (_telemetry.value.fps != 0) _telemetry.update { it.copy(fps = 0) }
        }
    }

    /** Capture pump: one 20ms PCM16 frame per datagram-sized AUDIO_UP media packet. */
    private fun audioPump(rec: AudioRecord, current: Link, uplink: MicUplink) {
        val frame = PcmFrameAccumulator(KiriAudio.FRAME_BYTES)
        val maxPartialAgeNs = 2L * KiriAudio.FRAME_MS * 1_000_000L
        while (scope.isActive && audioRecord === rec && link === current) {
            val read = try { rec.read(frame.buffer, frame.filled, frame.remaining) } catch (_: Throwable) { -1 }
            if (read < 0) break
            val nowNs = System.nanoTime()
            // A blocking read can outlive the partial frame. Keep only the new samples.
            if (frame.isStale(nowNs, maxPartialAgeNs)) {
                if (read > 0) frame.buffer.copyInto(frame.buffer, 0, frame.filled, frame.filled + read)
                frame.reset()
            }
            if (read == 0 || !frame.advance(read, nowNs)) continue
            val sent = synchronized(this) {
                audioRecord === rec && link === current &&
                    uplink.send(frame.buffer, nowNs / 1_000L)
            }
            if (!sent) break
            frame.reset()
        }
        synchronized(this) { if (audioRecord === rec) stopMicCapture() }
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
        _telemetry.value = SessionTelemetry(activeLayoutRev = startup.rev, hostAddress = telemetry.value.hostAddress)
    }

    override fun onDestroy() {
        disconnect()
        scope.cancel()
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
        const val HEARTBEAT_INTERVAL_MS = 200L // matches host 500ms watchdog budget
        const val FPS_IDLE_AFTER_NS = 1_500_000_000L
    }
}