package com.rustedwarfare.reforge.client.outgame

import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.rustedwarfare.reforge.client.assets.PreparedVisualAssets
import com.rustedwarfare.reforge.client.assets.UiTheme
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path

/** Only immutable metadata and a completed pixel buffer cross the queue. */
internal class PickerImage(
    val pixels: Pixmap,
    val worldWidth: Float,
    val worldHeight: Float,
    val spawns: List<Pair<Float, Float>>,
    val companion: Boolean,
) {
    fun upload(): PickerTile {
        val texture = Texture(pixels)
        try {
            texture.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear)
            return PickerTile(texture, worldWidth, worldHeight, spawns, companion)
        } catch (failure: Throwable) {
            texture.dispose()
            throw failure
        }
    }
}

internal class PickerTile(
    val texture: Texture,
    val worldWidth: Float,
    val worldHeight: Float,
    val spawns: List<Pair<Float, Float>>,
    val companion: Boolean,
)

/** Bound at page entry. Never consult the live pack controller on the decoder thread. */
internal class PickerSource(
    val theme: UiTheme,
    val visuals: PreparedVisualAssets?,
    private val directory: Path?,
) {
    val signature = RealBiomeMapPreviewSynthesizer.visualContextSignature(visuals, directory)

    fun load(entry: MapPickerEntry): PickerImage {
        PickerIo.current.lookups++
        val map = entry.mapDefinition
        val points = entry.spawnPointsNormalized
        val embeddedPng = if (entry.sampleBadge != null) null else entry.loadEmbeddedPreviewBytes()?.let { bytes ->
            try {
                readCompanionBytes(bytes)
            } catch (_: Exception) {
                null
            }
        }
        val png = if (entry.sampleBadge != null) null else embeddedPng ?: entry.thumbnailPath?.let { path ->
            try {
                readCompanion(path)
            } catch (_: Exception) {
                null
            }
        }
        // Stock PNGs are already letterboxed and numbered. Preserve their entire canvas,
        // including the margins. Extra badges would both double-label and stretch the map.
        if (png != null && entry.id.startsWith("orig:")) {
            return PickerImage(png, png.width.toFloat(), png.height.toFloat(), emptyList(), true)
        }
        val pixels = png ?: RealBiomeMapPreviewSynthesizer.renderPreviewPixmap(map, if (entry.sampleBadge != null) 512 else 256, theme, visuals, directory)
        return PickerImage(
            pixels, map.widthTiles.toFloat() * map.tileWidth, map.heightTiles.toFloat() * map.tileHeight,
            points.take(10), png != null,
        )
    }

    // Cap native decode dimensions and input size before handing optional user images to Pixmap.
    private fun readCompanion(path: Path): Pixmap? {
        val length = Files.size(path)
        if (length !in 33L..4_194_304L) return null
        val bytes = ByteArray(length.toInt())
        java.io.DataInputStream(Files.newInputStream(path)).use { it.readFully(bytes) }
        return readCompanionBytes(bytes)
    }

    private fun readCompanionBytes(bytes: ByteArray): Pixmap? {
        if (bytes.size !in 33..4_194_304) return null
        val header = ByteBuffer.wrap(bytes)
        if (header.long != -8552249625308161526L || header.int != 13 || header.int != 0x49484452) return null
        if (header.int !in 1..1024 || header.int !in 1..1024) return null
        val raw = Pixmap(bytes, 0, bytes.size)
        val edge = maxOf(raw.width, raw.height)
        if (edge <= 256) return raw
        try {
            val small = Pixmap((raw.width * 256 / edge).coerceAtLeast(1), (raw.height * 256 / edge).coerceAtLeast(1), Pixmap.Format.RGBA8888)
            try {
                small.blending = Pixmap.Blending.None
                small.filter = Pixmap.Filter.BiLinear
                small.drawPixmap(raw, 0, 0, raw.width, raw.height, 0, 0, small.width, small.height)
                return small
            } catch (failure: Throwable) {
                small.dispose()
                throw failure
            }
        } finally {
            raw.dispose()
        }
    }
}

/** Per-thread boundary counts. Background progress never masks a synchronous access. */
internal class PickerIo private constructor() {
    var lookups = 0
    var parses = 0

    companion object {
        private val counts = object : ThreadLocal<PickerIo>() {
            override fun initialValue() = PickerIo()
        }

        val current: PickerIo get() = checkNotNull(counts.get())

        fun load(path: Path, roots: List<Path>): com.rustedwarfare.reforge.core.content.ContentResult<com.rustedwarfare.reforge.core.content.MapDefinition> {
            current.parses++
            return com.rustedwarfare.reforge.core.content.ContentLoader.loadMap(path, roots)
        }

        fun loadMapPackage(path: Path): com.rustedwarfare.reforge.core.content.ContentResult<com.rustedwarfare.reforge.core.content.LoadedMapPackage> {
            current.parses++
            return com.rustedwarfare.reforge.core.content.ContentLoader.loadMapPackage(path)
        }
    }
}
