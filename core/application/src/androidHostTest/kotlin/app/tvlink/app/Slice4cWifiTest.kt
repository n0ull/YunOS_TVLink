@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
// Sentence-style test names mirror the spec case titles (S1, S12, ...).
@file:Suppress("FunctionNaming")

package app.tvlink.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Slice 4c application turn: DeviceLink merges Wi-Fi observations and AppControl
 * invalidates the scan exactly once per route change, based on the published snapshot.
 */
class Slice4cWifiTest {
    @Test
    fun `repeated observations from the same network keep the current scan`() =
        runTest {
            val input = RecordingDiscoveryInput()
            val fixture = Fixture(this, input)
            try {
                fixture.app.start()
                runCurrent()
                fixture.send(available("wifi-a"))
                runCurrent()

                fixture.app.searchDevices()
                runCurrent()
                input.emit("192.168.1.20")
                runCurrent()
                assertTrue(fixture.app.state.value.searching)
                assertEquals(1, fixture.app.state.value.devices.size)

                fixture.send(available("wifi-a"))
                fixture.send(available("wifi-a"))
                runCurrent()

                assertTrue(fixture.app.state.value.searching)
                assertEquals(
                    listOf("192.168.1.20"),
                    fixture.app.state.value.devices
                        .map { it.ip },
                )
                assertEquals(1, input.startCount)
                assertEquals(0, input.stopCount)
            } finally {
                fixture.app.close()
            }
        }

    @Test
    fun `a network switch clears candidates and late old scan reports are discarded`() =
        runTest {
            val input = RecordingDiscoveryInput()
            val fixture = Fixture(this, input)
            try {
                fixture.app.start()
                runCurrent()
                fixture.send(available("wifi-a"))
                runCurrent()
                fixture.app.searchDevices()
                runCurrent()
                input.emit("192.168.1.20")
                runCurrent()
                assertEquals(1, fixture.app.state.value.devices.size)

                // Same address and prefix, SSID missing: still a different network.
                fixture.send(available("wifi-b"))
                runCurrent()

                assertFalse(fixture.app.state.value.searching)
                assertTrue(
                    fixture.app.state.value.devices
                        .isEmpty(),
                )
                assertTrue(
                    fixture.app.state.value.notices
                        .isEmpty(),
                )
                assertEquals(1, input.startCount)
                assertEquals(1, input.stopCount)

                // A late report from the invalidated scan must not land in any new state.
                input.emit("192.168.1.21")
                runCurrent()
                assertTrue(
                    fixture.app.state.value.devices
                        .isEmpty(),
                )

                // Late observations from the superseded network must not switch back.
                fixture.send(available("wifi-a", WifiIdentity(address = "192.168.9.50", prefixLength = 24)))
                fixture.send(WifiObservation.Lost("wifi-a"))
                runCurrent()
                assertTrue(
                    fixture.app.state.value.devices
                        .isEmpty(),
                )
                assertEquals(1, input.startCount)
            } finally {
                fixture.app.close()
            }
        }

    private fun available(
        networkId: String,
        identity: WifiIdentity = WifiIdentity(address = "192.168.1.50", prefixLength = 24, ssid = null),
    ): WifiObservation.Available = WifiObservation.Available(networkId, identity)

    private class Fixture(
        scope: TestScope,
        val input: RecordingDiscoveryInput,
    ) {
        private val observations = Channel<WifiObservation>(Channel.UNLIMITED)

        val app: TvLinkApp =
            createApp(
                object : PlatformServices {
                    override val clock =
                        object : MonotonicClock {
                            override fun nowMillis(): Long = scope.testScheduler.currentTime

                            override suspend fun sleep(millis: Long) {
                                if (millis > 0) delay(millis)
                            }
                        }
                    override val discoveryInput: DiscoveryInput = input
                    override val wifiObservations = observations.receiveAsFlow()
                    override val dispatcher: CoroutineDispatcher = StandardTestDispatcher(scope.testScheduler)
                    override val historyStorage: HistoryStorage = MemoryHistoryStorage()
                    override val ports = ConnectionPorts(idc = 1, ib = 1)
                },
            )

        fun send(observation: WifiObservation) {
            check(observations.trySend(observation).isSuccess) { "observation channel is closed" }
        }
    }

    /** Discovery input that stays scanning until stopped and keeps its callbacks for late reports. */
    private class RecordingDiscoveryInput : DiscoveryInput {
        var startCount = 0
        var stopCount = 0
        private var onCandidateCallback: (RawCandidate) -> Unit = {}

        override fun start(
            onCandidate: (RawCandidate) -> Unit,
            onMdnsFailed: () -> Unit,
            onFinished: () -> Unit,
        ): DiscoveryHandle {
            startCount++
            onCandidateCallback = onCandidate
            return DiscoveryHandle { stopCount++ }
        }

        fun emit(ip: String) {
            onCandidateCallback(
                RawCandidate(ip = ip, name = "TV", source = DiscoveredSource.SCAN),
            )
        }
    }
}
