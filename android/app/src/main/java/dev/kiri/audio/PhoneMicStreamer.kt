package dev.kiri.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import dev.kiri.protocol.KiriWire
import dev.kiri.protocol.MediaKind
import dev.kiri.protocol.MediaPacket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Phone -> Mac microphone uplink: a real [AudioRecord] capture feeding `MediaKind.AUDIO_UP`
 * datagrams over the session's UDP media channel (port [KiriWire.MEDIA_PORT]).
 *
 * Wire contract (per [MediaPacket], big-endian header exactly as [KiriProtocol] defines it):
 * - `kind`       = [MediaKind.AUDIO_UP] (0x04)
 * - `flags`      = 0 (no audio-specific bits are defined in [dev.kiri.protocol.MediaFlags])
 * - `layoutRev`  = 0 by default; audio sits outside the positional revision lock, matching
 *   `KiriSessionService.sendAudioUplink`. [layoutRev] may be stamped if the host ever wants it.
 * - `frameSeq`   = increments once per captured frame; every slice of one frame shares it
 * - `sliceIdx` / `sliceCount` = MTU slicing identical to video when a frame exceeds
 *   [KiriWire.MAX_UDP_SLICE_PAYLOAD] (1360 B); a default 20 ms frame fits in a single slice
 * - `timestampUs` = monotonic capture time in microseconds (`System.nanoTime() / 1000`, the same
 *   clock the session service uses to prime the UDP path)
 * - `payload`    = raw PCM, **little-endian**, interleaved, mono, signed 16-bit
 *
 * The default 16 kHz / 20 ms / mono PCM16 configuration yields a 640-byte payload 50x per second
 * (~256 kbit/s of UDP payload). Raw PCM is used deliberately: it needs no extra Gradle dependency
 * and any host AVFoundation graph can consume it, whereas AAC/Opus would require a matching host
 * decoder. The encoder seam is [PhoneMicStreamer.emit], which is the only place payload bytes are
 * produced.
 *
 * Usage (microphone permission is requested by the caller/Activity):
 * ```
 * // Preferred: share the session's existing connected media socket so the Mac host keeps a
 * // single UDP peer. KiriSessionService exposes exactly what this needs:
 * val mic = PhoneMicStreamer(socket = service.mediaSocket!!)
 * mic.start(context)          // throws SecurityException if RECORD_AUDIO is not granted
 * mic.setMuted(true)          // e.g. from Activity.onPause()
 * mic.stop() / mic.close()
 *
 * // Convenience: own a socket for MEDIA_PORT (see the caveat on [forHost]).
 * val mic2 = PhoneMicStreamer.forHost(BuildConfig.MAC_IP)
 * ```
 *
 * **Do not run this alongside `KiriSessionService.startMicCapture()`** — both own an
 * [AudioRecord] on the same voice-communication path, and the second opener gets silence or a
 * failure. Pick one uplink owner.
 *
 * **Mute semantics:** a muted streamer keeps capturing (so platform AEC/NS stay converged and
 * unmute is instant) but stops emitting datagrams. A host should therefore treat AUDIO_UP silence
 * as muted rather than as an error.
 */
class PhoneMicStreamer private constructor(
    private val sender: AudioSender,
    private val config: MicConfig,
    private val ownedSocket: DatagramSocket?
) {
    /** Hands one fully encoded [MediaPacket] datagram to the transport. May throw; losses are counted. */
    fun interface AudioSender {
        fun send(datagram: ByteArray)
    }

    /** Stream over a caller-owned socket (the caller keeps ownership; [close] will not close it). */
    constructor(sender: AudioSender, config: MicConfig = MicConfig()) : this(sender, config, null)

    /** Send to [socket]'s connected peer. The caller keeps ownership of [socket]. */
    constructor(socket: DatagramSocket, config: MicConfig = MicConfig()) : this(
        AudioSender { datagram -> socket.send(DatagramPacket(datagram, datagram.size)) },
        config,
        null
    )

    private val frameSeq = AtomicInteger(0)
    private val framesSent = AtomicLong(0)
    private val bytesSent = AtomicLong(0)
    private val sendFailures = AtomicLong(0)
    private val readFailures = AtomicLong(0)
    private val reopenCount = AtomicInteger(0)

    private val _telemetry = MutableStateFlow(MicTelemetry())
    val telemetry: StateFlow<MicTelemetry> = _telemetry.asStateFlow()

    /**
     * Layout revision stamped into outgoing AUDIO_UP packets. Defaults to 0 — audio is not part of
     * the positional revision lock, mirroring `KiriSessionService.sendAudioUplink`.
     */
    @Volatile
    var layoutRev: Int = 0

    /** Bytes in one captured frame (PCM16 mono => 2 bytes per sample). */
    private val frameBytes: Int

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var muted: Boolean = false

    @Volatile
    private var levelDbfs: Float = SILENCE_DBFS

    // Guards AudioRecord/effects lifecycle so the capture thread can reopen the device on its own.
    private val audioLock = Any()
    private var record: AudioRecord? = null
    private var effects: List<AudioEffect> = emptyList()
    private var captureThread: Thread? = null

    init {
        require(config.frameDurationMs in 5..200) { "frameDurationMs must be within 5..200 ms" }
        require(config.sampleRateHz in 8_000..48_000) { "sampleRateHz must be within 8000..48000" }
        frameBytes = maxOf(BYTES_PER_SAMPLE, (config.sampleRateHz * config.frameDurationMs / 1000) * BYTES_PER_SAMPLE)
    }

    val isStreaming: Boolean get() = running
    val isMuted: Boolean get() = muted

    /**
     * Opens the microphone and starts streaming.
     *
     * Pass [context] to fail fast with a clear [SecurityException] when RECORD_AUDIO is missing
     * (request it from the Activity first — this class never prompts). Calling [start] while
     * already streaming is a no-op.
     */
    @Synchronized
    fun start(context: Context? = null) {
        if (running) return
        if (context != null && !hasRecordPermission(context)) {
            throw SecurityException(
                "RECORD_AUDIO is not granted; request it from the Activity before starting PhoneMicStreamer"
            )
        }
        val rec: AudioRecord
        val fx: List<AudioEffect>
        synchronized(audioLock) {
            rec = openRecord()
            fx = attachEffects(rec)
            try {
                rec.startRecording()
            } catch (t: Throwable) {
                releaseCapture(rec, fx)
                throw t
            }
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                releaseCapture(rec, fx)
                throw IllegalStateException(
                    "AudioRecord refused to enter RECORDING state (source=${config.audioSource}, " +
                        "rate=${config.sampleRateHz}Hz) — the microphone is likely in use or revoked"
                )
            }
            record = rec
            effects = fx
        }
        running = true
        publish()
        val thread = Thread({ captureLoop() }, "kiri-mic-uplink")
        captureThread = thread
        thread.priority = Thread.MAX_PRIORITY
        thread.start()
    }

    /**
     * Stops streaming and releases the microphone. Safe to call from any thread, repeatedly.
     * The streamer stays reusable: a later [start] reopens the device.
     */
    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        val thread = captureThread
        captureThread = null
        // Join outside the audio lock: the capture thread only holds `audioLock` briefly.
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(STOP_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        synchronized(audioLock) { releaseAudioLocked() }
        levelDbfs = SILENCE_DBFS
        publish()
    }

    /** Stop streaming and, if this instance owns a socket created by [forHost], close it too. */
    @Synchronized
    fun close() {
        stop()
        ownedSocket?.let { socket -> runCatching { socket.close() } }
    }

    /** Mute (true) keeps the capture running and stops emitting packets; unmute is instant. */
    fun setMuted(value: Boolean) {
        if (muted == value) return
        muted = value
        publish()
    }

    // ---------------------------------------------------------------- capture

    private fun captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val pcm = ByteArray(frameBytes)
        val scratch = ByteBuffer.allocateDirect(frameBytes).order(ByteOrder.nativeOrder())

        while (running) {
            val rec = record ?: break
            scratch.clear()
            val read = try {
                rec.read(scratch, frameBytes, AudioRecord.READ_BLOCKING)
            } catch (_: Throwable) {
                AudioRecord.ERROR
            }

            if (read == AudioRecord.ERROR_DEAD_OBJECT) {
                // Route change / headset unplug / mic revoked: the handle is dead, reopen it.
                if (!reopenRecord()) break
                continue
            }
            if (read <= 0) {
                readFailures.incrementAndGet()
                if (!running) break
                try {
                    Thread.sleep(TRANSIENT_READ_BACKOFF_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                publish()
                continue
            }

            scratch.position(0)
            scratch.get(pcm, 0, read)
            val timestampUs = System.nanoTime() / 1000L
            levelDbfs = levelDbfsOf(pcm, read)
            if (!muted) emit(pcm, read, timestampUs)
            publish()
        }
    }

    /** Slices one captured frame into MTU-safe AUDIO_UP datagrams and hands them to [sender]. */
    private fun emit(pcm: ByteArray, length: Int, timestampUs: Long) {
        val seq = frameSeq.incrementAndGet()
        val maxPayload = KiriWire.MAX_UDP_SLICE_PAYLOAD
        val sliceCount = if (length <= maxPayload) 1 else (length + maxPayload - 1) / maxPayload
        var sentBytes = 0

        for (i in 0 until sliceCount) {
            val start = i * maxPayload
            val end = minOf(start + maxPayload, length)
            val datagram = MediaPacket(
                kind = MediaKind.AUDIO_UP,
                flags = 0,
                layoutRev = layoutRev,
                frameSeq = seq,
                sliceIdx = i,
                sliceCount = sliceCount,
                timestampUs = timestampUs,
                payload = pcm.copyOfRange(start, end)
            ).encode()
            try {
                sender.send(datagram)
                sentBytes += datagram.size
            } catch (_: Throwable) {
                // UDP is lossy by contract; a send failure must never tear down capture.
                sendFailures.incrementAndGet()
            }
        }

        framesSent.incrementAndGet()
        bytesSent.addAndGet(sentBytes.toLong())
    }

    /** Reopens the capture device after [AudioRecord.ERROR_DEAD_OBJECT]; false means give up. */
    private fun reopenRecord(): Boolean = synchronized(audioLock) {
        if (!running) return false
        releaseAudioLocked()
        return try {
            val rec = openRecord()
            val fx = attachEffects(rec)
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                releaseCapture(rec, fx)
                readFailures.incrementAndGet()
                publish()
                false
            } else {
                record = rec
                effects = fx
                reopenCount.incrementAndGet()
                publish()
                true
            }
        } catch (_: Throwable) {
            readFailures.incrementAndGet()
            publish()
            false
        }
    }

    private fun openRecord(): AudioRecord {
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(config.sampleRateHz)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            config.sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        // Four frames of headroom above whatever the device claims it needs, so the capture
        // thread is never the reason a frame is dropped.
        val bufferBytes = if (minBuffer > 0) maxOf(minBuffer, frameBytes * 4) else frameBytes * 8

        val rec = AudioRecord.Builder()
            .setAudioSource(config.audioSource)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .build()

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            throw IllegalStateException(
                "AudioRecord failed to initialize (source=${config.audioSource}, " +
                    "rate=${config.sampleRateHz}Hz, buffer=${bufferBytes}B)"
            )
        }
        return rec
    }

    /** Attaches platform AEC / noise suppression / AGC when the device offers them. */
    private fun attachEffects(rec: AudioRecord): List<AudioEffect> {
        if (!config.voiceProcessing) return emptyList()
        val session = rec.audioSessionId
        val out = ArrayList<AudioEffect>(3)
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(session)?.let { it.enabled = true; out.add(it) }
            }
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(session)?.let { it.enabled = true; out.add(it) }
            }
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(session)?.let { it.enabled = true; out.add(it) }
            }
        } catch (_: Throwable) {
            // Effects are a quality nicety: an OEM that rejects them must not break the uplink.
        }
        return out
    }

    private fun releaseAudioLocked() {
        val rec = record.also { record = null }
        val fx = effects.also { effects = emptyList() }
        releaseCapture(rec, fx)
    }

    private fun releaseCapture(rec: AudioRecord?, fx: List<AudioEffect>) {
        fx.forEach { runCatching { it.release() } }
        if (rec == null) return
        runCatching { rec.stop() }
        runCatching { rec.release() }
    }

    private fun publish() {
        _telemetry.value = MicTelemetry(
            streaming = running,
            muted = muted,
            framesSent = framesSent.get(),
            bytesSent = bytesSent.get(),
            sendFailures = sendFailures.get(),
            readFailures = readFailures.get(),
            deviceReopens = reopenCount.get(),
            levelDbfs = levelDbfs
        )
    }

    companion object {
        /** Reported level when the microphone is silent. */
        const val SILENCE_DBFS: Float = -90f

        private const val BYTES_PER_SAMPLE = 2 // PCM 16-bit mono
        private const val STOP_JOIN_TIMEOUT_MS = 400L
        private const val TRANSIENT_READ_BACKOFF_MS = 5L

        /** True when RECORD_AUDIO is already granted; this class never prompts for it. */
        fun hasRecordPermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        /**
         * Stream over a caller-owned media socket.
         *
         * Strongly preferred over [forHost]: the Mac host tracks one UDP peer per client, so a
         * second source socket replaces the video path.
         */
        fun forSocket(socket: DatagramSocket, config: MicConfig = MicConfig()): PhoneMicStreamer =
            PhoneMicStreamer(socket, config)

        /**
         * Stream over whatever media socket the session owns *right now*.
         *
         * Prefer this over [forSocket] when the session can reconnect: the provider is consulted
         * per datagram, so the streamer keeps working across `KiriSessionService.connect` swapping
         * its UDP socket (frames captured while no socket exists are counted as send failures and
         * dropped, never buffered).
         *
         * ```
         * val mic = PhoneMicStreamer.forSocketProvider { service.mediaSocket }
         * ```
         */
        fun forSocketProvider(
            provider: () -> DatagramSocket?,
            config: MicConfig = MicConfig()
        ): PhoneMicStreamer = PhoneMicStreamer(
            AudioSender { datagram ->
                val socket = provider() ?: throw IllegalStateException("no live media socket")
                socket.send(DatagramPacket(datagram, datagram.size))
            },
            config
        )

        /**
         * Convenience: allocate a dedicated socket connected to `host`:[port] for the uplink.
         *
         * Caveat: `TransportServer.acceptUdp` keeps a single `activeUdpConn` and cancels the
         * previous one, so a separate audio socket displaces the session's video datagrams until
         * the host re-accepts. Use this only when no session media socket is available, and expect
         * the video path to follow the newest socket. Throws if [host] cannot be resolved/routed.
         */
        fun forHost(
            host: String,
            port: Int = KiriWire.MEDIA_PORT,
            config: MicConfig = MicConfig()
        ): PhoneMicStreamer {
            val socket = DatagramSocket()
            try {
                socket.connect(InetSocketAddress(host, port))
            } catch (t: Throwable) {
                runCatching { socket.close() }
                throw t
            }
            return PhoneMicStreamer(
                AudioSender { datagram -> socket.send(DatagramPacket(datagram, datagram.size)) },
                config,
                socket
            )
        }

        /** RMS of a little-endian PCM16 buffer expressed in dBFS, clamped to [SILENCE_DBFS]. */
        private fun levelDbfsOf(pcm: ByteArray, length: Int): Float {
            val samples = length / 2
            if (samples <= 0) return SILENCE_DBFS
            var sumSquares = 0.0
            var i = 0
            while (i + 1 < length) {
                val bits = (pcm[i].toInt() and 0xFF) or ((pcm[i + 1].toInt() and 0xFF) shl 8)
                val normalized = bits.toShort() / 32768.0
                sumSquares += normalized * normalized
                i += 2
            }
            val rms = sqrt(sumSquares / samples)
            if (rms <= 1e-7) return SILENCE_DBFS
            return (20.0 * log10(rms)).toFloat().coerceAtLeast(SILENCE_DBFS)
        }
    }
}

/**
 * Live microphone uplink state, shaped like [dev.kiri.session.SessionTelemetry] so a UI can render
 * it the same way.
 */
data class MicTelemetry(
    val streaming: Boolean = false,
    val muted: Boolean = false,
    val framesSent: Long = 0L,
    val bytesSent: Long = 0L,
    val sendFailures: Long = 0L,
    val readFailures: Long = 0L,
    val deviceReopens: Int = 0,
    /** RMS level of the most recent frame, in dBFS ([-90, 0]). */
    val levelDbfs: Float = PhoneMicStreamer.SILENCE_DBFS
)

/**
 * Capture configuration for [PhoneMicStreamer].
 *
 * @param sampleRateHz PCM sample rate; 16 kHz mono is enough for speech and well inside Wi-Fi MTU.
 * @param frameDurationMs one datagram per frame; 20 ms keeps latency low without flooding UDP.
 * @param audioSource [MediaRecorder.AudioSource]; VOICE_COMMUNICATION enables the platform's
 *   echo-cancelled voice path, MIC is the raw microphone.
 * @param voiceProcessing additionally attach AEC / noise suppression / AGC when supported.
 */
data class MicConfig(
    val sampleRateHz: Int = 16_000,
    val frameDurationMs: Int = 20,
    val audioSource: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
    val voiceProcessing: Boolean = true
)