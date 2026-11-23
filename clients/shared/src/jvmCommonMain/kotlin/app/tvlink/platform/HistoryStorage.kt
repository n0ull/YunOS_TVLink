package app.tvlink.platform

import app.tvlink.connection.isValidTarget
import app.tvlink.device.DeviceTarget
import app.tvlink.history.HistoryStorage
import app.tvlink.history.StoredTargetResult

expect fun platformHistoryStorage(): HistoryStorage

internal fun loadLegacyHistory(): StoredTargetResult {
    val store = KeyValueStore("device-history")
    val ip = store.getString("last.ip") ?: return StoredTargetResult.Empty
    val target =
        DeviceTarget(
            ip,
            store.getString("last.name") ?: ip,
            store.getString("last.model").orEmpty(),
            store.getString("last.uuid").orEmpty(),
            store.getString("last.mac").orEmpty(),
            store.getString("last.projectionPort")?.toIntOrNull() ?: 0,
        )
    return if (isValidTarget(target)) StoredTargetResult.Found(target) else StoredTargetResult.Corrupt
}
