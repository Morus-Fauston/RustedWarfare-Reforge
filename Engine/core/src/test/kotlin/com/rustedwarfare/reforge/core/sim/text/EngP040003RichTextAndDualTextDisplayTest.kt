package com.rustedwarfare.reforge.core.sim.text

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectPropValue
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.ReadOnlyTestContentPacks
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.CombatTestContent
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioSubWorld
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.executePrimitiveTextFromScript
import com.rustedwarfare.reforge.core.sim.observePlayer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngP040003RichTextAndDualTextDisplayTest {

    private val unitDefs by lazy {
        val root = ReadOnlyTestContentPacks.publicFixturesRoot().resolve("phase-seven-sandbox/json/package")
        ReadOnlyTestContentPacks.loadStaticPack(root).units
    }

    private fun openMap(
        w: Int = 30,
        h: Int = 20,
        objects: List<MapObjectDefinition> = emptyList(),
        initialZones: List<String> = emptyList(),
    ): MapDefinition {
        val ts = TileSetDefinition(1, "terrain", 20, 20, Path.of("terrain.png"), emptySet(), tileCount = 4, columns = 4)
        val ground = IntArray(w * h) { 1 }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(ts),
            groundGids = ground,
            blocking = BlockingGrid(w, h, BooleanArray(w * h) { false }),
            visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, ground)),
            mapObjects = objects,
            initialZoneNames = initialZones,
        )
    }

    private fun initContext(scenario: Scenario): SimulationContext =
        when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> error("Scenario init rejected: ${res.error.code} - ${res.error.message}")
        }

    @Test
    fun richTextPresetHexBoldItalicResetEscapeAndStrictErrors() {
        val ok = assertIs<RichTextParseResult.Ok>(
            RichTextParser.parse(
                "[gold][b]Wave 3[/] [#FFAA00][i]Alert[r] literal=[[red]] [cyan]OK",
                strict = true,
            ),
        )
        assertEquals(5, ok.spans.size)
        assertEquals(StyledTextSpan("Wave 3", colorRgb = 0xF2B84B, bold = true, italic = false), ok.spans[0])
        assertEquals(StyledTextSpan(" ", colorRgb = null, bold = false, italic = false), ok.spans[1])
        assertEquals(StyledTextSpan("Alert", colorRgb = 0xFFAA00, bold = false, italic = true), ok.spans[2])
        assertEquals(StyledTextSpan(" literal=[red]] ", colorRgb = null, bold = false, italic = false), ok.spans[3])
        assertEquals(StyledTextSpan("OK", colorRgb = 0x4DD2E8, bold = false, italic = false), ok.spans[4])

        // Verify exact span sequence with clean escape & preset cyan
        val ok2 = assertIs<RichTextParseResult.Ok>(
            RichTextParser.parse("[[literal] [cyan]Status[r] end", strict = true),
        )
        assertEquals(3, ok2.spans.size)
        assertEquals("[literal] ", ok2.spans[0].text)
        assertEquals(null, ok2.spans[0].colorRgb)
        assertEquals(StyledTextSpan("Status", colorRgb = 0x4DD2E8, bold = false, italic = false), ok2.spans[1])
        assertEquals(StyledTextSpan(" end", colorRgb = null, bold = false, italic = false), ok2.spans[2])

        // Strict mode errors pinpoint exact offsets
        val errUnknown = assertIs<RichTextParseResult.Error>(RichTextParser.parse("Hello [bogus] world", strict = true))
        assertEquals("unknown-tag", errUnknown.error.code)
        assertEquals(6, errUnknown.error.offset)

        val errHex = assertIs<RichTextParseResult.Error>(RichTextParser.parse("A [#123] B", strict = true))
        assertEquals("invalid-hex-color", errHex.error.code)
        assertEquals(2, errHex.error.offset)

        val errUnclosed = assertIs<RichTextParseResult.Error>(RichTextParser.parse("Hi [red unclosed", strict = true))
        assertEquals("unclosed-tag", errUnclosed.error.code)
        assertEquals(3, errUnclosed.error.offset)

        // Tolerant mode never throws or leaks style on malformed markup
        val lenient = RichTextParser.parseLenient("Hi [unknown] [red unclosed")
        assertEquals("Hi [unknown] [red unclosed", RichTextParser.plainTextOf(lenient))
    }

    @Test
    fun templateSubstitutionBlocksTagInjectionAndUnclosedBracketSwallow() {
        val maliciousPlayer = "[red]Hacked[b][#00FF00] [[unclosed["
        val res = assertIs<RichTextParseResult.Ok>(
            RichTextParser.parseTemplateWithVariables(
                template = "[gold]Commander {player}[r] entered [cyan]{zone}",
                resolver = { key ->
                    when (key) {
                        "player" -> maliciousPlayer
                        "zone" -> "[i]Alpha[broken"
                        else -> null
                    }
                },
                strict = true,
            ),
        )
        assertEquals(3, res.spans.size)
        // Malicious tags inside {player} remain 100% literal inside the gold span (zero color/bold hijack!)
        assertEquals("Commander $maliciousPlayer", res.spans[0].text)
        assertEquals(0xF2B84B, res.spans[0].colorRgb)
        assertEquals(false, res.spans[0].bold)
        assertEquals(false, res.spans[0].italic)
        assertEquals(" entered ", res.spans[1].text)
        assertEquals(null, res.spans[1].colorRgb)
        assertEquals("[i]Alpha[broken", res.spans[2].text)
        assertEquals(0x4DD2E8, res.spans[2].colorRgb)
        assertEquals(false, res.spans[2].italic)
    }

    @Test
    fun worldTextStaticObjectsFogVsAlwaysPlayableZoneHideAndQuota() {
        val zoneOpen = MapObjectDefinition(1, "z_open", MapObjectKind.REGION, shape = MapObjectShape.Rect(0.0, 0.0, 440.0, 400.0))
        val zoneLocked = MapObjectDefinition(2, "z_locked", MapObjectKind.REGION, shape = MapObjectShape.Rect(440.0, 0.0, 160.0, 400.0))
        val staticFogSign = MapObjectDefinition(
            uid = 3,
            name = "sign_far_fog",
            kind = MapObjectKind.TEXT,
            shape = MapObjectShape.Point(380.0, 340.0),
            props = mapOf(
                "text" to MapObjectPropValue.StringValue("[gold]Far Outpost"),
                "visibility" to MapObjectPropValue.StringValue("fog"),
                "scale" to MapObjectPropValue.NumberValue(1.2),
            ),
        )
        val staticAlwaysSign = MapObjectDefinition(
            uid = 4,
            name = "sign_far_always",
            kind = MapObjectKind.TEXT,
            shape = MapObjectShape.Point(380.0, 100.0),
            props = mapOf(
                "text" to MapObjectPropValue.StringValue("[cyan]Beacon"),
                "visibility" to MapObjectPropValue.StringValue("always"),
            ),
        )
        val staticLockedSign = MapObjectDefinition(
            uid = 5,
            name = "sign_locked_always",
            kind = MapObjectKind.TEXT,
            shape = MapObjectShape.Point(520.0, 200.0),
            props = mapOf(
                "text" to MapObjectPropValue.StringValue("Hidden Sector"),
                "visibility" to MapObjectPropValue.StringValue("always"),
            ),
        )
        val mainMap = openMap(
            30, 20,
            objects = listOf(zoneOpen, zoneLocked, staticFogSign, staticAlwaysSign, staticLockedSign),
            initialZones = listOf("z_open"),
        )
        val subMap = openMap(20, 15)
        val fog = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false)
        val scenario = CombatTestContent.scenario().copy(
            map = mainMap,
            unitDefinitions = unitDefs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "blue")),
            units = listOf(UnitSpawn("scout", "p1", "c_tank", Position(60.0, 60.0), 0.0, worldId = "main")),
            automaticVision = fog,
            combatContract = com.rustedwarfare.reforge.core.sim.CombatContract(
                worldSeed = 777,
                initialFrameCounter = -1,
                unitObjectIds = mapOf("scout" to 1L),
                nextObjectId = 100L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 2_000L)),
            subWorlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = false),
                ScenarioSubWorld("bunker", subMap, wakeOnEnter = false),
            ),
            defaultWorldId = "main",
        )
        val ctx = initContext(scenario)
        try {
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val obs0 = ctx.observePlayer(ctx.world, "p1", "main")
            // Only `sign_far_always` is visible: `sign_far_fog` is in unexplored fog, `sign_locked_always` is in locked zone!
            assertEquals(listOf("sign_far_always"), obs0.worldTexts.map { it.id })
            assertEquals(1, obs0.worldTexts[0].spans.size)
            assertEquals(0x4DD2E8, obs0.worldTexts[0].spans[0].colorRgb)

            // Reveal (380, 340) by spawning a scout nearby -> `sign_far_fog` appears!
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("spawn c_tank 380 340 p1").status)
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            val obs1 = ctx.observePlayer(ctx.world, "p1", "main")
            assertEquals(setOf("sign_far_always", "sign_far_fog"), obs1.worldTexts.map { it.id }.toSet())

            // Unlock locked zone -> `sign_locked_always` appears!
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("zone unlock @z_locked").status)
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            val obs2 = ctx.observePlayer(ctx.world, "p1", "main")
            assertEquals(setOf("sign_far_always", "sign_far_fog", "sign_locked_always"), obs2.worldTexts.map { it.id }.toSet())

            // Dynamic world text in `bunker` sub-world is strictly isolated from `main`
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""text world set b_lbl bunker 120 120 "[#FFAA00][b]Bunker Core" visibility=always""").status,
            )
            ctx.advance(Step(3L, 1.0, "sim-tick"))
            assertTrue(ctx.observePlayer(ctx.world, "p1", "main").worldTexts.none { it.id == "b_lbl" })
            assertEquals(listOf("b_lbl"), ctx.observePlayer(ctx.world, "p1", "bunker").worldTexts.map { it.id })

            // Length & line limits + 256 per-subworld quota
            val tooLong = "x".repeat(513)
            val rLong = ctx.executePrimitiveTextFromScript("""text world set bad bunker 120 120 "$tooLong"""")
            assertEquals(SandboxCommandStatus.REJECTED, rLong.status)
            assertEquals("text-too-long", rLong.code)

            val tooManyLines = (1..9).joinToString("\\n") { "L$it" }
            val rLines = ctx.executePrimitiveTextFromScript("""text world set bad2 bunker 120 120 "$tooManyLines"""")
            assertEquals(SandboxCommandStatus.REJECTED, rLines.status)
            assertEquals("text-too-many-lines", rLines.code)

            for (i in 1 until 256) {
                val r = ctx.executePrimitiveTextFromScript("""text world set w_$i bunker 100 100 "T$i" visibility=always""")
                assertEquals(SandboxCommandStatus.APPLIED, r.status, "Entry $i should fit within 256 limit")
            }
            val rOver = ctx.executePrimitiveTextFromScript("""text world set w_over bunker 100 100 "Overflow" visibility=always""")
            assertEquals(SandboxCommandStatus.REJECTED, rOver.status)
            assertEquals("world-text-limit", rOver.code)

            // Updating existing ID succeeds even at 256 capacity, and clear * empties all
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""text world set b_lbl bunker 120 120 "Updated" visibility=always""").status,
            )
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("text world clear * world=bunker").status)
            ctx.advance(Step(4L, 1.0, "sim-tick"))
            assertTrue(ctx.observePlayer(ctx.world, "p1", "bunker").worldTexts.isEmpty())
        } finally {
            ctx.close()
        }
    }

    @Test
    fun screenTextAudiencePriorityOrderQuotasAndRollbackSafety() {
        val scenario = CombatTestContent.scenario().copy(
            map = openMap(),
            unitDefinitions = unitDefs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "blue"),
                Player("p2", PlayerControl.LOCAL, "red"),
            ),
            units = listOf(UnitSpawn("u1", "p1", "c_tank", Position(100.0, 100.0), 0.0)),
            combatContract = com.rustedwarfare.reforge.core.sim.CombatContract(
                worldSeed = 777,
                initialFrameCounter = -1,
                unitObjectIds = mapOf("u1" to 1L),
                nextObjectId = 100L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 1_000L, "p2" to 1_000L)),
        )
        val ctx = initContext(scenario)
        try {
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""text screen set b_slot top_center "[gold]Low" priority=10""").status,
            )
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""text screen set a_slot top_center "[red]High" priority=50""").status,
            )
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""text screen set c_slot top_center "[cyan]TieHigh" priority=50""").status,
            )
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""text screen set p1_only top_right "Blue Intel" audience=player:p1""").status,
            )
            ctx.advance(Step(0L, 1.0, "sim-tick"))

            val p1Obs = ctx.observePlayer(ctx.world, "p1")
            val p2Obs = ctx.observePlayer(ctx.world, "p2")
            // Priority DESC, then id ASC: a_slot (50), c_slot (50), b_slot (10)
            assertEquals(listOf("a_slot", "c_slot", "b_slot"), p1Obs.screenTexts.filter { it.anchor == ScreenTextAnchor.TOP_CENTER }.map { it.id })
            assertTrue(p1Obs.screenTexts.any { it.id == "p1_only" })
            assertTrue(p2Obs.screenTexts.none { it.id == "p1_only" }, "Audience-filtered screen text must not leak to p2")

            // Enforce 8 per anchor limit
            for (k in 1..5) {
                assertEquals(
                    SandboxCommandStatus.APPLIED,
                    ctx.executePrimitiveTextFromScript("""text screen set tc_$k top_center "Item $k"""").status,
                )
            }
            val rAnchorOver = ctx.executePrimitiveTextFromScript("""text screen set tc_overflow top_center "TooMany"""")
            assertEquals(SandboxCommandStatus.REJECTED, rAnchorOver.status)
            assertEquals("screen-anchor-limit", rAnchorOver.code)

            // Enforce 32 global screen text limit across remaining anchors (currently 9: 8 top_center + 1 top_right)
            val fillAnchors = listOf("top_left", "center", "bottom_center")
            var fillIdx = 0
            for (anchor in fillAnchors) {
                for (slot in 1..8) {
                    if (9 + fillIdx >= 32) break
                    fillIdx++
                    assertEquals(
                        SandboxCommandStatus.APPLIED,
                        ctx.executePrimitiveTextFromScript("""text screen set g_${fillIdx} $anchor "Global $fillIdx"""").status,
                    )
                }
            }
            val rGlobalOver = ctx.executePrimitiveTextFromScript("""text screen set g_over top_right "TooManyGlobal"""")
            assertEquals(SandboxCommandStatus.REJECTED, rGlobalOver.status)
            assertEquals("screen-text-limit", rGlobalOver.code)

            // Execution layer defends against non-finite scale / offsetY even for direct bytecode invocations
            val nanScale = com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitivesAdvanced.executeWorldTextSet(
                ctx,
                com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.WorldTextSet(
                    id = "bad_nan",
                    target = com.rustedwarfare.reforge.core.sim.primitives.WorldTextTargetSpec.Coordinates(
                        "main",
                        Position(80.0, 80.0),
                    ),
                    text = "NaN",
                    scale = Double.NaN,
                ),
                stepIndex = 1L,
                defaultSubWorldId = "main",
            )
            assertEquals(SandboxCommandStatus.REJECTED, nanScale.status)
            assertEquals("invalid-text-scale", nanScale.code)

            // Updating existing slot at full anchor capacity succeeds in place
            assertEquals(
                SandboxCommandStatus.APPLIED,
                ctx.executePrimitiveTextFromScript("""text screen set a_slot top_center "[green]Updated" priority=50""").status,
            )
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            assertEquals("[green]Updated", ctx.observePlayer(ctx.world, "p1").screenTexts.first { it.id == "a_slot" }.text)

            // Clear all screen texts
            assertEquals(SandboxCommandStatus.APPLIED, ctx.executePrimitiveTextFromScript("text screen clear *").status)
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            assertTrue(ctx.observePlayer(ctx.world, "p1").screenTexts.isEmpty())
        } finally {
            ctx.close()
        }
    }

    @Test
    fun mapPackageReaderCollectsScriptsAndExtractsUniqueNonAsciiGlyphs() {
        val tempDir = Files.createTempDirectory("eng-p040-003-scripts-")
        try {
            val mapDir = tempDir.resolve("scripted.map")
            Files.createDirectories(mapDir.resolve("worlds/main"))
            Files.createDirectories(mapDir.resolve("scripts"))
            Files.write(
                mapDir.resolve("worlds/main/tiles.bin"),
                TilesBinCodec.encode(
                    8, 8,
                    listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, IntArray(64) { 1 })),
                    ShortArray(64),
                ),
            )
            Files.writeString(
                mapDir.resolve("worlds/main/objects.json"),
                """
                {
                  "formatVersion": 1,
                  "objects": [
                    {"uid": 1, "name": "gate_sign", "kind": "text", "shape": {"type": "point", "x": 80.0, "y": 80.0}, "props": {"text": "饕餮枢纽"}}
                  ]
                }
                """.trimIndent(),
                StandardCharsets.UTF_8,
            )
            Files.writeString(
                mapDir.resolve("scripts/main.rwcmd"),
                """
                # Comment with 注释不应提取
                // Another comment 也不提取
                on start {
                    text screen set s1 top_center "[gold]守卫穹顶戍堡"
                    msg all "抵御波次进攻" channel=banner
                }
                """.trimIndent(),
                StandardCharsets.UTF_8,
            )
            Files.writeString(
                mapDir.resolve("scripts/lib.rwh"),
                "proc spawn_wave(n: int)\n",
                StandardCharsets.UTF_8,
            )
            Files.writeString(
                mapDir.resolve("map.json"),
                """
                {
                  "formatVersion": 1,
                  "id": "scripted_test",
                  "title": "Scripted",
                  "dependencies": [],
                  "defaultWorld": "main",
                  "entryScript": "scripts/main.rwcmd",
                  "tilesets": [{"firstGid": 1, "name": "t", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "columns": 1, "tileCount": 1}],
                  "worlds": [{"id": "main", "width": 8, "height": 8, "tileSize": 20, "tilesFile": "worlds/main/tiles.bin", "objectsFile": "worlds/main/objects.json"}]
                }
                """.trimIndent(),
                StandardCharsets.UTF_8,
            )

            val loaded = assertIs<ContentResult.Success<*>>(ContentLoader.loadMapPackage(mapDir)).value as com.rustedwarfare.reforge.core.content.LoadedMapPackage
            assertEquals(listOf("scripts/lib.rwh", "scripts/main.rwcmd"), loaded.scripts.keys.toList())
            assertEquals(loaded.scripts, loaded.defaultSubWorld.map.scriptSources)

            val lits = RichTextParser.extractRwcmdStringLiterals(loaded.scripts.getValue("scripts/main.rwcmd"))
            assertEquals(listOf("[gold]守卫穹顶戍堡", "抵御波次进攻"), lits)
            val glyphs = RichTextParser.collectUniqueNonAsciiChars(lits.asSequence())
            assertTrue("穹" in glyphs && "顶" in glyphs && "戍" in glyphs && "堡" in glyphs)
            assertTrue("注" !in glyphs, "Comment CJK characters must not be extracted as string literals")
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
