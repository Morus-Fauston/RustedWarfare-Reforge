package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.content.BuildingFootprint
import com.rustedwarfare.reforge.core.content.BuildingProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.BlueprintRecruitmentScope
import com.rustedwarfare.reforge.core.sim.ConstructionBlueprint
import com.rustedwarfare.reforge.core.sim.ConstructionPlacement
import com.rustedwarfare.reforge.core.sim.ConstructionPreviewState
import com.rustedwarfare.reforge.core.sim.DestroyedBuildingRecord
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.round
import com.rustedwarfare.reforge.client.*

/** Single building entry relative to the anchor of a temporary [BlueprintStampTemplate] (`ENG-P024-008`). */
internal data class BlueprintStampEntry(
    val offsetX: Double,
    val offsetY: Double,
    val desiredTypeId: String,
)

/** Transient in-match composite blueprint template captured by the `C` area-copy tool (never persisted across matches). */
internal data class BlueprintStampTemplate(
    val entries: List<BlueprintStampEntry>,
)

/** Per-building preview state produced while hovering a [BlueprintStampTemplate] over the battlefield. */
internal data class BlueprintStampPreviewItem(
    val desiredTypeId: String,
    val effectiveTypeId: String,
    val position: Position,
    val state: PlacementState,
    val cells: List<Pair<Int, Int>>,
)

/** Complete live preview of a composite blueprint stamp at [anchor] under [forceBaseTier]. */
internal data class BlueprintStampPreview(
    val anchor: Position,
    val forceBaseTier: Boolean,
    val items: List<BlueprintStampPreviewItem>,
    val validCount: Int,
    val blockedCount: Int,
) {
    fun toPlacementRequests(): List<BlueprintPlacementRequest> =
        items.mapNotNull { item ->
            if (item.state == PlacementState.BLOCKED) null
            else BlueprintPlacementRequest(
                desiredTypeId = item.effectiveTypeId,
                target = item.position,
                recruitmentScope = BlueprintRecruitmentScope.GLOBAL_PLAN,
            )
        }
}

/**
 * Pure, zero-GL deep module owning data-driven blueprint lineage resolution, dynamic global build
 * catalog aggregation, hit-testing for own blueprints & destroyed ruins, area-copy template extraction,
 * composite stamp preview validation, and `Alt+Right` combat-selection disambiguation (`ENG-P024-008`).
 */
internal object BlueprintPlanningModel {

    private class LineageCache(
        val directlyBuildable: Set<String>,
        val reverseParents: Map<String, List<String>>,
        val rootByType: HashMap<String, String> = HashMap(),
    )

    private val lineageCacheByDefs = WeakHashMap<Map<String, UnitDefinition>, LineageCache>()

    private fun cacheFor(definitions: Map<String, UnitDefinition>): LineageCache {
        synchronized(lineageCacheByDefs) {
            lineageCacheByDefs[definitions]?.let { return it }
        }
        val directlyBuildable = HashSet<String>()
        for (def in definitions.values) {
            val builder = def.builder ?: continue
            for (targetId in builder.buildingTypeIds) {
                val targetDef = definitions[targetId] ?: continue
                if (targetDef.building != null && def.canConstruct(targetDef)) {
                    directlyBuildable.add(targetId)
                }
            }
        }
        val reverse = HashMap<String, MutableList<String>>()
        for (source in definitions.values) {
            if (source.building == null) continue
            val upgrades = source.upgrades ?: continue
            for (action in upgrades.actions) {
                if (action.completionCredits > 0L) continue
                val targetId = action.targetTypeId
                if (targetId == source.id) continue
                val target = definitions[targetId] ?: continue
                if (target.building == null) continue
                if (source.techLevel > target.techLevel) continue
                val list = reverse.getOrPut(targetId) { ArrayList(2) }
                if (source.id !in list) list.add(source.id)
            }
        }
        for (list in reverse.values) list.sort()
        val built = LineageCache(directlyBuildable, reverse)
        synchronized(lineageCacheByDefs) {
            lineageCacheByDefs[definitions]?.let { return it }
            lineageCacheByDefs[definitions] = built
            return built
        }
    }

    /**
     * Resolves the deepest directly-buildable T1 root building type for [desiredTypeId] purely from
     * loaded content definitions (zero hardcoded unit IDs, matching core `ConstructionBlueprintPool`).
     */
    fun resolveBaseTierTypeId(
        desiredTypeId: String,
        definitions: Map<String, UnitDefinition>,
    ): String {
        val target = definitions[desiredTypeId] ?: return desiredTypeId
        if (target.building == null) return desiredTypeId
        val cache = cacheFor(definitions)
        synchronized(cache) {
            cache.rootByType[desiredTypeId]?.let { return it }
        }
        val depthByNode = HashMap<String, Int>()
        val queue = ArrayDeque<String>()
        depthByNode[desiredTypeId] = 0
        queue.addLast(desiredTypeId)

        var bestRoot: String? = null
        var bestDepth = -1
        var bestTech = Int.MAX_VALUE
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val curDepth = depthByNode.getValue(cur)
            if (cur in cache.directlyBuildable) {
                val tech = definitions[cur]?.techLevel ?: Int.MAX_VALUE
                val better = bestRoot == null ||
                    curDepth > bestDepth ||
                    (curDepth == bestDepth && tech < bestTech) ||
                    (curDepth == bestDepth && tech == bestTech && cur < bestRoot)
                if (better) {
                    bestRoot = cur
                    bestDepth = curDepth
                    bestTech = tech
                }
            }
            val parents = cache.reverseParents[cur] ?: continue
            for (i in 0 until parents.size) {
                val parent = parents[i]
                if (parent !in depthByNode) {
                    depthByNode[parent] = curDepth + 1
                    queue.addLast(parent)
                }
            }
        }
        val resolved = bestRoot ?: desiredTypeId
        synchronized(cache) {
            cache.rootByType[desiredTypeId] = resolved
        }
        return resolved
    }

    /** Returns the effective placement type ID honoring [forceBaseTier]. */
    fun effectiveTypeId(
        desiredTypeId: String,
        forceBaseTier: Boolean,
        definitions: Map<String, UnitDefinition>,
    ): String = if (forceBaseTier) resolveBaseTierTypeId(desiredTypeId, definitions) else desiredTypeId

    /** True when [desiredTypeId] is an upgraded target whose base T1 predecessor differs from itself. */
    fun isUpgradedTargetType(
        desiredTypeId: String,
        definitions: Map<String, UnitDefinition>,
    ): Boolean = resolveBaseTierTypeId(desiredTypeId, definitions) != desiredTypeId

    /** True when [desiredTypeId] is a building that can be placed as a blueprint (directly or via T1 root + auto-upgrade). */
    fun isBlueprintPlaceableType(
        desiredTypeId: String,
        definitions: Map<String, UnitDefinition>,
    ): Boolean {
        val def = definitions[desiredTypeId] ?: return false
        if (def.building == null) return false
        val cache = cacheFor(definitions)
        val root = resolveBaseTierTypeId(desiredTypeId, definitions)
        return root in cache.directlyBuildable
    }

    /** True when the local player currently owns at least one alive, completed, controllable builder unit. */
    fun hasAliveBuilder(
        observation: PlayerObservation,
        localPlayerId: String,
        definitions: Map<String, UnitDefinition>,
    ): Boolean {
        val units = observation.units
        for (i in 0 until units.size) {
            val u = units[i]
            if (!u.alive || u.ownerPlayerId != localPlayerId || u.carriedBy != null || u.attachment != null) continue
            if (u.constructionProgress < 1f) continue
            val builder = definitions[u.typeId]?.builder ?: continue
            if (builder.buildingTypeIds.isNotEmpty()) return true
        }
        return false
    }

    /**
     * Dynamically aggregates the union of all building types constructible by the local player's
     * currently alive builders (`ENG-P024-008` / `ADR-020`, zero hardcoded unit IDs).
     */
    fun globalBuildCatalog(
        observation: PlayerObservation,
        localPlayerId: String,
        definitions: Map<String, UnitDefinition>,
        titleProvider: (String) -> String,
    ): List<ConstructionActionView> = globalBuildCatalog(observation.units, observation.forbiddenBuildTypes, localPlayerId, definitions, titleProvider)

    internal fun globalBuildCatalog(
        units: List<com.rustedwarfare.reforge.core.sim.UnitObservation>,
        forbidden: Set<String>,
        localPlayerId: String,
        definitions: Map<String, UnitDefinition>,
        titleProvider: (String) -> String,
    ): List<ConstructionActionView> {
        val unionIds = LinkedHashSet<String>()
        val options = mutableMapOf<String, com.rustedwarfare.reforge.core.sim.BuildGate?>()
        for (i in 0 until units.size) {
            val u = units[i]
            if (!u.alive || u.ownerPlayerId != localPlayerId || u.carriedBy != null || u.attachment != null) continue
            if (u.constructionProgress < 1f) continue
            val def = definitions[u.typeId] ?: continue
            val builder = def.builder ?: continue
            for (targetId in builder.buildingTypeIds) {
                val targetDef = definitions[targetId] ?: continue
                if (targetDef.building != null && def.canConstruct(targetDef)) {
                    val gate = u.buildGates[targetId]
                    if (gate?.visible == false || targetId in forbidden) continue
                    if (unionIds.add(targetId) || options[targetId]?.locked != null && gate?.locked == null) options[targetId] = gate
                }
            }
        }
        if (unionIds.isEmpty()) return emptyList()
        return unionIds.mapNotNull { typeId ->
            val def = definitions[typeId] ?: return@mapNotNull null
            val gate = options[typeId]
            val price = gate?.credits ?: def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 0L
            val label = titleProvider(typeId)
            ConstructionActionView(
                typeId = typeId,
                title = label,
                imagePath = def.imagePath,
                price = price,
                maximumHealth = def.durability?.maxHp ?: 0.0,
                rate = def.siteConstruction?.rate ?: def.construction?.rate ?: 0f,
                panelTitle = label, gate = gate,
            )
        }.sortedWith(compareBy<ConstructionActionView> { it.gate?.pos ?: 0.0 }.thenBy { it.price }.thenBy { it.typeId })
    }

    /** Hit-tests own pending blueprints at [worldPos] (footprint cell hit or display radius hit). */
    fun blueprintAt(
        observation: PlayerObservation,
        definitions: Map<String, UnitDefinition>,
        worldPos: Position,
        minWorldRadius: Double = 0.0,
    ): ConstructionBlueprint? {
        val bps = observation.constructionBlueprints
        if (bps.isEmpty() || !worldPos.x.isFinite() || !worldPos.y.isFinite()) return null
        val tw = observation.tileWidth.coerceAtLeast(1)
        val th = observation.tileHeight.coerceAtLeast(1)
        val wTiles = observation.mapWidthTiles
        val hTiles = observation.mapHeightTiles
        val clickCol = floor(worldPos.x / tw).toInt()
        val clickRow = floor(worldPos.y / th).toInt()

        var best: ConstructionBlueprint? = null
        var bestDistSq = Double.POSITIVE_INFINITY
        for (i in 0 until bps.size) {
            val bp = bps[i]
            if (bp.ownerPlayerId != observation.playerId) continue
            val def = definitions[bp.desiredTypeId] ?: definitions[bp.rootTypeId]
            val building = def?.building
            val radius = maxOf((def?.displayRadius ?: 20.0).coerceAtLeast(16.0), minWorldRadius)
            var hit = false
            if (building != null && wTiles > 0 && hTiles > 0) {
                val cells = try {
                    ConstructionPlacement.footprint(
                        wTiles, hTiles, tw, th, bp.position, building.footprint, building.anchor,
                    ).cells
                } catch (_: IllegalArgumentException) {
                    emptyList()
                }
                for (ci in 0 until cells.size) {
                    if (cells[ci].first == clickCol && cells[ci].second == clickRow) {
                        hit = true
                        break
                    }
                }
            }
            val dx = worldPos.x - bp.position.x
            val dy = worldPos.y - bp.position.y
            val distSq = dx * dx + dy * dy
            if (!hit && distSq <= radius * radius) {
                hit = true
            }
            if (hit && distSq < bestDistSq) {
                bestDistSq = distSq
                best = bp
            }
        }
        return best
    }

    /** Returns all own pending blueprints whose centers fall inside the world rectangle [a]..[b]. */
    fun blueprintsInBox(
        observation: PlayerObservation,
        a: Position,
        b: Position,
    ): List<ConstructionBlueprint> {
        val bps = observation.constructionBlueprints
        if (bps.isEmpty()) return emptyList()
        val minX = minOf(a.x, b.x)
        val maxX = maxOf(a.x, b.x)
        val minY = minOf(a.y, b.y)
        val maxY = maxOf(a.y, b.y)
        val out = ArrayList<ConstructionBlueprint>()
        for (i in 0 until bps.size) {
            val bp = bps[i]
            if (bp.ownerPlayerId == observation.playerId &&
                bp.position.x in minX..maxX &&
                bp.position.y in minY..maxY
            ) {
                out.add(bp)
            }
        }
        return out
    }

    /** Hit-tests own destroyed building wrecks at [worldPos]. */
    fun destroyedRuinAt(
        observation: PlayerObservation,
        definitions: Map<String, UnitDefinition>,
        worldPos: Position,
        minWorldRadius: Double = 0.0,
    ): DestroyedBuildingRecord? {
        val wrecks = observation.destroyedBuildings
        if (wrecks.isEmpty() || !worldPos.x.isFinite() || !worldPos.y.isFinite()) return null
        val tw = observation.tileWidth.coerceAtLeast(1)
        val th = observation.tileHeight.coerceAtLeast(1)
        val wTiles = observation.mapWidthTiles
        val hTiles = observation.mapHeightTiles
        val clickCol = floor(worldPos.x / tw).toInt()
        val clickRow = floor(worldPos.y / th).toInt()

        var best: DestroyedBuildingRecord? = null
        var bestDistSq = Double.POSITIVE_INFINITY
        for (i in 0 until wrecks.size) {
            val wreck = wrecks[i]
            if (wreck.ownerPlayerId != observation.playerId) continue
            val def = definitions[wreck.typeId]
            val building = def?.building
            val radius = maxOf((def?.displayRadius ?: 20.0).coerceAtLeast(18.0), minWorldRadius)
            var hit = false
            if (building != null && wTiles > 0 && hTiles > 0) {
                val cells = try {
                    ConstructionPlacement.footprint(
                        wTiles, hTiles, tw, th, wreck.position, building.footprint, building.anchor,
                    ).cells
                } catch (_: IllegalArgumentException) {
                    emptyList()
                }
                for (ci in 0 until cells.size) {
                    if (cells[ci].first == clickCol && cells[ci].second == clickRow) {
                        hit = true
                        break
                    }
                }
            }
            val dx = worldPos.x - wreck.position.x
            val dy = worldPos.y - wreck.position.y
            val distSq = dx * dx + dy * dy
            if (!hit && distSq <= radius * radius) hit = true
            if (hit && distSq < bestDistSq) {
                bestDistSq = distSq
                best = wreck
            }
        }
        return best
    }

    /** Returns all own destroyed building wrecks inside the world rectangle [a]..[b]. */
    fun destroyedRuinsInBox(
        observation: PlayerObservation,
        a: Position,
        b: Position,
    ): List<DestroyedBuildingRecord> {
        val wrecks = observation.destroyedBuildings
        if (wrecks.isEmpty()) return emptyList()
        val minX = minOf(a.x, b.x)
        val maxX = maxOf(a.x, b.x)
        val minY = minOf(a.y, b.y)
        val maxY = maxOf(a.y, b.y)
        val out = ArrayList<DestroyedBuildingRecord>()
        for (i in 0 until wrecks.size) {
            val w = wrecks[i]
            if (w.ownerPlayerId == observation.playerId &&
                w.position.x in minX..maxX &&
                w.position.y in minY..maxY
            ) {
                out.add(w)
            }
        }
        return out
    }

    /**
     * Extracts a temporary [BlueprintStampTemplate] from all own alive buildings and pending blueprints
     * inside `[a, b]`. Snaps the template anchor to the tile grid so repeated pasting preserves exact
     * relative grid spacing (`ENG-P024-008`).
     */
    fun extractBlueprintStamp(
        observation: PlayerObservation,
        localPlayerId: String,
        definitions: Map<String, UnitDefinition>,
        a: Position,
        b: Position,
    ): BlueprintStampTemplate? {
        val minX = minOf(a.x, b.x)
        val maxX = maxOf(a.x, b.x)
        val minY = minOf(a.y, b.y)
        val maxY = maxOf(a.y, b.y)
        val raw = ArrayList<Pair<Position, String>>()
        val seenKeys = HashSet<String>()

        fun addCandidate(pos: Position, typeId: String) {
            if (!isBlueprintPlaceableType(typeId, definitions)) return
            val key = "${round(pos.x).toLong()}:${round(pos.y).toLong()}"
            if (seenKeys.add(key)) {
                raw.add(pos to typeId)
            }
        }

        val units = observation.units
        for (i in 0 until units.size) {
            val u = units[i]
            if (!u.alive || u.ownerPlayerId != localPlayerId || u.attachment != null) continue
            if (u.position.x !in minX..maxX || u.position.y !in minY..maxY) continue
            if (definitions[u.typeId]?.building != null) {
                addCandidate(u.position, u.typeId)
            }
        }
        val bps = observation.constructionBlueprints
        for (i in 0 until bps.size) {
            val bp = bps[i]
            if (bp.ownerPlayerId != localPlayerId) continue
            if (bp.position.x !in minX..maxX || bp.position.y !in minY..maxY) continue
            addCandidate(bp.position, bp.desiredTypeId)
        }
        if (raw.isEmpty()) return null

        val tw = observation.tileWidth.coerceAtLeast(1).toDouble()
        val th = observation.tileHeight.coerceAtLeast(1).toDouble()
        var sumX = 0.0
        var sumY = 0.0
        for (i in 0 until raw.size) {
            sumX += raw[i].first.x
            sumY += raw[i].first.y
        }
        val meanX = sumX / raw.size
        val meanY = sumY / raw.size
        val anchorX = round(meanX / tw) * tw
        val anchorY = round(meanY / th) * th

        val entries = raw
            .sortedWith(compareBy<Pair<Position, String>> { it.first.y }.thenBy { it.first.x }.thenBy { it.second })
            .map { (pos, typeId) ->
                BlueprintStampEntry(
                    offsetX = pos.x - anchorX,
                    offsetY = pos.y - anchorY,
                    desiredTypeId = typeId,
                )
            }
        return BlueprintStampTemplate(entries)
    }

    /**
     * Evaluates every building in [template] anchored at [cursorWorld] using fog-safe
     * `observation.previewConstruction` plus intra-template self-overlap filtering.
     */
    fun previewBlueprintStamp(
        observation: PlayerObservation,
        definitions: Map<String, UnitDefinition>,
        template: BlueprintStampTemplate,
        cursorWorld: Position,
        forceBaseTier: Boolean,
    ): BlueprintStampPreview {
        val tw = observation.tileWidth.coerceAtLeast(1).toDouble()
        val th = observation.tileHeight.coerceAtLeast(1).toDouble()
        val anchorX = round(cursorWorld.x / tw) * tw
        val anchorY = round(cursorWorld.y / th) * th
        val anchor = Position(anchorX, anchorY)

        val occupiedCells = HashSet<Pair<Int, Int>>()
        val items = ArrayList<BlueprintStampPreviewItem>(template.entries.size)
        var validCount = 0
        var blockedCount = 0

        for (i in 0 until template.entries.size) {
            val entry = template.entries[i]
            val effType = effectiveTypeId(entry.desiredTypeId, forceBaseTier, definitions)
            val rawPos = Position(anchorX + entry.offsetX, anchorY + entry.offsetY)
            val corePreview = observation.previewConstruction(
                typeId = effType,
                order = rawPos,
                unitDefinitions = definitions,
                constructorUnitIds = emptySet(),
                checkQueuedSelfOverlap = true,
                replacingConstructorQueue = false,
            )
            if (corePreview == null) {
                blockedCount++
                items.add(
                    BlueprintStampPreviewItem(
                        desiredTypeId = entry.desiredTypeId,
                        effectiveTypeId = effType,
                        position = rawPos,
                        state = PlacementState.BLOCKED,
                        cells = emptyList(),
                    ),
                )
                continue
            }
            var state = when (corePreview.state) {
                ConstructionPreviewState.CLEAR -> PlacementState.CLEAR
                ConstructionPreviewState.BLOCKED -> PlacementState.BLOCKED
                ConstructionPreviewState.UNEXPLORED -> PlacementState.UNEXPLORED
            }
            if (state != PlacementState.BLOCKED) {
                var overlapsBatch = false
                for (ci in 0 until corePreview.cells.size) {
                    if (corePreview.cells[ci] in occupiedCells) {
                        overlapsBatch = true
                        break
                    }
                }
                if (overlapsBatch) {
                    state = PlacementState.BLOCKED
                } else {
                    occupiedCells.addAll(corePreview.cells)
                }
            }
            if (state == PlacementState.BLOCKED) blockedCount++ else validCount++
            items.add(
                BlueprintStampPreviewItem(
                    desiredTypeId = entry.desiredTypeId,
                    effectiveTypeId = effType,
                    position = corePreview.position,
                    state = state,
                    cells = corePreview.cells,
                ),
            )
        }
        return BlueprintStampPreview(
            anchor = anchor,
            forceBaseTier = forceBaseTier,
            items = items,
            validCount = validCount,
            blockedCount = blockedCount,
        )
    }

    /** Computes footprint cells for rendering a placed blueprint or destroyed building wreck. */
    fun buildingFootprintCells(
        observation: PlayerObservation,
        definitions: Map<String, UnitDefinition>,
        typeId: String,
        position: Position,
    ): List<Pair<Int, Int>> {
        val wTiles = observation.mapWidthTiles
        val hTiles = observation.mapHeightTiles
        val tw = observation.tileWidth
        val th = observation.tileHeight
        if (wTiles <= 0 || hTiles <= 0 || tw <= 0 || th <= 0) return emptyList()
        val building = definitions[typeId]?.building ?: BuildingProfile(BuildingFootprint(0, 0, 0, 0))
        return try {
            ConstructionPlacement.footprint(
                wTiles, hTiles, tw, th, position, building.placementFootprint, building.anchor,
            ).cells
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    /**
     * Disambiguation guard for `Alt + Right-Click` single click (`ENG-P024-008` / Spec §3):
     * returns `true` when selection is empty or contains ONLY own builder units (safe for instant
     * single-click blueprint cancel); returns `false` when combat/non-builder units are selected so
     * Phase VII SP `Alt + Right-Click` cohort formation escort remains completely intact.
     */
    fun isEmptyOrBuildersOnly(
        selectedIds: Set<String>,
        unitsById: Map<String, com.rustedwarfare.reforge.core.sim.UnitObservation>,
        localPlayerId: String,
        definitions: Map<String, UnitDefinition>,
    ): Boolean {
        if (selectedIds.isEmpty()) return true
        for (id in selectedIds) {
            val u = unitsById[id] ?: return false
            if (!u.alive || u.ownerPlayerId != localPlayerId) return false
            val def = definitions[u.typeId] ?: return false
            if (def.builder == null || def.building != null) return false
        }
        return true
    }

    /** Finds the best own mobile builder/reclaimer able to reclaim [targetUnitId] when pressing `Delete`/`Backspace`. */
    fun findBestReclaimBuilderForBuilding(
        observation: PlayerObservation,
        localPlayerId: String,
        selectedIds: Set<String>,
        targetUnitId: String,
        targetPos: Position,
        definitions: Map<String, UnitDefinition>,
    ): String? {
        var bestSelectedIdle: String? = null
        var bestSelectedIdleDist = Double.POSITIVE_INFINITY
        var bestSelectedAny: String? = null
        var bestSelectedAnyDist = Double.POSITIVE_INFINITY
        var bestGlobalIdle: String? = null
        var bestGlobalIdleDist = Double.POSITIVE_INFINITY
        var bestGlobalAny: String? = null
        var bestGlobalAnyDist = Double.POSITIVE_INFINITY

        val units = observation.units
        for (i in 0 until units.size) {
            val u = units[i]
            if (u.unitId == targetUnitId) continue
            if (!u.alive || u.ownerPlayerId != localPlayerId || u.carriedBy != null || u.attachment != null) continue
            if (u.constructionProgress < 1f) continue
            val def = definitions[u.typeId] ?: continue
            if (def.building != null || def.movement.type == com.rustedwarfare.reforge.core.content.MovementType.NONE) continue
            val authored = def.authoredMaintenance
            val canReclaim = if (authored != null) {
                authored.canReclaim
            } else {
                def.builder != null || def.maintenance != null
            }
            if (!canReclaim) continue
            val dist = hypot(u.position.x - targetPos.x, u.position.y - targetPos.y)
            val idle = u.tasks.isEmpty() && u.moveTarget == null && !u.holdPosition && u.constructionTargetId == null
            val inSel = u.unitId in selectedIds
            if (inSel) {
                if (idle && dist < bestSelectedIdleDist) {
                    bestSelectedIdleDist = dist
                    bestSelectedIdle = u.unitId
                }
                if (dist < bestSelectedAnyDist) {
                    bestSelectedAnyDist = dist
                    bestSelectedAny = u.unitId
                }
            }
            if (idle && dist < bestGlobalIdleDist) {
                bestGlobalIdleDist = dist
                bestGlobalIdle = u.unitId
            }
            if (dist < bestGlobalAnyDist) {
                bestGlobalAnyDist = dist
                bestGlobalAny = u.unitId
            }
        }
        return bestSelectedIdle ?: bestSelectedAny ?: bestGlobalIdle ?: bestGlobalAny
    }
}
