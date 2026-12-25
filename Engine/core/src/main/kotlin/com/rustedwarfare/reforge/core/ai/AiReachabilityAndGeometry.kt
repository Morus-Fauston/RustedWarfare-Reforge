package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.max

/**
 * Shared reachability snapping, factory-departure unsticking, combat engagement checks, and
 * single-source home-anchor resolution used by both economy and tactical AI modules
 * (`ENG-P024-002` / `ADR-020`).
 */
internal class AiReachabilityAndGeometry {
    private data class UnreachableCacheKey(
        val moveType: MovementType,
        val componentId: Int,
        val targetCol: Int,
        val targetRow: Int,
        val fogCoastal: Boolean,
    )

    private data class SnapPositiveCacheKey(
        val moveType: MovementType,
        val componentId: Int,
        val targetXBits: Long,
        val targetYBits: Long,
        val fogCoastal: Boolean,
        val unitRadiusBits: Long,
    )

    private class SnapCandidatePoint(
        val position: Position,
        val targetDistSq: Double,
    )

    private class SnapPositiveCacheEntry(
        val shoreCandidates: List<SnapCandidatePoint>,
        val clearCandidates: List<SnapCandidatePoint>,
    )

    internal val factoryExitWaitSinceStep = LinkedHashMap<String, Long>()
    private var cacheStepIndex: Long = Long.MIN_VALUE
    private val stepNavCache = java.util.EnumMap<MovementType, com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain>(MovementType::class.java)
    private val stepUnitCompCache = HashMap<String, Int>(64)
    private val stepUnreachableCache = HashSet<UnreachableCacheKey>(128)
    private val stepSnapPositiveCache = HashMap<SnapPositiveCacheKey, SnapPositiveCacheEntry>(64)
    internal var lastStepSnapRingScans: Int = 0
        private set
    internal var lastStepSnapCacheHits: Int = 0
        private set

    fun beginStep(stepIndex: Long) {
        cacheStepIndex = stepIndex
        stepNavCache.clear()
        stepUnitCompCache.clear()
        stepUnreachableCache.clear()
        stepSnapPositiveCache.clear()
        lastStepSnapRingScans = 0
        lastStepSnapCacheHits = 0
    }

    private fun ensureStepCache(stepIndex: Long) {
        if (cacheStepIndex != stepIndex) {
            beginStep(stepIndex)
        }
    }

    fun reset() {
        factoryExitWaitSinceStep.clear()
        cacheStepIndex = Long.MIN_VALUE
        stepNavCache.clear()
        stepUnitCompCache.clear()
        stepUnreachableCache.clear()
        stepSnapPositiveCache.clear()
        lastStepSnapRingScans = 0
        lastStepSnapCacheHits = 0
    }

    fun resolveUnitComponentId(
        context: AiMatchContext,
        observation: PlayerObservation,
        unit: UnitObservation,
    ): Int {
        ensureStepCache(observation.stepIndex)
        stepUnitCompCache[unit.unitId]?.let { return it }
        val def = context.unitDefinitions[unit.typeId]
        val moveType = def?.movement?.type ?: return 0
        if (moveType == MovementType.AIR || moveType == MovementType.OVER_CLIFF_WATER) {
            stepUnitCompCache[unit.unitId] = AIR_COMPONENT_ID
            return AIR_COMPONENT_ID
        }
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        if (w <= 0 || h <= 0 || tw <= 0 || th <= 0) return 0
        val nav = stepNavCache.getOrPut(moveType) { context.navigationTerrain(moveType) }
        val rawUCol = AiDomainProfile.worldToCol(unit.position.x, tw, w)
        val rawURow = AiDomainProfile.worldToRow(unit.position.y, th, h)
        val anchor = resolvePassableUnitAnchorCell(nav, rawUCol, rawURow, w, h)
        val compId = if (anchor != null) nav.componentId(anchor.first, anchor.second, 1) else 0
        stepUnitCompCache[unit.unitId] = compId
        return compId
    }

    fun pruneDeadUnits(ownAliveIds: Set<String>) {
        factoryExitWaitSinceStep.keys.retainAll(ownAliveIds)
    }

    fun resolveHomeAnchor(
        context: AiMatchContext,
        roster: AiRosterIndex,
        partition: AiStepUnitPartition,
    ): Position =
        partition.ownCompletedCommandBases.firstOrNull()?.position
            ?: partition.ownBuildings.firstOrNull { it.typeId in roster.commandBaseTypeIds }?.position
            ?: partition.ownAllFactories.firstOrNull()?.position
            ?: partition.ownBuildings.firstOrNull { roster.factoryEntry(it.typeId) != null }?.position
            ?: context.initialSpawnPointsByPlayer[context.playerId]?.firstOrNull()
            ?: partition.ownExtractors.firstOrNull()?.position
            ?: partition.ownBuildings.firstOrNull()?.position
            ?: partition.ownMobileCombat.firstOrNull()?.position
            ?: partition.ownBuilders.firstOrNull()?.position
            ?: Position(0.0, 0.0)

    fun resolveReachableCombatTarget(
        context: AiMatchContext,
        observation: PlayerObservation,
        unit: UnitObservation,
        desiredTarget: Position,
    ): Position? {
        ensureStepCache(observation.stepIndex)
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
        val pz = observation.playableZone?.takeIf { !it.isFullOpen }
        val tCol = AiDomainProfile.worldToCol(clamped.x, tw, w)
        val tRow = AiDomainProfile.worldToRow(clamped.y, th, h)

        if (moveType == MovementType.AIR || moveType == MovementType.OVER_CLIFF_WATER) {
            if (pz != null && !pz.isPlayableCell(tCol, tRow)) return null
            return clamped
        }

        val compId = resolveUnitComponentId(context, observation, unit)
        if (compId <= 0) return null
        val nav = stepNavCache.getOrPut(moveType) { context.navigationTerrain(moveType) }
        val unitRadius = def.radius.coerceIn(6.0, 28.0)

        // For naval units targeting an unexplored black-fog cell behind a known island shoreline, snap to the nearest
        // known coastal water cell so warships close directly onto the island coast instead of stalling on blind fog detours.
        val fogCoastalSnapRequired = moveType == MovementType.WATER &&
            !observation.isCellKnown(tCol, tRow) &&
            !nav.allowsSegment(unit.position, clamped, 0.0)

        if (!fogCoastalSnapRequired && (pz == null || pz.isPlayableCell(tCol, tRow)) &&
            !nav.isBlocked(tCol, tRow) && nav.componentId(tCol, tRow, 1) == compId
        ) {
            return clamped
        }

        val negKey = UnreachableCacheKey(moveType, compId, tCol, tRow, fogCoastalSnapRequired)
        if (negKey in stepUnreachableCache) return null

        val weaponRange = context.unitIntrospections[unit.typeId]?.effectiveMaxAttackRange ?: 180.0
        val comfortableReachSq = max(120.0, weaponRange - 35.0).let { it * it }

        fun selectFromCandidates(
            entry: SnapPositiveCacheEntry,
            unitPos: Position,
            reachSq: Double,
        ): Position? {
            var bestClearPos: Position? = null
            var bestClearTargetDistSq = Double.POSITIVE_INFINITY
            var bestClearUnitDistSq = Double.POSITIVE_INFINITY
            for (i in 0 until entry.clearCandidates.size) {
                val c = entry.clearCandidates[i]
                val uDistSq = (c.position.x - unitPos.x) * (c.position.x - unitPos.x) +
                    (c.position.y - unitPos.y) * (c.position.y - unitPos.y)
                if (c.targetDistSq < bestClearTargetDistSq - 1e-6 ||
                    (c.targetDistSq <= bestClearTargetDistSq + 1e-6 && uDistSq < bestClearUnitDistSq)
                ) {
                    bestClearTargetDistSq = c.targetDistSq
                    bestClearUnitDistSq = uDistSq
                    bestClearPos = c.position
                }
            }
            var bestShorePos: Position? = null
            var bestShoreTargetDistSq = Double.POSITIVE_INFINITY
            var bestShoreUnitDistSq = Double.POSITIVE_INFINITY
            for (i in 0 until entry.shoreCandidates.size) {
                val c = entry.shoreCandidates[i]
                val uDistSq = (c.position.x - unitPos.x) * (c.position.x - unitPos.x) +
                    (c.position.y - unitPos.y) * (c.position.y - unitPos.y)
                if (c.targetDistSq < bestShoreTargetDistSq - 1e-6 ||
                    (c.targetDistSq <= bestShoreTargetDistSq + 1e-6 && uDistSq < bestShoreUnitDistSq)
                ) {
                    bestShoreTargetDistSq = c.targetDistSq
                    bestShoreUnitDistSq = uDistSq
                    bestShorePos = c.position
                }
            }
            if (bestClearPos != null && (bestClearTargetDistSq <= reachSq || bestShorePos == null)) {
                return bestClearPos
            }
            return bestShorePos
        }

        val posKey = SnapPositiveCacheKey(
            moveType = moveType,
            componentId = compId,
            targetXBits = clampedX.toRawBits(),
            targetYBits = clampedY.toRawBits(),
            fogCoastal = fogCoastalSnapRequired,
            unitRadiusBits = unitRadius.toRawBits(),
        )
        stepSnapPositiveCache[posKey]?.let { cached ->
            lastStepSnapCacheHits++
            return selectFromCandidates(cached, unit.position, comfortableReachSq)
        }

        // Select the Euclidean-nearest reachable cell within `maxSnapRing` (16 tiles for coastal naval bombardment,
        // 8 tiles for ground/hover). Always prefer already-explored passable cells (`requireKnown = true`) first so
        // snapping off a blocked coastal/inland building never picks unexplored black-fog land on the far side of an island!
        // Cache all near-minimum tied cells (within 2e-6 tolerance) for the current tick so every sibling ship targeting
        // the same coastal structure reuses the 33x33 scan with bit-exact tie-breaking (`ENG-P026-005`).
        lastStepSnapRingScans++
        val maxSnapRing = if (moveType == MovementType.WATER) 16 else 8
        val minRow = max(0, tRow - maxSnapRing)
        val maxRow = kotlin.math.min(h - 1, tRow + maxSnapRing)
        val minCol = max(0, tCol - maxSnapRing)
        val maxCol = kotlin.math.min(w - 1, tCol + maxSnapRing)

        for (pass in 0..1) {
            val requireKnown = pass == 0
            if (!requireKnown && fogCoastalSnapRequired) break
            var minClearDistSq = Double.POSITIVE_INFINITY
            var clearTies: ArrayList<SnapCandidatePoint>? = null
            var minShoreDistSq = Double.POSITIVE_INFINITY
            var shoreTies: ArrayList<SnapCandidatePoint>? = null

            for (nr in minRow..maxRow) {
                for (nc in minCol..maxCol) {
                    if (pz != null && !pz.isPlayableCell(nc, nr)) continue
                    val known = observation.isCellKnown(nc, nr)
                    // Pass 0 scans known cells; pass 1 scans ONLY unknown cells since known cells were already exhausted.
                    if (requireKnown) {
                        if (!known) continue
                    } else {
                        if (known) continue
                    }
                    if (nav.isBlocked(nc, nr) || nav.componentId(nc, nr, 1) != compId) continue

                    val cx = nc * tw + tw * 0.5
                    val cy = nr * th + th * 0.5
                    val targetDistSq = (cx - clampedX) * (cx - clampedX) + (cy - clampedY) * (cy - clampedY)
                    val qualifiesShore = targetDistSq <= minShoreDistSq + 2e-6
                    val qualifiesClear = targetDistSq <= minClearDistSq + 2e-6 && nav.allowsDiskClearance(nc, nr, unitRadius)
                    if (!qualifiesShore && !qualifiesClear) continue

                    val pt = SnapCandidatePoint(Position(cx, cy), targetDistSq)
                    if (qualifiesShore) {
                        if (targetDistSq < minShoreDistSq - 2e-6) {
                            minShoreDistSq = targetDistSq
                            val list = shoreTies ?: ArrayList<SnapCandidatePoint>(4).also { shoreTies = it }
                            list.clear()
                            list.add(pt)
                        } else {
                            if (targetDistSq < minShoreDistSq) minShoreDistSq = targetDistSq
                            val list = shoreTies ?: ArrayList<SnapCandidatePoint>(4).also { shoreTies = it }
                            list.add(pt)
                        }
                    }
                    if (qualifiesClear) {
                        if (targetDistSq < minClearDistSq - 2e-6) {
                            minClearDistSq = targetDistSq
                            val list = clearTies ?: ArrayList<SnapCandidatePoint>(4).also { clearTies = it }
                            list.clear()
                            list.add(pt)
                        } else {
                            if (targetDistSq < minClearDistSq) minClearDistSq = targetDistSq
                            val list = clearTies ?: ArrayList<SnapCandidatePoint>(4).also { clearTies = it }
                            list.add(pt)
                        }
                    }
                }
            }

            if (clearTies != null || shoreTies != null) {
                val entry = SnapPositiveCacheEntry(
                    shoreCandidates = shoreTies ?: emptyList(),
                    clearCandidates = clearTies ?: emptyList(),
                )
                stepSnapPositiveCache[posKey] = entry
                return selectFromCandidates(entry, unit.position, comfortableReachSq)
            }
        }
        stepUnreachableCache.add(negKey)
        return null
    }

    fun protectAndUnstickFactoryDepartures(
        context: AiMatchContext,
        observation: PlayerObservation,
        ownBuildings: List<UnitObservation>,
        ownMobileCombat: List<UnitObservation>,
        squadOrdersByUnitId: MutableMap<String, SquadOrderRecord>,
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
                aiDistSq(u.position, fac.position) <= 38.0 * 38.0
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

    fun resolvePassableUnitAnchorCell(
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

    fun averagePosition(units: List<UnitObservation>): Position? {
        if (units.isEmpty()) return null
        var sx = 0.0
        var sy = 0.0
        for (u in units) {
            sx += u.position.x
            sy += u.position.y
        }
        return Position(sx / units.size, sy / units.size)
    }

    fun isUnitFlying(u: UnitObservation, def: UnitDefinition?): Boolean =
        def?.movement?.type == MovementType.AIR ||
            (u.flightPose != null && u.flightPose.fall == null && u.height > 2.0) ||
            (u.amphibiousJet != null && u.amphibiousJet.movementType == MovementType.AIR)

    fun isUnitSubmerged(u: UnitObservation): Boolean =
        u.submarine?.underwater == true || u.amphibiousJet?.underwater == true

    fun canUnitEngageTarget(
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

    fun canUnitReachWithinWeaponRange(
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
                if (aiDistSq(snapped, targetPos) > maxReach * maxReach) {
                    return false
                }
            }
        }
        return true
    }

    fun contactBucketKey(pos: Position): Long {
        val bx = kotlin.math.floor(pos.x / CONTACT_BUCKET_WORLD).toLong()
        val by = kotlin.math.floor(pos.y / CONTACT_BUCKET_WORLD).toLong()
        return (bx shl 32) or (by and 0xFFFF_FFFFL)
    }

    companion object {
        const val CONTACT_BUCKET_WORLD: Double = 160.0
        const val AIR_COMPONENT_ID: Int = -1
    }
}
