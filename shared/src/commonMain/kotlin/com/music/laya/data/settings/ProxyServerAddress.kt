package com.music.laya.data.settings

data class ProxyServerAddress private constructor(
    val scheme: String,
    val host: String,
    val port: Int,
    val username: String = "",
    val password: String = "",
) {
    /** Never includes the credentials, so the address can be shown or logged. */
    override fun toString(): String = format(scheme, host, port.toString())

    companion object {
        // Greedy user info ends at the last '@', so a password may contain a raw '@'.
        private val endpoint = Regex(
            """(https?|socks5h?)://(?:(\S*)@)?([A-Za-z0-9.-]+|\[[0-9A-Fa-f:.]+\]):([0-9]{1,5})/?""",
            RegexOption.IGNORE_CASE,
        )

        fun parse(text: String): ProxyServerAddress? {
            val (_, protocol, userInfo, name, portText) = endpoint.matchEntire(text.trim())?.groupValues ?: return null
            val port = portText.toInt().takeIf { it in 1..65535 } ?: return null
            val host = name.removeSurrounding("[", "]")
            if (host.length > 253 || host.none { it.isLetterOrDigit() }) return null
            if (name.startsWith("[") && ':' !in host) return null
            if (userInfo.any { it in "/?#\\" }) return null
            val username = percentDecode(userInfo.substringBefore(':')) ?: return null
            val password = percentDecode(userInfo.substringAfter(':', "")) ?: return null
            if (password.isNotEmpty() && username.isEmpty()) return null
            if ((username + password).any { it.isISOControl() }) return null
            return ProxyServerAddress(protocol.lowercase().removeSuffix("h"), host, port, username, password)
        }

        private fun percentDecode(text: String): String? {
            if ('%' !in text) return text
            val bytes = ArrayList<Byte>(text.length)
            var i = 0
            while (i < text.length) {
                if (text[i] == '%') {
                    val value = text.substring(i + 1, minOf(i + 3, text.length)).takeIf { hex -> hex.length == 2 && hex.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' } }?.toInt(16)
                        ?: return null
                    bytes += value.toByte()
                    i += 3
                } else {
                    val end = text.indexOf('%', i).takeIf { it >= 0 } ?: text.length
                    text.substring(i, end).encodeToByteArray().forEach { bytes += it }
                    i = end
                }
            }
            return runCatching { bytes.toByteArray().decodeToString(throwOnInvalidSequence = true) }.getOrNull()
        }

        fun format(scheme: String, host: String, port: String): String {
            if (host.isBlank() || port.isBlank()) return ""
            val authority = if (':' in host && !host.startsWith("[")) "[$host]" else host
            val protocol = if (scheme == "socks5") "socks5h" else scheme
            return "$protocol://$authority:$port"
        }
    }
}
