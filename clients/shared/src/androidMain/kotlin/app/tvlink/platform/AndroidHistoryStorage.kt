package app.tvlink.platform

import android.util.AtomicFile
import app.tvlink.device.DeviceTarget
import app.tvlink.history.HistoryStorage
import app.tvlink.history.StorageResult
import app.tvlink.history.StoredTargetResult
import app.tvlink.history.TargetRecordCodec
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

actual fun platformHistoryStorage(): HistoryStorage = AndroidHistoryStorage()

private class AndroidHistoryStorage : HistoryStorage {
    private val file by lazy { AtomicFile(File(AndroidPlatform.appContext.filesDir, "history.properties")) }

    override suspend fun load(): StoredTargetResult =
        try {
            file.openRead().use { TargetRecordCodec.decode(it) }
        } catch (_: FileNotFoundException) {
            loadLegacyHistory()
        } catch (_: IOException) {
            StoredTargetResult.Failed
        }

    override suspend fun replace(target: DeviceTarget?): StorageResult {
        val bytes = TargetRecordCodec.encode(target)
        val stream =
            try {
                file.startWrite()
            } catch (_: IOException) {
                return StorageResult.FAILED
            }
        var isCommitting = false
        return try {
            stream.write(bytes)
            stream.fd.sync()
            isCommitting = true
            file.finishWrite(stream)
            val committed = file.openRead().use { TargetRecordCodec.decode(it) }
            if (committed == TargetRecordCodec.decode(bytes)) StorageResult.SAVED else StorageResult.UNCONFIRMED
        } catch (_: IOException) {
            if (isCommitting) {
                StorageResult.UNCONFIRMED
            } else {
                file.failWrite(stream)
                StorageResult.FAILED
            }
        }
    }
}
