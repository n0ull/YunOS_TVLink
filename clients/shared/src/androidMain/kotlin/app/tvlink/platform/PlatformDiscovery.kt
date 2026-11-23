package app.tvlink.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import app.tvlink.discovery.Discovery
import app.tvlink.discovery.DiscoveryNetworkUpdate
import app.tvlink.discovery.DiscoverySubnet
import app.tvlink.discovery.WifiDiscoveryRoutes
import java.net.Inet4Address

private const val UNKNOWN_SSID = "<unknown ssid>"

internal actual fun platformDiscovery(onWifiRouteInvalidated: () -> Unit): Discovery =
    Discovery { update -> observeWifi(update, onWifiRouteInvalidated) }

private fun observeWifi(
    update: (DiscoveryNetworkUpdate) -> Unit,
    onWifiRouteInvalidated: () -> Unit,
): AutoCloseable? {
    if (!AndroidPlatform.isInitialized) return null
    val context = AndroidPlatform.appContext
    val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    val routes =
        WifiDiscoveryRoutes<Network> { report ->
            update(report)
            if (report.isWifiInvalidated) onWifiRouteInvalidated()
        }
    val callback =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            WifiDiscoveryCallback(
                connectivity,
                wifi,
                routes,
                ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO,
            )
        } else {
            WifiDiscoveryCallback(connectivity, wifi, routes)
        }
    val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
    try {
        connectivity.registerNetworkCallback(request, callback)
    } catch (e: RuntimeException) {
        Log.w("TVLinkDiscovery", "Could not observe Wi-Fi discovery routes", e)
        return null
    }
    return AutoCloseable { connectivity.unregisterNetworkCallback(callback) }
}

private class WifiDiscoveryCallback : ConnectivityManager.NetworkCallback {
    private val connectivity: ConnectivityManager
    private val wifi: WifiManager
    private val routes: WifiDiscoveryRoutes<Network>

    constructor(connectivity: ConnectivityManager, wifi: WifiManager, routes: WifiDiscoveryRoutes<Network>) : super() {
        this.connectivity = connectivity
        this.wifi = wifi
        this.routes = routes
    }

    @RequiresApi(Build.VERSION_CODES.S)
    constructor(
        connectivity: ConnectivityManager,
        wifi: WifiManager,
        routes: WifiDiscoveryRoutes<Network>,
        flags: Int,
    ) : super(flags) {
        this.connectivity = connectivity
        this.wifi = wifi
        this.routes = routes
    }

    override fun onAvailable(network: Network) {
        routes.available(network)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // The initial LinkProperties callback is only guaranteed from Android 8.
            connectivity.getLinkProperties(network)?.let { onLinkPropertiesChanged(network, it) }
            routes.capabilities(network, legacySsid())
        }
    }

    override fun onCapabilitiesChanged(
        network: Network,
        networkCapabilities: NetworkCapabilities,
    ) {
        val ssid =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (networkCapabilities.transportInfo as? WifiInfo)?.ssid.validSsid()
            } else {
                legacySsid()
            }
        routes.capabilities(network, ssid)
    }

    override fun onLinkPropertiesChanged(
        network: Network,
        linkProperties: LinkProperties,
    ) {
        val subnet =
            linkProperties.linkAddresses.firstNotNullOfOrNull { link ->
                val ipv4 = link.address as? Inet4Address ?: return@firstNotNullOfOrNull null
                if (ipv4.isAnyLocalAddress || ipv4.isLoopbackAddress) return@firstNotNullOfOrNull null
                DiscoverySubnet(ipv4, link.prefixLength)
            }
        routes.linkProperties(network, subnet)
    }

    override fun onLost(network: Network) = routes.lost(network)

    @Suppress("DEPRECATION")
    private fun legacySsid(): String? =
        try {
            wifi.connectionInfo?.ssid.validSsid()
        } catch (_: SecurityException) {
            null
        }

    private fun String?.validSsid(): String? = takeUnless { it.isNullOrBlank() || it == UNKNOWN_SSID }
}
