package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation

internal data class TacticalSector(
    val ground: Double,
    val air: Double,
    val water: Double,
    val losses: Double,
    val resistance: Double,
    val staleness: Long,
)

/** Physical tile grid. The last row and column may be narrower than a full sector. */
internal class TacticalSectorMap(private val context: AiMatchContext) {
    private val rules = context.rules
    val columns = (rules.mapWidthTiles + SIDE - 1) / SIDE
    val rows = (rules.mapHeightTiles + SIDE - 1) / SIDE
    val size = columns * rows

    fun index(position: Position): Int =
        (position.y / rules.tileHeight / SIDE).toInt().coerceIn(0, rows - 1) * columns +
            (position.x / rules.tileWidth / SIDE).toInt().coerceIn(0, columns - 1)

    private fun middle(start: Int, limit: Int) = start + minOf(SIDE, limit - start) / 2

    fun center(index: Int): Position = Position(
        (middle(index % columns * SIDE, rules.mapWidthTiles) + 0.5) * rules.tileWidth,
        (middle(index / columns * SIDE, rules.mapHeightTiles) + 0.5) * rules.tileHeight,
    )

    // Clear only occupied cells, even on maps much larger than the scan quota.
    internal val occupied = IntArray(MAX_CONTACTS)
    internal var occupiedCount = 0
    internal val defenses = arrayOfNulls<Position>(size)
    internal val ground = DoubleArray(size)
    internal val air = DoubleArray(size)
    internal val water = DoubleArray(size)
    internal val seen = LongArray(size) { -1L }
    internal val losses = DoubleArray(size)
    internal val damagedAt = LongArray(size)
    internal val resistance = DoubleArray(size)
    internal val setbackAt = LongArray(size)
    internal val setbackTile = arrayOfNulls<Position>(size)
    internal val defenseAtSetback = DoubleArray(size)
    internal val contacts = LinkedHashMap<String, Contact>()
    // Several losses can accumulate in one cell. Keep floating-point additions in registration order.
    internal val friends = LinkedHashMap<String, Friendly>()
    internal val carried = HashSet<String>()
    internal val contested = LinkedHashSet<Int>()
    internal var fullSight = -1L
    var step = -1L
        internal set
    var projectedTiles = 0
        internal set
    var candidates = 0
        internal set
    var routeSamples = 0
        internal set
    var queries = 0
        internal set

    internal class Contact(var owner: String, var type: String, var point: Position, var step: Long)
    internal class Friendly(var cell: Int, var value: Double, var step: Long)

    private fun remaining(from: Long, duration: Long): Double =
        (1.0 - (step - from).toDouble() / duration).coerceIn(0.0, 1.0)

    fun staleness(i: Int): Long {
        val last = maxOf(fullSight, seen[i])
        return if (last < 0) Long.MAX_VALUE else step - last
    }
    fun resistance(i: Int) = resistance[i] * remaining(setbackAt[i], COOLDOWN)
    private fun heat(i: Int) = losses[i] * remaining(damagedAt[i], MEMORY)
    fun at(position: Position) = at(index(position))
    fun at(i: Int) = TacticalSector(ground[i], air[i], water[i], heat(i), resistance(i), staleness(i))

    fun closestDefense(from: Position, corridor: List<Int>, movement: MovementType): Position? {
        if (!reserveSamples(corridor.size)) return null
        var bestDistance = 560.0 * 560.0
        var result: Position? = null
        for (i in corridor) {
            val point = defenses[i] ?: continue
            val distance = aiDistSq(point, from)
            if (distance < bestDistance && at(i).threat(movement) > 0.0) {
                result = point
                bestDistance = distance
            }
        }
        return result
    }

    fun recordSetback(point: Position) {
        val i = index(point)
        resistance[i] = minOf(4.0, resistance(i) + 1.0)
        setbackAt[i] = step
        if (contested.size >= MAX_CANDIDATES && i !in contested) {
            val oldest = contested.first()
            contested.remove(oldest)
            resistance[oldest] = 0.0
            setbackTile[oldest] = null
        }
        contested.add(i)
        setbackTile[i] = point
        defenseAtSetback[i] = ground[i] + air[i] + water[i]
    }

    fun reserveSamples(count: Int): Boolean {
        if (count <= 0 || count > MAX_ROUTE_SAMPLES - routeSamples) return false
        routeSamples += count
        return true
    }

    fun takeCandidate(): Boolean {
        if (candidates >= MAX_CANDIDATES) return false
        candidates++
        return true
    }

    fun takeQuery(): Boolean {
        if (queries >= MAX_QUERIES) return false
        queries++
        return true
    }

    private fun visible(obs: PlayerObservation, p: Position): Boolean =
        obs.vision?.contains((p.x / rules.tileWidth).toInt(), (p.y / rules.tileHeight).toInt()) ?: true

    /** One invocation per seat-staggered tactical tick, including ticks with no survivors. */
    fun update(obs: PlayerObservation, own: List<UnitObservation>, hostiles: List<UnitObservation>) {
        require(obs.playerId == context.playerId)
        if (obs.stepIndex == step) return
        step = obs.stepIndex
        candidates = 0
        queries = 0
        routeSamples = 0
        projectedTiles = 0
        trackLosses(own)
        refreshContacts(obs, hostiles)
        val vision = obs.vision
        if (vision == null) {
            fullSight = step
        } else if (!vision.isEmpty()) {
            // Project every effective tile once, including a transient glimpse at the far edge.
            // Visibility is bounded by the map input limit, independently of search candidates.
            val area = vision.effectiveAreaRef
            if (area != null) {
                val indices = area.cellIndices
                projectedTiles = minOf(indices.size, MAX_VISIBLE_TILES)
                for (n in 0 until projectedTiles) {
                    val flat = indices[n]
                    val row = flat / rules.mapWidthTiles
                    val col = flat % rules.mapWidthTiles
                    seen[row / SIDE * columns + col / SIDE] = step
                }
            } else {
                val cells = vision.effectiveCells
                projectedTiles = minOf(cells.size, MAX_VISIBLE_TILES)
                for (n in 0 until projectedTiles) {
                    val (col, row) = cells[n]
                    if (col in 0 until rules.mapWidthTiles && row in 0 until rules.mapHeightTiles) {
                        seen[row / SIDE * columns + col / SIDE] = step
                    }
                }
            }
        }
        // Test contested tiles every tick, even when search has no candidates left.
        val remaining = contested.iterator()
        while (remaining.hasNext()) {
            val i = remaining.next()
            val point = checkNotNull(setbackTile[i])
            val expired = resistance(i) == 0.0
            if (expired || (visible(obs, point) && ground[i] + air[i] + water[i] <= defenseAtSetback[i] * 0.25)) {
                resistance[i] = 0.0
                setbackTile[i] = null
                remaining.remove()
            }
        }
    }

    private fun trackLosses(own: List<UnitObservation>) {
        carried.clear()
        for (n in 0 until minOf(own.size, MAX_UNITS)) {
            val u = own[n]
            val i = index(u.position)
            seen[i] = step
            val info = context.unitIntrospections[u.typeId] ?: continue
            val hp = (u.health ?: info.maxHp) / (u.maxHealth ?: info.maxHp).coerceAtLeast(1.0)
            val value = info.cost * hp.coerceIn(0.0, 1.0)
            val prev = friends.getOrPut(u.unitId) { Friendly(i, value, step) }
            if (prev.value > value) addLoss(i, prev.value - value)
            prev.value = value
            prev.cell = i
            prev.step = step
            u.transport?.passengerIds?.let { carried.addAll(it) }
        }
        val iter = friends.entries.iterator()
        while (iter.hasNext()) {
            val (id, prev) = iter.next()
            if (prev.step != step) {
                // A truncated roster or a loaded passenger is not evidence of destruction.
                if (own.size <= MAX_UNITS && id !in carried) addLoss(prev.cell, prev.value)
                iter.remove()
            }
        }
    }

    private fun addLoss(i: Int, amount: Double) {
        losses[i] = heat(i) + amount
        damagedAt[i] = step
    }

    private fun refreshContacts(obs: PlayerObservation, hostiles: List<UnitObservation>) {
        for (n in 0 until minOf(hostiles.size, MAX_CONTACTS)) {
            val u = hostiles[n]
            val prev = contacts.getOrPut(u.unitId) { Contact(u.ownerPlayerId, u.typeId, u.position, step) }
            prev.owner = u.ownerPlayerId
            prev.point = u.position
            prev.type = u.typeId
            prev.step = step
        }
        for (n in 0 until occupiedCount) {
            val cell = occupied[n]
            defenses[cell] = null
            ground[cell] = 0.0
            air[cell] = 0.0
            water[cell] = 0.0
        }
        occupiedCount = 0
        val iter = contacts.values.iterator()
        while (iter.hasNext()) {
            val c = iter.next()
            val i = index(c.point)
            val exposed = visible(obs, c.point)
            if (exposed) seen[i] = step
            if (!AiActiveHostileAnchors.isActiveHostilePlayer(context, obs, c.owner) ||
                (c.step != step && (exposed || step - c.step >= MEMORY || contacts.size > MAX_CONTACTS))
            ) {
                iter.remove()
                continue
            }
            val info = context.unitIntrospections[c.type] ?: continue
            if (!info.canAttackUnits) continue
            occupied[occupiedCount++] = i
            if (defenses[i] == null) defenses[i] = c.point
            val strength = maxOf(1.0, info.cost.toDouble()) * remaining(c.step, MEMORY)
            if (info.canAttackLandUnits) ground[i] += strength
            if (info.canAttackFlyingUnits) air[i] += strength
            if (info.canAttackUnderwaterUnits || info.movementType == MovementType.WATER) water[i] += strength
        }
    }

    companion object {
        const val MAX_VISIBLE_TILES = 4_194_304
        const val MAX_CANDIDATES = 128
        const val MAX_QUERIES = 32
        const val MAX_ROUTE_SAMPLES = 4096
        private const val MAX_UNITS = 4096
        private const val MAX_CONTACTS = 1024
        private const val MEMORY = 3600L
        private const val COOLDOWN = 7200L
        private const val SIDE = 16
    }
}
