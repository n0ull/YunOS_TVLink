package app.tvlink.discovery

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

class MdnsTest {
    /** Build a minimal DNS response: 1 answer PTR + 1 answer TXT on the service name. */
    private fun buildResponse(txtFirst: Boolean = false): ByteArray {
        val name = encodeName(Mdns.SERVICE)
        val ptr = ByteArrayOutputStream()
        ptr.write(name)
        ptr.write(byteArrayOf(0, 12, 0, 1, 0, 0, 0, 60)) // TYPE=PTR, CLASS=IN, TTL=60
        // The service name begins immediately after the 12-byte DNS header.
        val ptrTarget = byteArrayOf(5) + "MyBox".toByteArray() + byteArrayOf(0xC0.toByte(), 12)
        ptr.write(byteArrayOf((ptrTarget.size shr 8).toByte(), ptrTarget.size.toByte()))
        ptr.write(ptrTarget)

        val txt = ByteArrayOutputStream()
        txt.write(name)
        txt.write(byteArrayOf(0, 16, 0, 1, 0, 0, 0, 60)) // TYPE=TXT, CLASS=IN, TTL=60
        val txtBody = ByteArrayOutputStream()
        for (kv in listOf("deviceid=AA:BB:CC:DD:EE:FF", "projectionPort=13520")) {
            txtBody.write(kv.length)
            txtBody.write(kv.toByteArray())
        }
        val txtBytes = txtBody.toByteArray()
        txt.write(byteArrayOf((txtBytes.size shr 8).toByte(), txtBytes.size.toByte()))
        txt.write(txtBytes)

        val out = ByteArrayOutputStream()
        // header: qd=0, an=2
        out.write(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 2, 0, 0, 0, 0))
        val records = if (txtFirst) listOf(txt, ptr) else listOf(ptr, txt)
        records.forEach { out.write(it.toByteArray()) }
        return out.toByteArray()
    }

    private fun encodeName(fqdn: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (label in fqdn.removeSuffix(".").split(".")) {
            out.write(label.length)
            out.write(label.toByteArray())
        }
        out.write(0)
        return out.toByteArray()
    }

    @Test
    fun parsePtrAndTxt() {
        val devices = LinkedHashMap<String, Mdns.MdnsDevice>()
        Mdns.parse(buildResponse(), "192.168.1.50", devices)
        val d = checkNotNull(devices["192.168.1.50"]) { "expected parsed device for 192.168.1.50" }
        assertEquals("MyBox", d.name)
        assertEquals("AA:BB:CC:DD:EE:FF", d.mac)
        assertEquals(13520, d.projectionPort)
    }

    @Test
    fun parseTxtBeforePtr() {
        val devices = LinkedHashMap<String, Mdns.MdnsDevice>()
        Mdns.parse(buildResponse(txtFirst = true), "192.168.1.50", devices)
        val d = checkNotNull(devices["192.168.1.50"]) { "expected parsed device for 192.168.1.50" }
        assertEquals("MyBox", d.name)
        assertEquals("AA:BB:CC:DD:EE:FF", d.mac)
        assertEquals(13520, d.projectionPort)
    }

    @Test
    fun resolvesTheAdvertisedInstanceFromAdditionalRecords() {
        val instance = "MyBox." + Mdns.SERVICE
        val host = "mybox.local"
        val reply = ByteArrayOutputStream()
        reply.write(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 4))
        reply.write(record(Mdns.SERVICE, 12, encodeName(instance)))
        reply.write(record(host, 1, byteArrayOf(-64, -88, 1, 50)))
        val text = "projectionPort=13521".toByteArray()
        reply.write(record(instance, 16, byteArrayOf(text.size.toByte()) + text))
        val service =
            ByteBuffer
                .allocate(6)
                .putInt(0)
                .putShort(13522)
                .array() + encodeName(host)
        reply.write(record(instance, 33, service))
        reply.write(record("printer.local", 1, byteArrayOf(-64, -88, 1, 60)))

        val devices = LinkedHashMap<String, Mdns.MdnsDevice>()
        Mdns.parse(reply.toByteArray(), "192.168.1.40", devices)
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
        val devices = LinkedHashMap<String, Mdns.MdnsDevice>()
        for (isInstanceFirst in listOf(true, false)) {
            val oldHost = "mybox.local"
            val first = ByteArrayOutputStream()
            first.write(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 5, 0, 0, 0, 0))
            first.write(record(Mdns.SERVICE, 12, encodeName(instance)))
            val fallback = portText(Mdns.SERVICE, 13520)
            val exact = portText(instance, 13521)
            first.write(if (isInstanceFirst) exact + fallback else fallback + exact)
            first.write(serviceRecord(instance, oldHost, 13522))
            first.write(record(oldHost, 1, byteArrayOf(-64, -88, 1, 50)))
            Mdns.parse(first.toByteArray(), source, devices)
            assertEquals(13521, devices.getValue(source).projectionPort)
            assertEquals("192.168.1.50", devices.getValue(source).ip)
        }

        val replyHeader = byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 0)
        Mdns.parse(replyHeader + serviceRecord(instance, "newbox.local", 13524), source, devices)
        assertEquals(source, devices.getValue(source).ip)
        assertEquals(13524, devices.getValue(source).port)
    }

    private fun portText(
        owner: String,
        port: Int,
    ): ByteArray {
        val value = "projectionPort=$port".toByteArray()
        return record(owner, 16, byteArrayOf(value.size.toByte()) + value)
    }

    private fun serviceRecord(
        instance: String,
        host: String,
        port: Short,
    ): ByteArray {
        val details =
            ByteBuffer
                .allocate(6)
                .putInt(0)
                .putShort(port)
                .array()
        return record(instance, 33, details + encodeName(host))
    }

    private fun record(
        owner: String,
        type: Int,
        data: ByteArray,
    ): ByteArray =
        encodeName(owner) +
            ByteBuffer
                .allocate(
                    10,
                ).putShort(type.toShort())
                .putShort(1)
                .putInt(60)
                .putShort(data.size.toShort())
                .array() +
            data

    /** 外来服务（打印机 _ipp）应答：PTR + A + TXT 全套，但不命中本服务。 */
    private fun buildForeignResponse(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 3, 0, 0, 0, 0)) // an=3
        // PTR: _ipp._tcp.local -> "HP Printer._ipp._tcp.local"
        out.write(encodeName("_ipp._tcp.local"))
        out.write(byteArrayOf(0, 12, 0, 1, 0, 0, 0, 60))
        val ptrTarget = encodeName("HP Printer._ipp._tcp.local")
        out.write(byteArrayOf((ptrTarget.size shr 8).toByte(), ptrTarget.size.toByte()))
        out.write(ptrTarget)
        // A: 192.168.1.60
        out.write(encodeName("HP-Printer.local"))
        out.write(byteArrayOf(0, 1, 0, 1, 0, 0, 0, 60)) // TYPE=A
        out.write(byteArrayOf(0, 4, -64, -88, 1, 60)) // rdLen=4 + 192.168.1.60
        // TXT: 打印机的 kv
        out.write(encodeName("HP Printer._ipp._tcp.local"))
        out.write(byteArrayOf(0, 16, 0, 1, 0, 0, 0, 60))
        val kv = "note=office"
        out.write(byteArrayOf(0, (kv.length + 1).toByte(), kv.length.toByte()))
        out.write(kv.toByteArray())
        return out.toByteArray()
    }

    @Test
    fun foreignServicePacketsCreateNoDevice() {
        // H2 回归：打印机/Chromecast 的应答不得进电视列表——只在 PTR 命中本服务时建条目
        val devices = LinkedHashMap<String, Mdns.MdnsDevice>()
        Mdns.parse(buildForeignResponse(), "192.168.1.60", devices)
        assertEquals(0, devices.size, "foreign mDNS host leaked into TV list: $devices")
    }

    @Test
    fun queryIsWellFormed() {
        val q = Mdns.buildQuery()
        // header: qdcount=1 at bytes 4-5
        assertEquals(0, q[4].toInt())
        assertEquals(1, q[5].toInt())
        var offset = 12
        for (label in "_alitv_remote_control._tcp.local".split(".")) {
            assertEquals(label.length, q[offset].toInt())
            assertEquals(label, String(q.copyOfRange(offset + 1, offset + 1 + label.length), Charsets.UTF_8))
            offset += label.length + 1
        }
        assertEquals(0, q[offset].toInt())
        // ends with QTYPE=ANY(0x00FF) QCLASS=IN(0x0001) after root label 0
        val n = q.size
        assertEquals(0, q[n - 5].toInt())
        assertEquals(0xFF, q[n - 3].toInt() and 0xFF)
        assertEquals(1, q[n - 1].toInt())
    }
}
