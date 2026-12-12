package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class DefensePanelInputTest {
    @Test fun u_cannot_choose_a_defense_branch_or_upgrade_an_enemy_economic_building() {
        val root = System.getProperty("public.fixtures.dir")?.let { Path.of(it).resolve("maintenance-defense/construction") }
            ?: generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .first { Files.isRegularFile(it.resolve("AGENTS.md")) }.resolve(
                    ".scratch/开发票据/引擎重写/P006-建造经济与原版操作/evidence/ENG-P006-007/20261029-implementation-01/defense-input")
        val base = ControlledScenario.load(root)
        for ((type, owner) in listOf("c_turret_t1" to "p1", "fabricatorT1" to "p2")) {
            val scene = base.copy(units = listOf(UnitSpawn("subject", owner, type, Position(120.0, 170.0), 0.0)),
                combatContract = CombatContract(1, -1, mapOf("subject" to 1L), 2L))
            SandboxSession(scene).use { session ->
                session.select(Position(120.0, 170.0))
                if (owner == "p1") assertEquals(2, session.actionMenu.upgrades.size)
                val before = session.observation.credits
                val input = SandboxInput({ session }, { null }, { _, _ -> null }, { true }, { false }, { false })
                assertFalse(input.keyDown(Input.Keys.U))
                assertEquals(before, session.observation.credits)
                assertTrue(session.observation.upgradeQueues.all { it.items.isEmpty() })
            }
        }
    }

    @Test fun both_defense_choices_have_their_observed_names_and_an_ordinary_card_press_opens_only_the_chosen_mode() {
        val root = (System.getProperty("public.fixtures.dir")?.let { Path.of(it).resolve("maintenance-defense/construction") } ?: generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("AGENTS.md")) }.resolve(
                ".scratch/开发票据/引擎重写/P006-建造经济与原版操作/evidence/ENG-P006-007/20261029-implementation-01/defense-input"))
        val scene = ControlledScenario.load(root).copy(
            units = listOf(UnitSpawn("worker", "p1", "builder", Position(120.0, 170.0), 90.0)),
            combatContract = CombatContract(1, -1, mapOf("worker" to 1L), 2L))
        SandboxSession(scene).use { session ->
            session.select(Position(120.0, 170.0))
            val choices = session.constructionActions.filter { it.typeId in setOf("c_turret_t1", "laserDefence") }
            assertEquals(listOf("Turret", "Laser Shield"), choices.map { it.title })
            assertEquals(listOf(500L, 1200L), choices.map { it.price })
            val projection = MapProjection(600.0, 400.0)
            val input = SandboxInput({ session }, { projection }, { x, y -> Position(x.toDouble(), y.toDouble()) },
                { true }, { false }, { false })
            val hud = HeadlessHudActionHarness({ session }, { input })
            for (choice in choices) {
                val actionId = "choose-construction:${choice.typeId}"
                hud.fireKey(actionId, InputEvent.Type.touchDown)
                assertNull(input.constructionTypeId, "Press alone must not choose a site mode")
                hud.fireKey(actionId, InputEvent.Type.touchUp)
                assertEquals(choice.typeId, input.constructionTypeId)
                assertEquals(1750.0, session.observation.credits, "Choosing a card must not create or pay for a building")
                assertTrue(session.observation.units.single().tasks.isEmpty())
                assertTrue(input.keyDown(Input.Keys.ESCAPE))
                assertNull(input.constructionTypeId)
                assertEquals(setOf("worker"), session.selectedIds)
            }
        }
    }
}
