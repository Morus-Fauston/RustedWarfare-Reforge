package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioSubWorld
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.executePrimitiveTextFromScript
import com.rustedwarfare.reforge.core.sim.primitives.EntitySelector
import com.rustedwarfare.reforge.core.sim.primitives.SelectorResolveResult
import com.rustedwarfare.reforge.core.sim.primitives.SelectorSort
import com.rustedwarfare.reforge.core.sim.primitives.WorldTargetSelector
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngP040005RwcmdVmWatchdogHandlesAndRngTest {

    private fun buildScenario(
        worldSeed: Int = 20260405,
        extraUnits: List<UnitSpawn> = emptyList(),
        objects: List<MapObjectDefinition> = defaultObjects(),
        blockedWater: Boolean = false,
        players: List<Player> = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "t1"),
            Player("p2", PlayerControl.AI, teamId = "t2"),
        ),
    ): Scenario {
        val root = Path.of(checkNotNull(System.getProperty("p001.inputs.dir")))
        val tank = (ContentLoader.loadUnitVariant(root.resolve("units/weaponless_tank.ini")) as ContentResult.Success).value
        val ts = TileSetDefinition(1, "terrain", 20, 20, Path.of("terrain.png"), emptySet())
        val mainCells = 30 * 20
        val mainMap = MapDefinition(
            widthTiles = 30,
            heightTiles = 20,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(ts),
            groundGids = IntArray(mainCells) { 1 },
            blocking = BlockingGrid(
                30,
                20,
                BooleanArray(mainCells) { idx ->
                    val col = idx % 30
                    val row = idx / 30
                    blockedWater || (col in 20..24 && row in 0..5)
                },
            ),
            mapObjects = objects,
        )
        val bunkerMap = MapDefinition(
            widthTiles = 16,
            heightTiles = 16,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(ts),
            groundGids = IntArray(256) { 1 },
            blocking = BlockingGrid(16, 16, BooleanArray(256) { false }),
            mapObjects = listOf(
                MapObjectDefinition(
                    uid = 20,
                    name = "bunker_pad",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Rect(60.0, 60.0, 120.0, 120.0),
                ),
            ),
        )
        val unitList = if (extraUnits.isEmpty()) {
            listOf(
                UnitSpawn("u1", "p1", tank.id, Position(100.0, 100.0), 0.0, worldId = "main"),
                UnitSpawn("u2", "p1", tank.id, Position(140.0, 100.0), 0.0, worldId = "main"),
                UnitSpawn("u3", "p1", tank.id, Position(180.0, 100.0), 0.0, worldId = "main"),
                UnitSpawn("e1", "p2", tank.id, Position(300.0, 260.0), 180.0, worldId = "main"),
            )
        } else extraUnits

        val objIds = unitList.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = "eng-p040-005-vm",
            map = mainMap,
            unitDefinitions = mapOf(tank.id to tank),
            players = players,
            units = unitList,
            coordinateModel = CoordinateModel("screen-plane", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("fixed-sim-tick", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(4.0, 8.0),
            combatContract = CombatContract(
                worldSeed = worldSeed,
                initialFrameCounter = 0,
                unitObjectIds = objIds,
                nextObjectId = (unitList.size + 10L),
            ),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 1000L)),
            subWorlds = listOf(
                ScenarioSubWorld("main", mainMap),
                ScenarioSubWorld("bunker", bunkerMap),
            ),
            defaultWorldId = "main",
        )
    }

    private fun defaultObjects(): List<MapObjectDefinition> = listOf(
        MapObjectDefinition(uid = 1, name = "open_zone", kind = MapObjectKind.REGION, shape = MapObjectShape.Rect(40.0, 40.0, 180.0, 160.0)),
        MapObjectDefinition(uid = 2, name = "blocked_zone", kind = MapObjectKind.REGION, shape = MapObjectShape.Rect(400.0, 0.0, 100.0, 120.0)),
    )

    @Test
    fun xoroshiroMapLogicRngIsDeterministicSharedWithRandomSelectorAndIsolatedFromAi() {
        val rngA = MapLogicRng.fromMatchSeed(12345)
        val rngB = MapLogicRng.fromMatchSeed(12345)
        val seqA = List(16) { rngA.nextLong() }
        val seqB = List(16) { rngB.nextLong() }
        assertEquals(seqA, seqB, "Same match seed must yield identical Xoroshiro128++ sequence")

        val rngFork = rngA.copy()
        assertEquals(rngA.nextIntInclusive(1, 100), rngFork.nextIntInclusive(1, 100))
        assertEquals(rngA.nextDoubleRange(-5.0, 5.0), rngFork.nextDoubleRange(-5.0, 5.0))
        assertEquals(rngA.chance(0.35), rngFork.chance(0.35))

        // Verify `@e[..., sort=random]` consumes the exact same StepState MapLogicRng
        val scenario = buildScenario(worldSeed = 778899)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            val rules = ctx.currentStepState.ensureMutableDynamicRules()
            val rng = rules.ensureMapLogicRng(778899)
            val s0Before = rng.s0
            val s1Before = rng.s1
            val selRes = assertIs<SelectorResolveResult.Matched>(
                WorldTargetSelector.select(
                    state = ctx.currentStepState,
                    rootScenario = scenario,
                    selector = EntitySelector(owner = "p1", sort = SelectorSort.RANDOM),
                    defaultWorldId = "main",
                ),
            )
            assertEquals(3, selRes.entities.size)
            assertTrue(rng.s0 != s0Before || rng.s1 != s1Before, "@e[..., sort=random] must advance shared mapLogicRng")

            // `rand.point` returns legal passable coordinate in open_zone and null in fully blocked_zone
            val openObj = defaultObjects()[0]
            val blockedObj = defaultObjects()[1]
            val pt = rng.samplePassablePoint(ctx, "main", openObj, "land")
            assertNotNull(pt)
            assertTrue(openObj.shape.containsPoint(pt.x, pt.y))
            val noPt = rng.samplePassablePoint(ctx, "main", blockedObj, "land")
            assertNull(noPt, "Fully land-blocked region must deterministically return null without infinite loop")
            val airPt = rng.samplePassablePoint(ctx, "main", blockedObj, "air")
            assertNotNull(airPt, "Air passable mode must succeed over land-blocked region")
        } finally {
            ctx.close()
        }

        // Physical isolation proof: hammering `rand.*` in ctx1 does not alter p2 AI simulation in ctx2
        val ctxNoRand = assertIs<InitResult.Accepted>(SimulationContext.initialize(buildScenario(worldSeed = 4242))).context
        val ctxHeavyRand = assertIs<InitResult.Accepted>(SimulationContext.initialize(buildScenario(worldSeed = 4242))).context
        try {
            val heavyRng = ctxHeavyRand.currentStepState.ensureMutableDynamicRules().ensureMapLogicRng(4242)
            repeat(500) { heavyRng.nextLong() }
            for (step in 0L until 10L) {
                val obs1 = ctxNoRand.advance(Step(step, 1.0, "sim-tick"))
                val obs2 = ctxHeavyRand.advance(Step(step, 1.0, "sim-tick"))
                assertEquals(obs1.units.map { it.unitId to it.position }, obs2.units.map { it.unitId to it.position })
            }
        } finally {
            ctxNoRand.close()
            ctxHeavyRand.close()
        }
    }

    @Test
    fun generationalHandlesSurviveCrossSubWorldTransferAndDegradeToSafeNoopWhenSlotReused() {
        val scenario = buildScenario()
        val catalog = ScriptWorldCatalog(
            defaultWorldId = "main",
            objectsByWorldId = scenario.subWorlds.associate { it.worldId to it.map.mapObjects },
        )
        val compiled = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile(
                entryScript = "scripts/main.rwcmd",
                scripts = mapOf(
                    "scripts/main.rwcmd" to """
                        state saw_alive_before: bool = false
                        state saw_alive_after_dead: bool = true
                        proc act_on_unit(u: unit) {
                            set state.saw_alive_before = is_alive(u)
                            damage ${'$'}u 10
                            heal ${'$'}u 5
                            remove ${'$'}u
                            tp ${'$'}u @bunker:bunker_pad
                            tag add ${'$'}u tainted
                            owner ${'$'}u p2
                            set state.saw_alive_after_dead = is_alive(u)
                        }
                    """.trimIndent(),
                ),
                worldCatalog = catalog,
            ),
        ).program

        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            val vm = RwcmdVirtualMachine()
            // Capture generational handle for `u1` in `main`
            val u1Obj = checkNotNull(ctx.currentStepState.units["u1"])
            val oldSlotIndex = u1Obj.slotIndex
            val oldHandle = ScriptUnitHandleResolver.capture(ctx, "main", u1Obj)
            assertTrue(ScriptUnitHandleResolver.isAlive(ctx, oldHandle))

            // 1. Cross-subworld transfer: tp u1 -> @bunker:bunker_pad and advance 1 step
            ctx.executePrimitiveTextFromScript("tp u1 @bunker:bunker_pad")
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val rebound = ScriptUnitHandleResolver.resolveAlive(ctx, oldHandle)
            assertNotNull(rebound, "Handle must rebind cleanly after cross-subworld transfer")
            assertEquals("bunker", rebound.first)

            // 2. Capture handle for `u2` in `main`, remove `u2`, and spawn a new unit reusing `u2`'s slotIndex!
            val u2Obj = checkNotNull(ctx.currentStepState.units["u2"])
            val u2SlotIndex = u2Obj.slotIndex
            val staleHandle = ScriptUnitHandleResolver.capture(ctx, "main", u2Obj)
            ctx.executePrimitiveTextFromScript("remove u2")
            val spawnRes = ctx.executePrimitiveTextFromScript("spawn ${scenario.unitDefinitions.keys.first()} 220 120 p1")
            val newcomerId = checkNotNull(spawnRes.unitId)
            val newcomer = checkNotNull(ctx.currentStepState.units[newcomerId])
            assertEquals(u2SlotIndex, newcomer.slotIndex, "New unit should reuse freed UnitSlots cell")
            val newcomerHpBefore = newcomer.health

            // Run script proc with stale handle -> is_alive == false, all 6 mutating primitives No-op!
            vm.beginStepBudget()
            val outcome = vm.executeProc(ctx, compiled, procIndex = 0, args = listOf(ScriptValue.UnitVal(staleHandle)), stepIndex = 1L)
            assertIs<ScriptExecutionOutcome.Completed>(outcome)

            val runtime = checkNotNull(ctx.currentStepState.dynamicRules.currentScriptRuntimeStateOrNull())
            assertEquals(ScriptValue.BoolVal(false), runtime.stateAt(0), "Stale handle must report is_alive == false")
            assertEquals(ScriptValue.BoolVal(false), runtime.stateAt(1))
            assertEquals(6L, runtime.staleHandleNoopCount, "All 6 primitive calls on stale handle must No-op")

            // Verify slot-reusing newcomer is 100% unscathed
            val newcomerAfter = checkNotNull(ctx.currentStepState.units[newcomerId])
            assertTrue(newcomerAfter.alive)
            assertEquals("p1", newcomerAfter.ownerPlayerId)
            assertEquals(newcomerHpBefore, newcomerAfter.health)
            assertFalse(ctx.currentStepState.scriptSidecar.hasTag(newcomerId, "tainted"))
            assertTrue(oldSlotIndex >= 0)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun watchdogAbortsAtomicallyAt16384QuotaAndDivisionByZeroWhilePhysicsContinuesUnimpaired() {
        val root = Path.of(checkNotNull(System.getProperty("p001.inputs.dir")))
        val tank = (ContentLoader.loadUnitVariant(root.resolve("units/weaponless_tank.ini")) as ContentResult.Success).value
        // Spawn 20 units so nested `for` x 3-level proc easily exceeds 16,384 instructions
        val twentyUnits = (1..20).map { i ->
            val pos = if (i == 1) Position(80.0, 280.0) else Position(40.0 + (i % 10) * 28.0, 40.0 + (i / 10) * 40.0)
            UnitSpawn("u$i", "p1", tank.id, pos, 0.0, worldId = "main")
        }
        val scenario = buildScenario(extraUnits = twentyUnits)
        val catalog = ScriptWorldCatalog(
            defaultWorldId = "main",
            objectsByWorldId = scenario.subWorlds.associate { it.worldId to it.map.mapObjects },
        )

        // Case A: Exceed 16,384 step quota after applying a valid preceding primitive (`credits p1 +500`)
        val quotaProgram = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile(
                entryScript = "scripts/heavy.rwcmd",
                scripts = mapOf(
                    "scripts/heavy.rwcmd" to """
                        state ticks_burned: int = 0
                        proc burn_inner() {
                            for a in @e[owner=p1] {
                                set state.ticks_burned += 1
                            }
                        }
                        proc burn_mid() {
                            for b in @e[owner=p1] {
                                burn_inner()
                            }
                        }
                        on start {
                            credits p1 +500
                            for c in @e[owner=p1] {
                                burn_mid()
                            }
                            credits p1 +9999
                        }
                    """.trimIndent(),
                ),
                worldCatalog = catalog,
            ),
        ).program

        val ctxQuota = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            val vm = RwcmdVirtualMachine()
            vm.beginStepBudget(RwcmdVirtualMachine.DEFAULT_STEP_INSTRUCTION_QUOTA)
            val res = vm.executeTrigger(ctxQuota, quotaProgram, triggerIndex = 0, stepIndex = 0L)
            val faulted = assertIs<ScriptExecutionOutcome.Faulted>(res)
            assertEquals("instruction-quota-exceeded", faulted.fault.code)
            assertEquals("scripts/heavy.rwcmd", faulted.fault.pos.file)
            assertTrue(faulted.fault.pos.line in 2..16)
            assertEquals(RwcmdVirtualMachine.DEFAULT_STEP_INSTRUCTION_QUOTA, faulted.instructionsExecuted)

            // Preceding legal primitive kept, post-fault `+9999` never executed
            assertEquals(1500L, ctxQuota.productionLedger?.balances?.get("p1"))
            val rt = checkNotNull(ctxQuota.currentStepState.dynamicRules.currentScriptRuntimeStateOrNull())
            assertEquals(ScriptVmStatus.FAULTED_SUSPENDED, rt.status)

            // Feed received exact fault alert with file:line
            val alerts = ctxQuota.observePlayer(ctxQuota.world, "p1").authoritativeMessages
            assertEquals(1, alerts.size)
            assertTrue("scripts/heavy.rwcmd:" in alerts[0].text)
            assertTrue("instruction-quota-exceeded" in alerts[0].text)

            // Subsequent VM invocations immediately return Suspended (0 instructions)
            vm.beginStepBudget()
            assertIs<ScriptExecutionOutcome.Suspended>(vm.executeTrigger(ctxQuota, quotaProgram, triggerIndex = 0, stepIndex = 1L))

            // Authoritative physics continues advancing cleanly without crashing or stalling!
            ctxQuota.submit(MoveAction("m1", "p1", "u1", Position(260.0, 280.0), ctxQuota.world))
            val beforePos = ctxQuota.observe().units.first { it.unitId == "u1" }.position
            for (s in 0L until 30L) ctxQuota.advance(Step(s, 1.0, "sim-tick"))
            val afterPos = ctxQuota.observe().units.first { it.unitId == "u1" }.position
            assertNotEquals(beforePos, afterPos, "Physics simulation must continue unimpaired after VM fault")
        } finally {
            ctxQuota.close()
        }

        // Case B: Integer division by zero + injection-safe rich text substitution
        val divProgram = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile(
                entryScript = "scripts/divzero.rwcmd",
                scripts = mapOf(
                    "scripts/divzero.rwcmd" to """
                        state denom: int = 0
                        state evil_name: string = "[red]Hacked[b"
                        on start {
                            text screen set safe_slot top_center "[gold]Pilot: {state.evil_name}"
                            let x = 100 / state.denom
                            credits p1 +777
                        }
                    """.trimIndent(),
                ),
                worldCatalog = catalog,
            ),
        ).program

        val ctxDiv = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            val vm = RwcmdVirtualMachine()
            vm.beginStepBudget()
            val res = vm.executeTrigger(ctxDiv, divProgram, triggerIndex = 0, stepIndex = 0L)
            val faulted = assertIs<ScriptExecutionOutcome.Faulted>(res)
            assertEquals("division-by-zero", faulted.fault.code)
            assertEquals("scripts/divzero.rwcmd", faulted.fault.pos.file)
            assertEquals(5, faulted.fault.pos.line)
            assertEquals(1000L, ctxDiv.productionLedger?.balances?.get("p1"), "Post-fault credits must not apply")

            // Verify pre-segmented rich text preserved literal `[red]Hacked[b` in gold without injection!
            val screenEntry = ctxDiv.currentStepState.dynamicRules.screenTextValues().first { it.id == "safe_slot" }
            assertEquals(1, screenEntry.spans.size)
            assertEquals("Pilot: [red]Hacked[b", screenEntry.spans[0].text)
            assertEquals(0xF2B84B, screenEntry.spans[0].colorRgb)
        } finally {
            ctxDiv.close()
        }
    }

    @Test
    fun vmHandlesNullPointRoundingFaultsRichTextNonBodyInterpolationAudienceOptionAndStepForkRollback() {
        val scenario = buildScenario()
        val catalog = ScriptWorldCatalog(
            defaultWorldId = "main",
            objectsByWorldId = scenario.subWorlds.associate { it.worldId to it.map.mapObjects },
        )

        // 1. B-1: `rand.point(@blocked_zone)` returns NullVal -> `round(p.x)` faults cleanly as non-finite-arithmetic (no uncaught JVM exception)
        val nanProg = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile(
                entryScript = "scripts/nan.rwcmd",
                scripts = mapOf(
                    "scripts/nan.rwcmd" to """
                        on start {
                            let p = rand.point(@blocked_zone, passable=land)
                            let rx = round(p.x)
                            credits p1 +999
                        }
                    """.trimIndent(),
                ),
                worldCatalog = catalog,
            ),
        ).program
        val ctxNan = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            val vm = RwcmdVirtualMachine()
            vm.beginStepBudget()
            val out = assertIs<ScriptExecutionOutcome.Faulted>(vm.executeTrigger(ctxNan, nanProg, 0, stepIndex = 0L))
            assertEquals("non-finite-arithmetic", out.fault.code)
            assertEquals(1000L, ctxNan.productionLedger?.balances?.get("p1"))
        } finally {
            ctxNan.close()
        }

        // 2. B-2: Non-body interpolated ID `"slot_{state.w}"` + unquoted `audience=player:$pid` + static rich body
        val richOptProg = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile(
                entryScript = "scripts/richopt.rwcmd",
                scripts = mapOf(
                    "scripts/richopt.rwcmd" to """
                        state w: int = 1
                        state pid: string = "p1"
                        state note: string = "Safe\rLine"
                        on start {
                            text screen set "slot_{state.w}" top_center "[gold]Clear Sector" audience=player:${'$'}state.pid
                            msg all "[cyan]{state.note}" channel=feed
                        }
                    """.trimIndent(),
                ),
                worldCatalog = catalog,
            ),
        ).program
        val ctxOpt = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            val vm = RwcmdVirtualMachine()
            vm.beginStepBudget()
            // Inject real CR (\r) into state.note to verify appendQuoted strips CR before single-line parse
            ctxOpt.currentStepState.ensureMutableDynamicRules()
                .ensureScriptRuntimeState(richOptProg)
                .setStateAt(2, ScriptValue.StrVal("Safe\rLine"))
            assertIs<ScriptExecutionOutcome.Completed>(vm.executeTrigger(ctxOpt, richOptProg, 0, stepIndex = 0L))
            ctxOpt.advance(Step(0L, 1.0, "sim-tick"))
            val p1Obs = ctxOpt.observePlayer(ctxOpt.world, "p1")
            val p2Obs = ctxOpt.observePlayer(ctxOpt.world, "p2")
            val slot = p1Obs.screenTexts.firstOrNull { it.id == "slot_1" }
            assertNotNull(slot, "Interpolated ID 'slot_1' must exist")
            assertEquals("Clear Sector", slot.spans.joinToString("") { it.text }, "Body text must NOT be hijacked by non-body ID interpolation")
            assertEquals(0xF2B84B, slot.spans.single().colorRgb)
            assertTrue(p2Obs.screenTexts.none { it.id == "slot_1" }, "Unquoted audience=player:\$state.pid must isolate p2")
            assertTrue(p1Obs.authoritativeMessages.any { it.text.contains("SafeLine") }, "CR character in interpolated string must not break single-line command")

            // 3. Rollback safety: DynamicMatchRulesState.fork() clones MapLogicRng & ScriptRuntimeState cleanly
            val rules = ctxOpt.currentStepState.ensureMutableDynamicRules()
            val rngOrig = rules.ensureMapLogicRng(20260405)
            val s0Snap = rngOrig.s0
            val s1Snap = rngOrig.s1
            val forked = rules.fork()
            rngOrig.nextLong()
            rules.ensureScriptRuntimeState(richOptProg).setStateAt(0, ScriptValue.IntVal(99L))
            val forkedRng = checkNotNull(forked.currentMapLogicRngOrNull())
            assertEquals(s0Snap, forkedRng.s0)
            assertEquals(s1Snap, forkedRng.s1)
            assertEquals(ScriptValue.IntVal(1L), checkNotNull(forked.currentScriptRuntimeStateOrNull()).stateAt(0))
        } finally {
            ctxOpt.close()
        }
    }
}
