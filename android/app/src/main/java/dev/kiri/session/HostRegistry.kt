package dev.kiri.session

import android.content.SharedPreferences
import dev.kiri.protocol.KiriWire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/** Lightweight TCP connect probe to [KiriWire.CONTROL_PORT] (7710) on [Dispatchers.IO]. */
suspend fun probeHostReachable(ip: String, timeoutMs: Int = 400): Boolean =
    withContext(Dispatchers.IO) {
        val address = tailscaleIpv4(ip) ?: return@withContext false
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(address, KiriWire.CONTROL_PORT), timeoutMs)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

/** One saved Folio host machine persisted in `SharedPreferences("pairing")`. */
data class SavedHost(
    val name: String,
    val ip: String,
    val osHint: String = "macos"
) {
    val isLinux: Boolean get() = osHint.equals("linux", ignoreCase = true)
    val osLabel: String get() = if (isLinux) "Linux" else "macOS"
}

/** Minimal key-value seam so [HostRegistry] is 100% testable on the JVM without Android mocks. */
interface PairingKeyValueStore {
    fun getString(key: String, defaultValue: String? = null): String?
    fun putString(key: String, value: String)
}

class SharedPrefsPairingStore(private val prefs: SharedPreferences) : PairingKeyValueStore {
    override fun getString(key: String, defaultValue: String?): String? =
        prefs.getString(key, defaultValue)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

/**
 * Multi-host registry persisted in `SharedPreferences("pairing")`.
 *
 * Stores:
 * - `"saved_hosts"`: JSON array of `{"name":..., "ip":..., "osHint":...}`
 * - `"active_host_ip"`: currently selected Tailscale IPv4 (or empty string if forgotten)
 * - `"mac_host"`: legacy single-host key kept in sync & migrated cleanly on first load
 */
class HostRegistry(private val store: PairingKeyValueStore) {
    constructor(prefs: SharedPreferences) : this(SharedPrefsPairingStore(prefs))

    fun loadHosts(): List<SavedHost> {
        val raw = store.getString(KEY_SAVED_HOSTS, null)
        if (raw == null) {
            // Migrate cleanly from legacy single-host "mac_host" key if present.
            val legacy = store.getString(KEY_LEGACY_MAC_HOST, null)?.trim().orEmpty()
            if (tailscaleIpv4(legacy) != null) {
                val migrated = listOf(SavedHost(name = DEFAULT_MIGRATED_NAME, ip = legacy, osHint = "macos"))
                saveHosts(migrated)
                if (store.getString(KEY_ACTIVE_HOST_IP, null) == null) {
                    store.putString(KEY_ACTIVE_HOST_IP, legacy)
                }
                return migrated
            }
            return emptyList()
        }
        return decodeHosts(raw)
    }

    fun activeHostIp(fallbackPreset: String = ""): String {
        val active = store.getString(KEY_ACTIVE_HOST_IP, null)
        if (active != null) {
            return active.takeIf { tailscaleIpv4(it) != null }.orEmpty()
        }
        val legacy = store.getString(KEY_LEGACY_MAC_HOST, null)
        return initialPairingHost(legacy, fallbackPreset)
    }

    fun findByIp(ip: String): SavedHost? = loadHosts().firstOrNull { it.ip == ip }

    /**
     * Ensure default hosts are present (by IP deduplication) without overwriting user-edited entries.
     * Also initializes `active_host_ip` if unset.
     */
    fun ensureDefaultHosts(defaults: List<SavedHost>): List<SavedHost> {
        val current = loadHosts().toMutableList()
        val existingIps = current.mapTo(HashSet()) { it.ip }
        var changed = false
        for (candidate in defaults) {
            val ip = candidate.ip.trim()
            if (tailscaleIpv4(ip) == null || ip in existingIps) continue
            current.add(
                SavedHost(
                    name = candidate.name.trim().ifEmpty { ip },
                    ip = ip,
                    osHint = normalizeOs(candidate.osHint)
                )
            )
            existingIps.add(ip)
            changed = true
        }
        if (changed) saveHosts(current)
        if (store.getString(KEY_ACTIVE_HOST_IP, null) == null && current.isNotEmpty()) {
            val legacy = store.getString(KEY_LEGACY_MAC_HOST, null)?.takeIf { tailscaleIpv4(it) != null }
            val active = legacy ?: current.first().ip
            store.putString(KEY_ACTIVE_HOST_IP, active)
            store.putString(KEY_LEGACY_MAC_HOST, active)
        }
        return current
    }

    /** Insert or update a host by IP, persisting the updated list. */
    fun upsertHost(host: SavedHost): List<SavedHost> {
        val ip = host.ip.trim()
        if (tailscaleIpv4(ip) == null) return loadHosts()
        val current = loadHosts().toMutableList()
        val idx = current.indexOfFirst { it.ip == ip }
        val normalizedOs = normalizeOs(host.osHint)
        val cleanName = host.name.trim()
        if (idx >= 0) {
            val existing = current[idx]
            current[idx] = existing.copy(
                name = cleanName.ifEmpty { existing.name },
                osHint = if (host.osHint.isNotBlank()) normalizedOs else existing.osHint
            )
        } else {
            current.add(
                SavedHost(
                    name = cleanName.ifEmpty { defaultNameFor(normalizedOs, ip) },
                    ip = ip,
                    osHint = normalizedOs
                )
            )
        }
        saveHosts(current)
        return current
    }

    /** Remove a host by IP; if it was active, fall back to the first remaining host or empty. */
    fun removeHost(ip: String): List<SavedHost> {
        val current = loadHosts()
        val updated = current.filterNot { it.ip == ip }
        if (updated.size != current.size) {
            saveHosts(updated)
        }
        if (store.getString(KEY_ACTIVE_HOST_IP, null) == ip || store.getString(KEY_LEGACY_MAC_HOST, null) == ip) {
            val next = updated.firstOrNull()?.ip.orEmpty()
            store.putString(KEY_ACTIVE_HOST_IP, next)
            store.putString(KEY_LEGACY_MAC_HOST, next)
        }
        return updated
    }

    /** Mark [ip] (or empty string when forgetting) as the active host. */
    fun selectHost(ip: String): String {
        val clean = ip.trim()
        val value = if (clean.isEmpty() || tailscaleIpv4(clean) != null) clean else return activeHostIp()
        store.putString(KEY_ACTIVE_HOST_IP, value)
        store.putString(KEY_LEGACY_MAC_HOST, value)
        return value
    }

    private fun saveHosts(hosts: List<SavedHost>) {
        store.putString(KEY_SAVED_HOSTS, encodeHosts(hosts))
    }

    companion object {
        const val KEY_SAVED_HOSTS = "saved_hosts"
        const val KEY_ACTIVE_HOST_IP = "active_host_ip"
        const val KEY_LEGACY_MAC_HOST = "mac_host"
        private const val DEFAULT_MIGRATED_NAME = "MacBook Pro"

        internal fun normalizeOs(osHint: String): String =
            if (osHint.trim().equals("linux", ignoreCase = true)) "linux" else "macos"

        private fun defaultNameFor(os: String, ip: String): String =
            if (os == "linux") "Linux ($ip)" else "Mac ($ip)"

        internal fun encodeHosts(hosts: List<SavedHost>): String = buildString {
            append('[')
            hosts.forEachIndexed { index, host ->
                if (index > 0) append(',')
                append("{\"name\":")
                append(MiniJson.escapeString(host.name))
                append(",\"ip\":")
                append(MiniJson.escapeString(host.ip))
                append(",\"osHint\":")
                append(MiniJson.escapeString(normalizeOs(host.osHint)))
                append('}')
            }
            append(']')
        }

        internal fun decodeHosts(json: String): List<SavedHost> {
            val arr = MiniJson.parse(json) as? List<*> ?: return emptyList()
            val seen = HashSet<String>()
            val out = ArrayList<SavedHost>(arr.size)
            for (item in arr) {
                val map = item as? Map<*, *> ?: continue
                val ip = (map["ip"] as? String)?.trim().orEmpty()
                if (tailscaleIpv4(ip) == null || !seen.add(ip)) continue
                val osHint = normalizeOs((map["osHint"] as? String).orEmpty())
                val name = (map["name"] as? String)?.trim().orEmpty().ifEmpty { defaultNameFor(osHint, ip) }
                out.add(SavedHost(name = name, ip = ip, osHint = osHint))
            }
            return out
        }
    }
}
