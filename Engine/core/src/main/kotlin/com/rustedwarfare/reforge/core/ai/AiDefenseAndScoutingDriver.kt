package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal data class AllyCombatZone(
    val position: Position,
    val engagedHostiles: List<UnitObservation>,
)

/**
 * Base perimeter defense recall, fog-of-war sector scouting, and human-ally combat-zone detection
 * extracted from [AiTacticalSquadCoordinator].
 */
internal class AiDefenseAndScoutingDriver(
    private val reachability: AiReachabilityAndGeometry,
    private val intelTracker: AiIntelAndThreatTracker,
    private val routes: OffensiveRoutePlanner = OffensiveRoutePlanner(intelTracker, reachability),
    private val coordinated: Boolean = true,
) {
    internal val scoutOrdersByUnitId = LinkedHashMap<String, ScoutOrderRecord>()

    fun reset() {
        scoutOrdersByUnitId.clear()
    }

    fun pruneDeadUnits(ownAliveIds: Set<String>) {
        scoutOrdersByUnitId.keys.retainAll(ownAliveIds)
    }

    fun runBaseDefenseRecallStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        ownBuildings: List<UnitObservation>,
        ownMobileCombat: List<UnitObservation>,
        excludedUnitIds: Set<String>,
        visibleHostiles: List<UnitObservation>,
        hostileGrid: AiCoarseUnitGrid,
        hostileBuildingGrid: AiCoarseUnitGrid,
        squadOrdersByUnitId: Map<String, SquadOrderRecord>,
        defenseReissueCooldownSteps: Long,
        dispatchDefenders: (List<UnitObservation>, Position) -> Unit,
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

        var localRaiderValue = 0.0
        hostileGrid.forEachWithinRadius(threat.position.x, threat.position.y, 320.0) { h ->
            localRaiderValue += (context.unitIntrospections[h.typeId]?.cost ?: 350L).toDouble()
        }
        val maxRecallBudgetValue = max(1_400.0, localRaiderValue * 2.4)

        val defenders = ArrayList<UnitObservation>()
        val needsCommandUnits = ArrayList<UnitObservation>()
        val responding = LinkedHashSet<String>()
        var recalledValue = 0.0

        for (u in candidateDefenders) {
            if (defenders.size >= 2 && recalledValue >= maxRecallBudgetValue) break
            val targetForUnit = reachability.resolveReachableCombatTarget(context, observation, u, threat.position) ?: continue
            defenders += u
            recalledValue += (context.unitIntrospections[u.typeId]?.cost ?: 350L).toDouble()

            val prev = squadOrdersByUnitId[u.unitId]
            val alreadyResponding = prev != null && prev.isDefenseOrder &&
                aiDistSq(prev.target, targetForUnit) <= 130.0 * 130.0 &&
                (nowStep - prev.issuedStep < defenseReissueCooldownSteps ||
                    (coordinated && u.tasks.firstOrNull()?.target == prev.target)) &&
                u.tasks.isNotEmpty()
            if (!alreadyResponding) {
                needsCommandUnits += u
            } else responding += u.unitId
        }

        if (needsCommandUnits.isNotEmpty()) {
            dispatchDefenders(needsCommandUnits, threat.position)
        }
        // A rejected recall leaves the previous mission intact.
        for (u in needsCommandUnits) {
            val order = squadOrdersByUnitId[u.unitId]
            if (!coordinated || (order?.isDefenseOrder == true && order.issuedStep == nowStep)) responding += u.unitId
        }
        return responding
    }

    fun runFogScoutingStep(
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
        val ordinaryScouts = when {
            hasAnyFog && !hasKnownEnemyBase -> profile.scoutCount
            hasAnyFog || (visibleHostiles.isEmpty() && rememberedContacts.isEmpty()) -> min(1, profile.scoutCount)
            else -> 0
        }
        val reconOnly = ordinaryScouts == 0
        val targeted = !baseUnderArmedRaid && observation.vision != null &&
            (routes.waves.pendingRecon != null || scoutOrdersByUnitId.values.any { it.recon })
        val desiredScouts = if (targeted) max(1, ordinaryScouts) else ordinaryScouts
        if (desiredScouts <= 0) {
            scoutOrdersByUnitId.clear()
            return emptySet()
        }

        val scoutTypeIds = roster.scoutUnitTypeIds
        val activeScouts = ArrayList<UnitObservation>()

        for (u in ownMobileCombat) {
            if (activeScouts.size >= desiredScouts) break
            if (u.unitId in reservedUnitIds) continue
            val cost = context.unitIntrospections[u.typeId]?.cost ?: 0L
            if (u.unitId in scoutOrdersByUnitId && (u.typeId in scoutTypeIds || cost <= 1_100L)) {
                activeScouts += u
            }
        }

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
            val prev = scoutOrdersByUnitId[scout.unitId]
            if (!coordinated || (prev != null && scout.tasks.any { it.target == prev.target })) resultIds += scout.unitId
            fun order(target: Position, attack: Boolean, recon: Boolean = false): Boolean {
                val ids = listOf(scout.unitId)
                val results = when {
                    attack && sink is DecisionRecorder -> sink.scoutAttackMove(ids, target)
                    attack -> sink.submitGroupAttackMove(ids, target)
                    sink is DecisionRecorder -> sink.moveFor(ids, target, if (recon) DecisionReason.SCOUT_FLANK else DecisionReason.SCOUT)
                    else -> sink.submitGroupMove(ids, target)
                }
                if (coordinated && results.firstOrNull() !is ActionResult.Accepted) return false
                resultIds += scout.unitId
                scoutOrdersByUnitId[scout.unitId] = ScoutOrderRecord(target, nowStep, recon)
                return true
            }
            val reachedPrev = prev != null &&
                hypot(scout.position.x - prev.target.x, scout.position.y - prev.target.y) <= 130.0
            val idle = scout.tasks.isEmpty()
            val timedOut = prev == null || (nowStep - prev.issuedStep >= scoutWaypointTimeoutSteps)

            val scoutIntro = context.unitIntrospections[scout.typeId]
            val threatenedClose = scoutIntro?.canAttackUnits == false && visibleHostiles.any { h ->
                hypot(h.position.x - scout.position.x, h.position.y - scout.position.y) <= 230.0
            }
            if (threatenedClose && (!reconOnly || prev?.recon == true)) {
                order(homeAnchor, false)
                continue
            }

            val flank = if (baseUnderArmedRaid) null else routes.scout(context, observation, scout)
            if (flank != null) {
                if (order(flank, false, recon = true)) routes.waves.event(RouteReason.SCOUT_FLANK, flank)
                continue
            }
            if (reconOnly) {
                if (prev?.recon != true || reachedPrev || idle || timedOut) resultIds.remove(scout.unitId)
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
                if (nextWaypoint != null) order(nextWaypoint, scoutIntro?.canAttackUnits == true)
            }
        }
        scoutOrdersByUnitId.keys.retainAll(resultIds)
        return resultIds
    }

    fun detectHumanAllyCombatZone(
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

    companion object {
        private const val DEFENSE_ALERT_RADIUS_WORLD: Double = 420.0
        private const val DEFENSE_RECALL_MAX_DISTANCE_WORLD: Double = 680.0
        private const val SCOUT_WAYPOINT_TIMEOUT_STEPS: Long = 540L
    }
}
