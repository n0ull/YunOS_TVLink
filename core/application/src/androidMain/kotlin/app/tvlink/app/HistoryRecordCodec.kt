package app.tvlink.app

import app.tvlink.protocol.IpLiterals
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Properties

/** Shared by the platform storage adapters so the same bounds apply to loads and readback. */
object HistoryRecordCodec {
    fun decode(input: InputStream): HistoryRead {
        val bytes = ByteArray(MAX_RECORD_BYTES + 1)
        var size = 0
        while (size < bytes.size) {
            val read = input.read(bytes, size, bytes.size - size)
            if (read < 0) break
            size += read
        }
        if (size > MAX_RECORD_BYTES) return HistoryRead.Corrupt
        val properties = Properties()
        try {
            properties.load(bytes.inputStream(0, size))
        } catch (_: IllegalArgumentException) {
            return HistoryRead.Corrupt
        }
        val schema = properties.getProperty("schema") ?: return HistoryRead.Corrupt
        if (schema != SCHEMA) return HistoryRead.Unsupported
        val ip = properties.getProperty("ip")
        if (ip == null) return if (properties.size == 1) HistoryRead.Empty else HistoryRead.Corrupt
        val projectionPort = properties.getProperty("projectionPort", "0").toIntOrNull() ?: return HistoryRead.Corrupt
        val target =
            DeviceTarget(
                ip = ip,
                name = properties.getProperty("name", ""),
                model = properties.getProperty("model", ""),
                uuid = properties.getProperty("uuid", ""),
                mac = properties.getProperty("mac", ""),
                projectionPort = projectionPort,
            )
        return if (target.isValidHistoryTarget()) HistoryRead.Found(target) else HistoryRead.Corrupt
    }

    fun encode(target: DeviceTarget?): ByteArray {
        val properties = Properties()
        properties.setProperty("schema", SCHEMA)
        if (target != null) {
            require(target.isValidHistoryTarget()) { "Invalid history target" }
            properties.setProperty("ip", target.ip)
            properties.setProperty("name", target.name)
            properties.setProperty("model", target.model)
            properties.setProperty("uuid", target.uuid)
            properties.setProperty("mac", target.mac)
            properties.setProperty("projectionPort", target.projectionPort.toString())
        }
        // Use the byte-stream overload to keep the Properties encoding on Android and JVM.
        val output = ByteArrayOutputStream()
        properties.store(output, null)
        val record = output.toByteArray()
        require(record.size <= MAX_RECORD_BYTES) { "History record exceeds $MAX_RECORD_BYTES bytes" }
        return record
    }

    private fun DeviceTarget.isValidHistoryTarget(): Boolean {
        if (!IpLiterals.isIpLiteral(ip) || projectionPort !in 0..65535) return false
        val fields = listOf(name to 256, model to 256, uuid to 256, mac to 64)
        return fields.all { (text, limit) ->
            text.length <= limit && Charsets.UTF_8.newEncoder().canEncode(text) &&
                text.toByteArray(Charsets.UTF_8).size <= limit
        }
    }

    private const val SCHEMA = "2"
    private const val MAX_RECORD_BYTES = 8192
}
