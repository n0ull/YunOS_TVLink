package app.tvlink.protocol

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Canonical text form of an IP literal: IPv4 dotted decimal without leading zeros, IPv6
 * compressed with the longest zero run (RFC 5952 style), zone identifiers stripped.
 * One normalization drives cast URL construction and the media server's source check, so
 * `0:0:0:0:0:0:0:1` and `::1` compare equal on every platform socket spelling.
 */
object IpAddresses {
    fun canonical(address: InetAddress): String =
        when (address) {
            is Inet4Address -> canonical4(address.address)
            is Inet6Address -> canonical16(address.address)
            else -> canonicalLiteral(address.hostAddress)
        }

    /** Canonicalizes an IP literal string; non-literals are returned stripped and lowercased. */
    fun canonicalLiteral(value: String): String {
        val stripped = value.trim().substringBefore('%')
        if (':' !in stripped) {
            val parts = stripped.split('.')
            val isIpv4 =
                parts.size == 4 &&
                    parts.all {
                        it.length in 1..3 && it.all(Char::isDigit) && it.toIntOrNull() != null &&
                            it.toInt() <= 255
                    }
            return if (isIpv4) parts.joinToString(".") { it.toInt().toString() } else stripped.lowercase()
        }
        val bytes = parseIpv6(stripped) ?: return stripped.lowercase()
        return canonical16(bytes)
    }

    fun isIpv6Literal(value: String): Boolean = value.trim().substringBefore('%').contains(':')

    /**
     * Endpoint text for dialing/binding: like [canonical] but an IPv6 zone (`%scope`) is
     * preserved, because the OS needs the local interface to reach a link-local peer (and
     * to bind the matching local address). Never hand this form to the TV in a URL — the
     * TV cannot resolve a phone-local interface name; URLs use [canonical] only.
     */
    fun endpointHost(address: InetAddress): String {
        val canonical = canonical(address)
        if (address !is Inet6Address) return canonical
        val zone =
            address.scopedInterface?.name
                ?: address.hostAddress.substringAfter('%', "").takeIf { it.isNotEmpty() }
                ?: address.scopeId.takeIf { it != 0 }?.let { scopeId ->
                    runCatching { NetworkInterface.getByIndex(scopeId)?.name }.getOrNull()
                }
        return if (zone.isNullOrEmpty()) canonical else "$canonical%$zone"
    }

    /** [canonicalLiteral] plus the literal's own `%zone`, when it carries one. */
    fun endpointLiteral(value: String): String {
        val trimmed = value.trim()
        val zone = trimmed.substringAfter('%', "")
        val canonical = canonicalLiteral(trimmed)
        val isIpv6 = ':' in canonical
        return if (zone.isEmpty() || !isIpv6) canonical else "$canonical%$zone"
    }

    private fun canonical4(bytes: ByteArray): String = bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }

    private fun canonical16(bytes: ByteArray): String {
        if (bytes.size != 16) return bytes.joinToString(":") { (it.toInt() and 0xFF).toString(16) }
        val groups =
            IntArray(8) { index ->
                ((bytes[index * 2].toInt() and 0xFF) shl 8) or
                    (bytes[index * 2 + 1].toInt() and 0xFF)
            }
        val (runStart, runLength) = longestZeroRun(groups)
        if (runLength < 2) return groups.joinToString(":") { it.toString(16) }
        val head = groups.slice(0 until runStart).joinToString(":") { it.toString(16) }
        val tail = groups.slice((runStart + runLength) until groups.size).joinToString(":") { it.toString(16) }
        return when {
            head.isEmpty() && tail.isEmpty() -> "::"
            head.isEmpty() -> "::$tail"
            tail.isEmpty() -> "$head::"
            else -> "$head::$tail"
        }
    }

    private fun longestZeroRun(groups: IntArray): Pair<Int, Int> {
        var bestStart = -1
        var bestLength = 0
        var index = 0
        while (index < groups.size) {
            if (groups[index] != 0) {
                index++
                continue
            }
            var end = index
            while (end < groups.size && groups[end] == 0) end++
            if (end - index > bestLength) {
                bestStart = index
                bestLength = end - index
            }
            index = end
        }
        return bestStart to bestLength
    }

    private fun parseIpv6(text: String): ByteArray? {
        val working = expandEmbeddedIpv4(text) ?: return null
        val halves = working.split("::")
        if (halves.size > 2) return null
        val head = sideGroups(halves[0]) ?: return null
        if (halves.size == 1) {
            if (head.size != 8) return null
            return groupsToBytes(head)
        }
        val tail = sideGroups(halves.getOrNull(1).orEmpty()) ?: return null
        val missing = 8 - head.size - tail.size
        if (missing < 1) return null
        return groupsToBytes(head + List(missing) { 0 } + tail)
    }

    /** Expands a trailing embedded IPv4 group ("::ffff:192.168.1.1") into two 16-bit groups. */
    private fun expandEmbeddedIpv4(text: String): String? {
        if ('.' !in text) return text
        val lastColon = text.lastIndexOf(':')
        if (lastColon < 0) return null
        val ipv4 = text.substring(lastColon + 1).split('.')
        val isValidIpv4 =
            ipv4.size == 4 &&
                ipv4.none {
                    it.isEmpty() || it.any(Char::isDigit).not() || (it.toIntOrNull() ?: 256) > 255
                }
        if (!isValidIpv4) return null
        val hi = (ipv4[0].toInt() shl 8) or ipv4[1].toInt()
        val lo = (ipv4[2].toInt() shl 8) or ipv4[3].toInt()
        return text.substring(0, lastColon + 1) + hi.toString(16) + ":" + lo.toString(16)
    }

    private fun sideGroups(side: String): List<Int>? {
        if (side.isEmpty()) return emptyList()
        val groups = mutableListOf<Int>()
        for (group in side.split(':')) {
            if (group.length !in 1..4 || group.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                return null
            }
            groups += group.toInt(16)
        }
        return groups
    }

    private fun groupsToBytes(groups: List<Int>): ByteArray {
        val bytes = ByteArray(16)
        groups.forEachIndexed { index, group ->
            bytes[index * 2] = (group shr 8).toByte()
            bytes[index * 2 + 1] = group.toByte()
        }
        return bytes
    }
}
