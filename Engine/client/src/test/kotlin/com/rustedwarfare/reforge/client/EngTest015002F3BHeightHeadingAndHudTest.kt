package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import kotlin.io.path.createTempDirectory
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Client headless regression gate for `ENG-TEST015-002`:
 * 1. `CollisionBoxView.project` height sync (`position.y - unit.height`) for air & submerged subs + `showHeadingArrow`;
 * 2. `UnitSceneProjector.projectScene` declarative `graphics.imageOffsetY` rotation for `experiementalCarrier`;
 * 3. `combatEngineer` hover body heading tracks `unit.heading` instead of locked non-firing `weapons[0].turretHeading`;
 * 4. `UserSettings.showIdleBuilderBadge` default `false` + persistence + HUD gating + `.` hotkey independence;
 * 5. Authoritative sidebar credits per-second income `+xx/s` & compact `+xx` formatting.
 */
class EngTest015002F3BHeightHeadingAndHudTest {
    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")
    private val moveContract = MovementContract(16.0, 4.0)

    private fun loadCoreDefinitions(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units

    private fun openFlatMap(widthTiles: Int = 50, heightTiles: Int = 50, waterTiles: Boolean = false): MapDefinition {
        val clear = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles))
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(widthTiles * heightTiles),
            blocking = clear,
            waterBlockingOverride = clear,
            hoverBlockingOverride = clear,
            overCliffBlockingOverride = clear,
            overCliffWaterBlockingOverride = clear,
            waterCellsOverride = if (waterTiles) BooleanArray(widthTiles * heightTiles) { true } else null,
            nativeLiquidCellsOverride = if (waterTiles) BooleanArray(widthTiles * heightTiles) { true } else null,
        )
    }

    private fun buildScenario(
        id: String,
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        credits: Long = 2_000L,
        waterTiles: Boolean = false,
    ): Scenario = Scenario(
        scenarioId = id,
        map = openFlatMap(waterTiles = waterTiles),
        players = listOf(Player("p1", PlayerControl.LOCAL, "t1")),
        unitDefinitions = defs,
        units = spawns,
        coordinateModel = coordModel,
        timeModel = timeModel,
        movementContract = moveContract,
        combatContract = CombatContract(
            12345,
            -1,
            spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
            (spawns.size + 100).toLong(),
        ),
        economyContract = EconomyContract(initialBalances = mapOf("p1" to credits)),
    )

    @Test
    fun collisionBoxViewSyncsAirAndSubmarineHeightAndArrowSemantics() {
        val defs = loadCoreDefinitions()
        val scenario = buildScenario(
            id = "eng-test015-002-f3b-height",
            defs = defs,
            spawns = listOf(
                UnitSpawn("air1", "p1", "c_interceptor", Position(260.0, 260.0), 45.0),
                UnitSpawn("sub1", "p1", "heavySub", Position(420.0, 260.0), 90.0, initialSubmarineSurfaced = false),
                UnitSpawn("mech1", "p1", "mechGun", Position(580.0, 260.0), 0.0),
                UnitSpawn("bunkerDep1", "p1", "mechBunkerDeployed", Position(740.0, 260.0), 0.0),
            ),
            waterTiles = true,
        )
        val session = SandboxSession(scenario)
        try {
            repeat(60) { session.tick() }
            val proj = MapProjection(1000.0, 1000.0, MapArea(0.0, 0.0, 1000.0, 1000.0), fillViewport = true)
            val drawings = CollisionBoxView.project(session, proj).associateBy { it.unitId }
            val obsById = session.observation.units.associateBy { it.unitId }

            val airObs = obsById.getValue("air1")
            assertTrue(airObs.height > 5.0, "Air unit must be elevated above ground plane (height=${airObs.height})")
            val airExpected = UnitSceneProjector.displayedBodyPosition(airObs)
            val airDrawing = drawings.getValue("air1")
            assertEquals(proj.x(airExpected.x).toDouble(), airDrawing.center.x, 1e-3)
            assertEquals(proj.y(airExpected.y).toDouble(), airDrawing.center.y, 1e-3)
            assertTrue(airDrawing.showHeadingArrow)

            val subObs = obsById.getValue("sub1")
            assertTrue(subObs.height < -1.0, "Submarine must sit below water surface (height=${subObs.height})")
            val subExpected = UnitSceneProjector.displayedBodyPosition(subObs)
            val subDrawing = drawings.getValue("sub1")
            assertEquals(proj.x(subExpected.x).toDouble(), subDrawing.center.x, 1e-3)
            assertEquals(proj.y(subExpected.y).toDouble(), subDrawing.center.y, 1e-3)
            assertTrue(subDrawing.showHeadingArrow, "Capsule submarine keeps directional arrow")

            val mechDrawing = drawings.getValue("mech1")
            assertTrue(mechDrawing.showHeadingArrow, "Mobile mech keeps F3+B heading arrow")

            assertFalse("bunkerDep1" in drawings, "Immobile MovementType.NONE unit is excluded from mobile collision-box overlay")
        } finally {
            session.close()
        }
    }

    @Test
    fun carrierImageOffsetYAndCombatEngineerHeadingRotateProperly() {
        val defs = loadCoreDefinitions()
        val scenario = buildScenario(
            id = "eng-test015-002-offset-heading",
            defs = defs,
            spawns = listOf(
                UnitSpawn("carrier1", "p1", "experiementalCarrier", Position(300.0, 300.0), 90.0),
                UnitSpawn("eng1", "p1", "combatEngineer", Position(450.0, 300.0), 0.0),
                UnitSpawn("scout1", "p1", "scout", Position(450.0, 420.0), 180.0),
                UnitSpawn("mechMini1", "p1", "mechMinigun", Position(450.0, 540.0), 180.0),
                UnitSpawn("mechLight1", "p1", "mechLightning", Position(450.0, 660.0), 180.0),
            ),
        )
        val session = SandboxSession(scenario)
        try {
            session.select(Position(450.0, 300.0))
            assertEquals("eng1", session.selectedId, "Must select combatEngineer before issuing move")
            session.move(Position(680.0, 520.0))
            session.select(Position(450.0, 420.0))
            assertEquals("scout1", session.selectedId, "Must select scout before issuing move")
            session.move(Position(820.0, 420.0))
            session.select(Position(450.0, 540.0))
            assertEquals("mechMini1", session.selectedId, "Must select mechMinigun before issuing move")
            session.move(Position(820.0, 540.0))
            session.select(Position(450.0, 660.0))
            assertEquals("mechLight1", session.selectedId, "Must select mechLightning before issuing move")
            session.move(Position(820.0, 660.0))
            repeat(120) { session.tick() }

            val proj = MapProjection(1000.0, 1000.0, MapArea(0.0, 0.0, 1000.0, 1000.0), fillViewport = true)
            val scene = UnitSceneProjector.projectScene(session.observation, session.renderResources, proj)
            val projectedById = scene.allUnits.associateBy { it.unit.unitId }

            // Carrier at heading 90° (pointing East): imageOffsetY = -8.0, imageScale = 1.1 -> worldOffset = -8.8 -> shifted West
            val pCarrier = projectedById.getValue("carrier1")
            val cObs = pCarrier.unit
            val rad = Math.toRadians(cObs.heading)
            val expectedX = proj.x(cObs.position.x) + (sin(rad) * (-8.0 * 1.1) * proj.scale).toFloat()
            val expectedY = proj.y(cObs.position.y - UnitSceneProjector.displayedVerticalShift(cObs)) +
                (cos(rad) * (-8.0 * 1.1) * proj.scale).toFloat()
            assertEquals(expectedX, pCarrier.bodyX, 1e-2f, "Carrier sprite X must apply rotated imageOffsetY")
            assertEquals(expectedY, pCarrier.bodyY, 1e-2f, "Carrier sprite Y must apply rotated imageOffsetY")

            // CombatEngineer must rotate body sprite with unit.heading rather than staying locked at 0°
            val pEng = projectedById.getValue("eng1")
            assertTrue(pEng.definition.hoverBodyUsesUnitHeading, "combatEngineer must use unit.heading for hover body")
            assertTrue(kotlin.math.abs(pEng.unit.heading) > 20.0, "combatEngineer must turn toward movement target")
            assertEquals(-pEng.unit.heading.toFloat(), pEng.bodyRotation, 1e-2f, "combatEngineer sprite rotation must follow unit.heading")

            // Scout, mechMinigun, and mechLightning must rotate bodyRotation toward East (~-90°) rather than staying frozen at -180°
            for (unitId in listOf("scout1", "mechMini1", "mechLight1")) {
                val p = projectedById.getValue(unitId)
                val bodyHeading = ((-p.bodyRotation.toDouble() % 360.0) + 360.0) % 360.0
                val diffEast = kotlin.math.abs(((90.0 - bodyHeading + 540.0) % 360.0) - 180.0)
                assertTrue(
                    diffEast < 25.0,
                    "$unitId projected bodyRotation must point East (~90°, actual bodyHeading=$bodyHeading, raw=${p.bodyRotation})",
                )
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun idleBuilderBadgeDefaultsOffPersistsAndSidebarProjectsLiveIncomePerSecond() {
        val tmp = createTempDirectory("eng-test015-002-settings")
        try {
            val file = tmp.resolve("settings.json")
            val store = UserSettingsStore(file)
            assertFalse(store.effective.showIdleBuilderBadge, "showIdleBuilderBadge must default to false")

            store.update { it.copy(showIdleBuilderBadge = true) }
            val reloaded = UserSettingsStore(file)
            assertTrue(reloaded.effective.showIdleBuilderBadge, "showIdleBuilderBadge=true must persist across reload")

            val defs = loadCoreDefinitions()
            val scenario = buildScenario(
                id = "eng-test015-002-hud",
                defs = defs,
                spawns = listOf(
                    UnitSpawn("hq", "p1", "commandCenter", Position(200.0, 200.0), 0.0),
                    UnitSpawn("fab1", "p1", "fabricatorT1", Position(280.0, 200.0), 0.0),
                    UnitSpawn("b1", "p1", "builder", Position(340.0, 200.0), 0.0),
                ),
                credits = 1450L,
            )
            val session = SandboxSession(scenario)
            try {
                val snapOff = HudSidebarProjection.project(
                    session = session,
                    menuOpen = false,
                    simPaused = false,
                    activeRate = OfflineRate.NORMAL,
                    language = UiLanguage.ZH,
                    showIdleBuilderBadge = false,
                )
                assertEquals(1, snapOff.idleBuilderCount)
                assertFalse(snapOff.showIdleBuilderBadge)
                assertNotNull(session.selectNextIdleBuilder(), "`.` hotkey idle builder jump must remain available")

                val snapOn = HudSidebarProjection.project(
                    session = session,
                    menuOpen = false,
                    simPaused = false,
                    activeRate = OfflineRate.NORMAL,
                    language = UiLanguage.ZH,
                    showIdleBuilderBadge = true,
                )
                assertTrue(snapOn.showIdleBuilderBadge)

                val expectedIncome = defs.getValue("commandCenter").passiveIncomePerSecond +
                    defs.getValue("fabricatorT1").passiveIncomePerSecond
                assertEquals(expectedIncome, assertNotNull(snapOff.incomePerSecond), 1e-4)
                assertEquals(HudSidebarProjection.formatIncomePerSecond(expectedIncome), snapOff.incomeText)
                assertEquals("+0/s", HudSidebarProjection.formatIncomePerSecond(0.0))
                assertEquals("+24", HudSidebarProjection.formatIncomePerSecond(24.2, compact = true))
                assertEquals("-5/s", HudSidebarProjection.formatIncomePerSecond(-5.1))
            } finally {
                session.close()
            }
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }
}
