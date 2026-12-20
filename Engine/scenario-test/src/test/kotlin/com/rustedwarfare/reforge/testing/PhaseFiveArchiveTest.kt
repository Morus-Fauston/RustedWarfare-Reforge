package com.rustedwarfare.reforge.testing

import java.nio.file.Path
import kotlin.test.*

class PhaseFiveArchiveTest {
    @Test fun paired_five_class_packages_run_through_the_public_core_runner_in_every_format() {
        val public = Path.of(System.getProperty("repo.root")).resolve("SimulationTest/public")
        for (format in scenarioFormats() + "mixed") {
            val scenario = public.resolve("scenarios/phase-five-$format-start-short.json")
            val contract = public.resolve("contracts/phase-five-$format-start-short.json")
            checkCoreSamples(scenario, contract, timeoutMillis = 60_000)
        }
    }
}
