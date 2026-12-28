package com.rustedwarfare.reforge.client.render

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.utils.BufferUtils
import com.rustedwarfare.reforge.core.content.PngImages
import java.nio.file.Files
import java.nio.file.Path

/** Round each frame independently. Never blend a neighbour into the frame boundary. */
internal class SpriteSampling(originalWidth: Int, originalHeight: Int, val frames: Int, deviceLimit: Int) {
    init { require(frames in 1..16384 && originalWidth > 0) }
    val logicalFrame = ImageLogicalSize((originalWidth / frames).coerceAtLeast(1), originalHeight)
    private val limit = minOf(2048, deviceLimit)
    val factor = when {
        maxOf(originalWidth, originalHeight) <= limit -> 1
        maxOf(originalWidth, originalHeight) <= limit * 2 -> 2
        else -> 4
    }
    val width = frames * (logicalFrame.width / factor).coerceAtLeast(1)
    val height = (originalHeight / factor).coerceAtLeast(1)
    init { require(maxOf(width, height) <= limit) { "Strip exceeds device texture limit" } }

    fun logical(region: TextureRegion): TextureRegion = if (factor == 1) region else object : TextureRegion(region) {
        override fun getRegionWidth() = logicalFrame.width
        override fun getRegionHeight() = logicalFrame.height
    }

    fun reduce(source: Pixmap): Pixmap {
        if (factor == 1 && width == source.width) return source
        try {
            val result = Pixmap(width, height, Pixmap.Format.RGBA8888)
            result.blending = Pixmap.Blending.None
            result.setFilter(Pixmap.Filter.NearestNeighbour)
            val step = width / frames
            repeat(frames) { frame ->
                result.drawPixmap(source, minOf(frame * logicalFrame.width, source.width - 1), 0, logicalFrame.width, logicalFrame.height,
                    frame * step, 0, step, height)
            }
            return result
        } finally {
            source.dispose()
        }
    }
}

internal class SpriteDecoder {
    private val limit by lazy {
        val buffer = BufferUtils.newIntBuffer(1)
        Gdx.gl.glGetIntegerv(GL20.GL_MAX_TEXTURE_SIZE, buffer)
        buffer.get(0).takeIf { it > 0 } ?: 2048
    }
    val sizes = mutableMapOf<Pair<Path, Int>, SpriteSampling>()
    fun load(path: Path, frames: Int = 1): Pixmap {
        PngImages.sharedDimensions(path)?.let { size ->
            val layout = SpriteSampling(size.width, size.height, frames, limit)
            sizes[path to frames] = layout
            return layout.reduce(SharedSpriteDrawing.draw(path.fileName.toString(), size.width))
        }
        val head = ByteArray(6)
        java.io.DataInputStream(Files.newInputStream(path)).use { it.readFully(head) }
        if (PngImages.isGif(head)) {
            require(Files.size(path) <= 64L * 1024 * 1024)
            val bytes = Files.readAllBytes(path)
            val dimensions = PngImages.inspectNativeSprite(bytes)
            val layout = SpriteSampling(dimensions.width, dimensions.height, frames, limit)
            sizes[path to frames] = layout
            val result = Pixmap(layout.width, layout.height, Pixmap.Format.RGBA8888)
            result.blending = Pixmap.Blending.None
            val frame = layout.logicalFrame.width
            val step = layout.width / frames
            PngImages.decodeGif(bytes) { x, y, color ->
                val dx = x / frame * step + (x % frame) * step / frame
                val dy = y * layout.height / dimensions.height
                if (dx < layout.width) result.drawPixel(dx, dy, color)
                if (x == dimensions.width - 1 && dimensions.width < frames)
                    for (extra in dimensions.width until frames) result.drawPixel(extra, dy, color)
            }
            return result
        }
        val pixels = Pixmap(Gdx.files.absolute(path.toString()))
        val layout = try {
            SpriteSampling(pixels.width, pixels.height, frames, limit)
        } catch (bad: IllegalArgumentException) {
            pixels.dispose()
            throw bad
        }
        sizes[path to frames] = layout
        return layout.reduce(pixels)
    }
}
