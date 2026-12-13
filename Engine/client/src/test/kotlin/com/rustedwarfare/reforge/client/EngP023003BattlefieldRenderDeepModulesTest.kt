package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.lang.management.ManagementFactory
import kotlin.test.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class EngP023003BattlefieldRenderDeepModulesTest {

    @Test
    fun fogWindowRejectsUnavailableCountersAndAllocationAtLimit() {
        val real = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val unsupported = object : com.sun.management.ThreadMXBean by real {
            override fun isThreadAllocatedMemorySupported() = false
        }
        assertFailsWith<IllegalStateException> { requireFogCounter(null) }
        assertFailsWith<IllegalStateException> { requireFogCounter(unsupported) }
        checkFogAllocation(4, 4)
        checkFogAllocation(0, 1_199_999)
        for ((start, end) in listOf(-1L to -1L, -1L to 0L, 1L to -1L, 2L to 1L)) {
            assertFailsWith<IllegalStateException> { checkFogAllocation(start, end) }
        }
        assertFailsWith<AssertionError> { checkFogAllocation(0, 1_200_000) }
    }

    private fun requireFogCounter(counter: com.sun.management.ThreadMXBean?): com.sun.management.ThreadMXBean {
        val threadBean = checkNotNull(counter) {
            "Fog allocation unverified: missing thread counter"
        }
        check(threadBean.isThreadAllocatedMemorySupported) { "Fog allocation unverified: unsupported" }
        if (!threadBean.isThreadAllocatedMemoryEnabled) threadBean.isThreadAllocatedMemoryEnabled = true
        check(threadBean.isThreadAllocatedMemoryEnabled) { "Fog allocation unverified: disabled" }
        return threadBean
    }

    private fun checkFogAllocation(start: Long, end: Long) {
        check(start >= 0 && end >= start) { "Fog allocation unverified: start=$start end=$end" }
        val bytes = end - start
        println("fog tick + makeFrame threadBytes=$bytes")
        assertTrue(bytes < 1_200_000L, "Expected fog tick + makeFrame allocation < 1200000 bytes, got $bytes")
    }

    private fun loadCoreUnits(): Pair<Map<String, UnitDefinition>, MaintenanceContract> {
        val pack = when (val res = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> res.value
            is ContentResult.Failure -> fail("Failed to load built-in core pack: ${res.error}")
        }
        val req = MaintenanceContract.requiredBuildingTypeIds(pack.units)
        val prices = req.associateWith { id ->
            val d = pack.units.getValue(id)
            d.siteConstruction?.price ?: d.construction?.price ?: d.build?.price ?: 1000L
        }
        return pack.units to MaintenanceContract(prices)
    }

    private fun build350Map(spawns: List<UnitSpawn>): MapDefinition {
        val w = 350
        val h = 350
        val total = w * h
        val spawnClear = BooleanArray(total)
        for (sp in spawns) {
            val sc = (sp.position.x / 20.0).toInt()
            val sr = (sp.position.y / 20.0).toInt()
            for (dr in -8..8) {
                val r = sr + dr
                if (r !in 0 until h) continue
                for (dc in -8..8) {
                    val c = sc + dc
                    if (c !in 0 until w) continue
                    spawnClear[r * w + c] = true
                }
            }
        }
        val blocked = BooleanArray(total)
        val pools = BooleanArray(total)
        val groundGids = IntArray(total) { idx ->
            if (spawnClear[idx]) 1 else 1 + (idx % 4)
        }
        val detailGids = IntArray(total) { idx ->
            if (!spawnClear[idx] && idx % 17 == 0) 2 else 0
        }
        for (idx in 0 until total) {
            if (spawnClear[idx]) continue
            if (idx % 37 == 5) blocked[idx] = true
            else if (idx % 53 == 9) pools[idx] = true
        }
        val layers = listOf(
            MapVisualLayer("Ground", MapVisualLayerKind.GROUND, groundGids),
            MapVisualLayer("GroundDetails", MapVisualLayerKind.GROUND_DETAILS, detailGids),
        )
        val openGrid = BlockingGrid(w, h, blocked)
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = groundGids,
            blocking = openGrid,
            hoverBlockingOverride = openGrid,
            overCliffBlockingOverride = openGrid,
            overCliffWaterBlockingOverride = openGrid,
            visualLayers = layers,
            resourcePoolsOverride = pools,
            triggerInfo = MapTriggerInfo(mapType = "skirmish"),
        )
    }

    private fun buildScenario(
        map: MapDefinition,
        players: List<Player>,
        spawns: List<UnitSpawn>,
        defs: Map<String, UnitDefinition>,
        maintenance: MaintenanceContract,
    ): Scenario {
        val objIds = spawns.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = "eng-p023-003-client-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(20260703, -1, objIds, (spawns.size + 100).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to 50_000L }),
            maintenanceContract = maintenance,
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
    }

    @Test
    fun h05_h06_sandboxFrameZero122500RebuildAndDirtyBlockFogAndMinimapSyncBitExact() {
        val (defs, maintenance) = loadCoreUnits()
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val scoutStart = Position(360.0, 360.0)
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(300.0, 300.0), 0.0),
            UnitSpawn("p1-scout", "p1", "c_interceptor", scoutStart, 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(6500.0, 6500.0), 0.0),
        )
        val map = build350Map(spawns)
        val scenario = buildScenario(map, players, spawns, defs, maintenance)

        val tileColors = mapOf(
            1 to TileAverageColor(80, 120, 70, 1f),
            2 to TileAverageColor(110, 130, 85, 0.45f),
            3 to TileAverageColor(180, 160, 60, 1f),
            4 to TileAverageColor(60, 65, 70, 1f),
        )
        val poolFlags = BooleanArray(350 * 350) { idx -> map.isResourcePool(idx % 350, idx / 350) }

        for (mode in listOf(SandboxMode.MEMORY, SandboxMode.HARDCORE)) {
            SandboxSession(scenario, options = SandboxOptions(mode = mode)).use { session ->
                val fogSync = TerrainFogMaskSync(350, 350)
                val miniSync = MinimapTextureSync(350, 350, map.visualLayers, tileColors, poolFlags)

                assertTrue(fogSync.sync(session.frame))
                assertTrue(miniSync.sync(session.frame))
                assertEquals(122_500, fogSync.lastScanCellVisits)
                assertEquals(122_500, miniSync.lastScanCellVisits)

                assertFalse(fogSync.sync(session.frame))
                assertFalse(miniSync.sync(session.frame))
                assertEquals(0, fogSync.lastScanCellVisits)
                assertEquals(0, miniSync.lastScanCellVisits)

                session.select(scoutStart)
                assertIs<ActionResult.Accepted>(session.move(Position(3500.0, 3500.0)))

                val threadBean = requireFogCounter(ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)

                var sawIncrementalEdgeUpdate = false
                for (step in 1..30) {
                    val prevRev = session.frame.knowledgeRevision
                    val b0 = threadBean.currentThreadAllocatedBytes
                    session.tick(publishRenderFrame = true)
                    val b1 = threadBean.currentThreadAllocatedBytes
                    val curFrame = session.frame

                    assertSame(curFrame.unitsById, curFrame.unitsById)
                    assertSame(curFrame.weaponsByUnitId, curFrame.weaponsByUnitId)

                    val fogChanged = fogSync.sync(curFrame)
                    val miniChanged = miniSync.sync(curFrame)
                    if (curFrame.knowledgeRevision > prevRev && fogChanged && miniChanged) {
                        sawIncrementalEdgeUpdate = true
                        assertTrue(
                            fogSync.lastScanCellVisits in 1..2500,
                            "Expected incremental fog sync to visit <= 2500 cells on 350x350 map, got ${fogSync.lastScanCellVisits}",
                        )
                        assertTrue(
                            miniSync.lastScanCellVisits in 1..2500,
                            "Expected incremental minimap sync to visit <= 2500 cells on 350x350 map, got ${miniSync.lastScanCellVisits}",
                        )
                        checkFogAllocation(b0, b1)
                    }

                    if (step % 10 == 0) {
                        val freshFog = TerrainFogMaskSync(350, 350).also { it.sync(curFrame) }
                        val freshMini = MinimapTextureSync(350, 350, map.visualLayers, tileColors, poolFlags).also { it.sync(curFrame) }
                        assertEquals(freshFog.totalKnownCells, fogSync.totalKnownCells)
                        assertEquals(freshFog.totalVisibleCells, fogSync.totalVisibleCells)
                        for (idx in 0 until 122_500) {
                            assertEquals(freshFog.rgbaAt(idx), fogSync.rgbaAt(idx), "Fog RGBA mismatch at $idx step=$step mode=$mode")
                            assertEquals(freshMini.rgbaAt(idx), miniSync.rgbaAt(idx), "Minimap RGBA mismatch at $idx step=$step mode=$mode")
                        }
                        assertEquals(122_500, curFrame.terrain.size)
                        val sampleCell = curFrame.terrain[(300 / 20) * 350 + (300 / 20)]
                        assertTrue(sampleCell.known && sampleCell.visible)
                        assertFailsWith<UnsupportedOperationException> {
                            (curFrame.terrain as MutableList<TerrainFrameCell>).clear()
                        }
                    }
                }
                assertTrue(sawIncrementalEdgeUpdate, "Expected scout movement to trigger incremental fog & minimap updates in $mode")
            }
        }
    }

    @Test
    fun battlefieldFrameContextViewportCullingAndIdleEffectFastPaths() {
        val (defs, maintenance) = loadCoreUnits()
        val spiderId = defs.values.first { it.attachmentLayout != null }.id
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val builderStart = Position(1120.0, 400.0)
        val spawns = buildList {
            add(UnitSpawn("p1-cc", "p1", "commandCenter", Position(400.0, 400.0), 0.0))
            add(UnitSpawn("p1-edge-spider", "p1", spiderId, Position(1020.0, 450.0), 90.0))
            add(UnitSpawn("p1-edge-air", "p1", "c_interceptor", Position(980.0, 420.0), 45.0))
            add(UnitSpawn("p1-builder", "p1", "builder", builderStart, 180.0))
            for (i in 0 until 60) {
                val fx = 3000.0 + (i % 10) * 320.0
                val fy = 3000.0 + (i / 10) * 320.0
                add(UnitSpawn("p1-far-$i", "p1", "c_tank", Position(fx, fy), 0.0))
            }
            add(UnitSpawn("p2-cc", "p2", "commandCenter", Position(6400.0, 6400.0), 0.0))
        }
        val map = build350Map(spawns)
        val scenario = buildScenario(map, players, spawns, defs, maintenance)

        SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            session.select(builderStart)
            assertIs<ActionResult.Accepted>(session.build("fabricatorT1", Position(860.0, 400.0)))
            repeat(25) { session.tick(publishRenderFrame = (it == 24)) }

            val resources = session.renderResources
            val projection = MapProjection(7000.0, 7000.0, MapArea(0.0, 0.0, 960.0, 640.0), fillViewport = true, overscrollFence = true)
            projection.updateViewportMetrics(960.0, 640.0, rightInset = 232.0, pixelsPerUiUnit = 2.0)
            projection.restoreCamera(MapCamera(Position(500.0, 450.0), projection.maxZoom * 0.5))

            val ctx = BattlefieldFrameContext.create(session.frame, projection)
            val culledScene = UnitSceneProjector.projectScene(ctx, resources, projection, session.selectedIds, cullOffscreen = true)
            val fullScene = UnitSceneProjector.projectScene(session.frame.observation, resources, projection, session.selectedIds)

            assertTrue(
                culledScene.allUnits.size < fullScene.allUnits.size - 50,
                "Expected >= 50 far-offscreen units to be culled, culled=${culledScene.allUnits.size} vs full=${fullScene.allUnits.size}",
            )
            val projectedIds = culledScene.allUnits.map { it.unit.unitId }.toSet()
            assertTrue("p1-cc" in projectedIds, "In-viewport command center must be projected")
            assertTrue("p1-edge-spider" in projectedIds, "Viewport-edge modular spider must not be prematurely culled")
            assertTrue("p1-edge-air" in projectedIds, "Viewport-edge aircraft must not be prematurely culled")
            val spiderAttachments = session.frame.observation.units.filter {
                it.attachment?.parentUnitId == "p1-edge-spider" && resources.units.getValue(it.typeId).isDrawn(it)
            }
            for (att in spiderAttachments) {
                assertTrue(att.unitId in projectedIds, "Parent-anchored attachment ${att.unitId} must not be culled")
            }

            val trailPres = AfterburnTrailPresentation()
            val nukePres = NuclearPresentation()
            assertSame(emptyList(), trailPres.project(session.frame.observation, resources, ctx.unitsById))
            assertSame(emptyList(), nukePres.project(session.frame.observation))
        }
    }
}
