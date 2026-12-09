package app.tvlink.link

import java.net.Inet4Address
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SocketDiscoveryTest {
    @Test
    fun scanUsesTheActualLocalAddressAndPrefix() {
        val probedWith = mutableListOf<Pair<String, Int>>()
        val discovery =
            SocketDiscovery(
                ports = ConnectionPorts(idcDetect = 1, ib = 1),
                localAddress = { Inet4Address.getByName("10.0.0.1") as Inet4Address },
                prefixLength = { 30 },
            )
        discovery.probeHostsProvider = { address, prefix ->
            synchronized(probedWith) { probedWith += address.hostAddress to prefix }
            emptyList()
        }

        val handle = discovery.start(onCandidate = { }, onMdnsFailed = { }, onFinished = { })
        handle.stop()
        assertTrue(handle.awaitStopped(3000), "discovery workers did not stop")

        val observed = synchronized(probedWith) { probedWith.toList() }
        assertEquals(listOf("10.0.0.1" to 30), observed)
    }

    @Test
    fun unknownPrefixSkipsTheSubnetSweep() {
        val probedWith = mutableListOf<Pair<String, Int>>()
        val discovery =
            SocketDiscovery(
                ports = ConnectionPorts(idcDetect = 1, ib = 1),
                localAddress = { Inet4Address.getByName("10.0.0.1") as Inet4Address },
                prefixLength = { null },
            )
        discovery.probeHostsProvider = { address, prefix ->
            synchronized(probedWith) { probedWith += address.hostAddress to prefix }
            emptyList()
        }

        val handle = discovery.start(onCandidate = { }, onMdnsFailed = { }, onFinished = { })
        handle.stop()
        assertTrue(handle.awaitStopped(3000), "discovery workers did not stop")
        assertEquals(emptyList(), synchronized(probedWith) { probedWith.toList() })
    }
}
