package app.tvlink.cast

import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Retiring a registration seals new readers while existing readers still pin the backing file. */
class PreparedCastMedia(
    val file: File,
    val title: String = file.name,
    val cover: PreparedCastMedia? = null,
    private val onRelease: () -> Boolean = { true },
) : AutoCloseable {
    private val lock = Any()
    private var isClosed = false
    private var readers = 0
    private val released = AtomicBoolean()

    internal val isReleased: Boolean get() = released.get() && (cover == null || cover.isReleased)

    internal fun acquire(): AutoCloseable? =
        synchronized(lock) {
            if (isClosed) return null
            readers++
            val isReaderReleased = AtomicBoolean()
            AutoCloseable {
                if (isReaderReleased.compareAndSet(false, true)) releaseReader()
            }
        }

    private fun releaseReader() {
        val isReleasable =
            synchronized(lock) {
                readers--
                isClosed && readers == 0
            }
        if (isReleasable) releaseFile()
    }

    override fun close() {
        val isReleasable =
            synchronized(lock) {
                if (isClosed) return
                isClosed = true
                readers == 0
            }
        try {
            if (isReleasable) releaseFile()
        } finally {
            cover?.close()
        }
    }

    private fun releaseFile() {
        released.set(onRelease())
    }

    companion object {
        fun copyToCache(
            cache: File,
            input: InputStream,
            title: String,
            budget: Long,
            onReleaseFailure: () -> Unit,
            checkActive: () -> Unit = {},
            cover: PreparedCastMedia? = null,
        ): PreparedCastMedia? {
            var temporary: File? = null
            var isHandedOff = false
            try {
                val isCopied =
                    input.use {
                        val dir = File(cache, "cast")
                        if (!dir.isDirectory) dir.mkdirs()
                        if (!dir.isDirectory) return null
                        val target = File.createTempFile("cast-", ".cache", dir)
                        temporary = target
                        copyInputToFile(target, input, budget, checkActive)
                    }
                if (!isCopied) return null
                val file = checkNotNull(temporary)
                val media = PreparedCastMedia(file, title, cover) { releaseCacheFile(file, onReleaseFailure) }
                isHandedOff = true
                return media
            } finally {
                if (!isHandedOff) temporary?.let { releaseCacheFile(it, onReleaseFailure) }
            }
        }

        private fun releaseCacheFile(
            file: File,
            onReleaseFailure: () -> Unit,
        ): Boolean {
            val isDeleted = runCatching { file.delete() || !file.exists() }.getOrDefault(false)
            if (!isDeleted) onReleaseFailure()
            return isDeleted
        }

        private fun copyInputToFile(
            file: File,
            input: InputStream,
            budget: Long,
            checkActive: () -> Unit,
        ): Boolean {
            var copied = 0L
            file.outputStream().use { output ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    copied += count
                    if (copied > budget) return false
                    output.write(buffer, 0, count)
                }
            }
            return copied > 0
        }
    }
}
