package com.rustedwarfare.reforge.core.content.internal

internal const val NATIVE_IMAGE_LIMIT = 64 * 1024 * 1024

/** A single image descriptor, decoded as a bounded stream onto the logical canvas. */
internal class GifContent(private val bytes: ByteArray) {
    private var cursor = 6
    private fun next(): Int {
        require(cursor < bytes.size) { "Truncated GIF" }
        return bytes[cursor++].toInt() and 255
    }
    private fun word() = next() + 256 * next()
    private fun skip(count: Int) {
        cursor += count
        require(cursor <= bytes.size) { "Truncated GIF block" }
    }
    private fun table(flags: Int): IntArray? = if (flags and 128 == 0) null else
        IntArray(2 shl (flags and 7)) { (next() shl 24) or (next() shl 16) or (next() shl 8) or 255 }

    fun firstFrame(draw: ((Int, Int, Int) -> Unit)? = null): DecodedPngMetadata {
        require(bytes.size <= NATIVE_IMAGE_LIMIT && matches(bytes))
        val width = word()
        val height = word()
        require(width in 1..8192 && height in 1..8192)
        val flags = next()
        skip(2)
        val global = table(flags)
        var transparent = -1
        while (true) {
            when (next()) {
                0x21 -> if (next() == 0xf9) {
                    require(next() == 4)
                    val alpha = next() and 1
                    skip(2)
                    transparent = next().takeIf { alpha != 0 } ?: -1
                    require(next() == 0)
                } else skipBlocks()
                0x2c -> break
                else -> throw IllegalArgumentException("Missing GIF frame")
            }
        }
        val x = word()
        val y = word()
        val w = word()
        val h = word()
        require(w > 0 && h > 0 && x + w <= width && y + h <= height)
        val layout = next()
        val palette = requireNotNull(table(layout) ?: global)
        val rows = IntArray(h) { it }
        if (layout and 64 != 0) {
            var index = 0
            for ((start, stride) in listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2))
                for (row in start until h step stride) rows[index++] = row
        }
        var emitted = 0
        decode { color ->
            require(emitted < w * h && color in palette.indices)
            if (draw != null && color != transparent) draw(x + emitted % w, y + rows[emitted / w], palette[color])
            emitted++
        }
        require(emitted == w * h) { "Incomplete GIF frame" }
        return DecodedPngMetadata(width, height, 6)
    }

    private fun skipBlocks() {
        while (true) {
            val size = next()
            if (size == 0) return
            skip(size)
        }
    }

    private inline fun decode(emit: (Int) -> Unit) {
        val minimum = next()
        require(minimum in 2..8)
        val clear = 1 shl minimum
        val end = clear + 1
        val prefix = IntArray(4096)
        val suffix = IntArray(4096) { it }
        val stack = IntArray(4097)
        var size = end + 1
        var bits = minimum + 1
        var previous = -1
        var first = 0
        var buffered = 0
        var count = 0
        var remaining = 0
        while (true) {
            while (count < bits) {
                if (remaining == 0) remaining = next()
                require(remaining > 0) { "Missing GIF stop code" }
                buffered = buffered or (next() shl count)
                count += 8
                remaining--
            }
            val code = buffered and ((1 shl bits) - 1)
            buffered = buffered ushr bits
            count -= bits
            if (code == end) break
            if (code == clear) {
                previous = -1
                size = end + 1
                bits = minimum + 1
                continue
            }
            require(code < size || code == size && previous >= 0)
            var top = 0
            var current = code
            if (code == size) {
                stack[top++] = first
                current = previous
            }
            while (current > end) {
                stack[top++] = suffix[current]
                current = prefix[current]
            }
            first = current
            emit(first)
            while (top > 0) emit(stack[--top])
            if (previous >= 0 && size < 4096) {
                prefix[size] = previous
                suffix[size++] = first
                if (size == 1 shl bits && bits < 12) bits++
            }
            previous = code
        }
        skip(remaining)
        skipBlocks()
        require(cursor < bytes.size && (bytes[cursor].toInt() and 255) in setOf(0x3b, 0x21, 0x2c))
    }

    companion object {
        fun matches(bytes: ByteArray) = bytes.size >= 6 &&
            String(bytes, 0, 6, Charsets.US_ASCII) in setOf("GIF87a", "GIF89a")
    }
}
