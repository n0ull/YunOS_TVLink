package app.tvlink.link

import kotlin.test.Test
import kotlin.test.assertEquals

class MdnsTest {
    /** Build a minimal RFC 6763 DNS-SD response: 1 PTR (service -> instance) + 1 TXT owned by the instance. */
    private fun buildResponse(txtFirst: Boolean = false): ByteArray {
        val instance = "MyBox." + Mdns.SERVICE
        val ptr = record(Mdns.SERVICE, 12, encodeName(instance))
        val txtBody = byteString("deviceid=AA:BB:CC:DD:EE:FF") + byteString("projectionPort=13520")
        val txt = record(instance, 16, txtBody)
        val header = byteArrayOf(0, 0, -124, 0, 0, 0, 0, 2, 0, 0, 0, 0)
        return header + if (txtFirst) txt + ptr else ptr + txt
    }

    private fun byteString(value: String): ByteArray {
        val bytes = value.encodeToByteArray()
        return byteArrayOf(bytes.size.toByte()) + bytes
    }

    private fun encodeName(fqdn: String): ByteArray {
        var encoded = byteArrayOf()
        for (label in fqdn.removeSuffix(".").split(".")) {
            encoded += byteString(label)
        }
        return encoded + byteArrayOf(0)
    }

    @Test
    fun compressedPtrUsesPacketOffsetsAndUtf8Labels() {
        val source = "192.168.1.8"
        val devices = mutableMapOf<String, Mdns.MdnsDevice>()
        val header = byteArrayOf(0, 0, -124, 0, 0, 0, 0, 1, 0, 0, 0, 0)
        val name = byteString("客厅") + byteArrayOf(0xC0.toByte(), 12)
        Mdns.parse(header + record(Mdns.SERVICE, 12, name), source, devices)
        assertEquals("客厅", devices.getValue(source).name)
    }

    @Test
    fun parsePtrAndTxt() {
        val devices = LinkedHashMap<String, Mdns.MdnsDevice>()
        Mdns.parse(buildResponse(), "192.168.1.50", devices)
        val device = checkNotNull(devices["192.168.1.50"]) { "expected parsed device for 192.168.1.50" }
        assertEquals("MyBox", device.name)
        assertEquals("AA:BB:CC:DD:EE:FF", device.mac)
        assertEquals(13520, device.projectionPort)
    }

    @Test
    fun parseTxtBeforePtr() {
        val devices = LinkedHashMap<String, Mdns.MdnsDevice>()
        Mdns.parse(buildResponse(txtFirst = true), "192.168.1.50", devices)
        val device = checkNotNull(devices["192.168.1.50"]) { "expected parsed device for 192.168.1.50" }
        assertEquals("MyBox", device.name)
        assertEquals("AA:BB:CC:DD:EE:FF", device.mac)
        assertEquals(13520, device.projectionPort)
    }

    @Test
    fun resolvesTheAdvertisedInstanceFromAdditionalRecords() {
        val instance = "MyBox." + Mdns.SERVICE
        val host = "mybox.local"
        val reply =
            byteArrayOf(0, 0, -124, 0, 0, 0, 0, 1, 0, 0, 0, 4) +
                record(Mdns.SERVICE, 12, encodeName(instance)) +
                record(host, 1, byteArrayOf(-64, -88, 1, 50)) +
                portText(instance, 13521) +
                serviceRecord(instance, host, 13522) +
                record("printer.local", 1, byteArrayOf(-64, -88, 1, 60))

        val devices = LinkedHashMap<String, Mdns.MdnsDevice>()
        Mdns.parse(reply, "192.168.1.40", devices)
        val device = devices.getValue("192.168.1.40")
        assertEquals("MyBox", device.name)
        assertEquals("192.168.1.50", device.ip)
        assertEquals(13522, device.port)
        assertEquals(13521, device.projectionPort)
    }

    @Test
    fun instanceTextTakesPriorityAndNewServiceHostDropsTheOldAddress() {
        val instance = "MyBox." + Mdns.SERVICE
        val source = "192.168.1.40"
        for (isInstanceFirst in listOf(true, false)) {
            val devices = LinkedHashMap<String, Mdns.MdnsDevice>()
            val oldHost = "mybox.local"
            val fallback = portText(Mdns.SERVICE, 13520)
            val exact = portText(instance, 13521)
            val first =
                byteArrayOf(0, 0, -124, 0, 0, 0, 0, 5, 0, 0, 0, 0) +
                    record(Mdns.SERVICE, 12, encodeName(instance)) +
                    (if (isInstanceFirst) exact + fallback else fallback + exact) +
                    serviceRecord(instance, oldHost, 13522) +
                    record(oldHost, 1, byteArrayOf(-64, -88, 1, 50))
            Mdns.parse(first, source, devices)
            assertEquals(13521, devices.getValue(source).projectionPort)
            assertEquals("192.168.1.50", devices.getValue(source).ip)

            val replyHeader = byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 0)
            Mdns.parse(replyHeader + serviceRecord(instance, "newbox.local", 13524), source, devices)
            assertEquals(source, devices.getValue(source).ip)
            assertEquals(13524, devices.getValue(source).port)
        }
    }

    private fun portText(
        owner: String,
        port: Int,
    ): ByteArray {
        val value = "projectionPort=$port".encodeToByteArray()
        return record(owner, 16, byteArrayOf(value.size.toByte()) + value)
    }

    private fun serviceRecord(
        instance: String,
        host: String,
        port: Short,
    ): ByteArray {
        val details = byteArrayOf(0, 0, 0, 0) + shortBytes(port.toInt())
        return record(instance, 33, details + encodeName(host))
    }

    private fun shortBytes(value: Int): ByteArray = byteArrayOf((value shr 8).toByte(), value.toByte())

    private fun record(
        owner: String,
        type: Int,
        data: ByteArray,
    ): ByteArray = encodeName(owner) + shortBytes(type) + byteArrayOf(0, 1, 0, 0, 0, 60) + shortBytes(data.size) + data

    private fun buildForeignResponse(): ByteArray {
        val service = "_ipp._tcp.local"
        val instance = "HP Printer.$service"
        return byteArrayOf(0, 0, -124, 0, 0, 0, 0, 3, 0, 0, 0, 0) +
            record(service, 12, encodeName(instance)) +
            record("HP-Printer.local", 1, byteArrayOf(-64, -88, 1, 60)) +
            record(instance, 16, byteString("note=office"))
    }

    @Test
    fun foreignServicePacketsCreateNoDevice() {
        // 打印机/Chromecast 的应答不得进电视列表——只在 PTR 命中本服务时建条目
        val devices = LinkedHashMap<String, Mdns.MdnsDevice>()
        Mdns.parse(buildForeignResponse(), "192.168.1.60", devices)
        assertEquals(0, devices.size, "foreign mDNS host leaked into TV list: $devices")
    }

    @Test
    fun queryIsWellFormed() {
        val query = Mdns.buildQuery()
        // header: qdcount=1 at bytes 4-5
        assertEquals(0, query[4].toInt())
        assertEquals(1, query[5].toInt())
        var offset = 12
        for (label in "_alitv_remote_control._tcp.local".split(".")) {
            assertEquals(label.length, query[offset].toInt())
            assertEquals(label, query.decodeToString(offset + 1, offset + 1 + label.length))
            offset += label.length + 1
        }
        assertEquals(0, query[offset].toInt())
        // ends with QTYPE=ANY(0x00FF) QCLASS=IN(0x0001) after root label 0
        val size = query.size
        assertEquals(0, query[size - 5].toInt())
        assertEquals(0xFF, query[size - 3].toInt() and 0xFF)
        assertEquals(1, query[size - 1].toInt())
    }
}
