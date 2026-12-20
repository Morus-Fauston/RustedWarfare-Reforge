package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.io.*
import java.nio.file.Paths
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Keep the authoritative grids and tile references, never XML, local paths or third-party image data. */
internal object EmbeddedTerrain {
    private const val MAX_CELLS = 1_048_576
    private const val MAX_BYTES = 16 shl 20
    private val layers = listOf(MovementType.LAND, MovementType.WATER, MovementType.HOVER,
        MovementType.OVER_CLIFF, MovementType.OVER_CLIFF_WATER)

    fun encode(map: MapDefinition): ByteArray = with(map) {
        require(widthTiles.toLong() * heightTiles <= MAX_CELLS)
        val output = ByteArrayOutputStream()
        val grids = layers.map(::blockingFor)
        DataOutputStream(GZIPOutputStream(output)).use { data ->
            with(CheckpointWriter(data)) {
                int(widthTiles)
                int(heightTiles)
                int(tileWidth)
                int(tileHeight)
                boolean(isStrategicAiDisabled)
                list(tileSets) {
                    int(it.firstGid)
                    string(it.imagePath.fileName.toString())
                    int(it.tileCount)
                    int(it.columns)
                    int(it.spacing)
                    int(it.margin)
                }
                list(startingUnits) {
                    string(it.unitType)
                    string(it.team.orEmpty())
                    int(it.col)
                    int(it.row)
                    double(it.worldX)
                    double(it.worldY)
                    string(it.variantType.orEmpty())
                    boolean(it.isCustomUnit)
                }
                val ground = groundGids
                for (y in 0 until heightTiles) for (x in 0 until widthTiles) {
                    int(ground[y * widthTiles + x])
                    var mask = 0
                    for (k in grids.indices) if (grids[k].isBlocked(x, y)) mask = mask or (1 shl k)
                    if (isResourcePool(x, y)) mask = mask or 32
                    if (isBuildingBlocked(x, y)) mask = mask or 64
                    if (isWater(x, y)) mask = mask or 128
                    if (isLiquid(x, y)) mask = mask or 256
                    if (isCliff(x, y)) mask = mask or 512
                    data.writeShort(mask)
                }
            }
        }
        return output.toByteArray()
    }

    fun decode(bytes: ByteArray): MapDefinition = checkedReplay {
        val output = ByteArrayOutputStream()
        GZIPInputStream(bytes.inputStream()).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MAX_BYTES)
                output.write(buffer, 0, count)
            }
        }
        val data = DataInputStream(output.toByteArray().inputStream())
        with(CheckpointReader(data)) {
            val w = int().also { require(it in 1..4096) }
            val h = int().also { require(it in 1..4096) }
            require(w * h <= MAX_CELLS)
            val tw = int().also { require(it in 1..1024) }
            val th = int().also { require(it in 1..1024) }
            val disabled = boolean()
            val sets = List(int().also { require(it in 0..1024) }) {
                val first = int().also { require(it > 0) }
                val image = string().also { require(it.matches(Regex("[^/:\\\\]+[.](?i:png|jpg|webp)"))) }
                val count = int().also { require(it in 1..MAX_CELLS || it == Int.MAX_VALUE) }
                val columns = int().also { require(it in 0..65536) }
                val spacing = int().also { require(it in 0..1024) }
                val margin = int().also { require(it in 0..1024) }
                TileSetDefinition(first, image, tw, th, Paths.get(image), emptySet(), count, columns, spacing, margin)
            }
            val spawns = List(int().also { require(it in 0..65536) }) {
                MapStartingUnit(string(), string().ifEmpty { null }, int(), int(), double(), double(),
                    string().ifEmpty { null }, boolean())
            }
            val ground = IntArray(w * h)
            val masks = Array(10) { BooleanArray(w * h) }
            for (i in ground.indices) {
                ground[i] = int()
                val mask = data.readUnsignedShort()
                for (bit in masks.indices) masks[bit][i] = mask and (1 shl bit) != 0
            }
            require(data.read() == -1)
            fun grid(index: Int) = BlockingGrid(w, h, masks[index])
            MapDefinition(w, h, tw, th, sets, ground, grid(0),
                visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, ground)),
                waterBlockingOverride = grid(1), hoverBlockingOverride = grid(2), overCliffBlockingOverride = grid(3),
                overCliffWaterBlockingOverride = grid(4), resourcePoolsOverride = masks[5], buildingBlockedOverride = masks[6],
                waterCellsOverride = masks[7], nativeLiquidCellsOverride = masks[8], cliffCellsOverride = masks[9],
                startingUnits = spawns, mapProperties = mapOf("disableAi" to disabled.toString()))
        }
    }
}
