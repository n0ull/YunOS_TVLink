package app.tvlink.app

/** In-memory [MediaSource] for this module's tests; each [open] starts over. */
internal class BytesMediaSource(
    override val displayName: String,
    override val mimeType: String?,
    private val bytes: ByteArray,
    override val cover: MediaSource? = null,
) : MediaSource {
    override val totalBytes: Long = bytes.size.toLong()

    override fun open(): MediaInput =
        object : MediaInput {
            private var position = 0

            @Synchronized
            override fun read(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ): Int {
                require(offset >= 0 && length >= 0 && offset + length <= buffer.size) { "invalid read window" }
                if (length == 0) return 0
                if (position >= bytes.size) return -1
                val count = minOf(length, bytes.size - position)
                bytes.copyInto(buffer, destinationOffset = offset, startIndex = position, endIndex = position + count)
                position += count
                return count
            }

            override fun close() = Unit
        }
}
