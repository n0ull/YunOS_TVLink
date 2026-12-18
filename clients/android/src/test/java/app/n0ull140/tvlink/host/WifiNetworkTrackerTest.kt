package app.n0ull140.tvlink.host

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WifiNetworkTrackerTest {
    @Test
    fun aLossForANetworkNeverObservedAsWifiIsFiltered() {
        val tracker = WifiNetworkTracker()

        assertFalse(tracker.onAvailable("cell-1", isWifi = false))
        assertFalse(tracker.onLost("cell-1"))
    }

    @Test
    fun aLossForAnObservedWifiNetworkIsReportedExactlyOnce() {
        val tracker = WifiNetworkTracker()

        assertTrue(tracker.onAvailable("wifi-1", isWifi = true))
        assertTrue(tracker.onLost("wifi-1"))
        assertFalse(tracker.onLost("wifi-1"))
    }

    @Test
    fun aSeededWifiNetworkReportsItsLaterLoss() {
        val tracker = WifiNetworkTracker()
        tracker.seedWifi("wifi-1")

        assertTrue(tracker.onLost("wifi-1"))
        assertFalse(tracker.onLost("cell-1"))
    }
}
