package dev.kiri.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural contract for the bounded auto-reconnect budget: accidental loss only, a 60 s
 * foreground window, an immediate stop on explicit cancel, and never a retry that lands late.
 */
class ReconnectWindowTest {
    /** Small, readable budget: cumulative slots at +100 and +300, window 500. */
    private fun small() = ReconnectWindow(delaysMs = listOf(100L, 200L, 400L), windowMs = 500L)

    @Test fun `default budget fills but cannot exceed the 60s window`() {
        assertEquals(60_000L, ReconnectWindow.DEFAULT_DELAYS_MS.sum())
        assertEquals(60_000L, ReconnectWindow.DEFAULT_WINDOW_MS)
        val window = ReconnectWindow()
        assertEquals(1_000L, window.open(0L))
        assertEquals(60_000L, window.deadlineAtMs)
        assertTrue(window.isOpen)
    }

    @Test fun `retry slots are absolute offsets from the loss`() {
        val window = small()
        assertEquals(1_100L, window.open(1_000L))
        window.onRetryFired()
        assertEquals(1_300L, window.dueAtMs())
        // A caller that wakes up late only gets the remaining wait; the ladder does not restart.
        assertEquals(250L, window.delayMs(1_050L))
        // Past the deadline the pending slot is refused outright rather than fired on arrival.
        assertNull(window.delayMs(9_999L))
    }

    @Test fun `a short background trip still gets its slot, due immediately`() {
        val window = small()
        window.open(0L) // deadline 500
        assertEquals(0L, window.delayMs(400L)) // slot at +100 is past due, window still open
        assertNull(window.delayMs(501L)) // same slot, one ms past the deadline: too late
    }

    @Test fun `foreground pause only costs the pending wait`() {
        val window = ReconnectWindow()
        window.open(0L)
        // 800 ms of background time inside the 1 s wait: 200 ms left, not another full second.
        assertEquals(200L, window.delayMs(800L))
        window.onRetryFired()
        // The second slot stays pinned to loss + 3 s regardless of when the first attempt fired.
        assertEquals(3_000L, window.dueAtMs())
    }

    @Test fun `window stops handing out slots past the deadline`() {
        val window = small()
        window.open(0L)
        window.onRetryFired() // +100 fired; next at +300
        assertEquals(300L, window.dueAtMs())
        window.onRetryFired() // +300 fired; the next slot would be +700, past the 500 window
        assertNull(window.dueAtMs())
        assertNull(window.delayMs(0L))
    }

    @Test fun `expired window never fires a late retry`() {
        val window = small()
        window.open(0L)
        assertTrue(window.isOpen)
        // Ten minutes in the background: the pending slot is refused, not merely delayed.
        assertNull(window.delayMs(600_000L))
        assertEquals(0L, window.remainingMs(600_000L))
        // The caller closes on that refusal and nothing here re-arms it by itself.
        window.close()
        assertFalse(window.isOpen)
        assertNull(window.delayMs(0L))
    }

    @Test fun `explicit cancel stops the ladder immediately`() {
        val window = small()
        window.open(0L)
        assertEquals(100L, window.dueAtMs())
        window.close()
        assertFalse(window.isOpen)
        assertNull(window.dueAtMs())
        assertNull(window.delayMs(0L))
        assertEquals(0, window.attempts)
        // Firing into a closed window is inert, so a cancelled retry can never count or revive it.
        window.onRetryFired()
        assertEquals(0, window.attempts)
        assertNull(window.dueAtMs())
    }

    @Test fun `an explicit connect reopens a fresh budget`() {
        val window = small()
        window.open(0L)
        repeat(3) { window.onRetryFired() }
        assertNull(window.dueAtMs())
        window.close()
        assertEquals(0, window.attempts)
        assertEquals(5_100L, window.open(5_000L))
        assertEquals(0, window.attempts)
        assertEquals(5_500L, window.deadlineAtMs)
    }

    @Test fun `a budget that cannot fit even one slot never opens`() {
        val window = ReconnectWindow(delaysMs = listOf(2_000L), windowMs = 1_000L)
        assertNull(window.open(0L))
        assertFalse(window.isOpen)
        assertNull(window.delayMs(0L))
    }

    @Test fun `default ladder fires seven retries inside the 60s window and then stops`() {
        val window = ReconnectWindow()
        var now = 0L
        window.open(now)
        var fired = 0
        while (true) {
            val wait = window.delayMs(now) ?: break
            now += wait
            // Never offer a retry that lands outside the window.
            assertTrue(now <= window.deadlineAtMs)
            window.onRetryFired()
            fired++
        }
        assertEquals(7, fired)
        assertEquals(60_000L, now)
        assertEquals(0L, window.remainingMs(now))
    }

    @Test fun `attempts are capped by the ladder size`() {
        val window = ReconnectWindow(delaysMs = listOf(10L, 10L), windowMs = 60_000L)
        window.open(0L)
        repeat(5) { window.onRetryFired() }
        assertEquals(2, window.attempts)
        assertNull(window.dueAtMs())
    }
}