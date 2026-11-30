package com.u1bridge.app.printer

/**
 * Where the printer's Moonraker lives. Either a bare host/IP (http, port 7125 by default) or a full
 * URL such as `https://fakeu1-production.up.railway.app` or `http://192.168.1.50:7125`.
 */
data class PrinterAddress(val scheme: String, val host: String, val port: Int) {
    val secure: Boolean get() = scheme == "https"
    private val hostPart: String get() = if (host.contains(':')) "[$host]" else host
    private val schemeDefaultPort: Int get() = if (secure) 443 else 80
    private val portPart: String get() = if (port == schemeDefaultPort) "" else ":$port"

    /** e.g. `http://192.168.1.50:7125` or `https://fakeu1.example.app` (no trailing slash). */
    val httpBase: String get() = "$scheme://$hostPart$portPart"

    /** http → ws, https → wss, same host and port, path /websocket. */
    val wsUrl: String get() = "${if (secure) "wss" else "ws"}://$hostPart$portPart/websocket"

    val display: String get() = if (secure) httpBase else "$hostPart:$port"

    companion object {
        const val DEFAULT_PORT = 7125

        /**
         * Accepts `192.168.1.50`, `192.168.1.50:7125`, `u1`, `[fd7a::1]:7125`, `http://lava:7125/`,
         * `https://fakeu1.up.railway.app/`. A bare host gets http and [defaultPort]; a URL without
         * a port gets its scheme's default port (80 / 443).
         */
        fun parse(input: String, defaultPort: Int = DEFAULT_PORT): PrinterAddress? {
            var s = input.trim()
            if (s.isEmpty()) return null
            val lower = s.lowercase()
            val scheme: String? = when {
                lower.startsWith("https://") -> "https"
                lower.startsWith("http://") -> "http"
                lower.startsWith("wss://") -> "https"
                lower.startsWith("ws://") -> "http"
                lower.contains("://") -> return null
                else -> null
            }
            if (scheme != null) s = s.substringAfter("://")
            s = s.substringBefore('/').substringBefore('?').substringBefore('#')
            if (s.isEmpty()) return null
            val portDefault = when (scheme) {
                "https" -> 443
                "http" -> 80
                else -> defaultPort
            }
            val effectiveScheme = scheme ?: "http"

            if (s.startsWith("[")) {
                val end = s.indexOf(']')
                if (end < 0) return null
                val host = s.substring(1, end)
                val rest = s.substring(end + 1)
                val port = if (rest.isEmpty()) portDefault else rest.removePrefix(":").toIntOrNull() ?: return null
                return if (host.isNotEmpty() && port in 1..65535) PrinterAddress(effectiveScheme, host, port) else null
            }
            val colons = s.count { it == ':' }
            if (colons > 1) return PrinterAddress(effectiveScheme, s, portDefault) // bare IPv6
            val host = s.substringBefore(':')
            val port = if (colons == 1) s.substringAfter(':').toIntOrNull() ?: return null else portDefault
            if (host.isEmpty() || port !in 1..65535) return null
            if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) return null
            return PrinterAddress(effectiveScheme, host.lowercase(), port)
        }

        private val PRIVATE_SUFFIXES = listOf(".local", ".lan", ".home", ".home.arpa", ".internal", ".localdomain", ".ts.net")

        /**
         * True for private LAN, Tailscale (100.64.0.0/10, fd7a:115c:a1e0::/48), loopback and link-local
         * addresses, and for local-looking host names. Used to warn about cleartext to public hosts.
         */
        fun isPrivateHost(host: String): Boolean {
            val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
            if (h.isEmpty()) return false
            parseIpv4(h)?.let { (a, b) ->
                return a == 10 || a == 127 ||
                    (a == 172 && b in 16..31) ||
                    (a == 192 && b == 168) ||
                    (a == 100 && b in 64..127) ||
                    (a == 169 && b == 254)
            }
            if (h.contains(':')) {
                return h == "::1" || h.startsWith("fd") || h.startsWith("fc") ||
                    h.startsWith("fe8") || h.startsWith("fe9") || h.startsWith("fea") || h.startsWith("feb")
            }
            if (!h.contains('.')) return true // single-label name, e.g. "lava" via MagicDNS or the LAN
            return PRIVATE_SUFFIXES.any { h.endsWith(it) }
        }

        private fun parseIpv4(h: String): Pair<Int, Int>? {
            val parts = h.split('.')
            if (parts.size != 4) return null
            val nums = parts.map { p -> p.toIntOrNull()?.takeIf { it in 0..255 && p.isNotEmpty() } ?: return null }
            return nums[0] to nums[1]
        }
    }
}
