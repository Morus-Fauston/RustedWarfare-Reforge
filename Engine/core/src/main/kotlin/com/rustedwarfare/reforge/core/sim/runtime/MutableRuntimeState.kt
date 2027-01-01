package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

internal data class MutableUnit(
    var unitId: String,
    var ownerPlayerId: String,
    var typeId: String,
    var definition: UnitDefinition,
    var position: Position,
    var heading: Double,
    var speed: Double = 0.0,
    /** Retained steering-rate state; an idle unit does not integrate it into heading. */
    var angularVelocity: Double = 0.0,
    var nav: UnitNavigationState = UnitNavigationState.EMPTY,
    var movementState: MovementState = MovementState.IDLE,
    var health: Double? = definition.maximumHealth,
    var height: Double = definition.movement.flight?.startingHeightOffset ?: 0.0,
    /** Host identity and deterministic traversal order, never player DTO fields. */
    var objectId: Long? = null,
    var updateKey: String = unitId,
    var birthRemaining: Float = 0f,
    /** Packed per-unit boolean state flags (`bodyReversing`, `overLiquid`, `deathPending`, `holdPosition`, `centrifugalEjecting`, `factoryExitPhasing`). */
    var stateFlags: Int = 0,
    /** Custom instance j; retained when the normal locomotion-aim gate is closed. */
    var terrainFactor: Double = 1.0,
    var lastAttackPathAttemptStep: Long? = null,
    var taskQueue: UnitTaskQueue = UnitTaskQueue(),
    var attackCommand: ManualAttackCommand? = null,
    var combat: MutableCombat? = definition.combat?.let { MutableCombat(heading) },
    var namedWeaponSlots: Array<MutableCombat>? = NamedWeaponRuntime.initialStates(definition.combat, heading, combat),
    var sharedWeaponTargetId: String? = null,
    var tacticalCombatTargetId: String? = null,
    var submersibleRuntime: SubmersibleRuntime? = SubmersibleRuntime.initial(definition, height),
    var flightRuntime: FlightRuntime? = FlightRuntime.initial(definition),
    var builderRuntime: BuilderRuntime? = BuilderRuntime.initial(definition),
    var attachmentRuntime: AttachmentRuntime? = AttachmentRuntime.initial(definition),
    var specialRuntime: SpecialSystemsRuntime? = SpecialSystemsRuntime.initial(definition, position, heading),
    // Hot per-step navigation scalars stored as sealed private primitives on MutableUnit (copied once per step
    // in StepState.fork) so 60Hz steering avoids 3x per-unit per-substep UnitNavigationState copies while keeping
    // zero public navigation setters on MutableUnit (ENG-P017-005).
    private var _localProgressTime: Double = 0.0,
    private var _lastAvoidHeadingDeg: Double? = null,
    var ownerTeamId: String? = null,
    var worldId: String = Scenario.DEFAULT_SUB_WORLD_ID,
) {
    /** Read-only view solely for frozen `core.navigation`; `core.sim` uses [namedWeaponSlots] directly. */
    internal val namedWeapons: NamedWeaponSlotView?
        get() = namedWeaponSlots?.let(::NamedWeaponSlotView)

    internal fun namedWeaponSlot(name: String): MutableCombat? {
        val slots = namedWeaponSlots ?: return null
        val index = definition.combat?.weaponAssembly?.indexOf(name) ?: -1
        return if (index in slots.indices) slots[index] else null
    }

    internal fun requireNamedWeaponSlot(name: String): MutableCombat {
        val slots = checkNotNull(namedWeaponSlots)
        val index = checkNotNull(definition.combat).weaponAssembly.indexOf(name)
        check(index in slots.indices) { "Unknown named weapon slot '$name' for ${definition.id}" }
        return slots[index]
    }
    internal var slotIndex = -1
    internal var copyEpoch: Long = 0L

    var bodyReversing: Boolean
        get() = (stateFlags and FLAG_BODY_REVERSING) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_BODY_REVERSING else stateFlags and FLAG_BODY_REVERSING.inv()
        }

    var overLiquid: Boolean
        get() = (stateFlags and FLAG_OVER_LIQUID) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_OVER_LIQUID else stateFlags and FLAG_OVER_LIQUID.inv()
        }

    /** Native cj writes health first; the subsequent base health update dispatches death. */
    var deathPending: Boolean
        get() = (stateFlags and FLAG_DEATH_PENDING) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_DEATH_PENDING else stateFlags and FLAG_DEATH_PENDING.inv()
        }

    /** Anchored hold-position posture (`ENG-P024-004`): resists friendly displacement and never chases out of range. */
    var holdPosition: Boolean
        get() = (stateFlags and FLAG_HOLD_POSITION) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_HOLD_POSITION else stateFlags and FLAG_HOLD_POSITION.inv()
        }

    /** True while this unit is actively being cleared out of its producer footprint by radial centrifugal ejection. */
    var centrifugalEjecting: Boolean
        get() = (stateFlags and FLAG_CENTRIFUGAL_EJECTING) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_CENTRIFUGAL_EJECTING else stateFlags and FLAG_CENTRIFUGAL_EJECTING.inv()
        }

    /**
     * One-way factory-exit phasing state (ADR-006 / ADR-022 / ENG-P026-001):
     * Set exclusively at birth inside a stationary production building footprint; permanently cleared
     * once the unit's collision hull clears all overlapped building cells (or unit dies/is carried).
     */
    var factoryExitPhasing: Boolean
        get() = (stateFlags and FLAG_FACTORY_EXIT_PHASING) != 0
        set(value) {
            stateFlags = if (value) {
                stateFlags or FLAG_FACTORY_EXIT_PHASING
            } else {
                stateFlags and (
                    FLAG_FACTORY_EXIT_PHASING or
                        FLAG_PHASING_CENTER_IN_BUILDING or
                        FLAG_PHASING_FRIENDLY_CLEARANCE or
                        (MASK_PHASING_CLEARANCE_TICKS shl SHIFT_PHASING_CLEARANCE_TICKS)
                    ).inv()
            }
        }

    /** True while [factoryExitPhasing] is active and [position] still lies inside a live building footprint. */
    var phasingCenterInBuilding: Boolean
        get() = (stateFlags and FLAG_PHASING_CENTER_IN_BUILDING) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_PHASING_CENTER_IN_BUILDING else stateFlags and FLAG_PHASING_CENTER_IN_BUILDING.inv()
        }

    /** True while [factoryExitPhasing] continues past building clearance solely to separate from overlapped friendly rigid cores. */
    var phasingFriendlyClearance: Boolean
        get() = (stateFlags and FLAG_PHASING_FRIENDLY_CLEARANCE) != 0
        set(value) {
            stateFlags = if (value) {
                stateFlags or FLAG_PHASING_FRIENDLY_CLEARANCE
            } else {
                stateFlags and (FLAG_PHASING_FRIENDLY_CLEARANCE or (MASK_PHASING_CLEARANCE_TICKS shl SHIFT_PHASING_CLEARANCE_TICKS)).inv()
            }
        }

    /** Deterministic tick counter bounding [phasingFriendlyClearance] duration (0..255). */
    var phasingFriendlyClearanceTicks: Int
        get() = (stateFlags ushr SHIFT_PHASING_CLEARANCE_TICKS) and MASK_PHASING_CLEARANCE_TICKS
        set(value) {
            val clamped = value.coerceIn(0, MASK_PHASING_CLEARANCE_TICKS)
            stateFlags = (stateFlags and (MASK_PHASING_CLEARANCE_TICKS shl SHIFT_PHASING_CLEARANCE_TICKS).inv()) or
                (clamped shl SHIFT_PHASING_CLEARANCE_TICKS)
        }

    /** Consecutive ticks blocked by >6-layer doorway saturation in `FactoryExit` (0..15). */
    var ejectSaturationStreak: Int
        get() = (stateFlags ushr SHIFT_EJECT_SATURATION) and MASK_EJECT_SATURATION
        set(value) {
            val clamped = value.coerceIn(0, MASK_EJECT_SATURATION)
            stateFlags = (stateFlags and (MASK_EJECT_SATURATION shl SHIFT_EJECT_SATURATION).inv()) or
                (clamped shl SHIFT_EJECT_SATURATION)
        }

    /** True when the previous `PostArrivalSoftHullRelaxation` pass achieved zero net displacement. */
    var softRelaxationClamped: Boolean
        get() = (stateFlags and FLAG_SOFT_RELAXATION_CLAMPED) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_SOFT_RELAXATION_CLAMPED else stateFlags and FLAG_SOFT_RELAXATION_CLAMPED.inv()
        }

    /** True when severe straggler decoupling released this unit from pacing drag on its cohort. */
    var cohortPacingDecoupled: Boolean
        get() = (stateFlags and FLAG_COHORT_PACING_DECOUPLED) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_COHORT_PACING_DECOUPLED else stateFlags and FLAG_COHORT_PACING_DECOUPLED.inv()
        }

    var ownerTeamResolved: Boolean
        get() = (stateFlags and FLAG_OWNER_TEAM_RESOLVED) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_OWNER_TEAM_RESOLVED else stateFlags and FLAG_OWNER_TEAM_RESOLVED.inv()
        }

    private var _movementRequested: Boolean
        get() = (stateFlags and FLAG_MOVEMENT_REQUESTED) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_MOVEMENT_REQUESTED else stateFlags and FLAG_MOVEMENT_REQUESTED.inv()
        }

    internal fun setMovementRequestedRaw(value: Boolean) {
        _movementRequested = value
    }

    private fun ensureSubmersible(): SubmersibleRuntime {
        val cur = submersibleRuntime
        if (cur == null) {
            return SubmersibleRuntime(
                surfacePresentation = !SubmarineMotion.isSubmersible(definition) || height >= UnitLocomotion.SUBMERGED_DEPTH,
                amphibiousState = if (definition.amphibiousJet != null) AmphibiousJetState() else null,
            ).also {
                it.ownerEpoch = copyEpoch
                submersibleRuntime = it
            }
        }
        if (cur.ownerEpoch != copyEpoch) {
            return cur.copy().also {
                it.ownerEpoch = copyEpoch
                submersibleRuntime = it
            }
        }
        return cur
    }

    private fun ensureFlight(): FlightRuntime {
        val cur = flightRuntime
        if (cur == null) {
            return FlightRuntime(
                rotorHeightOffset = if (definition.rotor == null) 0.0 else 0.1,
            ).also {
                it.ownerEpoch = copyEpoch
                flightRuntime = it
            }
        }
        if (cur.ownerEpoch != copyEpoch) {
            return cur.copy().also {
                it.ownerEpoch = copyEpoch
                flightRuntime = it
            }
        }
        return cur
    }

    private fun ensureBuilder(): BuilderRuntime {
        val cur = builderRuntime
        if (cur == null) {
            return BuilderRuntime().also {
                it.ownerEpoch = copyEpoch
                builderRuntime = it
            }
        }
        if (cur.ownerEpoch != copyEpoch) {
            return cur.copy().also {
                it.ownerEpoch = copyEpoch
                builderRuntime = it
            }
        }
        return cur
    }

    private fun ensureAttachment(): AttachmentRuntime {
        val cur = attachmentRuntime
        if (cur == null) {
            return AttachmentRuntime().also {
                it.ownerEpoch = copyEpoch
                attachmentRuntime = it
            }
        }
        if (cur.ownerEpoch != copyEpoch) {
            return cur.copy().also {
                it.ownerEpoch = copyEpoch
                attachmentRuntime = it
            }
        }
        return cur
    }

    private fun ensureSpecial(): SpecialSystemsRuntime {
        val cur = specialRuntime
        if (cur == null) {
            return SpecialSystemsRuntime().also {
                it.ownerEpoch = copyEpoch
                specialRuntime = it
            }
        }
        if (cur.ownerEpoch != copyEpoch) {
            return cur.forkCopy().also {
                it.ownerEpoch = copyEpoch
                specialRuntime = it
            }
        }
        return cur
    }

    /** COW-isolated origin scrubber for fog-safe forward-search clones (`ENG-P027-008`). */
    internal fun clearOriginsForFork(clearProduction: Boolean, clearScout: Boolean) {
        val cur = specialRuntime ?: return
        if ((!clearProduction || cur.productionOrigin == null) && (!clearScout || cur.scoutOrigin == null)) return
        val owned = ensureSpecial()
        if (clearProduction) owned.productionOrigin = null
        if (clearScout) owned.scoutOrigin = null
    }

    /** Returns an epoch-isolated mutable [MutablePointDefense] for in-place energy/exhaustion writes. */
    internal fun ensureMutablePointDefense(): MutablePointDefense? {
        if (specialRuntime?.pointDefense == null) return null
        return ensureSpecial().pointDefense
    }

    internal fun ensureBuilderForConversion(target: UnitDefinition) {
        if (target.builder == null) {
            builderRuntime = null
        } else {
            val cur = builderRuntime
            if (cur == null) {
                builderRuntime = BuilderRuntime.initial(target)?.also { it.ownerEpoch = copyEpoch }
            } else if (cur.ownerEpoch != copyEpoch) {
                builderRuntime = cur.copy().also { it.ownerEpoch = copyEpoch }
            }
        }
    }

    /** Short-lived, read-only planning snapshot. Movement skips wrecks. */
    fun forkCopy(): MutableUnit = forkCopy(copyEpoch + 1L, copyWeapons = alive)

    /** A search world owns even the wrecks' weapons: it resets implicit random state. */
    fun forkCopy(nextEpoch: Long): MutableUnit = forkCopy(nextEpoch, copyWeapons = true)

    private fun forkCopy(nextEpoch: Long, copyWeapons: Boolean): MutableUnit {
        shareComponents()
        val clonedCombat = if (copyWeapons) combat?.copy() else combat
        val clonedNamed = if (copyWeapons) {
            namedWeaponSlots?.let { weapons ->
                Array(weapons.size) { i ->
                    val state = weapons[i]
                    if (state === combat) checkNotNull(clonedCombat) else state.copy()
                }
            }
        } else {
            namedWeaponSlots
        }
        return copy(
            combat = clonedCombat,
            namedWeaponSlots = clonedNamed,
            submersibleRuntime = submersibleRuntime,
            flightRuntime = flightRuntime,
            builderRuntime = builderRuntime,
            attachmentRuntime = attachmentRuntime,
            specialRuntime = specialRuntime,
        ).also {
            it.copyEpoch = nextEpoch
            it.slotIndex = slotIndex
        }
    }

    private fun shareComponents(shareFlight: Boolean = true, shareBuilder: Boolean = true, shareSpecial: Boolean = true) {
        submersibleRuntime?.let { it.ownerEpoch = SHARED_OWNER_EPOCH }
        if (shareFlight) flightRuntime?.let { it.ownerEpoch = SHARED_OWNER_EPOCH }
        if (shareBuilder) builderRuntime?.let { it.ownerEpoch = SHARED_OWNER_EPOCH }
        attachmentRuntime?.let { it.ownerEpoch = SHARED_OWNER_EPOCH }
        if (shareSpecial) specialRuntime?.let { it.ownerEpoch = SHARED_OWNER_EPOCH }
        nav.markShared()
    }

    /** Scalar shell belongs to one recyclable lane. Components detach on first mutation. */
    internal fun copyFrom(source: MutableUnit, nextEpoch: Long) {
        // A recently written component has a single owner. Only overwrite a private buffer
        // from this lane. A search fork or a silent component marks both sides shared.
        val flight = source.flightRuntime
        val builder = source.builderRuntime
        val hotFlight = flight != null && source.copyEpoch > 0 && flight.ownerEpoch == source.copyEpoch
        val hotBuilder = builder != null && source.copyEpoch > 0 && builder.ownerEpoch == source.copyEpoch &&
            (source.definition.income != null || source.definition.builder != null ||
                source.definition.maintenance != null || builder.constructionProgress < 1f)
        val special = source.specialRuntime
        source.shareComponents(!hotFlight, !hotBuilder, shareSpecial = false)
        unitId = source.unitId
        ownerPlayerId = source.ownerPlayerId
        typeId = source.typeId
        definition = source.definition
        position = source.position
        heading = source.heading
        speed = source.speed
        angularVelocity = source.angularVelocity
        nav = source.nav
        movementState = source.movementState
        health = source.health
        height = source.height
        objectId = source.objectId
        updateKey = source.updateKey
        birthRemaining = source.birthRemaining
        stateFlags = source.stateFlags
        terrainFactor = source.terrainFactor
        lastAttackPathAttemptStep = source.lastAttackPathAttemptStep
        taskQueue = source.taskQueue
        attackCommand = source.attackCommand
        sharedWeaponTargetId = source.sharedWeaponTargetId
        tacticalCombatTargetId = source.tacticalCombatTargetId
        submersibleRuntime = source.submersibleRuntime
        flightRuntime = if (hotFlight) {
            val buffer = flightRuntime?.takeIf { it.ownerEpoch == copyEpoch && it !== flight } ?: FlightRuntime()
            buffer.overwriteFrom(checkNotNull(flight), nextEpoch)
        } else flight
        builderRuntime = if (hotBuilder) {
            val buffer = builderRuntime?.takeIf { it.ownerEpoch == copyEpoch && it !== builder } ?: BuilderRuntime()
            buffer.overwriteFrom(checkNotNull(builder), nextEpoch)
        } else builder
        attachmentRuntime = source.attachmentRuntime
        specialRuntime = if (special != null) {
            val buffer = specialRuntime?.takeIf { it.ownerEpoch == copyEpoch && it !== special } ?: SpecialSystemsRuntime()
            buffer.overwriteFrom(special, nextEpoch)
        } else null
        _localProgressTime = source._localProgressTime
        _lastAvoidHeadingDeg = source._lastAvoidHeadingDeg
        ownerTeamId = source.ownerTeamId
        worldId = source.worldId
        slotIndex = source.slotIndex
        copyEpoch = nextEpoch
    }

    private companion object {
        const val SHARED_OWNER_EPOCH: Long = -1L
        const val FLAG_BODY_REVERSING: Int = 1 shl 0
        const val FLAG_OVER_LIQUID: Int = 1 shl 1
        const val FLAG_DEATH_PENDING: Int = 1 shl 2
        const val FLAG_HOLD_POSITION: Int = 1 shl 3
        const val FLAG_CENTRIFUGAL_EJECTING: Int = 1 shl 4
        const val FLAG_FACTORY_EXIT_PHASING: Int = 1 shl 5
        const val FLAG_PHASING_CENTER_IN_BUILDING: Int = 1 shl 6
        const val SHIFT_EJECT_SATURATION: Int = 7
        const val MASK_EJECT_SATURATION: Int = 0xF
        const val FLAG_SOFT_RELAXATION_CLAMPED: Int = 1 shl 11
        const val FLAG_PHASING_FRIENDLY_CLEARANCE: Int = 1 shl 12
        const val SHIFT_PHASING_CLEARANCE_TICKS: Int = 13
        const val MASK_PHASING_CLEARANCE_TICKS: Int = 0xFF
        const val FLAG_COHORT_PACING_DECOUPLED: Int = 1 shl 21
        const val FLAG_MOVEMENT_REQUESTED: Int = 1 shl 22
        const val FLAG_OWNER_TEAM_RESOLVED: Int = 1 shl 23
    }

    var submarineSurfaceIntent: Boolean
        get() = submersibleRuntime?.surfaceIntent ?: false
        set(v) { if (submersibleRuntime == null && !v) return; ensureSubmersible().surfaceIntent = v }

    var submarineVerticalSpeed: Float
        get() = submersibleRuntime?.verticalSpeed ?: 0f
        set(v) { if (submersibleRuntime == null && v == 0f) return; ensureSubmersible().verticalSpeed = v }

    var submarineSurfacePresentation: Boolean
        get() = submersibleRuntime?.surfacePresentation ?: (!SubmarineMotion.isSubmersible(definition) || height >= UnitLocomotion.SUBMERGED_DEPTH)
        set(v) {
            val defaultVal = !SubmarineMotion.isSubmersible(definition) || height >= UnitLocomotion.SUBMERGED_DEPTH
            if (submersibleRuntime == null && v == defaultVal) return
            ensureSubmersible().surfacePresentation = v
        }

    var amphibiousState: AmphibiousJetState?
        get() = submersibleRuntime?.amphibiousState
        set(v) { if (submersibleRuntime == null && v == null) return; ensureSubmersible().amphibiousState = v }

    var heightPhase: Double
        get() = flightRuntime?.heightPhase ?: 0.0
        set(v) { if (flightRuntime == null && v == 0.0) return; ensureFlight().heightPhase = v }

    var flightIdleTime: Float
        get() = flightRuntime?.flightIdleTime ?: 0f
        set(v) { if (flightRuntime == null && v == 0f) return; ensureFlight().flightIdleTime = v }

    var bomberApproach: BomberApproach?
        get() = flightRuntime?.bomberApproach
        set(v) { if (flightRuntime == null && v == null) return; ensureFlight().bomberApproach = v }

    var flightVelocity: Position
        get() = flightRuntime?.flightVelocity ?: FlightRuntime.ZERO_POS
        set(v) { if (flightRuntime == null && v == FlightRuntime.ZERO_POS) return; ensureFlight().flightVelocity = v }

    var rotorPhase: Double
        get() = flightRuntime?.rotorPhase ?: 0.0
        set(v) { if (flightRuntime == null && v == 0.0) return; ensureFlight().rotorPhase = v }

    var rotorHeightOffset: Double
        get() = flightRuntime?.rotorHeightOffset ?: if (definition.rotor == null) 0.0 else 0.1
        set(v) {
            val defaultVal = if (definition.rotor == null) 0.0 else 0.1
            if (flightRuntime == null && v == defaultVal) return
            ensureFlight().rotorHeightOffset = v
        }

    var flightLanded: Boolean
        get() = flightRuntime?.flightLanded ?: false
        set(v) { if (flightRuntime == null && !v) return; ensureFlight().flightLanded = v }

    var flightLandedInWater: Boolean
        get() = flightRuntime?.flightLandedInWater ?: false
        set(v) { if (flightRuntime == null && !v) return; ensureFlight().flightLandedInWater = v }

    var sinkSpeed: Float
        get() = flightRuntime?.sinkSpeed ?: 0f
        set(v) { if (flightRuntime == null && v == 0f) return; ensureFlight().sinkSpeed = v }

    var waterSettled: Boolean
        get() = flightRuntime?.waterSettled ?: false
        set(v) { if (flightRuntime == null && !v) return; ensureFlight().waterSettled = v }

    var constructionProgress: Float
        get() = builderRuntime?.constructionProgress ?: 1f
        set(v) { if (builderRuntime == null && v == 1f) return; ensureBuilder().constructionProgress = v }

    var constructionElapsed: Float
        get() = builderRuntime?.constructionElapsed ?: 0f
        set(v) { if (builderRuntime == null && v == 0f) return; ensureBuilder().constructionElapsed = v }

    var constructionRetryTime: Int
        get() = builderRuntime?.constructionRetryTime ?: -9999
        set(v) { if (builderRuntime == null && v == -9999) return; ensureBuilder().constructionRetryTime = v }

    var constructionPreparation: Float
        get() = builderRuntime?.constructionPreparation ?: 0f
        set(v) { if (constructionPreparation.toRawBits() == v.toRawBits() || builderRuntime == null && v == 0f) return; ensureBuilder().constructionPreparation = v }

    var constructionWorking: Boolean
        get() = builderRuntime?.constructionWorking ?: false
        set(v) { if (constructionWorking == v) return; ensureBuilder().constructionWorking = v }

    var nanoHeading: Double?
        get() = builderRuntime?.nanoHeading
        set(v) { if (builderRuntime == null && v == null) return; ensureBuilder().nanoHeading = v }

    var previousWorkTargetActive: Boolean
        get() = builderRuntime?.previousWorkTargetActive ?: false
        set(v) { if (previousWorkTargetActive == v) return; ensureBuilder().previousWorkTargetActive = v }

    var repairScanElapsed: Float
        get() = builderRuntime?.repairScanElapsed ?: 0f
        set(v) { if (builderRuntime == null && v == 0f) return; ensureBuilder().repairScanElapsed = v }

    var reclaimed: Boolean
        get() = builderRuntime?.reclaimed ?: false
        set(v) { if (reclaimed == v) return; ensureBuilder().reclaimed = v }

    var incomeElapsed: Float
        get() = builderRuntime?.incomeElapsed ?: 0f
        set(v) { if (builderRuntime == null && v == 0f) return; ensureBuilder().incomeElapsed = v }

    var productionSide: Boolean
        get() = builderRuntime?.productionSide ?: false
        set(v) { if (productionSide == v) return; ensureBuilder().productionSide = v }

    var factoryRally: Position?
        get() = builderRuntime?.factoryRally
        set(v) { if (builderRuntime == null && v == null) return; ensureBuilder().factoryRally = v }

    var autoRecruitCooldownUntilStep: Long
        get() = builderRuntime?.autoRecruitCooldownUntilStep ?: -1L
        set(v) { if (builderRuntime == null && v < 0L) return; ensureBuilder().autoRecruitCooldownUntilStep = v }

    var autoRebalanceCooldownUntilStep: Long
        get() = builderRuntime?.autoRebalanceCooldownUntilStep ?: -1L
        set(v) { if (builderRuntime == null && v < 0L) return; ensureBuilder().autoRebalanceCooldownUntilStep = v }

    var touchdownYieldWaitStartStep: Long
        get() = builderRuntime?.touchdownYieldWaitStartStep ?: -1L
        set(v) { if (builderRuntime == null && v < 0L) return; ensureBuilder().touchdownYieldWaitStartStep = v }

    var touchdownYieldWaitBlueprintId: String?
        get() = builderRuntime?.touchdownYieldWaitBlueprintId
        set(v) { if (builderRuntime == null && v == null) return; ensureBuilder().touchdownYieldWaitBlueprintId = v }

    internal fun resetTouchdownYieldWait() {
        val cur = builderRuntime ?: return
        if (cur.touchdownYieldWaitStartStep >= 0L || cur.touchdownYieldWaitBlueprintId != null) {
            val mutable = ensureBuilder()
            mutable.touchdownYieldWaitStartStep = -1L
            mutable.touchdownYieldWaitBlueprintId = null
        }
    }

    var autoUpgradeChain: List<String>
        get() = builderRuntime?.autoUpgradeChain ?: emptyList()
        set(v) { if (builderRuntime == null && v.isEmpty()) return; ensureBuilder().autoUpgradeChain = v }

    var attachment: AttachmentBinding?
        get() = attachmentRuntime?.attachment
        set(v) { if (attachmentRuntime == null && v == null) return; ensureAttachment().attachment = v }

    var sandboxPreservesPositiveAttachmentHealth: Boolean
        get() = attachmentRuntime?.sandboxPreservesPositiveAttachmentHealth ?: false
        set(v) { if (attachmentRuntime == null && !v) return; ensureAttachment().sandboxPreservesPositiveAttachmentHealth = v }

    var attachmentIds: Map<Int, String>
        get() = attachmentRuntime?.attachmentIds ?: emptyMap()
        set(v) { if (attachmentRuntime == null && v.isEmpty()) return; ensureAttachment().attachmentIds = v }

    var attachmentOffsets: Map<Int, Position>
        get() = attachmentRuntime?.attachmentOffsets ?: emptyMap()
        set(v) { if (attachmentRuntime == null && v.isEmpty()) return; ensureAttachment().attachmentOffsets = v }

    var openingFallSpeed: Float
        get() = attachmentRuntime?.openingFallSpeed ?: 0f
        set(v) { if (attachmentRuntime == null && v == 0f) return; ensureAttachment().openingFallSpeed = v }

    var selectedAttachmentSlot: Int?
        get() = attachmentRuntime?.selectedAttachmentSlot
        set(v) { if (attachmentRuntime == null && v == null) return; ensureAttachment().selectedAttachmentSlot = v }

    var attachmentMoveSpeed: Double?
        get() = attachmentRuntime?.attachmentMoveSpeed
        set(v) { if (attachmentRuntime == null && v == null) return; ensureAttachment().attachmentMoveSpeed = v }

    var attachmentOrder: AttachmentOrder?
        get() = attachmentRuntime?.attachmentOrder
        set(v) { if (attachmentRuntime == null && v == null) return; ensureAttachment().attachmentOrder = v }

    var attachmentCooldown: Float
        get() = attachmentRuntime?.attachmentCooldown ?: 0f
        set(v) { if (attachmentRuntime == null && v == 0f) return; ensureAttachment().attachmentCooldown = v }

    var attachmentAutomaticCooldown: Float
        get() = attachmentRuntime?.attachmentAutomaticCooldown ?: 0f
        set(v) { if (attachmentRuntime == null && v == 0f) return; ensureAttachment().attachmentAutomaticCooldown = v }

    var attachmentLaserExhausted: Boolean
        get() = attachmentRuntime?.attachmentLaserExhausted ?: false
        set(v) { if (attachmentRuntime == null && !v) return; ensureAttachment().attachmentLaserExhausted = v }

    var attachmentInterceptor: AttachmentInterceptorState
        get() = attachmentRuntime?.attachmentInterceptor ?: AttachmentRuntime.DEFAULT_INTERCEPTOR
        set(v) { if (attachmentRuntime == null && v == AttachmentRuntime.DEFAULT_INTERCEPTOR) return; ensureAttachment().attachmentInterceptor = v }

    var blinkRequest: Position?
        get() = attachmentRuntime?.blinkRequest
        set(v) { if (attachmentRuntime == null && v == null) return; ensureAttachment().blinkRequest = v }

    var blinkCooldownUntil: Double
        get() = attachmentRuntime?.blinkCooldownUntil ?: 0.0
        set(v) { if (attachmentRuntime == null && v == 0.0) return; ensureAttachment().blinkCooldownUntil = v }

    var blinkUnlocked: Boolean
        get() = attachmentRuntime?.blinkUnlocked ?: false
        set(v) { if (attachmentRuntime == null && !v) return; ensureAttachment().blinkUnlocked = v }

    var spiderBlink: SpiderBlink?
        get() = attachmentRuntime?.spiderBlink
        set(v) { if (attachmentRuntime == null && v == null) return; ensureAttachment().spiderBlink = v }

    val productionOrigin: ProducedOrigin? get() = specialRuntime?.productionOrigin
    val scoutOrigin: ScoutOrigin? get() = specialRuntime?.scoutOrigin

    var carriedBy: String?
        get() = specialRuntime?.carriedBy
        set(v) { if (specialRuntime == null && v == null) return; ensureSpecial().carriedBy = v }

    var transportState: TransportState?
        get() = specialRuntime?.transportState
        set(v) { if (specialRuntime == null && v == null) return; ensureSpecial().transportState = v }

    var transportExit: TransportExitObservation?
        get() = specialRuntime?.transportExit
        set(v) { if (specialRuntime == null && v == null) return; ensureSpecial().transportExit = v }

    var nativeTransportPlacement: Boolean
        get() = specialRuntime?.nativeTransportPlacement ?: false
        set(v) { if (nativeTransportPlacement == v) return; ensureSpecial().nativeTransportPlacement = v }

    var customActionState: CustomActionState
        get() = specialRuntime?.customActionState ?: SpecialSystemsRuntime.DEFAULT_CUSTOM_ACTION
        set(v) { if (specialRuntime == null && v == SpecialSystemsRuntime.DEFAULT_CUSTOM_ACTION) return; ensureSpecial().customActionState = v }

    var ordnance: OrdnanceState
        get() = specialRuntime?.ordnance ?: SpecialSystemsRuntime.DEFAULT_ORDNANCE
        set(v) { if (specialRuntime == null && v == SpecialSystemsRuntime.DEFAULT_ORDNANCE) return; ensureSpecial().ordnance = v }

    var pointDefense: MutablePointDefense?
        get() = specialRuntime?.pointDefense
        set(value) {
            val cur = specialRuntime
            if (cur == null && value == null) return
            if (cur != null && value != null && value === cur.pointDefense && cur.ownerEpoch != copyEpoch) {
                ensureSpecial()
                return
            }
            ensureSpecial().pointDefense = value
        }

    var shield: Float
        get() = specialRuntime?.shield ?: 0f
        set(v) { if (specialRuntime == null && v == 0f) return; ensureSpecial().shield = v }

    var shieldDisplayDamage: Float
        get() = specialRuntime?.shieldDisplayDamage ?: 0f
        set(v) { if (specialRuntime == null && v == 0f) return; ensureSpecial().shieldDisplayDamage = v }

    internal var terrainSpeedMultiplier: Double
        get() = terrainFactor * (effectiveStats?.speed ?: 1.0)
        set(value) { terrainFactor = value }

    internal var effectiveStats: StatPatch?
        get() = specialRuntime?.effectiveStats
        set(value) { if (effectiveStats !== value) ensureSpecial().effectiveStats = value }

    internal val energyLimit: Float
        get() = effectiveStats?.extra?.get("maxenergy")?.toFloat() ?: definition.energyCapacity

    var energy: Float
        get() = specialRuntime?.energy ?: 0f
        set(v) { if (specialRuntime == null && v == 0f) return; ensureSpecial().energy = v }

    var energyRecharging: Boolean
        get() = specialRuntime?.energyRecharging ?: false
        set(v) { if (energyRecharging == v) return; ensureSpecial().energyRecharging = v }

    var mechState: MechState?
        get() = specialRuntime?.mechState
        set(v) { if (specialRuntime == null && v == null) return; ensureSpecial().mechState = v }

    var destroyedWithoutHealth: Boolean
        get() = specialRuntime?.destroyedWithoutHealth ?: false
        set(v) { if (destroyedWithoutHealth == v) return; ensureSpecial().destroyedWithoutHealth = v }
    val immortalTarget: Boolean get() = specialRuntime?.immortalTarget ?: false
    val exhibitionPedestal: Boolean get() = specialRuntime?.exhibitionPedestal ?: false
    val pacifistShowcase: Boolean get() = specialRuntime?.pacifistShowcase ?: false
    val exhibitionHoldPosition: Boolean get() = specialRuntime?.exhibitionHoldPosition ?: false
    val exhibitionKeepAlive: Boolean get() = specialRuntime?.exhibitionKeepAlive ?: false
    val moveTarget: Position? get() = nav.moveTarget
    val motionContract: MotionContract? get() = nav.motionContract
    val nearestMoveTarget: Position? get() = nav.nearestMoveTarget
    val nearestMoveIsGroup: Boolean get() = nav.nearestMoveIsGroup
    val moveArrival: MoveArrival? get() = nav.moveArrival
    val pathPoints: List<Position> get() = nav.pathPoints
    val originMoveId: String? get() = nav.originMoveId
    val originAtStep: Long? get() = nav.originAtStep
    val lastPlannedKnowledgeRevision: Long get() = nav.lastPlannedKnowledgeRevision
    val lastPlannedBuildingRevision: Long get() = nav.lastPlannedBuildingRevision
    val nearTargetTime: Double get() = nav.nearTargetTime
    val routeContinuation: RouteContinuation? get() = nav.routeContinuation
    val stalledRouteTicks: Long get() = nav.stalledRouteTicks
    val hardContactLimitedTicks: Long get() = nav.hardContactLimitedTicks
    val routeTranslationClipped: Boolean get() = nav.routeTranslationClipped
    val followsManeuverRoute: Boolean get() = nav.followsManeuverRoute
    val maneuverTurnWaypoint: Position? get() = nav.maneuverTurnWaypoint
    val lastManeuverContactRepair: Long? get() = nav.lastManeuverContactRepair
    val routeOccupantIds: List<String> get() = nav.routeOccupantIds
    val passageEntry: PassageEntry? get() = nav.passageEntry
    val indexedLandingBody: LandingOccupancy.IndexedBody? get() = nav.indexedLandingBody
    val landingMember: LandingMember? get() = nav.landingMember
    val adoptedRouteRevision: Long get() = nav.adoptedRouteRevision
    val localProgressTime: Double get() = _localProgressTime
    val lastAvoidHeadingDeg: Double? get() = _lastAvoidHeadingDeg
    val movementRequested: Boolean get() = _movementRequested
    val terrainCorrectionTime: Double get() = nav.terrainCorrectionTime
    val terrainClearSteps: Int get() = nav.terrainClearSteps
    val terrainOnlyStall: Boolean get() = nav.terrainOnlyStall
    val optimisticSteerTarget: Position? get() = nav.optimisticSteerTarget
    val cohortEscortYielding: Boolean get() = nav.cohortEscortYielding
    val repairBackoffStep: Long get() = nav.repairBackoffStep
    val repairConsecutiveFailures: Int get() = nav.repairConsecutiveFailures
    val singleNodePathCount: Byte get() = nav.requestAudit.singleNodePathCount
    val logicalRequestX: Float? get() = nav.requestAudit.logicalRequestX
    val logicalRequestY: Float? get() = nav.requestAudit.logicalRequestY
    val pendingPathNodeCounts: List<Int> get() = nav.requestAudit.pendingPathNodeCounts
    val consumedPathNodeCounts: List<Int> get() = nav.requestAudit.consumedPathNodeCounts
    val qBeforeDispatch: Byte get() = nav.requestAudit.qBeforeDispatch
    val producerId: String? get() = productionOrigin?.producerId
    val reversing: Boolean get() = mechState?.reversing ?: bodyReversing
    val alive: Boolean get() = !destroyedWithoutHealth && (deathPending || health == null || checkNotNull(health) > 0.0)
    val tasks: List<UnitTask> get() = taskQueue.tasks
    val headTask: UnitTask? get() = taskQueue.head
    val secondTask: UnitTask? get() = taskQueue.second
    var primaryCombatTargetId: String?
        get() = if (namedWeaponSlots != null) sharedWeaponTargetId else combat?.targetId
        set(value) {
            if (namedWeaponSlots != null) sharedWeaponTargetId = value else combat?.targetId = value
        }
    fun clearWeaponTargets() {
        sharedWeaponTargetId = null
        val slots = namedWeaponSlots
        if (slots != null) {
            for (i in slots.indices) {
                val state = slots[i]
                state.targetId = null
                state.aimReady = false
            }
        } else {
            val state = combat
            if (state != null) {
                state.targetId = null
                state.aimReady = false
            }
        }
    }

    inline fun updateNavigation(transform: (UnitNavigationState) -> UnitNavigationState) {
        val prevMoveId = nav.originMoveId
        val next = transform(nav)
        if (next !== nav) {
            nav = next
            if (next.originMoveId != prevMoveId) {
                ejectSaturationStreak = 0
                softRelaxationClamped = false
            }
        }
    }

    /** End the command while preserving linear/angular speed for the existing coasting rule. */
    fun cancelRoute(clearRequested: Boolean = false) {
        nav = nav.cancelRoute()
        ejectSaturationStreak = 0
        softRelaxationClamped = false
        _localProgressTime = 0.0
        _lastAvoidHeadingDeg = null
        if (clearRequested) _movementRequested = false
        movementState = if (speed != 0.0) MovementState.DECELERATING else MovementState.IDLE
    }

    /** No usable physical route; a still-active logical approach may remain. */
    fun pauseRoute() {
        nav = nav.pauseRoute()
        _localProgressTime = 0.0
        _lastAvoidHeadingDeg = null
        movementState = if (speed != 0.0) MovementState.DECELERATING else MovementState.IDLE
    }

    /** Replanning and repair preserve command identity, completion time and terrain history. */
    fun adoptRoute(
        points: List<Position>,
        logicalTarget: Position,
        knowledgeRevision: Long,
        buildingRevision: Long = -1L,
        occupantIds: List<String> = emptyList(),
        repairReset: Boolean = false,
    ) {
        nav = nav.adoptTrackedRoute(
            points = points,
            logicalTarget = logicalTarget,
            knowledgeRevision = knowledgeRevision,
            buildingRevision = buildingRevision,
            occupantIds = occupantIds,
            repairReset = repairReset,
        )
        _localProgressTime = 0.0
        _lastAvoidHeadingDeg = null
        movementState = MovementState.MOVING
    }

    fun advanceLocalProgress(delta: Double) {
        _localProgressTime += delta
    }

    fun resetLocalProgress(clearAvoidHeading: Boolean = false) {
        _localProgressTime = 0.0
        if (clearAvoidHeading) _lastAvoidHeadingDeg = null
    }

    fun recordAvoidHeading(headingDeg: Double?) {
        _lastAvoidHeadingDeg = headingDeg
    }

    fun requestMovement(target: Position) {
        _movementRequested = true
        val updated = nav.requestAudit.recordLogicalTarget(target)
        if (updated !== nav.requestAudit) nav = nav.copy(requestAudit = updated)
    }

    fun beginMovementStep(): Boolean {
        val previous = _movementRequested
        _movementRequested = false
        return previous
    }

    fun clearMovementRequested() {
        _movementRequested = false
    }

    fun snapshotDispatchWindow() {
        val updated = nav.requestAudit.snapshotDispatchWindow()
        if (updated !== nav.requestAudit) nav = nav.copy(requestAudit = updated)
    }

    /** Count each real acceptance only after this worker's activity dispatch. */
    fun finishMovementRequest() {
        val updated = nav.requestAudit.finishMovementStep(_movementRequested)
        if (updated !== nav.requestAudit) nav = nav.copy(requestAudit = updated)
    }

    fun clearMoveOrigin() {
        nav = nav.clearMoveOrigin()
        _localProgressTime = 0.0
        _lastAvoidHeadingDeg = null
    }
}
