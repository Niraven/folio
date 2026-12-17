package dev.kiri.session

import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

/** Parse the literal ourselves: never ask a resolver to interpret user input. */
internal fun tailscaleIpv4(host: String): InetAddress? {
    if (host.length !in 10..15) return null
    val octets = host.split('.')
    if (octets.size != 4) return null
    val bytes = ByteArray(4)
    for ((index, octet) in octets.withIndex()) {
        val value = octet.toIntOrNull() ?: return null
        if (value !in 0..255 || value.toString() != octet) return null
        bytes[index] = value.toByte()
    }
    if (octets[0] != "100" || octets[1].toInt() !in 64..127) return null
    return InetAddress.getByAddress(bytes)
}

internal fun initialPairingHost(saved: String?, preset: String): String =
    (saved ?: preset).takeIf { tailscaleIpv4(it) != null }.orEmpty()

internal fun pairingRetryHost(attempted: String?, current: String): String? =
    attempted?.takeIf { it == current && tailscaleIpv4(it) != null }

internal fun phoneTailscaleHint(): String? = try {
    NetworkInterface.getNetworkInterfaces()?.asSequence()
        ?.filter { it.isUp }
        ?.flatMap { it.inetAddresses.asSequence() }
        ?.mapNotNull { it.hostAddress }
        ?.filter { tailscaleIpv4(it) != null }
        ?.distinct()?.singleOrNull()
} catch (_: SocketException) {
    null
} catch (_: SecurityException) {
    null
}
