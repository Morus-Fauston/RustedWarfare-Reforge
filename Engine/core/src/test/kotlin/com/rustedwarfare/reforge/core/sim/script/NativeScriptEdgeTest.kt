package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.AttachmentSlotDefinition
import com.rustedwarfare.reforge.core.content.MountPolicy
import com.rustedwarfare.reforge.core.sim.units.UnitAttachments
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointReader
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointWriter
import com.rustedwarfare.reforge.core.sim.checkpoint.readWorld
import com.rustedwarfare.reforge.core.sim.checkpoint.writeWorld
import com.rustedwarfare.reforge.core.sim.combat.OrdnanceAction
import com.rustedwarfare.reforge.core.sim.combat.PendingOrdnance
import com.rustedwarfare.reforge.core.sim.economy.StreamedBuildPrice
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class NativeScriptEdgeTest {
    private val coordModel = CoordinateModel(
        "screen-plane", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("fixed-sim-tick", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")

    private fun coreUnits() = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    private fun combatContractFor(seed: Int, units: List<UnitSpawn>): CombatContract =
        CombatContract(
            worldSeed = seed,
            initialFrameCounter = 0,
            unitObjectIds = units.withIndex().associate { (i, u) -> u.unitId to (i + 1L) },
            nextObjectId = units.size + 1L,
        )

    private fun fixture(temp: Path, script: String, fog: Boolean = false, extra: List<UnitSpawn> = emptyList(), peaceful: Boolean = false,
                        capture: (com.rustedwarfare.reforge.core.content.LoadedMapPackage) -> Unit = {}): SimulationContext {
        val pkg = writeDualWorldMapPackageDir(temp, "scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to script), singleWorldOnly = true)
        capture(pkg)
        val spawns = if (peaceful) extra else listOf(
            UnitSpawn("a", "p1", "c_tank", Position(80.0, 80.0), 0.0),
            UnitSpawn("b", "p1", "c_tank", Position(120.0, 80.0), 0.0),
            UnitSpawn("src", "p1", "c_tank", Position(160.0, 80.0), 0.0),
            UnitSpawn("enemy", "p2", "c_tank", Position(540.0, 520.0), 0.0),
        ) + extra
        val scenario = Scenario.fromMapPackage(
            scenarioId = "edge-fixture",
            automaticVision = if (fog) KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, true) else null,
            mapPackage = pkg,
            unitDefinitions = if (peaceful) coreUnits().filterKeys { it == "dropship" } else coreUnits(),
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2")),
            units = spawns,
            coordinateModel = coordModel,
            timeModel = timeModel,
            movementContract = MovementContract(6.0, 6.0),
            combatContract = if (peaceful) null else combatContractFor(7, spawns),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 1000L)),
        )
        val init = SimulationContext.initialize(scenario)
        return assertIs<InitResult.Accepted>(init, init.toString()).context.also { it.tick(0) }
    }

    private fun SimulationContext.tick(index: Long) {
        advance(Step(index, 1.0, "sim-tick"))
    }

    private fun SimulationContext.command(line: String) {
        val cmd = assertIs<WorldPrimitiveParseResult.Parsed>(WorldPrimitiveParser.parse("/$line", true)).command
        assertEquals(SandboxCommandStatus.APPLIED, worldPrimitives.execute(cmd, stepIndex = currentStepState.stepIndex).status)
    }

    private fun SimulationContext.checkCount(key: String, expected: Long) {
        val slot = checkNotNull(rootScenario!!.compiledScript!!.stateByName(key)).slot
        val value = currentStepState.dynamicRules.currentScriptRuntimeStateOrNull()!!.stateAt(slot)
        assertEquals(ScriptValue.IntVal(expected), value, key)
    }

    @Test
    fun simultaneousHitsIndependentThrottleHealthReentryAndNullKiller(@TempDir dir: Path) {
        val ctx = fixture(dir, """
            state hit: int = 0
            state first: int = 0
            state healed: int = 0
            state downs: int = 0
            state kills: int = 0
            state deaths: int = 0
            state suicide: int = 0
            state ownerEvents: int = 0
            state provoked: int = 0
            on start { tag add @e[owner=p1] elite }
            on unit_damaged tag=elite cooldown=3t (u, attacker) {
                if attacker.id == "src" { set state.hit += 1 }
            }
            on unit_damaged tag=elite once=true (u) { set state.first += 1 }
            on unit_damaged below_hp=60% (u) { set state.downs += 1 }
            on unit_healed above_hp=70% (u, source) {
                if u.hp_pct == 100 && u.hp_ratio == 1 && u.is_ready && u.tech_level >= 1 && u.hp == u.max_hp && u.cargo_count == 0 && u.stockpile == 0 && u.shield == 0 && u.energy == 0 {
                    set state.healed += 1
                }
            }
            on unit_died (victim, killer) {
                if !is_alive(killer) && !victim.is_ready && victim.cargo_count == 0 && victim.world == "" { set state.suicide += 1 }
                if killer.id == "src" { set state.deaths += 1 }
            }
            on unit_kill (killer, victim) {
                if !is_alive(victim) && killer.id == "src" { set state.kills += 1 }
            }
            on unit_owner_changed (u) { set state.ownerEvents += 1 }
            on unit_aggro (u, attacker) { if attacker.id == "src" { set state.provoked += 1 } }
        """.trimIndent())
        try {
            with(ctx) {
                fun hit(id: String, amount: Double) {
                    combat.applyPrimitiveDamage(units.getValue(id), amount, "p1", sourceId = "src")
                }
                repeat(4) { n ->
                    for (id in listOf("a", "b")) {
                        hit(id, units.getValue(id).health!! * 0.6)
                        command("health $id +10000")
                    }
                    tick(n + 1L)
                }
                checkCount("first", 2)
                checkCount("hit", 4)
                checkCount("healed", 8)
                checkCount("downs", 2)
                hit("a", 10000.0)
                command("destroy b")
                command("spawn c_tank 120 220 -3")
                val neutral = units.values.single { it.ownerPlayerId == "neutral_passive" }
                hit(neutral.unitId, 1.0)
                hit(neutral.unitId, 1.0)
                tick(5)
                tick(6)
                checkCount("kills", 1)
                checkCount("deaths", 1)
                checkCount("suicide", 1)
                checkCount("ownerEvents", 1)
                checkCount("provoked", 1)
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun committedFogOnlyAndLossRearms(@TempDir dir: Path) {
        val ctx = fixture(dir, """
            state sightings: int = 0
            state teams: int = 0
            on unit_spotted by=p1 owner=p2 (target, scout) {
                if scout.owner == "p1" && target.id == "enemy" { set state.sightings += 1 }
            }
            on unit_spotted by=team:t1 owner=p2 (u) { set state.teams += 1 }
        """.trimIndent(), fog = true)
        try {
            with(ctx) {
                tick(1)
                checkCount("sightings", 0)
                units.getValue("enemy").position = Position(195.0, 125.0)
                tick(2)
                checkCount("sightings", 0)
                tick(3)
                tick(4)
                checkCount("sightings", 1)
                units.getValue("enemy").position = Position(390.0, 550.0)
                tick(5)
                tick(6)
                units.getValue("enemy").position = Position(195.0, 125.0)
                tick(7)
                tick(8)
                checkCount("sightings", 2)
                checkCount("teams", 2)
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun boardingAndProductionTransitions(@TempDir dir: Path) {
        val ctx = fixture(dir, """
            state loads: int = 0
            state exits: int = 0
            state ready: int = 0
            state tiers: int = 0
            state ammo: int = 0
            state over: int = 0
            on unit_loaded (u, ship) {
                if u.id == "worker" && ship.cargo_count == 1 { set state.loads += 1 }
            }
            on unit_unloaded (u, ship) {
                if u.id == "worker" && ship.id == "air" && ship.cargo_count == 0 { set state.exits += 1 }
            }
            on unit_ready (u) { if u.is_ready { set state.ready += 1 } }
            on unit_upgraded to_tech=2 (u) { if u.tech_level == 2 { set state.tiers += 1 } }
            on unit_stockpile_reach count=2 (u) { if u.stockpile == 2 { set state.ammo += 1 } }
            on unit_stockpile_reach count=3 (u) { set state.over += 1 }
        """.trimIndent(), extra = listOf(
            UnitSpawn("air", "p1", "dropship", Position(205.0, 150.0), 90.0),
            UnitSpawn("worker", "p1", "builder", Position(190.0, 150.0), 90.0),
            UnitSpawn("factory", "p1", "landFactory", Position(160.0, 320.0), 0.0),
            UnitSpawn("silo", "p1", "nukeLauncherC", Position(300.0, 320.0), 90.0),
        ))
        try {
            with(ctx) {
                assertIs<ActionResult.Accepted>(submit(LoadAction("board", "p1", "worker", "air", LoadDirection.INTO, world)))
                val silo = units.getValue("silo")
                silo.constructionProgress = 0.9f
                repeat(2) { check(StreamedBuildPrice.advanceSite(currentStepState, silo, 1f)) }
                silo.ordnance = silo.ordnance.copy(ammo = 1, queue = listOf(PendingOrdnance(OrdnanceAction.BUILD_NUKE, .9999f)))
                val factory = units.getValue("factory")
                val upgrade = factory.definition.upgrades!!.actions.first()
                productionLedger = productionLedger!!.enqueueUpgrade(factory.unitId, upgrade)
                repeat((1.1f / upgrade.rate).toInt()) { matchRules.advanceUpgrade(factory) }
                tick(1)
                tick(2)
                checkCount("loads", 1)
                checkCount("ready", 1)
                checkCount("ammo", 1)
                checkCount("tiers", 1)
                assertIs<ActionResult.Accepted>(submit(UnloadAction("exit", "p1", "air", true, world)))
                for (n in 3L..70L) tick(n)
                checkCount("exits", 1)
                checkCount("over", 0)
                checkCount("loads", 1)
                checkCount("ready", 1)
                checkCount("ammo", 1)
                checkCount("tiers", 1)
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun passiveListenersDoNotAllocateOrPollUnits(@TempDir dir: Path) {
        val ctx = fixture(dir, """
            on unit_damaged (a,b) {}
            on unit_healed (a,b) {}
            on unit_spotted by=p1 (a,b) {}
            on unit_died (a,b) {}
            on unit_kill (a,b) {}
            on unit_ready (a) {}
            on unit_upgraded (a) {}
            on unit_stockpile_reach (a) {}
            on unit_loaded (a,b) {}
            on unit_unloaded (a,b) {}
            on unit_aggro (a,b) {}
            on unit_owner_changed (a) {}
        """.trimIndent())
        try {
            val scenario = checkNotNull(ctx.rootScenario)
            val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
            val tid = Thread.currentThread().id
            fun measured(): Long {
                val start = mx.getThreadAllocatedBytes(tid)
                repeat(20000) { ctx.scriptBus.onPostPhysicsPreMailbox(ctx, scenario, 1L) }
                return mx.getThreadAllocatedBytes(tid) - start
            }
            repeat(5) { measured() }
            assertEquals(0L, measured())
        } finally {
            ctx.close()
        }
    }

    @Test
    fun preciseCrossingsFirstLossAndSilentDeparture(@TempDir dir: Path) {
        val ctx = fixture(dir, """
            state above: int = 0
            state below: int = 0
            state left: int = 0
            on start { stat set @e[owner=p1] max_hp=100 }
            on unit_healed above_hp=55% (u) { set state.above += 1 }
            on unit_damaged below_hp=29% (u) { set state.below += 1 }
            on leave @west_zone once=true (u) { if !is_alive(u) { set state.left += 1 } }
        """.trimIndent())
        try {
            with(ctx) {
                units.getValue("a").health = 54.0
                command("health a +1")
                units.getValue("b").health = 30.0
                command("health b -1")
                tick(1)
                checkCount("above", 1)
                checkCount("below", 1)
                command("health b +1")
                command("health b -1")
                tick(2)
                checkCount("below", 1)
                command("remove a")
                command("remove b")
                tick(3)
                checkCount("left", 2)
                check(currentStepState.dynamicRules.currentScriptBusStateOrNull()!!.edges.lastFire.values.all { it.isEmpty() })
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun sharedHistoryForkAndIndependentInitialNonCombatIds(@TempDir dir: Path) {
        val ctx = fixture(dir, """
            state changed: int = 0
            state died: int = 0
            on unit_owner_changed once=true (u) { set state.changed += 1 }
            on unit_died (u) { set state.died += 1 }
        """.trimIndent(), extra = listOf(
            UnitSpawn("first", "p1", "dropship", Position(115.0, 110.0), 0.0),
            UnitSpawn("second", "p1", "dropship", Position(175.0, 110.0), 0.0),
        ), peaceful = true)
        try {
            with(ctx) {
                command("owner first p2")
                command("owner second p2")
                tick(1)
                checkCount("changed", 2)
                val bus = currentStepState.dynamicRules.currentScriptBusStateOrNull()!!
                val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                val tid = Thread.currentThread().id
                fun forkBytes(): Long {
                    val snapshot = bus.edges
                    val start = mx.getThreadAllocatedBytes(tid)
                    repeat(1000) { check(bus.fork().edges === snapshot) }
                    return mx.getThreadAllocatedBytes(tid) - start
                }
                repeat(12) { forkBytes() }
                val baseline = forkBytes()
                val history = bus.editEdges()
                for (i in 10L..1010L) check(history.admit(0, i, 1))
                check(forkBytes() <= baseline)
                fun edgeForkBytes(): Long {
                    val start = mx.getThreadAllocatedBytes(tid)
                    repeat(20000) { check(history.share() === history) }
                    return mx.getThreadAllocatedBytes(tid) - start
                }
                repeat(5) { edgeForkBytes() }
                assertEquals(0L, edgeForkBytes())
                tick(2)
                check(currentStepState.dynamicRules.currentScriptBusStateOrNull()!!.edges === history)
                command("destroy first")
                check(history.pending.isEmpty())
                tick(3)
                checkCount("died", 1)
                check(history.lastFire.getValue(0).size == 1003)
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun synchronizedAttachmentFiresOnlyAtCompletion(@TempDir dir: Path) {
        val ctx = fixture(dir, """
            state completions: int = 0
            on unit_ready type=c_tank (u) { if u.id == "b" { set state.completions += 1 } }
        """.trimIndent())
        try {
            val parent = ctx.units.getValue("a")
            val child = ctx.units.getValue("b")
            val slot = AttachmentSlotDefinition(1, 30.0, 0.0, 0.0, child.typeId, MountPolicy(incomplete = true))
            parent.constructionProgress = 0.5f
            UnitAttachments.synchronize(parent, child, slot, world = ctx.currentStepState)
            assertEquals(0.5f, child.constructionProgress)
            parent.constructionProgress = 1f
            repeat(2) { UnitAttachments.synchronize(parent, child, slot, world = ctx.currentStepState) }
            ctx.scriptBus.onPostPhysicsPreMailbox(ctx, checkNotNull(ctx.rootScenario), 1)
            ctx.checkCount("completions", 1)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun removalInEnterRetainsOnceAndQueuedDepartureAcrossSave(@TempDir dir: Path) {
        lateinit var map: com.rustedwarfare.reforge.core.content.LoadedMapPackage
        val ctx = fixture(dir, """
            state exits: int = 0
            state allExits: int = 0
            on enter @gate_a tag=erase (u) { remove ${'$'}u }
            on leave @gate_a once=true (u) { set state.exits += 1 }
            on leave @gate_a (u) { set state.allExits += 1 }
        """.trimIndent()) { map = it }
        fun bytes(c: SimulationContext): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            java.io.DataOutputStream(out).use { CheckpointWriter(it).writeWorld(c) }
            return out.toByteArray()
        }
        try {
            ctx.units.getValue("a").position = Position(155.0, 155.0)
            ctx.tick(1)
            ctx.units.getValue("a").position = Position(80.0, 80.0)
            ctx.tick(2)
            ctx.checkCount("exits", 1)
            ctx.command("tag add @e[owner=p1] erase")
            ctx.units.getValue("a").position = Position(155.0, 155.0)
            ctx.units.getValue("b").position = Position(185.0, 185.0)
            ctx.tick(3)
            check("a" !in ctx.units && "b" !in ctx.units)
            val restored = java.io.DataInputStream(bytes(ctx).inputStream()).use { CheckpointReader(it).readWorld(map, coreUnits()).context }
            try {
                for (c in listOf(ctx, restored)) {
                    c.tick(4)
                    c.checkCount("exits", 2)
                    c.checkCount("allExits", 3)
                    val edges = c.currentStepState.dynamicRules.currentScriptBusStateOrNull()!!.edges
                    check(edges.retired.isEmpty() && edges.lastFire.values.all { it.isEmpty() })
                }
                kotlin.test.assertContentEquals(bytes(ctx), bytes(restored))
            } finally {
                restored.close()
            }
        } finally {
            ctx.close()
        }
    }
}
