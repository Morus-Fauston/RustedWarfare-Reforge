package com.rustedwarfare.reforge.client.render
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import java.util.Collections
import kotlin.math.cos
import kotlin.math.sin
import com.rustedwarfare.reforge.client.*

internal data class AfterburnTrailDrawing(
    val center: Position,
    val scale: Float,
    val alpha: Float,
    val heading: Double,
    val images: UnitAppearance,
)

/** Retained movement effects consume only the authorized player observation (`ENG-P023-003` zero-alloc idle path). */
internal class AfterburnTrailPresentation {
    private data class Particle(
        val unitId: String,
        val center: Position,
        val heading: Double,
        val born: Double,
        val images: UnitAppearance,
    )

    private var identityWorldId: String? = null
    private var identityPlayerId: String? = null
    private var previousTime: Double = Double.NaN
    private val emitters = HashMap<String, Double>()
    private val activeEmitterIdsScratch = HashSet<String>()
    private val particles = ArrayList<Particle>()

    fun reset() {
        previousTime = Double.NaN
        emitters.clear()
        particles.clear()
        activeEmitterIdsScratch.clear()
    }

    fun project(
        view: PlayerObservation,
        resources: SandboxRenderResources,
        unitsById: Map<String, UnitObservation>? = null,
    ): List<AfterburnTrailDrawing> {
        val now = view.simulationTime
        if (identityWorldId != view.worldId || identityPlayerId != view.playerId ||
            (!previousTime.isNaN() && now < previousTime)
        ) {
            identityWorldId = view.worldId
            identityPlayerId = view.playerId
            reset()
        }
        val delta = if (previousTime.isNaN()) 0.0 else now - previousTime
        previousTime = now

        val units = view.units
        var hasMovingTrailUnit = false
        for (i in 0 until units.size) {
            val u = units[i]
            if (u.alive && u.speed != 0.0 && resources.units[u.typeId]?.afterburnTrailImagePath != null) {
                hasMovingTrailUnit = true
                break
            }
        }

        if (!hasMovingTrailUnit && particles.isEmpty()) {
            if (emitters.isNotEmpty()) emitters.clear()
            return emptyList()
        }

        if (particles.isNotEmpty()) {
            val lookup = unitsById ?: UnitSceneProjector.indexUnitsById(view)
            var writeIdx = 0
            for (readIdx in 0 until particles.size) {
                val p = particles[readIdx]
                if (now - p.born < 30.0 && lookup.containsKey(p.unitId)) {
                    particles[writeIdx++] = p
                }
            }
            while (particles.size > writeIdx) {
                particles.removeAt(particles.size - 1)
            }
        }

        if (!hasMovingTrailUnit) {
            if (emitters.isNotEmpty()) emitters.clear()
        } else {
            activeEmitterIdsScratch.clear()
            for (i in 0 until units.size) {
                val unit = units[i]
                if (!unit.alive || unit.speed == 0.0) continue
                val images = resources.units[unit.typeId] ?: continue
                if (images.afterburnTrailImagePath == null) continue
                activeEmitterIdsScratch.add(unit.unitId)
                if (delta > 0.0) {
                    val elapsed = (emitters[unit.unitId] ?: 0.0) + delta
                    emitters[unit.unitId] = elapsed % 4.0
                    var age = elapsed % 4.0
                    if (elapsed < 4.0) continue
                    val angle = Math.toRadians(unit.heading)
                    val cosA = cos(angle)
                    val sinA = sin(angle)
                    val velocity = unit.flightPose?.velocity
                    val vx = velocity?.x ?: 0.0
                    val vy = velocity?.y ?: 0.0
                    val limit = minOf(elapsed, 30.0)
                    while (age < limit) {
                        particles.add(
                            Particle(
                                unit.unitId,
                                Position(
                                    unit.position.x - vx * age + cosA * 10.0 - sinA * 22.0,
                                    unit.position.y - vy * age + sinA * 10.0 + cosA * 22.0 - unit.height,
                                ),
                                unit.heading,
                                now - age,
                                images,
                            ),
                        )
                        particles.add(
                            Particle(
                                unit.unitId,
                                Position(
                                    unit.position.x - vx * age - cosA * 10.0 - sinA * 22.0,
                                    unit.position.y - vy * age - sinA * 10.0 + cosA * 22.0 - unit.height,
                                ),
                                unit.heading,
                                now - age,
                                images,
                            ),
                        )
                        age += 4.0
                    }
                }
            }
            if (emitters.size != activeEmitterIdsScratch.size || !activeEmitterIdsScratch.containsAll(emitters.keys)) {
                emitters.keys.retainAll(activeEmitterIdsScratch)
            }
            activeEmitterIdsScratch.clear()
        }

        if (particles.isEmpty()) return emptyList()
        val out = ArrayList<AfterburnTrailDrawing>(particles.size)
        for (i in 0 until particles.size) {
            val particle = particles[i]
            val age = now - particle.born
            val angle = Math.toRadians(particle.heading)
            out.add(
                AfterburnTrailDrawing(
                    Position(particle.center.x - sin(angle) * 0.2 * age, particle.center.y + cos(angle) * 0.2 * age),
                    (0.7 + 0.7 * age / 30.0).toFloat(),
                    (0.7 * minOf(1.0, age / 6.0) * (1.0 - age / 30.0)).toFloat(),
                    particle.heading,
                    particle.images,
                ),
            )
        }
        return Collections.unmodifiableList(out)
    }
}
