package app.tvlink.protocol

import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

internal class HandshakeDeadline(
    timeoutMillis: Int,
) {
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.toLong())

    fun hasTime(): Boolean = deadline - System.nanoTime() > 0

    fun remainingMillis(): Int {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) throw SocketTimeoutException("Handshake deadline expired")
        // Round up so a sub-millisecond remainder never becomes a blocking timeout of zero.
        return (TimeUnit.NANOSECONDS.toMillis(remaining - 1) + 1).toInt()
    }

    fun input(socket: Socket): InputStream {
        val source = socket.getInputStream()
        return object : InputStream() {
            override fun read(): Int {
                socket.soTimeout = remainingMillis()
                return source.read()
            }

            override fun read(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ): Int {
                // Frame readers use readFully, which can require many socket reads for one frame.
                socket.soTimeout = remainingMillis()
                return source.read(buffer, offset, length)
            }
        }
    }
}
