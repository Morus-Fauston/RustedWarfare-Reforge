package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*
import kotlin.test.*

class SessionEdgeTest {
    private val weapons = listOf("near" to "b", "far" to "c")
    private val slots = weapons.map { (weapon, target) ->
        obj("unitId" to s("a"), "weaponName" to s(weapon), "targetUnitId" to s(target))
    }
    private val events = weapons.map { (weapon, target) ->
        obj("sourceUnitId" to s("a"), "sourceWeaponName" to s(weapon), "targetUnitId" to s(target),
            "kind" to s("born"), "occurrences" to n(1))
    }

    @Test fun projectileIndexOrUniqueToken() {
        val shot = obj("token" to s("shot-1"), "position" to obj("x" to n(3)))
        val sample = obj("projectiles" to array(listOf(shot)))
        for (key in listOf("0", "shot-1")) assertEquals(n(3), sample.valueAt("projectiles.$key.position.x"))
        for (key in listOf("1", "-1", "00", "missing")) {
            assertFails("Invalid projectile lookup $key") { sample.valueAt("projectiles.$key.position.x") }
        }
        val duplicate = obj("projectiles" to array(listOf(shot, shot)))
        assertFails { duplicate.valueAt("projectiles.shot-1.position.x") }
    }

    private fun verify(
        observed: List<JsonObject> = slots,
        fired: List<JsonObject> = events,
        damage: JsonElement = n(99975),
        tail: Boolean = true,
    ) {
        val intent = obj("kind" to s("attack"), "targetUnitId" to s("b"), "waitSteps" to n(1))
        fun field(path: String, value: JsonElement, op: String = "equals") =
            obj("path" to s(path), "operator" to s(op), "value" to value)
        val checks = weapons.map { (slot, target) -> field("weapons.a.$slot.targetUnitId", s(target)) } +
            field("units.b.health", n(100000), "lessThan")
        val rule = obj("actionType" to s("AttackAction"), "unitId" to s("a"), "accepted" to b(true),
            "assertions" to array(listOf(field("units.a.attackTargetId", s("b")))),
            "weaponBirths" to array(slots.map { JsonObject(it + ("minimumOccurrences" to n(1))) }),
            "tail" to obj("samples" to n(1), "assertions" to array(checks)))
        val reader = IntentChecks(intent, if (tail) rule else JsonObject(rule - "tail"))
        val actor = obj("unitId" to s("a"), "ownerPlayerId" to s("p1"), "attackTargetId" to s("b"))
        val victim = obj("unitId" to s("b"), "ownerPlayerId" to s("p2"), "typeId" to s("tank"), "health" to n(100000))
        val before = obj("units" to array(listOf(JsonObject(actor - "attackTargetId"), victim)))
        val after = obj("units" to array(listOf(actor, victim)), "projectileEvents" to array(events))
        val action = obj("type" to s("AttackAction"), "actorPlayerId" to s("p1"), "unitId" to s("a"),
            "targetUnitId" to s("b"), "result" to obj("accepted" to b(true)))
        reader.call(before, action, after)
        reader.step(obj("units" to array(listOf(actor, JsonObject(victim + ("health" to damage)))),
            "weapons" to array(observed), "projectileEvents" to array(fired)))
        reader.finish()
    }

    @Test fun namedWeaponMustBeUniqueAndTargetBound() {
        verify()
        assertFails { verify(slots.take(1)) }
        assertFails { verify(slots + listOf(slots.last())) }
        assertFails { verify(slots.take(1) + listOf(JsonObject(slots.last() + ("targetUnitId" to s("b"))))) }
    }

    @Test fun birthCountsOnlyOnStepAndWithCorrectWeapon() {
        verify(tail = false)
        assertFails { verify(fired = emptyList(), tail = false) }
        for (value in listOf(n(0), n(-1), b(true), JsonPrimitive(1.5))) {
            val bad = JsonObject(events.first() + ("occurrences" to value))
            assertFails { verify(fired = listOf(bad, events.last()), tail = false) }
        }
        val wrong = JsonObject(events.last() + ("sourceWeaponName" to s("near")))
        assertFails { verify(fired = listOf(events.first(), wrong), tail = false) }
    }

    @Test fun damageMustBeFiniteNumericAndStrictlyLess() {
        verify()
        for (value in listOf(n(100000), b(true), s("99975"), JsonPrimitive(Double.NaN),
            JsonPrimitive(Double.POSITIVE_INFINITY), JsonPrimitive(Double.NEGATIVE_INFINITY))) {
            assertFails("Damage $value") { verify(damage = value) }
        }
    }

    private val owner = obj("unitId" to s("u"), "ownerPlayerId" to s("p1"), "alive" to b(true))
    private val point = obj("x" to n(100), "y" to n(100))
    private fun frame(vararg units: JsonObject) = obj("units" to array(units.toList()))

    @Test fun unreachableRequiresBothEventsForThisUnitAndEmptyRoute() {
        val intent = obj("kind" to s("move"), "position" to point, "pathUnreachable" to b(true))
        fun event(kind: String, unit: String) = obj("kind" to s(kind), "unitId" to s(unit))
        fun verify(id: String = "u", missing: Boolean = false, path: List<JsonObject> = emptyList()) {
            val events = listOfNotNull(event("movement-cancelled", "u"), if (missing) null else event("path-unreachable", id))
            val row = obj("unitId" to s("u"), "actorPlayerId" to s("p1"), "target" to point,
                "type" to s("MoveAction"), "result" to obj("accepted" to b(true), "events" to array(events)))
            val after = JsonObject(owner + mapOf("moveTarget" to JsonNull, "pathPoints" to array(path), "tasks" to array(emptyList())))
            val check = HistoryCall(intent, row)
            check.checkCall(frame(owner), frame(after))
            check.finish()
        }
        verify()
        assertFails { verify(missing = true) }
        assertFails { verify(id = "v") }
        assertFails { verify(path = listOf(point)) }
    }

    @Test fun repairHitRequiresALiveIndependentBodyInsideItsRadius() {
        val intent = obj("kind" to s("repair"), "position" to point)
        val row = obj("unitId" to s("u"), "actorPlayerId" to s("p1"), "targetUnitId" to s("v"),
            "type" to s("RepairUnitAction"), "result" to obj("accepted" to b(true)))
        val atEdge = JsonObject(point + ("x" to n(111)))
        val tank = JsonObject(owner + mapOf("unitId" to s("v"), "typeId" to s("c_tank"), "position" to atEdge))
        fun verify(target: JsonObject) = HistoryCall(intent, row).checkCall(frame(owner, target), frame(owner, target))
        verify(tank)
        for (fault in listOf("typeId" to s("unknown"), "carriedBy" to s("carrier"), "alive" to b(false),
            "unitId" to s("other"), "position" to JsonObject(atEdge + ("x" to n(111.001))))) {
            assertFails { verify(JsonObject(tank + fault)) }
        }
    }

    @Test fun incomeStartsAfterProductionNotOnTheBirthStep() {
        val policy = obj("initialBalance" to n(100), "producedIncome" to array(listOf(
            obj("typeId" to s("mechEngineer"), "period" to n(2), "credits" to n(1.5)))))
        val engineer = JsonObject(owner + mapOf("typeId" to s("mechEngineer"), "constructionProgress" to n(1)))
        val birth = obj("kind" to s("unit-produced"), "unitId" to s("u"))
        fun verify(at: Int, repeat: Boolean = false) {
            val ledger = SessionLedger(policy, s("p1"))
            for (step in 0..2) {
                val balance = if (step < at) 100.0 else 101.5
                val sample = obj("balance" to n(balance.toInt()), "credits" to n(balance), "stepIndex" to n(step),
                    "events" to array(if (step == 0 || repeat) listOf(birth) else emptyList()))
                ledger.observe(sample, mapOf("u" to engineer), true)
            }
            ledger.finish()
        }
        verify(2)
        assertFails { verify(1) }
        assertFails { verify(3) }
        assertFails { verify(2, repeat = true) }
    }

    @Test fun reclaimRefundRequiresOneOwnedSiteRemovedByOneEvent() {
        val policy = obj("initialBalance" to n(100), "reclaimRefunds" to array(listOf(
            obj("intentId" to s("recover"), "typeId" to s("repairbay"), "price" to n(10)))))
        val event = obj("kind" to s("building-reclaimed"), "unitId" to s("u"))
        fun verify(events: List<JsonObject>, kept: Boolean = false, player: String = "p1") {
            val ledger = SessionLedger(policy, s("p1"))
            val site = JsonObject(owner + mapOf("typeId" to s("repairbay"), "ownerPlayerId" to s(player)))
            ledger.order(obj("intentId" to s("recover"), "kind" to s("reclaim")), obj("targetUnitId" to s("u")), frame(site))
            ledger.observe(obj("stepIndex" to n(1), "events" to array(events), "balance" to n(100 + 10 * 0.8f.toDouble())),
                if (kept) mapOf("u" to site) else emptyMap(), true)
            ledger.finish()
        }
        verify(listOf(event))
        assertFails { verify(emptyList()) }
        assertFails { verify(listOf(event, event)) }
        assertFails { verify(listOf(event), kept = true) }
        assertFails { verify(listOf(event), player = "p2") }
    }
}
