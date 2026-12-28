package com.rustedwarfare.reforge.core.sim.economy
import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.content.BlinkWork
import com.rustedwarfare.reforge.core.content.CustomActionDefinition
import com.rustedwarfare.reforge.core.content.AutomaticActionCondition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.NautilusRules
import com.rustedwarfare.reforge.core.content.NavalInterceptionRules
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.RoleCompositionRules
import com.rustedwarfare.reforge.core.content.GroundLaunchProfile
import com.rustedwarfare.reforge.core.content.ScoutBotRules
import com.rustedwarfare.reforge.core.content.isDeployableBuildingForm
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

/** Immutable queue values participate in the same candidate transaction as the unit. */
internal data class PendingUnitAction(val action: CustomActionDefinition, val orderId: String, override val progress: Float = 0f,
    val target: Position? = null, val advancedTicks: Float = 0f) : PendingFactoryWork {
    override val cost: Long get() = action.groundLaunch?.price ?: action.ammoProduction?.price ?: (action.blinkWork as? BlinkWork.Unlock)?.credits ?: 0L
    override val rate: Float get() = action.rate

    fun matches(current: CustomActionDefinition): Boolean = action == current &&
        (target != null) == (action.groundLaunch != null || action.blinkWork is BlinkWork.Teleport) &&
        target?.let { it.x.isFinite() && it.y.isFinite() } != false
}
internal data class CustomActionChange(val ledger: ProductionLedger?, val error: SimulationError? = null)
internal data class CustomActionState(val queue: List<PendingUnitAction> = emptyList(),
    val cooldownEnds: Map<String, Int> = emptyMap(), val automaticCooldown: Float = 0f)

/** Finite custom conversion actions; movement orders and same-name weapon state stay on the object. */
internal object CustomUnitActions {
    /**
     * Unified internal ammunition stockpile/production queue effect seam shared across
     * `CustomUnitActions`, `NuclearOrdnance`, and `AttachmentInterceptor` (ENG-P021-003).
     */
    internal object AmmoQueueEffect {
        fun hasRoom(currentAmmo: Int, queuedCount: Int, limit: Int): Boolean =
            currentAmmo.toLong() + queuedCount.toLong() < limit.toLong()

        /** Advances the head round progress; returns the updated `< 1f` progress or `null` on completion. */
        fun advanceHead(currentProgress: Float, rate: Float, delta: Float, label: String): Float? {
            val next = currentProgress + rate * delta
            require(next.isFinite()) { "$label must remain finite" }
            return if (next < 1f) next else null
        }

        fun incrementAmmo(currentAmmo: Int): Int = Math.addExact(currentAmmo, 1)

        fun charge(ledger: ProductionLedger, ownerPlayerId: String, cost: Long): ProductionLedger? =
            ledger.charge(ownerPlayerId, cost)

        fun refund(ledger: ProductionLedger, ownerPlayerId: String, credits: Long): ProductionLedger =
            ledger.refund(ownerPlayerId, credits)
    }

    /**
     * Unified internal ground-target teleport effect seam shared across `CustomUnitActions`,
     * `Blink`, and `AttachmentBlink` (ENG-P021-003).
     */
    internal object BlinkEffect {
        fun uiCooldown(remainingTicks: Double): Int =
            kotlin.math.ceil(maxOf(0.0, remainingTicks) * 1000.0 / 60.0).toInt()

        fun nextCooldownUntil(simulationTime: Double, delta: Double, cooldownTicks: Int): Double =
            simulationTime + delta + cooldownTicks

        fun validateAndQuantizeTarget(
            source: Position,
            target: Position,
            profile: com.rustedwarfare.reforge.core.content.BlinkProfile,
            map: MapDefinition,
            isCellBlocked: (Int, Int) -> Boolean,
        ): Pair<Position?, SimulationError?> {
            BlinkTarget.checkAuthorized(source, target, profile.range, map, isCellBlocked)?.let { return null to it }
            return Position(target.x.toFloat().toDouble(), target.y.toFloat().toDouble()) to null
        }

        fun executeTeleport(
            state: StepState,
            unit: MutableUnit,
            target: Position,
            authoritativeCollisionMap: MapDefinition? = null,
            extraPlacementAllowed: ((Position) -> Boolean)? = null,
        ) {
            if (authoritativeCollisionMap != null) {
                val (column, row) = BlinkTarget.cell(target, authoritativeCollisionMap)
                if (column !in 0 until authoritativeCollisionMap.widthTiles ||
                    row !in 0 until authoritativeCollisionMap.heightTiles ||
                    authoritativeCollisionMap.hoverBlocking.isBlocked(column, row) ||
                    extraPlacementAllowed?.invoke(target) == false
                ) {
                    state.pendingEvents += Event("unit-action-blink-blocked", unit.unitId)
                    return
                }
            }
            val source = unit.position
            val dx = target.x - source.x
            val dy = target.y - source.y
            unit.position = target
            state.spatialIndex.relocate(unit)
            unit.mechState = unit.mechState?.let { gait ->
                gait.copy(
                    feet = immutable(
                        gait.feet.map { foot ->
                            foot.copy(position = Position(foot.position.x + dx, foot.position.y + dy))
                        },
                    ),
                    gaitPosition = unit.position,
                )
            }
            for (id in unit.attachmentIds.values) {
                val child = state.units.getValue(id)
                UnitAttachments.synchronize(unit, child, checkNotNull(child.attachment).slot, authoritativeCollisionMap, state)
                state.spatialIndex.relocate(child)
            }
            if (!com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isAnyNeutral(unit.ownerPlayerId))
                state.temporaryVision = state.temporaryVision + TemporaryVision(unit.ownerPlayerId, source)
            state.modBus?.emit(unit, "teleported")
            state.pendingEvents += Event("teleported", unit.unitId)
        }
    }

    /** Shared orthogonal action-table invariants enforced across every custom-action host. */
    private fun hasValidActionTable(definition: UnitDefinition): Boolean {
        val profile = definition.customActions ?: return false
        if (profile.actions.isEmpty()) return false
        if (!profile.automaticCooldown.isFinite() || profile.automaticCooldown !in 0f..60f) return false
        if (profile.actions.map { it.actionId }.distinct().size != profile.actions.size) return false
        val weaponNames = definition.combat?.namedWeapons?.byName.orEmpty()
        return profile.actions.all { action ->
            action.name.isNotBlank() &&
                action.actionId.isNotBlank() &&
                action.rate.isFinite() && action.rate >= 0f &&
                action.cooldown >= 0 &&
                action.energySet?.let { it.isFinite() && it >= 0f } != false &&
                action.rotateTo?.isFinite() != false &&
                action.groundLaunch?.let { launch ->
                    launch.price >= 0L &&
                        launch.range.isFinite() && launch.range > 0.0 && (launch.range * launch.range).isFinite() &&
                        launch.turretName in weaponNames &&
                        launch.payloadUnitTypeId.isNotBlank()
                } != false &&
                action.ammoProduction?.let { stock ->
                    stock.price in 0L..Int.MAX_VALUE.toLong() && stock.queueLimit in 1..100
                } != false
        }
    }

    internal fun supportsCustomUnit(definition: UnitDefinition): Boolean =
        definition.className == "CustomUnitMetadata" &&
            (definition.building == null || definition.isDeployableBuildingForm) &&
            definition.afterburn == null &&
            hasValidActionTable(definition)

    fun supports(definition: UnitDefinition): Boolean =
        hasValidActionTable(definition) &&
            (AaBeamGunship.supports(definition) || Bunker.supports(definition) ||
                NautilusRules.supports(definition) || NavalInterceptionRules.supports(definition) ||
                ScoutBotRules.supports(definition) || definition.blink != null || RoleCompositionRules.usesRoles(definition) ||
                supportsCustomUnit(definition))

    fun movementLocked(unit: MutableUnit, head: PendingUnitAction? = unit.customActionState.queue.firstOrNull()): Boolean = head?.let {
        it.progress > 0f && it.action.cannotMove
    } == true

    /** Runs after the base movement and the queue: submission itself never changes motion. */
    fun constrain(unit: MutableUnit, delta: Double,
                  head: PendingUnitAction? = unit.customActionState.queue.firstOrNull()) {
        val action = head?.action ?: return
        if (action.cannotMove && (action.groundLaunch == null || head.progress > 0f)) {
            unit.speed = 0.0
            unit.flightVelocity = Position(0.0, 0.0)
        }
        action.rotateTo?.let { sourceAngle ->
            var heading = ScreenPlane.normalize(sourceAngle + 90.0)
            if (action.rotateToOrBackwards && kotlin.math.abs(ScreenPlane.difference(heading, unit.heading)) > 90.0)
                heading = ScreenPlane.normalize(heading + 180.0)
            val offset = ScreenPlane.displacement(heading, 100.0)
            val target = Position(unit.position.x + offset.x, unit.position.y + offset.y)
            if (unit.mechState != null) MechMotion.turn(unit, target, delta)
            else BodyMotion.turnOrdinary(unit, target, delta)
        }
    }

    fun observe(unit: MutableUnit, now: Int, input: Scenario,
                queue: List<PendingUnitAction> = unit.customActionState.queue, simulationTime: Double): UnitActionsObservation? {
        val profile = unit.definition.customActions ?: return null
        val actions = profile.actions.filter { it.automatic == null && it.visible &&
            (it.blinkWork == null || blinkVisible(unit, it.blinkWork)) }.map { action ->
            val index = queue.indexOfFirst { it.action.actionId == action.actionId }
            val remaining = if (action.blinkWork is BlinkWork.Teleport) Blink.uiCooldown(unit.blinkCooldownUntil - simulationTime)
                else maxOf(0, (unit.customActionState.cooldownEnds[action.actionId] ?: now) - now)
            UnitActionObservation(action.name, index.takeIf { it >= 0 },
                queue.getOrNull(index)?.progress, remaining,
                unit.alive && unit.carriedBy == null && BuildingWork.isReady(unit) && remaining == 0 &&
                    (index < 0 || action.allowMultipleInQueue) &&
                    (!action.requiresOverWater || overWater(unit, input.map)) &&
                    !(action.blinkWork is BlinkWork.Teleport && unit.definition.blink?.locked == true) &&
                    (action.ammoProduction == null || input.nukesEnabled && hasAmmoQueueRoom(unit, action, queue)))
        }
        val exposesAmmo = profile.actions.any { it.ammoProduction != null } ||
            unit.definition.combat?.namedWeapons?.ordered?.any { it.interception != null } == true
        val stockpile = unit.ordnance.ammo.takeIf { exposesAmmo }
        return UnitActionsObservation(immutable(actions), unit.customActionState.automaticCooldown, stockpile,
            immutable(queue.filter { it.target != null || it.action.ammoProduction != null || it.action.blinkWork != null ||
                RoleCompositionRules.usesRoles(unit.definition) && it.action.targetTypeId != null }
                .map { QueuedUnitActionObservation(it.action.name, it.progress, it.target) }))
    }

    private fun blinkVisible(unit: MutableUnit, work: BlinkWork): Boolean {
        val profile = checkNotNull(unit.definition.blink)
        return when (work) {
            is BlinkWork.Unlock -> !unit.blinkUnlocked
            is BlinkWork.Teleport -> profile.unlockCredits == 0L || unit.blinkUnlocked
        }
    }

    private fun hasAmmoQueueRoom(unit: MutableUnit, action: CustomActionDefinition, queue: List<PendingUnitAction>): Boolean =
        AmmoQueueEffect.hasRoom(
            unit.ordnance.ammo,
            queue.count { it.action.actionId == action.actionId },
            checkNotNull(action.ammoProduction).queueLimit,
        )

    fun request(
        unit: MutableUnit,
        command: UnitAction,
        now: Int,
        input: Scenario,
        collisionMap: MapDefinition,
        ledger: ProductionLedger?,
        simulationTime: Double,
    ): CustomActionChange = request(
        unit,
        command,
        now,
        input,
        { mt, col, row ->
            if (mt == MovementType.AIR || mt == MovementType.NONE) false
            else collisionMap.blockingFor(mt).isBlocked(col, row)
        },
        ledger,
        simulationTime,
    )

    fun request(
        unit: MutableUnit,
        command: UnitAction,
        now: Int,
        input: Scenario,
        isTargetBlocked: (MovementType, Int, Int) -> Boolean,
        ledger: ProductionLedger?,
        simulationTime: Double,
    ): CustomActionChange {
        fun reject(code: String, message: String) = CustomActionChange(ledger, SimulationError(code, message))
        val action = unit.definition.customActions?.actions?.singleOrNull {
            it.name == command.actionName && it.automatic == null && it.visible
        } ?: return reject("unsupported-unit-action", "Unit does not expose this action")
        if (!BuildingWork.isReady(unit)) return reject("unit-incomplete", "Unit is not complete")
        val launch = action.groundLaunch
        val work = action.blinkWork
        val profile = unit.definition.blink
        val target = command.target
        if (target != null && (command.cancelQueued || launch == null && work !is BlinkWork.Teleport))
            return reject("unexpected-action-target", "This action does not accept a ground target")
        if (command.cancelQueued) {
            if (!action.canPlayerCancel)
                return reject("unit-action-not-cancellable", "This action cannot be cancelled")
            val index = unit.customActionState.queue.indexOfLast { it.action.actionId == action.actionId }
            if (index < 0) return reject("unit-action-not-queued", "This action is not queued")
            val item = unit.customActionState.queue[index]
            val refunded = if (item.cost == 0L) ledger else checkNotNull(ledger).refund(unit.ownerPlayerId, item.cost)
            unit.customActionState = unit.customActionState.copy(queue = unit.customActionState.queue.filterIndexed { i, _ -> i != index })
            return CustomActionChange(refunded)
        }
        if (work is BlinkWork.Teleport && profile?.locked == true)
            return reject("unit-action-locked", "Blink requires the undeployed form")
        if (work != null && !blinkVisible(unit, work))
            return reject("unit-action-locked", "This Blink action is unavailable in the current unlock state")
        if (work is BlinkWork.Teleport && unit.blinkCooldownUntil > simulationTime)
            return reject("unit-action-cooldown", "Blink is cooling down")
        if (action.requiresOverWater && !overWater(unit, input.map))
            return reject("unit-action-requires-water", "This action requires water")
        if ((unit.customActionState.cooldownEnds[action.actionId] ?: now) > now)
            return reject("unit-action-cooldown", "This action is cooling down")
        if (!action.allowMultipleInQueue && unit.customActionState.queue.any { it.action.actionId == action.actionId })
            return reject("duplicate-unit-action", "This action is already queued")
        if (action.ammoProduction != null) {
            if (!input.nukesEnabled) return reject("nukes-disabled", "Nuclear ammunition production is locked")
            if (!hasAmmoQueueRoom(unit, action, unit.customActionState.queue))
                return reject("ammo-queue-limit", "The ammunition queue is full")
        }
        if (launch != null) {
            if (target == null) return reject("missing-action-target", "Select a ground point")
            if (!target.x.toFloat().isFinite() || !target.y.toFloat().isFinite())
                return reject("invalid-action-target", "Ground target must be finite")
            val distance = GroundMath.square(unit.position.x.toFloat(), unit.position.y.toFloat(), target.x.toFloat(), target.y.toFloat())
            if (distance > launch.range * launch.range)
                return reject("action-target-out-of-range", "Ground target is beyond launch range")
            val x = kotlin.math.floor(target.x / input.map.tileWidth).toInt()
            val y = kotlin.math.floor(target.y / input.map.tileHeight).toInt()
            if (x !in 0 until input.map.widthTiles || y !in 0 until input.map.heightTiles ||
                isTargetBlocked(launch.movementType, x, y)
            )
                return reject("action-target-impassable", "Ground target is blocked for this launch")
        }
        val destination = if (work is BlinkWork.Teleport) {
            val point = target ?: return reject("missing-action-target", "Select a ground point")
            val (quantized, err) = BlinkEffect.validateAndQuantizeTarget(
                unit.position,
                point,
                checkNotNull(profile),
                input.map,
            ) { col, row -> isTargetBlocked(MovementType.HOVER, col, row) }
            if (err != null) return CustomActionChange(ledger, err)
            checkNotNull(quantized)
        } else target
        val item = PendingUnitAction(action, command.actionId, target = destination)
        val paid = if (item.cost == 0L) ledger else {
            ledger?.charge(unit.ownerPlayerId, item.cost)
                ?: return reject("insufficient-funds", "Not enough credits to queue this action")
        }
        val queue = unit.customActionState.queue.toMutableList()
        val index = if (action.highPriority) queue.indexOfFirst { !it.action.highPriority }.takeIf { it >= 0 } ?: queue.size else queue.size
        queue.add(index, item)
        unit.customActionState = unit.customActionState.copy(queue = queue.toList())
        return CustomActionChange(paid)
    }

    fun advanceQueue(
        unit: MutableUnit,
        definitions: Map<String, UnitDefinition>,
        delta: Double,
        now: Int,
        stateAtStep: StepState,
        fireAtGround: (GroundLaunchProfile, Position) -> Unit,
    ): Boolean = advanceQueue(unit, definitions, delta, now, stateAtStep, null, fireAtGround)

    fun advanceQueue(
        unit: MutableUnit,
        definitions: Map<String, UnitDefinition>,
        delta: Double,
        now: Int,
        stateAtStep: StepState,
        baseMap: MapDefinition? = null,
        fireAtGround: (GroundLaunchProfile, Position) -> Unit,
    ): Boolean {
        val state = unit.customActionState
        val head = state.queue.firstOrNull() ?: return false
        val action = checkNotNull(unit.definition.customActions?.actions?.singleOrNull {
            it.actionId == head.action.actionId && it.automatic == null })
        val work = action.blinkWork
        val speed = if (action.ignoreFactorySpeed) 1f else unit.definition.production?.speedMultiplier
            ?: if (work != null) checkNotNull(unit.definition.blink).queueSpeed else 1f
        val ticks = if (work == null) 0f else head.advancedTicks + speed * delta.toFloat()
        val progress = if (work == null) head.progress + head.action.rate * speed * delta.toFloat() else ticks / work.ticks
        require(progress.isFinite()) { "Unit action progress must remain finite" }
        if (progress < 1f) {
            unit.customActionState = state.copy(queue = listOf(head.copy(progress = progress, advancedTicks = ticks)) + state.queue.drop(1))
            return false
        }
        unit.customActionState = state.copy(queue = state.queue.drop(1))
        action.energySet?.let { unit.energy = it }
        val launch = action.groundLaunch
        when {
            work is BlinkWork.Unlock -> unit.blinkUnlocked = true
            work is BlinkWork.Teleport -> {
                unit.blinkCooldownUntil = BlinkEffect.nextCooldownUntil(
                    stateAtStep.simulationTime,
                    delta,
                    checkNotNull(unit.definition.blink).cooldownTicks,
                )
                val authMap = stateAtStep.buildingTerrain?.collisionMap ?: baseMap
                BlinkEffect.executeTeleport(stateAtStep, unit, checkNotNull(head.target), authMap)
            }
            launch != null -> fireAtGround(launch, checkNotNull(head.target))
            action.ammoProduction != null -> unit.ordnance = unit.ordnance.copy(ammo = AmmoQueueEffect.incrementAmmo(unit.ordnance.ammo))
            else -> convert(unit, definitions.getValue(checkNotNull(action.targetTypeId)))
        }
        if (action.cooldown > 0) unit.customActionState = unit.customActionState.copy(
            cooldownEnds = state.cooldownEnds + (action.actionId to (now + action.cooldown)))
        return true
    }

    internal fun convert(unit: MutableUnit, target: UnitDefinition) {
        check(unit.definition.modActions != null || target.modActions != null || supports(unit.definition) && supports(target))
        val old = unit.definition
        val wasSubmergedForm = old.effectiveVerticalPose?.let { it.targetHeight < UnitLocomotion.SUBMERGED_DEPTH } == true ||
            SubmarineMotion.isSubmersible(old)
        val health = unit.effectiveStats?.maxHp?.let { minOf(checkNotNull(unit.health), it) }
            ?: (checkNotNull(unit.health).toFloat() / checkNotNull(unit.definition.maximumHealth).toFloat() *
            checkNotNull(target.maximumHealth).toFloat()).toDouble()
        val energy = target.energy?.let { next ->
            old.energy?.takeIf { it.maximum > 0f }?.let { prev -> unit.energy / prev.maximum * next.maximum } ?: next.maximum
        } ?: 0f
        val shield = UnitShield.afterConversion(unit, target.shield)
        require(health.isFinite() && energy.isFinite() && shield.isFinite()) { "Converted resources must remain finite" }
        unit.typeId = target.id
        unit.definition = target
        unit.health = if (health == 0.0 && old.rules?.immortal == true) {
            if (target.rules?.immortal == true) Double.MIN_VALUE else 1.0
        } else health
        unit.energy = energy
        unit.shield = shield
        unit.pointDefense = target.pointDefense?.let { nextPd ->
            unit.pointDefense ?: MutablePointDefense(nextPd.initialEnergy, nextPd.initialEnergy <= 0f)
        }
        val prevNamed = unit.namedWeaponSlots
        val prevIndexByName = old.combat?.weaponAssembly?.indexByName
        val nextNamed = target.combat?.namedWeapons?.let {
            val nextAssembly = target.combat.weaponAssembly
            val nextSlots = nextAssembly.slots
            Array(nextSlots.size) { i ->
                val name = nextSlots[i].definition.name
                val prevIdx = if (prevNamed != null && prevIndexByName != null) prevIndexByName[name] ?: -1 else -1
                if (prevIdx in (prevNamed?.indices ?: IntRange.EMPTY)) {
                    prevNamed!![prevIdx]
                } else {
                    MutableCombat(unit.heading)
                }
            }
        }
        unit.combat = when {
            target.combat == null -> null
            nextNamed != null -> nextNamed[0]
            else -> unit.combat ?: MutableCombat(unit.heading)
        }
        unit.namedWeaponSlots = nextNamed
        if (target.combat == null) {
            unit.attackCommand = null
            unit.sharedWeaponTargetId = null
            unit.tacticalCombatTargetId = null
        }
        unit.ensureBuilderForConversion(target)
        unit.mechState = when {
            target.mech == null -> null
            unit.mechState?.feet?.size == target.mech.legs.size -> unit.mechState
            else -> MechMotion.initial(target, unit.position, unit.heading)
        }
        if (old.movement.type != target.movement.type) {
            unit.cancelRoute()
            if (target.movement.type == MovementType.NONE) {
                unit.speed = 0.0
                if (target.groundHeight == null) {
                    unit.height = 0.0
                }
                unit.flightVelocity = Position(0.0, 0.0)
            }
        }
        val retained = target.customActions?.actions.orEmpty().filter { it.automatic == null }.associateBy { it.actionId }
        unit.customActionState = unit.customActionState.copy(
            queue = unit.customActionState.queue.mapNotNull { item ->
                if (item.action.blinkWork != null) item else retained[item.action.actionId]?.let { item.copy(action = it) }
            },
            cooldownEnds = unit.customActionState.cooldownEnds.filterKeys { (retained[it]?.cooldown ?: 0) > 0 },
        )
        if (wasSubmergedForm && unit.height <= UnitLocomotion.SUBMERGED_DEPTH &&
            !UnitLocomotion.isUnderwater(target, target.effectiveVerticalPose?.targetHeight ?: 0.0)
        ) {
            val surfaceBase = target.effectiveVerticalPose?.let { it.targetHeight - it.heightDrift } ?: 0.0
            unit.height = maxOf(0.0, surfaceBase)
        }
    }

    private fun overWater(unit: MutableUnit, map: MapDefinition): Boolean = map.isOverWater(
        (unit.position.x.toFloat() / map.tileWidth).toInt(), (unit.position.y.toFloat() / map.tileHeight).toInt())

    fun advanceAutomatic(unit: MutableUnit, definitions: Map<String, UnitDefinition>, map: MapDefinition, delta: Double): Boolean {
        val profile = unit.definition.customActions ?: return false
        val automatic = profile.actions.filter { it.automatic != null }
        if (automatic.isEmpty()) return false
        val remaining = maxOf(0f, unit.customActionState.automaticCooldown - delta.toFloat())
        unit.customActionState = unit.customActionState.copy(automaticCooldown = remaining)
        if (remaining > 0f) return false
        for (action in automatic) {
            val ready = when (action.automatic) {
                AutomaticActionCondition.ENERGY_EMPTY -> unit.energy <= 0f
                AutomaticActionCondition.OVER_WATER -> overWater(unit, map)
                AutomaticActionCondition.NOT_OVER_WATER -> !overWater(unit, map)
                null -> false
            }
            if (!ready) continue
            action.energySet?.let { unit.energy = it }
            convert(unit, definitions.getValue(checkNotNull(action.targetTypeId)))
            // Original setter reads the definition AFTER the conversion.
            unit.customActionState = unit.customActionState.copy(
                automaticCooldown = checkNotNull(unit.definition.customActions).automaticCooldown)
            return true
        }
        return false
    }

    fun reconcileBlinkConversion(unit: MutableUnit, ledger: ProductionLedger?): ProductionLedger? {
        val target = unit.definition.blink
        if (target == null) {
            unit.blinkUnlocked = false
            unit.blinkCooldownUntil = 0.0
        }
        val actions = unit.definition.customActions?.actions.orEmpty().associateBy { it.actionId }
        val queue = if (unit.definition.production == null) unit.customActionState.queue
            else checkNotNull(ledger).actionQueue(unit.unitId)
        val removed = queue.filter { item ->
            val work = item.action.blinkWork ?: return@filter false
            item.action != actions[item.action.actionId] || work is BlinkWork.Teleport && target?.locked == true
        }
        if (removed.isEmpty()) return ledger
        val retained = queue - removed.toSet()
        val next = if (unit.definition.production == null) {
            unit.customActionState = unit.customActionState.copy(queue = retained)
            ledger
        } else checkNotNull(ledger).replaceActions(unit.unitId, retained)
        return removed.filter { it.cost > 0L }.fold(next) { balance, item ->
            checkNotNull(balance).refund(unit.ownerPlayerId, item.cost)
        }
    }

    /** Reconciles production ledger specs and refunds any non-blink queued actions dropped after conversion. */
    fun reconcilePostConversion(
        unit: MutableUnit,
        before: UnitDefinition,
        definitions: Map<String, UnitDefinition>,
        queueBefore: List<PendingUnitAction>,
        completedAction: Boolean,
        ledger: ProductionLedger?,
    ): ProductionLedger? {
        var next = if (before.blink != null || unit.definition.blink != null) {
            reconcileBlinkConversion(unit, ledger)
        } else ledger
        val afterQueue = if (unit.definition.production != null) next?.actionQueue(unit.unitId).orEmpty()
            else unit.customActionState.queue
        val retainedOrderIds = afterQueue.mapTo(HashSet()) { it.orderId }
        val completedOrderId = if (completedAction) queueBefore.firstOrNull()?.orderId else null
        for (item in queueBefore) {
            if (item.action.blinkWork == null && item.cost > 0L &&
                item.orderId != completedOrderId && item.orderId !in retainedOrderIds
            ) {
                next = checkNotNull(next).refund(unit.ownerPlayerId, item.cost)
            }
        }
        val nextProd = unit.definition.production
        if (next == null || before.production == nextProd) return next
        val owner = unit.ownerPlayerId
        if (nextProd == null || owner !in next.balances) return next.destroyFactory(unit.unitId)
        val spec = FactoryProductionSpec(owner,nextProd.unitTypeIds.associateWith { id ->
            val base = checkNotNull(definitions.getValue(id).build)
            unit.definition.buildOptions[id]?.creditPrice()?.let { base.copy(price=it) } ?: base
        },unit.definition.upgrades?.actions.orEmpty())
        next = if (next.isActive(unit.unitId)) next.replaceFactory(unit.unitId,spec)
            else next.transferFactory(unit.unitId,spec)
        return next
    }

    fun dropBlinkOnDeath(unit: MutableUnit, ledger: ProductionLedger?): ProductionLedger? {
        if (unit.definition.blink == null) return ledger
        unit.blinkCooldownUntil = 0.0
        unit.blinkUnlocked = false
        if (unit.definition.production != null) return ledger
        val queue = unit.customActionState.queue
        val pending = queue.filter { it.action.blinkWork != null }
        unit.customActionState = unit.customActionState.copy(queue = queue - pending.toSet())
        return pending.filter { it.cost > 0L }.fold(ledger) { balance, work ->
            checkNotNull(balance).refund(unit.ownerPlayerId, work.cost)
        }
    }

    fun validateCandidate(unit: MutableUnit) {
        val state = unit.customActionState
        require(unit.blinkCooldownUntil.isFinite() && unit.blinkCooldownUntil >= 0.0 &&
            (!unit.blinkUnlocked || unit.definition.blink != null))
        val customActions = unit.definition.customActions
        if (customActions == null) {
            require(state.automaticCooldown == 0f && state.queue.isEmpty() && state.cooldownEnds.isEmpty()) {
                "Invalid custom unit action candidate"
            }
            return
        }
        require(state.automaticCooldown.isFinite() && state.automaticCooldown in 0f..60f) {
            "Invalid custom unit action candidate"
        }
        if (state.queue.isEmpty() && state.cooldownEnds.isEmpty()) return
        val actions = customActions.actions.filter { it.automatic == null }
        val byId = actions.associateBy { it.actionId }
        require(
            state.queue.map { it.orderId }.distinct().size == state.queue.size &&
                state.queue.all { item ->
                    byId[item.action.actionId]?.let(item::matches) == true && item.progress in 0f..<1f &&
                        item.advancedTicks.isFinite() && item.advancedTicks >= 0f
                } &&
                state.cooldownEnds.keys.all { (byId[it]?.cooldown ?: 0) > 0 },
        ) {
            "Invalid custom unit action candidate"
        }
    }
}
