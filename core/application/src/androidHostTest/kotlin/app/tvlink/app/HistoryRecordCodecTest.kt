package app.tvlink.app

import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HistoryRecordCodecTest {
    @Test
    fun unicodeMetadataRoundTripsAsIso88591Properties() {
        val target =
            DeviceTarget(
                ip = "fe80::12%wlan0",
                name = "客厅🎬",
                model = "电视",
                uuid = "a=b",
                mac = "00:11:22:33:44:55",
                projectionPort = 65535,
            )
        val encoded = HistoryRecordCodec.encode(target)

        assertTrue(encoded.toString(Charsets.ISO_8859_1).contains("\\u5BA2", ignoreCase = true))
        assertEquals(HistoryRead.Found(target), HistoryRecordCodec.decode(encoded.inputStream()))
        val properties = Properties().apply { load(encoded.inputStream()) }
        val fields = setOf("schema", "ip", "name", "model", "uuid", "mac", "projectionPort")
        assertEquals(fields, properties.stringPropertyNames())
    }

    @Test
    fun forgetContainsOnlyTheSchemaAndMissingPortDefaultsToZero() {
        val empty = HistoryRecordCodec.encode(null)
        val properties = Properties().apply { load(empty.inputStream()) }
        assertEquals(setOf("schema"), properties.stringPropertyNames())
        assertEquals("2", properties.getProperty("schema"))
        assertEquals(HistoryRead.Empty, HistoryRecordCodec.decode(empty.inputStream()))
        assertEquals(HistoryRead.Found(DeviceTarget("127.0.0.1")), decode("schema=2\nip=127.0.0.1\n"))
    }

    @Test
    fun historySizeIsCheckedBeforeParsing() {
        val record = "schema=2\nip=127.0.0.1\n#"
        val padded = record.padEnd(8192, 'a')
        assertEquals(HistoryRead.Found(DeviceTarget("127.0.0.1")), decode(padded))
        assertEquals(HistoryRead.Corrupt, decode(padded + "a"))
    }

    @Test
    fun unsupportedSchemasAndCorruptRecordsAreDistinguished() {
        for (schema in listOf("1", "3")) {
            assertEquals(HistoryRead.Unsupported, decode("schema=$schema\nip=127.0.0.1\n"))
        }
        val invalid =
            listOf(
                "schema=2\nname=TV",
                "schema=2\nip=tv.local",
                "schema=2\nip=127.0.0.1\nprojectionPort=65536",
                "schema=2\nip=127.0.0.1\nname=\\uZZZZ",
                "schema=2\nip=127.0.0.1\nname=\\uD800",
            )
        invalid.forEach { assertEquals(HistoryRead.Corrupt, decode(it), it) }
    }

    @Test
    fun metadataBoundsCountUtf8Bytes() {
        val target = DeviceTarget(ip = "127.0.0.1", name = "é".repeat(128), mac = "é".repeat(32))
        val encoded = HistoryRecordCodec.encode(target)
        assertEquals(HistoryRead.Found(target), HistoryRecordCodec.decode(encoded.inputStream()))
        assertFailsWith<IllegalArgumentException> { HistoryRecordCodec.encode(target.copy(name = target.name + "a")) }
        assertFailsWith<IllegalArgumentException> { HistoryRecordCodec.encode(target.copy(mac = target.mac + "a")) }
        assertFailsWith<IllegalArgumentException> { HistoryRecordCodec.encode(target.copy(model = "电".repeat(86))) }
        assertFailsWith<IllegalArgumentException> { HistoryRecordCodec.encode(target.copy(uuid = "电".repeat(86))) }
    }

    private fun decode(text: String): HistoryRead = HistoryRecordCodec.decode(text.byteInputStream(Charsets.ISO_8859_1))
}
