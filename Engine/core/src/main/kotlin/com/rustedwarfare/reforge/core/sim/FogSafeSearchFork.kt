package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.PlayerTerrainKnowledge
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.navigation.ChunkedFlowFieldAdapter
import com.rustedwarfare.reforge.core.navigation.DriverPassageSurvey
import com.rustedwarfare.reforge.core.navigation.LandingOccupancy
import com.rustedwarfare.reforge.core.navigation.MovePlanning
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.navigation.UnitNavigationState
import com.rustedwarfare.reforge.core.navigation.WorldSpatialIndex
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.hypot

/**
 * Hypothesized unit or building specification that an imperfect-information search algorithm
 * (e.g., IS-MCTS / determinized RHEA) may legally inject into fogged regions via
 * [SimulationContext.forkForForwardSearch] (`ADR-024 §2.4` / `ENG-P027-008`).
 */
data class SearchForkDeterminizationUnit(
    val unitId: String,
    val ownerPlayerId: String,
    val typeId: String,
    val position: Position,
    val heading: Double = 0.0,
    val height: Double = 0.0,
    val health: Double? = null,
    val initialSubmarineSurfaced: Boolean? = null,
)

/**
 * Scoped determinization hook passed to [SimulationContext.forkForForwardSearch] allowing
 * forward-search algorithms to sample hypothesized hidden enemy units/buildings and credits
 * strictly from public rules + [perspectivePlayerId]'s authorized vision/knowledge.
 */
class SearchForkDeterminizationBuilder internal constructor(
    val perspectivePlayerId: String,
    val searchSeed: Int,
    val map: MapDefinition,
    players: List<Player>,
    unitDefinitions: Map<String, UnitDefinition>,
    private val visionSnapshot: VisionSnapshot?,
    private val knowledgeSnapshot: KnowledgeSnapshot?,
    private val authorizedOwners: Set<String>,
) {
    val players: List<Player> = Collections.unmodifiableList(ArrayList(players))
    val unitDefinitions: Map<String, UnitDefinition> = Collections.unmodifiableMap(LinkedHashMap(unitDefinitions))

    internal val hypothesizedUnits: MutableList<SearchForkDeterminizationUnit> = mutableListOf()
    internal val hypothesizedBalances: LinkedHashMap<String, Long> = linkedMapOf()

    /** True when tile ([column], [row]) is inside [perspectivePlayerId]'s current live vision. */
    fun isCellCurrentlyVisible(column: Int, row: Int): Boolean {
        if (column !in 0 until map.widthTiles || row !in 0 until map.heightTiles) return false
        val view = visionSnapshot ?: return true
        return view.contains(column, row)
    }

    /** True when tile ([column], [row]) has ever been explored in [perspectivePlayerId]'s terrain memory. */
    fun isCellExplored(column: Int, row: Int): Boolean {
        if (column !in 0 until map.widthTiles || row !in 0 until map.heightTiles) return false
        val ks = knowledgeSnapshot ?: return true
        val cell = ks.cell(column, row)
        return cell.visible || cell.lastKnownBlocked != null
    }

    /**
     * Injects a hypothesized unit or building into the search clone.
     * The unit ID must be non-blank, must not start with `"~"` (reserved for internal birth keys),
     * must belong to a declared player with a valid registered non-modular [UnitDefinition],
     * and must carry a finite positive health within `maximumHealth` (when applicable).
     */
    fun addHypothesizedUnit(unit: SearchForkDeterminizationUnit) {
        require(unit.unitId.isNotBlank() && !unit.unitId.startsWith("~")) {
            "Hypothesized unitId '${unit.unitId}' must be non-blank and not start with '~'"
        }
        require(players.any { it.playerId == unit.ownerPlayerId }) {
            "Unknown player '${unit.ownerPlayerId}' in hypothesized unit '${unit.unitId}'"
        }
        val def = unitDefinitions[unit.typeId]
            ?: throw IllegalArgumentException("Unknown unit typeId '${unit.typeId}' in hypothesized unit '${unit.unitId}'")
        require(def.attachmentModule == null && def.attachmentLayout == null) {
            "Hypothesized unit '${unit.unitId}' cannot directly inject modular attachment chassis/slot '${unit.typeId}'"
        }
        require(unit.position.x.isFinite() && unit.position.y.isFinite() && unit.heading.isFinite() && unit.height.isFinite()) {
            "Hypothesized unit '${unit.unitId}' coordinates/heading/height must be finite"
        }
        val maxHp = def.maximumHealth
        val reqHp = unit.health
        if (maxHp == null) {
            require(reqHp == null) {
                "Hypothesized unit '${unit.unitId}' of healthless type '${unit.typeId}' must have null health"
            }
        } else if (reqHp != null) {
            require(reqHp.isFinite() && reqHp > 0.0 && reqHp <= maxHp) {
                "Hypothesized unit '${unit.unitId}' health=$reqHp must be finite and in (0, $maxHp]"
            }
        }
        hypothesizedUnits += unit
    }

    /**
     * Sets a hypothesized credit balance for a non-authorized (enemy/unshared) player in the
     * search clone. Authorized (own/allied) players retain their true balance.
     */
    fun setHypothesizedPlayerBalance(playerId: String, credits: Long) {
        require(players.any { it.playerId == playerId }) { "Unknown player '$playerId'" }
        require(playerId !in authorizedOwners) {
            "Cannot override authorized player '$playerId' balance via determinizationHook"
        }
        require(credits >= 0L) { "Hypothesized credits must be nonnegative" }
        hypothesizedBalances[playerId] = credits
    }
}

/**
 * Physical fog-of-war scrubbing and canonical re-indexing engine implementing
 * [SimulationContext.forkForForwardSearch] (`ADR-024 §2.4` / `ENG-P027-008`).
 *
 * Security invariants:
 * 1. Zero hidden-enemy side channels: unseen enemy units, unrevealed submerged enemy submarines,
 *    unseen enemy buildings, hidden enemy credits/production queues/blueprints/wrecks/stats,
 *    hidden projectiles, hidden enemy exploration memory, and all private visible-enemy runtime
 *    internals (orders, routes, production origin, ordnance ammo/queues, custom action queues,
 *    attachment orders/blinks, submersible intents, weapon cooldowns, builder scalars) are
 *    physically scrubbed before the search clone is constructed.
 * 2. Zero counter side channels: surviving entities, blueprints, and wreck logs are canonically
 *    sorted and re-assigned sequential IDs purely from visible/authorized state.
 * 3. Independent search PRNG: `combatContract.worldSeed` is replaced by `searchSeed` and implicit
 *    host-PRNG combat state (`offset`/`randomCounter`/`idle*`) is reset on every surviving unit.
 * 4. Zero parent-world pollution: every mutable container, spatial index, flow-field adapter,
 *    building terrain, knowledge store, and unit is freshly allocated on an independent
 *    [SimulationContext] with a fresh [WorldHandle].
 */
internal object FogSafeSearchFork {
    private const val PRODUCED_PREFIX = "~produced/"

    fun fork(
        parent: SimulationContext,
        perspectivePlayerId: String,
        searchSeed: Int,
        determinizationHook: ((SearchForkDeterminizationBuilder) -> Unit)? = null,
    ): SimulationContext {
        check(!parent.isClosed) { "Cannot fork a closed SimulationContext" }
        val parentScenario = checkNotNull(parent.currentScenario) { "No active scenario" }
        val parentState = parent.currentStepState
        val perspectivePlayer = parentScenario.players.firstOrNull { it.playerId == perspectivePlayerId }
            ?: throw IllegalArgumentException("Unknown perspective player '$perspectivePlayerId'")

        val authorizedOwners = resolveAuthorizedOwners(parent, parentScenario, perspectivePlayer)
        val vision = parent.matchRules.visionFor(perspectivePlayerId)
        val parentWorld = parent.world
        val perspectiveKnowledgeSnapshot = parentState.knowledgeStores
            ?.get(perspectivePlayerId)
            ?.snapshot(parentWorld)

        val builder = SearchForkDeterminizationBuilder(
            perspectivePlayerId = perspectivePlayerId,
            searchSeed = searchSeed,
            map = parentScenario.map,
            players = parentScenario.players,
            unitDefinitions = parentScenario.unitDefinitions,
            visionSnapshot = vision,
            knowledgeSnapshot = perspectiveKnowledgeSnapshot,
            authorizedOwners = authorizedOwners,
        )
        determinizationHook?.invoke(builder)

        val rawRetained = selectVisibleAndAuthorizedUnits(
            parent = parent,
            parentScenario = parentScenario,
            parentState = parentState,
            perspectivePlayerId = perspectivePlayerId,
            authorizedOwners = authorizedOwners,
        )
        val occupiedBuildingCells = collectRetainedBuildingCells(parentScenario.map, rawRetained)
        val hypothesized = buildHypothesizedUnits(
            parentScenario = parentScenario,
            existingIds = rawRetained.mapTo(HashSet()) { it.unitId },
            occupiedBuildingCells = occupiedBuildingCells,
            specs = builder.hypothesizedUnits,
        )

        val forkEpoch = 1L
        val allCandidates = ArrayList<MutableUnit>(rawRetained.size + hypothesized.size)
        for (i in 0 until rawRetained.size) {
            allCandidates.add(rawRetained[i].forkCopy(forkEpoch))
        }
        allCandidates.addAll(hypothesized)

        val (forkBlueprintPool, blueprintIdRemap) = parentState.blueprintPool.retainOwnersCanonical(authorizedOwners)
        val forkDestroyedLog = parentState.destroyedBuildingLog.retainOwnersCanonical(authorizedOwners)

        val survivingIds = HashSet<String>((allCandidates.size * 4) / 3 + 2)
        for (i in 0 until allCandidates.size) {
            survivingIds.add(allCandidates[i].unitId)
        }
        for (i in 0 until allCandidates.size) {
            sanitizeUnitForFork(
                unit = allCandidates[i],
                authorizedOwners = authorizedOwners,
                survivingIds = survivingIds,
                blueprintIdRemap = blueprintIdRemap,
                usedBuildingNoncesByOwner = parentState.buildingWork.nonces,
            )
        }

        val canonicalUnitsResult = canonicalizeUnits(
            units = allCandidates,
            hasCombatContract = parentScenario.combatContract != null,
        )
        val canonicalUnits = canonicalUnitsResult.units
        val attachedIds = LinkedHashSet<String>()
        var hasVisMeta = false
        for (unit in canonicalUnits.values) {
            if (unit.attachment != null) attachedIds.add(unit.unitId)
            if (unit.reclaimed || unit.nativeTransportPlacement) hasVisMeta = true
        }

        val projectileResult = scrubAndCanonicalizeProjectiles(
            parent = parent,
            parentState = parentState,
            perspectivePlayerId = perspectivePlayerId,
            authorizedOwners = authorizedOwners,
            survivingUnitIds = survivingIds,
            startingObjectId = canonicalUnitsResult.nextObjectId,
        )
        val finalNextObjectId = projectileResult.nextObjectId

        val scrubbedScenario = buildScrubbedScenario(
            parentScenario = parentScenario,
            canonicalUnits = canonicalUnits,
            searchSeed = searchSeed,
            nextObjectId = finalNextObjectId,
        )

        val forkWorldHandle = WorldHandle("${scrubbedScenario.scenarioId}:search:$searchSeed")
        val forkSpatialIndex = buildFreshSpatialIndex(
            units = canonicalUnits.values,
            players = scrubbedScenario.players,
            strictHardHull = parent.kinematicsConfig.envelopeMode == EnvelopeMode.STRICT_HARD_HULL,
        )
        val forkBuildingTerrain = if (parentState.buildingTerrain != null ||
            canonicalUnits.values.any { it.alive && it.definition.building != null }
        ) {
            BuildingTerrain.fromLive(scrubbedScenario.map, canonicalUnits.values, old = null)
        } else {
            null
        }
        val forkMissileTargets = if (parentState.missileTargets != null) {
            MissileTargetIndex.initial(scrubbedScenario.map, canonicalUnits.values)
        } else {
            null
        }

        val forkLedger = parentState.productionLedger?.scrubForPerspective(
            authorizedOwners = authorizedOwners,
            survivingUnits = canonicalUnits,
            defaultBalances = scrubbedScenario.economyContract?.initialBalances.orEmpty(),
            hypothesizedBalances = builder.hypothesizedBalances,
            factorySpecBuilder = { u -> buildFactorySpecIfNeeded(u, scrubbedScenario) },
        )
        val forkUpgrades = parentState.ordinaryUpgrades?.let { OrdinaryUpgrades.prepare(scrubbedScenario) }
        val forkWreckSteps = LinkedHashMap<String, Long>()
        for ((wid, stepVal) in parentState.wreckDeathSteps) {
            val u = canonicalUnits[wid]
            if (u != null && u.ownerPlayerId in authorizedOwners) {
                forkWreckSteps[wid] = stepVal
            }
        }
        val forkBuildingWork = parentState.buildingWork.scrubForPerspective(authorizedOwners)
        val forkTempVision = parentState.temporaryVision.filter { it.owner in authorizedOwners }
        val forkMatchRuntime = parentState.matchRuntime?.let { scrubMatchRuntime(it, authorizedOwners) }

        val forkKnowledgeRules = parent.knowledgeRules
        val forkKnowledgeStores = buildScrubbedKnowledgeStores(
            parentStores = parentState.knowledgeStores,
            rules = forkKnowledgeRules,
            scenario = scrubbedScenario,
            forkWorld = forkWorldHandle,
            authorizedOwners = authorizedOwners,
        )
        val forkBuildingKnowledge = buildScrubbedBuildingKnowledge(
            parentBuildingKnowledge = parentState.buildingKnowledge,
            scenario = scrubbedScenario,
            authorizedOwners = authorizedOwners,
        )

        val canonicalCombatFrame = if (scrubbedScenario.combatContract != null) {
            parentState.stepIndex.toInt()
        } else {
            -1
        }
        val forkedState = StepState(
            units = canonicalUnits,
            projectiles = projectileResult.projectiles,
            temporaryVision = forkTempVision,
            combatFrame = canonicalCombatFrame,
            // Pure deterministic time accumulator (identical to buildingWork.clock, zero enemy dependence);
            // preserving it keeps authorized units' customActionState.cooldownEnds accurate.
            actionClock = parentState.actionClock,
            nextObjectId = finalNextObjectId,
            lastBirthSerial = canonicalUnitsResult.lastBirthSerial,
            buildingWork = forkBuildingWork,
            productionLedger = forkLedger,
            ordinaryUpgrades = forkUpgrades,
            missileTargets = forkMissileTargets,
            spatialIndex = forkSpatialIndex,
            buildingTerrain = forkBuildingTerrain,
            buildingKnowledge = forkBuildingKnowledge,
            pendingBuildingDiscoveries = emptyMap(),
            stepIndex = parentState.stepIndex,
            simulationTime = parentState.simulationTime,
            hasAdvanced = parentState.hasAdvanced,
            revision = 0L,
            pendingEvents = mutableListOf(),
            pendingProjectileEvents = mutableListOf(),
            pendingSoundTriggers = mutableListOf(),
            pendingActionResults = mutableListOf(),
            deferredWindowEvents = mutableListOf(),
            deferredWindowProjectileEvents = mutableListOf(),
            deferredWindowActionResults = mutableListOf(),
            deferredWindowSoundTriggers = mutableListOf(),
            latestObservation = null,
            committedObservation = null,
            unmaterializedObservations = mutableListOf(),
            scheduledActions = mutableListOf(),
            movePlanning = MovePlanning(),
            flowFields = ChunkedFlowFieldAdapter(),
            pendingFlowStart = linkedSetOf(),
            gateWorkDeferred = false,
            driverPassages = DriverPassageSurvey(),
            passageTracker = HashMap(),
            landingOccupancy = LandingOccupancy(),
            landingsShortOfBudget = false,
            separationInterventions = 0L,
            lp2dCount = 0L,
            lp3dFallbackCount = 0L,
            landingSites = mutableMapOf(),
            factoryStagingGroups = HashMap(),
            factoryRallyGroups = HashMap(),
            actionResultOwners = IdentityHashMap(),
            playerActionRevisions = mutableMapOf(),
            terrainSpace = AuthorizedTerrainSpace(),
            attachedUnitIds = attachedIds,
            knowledgeStores = forkKnowledgeStores,
            automaticVisionSnapshots = null,
            automaticVisionState = null,
            pathDiagnostics = null,
            planningWorkDiagnostics = null,
            motionDiagnostics = null,
            routeContinuationDiagnostics = null,
            pendingKnowledgeDiscoveries = mutableMapOf(),
            matchRuntime = forkMatchRuntime,
            scheduledActionGroups = IdentityHashMap(),
            queuedTaskGroups = HashMap(),
            activeBeamsBySource = projectileResult.activeBeams,
            interceptableDirty = true,
            interceptableIndex = null,
            inFlightNuclearCount = projectileResult.inFlightNuclearCount,
            forkEpoch = forkEpoch,
            hasVisibilityMetadataUnits = hasVisMeta,
            blueprintPool = forkBlueprintPool,
            destroyedBuildingLog = forkDestroyedLog,
            lastScheduledBlueprintRevision = -1L,
            wreckDeathSteps = forkWreckSteps,
        )

        val singleThreadConfig = parent.kinematicsConfig.copy(avoidanceThreads = 1)
        val forkContext = SimulationContext(
            movePlanningBudgetPerStep = parent.movePlanningBudgetPerStep,
            routePreparationBudget = parent.routePreparationBudget,
            pathPolicy = parent.pathPolicy,
            steeringFaultHook = parent.steeringFaultHook,
            initialKinematicsConfig = singleThreadConfig,
        )
        forkContext.installForkedSearchState(
            forkedScenario = scrubbedScenario,
            forkedWorldHandle = forkWorldHandle,
            forkedState = forkedState,
            forkedKnowledgeRules = forkKnowledgeRules,
            inheritedTrafficSeparation = parent.trafficSeparationEnabled,
            inheritedLocalAvoidancePolicy = parent.localAvoidancePolicy,
            inheritedFlowCostModulator = parent.flowCostModulator,
        )
        return forkContext
    }

    private fun resolveAuthorizedOwners(
        parent: SimulationContext,
        scenario: Scenario,
        perspectivePlayer: Player,
    ): Set<String> {
        val shareAllies = parent.knowledgeRules?.shareAlliedVision ?: true
        val selfTeam = perspectivePlayer.teamId?.takeIf { it.isNotBlank() && !it.equals("neutral", ignoreCase = true) }
        val result = LinkedHashSet<String>(4)
        result.add(perspectivePlayer.playerId)
        if (shareAllies && selfTeam != null) {
            for (player in scenario.players) {
                if (player.teamId == selfTeam) {
                    result.add(player.playerId)
                }
            }
        }
        return result
    }

    private fun selectVisibleAndAuthorizedUnits(
        parent: SimulationContext,
        parentScenario: Scenario,
        parentState: StepState,
        perspectivePlayerId: String,
        authorizedOwners: Set<String>,
    ): List<MutableUnit> {
        val allUnits = parentState.units
        val antiSubDetectors = collectAntiSubDetectors(allUnits.values, authorizedOwners, parentScenario.map)
        val directlyRetained = LinkedHashMap<String, MutableUnit>()

        for (unit in allUnits.values) {
            if (unit.ownerPlayerId in authorizedOwners) {
                directlyRetained[unit.unitId] = unit
                continue
            }
            if (!unit.alive || unit.carriedBy != null || unit.attachment != null) continue
            if (!parent.matchRules.isVisibleTo(perspectivePlayerId, unit.position, unit.nativeTransportPlacement)) {
                continue
            }
            if (CombatTargetQuery.isUnderwater(unit) && !isUnderwaterDetected(unit, antiSubDetectors)) {
                continue
            }
            directlyRetained[unit.unitId] = unit
        }

        for (unit in allUnits.values) {
            if (unit.ownerPlayerId in authorizedOwners || unit.attachment == null) continue
            if (!unit.alive) continue
            val hostId = unit.attachment?.parentId ?: continue
            if (hostId in directlyRetained) {
                directlyRetained[unit.unitId] = unit
            }
        }
        return ArrayList(directlyRetained.values)
    }

    private fun collectRetainedBuildingCells(
        map: MapDefinition,
        retainedUnits: List<MutableUnit>,
    ): MutableSet<Pair<Int, Int>> {
        val cells = LinkedHashSet<Pair<Int, Int>>()
        for (u in retainedUnits) {
            if (!u.alive) continue
            val bld = u.definition.building ?: continue
            cells.addAll(BuildingTerrain.footprint(map, u.position, bld.footprint, bld.anchor))
        }
        return cells
    }

    private data class AntiSubDetector(val x: Double, val y: Double, val range: Double)

    private fun collectAntiSubDetectors(
        units: Collection<MutableUnit>,
        authorizedOwners: Set<String>,
        map: MapDefinition,
    ): List<AntiSubDetector> {
        val tileSize = maxOf(map.tileWidth, map.tileHeight).toDouble()
        val detectors = ArrayList<AntiSubDetector>()
        for (u in units) {
            if (!u.alive || u.carriedBy != null || u.ownerPlayerId !in authorizedOwners) continue
            val canDetect = UnitLocomotion.isUnderwater(u) ||
                u.definition.canAttackUnderwaterUnits ||
                u.definition.combat?.namedWeapons?.ordered?.any { it.canShoot && it.canAttackUnderwaterUnits } == true
            if (!canDetect) continue
            val sightRange = u.definition.fogOfWarSightRange.toDouble() * tileSize
            val attackRange = u.definition.combat?.attackRange ?: 0.0
            val range = maxOf(sightRange, attackRange)
            if (range > 0.0) {
                detectors.add(AntiSubDetector(u.position.x, u.position.y, range))
            }
        }
        return detectors
    }

    private fun isUnderwaterDetected(target: MutableUnit, detectors: List<AntiSubDetector>): Boolean {
        for (i in 0 until detectors.size) {
            val d = detectors[i]
            if (hypot(target.position.x - d.x, target.position.y - d.y) <= d.range) {
                return true
            }
        }
        return false
    }

    private fun buildHypothesizedUnits(
        parentScenario: Scenario,
        existingIds: Set<String>,
        occupiedBuildingCells: MutableSet<Pair<Int, Int>>,
        specs: List<SearchForkDeterminizationUnit>,
    ): List<MutableUnit> {
        if (specs.isEmpty()) return emptyList()
        val seen = HashSet<String>(existingIds)
        val map = parentScenario.map
        val out = ArrayList<MutableUnit>(specs.size)

        // Validate and register buildings first so mobile unit overlap checks include newly hypothesized buildings.
        val sortedSpecs = specs.sortedBy { if (parentScenario.unitDefinitions.getValue(it.typeId).building != null) 0 else 1 }
        for (spec in sortedSpecs) {
            require(seen.add(spec.unitId)) {
                "Duplicate unitId '${spec.unitId}' in determinizationHook"
            }
            val def = parentScenario.unitDefinitions.getValue(spec.typeId)
            val resolvedHeading = ScreenPlane.normalize(spec.heading)
            require(MapBounds.containsHull(map, spec.position, resolvedHeading, def.movementCollision)) {
                "Hypothesized unit '${spec.unitId}' movement hull must remain within the map"
            }
            if (def.building != null) {
                val fpCells = try {
                    BuildingTerrain.placementCells(map, def, spec.position, occupiedBuildingCells)
                } catch (e: BuildingInitializationException) {
                    throw IllegalArgumentException(
                        "Invalid hypothesized building '${spec.unitId}' (${spec.typeId}): ${e.error.message}",
                        e,
                    )
                }
                occupiedBuildingCells.addAll(fpCells)
            } else if (def.movement.type != MovementType.AIR) {
                val cell = MapBounds.cell(spec.position.x, map.tileWidth, map.widthTiles) to
                    MapBounds.cell(spec.position.y, map.tileHeight, map.heightTiles)
                require(cell !in occupiedBuildingCells) {
                    "Hypothesized mobile unit '${spec.unitId}' center overlaps a live building cell $cell"
                }
            }

            val resolvedHeight = resolveSpawnHeight(def, spec)
            val resolvedHealth = spec.health ?: def.maximumHealth
            val ownerTeam = parentScenario.players.firstOrNull { it.playerId == spec.ownerPlayerId }?.teamId
            val unit = MutableUnit(
                unitId = spec.unitId,
                ownerPlayerId = spec.ownerPlayerId,
                typeId = spec.typeId,
                definition = def,
                position = spec.position,
                heading = resolvedHeading,
                health = resolvedHealth,
                height = resolvedHeight,
                objectId = null,
                updateKey = spec.unitId,
                ownerTeamId = ownerTeam,
                ownerTeamResolved = true,
            )
            unit.copyEpoch = 1L
            applySubmersibleIntent(unit, def, spec.initialSubmarineSurfaced)
            Transport.refreshTerrain(unit, map)
            unit.overLiquid = map.isLiquid(
                MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles),
                MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles),
            )
            out.add(unit)
        }
        return out
    }

    private fun resolveSpawnHeight(def: UnitDefinition, spec: SearchForkDeterminizationUnit): Double =
        when (spec.initialSubmarineSurfaced) {
            true -> def.movement.flight?.startingHeightOffset
                ?: def.effectiveSubmersible?.surfaceHeight
                ?: spec.height
            false -> when {
                def.amphibiousJet != null -> -8.0
                SubmarineMotion.effectiveProfile(def) != null ->
                    checkNotNull(SubmarineMotion.effectiveProfile(def)).submergedHeight
                else -> -8.0
            }
            null -> def.movement.flight?.startingHeightOffset ?: spec.height
        }

    private fun applySubmersibleIntent(unit: MutableUnit, def: UnitDefinition, surfaced: Boolean?) {
        if (surfaced == null) return
        if (def.amphibiousJet != null) {
            unit.amphibiousState = AmphibiousJetState(
                flyingIntent = surfaced,
                wingFold = if (surfaced) 0f else 1f,
                surfacePresentation = surfaced,
            )
        } else if (SubmarineMotion.isSubmersible(def)) {
            unit.submarineSurfaceIntent = surfaced
            unit.submarineSurfacePresentation = surfaced
        }
    }

    private fun sanitizeUnitForFork(
        unit: MutableUnit,
        authorizedOwners: Set<String>,
        survivingIds: Set<String>,
        blueprintIdRemap: Map<String, String>,
        usedBuildingNoncesByOwner: Map<String, Set<String>>,
    ) {
        // Strip scoutOrigin on all units so parent global projectile IDs can never leak into nextObjectId.
        unit.clearOriginsForFork(clearProduction = false, clearScout = true)

        // Scrub implicit host-PRNG state on all surviving units (authorized & visible enemy).
        scrubImplicitPrngCombatState(unit.combat)
        unit.namedWeaponSlots?.forEach(::scrubImplicitPrngCombatState)

        if (unit.ownerPlayerId !in authorizedOwners) {
            sanitizeVisibleEnemyUnit(unit)
            return
        }
        sanitizeAuthorizedUnit(
            unit = unit,
            survivingIds = survivingIds,
            blueprintIdRemap = blueprintIdRemap,
            usedBuildingNonces = usedBuildingNoncesByOwner[unit.ownerPlayerId].orEmpty(),
        )
    }

    private fun sanitizeVisibleEnemyUnit(unit: MutableUnit) {
        // Orders, routes, postures, and birth/factory origin
        unit.taskQueue = UnitTaskQueue()
        unit.attackCommand = null
        unit.nav = UnitNavigationState.EMPTY
        unit.sharedWeaponTargetId = null
        unit.tacticalCombatTargetId = null
        unit.lastAttackPathAttemptStep = null
        unit.clearOriginsForFork(clearProduction = true, clearScout = true)
        unit.birthRemaining = 0f
        unit.factoryExitPhasing = false
        unit.centrifugalEjecting = false
        unit.ejectSaturationStreak = 0
        unit.softRelaxationClamped = false
        unit.holdPosition = false

        // Transport cargo & exit metadata (hide enemy passenger manifests)
        unit.transportState?.let { ts ->
            unit.transportState = ts.copy(passengerIds = emptyList(), unloading = false)
        }
        unit.transportExit = null

        // Hidden nuclear ordnance, custom action queues, and point-defense charge
        if (unit.specialRuntime != null) {
            unit.ordnance = SpecialSystemsRuntime.DEFAULT_ORDNANCE
            unit.customActionState = SpecialSystemsRuntime.DEFAULT_CUSTOM_ACTION
            unit.pointDefense = unit.definition.pointDefense?.let {
                MutablePointDefense(it.initialEnergy, it.initialEnergy <= 0f)
            }
        }

        // Hidden attachment orders, interceptor ammo/queues, and blink targets/cooldowns
        if (unit.attachmentRuntime != null) {
            unit.attachmentOrder = null
            unit.blinkRequest = null
            unit.spiderBlink = null
            unit.blinkCooldownUntil = 0.0
            unit.attachmentCooldown = 0f
            unit.attachmentAutomaticCooldown = 0f
            unit.selectedAttachmentSlot = null
            unit.attachmentInterceptor = AttachmentRuntime.DEFAULT_INTERCEPTOR
        }

        // Submersible & amphibious hidden intent (align strictly with visible height/presentation)
        unit.submersibleRuntime?.let { sub ->
            val surfaced = unit.height >= UnitLocomotion.SUBMERGED_DEPTH
            unit.submarineSurfaceIntent = surfaced
            unit.submarineSurfacePresentation = surfaced
            unit.submarineVerticalSpeed = 0f
            sub.amphibiousState?.let { amp ->
                unit.amphibiousState = amp.copy(flyingIntent = amp.surfacePresentation, verticalSpeed = 0f)
            }
        }

        // Builder / factory / income hidden internal scalars (preserve only visible constructionProgress)
        if (unit.builderRuntime != null) {
            unit.constructionElapsed = 0f
            unit.constructionWorking = false
            unit.constructionRetryTime = -9999
            unit.constructionPreparation = 0f
            unit.nanoHeading = null
            unit.previousWorkTargetActive = false
            unit.repairScanElapsed = 0f
            unit.incomeElapsed = 0f
            unit.productionSide = false
            unit.factoryRally = null
            unit.autoRecruitCooldownUntilStep = -1L
            unit.autoRebalanceCooldownUntilStep = -1L
            unit.resetTouchdownYieldWait()
            unit.autoUpgradeChain = emptyList()
        }

        // Weapon cooldown/warmup/oddShot/aimReady/targetId (keep only visible turretHeading)
        scrubEnemyCombatState(unit.combat)
        unit.namedWeaponSlots?.forEach(::scrubEnemyCombatState)
    }

    private fun sanitizeAuthorizedUnit(
        unit: MutableUnit,
        survivingIds: Set<String>,
        blueprintIdRemap: Map<String, String>,
        usedBuildingNonces: Set<String>,
    ) {
        var lostActiveCombatTarget = false
        if (unit.attackCommand?.targetUnitId?.let { it !in survivingIds } == true) {
            unit.attackCommand = null
            lostActiveCombatTarget = true
        }
        if (unit.sharedWeaponTargetId != null && unit.sharedWeaponTargetId !in survivingIds) {
            unit.sharedWeaponTargetId = null
        }
        if (unit.tacticalCombatTargetId != null && unit.tacticalCombatTargetId !in survivingIds) {
            unit.tacticalCombatTargetId = null
        }
        unit.combat?.let { c ->
            if (c.targetId != null && c.targetId !in survivingIds) c.targetId = null
        }
        unit.namedWeaponSlots?.forEach { c ->
            if (c.targetId != null && c.targetId !in survivingIds) c.targetId = null
        }

        // Remap surviving blueprint references & prune dangling target references on tasks.
        val waitBp = unit.touchdownYieldWaitBlueprintId
        if (waitBp != null) {
            val mapped = blueprintIdRemap[waitBp]
            if (mapped != null) {
                unit.touchdownYieldWaitBlueprintId = mapped
            } else {
                unit.resetTouchdownYieldWait()
            }
        }
        if (unit.tasks.isNotEmpty()) {
            val headTask = unit.tasks.first()
            val headRemoved = headTask.targetUnitId != null && headTask.targetUnitId !in survivingIds
            val pruned = remapAndPruneTaskQueue(
                unitId = unit.unitId,
                queue = unit.taskQueue,
                survivingIds = survivingIds,
                blueprintIdRemap = blueprintIdRemap,
                usedBuildingNonces = usedBuildingNonces,
            )
            if (pruned !== unit.taskQueue) {
                unit.taskQueue = pruned
            }
            if (headRemoved) {
                lostActiveCombatTarget = true
            }
        }

        // Normalize navigation state: drop parent-world handles (landingMember/indexedLandingBody/passageEntry),
        // filter routeOccupantIds, remap any old blueprintId embedded in originMoveId, and reset knowledge/building revisions.
        if (lostActiveCombatTarget) {
            unit.cancelRoute(clearRequested = true)
        }
        val currentNav = unit.nav
        val filteredOccupants = if (currentNav.routeOccupantIds.isEmpty()) {
            currentNav.routeOccupantIds
        } else {
            currentNav.routeOccupantIds.filter { it in survivingIds }
        }
        val remappedOriginMoveId = remapStringBlueprintIds(currentNav.originMoveId, blueprintIdRemap)
        val resetKnowRev = if (currentNav.lastPlannedKnowledgeRevision >= 0L) 0L else -1L
        val resetBldRev = if (currentNav.lastPlannedBuildingRevision >= 0L) 0L else -1L
        if (currentNav.passageEntry != null ||
            currentNav.landingMember != null ||
            currentNav.indexedLandingBody != null ||
            currentNav.lastPlannedKnowledgeRevision != resetKnowRev ||
            currentNav.lastPlannedBuildingRevision != resetBldRev ||
            remappedOriginMoveId != currentNav.originMoveId ||
            filteredOccupants.size != currentNav.routeOccupantIds.size
        ) {
            unit.nav = currentNav.copy(
                originMoveId = remappedOriginMoveId,
                lastPlannedKnowledgeRevision = resetKnowRev,
                lastPlannedBuildingRevision = resetBldRev,
                routeOccupantIds = filteredOccupants,
                passageEntry = null,
                landingMember = null,
                indexedLandingBody = null,
            )
        }
    }

    private fun scrubImplicitPrngCombatState(combat: MutableCombat?) {
        if (combat == null) return
        combat.offset = Position(0.0, 0.0)
        combat.randomCounter = 0
        combat.idleBaseHeading = combat.turretHeading
        combat.idleTimer = 0f
        combat.idleOffset = 0.0
        combat.idleDirection = -1
        combat.idleReached = false
        combat.idleHold = 0f
    }

    private fun scrubEnemyCombatState(combat: MutableCombat?) {
        if (combat == null) return
        combat.targetId = null
        combat.angularVelocity = 0.0
        combat.cooldown = 0.0
        combat.warmup = 0.0
        combat.oddShot = false
        combat.aimReady = false
        combat.patrolSearchTimer = 0f
        combat.patrolDispatchTimer = 0f
    }

    private fun remapStringBlueprintIds(raw: String?, blueprintIdRemap: Map<String, String>): String? {
        if (raw == null || blueprintIdRemap.isEmpty()) return raw
        var out: String = raw
        for ((oldId, newId) in blueprintIdRemap) {
            if (oldId != newId && out.contains(oldId)) {
                out = out.replace(oldId, newId)
            }
        }
        return out
    }

    private fun canonicalBlueprintNonce(
        newBlueprintId: String,
        builderUnitId: String,
        actionId: String,
        usedNonces: Set<String>,
        batchNonces: MutableSet<String>,
    ): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val hex = "0123456789abcdef"
        var salt = 0
        while (true) {
            md.reset()
            val seed = if (salt == 0) "$newBlueprintId|$builderUnitId|$actionId" else "$newBlueprintId|$builderUnitId|$actionId|$salt"
            val digest = md.digest(seed.toByteArray(Charsets.UTF_8))
            val chars = CharArray(32)
            for (i in 0 until 16) {
                val v = digest[i].toInt() and 0xFF
                chars[i * 2] = hex[v ushr 4]
                chars[i * 2 + 1] = hex[v and 0x0F]
            }
            val candidate = String(chars)
            if (candidate !in usedNonces && batchNonces.add(candidate)) return candidate
            salt++
        }
    }

    private fun remapAndPruneTaskQueue(
        unitId: String,
        queue: UnitTaskQueue,
        survivingIds: Set<String>,
        blueprintIdRemap: Map<String, String>,
        usedBuildingNonces: Set<String>,
    ): UnitTaskQueue {
        var changed = false
        for (task in queue.tasks) {
            val targetDangling = task.targetUnitId != null && task.targetUnitId !in survivingIds
            val bpNeedsRemap = task.blueprintId != null && blueprintIdRemap[task.blueprintId] != task.blueprintId
            if (targetDangling || bpNeedsRemap) {
                changed = true
                break
            }
        }
        if (!changed) return queue
        val batchNonces = HashSet<String>()
        var rebuilt = UnitTaskQueue()
        for (task in queue.tasks) {
            if (task.targetUnitId != null && task.targetUnitId !in survivingIds) continue
            val bpId = task.blueprintId
            val updatedTask = if (bpId != null) {
                val mapped = blueprintIdRemap[bpId]
                if (mapped == null) {
                    continue
                } else if (mapped != bpId) {
                    val newActionId = task.actionId.replace(bpId, mapped)
                    val newNonce = if (task.buildingNonce != null) {
                        canonicalBlueprintNonce(mapped, unitId, newActionId, usedBuildingNonces, batchNonces)
                    } else {
                        null
                    }
                    task.copy(actionId = newActionId, blueprintId = mapped, buildingNonce = newNonce)
                } else {
                    task
                }
            } else {
                task
            }
            rebuilt = rebuilt.append(updatedTask)
        }
        return rebuilt
    }

    private data class CanonicalUnitsResult(
        val units: MutableMap<String, MutableUnit>,
        val nextObjectId: Long,
        val lastBirthSerial: Long,
    )

    private fun canonicalizeUnits(
        units: List<MutableUnit>,
        hasCombatContract: Boolean,
    ): CanonicalUnitsResult {
        val staticUnits = ArrayList<MutableUnit>(units.size)
        val producedUnits = ArrayList<MutableUnit>()
        for (u in units) {
            // Only units retaining a valid productionOrigin keep `~produced/` sequential birth keys;
            // enemy units (whose productionOrigin was scrubbed) and former scout bots normalize as static keys.
            if (u.productionOrigin != null && u.updateKey.startsWith(PRODUCED_PREFIX)) {
                producedUnits.add(u)
            } else {
                staticUnits.add(u)
            }
        }
        staticUnits.sortBy { it.unitId }
        producedUnits.sortBy { it.unitId }

        var nextObjId = 1L
        var birthSerial = 0L
        val ordered = LinkedHashMap<String, MutableUnit>((units.size * 4) / 3 + 2)

        for (u in staticUnits) {
            val assignedId = if (hasCombatContract) nextObjId++ else null
            val rebuilt = u.copy(objectId = assignedId, updateKey = u.unitId)
            rebuilt.copyEpoch = u.copyEpoch
            ordered[rebuilt.unitId] = rebuilt
        }
        for (u in producedUnits) {
            birthSerial += 1L
            val canonicalKey = PRODUCED_PREFIX + birthSerial.toString().padStart(20, '0')
            val assignedId = if (hasCombatContract) nextObjId++ else null
            val rebuilt = u.copy(objectId = assignedId, updateKey = canonicalKey)
            rebuilt.copyEpoch = u.copyEpoch
            ordered[rebuilt.unitId] = rebuilt
        }
        return CanonicalUnitsResult(
            units = ordered,
            nextObjectId = nextObjId,
            lastBirthSerial = birthSerial,
        )
    }

    private data class ScrubbedProjectilesResult(
        val projectiles: MutableList<MutableProjectile>,
        val activeBeams: MutableMap<String, MutableMap<String, MutableProjectile>>,
        val inFlightNuclearCount: Int,
        val nextObjectId: Long,
    )

    private fun scrubAndCanonicalizeProjectiles(
        parent: SimulationContext,
        parentState: StepState,
        perspectivePlayerId: String,
        authorizedOwners: Set<String>,
        survivingUnitIds: Set<String>,
        startingObjectId: Long,
    ): ScrubbedProjectilesResult {
        val visible = ArrayList<MutableProjectile>()
        for (p in parentState.projectiles) {
            if (!p.alive) continue
            val isAuthorizedSource = p.sourceOwnerId in authorizedOwners || p.sourceUnitId in survivingUnitIds
            val isVisiblePos = p.alwaysVisibleInFog || parent.matchRules.isVisibleTo(perspectivePlayerId, p.position)
            if (isAuthorizedSource || isVisiblePos) {
                visible.add(p)
            }
        }
        // Topologically sort non-interceptors before interceptors so every missile/nuke receives a strictly
        // smaller canonical objectId than its interceptor; sort strictly by sanitized keys to prevent
        // hidden launcher unitIds from leaking via relative ordering.
        visible.sortWith(
            compareBy<MutableProjectile> { if (it.interception == null) 0 else 1 }
                .thenBy { if (it.sourceUnitId in survivingUnitIds) it.sourceUnitId else "" }
                .thenBy { if (it.sourceUnitId in survivingUnitIds) (it.sourceWeaponName ?: "") else "" }
                .thenBy { it.position.x.toRawBits() }
                .thenBy { it.position.y.toRawBits() }
                .thenBy { it.height.toRawBits() }
                .thenBy { it.heading.toRawBits() }
                .thenBy { it.remainingLife.toRawBits() },
        )

        val oldToNewId = HashMap<Long, Long>((visible.size * 4) / 3 + 2)
        var nextObjId = startingObjectId
        val outProjectiles = ArrayList<MutableProjectile>(visible.size)
        val outBeams = linkedMapOf<String, MutableMap<String, MutableProjectile>>()
        var inFlightNukes = 0

        for (p in visible) {
            val mappedInterception = p.interception?.let { course ->
                val remappedTarget = oldToNewId[course.targetId]
                if (remappedTarget != null && remappedTarget < nextObjId) {
                    course.copy(targetId = remappedTarget)
                } else {
                    null
                }
            }
            if (p.interception != null && mappedInterception == null) {
                continue
            }
            val newId = nextObjId++
            oldToNewId[p.objectId] = newId
            val safeTargetId = p.targetUnitId?.takeIf { it in survivingUnitIds }
            val safeSourceId = if (p.sourceUnitId in survivingUnitIds) p.sourceUnitId else ""
            val isInFlightNuke = p.alive && p.nuclearTarget != null && ProjectileInterception.isInFlight(p)
            val cloned = p.copy(
                objectId = newId,
                sourceUnitId = safeSourceId,
                targetUnitId = safeTargetId,
                interception = mappedInterception,
                expansion = p.expansion?.let { area ->
                    area.copy(hitUnitIds = LinkedHashSet(area.hitUnitIds.filter { it in survivingUnitIds }))
                },
                countedAsInFlightNuke = isInFlightNuke,
            )
            if (isInFlightNuke) inFlightNukes++
            outProjectiles.add(cloned)
            if (cloned.beam && cloned.alive && cloned.sourceUnitId.isNotEmpty()) {
                val weaponKey = cloned.sourceWeaponName ?: ""
                outBeams.getOrPut(cloned.sourceUnitId) { linkedMapOf() }[weaponKey] = cloned
            }
        }
        return ScrubbedProjectilesResult(
            projectiles = outProjectiles,
            activeBeams = outBeams,
            inFlightNuclearCount = inFlightNukes,
            nextObjectId = nextObjId,
        )
    }

    private fun buildScrubbedScenario(
        parentScenario: Scenario,
        canonicalUnits: Map<String, MutableUnit>,
        searchSeed: Int,
        nextObjectId: Long,
    ): Scenario {
        val scrubbedSpawns = ArrayList<UnitSpawn>(canonicalUnits.size)
        val scrubbedObjectIds = LinkedHashMap<String, Long>(canonicalUnits.size * 2)
        for (u in canonicalUnits.values) {
            if (!u.alive || u.carriedBy != null || u.attachment != null) continue
            scrubbedSpawns.add(
                UnitSpawn(
                    unitId = u.unitId,
                    ownerPlayerId = u.ownerPlayerId,
                    typeId = u.typeId,
                    position = u.position,
                    heading = u.heading,
                    height = u.height,
                ),
            )
            u.objectId?.let { scrubbedObjectIds[u.unitId] = it }
        }
        val scrubbedCombatContract = parentScenario.combatContract?.copy(
            worldSeed = searchSeed,
            unitObjectIds = Collections.unmodifiableMap(scrubbedObjectIds),
            nextObjectId = nextObjectId,
        )
        return parentScenario.copy(
            units = Collections.unmodifiableList(scrubbedSpawns),
            combatContract = scrubbedCombatContract,
        )
    }

    private fun buildFreshSpatialIndex(
        units: Collection<MutableUnit>,
        players: List<Player>,
        strictHardHull: Boolean,
    ): WorldSpatialIndex {
        val index = WorldSpatialIndex()
        index.forceStrictHardHull = strictHardHull
        index.teamByPlayerId = players.associate { it.playerId to (it.teamId ?: it.playerId) }
        for (u in units) {
            if (u.alive && u.carriedBy == null && u.attachment == null) {
                index.insert(u)
            }
        }
        return index
    }

    private fun buildFactorySpecIfNeeded(unit: MutableUnit, scenario: Scenario): FactoryProductionSpec? {
        val prod = unit.definition.production
        if (prod != null) {
            val products = prod.unitTypeIds.associateWith { checkNotNull(scenario.unitDefinitions.getValue(it).build) }
            return FactoryProductionSpec(unit.ownerPlayerId, products, unit.definition.upgrades?.actions.orEmpty())
        }
        val upgrades = unit.definition.upgrades?.actions
        if (upgrades != null && upgrades.isNotEmpty()) {
            return FactoryProductionSpec(unit.ownerPlayerId, emptyMap(), upgrades, retainsUpgradeObservation = true)
        }
        return null
    }

    private fun scrubMatchRuntime(
        parentRuntime: MatchRuntimeState,
        authorizedOwners: Set<String>,
    ): MatchRuntimeState {
        val copiedParticipants = LinkedHashMap<String, MutablePlayerMatchStats>((parentRuntime.participants.size * 4) / 3 + 2)
        for ((pid, stats) in parentRuntime.participants) {
            copiedParticipants[pid] = if (pid in authorizedOwners) {
                stats.copy()
            } else {
                MutablePlayerMatchStats(
                    playerId = stats.playerId,
                    teamId = stats.teamId,
                    normalizedTeamKey = stats.normalizedTeamKey,
                    status = stats.status,
                    eliminationReason = stats.eliminationReason,
                    eliminatedAtStep = stats.eliminatedAtStep,
                )
            }
        }
        return MatchRuntimeState(
            publishMatchOutcome = parentRuntime.publishMatchOutcome,
            winMode = parentRuntime.winMode,
            incomeMultiplier = parentRuntime.incomeMultiplier,
            initialDistinctTeamCount = parentRuntime.initialDistinctTeamCount,
            participants = copiedParticipants,
            outcomeKind = parentRuntime.outcomeKind,
            winningTeamId = parentRuntime.winningTeamId,
            winningPlayerIds = parentRuntime.winningPlayerIds,
            finishedAtStep = parentRuntime.finishedAtStep,
            finishedAtTime = parentRuntime.finishedAtTime,
        )
    }

    private fun buildScrubbedKnowledgeStores(
        parentStores: Map<String, PlayerTerrainKnowledge>?,
        rules: KnowledgeRules?,
        scenario: Scenario,
        forkWorld: WorldHandle,
        authorizedOwners: Set<String>,
    ): Map<String, PlayerTerrainKnowledge>? {
        if (parentStores == null || rules == null) return null
        val map = scenario.map
        val groundGids = map.groundGids
        val layerMasks = map.staticLayerBlockMasks
        val stores = LinkedHashMap<String, PlayerTerrainKnowledge>(scenario.players.size * 2)
        for (player in scenario.players) {
            val pid = player.playerId
            val existing = parentStores[pid]
            stores[pid] = if (pid in authorizedOwners && existing != null) {
                existing.cloneForWorld(forkWorld)
            } else {
                PlayerTerrainKnowledge.createWithStaticTerrain(
                    world = forkWorld,
                    playerId = pid,
                    width = map.widthTiles,
                    height = map.heightTiles,
                    rules = rules,
                    blocking = map.blocking,
                    groundGids = groundGids,
                    layerBlockMasks = layerMasks,
                )
            }
        }
        return Collections.unmodifiableMap(stores)
    }

    private fun buildScrubbedBuildingKnowledge(
        parentBuildingKnowledge: Map<String, BuildingKnowledge>,
        scenario: Scenario,
        authorizedOwners: Set<String>,
    ): Map<String, BuildingKnowledge> {
        if (parentBuildingKnowledge.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, BuildingKnowledge>(scenario.players.size * 2)
        for (player in scenario.players) {
            val pid = player.playerId
            out[pid] = if (pid in authorizedOwners) {
                val existing = parentBuildingKnowledge[pid]
                BuildingKnowledge.projected(null, existing?.cells ?: emptySet())
            } else {
                BuildingKnowledge.projected(null, emptySet())
            }
        }
        return Collections.unmodifiableMap(out)
    }
}
