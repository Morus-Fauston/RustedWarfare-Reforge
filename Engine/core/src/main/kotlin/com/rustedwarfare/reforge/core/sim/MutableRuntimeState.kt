package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.CustomBallisticProfile
import com.rustedwarfare.reforge.core.content.DeathExplosionProfile
import com.rustedwarfare.reforge.core.content.GroundProjectileProfile
import com.rustedwarfare.reforge.core.content.NativeMissileProfile
import com.rustedwarfare.reforge.core.content.ScoutPayloadStage
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.*

/** One immutable origin shared by candidate copies; never a player DTO. */
internal data class ProducedOrigin(
    val producerId: String,
    val factoryTypeId: String,
    val unitTypeId: String,
    val exitProfile: com.rustedwarfare.reforge.core.content.FactoryExitProfile? = null,
)
internal data class ScoutOrigin(val sourceUnitId: String, val projectileId: Long)

internal data class SubmersibleRuntime(
    var surfaceIntent: Boolean = false,
    var verticalSpeed: Float = 0f,
    var surfacePresentation: Boolean = true,
    var amphibiousState: AmphibiousJetState? = null,
) {
    internal var ownerEpoch: Long = 0L

    companion object {
        fun initial(definition: UnitDefinition, height: Double): SubmersibleRuntime? {
            val sub = SubmarineMotion.isSubmersible(definition)
            val amp = definition.amphibiousJet != null
            if (!sub && !amp) return null
            return SubmersibleRuntime(
                surfacePresentation = !sub || height >= UnitLocomotion.SUBMERGED_DEPTH,
                amphibiousState = if (amp) AmphibiousJetState() else null,
            )
        }
    }
}

internal data class FlightRuntime(
    var heightPhase: Double = 0.0,
    var flightIdleTime: Float = 0f,
    var bomberApproach: BomberApproach? = null,
    var flightVelocity: Position = Position(0.0, 0.0),
    var rotorPhase: Double = 0.0,
    var rotorHeightOffset: Double = 0.0,
    var flightLanded: Boolean = false,
    var flightLandedInWater: Boolean = false,
    var sinkSpeed: Float = 0f,
    var waterSettled: Boolean = false,
) {
    internal var ownerEpoch: Long = 0L

    companion object {
        val ZERO_POS = Position(0.0, 0.0)

        fun initial(definition: UnitDefinition): FlightRuntime? {
            if (definition.movement.flight == null &&
                definition.movement.hover == null &&
                definition.rotor == null &&
                definition.effectiveVerticalPose == null
            ) return null
            return FlightRuntime(
                rotorHeightOffset = if (definition.rotor == null) 0.0 else 0.1,
            )
        }
    }
}

internal data class BuilderRuntime(
    var constructionProgress: Float = 1f,
    var constructionElapsed: Float = 0f,
    var constructionRetryTime: Int = -9999,
    var constructionPreparation: Float = 0f,
    var constructionWorking: Boolean = false,
    var nanoHeading: Double? = null,
    var previousWorkTargetActive: Boolean = false,
    /** Native r.d is independent of the work preparation and Stop fields. */
    var repairScanElapsed: Float = 0f,
    var reclaimed: Boolean = false,
    var incomeElapsed: Float = 0f,
    var productionSide: Boolean = false,
    var factoryRally: Position? = null,
    var autoRecruitCooldownUntilStep: Long = -1L,
    var autoRebalanceCooldownUntilStep: Long = -1L,
    var touchdownYieldWaitStartStep: Long = -1L,
    var touchdownYieldWaitBlueprintId: String? = null,
    var autoUpgradeChain: List<String> = emptyList(),
) {
    internal var ownerEpoch: Long = 0L

    companion object {
        fun initial(definition: UnitDefinition, constructionProgress: Float = 1f): BuilderRuntime? {
            if (constructionProgress == 1f &&
                definition.builder == null &&
                definition.maintenance == null &&
                definition.income == null &&
                definition.production == null
            ) return null
            return BuilderRuntime(constructionProgress = constructionProgress)
        }
    }
}

internal data class AttachmentRuntime(
    var attachment: AttachmentBinding? = null,
    var sandboxPreservesPositiveAttachmentHealth: Boolean = false,
    var attachmentIds: Map<Int, String> = emptyMap(),
    var attachmentOffsets: Map<Int, Position> = emptyMap(),
    var openingFallSpeed: Float = 0f,
    var selectedAttachmentSlot: Int? = null,
    var attachmentMoveSpeed: Double? = null,
    var attachmentOrder: AttachmentOrder? = null,
    var attachmentCooldown: Float = 0f,
    var attachmentAutomaticCooldown: Float = 0f,
    var attachmentLaserExhausted: Boolean = false,
    var attachmentInterceptor: AttachmentInterceptorState = AttachmentInterceptorState(),
    var blinkRequest: Position? = null,
    var blinkCooldownUntil: Double = 0.0,
    var blinkUnlocked: Boolean = false,
    var spiderBlink: SpiderBlink? = null,
) {
    internal var ownerEpoch: Long = 0L

    companion object {
        val DEFAULT_INTERCEPTOR = AttachmentInterceptorState()

        fun initial(definition: UnitDefinition): AttachmentRuntime? {
            if (definition.attachmentLayout == null &&
                definition.attachmentModule == null &&
                definition.blink == null
            ) return null
            return AttachmentRuntime()
        }
    }
}

internal data class SpecialSystemsRuntime(
    var productionOrigin: ProducedOrigin? = null,
    var scoutOrigin: ScoutOrigin? = null,
    var carriedBy: String? = null,
    var transportState: TransportState? = null,
    var transportExit: TransportExitObservation? = null,
    /** Native placement tests a terrain cell; retain its legal center until the body reenters the ordinary map inset. */
    var nativeTransportPlacement: Boolean = false,
    var customActionState: CustomActionState = DEFAULT_CUSTOM_ACTION,
    var ordnance: OrdnanceState = DEFAULT_ORDNANCE,
    var pointDefense: MutablePointDefense? = null,
    var shield: Float = 0f,
    var shieldDisplayDamage: Float = 0f,
    var energy: Float = 0f,
    var energyRecharging: Boolean = false,
    var mechState: MechState? = null,
    var destroyedWithoutHealth: Boolean = false,
    var immortalTarget: Boolean = false,
    var exhibitionPedestal: Boolean = false,
    var pacifistShowcase: Boolean = false,
    var exhibitionHoldPosition: Boolean = false,
    var exhibitionKeepAlive: Boolean = false,
) {
    internal var ownerEpoch: Long = 0L

    fun forkCopy(): SpecialSystemsRuntime = copy(pointDefense = pointDefense?.copy())

    companion object {
        val DEFAULT_CUSTOM_ACTION = CustomActionState()
        val DEFAULT_ORDNANCE = OrdnanceState()

        fun initial(
            definition: UnitDefinition,
            position: Position,
            heading: Double,
            productionOrigin: ProducedOrigin? = null,
            scoutOrigin: ScoutOrigin? = null,
            immortalTarget: Boolean = false,
            exhibitionPedestal: Boolean = false,
            pacifistShowcase: Boolean = false,
            exhibitionHoldPosition: Boolean = false,
            exhibitionKeepAlive: Boolean = false,
        ): SpecialSystemsRuntime? {
            val hasShield = definition.shield != null
            val hasEnergy = definition.energy != null
            val hasPd = definition.pointDefense != null
            val hasMech = definition.mech != null
            val hasTransport = definition.transport != null
            val hasNuke = definition.nuclearSilo != null
            val hasCustom = definition.customActions != null
            val hasShowcaseFlags = immortalTarget || exhibitionPedestal || pacifistShowcase ||
                exhibitionHoldPosition || exhibitionKeepAlive
            if (productionOrigin == null &&
                scoutOrigin == null &&
                !hasShield &&
                !hasEnergy &&
                !hasPd &&
                !hasMech &&
                !hasTransport &&
                !hasNuke &&
                !hasCustom &&
                !hasShowcaseFlags
            ) return null
            return SpecialSystemsRuntime(
                productionOrigin = productionOrigin,
                scoutOrigin = scoutOrigin,
                transportState = if (hasTransport) TransportState() else null,
                pointDefense = definition.pointDefense?.let { MutablePointDefense(it.initialEnergy) },
                shield = definition.shield?.takeUnless { it.startAtZero }?.maximum ?: 0f,
                energy = definition.energy?.maximum ?: 0f,
                mechState = MechMotion.initial(definition, position, heading),
                immortalTarget = immortalTarget,
                exhibitionPedestal = exhibitionPedestal,
                pacifistShowcase = pacifistShowcase,
                exhibitionHoldPosition = exhibitionHoldPosition,
                exhibitionKeepAlive = exhibitionKeepAlive,
            )
        }
    }
}

/** Read-only view retained solely for frozen `core.navigation` (`UnitMovementOrchestrator`); `core.sim` uses `namedWeaponSlots` directly. */
internal class NamedWeaponSlotView(private val slots: Array<MutableCombat>) {
    val values: List<MutableCombat> get() = slots.asList()
}

internal data class MutableUnit(
    val unitId: String,
    val ownerPlayerId: String,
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
    val objectId: Long? = null,
    val updateKey: String = unitId,
    var birthRemaining: Float = 0f,
    /** Packed per-unit boolean state flags (`bodyReversing`, `overLiquid`, `deathPending`, `holdPosition`, `centrifugalEjecting`, `factoryExitPhasing`). */
    var stateFlags: Int = 0,
    /** Custom instance j; retained when the normal locomotion-aim gate is closed. */
    var terrainSpeedMultiplier: Double = 1.0,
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
    private var _movementRequested: Boolean = false,
    var ownerTeamId: String? = null,
    var ownerTeamResolved: Boolean = false,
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
                stateFlags and (FLAG_FACTORY_EXIT_PHASING or FLAG_PHASING_CENTER_IN_BUILDING).inv()
            }
        }

    /** True while [factoryExitPhasing] is active and [position] still lies inside a live building footprint. */
    var phasingCenterInBuilding: Boolean
        get() = (stateFlags and FLAG_PHASING_CENTER_IN_BUILDING) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_PHASING_CENTER_IN_BUILDING else stateFlags and FLAG_PHASING_CENTER_IN_BUILDING.inv()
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

    /**
     * Per-step COW unit fork (`ENG-P024-003` Top 3): shares all 5 sub-runtimes by reference and
     * marks them with [SHARED_OWNER_EPOCH] (`-1L`) so BOTH the source unit (e.g., live unit after
     * a mid-step `MovementPlanningCoordinator` snapshot) AND the forked copy clone on first write,
     * preserving 100% snapshot isolation and atomic step rollback while eliminating 70%+ sub-runtime
     * allocations on stationary buildings and regular ground units.
     */
    fun forkCopy(nextEpoch: Long = copyEpoch + 1L): MutableUnit {
        submersibleRuntime?.let { it.ownerEpoch = SHARED_OWNER_EPOCH }
        flightRuntime?.let { it.ownerEpoch = SHARED_OWNER_EPOCH }
        builderRuntime?.let { it.ownerEpoch = SHARED_OWNER_EPOCH }
        attachmentRuntime?.let { it.ownerEpoch = SHARED_OWNER_EPOCH }
        specialRuntime?.let { it.ownerEpoch = SHARED_OWNER_EPOCH }
        nav.markShared()
        val isAlive = alive
        val clonedCombat = if (isAlive) combat?.copy() else combat
        val clonedNamed = if (isAlive) {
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
        ).also { it.copyEpoch = nextEpoch }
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
    }

    var submarineSurfaceIntent: Boolean
        get() = submersibleRuntime?.surfaceIntent ?: false
        set(value) {
            if (submersibleRuntime == null && !value) return
            ensureSubmersible().surfaceIntent = value
        }

    var submarineVerticalSpeed: Float
        get() = submersibleRuntime?.verticalSpeed ?: 0f
        set(value) {
            if (submersibleRuntime == null && value == 0f) return
            ensureSubmersible().verticalSpeed = value
        }

    var submarineSurfacePresentation: Boolean
        get() = submersibleRuntime?.surfacePresentation
            ?: (!SubmarineMotion.isSubmersible(definition) || height >= UnitLocomotion.SUBMERGED_DEPTH)
        set(value) {
            val defaultVal = !SubmarineMotion.isSubmersible(definition) || height >= UnitLocomotion.SUBMERGED_DEPTH
            if (submersibleRuntime == null && value == defaultVal) return
            ensureSubmersible().surfacePresentation = value
        }

    var amphibiousState: AmphibiousJetState?
        get() = submersibleRuntime?.amphibiousState
        set(value) {
            if (submersibleRuntime == null && value == null) return
            ensureSubmersible().amphibiousState = value
        }

    var heightPhase: Double
        get() = flightRuntime?.heightPhase ?: 0.0
        set(value) {
            if (flightRuntime == null && value == 0.0) return
            ensureFlight().heightPhase = value
        }

    var flightIdleTime: Float
        get() = flightRuntime?.flightIdleTime ?: 0f
        set(value) {
            if (flightRuntime == null && value == 0f) return
            ensureFlight().flightIdleTime = value
        }

    var bomberApproach: BomberApproach?
        get() = flightRuntime?.bomberApproach
        set(value) {
            if (flightRuntime == null && value == null) return
            ensureFlight().bomberApproach = value
        }

    var flightVelocity: Position
        get() = flightRuntime?.flightVelocity ?: FlightRuntime.ZERO_POS
        set(value) {
            if (flightRuntime == null && value == FlightRuntime.ZERO_POS) return
            ensureFlight().flightVelocity = value
        }

    var rotorPhase: Double
        get() = flightRuntime?.rotorPhase ?: 0.0
        set(value) {
            if (flightRuntime == null && value == 0.0) return
            ensureFlight().rotorPhase = value
        }

    var rotorHeightOffset: Double
        get() = flightRuntime?.rotorHeightOffset ?: if (definition.rotor == null) 0.0 else 0.1
        set(value) {
            val defaultVal = if (definition.rotor == null) 0.0 else 0.1
            if (flightRuntime == null && value == defaultVal) return
            ensureFlight().rotorHeightOffset = value
        }

    var flightLanded: Boolean
        get() = flightRuntime?.flightLanded ?: false
        set(value) {
            if (flightRuntime == null && !value) return
            ensureFlight().flightLanded = value
        }

    var flightLandedInWater: Boolean
        get() = flightRuntime?.flightLandedInWater ?: false
        set(value) {
            if (flightRuntime == null && !value) return
            ensureFlight().flightLandedInWater = value
        }

    var sinkSpeed: Float
        get() = flightRuntime?.sinkSpeed ?: 0f
        set(value) {
            if (flightRuntime == null && value == 0f) return
            ensureFlight().sinkSpeed = value
        }

    var waterSettled: Boolean
        get() = flightRuntime?.waterSettled ?: false
        set(value) {
            if (flightRuntime == null && !value) return
            ensureFlight().waterSettled = value
        }

    var constructionProgress: Float
        get() = builderRuntime?.constructionProgress ?: 1f
        set(value) {
            if (builderRuntime == null && value == 1f) return
            ensureBuilder().constructionProgress = value
        }

    var constructionElapsed: Float
        get() = builderRuntime?.constructionElapsed ?: 0f
        set(value) {
            if (builderRuntime == null && value == 0f) return
            ensureBuilder().constructionElapsed = value
        }

    var constructionRetryTime: Int
        get() = builderRuntime?.constructionRetryTime ?: -9999
        set(value) {
            if (builderRuntime == null && value == -9999) return
            ensureBuilder().constructionRetryTime = value
        }

    var constructionPreparation: Float
        get() = builderRuntime?.constructionPreparation ?: 0f
        set(value) {
            if (builderRuntime == null && value == 0f) return
            ensureBuilder().constructionPreparation = value
        }

    var constructionWorking: Boolean
        get() = builderRuntime?.constructionWorking ?: false
        set(value) {
            if (builderRuntime == null && !value) return
            ensureBuilder().constructionWorking = value
        }

    var nanoHeading: Double?
        get() = builderRuntime?.nanoHeading
        set(value) {
            if (builderRuntime == null && value == null) return
            ensureBuilder().nanoHeading = value
        }

    var previousWorkTargetActive: Boolean
        get() = builderRuntime?.previousWorkTargetActive ?: false
        set(value) {
            if (builderRuntime == null && !value) return
            ensureBuilder().previousWorkTargetActive = value
        }

    var repairScanElapsed: Float
        get() = builderRuntime?.repairScanElapsed ?: 0f
        set(value) {
            if (builderRuntime == null && value == 0f) return
            ensureBuilder().repairScanElapsed = value
        }

    var reclaimed: Boolean
        get() = builderRuntime?.reclaimed ?: false
        set(value) {
            if (builderRuntime == null && !value) return
            ensureBuilder().reclaimed = value
        }

    var incomeElapsed: Float
        get() = builderRuntime?.incomeElapsed ?: 0f
        set(value) {
            if (builderRuntime == null && value == 0f) return
            ensureBuilder().incomeElapsed = value
        }

    var productionSide: Boolean
        get() = builderRuntime?.productionSide ?: false
        set(value) {
            if (builderRuntime == null && !value) return
            ensureBuilder().productionSide = value
        }

    var factoryRally: Position?
        get() = builderRuntime?.factoryRally
        set(value) {
            if (builderRuntime == null && value == null) return
            ensureBuilder().factoryRally = value
        }

    var autoRecruitCooldownUntilStep: Long
        get() = builderRuntime?.autoRecruitCooldownUntilStep ?: -1L
        set(value) {
            if (builderRuntime == null && value < 0L) return
            ensureBuilder().autoRecruitCooldownUntilStep = value
        }

    var autoRebalanceCooldownUntilStep: Long
        get() = builderRuntime?.autoRebalanceCooldownUntilStep ?: -1L
        set(value) {
            if (builderRuntime == null && value < 0L) return
            ensureBuilder().autoRebalanceCooldownUntilStep = value
        }

    var touchdownYieldWaitStartStep: Long
        get() = builderRuntime?.touchdownYieldWaitStartStep ?: -1L
        set(value) {
            if (builderRuntime == null && value < 0L) return
            ensureBuilder().touchdownYieldWaitStartStep = value
        }

    var touchdownYieldWaitBlueprintId: String?
        get() = builderRuntime?.touchdownYieldWaitBlueprintId
        set(value) {
            if (builderRuntime == null && value == null) return
            ensureBuilder().touchdownYieldWaitBlueprintId = value
        }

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
        set(value) {
            if (builderRuntime == null && value.isEmpty()) return
            ensureBuilder().autoUpgradeChain = value
        }

    var attachment: AttachmentBinding?
        get() = attachmentRuntime?.attachment
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().attachment = value
        }

    var sandboxPreservesPositiveAttachmentHealth: Boolean
        get() = attachmentRuntime?.sandboxPreservesPositiveAttachmentHealth ?: false
        set(value) {
            if (attachmentRuntime == null && !value) return
            ensureAttachment().sandboxPreservesPositiveAttachmentHealth = value
        }

    var attachmentIds: Map<Int, String>
        get() = attachmentRuntime?.attachmentIds ?: emptyMap()
        set(value) {
            if (attachmentRuntime == null && value.isEmpty()) return
            ensureAttachment().attachmentIds = value
        }

    var attachmentOffsets: Map<Int, Position>
        get() = attachmentRuntime?.attachmentOffsets ?: emptyMap()
        set(value) {
            if (attachmentRuntime == null && value.isEmpty()) return
            ensureAttachment().attachmentOffsets = value
        }

    var openingFallSpeed: Float
        get() = attachmentRuntime?.openingFallSpeed ?: 0f
        set(value) {
            if (attachmentRuntime == null && value == 0f) return
            ensureAttachment().openingFallSpeed = value
        }

    var selectedAttachmentSlot: Int?
        get() = attachmentRuntime?.selectedAttachmentSlot
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().selectedAttachmentSlot = value
        }

    var attachmentMoveSpeed: Double?
        get() = attachmentRuntime?.attachmentMoveSpeed
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().attachmentMoveSpeed = value
        }

    var attachmentOrder: AttachmentOrder?
        get() = attachmentRuntime?.attachmentOrder
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().attachmentOrder = value
        }

    var attachmentCooldown: Float
        get() = attachmentRuntime?.attachmentCooldown ?: 0f
        set(value) {
            if (attachmentRuntime == null && value == 0f) return
            ensureAttachment().attachmentCooldown = value
        }

    var attachmentAutomaticCooldown: Float
        get() = attachmentRuntime?.attachmentAutomaticCooldown ?: 0f
        set(value) {
            if (attachmentRuntime == null && value == 0f) return
            ensureAttachment().attachmentAutomaticCooldown = value
        }

    var attachmentLaserExhausted: Boolean
        get() = attachmentRuntime?.attachmentLaserExhausted ?: false
        set(value) {
            if (attachmentRuntime == null && !value) return
            ensureAttachment().attachmentLaserExhausted = value
        }

    var attachmentInterceptor: AttachmentInterceptorState
        get() = attachmentRuntime?.attachmentInterceptor ?: AttachmentRuntime.DEFAULT_INTERCEPTOR
        set(value) {
            if (attachmentRuntime == null && value == AttachmentRuntime.DEFAULT_INTERCEPTOR) return
            ensureAttachment().attachmentInterceptor = value
        }

    var blinkRequest: Position?
        get() = attachmentRuntime?.blinkRequest
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().blinkRequest = value
        }

    var blinkCooldownUntil: Double
        get() = attachmentRuntime?.blinkCooldownUntil ?: 0.0
        set(value) {
            if (attachmentRuntime == null && value == 0.0) return
            ensureAttachment().blinkCooldownUntil = value
        }

    var blinkUnlocked: Boolean
        get() = attachmentRuntime?.blinkUnlocked ?: false
        set(value) {
            if (attachmentRuntime == null && !value) return
            ensureAttachment().blinkUnlocked = value
        }

    var spiderBlink: SpiderBlink?
        get() = attachmentRuntime?.spiderBlink
        set(value) {
            if (attachmentRuntime == null && value == null) return
            ensureAttachment().spiderBlink = value
        }

    val productionOrigin: ProducedOrigin?
        get() = specialRuntime?.productionOrigin

    val scoutOrigin: ScoutOrigin?
        get() = specialRuntime?.scoutOrigin

    var carriedBy: String?
        get() = specialRuntime?.carriedBy
        set(value) {
            if (specialRuntime == null && value == null) return
            ensureSpecial().carriedBy = value
        }

    var transportState: TransportState?
        get() = specialRuntime?.transportState
        set(value) {
            if (specialRuntime == null && value == null) return
            ensureSpecial().transportState = value
        }

    var transportExit: TransportExitObservation?
        get() = specialRuntime?.transportExit
        set(value) {
            if (specialRuntime == null && value == null) return
            ensureSpecial().transportExit = value
        }

    var nativeTransportPlacement: Boolean
        get() = specialRuntime?.nativeTransportPlacement ?: false
        set(value) {
            if (specialRuntime == null && !value) return
            ensureSpecial().nativeTransportPlacement = value
        }

    var customActionState: CustomActionState
        get() = specialRuntime?.customActionState ?: SpecialSystemsRuntime.DEFAULT_CUSTOM_ACTION
        set(value) {
            if (specialRuntime == null && value == SpecialSystemsRuntime.DEFAULT_CUSTOM_ACTION) return
            ensureSpecial().customActionState = value
        }

    var ordnance: OrdnanceState
        get() = specialRuntime?.ordnance ?: SpecialSystemsRuntime.DEFAULT_ORDNANCE
        set(value) {
            if (specialRuntime == null && value == SpecialSystemsRuntime.DEFAULT_ORDNANCE) return
            ensureSpecial().ordnance = value
        }

    var pointDefense: MutablePointDefense?
        get() = specialRuntime?.pointDefense
        set(value) {
            val cur = specialRuntime
            if (cur == null && value == null) return
            if (cur != null && value != null && value === cur.pointDefense && cur.ownerEpoch != copyEpoch) {
                // Keep the COW-cloned MutablePointDefense instead of overwriting with parent-epoch alias
                ensureSpecial()
                return
            }
            ensureSpecial().pointDefense = value
        }

    var shield: Float
        get() = specialRuntime?.shield ?: 0f
        set(value) {
            if (specialRuntime == null && value == 0f) return
            ensureSpecial().shield = value
        }

    var shieldDisplayDamage: Float
        get() = specialRuntime?.shieldDisplayDamage ?: 0f
        set(value) {
            if (specialRuntime == null && value == 0f) return
            ensureSpecial().shieldDisplayDamage = value
        }

    var energy: Float
        get() = specialRuntime?.energy ?: 0f
        set(value) {
            if (specialRuntime == null && value == 0f) return
            ensureSpecial().energy = value
        }

    var energyRecharging: Boolean
        get() = specialRuntime?.energyRecharging ?: false
        set(value) {
            if (specialRuntime == null && !value) return
            ensureSpecial().energyRecharging = value
        }

    var mechState: MechState?
        get() = specialRuntime?.mechState
        set(value) {
            if (specialRuntime == null && value == null) return
            ensureSpecial().mechState = value
        }

    var destroyedWithoutHealth: Boolean
        get() = specialRuntime?.destroyedWithoutHealth ?: false
        set(value) {
            if (specialRuntime == null && !value) return
            ensureSpecial().destroyedWithoutHealth = value
        }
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

internal data class ManualAttackCommand(val targetUnitId: String, val actionId: String, val atStep: Long?)

internal data class BomberApproach(val angle: Float, val breakingAway: Boolean)

internal data class MutableCombat(var turretHeading: Double, var angularVelocity: Double = 0.0,
    var cooldown: Double = 0.0, var targetId: String? = null, var offset: Position = Position(0.0, 0.0),
    var randomCounter: Int = 0, var idleBaseHeading: Double = turretHeading,
    var idleTimer: Float = 0f, var idleOffset: Double = 0.0, var idleDirection: Int = -1,
    var idleReached: Boolean = false, var idleHold: Float = 0f, var oddShot: Boolean = false,
    var patrolSearchTimer: Float = 0f, var patrolDispatchTimer: Float = 0f,
    var warmup: Double = 0.0, var aimReady: Boolean = false)

internal data class MutableProjectile(val objectId: Long, val sourceUnitId: String, var targetUnitId: String?,
    var position: Position, var heading: Double, var remainingLife: Double, var offset: Position,
    val scatter: Float, var speed: Double, val damage: Double, var height: Double = 0.0,
    var age: Float = 0f, var deflectionHealth: Float = 1f, var intercepted: Boolean = false,
    val instant: Boolean = false, val nonDeflectable: Boolean = false,
    val ground: GroundShot? = null, var verticalSpeed: Float = 0f, var groundDistanceSquared: Float? = null,
    val missile: NativeMissileProfile? = null, var missileReachedApex: Boolean = false, var missileRawAz: Float = 0f,
    var expansion: AreaExpansion? = null, val sourceWeaponName: String? = null,
    val nuclearTarget: Position? = null,
    val acceleration: com.rustedwarfare.reforge.core.content.LinearProjectileAcceleration? = null,
    val splash: com.rustedwarfare.reforge.core.content.OrdinarySplashProfile? = null,
    val retargetOnDeath: Boolean = false,
    val ballistic: CustomBallisticProfile? = null, var ballisticReachedApex: Boolean = false, var ballisticRawAz: Float = 0f,
    val appearance: ProjectileAppearance = ProjectileAppearance.STANDARD,
    val lightning: Boolean = false, var hitApplied: Boolean = false, val lightningSegment: LightningSegment? = null,
    val damageModifiers: com.rustedwarfare.reforge.core.content.ProjectileDamageModifiers =
        com.rustedwarfare.reforge.core.content.ProjectileDamageModifiers(),
    val beam: Boolean = false, var beamSegment: BeamSegment? = null,
    val alwaysVisibleInFog: Boolean = false, var revealFogPending: Boolean = nuclearTarget != null,
    val nukeTagged: Boolean = false, var interception: InterceptionCourse? = null,
    val scoutPayload: ScoutPayload? = null,
    val sourceOwnerId: String? = null,
    val attachmentRetargetMount: AttachmentRetargetMount? = null,
    val steering: com.rustedwarfare.reforge.core.content.ProjectileSteering? = null,
    val endOfLife: com.rustedwarfare.reforge.core.content.ProjectileProfile? = null,
    val derivedOnExpiry: Boolean = false,
    val hitSound: com.rustedwarfare.reforge.core.content.FireSoundProfile? = null,
    val laserEffect: Boolean = false,
    val instantReuseLast: Boolean = false,
    var alive: Boolean = true,
    var countedAsInFlightNuke: Boolean = false)

internal data class AttachmentRetargetMount(val index: Int,
    val weapon: com.rustedwarfare.reforge.core.content.NamedWeaponDefinition)

internal data class ScoutPayload(
    val target: Position,
    val stage: ScoutPayloadStage,
    val payloadUnitTypeId: String = com.rustedwarfare.reforge.core.content.ScoutBotRules.LAND,
)

internal data class AreaExpansion(val profile: DeathExplosionProfile, var remaining: Float,
    var radius: Float = 0f, val hitUnitIds: MutableSet<String> = linkedSetOf())

internal data class GroundShot(val x: Float, val y: Float, val height: Float, val profile: GroundProjectileProfile)

internal data class MutablePointDefense(var energy: Float, var exhausted: Boolean = false)
