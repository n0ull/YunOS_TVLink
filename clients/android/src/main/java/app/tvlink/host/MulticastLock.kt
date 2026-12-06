package app.tvlink.host

import android.content.Context
import android.net.wifi.WifiManager

/**
 * Holds the Wi-Fi multicast lock mDNS reception needs; many drivers drop multicast
 * frames without it. Reference-counted so nested acquire/release pairs stay balanced.
 */
class MulticastLock(
    context: Context,
) {
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val lock = wifiManager.createMulticastLock("tvlink-mdns").apply { setReferenceCounted(true) }

    fun acquire() {
        if (!lock.isHeld) lock.acquire()
    }

    fun release() {
        if (lock.isHeld) lock.release()
    }
}
