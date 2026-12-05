package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.BuildingProfile
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import com.rustedwarfare.reforge.core.sim.ConstructionPlacement
import com.rustedwarfare.reforge.core.sim.ConstructionPreviewState
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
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
    val forbiddenExitCells: HashSet<Long>,
    val spacedBuildingHaloCells: HashSet<Long>,
) {
    var hostileWaterCells: List<Pair<Int, Int>>? = null
    var waterPocketCache: KnownWaterPocketCache? = null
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
        spacedBuildingHaloCells = collectExistingBuildingBufferCells(context, observation),
    )

    fun selectBuildingPlacement(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        buildingTypeId: String,
        baseAnchor: Position,
        role: AiPlacementRole = inferPlacementRole(buildingTypeId, roster),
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
        role: AiPlacementRole = inferPlacementRole(buildingTypeId, roster),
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
        val spacedBuildingHaloCells = passCache?.spacedBuildingHaloCells ?: collectExistingBuildingBufferCells(context, observation)

        val resolvedThreat = threatDirectionTarget ?: nearestHostileSpawn(context, observation, baseAnchor)
        val (dirX, dirY) = unitDirectionOrZero(baseAnchor, resolvedThreat)

        val anchorCol = AiDomainProfile.worldToCol(baseAnchor.x, tw, w)
        val anchorRow = AiDomainProfile.worldToRow(baseAnchor.y, th, h)
        if (!observation.isCellKnown(anchorCol, anchorRow)) return null

        val waterPocketCache = if (isWaterBuilding) {
            if (passCache != null) {
                passCache.waterPocketCache ?: run {
                    val hostileWaterCells = passCache.hostileWaterCells ?: resolveHostileWaterSeeds(context, observation, waterTerrain, tw, th, w, h).also {
                        passCache.hostileWaterCells = it
                    }
                    KnownWaterPocketCache(waterTerrain, hostileWaterCells).also { passCache.waterPocketCache = it }
                }
            } else {
                KnownWaterPocketCache(waterTerrain, resolveHostileWaterSeeds(context, observation, waterTerrain, tw, th, w, h))
            }
        } else null
        val pureLandBuilderShoreOrigin: Pair<Int, Int>? = if (isWaterBuilding) {
            resolvePureLandConstructorOrigin(context, observation, landTerrain, constructorUnitIds, anchorCol, anchorRow)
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
        val evaluatedSnappedCenters = HashSet<Long>(256)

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

                    // Zero-allocation O(1) mathematically equivalent full-footprint pre-filter on snapped anchor
                    // so shoreline-overlapping water cells or obstructed footprints never consume `maxPreviewEvaluations`.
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
                    if (fpLeft < 0 || fpTop < 0 || fpRight >= w || fpBottom >= h || fpLeft > fpRight || fpTop > fpBottom) continue
                    var footprintClear = true
                    fpCheck@ for (fr in fpTop..fpBottom) {
                        for (fc in fpLeft..fpRight) {
                            if (!observation.isCellKnown(fc, fr)) {
                                footprintClear = false
                                break@fpCheck
                            }
                            val fKey = packCell(fc, fr)
                            if (fKey in forbiddenExitCells || fKey in excludedCells) {
                                footprintClear = false
                                break@fpCheck
                            }
                            if (!bld.requiresResourcePool && observation.isKnownFoundationBlocked(fc, fr, foundationType)) {
                                footprintClear = false
                                break@fpCheck
                            }
                            if (isWaterBuilding && (waterTerrain.isUnknownCell(fc, fr) || waterTerrain.isBlocked(fc, fr))) {
                                footprintClear = false
                                break@fpCheck
                            }
                        }
                    }
                    if (!footprintClear) continue
                    if (isWaterBuilding && pureLandBuilderShoreOrigin != null &&
                        !hasKnownPassableLandWithin(observation, sCol, sRow, shorePrefilterRadius)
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

                    // Hard Constraint 1A: Never overlap own/allied factory 3-tile exit corridor/radius or cooldown-excluded cells
                    if (preview.cells.any { cell ->
                            val key = packCell(cell.first, cell.second)
                            key in forbiddenExitCells || key in excludedCells
                        }
                    ) continue

                    // Hard Constraint 1B: Never build on or seal an AuthorizedNavigationTerrain gate throat
                    val activeTerrain = if (isWaterBuilding) waterTerrain else landTerrain
                    if (touchesGateThroat(activeTerrain, observation, preview.cells)) continue

                    // Hard Constraint 1C: New non-air factories must keep an open SOUTH exit corridor into their domain
                    var southWaterOutletBonus = 0.0
                    if (isFactory) {
                        val exitMovement = resolveFactoryExitMovement(def, roster)
                        val isExperimental = def.production.exitProfile == FactoryExitProfile.NATIVE_EXPERIMENTAL
                        if (exitMovement == MovementType.WATER) {
                            // ENG-TEST015-004: Sea factories ALWAYS launch ships southward to y+135px (~7 tiles);
                            // never allow blocking the south dock even when east/west water is open.
                            val southMinOpen = hasClearSouthFactoryOutlet(
                                observation, preview.cells, MovementType.WATER, forbiddenExitCells,
                                depthTiles = 5, allowFogBeyondDepth = 2,
                            )
                            if (!southMinOpen) continue
                            val southDeepOpen = hasClearSouthFactoryOutlet(
                                observation, preview.cells, MovementType.WATER, forbiddenExitCells,
                                depthTiles = config.seaAndExperimentalExitClearanceTiles, allowFogBeyondDepth = 0,
                            )
                            southWaterOutletBonus = if (southDeepOpen) 120.0 else 30.0
                        } else if (exitMovement != MovementType.AIR) {
                            val reqDepth = if (isExperimental) 6 else 5
                            if (!hasClearSouthFactoryOutlet(
                                    observation, preview.cells, exitMovement, forbiddenExitCells,
                                    depthTiles = reqDepth, poolHaloDepth = 3,
                                )
                            ) {
                                continue
                            }
                        }
                    }

                    // Hard Constraint 2: Water-foundation buildings must belong to navigable main water (no dead puddles)
                    var waterBonus = 0.0
                    if (isWaterBuilding) {
                        val seedCell = preview.cells.first()
                        if (!observation.isCellKnown(seedCell.first, seedCell.second) ||
                            waterTerrain.isUnknownCell(seedCell.first, seedCell.second) ||
                            waterTerrain.isBlocked(seedCell.first, seedCell.second)
                        ) continue
                        val assessment = checkNotNull(waterPocketCache).assess(seedCell.first, seedCell.second)
                        if (!assessment.isNavigableMainWater(config.minMainWaterCells)) continue
                        // Prefer largest main water body AND shoreline proximity within builder nano-range (~4 tiles)
                        val touchesKnownShore = touchesKnownLandShoreline(
                            observation = observation,
                            landTerrain = landTerrain,
                            footprintCells = preview.cells,
                            requiredLandOrigin = pureLandBuilderShoreOrigin,
                        )
                        if (pureLandBuilderShoreOrigin != null && !touchesKnownShore) continue
                        waterBonus += southWaterOutletBonus + assessment.boundedKnownWaterCells * 1.5 +
                            (if (assessment.touchesUnexploredFog) 180.0 else 0.0) +
                            (if (assessment.connectsToHostileSpawnWater) 240.0 else 0.0) +
                            (if (touchesKnownShore) 140.0 else -80.0)
                    }

                    val score = scoreCandidate(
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

        val humanAllyAnchors = resolveHumanAllyAnchors(context, observation)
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

        val candidates = ArrayList<AiResourcePoolCandidate>()
        for ((col, row) in observation.knownResourcePoolCells()) {
            if (!observation.isCellKnown(col, row)) continue
            if (packCell(col, row) in excludedCells) continue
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
        val moveType = if (def != null) resolveFactoryExitMovement(def, roster) else MovementType.LAND
        val terrain = context.navigationTerrain(if (moveType == MovementType.NONE) MovementType.LAND else moveType)
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = max(1, observation.tileWidth)
        val th = max(1, observation.tileHeight)
        val target = threatTarget ?: nearestHostileSpawn(context, observation, factoryPosition)
        val (rawDx, rawDy) = unitDirectionOrDefault(factoryPosition, target, defaultX = 0.0, defaultY = 1.0)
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
                (!terrain.isBlocked(candCol, candRow) && !terrain.isGateThroat(candCol, candRow))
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
                if (!terrain.isBlocked(fCol, candRow) && !terrain.isGateThroat(fCol, candRow)) {
                    return Position((fCol + 0.5) * tw, (candRow + 0.5) * th)
                }
            }
            for (distTiles in (distRange.first - 1) downTo 4) {
                val candCol = (fCol + (rDx * distTiles).roundToInt()).coerceIn(1, max(1, w - 2))
                val candRow = (fRow + (rDy * distTiles).roundToInt()).coerceIn(1, max(1, h - 2))
                if (!terrain.isBlocked(candCol, candRow) && !terrain.isGateThroat(candCol, candRow)) {
                    return Position((candCol + 0.5) * tw, (candRow + 0.5) * th)
                }
            }
            for (distTiles in (distRange.first - 1) downTo 4) {
                val candRow = (fRow + distTiles).coerceIn(1, max(1, h - 2))
                if (!terrain.isBlocked(fCol, candRow) && !terrain.isGateThroat(fCol, candRow)) {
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
    ): HashSet<Long> {
        val protected = HashSet<Long>()
        val defs = context.unitDefinitions
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        if (w <= 0 || h <= 0 || tw <= 0 || th <= 0) return protected

        fun clearanceFor(def: UnitDefinition): Int {
            val exitProfile = def.production?.exitProfile
            return if (exitProfile == FactoryExitProfile.NATIVE_SEA ||
                exitProfile == FactoryExitProfile.NATIVE_EXPERIMENTAL ||
                def.foundationMovementType == MovementType.WATER
            ) {
                max(clearanceTiles, config.seaAndExperimentalExitClearanceTiles)
            } else {
                clearanceTiles
            }
        }

        fun markFactoryFootprintExit(pos: Position, headingDeg: Double, bld: BuildingProfile, effectiveClearance: Int) {
            val placeFp = try {
                ConstructionPlacement.footprint(w, h, tw, th, pos, bld.placementFootprint, bld.anchor, clipToMap = true).cells
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
            if (placeFp.isEmpty()) return
            val physFp = try {
                ConstructionPlacement.footprint(w, h, tw, th, pos, bld.footprint, bld.anchor, clipToMap = true).cells
            } catch (_: IllegalArgumentException) {
                placeFp
            }.ifEmpty { placeFp }
            val minCol = placeFp.minOf { it.first }
            val maxCol = placeFp.maxOf { it.first }
            val physMaxRow = physFp.maxOf { it.second }
            val placeMaxRow = placeFp.maxOf { it.second }
            val exitEndRow = min(h - 1, max(placeMaxRow, physMaxRow + effectiveClearance))
            val centerCol = (minCol + maxCol) / 2
            val mouthRow = (physMaxRow + 1).coerceAtMost(h - 1)

            // Stationary factories exit southward (+Y) immediately south of physical `footprint` (`physMaxRow + 1 .. exitEndRow`)
            // plus a radial clearance halo around `(centerCol, mouthRow)`.
            for (r in (physMaxRow + 1)..exitEndRow) {
                for (c in max(0, minCol - 1)..min(w - 1, maxCol + 1)) {
                    protected.add(packCell(c, r))
                }
            }
            for (dr in -effectiveClearance..effectiveClearance) {
                val r = mouthRow + dr
                if (r !in 0 until h) continue
                for (dc in -effectiveClearance..effectiveClearance) {
                    val c = centerCol + dc
                    if (c !in 0 until w) continue
                    if (dc * dc + dr * dr <= effectiveClearance * effectiveClearance && r >= physMaxRow) {
                        protected.add(packCell(c, r))
                    }
                }
            }
            // Also guard rotated mobile/custom factories if heading != 0
            if (headingDeg != 0.0) {
                val exitRad = Math.toRadians(headingDeg + 180.0)
                val stepX = sin(exitRad)
                val stepY = -cos(exitRad)
                val baseC = AiDomainProfile.worldToCol(pos.x, tw, w)
                val baseR = AiDomainProfile.worldToRow(pos.y, th, h)
                for (step in 1..(effectiveClearance + 2)) {
                    val ec = (baseC + (stepX * step).roundToInt())
                    val er = (baseR + (stepY * step).roundToInt())
                    for (oy in -1..1) for (ox in -1..1) {
                        val c = ec + ox
                        val r = er + oy
                        if (c in 0 until w && r in 0 until h) protected.add(packCell(c, r))
                    }
                }
            }
        }

        for (u in observation.units) {
            if (!u.alive || !context.areAllies(u.ownerPlayerId)) continue
            val uDef = defs[u.typeId] ?: continue
            if (uDef.building != null && uDef.production != null) {
                markFactoryFootprintExit(u.position, u.heading, uDef.building, clearanceFor(uDef))
            }
            if (u.ownerPlayerId == context.playerId) {
                for (task in u.tasks) {
                    if (task.kind != UnitTaskKind.BUILD) continue
                    val qDef = task.buildingTypeId?.let(defs::get) ?: continue
                    if (qDef.building != null && qDef.production != null) {
                        val qPos = task.target ?: continue
                        val snapped = ConstructionPlacement.snap(qPos, qDef.building.anchor)
                        markFactoryFootprintExit(snapped, 0.0, qDef.building, clearanceFor(qDef))
                    }
                }
            }
        }
        return protected
    }

    private fun collectExistingBuildingBufferCells(
        context: AiMatchContext,
        observation: PlayerObservation,
    ): HashSet<Long> {
        val halo = HashSet<Long>()
        val defs = context.unitDefinitions
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        for (u in observation.units) {
            if (!u.alive || !context.areAllies(u.ownerPlayerId)) continue
            val bld = defs[u.typeId]?.building ?: continue
            val fp = try {
                ConstructionPlacement.footprint(w, h, tw, th, u.position, bld.placementFootprint, bld.anchor, clipToMap = true).cells
            } catch (_: IllegalArgumentException) {
                emptyList()
            }
            for ((c, r) in fp) {
                for (dy in -1..1) for (dx in -1..1) {
                    val nc = c + dx
                    val nr = r + dy
                    if (nc in 0 until w && nr in 0 until h) halo.add(packCell(nc, nr))
                }
            }
        }
        return halo
    }

    private fun touchesGateThroat(
        terrain: AuthorizedNavigationTerrain,
        observation: PlayerObservation,
        footprintCells: List<Pair<Int, Int>>,
    ): Boolean {
        val w = terrain.widthTiles
        val h = terrain.heightTiles
        for ((c, r) in footprintCells) {
            if (c in 0 until w && r in 0 until h && observation.isCellKnown(c, r) && terrain.isGateThroat(c, r)) {
                return true
            }
            // Also block sealing an adjacent 1-tile pinhole choke
            for (d in 0 until 4) {
                val nc = c + DX[d]
                val nr = r + DY[d]
                if (nc in 0 until w && nr in 0 until h && observation.isCellKnown(nc, nr) &&
                    terrain.singleTilePinholeAxis(nc, nr) != 0
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun hasClearSouthFactoryOutlet(
        observation: PlayerObservation,
        footprintCells: List<Pair<Int, Int>>,
        exitMovement: MovementType,
        forbiddenExitCells: Set<Long>,
        depthTiles: Int = 5,
        allowFogBeyondDepth: Int = 0,
        poolHaloDepth: Int = depthTiles,
    ): Boolean {
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val minCol = footprintCells.minOf { it.first }
        val maxCol = footprintCells.maxOf { it.first }
        val maxRow = footprintCells.maxOf { it.second }
        if (maxRow + depthTiles >= h) return false
        // Check full factory width (`minCol..maxCol`) across `depthTiles` rows south of the footprint.
        // For sea factories this guarantees ships (length 68-140px) have a clear south launch lane while
        // permitting unexplored fog beyond the immediate 2-tile verified dock mouth so corner islands stay playable.
        if (exitMovement == MovementType.WATER) {
            for (dr in 1..depthTiles) {
                val r = maxRow + dr
                val requireKnown = allowFogBeyondDepth <= 0 || dr <= allowFogBeyondDepth
                for (c in minCol..maxCol) {
                    if (packCell(c, r) in forbiddenExitCells) return false
                    if (observation.hasKnownAuthorizedBuildingCell(c, r)) return false
                    if (!observation.isCellKnown(c, r)) {
                        if (requireKnown) return false
                        continue
                    }
                    if (!observation.isKnownTerrainPassable(c, r, exitMovement)) return false
                }
            }
            return true
        }
        val terrainDepth = minOf(depthTiles, poolHaloDepth)
        for (dr in 1..depthTiles) {
            val r = maxRow + dr
            for (c in minCol..maxCol) {
                if (packCell(c, r) in forbiddenExitCells) return false
                if (observation.hasKnownAuthorizedBuildingCell(c, r)) return false
                if (dr <= terrainDepth) {
                    if (!observation.isCellKnown(c, r)) return false
                    if (!observation.isKnownTerrainPassable(c, r, exitMovement)) return false
                    // Guard 1-tile halo around known resource pools in O(1) (zero allocations) because extractors expand to 3x3
                    for (pdy in -1..1) {
                        for (pdx in -1..1) {
                            if (observation.hasKnownResourcePool(c + pdx, r + pdy)) return false
                        }
                    }
                } else if (observation.isCellKnown(c, r) && !observation.isKnownTerrainPassable(c, r, exitMovement)) {
                    return false
                }
            }
        }
        return true
    }

    private fun hasKnownPassableLandWithin(
        observation: PlayerObservation,
        col: Int,
        row: Int,
        radius: Int,
    ): Boolean {
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val minR = max(0, row - radius)
        val maxR = min(h - 1, row + radius)
        val minC = max(0, col - radius)
        val maxC = min(w - 1, col + radius)
        for (r in minR..maxR) {
            for (c in minC..maxC) {
                if (observation.isCellKnown(c, r) && observation.isKnownTerrainPassable(c, r, MovementType.LAND)) {
                    return true
                }
            }
        }
        return false
    }

    private fun touchesKnownLandShoreline(
        observation: PlayerObservation,
        landTerrain: AuthorizedNavigationTerrain,
        footprintCells: List<Pair<Int, Int>>,
        requiredLandOrigin: Pair<Int, Int>? = null,
    ): Boolean {
        if (footprintCells.isEmpty()) return false
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        var minC = Int.MAX_VALUE
        var maxC = Int.MIN_VALUE
        var minR = Int.MAX_VALUE
        var maxR = Int.MIN_VALUE
        for ((c, r) in footprintCells) {
            if (c < minC) minC = c
            if (c > maxC) maxC = c
            if (r < minR) minR = r
            if (r > maxR) maxR = r
        }
        val rStart = max(0, minR - 4)
        val rEnd = min(h - 1, maxR + 4)
        val cStart = max(0, minC - 4)
        val cEnd = min(w - 1, maxC + 4)
        for (nr in rStart..rEnd) {
            for (nc in cStart..cEnd) {
                if (observation.isCellKnown(nc, nr) &&
                    observation.isKnownTerrainPassable(nc, nr, MovementType.LAND) &&
                    (requiredLandOrigin == null ||
                        landTerrain.isConnected(requiredLandOrigin.first, requiredLandOrigin.second, nc, nr, 1))
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun resolvePureLandConstructorOrigin(
        context: AiMatchContext,
        observation: PlayerObservation,
        landTerrain: AuthorizedNavigationTerrain,
        constructorUnitIds: Set<String>,
        fallbackCol: Int,
        fallbackRow: Int,
    ): Pair<Int, Int>? {
        val defs = context.unitDefinitions
        val liveConstructors = observation.units.filter { u ->
            u.alive && u.ownerPlayerId == context.playerId &&
                (if (constructorUnitIds.isNotEmpty()) u.unitId in constructorUnitIds else defs[u.typeId]?.builder != null)
        }
        if (liveConstructors.isEmpty()) return null
        val allPureLand = liveConstructors.all { u ->
            val mt = defs[u.typeId]?.movement?.type ?: MovementType.LAND
            mt == MovementType.LAND || mt == MovementType.OVER_CLIFF
        }
        if (!allPureLand) return null
        val tw = max(1, observation.tileWidth)
        val th = max(1, observation.tileHeight)
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val first = liveConstructors.first()
        val bc = AiDomainProfile.worldToCol(first.position.x, tw, w)
        val br = AiDomainProfile.worldToRow(first.position.y, th, h)
        return AiDomainProfile.nearestPassableTile(landTerrain, bc, br, maxRing = 4)
            ?: AiDomainProfile.nearestPassableTile(landTerrain, fallbackCol, fallbackRow, maxRing = 4)
    }

    private fun scoreCandidate(
        role: AiPlacementRole,
        candidatePos: Position,
        footprintCells: List<Pair<Int, Int>>,
        baseAnchor: Position,
        dirX: Double,
        dirY: Double,
        tileSize: Double,
        spacedBuildingHaloCells: Set<Long>,
        waterBonus: Double,
    ): Double {
        val vx = (candidatePos.x - baseAnchor.x) / max(1.0, tileSize)
        val vy = (candidatePos.y - baseAnchor.y) / max(1.0, tileSize)
        val distTiles = hypot(vx, vy)
        val hasDir = dirX != 0.0 || dirY != 0.0
        val forwardProjTiles = if (hasDir) (vx * dirX + vy * dirY) else 0.0
        val alignment = if (hasDir && distTiles > 0.25) forwardProjTiles / distTiles else 0.0

        val crowdingCount = footprintCells.count { packCell(it.first, it.second) in spacedBuildingHaloCells }
        val crowdingPenalty = crowdingCount * 18.0

        return when (role) {
            AiPlacementRole.DEFENSE_OR_REPAIR -> {
                // Strong forward perimeter preference facing enemy threat (`[4..10]` tiles ahead of baseAnchor)
                val idealRingPenalty = abs(distTiles - 6.5) * 14.0
                val forwardBonus = alignment * 160.0 + forwardProjTiles.coerceIn(-8.0, 10.0) * 18.0
                forwardBonus - idealRingPenalty - crowdingPenalty + waterBonus
            }
            AiPlacementRole.ECONOMY_GENERATOR, AiPlacementRole.STRATEGIC_SILO -> {
                // Slight rear/flank safety preference close to base (`[3..9]` tiles)
                val idealRingPenalty = abs(distTiles - 5.5) * 14.0
                val rearSafetyBonus = -alignment * 35.0
                rearSafetyBonus - idealRingPenalty - crowdingPenalty + waterBonus
            }
            AiPlacementRole.FACTORY -> {
                val idealRingPenalty = abs(distTiles - 6.0) * 12.0
                val slightForwardBonus = alignment * 30.0
                slightForwardBonus - idealRingPenalty - crowdingPenalty * 1.5 + waterBonus
            }
            AiPlacementRole.GENERAL_BUILDING -> {
                -abs(distTiles - 5.5) * 12.0 - crowdingPenalty + waterBonus
            }
        }
    }

    private fun resolveHumanAllyAnchors(
        context: AiMatchContext,
        observation: PlayerObservation,
    ): List<Position> {
        val result = ArrayList<Position>()
        val defs = context.unitDefinitions
        for (seat in context.seats) {
            if (seat.playerId == context.playerId || !context.areAllies(seat.playerId)) continue
            val isHuman = seat.control == PlayerControl.LOCAL
            if (!isHuman) continue
            val staticSpawns = context.initialSpawnPointsByPlayer[seat.playerId].orEmpty()
            if (staticSpawns.isNotEmpty()) {
                result.addAll(staticSpawns)
            } else {
                val allyFactories = observation.units.filter { u ->
                    u.alive && u.ownerPlayerId == seat.playerId && defs[u.typeId]?.let { it.building != null && it.production != null } == true
                }
                if (allyFactories.isNotEmpty()) {
                    val cx = allyFactories.sumOf { it.position.x } / allyFactories.size
                    val cy = allyFactories.sumOf { it.position.y } / allyFactories.size
                    result += Position(cx, cy)
                }
            }
        }
        return result
    }

    private fun resolveHostileWaterSeeds(
        context: AiMatchContext,
        observation: PlayerObservation,
        waterTerrain: AuthorizedNavigationTerrain,
        tw: Int,
        th: Int,
        w: Int,
        h: Int,
    ): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        val maxHostileRing = min(36, max(16, max(w, h) / 4))
        for (pt in AiActiveHostileAnchors.activeHostileAnchors(context, observation)) {
            val c = AiDomainProfile.worldToCol(pt.x, tw, w)
            val r = AiDomainProfile.worldToRow(pt.y, th, h)
            AiDomainProfile.nearestKnownPassableWaterTile(waterTerrain, c, r, maxRing = maxHostileRing)?.let(out::add)
        }
        return out
    }

    private fun resolveFactoryExitMovement(def: UnitDefinition, roster: AiRosterIndex): MovementType {
        val entry = roster.factoryEntry(def.id)
        if (entry != null) {
            return when (entry.category) {
                AiFactoryCategory.SEA -> MovementType.WATER
                AiFactoryCategory.AIR -> MovementType.AIR
                else -> if (def.foundationMovementType == MovementType.WATER) MovementType.WATER else MovementType.LAND
            }
        }
        return if (def.foundationMovementType == MovementType.WATER) MovementType.WATER else MovementType.LAND
    }

    private fun inferPlacementRole(buildingTypeId: String, roster: AiRosterIndex): AiPlacementRole = when {
        roster.factoryEntry(buildingTypeId) != null -> AiPlacementRole.FACTORY
        roster.groundTurrets.any { it.unitId == buildingTypeId } ||
            roster.antiAirTurrets.any { it.unitId == buildingTypeId } ||
            roster.pointDefenseBuildings.any { it.unitId == buildingTypeId } ||
            roster.repairBays.any { it.unitId == buildingTypeId } -> AiPlacementRole.DEFENSE_OR_REPAIR
        roster.nukeLaunchers.any { it.unitId == buildingTypeId } ||
            roster.antiNukeInterceptors.any { it.unitId == buildingTypeId } -> AiPlacementRole.STRATEGIC_SILO
        roster.passiveGenerators.any { it.unitId == buildingTypeId } -> AiPlacementRole.ECONOMY_GENERATOR
        else -> AiPlacementRole.GENERAL_BUILDING
    }

    private fun nearestHostileSpawn(
        context: AiMatchContext,
        observation: PlayerObservation,
        reference: Position,
    ): Position? {
        var best: Position? = null
        var bestDistSq = Double.POSITIVE_INFINITY
        for (pt in AiActiveHostileAnchors.activeHostileAnchors(context, observation)) {
            val dx = pt.x - reference.x
            val dy = pt.y - reference.y
            val d2 = dx * dx + dy * dy
            if (d2 < bestDistSq) {
                bestDistSq = d2
                best = pt
            }
        }
        return best
    }

    private fun unitDirectionOrZero(from: Position, to: Position?): Pair<Double, Double> {
        if (to == null) return 0.0 to 0.0
        val dx = to.x - from.x
        val dy = to.y - from.y
        val len = hypot(dx, dy)
        return if (len > 1e-6) (dx / len) to (dy / len) else 0.0 to 0.0
    }

    private fun unitDirectionOrDefault(
        from: Position,
        to: Position?,
        defaultX: Double,
        defaultY: Double,
    ): Pair<Double, Double> {
        val (dx, dy) = unitDirectionOrZero(from, to)
        return if (dx == 0.0 && dy == 0.0) defaultX to defaultY else dx to dy
    }

    companion object {
        private val DX = intArrayOf(1, -1, 0, 0)
        private val DY = intArrayOf(0, 0, 1, -1)

        internal fun packCell(col: Int, row: Int): Long =
            (col.toLong() shl 32) xor (row.toLong() and 0xffffffffL)
    }
}
