package com.rustedwarfare.reforge.client.assets

import com.rustedwarfare.reforge.core.content.GroundRules

/** Resolve ownership against *all* declarations, including unused intervening sheets. */
internal class TilesetSlicePlanner(atlases: List<VisualTileAtlas>) : AbstractList<VisualTileAtlas>() {
    override val size: Int get() = ordered.size
    override fun get(index: Int): VisualTileAtlas = ordered[index]

    private val ordered = atlases.sortedBy { it.firstGid }.also { sorted ->
        for (index in 1 until sorted.size) {
            require(sorted[index - 1].firstGid < sorted[index].firstGid) { "Duplicate firstgid" }
        }
    }

    fun owner(rawGid: Int): VisualTileAtlas? {
        val gid = GroundRules.stripFlipFlags(rawGid)
        if (gid == 0) return null
        var low = 0
        var high = ordered.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (ordered[mid].firstGid <= gid) low = mid + 1 else high = mid
        }
        val atlas = ordered.getOrNull(low - 1) ?: return null
        return atlas.takeIf { gid.toLong() - it.firstGid < it.tileCount }
    }

    fun active(raw: Set<Int>): Map<VisualTileAtlas, List<Int>> {
        val result = linkedMapOf<VisualTileAtlas, MutableList<Int>>()
        for (gid in raw.mapTo(sortedSetOf(), GroundRules::stripFlipFlags)) {
            val atlas = owner(gid) ?: continue
            result.getOrPut(atlas) { mutableListOf() }.add(gid)
        }
        return result
    }

    companion object {
        /** Only the deliberately repeating placeholder strips may wrap. */
        fun slices(atlas: VisualTileAtlas, gids: List<Int>, width: Int, height: Int,
                   emit: (Int, TilesetAtlasResolver.TileSliceRect) -> Unit) {
            val grid = TilesetAtlasResolver.computeAtlasGridLayout(
                width, height, atlas.pixelTileWidth, atlas.pixelTileHeight,
                atlas.margin, atlas.spacing, atlas.columns, atlas.tileCount, atlas.isPlaceholderFallback,
            )
            val misc = !atlas.isPlaceholderFallback && (atlas.name.equals("misc", true) ||
                atlas.imageSource.replace('\\', '/').substringAfterLast('/').equals("misc.png", true))
            for (gid in gids) {
                val index = gid - atlas.firstGid
                if (!atlas.isPlaceholderFallback && index >= grid.maxCapacity) continue
                val tree = misc && index == 9 && atlas.tileCount > 10 && 10 / grid.effectiveCols < grid.availRows
                val rect = TilesetAtlasResolver.sliceTileRect(grid, index, if (tree) 10 else null)
                if (atlas.isPlaceholderFallback || (rect.width == grid.pixelTileWidth && rect.height == grid.pixelTileHeight)) {
                    emit(gid, rect)
                }
            }
        }
    }
}
