package app.tvlink.host

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import app.tvlink.app.HistoryStorage
import app.tvlink.app.PlatformServices
import app.tvlink.link.DiscoveryInput
import app.tvlink.link.LanAddress
import app.tvlink.link.MonotonicClock
import app.tvlink.link.NetworkEvent
import app.tvlink.link.SocketDiscovery
import app.tvlink.link.SystemMonotonicClock
import app.tvlink.link.WifiIdentity
import app.tvlink.link.WifiIdentityTracker
import java.io.File
import java.net.Inet4Address
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Android platform boundary: real socket discovery over the actual Wi-Fi subnet,
 * system clock, and connectivity callbacks reduced to true route changes.
 */
class AndroidPlatformServices(
    context: Context,
) : PlatformServices {
    private val appContext = context.applicationContext
    private val connectivity =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiTracker = WifiIdentityTracker()
    private val wifiNetworks = mutableSetOf<Network>()

    @Volatile
    private var wifiIdentity: WifiIdentity? = initialWifiIdentity()

    init {
        // Seed the tracker with the already-active network so the first callback for the
        // same network is not mistaken for a route change.
        wifiIdentity?.let { wifiTracker.onAvailable(it) }
    }

    override val clock: MonotonicClock = SystemMonotonicClock
    override val historyStorage: HistoryStorage =
        AndroidHistoryStorage { File(appContext.filesDir, "history.properties") }

    /** The build version from the installed package; the settings page shows it verbatim. */
    override val appVersion: String =
        runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull().orEmpty()

    /**
     * Direct Vibrator use on purpose: Compose haptic feedback obeys the system touch-feedback
     * toggle and can be silently swallowed, while key vibration must always fire (real-device
     * regression). A haptics failure must never break the key path, hence runCatching.
     */
    @Suppress("DEPRECATION") // Legacy vibrate(long) is the pre-API-26 path.
    override val keyVibrate: () -> Unit = {
        runCatching {
            val vibrator =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
                } else {
                    appContext.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                }
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                    vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
                }

                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                    vibrator.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
                }

                else -> {
                    vibrator.vibrate(40)
                }
            }
        }
    }

    override val discoveryInput: DiscoveryInput =
        SocketDiscovery(
            localAddress = {
                val identityAddress = wifiIdentity?.address
                if (identityAddress != null) {
                    runCatching { Inet4Address.getByName(identityAddress) as? Inet4Address }.getOrNull()
                        ?: LanAddress.local()
                } else {
                    LanAddress.local()
                }
            },
            // Null while the Wi-Fi link properties are unknown: discovery then runs mDNS only
            // instead of guessing a /24 sweep on whatever interface happens to be first.
            prefixLength = { wifiIdentity?.prefixLength },
        )

    @Suppress("InjectDispatcher") // The host is the composition root; the IO dispatcher is chosen here.
    override val dispatcher: CoroutineDispatcher = Dispatchers.IO

    override val networkEvents: Flow<NetworkEvent> =
        callbackFlow {
            val callback =
                object : ConnectivityManager.NetworkCallback() {
                    // SSID is deliberately not read here: it needs location permission and may be
                    // unavailable; route identity here is local address + prefix + network loss.
                    override fun onLost(network: Network) {
                        if (!wifiNetworks.remove(network)) return
                        val event = wifiTracker.onLost()
                        wifiIdentity = null
                        if (event != null) trySend(event)
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        capabilities: NetworkCapabilities,
                    ) {
                        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                            wifiNetworks += network
                            publishIdentity(connectivity.getLinkProperties(network)) { trySend(it) }
                        }
                    }

                    override fun onLinkPropertiesChanged(
                        network: Network,
                        linkProperties: LinkProperties,
                    ) {
                        val isWifi =
                            connectivity
                                .getNetworkCapabilities(network)
                                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                        if (isWifi) {
                            wifiNetworks += network
                            publishIdentity(linkProperties) { trySend(it) }
                        }
                    }
                }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                connectivity.registerDefaultNetworkCallback(callback)
            } else {
                val request =
                    NetworkRequest
                        .Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .build()
                connectivity.registerNetworkCallback(request, callback)
            }
            awaitClose { connectivity.unregisterNetworkCallback(callback) }
        }

    private fun publishIdentity(
        linkProperties: LinkProperties?,
        send: (NetworkEvent) -> Unit,
    ) {
        val identity = identityFrom(linkProperties)
        val event = wifiTracker.onAvailable(identity)
        wifiIdentity = wifiTracker.current()
        if (event != null) send(event)
    }

    private fun initialWifiIdentity(): WifiIdentity? {
        val activeNetwork = connectivity.activeNetwork ?: return null
        val isWifi =
            connectivity
                .getNetworkCapabilities(activeNetwork)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        if (!isWifi) return null
        wifiNetworks += activeNetwork
        val identity = identityFrom(connectivity.getLinkProperties(activeNetwork))
        return identity.takeIf { it.address != null }
    }

    private fun identityFrom(linkProperties: LinkProperties?): WifiIdentity {
        val ipv4Link: LinkAddress? =
            linkProperties?.linkAddresses?.firstOrNull { it.address is Inet4Address }
        return WifiIdentity(
            address = ipv4Link?.address?.hostAddress,
            prefixLength = ipv4Link?.prefixLength,
        )
    }
}
