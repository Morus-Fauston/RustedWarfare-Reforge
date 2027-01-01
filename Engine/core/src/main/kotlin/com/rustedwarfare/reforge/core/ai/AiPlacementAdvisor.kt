package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import com.rustedwarfare.reforge.core.sim.ConstructionPlacement
import com.rustedwarfare.reforge.core.sim.ConstructionPreviewState
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Semantic placement intent guiding candidate geometric scoring (`ENG-P022-002` / `SPEC §3.2.3`).
 */
enum class AiPlacementRole {
    FACTORY,
    DEFENSE_OR_REPAIR,
    ECONOMY_GENERATOR,
    STRATEGIC_SILO,
    GENERAL_BUILDING,
}

/**
 * Tunable geometric guardrails for [AiPlacementAdvisor].
 */
data class AiPlacementConfig(
    val factoryExitClearanceTiles: Int = 5,
    val seaAndExperimentalExitClearanceTiles: Int = 8,
    val minMainWaterCells: Int = WaterBodyAssessment.DEFAULT_MIN_MAIN_WATER_CELLS,
    val allyCourtesyRadiusTiles: Int = 24,
    val allyCourtesyRatio: Double = 0.80,
    val maxSearchRingTiles: Int = 22,
)

/**
 * Validated fog-safe building placement candidate returned by [AiPlacementAdvisor].
 */
data class AiPlacementCandidate(
    val typeId: String,
    val position: Position,
    val footprintCells: List<Pair<Int, Int>>,
    val score: Double,
)

/**
 * Validated fog-safe resource-pool expansion candidate returned by [AiPlacementAdvisor].
 */
data class AiResourcePoolCandidate(
    val column: Int,
    val row: Int,
    val position: Position,
    val distanceToBaseWorld: Double,
    val score: Double,
)

/**
 * Fog-safe geometric placement advisor (`ENG-P022-002` / `ADR-019` / `SPEC §3.2.3`).
 *
 * Enforces four hard geometric invariants using ONLY [PlayerObservation.previewConstruction] and
 * [AiMatchContext.navigationTerrain] (zero access to `MapDefinition` or unseen truth):
 * 1. **Factory Exit & Gate-Throat Ban**: never places inside the 3-tile exit corridor/radius of any
 *    own or allied production facility, nor on any `AuthorizedNavigationTerrain.isGateThroat` tile.
 * 2. **Sea-Factory Main-Water Connectivity**: water-foundation buildings (`foundationMovementType == WATER`)
 *    must sit on known water belonging to a navigable main water body (`>= minMainWaterCells` or
 *    open to ocean fog / hostile spawn water), rejecting enclosed `3x3` / `5x5` dead puddles.
 * 3. **Forward Defense Bias**: turrets, anti-air, point-defense, and repair bays bias outward from
 *    the base/expansion anchor along the vector toward the nearest enemy contact or static spawn.
 * 4. **Human Ally Near-Pool Courtesy**: skips unclaimed resource pools inside a human teammate's
 *    natural doorway radius when significantly closer to the human ally's home base than our own.
 */
internal class AiPlacementPassCache(
    val landTerrain: AuthorizedNavigationTerrain,
    val waterTerrain: AuthorizedNavigationTerrain,
    val forbiddenExitCells: AiCellTable,
    val spacedBuildingHaloCells: AiCellTable,
) {
    val centers = AiCellTable()
    val exclusions = AiCellTable()
    var waterPocketCache: KnownWaterPocketCache? = null
}

/** Packed coordinates can be negative or zero. Zero in the value array denotes a free slot. */
internal class AiCellTable {
    private var keys = LongArray(32)
    private var values = IntArray(32)
    var size = 0
        private set

    fun load(cells: Set<Long>): AiCellTable {
        clear()
        for (cell in cells) add(cell)
        return this
    }

    fun clear() {
        values.fill(0)
        size = 0
    }

    private fun slot(key: Long): Int {
        val mixed = (key xor (key ushr 33)) * -49064778989728563L
        val mask = keys.lastIndex
        var i = (mixed xor (mixed ushr 32)).toInt() and mask
        while (values[i] != 0 && keys[i] != key) i = (i + 1) and mask
        return i
    }

    operator fun get(key: Long) = values[slot(key)]
    operator fun contains(key: Long) = get(key) != 0

    fun add(key: Long, value: Int = 1): Boolean {
        require(value != 0)
        if (size * 2 == keys.size) {
            val oldKeys = keys
            val oldValues = values
            keys = LongArray(oldKeys.size * 2)
            values = IntArray(keys.size)
            size = 0
            for (i in oldValues.indices) if (oldValues[i] != 0) add(oldKeys[i], oldValues[i])
        }
        val i = slot(key)
        val fresh = values[i] == 0
        if (fresh) size++
        keys[i] = key
        values[i] = value
        return fresh
    }
}

class AiPlacementAdvisor(
    val config: AiPlacementConfig = AiPlacementConfig(),
) {

    internal fun createPassCache(
        context: AiMatchContext,
        observation: PlayerObservation,
    ): AiPlacementPassCache = AiPlacementPassCache(
        landTerrain = context.navigationTerrain(MovementType.LAND),
        waterTerrain = context.navigationTerrain(MovementType.WATER),
        forbiddenExitCells = collectProtectedFactoryExitCells(
            context = context,
            observation = observation,
            clearanceTiles = config.factoryExitClearanceTiles,
        ),
        spacedBuildingHaloCells = AiPlacementTerrainPredicates.collectExistingBuildingBufferCells(context, observation),
    )

    fun selectBuildingPlacement(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        buildingTypeId: String,
        baseAnchor: Position,
        role: AiPlacementRole = AiPlacementTerrainPredicates.inferPlacementRole(buildingTypeId, roster),
        threatDirectionTarget: Position? = null,
        constructorUnitIds: Set<String> = emptySet(),
        excludedCells: Set<Long> = emptySet(),
    ): AiPlacementCandidate? = selectBuildingPlacementInternal(
        context = context,
        roster = roster,
        observation = observation,
        buildingTypeId = buildingTypeId,
        baseAnchor = baseAnchor,
        role = role,
        threatDirectionTarget = threatDirectionTarget,
        constructorUnitIds = constructorUnitIds,
        excludedCells = excludedCells,
        passCache = null,
    )

    internal fun selectBuildingPlacementWithCache(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        buildingTypeId: String,
        baseAnchor: Position,
        role: AiPlacementRole = AiPlacementTerrainPredicates.inferPlacementRole(buildingTypeId, roster),
        threatDirectionTarget: Position? = null,
        constructorUnitIds: Set<String> = emptySet(),
        excludedCells: Set<Long> = emptySet(),
        passCache: AiPlacementPassCache,
    ): AiPlacementCandidate? = selectBuildingPlacementInternal(
        context = context,
        roster = roster,
        observation = observation,
        buildingTypeId = buildingTypeId,
        baseAnchor = baseAnchor,
        role = role,
        threatDirectionTarget = threatDirectionTarget,
        constructorUnitIds = constructorUnitIds,
        excludedCells = excludedCells,
        passCache = passCache,
    )

    private fun selectBuildingPlacementInternal(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        buildingTypeId: String,
        baseAnchor: Position,
        role: AiPlacementRole,
        threatDirectionTarget: Position?,
        constructorUnitIds: Set<String>,
        excludedCells: Set<Long>,
        passCache: AiPlacementPassCache?,
    ): AiPlacementCandidate? {
        val defs = context.unitDefinitions
        val def = defs[buildingTypeId] ?: return null
        val bld = def.building ?: return null
        if (bld.requiresResourcePool) {
            val pool = selectResourcePoolCandidates(
                context = context,
                observation = observation,
                extractorTypeId = buildingTypeId,
                baseAnchor = baseAnchor,
                constructorUnitIds = constructorUnitIds,
                excludedCells = excludedCells,
            ).firstOrNull() ?: return null
            val preview = observation.previewConstruction(
                typeId = buildingTypeId,
                order = pool.position,
                unitDefinitions = defs,
                constructorUnitIds = constructorUnitIds,
            ) ?: return null
            if (preview.state != ConstructionPreviewState.CLEAR) return null
            return AiPlacementCandidate(buildingTypeId, preview.position, preview.cells, pool.score)
        }

        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        if (w <= 0 || h <= 0 || tw <= 0 || th <= 0) return null

        val landTerrain = passCache?.landTerrain ?: context.navigationTerrain(MovementType.LAND)
        val waterTerrain = passCache?.waterTerrain ?: context.navigationTerrain(MovementType.WATER)
        val foundationType = def.foundationMovementType
        val isWaterBuilding = foundationType == MovementType.WATER
        val isFactory = def.production != null

        val forbiddenExitCells = passCache?.forbiddenExitCells ?: collectProtectedFactoryExitCells(
            context = context,
            observation = observation,
            clearanceTiles = config.factoryExitClearanceTiles,
        )
        val spacedBuildingHaloCells = passCache?.spacedBuildingHaloCells
            ?: AiPlacementTerrainPredicates.collectExistingBuildingBufferCells(context, observation)

        val resolvedThreat = threatDirectionTarget ?: AiPlacementTerrainPredicates.nearestHostileSpawn(context, observation, baseAnchor)
        val (dirX, dirY) = AiPlacementTerrainPredicates.unitDirectionOrZero(baseAnchor, resolvedThreat)

        val anchorCol = AiDomainProfile.worldToCol(baseAnchor.x, tw, w)
        val anchorRow = AiDomainProfile.worldToRow(baseAnchor.y, th, h)
        if (!observation.isCellKnown(anchorCol, anchorRow)) return null

        val waterPocketCache = if (isWaterBuilding) {
            passCache?.waterPocketCache ?: KnownWaterPocketCache(waterTerrain) {
                AiPlacementTerrainPredicates.resolveHostileWaterSeeds(context, observation, waterTerrain, tw, th, w, h)
            }.also { passCache?.waterPocketCache = it }
        } else null
        val pureLandBuilderShoreOrigin: Pair<Int, Int>? = if (isWaterBuilding) {
            AiPlacementTerrainPredicates.resolvePureLandConstructorOrigin(
                context, observation, landTerrain, constructorUnitIds, anchorCol, anchorRow,
            )
        } else null

        val maxRing = if (isWaterBuilding) {
            max(config.maxSearchRingTiles, min(72, max(30, max(w, h) / 2)))
        } else {
            config.maxSearchRingTiles
        }
        val minRing = when (role) {
            AiPlacementRole.DEFENSE_OR_REPAIR -> 3
            AiPlacementRole.FACTORY -> 2
            else -> 2
        }

        val visibleArmedHostiles: List<Position> = if (isFactory && isWaterBuilding) {
            observation.units.mapNotNull { u ->
                if (!u.alive || !context.isHostile(u.ownerPlayerId)) return@mapNotNull null
                val intro = context.unitIntrospections[u.typeId]
                if (intro?.canAttackUnits == true) u.position else null
            }
        } else {
            emptyList()
        }

        var best: AiPlacementCandidate? = null
        var bestRing = Int.MAX_VALUE
        var previewEvaluations = 0
        var validCandidates = 0
        val isLargeMap = max(w, h) > 128
        val maxPreviewEvaluations = if (isLargeMap) (if (isWaterBuilding) 160 else 80) else Int.MAX_VALUE
        val maxFootprintExtent = max(
            max(abs(bld.placementFootprint.left), abs(bld.placementFootprint.right)),
            max(abs(bld.placementFootprint.top), abs(bld.placementFootprint.bottom)),
        )
        val shorePrefilterRadius = 4 + maxFootprintExtent
        val exclusions = (passCache?.exclusions ?: AiCellTable()).load(excludedCells)
        val evaluatedSnappedCenters = passCache?.centers?.also { it.clear() } ?: AiCellTable()

        outer@ for (ring in minRing..maxRing) {
            for (dy in -ring..ring) {
                val row = anchorRow + dy
                if (row !in 1 until (h - 1)) continue
                for (dx in -ring..ring) {
                    if (abs(dx) != ring && abs(dy) != ring) continue
                    val col = anchorCol + dx
                    if (col !in 1 until (w - 1)) continue
                    if (!observation.isCellKnown(col, row)) continue

                    val orderPos = Position(
                        col * tw.toDouble() + (bld.anchor?.offsetX ?: (tw * 0.5f)).toDouble(),
                        row * th.toDouble() + (bld.anchor?.offsetY ?: (th * 0.5f)).toDouble(),
                    )
                    val snapped = ConstructionPlacement.snap(orderPos, bld.anchor)
                    val snapKey = (snapped.x.roundToInt().toLong() shl 32) xor (snapped.y.roundToInt().toLong() and 0xffffffffL)
                    if (!evaluatedSnappedCenters.add(snapKey)) continue
                    if (isFactory && isWaterBuilding && visibleArmedHostiles.any { hPos ->
                            hypot(snapped.x - hPos.x, snapped.y - hPos.y) <= 280.0
                        }
                    ) continue

                    if (!isFootprintCellsClear(
                            observation, bld, foundationType, isWaterBuilding, waterTerrain,
                            snapped, w, h, tw, th, forbiddenExitCells, exclusions,
                            pureLandBuilderShoreOrigin, shorePrefilterRadius,
                        )
                    ) continue

                    if (++previewEvaluations > maxPreviewEvaluations) {
                        break@outer
                    }
                    val preview = observation.previewConstruction(
                        typeId = buildingTypeId,
                        order = snapped,
                        unitDefinitions = defs,
                        constructorUnitIds = constructorUnitIds,
                    ) ?: continue
                    if (preview.state != ConstructionPreviewState.CLEAR || preview.cells.isEmpty()) continue

                    if (preview.cells.any { cell ->
                            val key = packCell(cell.first, cell.second)
                            key in forbiddenExitCells || key in exclusions
                        }
                    ) continue

                    val activeTerrain = if (isWaterBuilding) waterTerrain else landTerrain
                    if (AiPlacementTerrainPredicates.touchesGateThroat(activeTerrain, observation, preview.cells)) continue

                    val waterBonus = evaluateFactoryAndWaterPlacementBonus(
                        observation, roster, def, isFactory, isWaterBuilding, landTerrain, waterTerrain,
                        preview.cells, forbiddenExitCells, waterPocketCache, pureLandBuilderShoreOrigin,
                    ) ?: continue

                    val score = AiPlacementTerrainPredicates.scoreCandidate(
                        role = role,
                        candidatePos = preview.position,
                        footprintCells = preview.cells,
                        baseAnchor = baseAnchor,
                        dirX = dirX,
                        dirY = dirY,
                        tileSize = max(tw, th).toDouble(),
                        spacedBuildingHaloCells = spacedBuildingHaloCells,
                        waterBonus = waterBonus,
                    )
                    validCandidates += 1
                    if (best == null || score > best.score) {
                        best = AiPlacementCandidate(
                            typeId = buildingTypeId,
                            position = preview.position,
                            footprintCells = preview.cells,
                            score = score,
                        )
                        if (bestRing == Int.MAX_VALUE) {
                            bestRing = ring
                        }
                    }
                }
            }
            // Early stop once we have a high-quality candidate well past minimum ring for non-water buildings
            // (and past first valid ring on large >128-tile maps once enough valid candidates are scored)
            if (best != null && (
                    (!isWaterBuilding && ring >= minRing + 5) ||
                        (isLargeMap && ((validCandidates >= 10 && ring >= bestRing + 2) || (isWaterBuilding && ring >= bestRing + 3)))
                    )
            ) {
                break
            }
        }
        return best
    }

    private fun isFootprintCellsClear(
        observation: PlayerObservation,
        bld: com.rustedwarfare.reforge.core.content.BuildingProfile,
        foundationType: MovementType,
        isWaterBuilding: Boolean,
        waterTerrain: AuthorizedNavigationTerrain,
        snapped: Position,
        w: Int,
        h: Int,
        tw: Int,
        th: Int,
        forbiddenExitCells: AiCellTable,
        excludedCells: AiCellTable,
        pureLandBuilderShoreOrigin: Pair<Int, Int>?,
        shorePrefilterRadius: Int,
    ): Boolean {
        val sCol = if (bld.anchor == null) {
            AiDomainProfile.worldToCol(snapped.x, tw, w)
        } else {
            (((snapped.x.toFloat() - bld.anchor.offsetX) + 1f) * (1f / tw.toFloat())).toInt()
        }
        val sRow = if (bld.anchor == null) {
            AiDomainProfile.worldToRow(snapped.y, th, h)
        } else {
            (((snapped.y.toFloat() - bld.anchor.offsetY) + 1f) * (1f / th.toFloat())).toInt()
        }
        val fpLeft = sCol + bld.placementFootprint.left
        val fpRight = sCol + bld.placementFootprint.right
        val fpTop = sRow + bld.placementFootprint.top
        val fpBottom = sRow + bld.placementFootprint.bottom
        if (fpLeft < 0 || fpTop < 0 || fpRight >= w || fpBottom >= h || fpLeft > fpRight || fpTop > fpBottom) return false
        for (fr in fpTop..fpBottom) {
            for (fc in fpLeft..fpRight) {
                if (!observation.isCellKnown(fc, fr)) return false
                val fKey = packCell(fc, fr)
                if (fKey in forbiddenExitCells || fKey in excludedCells) return false
                if (!bld.requiresResourcePool && observation.isKnownFoundationBlocked(fc, fr, foundationType)) return false
                if (isWaterBuilding && (waterTerrain.isUnknownCell(fc, fr) || waterTerrain.isBlocked(fc, fr))) return false
            }
        }
        if (isWaterBuilding && pureLandBuilderShoreOrigin != null &&
            !AiPlacementTerrainPredicates.hasKnownPassableLandWithin(observation, sCol, sRow, shorePrefilterRadius)
        ) return false
        return true
    }

    private fun evaluateFactoryAndWaterPlacementBonus(
        observation: PlayerObservation,
        roster: AiRosterIndex,
        def: UnitDefinition,
        isFactory: Boolean,
        isWaterBuilding: Boolean,
        landTerrain: AuthorizedNavigationTerrain,
        waterTerrain: AuthorizedNavigationTerrain,
        cells: List<Pair<Int, Int>>,
        forbiddenExitCells: AiCellTable,
        waterPocketCache: KnownWaterPocketCache?,
        pureLandBuilderShoreOrigin: Pair<Int, Int>?,
    ): Double? {
        var southWaterOutletBonus = 0.0
        if (isFactory) {
            val exitMovement = AiPlacementTerrainPredicates.resolveFactoryExitMovement(def, roster)
            val isExperimental = def.production?.exitProfile == FactoryExitProfile.NATIVE_EXPERIMENTAL
            if (exitMovement == MovementType.WATER) {
                val southMinOpen = AiPlacementTerrainPredicates.hasClearSouthFactoryOutlet(
                    observation, cells, MovementType.WATER, forbiddenExitCells,
                    depthTiles = 5, allowFogBeyondDepth = 2,
                )
                if (!southMinOpen) return null
                val southDeepOpen = AiPlacementTerrainPredicates.hasClearSouthFactoryOutlet(
                    observation, cells, MovementType.WATER, forbiddenExitCells,
                    depthTiles = config.seaAndExperimentalExitClearanceTiles, allowFogBeyondDepth = 0,
                )
                southWaterOutletBonus = if (southDeepOpen) 120.0 else 30.0
            } else if (exitMovement != MovementType.AIR) {
                val reqDepth = if (isExperimental) 6 else 5
                if (!AiPlacementTerrainPredicates.hasClearSouthFactoryOutlet(
                        observation, cells, exitMovement, forbiddenExitCells,
                        depthTiles = reqDepth, poolHaloDepth = 3,
                    )
                ) return null
            }
        }
        if (!isWaterBuilding) return 0.0
        val seedCell = cells.first()
        if (!observation.isCellKnown(seedCell.first, seedCell.second) ||
            waterTerrain.isUnknownCell(seedCell.first, seedCell.second) ||
            waterTerrain.isBlocked(seedCell.first, seedCell.second)
        ) return null
        val assessment = checkNotNull(waterPocketCache).assess(seedCell.first, seedCell.second)
        if (!assessment.isNavigableMainWater(config.minMainWaterCells)) return null
        val touchesKnownShore = AiPlacementTerrainPredicates.touchesKnownLandShoreline(
            observation = observation,
            landTerrain = landTerrain,
            footprintCells = cells,
            requiredLandOrigin = pureLandBuilderShoreOrigin,
        )
        if (pureLandBuilderShoreOrigin != null && !touchesKnownShore) return null
        return southWaterOutletBonus + assessment.boundedKnownWaterCells * 1.5 +
            (if (assessment.touchesUnexploredFog) 180.0 else 0.0) +
            (if (assessment.connectsToHostileSpawnWater) 240.0 else 0.0) +
            (if (touchesKnownShore) 140.0 else -80.0)
    }

    /**
     * Ranks fog-known unclaimed resource pools for [extractorTypeId], applying human-ally near-pool
     * courtesy (`SPEC §3.2.3`) and `previewConstruction == CLEAR` validation.
     */
    fun selectResourcePoolCandidates(
        context: AiMatchContext,
        observation: PlayerObservation,
        extractorTypeId: String,
        baseAnchor: Position,
        constructorUnitIds: Set<String> = emptySet(),
        excludedCells: Set<Long> = emptySet(),
    ): List<AiResourcePoolCandidate> {
        val defs = context.unitDefinitions
        val def = defs[extractorTypeId] ?: return emptyList()
        val bld = def.building
        val tw = observation.tileWidth
        val th = observation.tileHeight
        if (tw <= 0 || th <= 0) return emptyList()

        val humanAllyAnchors = AiPlacementTerrainPredicates.resolveHumanAllyAnchors(context, observation)
        val hostileAnchors = AiActiveHostileAnchors.activeHostileAnchors(context, observation)
        val visibleArmedHostiles = observation.units.filter { u ->
            u.alive && context.isHostile(u.ownerPlayerId) &&
                (context.unitIntrospections[u.typeId]?.canAttackUnits == true)
        }
        val ownArmedUnits = observation.units.filter { u ->
            u.alive && u.ownerPlayerId == context.playerId &&
                defs[u.typeId]?.building == null && defs[u.typeId]?.builder == null &&
                (context.unitIntrospections[u.typeId]?.canAttackUnits == true)
        }
        val courtesyRadiusWorld = config.allyCourtesyRadiusTiles.toDouble() * max(tw, th)

        val exclusions = AiCellTable().load(excludedCells)
        val candidates = ArrayList<AiResourcePoolCandidate>()
        for ((col, row) in observation.knownResourcePoolCells()) {
            if (!observation.isCellKnown(col, row)) continue
            if (packCell(col, row) in exclusions) continue
            val orderPos = Position(
                col * tw.toDouble() + (bld?.anchor?.offsetX ?: (tw * 0.5f)).toDouble(),
                row * th.toDouble() + (bld?.anchor?.offsetY ?: (th * 0.5f)).toDouble(),
            )
            val preview = observation.previewConstruction(
                typeId = extractorTypeId,
                order = orderPos,
                unitDefinitions = defs,
                constructorUnitIds = constructorUnitIds,
            ) ?: continue
            if (preview.state != ConstructionPreviewState.CLEAR) continue

            // Never send fragile builders to claim a pool currently covered by visible enemy guns
            val coveredByEnemyFire = visibleArmedHostiles.any { h ->
                hypot(h.position.x - preview.position.x, h.position.y - preview.position.y) <= 440.0
            }
            if (coveredByEnemyFire) continue

            val distSelf = hypot(preview.position.x - baseAnchor.x, preview.position.y - baseAnchor.y)
            val yieldedToHumanAlly = humanAllyAnchors.any { allyHome ->
                val distAlly = hypot(preview.position.x - allyHome.x, preview.position.y - allyHome.y)
                distAlly <= courtesyRadiusWorld && distAlly < distSelf * config.allyCourtesyRatio
            }
            if (yieldedToHumanAlly) continue

            val minHostileDist = hostileAnchors.minOfOrNull { hPos ->
                hypot(preview.position.x - hPos.x, preview.position.y - hPos.y)
            } ?: Double.POSITIVE_INFINITY
            if (minHostileDist < 360.0 && minHostileDist < distSelf * 0.70) {
                val securedByOwnArmy = ownArmedUnits.count { u ->
                    hypot(u.position.x - preview.position.x, u.position.y - preview.position.y) <= 260.0
                } >= 2
                if (!securedByOwnArmy) continue
            }
            val safetyPenalty = if (minHostileDist.isFinite() && minHostileDist < distSelf * 0.85) 600.0 else 0.0
            val score = -distSelf - safetyPenalty

            candidates += AiResourcePoolCandidate(
                column = col,
                row = row,
                position = preview.position,
                distanceToBaseWorld = distSelf,
                score = score,
            )
        }
        candidates.sortWith(
            compareByDescending<AiResourcePoolCandidate> { it.score }
                .thenBy { it.column }
                .thenBy { it.row },
        )
        return candidates
    }

    /**
     * Computes a forward, non-choke-point rally coordinate outside [factoryPosition]'s 3-tile exit zone
     * biased toward [threatTarget] (`SPEC §3.3`).
     */
    fun computeSafeRallyPosition(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        factoryTypeId: String,
        factoryPosition: Position,
        threatTarget: Position? = null,
    ): Position {
        val def = context.unitDefinitions[factoryTypeId]
        val moveType = if (def != null) AiPlacementTerrainPredicates.resolveFactoryExitMovement(def, roster) else MovementType.LAND
        val terrain = context.navigationTerrain(if (moveType == MovementType.NONE) MovementType.LAND else moveType)
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = max(1, observation.tileWidth)
        val th = max(1, observation.tileHeight)
        val target = threatTarget ?: AiPlacementTerrainPredicates.nearestHostileSpawn(context, observation, factoryPosition)
        val (rawDx, rawDy) = AiPlacementTerrainPredicates.unitDirectionOrDefault(factoryPosition, target, defaultX = 0.0, defaultY = 1.0)
        // Ground/naval units spawn at `(factory.x, factory.y + 5.0)` and must separate SOUTH from the building footprint
        // (`BuildingOverlapEscape`). Keep non-air factory rallies in the southern half-plane so SE/E bases never rally north into their own factory!
        val (baseDx, baseDy) = if (moveType == MovementType.AIR || rawDy >= 0.35) {
            rawDx to rawDy
        } else {
            val southDy = 0.38
            val norm = hypot(rawDx, southDy)
            if (norm > 1e-6) (rawDx / norm) to (southDy / norm) else 0.0 to 1.0
        }
        // Apply a small deterministic per-factory fan angle so multiple factories don't pile idle units
        // onto the exact same doorway centerline.
        val fCol = AiDomainProfile.worldToCol(factoryPosition.x, tw, w)
        val fRow = AiDomainProfile.worldToRow(factoryPosition.y, th, h)
        val fanSlot = ((fCol * 31 + fRow * 17) and 3) - 1 // -1, 0, 1, 2 -> symmetric mild fan
        val fanAngle = when (fanSlot) {
            -1 -> -0.18
            1 -> 0.18
            2 -> -0.10
            else -> 0.10
        }
        val cosA = cos(fanAngle)
        val sinA = sin(fanAngle)
        val dx = baseDx * cosA - baseDy * sinA
        val dy = (baseDx * sinA + baseDy * cosA).coerceAtLeast(if (moveType == MovementType.AIR) -1.0 else 0.35)
        val normFan = hypot(dx, dy).coerceAtLeast(1e-6)
        val rDx = dx / normFan
        val rDy = dy / normFan

        val isDeepOutletFactory = moveType == MovementType.WATER ||
            def?.production?.exitProfile == FactoryExitProfile.NATIVE_EXPERIMENTAL
        val distRange = if (isDeepOutletFactory) 9..12 else 6..9
        for (distTiles in distRange) {
            val candCol = (fCol + (rDx * distTiles).roundToInt()).coerceIn(1, max(1, w - 2))
            val candRow = (fRow + (rDy * distTiles).roundToInt()).coerceIn(1, max(1, h - 2))
            if (moveType == MovementType.AIR ||
                (!terrain.isBlocked(candCol, candRow) && !AiPlacementTerrainPredicates.isGate(terrain, candCol, candRow))
            ) {
                return Position((candCol + 0.5) * tw, (candRow + 0.5) * th)
            }
        }
        // Secondary passable fallback: first preserve full exit depth straight south along the dock axis
        // (crucial for coastal factories when the enemy-biased diagonal hits the nearby shoreline),
        // then probe intermediate distances down to 4 tiles for narrow bays / tight islands.
        if (moveType != MovementType.AIR) {
            for (distTiles in distRange) {
                val candRow = (fRow + distTiles).coerceIn(1, max(1, h - 2))
                if (!terrain.isBlocked(fCol, candRow) && !AiPlacementTerrainPredicates.isGate(terrain, fCol, candRow)) {
                    return Position((fCol + 0.5) * tw, (candRow + 0.5) * th)
                }
            }
            for (distTiles in (distRange.first - 1) downTo 4) {
                val candCol = (fCol + (rDx * distTiles).roundToInt()).coerceIn(1, max(1, w - 2))
                val candRow = (fRow + (rDy * distTiles).roundToInt()).coerceIn(1, max(1, h - 2))
                if (!terrain.isBlocked(candCol, candRow) && !AiPlacementTerrainPredicates.isGate(terrain, candCol, candRow)) {
                    return Position((candCol + 0.5) * tw, (candRow + 0.5) * th)
                }
            }
            for (distTiles in (distRange.first - 1) downTo 4) {
                val candRow = (fRow + distTiles).coerceIn(1, max(1, h - 2))
                if (!terrain.isBlocked(fCol, candRow) && !AiPlacementTerrainPredicates.isGate(terrain, fCol, candRow)) {
                    return Position((fCol + 0.5) * tw, (candRow + 0.5) * th)
                }
            }
        }
        val fallbackDepth = if (isDeepOutletFactory) config.seaAndExperimentalExitClearanceTiles + 2 else config.factoryExitClearanceTiles + 2
        val fallbackRow = (fRow + fallbackDepth).coerceIn(0, max(0, h - 1))
        return Position((fCol + 0.5) * tw, (fallbackRow + 0.5) * th)
    }

    internal fun collectProtectedFactoryExitCells(
        context: AiMatchContext,
        observation: PlayerObservation,
        clearanceTiles: Int = config.factoryExitClearanceTiles,
    ): AiCellTable = AiPlacementTerrainPredicates.collectProtectedFactoryExitCells(
        context = context,
        observation = observation,
        config = config,
        clearanceTiles = clearanceTiles,
    )

    companion object {
        internal fun packCell(col: Int, row: Int): Long =
            (col.toLong() shl 32) xor (row.toLong() and 0xffffffffL)
    }
}
