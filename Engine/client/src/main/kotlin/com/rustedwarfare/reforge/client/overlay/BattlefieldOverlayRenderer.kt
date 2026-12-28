package com.rustedwarfare.reforge.client.overlay
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.abs
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Unified battlefield wireframe, status bar, and overlay coordinator delegating combat/engineering
 * effects to [BattlefieldEffectsOverlayRenderer] and tactical blueprints/ranges/wireframes to
 * [BattlefieldTacticalOverlayRenderer].
 */
internal class BattlefieldOverlayRenderer internal constructor(
    private val resources: SandboxRenderResources,
    private val projection: MapProjection,
    specialVisuals: UnitSpecialVisualRenderer,
    nuclearPresentation: NuclearPresentation,
) {
    private val effectsRenderer = BattlefieldEffectsOverlayRenderer(
        resources = resources,
        projection = projection,
        specialVisuals = specialVisuals,
        nuclearPresentation = nuclearPresentation,
    )
    val overhead = UnitOverheadStackLayout()
    private val selectedSlotsScratch = HashMap<String, Int?>()

    fun clear() {
        effectsRenderer.clear()
        selectedSlotsScratch.clear()
    }

    private fun setRgbColor(shapes: ShapeRenderer, rgb: Int, alpha: Float = 1f) {
        shapes.setColor(
            ((rgb ushr 16) and 0xFF) / 255f,
            ((rgb ushr 8) and 0xFF) / 255f,
            (rgb and 0xFF) / 255f,
            alpha,
        )
    }

    /**
     * Draws dark backing troughs and filled health/shield bars with the same atlas pixel,
     * paired with crisp 1px outer borders in [drawOverlay].
     */
    internal fun drawHealthBarFills(
        batch: SpriteBatch,
        white: TextureRegion,
        context: BattlefieldFrameContext,
        selectedIds: Set<String>,
        alwaysShowHealthBars: Boolean = false,
    ) {
        val obs = context.observation
        val units = obs.units
        for (ui in 0 until units.size) {
            val unit = units[ui]
            val def = resources.units.getValue(unit.typeId)
            if (!def.isDrawn(unit) || !unit.alive) continue
            val attachment = unit.attachment
            if (attachment?.empty == true) continue
            val isSelected = MatchPlayerColors.shouldDrawSelectionRing(unit.unitId, selectedIds)
            if (!isSelected && !context.isUnitInViewport(unit, def)) continue
            val health = unit.health
            val maximum = unit.maxHealth
            val drawHp = MatchPlayerColors.shouldDrawHealthBar(
                alive = unit.alive,
                emptyAttachment = attachment?.empty == true,
                health = health,
                maxHealth = maximum,
                selected = isSelected,
                alwaysShow = alwaysShowHealthBars,
            )
            val shield = unit.shield
            val drawShield = shield != null && MatchPlayerColors.shouldDrawShieldBar(unit.alive, shield.current, shield.maximum, isSelected)
            if (!drawHp && !drawShield) continue

            val center = unit.displayedBodyPosition()
            val x = projection.x(center.x)
            val y = projection.y(center.y)
            if (!x.isFinite() || !y.isFinite()) continue
            val radius = (def.displayRadius * projection.scale).toFloat()
            val barW = (radius * 2f).coerceIn(18f, 68f)
            val barH = 4f
            val bx = x - barW * 0.5f
            val by = overhead.barBase(unit.unitId, y + radius)

            if (drawHp && health != null && maximum != null && maximum > 0.0) {
                val ratio = (health / maximum).toFloat().coerceIn(0f, 1f)
                val rgb = resources.healthBarHighColorRgb(obs.playerId, unit.ownerPlayerId)
                statusBarRects(white, bx, by, barW, barH, ratio, 1f) { region, fill, left, bottom, w, h ->
                    when {
                        !fill -> batch.setColor(0.05f, 0.07f, 0.09f, 0.86f)
                        ratio <= 0.28f -> batch.setColor(0.94f, 0.30f, 0.24f, 0.96f)
                        ratio <= 0.58f -> batch.setColor(0.95f, 0.74f, 0.24f, 0.96f)
                        else -> batch.setColor((rgb ushr 16 and 255) / 255f, (rgb ushr 8 and 255) / 255f, (rgb and 255) / 255f, 0.96f)
                    }
                    batch.draw(region, left, bottom, w, h)
                }
            }
            if (drawShield && shield.maximum > 0f) {
                val ratio = (shield.current / shield.maximum).coerceIn(0f, 1f)
                statusBarRects(white, bx, by + barH + 1.5f, barW, 3f, ratio, 0.5f) { region, fill, left, bottom, w, h ->
                    if (fill) batch.setColor(0.24f, 0.86f, 0.98f, 0.95f)
                    else batch.setColor(0.05f, 0.08f, 0.11f, 0.82f)
                    batch.draw(region, left, bottom, w, h)
                }
            }
        }
        batch.color = Color.WHITE
    }

    internal fun drawOverlay(
        shapes: ShapeRenderer,
        context: BattlefieldFrameContext,
        selectedIds: Set<String>,
        box: Pair<Position, Position>? = null,
        construction: ConstructionPreview? = null,
        groundAction: GroundActionPreview? = null,
        primaryId: String? = null,
        drawLegacyRallyAndPatrol: Boolean = true,
        alwaysShowHealthBars: Boolean = false,
    ) {
        val obs = context.observation
        val unitsById = context.unitsById
        val viewport = context.viewportBounds

        shapes.setColor(0.45f, 0.5f, 0.47f, 1f)
        shapes.rect(projection.left.toFloat(), projection.bottom.toFloat(), projection.width.toFloat(), projection.height.toFloat())

        if (drawLegacyRallyAndPatrol && selectedIds.isNotEmpty()) {
            val queues = obs.factoryQueues
            for (qi in 0 until queues.size) {
                val factory = queues[qi]
                if (factory.factoryId !in selectedIds) continue
                val target = factory.rally ?: continue
                val unit = unitsById[factory.factoryId] ?: continue
                val x = projection.x(target.x)
                val y = projection.y(target.y)
                shapes.color = Color.CYAN
                shapes.line(projection.x(unit.position.x), projection.y(unit.position.y), x, y)
                shapes.line(x, y - 6f, x, y + 8f)
                shapes.line(x, y + 8f, x + 9f, y + 4f)
                shapes.line(x + 9f, y + 4f, x, y + 1f)
            }
        }

        selectedSlotsScratch.clear()
        if (selectedIds.isNotEmpty()) {
            for (selId in selectedIds) {
                val u = unitsById[selId] ?: continue
                selectedSlotsScratch[selId] = u.attachmentOverview?.selectedSlot
            }
        }

        val units = obs.units
        val scaleF = projection.scale.toFloat()
        val updateBlinkInPass = effectsRenderer.beginBlinkUpdatePass(obs)
        val stepIndex = obs.stepIndex
        val hasTeleported = effectsRenderer.hasTeleportedInPass(updateBlinkInPass)
        for (ui in 0 until units.size) {
            val unit = units[ui]
            if (updateBlinkInPass) {
                effectsRenderer.observeUnitBlink(unit, hasTeleported, stepIndex)
            }
            val def = resources.units.getValue(unit.typeId)
            if (!def.isDrawn(unit)) continue
            val attachment = unit.attachment
            val showSlot = attachment != null && selectedSlotsScratch.containsKey(attachment.parentUnitId)
            if (attachment?.empty == true && !showSlot) continue
            val isSelected = MatchPlayerColors.shouldDrawSelectionRing(unit.unitId, selectedIds)

            val ringRgb = if (unit.alive) resources.selectionRingColorRgb(obs.playerId, unit.ownerPlayerId) else DARK_GRAY_RGB
            val center = unit.displayedBodyPosition()
            val x = projection.x(center.x)
            val y = projection.y(center.y)
            if (!x.isFinite() || !y.isFinite()) continue

            // Selected units draw patrol/path/repair overlays even if currently off-screen; unselected off-screen units cull fast.
            if (!isSelected && !showSlot && !context.isUnitInViewport(unit, def)) {
                continue
            }

            val radius = (def.displayRadius * projection.scale).toFloat()
            if (showSlot) {
                val active = selectedSlotsScratch[attachment.parentUnitId] == attachment.slot
                shapes.color = if (active) Color.CYAN else Color.WHITE
                shapes.circle(x, y, (if (active) 8f else 6f) * scaleF, 16)
            } else if (attachment == null && isSelected) {
                val ringRadius = radius + 3.5f
                setRgbColor(shapes, ringRgb)
                shapes.circle(x, y, ringRadius, 36)
                if (unit.unitId == primaryId && selectedIds.size > 1) {
                    shapes.setColor(0.95f, 0.98f, 0.96f, 0.9f)
                    shapes.circle(x, y, ringRadius + 1.5f, 36)
                }
            }

            val health = unit.health
            val maximum = unit.maxHealth
            if (MatchPlayerColors.shouldDrawHealthBar(
                    alive = unit.alive,
                    emptyAttachment = attachment?.empty == true,
                    health = health,
                    maxHealth = maximum,
                    selected = isSelected,
                    alwaysShow = alwaysShowHealthBars,
                )
            ) {
                val barW = (radius * 2f).coerceIn(18f, 68f)
                val barH = 4f
                val bx = x - barW * 0.5f
                val by = overhead.barBase(unit.unitId, y + radius)
                shapes.setColor(0.02f, 0.03f, 0.04f, 0.92f)
                shapes.rect(bx, by, barW, barH)
            }
            if (unit.alive) {
                unit.shield?.let { shield ->
                    if (MatchPlayerColors.shouldDrawShieldBar(unit.alive, shield.current, shield.maximum, isSelected)) {
                        val barW = (radius * 2f).coerceIn(18f, 68f)
                        val bx = x - barW * 0.5f
                        val sy = overhead.barBase(unit.unitId, y + radius) + 5.5f
                        shapes.setColor(0.05f, 0.14f, 0.18f, 0.90f)
                        shapes.rect(bx, sy, barW, 3f)
                    }
                }
                if (MatchPlayerColors.shouldDrawConstructionBar(unit.alive, unit.constructionProgress)) {
                    shapes.color = Color.CYAN
                    shapes.line(
                        x - radius,
                        y - radius - 9f,
                        x - radius + 2f * radius * unit.constructionProgress.coerceIn(0f, 1f),
                        y - radius - 9f,
                    )
                }
                unit.pointDefense?.let { defense ->
                    if (MatchPlayerColors.shouldDrawPointDefenseBar(unit.alive, defense.energy, defense.exhausted, isSelected)) {
                        shapes.color = if (defense.exhausted) Color.ORANGE else Color.CYAN
                        shapes.line(
                            x - radius,
                            y + radius + 8f,
                            x - radius + 2f * radius * defense.energy.coerceIn(0f, 1f),
                            y + radius + 8f,
                        )
                    }
                }
                unit.energy?.let { energy ->
                    if (MatchPlayerColors.shouldDrawEnergyBar(unit.alive, energy.current, energy.maximum, energy.recharging, isSelected)) {
                        shapes.color = if (energy.recharging) Color.ORANGE else Color.CYAN
                        shapes.line(
                            x - radius,
                            y + radius + 8f,
                            x - radius + 2f * radius * (energy.current / energy.maximum).coerceIn(0f, 1f),
                            y + radius + 8f,
                        )
                    }
                }
                if (obs.scenarioId == "p006-construction") {
                    obs.factoryQueues.firstOrNull { it.factoryId == unit.unitId }?.items?.firstOrNull()?.let { head ->
                        shapes.setColor(0.68f, 0.3f, 0.82f, 1f)
                        shapes.line(x - radius, y - radius - 5f, x - radius + 2f * radius * head.progress, y - radius - 5f)
                    }
                }
            }
            if (isSelected) {
                if (unit.alive && unit.constructionProgress >= 1f && unit.ownerPlayerId == obs.playerId) {
                    def.repairRange?.let { range ->
                        shapes.setColor(0.25f, 0.65f, 0.45f, 1f)
                        shapes.circle(projection.x(unit.position.x), projection.y(unit.position.y), (range * projection.scale).toFloat(), 96)
                    }
                }
                if (drawLegacyRallyAndPatrol && unit.ownerPlayerId == obs.playerId) {
                    shapes.color = Color.CYAN
                    var stored: Position? = unit.position
                    val tasks = unit.tasks
                    for (ti in 0 until tasks.size) {
                        val task = tasks[ti]
                        if (task.kind == UnitTaskKind.PATROL) {
                            val point = checkNotNull(task.target)
                            val px = projection.x(point.x)
                            val py = projection.y(point.y)
                            shapes.circle(px, py, 4f, 16)
                            stored?.let { shapes.line(projection.x(it.x), projection.y(it.y), px, py) }
                            stored = point
                        }
                    }
                }
                setRgbColor(shapes, ringRgb)
                var previous = unit.position
                val pathPoints = unit.pathPoints
                for (pi in 0 until pathPoints.size) {
                    val point = pathPoints[pi]
                    shapes.line(projection.x(previous.x), projection.y(previous.y), projection.x(point.x), projection.y(point.y))
                    previous = point
                }
                unit.moveTarget?.let { target ->
                    val tx = projection.x(target.x)
                    val ty = projection.y(target.y)
                    shapes.line(tx - 5f, ty, tx + 5f, ty)
                    shapes.line(tx, ty - 5f, tx, ty + 5f)
                }
            }
        }
        selectedSlotsScratch.clear()
        if (updateBlinkInPass) {
            effectsRenderer.endBlinkUpdatePass(stepIndex)
        }

        construction?.let { preview ->
            shapes.color = when (preview.state) {
                PlacementState.CLEAR -> Color.GREEN
                PlacementState.BLOCKED -> Color.RED
                PlacementState.UNEXPLORED -> Color(1.0f, 0.84f, 0.34f, 0.95f)
            }
            val tw = resources.tileWidth.toDouble()
            val th = resources.tileHeight.toDouble()
            val cellDrawW = (tw * projection.scale).toFloat()
            val cellDrawH = (th * projection.scale).toFloat()
            for ((col, row) in preview.cells) {
                shapes.rect(projection.x(col * tw), projection.y((row + 1) * th), cellDrawW, cellDrawH)
            }
        }

        groundAction?.let { preview ->
            val blastColor = if (preview.valid) UiTokens.RUST else UiTokens.FOE
            shapes.color = blastColor
            val sourceX = projection.x(preview.source.x)
            val sourceY = projection.y(preview.source.y)
            if (preview.minimumRange > 0.0) {
                shapes.setColor(blastColor.r, blastColor.g, blastColor.b, 0.35f)
                shapes.circle(sourceX, sourceY, (preview.minimumRange * projection.scale).toFloat(), 96)
                shapes.color = blastColor
            }
            if (preview.maximumRange > 0.0) {
                shapes.circle(sourceX, sourceY, (preview.maximumRange * projection.scale).toFloat(), 192)
            }
            val x = projection.x(preview.position.x)
            val y = projection.y(preview.position.y)
            if (preview.areaRadius > 0.0) {
                val outerR = (preview.areaRadius * projection.scale).toFloat()
                drawDashedCircle(shapes, x, y, outerR, dashArcPx = 9f, gapArcPx = 6f, twoSegmentArc = true)
                drawDashedCircle(shapes, x, y, outerR + 1f, dashArcPx = 9f, gapArcPx = 6f, twoSegmentArc = true)
                val innerR = ((preview.areaRadius - 30.0) * projection.scale).toFloat()
                if (innerR > 4f) {
                    shapes.setColor(blastColor.r, blastColor.g, blastColor.b, 0.35f)
                    drawDashedCircle(shapes, x, y, innerR, dashArcPx = 6f, gapArcPx = 6f, twoSegmentArc = true)
                    shapes.color = blastColor
                }
            }
            val cross = if (preview.areaRadius > 0.0) 14f else 7f
            shapes.line(x - cross, y, x + cross, y)
            shapes.line(x, y - cross, x, y + cross)
        }

        effectsRenderer.drawCombatAndBeamOverlays(shapes, context)

        box?.let { (start, end) ->
            val x1 = projection.x(start.x)
            val x2 = projection.x(end.x)
            val y1 = projection.y(start.y)
            val y2 = projection.y(end.y)
            shapes.setColor(0.45f, 0.91f, 0.65f, 1f)
            shapes.rect(minOf(x1, x2), minOf(y1, y2), abs(x1 - x2), abs(y1 - y2))
        }
    }

    internal fun drawEngineeringFx(
        shapes: ShapeRenderer,
        context: BattlefieldFrameContext,
        deltaSec: Float,
        paused: Boolean,
    ) = effectsRenderer.drawEngineeringFx(shapes, context, deltaSec, paused)

    internal fun drawFlameEffects(shapes: ShapeRenderer, context: BattlefieldFrameContext) =
        effectsRenderer.drawFlameEffects(shapes, context)

    companion object {
        const val MAX_MULTI_SELECT_RANGE_CIRCLES: Int = 6
        const val QUEUED_GHOST_ALPHA: Float = 0.38f
        private const val DARK_GRAY_RGB: Int = 0x3F3F3F

        fun filterRangeCircleUnits(
            selectedUnits: List<UnitObservation>,
            primaryUnitId: String?,
        ): List<UnitObservation> = BattlefieldTacticalOverlayRenderer.filterRangeCircleUnits(selectedUnits, primaryUnitId)

        fun drawOutOfBoundsVoidAndMapFogBase(
            shapes: ShapeRenderer,
            projection: MapProjection,
        ) = BattlefieldTacticalOverlayRenderer.drawOutOfBoundsVoidAndMapFogBase(shapes, projection)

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
        ) = BattlefieldTacticalOverlayRenderer.drawConstructionGhosts(
            batch, session, projection, activePreview, spriteProvider, stampPreview, rebuildMode, ghostDrawer, linePreviews,
        )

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
        ) = BattlefieldTacticalOverlayRenderer.drawTacticalWireframes(
            shapes, session, projection, constructionPreview, theme, stampPreview, rebuildMode, blueprintDragBox, blueprintDragBoxKind, linePreviews,
        )

        internal fun drawOrderRipplesBatched(
            batch: SpriteBatch,
            white: TextureRegion,
            ripples: List<OrderRippleEffect>,
            projection: MapProjection,
            nowNanos: Long,
        ): Int = BattlefieldEffectsOverlayRenderer.drawOrderRipplesBatched(batch, white, ripples, projection, nowNanos)

        internal fun drawDashedCircle(
            shapes: ShapeRenderer,
            cx: Float,
            cy: Float,
            radius: Float,
            dashArcPx: Float,
            gapArcPx: Float,
            twoSegmentArc: Boolean = false,
        ) = BattlefieldTacticalOverlayRenderer.drawDashedCircle(shapes, cx, cy, radius, dashArcPx, gapArcPx, twoSegmentArc)
    }
}

internal inline fun statusBarRects(
    white: TextureRegion, left: Float, bottom: Float, width: Float, height: Float, ratio: Float, insetY: Float,
    draw: (TextureRegion, Boolean, Float, Float, Float, Float) -> Unit,
) {
    draw(white, false, left, bottom, width, height)
    draw(white, true, left + 1f, bottom + insetY, (width - 2f) * ratio, height - 2f * insetY)
}
