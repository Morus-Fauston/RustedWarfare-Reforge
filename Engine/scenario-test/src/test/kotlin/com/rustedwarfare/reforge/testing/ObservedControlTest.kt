package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*
import kotlin.test.*

class ObservedControlTest {
    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))
    private val owner = obj("unitId" to s("u"), "alive" to b(true), "ownerPlayerId" to s("p1"), "constructionProgress" to n(1))
    private val ready = obj("queueIndex" to JsonNull, "progress" to JsonNull, "cooldownRemaining" to n(0), "available" to b(true))
    private val queued = ready.with("queueIndex", n(0)).with("progress", n(0)).with("available", b(false))
    private val energy = obj("current" to n(5.51), "maximum" to n(6), "recharging" to b(false))
    private val fall = obj("speed" to n(0), "landed" to b(false), "landedInWater" to b(false), "settled" to b(false))
    private val pose = obj("velocity" to obj("x" to n(0), "y" to n(0)), "height" to n(35),
        "heightPhase" to n(90), "rotorPhase" to n(0), "rotorHeading" to n(0), "rotorHeightOffset" to n(0), "fall" to fall)

    @Test fun energyAndRotorlessFallArePhysicalFields() {
        val unit = owner.with("energy", energy).with("flightPose", pose).with("height", n(35))
        fun verify(value: JsonObject, boosted: Boolean = false) =
            TraceSampleValidators.validateRotorlessFlight(value, 6.0, if (boosted) null else .5, "beam")
        verify(unit)
        val exhausted = unit.with("energy", energy.with("current", n(.1)))
        verify(exhausted, boosted = true)
        for (bad in listOf(exhausted, JsonObject(unit - "energy"), unit.with("energy", energy.with("current", n(7))),
            unit.with("energy", energy.with("recharging", s("false"))),
            unit.with("energy", energy.with("current", n(6)).with("recharging", b(true))),
            unit.with("flightPose", JsonObject(pose - "fall")),
            unit.with("flightPose", pose.with("fall", fall.with("landedInWater", b(true)))),
            unit.with("height", n(34)))) {
            assertFailsWith<Incomplete> { verify(bad) }
        }
    }

    @Test fun boostedActionsMustBePrivateAndUseRealQueueIndexesAndIntegerTimers() {
        val burn = ready.with("cooldownRemaining", n(20000)).with("available", b(false))
        val actions = obj("afterBurn" to burn, "cancelBurn" to queued)
        val state = obj("automaticCooldown" to n(0), "actions" to actions)
        val unit = owner.with("typeId", s("aaBeamGunship_afterburn")).with("unitActions", state)
        fun verify(value: JsonObject) = TraceSampleValidators.validateUnitActions(value, "p1", boosted = true)
        verify(unit)
        val enemy = unit.with("ownerPlayerId", s("p2"))
        verify(enemy.with("unitActions", JsonNull))
        assertFailsWith<Incomplete> { verify(enemy) }
        assertFailsWith<Incomplete> { verify(JsonObject(unit - "unitActions")) }
        assertFailsWith<Incomplete> { verify(unit.with("unitActions", state.with("automaticCooldown", JsonPrimitive(Double.NaN)))) }
        for (changed in listOf(actions.with("autoSwitchBack", queued),
            actions.with("afterBurn", burn.with("cooldownRemaining", s("20000"))),
            actions.with("afterBurn", burn.with("available", b(true))),
            actions.with("cancelBurn", queued.with("cooldownRemaining", n(1))),
            actions.with("cancelBurn", queued.with("progress", n(1))),
            actions.with("cancelBurn", queued.with("queueIndex", n(1))))) {
            assertFailsWith<Incomplete> { verify(unit.with("unitActions", state.with("actions", changed))) }
        }
    }

    @Test fun twoPaidOrdersRequireFirstProgressAndRespectStockpileAndPrivacy() {
        val first = obj("name" to s("buildAntiNuke"), "progress" to n(.5), "target" to JsonNull)
        val second = first.with("progress", n(0))
        val card = ready.with("queueIndex", n(0)).with("progress", n(.5))
        val actions = obj("surface" to ready, "buildAntiNuke" to card)
        val state = obj("automaticCooldown" to n(0), "stockpile" to n(1), "queue" to array(listOf(first, second)), "actions" to actions)
        val unit = owner.with("typeId", s("nautilusSubmarine")).with("unitActions", state)
        fun verify(value: JsonObject) = TraceSampleValidators.validateUnitActions(value, "p1")
        verify(unit)
        for (bad in listOf(state.with("stockpile", n(3)),
            state.with("queue", array(listOf(first.with("target", obj("x" to n(1), "y" to n(1))), second))),
            state.with("actions", actions.with("buildAntiNuke", card.with("progress", n(0)))))) {
            assertFailsWith<Incomplete> { verify(unit.with("unitActions", bad)) }
        }
        assertFailsWith<Incomplete> { verify(unit.with("ownerPlayerId", s("p2"))) }
    }

    private fun observe(vararg units: JsonObject) {
        val sample = obj("balance" to n(0), "stepIndex" to n(0), "units" to array(units.toList()))
        SessionHistory(obj("initialBalance" to n(0))).observe("step", sample, null, null)
    }

    @Test fun fourSubmergedPassengersRequireFourSlotsAndNoUnload() {
        val ids = listOf("one", "two", "three", "four").map(::s)
        val cargo = obj("passengerIds" to array(ids), "passengerCount" to n(4), "occupiedSlots" to n(4),
            "capacity" to n(3), "unloading" to b(false), "unloadRemaining" to n(0), "canUnload" to b(false))
        val state = obj("automaticCooldown" to n(0), "stockpile" to n(0), "queue" to array(emptyList()),
            "actions" to obj("surface" to ready, "buildAntiNuke" to ready))
        val mother = owner.with("typeId", s("nautilusSubmarine")).with("height", n(-8)).with("energy", energy)
            .with("transport", cargo).with("unitActions", state)
        observe(mother)
        for (bad in listOf(cargo.with("capacity", n(4)), cargo.with("canUnload", b(true)), cargo.with("unloading", b(true)),
            cargo.with("occupiedSlots", n(3)), cargo.with("passengerCount", n(3)), cargo.with("unloadRemaining", n(31)),
            cargo.with("passengerIds", array(ids.drop(1) + ids.last())))) {
            assertFails { observe(mother.with("transport", bad)) }
        }
        val passenger = owner.with("unitId", ids.first()).with("typeId", s("hoverTank"))
        observe(passenger)
        assertFails { observe(mother, passenger) }
        for (bad in listOf(mother.with("ownerPlayerId", s("p2")), mother.with("flightPose", pose),
            mother.with("energy", energy.with("current", n(0))))) assertFails { observe(bad) }

        val surface = mother.with("typeId", s("nautilusSubmarineSurface")).with("height", n(.1))
            .with("transport", cargo.with("canUnload", b(true)))
            .with("energy", energy.with("current", n(.4)).with("recharging", b(true)))
            .with("unitActions", state.with("actions", obj("dive" to ready, "launchScoutBot" to ready, "buildAntiNuke" to ready)))
        observe(surface)
        assertFails { observe(surface.with("energy", energy.with("current", n(.4)))) }
        assertFails { observe(surface.with("energy", energy.with("current", n(6)).with("recharging", b(true)))) }
        val land = surface.with("typeId", s("nautilusSubmarineLand")).with("unitActions",
            state.with("actions", obj("launchScoutBot" to ready, "buildAntiNuke" to ready)))
        observe(land.with("transport", cargo))
        assertFails { observe(land) }
    }

    @Test fun depthChangeCannotRewriteATorpedoOrReplaceTheActiveRoute() {
        val state = obj("surfaceIntent" to b(false), "verticalSpeed" to n(0), "underwater" to b(true),
            "surfacePresentation" to b(false), "maximumSpeed" to n(.45), "attackRange" to n(180))
        val unit = owner.with("typeId", s("attackSubmarine")).with("height", n(-8)).with("submarine", state)
            .with("position", obj("x" to n(500), "y" to n(300))).with("moveTarget", obj("x" to n(600), "y" to n(300)))
            .with("tasks", array(listOf(obj("kind" to s("MOVE")))))
        observe(unit)
        for (bad in listOf(state.with("underwater", b(false)), state.with("underwater", s("true")),
            state.with("maximumSpeed", n(.8)), state.with("attackRange", n(250)), state.with("surfaceIntent", JsonNull),
            state.with("verticalSpeed", n(-.003)), state.with("verticalSpeed", JsonPrimitive(Double.POSITIVE_INFINITY)))) {
            assertFails { observe(unit.with("submarine", bad)) }
        }
        val requested = unit.with("submarine", state.with("surfaceIntent", b(true)))
        val intent = obj("kind" to s("submarine-depth"), "surface" to b(true))
        val row = obj("unitId" to s("u"), "actorPlayerId" to s("p1"), "surface" to b(true),
            "type" to s("SubmarineDepthAction"), "result" to obj("accepted" to b(true)))
        fun frame(u: JsonObject) = obj("units" to array(listOf(u)), "stepIndex" to n(0))
        fun switch(action: JsonObject, after: JsonObject) = HistoryCall(intent, action).checkCall(frame(unit), frame(after))
        switch(row, requested)
        for (bad in listOf(b(false), s("true"), n(1), JsonNull)) assertFails { switch(row.with("surface", bad), requested) }
        for (bad in listOf(unit, requested.with("height", n(1)), requested.with("moveTarget", JsonNull),
            requested.with("tasks", array(emptyList())))) assertFails { switch(row, bad) }

        val torpedo = obj("token" to s("shot"), "appearance" to s("SUBMARINE_TORPEDO"))
        val birth = torpedo.with("kind", s("born")).with("sourceUnitId", s("u"))
        val surfaced = requested.with("height", n(1)).with("submarine", obj("surfaceIntent" to b(true),
            "verticalSpeed" to n(0), "underwater" to b(false), "surfacePresentation" to b(true),
            "maximumSpeed" to n(.8), "attackRange" to n(250)))
        observe(surfaced)
        fun track(event: JsonObject, active: JsonObject) {
            val judge = SessionProjectiles(obj("projectileBirthsRequired" to b(true)))
            judge.observe(frame(unit).with("projectileEvents", array(listOf(event))), mapOf("u" to unit), emptyMap())
            judge.observe(frame(surfaced).with("projectiles", array(listOf(active))), mapOf("u" to surfaced), mapOf("u" to unit))
        }
        track(birth, torpedo)
        for (bad in listOf(JsonObject(torpedo - "appearance"), torpedo.with("appearance", s("STANDARD")),
            torpedo.with("appearance", s("SUBMARINE_MISSILE")), torpedo.with("appearance", s("unknown")))) {
            assertFails { track(birth, bad) }
        }
        assertFails { track(JsonObject(birth - "appearance"), torpedo) }
    }

    @Test fun transportAndAfterburnStagesMustMatchTheObservedFormAndState() {
        val cargo = obj("passengerIds" to array(listOf(s("worker"))), "passengerCount" to n(1), "occupiedSlots" to n(1),
            "capacity" to n(4), "unloading" to b(false), "unloadRemaining" to n(0), "canUnload" to b(true))
        val ship = owner.with("typeId", s("hovercraft")).with("height", n(3)).with("transport", cargo)
            .with("position", obj("x" to n(300), "y" to n(200)))
        val base = obj("intentId" to s("select"))
        fun verify(kind: String, rule: JsonObject, unit: JsonObject) {
            val history = SessionHistory(obj("initialBalance" to n(0), kind to array(listOf(rule)),
                "noActionIntents" to array(listOf(s("select")))))
            history.observe("step", obj("balance" to n(0), "stepIndex" to n(0), "units" to array(listOf(unit))), "select", null)
            history.boundary("select")
            history.finish()
        }
        val stage = base.with("passengerCount", n(1)).with("unloading", b(false)).with("minimumX", n(300)).with("maximumX", n(300))
        verify("transportStages", stage, ship)
        for (bad in listOf(stage.with("typeId", s("dropship")), stage.with("passengerCount", n(0)),
            stage.with("unloading", b(true)), stage.with("minimumX", n(301)), stage.with("maximumX", n(299)))) {
            assertFails { verify("transportStages", bad, ship) }
        }
        val plane = owner.with("typeId", s("aaBeamGunship")).with("height", n(35)).with("flightPose", pose)
            .with("energy", energy).with("unitActions", obj("automaticCooldown" to n(0), "actions" to obj("afterBurn" to ready)))
        val rule = base.with("typeId", s("aaBeamGunship")).with("cooldown", s("ready"))
        verify("unitActionStages", rule, plane)
        for (bad in listOf(rule.with("typeId", s("aaBeamGunship_afterburn")), rule.with("cooldown", s("active"))))
            assertFails { verify("unitActionStages", bad, plane) }
    }

    @Test fun navalAutomaticTransitionUsesTheActualCellAndFullClock() {
        val map = obj("width" to n(2), "height" to n(1), "tileWidth" to n(20), "tileHeight" to n(20), "waterCells" to array(listOf(n(1))))
        val land = owner.with("typeId", s("nautilusSubmarineLand"))
        val state = obj("actions" to obj("launchScoutBot" to ready, "buildAntiNuke" to ready))
        fun step(x: Int, timer: Int) = land.with("position", obj("x" to n(x), "y" to n(10)))
            .with("unitActions", state.with("automaticCooldown", n(timer)))
        val after = step(30, 59)
        fun verify(last: JsonObject, announce: Boolean = true) {
            val judge = HistoryMechanisms(obj("nautilusTerrain" to map), s("p1"))
            val event = obj("unitId" to s("u"), "kind" to s("unit-action-automatic"))
            judge.observe("initial", obj(), mapOf("u" to step(10, 0)))
            judge.observe("step", obj("events" to array(listOf(event).filter { announce })), mapOf("u" to step(10, 60)))
            judge.observe("step", obj(), mapOf("u" to last))
        }
        verify(after)
        assertFails { verify(after, false) }
        assertFails { verify(step(30, 0)) }
        assertFails { verify(after.with("typeId", s("nautilusSubmarineSurface"))) }
        val forged = state.with("actions", obj("dive" to queued)).with("automaticCooldown", n(59))
        assertFails { verify(after.with("unitActions", forged)) }
    }

    @Test fun loadAndUnloadMustPublishExactDirectionOrBoolean() {
        val frame = obj("units" to array(listOf(owner)))
        for ((kind, key, value) in listOf(Triple("load", "direction", s("UP")), Triple("unload", "unloading", b(true)))) {
            val intent = obj("kind" to s(kind), key to value)
            val row = obj("unitId" to s("u"), "actorPlayerId" to s("p1"), key to value,
                "type" to s(if (kind == "load") "LoadAction" else "UnloadAction"), "result" to obj("accepted" to b(true)))
            HistoryCall(intent, row).checkCall(frame, frame)
            for (bad in listOf(JsonNull, n(1), s("true"), s("INVALID"))) {
                assertFails { HistoryCall(intent, row.with(key, bad)).checkCall(frame, frame) }
            }
        }
    }
}
