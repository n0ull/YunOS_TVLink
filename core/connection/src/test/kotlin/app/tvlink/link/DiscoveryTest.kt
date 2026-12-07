package app.tvlink.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiscoveryTest {
    private class ScriptedInput : DiscoveryInput {
        var stoppedTimes = 0
        var failStart = false
        var failAwait = false
        val handles = mutableListOf<ScriptedHandle>()
        private var onCandidate: (RawCandidate) -> Unit = {}
        private var onMdnsFailed: () -> Unit = {}
        private var onFinished: () -> Unit = {}

        inner class ScriptedHandle : DiscoveryHandle {
            val exited = java.util.concurrent.CountDownLatch(1)

            override fun stop() {
                stoppedTimes++
            }

            override fun awaitStopped(timeoutMs: Long): Boolean {
                if (failAwait) throw IllegalStateException("scripted await failure")
                return exited.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }

        override fun start(
            onCandidate: (RawCandidate) -> Unit,
            onMdnsFailed: () -> Unit,
            onFinished: () -> Unit,
        ): DiscoveryHandle {
            if (failStart) throw IllegalStateException("scripted start failure")
            this.onCandidate = onCandidate
            this.onMdnsFailed = onMdnsFailed
            this.onFinished = onFinished
            val handle = ScriptedHandle()
            handles += handle
            return handle
        }

        fun releaseAllHandles() = handles.forEach { it.exited.countDown() }

        fun emit(candidate: RawCandidate) = onCandidate(candidate)

        fun failMdns() = onMdnsFailed()

        fun finish() = onFinished()
    }

    private fun available(networkId: String): WifiObservation.Available =
        WifiObservation.Available(
            networkId,
            WifiIdentity(address = "192.168.1.50", prefixLength = 24),
        )

    private fun candidate(
        ip: String,
        source: DiscoveredSource,
        name: String = "",
        ibVersion: String = "",
        originKey: String = "",
        projectionPort: Int = 0,
    ): RawCandidate =
        RawCandidate(
            ip = ip,
            name = name,
            source = source,
            ibVersion = ibVersion,
            originKey = originKey,
            projectionPort = projectionPort,
        )

    @Test
    fun startClearsPreviousCardsAndStopRetainsThem() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        input.emit(candidate("192.168.1.20", DiscoveredSource.SCAN, name = "TV"))
        assertEquals(1, discovery.state.value.devices.size)

        discovery.start()
        assertTrue(
            discovery.state.value.devices
                .isEmpty(),
        )
        assertTrue(discovery.state.value.scanning)

        input.emit(candidate("192.168.1.21", DiscoveredSource.SCAN, name = "TV2"))
        discovery.stop()
        assertFalse(discovery.state.value.scanning)
        assertEquals(
            listOf("192.168.1.21"),
            discovery.state.value.devices
                .map { it.ip },
        )

        // A late report from the stopped scan must not mutate the retained cards.
        input.emit(candidate("192.168.1.22", DiscoveredSource.SCAN, name = "Late"))
        assertEquals(
            listOf("192.168.1.21"),
            discovery.state.value.devices
                .map { it.ip },
        )
    }

    @Test
    fun directScanOutranksIbScanButKeepsItsVersion() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        input.emit(candidate("192.168.1.20", DiscoveredSource.IB_SCAN, ibVersion = "3.29"))
        input.emit(candidate("192.168.1.20", DiscoveredSource.SCAN, name = "TV"))
        input.emit(candidate("192.168.1.20", DiscoveredSource.IB_SCAN, ibVersion = "3.29"))

        val device =
            discovery.state.value.devices
                .single()
        assertEquals(DiscoveredSource.SCAN, device.source)
        assertEquals("TV", device.name)
        assertEquals("3.29", device.ibVersion)
    }

    @Test
    fun candidatesAreCappedAt256() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        repeat(300) { index ->
            input.emit(candidate("10.0.${index / 250}.${index % 250}", DiscoveredSource.SCAN))
        }
        assertEquals(256, discovery.state.value.devices.size)
    }

    @Test
    fun mdnsFailureIsReportedOnceForTheScan() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        input.failMdns()
        assertTrue(discovery.state.value.mdnsFailed)
        discovery.start()
        assertFalse(discovery.state.value.mdnsFailed)
    }

    @Test
    fun resolveRequiresTheCurrentScanId() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        input.emit(candidate("192.168.1.20", DiscoveredSource.SCAN, name = "TV"))
        val card =
            discovery.state.value.devices
                .single()

        assertNotNull(discovery.resolve(card.scanId, card.ip))
        assertNull(discovery.resolve(card.scanId + 1, card.ip))

        discovery.start()
        assertNull(discovery.resolve(card.scanId, card.ip))
    }

    @Test
    fun networkInvalidationClearsCandidatesAndLateReports() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        input.emit(candidate("192.168.1.20", DiscoveredSource.SCAN, name = "TV"))

        discovery.invalidateNetwork()

        assertFalse(discovery.state.value.scanning)
        assertTrue(
            discovery.state.value.devices
                .isEmpty(),
        )
        input.emit(candidate("192.168.1.21", DiscoveredSource.SCAN, name = "Late"))
        assertTrue(
            discovery.state.value.devices
                .isEmpty(),
        )
    }

    @Test
    fun lostThenAvailableRestartsAScanThatStartedWithoutIdentity() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        assertFalse(discovery.onWifiObservation(available("wifi-a")))

        discovery.start()
        assertTrue(discovery.onWifiObservation(WifiObservation.Lost("wifi-a")))
        assertFalse(discovery.state.value.scanning)

        // The automatic rescan after the loss starts with no current identity left.
        discovery.start()
        input.emit(candidate("192.168.1.20", DiscoveredSource.SCAN, name = "TV"))
        assertEquals(1, discovery.state.value.devices.size)

        // The new network's Available establishes a usable identity while that rescan is
        // still running, so DeviceLink restarts it instead of keeping the fallback scan.
        assertFalse(discovery.onWifiObservation(available("wifi-b")))
        assertEquals(3, input.handles.size)
        assertTrue(discovery.state.value.scanning)
        assertTrue(
            discovery.state.value.devices
                .isEmpty(),
        )

        // A repeated observation on the now-current network keeps the restarted scan.
        assertFalse(discovery.onWifiObservation(available("wifi-b")))
        assertEquals(3, input.handles.size)
    }

    @Test
    fun closeHonoursTheCallerTimeout() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()

        val report = discovery.close(200L)

        assertFalse(report.closed)
        assertEquals(CloseReport(closed = false, failedOwner = "DeviceLink", unsettled = 1), report)
        input.releaseAllHandles()
    }

    @Test
    fun mdnsSenderMovingAddressReplacesItsAnnouncementButKeepsDirectResult() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        input.emit(
            candidate(
                "192.168.1.20",
                DiscoveredSource.MDNS,
                name = "TV",
                originKey = "192.168.1.40",
                projectionPort = 13521,
            ),
        )
        input.emit(candidate("192.168.1.20", DiscoveredSource.SCAN, name = "TV"))
        // Same mDNS sender now announces a different address: its old card must disappear,
        // while the independent direct probe of the old address stays (without the hint).
        input.emit(
            candidate(
                "192.168.1.21",
                DiscoveredSource.MDNS,
                name = "TV",
                originKey = "192.168.1.40",
                projectionPort = 13521,
            ),
        )

        val devices = discovery.state.value.devices
        assertEquals(listOf("192.168.1.20", "192.168.1.21"), devices.map { it.ip })
        val direct = devices.first { it.ip == "192.168.1.20" }
        assertEquals(DiscoveredSource.SCAN, direct.source)
        assertEquals(0, direct.projectionPort)
        assertEquals(13521, devices.first { it.ip == "192.168.1.21" }.projectionPort)
    }

    @Test
    fun closeWaitsForWorkersToExitBeforeReportingSuccess() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        val reportHolder = arrayOfNulls<CloseReport>(1)
        val closer =
            Thread({ reportHolder[0] = discovery.close(5_000L) }).apply {
                isDaemon = true
                start()
            }
        Thread.sleep(200)
        assertTrue(closer.isAlive)

        input.releaseAllHandles()
        closer.join(3000)

        assertFalse(closer.isAlive)
        assertEquals(CloseReport(closed = true), reportHolder[0])
        assertEquals(reportHolder[0], discovery.close(5_000L))
    }

    @Test
    fun closeAfterStopWaitsForTheStoppedScanToo() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        input.emit(candidate("192.168.1.20", DiscoveredSource.SCAN, name = "TV"))
        discovery.stop()
        val reportHolder = arrayOfNulls<CloseReport>(1)
        val closer =
            Thread({ reportHolder[0] = discovery.close(5_000L) }).apply {
                isDaemon = true
                start()
            }
        Thread.sleep(200)
        assertTrue(closer.isAlive)
        input.releaseAllHandles()
        closer.join(3000)
        assertFalse(closer.isAlive)
        assertEquals(CloseReport(closed = true), reportHolder[0])
    }

    @Test
    fun closeAfterRestartWaitsForBothScans() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        discovery.start()
        assertEquals(2, input.handles.size)
        val reportHolder = arrayOfNulls<CloseReport>(1)
        val closer =
            Thread({ reportHolder[0] = discovery.close(5_000L) }).apply {
                isDaemon = true
                start()
            }
        Thread.sleep(200)
        assertTrue(closer.isAlive)
        // Releasing only the current scan must not let close report success:
        // the replaced scan's workers are still running.
        input.handles[1].exited.countDown()
        Thread.sleep(200)
        assertTrue(closer.isAlive)
        input.handles[0].exited.countDown()
        closer.join(3000)
        assertFalse(closer.isAlive)
        assertEquals(CloseReport(closed = true), reportHolder[0])
    }

    @Test
    fun aStartFailureDoesNotHangClose() {
        val input = ScriptedInput().apply { failStart = true }
        val discovery = Discovery(input)
        discovery.start()
        assertFalse(discovery.state.value.scanning)

        val reportHolder = arrayOfNulls<CloseReport>(1)
        val closer =
            Thread({ reportHolder[0] = discovery.close(5_000L) }).apply {
                isDaemon = true
                start()
            }
        closer.join(3000)
        assertFalse(closer.isAlive)
        assertEquals(CloseReport(closed = true), reportHolder[0])
    }

    @Test
    fun anAwaitFailureReportsFailedAndIsSharedByLaterClose() {
        val input = ScriptedInput().apply { failAwait = true }
        val discovery = Discovery(input)
        discovery.start()

        val reportHolder = arrayOfNulls<CloseReport>(1)
        val closer =
            Thread({ reportHolder[0] = discovery.close(5_000L) }).apply {
                isDaemon = true
                start()
            }
        closer.join(3000)
        assertFalse(closer.isAlive)
        assertFalse(reportHolder[0]?.closed ?: true)
        assertEquals(reportHolder[0], discovery.close(5_000L))
    }

    @Test
    fun finishStopsScanningButRetainsCards() {
        val input = ScriptedInput()
        val discovery = Discovery(input)
        discovery.start()
        input.emit(candidate("192.168.1.20", DiscoveredSource.SCAN, name = "TV"))
        input.finish()
        assertFalse(discovery.state.value.scanning)
        assertEquals(1, discovery.state.value.devices.size)
    }
}
