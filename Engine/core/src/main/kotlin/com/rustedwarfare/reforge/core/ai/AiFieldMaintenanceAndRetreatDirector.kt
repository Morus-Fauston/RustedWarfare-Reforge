package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.isDeployableBuildingForm
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BuildAction
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RepairUnitAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.hypot

/**
 * Deep module owning `HARD` damaged-unit retreat to repair bays/builders, active building &
 * high-value unit repair dispatch (with top-K `distSq`-first connectivity pre-screening), and
 * unguarded outer extractor fortification (`ENG-P024-002`).
 */
internal class AiFieldMaintenanceAndRetreatDirector(
    private val placementAdvisor: AiPlacementAdvisor,
    private val reachability: AiReachabilityAndGeometry,
    private val coordinated: Boolean = true,
) {
    internal val retreatingUnitsSinceStep = LinkedHashMap<String, Long>()
    internal val bestRepairRatio = HashMap<String, Double>()
    internal val lastRetreatMoveStep = LinkedHashMap<String, Long>()
    internal var nonceCounter: Long = 0L

    fun reset() {
        bestRepairRatio.clear()
        retreatingUnitsSinceStep.clear()
        lastRetreatMoveStep.clear()
        nonceCounter = 0L
    }

    fun clearRetreatTracking() {
        bestRepairRatio.clear()
        retreatingUnitsSinceStep.clear()
        lastRetreatMoveStep.clear()
    }

    fun pruneDeadUnits(ownAliveIds: Set<String>) {
        bestRepairRatio.keys.retainAll(ownAliveIds)
        retreatingUnitsSinceStep.keys.retainAll(ownAliveIds)
        lastRetreatMoveStep.keys.retainAll(ownAliveIds)
    }

    private fun nextHex32Nonce(context: AiMatchContext, stepIndex: Long): String {
        nonceCounter += 1L
        return nextAiHex32Nonce(context.random, stepIndex, nonceCounter)
    }

    fun runHardUnitRetreatStep(
        context: AiMatchContext,
        observation: PlayerObservation,
        ownMobileCombat: List<UnitObservation>,
        ownRepairBays: List<UnitObservation>,
        ownMobileBuilders: List<UnitObservation>,
        intel: AiTacticalIntelSnapshot,
        hostileBuildingGrid: AiCoarseUnitGrid,
        homeAnchor: Position,
        sink: AiCommandSink,
    ): Set<String> {
        val nowStep = observation.stepIndex
        val defs = context.unitDefinitions
        val unitRepairBuilders = ownMobileBuilders.filter { b ->
            val bDef = defs[b.typeId]
            bDef?.maintenance != null && (bDef.authoredMaintenance == null || bDef.authoredMaintenance.canRepairUnits)
        }
        if (ownRepairBays.isEmpty() && unitRepairBuilders.isEmpty()) {
            bestRepairRatio.clear()
            retreatingUnitsSinceStep.clear()
            lastRetreatMoveStep.clear()
            return emptySet()
        }

        val activeRetreating = LinkedHashSet<String>()
        for (u in ownMobileCombat) {
            val hp = u.health ?: continue
            val maxHp = u.maxHealth?.takeIf { it > 0.0 } ?: continue
            val ratio = hp / maxHp
            val intro = context.unitIntrospections[u.typeId]
            val highValue = (intro?.cost ?: 0L) >= HARD_RETREAT_MIN_UNIT_COST
            if (!highValue) continue

            // Do not abandon a committed enemy-base siege far from home just to trek across the entire map!
            val pressingEnemyBase = hostileBuildingGrid.hasAnyWithinRadius(u.position.x, u.position.y, 460.0) ||
                intel.rememberedContacts.any { c ->
                    c.isBuilding && aiDistSq(c.position, u.position) <= 420.0 * 420.0
                }
            if (pressingEnemyBase && retreatingUnitsSinceStep[u.unitId] == null) {
                continue
            }

            if (coordinated && u.unitId in retreatingUnitsSinceStep && ratio > bestRepairRatio.getOrDefault(u.unitId, 0.0)) {
                bestRepairRatio[u.unitId] = ratio
                retreatingUnitsSinceStep[u.unitId] = nowStep
            }
            val startedStep = retreatingUnitsSinceStep[u.unitId]
            val shouldStayRetreating = if (startedStep != null) {
                ratio < HARD_RETREAT_RECOVERED_RATIO && (nowStep - startedStep) <= HARD_RETREAT_TIMEOUT_STEPS
            } else {
                ratio <= HARD_RETREAT_TRIGGER_RATIO
            }
            if (!shouldStayRetreating) {
                retreatingUnitsSinceStep.remove(u.unitId)
                lastRetreatMoveStep.remove(u.unitId)
                continue
            }

            // Pick nearest reachable repair bay within tactical fallback distance (`<= 420px`), else nearby IDLE
            // unit-repair builder for non-naval units (never pull battleships out of sea fights toward land builders!)
            val uMoveType = defs[u.typeId]?.movement?.type ?: MovementType.LAND
            val bayAnchor = ownRepairBays
                .filter { aiDistSq(it.position, u.position) <= 420.0 * 420.0 }
                .minByOrNull { aiDistSq(it.position, u.position) }
                ?.position
                ?: if (uMoveType != MovementType.WATER) {
                    unitRepairBuilders
                        .filter { b ->
                            b.tasks.isEmpty() &&
                                aiDistSq(b.position, u.position) <= 280.0 * 280.0
                        }
                        .minByOrNull { aiDistSq(it.position, u.position) }
                        ?.position
                } else {
                    null
                }
            if (bayAnchor == null) {
                retreatingUnitsSinceStep.remove(u.unitId)
                continue
            }

            // Stand ~95px toward homeAnchor beside the repair bay (comfortably inside its 230px auto-repair aura)
            val dx = homeAnchor.x - bayAnchor.x
            val dy = homeAnchor.y - bayAnchor.y
            val len = hypot(dx, dy)
            val parkRaw = if (len > 1e-3) {
                Position(bayAnchor.x + (dx / len) * 95.0, bayAnchor.y + (dy / len) * 95.0)
            } else {
                Position(bayAnchor.x + 95.0, bayAnchor.y)
            }
            val reachablePark = reachability.resolveReachableCombatTarget(context, observation, u, parkRaw) ?: continue
            // Only retreat if the snapped park cell actually lies inside the 230px repair aura (prevents ships parking outside an inland repair bay)
            if (aiDistSq(reachablePark, bayAnchor) > 205.0 * 205.0) {
                retreatingUnitsSinceStep.remove(u.unitId)
                lastRetreatMoveStep.remove(u.unitId)
                continue
            }

            val distToBaySq = aiDistSq(u.position, bayAnchor)
            val lastMove = lastRetreatMoveStep[u.unitId] ?: -10_000L
            val sameOrder = u.tasks.firstOrNull()?.let {
                it.kind == UnitTaskKind.MOVE && it.target == reachablePark && u.tasks.size == 1
            } == true
            val disengage = coordinated && startedStep == null && u.tasks.isNotEmpty()
            val needsMove = distToBaySq > 165.0 * 165.0 && (nowStep - lastMove >= 75L || u.tasks.isEmpty())
            if ((disengage || needsMove) && (!coordinated || !sameOrder)) {
                val result = if (sink is DecisionRecorder) {
                    sink.moveFor(listOf(u.unitId), reachablePark, DecisionReason.REPAIR)
                } else sink.submitGroupMove(listOf(u.unitId), reachablePark)
                if (coordinated && result.firstOrNull() !is ActionResult.Accepted) continue
                lastRetreatMoveStep[u.unitId] = nowStep
            }
            if (startedStep == null) bestRepairRatio[u.unitId] = ratio
            retreatingUnitsSinceStep.putIfAbsent(u.unitId, nowStep)
            activeRetreating += u.unitId
            if (sink is DecisionRecorder) sink.note(DecisionReason.REPAIR, reachablePark)
        }
        return activeRetreating
    }

    fun runActiveBuilderMaintenanceAndOutpostDefense(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        budget: AiEconomyBudget,
        freezeNonEmergencySpend: Boolean,
        committedBuilderIds: Set<String>,
        ownBuildings: List<UnitObservation>,
        ownMobileCombat: List<UnitObservation>,
        ownMobileBuilders: List<UnitObservation>,
        intel: AiTacticalIntelSnapshot,
        armedHostileGrid: AiCoarseUnitGrid,
        homeAnchor: Position,
        sink: AiCommandSink,
    ) {
        if (ownMobileBuilders.isEmpty()) return
        val defs = context.unitDefinitions


        // Exclude builders already dispatched by `AiBuildAndProductionPlanner` earlier in the same simulation step (`B-01`)
        val idleBuilders = ownMobileBuilders.filterTo(ArrayList()) { it.tasks.isEmpty() && it.unitId !in committedBuilderIds }
        if (idleBuilders.isEmpty()) return

        val alreadyTargetedIds = ownMobileBuilders
            .flatMap { b -> b.tasks.mapNotNull { if (it.kind == UnitTaskKind.CONSTRUCT) it.targetUnitId else null } }
            .toHashSet()

        // 1. Repair damaged completed own buildings when not under immediate enemy gun range
        val damagedBuildings = ownBuildings.filter { b ->
            if (b.constructionProgress < 1f || b.unitId in alreadyTargetedIds) return@filter false
            val hp = b.health ?: return@filter false
            val maxHp = b.maxHealth?.takeIf { it > 0.0 } ?: return@filter false
            hp < maxHp * 0.92 &&
                !armedHostileGrid.hasAnyWithinRadius(b.position.x, b.position.y, 340.0)
        }.sortedBy { (it.health ?: 0.0) / (it.maxHealth ?: 1.0) }

        for (dmgBld in damagedBuildings) {
            if (idleBuilders.isEmpty()) break
            val bldDef = defs[dmgBld.typeId] ?: continue
            if (bldDef.attachmentModule != null || bldDef.isDeployableBuildingForm) continue
            // Pre-screen by distSq and check connectivity on at most top-K nearest capable builders (`ENG-P024-002`)
            val capableByDist = idleBuilders
                .filter { w -> canWorkerRepairTarget(defs[w.typeId], bldDef, isTargetBuilding = true) }
                .sortedBy { w -> aiDistSq(w.position, dmgBld.position) }
            var worker: UnitObservation? = null
            val probeLimit = kotlin.math.min(REPAIR_BUILDER_CONNECTIVITY_TOP_K, capableByDist.size)
            for (idx in 0 until probeLimit) {
                val cand = capableByDist[idx]
                if (reachability.resolveReachableCombatTarget(context, observation, cand, dmgBld.position) != null) {
                    worker = cand
                    break
                }
            }
            if (worker == null) continue

            val res = sink.submit(
                RepairUnitAction(
                    actionId = sink.nextActionId("ai-rep-bld"),
                    actorPlayerId = context.playerId,
                    unitId = worker.unitId,
                    targetUnitId = dmgBld.unitId,
                    world = sink.world,
                ),
            )
            if (res is ActionResult.Accepted) {
                idleBuilders.remove(worker)
                alreadyTargetedIds += dmgBld.unitId
            }
        }

        // 2. `HARD`: Repair nearby damaged high-value mobile units when worker supports unit maintenance
        if (profile.difficulty == BasicAiDifficulty.HARD && idleBuilders.isNotEmpty()) {
            val damagedUnits = ownMobileCombat.filter { u ->
                if (u.unitId in alreadyTargetedIds) return@filter false
                val hp = u.health ?: return@filter false
                val maxHp = u.maxHealth?.takeIf { it > 0.0 } ?: return@filter false
                val cost = context.unitIntrospections[u.typeId]?.cost ?: 0L
                cost >= HARD_RETREAT_MIN_UNIT_COST && hp < maxHp * 0.85
            }
            for (dmgUnit in damagedUnits) {
                if (idleBuilders.isEmpty()) break
                val uDef = defs[dmgUnit.typeId] ?: continue
                val worker = idleBuilders
                    .filter { w ->
                        canWorkerRepairTarget(defs[w.typeId], uDef, isTargetBuilding = false) &&
                            aiDistSq(w.position, dmgUnit.position) <= 420.0 * 420.0
                    }
                    .minByOrNull { w -> aiDistSq(w.position, dmgUnit.position) }
                    ?: continue
                val res = sink.submit(
                    RepairUnitAction(
                        actionId = sink.nextActionId("ai-rep-unit"),
                        actorPlayerId = context.playerId,
                        unitId = worker.unitId,
                        targetUnitId = dmgUnit.unitId,
                        world = sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    idleBuilders.remove(worker)
                    alreadyTargetedIds += dmgUnit.unitId
                }
            }
        }

        // 3. `HARD`: Fortify unguarded outer extractors when cash is comfortable (`SPEC §3.4`)
        if (!freezeNonEmergencySpend && profile.difficulty == BasicAiDifficulty.HARD && idleBuilders.isNotEmpty() && budget.unreservedCredits >= 2_400.0) {
            val extractorIds = roster.extractorTypeIds
            val defenseIds = roster.allTurretTypeIds
            val ownDefenses = ownBuildings.filter { it.typeId in defenseIds }
            val unguardedOutpost = ownBuildings.firstOrNull { b ->
                b.typeId in extractorIds &&
                    b.constructionProgress >= 1f &&
                    aiDistSq(b.position, homeAnchor) >= 340.0 * 340.0 &&
                    !armedHostileGrid.hasAnyWithinRadius(b.position.x, b.position.y, 420.0) &&
                    ownDefenses.none { d -> aiDistSq(d.position, b.position) <= 240.0 * 240.0 }
            }
            val turretEntry = if (intel.smoothedAirThreat > 0.30) {
                roster.rootAntiAirTurrets.firstOrNull() ?: roster.rootGroundTurrets.firstOrNull()
            } else {
                roster.rootGroundTurrets.firstOrNull()
            }
            if (unguardedOutpost != null && turretEntry != null) {
                val price = AiEconomyBudget.sitePriceOf(turretEntry.definition)
                val capable = idleBuilders.filter { defs[it.typeId]?.canConstruct(turretEntry.definition) == true }
                if (capable.isNotEmpty() && budget.canAuthorize(price, 0.0, AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION)) {
                    val placement = placementAdvisor.selectBuildingPlacement(
                        context = context,
                        roster = roster,
                        observation = observation,
                        buildingTypeId = turretEntry.unitId,
                        baseAnchor = unguardedOutpost.position,
                        role = AiPlacementRole.DEFENSE_OR_REPAIR,
                        threatDirectionTarget = intel.hints.primaryFrontTarget,
                        constructorUnitIds = capable.mapTo(HashSet()) { it.unitId },
                    )
                    val worker = if (placement != null) {
                        capable.minByOrNull { aiDistSq(it.position, placement.position) }
                    } else null
                    if (placement != null && worker != null) {
                        val res = sink.submit(
                            BuildAction(
                                actionId = sink.nextActionId("ai-outpost-def"),
                                actorPlayerId = context.playerId,
                                unitId = worker.unitId,
                                buildingTypeId = turretEntry.unitId,
                                target = placement.position,
                                buildingNonce = nextHex32Nonce(context, observation.stepIndex),
                                world = sink.world,
                            ),
                        )
                        if (res is ActionResult.Accepted) {
                            budget.recordInTransitBuildReservation(price, 0.0)
                        }
                    }
                }
            }
        }
    }

    private fun canWorkerRepairTarget(
        workerDef: UnitDefinition?,
        targetDef: UnitDefinition,
        isTargetBuilding: Boolean,
    ): Boolean {
        if (workerDef == null) return false
        return if (isTargetBuilding) {
            workerDef.builder != null &&
                (workerDef.authoredMaintenance == null || workerDef.authoredMaintenance.canRepairBuildings) &&
                targetDef.building != null
        } else {
            workerDef.maintenance != null &&
                (workerDef.authoredMaintenance == null || workerDef.authoredMaintenance.canRepairUnits) &&
                targetDef.building == null
        }
    }

    companion object {
        private const val HARD_RETREAT_MIN_UNIT_COST: Long = 750L
        private const val HARD_RETREAT_TRIGGER_RATIO: Double = 0.42
        private const val HARD_RETREAT_RECOVERED_RATIO: Double = 0.88
        private const val HARD_RETREAT_TIMEOUT_STEPS: Long = 900L
        private const val REPAIR_BUILDER_CONNECTIVITY_TOP_K: Int = 6
    }
}
