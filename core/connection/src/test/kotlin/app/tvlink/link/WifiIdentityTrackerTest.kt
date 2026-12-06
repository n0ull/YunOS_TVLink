package app.tvlink.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WifiIdentityTrackerTest {
    @Test
    fun repeatedCapabilityUpdatesForSameNetworkAreNotRouteChanges() {
        val tracker = WifiIdentityTracker()
        val identity = WifiIdentity(address = "192.168.1.50", prefixLength = 24, ssid = null)

        assertEquals(NetworkEvent.WifiChanged(ssid = null), tracker.onAvailable(identity))
        assertNull(tracker.onAvailable(identity))
        assertNull(tracker.onAvailable(identity.copy()))
    }

    @Test
    fun addressOrPrefixChangeIsARouteChange() {
        val tracker = WifiIdentityTracker()
        val first = WifiIdentity(address = "192.168.1.50", prefixLength = 24)
        tracker.onAvailable(first)

        assertEquals(
            NetworkEvent.WifiChanged(ssid = null),
            tracker.onAvailable(first.copy(prefixLength = 16)),
        )
        assertEquals(
            NetworkEvent.WifiChanged(ssid = null),
            tracker.onAvailable(first.copy(address = "192.168.2.50", prefixLength = 16)),
        )
    }

    @Test
    fun lossIsReportedOnce() {
        val tracker = WifiIdentityTracker()
        assertNull(tracker.onLost())

        tracker.onAvailable(WifiIdentity(address = "192.168.1.50", prefixLength = 24))
        assertEquals(NetworkEvent.WifiLost, tracker.onLost())
        assertNull(tracker.onLost())
        assertNull(tracker.current())
    }
}
