package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.combat.CombatTargetQuery
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import java.util.Collections

internal data class SidecarExportEntry(
    val unitId: String,
    val tags: List<String>,
    val neutralGroup: String?,
    val firedDamageThresholds: List<Int>,
)

/**
 * Per-unit sparse script metadata entry held exclusively inside [UnitScriptSidecar] on
 * [com.rustedwarfare.reforge.core.sim.runtime.StepState], keeping [MutableUnit] at 35 fields
 * with 0 bytes allocated for unscripted units (`ADR-031` / `ENG-P040-001`).
 */
internal data class UnitScriptMeta(
    var tags: Set<String>? = null,
    var neutralGroup: String? = null,
    var firedDamageThresholds: LinkedHashSet<Int>? = null,
) {
    fun copyDeep(): UnitScriptMeta = UnitScriptMeta(
        tags = tags,
        neutralGroup = neutralGroup,
        firedDamageThresholds = firedDamageThresholds?.let { LinkedHashSet(it) },
    )

    fun isEmpty(): Boolean =
        (tags == null || tags!!.isEmpty()) &&
            neutralGroup == null &&
            (firedDamageThresholds == null || firedDamageThresholds!!.isEmpty())
}

/**
 * Sparse, CandidateStep-rollback-safe sidecar storing runtime script `tags`, passive-neutral
 * provocation `neutralGroup`, and per-unit damage-threshold trigger markers (`ENG-P040-001`).
 *
 * When empty ([EMPTY]), [fork] returns [EMPTY] directly with zero heap allocation per step.
 */
internal class UnitScriptSidecar private constructor(
    private val readOnlyEmpty: Boolean,
) {
    constructor() : this(readOnlyEmpty = false)

    private val byUnitId = LinkedHashMap<String, UnitScriptMeta>()
    private val neutralGroupIndex = LinkedHashMap<String, LinkedHashSet<String>>()

    fun isEmpty(): Boolean = byUnitId.isEmpty()

    fun size(): Int = byUnitId.size

    fun tagsOf(unitId: String): Set<String> {
        val set = byUnitId[unitId]?.tags ?: return emptySet()
        return Collections.unmodifiableSet(set)
    }

    fun hasTag(unitId: String, tag: String): Boolean =
        byUnitId[unitId]?.tags?.contains(tag) == true

    /** Secondary lookup by script ID, sharing one immutable snapshot with the slot and death events. */
    fun indexTags(unitId: String, tags: Set<String>) {
        check(!readOnlyEmpty)
        val meta = byUnitId.getOrPut(unitId) { UnitScriptMeta() }
        meta.tags = tags.takeIf { it.isNotEmpty() }
        if (meta.isEmpty()) byUnitId.remove(unitId)
    }

    fun changeTag(slots: com.rustedwarfare.reforge.core.sim.runtime.UnitSlots, unit: MutableUnit,
                  tag: String, add: Boolean) {
        val old = slots.overlay(unit)?.scriptTags.orEmpty()
        if (add == (tag in old)) return
        val next = Collections.unmodifiableSet(if (add) old + tag else old - tag)
        slots.edit(unit).scriptTags = next
        indexTags(unit.unitId, next)
    }

    fun neutralGroupOf(unitId: String): String? = byUnitId[unitId]?.neutralGroup

    fun setNeutralGroup(unitId: String, group: String?) {
        check(!readOnlyEmpty) { "Cannot mutate EMPTY UnitScriptSidecar" }
        val existing = byUnitId[unitId]
        val prevGroup = existing?.neutralGroup
        if (prevGroup == group) return
        if (prevGroup != null) {
            neutralGroupIndex[prevGroup]?.let { members ->
                members.remove(unitId)
                if (members.isEmpty()) neutralGroupIndex.remove(prevGroup)
            }
        }
        if (group == null) {
            if (existing != null) {
                existing.neutralGroup = null
                if (existing.isEmpty()) byUnitId.remove(unitId)
            }
            return
        }
        val meta = existing ?: UnitScriptMeta().also { byUnitId[unitId] = it }
        meta.neutralGroup = group
        neutralGroupIndex.getOrPut(group) { LinkedHashSet() }.add(unitId)
    }

    fun membersOfNeutralGroup(group: String): List<String> {
        val members = neutralGroupIndex[group] ?: return emptyList()
        return ArrayList(members)
    }

    fun hasDamageThresholdFired(unitId: String, thresholdPct: Int): Boolean =
        byUnitId[unitId]?.firedDamageThresholds?.contains(thresholdPct) == true

    fun markDamageThresholdFired(unitId: String, thresholdPct: Int): Boolean {
        check(!readOnlyEmpty) { "Cannot mutate EMPTY UnitScriptSidecar" }
        val meta = byUnitId.getOrPut(unitId) { UnitScriptMeta() }
        val set = meta.firedDamageThresholds ?: LinkedHashSet<Int>(4).also { meta.firedDamageThresholds = it }
        return set.add(thresholdPct)
    }

    fun removeUnit(unitId: String) {
        if (readOnlyEmpty || byUnitId.isEmpty()) return
        val removed = byUnitId.remove(unitId) ?: return
        val group = removed.neutralGroup
        if (group != null) {
            neutralGroupIndex[group]?.let { members ->
                members.remove(unitId)
                if (members.isEmpty()) neutralGroupIndex.remove(group)
            }
        }
    }

    fun exportEntries(): List<SidecarExportEntry> {
        if (byUnitId.isEmpty()) return emptyList()
        val out = ArrayList<SidecarExportEntry>(byUnitId.size)
        for ((uid, meta) in byUnitId) {
            if (meta.isEmpty()) continue
            out.add(
                SidecarExportEntry(
                    unitId = uid,
                    tags = meta.tags?.sorted().orEmpty(),
                    neutralGroup = meta.neutralGroup,
                    firedDamageThresholds = meta.firedDamageThresholds?.sorted().orEmpty(),
                ),
            )
        }
        out.sortBy { it.unitId }
        return out
    }

    fun fork(): UnitScriptSidecar {
        if (byUnitId.isEmpty()) return EMPTY
        val copy = UnitScriptSidecar()
        for ((uid, meta) in byUnitId) {
            copy.byUnitId[uid] = meta.copyDeep()
        }
        for ((group, members) in neutralGroupIndex) {
            copy.neutralGroupIndex[group] = LinkedHashSet(members)
        }
        return copy
    }

    companion object {
        val EMPTY: UnitScriptSidecar = UnitScriptSidecar(readOnlyEmpty = true)
    }
}

/**
 * Live-evaluated dynamic protection predicate for `WorldPrimitives` `remove` (`ADR-031` / `ENG-P040-001`).
 * Never blocks combat death or explicit `destroy`.
 */
data class RemoveProtectionPredicate(
    val owner: String? = null,
    val team: String? = null,
    val typeId: String? = null,
    val tag: String? = null,
) {
    init {
        require(owner != null || team != null || typeId != null || tag != null) {
            "RemoveProtectionPredicate requires at least one criterion"
        }
    }

    internal fun matches(
        unit: MutableUnit,
        players: List<Player>,
        sidecar: UnitScriptSidecar,
    ): Boolean {
        if (owner != null && unit.ownerPlayerId != owner) return false
        if (team != null && CombatTargetQuery.teamId(unit, players) != team) return false
        if (typeId != null && unit.typeId != typeId) return false
        if (tag != null && !sidecar.hasTag(unit.unitId, tag)) return false
        return true
    }
}

/**
 * Ordered collection of match-level dynamic `protect_remove` predicates stored on [StepState].
 */
internal class RemoveProtectionRules private constructor(
    private val readOnlyEmpty: Boolean,
) {
    constructor() : this(readOnlyEmpty = false)

    private val predicates = LinkedHashSet<RemoveProtectionPredicate>()

    fun isEmpty(): Boolean = predicates.isEmpty()

    fun all(): List<RemoveProtectionPredicate> =
        if (predicates.isEmpty()) emptyList() else Collections.unmodifiableList(ArrayList(predicates))

    fun add(predicate: RemoveProtectionPredicate): Boolean {
        check(!readOnlyEmpty) { "Cannot mutate EMPTY RemoveProtectionRules" }
        return predicates.add(predicate)
    }

    fun clear(matching: RemoveProtectionPredicate? = null): Int {
        check(!readOnlyEmpty) { "Cannot mutate EMPTY RemoveProtectionRules" }
        if (matching == null) {
            val count = predicates.size
            predicates.clear()
            return count
        }
        return if (predicates.remove(matching)) 1 else 0
    }

    fun isProtected(
        unit: MutableUnit,
        players: List<Player>,
        sidecar: UnitScriptSidecar,
    ): Boolean {
        if (predicates.isEmpty()) return false
        for (predicate in predicates) {
            if (predicate.matches(unit, players, sidecar)) return true
        }
        return false
    }

    fun fork(): RemoveProtectionRules {
        if (predicates.isEmpty()) return EMPTY
        val copy = RemoveProtectionRules()
        copy.predicates.addAll(predicates)
        return copy
    }

    companion object {
        val EMPTY: RemoveProtectionRules = RemoveProtectionRules(readOnlyEmpty = true)
    }
}
