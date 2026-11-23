package app.tvlink.connection

import app.tvlink.device.DeviceTarget

fun isValidTarget(target: DeviceTarget): Boolean {
    if (!isIpLiteral(target.ip)) return false
    if (target.projectionPort !in 0..65535) return false
    val fields =
        listOf(
            target.name to 256,
            target.model to 256,
            target.uuid to 256,
            target.mac to 64,
            target.ibVer to 32,
            target.ibSid to 256,
        )
    return fields.all { (value, limit) -> fitsUtf8(value, limit) }
}

private fun isIpLiteral(text: String): Boolean {
    if (text.isEmpty() || !fitsUtf8(text, 128)) return false
    if (':' !in text) return isIpv4(text)
    val parts = text.split('%')
    if (parts.size > 2) return false
    if (parts.size == 2 && !isZone(parts[1])) return false
    return isIpv6(parts.first())
}

private fun isZone(text: String): Boolean = text.isNotEmpty() && text.all { it.isLetterOrDigit() || it in "_.-" }

private fun isIpv6(address: String): Boolean {
    if (":::" in address) return false
    if (address.startsWith(':') && !address.startsWith("::")) return false
    if (address.endsWith(':') && !address.endsWith("::")) return false
    if (address.indexOf("::") != address.lastIndexOf("::")) return false
    val groups = address.split(':').filter { it.isNotEmpty() }
    val sizes = groups.mapIndexed { index, group -> ipv6GroupSize(group, index == groups.lastIndex) }
    if (sizes.any { it == 0 }) return false
    val size = sizes.sum()
    return if ("::" in address) size < 8 else size == 8
}

private fun ipv6GroupSize(
    group: String,
    last: Boolean,
): Int {
    if ('.' in group) return if (last && isIpv4(group)) 2 else 0
    val isValid = group.length in 1..4 && group.all { it in "0123456789abcdefABCDEF" }
    return if (isValid) 1 else 0
}

private fun isIpv4(text: String): Boolean {
    val parts = text.split('.')
    if (parts.size != 4) return false
    return parts.all { it.length in 1..3 && it.all { char -> char in '0'..'9' } && it.toInt() <= 255 }
}

private fun fitsUtf8(
    text: String,
    limit: Int,
): Boolean {
    if (text.length > limit) return false
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val char = text[index++]
        bytes +=
            when {
                char.code <= 0x7f -> {
                    1
                }

                char.code <= 0x7ff -> {
                    2
                }

                char.isHighSurrogate() -> {
                    if (index == text.length || !text[index++].isLowSurrogate()) return false
                    4
                }

                char.isLowSurrogate() -> {
                    return false
                }

                else -> {
                    3
                }
            }
        if (bytes > limit) return false
    }
    return true
}
