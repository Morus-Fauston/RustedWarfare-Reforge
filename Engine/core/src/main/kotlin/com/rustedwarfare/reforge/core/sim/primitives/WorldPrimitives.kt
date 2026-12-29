package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.navigation.CenterTerrain
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.SandboxInitialState
import com.rustedwarfare.reforge.core.sim.SandboxUnitChange
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.SimulationError
import com.rustedwarfare.reforge.core.sim.combat.MissileTargetIndex
import com.rustedwarfare.reforge.core.sim.economy.UnitRegistration
import com.rustedwarfare.reforge.core.sim.runtime.BuildingInitializationException
import com.rustedwarfare.reforge.core.sim.runtime.BuildingTerrain
import com.rustedwarfare.reforge.core.sim.runtime.EndOfTickTransferMailbox
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.PendingUnitTransfer
import com.rustedwarfare.reforge.core.sim.runtime.PendingZoneMutation
import com.rustedwarfare.reforge.core.sim.runtime.PlayableZoneRuntime
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.releaseUnitSlot
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount
import com.rustedwarfare.reforge.core.sim.units.Transport
import java.util.Collections

/**
 * Pure-core authoritative WorldPrimitives engine shared by both shells (`ADR-031 §4` / `ENG-P040-001`):
 * - `/` developer console shell (queued through [com.rustedwarfare.reforge.core.sim.OfflineSandboxHost])
 * - `.rwcmd` script shell (called directly on authoritative ticks with zero replay action frames)
 */
internal class WorldPrimitives(private val context: SimulationContext) {
    fun resetSessionCounters() {
        // Script spawn sequence now lives on rollback-safe StepState (`ENG-P040-006`).
    }

    fun execute(
        command: WorldPrimitiveCommand,
        stepIndex: Long,
        defaultSubWorldId: String? = null,
        spawnUnitIdProvider: ((ownerPlayerId: String) -> String)? = null,
        randomSource: SelectorRandomSource? = null,
    ): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(
            status = SandboxCommandStatus.REJECTED,
            command = command,
            stepIndex = stepIndex,
            code = code,
        )
        return when (command) {
            WorldPrimitiveCommand.Help -> WorldPrimitiveReceipt(SandboxCommandStatus.HELP, command, stepIndex)
            is WorldPrimitiveCommand.Credits -> applyCredits(command, stepIndex)
            is WorldPrimitiveCommand.Spawn -> applySpawn(command, stepIndex, defaultSubWorldId, spawnUnitIdProvider)
            is WorldPrimitiveCommand.Destroy -> applyDestroy(command, stepIndex, defaultSubWorldId, randomSource)
            is WorldPrimitiveCommand.Remove -> applyRemove(command, stepIndex, defaultSubWorldId, randomSource)
            is WorldPrimitiveCommand.Damage -> applyDamage(command, stepIndex, defaultSubWorldId, randomSource)
            is WorldPrimitiveCommand.Heal -> applyHeal(command, stepIndex, defaultSubWorldId, randomSource)
            is WorldPrimitiveCommand.Health -> applyHealthDelta(command, stepIndex, defaultSubWorldId, randomSource)
            is WorldPrimitiveCommand.Owner -> applyOwner(command, stepIndex, defaultSubWorldId, randomSource)
            is WorldPrimitiveCommand.TeamTag -> WorldPrimitivesAdvanced.executeTeamTag(context, command, stepIndex)
            is WorldPrimitiveCommand.Tag -> applyTag(command, stepIndex, defaultSubWorldId, randomSource)
            is WorldPrimitiveCommand.Teleport -> applyTeleport(command, stepIndex, defaultSubWorldId, randomSource)
            is WorldPrimitiveCommand.Zone -> applyZone(command, stepIndex, defaultSubWorldId)
            is WorldPrimitiveCommand.ProtectRemove -> applyProtectRemove(command, stepIndex)
            is WorldPrimitiveCommand.Order -> WorldPrimitivesAdvanced.executeOrder(context, command, stepIndex, defaultSubWorldId)
            is WorldPrimitiveCommand.Ally -> WorldPrimitivesAdvanced.executeAlly(context, command, stepIndex)
            is WorldPrimitiveCommand.RuleDisableAi -> WorldPrimitivesAdvanced.executeRuleDisableAi(context, command, stepIndex)
            is WorldPrimitiveCommand.RuleForbidBuild -> WorldPrimitivesAdvanced.executeRuleForbidBuild(context, command, stepIndex)
            is WorldPrimitiveCommand.TileSet -> WorldPrimitivesAdvanced.executeTileSet(context, command, stepIndex, defaultSubWorldId)
            is WorldPrimitiveCommand.Camera -> WorldPrimitivesAdvanced.executeCamera(context, command, stepIndex, defaultSubWorldId, randomSource)
            is WorldPrimitiveCommand.Message -> WorldPrimitivesAdvanced.executeMessage(context, command, stepIndex)
            is WorldPrimitiveCommand.Objective -> WorldPrimitivesAdvanced.executeObjective(context, command, stepIndex)
            is WorldPrimitiveCommand.Outcome -> WorldPrimitivesAdvanced.executeOutcome(context, command, stepIndex)
            is WorldPrimitiveCommand.WorldTextSet -> WorldPrimitivesAdvanced.executeWorldTextSet(context, command, stepIndex, defaultSubWorldId)
            is WorldPrimitiveCommand.WorldTextClear -> WorldPrimitivesAdvanced.executeWorldTextClear(context, command, stepIndex, defaultSubWorldId)
            is WorldPrimitiveCommand.ScreenTextSet -> WorldPrimitivesAdvanced.executeScreenTextSet(context, command, stepIndex)
            is WorldPrimitiveCommand.ScreenTextClear -> WorldPrimitivesAdvanced.executeScreenTextClear(context, command, stepIndex)
            is WorldPrimitiveCommand.Display -> com.rustedwarfare.reforge.core.sim.runtime.MarkerDisplayState.update(
                context, command, stepIndex, defaultSubWorldId,
            )
            is WorldPrimitiveCommand.Sound -> com.rustedwarfare.reforge.core.sim.runtime.MarkerDisplayState.play(
                context, command, stepIndex, defaultSubWorldId,
            )
            is WorldPrimitiveCommand.Button -> com.rustedwarfare.reforge.core.sim.runtime.ButtonDisplayState.update(
                context, command, stepIndex, defaultSubWorldId,
            )
            is WorldPrimitiveCommand.Modify -> UnitModifiers.execute(context, command, stepIndex, defaultSubWorldId, randomSource)
            is WorldPrimitiveCommand.WorldControl -> SubWorldLifecycleManager.execute(context, command, stepIndex)
            is WorldPrimitiveCommand.TriggerDebug -> context.scriptBus.executeTriggerDebug(context, command, stepIndex)
            is WorldPrimitiveCommand.SpawnBatch,
            is WorldPrimitiveCommand.ProjectileBatch,
            -> rejected("batch-command-requires-host-request")
        }
    }

    fun validateSpawn(
        command: WorldPrimitiveCommand.Spawn,
        candidateUnitId: String,
        defaultSubWorldId: String? = null,
    ): SimulationError? {
        val root = checkNotNull(context.rootScenario)
        val owner = NeutralSeats.normalizeOwnerId(command.ownerPlayerId)
        if (!NeutralSeats.isDeclaredOrSystemOwner(owner, root.players)) {
            return SimulationError("unknown-owner", "Sandbox spawn rejected: unknown-owner")
        }
        if (command.neutralGroup != null && !NeutralSeats.isPassive(owner)) {
            return SimulationError("neutral-group-requires-passive", "neutral_group requires neutral_passive (-3) owner")
        }
        val fallbackWid = defaultSubWorldId ?: root.defaultWorldId
        val targetWid: String
        val desiredPos: Position
        when (val placement = command.placement) {
            is SpawnPlacement.Coordinates -> {
                targetWid = placement.worldId ?: fallbackWid
                if (root.subWorld(targetWid) == null) {
                    return SimulationError("unknown-sub-world", "Sandbox spawn rejected: unknown-sub-world")
                }
                desiredPos = placement.position
            }
            is SpawnPlacement.RegionObject -> {
                when (val resolved = WorldTargetSelector.resolveMapObject(root, placement.ref, fallbackWid)) {
                    is MapObjectResolveResult.Error -> return SimulationError(resolved.code, "Sandbox spawn rejected: ${resolved.code}")
                    is MapObjectResolveResult.Found -> {
                        targetWid = resolved.resolved.worldId
                        val c = resolved.resolved.definition.shape.center()
                        desiredPos = Position(c.x, c.y)
                    }
                }
            }
        }
        if (context.currentStepState.subWorlds?.get(targetWid)?.frozen == true) {
            return SimulationError("inactive-sub-world", "Sub-world is not active")
        }
        return context.subWorldCoordinator.withMountedSubWorld(targetWid) {
            val state = context.currentStepState
            val resolvedPos = if (command.placement is SpawnPlacement.RegionObject) {
                val obj = checkNotNull(root.subWorld(targetWid)).map.findMapObjectByName(command.placement.ref.objectName)
                    ?: return@withMountedSubWorld SimulationError("unknown-object", "Sandbox spawn rejected: unknown-object")
                findLegalRegionSpawnPosition(command, owner, candidateUnitId, obj.shape, state)
                    ?: return@withMountedSubWorld SimulationError("invalid-placement", "Sandbox spawn rejected: invalid-placement")
            } else {
                desiredPos
            }
            validateConcreteSpawn(command, owner, resolvedPos, candidateUnitId, state)
        }
    }

    private fun validateConcreteSpawn(
        command: WorldPrimitiveCommand.Spawn,
        canonicalOwner: String,
        position: Position,
        id: String,
        state: StepState,
    ): SimulationError? {
        val input = checkNotNull(context.currentScenario)
        fun rejected(code: String) = SimulationError(code, "Sandbox spawn rejected: $code")
        val definition = input.unitDefinitions[command.typeId] ?: return rejected("unknown-type")
        if (definition.attachmentModule != null) return rejected("opening-only-type")
        val neededIds = 1L + (definition.attachmentLayout?.slots?.size?.toLong() ?: 0L)
        if (state.nextObjectId > Long.MAX_VALUE - neededIds || state.lastBirthSerial > Long.MAX_VALUE - neededIds) {
            return rejected("deployment-identities-exhausted")
        }
        if (id in state.units) return rejected("duplicate-unit-id")
        if (!NeutralSeats.isDeclaredOrSystemOwner(canonicalOwner, input.players)) return rejected("unknown-owner")
        if (command.neutralGroup != null && !NeutralSeats.isPassive(canonicalOwner)) {
            return rejected("neutral-group-requires-passive")
        }
        if ((command.state == SandboxInitialState.DAMAGED || command.hpRatio != null) && definition.maximumHealth == null) {
            return rejected("unsupported-state")
        }
        if (command.hpRatio != null && (!command.hpRatio.isFinite() || command.hpRatio <= 0.0 || command.hpRatio > 1.0)) {
            return rejected("invalid-hp-ratio")
        }
        if (definition.production != null && state.productionLedger == null) return rejected("unsupported-type")
        if (!command.heading.isFinite() || !MapBounds.containsHull(
                input.map,
                position,
                command.heading,
                definition.movementCollision,
            ) || !PlayableZoneRuntime.isHullPlayable(
                position,
                command.heading,
                definition.movementCollision,
                input.map,
            )
        ) return rejected("invalid-placement")
        if (definition.building?.requiresResourcePool != true && definition.movement.type != MovementType.AIR &&
            CenterTerrain.intersects(
                state.buildingTerrain?.collisionMap ?: input.map,
                position,
                definition.foundationMovementType,
            )
        ) return rejected("invalid-placement")
        if (definition.building != null) {
            val cells = try {
                BuildingTerrain.placementCells(input.map, definition, position, state.buildingTerrain?.cells.orEmpty())
            } catch (_: BuildingInitializationException) {
                return rejected("invalid-placement")
            }
            val minX = cells.minOf { it.first } * input.map.tileWidth.toDouble()
            val maxX = (cells.maxOf { it.first } + 1) * input.map.tileWidth.toDouble()
            val minY = cells.minOf { it.second } * input.map.tileHeight.toDouble()
            val maxY = (cells.maxOf { it.second } + 1) * input.map.tileHeight.toDouble()
            if (state.spatialIndex.queryAllLayersBounds(minX, maxX, minY, maxY).any { unit ->
                    unit.alive && unit.definition.building == null && UnitLocomotion.movement(unit).type != MovementType.AIR &&
                        (MapBounds.cell(unit.position.x, input.map.tileWidth, input.map.widthTiles) to
                            MapBounds.cell(unit.position.y, input.map.tileHeight, input.map.heightTiles)) in cells
                }
            ) return rejected("invalid-placement")
        }
        return null
    }

    private fun findLegalRegionSpawnPosition(
        command: WorldPrimitiveCommand.Spawn,
        canonicalOwner: String,
        candidateId: String,
        shape: MapObjectShape,
        state: StepState,
    ): Position? {
        val center = shape.center()
        val centerPos = Position(center.x, center.y)
        if (shape.containsPoint(centerPos.x, centerPos.y) &&
            validateConcreteSpawn(command, canonicalOwner, centerPos, candidateId, state) == null
        ) {
            return centerPos
        }
        val b = shape.bounds()
        val step = 10.0
        var y = b.minY + step * 0.5
        while (y <= b.maxY) {
            var x = b.minX + step * 0.5
            while (x <= b.maxX) {
                if (shape.containsPoint(x, y)) {
                    val cand = Position(x, y)
                    if (validateConcreteSpawn(command, canonicalOwner, cand, candidateId, state) == null) {
                        return cand
                    }
                }
                x += step
            }
            y += step
        }
        return null
    }

    private fun applyCredits(command: WorldPrimitiveCommand.Credits, stepIndex: Long): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = code)
        val player = command.playerId
        if (checkNotNull(context.rootScenario).players.none { it.playerId == player }) return rejected("unknown-owner")
        val ledger = context.productionLedger ?: return rejected("economy-unavailable")
        val delta = if (command.absolute) command.amount - (ledger.balances[player] ?: 0L) else command.amount
        return when (val adjusted = ledger.adjustSandboxCredits(player, delta) { context.sandboxCommands.sandboxRefundsForPrimitives(player) }) {
            is com.rustedwarfare.reforge.core.sim.economy.SandboxCreditAdjustment.Rejected -> rejected(adjusted.code)
            is com.rustedwarfare.reforge.core.sim.economy.SandboxCreditAdjustment.Accepted -> {
                context.productionLedger = adjusted.ledger
                val beforeBal = adjusted.change.before.toDoubleOrNull()
                val afterBal = adjusted.change.after.toDoubleOrNull()
                val positiveDelta = if (beforeBal != null && afterBal != null) afterBal - beforeBal else 0.0
                if (positiveDelta.isFinite() && positiveDelta > 0.0) {
                    context.currentStepState.matchTimeline?.recordIncome(player, positiveDelta)
                }
                WorldPrimitiveReceipt(
                    status = SandboxCommandStatus.APPLIED,
                    command = command,
                    stepIndex = stepIndex,
                    credits = adjusted.change,
                )
            }
        }
    }

    private fun applySpawn(
        command: WorldPrimitiveCommand.Spawn,
        stepIndex: Long,
        defaultSubWorldId: String?,
        spawnUnitIdProvider: ((ownerPlayerId: String) -> String)?,
    ): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = code)
        val root = checkNotNull(context.rootScenario)
        val owner = NeutralSeats.normalizeOwnerId(command.ownerPlayerId)
        if (!NeutralSeats.isDeclaredOrSystemOwner(owner, root.players)) return rejected("unknown-owner")
        if (command.neutralGroup != null && !NeutralSeats.isPassive(owner)) return rejected("neutral-group-requires-passive")

        val fallbackWid = defaultSubWorldId ?: root.defaultWorldId
        val targetWid: String
        val regionShape: MapObjectShape?
        val explicitPos: Position?
        when (val placement = command.placement) {
            is SpawnPlacement.Coordinates -> {
                targetWid = placement.worldId ?: fallbackWid
                if (root.subWorld(targetWid) == null) return rejected("unknown-sub-world")
                regionShape = null
                explicitPos = placement.position
            }
            is SpawnPlacement.RegionObject -> {
                when (val resolved = WorldTargetSelector.resolveMapObject(root, placement.ref, fallbackWid)) {
                    is MapObjectResolveResult.Error -> return rejected(resolved.code)
                    is MapObjectResolveResult.Found -> {
                        targetWid = resolved.resolved.worldId
                        regionShape = resolved.resolved.definition.shape
                        explicitPos = null
                    }
                }
            }
        }
        if (context.currentStepState.subWorlds?.get(targetWid)?.frozen == true) return rejected("inactive-sub-world")
        return context.subWorldCoordinator.withMountedSubWorld(targetWid) {
            val id = spawnUnitIdProvider?.invoke(owner) ?: run {
                val seq = Math.incrementExact(context.currentStepState.scriptSpawnSequence)
                context.currentStepState.scriptSpawnSequence = seq
                "script:$owner:${context.currentStepState.stepIndex}:$seq"
            }
            val pos = if (regionShape != null) {
                findLegalRegionSpawnPosition(command, owner, id, regionShape, context.currentStepState)
                    ?: return@withMountedSubWorld rejected("invalid-placement")
            } else {
                checkNotNull(explicitPos)
            }
            val err = validateConcreteSpawn(command, owner, pos, id, context.currentStepState)
            if (err != null) return@withMountedSubWorld rejected(err.code)
            context.subWorldCoordinator.ensureSlotMutableAndMounted(targetWid, wake = true)
            val legacySpawn = SandboxCommand.Spawn(
                typeId = command.typeId,
                position = pos,
                ownerPlayerId = owner,
                heading = command.heading,
                state = command.state,
            )
            val born = UnitRegistration.sandbox(context.currentStepState, checkNotNull(context.currentScenario), legacySpawn, id)
            if (command.height != 0.0) {
                born.height += command.height
                if (command.height > 0) context.currentStepState.ensureMutableScriptSidecar().changeTag(context.currentStepState.slots, born, "physics:descending", true)
            }
            if (command.hpRatio != null) {
                val maxHp = checkNotNull(born.definition.maximumHealth)
                born.health = (maxHp * command.hpRatio).coerceIn(0.0, maxHp)
            }
            if (command.stats.isNotEmpty()) UnitModifiers.apply(context.currentStepState.slots, born, "stat", false, command.stats, stepIndex)
            if (command.tags.isNotEmpty() || command.neutralGroup != null) {
                val sidecar = context.currentStepState.ensureMutableScriptSidecar()
                for (tag in command.tags) sidecar.changeTag(context.currentStepState.slots, born, tag, true)
                if (command.neutralGroup != null) sidecar.setNeutralGroup(born.unitId, command.neutralGroup)
            }
            SubWorldStateMount.syncMounted(context.currentStepState)
            context.pendingEvents += Event("unit-spawned", born.unitId)
            WorldPrimitiveReceipt(
                status = SandboxCommandStatus.APPLIED,
                command = command,
                stepIndex = stepIndex,
                unitId = born.unitId,
                affectedUnitIds = listOf(born.unitId),
            )
        }
    }

    private fun resolveTargets(
        target: TargetSpec,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): SelectorResolveResult {
        val root = checkNotNull(context.rootScenario)
        val fallbackWid = defaultSubWorldId ?: root.defaultWorldId
        return when (target) {
            is TargetSpec.UnitId -> {
                val wid = SubWorldStateMount.findUnitWorldId(context.currentStepState, target.unitId)
                    ?: return SelectorResolveResult.Error("unknown-unit")
                val unit = SubWorldStateMount.findUnit(context.currentStepState, target.unitId)
                    ?: return SelectorResolveResult.Error("unknown-unit")
                SelectorResolveResult.Matched(listOf(SelectedEntity(wid, unit)))
            }
            is TargetSpec.Selector -> WorldTargetSelector.select(
                state = context.currentStepState,
                rootScenario = root,
                selector = target.selector,
                defaultWorldId = fallbackWid,
                randomSource = randomSource,
            )
        }
    }

    private fun applyDestroy(
        command: WorldPrimitiveCommand.Destroy,
        stepIndex: Long,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = code)
        val resolved = when (val r = resolveTargets(command.target, defaultSubWorldId, randomSource)) {
            is SelectorResolveResult.Error -> return rejected(r.code)
            is SelectorResolveResult.Matched -> r.entities
        }
        val affected = ArrayList<String>(resolved.size)
        var singleChange: SandboxUnitChange? = null
        val isSingleUnit = command.target is TargetSpec.UnitId
        for ((wid, targetUnit) in resolved) {
            val res = context.subWorldCoordinator.withMountedSubWorld(wid) {
                context.subWorldCoordinator.ensureSlotMutableAndMounted(wid, wake = false)
                val unit = context.units[targetUnit.unitId] ?: return@withMountedSubWorld "unknown-unit"
                if (!unit.alive || unit.deathPending || unit.reclaimed) return@withMountedSubWorld "inactive-unit"
                if (unit.definition.attachmentModule?.empty == true) return@withMountedSubWorld "unit-unavailable"
                val binding = unit.attachment
                if (binding != null) {
                    val parent = context.units[binding.parentId]
                    if (parent == null || !parent.alive || parent.deathPending || parent.reclaimed) {
                        return@withMountedSubWorld "inactive-unit"
                    }
                }
                val before = unit.health
                val after = before?.let { 0.0 }
                unit.health = after
                if (after == null) unit.destroyedWithoutHealth = true
                unit.sandboxPreservesPositiveAttachmentHealth = false
                if (binding == null) context.combat.processDeath(unit)
                SubWorldStateMount.syncMounted(context.currentStepState)
                singleChange = SandboxUnitChange(unit.unitId, before, after, destroyed = true)
                affected.add(unit.unitId)
                null
            }
            if (res != null && isSingleUnit) return rejected(res)
        }
        return WorldPrimitiveReceipt(
            status = SandboxCommandStatus.APPLIED,
            command = command,
            stepIndex = stepIndex,
            unitId = affected.singleOrNull(),
            affectedUnitIds = Collections.unmodifiableList(affected),
            unitChange = if (affected.size == 1) singleChange else null,
        )
    }

    private fun applyRemove(
        command: WorldPrimitiveCommand.Remove,
        stepIndex: Long,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = code)
        val root = checkNotNull(context.rootScenario)
        val resolved = when (val r = resolveTargets(command.target, defaultSubWorldId, randomSource)) {
            is SelectorResolveResult.Error -> return rejected(r.code)
            is SelectorResolveResult.Matched -> r.entities
        }
        val removed = ArrayList<String>(resolved.size)
        val skipped = ArrayList<String>()
        val isSingleUnit = command.target is TargetSpec.UnitId
        for ((wid, targetUnit) in resolved) {
            val err = context.subWorldCoordinator.withMountedSubWorld(wid) {
                context.subWorldCoordinator.ensureSlotMutableAndMounted(wid, wake = false)
                val unit = context.units[targetUnit.unitId] ?: return@withMountedSubWorld "unknown-unit"
                if (!unit.alive || unit.deathPending || unit.reclaimed) return@withMountedSubWorld "inactive-unit"
                if (unit.attachment != null || unit.carriedBy != null) return@withMountedSubWorld "unit-unavailable"
                val state = context.currentStepState
                if (state.removeProtectionRules.isProtected(unit, root.players, state.scriptSidecar)) {
                    skipped.add(unit.unitId)
                    return@withMountedSubWorld null
                }
                silentlyEraseUnit(state, checkNotNull(context.currentScenario).map, unit)
                SubWorldStateMount.syncMounted(state)
                removed.add(unit.unitId)
                null
            }
            if (err != null && isSingleUnit) return rejected(err)
        }
        return WorldPrimitiveReceipt(
            status = SandboxCommandStatus.APPLIED,
            command = command,
            stepIndex = stepIndex,
            unitId = removed.singleOrNull(),
            affectedUnitIds = Collections.unmodifiableList(removed),
            protectedSkippedCount = skipped.size,
            protectedSkippedUnitIds = Collections.unmodifiableList(skipped),
        )
    }

    private fun silentlyEraseUnit(state: StepState, map: MapDefinition, unit: MutableUnit) {
        val erasedIds = LinkedHashSet<String>(1 + unit.attachmentIds.size)
        erasedIds.add(unit.unitId)
        for (childId in unit.attachmentIds.values) {
            erasedIds.add(childId)
        }
        // Safely release carried passengers so they never retain a dangling `carriedBy`.
        val cargoIds = unit.transportState?.passengerIds?.toList()
        if (cargoIds != null) {
            Transport.onRemoved(unit, state.units, map)
            for (cid in cargoIds) {
                state.units[cid]?.let { state.spatialIndex.relocate(it) }
            }
        }
        var hadBuilding = unit.definition.building != null
        for (id in erasedIds) {
            val target = state.units[id] ?: continue
            if (target.definition.building != null) hadBuilding = true
            state.releaseUnitSlot(target)
            state.movePlanning.cancel(id)
            state.pendingFlowStart.remove(id)
            state.spatialIndex.remove(id)
            state.attachedUnitIds.remove(id)
            state.wreckDeathSteps.remove(id)
            state.scriptSidecar.removeUnit(id)
            state.transferHysteresisLocks.remove(id)
            state.missileTargets = state.missileTargets?.remove(id)
            state.activeBeamsBySource.remove(id)?.let { beamMap ->
                for (i in 0 until beamMap.size) {
                    beamMap.item(i).alive = false
                }
                state.slots.recycleBeamTable(beamMap)
            }
            val ledger = state.productionLedger
            if (ledger != null && ledger.isActive(id)) {
                state.productionLedger = ledger.destroyFactory(id)
            }
            state.units.remove(id)
        }
        // Retire projectiles sourced from or beam-linked to erased units and scrub targeting references.
        for (i in state.projectiles.indices) {
            val p = state.projectiles[i]
            if (p.alive && p.beam && p.sourceUnitId in erasedIds) {
                p.alive = false
            }
        }
        for (other in state.units.values) {
            if (other.transportExit?.previousCarrierId in erasedIds) other.transportExit = null
            if (!other.alive) continue
            if (other.attackCommand?.targetUnitId in erasedIds) other.attackCommand = null
            if (other.tacticalCombatTargetId in erasedIds) other.tacticalCombatTargetId = null
            if (other.sharedWeaponTargetId in erasedIds) other.sharedWeaponTargetId = null
            if (other.combat?.targetId in erasedIds) other.combat?.targetId = null
            other.namedWeaponSlots?.let { slots ->
                for (si in slots.indices) {
                    if (slots[si].targetId in erasedIds) slots[si].targetId = null
                }
            }
        }
        if (hadBuilding) {
            state.buildingTerrain?.let { prev ->
                state.buildingTerrain = BuildingTerrain.fromLive(
                    map,
                    PlayableZoneRuntime.activeUnitsForBuildingTerrain(map, state.units),
                    prev,
                )
            }
        }
        if (state.missileTargets != null) {
            state.missileTargets = MissileTargetIndex.initial(map, state.units.values)
        }
        state.pendingEvents += Event("unit-removed", unit.unitId)
    }

    private fun applyDamage(
        command: WorldPrimitiveCommand.Damage,
        stepIndex: Long,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = code)
        if (!command.amount.isFinite() || command.amount < 0.0) return rejected("invalid-number")
        val root = checkNotNull(context.rootScenario)
        val sourceOwner = command.sourceOwnerId?.let(NeutralSeats::normalizeOwnerId)
        if (sourceOwner != null && !NeutralSeats.isDeclaredOrSystemOwner(sourceOwner, root.players)) {
            return rejected("unknown-owner")
        }
        val resolved = when (val r = resolveTargets(command.target, defaultSubWorldId, randomSource)) {
            is SelectorResolveResult.Error -> return rejected(r.code)
            is SelectorResolveResult.Matched -> r.entities
        }
        val affected = ArrayList<String>(resolved.size)
        var singleChange: SandboxUnitChange? = null
        val isSingleUnit = command.target is TargetSpec.UnitId
        for ((wid, targetUnit) in resolved) {
            val err = context.subWorldCoordinator.withMountedSubWorld(wid) {
                context.subWorldCoordinator.ensureSlotMutableAndMounted(wid, wake = false)
                val unit = context.units[targetUnit.unitId] ?: return@withMountedSubWorld "unknown-unit"
                if (!unit.alive || unit.deathPending || unit.reclaimed) return@withMountedSubWorld "inactive-unit"
                val before = unit.health ?: return@withMountedSubWorld "health-unavailable"
                context.combat.applyPrimitiveDamage(unit, command.amount, sourceOwner)
                SubWorldStateMount.syncMounted(context.currentStepState)
                singleChange = SandboxUnitChange(unit.unitId, before, unit.health, !unit.alive)
                affected.add(unit.unitId)
                null
            }
            if (err != null && isSingleUnit) return rejected(err)
        }
        return WorldPrimitiveReceipt(
            status = SandboxCommandStatus.APPLIED,
            command = command,
            stepIndex = stepIndex,
            unitId = affected.singleOrNull(),
            affectedUnitIds = Collections.unmodifiableList(affected),
            unitChange = if (affected.size == 1) singleChange else null,
        )
    }

    private fun applyHeal(
        command: WorldPrimitiveCommand.Heal,
        stepIndex: Long,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): WorldPrimitiveReceipt {
        if (!command.amount.isFinite() || command.amount < 0.0) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-number")
        }
        return applyHealthDeltaInternal(command, command.target, command.amount, stepIndex, defaultSubWorldId, randomSource)
    }

    private fun applyHealthDelta(
        command: WorldPrimitiveCommand.Health,
        stepIndex: Long,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): WorldPrimitiveReceipt {
        if (!command.amount.isFinite()) {
            return WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = "invalid-signed-number")
        }
        return applyHealthDeltaInternal(command, command.target, command.amount, stepIndex, defaultSubWorldId, randomSource)
    }

    private fun applyHealthDeltaInternal(
        command: WorldPrimitiveCommand,
        target: TargetSpec,
        delta: Double,
        stepIndex: Long,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = code)
        val resolved = when (val r = resolveTargets(target, defaultSubWorldId, randomSource)) {
            is SelectorResolveResult.Error -> return rejected(r.code)
            is SelectorResolveResult.Matched -> r.entities
        }
        val affected = ArrayList<String>(resolved.size)
        var singleChange: SandboxUnitChange? = null
        val isSingleUnit = target is TargetSpec.UnitId
        for ((wid, targetUnit) in resolved) {
            val err = context.subWorldCoordinator.withMountedSubWorld(wid) {
                context.subWorldCoordinator.ensureSlotMutableAndMounted(wid, wake = false)
                val unit = context.units[targetUnit.unitId] ?: return@withMountedSubWorld "unknown-unit"
                if (!unit.alive || unit.deathPending || unit.reclaimed) return@withMountedSubWorld "inactive-unit"
                if (unit.definition.attachmentModule?.empty == true) return@withMountedSubWorld "unit-unavailable"
                val binding = unit.attachment
                if (binding != null) {
                    val parent = context.units[binding.parentId]
                    if (parent == null || !parent.alive || parent.deathPending || parent.reclaimed) {
                        return@withMountedSubWorld "inactive-unit"
                    }
                }
                val before = unit.health ?: return@withMountedSubWorld "health-unavailable"
                val floor = if (unit.effectiveStats?.traits?.invulnerable == true) minOf(before, 1.0) else 0.0
                val after = (before + delta).coerceIn(floor, checkNotNull(unit.effectiveStats?.maxHp ?: unit.definition.maximumHealth))
                unit.health = after
                context.currentStepState.scriptEdges?.health(context.currentStepState, unit, before)
                val destroyed = after == 0.0
                unit.sandboxPreservesPositiveAttachmentHealth = binding != null && after > 0.0 && after < 1.0
                if (binding == null && destroyed) context.combat.processDeath(unit)
                SubWorldStateMount.syncMounted(context.currentStepState)
                singleChange = SandboxUnitChange(unit.unitId, before, after, destroyed)
                affected.add(unit.unitId)
                null
            }
            if (err != null && isSingleUnit) return rejected(err)
        }
        return WorldPrimitiveReceipt(
            status = SandboxCommandStatus.APPLIED,
            command = command,
            stepIndex = stepIndex,
            unitId = affected.singleOrNull(),
            affectedUnitIds = Collections.unmodifiableList(affected),
            unitChange = if (affected.size == 1) singleChange else null,
        )
    }

    private fun applyOwner(
        command: WorldPrimitiveCommand.Owner,
        stepIndex: Long,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = code)
        val root = checkNotNull(context.rootScenario)
        val newOwner = NeutralSeats.normalizeOwnerId(command.ownerPlayerId)
        if (!NeutralSeats.isDeclaredOrSystemOwner(newOwner, root.players)) return rejected("unknown-owner")
        val resolved = when (val r = resolveTargets(command.target, defaultSubWorldId, randomSource)) {
            is SelectorResolveResult.Error -> return rejected(r.code)
            is SelectorResolveResult.Matched -> r.entities
        }
        val affected = ArrayList<String>(resolved.size)
        val isSingleUnit = command.target is TargetSpec.UnitId
        for ((wid, targetUnit) in resolved) {
            val err = context.subWorldCoordinator.withMountedSubWorld(wid) {
                context.subWorldCoordinator.ensureSlotMutableAndMounted(wid, wake = false)
                val unit = context.units[targetUnit.unitId] ?: return@withMountedSubWorld "unknown-unit"
                if (!unit.alive || unit.deathPending || unit.reclaimed) return@withMountedSubWorld "inactive-unit"
                if (unit.attachment != null || unit.carriedBy != null) return@withMountedSubWorld "unit-unavailable"
                NeutralSeats.applyOwnerChangeInState(
                    outerState = context.currentStepState,
                    unitState = context.currentStepState,
                    unit = unit,
                    newOwnerId = newOwner,
                    players = root.players,
                    scenario = root,
                    clearMovementTasks = true,
                )
                SubWorldStateMount.syncMounted(context.currentStepState)
                context.pendingEvents += Event("unit-owner-changed", unit.unitId)
                affected.add(unit.unitId)
                null
            }
            if (err != null && isSingleUnit) return rejected(err)
        }
        return WorldPrimitiveReceipt(
            status = SandboxCommandStatus.APPLIED,
            command = command,
            stepIndex = stepIndex,
            unitId = affected.singleOrNull(),
            affectedUnitIds = Collections.unmodifiableList(affected),
        )
    }

    private fun applyTag(
        command: WorldPrimitiveCommand.Tag,
        stepIndex: Long,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = code)
        val resolved = when (val r = resolveTargets(command.target, defaultSubWorldId, randomSource)) {
            is SelectorResolveResult.Error -> return rejected(r.code)
            is SelectorResolveResult.Matched -> r.entities
        }
        val affected = ArrayList<String>(resolved.size)
        val isSingleUnit = command.target is TargetSpec.UnitId
        for ((wid, targetUnit) in resolved) {
            if (!targetUnit.alive || targetUnit.deathPending || targetUnit.reclaimed) {
                if (isSingleUnit) return rejected("inactive-unit")
                continue
            }
            context.subWorldCoordinator.withMountedSubWorld(wid) {
                context.subWorldCoordinator.ensureSlotMutableAndMounted(wid, wake = false)
                val state = context.currentStepState
                state.ensureMutableScriptSidecar().changeTag(state.slots, state.units.getValue(targetUnit.unitId),
                    command.tagName, command.add)
                SubWorldStateMount.syncMounted(state)
            }
            affected.add(targetUnit.unitId)
        }
        return WorldPrimitiveReceipt(
            status = SandboxCommandStatus.APPLIED,
            command = command,
            stepIndex = stepIndex,
            unitId = affected.singleOrNull(),
            affectedUnitIds = Collections.unmodifiableList(affected),
        )
    }

    private fun applyTeleport(
        command: WorldPrimitiveCommand.Teleport,
        stepIndex: Long,
        defaultSubWorldId: String?,
        randomSource: SelectorRandomSource?,
    ): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = code)
        if (!command.deadzoneTiles.isFinite() || command.deadzoneTiles < 0.0) return rejected("invalid-deadzone")
        val root = checkNotNull(context.rootScenario)
        val state = context.currentStepState
        val defaultWid = defaultSubWorldId ?: root.defaultWorldId
        if (root.subWorld(defaultWid) == null) return rejected("unknown-sub-world")

        val dstWorldId: String
        val dstObjectName: String?
        val dstPoint: Position?
        when (val dst = command.destination) {
            is WorldPrimitiveCommand.TeleportDestination.Coordinates -> {
                dstWorldId = dst.worldId ?: defaultWid
                if (root.subWorld(dstWorldId) == null) return rejected("unknown-sub-world")
                if (!dst.position.x.isFinite() || !dst.position.y.isFinite()) return rejected("invalid-placement")
                dstObjectName = null
                dstPoint = dst.position
            }
            is WorldPrimitiveCommand.TeleportDestination.RegionObject -> {
                when (val resolved = WorldTargetSelector.resolveMapObject(root, dst.ref, defaultWid)) {
                    is MapObjectResolveResult.Error -> return rejected(resolved.code)
                    is MapObjectResolveResult.Found -> {
                        dstWorldId = resolved.resolved.worldId
                        dstObjectName = resolved.resolved.definition.name
                        dstPoint = null
                    }
                }
            }
        }

        if (state.subWorlds?.get(dstWorldId)?.frozen == true) return rejected("inactive-sub-world")
        val queued = linkedMapOf<String, String>()
        var nextSeq = state.pendingTransfers.size.toLong() + 1L
        when (val src = command.source) {
            is WorldPrimitiveCommand.TeleportSource.UnitId -> {
                val srcWorldId = SubWorldStateMount.findUnitWorldId(state, src.unitId) ?: return rejected("unknown-unit")
                if (state.subWorlds?.get(srcWorldId)?.frozen == true) return rejected("inactive-sub-world")
                val unit = SubWorldStateMount.findUnit(state, src.unitId) ?: return rejected("unknown-unit")
                if (!unit.alive || unit.reclaimed || unit.deathPending) return rejected("inactive-unit")
                if (unit.carriedBy != null || unit.attachment != null) return rejected("unit-unavailable")
                state.pendingTransfers.add(
                    PendingUnitTransfer(
                        requestSequence = nextSeq++,
                        unitId = unit.unitId,
                        sourceWorldId = srcWorldId,
                        sourceObjectName = null,
                        targetWorldId = dstWorldId,
                        targetObjectName = dstObjectName,
                        targetPoint = dstPoint,
                        deadzoneTiles = command.deadzoneTiles,
                        respectSourceHysteresis = false,
                    ),
                )
                queued[unit.unitId] = dstWorldId
            }
            is WorldPrimitiveCommand.TeleportSource.RegionObject -> {
                val resolvedSrc = when (val r = WorldTargetSelector.resolveMapObject(root, src.ref, defaultWid)) {
                    is MapObjectResolveResult.Error -> return rejected(r.code)
                    is MapObjectResolveResult.Found -> r.resolved
                }
                val srcWorldId = resolvedSrc.worldId
                if (state.subWorlds?.get(srcWorldId)?.frozen == true) return rejected("inactive-sub-world")
                val srcObj = resolvedSrc.definition
                val srcUnits = if (state.subWorlds == null) {
                    state.units
                } else {
                    SubWorldStateMount.syncMounted(state)
                    checkNotNull(state.subWorlds)[srcWorldId]?.state?.units ?: emptyMap()
                }
                for (unit in srcUnits.values) {
                    if (!unit.alive || unit.reclaimed || unit.deathPending ||
                        unit.carriedBy != null || unit.attachment != null
                    ) continue
                    if (!srcObj.shape.containsPoint(unit.position.x, unit.position.y)) continue
                    if (EndOfTickTransferMailbox.isLockedForRegion(state, unit.unitId, srcWorldId, src.ref.objectName)) {
                        state.totalHysteresisSkips++
                        continue
                    }
                    state.pendingTransfers.add(
                        PendingUnitTransfer(
                            requestSequence = nextSeq++,
                            unitId = unit.unitId,
                            sourceWorldId = srcWorldId,
                            sourceObjectName = src.ref.objectName,
                            targetWorldId = dstWorldId,
                            targetObjectName = dstObjectName,
                            targetPoint = dstPoint,
                            deadzoneTiles = command.deadzoneTiles,
                            respectSourceHysteresis = true,
                        ),
                    )
                    queued[unit.unitId] = dstWorldId
                }
            }
            is WorldPrimitiveCommand.TeleportSource.Selector -> {
                val matched = when (val r = WorldTargetSelector.select(state, root, src.selector, defaultWid, randomSource)) {
                    is SelectorResolveResult.Error -> return rejected(r.code)
                    is SelectorResolveResult.Matched -> r.entities
                }
                val srcObjName = src.selector.inObject?.objectName
                for ((srcWorldId, unit) in matched) {
                    state.pendingTransfers.add(
                        PendingUnitTransfer(
                            requestSequence = nextSeq++,
                            unitId = unit.unitId,
                            sourceWorldId = srcWorldId,
                            sourceObjectName = srcObjName,
                            targetWorldId = dstWorldId,
                            targetObjectName = dstObjectName,
                            targetPoint = dstPoint,
                            deadzoneTiles = command.deadzoneTiles,
                            respectSourceHysteresis = false,
                        ),
                    )
                    queued[unit.unitId] = dstWorldId
                }
            }
        }
        return WorldPrimitiveReceipt(
            status = SandboxCommandStatus.APPLIED,
            command = command,
            stepIndex = stepIndex,
            unitId = queued.keys.singleOrNull(),
            affectedUnitIds = Collections.unmodifiableList(queued.keys.toList()),
            generated = Collections.unmodifiableMap(queued),
        )
    }

    private fun applyZone(
        command: WorldPrimitiveCommand.Zone,
        stepIndex: Long,
        defaultSubWorldId: String?,
    ): WorldPrimitiveReceipt {
        fun rejected(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, command, stepIndex, code = code)
        val root = checkNotNull(context.rootScenario)
        val fallbackWid = defaultSubWorldId ?: root.defaultWorldId
        val resolved = when (val r = WorldTargetSelector.resolveMapObject(root, command.ref, fallbackWid)) {
            is MapObjectResolveResult.Error -> return rejected(r.code)
            is MapObjectResolveResult.Found -> r.resolved
        }
        if (!com.rustedwarfare.reforge.core.content.PlayableZoneMask.isSupportedZoneShape(resolved.definition.shape)) {
            return rejected("invalid-zone-shape")
        }
        if (context.currentStepState.subWorlds?.get(resolved.worldId)?.frozen == true) return rejected("inactive-sub-world")
        context.currentStepState.pendingZoneMutations.add(
            PendingZoneMutation(
                worldId = resolved.worldId,
                objectName = command.ref.objectName,
                unlock = command.unlock,
            ),
        )
        return WorldPrimitiveReceipt(
            status = SandboxCommandStatus.APPLIED,
            command = command,
            stepIndex = stepIndex,
            unitId = "${resolved.worldId}:${command.ref.objectName}",
        )
    }

    private fun applyProtectRemove(
        command: WorldPrimitiveCommand.ProtectRemove,
        stepIndex: Long,
    ): WorldPrimitiveReceipt {
        val rules = context.currentStepState.ensureMutableRemoveProtectionRules()
        if (command.add) {
            rules.add(checkNotNull(command.predicate))
        } else {
            rules.clear(command.predicate)
        }
        return WorldPrimitiveReceipt(
            status = SandboxCommandStatus.APPLIED,
            command = command,
            stepIndex = stepIndex,
        )
    }
}
