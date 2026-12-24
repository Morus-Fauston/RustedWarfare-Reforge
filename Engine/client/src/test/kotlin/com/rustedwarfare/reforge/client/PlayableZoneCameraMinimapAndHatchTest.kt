package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.overlay.Minimap
import com.rustedwarfare.reforge.client.overlay.MinimapTextureSync
import com.rustedwarfare.reforge.client.render.MapArea
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.session.SandboxFrame
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandRequest
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Client-layer contract tests for `ENG-P039-005`:
 * 1. `MapProjection` Active AABB camera clamp & zero-jump relaxation when `/zone unlock` expands bounds.
 * 2. `Minimap` active AABB window projection + aspect re-adaptation + `MinimapTextureSync` dark-steel
 *    locked zone pixels strictly distinct from black unexplored fog.
 * 3. Zero offscreen `FrameBuffer` (`FBO`) static guard across `:Engine:client`.
 */
class PlayableZoneCameraMinimapAndHatchTest {

    @Test
    fun mapProjectionActiveAabbFenceClampsAndExpandsWithZeroCameraJump() {
        val projection = MapProjection(
            worldWidth = 1000.0,
            worldHeight = 600.0,
            mapArea = MapArea(0.0, 0.0, 960.0, 640.0),
            fillViewport = true,
            overscrollFence = true,
        )
        projection.updateViewportMetrics(width = 960.0, height = 640.0, rightInset = 200.0, pixelsPerUiUnit = 1.0)
        // Lock active AABB to west half [0..500, 0..600].
        projection.updatePlayableBounds(0.0, 0.0, 500.0, 600.0)
        val minZoomWest = projection.minZoom

        // Attempting to pan far into locked east zone [800, 300] must clamp at the west AABB fence.
        projection.centerBattlefieldOn(Position(850.0, 300.0))
        val clampedCenter = projection.camera.center
        val clampedWorldCenterX = clampedCenter.x - (projection.sidebarRightInset * 0.5) / projection.scale
        assertTrue(clampedWorldCenterX <= 500.01, "Camera world center X ($clampedWorldCenterX) must clamp to activeMaxX=500")

        // Now focus squarely inside west zone at (260, 280) and expand AABB to full map [0..1000, 0..600] (/zone unlock).
        projection.centerBattlefieldOn(Position(260.0, 280.0))
        val centerBeforeUnlock = projection.camera.center
        val zoomBeforeUnlock = projection.camera.zoom

        projection.updatePlayableBounds(0.0, 0.0, 1000.0, 600.0)
        assertEquals(centerBeforeUnlock.x, projection.camera.center.x, 1e-6, "Expanding playable AABB must cause 0.0px X camera jump")
        assertEquals(centerBeforeUnlock.y, projection.camera.center.y, 1e-6, "Expanding playable AABB must cause 0.0px Y camera jump")
        assertEquals(zoomBeforeUnlock, projection.camera.zoom, 1e-6, "Zoom inside valid range must not jump on /zone unlock")
        assertTrue(projection.minZoom < minZoomWest, "minZoom should smoothly relax as active AABB widens")

        // After unlock, camera can freely pan into the newly unlocked east zone (850, 300).
        projection.centerBattlefieldOn(Position(850.0, 300.0))
        val eastWorldCenterX = projection.camera.center.x - (projection.sidebarRightInset * 0.5) / projection.scale
        assertEquals(850.0, eastWorldCenterX, 1.0)
    }

    @Test
    fun minimapProjectsActiveAabbWindowAndShadesLockedConcavityDistinctFromBlackFog() {
        val loaded = ContentLoader.loadBuiltInCoreContentSet()
        check(loaded is ContentResult.Success)
        val defs = loaded.value.units
        val zoneWest = MapObjectDefinition(
            uid = 1,
            name = "zone_west",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(0.0, 0.0, 200.0, 200.0),
        )
        val zoneCorner = MapObjectDefinition(
            uid = 2,
            name = "zone_corner",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(200.0, 200.0, 200.0, 200.0),
        )
        val zoneTopRight = MapObjectDefinition(
            uid = 3,
            name = "zone_top_right",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(200.0, 0.0, 200.0, 200.0),
        )
        val map = MapDefinition(
            widthTiles = 20,
            heightTiles = 20,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(400) { 1 },
            blocking = BlockingGrid(20, 20, BooleanArray(400)),
            mapObjects = listOf(zoneWest, zoneCorner, zoneTopRight),
            initialZoneNames = listOf("zone_west", "zone_corner"),
        )
        val players = listOf(Player("p1", PlayerControl.LOCAL, teamId = "a"))
        val spawns = listOf(UnitSpawn("u1", "p1", "c_tank", Position(100.0, 100.0), heading = 0.0))
        val scenario = Scenario(
            scenarioId = "minimap-pz",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            automaticVision = null,
            combatContract = CombatContract(1, 0, mapOf("u1" to 1L), 2L),
            economyContract = EconomyContract(mapOf("p1" to 500L)),
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX),
        )
        val host = OfflineSandboxHost(scenario, deploymentEnabled = true)
        val ctx = host.context
        val world = ctx.world
        try {
            val obs = ctx.observePlayer(world, "p1")
            val pz = assertNotNull(obs.playableZone)
            val frame = SandboxFrame.fromAuthorized(obs, map.widthTiles, map.heightTiles, null, map.groundGids)
            val sync = MinimapTextureSync(
                widthTiles = map.widthTiles,
                heightTiles = map.heightTiles,
                visualLayers = map.visualLayers,
                tileColors = mapOf(1 to com.rustedwarfare.reforge.client.render.TileAverageColor(90, 132, 76, 1.0f)),
                resourcePoolFlags = BooleanArray(400),
            )
            assertTrue(sync.sync(frame))
            // Cell (15, 2) is inside the active AABB (0..19 x 0..19) yet strictly NON-PLAYABLE (upper-right cutout).
            val lockedRgba = sync.rgbaAt(2 * 20 + 15)
            assertNotEquals(
                MinimapTextureSync.RGBA_UNEXPLORED,
                lockedRgba,
                "Locked non-playable cutout pixel must be visually distinct from pure-black unexplored fog",
            )
            assertTrue(
                lockedRgba == MinimapTextureSync.RGBA_LOCKED_STEEL_DARK ||
                    lockedRgba == MinimapTextureSync.RGBA_LOCKED_STEEL_STRIPE,
            )

            // Verify Minimap active window projection maps active window corners accurately.
            val minimap = Minimap(400.0, 400.0, MapArea(0.0, 0.0, 200.0, 200.0))
            minimap.updateActiveWorldWindow(0.0, 0.0, 200.0, 200.0)
            assertEquals(100f, minimap.x(100.0), 0.1f)
            assertEquals(100f, minimap.y(100.0), 0.1f)
            val located = assertNotNull(minimap.locate(100.0, 100.0))
            assertEquals(100.0, located.x, 0.5)
            assertEquals(100.0, located.y, 0.5)

            // Unlock upper-right cutout via /zone unlock and verify MinimapTextureSync detects revision delta and repaints!
            val receipt = host.submit(SandboxCommandRequest(1L, world, 1L, "/zone unlock @zone_top_right"))
            assertEquals(SandboxCommandStatus.QUEUED, receipt.status, "Expected /zone unlock queued: $receipt")
            host.advance(Step(1L, 1.0, "sim-tick"))
            val unlockedObs = ctx.observePlayer(world, "p1")
            val unlockedPz = assertNotNull(unlockedObs.playableZone)
            assertTrue(unlockedPz.revision > pz.revision, "Playable zone revision must advance after /zone unlock")
            assertTrue(unlockedPz.isPlayableCell(15, 2), "Cell (15, 2) must become playable after /zone unlock")
            val unlockedFrame = SandboxFrame.fromAuthorized(unlockedObs, map.widthTiles, map.heightTiles, null, map.groundGids)
            assertTrue(sync.sync(unlockedFrame), "MinimapTextureSync must detect playableZone revision delta and repaint")
            val unlockedRgba = sync.rgbaAt(2 * 20 + 15)
            assertNotEquals(
                MinimapTextureSync.RGBA_LOCKED_STEEL_DARK,
                unlockedRgba,
                "Unlocked cell must no longer render as locked dark-steel",
            )
            assertNotEquals(
                MinimapTextureSync.RGBA_LOCKED_STEEL_STRIPE,
                unlockedRgba,
                "Unlocked cell must no longer render as locked steel stripe",
            )
        } finally {
            host.close()
        }
    }

    @Test
    fun clientProductionCodeRemainsStrictlyZeroOffscreenFrameBuffer() {
        val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }
            .first { Files.isDirectory(it.resolve("Engine/client/src/main/kotlin")) }
        val clientMain = repoRoot.resolve("Engine/client/src/main/kotlin")
        val fboHits = mutableListOf<String>()
        Files.walk(clientMain).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.forEach { file ->
                val text = Files.readString(file)
                if (Regex("""\bFrameBuffer\b""").containsMatchIn(text)) {
                    fboHits.add(clientMain.relativize(file).toString())
                }
            }
        }
        assertTrue(fboHits.isEmpty(), "Zero offscreen FrameBuffer (FBO) allowed in client production code: $fboHits")
    }
}
