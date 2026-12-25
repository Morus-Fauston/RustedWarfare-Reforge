package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiTokens
import com.rustedwarfare.reforge.client.hud.HudOverlayLayoutEngine
import com.rustedwarfare.reforge.client.hud.HudScreenTextOverlay
import com.rustedwarfare.reforge.client.hud.HudTacticalBannerOverlay
import com.rustedwarfare.reforge.client.hud.MatchFeedCategory
import com.rustedwarfare.reforge.client.hud.MatchMessageStreamState
import com.rustedwarfare.reforge.client.hud.RichTextRenderer
import com.rustedwarfare.reforge.client.overlay.WorldTextOverlayRenderer
import com.rustedwarfare.reforge.client.session.SandboxMode
import com.rustedwarfare.reforge.client.session.SandboxOptions
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectPropValue
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.ObjectiveStatus
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioSubWorld
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngP040003ScreenTextLayoutAndFontPreloadTest {

    private fun testScenario(
        objects: List<MapObjectDefinition> = emptyList(),
        scripts: Map<String, String> = emptyMap(),
    ): Scenario {
        val root = Path.of(checkNotNull(System.getProperty("p001.inputs.dir")))
        val unit = (ContentLoader.loadUnitVariant(root.resolve("units/weaponless_tank.ini")) as ContentResult.Success).value
        val ts = TileSetDefinition(1, "terrain", 20, 20, Path.of("terrain.png"), emptySet())
        val mainMap = MapDefinition(
            widthTiles = 30,
            heightTiles = 20,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(ts),
            groundGids = IntArray(600) { 1 },
            blocking = BlockingGrid(30, 20, BooleanArray(600) { false }),
            mapObjects = objects,
            scriptSources = scripts,
        )
        return Scenario(
            scenarioId = "eng-p040-003-client",
            map = mainMap,
            unitDefinitions = mapOf("c_tank" to unit),
            players = listOf(Player("p1", PlayerControl.LOCAL, "blue")),
            units = listOf(UnitSpawn("t1", "p1", "c_tank", Position(100.0, 100.0), 0.0)),
            coordinateModel = CoordinateModel("screen-plane", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("fixed-sim-tick", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(12.0, 12.0),
            economyContract = EconomyContract(mapOf("p1" to 2_000L)),
        )
    }

    @Test
    fun fiveAnchorsAndTopLeftObjectiveStackAvoidSafeInsetsMultiWorldBarBannerAndSidebar() {
        val emptyLayout = RichTextRenderer.BlockLayout(emptyList(), 140f, 18f)
        val items = listOf(
            HudScreenTextOverlay.MeasuredItem("obj:1", ScreenTextAnchor.TOP_LEFT, true, ObjectiveStatus.COMPLETED, 0x5CE08A, 180f, 26f, emptyLayout),
            HudScreenTextOverlay.MeasuredItem("obj:2", ScreenTextAnchor.TOP_LEFT, true, ObjectiveStatus.ACTIVE, 0xF2B84B, 180f, 26f, emptyLayout),
            HudScreenTextOverlay.MeasuredItem("scr:tl_custom", ScreenTextAnchor.TOP_LEFT, false, null, null, 160f, 26f, emptyLayout),
            HudScreenTextOverlay.MeasuredItem("scr:tc_wave", ScreenTextAnchor.TOP_CENTER, false, null, null, 200f, 28f, emptyLayout),
            HudScreenTextOverlay.MeasuredItem("scr:tr_score", ScreenTextAnchor.TOP_RIGHT, false, null, null, 160f, 26f, emptyLayout),
            HudScreenTextOverlay.MeasuredItem("scr:center_alert", ScreenTextAnchor.CENTER, false, null, null, 220f, 30f, emptyLayout),
            HudScreenTextOverlay.MeasuredItem("scr:bc_hint", ScreenTextAnchor.BOTTOM_CENTER, false, null, null, 210f, 26f, emptyLayout),
        )
        val stageW = 1280f
        val stageH = 720f
        val safe = DisplaySafeInsets(top = 36f, bottom = 24f, left = 44f, right = 18f)
        val bannerOffset = 46f
        val placed = HudScreenTextOverlay.layoutItems(
            items = items,
            stageWidth = stageW,
            stageHeight = stageH,
            safeInsets = safe,
            isMultiWorld = true,
            activeBannerHeightOffset = bannerOffset,
        )
        assertEquals(items.size, placed.size)
        val byKey = placed.associateBy { it.key }
        val sidebarLeft = stageW - UiTokens.SIDEBAR_WIDTH.coerceAtMost(stageW * 0.34f) - safe.right
        val topBarBottom = stageH - (safe.top + HudOverlayLayoutEngine.SYSTEM_BAR_HEIGHT + 44f)

        // Every placed slot must stay within safe insets, below multi-world bar, and left of sidebar
        for (slot in placed) {
            val r = slot.rect
            assertTrue(r.x >= safe.left, "${slot.key} encroached left safe inset: $r")
            assertTrue(r.x + r.width <= sidebarLeft, "${slot.key} overlapped right sidebar: $r vs $sidebarLeft")
            assertTrue(r.y >= safe.bottom, "${slot.key} encroached bottom safe inset: $r")
            assertTrue(r.y + r.height <= topBarBottom, "${slot.key} overlapped top multi-world bar: $r vs $topBarBottom")
        }

        // Objectives sit at top of top_left stack above custom top_left entry
        val obj1 = byKey.getValue("obj:1").rect
        val obj2 = byKey.getValue("obj:2").rect
        val tlCustom = byKey.getValue("scr:tl_custom").rect
        assertTrue(obj1.y > obj2.y + obj2.height, "obj:1 must sit cleanly above obj:2")
        assertTrue(obj2.y > tlCustom.y + tlCustom.height, "obj:2 must sit cleanly above custom top_left entry")

        // top_center sits below active tactical banner clearance
        val tc = byKey.getValue("scr:tc_wave").rect
        assertTrue(tc.y + tc.height <= topBarBottom - bannerOffset, "top_center must clear active tactical banner")

        // Zero pairwise overlap across all placed slots
        for (i in placed.indices) {
            for (j in i + 1 until placed.size) {
                assertFalse(
                    placed[i].rect.overlaps(placed[j].rect),
                    "Slots ${placed[i].key} (${placed[i].rect}) and ${placed[j].key} (${placed[j].rect}) must not overlap",
                )
            }
        }
    }

    @Test
    fun inPlaceScreenTextUpdateNeverWritesToMessageFeedAndWorldScaleClamps() {
        val scenario = testScenario()
        val opts = SandboxOptions(mode = SandboxMode.NO_FOG, deploymentEnabled = true, developerMode = true)
        SandboxSession(scenario, options = opts).use { session ->
            val feed = MatchMessageStreamState()
            val banner = HudTacticalBannerOverlay()
            val screenText = HudScreenTextOverlay()

            session.submitSandboxCommand("""/text screen set wave top_center "[gold]Wave 1" priority=10""")
            session.tick()
            var obs = session.observation
            banner.sync(0.1f, obs.authoritativeMessages, obs.objectives, feed, sessionIdentity = 1)
            screenText.sync(obs.objectives, obs.screenTexts)
            assertEquals(1, obs.screenTexts.size)
            assertEquals(0, feed.allEntries.size, "Screen Text Display must never roll into bottom-left message feed")

            // Update same ID in place
            session.submitSandboxCommand("""/text screen set wave top_center "[gold]Wave 2" priority=10""")
            session.tick()
            obs = session.observation
            banner.sync(0.1f, obs.authoritativeMessages, obs.objectives, feed, sessionIdentity = 1)
            screenText.sync(obs.objectives, obs.screenTexts)
            assertEquals(1, obs.screenTexts.size, "In-place update must keep single slot")
            assertEquals("[gold]Wave 2", obs.screenTexts[0].text)
            assertEquals(0, feed.allEntries.size, "Updating screen text in place must never emit feed entries")

            // World text scale clamping bounds
            assertEquals(WorldTextOverlayRenderer.MIN_READABLE_SCALE, WorldTextOverlayRenderer.computeClampedScale(0.2, 0.5))
            assertEquals(WorldTextOverlayRenderer.MAX_READABLE_SCALE, WorldTextOverlayRenderer.computeClampedScale(3.5, 2.0))
            val mid = WorldTextOverlayRenderer.computeClampedScale(1.0, 1.1)
            assertTrue(mid in WorldTextOverlayRenderer.MIN_READABLE_SCALE..WorldTextOverlayRenderer.MAX_READABLE_SCALE)
        }
    }

    @Test
    fun preloadMatchFontsExtractsRareCjkFromSubWorldObjectsAndRwcmdScripts() {
        val textObj = MapObjectDefinition(
            uid = 1,
            name = "bunker_label",
            kind = MapObjectKind.TEXT,
            shape = MapObjectShape.Point(100.0, 100.0),
            props = mapOf("text" to MapObjectPropValue.StringValue("饕餮枢纽")),
        )
        val subMap = MapDefinition(
            widthTiles = 16,
            heightTiles = 16,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(TileSetDefinition(1, "t", 20, 20, Path.of("t.png"), emptySet())),
            groundGids = IntArray(256) { 1 },
            blocking = BlockingGrid(16, 16, BooleanArray(256) { false }),
            mapObjects = listOf(textObj),
        )
        val base = testScenario(
            scripts = mapOf(
                "scripts/main.rwcmd" to """
                    # 忽略注释字
                    on start {
                        text screen set s1 top_center "[gold]戍堡穹顶警报"
                    }
                """.trimIndent(),
            ),
        )
        val multi = base.copy(
            subWorlds = listOf(
                ScenarioSubWorld("main", base.map),
                ScenarioSubWorld("bunker", subMap),
            ),
            defaultWorldId = "main",
        )
        val glyphs = InGameMatchLifecycleController.collectPreloadGlyphs(null, multi, listOf("指挥官"))
        for (ch in "饕餮枢纽戍堡穹顶警报指挥官") {
            assertTrue(ch in glyphs, "Expected rare CJK glyph '$ch' in preload glyph set")
        }
    }

    @Test
    fun feedPreservesPreSegmentedSpansAndNeverReparsesPlainSystemMessages() {
        val feed = MatchMessageStreamState()
        val banner = HudTacticalBannerOverlay()

        // Plain system message containing literal `[red]Boss` must remain plain text (bodySpans == null)
        val plain = feed.pushEntry(
            stepIndex = 1L,
            bodyText = "Player [red]Boss eliminated",
            category = MatchFeedCategory.SEAT_STATUS,
        )
        assertEquals(null, plain.bodySpans, "Plain system feed entries must never be parsed as rich text")

        // Pre-segmented authoritative FEED message with injected variable literal `[red]Hacked[b`
        val parsed = assertIs<com.rustedwarfare.reforge.core.sim.text.RichTextParseResult.Ok>(
            com.rustedwarfare.reforge.core.sim.text.RichTextParser.parseTemplateWithVariables(
                template = "[gold]Player: {name}",
                resolver = { "[red]Hacked[b" },
                strict = true,
            ),
        )
        val authMsg = com.rustedwarfare.reforge.core.sim.AuthoritativeMessageObservation(
            messageId = 10L,
            stepIndex = 2L,
            text = parsed.spans.joinToString("") { it.text },
            channel = com.rustedwarfare.reforge.core.sim.MatchMessageChannel.FEED,
            durationTicks = 0,
            spans = parsed.spans,
        )
        banner.sync(0.1f, listOf(authMsg), emptyList(), feed, sessionIdentity = 7)
        val ingested = feed.allEntries.last()
        assertEquals(parsed.spans, ingested.bodySpans, "FEED forwarding must preserve pre-segmented spans verbatim")
        assertEquals("Player: [red]Hacked[b", ingested.bodySpans!!.single().text)
    }
}
