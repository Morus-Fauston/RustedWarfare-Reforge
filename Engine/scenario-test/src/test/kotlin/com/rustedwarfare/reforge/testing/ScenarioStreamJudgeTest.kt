package com.rustedwarfare.reforge.testing

import java.nio.file.Files
import kotlin.test.*
import kotlinx.serialization.json.*

class ScenarioStreamJudgeTest {
    @Test fun threeRoutes() {
        val ids = setOf("select-move-stop", "named-weapons-json-short", "resource-images-amber-first")
        val sample = ScenarioMatrix.cases(false).filter { it.id in ids }
        assertEquals(ids, sample.map { it.id }.toSet())
        sample.forEach {
            val verdict = it.execute()
            assertTrue(verdict.passed, verdict.toString())
            assertTrue(verdict.observations > 0)
            if (it.id.startsWith("resource-")) assertTrue(verdict.resourcesChecked)
        }
    }

    @Test fun firstDifference() {
        val dir = Files.createTempDirectory("difference")
        val judge = ScenarioStreamJudge(dir)
        for (step in 0..15) {
            judge.accept(record("observation", "tick" to n(step))) {
                if (step == 8) error("expected 8, got 9")
            }
            judge.accept(record("event", "tick" to n(step))) {}
        }
        val result = judge.finish { error("late damage") }
        assertFalse(result.passed)
        val window = readObject(dir.resolve("difference.json"))
        assertEquals(17L, window.integer("line"))
        assertEquals((3..9).flatMap { listOf(it.toLong(), it.toLong()) },
            window.arrayAt("context").map { it.jsonObject.integer("tick") })
        assertTrue("late damage" in window.text("integrity"))
    }
}
