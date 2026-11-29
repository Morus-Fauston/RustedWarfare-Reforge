package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapStartingUnit
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SimulationContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class EngP018002MatchScreenAndTmxTest {

    private fun findRepoRoot(): Path =
        generateSequence(Path.of("").toAbsolutePath().normalize()) { it.parent }
            .first { Files.isRegularFile(it.resolve("AGENTS.md")) || Files.isDirectory(it.resolve("Engine")) }

    private fun loadPhaseSevenDefinitions(): Map<String, com.rustedwarfare.reforge.core.content.UnitDefinition> {
        val fixturesDir = System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: findRepoRoot().resolve("SimulationTest/public/inputs")
        val packDir = fixturesDir.resolve(DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH)
        val loaded = ContentLoader.loadContentPack(packDir)
        return assertIs<ContentResult.Success<LoadedContentPack>>(loaded, loaded.toString()).value.units
    }

    private fun loadDemoBaseMap(): MapDefinition {
        val demo = TilesetAtlasResolver.builtInSkirmishMaps().first()
        val loaded = ContentLoader.loadMap(demo.path, listOf(TilesetAtlasResolver.placeholderTilesetDir()))
        return assertIs<ContentResult.Success<MapDefinition>>(loaded, loaded.toString()).value
    }

    @Test
    fun `original TMX heavyMech and scoutBot unit aliases resolve to mechHeavyMissile and robotCrab without skips`() {
        val definitions = loadPhaseSevenDefinitions()
        assertEquals("mechHeavyMissile", TmxSkirmishScenarioBuilder.resolveUnitTypeId("heavyMech", definitions))
        assertEquals("mechHeavyMissile", TmxSkirmishScenarioBuilder.resolveUnitTypeId("HEAVYMECH", definitions))
        assertEquals("robotCrab", TmxSkirmishScenarioBuilder.resolveUnitTypeId("scoutBot", definitions))
        assertEquals("robotCrab", TmxSkirmishScenarioBuilder.resolveUnitTypeId("scoutbot", definitions))

        val baseMap = loadDemoBaseMap()
        val map = MapDefinition(
            widthTiles = 40,
            heightTiles = 30,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = baseMap.tileSets,
            groundGids = IntArray(40 * 30) { 1 },
            blocking = BlockingGrid(40, 30, BooleanArray(40 * 30)),
            startingUnits = listOf(
                MapStartingUnit("commandCenter", "0", 8, 8, 160.0, 160.0),
                MapStartingUnit("heavyMech", "0", 12, 8, 240.0, 160.0),
                MapStartingUnit("scoutBot", "0", 14, 8, 280.0, 160.0),
                MapStartingUnit("commandCenter", "1", 32, 22, 640.0, 440.0),
                MapStartingUnit("heavyMech", "1", 28, 22, 560.0, 440.0),
                MapStartingUnit("scoutBot", "1", 26, 22, 520.0, 440.0),
            ),
        )
        val built = TmxSkirmishScenarioBuilder.buildFromMap(
            mapPath = Path.of("synthetic_alias_check.tmx"),
            map = map,
            definitions = definitions,
        )
        assertTrue(built.skippedUnitTypes.isEmpty(), "Expected zero skipped units, got: ${built.skippedUnitTypes}")
        val spawnedTypes = built.scenario.units.map { it.typeId }
        assertEquals(2, spawnedTypes.count { it == "mechHeavyMissile" })
        assertEquals(2, spawnedTypes.count { it == "robotCrab" })

        val initialized = SimulationContext.initialize(built.scenario)
        val ctx = assertIs<InitResult.Accepted>(initialized, initialized.toString()).context
        ctx.close()
    }

    @Test
    fun `TilesetAtlasResolver extracts packaged maps and tilesets once per process and cleans up deterministically`() {
        TilesetAtlasResolver.clearExtractedCache()
        TilesetAtlasResolver.resetExtractionCountForTest()
        assertEquals(0, TilesetAtlasResolver.extractionCountForTest)

        val fallbackEntriesBefore = OutGameMapCatalog.entries(originalDirectory = null, userMapsDirectory = null)
        assertTrue(fallbackEntriesBefore.isNotEmpty())
        val cachedTmxBefore = checkNotNull(fallbackEntriesBefore.first().tmxPath)
        assertTrue(Files.isRegularFile(cachedTmxBefore))
        assertEquals(1, TilesetAtlasResolver.extractionCountForTest, "OutGameMapCatalog fallback and TilesetAtlasResolver share single extraction")

        val tilesetsFirst = TilesetAtlasResolver.placeholderTilesetDir()
        val mapsFirst = TilesetAtlasResolver.builtInSkirmishMaps()
        val packagedMapsDir = TilesetAtlasResolver.packagedMapsDir()
        val tilesetsSecond = TilesetAtlasResolver.placeholderTilesetDir()

        assertEquals(1, TilesetAtlasResolver.extractionCountForTest, "Expected single extraction across maps and placeholder tilesets")
        assertEquals(tilesetsFirst, tilesetsSecond)
        val firstRoot = tilesetsFirst.parent.parent.parent
        assertEquals(firstRoot, packagedMapsDir.parent.parent)
        assertTrue(Files.isRegularFile(tilesetsFirst.resolve("grass.png")))
        assertTrue(mapsFirst.all { Files.isRegularFile(it.path) })
        assertTrue(Files.isRegularFile(packagedMapsDir.resolve("ring_atoll.tmx")))

        // Verify production host BootstrapScreen.dispose() deterministically clears the extracted root
        val screen = BootstrapScreen()
        screen.dispose()
        assertFalse(Files.exists(firstRoot), "BootstrapScreen.dispose() must deterministically delete extracted temp root")
        assertFalse(Files.exists(cachedTmxBefore), "Old cached fallback TMX path must be removed on dispose")

        // Verify OutGameMapCatalog automatically re-extracts live readable TMX paths instead of returning stale deleted paths
        val defaultAfterDispose = OutGameMapCatalog.defaultEntry(originalDirectory = null, userMapsDirectory = null)
        val liveTmxAfter = checkNotNull(defaultAfterDispose.tmxPath)
        assertNotEquals(cachedTmxBefore, liveTmxAfter)
        assertTrue(Files.isRegularFile(liveTmxAfter))
        val reloaded = ContentLoader.loadMap(liveTmxAfter, listOf(TilesetAtlasResolver.placeholderTilesetDir()))
        assertIs<ContentResult.Success<MapDefinition>>(reloaded, reloaded.toString())
        assertEquals(2, TilesetAtlasResolver.extractionCountForTest)
    }

    @Test
    fun `legacy nativePanel dead branches and 12 deprecated input classes are physically absent and DefaultBaseContentPack is unified`() {
        assertEquals("phase-seven.json", DefaultBaseContentPack.ID)
        assertEquals(DefaultBaseContentPack.ID, UserSettings.DEFAULT_BASE_CONTENT_PACK_ID)
        assertEquals(listOf(DefaultBaseContentPack.ID), UserSettings().enabledContentPacks)
        assertEquals("phase-seven-sandbox/json/package", DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH)

        val clientMainDir = findRepoRoot().resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client")
        val deletedFiles = listOf(
            "OwnedActionInput.kt",
            "UpgradeButtonInput.kt",
            "CustomUnitActionButtonInput.kt",
            "ProductionButtonInput.kt",
            "EconomyUpgradeInput.kt",
            "FactoryUpgradeInput.kt",
            "ConstructionButtonInput.kt",
            "ReclaimButtonInput.kt",
            "AmphibiousFlightButtonInput.kt",
            "SubmarineDepthButtonInput.kt",
            "TransportUnloadButtonInput.kt",
            "BattleActionList.kt",
        )
        for (name in deletedFiles) {
            assertFalse(Files.exists(clientMainDir.resolve(name)), "Deprecated file must be physically deleted: $name")
        }
        assertTrue(Files.isRegularFile(clientMainDir.resolve("InGameMatchScreen.kt")))
        val bootstrapSource = Files.readString(clientMainDir.resolve("BootstrapScreen.kt"))
        for (forbiddenSymbol in listOf(
            "val nativePanel",
            "syncProductionCards",
            "syncConstructionCards",
            "updatePacingHud",
            "updateLegacyMatchHud",
            "BattleActionList(",
        )) {
            assertFalse(bootstrapSource.contains(forbiddenSymbol), "BootstrapScreen.kt must not retain dead symbol: $forbiddenSymbol")
        }
        val tmxSource = Files.readString(clientMainDir.resolve("TmxTilesetSupport.kt"))
        assertFalse(tmxSource.contains("deleteOnExit"), "TmxTilesetSupport.kt must not rely on deleteOnExit()")
    }

    @Test
    fun `modern HudActionPanel preserves DrawnAction ID contract across production upgrades construction and unit actions`() {
        val definitions = loadPhaseSevenDefinitions()
        val baseMap = loadDemoBaseMap()
        val map = MapDefinition(
            widthTiles = 30,
            heightTiles = 20,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = baseMap.tileSets,
            groundGids = IntArray(600) { 1 },
            blocking = BlockingGrid(30, 20, BooleanArray(600)),
            startingUnits = listOf(
                MapStartingUnit("commandCenter", "0", 6, 6, 120.0, 120.0),
                MapStartingUnit("builder", "0", 10, 6, 200.0, 120.0),
                MapStartingUnit("landFactory", "0", 14, 6, 280.0, 120.0),
                MapStartingUnit("c_turret_t1", "0", 18, 6, 360.0, 120.0),
                MapStartingUnit("modularSpider", "0", 12, 12, 240.0, 240.0),
                MapStartingUnit("commandCenter", "1", 25, 15, 500.0, 300.0),
            ),
        )
        val built = TmxSkirmishScenarioBuilder.buildFromMap(Path.of("hud_contract.tmx"), map, definitions)
        SandboxSession(built.scenario).use { session ->
            repeat(100) { session.tick() }
            val harness = HeadlessHudActionHarness({ session })
            fun selectOwn(typeId: String) {
                val pos = session.observation.units.first { it.ownerPlayerId == "p1" && it.typeId == typeId }.position
                session.select(pos)
                assertEquals(typeId, session.observation.units.firstOrNull { it.unitId == session.selectedId }?.typeId)
                harness.sync()
            }

            selectOwn("landFactory")
            val factoryActionIds = harness.panel.drawnActions().map { it.actionId }.toSet()
            assertTrue("action-list" in factoryActionIds)
            assertTrue("produce:builder" in factoryActionIds)
            assertTrue("cancel-production:builder" in factoryActionIds)
            assertTrue("produce:c_tank" in factoryActionIds)

            selectOwn("builder")
            val builderActionIds = harness.panel.drawnActions().map { it.actionId }.toSet()
            assertTrue("stop" in builderActionIds)
            assertTrue("choose-patrol" in builderActionIds)
            assertTrue("choose-guard" in builderActionIds)
            assertTrue("choose-construction:landFactory" in builderActionIds)

            selectOwn("c_turret_t1")
            val turretActionIds = harness.panel.drawnActions().map { it.actionId }.toSet()
            assertTrue("upgrade:upgrade_gun" in turretActionIds)
            assertTrue("cancel-upgrade:upgrade_gun" in turretActionIds)
            assertTrue("upgrade:upgrade_artillery" in turretActionIds)

            selectOwn("modularSpider")
            val spiderActionIds = harness.panel.drawnActions().map { it.actionId }.toSet()
            assertTrue("choose-reclaim" in spiderActionIds)
            assertTrue("choose-repair" in spiderActionIds)
            assertTrue("select-slot:1" in spiderActionIds)
            assertTrue("unit-action:selectSlot1" in spiderActionIds)
            assertTrue(harness.clickKey("select-slot:1"))
            harness.sync()
            val slotActionIds = harness.panel.drawnActions().map { it.actionId }.toSet()
            assertTrue(slotActionIds.any { it.startsWith("unit-action:") && !it.startsWith("unit-action:selectSlot") })

            // Verify 960x640 compact viewport target mode card never overlaps the top-left system bar (B-01)
            val card = HudTargetModeCardModel(
                title = "Extractor",
                rightValue = "$700",
                description = "Generates credits on resource pools",
                statusText = "Ready",
                statusIsWarning = false,
                cancelHint = "Right click or Esc to cancel",
            )
            harness.panel.update(
                stageWidth = 960f,
                stageHeight = 640f,
                sidebarLeft = 728f,
                actionsTopY = 400f,
                sidebarWidth = UiTokens.SIDEBAR_WIDTH,
                actionsMaxHeight = 380f,
                actionSnapshot = null,
                targetModeCard = card,
                systemBarRightX = 236f,
                systemBarBottomY = 602f,
            )
            val cardRect = harness.panel.computeTargetModeCardBounds(card)
            assertTrue(cardRect.x >= 248f, "Expected target card X >= 248f to clear top-left 4x speed button, got ${cardRect.x}")
            assertTrue(cardRect.x + cardRect.width <= 720f, "Expected target card right edge inside battlefield, got ${cardRect.x + cardRect.width}")
        }
    }
}
