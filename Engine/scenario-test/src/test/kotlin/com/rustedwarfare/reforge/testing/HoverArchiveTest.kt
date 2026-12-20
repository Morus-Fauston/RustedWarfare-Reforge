package com.rustedwarfare.reforge.testing

import java.nio.file.Path
import kotlin.test.*

class HoverArchiveTest {
    @Test fun fixed_normal_hover_production_and_shore_orders_run_through_the_public_archive_consumer() {
        val public = Path.of(System.getProperty("repo.root")).resolve("SimulationTest/public")
        val scenario = public.resolve("scenarios/hover-production-json-chain.json")
        val contract = public.resolve("contracts/hover-production-json-chain.json")
        checkCoreSamples(scenario, contract, timeoutMillis = 60_000)
    }
}
