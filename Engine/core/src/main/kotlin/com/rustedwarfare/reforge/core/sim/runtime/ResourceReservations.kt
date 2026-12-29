package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.Scenario

internal fun StepState.rewardBuilder(input: Scenario, builder: MutableUnit, type: String) {
    val amounts = builder.definition.buildOptions[type]?.reward ?: return
    if (amounts.isNotEmpty()) ModActionExecutor(this,input,modBus ?: ModEventActionBus()).reward(builder,amounts)
}

/** Retire disappearing local accounts while their schema and limits are still available. */
internal fun StepState.releaseMissingAccounts(unit: MutableUnit, target: UnitDefinition) {
    val overlay = slots.overlay(unit) ?: return
    if (overlay.reserved.isEmpty()) return
    val local = unit.definition.customSchema.local
    val next = target.customSchema.local
    overlay.reserved = overlay.reserved.filter { (name,amount) ->
        val sameScope = (name in local) == (name in next)
        if (!sameScope) adjustReservation(unit,name,balance(unit,name) + amount)
        sameScope
    }
}

/** Reconcile only the net change. Releasing and re-borrowing independently would lose funds at the cap. */
internal fun StepState.reserveResources(unit: MutableUnit) {
    val policy = unit.definition.rules?.balances
    val prior = slots.overlay(unit)?.reserved.orEmpty()
    if (prior.isEmpty() && (policy == null || policy.alive.isEmpty() && policy.built.isEmpty())) return
    if (!unit.alive || unit.reclaimed) return
    val wanted = policy?.alive.orEmpty().toMutableMap()
    if (unit.constructionProgress < 1f) for ((key,cost) in policy?.built.orEmpty())
        wanted[key] = (wanted[key] ?: 0.0) + cost
    val paid = linkedMapOf<String,Double>()
    for (key in prior.keys + wanted.keys) {
        val old = prior[key] ?: 0.0
        val target = wanted[key] ?: 0.0
        val before = balance(unit,key)
        if (old != target) adjustReservation(unit,key,before + (old - target))
        val effective = (old + (before - balance(unit,key))).coerceIn(minOf(target,0.0),maxOf(target,0.0))
        if (effective != 0.0) paid[key] = effective
    }
    slots.edit(unit).reserved = paid
}

private fun StepState.adjustReservation(unit: MutableUnit, key: String, amount: Double) {
    val value = amount.coerceIn(-Double.MAX_VALUE,Double.MAX_VALUE)
    when (key) {
        "credits" -> productionLedger = productionLedger?.setModCredits(unit.ownerPlayerId,value)
        in unit.definition.customSchema.local -> slots.setLocal(unit,key,value)
        in customResources -> setGlobal(unit.ownerPlayerId,key,value)
    }
}

internal fun StepState.returnResources(unit: MutableUnit) {
    val overlay = slots.overlay(unit) ?: return
    for ((key,cost) in overlay.reserved) adjustReservation(unit,key,balance(unit,key) + cost)
    overlay.reserved = emptyMap()
}

internal fun StepState.releaseUnitSlot(unit: MutableUnit) {
    scriptEdges?.release(this, unit)
    returnResources(unit)
    slots.release(unit)
}
