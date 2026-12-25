package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AttackMoveAction
import com.rustedwarfare.reforge.core.sim.GuardAction
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.PatrolAction
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.StopAction
import com.rustedwarfare.reforge.core.sim.primitives.OrderKind
import com.rustedwarfare.reforge.core.sim.primitives.OrderTargetSpec
import com.rustedwarfare.reforge.core.sim.primitives.SelectorResolveResult
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveReceipt
import com.rustedwarfare.reforge.core.sim.primitives.WorldTargetSelector
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.PlayableZoneRuntime
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount

/**
 * Authoritative cohort tactical delegation bridge for `WorldPrimitiveCommand.Order` (`ENG-P040-002`).
 *
 * Groups matched units by `(worldId, ownerPlayerId)` so cross-world selectors NEVER inject foreign
 * coordinates into another sub-world, and 100% reuses [CommandDispatcher.requestGroupMove] plus
 * [CommandDispatcher.applyAction] for shared flow-field / cluster movement without recording
 * external replay frames.
 */
internal object AuthoritativeOrderBridge {
    fun executeOrder(
        context: SimulationContext,
        command: WorldPrimitiveCommand.Order,
        defaultSubWorldId: String?,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        val root = context.rootScenario
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command = command, code = "closed")
        val handle = context.activeWorldOrNull
            ?: return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command = command, code = "closed")

        val fallbackWid = defaultSubWorldId ?: root.defaultWorldId
        val matched = when (val res = WorldTargetSelector.resolveTargetSpec(
            state = context.currentStepState,
            rootScenario = root,
            spec = command.target,
            defaultWorldId = fallbackWid,
            randomSource = null,
        )) {
            is SelectorResolveResult.Error ->
                return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command = command, code = res.code)
            is SelectorResolveResult.Matched -> res.entities
        }
        if (matched.isEmpty()) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, command = command, stepIndex = stepIndex)
        }

        // Partition strictly by (worldId, ownerPlayerId) in deterministic order.
        val grouped = LinkedHashMap<Pair<String, String>, MutableList<String>>()
        for (entry in matched) {
            val u = entry.unit
            if (!u.alive || u.reclaimed || u.carriedBy != null || u.attachment != null) continue
            if (command.kind != OrderKind.STOP && u.definition.movement.type == MovementType.NONE) continue
            grouped.getOrPut(entry.worldId to u.ownerPlayerId) { ArrayList() }.add(u.unitId)
        }

        val affected = ArrayList<String>()
        var hadErrorCode: String? = null

        for ((key, unitIds) in grouped) {
            val (worldId, ownerId) = key
            val ownerDeclared = root.players.any { it.playerId == ownerId && it.control.isCommandCapable }
            if (!ownerDeclared) continue

            context.subWorldCoordinator.withMountedSubWorld(worldId) {
                val swScenario = context.subWorldCoordinator.scenarioViewFor(worldId)
                val map = swScenario.map
                val mapW = map.widthTiles.toDouble() * map.tileWidth
                val mapH = map.heightTiles.toDouble() * map.tileHeight

                if (command.kind == OrderKind.STOP) {
                    for (uid in unitIds) {
                        val action = StopAction(
                            actionId = nextOrderActionId(context, stepIndex),
                            actorPlayerId = ownerId,
                            unitId = uid,
                            world = handle,
                        )
                        val res = context.commands.applyAction(action, executionStep = stepIndex)
                        if (res is ActionResult.Accepted) affected.add(uid)
                    }
                    return@withMountedSubWorld
                }

                // Resolve target strictly inside THIS sub-world (never leak cross-world coordinates).
                var resolvedPos: Position? = null
                var resolvedGuardUnitId: String? = null
                when (val dest = command.destination) {
                    null -> {
                        hadErrorCode = "missing-order-target"
                        return@withMountedSubWorld
                    }
                    is OrderTargetSpec.Coordinates -> {
                        if (dest.worldId != null && dest.worldId != worldId) return@withMountedSubWorld
                        if (!MapBounds.contains(mapW, mapH, dest.position, 0.0) ||
                            !PlayableZoneRuntime.isPositionPlayable(dest.position, map)
                        ) {
                            hadErrorCode = "target-outside-playable-zone"
                            return@withMountedSubWorld
                        }
                        resolvedPos = dest.position
                    }
                    is OrderTargetSpec.AnchorObject -> {
                        if (dest.ref.worldId != null && dest.ref.worldId != worldId) return@withMountedSubWorld
                        val obj = map.findMapObjectByName(dest.ref.objectName)
                        if (obj == null) {
                            hadErrorCode = "unknown-map-object"
                            return@withMountedSubWorld
                        }
                        val c = obj.shape.center()
                        val pt = Position(c.x, c.y)
                        if (!MapBounds.contains(mapW, mapH, pt, 0.0) ||
                            !PlayableZoneRuntime.isPositionPlayable(pt, map)
                        ) {
                            hadErrorCode = "target-outside-playable-zone"
                            return@withMountedSubWorld
                        }
                        resolvedPos = pt
                    }
                    is OrderTargetSpec.UnitTarget -> {
                        if (command.kind != OrderKind.GUARD) {
                            hadErrorCode = "invalid-order-target"
                            return@withMountedSubWorld
                        }
                        val targetUnits = when (val r = WorldTargetSelector.resolveTargetSpec(
                            state = context.currentStepState,
                            rootScenario = root,
                            spec = dest.target,
                            defaultWorldId = worldId,
                            randomSource = null,
                        )) {
                            is SelectorResolveResult.Error -> {
                                hadErrorCode = r.code
                                return@withMountedSubWorld
                            }
                            is SelectorResolveResult.Matched -> r.entities
                        }
                        val sameWorldTarget = targetUnits.firstOrNull { it.worldId == worldId && it.unit.alive }
                        if (sameWorldTarget == null) {
                            hadErrorCode = "unknown-target-unit"
                            return@withMountedSubWorld
                        }
                        resolvedGuardUnitId = sameWorldTarget.unit.unitId
                    }
                }

                val group = if (resolvedPos != null && unitIds.size >= 2 &&
                    (command.kind == OrderKind.MOVE || command.kind == OrderKind.ATTACK_MOVE || command.kind == OrderKind.PATROL)
                ) {
                    context.commands.requestGroupMove(ownerId, unitIds, resolvedPos, command.cohortEscort)
                } else null

                for (uid in unitIds) {
                    val action = when (command.kind) {
                        OrderKind.MOVE -> MoveAction(
                            actionId = nextOrderActionId(context, stepIndex),
                            actorPlayerId = ownerId,
                            unitId = uid,
                            target = checkNotNull(resolvedPos),
                            world = handle,
                            append = command.append,
                            cohortEscort = command.cohortEscort,
                            worldId = worldId,
                        )
                        OrderKind.ATTACK_MOVE -> AttackMoveAction(
                            actionId = nextOrderActionId(context, stepIndex),
                            actorPlayerId = ownerId,
                            unitId = uid,
                            target = checkNotNull(resolvedPos),
                            world = handle,
                            append = command.append,
                            cohortEscort = command.cohortEscort,
                            worldId = worldId,
                        )
                        OrderKind.PATROL -> PatrolAction(
                            actionId = nextOrderActionId(context, stepIndex),
                            actorPlayerId = ownerId,
                            unitId = uid,
                            target = checkNotNull(resolvedPos),
                            world = handle,
                            append = command.append,
                            worldId = worldId,
                        )
                        OrderKind.GUARD -> {
                            val guardUid = resolvedGuardUnitId
                            if (guardUid != null) {
                                GuardAction(
                                    actionId = nextOrderActionId(context, stepIndex),
                                    actorPlayerId = ownerId,
                                    unitId = uid,
                                    targetUnitId = guardUid,
                                    world = handle,
                                    append = command.append,
                                    worldId = worldId,
                                )
                            } else {
                                GuardAction(
                                    actionId = nextOrderActionId(context, stepIndex),
                                    actorPlayerId = ownerId,
                                    unitId = uid,
                                    target = checkNotNull(resolvedPos),
                                    world = handle,
                                    append = command.append,
                                    worldId = worldId,
                                )
                            }
                        }
                        OrderKind.STOP -> error("Handled above")
                    }
                    val res = context.commands.applyAction(action, executionStep = stepIndex, group = group)
                    if (res is ActionResult.Accepted) {
                        affected.add(uid)
                    }
                }
                SubWorldStateMount.syncMounted(context.currentStepState)
            }
        }

        if (affected.isEmpty() && hadErrorCode != null) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command = command, code = hadErrorCode)
        }
        return WorldPrimitiveReceipt(
            status = SandboxCommandStatus.APPLIED,
            command = command,
            stepIndex = stepIndex,
            unitId = affected.firstOrNull(),
            affectedUnitIds = affected,
        )
    }

    private fun nextOrderActionId(context: SimulationContext, stepIndex: Long): String {
        val seq = context.currentStepState.nextOrderActionSeq++
        return "wp-order-$stepIndex-$seq"
    }
}
