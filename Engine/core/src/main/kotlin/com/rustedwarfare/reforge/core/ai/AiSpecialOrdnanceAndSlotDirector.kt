package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SubmarineDepthAction
import com.rustedwarfare.reforge.core.sim.UnitAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import kotlin.math.max
import kotlin.math.min

/**
 * Deep module owning nuclear warhead/anti-nuke crafting & firing, experimental attachment slot
 * turret assembly, and submarine surface/dive posture (`ENG-P024-002`).
 */
internal class AiSpecialOrdnanceAndSlotDirector {
    internal val lastSubDepthOrderStep = LinkedHashMap<String, Long>()
    internal var lastNukeLaunchStep: Long = -10_000L

    fun reset() {
        lastSubDepthOrderStep.clear()
        lastNukeLaunchStep = -10_000L
    }

    fun pruneDeadUnits(ownAliveIds: Set<String>) {
        lastSubDepthOrderStep.keys.retainAll(ownAliveIds)
    }

    fun runSpecialOrdnanceAndSlotStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        budget: AiEconomyBudget,
        freezeNonEmergencySpend: Boolean,
        ownAlive: List<UnitObservation>,
        visibleAlliedUnits: List<UnitObservation>,
        ownNukeSilos: List<UnitObservation>,
        ownAntiNukes: List<UnitObservation>,
        ownSlottedParents: List<UnitObservation>,
        visibleHostiles: List<UnitObservation>,
        visibleHostileBuildings: List<UnitObservation>,
        intel: AiTacticalIntelSnapshot,
        hostileGrid: AiCoarseUnitGrid,
        hostileBuildingGrid: AiCoarseUnitGrid,
        ownAliveGrid: AiCoarseUnitGrid,
        sink: AiCommandSink,
    ) {
        val defs = context.unitDefinitions
        val nowStep = observation.stepIndex

        // 1. Nuclear Silos & Anti-Nuke Interceptors (strictly gated by `context.rules.nukesEnabled`)
        if (context.rules.nukesEnabled) {
            if (profile.allowAntiNuke && !freezeNonEmergencySpend) {
                for (anti in ownAntiNukes) {
                    val ua = anti.unitActions ?: continue
                    val def = defs[anti.typeId] ?: continue
                    val buildKey = def.customActions?.actions?.firstOrNull { it.ammoProduction != null }?.name ?: "buildAntiNuke"
                    val canBuild = ua.actions.any { it.name == buildKey && it.available }
                    val totalStockAndQueued = (ua.stockpile ?: 0) + ua.queue.size
                    if (canBuild && totalStockAndQueued < 3) {
                        val ammoCost = context.unitIntrospections[anti.typeId]?.nuclearOrdnanceCost ?: 4_000L
                        if (budget.canAuthorize(ammoCost, 0.0, AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION)) {
                            val res = sink.submit(
                                UnitAction(
                                    actionId = sink.nextActionId("ai-antinuke-ammo"),
                                    actorPlayerId = context.playerId,
                                    unitId = anti.unitId,
                                    actionName = buildKey,
                                    world = sink.world,
                                ),
                            )
                            if (res is ActionResult.Accepted) {
                                budget.recordImmediateSpend(ammoCost, 0.0)
                            }
                        }
                    }
                }
            }

            if (profile.allowOffensiveNukes) {
                for (silo in ownNukeSilos) {
                    val ua = silo.unitActions ?: continue
                    val def = defs[silo.typeId] ?: continue
                    val ammoAction = def.customActions?.actions?.firstOrNull { it.ammoProduction != null }
                    val launchAction = def.customActions?.actions?.firstOrNull { it.groundLaunch != null }
                    val buildKey = ammoAction?.name ?: "buildNuke"
                    val launchKey = launchAction?.name ?: "launchNuke"
                    val isDirectPayLauncher = def.nuclearSilo == null && ammoAction == null && ua.stockpile == null

                    // Craft warhead up to 2 ready/queued when affordable (respects P0 spend freeze)
                    if (!freezeNonEmergencySpend && !isDirectPayLauncher) {
                        val canBuild = ua.actions.any { it.name == buildKey && it.available }
                        val warheadsCommitted = (ua.stockpile ?: 0) + ua.queue.count { it.name == buildKey }
                        if (canBuild && warheadsCommitted < 2) {
                            val warheadCost = context.unitIntrospections[silo.typeId]?.nuclearOrdnanceCost ?: 11_000L
                            if (budget.canAuthorize(warheadCost, 0.0, AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC)) {
                                val res = sink.submit(
                                    UnitAction(
                                        actionId = sink.nextActionId("ai-nuke-ammo"),
                                        actorPlayerId = context.playerId,
                                        unitId = silo.unitId,
                                        actionName = buildKey,
                                        world = sink.world,
                                    ),
                                )
                                if (res is ActionResult.Accepted) {
                                    budget.recordImmediateSpend(warheadCost, 0.0)
                                }
                            }
                        }
                    }

                    // Launch warhead at a high-value fog-confirmed enemy cluster (`[260, 9999]` range & zero friendly fire)
                    val directLaunchCost = if (isDirectPayLauncher) {
                        launchAction?.groundLaunch?.price ?: context.unitIntrospections[silo.typeId]?.nuclearOrdnanceCost ?: 0L
                    } else 0L
                    val ammoOrDirectPayReady = if (isDirectPayLauncher) {
                        !freezeNonEmergencySpend && budget.canAuthorize(directLaunchCost, 0.0, AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC)
                    } else {
                        (ua.stockpile ?: 0) > 0
                    }
                    val canLaunch = ammoOrDirectPayReady &&
                        ua.actions.any { it.name == launchKey && it.available } &&
                        ua.queue.none { it.name == launchKey } &&
                        (nowStep - lastNukeLaunchStep >= NUKE_LAUNCH_COOLDOWN_STEPS)
                    if (canLaunch) {
                        val ordRange = context.unitIntrospections[silo.typeId]?.nuclearOrdnanceRange
                        val minRange = max(NUKE_MIN_SAFE_RANGE_WORLD, ordRange?.start ?: NUKE_MIN_SAFE_RANGE_WORLD)
                        val maxRange = min(9_900.0, ordRange?.endInclusive ?: 9_900.0)
                        val target = selectHighValueNukeTarget(
                            context = context,
                            siloPosition = silo.position,
                            minRange = minRange,
                            maxRange = maxRange,
                            ownAlive = ownAlive,
                            visibleAlliedUnits = visibleAlliedUnits,
                            visibleHostiles = visibleHostiles,
                            visibleHostileBuildings = visibleHostileBuildings,
                            intel = intel,
                            hostileGrid = hostileGrid,
                            ownAliveGrid = ownAliveGrid,
                        )
                        if (target != null) {
                            val res = sink.submit(
                                UnitAction(
                                    actionId = sink.nextActionId("ai-nuke-fire"),
                                    actorPlayerId = context.playerId,
                                    unitId = silo.unitId,
                                    actionName = launchKey,
                                    world = sink.world,
                                    target = target,
                                ),
                            )
                            if (res is ActionResult.Accepted) {
                                lastNukeLaunchStep = nowStep
                                if (isDirectPayLauncher && directLaunchCost > 0L) {
                                    budget.recordImmediateSpend(directLaunchCost, 0.0)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. Experimental Attachment Slot Basic Turret Installation (`SPEC §3.3` — two-step parent slot protocol)
        if (!freezeNonEmergencySpend) {
            for (parent in ownSlottedParents) {
                if (parent.constructionProgress < 1f || parent.height > 2.0) continue
                val overview = parent.attachmentOverview ?: continue
                val emptySlot = overview.slots.firstOrNull { slot ->
                    slot.progress >= 1f && !roster.attachmentTurretInstallsBySlotId[slot.typeId].isNullOrEmpty()
                } ?: continue
                val installOptions = roster.attachmentTurretInstallsBySlotId[emptySlot.typeId].orEmpty()
                if (installOptions.isEmpty()) continue

                // Step A: Select the empty slot on the parent chassis first so `parent.unitActions` projects slot availability
                if (overview.selectedSlot != emptySlot.number) {
                    sink.submit(
                        UnitAction(
                            actionId = sink.nextActionId("ai-slot-sel"),
                            actorPlayerId = context.playerId,
                            unitId = parent.unitId,
                            actionName = "selectSlot${emptySlot.number}",
                            world = sink.world,
                        ),
                    )
                    continue
                }

                // Step B: Install an affordable general/AA turret once the selected slot action reports `available == true`
                val ua = parent.unitActions ?: continue
                if (ua.queue.isNotEmpty()) continue
                val availableNames = ua.actions.filter { it.available }.mapTo(HashSet()) { it.name }
                val chosen = installOptions
                    .filter { opt ->
                        opt.actionId in availableNames &&
                            budget.canAuthorize(opt.price, 0.0, AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC)
                    }
                    .maxByOrNull { opt ->
                        val aaBonus = if (intel.smoothedAirThreat > 0.25 && opt.canAttackAir) 2.4 else 1.0
                        val landBonus = if (opt.canAttackLand) 1.35 else 0.75
                        max(10.0, opt.effectiveDps) * aaBonus * landBonus / max(500.0, opt.price.toDouble())
                    } ?: continue

                val res = sink.submit(
                    UnitAction(
                        actionId = sink.nextActionId("ai-slot-inst"),
                        actorPlayerId = context.playerId,
                        unitId = parent.unitId,
                        actionName = chosen.actionId,
                        world = sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    budget.recordImmediateSpend(chosen.price, 0.0)
                }
            }
        }

        // 3. Submarine dive/surface posture: dive against warships/aircraft, surface to shell undefended coastal land buildings
        for (u in ownAlive) {
            val subState = u.submarine ?: continue
            val enemyMobileOrTurretNear = hostileGrid.anyWithinRadius(u.position.x, u.position.y, 320.0) { h ->
                val hDef = defs[h.typeId]
                hDef?.building == null || context.unitIntrospections[h.typeId]?.canAttackUnits == true
            }
            val coastalLandBuildingNear = hostileBuildingGrid.hasAnyWithinRadius(u.position.x, u.position.y, 300.0)
            val desiredSurface = coastalLandBuildingNear && !enemyMobileOrTurretNear
            val lastToggle = lastSubDepthOrderStep[u.unitId] ?: -10_000L
            if (subState.underwater == desiredSurface && (nowStep - lastToggle) >= 180L) {
                val res = sink.submit(
                    SubmarineDepthAction(
                        actionId = sink.nextActionId("ai-sub-depth"),
                        actorPlayerId = context.playerId,
                        unitId = u.unitId,
                        surface = desiredSurface,
                        world = sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    lastSubDepthOrderStep[u.unitId] = nowStep
                }
            }
        }
    }

    private fun selectHighValueNukeTarget(
        context: AiMatchContext,
        siloPosition: Position,
        minRange: Double,
        maxRange: Double,
        ownAlive: List<UnitObservation>,
        visibleAlliedUnits: List<UnitObservation>,
        visibleHostiles: List<UnitObservation>,
        visibleHostileBuildings: List<UnitObservation>,
        intel: AiTacticalIntelSnapshot,
        hostileGrid: AiCoarseUnitGrid,
        ownAliveGrid: AiCoarseUnitGrid,
    ): Position? {
        val candidateCenters = ArrayList<Position>()
        for (b in visibleHostileBuildings) candidateCenters += b.position
        for (c in intel.rememberedContacts) {
            if (c.isBuilding) candidateCenters += c.position
        }
        if (candidateCenters.isEmpty()) {
            for (h in visibleHostiles) candidateCenters += h.position
        }
        if (candidateCenters.isEmpty()) return null

        var bestPos: Position? = null
        var bestValue = 0.0

        for (center in candidateCenters) {
            val distFromSiloSq = aiDistSq(center, siloPosition)
            if (distFromSiloSq < minRange * minRange || distFromSiloSq > maxRange * maxRange) continue

            val hitsFriendly = ownAliveGrid.hasAnyWithinRadius(center.x, center.y, NUKE_FRIENDLY_SAFE_RADIUS_WORLD) ||
                visibleAlliedUnits.any { u ->
                    aiDistSq(u.position, center) <= NUKE_FRIENDLY_SAFE_RADIUS_WORLD * NUKE_FRIENDLY_SAFE_RADIUS_WORLD
                }
            if (hitsFriendly) continue

            var clusterValue = 0.0
            hostileGrid.forEachWithinRadius(center.x, center.y, 220.0) { h ->
                val cost = (context.unitIntrospections[h.typeId]?.cost ?: 400L).toDouble()
                val bldMult = if (context.unitDefinitions[h.typeId]?.building != null) 1.5 else 1.0
                clusterValue += cost * bldMult
            }
            if (clusterValue == 0.0) {
                // Remembered building cluster under memory fog
                for (c in intel.rememberedContacts) {
                    if (c.isBuilding && aiDistSq(c.position, center) <= 220.0 * 220.0) {
                        clusterValue += max(1_500.0, c.estimatedValue)
                    }
                }
            }
            if (clusterValue >= NUKE_MIN_CLUSTER_VALUE && clusterValue > bestValue) {
                bestValue = clusterValue
                bestPos = center
            }
        }
        return bestPos
    }

    companion object {
        private const val NUKE_MIN_SAFE_RANGE_WORLD: Double = 300.0
        private const val NUKE_FRIENDLY_SAFE_RADIUS_WORLD: Double = 280.0
        private const val NUKE_MIN_CLUSTER_VALUE: Double = 1_400.0
        private const val NUKE_LAUNCH_COOLDOWN_STEPS: Long = 300L
    }
}
