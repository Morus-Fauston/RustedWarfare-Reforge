package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.runtime.StageAccess
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldSlot
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount
import com.rustedwarfare.reforge.core.sim.runtime.grantsFor

internal object SubWorldLifecycleManager {
    fun execute(context: SimulationContext, cmd: WorldPrimitiveCommand.WorldControl, step: Long): WorldPrimitiveReceipt {
        fun reject(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, cmd, step, code = code)
        val root = checkNotNull(context.rootScenario)
        val state = context.currentStepState
        val slots = state.subWorlds.orEmpty()
        val id = cmd.ids.first()
        val target = slots[id]
        for (wid in cmd.ids + listOfNotNull(cmd.fallback)) {
            if (root.subWorld(wid) == null || slots[wid]?.destroyed == true) return reject("unavailable-world")
        }
        val retire = cmd.operation == "sleep" || cmd.operation == "destroy"
        if (retire && slots.values.none { it.worldId != id && !it.frozen && it.awake }) return reject("last-active-world")
        if (cmd.operation == "wake" && target == null) return reject("not-multi-world")
        if (cmd.operation == "sleep" && target?.sleeping == true) return reject("already-asleep")

        // Validate every seat before touching even one slot. Hidden grants survive sleep.
        val changed = state.stageAccess.toMutableMap()
        var matched = false
        for (seat in root.players) {
            val player = seat.playerId
            if (!state.dynamicRules.matchesAudience(root, cmd.audience, player)) continue
            matched = true
            val before = state.grantsFor(root, player)
            val labels = before.labels.toMutableMap()
            when (cmd.operation) {
                "allow" -> labels[id] = cmd.label ?: labels[id] ?: root.subWorld(id)?.displayName
                "revoke", "destroy" -> labels.remove(id)
                "set" -> {
                    labels.clear()
                    for (wid in cmd.ids) labels[wid] = before.labels[wid] ?: root.subWorld(wid)?.displayName
                }
            }
            fun visible(wid: String): Boolean = when {
                wid != id -> slots[wid]?.hideTab != true
                cmd.operation == "sleep" -> !cmd.hideTab
                cmd.operation == "wake" -> true
                else -> target?.hideTab != true
            }
            if (labels.keys.none(::visible)) return reject("last-selectable-world")
            val losesAccess = id in before.labels && (id !in labels || !visible(id))
            val fallback = cmd.fallback.takeIf { losesAccess }
            if (fallback != null && (fallback !in labels || !visible(fallback))) return reject("invalid-fallback")
            // Multiple commands can be committed before any client publishes a frame.
            // Keep a redirect per revoked focus and compose chains in declaration order.
            val redirects = before.redirects.toMutableMap()
            val available = labels.keys.filterTo(linkedSetOf(), ::visible)
            redirects.keys.removeAll(available)
            redirects.entries.removeAll { (_, destination) -> destination !in available && destination != id }
            if (losesAccess) {
                val next = fallback ?: available.first()
                for (entry in redirects.entries) if (entry.value == id) entry.setValue(next)
                redirects[id] = next
            }
            changed[player] = StageAccess(labels, redirects)
        }
        if (!matched) return reject("unknown-audience")
        if (target != null) {
            when (cmd.operation) {
                "sleep", "destroy" -> freeze(context, target, cmd.operation == "destroy", cmd.hideTab)
                "wake" -> context.subWorldCoordinator.withMountedSubWorld(id) {
                    context.subWorldCoordinator.ensureSlotMutableAndMounted(id)
                    if (target.sleeping && state.dynamicRules.diplomacyRevision > 0L) {
                        WorldPrimitivesAdvanced.reconcileTeams(state, root, state.dynamicRules)
                    }
                    state.modBus?.resumeStage(id)
                    target.sleeping = false
                    target.hideTab = false
                }
            }
        }
        state.stageAccess = changed
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, cmd, step)
    }

    private fun freeze(context: SimulationContext, slot: SubWorldSlot, destroy: Boolean, hide: Boolean) {
        val state = context.currentStepState
        val id = slot.worldId
        SubWorldStateMount.syncMounted(state)
        val actions = state.scheduledActions.filter { context.subWorldCoordinator.resolveActionWorldId(it) == id }
        for (action in actions) {
            state.scheduledActionGroups.remove(action)
            state.scheduledActionBatchTokens.remove(action)
            state.scheduledActionWorlds.remove(action)
        }
        state.scheduledActions.removeAll(actions.toSet())
        state.pendingTransfers.removeAll { it.sourceWorldId == id || it.targetWorldId == id }
        state.pendingZoneMutations.removeAll { it.worldId == id }
        state.pendingTileMutations.removeAll { it.worldId == id }
        val oldFields = slot.state.flowFields
        slot.awake = false
        slot.destroyed = destroy
        slot.sleeping = !destroy
        slot.hideTab = destroy || hide
        if (destroy) {
            val retired = slot.state.units.keys
            state.productionLedger = state.productionLedger?.retireStage(retired)
            val work = state.buildingWork
            if (work.payments.isNotEmpty()) state.buildingWork = work.withPayments(work.payments - retired)
            val bus = state.dynamicRules.currentScriptBusStateOrNull()
            bus?.destroyWorld(id)
            for ((unitId, unit) in slot.state.units) {
                unit.objectId?.let { bus?.edges?.retired?.add(it) }
                state.scriptSidecar.removeUnit(unitId)
                state.transferHysteresisLocks.remove(unitId)
            }
            state.displays = state.displays.filterNot { it.world == id }
            state.buttons = state.buttons.filterValues { it.worldId != id }
            state.modBus?.retireStage(id)
            state.regionTransferLinks.removeAll { it.sourceWorldId == id || it.targetWorldId == id }
            if (context.activeCandidateRollback == null) {
                context.observations.reset()
                slot.state.knowledgeStores?.values?.forEach { it.close() }
            }
            slot.state = StepState(
                activeSubWorldId = id,
                flowFields = oldFields.resetForWorld(context.activeCandidateRollback),
            )
            slot.steppedSteps = 0L
        } else {
            state.modBus?.suspendStage(id)
            if (!slot.sharedDormant) {
                slot.state.flowFields = oldFields.resetForWorld(context.activeCandidateRollback)
            }
        }
        if (state.activeSubWorldId == id) SubWorldStateMount.mountInto(state, slot)
    }
}
