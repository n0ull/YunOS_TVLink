package app.tvlink.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WifiIdentityTrackerTest {
    private fun identity(
        address: String? = "192.168.1.50",
        prefixLength: Int? = 24,
        ssid: String? = null,
    ): WifiIdentity = WifiIdentity(address = address, prefixLength = prefixLength, ssid = ssid)

    private fun available(
        networkId: String,
        identity: WifiIdentity = identity(),
    ): WifiObservation.Available = WifiObservation.Available(networkId, identity)

    @Test
    fun firstObservationEstablishesTheCurrentNetworkWithoutInvalidation() {
        val tracker = WifiIdentityTracker()

        assertFalse(tracker.onObservation(available("wifi-a")))
        assertEquals("wifi-a", tracker.currentNetworkId())
        assertEquals(identity(), tracker.current())
    }

    @Test
    fun repeatedObservationsFromTheSameNetworkAreDuplicates() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a"))

        assertFalse(tracker.onObservation(available("wifi-a")))
        assertFalse(tracker.onObservation(available("wifi-a", identity())))
        assertEquals("wifi-a", tracker.currentNetworkId())
    }

    @Test
    fun fillingInUnknownFieldsOfTheSameNetworkIsNotARouteChange() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a", WifiIdentity()))

        assertFalse(tracker.onObservation(available("wifi-a")))
        assertEquals(identity(), tracker.current())
    }

    @Test
    fun addressChangeWithinTheSameNetworkInvalidatesOnce() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a"))

        assertTrue(tracker.onObservation(available("wifi-a", identity(address = "192.168.2.50"))))
        assertFalse(tracker.onObservation(available("wifi-a", identity(address = "192.168.2.50"))))
        assertEquals("192.168.2.50", tracker.current()?.address)
    }

    @Test
    fun prefixChangeWithinTheSameNetworkInvalidatesOnce() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a"))

        assertTrue(tracker.onObservation(available("wifi-a", identity(prefixLength = 16))))
        assertFalse(tracker.onObservation(available("wifi-a", identity(prefixLength = 16))))
    }

    @Test
    fun missingSsidNeverOverwritesAKnownSsid() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a", identity(ssid = "home")))

        assertFalse(tracker.onObservation(available("wifi-a", identity(ssid = null))))
        assertEquals("home", tracker.current()?.ssid)
    }

    @Test
    fun learningTheSsidOfTheSameNetworkIsNotARouteChangeButChangingItIs() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a", identity(ssid = null)))

        assertFalse(tracker.onObservation(available("wifi-a", identity(ssid = "home"))))
        assertTrue(tracker.onObservation(available("wifi-a", identity(ssid = "other"))))
        assertEquals("other", tracker.current()?.ssid)
    }

    @Test
    fun networkSwitchWithSameAddressPrefixAndMissingSsidInvalidates() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a", identity(ssid = null)))

        assertTrue(tracker.onObservation(available("wifi-b", identity(ssid = null))))
        assertEquals("wifi-b", tracker.currentNetworkId())
        assertEquals(identity(ssid = null), tracker.current())
    }

    @Test
    fun lateObservationFromASupersededNetworkIsDiscarded() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a"))
        tracker.onObservation(available("wifi-b"))

        assertFalse(tracker.onObservation(available("wifi-a", identity(address = "192.168.9.50"))))
        assertEquals("wifi-b", tracker.currentNetworkId())
        assertEquals(identity(), tracker.current())

        assertFalse(tracker.onObservation(WifiObservation.Lost("wifi-a")))
        assertEquals("wifi-b", tracker.currentNetworkId())
    }

    @Test
    fun lossOfTheCurrentNetworkInvalidatesOnceAndTheNextNetworkEstablishesSilently() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a"))

        assertTrue(tracker.onObservation(WifiObservation.Lost("wifi-a")))
        assertNull(tracker.currentNetworkId())
        assertNull(tracker.current())
        assertFalse(tracker.onObservation(WifiObservation.Lost("wifi-a")))

        assertFalse(tracker.onObservation(available("wifi-b")))
        assertEquals("wifi-b", tracker.currentNetworkId())
    }

    @Test
    fun lateObservationFromALostNetworkIsDiscarded() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a"))
        tracker.onObservation(WifiObservation.Lost("wifi-a"))

        assertFalse(tracker.onObservation(available("wifi-a")))
        assertNull(tracker.currentNetworkId())

        assertFalse(tracker.onObservation(available("wifi-b")))
        assertEquals("wifi-b", tracker.currentNetworkId())
    }

    @Test
    fun losingTheCurrentNetworkFallsBackToTheNewestStillLiveNetwork() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(available("wifi-a", identity(address = "192.168.1.50")))
        tracker.onObservation(available("wifi-b", identity(address = "192.168.2.50")))

        assertTrue(tracker.onObservation(WifiObservation.Lost("wifi-b")))
        assertEquals("wifi-a", tracker.currentNetworkId())
        assertEquals("192.168.1.50", tracker.current()?.address)

        assertTrue(tracker.onObservation(WifiObservation.Lost("wifi-a")))
        assertNull(tracker.currentNetworkId())
    }

    @Test
    fun productionDiscoveryUsesTheTrackerAddressAndPrefix() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(
            available(
                "wifi-a",
                WifiIdentity(address = "10.0.0.1", prefixLength = 30),
            ),
        )
        val probedWith = mutableListOf<Pair<String, Int>>()
        val finished = java.util.concurrent.CountDownLatch(1)
        val discovery =
            productionDiscoveryInput(tracker, ConnectionPorts(idcDetect = 1, ib = 1)).apply {
                mdnsDiscoverer = { _, _, _ -> }
                probeHostsProvider = { address, prefix ->
                    synchronized(probedWith) { probedWith += address.hostAddress to prefix }
                    emptyList()
                }
            }

        val handle = discovery.start(onCandidate = { }, onMdnsFailed = { }, onFinished = { finished.countDown() })
        assertTrue(finished.await(3, java.util.concurrent.TimeUnit.SECONDS))
        handle.stop()

        val observed = synchronized(probedWith) { probedWith.toList() }
        assertEquals(listOf("10.0.0.1" to 30), observed)
    }

    @Test
    fun productionDiscoveryWithoutAKnownPrefixSkipsTheSubnetSweep() {
        val tracker = WifiIdentityTracker()
        tracker.onObservation(
            available(
                "wifi-a",
                WifiIdentity(address = "10.0.0.1", prefixLength = null),
            ),
        )
        val probedWith = mutableListOf<Pair<String?, Int>>()
        val finished = java.util.concurrent.CountDownLatch(1)
        val discovery =
            productionDiscoveryInput(tracker, ConnectionPorts(idcDetect = 1, ib = 1)).apply {
                mdnsDiscoverer = { _, _, _ -> }
                probeHostsProvider = { address, prefix ->
                    synchronized(probedWith) { probedWith += address.hostAddress to prefix }
                    emptyList()
                }
            }

        val handle = discovery.start(onCandidate = { }, onMdnsFailed = { }, onFinished = { finished.countDown() })
        assertTrue(finished.await(3, java.util.concurrent.TimeUnit.SECONDS))
        handle.stop()

        val observed = synchronized(probedWith) { probedWith.toList() }
        assertEquals(emptyList(), observed)
        assertEquals("10.0.0.1", tracker.current()?.address)
        assertNull(tracker.current()?.prefixLength)
    }
}
