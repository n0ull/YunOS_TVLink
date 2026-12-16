package app.tvlink.app

/** In-memory [MediaSource] for this module's tests; each [open] starts over. */
internal class BytesMediaSource(
    override val displayName: String,
    override val mimeType: String?,
    private val bytes: ByteArray,
    override val cover: MediaSource? = null,
) : MediaSource {
    val closed =
        java.util.concurrent.atomic
            .AtomicBoolean()

    override fun open(): MediaInput =
        object : MediaInput {
            override val size = bytes.size.toLong()

            override fun readAt(
                position: Long,
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ): Int {
                if (position !in 0 until size) return -1
                val start = position.toInt()
                val count = minOf(length, bytes.size - start)
                bytes.copyInto(buffer, offset, start, start + count)
                return count
            }

            override fun close() = closed.set(true)
        }
}
