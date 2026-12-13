package app.tvlink.link

import java.net.Inet4Address
import java.net.NetworkInterface

object LanAddress {
    /** Prefer the Wi-Fi interface address when several site-local IPv4 addresses exist. */
    fun local(): Inet4Address? {
        val interfaces =
            runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        var fallback: Inet4Address? = null
        for (networkInterface in interfaces) {
            if (!networkInterface.isUp || networkInterface.isLoopback) continue
            for (address in networkInterface.inetAddresses) {
                if (address !is Inet4Address || !address.isSiteLocalAddress) continue
                if (networkInterface.name.startsWith("wlan")) return address
                if (fallback == null) fallback = address
            }
        }
        return fallback
    }
}
