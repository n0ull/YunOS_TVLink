package app.tvlink.link

/**
 * The live route of the currently accepted IDC session, delivered by DeviceLink to cast:
 * the selection and session it belongs to, the logical target IP, the actual local/remote
 * socket addresses in canonical text form, the remote address family, and the TV-reported
 * cast control port (0 when the TV reported none). It is only handed out while that exact
 * session is the current, open one; reselection, disconnect, Wi-Fi loss and session death
 * invalidate it immediately by replacing the current session.
 *
 * [localHost]/[remoteHost] are canonical (zone stripped) for source checks and URLs given
 * to the TV; [localBindHost]/[remoteDialHost] keep an IPv6 `%zone` for binding/dialing a
 * link-local peer on the right interface, defaulting to the canonical hosts when no
 * session captured a zone.
 */
data class EffectiveRoute(
    val selectionId: Long,
    val idcSessionId: Long,
    val targetIp: String,
    val localHost: String,
    val remoteHost: String,
    val isIpv6: Boolean,
    val projectionPort: Int = 0,
    val localBindHost: String = localHost,
    val remoteDialHost: String = remoteHost,
)
