package app.tvlink.link

import app.tvlink.link.Mdns.MdnsDevice
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Sends one query, then collects responses until [listenMs] elapses.
 * Blocking; call from a worker thread. A 500ms socket timeout is the poll tick that
 * notices cancellation, because a blocked receive does not answer thread interrupts.
 */
internal fun Mdns.discoverOnce(
    listenMs: Long = 5000,
    bindAddr: Inet4Address? = null,
    isActive: () -> Boolean = { true },
    onDevice: (MdnsDevice) -> Unit,
) {
    val devices = LinkedHashMap<String, MdnsDevice>()
    val group = java.net.InetAddress.getByName(GROUP)
    val socket =
        if (bindAddr != null) {
            MulticastSocket(InetSocketAddress(bindAddr, PORT))
        } else {
            MulticastSocket(PORT)
        }
    socket.soTimeout = 500
    try {
        socket.joinGroup(InetSocketAddress(group, PORT), pickInterface(bindAddr))
        if (!isActive()) return
        val query = buildQuery()
        socket.send(DatagramPacket(query, query.size, group, PORT))
        val deadline = System.currentTimeMillis() + listenMs
        val buffer = ByteArray(2048)
        while (isActive() && System.currentTimeMillis() < deadline) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                handlePacket(packet, devices, onDevice)
            } catch (_: SocketTimeoutException) {
                // soTimeout 短超时就是轮询节拍（见上方说明），静默继续
            }
        }
    } finally {
        try {
            socket.leaveGroup(InetSocketAddress(group, PORT), pickInterface(bindAddr))
        } catch (_: Exception) {
            // Leaving the group on the way out may fail quietly.
        }
        socket.close()
    }
}

private fun handlePacket(
    packet: DatagramPacket,
    devices: LinkedHashMap<String, MdnsDevice>,
    onDevice: (MdnsDevice) -> Unit,
) {
    val sourceIp = packet.address.hostAddress ?: return
    val isNewSource = sourceIp !in devices
    try {
        Mdns.parse(packet.data.copyOf(packet.length), sourceIp, devices)
    } catch (e: Exception) {
        System.err.println("Mdns: skip bad packet from $sourceIp: ${e.message}")
    }
    val device = devices[sourceIp]
    val shouldReport = isNewSource || (device != null && device.name.isNotEmpty())
    if (device != null && shouldReport) onDevice(device)
}

private fun pickInterface(preferred: Inet4Address?): NetworkInterface? {
    val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
    for (networkInterface in interfaces) {
        if (!networkInterface.isUp || networkInterface.isLoopback || !networkInterface.supportsMulticast()) continue
        val hasPreferred =
            preferred != null && networkInterface.inetAddresses.asSequence().contains(preferred)
        if (hasPreferred) return networkInterface
    }
    return null
}
