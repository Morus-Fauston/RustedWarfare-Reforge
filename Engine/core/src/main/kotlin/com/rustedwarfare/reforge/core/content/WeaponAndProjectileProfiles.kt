package com.rustedwarfare.reforge.core.content

import java.nio.file.Path
import java.util.Collections

/** Explicit ordinary combat content; absent on legacy movement-only variants. */
data class CombatProfile(
    val maxHp: Double,
    val attackRange: Double,
    val shootDelay: Double,
    val turretSize: Double,
    val turretTurnSpeed: Double,
    val turretTurnAcceleration: Double,
    val projectile: ProjectileProfile,
    val turretImagePath: Path?,
    val deadImagePath: Path?,
    val turretImageScale: Double,
    val mount: TurretMount = TurretMount(),
    val recoil: WeaponRecoil = WeaponRecoil(),
    val idleSweep: IdleSweepProfile? = null,
    val barrelX: Double = 0.0,
    val oddShotOffset: Double = 0.0,
    val fireSound: FireSoundProfile? = null,
    val namedWeapons: WeaponCatalog? = null,
    val multiTargeting: Boolean = false,
    val rotateWithBody: Boolean = true,
    val turretTurnDeceleration: Double? = null,
    val energyUsage: Float = 0f,
) {
    /** Bound to this actual immutable definition; replacements never reuse an old unit ID's layout. */
    val weaponAssembly: WeaponAssembly by lazy(LazyThreadSafetyMode.PUBLICATION) { WeaponAssembly.compile(this) }
}

/** Stable content references and declaration order are separate from runtime storage indices. */
class WeaponCatalog(weapons: List<NamedWeaponDefinition>) {
    val ordered: List<NamedWeaponDefinition> = Collections.unmodifiableList(ArrayList(weapons))
    val byName: Map<String, NamedWeaponDefinition> = Collections.unmodifiableMap(
        ordered.associateByTo(linkedMapOf()) { it.name })
    init {
        require(ordered.isNotEmpty()) { "A weapon catalog must not be empty" }
        require(byName.size == ordered.size) { "Weapon names must be unique" }
    }
    override fun equals(other: Any?): Boolean = other is WeaponCatalog && ordered == other.ordered
    override fun hashCode(): Int = ordered.hashCode()
}

data class NamedWeaponDefinition(val name: String, val projectileName: String,
    val projectile: ProjectileProfile, val mount: TurretMount,
    val shootDelay: Double, val turretSize: Double, val turnSpeed: Double, val turnAcceleration: Double,
    val imagePath: Path?, val imageScale: Double,
    val recoil: WeaponRecoil = WeaponRecoil(), val fireSound: FireSoundProfile? = null,
    val minimumRange: Double = 0.0, val maximumRange: Double? = null,
    val canAttackLandUnits: Boolean = true, val canAttackFlyingUnits: Boolean = false,
    val canAttackUnderwaterUnits: Boolean = false,
    val warmup: Double = 0.0, val warmupCallDownRate: Double = 4.0,
    val warmupNoReset: Boolean = false, val warmupShootDelayTransfer: Double = 0.0,
    val canShoot: Boolean = true, val aimMaxAngle: Double = 5.0,
    val attachedTo: String? = null, val slave: Boolean = false,
    val linkDelayWithTurret: String? = null, val limitingAngle: Double? = null,
    val idleDirection: Double = 0.0,
    val barrelX: Double? = null, val oddShotOffset: Double? = null,
    val invisible: Boolean = false, val imageOffsetX: Double = 0.0, val imageOffsetY: Double = 0.0,
    val idleDirectionReversing: Double? = null, val turnDeceleration: Double? = null,
    val energyUsage: Float = 0f, val idleSweep: IdleSweepProfile? = null, val resetTurret: Boolean = true,
    val interception: ProjectileInterceptionProfile? = null,
    val condition: WeaponCondition? = null,
    val landCondition: WeaponCondition? = null,
    val chargeEffectImagePath: Path? = null, val firing: FireRules? = null)

enum class WeaponCondition { NOT_FLYING, OVER_WATER, SOURCE_FLAG_ZERO_CLEAR, SUBMERGED, NOT_SUBMERGED }

enum class AttackMovementProfile { BOMBER }

data class ArmAttachment(
    val name: String,
    val x: Double,
    val y: Double,
    val imagePath: Path? = null,
    val drawDirOffset: Double = 0.0,
    val spinRate: Double = 0.0,
    val drawUnderUnits: Boolean = false,
    val hidden: Boolean = false,
)

data class ProjectileInterceptionProfile(val landingRange: Float, val trackingRange: Float, val minimumHeight: Float,
                                         val tags: Set<String> = emptySet()) {
    internal fun isValid(): Boolean =
        listOf(landingRange, trackingRange).all { (it > 0f || it == 0f && tags.isNotEmpty()) && (it * it).isFinite() } &&
            minimumHeight.isFinite() && (minimumHeight >= 0f || tags.isNotEmpty())
}

/** Semantic target role tag for optional unit combat annotations (`ai_targetRole`). */
enum class AiTargetRole {
    SINGLE,
    CROWD,
    STRUCTURE,
    ANTI_EXPERIMENTAL;

    companion object {
        fun parse(raw: String): AiTargetRole? = when (raw.trim()) {
            "single" -> SINGLE
            "crowd" -> CROWD
            "structure" -> STRUCTURE
            "antiExperimental", "anti_experimental" -> ANTI_EXPERIMENTAL
            else -> null
        }
    }
}

/** Optional unit combat/value hint annotations with cost-bounded soft-cap clamping. */
data class AiHintProfile(
    val effectiveDps: Double? = null,
    val effectiveValue: Double? = null,
    val targetRole: AiTargetRole? = null,
    val microDemand: Double? = null,
    val rawEffectiveDps: Double? = null,
    val rawEffectiveValue: Double? = null,
    val dpsClamped: Boolean = false,
    val valueClamped: Boolean = false,
)

object AiHintClamping {
    const val MIN_COST_BASIS: Double = 100.0
    const val MAX_DPS_PER_CREDIT: Double = 0.25
    const val MIN_DPS_CAP: Double = 25.0
    const val MAX_VALUE_COST_MULTIPLIER: Double = 2.5
    const val MIN_VALUE_CAP: Double = 100.0

    fun maxEffectiveDpsForCost(cost: Long): Double =
        maxOf(MIN_DPS_CAP, maxOf(MIN_COST_BASIS, cost.toDouble()) * MAX_DPS_PER_CREDIT)

    fun maxEffectiveValueForCost(cost: Long): Double =
        maxOf(MIN_VALUE_CAP, maxOf(MIN_COST_BASIS, cost.toDouble()) * MAX_VALUE_COST_MULTIPLIER)

    fun clamp(
        unitCost: Long,
        rawEffectiveDps: Double?,
        rawEffectiveValue: Double?,
        targetRole: AiTargetRole?,
        rawMicroDemand: Double?,
    ): AiHintProfile? {
        if (rawEffectiveDps == null && rawEffectiveValue == null && targetRole == null && rawMicroDemand == null) {
            return null
        }
        val dpsCap = maxEffectiveDpsForCost(unitCost)
        val valueCap = maxEffectiveValueForCost(unitCost)
        val clampedDps = rawEffectiveDps?.coerceIn(0.0, dpsCap)
        val clampedValue = rawEffectiveValue?.coerceIn(0.0, valueCap)
        val clampedMicro = rawMicroDemand?.coerceIn(0.0, 1.0)
        return AiHintProfile(
            effectiveDps = clampedDps,
            effectiveValue = clampedValue,
            targetRole = targetRole,
            microDemand = clampedMicro,
            rawEffectiveDps = rawEffectiveDps,
            rawEffectiveValue = rawEffectiveValue,
            dpsClamped = rawEffectiveDps != null && clampedDps != rawEffectiveDps,
            valueClamped = rawEffectiveValue != null && clampedValue != rawEffectiveValue,
        )
    }
}

/** Public read-only unit capability and stat introspection snapshot derived purely from [UnitDefinition]. */
data class AiUnitIntrospection(
    val unitId: String,
    val cost: Long,
    val maxHp: Double,
    val shieldCapacity: Double,
    val movementType: MovementType,
    val moveSpeed: Double,
    val submergedMoveSpeed: Double?,
    val fogOfWarSightRange: Int,
    val transportSlotsNeeded: Int,
    val canConstructUnitsOrBuildings: Boolean,
    val canAttackUnits: Boolean,
    val canAttackLandUnits: Boolean,
    val canAttackFlyingUnits: Boolean,
    val canAttackUnderwaterUnits: Boolean,
    val effectiveMinAttackRange: Double,
    val effectiveMaxAttackRange: Double,
    val theoreticalSingleShotDamage: Double,
    val theoreticalSustainedDps: Double,
    val effectiveDps: Double,
    val effectiveValue: Double,
    val targetRole: AiTargetRole?,
    val microDemand: Double,
    val maxSplashRadius: Double,
    val passiveIncomePerSecond: Double,
    val energyCapacity: Float,
    val energyNetRegenPerSecond: Double,
    val nuclearOrdnanceCost: Long?,
    val nuclearOrdnanceRange: ClosedRange<Double>?,
)

data class SoundPitchRange(val min: Float = 1f, val max: Float = 1f) {
    init {
        require(min.isFinite() && max.isFinite() && min > 0f && max >= min) {
            "Pitch range must be finite positive with max >= min"
        }
    }
}

data class NativeSoundFile(val identity: ContentSourceIdentity, val channels: Int, val rate: Int, val frames: Int)
data class NativeSoundCandidate(val file: NativeSoundFile?, val event: String?, val volume: Float)

/** Only eventId travels through the simulation and replay. Samples stay in local content. */
data class FireSoundProfile(
    val eventId: String,
    val volume: Float,
    val pitch: Float = 1f,
    val pitchRange: SoundPitchRange = SoundPitchRange(pitch, pitch),
    val nativeChoices: List<NativeSoundCandidate> = emptyList(),
) {
    init {
        require(eventId.isNotBlank()) { "Sound eventId must not be blank" }
        require(volume.isFinite() && volume >= 0f) { "Sound volume must be finite nonnegative" }
        require(pitch.isFinite() && pitch > 0f) { "Sound pitch must be finite positive" }
    }

    companion object {
        val TANK = FireSoundProfile("reforge:events/tank-fire", .3f)
        val HOVER = FireSoundProfile("reforge:events/hover-fire", .3f, 1.3f)
        val NAVAL_MAIN = FireSoundProfile("reforge:events/naval-main-fire", .3f)
        val NAVAL_MISSILE = FireSoundProfile("reforge:events/naval-missile-fire", .1f)
        val SCOUT_PLASMA = FireSoundProfile("reforge:events/scout-plasma-fire", .05f)
        val SPIDER_GUN = FireSoundProfile("reforge:events/spider-gun-fire", .3f)
        val SPIDER_GUN_T2 = FireSoundProfile("reforge:events/spider-gun-fire", .15f)
        val SPIDER_AA_MISSILE = FireSoundProfile("reforge:events/naval-missile-fire", .3f)
        val SUBMARINE_MISSILE = FireSoundProfile("reforge:events/naval-missile-fire", .8f)
        val ENGINEER_MISSILE = FireSoundProfile("reforge:events/naval-missile-fire", .2f)
        val AMPHIBIOUS_LIGHTNING = FireSoundProfile("reforge:events/amphibious-lightning-fire", .2f)
        val SPIDER_LIGHTNING = FireSoundProfile("reforge:events/spider-lightning-fire", .3f)
    }
}

/** Data-driven projectile appearance descriptor for runtime rendering. */
data class ProjectileVisualDescriptor(
    val key: String? = null,
    val imagePath: Path? = null,
    val drawType: Int? = null,
    val drawSize: Float? = null,
    val color: String? = null,
    val frame: Int? = null,
    val largeHitEffect: Boolean = false,
    /** Stable sprite identity independent of install path, firing instance and observation visibility. */
    val imageKey: String? = null,
)

data class TurretMount(val localX: Double = 0.0, val localY: Double = 0.0)
data class WeaponRecoil(val offset: Double = -2.0, val outTime: Double = 4.0, val returnTime: Double = 7.0)
data class IdleSweepProfile(val angle: Double, val delay: Float, val speedFactor: Float,
    val randomDelayExclusive: Int, val onlyWhenStationary: Boolean = false, val randomAngle: Double = 0.0)

data class ProjectileProfile(val directDamage: Double, val life: Double, val speed: Double,
    val instant: Boolean = false, val nonDeflectable: Boolean = false, val deflectionHealth: Float = 1f,
    val ground: GroundProjectileProfile? = null, val missile: NativeMissileProfile? = null,
    val acceleration: LinearProjectileAcceleration? = null,
    val splash: OrdinarySplashProfile? = null, val retargetOnDeath: Boolean = false,
    val ballistic: CustomBallisticProfile? = null, val lightning: Boolean = false,
    val damageModifiers: ProjectileDamageModifiers = ProjectileDamageModifiers(),
    val beam: BeamProfile? = null, val flame: Boolean = false,
    val steering: ProjectileSteering? = null, val endOfLife: ProjectileProfile? = null,
    val hitSound: FireSoundProfile? = null,
    val appearance: ProjectileVisualDescriptor? = null,
    val laserEffect: Boolean = false,
    val instantReuseLast: Boolean = false)

data class ProjectileSteering(val turnRate: Double, val nearTurnRate: Double?) {
    internal fun isValid(): Boolean = (turnRate == -1.0 || turnRate in 0.0..360.0) &&
        (nearTurnRate == null || nearTurnRate in 0.0..360.0)
}

internal fun ProjectileProfile.supportsExpirySteering(): Boolean =
    ground == null && ballistic == null && missile == null && beam == null &&
        !instant && !retargetOnDeath && !flame && !lightning &&
        (steering?.isValid() != false)

internal fun ProjectileProfile.isTerminalExpiryPayload(): Boolean =
    endOfLife == null && supportsExpirySteering() && splash == null &&
        life.isFinite() && life > 0.0 && speed.isFinite() && speed > 0.0 &&
        directDamage.isFinite() && directDamage >= 0.0 &&
        deflectionHealth.isFinite() && deflectionHealth > 0f &&
        damageModifiers == ProjectileDamageModifiers() &&
        (acceleration?.let { it.targetSpeed.isFinite() && it.targetSpeed > 0.0 &&
            it.acceleration.isFinite() && it.acceleration > 0.0 } != false)

/** Shield expenditure and damage deflection are separate native projectile properties. */
data class ProjectileDamageModifiers(val shieldDamage: Double = 1.0, val shieldDeflection: Double = 1.0,
    val building: Double = 1.0, val piercing: Double = 0.0,
    val effects: ImpactEffects? = null, val depth: Int = 0,
    val parentAnchor: com.rustedwarfare.reforge.core.sim.Position? = null)

data class SplitShot(val name: String, val count: Int, val limit: Int = 4, val chance: Double = 1.0,
    val x: Double = 0.0, val y: Double = 0.0, val right: Double = 0.0, val forward: Double = 0.0,
    val height: Double = 0.0, val dir: Double = 0.0,
    val randomX: Double = 0.0, val randomY: Double = 0.0, val randomDir: Double = 0.0,
    val maxSpawn: Int = Int.MAX_VALUE)
class ImpactSpawns internal constructor(internal val units: List<ModSpawn>)
data class ImpactEffects(val ownerType: String, val name: String, val tags: Set<String>,
    val hit: List<SplitShot>, val explode: List<SplitShot>, val expiry: List<SplitShot>,
    val teleport: Boolean, val reveal: Boolean, val flight: FlightRules = FlightRules(),
    val unload: Int = 0, val convert: Boolean = false, val spawns: ImpactSpawns? = null)

/** A verticalSpeed of -1 uses the current custom projectile speed. */
data class CustomBallisticProfile(val delayMoveHeight: Float, val apex: Float, val verticalSpeed: Float = -1f)

/** Ordinary homing impact area; separate from a fixed ground-snapshot artillery shot. */
data class OrdinarySplashProfile(val damage: Float, val radius: Float)

data class LinearProjectileAcceleration(val targetSpeed: Double, val acceleration: Double)

data class NativeMissileProfile(val targetSpeed: Float = 5f, val acceleration: Float = .1f,
    val climbThreshold: Float = 40f, val apex: Float = 60f, val verticalSpeed: Float = 2f,
    val retargetRadius: Float = 120f, val retargetForward: Float = 15f)

/** Finite first artillery branch; these values describe a fixed ground snapshot shot. */
data class GroundProjectileProfile(val areaDamage: Float, val areaRadius: Float, val spread: Float,
    val initialVerticalSpeed: Float, val gravity: Float, val trueGravity: Float = 0f,
    val speedSpread: Float = 0f, val resolveAtSnapshot: Boolean = false)
