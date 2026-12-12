package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.fail
import com.rustedwarfare.reforge.client.session.*

class EngP022001ClientConstructionPreviewParityTest {

    @Test
    fun `SandboxSession previewConstruction matches core PlayerObservation previewConstruction single source of truth`() {
        val pack = when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> fail("Failed to load reforge:core: ${loaded.error}")
        }
        val defs = pack.units
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(defs)
        val maint = MaintenanceContract(requiredIds.associateWith { id ->
            val def = defs.getValue(id)
            def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 1000L
        })
        val w = 40
        val h = 40
        val total = w * h
        val poolCell = 7 to 6       // (150, 130)
        val blockedCell = 10 to 6   // (210, 130)
        val zeroGrid = BlockingGrid(w, h, BooleanArray(total))
        val waterBlock = BlockingGrid(w, h, BooleanArray(total) { true })
        val pools = BooleanArray(total) { idx -> ((idx % w) to (idx / w)) == poolCell }
        val bldBlocked = BooleanArray(total) { idx -> ((idx % w) to (idx / w)) == blockedCell }
        val dummyTileSet = TileSetDefinition(1, "test", 20, 20, Path.of("dummy.png"), emptySet())
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(dummyTileSet),
            groundGids = IntArray(total) { 1 },
            blocking = zeroGrid,
            waterBlockingOverride = waterBlock,
            hoverBlockingOverride = zeroGrid,
            overCliffBlockingOverride = zeroGrid,
            overCliffWaterBlockingOverride = zeroGrid,
            resourcePoolsOverride = pools,
            buildingBlockedOverride = bldBlocked,
            waterCellsOverride = BooleanArray(total),
            nativeLiquidCellsOverride = BooleanArray(total),
            cliffCellsOverride = BooleanArray(total),
        )
        val units = listOf(
            UnitSpawn("b1", "p1", "builder", Position(130.0, 190.0), 0.0),
            UnitSpawn("cc1", "p1", "commandCenter", Position(90.0, 90.0), 0.0),
        )
        val scene = Scenario(
            scenarioId = "eng-p022-001-client-parity",
            map = map,
            unitDefinitions = defs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.AI, "B")),
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
            combatContract = CombatContract(77, -1, mapOf("b1" to 1L, "cc1" to 2L), 10L),
            economyContract = EconomyContract(mapOf("p1" to 10_000L, "p2" to 10_000L)),
            maintenanceContract = maint,
        )

        SandboxSession(scene, options = SandboxOptions(SandboxMode.MEMORY)).use { session ->
            session.select(Position(130.0, 190.0))
            // Queue one build task at (250, 250) behind a short move so queued ghost anti-self-overlap is exercised too
            assertIs<ActionResult.Accepted>(session.move(Position(90.0, 210.0)))
            assertIs<ActionResult.Accepted>(session.build("c_turret_t1", Position(250.0, 250.0), append = true))

            val probes = listOf(
                "extractorT1" to Position(150.0, 130.0), // CLEAR on known pool
                "c_turret_t1" to Position(150.0, 130.0), // BLOCKED on known pool
                "c_turret_t1" to Position(210.0, 130.0), // BLOCKED on blockBuildings tile
                "c_turret_t1" to Position(90.0, 90.0),   // BLOCKED on live commandCenter
                "c_turret_t1" to Position(250.0, 250.0), // BLOCKED on own queued build ghost
                "c_turret_t1" to Position(270.0, 190.0), // CLEAR on open explored land
                "landFactory" to Position(710.0, 710.0), // UNEXPLORED in fog
            )
            for ((typeId, pos) in probes) {
                val clientPrev = assertNotNull(session.previewConstruction(typeId, pos))
                val corePrev = assertNotNull(
                    session.observation.previewConstruction(
                        typeId = typeId,
                        order = pos,
                        unitDefinitions = defs,
                        constructorUnitIds = session.selectedIds,
                    ),
                )
                assertEquals(clientPrev.position, corePrev.position, "Snapped position mismatch for $typeId @ $pos")
                assertEquals(clientPrev.cells, corePrev.cells, "Footprint cells mismatch for $typeId @ $pos")
                assertEquals(clientPrev.state.name, corePrev.state.name, "Preview state mismatch for $typeId @ $pos")
            }
        }
    }
}
