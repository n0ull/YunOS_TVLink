package app.tvlink.history

import app.tvlink.connection.isValidTarget
import app.tvlink.device.DeviceTarget
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Properties

interface HistoryStorage {
    suspend fun load(): StoredTargetResult

    suspend fun replace(target: DeviceTarget?): StorageResult
}

sealed interface StoredTargetResult {
    data class Found(
        val target: DeviceTarget,
    ) : StoredTargetResult

    data object Empty : StoredTargetResult

    data object Unsupported : StoredTargetResult

    data object Corrupt : StoredTargetResult

    data object Failed : StoredTargetResult
}

enum class StorageResult { SAVED, FAILED, UNCONFIRMED }

object NoHistoryStorage : HistoryStorage {
    override suspend fun load(): StoredTargetResult = StoredTargetResult.Empty

    override suspend fun replace(target: DeviceTarget?): StorageResult = StorageResult.SAVED
}

/** One bounded, versioned record; runtime channel credentials are deliberately omitted. */
object TargetRecordCodec {
    fun encode(target: DeviceTarget?): ByteArray {
        val properties = Properties()
        properties["schema"] = "1"
        if (target != null) {
            require(isValidTarget(target))
            properties["ip"] = target.ip
            properties["name"] = target.name
            properties["model"] = target.model
            properties["uuid"] = target.uuid
            properties["mac"] = target.mac
            properties["projectionPort"] = target.projectionPort.toString()
        }
        return ByteArrayOutputStream().use {
            properties.store(it, null)
            it.toByteArray()
        }
    }

    fun decode(stream: InputStream): StoredTargetResult {
        val bytes = ByteArray(8_193)
        val input = stream.buffered()
        var count = 0
        while (count < bytes.size) {
            val next = input.read()
            if (next < 0) return decode(bytes.copyOf(count))
            bytes[count++] = next.toByte()
        }
        return StoredTargetResult.Corrupt
    }

    fun decode(bytes: ByteArray): StoredTargetResult {
        if (bytes.size > 8_192) return StoredTargetResult.Corrupt
        return try {
            val properties = Properties().apply { load(ByteArrayInputStream(bytes)) }
            if (properties.getProperty("schema") != "1") return StoredTargetResult.Unsupported
            val ip = properties.getProperty("ip") ?: return StoredTargetResult.Empty
            val target =
                DeviceTarget(
                    ip,
                    properties.getProperty("name", ""),
                    properties.getProperty("model", ""),
                    properties.getProperty("uuid", ""),
                    properties.getProperty("mac", ""),
                    properties.getProperty("projectionPort", "0").toIntOrNull() ?: return StoredTargetResult.Corrupt,
                )
            if (isValidTarget(target)) StoredTargetResult.Found(target) else StoredTargetResult.Corrupt
        } catch (_: IllegalArgumentException) {
            StoredTargetResult.Corrupt
        }
    }
}
