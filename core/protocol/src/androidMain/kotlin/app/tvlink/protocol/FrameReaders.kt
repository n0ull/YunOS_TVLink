package app.tvlink.protocol

import java.io.DataInputStream
import java.io.InputStream

/** The codecs decide how many bytes to consume. A failed read loses the frame boundary. */
class IdcFrameReader(
    input: InputStream,
) {
    private val source = DataInputStream(input)

    fun readFrame(): IdcCodec.Frame? =
        try {
            IdcCodec.readFrame(source::readFully)
        } catch (_: Exception) {
            null
        }
}

class IbFrameReader(
    input: InputStream,
    private val maxBodySize: Int = IbCodec.MAX_FRAME_BODY_SIZE,
) {
    private val source = DataInputStream(input)

    fun readFrame(): IbCodec.Frame? =
        try {
            IbCodec.readFrame(maxBodySize, source::readFully)
        } catch (_: Exception) {
            null
        }
}
