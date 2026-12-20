package com.rustedwarfare.reforge.core.sim

import java.nio.file.Path
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import kotlin.test.*

class SceneSeparationTest {
    @Test fun playableEntriesContainNoSequenceJudgeOrGateLines() {
        val fields = ScenarioCatalogEntry::class.java.declaredFields.map { it.name }
        assertTrue(fields.intersect(setOf("assertOutcome", "gates")).isEmpty(), fields.toString())
        assertFalse(ScenarioCatalog::class.java.declaredFields.any { it.name == "rawPackByDerived" })
    }

    @Test fun missingJudgeIsAnError() {
        val error = assertFailsWith<IllegalStateException> { SceneChecks.required("missing-judge") }
        assertTrue("missing-judge" in error.message.orEmpty())
        for (entry in ScenarioCatalog.devBenchmarkEntries().filterNot { it.family == "exhibition-gallery" }) {
            SceneChecks.required(entry.id)
        }
    }

    @Test fun playableAndBatchMembershipAndConstruction() {
        val base = Path.of("..", "..", "SimulationTest/public/inputs/phase-seven-sandbox/json/package")
        val pack = ContentLoader.loadContentPack(base)
        check(pack is ContentResult.Success)
        val derived = ScenarioCatalog.deriveBenchmarkDefinitions(pack.value.units)
        val batch = ScenarioCatalog.devBenchmarkEntries()
        assertEquals(batch.map { it.id }, ScenarioCatalog.allIds())
        val mass = ScenarioCatalog.massBenchmarkEntries()
        assertEquals((batch + mass).map { it.id } + "cross-sea-3v3", ScenarioCatalog.launchIds())
        assertEquals(2, mass.size)
        val detached = derived.toMap()
        assertSame(detached, ScenarioCatalog.authenticPackDefinitions(detached))
        assertEquals(pack.value.units, ScenarioCatalog.authenticPackDefinitions(derived))
        assertTrue(mass.none { it.id in ScenarioCatalog.allIds() })
        for (entry in batch + mass) {
            assertSame(entry, ScenarioCatalog.byId(entry.id))
            val scene = entry.buildScenario(derived)
            val definitions = scene.unitDefinitions.toSortedMap().map { (id, def) ->
                listOf(id, def.className, def.radius, def.displayRadius, def.mass, def.movement.type,
                    def.movement.moveSpeed, def.movement.maxTurnSpeed, def.fogOfWarSightRange, def.combat?.maxHp)
            }
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(definitions.toString().toByteArray())
            val hash = digest.joinToString("") { "%02x".format(it) }
            println("SCENE " + listOf(entry.id, entry.seed, entry.defaultSteps, scene.units.size,
                ScenarioCatalog.mapHash(scene.map), hash).joinToString(" "))
        }
    }
}
