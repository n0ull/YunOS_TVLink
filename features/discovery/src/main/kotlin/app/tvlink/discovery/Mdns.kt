package app.tvlink.discovery

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

/**
 * Minimal mDNS (Bonjour) client for discovering `_alitv_remote_control._tcp.local`.
 * One-shot query + passive listen; parsing supports PTR/SRV/A/TXT with name compression.
 */
internal object Mdns {
    const val GROUP = "224.0.0.251"
    const val PORT = 5353
    const val SERVICE = "_alitv_remote_control._tcp.local"

    data class MdnsDevice(
        val name: String = "",
        val ip: String = "",
        val port: Int = 0,
        val mac: String = "",
        val projectionPort: Int = 0,
        internal val serviceHost: String? = null,
        internal val sourceIp: String = ip,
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

    /** Parse a DNS message, folding PTR/SRV/A/TXT into devices keyed by source ip. */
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
                it.isAnswer &&
                    it.type == 12 &&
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

    private data class ResourceRecord(
        val owner: String,
        val type: Int,
        val start: Int,
        val length: Int,
        val isAnswer: Boolean,
    )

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
            if (index < answers || index >= firstAdditional) {
                records.add(ResourceRecord(owner, type, start, length, index < answers))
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
                it.type == 33 &&
                    it.length >= 7 &&
                    it.owner.equals(instance, ignoreCase = true)
            }
        val announcedHost = service?.let { recordName(buf, it, offset = 6) }
        val host = announcedHost ?: device.serviceHost
        val hasNewHost = announcedHost != null && !announcedHost.equals(device.serviceHost, ignoreCase = true)
        val fallbackIp = if (hasNewHost) sourceIp else device.ip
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
        val textRecords = records.filter { it.type == 16 }.sortedBy { it.owner.equals(instance, ignoreCase = true) }
        for (record in textRecords) {
            val isInstance = record.owner.equals(instance, ignoreCase = true)
            val isServiceAnswer = record.isAnswer && record.owner.equals(SERVICE, ignoreCase = true)
            if (isInstance || isServiceAnswer) {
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

    /** Fold TXT key/value pairs (deviceid, projectionPort) into [dev], returning the updated copy. */
    private fun parseTxt(
        buf: ByteBuffer,
        end: Int,
        dev: MdnsDevice,
    ): MdnsDevice {
        var updated = dev
        while (buf.position() < end) {
            val l = buf.get().toInt() and 0xFF
            if (l == 0 || end - buf.position() < l) break
            val kv = ByteArray(l)
            buf.get(kv)
            val s = String(kv, Charsets.UTF_8)
            val eq = s.indexOf('=')
            if (eq > 0) {
                when (s.substring(0, eq)) {
                    "deviceid" -> updated = updated.copy(mac = s.substring(eq + 1))
                    "projectionPort" -> updated = updated.copy(projectionPort = s.substring(eq + 1).toIntOrNull() ?: 0)
                }
            }
        }
        return updated
    }

    private fun skipName(buf: ByteBuffer) {
        while (buf.hasRemaining()) {
            val l = buf.get().toInt() and 0xFF
            when {
                l == 0 -> {
                    return
                }

                l and 0xC0 == 0xC0 -> {
                    if (buf.hasRemaining()) buf.get()
                    return
                }

                else -> {
                    if (buf.remaining() < l) return
                    buf.position(buf.position() + l)
                }
            }
        }
    }

    private fun readName(buf: ByteBuffer): String {
        val sb = StringBuilder()
        var hasJumped = false
        var endPos = -1
        var guard = 0
        while (guard++ < 128) {
            val l = buf.get().toInt() and 0xFF
            when {
                l == 0 -> {
                    break
                }

                l and 0xC0 == 0xC0 -> {
                    val l2 = buf.get().toInt() and 0xFF
                    val ptr = ((l and 0x3F) shl 8) or l2
                    if (!hasJumped) endPos = buf.position()
                    buf.position(ptr)
                    hasJumped = true
                }

                else -> {
                    val b = ByteArray(l)
                    buf.get(b)
                    if (sb.isNotEmpty()) sb.append('.')
                    sb.append(String(b, Charsets.UTF_8))
                }
            }
        }
        if (hasJumped && endPos >= 0) buf.position(endPos)
        return sb.toString()
    }

    /**
     * Send one query, then collect responses until [listenMs] elapses.
     * [onDevice] fires for every newly-seen source ip. Blocking — call from a worker thread.
     */
    fun discoverOnce(
        listenMs: Long = 4000,
        bindAddr: InetAddress? = null,
        onDevice: (MdnsDevice) -> Unit,
    ) {
        val devices = LinkedHashMap<String, MdnsDevice>()
        val group = InetAddress.getByName(GROUP)
        val socket =
            if (bindAddr != null) {
                MulticastSocket(InetSocketAddress(bindAddr, PORT))
            } else {
                MulticastSocket(PORT)
            }
        socket.soTimeout = 500
        try {
            socket.joinGroup(InetSocketAddress(group, PORT), pickInterface(bindAddr))
            val worker = Thread.currentThread()
            if (worker.isInterrupted) return
            val query = buildQuery()
            socket.send(DatagramPacket(query, query.size, group, PORT))
            val deadline = System.currentTimeMillis() + listenMs
            val buf = ByteArray(2048)
            while (!worker.isInterrupted && System.currentTimeMillis() < deadline) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    socket.receive(p)
                    handlePacket(p, devices, onDevice)
                } catch (_: SocketTimeoutException) {
                    // soTimeout 短超时就是本循环的轮询节拍（每 500ms 必触发一次），按设计静默继续
                }
            }
        } finally {
            try {
                socket.leaveGroup(InetSocketAddress(group, PORT), pickInterface(bindAddr))
            } catch (_: Exception) {
                // 退出时允许 leaveGroup 静默失败
            }
            socket.close()
        }
    }

    private fun handlePacket(
        p: DatagramPacket,
        devices: MutableMap<String, MdnsDevice>,
        onDevice: (MdnsDevice) -> Unit,
    ) {
        val src = p.address.hostAddress ?: return
        val isNew = src !in devices
        try {
            parse(p.data.copyOf(p.length), src, devices)
        } catch (e: Exception) {
            System.err.println("Mdns: skip bad packet from $src: ${e.message}")
        }
        devices[src]?.let { if (isNew || it.name.isNotEmpty()) onDevice(it) }
    }

    private fun pickInterface(preferred: InetAddress?): NetworkInterface? {
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (ni in ifaces) {
            if (!ni.isUp || ni.isLoopback || !ni.supportsMulticast()) continue
            if (preferred != null && ni.inetAddresses.asSequence().contains(preferred)) return ni
        }
        return null
    }
}
