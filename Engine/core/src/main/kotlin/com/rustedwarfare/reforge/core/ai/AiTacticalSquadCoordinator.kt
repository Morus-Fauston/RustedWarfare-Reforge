package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.isDeployableBuildingForm
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BuildAction
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RepairUnitAction
import com.rustedwarfare.reforge.core.sim.SubmarineDepthAction
import com.rustedwarfare.reforge.core.sim.UnitAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

private data class RememberedEnemyContact(
    val bucketKey: Long,
    var position: Position,
    var isBuilding: Boolean,
    var estimatedValue: Double,
    var lastSeenStep: Long,
)

private data class SquadOrderRecord(
    val target: Position,
    val issuedStep: Long,
    val isDefenseOrder: Boolean,
)

private data class ScoutOrderRecord(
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

    private var latestHints: AiTacticalProductionHints = AiTacticalProductionHints.NONE
    private var smoothedAirThreat: Double = 0.0
    private var smoothedSubThreat: Double = 0.0

    private val rememberedContacts = LinkedHashMap<Long, RememberedEnemyContact>()
    private val squadOrdersByUnitId = LinkedHashMap<String, SquadOrderRecord>()
    private val scoutOrdersByUnitId = LinkedHashMap<String, ScoutOrderRecord>()
    private val retreatingUnitsSinceStep = LinkedHashMap<String, Long>()
    private val lastRetreatMoveStep = LinkedHashMap<String, Long>()
    private val factoryExitWaitSinceStep = LinkedHashMap<String, Long>()
    private val lastSubDepthOrderStep = LinkedHashMap<String, Long>()
    private val clearedSpawnCooldownUntil = LinkedHashMap<Long, Long>()
    private val sectorVisitedUntilStep = LinkedHashMap<Int, Long>()

    private var lastStagingCount: Int = 0
    private var stagingUnchangedSinceStep: Long = 0L
    private var lastOffensiveDispatchStep: Long = 0L
    private var freshOffensiveWavesDispatched: Int = 0
    private var sectorSweepCursor: Int = 0
    private var lastNukeLaunchStep: Long = -10_000L
    private var nonceCounter: Long = 0L

    override fun onMatchStart(context: AiMatchContext, roster: AiRosterIndex) {
        resetState()
        sectorSweepCursor = Math.floorMod(context.playerId.hashCode(), SECTOR_GRID_DIM * SECTOR_GRID_DIM)
    }

    override fun onMatchEnd() {
        resetState()
    }

    override fun currentProductionHints(): AiTacticalProductionHints = latestHints

    private fun resetState() {
        latestHints = AiTacticalProductionHints.NONE
        smoothedAirThreat = 0.0
        smoothedSubThreat = 0.0
        rememberedContacts.clear()
        squadOrdersByUnitId.clear()
        scoutOrdersByUnitId.clear()
        retreatingUnitsSinceStep.clear()
        lastRetreatMoveStep.clear()
        factoryExitWaitSinceStep.clear()
        lastSubDepthOrderStep.clear()
        clearedSpawnCooldownUntil.clear()
        sectorVisitedUntilStep.clear()
        lastStagingCount = 0
        stagingUnchangedSinceStep = 0L
        lastOffensiveDispatchStep = 0L
        freshOffensiveWavesDispatched = 0
        sectorSweepCursor = 0
        lastNukeLaunchStep = -10_000L
        nonceCounter = 0L
    }

    private fun nextHex32Nonce(context: AiMatchContext, stepIndex: Long): String {
        nonceCounter += 1L
        return nextAiHex32Nonce(context.random, stepIndex, nonceCounter)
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
        val defs = context.unitDefinitions

        val ownAlive = ArrayList<UnitObservation>()
        val ownBuildings = ArrayList<UnitObservation>()
        val ownMobileCombat = ArrayList<UnitObservation>()
        val ownMobileBuilders = ArrayList<UnitObservation>()
        val ownRepairBays = ArrayList<UnitObservation>()
        val ownNukeSilos = ArrayList<UnitObservation>()
        val ownAntiNukes = ArrayList<UnitObservation>()
        val ownSlottedParents = ArrayList<UnitObservation>()
        val visibleAlliedUnits = ArrayList<UnitObservation>()
        val visibleHumanAllyCombat = ArrayList<UnitObservation>()
        val visibleHostiles = ArrayList<UnitObservation>()
        val visibleHostileBuildings = ArrayList<UnitObservation>()

        val repairBayIds = roster.repairBays.mapTo(HashSet()) { it.unitId }
        val nukeIds = roster.nukeLaunchers.mapTo(HashSet()) { it.unitId }
        val antiNukeIds = roster.antiNukeInterceptors.mapTo(HashSet()) { it.unitId }
        val humanAllySeatIds = context.seats
            .filter { it.control == PlayerControl.LOCAL && it.playerId != context.playerId && context.areAllies(it.playerId) }
            .mapTo(HashSet()) { it.playerId }

        for (u in observation.units) {
            if (!u.alive || u.carriedBy != null) continue
            val def = defs[u.typeId] ?: continue
            if (u.ownerPlayerId == context.playerId) {
                if (u.attachment == null) {
                    ownAlive += u
                }
                if (u.attachmentOverview != null && u.attachment == null) {
                    ownSlottedParents += u
                }
                if (def.attachmentModule != null) continue
                if (def.building != null) {
                    ownBuildings += u
                    if (u.constructionProgress >= 1f) {
                        if (u.typeId in repairBayIds) ownRepairBays += u
                        if (u.typeId in nukeIds) ownNukeSilos += u
                        if (u.typeId in antiNukeIds) ownAntiNukes += u
                    }
                } else if (def.movement.type != MovementType.NONE) {
                    if (isDedicatedEconomyBuilder(roster, def)) {
                        ownMobileBuilders += u
                    } else {
                        val combatEntry = roster.combatEntry(u.typeId)
                        if (combatEntry != null && combatEntry.hasAttachmentSlots) {
                            // Slotted experimental combat parent (`modularSpider` etc.): join combat once chassis
                            // itself can attack OR at least 1 completed offensive turret module is installed (`B-02`)
                            val hasArmedSlot = u.attachmentOverview?.slots?.any { slot ->
                                slot.progress >= 1f && (context.unitIntrospections[slot.typeId]?.canAttackUnits == true)
                            } == true
                            if (combatEntry.introspection.canAttackUnits || hasArmedSlot) {
                                ownMobileCombat += u
                            }
                        } else if (combatEntry != null || roster.scoutUnits.any { it.unitId == u.typeId }) {
                            ownMobileCombat += u
                        }
                    }
                }
            } else if (context.areAllies(u.ownerPlayerId)) {
                if (u.attachment == null) {
                    visibleAlliedUnits += u
                    if (u.ownerPlayerId in humanAllySeatIds && def.building == null && !isDedicatedEconomyBuilder(roster, def)) {
                        val intro = context.unitIntrospections[u.typeId] ?: def.aiIntrospection()
                        if (intro.canAttackUnits) {
                            visibleHumanAllyCombat += u
                        }
                    }
                }
            } else if (context.isHostile(u.ownerPlayerId)) {
                if (u.attachment == null) {
                    visibleHostiles += u
                    if (def.building != null) {
                        visibleHostileBuildings += u
                    }
                }
            }
        }
        // Pure-combat fallback: only draft idle armed engineers into combat if zero buildings and zero combat units exist
        if (ownBuildings.isEmpty() && ownMobileCombat.isEmpty()) {
            for (b in ownMobileBuilders) {
                if (b.tasks.isEmpty() && roster.combatEntry(b.typeId) != null) {
                    ownMobileCombat += b
                }
            }
        }

        val ownAliveIds = ownAlive.mapTo(HashSet()) { it.unitId }
        pruneDeadUnitTracking(ownAliveIds, nowStep)

        if (ownAlive.isEmpty()) return

        val homeAnchor = resolveHomeAnchor(context, roster, ownBuildings, ownMobileCombat, ownMobileBuilders)

        // 1. Update enemy contact memory, clear visually verified empty contacts/spawns, and compute threat hints
        updateRememberedContactsAndThreatHints(
            context = context,
            observation = observation,
            profile = profile,
            ownAlive = ownAlive,
            visibleHostiles = visibleHostiles,
            visibleHostileBuildings = visibleHostileBuildings,
            homeAnchor = homeAnchor,
        )

        val budget = stepContext?.budget ?: AiEconomyBudget.evaluate(context, roster, profile, observation)
        val freezeNonEmergencySpend = stepContext?.freezeNonEmergencySpend == true
        val committedBuilderIds = stepContext?.committedBuilderIds.orEmpty()

        // 2. Special mechanisms: nuclear ordnance, anti-nuke restock, and experimental attachment slot turrets
        runSpecialOrdnanceAndSlotStep(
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
            sink = sink,
        )

        // 2.5 Protect units still executing factory `production-exit` MOVE and rescue any ground/naval unit trapped inside a building footprint
        val exitingFactoryIds = protectAndUnstickFactoryDepartures(
            context = context,
            observation = observation,
            ownBuildings = ownBuildings,
            ownMobileCombat = ownMobileCombat,
            sink = sink,
        )

        // 3. `HARD` damaged high-value unit retreat to repair bay / idle builder & active builder maintenance
        val reservedRetreatingIds = if (profile.enableHardUnitRetreatRepair) {
            runHardUnitRetreatStep(
                context = context,
                observation = observation,
                ownMobileCombat = ownMobileCombat.filter { it.unitId !in exitingFactoryIds },
                ownRepairBays = ownRepairBays,
                ownMobileBuilders = ownMobileBuilders,
                visibleHostileBuildings = visibleHostileBuildings,
                homeAnchor = homeAnchor,
                sink = sink,
            )
        } else {
            retreatingUnitsSinceStep.clear()
            lastRetreatMoveStep.clear()
            emptySet()
        }

        if (profile.enableActiveBuilderMaintenance) {
            runActiveBuilderMaintenanceAndOutpostDefense(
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
                visibleHostiles = visibleHostiles,
                homeAnchor = homeAnchor,
                sink = sink,
            )
        }

        // 4. Fog-of-war scouting (Memory & Hardcore fog); never drafts non-dedicated combat tanks away while base is under active raid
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

        // 6. Detect human ally combat engagement for 2v2 follow-up (`SPEC §3.4`)
        val allyEngagementZone = detectHumanAllyCombatZone(
            context = context,
            visibleHumanAllyCombat = visibleHumanAllyCombat,
            visibleHostiles = visibleHostiles,
        )

        // 7. Squad staging, shared flow-field offensive push (`submitGroupAttackMove`), & endgame mop-up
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
            allyEngagementZone = allyEngagementZone,
            homeAnchor = homeAnchor,
            sink = sink,
        )
    }

    private fun pruneDeadUnitTracking(ownAliveIds: Set<String>, nowStep: Long) {
        squadOrdersByUnitId.keys.retainAll(ownAliveIds)
        scoutOrdersByUnitId.keys.retainAll(ownAliveIds)
        retreatingUnitsSinceStep.keys.retainAll(ownAliveIds)
        lastRetreatMoveStep.keys.retainAll(ownAliveIds)
        factoryExitWaitSinceStep.keys.retainAll(ownAliveIds)
        lastSubDepthOrderStep.keys.retainAll(ownAliveIds)

        val spawnIter = clearedSpawnCooldownUntil.entries.iterator()
        while (spawnIter.hasNext()) {
            if (spawnIter.next().value <= nowStep) spawnIter.remove()
        }
        val secIter = sectorVisitedUntilStep.entries.iterator()
        while (secIter.hasNext()) {
            if (secIter.next().value <= nowStep) secIter.remove()
        }
    }

    private fun updateRememberedContactsAndThreatHints(
        context: AiMatchContext,
        observation: PlayerObservation,
        profile: BasicAiProfile,
        ownAlive: List<UnitObservation>,
        visibleHostiles: List<UnitObservation>,
        visibleHostileBuildings: List<UnitObservation>,
        homeAnchor: Position,
    ) {
        val nowStep = observation.stepIndex
        val defs = context.unitDefinitions

        var visibleMobileCombatCost = 0.0
        var visibleAirCost = 0.0
        var visibleSubCost = 0.0
        var visibleNavalCost = 0.0
        var visibleSlowHeavyGroundCost = 0.0

        val currentStepBucketSum = HashMap<Long, Double>()

        // Record/refresh visible hostile contacts into spatial buckets
        for (h in visibleHostiles) {
            val hDef = defs[h.typeId] ?: continue
            val intro = context.unitIntrospections[h.typeId] ?: hDef.aiIntrospection()
            val valScore = max(100.0, intro.cost.toDouble())
            val isBld = hDef.building != null
            if (!isBld) {
                visibleMobileCombatCost += valScore
            }

            val isFlying = hDef.movement.type == MovementType.AIR ||
                (h.flightPose != null && h.flightPose.fall == null && h.height > 2.0) ||
                (h.amphibiousJet != null && h.amphibiousJet.movementType == MovementType.AIR)
            val isSubmerged = h.submarine?.underwater == true || h.amphibiousJet?.underwater == true
            val isNaval = hDef.movement.type == MovementType.WATER && !isSubmerged

            if (!isBld && isFlying) visibleAirCost += valScore
            if (!isBld && isSubmerged) visibleSubCost += valScore
            if (!isBld && isNaval) visibleNavalCost += valScore
            if (!isBld && hDef.movement.type == MovementType.LAND && intro.moveSpeed <= 0.85 && intro.cost >= 1_200L) {
                visibleSlowHeavyGroundCost += valScore
            }

            val bKey = contactBucketKey(h.position)
            val newBucketSum = (currentStepBucketSum[bKey] ?: 0.0) + valScore * (if (isBld) 1.5 else 1.0)
            currentStepBucketSum[bKey] = newBucketSum
            val existing = rememberedContacts[bKey]
            if (existing == null) {
                if (rememberedContacts.size >= MAX_REMEMBERED_CONTACTS) {
                    val oldestKey = rememberedContacts.entries.minByOrNull { it.value.lastSeenStep }?.key
                    if (oldestKey != null) rememberedContacts.remove(oldestKey)
                }
                rememberedContacts[bKey] = RememberedEnemyContact(
                    bucketKey = bKey,
                    position = h.position,
                    isBuilding = isBld,
                    estimatedValue = newBucketSum,
                    lastSeenStep = nowStep,
                )
            } else {
                if (isBld || !existing.isBuilding) {
                    existing.position = h.position
                }
                existing.isBuilding = existing.isBuilding || isBld
                existing.estimatedValue = max(existing.estimatedValue, newBucketSum)
                existing.lastSeenStep = nowStep
            }
        }

        // Evict stale mobile contacts OR contacts that friendly units now stand near with zero visible enemies!
        val contactIter = rememberedContacts.entries.iterator()
        while (contactIter.hasNext()) {
            val (_, contact) = contactIter.next()
            val age = nowStep - contact.lastSeenStep
            if (!contact.isBuilding && age > MOBILE_CONTACT_EXPIRY_STEPS) {
                contactIter.remove()
                continue
            }
            if (age > BUILDING_CONTACT_EXPIRY_STEPS) {
                contactIter.remove()
                continue
            }
            if (age > 0L) {
                if (contact.isBuilding) {
                    // Building contacts never walk away: only evict when a friendly unit clearly has line-of-sight over
                    // the exact building spot AND no hostile building remains within the bucket radius!
                    val clearlyInspected = ownAlive.any { u ->
                        val fullSightPx = (defs[u.typeId]?.fogOfWarSightRange ?: 12) * max(observation.tileWidth, observation.tileHeight).toDouble()
                        hypot(u.position.x - contact.position.x, u.position.y - contact.position.y) <= max(110.0, fullSightPx * 0.58)
                    }
                    val buildingStillNear = visibleHostileBuildings.any { b ->
                        hypot(b.position.x - contact.position.x, b.position.y - contact.position.y) <= 220.0
                    }
                    if (clearlyInspected && !buildingStillNear) {
                        contactIter.remove()
                    }
                } else {
                    val friendlyOnSpot = ownAlive.any { u ->
                        val sightPx = ((defs[u.typeId]?.fogOfWarSightRange ?: 12) * max(observation.tileWidth, observation.tileHeight)) * 0.70
                        hypot(u.position.x - contact.position.x, u.position.y - contact.position.y) <= max(140.0, sightPx)
                    }
                    val hostileStillNear = visibleHostiles.any { h ->
                        hypot(h.position.x - contact.position.x, h.position.y - contact.position.y) <= 240.0
                    }
                    if (friendlyOnSpot && !hostileStillNear) {
                        contactIter.remove()
                    }
                }
            }
        }

        // Mark hostile static spawn points as temporarily cleared when friendly units inspect them and find no enemies
        for ((pid, pts) in context.initialSpawnPointsByPlayer) {
            if (!context.isHostile(pid)) continue
            for (sp in pts) {
                val spKey = contactBucketKey(sp)
                val friendlyInspecting = ownAlive.any { u ->
                    hypot(u.position.x - sp.x, u.position.y - sp.y) <= 170.0
                }
                val hostileNearSpawn = visibleHostiles.any { h ->
                    hypot(h.position.x - sp.x, h.position.y - sp.y) <= 240.0
                }
                if (friendlyInspecting && !hostileNearSpawn) {
                    clearedSpawnCooldownUntil[spKey] = nowStep + CLEARED_SPAWN_COOLDOWN_STEPS
                }
            }
        }

        if (visibleMobileCombatCost > 0.0) {
            val instantAirRatio = (visibleAirCost / visibleMobileCombatCost).coerceIn(0.0, 1.0)
            val instantSubRatio = (visibleSubCost / visibleMobileCombatCost).coerceIn(0.0, 1.0)
            val airBoost = if (visibleAirCost >= 200.0) max(0.40, instantAirRatio * 1.6) else instantAirRatio
            val subBoost = if (visibleSubCost >= 250.0) max(0.40, instantSubRatio * 1.6) else instantSubRatio
            smoothedAirThreat = max(smoothedAirThreat * 0.88, airBoost).coerceIn(0.0, 2.0)
            smoothedSubThreat = max(smoothedSubThreat * 0.88, subBoost).coerceIn(0.0, 2.0)
        } else {
            smoothedAirThreat = (smoothedAirThreat * 0.92).let { if (it < 0.05) 0.0 else it }
            smoothedSubThreat = (smoothedSubThreat * 0.92).let { if (it < 0.05) 0.0 else it }
        }

        val enemyHasVisibleAaTurrets = visibleHostileBuildings.any { b ->
            val intro = context.unitIntrospections[b.typeId]
            intro != null && intro.canAttackFlyingUnits && !intro.canAttackLandUnits
        }
        val preferredCounter: AiCombatDomain? = if (profile.enableDomainCounterComposition && visibleMobileCombatCost >= 500.0) {
            when {
                visibleNavalCost / visibleMobileCombatCost >= 0.45 && !enemyHasVisibleAaTurrets -> AiCombatDomain.AIR
                visibleAirCost / visibleMobileCombatCost >= 0.40 -> AiCombatDomain.LAND
                visibleSlowHeavyGroundCost / visibleMobileCombatCost >= 0.45 && !enemyHasVisibleAaTurrets -> AiCombatDomain.AIR
                else -> null
            }
        } else {
            null
        }

        val primaryFront = visibleHostileBuildings
            .minByOrNull { hypot(it.position.x - homeAnchor.x, it.position.y - homeAnchor.y) }?.position
            ?: rememberedContacts.values.filter { it.isBuilding }
                .minByOrNull { hypot(it.position.x - homeAnchor.x, it.position.y - homeAnchor.y) }?.position
            ?: visibleHostiles.minByOrNull { hypot(it.position.x - homeAnchor.x, it.position.y - homeAnchor.y) }?.position
            ?: unvisitedHostileSpawns(context, homeAnchor).firstOrNull()

        latestHints = AiTacticalProductionHints(
            enemyAirThreatWeight = smoothedAirThreat,
            enemySubThreatWeight = smoothedSubThreat,
            preferredCounterDomain = preferredCounter,
            primaryFrontTarget = primaryFront,
        )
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

        val commandBaseIds = roster.commandBases.mapTo(HashSet()) { it.unitId }
        val turretIds = (roster.groundTurrets + roster.antiAirTurrets + roster.pointDefenseBuildings).mapTo(HashSet()) { it.unitId }
        val rankedThreats = ArrayList<Pair<UnitObservation, Double>>()

        for (h in visibleHostiles) {
            val hIntro = context.unitIntrospections[h.typeId]
            val armedBonus = if (hIntro?.canAttackUnits == true) 240.0 else -500.0
            var bestForHostile = Double.NEGATIVE_INFINITY
            for (b in ownBuildings) {
                // Do not pull offensive armies back to defend disposable midfield turrets built far from base/economy
                if (b.typeId in turretIds) continue
                val dist = hypot(h.position.x - b.position.x, h.position.y - b.position.y)
                if (dist > DEFENSE_ALERT_RADIUS_WORLD) continue
                val assetWeight = when {
                    b.typeId in commandBaseIds -> 300.0
                    roster.factoryEntry(b.typeId) != null -> 220.0
                    else -> 140.0
                }
                val score = assetWeight + armedBonus - dist * 0.35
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
                    if (!canUnitEngageTarget(context, entry, u, h, hDef)) return@filter false
                    val distToThreat = hypot(u.position.x - h.position.x, u.position.y - h.position.y)
                    if (distToThreat > DEFENSE_RECALL_MAX_DISTANCE_WORLD) return@filter false
                    // Do not pull forward assault units that are already attacking an enemy building far from home!
                    val assaultingEnemyBase = distToThreat > 420.0 && visibleHostiles.any { hb ->
                        defs[hb.typeId]?.building != null &&
                            hypot(hb.position.x - u.position.x, hb.position.y - u.position.y) <= 340.0
                    }
                    if (assaultingEnemyBase) return@filter false
                    resolveReachableCombatTarget(context, observation, u, h.position) != null
                }
                .sortedBy { u -> hypot(u.position.x - h.position.x, u.position.y - h.position.y) }
            if (responders.isNotEmpty()) {
                selectedThreat = h
                candidateDefenders = responders
                break
            }
        }

        val threat = selectedThreat ?: return emptySet()

        // Estimate local raiding force value near threat so we recall proportional nearby defenders
        // and NEVER yank an entire offensive invasion fleet away from the enemy's own base!
        val localRaiderValue = visibleHostiles
            .filter { hypot(it.position.x - threat.position.x, it.position.y - threat.position.y) <= 320.0 }
            .sumOf { (context.unitIntrospections[it.typeId]?.cost ?: 350L).toDouble() }
        val maxRecallBudgetValue = max(1_400.0, localRaiderValue * 2.4)

        val defenders = ArrayList<UnitObservation>()
        val needsCommandUnits = ArrayList<UnitObservation>()
        var recalledValue = 0.0

        for (u in candidateDefenders) {
            if (defenders.size >= 2 && recalledValue >= maxRecallBudgetValue) break
            val targetForUnit = resolveReachableCombatTarget(context, observation, u, threat.position) ?: continue
            defenders += u
            recalledValue += (context.unitIntrospections[u.typeId]?.cost ?: 350L).toDouble()

            val prev = squadOrdersByUnitId[u.unitId]
            val alreadyResponding = prev != null && prev.isDefenseOrder &&
                hypot(prev.target.x - targetForUnit.x, prev.target.y - targetForUnit.y) <= 130.0 &&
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

        val turretIds = (roster.groundTurrets + roster.antiAirTurrets + roster.pointDefenseBuildings).mapTo(HashSet()) { it.unitId }
        val baseUnderArmedRaid = visibleHostiles.any { hostile ->
            context.unitIntrospections[hostile.typeId]?.canAttackUnits == true &&
                ownBuildings.any { b ->
                    b.typeId !in turretIds &&
                        hypot(hostile.position.x - b.position.x, hostile.position.y - b.position.y) <= DEFENSE_ALERT_RADIUS_WORLD
                }
        }

        val hasAnyFog = sampleMapHasUnexploredCells(observation)
        val hasKnownEnemyBase = visibleHostiles.any { context.unitDefinitions[it.typeId]?.building != null } ||
            rememberedContacts.values.any { it.isBuilding }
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

        val scoutTypeIds = roster.scoutUnits.mapTo(HashSet()) { it.unitId }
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
                val nextWaypoint = selectNextScoutWaypoint(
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
            val activelyFiring = u.attackTargetId != null || visibleHostiles.any { h ->
                canUnitEngageTarget(context, entry, u, h, defs[h.typeId]) &&
                    hypot(h.position.x - u.position.x, h.position.y - u.position.y) <= effectiveRange
            }
            val distToPrevTarget = hypot(u.position.x - prev.target.x, u.position.y - prev.target.y)
            val targetSpotVisiblyCleared = !activelyFiring &&
                visibleHostiles.none { h -> hypot(h.position.x - prev.target.x, h.position.y - prev.target.y) <= 210.0 } &&
                ownMobileCombat.any { f ->
                    val sightPx = (defs[f.typeId]?.fogOfWarSightRange ?: 12) * max(observation.tileWidth, observation.tileHeight) * 0.72
                    hypot(f.position.x - prev.target.x, f.position.y - prev.target.y) <= max(165.0, sightPx)
                }
            val clearedAssignedSpot = (distToPrevTarget <= 165.0 && !activelyFiring) || targetSpotVisiblyCleared
            val idleOutOfRange = u.tasks.isEmpty() && !activelyFiring
            val mapScale = max(100, max(observation.mapWidthTiles, observation.mapHeightTiles)).toLong()
            val squadLongMarchTimeoutSteps = (SQUAD_LONG_MARCH_TIMEOUT_STEPS * mapScale) / 100L
            val orderTimedOut = nowStep - prev.issuedStep >= squadLongMarchTimeoutSteps && !activelyFiring

            if (idleOutOfRange || clearedAssignedSpot) {
                val isForwardInField = hypot(u.position.x - homeAnchor.x, u.position.y - homeAnchor.y) > 320.0
                val hasKnownForwardObjective = isForwardInField && (
                    targetSpotVisiblyCleared ||
                        visibleHostiles.any { h ->
                            canUnitEngageTarget(context, entry, u, h, defs[h.typeId]) &&
                                hypot(h.position.x - u.position.x, h.position.y - u.position.y) <= 560.0 &&
                                canUnitReachWithinWeaponRange(context, observation, u, entry, h.position)
                        } || rememberedContacts.values.any { c ->
                            c.isBuilding && hypot(c.position.x - u.position.x, c.position.y - u.position.y) <= 900.0
                        } || unvisitedHostileSpawns(context, u.position).isNotEmpty()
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
                canUnitEngageTarget(context, entry, u, h, defs[h.typeId]) &&
                    canUnitReachWithinWeaponRange(context, observation, u, entry, h.position)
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
                        canUnitEngageTarget(context, entry, u, h, defs[h.typeId]) &&
                            canUnitReachWithinWeaponRange(context, observation, u, entry, h.position)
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
            resolveReachableCombatTarget(context, observation, u, rawObjective)
        } ?: cohortUnits.firstNotNullOfOrNull { u ->
            resolveCohortMopUpFallbackTarget(context, observation, u, nowStep)
        } ?: return false
        val eligibleIds = cohortUnits
            .filter { u ->
                if (resolveReachableCombatTarget(context, observation, u, resolvedTarget) == null) return@filter false
                val prev = squadOrdersByUnitId[u.unitId]
                val alreadyExecutingSameOrder = prev != null &&
                    prev.isDefenseOrder == isDefenseOrder &&
                    hypot(prev.target.x - resolvedTarget.x, prev.target.y - resolvedTarget.y) <= 130.0 &&
                    (nowStep - prev.issuedStep) < DEFENSE_REISSUE_COOLDOWN_STEPS &&
                    u.tasks.isNotEmpty()
                !alreadyExecutingSameOrder
            }
            .map { it.unitId }
        if (eligibleIds.isEmpty()) return false

        sink.submitGroupAttackMove(
            unitIds = eligibleIds,
            target = resolvedTarget,
            cohortEscort = false,
            append = false,
        )
        for (uid in eligibleIds) {
            squadOrdersByUnitId[uid] = SquadOrderRecord(
                target = resolvedTarget,
                issuedStep = nowStep,
                isDefenseOrder = isDefenseOrder,
            )
        }
        return true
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
        val squadCenter = averagePosition(squadSampleUnits) ?: homeAnchor
        val defs = context.unitDefinitions

        // 1. Visible hostile buildings (destroy unit-producing factories & low-HP structures first to cut reinforcements, then Command Center)
        val commandBaseIds = roster.commandBases.mapTo(HashSet()) { it.unitId }
        val bestVisibleBld = visibleHostileBuildings
            .filter { b ->
                val bDef = defs[b.typeId]
                squadSampleUnits.any { u ->
                    val entry = roster.combatEntry(u.typeId)
                    (entry == null || canUnitEngageTarget(context, entry, u, b, bDef)) &&
                        canUnitReachWithinWeaponRange(context, observation, u, entry, b.position)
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
                squadSampleUnits.any { u ->
                    val entry = roster.combatEntry(u.typeId)
                    (entry != null && canUnitEngageTarget(context, entry, u, h, hDef)) &&
                        canUnitReachWithinWeaponRange(context, observation, u, entry, h.position)
                }
            }
            .minByOrNull { h ->
                val hDef = defs[h.typeId]
                val pivotBonus = if (hDef?.builder != null || hDef?.production != null) -180.0 else 0.0
                hypot(h.position.x - squadCenter.x, h.position.y - squadCenter.y) + pivotBonus
            }
        if (bestVisibleUnit != null) return bestVisibleUnit.position

        // 3. Active remembered enemy contacts (buildings first, then recent mobile sightings)
        val bestRemembered = rememberedContacts.values
            .filter { c -> squadSampleUnits.any { u -> resolveReachableCombatTarget(context, observation, u, c.position) != null } }
            .sortedWith(
                compareByDescending<RememberedEnemyContact> { it.isBuilding }
                    .thenBy { hypot(it.position.x - squadCenter.x, it.position.y - squadCenter.y) },
            )
            .firstOrNull()
        if (bestRemembered != null) return bestRemembered.position

        // 4. Uncleared hostile static spawn points
        val openSpawns = unvisitedHostileSpawns(context, squadCenter)
            .filter { sp -> squadSampleUnits.any { u -> resolveReachableCombatTarget(context, observation, u, sp) != null } }
        if (openSpawns.isNotEmpty()) return openSpawns.first()

        // 5. Endgame sector sweep across bounded 5x5 map grid (never surrenders, never reads black-fog entities)
        return selectNextSweepSectorPosition(context, observation, squadSampleUnits.first(), nowStep)
    }

    private fun resolveCohortMopUpFallbackTarget(
        context: AiMatchContext,
        observation: PlayerObservation,
        representative: UnitObservation,
        nowStep: Long,
    ): Position? = selectNextSweepSectorPosition(context, observation, representative, nowStep)

    private fun selectNextSweepSectorPosition(
        context: AiMatchContext,
        observation: PlayerObservation,
        unit: UnitObservation,
        nowStep: Long,
    ): Position? {
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        if (w <= 0 || h <= 0 || tw <= 0 || th <= 0) return null

        val gridN = SECTOR_GRID_DIM
        val totalSectors = gridN * gridN

        // Pass 1: prefer unexplored non-cooldown sectors; Pass 2: any non-cooldown sector; Pass 3: ignore cooldown
        for ((requireUnexplored, ignoreCooldown) in listOf(true to false, false to false, false to true)) {
            for (offset in 0 until totalSectors) {
                val secIdx = (sectorSweepCursor + offset) % totalSectors
                if (!ignoreCooldown && (sectorVisitedUntilStep[secIdx] ?: 0L) > nowStep) continue
                val gx = secIdx % gridN
                val gy = secIdx / gridN
                val col = ((gx * 2 + 1) * w) / (gridN * 2)
                val row = ((gy * 2 + 1) * h) / (gridN * 2)
                if (requireUnexplored && observation.isCellKnown(col, row)) continue

                val rawPos = Position(col * tw + tw * 0.5, row * th + th * 0.5)
                val snapped = resolveReachableCombatTarget(context, observation, unit, rawPos)
                if (snapped != null) {
                    sectorSweepCursor = (secIdx + 1) % totalSectors
                    sectorVisitedUntilStep[secIdx] = nowStep + SECTOR_REVISIT_COOLDOWN_STEPS
                    return snapped
                }
            }
        }
        return null
    }

    private fun selectNextScoutWaypoint(
        context: AiMatchContext,
        observation: PlayerObservation,
        scout: UnitObservation,
        homeAnchor: Position,
        scoutOrdinal: Int,
        nowStep: Long,
    ): Position? {
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight

        // 1. Check mid-ring unexplored directions around home base first (`12..24` tiles)
        val homeCol = AiDomainProfile.worldToCol(homeAnchor.x, tw, w)
        val homeRow = AiDomainProfile.worldToRow(homeAnchor.y, th, h)
        for (ring in listOf(14, 22)) {
            val dirs = listOf(
                1 to 0, 1 to 1, 0 to 1, -1 to 1,
                -1 to 0, -1 to -1, 0 to -1, 1 to -1,
            )
            val startDir = Math.floorMod(scoutOrdinal * 3 + (nowStep / 120L).toInt(), dirs.size)
            for (i in dirs.indices) {
                val (dx, dy) = dirs[(startDir + i) % dirs.size]
                val tc = (homeCol + dx * ring).coerceIn(1, max(1, w - 2))
                val tr = (homeRow + dy * ring).coerceIn(1, max(1, h - 2))
                if (!observation.isCellKnown(tc, tr)) {
                    val candidatePos = Position(tc * tw + tw * 0.5, tr * th + th * 0.5)
                    val reachable = resolveReachableCombatTarget(context, observation, scout, candidatePos)
                    if (reachable != null) return reachable
                }
            }
        }

        // 2. Check uncleared hostile static spawn points (on large >128-tile maps, avoid sending non-air
        //    scouts across the entire map through dense unexplored islands in a single A* plan)
        val hostileSpawns = unvisitedHostileSpawns(context, scout.position)
        val scoutMoveType = context.unitDefinitions[scout.typeId]?.movement?.type ?: MovementType.LAND
        val filteredSpawns = if (max(w, h) > 128 && scoutMoveType != MovementType.AIR) {
            hostileSpawns.filter { sp -> hypot(sp.x - scout.position.x, sp.y - scout.position.y) <= 2_400.0 }
        } else {
            hostileSpawns
        }
        if (filteredSpawns.isNotEmpty()) {
            val pick = filteredSpawns[scoutOrdinal % filteredSpawns.size]
            val reachable = resolveReachableCombatTarget(context, observation, scout, pick)
            if (reachable != null) return reachable
        }

        // 3. Fall back to deterministic sector patrol (crucial for Hardcore `NONE` retention & stale `MEMORY` fog)
        return selectNextSweepSectorPosition(context, observation, scout, nowStep)
    }

    private fun resolveReachableCombatTarget(
        context: AiMatchContext,
        observation: PlayerObservation,
        unit: UnitObservation,
        desiredTarget: Position,
    ): Position? {
        val def = context.unitDefinitions[unit.typeId] ?: return null
        val moveType = def.movement.type
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        if (w <= 0 || h <= 0 || tw <= 0 || th <= 0) return null

        val clampedX = desiredTarget.x.coerceIn(tw * 0.5, w * tw - tw * 0.5)
        val clampedY = desiredTarget.y.coerceIn(th * 0.5, h * th - th * 0.5)
        val clamped = Position(clampedX, clampedY)

        if (moveType == MovementType.AIR || moveType == MovementType.OVER_CLIFF_WATER) {
            return clamped
        }

        val rawUCol = AiDomainProfile.worldToCol(unit.position.x, tw, w)
        val rawURow = AiDomainProfile.worldToRow(unit.position.y, th, h)
        val tCol = AiDomainProfile.worldToCol(clamped.x, tw, w)
        val tRow = AiDomainProfile.worldToRow(clamped.y, th, h)
        val nav = context.navigationTerrain(moveType)
        val (uCol, uRow) = resolvePassableUnitAnchorCell(nav, rawUCol, rawURow, w, h) ?: return null
        val unitRadius = def.radius.coerceIn(6.0, 28.0)

        // For naval units targeting an unexplored black-fog cell behind a known island shoreline, snap to the nearest
        // known coastal water cell so warships close directly onto the island coast instead of stalling on blind fog detours.
        val fogCoastalSnapRequired = moveType == MovementType.WATER &&
            !observation.isCellKnown(tCol, tRow) &&
            !nav.allowsSegment(unit.position, clamped, 0.0)

        if (!fogCoastalSnapRequired && !nav.isBlocked(tCol, tRow) && nav.isConnected(uCol, uRow, tCol, tRow, 1)) {
            return clamped
        }

        // Select the Euclidean-nearest reachable cell within `maxSnapRing` (16 tiles for coastal naval bombardment,
        // 8 tiles for ground/hover). Always prefer already-explored passable cells (`requireKnown = true`) first so
        // snapping off a blocked coastal/inland building never picks unexplored black-fog land on the far side of an island!
        val maxSnapRing = if (moveType == MovementType.WATER) 16 else 8
        val weaponRange = context.unitIntrospections[unit.typeId]?.effectiveMaxAttackRange ?: 180.0

        for (requireKnown in listOf(true, false)) {
            if (!requireKnown && fogCoastalSnapRequired) break
            var bestClearPos: Position? = null
            var bestClearTargetDistSq = Double.POSITIVE_INFINITY
            var bestClearUnitDistSq = Double.POSITIVE_INFINITY
            var bestShorePos: Position? = null
            var bestShoreTargetDistSq = Double.POSITIVE_INFINITY
            var bestShoreUnitDistSq = Double.POSITIVE_INFINITY

            for (dy in -maxSnapRing..maxSnapRing) {
                val nr = tRow + dy
                if (nr !in 0 until h) continue
                for (dx in -maxSnapRing..maxSnapRing) {
                    val nc = tCol + dx
                    if (nc !in 0 until w) continue
                    if (requireKnown && !observation.isCellKnown(nc, nr)) continue
                    if (nav.isBlocked(nc, nr) || !nav.isConnected(uCol, uRow, nc, nr, 1)) continue

                    val cx = nc * tw + tw * 0.5
                    val cy = nr * th + th * 0.5
                    val targetDistSq = (cx - clampedX) * (cx - clampedX) + (cy - clampedY) * (cy - clampedY)
                    val unitDistSq = (cx - unit.position.x) * (cx - unit.position.x) + (cy - unit.position.y) * (cy - unit.position.y)

                    if (targetDistSq < bestShoreTargetDistSq - 1e-6 ||
                        (targetDistSq <= bestShoreTargetDistSq + 1e-6 && unitDistSq < bestShoreUnitDistSq)
                    ) {
                        bestShoreTargetDistSq = targetDistSq
                        bestShoreUnitDistSq = unitDistSq
                        bestShorePos = Position(cx, cy)
                    }

                    if (nav.allowsDiskClearance(nc, nr, unitRadius)) {
                        if (targetDistSq < bestClearTargetDistSq - 1e-6 ||
                            (targetDistSq <= bestClearTargetDistSq + 1e-6 && unitDistSq < bestClearUnitDistSq)
                        ) {
                            bestClearTargetDistSq = targetDistSq
                            bestClearUnitDistSq = unitDistSq
                            bestClearPos = Position(cx, cy)
                        }
                    }
                }
            }

            if (bestClearPos != null) {
                val comfortableReach = max(120.0, weaponRange - 35.0)
                if (bestClearTargetDistSq <= comfortableReach * comfortableReach || bestShorePos == null) {
                    return bestClearPos
                }
            }
            if (bestShorePos != null) return bestShorePos
        }
        return null
    }

    private fun protectAndUnstickFactoryDepartures(
        context: AiMatchContext,
        observation: PlayerObservation,
        ownBuildings: List<UnitObservation>,
        ownMobileCombat: List<UnitObservation>,
        sink: AiCommandSink,
    ): Set<String> {
        if (ownBuildings.isEmpty() || ownMobileCombat.isEmpty()) return emptySet()
        val defs = context.unitDefinitions
        val tw = observation.tileWidth
        val th = observation.tileHeight
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        if (tw <= 0 || th <= 0 || w <= 0 || h <= 0) return emptySet()
        val ownProducers = ownBuildings.filter { defs[it.typeId]?.production != null }
        val navByMoveType = java.util.EnumMap<MovementType, com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain>(MovementType::class.java)
        val protectedIds = HashSet<String>()
        for (u in ownMobileCombat) {
            val moveType = defs[u.typeId]?.movement?.type ?: MovementType.LAND
            if (moveType == MovementType.AIR || moveType == MovementType.NONE) continue
            val uCol = (u.position.x / tw).toInt().coerceIn(0, w - 1)
            val uRow = (u.position.y / th).toInt().coerceIn(0, h - 1)
            val nav = navByMoveType.getOrPut(moveType) { context.navigationTerrain(moveType) }
            val onBlockedCell = nav.isBlocked(uCol, uRow)
            val insideOwnProducer = ownProducers.any { fac ->
                hypot(u.position.x - fac.position.x, u.position.y - fac.position.y) <= 38.0
            }
            if (!onBlockedCell && !insideOwnProducer) {
                factoryExitWaitSinceStep.remove(u.unitId)
                continue
            }
            protectedIds += u.unitId
            squadOrdersByUnitId.remove(u.unitId)
            val firstSeenInside = factoryExitWaitSinceStep.getOrPut(u.unitId) { observation.stepIndex }
            val stuckLongInside = (observation.stepIndex - firstSeenInside) >= 180L
            // Keep engine `production-exit` MOVE untouched for up to 3.0s; if STILL stuck inside after 3.0s
            // (e.g., south y+90 exit blocked by another building), override with a clean SOUTH-biased escape MOVE
            // (matching `BuildingOverlapEscape.separatesFromAxisAlignedRect` for `(factory.x, factory.y + 5.0)`)!
            if (!stuckLongInside && u.tasks.any { it.kind == UnitTaskKind.MOVE }) continue
            val southEscapeCell = run {
                var found: Pair<Int, Int>? = null
                outer@ for (dy in intArrayOf(3, 4, 5, 6, 7, 2)) {
                    val nr = uRow + dy
                    if (nr !in 0 until h) continue
                    for (dx in intArrayOf(0, 1, -1, 2, -2, 3, -3)) {
                        val nc = uCol + dx
                        if (nc in 0 until w && !nav.isBlocked(nc, nr)) {
                            found = nc to nr
                            break@outer
                        }
                    }
                }
                found
            }
            val exitCell = southEscapeCell ?: resolvePassableUnitAnchorCell(nav, uCol, uRow, w, h) ?: continue
            val exitPos = Position(exitCell.first * tw + tw * 0.5, exitCell.second * th + th * 0.5)
            sink.submitGroupMove(listOf(u.unitId), exitPos)
            factoryExitWaitSinceStep[u.unitId] = observation.stepIndex
        }
        return protectedIds
    }

    private fun resolvePassableUnitAnchorCell(
        nav: com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain,
        uCol: Int,
        uRow: Int,
        w: Int,
        h: Int,
    ): Pair<Int, Int>? {
        if (!nav.isBlocked(uCol, uRow)) return uCol to uRow
        var bestCell: Pair<Int, Int>? = null
        var bestDistSq = Int.MAX_VALUE
        for (ring in 1..4) {
            for (dy in -ring..ring) {
                val nr = uRow + dy
                if (nr !in 0 until h) continue
                for (dx in -ring..ring) {
                    val nc = uCol + dx
                    if (nc !in 0 until w) continue
                    val distSq = dx * dx + dy * dy
                    if (distSq >= bestDistSq) continue
                    if (!nav.isBlocked(nc, nr)) {
                        bestDistSq = distSq
                        bestCell = nc to nr
                    }
                }
            }
            if (bestCell != null) return bestCell
        }
        return null
    }

    private fun runSpecialOrdnanceAndSlotStep(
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
                        val aaBonus = if (smoothedAirThreat > 0.25 && opt.canAttackAir) 2.4 else 1.0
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
            val enemyMobileOrTurretNear = visibleHostiles.any { h ->
                val hDef = defs[h.typeId]
                (hDef?.building == null || context.unitIntrospections[h.typeId]?.canAttackUnits == true) &&
                    hypot(h.position.x - u.position.x, h.position.y - u.position.y) <= 320.0
            }
            val coastalLandBuildingNear = visibleHostileBuildings.any { b ->
                hypot(b.position.x - u.position.x, b.position.y - u.position.y) <= 300.0
            }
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
    ): Position? {
        val candidateCenters = ArrayList<Position>()
        for (b in visibleHostileBuildings) candidateCenters += b.position
        for (c in rememberedContacts.values) {
            if (c.isBuilding) candidateCenters += c.position
        }
        if (candidateCenters.isEmpty()) {
            for (h in visibleHostiles) candidateCenters += h.position
        }
        if (candidateCenters.isEmpty()) return null

        var bestPos: Position? = null
        var bestValue = 0.0

        for (center in candidateCenters) {
            val distFromSilo = hypot(center.x - siloPosition.x, center.y - siloPosition.y)
            if (distFromSilo < minRange || distFromSilo > maxRange) continue

            val hitsFriendly = ownAlive.any { u ->
                hypot(u.position.x - center.x, u.position.y - center.y) <= NUKE_FRIENDLY_SAFE_RADIUS_WORLD
            } || visibleAlliedUnits.any { u ->
                hypot(u.position.x - center.x, u.position.y - center.y) <= NUKE_FRIENDLY_SAFE_RADIUS_WORLD
            }
            if (hitsFriendly) continue

            var clusterValue = 0.0
            for (h in visibleHostiles) {
                if (hypot(h.position.x - center.x, h.position.y - center.y) <= 220.0) {
                    val cost = (context.unitIntrospections[h.typeId]?.cost ?: 400L).toDouble()
                    val bldMult = if (context.unitDefinitions[h.typeId]?.building != null) 1.5 else 1.0
                    clusterValue += cost * bldMult
                }
            }
            if (clusterValue == 0.0) {
                // Remembered building cluster under memory fog
                for (c in rememberedContacts.values) {
                    if (c.isBuilding && hypot(c.position.x - center.x, c.position.y - center.y) <= 220.0) {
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

    private fun runHardUnitRetreatStep(
        context: AiMatchContext,
        observation: PlayerObservation,
        ownMobileCombat: List<UnitObservation>,
        ownRepairBays: List<UnitObservation>,
        ownMobileBuilders: List<UnitObservation>,
        visibleHostileBuildings: List<UnitObservation>,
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
            val pressingEnemyBase = visibleHostileBuildings.any { b ->
                hypot(b.position.x - u.position.x, b.position.y - u.position.y) <= 460.0
            } || rememberedContacts.values.any { c ->
                c.isBuilding && hypot(c.position.x - u.position.x, c.position.y - u.position.y) <= 420.0
            }
            if (pressingEnemyBase && retreatingUnitsSinceStep[u.unitId] == null) {
                continue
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
                .filter { hypot(it.position.x - u.position.x, it.position.y - u.position.y) <= 420.0 }
                .minByOrNull { hypot(it.position.x - u.position.x, it.position.y - u.position.y) }
                ?.position
                ?: if (uMoveType != MovementType.WATER) {
                    unitRepairBuilders
                        .filter { b ->
                            b.tasks.isEmpty() &&
                                hypot(b.position.x - u.position.x, b.position.y - u.position.y) <= 280.0
                        }
                        .minByOrNull { hypot(it.position.x - u.position.x, it.position.y - u.position.y) }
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
            val reachablePark = resolveReachableCombatTarget(context, observation, u, parkRaw) ?: continue
            // Only retreat if the snapped park cell actually lies inside the 230px repair aura (prevents ships parking outside an inland repair bay)
            if (hypot(reachablePark.x - bayAnchor.x, reachablePark.y - bayAnchor.y) > 205.0) {
                retreatingUnitsSinceStep.remove(u.unitId)
                lastRetreatMoveStep.remove(u.unitId)
                continue
            }

            retreatingUnitsSinceStep.putIfAbsent(u.unitId, nowStep)
            activeRetreating += u.unitId

            val distToBay = hypot(u.position.x - bayAnchor.x, u.position.y - bayAnchor.y)
            val lastMove = lastRetreatMoveStep[u.unitId] ?: -10_000L
            if (distToBay > 165.0 && (nowStep - lastMove >= 75L || u.tasks.isEmpty())) {
                sink.submitGroupMove(listOf(u.unitId), reachablePark)
                lastRetreatMoveStep[u.unitId] = nowStep
            }
        }
        return activeRetreating
    }

    private fun runActiveBuilderMaintenanceAndOutpostDefense(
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
        visibleHostiles: List<UnitObservation>,
        homeAnchor: Position,
        sink: AiCommandSink,
    ) {
        if (ownMobileBuilders.isEmpty()) return
        val defs = context.unitDefinitions
        val visibleArmedHostiles = visibleHostiles.filter { h ->
            context.unitIntrospections[h.typeId]?.canAttackUnits == true
        }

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
                visibleArmedHostiles.none { h -> hypot(h.position.x - b.position.x, h.position.y - b.position.y) <= 340.0 }
        }.sortedBy { (it.health ?: 0.0) / (it.maxHealth ?: 1.0) }

        for (dmgBld in damagedBuildings) {
            if (idleBuilders.isEmpty()) break
            val bldDef = defs[dmgBld.typeId] ?: continue
            if (bldDef.attachmentModule != null || bldDef.isDeployableBuildingForm) continue
            val worker = idleBuilders
                .filter { w -> canWorkerRepairTarget(defs[w.typeId], bldDef, isTargetBuilding = true) }
                .filter { w -> resolveReachableCombatTarget(context, observation, w, dmgBld.position) != null }
                .minByOrNull { w -> hypot(w.position.x - dmgBld.position.x, w.position.y - dmgBld.position.y) }
                ?: continue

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
                            hypot(w.position.x - dmgUnit.position.x, w.position.y - dmgUnit.position.y) <= 420.0
                    }
                    .minByOrNull { w -> hypot(w.position.x - dmgUnit.position.x, w.position.y - dmgUnit.position.y) }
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
            val extractorIds = roster.extractors.mapTo(HashSet()) { it.unitId }
            val defenseIds = (roster.groundTurrets + roster.antiAirTurrets + roster.pointDefenseBuildings).mapTo(HashSet()) { it.unitId }
            val ownDefenses = ownBuildings.filter { it.typeId in defenseIds }
            val unguardedOutpost = ownBuildings.firstOrNull { b ->
                b.typeId in extractorIds &&
                    b.constructionProgress >= 1f &&
                    hypot(b.position.x - homeAnchor.x, b.position.y - homeAnchor.y) >= 340.0 &&
                    visibleArmedHostiles.none { h -> hypot(h.position.x - b.position.x, h.position.y - b.position.y) <= 420.0 } &&
                    ownDefenses.none { d -> hypot(d.position.x - b.position.x, d.position.y - b.position.y) <= 240.0 }
            }
            val turretEntry = if (smoothedAirThreat > 0.30) {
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
                        threatDirectionTarget = latestHints.primaryFrontTarget,
                        constructorUnitIds = capable.mapTo(HashSet()) { it.unitId },
                    )
                    val worker = if (placement != null) {
                        capable.minByOrNull { hypot(it.position.x - placement.position.x, it.position.y - placement.position.y) }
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

    private fun unvisitedHostileSpawns(context: AiMatchContext, referencePos: Position): List<Position> {
        val out = ArrayList<Position>()
        for ((pid, pts) in context.initialSpawnPointsByPlayer) {
            if (!context.isHostile(pid)) continue
            for (sp in pts) {
                if (!clearedSpawnCooldownUntil.containsKey(contactBucketKey(sp))) {
                    out += sp
                }
            }
        }
        out.sortBy { hypot(it.x - referencePos.x, it.y - referencePos.y) }
        return out
    }

    private fun sampleMapHasUnexploredCells(observation: PlayerObservation): Boolean {
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val gridN = SECTOR_GRID_DIM
        for (gy in 0 until gridN) {
            val r = ((gy * 2 + 1) * h) / (gridN * 2)
            for (gx in 0 until gridN) {
                val c = ((gx * 2 + 1) * w) / (gridN * 2)
                if (!observation.isCellKnown(c, r)) return true
            }
        }
        return false
    }

    private fun resolveHomeAnchor(
        context: AiMatchContext,
        roster: AiRosterIndex,
        ownBuildings: List<UnitObservation>,
        ownMobileCombat: List<UnitObservation>,
        ownMobileBuilders: List<UnitObservation>,
    ): Position {
        val commandBaseIds = roster.commandBases.mapTo(HashSet()) { it.unitId }
        return ownBuildings.firstOrNull { it.typeId in commandBaseIds }?.position
            ?: ownBuildings.firstOrNull { roster.factoryEntry(it.typeId) != null }?.position
            ?: context.initialSpawnPointsByPlayer[context.playerId]?.firstOrNull()
            ?: ownBuildings.firstOrNull()?.position
            ?: ownMobileCombat.firstOrNull()?.position
            ?: ownMobileBuilders.firstOrNull()?.position
            ?: Position(0.0, 0.0)
    }

    private fun averagePosition(units: List<UnitObservation>): Position? {
        if (units.isEmpty()) return null
        var sx = 0.0
        var sy = 0.0
        for (u in units) {
            sx += u.position.x
            sy += u.position.y
        }
        return Position(sx / units.size, sy / units.size)
    }

    private fun isUnitFlying(u: UnitObservation, def: UnitDefinition?): Boolean =
        def?.movement?.type == MovementType.AIR ||
            (u.flightPose != null && u.flightPose.fall == null && u.height > 2.0) ||
            (u.amphibiousJet != null && u.amphibiousJet.movementType == MovementType.AIR)

    private fun isUnitSubmerged(u: UnitObservation): Boolean =
        u.submarine?.underwater == true || u.amphibiousJet?.underwater == true

    private fun canUnitEngageTarget(
        context: AiMatchContext,
        entry: AiCombatUnitEntry,
        unit: UnitObservation,
        target: UnitObservation,
        targetDef: UnitDefinition?,
    ): Boolean {
        val flying = isUnitFlying(target, targetDef)
        val submerged = isUnitSubmerged(target)
        val baseCan = when {
            flying -> entry.canAttackAir
            submerged -> entry.canAttackUnderwater
            else -> entry.canAttackLand
        }
        if (baseCan) return true
        if (!entry.hasAttachmentSlots) return false
        val slots = unit.attachmentOverview?.slots ?: return false
        return slots.any { slot ->
            if (slot.progress < 1f) return@any false
            val sIntro = context.unitIntrospections[slot.typeId] ?: return@any false
            when {
                flying -> sIntro.canAttackFlyingUnits
                submerged -> sIntro.canAttackUnderwaterUnits
                else -> sIntro.canAttackLandUnits
            }
        }
    }

    private fun canUnitReachWithinWeaponRange(
        context: AiMatchContext,
        observation: PlayerObservation,
        unit: UnitObservation,
        entry: AiCombatUnitEntry?,
        targetPos: Position,
    ): Boolean {
        val snapped = resolveReachableCombatTarget(context, observation, unit, targetPos) ?: return false
        val uDef = context.unitDefinitions[unit.typeId]
        if (uDef?.movement?.type == MovementType.WATER) {
            val w = observation.mapWidthTiles
            val h = observation.mapHeightTiles
            val tw = observation.tileWidth
            val th = observation.tileHeight
            val tc = AiDomainProfile.worldToCol(targetPos.x, tw, w)
            val tr = AiDomainProfile.worldToRow(targetPos.y, th, h)
            if (observation.isCellKnown(tc, tr)) {
                val maxReach = max(165.0, (entry?.introspection?.effectiveMaxAttackRange ?: 200.0) + 25.0)
                if (hypot(snapped.x - targetPos.x, snapped.y - targetPos.y) > maxReach) {
                    return false
                }
            }
        }
        return true
    }

    private fun contactBucketKey(pos: Position): Long {
        val bx = kotlin.math.floor(pos.x / CONTACT_BUCKET_WORLD).toLong()
        val by = kotlin.math.floor(pos.y / CONTACT_BUCKET_WORLD).toLong()
        return (bx shl 32) or (by and 0xFFFF_FFFFL)
    }

    companion object {
        private const val CONTACT_BUCKET_WORLD: Double = 160.0
        private const val MAX_REMEMBERED_CONTACTS: Int = 24
        private const val MOBILE_CONTACT_EXPIRY_STEPS: Long = 1_200L
        private const val BUILDING_CONTACT_EXPIRY_STEPS: Long = 24_000L
        private const val CLEARED_SPAWN_COOLDOWN_STEPS: Long = 7_200L
        private const val DEFENSE_ALERT_RADIUS_WORLD: Double = 420.0
        private const val DEFENSE_RECALL_MAX_DISTANCE_WORLD: Double = 680.0
        private const val DEFENSE_REISSUE_COOLDOWN_STEPS: Long = 90L
        private const val SCOUT_WAYPOINT_TIMEOUT_STEPS: Long = 540L
        private const val SQUAD_LONG_MARCH_TIMEOUT_STEPS: Long = 960L
        private const val STAGING_MOPUP_FORCE_STEPS: Long = 720L
        private const val LONG_IDLE_REINFORCEMENT_STEPS: Long = 1_800L
        private const val STAGING_HARD_MAX_WAIT_STEPS: Long = 1_500L
        private const val SECTOR_GRID_DIM: Int = 5
        private const val SECTOR_REVISIT_COOLDOWN_STEPS: Long = 900L
        private const val NUKE_MIN_SAFE_RANGE_WORLD: Double = 300.0
        private const val NUKE_FRIENDLY_SAFE_RADIUS_WORLD: Double = 280.0
        private const val NUKE_MIN_CLUSTER_VALUE: Double = 1_400.0
        private const val NUKE_LAUNCH_COOLDOWN_STEPS: Long = 300L
        private const val HARD_RETREAT_MIN_UNIT_COST: Long = 750L
        private const val HARD_RETREAT_TRIGGER_RATIO: Double = 0.42
        private const val HARD_RETREAT_RECOVERED_RATIO: Double = 0.88
        private const val HARD_RETREAT_TIMEOUT_STEPS: Long = 900L
    }
}
