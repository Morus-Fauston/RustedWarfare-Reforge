package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class CustomRosterTest {
    @TempDir lateinit var dir: Path

    private val names = mapOf(
        "c_tank" to "runner", "heavyTank" to "sentinel", "c_artillery" to "lobber",
        "heavyBattleship" to "leviathan", "hoverTank" to "skimmer",
        "builder" to "mechanic", "landFactory" to "foundry",
    )

    private fun load(): Map<String, UnitDefinition> {
        val source = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.root
        Files.walk(source).use { paths ->
            paths.forEach { p ->
                val to = dir.resolve(source.relativize(p).toString())
                if (Files.isDirectory(p)) {
                    Files.createDirectories(to)
                } else if (p.parent.fileName.toString() == "units" && p.toString().endsWith(".json")) {
                    var text = Files.readString(p)
                    for ((from, name) in names) {
                        text = text.replace(Regex("(?<=[\", ])$from(?=[\", ])"), name)
                    }
                    if (p.fileName.toString() == "heavyBattleship.json") {
                        text = text.replace("\"collisionLength\": 102", "\"collisionLength\": 164")
                    }
                    Files.writeString(to, text)
                } else Files.copy(p, to)
            }
        }
        val manifest = dir.resolve("pack.json")
        Files.writeString(manifest, Files.readString(manifest).replace("reforge:core", "custom:coast"))
        val result = ContentLoader.loadContentPack(manifest)
        return assertIs<ContentResult.Success<LoadedContentPack>>(result, result.toString()).value.units
    }

    @Test
    fun changedNamesAndUnusualHullsStillAllowProductionAssemblyAndRerouting() {
        val defs = load()
        assertTrue(names.keys.none(defs::containsKey))
        val ship = defs.getValue("leviathan")
        assertEquals(164.0, assertIs<MovementCollisionShape.Rectangle>(ship.movementCollision).length)
        assertTrue(assertNotNull(ship.combat).weaponAssembly.slots.size > 1)
        fun adapt(input: Scenario) = input.copy(
            unitDefinitions = defs,
            maintenanceContract = MaintenanceContract(input.maintenanceContract!!.basePrices.mapKeys { (id, _) -> names[id] ?: id }),
            units = input.units.map { it.copy(typeId = names[it.typeId] ?: it.typeId) },
        )
        val water = (12..67).flatMap { x -> (32..51).map { y -> x to y } }.toSet()
        val variants = listOf(
            UnitSpawn("ship", "p1", "leviathan", Position(560.0, 810.0), 0.0),
            UnitSpawn("s1", "p1", "skimmer", Position(510.0, 410.0), 0.0),
            UnitSpawn("shop", "p1", "foundry", Position(430.0, 220.0), 0.0),
        )
        val scene = adapt(TacticalBattle.scenario(80, 64, listOf(9 to 12, 72 to 18), variants, water))
        val sim = TacticalBattle.open(scene)
        try {
            val ai = BasicSkirmishAiController(BasicAiProfile.HARD)
            sim.registerAiController(sim.world, "p1", object : AiController by ai {
                override fun onMatchStart(context: AiMatchContext) {
                    ai.onMatchStart(context)
                    val roster = AiRosterIndex.build(context)
                    val combat = roster.combatUnits.associateBy { it.unitId }
                    assertEquals(AiCombatDomain.NAVAL, combat.getValue("leviathan").domain)
                    assertEquals(AiCombatDomain.AMPHIBIOUS, combat.getValue("skimmer").domain)
                    assertTrue("foundry" in combat.getValue("runner").producerIds)
                    assertFalse("mechanic" in combat)
                    assertTrue(roster.builders.any { it.unitId == "mechanic" })
                }
            })
            sim.registerAiController(sim.world, "p2", NoOpAiController)
            val active = mutableSetOf<String>()
            for (step in 0L until 960L) {
                val frame = sim.advance(Step(step, 1.0, "sim-tick"))
                for (u in frame.units) if (u.tasks.isNotEmpty()) active.add(u.typeId)
            }
            assertTrue("leviathan" in active && "skimmer" in active, "$active")
        } finally {
            sim.close()
        }
        AiSquadMissionTest().bridge(::adapt, "sentinel", "lobber")
        OffensiveRouteTest().reroute(::adapt)
    }
}
