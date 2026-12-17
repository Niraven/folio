package dev.kiri.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log

/**
 * Real [AudioTrack] output for `AUDIO_DOWN`: raw PCM16 little-endian mono 48 kHz, stream mode,
 * `PERFORMANCE_MODE_LOW_LATENCY`, buffer sized to the device minimum so queued latency stays in
 * the same range as the video path.
 *
 * All blocking writes happen on the [PcmPlayback] writer thread; [discardBuffered] can arrive from
 * the UI thread during a mute, which `AudioTrack.pause()`/`flush()` tolerate.
 */
internal class AudioTrackPcmSink private constructor(
    private val track: AudioTrack,
    val bufferBytes: Int
) : PcmSink {

    @Volatile
    private var playing = false

    override fun write(bytes: ByteArray, offset: Int, count: Int): Int {
        if (!playing) {
            try {
                track.play()
                playing = true
            } catch (e: IllegalStateException) {
                Log.w(TAG, "AudioTrack.play() failed", e)
                return -1
            }
        }
        return awaitMinBufferThenWrite(bytes, offset, count)
    }

    private fun awaitMinBufferThenWrite(bytes: ByteArray, offset: Int, count: Int): Int =
        try {
            // WRITE_BLOCKING paces the producer at playback speed: the ring buffer stays shallow
            // and the writer thread parks instead of spinning.
            track.write(bytes, offset, count, AudioTrack.WRITE_BLOCKING)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "AudioTrack.write() failed", e)
            -1
        }

    override fun discardBuffered() {
        try {
            if (playing) {
                track.pause()
                playing = false
            }
            track.flush()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "AudioTrack flush failed", e)
        }
    }

    override fun close() {
        playing = false
        try {
            track.stop()
        } catch (_: IllegalStateException) {
            // Already stopped or never started.
        }
        track.release()
    }

    val state: Int get() = track.state

    val sampleRate: Int get() = track.sampleRate

    companion object {
        private const val TAG = "KiriAudioOut"

        /**
         * Opens a low-latency sink for the `AUDIO_DOWN` format, or null when the device refuses an
         * `AudioTrack` (no output route, codec busy, or an unsupported buffer size).
         */
        fun create(
            sampleRate: Int = PcmDownlinkFormat.SAMPLE_RATE,
            channelMask: Int = AudioFormat.CHANNEL_OUT_MONO,
            audioAttributes: AudioAttributes = defaultAudioAttributes()
        ): AudioTrackPcmSink? {
            val minBufferBytes = AudioTrack.getMinBufferSize(
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBufferBytes <= 0) {
                Log.w(TAG, "No AudioTrack output for ${sampleRate}Hz mono PCM16 (min=$minBufferBytes)")
                return null
            }
            // Never ask for less than one wire packet, never let the HAL pick a huge buffer.
            val packetBytes = PcmDownlinkFormat.MAX_PACKET_BYTES
            val bufferBytes = maxOf(minBufferBytes, packetBytes)

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()

            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(audioAttributes)
                    .setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufferBytes)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "AudioTrack build failed", e)
                return null
            }

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "AudioTrack uninitialized (state=${track.state})")
                track.release()
                return null
            }
            return AudioTrackPcmSink(track, bufferBytes)
        }

        private fun defaultAudioAttributes(): AudioAttributes =
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
    }
}

/**
 * Host audio player wired to `KiriSessionService.onAudioDownFrame`:
 * `session.onAudioDownFrame = { payload, ts -> playback?.submit(payload, ts) }`.
 *
 * Returns null when the device cannot open a low-latency `AudioTrack`; callers then leave the hook
 * unset instead of failing the session.
 */
internal fun openPcmPlayback(
    capacityPackets: Int = PcmPlayback.DEFAULT_CAPACITY_PACKETS,
    audioAttributes: AudioAttributes? = null
): PcmPlayback? {
    val sink = if (audioAttributes == null) {
        AudioTrackPcmSink.create()
    } else {
        AudioTrackPcmSink.create(audioAttributes = audioAttributes)
    } ?: return null
    return PcmPlayback(
        sink = sink,
        capacityPackets = capacityPackets,
        onWriterThreadStart = {
            // Same priority class as the decoder thread: never starve under video load.
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        }
    )
}