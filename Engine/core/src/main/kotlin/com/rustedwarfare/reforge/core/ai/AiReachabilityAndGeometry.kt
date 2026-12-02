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
    private val factoryExitWaitSinceStep = LinkedHashMap<String, Long>()

    fun reset() {
        factoryExitWaitSinceStep.clear()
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
    }
}
