package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.*
import java.security.MessageDigest
import kotlin.test.*

class TacticalSectorBudgetTest {
    @Test
    fun staggeredSixSeatFogBattleHasBoundedWorkAndReplaysEveryTick() {
        val starts = listOf(25 to 25, 160 to 25, 310 to 25, 25 to 310, 160 to 310, 310 to 310)
        val armies = starts.flatMapIndexed { i, (x, y) ->
            List(12) { n ->
                UnitSpawn("wing$i-$n", "p${i + 1}", "c_tank", Position(x * 20.0 + n * 35 - 180, y * 20.0 + 160), 0.0)
            }
        }
        val scenario = TacticalBattle.scenario(350, 350, starts, armies)
        fun run(threads: Int): String {
            val sim = TacticalBattle.open(scenario, threads)
            val chain = MessageDigest.getInstance("SHA-256")
            val timings = mutableListOf<Long>()
            val active = mutableSetOf<Long>()
            val seats = mutableSetOf<String>()
            try {
                for (player in scenario.players) {
                    val ai = BasicSkirmishAiController(BasicAiProfile.HARD)
                    sim.registerAiController(sim.world, player.playerId, object : AiController by ai {
                        private lateinit var probe: TacticalSectorMap
                        private lateinit var seat: AiMatchContext

                        override fun onMatchStart(context: AiMatchContext) {
                            seat = context
                            probe = TacticalSectorMap(context)
                            ai.onMatchStart(context)
                        }

                        override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                            // Time just the sector pass over the same filtered inputs. Exclude projection and checks.
                            val own = observation.units.filter { it.alive && it.ownerPlayerId == seat.playerId }
                            val enemies = observation.units.filter { it.alive && seat.isHostile(it.ownerPlayerId) }
                            val start = System.nanoTime()
                            probe.update(observation, own, enemies)
                            timings.add(System.nanoTime() - start)
                            ai.onStep(observation, sink)
                            val map = (ai.tacticalModule as AiTacticalSquadCoordinator).sectors
                            assertEquals(observation.stepIndex, map.step)
                            assertTrue(active.add(map.step), "Multiple seats updated on step ${map.step}")
                            seats.add(observation.playerId)
                            assertNotNull(observation.vision)
                            assertEquals(484, map.size)
                            assertTrue(map.projectedTiles in 1..TacticalSectorMap.MAX_VISIBLE_TILES)
                            assertTrue(map.candidates <= TacticalSectorMap.MAX_CANDIDATES)
                            assertTrue(map.queries <= TacticalSectorMap.MAX_QUERIES)

                            for (i in 0 until map.size) {
                                val cell = map.at(i)
                                assertEquals(cell, probe.at(i))
                                chain.update(cell.toString().toByteArray())
                            }
                        }
                    })
                }
                for (s in 0L until 1120L) {
                    sim.advance(Step(s, 1.0, "sim-tick"))
                    EngP027006MultiCoreAuditSupport.feedWorldState(chain, sim)
                }
                assertEquals(6, seats.size)
                assertTrue(timings.size >= 120, "Only ${timings.size} updates")
                timings.drop(30).chunked(30).forEachIndexed { window, values ->
                    val sorted = values.sorted()
                    val p95 = sorted[(sorted.size * 95 - 1) / 100]
                    if (System.getenv("CHECK_SECTOR_TIMINGS") == "true") {
                        assertTrue(sorted[sorted.size / 2] < 500000 && p95 < 500000, "sector ns: $sorted")
                    }
                    println("sector ns threads=$threads window=$window n=${values.size} median=${sorted[sorted.size / 2]} p95=$p95 max=${sorted.last()}")
                }
                return EngP027006MultiCoreAuditSupport.digestHex(chain)
            } finally {
                sim.close()
            }
        }
        val baseline = run(1)
        assertEquals(baseline, run(4))
        assertEquals(baseline, run(8))
    }
}
