package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.client.overlay.OrderRippleKind
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.RallyWaitAction
import com.rustedwarfare.reforge.core.sim.ReleaseRallyAction

/**
 * Client-side cohort rally-wait and formation dispatch helper extracted from [MatchOrderDispatcher]
 * to keep dispatcher line counts well below the 950-line monolith guard (`ENG-P032-003` / `004`).
 */
internal class MatchCohortDispatcher(
    private val host: OrderDispatcherHost,
    private val orders: MatchOrderDispatcher,
) {
    fun rallyWait(
        position: Position,
        tier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
        append: Boolean = false,
        cohortEscort: Boolean = false,
        members: Set<String> = host.selectedIds,
    ): ActionResult? {
        val batchId = if (members.size > 1) "cohort-rally-${host.nextActionId()}" else null
        val res = orders.dispatch(members, orders::canMove) { id ->
            RallyWaitAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                unitId = id,
                target = position,
                tier = tier,
                timeoutSteps = tier.defaultTimeoutSteps,
                world = host.world,
                cohortEscort = cohortEscort,
                append = append,
                cohortBatchId = batchId,
            )
        }
        if (res is ActionResult.Accepted) {
            host.emitOrderRipple(position, OrderRippleKind.RALLY)
        }
        return res
    }

    fun releaseRally(missionId: Long): ActionResult? {
        if (!host.isOpen) return null
        return host.submitAction(
            ReleaseRallyAction(
                actionId = host.nextActionId(),
                actorPlayerId = host.localPlayerId,
                missionId = missionId,
                world = host.world,
            ),
        )
    }
}
