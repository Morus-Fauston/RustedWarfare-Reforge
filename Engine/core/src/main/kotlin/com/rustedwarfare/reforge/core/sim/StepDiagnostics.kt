package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.navigation.FlowCostModulator
import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.navigation.LocalAvoidancePolicy
import com.rustedwarfare.reforge.core.navigation.WorldSpatialIndex

/** Host-only copies. The source order of both arrays is significant. */
data class BucketSample(val capacity: Int, val keys: List<Long>)
data class SubmissionSample(val action: Action, val group: GroupMoveRequest?, val result: ActionResult)
data class StepSample(
    val step: Long,
    val submissions: List<SubmissionSample>,
    val buckets: List<BucketSample>,
    val slots: List<String>,
)

/** One successful advance per drain. Never install a user callback in the step loop. */
internal class StepDiagnostics {
    private val submissions = mutableListOf<SubmissionSample>()
    private var candidate: StepSample? = null
    private var sample: StepSample? = null

    fun submitted(action: Action, group: GroupMoveRequest?, result: ActionResult) {
        val copy = when (action) {
            is PlaceBlueprintAction -> action.copy(placements = action.placements.toList())
            is CancelBlueprintAction -> action.copy(blueprintIds = action.blueprintIds.toSet())
            is ExpediteBlueprintAction -> action.copy(builderUnitIds = action.builderUnitIds.toList())
            is RebuildDestroyedAction -> action.copy(recordIds = action.recordIds.toSet())
            is EraseDestroyedRecordAction -> action.copy(recordIds = action.recordIds.toSet())
            else -> action
        }
        submissions.add(SubmissionSample(copy, group, result))
    }

    fun freeze(step: Long, index: WorldSpatialIndex) {
        val buckets = index.buckets.map { table ->
            val keys = ArrayList<Long>(table.size)
            table.forEachEntry { key, _ -> keys.add(key) }
            BucketSample(table.logicalCapacity, keys)
        }
        val soa = index.soa
        val slots = if (soa == null) emptyList() else List(soa.count) { checkNotNull(soa.unitIds[it]) }
        candidate = StepSample(step, submissions.toList(), buckets, slots)
    }

    fun committed() {
        sample = candidate
        candidate = null
        submissions.clear()
    }

    fun drain(): StepSample {
        val value = checkNotNull(sample)
        sample = null
        return value
    }
}

/** Trusted host only. Drain once immediately after each successful advance. */
fun SimulationContext.enableStepDiagnostics(world: WorldHandle) {
    check(!isClosed && this.world === world)
    check(stepDiagnostics == null)
    stepDiagnostics = StepDiagnostics()
}

fun SimulationContext.drainStepDiagnostics(world: WorldHandle): StepSample {
    check(!isClosed && this.world === world)
    return checkNotNull(stepDiagnostics).drain()
}

fun SimulationContext.usesExperimentInputs(
    expectedWorld: WorldHandle,
    vision: KnowledgeRules?,
    config: KinematicsExperimentConfig,
    policy: LocalAvoidancePolicy?,
    flow: FlowCostModulator?,
): Boolean = !isClosed && world === expectedWorld && knowledgeRules == vision && kinematicsConfig == config &&
    localAvoidancePolicy === policy?.takeUnless { it === LocalAvoidancePolicy.DEFAULT } &&
    flowCostModulator === flow?.takeUnless { it === FlowCostModulator.NONE }
