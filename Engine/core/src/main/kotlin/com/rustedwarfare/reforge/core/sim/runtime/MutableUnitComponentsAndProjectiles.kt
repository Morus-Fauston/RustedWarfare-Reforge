package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.content.CustomBallisticProfile
import com.rustedwarfare.reforge.core.content.DeathExplosionProfile
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.FireSoundProfile
import com.rustedwarfare.reforge.core.content.GroundProjectileProfile
import com.rustedwarfare.reforge.core.content.LinearProjectileAcceleration
import com.rustedwarfare.reforge.core.content.NamedWeaponDefinition
import com.rustedwarfare.reforge.core.content.NativeMissileProfile
import com.rustedwarfare.reforge.core.content.OrdinarySplashProfile
import com.rustedwarfare.reforge.core.content.ProjectileDamageModifiers
import com.rustedwarfare.reforge.core.content.ProjectileProfile
import com.rustedwarfare.reforge.core.content.ProjectileSteering
import com.rustedwarfare.reforge.core.content.ScoutBotRules
import com.rustedwarfare.reforge.core.content.ScoutPayloadStage
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/** One immutable origin shared by candidate copies; never a player DTO. */
internal data class ProducedOrigin(
    val producerId: String,
    val factoryTypeId: String,
    val unitTypeId: String,
    val exitProfile: FactoryExitProfile? = null,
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
    // Immutable view of the current slot patch, rebound after deserialization.
    var effectiveStats: StatPatch? = null,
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

internal data class ManualAttackCommand(val targetUnitId: String, val actionId: String, val atStep: Long?)

internal data class BomberApproach(val angle: Float, val breakingAway: Boolean)

internal data class MutableCombat(
    var turretHeading: Double,
    var angularVelocity: Double = 0.0,
    var cooldown: Double = 0.0,
    var targetId: String? = null,
    var offset: Position = Position(0.0, 0.0),
    var randomCounter: Int = 0,
    var idleBaseHeading: Double = turretHeading,
    var idleTimer: Float = 0f,
    var idleOffset: Double = 0.0,
    var idleDirection: Int = -1,
    var idleReached: Boolean = false,
    var idleHold: Float = 0f,
    var oddShot: Boolean = false,
    var patrolSearchTimer: Float = 0f,
    var patrolDispatchTimer: Float = 0f,
    var warmup: Double = 0.0,
    var aimReady: Boolean = false,
    // Derived from the instance overlay on refresh and restore for slot-free weapon queries.
    var rangeOverride: Double? = null,
)

internal data class MutableProjectile(
    var objectId: Long,
    var sourceUnitId: String,
    var targetUnitId: String?,
    var position: Position,
    var heading: Double,
    var remainingLife: Double,
    var offset: Position,
    var scatter: Float,
    var speed: Double,
    var damage: Double,
    var height: Double = 0.0,
    var age: Float = 0f,
    var deflectionHealth: Float = 1f,
    var intercepted: Boolean = false,
    var instant: Boolean = false,
    var nonDeflectable: Boolean = false,
    var ground: GroundShot? = null,
    var verticalSpeed: Float = 0f,
    var groundDistanceSquared: Float? = null,
    var missile: NativeMissileProfile? = null,
    var missileReachedApex: Boolean = false,
    var missileRawAz: Float = 0f,
    var expansion: AreaExpansion? = null,
    var sourceWeaponName: String? = null,
    var nuclearTarget: Position? = null,
    var acceleration: LinearProjectileAcceleration? = null,
    var splash: OrdinarySplashProfile? = null,
    var retargetOnDeath: Boolean = false,
    var ballistic: CustomBallisticProfile? = null,
    var ballisticReachedApex: Boolean = false,
    var ballisticRawAz: Float = 0f,
    var appearance: ProjectileAppearance = ProjectileAppearance.STANDARD,
    var lightning: Boolean = false,
    var hitApplied: Boolean = false,
    var lightningSegment: LightningSegment? = null,
    var damageModifiers: ProjectileDamageModifiers = ProjectileDamageModifiers(),
    var beam: Boolean = false,
    var beamSegment: BeamSegment? = null,
    var alwaysVisibleInFog: Boolean = false,
    var revealFogPending: Boolean = nuclearTarget != null,
    var nukeTagged: Boolean = false,
    var interception: InterceptionCourse? = null,
    var scoutPayload: ScoutPayload? = null,
    var sourceOwnerId: String? = null,
    var attachmentRetargetMount: AttachmentRetargetMount? = null,
    var steering: ProjectileSteering? = null,
    var endOfLife: ProjectileProfile? = null,
    var derivedOnExpiry: Boolean = false,
    var hitSound: FireSoundProfile? = null,
    var laserEffect: Boolean = false,
    var instantReuseLast: Boolean = false,
    var alive: Boolean = true,
    var countedAsInFlightNuke: Boolean = false,
    var worldId: String = Scenario.DEFAULT_SUB_WORLD_ID,
    var startDelay: Double = damageModifiers.effects?.flight?.course?.delay ?: 0.0,
    var areaHits: Set<String> = emptySet(),
) {
    var targetCell = -1
    var targetGeneration = 0L
}

internal data class AttachmentRetargetMount(val index: Int, val weapon: NamedWeaponDefinition)

internal data class ScoutPayload(
    val target: Position,
    val stage: ScoutPayloadStage,
    val payloadUnitTypeId: String = ScoutBotRules.LAND,
)

internal data class AreaExpansion(
    var profile: DeathExplosionProfile,
    var remaining: Float,
    var radius: Float = 0f,
    val hitUnitIds: OrderedIds = OrderedIds(),
) {
    private var hitAt = IntArray(0)
    private var rebuilt = false

    fun copyHits(source: AreaExpansion) {
        rebuilt = source.rebuilt
        if (source.hitAt.size > hitAt.size) hitAt = IntArray(source.hitAt.size)
        source.hitAt.copyInto(hitAt)
        hitAt.fill(0, source.hitAt.size)
    }

    // The wire retains ordered public identities. Rebuild local cell offsets once after loading.
    fun prepareHits(state: StepState) {
        if (hitAt.size < state.slots.limit) hitAt = hitAt.copyOf(state.slots.limit * 2)
        if (rebuilt) return
        rebuilt = true
        for (i in 0 until hitUnitIds.size) {
            val index = state.units[hitUnitIds.id(i)]?.slotIndex ?: -1
            if (index >= 0) hitAt[index] = i + 1
        }
    }

    fun hasHit(target: MutableUnit): Boolean {
        val i = target.slotIndex
        if (i !in hitAt.indices) return target.unitId in hitUnitIds
        val offset = hitAt[i]
        return offset > 0 && hitUnitIds.id(offset - 1) == target.unitId
    }

    fun recordHit(target: MutableUnit) {
        if (hitUnitIds.add(target.unitId) && target.slotIndex in hitAt.indices) hitAt[target.slotIndex] = hitUnitIds.size
    }
}

internal data class GroundShot(val x: Float, val y: Float, val height: Float, val profile: GroundProjectileProfile)

internal data class MutablePointDefense(var energy: Float, var exhausted: Boolean = false)
