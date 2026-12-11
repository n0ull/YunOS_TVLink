package app.tvlink.app

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * File-backed [CastCache] over one directory (Android `cacheDir/cast`, a temp dir in tests).
 * Copies stream to a `cast-<uuid>.tmp` file and are renamed to `cast-<uuid>.cache` on
 * commit, so a reader only ever sees whole copies. Entry ids are the random file stems:
 * unguessable, and validated on every open/delete so an id can never escape the directory.
 * All operations do blocking file I/O; callers run them off the main thread.
 */
class FileCastCache(
    private val castDir: File,
) : CastCache {
    /** True only when the directory is usable and every leftover copy is actually gone. */
    override suspend fun clearOnStartup(): Boolean {
        if (!castDir.isDirectory) {
            val created = runCatching { castDir.mkdirs() }.getOrDefault(false)
            if (!created && !castDir.isDirectory) return false
        }
        val leftovers = castDir.listFiles() ?: return false
        val allDeleted =
            leftovers.all { file ->
                runCatching { file.deleteRecursively() }.getOrDefault(false) &&
                    !file.exists()
            }
        return allDeleted && (castDir.listFiles()?.isEmpty() ?: false)
    }

    override fun begin(): CastCacheWriter {
        castDir.mkdirs()
        val id = "cast-${UUID.randomUUID()}"
        val target = entryFile(id, TEMP_SUFFIX)
        val stream = target.outputStream()
        return FileWriter(id, target, stream)
    }

    override fun open(entryId: String): CastCacheReader? {
        val file = entryFile(entryId, CACHE_SUFFIX).takeIf { isSafeEntryId(entryId) && it.isFile } ?: return null
        return runCatching { FileReader(file) }.getOrNull()
    }

    override fun delete(entryId: String): Boolean {
        if (!isSafeEntryId(entryId)) return false
        val committed = entryFile(entryId, CACHE_SUFFIX)
        val temp = entryFile(entryId, TEMP_SUFFIX)
        val committedGone = runCatching { !committed.exists() || committed.delete() }.getOrDefault(false)
        val tempGone = runCatching { !temp.exists() || temp.delete() }.getOrDefault(false)
        return committedGone && tempGone && !committed.exists()
    }

    private fun entryFile(
        entryId: String,
        suffix: String,
    ): File = File(castDir, "$entryId$suffix")

    private fun isSafeEntryId(entryId: String): Boolean =
        entryId.startsWith("cast-") && entryId.none { it == '/' || it == '\\' || it == '.' || it.isWhitespace() }

    private class FileWriter(
        private val id: String,
        private val tempFile: File,
        private val stream: java.io.OutputStream,
    ) : CastCacheWriter {
        private val settled = AtomicBoolean(false)
        private var written = 0L

        @Synchronized
        override fun write(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ) {
            check(!settled.get()) { "cast cache writer already settled" }
            stream.write(buffer, offset, length)
            written += length
        }

        @Synchronized
        override fun commit(): StoredMedia? {
            if (!settled.compareAndSet(false, true)) return null
            // Any failure (flush/close/rename) must close the stream and remove the temp
            // copy: a half-written .tmp left behind would only be cleared at next startup.
            try {
                stream.flush()
                stream.close()
                val committed = File(tempFile.parentFile, "$id$CACHE_SUFFIX")
                if (!tempFile.renameTo(committed)) return null
                return if (committed.isFile) StoredMedia(id, committed.length()) else null
            } catch (_: Exception) {
                return null
            } finally {
                runCatching { stream.close() }
                runCatching { tempFile.delete() }
            }
        }

        @Synchronized
        override fun discard() {
            if (!settled.compareAndSet(false, true)) return
            runCatching { stream.close() }
            runCatching { tempFile.delete() }
        }

        override fun close() = discard()

        private companion object {
            const val CACHE_SUFFIX = ".cache"
            const val TEMP_SUFFIX = ".tmp"
        }
    }

    private class FileReader(
        file: File,
    ) : CastCacheReader {
        private val randomAccess = RandomAccessFile(file, "r")
        private val closed = AtomicBoolean(false)

        override val size: Long = file.length()

        @Synchronized
        override fun readAt(
            position: Long,
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            require(offset >= 0 && length >= 0 && offset + length <= buffer.size) { "invalid read window" }
            if (closed.get() || length == 0) return if (closed.get()) -1 else 0
            if (position < 0 || position >= size) return -1
            return try {
                randomAccess.seek(position)
                randomAccess.read(buffer, offset, minOf(length.toLong(), size - position).toInt())
            } catch (_: IOException) {
                -1
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) runCatching { randomAccess.close() }
        }
    }

    private companion object {
        const val CACHE_SUFFIX = ".cache"
        const val TEMP_SUFFIX = ".tmp"
    }
}
