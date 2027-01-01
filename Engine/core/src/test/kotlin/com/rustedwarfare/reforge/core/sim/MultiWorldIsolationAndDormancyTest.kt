package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointReader
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointWriter
import com.rustedwarfare.reforge.core.sim.checkpoint.readWorld
import com.rustedwarfare.reforge.core.sim.checkpoint.writeWorld
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.knowledge.KnowledgeException
import com.rustedwarfare.reforge.core.sim.primitives.*
import com.rustedwarfare.reforge.core.sim.replay.*
import com.rustedwarfare.reforge.core.sim.script.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MultiWorldIsolationAndDormancyTest {
    private val coreDefinitions by lazy {
        val loaded = ContentLoader.loadBuiltInCoreContentSet()
        check(loaded is ContentResult.Success) { "Built-in reforge:core failed: $loaded" }
        loaded.value.units
    }

    private fun openMap(
        widthTiles: Int = 30,
        heightTiles: Int = 30,
        resourcePoolCells: Set<Pair<Int, Int>> = emptySet(),
        mapObjects: List<MapObjectDefinition> = emptyList(),
    ): MapDefinition {
        val total = widthTiles * heightTiles
        val pools = if (resourcePoolCells.isEmpty()) null else BooleanArray(total) { idx ->
            (idx % widthTiles to idx / widthTiles) in resourcePoolCells
        }
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = BlockingGrid(widthTiles, heightTiles, BooleanArray(total)),
            resourcePoolsOverride = pools,
            mapObjects = mapObjects,
        )
    }

    private fun multiWorldScenario(
        scenarioId: String,
        worlds: List<ScenarioSubWorld>,
        players: List<Player>,
        units: List<UnitSpawn>,
        defaultWorldId: String = worlds.first().worldId,
        winMode: MatchWinMode = MatchWinMode.SANDBOX,
        withVision: Boolean = true,
    ): Scenario {
        val objectIds = units.sortedBy { it.unitId }.mapIndexed { idx, spawn -> spawn.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = scenarioId,
            map = worlds.first { it.worldId == defaultWorldId }.map,
            unitDefinitions = coreDefinitions,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(pathPointRadius = 10.0, targetRadius = 10.0),
            automaticVision = if (withVision) {
                KnowledgeRules(
                    retention = TerrainRetention.MEMORY,
                    pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                    shareAlliedVision = false,
                )
            } else null,
            combatContract = CombatContract(
                worldSeed = 42,
                initialFrameCounter = 0,
                unitObjectIds = objectIds,
                nextObjectId = objectIds.size.toLong() + 1L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 1000L }),
            matchRulesContract = MatchRulesContract(winMode = winMode),
            subWorlds = worlds,
            defaultWorldId = defaultWorldId,
        )
    }

    @Test
    fun specialSystemsAndWorldSettlementRemainIdenticalAfterAnAbortedTick() {
        val map = MapDefinition(30, 30, 20, 20, emptyList(), IntArray(900) { 1 },
            BlockingGrid(30, 30, BooleanArray(900)),
            overCliffBlockingOverride = BlockingGrid(30, 30, BooleanArray(900)))
        val pd = ConstructionPlacement.snap(Position(220.0, 340.0), coreDefinitions.getValue("laserDefence").building!!.anchor)
        for (multi in listOf(false, true)) {
            val worlds = if (multi) listOf(ScenarioSubWorld("a", map), ScenarioSubWorld("b", openMap()))
                else listOf(ScenarioSubWorld("a", map))
            val scene = multiWorldScenario("systems", worlds,
                listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
                listOf(UnitSpawn("heavy", "p1", "mechHeavyMissile", Position(150.0, 180.0), 0.0, worldId = "a"),
                    UnitSpawn("pd", "p1", "laserDefence", pd, 90.0, worldId = "a"),
                    UnitSpawn("enemy", "p2", "c_tank", Position(295.0, 180.0), 180.0, worldId = "a"),
                    UnitSpawn("rear", "p1", "c_tank", Position(475.0, 465.0), 0.0, worldId = worlds.last().worldId)))
            fun run(abort: Boolean) = OfflineSandboxHost(scene).use { host ->
                val ctx = host.context
                val action = MoveAction("walk", "p1", "heavy", Position(230.0, 160.0), ctx.world, 2L, worldId = "a")
                kotlin.test.assertIs<ActionResult.Accepted>(ctx.submit(action))
                List(40) { index ->
                    val step = Step(index.toLong(), 1.0, "sim-tick")
                    if (abort && index == 2) {
                        val before = ctx.currentStepState
                        val pending = before.scheduledActions.toList()
                        val failure = kotlin.test.assertFailsWith<IllegalStateException> {
                            ctx.advanceInternal(step, injectFailureAfterUpdate = true) {}
                        }
                        assertEquals("Injected candidate step failure", failure.message)
                        kotlin.test.assertSame(before, ctx.currentStepState)
                        assertEquals(pending, ctx.currentStepState.scheduledActions)
                        kotlin.test.assertFailsWith<IllegalStateException> { checkpointDigest(ctx) }
                    }
                    ctx.advance(step).ensureMaterialized()
                    mapOf("state" to checkpointDigest(ctx))
                }
            }
            val expected = run(false)
            assertEquals(expected, run(true))
            writeTrace("systems-$multi", expected)
        }
    }

    @Test
    fun buttonActionsAreValidatedAtExecutionAndReplayAcrossCheckpoints() {
        val worlds = listOf(ScenarioSubWorld("main", openMap()), ScenarioSubWorld("second", openMap(), initiallySelectable = false))
        val base = multiWorldScenario("buttons", worlds,
            listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
            listOf(UnitSpawn("tank", "p1", "c_tank", Position(120.0, 120.0), 0.0)))
        val entry = "scripts/main.rwcmd"
        val scripts = mapOf(entry to """
            on start {
                button screen set support top_center "Support" audience=player:p1 cooldown=3t hotkey=K
                button screen set locked top_center "Locked" enabled=false disabled_hint="Not ready"
                button world set repair tank "Repair" cooldown=2t
            }
            on button support (clicker) {
                credits ${'$'}clicker +200
                world select allow second audience=player:p1 label="Next stage"
            }
            on button repair (who) {
                credits ${'$'}who +50
            }
        """.trimIndent())
        val catalog = ScriptWorldCatalog("main", worlds.associate { it.worldId to it.map.mapObjects })
        val result = RwcmdCompiler.compile(entry, scripts, catalog)
        val scene = base.copy(scriptEntry = entry, scriptSources = scripts,
            compiledScript = kotlin.test.assertIs<ScriptCompileResult.Ok>(result, result.toString()).program)
        val maps = worlds.associate { it.worldId to it.map }
        fun save(context: SimulationContext) = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { CheckpointWriter(it).writeWorld(context) }
        }.toByteArray()
        val golden = linkedMapOf<Long, ByteArray>()
        val tape = OfflineSandboxHost(scene, false).use { host ->
            val ctx = host.context
            val recorder = ReplayRecorder(host, ReplayIdentity("test", "a".repeat(64), "map:buttons.map"), interval = 2)
            fun click(n: Int, id: String, step: Long, seat: String = "p1") =
                ctx.submit(ScriptButtonAction("button-$n", seat, id, ctx.world, step, "main"))
            fun tick(step: Long) {
                host.advance(Step(step, 1.0, "sim-tick"))
                recorder.committed()
                golden[step] = save(ctx)
            }
            tick(0)
            fun view() = ctx.observePlayer(ctx.world, "p1", "main")
            assertEquals(3, view().buttons.size)
            assertEquals("Not ready", view().buttons.single { it.id == "locked" }.disabledHint)
            assertTrue(ctx.observePlayer(ctx.world, "p2", "main").buttons.none { it.id == "support" })
            kotlin.test.assertIs<ActionResult.Rejected>(click(1, "support", 1, "p2"))
            kotlin.test.assertIs<ActionResult.Rejected>(click(2, "locked", 1))
            kotlin.test.assertIs<ActionResult.Accepted>(click(3, "support", 1))
            kotlin.test.assertIs<ActionResult.Accepted>(click(4, "support", 1))
            kotlin.test.assertIs<ActionResult.Accepted>(click(5, "repair", 3))
            tick(1)
            assertEquals(1200L, view().balance)
            assertEquals(4L, view().buttons.single { it.id == "support" }.cooldownUntilStep)
            assertEquals("Next stage", view().stages.choices.last().label)
            kotlin.test.assertIs<ActionResult.Rejected>(click(6, "support", 2))
            tick(2)
            val restored = DataInputStream(golden.getValue(2).inputStream()).use {
                CheckpointReader(it).readWorld(maps, "main", coreDefinitions)
            }.context
            try {
                for (step in 3L..5L) {
                    tick(step)
                    restored.advance(Step(step, 1.0, "sim-tick"))
                    kotlin.test.assertContentEquals(golden.getValue(step), save(restored))
                }
                assertEquals(1250L, view().balance)
            } finally { restored.close() }
            ReplayTape.decode(recorder.snapshot().encode())
        }
        assertEquals(6, tape.commandCount)
        for (start in listOf(-1L, 2L)) {
            ReplayDriver(tape, maps, "main", coreDefinitions, targetStep = start, entryScript = entry,
                scriptSources = scripts, compiledScript = scene.compiledScript, initiallySelectable = mapOf("second" to false)).use { driver ->
                while (!driver.ended) {
                    driver.advance()
                    val ctx = driver.host.context
                    kotlin.test.assertContentEquals(golden.getValue(ctx.stepIndex), save(ctx), "Replay step ${ctx.stepIndex}")
                }
            }
        }
    }

    @Test
    fun sleepingStageKeepsFogAndReconcilesAlliancesOnWake() {
        val worlds = listOf("old", "next").map { ScenarioSubWorld(it, openMap(64, 64)) }
        val scene = multiWorldScenario("pausedFog", worlds,
            listOf("p1", "p2", "p3").map { Player(it, PlayerControl.LOCAL) },
            listOf(UnitSpawn("home", "p1", "c_tank", Position(120.0, 120.0), 0.0),
                UnitSpawn("distant", "p3", "c_tank", Position(1100.0, 1100.0), 0.0)))
        val result = SimulationContext.initialize(scene)
        val ctx = kotlin.test.assertIs<InitResult.Accepted>(result, result.toString()).context
        try {
            fun run(line: String, sim: SimulationContext = ctx) {
                val parsed = kotlin.test.assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse(line, false), line)
                assertEquals(SandboxCommandStatus.APPLIED, sim.worldPrimitives.execute(parsed.command, 0L).status, line)
            }
            fun checkFog(sim: SimulationContext = ctx) {
                val view = sim.observePlayer(sim.world, "p1", "old")
                assertTrue(view.units.any { it.unitId == "home" })
                assertTrue(view.units.none { it.unitId == "distant" })
                assertFalse(kotlin.test.assertNotNull(view.vision).contains(55, 55))
            }
            checkFog()
            run("ally p1 p2 allied")
            run("world sleep old hide_tab=false")
            ctx.advance(Step(0, 1.0, "sim-tick"))
            checkFog()
            val frozen = ctx.currentStepState.subWorlds!!.getValue("old").state
            val teams = frozen.spatialIndex.teamByPlayerId
            assertEquals(teams["p1"], teams["p2"])
            run("ally p1 p2 hostile")
            ctx.advance(Step(1, 1.0, "sim-tick"))
            assertTrue(frozen === ctx.currentStepState.subWorlds!!.getValue("old").state)
            checkFog()
            fun save(sim: SimulationContext) = ByteArrayOutputStream().also { out ->
                DataOutputStream(out).use { CheckpointWriter(it).writeWorld(sim) }
            }.toByteArray()
            val restored = DataInputStream(save(ctx).inputStream()).use {
                CheckpointReader(it).readWorld(worlds.associate { sw -> sw.worldId to sw.map }, "old", coreDefinitions)
            }.context
            try {
                checkFog(restored)
                for (sim in listOf(ctx, restored)) {
                    run("world wake old", sim)
                    val current = sim.currentStepState.subWorlds!!.getValue("old").state.spatialIndex.teamByPlayerId
                    assertTrue(current["p1"] != current["p2"])
                    assertEquals(teams["p1"], teams["p2"])
                    sim.advance(Step(2, 1.0, "sim-tick"))
                    checkFog(sim)
                }
                kotlin.test.assertContentEquals(save(ctx), save(restored))
            } finally { restored.close() }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun transferKeepsUnitButtonUntilItsDestinationRetires() {
        val worlds = listOf("a", "b", "c").map { ScenarioSubWorld(it, openMap()) }
        val scene = multiWorldScenario("transferClick", worlds, listOf(Player("p1", PlayerControl.LOCAL)),
            listOf(UnitSpawn("tank", "p1", "c_tank", Position(120.0, 120.0), 0.0)))
        val result = SimulationContext.initialize(scene)
        val ctx = kotlin.test.assertIs<InitResult.Accepted>(result, result.toString()).context
        fun run(context: SimulationContext, line: String) {
            val parsed = kotlin.test.assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse(line, false), line)
            assertEquals(SandboxCommandStatus.APPLIED, context.worldPrimitives.execute(parsed.command, 0L).status, line)
        }
        try {
            run(ctx, "button world set move tank \"Go\"")
            run(ctx, "marker unit set ring tank circle")
            run(ctx, "text unit set line tank 移动")
            run(ctx, "tp tank b 180 180")
            ctx.advance(Step(0, 1.0, "sim-tick"))
            assertEquals("move", ctx.observePlayer(ctx.world, "p1", "b").buttons.single().id)
            val bytes = ByteArrayOutputStream().also { out ->
                DataOutputStream(out).use { CheckpointWriter(it).writeWorld(ctx) }
            }.toByteArray()
            val restored = DataInputStream(bytes.inputStream()).use {
                CheckpointReader(it).readWorld(worlds.associate { sw -> sw.worldId to sw.map }, "a", coreDefinitions)
            }.context
            try {
                assertEquals(2, restored.currentStepState.displays.size)
                val clear = kotlin.test.assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse("marker clear ring", false))
                restored.worldPrimitives.execute(clear.command, 1L, defaultSubWorldId = "a")
                assertEquals("line", restored.currentStepState.displays.single().display.id)
                run(restored, "world destroy b")
                assertTrue(restored.currentStepState.displays.isEmpty())
                assertTrue(restored.currentStepState.buttons.isEmpty())
            } finally { restored.close() }
            run(ctx, "world destroy a")
            assertEquals("move", ctx.observePlayer(ctx.world, "p1", "b").buttons.single().id)
        } finally { ctx.close() }
    }

    @Test
    fun frozenStageDoesNotJoinActiveProjectionOrCloneItsActionState() {
        val worlds = listOf("a", "b").map { ScenarioSubWorld(it, openMap()) }
        val scene = multiWorldScenario("oldStage", worlds, listOf(Player("p1", PlayerControl.LOCAL)),
            listOf(UnitSpawn("old", "p1", "c_tank", Position(120.0, 120.0), 0.0)))
        val result = SimulationContext.initialize(scene)
        val ctx = kotlin.test.assertIs<InitResult.Accepted>(result, result.toString()).context
        try {
            val bus = com.rustedwarfare.reforge.core.sim.runtime.ModEventActionBus()
            ctx.currentStepState.modBus = bus
            val key = "a" to "old"
            bus.actors[key] = com.rustedwarfare.reforge.core.sim.runtime.ModActor()
            ctx.observePlayer(ctx.world, "p1", "a")
            val sleep = kotlin.test.assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse("world sleep a", false))
            assertEquals(SandboxCommandStatus.APPLIED, ctx.worldPrimitives.execute(sleep.command, 0).status)
            ctx.advance(Step(0, 1.0, "sim-tick"))
            assertTrue(ctx.observe().units.none { it.unitId == "old" })
            assertTrue(ctx.observePlayer(ctx.world, "p1", "b").units.isEmpty())
            val pausedBus = kotlin.test.assertNotNull(ctx.currentStepState.modBus)
            assertTrue(key !in pausedBus.actors)
            val paused = kotlin.test.assertNotNull(pausedBus.actorForView(key))
            val fork = pausedBus.fork()
            assertTrue(fork.actorForView(key) === paused)
            fork.resumeStage("a")
            assertTrue(fork.actors.getValue(key) !== paused)
            val destroy = kotlin.test.assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse("world destroy a", false))
            val cached = ctx.projectorFullProjectionsForTest("a::p1")
            assertTrue(cached > 0)
            fun retire() {
                assertEquals(SandboxCommandStatus.APPLIED, ctx.worldPrimitives.execute(destroy.command, 1).status)
            }
            assertFailsWith<IllegalStateException> {
                ctx.advanceInternal(Step(1, 1.0, "sim-tick"), injectFailureAfterUpdate = true) { retire() }
            }
            assertEquals(cached, ctx.projectorFullProjectionsForTest("a::p1"))
            ctx.advanceInternal(Step(1, 1.0, "sim-tick")) { retire() }
            assertEquals(0L, ctx.projectorFullProjectionsForTest("a::p1"))
        } finally { ctx.close() }
    }

    @Test
    fun deferredDeathIsReleasedAfterSleepingCheckpoint() {
        val worlds = listOf("old", "next").map { ScenarioSubWorld(it, openMap()) }
        val template = coreDefinitions.getValue("c_tank")
        val actor = with(template) {
            com.rustedwarfare.reforge.core.content.UnitDefinition(
                id, className, radius, displayRadius, totalFrames, imagePath, imageScale, movement, emptySet(),
                combat = combat, durability = durability,
                modActions = com.rustedwarfare.reforge.core.content.ModActionSet(emptyMap()),
            )
        }
        val definitions = mapOf(actor.id to actor)
        val scene = multiWorldScenario("sleepDeath", worlds, listOf(Player("p1", PlayerControl.LOCAL)),
            listOf(UnitSpawn("old_tank", "p1", actor.id, Position(120.0, 120.0), 0.0))).copy(unitDefinitions = definitions)
        val result = SimulationContext.initialize(scene)
        val ctx = kotlin.test.assertIs<InitResult.Accepted>(result, result.toString()).context
        fun run(sim: SimulationContext, line: String) {
            val cmd = kotlin.test.assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse(line, false), line).command
            assertEquals(SandboxCommandStatus.APPLIED, sim.worldPrimitives.execute(cmd, 1).status, line)
        }
        fun save(sim: SimulationContext) = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { CheckpointWriter(it).writeWorld(sim) }
        }.toByteArray()
        try {
            ctx.advance(Step(0, 1.0, "sim-tick"))
            run(ctx, "destroy old_tank")
            run(ctx, "world sleep old")
            ctx.advance(Step(1, 1.0, "sim-tick"))
            val key = "old" to "old_tank"
            assertNotNull(ctx.currentStepState.modBus!!.actorForView(key))
            val loaded = DataInputStream(save(ctx).inputStream()).use {
                CheckpointReader(it).readWorld(worlds.associate { sw -> sw.worldId to sw.map }, "old", definitions)
            }.context
            try {
                for (sim in listOf(ctx, loaded)) {
                    run(sim, "world wake old")
                    sim.advance(Step(2, 1.0, "sim-tick"))
                    assertNull(sim.currentStepState.modBus!!.actorForView(key))
                }
                kotlin.test.assertContentEquals(save(ctx), save(loaded))
            } finally { loaded.close() }
        } finally { ctx.close() }
    }

    @Test
    fun markerAndTextBudgetsApplyAcrossKindsAndSurviveReplacements() {
        val worlds = listOf("a", "b").map { ScenarioSubWorld(it, openMap()) }
        val scene = multiWorldScenario("limits", worlds, listOf(Player("p1", PlayerControl.LOCAL)),
            listOf(UnitSpawn("tank", "p1", "c_tank", Position(120.0, 120.0), 0.0)))
        val ctx = kotlin.test.assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        var step = 0L
        fun run(line: String, expected: SandboxCommandStatus = SandboxCommandStatus.APPLIED) {
            val parsed = kotlin.test.assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse(line, false), line)
            assertEquals(expected, ctx.worldPrimitives.execute(parsed.command, step).status, line)
        }
        try {
            repeat(128) { run("marker unit set m$it tank rect") }
            run("marker unit set overflow tank circle", SandboxCommandStatus.REJECTED)
            run("marker unit set m1 tank circle")
            run("text world set tag a 120 120 \"HQ\"")
            repeat(255) { run("text unit set t$it tank \"HQ\"") }
            run("text unit set overflow tank \"!\"", SandboxCommandStatus.REJECTED)
            run("text world set extra a 120 120 \"!\"", SandboxCommandStatus.REJECTED)
            run("text unit clear *")
            assertEquals(128, ctx.currentStepState.displays.size)
            run("marker clear *")
            assertTrue(ctx.currentStepState.displays.isEmpty())
            repeat(254) { run("text world set w$it a 120 120 A") }
            run("text unit set title tank A ttl=1t")
            step++
            run("text world set extra a 120 120 A")
        } finally { ctx.close() }
    }

    @Test
    fun tacticalCuesMigrateFilterAndExpireAcrossReplayAndSave() {
        val region = MapObjectDefinition(1, "gate", MapObjectKind.REGION, shape = MapObjectShape.Rect(80.0, 80.0, 80.0, 80.0))
        val worlds = listOf(ScenarioSubWorld("a", openMap(mapObjects = listOf(region))), ScenarioSubWorld("b", openMap()))
        val base = multiWorldScenario("cues", worlds, listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
            listOf(UnitSpawn("scout", "p1", "c_tank", Position(120.0, 120.0), 0.0),
                UnitSpawn("visitor", "p2", "c_tank", Position(500.0, 300.0), 0.0, worldId = "b")))
        val entry = "scripts/main.rwcmd"
        val scripts = mapOf(entry to """
            on start {
                marker area set gate @a:gate rect color="#44CCFF" pulse=true minimap=pulse
                marker area set rally @a:gate circle color=#AAFFFF visibility=always audience=player:p1
                marker unit set rescue scout arrow offscreen=true minimap=icon
                text unit set orders scout "[b]Hold[r]" ttl=4t offsetY=3
                sfx play assets/sounds/alert.ogg audience=player:p2 volume=2
                sfx play bell at=scout
                sfx play buzzer at=@a:gate
                sfx play chime at=120 120
                button screen set go top_center "Go"
                button screen set stop top_center "Stop"
            }
            on button go {
                tp scout b 180 180
                tp visitor @a:gate
            }
            on transfer_arrive @a:gate (u) {
                sfx play arrival at=@a:gate
            }
            on button stop {
                destroy scout
            }
        """.trimIndent())
        val catalog = ScriptWorldCatalog("a", worlds.associate { it.worldId to it.map.mapObjects })
        val result = RwcmdCompiler.compile(entry, scripts, catalog)
        val scene = base.copy(scriptEntry = entry, scriptSources = scripts,
            compiledScript = kotlin.test.assertIs<ScriptCompileResult.Ok>(result, result.toString()).program)
        val maps = worlds.associate { it.worldId to it.map }
        fun save(context: SimulationContext) = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { CheckpointWriter(it).writeWorld(context) }
        }.toByteArray()
        val golden = linkedMapOf<Long, ByteArray>()
        val tape = OfflineSandboxHost(scene, false).use { host ->
            val ctx = host.context
            val recorder = ReplayRecorder(host, ReplayIdentity("test", "a".repeat(64), "map:cues.map"), interval = 2)
            fun tick(step: Long) {
                host.advance(Step(step, 1.0, "sim-tick"))
                recorder.committed()
                golden[step] = save(ctx)
            }
            tick(0)
            fun view(w: String, player: String = "p1") = ctx.observePlayer(ctx.world, player, w)
            assertEquals(listOf("gate", "rally", "rescue"), view("a").markers.map { it.id })
            assertEquals(0x44ccff, view("a").markers.first().color)
            assertTrue(view("a", "p2").markers.isEmpty())
            assertTrue(view("a", "p2").unitTexts.isEmpty())
            assertTrue(view("a").unitTexts.single().spans.first().bold)
            val listener = SoundListener(Position(120.0, 120.0), 80f)
            assertEquals(listOf("bell", "buzzer", "chime"), ctx.consumeSounds(ctx.world, "p1", listener).sounds.map { it.eventId })
            assertEquals(listOf("assets/sounds/alert.ogg"), ctx.consumeSounds(ctx.world, "p2", listener).sounds.map { it.eventId })
            fun press(id: String, step: Long, w: String) {
                kotlin.test.assertIs<ActionResult.Accepted>(ctx.submit(ScriptButtonAction(id, "p1", id, ctx.world, step, w)))
            }
            press("go", 1L, "a")
            tick(1)
            assertTrue(view("a").markers.none { it.id == "gate" })
            assertTrue(ctx.consumeSounds(ctx.world, "p1", listener).sounds.none { it.eventId == "arrival" })
            assertTrue(ctx.consumeSounds(ctx.world, "p2", listener).sounds.any { it.eventId == "arrival" })
            tick(2)
            assertEquals("rescue", view("b").markers.single().id)
            assertTrue(view("a").unitTexts.isEmpty())
            assertEquals("orders", view("b").unitTexts.single().id)
            assertTrue(view("b", "p2").markers.isEmpty())
            press("stop", 5L, "b")
            tick(3)
            val loaded = DataInputStream(save(ctx).inputStream()).use { CheckpointReader(it).readWorld(maps, "a", coreDefinitions) }.context
            try {
                for (step in 4L..5L) {
                    tick(step)
                    loaded.advance(Step(step, 1.0, "sim-tick"))
                    assertTrue(view("b").unitTexts.isEmpty())
                    assertEquals(step == 5L, view("b").markers.isEmpty())
                    kotlin.test.assertContentEquals(save(ctx), save(loaded))
                }
            } finally { loaded.close() }
            ReplayTape.decode(recorder.snapshot().encode())
        }
        for (start in listOf(-1L, 1L)) {
            ReplayDriver(tape, maps, "a", coreDefinitions, targetStep = start, entryScript = entry,
                scriptSources = scripts, compiledScript = scene.compiledScript).use { driver ->
                if (start == -1L) driver.advance()
                while (true) {
                    val ctx = driver.host.context
                    kotlin.test.assertContentEquals(golden.getValue(ctx.stepIndex), save(ctx))
                    if (ctx.stepIndex in 0L..1L) for (seat in listOf("p1","p2")) {
                        ctx.consumeSounds(ctx.world, seat, SoundListener(Position(120.0,120.0), 80f))
                    }
                    if (driver.ended) break
                    driver.advance()
                }
            }
        }
    }

    @Test
    fun eliminationAndTerminalSettlementRetireWholeOrdersAcrossWorlds() {
        val scene = multiWorldScenario(
            "scheduled", listOf(ScenarioSubWorld("a", openMap()), ScenarioSubWorld("b", openMap())),
            (1..3).map { Player("p$it", PlayerControl.LOCAL) },
            listOf(UnitSpawn("first", "p1", "c_tank", Position(70.0, 70.0), 0.0, worldId = "a"),
                UnitSpawn("wing", "p1", "c_tank", Position(70.0, 150.0), 0.0, worldId = "a"),
                UnitSpawn("second", "p2", "c_tank", Position(500.0, 500.0), 0.0, worldId = "a"),
                UnitSpawn("third", "p3", "c_tank", Position(250.0, 250.0), 0.0, worldId = "b")),
            winMode = MatchWinMode.ELIMINATION,
        )
        OfflineSandboxHost(scene, true).use { host ->
            val ctx = host.context
            fun destroy(id: String, step: Long) {
                val cmd = kotlin.test.assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse("destroy $id", false))
                assertEquals(SandboxCommandStatus.APPLIED, ctx.worldPrimitives.execute(cmd.command, step).status)
                ctx.advance(Step(step, 1.0, "sim-tick")).ensureMaterialized()
            }
            ctx.advance(Step(0, 1.0, "sim-tick")).ensureMaterialized()
            val goal = Position(310.0, 320.0)
            val group = assertNotNull(ctx.requestGroupMove("p1", listOf("first", "wing"), goal, true))
            for ((id, owner, world) in listOf(Triple("first", "p1", "a"), Triple("second", "p2", "a"), Triple("third", "p3", "b"))) {
                val action = MoveAction("move-$id", owner, id, goal, ctx.world, 25, worldId = world)
                ctx.currentStepState.orders.enqueue(action, group, "batch-$owner", world)
            }
            destroy("wing", 1)
            destroy("first", 2)
            assertFalse(ctx.observe().matchOutcome!!.isFinished)
            assertEquals(listOf("p2", "p3"), ctx.currentStepState.orders.entries.map { it.action.actorPlayerId })
            destroy("second", 3)
            assertTrue(ctx.observe().matchOutcome!!.isFinished)
            assertTrue(ctx.currentStepState.orders.entries.isEmpty())
        }
    }

    @Test
    fun sleepingOldFrontStopsIncomeAndCannotHoldVictory() {
        val pit = openMap(resourcePoolCells = buildSet { for (x in 4..6) for (y in 4..6) add(x to y) })
        val site = ConstructionPlacement.snap(Position(100.0, 100.0), coreDefinitions.getValue("extractorT1").building?.anchor)
        for (mode in listOf(MatchWinMode.SANDBOX, MatchWinMode.ELIMINATION)) {
            val scene = multiWorldScenario("stages", listOf(ScenarioSubWorld("a", pit), ScenarioSubWorld("b", openMap())),
                listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
                listOf(UnitSpawn("mine", "p1", "extractorT1", site, 0.0, worldId = "a"),
                    UnitSpawn("enemy", "p2", "c_tank", Position(520.0, 520.0), 0.0, worldId = "a"),
                    UnitSpawn("scout", "p1", "c_tank", Position(200.0, 200.0), 0.0, worldId = "b")),
                winMode = mode)
            OfflineSandboxHost(scene, true).use { host ->
                val ctx = host.context
                host.advance(Step(0, 1.0, "sim-tick"))
                assertFalse(ctx.observe().matchOutcome?.isFinished == true)
                host.submit(SandboxCommandRequest(1, ctx.world, host.generation, "/world sleep a fallback=b"))
                host.advance(Step(1, 1.0, "sim-tick"))
                assertEquals(SandboxCommandStatus.APPLIED, host.receipt(1)!!.status)
                kotlin.test.assertIs<ActionResult.Rejected>(ctx.submit(StopAction("halt", "p2", "enemy", ctx.world)))
                if (mode == MatchWinMode.ELIMINATION) {
                    assertTrue(ctx.observe().matchOutcome!!.isFinished)
                    assertEquals(MatchPlayerStatus.ELIMINATED, ctx.observe().matchOutcome!!.statusOf("p2"))
                } else {
                    val balance = ctx.observe().economy!!.balances
                    val time = ctx.subWorldSteppedCount("a")
                    val frozen = ctx.currentStepState.subWorlds!!.getValue("a").state
                    val epoch = frozen.stepIndex
                    for (step in 2L..95L) host.advance(Step(step, 1.0, "sim-tick"))
                    assertEquals(balance, ctx.observe().economy!!.balances)
                    assertEquals(time, ctx.subWorldSteppedCount("a"))
                    assertEquals(epoch, frozen.stepIndex)
                    host.submit(SandboxCommandRequest(2, ctx.world, host.generation, "/world wake a"))
                    for (step in 96L..189L) host.advance(Step(step, 1.0, "sim-tick"))
                    assertTrue(ctx.observe().economy!!.balances.getValue("p1") > balance.getValue("p1"))
                }
                assertTrue(ctx.currentStepState.matchRuntime!!.participants.values.all { it.unitsLost == 0 && it.unitsKilled == 0 })
            }
        }
    }

    @Test
    fun retiredStagesFreezeWithoutCloningAndDestructionIsSilent() {
        val worlds = listOf("a","b","c").map { ScenarioSubWorld(it,openMap()) }
        val scene = multiWorldScenario("stages",worlds,
            listOf(Player("p1",PlayerControl.LOCAL),Player("p2",PlayerControl.LOCAL)),
            worlds.map { UnitSpawn("tank_"+it.worldId,"p1","c_tank",Position(120.0,120.0),0.0,worldId=it.worldId) })
        val init = SimulationContext.initialize(scene)
        val ctx = kotlin.test.assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            var time = 0L
            fun slot(id: String) = ctx.currentStepState.subWorlds!!.getValue(id)
            fun tick() { ctx.advance(Step(time++,1.0,"sim-tick")) }
            fun run(line: String, allowed: Boolean = true) {
                val parsed = WorldPrimitiveParser.parse(line,false)
                val cmd = kotlin.test.assertIs<WorldPrimitiveParseResult.Parsed>(parsed,line).command
                val receipt = ctx.worldPrimitives.execute(cmd,time)
                assertEquals(if (allowed) SandboxCommandStatus.APPLIED else SandboxCommandStatus.REJECTED,receipt.status,line)
            }
            tick()
            run("world select set a audience=player:p1")
            assertFailsWith<KnowledgeException> { ctx.observePlayer(ctx.world,"p1","b") }
            ctx.observePlayer(ctx.world,"p2","b")
            run("world select revoke a audience=player:p1",false)
            run("world select allow b audience=player:p1 label=\"Second\"")
            ctx.observePlayer(ctx.world,"p1","b")
            run("world sleep a fallback=b")
            tick()
            val paused = slot("a").state
            val step = slot("a").steppedSteps
            repeat(4) { tick() }
            assertTrue(slot("a").sharedDormant && paused === slot("a").state)
            assertEquals(step,slot("a").steppedSteps)
            assertTrue("tank_a" in paused.units)
            assertEquals(setOf("tank_a", "tank_b", "tank_c"), ctx.livingOwnUnitIds(ctx.world, "p1"))
            assertTrue(ctx.livingOwnUnitIds(ctx.world, "p2").isEmpty())
            assertFailsWith<KnowledgeException> { ctx.livingOwnUnitIds(ctx.world, "unknown") }
            for (operation in listOf("world wake a", "world destroy a")) {
                val aborted = assertFailsWith<IllegalStateException> {
                    ctx.advanceInternal(Step(time, 1.0, "sim-tick"), injectFailureAfterUpdate = true) { run(operation) }
                }
                assertEquals("Injected candidate step failure", aborted.message)
                assertTrue(slot("a").state === paused && slot("a").sleeping && !slot("a").destroyed)
                assertTrue("tank_a" in paused.units)
            }
            run("world wake a")
            assertTrue(paused !== slot("a").state)
            tick()
            assertEquals(step+1,slot("a").steppedSteps)
            run("world sleep b")
            tick()
            val prior = slot("b").state
            val state = ctx.currentStepState
            val cost = com.rustedwarfare.reforge.core.sim.economy.SitePayment("p1", "worker", "builder", 35)
            state.buildingWork = state.buildingWork.withPayments(mapOf("tank_b" to cost, "tank_a" to cost))
            run("world destroy b")
            assertEquals(mapOf("tank_a" to cost), state.buildingWork.payments)
            assertFalse("tank_b" in ctx.livingOwnUnitIds(ctx.world, "p1"))
            assertTrue("tank_b" in prior.units)
            assertTrue(slot("b").state.units.isEmpty())
            assertTrue(ctx.currentStepState.pendingEvents.none { it.kind=="unit-died" })
            assertTrue(ctx.currentStepState.matchRuntime!!.participants.values.all { it.unitsLost == 0 && it.unitsKilled == 0 })
            run("world select allow b",false)
            run("world wake b",false)
            run("world sleep b",false)
            run("world destroy c")
            run("world sleep a",false)
            run("world destroy a",false)
            run("tp tank_a b 180 180", false)
            run("spawn c_tank b 180 180 p1", false)
            tick()
            fun save(context: SimulationContext) = ByteArrayOutputStream().also { out ->
                DataOutputStream(out).use { CheckpointWriter(it).writeWorld(context) }
            }.toByteArray()
            val bytes = save(ctx)
            val restored = DataInputStream(bytes.inputStream()).use {
                CheckpointReader(it).readWorld(worlds.associate { sw -> sw.worldId to sw.map }, "a", coreDefinitions)
            }.context
            try {
                assertTrue(restored.currentStepState.subWorlds!!.getValue("b").destroyed)
                assertFailsWith<KnowledgeException> { restored.observePlayer(restored.world, "p1", "b") }
                restored.advance(Step(time, 1.0, "sim-tick"))
                tick()
                kotlin.test.assertContentEquals(save(ctx), save(restored))
            } finally { restored.close() }
        } finally { ctx.close() }
    }

    @Test
    fun subWorldsIsolateCombatFogBuildingsAndAiWhileSharingEconomyAndStepIndex() {
        val mainMap = openMap(
            widthTiles = 30,
            heightTiles = 30,
            resourcePoolCells = buildSet { for (c in 4..6) for (r in 4..6) add(c to r) },
        )
        val bunkerMap = openMap(
            widthTiles = 60,
            heightTiles = 60,
            resourcePoolCells = buildSet { for (c in 50..52) for (r in 4..6) add(c to r) },
        )
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "alpha"),
            Player("p2", PlayerControl.AI, teamId = "beta"),
        )
        // Put opposing tanks at the EXACT SAME coordinates (200, 200) in different sub-worlds,
        // and put p1's Command Center far away at (1080, 1080) in bunker so (10,10) in bunker is strictly black to p1.
        val extPos = ConstructionPlacement.snap(Position(100.0, 100.0), coreDefinitions.getValue("extractorT1").building?.anchor)
        val p1HqPos = ConstructionPlacement.snap(Position(1080.0, 1080.0), coreDefinitions.getValue("commandCenter").building?.anchor)
        val p2HqPos = ConstructionPlacement.snap(Position(800.0, 800.0), coreDefinitions.getValue("commandCenter").building?.anchor)
        val spawns = listOf(
            UnitSpawn("p1_tank_main", "p1", "c_tank", Position(200.0, 200.0), heading = 0.0, worldId = "main"),
            UnitSpawn("p1_ext_main", "p1", "extractorT1", extPos, heading = 0.0, worldId = "main"),
            UnitSpawn("p1_hq_bunker", "p1", "commandCenter", p1HqPos, heading = 0.0, worldId = "bunker"),
            UnitSpawn("p2_tank_bunker", "p2", "c_tank", Position(200.0, 200.0), heading = 180.0, worldId = "bunker"),
            UnitSpawn("p2_hq_bunker", "p2", "commandCenter", p2HqPos, heading = 0.0, worldId = "bunker"),
        )
        val scenario = multiWorldScenario(
            scenarioId = "multi-isolation",
            worlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = false),
                ScenarioSubWorld("bunker", bunkerMap, wakeOnEnter = false),
            ),
            players = players,
            units = spawns,
            winMode = MatchWinMode.STANDARD,
        )
        val observedAiSubWorlds = mutableSetOf<String>()
        val observedAiEnemyIds = mutableSetOf<String>()
        val observedAiPools = mutableSetOf<Pair<Int, Int>>()
        var blueprintSubmitted = false
        var blueprintResult: ActionResult? = null
        val spyAi = object : AiController {
            override val id: String = "spy-ai"
            override fun onMatchStart(context: AiMatchContext) = Unit
            override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                observedAiSubWorlds += observation.subWorldId
                for (u in observation.units) {
                    if (u.ownerPlayerId != "p2") observedAiEnemyIds += u.unitId
                }
                observedAiPools.addAll(observation.knownResourcePoolCells())
                if (!blueprintSubmitted && observation.subWorldId == "bunker") {
                    blueprintSubmitted = true
                    val bpPos = ConstructionPlacement.snap(
                        Position(260.0, 260.0),
                        coreDefinitions.getValue("landFactory").building?.anchor,
                    )
                    blueprintResult = sink.submit(
                        PlaceBlueprintAction(
                            actionId = sink.nextActionId("bp"),
                            actorPlayerId = "p2",
                            placements = listOf(BlueprintPlacementRequest("landFactory", bpPos)),
                            world = sink.world,
                        ),
                    )
                }
            }
        }

        val init = SimulationContext.initialize(scenario)
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val ctx = init.context
        try {
            ctx.registerAiController(ctx.world, "p2", spyAi)

            // Cross-world AttackAction must be rejected (target does not exist in main).
            val crossAttack = ctx.submit(
                AttackAction("cross-atk-1", "p1", "p1_tank_main", "p2_tank_bunker", ctx.world),
            )
            assertTrue(crossAttack is ActionResult.Rejected, "Cross-world AttackAction must be rejected: $crossAttack")

            val initialP1TankHp = ctx.observe().units.first { it.unitId == "p1_tank_main" }.health!!
            val initialP2TankHp = ctx.observe().units.first { it.unitId == "p2_tank_bunker" }.health!!

            for (s in 0L until 90L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }

            val hostObs = ctx.observe()
            assertEquals(89L, hostObs.stepIndex)
            assertFalse(hostObs.matchOutcome?.isFinished == true, "p1 has HQ in bunker and must stay active")
            assertEquals(MatchPlayerStatus.ACTIVE, hostObs.matchOutcome?.statusOf("p1"))
            assertEquals(MatchPlayerStatus.ACTIVE, hostObs.matchOutcome?.statusOf("p2"))

            // Shared economy accrued income from p1's extractor in main + HQ in bunker.
            val p1Credits = hostObs.economy!!.balances.getValue("p1")
            assertTrue(p1Credits > 1000L, "Shared credits should grow from income across sub-worlds: $p1Credits")

            // Zero cross-world combat damage despite sharing exact (200, 200) coordinates.
            val p1Tank = hostObs.units.first { it.unitId == "p1_tank_main" }
            val p2Tank = hostObs.units.first { it.unitId == "p2_tank_bunker" }
            assertEquals("main", p1Tank.worldId)
            assertEquals("bunker", p2Tank.worldId)
            assertEquals(initialP1TankHp, p1Tank.health, "p1 tank in main must not take cross-world fire")
            assertEquals(initialP2TankHp, p2Tank.health, "p2 tank in bunker must not take cross-world fire")

            // Strict fog isolation per sub-world: p1 sees (10,10) in main, NOT (10,10) in bunker (p1 HQ is far away at (25,25)).
            val p1MainObs = ctx.observePlayer(ctx.world, "p1", "main")
            val p1BunkerObs = ctx.observePlayer(ctx.world, "p1", "bunker")
            assertEquals("main", p1MainObs.subWorldId)
            assertEquals("bunker", p1BunkerObs.subWorldId)
            assertTrue(p1MainObs.vision!!.contains(10, 10), "p1 tank in main must reveal main (10,10)")
            assertFalse(p1BunkerObs.vision!!.contains(10, 10), "p1 tank in main must NOT reveal bunker (10,10)")
            assertNull(p1MainObs.units.firstOrNull { it.unitId == "p2_tank_bunker" })
            assertNull(p1BunkerObs.units.firstOrNull { it.unitId == "p2_tank_bunker" })
            assertNotNull(p1BunkerObs.units.firstOrNull { it.unitId == "p1_hq_bunker" })
            assertNull(p1BunkerObs.units.firstOrNull { it.unitId == "p1_tank_main" })

            // Building footprint isolation: extractor at (5,5) in main blocks (5,5) in main ONLY, not in bunker.
            val p2BunkerObs = ctx.observePlayer(ctx.world, "p2", "bunker")
            assertFalse(ctx.observePlayer(ctx.world, "p2", "main").vision!!.contains(10, 10))
            assertTrue(p2BunkerObs.vision!!.contains(10, 10))
            val bunkerTerrain = ctx.authorizedNavigationTerrain(ctx.world, "p1", MovementType.LAND)
            assertNotNull(bunkerTerrain)

            // AI only ran in bunker (where p2 has units), never saw main's units or main's resource pool (5,5),
            // and its unitless PlaceBlueprintAction landed inside bunker (NOT main).
            assertEquals(setOf("bunker"), observedAiSubWorlds)
            assertFalse("p1_tank_main" in observedAiEnemyIds, "AI in bunker must never see main units")
            assertFalse((5 to 5) in observedAiPools, "AI in bunker must never see main resource pool (5,5)")
            assertTrue(blueprintResult is ActionResult.Accepted, "AI blueprint in non-default bunker must succeed: $blueprintResult")
            assertTrue(
                ctx.observePlayer(ctx.world, "p2", "bunker").constructionBlueprints.isNotEmpty(),
                "AI blueprint must reside in bunker's blueprint pool",
            )
            assertTrue(
                ctx.observePlayer(ctx.world, "p2", "main").constructionBlueprints.isEmpty(),
                "AI blueprint in bunker must NOT leak into main's blueprint pool",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun wakeOnEnterDormantSubWorldSkipsSteppingUntilEntryAndCandidateRollbackIsZeroPollution() {
        val mainMap = openMap(
            mapObjects = listOf(
                MapObjectDefinition(
                    uid = 1,
                    name = "gate_out",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Rect(180.0, 180.0, 40.0, 40.0),
                ),
            ),
        )
        val walledCells = buildSet { for (c in 20..26) for (r in 20..26) add(c to r) }
        val secretTotal = 30 * 30
        val secretBlocking = BlockingGrid(30, 30, BooleanArray(secretTotal) { idx -> (idx % 30 to idx / 30) in walledCells })
        val secretMap = MapDefinition(
            widthTiles = 30,
            heightTiles = 30,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(secretTotal) { 1 },
            blocking = secretBlocking,
            waterBlockingOverride = secretBlocking,
            hoverBlockingOverride = secretBlocking,
            overCliffBlockingOverride = secretBlocking,
            overCliffWaterBlockingOverride = secretBlocking,
            mapObjects = listOf(
                MapObjectDefinition(
                    uid = 2,
                    name = "gate_in",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Rect(200.0, 200.0, 40.0, 40.0),
                ),
                MapObjectDefinition(
                    uid = 3,
                    name = "walled_room",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Rect(420.0, 420.0, 80.0, 80.0),
                ),
            ),
        )
        val scenario = multiWorldScenario(
            scenarioId = "wake-and-rollback",
            worlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = false),
                ScenarioSubWorld("secret", secretMap, wakeOnEnter = true),
            ),
            players = listOf(Player("p1", PlayerControl.LOCAL)),
            units = listOf(
                UnitSpawn("scout", "p1", "c_tank", Position(200.0, 200.0), heading = 0.0, worldId = "main"),
            ),
        )

        val prevStrict = StepState.strictCandidateValidation
        StepState.strictCandidateValidation = true
        try {
            OfflineSandboxHost(scenario, deploymentEnabled = true).use { host ->
                val ctx = host.context
                assertTrue(ctx.isSubWorldAwake("main"))
                assertFalse(ctx.isSubWorldAwake("secret"), "Empty wake_on_enter sub-world must start dormant")
                assertEquals(0L, ctx.subWorldSteppedCount("secret"))

                // Advance 30 ticks while secret is empty: secret must remain dormant with 0 steps.
                for (s in 0L until 30L) {
                    host.advance(Step(s, 1.0, "sim-tick"))
                }
                assertFalse(ctx.isSubWorldAwake("secret"))
                assertEquals(0L, ctx.subWorldSteppedCount("secret"), "Dormant sub-world must execute 0 steps")
                assertEquals(30L, ctx.subWorldSteppedCount("main"))
                assertFalse(
                    ctx.observePlayer(ctx.world, "p1", "secret").vision!!.contains(11, 11),
                    "Dormant secret world must stay fogged before unit enters",
                )

                // Inject candidate-step failure after update and verify primary multi-world state is 100% unpolluted.
                val beforeObs = ctx.observe()
                val beforeMainSteps = ctx.subWorldSteppedCount("main")
                val beforeSecretSteps = ctx.subWorldSteppedCount("secret")
                val beforeSecretAwake = ctx.isSubWorldAwake("secret")
                val beforeScout = beforeObs.units.single()
                assertFailsWith<IllegalStateException> {
                    ctx.advanceWithInjectedFailureForTest(Step(30L, 1.0, "sim-tick"))
                }
                val afterRollbackObs = ctx.observe()
                assertEquals(beforeObs.stepIndex, afterRollbackObs.stepIndex)
                assertEquals(beforeScout.position, afterRollbackObs.units.single().position)
                assertEquals(beforeScout.worldId, afterRollbackObs.units.single().worldId)
                assertEquals(beforeMainSteps, ctx.subWorldSteppedCount("main"))
                assertEquals(beforeSecretSteps, ctx.subWorldSteppedCount("secret"))
                assertEquals(beforeSecretAwake, ctx.isSubWorldAwake("secret"))

                // Blocked /tp into dormant secret must be atomically rejected WITHOUT waking or stepping secret!
                val blockedTp = host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/tp scout @secret:walled_room"))
                assertEquals(SandboxCommandStatus.QUEUED, blockedTp.status)
                host.advance(Step(30L, 1.0, "sim-tick"))
                assertEquals("main", ctx.observe().units.single { it.unitId == "scout" }.worldId)
                assertFalse(ctx.isSubWorldAwake("secret"), "Rejected /tp must NOT prematurely wake dormant sub-world")
                assertEquals(0L, ctx.subWorldSteppedCount("secret"), "Rejected /tp must keep dormant sub-world at 0 steps")

                // Now /tp scout from main into open @secret:gate_in: wakes on landing tick & reveals fog on tick 1!
                val tpReceipt = host.submit(SandboxCommandRequest(2L, ctx.world, host.generation, "/tp scout @secret:gate_in"))
                assertEquals(SandboxCommandStatus.QUEUED, tpReceipt.status)
                host.advance(Step(31L, 1.0, "sim-tick"))

                assertTrue(ctx.isSubWorldAwake("secret"), "Transfer into dormant sub-world must wake it immediately")
                assertEquals(0L, ctx.subWorldSteppedCount("secret"), "Landing tick wakes & reveals fog without pre-stepping empty sub-world")
                val landedUnit = ctx.observe().units.single { it.unitId == "scout" }
                assertEquals("secret", landedUnit.worldId)
                assertTrue(
                    ctx.observePlayer(ctx.world, "p1", "secret").vision!!.contains(11, 11),
                    "Arriving unit must trigger first-tick fog reveal in destination sub-world",
                )
                assertFalse(
                    ctx.observePlayer(ctx.world, "p1", "main").vision!!.contains(10, 10),
                    "Departed unit must stop granting live vision in source sub-world",
                )

                // Next tick steps the newly awakened secret sub-world!
                host.advance(Step(32L, 1.0, "sim-tick"))
                assertEquals(1L, ctx.subWorldSteppedCount("secret"))
            }
        } finally {
            StepState.strictCandidateValidation = prevStrict
        }
    }

    @Test
    fun dormantDefaultWorldSpawnRespectsCandidateRollbackAndPersistsOnCommit() {
        val mainMap = openMap()
        val bunkerMap = openMap()
        val scenario = multiWorldScenario(
            scenarioId = "dormant-default-spawn-rollback",
            worlds = listOf(
                ScenarioSubWorld("main", mainMap, wakeOnEnter = true),
                ScenarioSubWorld("bunker", bunkerMap, wakeOnEnter = false),
            ),
            players = listOf(Player("p1", PlayerControl.LOCAL)),
            units = listOf(
                UnitSpawn("bunker_guard", "p1", "c_tank", Position(200.0, 200.0), heading = 0.0, worldId = "bunker"),
            ),
            defaultWorldId = "main",
        )
        val prevStrict = StepState.strictCandidateValidation
        StepState.strictCandidateValidation = true
        try {
            OfflineSandboxHost(scenario, deploymentEnabled = true).use { host ->
                val ctx = host.context
                assertFalse(ctx.isSubWorldAwake("main"), "Empty wake_on_enter default world must start dormant")
                // Advance 2 ticks so main enters sharedDormant == true.
                host.advance(Step(0L, 1.0, "sim-tick"))
                host.advance(Step(1L, 1.0, "sim-tick"))
                assertFalse(ctx.isSubWorldAwake("main"))
                assertEquals(0L, ctx.subWorldSteppedCount("main"))

                // Inject failure after spawning into sharedDormant defaultWorld: primary slot must stay 100% clean.
                val spawnReq = SandboxCommandRequest(1L, ctx.world, host.generation, "/spawn c_tank 180 180 p1")
                val parsed = (SandboxCommands.parse(spawnReq.text) as SandboxParseResult.Parsed).command
                assertFailsWith<IllegalStateException> {
                    ctx.advanceInternal(Step(2L, 1.0, "sim-tick"), injectFailureAfterUpdate = true) {
                        ctx.subWorldCoordinator.ensureSlotMutableAndMounted("main", wake = true)
                        com.rustedwarfare.reforge.core.sim.economy.UnitRegistration.sandbox(
                            ctx.currentStepState,
                            checkNotNull(ctx.currentScenario),
                            parsed as SandboxCommand.Spawn,
                            "rollback-probe",
                        )
                    }
                }
                assertFalse(ctx.isSubWorldAwake("main"), "Rolled-back spawn must not wake dormant default world")
                assertEquals(1, ctx.observe().units.size, "Rolled-back spawn must not leak unit into primary slot")

                // Commit real /spawn into sharedDormant defaultWorld and verify unit persists across sub-world views.
                assertEquals(SandboxCommandStatus.QUEUED, host.submit(spawnReq).status)
                host.advance(Step(2L, 1.0, "sim-tick"))
                assertTrue(ctx.isSubWorldAwake("main"), "Committed /spawn must wake dormant default world")
                val spawnedId = host.receipt(1L)!!.unitId!!
                assertEquals("main", ctx.observe().units.single { it.unitId == spawnedId }.worldId)
                assertNotNull(ctx.observePlayer(ctx.world, "p1", "main").units.firstOrNull { it.unitId == spawnedId })
                // Switch view to bunker and back to main; unit must remain intact on subsequent ticks.
                assertNotNull(ctx.observePlayer(ctx.world, "p1", "bunker").units.firstOrNull { it.unitId == "bunker_guard" })
                host.advance(Step(3L, 1.0, "sim-tick"))
                assertNotNull(ctx.observePlayer(ctx.world, "p1", "main").units.firstOrNull { it.unitId == spawnedId })
            }
        } finally {
            StepState.strictCandidateValidation = prevStrict
        }
    }
}
