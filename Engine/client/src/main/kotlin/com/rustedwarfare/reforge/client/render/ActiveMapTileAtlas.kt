package com.rustedwarfare.reforge.client.render

import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.TextureRegion

/** Each store owns its pages. Retain only the shelf cursors after the synchronous region upload. */
internal class ActiveMapTileAtlas {
    private val pages = mutableListOf<Page>()
    private var drawing = false
    private var bound: Texture? = null

    // SpriteCache asks the first texture of every visible chunk to bind, even
    // when the previous chunk ended on that page. Only coalesce inside our pass.
    inline fun drawChunks(draw: () -> Unit) {
        drawing = true
        try {
            draw()
        } finally {
            bound = null
            drawing = false
        }
    }

    fun clear() {
        pages.clear() // The store's tracked terrain textures own disposal.
        bound = null
    }

    private inner class Page : Texture(SIZE, SIZE, Pixmap.Format.RGBA8888) {
        var x = 0
        var y = 0
        var rowHeight = 0

        override fun bind() {
            if (drawing && bound === this) return
            super.bind()
            if (drawing) bound = this
        }

        fun fits(w: Int, h: Int): Boolean {
            if (x + w <= SIZE) return y + h <= SIZE
            if (y + rowHeight + h > SIZE) return false
            x = 0
            y += rowHeight
            rowHeight = 0
            return true
        }
    }

    fun add(store: BattlefieldAtlasStore, gid: Int, source: Pixmap, x: Int, y: Int, w: Int, h: Int) {
        if (gid in store.tiles) return
        require(w in 1..SIZE - 2 && h in 1..SIZE - 2) { "Terrain tile exceeds page: ${w}x$h" }
        val page = pages.firstOrNull { it.fits(w + 2, h + 2) } ?: Page().also {
            store.ownedTextures += it
            it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
            pages.add(it)
            store.loadedTerrainTextureCount++
        }
        val slot = Pixmap(w + 2, h + 2, Pixmap.Format.RGBA8888)
        try {
            slot.blending = Pixmap.Blending.None
            slot.drawPixmap(source, 1, 1, x, y, w, h)
            slot.drawPixmap(source, 1, 0, x, y, w, 1)
            slot.drawPixmap(source, 1, h + 1, x, y + h - 1, w, 1)
            for (row in 0..h + 1) {
                val sy = y + (row - 1).coerceIn(0, h - 1)
                slot.drawPixel(0, row, source.getPixel(x, sy))
                slot.drawPixel(w + 1, row, source.getPixel(x + w - 1, sy))
            }
            page.draw(slot, page.x, page.y)
        } finally {
            slot.dispose()
        }
        store.tiles[gid] = TextureRegion(page, page.x + 1, page.y + 1, w, h)
        store.tileAverageColors[gid] = TerrainTileColorSampler.samplePixmapTile(source, x, y, w, h)
        page.x += w + 2
        page.rowHeight = maxOf(page.rowHeight, h + 2)
    }

    private companion object { const val SIZE = 2048 }
}
