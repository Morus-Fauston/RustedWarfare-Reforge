package com.rustedwarfare.reforge.core.sim.runtime

/** Mirror forkCopy into a private lane. Only point defense is itself a mutable component. */
internal fun SpecialSystemsRuntime.overwriteFrom(source: SpecialSystemsRuntime, epoch: Long): SpecialSystemsRuntime {
    productionOrigin = source.productionOrigin
    scoutOrigin = source.scoutOrigin
    carriedBy = source.carriedBy
    transportState = source.transportState
    transportExit = source.transportExit
    nativeTransportPlacement = source.nativeTransportPlacement
    customActionState = source.customActionState
    ordnance = source.ordnance
    shield = source.shield
    shieldDisplayDamage = source.shieldDisplayDamage
    energy = source.energy
    energyRecharging = source.energyRecharging
    mechState = source.mechState
    destroyedWithoutHealth = source.destroyedWithoutHealth
    immortalTarget = source.immortalTarget
    exhibitionPedestal = source.exhibitionPedestal
    pacifistShowcase = source.pacifistShowcase
    exhibitionHoldPosition = source.exhibitionHoldPosition
    exhibitionKeepAlive = source.exhibitionKeepAlive
    effectiveStats = source.effectiveStats
    pointDefense = source.pointDefense?.let { from ->
        val target = pointDefense
        if (target == null || target === from) from.copy() else {
            target.energy = from.energy
            target.exhausted = from.exhausted
            target
        }
    }
    ownerEpoch = epoch
    return this
}
