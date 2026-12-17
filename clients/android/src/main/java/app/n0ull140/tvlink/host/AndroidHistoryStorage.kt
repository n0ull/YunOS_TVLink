package app.n0ull140.tvlink.host

import androidx.core.util.AtomicFile
import app.tvlink.app.DeviceTarget
import app.tvlink.app.HistoryRead
import app.tvlink.app.HistoryRecordCodec
import app.tvlink.app.HistoryStorage
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

internal class AndroidHistoryStorage(
    location: () -> File,
) : HistoryStorage {
    private val baseFile by lazy(location)

    // AndroidX stages the first write in a separate file on older Android versions as well.
    private val file by lazy { AtomicFile(baseFile) }

    override suspend fun load(): HistoryRead =
        synchronized(fileLock) {
            try {
                readRecord()
            } catch (missing: FileNotFoundException) {
                if (baseFile.exists() || File("${baseFile.path}.bak").exists()) throw missing
                HistoryRead.Empty
            }
        }

    override suspend fun replace(target: DeviceTarget?): Boolean =
        synchronized(fileLock) {
            val bytes = HistoryRecordCodec.encode(target)
            val stream = file.startWrite()
            try {
                stream.write(bytes)
                stream.fd.sync()
            } catch (failure: IOException) {
                file.failWrite(stream)
                throw failure
            }
            file.finishWrite(stream)
            val expected = if (target == null) HistoryRead.Empty else HistoryRead.Found(target)
            readRecord() == expected
        }

    private fun readRecord(): HistoryRead = file.openRead().use { HistoryRecordCodec.decode(it) }

    private companion object {
        // An Activity can be recreated while the previous host's background close is still running.
        val fileLock = Any()
    }
}
