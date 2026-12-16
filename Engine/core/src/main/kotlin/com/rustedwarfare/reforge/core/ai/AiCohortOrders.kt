package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.FormationSpec
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.UnitTaskKind

/** Seat-scoped, atomic batches. Results follow input order. Use one appended batch per patrol leg. */
interface AiCohortOrders {
    fun submitGroupRallyWait(
        unitIds: Collection<String>, target: Position, tier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
        cohortEscort: Boolean = true, append: Boolean = false, rallyApproachLinkId: String? = null, atStep: Long? = null,
        timeoutSteps: Long? = tier.defaultTimeoutSteps,
    ): List<ActionResult>

    fun submitGroupPatrol(
        unitIds: Collection<String>, target: Position, cohortEscort: Boolean = true, append: Boolean = false,
        atStep: Long? = null,
    ): List<ActionResult>

    /** Use the same explicit link on a preparatory move and its rally to allow early release. */
    fun submitFormationDeploy(
        unitIds: Collection<String>, spec: FormationSpec, orderKind: UnitTaskKind = UnitTaskKind.MOVE,
        cohortEscort: Boolean = true, append: Boolean = false, rallyApproachLinkId: String? = null, atStep: Long? = null,
    ): List<ActionResult>

    fun submitReleaseRally(missionId: Long): ActionResult
}
