package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProjectileAppearance
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.VisibleProjectile
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Instant 0-frame tactical order ground-ripple category (`ENG-P024-009`). */
enum class OrderRippleKind {
    MOVE,
    ATTACK_MOVE,
    GUARD,
    RALLY,
}

/** Client-side ephemeral contracting ring rendered on frame 0 when right-clicking a ground order. */
data class OrderRippleEffect(
    val worldX: Double,
    val worldY: Double,
    val kind: OrderRippleKind,
    val createdAtNanos: Long,
    val durationSec: Float = 0.42f,
)

/**
 * Unified battlefield wireframe, status bar, blink/nuclear/impact/flame, and tactical HUD overlay renderer
 * (`ENG-P023-003`):
 * - Consolidates `SandboxGraphics.drawOverlay` + `TacticalBattlefieldOverlay` into one deep module consuming
 *   [BattlefieldFrameContext] (`O(1)` `unitsById` / `weaponsByUnitId` + conservative viewport AABB culling).
 * - Eliminates `O(U²)` factory rally & builder construction target scans, `O(U × E)` blink teleport scans,
 *   per-unit `Color` allocations, `List` allocations on empty flame/blink frames, and synchronous
 *   `glIsEnabled(GL_BLEND)` driver readbacks.
 */
class BattlefieldOverlayRenderer internal constructor(
    private val resources: SandboxRenderResources,
    private val projection: MapProjection,
    private val specialVisuals: UnitSpecialVisualRenderer,
    private val nuclearPresentation: NuclearPresentation,
) {
    private data class Impact(val position: Position, val height: Double, val started: Long, val large: Boolean)
    private data class FlameParticle(val position: Position, val height: Double, val started: Long, val smoke: Boolean)
    private data class BlinkFlash(val from: Position, val to: Position, val step: Long)

    private val impacts = LinkedHashMap<String, Impact>()
    private val flameParticles = LinkedHashMap<String, FlameParticle>()
    private var impactSample: String? = null

    private val blinkOrigins = LinkedHashMap<String, Position>()
    private val blinkFlashes = LinkedHashMap<String, BlinkFlash>()
    private val teleportedIdsScratch = HashSet<String>()
    private val chargingBlinkIdsScratch = HashSet<String>()
    private var blinkSample: String? = null

    private val selectedSlotsScratch = HashMap<String, Int?>()
    private val frameFlameShotsScratch = ArrayList<VisibleProjectile>(16)
    private var frameFlameShotsSampleId: String? = null

    fun clear() {
        impacts.clear()
        flameParticles.clear()
        impactSample = null
        blinkOrigins.clear()
        blinkFlashes.clear()
        teleportedIdsScratch.clear()
        chargingBlinkIdsScratch.clear()
        blinkSample = null
        selectedSlotsScratch.clear()
        frameFlameShotsScratch.clear()
        frameFlameShotsSampleId = null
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
     * Draws dark backing troughs and filled health/shield bars in the `ShapeType.Filled` pass (`ENG-P024-009`),
     * paired with crisp 1px outer borders in [drawOverlay].
     */
    internal fun drawHealthBarFills(
        shapes: ShapeRenderer,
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
            val by = y + radius + 3.5f

            if (drawHp && health != null && maximum != null && maximum > 0.0) {
                val ratio = (health / maximum).toFloat().coerceIn(0f, 1f)
                shapes.setColor(0.05f, 0.07f, 0.09f, 0.86f)
                shapes.rect(bx, by, barW, barH)
                val ringRgb = resources.selectionRingColorRgb(obs.playerId, unit.ownerPlayerId)
                if (ratio <= 0.28f) {
                    shapes.setColor(0.94f, 0.30f, 0.24f, 0.96f)
                } else if (ratio <= 0.58f) {
                    shapes.setColor(0.95f, 0.74f, 0.24f, 0.96f)
                } else {
                    setRgbColor(shapes, ringRgb, 0.96f)
                }
                shapes.rect(bx + 1f, by + 1f, ((barW - 2f) * ratio).coerceAtLeast(0f), (barH - 2f).coerceAtLeast(1f))
            }
            if (drawShield && shield.maximum > 0f) {
                val sRatio = (shield.current / shield.maximum).coerceIn(0f, 1f)
                val sy = by + barH + 1.5f
                val shH = 3f
                shapes.setColor(0.05f, 0.08f, 0.11f, 0.82f)
                shapes.rect(bx, sy, barW, shH)
                shapes.setColor(0.24f, 0.86f, 0.98f, 0.95f)
                shapes.rect(bx + 1f, sy + 0.5f, ((barW - 2f) * sRatio).coerceAtLeast(0f), (shH - 1f).coerceAtLeast(1f))
            }
        }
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
        val frame = context.frame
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
        val updateBlinkInPass = obs.sampleId != blinkSample
        val stepIndex = obs.stepIndex
        if (updateBlinkInPass) {
            blinkSample = obs.sampleId
            teleportedIdsScratch.clear()
            val events = obs.events
            for (ei in 0 until events.size) {
                val ev = events[ei]
                val evUnitId = ev.unitId
                if (ev.kind == "teleported" && evUnitId != null) {
                    teleportedIdsScratch.add(evUnitId)
                }
            }
            chargingBlinkIdsScratch.clear()
        }
        val hasTeleported = updateBlinkInPass && teleportedIdsScratch.isNotEmpty()
        for (ui in 0 until units.size) {
            val unit = units[ui]
            if (updateBlinkInPass) {
                if (blinkChargeAction(unit) != null) {
                    blinkOrigins[unit.unitId] = unit.position
                    if (unit.alive) chargingBlinkIdsScratch.add(unit.unitId)
                }
                if (hasTeleported && unit.unitId in teleportedIdsScratch &&
                    blinkFlashes[unit.unitId]?.step != stepIndex
                ) {
                    val origin = blinkOrigins.remove(unit.unitId) ?: unit.position
                    blinkFlashes[unit.unitId] = BlinkFlash(origin, unit.position, stepIndex)
                }
            }
            val def = resources.units.getValue(unit.typeId)
            if (!def.isDrawn(unit)) continue
            val attachment = unit.attachment
            val showSlot = attachment != null && selectedSlotsScratch.containsKey(attachment.parentUnitId)
            if (attachment?.empty == true && !showSlot) continue
            val isSelected = MatchPlayerColors.shouldDrawSelectionRing(unit.unitId, selectedIds)

            // Check construction line before culling unit body so cross-viewport builder lines never clip!
            val ringRgb = if (unit.alive) resources.selectionRingColorRgb(obs.playerId, unit.ownerPlayerId) else DARK_GRAY_RGB
            val center = unit.displayedBodyPosition()
            val x = projection.x(center.x)
            val y = projection.y(center.y)
            if (!x.isFinite() || !y.isFinite()) continue

            unit.constructionTargetId?.let { targetId ->
                val target = unitsById[targetId]
                if (target != null && target.alive &&
                    viewport.intersectsSegment(center.x, center.y, target.position.x, target.position.y, 64.0)
                ) {
                    shapes.color = if (unit.tasks.firstOrNull()?.kind == UnitTaskKind.RECLAIM) Color.RED else Color.BLUE
                    shapes.line(x, y, projection.x(target.position.x), projection.y(target.position.y))
                }
            }

            // Selected units draw patrol/path/repair overlays even if currently off-screen; unselected off-screen units cull fast!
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
                val by = y + radius + 3.5f
                shapes.setColor(0.02f, 0.03f, 0.04f, 0.92f)
                shapes.rect(bx, by, barW, barH)
            }
            if (unit.alive) {
                unit.shield?.let { shield ->
                    if (MatchPlayerColors.shouldDrawShieldBar(unit.alive, shield.current, shield.maximum, isSelected)) {
                        val barW = (radius * 2f).coerceIn(18f, 68f)
                        val bx = x - barW * 0.5f
                        val sy = y + radius + 9f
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
            if (blinkOrigins.isNotEmpty()) {
                blinkOrigins.keys.retainAll(chargingBlinkIdsScratch)
            }
            if (blinkFlashes.isNotEmpty()) {
                blinkFlashes.values.removeAll { stepIndex - it.step >= 36 }
            }
            teleportedIdsScratch.clear()
            chargingBlinkIdsScratch.clear()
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

        drawBlink(shapes, obs, unitsById)

        val nukeEffects = nuclearPresentation.project(obs)
        for (ni in 0 until nukeEffects.size) {
            val effect = nukeEffects[ni]
            val x = projection.x(effect.center.x)
            val y = projection.y(effect.center.y) + (effect.height * projection.scale).toFloat()
            val radius = (effect.radius * projection.scale).toFloat()
            when (effect.kind) {
                NuclearEffectKind.TRAIL -> {
                    shapes.setColor(0.55f, 0.52f, 0.44f, effect.alpha)
                    shapes.circle(x, y, radius, 12)
                }
                NuclearEffectKind.LAUNCH -> {
                    shapes.setColor(1f, 0.72f, 0.2f, effect.alpha)
                    shapes.circle(x, y, radius, 32)
                    shapes.line(x - radius, y, x + radius, y)
                    shapes.line(x, y - radius, x, y + radius)
                }
                NuclearEffectKind.INTERCEPTION -> {
                    shapes.setColor(1f, 0.94f, 0.7f, effect.alpha)
                    shapes.circle(x, y, radius, 24)
                    shapes.circle(x, y, radius * 0.5f, 16)
                }
                NuclearEffectKind.EXPLOSION -> {
                    shapes.setColor(1f, 0.88f, 0.48f, effect.alpha)
                    shapes.circle(x, y, radius, 64)
                    shapes.circle(x, y, radius * 0.65f, 48)
                    for (i in 0..7) {
                        val a = i * Math.PI / 4
                        val dx = (cos(a) * radius).toFloat()
                        val dy = (sin(a) * radius).toFloat()
                        shapes.line(x + dx * 0.25f, y + dy * 0.25f, x + dx, y + dy)
                    }
                }
            }
        }

        val projectiles = obs.projectiles
        frameFlameShotsScratch.clear()
        frameFlameShotsSampleId = obs.sampleId
        if (projectiles.isNotEmpty()) {
            shapes.color = Color.YELLOW
            for (pi in 0 until projectiles.size) {
                val projectile = projectiles[pi]
                val appearance = projectile.appearance
                if (appearance == ProjectileAppearance.MECH_FLAME) {
                    frameFlameShotsScratch.add(projectile)
                    continue
                }
                if (projectile.beam != null || specialVisuals.hasProjectileSprite(projectile)) continue
                val areaRadius = projectile.areaRadius
                val lightning = projectile.lightning
                if (lightning != null) {
                    if (!viewport.intersectsSegment(
                            projectile.position.x,
                            projectile.position.y,
                            lightning.end.x,
                            lightning.end.y,
                            128.0,
                        )
                    ) continue
                } else {
                    val pad = (areaRadius?.toDouble() ?: 0.0) + 128.0
                    if (!viewport.containsPoint(projectile.position.x, projectile.position.y, pad)) continue
                }
                val x = projection.x(projectile.position.x)
                val y = projection.y(projectile.position.y) + (projectile.height * projection.scale).toFloat()
                if (appearance == ProjectileAppearance.NUCLEAR && areaRadius == null) {
                    shapes.color = Color.DARK_GRAY
                    shapes.ellipse(x - 5f, projection.y(projectile.position.y) - 2f, 10f, 4f, 16)
                    shapes.color = Color.LIGHT_GRAY
                    shapes.line(x, y - 4f, x, y + 5f)
                }
                shapes.setColor(appearance.red / 255f, appearance.green / 255f, appearance.blue / 255f, 1f)
                if (lightning != null) {
                    shapes.line(
                        x,
                        y,
                        projection.x(lightning.end.x),
                        projection.y(lightning.end.y) + (lightning.endHeight * projection.scale).toFloat(),
                    )
                } else if (areaRadius == null) {
                    shapes.circle(x, y, appearance.drawSize, 8)
                } else if (areaRadius > 0f) {
                    shapes.circle(x, y, (areaRadius * projection.scale).toFloat(), 48)
                }
            }
        }

        val now = System.nanoTime()
        if (impactSample != obs.sampleId) {
            impactSample = obs.sampleId
            val pEvents = obs.projectileEvents
            for (ei in 0 until pEvents.size) {
                val event = pEvents[ei]
                if (event.appearance == ProjectileAppearance.MECH_FLAME) {
                    val smoke = event.kind == "born" && (event.token.hashCode() and Int.MAX_VALUE) % 10 < 3
                    if (smoke || event.kind == "impact") {
                        flameParticles[event.token + event.kind] = FlameParticle(event.position, event.height, now, smoke)
                    }
                    continue
                }
                if (event.kind != "impact" || event.beam != null) continue
                val large = event.appearance == ProjectileAppearance.BOMBER_BOMB
                val height = if (large || event.appearance == ProjectileAppearance.BOMBER_DEPTH_CHARGE) event.height else 0.0
                impacts[event.token] = Impact(event.position, height, now, large)
            }
        }
        if (impacts.isNotEmpty()) {
            fun duration(impact: Impact) = if (impact.large) 400_000_000L else 180_000_000L
            impacts.entries.removeAll { now - it.value.started > duration(it.value) }
            if (impacts.isNotEmpty()) {
                shapes.color = Color.ORANGE
                for (impact in impacts.values) {
                    if (!viewport.containsPoint(impact.position.x, impact.position.y, 128.0)) continue
                    val fraction = (now - impact.started).toDouble() / duration(impact)
                    val radius = (3.0 + 9.0 * fraction) * if (impact.large) 2.6 * projection.scale else 1.0
                    shapes.circle(
                        projection.x(impact.position.x),
                        projection.y(impact.position.y) + (impact.height * projection.scale).toFloat(),
                        radius.toFloat(),
                        16,
                    )
                }
            }
        }

        val defBeams = resources.defenseBeams(frame)
        if (defBeams.isNotEmpty()) {
            shapes.color = Color.CYAN
            for (bi in 0 until defBeams.size) {
                val beam = defBeams[bi]
                if (!viewport.intersectsSegment(beam.start.x, beam.start.y, beam.end.x, beam.end.y, 64.0)) continue
                shapes.line(projection.x(beam.start.x), projection.y(beam.start.y), projection.x(beam.end.x), projection.y(beam.end.y))
            }
        }
        val nBeams = resources.nanoBeams(frame)
        if (nBeams.isNotEmpty()) {
            shapes.color = Color.GREEN
            for (bi in 0 until nBeams.size) {
                val beam = nBeams[bi]
                if (!viewport.intersectsSegment(beam.start.x, beam.start.y, beam.end.x, beam.end.y, 64.0)) continue
                shapes.line(projection.x(beam.start.x), projection.y(beam.start.y), projection.x(beam.end.x), projection.y(beam.end.y))
            }
        }

        box?.let { (start, end) ->
            val x1 = projection.x(start.x)
            val x2 = projection.x(end.x)
            val y1 = projection.y(start.y)
            val y2 = projection.y(end.y)
            shapes.setColor(0.45f, 0.91f, 0.65f, 1f)
            shapes.rect(minOf(x1, x2), minOf(y1, y2), abs(x1 - x2), abs(y1 - y2))
        }
    }

    internal fun drawFlameEffects(shapes: ShapeRenderer, context: BattlefieldFrameContext) {
        val now = System.nanoTime()
        if (flameParticles.isNotEmpty()) {
            flameParticles.values.removeAll { now - it.started > 350_000_000L }
        }
        val obs = context.observation
        val flameShots: List<VisibleProjectile>
        if (frameFlameShotsSampleId == obs.sampleId) {
            flameShots = frameFlameShotsScratch
        } else {
            val projectiles = obs.projectiles
            frameFlameShotsScratch.clear()
            for (i in 0 until projectiles.size) {
                val shot = projectiles[i]
                if (shot.appearance == ProjectileAppearance.MECH_FLAME) {
                    frameFlameShotsScratch.add(shot)
                }
            }
            frameFlameShotsSampleId = obs.sampleId
            flameShots = frameFlameShotsScratch
        }
        val hasFlameShot = flameShots.isNotEmpty()
        if (!hasFlameShot && flameParticles.isEmpty()) return

        val scale = projection.scale.toFloat()
        val gl = Gdx.gl
        gl?.glEnable(GL20.GL_BLEND)
        gl?.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
        shapes.begin(ShapeRenderer.ShapeType.Filled)
        try {
            if (hasFlameShot) {
                for (i in 0 until flameShots.size) {
                    val shot = flameShots[i]
                    if (!context.viewportBounds.containsPoint(shot.position.x, shot.position.y, 96.0)) continue
                    val x = projection.x(shot.position.x)
                    val y = projection.y(shot.position.y) + shot.height.toFloat() * scale
                    shapes.setColor(0.92f, 0.25f, 0.035f, 0.64f)
                    shapes.circle(x, y, 4.1f * scale, 12)
                    shapes.setColor(1f, 0.67f, 0.18f, 0.94f)
                    shapes.circle(x, y, 2.5f * scale, 10)
                    shapes.setColor(1f, 0.94f, 0.64f, 1f)
                    shapes.circle(x, y, 1.1f * scale, 8)
                }
            }
            for (particle in flameParticles.values) {
                if (!context.viewportBounds.containsPoint(particle.position.x, particle.position.y, 96.0)) continue
                val age = ((now - particle.started).toDouble() / 350_000_000L).toFloat()
                val x = projection.x(particle.position.x)
                val y = projection.y(particle.position.y) + (particle.height.toFloat() + 6f * age) * scale
                if (particle.smoke) {
                    shapes.setColor(0.36f, 0.29f, 0.24f, 0.65f * (1f - age))
                } else {
                    shapes.setColor(1f, 0.44f + 0.25f * (1f - age), 0.1f, 1f - age)
                }
                shapes.circle(x, y, (3f + age * 6f) * scale, 12)
            }
        } finally {
            shapes.end()
        }
    }

    private fun blinkChargeAction(unit: UnitObservation) = unit.unitActions?.queue?.firstOrNull {
        it.name == "blinkQueued" || (it.name == "blink" && unit.attachmentOverview == null)
    }

    private fun drawBlink(
        shapes: ShapeRenderer,
        observation: PlayerObservation,
        unitsById: Map<String, UnitObservation>,
    ) {
        val step = observation.stepIndex
        if (blinkOrigins.isEmpty() && blinkFlashes.isEmpty()) return

        if (blinkOrigins.isNotEmpty()) {
            shapes.setColor(0.07f, 0.93f, 0.95f, 1f)
            val scaleF = projection.scale.toFloat()
            for (uid in blinkOrigins.keys) {
                val unit = unitsById[uid] ?: continue
                val charge = blinkChargeAction(unit) ?: continue
                val radius = (24 + charge.progress * 25) * scaleF
                val x = projection.x(unit.position.x)
                val y = projection.y(unit.position.y)
                shapes.circle(x, y, radius, 40)
                shapes.circle(x, y, radius * 0.78f, 32)
            }
        }
        if (blinkFlashes.isNotEmpty()) {
            val scaleF = projection.scale.toFloat()
            for (flash in blinkFlashes.values) {
                val progress = (step - flash.step) / 36f
                shapes.setColor(0.07f, 0.93f, 0.95f, 1f - progress)
                val radius = (20 + 38 * progress) * scaleF
                shapes.circle(projection.x(flash.from.x), projection.y(flash.from.y), radius, 40)
                shapes.circle(projection.x(flash.to.x), projection.y(flash.to.y), radius, 40)
            }
        }
    }

    companion object {
        const val MAX_MULTI_SELECT_RANGE_CIRCLES: Int = 6
        const val QUEUED_GHOST_ALPHA: Float = 0.38f
        private const val DARK_GRAY_RGB: Int = 0x3F3F3F

        fun filterRangeCircleUnits(
            selectedUnits: List<UnitObservation>,
            primaryUnitId: String?,
        ): List<UnitObservation> {
            if (selectedUnits.isEmpty()) return emptyList()
            if (selectedUnits.size <= MAX_MULTI_SELECT_RANGE_CIRCLES) return selectedUnits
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
                // 1. Destroyed own building ruins (subtle muted normally, bright amber highlight in R rebuild mode)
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

                // 2. Always-visible own pending construction blueprints (faction-colored full layers + light cool-cyan tint)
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

                // 3. Legacy queued builder ghosts (strictly skip blueprint-backed tasks already rendered in pass 2)
                for (i in 0 until ghosts.size) {
                    val ghost = ghosts[i]
                    if (ghost.blueprintId != null) continue
                    val tint = BuildingGhostProjection.QUEUED_GHOST_TINT
                    val drawn = ghostDrawer?.drawGhost(ghost.buildingTypeId, ghost.position, obs.playerId, tint) == true
                    if (!drawn) {
                        drawFallbackBody(ghost.buildingTypeId, ghost.position, tint, ghost.displayRadius)
                    }
                }

                // 4. Composite blueprint stamp preview (C copy-paste tool): green valid / amber fog / red blocked per item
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
                // 5. Touch line placement multi-building ghosts (`UI-P006-003`): green valid / amber fog / red blocked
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
            // Avoid synchronous glIsEnabled(GL_BLEND) GPU driver readback stall (`ENG-P023-003`).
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

            // 1. Destroyed building ruins wireframe aligned to true building footprint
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

            // 2. Always-visible own pending construction blueprints: true footprint borders, corner brackets, upgrade chevron & builder lines
            val blueprints = obs.constructionBlueprints
            if (blueprints.isNotEmpty()) {
                val hasSelectedBuilder = selectedSet.any { id ->
                    val u = unitsById[id]
                    u != null && u.alive && u.ownerPlayerId == obs.playerId && session.isBuilderType(u.typeId)
                }
                // Pre-index assigned builders by blueprintId in a single O(U) pass instead of O(B * U) nested scans.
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
                    // Corner ticks for crisp blueprint footprint silhouette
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

                    // Upgraded target chevron badge (^^ in amber gold) at top-right corner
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

                    // Builder -> blueprint dashed assignment lines when a builder or this blueprint is selected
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

            // 3. Composite blueprint stamp footprint preview (green valid / amber fog / red blocked)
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

            // 3b. Touch line placement footprint cells (green valid / amber fog / red blocked)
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

            // 4. Planning drag box (Alt+Right cancel red, C copy cyan, R rebuild amber)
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
                        drawDashedCircle(shapes, cx, cy, (rangePair.first * projection.scale).toFloat(), 8f, 6f, twoSegmentArc = false)
                    }
                }
            }

            // Instant 0-frame contracting ground ripple feedback for right-click / tactical orders (ENG-P024-009)
            drawOrderRipples(shapes, session.activeOrderRipples(), projection, System.nanoTime())

            if (selectedSet.isEmpty()) return

            val selectedUnits = ArrayList<UnitObservation>(selectedSet.size)
            for (selId in selectedSet) {
                val u = unitsById[selId]
                if (u != null && u.alive) selectedUnits.add(u)
            }
            if (selectedUnits.isEmpty()) return

            val rangeUnits = filterRangeCircleUnits(selectedUnits, primaryId)
            for (ri in 0 until rangeUnits.size) {
                val unit = rangeUnits[ri]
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
                    drawDashedCircle(shapes, ux, uy, (rangePair.first * projection.scale).toFloat(), 7f, 5f, twoSegmentArc = false)
                }
            }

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

        internal fun drawOrderRipples(
            shapes: ShapeRenderer,
            ripples: List<OrderRippleEffect>,
            projection: MapProjection,
            nowNanos: Long,
        ) {
            if (ripples.isEmpty()) return
            for (i in 0 until ripples.size) {
                val r = ripples[i]
                val elapsedSec = ((nowNanos - r.createdAtNanos).coerceAtLeast(0L)) / 1_000_000_000f
                val progress = (elapsedSec / r.durationSec.coerceAtLeast(0.05f)).coerceIn(0f, 1f)
                if (progress >= 1f) continue
                val cx = projection.x(r.worldX)
                val cy = projection.y(r.worldY)
                if (!cx.isFinite() || !cy.isFinite()) continue
                val fade = (1f - progress) * (1f - progress * 0.35f)
                val outerRadius = (22f * (1f - progress * 0.72f)).coerceAtLeast(4f)
                val innerRadius = (outerRadius * 0.56f).coerceAtLeast(2.5f)
                val (cr, cg, cb) = when (r.kind) {
                    OrderRippleKind.MOVE -> Triple(0.31f, 0.91f, 0.59f)
                    OrderRippleKind.ATTACK_MOVE -> Triple(0.95f, 0.38f, 0.29f)
                    OrderRippleKind.GUARD -> Triple(0.35f, 0.78f, 0.98f)
                    OrderRippleKind.RALLY -> Triple(0.96f, 0.76f, 0.29f)
                }
                shapes.setColor(cr, cg, cb, (0.92f * fade).coerceIn(0f, 1f))
                shapes.circle(cx, cy, outerRadius, 28)
                shapes.setColor(cr, cg, cb, (0.62f * fade).coerceIn(0f, 1f))
                shapes.circle(cx, cy, innerRadius, 20)
                val cross = 4.5f * (1f - progress * 0.4f)
                shapes.line(cx - cross, cy, cx + cross, cy)
                shapes.line(cx, cy - cross, cx, cy + cross)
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
}
