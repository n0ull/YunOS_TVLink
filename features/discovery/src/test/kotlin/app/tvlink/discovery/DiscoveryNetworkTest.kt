package app.tvlink.discovery

import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class DiscoveryNetworkTest {
    @Test
    fun losingWifiRevokesCandidatesAndLateResultsEvenWhenTheSameSubnetReturns() {
        val fixture = WifiDiscovery()
        val discovery = fixture.discovery
        val subnet = subnet("192.0.2.2", 24)
        val firstPublished = CountDownLatch(1)
        val allowLateReport = CountDownLatch(1)
        val lateReported = CountDownLatch(1)
        val releaseOldWorker = CountDownLatch(1)
        val secondPublished = CountDownLatch(1)
        val searches = AtomicInteger()
        val observation = Mdns.MdnsDevice(ip = "192.0.2.1", name = "before loss")
        discovery.mdnsProber = { _, _, report ->
            if (searches.incrementAndGet() == 1) {
                report(observation)
                firstPublished.countDown()
                awaitIgnoringInterrupts(allowLateReport)
                report(observation.copy(ip = "192.0.2.3", name = "late result"))
                lateReported.countDown()
                awaitIgnoringInterrupts(releaseOldWorker)
            } else {
                report(observation.copy(name = "after recovery"))
                secondPublished.countDown()
            }
        }
        try {
            fixture.routes.available("original network")
            fixture.routes.linkProperties("original network", subnet)
            discovery.start(scanSubnet = false)
            assertTrue(firstPublished.await(5, TimeUnit.SECONDS))
            val old =
                discovery.state.value.devices
                    .single()
            assertNotNull(discovery.resolve(old))

            fixture.routes.lost("original network")
            assertFalse(discovery.state.value.isScanning)
            assertTrue(
                discovery.state.value.devices
                    .isEmpty(),
            )
            assertNull(discovery.resolve(old))

            allowLateReport.countDown()
            assertTrue(lateReported.await(5, TimeUnit.SECONDS))
            assertTrue(
                discovery.state.value.devices
                    .isEmpty(),
                "lost Wi-Fi repopulated candidates before another search",
            )

            fixture.routes.available("recovered network")
            discovery.start(scanSubnet = false)
            fixture.routes.linkProperties("recovered network", subnet)
            assertFalse(secondPublished.await(150, TimeUnit.MILLISECONDS), "old worker is still in its scan slot")
            releaseOldWorker.countDown()
            assertTrue(secondPublished.await(5, TimeUnit.SECONDS))
            val fresh =
                discovery.state.value.devices
                    .single()
            assertEquals("after recovery", discovery.resolve(fresh)?.name)
            assertNull(discovery.resolve(old), "old card must stay invalid even at the same address")
        } finally {
            allowLateReport.countDown()
            releaseOldWorker.countDown()
            discovery.destroy()
            awaitScan(discovery)
        }
    }

    @Test
    fun stopAndRepeatedWifiReportsPreserveCandidatesUntilAKnownSsidChanges() {
        val fixture = WifiDiscovery()
        val discovery = fixture.discovery
        val subnet = subnet("192.0.2.3", 29)
        val published = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        discovery.mdnsProber = { _, _, report ->
            report(Mdns.MdnsDevice(ip = "192.0.2.2"))
            published.countDown()
            awaitIgnoringInterrupts(releaseWorker)
        }
        try {
            fixture.routes.available("wifi")
            fixture.routes.capabilities("wifi", "Home")
            fixture.routes.linkProperties("wifi", subnet)
            discovery.start(scanSubnet = false)
            assertTrue(published.await(5, TimeUnit.SECONDS))
            val candidate =
                discovery.state.value.devices
                    .single()
            discovery.stop()
            assertFalse(discovery.state.value.isScanning)
            assertNotNull(discovery.resolve(candidate))

            fixture.routes.available("wifi")
            fixture.routes.capabilities("wifi", "Home")
            fixture.routes.linkProperties("wifi", subnet)
            fixture.routes.capabilities("wifi", null)
            assertNotNull(discovery.resolve(candidate))

            fixture.routes.capabilities("wifi", "Hotspot")
            assertTrue(
                discovery.state.value.devices
                    .isEmpty(),
            )
            assertNull(discovery.resolve(candidate))
        } finally {
            releaseWorker.countDown()
            discovery.destroy()
            awaitScan(discovery)
        }
    }

    @Test
    fun probesUseTheObservedWifiPrefixAndExistingHostBudget() {
        val fixture = WifiDiscovery()
        val discovery = fixture.discovery
        val probed = ConcurrentHashMap.newKeySet<String>()
        val mdnsAddresses = mutableListOf<Inet4Address?>()
        discovery.mdnsProber = { _, address, report ->
            mdnsAddresses.add(address)
            report(Mdns.MdnsDevice(ip = "192.0.2.1"))
        }
        discovery.hostProber = { ip, _ -> probed.add(ip) }
        try {
            fixture.routes.available("home")
            fixture.routes.capabilities("home", "Home")
            val smaller = subnet("192.0.2.18", 29)
            fixture.routes.linkProperties("home", smaller)
            discovery.start()
            awaitScan(discovery)
            assertEquals(setOf("192.0.2.17", "192.0.2.19", "192.0.2.20", "192.0.2.21", "192.0.2.22"), probed)
            assertEquals(listOf<Inet4Address?>(smaller.address), mdnsAddresses)

            probed.clear()
            fixture.routes.available("hotspot")
            val larger = subnet("192.0.3.0", 23)
            fixture.routes.linkProperties("hotspot", larger)
            fixture.routes.capabilities("hotspot", "Hotspot")
            discovery.start()
            awaitScan(discovery)
            assertEquals(254, probed.size)
            assertTrue("192.0.2.255" in probed)
            assertTrue("192.0.3.1" in probed)
            assertTrue(probed.all { it.startsWith("192.0.2.") || it.startsWith("192.0.3.") })
            assertFalse("192.0.3.0" in probed)
            assertEquals(listOf<Inet4Address?>(smaller.address, larger.address), mdnsAddresses)
            val candidate =
                discovery.state.value.devices
                    .single()
            fixture.routes.lost("home")
            assertNotNull(discovery.resolve(candidate))
        } finally {
            discovery.destroy()
            awaitScan(discovery)
        }
    }

    @Test
    fun bringingUpWifiInvalidatesFallbackCandidatesAndCloseUnsubscribes() {
        val fixture = WifiDiscovery()
        val discovery = fixture.discovery
        val mdnsCalls = AtomicInteger()
        discovery.mdnsProber = { _, address, report ->
            assertNull(address)
            mdnsCalls.incrementAndGet()
            report(Mdns.MdnsDevice(ip = "192.0.2.1"))
        }
        val subnetCalls = AtomicInteger()
        discovery.hostProber = { _, _ -> subnetCalls.incrementAndGet() }
        try {
            discovery.start()
            awaitScan(discovery)
            val fallback =
                discovery.state.value.devices
                    .single()
            assertEquals(1, mdnsCalls.get())
            assertEquals(0, subnetCalls.get())

            fixture.routes.available("wifi with no IPv4 yet")
            assertNull(discovery.resolve(fallback))
            discovery.start()
            awaitScan(discovery)
            assertEquals(1, mdnsCalls.get(), "no default-interface scan while waiting for the Wi-Fi link snapshot")
            assertEquals(0, subnetCalls.get())

            discovery.destroy()
            discovery.destroy()
            assertEquals(1, fixture.unregistered)
            fixture.routes.lost("wifi with no IPv4 yet")
            discovery.start()
            assertFalse(discovery.state.value.isScanning)
        } finally {
            discovery.destroy()
            awaitScan(discovery)
        }
    }

    private class WifiDiscovery {
        lateinit var routes: WifiDiscoveryRoutes<String>
            private set
        var unregistered = 0
            private set
        val discovery =
            Discovery { update ->
                routes = WifiDiscoveryRoutes(update)
                AutoCloseable { unregistered++ }
            }
    }

    private fun subnet(
        address: String,
        prefixLength: Int,
    ) = DiscoverySubnet(InetAddress.getByName(address) as Inet4Address, prefixLength)

    private fun awaitScan(discovery: Discovery) = runBlocking { withTimeout(5_000) { discovery.awaitStopped() } }

    private fun awaitIgnoringInterrupts(latch: CountDownLatch) {
        while (true) {
            try {
                assertTrue(latch.await(5, TimeUnit.SECONDS), "scan worker was not released")
                return
            } catch (_: InterruptedException) {
                // The test delivers a result after cancellation and controls when the worker can exit.
            }
        }
    }
}
