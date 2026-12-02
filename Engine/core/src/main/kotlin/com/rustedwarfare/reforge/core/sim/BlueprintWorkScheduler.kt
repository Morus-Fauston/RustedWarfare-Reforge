package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.navigation.HullRoute
import com.rustedwarfare.reforge.core.navigation.HullTerrainGrid
import com.rustedwarfare.reforge.core.navigation.MotionContract
import com.rustedwarfare.reforge.core.navigation.PlanningSegmentClearance
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Deterministic heterogeneous multi-builder blueprint work scheduler & touchdown friendly-yield
 * coordinator (`ENG-P024-005` / `ADR-020`).
 *
 * Key invariants:
 * - Zero hardcoded unit IDs: derives `targetBuilders = clamp(round(baseSeconds / 8s), 1, 4)` from
 *   content `siteConstruction.rate` and `techLevel`, and derives builder capabilities solely via
 *   [UnitDefinition.canConstruct] over `blueprint.upgradeChainFromRoot`.
 * - Heterogeneous 3-phase deterministic assignment prevents one high-tier builder from hoarding
 *   dozens of high-tier blueprints while basic builders sit idle.
 * - Strictly honors two recruitment radius tiers (`DIRECT_BUILDER = 1000px`, `GLOBAL_PLAN = 2600px`)
 *   and NEVER recruits builders on `Guard`, `Patrol`, non-empty manual queues, `HoldPosition`, or
 *   within the post-manual-withdrawal cooldown window.
 * - Read-only reuse of [UnitContact.poseFits] for short-distance idle-friendly touchdown yielding
 *   with zero modifications to `core/navigation`.
 */
internal class BlueprintWorkScheduler(private val context: SimulationContext) {

    fun scheduleStep(input: Scenario, stepIndex: Long) {
        val state = context.currentStepState
        val pool = state.blueprintPool
        if (pool.isEmpty()) return

        // Run whenever blueprint pool revision changed or on periodic cadence (every 4 ticks)
        // so newly freed builders pick up remaining work promptly with negligible per-step overhead.
        if (state.lastScheduledBlueprintRevision == pool.revision &&
            stepIndex > 0L &&
            (stepIndex % SCHEDULE_CADENCE_STEPS) != 0L
        ) {
            return
        }
        state.lastScheduledBlueprintRevision = pool.revision

        val defs = input.unitDefinitions
        val map = input.map

        for (pi in 0 until input.players.size) {
            val player = input.players[pi]
            if (!player.control.isCommandCapable) continue
            val playerId = player.playerId
            if (!pool.hasOwner(playerId)) continue
            if (context.matchRules.isPlayerEliminated(playerId)) continue
            val blueprints = pool.forOwner(playerId)
            if (blueprints.isEmpty()) continue
            scheduleForPlayer(state, input, map, defs, playerId, blueprints, stepIndex)
        }
    }

    private class BuilderCandidate(
        val unit: MutableUnit,
        val movementType: MovementType,
        val col: Int,
        val row: Int,
        val baseWorkRange: Double,
    )

    private class BlueprintSlot(
        val blueprint: ConstructionBlueprint,
        val targetBuilders: Int,
        val baseSeconds: Double,
        val centerCol: Int,
        val centerRow: Int,
        val isWaterFoundation: Boolean,
        val recruitRadiusSq: Double,
        var assignedCount: Int,
    )

    private class MatchOption(
        val builderIdx: Int,
        val slotIdx: Int,
        val buildTypeId: String,
        val tierIndex: Int,
        val distSq: Double,
    )

    private fun scheduleForPlayer(
        state: StepState,
        input: Scenario,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        playerId: String,
        blueprints: List<ConstructionBlueprint>,
        stepIndex: Long,
    ) {
        // 1. Count existing active/queued claims per blueprint and collect eligible idle builders.
        val assignedCounts = HashMap<String, Int>(blueprints.size * 2)
        val idleBuilders = ArrayList<BuilderCandidate>()
        for (unit in state.units.values) {
            if (!unit.alive || unit.reclaimed || unit.ownerPlayerId != playerId ||
                unit.carriedBy != null || unit.attachment != null
            ) continue
            val tasks = unit.tasks
            if (tasks.isNotEmpty()) {
                for (ti in 0 until tasks.size) {
                    val bpId = tasks[ti].blueprintId
                    if (bpId != null) {
                        assignedCounts[bpId] = (assignedCounts[bpId] ?: 0) + 1
                    }
                }
                continue
            }
            if (!BuildingWork.isReady(unit)) continue
            val builderProfile = unit.definition.builder ?: continue
            if (unit.moveTarget != null || unit.holdPosition || unit.attackCommand != null) continue
            if (stepIndex < unit.autoRecruitCooldownUntilStep) continue
            val moveType = UnitLocomotion.movement(unit).type
            idleBuilders.add(
                BuilderCandidate(
                    unit = unit,
                    movementType = moveType,
                    col = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles),
                    row = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles),
                    baseWorkRange = builderProfile.range.toDouble() + builderProfile.buildingRangeBonus.toDouble(),
                ),
            )
        }
        if (idleBuilders.isEmpty()) return
        idleBuilders.sortBy { it.unit.unitId }

        // 2. Build blueprint slots sorted deterministically by (createdAtStep, blueprintId).
        val slots = ArrayList<BlueprintSlot>(blueprints.size)
        for (bi in 0 until blueprints.size) {
            val bp = blueprints[bi]
            val desiredDef = defs[bp.desiredTypeId] ?: defs[bp.rootTypeId] ?: continue
            val baseSec = estimateBaseBuildSeconds(desiredDef)
            val targetBuilders = computeTargetBuilders(desiredDef)
            val waterFoundation = isWaterFoundationBuilding(desiredDef)
            val recruitRadius = when (bp.recruitmentScope) {
                BlueprintRecruitmentScope.DIRECT_BUILDER -> DIRECT_BUILDER_RECRUIT_RADIUS
                BlueprintRecruitmentScope.GLOBAL_PLAN -> GLOBAL_PLAN_RECRUIT_RADIUS
            }
            slots.add(
                BlueprintSlot(
                    blueprint = bp,
                    targetBuilders = targetBuilders,
                    baseSeconds = baseSec,
                    centerCol = MapBounds.cell(bp.position.x, map.tileWidth, map.widthTiles),
                    centerRow = MapBounds.cell(bp.position.y, map.tileHeight, map.heightTiles),
                    isWaterFoundation = waterFoundation,
                    recruitRadiusSq = recruitRadius * recruitRadius,
                    assignedCount = assignedCounts[bp.blueprintId] ?: 0,
                ),
            )
        }
        if (slots.isEmpty()) return
        slots.sortWith(compareBy<BlueprintSlot> { it.blueprint.createdAtStep }.thenBy { it.blueprint.blueprintId })

        // 3. Evaluate legal (builder, blueprint) options using fog-authorized planning terrain.
        val builderAssigned = BooleanArray(idleBuilders.size)
        val optionsByBuilder = Array<MutableList<MatchOption>>(idleBuilders.size) { ArrayList(4) }
        val usedNonces = state.buildingWork.nonces[playerId].orEmpty()
        val batchNonces = HashSet<String>(idleBuilders.size * 2)

        for (bi in 0 until idleBuilders.size) {
            val cand = idleBuilders[bi]
            val builderDef = cand.unit.definition
            val terrain = if (cand.movementType == MovementType.AIR || cand.movementType == MovementType.NONE) {
                null
            } else {
                context.planningTerrainFor(cand.unit, map, cand.movementType)
            }
            for (si in 0 until slots.size) {
                val slot = slots[si]
                val bp = slot.blueprint
                val chain = bp.upgradeChainFromRoot
                var bestTier = -1
                var bestTypeId: String? = null
                for (ci in chain.lastIndex downTo 0) {
                    val tId = chain[ci]
                    val tDef = defs[tId] ?: continue
                    if (builderDef.canConstruct(tDef)) {
                        bestTier = ci
                        bestTypeId = tId
                        break
                    }
                }
                if (bestTier < 0 || bestTypeId == null) continue

                val dx = cand.unit.position.x - bp.position.x
                val dy = cand.unit.position.y - bp.position.y
                val distSq = dx * dx + dy * dy
                val effectiveRange = cand.baseWorkRange + if (slot.isWaterFoundation) 110.0 else 0.0
                if (distSq > slot.recruitRadiusSq && distSq > effectiveRange * effectiveRange) continue

                if (cand.movementType == MovementType.NONE) {
                    if (distSq > effectiveRange * effectiveRange) continue
                } else if (terrain != null && distSq > effectiveRange * effectiveRange) {
                    val reachable = if (terrain.isBlocked(slot.centerCol, slot.centerRow)) {
                        isReachableWithinWorkRange(terrain, map, cand.col, cand.row, bp.position, effectiveRange)
                    } else {
                        terrain.isCellConnected(cand.col, cand.row, slot.centerCol, slot.centerRow)
                    }
                    if (!reachable) continue
                }

                optionsByBuilder[bi].add(MatchOption(bi, si, bestTypeId, bestTier, distSq))
            }
        }

        fun dispatch(option: MatchOption) {
            val cand = idleBuilders[option.builderIdx]
            val slot = slots[option.slotIdx]
            val bp = slot.blueprint
            val actionId = "bp-auto:${bp.blueprintId}:${cand.unit.unitId}:$stepIndex"
            val nonce = deterministicNonce(bp.blueprintId, cand.unit.unitId, actionId, usedNonces, batchNonces)
            batchNonces.add(nonce)
            cand.unit.resetTouchdownYieldWait()
            cand.unit.taskQueue = UnitTaskQueue().append(
                UnitTask(
                    kind = UnitTaskKind.BUILD,
                    actionId = actionId,
                    target = bp.position,
                    atStep = stepIndex,
                    buildingTypeId = option.buildTypeId,
                    buildingNonce = nonce,
                    blueprintId = bp.blueprintId,
                ),
            )
            state.landingOccupancy.update(cand.unit)
            builderAssigned[option.builderIdx] = true
            slot.assignedCount += 1
        }

        // Phase 1: High-tier direct builders claim ONE nearest unclaimed high-tier blueprint first
        // (within their own single-active capacity) so they never hoard dozens of T2 blueprints.
        for (bi in 0 until idleBuilders.size) {
            if (builderAssigned[bi]) continue
            val opts = optionsByBuilder[bi]
            var bestHighTier: MatchOption? = null
            for (oi in 0 until opts.size) {
                val opt = opts[oi]
                if (opt.tierIndex <= 0) continue
                val slot = slots[opt.slotIdx]
                if (slot.assignedCount >= slot.targetBuilders) continue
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
                        else -> slot.blueprint.blueprintId < curSlot.blueprint.blueprintId
                    }
                    if (better) bestHighTier = opt
                }
            }
            if (bestHighTier != null) {
                dispatch(bestHighTier)
            }
        }

        // Phase 2: Fan out remaining builders across all unclaimed blueprints (0 -> 1) by globally
        // nearest legal pair, guaranteeing every reachable blueprint starts in parallel.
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
                            slot.blueprint.createdAtStep != curSlot.blueprint.createdAtStep ->
                                slot.blueprint.createdAtStep < curSlot.blueprint.createdAtStep
                            slot.blueprint.blueprintId != curSlot.blueprint.blueprintId ->
                                slot.blueprint.blueprintId < curSlot.blueprint.blueprintId
                            else -> idleBuilders[opt.builderIdx].unit.unitId < idleBuilders[cur.builderIdx].unit.unitId
                        }
                        if (better) bestPair = opt
                    }
                }
            }
            if (bestPair == null) break
            dispatch(bestPair)
        }

        // Phase 3a: Fill blueprints under their `targetBuilders` cap using distance / deficit ratio.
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
                            (slot.blueprint.blueprintId < slots[cur.slotIdx].blueprint.blueprintId ||
                                (slot.blueprint.blueprintId == slots[cur.slotIdx].blueprint.blueprintId &&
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

        // Phase 3b: Surplus builders reinforce the longest-duration heavy buildings (targetBuilders >= 3)
        // up to `targetBuilders + 2`, never dogpiling tiny quick turrets unnecessarily.
        while (true) {
            var bestSurplus: MatchOption? = null
            for (bi in 0 until idleBuilders.size) {
                if (builderAssigned[bi]) continue
                val opts = optionsByBuilder[bi]
                for (oi in 0 until opts.size) {
                    val opt = opts[oi]
                    val slot = slots[opt.slotIdx]
                    if (slot.targetBuilders < 3) continue
                    if (slot.assignedCount >= slot.targetBuilders + MAX_SURPLUS_REINFORCEMENT) continue
                    val cur = bestSurplus
                    if (cur == null) {
                        bestSurplus = opt
                    } else {
                        val curSlot = slots[cur.slotIdx]
                        val better = when {
                            slot.baseSeconds != curSlot.baseSeconds -> slot.baseSeconds > curSlot.baseSeconds
                            slot.assignedCount != curSlot.assignedCount -> slot.assignedCount < curSlot.assignedCount
                            opt.distSq != cur.distSq -> opt.distSq < cur.distSq
                            slot.blueprint.blueprintId != curSlot.blueprint.blueprintId ->
                                slot.blueprint.blueprintId < curSlot.blueprint.blueprintId
                            else -> idleBuilders[opt.builderIdx].unit.unitId < idleBuilders[cur.builderIdx].unit.unitId
                        }
                        if (better) bestSurplus = opt
                    }
                }
            }
            if (bestSurplus == null) break
            dispatch(bestSurplus)
        }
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

    /**
     * Checks whether any live mobile unit (other than [worker] and peer builders actively assigned
     * to the same [blueprintId]) physically overlaps a building's [placementCells] at touchdown
     * (`ENG-P024-005` / `ADR-020`).
     *
     * - If only idle own displaceable mobile units overlap, issues short-range yield `MOVE` orders
     *   by sampling ring clearance points validated via read-only [UnitContact.poseFits],
     *   connectivity (`isCellConnected`), and straight-segment clearance (zero nav changes), and
     *   returns [TouchdownClearanceResult.RETRY_WAIT].
     * - If non-idle friendly units are passing through or hostiles/immobile units block the site,
     *   returns [TouchdownClearanceResult.RETRY_WAIT] until [TOUCHDOWN_YIELD_TIMEOUT_STEPS] (`5s`)
     *   elapses for this specific [blueprintId], after which returns [TouchdownClearanceResult.TIMED_OUT_BLOCKED].
     */
    fun checkAndYieldTouchdownBlockers(
        worker: MutableUnit,
        blueprintId: String,
        buildingPos: Position,
        buildingDef: UnitDefinition,
        placementCells: Set<Pair<Int, Int>>,
        input: Scenario,
        stepIndex: Long,
    ): TouchdownClearanceResult {
        if (placementCells.isEmpty()) {
            worker.resetTouchdownYieldWait()
            return TouchdownClearanceResult.CLEAR
        }
        val map = input.map
        var minCol = Int.MAX_VALUE
        var maxCol = Int.MIN_VALUE
        var minRow = Int.MAX_VALUE
        var maxRow = Int.MIN_VALUE
        for ((c, r) in placementCells) {
            if (c < minCol) minCol = c
            if (c > maxCol) maxCol = c
            if (r < minRow) minRow = r
            if (r > maxRow) maxRow = r
        }
        val rectMinX = minCol * map.tileWidth.toDouble()
        val rectMaxX = (maxCol + 1) * map.tileWidth.toDouble()
        val rectMinY = minRow * map.tileHeight.toDouble()
        val rectMaxY = (maxRow + 1) * map.tileHeight.toDouble()
        val rectCenterX = (rectMinX + rectMaxX) * 0.5
        val rectCenterY = (rectMinY + rectMaxY) * 0.5
        val halfW = (rectMaxX - rectMinX) * 0.5
        val halfH = (rectMaxY - rectMinY) * 0.5
        val queryRadius = hypot(halfW, halfH) + 64.0

        val state = context.currentStepState
        val isWaterSite = isWaterFoundationBuilding(buildingDef)
        val blockers = ArrayList<MutableUnit>(4)
        state.spatialIndex.forEachInAllLayersCenterBoxUnordered(Position(rectCenterX, rectCenterY), queryRadius) { other ->
            if (other === worker || !other.alive || other.reclaimed ||
                other.carriedBy != null || other.attachment != null
            ) return@forEachInAllLayersCenterBoxUnordered
            if (other.definition.building != null) return@forEachInAllLayersCenterBoxUnordered
            // Exempt peer builders actively collaborating on the exact same blueprint so multi-builder
            // teams never deadlock each other inside a large footprint (they transition to CONSTRUCT
            // and separate cleanly via BuildingOverlapEscape upon touchdown).
            if (other.ownerPlayerId == worker.ownerPlayerId &&
                other.headTask?.kind == UnitTaskKind.BUILD &&
                other.headTask?.blueprintId == blueprintId
            ) return@forEachInAllLayersCenterBoxUnordered
            val otherMoveType = UnitLocomotion.movement(other).type
            // Flying air units above ground and submerged subs under land sites do not physically block foundation touchdown
            if (otherMoveType == MovementType.AIR || other.height >= 5.0) return@forEachInAllLayersCenterBoxUnordered
            if (!isWaterSite && UnitLocomotion.isSubmerged(other)) return@forEachInAllLayersCenterBoxUnordered

            val nearX = other.position.x.coerceIn(rectMinX, rectMaxX)
            val nearY = other.position.y.coerceIn(rectMinY, rectMaxY)
            val dx = other.position.x - nearX
            val dy = other.position.y - nearY
            val clearanceR = (other.definition.radius - 1.0).coerceAtLeast(1.0)
            if (dx * dx + dy * dy < clearanceR * clearanceR) {
                blockers.add(other)
            }
        }
        if (blockers.isEmpty()) {
            worker.resetTouchdownYieldWait()
            return TouchdownClearanceResult.CLEAR
        }

        if (worker.touchdownYieldWaitStartStep < 0L || worker.touchdownYieldWaitBlueprintId != blueprintId) {
            worker.touchdownYieldWaitStartStep = stepIndex
            worker.touchdownYieldWaitBlueprintId = blueprintId
        }
        if (stepIndex - worker.touchdownYieldWaitStartStep >= TOUCHDOWN_YIELD_TIMEOUT_STEPS) {
            worker.resetTouchdownYieldWait()
            return TouchdownClearanceResult.TIMED_OUT_BLOCKED
        }

        blockers.sortBy { it.unitId }
        val baseOutRadius = hypot(halfW, halfH)
        for (i in 0 until blockers.size) {
            val u = blockers[i]
            val canYield = u.ownerPlayerId == worker.ownerPlayerId &&
                u.tasks.isEmpty() &&
                u.moveTarget == null &&
                !u.holdPosition &&
                context.canDisplaceInContact(u)
            if (!canYield) continue

            val escape = sampleYieldEscapePosition(
                unit = u,
                rectMinX = rectMinX,
                rectMaxX = rectMaxX,
                rectMinY = rectMinY,
                rectMaxY = rectMaxY,
                rectCenterX = rectCenterX,
                rectCenterY = rectCenterY,
                baseOutRadius = baseOutRadius,
                map = map,
            ) ?: continue

            state.movePlanning.cancel(u.unitId)
            state.pendingFlowStart.remove(u.unitId)
            u.attackCommand = null
            u.tacticalCombatTargetId = null
            u.bomberApproach = null
            val yieldActionId = "bp-yield:${u.unitId}:$stepIndex"
            val task = UnitTask(
                kind = UnitTaskKind.MOVE,
                actionId = yieldActionId,
                target = escape,
                atStep = stepIndex,
            )
            u.taskQueue = UnitTaskQueue().append(task)
            u.updateNavigation {
                it.bindCommandTarget(
                    target = escape,
                    originMoveId = yieldActionId,
                    originAtStep = stepIndex,
                    contract = MotionContract.pointMove(escape),
                )
            }
            u.adoptRoute(
                points = listOf(escape),
                logicalTarget = escape,
                knowledgeRevision = context.plannedKnowledgeRevision(u),
                buildingRevision = context.plannedBuildingRevision(u),
            )
            state.landingOccupancy.update(u)
        }
        return TouchdownClearanceResult.RETRY_WAIT
    }

    private fun sampleYieldEscapePosition(
        unit: MutableUnit,
        rectMinX: Double,
        rectMaxX: Double,
        rectMinY: Double,
        rectMaxY: Double,
        rectCenterX: Double,
        rectCenterY: Double,
        baseOutRadius: Double,
        map: MapDefinition,
    ): Position? {
        val movementType = UnitLocomotion.movement(unit).type
        val terrain = context.planningTerrainFor(unit, map, movementType)
        val hullGrid = HullTerrainGrid.authorized(terrain)
        val shape: MovementCollisionShape = unit.definition.movementCollision
        val routeR = context.routeRadius(unit)
        val hullRoute = if (shape is MovementCollisionShape.Circle) null else HullRoute.forUnit(unit, map)
        val uCol = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles)
        val uRow = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles)
        val mapW = map.widthTiles.toDouble() * map.tileWidth
        val mapH = map.heightTiles.toDouble() * map.tileHeight
        val pad = maxOf(unit.definition.radius * 1.6 + 10.0, 24.0)
        val baseAngle = kotlin.math.atan2(unit.position.y - rectCenterY, unit.position.x - rectCenterX)
        val ringScales = doubleArrayOf(1.0, 1.45, 2.0)

        for (rs in ringScales) {
            val dist = baseOutRadius + pad * rs
            for (step in 0 until 16) {
                val signedOffset = if (step == 0) 0 else if (step % 2 == 1) (step + 1) / 2 else -(step / 2)
                val angle = baseAngle + signedOffset * (PI / 8.0)
                val cx = rectCenterX + cos(angle) * dist
                val cy = rectCenterY + sin(angle) * dist
                val candidate = Position(cx, cy)
                if (!MapBounds.contains(mapW, mapH, candidate, routeR)) continue
                // Ensure candidate clears the footprint rectangle with full unit radius margin
                val nearX = cx.coerceIn(rectMinX, rectMaxX)
                val nearY = cy.coerceIn(rectMinY, rectMaxY)
                val dx = cx - nearX
                val dy = cy - nearY
                val minClear = unit.definition.radius + 4.0
                if (dx * dx + dy * dy < minClear * minClear) continue

                val candCol = MapBounds.cell(cx, map.tileWidth, map.widthTiles)
                val candRow = MapBounds.cell(cy, map.tileHeight, map.heightTiles)
                if (!terrain.isCellConnected(uCol, uRow, candCol, candRow)) continue

                val heading = ScreenPlane.desired(unit.position, candidate)
                if (!UnitContact.poseFits(shape, candidate, heading, hullGrid)) continue
                val directClear = if (hullRoute == null) {
                    PlanningSegmentClearance.allows(terrain, unit.position, candidate, routeR)
                } else {
                    hullRoute.arrival(hullGrid, unit.position, candidate, heading) != null
                }
                if (directClear) {
                    return candidate
                }
            }
        }
        return null
    }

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
        private const val SCHEDULE_CADENCE_STEPS: Long = 4L
        private const val MAX_SURPLUS_REINFORCEMENT: Int = 2
        private const val TICKS_PER_SECOND: Double = 60.0
        private const val STRATEGIC_HEAVY_PRICE: Long = 10_000L
        private const val LIGHT_BUILDING_MAX_PRICE: Long = 2_000L
        private val HEX_DIGITS: CharArray = "0123456789abcdef".toCharArray()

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
            definition.production?.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA ||
                (definition.building != null && definition.foundationMovementType == MovementType.WATER)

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
