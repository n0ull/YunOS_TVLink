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
import app.tvlink.app.CastCache
import app.tvlink.app.FileCastCache
import app.tvlink.app.HistoryStorage
import app.tvlink.app.MediaPicker
import app.tvlink.app.PlatformServices
import app.tvlink.app.ScreenshotImages
import app.tvlink.link.MonotonicClock
import app.tvlink.link.SystemMonotonicClock
import app.tvlink.link.WifiIdentity
import app.tvlink.link.WifiObservation
import java.io.File
import java.net.Inet4Address
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Android platform boundary: system clock, history file, and raw Wi-Fi network
 * observations. DeviceLink owns the one valid Wi-Fi identity and assembles production
 * discovery from it; this host only reports what the system observes, tagged with the
 * system identity of each network so handovers stay detectable when the SSID is missing.
 */
class AndroidPlatformServices(
    context: Context,
) : PlatformServices {
    private val appContext = context.applicationContext
    private val connectivity =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /** Wi-Fi networks this host has observed; only their loss is reported as a Wi-Fi loss. */
    private val wifiNetworks = WifiNetworkTracker()

    /** A Wi-Fi network present at construction, replayed first so a handover before collection is not lost. */
    private val initialObservation: WifiObservation.Available? = initialWifiObservation()

    override val clock: MonotonicClock = SystemMonotonicClock
    override val screenshotImages: ScreenshotImages = AndroidScreenshotImages(appContext)

    /** SAF cast picker; the cast panel drives its activity contract (see AndroidCastMedia). */
    val androidMediaPicker: AndroidMediaPicker = AndroidMediaPicker(appContext)

    override val mediaPicker: MediaPicker
        get() = androidMediaPicker

    /** Cast copies live under `cacheDir/cast/`, cleared on every app start by the app. */
    override val castCache: CastCache = FileCastCache(File(appContext.cacheDir, "cast"))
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

    @Suppress("InjectDispatcher") // The host is the composition root; the IO dispatcher is chosen here.
    override val dispatcher: CoroutineDispatcher = Dispatchers.IO

    override val wifiObservations: Flow<WifiObservation> =
        callbackFlow {
            initialObservation?.let { trySend(it) }
            val callback =
                object : ConnectivityManager.NetworkCallback() {
                    // SSID is deliberately not read here: it needs location permission and may be
                    // unavailable. The system network handle plus local address and prefix are
                    // the identity DeviceLink merges, so a repeated address/prefix with a
                    // missing SSID still counts as a different network when the handle changes.
                    override fun onAvailable(network: Network) {
                        if (wifiNetworks.onAvailable(networkId(network), isWifi(network))) {
                            trySend(availableObservation(network, connectivity.getLinkProperties(network)))
                        }
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        capabilities: NetworkCapabilities,
                    ) {
                        val isWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        if (wifiNetworks.onAvailable(networkId(network), isWifi)) {
                            trySend(availableObservation(network, connectivity.getLinkProperties(network)))
                        }
                    }

                    override fun onLinkPropertiesChanged(
                        network: Network,
                        linkProperties: LinkProperties,
                    ) {
                        if (wifiNetworks.onAvailable(networkId(network), isWifi(network))) {
                            trySend(availableObservation(network, linkProperties))
                        }
                    }

                    override fun onLost(network: Network) {
                        val lostId = networkId(network)
                        if (wifiNetworks.onLost(lostId)) {
                            trySend(WifiObservation.Lost(lostId))
                        }
                    }
                }
            // One Wi-Fi-only request on every API level: the default-network callback would
            // miss Wi-Fi changes whenever mobile data or a VPN is the default network.
            val request =
                NetworkRequest
                    .Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
            connectivity.registerNetworkCallback(request, callback)
            awaitClose { connectivity.unregisterNetworkCallback(callback) }
        }

    private fun availableObservation(
        network: Network,
        linkProperties: LinkProperties?,
    ): WifiObservation.Available = WifiObservation.Available(networkId(network), identityFrom(linkProperties))

    private fun isWifi(network: Network): Boolean =
        connectivity
            .getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

    private fun networkId(network: Network): String = network.networkHandle.toString()

    @Suppress("DEPRECATION") // allNetworks is the only way to snapshot a non-default Wi-Fi network.
    private fun initialWifiObservation(): WifiObservation.Available? {
        // Any current Wi-Fi network counts, not only the default/active one.
        val wifiNetwork = connectivity.allNetworks.firstOrNull { isWifi(it) } ?: return null
        wifiNetworks.seedWifi(networkId(wifiNetwork))
        return availableObservation(wifiNetwork, connectivity.getLinkProperties(wifiNetwork))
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

/**
 * Wi-Fi networks observed by the host, by system network id. System callbacks arrive on
 * binder threads, so every decision is synchronized. A network is recorded only when it
 * was observed as Wi-Fi, hence a loss is reported exactly for those networks and never
 * for mobile-data or VPN networks that were never Wi-Fi.
 */
internal class WifiNetworkTracker {
    private val wifiNetworkIds = mutableSetOf<String>()

    /** Records [networkId] when [isWifi]; returns whether the caller should emit it. */
    @Synchronized
    fun onAvailable(
        networkId: String,
        isWifi: Boolean,
    ): Boolean {
        if (!isWifi) return false
        wifiNetworkIds += networkId
        return true
    }

    /** Seeds a network already known to be Wi-Fi (the construction-time snapshot). */
    @Synchronized
    fun seedWifi(networkId: String) {
        wifiNetworkIds += networkId
    }

    /** Returns true exactly once when a previously observed Wi-Fi network is lost. */
    @Synchronized
    fun onLost(networkId: String): Boolean = wifiNetworkIds.remove(networkId)
}
