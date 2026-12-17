package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.ai.AiCohortOrders
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner

/** Selection and formation geometry use the pre-submission seat snapshot, never the live enemy roster. */
internal class AiCohortDispatcher(
    private val simulation: SimulationContext,
    private val observation: PlayerObservation,
    private val nextId: (String) -> String,
) : AiCohortOrders {
    private val actor = observation.playerId
    private val world = simulation.world
    private val width = observation.mapWidthTiles.toDouble() * observation.tileWidth
    private val height = observation.mapHeightTiles.toDouble() * observation.tileHeight
    private val own by lazy(LazyThreadSafetyMode.NONE) {
        observation.units.filter { it.ownerPlayerId == actor && it.alive }.associateBy { it.unitId }
    }

    private fun valid(ids: List<String>) = ids.size == ids.toSet().size && ids.all { it in own }

    private fun reject(ids: List<String>, code: String): List<ActionResult> {
        val error = SimulationError(code, "Cannot submit the requested cohort order")
        return ids.map { ActionResult.Rejected(nextId("order"), error) }
    }

    override fun submitGroupRallyWait(
        unitIds: Collection<String>, target: Position, tier: RallyThresholdTier, cohortEscort: Boolean,
        append: Boolean, rallyApproachLinkId: String?, atStep: Long?, timeoutSteps: Long?,
    ): List<ActionResult> {
        val ids = unitIds.toList()
        if (!valid(ids)) return reject(ids, "unavailable-selection")
        val batch = nextId("rally")
        return simulation.submitCohortBatch(ids.map {
            RallyWaitAction(nextId("wait"), actor, it, target, tier, timeoutSteps, world = world, atStep = atStep,
                cohortEscort = cohortEscort, append = append, cohortBatchId = batch, rallyApproachLinkId = rallyApproachLinkId)
        })
    }

    override fun submitGroupPatrol(
        unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean, atStep: Long?,
    ): List<ActionResult> {
        val ids = unitIds.toList()
        if (!valid(ids)) return reject(ids, "unavailable-selection")
        if (!MapBounds.contains(width, height, target, 0.0)) return reject(ids, "invalid-target")
        val batch = nextId("patrol")
        val group = if (ids.size >= 2) simulation.requestGroupMove(actor, ids, target, cohortEscort) else null
        return simulation.submitCohortBatch(ids.map {
            PatrolAction(nextId("leg"), actor, it, target, append, world, atStep, cohortEscort, batch)
        }, group)
    }

    override fun submitFormationDeploy(
        unitIds: Collection<String>, spec: FormationSpec, orderKind: UnitTaskKind, cohortEscort: Boolean,
        append: Boolean, rallyApproachLinkId: String?, atStep: Long?,
    ): List<ActionResult> {
        val ids = unitIds.toList()
        if (!valid(ids)) return reject(ids, "unavailable-selection")
        if (!MapBounds.contains(width, height, spec.lineStart, 0.0) || !MapBounds.contains(width, height, spec.lineEnd, 0.0)) {
            return reject(ids, "invalid-target")
        }
        val defs = checkNotNull(simulation.currentScenario).unitDefinitions
        val inputs = FormationSlotPlanner.memberInputsFromObservations(ids.map(own::getValue), defs)
        val passable = FormationSlotPlanner.fogSafePassable(observation, width, height)
        val slots = FormationSlotPlanner.plan(inputs, spec, width, height, passable).assignments.associateBy { it.unitId }
        if (ids.any { slots[it]?.reachable != true }) return reject(ids, "unavailable-formation")
        val batch = nextId("deploy")
        val actions = ids.map { id ->
            val slot = slots.getValue(id)
            val target = slot.slotPosition
            val heading = slot.facingAngle
            when (orderKind) {
                UnitTaskKind.MOVE -> MoveAction(nextId("move"), actor, id, target, world, atStep,
                    cohortEscort, append, batch, heading, rallyApproachLinkId)
                UnitTaskKind.ATTACK_MOVE -> AttackMoveAction(nextId("advance"), actor, id, target, world, atStep,
                    cohortEscort, append, batch, heading, rallyApproachLinkId)
                UnitTaskKind.PATROL -> PatrolAction(nextId("leg"), actor, id, target, append, world, atStep,
                    cohortEscort, batch, heading)
                else -> return reject(ids, "invalid-order")
            }
        }
        return simulation.submitCohortBatch(actions)
    }

    override fun submitReleaseRally(missionId: Long): ActionResult {
        val id = nextId("release")
        if (observation.cohortMissions.none { it.missionId == missionId && it.kind == CohortMissionKind.RALLY_WAIT }) {
            return ActionResult.Rejected(id, SimulationError("unavailable-mission", "No such rally on this seat"))
        }
        return simulation.submit(ReleaseRallyAction(id, actor, missionId, world))
    }
}
