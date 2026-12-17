package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.ai.AiPersonality
import com.rustedwarfare.reforge.core.sim.aiWorldSeed
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import java.nio.file.Paths
import java.util.Collections
import java.util.Random
import kotlin.test.*

class AiSeatSelectionTest {
    private fun load(request: SandboxLoader.() -> Unit): LoadedSandbox = SandboxLoader().use { loader ->
        loader.request()
        repeat(3000) {
            loader.pollPrepared()?.let { return@use it.getOrThrow() }
            Thread.sleep(5)
        }
        error("Loader did not publish the scene")
    }

    private val root = Paths.get("phase-six-a-sandbox/json")

    @Test
    fun lobbyControlsStayWithAlliesAndOpponentsThroughFixedAndShuffledSpawns() {
        val map = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH).first { it.slug == "ring_atoll" }
        val lobby = SkirmishLobbyState(map)
        repeat(4) { assertNotNull(lobby.addAiSeat()) }
        lobby.assignSeatTeam(1, lobby.seats[0].teamIndex)
        lobby.assignSeatTeam(2, 1)
        val skin = Skin()
        val font = BitmapFont(BitmapFont.BitmapFontData(), com.badlogic.gdx.utils.Array.with(TextureRegion()), true)
        try {
            val table = MatchSlotTableView(skin, lobby, { UiTheme.DEFAULT }, { null }, { null }, { font }, {})
            for (width in listOf(448f, 572f)) {
                table.setBounds(0f, 0f, width, 440f)
                val actions = table.drawnActions("lobby").associateBy { it.actionId }
                assertFalse("lobby-seat-1-personality" in actions)
                val controls = listOf("ai", "personality", "team", "spawn", "remove").map {
                    actions.getValue("lobby-seat-2-$it").actor
                }
                for ((a, b) in controls.zipWithNext()) assertTrue(a.x + a.width < b.x)
                assertTrue(controls.last().x + controls.last().width <= width)
            }
            val actions = table.drawnActions("lobby").associateBy { it.actionId }
            for ((i, style) in SkirmishAiPersonality.entries.withIndex()) {
                val row = actions.getValue("lobby-seat-${i + 2}-personality")
                val dropdown = assertIs<UnifiedDropdown<*>>(row.actor)
                repeat(i) { dropdown.togglePopup() }
                assertEquals(style, lobby.seats[i + 1].aiPersonality)
                assertEquals(SkirmishAiDifficulty.NORMAL, lobby.seats[i + 1].aiDifficulty)
            }
        } finally {
            skin.dispose()
            font.dispose()
        }

        var changed = false
        for (mode in listOf(SkirmishSpawnAssignment.FIXED, SkirmishSpawnAssignment.RANDOM)) {
            val config = lobby.buildLaunchConfig().copy(
                randomSeed = 8234L, moreRules = lobby.moreRules.copy(spawnAssignment = mode),
            )
            val pool = (1..config.maxSpawns).toMutableList()
            if (mode == SkirmishSpawnAssignment.RANDOM) Collections.shuffle(pool, Random(config.randomSeed))
            val built = load {
                requestSkirmishMap(assertNotNull(map.tmxPath), root, null, skirmishLaunchConfig = config)
            }
            val actualSeed = assertNotNull(built.scenario.combatContract).worldSeed.toLong()
            assertEquals(8234L, actualSeed)
            val expected = config.seats.mapIndexedNotNull { i, seat ->
                if (seat.kind != MatchSeatKind.AI) null else
                    "p${pool[i]}" to seat.aiPersonality.resolve(actualSeed, seat.seatId)
            }.toMap()
            val base = config.applyToSandboxOptions(SandboxOptions())
            if (mode == SkirmishSpawnAssignment.FIXED) assertEquals(expected, base.seatAiPersonalities.mapValues { it.value.resolve(actualSeed) })
            if (built.seatAiPersonalities != base.seatAiPersonalities) changed = true
            assertEquals(expected, built.seatAiPersonalities.mapValues { it.value.resolve(actualSeed) })
            val options = built.effectiveOptions(base)
            SandboxSession(built.scenario, options = options.copy(mode = SandboxMode.MEMORY)).use { session ->
                assertEquals(expected, session.aiSummary.personalities)
                repeat(120) { session.tick(publishRenderFrame = false) }
                assertEquals(expected.keys, session.registeredAiControllerIds.keys)
                val unit = session.observation.units.first().copy(ownerPlayerId = expected.keys.first())
                val message = assertNotNull(session.aiSummary.line(unit))
                assertEquals("AI ${unit.ownerPlayerId} | unknown", message)
            }
            SandboxSession(built.scenario, options = options.copy(mode = SandboxMode.NO_FOG)).use { session ->
                val unit = session.observation.units.first { it.ownerPlayerId in expected }
                assertEquals("AI ${unit.ownerPlayerId} | unknown", session.aiSummary.line(unit))
                repeat(120) { session.tick(publishRenderFrame = false) }
                assertFalse(assertNotNull(session.aiSummary.line(unit)).endsWith("| unknown"))
            }
        }
        assertTrue(changed)
        val choices = (0L..100L).map { SkirmishAiPersonality.RANDOM.resolve(it * 977L, 1) }.toSet()
        assertEquals(AiPersonality.entries.toSet(), choices)
        assertEquals(uiStringTableEn.keys, uiStringTableZh.keys)
        for (style in SkirmishAiPersonality.entries) {
            for (lang in listOf(UiLanguage.ZH, UiLanguage.EN)) {
                assertNotNull(UiStrings.getOrNull("lobby.personality.${style.key}", lang))
            }
        }
    }

    @Test
    fun freeSandboxReloadPreservesStyleAndFixedScenariosClearAllSeatOverrides() {
        val entry = ScenarioCatalog.massBenchmarkEntries().first()
        val map = OutGameMapCatalog.entries(MapPickerFilter.FREE_SANDBOX).first { it.catalogSceneId == entry.id }
        val lobby = SkirmishLobbyState(map, freeSandboxMode = true)
        lobby.assignSeatAiPersonality(1, SkirmishAiPersonality.ECONOMIC)
        lobby.assignSeatAiDifficulty(1, SkirmishAiDifficulty.HARD)
        val config = lobby.buildLaunchConfig().copy(randomSeed = 271L)
        val base = config.applyToSandboxOptions(SandboxOptions())
        for (style in listOf(SkirmishAiPersonality.ECONOMIC, SkirmishAiPersonality.RANDOM)) {
            lobby.assignSeatAiPersonality(1, style)
            val free = lobby.buildLaunchConfig().copy(randomSeed = 271L)
            val seat = free.seats[1]
            val player = "p${seat.spawnPoint}"
            repeat(2) {
                val loaded = load { requestCatalogScenario(entry, root, null, config = free) }
                val options = loaded.effectiveOptions(SandboxOptions())
                assertEquals(style, loaded.seatAiPersonalities.getValue(player).selection)
                SandboxSession(loaded.scenario, options = options).use { session ->
                    assertEquals(style.resolve(loaded.scenario.aiWorldSeed(), seat.seatId), session.aiSummary.personalities[player])
                }
            }
        }
        assertTrue(config.packSceneOptions(base).seatAiPersonalities.isEmpty())
        val screen = BootstrapScreen(openSetup = false)
        val launch = screen.launchCoordinator.launch
        launch.configure(launch.configuration.copy(options = base, skirmishLaunchConfig = config))
        assertTrue(launch.configuration.options.seatAiPersonalities.isNotEmpty())
        screen.launchCoordinator.applyCleanTestSceneLaunchOptions(false)
        assertTrue(launch.configuration.options.seatAiPersonalities.isEmpty())
        assertTrue(launch.configuration.options.seatAiDifficulties.isEmpty())
        assertNull(launch.configuration.skirmishLaunchConfig)
    }
}
