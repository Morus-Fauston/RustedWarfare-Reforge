package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.render.SpriteSampling
import com.rustedwarfare.reforge.core.content.PngImages
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.*

class ModSpriteSamplingTest {
    @Test fun samplingPreservesLogicalFrameSizeAndAtlasAlignment() {
        for (size in listOf(3000, 6000)) {
            val image = BufferedImage(size, size, BufferedImage.TYPE_BYTE_BINARY)
            val bytes = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
            val canvas = PngImages.inspectNativeSprite(bytes)
            val layout = SpriteSampling(canvas.width, canvas.height, 8, 4096)
            assertEquals(size / 1500, layout.factor)
            assertEquals(0, layout.width % 8)
            assertEquals(1500, layout.height)
            assertEquals(size / 8, layout.logicalFrame.width)
            assertEquals(size, layout.logicalFrame.height)
            assertFails { PngImages.inspect(bytes) }
        }
        assertEquals(4, SpriteSampling(3000, 500, 3, 1024).factor)
        assertEquals(1, SpriteSampling(2048, 512, 4, 2048).factor)
    }

    @Test fun gifUsesPaletteAndFirstFrameRegardlessOfSuffix() {
        val gif = BufferedImage(64, 81, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until gif.height) for (x in 0 until gif.width)
            gif.setRGB(x, y, if ((x * y) % 5 == 0) 0xff0000 else 0x0000ff)
        val source = ByteArrayOutputStream().also { ImageIO.write(gif, "gif", it) }.toByteArray()
        for (version in "79") {
            source[4] = version.code.toByte()
            var pixels = 0
            PngImages.decodeGif(source) { x, y, rgba ->
                assertEquals((gif.getRGB(x, y) shl 8) or 255, rgba)
                pixels++
            }
            assertEquals(64 * 81, pixels)
            assertFails { PngImages.inspectNativeSprite(source.copyOf(source.size - 2)) }
        }
    }
}
