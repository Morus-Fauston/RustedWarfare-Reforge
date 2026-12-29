package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.io.*
import com.rustedwarfare.reforge.core.knowledge.*
import java.nio.file.*
import kotlin.test.*

class ModBuildTest {
    private val resource = CustomResourceDefinition("fuel", "Fuel", "F", 0xffffff, true, true, false,
        1.0, "", "-", null, 0.0, 100.0, 8.0)
    private val schema = CustomUnitSchema(mapOf("fuel" to resource), mapOf("ore" to resource.copy(name = "ore")),
        tags = setOf("power"))
    private var reward = false
    private var debt = false
    private var price: Map<String,Double>? = null
    private fun option(id: String) = BuildOption(id, 1.0, 1, false, price ?: mapOf("credits" to 30.0, "ore" to 2.0, "fuel" to 3.0),
        LogicBoolean.compile("if self.hp > 10", schema), LogicBoolean.compile("if self.hp < 30", schema), "Low HP",
        reward=if (reward) mapOf("ore" to 4.0,"fuel" to 1.0) else emptyMap())
    private fun rule(tag: String, group: String?, team: String = "own", min: Int = 1, max: Int = 1) =
        PlacementRuleDefinition(group, team, setOf(tag), 0.0, 0.0, 112.0, min, max, true, true, "Need $tag")
    private val at = Position(190.0, 210.0)

    private fun scenario(placement: List<PlacementRuleDefinition>, factory: Boolean = false, mounted: Boolean = false, incomplete: Boolean = false): Scenario {
        val root = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        val pack = assertIs<ContentResult.Success<LoadedContentSet>>(
            ContentLoader.loadContentPacks(listOf(root.resolve("author-production/ini/package")))).value
        val defs = pack.units.toMutableMap()
        val base = defs.getValue("spfactory")
        if (incomplete) {
            val tank = defs.getValue("c_tank")
            defs["holder"] = UnitDefinition("holder",tank.className,tank.radius,tank.displayRadius,tank.totalFrames,
                tank.imagePath,tank.imageScale,tank.movement,emptySet(),durability=DurabilityProfile(100.0,null),mass=tank.mass,
                attachmentLayout=AttachmentLayout(listOf(
                    AttachmentSlotDefinition(1,0.0,0.0,0.0,"c_tank",MountPolicy())),tank.imagePath))
        }
        defs[base.id] = UnitDefinition(base.id, base.className, base.radius, base.displayRadius, base.totalFrames,
            base.imagePath, base.imageScale, base.movement, emptySet(), durability = base.durability, building = base.building,
            production = base.production, construction = base.construction, mass = base.mass,
            attachmentLayout = if (mounted) AttachmentLayout(listOf(
                AttachmentSlotDefinition(1,2.0,0.0,0.0,if (incomplete) "holder" else "c_tank",MountPolicy(keep = true,incomplete = incomplete)),
                AttachmentSlotDefinition(2,-2.0,0.0,0.0,"c_tank",MountPolicy())),base.imagePath) else null,
            modActions = if (debt) ModActionSet(emptyMap(),ModRules(balances=BalanceRules(
                built=mapOf("credits" to 25.0,"ore" to 1.0)))) else null,
            customSchema = schema, buildOptions = mapOf("c_tank" to option("c_tank")), placementRules = placement)
        val b = defs.getValue("builder")
        defs[b.id] = UnitDefinition(b.id, b.className, b.radius, b.displayRadius, b.totalFrames, b.imagePath, b.imageScale,
            b.movement, emptySet(), durability = b.durability, build = b.build, mass = b.mass, customSchema = schema,
            builder = BuilderProfile(listOf(base.id), 100f, 0f, 1f, .2f), buildOptions = mapOf(base.id to option(base.id)))
        val scene = CombatTestContent.scenario()
        return scene.copy(unitDefinitions = defs,
            units = listOf(UnitSpawn("w", "p1", if (factory) base.id else b.id, Position(110.0, 210.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("w" to 8L), 9L),
            economyContract = EconomyContract(mapOf("p1" to 3000L, "p2" to 0L)))
    }

    private fun run(input: Scenario, body: (SimulationContext) -> Unit) {
        val init = SimulationContext.initialize(input)
        val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
        try { body(ctx) } finally { ctx.close() }
    }

    @Test fun factoryOwnershipRevokesOldOrdersAndRebindsInSearch() {
        val base = scenario(emptyList(),factory=true)
        val input = base.copy(players=base.players.map { it.copy(control=PlayerControl.LOCAL) },
            economyContract=EconomyContract(mapOf("p1" to 3000L,"p2" to 3000L)))
        run(input) { ctx ->
            val state = ctx.currentStepState
            val factory = state.units.getValue("w")
            val seats = com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
            fun move(owner: String) = seats.applyOwnerChangeInState(state,state,factory,owner,input.players,input,true)
            val first = ProduceAction("first","p1","w","c_tank","a".repeat(32),ctx.world)
            assertIs<ActionResult.Accepted>(ctx.submit(first))
            move(seats.PASSIVE_ID)
            assertFalse(state.productionLedger!!.isActive("w"))
            move("p2")
            assertEquals(3000L,state.productionLedger!!.balances.getValue("p1"))
            assertIs<ActionResult.Rejected>(ctx.submit(first.copy(actionId="denied")))
            val next = first.copy(actionId="next",actorPlayerId="p2",unitNonce="b".repeat(32))
            val fork = ctx.forkForForwardSearch("p2",123)
            try {
                val result = fork.submit(next.copy(world=fork.world))
                assertIs<ActionResult.Accepted>(result,result.toString())
            } finally { fork.close() }
            assertIs<ActionResult.Accepted>(ctx.submit(next))
            assertEquals(2970L,state.productionLedger!!.balances.getValue("p2"))
        }
    }

    @Test fun groupedRulesAreSharedAcrossBlueprintPreviewAndOrder() {
        val rules = listOf(rule("solar","power"), rule("power","power"), rule("storage",null))
        val input = scenario(rules)
        run(input) { ctx ->
            val seat = ctx.observePlayer(ctx.world, "p1")
            val preview = assertNotNull(seat.previewConstruction("spfactory", at, input.unitDefinitions))
            assertEquals(ConstructionPreviewState.BLOCKED, preview.state)
            assertEquals("Need storage", preview.message)
            val order = BuildAction("place", "p1", "w", "spfactory", at, "a".repeat(32), ctx.world)
            val bp = PlaceBlueprintAction("plan", "p1", listOf(BlueprintPlacementRequest("spfactory", at)), ctx.world)
            for (action in listOf(order, bp))
                assertEquals(preview.message, assertIs<ActionResult.Rejected>(ctx.submit(action)).error.message)
        }
        run(scenario(listOf(rule("power", null, max = 0, min = 0)))) { ctx ->
            val order = BuildAction("place", "p1", "w", "spfactory", at, "a".repeat(32), ctx.world)
            assertEquals("Need power", assertIs<ActionResult.Rejected>(ctx.submit(order)).error.message)
        }
    }

    @Test fun productionAndConstructionEnforceLockedAndHiddenEvenIfForged() {
        for (factory in listOf(false, true)) run(scenario(emptyList(), factory)) { ctx ->
            val w = ctx.units.getValue("w")
            fun issue(id: String) = ctx.submit(if (factory) ProduceAction(id,"p1","w","c_tank","b".repeat(32),ctx.world)
                else BuildAction(id,"p1","w","spfactory",at,"b".repeat(32),ctx.world))
            w.health = 20.0
            assertEquals("Low HP", assertIs<ActionResult.Rejected>(issue("locked")).error.message)
            w.health = 5.0
            assertEquals("build-hidden", assertIs<ActionResult.Rejected>(issue("hidden")).error.code)
            w.health = 40.0
            assertIs<ActionResult.Accepted>(issue("ok"))
            if (factory) {
                assertEquals(2970L, ctx.observePlayer(ctx.world, "p1").balance)
                assertEquals(6.0, ctx.currentStepState.global("p1","ore"))
                assertIs<ActionResult.Accepted>(ctx.submit(CancelProductionAction("cancel","p1","w","c_tank",ctx.world)))
                assertEquals(8.0, ctx.currentStepState.global("p1","ore"))
                assertEquals(8.0, ctx.currentStepState.slots.overlay(w)?.resources?.get("fuel"))
                assertEquals(3000L, ctx.observePlayer(ctx.world,"p1").balance)
            }
        }
    }

    @Test fun producerChargesAndRefundsSignedOrdinaryResources() {
        price = mapOf("credits" to -5.0, "ammo" to 2.0, "ore" to 3.0)
        run(scenario(emptyList(),factory=true)) { ctx ->
            val state = ctx.currentStepState
            val unit = ctx.units.getValue("w")
            var sequence = 0
            fun build(id: String) = ctx.submit(ProduceAction(id,"p1","w","c_tank",(++sequence).toString().padStart(32,'0'),ctx.world))
            assertIs<ActionResult.Rejected>(build("empty"))
            state.slots.edit(unit).progress.ammo = 3.0
            assertIs<ActionResult.Accepted>(build("order"))
            assertEquals(3005.0,state.balance(unit,"credits"))
            assertEquals(1.0,state.balance(unit,"ammo"))
            assertEquals(5.0,state.balance(unit,"ore"))
            assertIs<ActionResult.Accepted>(ctx.submit(CancelProductionAction("cancel","p1","w","c_tank",ctx.world)))
            assertEquals(3000.0,state.balance(unit,"credits"))
            assertEquals(3.0,state.balance(unit,"ammo"))
            assertEquals(8.0,state.balance(unit,"ore"))
            for (refund in listOf(true,false)) {
                assertIs<ActionResult.Accepted>(build("repeat$refund"))
                ModBuildOrders.clear(state, checkNotNull(ctx.currentScenario), unit, refund)
                assertEquals(if (refund) 3.0 else 1.0,state.balance(unit,"ammo"))
                assertEquals(if (refund) 3000.0 else 3005.0,state.balance(unit,"credits"))
                assertEquals(if (refund) 8.0 else 5.0,state.balance(unit,"ore"))
            }
        }
    }

    @Test fun finishedOrderPaysOnlyItsBuilderOnce() {
        reward = true
        for (wreck in listOf(false,true)) run(scenario(emptyList(),factory=true)) { ctx ->
            assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("build","p1","w","c_tank","c".repeat(32),ctx.world)))
            assertEquals(6.0,ctx.currentStepState.global("p1","ore"))
            var n = 0L
            while (ctx.units.size == 1 && n < 1500) ctx.advance(Step(n++,1.0,"sim-tick"))
            ctx.advance(Step(n,1.0,"sim-tick"))
            assertEquals(10.0,ctx.currentStepState.global("p1","ore"))
            assertEquals(6.0,ctx.currentStepState.balance(ctx.units.getValue("w"),"fuel"))
            val state = ctx.currentStepState
            val product = ctx.units.values.single { it.typeId == "c_tank" }
            if (wreck) ctx.combat.applyPrimitiveDamage(product,5000.0)
            val input = checkNotNull(ctx.currentScenario)
            com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.applyOwnerChangeInState(
                state,state,ctx.units.getValue("w"),"p2",input.players,input,true)
            ctx.advance(Step(n+1,1.0,"sim-tick"))
            assertEquals("p1",ctx.units.getValue(product.unitId).ownerPlayerId)
            assertNull(ctx.units.getValue(product.unitId).productionOrigin)
        }
    }

    @Test fun temporaryConstructionReservationIsReturnedWithTheReceipt() {
        debt = true
        val input = scenario(emptyList())
        run(input) { ctx ->
            assertIs<ActionResult.Accepted>(ctx.submit(BuildAction("place","p1","w","spfactory",at,"a".repeat(32),ctx.world)))
            var n = 0L
            while (ctx.units.size == 1 && n < 200) ctx.advance(Step(n++,1.0,"sim-tick"))
            assertEquals(2945L,ctx.observePlayer(ctx.world,"p1").balance)
            assertEquals(5.0,ctx.currentStepState.global("p1","ore"))
            val buffer = ByteArrayOutputStream()
            CheckpointWriter(DataOutputStream(buffer)).writeWorld(ctx)
            val copy = CheckpointReader(DataInputStream(buffer.toByteArray().inputStream())).readWorld(input.map,input.unitDefinitions).context
            try {
                val site = copy.units.values.single { it.typeId == "spfactory" }
                assertIs<ActionResult.Accepted>(copy.submit(CancelConstructionAction("cancel","p1",site.unitId,copy.world)))
                copy.advance(Step(n,1.0,"sim-tick"))
                assertEquals(3000L,copy.observePlayer(copy.world,"p1").balance)
                assertEquals(8.0,copy.currentStepState.global("p1","ore"))
            } finally { copy.close() }
        }
    }

    @Test fun paymentSurvivesSaveAndCancellation() {
        val input = scenario(listOf(rule("power", null)),mounted = true)
        run(input) { ctx ->
            assertIs<ActionResult.Accepted>(ctx.submit(BuildAction("place","p1","w","spfactory",at,"a".repeat(32),ctx.world)))
            var n = 0L
            while (ctx.units.size == 1 && n < 200) ctx.advance(Step(n++,1.0,"sim-tick"))
            assertEquals(2970L,ctx.observePlayer(ctx.world,"p1").balance)
            assertEquals(6.0,ctx.currentStepState.global("p1","ore"))
            val buffer = ByteArrayOutputStream()
            CheckpointWriter(DataOutputStream(buffer)).writeWorld(ctx)
            val copy = CheckpointReader(DataInputStream(buffer.toByteArray().inputStream())).readWorld(input.map,input.unitDefinitions).context
            try {
                val site = copy.units.values.single { it.typeId == "spfactory" }
                assertIs<ActionResult.Accepted>(copy.submit(CancelConstructionAction("cancel","p1",site.unitId,copy.world)))
                copy.advance(Step(n,1.0,"sim-tick"))
                assertTrue(copy.units.values.none { it.typeId == "c_tank" })
                assertEquals(3000L,copy.observePlayer(copy.world,"p1").balance)
                assertEquals(8.0,copy.currentStepState.global("p1","ore"))
            } finally { copy.close() }
            val site = ctx.units.values.single { it.typeId == "spfactory" }
            assertTrue(site.attachmentIds.isEmpty())
            while (ctx.units.getValue(site.unitId).constructionProgress < 1f && n < 1500)
                ctx.advance(Step(n++,1.0,"sim-tick"))
            assertEquals(2,ctx.units.getValue(site.unitId).attachmentIds.size)
        }
    }

    @Test fun unknownHostileBuildingDoesNotAffectPreviewOrOrder() {
        val input = scenario(listOf(rule("power",null,"enemy",0,0))).copy(
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY,PathInformationSource.PLAYER_KNOWLEDGE,false))
        val distant = Position(510.0,210.0)
        val withEnemy = input.copy(units = input.units + UnitSpawn("enemy","p2","spfactory",Position(430.0,210.0),0.0),
            combatContract = CombatContract(12345,-1,mapOf("w" to 8L,"enemy" to 9L),11L))
        val previews = listOf(input,withEnemy).map { scene ->
            var result: CoreConstructionPreview? = null
            run(scene) { ctx ->
                val seat = ctx.observePlayer(ctx.world,"p1")
                assertTrue(seat.units.none { it.ownerPlayerId == "p2" })
                result = assertNotNull(seat.previewConstruction("spfactory",distant,scene.unitDefinitions))
                assertNull(result?.message)
                assertIs<ActionResult.Accepted>(ctx.submit(PlaceBlueprintAction("plan","p1",
                    listOf(BlueprintPlacementRequest("spfactory",distant)),ctx.world)))
            }
            result
        }
        assertEquals(previews[0],previews[1])
        run(withEnemy.copy(automaticVision = null)) { ctx ->
            val seat = ctx.observePlayer(ctx.world,"p1")
            assertEquals("Need power",seat.previewConstruction("spfactory",distant,withEnemy.unitDefinitions)?.message)
        }
    }

    @Test fun guardCompletionCreatesTheMountTreeOnce() {
        debt = true
        reward = true
        for (early in listOf(true,false)) run(scenario(emptyList(), mounted = true, incomplete = early)) { ctx ->
            assertIs<ActionResult.Accepted>(ctx.submit(BuildAction("site","p1","w","spfactory",at,"c".repeat(32),ctx.world)))
            var n = 0L
            fun tick() { ctx.advance(Step(n++,1.0,"sim-tick")) }
            while (ctx.units.size == 1 && n < 200) tick()
            val id = ctx.units.values.single { it.typeId == "spfactory" }.unitId
            val site = ctx.units.getValue(id)
            val initial = site.attachmentIds[1]
            assertTrue(site.constructionProgress < 1f)
            if (early) assertEquals(site.constructionProgress,ctx.units.getValue(checkNotNull(initial)).constructionProgress)
            else assertTrue(site.attachmentIds.isEmpty())
            assertIs<ActionResult.Accepted>(ctx.submit(GuardAction("assist","p1","w",targetUnitId = id,world = ctx.world)))
            while (ctx.units.getValue(id).constructionProgress < 1f && n < 2000) tick()
            assertEquals(1f,ctx.units.getValue(id).constructionProgress)
            assertEquals(2970L,ctx.observePlayer(ctx.world,"p1").balance)
            assertEquals(10.0,ctx.currentStepState.global("p1","ore"))
            val children = ctx.units.getValue(id).attachmentIds
            assertEquals(2,children.size)
            if (early) assertEquals(initial,children[1])
            assertEquals(1f,ctx.units.getValue(children.getValue(1)).constructionProgress)
            repeat(5) { tick() }
            assertEquals(10.0,ctx.currentStepState.global("p1","ore"))
            assertEquals(children,ctx.units.getValue(id).attachmentIds)
            val descendants = ctx.units.getValue(children.getValue(1)).attachmentIds.values
            assertEquals(if (early) 1 else 0,descendants.size)
            assertEquals(children.values.toSet() + descendants,ctx.currentStepState.attachedUnitIds)
        }
    }

    @Test fun everyOccupiedTileNeedsPowerAndMobilesAreOptional() {
        for (tiles in listOf(true,false)) for (buildings in listOf(true,false)) {
            val gate = rule("power",null).copy(distance=90.0, eachTile=tiles, buildings=buildings)
            val input = scenario(listOf(gate))
            run(input) { ctx ->
                val factory = input.unitDefinitions.getValue("spfactory")
                val seat = ctx.observePlayer(ctx.world, "p1")
                val expected = tiles || buildings
                assertEquals(expected, PlacementRuleEvaluator.preview(seat,input.unitDefinitions,factory,at) != null)
                assertEquals(expected, PlacementRuleEvaluator.check(ctx,input,"p1",factory,at) != null)
            }
        }
    }
}
