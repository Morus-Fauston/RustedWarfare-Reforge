package com.rustedwarfare.reforge.testing

import com.rustedwarfare.reforge.core.sim.Position
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

class TestUi004OpenValidationTest {
    @Test
    fun `TraceComparator admits extended UnitTask keys and new uppercase UnitTaskKind while strictly rejecting missing keys, bad kinds, and value drift`() {
        fun baseTask(kind: String = "MOVE", autoRepair: Boolean = false): JsonObject = obj(
            "kind" to s(kind),
            "actionId" to s("act-1"),
            "target" to obj("x" to n(64.0), "y" to n(96.0)),
            "targetUnitId" to JsonNull,
            "atStep" to n(3),
            "buildingTypeId" to JsonNull,
            "buildingNonce" to JsonNull,
            "automaticRepair" to b(autoRepair),
            "extraWorkRange" to n(0.0),
        )

        // 1. Existing 9-key task and new Phase VIII pt2 kinds (`ATTACK_MOVE`, `GUARD`) + extension keys pass
        TraceComparator.validateUnitTaskSample(baseTask("MOVE"))
        TraceComparator.validateUnitTaskSample(baseTask("CONSTRUCT", autoRepair = true))
        val extendedGuardTask = JsonObject(
            baseTask("GUARD") + mapOf(
                "guardTargetId" to s("ally-1"),
                "leashRange" to n(140.0),
                "queuedOrderIndex" to n(1),
            ),
        )
        TraceComparator.validateUnitTaskSample(extendedGuardTask)
        val extendedAttackMoveTask = JsonObject(
            baseTask("ATTACK_MOVE") + mapOf("engageMove" to b(true)),
        )
        TraceComparator.validateUnitTaskSample(extendedAttackMoveTask)

        // 2. Negative: missing any of the 9 core required keys is strictly rejected
        for (missingKey in listOf("kind", "actionId", "target", "targetUnitId", "atStep", "buildingTypeId", "buildingNonce", "automaticRepair", "extraWorkRange")) {
            val incompleteTask = JsonObject(baseTask("MOVE") - missingKey)
            val err = assertFailsWith<RuntimeException>("Missing '$missingKey' must fail") {
                TraceComparator.validateUnitTaskSample(incompleteTask)
            }
            assertTrue(err.message!!.contains("Missing or invalid task fields"))
        }

        // 3. Negative: lowercase / blank / malformed `kind` or `automaticRepair=true` on non-CONSTRUCT is strictly rejected
        for (badKind in listOf("", "move", "AttackMove", "123_BAD", "GUARD-UNIT")) {
            assertFailsWith<RuntimeException>("Bad kind '$badKind' must fail") {
                TraceComparator.validateUnitTaskSample(baseTask(badKind))
            }
        }
        assertFailsWith<RuntimeException> {
            TraceComparator.validateUnitTaskSample(baseTask("GUARD", autoRepair = true))
        }
        assertFailsWith<RuntimeException> {
            TraceComparator.validateUnitTaskSample(
                JsonObject(baseTask("GUARD") + ("BadUpperExtKey" to s("x"))),
            )
        }
        assertFailsWith<RuntimeException> {
            TraceComparator.validateUnitTaskSample(
                JsonObject(baseTask("MOVE") + ("target" to obj("x" to n(10.0)))),
            )
        }
    }

    @Test
    fun `PlatformSessionRunner admits new Phase VI-B and Phase VIII unit-action names data-drivenly while rejecting malformed intents`() {
        // 1. Positive: new Phase VI-B / Phase VIII pt2 non-targeted, cancellable, and ground-targeted unit actions pass
        val instantSkill = PlatformSessionRunner.parseOpenUnitActionIntent(
            intent = obj(
                "intentId" to s("i-1"),
                "kind" to s("unit-action"),
                "actionName" to s("overchargeShield"),
                "waitSteps" to n(10),
            ),
            isTestScene = false,
            liveGroundTargeted = false,
        )
        assertEquals("overchargeShield", instantSkill.actionName)
        assertEquals(false, instantSkill.cancelQueued)
        assertNull(instantSkill.target)

        val groundSkill = PlatformSessionRunner.parseOpenUnitActionIntent(
            intent = obj(
                "intentId" to s("i-2"),
                "kind" to s("unit-action"),
                "actionName" to s("artilleryStrike"),
                "target" to obj("x" to n(320.0), "y" to n(480.0)),
                "waitSteps" to n(30),
                "coreActionId" to s("core.act.2"),
            ),
            isTestScene = true,
            liveGroundTargeted = true,
        )
        assertEquals("artilleryStrike", groundSkill.actionName)
        assertEquals(Position(320.0, 480.0), groundSkill.target)

        val cancelAmmoQueue = PlatformSessionRunner.parseOpenUnitActionIntent(
            intent = obj(
                "intentId" to s("i-3"),
                "kind" to s("unit-action"),
                "actionName" to s("buildExperimentalDrone"),
                "cancelQueued" to b(true),
                "waitSteps" to n(0),
            ),
            isTestScene = false,
            liveGroundTargeted = false,
        )
        assertEquals(true, cancelAmmoQueue.cancelQueued)

        // 2. Negative: blank/invalid actionName, missing waitSteps, unknown extra keys, bad cancelQueued, missing required target, or target on non-targeted action
        assertFailsWith<InputError> {
            PlatformSessionRunner.parseOpenUnitActionIntent(
                obj("intentId" to s("b1"), "kind" to s("unit-action"), "actionName" to s(""), "waitSteps" to n(0)),
                isTestScene = false,
            )
        }
        assertFailsWith<InputError> {
            PlatformSessionRunner.parseOpenUnitActionIntent(
                obj("intentId" to s("b2"), "kind" to s("unit-action"), "actionName" to s("123bad"), "waitSteps" to n(0)),
                isTestScene = false,
            )
        }
        assertFailsWith<InputError> {
            PlatformSessionRunner.parseOpenUnitActionIntent(
                obj("intentId" to s("b3"), "kind" to s("unit-action"), "actionName" to s("overchargeShield")),
                isTestScene = false,
            )
        }
        assertFailsWith<InputError> {
            PlatformSessionRunner.parseOpenUnitActionIntent(
                obj("intentId" to s("b4"), "kind" to s("unit-action"), "actionName" to s("overchargeShield"), "waitSteps" to n(0), "extraGarbage" to n(1)),
                isTestScene = false,
            )
        }
        assertFailsWith<InputError> {
            PlatformSessionRunner.parseOpenUnitActionIntent(
                obj("intentId" to s("b5"), "kind" to s("unit-action"), "actionName" to s("buildNuke"), "cancelQueued" to s("true"), "waitSteps" to n(0)),
                isTestScene = false,
            )
        }
        assertFailsWith<InputError> {
            // Live groundTargeted = true without target must fail
            PlatformSessionRunner.parseOpenUnitActionIntent(
                obj("intentId" to s("b6"), "kind" to s("unit-action"), "actionName" to s("artilleryStrike"), "waitSteps" to n(0)),
                isTestScene = false,
                liveGroundTargeted = true,
            )
        }
        assertFailsWith<InputError> {
            // Known core targeted action (`blink`) without target must fail even when liveGroundTargeted is null
            PlatformSessionRunner.parseOpenUnitActionIntent(
                obj("intentId" to s("b7"), "kind" to s("unit-action"), "actionName" to s("blink"), "waitSteps" to n(0)),
                isTestScene = false,
                liveGroundTargeted = null,
            )
        }
        assertFailsWith<InputError> {
            // Live groundTargeted = false with unexpected target must fail
            PlatformSessionRunner.parseOpenUnitActionIntent(
                obj("intentId" to s("b8"), "kind" to s("unit-action"), "actionName" to s("overchargeShield"), "target" to obj("x" to n(1.0), "y" to n(2.0)), "waitSteps" to n(0)),
                isTestScene = false,
                liveGroundTargeted = false,
            )
        }
        assertFailsWith<InputError> {
            // Malformed target object (missing `y`) must fail
            PlatformSessionRunner.parseOpenUnitActionIntent(
                obj("intentId" to s("b9"), "kind" to s("unit-action"), "actionName" to s("artilleryStrike"), "target" to obj("x" to n(1.0)), "waitSteps" to n(0)),
                isTestScene = false,
                liveGroundTargeted = true,
            )
        }
    }
}
