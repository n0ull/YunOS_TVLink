package app.tvlink.protocol

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * JVM/Android [InetAddress] wrappers over [IpLiterals].
 */
object IpAddresses {
    fun canonical(address: InetAddress): String =
        when (address) {
            is Inet4Address -> IpLiterals.canonical4(address.address)
            is Inet6Address -> IpLiterals.canonical16(address.address)
            else -> IpLiterals.canonicalLiteral(address.hostAddress.orEmpty())
        }

    fun canonicalLiteral(value: String): String = IpLiterals.canonicalLiteral(value)

    fun isIpv6Literal(value: String): Boolean = IpLiterals.isIpv6Literal(value)

    /**
     * Endpoint text for dialing/binding: like [canonical] but preserves an IPv6 `%zone`
     * so link-local peers stay dialable on Android/Linux. Never place this form in a TV URL.
     */
    fun endpointHost(address: InetAddress): String {
        val canonical = canonical(address)
        if (address !is Inet6Address) return canonical
        val zone =
            address.scopedInterface?.name
                ?: address.hostAddress?.substringAfter('%', "")?.takeIf { it.isNotEmpty() }
                ?: address.scopeId.takeIf { it != 0 }?.let { scopeId ->
                    runCatching { NetworkInterface.getByIndex(scopeId)?.name }.getOrNull()
                }
        return if (zone.isNullOrEmpty()) canonical else "$canonical%$zone"
    }

    fun endpointLiteral(value: String): String = IpLiterals.endpointLiteral(value)
}
