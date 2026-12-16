package com.rustedwarfare.reforge.client.overlay
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Tactical blueprint ghosts, footprint/planning wireframes, range circles, command queues, and
 * map boundary fence renderer extracted from [BattlefieldOverlayRenderer].
 */
internal object BattlefieldTacticalOverlayRenderer {
    fun filterRangeCircleUnits(
        selectedUnits: List<UnitObservation>,
        primaryUnitId: String?,
    ): List<UnitObservation> {
        if (selectedUnits.isEmpty()) return emptyList()
        if (selectedUnits.size <= BattlefieldOverlayRenderer.MAX_MULTI_SELECT_RANGE_CIRCLES) return selectedUnits
        val primary = selectedUnits.firstOrNull { it.unitId == primaryUnitId } ?: selectedUnits.first()
        return listOf(primary)
    }

    fun drawOutOfBoundsVoidAndMapFogBase(
        shapes: ShapeRenderer,
        projection: MapProjection,
    ) {
        val area = projection.mapArea
        val mx0 = projection.x(0.0)
        val mx1 = projection.x(projection.worldWidth)
        val myBottom = projection.y(projection.worldHeight)
        val myTop = projection.y(0.0)

        shapes.begin(ShapeRenderer.ShapeType.Filled)
        shapes.setColor(0.078f, 0.094f, 0.106f, 1f)
        shapes.rect(area.left.toFloat(), area.bottom.toFloat(), area.width.toFloat(), area.height.toFloat())
        val mapW = (mx1 - mx0).coerceAtLeast(0f)
        val mapH = (myTop - myBottom).coerceAtLeast(0f)
        if (mapW > 0f && mapH > 0f) {
            shapes.setColor(0.027f, 0.035f, 0.043f, 1f)
            shapes.rect(mx0, myBottom, mapW, mapH)
        }
        shapes.end()
    }

    fun drawConstructionGhosts(
        batch: SpriteBatch,
        session: SandboxSession,
        projection: MapProjection,
        activePreview: ConstructionPreview?,
        spriteProvider: (String) -> TextureRegion?,
        stampPreview: BlueprintStampPreview? = null,
        rebuildMode: Boolean = false,
        ghostDrawer: BuildingGhostBatchDrawer? = null,
        linePreviews: List<ConstructionPreview> = emptyList(),
    ) {
        val obs = session.observation
        val blueprints = obs.constructionBlueprints
        val ruins = obs.destroyedBuildings
        val hasLine = linePreviews.isNotEmpty()
        val showQueuedGhosts = activePreview != null || hasLine || session.hasSelectedQueuedBuildTasks()
        val ghosts = if (showQueuedGhosts) session.queuedBuildGhostViews() else emptyList()
        if (ghosts.isEmpty() && blueprints.isEmpty() && ruins.isEmpty() && stampPreview == null && !hasLine) return

        val origPacked = batch.packedColor
        val selectedBpId = session.selectedBlueprintId

        fun drawFallbackBody(
            typeId: String,
            pos: Position,
            tint: BuildingGhostProjection.GhostTint,
            fallbackRadius: Double,
        ) {
            val region = spriteProvider(typeId) ?: return
            val halfSpan = (fallbackRadius * projection.scale).toFloat().coerceAtLeast(8f)
            val gx = projection.x(pos.x) - halfSpan
            val gy = projection.y(pos.y) - halfSpan
            batch.setColor(tint.r, tint.g, tint.b, tint.a)
            batch.draw(region, gx, gy, halfSpan * 2f, halfSpan * 2f)
        }

        try {
            // 1. Destroyed own building ruins (subtle muted normally, bright amber highlight in R rebuild mode).
            if (ruins.isNotEmpty()) {
                val tint = if (rebuildMode) BuildingGhostProjection.RUIN_REBUILD_TINT else BuildingGhostProjection.RUIN_NORMAL_TINT
                for (i in 0 until ruins.size) {
                    val wreck = ruins[i]
                    if (wreck.ownerPlayerId != obs.playerId) continue
                    val drawn = ghostDrawer?.drawGhost(wreck.typeId, wreck.position, wreck.ownerPlayerId, tint) == true
                    if (!drawn) {
                        drawFallbackBody(wreck.typeId, wreck.position, tint, session.unitDisplayRadius(wreck.typeId))
                    }
                }
            }

            // 2. Always-visible own pending construction blueprints.
            if (blueprints.isNotEmpty()) {
                for (i in 0 until blueprints.size) {
                    val bp = blueprints[i]
                    if (bp.ownerPlayerId != obs.playerId) continue
                    val isSel = bp.blueprintId == selectedBpId
                    val tint = if (isSel) {
                        BuildingGhostProjection.BLUEPRINT_SELECTED_TINT
                    } else {
                        BuildingGhostProjection.BLUEPRINT_UNSELECTED_TINT
                    }
                    val drawn = ghostDrawer?.drawGhost(bp.desiredTypeId, bp.position, bp.ownerPlayerId, tint) == true ||
                        (bp.rootTypeId != bp.desiredTypeId && ghostDrawer?.drawGhost(bp.rootTypeId, bp.position, bp.ownerPlayerId, tint) == true)
                    if (!drawn) {
                        val fallbackType = if (spriteProvider(bp.desiredTypeId) != null) bp.desiredTypeId else bp.rootTypeId
                        drawFallbackBody(fallbackType, bp.position, tint, session.unitDisplayRadius(bp.desiredTypeId))
                    }
                }
            }

            // 3. Legacy queued builder ghosts (skip blueprint-backed tasks already rendered in pass 2).
            for (i in 0 until ghosts.size) {
                val ghost = ghosts[i]
                if (ghost.blueprintId != null) continue
                val tint = BuildingGhostProjection.QUEUED_GHOST_TINT
                val drawn = ghostDrawer?.drawGhost(ghost.buildingTypeId, ghost.position, obs.playerId, tint) == true
                if (!drawn) {
                    drawFallbackBody(ghost.buildingTypeId, ghost.position, tint, ghost.displayRadius)
                }
            }

            // 4. Composite blueprint stamp preview (C copy-paste tool).
            if (stampPreview != null) {
                val items = stampPreview.items
                for (i in 0 until items.size) {
                    val item = items[i]
                    val tint = BuildingGhostProjection.tintForPlacementState(item.state)
                    val drawn = ghostDrawer?.drawGhost(item.effectiveTypeId, item.position, obs.playerId, tint) == true ||
                        (item.desiredTypeId != item.effectiveTypeId && ghostDrawer?.drawGhost(item.desiredTypeId, item.position, obs.playerId, tint) == true)
                    if (!drawn) {
                        val fallbackType = if (spriteProvider(item.effectiveTypeId) != null) item.effectiveTypeId else item.desiredTypeId
                        drawFallbackBody(fallbackType, item.position, tint, session.unitDisplayRadius(item.effectiveTypeId))
                    }
                }
            }

            // 5. Touch line placement multi-building ghosts.
            if (hasLine) {
                for (i in 0 until linePreviews.size) {
                    val item = linePreviews[i]
                    val tint = BuildingGhostProjection.tintForPlacementState(item.state)
                    val drawn = ghostDrawer?.drawGhost(item.typeId, item.position, obs.playerId, tint) == true
                    if (!drawn) {
                        drawFallbackBody(item.typeId, item.position, tint, session.unitDisplayRadius(item.typeId))
                    }
                }
            }
        } finally {
            ghostDrawer?.end()
            batch.packedColor = origPacked
        }
    }

    fun drawTacticalWireframes(
        shapes: ShapeRenderer,
        session: SandboxSession,
        projection: MapProjection,
        constructionPreview: ConstructionPreview?,
        theme: UiTheme,
        stampPreview: BlueprintStampPreview? = null,
        rebuildMode: Boolean = false,
        blueprintDragBox: Pair<Position, Position>? = null,
        blueprintDragBoxKind: BlueprintDragBoxKind? = null,
        linePreviews: List<ConstructionPreview> = emptyList(),
    ) {
        val gl = Gdx.gl
        gl?.glEnable(GL20.GL_BLEND)
        gl?.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)

        val colors = theme.colors
        val outGame = theme.outGame
        drawMapBoundaryFence(shapes, projection, colors.rust)

        val frame = session.frame
        val obs = frame.observation
        val unitsById = frame.unitsById
        val selectedSet = session.selectedIds
        val primaryId = session.selectedId
        val selectedBpId = session.selectedBlueprintId
        val tw = obs.tileWidth.coerceAtLeast(1).toDouble()
        val th = obs.tileHeight.coerceAtLeast(1).toDouble()
        val cellDrawW = (tw * projection.scale).toFloat()
        val cellDrawH = (th * projection.scale).toFloat()

        // 1. Destroyed building ruins wireframe aligned to true building footprint.
        val ruins = obs.destroyedBuildings
        if (ruins.isNotEmpty()) {
            for (i in 0 until ruins.size) {
                val wreck = ruins[i]
                if (wreck.ownerPlayerId != obs.playerId) continue
                val rect = BuildingGhostProjection.footprintRect(
                    observation = obs,
                    definition = session.unitDefinitionForView(wreck.typeId),
                    worldPos = wreck.position,
                    projection = projection,
                    fallbackRadius = session.unitDisplayRadius(wreck.typeId),
                )
                if (rebuildMode) {
                    shapes.setColor(1.0f, 0.78f, 0.28f, 0.92f)
                    shapes.rect(rect.x, rect.y, rect.width, rect.height)
                    shapes.setColor(1.0f, 0.92f, 0.62f, 0.88f)
                    shapes.rect(rect.x - 2f, rect.y - 2f, rect.width + 4f, rect.height + 4f)
                    val cross = (minOf(rect.width, rect.height) * 0.22f).coerceIn(4f, 10f)
                    shapes.line(rect.centerX - cross, rect.centerY, rect.centerX + cross, rect.centerY)
                    shapes.line(rect.centerX, rect.centerY - cross, rect.centerX, rect.centerY + cross)
                } else {
                    shapes.setColor(0.70f, 0.58f, 0.40f, 0.28f)
                    shapes.rect(rect.x, rect.y, rect.width, rect.height)
                }
            }
        }

        // 2. Pending construction blueprints: footprint borders, corner brackets, upgrade chevron & builder lines.
        val blueprints = obs.constructionBlueprints
        if (blueprints.isNotEmpty()) {
            val hasSelectedBuilder = selectedSet.any { id ->
                val u = unitsById[id]
                u != null && u.alive && u.ownerPlayerId == obs.playerId && session.isBuilderType(u.typeId)
            }
            var buildersByBp: HashMap<String, ArrayList<UnitObservation>>? = null
            if (selectedBpId != null || hasSelectedBuilder) {
                val map = HashMap<String, ArrayList<UnitObservation>>(blueprints.size * 2)
                val allUnits = obs.units
                for (ui in 0 until allUnits.size) {
                    val u = allUnits[ui]
                    if (!u.alive || u.ownerPlayerId != obs.playerId) continue
                    val tasks = u.tasks
                    if (tasks.isEmpty()) continue
                    var seenSingleBp: String? = null
                    for (ti in 0 until tasks.size) {
                        val bpId = tasks[ti].blueprintId ?: continue
                        if (bpId == seenSingleBp) continue
                        if (seenSingleBp == null) seenSingleBp = bpId
                        val list = map.getOrPut(bpId) { ArrayList(2) }
                        if (u !in list) list.add(u)
                    }
                }
                buildersByBp = map
            }
            for (i in 0 until blueprints.size) {
                val bp = blueprints[i]
                if (bp.ownerPlayerId != obs.playerId) continue
                val rect = BuildingGhostProjection.footprintRect(
                    observation = obs,
                    definition = session.unitDefinitionForView(bp.desiredTypeId) ?: session.unitDefinitionForView(bp.rootTypeId),
                    worldPos = bp.position,
                    projection = projection,
                    fallbackRadius = session.unitDisplayRadius(bp.desiredTypeId),
                )
                val x0 = rect.x
                val y0 = rect.y
                val x1 = rect.x + rect.width
                val y1 = rect.y + rect.height
                val cx = rect.centerX
                val cy = rect.centerY
                val isSel = bp.blueprintId == selectedBpId
                val isUpgraded = bp.desiredTypeId != bp.rootTypeId

                if (isSel) {
                    shapes.setColor(0.95f, 0.98f, 1.0f, 0.96f)
                    shapes.rect(x0 - 2f, y0 - 2f, rect.width + 4f, rect.height + 4f)
                    shapes.setColor(colors.rust.r, colors.rust.g, colors.rust.b, 0.96f)
                    shapes.rect(x0, y0, rect.width, rect.height)
                } else {
                    shapes.setColor(0.32f, 0.86f, 1.0f, 0.82f)
                    shapes.rect(x0, y0, rect.width, rect.height)
                }
                val arm = (minOf(rect.width, rect.height) * 0.22f).coerceIn(3f, 8f)
                shapes.setColor(0.72f, 0.96f, 1.0f, 0.92f)
                shapes.line(x0, y0, x0 + arm, y0)
                shapes.line(x0, y0, x0, y0 + arm)
                shapes.line(x1, y0, x1 - arm, y0)
                shapes.line(x1, y0, x1, y0 + arm)
                shapes.line(x0, y1, x0 + arm, y1)
                shapes.line(x0, y1, x0, y1 - arm)
                shapes.line(x1, y1, x1 - arm, y1)
                shapes.line(x1, y1, x1, y1 - arm)

                if (isUpgraded) {
                    val bx = x1 - 6f
                    val by = y1 - 6f
                    val chev = 4f
                    shapes.setColor(1.0f, 0.78f, 0.22f, 0.98f)
                    shapes.line(bx - chev, by - 1f, bx, by + chev - 1f)
                    shapes.line(bx, by + chev - 1f, bx + chev, by - 1f)
                    shapes.line(bx - chev, by - 5f, bx, by + chev - 5f)
                    shapes.line(bx, by + chev - 5f, bx + chev, by - 5f)
                }

                if (isSel || hasSelectedBuilder) {
                    val assigned = buildersByBp?.get(bp.blueprintId)
                    if (assigned != null) {
                        for (ai in 0 until assigned.size) {
                            val u = assigned[ai]
                            if (!isSel && u.unitId !in selectedSet) continue
                            shapes.setColor(colors.amber.r, colors.amber.g, colors.amber.b, if (isSel) 0.92f else 0.72f)
                            drawDashedLine(shapes, projection.x(u.position.x), projection.y(u.position.y), cx, cy, dashPx = 6f, gapPx = 4f)
                        }
                    }
                }
            }
        }

        // 3. Composite blueprint stamp footprint preview.
        if (stampPreview != null) {
            val items = stampPreview.items
            for (i in 0 until items.size) {
                val item = items[i]
                when (item.state) {
                    PlacementState.CLEAR -> shapes.setColor(0.35f, 0.96f, 0.45f, 0.92f)
                    PlacementState.UNEXPLORED -> shapes.setColor(1.0f, 0.82f, 0.30f, 0.92f)
                    PlacementState.BLOCKED -> shapes.setColor(1.0f, 0.30f, 0.30f, 0.94f)
                }
                for ((col, row) in item.cells) {
                    shapes.rect(projection.x(col * tw), projection.y((row + 1) * th), cellDrawW, cellDrawH)
                }
            }
        }

        // 3b. Touch line placement footprint cells.
        if (linePreviews.isNotEmpty()) {
            for (i in 0 until linePreviews.size) {
                val item = linePreviews[i]
                when (item.state) {
                    PlacementState.CLEAR -> shapes.setColor(0.35f, 0.96f, 0.45f, 0.92f)
                    PlacementState.UNEXPLORED -> shapes.setColor(1.0f, 0.82f, 0.30f, 0.92f)
                    PlacementState.BLOCKED -> shapes.setColor(1.0f, 0.30f, 0.30f, 0.94f)
                }
                for ((col, row) in item.cells) {
                    shapes.rect(projection.x(col * tw), projection.y((row + 1) * th), cellDrawW, cellDrawH)
                }
            }
        }

        // 4. Planning drag box (cancel red, copy cyan, rebuild amber).
        if (blueprintDragBox != null && blueprintDragBoxKind != null) {
            val x1 = projection.x(blueprintDragBox.first.x)
            val x2 = projection.x(blueprintDragBox.second.x)
            val y1 = projection.y(blueprintDragBox.first.y)
            val y2 = projection.y(blueprintDragBox.second.y)
            val rx = minOf(x1, x2)
            val ry = minOf(y1, y2)
            val rw = abs(x1 - x2)
            val rh = abs(y1 - y2)
            when (blueprintDragBoxKind) {
                BlueprintDragBoxKind.CANCEL_AREA -> {
                    shapes.setColor(0.98f, 0.28f, 0.26f, 0.95f)
                    shapes.rect(rx, ry, rw, rh)
                    shapes.setColor(1.0f, 0.56f, 0.48f, 0.80f)
                    shapes.rect(rx + 1f, ry + 1f, (rw - 2f).coerceAtLeast(0f), (rh - 2f).coerceAtLeast(0f))
                }
                BlueprintDragBoxKind.COPY_AREA -> {
                    shapes.setColor(0.32f, 0.90f, 1.0f, 0.95f)
                    shapes.rect(rx, ry, rw, rh)
                }
                BlueprintDragBoxKind.REBUILD_AREA -> {
                    shapes.setColor(1.0f, 0.78f, 0.28f, 0.95f)
                    shapes.rect(rx, ry, rw, rh)
                }
            }
        }

        val showQueuedGhosts = constructionPreview != null || session.hasSelectedQueuedBuildTasks()
        if (showQueuedGhosts) {
            val ghosts = session.queuedBuildGhostViews().filter { it.blueprintId == null }
            if (ghosts.isNotEmpty()) {
                val byBuilder = ghosts.groupBy { it.builderUnitId }
                for ((builderId, list) in byBuilder) {
                    var prevPos = list.first().builderPosition
                    val isSelectedBuilder = builderId in selectedSet
                    for (gi in 0 until list.size) {
                        val ghost = list[gi]
                        val rect = BuildingGhostProjection.footprintRect(
                            observation = obs,
                            definition = session.unitDefinitionForView(ghost.buildingTypeId),
                            worldPos = ghost.position,
                            projection = projection,
                            fallbackRadius = ghost.displayRadius,
                        )
                        shapes.setColor(0.32f, 0.92f, 0.76f, 0.72f)
                        shapes.rect(rect.x, rect.y, rect.width, rect.height)
                        if (!isSelectedBuilder) {
                            shapes.setColor(colors.amber.r, colors.amber.g, colors.amber.b, 0.65f)
                            shapes.line(projection.x(prevPos.x), projection.y(prevPos.y), rect.centerX, rect.centerY)
                        }
                        prevPos = ghost.position
                    }
                }
            }
        }

        drawConstructionPreviewRangeCircle(shapes, session, projection, constructionPreview, colors)
        BattlefieldEffectsOverlayRenderer.drawOrderRipples(shapes, session.activeOrderRipples(), projection, System.nanoTime())

        if (selectedSet.isEmpty()) return

        val selectedUnits = ArrayList<UnitObservation>(selectedSet.size)
        for (selId in selectedSet) {
            val u = unitsById[selId]
            if (u != null && u.alive) selectedUnits.add(u)
        }
        if (selectedUnits.isEmpty()) return

        drawSelectedUnitsRangeCircles(shapes, session, projection, obs.playerId, selectedUnits, primaryId, colors)

        val queues = obs.factoryQueues
        for (si in 0 until selectedUnits.size) {
            val unit = selectedUnits[si]
            if (unit.ownerPlayerId != obs.playerId) continue
            val isPrimary = unit.unitId == primaryId || selectedUnits.size == 1
            val lineAlpha = if (isPrimary) 0.90f else 0.40f
            val nodeRadius = if (isPrimary) 4.2f else 2.8f

            val tasks = unit.tasks
            if (tasks.isNotEmpty()) {
                var anchor = unit.position
                for (ti in 0 until tasks.size) {
                    val task = tasks[ti]
                    val dest = session.resolveTaskTargetPosition(task, unitsById) ?: continue
                    val ax = projection.x(anchor.x)
                    val ay = projection.y(anchor.y)
                    val dx = projection.x(dest.x)
                    val dy = projection.y(dest.y)
                    applyTaskColor(shapes, task.kind, colors, outGame, lineAlpha)
                    shapes.line(ax, ay, dx, dy)
                    shapes.circle(dx, dy, nodeRadius, 14)
                    anchor = dest
                }
            }

            var queueRally: Position? = null
            for (qi in 0 until queues.size) {
                val q = queues[qi]
                if (q.factoryId == unit.unitId) {
                    queueRally = q.rally
                    break
                }
            }
            val rally = queueRally ?: unit.factoryRally
            if (rally != null) {
                val fx = projection.x(unit.position.x)
                val fy = projection.y(unit.position.y)
                val rx = projection.x(rally.x)
                val ry = projection.y(rally.y)
                shapes.setColor(0.32f, 0.94f, 0.78f, if (isPrimary) 0.88f else 0.48f)
                drawDashedLine(shapes, fx, fy, rx, ry, dashPx = 8f, gapPx = 5f)
                shapes.circle(rx, ry, 5f, 16)
                shapes.line(rx - 4f, ry, rx + 4f, ry)
                shapes.line(rx, ry - 4f, rx, ry + 4f)
            }
        }
    }

    internal fun collectMinimapStrategicProjections(
        session: SandboxSession,
        constructionPreview: ConstructionPreview?,
    ): List<MinimapStrategicProjection> {
        val out = ArrayList<MinimapStrategicProjection>(4)
        val tileWidth = session.observation.tileWidth.coerceAtLeast(1)
        if (constructionPreview != null) {
            val def = session.unitDefinitionForView(constructionPreview.typeId)
            if (def != null) {
                out.addAll(
                    TacticalRangeClassifier.strategicMinimapProjections(
                        def = def,
                        center = constructionPreview.position,
                        tileWidth = tileWidth,
                        isPlacementPreview = true,
                    ),
                )
            }
        }
        val selectedSet = session.selectedIds
        if (selectedSet.isNotEmpty()) {
            val unitsById = session.frame.unitsById
            val selectedUnits = ArrayList<UnitObservation>(selectedSet.size)
            for (selId in selectedSet) {
                val u = unitsById[selId]
                if (u != null && u.alive) selectedUnits.add(u)
            }
            val rangeUnits = filterRangeCircleUnits(selectedUnits, session.selectedId)
            for (i in 0 until rangeUnits.size) {
                val unit = rangeUnits[i]
                val def = session.unitDefinitionForView(unit.typeId) ?: continue
                out.addAll(
                    TacticalRangeClassifier.strategicMinimapProjections(
                        def = def,
                        center = unit.position,
                        tileWidth = tileWidth,
                        isPlacementPreview = false,
                    ),
                )
            }
        }
        return out
    }

    private fun applySemanticRingColor(
        shapes: ShapeRenderer,
        kind: SemanticRangeKind,
        alpha: Float,
        blockedPreview: Boolean,
        isOwnUnit: Boolean,
        colors: UiThemeColors,
    ) {
        if (blockedPreview && kind != SemanticRangeKind.SIGHT_RECON) {
            shapes.setColor(colors.foe.r, colors.foe.g, colors.foe.b, alpha)
            return
        }
        if (!isOwnUnit && kind != SemanticRangeKind.SIGHT_RECON) {
            shapes.setColor(colors.foe.r, colors.foe.g, colors.foe.b, alpha)
            return
        }
        when (kind) {
            SemanticRangeKind.GROUND_GENERAL -> shapes.setColor(0.95f, 0.84f, 0.56f, alpha)
            SemanticRangeKind.AIR_ONLY -> shapes.setColor(0.30f, 0.82f, 1.00f, alpha)
            SemanticRangeKind.SEA_ASW_ONLY -> shapes.setColor(0.28f, 0.54f, 0.98f, alpha)
            SemanticRangeKind.SIGHT_RECON -> shapes.setColor(0.84f, 0.89f, 0.94f, alpha * 0.62f)
            SemanticRangeKind.REPAIR_SUPPORT -> shapes.setColor(0.42f, 0.88f, 0.96f, alpha)
        }
    }

    private fun drawSemanticRingList(
        shapes: ShapeRenderer,
        cx: Float,
        cy: Float,
        scale: Double,
        rings: List<SemanticRangeRing>,
        alpha: Float,
        blockedPreview: Boolean,
        isOwnUnit: Boolean,
        colors: UiThemeColors,
        segments: Int,
    ) {
        for (i in 0 until rings.size) {
            val ring = rings[i]
            val maxPx = (ring.maxRadiusWorld * scale).toFloat()
            if (maxPx <= 1f) continue
            applySemanticRingColor(shapes, ring.kind, alpha, blockedPreview, isOwnUnit, colors)
            if (ring.dashed) {
                drawDashedCircle(shapes, cx, cy, maxPx, 7f, 6f, twoSegmentArc = false)
            } else {
                shapes.circle(cx, cy, maxPx, segments)
            }
            if (ring.minRadiusWorld > 0.0) {
                val minPx = (ring.minRadiusWorld * scale).toFloat()
                if (minPx > 1f) {
                    shapes.setColor(colors.amber.r, colors.amber.g, colors.amber.b, alpha * 0.82f)
                    drawDashedCircle(shapes, cx, cy, minPx, 7f, 5f, twoSegmentArc = false)
                }
            }
        }
    }

    private fun drawConstructionPreviewRangeCircle(
        shapes: ShapeRenderer,
        session: SandboxSession,
        projection: MapProjection,
        constructionPreview: ConstructionPreview?,
        colors: UiThemeColors,
    ) {
        if (constructionPreview == null) return
        val def = session.unitDefinitionForView(constructionPreview.typeId)
        val repairFallback = session.typeAttackOrRepairRange(constructionPreview.typeId)?.second
        val rings = if (def != null) {
            TacticalRangeClassifier.classifyRings(
                def = def,
                tileWidth = session.observation.tileWidth,
                isPlacementPreview = true,
                repairRangeWorld = repairFallback,
            )
        } else {
            val pair = session.typeAttackOrRepairRange(constructionPreview.typeId) ?: return
            if (pair.second <= 0.0) return
            listOf(SemanticRangeRing(SemanticRangeKind.GROUND_GENERAL, pair.second, minRadiusWorld = pair.first))
        }
        if (rings.isEmpty()) return
        val cx = projection.x(constructionPreview.position.x)
        val cy = projection.y(constructionPreview.position.y)
        drawSemanticRingList(
            shapes = shapes,
            cx = cx,
            cy = cy,
            scale = projection.scale,
            rings = rings,
            alpha = 0.76f,
            blockedPreview = constructionPreview.state == PlacementState.BLOCKED,
            isOwnUnit = true,
            colors = colors,
            segments = 112,
        )
    }

    private fun drawSelectedUnitsRangeCircles(
        shapes: ShapeRenderer,
        session: SandboxSession,
        projection: MapProjection,
        viewerPlayerId: String,
        selectedUnits: List<UnitObservation>,
        primaryId: String?,
        colors: UiThemeColors,
    ) {
        val rangeUnits = filterRangeCircleUnits(selectedUnits, primaryId)
        val tileWidth = session.observation.tileWidth
        for (ri in 0 until rangeUnits.size) {
            val unit = rangeUnits[ri]
            val def = session.unitDefinitionForView(unit.typeId)
            val fallbackPair = session.unitAttackRange(unit)
            val rings = if (def != null) {
                TacticalRangeClassifier.classifyRings(
                    def = def,
                    tileWidth = tileWidth,
                    isPlacementPreview = false,
                    repairRangeWorld = if (def.canAttackUnits) null else fallbackPair?.second,
                )
            } else if (fallbackPair != null && fallbackPair.second > 0.0) {
                listOf(SemanticRangeRing(SemanticRangeKind.GROUND_GENERAL, fallbackPair.second, minRadiusWorld = fallbackPair.first))
            } else {
                emptyList()
            }
            if (rings.isEmpty()) continue
            val isPrimary = unit.unitId == primaryId || rangeUnits.size == 1
            val isOwn = unit.ownerPlayerId == viewerPlayerId
            val ringAlpha = if (isPrimary) 0.58f else 0.30f
            val ux = projection.x(unit.position.x)
            val uy = projection.y(unit.position.y)
            drawSemanticRingList(
                shapes = shapes,
                cx = ux,
                cy = uy,
                scale = projection.scale,
                rings = rings,
                alpha = ringAlpha,
                blockedPreview = false,
                isOwnUnit = isOwn,
                colors = colors,
                segments = 96,
            )
        }
    }

    private fun applyTaskColor(
        shapes: ShapeRenderer,
        kind: UnitTaskKind,
        colors: UiThemeColors,
        outGame: UiThemeOutGameColors,
        alpha: Float,
    ) {
        when (kind) {
            UnitTaskKind.MOVE -> shapes.setColor(0.24f, 0.90f, 0.74f, alpha)
            UnitTaskKind.ATTACK_MOVE -> shapes.setColor(colors.rust.r, colors.rust.g, colors.rust.b, alpha)
            UnitTaskKind.ATTACK -> shapes.setColor(colors.foe.r, colors.foe.g, colors.foe.b, alpha)
            UnitTaskKind.PATROL -> shapes.setColor(0.30f, 0.66f, 0.98f, alpha)
            UnitTaskKind.RALLY_WAIT -> shapes.setColor(0.95f, 0.78f, 0.24f, alpha)
            UnitTaskKind.GUARD -> shapes.setColor(outGame.ally.r, outGame.ally.g, outGame.ally.b, alpha)
            UnitTaskKind.BUILD,
            UnitTaskKind.CONSTRUCT,
            UnitTaskKind.RECLAIM,
            -> shapes.setColor(colors.amber.r, colors.amber.g, colors.amber.b, alpha)
            UnitTaskKind.LOAD_INTO,
            UnitTaskKind.LOAD_UP,
            UnitTaskKind.UNLOAD,
            -> shapes.setColor(colors.bone.r, colors.bone.g, colors.bone.b, alpha)
        }
    }

    private fun drawMapBoundaryFence(shapes: ShapeRenderer, projection: MapProjection, cornerAccent: Color) {
        val x0 = projection.x(0.0)
        val x1 = projection.x(projection.worldWidth)
        val y0 = projection.y(projection.worldHeight)
        val y1 = projection.y(0.0)
        val w = x1 - x0
        val h = y1 - y0
        if (w <= 1f || h <= 1f) return

        shapes.setColor(0.38f, 0.44f, 0.49f, 0.85f)
        shapes.rect(x0, y0, w, h)
        shapes.setColor(0.22f, 0.27f, 0.31f, 0.65f)
        shapes.rect(x0 - 3f, y0 - 3f, w + 6f, h + 6f)

        val arm = 14f
        shapes.setColor(cornerAccent.r, cornerAccent.g, cornerAccent.b, 0.92f)
        shapes.line(x0 - 4f, y0 - 4f, x0 + arm, y0 - 4f)
        shapes.line(x0 - 4f, y0 - 4f, x0 - 4f, y0 + arm)
        shapes.line(x1 + 4f, y0 - 4f, x1 - arm, y0 - 4f)
        shapes.line(x1 + 4f, y0 - 4f, x1 + 4f, y0 + arm)
        shapes.line(x0 - 4f, y1 + 4f, x0 + arm, y1 + 4f)
        shapes.line(x0 - 4f, y1 + 4f, x0 - 4f, y1 - arm)
        shapes.line(x1 + 4f, y1 + 4f, x1 - arm, y1 + 4f)
        shapes.line(x1 + 4f, y1 + 4f, x1 + 4f, y1 - arm)

        shapes.setColor(0.46f, 0.52f, 0.58f, 0.55f)
        var wx = 200.0
        while (wx < projection.worldWidth - 1.0) {
            val tx = projection.x(wx)
            shapes.line(tx, y0 - 4f, tx, y0)
            shapes.line(tx, y1, tx, y1 + 4f)
            wx += 200.0
        }
        var wy = 200.0
        while (wy < projection.worldHeight - 1.0) {
            val ty = projection.y(wy)
            shapes.line(x0 - 4f, ty, x0, ty)
            shapes.line(x1, ty, x1 + 4f, ty)
            wy += 200.0
        }
    }

    internal fun drawDashedLine(
        shapes: ShapeRenderer,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        dashPx: Float,
        gapPx: Float,
    ) {
        val dx = x1 - x0
        val dy = y1 - y0
        val total = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (total <= 1f) return
        val ux = dx / total
        val uy = dy / total
        val step = (dashPx + gapPx).coerceAtLeast(2f)
        var d = 0f
        while (d < total) {
            val end = minOf(d + dashPx, total)
            shapes.line(x0 + ux * d, y0 + uy * d, x0 + ux * end, y0 + uy * end)
            d += step
        }
    }

    internal fun drawDashedCircle(
        shapes: ShapeRenderer,
        cx: Float,
        cy: Float,
        radius: Float,
        dashArcPx: Float,
        gapArcPx: Float,
        twoSegmentArc: Boolean = false,
    ) {
        if (radius <= 1f) return
        val circumference = (2.0 * Math.PI * radius).toFloat()
        val stepPx = (dashArcPx + gapArcPx).coerceAtLeast(2f)
        val count = (circumference / stepPx).toInt().coerceIn(16, if (twoSegmentArc) 180 else 160)
        val period = (2.0 * Math.PI / count).toFloat()
        val dashAngle = period * (dashArcPx / stepPx)
        for (i in 0 until count) {
            val a0 = i * period
            val a1 = a0 + dashAngle
            val x0 = cx + cos(a0.toDouble()).toFloat() * radius
            val y0 = cy + sin(a0.toDouble()).toFloat() * radius
            val x1 = cx + cos(a1.toDouble()).toFloat() * radius
            val y1 = cy + sin(a1.toDouble()).toFloat() * radius
            if (twoSegmentArc) {
                val mid = (a0 + a1) * 0.5f
                val xm = cx + cos(mid.toDouble()).toFloat() * radius
                val ym = cy + sin(mid.toDouble()).toFloat() * radius
                shapes.line(x0, y0, xm, ym)
                shapes.line(xm, ym, x1, y1)
            } else {
                shapes.line(x0, y0, x1, y1)
            }
        }
    }
}
