package app.tvlink.link

import app.tvlink.protocol.IbChannel
import app.tvlink.protocol.IbTransport
import app.tvlink.protocol.IdcChannel
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

fun createDeviceSelection(
    ports: ConnectionPorts,
    clock: MonotonicClock = SystemMonotonicClock,
    retryScope: CoroutineScope = CoroutineScope(SupervisorJob()),
): DeviceSelection = DeviceSelection(AndroidChannels(ports, clock), clock, retryScope)

private class AndroidChannels(
    private val ports: ConnectionPorts,
    private val clock: MonotonicClock,
) : ChannelFactory {
    override fun idc(
        host: String,
        onFrame: (IdcCodec.Frame) -> Unit,
        onStopped: () -> Unit,
    ): IdcChannel =
        IdcTransport(
            host,
            ports.idcPortFor(host) ?: ports.idc,
            onFrame = onFrame,
            onStopped = onStopped,
            monotonicMillis = clock::nowMillis,
        )

    override fun ib(
        host: String,
        onStopped: () -> Unit,
    ): IbChannel =
        IbTransport(
            host,
            ports.ibPortFor(host) ?: ports.ib,
            onStopped = onStopped,
            monotonicMillis = clock::nowMillis,
        )

    override fun startHandshake(
        channel: Channel,
        connect: () -> Unit,
    ) {
        Thread({ connect() }, "link-${channel.name.lowercase()}").apply {
            isDaemon = true
            start()
        }
    }
}
