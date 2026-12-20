package com.rustedwarfare.reforge.testing

import java.nio.file.Path
import kotlinx.serialization.json.*
import kotlin.test.*

class NautilusProductionSessionTest {
    @Test fun normally_built_mother_pays_refunds_requeues_and_completes_ammo_while_using_movement_in_three_formats() {
        val public = Path.of(System.getProperty("repo.root")).resolve("SimulationTest/public")
        for (format in listOf("ini", "json", "hjson")) {
            val stream = SessionSamples(public.resolve("inputs/nautilus-production/$format"),
                public.resolve("platform/scenarios/nautilus-$format-naval-ammo.json"))
            val payments = mutableListOf<Double>()
            var previousBalance = 0.0
            var paidAction: JsonObject? = null
            var mother: JsonObject? = null
            var initialX: Double? = null
            var progressedInMotion = false
            stream.forEach { row ->
                if (row["kind"] == s("action") && row["actionName"] == s("buildAntiNuke")) {
                    assertEquals(b(true), row.objectAt("result")["accepted"], "$format $row")
                    paidAction = row
                }
                if (row["kind"] != s("observation")) return@forEach
                val sample = row.objectAt("sample")
                val balance = sample.number("credits")
                if (paidAction != null) {
                    assertEquals(s("after-action"), row["phase"])
                    payments.add(balance - previousBalance)
                    paidAction = null
                }
                previousBalance = balance
                val unit = sample.arrayAt("units").map { it.jsonObject }
                    .singleOrNull { it["typeId"] == s("nautilusSubmarine") } ?: return@forEach
                mother = unit
                val x = unit.objectAt("position").number("x")
                val start = initialX ?: x.also { initialX = it }
                val first = unit.objectAt("unitActions").arrayAt("queue").firstOrNull()?.jsonObject
                progressedInMotion = progressedInMotion ||
                    x > start + 20 && first?.number("progress")?.let { it in .01..<1.0 } == true
            }
            assertEquals(listOf(-6000.0, 6000.0, -6000.0), payments, format)
            assertTrue(progressedInMotion, format)
            val actions = assertNotNull(mother, format).objectAt("unitActions")
            assertEquals(n(1), actions["stockpile"], format)
            assertTrue(actions.arrayAt("queue").isEmpty(), format)
        }
    }

    @Test fun normally_built_land_nautilus_cancels_and_requeues_a_paid_scout_then_registers_owned_units_in_three_formats() {
        val public = Path.of(System.getProperty("repo.root")).resolve("SimulationTest/public")
        for (format in listOf("ini", "json", "hjson")) {
            val actions = mutableListOf<JsonObject>()
            val payments = mutableListOf<Double>()
            var previous: Double? = null
            var latest: JsonObject? = null
            var spawned = false
            SessionSamples(public.resolve("inputs/nautilus-production/$format"),
                public.resolve("platform/scenarios/nautilus-$format-scout-launch.json")).forEach { row ->
                if (row["kind"] == s("action") && row["actionName"] == s("launchScoutBot")) actions += row
                if (row["kind"] == s("observation")) {
                    val sample = row.objectAt("sample")
                    val balance = sample.number(if ("credits" in sample) "credits" else "balance")
                    while (payments.size < actions.size) payments += balance - assertNotNull(previous)
                    previous = balance
                    latest = sample
                    spawned = spawned || sample.arrayAt("events").any { it.jsonObject["kind"] == s("scout-bot-spawned") }
                }
            }
            assertEquals(3, actions.size)
            assertTrue(actions.all { it.objectAt("result")["accepted"] == b(true) })
            assertEquals(listOf(b(false), b(true), b(false)), actions.map { it["cancelQueued"] })
            assertEquals(listOf(-250.0, 250.0, -250.0), payments)
            val final = assertNotNull(latest).arrayAt("units").map { it.jsonObject }
            val mother = final.single { it["typeId"] == s("nautilusSubmarineLand") }
            assertTrue(mother.objectAt("unitActions").objectAt("actions").objectAt("launchScoutBot").number("cooldownRemaining") > 0)
            val scouts = final.filter { it["typeId"] == s("robotCrab") }
            assertTrue(scouts.isNotEmpty(), "A normal near-ground launch must yield a scout in the fixed case")
            assertTrue(scouts.all { it["ownerPlayerId"] == s("p1") && it["carriedBy"] in setOf(null, JsonNull) &&
                it.objectAt("energy").number("current") in 0.0..<1.0 })
            assertTrue(spawned)
        }
    }

    @Test fun normal_experimental_factory_chain_archives_land_water_dive_surface_unload_and_shore_return() {
        val public = Path.of(System.getProperty("repo.root")).resolve("SimulationTest/public")
        for (format in scenarioFormats()) {
            val stream = SessionSamples(public.resolve("inputs/nautilus-production/$format"),
                public.resolve("platform/scenarios/nautilus-$format-land-forms.json"))
            var actionCount = 0
            var spentEnergy = false
            var firedAtEnemy = false
            var targetDied = false
            var final: JsonObject? = null
            stream.forEach { row ->
                if (row["kind"] == s("action")) {
                    actionCount++
                    assertEquals(b(true), row.objectAt("result")["accepted"], row.toString())
                }
                if (row["kind"] == s("observation")) {
                    val sample = row.objectAt("sample")
                    final = sample
                    val obsUnits = sample.arrayAt("units").map { it.jsonObject }
                    spentEnergy = spentEnergy || obsUnits.any {
                        it["typeId"] == s("nautilusSubmarineLand") && it.objectAt("energy").number("current") < 6
                    }
                    targetDied = targetDied || obsUnits.any {
                        it["unitId"] == s("b") && it["alive"] == b(false)
                    }
                    firedAtEnemy = firedAtEnemy || sample.arrayAt("projectileEvents").map { it.jsonObject }.any {
                        it["kind"] == s("born") && it["targetUnitId"] == s("b") && it["sourceWeaponName"] == s("2")
                    }
                }
            }
            assertTrue(actionCount > 0)
            val units = assertNotNull(final).arrayAt("units").map { it.jsonObject }
            val mother = units.single { it["typeId"] == s("nautilusSubmarineLand") }
            assertEquals(n(0), mother.objectAt("transport")["passengerCount"])
            assertEquals(1, units.count { it["typeId"] == s("hoverTank") })
            assertTrue(spentEnergy, "Normally produced Land mother must actually spend weapon energy")
            assertTrue(firedAtEnemy, "Normal acquisition must include a real named-weapon birth against the enemy")
            assertTrue(targetDied, "Real target 'b' must die from the normal attack")
            val targetRemaining = units.singleOrNull { it["unitId"] == s("b") }
            if (targetRemaining != null) {
                assertEquals(b(false), targetRemaining["alive"], "Real target must remain dead if wreck has not yet decayed")
            }
        }
    }

    @Test fun three_syntaxes_pay_for_the_complete_shipyard_chain_then_produce_in_motion_and_retain_a_full_head() {
        val public = Path.of(System.getProperty("repo.root")).resolve("SimulationTest/public")
        for (format in scenarioFormats()) {
            val accepted = mutableListOf<JsonObject>()
            var first: JsonObject? = null
            var last: JsonObject? = null
            SessionSamples(public.resolve("inputs/nautilus-production/$format"),
                public.resolve("platform/scenarios/nautilus-$format-production-chain.json")).forEach { row ->
                if (row["kind"] == s("action")) accepted += row
                if (row["kind"] == s("observation")) {
                    last = row.objectAt("sample")
                    if (first == null) first = last
                }
            }
            assertTrue(accepted.isNotEmpty())
            accepted.forEach { assertEquals(b(true), it.objectAt("result")["accepted"], it.toString()) }
            assertEquals(listOf("commandCenter"), assertNotNull(first).arrayAt("units").map { it.jsonObject }
                .filter { it["ownerPlayerId"] == s("p1") }.map { it.text("typeId") })
            val final = assertNotNull(last)
            val mother = final.arrayAt("units").map { it.jsonObject }.single { it["typeId"] == s("nautilusSubmarine") }
            assertTrue(mother.objectAt("position").number("x") > 500)
            assertEquals(n(4), mother.objectAt("transport")["passengerCount"])
            assertEquals(n(3), mother.objectAt("transport")["capacity"])
            assertEquals(b(false), mother.objectAt("transport")["canUnload"])
            assertTrue(final.arrayAt("units").none { it.jsonObject["typeId"] == s("hoverTank") })
            val queue = final.arrayAt("factoryQueues").map { it.jsonObject }.single { it["factoryId"] == mother["unitId"] }
            assertEquals(1, queue.arrayAt("items").size)
            assertEquals(1.0, queue.arrayAt("items").single().jsonObject.number("progress"))
        }
    }
}
