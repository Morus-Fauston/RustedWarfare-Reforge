package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.navigation.ChunkedFlowFieldAdapter
import com.rustedwarfare.reforge.core.navigation.DriverPassageSurvey
import com.rustedwarfare.reforge.core.navigation.LandingOccupancy
import com.rustedwarfare.reforge.core.navigation.MovePlanning
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.hypot
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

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
        // Prune before adding hypothetical identities, which may coincide with hidden IDs.
        val retainedIds = rawRetained.mapTo(HashSet()) { it.unitId }
        for (original in rawRetained) {
            val copy = original.forkCopy(forkEpoch)
            copy.transportState?.let { hold ->
                copy.transportState = hold.copy(passengerIds = hold.passengerIds.filter { it in retainedIds })
            }
            if (copy.attachmentIds.isNotEmpty())
                copy.attachmentIds = copy.attachmentIds.filterValues { it in retainedIds }
            allCandidates.add(copy)
        }
        allCandidates.addAll(hypothesized)

        val forkBlueprintPoolPair = parentState.blueprintPool.retainOwnersCanonical(authorizedOwners)
        val forkBlueprintPool = forkBlueprintPoolPair.first
        val blueprintIdRemap = forkBlueprintPoolPair.second
        val forkDestroyedLog = parentState.destroyedBuildingLog.retainOwnersCanonical(authorizedOwners)

        val survivingIds = HashSet<String>((allCandidates.size * 4) / 3 + 2)
        for (i in 0 until allCandidates.size) {
            survivingIds.add(allCandidates[i].unitId)
        }
        for (i in 0 until allCandidates.size) {
            SearchForkStateScrubber.sanitizeUnitForFork(
                unit = allCandidates[i],
                authorizedOwners = authorizedOwners,
                survivingIds = survivingIds,
                blueprintIdRemap = blueprintIdRemap,
                usedBuildingNoncesByOwner = parentState.buildingWork.nonces,
            )
        }

        val canonicalUnitsResult = SearchForkStateScrubber.canonicalizeUnits(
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

        val projectileResult = SearchForkStateScrubber.scrubAndCanonicalizeProjectiles(
            parent = parent,
            parentState = parentState,
            perspectivePlayerId = perspectivePlayerId,
            authorizedOwners = authorizedOwners,
            survivingUnitIds = survivingIds,
            startingObjectId = canonicalUnitsResult.nextObjectId,
        )
        val finalNextObjectId = projectileResult.nextObjectId

        val scrubbedScenario = SearchForkStateScrubber.buildScrubbedScenario(
            parentScenario = parentScenario,
            canonicalUnits = canonicalUnits,
            searchSeed = searchSeed,
            nextObjectId = finalNextObjectId,
        )

        val forkWorldHandle = WorldHandle("${scrubbedScenario.scenarioId}:search:$searchSeed")
        val forkSpatialIndex = SearchForkStateScrubber.buildFreshSpatialIndex(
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
            factorySpecBuilder = { u -> SearchForkStateScrubber.buildFactorySpecIfNeeded(u, scrubbedScenario) },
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
        val forkTempVision = parentState.temporaryVision.mapNotNull {
            if (it.owner in authorizedOwners) it.copy() else null
        }
        val forkMatchRuntime = parentState.matchRuntime?.let { SearchForkStateScrubber.scrubMatchRuntime(it, authorizedOwners) }

        val forkKnowledgeRules = parent.knowledgeRules
        val forkKnowledgeStores = SearchForkStateScrubber.buildScrubbedKnowledgeStores(
            parentStores = parentState.knowledgeStores,
            rules = forkKnowledgeRules,
            scenario = scrubbedScenario,
            forkWorld = forkWorldHandle,
            authorizedOwners = authorizedOwners,
        )
        val forkBuildingKnowledge = SearchForkStateScrubber.buildScrubbedBuildingKnowledge(
            parentBuildingKnowledge = parentState.buildingKnowledge,
            scenario = scrubbedScenario,
            authorizedOwners = authorizedOwners,
        )

        val canonicalCombatFrame = if (scrubbedScenario.combatContract != null) {
            parentState.stepIndex.toInt()
        } else {
            -1
        }
        val forkCohortMissions = parentState.cohortMissions.scrubForPerspective(
            authorizedOwners = authorizedOwners,
            survivingUnits = canonicalUnits,
        )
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
            pendingFlowStart = OrderedIds(),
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
            scheduledActionBatchTokens = IdentityHashMap(),
            queuedTaskGroups = OrderedIdTable(),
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
            cohortMissions = forkCohortMissions,
        )

        forkedState.rebuildSlots(scrubbedScenario.players)
        SearchForkStateScrubber.copyModState(parentState, forkedState, scrubbedScenario, authorizedOwners, retainedIds)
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
            if (unit.ownerPlayerId in authorizedOwners || unit.attachment == null || unit.carriedBy != null) continue
            if (!unit.alive) continue
            val hostId = unit.attachment?.parentId ?: continue
            if (hostId in directlyRetained) {
                directlyRetained[unit.unitId] = unit
            }
        }
        // Omit unavailable cargo with an unseen carrier. Never infer or inject its host.
        val absent = ArrayDeque<String>()
        for (unit in directlyRetained.values) {
            val host = unit.carriedBy ?: unit.attachment?.parentId ?: continue
            if (host !in directlyRetained) absent.addLast(unit.unitId)
        }
        while (absent.isNotEmpty()) {
            val unit = directlyRetained.remove(absent.removeFirst()) ?: continue
            absent.addAll(unit.transportState?.passengerIds.orEmpty())
            absent.addAll(unit.attachmentIds.values)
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
            ).apply {
                ownerTeamResolved = true
            }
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
}
