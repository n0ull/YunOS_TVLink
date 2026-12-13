package app.tvlink.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidDiscoveryTest {
    private fun available(
        networkId: String,
        identity: WifiIdentity,
    ): WifiObservation.Available = WifiObservation.Available(networkId, identity)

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
