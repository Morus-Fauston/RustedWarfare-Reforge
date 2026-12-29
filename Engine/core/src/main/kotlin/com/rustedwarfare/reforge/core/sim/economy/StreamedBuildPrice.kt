package com.rustedwarfare.reforge.core.sim.economy

import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.sim.script.TriggerKind
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.runtime.*

/** Progress is the receipt. Debit a whole slice atomically before publishing any progress. */
internal object StreamedBuildPrice {
    fun settle(state: StepState, ledger: ProductionLedger, owner: String, product: UnitDefinition,
               from: Float, to: Float): ProductionLedger? {
        if (product.streamPrice.isEmpty() || from == to) return ledger
        require(from in 0f..1f && to in 0f..1f)
        var paid = ledger
        val balances = linkedMapOf<String,Double>()
        for ((key,total) in product.streamPrice) {
            val credits = key == "credits"
            fun due(fraction: Float): Double {
                val share = total * fraction
                return if (credits && ledger.preciseBalances == null) StrictMath.ceil(share) else share
            }
            val balance = if (credits) ledger.preciseBalances?.get(owner) ?: ledger.balances[owner]?.toDouble() ?: return null
                else state.global(owner,key)
            val minimum = if (credits) 0.0 else maxOf(0.0,state.customResources.getValue(key).minimum)
            val available = balance + due(from)
            if (to > from && available < due(to) + minimum) return null
            val next = available - due(to)
            if (credits) paid = paid.setModCredits(owner,next) else balances[key] = next
        }
        for ((key,value) in balances) state.setGlobal(owner,key,value)
        return paid
    }

    fun advanceSite(state: StepState, unit: MutableUnit, progress: Float): Boolean {
        if (unit.definition.streamPrice.isNotEmpty()) {
            val ledger = state.productionLedger ?: return false
            state.productionLedger = settle(state,ledger,unit.ownerPlayerId,unit.definition,unit.constructionProgress,progress)
                ?: return false
        }
        if (progress >= 1f && unit.constructionProgress < 1f) state.scriptEdges?.emit(TriggerKind.ON_UNIT_READY, state, unit)
        unit.constructionProgress = progress
        return true
    }

    fun refund(state: StepState, owner: String, product: UnitDefinition, progress: Float) {
        if (product.streamPrice.isEmpty() || progress == 0f) return
        state.productionLedger = checkNotNull(settle(state,checkNotNull(state.productionLedger),owner,product,progress,0f))
    }
}
