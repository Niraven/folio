package dev.kiri.session

import dev.kiri.protocol.*
import org.junit.Assert.*
import org.junit.Test

class VideoStartupTest {
    private val fold = ResizeRequest(2448, 1704, 250, 120, FoldPosture.UNFOLDED)
    private val startup = VideoStartup()

    @Test fun postureOnlyChangeDoesNotRestartCapture() {
        startup.measure(fold)
        startup.connect()
        val first = startup.poll(0, 0)!!
        startup.rendered(first.rev, 1)
        assertFalse(startup.measure(fold.copy(posture = FoldPosture.FLEX_LAPTOP)))
        assertEquals(first.rev, startup.rev)
        assertNull(startup.poll(1000, 1))
    }

    @Test fun connectReplaysOnlyLatestMeasuredViewportBeforeIdr() {
        startup.measure(fold.copy(widthPx = 1840, heightPx = 1684))
        startup.measure(fold)
        assertNull(startup.poll(0, 0))
        startup.connect()
        val first = startup.poll(5, 0)!!
        assertEquals(fold, first.resize)
        assertEquals(listOf(ControlType.RELEASE_ALL_INPUT, ControlType.RESIZE_DISPLAY, ControlType.REQUEST_IDR),
            first.controls { 42 }.map { it.type })
        assertArrayEquals(byteArrayOf(9, -112, 6, -88, 0, -6, 120, 1, 0), first.controls { 42 }[1].payload)
        assertFalse(startup.measure(fold))
        assertNull(startup.poll(6, 0))
        startup.connect()
        assertEquals(fold, startup.poll(7, 0)!!.resize)
    }

    @Test fun noOutputRetriesAreBoundedEvenWithIncomingPacketsAndCanBeRearmed() {
        startup.connect()
        assertNull(startup.poll(0, 0))
        startup.measure(fold)
        val attempts = (0L..60_000L step 200).mapNotNull { startup.poll(it, it) }
        assertEquals(4, attempts.size)
        assertTrue(attempts.drop(1).all { it.resize == null })
        assertTrue(startup.exhausted)
        startup.retry()
        assertEquals(fold, startup.poll(61_000, 0)!!.resize)
    }

    @Test fun lateRenderCannotUnlockNewLayoutAndReattachDoesNotResizeAgain() {
        startup.measure(fold)
        startup.connect()
        val old = startup.poll(0, 0)!!
        startup.measure(fold.copy(heightPx = 800))
        val current = startup.poll(5, 0)!!
        startup.rendered(old.rev, 1)
        assertNotNull(startup.poll(1005, 1))
        startup.rendered(current.rev, 2)
        assertNull(startup.poll(5000, 2))
        startup.restart()
        assertNull(startup.poll(5001, 2)!!.resize)
        startup.disconnect()
        assertNull(startup.poll(9000, 3))
    }

    @Test fun renderedStaticDesktopStaysQuietAndNewUndecodableTrafficRecovers() {
        startup.measure(fold)
        startup.connect()
        startup.poll(0, 0)
        startup.rendered(startup.rev, 10)
        assertNull(startup.poll(60_000, 10))
        assertNull(startup.poll(60_200, 11))
        assertNotNull(startup.poll(62_000, 100))
        startup.rendered(startup.rev, 100)
        assertNull(startup.poll(90_000, 100))
    }

    @Test fun exhaustedStartupRecreatesAndRearmsWithoutUserAction() {
        startup.measure(fold)
        startup.connect()
        for (time in 0L..16_000L step 200) startup.poll(time, 0)
        assertTrue(startup.exhausted)
        assertTrue(startup.shouldRecreate(16_000))
        startup.retry()
        startup.restart() // mirrors bindDecoder()
        assertFalse(startup.shouldRecreate(16_000))
        val recovered = startup.poll(16_000, 0)!!
        assertEquals(fold, recovered.resize)
        assertEquals(
            listOf(ControlType.RELEASE_ALL_INPUT, ControlType.RESIZE_DISPLAY, ControlType.REQUEST_IDR),
            recovered.controls { 1 }.map { it.type }
        )
    }

    @Test fun codecFailureRecreateRearmsResizeOnNextPoll() {
        startup.measure(fold)
        startup.connect()
        startup.poll(0, 0)
        startup.rendered(startup.rev, 1)
        startup.failed(100)
        assertTrue(startup.shouldRecreate(1100))
        startup.retry()
        startup.restart() // mirrors bindDecoder()
        assertFalse(startup.shouldRecreate(1100))
        val recovered = startup.poll(1100, 1)!!
        assertEquals(fold, recovered.resize)
        assertEquals(
            listOf(ControlType.RELEASE_ALL_INPUT, ControlType.RESIZE_DISPLAY, ControlType.REQUEST_IDR),
            recovered.controls { 1 }.map { it.type }
        )
    }

    @Test fun mirrorChangesRevisionAndIsReplayedOnReconnect() {
        startup.measure(fold)
        startup.connect()
        val first = startup.poll(0, 0)!!
        assertTrue(startup.measure(fold.copy(mirror = true)))
        val mirrored = startup.poll(1, 0)!!
        assertNotEquals(first.rev, mirrored.rev)
        assertEquals(1.toByte(), mirrored.resize!!.encode()[8])
        startup.disconnect()
        startup.connect()
        assertTrue(startup.poll(2, 0)!!.resize!!.mirror)
    }

    @Test fun codecFailureRecreatesWithBackoffAndDisconnectCancels() {
        startup.measure(fold)
        startup.connect()
        startup.poll(0, 0)
        startup.rendered(startup.rev, 1)
        startup.failed(100)
        assertFalse(startup.shouldRecreate(1099))
        assertTrue(startup.shouldRecreate(1100))
        startup.disconnect()
        assertFalse(startup.shouldRecreate(2000))
    }

    @Test fun exhaustedStartupWaitsFiveSecondsBeforeRecreate() {
        startup.measure(fold)
        startup.connect()
        var exhaustedAt: Long? = null
        for (time in 0L..10_000L step 200) {
            startup.poll(time, 0)
            if (startup.exhausted && exhaustedAt == null) {
                exhaustedAt = time
                break
            }
        }
        val t = checkNotNull(exhaustedAt)
        assertFalse(startup.shouldRecreate(t + 200L))
        assertFalse(startup.shouldRecreate(t + 4_999L))
        assertTrue(startup.shouldRecreate(t + 5_000L))
    }
}