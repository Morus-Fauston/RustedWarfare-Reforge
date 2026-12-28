package com.rustedwarfare.reforge.core.sim.combat
import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NamedWeaponDefinition
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.WeaponCondition
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/** Queries current candidate objects in gameplay order; no position or membership survives a call. */
internal object CombatTargetQuery {
    fun isFlying(target: MutableUnit): Boolean = UnitLocomotion.isFlying(target)

    fun isUnderwater(target: MutableUnit, height: Double = target.height): Boolean =
        UnitLocomotion.isUnderwater(target, height)

    fun isUnderwater(definition: UnitDefinition, height: Double): Boolean =
        UnitLocomotion.isUnderwater(definition, height)

    /** Physical flying takes precedence; negative ordinary heights do not grant underwater capability. */
    fun weaponAllows(target: MutableUnit, weapon: NamedWeaponDefinition): Boolean = when {
        isFlying(target) -> weapon.canAttackFlyingUnits
        isUnderwater(target) -> weapon.canAttackUnderwaterUnits
        else -> weapon.canAttackLandUnits
    }

    fun conditionAllows(actor: MutableUnit, target: MutableUnit, weapon: NamedWeaponDefinition, map: MapDefinition): Boolean =
        allows(actor, weapon.condition, map) &&
            (isFlying(target) || isUnderwater(target) || allows(actor, weapon.landCondition, map))

    private fun allows(actor: MutableUnit, condition: WeaponCondition?, map: MapDefinition): Boolean =
        when (condition) {
            null -> true
            WeaponCondition.NOT_FLYING -> !isFlying(actor)
            WeaponCondition.OVER_WATER -> map.isOverWater(
                (actor.position.x.toFloat() / map.tileWidth).toInt(), (actor.position.y.toFloat() / map.tileHeight).toInt())
            WeaponCondition.SOURCE_FLAG_ZERO_CLEAR -> !actor.definition.initialWeaponFlagZero
            WeaponCondition.SUBMERGED -> UnitLocomotion.isSubmerged(actor)
            WeaponCondition.NOT_SUBMERGED -> !UnitLocomotion.isSubmerged(actor)
        }

    /** Common target category envelope for manual intent and gameplay candidate selection. */
    fun allowed(weapon: NamedWeaponDefinition, target: MutableUnit, slots: UnitSlots?): Boolean {
        val rules = weapon.firing ?: return true
        fun has(tag: String) = slots?.hasTag(target, tag) ?: (tag in target.definition.customSchema.tags ||
            tag in target.definition.initialActionTags)
        return (rules.include.isEmpty() || rules.include.any { has(it) }) && rules.exclude.none { has(it) }
    }

    fun tagsAllow(actor: MutableUnit, target: MutableUnit, slots: UnitSlots?, manual: Boolean = false): Boolean {
        if (!manual && target.effectiveStats?.traits?.untargetable == true && actor.attackCommand?.targetUnitId != target.unitId) return false
        val policy = target.attachment?.slot?.policy
        if (policy?.untargetable == true || target.definition.movement.untargetable || actor.attachment?.slot?.policy?.canAttack == false) return false
        val weapons = actor.definition.combat?.namedWeapons?.ordered
        if (weapons != null && weapons.any { it.firing != null } &&
            weapons.none { it.canShoot && allowed(it, target, slots) }) return false
        val tags = target.definition.rules?.attackers
        return tags.isNullOrEmpty() || tags.any {
            slots?.hasTag(actor, it) ?: (it in actor.definition.customSchema.tags || it in actor.definition.initialActionTags)
        }
    }

    fun canAttackAirCategory(actor: MutableUnit, target: MutableUnit, map: MapDefinition, slots: UnitSlots? = null, manual: Boolean = false): Boolean {
        if (!tagsAllow(actor, target, slots, manual)) return false
        if (target.attachment?.slot?.policy?.attackable == false || target.carriedBy != null || target.definition.attachmentModule?.empty == true) return false
        if (actor.definition.attachmentLayout?.generic == false) return !isUnderwater(target)
        if (actor.attachment != null && actor.attachment?.slot?.policy == null) return actor.definition.combat?.namedWeapons?.ordered?.any {
            it.canShoot && weaponAllows(target, it)
        } == true
        if (actor.definition.maintenance == com.rustedwarfare.reforge.core.content.MaintenanceProfile.MECH_ENGINEER)
            return isFlying(target)
        if (actor.definition.afterburn != null && actor.definition.combat?.projectile?.beam != null) return isFlying(target)
        if (actor.definition.transport == com.rustedwarfare.reforge.core.content.TransportProfile.NAUTILUS_SUBMERGED) {
            val sub = actor.definition.movement.type == MovementType.WATER
            if (isFlying(target)) return !sub
            if (isUnderwater(target)) return sub
            return !sub || target.height <= 2.0 && map.isOverWater(
                (target.position.x.toFloat() / map.tileWidth).toInt(), (target.position.y.toFloat() / map.tileHeight).toInt())
        }
        if (SubmarineMotion.isSubmersible(actor.definition) || actor.amphibiousState != null) {
            val submerged = UnitLocomotion.isSubmerged(actor)
            val categoryAllowed = when {
                isFlying(target) -> !submerged
                isUnderwater(target) -> submerged || (actor.definition.submarine == null && actor.amphibiousState == null)
                else -> !submerged || target.height <= 2.0 && map.isOverWater(
                    (target.position.x / map.tileWidth).toInt(), (target.position.y / map.tileHeight).toInt())
            }
            if (!categoryAllowed) return false
            val catalog = actor.definition.combat?.namedWeapons
            if (actor.definition.submarine == null && actor.amphibiousState == null && catalog != null) {
                return catalog.ordered.any { it.canShoot && weaponAllows(target, it) && conditionAllows(actor, target, it, map) }
            }
            return true
        }
        // Preserve surface intent and non-shooting parent tracking; only the explicit special
        // categories require an actor-wide shooting capability before per-weapon qualification.
        val catalog = actor.definition.combat?.namedWeapons ?: return !isFlying(target) && !isUnderwater(target)
        if (target.definition.movement.type != MovementType.AIR && !isUnderwater(target) &&
            catalog.ordered.none { it.condition != null || it.landCondition != null }) return true
        return catalog.ordered.any { it.canShoot && weaponAllows(target, it) && conditionAllows(actor, target, it, map) }
    }

    fun teamId(ownerPlayerId: String, players: List<Player>): String? {
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(ownerPlayerId)) return null
        for (i in 0 until players.size) {
            val p = players[i]
            if (p.playerId == ownerPlayerId) return p.teamId
        }
        throw NoSuchElementException("Unknown player '$ownerPlayerId'")
    }

    fun teamId(unit: MutableUnit, players: List<Player>): String? {
        if (unit.ownerTeamResolved) return unit.ownerTeamId
        val resolved = teamId(unit.ownerPlayerId, players)
        unit.ownerTeamId = resolved
        unit.ownerTeamResolved = true
        return resolved
    }

    fun isEnemy(actor: MutableUnit, target: MutableUnit, players: List<Player>): Boolean {
        if (!target.alive || target.attachment?.slot?.policy?.attackable == false || target.carriedBy != null || target.health == null) return false
        if (target.ownerPlayerId == actor.ownerPlayerId) return false
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(actor.ownerPlayerId)) return false
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(actor.ownerPlayerId)) {
            return !com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(target.ownerPlayerId)
        }
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(target.ownerPlayerId)) return true
        val actorTeam = teamId(actor, players) ?: return true
        return teamId(target, players) != actorTeam
    }

    fun isEnemy(owner: String, target: MutableUnit, players: List<Player>): Boolean {
        if (!target.alive || target.attachment?.slot?.policy?.attackable == false || target.carriedBy != null || target.health == null) return false
        if (target.ownerPlayerId == owner) return false
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(owner)) return false
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(owner)) {
            return !com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(target.ownerPlayerId)
        }
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(target.ownerPlayerId)) return true
        val team = teamId(owner, players) ?: return true
        return teamId(target, players) != team
    }

    private fun isEnemy(owner: String, team: String?, target: MutableUnit, players: List<Player>): Boolean {
        if (!target.alive || target.attachment?.slot?.policy?.attackable == false || target.carriedBy != null || target.health == null || target.ownerPlayerId == owner) return false
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(owner)) return false
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isHostile(owner)) {
            return !com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(target.ownerPlayerId)
        }
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(target.ownerPlayerId)) return true
        return team == null || teamId(target, players) != team
    }

    fun isVisibleInVision(
        target: MutableUnit,
        map: MapDefinition,
        vision: VisionSnapshot?,
    ): Boolean {
        if (PlayableZoneRuntime.isUnitDormant(target, map)) return false
        if (vision == null) return true
        val pos = Transport.queryPosition(target.position, target.nativeTransportPlacement, map)
        val width = map.widthTiles.toDouble() * map.tileWidth
        val height = map.heightTiles.toDouble() * map.tileHeight
        if (!MapBounds.contains(width, height, pos, 0.0)) return false
        return vision.contains(
            MapBounds.cell(pos.x, map.tileWidth, map.widthTiles),
            MapBounds.cell(pos.y, map.tileHeight, map.heightTiles),
        )
    }

    fun canEngageTarget(
        actor: MutableUnit,
        target: MutableUnit,
        players: List<Player>,
        map: MapDefinition,
        vision: VisionSnapshot? = null,
        slots: UnitSlots? = null,
        manual: Boolean = false,
    ): Boolean = isEnemy(actor, target, players) &&
        isVisibleInVision(target, map, vision) &&
        canAttackAirCategory(actor, target, map, slots, manual)

    fun filterWeaponCandidates(
        actor: MutableUnit,
        candidates: List<MutableUnit>,
        patrol: Boolean,
        vision: VisionSnapshot?,
        map: MapDefinition,
    ): List<MutableUnit> {
        if (patrol && actor.primaryCombatTargetId == null) return emptyList()
        if (vision == null && (map.playableZoneMask == null || map.playableZoneMask.isFullOpen)) return candidates
        return candidates.filter { candidate -> isVisibleInVision(candidate, map, vision) }
    }

    fun nearestEnemy(
        actor: MutableUnit,
        candidates: Collection<MutableUnit>,
        players: List<Player>,
        map: MapDefinition,
        distanceSquared: (Position, Position) -> Double = ScreenPlane::distanceSquared,
        vision: VisionSnapshot? = null,
    ): MutableUnit? {
        actor.definition.combat ?: return null
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(actor.ownerPlayerId)) return null
        val team = teamId(actor, players)
        val range = UnitCombat.range(actor)
        if (range <= 0.0) return null
        val rangeSquared = range * range
        var chosen: MutableUnit? = null
        var chosenDistance = 0.0
        var chosenArmed = false
        for (candidate in candidates) {
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(candidate.ownerPlayerId)) continue
            if (!isEnemy(actor.ownerPlayerId, team, candidate, players) ||
                !isVisibleInVision(candidate, map, vision) ||
                !canAttackAirCategory(actor, candidate, map)
            ) continue
            val distance = distanceSquared(actor.position, candidate.position)
            if (!(distance < rangeSquared)) continue
            val armed = candidate.definition.combat != null
            if (chosen == null || (armed && !chosenArmed) ||
                (armed == chosenArmed && distance.compareTo(chosenDistance) < 0)) {
                chosen = candidate
                chosenDistance = distance
                chosenArmed = armed
            }
        }
        return chosen
    }

    /**
     * Zero-allocation exact equivalent of `nearestEnemy(actor, spatialIndex.queryAllLayersCenterBox(...), ...)`
     * breaking exact distance ties by ascending `updateKey` (matching stable combat order).
     */
    fun nearestEnemyInSpatialIndex(
        actor: MutableUnit,
        spatialIndex: WorldSpatialIndex,
        players: List<Player>,
        map: MapDefinition,
        vision: VisionSnapshot? = null,
        slots: UnitSlots? = null,
    ): MutableUnit? {
        actor.definition.combat ?: return null
        val actorOwner = actor.ownerPlayerId
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(actorOwner)) return null
        val actorTeam = teamId(actor, players)
        val range = UnitCombat.range(actor)
        if (range <= 0.0) return null
        val rangeSquared = range * range
        var chosen: MutableUnit? = null
        var chosenDistance = 0.0
        var chosenArmed = false
        spatialIndex.forEachInAllLayersCenterBoxUnordered(actor.position, range + 1e-6) { candidate ->
            if (!candidate.alive || candidate.carriedBy != null || candidate.health == null) return@forEachInAllLayersCenterBoxUnordered
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(candidate.ownerPlayerId)) return@forEachInAllLayersCenterBoxUnordered
            if (!isEnemy(actorOwner, actorTeam, candidate, players)) return@forEachInAllLayersCenterBoxUnordered
            val distance = ScreenPlane.distanceSquared(actor.position, candidate.position)
            if (!(distance < rangeSquared)) return@forEachInAllLayersCenterBoxUnordered
            if (!isVisibleInVision(candidate, map, vision)) return@forEachInAllLayersCenterBoxUnordered
            if (!canAttackAirCategory(actor, candidate, map, slots)) return@forEachInAllLayersCenterBoxUnordered
            val armed = candidate.definition.combat != null
            val curChosen = chosen
            val better = if (curChosen == null) {
                true
            } else if (armed != chosenArmed) {
                armed
            } else {
                val cmp = distance.compareTo(chosenDistance)
                cmp < 0 || (cmp == 0 && candidate.updateKey < curChosen.updateKey)
            }
            if (better) {
                chosen = candidate
                chosenDistance = distance
                chosenArmed = armed
            }
        }
        return chosen
    }

    fun patrolEnemy(actor: MutableUnit, candidates: Collection<MutableUnit>, players: List<Player>,
                    visible: (String, Position) -> Boolean, map: MapDefinition): MutableUnit? {
        val weapon = actor.definition.combat ?: return null
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(actor.ownerPlayerId)) return null
        val team = teamId(actor, players)
        if (UnitCombat.range(actor) <= 0.0) return null
        val range = maxOf(UnitCombat.range(actor).toFloat() + 110f, 190f)
        var anyDistance = range * range + 1f
        var armedDistance = anyDistance
        var any: MutableUnit? = null
        var armed: MutableUnit? = null
        for (candidate in candidates) {
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(candidate.ownerPlayerId)) continue
            if (PlayableZoneRuntime.isUnitDormant(candidate, map) ||
                !isEnemy(actor.ownerPlayerId, team, candidate, players) || !canAttackAirCategory(actor, candidate, map) ||
                !visible(actor.ownerPlayerId, candidate.position) ||
                !(kotlin.math.abs(actor.position.x.toFloat() - candidate.position.x.toFloat()) <= range) ||
                !(kotlin.math.abs(actor.position.y.toFloat() - candidate.position.y.toFloat()) <= range)) continue
            val distance = patrolDistanceSquared(actor, candidate)
            if (distance < anyDistance) { anyDistance = distance; any = candidate }
            val combat = candidate.definition.combat
            if (combat != null && UnitCombat.range(candidate) > 0.0 &&
                (combat.projectile.directDamage > 0.0 || (combat.projectile.ground?.areaDamage ?: 0f) > 0f) &&
                distance < armedDistance) {
                armedDistance = distance
                armed = candidate
            }
        }
        val attackRange = UnitCombat.range(actor).toFloat()
        return if (armed == null || armedDistance >= attackRange * attackRange) any else armed
    }

    /**
     * Zero-allocation exact equivalent of `patrolEnemy(actor, spatialIndex.queryAllLayersCenterBox(...), ...)`
     * breaking exact float distance ties by ascending `updateKey` (matching stable combat order).
     */
    fun patrolEnemyInSpatialIndex(
        actor: MutableUnit,
        spatialIndex: WorldSpatialIndex,
        players: List<Player>,
        map: MapDefinition,
        vision: VisionSnapshot?,
        slots: UnitSlots? = null,
    ): MutableUnit? {
        actor.definition.combat ?: return null
        val actorOwner = actor.ownerPlayerId
        if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(actorOwner)) return null
        val actorTeam = teamId(actor, players)
        if (UnitCombat.range(actor) <= 0.0) return null
        val range = maxOf(UnitCombat.range(actor).toFloat() + 110f, 190f)
        val searchRange = range.toDouble() + 1.0
        var anyDistance = range * range + 1f
        var armedDistance = anyDistance
        var any: MutableUnit? = null
        var armed: MutableUnit? = null
        val actorX = actor.position.x.toFloat()
        val actorY = actor.position.y.toFloat()
        val mapWorldWidth = map.widthTiles.toDouble() * map.tileWidth
        val mapWorldHeight = map.heightTiles.toDouble() * map.tileHeight
        spatialIndex.forEachInAllLayersCenterBoxUnordered(actor.position, searchRange) { candidate ->
            if (!candidate.alive || candidate.carriedBy != null || candidate.health == null) return@forEachInAllLayersCenterBoxUnordered
            if (com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isPassive(candidate.ownerPlayerId)) return@forEachInAllLayersCenterBoxUnordered
            if (!isEnemy(actorOwner, actorTeam, candidate, players)) return@forEachInAllLayersCenterBoxUnordered
            if (!canAttackAirCategory(actor, candidate, map, slots)) return@forEachInAllLayersCenterBoxUnordered
            if (vision != null) {
                val cPos = candidate.position
                if (!MapBounds.contains(mapWorldWidth, mapWorldHeight, cPos, 0.0) ||
                    !vision.contains(
                        MapBounds.cell(cPos.x, map.tileWidth, map.widthTiles),
                        MapBounds.cell(cPos.y, map.tileHeight, map.heightTiles),
                    )
                ) return@forEachInAllLayersCenterBoxUnordered
            }
            val dx = actorX - candidate.position.x.toFloat()
            val dy = actorY - candidate.position.y.toFloat()
            if (!(kotlin.math.abs(dx) <= range) || !(kotlin.math.abs(dy) <= range)) return@forEachInAllLayersCenterBoxUnordered
            val distance = dx * dx + dy * dy
            val curAny = any
            if (distance < anyDistance || (distance == anyDistance && curAny != null && candidate.updateKey < curAny.updateKey)) {
                anyDistance = distance
                any = candidate
            }
            val combat = candidate.definition.combat
            if (combat != null && UnitCombat.range(candidate) > 0.0 &&
                (combat.projectile.directDamage > 0.0 || (combat.projectile.ground?.areaDamage ?: 0f) > 0f)
            ) {
                val curArmed = armed
                if (distance < armedDistance || (distance == armedDistance && curArmed != null && candidate.updateKey < curArmed.updateKey)) {
                    armedDistance = distance
                    armed = candidate
                }
            }
        }
        val attackRange = UnitCombat.range(actor).toFloat()
        return if (armed == null || armedDistance >= attackRange * attackRange) any else armed
    }

    fun patrolDistanceSquared(actor: MutableUnit, target: MutableUnit): Float {
        val x = actor.position.x.toFloat() - target.position.x.toFloat()
        val y = actor.position.y.toFloat() - target.position.y.toFloat()
        return x * x + y * y
    }
}
