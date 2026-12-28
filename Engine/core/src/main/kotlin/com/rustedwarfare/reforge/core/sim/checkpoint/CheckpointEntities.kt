package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

internal fun StateWriter.weaponState(value: MutableCombat) = combatStates.write(value) { writeMutableCombat(it) }
internal fun StateReader.weaponState() = combatStates.read { readMutableCombat() }
internal fun StateWriter.projectile(value: MutableProjectile) = projectiles.write(value) { writeMutableProjectile(it) }
internal fun StateReader.projectile() = projectiles.read { readMutableProjectile() }
internal fun StateWriter.passage(value: PassageEntry) = passages.write(value) { writePassageEntry(it) }
internal fun StateReader.passage() = passages.read { readPassageEntry() }

internal fun StateWriter.writeUnitTaskQueue(queue: UnitTaskQueue) = stream.list(queue.tasks) { writeUnitTask(it) }
internal fun StateReader.readUnitTaskQueue(): UnitTaskQueue {
    val count = stream.int().also { require(it in 0..29) }
    var result = UnitTaskQueue()
    repeat(count) { result = result.append(readUnitTask()) }
    return result
}

internal fun StateWriter.writeNamedWeaponDefinition(weapon: NamedWeaponDefinition) {
    val owner = definitions.values.first { it.combat?.namedWeapons?.ordered?.contains(weapon) == true }
    stream.string(owner.id)
    stream.string(weapon.name)
}

internal fun StateReader.readNamedWeaponDefinition(): NamedWeaponDefinition {
    val weapons = checkNotNull(definitions.getValue(stream.string()).combat?.namedWeapons)
    val name = stream.string()
    return weapons.ordered.single { it.name == name }
}

// Bind immutable child projectile profiles by content identity. No asset path enters the save.
private fun CombatProfile.projectileChain() = sequence {
    yield(projectile)
    for (slot in weaponAssembly.slots) yield(slot.profile.projectile)
}.flatMap { generateSequence(it) { parent -> parent.endOfLife } }

internal fun StateWriter.writeProjectileProfile(value: ProjectileProfile) {
    for (definition in definitions.values) {
        val combat = definition.combat ?: continue
        val index = combat.projectileChain().indexOf(value)
        if (index >= 0) {
            stream.string(definition.id)
            stream.int(index)
            return
        }
    }
    error("Projectile does not belong to the active content")
}

internal fun StateReader.readProjectileProfile() =
    checkNotNull(definitions.getValue(stream.string()).combat).projectileChain().elementAt(stream.int())

internal fun StateWriter.writeEntities(state: StepState) {
    stream.map(state.buildingWork.payments) { id, paid ->
        string(id); string(paid.owner); string(paid.workerId); string(paid.workerType); long(paid.credits)
    }
    stream.list(state.units.values) { writeMutableUnit(it) }
    stream.map(state.slots.attached().filterValues { it.progress != ModProgress() }) { id, overlay ->
        string(id)
        val progress = overlay.progress
        int(progress.flags)
        double(progress.ammo)
        double(progress.age)
        double(progress.memoryTime)
        double(progress.generationTime)
        optional(progress.previousForm) { string(it) }
        int(progress.kills)
    }
    stream.list(state.projectiles) { projectile(it) }
    stream.map(state.activeBeamsBySource) { source, beams ->
        string(source)
        map(beams) { key, value -> string(key); projectile(value) }
    }
    stream.int(state.inFlightNuclearCount)
    stream.list(state.temporaryVision) { writeTemporaryVision(it) }
    stream.list(state.attachedUnitIds) { string(it) }
    stream.boolean(state.hasVisibilityMetadataUnits)
    stream.map(state.wreckDeathSteps) { id, step -> string(id); long(step) }
}

internal fun StateReader.readEntities(state: StepState) {
    state.buildingWork = state.buildingWork.withPayments(stream.map {
        string() to SitePayment(string(), string(), string(), long().also { require(it >= 0L) })
    })
    val ordered = stream.list { readMutableUnit() }
    state.units = ordered.associateByTo(linkedMapOf()) { it.unitId }
    require(ordered.size == state.units.size)
    state.slots.stageProgress(stream.map {
        val id = string()
        require(state.units.getValue(id).alive && !state.units.getValue(id).reclaimed)
        fun clock() = double().also { require(it.isFinite() && it >= 0.0) }
        id to ModProgress(int(), clock(), clock(), clock(), clock(), optional { string().also { require(it in definitions) } },
            int().also { require(it >= 0) })
    })
    state.projectiles = stream.list { projectile() }.toMutableList()
    state.activeBeamsBySource = stream.map {
        string() to map { string() to projectile() }.toMap(OrderedIdTable())
    }.toMap(OrderedIdTable())
    state.inFlightNuclearCount = stream.int()
    state.temporaryVision = stream.list { readTemporaryVision() }
    state.attachedUnitIds = LinkedHashSet(stream.list { string() })
    state.hasVisibilityMetadataUnits = stream.boolean()
    state.wreckDeathSteps = stream.map { string() to long() }
    state.spatialIndex = WorldSpatialIndex().also { index ->
        index.forceStrictHardHull = state.spatialIndex.forceStrictHardHull
        index.teamByPlayerId = state.spatialIndex.teamByPlayerId
        ordered.forEach(index::insert)
    }
    state.landingOccupancy = LandingOccupancy().also { it.update(ordered) }
    if (state.missileTargets != null) state.missileTargets = MissileTargetIndex.initial(terrain, ordered)
    state.interceptableDirty = true
    state.interceptableIndex = null
}
