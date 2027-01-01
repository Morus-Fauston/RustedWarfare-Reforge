package com.rustedwarfare.reforge.client.render
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.VisibleUnitWeapon
import kotlin.math.cos
import kotlin.math.sin
import com.rustedwarfare.reforge.client.*

/** Semantic engineering beam category derived purely from read-only observation state. */
internal enum class EngineeringWorkKind {
    /** Constructing or assisting an unfinished building (bright emerald / cyan-green). */
    BUILD,
    /** Repairing a damaged unit or completed building (sky blue / ice cyan). */
    REPAIR,
    /** Reclaiming / dismantling an own building (forge rust orange #DC5A22 / amber red). */
    RECLAIM,
}

/** Semantic color palette for one [EngineeringWorkKind]. */
internal data class EngineeringPalette(
    val outerR: Float,
    val outerG: Float,
    val outerB: Float,
    val midR: Float,
    val midG: Float,
    val midB: Float,
    val coreR: Float,
    val coreG: Float,
    val coreB: Float,
)

/**
 * Fixed-capacity pre-allocated micro-spark pool with strict per-screen particle cap and zero
 * per-frame heap allocations. Excess emission requests are silently dropped while beams remain crisp.
 */
internal class EngineeringSparkPool(val capacity: Int = MAX_SPARKS) {
    private val active = BooleanArray(capacity)
    private val worldX = DoubleArray(capacity)
    private val worldY = DoubleArray(capacity)
    private val velX = DoubleArray(capacity)
    private val velY = DoubleArray(capacity)
    private val ageSec = FloatArray(capacity)
    private val lifeSec = FloatArray(capacity)
    private val kindOrdinal = IntArray(capacity)
    private var cursor = 0
    private var prngState = 0x5EED_CAFE

    var activeCount: Int = 0
        private set

    fun clear() {
        active.fill(false)
        activeCount = 0
        cursor = 0
        prngState = 0x5EED_CAFE
    }

    fun step(deltaSec: Float, paused: Boolean) {
        if (paused || activeCount == 0) return
        val dt = if (deltaSec.isFinite() && deltaSec > 0f) deltaSec.coerceAtMost(0.1f) else return
        var alive = 0
        for (i in 0 until capacity) {
            if (!active[i]) continue
            val nextAge = ageSec[i] + dt
            if (nextAge >= lifeSec[i]) {
                active[i] = false
                continue
            }
            ageSec[i] = nextAge
            worldX[i] += velX[i] * dt
            worldY[i] += velY[i] * dt
            velX[i] *= (1.0 - 2.4 * dt).coerceAtLeast(0.5)
            velY[i] = velY[i] * (1.0 - 2.4 * dt).coerceAtLeast(0.5) + 18.0 * dt
            alive++
        }
        activeCount = alive
    }

    /** Attempts to emit one spark; returns `false` silently when the screen pool is saturated. */
    fun tryEmit(wx: Double, wy: Double, kind: EngineeringWorkKind): Boolean {
        if (activeCount >= capacity) return false
        var slot = -1
        for (probe in 0 until capacity) {
            val idx = (cursor + probe) % capacity
            if (!active[idx]) {
                slot = idx
                cursor = (idx + 1) % capacity
                break
            }
        }
        if (slot < 0) return false
        val angle = nextUnitFloat() * (Math.PI * 2.0)
        val speed = 22.0 + nextUnitFloat() * 44.0
        active[slot] = true
        worldX[slot] = wx
        worldY[slot] = wy
        velX[slot] = cos(angle) * speed
        velY[slot] = sin(angle) * speed - 12.0
        ageSec[slot] = 0f
        lifeSec[slot] = 0.18f + nextUnitFloat() * 0.16f
        kindOrdinal[slot] = kind.ordinal
        activeCount++
        return true
    }

    fun draw(shapes: ShapeRenderer, projection: MapProjection, viewport: ViewportWorldBounds) {
        if (activeCount == 0) return
        val scale = projection.scale.toFloat()
        for (i in 0 until capacity) {
            if (!active[i]) continue
            val wx = worldX[i]
            val wy = worldY[i]
            if (!viewport.containsPoint(wx, wy, 48.0)) continue
            val progress = (ageSec[i] / lifeSec[i]).coerceIn(0f, 1f)
            val fade = 1f - progress
            val sx = projection.x(wx)
            val sy = projection.y(wy)
            if (!sx.isFinite() || !sy.isFinite()) continue
            val palette = EngineeringFxRenderer.paletteFor(EngineeringWorkKind.entries[kindOrdinal[i]])
            val r = (1.6f * scale * (0.55f + 0.45f * fade)).coerceIn(1.0f, 3.0f)
            shapes.setColor(palette.midR, palette.midG, palette.midB, 0.88f * fade)
            shapes.circle(sx, sy, r, 6)
            shapes.setColor(palette.coreR, palette.coreG, palette.coreB, 0.95f * fade)
            shapes.circle(sx, sy, r * 0.5f, 6)
        }
    }

    private fun nextUnitFloat(): Float {
        var x = prngState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        prngState = x
        return ((x ushr 8) and 0xFFFFFF) / 16777216f
    }

    companion object {
        const val MAX_SPARKS: Int = 96
    }
}

/**
 * Pure client-side composite engineering FX renderer (`G2`):
 * - Three semantic beam palettes: BUILD (emerald/cyan-green), REPAIR (sky blue/ice cyan),
 *   RECLAIM (forge rust orange `#DC5A22`/amber red);
 * - Multi-layer translucent halo + bright core nano beams;
 * - Deterministic sweeping weld point + pulsing contact glow;
 * - Pre-allocated capped micro-spark pool (zero per-frame heap allocations, frozen when paused);
 * - Subtle bottom-up construction scanline over unfinished buildings.
 */
internal class EngineeringFxRenderer(
    private val resources: SandboxRenderResources,
    private val projection: MapProjection,
) {
    internal val sparkPool = EngineeringSparkPool()
    private var effectClockSec: Float = 0f
    private var sparkEmitAccumSec: Float = 0f

    fun clear() {
        sparkPool.clear()
        effectClockSec = 0f
        sparkEmitAccumSec = 0f
    }

    fun drawEngineeringFx(
        shapes: ShapeRenderer,
        context: BattlefieldFrameContext,
        deltaSec: Float,
        paused: Boolean,
    ) {
        val safeDt = if (!paused && deltaSec.isFinite() && deltaSec > 0f) deltaSec.coerceAtMost(0.1f) else 0f
        if (!paused) {
            effectClockSec = (effectClockSec + safeDt) % 3600f
            sparkEmitAccumSec += safeDt
        }
        val shouldEmitSparkBurst = !paused && sparkEmitAccumSec >= SPARK_EMIT_INTERVAL_SEC
        if (shouldEmitSparkBurst) {
            sparkEmitAccumSec %= SPARK_EMIT_INTERVAL_SEC
        }
        sparkPool.step(safeDt, paused)

        val obs = context.observation
        val units = obs.units
        val unitsById = context.unitsById
        val weaponsByUnitId = context.weaponsByUnitId
        val viewport = context.viewportBounds
        val scale = projection.scale.toFloat()

        var hasAnyVisual = sparkPool.activeCount > 0
        if (!hasAnyVisual) {
            for (ui in 0 until units.size) {
                val u = units[ui]
                if (!u.alive || u.carriedBy != null) continue
                if (u.constructionTargetId != null || (u.constructionProgress > 0f && u.constructionProgress < 1f)) {
                    hasAnyVisual = true
                    break
                }
            }
        }
        if (!hasAnyVisual) return

        val gl = Gdx.gl
        gl?.glEnable(GL20.GL_BLEND)
        gl?.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
        shapes.begin(ShapeRenderer.ShapeType.Filled)
        try {
            // 1. Bottom-up construction scanline on unfinished visible buildings
            for (ui in 0 until units.size) {
                val u = units[ui]
                if (!u.alive || u.carriedBy != null || u.attachment != null) continue
                val progress = u.constructionProgress
                if (progress <= 0.001f || progress >= 0.999f) continue
                val def = resources.units[u.typeId] ?: continue
                if (!def.isDrawn(u) || !context.isUnitInViewport(u, def)) continue
                val center = u.displayedBodyPosition()
                val cx = projection.x(center.x)
                val cy = projection.y(center.y)
                if (!cx.isFinite() || !cy.isFinite()) continue
                val radius = (def.displayRadius * projection.scale).toFloat().coerceAtLeast(8f)
                val boxW = radius * 1.85f
                val boxH = radius * 1.85f
                val left = cx - boxW * 0.5f
                val bottom = cy - boxH * 0.5f
                val scanY = bottom + boxH * progress.coerceIn(0f, 1f)
                val glowBandH = (boxH * 0.16f).coerceIn(3f, 10f)
                val pulse = 0.72f + 0.28f * sin(effectClockSec * 7.5f + (u.unitId.hashCode() and 0xFF) * 0.1f)

                shapes.setColor(0.18f, 0.92f, 0.58f, 0.13f * pulse)
                shapes.rect(left, (scanY - glowBandH).coerceAtLeast(bottom), boxW, (scanY - (scanY - glowBandH).coerceAtLeast(bottom)).coerceAtLeast(1f))
                shapes.setColor(0.68f, 1.0f, 0.84f, 0.78f * pulse)
                shapes.rect(left, scanY - 1f, boxW, 2f)
            }

            // 2. Three-color composite nano beams + sweeping weld points
            for (ui in 0 until units.size) {
                val worker = units[ui]
                if (!worker.alive || worker.carriedBy != null) continue
                val targetId = worker.constructionTargetId ?: continue
                val target = unitsById[targetId] ?: continue
                if (!target.alive || target.carriedBy != null) continue

                val startWorld = resolveBeamStartWorld(worker, weaponsByUnitId[worker.unitId])
                val targetCenter = target.displayedBodyPosition()
                if (!viewport.intersectsSegment(startWorld.x, startWorld.y, targetCenter.x, targetCenter.y, 96.0)) continue

                val targetDef = resources.units[target.typeId]
                val targetWorldRadius = (targetDef?.displayRadius ?: 12.0).coerceIn(6.0, 48.0)
                val phaseSeed = (worker.unitId.hashCode() and 0x3FF) * 0.0173f
                val sweep = sin(effectClockSec * 4.6f + phaseSeed).toDouble()
                val sweepY = cos(effectClockSec * 2.9f + phaseSeed * 1.7f).toDouble()
                val weldWorldX = targetCenter.x + sweep * targetWorldRadius * 0.52
                val weldWorldY = targetCenter.y + sweepY * targetWorldRadius * 0.32

                val sx = projection.x(startWorld.x)
                val sy = projection.y(startWorld.y)
                val ex = projection.x(weldWorldX)
                val ey = projection.y(weldWorldY)
                if (!sx.isFinite() || !sy.isFinite() || !ex.isFinite() || !ey.isFinite()) continue

                val kind = classifyWorkKind(worker, target)
                val palette = paletteFor(kind)
                val pulse = 0.82f + 0.18f * sin(effectClockSec * 14f + phaseSeed)

                val outerW = (5.2f * scale).coerceIn(3.4f, 9.0f)
                val midW = (2.5f * scale).coerceIn(1.7f, 4.6f)
                val coreW = (1.15f * scale).coerceIn(0.85f, 2.2f)

                shapes.setColor(palette.outerR, palette.outerG, palette.outerB, 0.28f * pulse)
                shapes.rectLine(sx, sy, ex, ey, outerW)
                shapes.setColor(palette.midR, palette.midG, palette.midB, 0.64f * pulse)
                shapes.rectLine(sx, sy, ex, ey, midW)
                shapes.setColor(palette.coreR, palette.coreG, palette.coreB, 0.96f)
                shapes.rectLine(sx, sy, ex, ey, coreW)

                // Sweeping weld point highlight pulse on target surface
                val weldOuterR = (4.6f * scale * pulse).coerceIn(2.6f, 7.5f)
                val weldCoreR = (2.0f * scale * pulse).coerceIn(1.2f, 3.6f)
                shapes.setColor(palette.outerR, palette.outerG, palette.outerB, 0.42f * pulse)
                shapes.circle(ex, ey, weldOuterR, 12)
                shapes.setColor(palette.coreR, palette.coreG, palette.coreB, 0.96f)
                shapes.circle(ex, ey, weldCoreR, 10)

                // Emit throttled micro-sparks (silently skipped when pool reaches screen cap)
                if (shouldEmitSparkBurst) {
                    sparkPool.tryEmit(weldWorldX, weldWorldY, kind)
                }
            }

            // 3. Draw active pooled micro-sparks
            sparkPool.draw(shapes, projection, viewport)
        } finally {
            shapes.end()
        }
    }

    private fun resolveBeamStartWorld(worker: UnitObservation, unitWeapons: List<VisibleUnitWeapon>?): Position {
        val nanoName = resources.units[worker.typeId]?.nanoWeaponName
        if (nanoName != null && unitWeapons != null) {
            var matched: VisibleUnitWeapon? = null
            var count = 0
            for (i in 0 until unitWeapons.size) {
                val w = unitWeapons[i]
                if (w.weaponName == nanoName) {
                    matched = w
                    count++
                }
            }
            if (count == 1 && matched != null) {
                return Position(matched.muzzle.x, matched.muzzle.y - worker.height)
            }
        }
        val body = worker.displayedBodyPosition()
        return Position(body.x, body.y - worker.height)
    }

    companion object {
        private const val SPARK_EMIT_INTERVAL_SEC: Float = 0.055f

        private val BUILD_PALETTE = EngineeringPalette(
            outerR = 0.14f, outerG = 0.88f, outerB = 0.52f,
            midR = 0.30f, midG = 0.96f, midB = 0.64f,
            coreR = 0.82f, coreG = 1.0f, coreB = 0.90f,
        )
        private val REPAIR_PALETTE = EngineeringPalette(
            outerR = 0.18f, outerG = 0.72f, outerB = 0.98f,
            midR = 0.40f, midG = 0.86f, midB = 1.0f,
            coreR = 0.84f, coreG = 0.97f, coreB = 1.0f,
        )
        /** Forge Rust Orange (`#DC5A22`) / amber-red warning palette for dismantling/reclaim. */
        private val RECLAIM_PALETTE = EngineeringPalette(
            outerR = 0.863f, outerG = 0.353f, outerB = 0.133f,
            midR = 0.98f, midG = 0.54f, midB = 0.20f,
            coreR = 1.0f, coreG = 0.84f, coreB = 0.48f,
        )

        /** Classifies an active builder beam into BUILD / REPAIR / RECLAIM using only observation fields. */
        fun classifyWorkKind(worker: UnitObservation, target: UnitObservation): EngineeringWorkKind {
            val headKind = worker.tasks.firstOrNull()?.kind
            if (headKind == UnitTaskKind.RECLAIM) return EngineeringWorkKind.RECLAIM
            if (target.constructionProgress < 1f) return EngineeringWorkKind.BUILD
            return EngineeringWorkKind.REPAIR
        }

        internal fun paletteFor(kind: EngineeringWorkKind): EngineeringPalette = when (kind) {
            EngineeringWorkKind.BUILD -> BUILD_PALETTE
            EngineeringWorkKind.REPAIR -> REPAIR_PALETTE
            EngineeringWorkKind.RECLAIM -> RECLAIM_PALETTE
        }
    }
}
