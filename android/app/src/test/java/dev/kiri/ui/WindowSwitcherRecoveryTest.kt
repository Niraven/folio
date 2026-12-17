package dev.kiri.ui

import dev.kiri.protocol.ControlFrame
import dev.kiri.protocol.ControlType
import org.junit.Assert.*
import org.junit.Test

class WindowSwitcherRecoveryTest {
    private val entry = KiriWindowEntry(windowID = 42, appName = "Editor")
    private val snapshot = KiriWindowSnapshot(windows = listOf(entry))

    @Test fun moveFailurePreservesRowsAndOffersDirectRetry() {
        val failed = WindowSwitcherState(phase = WindowSwitcherState.Phase.Ready, snapshot = snapshot)
            .moveFailed(42)
        assertEquals(listOf(entry), failed.windows)
        assertEquals(42L, failed.retryWindowID)
        assertTrue(failed.failure!!.contains("confirm"))
        assertFalse(failed.failure!!.contains("full screen"))
        assertTrue(failed.canBring(entry))
    }

    @Test fun staleRowsCannotBeClickedWhileLoadingOrAfterListFailure() {
        val loading = WindowSwitcherState(phase = WindowSwitcherState.Phase.Loading, snapshot = snapshot)
        assertFalse(loading.canBring(entry))
        assertFalse(loading.copy(phase = WindowSwitcherState.Phase.Failed).canBring(entry))
        assertFalse(loading.copy(phase = WindowSwitcherState.Phase.Ready).canBring(entry.copy(windowID = 99)))
    }

    @Test fun successfulRefreshClearsFailureAndRetryAndRejectsOldRows() {
        val failed = WindowSwitcherState(phase = WindowSwitcherState.Phase.Ready, snapshot = snapshot).moveFailed(42)
        val fresh = failed.withSnapshot(KiriWindowSnapshot())
        assertNull(fresh.failure)
        assertNull(fresh.retryWindowID)
        assertFalse(fresh.canBring(entry))
    }

    @Test fun closingPreservesSnapshotButMakesItStale() {
        val ready = WindowSwitcherState(phase = WindowSwitcherState.Phase.Ready, snapshot = snapshot)
        val closed = ready.closed()
        assertEquals(snapshot, closed.snapshot)
        assertEquals(WindowSwitcherState.Phase.Idle, closed.phase)
        assertFalse(closed.canBring(entry))
        assertNull(closed.pendingWindowID)
        assertNull(closed.failure)
    }

    @Test fun closingInvalidatesOutstandingRequestAndReopenStartsFresh() {
        val sent = mutableListOf<ControlFrame>()
        val controller = WindowSwitcherController(send = { sent.add(it) })
        controller.requestWindowList()
        val first = sent.last()
        controller.close()
        assertEquals(WindowSwitcherState.Phase.Idle, controller.state.value.phase)
        controller.requestWindowList()
        assertNotEquals(first.seq, sent.last().seq)
        assertFalse(controller.onControlFrame(ControlFrame(ControlType.WINDOW_LIST_RESP, seq = first.seq)))
        assertEquals(WindowSwitcherState.Phase.Loading, controller.state.value.phase)
    }

    @Test fun listFailurePreservesLastSnapshotAndDisablesRows() {
        val previous = WindowSwitcherState(phase = WindowSwitcherState.Phase.Ready, snapshot = snapshot)
        val failed = previous.copy(phase = WindowSwitcherState.Phase.Failed, failure = "Timed out")
        assertEquals(snapshot, failed.snapshot)
        assertFalse(failed.canBring(entry))
        assertTrue(failed.failure!!.contains("Timed out"))
    }

    @Test fun timeoutRejectsLateListResponseAndUnlistedMove() {
        val sent = mutableListOf<ControlFrame>()
        val controller = WindowSwitcherController(send = { sent.add(it) })
        controller.requestWindowList()
        val request = sent.single()
        controller.failMove(42)
        assertEquals(WindowSwitcherState.Phase.Failed, controller.state.value.phase)
        assertFalse(controller.onControlFrame(ControlFrame(ControlType.WINDOW_LIST_RESP, seq = request.seq)))
        controller.bringToFront(42)
        assertEquals(1, sent.size)
    }
}