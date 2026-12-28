package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import org.junit.jupiter.api.Assertions.assertTrue
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

internal fun writeDualWorldMapPackageDir(
    dir: Path,
    entryScript: String?,
    scripts: Map<String, String>,
    includeDummyPngAssets: Boolean = false,
    singleWorldOnly: Boolean = false,
    unitObject: String = "",
): LoadedMapPackage {
    val pkgDir = dir.resolve("test_scripted.map")
    Files.createDirectories(pkgDir.resolve("worlds/main"))
    if (!singleWorldOnly) Files.createDirectories(pkgDir.resolve("worlds/sub"))

    val w = 32
    val h = 32
    val ground = IntArray(w * h) { 1 }
    val sem = ShortArray(w * h) { 0 }
    val tilesBytes = TilesBinCodec.encode(
        w, h,
        listOf(
            com.rustedwarfare.reforge.core.content.MapVisualLayer(
                "Ground", com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND, ground,
            ),
        ),
        sem,
    )
    Files.write(pkgDir.resolve("worlds/main/tiles.bin"), tilesBytes)
    if (!singleWorldOnly) Files.write(pkgDir.resolve("worlds/sub/tiles.bin"), tilesBytes)

    val mainObjects = """
        {
          "formatVersion": 1,
          "objects": [
            {"uid": 1, "name": "west_zone", "kind": "region", "shape": {"type": "rect", "x": 0, "y": 0, "width": 440, "height": 640}},
            {"uid": 2, "name": "east_zone", "kind": "region", "shape": {"type": "rect", "x": 440, "y": 0, "width": 200, "height": 640}},
            {"uid": 3, "name": "gate_a", "kind": "region", "shape": {"type": "rect", "x": 140, "y": 140, "width": 60, "height": 60}},
            {"uid": 4, "name": "hold_circle", "kind": "region", "shape": {"type": "circle", "x": 240, "y": 240, "radius": 45}},
            {"uid": 5, "name": "bridge_patch", "kind": "region", "shape": {"type": "rect", "x": 180, "y": 60, "width": 40, "height": 20}},
            {"uid": 6, "name": "poly_arena", "kind": "region", "shape": {"type": "polygon", "points": [[40, 40], [420, 40], [420, 420], [40, 420]]}},
            {"uid": 7, "name": "spawn_pt", "kind": "waypoint", "shape": {"type": "point", "x": 100, "y": 100}},
            {"uid": 8, "name": "sign_1", "kind": "text", "shape": {"type": "point", "x": 80, "y": 80}, "props": {"text": "Initial Sign", "visibility": "always"}}
          ]
        }
    """.trimIndent()
    Files.write(pkgDir.resolve("worlds/main/objects.json"), mainObjects.toByteArray(StandardCharsets.UTF_8))

    if (!singleWorldOnly) {
        val subObjects = """
            {
              "formatVersion": 1,
              "objects": [
                $unitObject
                {"uid": 11, "name": "landing", "kind": "region", "shape": {"type": "rect", "x": 100, "y": 100, "width": 80, "height": 80}},
                {"uid": 12, "name": "sub_spawn", "kind": "waypoint", "shape": {"type": "point", "x": 260, "y": 260}}
              ]
            }
        """.trimIndent()
        Files.write(pkgDir.resolve("worlds/sub/objects.json"), subObjects.toByteArray(StandardCharsets.UTF_8))
    }

    val worldsJson = if (singleWorldOnly) {
        """
        [
          {"id": "main", "width": $w, "height": $h, "tileSize": 20, "tilesFile": "worlds/main/tiles.bin", "objectsFile": "worlds/main/objects.json", "initialZones": ["west_zone"]}
        ]
        """.trimIndent()
    } else {
        """
        [
          {"id": "main", "width": $w, "height": $h, "tileSize": 20, "tilesFile": "worlds/main/tiles.bin", "objectsFile": "worlds/main/objects.json", "initialZones": ["west_zone"]},
          {"id": "sub", "width": $w, "height": $h, "tileSize": 20, "tilesFile": "worlds/sub/tiles.bin", "objectsFile": "worlds/sub/objects.json", "wakeOnEnter": true}
        ]
        """.trimIndent()
    }
    val entryLine = if (entryScript != null) """"entryScript": "$entryScript",""" else ""
    val manifest = """
        {
          "formatVersion": 1,
          "id": "reforge:test_p040_006",
          "title": "P040-006 Test Map",
          "dependencies": ["reforge:core"],
          "defaultWorld": "main",
          $entryLine
          "tilesets": [
            {"firstGid": 1, "name": "terrain", "image": "reforge:base/terrain.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 8, "tileCount": 64}
          ],
          "worlds": $worldsJson
        }
    """.trimIndent()
    Files.write(pkgDir.resolve("map.json"), manifest.toByteArray(StandardCharsets.UTF_8))

    for ((rel, src) in scripts) {
        val out = pkgDir.resolve(rel)
        Files.createDirectories(out.parent)
        Files.write(out, src.toByteArray(StandardCharsets.UTF_8))
    }
    if (includeDummyPngAssets) {
        // Minimal valid 1x1 RGBA PNG so MapPackageReader IHDR header validation succeeds
        val dummyPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte(),
            0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41, 0x54,
            0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00, 0x05, 0x00, 0x01,
            0x0D, 0x0A, 0x2D, 0xB4.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
            0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
        Files.write(pkgDir.resolve("preview.png"), dummyPng)
        Files.createDirectories(pkgDir.resolve("assets"))
        Files.write(pkgDir.resolve("assets/secret_decal.png"), dummyPng)
    }
    val res = ContentLoader.loadMapPackage(pkgDir)
    assertTrue(res is ContentResult.Success, "Failed loading .map package: $res")
    return (res as ContentResult.Success).value
}
