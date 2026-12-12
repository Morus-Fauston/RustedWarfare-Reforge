package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.utils.Array
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapStartingUnit
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.MovementType
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*

class EngP025009SyntheticSpawnParityTest {

    private val authoredSixSpawns: List<Pair<Int, Int>> = listOf(
        // 3 west-shore spawns + 3 east-shore spawns (matching 6p Shore to Shore)
        142 to 38,
        8 to 38,
        142 to 10,
        8 to 10,
        142 to 64,
        8 to 64,
    )

    private fun buildShoreToShore6pMap(): MapDefinition {
        // Mirror real Shore to Shore (270x80) proportions: ~14% west mainland (cols 0..21),
        // top-left island around ~23% width / ~25% height (cols 30..42, rows 12..24), east mainland cols 128..149.
        val w = 150
        val h = 76
        val water = HashSet<Pair<Int, Int>>()
        for (r in 0 until h) {
            for (c in 22..127) {
                val onTopLeftIsland = c in 30..42 && r in 12..24
                val onMidIsland = c in 72..78 && r in 35..41
                if (!onTopLeftIsland && !onMidIsland) water += c to r
            }
        }
        val cellCount = w * h
        val landBlocked = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in water }
        val waterBlocked = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) !in water }
        val gids = IntArray(cellCount) { idx -> if (((idx % w) to (idx / w)) in water) 2 else 1 }
        val startingUnits = authoredSixSpawns.mapIndexed { idx, (c, r) ->
            MapStartingUnit(
                unitType = "commandCenter",
                team = idx.toString(),
                col = c,
                row = r,
                worldX = c * 20.0 + 10.0,
                worldY = r * 20.0 + 10.0,
            )
        }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = gids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount)),
            overCliffBlockingOverride = BlockingGrid(w, h, landBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount)),
            resourcePoolsOverride = BooleanArray(cellCount),
            buildingBlockedOverride = BooleanArray(cellCount),
            waterCellsOverride = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in water },
            nativeLiquidCellsOverride = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in water },
            cliffCellsOverride = BooleanArray(cellCount),
            startingUnits = startingUnits,
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    private fun buildPickerEntry(map: MapDefinition): MapPickerEntry {
        val worldW = (map.widthTiles * map.tileWidth).toFloat()
        val worldH = (map.heightTiles * map.tileHeight).toFloat()
        val baseNormalized = authoredSixSpawns.map { (c, r) ->
            ((c * 20f + 10f) / worldW) to ((r * 20f + 10f) / worldH)
        }
        return MapPickerEntry(
            id = "test:shore-to-shore-6p",
            slug = "shore-to-shore-6p",
            titleKeyOrRaw = "Shore to Shore",
            isTranslationKey = false,
            tmxPath = Path.of("dummy.tmx"),
            mapDefinition = map,
            spawnPointsNormalized = baseNormalized,
            explicitMaxPlayers = 6,
        )
    }

    private fun dummyBitmapFont(): BitmapFont =
        BitmapFont(BitmapFont.BitmapFontData(), Array.with(TextureRegion()), true)

    @Test
    fun synthetic_7th_spawn_on_6p_map_matches_across_lobby_actor_loading_screen_and_runtime_builder() {
        val map = buildShoreToShore6pMap()
        val entry = buildPickerEntry(map)
        val worldW = (map.widthTiles * map.tileWidth).toFloat()
        val worldH = (map.heightTiles * map.tileHeight).toFloat()

        val seats = (1..7).map { idx ->
            MatchSeatConfig(
                seatId = idx,
                kind = MatchSeatKind.AI,
                colorIndex = idx - 1,
                ordinalInKind = idx,
                aiDifficulty = SkirmishAiDifficulty.NORMAL,
                teamIndex = if (idx <= 3) 0 else 1,
                spawnPoint = idx,
            )
        }
        val config = SkirmishLaunchConfig(
            mapId = entry.id,
            mapSlug = entry.slug,
            mapDisplayName = entry.titleKeyOrRaw,
            tmxPath = Path.of("dummy.tmx"),
            catalogSceneId = null,
            maxSpawns = 7,
            winMode = SkirmishWinMode.STANDARD,
            winConditionFallbackNoticeKey = null,
            fogMode = SkirmishFogMode.MEMORY,
            startingCredits = SkirmishStartingCredits.CREDITS_4000,
            moreRules = MoreMatchRules(),
            fastBuild = false,
            isFreeSandbox = false,
            seats = seats,
            randomSeed = 20260259L,
            spectatorMode = true,
        )

        // 1. Real lobby TacticalBattlefieldPreviewActor.computeSpawnPinRects()
        val dummyFont = dummyBitmapFont()
        val lobbyActor = TacticalBattlefieldPreviewActor(
            skin = Skin(),
            themeProvider = UiThemeProvider { UiTheme.DEFAULT },
            fontsProvider = { null },
            fallbackFontProvider = { dummyFont },
            mapEntryProvider = { entry },
            seatsProvider = { seats },
            maxSpawnsProvider = { config.maxSpawns },
        )
        lobbyActor.setBounds(0f, 0f, 1200f, 608f)
        val fit = lobbyActor.computeFitRect()
        val lobbyPins = lobbyActor.computeSpawnPinRects()
        assertEquals(7, lobbyPins.size)
        val lobbyPin7 = assertNotNull(lobbyPins.firstOrNull { it.spawnIndex == 7 })
        val lobbyCenterX = lobbyPin7.localX + lobbyPin7.size * 0.5f
        val lobbyCenterY = lobbyPin7.localY + lobbyPin7.size * 0.5f
        val lobbyNormX = (lobbyCenterX - fit.x) / fit.width
        val lobbyNormY = 1f - (lobbyCenterY - fit.y) / fit.height
        lobbyActor.close()

        // 2. Real MatchLoadingScreen.resolveSquareSpawnPins()
        val loadingScreen = MatchLoadingScreen(
            skin = Skin(),
            themeProvider = UiThemeProvider { UiTheme.DEFAULT },
            fontsProvider = { null },
            fallbackFontProvider = { dummyFont },
            onCancelLoading = {},
        )
        val summary = MatchLoadingSummary.fromLaunchConfig(config = config, mapEntry = entry)
        val loadingPins = loadingScreen.resolveSquareSpawnPins(summary)
        val loadingPin7 = assertNotNull(loadingPins.firstOrNull { it.spawnIndex == 7 })
        loadingScreen.close()

        // 3. Real runtime TmxSkirmishScenarioBuilder.buildFromMap()
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val built = TmxSkirmishScenarioBuilder.buildFromMap(
            mapPath = Path.of("dummy.tmx"),
            map = map,
            definitions = loaded.units,
            launchConfig = config,
        )
        val p7Cc = assertNotNull(built.scenario.units.firstOrNull { it.ownerPlayerId == "p7" && it.typeId == "commandCenter" })
        val p7Col = (p7Cc.position.x / map.tileWidth).toInt()
        val p7Row = (p7Cc.position.y / map.tileHeight).toInt()

        // Must land with full 3x3 LAND foundation on the top-left island (not silently teleported to west coast)
        for (dy in -1..1) {
            for (dx in -1..1) {
                assertFalse(
                    map.isFoundationBlocked(p7Col + dx, p7Row + dy, MovementType.LAND),
                    "p7 Command Center ($p7Col,$p7Row) must have clear 3x3 LAND foundation at (${p7Col + dx},${p7Row + dy})",
                )
            }
        }
        assertTrue(
            p7Col in 30..42 && p7Row in 12..24,
            "7th synthetic spawn must land on top-left island (cols 30..42, rows 12..24), got ($p7Col,$p7Row)",
        )

        val runtimeNormX = p7Cc.position.x.toFloat() / worldW
        val runtimeNormY = p7Cc.position.y.toFloat() / worldH

        // Loading screen and runtime must match exactly (sub-pixel precision)
        assertTrue(
            abs(loadingPin7.normalizedX - runtimeNormX) < 0.002f &&
                abs(loadingPin7.normalizedY - runtimeNormY) < 0.002f,
            "Loading screen pin 7 (${loadingPin7.normalizedX},${loadingPin7.normalizedY}) must match runtime p7 ($runtimeNormX,$runtimeNormY)",
        )
        // Lobby actor pin center (rounded to screen pixel) must match runtime within 1 screen pixel (~0.002 normalized)
        assertTrue(
            abs(lobbyNormX - runtimeNormX) < 0.003f &&
                abs(lobbyNormY - runtimeNormY) < 0.003f,
            "Lobby preview pin 7 ($lobbyNormX,$lobbyNormY) must match runtime p7 ($runtimeNormX,$runtimeNormY)",
        )
    }

    @Test
    fun synthetic_spawn_parity_holds_when_active_seat_count_is_less_than_max_spawns() {
        val map = buildShoreToShore6pMap()
        val entry = buildPickerEntry(map)
        val worldW = (map.widthTiles * map.tileWidth).toFloat()
        val worldH = (map.heightTiles * map.tileHeight).toFloat()

        // 5 active seats with spawn points [1, 2, 3, 4, 7] on a 6p map (seats.size=5 < maxSpawns=7)
        val sparseSeats = listOf(1, 2, 3, 4, 7).mapIndexed { i, sp ->
            MatchSeatConfig(
                seatId = i + 1,
                kind = MatchSeatKind.AI,
                colorIndex = i,
                ordinalInKind = i + 1,
                aiDifficulty = SkirmishAiDifficulty.NORMAL,
                teamIndex = if (i < 2) 0 else 1,
                spawnPoint = sp,
            )
        }
        val config = SkirmishLaunchConfig(
            mapId = entry.id,
            mapSlug = entry.slug,
            mapDisplayName = entry.titleKeyOrRaw,
            tmxPath = Path.of("dummy.tmx"),
            catalogSceneId = null,
            maxSpawns = 7, // 5 active seats < maxSpawns = 7 with slot 7 active on a 6p map
            winMode = SkirmishWinMode.STANDARD,
            winConditionFallbackNoticeKey = null,
            fogMode = SkirmishFogMode.MEMORY,
            startingCredits = SkirmishStartingCredits.CREDITS_4000,
            moreRules = MoreMatchRules(),
            fastBuild = false,
            isFreeSandbox = false,
            seats = sparseSeats,
            randomSeed = 20260260L,
            spectatorMode = true,
        )

        val dummyFont = dummyBitmapFont()
        val lobbyActor = TacticalBattlefieldPreviewActor(
            skin = Skin(),
            themeProvider = UiThemeProvider { UiTheme.DEFAULT },
            fontsProvider = { null },
            fallbackFontProvider = { dummyFont },
            mapEntryProvider = { entry },
            seatsProvider = { sparseSeats },
            maxSpawnsProvider = { config.maxSpawns },
        )
        lobbyActor.setBounds(0f, 0f, 1200f, 608f)
        val fit = lobbyActor.computeFitRect()
        val lobbyPin7 = assertNotNull(lobbyActor.computeSpawnPinRects().firstOrNull { it.spawnIndex == 7 })
        val lobbyNormX = ((lobbyPin7.localX + lobbyPin7.size * 0.5f) - fit.x) / fit.width
        val lobbyNormY = 1f - ((lobbyPin7.localY + lobbyPin7.size * 0.5f) - fit.y) / fit.height
        lobbyActor.close()

        val loadingScreen = MatchLoadingScreen(
            skin = Skin(),
            themeProvider = UiThemeProvider { UiTheme.DEFAULT },
            fontsProvider = { null },
            fallbackFontProvider = { dummyFont },
            onCancelLoading = {},
        )
        val loadingPin7 = assertNotNull(
            loadingScreen.resolveSquareSpawnPins(MatchLoadingSummary.fromLaunchConfig(config, entry))
                .firstOrNull { it.spawnIndex == 7 },
        )
        loadingScreen.close()

        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val built = TmxSkirmishScenarioBuilder.buildFromMap(
            mapPath = Path.of("dummy.tmx"),
            map = map,
            definitions = loaded.units,
            launchConfig = config,
        )
        val p7Cc = assertNotNull(built.scenario.units.firstOrNull { it.ownerPlayerId == "p7" && it.typeId == "commandCenter" })
        val runtimeNormX = p7Cc.position.x.toFloat() / worldW
        val runtimeNormY = p7Cc.position.y.toFloat() / worldH

        assertTrue(
            abs(loadingPin7.normalizedX - runtimeNormX) < 0.002f &&
                abs(loadingPin7.normalizedY - runtimeNormY) < 0.002f,
            "Sparse seats (5 < 7) loading pin 7 must match runtime p7",
        )
        assertTrue(
            abs(lobbyNormX - runtimeNormX) < 0.003f &&
                abs(lobbyNormY - runtimeNormY) < 0.003f,
            "Sparse seats (5 < 7) lobby pin 7 must match runtime p7",
        )
    }
}
