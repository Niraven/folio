package dev.kiri.session

import org.junit.Assert.*
import org.junit.Test

class PairingAddressTest {
    @Test fun acceptsCanonicalRangeEdges() {
        for (host in listOf("100.64.0.0", "100.127.255.255", "100.88.1.2")) {
            assertNotNull(host, tailscaleIpv4(host))
        }
    }

    @Test fun rejectsNoncanonicalOrNonTailscaleInput() {
        for (host in listOf("", "100.63.255.255", "100.128.0.0", "100.64.256.1",
            "100.64.01.2", "100.64.+1.2", "100.64.١.2", "100.64.1.2\n", " 100.64.1.2",
            "mac.tailnet.ts.net", "http://100.64.1.2", "100.64.1.2:1234", "::ffff:100.64.1.2",
            "100.64.1", "100.64.1.2.0")) {
            assertNull(host, tailscaleIpv4(host))
        }
    }

    @Test fun forgettingNeverRestoresPreset() {
        assertEquals("100.65.0.1", initialPairingHost(null, "100.65.0.1"))
        assertEquals("100.66.0.1", initialPairingHost("100.66.0.1", "100.65.0.1"))
        assertEquals("", initialPairingHost("", "100.65.0.1"))
        assertEquals("", initialPairingHost("bad", "100.65.0.1"))
        assertEquals("", initialPairingHost(null, ""))
    }

    @Test fun retryRequiresSameExplicitAddress() {
        val target = "100.65.0.1"
        assertEquals(target, pairingRetryHost(target, target))
        assertNull(pairingRetryHost(target, ""))
        assertNull(pairingRetryHost(target, "100.66.0.1"))
        assertNull(pairingRetryHost(null, target))
        assertNull(pairingRetryHost("bad", "bad"))
    }
}
