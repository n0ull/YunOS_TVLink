package app.tvlink.protocol

/**
 * Pure-Kotlin IPv4/IPv6 literal validation and RFC 5952 canonicalization.
 *
 * Hostnames are rejected without ever reaching DNS; IPv6 literals may carry a `%zone`
 * suffix which is preserved only by [endpointLiteral] and stripped by [canonicalLiteral].
 */
object IpLiterals {
    fun isIpLiteral(text: String): Boolean {
        if (text.isEmpty() || text.length > 128) return false
        if (':' !in text) return parseIpv4(text) != null
        val parts = text.split('%')
        if (parts.size > 2) return false
        if (parts.size == 2 && !isZone(parts[1])) return false
        return parseIpv6(parts[0]) != null
    }

    fun isIpv6Literal(value: String): Boolean = value.trim().substringBefore('%').contains(':')

    /** Canonicalizes an IP literal string; non-literals are returned stripped and lowercased. */
    fun canonicalLiteral(value: String): String {
        val stripped = value.trim().substringBefore('%')
        if (':' !in stripped) {
            val bytes = parseIpv4(stripped) ?: return stripped.lowercase()
            return canonical4(bytes)
        }
        val bytes = parseIpv6(stripped) ?: return stripped.lowercase()
        return canonical16(bytes)
    }

    /** [canonicalLiteral] plus the literal's own `%zone`, when it carries one. */
    fun endpointLiteral(value: String): String {
        val trimmed = value.trim()
        val zone = trimmed.substringAfter('%', "")
        val canonical = canonicalLiteral(trimmed)
        return if (zone.isEmpty() || ':' !in canonical) canonical else "$canonical%$zone"
    }

    fun canonical4(bytes: ByteArray): String = bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }

    fun canonical16(bytes: ByteArray): String {
        if (bytes.size != 16) return bytes.joinToString(":") { (it.toInt() and 0xFF).toString(16) }
        val groups =
            IntArray(8) { index ->
                ((bytes[index * 2].toInt() and 0xFF) shl 8) or (bytes[index * 2 + 1].toInt() and 0xFF)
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

    private fun isZone(text: String): Boolean = text.isNotEmpty() && text.all { it.isLetterOrDigit() || it in "_.-" }

    private fun parseIpv4(text: String): ByteArray? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.length !in 1..3 || !part.all { it in '0'..'9' }) return null
            val num = part.toInt()
            if (num > 255) return null
            bytes[i] = num.toByte()
        }
        return bytes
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
        val tail = sideGroups(halves[1]) ?: return null
        val missing = 8 - head.size - tail.size
        if (missing < 1) return null
        return groupsToBytes(head + List(missing) { 0 } + tail)
    }

    private fun expandEmbeddedIpv4(text: String): String? {
        if ('.' !in text) return text
        val lastColon = text.lastIndexOf(':')
        if (lastColon < 0) return null
        val v4 = parseIpv4(text.substring(lastColon + 1)) ?: return null
        val hi = ((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF)
        val lo = ((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF)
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
}
