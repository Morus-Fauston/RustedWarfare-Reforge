package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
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
    val isPickableStartingUnit: Boolean = false,
    val startFalling: Boolean = false,
    val isBio: Boolean = false,
    val showRangeUIGuide: Boolean = false,
    val arm1ImagePath: Path? = null,
    val arm2ImagePath: Path? = null,
    val arms: List<ArmAttachment> = emptyList(),
    projectileTable: Map<String, ProjectileProfile> = emptyMap(),
    placementRules: List<PlacementRuleDefinition> = emptyList(),
    buildOptions: Map<String, BuildOption> = emptyMap(),
    val visuals: UnitVisuals? = null,
    val modActions: ModActionSet? = null,
    customSchema: CustomUnitSchema = CustomUnitSchema(),
    val imageOffsetY: Double = 0.0,
    internal val nativeIni: Boolean = false,
    resourcePrice: Map<String, Double> = emptyMap(),
    streamPrice: Map<String, Double> = emptyMap(),
) {
    internal val streamPrice = if (streamPrice.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(streamPrice))
    internal val resourcePrice = if (resourcePrice.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(resourcePrice))
    // Action hosts seed mutable tags at registration. All tag readers then see removals
    // through the same sparse overlay, including proximity and team-count filters.
    val projectileTable: Map<String, ProjectileProfile> = Collections.unmodifiableMap(LinkedHashMap(projectileTable))
    internal val mountActions = attachmentLayout?.slots?.mapNotNull { slot ->
        slot.policy?.show?.let { slot.number to LogicBoolean.compile(it, customSchema) }
    }?.toMap().orEmpty()
    val placementRules: List<PlacementRuleDefinition> = Collections.unmodifiableList(ArrayList(placementRules))
    val buildOptions: Map<String, BuildOption> = Collections.unmodifiableMap(LinkedHashMap(buildOptions))
    fun linkedAppearanceTypes(): Set<String> = buildSet {
        addAll(production?.unitTypeIds.orEmpty())
        addAll(builder?.buildingTypeIds.orEmpty())
        upgrades?.actions?.forEach { add(it.targetTypeId) }
        customActions?.actions?.forEach { it.targetTypeId?.let(::add) }
        attachmentLayout?.slots?.forEach { add(it.initialTypeId) }
        modActions?.rules?.deathSpawns?.forEach { add(it.type) }
        modActions?.actions?.values?.forEach { action ->
            action.temporary?.let(::add)
            action.convert?.let(::add)
            action.spawns.forEach { add(it.type) }
        }
    }

    internal val initialActionTags = if (modActions == null) emptySet() else customSchema.tags
    val customSchema = if (initialActionTags.isEmpty()) customSchema else
        CustomUnitSchema(customSchema.local, customSchema.global, customSchema.memory)

    /** Mobile command ships opt in by tag. Income on a mobile carrier alone is not a headquarters. */
    val isCommandBase: Boolean = id.equals(CoreModCatalog.LEGACY_COMMAND_BASE_ID, true) ||
        (initialActionTags.ifEmpty { this.customSchema.tags }).any {
            it.equals("commandBase", true) || it.equals(CoreModCatalog.LEGACY_COMMAND_BASE_ID, true) || it.equals("command", true)
        } || (building != null && !building.requiresResourcePool && production != null && producesIncome(creditsOnly = true))

    val isEconomicBuilding: Boolean = building != null && (building.requiresResourcePool || producesIncome(creditsOnly = false))

    private fun producesIncome(creditsOnly: Boolean): Boolean {
        if (passiveIncomePerSecond > 0.0) return true
        val rules = modActions?.rules ?: return false
        if (rules.balances.rate <= 0.0) return false
        return rules.generation.any { grant ->
            val resource = grant.key == "credits" ||
                !creditsOnly && (grant.key in customSchema.local || grant.key in customSchema.global)
            resource && ((grant.value as? LogicNode.Constant)?.value as? Double ?: 0.0) > 0.0
        }
    }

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

class TransportConditions internal constructor(internal val unload: LogicNode?, internal val kill: LogicNode?)

internal val nativeCommands = setOf("repair","reclaim","setRally")

data class CargoLoad(val name: String, val count: Int, val setFlags: Int = 0, val ammo: Double = 0.0)

data class TransportSettings(val capacity: Int, val passengerMovement: MovementType,
    val unloadTerrain: TransportUnloadTerrain, val unloadTicks: Int,
    val native: Boolean = false, val option: Boolean = true, val single: Boolean = false,
    val kill: Boolean = true, val blockAirWater: Boolean = true, val movements: Set<MovementType> = emptySet(),
    val tags: Set<String> = emptySet(), val cargo: Map<String, List<CargoLoad>> = emptyMap(),
    val blockCarriers: Boolean = true, val keepCargoTeam: Boolean = false,
    val heal: Double = 0.0, val keepWaypoints: Boolean = false, val neutralAny: Boolean = false,
    val takeTeam: Boolean = false, val revert: Boolean = false, val conditions: TransportConditions? = null,
) {
    internal fun isValid() = (capacity in 1..1000 || native && capacity >= 0) && passengerMovement != MovementType.NONE && unloadTicks in 1..36000
}

/** Native work capability, independent of the ordinary builder's construction menu. */
enum class MaintenanceProfile { NATIVE_REPAIR_BAY, MECH_ENGINEER, SCOUT_BOT, MODULAR_SPIDER, AUTHORED }

data class AuthoredMaintenance(val canRepairUnits: Boolean, val canRepairBuildings: Boolean,
    val canReclaim: Boolean, val autoRepair: Boolean,
    val repairRange: Double? = null, val reclaimRange: Double? = null,
    val nearRepair: Boolean = false, val nearReclaim: Boolean = false, val reclaimRate: Float? = null,
    val repairTags: Set<String> = emptySet(), val reclaimTags: Set<String> = emptySet()) {
    internal fun range(reclaim: Boolean, reach: Double, normal: Double): Double =
        if (if (reclaim) nearReclaim else nearRepair)
            maxOf(0.0, ((if (reclaim) reclaimRange else repairRange) ?: 5.0) + reach)
        else (if (reclaim) reclaimRange else repairRange) ?: normal
    internal fun isValid(native: Boolean = false): Boolean = (native || canRepairUnits || canRepairBuildings || canReclaim) &&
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
    val joinsGroup: Boolean = true, val ignoreMoves: Boolean = false,
    val unselectable: Boolean = false, val untargetable: Boolean = false,
    val reverseThrust: Boolean = false,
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
    fun isValid(native: Boolean = false): Boolean = targetHeight.isFinite() &&
        listOf(heightDrift, phaseSpeed, heightChangeRate).all { it.isFinite() && it >= 0.0 } &&
        (native || targetHeight >= heightDrift) && (targetHeight + heightDrift).isFinite()
}

data class FlightProfile(val targetHeight: Double, val heightDrift: Double,
    val heightChangeRate: Double, val startingHeightOffset: Double, val landWhenStationary: Boolean = false,
    val slowDeathFall: Boolean = false) {
    fun isValid(native: Boolean = false): Boolean = listOf(targetHeight, heightDrift, heightChangeRate, startingHeightOffset).all { it.isFinite() } &&
        (native || targetHeight >= 0.0 && startingHeightOffset >= 0.0) && heightDrift >= 0.0 &&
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
    fun isValid(drain: Boolean = false): Boolean = maximum.isFinite() && maximum > 0f && regeneration.isFinite() && (drain || regeneration >= 0f)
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
    get() = construction ?: build?.takeIf { building == null && (nativeIni || movement.type != MovementType.NONE) }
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
    if (product.nativeIni) return product.building == null && product.build != null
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
    val fireSound: FireSoundProfile? = null, val energyUsage: Float = 0f,
    val battery: DefenseBattery? = null) {
    fun muzzle(position: Position, heading: Double): Position {
        val offset = attachedBarrel?.let { ScreenPlane.displacement(heading, it) } ?: Position(muzzleOffsetX, muzzleOffsetY)
        return Position(position.x + offset.x, position.y + offset.y)
    }
}

class DefenseBattery internal constructor(internal val mounts: List<Pair<PointDefenseProfile, LogicNode?>>)
