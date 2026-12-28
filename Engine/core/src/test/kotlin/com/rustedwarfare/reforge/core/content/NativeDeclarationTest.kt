package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import kotlin.test.*
import java.io.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.replay.*

class NativeDeclarationTest : NativeModFixture() {
    private fun track(scene: Scenario, ticks: Int, command: ((SimulationContext) -> Unit)? = null, inspect: (SimulationContext,Int) -> Unit) {
        fun bytes(ctx: SimulationContext) = ByteArrayOutputStream().also {
            CheckpointWriter(DataOutputStream(it)).writeWorld(ctx)
        }.toByteArray()
        OfflineSandboxHost(scene).use { host ->
            val recorder = ReplayRecorder(host,ReplayIdentity("test","c".repeat(64),"map:test.map"),interval=3,seed=1L)
            command?.invoke(host.context)
            val frames = List(ticks) { tick ->
                host.advance(Step(tick.toLong(),1.0,"sim-tick"))
                recorder.committed()
                inspect(host.context,tick)
                bytes(host.context)
            }
            val restored = CheckpointReader(DataInputStream(frames.first().inputStream())).readWorld(scene.map,scene.unitDefinitions).context
            try {
                for (i in 1 until ticks) {
                    restored.advance(Step(i.toLong(),1.0,"sim-tick"))
                    assertContentEquals(frames[i],bytes(restored),"save $i")
                }
            } finally { restored.close() }
            ReplayDriver(ReplayTape.decode(recorder.snapshot().encode()),scene.map,scene.unitDefinitions,-1L).use { driver ->
                for ((i,frame) in frames.withIndex()) {
                    driver.advance()
                    assertContentEquals(frame,bytes(driver.host.context),"replay $i")
                }
            }
        }
    }

    @Test fun slavedWorkArmCanTurnAwayFromIdleOrFiringParent() = fixture {
        write("start.ini",unit("crane","isPickableStartingUnit:true\nisBuilder:true\nnanoRange:90") +
            "[movement]\nmovementType:LAND\nmoveSpeed:1\n[canBuild_outpost]\nname:yard\nforceNano:true\n" +
            "[attack]\ncanAttack:true\nmaxAttackRange:180\nturretTurnSpeed:5\nshootDelay:90\n" +
            "[turret_mount]\nx:0\ny:0\nprojectile:bolt\n" +
            "[turret_arm]\nx:0\ny:0\nattachedTo:mount\nslave:true\ncanShoot:false\nisMainNanoTurret:true\n" +
            "[turret_mirror]\nx:0\ny:0\nattachedTo:mount\nslave:true\ncanShoot:false\n" +
            "[projectile_bolt]\ndirectDamage:1\nlife:50\nspeed:4\n")
        write("yard.ini",unit("yard","isBuilding:true\nprice:10\nbuildSpeed:0.005") + "[movement]\nmovementType:NONE\n")
        val base = CombatTestContent.scenario()
        val defs = pack().units
        for (owner in listOf("p2","p1")) {
            val scene = base.copy(unitDefinitions=defs, units=listOf(
                UnitSpawn("a","p1","crane",Position(110.0,210.0),90.0),
                UnitSpawn("b",owner,"yard",Position(210.0,210.0),0.0)),
                economyContract=EconomyContract(mapOf("p1" to 1000L,"p2" to 0L)))
            track(scene,60,{ ctx ->
                assertIs<ActionResult.Accepted>(ctx.submit(BuildAction("site","p1","a","yard",Position(110.0,270.0),
                    "a".repeat(32),ctx.world)))
            }) { ctx,tick ->
                val worker = ctx.units.getValue("a")
                assertEquals(worker.requireNamedWeaponSlot("mount").turretHeading,worker.requireNamedWeaponSlot("mirror").turretHeading)
                if (tick == 39) assertEquals(UnitTaskKind.CONSTRUCT,worker.headTask?.kind)
                if (tick == 59) assertTrue(ctx.units.values.any { it.typeId=="yard" && it.unitId!="b" && it.constructionProgress>0f },
                    "No site while facing $owner, arm at "+worker.requireNamedWeaponSlot("arm").turretHeading)
            }
        }
    }

    @Test fun chainedNuclearLocksNeverStartOrBlockFollowingOrders() = fixture {
        write("start.ini",unit("ship","isPickableStartingUnit:true") +
            "[hiddenAction_init]\nautoTriggerOnEvent:created\nalsoQueueAction:charge,return\n" +
            "[hiddenAction_charge]\nisLockedIfGameModeNoNuke:true\nbuildSpeed:0.5\n" +
            "whenBuilding_temporarilyConvertTo:scope\nwhenBuilding_cannotMove:true\naddResources:ammo=4\n" +
            "[hiddenAction_return]\naddResources:ammo=1\n")
        write("scope.ini",unit("scope"))
        val base = CombatTestContent.scenario()
        for (enabled in listOf(false,true)) {
            val scene = base.copy(unitDefinitions=pack().units,nukesEnabled=enabled,units=base.units.map { it.copy(typeId="ship") })
            track(scene,5) { ctx,tick ->
                val state = ctx.currentStepState
                val a = state.units.getValue("a")
                assertEquals(if (enabled && tick == 1) "scope" else "ship",a.typeId)
                if (tick == 0) assertEquals(enabled,state.orderHolds(a,scene))
                if (tick == 4) {
                    assertEquals(if (enabled) 5.0 else 1.0,state.slots.overlay(a)?.progress?.ammo)
                    assertTrue(state.modBus!!.actors.getValue(a.worldId to a.unitId).queue.isEmpty())
                }
            }
        }
    }

    @Test fun placedUnitsDoNotFinishConstructionOrBecomeNeutralFromStayAlone() = fixture {
        write("base.ini",unit("gate","isPickableStartingUnit:true\ndieOnConstruct:true\nstayNeutral:true") +
            "[hiddenAction_notice]\nautoTriggerOnEvent:completeAndActive\naddResources:ammo=1\n")
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="gate") })
        track(scene,4) { ctx,_ ->
            val state = ctx.currentStepState
            val gate = state.units.getValue("a")
            assertEquals("p1",gate.ownerPlayerId)
            assertTrue(gate.alive)
            assertEquals(1.0,state.slots.overlay(gate)?.progress?.ammo)
        }
    }

    @Test fun searchesResetTheirAccumulatorBeforePerTargetCallbacks() = fixture {
        write("start.ini",unit("sensor","isPickableStartingUnit:true\n@memory count:number") +
            "[hiddenAction_scan]\nautoTrigger:true\nsetUnitMemory:count=0\ntakeResources_searchOnly:true\n" +
            "takeResources_includeUnitsWithinRange:500\ntakeResources_includeUnitsWithinRange_team:any\n" +
            "takeResources_triggerActionForEach:found\n[hiddenAction_found]\nsetUnitMemory:count=memory.count+1\n" +
            "[hiddenAction_read]\nautoTrigger:if memory.count>0\naddResources:ammo=1\n")
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="sensor") })
        track(scene,4) { ctx,_ ->
            val state = ctx.currentStepState
            val data = assertNotNull(state.slots.overlay(state.units.getValue("a")))
            assertEquals(UnitMemory.Number(1.0),data.memory["count"])
            assertEquals(1.0,data.progress.ammo)
        }
    }

    @Test fun constructionFinishedByActionDiesWithItsPayloadInTheSameTick() = fixture {
        write("start.ini",unit("ship","isPickableStartingUnit:true") +
            "[hiddenAction_init]\nautoTriggerOnEvent:created\nspawnUnits:seed\n")
        write("fruit.ini",unit("fruit"))
        val seed = unit("seed","dieOnConstruct:true\nautoTriggerCheckWhileNotBuilt:true\nunitsSpawnedOnDeath:fruit") +
            "[hiddenAction_init]\nautoTriggerOnEvent:created\nsetBuilt:0.2\n"
        val base = CombatTestContent.scenario()
        for (periodic in listOf(true,false)) {
            val trigger = if (periodic) "autoTrigger:if not self.completed\n" else ""
            write("seed.ini",seed+(if (periodic) "" else "alsoTriggerAction:finish\n") +
                "[hiddenAction_finish]\n${trigger}setBuilt:1\n")
            val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="ship") })
            track(scene,4) { ctx,tick ->
                val alive = ctx.currentStepState.units.values.filter { it.alive }
                val count = if (periodic && tick == 0) 2 else 0
                assertEquals(count,alive.count { it.typeId == "seed" },"seed $tick")
                assertEquals(2-count,alive.count { it.typeId == "fruit" },"fruit $tick")
            }
        }
    }

    @Test fun implicitTurretAndDeathFireKeepThePrimaryProjectileReachable() = fixture {
        val ship = unit("ship","isPickableStartingUnit:true")
        val loop = "[projectile_1]\nlife:4\nspawnProjectilesOnCreate:1*99999(recursionLimit=99999)\n"
        write("start.ini",ship+loop)
        assertTrue(report().issues.any { "Isolated" in it.reason })
        assertNotNull(report().content)
        write("start.ini",ship+loop+"[action_fire]\nfireTurretXAtGround:1\n")
        assertNull(report().content)
        write("start.ini",ship.replace("[graphics]","fireTurretXAtSelfOnDeath:1\n[graphics]")+loop)
        assertNull(report().content)
    }

    private fun java.nio.file.Path.beamScene(change: String, keep: Boolean = true): Scenario {
        write("start.ini",unit("ship","isPickableStartingUnit:true") +
            "[attack]\ncanAttack:true\ncanAttackLandUnits:true\nmaxAttackRange:160\nshootDelay:3\n" +
            "[turret_barrel]\nx:0\ny:0\nprojectile:bolt\nonShoot_triggerActions:boost\n" +
            "[hiddenAction_boost]\n$change\n[projectile_bolt]\nlife:12\ninstant:true\ninstantReuseLast:true\n" +
            "directDamage:10\nareaDamage:2\nareaRadius:12\nareaDamageNoFalloff:true\n" +
            "instantReuseLast_alsoChangeTurretAim:true\ninstantReuseLast_keepAreaDamageList:$keep\n")
        write("pod.ini",unit("pod"))
        val base = CombatTestContent.scenario()
        return base.copy(unitDefinitions=pack().units,units=listOf(base.units.first().copy(typeId="ship"),
            base.units[1].copy(typeId="pod",position=Position(174.0,210.0))))
    }

    @Test fun rearmedBeamUsesNewDamageAndRespectsPriorAreaHits() = fixture {
        for (keep in listOf(false,true)) {
            val scene = beamScene("setUnitStats:shootDamageMultiplier=2",keep)
            var id: Long? = null
            var offset: Position? = null
            track(scene,5) { ctx,tick ->
                val beam = ctx.currentStepState.projectiles.single()
                val a = ctx.units.getValue("a")
                if (tick == 0) {
                    id = beam.objectId
                    offset = beam.offset
                    assertNotEquals(Position(0.0,0.0),offset)
                }
                assertEquals(id,beam.objectId)
                if (tick == 1) assertEquals(offset,a.combat!!.offset)
                assertEquals(if (tick < 3) 10.0 else 20.0,beam.damage)
                assertEquals(if (tick < 3) 2f else 4f,beam.splash?.damage)
                assertEquals(if (keep) setOf("b") else emptySet(),beam.areaHits)
                assertEquals(if (tick < 3) 68.0 else if (keep) 48.0 else 44.0,ctx.units.getValue("b").health)
            }
        }
    }

    @Test fun beamSurvivesLossOfItsSourceMountAtTheLastMuzzle() = fixture {
        for (temporary in listOf(false,true)) {
            val change = if (temporary) "alsoQueueAction:swap\n[hiddenAction_swap]\nbuildSpeed:0.1\nwhenBuilding_temporarilyConvertTo:pod"
                else "convertTo:pod"
            val scene = beamScene(change)
            var origin: Position? = null
            track(scene,5) { ctx,tick ->
                val beam = ctx.currentStepState.projectiles.single()
                if (tick == 0) origin = beam.position
                if (tick > 0) assertEquals("pod",ctx.units.getValue("a").typeId)
                assertEquals(origin,beam.position)
                assertEquals(68.0,ctx.units.getValue("b").health)
            }
        }
    }

    @Test fun directedOrderWaitsForTheNamedGunToReachTheSelectedPoint() = fixture {
        for (reset in listOf(false,true)) {
            write("start.ini",unit("ship","isPickableStartingUnit:true") +
                "[attack]\ncanAttack:false\n[turret_base]\nx:0\ny:0\ncanShoot:false\n" +
                "[turret_arm]\nx:1\ny:0\nturnSpeed:30\ncanShoot:false\nshouldResetTurret:$reset\n" +
                "[action_aim]\nwhenBuilding_rotateTo:0\nwhenBuilding_rotateTo_rotateTurretX:arm\n" +
                "whenBuilding_rotateTo_waitTillRotated:true\nwhenBuilding_rotateTo_aimAtActionTarget:true\naddResources:ammo=1")
            val base = CombatTestContent.scenario()
            val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="ship") })
            track(scene,4,{ ctx ->
                assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("point","p1","a","aim",ctx.world,target=Position(110.0,270.0))))
            }) { ctx,tick ->
                val a = ctx.units.getValue("a")
                assertEquals(90.0,a.heading)
                assertEquals(90.0,a.requireNamedWeaponSlot("base").turretHeading)
                assertEquals(if (tick == 3 && reset) 150.0 else minOf(180.0,120.0+30*tick),a.requireNamedWeaponSlot("arm").turretHeading,1e-6)
                assertEquals(if (tick < 2) 0.0 else 1.0,ctx.currentStepState.slots.overlay(a)?.progress?.ammo ?: 0.0)
            }
        }
    }

    @Test fun transferMovesOneExistingPassengerAndPreservesBothManifests() = fixture {
        val start = unit("ship","isPickableStartingUnit:true\nmaxTransportingUnits:2") +
            "[hiddenAction_load]\nautoTriggerOnEvent:created\naddUnitsIntoTransport:crew*2\n" +
            "[hiddenAction_move]\nautoTrigger:if self.transportingCount==2\n" +
            "spawnUnits:pod(transportedUnitsToTransfer=1,addResources=setFlag:4-5)\n"
        write("start.ini",start)
        write("crew.ini",unit("crew")+"[movement]\nmovementType:LAND\nmoveSpeed:1")
        write("pod.ini",unit("pod","maxTransportingUnits:1"))
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="ship") })).use { host ->
            repeat(3) { host.advance(Step(it.toLong(),1.0,"sim-tick")) }
            val state = host.context.currentStepState
            val ship = state.units.getValue("a")
            val pod = state.units.values.single { it.typeId == "pod" && it.ownerPlayerId == ship.ownerPlayerId }
            assertEquals(48,state.slots.overlay(pod)?.progress?.flags)
            val crew = listOf(ship,pod).map { carrier ->
                state.units.getValue(carrier.transportState!!.passengerIds.single()).also {
                    assertEquals(carrier.unitId,it.carriedBy)
                }
            }
            assertNotEquals(crew.first().unitId,crew.last().unitId)
        }
        write("start.ini",start.replace("4-5","4-32"))
        assertNull(report().content)
    }

    @Test fun zeroSearchAndUnpairedConversionModifiersKeepTheRestOfTheAction() = fixture {
        val start = unit("probe","isPickableStartingUnit:true\n@memory Title:string") +
            "[global_resource_flux]\ndisplayName:Flux\n[hiddenAction_test]\n" +
            "autoTrigger:if self.resource(type='Flux',equalTo=0)\nconvertTo_keepCurrentTags:true\n" +
            "whenBuilding_temporarilyConvertTo_keepFields:moveSpeed\ntakeResources:hp=0\n" +
            "takeResources_searchOnly:true\ntakeResources_includeUnitsWithinRange:20\nsetUnitMemory:title='a'+'b'"
        write("start.ini",start)
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="probe") })).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val state = host.context.currentStepState
            assertTrue(state.slots.overlay(state.units.getValue("a"))!!.memory.containsKey("Title"))
        }
        write("start.ini",start.replace("hp=0","hp=1"))
        assertNull(report().content)
    }

    @Test fun zeroEnergyCapacityHasNoFractionToCarryIntoANewForm() = fixture {
        write("start.ini",unit("spent","isPickableStartingUnit:true\nenergyMax:0") +
            "[hiddenAction_shift]\nautoTriggerOnEvent:created\nconvertTo:charged\n")
        write("next.ini",unit("charged","energyMax:7"))
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="spent") })).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val current = host.context.currentStepState.units.getValue("a")
            assertEquals("charged",current.typeId)
            assertEquals(7f,current.energy)
        }
    }

    @Test fun meleeReclaimOffsetAndBuildRewardsKeepTheirSigns() = fixture {
        val start = unit("miner","isPickableStartingUnit:true\nisBuilder:true\ncanReclaimResources:true\n" +
            "nanoRangeForReclaimIsMelee:true\nnanoRangeForReclaim:-10\nenergyMax:5") +
            "[canBuild_x]\nname:post\naddResources:unsetFlag=1,energy=-2\n"
        write("start.ini",start)
        write("post.ini",unit("post","isBuilding:true\nprice:8\nbuildSpeed:1"))
        val miner = pack().units.getValue("miner")
        val settings = assertNotNull(miner.authoredMaintenance)
        assertEquals(20.0,settings.range(true,30.0,1.0))
        assertEquals(0.0,settings.range(true,4.0,1.0))
        assertEquals(mapOf("unsetFlag" to 1.0,"energy" to -2.0),miner.buildOptions.getValue("post").reward)
        write("start.ini",start.replace("unsetFlag=1","unsetFlag=32"))
        assertNull(report().content)
    }

    @Test fun zeroArcInstantShotsHaveNoBallisticFlight() = fixture {
        write("start.ini",unit("guard","isPickableStartingUnit:true") +
            "[attack]\ncanAttack:true\n[turret_1]\nx:0\ny:0\nprojectile:bolt\n" +
            "[projectile_bolt]\nlife:20\ninstant:true\nballistic:true\nballistic_height:0\ndirectDamage:4")
        val shot = pack().units.getValue("guard").combat!!.projectile
        assertTrue(shot.instant)
        assertNull(shot.ballistic)
    }

    @Test fun becomingAFactoryRegistersWorkAndLeavingItRefundsReservedResources() = fixture {
        write("start.ini",unit("site","isPickableStartingUnit:true\nisBuilding:true") +
            "[hiddenAction_deploy]\nautoTriggerOnEvent:created\nconvertTo:mill\n")
        write("mill.ini",unit("mill","isBuilding:true") +
            "[global_resource_ore]\ndisplayName:Ore\ninitialValue:12\n[canBuild_1]\nname:cart\n" +
            "[hiddenAction_fold]\nautoTrigger:if self.queueSize>0\nconvertTo:site\n")
        write("cart.ini",unit("cart","price:ore=3,credits=15\nbuildSpeed:0.01") +
            "[movement]\nmovementType:LAND\nmoveSpeed:1")
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,economyContract=EconomyContract(mapOf("p1" to 100L,"p2" to 100L)),
            units=base.units.map { it.copy(typeId="site") })
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            ctx.advance(Step(0,1.0,"sim-tick"))
            assertTrue(ctx.currentStepState.productionLedger!!.isActive("a"))
            assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("first","p1","a","cart","b".repeat(32),ctx.world)))
            assertEquals(9.0,ctx.currentStepState.global("p1","ore"))
            ctx.advance(Step(1,1.0,"sim-tick"))
            assertEquals("site",ctx.currentStepState.units.getValue("a").typeId)
            assertFalse(ctx.currentStepState.productionLedger!!.isActive("a"))
            assertEquals(12.0,ctx.currentStepState.global("p1","ore"))
            assertEquals(100L,ctx.currentStepState.productionLedger!!.balances["p1"])
        } finally { ctx.close() }
    }

    @Test fun nativeMountAdmissionAndLoadingUseTheSameFinalSelection() = fixture {
        val carrier = this
        val mount = "[attachment_pod]\nx:2\ny:0\nonCreateSpawnUnitOf:pod\n"
        write("start.ini",unit("ship","isPickableStartingUnit:true")+mount)
        assertNull(report().content)
        assertIs<ContentResult.Failure>(ContentLoader.loadContentPacks(listOf(this)))
        fun compare(paths: List<java.nio.file.Path>): LoadedContentSet {
            val inspected = assertNotNull(ContentLoader.diagnoseContentPacks(paths).content)
            val result = ContentLoader.loadContentPacks(paths)
            val loaded = assertIs<ContentResult.Success<LoadedContentSet>>(result,result.toString()).value
            assertEquals(inspected.units.keys,loaded.units.keys)
            assertEquals(inspected.packages.flatMap { it.degradation },loaded.packages.flatMap { it.degradation })
            return loaded
        }
        fixture {
            write("mod-info.txt","[mod]\ntitle: Equipment")
            write("start.ini",unit("pod"))
            for (paths in listOf(listOf(carrier,this),listOf(this,carrier))) {
                assertEquals(setOf("pod","ship"),compare(paths).units.keys)
            }
        }
        write("start.ini",unit("ship","isPickableStartingUnit:true"))
        write("isolated.ini",unit("unlinked")+mount)
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,report().compatibility)
        assertEquals(setOf("ship"),compare(listOf(this)).units.keys)
    }

    @Test fun nativeScoreThresholdWaitsForCountsAndKeepsOtherArithmeticStrict() = fixture {
        val start = unit("judge","isPickableStartingUnit:true\n@memory teams:number\nautoTriggerCooldownTime:5") +
            "[resource_score]\ndisplayName:Points\ninitialValue:8\n[resource_players]\ndisplayName:Players\n" +
            "[hiddenAction_win]\nautoTrigger:if rnd(1,10)>=1 and not self.hasFlag(id=2) and self.resource.score>3*self.resource.players/memory.teams\n" +
            "addResources:ammo=1\n[hiddenAction_count]\nautoTrigger:if memory.teams==0\nsetUnitMemory:teams=2\naddResources:players=4\n"
        write("start.ini",start)
        val base = CombatTestContent.scenario()
        fun scene() = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="judge") })
        track(scene(),7) { ctx,tick ->
            val state = ctx.currentStepState
            val data = state.slots.overlay(state.units.getValue("a"))
            assertEquals(if (tick < 5) 0.0 else 1.0,data?.progress?.ammo ?: 0.0)
        }
        assertTrue(report().issues.any { it.field=="autoTrigger" && "threshold" in it.reason })
        write("start.ini",start.replace("3*self.resource.players","3*memory.teams"))
        OfflineSandboxHost(scene()).use { host ->
            assertFailsWith<ModExecutionFailure> { host.advance(Step(0,1.0,"sim-tick")) }
        }
    }

    @Test fun scoreThresholdDoesNotMaskForeignCountsOrBalances() = fixture {
        val config = unit("judge","isPickableStartingUnit:true\n@memory teams:number") +
            "[global_resource_score]\ndisplayName:Points\n[resource_players]\ndisplayName:Players\n" +
            "[hiddenAction_win]\nautoTrigger:if self.resource.score>3*self.resource.players/memory.teams\naddResources:ammo=1\n"
        fun flagged(text: String): Boolean {
            write("start.ini",text)
            val audit = report()
            assertNotNull(audit.content,audit.issues.toString())
            return audit.issues.any { it.field=="autoTrigger" && "threshold" in it.reason }
        }
        assertTrue(flagged(config))
        for (field in listOf("credits","score")) assertFalse(flagged(config.replace("resource.players","resource.$field")))
        assertFalse(flagged(config.replace("self.resource.players","parent.self.resource.players")))
        assertTrue(flagged(config.replace("if self.resource.","if rnd(0,1)>0 and self.resource.")))
    }

    @Test fun guardedTeamRatiosDoNotRunBeforeTheModeIsEnabled() = fixture {
        val start = unit("judge","isPickableStartingUnit:true\n@memory total:number\n@memory teams:number") +
            "[hiddenAction_score]\nautoTrigger:if 10*memory.total/memory.teams>0 and self.globalTeamTags(includes='match')\naddResources:ammo=1"
        val base = CombatTestContent.scenario()
        fun scene() = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="judge") })
        write("start.ini",start)
        OfflineSandboxHost(scene()).use { it.advance(Step(0,1.0,"sim-tick")) }
        write("start.ini",start.replace("and self.global","and not self.global"))
        OfflineSandboxHost(scene()).use { host ->
            assertFailsWith<ModExecutionFailure> { host.advance(Step(0,1.0,"sim-tick")) }
        }
    }

    @Test fun nativeLogicAliasesAndZeroVolleyPreserveNonShootingEffects() = fixture {
        val start = unit("judge","isPickableStartingUnit:true\n@memory n:number") +
            "[global_resource_coin]\ndisplayName:Coin\ndisplayColor:yellow\n" +
            "[attack]\ncanAttack:false\n[projectile_1]\nlife:4\n[hiddenAction_watch]\n" +
            "autoTrigger:if self.noUnitInTeam(withTag='enemy') and self.builtAmount()>=1 and self.z==0\n" +
            "buildSpeed:-1\nfireTurretXAtGround:1\nfireTurretXAtGround_count:0\nfireTurretXAtGround_withOffset:0,2\n" +
            "setUnitMemory:n=thisActionIndex+3"
        write("start.ini",start)
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="judge") })).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val state = host.context.currentStepState
            assertTrue(state.projectiles.isEmpty())
            assertEquals(UnitMemory.Number(3.0),state.slots.overlay(state.units.getValue("a"))?.memory?.get("n"))
        }
    }

    @Test fun streamedUnitPricePausesWithoutDebitingAndRefundsOnlyEarnedProgress() = fixture {
        write("start.ini",unit("yard","isPickableStartingUnit:true\nisBuilding:true") +
            "[global_resource_stone]\ndisplayName:Stone\ninitialValue:3\n[canBuild_1]\nname:craft\n")
        val start = unit("craft","price:stone=8,credits=20\nswitchPriceWithStreamingCost:true\nbuildSpeed:0.25") +
            "[movement]\nmovementType:LAND\nmoveSpeed:1"
        write("craft.ini",start)
        val defs = assertNotNull(report().content).units
        assertEquals(mapOf("credits" to 20.0,"stone" to 8.0),defs.getValue("craft").streamPrice)
        assertNull(defs.getValue("yard").buildOptions.getValue("craft").price)
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=defs,economyContract=EconomyContract(mapOf("p1" to 100L,"p2" to 0L)),
            units=base.units.map { it.copy(typeId="yard") })
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val startOrder = ProduceAction("first","p1","a","craft","c".repeat(32),ctx.world)
            val result = ctx.submit(startOrder)
            assertIs<ActionResult.Accepted>(result,result.toString())
            repeat(2) { ctx.advance(Step(it.toLong(),1.0,"sim-tick")) }
            val state = ctx.currentStepState
            assertEquals(1.0,state.global("p1","stone"))
            assertEquals(95L,state.productionLedger!!.balances["p1"])
            assertEquals(.25f,state.productionLedger!!.queue("a").single().progress)
            assertIs<ActionResult.Accepted>(ctx.submit(CancelProductionAction("cancel","p1","a","craft",ctx.world)))
            assertEquals(3.0,ctx.currentStepState.global("p1","stone"))
            assertEquals(100L,ctx.currentStepState.productionLedger!!.balances["p1"])
        } finally { ctx.close() }
        write("craft.ini",start.replace("stone=8","missing=8"))
        assertNull(report().content)
    }

    @Test fun temporaryFormFiltersOnlyWhileActiveAndRestoresThePriorPatch() = fixture {
        val start = unit("ship","isPickableStartingUnit:true") +
            "[action_aim]\nbuildSpeed:20s\nwhenBuilding_temporarilyConvertTo:scope\n" +
            "whenBuilding_temporarilyConvertTo_keepFields:maxHp,moveSpeed\n"
        write("start.ini",start)
        write("scope.ini",unit("scope"))
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="ship") })
        OfflineSandboxHost(scene).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val state = host.context.currentStepState
            val a = state.units.getValue("a")
            val patch = StatPatch(maxHp=300.0,armour=25.0,speed=1.5)
            val data = state.slots.edit(a)
            data.patch("action",patch)
            val action = a.definition.modActions!!.actions.getValue("aim")
            val order = UnitAction("deploy","p1","a","aim",host.context.world)
            assertTrue(state.modBus!!.request(state,scene,a,action,order))
            assertEquals(patch.copy(armour=null),data.stats)
            assertTrue(state.modBus!!.request(state,scene,a,action,order.copy(cancelQueued=true)))
            assertEquals(patch,data.stats)
        }
        write("start.ini",start.replace("maxHp,moveSpeed","bogus"))
        assertNull(report().content)
    }

    @Test fun emptyFootprintAndInterceptionLifetimeAreExplicit() = fixture {
        write("start.ini",unit("farm","isPickableStartingUnit:true\nallowCaptureWhenNeutralByAI:true\nisBuilding:true\nfootprint:1,1,-1,-1") +
            "[projectile_1]\nlife:1\ninstant:true\ninterceptProjectile_removeTargetLifeOnly:true")
        val farm = pack().units.getValue("farm")
        assertNotNull(farm.projectileTable.getValue("1").damageModifiers.effects)
        assertTrue(report().issues.any { it.field == "footprint" })
    }

    @Test fun dynamicTurretParentsAndGuiBuildTargetsUseResolvedDeclarations() = fixture {
        val start = unit("sloop","isPickableStartingUnit:true") +
            "[attack]\ncanAttack:true\n[turret_1]\nx:3\ny:0\n[turret_aux]\n@define idx:0\ncopyFrom:\${idx+1}\n" +
            "[action_place]\nguiBuildUnit:scout\nalsoQueueAction:launch\n[hiddenAction_launch]\nproduceUnits:scout\n"
        write("start.ini",start)
        write("scout.ini",unit("scout"))
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="sloop") })
        val ship = scene.unitDefinitions.getValue("sloop")
        assertEquals(2,ship.combat!!.namedWeapons!!.ordered.size)
        val action = ship.modActions!!.actions.getValue("place")
        OfflineSandboxHost(scene).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val state = host.context.currentStepState
            val a = state.units.getValue("a")
            assertFalse(state.modBus!!.request(state,scene,a,action,UnitAction("place","p1","a","place",host.context.world)))
            assertTrue(state.modBus!!.request(state,scene,a,action,UnitAction("place","p1","a","place",host.context.world,target=Position(175.0,180.0))))
        }
        for (bad in listOf(start.replace("idx+1","idx+2"),start.replace("guiBuildUnit:scout","guiBuildUnit:missing"),
            start.replace("guiBuildUnit:scout","guiBuildUnit:scout\nconvertTo:scout"))) {
            write("start.ini",bad)
            assertNull(report().content)
        }
    }

    @Test fun replacementIncomeBuildingPreservesCoreUpgradeGeometryAndValueChecks() = fixture {
        val core = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val source = unit("extractorT3","overrideAndReplace:extractorT3\nprice:6100\ntechLevel:2\nisBuilding:true\n" +
            "buildSpeed:0.001\nplaceOnlyOnResPool:true\ngeneration_resources:credits=20\nisPickableStartingUnit:true")
            .replace("radius: 7","radius: 18") + "[movement]\nmovementType:NONE\nmoveAccelerationSpeed:0.01\n"
        fun checkUpgrade(text: String): SimulationError? {
            write("start.ini",text)
            val report = ContentLoader.diagnoseContentPacks(listOf(core.manifest,this))
            val types = assertNotNull(report.content,report.issues.toString()).units
            val target = types.getValue("extractorT3")
            if (text == source) {
                val prev = types.getValue("extractorT2")
                assertEquals(prev.building!!.anchor,target.building!!.anchor)
                assertEquals(prev.building.footprint,target.building.footprint)
                assertEquals(prev.building.placementFootprint,target.building.placementFootprint)
                assertEquals(prev.building.foundationMovementType,target.building.foundationMovementType)
                assertTrue(ContentSetValidator.economicUpgradeEligible(target))
                assertTrue(ContentSetValidator.compatibleIncomeMotion(prev,target),"${prev.movement} to ${target.movement}")
            }
            val base = CombatTestContent.scenario()
            val scenario = base.copy(unitDefinitions=types,economyContract=EconomyContract(mapOf("p1" to 10000L,"p2" to 0L)))
            return com.rustedwarfare.reforge.core.sim.economy.OrdinaryUpgrades.validate(scenario)
        }
        assertNull(checkUpgrade(source))
        assertNotNull(checkUpgrade(source.replace("price:6100","price:20000")))
        assertNotNull(checkUpgrade(source.replace("radius: 18","radius: 28")))
    }

    @Test fun coreInsectLineRequiresAForwardReferenceAndAnEnabledCore() = fixture {
        val core = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val inputs = listOf(core.manifest,this)
        val source = unit("hatchery","isPickableStartingUnit:true\nisBuilding:true") +
            "[canBuild_1]\nname:bugMeleeSmall,ladybug,bugFly,bugNest\n"
        write("start.ini",source)
        assertNull(report().content)
        val loaded = ContentLoader.diagnoseContentPacks(inputs)
        val defs = assertNotNull(loaded.content,loaded.issues.filter { it.severity == PackSeverity.ERROR }.toString()).units
        assertEquals(15.0,defs.getValue("bugMeleeSmall").combat!!.projectile.directDamage)
        assertEquals(400L,defs.getValue("ladybug").build!!.price)
        assertTrue(defs.getValue("bugNest").production!!.unitTypeIds.contains("bugSpore"))
        assertTrue(defs.getValue("bugFly").canConstruct(defs.getValue("bugExtractor")))
        assertTrue(defs.getValue("bugExtractor").building!!.requiresResourcePool)
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,loaded.compatibility)
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=defs,economyContract=EconomyContract(mapOf("p1" to 600L,"p2" to 600L)),
            units=base.units.map { it.copy(typeId="bugSpore") })
        OfflineSandboxHost(scene).use { it.advance(Step(0,1.0,"sim-tick")) }
        write("start.ini",unit("crew","isPickableStartingUnit:true\nprice:2\nbuildSpeed:1\nbuiltFrom_1_name:bugNest"))
        val reverse = ContentLoader.diagnoseContentPacks(inputs)
        assertFalse("bugNest" in assertNotNull(reverse.content).units)
        write("start.ini",source.replace("ladybug","unknownProduct"))
        assertNull(ContentLoader.diagnoseContentPacks(inputs).content)
    }

    @Test fun externallyEnabledCoreResolvesLegacySpellingsWithoutHidingMissingProducts() = fixture {
        val core = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val start = unit("shipyard","isPickableStartingUnit:true\nisBuilding:true") +
            "[canBuild_a]\nname:tank,repairBay\n"
        write("start.ini",start)
        assertNull(report().content)
        for (inputs in listOf(listOf(this,core.manifest),listOf(core.manifest,this))) {
            val loaded = ContentLoader.diagnoseContentPacks(inputs)
            val yard = assertNotNull(loaded.content,loaded.issues.filter { it.severity == PackSeverity.ERROR }.toString()).units.getValue("shipyard")
            assertEquals(listOf("c_tank"),yard.production!!.unitTypeIds)
            assertEquals(listOf("repairbay"),yard.builder!!.buildingTypeIds)
        }
        write("start.ini",start.replace("repairBay","missing"))
        assertNull(ContentLoader.diagnoseContentPacks(listOf(this,core.manifest)).content)
    }

    @Test fun scriptedDefaultTurretRequiresARealProjectileAndKeepsAttackDisabled() = fixture {
        val start = unit("ship","isPickableStartingUnit：true") +
            "[attack]\ncanAttack:false\n[projectile_1]\nlife:20\ndirectDamage:5\n" +
            "[hiddenAction_fire]\nfireTurretXAtGround:1\nfireTurretXAtGround_withOffset:0,0"
        write("start.ini",start)
        assertFalse(pack().units.getValue("ship").combat!!.namedWeapons!!.ordered.single().canShoot)
        write("start.ini",start.replace("Ground:1","Ground:2"))
        assertNull(report().content)
    }

    @Test fun scriptedCargoAndMountFlagsAreValidatedAtBirth() = fixture {
        val start = unit("ship","isPickableStartingUnit:true\nmaxTransportingUnits:2") +
            "[attachment_a]\nonCreateSpawnUnitOf:module(addResources=setFlag=5)\n" +
            "[hiddenAction_load]\nautoTriggerOnEvent:created\naddUnitsIntoTransport:module\n"
        write("start.ini",start)
        write("module.ini",unit("module","isBuilding:true"))
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="ship") })).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val state = host.context.currentStepState
            val ship = state.units.getValue("a")
            assertEquals(32,state.slots.overlay(state.units.getValue(ship.attachmentIds.getValue(1)))!!.progress.flags)
            assertEquals("module",state.units.getValue(ship.transportState!!.passengerIds.single()).typeId)
        }
        write("start.ini",start.replace("setFlag=5","setFlag=32"))
        assertNull(report().content)
    }

    @Test fun stationaryAirBuildingsKeepFlightHeightWithoutTranslation() = fixture {
        write("start.ini",unit("tower","isPickableStartingUnit:true\nisBuilding:true\nprice:50") +
            "[movement]\nmovementType:AIR\ntargetHeight:-1\nmoveSpeed:5")
        val defs = pack().units
        val tower = defs.getValue("tower")
        assertEquals(0.0,tower.movement.moveSpeed)
        assertEquals(-1.0,tower.movement.flight?.targetHeight)
        assertEquals(1f,tower.siteConstruction?.rate)
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=defs, economyContract=EconomyContract(mapOf("p1" to 100L,"p2" to 0L)),
            units=base.units.map { it.copy(typeId="tower") })).use {
            it.advance(Step(0,1.0,"sim-tick"))
        }
    }

    @Test fun nativeArtilleryCanArcTowardGroundAndDeclareSignedPenetration() = fixture {
        val start = unit("gun","isPickableStartingUnit:true\nsimilarResourcesHaveTag:ore,stone") +
            "\"\"\"\n[hiddenAction_disabled]\nunknown:true\"\"\"\n" +
            "[hiddenAction_hit]\nautoTriggerOnEvent:tookDamage()\nconvertTo:none\naddResources:credits=1\n" +
            "[attack]\ncanAttack:true\nattackMovement:bomber\n[turret_front]\nx:0\ny:0\nprojectile:bolt\nenergyUsage:1\n" +
            "[projectile_bolt]\nlife:150\nspeed:4\ntargetGround:true\nareaDamage:20\nareaRadius:8\nballistic:true\narmourIgnoreAmount:-10"
        write("start.ini",start)
        val defs = pack().units
        val gun = defs.getValue("gun")
        assertEquals(setOf("ore","stone"),gun.rules!!.balances.similarTags)
        assertEquals(0f,gun.energy!!.maximum)
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=defs,units=base.units.map { it.copy(typeId="gun") })).use {
            it.advance(Step(0,1.0,"sim-tick"))
        }
        write("start.ini",start.replace("tookDamage()","tookDamage(madeUp=1)"))
        assertNull(report().content)
    }

    @Test fun signedFlightAndLimitedSplitsUseFiniteVectorsAndCountSuccessfulLaunches() = fixture {
        val start = unit("flagship","isPickableStartingUnit:true") +
            "[movement]\nmovementType:AIR\nmoveSpeed:-4\nmoveIgnoringBody:true\nmoveAccelerationSpeed:1\n" +
            "[attack]\ncanAttack:true\n[turret_front]\nx:0\ny:0\nprojectile:bolt\nresourceUsage:setFlag=1-2\n" +
            "recoilOffset:-1\nrecoilOutTime:-3\n[projectile_bolt]\nlife:5\n" +
            "spawnProjectilesOnCreate:ash*36(maxSpawnLimit=2,recursionLimit=99999,offsetRandomY=5,offsetRandomY=3)\n" +
            "[projectile_ash]\nlife:4\npushForce:Infinity"
        write("start.ini",start)
        val defs = pack().units
        val ship = defs.getValue("flagship")
        assertEquals(4.0,ship.movement.moveSpeed)
        assertTrue(com.rustedwarfare.reforge.core.sim.units.FlightMotion.velocity(ship.movement,Position(0.0,0.0),
            Position(1.0,0.0),1.0,1.0).x < 0)
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=defs,units=base.units.map { it.copy(typeId="flagship") })).use { host ->
            val state = host.context.currentStepState
            val a = state.units.getValue("a")
            host.context.combat.fireAtPoint(a,"front",null,a.position)
            assertEquals(3,state.projectiles.size)
            assertEquals(6.0,ship.combat!!.namedWeapons!!.ordered.single().firing!!.cost["@setFlag"])
        }
        for (bad in listOf("setFlag=1-32","setFlag=2-1")) {
            write("start.ini",start.replace("setFlag=1-2",bad))
            assertNull(report().content)
        }
        write("start.ini",start.replace("ash*36","bolt*36"))
        assertNull(report().content)
    }

    @Test fun passengerFlagsAreGrantedOnlyOnBoarding() = fixture {
        val start = unit("flagship","isPickableStartingUnit:true\nmaxTransportingUnits:1") +
            "[hiddenAction_load]\nautoTriggerOnEvent:created\naddUnitsIntoTransport:crew*2(addResources=setFlag=31)\n"
        write("start.ini",start)
        write("crew.ini",unit("crew")+"[movement]\nmovementType:LAND\nmoveSpeed:1")
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val state = host.context.currentStepState
            val carrier = state.units.getValue("a")
            val child = state.units.getValue(carrier.transportState!!.passengerIds.single())
            assertEquals(Int.MIN_VALUE,state.slots.overlay(child)?.progress?.flags)
            assertEquals(0,state.slots.overlay(carrier)?.progress?.flags ?: 0)
        }
        write("start.ini",start.replace("setFlag","unknown"))
        assertNull(report().content)
    }

    @Test fun utilityWeaponsAndMaintenanceButtonsAreNotBuildTargets() = fixture {
        val source = unit("flagship","isPickableStartingUnit:true\nisBuilder:true\ncanRepairUnits:true\ncanReclaimResources:true") +
            "[canBuild_a]\nname:repair,reclaim\nisVisible:false\n[attack]\ncanAttack:false\n" +
            "[turret_Aux]\nx:0\ny:0\nprojectile:round\n[projectile_round]\nlife:3\npushVelocity:Infinity\n" +
            "[hiddenAction_fire]\nfireTurretXAtGround:aux\nfireTurretXAtGround_withOffset:0,1\n"
        write("start.ini",source)
        val ship = pack().units.getValue("flagship")
        assertTrue(ship.builder!!.buildingTypeIds.isEmpty())
        assertFalse(ship.combat!!.namedWeapons!!.ordered.single().canShoot)
        write("start.ini",source.replace("Ground:aux","Ground:missing"))
        assertNull(report().content)
        write("start.ini",source.replace("repair,reclaim","unknown"))
        assertNull(report().content)
    }

    @Test fun ordinaryNativeAircraftCanFireWithoutSliding() = fixture {
        val source = unit("flagship","isPickableStartingUnit:true") +
            "[movement]\nmovementType:AIR\nmoveSpeed:2\nmoveSlidingMode:false\n" +
            "[attack]\ncanAttack:true\n[turret_1]\nx:0\ny:0\n"
        write("start.ini",source)
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })).use {
            it.advance(Step(0,1.0,"sim-tick"))
        }
    }

    @Test fun mixedProductionAndSiteListsResolveAliasesAndOverrideNames() = fixture {
        val yard = unit("yard","isPickableStartingUnit:true\nisBuilding:true\nisBuilder:true\nnanoRange:40\ncanRepairUnits:true") +
            "[canBuild_0]\nname:seTRally,scout,oldPost\n"
        write("start.ini",yard)
        write("post.ini",unit("post","overrideAndReplace:oldPost\nprice:30\nbuildSpeed:1\nisBuilding:true"))
        write("plane.ini",unit("scout","price:20\nbuildSpeed:1\naltNames:fly")+"[movement]\nmovementType:AIR")
        val defs = pack().units
        val root = defs.getValue("yard")
        assertEquals(listOf("scout"),root.production!!.unitTypeIds)
        assertEquals(listOf("post"),root.builder!!.buildingTypeIds)
        assertTrue(root.canConstruct(defs.getValue("post")))
        write("start.ini",yard.replace("oldPost","missing"))
        assertNull(report().content)
    }

    @Test fun attachedBuildingsDoNotReserveTerrainAndOrdinaryChildrenCanSelfBuild() = fixture {
        val carrier = unit("flagship","isPickableStartingUnit:true") +
            "[attachment_left]\nonCreateSpawnUnitOf:post\n[attachment_right]\nonCreateSpawnUnitOf:chip\n"
        write("start.ini",carrier)
        write("post.ini",unit("post","isBuilding:true"))
        write("chip.ini",unit("chip","isUnselectable:true\nselfBuildRate:0.25"))
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })).use { host ->
            val state = host.context.currentStepState
            val children = state.units.getValue("a").attachmentIds
            assertEquals(2,children.size)
            val chip = state.units.getValue(children.getValue(2))
            chip.constructionProgress = 0.25f
            host.advance(Step(0,1.0,"sim-tick"))
            assertEquals(0.5f,host.context.currentStepState.units.getValue(chip.unitId).constructionProgress)
        }
    }

    @Test fun unresolvedReverseProducersWarnPerEdgeWithoutRemovingProducts() = fixture {
        write("start.ini",unit("yard","isBuilding:true\nisPickableStartingUnit:true"))
        val child = unit("scout","price:5\nbuildSpeed:1\nbuiltFrom_1_name:yard,externalA\nbuiltFrom_2_name:externalB") +
            "[movement]\nmovementType:LAND\n"
        write("scout.ini",child)
        val result = report()
        val defs = assertNotNull(result.content,result.issues.toString()).units
        assertEquals(listOf("scout"),defs.getValue("yard").production!!.unitTypeIds)
        assertEquals(2,result.issues.count { it.severity == PackSeverity.WARNING && "external" in it.reason })
        write("start.ini",unit("yard","isBuilding:true\nisPickableStartingUnit:true\ncanBuild_1_name:externalA"))
        assertNull(report().content)
        write("start.ini",unit("yard","isBuilding:true\nisPickableStartingUnit:true"))
        write("scout.ini",child.replace("builtFrom_2_name","builtFrom_2_unknown:1\nbuiltFrom_2_name"))
        assertNull(report().content)
    }

    @Test fun proseInModDescriptionAndSongFlagsPreserveStrictFieldValidation() = fixture {
        val info = "[mod]\ntitle: Voyage\ndescription: A story\n\nA long trip at dawn\n- Land at the dock\n" +
            "Credits and notices:\nArtist: Blue\nminVersion:1.1\nminVersion:1.2\n[music]\naddToNormalPlaylist:true"
        write("mod-info.txt",info)
        java.nio.file.Files.createDirectory(resolve("levels"))
        write("levels/bay.tmx","<map/>")
        val meta = pack().modInfo!!
        assertEquals("1.2",meta.minVersion)
        assertEquals("bay.tmx",meta.maps.single().fileName.toString())
        assertTrue(meta.description!!.contains("Land at the dock"))
        for (bad in listOf(info.replace("true","maybe"),info.replace("Artist: Blue","unknownFlag: true"),
                info.replace("minVersion:1.1","title: duplicate"))) {
            write("mod-info.txt",bad)
            assertNull(report().content)
        }
    }

    @Test fun scopedCommentAndResourceCopyAreTypedAndApplied() = fixture {
        val start = unit("flagship","isPickableStartingUnit:true") +
            "[resource_stock]\ninitialValue:12\n[resource_limit]\ninitialValue:8\n" +
            "[hiddenAction_trim]\nautoTrigger:if self.isResourceLargerThan(source='stock',compareTarget='limit',byMoreThan=-1)\n" +
            "resourceAmount:stock\nresourceAmount_setValue:1\nresourceAmount_addOtherResource:limit\n" +
            "\"\"\"\n[decal_removed]\nimage:missing.png\n\"\"\"\n"
        write("start.ini",start)
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })).use {
            it.advance(Step(0,1.0,"sim-tick"))
            val state = it.context.currentStepState
            assertEquals(9.0,state.balance(state.units.getValue("a"),"stock"))
        }
        write("start.ini",start.dropLast(2))
        assertNull(report().content)
        write("start.ini",start.replace("Resource:limit","Resource:unknown"))
        assertNull(report().content)
    }

    @Test fun resourceLabelsAreResolvedWithoutChangingBalanceRules() = fixture {
        val start = unit("flagship","isPickableStartingUnit:true\ngeneration_resources:Ore=4\ngeneration_delay:1") +
            "[global_resource_ore]\nhidden:true\n"
        val site = unit("site","") +
            "[global_resource_ore]\npriority:2\ndisplayName:Metal\n"
        write("start.ini",start)
        write("site.ini",site)
        val audit = report()
        assertNotNull(audit.content,audit.issues.toString())
        assertTrue(audit.issues.any { "global_resource_ore" == it.section && it.severity == PackSeverity.WARNING })
        val defs = pack().units
        assertEquals("Metal",globalResources(defs.values).getValue("ore").displayName)
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=defs,units=base.units.map { it.copy(typeId="flagship") })).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val state = host.context.currentStepState
            assertEquals(4.0,state.balance(state.units.getValue("a"),"ore"))
        }
        write("site.ini",site+"maxValue:40")
        assertNull(report().content)
        write("site.ini",site)
        write("start.ini",start.replace("Ore=","Oil="))
        assertNull(report().content)
    }

    @Test fun shieldDrainStopsAtZeroAndDormantOptionsStillValidate() = fixture {
        val source = unit("flagship","isPickableStartingUnit:true\nmaxShield:1\nshieldRegen:-2")
        write("start.ini",source)
        val base = CombatTestContent.scenario()
        OfflineSandboxHost(base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            assertEquals(0f,host.context.currentStepState.units.getValue("a").shield)
        }
        val dormant = source.replace("maxShield:1","transportUnitsBlockOtherTransports:false")
        write("start.ini",dormant)
        assertNull(pack().units.getValue("flagship").shield)
        write("start.ini",dormant.replace("false","maybe"))
        assertNull(report().content)
        write("start.ini",dormant.replace("-2","NaN"))
        assertNull(report().content)
    }

    @Test fun internalEventNamesCannotReplacePublicCommandsAndLoopsExposeTheirIndex() = fixture {
        val source = unit("flagship","isPickableStartingUnit:true\n@memory tally:number") +
            "[attack]\ncanAttack:true\nshootDamageMultiplier:3\n[turret_front]\nx:0\ny:0\nonShoot_triggerActions:Save\n" +
            "[hiddenAction_]\n[hiddenAction_save]\nautoTriggerOnEvent:created\nalsoTriggerAction:tick\nalsoTriggerActionRepeat:3\n" +
            "[action_save]\naddResources:ammo=9\n[hiddenAction_tick]\nsetUnitMemory:tally+=index\n"
        write("start.ini",source)
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })
        val ship = scene.unitDefinitions.getValue("flagship")
        assertFalse(ship.modActions!!.actions.getValue("save").hidden)
        assertEquals(listOf("save"),ship.combat!!.namedWeapons!!.ordered.single().firing?.actions)
        assertEquals(10.0,ship.projectileTable.getValue("1").directDamage)
        OfflineSandboxHost(scene).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val state = host.context.currentStepState
            val a = state.units.getValue("a")
            assertEquals(UnitMemory.Number(3.0),state.slots.overlay(a)?.memory?.get("tally"))
            host.context.combat.fireAtPoint(a,"front",null,a.position)
            assertEquals(30.0,state.projectiles.last().damage)
        }
        val typed = source.replace("x:0","projectile:dart\nx:0") + "[projectile_Dart]\nlife:4"
        write("start.ini",typed)
        assertEquals("Dart",pack().units.getValue("flagship").combat!!.namedWeapons!!.ordered.single().projectileName)
        write("start.ini",typed.replace("projectile:dart","projectile:absent"))
        assertNull(report().content)
    }

    @Test fun optionalArtworkAndBoundedTrailerPreserveStrictReferences() = fixture {
        sprite("jpg")
        val file = resolve("unit.png")
        val photo = java.nio.file.Files.readAllBytes(file)
        val trailer = photo + byteArrayOf(3,4)
        java.nio.file.Files.write(file,trailer)
        assertFailsWith<IllegalArgumentException> { PngImages.inspect(trailer) }
        val source = unit("flagship","isPickableStartingUnit:true") +
            "image_wreak:\n[attack]\ncanAttack:true\n[turret_left]\nx:0\ny:0\nimage:CORE:turrets/turret_top_l2.png\n" +
            "[projectile_1]\nlife:10\n[action_hello]\niconImage:\naddResources:ammo=1\n[decal_hidden]\nimage:NONE\n"
        write("start.ini",source)
        val audit = report()
        assertNotNull(audit.content,audit.issues.toString())
        assertTrue(audit.issues.any { "JPEG" in it.reason })
        assertTrue(audit.issues.any { it.section == "turret_left" && it.field == "image" })
        write("start.ini",source.replace("turret_top_l2","undeclared"))
        assertNull(report().content)
        write("start.ini",source)
        java.nio.file.Files.write(file,photo.copyOf(photo.size-2))
        assertNull(report().content)
    }

    @Test fun comparisonChainsReadAdjacentValuesAndArrayKeysMayContainComparisons() = fixture {
        val start = unit("flagship","isPickableStartingUnit:true\n@memory slots:float[]\n@memory label:string") +
            "[hiddenAction_eval]\nautoTriggerOnEvent:created\nrequireConditional:if memory.label==null and 1==self.teamId==1\n" +
            "setUnitMemory:slots[select(memory.slots[1]==0,2,1)]=length(str(123))\naddResources:ammo=1\n" +
            "[hiddenAction_eval2]\nautoTrigger:if self.hp>10>20\naddResources:ammo=10\n"
        write("start.ini",start)
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })
        OfflineSandboxHost(scene).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val state = host.context.currentStepState
            assertEquals(0.0,state.balance(state.units.getValue("a"),"ammo"))
            val b = state.units.getValue("b")
            assertEquals(1.0,state.balance(b,"ammo"))
            assertEquals(UnitMemory.Number(3.0),state.slots.overlay(b)?.memory?.get("slots[2]"))
        }
        write("start.ini",start.replace("self.hp>10>20","self.hp>10>true"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun discardedNegativeHealthTransferRestoresOnlyTheGuardedTarget() = fixture {
        val start = unit("flagship","isPickableStartingUnit:true") +
            "[hiddenAction_rescue]\nrequireConditional:if substring(str(thisActionTarget),0,4)=='flag'\n" +
            "takeResources_includeReference:thisActionTarget\ntakeResources_discardCollected:true\n" +
            "takeResources_excludeUnitsWithoutAllResources:false\ntakeResources:hp=-NaN"
        for (bad in listOf(start.replace("-NaN","NaN"),start.replace("discardCollected:true","discardCollected:false"),
                start.replace("hp=-NaN","ammo=-NaN"),start.replace("requireConditional:","isVisible:"))) {
            write("start.ini",bad)
            assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        }
        write("start.ini",start)
        val audit = report()
        assertTrue(audit.issues.any { it.field == "takeResources" && it.severity == PackSeverity.WARNING },audit.issues.toString())
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })
        OfflineSandboxHost(scene).use { host ->
            val state = host.context.currentStepState
            val a = state.units.getValue("a")
            val b = state.units.getValue("b")
            a.health = 10.0
            b.health = 13.0
            val executor = ModActionExecutor(state,scene,ModEventActionBus(),host.context)
            val action = a.definition.modActions!!.actions.getValue("rescue")
            executor.execute(a,ModActor(),action)
            assertEquals(13.0,b.health)
            executor.source = b
            executor.execute(a,ModActor(),action)
            assertEquals(80.0,b.health)
            assertEquals(10.0,a.health)
            assertTrue(state.slots.overlay(b)?.invulnerable != true)
        }
    }
}
