package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.hud.HudTacticalBannerOverlay
import com.rustedwarfare.reforge.client.hud.MatchMessageStreamState
import com.rustedwarfare.reforge.client.overlay.MinimapTextureSync
import com.rustedwarfare.reforge.client.render.MapArea
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.render.TileAverageColor
import com.rustedwarfare.reforge.client.session.OfflineCameraController
import com.rustedwarfare.reforge.client.session.SandboxMode
import com.rustedwarfare.reforge.client.session.SandboxOptions
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectPropValue
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioSubWorld
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngP040002CameraBannerAndDirtyTerrainTest {

    private fun multiWorldCameraScenario(mode: SandboxMode = SandboxMode.NO_FOG): Pair<Scenario, SandboxOptions> {
        val root = Path.of(checkNotNull(System.getProperty("p001.inputs.dir")))
        val unit = (ContentLoader.loadUnitVariant(root.resolve("units/weaponless_tank.ini")) as ContentResult.Success).value
        val unitDefs = mapOf("c_tank" to unit)
        val ts = TileSetDefinition(
            firstGid = 1,
            name = "terrain",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("terrain.png"),
            blockedTileIds = emptySet(),
        )
        val camObj = MapObjectDefinition(
            uid = 10,
            name = "bunker_overview",
            kind = MapObjectKind.CAMERA,
            shape = MapObjectShape.Point(240.0, 160.0),
            props = mapOf(
                "zoom" to MapObjectPropValue.NumberValue(2.2),
                "transitionTicks" to MapObjectPropValue.NumberValue(20.0),
            ),
        )
        val mainMap = MapDefinition(
            widthTiles = 40,
            heightTiles = 30,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(ts),
            groundGids = IntArray(40 * 30) { 1 },
            blocking = BlockingGrid(40, 30, BooleanArray(40 * 30) { false }),
        )
        val bunkerMap = MapDefinition(
            widthTiles = 30,
            heightTiles = 20,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(ts),
            groundGids = IntArray(30 * 20) { 1 },
            blocking = BlockingGrid(30, 20, BooleanArray(30 * 20) { false }),
            mapObjects = listOf(camObj),
        )
        val scenario = Scenario(
            scenarioId = "eng-p040-002-camera",
            map = mainMap,
            unitDefinitions = unitDefs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "blue"),
                Player("p2", PlayerControl.AI, "red"),
            ),
            units = listOf(
                UnitSpawn("p1_tank", "p1", "c_tank", Position(100.0, 100.0), 0.0, worldId = "main"),
                UnitSpawn("p2_hidden", "p2", "c_tank", Position(700.0, 500.0), 0.0, worldId = "main"),
            ),
            coordinateModel = CoordinateModel("screen-plane", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("fixed-sim-tick", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(12.0, 12.0),
            economyContract = EconomyContract(mapOf("p1" to 5_000L, "p2" to 5_000L)),
            subWorlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = false),
                ScenarioSubWorld("bunker", bunkerMap, wakeOnEnter = false),
            ),
            defaultWorldId = "main",
        )
        val opts = SandboxOptions(
            mode = mode,
            shareAlliedVision = true,
            deploymentEnabled = true,
            developerMode = true,
        )
        return scenario to opts
    }

    @Test
    fun threeDimensionalCameraActivateSubWorldZoomManualTakeoverAndFogSafeFollow() {
        val (scenario, opts) = multiWorldCameraScenario(SandboxMode.MEMORY)
        SandboxSession(scenario, options = opts).use { session ->
            val projection = MapProjection(
                800.0,
                600.0,
                MapArea(0.0, 0.0, 800.0, 600.0),
                fillViewport = true,
                overscrollFence = true,
            )
            val camera = OfflineCameraController(projection)
            session.onActiveWorldChanged = { _, targetWid, _ ->
                val targetMap = scenario.mapForWorld(targetWid)
                projection.reconfigureWorldBounds(
                    targetMap.widthTiles.toDouble() * targetMap.tileWidth,
                    targetMap.heightTiles.toDouble() * targetMap.tileHeight,
                )
            }

            // 1. Fog-safe follow: following fog-hidden enemy MUST emit TargetUnavailable & NOT move camera
            val startCenter = projection.camera.center
            session.submitSandboxCommand("/camera follow p2_hidden")
            session.tick()
            session.updateCamera(camera)
            assertFalse(camera.followsUnit, "Fog-hidden enemy must not be followed")
            assertEquals(startCenter, projection.camera.center, "Camera must not leak hidden enemy coordinates")

            // 2. Activate kind="camera" MapObject in sub-world `bunker` with zoom=2.2, transitionTicks=20
            session.submitSandboxCommand("/camera activate @bunker:bunker_overview")
            session.tick()
            session.updateCamera(camera)
            assertEquals("bunker", session.activeWorldId, "Cross-world camera activate must switch activeWorldId")
            assertTrue(camera.isScriptedControlActive)
            val midZoomBefore = projection.camera.zoom
            repeat(10) {
                session.tick()
                session.updateCamera(camera)
            }
            val midZoom = projection.camera.zoom
            assertTrue(midZoom > midZoomBefore && midZoom < 2.2, "Mid-pan zoom must smoothly interpolate: $midZoom")
            repeat(12) {
                session.tick()
                session.updateCamera(camera)
            }
            assertEquals(240.0, projection.camera.center.x, 1.0)
            assertEquals(160.0, projection.camera.center.y, 1.0)
            assertEquals(2.2, projection.camera.zoom, 0.05)
            assertFalse(camera.isScriptedControlActive, "Pan must complete cleanly")

            // 3. Manual takeover cancels active pan immediately
            session.submitSandboxCommand("/camera pan @bunker:bunker_overview duration=60t zoom=1.2")
            session.tick()
            session.updateCamera(camera)
            assertTrue(camera.isScriptedControlActive)
            camera.takeOver("manual-zoom")
            assertFalse(camera.isScriptedControlActive, "Manual input must immediately yield scripted camera")
        }
    }

    @Test
    fun bannerFeedObjectivesAndIncrementalMinimapTileDeltaSync() {
        val (scenario, opts) = multiWorldCameraScenario(SandboxMode.NO_FOG)
        SandboxSession(scenario, options = opts).use { session ->
            val feed = MatchMessageStreamState()
            val banner = HudTacticalBannerOverlay()

            session.submitSandboxCommand("""/msg all "Hold The Line" channel=banner duration=2s""")
            session.submitSandboxCommand("""/msg all "Reinforcements inbound" channel=feed""")
            session.submitSandboxCommand("""/objective set obj1 active "Defend Sector A"""")
            session.tick()

            val obs = session.observation
            banner.sync(0.5f, obs.authoritativeMessages, obs.objectives, feed, sessionIdentity = 1001)
            assertEquals(1, feed.allEntries.size)
            assertEquals("Reinforcements inbound", feed.allEntries.first().bodyText)
            val active = assertNotNull(banner.currentBannerForTest)
            assertEquals("Hold The Line", active.text)
            assertEquals(1, banner.currentObjectivesForTest.size)
            assertEquals("Defend Sector A", banner.currentObjectivesForTest.first().text)

            // Deduplication on repeated sync + expiry after duration
            banner.sync(0.5f, obs.authoritativeMessages, obs.objectives, feed, sessionIdentity = 1001)
            assertEquals(1, feed.allEntries.size, "Monotonic messageId must prevent duplicate feed entries")

            // Match switch / restart (new sessionIdentity) must reset lastIngestedMessageId and clear stale banner
            val feedMatch2 = MatchMessageStreamState()
            banner.sync(0.1f, obs.authoritativeMessages, obs.objectives, feedMatch2, sessionIdentity = 2002)
            assertEquals(1, feedMatch2.allEntries.size, "New match with messageId starting at 1 must not be dropped")
            assertEquals("Hold The Line", assertNotNull(banner.currentBannerForTest).text)
            banner.sync(2.1f, obs.authoritativeMessages, obs.objectives, feedMatch2, sessionIdentity = 2002)
            assertNull(banner.currentBannerForTest, "Banner must fade out and clear after duration")

            // Dynamic alliance reflected in SandboxSession.isAlliedPlayer
            assertFalse(session.isAlliedPlayer("p2"))
            session.submitSandboxCommand("/ally p1 p2 allied")
            session.tick()
            assertTrue(session.isAlliedPlayer("p2"), "SandboxSession.isAlliedPlayer must reflect dynamic ally command")

            // MinimapTextureSync incremental Tile Delta repaint (only changed cells scanned!)
            val map = scenario.mapForWorld("main")
            val sync = MinimapTextureSync(
                widthTiles = map.widthTiles,
                heightTiles = map.heightTiles,
                visualLayers = map.visualLayers,
                tileColors = mapOf(
                    1 to TileAverageColor(76, 178, 76, 1f),
                    2 to TileAverageColor(25, 76, 217, 1f),
                ),
                resourcePoolFlags = BooleanArray(map.widthTiles * map.heightTiles),
            )
            assertTrue(sync.sync(session.frame))
            val colorBefore = sync.rgbaAt(5 * map.widthTiles + 5)

            session.submitSandboxCommand("/tile set 5 5 ground=terrain:1")
            session.tick()
            assertEquals(1L, session.observation.tileDeltaRevision)
            val dirtyPixels = ArrayList<Pair<Int, Int>>()
            assertTrue(sync.sync(session.frame) { c, r, _ -> dirtyPixels.add(c to r) })
            assertEquals(listOf(5 to 5), dirtyPixels, "Only the mutated tile pixel must repaint on minimap")
            assertEquals(1, sync.lastScanCellVisits, "Incremental tile delta sync must avoid full-map scan")
            assertNotEquals(colorBefore, sync.rgbaAt(5 * map.widthTiles + 5))
        }
    }

    @Test
    fun fogDelayedTileDeltaRevealsIncrementallyWithoutFullMinimapScan() {
        val (scenario, opts) = multiWorldCameraScenario(SandboxMode.MEMORY)
        SandboxSession(scenario, options = opts).use { session ->
            val map = scenario.mapForWorld("main")
            val sync = MinimapTextureSync(
                widthTiles = map.widthTiles,
                heightTiles = map.heightTiles,
                visualLayers = map.visualLayers,
                tileColors = mapOf(
                    1 to TileAverageColor(76, 178, 76, 1f),
                    2 to TileAverageColor(25, 76, 217, 1f),
                ),
                resourcePoolFlags = BooleanArray(map.widthTiles * map.heightTiles),
            )
            assertTrue(sync.sync(session.frame))
            assertEquals(1L, sync.fullSyncCount)

            // Mutate tile (35, 25) deep inside unexplored black fog: tileDeltaRevision bumps,
            // but player observation must NOT leak unexplored deltas yet.
            session.submitSandboxCommand("/tile set 35 25 ground=terrain:1")
            session.tick()
            assertEquals(1L, session.observation.tileDeltaRevision)
            assertTrue(session.observation.tileDeltas.isEmpty(), "Unexplored fog cell must not leak in tileDeltas")
            sync.sync(session.frame)
            val beforeRevealColor = sync.rgbaAt(25 * map.widthTiles + 35)

            // Now reveal (35, 25) by spawning a friendly scout right beside it:
            // tileDeltaRevision stays 1L, knowledge revision advances, and the delta MUST apply incrementally!
            session.submitSandboxCommand("/spawn c_tank 710 510 p1")
            session.tick()
            assertEquals(1L, session.observation.tileDeltaRevision)
            assertTrue(session.observation.tileDeltas.any { it.col == 35 && it.row == 25 })
            assertTrue(sync.sync(session.frame))
            assertEquals(1L, sync.fullSyncCount, "Fogged tile delta reveal must stay incremental, never full-map scan")
            assertTrue(sync.incrementalSyncCount >= 1L)
            assertNotEquals(beforeRevealColor, sync.rgbaAt(25 * map.widthTiles + 35))
        }
    }
}
