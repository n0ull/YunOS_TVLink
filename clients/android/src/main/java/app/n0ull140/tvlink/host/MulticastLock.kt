package app.n0ull140.tvlink.host

import android.content.Context
import android.net.wifi.WifiManager

/** Holds the Wi-Fi multicast lock mDNS reception needs on Android. */
class MulticastLock(
    context: Context,
) {
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val lock = wifiManager.createMulticastLock("tvlink-mdns").apply { setReferenceCounted(false) }

    fun acquire() {
        if (!lock.isHeld) lock.acquire()
    }

    fun release() {
        if (lock.isHeld) lock.release()
    }
}
