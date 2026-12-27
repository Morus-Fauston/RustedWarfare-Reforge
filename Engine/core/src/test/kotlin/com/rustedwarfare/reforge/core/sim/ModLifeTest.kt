package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.content.internal.ModActionContentReader
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.economy.BuildingWork
import com.rustedwarfare.reforge.core.sim.economy.UnitRegistration
import java.io.*
import kotlin.test.*

class ModLifeTest {
    private val fuel = CustomResourceDefinition("fuel", "Fuel", "F", 0xffffff, true, true, false,
        1.0, "", "-", null, 0.0, 100.0, 8.0)
    private val schema = CustomUnitSchema(mapOf("fuel" to fuel), mapOf("ore" to fuel.copy(name = "ore")),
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

    @Test fun orderLockDuringTemporaryConversion() {
        run(scene("action_job" to mapOf("onlyOneUnitAtATime" to "true", "buildSpeed" to "0.1",
            "setUnitMemory" to "n=1"))) { ctx ->
            val action = UnitAction("begin","p1","a","job",ctx.world)
            assertIs<ActionResult.Accepted>(ctx.submit(action))
            assertFalse(ctx.submit(action.copy(actionId="again")) is ActionResult.Accepted)
        }
    }

    @Test fun damageGuardsAndZeroHealthTrigger() {
        for (case in listOf(ModRules(immune=true), ModRules(attackers=setOf("other")))) {
            rules = case
            run(scene()) { ctx ->
                val unit = ctx.currentStepState.units.getValue("a")
                assertEquals(0.0,ctx.combat.applyPrimitiveDamage(unit,1000.0,"p2"))
                assertTrue(unit.alive)
            }
        }
        rules = ModRules(immortal=true)
        run(scene("action_watch" to mapOf("autoTrigger" to "self.hp==0","setResourcesWithLogic" to "hp=7"))) { ctx ->
            ctx.combat.applyPrimitiveDamage(ctx.currentStepState.units.getValue("a"),1000.0,"p2")
            assertTrue(ctx.currentStepState.units.getValue("a").alive)
            ctx.tick(0)
            assertEquals(7.0,ctx.currentStepState.units.getValue("a").health)
        }
    }

    @Test fun changedAttackerTagsAffectBothSelectionAndDamage() {
        rules = ModRules(attackers=setOf("armed"))
        val base = scene("action_grant" to mapOf("temporarilyAddTags" to "armed"))
        run(base.copy(units=base.units.map { if (it.unitId=="b") it.copy(position=Position(180.0,210.0)) else it })) { ctx ->
            for (i in 0..8) ctx.tick(i)
            val before = ctx.currentStepState.units.getValue("b").health!!
            assertNull(ctx.currentStepState.primaryTarget(ctx.currentStepState.units.getValue("a")))
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("grant","p1","a","grant",ctx.world)))
            for (i in 9..100) ctx.tick(i)
            assertTrue(ctx.currentStepState.units.getValue("b").health!! < before)
        }
    }

    @Test fun neutralAndCommandRestriction() {
        rules = ModRules(neutral=true,stay=true)
        run(scene("action_join" to mapOf("autoTriggerOnEvent" to "created","switchToTeam" to "0"))) { ctx ->
            ctx.tick(0)
            assertEquals("neutral_passive",ctx.currentStepState.units.getValue("a").ownerPlayerId)
        }
        rules = ModRules(noOrders=true)
        run(scene()) { ctx ->
            assertIs<ActionResult.Rejected>(ctx.submit(MoveAction("move","p1","a",Position(220.0,210.0),ctx.world)))
        }
    }

    @Test fun deathTurretAndChildrenAreRegisteredOnce() {
        rules = ModRules(deathTurret="1",deathSpawns=listOf(ModSpawn("c_tank",2,1.0,false,0.0,0.0,
            0.0,0.0,0.0,0.0,false,false,null,false)))
        run(scene("action_die" to mapOf("deleteSelf" to "true"))) { ctx ->
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("kill","p1","a","die",ctx.world)))
            ctx.tick(0)
            val state = ctx.currentStepState
            assertEquals(4,state.units.size)
            val shot = state.projectiles.single { it.sourceUnitId=="a" }
            assertEquals(110f, shot.ground?.x)
            assertEquals(210f, shot.ground?.y)
            ctx.tick(1)
        }
    }

    @Test fun manualAndOffsetFireAndLockMessages() {
        run(scene("action_aim" to mapOf("fireTurretXAtGround" to "1", "fireTurretXAtGround_count" to "2"),
            "action_fire" to mapOf("autoTriggerOnEvent" to "created","fireTurretXAtGround" to "1",
                "fireTurretXAtGround_withOffset" to "0,20"),
            "action_wait" to mapOf("isLockedAlt" to "false","isLockedAltMessage" to "First",
                "isLockedAlt2" to "true","isLockedAlt2Message" to "Second"))) { ctx ->
            val cmd = UnitAction("aim","p1","a","aim",ctx.world)
            assertIs<ActionResult.Rejected>(ctx.submit(cmd))
            assertIs<ActionResult.Accepted>(ctx.submit(cmd.copy(actionId="go",target=Position(260.0,170.0))))
            ctx.tick(0)
            val shots = ctx.currentStepState.projectiles.filter { it.sourceUnitId=="a" }
            assertEquals(3,shots.size)
            assertEquals(2, shots.count { it.ground?.x==260f && it.ground?.y==170f })
            val view = ctx.observePlayer(ctx.world,"p1").units.single { it.unitId=="a" }
            val locked = view.unitActions!!.actions.single { it.name=="wait" }
            assertFalse(locked.available)
            assertEquals("Second",locked.lockMessage)
        }
    }

    @Test fun teleportEventAndTeamOwnership() {
        run(scene("action_jump" to mapOf("teleportTo" to "nearestUnit(withinRange=800,relation=enemy)",
            "switchToTeam" to "1"), "action_after" to mapOf("autoTriggerOnEvent" to "teleported",
                "setUnitMemory" to "n=10"))) { ctx ->
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("go","p1","a","jump",ctx.world)))
            ctx.tick(0)
            assertEquals(10.0,ctx.n())
            val state = ctx.currentStepState
            assertEquals(state.units.getValue("b").position,state.units.getValue("a").position)
            assertEquals("p2",state.units.getValue("a").ownerPlayerId)
            assertEquals(1,state.slots.playerIndex(state.units.getValue("a").slotIndex))
        }
    }

    @Test fun collisionExemptionKeepsCombatIndexAndAllowsCrossing() {
        rules = ModRules(ghost=true)
        val base = scene()
        run(base.copy(units=base.units.map { if (it.unitId=="b") it.copy(ownerPlayerId="p1",position=Position(165.0,210.0)) else it })) { ctx ->
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("walk","p1","a",Position(280.0,210.0),ctx.world)))
            var closest = 1e6
            for (i in 0..149) {
                ctx.tick(i)
                val state = ctx.currentStepState
                val a = state.units.getValue("a")
                val b = state.units.getValue("b")
                closest = minOf(closest, StrictMath.hypot(a.position.x-b.position.x,a.position.y-b.position.y))
                assertEquals(Position(165.0,210.0), b.position)
                assertTrue(state.spatialIndex.queryAllLayersCenterBox(a.position,2.0).contains(a))
            }
            assertTrue(closest<2.0, "closest=$closest")
        }
    }

    @Test fun temporaryFormRestoresOnCompletionOrCancellationEvenAfterLoad() {
        val base = scene("action_job" to mapOf("whenBuilding_temporarilyConvertTo" to "stage",
            "onlyOneUnitAtATime" to "true", "buildSpeed" to "0.2", "setUnitMemory" to "n=8"))
        val main = base.unitDefinitions.getValue("c_tank")
        val stage = CustomUnitSchema(memory=mapOf("tmp" to LogicType.NUMBER))
        val update = ModAssignment("tmp","=",LogicBoolean.compile("1",stage,LogicType.NUMBER))
        val form = UnitDefinition("stage",main.className,main.radius,main.displayRadius,main.totalFrames,main.imagePath,
            main.imageScale,main.movement,emptySet(),combat=main.combat,mass=main.mass,
            customSchema=stage,modActions=ModActionSet(emptyMap(), ModRules(memory=listOf(update))))
        val input = base.copy(unitDefinitions=base.unitDefinitions+("stage" to form))
        run(input) { ctx ->
            val cmd = UnitAction("start","p1","a","job",ctx.world)
            assertIs<ActionResult.Accepted>(ctx.submit(cmd))
            ctx.tick(0)
            assertEquals("stage",ctx.currentStepState.units.getValue("a").typeId)
            val bytes=ByteArrayOutputStream()
            CheckpointWriter(DataOutputStream(bytes)).writeWorld(ctx)
            val copy = CheckpointReader(DataInputStream(bytes.toByteArray().inputStream())).readWorld(input.map,input.unitDefinitions)
            try {
                assertIs<ActionResult.Accepted>(ctx.submit(cmd.copy(actionId="stop",cancelQueued=true)))
                assertEquals("c_tank",ctx.currentStepState.units.getValue("a").typeId)
                for (i in 1..6) copy.context.tick(i)
                assertEquals("c_tank",copy.context.currentStepState.units.getValue("a").typeId)
                assertEquals(8.0,copy.context.n())
                assertEquals(0.0,ctx.n())
                for (result in listOf(ctx,copy.context)) {
                    val saved=ByteArrayOutputStream()
                    CheckpointWriter(DataOutputStream(saved)).writeWorld(result)
                    val live = CheckpointReader(DataInputStream(saved.toByteArray().inputStream()))
                        .readWorld(input.map,input.unitDefinitions).context
                    try {
                        assertEquals(UnitMemory.Number(1.0),live.data().memory["tmp"])
                        val next=ByteArrayOutputStream()
                        CheckpointWriter(DataOutputStream(next)).writeWorld(live)
                        assertContentEquals(saved.toByteArray(),next.toByteArray())
                    } finally { live.close() }
                }
            } finally { copy.context.close() }
        }
    }

    @Test fun nearestWaypointExpiresAndReferenceAndRandomOrdersResolve() {
        run(scene("action_move" to mapOf("addWaypoint_type" to "move","addWaypoint_target_nearestUnit_team" to "enemy",
            "addWaypoint_target_nearestUnit_tagged" to "base","addWaypoint_target_nearestUnit_maxRange" to "500",
            "addWaypoint_maxTime" to "2"), "action_random" to mapOf("addWaypoint_type" to "move",
                "addWaypoint_position_randomOffsetFromSelf" to "15,10"))) { ctx ->
            val cmd = UnitAction("go","p1","a","move",ctx.world)
            assertIs<ActionResult.Accepted>(ctx.submit(cmd))
            ctx.tick(0)
            assertEquals(Position(510.0,210.0),ctx.currentStepState.units.getValue("a").taskQueue.head?.target)
            ctx.tick(1)
            ctx.tick(2)
            assertNull(ctx.currentStepState.units.getValue("a").taskQueue.head)
            assertIs<ActionResult.Accepted>(ctx.submit(cmd.copy(actionId="rand",actionName="random")))
            ctx.tick(3)
            assertNotEquals(0L,ctx.currentStepState.modBus!!.randomState)
        }
    }

    @Test fun populationExemptionAndRepairBayScanAndOrder() {
        val defs = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units
        val bay = defs.values.first { it.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY }
        for (exempt in listOf(false,true)) {
            rules = ModRules(noCap=exempt, noRepair=exempt)
            val input = scene()
            val spec = input.unitDefinitions.getValue("c_tank")
            val unit = MutableUnit("target","p1",spec.id,spec,Position(140.0,210.0),0.0,health=50.0)
            val station = MutableUnit("bay","p1",bay.id,bay,Position(110.0,210.0),0.0)
            assertEquals(!exempt,UnitRegistration.countsForLimit(unit))
            val work = BuildingWork.initial()
            work.advanceAutomatic(station,input,41.0) { listOf(unit) }
            assertEquals(!exempt,station.taskQueue.head != null)
            run(input) { ctx ->
                val cmd = RepairUnitAction("repair","p1","bay","target",ctx.world)
                assertEquals(exempt,work.requestTarget(cmd,station,input,mapOf("target" to unit)) != null)
            }
        }
    }

    @Test fun filterSearchWithoutChargingAndConditionGatesBothChains() {
        run(scene("action_pick" to mapOf("autoTriggerOnEvent" to "created",
            "takeResources_includeReference" to "nearestUnit(withinRange=500,relation=enemy)",
            "takeResources_searchOnly" to "true", "takeResources_saveFirstUnitToCustomTarget2" to "true",
            "alsoTriggerAction" to "mark", "alsoQueueAction" to "mark", "alsoTriggerOrQueueActionConditional" to "false",
            "addWaypoint_type" to "move","addWaypoint_position_fromReference" to "customTarget2"),
            "hiddenAction_mark" to mapOf("setUnitMemory" to "n=7"))) { ctx ->
            ctx.tick(0)
            assertEquals("b",ctx.data().customTarget2?.id)
            assertEquals(Position(510.0,210.0),ctx.currentStepState.units.getValue("a").taskQueue.head?.target)
            ctx.tick(1)
            assertEquals(8.0,ctx.data().resources["fuel"])
            assertEquals(0.0,ctx.n())
        }
    }
}
