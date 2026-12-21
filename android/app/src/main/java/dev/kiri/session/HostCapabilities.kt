package dev.kiri.session

/**
 * Capability manifest reported by a Folio host in `ControlType.PAIR_ACK (0x02)`.
 *
 * Older macOS hosts that do not send `PAIR_ACK` cleanly fall back to [DEFAULT_MACOS].
 */
data class HostCapabilities(
    val os: String = "macos",
    val name: String = "",
    val caps: Set<String> = DEFAULT_MACOS_CAPS
) {
    val isLinux: Boolean get() = os.equals("linux", ignoreCase = true)
    val isMacOs: Boolean get() = os.equals("macos", ignoreCase = true)

    val supportsSkydive: Boolean get() = "skydive" in caps
    val supportsAudioDown: Boolean get() = "audio_down" in caps
    val supportsMicUp: Boolean get() = "mic_up" in caps
    val supportsVirtualDisplay: Boolean get() = "virtual_display" in caps
    val supportsVoiceVoxtype: Boolean get() = "voice_voxtype" in caps
    val supportsLauncher: Boolean get() = "launcher" in caps

    val osDisplayLabel: String get() = if (isLinux) "Linux" else "macOS"

    companion object {
        val DEFAULT_MACOS_CAPS: Set<String> = setOf(
            "skydive",
            "audio_down",
            "mic_up",
            "virtual_display",
            "launcher"
        )

        val DEFAULT_LINUX_CAPS: Set<String> = setOf(
            "audio_down",
            "voice_voxtype",
            "launcher"
        )

        val DEFAULT_MACOS = HostCapabilities(
            os = "macos",
            name = "",
            caps = DEFAULT_MACOS_CAPS
        )

        /** Seed initial capabilities from a [SavedHost.osHint] before `PAIR_ACK` arrives. */
        fun fromOsHint(osHint: String, name: String = ""): HostCapabilities {
            val isLinux = osHint.trim().equals("linux", ignoreCase = true)
            return HostCapabilities(
                os = if (isLinux) "linux" else "macos",
                name = name.trim(),
                caps = if (isLinux) DEFAULT_LINUX_CAPS else DEFAULT_MACOS_CAPS
            )
        }

        /**
         * Decode UTF-8 JSON `{"os":..., "name":..., "caps":[...]}` from a `PAIR_ACK` frame.
         * Falls back to [DEFAULT_MACOS] on empty or malformed payloads.
         */
        fun fromPairAckJson(payload: ByteArray): HostCapabilities {
            if (payload.isEmpty()) return DEFAULT_MACOS
            val text = try {
                String(payload, Charsets.UTF_8)
            } catch (_: Throwable) {
                return DEFAULT_MACOS
            }
            val obj = MiniJson.parse(text) as? Map<*, *> ?: return DEFAULT_MACOS

            val rawOs = (obj["os"] as? String)?.trim().orEmpty()
            val os = rawOs.ifEmpty { "macos" }
            val name = (obj["name"] as? String)?.trim().orEmpty()

            val caps: Set<String> = if (obj.containsKey("caps")) {
                val arr = obj["caps"] as? List<*>
                if (arr != null) {
                    arr.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }.toSet()
                } else {
                    defaultCapsFor(os)
                }
            } else {
                defaultCapsFor(os)
            }

            return HostCapabilities(os = os, name = name, caps = caps)
        }

        private fun defaultCapsFor(os: String): Set<String> =
            if (os.equals("linux", ignoreCase = true)) DEFAULT_LINUX_CAPS else DEFAULT_MACOS_CAPS
    }
}

/**
 * Minimal, zero-dependency, pure-Kotlin JSON parser and string escaper so both Android runtime
 * and JVM unit tests parse `PAIR_ACK` and `HostRegistry` identically without `android.jar` stubs.
 */
internal object MiniJson {
    fun escapeString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u%04x".format(ch.code))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    fun parse(input: String): Any? {
        val parser = Parser(input)
        return try {
            val value = parser.parseValue()
            parser.skipWhitespace()
            if (parser.isAtEnd()) value else null
        } catch (_: Throwable) {
            null
        }
    }

    private class Parser(private val src: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= src.length) error("Unexpected EOF")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                '-', in '0'..'9' -> parseNumber()
                else -> error("Unexpected char '${src[pos]}' at $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect("{")
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (peek('}')) {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(":")
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when {
                    peek(',') -> pos++
                    peek('}') -> { pos++; return map }
                    else -> error("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect("[")
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (peek(']')) {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when {
                    peek(',') -> pos++
                    peek(']') -> { pos++; return list }
                    else -> error("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            expect("\"")
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) error("Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) error("Truncated unicode escape")
                                val hex = src.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> error("Invalid escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            error("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek('-')) pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (peek('.')) {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (peek('e') || peek('E')) {
                isFloat = true
                pos++
                if (peek('+') || peek('-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun peek(c: Char): Boolean = pos < src.length && src[pos] == c

        private fun expect(literal: String) {
            if (!src.startsWith(literal, pos)) error("Expected '$literal' at $pos")
            pos += literal.length
        }
    }
}
