package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.internal.MapObjectReader
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MapObjectSpatialContractTest {
    private val dummyPath = Paths.get("worlds/main/objects.json")

    private fun parse(json: String): List<MapObjectDefinition> =
        MapObjectReader.read(json.toByteArray(Charsets.UTF_8), dummyPath)

    @Test
    fun parsesAllFiveKindsSixShapesStaticPropsCaseSensitiveNamesAndSpawnMapping() {
        val objects = parse(
            """
            {
              "formatVersion": 1,
              "objects": [
                {
                  "uid": 1,
                  "name": "ZoneA",
                  "kind": "region",
                  "tags": ["corridor", "phase1"],
                  "shape": { "type": "rect", "x": 10, "y": 20, "width": 100, "height": 50 },
                  "props": {
                    "label": "North Corridor",
                    "priority": 3,
                    "active": true,
                    "note": null,
                    "list": [1, "two"],
                    "meta": { "tier": 2 }
                  }
                },
                {
                  "uid": 2,
                  "name": "zoneA",
                  "kind": "waypoint",
                  "shape": { "type": "point", "x": 45.5, "y": 60.5, "rotation": 180 }
                },
                {
                  "uid": 3,
                  "name": "RadarRing",
                  "kind": "region",
                  "shape": { "type": "circle", "x": 200, "y": 200, "radius": 40 }
                },
                {
                  "uid": 4,
                  "name": "OvalZone",
                  "kind": "region",
                  "shape": { "type": "ellipse", "x": 300, "y": 300, "radiusX": 60, "radiusY": 30 }
                },
                {
                  "uid": 5,
                  "name": "LCorridor",
                  "kind": "region",
                  "shape": {
                    "type": "polygon",
                    "points": [
                      { "x": 0, "y": 0 },
                      { "x": 100, "y": 0 },
                      { "x": 100, "y": 40 },
                      { "x": 40, "y": 40 },
                      { "x": 40, "y": 100 },
                      { "x": 0, "y": 100 }
                    ]
                  }
                },
                {
                  "uid": 6,
                  "name": "PatrolPath",
                  "kind": "camera",
                  "shape": { "type": "polyline", "points": [[0, 0], [50, 0], [50, 50]] }
                },
                {
                  "uid": 7,
                  "name": "Signpost",
                  "kind": "text",
                  "shape": { "type": "point", "x": 120, "y": 80 },
                  "props": { "text": "Bridge Ahead" }
                },
                {
                  "uid": 8,
                  "name": "P2Base",
                  "kind": "spawn",
                  "shape": { "type": "rect", "x": 100, "y": 140, "width": 40, "height": 40 },
                  "props": { "unitType": "heavyTank", "team": 1, "variantType": "mk2", "isCustomUnit": true }
                }
              ]
            }
            """.trimIndent(),
        )

        assertEquals(8, objects.size)
        assertEquals(MapObjectKind.REGION, objects[0].kind)
        assertEquals(listOf("corridor", "phase1"), objects[0].tags)
        assertEquals(MapObjectPropValue.StringValue("North Corridor"), objects[0].props["label"])
        assertEquals(MapObjectPropValue.NullValue, objects[0].props["note"])

        val pt = assertIs<MapObjectShape.Point>(objects[1].shape)
        assertEquals(180.0, pt.rotation)

        val circle = assertIs<MapObjectShape.Circle>(objects[2].shape)
        assertTrue(circle.containsPoint(220.0, 200.0))
        assertFalse(circle.containsPoint(241.0, 200.0))

        val ellipse = assertIs<MapObjectShape.Ellipse>(objects[3].shape)
        assertTrue(ellipse.containsPoint(350.0, 300.0))
        assertFalse(ellipse.containsPoint(300.0, 335.0))

        val poly = assertIs<MapObjectShape.Polygon>(objects[4].shape)
        assertTrue(poly.containsPoint(20.0, 80.0))
        assertFalse(poly.containsPoint(80.0, 80.0), "Concave notch outside L-corridor must return false")

        val line = assertIs<MapObjectShape.Polyline>(objects[5].shape)
        assertTrue(line.containsPoint(25.0, 0.0))
        assertFalse(line.containsPoint(25.0, 10.0))

        val spawns = MapObjectReader.extractStartingUnits(objects, widthTiles = 32, heightTiles = 32, tileWidth = 20, tileHeight = 20)
        assertEquals(1, spawns.size)
        val s = spawns.single()
        assertEquals("heavyTank", s.unitType)
        assertEquals("1", s.team)
        assertEquals("mk2", s.variantType)
        assertTrue(s.isCustomUnit)
        assertEquals(120.0, s.worldX)
        assertEquals(160.0, s.worldY)
        assertEquals(6, s.col)
        assertEquals(8, s.row)
    }

    @Test
    fun hardRejectsPortalKindLegacyTriggerFieldsDuplicateNamesAndDegenerateGeometry() {
        val redCases = listOf(
            // Dedicated portal kind forbidden
            """{"objects":[{"uid":1,"name":"Gate","kind":"portal","shape":{"type":"rect","x":0,"y":0,"width":20,"height":20}}]}""",
            """{"objects":[{"uid":1,"name":"Gate","kind":"PORTAL","shape":{"type":"rect","x":0,"y":0,"width":20,"height":20}}]}""",
            // Legacy coupled trigger wiring at top-level or inside props forbidden
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"rect","x":0,"y":0,"width":20,"height":20},"triggers":[]}]}""",
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"rect","x":0,"y":0,"width":20,"height":20},"props":{"activatedBy":"t1"}}]}""",
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"rect","x":0,"y":0,"width":20,"height":20},"props":{"activated_by":"t1"}}]}""",
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"rect","x":0,"y":0,"width":20,"height":20},"props":{"portal_target":"bunker"}}]}""",
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"rect","x":0,"y":0,"width":20,"height":20},"props":{"portalTarget":"bunker"}}]}""",
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"rect","x":0,"y":0,"width":20,"height":20},"props":{"onEnter":"tp @e"}}]}""",
            // Duplicate case-sensitive name & duplicate uid
            """{"objects":[{"uid":1,"name":"Dup","kind":"region","shape":{"type":"point","x":0,"y":0}},{"uid":2,"name":"Dup","kind":"waypoint","shape":{"type":"point","x":5,"y":5}}]}""",
            """{"objects":[{"uid":1,"name":"A","kind":"waypoint","shape":{"type":"point","x":0,"y":0}},{"uid":1,"name":"B","kind":"waypoint","shape":{"type":"point","x":5,"y":5}}]}""",
            // Non-positive dimensions & non-finite numbers
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"rect","x":0,"y":0,"width":0,"height":10}}]}""",
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"circle","x":0,"y":0,"radius":-5}}]}""",
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"ellipse","x":0,"y":0,"radiusX":10,"radiusY":0}}]}""",
            """{"objects":[{"uid":1,"kind":"waypoint","shape":{"type":"point","x":1e309,"y":0}}]}""",
            // Degenerate polygons (<3 vertices, collinear, self-intersecting bowtie) & zero-length polyline
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"polygon","points":[[0,0],[10,0]]}}]}""",
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"polygon","points":[[0,0],[10,0],[20,0]]}}]}""",
            """{"objects":[{"uid":1,"kind":"region","shape":{"type":"polygon","points":[[0,0],[20,20],[20,0],[0,20]]}}]}""",
            """{"objects":[{"uid":1,"kind":"camera","shape":{"type":"polyline","points":[[5,5],[5,5]]}}]}""",
        )

        for (badJson in redCases) {
            assertFailsWith<RuntimeException>("Expected rejection for: $badJson") {
                parse(badJson)
            }
        }
    }
}
