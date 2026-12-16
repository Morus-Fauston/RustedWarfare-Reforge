package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.VisionCell
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.sim.*
import kotlin.random.Random
import kotlin.test.*

class TacticalSectorMapTest {
    private val defs = EngP022005MatchAuditSupport.corePack.first
    private fun context(w: Int, h: Int) = AiMatchContext(
        "a", "a", listOf(AiSeatSummary("b", "b", PlayerControl.AI)), emptyMap(), defs,
        defs.mapValues { it.value.aiIntrospection() }, Random(42),
        AiMatchRulesSummary(MatchWinMode.STANDARD, true, 1f, 1000, w, h, 20, 24),
    ) { error("Sector observation must not query navigation") }

    @Test
    fun fogRetainsContactUntilItsActualTileIsSeenAndLossesDecayIndependently() {
        val map = TacticalSectorMap(context(60, 40))
        val point = Position(50.0, 60.0)
        val fleet = defs.values.first { it.movement.type == MovementType.WATER && it.aiIntrospection().canAttackUnits }
        fun unit(id: String, owner: String, type: String) =
            UnitObservation(id, owner, type, point, 0.0, 0.0, 0.0, null, emptyList(), MovementState.IDLE)
        val own = unit("scout", "a", "c_tank")
        val hostiles = listOf(unit("tower", "b", "c_turret_t1"), unit("aa", "b", "c_antiAirTurret"),
            unit("ship", "b", fleet.id))
        fun observe(step: Long, visible: List<VisionCell>, friends: List<UnitObservation>, enemies: List<UnitObservation>) {
            val sight = VisionSnapshot("w", "a", step, visible, visible)
            map.update(PlayerObservation("s", "w", "battle", "a", step, step.toDouble(), sight, null,
                friends + enemies, emptyList(), emptyList()), friends, enemies)
        }
        val tile = listOf(VisionCell(2, 2))
        observe(1, tile, listOf(own), hostiles)
        val first = map.at(point)
        assertTrue(first.ground > 0 && first.air > 0 && first.water > 0)
        assertEquals(0L, first.staleness)
        map.recordSetback(point)
        observe(61, emptyList(), emptyList(), emptyList())
        val after = map.at(0)
        assertEquals(60L, after.staleness)
        assertTrue(after.ground > 0 && after.ground < first.ground)
        assertTrue(after.losses > 0 && after.resistance > 0)
        observe(121, listOf(VisionCell(8, 8)), emptyList(), emptyList())
        assertTrue(map.at(0).ground > 0)
        observe(181, tile, emptyList(), emptyList())
        val cleared = map.at(0)
        assertEquals(0.0, cleared.ground + cleared.air + cleared.water + cleared.resistance)
        assertTrue(cleared.losses < after.losses)
        map.recordSetback(point)
        observe(30000, emptyList(), emptyList(), emptyList())
        assertEquals(0.0, map.at(0).resistance + map.at(0).losses)
    }

    @Test
    fun visibilityPulseAtFarCornerAndUnrestrictedVisionAreNotLostBetweenScans() {
        for (width in listOf(350, 368)) checkFlash(width)
    }

    private fun checkFlash(width: Int) {
        val map = TacticalSectorMap(context(width, width))
        fun observe(step: Long, sight: VisionSnapshot?) = map.update(
            PlayerObservation("s", "w", "battle", "a", step, step.toDouble(), sight, null,
                emptyList(), emptyList(), emptyList()), emptyList(), emptyList(),
        )
        observe(1, VisionSnapshot("w", "a", 1, emptyList(), listOf(VisionCell(width - 1, width - 1))))
        observe(11, VisionSnapshot("w", "a", 2, emptyList(), emptyList()))
        assertEquals(10L, map.staleness(map.size - 1))
        observe(21, null)
        assertTrue((0 until map.size).all { map.staleness(it) == 0L })
    }

    @Test
    fun physicalCellsIncludeRemaindersAndRespectNonSquareTiles() {
        for ((w, h) in listOf(60 to 40, 350 to 350)) {
            val map = TacticalSectorMap(context(w, h))
            assertEquals(if (w == 60) 4 else 22, map.columns)
            assertEquals(if (h == 40) 3 else 22, map.rows)
            assertEquals(0, map.index(Position(319.99, 383.99)))
            assertEquals(map.columns + 1, map.index(Position(320.0, 384.0)))
            assertEquals(map.size - 1, map.index(Position(w * 20.0 - 1, h * 24.0 - 1)))
            for (i in 0 until map.size) {
                val center = map.center(i)
                assertTrue(center.x < w * 20 && center.y < h * 24)
                assertEquals(i, map.index(center))
            }
        }
    }
}
