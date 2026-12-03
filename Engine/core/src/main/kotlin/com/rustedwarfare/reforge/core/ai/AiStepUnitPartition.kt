package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import kotlin.math.floor

internal fun aiDistSq(ax: Double, ay: Double, bx: Double, by: Double): Double {
    val dx = ax - bx
    val dy = ay - by
    return dx * dx + dy * dy
}

internal fun aiDistSq(a: Position, b: Position): Double = aiDistSq(a.x, a.y, b.x, b.y)

/** Shared monotonic hex32 nonce sequence preserving exact deterministic ID ordering across planner submodules. */
internal class AiNonceSequence {
    private var counter: Long = 0L

    fun nextHex32Nonce(context: AiMatchContext, stepIndex: Long): String {
        counter += 1L
        return nextAiHex32Nonce(context.random, stepIndex, counter)
    }

    fun reset() {
        counter = 0L
    }
}

/**
 * Reusable single-pass per-step unit partition shared across economy, production, and tactical
 * passes on the same simulation step (`ENG-P024-002`).
 *
 * Eliminates repeated `observation.units` scans and per-step `HashSet` role reconstructions.
 */
class AiStepUnitPartition internal constructor() {
    private var cachedHumanAllyContext: AiMatchContext? = null
    private var humanAllySeatIds: Set<String> = emptySet()

    val ownAlive = ArrayList<UnitObservation>(64)
    val ownAliveNonAttached = ArrayList<UnitObservation>(64)
    val ownBuildings = ArrayList<UnitObservation>(32)
    val ownBuilders = ArrayList<UnitObservation>(8)
    val ownCompletedCommandBases = ArrayList<UnitObservation>(4)
    val ownCompletedFactories = ArrayList<UnitObservation>(8)
    val ownAllFactories = ArrayList<UnitObservation>(8)
    val ownUnfinishedBuildings = ArrayList<UnitObservation>(8)
    val ownExtractors = ArrayList<UnitObservation>(16)
    val ownGenerators = ArrayList<UnitObservation>(16)
    val ownAaTurrets = ArrayList<UnitObservation>(8)
    val ownGroundTurrets = ArrayList<UnitObservation>(8)
    val ownRepairBays = ArrayList<UnitObservation>(4)
    val ownCompletedRepairBays = ArrayList<UnitObservation>(4)
    val ownNukeLaunchers = ArrayList<UnitObservation>(4)
    val ownCompletedNukeSilos = ArrayList<UnitObservation>(4)
    val ownAntiNukes = ArrayList<UnitObservation>(4)
    val ownCompletedAntiNukes = ArrayList<UnitObservation>(4)
    val ownSlottedParents = ArrayList<UnitObservation>(4)
    val ownMobileCombat = ArrayList<UnitObservation>(64)
    val visibleAlliedUnits = ArrayList<UnitObservation>(32)
    val visibleHumanAllyCombat = ArrayList<UnitObservation>(32)
    val visibleHostiles = ArrayList<UnitObservation>(64)
    val visibleHostileBuildings = ArrayList<UnitObservation>(32)

    var ownMainlineCombatCount: Int = 0
        private set
    var maxOwnAliveSightTiles: Int = 12
        private set
    var maxOwnCombatSightTiles: Int = 12
        private set
    var populatedStepIndex: Long = Long.MIN_VALUE
        private set
    private var populatedObservationRef: PlayerObservation? = null

    fun resetForMatch() {
        cachedHumanAllyContext = null
        humanAllySeatIds = emptySet()
        clearLists()
        populatedStepIndex = Long.MIN_VALUE
        populatedObservationRef = null
    }

    private fun clearLists() {
        ownAlive.clear()
        ownAliveNonAttached.clear()
        ownBuildings.clear()
        ownBuilders.clear()
        ownCompletedCommandBases.clear()
        ownCompletedFactories.clear()
        ownAllFactories.clear()
        ownUnfinishedBuildings.clear()
        ownExtractors.clear()
        ownGenerators.clear()
        ownAaTurrets.clear()
        ownGroundTurrets.clear()
        ownRepairBays.clear()
        ownCompletedRepairBays.clear()
        ownNukeLaunchers.clear()
        ownCompletedNukeSilos.clear()
        ownAntiNukes.clear()
        ownCompletedAntiNukes.clear()
        ownSlottedParents.clear()
        ownMobileCombat.clear()
        visibleAlliedUnits.clear()
        visibleHumanAllyCombat.clear()
        visibleHostiles.clear()
        visibleHostileBuildings.clear()
        ownMainlineCombatCount = 0
        maxOwnAliveSightTiles = 12
        maxOwnCombatSightTiles = 12
    }

    fun populate(context: AiMatchContext, roster: AiRosterIndex, observation: PlayerObservation) {
        if (populatedObservationRef === observation && populatedStepIndex == observation.stepIndex) {
            return
        }
        clearLists()
        populatedObservationRef = observation
        populatedStepIndex = observation.stepIndex

        if (cachedHumanAllyContext !== context) {
            cachedHumanAllyContext = context
            val seats = context.seats
            var allySet: HashSet<String>? = null
            for (i in 0 until seats.size) {
                val seat = seats[i]
                if (seat.control == PlayerControl.LOCAL && seat.playerId != context.playerId && context.areAllies(seat.playerId)) {
                    (allySet ?: HashSet<String>(4).also { allySet = it }).add(seat.playerId)
                }
            }
            humanAllySeatIds = allySet ?: emptySet()
        }

        val defs = context.unitDefinitions
        val introspections = context.unitIntrospections
        val ownPlayerId = context.playerId
        val extractorIds = roster.extractorTypeIds
        val generatorIds = roster.passiveGeneratorTypeIds
        val aaTurretIds = roster.antiAirTurretTypeIds
        val groundTurretIds = roster.groundAndPdTurretTypeIds
        val repairBayIds = roster.repairBayTypeIds
        val nukeIds = roster.nukeLauncherTypeIds
        val antiNukeIds = roster.antiNukeTypeIds
        val commandBaseIds = roster.commandBaseTypeIds
        val scoutIds = roster.scoutUnitTypeIds

        val units = observation.units
        for (i in 0 until units.size) {
            val u = units[i]
            if (!u.alive) continue
            val def = defs[u.typeId] ?: continue
            if (u.ownerPlayerId == ownPlayerId) {
                ownAlive.add(u)
                val combatEntry = roster.combatEntry(u.typeId)
                if (combatEntry != null && isMainlineCombatEntry(roster, combatEntry)) {
                    ownMainlineCombatCount++
                }
                if (u.carriedBy == null) {
                    if (u.attachment == null) {
                        ownAliveNonAttached.add(u)
                        val sight = def.fogOfWarSightRange
                        if (sight > maxOwnAliveSightTiles) maxOwnAliveSightTiles = sight
                        if (u.attachmentOverview != null) {
                            ownSlottedParents.add(u)
                        }
                    }
                }
                if (def.attachmentModule != null) continue
                if (def.building != null) {
                    val completed = u.constructionProgress >= 1f
                    if (u.carriedBy == null) {
                        ownBuildings.add(u)
                        if (completed) {
                            if (u.typeId in repairBayIds) ownCompletedRepairBays.add(u)
                            if (u.typeId in nukeIds) ownCompletedNukeSilos.add(u)
                            if (u.typeId in antiNukeIds) ownCompletedAntiNukes.add(u)
                        }
                    }
                    if (!completed) {
                        ownUnfinishedBuildings.add(u)
                    }
                    when {
                        u.typeId in commandBaseIds -> {
                            if (completed) ownCompletedCommandBases.add(u)
                        }
                        roster.factoryEntry(u.typeId) != null -> {
                            ownAllFactories.add(u)
                            if (completed) ownCompletedFactories.add(u)
                        }
                        u.typeId in extractorIds -> ownExtractors.add(u)
                        u.typeId in generatorIds -> ownGenerators.add(u)
                        u.typeId in aaTurretIds -> ownAaTurrets.add(u)
                        u.typeId in groundTurretIds -> ownGroundTurrets.add(u)
                        u.typeId in repairBayIds -> ownRepairBays.add(u)
                        u.typeId in nukeIds -> ownNukeLaunchers.add(u)
                        u.typeId in antiNukeIds -> ownAntiNukes.add(u)
                    }
                } else if (def.movement.type != MovementType.NONE) {
                    if (isDedicatedEconomyBuilder(roster, def)) {
                        if (u.carriedBy == null) {
                            ownBuilders.add(u)
                        }
                    } else if (u.carriedBy == null) {
                        if (combatEntry != null && combatEntry.hasAttachmentSlots) {
                            val slots = u.attachmentOverview?.slots
                            var hasArmedSlot = false
                            if (slots != null) {
                                for (s in 0 until slots.size) {
                                    val slot = slots[s]
                                    if (slot.progress >= 1f && introspections[slot.typeId]?.canAttackUnits == true) {
                                        hasArmedSlot = true
                                        break
                                    }
                                }
                            }
                            if (combatEntry.introspection.canAttackUnits || hasArmedSlot) {
                                ownMobileCombat.add(u)
                                val sight = def.fogOfWarSightRange
                                if (sight > maxOwnCombatSightTiles) maxOwnCombatSightTiles = sight
                            }
                        } else if (combatEntry != null || u.typeId in scoutIds) {
                            ownMobileCombat.add(u)
                            val sight = def.fogOfWarSightRange
                            if (sight > maxOwnCombatSightTiles) maxOwnCombatSightTiles = sight
                        }
                    }
                }
            } else if (u.carriedBy == null && u.attachment == null) {
                if (context.areAllies(u.ownerPlayerId)) {
                    visibleAlliedUnits.add(u)
                    if (u.ownerPlayerId in humanAllySeatIds && def.building == null && !isDedicatedEconomyBuilder(roster, def)) {
                        val intro = introspections[u.typeId] ?: def.aiIntrospection()
                        if (intro.canAttackUnits) {
                            visibleHumanAllyCombat.add(u)
                        }
                    }
                } else if (context.isHostile(u.ownerPlayerId)) {
                    visibleHostiles.add(u)
                    if (def.building != null) {
                        visibleHostileBuildings.add(u)
                    }
                }
            }
        }
    }
}

/**
 * Reusable `256px` coarse spatial hash grid for tactical AI queries (`ENG-P024-002`).
 *
 * Eliminates `O(H² × U)` / `O(U²)` scans and `hypot` calls in base defense recall, offensive
 * target clearing, and builder safety checks while preserving deterministic traversal order.
 */
internal class AiCoarseUnitGrid(private val cellSize: Double = DEFAULT_CELL_SIZE) {
    private val invCellSize: Double = 1.0 / cellSize
    private val buckets = HashMap<Long, ArrayList<UnitObservation>>(64)
    private val activeBuckets = ArrayList<ArrayList<UnitObservation>>(64)
    private val bucketPool = ArrayList<ArrayList<UnitObservation>>(64)
    var size: Int = 0
        private set

    fun clear() {
        for (i in 0 until activeBuckets.size) {
            val list = activeBuckets[i]
            list.clear()
            bucketPool.add(list)
        }
        activeBuckets.clear()
        buckets.clear()
        size = 0
    }

    fun populate(units: List<UnitObservation>) {
        clear()
        for (i in 0 until units.size) {
            add(units[i])
        }
    }

    fun add(unit: UnitObservation) {
        val cx = floor(unit.position.x * invCellSize).toInt()
        val cy = floor(unit.position.y * invCellSize).toInt()
        val key = packCellKey(cx, cy)
        var bucket = buckets[key]
        if (bucket == null) {
            bucket = if (bucketPool.isNotEmpty()) bucketPool.removeAt(bucketPool.size - 1) else ArrayList(4)
            buckets[key] = bucket
            activeBuckets.add(bucket)
        }
        bucket.add(unit)
        size++
    }

    fun hasAnyWithinRadius(x: Double, y: Double, radius: Double): Boolean {
        if (size == 0) return false
        val rSq = radius * radius
        val minCx = floor((x - radius) * invCellSize).toInt()
        val maxCx = floor((x + radius) * invCellSize).toInt()
        val minCy = floor((y - radius) * invCellSize).toInt()
        val maxCy = floor((y + radius) * invCellSize).toInt()
        for (cy in minCy..maxCy) {
            for (cx in minCx..maxCx) {
                val bucket = buckets[packCellKey(cx, cy)] ?: continue
                for (i in 0 until bucket.size) {
                    val u = bucket[i]
                    if (aiDistSq(u.position.x, u.position.y, x, y) <= rSq) return true
                }
            }
        }
        return false
    }

    inline fun anyWithinRadius(x: Double, y: Double, radius: Double, predicate: (UnitObservation) -> Boolean): Boolean {
        if (size == 0) return false
        val rSq = radius * radius
        val minCx = floor((x - radius) * invCellSize).toInt()
        val maxCx = floor((x + radius) * invCellSize).toInt()
        val minCy = floor((y - radius) * invCellSize).toInt()
        val maxCy = floor((y + radius) * invCellSize).toInt()
        for (cy in minCy..maxCy) {
            for (cx in minCx..maxCx) {
                val bucket = bucketAt(cx, cy) ?: continue
                for (i in 0 until bucket.size) {
                    val u = bucket[i]
                    if (aiDistSq(u.position.x, u.position.y, x, y) <= rSq && predicate(u)) return true
                }
            }
        }
        return false
    }

    inline fun forEachWithinRadius(x: Double, y: Double, radius: Double, action: (UnitObservation) -> Unit) {
        if (size == 0) return
        val rSq = radius * radius
        val minCx = floor((x - radius) * invCellSize).toInt()
        val maxCx = floor((x + radius) * invCellSize).toInt()
        val minCy = floor((y - radius) * invCellSize).toInt()
        val maxCy = floor((y + radius) * invCellSize).toInt()
        for (cy in minCy..maxCy) {
            for (cx in minCx..maxCx) {
                val bucket = bucketAt(cx, cy) ?: continue
                for (i in 0 until bucket.size) {
                    val u = bucket[i]
                    if (aiDistSq(u.position.x, u.position.y, x, y) <= rSq) action(u)
                }
            }
        }
    }

    @PublishedApi
    internal fun bucketAt(cx: Int, cy: Int): ArrayList<UnitObservation>? = buckets[packCellKey(cx, cy)]

    companion object {
        const val DEFAULT_CELL_SIZE = 256.0

        @PublishedApi
        internal fun packCellKey(cx: Int, cy: Int): Long =
            (cx.toLong() shl 32) or (cy.toLong() and 0xFFFF_FFFFL)
    }
}
