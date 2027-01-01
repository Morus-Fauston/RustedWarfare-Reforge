package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.content.internal.ModActionContentReader
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.replay.*
import java.io.*
import kotlin.test.*

class ModEconomyTest {
    private val fuel = CustomResourceDefinition("fuel", "Fuel", "F", 0xffffff, true, true, false,
        1.0, "", "-", null, 0.0, 100.0, 8.0)
    private val schema = CustomUnitSchema(mapOf("fuel" to fuel, "x" to fuel.copy(name="x")), mapOf("ore" to fuel.copy(name = "ore")),
        mapOf("n" to LogicType.NUMBER, "x" to LogicType.NUMBER, "buddy" to LogicType.UNIT), setOf("base"))
    private var rules = ModRules()
    private fun scene(vararg actions: Pair<String, Map<String, String>>): Scenario {
        val base = CombatTestContent.scenario()
        val stock = base.unitDefinitions.getValue("c_tank")
        val probe = UnitDefinition(stock.id, stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
            stock.imagePath, stock.imageScale, stock.movement, emptySet(), combat = stock.combat,
            durability = stock.durability, mass = stock.mass, customSchema = schema,
            modActions = ModActionContentReader.compile(schema, mapOf(*actions), rules))
        return base.copy(unitDefinitions = mapOf(stock.id to probe))
    }

    private fun run(input: Scenario, body: (SimulationContext) -> Unit) {
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(input)).context
        try { body(ctx) } finally { ctx.close() }
    }

    private fun SimulationContext.data(id: String = "a") =
        assertNotNull(currentStepState.slots.overlay(currentStepState.units.getValue(id)))

    private fun SimulationContext.n() = (data().memory["n"] as? UnitMemory.Number)?.value ?: 0.0
    private fun SimulationContext.tick(index: Int) { advance(Step(index.toLong(), 1.0, "sim-tick")) }

    @Test fun repeatedResourceQueriesReuseFramesUntilTheBalanceChanges() {
        run(scene()) { ctx ->
            fun observe() = ctx.observePlayer(ctx.world, "p1")
            val state = ctx.currentStepState
            val original = observe()
            val hits = ctx.projectorCacheHitsForTest("p1")
            assertSame(original, observe())
            assertEquals(hits + 1, ctx.projectorCacheHitsForTest("p1"))
            state.setGlobal("p1", "ore", 17.0)
            val changed = observe()
            assertNotEquals(original.customResources, changed.customResources)
            val revision = state.balanceRevision
            state.setGlobal("p1", "ore", 17.0)
            assertEquals(revision, state.balanceRevision)
            assertSame(changed, observe())
        }
    }

    private fun twoMods(): Scenario {
        val base = CombatTestContent.scenario()
        val stock = base.unitDefinitions.getValue("c_tank")
        fun tank(id: String, resources: CustomUnitSchema) = UnitDefinition(
            id, stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
            stock.imagePath, stock.imageScale, stock.movement, emptySet(), combat = stock.combat,
            durability = stock.durability, mass = stock.mass, customSchema = resources,
            modActions = ModActionContentReader.compile(resources, emptyMap(), ModRules()),
        )
        val alpha = tank("alpha:tank", schema)
        val beta = tank("beta:tank", CustomUnitSchema(
            mapOf("power" to fuel.copy(name = "power")), mapOf("crystal" to fuel.copy(name = "crystal")),
        ))
        return base.copy(
            unitDefinitions = mapOf(alpha.id to alpha, beta.id to beta),
            units = base.units.map { it.copy(typeId = if (it.unitId == "a") alpha.id else beta.id) },
        )
    }

    @Test fun localAndGlobalResourcesRemainDeterministicThroughScheduledUpdates() {
        fun trace(): List<Map<String, String>> {
            val frames = mutableListOf<Map<String, String>>()
            run(twoMods()) { ctx ->
                repeat(24) { step ->
                    val state = ctx.currentStepState
                    state.setGlobal("p1", "ore", step / 3.0)
                    state.slots.setLocal(ctx.units.getValue("a"), "fuel", step / 2.0)
                    state.setGlobal("p2", "crystal", step / 5.0)
                    state.slots.setLocal(ctx.units.getValue("b"), "power", step / 4.0)
                    ctx.tick(step)
                    ctx.observePlayer(ctx.world, "p1")
                    ctx.observePlayer(ctx.world, "p2")
                    assertEquals(step / 4.0, ctx.currentStepState.balance(ctx.units.getValue("b"), "power"))
                    assertEquals(step / 3.0, ctx.currentStepState.global("p1", "ore"))
                    frames += mapOf("state" to checkpointDigest(ctx))
                }
            }
            return frames
        }
        val expected = trace()
        assertEquals(expected, trace())
        writeTrace("balances", expected)
    }

    @Test fun streamPausesOnTheFirstUnfundedSliceAndCancelsOnlyUnspentWork() {
        val input = scene("action_pay" to mapOf("buildSpeed" to "0.25", "streamingCost" to "fuel=12,ore=8",
            "resourceAmount" to "fuel","resourceAmount_setValue" to "14", "convertResource_from" to "fuel",
            "convertResource_to" to "ore","convertResource_maxAmount" to "5","convertResource_multiplyAmountBy" to "3",
            "addResourcesScaledByAIHandicaps" to "x=1"))
        run(input) { ctx ->
            val order = UnitAction("request","p1","a","pay",ctx.world)
            fun balance(key: String) = ctx.currentStepState.balance(ctx.units.getValue("a"),key)
            assertIs<ActionResult.Accepted>(ctx.submit(order))
            repeat(3) { ctx.tick(it) }
            assertEquals(2.0,balance("fuel"))
            assertEquals(4.0,balance("ore"))
            assertIs<ActionResult.Accepted>(ctx.submit(order.copy(actionId="cancel",cancelQueued=true)))
            assertEquals(2.0,balance("fuel"))
            assertEquals(4.0,balance("ore"))
            ctx.currentStepState.slots.setLocal(ctx.units.getValue("a"),"fuel",12.0)
            ctx.currentStepState.setGlobal("p1","ore",8.0)
            assertIs<ActionResult.Accepted>(ctx.submit(order.copy(actionId="next")))
            repeat(4) { ctx.tick(it+3) }
            assertEquals(9.0,balance("fuel"))
            assertEquals(15.0,balance("ore"))
            assertEquals(9.0,balance("x"))
        }
    }

    @Test fun passiveOwnerBalancesSurviveReplayInitialization() {
        rules = ModRules(neutral=true,balances=BalanceRules(alive=mapOf("ore" to -2.0)))
        val input = scene()
        val owner = com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.PASSIVE_ID
        OfflineSandboxHost(input).use { host ->
            val recorder = ReplayRecorder(host,ReplayIdentity("test","c".repeat(64),"map:test.map"),interval=3,seed=1L)
            host.advance(Step(0L,1.0,"sim-tick"))
            recorder.committed()
            assertEquals(4.0,host.context.currentStepState.global(owner,"ore"))
            val tape = ReplayTape.decode(recorder.snapshot().encode())
            ReplayDriver(tape,input.map,input.unitDefinitions,-1L).use { driver ->
                driver.advance()
                assertEquals(4.0,driver.host.context.currentStepState.global(owner,"ore"))
            }
        }
    }

    @Test fun debtStreamAndExchangePreserveEveryCheckpointAndReplayTick() {
        rules = ModRules(balances=BalanceRules(alive=mapOf("ore" to 2.0)))
        val input = scene("action_start" to mapOf("autoTriggerOnEvent" to "created","alsoQueueAction" to "job"),
            "hiddenAction_job" to mapOf("buildSpeed" to "0.25", "streamingCost" to "fuel=6",
                "convertResource_from" to "fuel","convertResource_to" to "ore","convertResource_multiplyAmountBy" to "3"))
        fun bytes(ctx: SimulationContext): ByteArray {
            val out = ByteArrayOutputStream()
            CheckpointWriter(DataOutputStream(out)).writeWorld(ctx)
            return out.toByteArray()
        }
        OfflineSandboxHost(input).use { host ->
            val recorder = ReplayRecorder(host, ReplayIdentity("test","c".repeat(64),"map:test.map"),interval=3,seed=1L)
            val reference = (0..6).map { i ->
                host.advance(Step(i.toLong(),1.0,"sim-tick"))
                recorder.committed()
                if (i==1) assertEquals(6.5,host.context.data().resources["fuel"])
                bytes(host.context)
            }
            assertEquals(12.0,host.context.currentStepState.global("p1","ore"))
            val restored = CheckpointReader(DataInputStream(reference[1].inputStream())).readWorld(input.map,input.unitDefinitions).context
            try {
                for (i in 2..6) {
                    restored.tick(i)
                    assertContentEquals(reference[i],bytes(restored),"save $i")
                }
                restored.combat.applyPrimitiveDamage(restored.units.getValue("a"),5000.0)
                assertEquals(14.0,restored.currentStepState.global("p1","ore"))
            } finally { restored.close() }
            val tape = ReplayTape.decode(recorder.snapshot().encode())
            ReplayDriver(tape,input.map,input.unitDefinitions,-1L).use { driver ->
                for (i in reference.indices) {
                    driver.advance()
                    assertContentEquals(reference[i],bytes(driver.host.context),"replay $i")
                }
            }
        }
    }

    @Test fun finalSliceAndPriceMustFitTogetherAndNeverFollowACapturedUnit() {
        val input = scene("action_work" to mapOf("price" to "fuel=4","streamingCost" to "fuel=4",
            "addResources" to "x=1"), "action_next" to mapOf("streamingCost" to "ore=5","deleteSelf" to "true"))
        run(input) { ctx ->
            val first = UnitAction("work","p1","a","work",ctx.world)
            ctx.currentStepState.slots.setLocal(ctx.units.getValue("a"),"fuel",7.0)
            assertIs<ActionResult.Accepted>(ctx.submit(first))
            ctx.tick(0)
            assertEquals(7.0,ctx.data().resources["fuel"])
            assertEquals(8.0,ctx.data().resources["x"])
            ctx.currentStepState.slots.setLocal(ctx.units.getValue("a"),"fuel",8.0)
            ctx.tick(1)
            assertEquals(0.0,ctx.data().resources["fuel"])
            assertEquals(9.0,ctx.data().resources["x"])
            assertIs<ActionResult.Accepted>(ctx.submit(first.copy(actionId="next",actionName="next")))
            val state = ctx.currentStepState
            com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.applyOwnerChangeInState(
                state,state,ctx.units.getValue("a"),"p2",input.players,input,true)
            ctx.tick(2)
            assertTrue(ctx.units.getValue("a").alive)
            assertEquals(8.0,ctx.currentStepState.global("p2","ore"))
        }
    }

    @Test fun exactFundingCoversEveryThirdDespiteBinaryRounding() {
        val input = scene("action_work" to mapOf("buildSpeed" to "0.3333333333333333",
            "streamingCost" to "fuel=7","addResources" to "x=1"))
        for (initial in listOf(7.0,6.999)) run(input) { ctx ->
            ctx.currentStepState.slots.setLocal(ctx.units.getValue("a"),"fuel",initial)
            val req = UnitAction("pay","p1","a","work",ctx.world)
            assertIs<ActionResult.Accepted>(ctx.submit(req))
            repeat(4) { ctx.tick(it) }
            if (initial == 7.0) {
                assertEquals(0.0,ctx.data().resources["fuel"])
                assertEquals(9.0,ctx.data().resources["x"])
            } else {
                assertEquals(8.0,ctx.data().resources["x"])
                assertTrue(ctx.data().resources.getValue("fuel") > 2.0)
            }
        }
    }

    @Test fun cancellationReturnsTheUnconsumedPartOfRoundedCreditPayments() {
        val input = scene("action_work" to mapOf("buildSpeed" to "0.25","streamingCost" to "credits=7"))
            .copy(economyContract=EconomyContract(mapOf("p1" to 100L,"p2" to 50L)))
        for (precise in listOf(false,true)) run(input) { ctx ->
            if (!precise) ctx.currentStepState.productionLedger =
                com.rustedwarfare.reforge.core.sim.economy.ProductionLedger.initial(input.economyContract!!.initialBalances,emptyMap())
            val req = UnitAction("pay","p1","a","work",ctx.world)
            assertIs<ActionResult.Accepted>(ctx.submit(req))
            ctx.tick(0)
            assertEquals(98L,ctx.observePlayer(ctx.world,"p1").balance)
            assertIs<ActionResult.Accepted>(ctx.submit(req.copy(actionId="cancel",cancelQueued=true)))
            assertEquals(if (precise) 98.25 else 99.0,ctx.currentStepState.balance(ctx.units.getValue("a"),"credits"))
        }
    }

    @Test fun resourceNamespaceDoesNotAliasCoordinateProperties() {
        val input = scene("action_bump" to mapOf("autoTriggerOnEvent" to "created",
            "setResourcesWithLogic" to "x=self.resource.x+1"))
        run(input) { ctx ->
            ctx.tick(0)
            val state = ctx.currentStepState
            val unit = state.units.getValue("a")
            assertEquals(9.0,ctx.data().resources["x"])
            assertTrue(LogicBoolean.compile("self.resource(type='x',equalTo=9) and self.x==110 and hasResources(x=9)",
                schema).test(state,input,unit))
        }
    }

    @Test fun logicAndFlags() {
        val input = scene("action_init" to mapOf("autoTriggerOnEvent" to "created",
            "addResources" to "setFlag=31, setFlag=0", "alsoTriggerAction" to "change"),
            "action_change" to mapOf("requireConditional" to "self.hasFlag(id=31) and hasFlag(0)",
                "setResourcesWithLogic" to "fuel=select(self.hp>0,int(9.9),0), ore=5, unsetFlag=0",
                "addResourcesWithLogic" to "ore=self.resource.fuel, ammo=2, setFlag=1"))
        run(input) { ctx ->
            assertFails { ctx.advanceWithInjectedFailureForTest(Step(0L, 1.0, "sim-tick")) }
            ctx.tick(0)
            val state = ctx.currentStepState
            val unit = state.units.getValue("a")
            for (expr in listOf("self.hasFlag(31) and hasFlag(1) and not hasFlag(0)",
                "self.resource(type='fuel',equalTo=9) and hasResources(ore=14, fuel=1)",
                "self.ammoIncludingQueued(greaterThan=1) and self.maxEnergy()==0 and self.maxShield()==0",
                "self.isEnergyEmpty() and self.hasTags(includes='base') and not self.hasParent()",
                "numberOfUnitsInEnemyTeam(withTag='base')==1 and numberOfUnitsInAllTeams()==2",
                "numberOfUnitsInNeutralTeam()==0 and hasUnitInTeam(withTag='base')",
                "not self.hasActiveWaypoint(type='move') and self.queueSize()==0",
                "self.transportingCount()==0 and self.numberOfAttachedUnits()==0",
                "self.timeAlive(lessThan=2) and game.nukesEnabled() and not isControlledByAI()",
                "readUnitMemory(name='x', type='number', default=2)==2 and distanceBetween(self,self)==0",
                "substring(str(int(123.45)),1,3)=='23' and rnd(-3,0)<=0 and select(true,true,1/0==0)")) {
                assertTrue(LogicBoolean.compile(expr, schema).test(state,input,unit), expr)
            }
        }
        for (bad in listOf("self.hasFlag(32)", "self.hasFlag(-1)", "self.resource(type='ghost')>0",
            "self.hasResources(fake=2)", "select(true,1,false)", "readUnitMemory('n','bool',2)"))
            assertFailsWith<IllegalArgumentException>(bad) { LogicBoolean.compile(bad, schema) }
    }

    @Test fun queuedAmmunitionCountsForAdmissionAndLeavesOnCancellationOrCompletion() {
        val input = scene("action_reload" to mapOf("buildSpeed" to "0.1","addResources" to "ammo=1",
            "isActive" to "if self.ammoIncludingQueued(lessThan=1)"))
        run(input) { ctx ->
            val cmd = UnitAction("start","p1","a","reload",ctx.world)
            fun check(expected: Int) {
                val state = ctx.currentStepState
                val actual = LogicBoolean.compile("ammoIncludingQueued()==$expected", schema)
                assertTrue(actual.test(state,input,state.units.getValue("a")), "Expected $expected")
            }
            check(0)
            assertIs<ActionResult.Accepted>(ctx.submit(cmd))
            check(1)
            assertIs<ActionResult.Rejected>(ctx.submit(cmd.copy(actionId="duplicate")))
            assertIs<ActionResult.Accepted>(ctx.submit(cmd.copy(actionId="cancel",cancelQueued=true)))
            check(0)
            assertIs<ActionResult.Accepted>(ctx.submit(cmd.copy(actionId="retry")))
            for(i in 0..10) ctx.tick(i)
            check(1)
            assertEquals(1.0,ctx.data().progress.ammo)
        }
    }

    @Test fun filteredTransferRunsOncePerMatchInIdOrder() {
        val scene = scene("action_take" to mapOf("takeResources" to "fuel=2",
            "takeResources_includeUnitsWithinRange" to "120", "takeResources_includeUnitsWithinRange_team" to "own",
            "takeResources_excludeUnitsWithoutTags" to "pick", "takeResources_maxUnits" to "2",
            "takeResources_saveFirstUnitToCustomTarget1" to "true", "takeResources_triggerActionForEach" to "mark"),
            "hiddenAction_mark" to mapOf("setUnitMemory" to "n+=1,buddy=eventSource"))
        val ids = listOf("z","c","d","b","a","e")
        val input = scene.copy(units = ids.mapIndexed { i,id -> UnitSpawn(id,"p1","c_tank",
            Position(if(id=="a") 400.0 else 110.0+i*20,210.0),0.0) },
            combatContract = CombatContract(1234,-1,ids.mapIndexed { i,id -> id to i+1L }.toMap(),7L))
        run(input) { ctx ->
            val state = ctx.currentStepState
            for (id in ids - "b") state.slots.edit(state.units.getValue(id)).tags.add("pick")
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("take","p1","z","take",ctx.world)))
            ctx.tick(0)
            assertEquals("c",ctx.data("z").customTarget1?.id)
            assertEquals("d",(ctx.data("z").memory["buddy"] as UnitMemory.Target).value?.id)
            assertEquals(UnitMemory.Number(2.0),ctx.data("z").memory["n"])
            assertEquals(listOf(12.0,6.0,6.0,8.0,8.0,8.0),ids.map { ctx.data(it).resources["fuel"] })
        }
    }

    @Test fun clocksAndRandomStreamSurviveSaveAndReplay() {
        rules = ModRules(memory = listOf(ModAssignment("x","=",LogicBoolean.compile("memory.x+1",schema,LogicType.NUMBER))),
            rate = 2.0, generation = listOf(ModAssignment("fuel","=",LogicBoolean.compile("2",schema,LogicType.NUMBER)),
                ModAssignment("ore","=",LogicBoolean.compile("1",schema,LogicType.NUMBER))),
            delay = 3.0, active = LogicBoolean.compile("hasFlag(31)",schema))
        val scene = scene("action_start" to mapOf("autoTriggerOnEvent" to "created",
            "addResources" to "setFlag=31", "addResourcesWithLogic" to "fuel=2",
            "resetCustomTimer" to "true", "setUnitMemory" to "n=rnd(1,5)"),
            "action_draw" to mapOf("autoTrigger" to "self.teamId==0","addActionCooldownTime" to "4",
                "takeResources" to "fuel=1","takeResources_includeUnitsWithinRange" to "500",
                "takeResources_includeUnitsWithinRange_team" to "enemy","takeResources_maxUnits" to "1",
                "takeResources_saveFirstUnitToCustomTarget1" to "true","takeResources_triggerActionForEach" to "observe"),
            "hiddenAction_observe" to mapOf("setUnitMemory" to "buddy=eventSource"))
        fun bytes(ctx: SimulationContext): ByteArray {
            val buffer = ByteArrayOutputStream()
            CheckpointWriter(DataOutputStream(buffer)).writeWorld(ctx)
            return buffer.toByteArray()
        }
        OfflineSandboxHost(scene).use { host ->
            val recorder = ReplayRecorder(host, ReplayIdentity("test", "a".repeat(64), "map:test.map"), interval = 5, seed = 1L)
            val reference = (0..12).map {
                host.advance(Step(it.toLong(), 1.0, "sim-tick"))
                recorder.committed()
                bytes(host.context)
            }
            assertEquals(UnitMemory.Number(6.0), host.context.data().memory["x"])
            assertEquals(22.0, host.context.data().resources["fuel"])
            assertEquals(14.0, host.context.data("b").resources["fuel"])
            assertEquals("b",host.context.data().customTarget1?.id)
            assertEquals("b",(host.context.data().memory["buddy"] as UnitMemory.Target).value?.id)
            assertEquals(12.0, host.context.currentStepState.global("p1","ore"))
            val restored = CheckpointReader(DataInputStream(reference[1].inputStream())).readWorld(scene.map, scene.unitDefinitions)
            try {
                assertEquals(Int.MIN_VALUE, restored.context.data().progress.flags)
                for (i in 2..12) {
                    restored.context.tick(i)
                    assertContentEquals(reference[i], bytes(restored.context), "save tick $i")
                }
            } finally { restored.context.close() }
            val tape = ReplayTape.decode(recorder.snapshot().encode())
            ReplayDriver(tape, scene.map, scene.unitDefinitions, -1L).use { driver ->
                for (i in reference.indices) {
                    driver.advance()
                    assertContentEquals(reference[i], bytes(driver.host.context), "replay tick $i")
                }
            }
        }
    }

}
