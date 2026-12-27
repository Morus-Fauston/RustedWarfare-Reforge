package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.WorldSpatialIndex
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.runtime.CandidateStep
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit

internal val MutableUnit.ignoresContacts get() = definition.rules?.ghost == true

/** A contact-only view. Visibility, weapons and area effects always query the complete world. */
internal class ModCollisionProjection(private val context: SimulationContext) {
    private var projected: WorldSpatialIndex? = null
    private var shifts: UnitContact.Translations? = null
    private var individual: WorldSpatialIndex? = null
    val index get() = individual ?: projected ?: context.spatialIndex

    fun begin(units: List<MutableUnit>, candidate: CandidateStep) {
        end()
        if (candidate.state.modBus == null || units.none { it.ignoresContacts }) return
        projected = build(units.filterNot { it.ignoresContacts })
        shifts = translationsFor(candidate, index)
    }

    private fun build(units: List<MutableUnit>) = WorldSpatialIndex().also {
        it.forceStrictHardHull = context.spatialIndex.forceStrictHardHull
        it.teamByPlayerId = context.spatialIndex.teamByPlayerId
        it.syncAll(units)
        it.beginStep(canDisplace = context::canDisplaceInContact)
    }

    private fun translationsFor(candidate: CandidateStep, view: WorldSpatialIndex) = candidate.translations.let {
        UnitContact.Translations(it.delta, view, it.isSeparatingBirth, it.containsAdjustedSlots, it.movePending)
    }

    fun translations(candidate: CandidateStep) = shifts ?: candidate.translations
    fun movers(units: Collection<MutableUnit>) = if (projected == null) units else units.filterNot { it.ignoresContacts }

    fun enter(unit: MutableUnit, candidate: CandidateStep): UnitContact.Translations {
        if (!unit.ignoresContacts) return translations(candidate)
        val isolated = build(listOf(unit))
        individual = isolated
        return translationsFor(candidate, isolated)
    }

    fun sync(unit: MutableUnit) {
        if (projected == null && individual == null) return
        context.spatialIndex.relocate(unit)
        for (id in unit.attachmentIds.values) context.units[id]?.let(context.spatialIndex::relocate)
    }

    fun leave(unit: MutableUnit) {
        sync(unit)
        individual = null
    }

    fun end() {
        individual = null
        projected = null
        shifts = null
    }
}
