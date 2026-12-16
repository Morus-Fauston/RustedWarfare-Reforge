package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BuilderProfile
import com.rustedwarfare.reforge.core.content.DurabilityProfile
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NamedWeaponDefinition
import com.rustedwarfare.reforge.core.content.ShieldProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.WeaponCatalog
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.navigation.CohortCoordinator
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.tactics.TacticalRoleTier
import com.rustedwarfare.reforge.core.sim.tactics.UnitTacticalCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngP032001CohortMissionAndCapabilitiesTest {
    private fun baseScenarioWithUnits(units: List<UnitSpawn>, withEnemyVision: Boolean = false): Scenario {
        val base = TestContentFactory.openScenario()
        return base.copy(
            scenarioId = "cohort-mission-capabilities",
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "t1"),
                Player("p2", PlayerControl.LOCAL, "t2"),
            ),
            units = units,
            automaticVision = if (withEnemyVision) {
                KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false)
            } else null,
        )
    }

    @Test
    fun multi_unit_order_creates_shared_mission_and_independent_orders_never_merge() {
        val s = baseScenarioWithUnits(
            listOf(
                UnitSpawn("u1", "p1", "tank", Position(60.0, 100.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(60.0, 140.0), 0.0),
                UnitSpawn("u3", "p1", "tank", Position(100.0, 100.0), 0.0),
                UnitSpawn("u4", "p1", "tank", Position(100.0, 140.0), 0.0),
                UnitSpawn("u5", "p1", "tank", Position(140.0, 100.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
        try {
            val target = Position(420.0, 120.0)
            val grp1 = checkNotNull(ctx.requestGroupMove("p1", listOf("u1", "u2"), target))
            val grp2 = checkNotNull(ctx.requestGroupMove("p1", listOf("u3", "u4"), target))

            assertIs<ActionResult.Accepted>(ctx.submitGroupMove(MoveAction("m1", "p1", "u1", target, ctx.world), grp1))
            assertIs<ActionResult.Accepted>(ctx.submitGroupMove(MoveAction("m2", "p1", "u2", target, ctx.world), grp1))
            assertIs<ActionResult.Accepted>(ctx.submitGroupMove(MoveAction("m3", "p1", "u3", target, ctx.world), grp2))
            assertIs<ActionResult.Accepted>(ctx.submitGroupMove(MoveAction("m4", "p1", "u4", target, ctx.world), grp2))
            // Single unit move must create zero cohort missions
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("m5", "p1", "u5", target, ctx.world)))

            val obs = ctx.observePlayer(ctx.world, "p1")
            assertEquals(2, obs.cohortMissions.size)
            val m1 = assertNotNull(obs.cohortMissionForUnit("u1"))
            val m2 = assertNotNull(obs.cohortMissionForUnit("u2"))
            val m3 = assertNotNull(obs.cohortMissionForUnit("u3"))
            val m4 = assertNotNull(obs.cohortMissionForUnit("u4"))
            assertEquals(m1.missionId, m2.missionId)
            assertEquals(m3.missionId, m4.missionId)
            assertNotEquals(m1.missionId, m3.missionId)
            assertEquals(2, m1.activeMemberCount)
            assertEquals(2, m3.activeMemberCount)
            assertNull(obs.cohortMissionForUnit("u5"))
        } finally {
            ctx.close()
        }
    }

    @Test
    fun detach_on_reorder_recycles_empty_mission_and_enemy_sees_zero_leaks() {
        val s = baseScenarioWithUnits(
            listOf(
                UnitSpawn("u1", "p1", "tank", Position(100.0, 100.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(100.0, 140.0), 0.0),
                UnitSpawn("e1", "p2", "tank", Position(120.0, 120.0), 0.0),
            ),
            withEnemyVision = true,
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
        try {
            val res = ctx.submitCohortBatch(
                listOf(
                    PatrolAction("p1", "p1", "u1", Position(300.0, 100.0), false, ctx.world),
                    PatrolAction("p2", "p1", "u2", Position(300.0, 100.0), false, ctx.world),
                ),
            )
            assertTrue(res.all { it is ActionResult.Accepted })

            val p1Obs0 = ctx.observePlayer(ctx.world, "p1")
            assertEquals(1, p1Obs0.cohortMissions.size)
            assertEquals(CohortMissionKind.PATROL, p1Obs0.cohortMissions.single().kind)
            assertNotNull(p1Obs0.cohortMissionForUnit("u1"))

            // Enemy p2 has direct line-of-sight on u1 and u2, but must see zero cohort metadata.
            val p2Obs0 = ctx.observePlayer(ctx.world, "p2")
            assertTrue(p2Obs0.units.any { it.unitId == "u1" })
            assertTrue(p2Obs0.cohortMissions.isEmpty())
            assertNull(p2Obs0.cohortMissionForUnit("u1"))

            // Reorder u1 with StopAction -> u1 detaches, u2 remains active (count = 1)
            assertIs<ActionResult.Accepted>(ctx.submit(StopAction("stop-u1", "p1", "u1", ctx.world)))
            val p1Obs1 = ctx.observePlayer(ctx.world, "p1")
            assertEquals(1, p1Obs1.cohortMissions.size)
            assertEquals(1, p1Obs1.cohortMissions.single().activeMemberCount)
            assertNull(p1Obs1.cohortMissionForUnit("u1"))
            assertNotNull(p1Obs1.cohortMissionForUnit("u2"))

            // Reorder u2 -> mission becomes empty and is recycled
            assertIs<ActionResult.Accepted>(ctx.submit(StopAction("stop-u2", "p1", "u2", ctx.world)))
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val p1Obs2 = ctx.observePlayer(ctx.world, "p1")
            assertTrue(p1Obs2.cohortMissions.isEmpty())
            assertNull(p1Obs2.cohortMissionForUnit("u2"))
        } finally {
            ctx.close()
        }
    }

    @Test
    fun candidate_step_rollback_preserves_committed_cohort_missions() {
        val s = baseScenarioWithUnits(
            listOf(
                UnitSpawn("u1", "p1", "tank", Position(100.0, 100.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(100.0, 140.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
        try {
            val target = Position(360.0, 120.0)
            val grp = checkNotNull(ctx.requestGroupMove("p1", listOf("u1", "u2"), target))
            ctx.submitGroupMove(MoveAction("m1", "p1", "u1", target, ctx.world), grp)
            ctx.submitGroupMove(MoveAction("m2", "p1", "u2", target, ctx.world), grp)
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val before = ctx.observePlayer(ctx.world, "p1").cohortMissions
            assertEquals(1, before.size)

            // Schedule StopActions for step 1, then inject candidate step failure at step 1
            ctx.submit(StopAction("sched-stop-u1", "p1", "u1", ctx.world, atStep = 1L))
            ctx.submit(StopAction("sched-stop-u2", "p1", "u2", ctx.world, atStep = 1L))
            val failed = runCatching { ctx.advanceWithInjectedFailureForTest(Step(1L, 1.0, "sim-tick")) }
            assertTrue(failed.isFailure)

            val after = ctx.observePlayer(ctx.world, "p1").cohortMissions
            assertEquals(before, after, "Candidate step rollback must not leak or erase committed cohort missions")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun zero_unit_id_capabilities_extracts_synthetic_definitions_accurately() {
        val base = BuildingTestContent.scenario()
        val sampleTank = base.unitDefinitions.values.first { it.combat != null }
        val sampleCombat = checkNotNull(sampleTank.combat)
        val sampleBuilder = BuilderProfile(listOf("factory"))

        val vanguardDef = UnitDefinition(
            id = "arbitrary_name_vanguard_99",
            className = "CustomVanguard",
            radius = 12.0,
            displayRadius = 12.0,
            totalFrames = 1,
            imagePath = sampleTank.imagePath,
            imageScale = 1.0,
            movement = MovementProfile(
                type = MovementType.LAND,
                moveSpeed = 1.8,
                moveAccelerationSpeed = 0.4,
                moveDecelerationSpeed = 0.4,
                maxTurnSpeed = 2.5,
                turnAcceleration = 0.2,
                slidingMode = false,
                ignoringBody = false,
                canTurnInPlace = true,
            ),
            retainedUnconsumed = emptySet(),
            combat = sampleCombat.copy(maxHp = 800.0, attackRange = 90.0),
            durability = DurabilityProfile(maxHp = 800.0, deadImagePath = null),
            shield = ShieldProfile(maximum = 200f, regeneration = 1f),
        )
        val artyDef = UnitDefinition(
            id = "arbitrary_name_arty_x",
            className = "CustomArty",
            radius = 18.0,
            displayRadius = 18.0,
            totalFrames = 1,
            imagePath = sampleTank.imagePath,
            imageScale = 1.0,
            movement = MovementProfile(
                type = MovementType.LAND,
                moveSpeed = 1.2,
                moveAccelerationSpeed = 0.2,
                moveDecelerationSpeed = 0.2,
                maxTurnSpeed = 1.8,
                turnAcceleration = 0.1,
                slidingMode = false,
                ignoringBody = false,
                canTurnInPlace = false,
            ),
            retainedUnconsumed = emptySet(),
            movementCollision = MovementCollisionShape.Capsule(36.0, 20.0),
            combat = sampleCombat.copy(
                maxHp = 180.0,
                attackRange = 140.0,
                namedWeapons = WeaponCatalog(
                    listOf(
                        NamedWeaponDefinition(
                            name = "cannon",
                            projectileName = "p1",
                            projectile = sampleCombat.projectile,
                            mount = sampleCombat.mount,
                            shootDelay = 1.0,
                            turretSize = 4.0,
                            turnSpeed = 2.0,
                            turnAcceleration = 0.2,
                            imagePath = null,
                            imageScale = 1.0,
                            maximumRange = 280.0,
                        ),
                    ),
                ),
            ),
            durability = DurabilityProfile(maxHp = 180.0, deadImagePath = null),
        )
        val builderDef = UnitDefinition(
            id = "arbitrary_name_support_z",
            className = "CustomSupport",
            radius = 10.0,
            displayRadius = 10.0,
            totalFrames = 1,
            imagePath = sampleTank.imagePath,
            imageScale = 1.0,
            movement = MovementProfile(
                type = MovementType.HOVER,
                moveSpeed = 2.0,
                moveAccelerationSpeed = 0.5,
                moveDecelerationSpeed = 0.5,
                maxTurnSpeed = 3.0,
                turnAcceleration = 0.3,
                slidingMode = false,
                ignoringBody = false,
                canTurnInPlace = true,
            ),
            retainedUnconsumed = emptySet(),
            combat = null,
            durability = DurabilityProfile(maxHp = 150.0, deadImagePath = null),
            builder = sampleBuilder,
        )

        val vProfile = UnitTacticalCapabilities.extract(vanguardDef)
        assertEquals(1000.0, vProfile.totalDurability, 1e-6)
        assertTrue(vProfile.isArmed)
        assertEquals(90.0, vProfile.effectiveMaxRange, 1e-6)
        assertFalse(vProfile.isBuilderOrRepairer)
        assertTrue(vProfile.canTurnInPlace)

        val aProfile = UnitTacticalCapabilities.extract(artyDef)
        assertEquals(280.0, aProfile.effectiveMaxRange, 1e-6)
        assertEquals(18.0, aProfile.outerRadius, 1e-6)
        assertEquals(10.0, aProfile.lateralRadius, 1e-6)
        assertFalse(aProfile.canTurnInPlace)
        assertEquals(1.8, aProfile.maxTurnSpeed, 1e-6)

        val bProfile = UnitTacticalCapabilities.extract(builderDef)
        assertFalse(bProfile.isArmed)
        assertEquals(0.0, bProfile.effectiveMaxRange, 1e-6)
        assertTrue(bProfile.isBuilderOrRepairer)
        assertEquals(MovementType.HOVER, bProfile.movementType)

        val mV = MutableUnit("u_v", "p1", vanguardDef.id, vanguardDef, Position(0.0, 0.0), 0.0)
        val mA = MutableUnit("u_a", "p1", artyDef.id, artyDef, Position(0.0, 0.0), 0.0)
        val mB = MutableUnit("u_b", "p1", builderDef.id, builderDef, Position(0.0, 0.0), 0.0)
        val roles = UnitTacticalCapabilities.classifyRoles(listOf(mV, mA, mB))
        assertEquals(TacticalRoleTier.VANGUARD_MELEE, roles["u_v"])
        assertEquals(TacticalRoleTier.RANGED_FRAGILE, roles["u_a"])
        assertEquals(TacticalRoleTier.UNARMED_SUPPORT, roles["u_b"])

        // Same source of truth as CohortCoordinator
        assertEquals(CohortCoordinator.unitDurability(vanguardDef), vProfile.totalDurability, 1e-6)
        assertEquals(CohortCoordinator.effectiveMaxWeaponRange(artyDef), aProfile.effectiveMaxRange, 1e-6)
    }
}
