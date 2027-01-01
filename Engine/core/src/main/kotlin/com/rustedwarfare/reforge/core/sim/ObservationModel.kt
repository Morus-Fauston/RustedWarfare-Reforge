package com.rustedwarfare.reforge.core.sim
import com.rustedwarfare.reforge.core.content.MovementType

import com.rustedwarfare.reforge.core.navigation.*
import java.util.Collections

/** Trusted host queue state. Nonces and payment details never enter player queue DTOs. */
data class QueuedProductionObservation(val typeId: String, val unitNonce: String,
    val progress: Float, val cost: Long, val rate: Float)

class EconomyObservation private constructor(
    val preciseBalances: Map<String, Double>?,
    eagerBalances: Map<String, Long>?,
    eagerQueued: Map<String, List<QueuedProductionObservation>>?,
    private val lazyDelegate: (() -> EconomyObservation)?,
) {
    constructor(
        balances: Map<String, Long>,
        queuedProduction: Map<String, List<QueuedProductionObservation>> = emptyMap(),
        preciseBalances: Map<String, Double>? = null,
    ) : this(
        preciseBalances = preciseBalances?.let { Collections.unmodifiableMap(LinkedHashMap(it)) },
        eagerBalances = Collections.unmodifiableMap(LinkedHashMap(balances)),
        eagerQueued = Collections.unmodifiableMap(queuedProduction.mapValuesTo(linkedMapOf()) { immutable(it.value) }),
        lazyDelegate = null,
    )

    internal constructor(
        preciseBalances: Map<String, Double>?,
        lazyDelegate: () -> EconomyObservation,
    ) : this(
        preciseBalances = preciseBalances,
        eagerBalances = null,
        eagerQueued = null,
        lazyDelegate = lazyDelegate,
    )

    private var resolvedBalances: Map<String, Long>? = eagerBalances
    private var resolvedQueued: Map<String, List<QueuedProductionObservation>>? = eagerQueued

    val balances: Map<String, Long>
        get() = resolvedBalances ?: checkNotNull(lazyDelegate).invoke().also {
            resolvedBalances = it.balances
            resolvedQueued = it.queuedProduction
        }.balances

    val queuedProduction: Map<String, List<QueuedProductionObservation>>
        get() = resolvedQueued ?: checkNotNull(lazyDelegate).invoke().also {
            resolvedBalances = it.balances
            resolvedQueued = it.queuedProduction
        }.queuedProduction
}

data class ProductionQueueItem(val typeId: String, val progress: Float)

data class UpgradeQueueItem(val actionKey: String, val targetTypeId: String, val progress: Float)

data class PendingUpgradeObservation(val actionKey: String, val targetTypeId: String, val progress: Float,
    val cost: Long, val rate: Float)

class UpgradeObservation private constructor(
    eagerQueues: Map<String, List<PendingUpgradeObservation>>?,
    private val lazyQueues: (() -> Map<String, List<PendingUpgradeObservation>>)?,
) {
    constructor(queues: Map<String, List<PendingUpgradeObservation>>) : this(
        eagerQueues = Collections.unmodifiableMap(queues.mapValuesTo(linkedMapOf()) { immutable(it.value) }),
        lazyQueues = null,
    )

    internal constructor(lazyQueues: () -> Map<String, List<PendingUpgradeObservation>>) : this(
        eagerQueues = null,
        lazyQueues = lazyQueues,
    )

    private var resolvedQueues: Map<String, List<PendingUpgradeObservation>>? = eagerQueues

    val queues: Map<String, List<PendingUpgradeObservation>>
        get() = resolvedQueues ?: checkNotNull(lazyQueues).invoke().also { resolvedQueues = it }
}

enum class MatchMessageChannel {
    FEED,
    BANNER,
}

data class AuthoritativeMessageObservation(
    val messageId: Long,
    val stepIndex: Long,
    val channel: MatchMessageChannel,
    val text: String,
    val durationTicks: Int,
    val spans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan> = emptyList(),
)

enum class ObjectiveStatus {
    ACTIVE,
    COMPLETED,
    FAILED,
}

data class ObjectiveEntry(
    val id: String,
    val status: ObjectiveStatus,
    val text: String,
    val spans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan> = emptyList(),
)

data class WorldTextObservation(
    val id: String,
    val position: Position,
    val text: String,
    val spans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>,
    val visibility: com.rustedwarfare.reforge.core.sim.text.WorldTextVisibility,
    val colorRgb: Int? = null,
    val scale: Double = 1.0,
    val offsetY: Double = 0.0,
)

data class ButtonObservation(
    val id: String,
    val anchor: com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor?,
    val position: Position?,
    val unitId: String?,
    val spans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>,
    val enabled: Boolean,
    val cooldownTicks: Int,
    val cooldownUntilStep: Long,
    val lastClickStep: Long?,
    val hotkey: String?,
    val disabledHint: String?,
)

data class ScreenTextObservation(
    val id: String,
    val anchor: com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor,
    val text: String,
    val spans: List<com.rustedwarfare.reforge.core.sim.text.StyledTextSpan>,
    val colorRgb: Int? = null,
    val priority: Int = 0,
)

data class TileCellDeltaObservation(
    val col: Int,
    val row: Int,
    val groundGid: Int,
    val detailsGid: Int,
    val details2Gid: Int,
    val itemsGid: Int,
    val semantics: Short,
)

class UpgradeQueueObservation(val unitId: String, items: List<UpgradeQueueItem>) {
    val items: List<UpgradeQueueItem> = immutable(items)
    override fun equals(other: Any?): Boolean = other is UpgradeQueueObservation && unitId == other.unitId && items == other.items
    override fun hashCode(): Int = 31 * unitId.hashCode() + items.hashCode()
}

class FactoryQueueObservation(val factoryId: String, items: List<ProductionQueueItem>, val rally: Position? = null) {
    val items: List<ProductionQueueItem> = immutable(items)
    override fun equals(other: Any?): Boolean = other is FactoryQueueObservation &&
        factoryId == other.factoryId && items == other.items && rally == other.rally
    override fun hashCode(): Int = 31 * (31 * factoryId.hashCode() + items.hashCode()) + rally.hashCode()
}

data class UnitObservation(
    val unitId: String,
    val ownerPlayerId: String,
    val typeId: String,
    val position: Position,
    val heading: Double,
    val speed: Double,
    /** Steering-rate state (reference cg), applied only when body steering is invoked. */
    val angularVelocity: Double,
    val moveTarget: Position?,
    val pathPoints: List<Position>,
    val movementState: MovementState,
    val health: Double? = null,
    val maxHealth: Double? = null,
    val alive: Boolean = true,
    val attackTargetId: String? = null,
    val turretHeading: Double = heading,
    val cooldown: Double? = null,
    val height: Double = 0.0,
    val pointDefense: PointDefenseObservation? = null,
    val tasks: List<UnitTask> = emptyList(),
    val constructionProgress: Float = 1f,
    val constructionTargetId: String? = null,
    val mechPose: MechPose? = null,
    val flightPose: FlightPose? = null,
    val waterPose: WaterPose? = null,
    val hoverPose: HoverPose? = null,
    val shield: ShieldObservation? = null,
    val submarine: SubmarineObservation? = null,
    val amphibiousJet: AmphibiousJetObservation? = null,
    /** Trusted-host relation. Carried bodies are excluded from player world observations. */
    val carriedBy: String? = null,
    val transport: TransportObservation? = null,
    val transportExit: TransportExitObservation? = null,
    val energy: EnergyObservation? = null,
    val unitActions: UnitActionsObservation? = null,
    val nuclearDoors: Float? = null,
    val attachment: AttachedUnitObservation? = null,
    val attachmentOverview: AttachmentOverview? = null,
    val factoryRally: Position? = null,
    val moveArrival: MoveArrival? = null,
    val cohortEscortYielding: Boolean = false,
    val holdPosition: Boolean = false,
    val factoryExitPhasing: Boolean = false,
    val diedAtStep: Long? = null,
    val worldId: String = Scenario.DEFAULT_SUB_WORLD_ID,
    val visualOverrides: UnitVisualObservation? = null,
    val modifiedStats: UnitPanelStats? = null,
    val buildGates: Map<String, BuildGate> = emptyMap(),
    val placementTags: Set<String>? = null,
    val sitePaidCredits: Long? = null,
) {
    val customDisplayName: String? get() = visualOverrides?.displayName
    val visibleDecals: Long get() = visualOverrides?.visibleDecals ?: 0L
}

/** Reuse the optional name slot so vanilla units pay no per-observation mask allocation. */
sealed class ModExecutionFailure(message: String, cause: Throwable? = null) : IllegalStateException(message,cause)

class ModStatFailure internal constructor(unit: String, action: String, cause: Throwable, field: String = "setUnitStats") :
    ModExecutionFailure("Match aborted due to 0/0 in $unit [$action].$field",cause)

class UnsafeModSpawn internal constructor(unit: String, action: String, field: String) :
    ModExecutionFailure("Match aborted before unsafe mass spawn at invalid coordinates in $unit [$action].$field")

data class DecalSample(val scale: Float, val scaleX: Float, val scaleY: Float, val alpha: Float, val frame: Int? = null,
    val x: Float? = null, val y: Float? = null, val dx: Float? = null, val dy: Float? = null)
data class UnitPanelStats(
    val armor: Double, val incomingFactor: Double, val damageFactor: Double, val reloadTicks: Double?,
    val range: Double?, val speed: Double, val sight: Int,
)

data class UnitVisualObservation(val displayName: String?, val visibleDecals: Long,
    val decals: Map<Int, DecalSample> = emptyMap())

data class AttachedUnitObservation(val parentUnitId: String, val slot: Int, val empty: Boolean,
    val drawOnBottom: Boolean = false, val attackable: Boolean = !empty,
    val selectable: Boolean = false, val lockLegs: Boolean = false, val drawOnTop: Boolean = false,
    val visible: Boolean = true)
data class AttachmentSlotObservation(val number: Int, val unitId: String, val typeId: String, val progress: Float)
data class AttachmentOverview(val selectedSlot: Int?, val slots: List<AttachmentSlotObservation>)

data class EnergyObservation(val current: Float, val maximum: Float, val recharging: Boolean)
data class UnitActionObservation(val name: String, val queueIndex: Int?, val progress: Float?,
    val cooldownRemaining: Int, val available: Boolean,
    val lockMessage: String? = null, val groundTargeted: Boolean = false, val terrain: MovementType? = null,
    val modAction: Boolean = false, val cancellable: Boolean = false, val title: String? = null, val titleZh: String? = null)
data class QueuedUnitActionObservation(val name: String, val progress: Float, val target: Position?)
data class UnitActionsObservation(val actions: List<UnitActionObservation>, val automaticCooldown: Float,
    val stockpile: Int? = null, val queue: List<QueuedUnitActionObservation> = emptyList(),
    val interceptorOnline: Boolean? = null)

data class TransportObservation(val passengerIds: List<String>?, val passengerCount: Int,
    val occupiedSlots: Int, val capacity: Int, val unloading: Boolean, val unloadRemaining: Float?,
    val canUnload: Boolean = false, val passengerTypeIds: List<String> = emptyList())

data class TransportExitObservation(val previousCarrierId: String, val remaining: Float)

/** Actual visible form; future flight intent and the integrator are owner-only. */
data class AmphibiousJetObservation(val flyingIntent: Boolean?, val verticalSpeed: Float?,
    val underwater: Boolean, val surfacePresentation: Boolean,
    val movementType: com.rustedwarfare.reforge.core.content.MovementType,
    val maximumSpeed: Double, val attackRange: Double, val wingFold: Float,
    val phase: Float, val sinkSpeed: Float, val settled: Boolean, val canDive: Boolean? = null)

/** Actual public depth state; control intent and vertical integrator are owner-only. */
data class SubmarineObservation(val surfaceIntent: Boolean?, val verticalSpeed: Float?, val underwater: Boolean,
    val surfacePresentation: Boolean, val maximumSpeed: Double, val attackRange: Double)

/** Visible durability state; no source identity or hidden combat scheduling. */
data class ShieldObservation(val current: Float, val maximum: Float, val displayDamage: Float = 0f)

/** Current visible hover state; its height does not grant the AIR target category. */
data class HoverPose(val velocity: Position, val heightPhase: Double)

/** Visible ordinary water-body state; it has neither legs nor host identities. */
data class WaterPose(val reversing: Boolean, val sinkSpeed: Float, val settled: Boolean)

/** Current visible physical flight state, without host identities or future commands. */
data class FlightPose(val velocity: Position, val height: Double, val heightPhase: Double,
    val rotorPhase: Double, val rotorHeading: Double, val rotorHeightOffset: Double,
    val fall: FlightFallPose? = null)

data class FlightFallPose(val speed: Float, val landed: Boolean, val landedInWater: Boolean, val settled: Boolean)

/** Host-only identity/target and arithmetic state. Never copied into player DTOs. */
data class ProjectileObservation(val objectId: Long, val sourceUnitId: String, val targetUnitId: String?,
    val position: Position, val heading: Double, val remainingLife: Double, val offset: Position, val scatter: Float,
    val height: Double = 0.0, val age: Float = 0f, val deflectionHealth: Float = 1f,
    val intercepted: Boolean = false, val ground: GroundProjectileObservation? = null,
    val missile: MissileObservation? = null, val areaExpansion: AreaExpansionObservation? = null,
    val sourceWeaponName: String? = null, val ballistic: BallisticObservation? = null,
    val appearance: ProjectileAppearance = ProjectileAppearance.STANDARD, val lightning: LightningSegment? = null,
    val beam: BeamSegment? = null, val alwaysVisibleInFog: Boolean = false,
    val worldId: String = Scenario.DEFAULT_SUB_WORLD_ID)

/** Captured endpoint of a visible instant discharge; no host object or hidden future target. */
data class LightningSegment(val end: Position, val endHeight: Double)

/** Current visible beam endpoint, captured without a host target identity. */
data class BeamSegment(val end: Position, val endHeight: Double, val textureOffset: Float = 0f,
    val resourceUnitType: String? = null, val visibleSourceUnitId: String? = null)

/** Open data-driven launch appearance, independent of hidden source identity or closed unit enums. */
data class ProjectileAppearance(
    val name: String,
    val red: Int,
    val green: Int,
    val blue: Int,
    val drawSize: Float,
    val colorHex: String? = null,
    val imageKey: String? = null,
    val drawType: Int? = null,
    val frame: Int? = null,
    val largeHitEffect: Boolean = false,
) : Comparable<ProjectileAppearance> {
    override fun compareTo(other: ProjectileAppearance): Int =
        COMPARE_ORDER.compare(this, other)

    companion object {
        private val COMPARE_ORDER: Comparator<ProjectileAppearance> = compareBy<ProjectileAppearance> { it.name }
            .thenBy { it.red }.thenBy { it.green }.thenBy { it.blue }.thenBy { it.drawSize }
            .thenBy { it.colorHex }.thenBy { it.imageKey }.thenBy { it.drawType }
            .thenBy { it.frame }.thenBy { it.largeHitEffect }
        val STANDARD = ProjectileAppearance("STANDARD", 255, 255, 0, 2f)
        val SUBMARINE_MISSILE = ProjectileAppearance("SUBMARINE_MISSILE", 230, 230, 50, 2f)
        val SUBMARINE_TORPEDO = ProjectileAppearance("SUBMARINE_TORPEDO", 30, 30, 150, 1f)
        val AMPHIBIOUS_LIGHTNING = ProjectileAppearance("AMPHIBIOUS_LIGHTNING", 247, 212, 129, 2f)
        val SPIDER_LIGHTNING = ProjectileAppearance("SPIDER_LIGHTNING", 204, 238, 238, 2f)
        val AA_BEAM = ProjectileAppearance("AA_BEAM", 255, 255, 255, 2f)
        val NUCLEAR = ProjectileAppearance("NUCLEAR", 255, 238, 160, 3f)
        val INTERCEPTOR = ProjectileAppearance("INTERCEPTOR", 238, 238, 0, 2f)
        val SCOUT_PAYLOAD = ProjectileAppearance("SCOUT_PAYLOAD", 238, 238, 0, .9f)
        val BOMBER_BOMB = ProjectileAppearance("BOMBER_BOMB", 0, 0, 0, 1f)
        val BOMBER_DEPTH_CHARGE = ProjectileAppearance("BOMBER_DEPTH_CHARGE", 0, 0, 0, 1f)
        val MECH_FLAME = ProjectileAppearance("MECH_FLAME", 255, 165, 69, .3f)

        fun fromDescriptor(
            descriptor: com.rustedwarfare.reforge.core.content.ProjectileVisualDescriptor?,
            fallback: ProjectileAppearance = STANDARD,
        ): ProjectileAppearance {
            if (descriptor == null) return fallback
            val hasCustom = descriptor.color != null || descriptor.drawSize != null ||
                descriptor.imagePath != null || descriptor.drawType != null ||
                descriptor.frame != null || descriptor.largeHitEffect
            if (!hasCustom) return fallback
            val rgb = parseRgb(descriptor.color) ?: Triple(fallback.red, fallback.green, fallback.blue)
            val customName = descriptor.key?.takeIf { it.isNotBlank() }?.let { "CUSTOM:$it" } ?: fallback.name
            return ProjectileAppearance(
                name = customName,
                red = rgb.first,
                green = rgb.second,
                blue = rgb.third,
                drawSize = descriptor.drawSize ?: fallback.drawSize,
                colorHex = descriptor.color,
                imageKey = descriptor.imageKey ?: descriptor.imagePath?.fileName?.toString(),
                drawType = descriptor.drawType,
                frame = descriptor.frame,
                largeHitEffect = descriptor.largeHitEffect,
            )
        }

        private fun parseRgb(raw: String?): Triple<Int, Int, Int>? {
            val cleaned = raw?.trim()?.removePrefix("#") ?: return null
            val hex = when (cleaned.length) {
                6 -> cleaned
                8 -> cleaned.substring(2)
                else -> return null
            }
            val r = hex.substring(0, 2).toIntOrNull(16) ?: return null
            val g = hex.substring(2, 4).toIntOrNull(16) ?: return null
            val b = hex.substring(4, 6).toIntOrNull(16) ?: return null
            return Triple(r, g, b)
        }
    }
}

class AreaExpansionObservation(val remaining: Float, val radius: Float, hitUnitIds: Set<String>) {
    val hitUnitIds: Set<String> = Collections.unmodifiableSet(LinkedHashSet(hitUnitIds))
}

data class MissileObservation(val speed: Float, val reachedApex: Boolean, val rawAz: Float)

data class BallisticObservation(val speed: Float, val reachedApex: Boolean, val rawAz: Float)

data class GroundProjectileObservation(val targetPosition: Position, val targetHeight: Float, val verticalSpeed: Float,
    val distanceSquared: Float? = null)

data class PointDefenseObservation(val energy: Float, val exhausted: Boolean)

/** One public appearance class. Identical newly visible objects have one token and multiplicity. */
data class VisibleProjectile(val token: String, val multiplicity: Int, val position: Position, val heading: Double,
    val height: Double = 0.0, val parentToken: String? = null, val areaRadius: Float? = null,
    val appearance: ProjectileAppearance = ProjectileAppearance.STANDARD, val lightning: LightningSegment? = null,
    val beam: BeamSegment? = null)

data class ProjectileEventObservation(val kind: String, val projectile: ProjectileObservation, val damage: Double? = null,
    val interceptorUnitId: String? = null)

data class VisibleProjectileEvent(val token: String, val kind: String, val occurrences: Int,
    val position: Position, val heading: Double, val height: Double, val sourceUnitId: String?,
    val targetUnitId: String?, val damage: Double?, val parentToken: String? = null,
    val interceptorUnitId: String? = null, val areaRadius: Float? = null,
    val sourceWeaponName: String? = null, val appearance: ProjectileAppearance = ProjectileAppearance.STANDARD,
    val lightning: LightningSegment? = null, val beam: BeamSegment? = null)

/** Trusted-host state for deterministic replay/rollback verification, absent from player observations. */
class CombatObservation private constructor(
    val frameCounter: Int,
    val nextObjectId: Long,
    eagerWeapons: List<UnitWeaponObservation>?,
    private val lazyWeapons: (() -> List<UnitWeaponObservation>)?,
) {
    constructor(frameCounter: Int, nextObjectId: Long, weapons: List<UnitWeaponObservation>) : this(
        frameCounter = frameCounter,
        nextObjectId = nextObjectId,
        eagerWeapons = immutable(weapons),
        lazyWeapons = null,
    )

    internal constructor(
        frameCounter: Int,
        nextObjectId: Long,
        lazyWeapons: () -> List<UnitWeaponObservation>,
    ) : this(
        frameCounter = frameCounter,
        nextObjectId = nextObjectId,
        eagerWeapons = null,
        lazyWeapons = lazyWeapons,
    )

    private var resolvedWeapons: List<UnitWeaponObservation>? = eagerWeapons

    val objectIdsExhausted: Boolean get() = nextObjectId == Long.MAX_VALUE
    val weapons: List<UnitWeaponObservation>
        get() = resolvedWeapons ?: checkNotNull(lazyWeapons).invoke().also { resolvedWeapons = it }

    override fun equals(other: Any?): Boolean = other is CombatObservation && frameCounter == other.frameCounter &&
        nextObjectId == other.nextObjectId && weapons == other.weapons
    override fun hashCode(): Int = 31 * (31 * frameCounter + nextObjectId.hashCode()) + weapons.hashCode()
}

data class UnitWeaponObservation(val unitId: String, val objectId: Long, val randomCounter: Int,
    val offset: Position, val targetUnitId: String?, val angularVelocity: Double,
    val pivot: Position? = null, val muzzle: Position? = null, val cooldown: Double = 0.0,
    val oddShot: Boolean = false, val idle: WeaponIdleObservation? = null,
    val weaponName: String? = null, val warmup: Double = 0.0, val turretHeading: Double? = null)

data class WeaponIdleObservation(val baseHeading: Double, val timer: Float, val offset: Double,
    val direction: Int, val reached: Boolean, val hold: Float)

data class Event(val kind: String, val unitId: String? = null)

/** Trusted-host birth state; never part of the player projection. */
data class ProducedUnitObservation(val unitId: String, val objectId: Long, val updateKey: String,
    val producerId: String, val birthRemaining: Float)

class ProductionObservation private constructor(
    val lastBirthSerial: Long,
    eagerUnits: List<ProducedUnitObservation>?,
    private val lazyUnits: (() -> List<ProducedUnitObservation>)?,
) {
    constructor(lastBirthSerial: Long, units: List<ProducedUnitObservation>) : this(
        lastBirthSerial = lastBirthSerial,
        eagerUnits = immutable(units),
        lazyUnits = null,
    )

    internal constructor(
        lastBirthSerial: Long,
        lazyUnits: () -> List<ProducedUnitObservation>,
    ) : this(
        lastBirthSerial = lastBirthSerial,
        eagerUnits = null,
        lazyUnits = lazyUnits,
    )

    private var resolvedUnits: List<ProducedUnitObservation>? = eagerUnits

    val units: List<ProducedUnitObservation>
        get() = resolvedUnits ?: checkNotNull(lazyUnits).invoke().also { resolvedUnits = it }
}

data class ConstructedBuildingObservation(val unitId: String, val objectId: Long, val updateKey: String, val progress: Float)

/** Trusted host income phase; never included in player observations. */
data class IncomeStateObservation(val unitId: String, val elapsed: Float)
data class ConstructionWorkerObservation(val unitId: String, val elapsed: Float, val retryTime: Int,
    val preparation: Float, val working: Boolean, val previousTargetActive: Boolean,
    val singleNodePathCount: Byte = 0, val logicalRequestX: Float? = null, val logicalRequestY: Float? = null,
    val movementRequested: Boolean = false, val pendingPathNodeCounts: List<Int> = emptyList(),
    val consumedPathNodeCounts: List<Int> = emptyList(), val qBeforeDispatch: Byte = 0)
/** Trusted host diagnostics, excluded from player observations. */
class ConstructionObservation private constructor(
    val clock: Int,
    eagerBuildings: List<ConstructedBuildingObservation>?,
    eagerWorkers: List<ConstructionWorkerObservation>?,
    eagerNonces: Map<String, Set<String>>?,
    private val lazyDelegate: (() -> ConstructionObservation)?,
) {
    constructor(
        clock: Int,
        buildings: List<ConstructedBuildingObservation>,
        workers: List<ConstructionWorkerObservation>,
        nonces: Map<String, Set<String>>,
    ) : this(
        clock = clock,
        eagerBuildings = immutable(buildings),
        eagerWorkers = immutable(workers),
        eagerNonces = Collections.unmodifiableMap(nonces.mapValues { Collections.unmodifiableSet(LinkedHashSet(it.value)) }),
        lazyDelegate = null,
    )

    internal constructor(
        clock: Int,
        lazyDelegate: () -> ConstructionObservation,
    ) : this(
        clock = clock,
        eagerBuildings = null,
        eagerWorkers = null,
        eagerNonces = null,
        lazyDelegate = lazyDelegate,
    )

    private var resolvedBuildings: List<ConstructedBuildingObservation>? = eagerBuildings
    private var resolvedWorkers: List<ConstructionWorkerObservation>? = eagerWorkers
    private var resolvedNonces: Map<String, Set<String>>? = eagerNonces

    private fun resolveDelegate(): ConstructionObservation = checkNotNull(lazyDelegate).invoke().also {
        resolvedBuildings = it.buildings
        resolvedWorkers = it.workers
        resolvedNonces = it.nonces
    }

    val buildings: List<ConstructedBuildingObservation>
        get() = resolvedBuildings ?: resolveDelegate().buildings
    val workers: List<ConstructionWorkerObservation>
        get() = resolvedWorkers ?: resolveDelegate().workers
    val nonces: Map<String, Set<String>>
        get() = resolvedNonces ?: resolveDelegate().nonces
}

internal class LazyObservationPayload(
    units: List<UnitObservation>,
    projectiles: List<ProjectileObservation>,
    val combat: CombatObservation?,
    val economy: EconomyObservation?,
    val production: ProductionObservation?,
    val upgrades: UpgradeObservation?,
    val construction: ConstructionObservation?,
    incomeStates: List<IncomeStateObservation>,
    reclaimedUnitIds: List<String>?,
) {
    val units: List<UnitObservation> = immutable(units)
    val projectiles: List<ProjectileObservation> = immutable(projectiles)
    val incomeStates: List<IncomeStateObservation> = immutable(incomeStates)
    val reclaimedUnitIds: List<String>? = reclaimedUnitIds?.let { immutable(it) }
}

class Observation private constructor(
    val sampleId: String,
    val worldId: String,
    val scenarioId: String,
    val stepIndex: Long,
    val simulationTime: Double,
    events: List<Event>,
    actionResults: List<ActionResult>,
    projectileEvents: List<ProjectileEventObservation>,
    soundTriggers: List<SoundTriggerObservation>,
    val combat: CombatObservation?,
    val economy: EconomyObservation?,
    val production: ProductionObservation?,
    val upgrades: UpgradeObservation?,
    val construction: ConstructionObservation?,
    eagerPayload: LazyObservationPayload?,
    lazySupplier: (() -> LazyObservationPayload)?,
    internal val timedSoundTriggers: List<Pair<Long, SoundTriggerObservation>>? = null,
    val matchOutcome: MatchOutcomeObservation? = null,
    cohortMissionEvents: List<CohortMissionEvent> = emptyList(),
) {
    constructor(
        sampleId: String,
        worldId: String,
        scenarioId: String,
        stepIndex: Long,
        simulationTime: Double,
        units: List<UnitObservation>,
        events: List<Event>,
        actionResults: List<ActionResult>,
        projectiles: List<ProjectileObservation> = emptyList(),
        combat: CombatObservation? = null,
        projectileEvents: List<ProjectileEventObservation> = emptyList(),
        economy: EconomyObservation? = null,
        production: ProductionObservation? = null,
        upgrades: UpgradeObservation? = null,
        construction: ConstructionObservation? = null,
        incomeStates: List<IncomeStateObservation> = emptyList(),
        reclaimedUnitIds: List<String>? = null,
        soundTriggers: List<SoundTriggerObservation> = emptyList(),
        matchOutcome: MatchOutcomeObservation? = null,
        cohortMissionEvents: List<CohortMissionEvent> = emptyList(),
    ) : this(
        sampleId = sampleId,
        worldId = worldId,
        scenarioId = scenarioId,
        stepIndex = stepIndex,
        simulationTime = simulationTime,
        events = events,
        actionResults = actionResults,
        projectileEvents = projectileEvents,
        soundTriggers = soundTriggers,
        combat = combat,
        economy = economy,
        production = production,
        upgrades = upgrades,
        construction = construction,
        eagerPayload = LazyObservationPayload(
            units = units,
            projectiles = projectiles,
            combat = combat,
            economy = economy,
            production = production,
            upgrades = upgrades,
            construction = construction,
            incomeStates = incomeStates,
            reclaimedUnitIds = reclaimedUnitIds,
        ),
        lazySupplier = null,
        matchOutcome = matchOutcome,
        cohortMissionEvents = cohortMissionEvents,
    )

    internal constructor(
        sampleId: String,
        worldId: String,
        scenarioId: String,
        stepIndex: Long,
        simulationTime: Double,
        events: List<Event>,
        actionResults: List<ActionResult>,
        projectileEvents: List<ProjectileEventObservation>,
        soundTriggers: List<SoundTriggerObservation>,
        combat: CombatObservation? = null,
        economy: EconomyObservation? = null,
        production: ProductionObservation? = null,
        upgrades: UpgradeObservation? = null,
        construction: ConstructionObservation? = null,
        timedSoundTriggers: List<Pair<Long, SoundTriggerObservation>>? = null,
        matchOutcome: MatchOutcomeObservation? = null,
        cohortMissionEvents: List<CohortMissionEvent> = emptyList(),
        payloadSupplier: () -> LazyObservationPayload,
    ) : this(
        sampleId = sampleId,
        worldId = worldId,
        scenarioId = scenarioId,
        stepIndex = stepIndex,
        simulationTime = simulationTime,
        events = events,
        actionResults = actionResults,
        projectileEvents = projectileEvents,
        soundTriggers = soundTriggers,
        combat = combat,
        economy = economy,
        production = production,
        upgrades = upgrades,
        construction = construction,
        eagerPayload = null,
        lazySupplier = payloadSupplier,
        timedSoundTriggers = timedSoundTriggers,
        matchOutcome = matchOutcome,
        cohortMissionEvents = cohortMissionEvents,
    )

    @Volatile
    private var materializedPayload: LazyObservationPayload? = eagerPayload
    private var payloadSupplier: (() -> LazyObservationPayload)? = lazySupplier

    internal val isMaterialized: Boolean
        get() = materializedPayload != null

    internal fun withStagePayload(payload: LazyObservationPayload) = Observation(
        sampleId, worldId, scenarioId, stepIndex, simulationTime, events, actionResults,
        projectileEvents, soundTriggers, payload.combat, payload.economy, payload.production,
        payload.upgrades, payload.construction, payload, null, timedSoundTriggers, matchOutcome, cohortMissionEvents,
    )

    internal fun ensureMaterialized(): LazyObservationPayload {
        materializedPayload?.let { return it }
        synchronized(this) {
            materializedPayload?.let { return it }
            val built = checkNotNull(payloadSupplier).invoke()
            materializedPayload = built
            payloadSupplier = null
            return built
        }
    }

    /** Trusted host only; player audio receives authorized parameters, not this list. */
    val soundTriggers: List<SoundTriggerObservation> = immutable(soundTriggers)
    val events: List<Event> = immutable(events)
    val actionResults: List<ActionResult> = immutable(actionResults)
    val projectileEvents: List<ProjectileEventObservation> = immutable(projectileEvents)
    val cohortMissionEvents: List<CohortMissionEvent> =
        if (cohortMissionEvents.isEmpty()) emptyList() else immutable(cohortMissionEvents)

    val units: List<UnitObservation> get() = ensureMaterialized().units
    val projectiles: List<ProjectileObservation> get() = ensureMaterialized().projectiles
    val incomeStates: List<IncomeStateObservation> get() = ensureMaterialized().incomeStates
    val reclaimedUnitIds: List<String>? get() = ensureMaterialized().reclaimedUnitIds
}
