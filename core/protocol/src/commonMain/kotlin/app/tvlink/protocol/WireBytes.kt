package app.tvlink.protocol

/** Signed network-order integers are shared by the frame headers and module payloads. */
fun ByteArray.readIntBE(offset: Int): Int {
    require(offset in 0..size - Int.SIZE_BYTES) { "Truncated integer at $offset of $size bytes" }
    val high = this[offset].toInt() shl 24
    val middleHigh = (this[offset + 1].toInt() and 0xff) shl 16
    val middleLow = (this[offset + 2].toInt() and 0xff) shl 8
    val low = this[offset + 3].toInt() and 0xff
    return high or middleHigh or middleLow or low
}

fun ByteArray.writeIntBE(
    offset: Int,
    value: Int,
) {
    require(offset in 0..size - Int.SIZE_BYTES) { "No space for integer at $offset of $size bytes" }
    this[offset] = (value ushr 24).toByte()
    this[offset + 1] = (value ushr 16).toByte()
    this[offset + 2] = (value ushr 8).toByte()
    this[offset + 3] = value.toByte()
}
