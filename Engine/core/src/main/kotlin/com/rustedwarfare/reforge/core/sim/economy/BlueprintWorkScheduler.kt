package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import java.security.MessageDigest
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Deterministic heterogeneous multi-builder construction work scheduler & touchdown friendly-yield
 * coordinator (`ENG-P024-005` / `ENG-P025-004` / `ADR-020`).
 *
 * Key invariants:
 * - Zero hardcoded unit IDs: derives `targetBuilders = clamp(round(effectiveSeconds / 8s), 1, 4)`
 *   from content `siteConstruction.rate`, price, and `techLevel`, and derives builder capabilities
 *   solely via [UnitDefinition.canConstruct] / [OrdinaryUpgrades.canContinueTarget].
 * - Unified scheduling over both pending construction blueprints (`blueprintPool`) and landed
 *   unfinished own buildings (`!BuildingWork.isReady(unit)`), never auto-recruiting idle builders
 *   to repair already-completed damaged units or buildings.
 * - 4-phase deterministic assignment:
 *   1. High-tier direct builders claim one nearest unclaimed high-tier blueprint first;
 *   2. Fan out across all 0-worker reachable sites (blueprints + landed unfinished buildings);
 *   3. Fill sites below `targetBuilders` by `(dist + 32) / deficitRatio`;
 *   4. Load-balance remaining surplus idle builders across all unfinished sites (light <= 3,
 *      medium <= 4, heavy <= `targetBuilders + 3`) by remaining workload per worker & distance.
 * - Strictly honors two recruitment radius tiers (`DIRECT_BUILDER = 1000px`, `GLOBAL_PLAN = 2600px`)
 *   and NEVER recruits builders on `Guard`, `Patrol`, non-empty manual queues, `HoldPosition`, or
 *   within the post-manual-withdrawal cooldown window.
 * - Delegates short-distance idle-friendly touchdown yielding to [BlueprintTouchdownYielder]
 *   with zero modifications to `core/navigation`.
 */
internal class BlueprintWorkScheduler(private val context: SimulationContext) {
    private val touchdownYielder = BlueprintTouchdownYielder(context)

    fun scheduleStep(input: Scenario, stepIndex: Long) {
        val state = context.currentStepState
        val pool = state.blueprintPool
        val poolChanged = state.lastScheduledBlueprintRevision != pool.revision

        // Run whenever blueprint pool revision changed or on periodic cadence (every 4 ticks)
        // so newly freed builders pick up blueprints and landed unfinished buildings promptly
        // with negligible per-step overhead.
        if (!poolChanged && stepIndex > 0L && (stepIndex % SCHEDULE_CADENCE_STEPS) != 0L) {
            return
        }
        state.lastScheduledBlueprintRevision = pool.revision

        var hasLocalPlayer = false
        for (pi in 0 until input.players.size) {
            if (input.players[pi].control == PlayerControl.LOCAL) {
                hasLocalPlayer = true
                break
            }
        }
        if (pool.isEmpty() && !hasLocalPlayer) return

        var unfinishedByOwner: HashMap<String, ArrayList<MutableUnit>>? = null
        if (hasLocalPlayer) {
            for (unit in state.units.values) {
                if (!unit.alive || unit.reclaimed || unit.carriedBy != null || unit.attachment != null) continue
                if (unit.definition.building == null || unit.definition.siteConstruction == null) continue
                if (unit.health == null || BuildingWork.isReady(unit)) continue
                val mapByOwner = unfinishedByOwner ?: HashMap<String, ArrayList<MutableUnit>>(4).also { unfinishedByOwner = it }
                mapByOwner.getOrPut(unit.ownerPlayerId) { ArrayList(4) }.add(unit)
            }
        }
        if (pool.isEmpty() && unfinishedByOwner == null) return

        val defs = input.unitDefinitions
        val map = input.map

        for (pi in 0 until input.players.size) {
            val player = input.players[pi]
            if (!player.control.isCommandCapable) continue
            val playerId = player.playerId
            val blueprints = if (pool.hasOwner(playerId)) pool.forOwner(playerId) else emptyList()
            // AI controllers manage assistance on their own legacy BuildAction foundations via
            // AiConstructionDispatcher.assistUnfinishedFoundations (preserving AI expansion budgets);
            // BlueprintWorkScheduler still schedules any blueprints placed by AI into blueprintPool.
            val unfinishedSites = if (player.control == PlayerControl.LOCAL) {
                unfinishedByOwner?.get(playerId).orEmpty()
            } else {
                emptyList()
            }
            if (blueprints.isEmpty() && unfinishedSites.isEmpty()) continue
            if (context.matchRules.isPlayerEliminated(playerId)) continue
            scheduleForPlayer(state, input, map, defs, playerId, blueprints, unfinishedSites, stepIndex)
        }
    }

    private class BuilderCandidate(
        val unit: MutableUnit,
        val movementType: MovementType,
        val col: Int,
        val row: Int,
        val baseWorkRange: Double,
    )

    private class WorkSlot(
        val blueprint: ConstructionBlueprint?,
        val siteUnit: MutableUnit?,
        val siteKey: String,
        val sortOrder: Long,
        val position: Position,
        val targetBuilders: Int,
        val maxBuilders: Int,
        val baseSeconds: Double,
        val remainingSeconds: Double,
        val centerCol: Int,
        val centerRow: Int,
        val isWaterFoundation: Boolean,
        val recruitRadiusSq: Double,
        var assignedCount: Int,
    )

    private class MatchOption(
        val builderIdx: Int,
        val slotIdx: Int,
        val buildTypeId: String?,
        val tierIndex: Int,
        val distSq: Double,
    )

    private class AutoAssignedBuilder(
        val candidate: BuilderCandidate,
        val sourceSiteKey: String,
    )

    private fun scheduleForPlayer(
        state: StepState,
        input: Scenario,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        playerId: String,
        blueprints: List<ConstructionBlueprint>,
        unfinishedSites: List<MutableUnit>,
        stepIndex: Long,
    ) {
        val assignedBlueprintCounts = HashMap<String, Int>(blueprints.size * 2)
        val assignedSiteCounts = HashMap<String, Int>(unfinishedSites.size * 2)
        val idleBuilders = ArrayList<BuilderCandidate>()
        val autoAssignedBuilders = ArrayList<AutoAssignedBuilder>()
        collectPlayerBuildersAndClaims(
            state = state,
            map = map,
            playerId = playerId,
            stepIndex = stepIndex,
            assignedBlueprintCounts = assignedBlueprintCounts,
            assignedSiteCounts = assignedSiteCounts,
            idleBuilders = idleBuilders,
            autoAssignedBuilders = autoAssignedBuilders,
        )
        if (idleBuilders.isEmpty() && autoAssignedBuilders.isEmpty()) return
        idleBuilders.sortBy { it.unit.unitId }
        autoAssignedBuilders.sortBy { it.candidate.unit.unitId }

        val slots = buildPlayerWorkSlots(
            map = map,
            defs = defs,
            blueprints = blueprints,
            unfinishedSites = unfinishedSites,
            assignedBlueprintCounts = assignedBlueprintCounts,
            assignedSiteCounts = assignedSiteCounts,
        )
        if (slots.isEmpty()) return

        val builderAssigned = BooleanArray(idleBuilders.size)
        val optionsByBuilder = Array<MutableList<MatchOption>>(idleBuilders.size) { ArrayList(4) }
        val usedNonces = state.buildingWork.nonces[playerId].orEmpty()
        val batchNonces = HashSet<String>((idleBuilders.size + autoAssignedBuilders.size) * 2)

        for (bi in 0 until idleBuilders.size) {
            val cand = idleBuilders[bi]
            val terrain = if (cand.movementType == MovementType.AIR || cand.movementType == MovementType.NONE) {
                null
            } else {
                context.planningTerrainFor(cand.unit, map, cand.movementType)
            }
            for (si in 0 until slots.size) {
                evaluateLegalOption(cand, bi, si, slots[si], terrain, defs, input, map)?.let { optionsByBuilder[bi].add(it) }
            }
        }

        val dispatch: (MatchOption) -> Unit = { option ->
            val cand = idleBuilders[option.builderIdx]
            val slot = slots[option.slotIdx]
            assignTaskToUnit(state, cand.unit, slot, option.buildTypeId, stepIndex, usedNonces, batchNonces)
            builderAssigned[option.builderIdx] = true
        }

        dispatchHighTierDirectPhase(idleBuilders, slots, optionsByBuilder, builderAssigned, dispatch)
        dispatchUnclaimedFanOutPhase(idleBuilders, slots, optionsByBuilder, builderAssigned, dispatch)
        dispatchTargetDeficitPhase(idleBuilders, slots, optionsByBuilder, builderAssigned, dispatch)
        dispatchSurplusLoadBalancePhase(idleBuilders, slots, optionsByBuilder, builderAssigned, dispatch)

        if (autoAssignedBuilders.isEmpty() || slots.none { it.assignedCount < it.targetBuilders }) return
        runAutoRebalancePhases(state, input, map, defs, slots, autoAssignedBuilders, stepIndex, usedNonces, batchNonces)
    }

    private fun collectPlayerBuildersAndClaims(
        state: StepState,
        map: MapDefinition,
        playerId: String,
        stepIndex: Long,
        assignedBlueprintCounts: HashMap<String, Int>,
        assignedSiteCounts: HashMap<String, Int>,
        idleBuilders: ArrayList<BuilderCandidate>,
        autoAssignedBuilders: ArrayList<AutoAssignedBuilder>,
    ) {
        for (unit in state.units.values) {
            if (!unit.alive || unit.reclaimed || unit.ownerPlayerId != playerId ||
                unit.carriedBy != null || unit.attachment != null
            ) continue
            val tasks = unit.tasks
            if (tasks.isNotEmpty()) {
                var seenBps: HashSet<String>? = null
                var seenSites: HashSet<String>? = null
                for (ti in 0 until tasks.size) {
                    val task = tasks[ti]
                    val bpId = task.blueprintId
                    if (bpId != null) {
                        val set = seenBps ?: HashSet<String>(4).also { seenBps = it }
                        if (set.add(bpId)) {
                            assignedBlueprintCounts[bpId] = (assignedBlueprintCounts[bpId] ?: 0) + 1
                        }
                    } else if (task.kind == UnitTaskKind.CONSTRUCT && task.targetUnitId != null) {
                        val targetId = task.targetUnitId
                        val set = seenSites ?: HashSet<String>(4).also { seenSites = it }
                        if (set.add(targetId)) {
                            assignedSiteCounts[targetId] = (assignedSiteCounts[targetId] ?: 0) + 1
                        }
                    }
                }
                if (tasks.size == 1 &&
                    BuildingWork.isReady(unit) &&
                    !unit.holdPosition &&
                    unit.attackCommand == null &&
                    stepIndex >= unit.autoRecruitCooldownUntilStep &&
                    stepIndex >= unit.autoRebalanceCooldownUntilStep
                ) {
                    val builderProfile = unit.definition.builder
                    val onlyTask = tasks[0]
                    val sourceSiteKey = when {
                        onlyTask.kind == UnitTaskKind.BUILD &&
                            onlyTask.blueprintId != null &&
                            onlyTask.actionId.startsWith(AUTO_BLUEPRINT_ACTION_PREFIX) -> onlyTask.blueprintId
                        onlyTask.kind == UnitTaskKind.CONSTRUCT &&
                            onlyTask.targetUnitId != null &&
                            (onlyTask.actionId.startsWith(AUTO_SITE_ASSIST_ACTION_PREFIX) ||
                                onlyTask.actionId.startsWith(AUTO_BLUEPRINT_ACTION_PREFIX)) -> "site:${onlyTask.targetUnitId}"
                        else -> null
                    }
                    if (builderProfile != null && sourceSiteKey != null) {
                        autoAssignedBuilders.add(
                            AutoAssignedBuilder(
                                candidate = BuilderCandidate(
                                    unit = unit,
                                    movementType = UnitLocomotion.movement(unit).type,
                                    col = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles),
                                    row = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles),
                                    baseWorkRange = builderProfile.range.toDouble() + builderProfile.buildingRangeBonus.toDouble(),
                                ),
                                sourceSiteKey = sourceSiteKey,
                            ),
                        )
                    }
                }
                continue
            }
            if (!BuildingWork.isReady(unit)) continue
            val builderProfile = unit.definition.builder ?: continue
            if (unit.moveTarget != null || unit.holdPosition || unit.attackCommand != null) continue
            if (stepIndex < unit.autoRecruitCooldownUntilStep) continue
            idleBuilders.add(
                BuilderCandidate(
                    unit = unit,
                    movementType = UnitLocomotion.movement(unit).type,
                    col = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles),
                    row = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles),
                    baseWorkRange = builderProfile.range.toDouble() + builderProfile.buildingRangeBonus.toDouble(),
                ),
            )
        }
    }

    private fun buildPlayerWorkSlots(
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        blueprints: List<ConstructionBlueprint>,
        unfinishedSites: List<MutableUnit>,
        assignedBlueprintCounts: Map<String, Int>,
        assignedSiteCounts: Map<String, Int>,
    ): ArrayList<WorkSlot> {
        val slots = ArrayList<WorkSlot>(blueprints.size + unfinishedSites.size)
        for (bi in 0 until blueprints.size) {
            val bp = blueprints[bi]
            val desiredDef = defs[bp.desiredTypeId] ?: defs[bp.rootTypeId] ?: continue
            val baseSec = estimateBaseBuildSeconds(desiredDef)
            val targetBuilders = computeTargetBuilders(desiredDef)
            val recruitRadius = when (bp.recruitmentScope) {
                BlueprintRecruitmentScope.DIRECT_BUILDER -> DIRECT_BUILDER_RECRUIT_RADIUS
                BlueprintRecruitmentScope.GLOBAL_PLAN -> GLOBAL_PLAN_RECRUIT_RADIUS
            }
            slots.add(
                WorkSlot(
                    blueprint = bp,
                    siteUnit = null,
                    siteKey = bp.blueprintId,
                    sortOrder = bp.createdAtStep,
                    position = bp.position,
                    targetBuilders = targetBuilders,
                    maxBuilders = maxSurplusBuilders(targetBuilders),
                    baseSeconds = baseSec,
                    remainingSeconds = baseSec,
                    centerCol = MapBounds.cell(bp.position.x, map.tileWidth, map.widthTiles),
                    centerRow = MapBounds.cell(bp.position.y, map.tileHeight, map.heightTiles),
                    isWaterFoundation = isWaterFoundationBuilding(desiredDef),
                    recruitRadiusSq = recruitRadius * recruitRadius,
                    assignedCount = assignedBlueprintCounts[bp.blueprintId] ?: 0,
                ),
            )
        }
        for (ui in 0 until unfinishedSites.size) {
            val site = unfinishedSites[ui]
            val siteDef = site.definition
            val baseSec = estimateBaseBuildSeconds(siteDef)
            val remainingFraction = (1.0 - site.constructionProgress.toDouble()).coerceIn(0.05, 1.0)
            val targetBuilders = computeTargetBuilders(siteDef)
            slots.add(
                WorkSlot(
                    blueprint = null,
                    siteUnit = site,
                    siteKey = "site:${site.unitId}",
                    sortOrder = site.objectId ?: Long.MAX_VALUE,
                    position = site.position,
                    targetBuilders = targetBuilders,
                    maxBuilders = maxSurplusBuilders(targetBuilders),
                    baseSeconds = baseSec,
                    remainingSeconds = baseSec * remainingFraction,
                    centerCol = MapBounds.cell(site.position.x, map.tileWidth, map.widthTiles),
                    centerRow = MapBounds.cell(site.position.y, map.tileHeight, map.heightTiles),
                    isWaterFoundation = isWaterFoundationBuilding(siteDef),
                    recruitRadiusSq = DIRECT_BUILDER_RECRUIT_RADIUS * DIRECT_BUILDER_RECRUIT_RADIUS,
                    assignedCount = assignedSiteCounts[site.unitId] ?: 0,
                ),
            )
        }
        slots.sortWith(compareBy<WorkSlot> { it.sortOrder }.thenBy { it.siteKey })
        return slots
    }

    private fun evaluateLegalOption(
        cand: BuilderCandidate,
        builderIdx: Int,
        slotIdx: Int,
        slot: WorkSlot,
        terrain: com.rustedwarfare.reforge.core.navigation.PlanningTerrain?,
        defs: Map<String, UnitDefinition>,
        input: Scenario,
        map: MapDefinition,
    ): MatchOption? {
        val builderDef = cand.unit.definition
        val bp = slot.blueprint
        val site = slot.siteUnit
        var bestTier = 0
        var bestTypeId: String? = null
        if (bp != null) {
            val chain = bp.upgradeChainFromRoot
            bestTier = -1
            for (ci in chain.lastIndex downTo 0) {
                val tId = chain[ci]
                val tDef = defs[tId] ?: continue
                if (builderDef.canConstruct(tDef) && ModBuildOrders.denied(context.currentStepState, input, cand.unit, tId) == null) {
                    bestTier = ci
                    bestTypeId = tId
                    break
                }
            }
            if (bestTier < 0 || bestTypeId == null) return null
        } else if (site != null) {
            if (!canAssistLandedSite(cand.unit, site, input)) return null
        } else {
            return null
        }
        val dx = cand.unit.position.x - slot.position.x
        val dy = cand.unit.position.y - slot.position.y
        val distSq = dx * dx + dy * dy
        val effectiveRange = cand.baseWorkRange + if (slot.isWaterFoundation) 110.0 else 0.0
        if (distSq > slot.recruitRadiusSq && distSq > effectiveRange * effectiveRange) return null
        if (cand.movementType == MovementType.NONE) {
            if (distSq > effectiveRange * effectiveRange) return null
        } else if (terrain != null && distSq > effectiveRange * effectiveRange) {
            val reachable = if (terrain.isBlocked(slot.centerCol, slot.centerRow)) {
                isReachableWithinWorkRange(terrain, map, cand.col, cand.row, slot.position, effectiveRange)
            } else {
                terrain.isCellConnected(cand.col, cand.row, slot.centerCol, slot.centerRow)
            }
            if (!reachable) return null
        }
        return MatchOption(builderIdx, slotIdx, bestTypeId, bestTier, distSq)
    }

    private fun assignTaskToUnit(
        state: StepState,
        unit: MutableUnit,
        slot: WorkSlot,
        buildTypeId: String?,
        stepIndex: Long,
        usedNonces: Set<String>,
        batchNonces: HashSet<String>,
    ) {
        val bp = slot.blueprint
        unit.resetTouchdownYieldWait()
        if (bp != null) {
            val resolvedTypeId = checkNotNull(buildTypeId)
            val actionId = "$AUTO_BLUEPRINT_ACTION_PREFIX${bp.blueprintId}:${unit.unitId}:$stepIndex"
            val nonce = deterministicNonce(bp.blueprintId, unit.unitId, actionId, usedNonces, batchNonces)
            batchNonces.add(nonce)
            unit.taskQueue = UnitTaskQueue().append(
                UnitTask(
                    kind = UnitTaskKind.BUILD,
                    actionId = actionId,
                    target = bp.position,
                    atStep = stepIndex,
                    buildingTypeId = resolvedTypeId,
                    buildingNonce = nonce,
                    blueprintId = bp.blueprintId,
                ),
            )
        } else {
            val site = checkNotNull(slot.siteUnit)
            val actionId = "$AUTO_SITE_ASSIST_ACTION_PREFIX${site.unitId}:${unit.unitId}:$stepIndex"
            unit.taskQueue = UnitTaskQueue().append(
                UnitTask(
                    kind = UnitTaskKind.CONSTRUCT,
                    actionId = actionId,
                    targetUnitId = site.unitId,
                    atStep = stepIndex,
                ),
            )
        }
        state.landingOccupancy.update(unit)
        slot.assignedCount += 1
    }

    private fun dispatchHighTierDirectPhase(
        idleBuilders: List<BuilderCandidate>,
        slots: List<WorkSlot>,
        optionsByBuilder: Array<MutableList<MatchOption>>,
        builderAssigned: BooleanArray,
        dispatch: (MatchOption) -> Unit,
    ) {
        for (bi in 0 until idleBuilders.size) {
            if (builderAssigned[bi]) continue
            val opts = optionsByBuilder[bi]
            var bestHighTier: MatchOption? = null
            for (oi in 0 until opts.size) {
                val opt = opts[oi]
                if (opt.tierIndex <= 0) continue
                val slot = slots[opt.slotIdx]
                if (slot.blueprint == null || slot.assignedCount >= slot.targetBuilders) continue
                val cur = bestHighTier
                if (cur == null) {
                    bestHighTier = opt
                } else {
                    val curSlot = slots[cur.slotIdx]
                    val optUnclaimed = slot.assignedCount == 0
                    val curUnclaimed = curSlot.assignedCount == 0
                    val better = when {
                        optUnclaimed != curUnclaimed -> optUnclaimed
                        opt.tierIndex != cur.tierIndex -> opt.tierIndex > cur.tierIndex
                        opt.distSq != cur.distSq -> opt.distSq < cur.distSq
                        else -> slot.siteKey < curSlot.siteKey
                    }
                    if (better) bestHighTier = opt
                }
            }
            if (bestHighTier != null) dispatch(bestHighTier)
        }
    }

    private fun dispatchUnclaimedFanOutPhase(
        idleBuilders: List<BuilderCandidate>,
        slots: List<WorkSlot>,
        optionsByBuilder: Array<MutableList<MatchOption>>,
        builderAssigned: BooleanArray,
        dispatch: (MatchOption) -> Unit,
    ) {
        while (true) {
            var bestPair: MatchOption? = null
            for (bi in 0 until idleBuilders.size) {
                if (builderAssigned[bi]) continue
                val opts = optionsByBuilder[bi]
                for (oi in 0 until opts.size) {
                    val opt = opts[oi]
                    val slot = slots[opt.slotIdx]
                    if (slot.assignedCount > 0) continue
                    val cur = bestPair
                    if (cur == null) {
                        bestPair = opt
                    } else {
                        val curSlot = slots[cur.slotIdx]
                        val better = when {
                            opt.distSq != cur.distSq -> opt.distSq < cur.distSq
                            slot.sortOrder != curSlot.sortOrder -> slot.sortOrder < curSlot.sortOrder
                            slot.siteKey != curSlot.siteKey -> slot.siteKey < curSlot.siteKey
                            else -> idleBuilders[opt.builderIdx].unit.unitId < idleBuilders[cur.builderIdx].unit.unitId
                        }
                        if (better) bestPair = opt
                    }
                }
            }
            if (bestPair == null) break
            dispatch(bestPair)
        }
    }

    private fun dispatchTargetDeficitPhase(
        idleBuilders: List<BuilderCandidate>,
        slots: List<WorkSlot>,
        optionsByBuilder: Array<MutableList<MatchOption>>,
        builderAssigned: BooleanArray,
        dispatch: (MatchOption) -> Unit,
    ) {
        while (true) {
            var bestOption: MatchOption? = null
            var bestScore = Double.POSITIVE_INFINITY
            for (bi in 0 until idleBuilders.size) {
                if (builderAssigned[bi]) continue
                val opts = optionsByBuilder[bi]
                for (oi in 0 until opts.size) {
                    val opt = opts[oi]
                    val slot = slots[opt.slotIdx]
                    if (slot.assignedCount >= slot.targetBuilders) continue
                    val deficitRatio = (slot.targetBuilders - slot.assignedCount).toDouble() / slot.targetBuilders.toDouble()
                    val score = (kotlin.math.sqrt(opt.distSq) + 32.0) / deficitRatio
                    val cur = bestOption
                    val better = cur == null ||
                        score < bestScore - 1e-6 ||
                        (kotlin.math.abs(score - bestScore) <= 1e-6 &&
                            (slot.siteKey < slots[cur.slotIdx].siteKey ||
                                (slot.siteKey == slots[cur.slotIdx].siteKey &&
                                    idleBuilders[opt.builderIdx].unit.unitId < idleBuilders[cur.builderIdx].unit.unitId)))
                    if (better) {
                        bestOption = opt
                        bestScore = score
                    }
                }
            }
            if (bestOption == null) break
            dispatch(bestOption)
        }
    }

    private fun dispatchSurplusLoadBalancePhase(
        idleBuilders: List<BuilderCandidate>,
        slots: List<WorkSlot>,
        optionsByBuilder: Array<MutableList<MatchOption>>,
        builderAssigned: BooleanArray,
        dispatch: (MatchOption) -> Unit,
    ) {
        while (true) {
            var bestSurplus: MatchOption? = null
            var bestPriority = Double.NEGATIVE_INFINITY
            for (bi in 0 until idleBuilders.size) {
                if (builderAssigned[bi]) continue
                val opts = optionsByBuilder[bi]
                for (oi in 0 until opts.size) {
                    val opt = opts[oi]
                    val slot = slots[opt.slotIdx]
                    if (slot.assignedCount >= slot.maxBuilders) continue
                    val workloadPerWorker = slot.remainingSeconds / maxOf(1, slot.assignedCount).toDouble()
                    val dist = kotlin.math.sqrt(opt.distSq)
                    val priority = workloadPerWorker / (1.0 + dist / SURPLUS_DISTANCE_SCALE)
                    val cur = bestSurplus
                    val better = if (cur == null || priority > bestPriority + 1e-6) {
                        true
                    } else if (kotlin.math.abs(priority - bestPriority) <= 1e-6) {
                        val curSlot = slots[cur.slotIdx]
                        when {
                            slot.assignedCount != curSlot.assignedCount -> slot.assignedCount < curSlot.assignedCount
                            opt.distSq != cur.distSq -> opt.distSq < cur.distSq
                            slot.siteKey != curSlot.siteKey -> slot.siteKey < curSlot.siteKey
                            else -> idleBuilders[opt.builderIdx].unit.unitId < idleBuilders[cur.builderIdx].unit.unitId
                        }
                    } else false
                    if (better) {
                        bestSurplus = opt
                        bestPriority = priority
                    }
                }
            }
            if (bestSurplus == null) break
            dispatch(bestSurplus)
        }
    }

    private fun runAutoRebalancePhases(
        state: StepState,
        input: Scenario,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        slots: List<WorkSlot>,
        autoAssignedBuilders: List<AutoAssignedBuilder>,
        stepIndex: Long,
        usedNonces: Set<String>,
        batchNonces: HashSet<String>,
    ) {
        val slotByKey = HashMap<String, WorkSlot>(slots.size * 2)
        for (si in 0 until slots.size) slotByKey[slots[si].siteKey] = slots[si]
        val rebalanced = BooleanArray(autoAssignedBuilders.size)
        val rebalanceTerrains = arrayOfNulls<com.rustedwarfare.reforge.core.navigation.PlanningTerrain>(autoAssignedBuilders.size)
        val terrainResolved = BooleanArray(autoAssignedBuilders.size)
        fun terrainForRebalance(ai: Int): com.rustedwarfare.reforge.core.navigation.PlanningTerrain? {
            if (!terrainResolved[ai]) {
                terrainResolved[ai] = true
                val cand = autoAssignedBuilders[ai].candidate
                rebalanceTerrains[ai] = if (cand.movementType == MovementType.AIR || cand.movementType == MovementType.NONE) {
                    null
                } else {
                    context.planningTerrainFor(cand.unit, map, cand.movementType)
                }
            }
            return rebalanceTerrains[ai]
        }
        fun runPass(unclaimedOnly: Boolean) {
            while (true) {
                var bestOption: MatchOption? = null
                var bestSourceSlot: WorkSlot? = null
                var bestEnRoute = false
                var bestSurplus = -1
                for (ai in 0 until autoAssignedBuilders.size) {
                    if (rebalanced[ai]) continue
                    val entry = autoAssignedBuilders[ai]
                    val sourceSlot = slotByKey[entry.sourceSiteKey] ?: continue
                    val minSourceKeep = if (unclaimedOnly) 1 else sourceSlot.targetBuilders
                    val surplus = sourceSlot.assignedCount - minSourceKeep
                    if (surplus <= 0) continue
                    val cand = entry.candidate
                    val sdx = cand.unit.position.x - sourceSlot.position.x
                    val sdy = cand.unit.position.y - sourceSlot.position.y
                    val sourceWorkRange = cand.baseWorkRange + if (sourceSlot.isWaterFoundation) 110.0 else 0.0
                    val isEnRoute = (sdx * sdx + sdy * sdy) > sourceWorkRange * sourceWorkRange
                    val terrain = terrainForRebalance(ai)
                    for (si in 0 until slots.size) {
                        val targetSlot = slots[si]
                        if (targetSlot === sourceSlot) continue
                        if (if (unclaimedOnly) targetSlot.assignedCount > 0 else targetSlot.assignedCount >= targetSlot.targetBuilders) continue
                        val opt = evaluateLegalOption(cand, ai, si, targetSlot, terrain, defs, input, map) ?: continue
                        val cur = bestOption
                        val better = if (cur == null) true else {
                            val curTarget = slots[cur.slotIdx]
                            when {
                                isEnRoute != bestEnRoute -> isEnRoute
                                surplus != bestSurplus -> surplus > bestSurplus
                                opt.distSq != cur.distSq -> opt.distSq < cur.distSq
                                targetSlot.sortOrder != curTarget.sortOrder -> targetSlot.sortOrder < curTarget.sortOrder
                                targetSlot.siteKey != curTarget.siteKey -> targetSlot.siteKey < curTarget.siteKey
                                else -> cand.unit.unitId < autoAssignedBuilders[cur.builderIdx].candidate.unit.unitId
                            }
                        }
                        if (better) {
                            bestOption = opt; bestSourceSlot = sourceSlot; bestEnRoute = isEnRoute; bestSurplus = surplus
                        }
                    }
                }
                val chosen = bestOption ?: break
                val sourceSlot = checkNotNull(bestSourceSlot)
                val targetSlot = slots[chosen.slotIdx]
                val unit = autoAssignedBuilders[chosen.builderIdx].candidate.unit
                sourceSlot.assignedCount = (sourceSlot.assignedCount - 1).coerceAtLeast(0)
                state.movePlanning.cancel(unit.unitId)
                state.pendingFlowStart.remove(unit.unitId)
                unit.cancelRoute(clearRequested = true)
                unit.constructionElapsed = 0f
                unit.constructionWorking = false
                unit.autoRebalanceCooldownUntilStep = stepIndex + AUTO_REBALANCE_COOLDOWN_STEPS
                assignTaskToUnit(state, unit, targetSlot, chosen.buildTypeId, stepIndex, usedNonces, batchNonces)
                rebalanced[chosen.builderIdx] = true
            }
        }
        runPass(unclaimedOnly = true)
        runPass(unclaimedOnly = false)
    }

    private fun canAssistLandedSite(
        builder: MutableUnit,
        target: MutableUnit,
        input: Scenario,
    ): Boolean {
        if (target === builder || !target.alive || target.reclaimed ||
            target.carriedBy != null || target.attachment != null ||
            target.ownerPlayerId != builder.ownerPlayerId ||
            target.health == null || BuildingWork.isReady(target)
        ) return false
        if (target.definition.building == null || target.definition.siteConstruction == null) return false
        val builderProfile = builder.definition.builder ?: return false
        val types = builderProfile.buildingTypeIds
        if (target.typeId in types) return true
        val defs = input.unitDefinitions
        if (builder.definition.maintenance != null ||
            input.maintenanceContract?.basePrices?.containsKey(target.typeId) == true ||
            target.definition.construction != null
        ) {
            return OrdinaryUpgrades.canContinueTarget(types, target.typeId, defs)
        }
        return false
    }

    private fun isReachableWithinWorkRange(
        terrain: com.rustedwarfare.reforge.core.navigation.PlanningTerrain,
        map: MapDefinition,
        builderCol: Int,
        builderRow: Int,
        bpPos: Position,
        reach: Double,
    ): Boolean {
        val reachTiles = kotlin.math.ceil(reach / minOf(map.tileWidth, map.tileHeight).toDouble()).toInt().coerceIn(2, 12)
        val cCol = MapBounds.cell(bpPos.x, map.tileWidth, map.widthTiles)
        val cRow = MapBounds.cell(bpPos.y, map.tileHeight, map.heightTiles)
        val minC = (cCol - reachTiles).coerceAtLeast(0)
        val maxC = (cCol + reachTiles).coerceAtMost(map.widthTiles - 1)
        val minR = (cRow - reachTiles).coerceAtLeast(0)
        val maxR = (cRow + reachTiles).coerceAtMost(map.heightTiles - 1)
        val reachSq = reach * reach
        for (r in minR..maxR) {
            val wy = (r + 0.5) * map.tileHeight
            val dy = wy - bpPos.y
            val dySq = dy * dy
            if (dySq > reachSq) continue
            for (c in minC..maxC) {
                val wx = (c + 0.5) * map.tileWidth
                val dx = wx - bpPos.x
                if (dx * dx + dySq <= reachSq &&
                    !terrain.isBlocked(c, r) &&
                    terrain.isCellConnected(builderCol, builderRow, c, r)
                ) {
                    return true
                }
            }
        }
        return false
    }

    fun checkAndYieldTouchdownBlockers(
        worker: MutableUnit,
        blueprintId: String,
        buildingPos: Position,
        buildingDef: UnitDefinition,
        placementCells: Set<Pair<Int, Int>>,
        input: Scenario,
        stepIndex: Long,
    ): TouchdownClearanceResult = touchdownYielder.checkAndYieldTouchdownBlockers(
        worker = worker,
        blueprintId = blueprintId,
        buildingPos = buildingPos,
        buildingDef = buildingDef,
        placementCells = placementCells,
        input = input,
        stepIndex = stepIndex,
    )

    internal enum class TouchdownClearanceResult {
        CLEAR,
        RETRY_WAIT,
        TIMED_OUT_BLOCKED,
    }

    companion object {
        const val DIRECT_BUILDER_RECRUIT_RADIUS: Double = 1_000.0
        const val GLOBAL_PLAN_RECRUIT_RADIUS: Double = 2_600.0
        const val MANUAL_WITHDRAW_COOLDOWN_STEPS: Long = 180L
        const val TOUCHDOWN_YIELD_TIMEOUT_STEPS: Long = 300L
        const val LIGHT_SURPLUS_MAX_BUILDERS: Int = 3
        const val MEDIUM_SURPLUS_MAX_BUILDERS: Int = 4
        const val HEAVY_SURPLUS_REINFORCEMENT: Int = 3
        const val AUTO_BLUEPRINT_ACTION_PREFIX: String = "bp-auto:"
        const val AUTO_SITE_ASSIST_ACTION_PREFIX: String = "site-auto:"
        const val AUTO_REBALANCE_COOLDOWN_STEPS: Long = 30L
        private const val SCHEDULE_CADENCE_STEPS: Long = 4L
        private const val SURPLUS_DISTANCE_SCALE: Double = 800.0
        private const val TICKS_PER_SECOND: Double = 60.0
        private const val STRATEGIC_HEAVY_PRICE: Long = 10_000L
        private const val LIGHT_BUILDING_MAX_PRICE: Long = 2_000L
        private val HEX_DIGITS: CharArray = "0123456789abcdef".toCharArray()

        fun maxSurplusBuilders(targetBuilders: Int): Int = when {
            targetBuilders <= 1 -> LIGHT_SURPLUS_MAX_BUILDERS
            targetBuilders == 2 -> MEDIUM_SURPLUS_MAX_BUILDERS
            else -> targetBuilders + HEAVY_SURPLUS_REINFORCEMENT
        }

        fun estimateBaseBuildSeconds(definition: UnitDefinition): Double {
            val site = definition.siteConstruction ?: return 8.0
            val techMult = when (definition.techLevel) {
                2 -> 0.5
                3 -> 0.25
                else -> 1.0
            }
            val progressPerSecond = site.rate.toDouble() * techMult * TICKS_PER_SECOND
            if (!progressPerSecond.isFinite() || progressPerSecond <= 1e-6) return 8.0
            return 1.0 / progressPerSecond
        }

        /**
         * Data-driven `targetBuilders = clamp(round(effectiveSeconds / 8s), 1, 4)` (`ENG-P024-005` / `SPEC §2.3`):
         * - Quick light T1 buildings (`techLevel <= 1`, non-factory, `price < 2000`, `baseSeconds <= 25s`): `1` builder;
         * - Standard T1 factories: `2` builders;
         * - Heavy / T2 / T3 / experimental / high-cost strategic (`price >= 10_000`) buildings: `3..4` builders.
         */
        fun computeTargetBuilders(definition: UnitDefinition): Int {
            val rawSeconds = estimateBaseBuildSeconds(definition)
            val price = definition.siteConstruction?.price ?: definition.construction?.price ?: definition.build?.price ?: 0L
            val effectiveSeconds = when {
                price >= STRATEGIC_HEAVY_PRICE -> maxOf(rawSeconds, 28.0)
                definition.techLevel <= 1 && definition.production == null && price < LIGHT_BUILDING_MAX_PRICE && rawSeconds <= 25.0 ->
                    rawSeconds * 0.45
                definition.techLevel <= 1 && definition.production != null ->
                    rawSeconds * 0.85
                else -> rawSeconds
            }
            return (effectiveSeconds / 8.0).roundToInt().coerceIn(1, 4)
        }

        private fun isWaterFoundationBuilding(definition: UnitDefinition): Boolean =
            BlueprintTouchdownYielder.isWaterFoundationBuilding(definition)

        private fun deterministicNonce(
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
    }
}
