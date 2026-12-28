package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.NautilusRules
import com.rustedwarfare.reforge.core.content.ScoutBotRules
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Candidate [StepState] invariant validator extracted from [CandidateStep] to keep [StepState]
 * concise while preserving identical S4 publication checks.
 */
internal object CandidateStepValidation {
    fun validate(state: StepState, input: Scenario) {
        val strict = StepState.strictCandidateValidation
        val swMap = state.subWorlds
        if (swMap != null) {
            validateMultiWorld(state, swMap, input, strict)
            return
        }
        validateSingleState(state, input, strict)
    }

    private fun validateMultiWorld(
        outer: StepState,
        swMap: Map<String, SubWorldSlot>,
        input: Scenario,
        strict: Boolean,
    ) {
        SubWorldStateMount.syncMounted(outer)
        val seenUnitIds = HashSet<String>()
        val seenObjectIds = if (input.combatContract != null) HashSet<Long>() else null
        for ((wid, slot) in swMap) {
            val inner = slot.state
            if (slot.sharedDormant) continue
            val subScenario = if (slot.map === input.map) input else input.copy(map = slot.map)
            SubWorldStateMount.copyGlobalCountersToInner(outer, inner)
            validateTemporaryVision(inner, subScenario)
            Transport.validate(inner.units)
            val needsObjectIds = input.combatContract != null || inner.projectiles.isNotEmpty()
            val localObjectIds = if (needsObjectIds) HashSet<Long>(((inner.units.size + inner.projectiles.size) * 4) / 3 + 2) else null
            val anyVisMeta = validateUnits(inner, subScenario, strict, -1, null, 0, localObjectIds)
            validateProjectiles(inner, -1, null, 0, localObjectIds)
            for (u in inner.units.values) {
                require(u.worldId == wid) { "Unit '${u.unitId}' worldId '${u.worldId}' mismatched slot '$wid'" }
                require(seenUnitIds.add(u.unitId)) { "Duplicate unit '${u.unitId}' across sub-worlds" }
                if (seenObjectIds != null) {
                    val oid = checkNotNull(u.objectId)
                    require(seenObjectIds.add(oid)) { "Duplicate unit objectId $oid across sub-worlds" }
                }
            }
            if (seenObjectIds != null) {
                for (p in inner.projectiles) {
                    require(seenObjectIds.add(p.objectId)) { "Duplicate projectile objectId ${p.objectId} across sub-worlds" }
                }
            }
            if (strict) {
                inner.missileTargets?.validate(inner.units)
            }
            if (strict || StepState.strictSpatialIndexValidation) {
                inner.spatialIndex.validate(inner.units)
            }
            inner.blueprintPool.validate(subScenario)
            inner.destroyedBuildingLog.validate(subScenario)
            inner.fogBuildingGhosts.validate(subScenario)
            inner.hasVisibilityMetadataUnits = anyVisMeta
        }
        outer.productionLedger?.validateCandidate(strict = strict)
        validatePendingEventsAndSounds(outer)
    }

    private fun validateSingleState(state: StepState, input: Scenario, strict: Boolean) {
        validateTemporaryVision(state, input)
        Transport.validate(state.units)
        val needsObjectIds = input.combatContract != null || state.projectiles.isNotEmpty()
        val fastCap = if (needsObjectIds && state.nextObjectId in 1L..65536L) state.nextObjectId.toInt() else -1
        val seenMark: IntArray?
        val seenEpoch: Int
        val objectIds: HashSet<Long>?
        if (fastCap > 0) {
            val scratch = objectIdValidateScratch.get()
            seenMark = scratch.ensure(fastCap)
            seenEpoch = scratch.nextEpoch()
            objectIds = null
        } else {
            seenMark = null
            seenEpoch = 0
            objectIds = if (needsObjectIds) HashSet(((state.units.size + state.projectiles.size) * 4) / 3 + 2) else null
        }
        val anyVisMeta = validateUnits(state, input, strict, fastCap, seenMark, seenEpoch, objectIds)
        validateProjectiles(state, fastCap, seenMark, seenEpoch, objectIds)
        state.productionLedger?.validateCandidate(strict = strict)
        if (strict) {
            state.productionLedger?.validateUpgrades(state.units)
            state.missileTargets?.validate(state.units)
        }
        if (strict || StepState.strictSpatialIndexValidation) {
            state.spatialIndex.validate(state.units)
        }
        validatePendingEventsAndSounds(state)
        state.blueprintPool.validate(input)
        state.destroyedBuildingLog.validate(input)
        state.fogBuildingGhosts.validate(input)
        state.hasVisibilityMetadataUnits = anyVisMeta
    }

    private fun validateTemporaryVision(state: StepState, input: Scenario) {
        val temporaryVision = state.temporaryVision
        if (temporaryVision.isEmpty()) return
        val players = input.players
        for (ti in 0 until temporaryVision.size) {
            val tv = temporaryVision[ti]
            var knownOwner = false
            for (pi in 0 until players.size) {
                if (players[pi].playerId == tv.owner) {
                    knownOwner = true
                    break
                }
            }
            require(
                knownOwner && tv.position.x.isFinite() && tv.position.y.isFinite() &&
                    tv.remaining.isFinite() && tv.remaining >= 0f,
            )
        }
    }

    private fun validateUnits(
        state: StepState,
        input: Scenario,
        strict: Boolean,
        fastCap: Int,
        seenMark: IntArray?,
        seenEpoch: Int,
        objectIds: HashSet<Long>?,
    ): Boolean {
        var previousKey: String? = null
        var anyVisMeta = false
        var lastDefTypeId: String? = null
        var lastDefValue: UnitDefinition? = null
        for (unit in state.units.values) {
            if (!anyVisMeta && (unit.reclaimed || unit.nativeTransportPlacement)) anyVisMeta = true
            UnitAttachments.validateCandidateUnit(state, unit)
            val expectedDef = if (unit.typeId == lastDefTypeId) {
                lastDefValue
            } else {
                input.unitDefinitions[unit.typeId].also {
                    lastDefTypeId = unit.typeId
                    lastDefValue = it
                }
            }
            require(expectedDef === unit.definition) { "Unit definition must remain registered" }
            validateUnitScalarsAndBirth(state, input, unit, strict)
            require(previousKey?.let { it < unit.updateKey } != false) { "Unit update keys must remain strictly ordered" }
            previousKey = unit.updateKey
            if (input.combatContract != null) {
                val id = checkNotNull(unit.objectId)
                val unique = recordObjectId(id, fastCap, seenMark, seenEpoch, objectIds)
                require(id > 0L && id < state.nextObjectId && unique) { "Invalid or duplicate unit object ID" }
            }
            require(UnitAttachments.containsChild(state.units, unit, input.map)) {
                "Unit movement hull must remain within the map"
            }
            validateUnitLifeAndWeapons(unit)
        }
        return anyVisMeta
    }

    private fun validateUnitScalarsAndBirth(state: StepState, input: Scenario, unit: MutableUnit, strict: Boolean) {
        require(
            unit.position.x.isFinite() && unit.position.y.isFinite() && unit.heading.isFinite() &&
                unit.speed.isFinite() && unit.angularVelocity.isFinite() && unit.height.isFinite() &&
                unit.health?.isFinite() != false,
        ) { "Unit candidate must remain finite" }
        MechMotion.requireFiniteStateScalars(unit)
        if (unit.definition.energy != null || unit.effectiveStats?.extra?.containsKey("maxenergy") == true) {
            require(unit.energy.isFinite() && unit.energy in 0f..unit.energyLimit) { "Weapon energy candidate must be bounded" }
        }
        require(unit.flightIdleTime in 0f..4f && unit.bomberApproach?.angle?.isFinite() != false) {
            "Flight timers and approach must remain finite"
        }
        require(unit.sinkSpeed.isFinite() && unit.sinkSpeed >= 0f) { "Water-body sink state must remain finite" }
        if (unit.submarineVerticalSpeed != 0f) {
            val maxSubRate = SubmarineMotion.maxVerticalRate(unit.definition)
            require(unit.submarineVerticalSpeed.isFinite() && unit.submarineVerticalSpeed in 0f..maxSubRate) {
                "Submarine vertical speed must remain finite and bounded"
            }
        }
        val origin = unit.productionOrigin
        val birthDefinition = origin?.let { input.unitDefinitions[it.factoryTypeId] }
        val birthLimit = when (birthDefinition?.production?.exitProfile) {
            FactoryExitProfile.CUSTOM_MECH,
            FactoryExitProfile.CUSTOM_NAUTILUS -> 45f
            FactoryExitProfile.NATIVE_EXPERIMENTAL -> 120f
            FactoryExitProfile.NATIVE_SEA -> 80f
            else -> 30f
        }
        require(unit.birthRemaining.isFinite() && unit.birthRemaining in 0f..birthLimit) { "Invalid birth timer" }
        unit.taskQueue.validateCandidate()
        require(unit.repairScanElapsed.isFinite() && unit.repairScanElapsed >= 0f) { "Invalid repair scan timer" }
        require(unit.nanoHeading?.isFinite() != false) { "Nano heading must stay finite" }
        CustomUnitActions.validateCandidate(unit)
        NuclearOrdnance.validate(unit)
        unit.nav.requestAudit.validate()
        origin?.let { birth ->
            if (strict || unit.birthRemaining > 0f) {
                val producer = state.units[birth.producerId]
                val bornDefinition = input.unitDefinitions.getValue(birth.unitTypeId)
                val convertedProduct = CustomUnitActions.supports(bornDefinition) && CustomUnitActions.supports(unit.definition) &&
                    bornDefinition.customActions?.actions?.any { it.targetTypeId == unit.typeId } == true
                val producerValid = producer == null || (
                    producer.ownerPlayerId == unit.ownerPlayerId &&
                        birthDefinition != null &&
                        (producer.typeId == birthDefinition.id || birthDefinition.upgrades?.actions?.any {
                            it.targetTypeId == producer.typeId
                        } == true ||
                            birthDefinition.customActions?.actions?.any {
                                it.targetTypeId == producer.typeId
                            } == true ||
                            producer.definition.customActions?.actions?.any {
                                it.targetTypeId == birthDefinition.id
                            } == true ||
                            NautilusRules.supports(birthDefinition) &&
                            NautilusRules.supports(producer.definition))
                    )
                val serial = StepState.parsePositiveLongAfterPrefix(unit.updateKey, "~produced/")
                require(
                    producerValid &&
                        birthDefinition?.production?.unitTypeIds?.contains(birth.unitTypeId) == true &&
                        (unit.typeId == birth.unitTypeId || convertedProduct) &&
                        StepState.hasValidProducedUnitId(unit.unitId, unit.ownerPlayerId) &&
                        serial in 1L..state.lastBirthSerial,
                ) {
                    "Invalid produced unit identity"
                }
            } else {
                require(birthDefinition != null && birth.unitTypeId in input.unitDefinitions) {
                    "Invalid produced unit identity"
                }
            }
        }
        unit.scoutOrigin?.let { birth ->
            if (strict) {
                val source = state.units[birth.sourceUnitId]
                require(
                    ScoutBotRules.supportsPayload(unit.definition) &&
                        (source == null || NautilusRules.supports(source.definition)) &&
                        unit.productionOrigin == null &&
                        birth.projectileId in 1L..<checkNotNull(unit.objectId) &&
                        unit.unitId == "scout:${unit.ownerPlayerId}:${birth.projectileId}" &&
                        unit.updateKey.startsWith("~produced/"),
                ) { "Invalid scout bot birth identity" }
            } else {
                require(unit.productionOrigin == null && birth.projectileId >= 1L) {
                    "Invalid scout bot birth identity"
                }
            }
        }
    }

    private fun validateUnitLifeAndWeapons(unit: MutableUnit) {
        unit.health?.let {
            require(
                (it >= 0.0 || it == -1.0) && it <= checkNotNull(unit.effectiveStats?.maxHp ?: unit.definition.maximumHealth) &&
                    (!unit.deathPending || it == -1.0 && unit.carriedBy == null) &&
                    unit.alive == (it > 0.0 || unit.deathPending),
            ) { "Invalid unit life state" }
        }
        require(!unit.destroyedWithoutHealth || unit.health == null && unit.definition.maximumHealth == null && !unit.deathPending) {
            "Invalid destroyed unit without health"
        }
        val namedSlots = unit.namedWeaponSlots
        if (namedSlots != null) {
            for (si in namedSlots.indices) validateWeaponSlot(namedSlots[si])
        } else {
            unit.combat?.let(::validateWeaponSlot)
        }
        if (unit.combat != null) require(OrdinaryWeapon.hasFiniteGeometry(unit)) { "Weapon geometry must remain finite" }
        unit.pointDefense?.let { pd ->
            require(pd.energy.isFinite() && pd.energy in 0f..1f) { "Defense energy candidate must remain finite and bounded" }
            val muzzle = PointDefense.muzzle(unit)
            require(muzzle.x.isFinite() && muzzle.y.isFinite()) { "Defense muzzle must remain finite" }
        }
    }

    private fun validateWeaponSlot(state: MutableCombat) {
        require(
            state.turretHeading.isFinite() && state.angularVelocity.isFinite() &&
                state.cooldown.isFinite() && state.offset.x.isFinite() && state.offset.y.isFinite() &&
                state.idleBaseHeading.isFinite() && state.idleOffset.isFinite() && state.warmup.isFinite(),
        ) { "Weapon candidate must remain finite" }
        require(state.warmup >= 0.0) { "Warmup must remain nonnegative" }
        require(
            state.idleTimer.isFinite() && state.idleHold.isFinite() && state.idleHold >= 0f &&
                (state.idleDirection == -1 || state.idleDirection == 1),
        ) { "Invalid idle candidate" }
        require(
            state.patrolSearchTimer.isFinite() && state.patrolSearchTimer >= 0f &&
                state.patrolDispatchTimer.isFinite() && state.patrolDispatchTimer >= 0f,
        ) { "Invalid patrol combat timers" }
    }

    private fun validateProjectiles(
        state: StepState,
        fastCap: Int,
        seenMark: IntArray?,
        seenEpoch: Int,
        objectIds: HashSet<Long>?,
    ) {
        var prevProjectileId = 0L
        var actualInFlightNukes = 0
        for (pi in 0 until state.projectiles.size) {
            val projectile = state.projectiles[pi]
            require(
                projectile.position.x.isFinite() && projectile.position.y.isFinite() &&
                    projectile.height.isFinite() && projectile.heading.isFinite() &&
                    projectile.remainingLife.isFinite() && projectile.speed.isFinite() &&
                    (projectile.speed >= 0.0 || projectile.damageModifiers.effects != null) &&
                    projectile.age.isFinite() && projectile.age >= 0f && projectile.deflectionHealth.isFinite() &&
                    projectile.verticalSpeed.isFinite() && projectile.groundDistanceSquared?.isFinite() != false &&
                    projectile.ballisticRawAz.isFinite() && !(projectile.ballistic != null && projectile.missile != null) &&
                    projectile.interception?.let { course ->
                        course.targetId in 1L..<projectile.objectId && course.height.isFinite() &&
                            course.position.x.isFinite() && course.position.y.isFinite() &&
                            course.launchTarget.x.isFinite() && course.launchTarget.y.isFinite()
                    } != false &&
                    projectile.ground?.let { it.x.isFinite() && it.y.isFinite() && it.height.isFinite() } != false &&
                    projectile.scoutPayload?.let {
                        it.target.x.isFinite() && it.target.y.isFinite() &&
                            it.stage.guided && projectile.ballistic != null && projectile.nonDeflectable &&
                            projectile.remainingLife > 0.0 && projectile.remainingLife <= it.stage.life
                    } != false &&
                    (projectile.missile == null || projectile.speed.toFloat().let { it.isFinite() && it >= 0f } && projectile.missileRawAz.isFinite()),
            ) {
                "Projectile candidate must remain finite"
            }
            val pId = projectile.objectId
            require(pId > prevProjectileId) { "Projectile object IDs must remain strictly ascending" }
            prevProjectileId = pId
            if (projectile.alive && projectile.nuclearTarget != null && ProjectileInterception.isInFlight(projectile)) {
                actualInFlightNukes++
            }
            val pUnique = recordObjectId(pId, fastCap, seenMark, seenEpoch, objectIds)
            require(pId > 0L && pId < state.nextObjectId && pUnique) {
                "Invalid or duplicate projectile object ID"
            }
        }
        require(actualInFlightNukes == state.inFlightNuclearCount) {
            "In-flight nuclear count mismatch: tracked=${state.inFlightNuclearCount} actual=$actualInFlightNukes"
        }
    }

    private fun validatePendingEventsAndSounds(state: StepState) {
        // Ended/event-only objects also enter the public window; removing them from the active
        // container must not let an invalid numeric candidate bypass the S4 publication gate.
        for (ei in 0 until state.pendingProjectileEvents.size) {
            val event = state.pendingProjectileEvents[ei]
            val projectile = event.projectile
            require(
                projectile.position.x.isFinite() && projectile.position.y.isFinite() &&
                    projectile.height.isFinite() && projectile.heading.isFinite() &&
                    projectile.remainingLife.isFinite() && event.damage?.isFinite() != false &&
                    projectile.age.isFinite() && projectile.age >= 0f && projectile.deflectionHealth.isFinite() &&
                    projectile.ground?.let {
                        it.targetPosition.x.isFinite() && it.targetPosition.y.isFinite() &&
                            it.targetHeight.isFinite() && it.verticalSpeed.isFinite() && it.distanceSquared?.isFinite() != false
                    } != false &&
                    projectile.missile?.let { it.speed.isFinite() && it.speed >= 0f && it.rawAz.isFinite() } != false,
            ) {
                "Projectile event candidate must remain finite"
            }
        }
        for (sound in state.pendingSoundTriggers) {
            require(
                sound.position.x.isFinite() && sound.position.y.isFinite() &&
                    sound.volume.isFinite() && sound.volume > 0f && sound.volume <= (if (sound.recipients == null) 1f else 2f) && sound.eventId.isNotBlank(),
            ) {
                "Sound trigger candidate must remain finite and bounded"
            }
        }
    }

    private fun recordObjectId(
        id: Long,
        fastCap: Int,
        seenMark: IntArray?,
        seenEpoch: Int,
        objectIds: HashSet<Long>?,
    ): Boolean = if (seenMark != null && id > 0L && id < fastCap.toLong()) {
        val idx = id.toInt()
        if (seenMark[idx] == seenEpoch) false else { seenMark[idx] = seenEpoch; true }
    } else {
        checkNotNull(objectIds).add(id)
    }
}

private class ObjectIdValidateScratch {
    private var marks: IntArray = IntArray(256)
    private var epoch: Int = 0

    fun ensure(size: Int): IntArray {
        if (marks.size < size) {
            var cap = marks.size
            while (cap < size) cap = cap shl 1
            marks = IntArray(cap)
            epoch = 0
        }
        return marks
    }

    fun nextEpoch(): Int {
        epoch++
        if (epoch == Int.MAX_VALUE) {
            marks.fill(0)
            epoch = 1
        }
        return epoch
    }
}

private val objectIdValidateScratch: ThreadLocal<ObjectIdValidateScratch> =
    ThreadLocal.withInitial { ObjectIdValidateScratch() }
