package dev.kiri.session

import org.junit.Assert.*
import org.junit.Test

class WindowResponseGateTest {
    @Test fun latestRequestWinsAcrossSignedSequenceWrapAndReconnect() {
        val gate = WindowResponseGate()
        gate.requested(Int.MAX_VALUE)
        gate.requested(Int.MIN_VALUE)
        assertNull(gate.accept(Int.MAX_VALUE))
        assertEquals(Int.MIN_VALUE, gate.accept(Int.MIN_VALUE))
        assertNull(gate.accept(Int.MIN_VALUE))
        gate.requested(-1)
        gate.reset()
        assertNull(gate.accept(-1))
        gate.requested(0, 42)
        assertEquals(42, gate.accept(0))
    }
}