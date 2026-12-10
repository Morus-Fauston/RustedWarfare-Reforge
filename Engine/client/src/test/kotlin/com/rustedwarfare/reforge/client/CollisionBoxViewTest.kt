package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.DEFAULT_HARD_CORE_SCALE
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.WEAK_SOFT_BREATHING_SCALE
import com.rustedwarfare.reforge.core.content.UnitDefinition
import java.nio.file.Path
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class CollisionBoxViewTest {
    @Test fun buffer_disappears_when_a_helicopter_leaves_its_contact_layer() {
        val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        val root = fixtures.resolve("helicopter-production/json")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root.resolve("package"))).value
        val scenario = contentPackScenario(root, ContentPackChoice(pack, "helicopter"))
        SandboxSession(scenario).use { session ->
            val projection = MapProjection(600.0, 400.0)
            val starting = CollisionBoxView.project(session, projection).single { it.unitId == "a" }
            assertEquals(starting.bound * WEAK_SOFT_BREATHING_SCALE, assertNotNull(starting.bufferRadius), .001)
            assertEquals(starting.bound * DEFAULT_HARD_CORE_SCALE, assertNotNull(starting.hardCoreRadius), .001)
            repeat(100) { session.tick() }
            assertTrue(session.observation.units.single { it.unitId == "a" }.height >= 4.0)
            val flying = CollisionBoxView.project(session, projection).single { it.unitId == "a" }
            assertEquals(starting.bound, flying.bound)
            assertNull(flying.bufferRadius)
            assertNull(flying.hardCoreRadius)
            assertTrue(flying.bufferCorners.isEmpty())
            assertTrue(flying.hardCoreCorners.isEmpty())
        }
    }

    @Test fun rectangle_uses_the_authorized_pose_and_remaining_route() {
        val base = NavalSandboxScene.load("json").scenario
        val pack = ContentLoader.loadContentPack(Path.of("../../SimulationTest/public/inputs/phase-seven-single-ship/json/package"))
        val hull = assertIs<ContentResult.Success<LoadedContentPack>>(pack).value.units.getValue("heavyBattleship")
        val input = base.copy(unitDefinitions = base.unitDefinitions + ("heavyBattleship" to hull),
            units = listOf(UnitSpawn("ship", "p1", "heavyBattleship", Position(500.0, 300.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("ship" to 1L), 2L))
        SandboxSession(input).use { session ->
            val projection = MapProjection(800.0, 600.0, MapArea(0.0, 0.0, 800.0, 600.0))
            val first = CollisionBoxView.project(session, projection).single()
            assertEquals(Position(500.0, 300.0), first.center)
            assertEquals(102.0, first.corners.maxOf { it.x } - first.corners.minOf { it.x }, .001)
            assertEquals(20.0, first.corners.maxOf { it.y } - first.corners.minOf { it.y }, .001)
            val breathingExtra = 10.0 * (WEAK_SOFT_BREATHING_SCALE - 1.0)
            assertEquals(102.0 + 2.0 * breathingExtra, first.bufferCorners.maxOf { it.x } - first.bufferCorners.minOf { it.x }, .001)
            assertEquals(20.0 + 2.0 * breathingExtra, first.bufferCorners.maxOf { it.y } - first.bufferCorners.minOf { it.y }, .001)
            assertEquals(hull.hardCoreCollision.boundingRadius, assertNotNull(first.hardCoreRadius), .001)
            if (hull.hardCoreCollision is com.rustedwarfare.reforge.core.content.MovementCollisionShape.Capsule) {
                assertEquals(102.0 * DEFAULT_HARD_CORE_SCALE, first.hardCoreCorners.maxOf { it.x } - first.hardCoreCorners.minOf { it.x }, .001)
                assertEquals(20.0 * DEFAULT_HARD_CORE_SCALE, first.hardCoreCorners.maxOf { it.y } - first.hardCoreCorners.minOf { it.y }, .001)
            }
            assertEquals(51.0, first.bound, .001)
            assertTrue(first.headingTip.x > first.center.x)
            assertEquals(first.center.y, first.headingTip.y, .001)
            assertTrue(first.route.isEmpty())
            session.select(Position(500.0, 300.0))
            val firstGoal = Position(650.0, 300.0)
            assertIs<ActionResult.Accepted>(session.move(firstGoal))
            session.tick()
            val moving = CollisionBoxView.project(session, projection).single()
            assertEquals(firstGoal.let { Position(it.x, 600.0 - it.y) }, moving.target)
            assertTrue(moving.route.isNotEmpty())
            val secondGoal = Position(650.0, 340.0)
            assertIs<ActionResult.Accepted>(session.move(secondGoal))
            session.tick()
            projection.zoomAt(400.0, 300.0, -1.0)
            projection.panBy(-42.0, 35.0)
            val current = session.observation.units.single()
            val next = CollisionBoxView.project(session, projection).single()
            assertEquals(Position(projection.x(current.position.x).toDouble(), projection.y(current.position.y).toDouble()), next.center)
            assertEquals(Position(projection.x(secondGoal.x).toDouble(), projection.y(secondGoal.y).toDouble()), next.target)
            assertEquals(current.pathPoints.map { Position(projection.x(it.x).toDouble(), projection.y(it.y).toDouble()) }, next.route)
            assertEquals(51.0 * projection.scale, next.bound, .001)
            assertEquals((51.0 + breathingExtra) * projection.scale,
                assertNotNull(next.bufferRadius), .001)
            assertEquals(hull.hardCoreCollision.boundingRadius * projection.scale,
                assertNotNull(next.hardCoreRadius), .001)
        }
    }

    @Test fun live_session_projects_velocity_guidance_and_two_second_stall_highlight() {
        val base = NavalSandboxScene.load("json").scenario
        val pack = ContentLoader.loadContentPack(Path.of("../../SimulationTest/public/inputs/phase-seven-single-ship/json/package"))
        val hull = assertIs<ContentResult.Success<LoadedContentPack>>(pack).value.units.getValue("heavyBattleship")
        val blockerHull = UnitDefinition(
            id = "heavyBattleshipBlocker",
            className = hull.className,
            radius = hull.radius,
            displayRadius = hull.displayRadius,
            totalFrames = hull.totalFrames,
            imagePath = hull.imagePath,
            imageScale = hull.imageScale,
            movement = hull.movement.copy(strictExteriorWall = true),
            retainedUnconsumed = hull.retainedUnconsumed,
            fogOfWarSightRange = hull.fogOfWarSightRange,
            movementCollision = hull.movementCollision,
            mass = 1_000_000.0,
        )
        val start = Position(500.0, 300.0)
        // Pin "ship" inside a four-sided high-mass allied box so ADR-018 entity pushing cannot clear the cage
        // while the static water route remains open and "ship" stays stalled < threshold over 120+ steps.
        val input = base.copy(
            unitDefinitions = base.unitDefinitions + ("heavyBattleship" to hull) + ("heavyBattleshipBlocker" to blockerHull),
            players = listOf(
                com.rustedwarfare.reforge.core.sim.Player("p1", com.rustedwarfare.reforge.core.sim.PlayerControl.LOCAL, "allies"),
                com.rustedwarfare.reforge.core.sim.Player("p2", com.rustedwarfare.reforge.core.sim.PlayerControl.NONE, "allies"),
            ),
            units = listOf(
                UnitSpawn("ship", "p1", "heavyBattleship", start, 90.0),
                UnitSpawn("bNorth", "p2", "heavyBattleshipBlocker", Position(500.0, 276.0), 90.0),
                UnitSpawn("bSouth", "p2", "heavyBattleshipBlocker", Position(500.0, 324.0), 90.0),
                UnitSpawn("bFront1", "p2", "heavyBattleshipBlocker", Position(565.0, 300.0), 0.0),
                UnitSpawn("bBack1", "p2", "heavyBattleshipBlocker", Position(435.0, 300.0), 0.0),
            ),
            combatContract = CombatContract(
                12345, -1,
                mapOf("ship" to 1L, "bNorth" to 2L, "bSouth" to 3L, "bFront1" to 4L, "bBack1" to 5L),
                6L,
            ),
        )
        SandboxSession(input).use { session ->
            val projection = MapProjection(800.0, 600.0, MapArea(0.0, 0.0, 800.0, 600.0))
            session.select(start)
            assertIs<ActionResult.Accepted>(session.move(Position(740.0, 300.0)))
            repeat(5) { session.tick() }
            val early = CollisionBoxView.project(session, projection).single { it.unitId == "ship" }
            assertNotNull(early.guidanceTip)
            assertEquals(false, early.stalledHighlight)

            repeat(120) { session.tick() }
            val afterTwoSeconds = CollisionBoxView.project(session, projection).single { it.unitId == "ship" }
            assertTrue(afterTwoSeconds.stalledHighlight, "Pinned ship with active move order must highlight red after 120 steps")
            for (blockerId in listOf("bNorth", "bSouth", "bFront1", "bBack1")) {
                val blockerView = CollisionBoxView.project(session, projection).single { it.unitId == blockerId }
                assertEquals(false, blockerView.stalledHighlight, "Uncommanded blocker $blockerId must not highlight red")
            }
        }
    }

    @Test fun plan_units_enforces_three_tier_f3b_wireframe_hierarchy_and_factory_exit_phasing() {
        val phasing = CollisionBoxDrawing(
            unitId = "u-phasing",
            center = Position(100.0, 100.0),
            corners = emptyList(),
            bound = 15.0,
            bufferCorners = emptyList(),
            bufferRadius = 18.75,
            headingTip = Position(100.0, 115.0),
            velocityTip = null,
            guidanceTip = null,
            route = emptyList(),
            target = null,
            stalledHighlight = false,
            showHeadingArrow = true,
            factoryExitPhasing = true,
            hardCoreCorners = emptyList(),
            hardCoreRadius = 10.5,
        )
        val solid = phasing.copy(unitId = "u-solid", factoryExitPhasing = false)

        // Default F3+B (unselected, showDetails=false): 100% hull + inner rigid core ON; 125% breathing zone OFF; phasing suppresses rigid core.
        val defaultPlans = CollisionBoxView.planUnits(
            drawings = listOf(phasing, solid),
            selectedIds = emptySet(),
            showBoxes = true,
            showRoutes = false,
            showDetails = false,
        )
        assertEquals(2, defaultPlans.size)
        assertTrue(defaultPlans[0].factoryExitPhasing, "Phasing newborn must carry factoryExitPhasing=true into F3+B plan")
        assertEquals(false, defaultPlans[0].drawHardCore, "Phasing newborn keeps clean #47E6FF dashed hull without rigid-core clutter")
        assertEquals(false, defaultPlans[0].drawBreathingZone, "Unselected unit must not draw 125% breathing ring by default")
        assertEquals(false, defaultPlans[1].factoryExitPhasing, "Solid unit must carry factoryExitPhasing=false")
        assertTrue(defaultPlans[1].drawHardHullAndArrow, "Default F3+B must draw 100% strong-soft outline")
        assertTrue(defaultPlans[1].drawHardCore, "Default F3+B must draw inner rigid-core fine solid line")
        assertEquals(false, defaultPlans[1].drawBreathingZone, "Default unselected F3+B must suppress 125% breathing dashed ring")

        // Selected unit: enables 125% breathing dashed ring only for selected unit.
        val selectedPlans = CollisionBoxView.planUnits(
            drawings = listOf(phasing, solid),
            selectedIds = setOf("u-solid"),
            showBoxes = true,
            showRoutes = false,
            showDetails = false,
        )
        assertEquals(false, selectedPlans[0].drawBreathingZone)
        assertTrue(selectedPlans[1].drawBreathingZone, "Selected unit must enable 125% weak-soft breathing dashed ring")
        assertTrue(selectedPlans[1].drawHardCore)

        // F3+D (showDetails=true): enables 125% breathing dashed ring for all units with contact layers.
        val detailPlans = CollisionBoxView.planUnits(
            drawings = listOf(phasing, solid),
            selectedIds = emptySet(),
            showBoxes = true,
            showRoutes = false,
            showDetails = true,
        )
        assertTrue(detailPlans[0].drawBreathingZone)
        assertTrue(detailPlans[1].drawBreathingZone)

        // strictExteriorWall == true makes hardCore coincident with 100% hull -> suppress redundant inner stroke in planUnits.
        val strictWall = solid.copy(unitId = "u-strict", hardCoreRadius = solid.bound)
        val strictPlans = CollisionBoxView.planUnits(
            drawings = listOf(strictWall),
            selectedIds = emptySet(),
            showBoxes = true,
            showRoutes = false,
            showDetails = false,
        )
        assertEquals(false, strictPlans.single().drawHardCore, "Coincident strictExteriorWall rigid core must be suppressed in planUnits")
    }
}
