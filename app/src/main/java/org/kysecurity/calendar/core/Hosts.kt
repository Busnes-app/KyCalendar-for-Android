package org.kysecurity.calendar.core

import java.net.URI
import java.net.URISyntaxException

/**
 * The one spelling of a host for every comparison and connection, copied from
 * KyMessages-for-Android `PairPayload` (its host helpers only). Pure Kotlin.
 */
object Hosts {
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "[::1]")

    /** The canonical host and port (-1 when absent) of [uri], or null for userinfo or a bad host. */
    fun hostPort(uri: URI): Pair<String, Int>? {
        if (uri.rawUserInfo != null) return null
        if (uri.host != null) {
            if (uri.port != -1 && uri.port !in 1..65535) return null
            return canonicalHost(uri.host)?.let { it to uri.port }
        }
        val m = AUTHORITY.matchEntire(uri.rawAuthority ?: return null) ?: return null
        val port = m.groupValues[2].ifEmpty { null }?.toInt() ?: -1
        if (port != -1 && port !in 1..65535) return null
        return canonicalHost(m.groupValues[1])?.let { it to port }
    }

    /** Validates a server-supplied URL to open in a browser: HTTPS, rebuilt around its canonical host. */
    fun parseSafeBrowserUrl(text: String, allowLoopbackHttp: Boolean = false): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 4096) return null
        val uri = parseUri(trimmed) ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val (host, port) = hostPort(uri) ?: return null
        val allowedScheme = when (scheme) {
            "https" -> true
            "http" -> allowLoopbackHttp && host in LOOPBACK_HOSTS
            else -> false
        }
        if (!allowedScheme) return null
        return "$scheme://$host" + (if (port == -1) "" else ":$port") + uri.rawPath.orEmpty() +
            (uri.rawQuery?.let { "?$it" } ?: "") + (uri.rawFragment?.let { "#$it" } ?: "")
    }

    /**
     * Lowercase, no trailing root dot, IPv6 in RFC 5952 form. Null for anything that could name
     * the same server another way: IDN hosts, IPv4 shorthands, zone IDs, embedded IPv4 in IPv6.
     */
    fun canonicalHost(raw: String): String? {
        val host = raw.lowercase().removeSuffix(".")
        if (host.startsWith("[") && host.endsWith("]")) return canonicalIpv6(host.substring(1, host.length - 1))?.let { "[$it]" }
        val labels = host.split('.')
        if (labels.any { !DNS_LABEL.matches(it) }) return null
        if (labels.all { IP_PART.matches(it) }) return host.takeIf { IPV4.matches(it) }
        return host
    }

    private fun canonicalIpv6(text: String): String? {
        if (!IPV6_CHARS.matches(text)) return null
        val halves = text.split("::")
        if (halves.size > 2) return null
        fun groups(s: String) = if (s.isEmpty()) emptyList() else s.split(':')
        val head = groups(halves[0])
        val tail = if (halves.size == 2) groups(halves[1]) else emptyList()
        val fill = 8 - head.size - tail.size
        if (if (halves.size == 2) fill < 1 else fill != 0) return null
        val all = head + List(fill) { "0" } + tail
        if (all.any { it.isEmpty() || it.length > 4 }) return null
        val g = all.map { it.trimStart('0').ifEmpty { "0" } }
        var best = -1
        var bestLen = 1
        var i = 0
        while (i < 8) {
            var j = i
            while (j < 8 && g[j] == "0") j++
            if (j - i > bestLen) { best = i; bestLen = j - i }
            i = maxOf(j, i + 1)
        }
        if (best < 0) return g.joinToString(":")
        return g.subList(0, best).joinToString(":") + "::" + g.subList(best + bestLen, 8).joinToString(":")
    }

    private val DNS_LABEL = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")
    private val IPV4 = Regex("(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}")
    private val IPV6_CHARS = Regex("[0-9a-f:]+")
    private val IP_PART = Regex("[0-9]+|0x[0-9a-f]*")
    private val AUTHORITY = Regex("([^:@\\[\\]]+|\\[[0-9A-Fa-f:]+\\])(?::([0-9]{0,5}))?")

    private fun parseUri(text: String): URI? = try {
        URI(text)
    } catch (_: URISyntaxException) {
        null
    }
}
