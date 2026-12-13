package app.tvlink.link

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
        val labels = service.removeSuffix(".").split('.').map { it.encodeToByteArray() }
        // One question, followed by the zero-terminated service name and QTYPE=ANY, QCLASS=IN.
        val header = byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0)
        val trailer = byteArrayOf(0, -1, 0, 1)
        val query = ByteArray(header.size + labels.sumOf { it.size + 1 } + 1 + trailer.size)
        header.copyInto(query)
        var offset = header.size
        for (label in labels) {
            query[offset++] = label.size.toByte()
            label.copyInto(query, offset)
            offset += label.size
        }
        trailer.copyInto(query, offset + 1)
        return query
    }

    fun parse(
        data: ByteArray,
        sourceIp: String,
        into: MutableMap<String, MdnsDevice>,
    ) {
        if (data.size < 12) return
        val buf = Packet(data)
        if ((buf.unsignedShort() and 0x8000) == 0) return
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

    private data class ResourceRecord(
        val owner: String,
        val type: Int,
        val start: Int,
        val length: Int,
        val isAnswer: Boolean,
    )

    private fun readRecords(buf: Packet): List<ResourceRecord>? {
        val questions = buf.unsignedShort()
        val answers = buf.unsignedShort()
        val authorities = buf.unsignedShort()
        val additional = buf.unsignedShort()
        repeat(questions) {
            skipName(buf)
            if (buf.remaining < 4) return null
            buf.position += 4
        }
        val records = mutableListOf<ResourceRecord>()
        val firstAdditional = answers + authorities
        repeat(firstAdditional + additional) { index ->
            if (buf.remaining <= 0) return null
            val owner = readName(buf)
            if (buf.remaining < 10) return null
            val type = buf.unsignedShort()
            buf.position += 6 // CLASS and TTL
            val length = buf.unsignedShort()
            if (buf.remaining < length) return null
            val start = buf.position
            val isAnswer = index < answers
            val isKeptSection = index < answers || index >= firstAdditional
            if (isKeptSection) {
                records.add(ResourceRecord(owner, type, start, length, isAnswer))
            }
            buf.position = start + length
        }
        return records
    }

    private fun withRecordHints(
        buf: Packet,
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
                buf.position = it.start
                List(4) { buf.octet() }.joinToString(".")
            } ?: fallbackIp
        val port =
            service?.let {
                buf.position = it.start + 4
                buf.unsignedShort()
            } ?: device.port
        val withEndpoint = device.copy(ip = ip, port = port, serviceHost = host)
        return withTextHints(buf, records, instance, withEndpoint)
    }

    private fun withTextHints(
        buf: Packet,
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
                buf.position = record.start
                updated = parseTxt(buf, record.start + record.length, updated)
            }
        }
        return updated
    }

    private fun recordName(
        buf: Packet,
        record: ResourceRecord,
        offset: Int = 0,
    ): String? {
        if (offset >= record.length) return null
        buf.position = record.start + offset
        val name = readName(buf)
        return name.takeIf { buf.position <= record.start + record.length }
    }

    private fun parseTxt(
        buf: Packet,
        end: Int,
        dev: MdnsDevice,
    ): MdnsDevice {
        var updated = dev
        while (buf.position < end) {
            val length = buf.octet()
            if (length == 0 || end - buf.position < length) break
            val text = buf.text(length)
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

    private fun skipName(buf: Packet) {
        while (buf.remaining > 0) {
            val length = buf.octet()
            when {
                length == 0 -> {
                    return
                }

                length and 0xC0 == 0xC0 -> {
                    if (buf.remaining > 0) buf.octet()
                    return
                }

                else -> {
                    if (buf.remaining < length) return
                    buf.position += length
                }
            }
        }
    }

    private fun readName(buf: Packet): String {
        // The 128-jump cap keeps a compression-pointer cycle from pinning the scan thread.
        val sb = StringBuilder()
        var hasJumped = false
        var endPos = -1
        var guard = 0
        while (guard++ < 128) {
            val length = buf.octet()
            when {
                length == 0 -> {
                    break
                }

                length and 0xC0 == 0xC0 -> {
                    val second = buf.octet()
                    val pointer = ((length and 0x3F) shl 8) or second
                    if (!hasJumped) endPos = buf.position
                    buf.position = pointer
                    hasJumped = true
                }

                else -> {
                    if (sb.isNotEmpty()) sb.append('.')
                    sb.append(buf.text(length))
                }
            }
        }
        if (hasJumped && endPos >= 0) buf.position = endPos
        return sb.toString()
    }

    /** DNS names can jump to an absolute offset in the original packet. */
    private class Packet(
        private val data: ByteArray,
    ) {
        var position = 2 // Skip the transaction ID.
        val remaining: Int get() = data.size - position

        fun octet(): Int = data[position++].toInt() and 0xFF

        fun unsignedShort(): Int = (octet() shl 8) or octet()

        fun text(length: Int): String {
            val value = data.decodeToString(position, position + length)
            position += length
            return value
        }
    }
}
