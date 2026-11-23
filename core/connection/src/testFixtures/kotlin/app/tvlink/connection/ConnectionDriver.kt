package app.tvlink.connection

import app.tvlink.coordination.ControlLoop
import app.tvlink.coordination.MonotonicClock
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.device.ConnectionInput
import app.tvlink.device.DeviceSelection
import app.tvlink.device.DeviceTarget
import java.net.ServerSocket
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Runs the real domain turn contract without an application or another business module. */
class ConnectionDriver(
    idcPort: Int = 13510,
    clock: MonotonicClock = SystemMonotonicClock,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ibPort: Int? = null,
) {
    private val control = ControlLoop()
    private val turnLock = Any()
    private val inputs = Channel<ConnectionInput>(128)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val ibPeer = if (ibPort == null) ServerSocket(0) else null
    val source =
        DeviceSelection(
            control.access,
            { inputs.trySend(it).isSuccess },
            ports = ConnectionPorts(idcPort, ibPort ?: checkNotNull(ibPeer).localPort),
            clock = clock,
        )
    val remembered = java.util.concurrent.LinkedBlockingQueue<DeviceTarget>()

    init {
        scope.launch { for (input in inputs) process(input) }
    }

    private fun process(input: ConnectionInput) {
        synchronized(turnLock) {
            control.turn {
                val update = source.handle(input)
                update.remember?.let(remembered::add)
                source.afterCommit(update)
            }
        }
    }

    fun beforeIbWrite(block: () -> Unit) {
        source.beforeIbWrite = block
    }

    fun select(target: DeviceTarget) = process(ConnectionInput.Choose(target))

    fun retry(
        channel: app.tvlink.device.ConnectionChannel,
        expectedSelectionId: Long = source.state.value.selectionId,
    ) = process(ConnectionInput.Retry(expectedSelectionId, channel))

    fun disconnect() = process(ConnectionInput.Disconnect)

    fun destroy() {
        source.beginClose()
        process(ConnectionInput.Closing)
        source.destroy()
        ibPeer?.close()
        inputs.close()
        scope.cancel()
    }

    suspend fun close(deadline: Long): app.tvlink.coordination.CloseReport {
        destroy()
        return source.close(deadline)
    }
}
