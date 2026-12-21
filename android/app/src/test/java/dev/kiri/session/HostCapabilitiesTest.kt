package dev.kiri.session

import org.junit.Assert.*
import org.junit.Test

class HostCapabilitiesTest {
    @Test
    fun parsesMacOsPairAckPayload() {
        val json = """{"os":"macos","name":"MacBook Pro","caps":["skydive","audio_down","mic_up","virtual_display","launcher"]}"""
        val caps = HostCapabilities.fromPairAckJson(json.toByteArray(Charsets.UTF_8))

        assertEquals("macos", caps.os)
        assertEquals("MacBook Pro", caps.name)
        assertFalse(caps.isLinux)
        assertTrue(caps.isMacOs)
        assertEquals("macOS", caps.osDisplayLabel)
        assertTrue(caps.supportsSkydive)
        assertTrue(caps.supportsAudioDown)
        assertTrue(caps.supportsMicUp)
        assertTrue(caps.supportsVirtualDisplay)
        assertTrue(caps.supportsLauncher)
        assertFalse(caps.supportsVoiceVoxtype)
    }

    @Test
    fun parsesLinuxPairAckPayload() {
        val json = """{"os":"linux","name":"Citadel","caps":["audio_down","voice_voxtype","launcher"]}"""
        val caps = HostCapabilities.fromPairAckJson(json.toByteArray(Charsets.UTF_8))

        assertEquals("linux", caps.os)
        assertEquals("Citadel", caps.name)
        assertTrue(caps.isLinux)
        assertFalse(caps.isMacOs)
        assertEquals("Linux", caps.osDisplayLabel)
        assertFalse(caps.supportsSkydive)
        assertFalse(caps.supportsMicUp)
        assertFalse(caps.supportsVirtualDisplay)
        assertTrue(caps.supportsAudioDown)
        assertTrue(caps.supportsVoiceVoxtype)
        assertTrue(caps.supportsLauncher)
    }

    @Test
    fun emptyOrMalformedPayloadFallsBackToDefaultMacOs() {
        assertEquals(HostCapabilities.DEFAULT_MACOS, HostCapabilities.fromPairAckJson(ByteArray(0)))
        assertEquals(HostCapabilities.DEFAULT_MACOS, HostCapabilities.fromPairAckJson("not json".toByteArray()))
        assertEquals(HostCapabilities.DEFAULT_MACOS, HostCapabilities.fromPairAckJson("[]".toByteArray()))
    }

    @Test
    fun missingCapsUsesOsDefaultsAndExplicitEmptyCapsIsRespected() {
        val linuxDefault = HostCapabilities.fromPairAckJson("""{"os":"Linux","name":"Citadel"}""".toByteArray())
        assertTrue(linuxDefault.isLinux)
        assertTrue(linuxDefault.supportsVoiceVoxtype)
        assertFalse(linuxDefault.supportsSkydive)

        val emptyCaps = HostCapabilities.fromPairAckJson("""{"os":"linux","name":"Minimal","caps":[]}""".toByteArray())
        assertTrue(emptyCaps.isLinux)
        assertTrue(emptyCaps.caps.isEmpty())
        assertFalse(emptyCaps.supportsAudioDown)
        assertFalse(emptyCaps.supportsVoiceVoxtype)
    }

    @Test
    fun handlesEscapedUnicodeHostNames() {
        val json = """{"os":"macos","name":"Nino\u2019s \"Pro\"","caps":["skydive"]}"""
        val caps = HostCapabilities.fromPairAckJson(json.toByteArray(Charsets.UTF_8))
        assertEquals("Nino\u2019s \"Pro\"", caps.name)
        assertTrue(caps.supportsSkydive)
        assertFalse(caps.supportsAudioDown)
    }
}
