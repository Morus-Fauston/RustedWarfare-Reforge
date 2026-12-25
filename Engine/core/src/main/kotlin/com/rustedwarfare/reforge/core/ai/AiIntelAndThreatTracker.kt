package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import java.util.Collections
import kotlin.math.max

/**
 * Read-only snapshot of remembered hostile intel and smoothed threat weights exposed by
 * [AiIntelAndThreatTracker] (`ENG-P024-002`).
 */
internal data class AiTacticalIntelSnapshot(
    val hints: AiTacticalProductionHints,
    val smoothedAirThreat: Double,
    val smoothedSubThreat: Double,
    val rememberedContacts: Collection<RememberedEnemyContact>,
)

/**
 * Deep module owning remembered enemy contacts, hostile spawn clearance tracking, deterministic
 * adaptive sector sweep cursors, and smoothed AA/anti-sub production threat hints.
 */
internal class AiIntelAndThreatTracker(
    private val reachability: AiReachabilityAndGeometry,
    private val adaptive: Boolean = true,
) {
    internal val rememberedContacts = LinkedHashMap<Long, RememberedEnemyContact>()
    internal val clearedSpawnCooldownUntil = LinkedHashMap<Long, Long>()
    internal var sectorMap: TacticalSectorMap? = null
    val sectors get() = checkNotNull(sectorMap)
    internal val sectorVisitedUntilStep = LinkedHashMap<Int, Long>()
    internal var sectorSweepCursor: Int = 0
    internal var fogCursor = 0
    internal var smoothedAirThreat: Double = 0.0
    internal var smoothedSubThreat: Double = 0.0
    internal var latestHints: AiTacticalProductionHints = AiTacticalProductionHints.NONE

    fun onMatchStart(context: AiMatchContext) {
        reset()
        if (adaptive) sectorMap = TacticalSectorMap(context)
        sectorSweepCursor = Math.floorMod(context.playerId.hashCode(), if (adaptive) sectors.size else SECTOR_GRID_DIM * SECTOR_GRID_DIM)
    }

    fun reset() {
        latestHints = AiTacticalProductionHints.NONE
        smoothedAirThreat = 0.0
        smoothedSubThreat = 0.0
        rememberedContacts.clear()
        clearedSpawnCooldownUntil.clear()
        sectorMap = null
        sectorVisitedUntilStep.clear()
        fogCursor = 0
        sectorSweepCursor = 0
    }

    fun currentProductionHints(): AiTacticalProductionHints = latestHints

    fun snapshot(): AiTacticalIntelSnapshot = AiTacticalIntelSnapshot(
        hints = latestHints,
        smoothedAirThreat = smoothedAirThreat,
        smoothedSubThreat = smoothedSubThreat,
        rememberedContacts = Collections.unmodifiableCollection(rememberedContacts.values),
    )

    fun pruneExpiredCooldowns(nowStep: Long) {
        val spawnIter = clearedSpawnCooldownUntil.entries.iterator()
        while (spawnIter.hasNext()) {
            if (spawnIter.next().value <= nowStep) spawnIter.remove()
        }
        val secIter = sectorVisitedUntilStep.entries.iterator()
        while (secIter.hasNext()) {
            if (secIter.next().value <= nowStep) secIter.remove()
        }
    }

    fun updateRememberedContactsAndThreatHints(
        context: AiMatchContext,
        observation: PlayerObservation,
        profile: BasicAiProfile,
        ownAlive: List<UnitObservation>,
        visibleHostiles: List<UnitObservation>,
        visibleHostileBuildings: List<UnitObservation>,
        ownAliveGrid: AiCoarseUnitGrid,
        hostileGrid: AiCoarseUnitGrid,
        hostileBuildingGrid: AiCoarseUnitGrid,
        maxOwnAliveSightTiles: Int,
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
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(h.ownerPlayerId)) continue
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

            val bKey = reachability.contactBucketKey(h.position)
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
                    ownerPlayerId = h.ownerPlayerId,
                )
            } else {
                if (isBld || !existing.isBuilding) {
                    existing.position = h.position
                    existing.ownerPlayerId = h.ownerPlayerId
                }
                existing.isBuilding = existing.isBuilding || isBld
                existing.estimatedValue = max(existing.estimatedValue, newBucketSum)
                existing.lastSeenStep = nowStep
            }
        }

        // Evict contacts belonging to eliminated seats, stale mobile contacts, or spots cleared under friendly sight
        val contactIter = rememberedContacts.entries.iterator()
        while (contactIter.hasNext()) {
            val (_, contact) = contactIter.next()
            val ownerId = contact.ownerPlayerId
            if (ownerId != null && !AiActiveHostileAnchors.isActiveHostilePlayer(context, observation, ownerId)) {
                contactIter.remove()
                continue
            }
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
                val tilePx = max(observation.tileWidth, observation.tileHeight).toDouble()
                val maxSightTiles = max(12, maxOwnAliveSightTiles).toDouble()
                if (contact.isBuilding) {
                    // Building contacts never walk away: only evict when a friendly unit clearly has line-of-sight over
                    // the exact building spot AND no hostile building remains within the bucket radius!
                    val clearlyInspected = ownAliveGrid.anyWithinRadius(contact.position.x, contact.position.y, max(110.0, tilePx * maxSightTiles * 0.58)) { u ->
                        val fullSightPx = (defs[u.typeId]?.fogOfWarSightRange ?: 12) * tilePx
                        val r = max(110.0, fullSightPx * 0.58)
                        aiDistSq(u.position, contact.position) <= r * r
                    }
                    val buildingStillNear = hostileBuildingGrid.hasAnyWithinRadius(contact.position.x, contact.position.y, 220.0)
                    if (clearlyInspected && !buildingStillNear) {
                        contactIter.remove()
                    }
                } else {
                    val friendlyOnSpot = ownAliveGrid.anyWithinRadius(contact.position.x, contact.position.y, max(140.0, tilePx * maxSightTiles * 0.70)) { u ->
                        val sightPx = ((defs[u.typeId]?.fogOfWarSightRange ?: 12) * tilePx) * 0.70
                        val r = max(140.0, sightPx)
                        aiDistSq(u.position, contact.position) <= r * r
                    }
                    val hostileStillNear = hostileGrid.hasAnyWithinRadius(contact.position.x, contact.position.y, 240.0)
                    if (friendlyOnSpot && !hostileStillNear) {
                        contactIter.remove()
                    }
                }
            }
        }

        // Mark active hostile static spawn points as temporarily cleared when friendly units inspect them and find no enemies
        for ((pid, pts) in context.initialSpawnPointsByPlayer) {
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(pid) ||
                !AiActiveHostileAnchors.isActiveHostilePlayer(context, observation, pid)
            ) continue
            for (sp in pts) {
                val spKey = reachability.contactBucketKey(sp)
                val friendlyInspecting = ownAliveGrid.hasAnyWithinRadius(sp.x, sp.y, 170.0)
                val hostileNearSpawn = hostileGrid.hasAnyWithinRadius(sp.x, sp.y, 240.0)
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
            .filterNot { com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(it.ownerPlayerId) }
            .minByOrNull { aiDistSq(it.position, homeAnchor) }?.position
            ?: rememberedContacts.values.filter {
                it.isBuilding && it.ownerPlayerId?.let(com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats::isPassive) != true
            }
                .minByOrNull { aiDistSq(it.position, homeAnchor) }?.position
            ?: visibleHostiles
                .filterNot { com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(it.ownerPlayerId) }
                .minByOrNull { aiDistSq(it.position, homeAnchor) }?.position
            ?: unvisitedHostileSpawns(context, observation, homeAnchor).firstOrNull()

        val activeRememberedBuildings = rememberedContacts.values
            .filter { it.isBuilding }
            .map { it.position to it.ownerPlayerId }

        latestHints = AiTacticalProductionHints(
            enemyAirThreatWeight = smoothedAirThreat,
            enemySubThreatWeight = smoothedSubThreat,
            preferredCounterDomain = preferredCounter,
            primaryFrontTarget = primaryFront,
            rememberedHostileBuildingAnchors = activeRememberedBuildings,
        )
    }

    private fun isPlayableCell(observation: PlayerObservation, col: Int, row: Int): Boolean {
        val pz = observation.playableZone ?: return true
        return pz.isFullOpen || pz.isPlayableCell(col, row)
    }

    fun selectNextSweepSectorPosition(
        context: AiMatchContext,
        observation: PlayerObservation,
        unit: UnitObservation,
        nowStep: Long,
    ): Position? {
        if (!adaptive) return classicSweep(context, observation, unit, nowStep)
        val map = sectors
        val known = ArrayList<Int>()
        val start = sectorSweepCursor
        fun trySector(i: Int): Position? {
            if (!map.takeQuery()) return null
            sectorSweepCursor = (i + 1) % map.size
            val target = reachability.resolveReachableCombatTarget(context, observation, unit, map.center(i))
            if (target != null) sectorVisitedUntilStep[i] = nowStep + SECTOR_REVISIT_COOLDOWN_STEPS
            return target
        }
        for (offset in 0 until minOf(map.size, 32)) {
            if (!map.takeCandidate()) break
            val i = (start + offset) % map.size
            sectorSweepCursor = (i + 1) % map.size
            if ((sectorVisitedUntilStep[i] ?: 0L) > nowStep) continue
            val point = map.center(i)
            val col = (point.x / observation.tileWidth).toInt()
            val row = (point.y / observation.tileHeight).toInt()
            if (!isPlayableCell(observation, col, row)) continue
            if (observation.isCellKnown(col, row)) {
                known.add(i)
            } else {
                trySector(i)?.let { return it }
            }
        }
        known.sortByDescending { map.staleness(it) }
        for (i in known) trySector(i)?.let { return it }
        if (sectorSweepCursor == start) sectorSweepCursor = (start + 1) % map.size
        return null
    }

    private fun classicSweep(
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
                if (!isPlayableCell(observation, col, row)) continue
                if (requireUnexplored && observation.isCellKnown(col, row)) continue

                val rawPos = Position(col * tw + tw * 0.5, row * th + th * 0.5)
                val snapped = reachability.resolveReachableCombatTarget(context, observation, unit, rawPos)
                if (snapped != null) {
                    sectorSweepCursor = (secIdx + 1) % totalSectors
                    sectorVisitedUntilStep[secIdx] = nowStep + SECTOR_REVISIT_COOLDOWN_STEPS
                    return snapped
                }
            }
        }
        return null
    }

    fun selectNextScoutWaypoint(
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
                if (isPlayableCell(observation, tc, tr) && !observation.isCellKnown(tc, tr) && (!adaptive || sectors.takeQuery())) {
                    val candidatePos = Position(tc * tw + tw * 0.5, tr * th + th * 0.5)
                    val reachable = reachability.resolveReachableCombatTarget(context, observation, scout, candidatePos)
                    if (reachable != null) return reachable
                }
            }
        }

        // 2. Check uncleared active hostile static spawn points (on large >128-tile maps, avoid sending non-air
        //    scouts across the entire map through dense unexplored islands in a single A* plan)
        val hostileSpawns = unvisitedHostileSpawns(context, observation, scout.position)
        val scoutMoveType = context.unitDefinitions[scout.typeId]?.movement?.type ?: MovementType.LAND
        val filteredSpawns = if (max(w, h) > 128 && scoutMoveType != MovementType.AIR) {
            hostileSpawns.filter { sp -> aiDistSq(sp, scout.position) <= 2_400.0 * 2_400.0 }
        } else {
            hostileSpawns
        }
        if (filteredSpawns.isNotEmpty() && (!adaptive || sectors.takeQuery())) {
            val pick = filteredSpawns[scoutOrdinal % filteredSpawns.size]
            val reachable = reachability.resolveReachableCombatTarget(context, observation, scout, pick)
            if (reachable != null) return reachable
        }

        // 3. Fall back to deterministic sector patrol (crucial for Hardcore `NONE` retention & stale `MEMORY` fog)
        return selectNextSweepSectorPosition(context, observation, scout, nowStep)
    }

    fun unvisitedHostileSpawns(
        context: AiMatchContext,
        observation: PlayerObservation?,
        referencePos: Position,
    ): List<Position> {
        val out = ArrayList<Position>()
        val pz = observation?.playableZone?.takeIf { !it.isFullOpen }
        val tw = observation?.tileWidth ?: 0
        val th = observation?.tileHeight ?: 0
        val w = observation?.mapWidthTiles ?: 0
        val h = observation?.mapHeightTiles ?: 0
        for ((pid, pts) in context.initialSpawnPointsByPlayer) {
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(pid) ||
                !AiActiveHostileAnchors.isActiveHostilePlayer(context, observation, pid)
            ) continue
            for (sp in pts) {
                if (pz != null && tw > 0 && th > 0 && w > 0 && h > 0) {
                    val sc = AiDomainProfile.worldToCol(sp.x, tw, w)
                    val sr = AiDomainProfile.worldToRow(sp.y, th, h)
                    if (!pz.isPlayableCell(sc, sr)) continue
                }
                if (!clearedSpawnCooldownUntil.containsKey(reachability.contactBucketKey(sp))) {
                    out += sp
                }
            }
        }
        out.sortBy { aiDistSq(it, referencePos) }
        return out
    }

    private fun classicSample(observation: PlayerObservation): Boolean {
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val gridN = SECTOR_GRID_DIM
        for (gy in 0 until gridN) {
            val r = ((gy * 2 + 1) * h) / (gridN * 2)
            for (gx in 0 until gridN) {
                val c = ((gx * 2 + 1) * w) / (gridN * 2)
                if (isPlayableCell(observation, c, r) && !observation.isCellKnown(c, r)) return true
            }
        }
        return false
    }

    fun sampleMapHasUnexploredCells(observation: PlayerObservation): Boolean {
        if (!adaptive) return classicSample(observation)
        val map = sectors
        repeat(minOf(map.size, 32)) {
            if (!map.takeCandidate()) return false
            val point = map.center(fogCursor)
            fogCursor = (fogCursor + 1) % map.size
            val col = (point.x / observation.tileWidth).toInt()
            val row = (point.y / observation.tileHeight).toInt()
            if (isPlayableCell(observation, col, row) && !observation.isCellKnown(col, row)) return true
        }
        return false
    }

    companion object {
        private const val MAX_REMEMBERED_CONTACTS: Int = 24
        private const val MOBILE_CONTACT_EXPIRY_STEPS: Long = 1_200L
        private const val BUILDING_CONTACT_EXPIRY_STEPS: Long = 24_000L
        private const val CLEARED_SPAWN_COOLDOWN_STEPS: Long = 7_200L
        private const val SECTOR_GRID_DIM = 5
        private const val SECTOR_REVISIT_COOLDOWN_STEPS: Long = 900L
    }
}
