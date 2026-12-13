package app.tvlink.app

import app.tvlink.link.createDeviceSelection
import app.tvlink.link.createDiscovery
import java.net.URI
import java.net.URISyntaxException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

fun createApp(services: PlatformServices): TvLinkApp {
    val ports = services.linkPorts()
    val scope = CoroutineScope(SupervisorJob() + services.dispatcher)
    return AppControl(
        services = services,
        scope = scope,
        controlLoop = ControlLoop(),
        discovery = createDiscovery(services.linkDiscoveryInput(), ports),
        selection = createDeviceSelection(ports, services.linkClock(), retryScope = scope),
        mediaServer = MediaHttpServer(),
        newController = ::SocketCastController,
        parseUrl = ::parseUrlAuthority,
    )
}

internal fun parseUrlAuthority(url: String): UrlAuthority? {
    val uri =
        try {
            URI(url)
        } catch (_: URISyntaxException) {
            return null
        }
    return UrlAuthority(uri.scheme, uri.host, uri.port, hasUserInfo = uri.rawUserInfo != null)
}
