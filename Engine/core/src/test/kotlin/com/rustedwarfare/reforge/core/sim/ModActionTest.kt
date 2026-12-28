package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.content.internal.ModActionContentReader
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.replay.*
import java.io.*
import com.rustedwarfare.reforge.core.sim.primitives.*
import kotlin.test.*

class ModActionTest {
    private val fuel = CustomResourceDefinition("fuel", "Fuel", "F", 0xffffff, true, true, false,
        1.0, "", "-", null, 0.0, 100.0, 8.0)
    private val schema = CustomUnitSchema(mapOf("fuel" to fuel), mapOf("ore" to fuel.copy(name = "ore")),
        mapOf("n" to LogicType.NUMBER, "x" to LogicType.NUMBER, "buddy" to LogicType.UNIT), setOf("base"))
    private fun scene(vararg actions: Pair<String, Map<String, String>>): Scenario {
        val base = CombatTestContent.scenario()
        val stock = base.unitDefinitions.getValue("c_tank")
        val probe = UnitDefinition(stock.id, stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
            stock.imagePath, stock.imageScale, stock.movement, emptySet(), combat = stock.combat,
            durability = stock.durability, mass = stock.mass, customSchema = schema,
            modActions = ModActionContentReader.compile(schema, mapOf(*actions)))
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

    private fun SimulationContext.command(line: String, step: Long = 0L): WorldPrimitiveReceipt {
        val cmd = assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse(line, false), line).command
        return worldPrimitives.execute(cmd, step).also { assertEquals(SandboxCommandStatus.APPLIED, it.status, "$line $it") }
    }

    @Test fun timedPatchesRecomputeFromSlotsAndPreserveRatioOrAbsoluteHealth() = run(CombatTestContent.scenario()) { ctx ->
        val unit = ctx.units.getValue("a")
        val hp = checkNotNull(unit.definition.maximumHealth)
        unit.health = hp / 2
        ctx.command("stat set a max_hp=200 damage_mul=1.3 attack_range_mul=2 move_speed_mul=0.6 display_name=\"First Captain\"")
        assertEquals(100.0, unit.health)
        val baseline = ctx.data().stats
        assertEquals("First Captain", baseline.displayName)
        repeat(1000) {
            ctx.command("stat set a patch=temp damage_mul=0.7 move_speed_mul=1.3")
            ctx.command("stat clear a patch=temp")
            assertEquals(baseline, ctx.data().stats)
        }
        ctx.command("stat set a patch=temp max_hp=75 keep_hp=true damage_taken_mul=0 duration=1t")
        ctx.command("damage a 80")
        assertEquals(75.0, unit.health)
        ctx.command("trait set @e[limit=2] hold_fire=true")
        ctx.tick(0)
        assertEquals(75.0, ctx.units.getValue("a").health)
        ctx.tick(1)
        assertEquals(baseline, ctx.data().stats)
        assertEquals("First Captain",ctx.observe().units.first { it.unitId == "a" }.customDisplayName)
        assertEquals(200.0, ctx.units.getValue("a").health)
        ctx.command("stat clear a patch=*", 2)
        assertEquals(hp, ctx.units.getValue("a").health)
    }

    @Test fun passiveTraitsGateAutomaticCombatAndApplyOnlyAfterTheDelay() = run(CombatTestContent.scenario()) { ctx ->
        ctx.command("stat set a max_hp=300 max_shield=50 damage_taken_mul=0.5")
        ctx.command("trait set a regen_hp=60/s regen_shield=30/s combat_delay=2t invulnerable=true untargetable=true hold_fire=true")
        ctx.command("damage a 20")
        assertEquals(290.0, ctx.units.getValue("a").health)
        ctx.tick(0)
        assertTrue(ctx.observe().events.none { it.kind == "projectile-fired" })
        ctx.tick(1)
        assertEquals(290.0, ctx.units.getValue("a").health)
        ctx.tick(2)
        assertEquals(291.0, ctx.units.getValue("a").health)
        assertEquals(.5f, ctx.units.getValue("a").shield)
        ctx.command("damage a 100000", 3)
        assertEquals(1.0, ctx.units.getValue("a").health)
        ctx.command("remove a", 3)
        assertTrue(ctx.units["a"]?.alive != true)
    }

    @Test fun automaticTargetImmunityDoesNotForbidExplicitAttack() = run(CombatTestContent.scenario()) { ctx ->
        ctx.command("trait set b untargetable=true hold_fire=true")
        ctx.command("trait set a hold_fire=true")
        assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("manual", "p1", "a", "b", ctx.world)))
        assertEquals("b",ctx.units.getValue("a").attackCommand?.targetUnitId)
    }

    @Test fun holdFireHonorsOnlyTheOrderedTarget() = run(CombatTestContent.scenario()) { ctx ->
        val id = checkNotNull(ctx.command("spawn c_tank 180 210 p2").unitId)
        val shooter = ctx.units.getValue("a")
        ctx.command("trait set a hold_fire=true")
        assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("attack", "p1", "a", "b", ctx.world)))
        ctx.combat.updateWeapon(shooter,1.0)
        assertNull(shooter.primaryCombatTargetId)
        assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("near", "p1", "a", id, ctx.world)))
        ctx.combat.updateWeapon(shooter,1.0)
        assertEquals(id, shooter.primaryCombatTargetId)
    }

    @Test fun spawnSharesNamedPatchAndExpiry() = run(CombatTestContent.scenario()) { ctx ->
        val id = checkNotNull(ctx.command("spawn c_tank 180 210 p1 hp_ratio=0.5 patch=boost max_hp=250 duration=1t display_name=\"Black Wing\"").unitId)
        assertEquals(125.0,ctx.units.getValue(id).health)
        assertEquals("Black Wing",ctx.data(id).stats.displayName)
        ctx.tick(0)
        ctx.tick(1)
        assertNull(ctx.data(id).stats.maxHp)
    }

    @Test fun scriptTagsAreVisibleToNativeCombatAndRemovalDoesNotEraseModTags() = run(CombatTestContent.scenario()) { ctx ->
        ctx.command("tag add a veteran")
        val slots = ctx.currentStepState.slots
        val unit = ctx.units.getValue("a")
        assertTrue(slots.hasTag(unit,"veteran"))
        slots.edit(unit).tags.add("veteran")
        ctx.command("tag remove a veteran")
        assertTrue(slots.hasTag(unit,"veteran"))
        slots.edit(unit).tags.remove("veteran")
        assertFalse(slots.hasTag(unit,"veteran"))
    }

    @Test fun simultaneousBleedingDeathsReleaseSlotsWithoutSkippingSurvivors() = run(CombatTestContent.scenario()) { ctx ->
        ctx.command("trait set a regen_hp=-90000/s")
        ctx.command("trait set b regen_hp=-60/s")
        val hp = checkNotNull(ctx.units.getValue("b").health)
        ctx.tick(0)
        assertEquals(1,ctx.currentStepState.slots.passive.size)
        ctx.tick(1)
        assertEquals(hp - 2,ctx.units.getValue("b").health)
    }

    @Test fun ordinarySlotsDoNotAllocateAtTheNativePassiveStage() = run(CombatTestContent.scenario()) { ctx ->
        val passive = ctx.currentStepState.slots.passive
        assertEquals(0, passive.size)
        val step = Step(0L,1.0,"sim-tick")
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().threadId()
        repeat(20000) { passive.advance(ctx,step) }
        val before = bean.getThreadAllocatedBytes(id)
        repeat(20000) { passive.advance(ctx,step) }
        val bytes = bean.getThreadAllocatedBytes(id) - before
        assertEquals(0L, bytes)
        ctx.command("trait set a regen_hp=-60/s")
        ctx.command("trait set b hold_fire=true")
        assertEquals(2,passive.size)
        val hp = checkNotNull(ctx.units.getValue("a").health)
        ctx.tick(0)
        assertEquals(hp - 1,ctx.units.getValue("a").health)
        ctx.command("trait clear a")
        ctx.command("trait clear b")
        assertEquals(0,ctx.currentStepState.slots.passive.size)
    }

    @Test fun promotionAndConversionKeepInstanceStateAcrossRestoresAndReplay() {
        val conversion = scene("action_convert" to mapOf("autoTriggerOnEvent" to "created", "convertTo" to "next"))
        val stock = conversion.unitDefinitions.getValue("c_tank")
        val target = UnitDefinition("next", stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
            stock.imagePath, stock.imageScale, stock.movement, emptySet(), combat = stock.combat,
            durability = stock.durability, mass = stock.mass, customSchema = schema)
        val upgrade = UpgradeTestContent.scenario().copy(economyContract = EconomyContract(mapOf("p1" to 3000L, "p2" to 0L)))
        checkForm(impacted = "t", scenario = upgrade, expected = "c_turret_t2_gun")
        checkForm("a", conversion.copy(unitDefinitions = conversion.unitDefinitions + ("next" to target)), "next")
    }

    private fun checkForm(impacted: String, scenario: Scenario, expected: String) {
        fun bytes(ctx: SimulationContext): ByteArray {
            val buffer = ByteArrayOutputStream()
            CheckpointWriter(DataOutputStream(buffer)).writeWorld(ctx)
            return buffer.toByteArray()
        }
        OfflineSandboxHost(scenario, deploymentEnabled = true).use { host ->
            val ctx = host.context
            val before = ctx.units.getValue(impacted).objectId
            val recorder = ReplayRecorder(host, ReplayIdentity("test","a".repeat(64),"map:test.map"), interval = 100, seed = 1L)
            val commands = listOf("/stat set $impacted max_hp=2000 max_shield=100 attack_range_mul=2",
                "/trait set $impacted regen_shield=30/s hold_fire=true", "/tag add $impacted veteran", "/uvar set $impacted xp 12")
            for ((i,cmd) in commands.withIndex()) assertEquals(SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(i+1L,ctx.world,host.generation,cmd)).status)
            if (impacted == "t") assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("queue","p1","t","upgrade_gun",ctx.world)))
            var step = 0L
            lateinit var mid: ByteArray
            do {
                host.advance(Step(step++, 1.0, "sim-tick"))
                recorder.committed()
                if (step == 1L) mid = bytes(ctx)
            } while ((step < 5L || ctx.units.getValue(impacted).typeId != expected) && step < 2600)
            val unit = ctx.units.getValue(impacted)
            assertEquals(expected,unit.typeId)
            assertEquals(before,unit.objectId)
            assertEquals(2000.0,unit.health)
            assertTrue(unit.shield > 0f)
            assertTrue(unit.effectiveStats?.traits?.holdFire == true)
            assertTrue(ctx.currentStepState.scriptSidecar.hasTag(impacted,"veteran"))
            assertEquals("12",ctx.data(impacted).variables?.get("xp")?.formatForText())
            val last = bytes(ctx)
            val restored = CheckpointReader(DataInputStream(mid.inputStream())).readWorld(scenario.map, scenario.unitDefinitions)
            try {
                for (n in 1L until step) restored.context.tick(n.toInt())
                assertContentEquals(last,bytes(restored.context))
            } finally { restored.context.close() }
            val tape = ReplayTape.decode(recorder.snapshot().encode())
            ReplayDriver(tape,scenario.map,scenario.unitDefinitions,-1L).use { driver ->
                repeat(step.toInt()) { driver.advance() }
                assertContentEquals(last,bytes(driver.host.context))
            }
        }
    }

    @Test fun savedMarkerRetainsAbsoluteCoordinatesAndDrivesWaypoints() {
        val scenario = scene("action_store" to mapOf("setUnitMemory" to "buddy=createMarker(x=self.x+30,y=self.y,height=4,dir=90)"),
            "action_walk" to mapOf("setUnitMemory" to "n=distanceBetween(self,memory.buddy)+memory.buddy.height",
                "addWaypoint_type" to "move","addWaypoint_target_fromReference" to "memory.buddy.getOffsetAbsolute(10,20)"))
        run(scenario) { ctx ->
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("save","p1","a","store",ctx.world)))
            ctx.tick(0)
            restored(ctx) { other ->
                val old = other.units.getValue("a").position
                assertIs<ActionResult.Accepted>(other.submit(UnitAction("walk","p1","a","walk",other.world)))
                other.tick(1)
                assertEquals(34.0,other.n())
                assertEquals(Position(old.x+40,old.y+20),other.units.getValue("a").headTask?.target)
            }
        }
    }

    @Test fun spawningUsesSharedLimitAndOneShotRewards() {
        val scenario = scene("hiddenAction_first" to mapOf("autoTriggerOnEvent" to "created",
            "autoTriggerOnEventRecursionLimit" to "0",
            "spawnUnits" to "c_tank*2(offsetX=42,offsetHeight=12,maxSpawnLimit=1,addResources=ammo=4),c_tank(maxSpawnLimit=1)"))
        run(scenario) { ctx ->
            ctx.tick(0)
            val births = ctx.units.values.filter { it.unitId.startsWith("mod/") }
            assertEquals(2,births.size)
            for (unit in births) {
                assertEquals(12.0,unit.height)
                assertEquals(4.0,ctx.currentStepState.balance(unit,"ammo"))
            }
        }
    }

    @Test fun extendedStatsKeepTheirEffectiveLimitsAfterRestoration() {
        val input = scene("action_set" to mapOf("setUnitStats" to
            "maxTurnSpeed=1, nanoFactorySpeed=2, nanoRange=142, mass=15, hp=150, selfRegenRate=3, " +
            "maxEnergy=40, energy=19, maxShield=60, shield=10, shieldRegen=2"),
            "action_check" to mapOf("setUnitMemory" to "n=self.maxEnergy+1"))
        run(input) { ctx ->
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("set","p1","a","set",ctx.world)))
            ctx.tick(0)
            restored(ctx) { other ->
                assertIs<ActionResult.Accepted>(other.submit(UnitAction("check","p1","a","check",other.world)))
                other.tick(1)
                val unit = other.units.getValue("a")
                assertEquals(153.0,unit.health)
                assertEquals(19f,unit.energy)
                assertEquals(12f,unit.shield)
                assertEquals(41.0,other.n())
            }
        }
    }

    @Test fun indexedMemoryCompactsInNumericalOrderAndSurvivesRebinding() {
        val fields = schema.memory + mapOf("cargo[]" to LogicType.UNIT,"weights[]" to LogicType.NUMBER,
            "flags[]" to LogicType.BOOLEAN)
        val bank = CustomUnitSchema(memory=fields)
        val base = CombatTestContent.scenario()
        val stock = base.unitDefinitions.getValue("c_tank")
        val controls = ModActionContentReader.compile(bank,mapOf(
            "action_store" to mapOf("setUnitMemory" to "weights[10]=9,weights[2]=7,cargo[3]=self,flags[5]=true",
                "shrinkArrays" to "weights,cargo,flags"),
            "action_read" to mapOf("requireConditional" to "if memory.flags[0] and memory.cargo[0] == self",
                "setUnitMemory" to "n=memory.weights[0]*10+memory.weights[1],x=memory.weights.size")))
        val type = UnitDefinition(stock.id,stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),combat=stock.combat,
            durability=stock.durability,mass=stock.mass,customSchema=bank,modActions=controls)
        run(base.copy(unitDefinitions=mapOf(stock.id to type))) { ctx ->
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("one","p1","a","store",ctx.world)))
            ctx.tick(0)
            restored(ctx) { next ->
                assertIs<ActionResult.Accepted>(next.submit(UnitAction("two","p1","a","read",next.world)))
                next.tick(1)
                assertEquals(79.0,next.n())
                assertEquals(UnitMemory.Number(2.0),next.data().memory["x"])
            }
        }
    }

    @Test fun mapSpawnAndCompletionRespectOwnershipAndDeathHooks() {
        val base = CombatTestContent.scenario()
        val stock = base.unitDefinitions.getValue("c_tank")
        val rules = ModRules(construction=ConstructionRules(die=true,spawn="mapcenter_asneutral"))
        val type = UnitDefinition("seed",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),durability=stock.durability,mass=stock.mass,
            modActions=ModActionSet(emptyMap(),rules))
        run(base.copy(unitDefinitions=base.unitDefinitions + (type.id to type))) { ctx ->
            val seed = ctx.units.values.single { it.typeId == type.id }
            assertEquals("neutral_passive",seed.ownerPlayerId)
            ctx.tick(0)
            assertFalse(ctx.units[seed.unitId]?.alive == true)
        }
    }

    @Test fun randomWaypointsSelectOnlyMatchingUnitsAndDispatchTheCorrectBranch() {
        val spec = mapOf("addWaypoint_type" to "move", "addWaypoint_target_randomUnit_team" to "enemy",
            "addWaypoint_target_randomUnit_tagged" to "base", "addWaypoint_target_randomUnit_maxRange" to "10000",
            "addWaypoint_target_mapMustBeReachable" to "true", "addWaypoint_unitType" to "c_tank",
            "addWaypoint_triggerActionIfMatched" to "yes", "addWaypoint_triggerActionIfFailed" to "no")
        val input = scene("action_go" to spec, "action_miss" to (spec + ("addWaypoint_target_randomUnit_maxRange" to "1")),
            "hiddenAction_yes" to mapOf("setCustomTarget2" to "thisActionTarget","setUnitMemory" to "n=1"),
            "hiddenAction_no" to mapOf("setUnitMemory" to "n=2"))
        run(input) { ctx ->
            for ((index,id) in listOf("go","miss").withIndex()) {
                assertIs<ActionResult.Accepted>(ctx.submit(UnitAction(id,"p1","a",id,ctx.world)))
                ctx.tick(index)
                assertEquals(index+1.0,ctx.n())
                assertEquals("b", ctx.data().customTarget2?.id)
            }
            assertNotEquals(0L,ctx.currentStepState.modBus!!.randomState)
        }
    }

    @Test fun namedCooldownGroupsAndQueueStartAreAppliedOnce() {
        val input = scene(
            "action_order" to mapOf("buildSpeed" to "0.5","whenBuilding_triggerAction" to "ping",
                "whenBuilding_cannotMove" to "true","addActionCooldownFor" to "5","addActionCooldownApplyToActions" to "pulse",
                "resetToDefaultTags" to "true","setCustomTarget1" to "self","alsoTriggerOrQueueActionWithTarget" to "self",
                "alsoTriggerAction" to "mark"),
            "hiddenAction_ping" to mapOf("setUnitMemory" to "n=memory.n+1","temporarilyAddTags" to "busy"),
            "hiddenAction_mark" to mapOf("setCustomTarget2" to "customTarget1"),
            "action_a" to mapOf("id" to "pulse","addResources" to "ammo=1"),
            "action_b" to mapOf("id" to "pulse","addResources" to "ammo=2"))
        run(input) { ctx ->
            fun request(id: String) = ctx.submit(UnitAction(id,"p1","a",id,ctx.world))
            assertIs<ActionResult.Accepted>(request("order"))
            ctx.tick(0)
            assertEquals(1.0,ctx.n())
            assertTrue("busy" in ctx.data().tags)
            restored(ctx) { other ->
                other.tick(1)
                assertEquals(1.0,other.n())
                assertFalse("busy" in other.data().tags)
                assertNotNull(other.data().customTarget2)
                assertEquals(other.data().customTarget1, other.data().customTarget2)
            }
            ctx.tick(1)
            for (id in listOf("a","b")) assertIs<ActionResult.Rejected>(request(id))
            for (i in 2..6) ctx.tick(i)
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("second","p1","a","a",ctx.world)))
        }
    }

    @Test fun controlActionsRevokeThePreviousOwner() {
        val seats = com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
        for ((flag,owner) in listOf("switchToAggressiveTeam" to seats.HOSTILE_ID,"switchToNeutralTeam" to seats.PASSIVE_ID))
            run(scene("action_switch" to mapOf(flag to "true"))) { ctx ->
                val req = UnitAction("switch","p1","a","switch",ctx.world)
                assertIs<ActionResult.Accepted>(ctx.submit(req))
                ctx.tick(0)
                assertEquals(owner,ctx.units.getValue("a").ownerPlayerId)
                assertIs<ActionResult.Rejected>(ctx.submit(req.copy(actionId="again")))
            }
    }

    @Test fun prioritySpinChangesHeadingBeforeRegularQueueTail() {
        val input = scene(
            "action_wait" to mapOf("buildSpeed" to "0.1","addResources" to "ammo=1"),
            "action_tail" to mapOf("addResources" to "ammo=2"),
            "action_spin" to mapOf("setBodyRotation" to "self.dir-30","highPriorityQueue" to "true","setHeight" to "4"))
        run(input) { ctx ->
            val unit = ctx.units.getValue("a")
            for (id in listOf("wait","tail","spin")) assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction(id,"p1","a",id,ctx.world)))
            assertEquals(listOf("wait","spin","tail"),
                ctx.observePlayer(ctx.world,"p1").units.first { it.unitId=="a" }.unitActions!!.actions
                    .sortedBy { it.queueIndex }.map { it.name })
            val state = ctx.currentStepState
            val actor = ModActor()
            val dir = unit.heading
            ModActionExecutor(state,input,checkNotNull(state.modBus),ctx)
                .execute(unit,actor,unit.definition.modActions!!.actions.getValue("spin"))
            assertEquals((dir+330.0)%360.0,unit.heading)
            assertEquals(4.0,unit.height)
        }
    }

    @Test fun staggerAndRecheckOnExpiry() {
        for (rate in listOf(1, 4, 8)) run(scene("action_go" to mapOf(
            "autoTrigger" to "if self.hp > 0", "autoTriggerCheckRate" to if (rate == 1) "everyFrame" else "every${rate}Frames",
            "addActionCooldownTime" to "3", "setUnitMemory" to "n=memory.n+1"))) { ctx ->
            var first = -1
            for (i in 0..20) {
                ctx.tick(i)
                if (first < 0 && ctx.n() > 0) first = i
                assertEquals(if (first < 0) 0.0 else 1.0 + (i - first) / 3, ctx.n())
            }
            assertTrue(first in 0 until rate)
        }
    }

    @Test fun boundedRecursiveActionsAndTypedMessageWaves() {
        run(scene("action_start" to mapOf("autoTriggerOnEvent" to "created", "alsoTriggerAction" to "start",
            "setUnitMemory" to "n=memory.n+1"))) { ctx ->
            ctx.tick(0)
            assertEquals(10.0, ctx.n())
        }
        val send = mapOf("sendMessageTo" to "self", "sendMessageWithTags" to "ping",
            "sendMessageWithData" to "x=memory.x+1")
        run(scene("action_start" to send + ("autoTriggerOnEvent" to "completeAndActive"),
            "hiddenAction_recv" to send + mapOf("autoTriggerOnEvent" to "newMessage(withTag='ping')",
                "setUnitMemory" to "n=memory.x,buddy=eventSource"))) { ctx ->
            ctx.tick(0)
            assertTrue(ctx.n() in 1.0..100.0)
            assertEquals("a", (ctx.data().memory["buddy"] as UnitMemory.Target).value?.id)
        }
    }

    @Test fun paymentOverridesAndQueuedActions() {
        run(scene("hiddenAction_paid" to mapOf("autoTriggerOnEvent" to "created", "price" to "fuel=6,ore=2",
            "temporarilyAddTags" to "hot", "addGlobalTeamTags" to "rich", "setUnitStats" to "maxHp=80, moveSpeed=2",
            "alsoQueueAction" to "finish"),
            "action_finish" to mapOf("requireConditional" to "if self.tags(includes='hot') and self.globalTeamTags(includes='rich')", "addResources" to "ore=1",
                "temporarilyRemoveTags" to "hot", "resetUnitStats" to "true"),
            "action_notice" to mapOf("autoTriggerOnEvent" to "queueItemAdded, queuedUpdate", "setUnitMemory" to "n=memory.n+1"))) { ctx ->
            ctx.tick(0)
            assertEquals(80.0, ctx.data().stats.maxHp)
            assertEquals(2.0, ctx.data().resources["fuel"])
            assertEquals(6.0, ctx.currentStepState.global("p1", "ore"))
            ctx.tick(1)
            assertEquals(7.0, ctx.currentStepState.global("p1", "ore"))
            assertNull(ctx.data().stats.maxHp)
            assertFalse("hot" in ctx.data().tags)
            assertEquals(2.0, ctx.n())
        }
    }

    @Test fun temporaryDisarmAndCancelRestoresInstanceRange() {
        val input = scene("action_start" to mapOf("autoTriggerOnEvent" to "created","setUnitStats" to "maxAttackRange=280"),
            "action_later" to mapOf("buildSpeed" to "0.01","whenBuilding_temporarilyConvertTo" to "quiet"))
        val tank = input.unitDefinitions.getValue("c_tank")
        val quiet = UnitDefinition("quiet",tank.className,tank.radius,tank.displayRadius,tank.totalFrames,
            tank.imagePath,tank.imageScale,tank.movement,emptySet(),durability=DurabilityProfile(210.0,null),mass=tank.mass,customSchema=schema)
        run(input.copy(unitDefinitions = input.unitDefinitions + ("quiet" to quiet))) { ctx ->
            ctx.tick(0)
            val cmd = UnitAction("add", "p1", "a", "later", ctx.world)
            assertIs<ActionResult.Accepted>(ctx.submit(cmd))
            assertEquals("quiet",ctx.units.getValue("a").typeId)
            assertIs<ActionResult.Accepted>(ctx.submit(cmd.copy(actionId = "cancel", cancelQueued = true)))
            assertEquals(280.0,com.rustedwarfare.reforge.core.sim.combat.UnitCombat.range(ctx.units.getValue("a")))
        }
    }

    @Test fun manualQueueCanBeCancelledAndDoesNotFireAfterCancellation() {
        run(scene("action_later" to mapOf("buildSpeed" to "0.1", "deleteSelf" to "true"),
            "action_notice" to mapOf("autoTriggerOnEvent" to "queueItemCancelled", "setUnitMemory" to "n=5"))) { ctx ->
            val cmd = UnitAction("add", "p1", "a", "later", ctx.world)
            assertIs<ActionResult.Accepted>(ctx.submit(cmd))
            assertIs<ActionResult.Accepted>(ctx.submit(cmd.copy(actionId = "cancel", cancelQueued = true)))
            for (i in 0..12) ctx.tick(i)
            assertEquals(5.0, ctx.n())
        }
    }

    @Test fun freshReplayAndRestoredWorldMatchEveryTickWithOutstandingOrders() {
        val scene = scene("action_start" to mapOf("autoTriggerOnEvent" to "created", "alsoQueueAction" to "job",
            "addGlobalTeamTags" to "ready", "spawnUnits" to "c_tank(spawnChance=0)"),
            "hiddenAction_job" to mapOf("buildSpeed" to "0.2", "setUnitMemory" to "x=memory.x+3",
                "whenBuilding_cannotMove" to "true","whenBuilding_triggerAction" to "prepare",
                "addActionCooldownFor" to "20","addActionCooldownApplyToActions" to "pulse",
                "resetToDefaultTags" to "true","offsetSelfAbsolute" to "3,4","alsoTriggerAction" to "move"),
            "action_ping" to mapOf("id" to "pulse","addResources" to "ammo=1"),
            "hiddenAction_prepare" to mapOf("temporarilyAddTags" to "preparing"),
            "hiddenAction_move" to mapOf("addWaypoint_type" to "move","addWaypoint_unitType" to "c_tank",
                "addWaypoint_target_randomUnit_team" to "enemy","addWaypoint_target_randomUnit_tagged" to "base",
                "addWaypoint_target_randomUnit_maxRange" to "10000","addWaypoint_target_mapMustBeReachable" to "true",
                "addWaypoint_triggerActionIfMatched" to "mark","addWaypoint_triggerActionIfFailed" to "miss"),
            "hiddenAction_mark" to mapOf("setCustomTarget2" to "thisActionTarget"),
            "hiddenAction_miss" to mapOf("setUnitMemory" to "x=-1"),
            "action_periodic" to mapOf("autoTrigger" to "true", "addActionCooldownTime" to "4",
                "setUnitMemory" to "n=memory.n+1"))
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
            assertEquals(UnitMemory.Number(3.0), host.context.data().memory["x"])
            assertEquals("b",host.context.data().customTarget2?.id)
            assertFalse("preparing" in host.context.data().tags)
            val state = host.context.currentStepState
            val actor = state.modBus!!.actors.getValue(state.units.getValue("a").worldId to "a")
            assertTrue("ping" in actor.cooldown)
            val restored = CheckpointReader(DataInputStream(reference[1].inputStream())).readWorld(scene.map, scene.unitDefinitions)
            try {
                assertTrue("ready" in restored.context.currentStepState.modBus!!.teamTags.getValue("p1"))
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

    @Test fun fatalProjectileBindsBothSourcesAndReleasesDeadSlot() {
        val base = scene("action_damage" to mapOf("autoTriggerOnEvent" to "tookDamage",
            "requireConditional" to "if eventSource != null", "addResources" to "ore=1"),
            "action_destroy" to mapOf("autoTriggerOnEvent" to "destroyed", "addResources" to "ore=3"),
            "action_kill" to mapOf("autoTriggerOnEvent" to "killedAnyUnit", "requireConditional" to "if eventSource.hp == 0",
                "setUnitMemory" to "n=eventSource.maxHp"))
        run(base.copy(units = base.units.map { if (it.unitId == "b") it.copy(position = Position(180.0, 210.0)) else it })) { ctx ->
            val before = ctx.currentStepState.units.getValue("b")
            val max = checkNotNull(before.health)
            before.health = 1.0
            for (step in 0..99) {
                ctx.tick(step)
                if (ctx.n() > 0) break
            }
            assertEquals(max, ctx.n())
            assertEquals(12.0, ctx.currentStepState.global("p2", "ore"))
            assertNull(ctx.currentStepState.slots.overlay(ctx.currentStepState.units.getValue("b")))
        }
    }

    @Test fun spawnBurstsAndInjectedPointOrders() {
        val scene = scene("action_go" to mapOf("autoTriggerOnEvent" to "created", "autoTriggerOnEventRecursionLimit" to "0",
            "spawnUnits" to "c_tank*2(offsetX=60,offsetRandomY=10,alwayStartDirAtZero=true,offsetDir=45)",
            "produceUnits" to "c_tank(offsetX=-70)", "addWaypoint_type" to "move", "addWaypoint_position_offsetFromSelf" to "0,80"))
        run(scene) { ctx ->
            ctx.tick(0)
            val units = ctx.currentStepState.units
            assertEquals(8, units.size)
            assertEquals(4, units.values.count { it.heading == 45.0 })
            assertEquals(Position(110.0, 290.0), units.getValue("a").taskQueue.head?.target)
            for (step in 1..40) ctx.tick(step)
            assertTrue(ctx.currentStepState.units.getValue("a").position.y > 210.0)
            assertEquals(8, ctx.currentStepState.units.size)
        }
    }

    @Test fun teleportCrossUnitMessageAndDeleteSelf() {
        run(scene("action_blink" to mapOf("autoTriggerOnEvent" to "teleported",
            "sendMessageTo" to "nearestUnit(withinRange=800,relation=enemy)", "sendMessageWithData" to "x=3"),
            "action_receiver" to mapOf("autoTriggerOnEvent" to "newMessage", "requireConditional" to "if memory.x == 3",
                "deleteSelf" to "true"), "action_end" to mapOf("autoTriggerOnEvent" to "destroyed", "addResources" to "ore=4"))) { ctx ->
            val state = ctx.currentStepState
            com.rustedwarfare.reforge.core.sim.economy.CustomUnitActions.BlinkEffect.executeTeleport(
                state, state.units.getValue("a"), Position(300.0, 210.0))
            ctx.tick(0)
            assertFalse(ctx.currentStepState.units.getValue("b").alive)
            assertEquals(12.0, ctx.currentStepState.global("p2", "ore"))
        }
    }

    @Test fun noBusOnUnmodifiedUnits() = run(CombatTestContent.scenario()) { ctx ->
        for (i in 0..10) {
            ctx.tick(i)
            assertNull(ctx.currentStepState.modBus)
        }
    }

    @Test fun failedCandidateDoesNotConsumeBirthMessageOrAdvanceRandomStream() {
        run(scene("action_start" to mapOf("autoTriggerOnEvent" to "created", "spawnUnits" to "c_tank(spawnChance=0)",
            "addGlobalTeamTags" to "bought", "price" to "fuel=7", "setUnitMemory" to "n=memory.n+1"))) { ctx ->
            assertFails { ctx.advanceWithInjectedFailureForTest(Step(0L, 1.0, "sim-tick")) }
            assertEquals(0L, ctx.currentStepState.modBus!!.randomState)
            assertTrue(ctx.currentStepState.modBus!!.teamTags.isEmpty())
            assertEquals(8.0, ctx.data().resources["fuel"])
            ctx.tick(0)
            assertEquals(1.0, ctx.n())
            assertEquals(1.0, ctx.data().resources["fuel"])
        }
    }

    @Test fun touchIsAnEdgeAndLinksKeepTheirOwnRecursionLimit() {
        val base = scene("action_watch" to mapOf("autoTriggerOnEvent" to "created", "addWaypoint_type" to "attack",
            "addWaypoint_target_fromReference" to "nearestUnit(withinRange=200,relation=enemy)"),
            "action_touch" to mapOf("autoTriggerOnEvent" to "touchTargetSuccess", "setUnitMemory" to "n=memory.n+1"))
        val d = base.unitDefinitions.getValue("c_tank").radius * 2
        run(base.copy(units = base.units.map { if (it.unitId == "b") it.copy(position = Position(110.0 + d, 210.0)) else it })) { ctx ->
            for (i in 0..4) ctx.tick(i)
            assertEquals(1.0, ctx.n())
        }
    }

    @Test fun builtInPackDoesNotAllocateActionTables() {
        val loaded = ContentLoader.loadBuiltInCorePack()
        val definitions = assertIs<ContentResult.Success<LoadedContentPack>>(loaded,(loaded as? ContentResult.Failure)?.toString()).value.units
        assertEquals(115, definitions.size)
        for (def in definitions.values) assertNull(def.modActions, def.id)
    }

    @Test fun conversionKeepsMemoryAndSelectedModifiers() {
        val base = scene("action_convert" to mapOf("autoTriggerOnEvent" to "created", "convertTo" to "next",
            "setUnitMemory" to "n=3", "temporarilyAddTags" to "boost", "convertTo_keepCurrentTags" to "false",
            "setUnitStats" to "maxhp=90, shootDamageMultiplier=3", "convertTo_keepCurrentFields" to "maxhp"))
        val stock = base.unitDefinitions.getValue("c_tank")
        val target = UnitDefinition("next", stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
            stock.imagePath, stock.imageScale, stock.movement, emptySet(), combat = stock.combat,
            durability = stock.durability, mass = stock.mass, customSchema = schema)
        run(base.copy(unitDefinitions = base.unitDefinitions + ("next" to target))) { ctx ->
            ctx.tick(0)
            assertEquals("next", ctx.currentStepState.units.getValue("a").typeId)
            assertEquals(3.0, ctx.n())
            assertTrue(ctx.data().tags.isEmpty())
            assertEquals(1.0, ctx.data().stats.damage)
            assertEquals(90.0, ctx.data().stats.maxHp)
        }
    }

    @Test fun repeatLimitsAreLocalToEachActivation() {
        run(scene("action_first" to mapOf("autoTriggerOnEvent" to "created", "alsoTriggerAction" to "count",
            "alsoQueueAction" to "count", "alsoTriggerActionRepeat" to "10001"), "action_count" to mapOf("setUnitMemory" to "n+=1"))) { ctx ->
            ctx.tick(0)
            assertEquals(UnitMemory.Number(10000.0), ctx.data("b").memory["n"])
            assertEquals(10000.0, ctx.n())
            ctx.tick(1)
            assertEquals(UnitMemory.Number(10001.0), ctx.data("b").memory["n"])
        }
    }

    @Test fun dynamicLifeAndShieldCanExceedTheOriginalDefinition() {
        run(scene("action_first" to mapOf("autoTriggerOnEvent" to "created",
            "setUnitStats" to "maxhp=500,hp=500,maxshield=400,shield=400"))) { ctx ->
            for (i in 0..2) {
                ctx.tick(i)
                assertEquals(500.0, ctx.currentStepState.units.getValue("a").health)
                assertEquals(400f, ctx.currentStepState.units.getValue("a").shield)
            }
            restored(ctx) { assertEquals(500.0, it.currentStepState.units.getValue("a").health) }
            val unit = ctx.currentStepState.units.getValue("a")
            unit.health = 501.0
            assertFailsWith<IllegalArgumentException> { ctx.currentStepState.validate(checkNotNull(ctx.rootScenario)) }
            assertEquals(501.0, unit.health)
        }
    }

    private fun restored(ctx: SimulationContext, block: (SimulationContext) -> Unit) {
        val bytes = ByteArrayOutputStream()
        CheckpointWriter(DataOutputStream(bytes)).writeWorld(ctx)
        val input = checkNotNull(ctx.rootScenario)
        val copy = CheckpointReader(DataInputStream(bytes.toByteArray().inputStream())).readWorld(input.map, input.unitDefinitions)
        try { block(copy.context) } finally { copy.context.close() }
    }

    @Test fun convertedListenersAndIntermediateSchemasAreIsolated() {
        val base = scene("action_first" to mapOf("autoTriggerOnEvent" to "created", "convertTo" to "mid"),
            "action_stale" to mapOf("autoTriggerOnEvent" to "created", "setUnitMemory" to "n=1"))
        val stock = base.unitDefinitions.getValue("c_tank")
        val schemaMid = CustomUnitSchema(memory = mapOf("mid" to LogicType.NUMBER))
        fun form(id: String, schema: CustomUnitSchema, effects: ModActionSet?) =
            UnitDefinition(id, stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
                stock.imagePath, stock.imageScale, stock.movement, emptySet(), combat = stock.combat, customSchema = schema,
                modActions = effects)
        val mid = form("mid", schemaMid, ModActionContentReader.compile(schemaMid, mapOf("action_next" to
            mapOf("autoTrigger" to "true", "setUnitMemory" to "mid=7", "convertTo" to "end"))))
        val end = form("end", CustomUnitSchema(), null)
        val wrong = form("end", CustomUnitSchema(memory = mapOf("mid" to LogicType.BOOLEAN)), null)
        assertIs<InitResult.Rejected>(SimulationContext.initialize(base.copy(
            unitDefinitions = base.unitDefinitions + mapOf("mid" to mid, "end" to wrong))))
        run(base.copy(unitDefinitions = base.unitDefinitions + mapOf("mid" to mid, "end" to end))) { ctx ->
            ctx.tick(0)
            ctx.tick(1)
            assertEquals("end", ctx.currentStepState.units.getValue("a").typeId)
            restored(ctx) { assertEquals(UnitMemory.Number(7.0), it.data().memory["mid"]) }
        }
    }

    @Test fun neutralBalanceSurvivesSave() {
        val base = scene("action_begin" to mapOf("autoTriggerOnEvent" to "created", "addResources" to "ore=1",
            "spawnUnits" to "c_tank(neutralTeam=true,offsetX=40)", "autoTriggerOnEventRecursionLimit" to "1"))
        run(base) { ctx ->
            ctx.tick(0)
            restored(ctx) { assertEquals(2.0, it.currentStepState.global("neutral_passive", "ore")) }
        }
    }

    @Test fun removingAuthoredTagAffectsBothDirectAndGroupQueries() {
        run(scene("action_start" to mapOf("autoTriggerOnEvent" to "created", "temporarilyRemoveTags" to "base",
            "alsoTriggerAction" to "test"), "action_test" to mapOf(
            "requireConditional" to "if not self.tags(includes='base') and numberOfUnitsInTeam(withTag='base') == 0",
            "setUnitMemory" to "n=1", "temporarilyAddTags" to "base", "alsoTriggerAction" to "again"),
            "action_again" to mapOf("requireConditional" to "if numberOfUnitsInTeam(withTag='base') == 1",
                "setUnitMemory" to "n+=1"))) { ctx ->
            ctx.tick(0)
            assertEquals(2.0, ctx.n())
        }
    }

    @Test fun restoredShieldAndRegenerationUseTheEffectiveLimitUntilReset() {
        val base = scene("action_lower" to mapOf("autoTriggerOnEvent" to "created", "setUnitStats" to
            "maxHp=25.1,hp=25,maxShield=400,shield=399", "alsoQueueAction" to "reset"),
            "action_reset" to mapOf("buildSpeed" to "0.25", "resetUnitStats" to "true"))
        val stock = base.unitDefinitions.getValue("c_tank")
        val body = UnitDefinition(stock.id, stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
            stock.imagePath, stock.imageScale, stock.movement, emptySet(), combat = stock.combat,
            shield = ShieldProfile(100f, 1f), selfRegenRate = 1f, customSchema = schema, modActions = stock.modActions)
        run(base.copy(unitDefinitions = mapOf(body.id to body))) { ctx ->
            for (i in 0..3) {
                ctx.tick(i)
                val unit = ctx.currentStepState.units.getValue("a")
                assertEquals(if (i == 0) 25.0 else 25.1, unit.health)
                assertEquals(if (i == 0) 399f else 400f, unit.shield)
            }
            ctx.tick(4)
            assertEquals(100f, ctx.currentStepState.units.getValue("a").shield)
            assertNull(ctx.data().stats.maxHp)
            ctx.tick(5)
            assertEquals((25.1f + 1f).toDouble(), ctx.currentStepState.units.getValue("a").health)
        }
    }

    @Test fun heightMustFitTheRenderingAndCombatCoordinates() {
        val input = scene("action_warp" to mapOf("setHeight" to "1e100"))
        run(input) { ctx ->
            val unit = ctx.units.getValue("a")
            val state = ctx.currentStepState
            val prior = unit.height
            ModActionExecutor(state,input,checkNotNull(state.modBus),ctx)
                .execute(unit,ModActor(),unit.definition.modActions!!.actions.getValue("warp"))
            assertEquals(prior,unit.height)
            assertTrue(state.pendingEvents.any { it.kind=="movement-blocked" })
        }
    }


    @Test fun heightActionDoesNotLandOnAnOccupiedSurface() {
        val input = scene("action_land" to mapOf("setHeight" to "0"))
        run(input) { ctx ->
            val unit = ctx.units.getValue("a")
            val state = ctx.currentStepState
            val stock = unit.definition
            val flight = FlightProfile(12.0,0.0,1.0,12.0)
            unit.definition = UnitDefinition(stock.id,stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
                stock.imagePath,stock.imageScale,stock.movement.copy(type = MovementType.AIR,flight = flight),
                emptySet(),modActions = stock.modActions,customSchema = schema)
            val origin = unit.position
            unit.height = 12.0
            unit.position = ctx.units.getValue("b").position
            state.spatialIndex.relocate(unit)
            val fx = ModActionExecutor(state,input,checkNotNull(state.modBus),ctx)
            val action = checkNotNull(stock.modActions).actions.getValue("land")
            fx.execute(unit,ModActor(),action)
            assertEquals(12.0,unit.height)
            assertTrue(state.pendingEvents.any { it.kind=="movement-blocked" })
            unit.position = origin
            state.spatialIndex.relocate(unit)
            fx.execute(unit,ModActor(),action)
            assertEquals(0.0,unit.height)
        }
    }
}
