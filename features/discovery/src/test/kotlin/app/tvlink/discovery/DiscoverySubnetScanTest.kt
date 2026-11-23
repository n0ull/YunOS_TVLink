package app.tvlink.discovery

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

/**
 * 回归测试:e7940d2 把子网扫描池的 shutdown() 误改为 shutdownNow()。
 * submitProbes 只是把 254 个探测任务「入队」(pool.execute 非阻塞),
 * finally 随即执行 shutdownNow() —— 未启动的排队任务被直接丢弃,
 * /24 主动扫描实际只覆盖前 ~24 个地址,其余网段的电视永远扫不到。
 */
class DiscoverySubnetScanTest {
    @Test
    @Suppress("FunctionNaming") // 反引号测试命名
    fun `subnet scan probes every host in the slash24`() {
        val self = localLanAddress()?.hostAddress ?: error("test host has no LAN address")
        val prefix = self.substringBeforeLast('.')
        val expected = (1..254).map { "$prefix.$it" }.filter { it != self }.toSet()

        val probed = ConcurrentHashMap.newKeySet<String>()
        val d = Discovery()
        d.hostProber = { ip, _ -> probed.add(ip) } // 无网络假探测,秒回
        d.start(scanSubnet = true)

        val deadline = System.currentTimeMillis() + 15_000
        while (d.state.value.isScanning && System.currentTimeMillis() < deadline) Thread.sleep(25)
        assertFalse(d.state.value.isScanning, "scan did not finish within 15s")
        assertEquals(expected, probed)
    }

    @Test
    @Suppress("FunctionNaming") // 反引号测试命名
    fun `stop cancels a running subnet scan promptly`() {
        val probesStarted = CountDownLatch(24)
        val probesExited = CountDownLatch(24)
        val runningProbes = AtomicInteger()
        val interruptedProbes = AtomicInteger()
        val d = Discovery()
        d.hostProber = { _, _ ->
            runningProbes.incrementAndGet()
            probesStarted.countDown()
            try {
                Thread.sleep(10_000) // 可被中断的慢探测
            } catch (_: InterruptedException) {
                interruptedProbes.incrementAndGet()
            } finally {
                runningProbes.decrementAndGet()
                probesExited.countDown()
            }
        }

        try {
            d.start(scanSubnet = true)
            assertTrue(probesStarted.await(5, TimeUnit.SECONDS), "subnet probe workers did not start")

            d.stop()

            assertTrue(probesExited.await(3, TimeUnit.SECONDS), "running host probes did not exit after stop()")
            assertEquals(0, runningProbes.get(), "host probes still running after stop()")
            assertEquals(24, interruptedProbes.get(), "host probes were not interrupted by stop()")
        } finally {
            d.stop()
        }
    }

    @Test
    fun restartWaitsForTheOldScanWorkersToExit() {
        val firstStarted = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val finishFirst = CountDownLatch(1)
        val finishSecond = CountDownLatch(1)
        val firstJoined = CountDownLatch(1)
        val d = Discovery()
        d.mdnsProber = { _, _, _ -> }
        d.joinFinished = { epoch -> if (epoch == 1) firstJoined.countDown() }
        d.hostProber = { _, epoch ->
            when (epoch) {
                1 -> {
                    firstStarted.countDown()
                    awaitIgnoringInterrupts(finishFirst)
                }

                2 -> {
                    secondStarted.countDown()
                    awaitIgnoringInterrupts(finishSecond)
                }
            }
        }

        try {
            d.start(scanSubnet = true)
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            assertTrue(d.state.value.isScanning)

            d.start(scanSubnet = true)
            assertFalse(secondStarted.await(250, TimeUnit.MILLISECONDS), "restart allocated a second worker group")
            finishFirst.countDown()
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))

            assertTrue(firstJoined.await(5, TimeUnit.SECONDS))
            assertTrue(d.state.value.isScanning, "old scan completion finished the restarted scan")

            finishSecond.countDown()
            val deadline = System.currentTimeMillis() + 5_000
            while (d.state.value.isScanning && System.currentTimeMillis() < deadline) Thread.sleep(25)
            assertFalse(d.state.value.isScanning, "current scan did not finish")
        } finally {
            finishFirst.countDown()
            finishSecond.countDown()
            d.stop()
        }
    }

    @Test
    fun lateResultFromPreviousScanIsNotPublished() {
        var staleReport: ((Mdns.MdnsDevice) -> Unit)? = null
        val d = Discovery()
        d.mdnsProber = { epoch, _, report ->
            if (epoch == 1) staleReport = report
        }

        try {
            d.start(scanSubnet = false)
            val deadline = System.currentTimeMillis() + 5_000
            while (d.state.value.isScanning && System.currentTimeMillis() < deadline) Thread.sleep(25)
            assertFalse(d.state.value.isScanning)

            d.start(scanSubnet = false)
            val report = staleReport ?: error("first scan did not provide a result callback")
            report(Mdns.MdnsDevice(ip = "192.0.2.1", name = "stale"))

            assertTrue(
                d.state.value.devices
                    .isEmpty(),
                "previous scan published a stale candidate",
            )
        } finally {
            d.stop()
        }
    }

    @Test
    fun movedMdnsAddressRetiresOnlyItsOwnObservation() {
        val discovery = Discovery()
        val initialMdns = CountDownLatch(1)
        val allowMove = CountDownLatch(1)
        val moved = CountDownLatch(1)
        val mdnsOnly = "192.0.2.1"
        val alsoProbed = "192.0.2.2"
        val first = Mdns.MdnsDevice(ip = mdnsOnly, name = "first", projectionPort = 13521)
        val second = Mdns.MdnsDevice(ip = alsoProbed, name = "second", projectionPort = 13521)
        discovery.mdnsProber = { epoch, _, report ->
            discovery.reportProbe(
                Discovery.FoundDevice(ip = alsoProbed, model = "direct probe", source = "scan"),
                epoch,
            )
            discovery.reportProbe(Discovery.FoundDevice(ip = alsoProbed, source = "ib-scan", ibVer = "3.29"), epoch)
            report(first)
            report(second)
            initialMdns.countDown()
            awaitIgnoringInterrupts(allowMove)
            report(first.copy(ip = "192.0.2.3"))
            report(second.copy(ip = "192.0.2.4"))
            moved.countDown()
        }
        try {
            discovery.start(scanSubnet = false)
            assertTrue(initialMdns.await(5, TimeUnit.SECONDS))
            val original =
                discovery.state.value.devices
                    .associateBy { it.ip }
            assertEquals(13521, original.getValue(alsoProbed).projectionPort)

            allowMove.countDown()
            assertTrue(moved.await(5, TimeUnit.SECONDS))
            assertNull(discovery.resolve(original.getValue(mdnsOnly)))
            val direct = assertNotNull(discovery.resolve(original.getValue(alsoProbed)))
            assertEquals("", direct.name)
            assertEquals("direct probe", direct.model)
            assertEquals("scan", direct.source)
            assertEquals("3.29", direct.ibVer)
            assertEquals(0, direct.projectionPort)
            val published =
                discovery.state.value.devices
                    .map { it.ip }
                    .toSet()
            assertEquals(setOf(alsoProbed, "192.0.2.3", "192.0.2.4"), published)
        } finally {
            allowMove.countDown()
            discovery.destroy()
        }
    }

    private fun awaitIgnoringInterrupts(latch: CountDownLatch) {
        while (true) {
            try {
                assertTrue(latch.await(5, TimeUnit.SECONDS), "probe was not released")
                return
            } catch (_: InterruptedException) {
                // stop() interrupts superseded workers; the test controls their actual completion.
            }
        }
    }
}
