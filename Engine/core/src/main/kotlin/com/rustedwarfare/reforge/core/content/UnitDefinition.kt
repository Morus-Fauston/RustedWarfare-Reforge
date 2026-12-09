package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import java.nio.file.Path
import java.util.Collections
import kotlin.math.hypot

class UnitDefinition(
    val id: String,
    val className: String,
    val radius: Double,
    val displayRadius: Double,
    val totalFrames: Int,
    val imagePath: Path,
    val imageScale: Double,
    val movement: MovementProfile,
    retainedUnconsumed: Set<String>,
    val fogOfWarSightRange: Int = 15,
    val combat: CombatProfile? = null,
    val durability: DurabilityProfile? = null,
    val building: BuildingProfile? = null,
    val production: ProductionProfile? = null,
    val build: BuildProfile? = null,
    val directHitTargetKind: DirectHitTargetKind = DirectHitTargetKind.ORDINARY,
    val pointDefense: PointDefenseProfile? = null,
    val upgrades: UpgradeProfile? = null,
    val income: IncomeProfile? = null,
    val builder: BuilderProfile? = null,
    val construction: ConstructionProfile? = null,
    val deathExplosion: DeathExplosionProfile? = null,
    val mech: MechDefinition? = null,
    val rotor: RotorDefinition? = null,
    val fixedUnderwaterTarget: FixedUnderwaterTargetProfile? = null,
    /** Explicit author surface capability; native hull qualification remains separate. */
    val authoredWaterCombat: Boolean = false,
    val shadowImagePath: Path? = null,
    val shield: ShieldProfile? = null,
    val shieldImagePath: Path? = null,
    val submarine: SubmarineProfile? = null,
    val amphibiousJet: AmphibiousJetProfile? = null,
    val transport: TransportProfile? = null,
    val transportSlots: Int = 1,
    val transportSettings: TransportSettings? = null,
    val energy: EnergyProfile? = null,
    val customActions: CustomActionsProfile? = null,
    val afterburnTrailImagePath: Path? = null,
    val groundHeight: GroundHeightProfile? = null,
    val maintenance: MaintenanceProfile? = null,
    /** Null uses the ordinary terminal fraction; an explicit zero remains a zero price. */
    val reclaimPrice: Long? = null,
    /** Positive custom HP regeneration per simulation delta; separate from helping a target. */
    val selfRegenRate: Float = 0f,
    val techLevel: Int = 1,
    val nuclearSilo: NuclearSiloProfile? = null,
    val attachmentLayout: AttachmentLayout? = null,
    val attachmentModule: AttachmentModuleProfile? = null,
    val afterburn: AfterburnProfile? = null,
    val blink: BlinkProfile? = null,
    val attackMovement: AttackMovementProfile? = null,
    val initialWeaponFlagZero: Boolean = false,
    val authoredAirCombat: Boolean = false,
    val authoredMaintenance: AuthoredMaintenance? = null,
    movementCollision: MovementCollisionShape? = null,
    val mass: Double? = null,
    val explicitMovementCollision: Boolean = movementCollision != null,
    val overrideAndReplace: List<String> = emptyList(),
    val aiHints: AiHintProfile? = null,
    val deathSound: FireSoundProfile? = null,
    val displayText: String? = null,
    val displayTextZh: String? = null,
    val displayDescription: String? = null,
    val displayDescriptionZh: String? = null,
    val isBio: Boolean = false,
    val showRangeUIGuide: Boolean = false,
    val arm1ImagePath: Path? = null,
    val arm2ImagePath: Path? = null,
    val arms: List<ArmAttachment> = emptyList(),
    val imageOffsetY: Double = 0.0,
) {
    val transportSlotsNeeded: Int get() = transportSlots
    val passiveIncomePerSecond: Double
        get() = income?.let { if (it.period > 0f) it.credits * 60.0 / it.period else 0.0 } ?: 0.0
    val energyCapacity: Float get() = energy?.maximum ?: 0f
    val energyNetRegenPerSecond: Double get() = energy?.let { it.regeneration * 60.0 } ?: 0.0
    val submergedMoveSpeed: Double? get() = effectiveSubmersible?.submergedSpeed

    val canAttackUnits: Boolean
        get() {
            val profile = combat ?: return false
            val named = profile.namedWeapons?.ordered ?: return true
            return named.any { it.canShoot && (it.canAttackLandUnits || it.canAttackFlyingUnits || it.canAttackUnderwaterUnits) }
        }

    val canAttackLandUnits: Boolean
        get() {
            val profile = combat ?: return false
            val named = profile.namedWeapons?.ordered ?: return true
            return named.any { it.canShoot && it.canAttackLandUnits }
        }

    val canAttackFlyingUnits: Boolean
        get() {
            val profile = combat ?: return false
            val named = profile.namedWeapons?.ordered ?: return false
            return named.any { it.canShoot && it.canAttackFlyingUnits }
        }

    val canAttackUnderwaterUnits: Boolean
        get() {
            val profile = combat ?: return false
            val named = profile.namedWeapons?.ordered ?: return (submarine != null || amphibiousJet != null)
            return named.any { it.canShoot && it.canAttackUnderwaterUnits }
        }

    val effectiveMaxAttackRange: Double
        get() {
            val profile = combat ?: return pointDefense?.range ?: 0.0
            val catalog = profile.namedWeapons ?: return profile.attackRange
            val active = catalog.ordered.filter { it.canShoot }
            return if (active.isEmpty()) 0.0 else active.maxOf { it.maximumRange ?: profile.attackRange }
        }

    val effectiveMinAttackRange: Double
        get() {
            val profile = combat ?: return 0.0
            val catalog = profile.namedWeapons ?: return 0.0
            val active = catalog.ordered.filter { it.canShoot }
            return if (active.isEmpty()) 0.0 else active.minOf { it.minimumRange }
        }

    val maxSplashRadius: Double
        get() {
            val profile = combat ?: return 0.0
            val catalog = profile.namedWeapons ?: return projectileSplashRadius(profile.projectile)
            val active = catalog.ordered.filter { it.canShoot }
            return if (active.isEmpty()) 0.0 else active.maxOf { projectileSplashRadius(it.projectile) }
        }

    val theoreticalSingleShotDamage: Double
        get() {
            val profile = combat ?: return 0.0
            if (profile.namedWeapons == null) return projectileShotDamage(profile.projectile)
            val components = profile.weaponAssembly.distinctDelayComponents
            var sum = 0.0
            for (component in components) {
                var groupMax = 0.0
                var hasActive = false
                for (slot in component) {
                    if (!slot.definition.canShoot) continue
                    val dmg = projectileShotDamage(slot.definition.projectile)
                    if (!hasActive || dmg > groupMax) {
                        groupMax = dmg
                        hasActive = true
                    }
                }
                if (hasActive) sum += groupMax
            }
            return sum
        }

    val theoreticalSustainedDps: Double
        get() {
            val profile = combat ?: return 0.0
            if (profile.namedWeapons == null) {
                val delay = profile.shootDelay
                return if (delay > 0.0) projectileShotDamage(profile.projectile) * (60.0 / delay) else 0.0
            }
            val components = profile.weaponAssembly.distinctDelayComponents
            var sum = 0.0
            for (component in components) {
                var groupMax = 0.0
                var hasActive = false
                for (slot in component) {
                    if (!slot.definition.canShoot) continue
                    val delay = slot.definition.shootDelay
                    val dps = if (delay > 0.0) projectileShotDamage(slot.definition.projectile) * (60.0 / delay) else 0.0
                    if (!hasActive || dps > groupMax) {
                        groupMax = dps
                        hasActive = true
                    }
                }
                if (hasActive) sum += groupMax
            }
            return sum
        }

    val nuclearOrdnanceCost: Long?
        get() = nuclearSilo?.let {
            when (it.kind) {
                NuclearSiloKind.LAUNCHER -> 11000L
                NuclearSiloKind.INTERCEPTOR -> 4000L
            }
        } ?: customActions?.actions?.firstOrNull { it.ammoProduction != null }?.ammoProduction?.price

    val nuclearOrdnanceRange: ClosedRange<Double>?
        get() = when {
            nuclearSilo?.kind == NuclearSiloKind.LAUNCHER -> 260.0..9999.0
            nuclearSilo?.kind == NuclearSiloKind.INTERCEPTOR -> 0.0..1600.0
            else -> combat?.namedWeapons?.ordered?.firstNotNullOfOrNull { it.interception?.trackingRange }
                ?.let { 0.0..it.toDouble() }
        }

    @Volatile
    private var cachedAiIntrospection: AiUnitIntrospection? = null

    fun aiIntrospection(): AiUnitIntrospection =
        cachedAiIntrospection ?: computeAiIntrospection().also { cachedAiIntrospection = it }

    private fun computeAiIntrospection(): AiUnitIntrospection {
        val unitCost = (construction?.price ?: build?.price ?: 0L)
        val rawDps = theoreticalSustainedDps
        val effectiveDps = aiHints?.effectiveDps ?: rawDps
        val derivedMicro = if (movement.type == MovementType.NONE) 0.0 else {
            val speedFactor = (movement.moveSpeed / 2.5).coerceIn(0.0, 1.0)
            val fragility = 1.0 / (1.0 + (maximumHealth ?: 500.0) / 1000.0)
            (0.2 + 0.5 * speedFactor + 0.3 * fragility).coerceIn(0.0, 1.0)
        }
        return AiUnitIntrospection(
            unitId = id,
            cost = unitCost,
            maxHp = maximumHealth ?: 0.0,
            shieldCapacity = shield?.maximum?.toDouble() ?: 0.0,
            movementType = movement.type,
            moveSpeed = movement.moveSpeed,
            submergedMoveSpeed = submergedMoveSpeed,
            fogOfWarSightRange = fogOfWarSightRange,
            transportSlotsNeeded = transportSlotsNeeded,
            canConstructUnitsOrBuildings = builder != null,
            canAttackUnits = canAttackUnits,
            canAttackLandUnits = canAttackLandUnits,
            canAttackFlyingUnits = canAttackFlyingUnits,
            canAttackUnderwaterUnits = canAttackUnderwaterUnits,
            effectiveMinAttackRange = effectiveMinAttackRange,
            effectiveMaxAttackRange = effectiveMaxAttackRange,
            theoreticalSingleShotDamage = theoreticalSingleShotDamage,
            theoreticalSustainedDps = rawDps,
            effectiveDps = effectiveDps,
            effectiveValue = aiHints?.effectiveValue ?: unitCost.toDouble(),
            targetRole = aiHints?.targetRole,
            microDemand = aiHints?.microDemand ?: derivedMicro,
            maxSplashRadius = maxSplashRadius,
            passiveIncomePerSecond = passiveIncomePerSecond,
            energyCapacity = energyCapacity,
            energyNetRegenPerSecond = energyNetRegenPerSecond,
            nuclearOrdnanceCost = nuclearOrdnanceCost,
            nuclearOrdnanceRange = nuclearOrdnanceRange,
        )
    }

    private fun projectileShotDamage(p: ProjectileProfile): Double {
        val direct = p.directDamage
        val area = p.ground?.areaDamage?.toDouble() ?: p.splash?.damage?.toDouble() ?: 0.0
        return if (p.splash != null) direct + area else maxOf(direct, area)
    }

    private fun projectileSplashRadius(p: ProjectileProfile): Double =
        (p.ground?.areaRadius ?: p.splash?.radius ?: 0f).toDouble()
    val movementCollision: MovementCollisionShape = movementCollision ?: MovementCollisionShape.Circle(radius)
    val effectiveHardCoreScale: Double = movement.effectiveHardCoreScale
    val strictExteriorWall: Boolean get() = movement.strictExteriorWall
    /**
     * Unit-vs-unit inner rigid core shape (`ADR-024 §2.2` / `ENG-P027-004`):
     * - `strictExteriorWall == true` or `effectiveHardCoreScale >= 1.0`: `100%` [movementCollision]
     * - Circle: shrunk circle `radius * effectiveHardCoreScale`
     * - Capsule + `canTurnInPlace == true`: rotation-invariant inscribed circle `capRadius * effectiveHardCoreScale`
     * - Capsule + `canTurnInPlace == false`: shrunk capsule `(length * scale, width * scale)`
     * Static terrain and buildings ALWAYS use `100%` [movementCollision].
     */
    val hardCoreCollision: MovementCollisionShape = computeHardCoreCollision(this.movementCollision, movement)
    internal val hardBoundingRadius: Double = this.movementCollision.boundingRadius
    internal val hardCoreBoundingRadius: Double = this.hardCoreCollision.boundingRadius
    internal val bufferBoundingRadius: Double = this.movementCollision.boundingRadius * WEAK_SOFT_BREATHING_SCALE

    /**
     * Effective rigid-core shape for a pairwise unit-vs-unit contact check:
     * when EITHER unit declares [strictExteriorWall], both degrade to `100%` [movementCollision].
     */
    fun pairHardCoreShape(other: UnitDefinition, forceStrict: Boolean = false): MovementCollisionShape =
        if (forceStrict || strictExteriorWall || other.strictExteriorWall) movementCollision else hardCoreCollision
    internal val locomotionStates: SubmersibleLocomotion?
        get() = amphibiousJet?.locomotion ?: submarine?.locomotion
    /** Pure data-driven submersible profile for both native markers and Phase VI-B custom submarines. */
    val effectiveSubmersible: SubmersibleMotionProfile?
        get() = movement.submersible ?: when {
            submarine == SubmarineProfile.NATIVE -> SubmersibleMotionProfile(
                surfaceHeight = 1.0,
                submergedHeight = -8.0,
                fastVerticalRate = 0.08,
                fineVerticalRate = 0.02,
                verticalAcceleration = 0.003,
                submergedSpeed = 0.45,
                submergedTurnSpeed = null,
                divingChangesRoute = false,
                diveRequiresOverWater = false,
            )
            amphibiousJet != null -> SubmersibleMotionProfile(
                surfaceHeight = 20.0,
                submergedHeight = -8.0,
                fastVerticalRate = 0.6,
                fineVerticalRate = 0.07,
                verticalAcceleration = 0.006,
                submergedSpeed = 0.4,
                submergedTurnSpeed = 1.5,
                divingChangesRoute = true,
                diveRequiresOverWater = true,
            )
            else -> null
        }
    /** Pure data-driven water/land dual speed profile; retains native hovercraft defaults without unit-ID branching. */
    val effectiveWaterLandSpeed: WaterLandSpeedProfile?
        get() = movement.waterLandSpeed ?: if (transport == TransportProfile.NATIVE_HOVERCRAFT) {
            WaterLandSpeedProfile(waterMoveSpeed = 1.2, landMoveSpeed = 0.9, waterTurnSpeed = 1.8, landTurnSpeed = 1.4)
        } else null
    /** Pure data-driven short-distance reverse threshold; retains native amphibious jet / dropship defaults. */
    val effectiveShortReverseDistance: Double?
        get() = movement.shortReverseDistance ?: if (amphibiousJet != null || transport == TransportProfile.NATIVE_DROPSHIP) {
            100.0
        } else null
    /** Pure data-driven non-air vertical pose profile; derives native Nautilus form depths purely from movement medium. */
    val effectiveVerticalPose: CustomVerticalPoseProfile?
        get() = movement.verticalPose ?: if (transport == TransportProfile.NAUTILUS_SUBMERGED) {
            when (movement.type) {
                MovementType.OVER_CLIFF_WATER -> CustomVerticalPoseProfile(targetHeight = 2.0, heightDrift = 0.0, slowDeathFall = true)
                MovementType.HOVER -> CustomVerticalPoseProfile(targetHeight = 0.1, heightDrift = 0.1, slowDeathFall = false)
                else -> CustomVerticalPoseProfile(targetHeight = -8.0, heightDrift = 0.1, slowDeathFall = false)
            }
        } else null
    /** Pure data-driven water corpse sinking flag (no unit-ID whitelist). */
    val sinksInWaterOnDeath: Boolean
        get() = movement.sinksInWaterOnDeath ?: (movement.type == MovementType.WATER || effectiveSubmersible != null)
    val retainedUnconsumed: Set<String> = Collections.unmodifiableSet(LinkedHashSet(retainedUnconsumed))
    val maximumHealth: Double? get() = durability?.maxHp ?: combat?.maxHp
    val productionRequiresCompletedConstruction: Boolean get() =
        className == "AuthoredBuilding" || when (production?.exitProfile) {
            FactoryExitProfile.CUSTOM_MECH, FactoryExitProfile.NATIVE_AIR,
            FactoryExitProfile.NATIVE_SEA, FactoryExitProfile.AUTHORED_MOBILE -> true
            else -> false
        }
}

enum class TransportProfile { NATIVE_HOVERCRAFT, NATIVE_DROPSHIP, NAUTILUS_SUBMERGED, AUTHORED }

enum class TransportUnloadTerrain { LAND, LIQUID, EITHER, NEVER }

data class TransportSettings(val capacity: Int, val passengerMovement: MovementType,
    val unloadTerrain: TransportUnloadTerrain, val unloadTicks: Int) {
    internal fun isValid() = capacity in 1..1000 && passengerMovement != MovementType.NONE && unloadTicks in 1..36000
}

/** Native work capability, independent of the ordinary builder's construction menu. */
enum class MaintenanceProfile { NATIVE_REPAIR_BAY, MECH_ENGINEER, SCOUT_BOT, MODULAR_SPIDER, AUTHORED }

data class AuthoredMaintenance(val canRepairUnits: Boolean, val canRepairBuildings: Boolean,
    val canReclaim: Boolean, val autoRepair: Boolean) {
    internal fun isValid(): Boolean = (canRepairUnits || canRepairBuildings || canReclaim) &&
        (!autoRepair || canRepairUnits || canRepairBuildings)

    fun canRepair(target: UnitDefinition): Boolean = if (target.building == null) canRepairUnits else canRepairBuildings
}

/** Finite effective custom silos share their content and presentation slots. */
data class NuclearSiloProfile(
    val arm1ImagePath: Path,
    val arm2ImagePath: Path,
    val kind: NuclearSiloKind = NuclearSiloKind.LAUNCHER,
)

enum class NuclearSiloKind(
    val unitId: String,
    val maxHp: Double,
    val constructionPrice: Long,
    val placementFootprint: BuildingFootprint,
) {
    LAUNCHER("nukeLauncherC", 1500.0, 45000L, BuildingFootprint(-2, -1, 2, 2)),
    INTERCEPTOR("antiNukeLauncherC", 2800.0, 15000L, BuildingFootprint(-1, -1, 1, 1)),
}

data class WaterLandSpeedProfile(
    val waterMoveSpeed: Double,
    val landMoveSpeed: Double,
    val waterTurnSpeed: Double? = null,
    val landTurnSpeed: Double? = null,
) {
    fun isValid(): Boolean =
        waterMoveSpeed.isFinite() && waterMoveSpeed > 0.0 &&
            landMoveSpeed.isFinite() && landMoveSpeed > 0.0 &&
            (waterTurnSpeed == null || (waterTurnSpeed.isFinite() && waterTurnSpeed > 0.0)) &&
            (landTurnSpeed == null || (landTurnSpeed.isFinite() && landTurnSpeed > 0.0))
}

data class SubmersibleMotionProfile(
    val surfaceHeight: Double = 1.0,
    val submergedHeight: Double = -8.0,
    val fastVerticalRate: Double = 0.08,
    val fineVerticalRate: Double = 0.02,
    val verticalAcceleration: Double = 0.003,
    val submergedSpeed: Double = 0.45,
    val submergedTurnSpeed: Double? = null,
    val divingChangesRoute: Boolean = false,
    val diveRequiresOverWater: Boolean = false,
) {
    fun isValid(): Boolean =
        listOf(surfaceHeight, submergedHeight, fastVerticalRate, fineVerticalRate, verticalAcceleration, submergedSpeed)
            .all { it.isFinite() && it.toFloat().isFinite() } &&
            submergedHeight < -1.0 && surfaceHeight > -1.0 &&
            (surfaceHeight.toFloat() - submergedHeight.toFloat()).isFinite() &&
            fastVerticalRate > 0.0 && fastVerticalRate.toFloat() > 0f &&
            fineVerticalRate > 0.0 && fineVerticalRate.toFloat() > 0f &&
            verticalAcceleration > 0.0 && verticalAcceleration.toFloat() > 0f &&
            submergedSpeed >= 0.0 &&
            (submergedTurnSpeed == null || (submergedTurnSpeed.isFinite() && submergedTurnSpeed > 0.0))
}

data class CustomVerticalPoseProfile(
    val targetHeight: Double,
    val heightDrift: Double = 0.0,
    val slowDeathFall: Boolean = false,
) {
    fun isValid(): Boolean =
        targetHeight.isFinite() && heightDrift.isFinite() && heightDrift >= 0.0 &&
            targetHeight.toFloat().isFinite() && heightDrift.toFloat().isFinite() &&
            (targetHeight + heightDrift).isFinite() && (targetHeight - heightDrift).isFinite() &&
            (targetHeight.toFloat() + heightDrift.toFloat() + 1f).isFinite() &&
            (targetHeight.toFloat() - heightDrift.toFloat()).isFinite()
}

data class MovementProfile(
    val type: MovementType,
    val moveSpeed: Double,
    val moveAccelerationSpeed: Double,
    val moveDecelerationSpeed: Double,
    val maxTurnSpeed: Double,
    val turnAcceleration: Double,
    val slidingMode: Boolean,
    val ignoringBody: Boolean,
    val reverseSpeedPercentage: Double = 0.0,
    val slidingDirection: Int = -1,
    val flight: FlightProfile? = null,
    val hover: HoverProfile? = null,
    val waterLandSpeed: WaterLandSpeedProfile? = null,
    val submersible: SubmersibleMotionProfile? = null,
    val verticalPose: CustomVerticalPoseProfile? = null,
    val shortReverseDistance: Double? = null,
    val sinksInWaterOnDeath: Boolean? = null,
    val canTurnInPlace: Boolean = true,
    val linearThrottle: Boolean? = null,
    val hardCoreScale: Double? = null,
    val strictExteriorWall: Boolean = false,
    val hardCoreShape: HardCoreShapeMode? = null,
) {
    /** Four-stage linear throttle & remaining-arc braking (SPEC §4.2.1): enabled for explicit flags and non-in-place turners. */
    val effectiveLinearThrottle: Boolean
        get() = linearThrottle ?: !canTurnInPlace

    /** Effective inner rigid-core scale in `(0.0, 1.0]` (`1.0` when [strictExteriorWall] is enabled). */
    val effectiveHardCoreScale: Double
        get() = if (strictExteriorWall) 1.0 else (hardCoreScale ?: DEFAULT_HARD_CORE_SCALE).coerceIn(1e-6, 1.0)
}

/** Physical dimensions in map coordinates, independent of selection and weapon targeting. */
sealed interface MovementCollisionShape {
    val boundingRadius: Double

    data class Circle(val radius: Double) : MovementCollisionShape {
        override val boundingRadius: Double get() = radius
    }

    /**
     * Closed-form capsule hull for all non-circular slender units across LAND, WATER, HOVER,
     * and AMPHIBIOUS domains (ADR-018 / SPEC §4.1.1).
     *
     * Diameter is `min(length, width)` (`capRadius`), center spine segment length is `|length - width|`
     * (`2 * halfSegment`), degenerating smoothly to a circle when `length == width`.
     * Retains source/binary alias [Rectangle] so cross-module callers dispatch seamlessly with zero
     * sharp-cornered OBB branches anywhere in the engine.
     */
    sealed class Rectangle(open val length: Double, open val width: Double) : MovementCollisionShape {
        val capRadius: Double get() = minOf(length, width) * 0.5
        val halfSegment: Double get() = kotlin.math.abs(length - width) * 0.5
        override val boundingRadius: Double get() = maxOf(length, width) * 0.5

        companion object {
            operator fun invoke(length: Double, width: Double): Capsule = Capsule(length, width)
        }
    }

    data class Capsule(override val length: Double, override val width: Double) : Rectangle(length, width)
}

const val UNIT_CONTACT_BUFFER_WIDTH = 2.0
const val DEFAULT_HARD_CORE_SCALE = 0.70
const val WEAK_SOFT_BREATHING_SCALE = 1.25

/** Optional explicit shape override for a capsule unit's inner rigid core (`ADR-024 §2.2`). */
enum class HardCoreShapeMode { CIRCLE, CAPSULE }

private fun computeHardCoreCollision(
    shape: MovementCollisionShape,
    movement: MovementProfile,
): MovementCollisionShape {
    val scale = movement.effectiveHardCoreScale
    if (movement.strictExteriorWall || scale >= 1.0 - 1e-9) return shape
    return when (shape) {
        is MovementCollisionShape.Circle -> MovementCollisionShape.Circle(shape.radius * scale)
        is MovementCollisionShape.Capsule -> when (movement.hardCoreShape) {
            HardCoreShapeMode.CIRCLE -> MovementCollisionShape.Circle(shape.capRadius * scale)
            HardCoreShapeMode.CAPSULE -> MovementCollisionShape.Capsule(shape.length * scale, shape.width * scale)
            null -> if (movement.canTurnInPlace) {
                MovementCollisionShape.Circle(shape.capRadius * scale)
            } else {
                MovementCollisionShape.Capsule(shape.length * scale, shape.width * scale)
            }
        }
    }
}

/** Tier-3 weak-soft breathing zone outline (`125%`, matching `SoftContactEnvelope` per-unit breathing pad). */
fun MovementCollisionShape.weakSoftBreathingOutline(): MovementCollisionShape = when (this) {
    is MovementCollisionShape.Circle -> copy(radius = radius * WEAK_SOFT_BREATHING_SCALE)
    is MovementCollisionShape.Capsule -> {
        val extra = capRadius * (WEAK_SOFT_BREATHING_SCALE - 1.0)
        copy(
            length = length + 2.0 * extra,
            width = width + 2.0 * extra,
        )
    }
}

/** Outline used for unit-to-unit buffer contact; terrain keeps the original hard shape. */
fun MovementCollisionShape.contactBufferOutline(): MovementCollisionShape = when (this) {
    is MovementCollisionShape.Circle -> copy(radius = radius + UNIT_CONTACT_BUFFER_WIDTH)
    is MovementCollisionShape.Capsule -> copy(
        length = length + 2.0 * UNIT_CONTACT_BUFFER_WIDTH,
        width = width + 2.0 * UNIT_CONTACT_BUFFER_WIDTH,
    )
}

enum class MovementType { LAND, NONE, AIR, WATER, HOVER, OVER_CLIFF, OVER_CLIFF_WATER }

/** A water route can begin before the unit crosses the underwater targeting threshold. */
internal enum class SubmersibleLocomotion(
    val contentName: String,
    val submergedSpeed: Double,
    val submergedTurnSpeed: Double? = null,
    val divingChangesRoute: Boolean = false,
) {
    WATER("water", .45),
    AIR_WATER("air-water", .4, 1.5, divingChangesRoute = true),
}

data class HoverProfile(val targetHeight: Double = 4.0, val heightDrift: Double = 1.5,
    val phaseSpeed: Double = 3.0, val heightChangeRate: Double = .1) {
    fun isValid(): Boolean = listOf(targetHeight, heightDrift, phaseSpeed, heightChangeRate).all { it.isFinite() && it >= 0.0 } &&
        targetHeight >= heightDrift && (targetHeight + heightDrift).isFinite()
}

data class FlightProfile(val targetHeight: Double, val heightDrift: Double,
    val heightChangeRate: Double, val startingHeightOffset: Double, val landWhenStationary: Boolean = false,
    val slowDeathFall: Boolean = false) {
    fun isValid(): Boolean = listOf(targetHeight, heightDrift, heightChangeRate, startingHeightOffset).all { it.isFinite() } &&
        targetHeight >= 0.0 && heightDrift >= 0.0 && startingHeightOffset >= 0.0 &&
        (targetHeight + heightDrift).isFinite() && (heightChangeRate == -1.0 || heightChangeRate >= 0.0)
}

/** The finite helicopter has one rotor at the body origin, drawn above its body. */
data class RotorDefinition(val imagePath: Path, val spinRate: Double)

/** Explicit finite evidence target; this grants neither submarine movement nor production. */
data class FixedUnderwaterTargetProfile(val height: Double = -8.0)

/** Explicit native capability; depth alone does not make an ordinary unit a submarine. */
enum class SubmarineProfile {
    NATIVE;

    internal val locomotion: SubmersibleLocomotion get() = SubmersibleLocomotion.WATER
}

/** Native capability and the two folding side images; independent from rotor flight. */
data class AmphibiousJetProfile(val leftWingImagePath: Path, val rightWingImagePath: Path) {
    internal val locomotion: SubmersibleLocomotion get() = SubmersibleLocomotion.AIR_WATER
}

/** Trusted original target class; a building or an unarmed life profile does not imply native membership. */
enum class DirectHitTargetKind { ORDINARY, NATIVE_BUILDING }

data class DurabilityProfile(val maxHp: Double, val deadImagePath: Path?, val maxDamagePerHit: Double? = null,
    val armor: ArmorProfile? = null)

data class ArmorProfile(val reduction: Double, val minimumDamage: Double = 1.0) {
    internal fun isValid(): Boolean = reduction.isFinite() && reduction >= 0.0 &&
        minimumDamage.isFinite() && minimumDamage >= 0.0
}

/** Actual shield capacity and per-simulation-time regeneration, separate from hit display. */
data class ShieldProfile(
    val maximum: Float,
    val regeneration: Float,
    val startAtZero: Boolean = false,
    val directional: Boolean = false,
) {
    fun isValid(): Boolean = maximum.isFinite() && maximum > 0f && regeneration.isFinite() && regeneration >= 0f
}

/** Weapon energy is separate from the point-defense module's different exhaustion rule. */
data class EnergyProfile(val maximum: Float, val regeneration: Float, val rechargingRegeneration: Float,
    val needsFullRecharge: Boolean, val dieOnZero: Boolean = false)

/** Finite custom ground body's physical height; it does not grant flight movement. */
data class GroundHeightProfile(val target: Float)

/** The qualified conversion/action subset; no executable text or arbitrary expression interpreter. */
enum class AutomaticActionCondition { ENERGY_EMPTY, OVER_WATER, NOT_OVER_WATER }
data class GroundLaunchProfile(val turretName: String, val price: Long, val range: Double,
    val movementType: MovementType, val payloadUnitTypeId: String)
data class AmmoProductionProfile(val price: Long, val queueLimit: Int)
data class CustomActionDefinition(val name: String, val actionId: String, val targetTypeId: String?,
    val rate: Float, val energySet: Float?, val cooldown: Int = 0,
    val canPlayerCancel: Boolean = false, val allowMultipleInQueue: Boolean = false,
    val automatic: AutomaticActionCondition? = null, val visible: Boolean = true,
    val cannotMove: Boolean = false, val rotateTo: Double? = null, val rotateToOrBackwards: Boolean = false,
    val highPriority: Boolean = false, val requiresOverWater: Boolean = false, val groundLaunch: GroundLaunchProfile? = null,
    val ammoProduction: AmmoProductionProfile? = null, val blinkWork: BlinkWork? = null,
    val ignoreFactorySpeed: Boolean = false) {
    init {
        require(listOfNotNull(targetTypeId, groundLaunch, ammoProduction, blinkWork).size == 1)
        require(automatic == null || targetTypeId != null)
    }
}
class CustomActionsProfile(actions: List<CustomActionDefinition>, val automaticCooldown: Float = 60f) {
    val actions: List<CustomActionDefinition> = Collections.unmodifiableList(ArrayList(actions))
}

/** Qualified custom AA beam art and reuse; ordinary instant lightning keeps its own lifetime. */
data class BeamProfile(val image: Path, val startImage: Path, val endImage: Path)
data class BuildingFootprint(val left: Int, val top: Int, val right: Int, val bottom: Int)
data class FootprintAnchor(val offsetX: Float, val offsetY: Float)
data class BuildingProfile(val footprint: BuildingFootprint, val backImagePath: Path? = null,
    val anchor: FootprintAnchor? = null, val placementFootprint: BuildingFootprint = footprint,
    val requiresResourcePool: Boolean = false,
    val foundationMovementType: MovementType? = null)
class BuilderProfile(buildingTypeIds: List<String>, val range: Float = 85f,
    val preparation: Float = 30f, val decay: Float = 1.3f, val repairRate: Float = .2f,
    val buildSpeedMultiplier: Float = 1f, val mainNanoTurret: String? = null,
    nanoConstructionTypes: Set<String> = emptySet(), val independentNanoTurnSpeed: Float? = null,
    val buildingRangeBonus: Float = 0f) {
    val buildingTypeIds: List<String> = Collections.unmodifiableList(ArrayList(buildingTypeIds))
    val nanoConstructionTypes: Set<String> = Collections.unmodifiableSet(LinkedHashSet(nanoConstructionTypes))
}
data class ConstructionProfile(val price: Long, val rate: Float)

/** Non-constructible deployed building form toggled from a mobile unit via custom actions (zero unit ID hardcodes). */
val UnitDefinition.isDeployableBuildingForm: Boolean
    get() = building != null && construction == null && customActions != null

/** Cost and rate after an authorized construction action has selected the target. */
val UnitDefinition.siteConstruction: ConstructionProfile?
    get() = construction ?: build?.takeIf { building == null && movement.type != MovementType.NONE }
        ?.let { ConstructionProfile(it.price, it.rate) }

fun UnitDefinition.canConstruct(target: UnitDefinition): Boolean {
    val profile = builder ?: return false
    val construction = when {
        target.id in profile.nanoConstructionTypes -> target.siteConstruction
        maintenance == MaintenanceProfile.MODULAR_SPIDER -> target.construction ?: ModularSpiderRules.mobileConstruction(target)
        else -> target.construction
    } ?: return false
    return target.id in profile.buildingTypeIds && target.maximumHealth != null &&
        construction.price >= 0L && construction.rate.isFinite() && construction.rate > 0f
}
enum class FactoryExitProfile { NATIVE_LAND, CUSTOM_MECH, NATIVE_AIR, NATIVE_SEA, CUSTOM_NAUTILUS, NATIVE_EXPERIMENTAL, AUTHORED_MOBILE }

/** Orthogonal air-factory product admission across authored and native flight/transport/recon capabilities. */
internal fun acceptsNativeAirProduct(product: UnitDefinition): Boolean {
    if (BomberRules.supports(product)) return true
    if (product.movement.type != MovementType.AIR) return false
    return product.transport == TransportProfile.NATIVE_DROPSHIP ||
        (product.transport == TransportProfile.AUTHORED && product.transportSettings?.isValid() == true) ||
        product.authoredAirCombat ||
        (product.combat != null && (product.rotor != null || product.amphibiousJet != null ||
            (product.afterburn != null && product.combat.projectile.beam != null))) ||
        (product.combat == null && product.transport == null && product.className == "CustomUnitMetadata" &&
            product.fogOfWarSightRange >= 15)
}

/** Author buildings declare their terrain class; native sea factories retain their existing water fallback. */
val UnitDefinition.foundationMovementType: MovementType
    get() = building?.foundationMovementType
        ?: if (production?.exitProfile == FactoryExitProfile.NATIVE_SEA) MovementType.WATER else movement.type

class ProductionProfile(unitTypeIds: List<String>, val exitProfile: FactoryExitProfile = FactoryExitProfile.NATIVE_LAND,
    val speedMultiplier: Float = 1f, val rallyEnabled: Boolean = false) {
    constructor(unitTypeId: String) : this(listOf(unitTypeId))
    val unitTypeIds: List<String> = Collections.unmodifiableList(ArrayList(unitTypeIds))
    val unitTypeId: String get() = unitTypeIds.first()
    override fun equals(other: Any?): Boolean = other is ProductionProfile && unitTypeIds == other.unitTypeIds && exitProfile == other.exitProfile && speedMultiplier == other.speedMultiplier && rallyEnabled == other.rallyEnabled
    override fun hashCode(): Int = 31 * (31 * (31 * unitTypeIds.hashCode() + exitProfile.hashCode()) + speedMultiplier.hashCode()) + rallyEnabled.hashCode()
    override fun toString(): String = "ProductionProfile(unitTypeIds=$unitTypeIds, exitProfile=$exitProfile, speedMultiplier=$speedMultiplier, rallyEnabled=$rallyEnabled)"
}
data class BuildProfile(val price: Long, val rate: Float)
data class IncomeProfile(val period: Float, val credits: Float) {
    companion object {
        /** Keep binary32 ticks and the existing 0.1-tick threshold distinguishable. */
        internal const val MAX_PERIOD = 1_000_000f
    }
}

data class DeathExplosionProfile(val damage: Float, val radius: Float, val expandTime: Float,
    val nuclear: Boolean = false, val authored: Boolean = false)

data class UpgradeActionProfile(val actionKey: String, val targetTypeId: String, val price: Long, val rate: Float,
    val completionCredits: Long = 0L)

class UpgradeProfile(actions: List<UpgradeActionProfile>) {
    val actions: List<UpgradeActionProfile> = Collections.unmodifiableList(ArrayList(actions))
}

/** Finite point defense; an attached barrel follows the current module heading. */
data class PointDefenseProfile(val range: Double = 160.0, val muzzleOffsetX: Double = 0.0,
    val muzzleOffsetY: Double = -13.0, val recharge: Float = .0004f, val cost: Float = .11f,
    val initialEnergy: Float = 1f, val attachedBarrel: Double? = null, val authored: Boolean = false,
    val fireSound: FireSoundProfile? = null, val energyUsage: Float = 0f) {
    fun muzzle(position: Position, heading: Double): Position {
        val offset = attachedBarrel?.let { ScreenPlane.displacement(heading, it) } ?: Position(muzzleOffsetX, muzzleOffsetY)
        return Position(position.x + offset.x, position.y + offset.y)
    }
}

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
    val chargeEffectImagePath: Path? = null)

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

data class ProjectileInterceptionProfile(val landingRange: Float, val trackingRange: Float, val minimumHeight: Float) {
    internal fun isValid(): Boolean =
        listOf(landingRange, trackingRange).all { it > 0f && (it * it).isFinite() } &&
            minimumHeight.isFinite() && minimumHeight >= 0f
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

/** Open data-driven world sound event reference; never an audio filename or client UI sound. */
data class FireSoundProfile(
    val eventId: String,
    val volume: Float,
    val pitch: Float = 1f,
    val pitchRange: SoundPitchRange = SoundPitchRange(pitch, pitch),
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

/** Data-driven projectile appearance descriptor for runtime rendering (consumed in ENG-P019-002+). */
data class ProjectileVisualDescriptor(
    val key: String? = null,
    val imagePath: Path? = null,
    val drawType: Int? = null,
    val drawSize: Float? = null,
    val color: String? = null,
    val frame: Int? = null,
    val largeHitEffect: Boolean = false,
)

data class TurretMount(val localX: Double = 0.0, val localY: Double = 0.0)
data class WeaponRecoil(val offset: Double = -2.0, val outTime: Double = 4.0, val returnTime: Double = 7.0)
data class IdleSweepProfile(val angle: Double, val delay: Float, val speedFactor: Float,
    val randomDelayExclusive: Int, val onlyWhenStationary: Boolean = false)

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
    val building: Double = 1.0)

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
