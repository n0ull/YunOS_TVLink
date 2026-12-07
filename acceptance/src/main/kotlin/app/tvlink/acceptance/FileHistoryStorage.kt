package app.tvlink.acceptance

import app.tvlink.app.DeviceTarget
import app.tvlink.app.HistoryRead
import app.tvlink.app.HistoryRecordCodec
import app.tvlink.app.HistoryStorage
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** The acceptance host replaces the real test file atomically, using the product record format. */
internal class FileHistoryStorage(
    private val path: Path,
) : HistoryStorage {
    override suspend fun load(): HistoryRead =
        try {
            Files.newInputStream(path).use { HistoryRecordCodec.decode(it) }
        } catch (_: NoSuchFileException) {
            HistoryRead.Empty
        }

    override suspend fun replace(target: DeviceTarget?): Boolean {
        val bytes = HistoryRecordCodec.encode(target)
        val staged = Files.createTempFile(path.parent, "history-", ".tmp")
        try {
            FileOutputStream(staged.toFile()).use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(staged, path, ATOMIC_MOVE, REPLACE_EXISTING)
            val expected = if (target == null) HistoryRead.Empty else HistoryRead.Found(target)
            return load() == expected
        } finally {
            Files.deleteIfExists(staged)
        }
    }
}
