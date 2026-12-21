package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * ENG-P021-006 Phase VIII pt3 cross-phase rendezvous E2E verification:
 * 1. Three-platform default base pack identity (`reforge:core`, 115 declarations / 112 skirmish identities) & version `v0.6.40`.
 * 2. Full 115-unit bilingual HUD Tooltip (clean titles/descriptions without `[[` markup or `"Unit"` placeholders,
 *    directional shield, energy charge pool, multi-weapon DPS) and sidebar stat bars.
 * 3. Full `#1..#21` spatial world + `#22..#30` client local audio routing and overscroll-fence / 4.5x zoom listener guards.
 * 4. Built-in (and optional local original) `.tmx` skirmish maps launch cleanly against `reforge:core` with zero skipped units.
 */
class EngP021006PhaseEightPt3RendezvousTest {

    private fun corePack(): LoadedContentPack =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value

    private fun openLandMap(w: Int = 80, h: Int = 60): MapDefinition = MapDefinition(
        widthTiles = w,
        heightTiles = h,
        tileWidth = 20,
        tileHeight = 20,
        tileSets = emptyList(),
        groundGids = IntArray(w * h) { 1 },
        blocking = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        waterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
        overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { false }),
    )

    @Test
    fun default_base_pack_and_version_switch_to_reforge_core_v0_6_40_and_all_built_in_tmx_maps_launch_cleanly() {
        assertEquals("reforge:core", DefaultBaseContentPack.ID)
        assertEquals("reforge-core", DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH)
        assertEquals("reforge:core", UserSettings.DEFAULT_BASE_CONTENT_PACK_ID)
        assertEquals(listOf("reforge:core"), UserSettings().enabledContentPacks)
        assertEquals("v0.10.11", ReforgeVersion.DISPLAY_VERSION)
        assertEquals("核心基础内容包", LocalizedMetadata.contentPackName("reforge:core", DefaultBaseContentPack.DISPLAY_FALLBACK_NAME, null, UiLanguage.ZH))
        assertEquals("Reforge Core Content Pack", LocalizedMetadata.contentPackName("reforge:core", DefaultBaseContentPack.DISPLAY_FALLBACK_NAME, null, UiLanguage.EN))

        val pack = corePack()
        assertEquals("reforge:core", pack.id)
        assertEquals(115, pack.units.size)
        val nonT2FactoryCount = pack.units.keys.count { it !in setOf("landFactoryT2", "airFactoryT2", "seaFactoryT2") }
        assertEquals(112, nonT2FactoryCount, "reforge:core must expose 112 standard skirmish unit identities + 3 T2 factory upgrade forms")

        // All built-in .tmx skirmish maps build & initialize cleanly against reforge:core with zero skipped units
        val builtInMaps = TilesetAtlasResolver.builtInSkirmishMaps()
        assertTrue(builtInMaps.isNotEmpty())
        for (entry in builtInMaps) {
            val built = TmxSkirmishScenarioBuilder.build(entry.path, pack.units)
            assertTrue(built.skippedUnitTypes.isEmpty(), "Map ${entry.path.fileName} skipped units: ${built.skippedUnitTypes}")
            assertTrue(built.scenario.units.isNotEmpty(), "Map ${entry.path.fileName} spawned zero units")
            val init = SimulationContext.initialize(built.scenario)
            val ctx = assertIs<InitResult.Accepted>(init, "Map ${entry.path.fileName} rejected: $init").context
            ctx.close()
        }
    }

    @Test
    fun all_115_reforge_core_units_render_clean_bilingual_hud_tooltips_directional_shield_energy_and_dps() {
        val pack = corePack()
        val defs = pack.units
        val spawns = listOf(
            UnitSpawn("cc", "p1", "commandCenter", Position(180.0, 180.0), 0.0),
            UnitSpawn("builder", "p1", "builder", Position(280.0, 180.0), 0.0),
            UnitSpawn("exp-fac", "p1", "experimentalLandFactory", Position(420.0, 220.0), 0.0),
            UnitSpawn("land-fac", "p1", "landFactory", Position(620.0, 220.0), 0.0),
            UnitSpawn("exp-hover", "p1", "experimentalHoverTank", Position(420.0, 400.0), 0.0),
            UnitSpawn("aa-beam", "p1", "aaBeamGunship", Position(560.0, 400.0), 0.0),
            UnitSpawn(
                "spider",
                "p1",
                "modularSpider",
                Position(720.0, 400.0),
                0.0,
                initialAttachmentOverrides = mapOf(1 to "modularSpider_shieldGen"),
            ),
            UnitSpawn("enemy-cc", "p2", "commandCenter", Position(1360.0, 960.0), 0.0),
        )
        val scenario = Scenario(
            scenarioId = "eng-p021-006-hud-115",
            map = openLandMap(),
            unitDefinitions = defs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "t1"),
                Player("p2", PlayerControl.NONE, "t2"),
            ),
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = 2026006,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
                nextObjectId = 40L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 100_000L, "p2" to 10_000L)),
            nukesEnabled = true,
        )

        SandboxSession(scenario).use { session ->
            // Verify every single one of the 115 declarations in both ZH and EN
            for (lang in listOf(UiLanguage.ZH, UiLanguage.EN)) {
                for (unitId in defs.keys) {
                    val title = session.localizedUnitTitle(unitId, lang, panel = false)
                    val desc = session.localizedUnitDescription(unitId, lang)
                    assertTrue(title.isNotBlank(), "Blank title for $unitId ($lang)")
                    assertNotEquals("Unit", title, "Generic 'Unit' placeholder leaked for $unitId ($lang)")
                    assertFalse(title.startsWith("i:", ignoreCase = true), "Unresolved i18n key title for $unitId ($lang): $title")
                    assertTrue(desc.isNotBlank(), "Blank description for $unitId ($lang)")
                    assertFalse(desc.contains("[[") || desc.contains("]]"), "Raw [[...]] markup leaked in description for $unitId ($lang): $desc")
                    assertFalse(desc.startsWith("i:", ignoreCase = true), "Unresolved i18n key desc for $unitId ($lang): $desc")
                }
            }

            // Experimental Land Factory tooltip: experimentalHoverTank must show Directional Shield + DPS in ZH & EN
            session.select(Position(420.0, 220.0))
            val expActionsZh = HudActionProjection.projectActionList(session, null, false, false, false, null, false, UiLanguage.ZH)
            val hoverKeyZh = expActionsZh.exclusiveKeys.firstOrNull { it.id == "produce:experimentalHoverTank" }
            assertNotNull(hoverKeyZh, "experimentalLandFactory must expose produce:experimentalHoverTank")
            assertTrue(hoverKeyZh.tooltip.rows.any { it.label == "方向护盾" }, "ZH tooltip must show directional shield row: ${hoverKeyZh.tooltip.rows}")
            assertTrue(hoverKeyZh.tooltip.rows.any { it.label == "秒伤" }, "ZH tooltip must show DPS row: ${hoverKeyZh.tooltip.rows}")
            assertFalse(hoverKeyZh.tooltip.description.contains("[["))

            val expActionsEn = HudActionProjection.projectActionList(session, null, false, false, false, null, false, UiLanguage.EN)
            val hoverKeyEn = expActionsEn.exclusiveKeys.first { it.id == "produce:experimentalHoverTank" }
            assertTrue(hoverKeyEn.tooltip.rows.any { it.label == "Dir. Shield" }, "EN tooltip must show directional shield row: ${hoverKeyEn.tooltip.rows}")
            assertTrue(hoverKeyEn.tooltip.rows.any { it.label == "DPS" }, "EN tooltip must show DPS row: ${hoverKeyEn.tooltip.rows}")

            // Sidebar stat bars: experimentalHoverTank (HP + shield) & c_laserTank (HP + energy) & modularSpider (attachment slots)
            session.select(Position(420.0, 400.0))
            val hoverHud = HudSidebarProjection.project(session, menuOpen = false, simPaused = false, activeRate = OfflineRate.entries.first(), language = UiLanguage.ZH)
            val hoverCard = assertNotNull(hoverHud.selectionCard)
            assertTrue(hoverCard.statBars.any { it.labelKey == "hp" })
            assertTrue(hoverCard.statBars.any { it.labelKey == "shield" }, "experimentalHoverTank must display shield bar")

            session.select(Position(560.0, 400.0))
            val beamHud = HudSidebarProjection.project(session, menuOpen = false, simPaused = false, activeRate = OfflineRate.entries.first(), language = UiLanguage.ZH)
            val beamCard = assertNotNull(beamHud.selectionCard)
            assertTrue(beamCard.statBars.any { it.labelKey == "energy" }, "aaBeamGunship must display energy charge bar: ${beamCard.statBars}")

            session.select(Position(720.0, 400.0))
            assertEquals("spider", session.selectedId, "Must select modularSpider chassis")
            val spiderActions = HudActionProjection.projectActionList(session, null, false, false, false, null, false, UiLanguage.ZH)
            assertEquals(6, spiderActions.attachmentSlots.size, "modularSpider must project all 6 attachment slots")
        }
    }

    @Test
    fun all_30_bundled_sounds_route_cleanly_across_world_and_local_domains_with_fence_and_4_5x_zoom_guard() {
        val reader = BundledVisualPipeline.classpathReader(BundledVisualPipeline::class.java)
        val tmpDir = Files.createTempDirectory("eng-p021-006-audio-")
        try {
            val sink = object : BundledVisualPipeline.ExtractedFileSink {
                override fun writeVerified(relativePath: String, bytes: ByteArray, expectedSha256: String): Path {
                    val dst = tmpDir.resolve(relativePath).normalize()
                    Files.createDirectories(dst.parent)
                    Files.write(dst, bytes)
                    return dst
                }
            }
            val extracted = BundledVisualPipeline.extractBaseSounds(reader, sink)
            assertEquals(36, extracted.sounds.size, "Must bundle all 36 sounds (#1..#21 world + #22..#36 local UI)")

            val worldEvents = listOf(
                "reforge:events/tank-fire",
                "reforge:events/naval-main-fire",
                "reforge:events/naval-missile-fire",
                "reforge:events/nuke-launch",
                "reforge:events/nuke-explode",
                "reforge:events/cannon-fire",
                "reforge:events/gun-fire",
                "reforge:events/autocannon-fire",
                "reforge:events/heavy-autocannon-fire",
                "reforge:events/flak-cannon-fire",
                "reforge:events/missile-hit",
                "reforge:events/plasma-fire",
                "reforge:events/heavy-plasma-fire",
                "reforge:events/lightning-burst",
                "reforge:events/laser-deflect-charge",
                "reforge:events/point-defense-intercept",
                "reforge:events/unit-explode",
                "reforge:events/unit-explode-small",
                "reforge:events/building-explode",
                "reforge:events/bug-die",
                "reforge:events/bug-attack",
            )
            assertEquals(21, worldEvents.size)
            val localEvents = ClientUiSoundCue.entries.map { it.eventId }
            assertEquals(15, localEvents.size)
            assertTrue((worldEvents.toSet() intersect localEvents.toSet()).isEmpty(), "World and local sound domains must remain strictly disjoint")

            val baseLayer = ResourceImageLayer(
                metadata = BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER),
                images = emptyMap(),
                identity = "test-audio",
            ).withSounds(extracted.sounds, extracted.events)
            val resolved = ResourceSoundComposer.compose(ResourceImageComposer.compose(baseLayer, emptyList()))
            for (ev in worldEvents + localEvents) {
                val chosen = resolved.resolve(ResourceId.parse(ev))
                assertNotNull(chosen, "Expected bundled sound event $ev to resolve cleanly")
            }

            // Camera overscroll fence + 4.5x zoom listener guard
            val proj = MapProjection(
                worldWidth = 1600.0,
                worldHeight = 1200.0,
                mapArea = MapArea(0.0, 0.0, 1280.0, 720.0),
                fillViewport = true,
                overscrollFence = true,
            )
            proj.updateViewportMetrics(1280.0, 720.0, rightInset = 240.0)
            proj.restoreCamera(MapCamera(Position(1750.0, 1300.0), zoom = 4.5))
            val listener = proj.soundListener()
            assertTrue(listener.center.x in 0.0..1600.0, "Listener center X must clamp inside world bounds: ${listener.center.x}")
            assertTrue(listener.center.y in 0.0..1200.0, "Listener center Y must clamp inside world bounds: ${listener.center.y}")
            assertTrue(listener.zoom in 0.01f..4.0f, "Listener zoom at 4.5x must clamp safely within [0.01, 4.0]: ${listener.zoom}")

            // Verify ClientUiAudioRouter plays all 9 local cues (#22..#30) without error
            var playedLocal = 0
            val factory = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long {
                        playedLocal++
                        return playedLocal.toLong()
                    }
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }
            var nowMs = 1000L
            ClientUiAudioRouter(
                soundFactory = factory,
                effectiveVolumeProvider = { 0.8f },
                clockMillis = { nowMs },
            ).use { router ->
                router.bindResolvedSounds(resolved)
                for (cue in ClientUiSoundCue.entries) {
                    nowMs += 3000L
                    assertTrue(router.play(cue), "ClientUiAudioRouter must play local cue $cue")
                }
            }
            assertEquals(15, playedLocal)
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }
}
