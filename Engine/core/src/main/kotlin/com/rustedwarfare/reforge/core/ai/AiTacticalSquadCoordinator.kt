package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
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
    val flanking: Boolean = false,
)

internal data class ScoutOrderRecord(
    val target: Position,
    val issuedStep: Long,
    val recon: Boolean = false,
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
    val useCohorts: Boolean = true,
) : AiTacticalModule {

    internal val reachability = AiReachabilityAndGeometry()
    internal val intelTracker = AiIntelAndThreatTracker(reachability, useCohorts)
    internal val sectors get() = intelTracker.sectors
    internal var squadLimit = 0
    internal val routes = OffensiveRoutePlanner(intelTracker, reachability)
    internal val routeEvents: List<RouteEvent> get() = routes.waves.events
    internal val defenseAndScouting = AiDefenseAndScoutingDriver(reachability, intelTracker, routes, useCohorts)
    internal val specialOrdnance = AiSpecialOrdnanceAndSlotDirector()
    internal val fieldMaintenance = AiFieldMaintenanceAndRetreatDirector(placementAdvisor, reachability, useCohorts)

    private val fallbackUnitPartition = AiStepUnitPartition()
    private val ownAliveGrid = AiCoarseUnitGrid()
    private val ownCombatGrid = AiCoarseUnitGrid()
    private val hostileGrid = AiCoarseUnitGrid()
    private val hostileBuildingGrid = AiCoarseUnitGrid()
    private val armedHostileGrid = AiCoarseUnitGrid()

    internal val squadOrdersByUnitId = LinkedHashMap<String, SquadOrderRecord>()

    internal val missions = AiSquadMissions(reachability, intelTracker, squadOrdersByUnitId)
    internal val squadStatus: Collection<SquadStatus> get() = missions.status

    internal var lastStagingCount: Int = 0
    internal var stagingUnchangedSinceStep: Long = 0L
    internal var lastOffensiveDispatchStep: Long = 0L
    internal var freshOffensiveWavesDispatched: Int = 0

    override fun onMatchStart(context: AiMatchContext, roster: AiRosterIndex) {
        resetState()
        intelTracker.onMatchStart(context)
    }

    override fun onMatchEnd() {
        resetState()
    }

    override fun currentProductionHints(): AiTacticalProductionHints =
        intelTracker.currentProductionHints().copy(assaultStrengthMultiplier = routes.strengthMultiplier)

    private fun resetState() {
        reachability.reset()
        intelTracker.reset()
        routes.waves.reset()
        missions.reset()
        specialOrdnance.reset()
        fieldMaintenance.reset()
        fallbackUnitPartition.resetForMatch()
        ownAliveGrid.clear()
        ownCombatGrid.clear()
        hostileGrid.clear()
        hostileBuildingGrid.clear()
        armedHostileGrid.clear()
        squadOrdersByUnitId.clear()
        defenseAndScouting.reset()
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

        if (useCohorts) {
            missions.rallyTier = profile.personality.weights.rally
            routes.flanking = profile.personality.weights.flanking
            squadLimit = profile.maxSquads
            sectors.update(observation, partition.ownAlive, partition.visibleHostiles)
            routes.waves.update(partition.ownAlive, squadOrdersByUnitId)
            missions.observe(context, observation, partition.ownMobileCombat, sink)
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
        val activeScoutIds = defenseAndScouting.runFogScoutingStep(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            ownBuildings = ownBuildings,
            ownMobileCombat = ownMobileCombat,
            reservedUnitIds = exitingFactoryIds + reservedRetreatingIds + missions.reserved,
            visibleHostiles = visibleHostiles,
            homeAnchor = homeAnchor,
            sink = sink,
        )

        routes.waves.release(activeScoutIds)
        routes.waves.release(exitingFactoryIds)
        routes.waves.release(reservedRetreatingIds)

        // 5. Base & extractor perimeter defense recall (`submitGroupAttackMove`)
        val activeDefenderIds = defenseAndScouting.runBaseDefenseRecallStep(
            context = context,
            roster = roster,
            observation = observation,
            ownBuildings = ownBuildings,
            ownMobileCombat = ownMobileCombat,
            excludedUnitIds = exitingFactoryIds + reservedRetreatingIds + activeScoutIds,
            visibleHostiles = visibleHostiles,
            hostileGrid = hostileGrid,
            hostileBuildingGrid = hostileBuildingGrid,
            squadOrdersByUnitId = squadOrdersByUnitId,
            defenseReissueCooldownSteps = DEFENSE_REISSUE_COOLDOWN_STEPS,
            dispatchDefenders = { units, rawObjective ->
                dispatchUnitsByCohortAttackMove(
                    context = context,
                    observation = observation,
                    units = units,
                    rawObjective = rawObjective,
                    isDefenseOrder = true,
                    sink = sink,
                )
            },
        )

        val resumedIds = HashSet<String>()
        if (useCohorts) {
            missions.interrupt(reservedRetreatingIds, SquadPhase.REPAIRING)
            missions.interrupt(activeDefenderIds, SquadPhase.RECALLING)
            val busy = activeDefenderIds + reservedRetreatingIds + exitingFactoryIds + activeScoutIds
            if (activeDefenderIds.isEmpty() && (missions.patrolling || routes.waves.activeCount < squadLimit)) {
                missions.patrol(context, observation, ownMobileCombat, partition.ownExtractors, busy, homeAnchor, sink)
            }
            val returning = missions.returningUnits(ownMobileCombat, busy)
            if (returning.isNotEmpty()) {
                for ((_, group) in groupUnitsByMobilityCohort(defs, returning)) {
                    val target = selectBestOffensiveObjective(
                        sink as? DecisionRecorder, context, roster, observation, group, visibleHostiles, visibleHostileBuildings, homeAnchor, nowStep,
                    ) ?: continue
                    if (dispatchSingleCohortAttackMove(context, observation, group, target, false, sink)) {
                        // The baseline observation still shows the pre-dispatch queue until next step.
                        group.mapTo(resumedIds) { it.unitId }
                    }
                }
            }
        }

        // 6. 2v2 human-ally follow-up detection (lowers staging threshold without pulling committed squads off-map)
        val allyEngagementZone = defenseAndScouting.detectHumanAllyCombatZone(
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
            excludedUnitIds = exitingFactoryIds + reservedRetreatingIds + activeScoutIds + activeDefenderIds + resumedIds,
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
        defenseAndScouting.pruneDeadUnits(ownAliveIds)
        reachability.pruneDeadUnits(ownAliveIds)
        fieldMaintenance.pruneDeadUnits(ownAliveIds)
        specialOrdnance.pruneDeadUnits(ownAliveIds)
        intelTracker.pruneExpiredCooldowns(nowStep)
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
        val completedTurns = LinkedHashMap<Position, MutableList<UnitObservation>>()
        var committedFieldAttackers = 0

        for (u in ownMobileCombat) {
            if (u.unitId in excludedUnitIds) continue
            if (u.unitId in missions.reserved) {
                if (!missions.isPatrolling(u.unitId)) committedFieldAttackers++
                continue
            }
            val entry = roster.combatEntry(u.typeId) ?: continue
            if (entry.isDedicatedScout) continue

            val prev = squadOrdersByUnitId[u.unitId]
            if (prev == null || prev.isDefenseOrder) {
                stagingUnits += u
                continue
            }

            if (prev.flanking && nowStep - prev.issuedStep < SQUAD_LONG_MARCH_TIMEOUT_STEPS &&
                u.tasks.isNotEmpty() && aiDistSq(u.position, prev.target) > 45.0 * 45.0
            ) {
                committedFieldAttackers++
                continue
            }
            if (prev.flanking && aiDistSq(u.position, prev.target) <= 165.0 * 165.0 && routes.waves.blocked.isNotEmpty()) {
                completedTurns.getOrPut(prev.objectiveTarget) { ArrayList() }.add(u)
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

        // Once through the passage, commit to the saved objective. Do not select another flank.
        for ((target, members) in completedTurns) {
            for (group in groupUnitsByMobilityCohort(defs, members).values) {
                dispatchSingleCohortAttackMove(context, observation, group, target, false, sink, afterTurn = true)
            }
        }

        // Immediately press forward combat survivors onto nearby visible/remembered enemy targets so squads never
        // freeze mid-map waiting for home-base wave thresholds!
        if (forwardPressUnits.isNotEmpty()) {
            val pressByCohort = groupUnitsByMobilityCohort(defs, forwardPressUnits)
            for ((_, cohortUnits) in pressByCohort) {
                val pressTarget = selectBestOffensiveObjective(
                    audit = sink as? DecisionRecorder,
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
            else -> escalatedBaseValue * routes.strengthMultiplier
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
                    audit = sink as? DecisionRecorder,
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
        afterTurn: Boolean = false,
    ): Boolean {
        if (cohortUnits.isEmpty()) return false
        val nowStep = observation.stepIndex
        val plan = if (isDefenseOrder || afterTurn) AttackApproach(rawObjective)
        else routes.target(context, observation, cohortUnits, rawObjective, sink as? DecisionRecorder)
        val approach = plan.point
        val resolvedTarget = cohortUnits.firstNotNullOfOrNull { u ->
            reachability.resolveReachableCombatTarget(context, observation, u, approach)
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
                val alreadyExecutingSameOrder = !afterTurn && prev != null &&
                    prev.isDefenseOrder == isDefenseOrder &&
                    sameTargetOrObjective &&
                    (nowStep - prev.issuedStep) < DEFENSE_REISSUE_COOLDOWN_STEPS &&
                    u.tasks.isNotEmpty()
                !alreadyExecutingSameOrder
            }
        if (eligibleUnits.isEmpty()) return false
        if (useCohorts && !isDefenseOrder &&
            !routes.waves.canDispatch(eligibleUnits, squadLimit - if (missions.patrolling) 1 else 0)
        ) return false
        if (sink is DecisionRecorder && !sink.hasScores) {
            val center = reachability.averagePosition(eligibleUnits) ?: eligibleUnits.first().position
            val distance = hypot(center.x - resolvedTarget.x, center.y - resolvedTarget.y)
            sink.score(resolvedTarget, distance)
        }

        if (useCohorts && !afterTurn && !isDefenseOrder && approach == rawObjective &&
            missions.launch(context, observation, eligibleUnits, resolvedTarget, sink)
        ) {
            routes.waves.launch(context, eligibleUnits, resolvedTarget)
            return true
        }
        val dispatchBuckets = if (afterTurn || approach != rawObjective) {
            listOf(WideFrontDispatchBucket(resolvedTarget, eligibleUnits.map { it.unitId }))
        } else AiWideFrontAnchorPlanner.planDispatchBuckets(
            context = context,
            observation = observation,
            eligibleUnits = eligibleUnits,
            resolvedTarget = resolvedTarget,
            isDefenseOrder = isDefenseOrder,
            squadOrdersByUnitId = squadOrdersByUnitId,
        )

        if (sink is DecisionRecorder && !sink.hasRoom(dispatchBuckets.size)) return false
        val flanking = plan.onward != null
        val accepted = HashSet<String>()
        for (bucket in dispatchBuckets) {
            // Attack-move acquires the failed line before the turn. Clear the flank first.
            val results = if (flanking) sink.submitGroupMove(bucket.unitIds, bucket.anchor) else sink.submitGroupAttackMove(
                unitIds = bucket.unitIds,
                target = bucket.anchor,
                cohortEscort = false,
                append = false,
            )
            for ((index, uid) in bucket.unitIds.withIndex()) {
                if (useCohorts && results.getOrNull(index) !is ActionResult.Accepted) continue
                accepted.add(uid)
                if (flanking && results.getOrNull(index) is ActionResult.Accepted) {
                    missions.roles[uid] = SquadStatus(uid, SquadPhase.ADVANCING, null, bucket.anchor)
                }
                squadOrdersByUnitId[uid] = SquadOrderRecord(
                    target = bucket.anchor,
                    issuedStep = nowStep,
                    isDefenseOrder = isDefenseOrder,
                    objectiveTarget = plan.onward ?: resolvedTarget,
                    flanking = flanking,
                )
            }
        }
        if (accepted.isEmpty()) return false
        if (isDefenseOrder) {
            routes.waves.release(accepted)
        } else {
            if (approach != rawObjective) routes.waves.event(RouteReason.FLANK_ADVANCE, resolvedTarget)
            if (useCohorts) routes.waves.launch(context, eligibleUnits.filter { it.unitId in accepted }, resolvedTarget)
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
        audit: DecisionRecorder?,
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
        val movement = defs.getValue(squadSampleUnits.first().typeId).movement.type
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
                val cost = hypot(b.position.x - squadCenter.x, b.position.y - squadCenter.y) + pivotBonus + finishOffBonus +
                    routes.objectivePenalty(squadCenter, b.position, movement)
                audit?.score(b.position, cost) ?: cost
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
                val cost = hypot(h.position.x - squadCenter.x, h.position.y - squadCenter.y) + pivotBonus +
                    routes.objectivePenalty(squadCenter, h.position, movement)
                audit?.score(h.position, cost) ?: cost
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
        private const val DEFENSE_REISSUE_COOLDOWN_STEPS: Long = 90L
        private const val SQUAD_LONG_MARCH_TIMEOUT_STEPS: Long = 960L
        private const val STAGING_MOPUP_FORCE_STEPS: Long = 720L
        private const val LONG_IDLE_REINFORCEMENT_STEPS: Long = 1_800L
        private const val STAGING_HARD_MAX_WAIT_STEPS: Long = 1_500L
    }
}
