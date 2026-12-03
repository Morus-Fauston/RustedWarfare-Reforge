package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BuildAction
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ResumeConstructionAction
import com.rustedwarfare.reforge.core.sim.StopAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Deep module owning in-transit `pendingBuilds` tracking, exponential per-cell site-failure
 * cooldown blacklisting, unfinished-foundation assist, extractor pool claiming, and ordinary
 * building placement dispatch (preserving `v0.7.10` `AiPlacementPassCache` and large-map caps)
 * (`ENG-P024-002` / `ADR-020`).
 */
internal class AiConstructionDispatcher(
    val placementAdvisor: AiPlacementAdvisor = AiPlacementAdvisor(),
    private val nonceSequence: AiNonceSequence = AiNonceSequence(),
) {
    private val pendingBuildsByBuilderId = LinkedHashMap<String, PendingBuildIntent>()
    private val siteFailureCounts = HashMap<Long, Int>()
    private val siteCooldownUntilStep = HashMap<Long, Long>()
    private var activePlacementPassCache: AiPlacementPassCache? = null
    private var failedPlacementSearchesThisStep: Int = 0

    fun activeCooldownCellCount(): Int = siteCooldownUntilStep.size

    fun copyActiveCooldownCells(): HashSet<Long> = HashSet(siteCooldownUntilStep.keys)

    fun beginEconomyStep() {
        activePlacementPassCache = null
        failedPlacementSearchesThisStep = 0
    }

    fun endEconomyStep() {
        activePlacementPassCache = null
        failedPlacementSearchesThisStep = 0
    }

    private fun nextHex32Nonce(context: AiMatchContext, stepIndex: Long): String =
        nonceSequence.nextHex32Nonce(context, stepIndex)

    fun assistUnfinishedFoundations(
        context: AiMatchContext,
        observation: PlayerObservation,
        ownBuilders: List<UnitObservation>,
        idleBuilders: MutableList<UnitObservation>,
        unfinishedBuildings: List<UnitObservation>,
        sink: AiCommandSink,
    ) {
        if (unfinishedBuildings.isEmpty() || idleBuilders.isEmpty()) return
        val defs = context.unitDefinitions
        val activeWorkersPerFoundation = HashMap<String, Int>()
        for (b in ownBuilders) {
            for (t in b.tasks) {
                if (t.kind == UnitTaskKind.CONSTRUCT && t.targetUnitId != null) {
                    activeWorkersPerFoundation[t.targetUnitId] =
                        (activeWorkersPerFoundation[t.targetUnitId] ?: 0) + 1
                }
            }
        }

        for (foundation in unfinishedBuildings) {
            if (idleBuilders.isEmpty()) break
            val fDef = defs[foundation.typeId] ?: continue
            val currentWorkers = activeWorkersPerFoundation[foundation.unitId] ?: 0
            val fPrice = AiEconomyBudget.sitePriceOf(fDef)
            val desiredWorkers = if (fPrice >= 2_500L && idleBuilders.size >= 2) 2 else 1
            if (currentWorkers >= desiredWorkers) continue

            val helper = idleBuilders
                .filter { b -> defs[b.typeId]?.canConstruct(fDef) == true }
                .minByOrNull { b -> hypot(b.position.x - foundation.position.x, b.position.y - foundation.position.y) }
                ?: continue
            val res = sink.submit(
                ResumeConstructionAction(
                    actionId = sink.nextActionId("ai-res"),
                    actorPlayerId = context.playerId,
                    unitId = helper.unitId,
                    targetUnitId = foundation.unitId,
                    world = sink.world,
                ),
            )
            if (res is ActionResult.Accepted) {
                idleBuilders.remove(helper)
                activeWorkersPerFoundation[foundation.unitId] = currentWorkers + 1
            }
        }
    }

    fun tryBuildExtractorOnPool(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        budget: AiEconomyBudget,
        homeAnchor: Position,
        idleBuilders: MutableList<UnitObservation>,
        excludedCells: MutableSet<Long>,
        sink: AiCommandSink,
        reserveCrossWaterBuilders: Boolean = false,
    ): Boolean {
        val defs = context.unitDefinitions
        val extEntry = roster.rootExtractors.firstOrNull { entry ->
            idleBuilders.any { b -> defs[b.typeId]?.canConstruct(entry.definition) == true }
        } ?: return false
        val price = AiEconomyBudget.sitePriceOf(extEntry.definition)
        val burn = AiEconomyBudget.estimateConstructionBurnPerSec(extEntry.definition)
        if (!budget.canAuthorize(price, burn, AiSpendPriority.P1_RESOURCE_EXTRACTOR)) return false

        val capableBuilders = idleBuilders.filter { b -> defs[b.typeId]?.canConstruct(extEntry.definition) == true }
        if (capableBuilders.isEmpty()) return false
        val capableIds = capableBuilders.mapTo(HashSet()) { it.unitId }
        val poolCandidates = placementAdvisor.selectResourcePoolCandidates(
            context = context,
            observation = observation,
            extractorTypeId = extEntry.unitId,
            baseAnchor = homeAnchor,
            constructorUnitIds = capableIds,
            excludedCells = excludedCells,
        )
        if (poolCandidates.isEmpty()) return false

        val landTerrain = activePlacementPassCache?.landTerrain ?: context.navigationTerrain(MovementType.LAND)
        val waterTerrain = activePlacementPassCache?.waterTerrain ?: context.navigationTerrain(MovementType.WATER)
        val isWaterFoundation = extEntry.definition.foundationMovementType == MovementType.WATER
        val homeCol = AiDomainProfile.worldToCol(homeAnchor.x, observation.tileWidth, observation.mapWidthTiles)
        val homeRow = AiDomainProfile.worldToRow(homeAnchor.y, observation.tileHeight, observation.mapHeightTiles)
        val homeLandCell = AiDomainProfile.nearestPassableTile(landTerrain, homeCol, homeRow, maxRing = 4)

        for (poolCand in poolCandidates) {
            val reachableBuilders = capableBuilders.filter { b ->
                val bDef = defs[b.typeId] ?: return@filter false
                canBuilderReachSite(
                    builder = b,
                    builderDef = bDef,
                    targetCol = poolCand.column,
                    targetRow = poolCand.row,
                    targetPos = poolCand.position,
                    isWaterFoundation = isWaterFoundation,
                    observation = observation,
                    landTerrain = landTerrain,
                    waterTerrain = waterTerrain,
                )
            }
            if (reachableBuilders.isEmpty()) continue

            // Prefer pure-land builders over WATER builders (and over HOVER/AIR cross-water builders when an
            // off-shore island pool awaits) so maritime builders stay free for mid-sea islands without penalizing
            // frontline HOVER engineers on land-only maps.
            val landReachableBuilders = reachableBuilders.filter { b ->
                val bDef = defs[b.typeId]
                bDef != null && !AiCombatDomain.forUnit(bDef).canCrossWater
            }
            val isOffshoreFromHome = homeLandCell == null ||
                !landTerrain.isConnected(homeLandCell.first, homeLandCell.second, poolCand.column, poolCand.row, 1)
            if (isOffshoreFromHome &&
                isPoolInsideHostileHomeTerritory(context, homeAnchor, observation, poolCand.position)
            ) {
                continue
            }
            val preferredGroup = if (reserveCrossWaterBuilders) {
                landReachableBuilders.ifEmpty { reachableBuilders }
            } else {
                reachableBuilders.filter { b -> defs[b.typeId]?.movement?.type != MovementType.WATER }
                    .ifEmpty { reachableBuilders }
            }
            val chosenBuilder = preferredGroup.minByOrNull { b ->
                hypot(b.position.x - poolCand.position.x, b.position.y - poolCand.position.y)
            } ?: continue

            val actionId = sink.nextActionId("ai-bld")
            val res = sink.submit(
                BuildAction(
                    actionId = actionId,
                    actorPlayerId = context.playerId,
                    unitId = chosenBuilder.unitId,
                    buildingTypeId = extEntry.unitId,
                    target = poolCand.position,
                    buildingNonce = nextHex32Nonce(context, observation.stepIndex),
                    world = sink.world,
                ),
            )
            return if (res is ActionResult.Accepted) {
                val cellKey = AiPlacementAdvisor.packCell(poolCand.column, poolCand.row)
                excludedCells += cellKey
                idleBuilders.remove(chosenBuilder)
                budget.recordInTransitBuildReservation(price, burn)
                pendingBuildsByBuilderId[chosenBuilder.unitId] = PendingBuildIntent(
                    actionId = actionId,
                    builderId = chosenBuilder.unitId,
                    buildingTypeId = extEntry.unitId,
                    target = poolCand.position,
                    footprintCells = listOf(poolCand.column to poolCand.row),
                    issuedStep = observation.stepIndex,
                    lastBuilderPosition = chosenBuilder.position,
                    lastProgressStep = observation.stepIndex,
                )
                true
            } else {
                recordSiteFailure(listOf(poolCand.column to poolCand.row), observation.stepIndex, includeHalo = false)
                excludedCells += AiPlacementAdvisor.packCell(poolCand.column, poolCand.row)
                false
            }
        }
        return false
    }

    /**
     * Returns true iff at least one fog-known unclaimed resource pool cannot be reached by any
     * currently alive pure-land builder (e.g., an off-shore mid-sea resource island), signaling
     * that training a cross-water builder (`WATER` / `HOVER` / `AIR`) is strategically valuable
     * (`ENG-P025-002` / `SPEC §2.2`).
     */
    fun hasKnownPoolUnreachableByPureLandBuilders(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        homeAnchor: Position,
        ownBuilders: List<UnitObservation>,
        excludedCells: Set<Long>,
    ): Boolean {
        val extEntry = roster.rootExtractors.firstOrNull() ?: return false
        val defs = context.unitDefinitions
        val poolCandidates = placementAdvisor.selectResourcePoolCandidates(
            context = context,
            observation = observation,
            extractorTypeId = extEntry.unitId,
            baseAnchor = homeAnchor,
            constructorUnitIds = emptySet(),
            excludedCells = excludedCells,
        )
        if (poolCandidates.isEmpty()) return false
        val landTerrain = activePlacementPassCache?.landTerrain ?: context.navigationTerrain(MovementType.LAND)
        val waterTerrain = activePlacementPassCache?.waterTerrain ?: context.navigationTerrain(MovementType.WATER)
        val isWaterFoundation = extEntry.definition.foundationMovementType == MovementType.WATER
        val pureLandBuilders = ownBuilders.filter { b ->
            val d = defs[b.typeId] ?: return@filter false
            d.canConstruct(extEntry.definition) && !AiCombatDomain.forUnit(d).canCrossWater
        }
        return poolCandidates.any { pool ->
            if (isPoolInsideHostileHomeTerritory(context, homeAnchor, observation, pool.position)) {
                return@any false
            }
            if (pureLandBuilders.isEmpty()) {
                val hc = AiDomainProfile.worldToCol(homeAnchor.x, observation.tileWidth, observation.mapWidthTiles)
                val hr = AiDomainProfile.worldToRow(homeAnchor.y, observation.tileHeight, observation.mapHeightTiles)
                val anchor = AiDomainProfile.nearestPassableTile(landTerrain, hc, hr, maxRing = 4)
                anchor == null || !landTerrain.isConnected(anchor.first, anchor.second, pool.column, pool.row, 1)
            } else {
                pureLandBuilders.none { b ->
                    val bDef = defs[b.typeId] ?: return@none false
                    canBuilderReachSite(
                        builder = b,
                        builderDef = bDef,
                        targetCol = pool.column,
                        targetRow = pool.row,
                        targetPos = pool.position,
                        isWaterFoundation = isWaterFoundation,
                        observation = observation,
                        landTerrain = landTerrain,
                        waterTerrain = waterTerrain,
                    )
                }
            }
        }
    }

    /**
     * Returns true when [poolPos] sits deep inside a hostile player's initial spawn territory
     * (within `14` tiles of a hostile initial spawn and clearly closer to that spawn than to [homeAnchor]),
     * preventing scouts revealing an enemy home island from triggering suicidal cross-water builder raids.
     */
    private fun isPoolInsideHostileHomeTerritory(
        context: AiMatchContext,
        homeAnchor: Position,
        observation: PlayerObservation,
        poolPos: Position,
    ): Boolean {
        val tileSize = max(1, min(observation.tileWidth, observation.tileHeight)).toDouble()
        val hostileTerritoryRadius = max(240.0, 14.0 * tileSize)
        val distToHome = hypot(poolPos.x - homeAnchor.x, poolPos.y - homeAnchor.y)
        for ((pid, pts) in context.initialSpawnPointsByPlayer) {
            if (!context.isHostile(pid)) continue
            for (spawn in pts) {
                val distToHostile = hypot(poolPos.x - spawn.x, poolPos.y - spawn.y)
                if (distToHostile <= hostileTerritoryRadius && distToHostile < distToHome * 0.65) {
                    return true
                }
            }
        }
        return false
    }

    internal fun canBuilderReachSite(
        builder: UnitObservation,
        builderDef: UnitDefinition,
        targetCol: Int,
        targetRow: Int,
        targetPos: Position,
        isWaterFoundation: Boolean,
        observation: PlayerObservation,
        landTerrain: AuthorizedNavigationTerrain,
        waterTerrain: AuthorizedNavigationTerrain,
    ): Boolean {
        val tw = max(1, observation.tileWidth)
        val th = max(1, observation.tileHeight)
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val moveType = builderDef.movement.type
        val rawBc = AiDomainProfile.worldToCol(builder.position.x, tw, w)
        val rawBr = AiDomainProfile.worldToRow(builder.position.y, th, h)
        return when (moveType) {
            MovementType.AIR, MovementType.HOVER, MovementType.OVER_CLIFF_WATER -> true
            MovementType.WATER -> {
                val anchor = AiDomainProfile.nearestPassableTile(waterTerrain, rawBc, rawBr, maxRing = 3) ?: return false
                if (isWaterFoundation) {
                    waterTerrain.isConnected(anchor.first, anchor.second, targetCol, targetRow, 1)
                } else {
                    val workRangeWorld = (builderDef.builder?.range ?: 85f).toDouble() +
                        (builderDef.builder?.buildingRangeBonus ?: 0f).toDouble()
                    val tileSize = min(tw, th).toDouble()
                    val maxRangeTiles = max(4, (workRangeWorld / tileSize).toInt()).coerceAtMost(14)
                    val maxDistWorld = max(48.0, workRangeWorld - 8.0)
                    val maxDistSq = maxDistWorld * maxDistWorld
                    val rStart = max(0, targetRow - maxRangeTiles)
                    val rEnd = min(h - 1, targetRow + maxRangeTiles)
                    val cStart = max(0, targetCol - maxRangeTiles)
                    val cEnd = min(w - 1, targetCol + maxRangeTiles)
                    for (wr in rStart..rEnd) {
                        val wy = wr * th + th * 0.5
                        val dy = wy - targetPos.y
                        if (dy * dy > maxDistSq) continue
                        for (wc in cStart..cEnd) {
                            val wx = wc * tw + tw * 0.5
                            val dx = wx - targetPos.x
                            if (dx * dx + dy * dy > maxDistSq) continue
                            if (!waterTerrain.isUnknownCell(wc, wr) &&
                                !waterTerrain.isBlocked(wc, wr) &&
                                waterTerrain.isConnected(anchor.first, anchor.second, wc, wr, 1)
                            ) {
                                return true
                            }
                        }
                    }
                    false
                }
            }
            MovementType.LAND, MovementType.OVER_CLIFF, MovementType.NONE -> {
                if (builderDef.effectiveWaterLandSpeed != null) return true
                if (!isWaterFoundation) {
                    landTerrain.isConnected(rawBc, rawBr, targetCol, targetRow, 1)
                } else {
                    val anchor = AiDomainProfile.nearestPassableTile(landTerrain, rawBc, rawBr, maxRing = 3) ?: return false
                    val baseRange = (builderDef.builder?.range ?: 85f).toDouble()
                    val waterBonus = max(110.0, (builderDef.builder?.buildingRangeBonus ?: 0f).toDouble())
                    val workRangeWorld = baseRange + waterBonus
                    val tileSize = min(tw, th).toDouble()
                    val maxRangeTiles = max(4, (workRangeWorld / tileSize).toInt()).coerceAtMost(14)
                    val maxDistSq = (workRangeWorld + tileSize * 0.75).let { it * it }
                    val rStart = max(0, targetRow - maxRangeTiles)
                    val rEnd = min(h - 1, targetRow + maxRangeTiles)
                    val cStart = max(0, targetCol - maxRangeTiles)
                    val cEnd = min(w - 1, targetCol + maxRangeTiles)
                    for (lr in rStart..rEnd) {
                        val ly = lr * th + th * 0.5
                        val dy = ly - targetPos.y
                        if (dy * dy > maxDistSq) continue
                        for (lc in cStart..cEnd) {
                            val lx = lc * tw + tw * 0.5
                            val dx = lx - targetPos.x
                            if (dx * dx + dy * dy > maxDistSq) continue
                            if (!landTerrain.isUnknownCell(lc, lr) &&
                                !landTerrain.isBlocked(lc, lr) &&
                                landTerrain.isConnected(anchor.first, anchor.second, lc, lr, 1)
                            ) {
                                return true
                            }
                        }
                    }
                    false
                }
            }
        }
    }

    enum class BuildAttemptOutcome {
        ACCEPTED,
        NO_SITE_OR_BUILDER,
        BUDGET_HOLD,
    }

    fun tryConstructBuilding(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        budget: AiEconomyBudget,
        buildingEntryId: String,
        buildingDef: UnitDefinition,
        role: AiPlacementRole,
        priority: AiSpendPriority,
        baseAnchor: Position,
        threatTarget: Position?,
        idleBuilders: MutableList<UnitObservation>,
        excludedCells: MutableSet<Long>,
        sink: AiCommandSink,
    ): Boolean = tryConstructBuildingWithOutcome(
        context = context,
        roster = roster,
        observation = observation,
        budget = budget,
        buildingEntryId = buildingEntryId,
        buildingDef = buildingDef,
        role = role,
        priority = priority,
        baseAnchor = baseAnchor,
        threatTarget = threatTarget,
        idleBuilders = idleBuilders,
        excludedCells = excludedCells,
        sink = sink,
    ) == BuildAttemptOutcome.ACCEPTED

    fun tryConstructBuildingWithOutcome(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        budget: AiEconomyBudget,
        buildingEntryId: String,
        buildingDef: UnitDefinition,
        role: AiPlacementRole,
        priority: AiSpendPriority,
        baseAnchor: Position,
        threatTarget: Position?,
        idleBuilders: MutableList<UnitObservation>,
        excludedCells: MutableSet<Long>,
        sink: AiCommandSink,
    ): BuildAttemptOutcome {
        val defs = context.unitDefinitions
        val capableBuilders = idleBuilders.filter { b -> defs[b.typeId]?.canConstruct(buildingDef) == true }
        if (capableBuilders.isEmpty()) return BuildAttemptOutcome.NO_SITE_OR_BUILDER

        val price = AiEconomyBudget.sitePriceOf(buildingDef)
        // For non-factory buildings (generators, turrets, repair bays, silos), avoid running expensive ring placement
        // scans when the player cannot even afford the building yet. (Factories keep post-placement BUDGET_HOLD so
        // cross-sea AI holds cash for preferred sea/air factories instead of falling through to cheaper landFactory.)
        if (role != AiPlacementRole.FACTORY) {
            val minBurn = capableBuilders.minOf { b ->
                AiEconomyBudget.estimateConstructionBurnPerSec(buildingDef, defs[b.typeId])
            }
            if (!budget.canAuthorize(price, minBurn, priority)) return BuildAttemptOutcome.BUDGET_HOLD
        }
        if (max(observation.mapWidthTiles, observation.mapHeightTiles) > 128 &&
            failedPlacementSearchesThisStep >= MAX_FAILED_PLACEMENT_SEARCHES_PER_STEP
        ) {
            return BuildAttemptOutcome.NO_SITE_OR_BUILDER
        }

        val capableIds = capableBuilders.mapTo(HashSet()) { it.unitId }
        val passCache = activePlacementPassCache ?: placementAdvisor.createPassCache(context, observation).also {
            activePlacementPassCache = it
        }
        val placement = placementAdvisor.selectBuildingPlacementWithCache(
            context = context,
            roster = roster,
            observation = observation,
            buildingTypeId = buildingEntryId,
            baseAnchor = baseAnchor,
            role = role,
            threatDirectionTarget = threatTarget,
            constructorUnitIds = capableIds,
            excludedCells = excludedCells,
            passCache = passCache,
        ) ?: run {
            failedPlacementSearchesThisStep += 1
            return BuildAttemptOutcome.NO_SITE_OR_BUILDER
        }

        val chosenBuilder = selectBestConnectedBuilder(
            context = context,
            observation = observation,
            buildingDef = buildingDef,
            placement = placement,
            capableBuilders = capableBuilders,
        ) ?: return BuildAttemptOutcome.NO_SITE_OR_BUILDER

        val burn = AiEconomyBudget.estimateConstructionBurnPerSec(buildingDef, defs[chosenBuilder.typeId])
        if (!budget.canAuthorize(price, burn, priority)) return BuildAttemptOutcome.BUDGET_HOLD

        val actionId = sink.nextActionId("ai-bld")
        val res = sink.submit(
            BuildAction(
                actionId = actionId,
                actorPlayerId = context.playerId,
                unitId = chosenBuilder.unitId,
                buildingTypeId = buildingEntryId,
                target = placement.position,
                buildingNonce = nextHex32Nonce(context, observation.stepIndex),
                world = sink.world,
            ),
        )
        return if (res is ActionResult.Accepted) {
            for ((c, r) in placement.footprintCells) {
                excludedCells += AiPlacementAdvisor.packCell(c, r)
            }
            // Invalidate pass cache after placing a new factory so subsequent placements in the same tick see its exit halo
            if (buildingDef.production != null) {
                activePlacementPassCache = null
            }
            idleBuilders.remove(chosenBuilder)
            budget.recordInTransitBuildReservation(price, burn)
            pendingBuildsByBuilderId[chosenBuilder.unitId] = PendingBuildIntent(
                actionId = actionId,
                builderId = chosenBuilder.unitId,
                buildingTypeId = buildingEntryId,
                target = placement.position,
                footprintCells = placement.footprintCells,
                issuedStep = observation.stepIndex,
                lastBuilderPosition = chosenBuilder.position,
                lastProgressStep = observation.stepIndex,
            )
            BuildAttemptOutcome.ACCEPTED
        } else {
            recordSiteFailure(placement.footprintCells, observation.stepIndex, includeHalo = true)
            for ((c, r) in placement.footprintCells) {
                excludedCells += AiPlacementAdvisor.packCell(c, r)
            }
            BuildAttemptOutcome.NO_SITE_OR_BUILDER
        }
    }

    fun selectBestConnectedBuilder(
        context: AiMatchContext,
        observation: PlayerObservation,
        buildingDef: UnitDefinition,
        placement: AiPlacementCandidate,
        capableBuilders: List<UnitObservation>,
    ): UnitObservation? {
        if (capableBuilders.isEmpty()) return null
        if (capableBuilders.size == 1) return capableBuilders.first()
        val defs = context.unitDefinitions
        val tw = observation.tileWidth
        val th = observation.tileHeight
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val targetCol = placement.footprintCells.firstOrNull()?.first ?: AiDomainProfile.worldToCol(placement.position.x, tw, w)
        val targetRow = placement.footprintCells.firstOrNull()?.second ?: AiDomainProfile.worldToRow(placement.position.y, th, h)
        val isWaterFoundation = buildingDef.foundationMovementType == MovementType.WATER
        val landTerrain = context.navigationTerrain(MovementType.LAND)
        val waterTerrain = context.navigationTerrain(MovementType.WATER)

        val reachable = capableBuilders.filter { b ->
            val bDef = defs[b.typeId] ?: return@filter false
            canBuilderReachSite(
                builder = b,
                builderDef = bDef,
                targetCol = targetCol,
                targetRow = targetRow,
                targetPos = placement.position,
                isWaterFoundation = isWaterFoundation,
                observation = observation,
                landTerrain = landTerrain,
                waterTerrain = waterTerrain,
            )
        }
        return reachable.ifEmpty { capableBuilders }.minByOrNull { b ->
            hypot(b.position.x - placement.position.x, b.position.y - placement.position.y)
        }
    }


    fun reconcilePendingBuildsAndCooldowns(
        context: AiMatchContext,
        observation: PlayerObservation,
        ownAlive: List<UnitObservation>,
        sink: AiCommandSink,
    ): Set<String> {
        val nowStep = observation.stepIndex
        val expiredIter = siteCooldownUntilStep.entries.iterator()
        while (expiredIter.hasNext()) {
            if (expiredIter.next().value <= nowStep) {
                expiredIter.remove()
            }
        }
        if (pendingBuildsByBuilderId.isEmpty()) return emptySet()

        val cancelledBuilderIds = HashSet<String>()
        val rejectedIds = observation.actionResults
            .filterIsInstance<ActionResult.Rejected>()
            .mapTo(HashSet()) { it.actionId }
        val unavailableWorkerIds = observation.events
            .filter { it.kind == "construction-unavailable" && it.unitId != null }
            .mapNotNullTo(HashSet()) { it.unitId }

        val ownById = ownAlive.associateBy { it.unitId }
        val iter = pendingBuildsByBuilderId.entries.iterator()
        while (iter.hasNext()) {
            val (_, pending) = iter.next()
            if (pending.actionId in rejectedIds || pending.builderId in unavailableWorkerIds) {
                recordSiteFailure(pending.footprintCells, nowStep, includeHalo = pending.footprintCells.size > 1)
                iter.remove()
                continue
            }
            val builder = ownById[pending.builderId]
            if (builder == null) {
                // Builder died en route to site: blacklist the dangerous site so replacements don't suicide into the same trap!
                recordSiteFailure(pending.footprintCells, nowStep, includeHalo = true)
                iter.remove()
                continue
            }
            val foundationCreated = ownAlive.any { u ->
                u.typeId == pending.buildingTypeId &&
                    hypot(u.position.x - pending.target.x, u.position.y - pending.target.y) <= 36.0
            }
            if (foundationCreated) {
                iter.remove()
                continue
            }
            val movedDist = hypot(
                builder.position.x - pending.lastBuilderPosition.x,
                builder.position.y - pending.lastBuilderPosition.y,
            )
            if (movedDist >= STALLED_BUILD_MIN_PROGRESS_WORLD) {
                pending.lastBuilderPosition = builder.position
                pending.lastProgressStep = nowStep
            }
            val stillAssigned = builder.tasks.any { t ->
                (t.kind == UnitTaskKind.BUILD && t.buildingTypeId == pending.buildingTypeId) ||
                    t.kind == UnitTaskKind.CONSTRUCT
            }
            if (!stillAssigned && nowStep - pending.issuedStep >= 4L) {
                // Task vanished without spawning the building (e.g. site blocked on arrival or retry timeout)
                recordSiteFailure(pending.footprintCells, nowStep, includeHalo = pending.footprintCells.size > 1)
                iter.remove()
            } else if (nowStep - pending.lastProgressStep > STALLED_BUILD_WALK_TIMEOUT_STEPS &&
                builder.tasks.none { it.kind == UnitTaskKind.CONSTRUCT }
            ) {
                // Builder jammed with < 8 world units progress for > 6s: stop it & blacklist the jammed site
                sink.submit(
                    StopAction(
                        actionId = sink.nextActionId("ai-stop-bld"),
                        actorPlayerId = context.playerId,
                        unitId = builder.unitId,
                        world = sink.world,
                    ),
                )
                cancelledBuilderIds += builder.unitId
                recordSiteFailure(pending.footprintCells, nowStep, includeHalo = pending.footprintCells.size > 1)
                iter.remove()
            }
        }
        return cancelledBuilderIds
    }

    fun recordSiteFailure(
        cells: List<Pair<Int, Int>>,
        stepIndex: Long,
        includeHalo: Boolean,
    ) {
        for ((c, r) in cells) {
            val primaryKey = AiPlacementAdvisor.packCell(c, r)
            val fails = (siteFailureCounts[primaryKey] ?: 0) + 1
            siteFailureCounts[primaryKey] = fails
            val cooldownSteps = SITE_BASE_COOLDOWN_STEPS * (1L shl min(3, fails - 1))
            val until = stepIndex + cooldownSteps
            siteCooldownUntilStep[primaryKey] = max(siteCooldownUntilStep[primaryKey] ?: 0L, until)
            if (includeHalo) {
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val hk = AiPlacementAdvisor.packCell(c + dx, r + dy)
                        siteCooldownUntilStep[hk] = max(siteCooldownUntilStep[hk] ?: 0L, stepIndex + SITE_BASE_COOLDOWN_STEPS)
                    }
                }
            }
        }
    }

    companion object {
        private const val MAX_FAILED_PLACEMENT_SEARCHES_PER_STEP: Int = 3
        private const val SITE_BASE_COOLDOWN_STEPS: Long = 240L
        private const val STALLED_BUILD_WALK_TIMEOUT_STEPS: Long = 360L
        private const val STALLED_BUILD_MIN_PROGRESS_WORLD: Double = 8.0
    }
}
