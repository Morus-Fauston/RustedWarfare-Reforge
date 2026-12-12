package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class SubmergedFilterAndAquaticLegHideTest {
    @Test
    fun submerged_presentation_detects_active_underwater_units_and_excludes_surfaced_or_sunk_corpses() {
        fun obs(
            id: String,
            typeId: String,
            height: Double,
            alive: Boolean = true,
            waterPose: WaterPose? = null,
            hoverPose: HoverPose? = null,
            submarine: SubmarineObservation? = null,
        ) = UnitObservation(
            unitId = id,
            ownerPlayerId = "p1",
            typeId = typeId,
            position = Position(500.0, 180.0),
            heading = 90.0,
            speed = 0.0,
            angularVelocity = 0.0,
            moveTarget = null,
            pathPoints = emptyList(),
            movementState = MovementState.IDLE,
            health = if (alive) 1000.0 else 0.0,
            maxHealth = 1000.0,
            alive = alive,
            height = height,
            waterPose = waterPose,
            hoverPose = hoverPose,
            submarine = submarine,
        )

        val submergedSub = obs(
            "sub-1", "attackSubmarine", height = -8.0,
            waterPose = WaterPose(false, 0f, false),
            submarine = SubmarineObservation(false, 0f, underwater = true, surfacePresentation = false, 0.8, 180.0),
        )
        val surfacedSub = submergedSub.copy(
            unitId = "sub-2", height = 1.0,
            submarine = SubmarineObservation(true, 0f, underwater = false, surfacePresentation = true, 0.8, 250.0),
        )
        val submergedNautilus = obs(
            "naut-sub", "nautilusSubmarine", height = -8.0,
            waterPose = WaterPose(false, 0f, false),
        )
        val surfacedNautilus = obs(
            "naut-surf", "nautilusSubmarineSurface", height = 0.1,
            hoverPose = HoverPose(Position(0.0, 0.0), 0.0),
        )
        val sinkingWreck = obs(
            "wreck", "heavyBattleship", height = -5.0, alive = false,
            waterPose = WaterPose(false, 0.1f, false),
        )

        assertTrue(WaterPresentation.isSubmerged(submergedSub))
        assertFalse(WaterPresentation.isSubmerged(surfacedSub))
        assertTrue(WaterPresentation.isSubmerged(submergedNautilus))
        assertFalse(WaterPresentation.isSubmerged(surfacedNautilus))
        assertFalse(WaterPresentation.isSubmerged(sinkingWreck), "Dead sinking corpses must not receive live submerged filter")
    }

    @Test
    fun real_sandbox_session_retains_land_nautilus_legs_and_completely_hides_surface_and_submerged_nautilus_legs() {
        val fixtures = Path.of(checkNotNull(System.getProperty("public.fixtures.dir")))
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(
            ContentLoader.loadContentPack(fixtures.resolve("nautilus-production/json/package")),
        ).value
        // 40x20 map: cols 0..19 dry land, cols 20..39 water
        val waterBlocked = BooleanArray(40 * 20) { (it % 40) < 20 }
        val landBlocked = BooleanArray(40 * 20) { (it % 40) >= 20 }
        val waterCells = BooleanArray(40 * 20) { (it % 40) >= 20 }
        val map = MapDefinition(
            widthTiles = 40,
            heightTiles = 20,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(40 * 20) { if ((it % 40) < 20) 1 else 2 },
            blocking = BlockingGrid(40, 20, landBlocked),
            waterBlockingOverride = BlockingGrid(40, 20, waterBlocked),
            hoverBlockingOverride = BlockingGrid(40, 20, BooleanArray(40 * 20)),
            overCliffWaterBlockingOverride = BlockingGrid(40, 20, BooleanArray(40 * 20)),
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = waterCells,
        )
        val scene = Scenario(
            scenarioId = "nautilus-leg-presentation",
            map = map,
            unitDefinitions = pack.units,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = listOf(
                UnitSpawn("land", "p1", "nautilusSubmarineLand", Position(200.0, 200.0), 90.0, height = 2.0),
                UnitSpawn("surf", "p1", "nautilusSubmarineSurface", Position(520.0, 200.0), 90.0, height = 0.1),
                UnitSpawn("sub", "p1", "nautilusSubmarine", Position(640.0, 200.0), 90.0, height = -8.0),
            ),
            coordinateModel = CoordinateModel("c", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("t", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(123, -1, mapOf("land" to 1L, "surf" to 2L, "sub" to 3L), 4L),
            economyContract = EconomyContract(mapOf("p1" to 5000L, "p2" to 0L)),
        )
        val resources = SandboxRenderResources.from(scene)
        SandboxSession(scene).use { session ->
            session.tick()
            val view = session.observation
            val projection = MapProjection(800.0, 400.0, MapArea(0.0, 0.0, 800.0, 400.0), fillViewport = true)
            val mechFrames = MechPresentation.project(view, projection, resources).associateBy { it.unitId }
            val waterFrames = WaterPresentation.project(view, projection).associateBy { it.unitId }

            assertEquals(6, mechFrames.getValue("land").legs.size, "Land Nautilus must project its 6 walking legs")
            assertTrue(mechFrames.getValue("land").drawShadow, "Land Nautilus must draw shadow")
            assertTrue(mechFrames.getValue("surf").legs.isEmpty(), "Surface Nautilus must hide all stretched mechanical legs")
            assertFalse(mechFrames.getValue("surf").drawShadow, "Surface Nautilus must not draw land-mech shadow")
            assertTrue(mechFrames["sub"]?.legs.orEmpty().isEmpty(), "Submerged Nautilus must have zero projected legs")
            assertTrue(waterFrames.getValue("sub").submerged, "Submerged Nautilus must carry submerged tint flag")
        }
    }
}
