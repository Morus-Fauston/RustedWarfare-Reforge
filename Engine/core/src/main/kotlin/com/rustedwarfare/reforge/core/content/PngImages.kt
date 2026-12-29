package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.internal.readPngMetadata
import com.rustedwarfare.reforge.core.content.internal.readDecodedPngMetadata

data class PngImageDimensions(val width: Int, val height: Int)

/** Reuses the content PNG and JPEG validators on the exact bytes already captured by a caller. */
object PngImages {
    fun sharedDimensions(path: java.nio.file.Path): PngImageDimensions? =
        (path as? com.rustedwarfare.reforge.core.content.internal.SharedProceduralSprites)?.let {
            PngImageDimensions(it.size, it.size)
        }

    fun isGif(bytes: ByteArray): Boolean = com.rustedwarfare.reforge.core.content.internal.GifContent.matches(bytes)

    fun decodeGif(bytes: ByteArray, draw: (Int, Int, Int) -> Unit) {
        com.rustedwarfare.reforge.core.content.internal.GifContent(bytes).firstFrame(draw)
    }

    /** Only for a sprite already admitted and bound by a native content pack. */
    fun inspectNativeSprite(bytes: ByteArray): PngImageDimensions =
        readDecodedPngMetadata(bytes, allowIndexed = true, allowGrayAlpha = true, allowRgb = true, headerOnly = true)
            .let { PngImageDimensions(it.width, it.height) }

    // Existing trusted base atlases include RGB8. User import deliberately keeps the default admission rules.
    fun inspect(bytes: ByteArray, allowRgb: Boolean = false): PngImageDimensions =
        readPngMetadata(bytes, allowIndexed = true, allowGrayAlpha = true, allowRgb = allowRgb)
        .let { PngImageDimensions(it.width, it.height) }
}
