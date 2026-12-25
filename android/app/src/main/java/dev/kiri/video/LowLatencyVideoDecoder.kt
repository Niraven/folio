package dev.kiri.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.util.Log
import android.view.Surface
import dev.kiri.protocol.VideoFrame
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One surface lifetime. The UDP reader never waits for a codec buffer. MediaCodec callbacks
 * keep draining even if ScreenCaptureKit sends just one IDR and the desktop stays still.
 */
internal class LowLatencyVideoDecoder(
    private val handler: Handler,
    private val surface: Surface,
    private val viewport: VideoSize,
    private val targetRev: Int,
    private val targetFps: Int = 60,
    private val onRendered: (Int, VideoSize?) -> Unit,
    private val onFailure: () -> Unit,
    private val onRequestIdr: (() -> Unit)? = null
) {
    private val pending = ArrayBlockingQueue<VideoFrame>(8)
    private val scheduled = AtomicBoolean()
    @Volatile private var closed = false
    @Volatile private var awaitingKeyframe = false

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val fps = targetFps.coerceIn(30, 120).toFloat()
            runCatching { surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) }
        }
    }

    // All codec state belongs to the handler thread. A codec never spans layout revisions.
    private val inputs = ArrayDeque<Int>()
    private var codec: MediaCodec? = null
    private var rev = 0
    private var hevc = false
    private var size: VideoSize? = null
    private var failures = 0

    fun invalidateUntilKeyframe() {
        awaitingKeyframe = true
    }

    fun submit(frame: VideoFrame) {
        if (closed) return
        if (awaitingKeyframe) {
            if (!frame.keyframe) return
            awaitingKeyframe = false
        }
        if (!pending.offer(frame)) {
            if (!frame.keyframe) {
                awaitingKeyframe = true
                onRequestIdr?.invoke()
                return
            }
            pending.clear()
            pending.offer(frame)
        }
        if (scheduled.compareAndSet(false, true)) handler.post {
            scheduled.set(false)
            pump()
        }
    }

    private val callbacks = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(dec: MediaCodec, index: Int) {
            if (closed || dec !== codec) return
            inputs.addLast(index)
            pump()
        }

        override fun onOutputBufferAvailable(dec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (closed || dec !== codec) return
            try {
                val render = surface.isValid && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                dec.releaseOutputBuffer(index, render)
            } catch (e: IllegalStateException) {
                fail(e)
            }
        }

        override fun onOutputFormatChanged(dec: MediaCodec, format: MediaFormat) {
            if (closed || dec !== codec) return
            fun field(key: String) = if (format.containsKey(key)) format.getInteger(key) else null
            size = visibleSize(
                field(MediaFormat.KEY_WIDTH) ?: 0, field(MediaFormat.KEY_HEIGHT) ?: 0,
                field("crop-left"), field("crop-top"), field("crop-right"), field("crop-bottom")
            )
            Log.i(TAG, "Output rev=$rev visible=$size")
        }

        override fun onError(dec: MediaCodec, error: MediaCodec.CodecException) {
            if (!closed && dec === codec) fail(error)
        }
    }

    private fun start(frame: VideoFrame, lowLatency: Boolean) {
        hevc = frame.hevc
        rev = frame.rev
        val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, viewport.width, viewport.height).apply {
            if (lowLatency) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            // Hint peak hardware decoder clock for minimum decode latency while surface locks display pacing at 60 fps.
            setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(frame.bytes.size, viewport.width * viewport.height))
        }
        val dec = MediaCodec.createDecoderByType(mime)
        codec = dec
        dec.setCallback(callbacks, handler)
        dec.configure(format, surface, null, 0)
        dec.setOnFrameRenderedListener({ source, _, _ ->
            if (!closed && source === codec && surface.isValid) {
                failures = 0
                onRendered(rev, size)
            }
        }, handler)
        dec.start()
    }

    private fun pump() {
        try {
            while (!closed && surface.isValid) {
                val frame = pending.peek() ?: return
                if (frame.rev != targetRev) {
                    pending.remove(frame)
                    continue
                }
                if (codec == null || frame.rev != rev || frame.hevc != hevc) {
                    // Swift only prepends Annex-B parameter sets on keyframes.
                    if (!frame.keyframe || failures >= 3) {
                        pending.remove(frame)
                        continue
                    }
                    releaseCodec()
                    try {
                        start(frame, lowLatency = failures == 0)
                    } catch (e: Exception) {
                        releaseCodec()
                        if (failures != 0) throw e
                        Log.w(TAG, "Retrying without low latency", e)
                        start(frame, lowLatency = false)
                    }
                    return
                }
                if (inputs.isEmpty()) return
                // The reader may have replaced a full queue with a fresh keyframe.
                if (pending.peek() !== frame || !pending.remove(frame)) continue
                val dec = checkNotNull(codec)
                val index = inputs.removeFirst()
                val buffer = checkNotNull(dec.getInputBuffer(index))
                buffer.clear()
                check(frame.bytes.size <= buffer.remaining()) { "Access unit exceeds codec input" }
                buffer.put(frame.bytes)
                dec.queueInputBuffer(index, 0, frame.bytes.size, frame.timestampUs, 0)
            }
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun fail(error: Exception) {
        Log.w(TAG, "Decoder failed at rev=$rev", error)
        failures++
        releaseCodec()
        pending.clear()
        if (!closed) onFailure()
    }

    private fun releaseCodec() {
        val old = codec
        codec = null
        inputs.clear()
        size = null
        try { old?.release() } catch (e: IllegalStateException) { Log.w(TAG, "Codec release failed", e) }
    }

    fun release() {
        closed = true
        pending.clear()
        handler.post { releaseCodec() }
    }

    private companion object { const val TAG = "FolioVideo" }
}