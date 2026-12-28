package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.content.canConstruct
import java.security.MessageDigest
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Player-level blueprint placement, cancellation, builder expedition, and destroyed-building
 * rebuild command handler extracted from [CommandDispatcher].
 */
internal class PlayerBlueprintCommandHandler(
    private val context: SimulationContext,
    private val dispatcher: CommandDispatcher,
) {
    fun isPlayerBlueprintAction(action: Action): Boolean =
        action is PlaceBlueprintAction ||
            action is CancelBlueprintAction ||
            action is ExpediteBlueprintAction ||
            action is RebuildDestroyedAction ||
            action is EraseDestroyedRecordAction

    fun validateEnvelope(action: Action): SimulationError? = when (action) {
        is PlaceBlueprintAction -> {
            if (action.placements.isEmpty()) {
                SimulationError("empty-blueprint-batch", "At least one blueprint placement is required")
            } else if (action.placements.size > MAX_BLUEPRINTS_PER_ACTION) {
                SimulationError("blueprint-batch-too-large", "Blueprint batch exceeds maximum size $MAX_BLUEPRINTS_PER_ACTION")
            } else if (action.placements.any { !it.target.x.isFinite() || !it.target.y.isFinite() }) {
                SimulationError("invalid-target", "Blueprint target coordinates must be finite")
            } else {
                null
            }
        }
        is CancelBlueprintAction -> {
            val hasArea = action.areaMin != null || action.areaMax != null
            if (hasArea && (action.areaMin == null || action.areaMax == null ||
                    !action.areaMin.x.isFinite() || !action.areaMin.y.isFinite() ||
                    !action.areaMax.x.isFinite() || !action.areaMax.y.isFinite())
            ) {
                SimulationError("invalid-area", "Cancel area bounds must both be supplied and finite")
            } else if (action.blueprintIds.isEmpty() && !hasArea) {
                SimulationError("invalid-blueprint-cancel", "Supply blueprint IDs or a cancel area")
            } else {
                null
            }
        }
        is ExpediteBlueprintAction -> {
            if (action.blueprintId.isBlank()) {
                SimulationError("invalid-blueprint-id", "Blueprint ID must not be blank")
            } else if (action.builderUnitIds.isEmpty()) {
                SimulationError("no-eligible-builder", "At least one builder unit ID is required")
            } else {
                null
            }
        }
        is RebuildDestroyedAction -> {
            val hasArea = action.areaMin != null || action.areaMax != null
            if (hasArea && (action.areaMin == null || action.areaMax == null ||
                    !action.areaMin.x.isFinite() || !action.areaMin.y.isFinite() ||
                    !action.areaMax.x.isFinite() || !action.areaMax.y.isFinite())
            ) {
                SimulationError("invalid-area", "Rebuild area bounds must both be supplied and finite")
            } else if (action.recordIds.isEmpty() && !hasArea) {
                SimulationError("invalid-rebuild-request", "Supply destroyed record IDs or a rebuild area")
            } else {
                null
            }
        }
        is EraseDestroyedRecordAction -> {
            val hasArea = action.areaMin != null || action.areaMax != null
            if (hasArea && (action.areaMin == null || action.areaMax == null ||
                    !action.areaMin.x.isFinite() || !action.areaMin.y.isFinite() ||
                    !action.areaMax.x.isFinite() || !action.areaMax.y.isFinite())
            ) {
                SimulationError("invalid-area", "Erase area bounds must both be supplied and finite")
            } else if (action.recordIds.isEmpty() && !hasArea) {
                SimulationError("invalid-erase-destroyed-request", "Supply destroyed record IDs or an erase area")
            } else {
                null
            }
        }
        else -> null
    }

    fun apply(
        action: Action,
        actor: Player,
        currentScenario: Scenario,
        stepState: StepState,
    ): ActionResult = when (action) {
        is PlaceBlueprintAction -> applyPlaceBlueprintAction(action, actor.playerId, currentScenario, stepState)
        is CancelBlueprintAction -> applyCancelBlueprintAction(action, actor.playerId, stepState)
        is ExpediteBlueprintAction -> applyExpediteBlueprintAction(action, actor.playerId, currentScenario, stepState)
        is RebuildDestroyedAction -> applyRebuildDestroyedAction(action, actor.playerId, currentScenario, stepState)
        is EraseDestroyedRecordAction -> applyEraseDestroyedRecordAction(action, actor.playerId, stepState)
        else -> error("Unexpected player blueprint action: $action")
    }

    private fun collectOccupiedCellsForBlueprintValidation(
        ownerPlayerId: String,
        currentScenario: Scenario,
        stepState: StepState,
    ): MutableSet<Pair<Int, Int>> {
        val occupied = HashSet<Pair<Int, Int>>(64)
        val map = currentScenario.map
        val defs = currentScenario.unitDefinitions
        // 1. Currently visible live buildings (includes newly placed own sites before next buildingKnowledge commit)
        for (u in stepState.units.values) {
            if (!u.alive || u.carriedBy != null || u.attachment != null) continue
            if (u.definition.building == null) continue
            if (!context.matchRules.isVisibleTo(ownerPlayerId, u.position, u.nativeTransportPlacement)) continue
            occupied.addAll(ConstructionBlueprintPool.footprintCells(map, u.position, u.definition))
        }
        // 2. Existing own blueprints in the global pool
        for (bp in stepState.blueprintPool.forOwner(ownerPlayerId)) {
            val bpDef = defs[bp.desiredTypeId] ?: defs[bp.rootTypeId] ?: continue
            val bpRootDef = defs[bp.rootTypeId]
            occupied.addAll(ConstructionBlueprintPool.blueprintFootprintCells(map, bp.position, bpDef, bpRootDef))
        }
        // 3. Existing own queued BUILD tasks (legacy BuildAction or expedited blueprint tasks)
        for (u in stepState.units.values) {
            if (!u.alive || u.ownerPlayerId != ownerPlayerId || u.tasks.isEmpty()) continue
            for (t in u.tasks) {
                if (t.kind != UnitTaskKind.BUILD) continue
                val bType = t.buildingTypeId ?: continue
                val bDef = defs[bType] ?: continue
                if (bDef.building == null) continue
                val pos = t.snappedBuildPosition(defs) ?: t.target ?: continue
                occupied.addAll(ConstructionBlueprintPool.footprintCells(map, pos, bDef))
            }
        }
        return occupied
    }

    private fun applyPlaceBlueprintAction(
        action: PlaceBlueprintAction,
        ownerPlayerId: String,
        currentScenario: Scenario,
        stepState: StepState,
    ): ActionResult {
        val map = currentScenario.map
        val defs = currentScenario.unitDefinitions
        val knowledge = context.knowledgeStores?.get(ownerPlayerId)?.snapshot(context.world)
        val authorizedBuildings = context.buildingKnowledge[ownerPlayerId]
        val occupied = collectOccupiedCellsForBlueprintValidation(ownerPlayerId, currentScenario, stepState)
        val acceptedEntries = ArrayList<ValidatedBlueprintEntry>(action.placements.size)
        val acceptedCells = HashSet<Pair<Int, Int>>()
        var firstError: SimulationError? = null

        for (i in 0 until action.placements.size) {
            val req = action.placements[i]
            val def = defs[req.desiredTypeId]
            if (def == null || def.building == null) {
                if (firstError == null) firstError = SimulationError("invalid-blueprint-type", "Unknown or non-building type '${req.desiredTypeId}'")
                continue
            }
            if ((def.nuclearSilo != null || def.rules?.construction?.noNuke == true) && !currentScenario.nukesEnabled) {
                if (firstError == null) firstError = SimulationError("nukes-disabled", "Nuclear silos are disabled in this match")
                continue
            }
            if (stepState.dynamicRules.isBuildForbidden(ownerPlayerId, req.desiredTypeId)) {
                if (firstError == null) firstError = SimulationError("build-forbidden", "Construction of '${req.desiredTypeId}' is forbidden by match rules")
                continue
            }
            val chain = ConstructionBlueprintPool.deriveUpgradeChainFromRoot(req.desiredTypeId, defs)
            if (chain.isEmpty()) {
                if (firstError == null) firstError = SimulationError("invalid-blueprint-type", "Building '${req.desiredTypeId}' has no buildable predecessor")
                continue
            }
            val snapped = ConstructionPlacement.snap(req.target, def.building.anchor)
            val rootDef = defs[chain.first()]
            val denial = ModBuildOrders.blueprint(context, currentScenario, ownerPlayerId, def, snapped)
                ?: rootDef?.takeIf { it !== def }?.let { ModBuildOrders.blueprint(context, currentScenario, ownerPlayerId, it, snapped) }
            if (denial != null) {
                if (firstError == null) firstError = denial
                continue
            }
            val invalid = ConstructionBlueprintPool.isKnownPlacementInvalid(map, snapped, def, knowledge, authorizedBuildings) ||
                (rootDef != null && rootDef !== def &&
                    ConstructionBlueprintPool.isKnownPlacementInvalid(map, snapped, rootDef, knowledge, authorizedBuildings))
            if (invalid) {
                if (firstError == null) firstError = SimulationError("blueprint-placement-blocked", "Blueprint location is blocked by known terrain or buildings")
                continue
            }
            val cells = ConstructionBlueprintPool.blueprintFootprintCells(map, snapped, def, rootDef)
            if (cells.isEmpty() || cells.any { it in occupied }) {
                if (firstError == null) firstError = SimulationError("blueprint-placement-blocked", "Blueprint overlaps an existing building or blueprint")
                continue
            }
            occupied.addAll(cells)
            acceptedCells.addAll(cells)
            acceptedEntries.add(
                ValidatedBlueprintEntry(
                    position = snapped,
                    desiredTypeId = req.desiredTypeId,
                    upgradeChainFromRoot = chain,
                    recruitmentScope = req.recruitmentScope,
                ),
            )
        }

        if (acceptedEntries.isEmpty()) {
            val err = firstError ?: SimulationError("blueprint-placement-blocked", "No blueprint placement was valid")
            return dispatcher.reject(action, err.code, err.message)
        }
        val (nextPool, created) = stepState.blueprintPool.addAll(
            ownerPlayerId = ownerPlayerId,
            entries = acceptedEntries,
            createdAtStep = context.currentRecordingStepIndex,
        )
        stepState.blueprintPool = nextPool
        if (stepState.destroyedBuildingLog.hasOwner(ownerPlayerId)) {
            stepState.destroyedBuildingLog = stepState.destroyedBuildingLog.removeOverlappingCells(
                ownerPlayerId,
                acceptedCells,
                map,
                defs,
            )
        }
        val events = created.map { Event("blueprint-placed", it.blueprintId) }
        return ActionResult.Accepted(action.actionId, events)
    }

    private fun applyCancelBlueprintAction(
        action: CancelBlueprintAction,
        ownerPlayerId: String,
        stepState: StepState,
    ): ActionResult {
        var pool = stepState.blueprintPool
        val removed = ArrayList<ConstructionBlueprint>()
        if (action.blueprintIds.isNotEmpty()) {
            val (next, byIdRemoved) = pool.removeByIds(ownerPlayerId, action.blueprintIds)
            pool = next
            removed.addAll(byIdRemoved)
        }
        if (action.areaMin != null && action.areaMax != null) {
            val (next, areaRemoved) = pool.removeInArea(
                ownerPlayerId,
                action.areaMin.x,
                action.areaMin.y,
                action.areaMax.x,
                action.areaMax.y,
            )
            pool = next
            removed.addAll(areaRemoved)
        }
        stepState.blueprintPool = pool
        if (removed.isNotEmpty()) {
            val removedIds = removed.mapTo(HashSet(removed.size * 2)) { it.blueprintId }
            context.clearBuilderBlueprintTasks(stepState, ownerPlayerId, removedIds)
        }
        val events = removed.map { Event("blueprint-cancelled", it.blueprintId) }
        return ActionResult.Accepted(action.actionId, events)
    }

    private fun applyExpediteBlueprintAction(
        action: ExpediteBlueprintAction,
        ownerPlayerId: String,
        currentScenario: Scenario,
        stepState: StepState,
    ): ActionResult {
        // Never reveal whether another player owns a blueprint ID (uniform unknown-blueprint rejection).
        val bp = stepState.blueprintPool.get(action.blueprintId)?.takeIf { it.ownerPlayerId == ownerPlayerId }
            ?: return dispatcher.reject(action, "unknown-blueprint", "Unknown blueprint '${action.blueprintId}'")
        val defs = currentScenario.unitDefinitions
        val usedNonces = stepState.buildingWork.nonces[ownerPlayerId].orEmpty()
        val assigned = ArrayList<Pair<MutableUnit, String>>()
        val seenBuilders = HashSet<String>(action.builderUnitIds.size * 2)
        for (builderId in action.builderUnitIds) {
            if (!seenBuilders.add(builderId)) continue
            val builder = stepState.units[builderId] ?: continue
            if (!builder.alive || builder.ownerPlayerId != ownerPlayerId ||
                builder.carriedBy != null || builder.attachment != null || !BuildingWork.isReady(builder)
            ) continue
            if (builder.definition.builder == null) continue
            var bestForm: String? = null
            for (ci in bp.upgradeChainFromRoot.lastIndex downTo 0) {
                val candidateType = bp.upgradeChainFromRoot[ci]
                val candidateDef = defs[candidateType] ?: continue
                if (builder.definition.canConstruct(candidateDef) &&
                    ModBuildOrders.denied(stepState, currentScenario, builder, candidateType) == null &&
                    PlacementRuleEvaluator.check(context, currentScenario, ownerPlayerId, candidateDef, bp.position) == null) {
                    bestForm = candidateType
                    break
                }
            }
            if (bestForm != null) {
                assigned.add(builder to bestForm)
            }
        }
        if (assigned.isEmpty()) {
            return dispatcher.reject(action, "no-eligible-builder", "No eligible builder can construct blueprint '${action.blueprintId}'")
        }
        val assignedNonces = HashSet<String>(assigned.size * 2)
        val events = ArrayList<Event>(assigned.size + 1)
        var anyQueued = false
        for ((builder, buildTypeId) in assigned) {
            val queueFull = action.append && builder.taskQueue.size == 29
            val nonce = deterministicBlueprintNonce(bp.blueprintId, builder.unitId, action.actionId, usedNonces, assignedNonces)
            assignedNonces.add(nonce)
            if (!action.append || builder.tasks.isEmpty()) {
                stepState.movePlanning.cancel(builder.unitId)
                stepState.pendingFlowStart.remove(builder.unitId)
                if (!action.append) {
                    dispatcher.clearQueuedTaskGroupsForUnit(builder, stepState)
                    builder.taskQueue = UnitTaskQueue()
                }
                builder.attackCommand = null
                builder.tacticalCombatTargetId = null
                builder.lastAttackPathAttemptStep = null
                builder.bomberApproach = null
                builder.cancelRoute(clearRequested = true)
                builder.constructionElapsed = 0f
                builder.constructionWorking = false
            }
            builder.holdPosition = false
            builder.autoRecruitCooldownUntilStep = -1L
            builder.resetTouchdownYieldWait()
            builder.taskQueue = builder.taskQueue.append(
                UnitTask(
                    kind = UnitTaskKind.BUILD,
                    actionId = action.actionId,
                    target = bp.position,
                    atStep = action.atStep,
                    buildingTypeId = buildTypeId,
                    buildingNonce = nonce,
                    blueprintId = bp.blueprintId,
                ),
            )
            stepState.landingOccupancy.update(builder)
            if (queueFull) {
                events.add(Event("construction-queue-full", builder.unitId))
            } else {
                anyQueued = true
            }
        }
        if (anyQueued) {
            events.add(0, Event("blueprint-expedited", bp.blueprintId))
        }
        return ActionResult.Accepted(action.actionId, events)
    }

    private fun applyRebuildDestroyedAction(
        action: RebuildDestroyedAction,
        ownerPlayerId: String,
        currentScenario: Scenario,
        stepState: StepState,
    ): ActionResult {
        val ownWrecks = stepState.destroyedBuildingLog.forOwner(ownerPlayerId)
        if (ownWrecks.isEmpty()) {
            return dispatcher.reject(action, "rebuild-unavailable", "No destroyed building records are available")
        }
        val loX = if (action.areaMin != null && action.areaMax != null) minOf(action.areaMin.x, action.areaMax.x) else Double.NaN
        val hiX = if (action.areaMin != null && action.areaMax != null) maxOf(action.areaMin.x, action.areaMax.x) else Double.NaN
        val loY = if (action.areaMin != null && action.areaMax != null) minOf(action.areaMin.y, action.areaMax.y) else Double.NaN
        val hiY = if (action.areaMin != null && action.areaMax != null) maxOf(action.areaMin.y, action.areaMax.y) else Double.NaN
        val hasArea = action.areaMin != null && action.areaMax != null

        val matched = ArrayList<DestroyedBuildingRecord>()
        for (i in 0 until ownWrecks.size) {
            val rec = ownWrecks[i]
            val byId = rec.recordId in action.recordIds
            val byArea = hasArea && rec.position.x in loX..hiX && rec.position.y in loY..hiY
            if (byId || byArea) matched.add(rec)
        }
        if (matched.isEmpty()) {
            return dispatcher.reject(action, "rebuild-unavailable", "No matching destroyed buildings found")
        }

        val map = currentScenario.map
        val defs = currentScenario.unitDefinitions
        val knowledge = context.knowledgeStores?.get(ownerPlayerId)?.snapshot(context.world)
        val authorizedBuildings = context.buildingKnowledge[ownerPlayerId]
        val occupied = collectOccupiedCellsForBlueprintValidation(ownerPlayerId, currentScenario, stepState)
        val entries = ArrayList<ValidatedBlueprintEntry>(matched.size)
        val consumedRecordIds = HashSet<String>(matched.size * 2)

        for (i in 0 until matched.size) {
            val rec = matched[i]
            val fullChain = ConstructionBlueprintPool.deriveUpgradeChainFromRoot(rec.typeId, defs)
            if (fullChain.isEmpty()) continue
            val targetTypeId = if (action.forceBaseTier) fullChain.first() else rec.typeId
            val targetChain = if (action.forceBaseTier) listOf(fullChain.first()) else fullChain
            val def = defs[targetTypeId] ?: continue
            if (def.building == null) continue
            if ((def.nuclearSilo != null || def.rules?.construction?.noNuke == true) && !currentScenario.nukesEnabled) continue
            if (targetChain.any { stepState.dynamicRules.isBuildForbidden(ownerPlayerId, it) }) continue
            val snapped = ConstructionPlacement.snap(rec.position, def.building.anchor)
            val rootDef = defs[targetChain.first()]
            if (ModBuildOrders.blueprint(context, currentScenario, ownerPlayerId, def, snapped) != null ||
                rootDef != null && rootDef !== def &&
                ModBuildOrders.blueprint(context, currentScenario, ownerPlayerId, rootDef, snapped) != null) continue
            val invalid = ConstructionBlueprintPool.isKnownPlacementInvalid(map, snapped, def, knowledge, authorizedBuildings) ||
                (rootDef != null && rootDef !== def &&
                    ConstructionBlueprintPool.isKnownPlacementInvalid(map, snapped, rootDef, knowledge, authorizedBuildings))
            if (invalid) continue
            val cells = ConstructionBlueprintPool.blueprintFootprintCells(map, snapped, def, rootDef)
            if (cells.isEmpty() || cells.any { it in occupied }) continue
            occupied.addAll(cells)
            consumedRecordIds.add(rec.recordId)
            entries.add(
                ValidatedBlueprintEntry(
                    position = snapped,
                    desiredTypeId = targetTypeId,
                    upgradeChainFromRoot = targetChain,
                    recruitmentScope = BlueprintRecruitmentScope.GLOBAL_PLAN,
                ),
            )
        }

        if (entries.isEmpty()) {
            return dispatcher.reject(action, "rebuild-unavailable", "No matched destroyed building can be legally rebuilt")
        }
        val (nextPool, created) = stepState.blueprintPool.addAll(
            ownerPlayerId = ownerPlayerId,
            entries = entries,
            createdAtStep = context.currentRecordingStepIndex,
        )
        stepState.blueprintPool = nextPool
        val (nextLog, _) = stepState.destroyedBuildingLog.removeByIds(ownerPlayerId, consumedRecordIds)
        stepState.destroyedBuildingLog = nextLog
        val events = created.map { Event("blueprint-placed", it.blueprintId) }
        return ActionResult.Accepted(action.actionId, events)
    }

    private fun applyEraseDestroyedRecordAction(
        action: EraseDestroyedRecordAction,
        ownerPlayerId: String,
        stepState: StepState,
    ): ActionResult {
        var log = stepState.destroyedBuildingLog
        val removed = ArrayList<DestroyedBuildingRecord>()
        if (action.recordIds.isNotEmpty()) {
            val (next, byIdRemoved) = log.removeByIds(ownerPlayerId, action.recordIds)
            log = next
            removed.addAll(byIdRemoved)
        }
        if (action.areaMin != null && action.areaMax != null) {
            val (next, areaRemoved) = log.removeInArea(
                ownerPlayerId,
                action.areaMin.x,
                action.areaMin.y,
                action.areaMax.x,
                action.areaMax.y,
            )
            log = next
            removed.addAll(areaRemoved)
        }
        if (removed.isEmpty()) {
            // Uniform rejection without leaking whether another player owns any supplied record ID.
            return dispatcher.reject(action, "destroyed-record-not-found", "No matching destroyed building records found")
        }
        stepState.destroyedBuildingLog = log
        val events = removed.map { Event("destroyed-record-erased", it.recordId) }
        return ActionResult.Accepted(action.actionId, events)
    }

    private fun deterministicBlueprintNonce(
        blueprintId: String,
        builderUnitId: String,
        actionId: String,
        usedNonces: Set<String>,
        batchNonces: Set<String>,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        var salt = 0
        while (true) {
            md.reset()
            val seed = if (salt == 0) "$blueprintId|$builderUnitId|$actionId" else "$blueprintId|$builderUnitId|$actionId|$salt"
            val digest = md.digest(seed.toByteArray(Charsets.UTF_8))
            val chars = CharArray(32)
            for (i in 0 until 16) {
                val v = digest[i].toInt() and 0xFF
                chars[i * 2] = HEX_DIGITS[v ushr 4]
                chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
            }
            val candidate = String(chars)
            if (candidate !in usedNonces && candidate !in batchNonces) return candidate
            salt++
        }
    }

    private companion object {
        const val MAX_BLUEPRINTS_PER_ACTION: Int = 256
        val HEX_DIGITS: CharArray = "0123456789abcdef".toCharArray()
    }
}
