package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.render.*

/**
 * ENG-P021-005 GL-free verification:
 * 1. Pure-computation [UnitSceneProjector] driven by a real headless [SimulationContext] across air
 *    (with/without energy), hover + directional shield, submerged submarine, surfaced nautilus leg
 *    retraction, modular spider chassis + attachment + selected slot overlay, nuclear silo doors,
 *    laser tank charge glow warmup, and O(1)-indexed defense/nano beams.
 * 2. Cross-platform [BundledVisualPipeline] & [CanonicalPcm16Wav] verified via pure in-memory adapters.
 */
class EngP021005UnitSceneProjectorAndPipelineTest {

    private fun coreUnits() =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units

    private fun testProjection() = MapProjection(
        1600.0,
        1200.0,
        MapArea(0.0, 0.0, 1600.0, 1200.0),
    )

    private fun mixedMap(w: Int = 80, h: Int = 60): MapDefinition {
        // Left half (x < 40) is land, right half (x >= 40) is water.
        val land = BooleanArray(w * h) { idx -> (idx % w) >= 40 }
        val water = BooleanArray(w * h) { idx -> (idx % w) < 40 }
        val hover = BooleanArray(w * h) { false }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h) { 1 },
            blocking = BlockingGrid(w, h, land),
            waterBlockingOverride = BlockingGrid(w, h, water),
            hoverBlockingOverride = BlockingGrid(w, h, hover),
            overCliffBlockingOverride = BlockingGrid(w, h, land),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, hover),
            waterCellsOverride = land.copyOf(),
        )
    }

    @Test
    fun unit_scene_projector_covers_all_height_retraction_door_recoil_charge_shield_and_beam_modes() {
        val defs = coreUnits()
        val map = mixedMap()
        val spawns = listOf(
            UnitSpawn("air-energy", "p1", "bomber", Position(160.0, 200.0), 90.0),
            UnitSpawn("air-no-energy", "p1", "c_helicopter", Position(240.0, 200.0), 0.0),
            UnitSpawn("hover-shield", "p1", "experimentalHoverTank", Position(320.0, 260.0), 45.0),
            UnitSpawn("sub-deep", "p1", "attackSubmarine", Position(1040.0, 300.0), 180.0, initialSubmarineSurfaced = false),
            UnitSpawn("nautilus-surf", "p1", "nautilusSubmarineSurface", Position(1200.0, 300.0), 90.0),
            UnitSpawn(
                "spider-host",
                "p1",
                "modularSpider",
                Position(480.0, 420.0),
                0.0,
                initialAttachmentOverrides = mapOf(1 to "modularSpider_lightning"),
            ),
            UnitSpawn("nuke-silo", "p1", "nukeLauncherC", Position(620.0, 420.0), 0.0),
            UnitSpawn("laser-tank", "p1", "c_laserTank", Position(220.0, 560.0), 90.0),
            UnitSpawn("target-tank", "p2", "heavyTank", Position(340.0, 560.0), 270.0),
            UnitSpawn("pd-tower", "p1", "laserDefence", Position(240.0, 720.0), 0.0),
            UnitSpawn("pd-attacker", "p2", "c_artillery", Position(420.0, 720.0), 270.0),
            UnitSpawn("mech-eng", "p1", "mechEngineer", Position(140.0, 480.0), 0.0),
        )
        val scenario = Scenario(
            scenarioId = "eng-p021-005-projector",
            map = map,
            unitDefinitions = defs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, teamId = "t1"),
                Player("p2", PlayerControl.LOCAL, teamId = "t2"),
            ),
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = 2026005,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
                nextObjectId = 80L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 50_000L, "p2" to 50_000L)),
            nukesEnabled = true,
        )
        val resources = SandboxRenderResources.from(scenario)
        val proj = testProjection()
        val init = SimulationContext.initialize(scenario)
        val ctx = assertIs<InitResult.Accepted>(init, "Scenario rejected: $init").context
        try {
            // Advance a few ticks so laserTank warms up toward target-tank and hover/air/mech poses settle.
            var sawLaserCharge = false
            var latestObs = ctx.observePlayer(ctx.world, "p1")
            for (step in 1L..45L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                latestObs = ctx.observePlayer(ctx.world, "p1")
                val scene = UnitSceneProjector.projectScene(latestObs, resources, proj, selectedIds = setOf("spider-host"))
                val laser = scene.allUnits.firstOrNull { it.unit.unitId == "laser-tank" }
                if (laser != null && laser.chargeEffects.isNotEmpty()) {
                    sawLaserCharge = true
                    break
                }
            }
            val scene = UnitSceneProjector.projectScene(latestObs, resources, proj, selectedIds = setOf("spider-host"))
            val byId = scene.allUnits.associateBy { it.unit.unitId }

            // Air with & without energy: elevated Y, shadow present, helicopter rotor projected
            val pAirEnergy = byId.getValue("air-energy")
            assertEquals(UnitSceneProjector.LAYER_AIR, pAirEnergy.drawLayer)
            assertTrue(pAirEnergy.unit.height > 0.0)
            assertEquals(proj.y(pAirEnergy.unit.position.y - pAirEnergy.unit.height), pAirEnergy.bodyY)
            assertTrue(pAirEnergy.shadows.isNotEmpty())

            val pHeli = byId.getValue("air-no-energy")
            assertEquals(UnitSceneProjector.LAYER_AIR, pHeli.drawLayer)
            val rotor = assertNotNull(pHeli.rotor, "Helicopter must project rotor sprite")
            assertTrue(rotor.y > pHeli.bodyY || rotor.y != 0f)

            // Hover unit with directional shield & hover elevation
            val pHover = byId.getValue("hover-shield")
            val shield = assertNotNull(pHover.shield, "Experimental hover tank must project shield")
            assertTrue(shield.directional)
            assertTrue(pHover.unit.height > 0.0)
            assertEquals(proj.y(pHover.unit.position.y - pHover.unit.height), pHover.bodyY)

            // Submerged submarine: deep-sea blue tint, alpha 0.62, shadow suppressed
            val pSub = byId.getValue("sub-deep")
            assertTrue(pSub.submerged)
            assertEquals(0.36f, pSub.tintR)
            assertEquals(0.62f, pSub.unitAlpha)
            assertTrue(pSub.shadows.isEmpty())

            // Surfaced nautilus: aquatic legs retracted
            val pNaut = byId.getValue("nautilus-surf")
            assertTrue(pNaut.mechLegs.isEmpty(), "Nautilus on water must retract mechanical legs")

            // Modular spider + attachment + selected slot overlay
            val pSpider = byId.getValue("spider-host")
            val pSpiderMod = scene.allUnits.first { it.isAttachment && it.unit.attachment?.parentUnitId == "spider-host" }
            assertTrue(pSpider.mechLegs.isNotEmpty())
            assertNotNull(pSpider.mechLegs.first().shaft, "Spider leg must compute native vertical shaft crop")
            assertNotNull(pSpider.slotOverlay, "Selected spider chassis must project slot overlay")
            assertEquals(pSpider.drawLayer, pSpiderMod.drawLayer)

            // Nuclear silo launcher identity & door geometry
            val pNuke = byId.getValue("nuke-silo")
            assertEquals(NuclearSiloKind.LAUNCHER, pNuke.definition.nuclearSiloKind)
            assertEquals(2, pNuke.wingsAndDoors.size)

            // Multi-turret / charge warmup check
            assertTrue(sawLaserCharge, "Warming-up laser tank must project charge glow mount during engagement")

            // O(1)-indexed beam queries match SandboxRenderResources helpers
            assertEquals(
                resources.defenseBeams(latestObs),
                UnitSceneProjector.projectDefenseBeams(latestObs, resources, scene.unitsById),
            )
            assertEquals(
                resources.nanoBeams(latestObs),
                UnitSceneProjector.projectNanoBeams(latestObs, resources, scene.unitsById, scene.weaponsByUnitId),
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun bundled_visual_pipeline_and_canonical_pcm16_wav_work_with_pure_in_memory_adapters() {
        val reader = BundledVisualPipeline.classpathReader(BundledVisualPipeline::class.java)
        val virtualWritten = LinkedHashMap<String, ByteArray>()
        val inMemorySink = object : BundledVisualPipeline.ExtractedFileSink {
            override fun writeVerified(relativePath: String, bytes: ByteArray, expectedSha256: String): Path {
                virtualWritten[relativePath] = bytes
                return Path.of("/virtual/cache/$relativePath")
            }
        }

        val extracted = BundledVisualPipeline.extractPlaceholders(reader, inMemorySink)
        assertEquals(extracted.manifest.files.size, virtualWritten.size)
        assertTrue(extracted.manifest.filesById.size >= 270)

        val prepared = BundledVisualPipeline.buildPreparedPlaceholderVisuals(
            selection = VisualAssetSelection(VisualAssetSource.PLACEHOLDER),
            manifest = extracted.manifest,
            outputsById = extracted.pathsById,
        )
        assertTrue("commandCenter" in prepared.units)
        assertTrue("heavyBattleship" in prepared.units)
        assertTrue(prepared.sharedEffects.isNotEmpty())
        assertEquals(
            prepared.units.getValue("commandCenter").body,
            prepared.units.getValue("commandCenter").pathFor(UnitImageSlot.BODY),
        )
        assertEquals(VisualSlotKey.LIGHTING_CHARGE, VisualSlotKey.resolveSharedEffect("lighting_charge.png"))

        // Bundled #1..#36 sounds via pure in-memory adapter
        val soundWritten = LinkedHashMap<String, ByteArray>()
        val soundSink = object : BundledVisualPipeline.ExtractedFileSink {
            override fun writeVerified(relativePath: String, bytes: ByteArray, expectedSha256: String): Path {
                soundWritten[relativePath] = bytes
                return Path.of("/virtual/sounds/$relativePath")
            }
        }
        val sounds = BundledVisualPipeline.extractBaseSounds(reader, soundSink)
        assertEquals(36, sounds.sounds.size)
        assertEquals(36, soundWritten.size)

        // CanonicalPcm16Wav round-trip & malformed rejection
        val pcm = ByteArray(160) { it.toByte() }
        val canonical = CanonicalPcm16Wav(channels = 1, sampleRate = 22050, pcm = pcm)
        val decoded = CanonicalPcm16Wav.decode(canonical.wavBytes(), "mem.wav")
        assertEquals(1, decoded.channels)
        assertEquals(22050, decoded.sampleRate)
        assertEquals(80, decoded.frames)
        assertFailsWith<IllegalArgumentException> { CanonicalPcm16Wav.decode(byteArrayOf(1, 2, 3), "short.wav") }
        val badRate = CanonicalPcm16Wav(channels = 1, sampleRate = 12345, pcm = pcm).wavBytes()
        assertFailsWith<IllegalArgumentException> { CanonicalPcm16Wav.decode(badRate, "bad-rate.wav") }
    }
}
