package app.tvlink.platform

import app.tvlink.discovery.Discovery

internal expect fun platformDiscovery(onWifiRouteInvalidated: () -> Unit): Discovery
