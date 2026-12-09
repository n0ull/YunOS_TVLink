package app.tvlink.link

/**
 * Whether [text] is an IPv4/IPv6 literal (IPv6 may carry a %zone).
 *
 * Hostnames are rejected without ever reaching DNS: on a LAN the client must not
 * leak queries, and a name would resolve to somewhere the user never picked.
 */
fun isIpLiteral(text: String): Boolean {
    if (text.isEmpty() || text.length > 128) return false
    if (':' !in text) return isIpv4(text)
    val parts = text.split('%')
    if (parts.size > 2) return false
    val hasValidZone = parts.size == 1 || isZone(parts[1])
    if (!hasValidZone) return false
    return isIpv6(parts.first())
}

private fun isZone(text: String): Boolean = text.isNotEmpty() && text.all { it.isLetterOrDigit() || it in "_.-" }

private fun isIpv4(text: String): Boolean {
    val parts = text.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        val isDigits = part.length in 1..3 && part.all { char -> char in '0'..'9' }
        isDigits && part.toInt() <= 255
    }
}

private fun isIpv6(address: String): Boolean {
    if (":::" in address) return false
    val hasBadLeadingColon = address.startsWith(':') && !address.startsWith("::")
    val hasBadTrailingColon = address.endsWith(':') && !address.endsWith("::")
    if (hasBadLeadingColon || hasBadTrailingColon) return false
    if (address.indexOf("::") != address.lastIndexOf("::")) return false
    val groups = address.split(':').filter { it.isNotEmpty() }
    val sizes = groups.mapIndexed { index, group -> ipv6GroupSize(group, isLast = index == groups.lastIndex) }
    if (sizes.any { it == 0 }) return false
    val totalSize = sizes.sum()
    return if ("::" in address) totalSize < 8 else totalSize == 8
}

private fun ipv6GroupSize(
    group: String,
    isLast: Boolean,
): Int {
    if ('.' in group) return if (isLast && isIpv4(group)) 2 else 0
    val isHexGroup =
        group.length in 1..4 && group.all { char -> char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F' }
    return if (isHexGroup) 1 else 0
}
