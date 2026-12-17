package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.*

/** Single-order fixtures have no simulation batch host. Exercise the explicit rejection path. */
internal abstract class IsolatedCommandSink : AiCommandSink {
    private fun rejected(id: String) = ActionResult.Rejected(id, SimulationError("no-batch-host", "Single-order fixture"))
    override fun submitGroupRallyWait(
        unitIds: Collection<String>, target: Position, tier: RallyThresholdTier, cohortEscort: Boolean,
        append: Boolean, rallyApproachLinkId: String?, atStep: Long?, timeoutSteps: Long?,
    ) = unitIds.map(::rejected)

    override fun submitGroupPatrol(
        unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean, atStep: Long?,
    ) = unitIds.map(::rejected)

    override fun submitFormationDeploy(
        unitIds: Collection<String>, spec: FormationSpec, orderKind: UnitTaskKind, cohortEscort: Boolean,
        append: Boolean, rallyApproachLinkId: String?, atStep: Long?,
    ) = unitIds.map(::rejected)

    override fun submitReleaseRally(missionId: Long) = rejected(missionId.toString())
}
