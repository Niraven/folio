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

    @Test fun decodesWorkspacesAndWindowWorkspaceMetadataTolerantly() {
        val json = """
            {
              "frontmostBundleID": "ghostty",
              "frontmostAppName": "ghostty",
              "windows": [
                {
                  "windowID": 101,
                  "pid": 2001,
                  "appName": "ghostty",
                  "bundleID": "ghostty",
                  "title": "Citadel",
                  "onTargetDisplay": true,
                  "workspaceId": 2,
                  "workspaceName": "2"
                }
              ],
              "workspaces": [
                { "id": 1, "name": "1", "active": false, "windows": 2 },
                { "id": 2, "name": "2", "active": true, "windows": 1 },
                { "id": -99, "name": "special", "active": false, "windows": 1 }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val decoded = KiriWindowWire.decodeSnapshotPayload(json)
        assertNotNull(decoded)
        assertEquals(1, decoded!!.windows.size)
        assertEquals(2, decoded.windows[0].workspaceId)
        assertEquals("2", decoded.windows[0].workspaceName)

        assertEquals(2, decoded.workspaces.size)
        assertEquals(KiriWorkspaceEntry(id = 1, name = "1", active = false, windows = 2), decoded.workspaces[0])
        assertEquals(KiriWorkspaceEntry(id = 2, name = "2", active = true, windows = 1), decoded.workspaces[1])

        // macOS snapshot without workspaces key defaults cleanly to empty list
        val macJson = """
            {
              "frontmostBundleID": "com.apple.Safari",
              "frontmostAppName": "Safari",
              "windows": [
                { "windowID": 55, "appName": "Safari", "title": "Docs", "onTargetDisplay": true }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val macDecoded = KiriWindowWire.decodeSnapshotPayload(macJson)
        assertNotNull(macDecoded)
        assertTrue(macDecoded!!.workspaces.isEmpty())
        assertEquals(0, macDecoded.windows[0].workspaceId)
        assertEquals("", macDecoded.windows[0].workspaceName)
    }

    @Test fun switchWorkspaceFrameEncodesHighBitAndControllerCloses() {
        val frame = KiriWindowWire.switchWorkspaceFrame(workspaceId = 5, seq = 7, layoutRev = 3)
        assertEquals(ControlType.BRING_WINDOW, frame.type)
        assertEquals(7, frame.seq)
        assertEquals(3, frame.layoutRev)

        val decodedId = KiriWindowWire.decodeBringWindowPayload(frame.payload)
        assertEquals(KiriWindowWire.WORKSPACE_SWITCH_FLAG or 5L, decodedId)
        assertEquals(5L, decodedId!! and 0x7FFF_FFFFL)

        val sent = mutableListOf<ControlFrame>()
        val controller = WindowSwitcherController(send = { sent.add(it) }, layoutRev = { 9 })
        controller.switchWorkspace(3)
        assertEquals(1, sent.size)
        assertEquals(ControlType.BRING_WINDOW, sent.single().type)
        assertEquals(9, sent.single().layoutRev)
        assertEquals(KiriWindowWire.WORKSPACE_SWITCH_FLAG or 3L, KiriWindowWire.decodeBringWindowPayload(sent.single().payload))
        assertEquals(WindowSwitcherState.Phase.Idle, controller.state.value.phase)
    }
}