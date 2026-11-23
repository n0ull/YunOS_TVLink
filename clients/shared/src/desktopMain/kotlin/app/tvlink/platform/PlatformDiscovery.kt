package app.tvlink.platform

import app.tvlink.discovery.Discovery

internal actual fun platformDiscovery(onWifiRouteInvalidated: () -> Unit): Discovery = Discovery()
