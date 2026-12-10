package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal data class RememberedEnemyContact(
    val bucketKey: Long,
    var position: Position,
    var isBuilding: Boolean,
    var estimatedValue: Double,
    var lastSeenStep: Long,
    var ownerPlayerId: String? = null,
)

internal data class SquadOrderRecord(
    val target: Position,
    val issuedStep: Long,
    val isDefenseOrder: Boolean,
    val objectiveTarget: Position = target,
)

internal data class ScoutOrderRecord(
    val target: Position,
    val issuedStep: Long,
)

private enum class SquadMobilityCohort {
    GROUND,
    AMPHIBIOUS,
    AIR,
    NAVAL,
}

/**
 * Phase IX tactical combat, base-defense recall, fog-of-war scouting, human-ally follow-up, and
 * special-ordnance / experimental-slot / `HARD` repair reaction module (`ENG-P022-004` / `SPEC §3.3`–`§3.4`).
 *
 * Hard invariants (`ADR-019`):
 * - **Zero hardcoded unit IDs**;
 * - **Zero fog-of-war maphack** (consumes strictly fog-filtered [PlayerObservation] and [AiMatchContext]);
 * - **Always uses [AiCommandSink.submitGroupAttackMove] / [AiCommandSink.submitGroupMove]** for squad
 *   maneuvers to share flow fields and side-by-side landing claims;
 * - **Never submits `SurrenderAction`** — fights and sweeps sectors until natural match resolution.
 */
class AiTacticalSquadCoordinator(
    val placementAdvisor: AiPlacementAdvisor = AiPlacementAdvisor(),
) : AiTacticalModule {

    private val reachability = AiReachabilityAndGeometry()
    private val intelTracker = AiIntelAndThreatTracker(reachability)
    private val specialOrdnance = AiSpecialOrdnanceAndSlotDirector()
    private val fieldMaintenance = AiFieldMaintenanceAndRetreatDirector(placementAdvisor, reachability)

    private val fallbackUnitPartition = AiStepUnitPartition()
    private val ownAliveGrid = AiCoarseUnitGrid()
    private val ownCombatGrid = AiCoarseUnitGrid()
    private val hostileGrid = AiCoarseUnitGrid()
    private val hostileBuildingGrid = AiCoarseUnitGrid()
    private val armedHostileGrid = AiCoarseUnitGrid()

    private val squadOrdersByUnitId = LinkedHashMap<String, SquadOrderRecord>()
    private val scoutOrdersByUnitId = LinkedHashMap<String, ScoutOrderRecord>()

    private var lastStagingCount: Int = 0
    private var stagingUnchangedSinceStep: Long = 0L
    private var lastOffensiveDispatchStep: Long = 0L
    private var freshOffensiveWavesDispatched: Int = 0

    override fun onMatchStart(context: AiMatchContext, roster: AiRosterIndex) {
        resetState()
        intelTracker.onMatchStart(context)
    }

    override fun onMatchEnd() {
        resetState()
    }

    override fun currentProductionHints(): AiTacticalProductionHints = intelTracker.currentProductionHints()

    private fun resetState() {
        reachability.reset()
        intelTracker.reset()
        specialOrdnance.reset()
        fieldMaintenance.reset()
        fallbackUnitPartition.resetForMatch()
        ownAliveGrid.clear()
        ownCombatGrid.clear()
        hostileGrid.clear()
        hostileBuildingGrid.clear()
        armedHostileGrid.clear()
        squadOrdersByUnitId.clear()
        scoutOrdersByUnitId.clear()
        lastStagingCount = 0
        stagingUnchangedSinceStep = 0L
        lastOffensiveDispatchStep = 0L
        freshOffensiveWavesDispatched = 0
    }

    override fun onTacticalStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        sink: AiCommandSink,
    ) {
        onTacticalStep(context, roster, profile, observation, sink, stepContext = null)
    }

    override fun onTacticalStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        sink: AiCommandSink,
        stepContext: AiStepExecutionContext?,
    ) {
        val nowStep = observation.stepIndex
        reachability.beginStep(nowStep)
        val defs = context.unitDefinitions
        val partition = stepContext?.unitPartition ?: fallbackUnitPartition.also {
            it.populate(context, roster, observation)
        }

        val ownAlive = partition.ownAliveNonAttached
        val ownBuildings = partition.ownBuildings
        val ownMobileBuilders = partition.ownBuilders
        val ownRepairBays = partition.ownCompletedRepairBays
        val ownNukeSilos = partition.ownCompletedNukeSilos
        val ownAntiNukes = partition.ownCompletedAntiNukes
        val ownSlottedParents = partition.ownSlottedParents
        val visibleAlliedUnits = partition.visibleAlliedUnits
        val visibleHumanAllyCombat = partition.visibleHumanAllyCombat
        val visibleHostiles = partition.visibleHostiles
        val visibleHostileBuildings = partition.visibleHostileBuildings

        // Pure-combat fallback: only draft idle armed engineers into combat if zero buildings and zero combat units exist
        val ownMobileCombat: List<UnitObservation> = if (ownBuildings.isEmpty() && partition.ownMobileCombat.isEmpty()) {
            val drafted = ArrayList<UnitObservation>()
            for (b in ownMobileBuilders) {
                if (b.tasks.isEmpty() && roster.combatEntry(b.typeId) != null) {
                    drafted += b
                }
            }
            drafted
        } else {
            partition.ownMobileCombat
        }

        if (ownAlive.isEmpty()) return

        // Populate reusable 256px coarse spatial grids once for the entire tactical step (`ENG-P024-002`)
        ownAliveGrid.populate(ownAlive)
        ownCombatGrid.populate(ownMobileCombat)
        hostileGrid.populate(visibleHostiles)
        hostileBuildingGrid.populate(visibleHostileBuildings)
        armedHostileGrid.clear()
        for (i in 0 until visibleHostiles.size) {
            val h = visibleHostiles[i]
            if (context.unitIntrospections[h.typeId]?.canAttackUnits == true) {
                armedHostileGrid.add(h)
            }
        }

        val ownAliveIds = HashSet<String>(ownAlive.size * 2)
        for (i in 0 until ownAlive.size) ownAliveIds.add(ownAlive[i].unitId)
        pruneDeadUnitTracking(ownAliveIds, nowStep)

        val homeAnchor = reachability.resolveHomeAnchor(context, roster, partition)

        // 1. Update remembered enemy contacts, evict cleared sightings, and emit AA / anti-sub production hints
        intelTracker.updateRememberedContactsAndThreatHints(
            context = context,
            observation = observation,
            profile = profile,
            ownAlive = ownAlive,
            visibleHostiles = visibleHostiles,
            visibleHostileBuildings = visibleHostileBuildings,
            ownAliveGrid = ownAliveGrid,
            hostileGrid = hostileGrid,
            hostileBuildingGrid = hostileBuildingGrid,
            maxOwnAliveSightTiles = partition.maxOwnAliveSightTiles,
            homeAnchor = homeAnchor,
        )
        val intelSnapshot = intelTracker.snapshot()

        // 2. Special ordnance (nukes / anti-nukes), experimental attachment slot assembly, and submarine posture
        val budget = stepContext?.budget ?: AiEconomyBudget.evaluate(context, roster, profile, observation)
        val freezeNonEmergencySpend = stepContext?.freezeNonEmergencySpend == true
        val committedBuilderIds = stepContext?.committedBuilderIds ?: emptySet()
        specialOrdnance.runSpecialOrdnanceAndSlotStep(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            budget = budget,
            freezeNonEmergencySpend = freezeNonEmergencySpend,
            ownAlive = ownAlive,
            visibleAlliedUnits = visibleAlliedUnits,
            ownNukeSilos = ownNukeSilos,
            ownAntiNukes = ownAntiNukes,
            ownSlottedParents = ownSlottedParents,
            visibleHostiles = visibleHostiles,
            visibleHostileBuildings = visibleHostileBuildings,
            intel = intelSnapshot,
            hostileGrid = hostileGrid,
            hostileBuildingGrid = hostileBuildingGrid,
            ownAliveGrid = ownAliveGrid,
            sink = sink,
        )

        // 2.5 Protect freshly spawned units still exiting a factory footprint (and unstick any unit wedged inside)
        val exitingFactoryIds = reachability.protectAndUnstickFactoryDepartures(
            context = context,
            observation = observation,
            ownBuildings = ownBuildings,
            ownMobileCombat = ownMobileCombat,
            squadOrdersByUnitId = squadOrdersByUnitId,
            sink = sink,
        )

        // 3. `HARD` damaged unit retreat to repair bays / idle builders & active builder field maintenance (`SPEC §3.4`)
        val reservedRetreatingIds = if (profile.enableHardUnitRetreatRepair) {
            fieldMaintenance.runHardUnitRetreatStep(
                context = context,
                observation = observation,
                ownMobileCombat = ownMobileCombat.filter { it.unitId !in exitingFactoryIds },
                ownRepairBays = ownRepairBays,
                ownMobileBuilders = ownMobileBuilders,
                intel = intelSnapshot,
                hostileBuildingGrid = hostileBuildingGrid,
                homeAnchor = homeAnchor,
                sink = sink,
            )
        } else {
            fieldMaintenance.clearRetreatTracking()
            emptySet()
        }

        if (profile.enableActiveBuilderMaintenance) {
            fieldMaintenance.runActiveBuilderMaintenanceAndOutpostDefense(
                context = context,
                roster = roster,
                profile = profile,
                observation = observation,
                budget = budget,
                freezeNonEmergencySpend = freezeNonEmergencySpend,
                committedBuilderIds = committedBuilderIds,
                ownBuildings = ownBuildings,
                ownMobileCombat = ownMobileCombat,
                ownMobileBuilders = ownMobileBuilders,
                intel = intelSnapshot,
                armedHostileGrid = armedHostileGrid,
                homeAnchor = homeAnchor,
                sink = sink,
            )
        }

        // 4. Fog scouting (`MEMORY` and `NONE` hardcore fog — zero black-fog peeking)
        val activeScoutIds = runFogScoutingStep(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            ownBuildings = ownBuildings,
            ownMobileCombat = ownMobileCombat,
            reservedUnitIds = exitingFactoryIds + reservedRetreatingIds,
            visibleHostiles = visibleHostiles,
            homeAnchor = homeAnchor,
            sink = sink,
        )

        // 5. Base & extractor perimeter defense recall (`submitGroupAttackMove`)
        val activeDefenderIds = runBaseDefenseRecallStep(
            context = context,
            roster = roster,
            observation = observation,
            ownBuildings = ownBuildings,
            ownMobileCombat = ownMobileCombat,
            excludedUnitIds = exitingFactoryIds + reservedRetreatingIds + activeScoutIds,
            visibleHostiles = visibleHostiles,
            sink = sink,
        )

        // 6. 2v2 human-ally follow-up detection (lowers staging threshold without pulling committed squads off-map)
        val allyEngagementZone = detectHumanAllyCombatZone(
            context = context,
            visibleHumanAllyCombat = visibleHumanAllyCombat,
            visibleHostiles = visibleHostiles,
        )

        // 7. Mobility-cohort offensive staging, shared flow-field attack-move, and sector-sweep endgame mop-up
        runOffensiveSquadPushAndMopUp(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            ownBuildings = ownBuildings,
            ownMobileCombat = ownMobileCombat,
            excludedUnitIds = exitingFactoryIds + reservedRetreatingIds + activeScoutIds + activeDefenderIds,
            visibleHostiles = visibleHostiles,
            visibleHostileBuildings = visibleHostileBuildings,
            maxOwnCombatSightTiles = max(partition.maxOwnCombatSightTiles, partition.maxOwnAliveSightTiles),
            allyEngagementZone = allyEngagementZone,
            homeAnchor = homeAnchor,
            sink = sink,
        )
    }

    private fun pruneDeadUnitTracking(ownAliveIds: Set<String>, nowStep: Long) {
        squadOrdersByUnitId.keys.retainAll(ownAliveIds)
        scoutOrdersByUnitId.keys.retainAll(ownAliveIds)
        reachability.pruneDeadUnits(ownAliveIds)
        fieldMaintenance.pruneDeadUnits(ownAliveIds)
        specialOrdnance.pruneDeadUnits(ownAliveIds)
        intelTracker.pruneExpiredCooldowns(nowStep)
    }

    private fun runBaseDefenseRecallStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        ownBuildings: List<UnitObservation>,
        ownMobileCombat: List<UnitObservation>,
        excludedUnitIds: Set<String>,
        visibleHostiles: List<UnitObservation>,
        sink: AiCommandSink,
    ): Set<String> {
        if (ownBuildings.isEmpty() || visibleHostiles.isEmpty() || ownMobileCombat.isEmpty()) return emptySet()

        val commandBaseIds = roster.commandBaseTypeIds
        val turretIds = roster.allTurretTypeIds
        val alertRadiusSq = DEFENSE_ALERT_RADIUS_WORLD * DEFENSE_ALERT_RADIUS_WORLD
        val rankedThreats = ArrayList<Pair<UnitObservation, Double>>()

        for (h in visibleHostiles) {
            val hIntro = context.unitIntrospections[h.typeId]
            val armedBonus = if (hIntro?.canAttackUnits == true) 240.0 else -500.0
            var bestForHostile = Double.NEGATIVE_INFINITY
            for (b in ownBuildings) {
                // Do not pull offensive armies back to defend disposable midfield turrets built far from base/economy
                if (b.typeId in turretIds) continue
                val dSq = aiDistSq(h.position, b.position)
                if (dSq > alertRadiusSq) continue
                val assetWeight = when {
                    b.typeId in commandBaseIds -> 300.0
                    roster.factoryEntry(b.typeId) != null -> 220.0
                    else -> 140.0
                }
                val score = assetWeight + armedBonus - kotlin.math.sqrt(dSq) * 0.35
                if (score > bestForHostile) {
                    bestForHostile = score
                }
            }
            if (bestForHostile > Double.NEGATIVE_INFINITY) {
                rankedThreats += h to bestForHostile
            }
        }
        if (rankedThreats.isEmpty()) return emptySet()
        rankedThreats.sortByDescending { it.second }

        val nowStep = observation.stepIndex
        val defs = context.unitDefinitions
        var selectedThreat: UnitObservation? = null
        var candidateDefenders: List<UnitObservation> = emptyList()

        // Pick the highest-urgency perimeter threat that at least one non-excluded defender can actually engage and reach (`B-03`)
        for ((h, _) in rankedThreats) {
            val hDef = defs[h.typeId]
            val responders = ownMobileCombat
                .filter { u ->
                    if (u.unitId in excludedUnitIds) return@filter false
                    val entry = roster.combatEntry(u.typeId) ?: return@filter false
                    if (entry.isDedicatedScout) return@filter false
                    if (!reachability.canUnitEngageTarget(context, entry, u, h, hDef)) return@filter false
                    val distToThreatSq = aiDistSq(u.position, h.position)
                    if (distToThreatSq > DEFENSE_RECALL_MAX_DISTANCE_WORLD * DEFENSE_RECALL_MAX_DISTANCE_WORLD) return@filter false
                    // Do not pull forward assault units that are already attacking an enemy building far from home!
                    val assaultingEnemyBase = distToThreatSq > 420.0 * 420.0 &&
                        hostileBuildingGrid.hasAnyWithinRadius(u.position.x, u.position.y, 340.0)
                    if (assaultingEnemyBase) return@filter false
                    reachability.resolveReachableCombatTarget(context, observation, u, h.position) != null
                }
                .sortedBy { u -> aiDistSq(u.position, h.position) }
            if (responders.isNotEmpty()) {
                selectedThreat = h
                candidateDefenders = responders
                break
            }
        }

        val threat = selectedThreat ?: return emptySet()

        // Estimate local raiding force value near threat so we recall proportional nearby defenders
        // and NEVER yank an entire offensive invasion fleet away from the enemy's own base!
        var localRaiderValue = 0.0
        hostileGrid.forEachWithinRadius(threat.position.x, threat.position.y, 320.0) { h ->
            localRaiderValue += (context.unitIntrospections[h.typeId]?.cost ?: 350L).toDouble()
        }
        val maxRecallBudgetValue = max(1_400.0, localRaiderValue * 2.4)

        val defenders = ArrayList<UnitObservation>()
        val needsCommandUnits = ArrayList<UnitObservation>()
        var recalledValue = 0.0

        for (u in candidateDefenders) {
            if (defenders.size >= 2 && recalledValue >= maxRecallBudgetValue) break
            val targetForUnit = reachability.resolveReachableCombatTarget(context, observation, u, threat.position) ?: continue
            defenders += u
            recalledValue += (context.unitIntrospections[u.typeId]?.cost ?: 350L).toDouble()

            val prev = squadOrdersByUnitId[u.unitId]
            val alreadyResponding = prev != null && prev.isDefenseOrder &&
                aiDistSq(prev.target, targetForUnit) <= 130.0 * 130.0 &&
                nowStep - prev.issuedStep < DEFENSE_REISSUE_COOLDOWN_STEPS &&
                u.tasks.isNotEmpty()
            if (!alreadyResponding) {
                needsCommandUnits += u
            }
        }

        if (needsCommandUnits.isNotEmpty()) {
            dispatchUnitsByCohortAttackMove(
                context = context,
                observation = observation,
                units = needsCommandUnits,
                rawObjective = threat.position,
                isDefenseOrder = true,
                sink = sink,
            )
        }
        return defenders.mapTo(LinkedHashSet()) { it.unitId }
    }

    private fun runFogScoutingStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        ownBuildings: List<UnitObservation>,
        ownMobileCombat: List<UnitObservation>,
        reservedUnitIds: Set<String>,
        visibleHostiles: List<UnitObservation>,
        homeAnchor: Position,
        sink: AiCommandSink,
    ): Set<String> {
        if (profile.scoutCount <= 0 || ownMobileCombat.isEmpty()) return emptySet()
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        if (w <= 0 || h <= 0 || tw <= 0 || th <= 0) return emptySet()

        val turretIds = roster.allTurretTypeIds
        val baseUnderArmedRaid = visibleHostiles.any { hostile ->
            context.unitIntrospections[hostile.typeId]?.canAttackUnits == true &&
                ownBuildings.any { b ->
                    b.typeId !in turretIds &&
                        aiDistSq(hostile.position, b.position) <= DEFENSE_ALERT_RADIUS_WORLD * DEFENSE_ALERT_RADIUS_WORLD
                }
        }

        val hasAnyFog = intelTracker.sampleMapHasUnexploredCells(observation)
        val rememberedContacts = intelTracker.snapshot().rememberedContacts
        val hasKnownEnemyBase = visibleHostiles.any { context.unitDefinitions[it.typeId]?.building != null } ||
            rememberedContacts.any { it.isBuilding }
        // Keep 1 cheap scout refreshing fog once enemy base is located; never pull 2 mainline combat units off the siege!
        val desiredScouts = when {
            hasAnyFog && !hasKnownEnemyBase -> profile.scoutCount
            hasAnyFog || (visibleHostiles.isEmpty() && rememberedContacts.isEmpty()) -> min(1, profile.scoutCount)
            else -> 0
        }
        if (desiredScouts <= 0) {
            scoutOrdersByUnitId.clear()
            return emptySet()
        }

        val scoutTypeIds = roster.scoutUnitTypeIds
        val activeScouts = ArrayList<UnitObservation>()

        // Retain existing live scouts first
        for (u in ownMobileCombat) {
            if (activeScouts.size >= desiredScouts) break
            if (u.unitId in reservedUnitIds) continue
            val cost = context.unitIntrospections[u.typeId]?.cost ?: 0L
            if (u.unitId in scoutOrdersByUnitId && (u.typeId in scoutTypeIds || cost <= 1_100L)) {
                activeScouts += u
            }
        }

        // Recruit additional fast/cheap units (`<= $550`, or fast T2 air/recon `<= $1,100` when army >= 4) if below desiredScouts
        if (activeScouts.size < desiredScouts) {
            val activeIds = activeScouts.mapTo(HashSet()) { it.unitId }
            val candidates = ownMobileCombat
                .filter { u ->
                    if (u.unitId in reservedUnitIds || u.unitId in activeIds) return@filter false
                    val entry = roster.combatEntry(u.typeId)
                    val intro = context.unitIntrospections[u.typeId]
                    val cost = intro?.cost ?: Long.MAX_VALUE
                    val speed = intro?.moveSpeed ?: 0.0
                    val isDedicatedScout = entry?.isDedicatedScout == true
                    val isCheapFastUnit = !baseUnderArmedRaid &&
                        (u.typeId in scoutTypeIds || (cost <= 550L && speed >= 0.80))
                    val isMidTierFastRecon = !baseUnderArmedRaid && ownMobileCombat.size >= 4 && cost <= 1_100L &&
                        (entry?.domain == AiCombatDomain.AIR || speed >= 1.10)
                    isDedicatedScout || (isCheapFastUnit && (u.typeId in scoutTypeIds || ownMobileCombat.size >= 2)) || isMidTierFastRecon
                }
                .sortedWith(
                    compareBy<UnitObservation> { u -> if (u.typeId in scoutTypeIds) 0 else 1 }
                        .thenBy { u -> if ((context.unitIntrospections[u.typeId]?.cost ?: Long.MAX_VALUE) <= 550L) 0 else 1 }
                        .thenBy { u -> if (roster.combatEntry(u.typeId)?.domain == AiCombatDomain.AIR) 0 else 1 }
                        .thenBy { u -> context.unitIntrospections[u.typeId]?.cost ?: Long.MAX_VALUE }
                        .thenByDescending { u -> context.unitIntrospections[u.typeId]?.moveSpeed ?: 0.0 },
                )
            for (cand in candidates) {
                if (activeScouts.size >= desiredScouts) break
                activeScouts += cand
            }
        }

        val nowStep = observation.stepIndex
        val mapScale = max(100, max(w, h)).toLong()
        val scoutWaypointTimeoutSteps = (SCOUT_WAYPOINT_TIMEOUT_STEPS * mapScale) / 100L
        val resultIds = LinkedHashSet<String>()
        for ((idx, scout) in activeScouts.withIndex()) {
            resultIds += scout.unitId
            val prev = scoutOrdersByUnitId[scout.unitId]
            val reachedPrev = prev != null &&
                hypot(scout.position.x - prev.target.x, scout.position.y - prev.target.y) <= 130.0
            val idle = scout.tasks.isEmpty()
            val timedOut = prev == null || (nowStep - prev.issuedStep >= scoutWaypointTimeoutSteps)

            // Unarmed scouts pull away if they stumble into armed enemies
            val scoutIntro = context.unitIntrospections[scout.typeId]
            val threatenedClose = scoutIntro?.canAttackUnits == false && visibleHostiles.any { h ->
                hypot(h.position.x - scout.position.x, h.position.y - scout.position.y) <= 230.0
            }
            if (threatenedClose) {
                sink.submitGroupMove(listOf(scout.unitId), homeAnchor)
                scoutOrdersByUnitId[scout.unitId] = ScoutOrderRecord(homeAnchor, nowStep)
                continue
            }

            if (prev == null || reachedPrev || idle || timedOut) {
                val nextWaypoint = intelTracker.selectNextScoutWaypoint(
                    context = context,
                    observation = observation,
                    scout = scout,
                    homeAnchor = homeAnchor,
                    scoutOrdinal = idx,
                    nowStep = nowStep,
                )
                if (nextWaypoint != null) {
                    val canFight = scoutIntro?.canAttackUnits == true
                    if (canFight) {
                        sink.submitGroupAttackMove(listOf(scout.unitId), nextWaypoint)
                    } else {
                        sink.submitGroupMove(listOf(scout.unitId), nextWaypoint)
                    }
                    scoutOrdersByUnitId[scout.unitId] = ScoutOrderRecord(nextWaypoint, nowStep)
                }
            }
        }
        scoutOrdersByUnitId.keys.retainAll(resultIds)
        return resultIds
    }

    private data class AllyCombatZone(
        val position: Position,
        val engagedHostiles: List<UnitObservation>,
    )

    private fun detectHumanAllyCombatZone(
        context: AiMatchContext,
        visibleHumanAllyCombat: List<UnitObservation>,
        visibleHostiles: List<UnitObservation>,
    ): AllyCombatZone? {
        if (visibleHumanAllyCombat.isEmpty() || visibleHostiles.isEmpty()) return null
        val hostileById = visibleHostiles.associateBy { it.unitId }

        for (ally in visibleHumanAllyCombat) {
            val directTarget = ally.attackTargetId?.let { hostileById[it] }
            if (directTarget != null) {
                val cluster = visibleHostiles.filter { h ->
                    hypot(h.position.x - directTarget.position.x, h.position.y - directTarget.position.y) <= 280.0
                }
                return AllyCombatZone(directTarget.position, cluster.ifEmpty { listOf(directTarget) })
            }
            val intro = context.unitIntrospections[ally.typeId]
            val engageRadius = max(280.0, (intro?.effectiveMaxAttackRange ?: 150.0) + 130.0)
            val nearbyEnemy = visibleHostiles.minByOrNull { h ->
                hypot(h.position.x - ally.position.x, h.position.y - ally.position.y)
            }
            if (nearbyEnemy != null &&
                hypot(nearbyEnemy.position.x - ally.position.x, nearbyEnemy.position.y - ally.position.y) <= engageRadius
            ) {
                val cluster = visibleHostiles.filter { h ->
                    hypot(h.position.x - nearbyEnemy.position.x, h.position.y - nearbyEnemy.position.y) <= 280.0
                }
                return AllyCombatZone(nearbyEnemy.position, cluster.ifEmpty { listOf(nearbyEnemy) })
            }
        }
        return null
    }

    private fun runOffensiveSquadPushAndMopUp(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        ownBuildings: List<UnitObservation>,
        ownMobileCombat: List<UnitObservation>,
        excludedUnitIds: Set<String>,
        visibleHostiles: List<UnitObservation>,
        visibleHostileBuildings: List<UnitObservation>,
        maxOwnCombatSightTiles: Int,
        allyEngagementZone: AllyCombatZone?,
        homeAnchor: Position,
        sink: AiCommandSink,
    ) {
        if (ownMobileCombat.isEmpty()) return
        val nowStep = observation.stepIndex
        val defs = context.unitDefinitions

        val hasAnyProductionBuilding = ownBuildings.any { defs[it.typeId]?.production != null }
        val stagingUnits = ArrayList<UnitObservation>()
        val forwardPressUnits = ArrayList<UnitObservation>()
        var committedFieldAttackers = 0

        for (u in ownMobileCombat) {
            if (u.unitId in excludedUnitIds) continue
            val entry = roster.combatEntry(u.typeId) ?: continue
            if (entry.isDedicatedScout) continue

            val prev = squadOrdersByUnitId[u.unitId]
            if (prev == null || prev.isDefenseOrder) {
                stagingUnits += u
                continue
            }

            val effectiveRange = max(95.0, entry.introspection.effectiveMaxAttackRange * 0.85)
            val activelyFiring = u.attackTargetId != null || hostileGrid.anyWithinRadius(u.position.x, u.position.y, effectiveRange) { h ->
                reachability.canUnitEngageTarget(context, entry, u, h, defs[h.typeId])
            }
            val distToPrevTargetSq = aiDistSq(u.position, prev.target)
            val tilePx = max(observation.tileWidth, observation.tileHeight).toDouble()
            val maxCombatSightPx = max(165.0, tilePx * max(12, maxOwnCombatSightTiles).toDouble() * 0.72)
            val targetSpotVisiblyCleared = AiWideFrontAnchorPlanner.isOrderSpotVisiblyCleared(
                prev = prev,
                activelyFiring = activelyFiring,
                defs = defs,
                tilePx = tilePx,
                maxCombatSightPx = maxCombatSightPx,
                ownCombatGrid = ownCombatGrid,
                hostileGrid = hostileGrid,
                hostileBuildingGrid = hostileBuildingGrid,
            )
            val clearedAssignedSpot = (distToPrevTargetSq <= 165.0 * 165.0 && !activelyFiring) || targetSpotVisiblyCleared
            val idleOutOfRange = u.tasks.isEmpty() && !activelyFiring
            val mapScale = max(100, max(observation.mapWidthTiles, observation.mapHeightTiles)).toLong()
            val squadLongMarchTimeoutSteps = (SQUAD_LONG_MARCH_TIMEOUT_STEPS * mapScale) / 100L
            val orderTimedOut = nowStep - prev.issuedStep >= squadLongMarchTimeoutSteps && !activelyFiring

            if (idleOutOfRange || clearedAssignedSpot) {
                val isForwardInField = aiDistSq(u.position, homeAnchor) > 320.0 * 320.0
                val hasKnownForwardObjective = isForwardInField && (
                    targetSpotVisiblyCleared ||
                        hostileGrid.anyWithinRadius(u.position.x, u.position.y, 560.0) { h ->
                            reachability.canUnitEngageTarget(context, entry, u, h, defs[h.typeId]) &&
                                reachability.canUnitReachWithinWeaponRange(context, observation, u, entry, h.position)
                        } || intelTracker.snapshot().rememberedContacts.any { c ->
                            c.isBuilding && aiDistSq(c.position, u.position) <= 900.0 * 900.0
                        } || intelTracker.unvisitedHostileSpawns(context, observation, u.position).isNotEmpty()
                )

                if (hasKnownForwardObjective) {
                    forwardPressUnits += u
                } else {
                    stagingUnits += u
                }
            } else if (orderTimedOut) {
                stagingUnits += u
            } else {
                committedFieldAttackers += 1
            }
        }

        // Immediately press forward combat survivors onto nearby visible/remembered enemy targets so squads never
        // freeze mid-map waiting for home-base wave thresholds!
        if (forwardPressUnits.isNotEmpty()) {
            val pressByCohort = groupUnitsByMobilityCohort(defs, forwardPressUnits)
            for ((_, cohortUnits) in pressByCohort) {
                val pressTarget = selectBestOffensiveObjective(
                    context = context,
                    roster = roster,
                    observation = observation,
                    squadSampleUnits = cohortUnits,
                    visibleHostiles = visibleHostiles,
                    visibleHostileBuildings = visibleHostileBuildings,
                    homeAnchor = homeAnchor,
                    nowStep = nowStep,
                ) ?: continue
                dispatchSingleCohortAttackMove(
                    context = context,
                    observation = observation,
                    cohortUnits = cohortUnits,
                    rawObjective = pressTarget,
                    isDefenseOrder = false,
                    sink = sink,
                )
            }
        }

        if (stagingUnits.isEmpty()) return

        val anyFactoryActivelyProducing = observation.factoryQueues.any { it.items.isNotEmpty() }
        if (stagingUnits.size != lastStagingCount) {
            lastStagingCount = stagingUnits.size
            stagingUnchangedSinceStep = nowStep
        }
        val totalStagingValue = stagingUnits.sumOf { u ->
            (context.unitIntrospections[u.typeId]?.cost ?: 300L).toDouble()
        }
        val hasActiveFrontArmy = committedFieldAttackers >= max(3, profile.squadMinUnits / 2)
        val longIdleReinforcementReady = hasActiveFrontArmy &&
            stagingUnits.size >= 3 &&
            totalStagingValue >= 1_800.0 &&
            (nowStep - lastOffensiveDispatchStep) >= LONG_IDLE_REINFORCEMENT_STEPS
        val stalledStagingTooLong = longIdleReinforcementReady ||
            (!anyFactoryActivelyProducing && (nowStep - stagingUnchangedSinceStep) >= STAGING_MOPUP_FORCE_STEPS) ||
            (!anyFactoryActivelyProducing && stagingUnits.isNotEmpty() && (nowStep - lastOffensiveDispatchStep) >= STAGING_HARD_MAX_WAIT_STEPS)

        // Only lower staging threshold for 2v2 human-ally follow-up if at least one staged unit can actually reach and engage the ally combat zone (`B-04`)
        val allyZoneAssistableByStaging = allyEngagementZone != null && stagingUnits.any { u ->
            val entry = roster.combatEntry(u.typeId) ?: return@any false
            allyEngagementZone.engagedHostiles.any { h ->
                reachability.canUnitEngageTarget(context, entry, u, h, defs[h.typeId]) &&
                    reachability.canUnitReachWithinWeaponRange(context, observation, u, entry, h.position)
            }
        }

        // Income-bounded wave mass escalation (`SPEC §4`): `HARD` concentrates larger mid/late-game base-cracking
        // waves (`$3,400 -> $6,800+`) and streams continuous reinforcements while an attack is underway; `EASY` stays loose.
        val ownGrossIncomePerSec = ownBuildings.sumOf { b ->
            if (b.constructionProgress < 1f) 0.0
            else (context.unitIntrospections[b.typeId]?.passiveIncomePerSecond ?: 0.0)
        } * context.rules.incomeMultiplier.toDouble()
        val escalationLevel = min(profile.maxWaveEscalationSteps, freshOffensiveWavesDispatched)
        val escalatedBaseValue = if (escalationLevel > 0 && profile.waveEscalationStepMultiplier > 0.0) {
            val rawEscalated = profile.squadMinTotalValue * (1.0 + profile.waveEscalationStepMultiplier * escalationLevel)
            if (ownGrossIncomePerSec > 0.0) {
                min(rawEscalated, max(profile.squadMinTotalValue, ownGrossIncomePerSec * 85.0))
            } else {
                profile.squadMinTotalValue
            }
        } else {
            profile.squadMinTotalValue
        }
        val escalatedBaseUnits = profile.squadMinUnits + escalationLevel

        val minUnitsRequired = when {
            !hasAnyProductionBuilding || stalledStagingTooLong -> 1
            allyZoneAssistableByStaging -> max(2, profile.squadMinUnits / 2)
            hasActiveFrontArmy -> max(4, profile.squadMinUnits)
            else -> escalatedBaseUnits
        }
        val minValueRequired = when {
            !hasAnyProductionBuilding || stalledStagingTooLong -> 0.0
            allyZoneAssistableByStaging -> profile.squadMinTotalValue * 0.45
            hasActiveFrontArmy -> max(2_400.0, profile.squadMinTotalValue * 0.85)
            else -> escalatedBaseValue
        }

        // Require BOTH sufficient combat mass (`totalStagingValue >= minValueRequired`) AND unit count
        // (unless the wave already packs `>= 1.45x` value in heavy T2/T3 capital units), preventing 6 cheap $350 T1
        // tanks (`$2,100`) from suiciding piecemeal into a 4,000-HP Command Center!
        val hasEnoughCountOrCapitalMass = stagingUnits.size >= minUnitsRequired ||
            (minValueRequired > 0.0 && totalStagingValue >= minValueRequired * 2.5) ||
            (minValueRequired > 0.0 && totalStagingValue >= minValueRequired * 1.45 && stagingUnits.size >= max(2, minUnitsRequired / 2))
        if (totalStagingValue < minValueRequired || !hasEnoughCountOrCapitalMass) {
            return
        }

        // Never let offshore naval `longIdleReinforcementReady` force 1-2 lone aircraft to suicide into an AA-armed Command Center;
        // only release small air groups if we have 0 factories left, ally needs urgent help, or factories have been idle for 25s+.
        val airReallyStalled = !anyFactoryActivelyProducing &&
            (nowStep - stagingUnchangedSinceStep) >= (STAGING_HARD_MAX_WAIT_STEPS * 2L)
        val holdSmallAirTrickle = hasAnyProductionBuilding && !airReallyStalled && !allyZoneAssistableByStaging
        val minAirCohortUnits = if (holdSmallAirTrickle) min(3, max(3, minUnitsRequired)) else 1
        val minAirCohortValue = if (holdSmallAirTrickle) max(2_400.0, minValueRequired) else 0.0

        val byCohort = groupUnitsByMobilityCohort(defs, stagingUnits)
        var anyDispatched = false
        for ((cohort, cohortUnits) in byCohort) {
            if (cohort == SquadMobilityCohort.AIR && holdSmallAirTrickle) {
                val airValue = cohortUnits.sumOf { (context.unitIntrospections[it.typeId]?.cost ?: 250L).toDouble() }
                if (cohortUnits.size < minAirCohortUnits && airValue < minAirCohortValue) {
                    // Hold small air groups until enough aircraft stage to punch through a 4,000-HP Command Center / AA!
                    continue
                }
            }
            // Verify per-cohort reachability & engageability before routing to ally combat zone (`B-04`)
            val cohortAllyTarget = if (allyEngagementZone != null && cohortUnits.any { u ->
                    val entry = roster.combatEntry(u.typeId) ?: return@any false
                    allyEngagementZone.engagedHostiles.any { h ->
                        reachability.canUnitEngageTarget(context, entry, u, h, defs[h.typeId]) &&
                            reachability.canUnitReachWithinWeaponRange(context, observation, u, entry, h.position)
                    }
                }
            ) {
                allyEngagementZone.position
            } else {
                null
            }

            val cohortObjective = cohortAllyTarget
                ?: selectBestOffensiveObjective(
                    context = context,
                    roster = roster,
                    observation = observation,
                    squadSampleUnits = cohortUnits,
                    visibleHostiles = visibleHostiles,
                    visibleHostileBuildings = visibleHostileBuildings,
                    homeAnchor = homeAnchor,
                    nowStep = nowStep,
                ) ?: continue

            if (dispatchSingleCohortAttackMove(
                    context = context,
                    observation = observation,
                    cohortUnits = cohortUnits,
                    rawObjective = cohortObjective,
                    isDefenseOrder = false,
                    sink = sink,
                )
            ) {
                anyDispatched = true
            }
        }
        if (anyDispatched) {
            if (!hasActiveFrontArmy && !stalledStagingTooLong) {
                freshOffensiveWavesDispatched += 1
            }
            stagingUnchangedSinceStep = nowStep
            lastOffensiveDispatchStep = nowStep
        }
    }

    private fun groupUnitsByMobilityCohort(
        defs: Map<String, UnitDefinition>,
        units: List<UnitObservation>,
    ): Map<SquadMobilityCohort, List<UnitObservation>> {
        val byCohort = LinkedHashMap<SquadMobilityCohort, MutableList<UnitObservation>>()
        for (u in units) {
            val moveType = defs[u.typeId]?.movement?.type ?: MovementType.LAND
            val cohort = when (moveType) {
                MovementType.AIR -> SquadMobilityCohort.AIR
                MovementType.WATER -> SquadMobilityCohort.NAVAL
                MovementType.HOVER, MovementType.OVER_CLIFF_WATER -> SquadMobilityCohort.AMPHIBIOUS
                MovementType.LAND, MovementType.OVER_CLIFF, MovementType.NONE -> SquadMobilityCohort.GROUND
            }
            byCohort.getOrPut(cohort) { ArrayList() }.add(u)
        }
        return byCohort
    }

    private fun dispatchUnitsByCohortAttackMove(
        context: AiMatchContext,
        observation: PlayerObservation,
        units: List<UnitObservation>,
        rawObjective: Position,
        isDefenseOrder: Boolean,
        sink: AiCommandSink,
    ) {
        if (units.isEmpty()) return
        val byCohort = groupUnitsByMobilityCohort(context.unitDefinitions, units)
        for ((_, cohortUnits) in byCohort) {
            dispatchSingleCohortAttackMove(
                context = context,
                observation = observation,
                cohortUnits = cohortUnits,
                rawObjective = rawObjective,
                isDefenseOrder = isDefenseOrder,
                sink = sink,
            )
        }
    }

    private fun dispatchSingleCohortAttackMove(
        context: AiMatchContext,
        observation: PlayerObservation,
        cohortUnits: List<UnitObservation>,
        rawObjective: Position,
        isDefenseOrder: Boolean,
        sink: AiCommandSink,
    ): Boolean {
        if (cohortUnits.isEmpty()) return false
        val nowStep = observation.stepIndex
        val resolvedTarget = cohortUnits.firstNotNullOfOrNull { u ->
            reachability.resolveReachableCombatTarget(context, observation, u, rawObjective)
        } ?: cohortUnits.firstNotNullOfOrNull { u ->
            intelTracker.selectNextSweepSectorPosition(context, observation, u, nowStep)
        } ?: return false
        val eligibleUnits = cohortUnits
            .filter { u ->
                if (reachability.resolveReachableCombatTarget(context, observation, u, resolvedTarget) == null) return@filter false
                val prev = squadOrdersByUnitId[u.unitId]
                val sameTargetOrObjective = prev != null && (
                    hypot(prev.target.x - resolvedTarget.x, prev.target.y - resolvedTarget.y) <= 130.0 ||
                        hypot(prev.objectiveTarget.x - resolvedTarget.x, prev.objectiveTarget.y - resolvedTarget.y) <= 130.0
                    )
                val alreadyExecutingSameOrder = prev != null &&
                    prev.isDefenseOrder == isDefenseOrder &&
                    sameTargetOrObjective &&
                    (nowStep - prev.issuedStep) < DEFENSE_REISSUE_COOLDOWN_STEPS &&
                    u.tasks.isNotEmpty()
                !alreadyExecutingSameOrder
            }
        if (eligibleUnits.isEmpty()) return false

        val dispatchBuckets = AiWideFrontAnchorPlanner.planDispatchBuckets(
            context = context,
            observation = observation,
            eligibleUnits = eligibleUnits,
            resolvedTarget = resolvedTarget,
            isDefenseOrder = isDefenseOrder,
            squadOrdersByUnitId = squadOrdersByUnitId,
        )

        for (bucket in dispatchBuckets) {
            sink.submitGroupAttackMove(
                unitIds = bucket.unitIds,
                target = bucket.anchor,
                cohortEscort = false,
                append = false,
            )
            for (uid in bucket.unitIds) {
                squadOrdersByUnitId[uid] = SquadOrderRecord(
                    target = bucket.anchor,
                    issuedStep = nowStep,
                    isDefenseOrder = isDefenseOrder,
                    objectiveTarget = resolvedTarget,
                )
            }
        }
        return true
    }

    private fun deduplicateSquadRepresentatives(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        squadSampleUnits: List<UnitObservation>,
    ): Pair<List<UnitObservation>, List<UnitObservation>> {
        val defs = context.unitDefinitions
        val reachabilityByDomainComp = LinkedHashMap<Long, UnitObservation>(4)
        val combatByBucket = LinkedHashMap<Long, Pair<UnitObservation, Double>>(8)
        val extraSlottedCombat = ArrayList<UnitObservation>()

        for (u in squadSampleUnits) {
            val moveType = defs[u.typeId]?.movement?.type ?: MovementType.LAND
            val compId = reachability.resolveUnitComponentId(context, observation, u)
            if (compId == 0) continue
            val reachKey = (moveType.ordinal.toLong() shl 32) or (compId.toLong() and 0xFFFF_FFFFL)
            reachabilityByDomainComp.putIfAbsent(reachKey, u)

            val entry = roster.combatEntry(u.typeId)
            if (entry?.hasAttachmentSlots == true) {
                extraSlottedCombat.add(u)
                continue
            }
            val engageMask = if (entry == null) {
                0
            } else {
                (if (entry.canAttackLand) 1 else 0) or
                    (if (entry.canAttackAir) 2 else 0) or
                    (if (entry.canAttackUnderwater) 4 else 0) or
                    8
            }
            val combatKey = (reachKey shl 4) or engageMask.toLong()
            val range = entry?.introspection?.effectiveMaxAttackRange ?: 0.0
            val prev = combatByBucket[combatKey]
            if (prev == null || range > prev.second) {
                combatByBucket[combatKey] = u to range
            }
        }
        val reachReps = ArrayList<UnitObservation>(reachabilityByDomainComp.size)
        for (rep in reachabilityByDomainComp.values) reachReps.add(rep)
        val combatReps = ArrayList<UnitObservation>(combatByBucket.size + extraSlottedCombat.size)
        for ((rep, _) in combatByBucket.values) combatReps.add(rep)
        combatReps.addAll(extraSlottedCombat)
        return reachReps to combatReps
    }

    private fun selectBestOffensiveObjective(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        squadSampleUnits: List<UnitObservation>,
        visibleHostiles: List<UnitObservation>,
        visibleHostileBuildings: List<UnitObservation>,
        homeAnchor: Position,
        nowStep: Long,
    ): Position? {
        val squadCenter = reachability.averagePosition(squadSampleUnits) ?: homeAnchor
        val defs = context.unitDefinitions
        val (reachReps, combatReps) = deduplicateSquadRepresentatives(context, roster, observation, squadSampleUnits)

        // 1. Visible hostile buildings (destroy unit-producing factories & low-HP structures first to cut reinforcements, then Command Center)
        val commandBaseIds = roster.commandBaseTypeIds
        val bestVisibleBld = visibleHostileBuildings
            .filter { b ->
                val bDef = defs[b.typeId]
                combatReps.any { u ->
                    val entry = roster.combatEntry(u.typeId)
                    (entry == null || reachability.canUnitEngageTarget(context, entry, u, b, bDef)) &&
                        reachability.canUnitReachWithinWeaponRange(context, observation, u, entry, b.position)
                }
            }
            .minByOrNull { b ->
                val bDef = defs[b.typeId]
                val pivotBonus = when {
                    bDef?.production != null && b.typeId !in commandBaseIds -> -360.0
                    bDef?.production != null -> -180.0
                    bDef?.building?.requiresResourcePool == true -> -120.0
                    else -> 0.0
                }
                val hpRatio = if ((b.maxHealth ?: 0.0) > 0.0) ((b.health ?: b.maxHealth!!) / b.maxHealth!!).coerceIn(0.0, 1.0) else 1.0
                val finishOffBonus = -(1.0 - hpRatio) * 220.0
                hypot(b.position.x - squadCenter.x, b.position.y - squadCenter.y) + pivotBonus + finishOffBonus
            }
        if (bestVisibleBld != null) return bestVisibleBld.position

        // 2. Visible hostile mobile units that our squad can legally damage (skipping unattackable subs/air)
        val bestVisibleUnit = visibleHostiles
            .filter { h ->
                val hDef = defs[h.typeId]
                combatReps.any { u ->
                    val entry = roster.combatEntry(u.typeId)
                    (entry != null && reachability.canUnitEngageTarget(context, entry, u, h, hDef)) &&
                        reachability.canUnitReachWithinWeaponRange(context, observation, u, entry, h.position)
                }
            }
            .minByOrNull { h ->
                val hDef = defs[h.typeId]
                val pivotBonus = if (hDef?.builder != null || hDef?.production != null) -180.0 else 0.0
                hypot(h.position.x - squadCenter.x, h.position.y - squadCenter.y) + pivotBonus
            }
        if (bestVisibleUnit != null) return bestVisibleUnit.position

        // 3. Active remembered enemy contacts (buildings first, then recent mobile sightings)
        val bestRemembered = intelTracker.snapshot().rememberedContacts
            .filter { c -> reachReps.any { u -> reachability.resolveReachableCombatTarget(context, observation, u, c.position) != null } }
            .sortedWith(
                compareByDescending<RememberedEnemyContact> { it.isBuilding }
                    .thenBy { hypot(it.position.x - squadCenter.x, it.position.y - squadCenter.y) },
            )
            .firstOrNull()
        if (bestRemembered != null) return bestRemembered.position

        // 4. Uncleared active hostile static spawn points
        val openSpawns = intelTracker.unvisitedHostileSpawns(context, observation, squadCenter)
            .filter { sp -> reachReps.any { u -> reachability.resolveReachableCombatTarget(context, observation, u, sp) != null } }
        if (openSpawns.isNotEmpty()) return openSpawns.first()

        // 5. Endgame sector sweep across bounded 5x5 map grid (never surrenders, never reads black-fog entities)
        return intelTracker.selectNextSweepSectorPosition(context, observation, squadSampleUnits.first(), nowStep)
    }

    companion object {
        private const val DEFENSE_ALERT_RADIUS_WORLD: Double = 420.0
        private const val DEFENSE_RECALL_MAX_DISTANCE_WORLD: Double = 680.0
        private const val DEFENSE_REISSUE_COOLDOWN_STEPS: Long = 90L
        private const val SCOUT_WAYPOINT_TIMEOUT_STEPS: Long = 540L
        private const val SQUAD_LONG_MARCH_TIMEOUT_STEPS: Long = 960L
        private const val STAGING_MOPUP_FORCE_STEPS: Long = 720L
        private const val LONG_IDLE_REINFORCEMENT_STEPS: Long = 1_800L
        private const val STAGING_HARD_MAX_WAIT_STEPS: Long = 1_500L
    }
}
