package com.rustedwarfare.reforge.core.content.internal

internal fun ByteArray.hasJpegSignature() = size >= 2 && this[0] == (-1).toByte() && this[1] == (-40).toByte()

/** Scan bounded segments and entropy boundaries, without allocating a pixel surface. */
internal fun jpegHeader(bytes: ByteArray, native: Boolean = false): DecodedPngMetadata {
    require(bytes.size <= (if (native) NATIVE_IMAGE_LIMIT else 16 * 1024 * 1024) && bytes.hasJpegSignature()) { "JPEG signature or size" }
    var pos = 2
    fun byte(): Int {
        require(pos < bytes.size) { "Truncated JPEG" }
        return bytes[pos++].toInt() and 255
    }
    fun word() = byte() * 256 + byte()
    var frame: DecodedPngMetadata? = null
    var entropy = false
    var scanned = false
    var hasData = false
    val ids = mutableSetOf<Int>()
    while (pos < bytes.size) {
        val prefix = byte()
        if (entropy && prefix != 255) {
            hasData = true
            continue
        }
        require(prefix == 255)
        var marker = byte()
        while (marker == 255) marker = byte()
        if (entropy && marker == 0) {
            hasData = true
            continue
        }
        if (entropy && marker in 0xd0..0xd7) continue
        require(!entropy || hasData) { "Empty JPEG scan" }
        entropy = false
        if (marker == 0xd9) {
            require(scanned && (native || pos == bytes.size))
            return requireNotNull(frame).copy(trailer = bytes.size - pos)
        }
        require(marker in 0xc0..0xfe && marker !in 0xd0..0xd8)
        val length = word()
        val end = pos + length - 2
        require(length >= 2 && end <= bytes.size)
        when (marker) {
            in 0xc0..0xc2 -> {
                require(frame == null && length >= 11 && byte() == 8)
                val height = word()
                val width = word()
                val channels = byte()
                require(channels in setOf(1, 3) && length == 8 + 3 * channels)
                require(width > 0 && height > 0 && (if (native) width <= 8192 && height <= 8192 else width.toLong() * height * 4 <= 16L * 1024 * 1024))
                repeat(channels) {
                    require(ids.add(byte())) { "Duplicate JPEG component" }
                    val sampling = byte()
                    require(sampling shr 4 in 1..4 && (sampling and 15) in 1..4 && byte() in 0..3)
                }
                frame = DecodedPngMetadata(width, height, 6, channels)
            }
            0xda -> {
                require(frame != null && length >= 8)
                val components = byte()
                require(components in 1..frame.jpegChannels && length == 6 + 2 * components)
                val remaining = ids.toMutableSet()
                repeat(components) {
                    require(remaining.remove(byte())) { "Invalid scan component" }
                    val tables = byte()
                    require(tables shr 4 in 0..3 && (tables and 15) in 0..3)
                }
                hasData = false
                entropy = true
                scanned = true
            }
        }
        pos = end
    }
    throw IllegalArgumentException("Missing JPEG end marker")
}
