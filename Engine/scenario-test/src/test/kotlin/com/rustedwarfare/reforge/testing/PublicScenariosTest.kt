package com.rustedwarfare.reforge.testing

import java.net.URI
import kotlin.test.*
import org.junit.jupiter.api.*

class PublicScenariosTest {
    private var witness: WriteWitness? = null

    @AfterEach fun verifyWrites() { witness?.close() }

    @TestFactory fun shortCases() = scenarios("short")

    @TestFactory
    @Tag("long-scenario")
    fun longCases() = scenarios("long")

    private fun scenarios(tier: String): List<DynamicTest> {
        val all = System.getProperty("scenario.allFormats", "false").toBooleanStrict()
        val suite = System.getProperty("scenario.suite", "all")
        val backend = System.getProperty("scenario.backend", "all")
        val ids = System.getProperty("scenario.cases", "").split(',').filter(String::isNotEmpty)
        val parts = System.getProperty("scenario.shards", "1").toInt()
        val part = System.getProperty("scenario.shard", "0").toInt()
        require(parts > 0 && part in 0 until parts)
        val cases = ScenarioMatrix.cases(all)
        val counts = listOf("short", "long").flatMap { category ->
            listOf("core", "session").map { driver -> cases.count { it.tier == category && it.backend == driver } }
        }
        assertEquals(if (all) listOf(112, 101, 22, 11) else listOf(48, 45, 12, 5), counts)
        assertEquals(4, cases.count { "recompare" in it.data })
        val selected = cases.filter {
            it.tier == tier && (suite == "all" || it.suite == suite) &&
                (backend == "all" || it.backend == backend) && (ids.isEmpty() || it.id in ids)
        }
        if (ids.isNotEmpty()) assertEquals(ids.sorted(), selected.map { it.id }.sorted())
        val shard = selected.filterIndexed { index, _ -> index % parts == part }
        assertTrue(shard.isNotEmpty())
        if (java.lang.Boolean.getBoolean("scenario.measureWrites")) witness = WriteWitness()
        return shard.map { case ->
            DynamicTest.dynamicTest(case.id, URI.create("case:" + case.id)) { runCase(case) }
        }
    }

    private fun runCase(case: ScenarioCase) {
        val started = System.nanoTime()
        val result = case.execute()
        val duration = (System.nanoTime() - started) / 1_000_000
        println(listOf("SCENARIO", case.suite, case.tier, case.backend, case.id, sha256(case.scenario),
            sha256(case.contract), result.passed, result.digest, result.observations, duration, "recompare" in case.data).joinToString(" "))
        assertTrue(result.passed, "${case.id} ${result.issue}")
    }
}
