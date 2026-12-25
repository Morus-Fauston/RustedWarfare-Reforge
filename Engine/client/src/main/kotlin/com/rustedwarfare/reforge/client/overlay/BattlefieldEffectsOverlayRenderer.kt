package com.rustedwarfare.reforge.client.overlay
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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/** Instant 0-frame tactical order ground-ripple category (`ENG-P041-006`: distinct sky-blue `PATROL`). */
internal enum class OrderRippleKind {
    MOVE,
    ATTACK_MOVE,
    PATROL,
    GUARD,
    RALLY,
}

/** Client-side ephemeral contracting ring rendered on frame 0 when right-clicking a ground order. */
internal data class OrderRippleEffect(
    val worldX: Double,
    val worldY: Double,
    val kind: OrderRippleKind,
    val createdAtNanos: Long,
    val durationSec: Float = 0.42f,
)

/**
 * Battlefield effects overlay renderer owning blink flashes, nuclear effects, projectile wireframes,
 * impact/flame particles, defense/engineering beams, and tactical ground ripples extracted from
 * [BattlefieldOverlayRenderer].
 */
internal class BattlefieldEffectsOverlayRenderer(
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

    private val engineeringFx = EngineeringFxRenderer(resources, projection)

    private val frameFlameShotsScratch = ArrayList<VisibleProjectile>(16)
    private val frameNuclearMissilesScratch = ArrayList<VisibleProjectile>(8)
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
        frameFlameShotsScratch.clear()
        frameNuclearMissilesScratch.clear()
        frameFlameShotsSampleId = null
        engineeringFx.clear()
    }

    internal fun beginBlinkUpdatePass(obs: PlayerObservation): Boolean {
        val updateBlinkInPass = obs.sampleId != blinkSample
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
        return updateBlinkInPass
    }

    internal fun hasTeleportedInPass(updateBlinkInPass: Boolean): Boolean =
        updateBlinkInPass && teleportedIdsScratch.isNotEmpty()

    internal fun observeUnitBlink(unit: UnitObservation, hasTeleported: Boolean, stepIndex: Long) {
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

    internal fun endBlinkUpdatePass(stepIndex: Long) {
        if (blinkOrigins.isNotEmpty()) {
            blinkOrigins.keys.retainAll(chargingBlinkIdsScratch)
        }
        if (blinkFlashes.isNotEmpty()) {
            blinkFlashes.values.removeAll { stepIndex - it.step >= 36 }
        }
        teleportedIdsScratch.clear()
        chargingBlinkIdsScratch.clear()
    }

    internal fun drawEngineeringFx(
        shapes: ShapeRenderer,
        context: BattlefieldFrameContext,
        deltaSec: Float,
        paused: Boolean,
    ) = engineeringFx.drawEngineeringFx(shapes, context, deltaSec, paused)

    /** Draws blink, nuclear, projectile wireframes, impacts, and defense/nano beams inside the Line pass. */
    internal fun drawCombatAndBeamOverlays(shapes: ShapeRenderer, context: BattlefieldFrameContext) {
        val frame = context.frame
        val obs = context.observation
        val unitsById = context.unitsById
        val viewport = context.viewportBounds

        drawBlink(shapes, obs, unitsById)
        drawNuclearEffects(shapes, obs)
        drawProjectileWireframesAndImpacts(shapes, obs, viewport)
        drawDefenseAndNanoBeams(shapes, frame, viewport)
    }

    internal fun drawFlameEffects(shapes: ShapeRenderer, context: BattlefieldFrameContext) {
        val now = System.nanoTime()
        if (flameParticles.isNotEmpty()) {
            flameParticles.values.removeAll { now - it.started > 350_000_000L }
        }
        val obs = context.observation
        val flameShots: List<VisibleProjectile>
        val nuclearMissiles: List<VisibleProjectile>
        if (frameFlameShotsSampleId == obs.sampleId) {
            flameShots = frameFlameShotsScratch
            nuclearMissiles = frameNuclearMissilesScratch
        } else {
            val projectiles = obs.projectiles
            frameFlameShotsScratch.clear()
            frameNuclearMissilesScratch.clear()
            for (i in 0 until projectiles.size) {
                val shot = projectiles[i]
                if (shot.appearance == ProjectileAppearance.MECH_FLAME) {
                    frameFlameShotsScratch.add(shot)
                } else if (isInFlightNuclearOrInterceptorMissile(shot) && !specialVisuals.hasProjectileSprite(shot)) {
                    frameNuclearMissilesScratch.add(shot)
                }
            }
            frameFlameShotsSampleId = obs.sampleId
            flameShots = frameFlameShotsScratch
            nuclearMissiles = frameNuclearMissilesScratch
        }
        val hasFlameShot = flameShots.isNotEmpty()
        val hasNuclearMissile = nuclearMissiles.isNotEmpty()
        if (!hasFlameShot && !hasNuclearMissile && flameParticles.isEmpty()) return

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
            if (hasNuclearMissile) {
                drawNuclearMissiles(shapes, nuclearMissiles, context.viewportBounds, now)
            }
        } finally {
            shapes.end()
        }
    }

    private fun drawNuclearMissiles(
        shapes: ShapeRenderer,
        missiles: List<VisibleProjectile>,
        viewport: ViewportWorldBounds,
        nowNanos: Long,
    ) {
        val projScale = projection.scale.toFloat()
        val pulse = 0.86f + 0.14f * sin((nowNanos / 35_000_000.0)).toFloat()
        for (i in 0 until missiles.size) {
            val missile = missiles[i]
            val pad = projectileCullingPad(missile.areaRadius, missile.height)
            if (!viewport.containsPoint(missile.position.x, missile.position.y, pad)) continue
            val isNuke = missile.appearance == ProjectileAppearance.NUCLEAR
            val x = projection.x(missile.position.x)
            val groundY = projection.y(missile.position.y)
            val y = groundY + missile.height.toFloat() * projScale
            val s = maxOf(projScale, if (isNuke) 0.78f else 0.68f) * (if (isNuke) 1.0f else 0.66f)
            val (fx, fy) = missileForwardVector(missile.heading, missile.height)
            val rx = fy
            val ry = -fx

            fun px(along: Float, across: Float): Float = x + fx * along + rx * across
            fun py(along: Float, across: Float): Float = y + fy * along + ry * across

            fun drawQuad(a0: Float, a1: Float, halfW: Float) {
                val x00 = px(a0, -halfW); val y00 = py(a0, -halfW)
                val x01 = px(a0, halfW); val y01 = py(a0, halfW)
                val x11 = px(a1, halfW); val y11 = py(a1, halfW)
                val x10 = px(a1, -halfW); val y10 = py(a1, -halfW)
                shapes.triangle(x00, y00, x01, y01, x11, y11)
                shapes.triangle(x00, y00, x11, y11, x10, y10)
            }

            // 1. Ground shadow ellipse anchored at ground projection (gives clear altitude depth)
            val shadowScale = (1f - (missile.height.toFloat() / 260f).coerceIn(0f, 0.35f)) * s
            shapes.setColor(0.04f, 0.05f, 0.07f, 0.44f)
            shapes.ellipse(x - 7.5f * shadowScale, groundY - 3.0f * shadowScale, 15f * shadowScale, 6f * shadowScale, 16)

            // 2. Pulsing thruster exhaust flame behind tail nozzle
            val flameLen = (15.5f * pulse + 3.5f) * s
            if (isNuke) {
                shapes.setColor(0.96f, 0.30f, 0.06f, 0.88f)
            } else {
                shapes.setColor(0.24f, 0.74f, 0.98f, 0.85f)
            }
            shapes.triangle(
                px(-12.5f * s, -3.4f * s), py(-12.5f * s, -3.4f * s),
                px(-12.5f * s, 3.4f * s), py(-12.5f * s, 3.4f * s),
                px(-12.5f * s - flameLen, 0f), py(-12.5f * s - flameLen, 0f),
            )
            shapes.setColor(1f, 0.92f, 0.56f, 0.96f)
            shapes.triangle(
                px(-12.5f * s, -1.7f * s), py(-12.5f * s, -1.7f * s),
                px(-12.5f * s, 1.7f * s), py(-12.5f * s, 1.7f * s),
                px(-12.5f * s - flameLen * 0.58f, 0f), py(-12.5f * s - flameLen * 0.58f, 0f),
            )

            // 3. Swept tail fins
            shapes.setColor(0.24f, 0.28f, 0.34f, 1f)
            shapes.triangle(
                px(-12.5f * s, 2.8f * s), py(-12.5f * s, 2.8f * s),
                px(-13.8f * s, 7.6f * s), py(-13.8f * s, 7.6f * s),
                px(-5.0f * s, 3.2f * s), py(-5.0f * s, 3.2f * s),
            )
            shapes.triangle(
                px(-12.5f * s, -2.8f * s), py(-12.5f * s, -2.8f * s),
                px(-13.8f * s, -7.6f * s), py(-13.8f * s, -7.6f * s),
                px(-5.0f * s, -3.2f * s), py(-5.0f * s, -3.2f * s),
            )

            // 4. Crisp dark outline backing so silver missile pops over light terrain, fog, and smoke
            shapes.setColor(0.11f, 0.13f, 0.17f, 0.96f)
            drawQuad(-13.4f * s, -2.4f * s, 4.4f * s)
            drawQuad(-2.8f * s, 11.4f * s, 3.7f * s)
            shapes.triangle(
                px(10.8f * s, -3.7f * s), py(10.8f * s, -3.7f * s),
                px(10.8f * s, 3.7f * s), py(10.8f * s, 3.7f * s),
                px(19.6f * s, 0f), py(19.6f * s, 0f),
            )

            // 5. Two-stage metallic fuselage
            shapes.setColor(0.72f, 0.76f, 0.82f, 1f)
            drawQuad(-12.5f * s, -2.8f * s, 3.5f * s)
            shapes.setColor(0.89f, 0.92f, 0.96f, 1f)
            drawQuad(-2.8f * s, 11.0f * s, 2.8f * s)

            // 6. Hazard / identification bands
            if (isNuke) {
                shapes.setColor(0.84f, 0.18f, 0.16f, 1f)
                drawQuad(-10.5f * s, -8.2f * s, 3.55f * s)
                drawQuad(5.8f * s, 8.2f * s, 2.85f * s)
            } else {
                shapes.setColor(0.20f, 0.72f, 0.96f, 1f)
                drawQuad(4.5f * s, 7.6f * s, 2.85f * s)
            }

            // 7. Pointed dark-steel warhead nosecone + specular ridge
            shapes.setColor(0.21f, 0.24f, 0.30f, 1f)
            shapes.triangle(
                px(11.0f * s, -2.8f * s), py(11.0f * s, -2.8f * s),
                px(11.0f * s, 2.8f * s), py(11.0f * s, 2.8f * s),
                px(18.5f * s, 0f), py(18.5f * s, 0f),
            )
            shapes.setColor(0.62f, 0.68f, 0.76f, 0.90f)
            shapes.triangle(
                px(11.4f * s, -0.4f * s), py(11.4f * s, -0.4f * s),
                px(11.4f * s, 1.4f * s), py(11.4f * s, 1.4f * s),
                px(17.4f * s, 0f), py(17.4f * s, 0f),
            )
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

    private fun drawNuclearEffects(shapes: ShapeRenderer, obs: PlayerObservation) {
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
    }

    private fun drawProjectileWireframesAndImpacts(
        shapes: ShapeRenderer,
        obs: PlayerObservation,
        viewport: ViewportWorldBounds,
    ) {
        val projectiles = obs.projectiles
        frameFlameShotsScratch.clear()
        frameNuclearMissilesScratch.clear()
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
                if (isInFlightNuclearOrInterceptorMissile(projectile)) {
                    frameNuclearMissilesScratch.add(projectile)
                    continue
                }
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
                    val pad = projectileCullingPad(areaRadius, projectile.height)
                    if (!viewport.containsPoint(projectile.position.x, projectile.position.y, pad)) continue
                }
                val x = projection.x(projectile.position.x)
                val y = projection.y(projectile.position.y) + (projectile.height * projection.scale).toFloat()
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
    }

    private fun drawDefenseAndNanoBeams(
        shapes: ShapeRenderer,
        frame: SandboxFrame,
        viewport: ViewportWorldBounds,
    ) {
        val defBeams = resources.defenseBeams(frame)
        if (defBeams.isNotEmpty()) {
            shapes.color = Color.CYAN
            for (bi in 0 until defBeams.size) {
                val beam = defBeams[bi]
                if (!viewport.intersectsSegment(beam.start.x, beam.start.y, beam.end.x, beam.end.y, 64.0)) continue
                shapes.line(projection.x(beam.start.x), projection.y(beam.start.y), projection.x(beam.end.x), projection.y(beam.end.y))
            }
        }
    }

    companion object {
        internal fun isInFlightNuclearOrInterceptorMissile(projectile: VisibleProjectile): Boolean =
            projectile.areaRadius == null &&
                projectile.beam == null &&
                (projectile.appearance == ProjectileAppearance.NUCLEAR || projectile.appearance == ProjectileAppearance.INTERCEPTOR)

        internal fun projectileCullingPad(areaRadius: Float?, height: Double): Double =
            (areaRadius?.toDouble() ?: 0.0) + height.coerceAtLeast(0.0) + 128.0

        /**
         * Computes screen-space (`+x` right, `+y` up) forward unit vector for a ballistic nuclear/interceptor
         * missile: blasts straight up `(0, +1)` during vertical silo climb (`height <= 58`), smoothly pitches
         * onto its cruise heading across `58..84`, and tracks exact travel direction at cruising altitude.
         */
        internal fun missileForwardVector(headingDeg: Double, height: Double): Pair<Float, Float> {
            val normHeading = ((headingDeg % 360.0) + 360.0) % 360.0
            val signedDelta = if (normHeading > 180.0) normHeading - 360.0 else normHeading
            val t = ((height - 58.0) / 26.0).coerceIn(0.0, 1.0)
            val effectiveRad = Math.toRadians(signedDelta * t)
            return sin(effectiveRad).toFloat() to cos(effectiveRad).toFloat()
        }

        private val RIPPLE_COLOR_MOVE = Triple(0.31f, 0.91f, 0.59f) // Emerald green
        private val RIPPLE_COLOR_ATTACK_MOVE = Triple(0.95f, 0.38f, 0.29f) // Crimson red
        private val RIPPLE_COLOR_PATROL = Triple(0.30f, 0.78f, 1.00f) // Sky blue (distinct from amber RALLY)
        private val RIPPLE_COLOR_GUARD = Triple(0.26f, 0.86f, 0.82f) // Teal cyan
        private val RIPPLE_COLOR_RALLY = Triple(0.96f, 0.76f, 0.29f) // Amber gold

        internal fun rippleColorRgb(kind: OrderRippleKind): Triple<Float, Float, Float> = when (kind) {
            OrderRippleKind.MOVE -> RIPPLE_COLOR_MOVE
            OrderRippleKind.ATTACK_MOVE -> RIPPLE_COLOR_ATTACK_MOVE
            OrderRippleKind.PATROL -> RIPPLE_COLOR_PATROL
            OrderRippleKind.GUARD -> RIPPLE_COLOR_GUARD
            OrderRippleKind.RALLY -> RIPPLE_COLOR_RALLY
        }

        private fun rippleRed(kind: OrderRippleKind): Float = when (kind) {
            OrderRippleKind.MOVE -> 0.31f
            OrderRippleKind.ATTACK_MOVE -> 0.95f
            OrderRippleKind.PATROL -> 0.30f
            OrderRippleKind.GUARD -> 0.26f
            OrderRippleKind.RALLY -> 0.96f
        }

        private fun rippleGreen(kind: OrderRippleKind): Float = when (kind) {
            OrderRippleKind.MOVE -> 0.91f
            OrderRippleKind.ATTACK_MOVE -> 0.38f
            OrderRippleKind.PATROL -> 0.78f
            OrderRippleKind.GUARD -> 0.86f
            OrderRippleKind.RALLY -> 0.76f
        }

        private fun rippleBlue(kind: OrderRippleKind): Float = when (kind) {
            OrderRippleKind.MOVE -> 0.59f
            OrderRippleKind.ATTACK_MOVE -> 0.29f
            OrderRippleKind.PATROL -> 1.00f
            OrderRippleKind.GUARD -> 0.82f
            OrderRippleKind.RALLY -> 0.29f
        }

        /**
         * Renders 0-frame ground order ripples directly into the active [SpriteBatch] using the
         * shared atlas white pixel + vertex colors (zero `ShapeRenderer` flush, zero offscreen FBO,
         * zero per-frame heap allocation, `ENG-P041-006`).
         */
        internal fun drawOrderRipplesBatched(
            batch: SpriteBatch,
            white: TextureRegion,
            ripples: List<OrderRippleEffect>,
            projection: MapProjection,
            nowNanos: Long,
        ): Int {
            if (ripples.isEmpty()) return 0
            val savedColor = batch.packedColor
            var drawnCount = 0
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
                val cr = rippleRed(r.kind)
                val cg = rippleGreen(r.kind)
                val cb = rippleBlue(r.kind)

                drawBatchedRing(batch, white, cx, cy, outerRadius, 24, 1.8f, cr, cg, cb, (0.92f * fade).coerceIn(0f, 1f))
                drawBatchedRing(batch, white, cx, cy, innerRadius, 16, 1.3f, cr, cg, cb, (0.62f * fade).coerceIn(0f, 1f))
                val cross = 4.5f * (1f - progress * 0.4f)
                val crossAlpha = (0.88f * fade).coerceIn(0f, 1f)
                drawBatchedLineSegment(batch, white, cx - cross, cy, cx + cross, cy, 1.5f, cr, cg, cb, crossAlpha)
                drawBatchedLineSegment(batch, white, cx, cy - cross, cx, cy + cross, 1.5f, cr, cg, cb, crossAlpha)
                drawnCount++
            }
            batch.packedColor = savedColor
            return drawnCount
        }

        private fun drawBatchedRing(
            batch: SpriteBatch,
            white: TextureRegion,
            cx: Float,
            cy: Float,
            radius: Float,
            segments: Int,
            thickness: Float,
            r: Float,
            g: Float,
            b: Float,
            alpha: Float,
        ) {
            if (alpha <= 0.01f || radius <= 0.5f) return
            val step = (Math.PI * 2.0) / segments
            var prevX = cx + radius
            var prevY = cy
            batch.setColor(r, g, b, alpha)
            for (s in 1..segments) {
                val angle = s * step
                val nx = cx + (cos(angle) * radius).toFloat()
                val ny = cy + (sin(angle) * radius).toFloat()
                val dx = nx - prevX
                val dy = ny - prevY
                val len = hypot(dx, dy)
                if (len > 0.05f) {
                    val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                    batch.draw(white, prevX, prevY - thickness * 0.5f, 0f, thickness * 0.5f, len + 0.35f, thickness, 1f, 1f, deg)
                }
                prevX = nx
                prevY = ny
            }
        }

        private fun drawBatchedLineSegment(
            batch: SpriteBatch,
            white: TextureRegion,
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            thickness: Float,
            r: Float,
            g: Float,
            b: Float,
            alpha: Float,
        ) {
            val dx = x2 - x1
            val dy = y2 - y1
            val len = hypot(dx, dy)
            if (len <= 0.05f || alpha <= 0.01f) return
            batch.setColor(r, g, b, alpha)
            val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            batch.draw(white, x1, y1 - thickness * 0.5f, 0f, thickness * 0.5f, len, thickness, 1f, 1f, deg)
        }
    }
}
