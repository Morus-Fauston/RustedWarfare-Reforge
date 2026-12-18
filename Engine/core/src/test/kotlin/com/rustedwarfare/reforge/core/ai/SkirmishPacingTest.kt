package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.content.MovementType
import java.security.MessageDigest
import kotlin.test.*

class SkirmishPacingTest {
    @Test
    fun sparseChecksMatchEveryTileOfTheAuthorizedThroatMask() {
        val wall = (0..63).filter { it !in 15..19 }.map { 21 to it }.toSet()
        val input = TacticalBattle.scenario(72, 64, listOf(14 to 18, 58 to 44), water = wall)
        val sim = TacticalBattle.open(input)
        var gates = 0
        try {
            sim.registerAiController(sim.world, "p1", object : AiController {
                override val id = "terrain"
                lateinit var seat: AiMatchContext
                override fun onMatchStart(context: AiMatchContext) { seat = context }
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                    for (type in MovementType.entries) {
                        if (type == MovementType.NONE) continue
                        val terrain = seat.navigationTerrain(type)
                        for (y in 0 until 64) for (x in 0 until 72) {
                            val expected = terrain.isGateThroat(x, y)
                            if (expected) gates++
                            assertEquals(expected, AiPlacementTerrainPredicates.isGate(terrain, x, y))
                        }
                    }
                }
            })
            repeat(3) { sim.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            assertTrue(gates > 0)
        } finally { sim.close() }
    }

    @Test
    fun sixSeatsOnFoggedLargeMapReplayAtFourStepsPerFrame() {
        for (cohorts in listOf(false, true)) {
            val single = run(1, cohorts, 120)
            assertEquals(single, run(4, cohorts, 120))
            assertEquals(single, run(8, cohorts, 120))
        }
    }

    companion object {
        internal fun scenario(): Scenario {
            val starts = listOf(25 to 25, 160 to 25, 310 to 25, 25 to 310, 160 to 310, 310 to 310)
            val armies = starts.flatMapIndexed { i, (x, y) ->
                List(12) { n ->
                    UnitSpawn("wing$i-$n", "p${i + 1}", "c_tank", Position(x * 20.0 + n * 35 - 180, y * 20.0 + 160), 0.0)
                }
            }
            return TacticalBattle.scenario(350, 350, starts, armies)
        }

        private fun distribution(data: List<Long>): String {
            val sorted = data.sorted()
            val p95 = sorted[(95 * sorted.size - 1) / 100]
            return "${sorted.size},${sorted.average()},${sorted[sorted.size / 2]},$p95,${sorted.last()}"
        }

        private fun run(threads: Int, cohorts: Boolean, frames: Int): String {
            val input = scenario()
            val sim = TacticalBattle.open(input, threads)
            val digest = MessageDigest.getInstance("SHA-256")
            val decisions = LongArray(frames * 4)
            val steps = LongArray(frames * 4)
            val active = mutableSetOf<String>()
            val initial = input.units.associate { it.unitId to it.position }
            val departed = mutableSetOf<String>()
            val rallied = mutableSetOf<String>()
            val engaged = mutableSetOf<String>()
            var step = 0
            try {
                for (player in input.players) {
                    val ai = BasicSkirmishAiController(BasicAiProfile.HARD, useCohorts = cohorts)
                    sim.registerAiController(sim.world, player.playerId, object : AiController by ai {
                        override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                            val start = System.nanoTime()
                            ai.onStep(observation, sink)
                            decisions[step] += System.nanoTime() - start
                            active.add(observation.playerId)
                            assertNotNull(observation.vision)
                        }
                    })
                }
                repeat(frames) {
                    repeat(4) {
                        val start = System.nanoTime()
                        val frame = sim.advance(Step(step.toLong(), 1.0, "sim-tick"))
                        steps[step] = System.nanoTime() - start
                        EngP027006MultiCoreAuditSupport.feedWorldState(digest, sim)
                        for (unit in frame.units) {
                            if (unit.attackTargetId != null) engaged.add(unit.unitId)
                            val origin = initial[unit.unitId]
                            if (origin != null && kotlin.math.hypot(unit.position.x - origin.x, unit.position.y - origin.y) > 200) {
                                departed.add(unit.unitId)
                            }
                            for (task in unit.tasks) {
                                if (task.kind == UnitTaskKind.RALLY_WAIT) rallied.add(unit.unitId)
                                digest.update(task.toString().toByteArray())
                            }
                        }
                        step++
                    }
                }
                assertEquals(6, active.size)
                println("departed=${departed.size} rallied=${rallied.size} engaged=${engaged.size}")
                assertTrue(departed.isNotEmpty())
                assertEquals(cohorts, rallied.isNotEmpty())
                for ((window, range) in steps.indices.chunked(480).withIndex()) {
                    val times = range.map { decisions[it] }
                    val whole = range.map { steps[it] }
                    val label = "threads=$threads squads=$cohorts window=$window"
                    println("$label ai ${distribution(times)}")
                    println("$label active ${distribution(times.filter { it > 0 })}")
                    println("$label step ${distribution(whole)}")
                    println("$label frame ${distribution(whole.chunked(4).map { it.sum() })}")
                }
                val hash = EngP027006MultiCoreAuditSupport.digestHex(digest)
                println("threads=$threads squads=$cohorts ticks=$step hash=$hash")
                return hash
            } finally {
                sim.close()
            }
        }

        /** CSV columns are sample count, mean, median, P95 and maximum, all durations in ns.
         * Includes a separate JVM warmup run. Only simulation work is timed, excluding rendering and hashing. */
        @JvmStatic
        fun main(args: Array<String>) {
            val cohorts = args.first().toBooleanStrict()
            val threads = args[1].toInt()
            val frames = args[2].toInt().also { require(it >= 120 && it % 120 == 0) }
            run(threads, cohorts, frames)
            println("measured")
            repeat(args[3].toInt()) { run(threads, cohorts, frames) }
        }
    }
}
