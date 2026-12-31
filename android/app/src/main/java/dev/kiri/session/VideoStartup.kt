package dev.kiri.session

import dev.kiri.protocol.ControlFrame
import dev.kiri.protocol.ControlType
import dev.kiri.protocol.ResizeRequest

internal data class VideoRequest(val rev: Int, val resize: ResizeRequest?) {
    fun controls(nextSeq: () -> Int) = buildList {
        if (resize != null) {
            add(ControlFrame(ControlType.RELEASE_ALL_INPUT, layoutRev = rev, seq = nextSeq()))
            add(ControlFrame(ControlType.RESIZE_DISPLAY, layoutRev = rev, seq = nextSeq(), payload = resize.encode()))
        }
        add(ControlFrame(ControlType.REQUEST_IDR, layoutRev = rev, seq = nextSeq()))
    }
}

/** Serialized by the service. Only a rendered frame satisfies a pending request. */
internal class VideoStartup {
    var viewport: ResizeRequest? = null
        private set
    @Volatile var rev = 0
        private set
    private var connected = false
    private var resizePending = false
    private var attempts = 0
    private var dueMs = 0L
    private var renderedAtFrame: Long? = null
    private var recreateAfterMs: Long? = null
    var exhausted = false
        private set

    fun measure(request: ResizeRequest): Boolean {
        // Posture drives local controls, not the host's capture geometry.
        if (viewport?.copy(posture = request.posture) == request) return false
        viewport = request
        rev++
        resizePending = true
        restart()
        return true
    }

    fun connect() {
        connected = true
        retry()
    }

    fun retry() {
        resizePending = true
        restart()
    }

    fun disconnect() { connected = false }

    fun restart() {
        attempts = 0
        dueMs = 0
        exhausted = false
        renderedAtFrame = null
        recreateAfterMs = null
    }

    fun failed(nowMs: Long) {
        recreateAfterMs = nowMs + 1000
    }

    // Recreate only after the retry budget has elapsed, or on an actual codec error.
    // Callers must invoke retry() before recreating the codec so the next poll re-sends
    // RESIZE_DISPLAY alongside REQUEST_IDR instead of looping with resize=null.
    fun shouldRecreate(nowMs: Long): Boolean = connected && viewport != null &&
        (recreateAfterMs?.let { nowMs >= it } == true || (exhausted && nowMs >= dueMs))

    fun rendered(renderedRev: Int, framesStarted: Long) {
        if (resizePending || renderedRev != rev) return
        restart()
        renderedAtFrame = framesStarted
    }

    fun poll(nowMs: Long, framesStarted: Long): VideoRequest? {
        if (!connected || viewport == null) return null
        // An idle ScreenCaptureKit display may legitimately send one frame and then go silent.
        renderedAtFrame?.let {
            if (it == framesStarted) return null
            renderedAtFrame = null
            dueMs = nowMs + 1000
            attempts = 1
        }
        if (nowMs < dueMs) return null
        if (attempts >= 4) {
            if (!exhausted) {
                exhausted = true
                dueMs = nowMs + 5_000L
            }
            return null
        }
        dueMs = nowMs + (500L shl attempts)
        attempts++
        val request = VideoRequest(rev, viewport.takeIf { resizePending })
        resizePending = false
        return request
    }
}