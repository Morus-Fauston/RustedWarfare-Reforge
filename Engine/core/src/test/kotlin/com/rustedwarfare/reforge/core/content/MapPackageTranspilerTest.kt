package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.internal.TmjReader
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MapPackageTranspilerTest {

    private fun writeFakePng(path: Path, width: Int, height: Int) {
        DataOutputStream(Files.newOutputStream(path)).use { out ->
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
    }

    private fun encodeZlibBase64(gids: IntArray): String {
        val raw = ByteBuffer.allocate(gids.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (g in gids) raw.putInt(g)
        val compressed = ByteArrayOutputStream().use { baos ->
            DeflaterOutputStream(baos).use { it.write(raw.array()) }
            baos.toByteArray()
        }
        return Base64.getEncoder().encodeToString(compressed)
    }

    private fun assertCellByCellEquivalent(expected: MapDefinition, actual: MapDefinition) {
        assertEquals(expected.widthTiles, actual.widthTiles)
        assertEquals(expected.heightTiles, actual.heightTiles)
        assertEquals(expected.tileWidth, actual.tileWidth)
        assertEquals(expected.tileHeight, actual.tileHeight)
        assertEquals(expected.isStrategicAiDisabled, actual.isStrategicAiDisabled)
        assertEquals(expected.backgroundColor, actual.backgroundColor)
        assertEquals(expected.startingUnits, actual.startingUnits)
        assertEquals(expected.visualLayers.size, actual.visualLayers.size)
        for (i in expected.visualLayers.indices) {
            assertEquals(expected.visualLayers[i].kind, actual.visualLayers[i].kind)
            assertContentEquals(expected.visualLayers[i].rawGids, actual.visualLayers[i].rawGids)
        }
        for (row in 0 until expected.heightTiles) {
            for (col in 0 until expected.widthTiles) {
                assertEquals(expected.blocking.isBlocked(col, row), actual.blocking.isBlocked(col, row), "LAND ($col,$row)")
                assertEquals(expected.waterBlocking.isBlocked(col, row), actual.waterBlocking.isBlocked(col, row), "WATER ($col,$row)")
                assertEquals(expected.hoverBlocking.isBlocked(col, row), actual.hoverBlocking.isBlocked(col, row), "HOVER ($col,$row)")
                assertEquals(expected.overCliffBlocking.isBlocked(col, row), actual.overCliffBlocking.isBlocked(col, row), "OVER_CLIFF ($col,$row)")
                assertEquals(expected.overCliffWaterBlocking.isBlocked(col, row), actual.overCliffWaterBlocking.isBlocked(col, row), "OVER_CLIFF_WATER ($col,$row)")
                assertEquals(expected.isResourcePool(col, row), actual.isResourcePool(col, row), "RESOURCE_POOL ($col,$row)")
                assertEquals(expected.isBuildingBlocked(col, row), actual.isBuildingBlocked(col, row), "BUILD_BLOCKED ($col,$row)")
                assertEquals(expected.isWater(col, row), actual.isWater(col, row), "WATER_CELL ($col,$row)")
                assertEquals(expected.isLiquid(col, row), actual.isLiquid(col, row), "LIQUID ($col,$row)")
                assertEquals(expected.isCliff(col, row), actual.isCliff(col, row), "CLIFF ($col,$row)")
            }
        }
    }

    @Test
    fun tmxAndTmjTranspileDeterministicallyAndPreserveFullCellEquivalence() {
        val temp = Files.createTempDirectory("reforge-transpile-")
        try {
            val fallbackDir = Files.createDirectories(temp.resolve("fallback"))
            writeFakePng(fallbackDir.resolve("base_terrain.png"), 120, 40) // 6x2 = 12 tiles
            writeFakePng(temp.resolve("local_overlay.png"), 60, 20) // 3x1 = 3 tiles

            val h = GroundRules.FLIP_HORIZONTAL_FLAG
            val v = GroundRules.FLIP_VERTICAL_FLAG
            val d = GroundRules.FLIP_DIAGONAL_FLAG
            val w = 4
            val hTiles = 3
            // Tileset 1 (firstgid=1, built-in base_terrain.png):
            // id 0 (gid 1): land, id 1 (gid 2): water, id 2 (gid 3): large-cliff, id 3 (gid 4): lava,
            // id 4 (gid 5): res_pool, id 5 (gid 6): block-buildings, id 6 (gid 7): water-bridge
            // Tileset 2 (firstgid=13, local_overlay.png):
            // id 0 (gid 13): deco, id 1 (gid 14): unit commandCenter team 0, id 2 (gid 15): unit commandCenter team 1
            val ground = intArrayOf(
                1, 2 or h, 3 or v, 4 or d,
                5, 6, 2, 1 or h or v,
                1, 1, 2, 1,
            )
            val details = intArrayOf(
                0, 13 or h, 0, 0,
                0, 0, 0, 0,
                0, 0, 0, 0,
            )
            val items = intArrayOf(
                0, 0, 0, 0,
                0, 0, 7, 0,
                14, 0, 0, 15,
            )
            val pathOverride = intArrayOf(
                0, 0, 0, 0,
                0, 0, 0, 0,
                0, 0, 1, 0, // override water cell (2,2) to passable land!
            )

            val tmx = temp.resolve("crossroads.tmx")
            Files.write(
                tmx,
                """
                <map version="1.2" orientation="orthogonal" renderorder="right-down" width="$w" height="$hTiles" tilewidth="20" tileheight="20" infinite="0" backgroundcolor="#14181e">
                  <tileset firstgid="1" name="base_terrain" tilewidth="20" tileheight="20" tilecount="12" columns="6">
                    <image source="base_terrain.png" width="120" height="40"/>
                    <tile id="1"><properties><property name="water" value=""/></properties></tile>
                    <tile id="2"><properties><property name="large-cliff" value=""/></properties></tile>
                    <tile id="3"><properties><property name="lava" value=""/></properties></tile>
                    <tile id="4"><properties><property name="res_pool" value=""/></properties></tile>
                    <tile id="5"><properties><property name="block-buildings" value=""/></properties></tile>
                    <tile id="6"><properties><property name="water-bridge" value=""/></properties></tile>
                  </tileset>
                  <tileset firstgid="13" name="local_overlay" tilewidth="20" tileheight="20" tilecount="3" columns="3">
                    <image source="local_overlay.png" width="60" height="20"/>
                    <tile id="1"><properties><property name="unit" value="commandCenter"/><property name="team" value="0"/></properties></tile>
                    <tile id="2"><properties><property name="unit" value="commandCenter"/><property name="team" value="1"/></properties></tile>
                  </tileset>
                  <layer name="Ground" width="$w" height="$hTiles"><data encoding="base64" compression="zlib">${encodeZlibBase64(ground)}</data></layer>
                  <layer name="GroundDetails" width="$w" height="$hTiles"><data encoding="base64" compression="zlib">${encodeZlibBase64(details)}</data></layer>
                  <layer name="Items" width="$w" height="$hTiles"><data encoding="base64" compression="zlib">${encodeZlibBase64(items)}</data></layer>
                  <layer name="PathingOverride" width="$w" height="$hTiles"><data encoding="base64" compression="zlib">${encodeZlibBase64(pathOverride)}</data></layer>
                  <objectgroup name="Triggers">
                    <object id="1" name="map_info" x="0" y="0">
                      <properties><property name="type" value="skirmish"/><property name="disableAi" value="true"/></properties>
                    </object>
                  </objectgroup>
                </map>
                """.trimIndent().toByteArray(Charsets.UTF_8),
            )

            // Equivalent .tmj (mixing JSON integer array layer data and base64+zlib layer data)
            val groundJsonArray = ground.joinToString(",") { (it.toLong() and 0xFFFFFFFFL).toString() }
            val tmj = temp.resolve("crossroads.tmj")
            Files.write(
                tmj,
                """
                {
                  "orientation": "orthogonal",
                  "renderorder": "right-down",
                  "infinite": false,
                  "width": $w,
                  "height": $hTiles,
                  "tilewidth": 20,
                  "tileheight": 20,
                  "backgroundcolor": "#14181e",
                  "tilesets": [
                    {
                      "firstgid": 1,
                      "name": "base_terrain",
                      "tilewidth": 20,
                      "tileheight": 20,
                      "tilecount": 12,
                      "columns": 6,
                      "image": "base_terrain.png",
                      "imagewidth": 120,
                      "imageheight": 40,
                      "tiles": [
                        { "id": 1, "properties": [{ "name": "water", "value": "" }] },
                        { "id": 2, "properties": [{ "name": "large-cliff", "value": "" }] },
                        { "id": 3, "properties": [{ "name": "lava", "value": "" }] },
                        { "id": 4, "properties": [{ "name": "res_pool", "value": "" }] },
                        { "id": 5, "properties": [{ "name": "block-buildings", "value": "" }] },
                        { "id": 6, "properties": [{ "name": "water-bridge", "value": "" }] }
                      ]
                    },
                    {
                      "firstgid": 13,
                      "name": "local_overlay",
                      "tilewidth": 20,
                      "tileheight": 20,
                      "tilecount": 3,
                      "columns": 3,
                      "image": "local_overlay.png",
                      "imagewidth": 60,
                      "imageheight": 20,
                      "tiles": [
                        { "id": 1, "properties": [{ "name": "unit", "value": "commandCenter" }, { "name": "team", "value": "0" }] },
                        { "id": 2, "properties": [{ "name": "unit", "value": "commandCenter" }, { "name": "team", "value": "1" }] }
                      ]
                    }
                  ],
                  "layers": [
                    { "type": "tilelayer", "name": "Ground", "width": $w, "height": $hTiles, "data": [$groundJsonArray] },
                    { "type": "tilelayer", "name": "GroundDetails", "width": $w, "height": $hTiles, "encoding": "base64", "compression": "zlib", "data": "${encodeZlibBase64(details)}" },
                    { "type": "tilelayer", "name": "Items", "width": $w, "height": $hTiles, "encoding": "base64", "compression": "zlib", "data": "${encodeZlibBase64(items)}" },
                    { "type": "tilelayer", "name": "PathingOverride", "width": $w, "height": $hTiles, "encoding": "base64", "compression": "zlib", "data": "${encodeZlibBase64(pathOverride)}" },
                    {
                      "type": "objectgroup",
                      "name": "Triggers",
                      "objects": [
                        { "id": 1, "name": "map_info", "x": 0, "y": 0, "properties": [{ "name": "type", "value": "skirmish" }, { "name": "disableAi", "value": "true" }] }
                      ]
                    }
                  ]
                }
                """.trimIndent().toByteArray(Charsets.UTF_8),
            )

            val opts = MapTranspileOptions(
                packageId = "owned:crossroads",
                title = "Crossroads",
                tilesetFallbackRoots = listOf(fallbackDir),
            )
            val dir1 = temp.resolve("out1.map")
            val dir2 = temp.resolve("out2.map")
            val zip1 = temp.resolve("out1_zip.map")
            val zip2 = temp.resolve("out2_zip.map")
            val tmjZip1 = temp.resolve("tmj1_zip.map")
            val tmjZip2 = temp.resolve("tmj2_zip.map")

            val rDir1 = MapPackageTranspiler.transpile(tmx, dir1, MapPackageOutputFormat.DIRECTORY, opts)
            val rDir2 = MapPackageTranspiler.transpile(tmx, dir2, MapPackageOutputFormat.DIRECTORY, opts)
            assertEquals(rDir1.sha256, rDir2.sha256, "Directory transpilation must be deterministic")

            val rZip1 = MapPackageTranspiler.transpile(tmx, zip1, MapPackageOutputFormat.ZIP, opts)
            val rZip2 = MapPackageTranspiler.transpile(tmx, zip2, MapPackageOutputFormat.ZIP, opts)
            assertEquals(rZip1.sha256, rZip2.sha256, "ZIP transpilation must produce identical SHA-256")
            assertContentEquals(Files.readAllBytes(zip1), Files.readAllBytes(zip2), "Repeated ZIP bytes must match")

            val rTmj1 = MapPackageTranspiler.transpile(tmj, tmjZip1, MapPackageOutputFormat.ZIP, opts)
            val rTmj2 = MapPackageTranspiler.transpile(tmj, tmjZip2, MapPackageOutputFormat.ZIP, opts)
            assertEquals(rTmj1.sha256, rTmj2.sha256)
            assertEquals(rZip1.sha256, rTmj1.sha256, "Equivalent TMX and TMJ inputs must transpile to byte-identical .map ZIPs")

            val originalTmxMap = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(tmx, listOf(fallbackDir))).value
            val originalTmjMap = TmjReader.read(tmj, listOf(fallbackDir))
            val loadedDirPkg = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(dir1)).value
            val loadedZipPkg = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(zip1)).value
            val loadedTmjPkg = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(tmjZip1)).value

            assertEquals(loadedDirPkg, loadedZipPkg)
            assertEquals(loadedZipPkg, loadedTmjPkg)
            assertTrue(loadedDirPkg.tilesets.any { it.image == "reforge:base/base_terrain.png" })
            assertTrue(loadedDirPkg.privateAssets.containsKey("assets/local_overlay.png"))

            assertCellByCellEquivalent(originalTmxMap, originalTmjMap)
            assertCellByCellEquivalent(originalTmxMap, loadedDirPkg.defaultSubWorld.map)
            assertCellByCellEquivalent(originalTmxMap, loadedZipPkg.defaultSubWorld.map)

            // Verify CLI entrypoint works end-to-end
            val cliZip = temp.resolve("cli_out.map")
            MapPackageTranspiler.main(
                arrayOf(
                    "--input", tmx.toString(),
                    "--output", cliZip.toString(),
                    "--format", "zip",
                    "--tileset-root", fallbackDir.toString(),
                    "--id", "owned:crossroads",
                    "--title", "Crossroads",
                ),
            )
            assertContentEquals(Files.readAllBytes(zip1), Files.readAllBytes(cliZip))
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun rejectsMaliciousTmjTraversalCorruptStreamsAndUnsafeTranspileOptions() {
        val temp = Files.createTempDirectory("reforge-transpile-red-")
        try {
            val outsidePng = temp.resolve("secret.png")
            writeFakePng(outsidePng, 20, 20)
            val mapDir = Files.createDirectories(temp.resolve("maps"))
            writeFakePng(mapDir.resolve("ground.png"), 20, 20)

            // 1. TMJ path traversal outside map directory rejected as ContentResult.Failure (not unhandled exception)
            val traversalTmj = mapDir.resolve("traversal.tmj")
            Files.write(
                traversalTmj,
                """{"width":1,"height":1,"tilewidth":20,"tileheight":20,"tilesets":[{"firstgid":1,"name":"g","tilewidth":20,"tileheight":20,"tilecount":1,"columns":1,"image":"../secret.png"}],"layers":[{"type":"tilelayer","name":"Ground","width":1,"height":1,"data":[1]}]}""".toByteArray(Charsets.UTF_8),
            )
            assertEquals(ContentErrorCode.BAD_REFERENCE, assertIs<ContentResult.Failure>(ContentLoader.loadMap(traversalTmj)).error.code)

            // 2. Malformed external .tsj rejected cleanly via ContentResult.Failure
            Files.write(mapDir.resolve("broken.tsj"), "{not json".toByteArray(Charsets.UTF_8))
            val badTsjTmj = mapDir.resolve("bad_tsj.tmj")
            Files.write(
                badTsjTmj,
                """{"width":1,"height":1,"tilewidth":20,"tileheight":20,"tilesets":[{"firstgid":1,"source":"broken.tsj"}],"layers":[{"type":"tilelayer","name":"Ground","width":1,"height":1,"data":[1]}]}""".toByteArray(Charsets.UTF_8),
            )
            assertEquals(ContentErrorCode.MALFORMED_SYNTAX, assertIs<ContentResult.Failure>(ContentLoader.loadMap(badTsjTmj)).error.code)

            // 3. Non-integer JSON array data, invalid base64, and corrupt zlib stream return ContentResult.Failure (no uncaught exception)
            val badArrayTmj = mapDir.resolve("bad_array.tmj")
            Files.write(
                badArrayTmj,
                """{"width":1,"height":1,"tilewidth":20,"tileheight":20,"tilesets":[{"firstgid":1,"name":"g","tilewidth":20,"tileheight":20,"tilecount":1,"columns":1,"image":"ground.png"}],"layers":[{"type":"tilelayer","name":"Ground","width":1,"height":1,"data":["oops"]}]}""".toByteArray(Charsets.UTF_8),
            )
            assertEquals(ContentErrorCode.MALFORMED_SYNTAX, assertIs<ContentResult.Failure>(ContentLoader.loadMap(badArrayTmj)).error.code)

            val badB64Tmj = mapDir.resolve("bad_b64.tmj")
            Files.write(
                badB64Tmj,
                """{"width":1,"height":1,"tilewidth":20,"tileheight":20,"tilesets":[{"firstgid":1,"name":"g","tilewidth":20,"tileheight":20,"tilecount":1,"columns":1,"image":"ground.png"}],"layers":[{"type":"tilelayer","name":"Ground","width":1,"height":1,"encoding":"base64","data":"!!!not-base64!!!"}]}""".toByteArray(Charsets.UTF_8),
            )
            assertEquals(ContentErrorCode.MALFORMED_SYNTAX, assertIs<ContentResult.Failure>(ContentLoader.loadMap(badB64Tmj)).error.code)

            val badZlibTmj = mapDir.resolve("bad_zlib.tmj")
            Files.write(
                badZlibTmj,
                """{"width":1,"height":1,"tilewidth":20,"tileheight":20,"tilesets":[{"firstgid":1,"name":"g","tilewidth":20,"tileheight":20,"tilecount":1,"columns":1,"image":"ground.png"}],"layers":[{"type":"tilelayer","name":"Ground","width":1,"height":1,"encoding":"base64","compression":"zlib","data":"AAAA"}]}""".toByteArray(Charsets.UTF_8),
            )
            assertEquals(ContentErrorCode.MALFORMED_SYNTAX, assertIs<ContentResult.Failure>(ContentLoader.loadMap(badZlibTmj)).error.code)

            // 4. Transpiler rejects unsafe worldId traversal & oversized preview.png
            val validTmj = mapDir.resolve("valid.tmj")
            Files.write(
                validTmj,
                """{"width":1,"height":1,"tilewidth":20,"tileheight":20,"tilesets":[{"firstgid":1,"name":"g","tilewidth":20,"tileheight":20,"tilecount":1,"columns":1,"image":"ground.png"}],"layers":[{"type":"tilelayer","name":"Ground","width":1,"height":1,"data":[1]}]}""".toByteArray(Charsets.UTF_8),
            )
            for (badWorld in listOf("../evil", "a/b", "a\\b", "bad.world")) {
                kotlin.test.assertFailsWith<IllegalArgumentException> {
                    MapPackageTranspiler.transpile(validTmj, temp.resolve("bad_w.map"), MapPackageOutputFormat.ZIP, MapTranspileOptions(worldId = badWorld))
                }
            }
            val hugePreview = temp.resolve("huge.png")
            writeFakePng(hugePreview, 2048, 2048)
            kotlin.test.assertFailsWith<IllegalArgumentException> {
                MapPackageTranspiler.transpile(validTmj, temp.resolve("bad_p.map"), MapPackageOutputFormat.ZIP, MapTranspileOptions(previewPngPath = hugePreview))
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }
}
