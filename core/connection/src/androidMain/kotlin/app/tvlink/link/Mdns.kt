package app.tvlink.link

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

/**
 * Minimal mDNS client for `_alitv_remote_control._tcp.local`.
 *
 * Only this service's own PTR records in the answer section create a device; SRV/A/TXT records
 * merely fold hints into an already-created entry. Without that gate, printers and cast devices
 * on the LAN would show up as televisions.
 */
object Mdns {
    const val GROUP = "224.0.0.251"
    const val PORT = 5353
    const val SERVICE = "_alitv_remote_control._tcp.local"

    data class MdnsDevice(
        val name: String = "",
        val ip: String = "",
        val port: Int = 0,
        val mac: String = "",
        val projectionPort: Int = 0,
        val serviceHost: String? = null,
        /** Packet source address; kept separate from [ip] because the A record may name another host. */
        val sourceIp: String = ip,
    )

    fun buildQuery(service: String = SERVICE): ByteArray {
        val out = ByteArrayOutputStream()
        // header: id=0, flags=0, qd=1, an=0, ns=0, ar=0
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in service.removeSuffix(".").split(".")) {
            out.write(label.length)
            out.write(label.toByteArray(Charsets.UTF_8))
        }
        out.write(0)
        out.write(byteArrayOf(0, 255.toByte(), 0, 1)) // QTYPE=ANY, QCLASS=IN
        return out.toByteArray()
    }

    fun parse(
        data: ByteArray,
        sourceIp: String,
        into: MutableMap<String, MdnsDevice>,
    ) {
        if (data.size < 12) return
        val buf = ByteBuffer.wrap(data).apply { position(2) }
        if ((buf.short.toInt() and 0x8000) == 0) return
        val records = readRecords(buf) ?: return
        val previous = into[sourceIp]
        val pointer =
            records.firstOrNull {
                it.isAnswer && it.type == 12 &&
                    it.owner.equals(
                        SERVICE,
                        ignoreCase = true,
                    )
            }
        val instance = pointer?.let { recordName(buf, it) } ?: previous?.let { it.name + ".$SERVICE" } ?: return
        val serviceSuffix = ".$SERVICE"
        if (!instance.endsWith(serviceSuffix, ignoreCase = true)) return
        val name = instance.dropLast(serviceSuffix.length)
        val device =
            previous?.takeIf { it.name.equals(name, ignoreCase = true) } ?: MdnsDevice(name = name, ip = sourceIp)
        into[sourceIp] = withRecordHints(buf, records, instance, device, sourceIp)
    }

    /**
     * Sends one query, then collects responses until [listenMs] elapses.
     * Blocking; call from a worker thread. A 500ms socket timeout is the poll tick that
     * notices cancellation, because a blocked receive does not answer thread interrupts.
     */
    fun discoverOnce(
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

    private data class ResourceRecord(
        val owner: String,
        val type: Int,
        val start: Int,
        val length: Int,
        val isAnswer: Boolean,
    )

    private fun handlePacket(
        packet: DatagramPacket,
        devices: LinkedHashMap<String, MdnsDevice>,
        onDevice: (MdnsDevice) -> Unit,
    ) {
        val sourceIp = packet.address.hostAddress ?: return
        val isNewSource = sourceIp !in devices
        try {
            parse(packet.data.copyOf(packet.length), sourceIp, devices)
        } catch (e: Exception) {
            System.err.println("Mdns: skip bad packet from $sourceIp: ${e.message}")
        }
        val device = devices[sourceIp]
        val shouldReport = isNewSource || (device != null && device.name.isNotEmpty())
        if (device != null && shouldReport) onDevice(device)
    }

    private fun readRecords(buf: ByteBuffer): List<ResourceRecord>? {
        val questions = buf.short.toInt() and 0xFFFF
        val answers = buf.short.toInt() and 0xFFFF
        val authorities = buf.short.toInt() and 0xFFFF
        val additional = buf.short.toInt() and 0xFFFF
        repeat(questions) {
            skipName(buf)
            if (buf.remaining() < 4) return null
            buf.position(buf.position() + 4)
        }
        val records = mutableListOf<ResourceRecord>()
        val firstAdditional = answers + authorities
        repeat(firstAdditional + additional) { index ->
            if (!buf.hasRemaining()) return null
            val owner = readName(buf)
            if (buf.remaining() < 10) return null
            val type = buf.short.toInt() and 0xFFFF
            buf.short // class
            buf.int // ttl
            val length = buf.short.toInt() and 0xFFFF
            if (buf.remaining() < length) return null
            val start = buf.position()
            val isAnswer = index < answers
            val isKeptSection = index < answers || index >= firstAdditional
            if (isKeptSection) {
                records.add(ResourceRecord(owner, type, start, length, isAnswer))
            }
            buf.position(start + length)
        }
        return records
    }

    private fun withRecordHints(
        buf: ByteBuffer,
        records: List<ResourceRecord>,
        instance: String,
        device: MdnsDevice,
        sourceIp: String,
    ): MdnsDevice {
        val service =
            records.firstOrNull {
                it.type == 33 && it.length >= 7 &&
                    it.owner.equals(instance, ignoreCase = true)
            }
        val announcedHost = service?.let { recordName(buf, it, offset = 6) }
        val host = announcedHost ?: device.serviceHost
        val hostChanged = announcedHost != null && !announcedHost.equals(device.serviceHost, ignoreCase = true)
        val fallbackIp = if (hostChanged) sourceIp else device.ip
        val address = records.firstOrNull { it.type == 1 && it.length == 4 && it.owner.equals(host, ignoreCase = true) }
        val ip =
            address?.let {
                buf.position(it.start)
                ByteArray(4).also(buf::get).joinToString(".") { byte -> (byte.toInt() and 0xFF).toString() }
            } ?: fallbackIp
        val port = service?.let { buf.getShort(it.start + 4).toInt() and 0xFFFF } ?: device.port
        val withEndpoint = device.copy(ip = ip, port = port, serviceHost = host)
        return withTextHints(buf, records, instance, withEndpoint)
    }

    private fun withTextHints(
        buf: ByteBuffer,
        records: List<ResourceRecord>,
        instance: String,
        device: MdnsDevice,
    ): MdnsDevice {
        var updated = device
        // Instance-level TXT wins over service-level TXT, so it is applied last.
        val textRecords = records.filter { it.type == 16 }.sortedBy { it.owner.equals(instance, ignoreCase = true) }
        for (record in textRecords) {
            val isInstanceTxt = record.owner.equals(instance, ignoreCase = true)
            val isServiceTxt = record.isAnswer && record.owner.equals(SERVICE, ignoreCase = true)
            if (isInstanceTxt || isServiceTxt) {
                buf.position(record.start)
                updated = parseTxt(buf, record.start + record.length, updated)
            }
        }
        return updated
    }

    private fun recordName(
        buf: ByteBuffer,
        record: ResourceRecord,
        offset: Int = 0,
    ): String? {
        if (offset >= record.length) return null
        buf.position(record.start + offset)
        val name = readName(buf)
        return name.takeIf { buf.position() <= record.start + record.length }
    }

    private fun parseTxt(
        buf: ByteBuffer,
        end: Int,
        dev: MdnsDevice,
    ): MdnsDevice {
        var updated = dev
        while (buf.position() < end) {
            val length = buf.get().toInt() and 0xFF
            if (length == 0 || end - buf.position() < length) break
            val kv = ByteArray(length)
            buf.get(kv)
            val text = String(kv, Charsets.UTF_8)
            val separator = text.indexOf('=')
            if (separator > 0) {
                when (text.substring(0, separator)) {
                    "deviceid" -> {
                        updated = updated.copy(mac = text.substring(separator + 1))
                    }

                    "projectionPort" -> {
                        updated = updated.copy(projectionPort = text.substring(separator + 1).toIntOrNull() ?: 0)
                    }
                }
            }
        }
        return updated
    }

    private fun skipName(buf: ByteBuffer) {
        while (buf.hasRemaining()) {
            val length = buf.get().toInt() and 0xFF
            when {
                length == 0 -> {
                    return
                }

                length and 0xC0 == 0xC0 -> {
                    if (buf.hasRemaining()) buf.get()
                    return
                }

                else -> {
                    if (buf.remaining() < length) return
                    buf.position(buf.position() + length)
                }
            }
        }
    }

    private fun readName(buf: ByteBuffer): String {
        // The 128-jump cap keeps a compression-pointer cycle from pinning the scan thread.
        val sb = StringBuilder()
        var hasJumped = false
        var endPos = -1
        var guard = 0
        while (guard++ < 128) {
            val length = buf.get().toInt() and 0xFF
            when {
                length == 0 -> {
                    break
                }

                length and 0xC0 == 0xC0 -> {
                    val second = buf.get().toInt() and 0xFF
                    val pointer = ((length and 0x3F) shl 8) or second
                    if (!hasJumped) endPos = buf.position()
                    buf.position(pointer)
                    hasJumped = true
                }

                else -> {
                    val bytes = ByteArray(length)
                    buf.get(bytes)
                    if (sb.isNotEmpty()) sb.append('.')
                    sb.append(String(bytes, Charsets.UTF_8))
                }
            }
        }
        if (hasJumped && endPos >= 0) buf.position(endPos)
        return sb.toString()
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
}
