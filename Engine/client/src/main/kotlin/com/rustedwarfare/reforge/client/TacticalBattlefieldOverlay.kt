package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

data class QueuedBuildGhostView(
    val builderUnitId: String,
    val builderPosition: Position,
    val queueIndex: Int,
    val buildingTypeId: String,
    val position: Position,
    val displayRadius: Double,
)

/**
 * Dedicated battlefield tactical wireframe, camera overscroll fence, and Shift-queued construction
 * ghost renderer (`ENG-P018-007` & Phase VIII Spec §3.2–§3.3).
 *
 * Extracted outside `SandboxGraphics` unit sprite/turret/wreckage drawing blocks to preserve 100%
 * write-domain isolation with parallel branch `ENG-P019`.
 */
internal object TacticalBattlefieldOverlay {
    const val MAX_MULTI_SELECT_RANGE_CIRCLES: Int = 6
    const val QUEUED_GHOST_ALPHA: Float = 0.38f

    /**
     * Enforces Q18 anti-screen-clutter rule:
     * - `1..6` selected units -> returns ALL selected units;
     * - `> 6` selected units -> returns ONLY the primary selected unit (or first if primary missing).
     */
    fun filterRangeCircleUnits(
        selectedUnits: List<UnitObservation>,
        primaryUnitId: String?,
    ): List<UnitObservation> {
        if (selectedUnits.isEmpty()) return emptyList()
        if (selectedUnits.size <= MAX_MULTI_SELECT_RANGE_CIRCLES) return selectedUnits
        val primary = selectedUnits.firstOrNull { it.unitId == primaryUnitId } ?: selectedUnits.first()
        return listOf(primary)
    }

    /**
     * Fills the out-of-bounds camera overscroll void with dark cold charcoal (`#14181B` / theme void)
     * and fills the map interior `[0..worldWidth, 0..worldHeight]` with deep pitch-black fog base
     * before `SandboxGraphics.drawTerrain` renders visible/explored tiles.
     */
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
        // Cold dark charcoal void outside physical map bounds
        shapes.setColor(0.078f, 0.094f, 0.106f, 1f)
        shapes.rect(area.left.toFloat(), area.bottom.toFloat(), area.width.toFloat(), area.height.toFloat())
        // Pitch-black fog base strictly inside [0..worldWidth, 0..worldHeight]
        val mapW = (mx1 - mx0).coerceAtLeast(0f)
        val mapH = (myTop - myBottom).coerceAtLeast(0f)
        if (mapW > 0f && mapH > 0f) {
            shapes.setColor(0.027f, 0.035f, 0.043f, 1f)
            shapes.rect(mx0, myBottom, mapW, mapH)
        }
        shapes.end()
    }

    /**
     * Draws `Shift`-queued construction building ghosts (`~0.38` alpha cyan-green tint + building sprite)
     * on the ground. Active cursor preview sprite is rendered by `SandboxGraphics.drawEntities`.
     */
    fun drawConstructionGhosts(
        batch: SpriteBatch,
        session: SandboxSession,
        projection: MapProjection,
        activePreview: ConstructionPreview?,
        spriteProvider: (String) -> TextureRegion?,
    ) {
        val showQueuedGhosts = activePreview != null || session.hasSelectedQueuedBuildTasks()
        val ghosts = if (showQueuedGhosts) session.queuedBuildGhostViews() else emptyList()
        if (ghosts.isEmpty()) return

        val origPacked = batch.packedColor
        for (ghost in ghosts) {
            val region = spriteProvider(ghost.buildingTypeId) ?: continue
            val halfSpan = (ghost.displayRadius * projection.scale).toFloat().coerceAtLeast(8f)
            val gx = projection.x(ghost.position.x) - halfSpan
            val gy = projection.y(ghost.position.y) - halfSpan
            batch.setColor(0.38f, 0.96f, 0.80f, QUEUED_GHOST_ALPHA)
            batch.draw(region, gx, gy, halfSpan * 2f, halfSpan * 2f)
        }
        batch.packedColor = origPacked
    }

    /**
     * Draws inside an active `ShapeRenderer(ShapeType.Line)` pass (with alpha blending enabled):
     * 1. Industrial boundary fence + corner brackets + ruler ticks along `[0..worldWidth, 0..worldHeight]`;
     * 2. Queued construction footprint outlines & builder-to-ghost yellow polylines;
     * 3. Active construction placement attack/repair range preview circles (including dashed min-range blind spot);
     * 4. Selected unit attack range circles (`<= 6` all selected, `> 6` primary only);
     * 5. Color-coded command-queue waypoint lines & nodes by [UnitTaskKind];
     * 6. Selected own factory dashed rally lines.
     */
    fun drawTacticalWireframes(
        shapes: ShapeRenderer,
        session: SandboxSession,
        projection: MapProjection,
        constructionPreview: ConstructionPreview?,
        theme: UiTheme,
    ) {
        val gl = Gdx.gl
        val wasBlend = gl?.glIsEnabled(GL20.GL_BLEND) ?: false
        gl?.glEnable(GL20.GL_BLEND)
        gl?.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)

        val colors = theme.colors
        val outGame = theme.outGame
        drawMapBoundaryFence(shapes, projection, colors.rust)

        val obs = session.observation
        val unitsById = obs.units.associateBy { it.unitId }
        val selectedSet = session.selectedIds
        val primaryId = session.selectedId

        // 1. Queued build ghost cell outlines & yellow construction chain when construction mode is open or builder selected
        val showQueuedGhosts = constructionPreview != null || session.hasSelectedQueuedBuildTasks()
        if (showQueuedGhosts) {
            val ghosts = session.queuedBuildGhostViews()
            val byBuilder = ghosts.groupBy { it.builderUnitId }
            for ((builderId, list) in byBuilder) {
                var prevPos = list.first().builderPosition
                val isSelectedBuilder = builderId in selectedSet
                for (ghost in list) {
                    val gx = projection.x(ghost.position.x)
                    val gy = projection.y(ghost.position.y)
                    val half = (ghost.displayRadius * projection.scale).toFloat().coerceAtLeast(6f)
                    shapes.setColor(0.32f, 0.92f, 0.76f, 0.72f)
                    shapes.rect(gx - half, gy - half, half * 2f, half * 2f)
                    // If builder is NOT already drawn by selected-unit task polylines below, connect builder -> ghosts
                    if (!isSelectedBuilder) {
                        shapes.setColor(colors.amber.r, colors.amber.g, colors.amber.b, 0.65f)
                        shapes.line(projection.x(prevPos.x), projection.y(prevPos.y), gx, gy)
                    }
                    prevPos = ghost.position
                }
            }
        }

        // 2. Active construction placement range preview circle (always shown for combat/defense/repair buildings)
        if (constructionPreview != null) {
            val rangePair = session.typeAttackOrRepairRange(constructionPreview.typeId)
            if (rangePair != null && rangePair.second > 0.0) {
                val cx = projection.x(constructionPreview.position.x)
                val cy = projection.y(constructionPreview.position.y)
                val ringCol = if (constructionPreview.state == PlacementState.BLOCKED) colors.foe else colors.rust
                shapes.setColor(ringCol.r, ringCol.g, ringCol.b, 0.78f)
                shapes.circle(cx, cy, (rangePair.second * projection.scale).toFloat(), 112)
                if (rangePair.first > 0.0) {
                    shapes.setColor(colors.amber.r, colors.amber.g, colors.amber.b, 0.62f)
                    drawDashedCircle(shapes, cx, cy, (rangePair.first * projection.scale).toFloat(), 8f, 6f)
                }
            }
        }

        // 3. Selected unit attack range circles (<= 6 all selected, > 6 primary only)
        val selectedUnits = obs.units.filter { it.alive && it.unitId in selectedSet }
        val rangeUnits = filterRangeCircleUnits(selectedUnits, primaryId)
        for (unit in rangeUnits) {
            val rangePair = session.unitAttackRange(unit) ?: continue
            if (rangePair.second <= 0.0) continue
            val isPrimary = unit.unitId == primaryId || rangeUnits.size == 1
            val isOwn = unit.ownerPlayerId == obs.playerId
            val baseCol = if (isOwn) colors.value else colors.foe
            val ringAlpha = if (isPrimary) 0.56f else 0.28f
            val ux = projection.x(unit.position.x)
            val uy = projection.y(unit.position.y)
            shapes.setColor(baseCol.r, baseCol.g, baseCol.b, ringAlpha)
            shapes.circle(ux, uy, (rangePair.second * projection.scale).toFloat(), 96)
            if (rangePair.first > 0.0) {
                shapes.setColor(colors.amber.r, colors.amber.g, colors.amber.b, ringAlpha * 0.85f)
                drawDashedCircle(shapes, ux, uy, (rangePair.first * projection.scale).toFloat(), 7f, 5f)
            }
        }

        // 4. Selected own units' color-coded Shift command-queue waypoint lines & factory dashed rally lines
        val factoryRallyByUnitId = obs.factoryQueues.associate { it.factoryId to it.rally }
        for (unit in selectedUnits) {
            if (unit.ownerPlayerId != obs.playerId) continue
            val isPrimary = unit.unitId == primaryId || selectedUnits.size == 1
            val lineAlpha = if (isPrimary) 0.90f else 0.40f
            val nodeRadius = if (isPrimary) 4.2f else 2.8f

            if (unit.tasks.isNotEmpty()) {
                var anchor = unit.position
                for (task in unit.tasks) {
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

            // Selected own factory dashed rally line
            val rally = factoryRallyByUnitId[unit.unitId] ?: unit.factoryRally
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

        if (!wasBlend) gl?.glDisable(GL20.GL_BLEND)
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

        // Outer subtle steel-slate fence & inner crisp boundary line
        shapes.setColor(0.38f, 0.44f, 0.49f, 0.85f)
        shapes.rect(x0, y0, w, h)
        shapes.setColor(0.22f, 0.27f, 0.31f, 0.65f)
        shapes.rect(x0 - 3f, y0 - 3f, w + 6f, h + 6f)

        // Industrial constructivist corner L-brackets bound to theme rust token
        val arm = 14f
        shapes.setColor(cornerAccent.r, cornerAccent.g, cornerAccent.b, 0.92f)
        // Bottom-left
        shapes.line(x0 - 4f, y0 - 4f, x0 + arm, y0 - 4f)
        shapes.line(x0 - 4f, y0 - 4f, x0 - 4f, y0 + arm)
        // Bottom-right
        shapes.line(x1 + 4f, y0 - 4f, x1 - arm, y0 - 4f)
        shapes.line(x1 + 4f, y0 - 4f, x1 + 4f, y0 + arm)
        // Top-left
        shapes.line(x0 - 4f, y1 + 4f, x0 + arm, y1 + 4f)
        shapes.line(x0 - 4f, y1 + 4f, x0 - 4f, y1 - arm)
        // Top-right
        shapes.line(x1 + 4f, y1 + 4f, x1 - arm, y1 + 4f)
        shapes.line(x1 + 4f, y1 + 4f, x1 + 4f, y1 - arm)

        // Ruler ticks every 200 world pixels along map edges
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

    private fun drawDashedLine(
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

    private fun drawDashedCircle(
        shapes: ShapeRenderer,
        cx: Float,
        cy: Float,
        radius: Float,
        dashArcPx: Float,
        gapArcPx: Float,
    ) {
        if (radius <= 1f) return
        val circumference = (2.0 * Math.PI * radius).toFloat()
        val stepPx = (dashArcPx + gapArcPx).coerceAtLeast(2f)
        val count = (circumference / stepPx).toInt().coerceIn(16, 160)
        val period = (2.0 * Math.PI / count).toFloat()
        val dashAngle = period * (dashArcPx / stepPx)
        for (i in 0 until count) {
            val a0 = i * period
            val a1 = a0 + dashAngle
            val x0 = cx + cos(a0.toDouble()).toFloat() * radius
            val y0 = cy + sin(a0.toDouble()).toFloat() * radius
            val x1 = cx + cos(a1.toDouble()).toFloat() * radius
            val y1 = cy + sin(a1.toDouble()).toFloat() * radius
            shapes.line(x0, y0, x1, y1)
        }
    }
}
