package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

class EngP018005ClientCommandQueueTest {

    @Test
    fun `SandboxSession exposes capability flags and dispatches Shift append AttackMove Guard and Move orders`() {
        val publicFixtures = System.getProperty("public.fixtures.dir")?.let { Path.of(it) }
            ?: listOf(
                Paths.get("../../SimulationTest/public/inputs"),
                Paths.get("../SimulationTest/public/inputs"),
                Paths.get("SimulationTest/public/inputs"),
            ).first { Files.isDirectory(it) }
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(
            ContentLoader.loadContentPack(publicFixtures.resolve("phase-seven-sandbox/json/package")),
        ).value
        val p001Root = System.getProperty("p001.inputs.dir")?.let { Path.of(it) }
            ?: publicFixtures.resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        val spawns = listOf(
            UnitSpawn("b1", "p1", "builder", Position(120.0, 160.0), 0.0),
            UnitSpawn("t1", "p1", "c_tank", Position(200.0, 160.0), 0.0),
            UnitSpawn("e1", "p2", "c_tank", Position(480.0, 220.0), 180.0),
        )
        val scene = base.copy(
            unitDefinitions = pack.units,
            players = listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.LOCAL, "B")),
            units = spawns,
            combatContract = CombatContract(12345, -1, spawns.mapIndexed { i, u -> u.unitId to (i + 8L) }.toMap(), 15L),
            economyContract = EconomyContract(mapOf("p1" to 10_000L, "p2" to 10_000L)),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(pack.units),
        )

        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            // Pure unarmed builder: canGuard = true, canPatrol = true, canAttackMove = false
            session.select(Position(120.0, 160.0))
            assertEquals(setOf("b1"), session.selectedIds)
            assertFalse(session.canAttackMove)
            assertTrue(session.canGuard)
            assertTrue(session.canPatrol)

            // Add armed tank -> mixed selection capability union enables canAttackMove!
            session.select(Position(200.0, 160.0), SelectionMode.ADD)
            assertEquals(setOf("b1", "t1"), session.selectedIds)
            assertTrue(session.canAttackMove)
            assertTrue(session.canGuard)

            // Select tank and chain Move -> Shift+AttackMove -> Shift+Guard(b1) -> Shift+Attack(e1) via command()
            session.select(Position(200.0, 160.0))
            assertIs<ActionResult.Accepted>(assertNotNull(session.move(Position(260.0, 160.0), cohortEscort = true, append = false)))
            assertIs<ActionResult.Accepted>(assertNotNull(session.attackMove(Position(340.0, 160.0), append = true, cohortEscort = true)))
            assertIs<ActionResult.Accepted>(assertNotNull(session.guard(targetUnitId = "b1", append = true)))
            assertIs<ActionResult.Accepted>(assertNotNull(session.command(Position(480.0, 220.0), append = true)))

            val tankTasks = session.observation.units.single { it.unitId == "t1" }.tasks
            assertEquals(
                listOf(UnitTaskKind.MOVE, UnitTaskKind.ATTACK_MOVE, UnitTaskKind.GUARD, UnitTaskKind.ATTACK),
                tankTasks.map { it.kind },
            )
        }
    }
}
