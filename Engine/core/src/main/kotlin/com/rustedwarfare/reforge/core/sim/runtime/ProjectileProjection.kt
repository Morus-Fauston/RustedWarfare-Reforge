package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*

/** Player-local history; host IDs only track membership, never assign order or public labels. */
internal data class ProjectedProjectileEvent(val objectId: Long, val kind: String, val position: Position,
    val heading: Double, val height: Double, val sourceUnitId: String?, val targetUnitId: String?, val damage: Double?,
    val interceptorUnitId: String? = null, val areaRadius: Float? = null, val sourceWeaponName: String? = null,
    val appearance: ProjectileAppearance = ProjectileAppearance.STANDARD, val lightning: LightningSegment? = null,
    val beam: BeamSegment? = null)

internal data class ProjectileProjectionResult(val projectiles: List<VisibleProjectile>, val events: List<VisibleProjectileEvent>)

internal class ProjectileProjection {
    private data class Appearance(val position: Position, val heading: Double, val height: Double, val areaRadius: Float?,
        val style: ProjectileAppearance, val lightning: LightningSegment?, val beam: BeamSegment?)
    private data class PublicEvent(val kind: String, val appearance: Appearance,
        val source: String?, val target: String?, val damage: Double?, val interceptor: String?, val weapon: String?)
    private data class PublicKey(val appearance: Appearance, val active: Boolean, val events: List<PublicEvent>)
    private data class Input(val objectId: Long, val key: PublicKey)
    private data class Known(val token: String, val parentToken: String?)
    private var nextToken = 0L
    private val memberships = mutableMapOf<Long, Known>()

    private fun canonical(value: Double): Double = if (value == 0.0) 0.0 else value
    private fun appearance(position: Position, heading: Double, height: Double, areaRadius: Float?, style: ProjectileAppearance,
                           lightning: LightningSegment?, beam: BeamSegment?) =
        Appearance(Position(canonical(position.x), canonical(position.y)), canonical(heading), canonical(height), areaRadius, style,
            lightning?.let { LightningSegment(Position(canonical(it.end.x), canonical(it.end.y)), canonical(it.endHeight)) },
            beam?.let { BeamSegment(Position(canonical(it.end.x), canonical(it.end.y)), canonical(it.endHeight),
                if (it.textureOffset == 0f) 0f else it.textureOffset, it.resourceUnitType, it.visibleSourceUnitId) })
    private val appearanceOrder = compareBy<Appearance> { it.position.x }.thenBy { it.position.y }
        .thenBy { it.heading }.thenBy { it.height }.thenBy { it.areaRadius }.thenBy { it.style }
        .thenBy { it.lightning?.end?.x }.thenBy { it.lightning?.end?.y }.thenBy { it.lightning?.endHeight }
        .thenBy { it.beam?.end?.x }.thenBy { it.beam?.end?.y }.thenBy { it.beam?.endHeight }.thenBy { it.beam?.textureOffset }.thenBy { it.beam?.resourceUnitType }
        .thenBy { it.beam?.visibleSourceUnitId }

    private fun compareEvent(a: PublicEvent, b: PublicEvent): Int {
        var value = compareValues(a.kind, b.kind)
        if (value == 0) value = appearanceOrder.compare(a.appearance, b.appearance)
        if (value == 0) value = compareValues(a.source, b.source)
        if (value == 0) value = compareValues(a.weapon, b.weapon)
        if (value == 0) value = compareValues(a.target, b.target)
        if (value == 0) value = compareValues(a.damage, b.damage)
        if (value == 0) value = compareValues(a.interceptor, b.interceptor)
        return value
    }

    private fun compareKey(a: PublicKey, b: PublicKey): Int {
        var value = appearanceOrder.compare(a.appearance, b.appearance)
        if (value == 0) value = compareValues(a.active, b.active)
        if (value != 0) return value
        for (index in 0 until minOf(a.events.size, b.events.size)) {
            value = compareEvent(a.events[index], b.events[index])
            if (value != 0) return value
        }
        return compareValues(a.events.size, b.events.size)
    }

    fun project(visible: List<ProjectileObservation>, visibleEvents: List<ProjectedProjectileEvent>,
                retainedObjectIds: Set<Long>): ProjectileProjectionResult {
        // Only retire a whole impossible-to-reappear class. Removing individual hidden members
        // would let their hidden death change later split/alias allocation for a visible member.
        for (members in memberships.entries.groupBy({ it.value }, { it.key }).values) {
            if (members.none { it in retainedObjectIds }) for (id in members) memberships.remove(id)
        }
        val active = visible.associateBy { it.objectId }
        val eventGroups = visibleEvents.groupBy { it.objectId }
        val inputs = (active.keys + eventGroups.keys).map { id ->
            val events = eventGroups[id].orEmpty().map { event -> PublicEvent(event.kind,
                appearance(event.position, event.heading, event.height, event.areaRadius, event.appearance, event.lightning, event.beam), event.sourceUnitId,
                event.targetUnitId, event.damage?.let(::canonical), event.interceptorUnitId, event.sourceWeaponName) }
            val value = active[id]?.let { appearance(it.position, it.heading, it.height, it.areaExpansion?.radius, it.appearance, it.lightning, it.beam) } ?: events.last().appearance
            Input(id, PublicKey(value, id in active, events))
        }
        val result = mutableListOf<VisibleProjectile>()
        val resultEvents = mutableListOf<VisibleProjectileEvent>()
        val priorMembers = memberships.entries.groupBy({ it.value }, { it.key }).mapValues { it.value.toSet() }
        val groups = inputs.groupBy { it.key }.entries.sortedWith { a, b -> compareKey(a.key, b.key) }
        for ((key, group) in groups) {
            // Partition by already public history. Fresh same-value arrivals cannot impersonate it.
            val partitions = group.groupBy { memberships[it.objectId] }.entries.sortedWith(
                compareBy<Map.Entry<Known?, List<Input>>> { it.key?.token })
            for ((previous, members) in partitions) {
                val ids = members.mapTo(mutableSetOf()) { it.objectId }
                val known = if (previous != null && priorMembers[previous] == ids) previous else
                    Known("shot-${++nextToken}", previous?.token)
                for (id in ids) memberships[id] = known
                if (key.active) result += VisibleProjectile(known.token, ids.size, key.appearance.position,
                    key.appearance.heading, key.appearance.height, known.parentToken, key.appearance.areaRadius, key.appearance.style, key.appearance.lightning, key.appearance.beam)
                // Per-object causal order survives; class order is entirely public-key/history order.
                for (event in key.events) resultEvents += VisibleProjectileEvent(known.token, event.kind, ids.size,
                    event.appearance.position, event.appearance.heading, event.appearance.height,
                    event.source, event.target, event.damage, known.parentToken, event.interceptor, event.appearance.areaRadius, event.weapon,
                    event.appearance.style, event.appearance.lightning, event.appearance.beam)
            }
        }
        return ProjectileProjectionResult(immutable(result), immutable(resultEvents))
    }
}
