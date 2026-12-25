package com.rustedwarfare.reforge.core.content

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path

/**
 * Deterministic `RWTM` `32x32` sparse-chunk binary terrain codec (`tiles.bin`, ADR-031 Decision 1).
 *
 * Empty void `32x32` chunks (all layer GIDs == 0 and default void blocking semantics) emit zero
 * index entries and zero tile payload bytes on disk, and restore losslessly on load.
 */
object TilesBinCodec {
    private val MAGIC = byteArrayOf('R'.code.toByte(), 'W'.code.toByte(), 'T'.code.toByte(), 'M'.code.toByte())
    const val FORMAT_VERSION: Int = 1
    const val CHUNK_SIZE: Int = 32
    const val MAX_MAP_CELLS: Long = 4_194_304L
    const val MAX_CHUNKS_PER_AXIS: Int = 65_536
    const val MAX_DIMENSION_TILES: Int = MAX_CHUNKS_PER_AXIS * CHUNK_SIZE

    private const val HEADER_BYTES: Int = 32
    private const val INDEX_ENTRY_BYTES: Int = 12
    private const val FLAG_HAS_PREBAKED_SEMANTICS: Int = 1 shl 0
    private const val FLAG_WIDE_PALETTE_INDEX: Int = 1 shl 1
    private const val ALLOWED_HEADER_FLAGS: Int = FLAG_HAS_PREBAKED_SEMANTICS or FLAG_WIDE_PALETTE_INDEX

    private const val SHORT_FLIP_H: Int = 0x8000
    private const val SHORT_FLIP_V: Int = 0x4000
    private const val SHORT_FLIP_D: Int = 0x2000
    private const val SHORT_INDEX_MASK: Int = 0x1FFF
    private const val MAX_NARROW_PALETTE: Int = SHORT_INDEX_MASK

    const val SEM_LAND_BLOCKED: Int = 1 shl 0
    const val SEM_WATER_BLOCKED: Int = 1 shl 1
    const val SEM_HOVER_BLOCKED: Int = 1 shl 2
    const val SEM_OVER_CLIFF_BLOCKED: Int = 1 shl 3
    const val SEM_OVER_CLIFF_WATER_BLOCKED: Int = 1 shl 4
    const val SEM_RESOURCE_POOL: Int = 1 shl 5
    const val SEM_BUILDING_BLOCKED: Int = 1 shl 6
    const val SEM_WATER_CELL: Int = 1 shl 7
    const val SEM_NATIVE_LIQUID_CELL: Int = 1 shl 8
    const val SEM_CLIFF_CELL: Int = 1 shl 9
    private const val ALLOWED_SEMANTIC_MASK: Int = (1 shl 10) - 1

    /** Default semantics for an omitted empty void cell (impassable to all grounded/water layers). */
    const val VOID_CELL_SEMANTICS: Short = (
        SEM_LAND_BLOCKED or
            SEM_WATER_BLOCKED or
            SEM_HOVER_BLOCKED or
            SEM_OVER_CLIFF_BLOCKED or
            SEM_OVER_CLIFF_WATER_BLOCKED
        ).toShort()

    /** Decoded `tiles.bin` payload plus sparse-storage inspection statistics. */
    class DecodedTilesBin(
        val widthTiles: Int,
        val heightTiles: Int,
        val visualLayers: List<MapVisualLayer>,
        private val semantics: ShortArray,
        val paletteCount: Int,
        val nonEmptyChunkCount: Int,
        val totalChunkCount: Int,
        val chunkPayloadBytes: Int,
    ) {
        fun cellSemanticsCopy(): ShortArray = semantics.copyOf()
        fun semanticAt(index: Int): Int = semantics[index].toInt() and 0xFFFF
    }

    /** Computes pre-baked per-cell static semantics from visual layers and tileset declarations. */
    fun bakeCellSemantics(
        widthTiles: Int,
        heightTiles: Int,
        tileSets: List<TileSetDefinition>,
        groundRawGids: IntArray,
        itemsRawGids: IntArray? = null,
    ): ShortArray {
        val cellCount = widthTiles * heightTiles
        require(groundRawGids.size == cellCount) { "groundRawGids size mismatch" }
        if (itemsRawGids != null) require(itemsRawGids.size == cellCount) { "itemsRawGids size mismatch" }
        val result = ShortArray(cellCount)
        for (index in 0 until cellCount) {
            result[index] = bakeSingleCellSemantics(tileSets, groundRawGids[index], itemsRawGids?.get(index) ?: 0)
        }
        return result
    }

    fun bakeSingleCellSemantics(
        tileSets: List<TileSetDefinition>,
        groundRawGid: Int,
        itemRawGid: Int,
    ): Short {
        val gClean = GroundRules.stripFlipFlags(groundRawGid)
        val iClean = GroundRules.stripFlipFlags(itemRawGid)
        val groundSet = if (gClean == 0) null else GroundRules.owner(tileSets, gClean)
        val groundLocal = if (groundSet != null) gClean - groundSet.firstGid else -1

        var cellLand = if (gClean == 0) true else GroundRules.blocked(tileSets, gClean, MovementType.LAND)
        var cellWater = if (gClean == 0) true else GroundRules.blocked(tileSets, gClean, MovementType.WATER)
        var cellHover = if (gClean == 0) true else GroundRules.blocked(tileSets, gClean, MovementType.HOVER)
        var cellOverCliff = if (gClean == 0) true else GroundRules.blocked(tileSets, gClean, MovementType.OVER_CLIFF)
        var cellOverCliffWater = if (gClean == 0) true else GroundRules.blocked(tileSets, gClean, MovementType.OVER_CLIFF_WATER)
        var cellPool = if (gClean == 0) false else GroundRules.resourcePool(tileSets, gClean)
        var cellBuildBlocked = if (gClean == 0) false else GroundRules.buildingBlocked(tileSets, gClean)
        var cellIsWater = if (gClean == 0) false else GroundRules.liquid(tileSets, gClean)
        var cellIsNativeLiquid = if (gClean == 0) false else GroundRules.nativeLiquid(tileSets, gClean)
        var cellIsCliff = if (gClean == 0) false else GroundRules.cliff(tileSets, gClean)
        val groundHardBlocked = groundSet == null || groundLocal in groundSet.blockedTileIds
        val groundHoverHardBlocked = groundSet == null || groundLocal in groundSet.hoverBlockedTileIds
        val groundOverCliffHardBlocked = groundSet == null || groundLocal in groundSet.overCliffBlockedTileIds
        val groundIsLava = groundSet != null && groundLocal in groundSet.lavaTileIds

        if (iClean != 0) {
            val itemSet = GroundRules.owner(tileSets, iClean)
            if (itemSet != null) {
                val local = iClean - itemSet.firstGid
                if (local in itemSet.resourcePoolTileIds) cellPool = true
                if (local in itemSet.buildingBlockedTileIds) cellBuildBlocked = true

                val itemIsBridge = local in itemSet.waterBridgeTileIds
                val itemIsWater = local in itemSet.waterTileIds
                val itemIsLava = local in itemSet.lavaTileIds
                val itemBlocked = local in itemSet.blockedTileIds
                val itemHoverBlocked = local in itemSet.hoverBlockedTileIds
                val itemOverCliffBlocked = local in itemSet.overCliffBlockedTileIds

                if (itemIsBridge) {
                    if (cellIsWater && !groundHardBlocked) {
                        cellLand = itemBlocked
                        cellOverCliff = itemOverCliffBlocked || groundOverCliffHardBlocked
                        cellWater = itemBlocked
                        cellIsWater = false
                        cellIsNativeLiquid = groundIsLava || itemIsLava
                    } else {
                        if (itemBlocked) {
                            cellLand = true
                            cellWater = true
                        }
                        if (itemHoverBlocked) cellHover = true
                        if (itemOverCliffBlocked) {
                            cellOverCliff = true
                            cellOverCliffWater = true
                        }
                    }
                    if (itemHoverBlocked || groundHoverHardBlocked) cellHover = true
                } else {
                    if (itemIsWater) {
                        cellLand = true
                        cellOverCliff = true
                        cellIsWater = true
                        cellIsNativeLiquid = true
                        cellWater = groundHardBlocked || itemBlocked
                    }
                    if (itemIsLava) cellIsNativeLiquid = true
                    if (itemBlocked) {
                        cellLand = true
                        cellWater = true
                    }
                    if (itemHoverBlocked) cellHover = true
                    if (itemOverCliffBlocked) {
                        cellOverCliff = true
                        cellOverCliffWater = true
                    }
                }
                if (itemHoverBlocked && !itemOverCliffBlocked) {
                    cellIsCliff = true
                } else if (itemOverCliffBlocked) {
                    cellIsCliff = false
                }
            }
        }

        return packSemantics(
            landBlocked = cellLand,
            waterBlocked = cellWater,
            hoverBlocked = cellHover,
            overCliffBlocked = cellOverCliff,
            overCliffWaterBlocked = cellOverCliffWater,
            resourcePool = cellPool,
            buildingBlocked = cellBuildBlocked,
            waterCell = cellIsWater,
            nativeLiquidCell = cellIsNativeLiquid,
            cliffCell = cellIsCliff,
        )
    }

    fun packSemantics(
        landBlocked: Boolean,
        waterBlocked: Boolean,
        hoverBlocked: Boolean,
        overCliffBlocked: Boolean,
        overCliffWaterBlocked: Boolean,
        resourcePool: Boolean,
        buildingBlocked: Boolean,
        waterCell: Boolean,
        nativeLiquidCell: Boolean,
        cliffCell: Boolean,
    ): Short {
        var bits = 0
        if (landBlocked) bits = bits or SEM_LAND_BLOCKED
        if (waterBlocked) bits = bits or SEM_WATER_BLOCKED
        if (hoverBlocked) bits = bits or SEM_HOVER_BLOCKED
        if (overCliffBlocked) bits = bits or SEM_OVER_CLIFF_BLOCKED
        if (overCliffWaterBlocked) bits = bits or SEM_OVER_CLIFF_WATER_BLOCKED
        if (resourcePool) bits = bits or SEM_RESOURCE_POOL
        if (buildingBlocked) bits = bits or SEM_BUILDING_BLOCKED
        if (waterCell) bits = bits or SEM_WATER_CELL
        if (nativeLiquidCell) bits = bits or SEM_NATIVE_LIQUID_CELL
        if (cliffCell) bits = bits or SEM_CLIFF_CELL
        return bits.toShort()
    }

    /** Explicit 10-bit semantic override for `tile set ... semantics=<kind>` (`ENG-P040-002`). */
    fun overrideSemanticsShort(kind: String): Short? = when (kind.trim().lowercase()) {
        "land" -> packSemantics(
            landBlocked = false, waterBlocked = true, hoverBlocked = false,
            overCliffBlocked = false, overCliffWaterBlocked = false, resourcePool = false,
            buildingBlocked = false, waterCell = false, nativeLiquidCell = false, cliffCell = false,
        )
        "water" -> packSemantics(
            landBlocked = true, waterBlocked = false, hoverBlocked = false,
            overCliffBlocked = true, overCliffWaterBlocked = false, resourcePool = false,
            buildingBlocked = false, waterCell = true, nativeLiquidCell = true, cliffCell = false,
        )
        "cliff" -> packSemantics(
            landBlocked = true, waterBlocked = true, hoverBlocked = true,
            overCliffBlocked = false, overCliffWaterBlocked = false, resourcePool = false,
            buildingBlocked = true, waterCell = false, nativeLiquidCell = false, cliffCell = true,
        )
        "blocked" -> packSemantics(
            landBlocked = true, waterBlocked = true, hoverBlocked = true,
            overCliffBlocked = true, overCliffWaterBlocked = true, resourcePool = false,
            buildingBlocked = true, waterCell = false, nativeLiquidCell = false, cliffCell = false,
        )
        "resource_pool", "resource-pool", "pool" -> packSemantics(
            landBlocked = false, waterBlocked = true, hoverBlocked = false,
            overCliffBlocked = false, overCliffWaterBlocked = false, resourcePool = true,
            buildingBlocked = false, waterCell = false, nativeLiquidCell = false, cliffCell = false,
        )
        else -> null
    }

    /** Deterministically encodes visual layers and pre-baked semantics into sparse `RWTM` `tiles.bin` bytes. */
    fun encode(
        widthTiles: Int,
        heightTiles: Int,
        visualLayers: List<MapVisualLayer>,
        cellSemantics: ShortArray,
    ): ByteArray {
        require(widthTiles in 1..MAX_DIMENSION_TILES && heightTiles in 1..MAX_DIMENSION_TILES) {
            "Map dimensions ${widthTiles}x$heightTiles exceed 1..$MAX_DIMENSION_TILES"
        }
        val cellCountLong = widthTiles.toLong() * heightTiles.toLong()
        require(cellCountLong <= MAX_MAP_CELLS) { "Map cell count $cellCountLong exceeds $MAX_MAP_CELLS" }
        val cellCount = cellCountLong.toInt()
        require(visualLayers.isNotEmpty() && visualLayers.size <= 4) { "Expected 1..4 visual layers" }
        require(visualLayers.any { it.kind == MapVisualLayerKind.GROUND }) { "Missing GROUND visual layer" }
        require(visualLayers.map { it.kind }.distinct().size == visualLayers.size) { "Duplicate visual layer kinds" }
        require(cellSemantics.size == cellCount) { "cellSemantics size mismatch" }

        val layerRawArrays = visualLayers.map { layer ->
            require(layer.cellCount == cellCount) { "Visual layer '${layer.name}' cell count mismatch" }
            layer.rawGids
        }

        // Collect sorted deterministic local palette of all clean non-zero GIDs.
        val uniqueCleanGids = sortedSetOf<Int>()
        for (raw in layerRawArrays) {
            for (v in raw) {
                val clean = GroundRules.stripFlipFlags(v)
                require(clean != 0 || v == 0) { "Cannot set flip flags on empty GID 0" }
                if (clean != 0) uniqueCleanGids.add(clean)
            }
        }
        val palette = uniqueCleanGids.toIntArray()
        val paletteIndexMap = HashMap<Int, Int>(palette.size * 2)
        for (i in palette.indices) paletteIndexMap[palette[i]] = i + 1
        val wideIndex = palette.size > MAX_NARROW_PALETTE

        val chunksX = (widthTiles + CHUNK_SIZE - 1) / CHUNK_SIZE
        val chunksY = (heightTiles + CHUNK_SIZE - 1) / CHUNK_SIZE

        data class EncodedChunk(val cx: Int, val cy: Int, val payload: ByteArray)
        val encodedChunks = ArrayList<EncodedChunk>()

        for (cy in 0 until chunksY) {
            val r0 = cy * CHUNK_SIZE
            val ch = minOf(CHUNK_SIZE, heightTiles - r0)
            for (cx in 0 until chunksX) {
                val c0 = cx * CHUNK_SIZE
                val cw = minOf(CHUNK_SIZE, widthTiles - c0)
                var presentLayerMask = 0
                for (lIdx in layerRawArrays.indices) {
                    val raw = layerRawArrays[lIdx]
                    var hasNonZero = false
                    outer@ for (dr in 0 until ch) {
                        val rowOff = (r0 + dr) * widthTiles + c0
                        for (dc in 0 until cw) {
                            if (raw[rowOff + dc] != 0) {
                                hasNonZero = true
                                break@outer
                            }
                        }
                    }
                    if (hasNonZero) presentLayerMask = presentLayerMask or (1 shl lIdx)
                }

                var hasNonVoidSemantics = false
                semLoop@ for (dr in 0 until ch) {
                    val rowOff = (r0 + dr) * widthTiles + c0
                    for (dc in 0 until cw) {
                        if (cellSemantics[rowOff + dc] != VOID_CELL_SEMANTICS) {
                            hasNonVoidSemantics = true
                            break@semLoop
                        }
                    }
                }

                // Pure empty void chunk: omit completely (zero index bytes, zero payload bytes).
                if (presentLayerMask == 0 && !hasNonVoidSemantics) continue

                val chunkCells = cw * ch
                val layerCountPresent = Integer.bitCount(presentLayerMask)
                val cellBytes = if (wideIndex) 4 else 2
                val payloadSize = 2 + layerCountPresent * chunkCells * cellBytes + chunkCells * 2
                val buf = ByteBuffer.allocate(payloadSize).order(ByteOrder.LITTLE_ENDIAN)
                buf.put(presentLayerMask.toByte())
                buf.put(1.toByte()) // pre-baked semantics always emitted for non-empty chunks

                for (lIdx in layerRawArrays.indices) {
                    if ((presentLayerMask and (1 shl lIdx)) == 0) continue
                    val raw = layerRawArrays[lIdx]
                    for (dr in 0 until ch) {
                        val rowOff = (r0 + dr) * widthTiles + c0
                        for (dc in 0 until cw) {
                            val v = raw[rowOff + dc]
                            val clean = GroundRules.stripFlipFlags(v)
                            val pIdx = if (clean == 0) 0 else paletteIndexMap.getValue(clean)
                            val flags = GroundRules.flipFlags(v)
                            if (wideIndex) {
                                buf.putInt(flags or pIdx)
                            } else {
                                var encoded = pIdx
                                if ((flags and GroundRules.FLIP_HORIZONTAL_FLAG) != 0) encoded = encoded or SHORT_FLIP_H
                                if ((flags and GroundRules.FLIP_VERTICAL_FLAG) != 0) encoded = encoded or SHORT_FLIP_V
                                if ((flags and GroundRules.FLIP_DIAGONAL_FLAG) != 0) encoded = encoded or SHORT_FLIP_D
                                buf.putShort(encoded.toShort())
                            }
                        }
                    }
                }
                for (dr in 0 until ch) {
                    val rowOff = (r0 + dr) * widthTiles + c0
                    for (dc in 0 until cw) {
                        val sem = cellSemantics[rowOff + dc].toInt() and 0xFFFF
                        require((sem and ALLOWED_SEMANTIC_MASK.inv()) == 0) { "Reserved semantic bits set: $sem" }
                        buf.putShort(sem.toShort())
                    }
                }
                encodedChunks.add(EncodedChunk(cx, cy, buf.array()))
            }
        }

        val layerMetaBytes = ByteArrayOutputStream().apply {
            for (layer in visualLayers) {
                val nameUtf8 = layer.name.toByteArray(Charsets.UTF_8)
                require(nameUtf8.size <= 255) { "Layer name too long: ${layer.name}" }
                write(layer.kind.ordinal)
                write(nameUtf8.size and 0xFF)
                write((nameUtf8.size ushr 8) and 0xFF)
                write(nameUtf8)
            }
        }.toByteArray()

        val paletteBytesCount = palette.size * 4
        val indexTableOffset = HEADER_BYTES + layerMetaBytes.size + paletteBytesCount
        val dataStartOffset = indexTableOffset + encodedChunks.size * INDEX_ENTRY_BYTES
        val totalPayloadBytes = encodedChunks.sumOf { it.payload.size }
        val totalBytes = dataStartOffset + totalPayloadBytes

        val out = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN)
        out.put(MAGIC)
        out.putShort(FORMAT_VERSION.toShort())
        out.putShort(CHUNK_SIZE.toShort())
        out.putInt(widthTiles)
        out.putInt(heightTiles)
        out.putShort(visualLayers.size.toShort())
        val headerFlags = FLAG_HAS_PREBAKED_SEMANTICS or (if (wideIndex) FLAG_WIDE_PALETTE_INDEX else 0)
        out.putShort(headerFlags.toShort())
        out.putInt(palette.size)
        out.putInt(encodedChunks.size)
        out.putInt(indexTableOffset)

        out.put(layerMetaBytes)
        for (gid in palette) out.putInt(gid)

        var cursor = dataStartOffset
        for (chunk in encodedChunks) {
            out.putShort(chunk.cx.toShort())
            out.putShort(chunk.cy.toShort())
            out.putInt(cursor)
            out.putInt(chunk.payload.size)
            cursor += chunk.payload.size
        }
        for (chunk in encodedChunks) {
            out.put(chunk.payload)
        }
        return out.array()
    }

    /** Decodes and strictly validates an `RWTM` `tiles.bin` payload. */
    fun decode(
        bytes: ByteArray,
        source: Path,
        expectedWidth: Int,
        expectedHeight: Int,
        tileSets: List<TileSetDefinition>,
    ): DecodedTilesBin {
        if (bytes.size < HEADER_BYTES) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", reason = "File truncated before 32-byte RWTM header")
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 4) {
            if (buf.get(i) != MAGIC[i]) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "magic", reason = "Expected RWTM magic header")
            }
        }
        val version = buf.getShort(4).toInt() and 0xFFFF
        if (version != FORMAT_VERSION) {
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, source, "tiles.bin", "formatVersion", version.toString(), "Unsupported tiles.bin version")
        }
        val chunkSize = buf.getShort(6).toInt() and 0xFFFF
        if (chunkSize != CHUNK_SIZE) {
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, source, "tiles.bin", "chunkSize", chunkSize.toString(), "Expected 32x32 sparse chunks")
        }
        val width = buf.getInt(8)
        val height = buf.getInt(12)
        if (width !in 1..MAX_DIMENSION_TILES || height !in 1..MAX_DIMENSION_TILES || width != expectedWidth || height != expectedHeight) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "dimensions", "${width}x$height",
                "Dimensions do not match manifest ${expectedWidth}x$expectedHeight or exceed $MAX_DIMENSION_TILES")
        }
        val cellCountLong = width.toLong() * height.toLong()
        if (cellCountLong > MAX_MAP_CELLS) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "dimensions", reason = "Grid exceeds $MAX_MAP_CELLS cells")
        }
        val cellCount = cellCountLong.toInt()
        val layerCount = buf.getShort(16).toInt() and 0xFFFF
        if (layerCount !in 1..4) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "layerCount", layerCount.toString(), "Expected 1..4 visual layers")
        }
        val flags = buf.getShort(18).toInt() and 0xFFFF
        if ((flags and ALLOWED_HEADER_FLAGS.inv()) != 0) {
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, source, "tiles.bin", "flags", flags.toString(), "Unsupported header flags")
        }
        val headerHasPrebakedSemantics = (flags and FLAG_HAS_PREBAKED_SEMANTICS) != 0
        val wideIndex = (flags and FLAG_WIDE_PALETTE_INDEX) != 0
        val paletteCount = buf.getInt(20)
        val nonEmptyChunkCount = buf.getInt(24)
        val indexTableOffset = buf.getInt(28)

        val chunksX = (width + CHUNK_SIZE - 1) / CHUNK_SIZE
        val chunksY = (height + CHUNK_SIZE - 1) / CHUNK_SIZE
        val totalChunkCount = chunksX * chunksY

        if (paletteCount < 0 || (!wideIndex && paletteCount > MAX_NARROW_PALETTE)) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "paletteCount", paletteCount.toString(), "Invalid palette size")
        }
        if (nonEmptyChunkCount < 0 || nonEmptyChunkCount > totalChunkCount) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "nonEmptyChunkCount", nonEmptyChunkCount.toString(),
                "Chunk count exceeds map grid capacity $totalChunkCount")
        }

        (buf as java.nio.Buffer).position(HEADER_BYTES)
        val layerKinds = ArrayList<MapVisualLayerKind>(layerCount)
        val layerNames = ArrayList<String>(layerCount)
        val seenKinds = HashSet<MapVisualLayerKind>()
        for (i in 0 until layerCount) {
            if (buf.remaining() < 3) reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", reason = "Truncated layer metadata")
            val kindOrd = buf.get().toInt() and 0xFF
            val kind = MapVisualLayerKind.entries.getOrNull(kindOrd)
                ?: reject(ContentErrorCode.UNSUPPORTED_LAYER, source, "tiles.bin", "layerKind", kindOrd.toString(), "Unknown visual layer kind")
            if (!seenKinds.add(kind)) {
                reject(ContentErrorCode.UNSUPPORTED_LAYER, source, "tiles.bin", "layerKind", kind.name, "Duplicate visual layer kind")
            }
            val nameLen = buf.short.toInt() and 0xFFFF
            if (nameLen == 0 || nameLen > 255 || buf.remaining() < nameLen) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "layerName", reason = "Invalid layer name length")
            }
            val nameBytes = ByteArray(nameLen)
            buf.get(nameBytes)
            layerKinds.add(kind)
            layerNames.add(String(nameBytes, Charsets.UTF_8))
        }
        if (MapVisualLayerKind.GROUND !in seenKinds) {
            reject(ContentErrorCode.MISSING_REQUIRED_FIELD, source, "tiles.bin", "Ground", reason = "GROUND layer is required")
        }

        val paletteBytesLong = paletteCount.toLong() * 4L
        if (buf.remaining().toLong() < paletteBytesLong) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "palette", reason = "Truncated palette table")
        }
        val palette = IntArray(paletteCount)
        for (i in 0 until paletteCount) {
            val gid = buf.int
            val clean = GroundRules.stripFlipFlags(gid)
            if (gid <= 0 || clean != gid) {
                reject(ContentErrorCode.BAD_REFERENCE, source, "tiles.bin", "palette", gid.toString(), "Palette GID must be positive without flip flags")
            }
            if (!GroundRules.owns(tileSets, clean)) {
                reject(ContentErrorCode.BAD_REFERENCE, source, "tiles.bin", "palette", clean.toString(), "No tileset owns palette GID")
            }
            palette[i] = clean
        }

        if (indexTableOffset != buf.position()) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "indexTableOffset", indexTableOffset.toString(),
                "Index table offset mismatch")
        }
        val indexBytesLong = nonEmptyChunkCount.toLong() * INDEX_ENTRY_BYTES.toLong()
        if (indexTableOffset.toLong() + indexBytesLong > bytes.size.toLong()) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "indexTable", reason = "Truncated chunk index table")
        }

        val layerArrays = Array(layerCount) { IntArray(cellCount) }
        val cellSemantics = ShortArray(cellCount) { VOID_CELL_SEMANTICS }
        var prevChunkKey = -1
        var payloadEndCursor = indexTableOffset + nonEmptyChunkCount * INDEX_ENTRY_BYTES
        var totalChunkPayloadBytes = 0

        for (entryIdx in 0 until nonEmptyChunkCount) {
            val entryPos = indexTableOffset + entryIdx * INDEX_ENTRY_BYTES
            val cx = buf.getShort(entryPos).toInt() and 0xFFFF
            val cy = buf.getShort(entryPos + 2).toInt() and 0xFFFF
            val dataOffset = buf.getInt(entryPos + 4)
            val dataLength = buf.getInt(entryPos + 8)
            if (cx >= chunksX || cy >= chunksY) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "chunk", "$cx,$cy", "Chunk coordinate out of bounds")
            }
            val chunkKey = cy * chunksX + cx
            if (chunkKey <= prevChunkKey) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "chunk", "$cx,$cy", "Chunk index must be strictly sorted and unique")
            }
            prevChunkKey = chunkKey
            if (dataOffset < payloadEndCursor || dataLength < 2 || dataOffset.toLong() + dataLength.toLong() > bytes.size.toLong()) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "chunk", "$cx,$cy", "Invalid or overlapping chunk payload bounds")
            }
            payloadEndCursor = dataOffset + dataLength
            totalChunkPayloadBytes += dataLength

            val c0 = cx * CHUNK_SIZE
            val r0 = cy * CHUNK_SIZE
            val cw = minOf(CHUNK_SIZE, width - c0)
            val ch = minOf(CHUNK_SIZE, height - r0)
            val chunkCells = cw * ch

            val cBuf = ByteBuffer.wrap(bytes, dataOffset, dataLength).order(ByteOrder.LITTLE_ENDIAN)
            val presentLayerMask = cBuf.get().toInt() and 0xFF
            val hasSemantics = cBuf.get().toInt() and 0xFF
            if ((presentLayerMask ushr layerCount) != 0) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "chunk", "$cx,$cy", "Layer mask references non-existent layer")
            }
            if (hasSemantics != 0 && hasSemantics != 1) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "chunk", "$cx,$cy", "Invalid hasSemantics flag $hasSemantics")
            }
            if (hasSemantics == 1 && !headerHasPrebakedSemantics) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "chunk", "$cx,$cy",
                    "Chunk carries semantics without header FLAG_HAS_PREBAKED_SEMANTICS")
            }
            if (presentLayerMask == 0 && hasSemantics == 0) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "chunk", "$cx,$cy",
                    "Empty void chunk must be omitted from sparse index")
            }
            val cellBytes = if (wideIndex) 4 else 2
            val expectedPayload = 2 + Integer.bitCount(presentLayerMask) * chunkCells * cellBytes +
                if (hasSemantics == 1) chunkCells * 2 else 0
            if (dataLength != expectedPayload) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", "chunk", "$cx,$cy",
                    "Chunk payload length $dataLength does not match expected $expectedPayload")
            }

            for (lIdx in 0 until layerCount) {
                if ((presentLayerMask and (1 shl lIdx)) == 0) continue
                val target = layerArrays[lIdx]
                for (dr in 0 until ch) {
                    val rowOff = (r0 + dr) * width + c0
                    for (dc in 0 until cw) {
                        val decodedRaw = if (wideIndex) {
                            val raw = cBuf.int
                            val pIdx = GroundRules.stripFlipFlags(raw)
                            val f = GroundRules.flipFlags(raw)
                            decodePaletteCell(pIdx, f, palette, source)
                        } else {
                            val raw = cBuf.short.toInt() and 0xFFFF
                            val pIdx = raw and SHORT_INDEX_MASK
                            var f = 0
                            if ((raw and SHORT_FLIP_H) != 0) f = f or GroundRules.FLIP_HORIZONTAL_FLAG
                            if ((raw and SHORT_FLIP_V) != 0) f = f or GroundRules.FLIP_VERTICAL_FLAG
                            if ((raw and SHORT_FLIP_D) != 0) f = f or GroundRules.FLIP_DIAGONAL_FLAG
                            decodePaletteCell(pIdx, f, palette, source)
                        }
                        target[rowOff + dc] = decodedRaw
                    }
                }
            }

            if (hasSemantics == 1) {
                for (dr in 0 until ch) {
                    val rowOff = (r0 + dr) * width + c0
                    for (dc in 0 until cw) {
                        val sem = cBuf.short.toInt() and 0xFFFF
                        if ((sem and ALLOWED_SEMANTIC_MASK.inv()) != 0) {
                            reject(ContentErrorCode.UNSUPPORTED_FEATURE, source, "tiles.bin", "semantics", sem.toString(),
                                "Unsupported reserved semantic bits")
                        }
                        cellSemantics[rowOff + dc] = sem.toShort()
                    }
                }
            } else {
                // Derive semantics strictly for the current chunk's cw x ch cells (O(chunkCells), zero heap allocation).
                val groundArr = layerArrays[layerKinds.indexOf(MapVisualLayerKind.GROUND)]
                val itemsIdx = layerKinds.indexOf(MapVisualLayerKind.ITEMS)
                val itemsArr = if (itemsIdx >= 0) layerArrays[itemsIdx] else null
                for (dr in 0 until ch) {
                    val rowOff = (r0 + dr) * width + c0
                    for (dc in 0 until cw) {
                        val idx = rowOff + dc
                        cellSemantics[idx] = bakeSingleCellSemantics(tileSets, groundArr[idx], itemsArr?.get(idx) ?: 0)
                    }
                }
            }
        }

        if (payloadEndCursor != bytes.size) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, "tiles.bin", reason = "Unexpected trailing bytes after chunk payloads")
        }

        val visualLayers = ArrayList<MapVisualLayer>(layerCount)
        for (i in 0 until layerCount) {
            visualLayers.add(MapVisualLayer(layerNames[i], layerKinds[i], layerArrays[i]))
        }

        return DecodedTilesBin(
            widthTiles = width,
            heightTiles = height,
            visualLayers = visualLayers,
            semantics = cellSemantics,
            paletteCount = paletteCount,
            nonEmptyChunkCount = nonEmptyChunkCount,
            totalChunkCount = totalChunkCount,
            chunkPayloadBytes = totalChunkPayloadBytes,
        )
    }

    private fun decodePaletteCell(pIdx: Int, flipFlags: Int, palette: IntArray, source: Path): Int {
        if (pIdx == 0) {
            if (flipFlags != 0) {
                reject(ContentErrorCode.BAD_REFERENCE, source, "tiles.bin", "gid", reason = "Flip flags set on empty palette index 0")
            }
            return 0
        }
        if (pIdx > palette.size) {
            reject(ContentErrorCode.BAD_REFERENCE, source, "tiles.bin", "paletteIndex", pIdx.toString(), "Palette index out of range")
        }
        return palette[pIdx - 1] or flipFlags
    }
}
