package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.GroundRules
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

class EngP018003ClientFogPreviewTest {
    @Test
    fun `SkirmishFogMode maps 1-to-1 with SandboxMode including BASIC_FOG`() {
        assertEquals(SandboxMode.NO_FOG, SkirmishFogMode.NONE.toCurrentSandboxMode())
        assertEquals(SandboxMode.BASIC_FOG, SkirmishFogMode.BASIC_TERRAIN.toCurrentSandboxMode())
        assertEquals(SandboxMode.MEMORY, SkirmishFogMode.MEMORY.toCurrentSandboxMode())
        assertEquals(SandboxMode.HARDCORE, SkirmishFogMode.HARDCORE.toCurrentSandboxMode())

        for (fog in SkirmishFogMode.entries) {
            assertEquals(fog, SkirmishFogMode.fromSandboxMode(fog.toCurrentSandboxMode()))
        }
    }

    @Test
    fun `SandboxSession BASIC_FOG reveals static terrain while hiding unseen buildings and unexplored ground previews`() {
        val base = NautilusSandboxScene.scenario()
        val origMap = base.map
        val cliffGid = 99999 // Unowned non-zero GID: TerrainFrameCell.known == true & GroundRules.blocked(HOVER) == true
        val staticCliff = 8 to 3 // (170.0, 70.0): distance ~481.7px (> 440px sight, <= 500px launch range)
        val blocked = BooleanArray(origMap.widthTiles * origMap.heightTiles) { idx ->
            val c = idx % origMap.widthTiles
            val r = idx / origMap.widthTiles
            (c to r) == staticCliff || origMap.blocking.isBlocked(c, r)
        }
        val gids = IntArray(origMap.widthTiles * origMap.heightTiles) { idx ->
            val c = idx % origMap.widthTiles
            val r = idx / origMap.widthTiles
            if ((c to r) == staticCliff) cliffGid else origMap.groundGids[idx]
        }
        val customMap = MapDefinition(
            origMap.widthTiles,
            origMap.heightTiles,
            origMap.tileWidth,
            origMap.tileHeight,
            origMap.tileSets,
            gids,
            BlockingGrid(origMap.widthTiles, origMap.heightTiles, blocked),
        )
        val motherPos = Position(210.0, 550.0)
        val cliffTarget = Position(170.0, 70.0)
        val hiddenBuildingTarget = Position(250.0, 70.0) // Also ~481.7px (> 440px sight, <= 500px launch range)
        val scene = base.copy(
            map = customMap,
            units = listOf(
                UnitSpawn("mother", "p1", "nautilusSubmarineLand", motherPos, 90.0),
                UnitSpawn("enemy-cc", "p2", "commandCenter", hiddenBuildingTarget, 90.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("mother" to 8L, "enemy-cc" to 9L), 10L),
        )

        // 1. In MEMORY fog: static cliff at (8, 3) is unexplored (`!known`), so previewGroundAction MUST NOT leak static cliff!
        SandboxSession(scene, options = SandboxOptions(SandboxMode.MEMORY)).use { memorySession ->
            val cliffCell = memorySession.frame.terrain[3 * customMap.widthTiles + 8]
            assertFalse(cliffCell.known)
            assertFalse(cliffCell.visible)
            memorySession.select(motherPos)
            val cliffPreview = assertNotNull(memorySession.previewGroundAction("launchScoutBot", cliffTarget))
            assertTrue(cliffPreview.valid, "MEMORY fog preview must not leak unexplored static cliff: $cliffPreview")
            val hiddenBldPreview = assertNotNull(memorySession.previewGroundAction("launchScoutBot", hiddenBuildingTarget))
            assertTrue(hiddenBldPreview.valid, "MEMORY fog preview must not leak unseen enemy building: $hiddenBldPreview")
        }

        // 2. In BASIC_FOG: static terrain IS known at start (`known = true, visible = false`), so static cliff is blocked,
        //    while hidden enemy building at (250, 70) remains completely unrevealed (`valid = true`)!
        SandboxSession(scene, options = SandboxOptions(SandboxMode.BASIC_FOG)).use { basicSession ->
            assertTrue(basicSession.frame.terrain.all { it.known }, "All static cells must be known at opening in BASIC_FOG")
            val cliffCell = basicSession.frame.terrain[3 * customMap.widthTiles + 8]
            assertTrue(cliffCell.known)
            assertFalse(cliffCell.visible)
            assertEquals(cliffGid, cliffCell.gid)
            assertTrue(basicSession.observation.units.none { it.unitId == "enemy-cc" })

            basicSession.select(motherPos)
            val cliffPreview = assertNotNull(basicSession.previewGroundAction("launchScoutBot", cliffTarget))
            assertFalse(cliffPreview.valid, "BASIC_FOG knows opening static cliff and blocks preview")
            val hiddenBldPreview = assertNotNull(basicSession.previewGroundAction("launchScoutBot", hiddenBuildingTarget))
            assertTrue(hiddenBldPreview.valid, "BASIC_FOG must NOT leak unseen enemy building in preview")
        }
    }
}
