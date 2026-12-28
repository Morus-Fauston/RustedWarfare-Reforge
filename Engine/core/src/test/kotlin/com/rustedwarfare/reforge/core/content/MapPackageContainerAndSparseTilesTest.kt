package com.rustedwarfare.reforge.core.content

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MapPackageContainerAndSparseTilesTest {

    private fun fakePngBytes(width: Int, height: Int): ByteArray = ByteArrayOutputStream().use { baos ->
        DataOutputStream(baos).use { out ->
            out.writeLong(0x89504E470D0A1A0AuL.toLong())
            out.writeInt(13)
            out.writeInt(0x49484452)
            out.writeInt(width)
            out.writeInt(height)
            out.writeByte(8)
            out.writeByte(6)
            out.writeByte(0)
            out.writeByte(0)
            out.writeByte(0)
        }
        baos.toByteArray()
    }

    private fun zipDirectory(sourceDir: Path, zipFile: Path, wrapperPrefix: String = "") {
        ZipOutputStream(Files.newOutputStream(zipFile)).use { out ->
            val files = Files.walk(sourceDir).use { stream ->
                stream.filter { Files.isRegularFile(it) }
                    .sorted()
                    .toList()
            }
            for (file in files) {
                val rel = sourceDir.relativize(file).toString().replace('\\', '/')
                out.putNextEntry(ZipEntry(wrapperPrefix + rel))
                out.write(Files.readAllBytes(file))
                out.closeEntry()
            }
        }
    }

    private fun countTempMapStages(): Int {
        val tmp = Paths.get(System.getProperty("java.io.tmpdir"))
        if (!Files.isDirectory(tmp)) return 0
        return Files.newDirectoryStream(tmp, "reforge-map-pkg-*").use { stream ->
            stream.count()
        }
    }

    private fun createSampleMapDirectory(root: Path, widthTiles: Int = 96, heightTiles: Int = 64): ByteArray {
        Files.createDirectories(root.resolve("assets"))
        Files.createDirectories(root.resolve("worlds/surface"))
        Files.createDirectories(root.resolve("worlds/bunker"))
        Files.createDirectories(root.resolve("scripts"))

        // Custom non-20px PNG: tileWidth=32, tileHeight=24, margin=2, spacing=1 -> 3x2 = 6 tiles -> width=102, height=53
        val customPng = fakePngBytes(102, 53)
        Files.write(root.resolve("assets/custom_terrain.png"), customPng)
        Files.write(root.resolve("preview.png"), fakePngBytes(128, 96))
        Files.write(root.resolve("scripts/main.rwcmd"), "// placeholder\n".toByteArray(Charsets.UTF_8))

        val customTileSet = TileSetDefinition(
            firstGid = 1,
            name = "custom_terrain",
            tileWidth = 32,
            tileHeight = 24,
            imagePath = Paths.get("assets/custom_terrain.png"),
            blockedTileIds = setOf(2),
            tileCount = 6,
            columns = 3,
            spacing = 1,
            margin = 2,
            waterTileIds = setOf(1),
            hoverBlockedTileIds = setOf(2),
            overCliffBlockedTileIds = emptySet(),
            resourcePoolTileIds = setOf(3),
            buildingBlockedTileIds = setOf(4),
            waterBridgeTileIds = setOf(5),
        )
        val builtInSet = TileSetDefinition(
            firstGid = 10,
            name = "base_terrain",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Paths.get("base_terrain.png"),
            blockedTileIds = emptySet(),
            tileCount = 16,
            columns = 4,
        )
        val tileSets = listOf(customTileSet, builtInSet)

        // Surface: 96x64 (3x2 = 6 chunks of 32x32), populate ONLY chunks (0,0) and (2,1); leave 4 chunks pure void!
        val cellCount = widthTiles * heightTiles
        val ground = IntArray(cellCount)
        val details = IntArray(cellCount)
        val details2 = IntArray(cellCount)
        val items = IntArray(cellCount)

        val h = GroundRules.FLIP_HORIZONTAL_FLAG
        val v = GroundRules.FLIP_VERTICAL_FLAG
        val d = GroundRules.FLIP_DIAGONAL_FLAG

        // Chunk (0,0)
        ground[0 * widthTiles + 0] = 1 // passable land
        ground[0 * widthTiles + 1] = 2 or h // water + H flip
        ground[0 * widthTiles + 2] = 3 or v // cliff + V flip
        ground[0 * widthTiles + 3] = 4 or d // resource pool + D flip
        ground[0 * widthTiles + 4] = 5 or h or v or d // building-blocked + H|V|D flip
        ground[0 * widthTiles + 5] = 2 // water under bridge
        items[0 * widthTiles + 5] = 6 // bridge over water
        details[0 * widthTiles + 0] = 10 or h
        details2[0 * widthTiles + 1] = 11 or d

        // Chunk (2,1) -> col 64, row 32
        ground[32 * widthTiles + 64] = 1

        val surfaceLayers = listOf(
            MapVisualLayer("Ground", MapVisualLayerKind.GROUND, ground),
            MapVisualLayer("GroundDetails", MapVisualLayerKind.GROUND_DETAILS, details),
            MapVisualLayer("GroundDetails2", MapVisualLayerKind.GROUND_DETAILS_2, details2),
            MapVisualLayer("Items", MapVisualLayerKind.ITEMS, items),
        )
        val surfaceSemantics = TilesBinCodec.bakeCellSemantics(widthTiles, heightTiles, tileSets, ground, items)
        val surfaceTilesBin = TilesBinCodec.encode(widthTiles, heightTiles, surfaceLayers, surfaceSemantics)
        Files.write(root.resolve("worlds/surface/tiles.bin"), surfaceTilesBin)

        // Bunker: 32x32 single chunk
        val bunkerGround = IntArray(32 * 32) { 10 }
        val bunkerLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, bunkerGround))
        val bunkerSem = TilesBinCodec.bakeCellSemantics(32, 32, tileSets, bunkerGround, null)
        Files.write(root.resolve("worlds/bunker/tiles.bin"), TilesBinCodec.encode(32, 32, bunkerLayers, bunkerSem))

        val surfaceObjectsJson = """
            {
              "formatVersion": 1,
              "objects": [
                {
                  "uid": 1,
                  "name": "InitialZone",
                  "kind": "region",
                  "tags": ["zone", "start"],
                  "shape": { "type": "rect", "x": 0, "y": 0, "width": 640, "height": 640 },
                  "props": { "sector": "alpha" }
                },
                {
                  "uid": 2,
                  "name": "P1Spawn",
                  "kind": "spawn",
                  "tags": ["player"],
                  "shape": { "type": "point", "x": 30, "y": 50, "rotation": 90 },
                  "props": { "unitType": "commandCenter", "team": "0" }
                }
              ]
            }
        """.trimIndent()
        Files.write(root.resolve("worlds/surface/objects.json"), surfaceObjectsJson.toByteArray(Charsets.UTF_8))

        val manifestJson = """
            {
              "formatVersion": 1,
              "id": "demo:twin_front",
              "title": "Twin Front",
              "dependencies": ["reforge:core"],
              "defaultWorld": "surface",
              "entryScript": "scripts/main.rwcmd",
              "rulesOverride": { "mapType": "campaign" },
              "tilesets": [
                {
                  "firstGid": 1,
                  "name": "custom_terrain",
                  "image": "assets/custom_terrain.png",
                  "tileWidth": 32,
                  "tileHeight": 24,
                  "margin": 2,
                  "spacing": 1,
                  "tiles": {
                    "1": { "water": true },
                    "2": { "cliff": true },
                    "3": { "resourcePool": true },
                    "4": { "blockBuildings": true },
                    "5": { "waterBridge": true }
                  }
                },
                {
                  "firstGid": 10,
                  "name": "base_terrain",
                  "image": "reforge:base/base_terrain.png",
                  "tileWidth": 20,
                  "tileHeight": 20,
                  "columns": 4,
                  "tileCount": 16
                }
              ],
              "worlds": [
                {
                  "id": "surface",
                  "width": $widthTiles,
                  "height": $heightTiles,
                  "tileSize": 20,
                  "tilesFile": "worlds/surface/tiles.bin",
                  "objectsFile": "worlds/surface/objects.json",
                  "initialZones": ["InitialZone"],
                  "wakeOnEnter": false,
                  "rulesOverride": { "disableAi": true },
                  "backgroundColor": "#101820"
                },
                {
                  "id": "bunker",
                  "width": 32,
                  "height": 32,
                  "tileSize": 20,
                  "tilesFile": "worlds/bunker/tiles.bin",
                  "wakeOnEnter": true
                }
              ]
            }
        """.trimIndent()
        Files.write(root.resolve("map.json"), manifestJson.toByteArray(Charsets.UTF_8))
        return surfaceTilesBin
    }

    @Test
    fun directoryAndZipModesLoadIdenticalMapPackageAndVoidChunksUseZeroPayloadBytes() {
        val temp = Files.createTempDirectory("reforge-map-pkg-dual-")
        val stageCountBefore = countTempMapStages()
        try {
            val mapDir = Files.createDirectory(temp.resolve("twin_front.map"))
            val surfaceBin = createSampleMapDirectory(mapDir, widthTiles = 96, heightTiles = 64)

            // Verify empty void chunks occupy ZERO tile payload bytes in tiles.bin.
            val dirPkg = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(mapDir)).value
            val decoded = TilesBinCodec.decode(
                bytes = surfaceBin,
                source = mapDir.resolve("worlds/surface/tiles.bin"),
                expectedWidth = 96,
                expectedHeight = 64,
                tileSets = dirPkg.defaultSubWorld.map.tileSets,
            )
            assertEquals(2, decoded.nonEmptyChunkCount, "Only 2 of 6 chunks are populated; 4 void chunks must be omitted")
            assertEquals(6, decoded.totalChunkCount)

            // Expand void area from 96x64 (6 chunks) to 192x128 (24 chunks) with identical populated cells:
            // chunk payload byte size MUST stay 100% identical (0 extra bytes for 18 additional void chunks).
            val widerDir = Files.createDirectory(temp.resolve("twin_front_wide.map"))
            val widerBin = createSampleMapDirectory(widerDir, widthTiles = 192, heightTiles = 128)
            assertEquals(
                surfaceBin.size,
                widerBin.size,
                "Adding 18 empty 32x32 void chunks must add exactly 0 bytes to tiles.bin",
            )

            // ZIP mode (flat root) & ZIP mode (single wrapper directory) must both equal directory mode field-for-field.
            val flatZip = temp.resolve("twin_front.map.zip").let { temp.resolve("twin_front_flat.map") }
            val wrappedZip = temp.resolve("twin_front_wrapped.map")
            zipDirectory(mapDir, flatZip, wrapperPrefix = "")
            zipDirectory(mapDir, wrappedZip, wrapperPrefix = "twin_front.map/")

            val flatZipPkg = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(flatZip)).value
            val wrappedZipPkg = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(wrappedZip)).value

            assertEquals(dirPkg, flatZipPkg, "Flat ZIP .map must equal directory .map field-by-field")
            assertEquals(dirPkg, wrappedZipPkg, "Single-wrapper ZIP .map must equal directory .map field-by-field")
            assertEquals(1, dirPkg.formatVersion)
            assertEquals("demo:twin_front", dirPkg.id)
            assertEquals("Twin Front", dirPkg.title)
            assertEquals(listOf("reforge:core"), dirPkg.dependencies)
            assertEquals("surface", dirPkg.defaultWorldId)
            assertEquals("scripts/main.rwcmd", dirPkg.entryScript)
            assertEquals(2, dirPkg.worlds.size)
            assertNotNull(dirPkg.previewImage)
            assertTrue(dirPkg.privateAssets.containsKey("assets/custom_terrain.png"))

            // Verify multi-layer flip flags & pre-baked passability/resource/water/cliff/bridge semantics.
            val surface = dirPkg.defaultSubWorld.map
            assertEquals(4, surface.visualLayers.size)
            assertEquals(GroundRules.FLIP_HORIZONTAL_FLAG, surface.visualLayers[0].flipFlagsAt(1))
            assertEquals(GroundRules.FLIP_VERTICAL_FLAG, surface.visualLayers[0].flipFlagsAt(2))
            assertEquals(GroundRules.FLIP_DIAGONAL_FLAG, surface.visualLayers[0].flipFlagsAt(3))
            assertEquals(
                GroundRules.FLIP_HORIZONTAL_FLAG or GroundRules.FLIP_VERTICAL_FLAG or GroundRules.FLIP_DIAGONAL_FLAG,
                surface.visualLayers[0].flipFlagsAt(4),
            )
            assertEquals(10, surface.visualLayers[1].cleanGidAt(0))
            assertEquals(GroundRules.FLIP_HORIZONTAL_FLAG, surface.visualLayers[1].flipFlagsAt(0))
            assertEquals(11, surface.visualLayers[2].cleanGidAt(1))
            assertEquals(GroundRules.FLIP_DIAGONAL_FLAG, surface.visualLayers[2].flipFlagsAt(1))

            assertFalse(surface.blocking.isBlocked(0, 0))
            assertTrue(surface.isWater(1, 0))
            assertTrue(surface.blocking.isBlocked(1, 0))
            assertFalse(surface.waterBlocking.isBlocked(1, 0))
            assertTrue(surface.isCliff(2, 0))
            assertTrue(surface.hoverBlocking.isBlocked(2, 0))
            assertFalse(surface.overCliffBlocking.isBlocked(2, 0))
            assertTrue(surface.isResourcePool(3, 0))
            assertTrue(surface.isBuildingBlocked(4, 0))
            assertFalse(surface.blocking.isBlocked(5, 0), "Bridge over water must be land-passable")
            assertFalse(surface.isWater(5, 0), "Bridge over water clears liquid truth")
            assertTrue(surface.blocking.isBlocked(40, 40), "Omitted void chunk cell must remain blocked")
            assertEquals(listOf("InitialZone"), surface.initialZoneNames)
            assertTrue(surface.isStrategicAiDisabled)
            assertEquals(1, surface.startingUnits.size)
            assertEquals("commandCenter", surface.startingUnits.single().unitType)
            assertEquals("0", surface.startingUnits.single().team)
            assertTrue(dirPkg.worldById("bunker")!!.wakeOnEnter)

            // Single-map facade ContentLoader.loadMap returns defaultWorld identically for directory and ZIP.
            val viaLoadMapDir = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(mapDir)).value
            val viaLoadMapZip = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(flatZip)).value
            assertTrue(viaLoadMapDir.semanticEquals(viaLoadMapZip))
            assertEquals(stageCountBefore, countTempMapStages(), "ZIP load must leave zero temp staging directories")
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun cueAssetsAreBoundedAndNeverInlineIntoReplays() {
        val temp = Files.createTempDirectory("reforge-map-sound-")
        try {
            val map = Files.createDirectory(temp.resolve("sounds.map"))
            createSampleMapDirectory(map)
            val withoutAudio = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(map)).value
            val sounds = Files.createDirectories(map.resolve("assets/sounds"))
            val limit = 1024 * 1024
            fun sample(index: Int, size: Int) {
                Files.write(sounds.resolve("sample$index.ogg"), "OggS".toByteArray() + ByteArray(size - 4))
            }
            fun reject() = assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(map))
            Files.write(sounds.resolve("sample1.ogg"), ByteArray(40))
            reject()
            sample(1, limit + 1)
            reject()
            for (n in 1..8) sample(n, limit)
            val dir = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(map)).value
            val zip = temp.resolve("archive.map")
            zipDirectory(map, zip)
            val pkg = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(zip)).value
            assertEquals(dir.privateAssets, pkg.privateAssets)
            assertEquals(limit, pkg.privateAssets.getValue("assets/sounds/sample1.ogg").sizeBytes)
            val codec = com.rustedwarfare.reforge.core.sim.replay.EmbeddedTerrain
            val payload = codec.encodeMapPackage(pkg)
            assertTrue(payload.size < limit)
            assertTrue(codec.encodeMapPackage(withoutAudio).contentEquals(payload))
            val embedded = codec.decodeMapPackage(payload)
            assertTrue(embedded.privateAssets.keys.none { it.endsWith(".ogg") })
            assertEquals(pkg.scripts, embedded.scripts)
            sample(9, 28)
            reject()
        } finally { temp.toFile().deleteRecursively() }
    }

    @Test
    fun rejectsMalformedManifestsTraversalAndZipBombsWithZeroTempLeak() {
        val temp = Files.createTempDirectory("reforge-map-pkg-red-")
        val stageCountBefore = countTempMapStages()
        try {
            // 1. Empty worlds array rejected
            val emptyWorlds = Files.createDirectory(temp.resolve("empty_worlds.map"))
            Files.write(
                emptyWorlds.resolve("map.json"),
                """{"formatVersion":1,"id":"bad:1","title":"Bad","defaultWorld":"main","worlds":[]}""".toByteArray(Charsets.UTF_8),
            )
            assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(emptyWorlds))

            // 2. Missing defaultWorld match & duplicate worldId rejected
            val badDefault = Files.createDirectory(temp.resolve("bad_default.map"))
            createSampleMapDirectory(badDefault)
            val badManifest = String(Files.readAllBytes(badDefault.resolve("map.json")), Charsets.UTF_8)
                .replace("\"defaultWorld\": \"surface\"", "\"defaultWorld\": \"nonexistent\"")
            Files.write(badDefault.resolve("map.json"), badManifest.toByteArray(Charsets.UTF_8))
            assertEquals(
                ContentErrorCode.BAD_REFERENCE,
                assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(badDefault)).error.code,
            )

            val dupWorld = Files.createDirectory(temp.resolve("dup_world.map"))
            createSampleMapDirectory(dupWorld)
            val dupManifest = String(Files.readAllBytes(dupWorld.resolve("map.json")), Charsets.UTF_8)
                .replace("\"id\": \"bunker\"", "\"id\": \"surface\"")
            Files.write(dupWorld.resolve("map.json"), dupManifest.toByteArray(Charsets.UTF_8))
            assertEquals(
                ContentErrorCode.IDENTITY_CONFLICT,
                assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(dupWorld)).error.code,
            )

            // 3. Out-of-bounds sub-path rejected
            val escapeDir = Files.createDirectory(temp.resolve("escape.map"))
            createSampleMapDirectory(escapeDir)
            val escapeManifest = String(Files.readAllBytes(escapeDir.resolve("map.json")), Charsets.UTF_8)
                .replace("worlds/surface/tiles.bin", "../outside.bin")
            Files.write(escapeDir.resolve("map.json"), escapeManifest.toByteArray(Charsets.UTF_8))
            assertEquals(
                ContentErrorCode.BAD_REFERENCE,
                assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(escapeDir)).error.code,
            )

            // 4. Malicious ZIP: path traversal, symlink, truncated central directory, zip bomb > 64 MiB
            val traversalZip = temp.resolve("traversal.map")
            ZipOutputStream(Files.newOutputStream(traversalZip)).use { out ->
                out.putNextEntry(ZipEntry("map.json"))
                out.write("{}".toByteArray(Charsets.UTF_8))
                out.closeEntry()
                out.putNextEntry(ZipEntry("../evil.txt"))
                out.write("pwn".toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
            assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(traversalZip))
            assertFalse(Files.exists(temp.resolve("evil.txt")))

            val bombZip = temp.resolve("bomb.map")
            ZipOutputStream(Files.newOutputStream(bombZip)).use { out ->
                out.putNextEntry(ZipEntry("map.json"))
                out.write("{}".toByteArray(Charsets.UTF_8))
                out.closeEntry()
                out.putNextEntry(ZipEntry("worlds/huge.bin"))
                val zeros = ByteArray(1024 * 1024)
                repeat(65) { out.write(zeros) } // 65 MiB uncompressed (> 64 MiB quota)
                out.closeEntry()
            }
            assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(bombZip))

            // 5. ManagedArchive custom manifestNames accepts map.json and enforces custom entry quota
            val smallZip = temp.resolve("quota.map")
            ZipOutputStream(Files.newOutputStream(smallZip)).use { out ->
                out.putNextEntry(ZipEntry("map.json"))
                out.write("{}".toByteArray(Charsets.UTF_8))
                out.closeEntry()
                out.putNextEntry(ZipEntry("a.txt"))
                out.write("1".toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
            val okStage = Files.createTempDirectory(temp, "stage-ok-")
            assertEquals(
                "map.json",
                ManagedArchive.extract(smallZip, okStage, maxEntries = 2, maxBytes = 1024, manifestNames = ManagedArchive.MAP_MANIFEST_NAMES)
                    .fileName.toString(),
            )

            // 6. Symlink entry in ZIP and truncated central directory ZIP rejected end-to-end with zero temp leak
            val symlinkZip = temp.resolve("symlink.map")
            val goodZipBytes = Files.readAllBytes(smallZip)
            val centralOffset = goodZipBytes.indices.first { goodZipBytes[it] == 80.toByte() && goodZipBytes[it + 2] == 1.toByte() }
            val symlinkBytes = goodZipBytes.copyOf()
            symlinkBytes[centralOffset + 41] = 0xa0.toByte() // Unix symlink file mode 0120000
            Files.write(symlinkZip, symlinkBytes)
            assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(symlinkZip))

            val truncatedZip = temp.resolve("truncated.map")
            Files.write(truncatedZip, goodZipBytes.copyOf(goodZipBytes.size - 1))
            assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(truncatedZip))

            // 7. Extreme 1D strip exceeding 65536 chunks per axis rejected in encode & decode
            val stripWidth = TilesBinCodec.MAX_DIMENSION_TILES + 1
            kotlin.test.assertFailsWith<IllegalArgumentException> {
                TilesBinCodec.encode(
                    widthTiles = stripWidth,
                    heightTiles = 1,
                    visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, IntArray(stripWidth))),
                    cellSemantics = ShortArray(stripWidth) { TilesBinCodec.VOID_CELL_SEMANTICS },
                )
            }

            // 8. Empty-shell chunk (presentLayerMask=0, hasSemantics=0) on 2048x2048 grid rejected immediately without O(C*W*H) blowup
            val emptyShellTileBin = buildEmptyShellTilesBin(widthTiles = 2048, heightTiles = 2048)
            kotlin.test.assertFailsWith<RuntimeException> {
                TilesBinCodec.decode(
                    bytes = emptyShellTileBin,
                    source = temp.resolve("shell.bin"),
                    expectedWidth = 2048,
                    expectedHeight = 2048,
                    tileSets = emptyList(),
                )
            }

            // 9. Valid hasSemantics=0 chunk decodes in linear time without whole-map recomputation
            val derivedTileSet = TileSetDefinition(
                firstGid = 1,
                name = "ground",
                tileWidth = 20,
                tileHeight = 20,
                imagePath = Paths.get("ground.png"),
                blockedTileIds = setOf(1),
                tileCount = 2,
                columns = 2,
            )
            val derivedBin = buildNoSemanticsSingleChunkTilesBin(widthTiles = 64, heightTiles = 64, gid0 = 1, gid1 = 2)
            val derived = TilesBinCodec.decode(
                bytes = derivedBin,
                source = temp.resolve("derived.bin"),
                expectedWidth = 64,
                expectedHeight = 64,
                tileSets = listOf(derivedTileSet),
            )
            assertEquals(1, derived.nonEmptyChunkCount)
            assertEquals(0, derived.semanticAt(0) and TilesBinCodec.SEM_LAND_BLOCKED)
            assertTrue((derived.semanticAt(1) and TilesBinCodec.SEM_LAND_BLOCKED) != 0)

            assertEquals(stageCountBefore, countTempMapStages(), "Rejected .map archives must leave zero temp staging directories")
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    private fun buildEmptyShellTilesBin(widthTiles: Int, heightTiles: Int): ByteArray {
        val layerName = "Ground".toByteArray(Charsets.UTF_8)
        val indexOffset = 32 + 3 + layerName.size
        val dataOffset = indexOffset + 12
        val buf = java.nio.ByteBuffer.allocate(dataOffset + 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("RWTM".toByteArray(Charsets.US_ASCII))
        buf.putShort(1)
        buf.putShort(32)
        buf.putInt(widthTiles)
        buf.putInt(heightTiles)
        buf.putShort(1)
        buf.putShort(0) // no prebaked semantics
        buf.putInt(0) // paletteCount
        buf.putInt(1) // 1 chunk
        buf.putInt(indexOffset)
        buf.put(MapVisualLayerKind.GROUND.ordinal.toByte())
        buf.putShort(layerName.size.toShort())
        buf.put(layerName)
        buf.putShort(0) // cx
        buf.putShort(0) // cy
        buf.putInt(dataOffset)
        buf.putInt(2)
        buf.put(0) // presentLayerMask = 0
        buf.put(0) // hasSemantics = 0
        return buf.array()
    }

    private fun buildNoSemanticsSingleChunkTilesBin(widthTiles: Int, heightTiles: Int, gid0: Int, gid1: Int): ByteArray {
        val layerName = "Ground".toByteArray(Charsets.UTF_8)
        val paletteBytes = 2 * 4
        val indexOffset = 32 + 3 + layerName.size + paletteBytes
        val dataOffset = indexOffset + 12
        val chunkPayloadLen = 2 + 32 * 32 * 2
        val buf = java.nio.ByteBuffer.allocate(dataOffset + chunkPayloadLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("RWTM".toByteArray(Charsets.US_ASCII))
        buf.putShort(1)
        buf.putShort(32)
        buf.putInt(widthTiles)
        buf.putInt(heightTiles)
        buf.putShort(1)
        buf.putShort(0) // FLAG_HAS_PREBAKED_SEMANTICS = 0
        buf.putInt(2) // paletteCount = 2
        buf.putInt(1) // nonEmptyChunkCount = 1
        buf.putInt(indexOffset)
        buf.put(MapVisualLayerKind.GROUND.ordinal.toByte())
        buf.putShort(layerName.size.toShort())
        buf.put(layerName)
        buf.putInt(gid0)
        buf.putInt(gid1)
        buf.putShort(0)
        buf.putShort(0)
        buf.putInt(dataOffset)
        buf.putInt(chunkPayloadLen)
        buf.put(1) // presentLayerMask = GROUND
        buf.put(0) // hasSemantics = 0
        buf.putShort(1) // cell (0,0) -> palette[0] = gid0
        buf.putShort(2) // cell (1,0) -> palette[1] = gid1
        repeat(32 * 32 - 2) { buf.putShort(0) }
        return buf.array()
    }
}
