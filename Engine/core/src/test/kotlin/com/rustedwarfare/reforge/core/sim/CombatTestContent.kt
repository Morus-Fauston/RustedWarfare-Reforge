package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import java.nio.file.Path
import kotlin.test.assertIs

/** Actual frozen content through public loaders; scenario variations are explicit trusted-host inputs. */
internal object CombatTestContent {
    private fun root(): Path = System.getProperty("public.fixtures.dir")?.let { Path.of(it).resolve("production-combat/combat") }
        ?: generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { java.nio.file.Files.isRegularFile(it.resolve("AGENTS.md")) }.resolve(
        "SimulationTest/public/inputs/production-combat/combat")

    fun scenario(mapName: String = "p001-controlled.tmx", sight: Int = 15, rules: KnowledgeRules? = null): Scenario {
        val original = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadLegacyUnit("combat", root().resolve("units/tank.ini"))).value
        val tank = UnitDefinition(original.id, original.className, original.radius, original.displayRadius,
            original.totalFrames, original.imagePath, original.imageScale, original.movement,
            original.retainedUnconsumed, sight, original.combat)
        val map = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(root().resolve("maps/$mapName"))).value
        return Scenario("p005-combat", map, mapOf("c_tank" to tank),
            listOf(Player("p1", PlayerControl.LOCAL, "one"), Player("p2", PlayerControl.NONE, "two")),
            listOf(UnitSpawn("a", "p1", "c_tank", Position(110.0, 210.0), 90.0),
                UnitSpawn("b", "p2", "c_tank", Position(510.0, 210.0), 270.0)),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"), MovementContract(16.0, 4.0), rules,
            CombatContract(12345, -1, mapOf("a" to 8L, "b" to 9L), 11L))
    }
}
