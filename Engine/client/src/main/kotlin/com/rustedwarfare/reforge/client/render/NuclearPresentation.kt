package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.sim.*
import java.util.Collections
import com.rustedwarfare.reforge.client.*

internal enum class NuclearEffectKind { TRAIL, LAUNCH, INTERCEPTION, EXPLOSION }
internal data class NuclearEffectDrawing(
    val kind: NuclearEffectKind,
    val center: Position,
    val height: Double,
    val radius: Float,
    val alpha: Float,
)

/** Retains only effects witnessed in this player's published view and simulation timeline (`ENG-P023-003` zero-alloc idle path). */
internal class NuclearPresentation {
    private data class Particle(val kind: NuclearEffectKind, val center: Position, val height: Double, val born: Double)

    private var identityWorldId: String? = null
    private var identityPlayerId: String? = null
    private var previousTime: Double = Double.NaN
    private var sample: String? = null
    private val emitters = HashMap<String, Double>()
    private val liveTokensScratch = HashSet<String>()
    private val particles = ArrayList<Particle>()

    private fun lifetime(kind: NuclearEffectKind): Double = when (kind) {
        NuclearEffectKind.TRAIL -> 30.0
        NuclearEffectKind.LAUNCH -> 20.0
        NuclearEffectKind.INTERCEPTION -> 90.0
        NuclearEffectKind.EXPLOSION -> 120.0
    }

    private fun isNuclearOrInterceptor(appearance: ProjectileAppearance): Boolean =
        appearance == ProjectileAppearance.NUCLEAR || appearance == ProjectileAppearance.INTERCEPTOR

    fun reset() {
        previousTime = Double.NaN
        emitters.clear()
        particles.clear()
        sample = null
        liveTokensScratch.clear()
    }

    fun project(view: PlayerObservation): List<NuclearEffectDrawing> {
        val now = view.simulationTime
        if (identityWorldId != view.worldId || identityPlayerId != view.playerId ||
            (!previousTime.isNaN() && now < previousTime)
        ) {
            identityWorldId = view.worldId
            identityPlayerId = view.playerId
            reset()
        }
        previousTime = now

        if (particles.isNotEmpty()) {
            var writeIdx = 0
            for (readIdx in 0 until particles.size) {
                val p = particles[readIdx]
                if (now - p.born < lifetime(p.kind)) {
                    particles[writeIdx++] = p
                }
            }
            while (particles.size > writeIdx) {
                particles.removeAt(particles.size - 1)
            }
        }

        if (sample != view.sampleId) {
            sample = view.sampleId
            val projectiles = view.projectiles
            var hasNuclearMissile = false
            for (i in 0 until projectiles.size) {
                val shot = projectiles[i]
                if (shot.areaRadius == null && isNuclearOrInterceptor(shot.appearance)) {
                    hasNuclearMissile = true
                    break
                }
            }
            if (!hasNuclearMissile) {
                if (emitters.isNotEmpty()) emitters.clear()
            } else {
                liveTokensScratch.clear()
                for (i in 0 until projectiles.size) {
                    val shot = projectiles[i]
                    if (shot.areaRadius == null && isNuclearOrInterceptor(shot.appearance)) {
                        liveTokensScratch.add(shot.token)
                        val prevEmit = emitters[shot.token]
                        if (prevEmit == null || now - prevEmit >= 3.0) {
                            particles.add(Particle(NuclearEffectKind.TRAIL, shot.position, shot.height, now))
                            emitters[shot.token] = now
                        }
                    }
                }
                if (emitters.size != liveTokensScratch.size || !liveTokensScratch.containsAll(emitters.keys)) {
                    emitters.keys.retainAll(liveTokensScratch)
                }
                liveTokensScratch.clear()
            }

            val events = view.projectileEvents
            for (i in 0 until events.size) {
                val event = events[i]
                val kind = when {
                    event.kind == "born" && event.areaRadius == null && isNuclearOrInterceptor(event.appearance) ->
                        NuclearEffectKind.LAUNCH
                    event.kind == "intercepted" && event.appearance == ProjectileAppearance.NUCLEAR ->
                        NuclearEffectKind.INTERCEPTION
                    event.kind == "impact" && event.appearance == ProjectileAppearance.NUCLEAR ->
                        NuclearEffectKind.EXPLOSION
                    else -> null
                }
                if (kind != null) {
                    particles.add(Particle(kind, event.position, event.height, now))
                }
            }
        }

        if (particles.isEmpty()) return emptyList()
        val out = ArrayList<NuclearEffectDrawing>(particles.size)
        for (i in 0 until particles.size) {
            val p = particles[i]
            val age = now - p.born
            val progress = age / lifetime(p.kind)
            val radius = when (p.kind) {
                NuclearEffectKind.TRAIL -> (2 + 4 * progress).toFloat()
                NuclearEffectKind.LAUNCH -> (8 + 24 * progress).toFloat()
                NuclearEffectKind.INTERCEPTION -> (5 + 22 * progress).toFloat()
                NuclearEffectKind.EXPLOSION -> (18 + 120 * progress).toFloat()
            }
            out.add(NuclearEffectDrawing(p.kind, p.center, p.height, radius, (1 - progress).toFloat()))
        }
        return Collections.unmodifiableList(out)
    }
}
