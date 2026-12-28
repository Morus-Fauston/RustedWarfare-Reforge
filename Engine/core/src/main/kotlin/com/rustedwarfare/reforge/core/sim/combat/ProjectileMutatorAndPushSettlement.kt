package com.rustedwarfare.reforge.core.sim.combat

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

internal class ProjectileMutatorAndPushSettlement(private val runtime: StepRuntimeAccess, private val combat: CombatSimulation) {
    private val state get() = runtime.currentStepState

    fun deliver(shot: MutableProjectile, source: MutableUnit, target: MutableUnit?, pos: Position, effects: ImpactEffects) {
        val input = runtime.currentScenario ?: return
        if (effects.unload > 0 && source.alive && PlayableZoneRuntime.isPositionPlayable(pos, input.map)) {
            val cargo = source.transportState?.passengerIds.orEmpty()
            for (id in cargo.takeLast(effects.unload).asReversed())
                Transport.releaseNow(state,source,state.units.getValue(id),input.map,at=pos)
            UnitAttachments.bindCargo(state,source,input.map)
        }
        if (!effects.convert || target == null || !target.alive || target.deathPending || target.attachment != null ||
            target.carriedBy != null || target.exhibitionPedestal || target.health == null ||
            PlayableZoneRuntime.isUnitDormant(target,state.units,input.map)) return
        val rules = target.definition.rules
        if (rules?.immune == true || rules != null && rules.attackers.isNotEmpty() &&
            rules.attackers.none { state.slots.hasTag(source, it) }) return
        val owner = shot.sourceOwnerId ?: source.ownerPlayerId
        if (owner != target.ownerPlayerId)
            NeutralSeats.applyOwnerChangeInState(state,state,target,owner,input.players,input,true)
    }

    fun follow(shot: MutableProjectile) {
        val anchor = shot.damageModifiers.parentAnchor ?: return
        val source = state.units[shot.sourceUnitId]?.takeIf { it.alive } ?: return
        val at = source.position
        if (at == anchor) return
        shot.position = Position(shot.position.x + (at.x - anchor.x), shot.position.y + (at.y - anchor.y))
        shot.damageModifiers = shot.damageModifiers.copy(parentAnchor = at)
    }

    fun search(shot: MutableProjectile, rules: FlightRules, delta: Double) {
        if (shot.ground != null || shot.hitApplied) return
        val dead = state.projectileTarget(shot)?.alive != true
        val death = dead && shot.retargetOnDeath
        if (!death && (!rules.search || !dead && shot.age > 0 && rules.interval > 0 &&
                StrictMath.floor(shot.age / rules.interval) == StrictMath.floor((shot.age - delta) / rules.interval))) return
        val source = state.units[shot.sourceUnitId] ?: return
        val input = runtime.currentScenario ?: return
        val range = if (death) rules.deathRange else rules.range
        val offset = ScreenPlane.displacement(shot.heading, if (death) rules.deathLead else rules.lead)
        val center = Position(shot.position.x + offset.x, shot.position.y + offset.y)
        val weapon = source.definition.combat?.namedWeapons?.byName?.get(shot.sourceWeaponName)
        var best = range * range
        var chosen: MutableUnit? = null
        for (unit in state.units.values) {
            val distance = ScreenPlane.distanceSquared(center, unit.position)
            if (distance > best || distance == best && unit.unitId >= (chosen?.unitId ?: "")) continue
            if (!unit.alive || unit.health == null || unit.carriedBy != null ||
                !CombatTargetQuery.isEnemy(shot.sourceOwnerId ?: source.ownerPlayerId, unit, input.players) ||
                !CombatTargetQuery.canAttackAirCategory(source, unit, input.map, state.slots) ||
                PlayableZoneRuntime.isUnitDormant(unit, state.units, input.map)) continue
            if (weapon != null && (!CombatTargetQuery.allowed(weapon, unit, state.slots) ||
                    !NamedWeaponRuntime.qualifies(source, unit, weapon, input.players, input.map, false))) continue
            if (!death && rules.only.isNotEmpty() && rules.only.none { state.slots.hasTag(unit, it) }) continue
            best = distance
            chosen = unit
        }
        chosen?.let { shot.targetUnitId = it.unitId }
    }

    fun splash(shot: MutableProjectile, point: Position, height: Double, damage: Float, radius: Float,
               hit: (MutableUnit, Double) -> Unit) {
        val flight = checkNotNull(shot.damageModifiers.effects).flight
        val owner = shot.sourceOwnerId ?: state.units[shot.sourceUnitId]?.ownerPlayerId ?: return
        val input = checkNotNull(runtime.currentScenario)
        val team = combat.teamsByPlayer(input.players)[owner]
        val victims = ArrayList<MutableUnit>()
        for (unit in state.units.values) {
            if (!unit.alive || unit.carriedBy != null || unit.health == null || unit.ownerPlayerId == owner ||
                team != null && combat.teamsByPlayer(input.players)[unit.ownerPlayerId] == team ||
                PlayableZoneRuntime.isUnitDormant(unit, state.units, input.map)) continue
            if (unit.height < -5 && height >= -2 && !flight.underwater) continue
            if (!flight.airLand && CombatTargetQuery.isFlying(unit) != (height >= 5) &&
                !(flight.underwater && unit.height < -5)) continue
            val reach = radius + if (flight.edge) unit.definition.radius else 0.0
            if (ScreenPlane.distanceSquared(point, unit.position) <= reach * reach) victims.add(unit)
        }
        combat.targetOrder.sort(victims)
        for (unit in victims) {
            if (!unit.alive) continue
            val distance = StrictMath.sqrt(ScreenPlane.distanceSquared(point, unit.position))
            val edge = if (flight.edge) maxOf(0.0, distance - unit.definition.radius) else distance
            val scale = if (flight.full || radius == 0f) 1.0 else (1.1 - edge / radius).coerceIn(0.0, 1.0)
            hit(unit, damage * scale)
        }
    }

    fun modify(shot: MutableProjectile, target: MutableUnit, damage: Double, area: Boolean, point: Position): Double {
        val rules = shot.damageModifiers.effects?.flight ?: return damage
        if (!target.alive || target.deathPending || target.exhibitionPedestal || target.definition.rules?.immune == true ||
            target.attachment?.slot?.policy?.attackable == false) return damage
        var amount = damage
        for (mutation in rules.mutators) {
            if (mutation.include.isNotEmpty() && mutation.include.none { state.slots.hasTag(target, it) } ||
                mutation.exclude.any { state.slots.hasTag(target, it) }) continue
            amount *= if (area) mutation.area else mutation.direct
            for ((key, delta) in if (area) mutation.areaResources else mutation.directResources) grant(shot, target, key, delta)
            mutation.effect?.let { shot.appearance = shot.appearance.copy(name = "effect:$it", largeHitEffect = true) }
        }
        if (area || shot.splash == null) push(shot, target, rules, if (area) point else null)
        return amount
    }

    private fun grant(shot: MutableProjectile, unit: MutableUnit, key: String, delta: Double) {
        val slots = state.slots
        val value = state.balance(unit, key) + delta
        when (key) {
            "hp" -> if (unit.alive && unit.health != null) {
                if (delta < 0) combat.applyPrimitiveDamage(unit, -delta, shot.sourceOwnerId, sourceId = shot.sourceUnitId)
                else unit.health = minOf(checkNotNull(slots.maxHp(unit)), value)
            }
            "credits" -> state.productionLedger = state.productionLedger?.setModCredits(unit.ownerPlayerId, value)
            "shield" -> unit.shield = value.toFloat().coerceIn(0f,
                slots.overlay(unit)?.stats?.maxShield?.toFloat() ?: unit.definition.shield?.maximum ?: 0f)
            "energy" -> unit.energy = value.toFloat().coerceIn(0f, unit.definition.energyCapacity)
            "ammo" -> if (unit.usesOrdnance()) unit.ordnance = unit.ordnance.copy(ammo=value.toInt().coerceAtLeast(0))
                else slots.edit(unit).progress.ammo = value.coerceAtLeast(0.0)
            in unit.definition.customSchema.local -> slots.setLocal(unit, key, value)
            in state.customResources -> state.setGlobal(unit.ownerPlayerId, key, value)
        }
    }

    private fun push(shot: MutableProjectile, unit: MutableUnit, rules: FlightRules, center: Position?) {
        if (rules.velocity == 0.0 && rules.force == 0.0 || !unit.alive || unit.attachment != null ||
            unit.carriedBy != null || unit.definition.building != null || unit.definition.movement.type == MovementType.NONE) return
        val base = checkNotNull(runtime.currentScenario).map
        val map = state.buildingTerrain?.collisionMap ?: base
        val start = unit.position
        val dir = if (center == null || center == start) shot.heading else ScreenPlane.desired(center, start)
        val impulse = rules.velocity + rules.force / maxOf(1.0,unit.definition.mass ?: 1.0)
        val bound = maxOf(map.tileWidth.toDouble() * map.widthTiles, map.tileHeight.toDouble() * map.heightTiles) * 2
        val shift = ScreenPlane.displacement(dir, impulse.coerceIn(-bound,bound))
        val type = UnitLocomotion.movement(unit).type
        fun at(t: Double) = Position(start.x + shift.x * t, start.y + shift.y * t)
        val blocking = map.blockingFor(type)
        val col = MapBounds.cell(start.x, map.tileWidth, map.widthTiles)
        val row = MapBounds.cell(start.y, map.tileHeight, map.heightTiles)
        fun segmentClear(p: Position): Boolean {
            val x = MapBounds.cell(p.x, map.tileWidth, map.widthTiles)
            val y = MapBounds.cell(p.y, map.tileHeight, map.heightTiles)
            return !blocking.anyBlocked(minOf(col,x),maxOf(col,x),minOf(row,y),maxOf(row,y)) { c, r ->
                PlanningSegmentClearance.entersCellExact(start,p,c,r,map.tileWidth,map.tileHeight,
                    c == map.widthTiles - 1,r == map.heightTiles - 1)
            }
        }
        fun clear(p: Position) = Transport.containsPosition(unit, map, p) && segmentClear(p) &&
            PlayableZoneRuntime.isPositionPlayable(p, map) && TerrainMotion.resolve(map, start, p, base, type) == p &&
            UnitAttachments.containsAdjustedSlots(state.units, unit, map, p, unit.heading)
        var low = 0.0
        var high = 1.0
        if (clear(at(high))) low = high else repeat(20) {
            val mid = (low + high) / 2
            if (clear(at(mid))) low = mid else high = mid
        }
        if (low > 0) {
            unit.position = at(low)
            state.spatialIndex.relocate(unit)
            combat.expandStepOwnerBounds(unit.ownerPlayerId, unit.position)
        }
    }
}
