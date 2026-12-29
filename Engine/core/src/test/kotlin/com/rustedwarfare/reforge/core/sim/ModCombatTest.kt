package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.replay.*
import java.io.*
import kotlin.test.*

class ModCombatTest {
    private val base = CombatTestContent.scenario()
    private val stock = base.unitDefinitions.getValue("c_tank")
    private fun body(id: String, armour: ArmorProfile? = null, layout: AttachmentLayout? = null,
                     shots: Map<String, ProjectileProfile> = emptyMap(), actions: ModActionSet? = null) =
        UnitDefinition(id, stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
            stock.imagePath, stock.imageScale, stock.movement, emptySet(), combat = stock.combat,
            durability = DurabilityProfile(210.0, null, armor = armour), mass = stock.mass,
            attachmentLayout = layout, projectileTable = shots, modActions = actions)

    @Test fun damageWindowAndAttackerSurviveCheckpointEvenAfterHealing() {
        val fighter = body(stock.id, actions = ModActionSet(emptyMap()))
        val scene = base.copy(unitDefinitions = mapOf(fighter.id to fighter))
        val check = LogicBoolean.compile("lastDamagedBy.teamId != self.teamId and self.hasTakenDamage(withinSeconds=1)", fighter.customSchema)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val target = ctx.units.getValue("b")
            assertFalse(check.test(ctx.currentStepState,scene,target))
            ctx.combat.applyPrimitiveDamage(target,5.0,"p1",sourceId="a")
            target.health = 210.0
            ctx.advance(Step(0,1.0,"sim-tick"))
            val restored = CheckpointReader(DataInputStream(bytes(ctx).inputStream())).readWorld(scene.map,scene.unitDefinitions).context
            try {
                val state = restored.currentStepState
                assertTrue(check.test(state,scene,state.units.getValue("b")))
            } finally { restored.close() }
        } finally { ctx.close() }
    }

    @Test fun delayedAllyOnlyShotDistinguishesDirectAndSplashAndScalesHull() {
        for (mode in FireAudience.entries) {
            val scene = base.copy(unitDefinitions = mapOf(stock.id to body(stock.id)))
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val state = ctx.currentStepState
                val source = state.units.getValue("a")
                val target = state.units.getValue("b")
                val course = ProjectileCourse(mode,visible=true,delay=2.0,hull=.5,innerRadius=1.0)
                val shot = MutableProjectile(state.nextObjectId++,"a","b",source.position,0.0,10.0,Position(0.0,0.0),
                    0f,1.0,6.0,instant=true,damageModifiers=modifier(FlightRules(full=true,course=course)),
                    splash=OrdinarySplashProfile(10f,1000f),sourceOwnerId=source.ownerPlayerId)
                ctx.combat.registerProjectile(shot)
                assertTrue(shot.alwaysVisibleInFog)
                repeat(2) { ctx.combat.updateProjectiles(1.0,state.nextObjectId) }
                assertEquals(10.0,shot.remainingLife)
                assertEquals(210.0,target.health)
                ctx.combat.updateProjectiles(1.0,state.nextObjectId)
                assertEquals(if (mode == FireAudience.ALLIES) 210.0 else 207.0,target.health)
                assertEquals(if (mode == FireAudience.ENEMIES) 210.0 else 205.0,source.health)
            } finally { ctx.close() }
        }
    }

    @Test fun killThresholdsTrackConfirmedDeathsAcrossCheckpoints() {
        val fighter = body(stock.id, actions = ModActionSet(emptyMap()))
        val scene = base.copy(unitDefinitions = mapOf(fighter.id to fighter))
        val predicate = LogicBoolean.compile("self.kills(greaterThan=0, lessThan=2)", fighter.customSchema)
        fun earned(ctx: SimulationContext) = predicate.test(ctx.currentStepState,scene,ctx.units.getValue("a"))
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val target = ctx.units.getValue("b")
            ctx.combat.applyPrimitiveDamage(target, 5.0, "p1", sourceId = "a")
            assertFalse(earned(ctx))
            ctx.combat.applyPrimitiveDamage(target, 500.0, "p1", sourceId = "a")
            assertTrue(earned(ctx))
            ctx.advance(Step(0, 1.0, "sim-tick"))
            val restored = CheckpointReader(DataInputStream(bytes(ctx).inputStream())).readWorld(scene.map,scene.unitDefinitions).context
            try { assertTrue(earned(restored)) } finally { restored.close() }
        } finally { ctx.close() }
    }

    @Test fun effectiveArmourAndMinimum() {
        val input = base.copy(unitDefinitions = mapOf(stock.id to body(stock.id, ArmorProfile(10.0, 2.0))))
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(input)).context
        try {
            val unit = ctx.currentStepState.units.getValue("a")
            assertEquals(2.0, ctx.combat.applyPrimitiveDamage(unit, 8.0))
            assertEquals(1.0, ctx.combat.applyPrimitiveDamage(unit, 1.0))
            ctx.currentStepState.slots.edit(unit).patch("armor", StatPatch(armour = 7.0))
            assertEquals(5.0, ctx.combat.applyPrimitiveDamage(unit, 12.0))
            assertEquals(9.0, ctx.combat.applyPrimitiveDamage(unit, 12.0, piercing = 4.0))
        } finally { ctx.close() }
    }

    @Test fun attachedChildrenDetachOrDieAndRedirectOnlyAsDeclared() {
        val slots = listOf(AttachmentSlotDefinition(1, 10.0, 0.0, 0.0, "child",
            policy = MountPolicy(keep = true, attackable = true, redirect = true, bottom = true)),
            AttachmentSlotDefinition(2, -10.0, 0.0, 0.0, "child", policy = MountPolicy()))
        val host = body(stock.id, layout = AttachmentLayout(slots, stock.imagePath))
        val input = base.copy(unitDefinitions = mapOf(host.id to host, "child" to body("child")))
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(input)).context
        try {
            val state = ctx.currentStepState
            val parent = state.units.getValue("a")
            val keep = state.units.getValue(parent.attachmentIds.getValue(1))
            val die = state.units.getValue(parent.attachmentIds.getValue(2))
            keep.heading = 30.0
            parent.heading += 35.0
            UnitAttachments.synchronize(parent,keep,slots[0])
            assertEquals(65.0,keep.heading)
            ctx.combat.applyPrimitiveDamage(keep, 10.0)
            assertEquals(200.0, parent.health)
            assertEquals(210.0, keep.health)
            ctx.combat.applyPrimitiveDamage(die, 10.0)
            assertEquals(210.0, die.health)
            ctx.combat.applyPrimitiveDamage(parent, 200.0)
            ctx.advance(Step(0, 1.0, "sim-tick"))
            assertNull(ctx.currentStepState.units.getValue(keep.unitId).attachment)
            assertTrue(ctx.currentStepState.units.getValue(keep.unitId).alive)
            assertFalse(ctx.currentStepState.units[die.unitId]?.alive == true)
        } finally { ctx.close() }
    }

    @Test fun splitOnHitExplosionAndExpiryBoundedAndRevealed() {
        val effects = ImpactEffects(stock.id,"main",setOf("shard"),listOf(SplitShot("sub",2)),
            listOf(SplitShot("sub",1)),listOf(SplitShot("sub",4)),true,true)
        val mods = ProjectileDamageModifiers(effects = effects)
        val sub = ProjectileProfile(1.0, 4.0, 5.0, instant = true, damageModifiers = mods)
        val scene = base.copy(unitDefinitions = mapOf(stock.id to body(stock.id, shots = mapOf("sub" to sub))))
        for (hit in listOf(true,false)) {
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val state = ctx.currentStepState
                val source = state.units.getValue("a")
                val target = state.units.getValue("b")
                ctx.combat.registerProjectile(MutableProjectile(state.nextObjectId++,"a","b",source.position,0.0,
                    if (hit) 10.0 else 1.0,Position(0.0,0.0),0f,1.0,1.0,instant = hit,damageModifiers = mods))
                ctx.combat.updateProjectiles(1.0,state.nextObjectId)
                assertEquals(if (hit) 3 else 4,state.projectiles.size)
                assertTrue(state.projectiles.all { it.damageModifiers.depth == 1 && "shard" in it.damageModifiers.effects!!.tags })
                if (hit) {
                    assertEquals(target.position,source.position)
                    assertTrue(state.temporaryVision.any { it.owner == "p1" && it.position == target.position })
                } else assertTrue(state.temporaryVision.isEmpty())
                repeat(4) { ctx.combat.updateProjectiles(1.0,state.nextObjectId) }
                assertTrue(state.projectiles.isEmpty())
            } finally { ctx.close() }
        }
    }

    @Test fun impactDropsOnePassengerAndRespectsConversionImmunity() {
        val parent = UnitDefinition("ship",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement.copy(type = MovementType.HOVER),emptySet(),
            durability = DurabilityProfile(210.0,null), mass = stock.mass,
            transport = TransportProfile.AUTHORED, transportSettings = TransportSettings(2,MovementType.LAND,TransportUnloadTerrain.EITHER,2))
        val effects = ImpactEffects("ship","main",emptySet(),emptyList(),emptyList(),emptyList(),false,false,unload=1,convert=true)
        for (immune in listOf(true,false)) {
            val probe = body("probe", actions=ModActionSet(emptyMap(),ModRules(immune=immune)))
            val scene = base.copy(unitDefinitions=mapOf("ship" to parent,stock.id to stock,"probe" to probe),
                units=listOf(base.units[0].copy(typeId="ship"),base.units[1].copy(typeId="probe"),
                    UnitSpawn("p","p1",stock.id,Position(126.0,210.0),0.0)),
                combatContract=CombatContract(12345,-1,mapOf("a" to 8L,"b" to 9L,"p" to 10L),11L))
            val start = SimulationContext.initialize(scene)
            val ctx = assertIs<InitResult.Accepted>(start,start.toString()).context
            try {
                assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("load","p1","p","a",LoadDirection.INTO,ctx.world)))
                val state = ctx.currentStepState
                val source = state.units.getValue("a")
                val target = state.units.getValue("b")
                ctx.combat.registerProjectile(MutableProjectile(state.nextObjectId++,"a","b",source.position,0.0,
                    10.0,Position(0.0,0.0),0f,1.0,1.0,instant=true,damageModifiers=ProjectileDamageModifiers(effects=effects)))
                ctx.combat.updateProjectiles(1.0,state.nextObjectId)
                assertEquals(if (immune) "p2" else "p1",target.ownerPlayerId)
                assertTrue(source.transportState!!.passengerIds.isEmpty())
                assertEquals(target.position,state.units.getValue("p").position)
                assertNull(state.units.getValue("p").carriedBy)
            } finally { ctx.close() }
        }
    }

    @Test fun keepWaypointsResumesThePassengerOrderAfterScheduledUnload() {
        val parent = UnitDefinition("ship",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement.copy(type = MovementType.HOVER),emptySet(),
            durability=DurabilityProfile(210.0,null),mass=stock.mass,transport=TransportProfile.AUTHORED,
            transportSettings=TransportSettings(2,MovementType.LAND,TransportUnloadTerrain.EITHER,2,keepWaypoints=true))
        val scene = base.copy(unitDefinitions=mapOf("ship" to parent,stock.id to stock),
            units=listOf(base.units[0].copy(typeId="ship"),base.units[1].copy(ownerPlayerId="p1",position=Position(126.0,210.0))))
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            val goal = Position(310.0,210.0)
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("march","p1","b",goal,ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("board","p1","a","b",LoadDirection.UP,ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UnloadAction("exit","p1","a",true,ctx.world)))
            repeat(12) { host.advance(Step(it.toLong(),1.0,"sim-tick")) }
            val passenger = ctx.units.getValue("b")
            assertNull(passenger.carriedBy)
            assertEquals("march",passenger.headTask?.actionId)
            assertEquals(goal,passenger.headTask?.target)
            assertNotNull(passenger.moveTarget)
        }
    }

    @Test fun cargoCouplesAndReleasesOnUnload() {
        val slot = AttachmentSlotDefinition(1,2.0,0.0,0.0,"cargo",MountPolicy(transported = true,keep = true,name = "hold"))
        val parent = UnitDefinition("ship",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement.copy(type = MovementType.HOVER),emptySet(),
            durability = DurabilityProfile(210.0,null), mass = stock.mass, attachmentLayout = AttachmentLayout(listOf(slot),stock.imagePath),
            modActions = com.rustedwarfare.reforge.core.content.internal.ModActionContentReader.compile(stock.customSchema,
                mapOf("hiddenAction_board" to mapOf("autoTriggerOnEvent" to "transportingNewUnit",
                    "requireConditional" to "self.attachment(slot='hold') == eventSource and eventSource.hasParent",
                    "addResources" to "setFlag=2-4"),
                    "hiddenAction_left" to mapOf("autoTriggerOnEvent" to "attachmentRemoved",
                        "addResources" to "unsetFlag=3-4"))),
            transport = TransportProfile.AUTHORED, transportSettings = TransportSettings(2,MovementType.LAND,TransportUnloadTerrain.EITHER,2))
        val scene = base.copy(unitDefinitions = mapOf("ship" to parent,stock.id to stock),
            units = listOf(base.units[0].copy(typeId = "ship"),base.units[1].copy(ownerPlayerId = "p1",position = Position(126.0,210.0))))
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            val recorder = ReplayRecorder(host, ReplayIdentity("test", "a".repeat(64), "map:test.map"), interval = 3, seed = 1L)
            val reference = (0..6).map { i ->
                if (i == 0) {
                    assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("load","p1","a","b",LoadDirection.UP,ctx.world)))
                    assertEquals("a",ctx.units.getValue("b").attachment?.parentId)
                }
                if (i == 1) {
                    assertEquals("b",ctx.units.getValue("a").attachmentIds[1])
                    assertIs<ActionResult.Accepted>(ctx.submit(UnloadAction("unload","p1","a",true,ctx.world)))
                }
                host.advance(Step(i.toLong(),1.0,"sim-tick"))
                if (i == 0 || i == 6) assertEquals(if (i == 0) 28 else 4,
                    ctx.currentStepState.slots.overlay(ctx.units.getValue("a"))?.progress?.flags)
                recorder.committed()
                bytes(ctx)
            }
            assertNull(ctx.units.getValue("b").attachment)
            assertNull(ctx.units.getValue("b").carriedBy)
            assertTrue(ctx.units.getValue("a").attachmentIds.isEmpty())
            val restored = CheckpointReader(DataInputStream(reference[0].inputStream())).readWorld(scene.map,scene.unitDefinitions).context
            try {
                assertEquals("b",restored.units.getValue("a").attachmentIds[1])
                assertIs<ActionResult.Accepted>(restored.submit(UnloadAction("unload","p1","a",true,restored.world)))
                for (i in 1..6) {
                    restored.advance(Step(i.toLong(),1.0,"sim-tick"))
                    assertContentEquals(reference[i],bytes(restored),"cargo save $i")
                }
            } finally { restored.close() }
            val tape = ReplayTape.decode(recorder.snapshot().encode())
            ReplayDriver(tape,scene.map,scene.unitDefinitions,-1L).use { driver ->
                for (i in reference.indices) {
                    driver.advance()
                    assertContentEquals(reference[i],bytes(driver.host.context),"cargo replay $i")
                }
            }
        }
    }

    private fun bytes(ctx: SimulationContext): ByteArray {
        val buffer = ByteArrayOutputStream()
        CheckpointWriter(DataOutputStream(buffer)).writeWorld(ctx)
        return buffer.toByteArray()
    }

    @Test fun mountedBattleThroughParentDeathIsBitExactAndRollsBack() {
        val slots = listOf(AttachmentSlotDefinition(1,4.0,0.0,0.0,"child",MountPolicy(keep = true,prioritize = true,attackable = true,redirect = true)),
            AttachmentSlotDefinition(2,-4.0,0.0,0.0,"child",MountPolicy(lock = true)))
        val parent = body(stock.id,layout = AttachmentLayout(slots,stock.imagePath))
        val weapon = stock.combat!!
        val enemy = UnitDefinition("enemy",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),mass = stock.mass,
            combat = weapon.copy(projectile = weapon.projectile.copy(directDamage = 500.0, speed = 5.0)))
        val scene = base.copy(unitDefinitions = mapOf(stock.id to parent,"child" to body("child"),"enemy" to enemy),
            players = base.players.map { it.copy(control = PlayerControl.LOCAL) },
            units = listOf(base.units[0],base.units[1].copy(typeId = "enemy",position = Position(180.0,210.0))))
        OfflineSandboxHost(scene).use { host ->
            val ids = host.context.units.getValue("a").attachmentIds
            val recorder = ReplayRecorder(host, ReplayIdentity("test", "a".repeat(64), "map:test.map"), interval = 5, seed = 1L)
            assertIs<ActionResult.Accepted>(host.context.submit(AttackAction("hit","p2","b",ids.getValue(1),host.context.world)))
            val reference = (0..44).map {
                host.advance(Step(it.toLong(), 1.0, "sim-tick"))
                recorder.committed()
                bytes(host.context)
            }
            assertFalse(host.context.units.getValue("a").alive)
            assertNull(host.context.units.getValue(ids.getValue(1)).attachment)
            assertFalse(host.context.units.getValue(ids.getValue(2)).alive)
            val restored = CheckpointReader(DataInputStream(reference[1].inputStream())).readWorld(scene.map, scene.unitDefinitions)
            try {
                val ctx = restored.context
                assertTrue(ctx.units.getValue("a").alive)
                assertEquals("b",ctx.units.getValue(ids.getValue(1)).primaryCombatTargetId)
                assertEquals(ids.getValue(1),ctx.units.getValue("b").primaryCombatTargetId)
                assertFails { ctx.advanceWithInjectedFailureForTest(Step(2,1.0,"sim-tick")) }
                assertEquals(ids,ctx.units.getValue("a").attachmentIds)
                assertEquals("a",ctx.units.getValue(ids.getValue(1)).attachment?.parentId)
                for (i in 2..reference.lastIndex) {
                    ctx.advance(Step(i.toLong(),1.0,"sim-tick"))
                    assertContentEquals(reference[i], bytes(ctx), "save tick $i")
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

    @Test fun groundSplitsKeepSnapshotAndActuallyApplyChildAreaDamage() {
        val shape = GroundProjectileProfile(18f,40f,0f,0f,0f,resolveAtSnapshot = true)
        val effects = ImpactEffects(stock.id,"main",emptySet(),emptyList(),listOf(SplitShot("sub",1)),emptyList(),false,false)
        val sub = ProjectileProfile(0.0,6.0,1.0,ground = shape)
        val scene = base.copy(unitDefinitions = mapOf(stock.id to body(stock.id,shots = mapOf("sub" to sub))))
        for (ground in listOf(true,false)) {
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val state = ctx.currentStepState
                val target = state.units.getValue("b")
                val at = target.position
                ctx.combat.beginStepOwnerBounds(state.units.values)
                ctx.combat.registerProjectile(MutableProjectile(state.nextObjectId++,"a",if (ground) null else "b",
                    at,0.0,10.0,Position(0.0,0.0),0f,1.0,0.0,instant = !ground,
                    ground = if (ground) GroundShot(at.x.toFloat(),at.y.toFloat(),0f,shape.copy(areaDamage = 1f)) else null,
                    damageModifiers = ProjectileDamageModifiers(effects = effects)))
                ctx.combat.updateProjectiles(1.0,state.nextObjectId)
                assertEquals(shape,state.projectiles.single().ground?.profile)
                val before = checkNotNull(target.health)
                ctx.combat.updateProjectiles(1.0,state.nextObjectId)
                assertEquals(before - 18.0,target.health)
                assertTrue(state.projectiles.isEmpty())
            } finally { ctx.combat.endStepOwnerBounds(); ctx.close() }
        }
    }

    @Test fun mountedTreeFitsMapAtBirthDuringRotationAndAfterBlink() {
        fun layout(id: String) = AttachmentLayout(listOf(
            AttachmentSlotDefinition(1,-45.0,-45.0,0.0,id,MountPolicy(lock = true))),stock.imagePath)
        val scene = base.copy(unitDefinitions = mapOf(stock.id to body(stock.id,layout = layout("child")),
            "child" to body("child",layout = layout("leaf")), "leaf" to body("leaf")),
            units = listOf(base.units[0].copy(position = Position(30.0,30.0),heading = 0.0),base.units[1]))
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            fun valid() {
                assertEquals(4,ctx.currentStepState.attachedUnitIds.size)
                for (id in ctx.currentStepState.attachedUnitIds)
                    assertTrue(UnitAttachments.containsChild(ctx.units,ctx.units.getValue(id),scene.map))
            }
            valid()
            for (i in 0..5) {
                val parent = ctx.units.getValue("a")
                parent.heading = i * 60.0
                if (i == 3) com.rustedwarfare.reforge.core.sim.economy.CustomUnitActions.BlinkEffect.executeTeleport(
                    ctx.currentStepState,parent,Position(20.0,210.0),scene.map)
                ctx.advance(Step(i.toLong(),1.0,"sim-tick"))
                valid()
            }
        } finally { ctx.close() }
    }

    private fun modifier(flight: FlightRules) = ProjectileDamageModifiers(effects =
        ImpactEffects(stock.id,"main",emptySet(), emptyList(),emptyList(),emptyList(),false,false,flight))

    @Test fun tagModifiersAffectVictimAndPushOnlyThroughClearGround() {
        val mutation = ProjectileMutatorDefinition(setOf("plate"),emptySet(),2.0,3.0,
            mapOf("ammo" to 4.0),mapOf("ammo" to -1.0),"spark")
        val mods = modifier(FlightRules(mutators=listOf(mutation), edge=true, full=true, velocity=3.0, force=12.0))
        val scene = base.copy(unitDefinitions = mapOf(stock.id to body(stock.id)))
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val state = ctx.currentStepState
            val source = state.units.getValue("a")
            val target = state.units.getValue("b")
            val start = target.position
            state.slots.edit(target).tags += "plate"
            ctx.combat.registerProjectile(MutableProjectile(state.nextObjectId++,"a","b",source.position,
                0.0,10.0,Position(0.0,0.0),0f,1.0,5.0,instant=true,damageModifiers=mods,
                splash=OrdinarySplashProfile(7f,30f),sourceOwnerId="p1"))
            ctx.combat.updateProjectiles(1.0,state.nextObjectId)
            assertEquals(179.0,target.health)
            assertEquals(3.0,state.slots.overlay(target)?.progress?.ammo)
            assertNotEquals(start,target.position)
            assertTrue(state.pendingProjectileEvents.any { it.projectile.appearance.name.contains("spark") })
        } finally { ctx.close() }
    }

    @Test fun damageResourceRetainsShooterTags() {
        val mutation = ProjectileMutatorDefinition(setOf("plate"),emptySet(),1.0,1.0,
            mapOf("hp" to -5.0),emptyMap(),null)
        val mods = modifier(FlightRules(mutators=listOf(mutation)))
        val guard = ModActionSet(emptyMap(),ModRules(attackers=setOf("gun")))
        val scene = base.copy(unitDefinitions=mapOf(stock.id to body(stock.id,actions=guard)))
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val state = ctx.currentStepState
            val source = state.units.getValue("a")
            val target = state.units.getValue("b")
            state.slots.edit(source).tags += "gun"
            state.slots.edit(target).tags += "plate"
            ctx.combat.registerProjectile(MutableProjectile(state.nextObjectId++,"a","b",source.position,
                0.0,10.0,Position(0.0,0.0),0f,1.0,5.0,instant=true,damageModifiers=mods,sourceOwnerId="p1"))
            ctx.combat.updateProjectiles(1.0,state.nextObjectId)
            assertEquals(200.0,target.health)
        } finally { ctx.close() }
    }

    @Test fun expiryHitsAcrossLayersFromEdgeAndCreationStopsAtDepthLimit() {
        for (layer in listOf(0.0,12.0,-8.0)) {
            val rules = FlightRules(create=listOf(SplitShot("main",1)),detonate=true,edge=true,full=true,
                airLand=true,underwater=true,nuclear=true)
            val mods = modifier(rules)
            val profile = ProjectileProfile(0.0,10.0,1.0,damageModifiers=mods)
            val scene = base.copy(unitDefinitions = mapOf(stock.id to body(stock.id,shots=mapOf("main" to profile))))
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val state = ctx.currentStepState
                val target = state.units.getValue("b")
                target.height = layer
                state.spatialIndex.relocate(target)
                val anchor = Position(target.position.x - 22,target.position.y)
                ctx.combat.registerProjectile(MutableProjectile(state.nextObjectId++,"a","b",anchor,
                    0.0,1.0,Position(0.0,0.0),0f,0.0,0.0,damageModifiers=mods,
                    splash=OrdinarySplashProfile(7f,20f),sourceOwnerId="p1"))
                assertEquals(5,state.projectiles.size)
                assertTrue(state.projectiles.all { it.nukeTagged })
                ctx.combat.updateProjectiles(1.0,state.nextObjectId)
                assertEquals(203.0,target.health)
                assertEquals(4,state.projectiles.size)
            } finally { ctx.close() }
        }
    }

    private fun battery(multi: Boolean, manual: Boolean = false, melee: Boolean = false, suicide: Boolean = false, secondary: Boolean = false,
                        course: ProjectileCourse = ProjectileCourse()): Scenario {
        val schema = stock.customSchema
        val profile = stock.combat!!
        val shot = profile.projectile.copy(directDamage=1.0, speed=3.0, life=50.0)
        val mutation = ProjectileMutatorDefinition(emptySet(),setOf("stone"),2.0,1.0,
            mapOf("ammo" to 1.0),emptyMap(),null)
        val mods = modifier(FlightRules(mutators=listOf(mutation),course=course,velocity=2.0,follow=true,search=true,
            create=listOf(SplitShot("bit",1)),full=true,edge=true,airLand=true,underwater=true,detonate=true))
        val special = shot.copy(directDamage=8.0,damageModifiers=mods,splash=OrdinarySplashProfile(4f,18f))
        val trigger = com.rustedwarfare.reforge.core.content.internal.ModActionContentReader.compile(schema,
            mapOf("hiddenAction_ping" to mapOf("addResources" to "ammo=2")))
        val firing = FireRules(true,melee,30.0,1.5,!manual,suicide,true,true,emptySet(),setOf("safe"),
            "main",LogicBoolean.compile("self.hp > 10",schema), listOf("ping"),4.0,1,height=4.0,barrelHeight=1.0)
        val turret = NamedWeaponDefinition("gun","base",shot,TurretMount(),30.0,1.0,15.0,1.0,null,1.0,
            firing=firing,canAttackFlyingUnits= !multi)
        val catalog = if (multi) listOf(turret, turret.copy(name="second",canShoot=secondary,firing=if (secondary) null else firing)) else listOf(turret)
        val gun = UnitDefinition(stock.id,stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),combat=profile.copy(
                projectile=shot,shootDelay=30.0,namedWeapons=WeaponCatalog(catalog)),mass=200.0,modActions=trigger,
            projectileTable=mapOf("base" to shot,"main" to special,"bit" to shot.copy(life=1.0)))
        val inert = UnitDefinition("dummy",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),durability=DurabilityProfile(210.0,null),mass=100.0)
        return base.copy(unitDefinitions=mapOf(stock.id to gun,"dummy" to inert),
            units=listOf(base.units.first().copy(heading=90.0),base.units[1].copy(typeId="dummy",position=Position(174.0,210.0))))
    }

    @Test fun alternateFireHitsAndCommitsExactlyOnceAcrossRestores() {
        for (multi in listOf(false,true)) {
            val scene = battery(multi,course=ProjectileCourse(visible=true,delay=3.0,velocityX=.05,velocityY=.05))
            OfflineSandboxHost(scene).use { host ->
                val ctx = host.context
                val recorder = ReplayRecorder(host, ReplayIdentity("test", "b".repeat(64), "map:fire.map"), interval=5, seed=1L)
                val reference = (0..26).map { tick ->
                    host.advance(Step(tick.toLong(),1.0,"sim-tick"))
                    recorder.committed()
                    if (tick == 0) {
                        val shot = ctx.currentStepState.projectiles.single { it.damage == 8.0 }
                        assertNotEquals(Position(0.0,0.0),shot.offset)
                        assertTrue(shot.alwaysVisibleInFog)
                        assertEquals(5.0,shot.height)
                        assertEquals(2.0,shot.startDelay)
                        val source = ctx.units.getValue("a")
                        assertEquals(2.0,ctx.currentStepState.slots.overlay(source)?.progress?.ammo)
                        assertTrue(ctx.currentStepState.slots.overlay(source)!!.patches.values.any { it.untilStep == 4L })
                        assertNull(source.primaryCombatTargetId)
                    }
                    bytes(ctx)
                }
                val victim = ctx.units.getValue("b")
                assertEquals(190.0,victim.health)
                assertEquals(1.0,ctx.currentStepState.slots.overlay(victim)?.progress?.ammo)
                val restored = CheckpointReader(DataInputStream(reference[1].inputStream())).readWorld(scene.map,scene.unitDefinitions).context
                try {
                    assertContentEquals(reference[1],bytes(restored))
                    for (i in 2..reference.lastIndex) {
                        restored.advance(Step(i.toLong(),1.0,"sim-tick"))
                        assertContentEquals(reference[i],bytes(restored),"save $i")
                    }
                } finally { restored.close() }
                ReplayDriver(ReplayTape.decode(recorder.snapshot().encode()),scene.map,scene.unitDefinitions,-1L).use { driver ->
                    for (i in reference.indices) {
                        driver.advance()
                        assertContentEquals(reference[i],bytes(driver.host.context),"replay $i")
                    }
                }
            }
        }
    }

    @Test fun meleePassiveAndTagLimitsAndSuicide() {
        for (i in 0..3) {
            val scene = battery(false,manual=i==0,melee=i==1,suicide=i==3)
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val source = ctx.units.getValue("a")
                val target = ctx.units.getValue("b")
                if (i==2) ctx.currentStepState.slots.edit(target).tags += "safe"
                ctx.combat.updateWeapon(source,1.0)
                if (i==3) assertFalse(source.alive)
                else assertTrue(ctx.currentStepState.projectiles.isEmpty(), "mode $i")
            } finally { ctx.close() }
        }
    }

    @Test fun exclusiveSlotNeverSubstitutesNearbyEnemyAndMayKeepOriginalTeam() {
        for (multi in listOf(true,false)) {
            val fixture = battery(multi)
            val layout = AttachmentLayout(listOf(
                AttachmentSlotDefinition(1,2.0,0.0,0.0,stock.id,MountPolicy(keepTeam=true,only=true)),
                AttachmentSlotDefinition(2,-2.0,0.0,0.0,stock.id,MountPolicy())),stock.imagePath)
            val scene = fixture.copy(unitDefinitions=fixture.unitDefinitions + ("parent" to body("parent",layout=layout)),
                units=listOf(fixture.units[0].copy(typeId="parent"),fixture.units[1]))
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val state = ctx.currentStepState
                val parent = ctx.units.getValue("a")
                val child = state.units.getValue(parent.attachmentIds.getValue(1))
                val other = state.units.getValue(parent.attachmentIds.getValue(2))
                ctx.combat.updateWeapon(child,1.0,parent)
                assertNull(child.primaryCombatTargetId)
                assertTrue(state.projectiles.isEmpty())
                com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.applyOwnerChangeInState(
                    state,state,parent,"p2",scene.players,scene,true)
                UnitAttachments.settleTeams(state,scene)
                assertEquals("p1",child.ownerPlayerId)
                assertEquals("p2",other.ownerPlayerId)
                ctx.advance(Step(0,1.0,"sim-tick"))
                assertEquals("p1",ctx.units.getValue(child.unitId).ownerPlayerId)
            } finally { ctx.close() }
        }
    }

    @Test fun deathTriggersMidflightReacquisitionWithinRadius() {
        for (radius in listOf(5.0,150.0)) {
            val scene = battery(false).let { scene ->
                scene.copy(units=scene.units + scene.units.last().copy(unitId="c",position=Position(206.0,210.0)),
                    combatContract=CombatContract(91,-1,mapOf("a" to 1L,"b" to 2L,"c" to 3L),4L))
            }
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val state = ctx.currentStepState
                val shot = MutableProjectile(state.nextObjectId++,"a","b",state.units.getValue("a").position,
                    90.0,30.0,Position(0.0,0.0),0f,1.0,3.0,retargetOnDeath=true,
                    damageModifiers=modifier(FlightRules(deathRange=radius)),sourceOwnerId="p1")
                ctx.combat.registerProjectile(shot)
                ctx.combat.applyPrimitiveDamage(state.units.getValue("b"),400.0)
                ctx.combat.updateProjectiles(1.0,state.nextObjectId)
                assertEquals(radius>5.0,shot.targetUnitId=="c")
            } finally { ctx.close() }
        }
    }

    @Test fun carrierFiresAndOrdersOnePassengerToAttack() {
        val initial = battery(false)
        val gun = initial.unitDefinitions.getValue(stock.id)
        val ship = UnitDefinition("ship",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement.copy(type=MovementType.HOVER),emptySet(),
            combat=gun.combat, mass=stock.mass, projectileTable=gun.projectileTable, modActions=gun.modActions,
            transport=TransportProfile.AUTHORED,transportSettings=TransportSettings(2,MovementType.LAND,TransportUnloadTerrain.EITHER,2))
        val scene = initial.copy(unitDefinitions=initial.unitDefinitions + ("ship" to ship),
            units=listOf(initial.units[0].copy(typeId="ship"),initial.units[1],
                initial.units[0].copy(unitId="c",position=Position(126.0,210.0))),
            combatContract=CombatContract(91,-1,mapOf("a" to 1L,"b" to 2L,"c" to 3L),4L))
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("load","p1","a","c",LoadDirection.UP,ctx.world)))
            val source = ctx.units.getValue("a")
            ctx.combat.updateWeapon(source,1.0)
            assertTrue(source.transportState!!.passengerIds.isEmpty())
            val rider = ctx.units.getValue("c")
            assertNull(rider.carriedBy)
            assertEquals("b",rider.attackCommand?.targetUnitId)
        } finally { ctx.close() }
    }

    @Test fun projectileCannotBorrowTagsFromOtherBarrels() {
        val scene = battery(true,secondary=true)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val state = ctx.currentStepState
            state.slots.edit(state.units.getValue("b")).tags += "safe"
            val shot = MutableProjectile(state.nextObjectId++,"a","gone",state.units.getValue("a").position,
                90.0,30.0,Position(0.0,0.0),0f,1.0,3.0,retargetOnDeath=true,sourceWeaponName="gun",
                damageModifiers=modifier(FlightRules(search=true)),sourceOwnerId="p1")
            ctx.combat.registerProjectile(shot)
            ctx.combat.updateProjectiles(1.0,state.nextObjectId)
            assertNotEquals("b",shot.targetUnitId)
        } finally { ctx.close() }
    }

    @Test fun diagonalImpulseCannotCutAcrossBlockedSideTile() {
        val scene = battery(false).let { it.copy(map=it.map.withDynamicObstacles(setOf(10 to 9))) }
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val state = ctx.currentStepState
            val victim = state.units.getValue("b")
            victim.position = Position(190.0,190.0)
            state.spatialIndex.relocate(victim)
            ctx.combat.registerProjectile(MutableProjectile(state.nextObjectId++,"a","b",victim.position,
                122.0,10.0,Position(0.0,0.0),0f,1.0,5.0,instant=true,
                damageModifiers=modifier(FlightRules(velocity=22.0)),sourceOwnerId="p1"))
            ctx.combat.updateProjectiles(1.0,state.nextObjectId)
            assertTrue(victim.position.x > 190 && victim.position.x < 200, victim.position.toString())
        } finally { ctx.close() }
    }

    @Test fun impulseCannotCrossWall() {
        val scene = battery(false).let { it.copy(map=it.map.withDynamicObstacles(setOf(10 to 10))) }
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val state = ctx.currentStepState
            val source = state.units.getValue("a")
            val victim = state.units.getValue("b")
            ctx.combat.registerProjectile(MutableProjectile(state.nextObjectId++,"a","b",source.position,
                90.0,10.0,Position(0.0,0.0),0f,1.0,5.0,instant=true,
                damageModifiers=modifier(FlightRules(velocity=115.0)),sourceOwnerId="p1"))
            ctx.combat.updateProjectiles(1.0,state.nextObjectId)
            assertTrue(victim.position.x > 174 && victim.position.x < 200, victim.position.toString())
        } finally { ctx.close() }
    }

    @Test fun emptyInnerCarrierCannotAbandonItsParentTeam() {
        val hold = TransportSettings(3,MovementType.LAND,TransportUnloadTerrain.EITHER,2,
            native=true,blockCarriers=false,revert=true)
        val carrier = UnitDefinition("carrier",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),durability=DurabilityProfile(210.0,null),
            mass=stock.mass,transport=TransportProfile.AUTHORED,transportSettings=hold)
        val scene = base.copy(unitDefinitions=mapOf("carrier" to carrier),
            units=listOf(base.units[0].copy(typeId="carrier"),
                base.units[1].copy(typeId="carrier",ownerPlayerId="p1",position=Position(126.0,210.0))))
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("nest","p1","a","b",LoadDirection.UP,ctx.world)))
            host.advance(Step(0,1.0,"sim-tick"))
            assertEquals("p1",ctx.units.getValue("b").ownerPlayerId)
            Transport.validate(ctx.units)
        }
    }

    @Test fun nestedTransportSharesTeamUnlessHoldOptsOutAndRejectsCycles() {
        for (keep in listOf(false,true)) {
            val hold = TransportSettings(3,MovementType.LAND,TransportUnloadTerrain.EITHER,2,
                native = true,blockCarriers = false,keepCargoTeam = keep)
            val carrier = UnitDefinition("carrier",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
                stock.imagePath,stock.imageScale,stock.movement,emptySet(),durability = DurabilityProfile(210.0,null),
                mass = stock.mass,transport = TransportProfile.AUTHORED,transportSettings = hold)
            val scene = base.copy(unitDefinitions = mapOf("carrier" to carrier,stock.id to stock),
                units = listOf(base.units[0].copy(typeId = "carrier"),
                    base.units[1].copy(typeId = "carrier",ownerPlayerId = "p1",position = Position(126.0,210.0)),
                    UnitSpawn("c","p1",stock.id,Position(142.0,210.0),0.0)),
                combatContract = CombatContract(123,-1,mapOf("a" to 1L,"b" to 2L,"c" to 3L),4L))
            OfflineSandboxHost(scene).use { host ->
                val ctx = host.context
                val state = ctx.currentStepState
                val outer = state.units.getValue("a")
                val inner = state.units.getValue("b")
                val passenger = state.units.getValue("c")
                for ((from,to) in listOf("b" to "c","a" to "b")) {
                    assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("load-$to","p1",from,to,LoadDirection.UP,ctx.world)))
                    assertEquals(from,state.units.getValue(to).carriedBy)
                }
                Transport.validate(state.units)
                com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.applyOwnerChangeInState(
                    state,state,outer,"p2",scene.players,scene,true)
                assertEquals("p2",outer.ownerPlayerId)
                assertEquals(if (keep) "p1" else "p2",inner.ownerPlayerId)
                assertEquals(inner.ownerPlayerId,passenger.ownerPlayerId)
                Transport.validate(state.units)
                if (keep) for (viewer in listOf("p1","p2")) {
                    val fork = ctx.forkForForwardSearch(viewer,searchSeed = 19)
                    try {
                        Transport.validate(fork.units)
                        if (viewer == "p2") assertTrue("c" !in fork.units)
                        fork.advance(Step(0L,1.0,"sim-tick"))
                        Transport.validate(fork.units)
                    } finally { fork.close() }
                }
                outer.carriedBy = "b"
                inner.transportState = checkNotNull(inner.transportState).copy(passengerIds = listOf("a","c"))
                assertFailsWith<IllegalArgumentException> { Transport.validate(state.units) }
            }
        }
    }

    @Test fun maintenanceUsesLiveTagsAndItsOwnReach() {
        val worker = UnitDefinition("repair",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),durability = DurabilityProfile(210.0,null),
            mass = stock.mass,builder = BuilderProfile(emptyList(),range = 30f),maintenance = MaintenanceProfile.AUTHORED,
            authoredMaintenance = AuthoredMaintenance(true,false,false,true,repairRange = 140.0,repairTags = setOf("ready")))
        val scene = base.copy(unitDefinitions = mapOf(worker.id to worker,stock.id to stock),
            units = listOf(base.units[0].copy(typeId = worker.id),base.units[1].copy(ownerPlayerId = "p1",
                position = Position(220.0,210.0))), economyContract = EconomyContract(mapOf("p1" to 100L,"p2" to 0L)))
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            val target = ctx.units.getValue("b")
            target.health = 50.0
            assertIs<ActionResult.Rejected>(ctx.submit(RepairUnitAction("deny","p1","a","b",ctx.world)))
            ctx.currentStepState.slots.edit(target).tags += "ready"
            repeat(41) { host.advance(Step(it.toLong(),1.0,"sim-tick")) }
            assertEquals("b",ctx.units.getValue("a").tasks.firstOrNull()?.targetUnitId)
            ctx.currentStepState.slots.edit(ctx.units.getValue("b")).tags.clear()
            host.advance(Step(41L,1.0,"sim-tick"))
            assertTrue(ctx.units.getValue("a").tasks.isEmpty())
            ctx.currentStepState.slots.edit(ctx.units.getValue("b")).tags += "ready"
            assertIs<ActionResult.Accepted>(ctx.submit(RepairUnitAction("allow","p1","a","b",ctx.world)))
        }
    }

    @Test fun reclaimRespectsTagsConcurrentWorkersAndNearestContinuation() {
        val worker = UnitDefinition("worker",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),durability=DurabilityProfile(210.0,null),
            mass=stock.mass,builder=BuilderProfile(emptyList(),range=120f),maintenance=MaintenanceProfile.AUTHORED,
            authoredMaintenance=AuthoredMaintenance(false,false,true,false,reclaimRate=100f),
            modActions=ModActionSet(emptyMap(),ModRules(balances=BalanceRules(salvageTags=setOf("metal"),nextRange=80.0,multiplier=2.0))))
        val crate = UnitDefinition("crate",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),durability=DurabilityProfile(40.0,null),
            mass=stock.mass,reclaimPrice=50,customSchema=CustomUnitSchema(tags=setOf("metal")),modActions=ModActionSet(emptyMap(),ModRules(balances=BalanceRules(concurrent=1))))
        val scene = base.copy(unitDefinitions=mapOf("worker" to worker,"crate" to crate),
            units=listOf(UnitSpawn("a","p1","worker",Position(110.0,210.0),0.0),
                UnitSpawn("b","p1","worker",Position(110.0,260.0),0.0),
                UnitSpawn("m","p1","crate",Position(165.0,210.0),0.0),
                UnitSpawn("n","p1","crate",Position(205.0,210.0),0.0)),
            combatContract=CombatContract(12345,-1,mapOf("a" to 7L,"b" to 8L,"m" to 9L,"n" to 10L),11L),
            economyContract=EconomyContract(mapOf("p1" to 100L,"p2" to 0L)))
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            val task = ReclaimUnitAction("take","p1","a","m",ctx.world)
            val recorder = ReplayRecorder(host,ReplayIdentity("test","c".repeat(64),"map:test.map"),interval=10,seed=1L)
            assertIs<ActionResult.Rejected>(ctx.submit(task.copy(actionId="tag",targetUnitId="b")))
            assertIs<ActionResult.Accepted>(ctx.submit(task))
            assertIs<ActionResult.Rejected>(ctx.submit(task.copy(unitId="b",actionId="busy")))
            val reference = (0..100).map {
                host.advance(Step(it.toLong(),1.0,"sim-tick"))
                recorder.committed()
                bytes(ctx)
            }
            assertEquals(300L,ctx.observePlayer(ctx.world,"p1").balance)
            val restored = CheckpointReader(DataInputStream(reference[2].inputStream())).readWorld(scene.map,scene.unitDefinitions).context
            try {
                for (i in 3..100) {
                    restored.advance(Step(i.toLong(),1.0,"sim-tick"))
                    assertContentEquals(reference[i],bytes(restored),"salvage save $i")
                }
            } finally { restored.close() }
            val tape = ReplayTape.decode(recorder.snapshot().encode())
            ReplayDriver(tape,scene.map,scene.unitDefinitions,-1L).use { driver ->
                for (i in reference.indices) {
                    driver.advance()
                    assertContentEquals(reference[i],bytes(driver.host.context),"salvage replay $i")
                }
            }
        }
    }

    @Test fun explicitReclaimRateAndMeleeRangeAreIndependentOfRepairBase() {
        val settings = AuthoredMaintenance(true,false,true,false,repairRange = 30.0,nearRepair = true,
            nearReclaim = true,reclaimRate = 1f)
        assertEquals(50.0,settings.range(false,20.0,85.0))
        assertEquals(25.0,settings.range(true,20.0,85.0))
        val worker = UnitDefinition("salvage",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),durability = DurabilityProfile(210.0,null),
            mass = stock.mass,builder = BuilderProfile(emptyList(),range = 85f),maintenance = MaintenanceProfile.AUTHORED,
            authoredMaintenance = settings.copy(nearReclaim = false))
        val target = UnitDefinition("crate",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),durability = DurabilityProfile(120.0,null),
            mass = stock.mass,reclaimPrice = 80)
        val scene = base.copy(unitDefinitions = mapOf(worker.id to worker,target.id to target),
            units = listOf(base.units[0].copy(typeId = worker.id),base.units[1].copy(typeId = target.id,ownerPlayerId = "p1",
                position = Position(165.0,210.0))),economyContract = EconomyContract(mapOf("p1" to 100L,"p2" to 0L)))
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            assertIs<ActionResult.Accepted>(ctx.submit(ReclaimUnitAction("take","p1","a","b",ctx.world)))
            var t = 0L
            while (ctx.units.getValue("b").health == 120.0 && t < 120) host.advance(Step(t++,1.0,"sim-tick"))
            assertEquals(119.0,ctx.units.getValue("b").health)
        }
    }


    @Test fun loadedCarrierMovesWithItsOwnCargoAcrossWorlds() {
        val hold = TransportSettings(3,MovementType.LAND,TransportUnloadTerrain.EITHER,2,
            native = true,blockCarriers = false)
        val ship = UnitDefinition("ship",stock.className,stock.radius,stock.displayRadius,stock.totalFrames,
            stock.imagePath,stock.imageScale,stock.movement,emptySet(),durability = DurabilityProfile(210.0,null),
            mass = stock.mass,transport = TransportProfile.AUTHORED,transportSettings = hold)
        val scene = base.copy(unitDefinitions = mapOf("ship" to ship,stock.id to stock),
            units = listOf(base.units[0].copy(typeId = "ship",worldId = "main"),
                base.units[1].copy(typeId = "ship",ownerPlayerId = "p1",position = Position(126.0,210.0),worldId = "main"),
                UnitSpawn("c","p1",stock.id,Position(142.0,210.0),0.0,worldId = "main")),
            combatContract = CombatContract(123,-1,mapOf("a" to 1L,"b" to 2L,"c" to 3L),4L),
            subWorlds = listOf(ScenarioSubWorld("main",base.map),ScenarioSubWorld("annex",base.map)),defaultWorldId = "main")
        OfflineSandboxHost(scene,deploymentEnabled = true).use { host ->
            val ctx = host.context
            for ((from,to) in listOf("b" to "c","a" to "b"))
                assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("load-$to","p1",from,to,LoadDirection.UP,ctx.world)))
            host.submit(SandboxCommandRequest(1L,ctx.world,host.generation,"/tp a annex 220 200"))
            host.advance(Step(0L,1.0,"sim-tick"))
            val units = ctx.observe().units.associateBy { it.unitId }
            for (id in listOf("a","b","c")) assertEquals("annex",units.getValue(id).worldId)
            assertEquals("b",units.getValue("c").carriedBy)
        }
    }

}
