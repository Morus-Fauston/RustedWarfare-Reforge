package com.rustedwarfare.reforge.testing

import kotlin.test.*

class PublicScenariosTest {
    @Test fun scenarios() = measureScenarioWrites {
        val all = System.getProperty("scenario.allFormats", "false").toBooleanStrict()
        val suite = System.getProperty("scenario.suite", "all")
        val tier = System.getProperty("scenario.tier", "short")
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
            (tier == "all" || it.tier == tier) && (suite == "all" || it.suite == suite) &&
                (backend == "all" || it.backend == backend) && (ids.isEmpty() || it.id in ids)
        }
        if (ids.isNotEmpty()) assertEquals(ids.sorted(), selected.map { it.id }.sorted())
        val shard = selected.filterIndexed { index, _ -> index % parts == part }
        assertTrue(shard.isNotEmpty())
        val failed = mutableListOf<String>()
        for (case in shard) {
            val started = System.nanoTime()
            val result = case.execute()
            val duration = (System.nanoTime() - started) / 1_000_000
            println(listOf("SCENARIO", case.suite, case.tier, case.backend, case.id, sha256(case.scenario),
                sha256(case.contract), result.passed, result.digest, result.observations, duration, "recompare" in case.data).joinToString(" "))
            if (!result.passed) failed.add("${case.id} ${result.issue}")
        }
        assertTrue(failed.isEmpty(), failed.joinToString("\n"))
    }
}
