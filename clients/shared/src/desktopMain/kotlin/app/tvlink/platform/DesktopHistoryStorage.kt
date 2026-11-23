package app.tvlink.platform

import app.tvlink.device.DeviceTarget
import app.tvlink.history.HistoryStorage
import app.tvlink.history.StorageResult
import app.tvlink.history.StoredTargetResult
import app.tvlink.history.TargetRecordCodec
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

actual fun platformHistoryStorage(): HistoryStorage =
    DesktopHistoryStorage(File(System.getProperty("user.home"), ".tvlink/history.properties"))

internal class DesktopHistoryStorage(
    private val file: File,
) : HistoryStorage {
    override suspend fun load(): StoredTargetResult =
        try {
            if (!file.exists()) {
                loadLegacyHistory()
            } else if (file.length() > 8_192) {
                StoredTargetResult.Corrupt
            } else {
                file.inputStream().use { TargetRecordCodec.decode(it) }
            }
        } catch (_: IOException) {
            StoredTargetResult.Failed
        }

    override suspend fun replace(target: DeviceTarget?): StorageResult {
        val bytes = TargetRecordCodec.encode(target)
        val parent = file.absoluteFile.parentFile
        var temporary: File? = null
        return try {
            Files.createDirectories(parent.toPath())
            temporary = Files.createTempFile(parent.toPath(), "history-", ".tmp").toFile()
            FileOutputStream(temporary).use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            StorageResult.SAVED
        } catch (_: AtomicMoveNotSupportedException) {
            StorageResult.FAILED
        } catch (_: IOException) {
            StorageResult.UNCONFIRMED
        } finally {
            temporary?.delete()
        }
    }
}
