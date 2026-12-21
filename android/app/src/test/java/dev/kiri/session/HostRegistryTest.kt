package dev.kiri.session

import org.junit.Assert.*
import org.junit.Test

private class InMemoryPairingStore(initial: Map<String, String> = emptyMap()) : PairingKeyValueStore {
    val map = LinkedHashMap<String, String>(initial)
    override fun getString(key: String, defaultValue: String?): String? = map[key] ?: defaultValue
    override fun putString(key: String, value: String) { map[key] = value }
}

class HostRegistryTest {
    @Test
    fun migratesCleanlyFromLegacyMacHost() {
        val store = InMemoryPairingStore(mapOf("mac_host" to "100.64.0.10"))
        val registry = HostRegistry(store)

        val hosts = registry.loadHosts()
        assertEquals(1, hosts.size)
        assertEquals("MacBook Pro", hosts[0].name)
        assertEquals("100.64.0.10", hosts[0].ip)
        assertEquals("macos", hosts[0].osHint)
        assertEquals("100.64.0.10", registry.activeHostIp())
        assertNotNull(store.getString(HostRegistry.KEY_SAVED_HOSTS))
    }

    @Test
    fun ensureDefaultHostsAppendsWithoutOverwritingExisting() {
        val store = InMemoryPairingStore(mapOf("mac_host" to "100.64.0.10"))
        val registry = HostRegistry(store)
        registry.upsertHost(SavedHost("My Custom Mac", "100.64.0.10", "macos"))

        val hosts = registry.ensureDefaultHosts(
            listOf(
                SavedHost("MacBook Pro", "100.64.0.10", "macos"),
                SavedHost("Citadel", "100.64.0.20", "linux")
            )
        )

        assertEquals(2, hosts.size)
        assertEquals("My Custom Mac", hosts[0].name)
        assertEquals("Citadel", hosts[1].name)
        assertTrue(hosts[1].isLinux)
        assertEquals("100.64.0.10", registry.activeHostIp())
    }

    @Test
    fun upsertSelectAndRemoveHostsPersistCorrectly() {
        val store = InMemoryPairingStore()
        val registry = HostRegistry(store)

        registry.upsertHost(SavedHost("MacBook Pro", "100.64.0.10", "macos"))
        registry.upsertHost(SavedHost("Citadel", "100.64.0.20", "linux"))
        registry.selectHost("100.64.0.20")

        assertEquals("100.64.0.20", registry.activeHostIp())
        assertEquals("100.64.0.20", store.getString(HostRegistry.KEY_LEGACY_MAC_HOST))

        // Update existing entry in place
        registry.upsertHost(SavedHost("Citadel Desktop", "100.64.0.20", "linux"))
        assertEquals(2, registry.loadHosts().size)
        assertEquals("Citadel Desktop", registry.findByIp("100.64.0.20")?.name)

        // Removing the active host falls back to the first remaining host
        val remaining = registry.removeHost("100.64.0.20")
        assertEquals(1, remaining.size)
        assertEquals("100.64.0.10", registry.activeHostIp())
    }

    @Test
    fun rejectsNonTailscaleIpsAndSupportsForget() {
        val store = InMemoryPairingStore()
        val registry = HostRegistry(store)

        registry.upsertHost(SavedHost("Bad", "192.168.1.50", "linux"))
        assertTrue(registry.loadHosts().isEmpty())

        registry.upsertHost(SavedHost("Citadel", "100.64.0.20", "linux"))
        registry.selectHost("100.64.0.20")
        assertEquals("100.64.0.20", registry.activeHostIp())

        registry.selectHost("")
        assertEquals("", registry.activeHostIp("100.64.0.10"))
    }
}
