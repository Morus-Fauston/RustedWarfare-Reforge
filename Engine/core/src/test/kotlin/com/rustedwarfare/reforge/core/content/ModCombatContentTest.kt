package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.*

class ModCombatContentTest {
    private fun pack(test: (Path) -> Unit) {
        val root = Files.createTempDirectory("custom-bank").toRealPath()
        try {
            Files.write(root.resolve("mod-info.txt"), "[mod]\ntitle: Metals".toByteArray())
            val image = java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            javax.imageio.ImageIO.write(image, "png", root.resolve("unit.png").toFile())
            test(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun aNeutralCarrierTransfersItsMountsAndReturnsAfterTheLastPassenger() = pack { root ->
        val base = "[core]\nmaxHp: 80\nradius: 5\nmass: 150\nname: "
        val tail = "\n[graphics]\nimage: unit.png\n[movement]\nmovementType: LAND\nmoveSpeed: 1\n"
        Files.writeString(root.resolve("crew.ini"),base+"crew\ntags: worker"+tail)
        Files.writeString(root.resolve("vehicle.ini"),base+"vehicle\nisPickableStartingUnit: true\n"+"""
            createNeutral: true
            maxTransportingUnits: 3
            whileNeutralTransportAnyTeam: true
            whileNeutralConvertToTransportedTeam: true
            convertToNeutralIfNotTransporting: true
            transportUnitsHealBy: 3
            transportUnitsKeepWaypoints: true
            transportUnitsUnloadDelayBetweenEachUnit: 2
            [attachment_light]
            onCreateSpawnUnitOf: crew
            [action_fill]
            addUnitsIntoTransport: crew*2
            [action_release]
            forceUnloadTransportNow: true
            forceUnloadTransportNow_onlyOnSlot: 0
            [action_cycle]
            startUnloadingTransport: true
            [action_prune]
            deleteNumUnitsFromTransport: 1
            deleteNumUnitsFromTransport_onlyWithTags: worker
            [projectile_1]
            directDamage: 1
            life: 30
            speed: 1
            unloadUpToXUnitsFromSource: 2
            convertHitToSourceTeam: true
        """.trimIndent()+tail)
        val audit = ContentLoader.diagnoseContentPacks(listOf(root))
        val defs = assertNotNull(audit.content,audit.issues.toString()).units
        val baseScene = CombatTestContent.scenario()
        val scene = baseScene.copy(unitDefinitions=defs,
            combatContract=CombatContract(12345,-1,mapOf("a" to 8L,"b" to 9L,"v" to 10L),11L),units=listOf(
            UnitSpawn("a","p1","crew",Position(110.0,210.0),0.0),
            UnitSpawn("b","p2","crew",Position(234.0,210.0),0.0),
            UnitSpawn("v","p2","vehicle",Position(124.0,210.0),0.0)))
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            val neutral = com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.PASSIVE_ID
            fun verify(owner: String) {
                val parent = ctx.units.getValue("v")
                assertEquals(owner,parent.ownerPlayerId)
                assertEquals(owner,ctx.units.getValue(parent.attachmentIds.getValue(1)).ownerPlayerId)
            }
            verify(neutral)
            ctx.units.getValue("a").health = 30.0
            val load = LoadAction("enter","p1","a","v",LoadDirection.INTO,ctx.world)
            val accepted = ctx.submit(load)
            assertIs<ActionResult.Accepted>(accepted,accepted.toString())
            verify("p1")
            val fork = ctx.forkForForwardSearch("p1",42)
            try { assertEquals("p1",fork.units.getValue("v").ownerPlayerId) } finally { fork.close() }
            assertIs<ActionResult.Rejected>(ctx.submit(load.copy(actionId="other",actorPlayerId="p2",unitId="b")))
            ctx.advance(Step(0,1.0,"sim-tick"))
            assertEquals(33.0,ctx.units.getValue("a").health)
            val release = UnitAction("drop","p1","v","release",ctx.world)
            assertIs<ActionResult.Accepted>(ctx.submit(release))
            ctx.advance(Step(1,1.0,"sim-tick"))
            assertNull(ctx.units.getValue("a").carriedBy)
            verify(neutral)
            assertIs<ActionResult.Rejected>(ctx.submit(release.copy(actionId="stale")))
            val v = ctx.units.getValue("v")
            val a = ctx.units.getValue("a")
            a.position = Position(v.position.x + 13, v.position.y)
            assertIs<ActionResult.Accepted>(ctx.submit(load.copy(actionId="again")))
            var tick = 2L
            fun step() { ctx.advance(Step(tick++,1.0,"sim-tick")) }
            fun act(name: String) {
                assertIs<ActionResult.Accepted>(ctx.submit(release.copy(actionId=name,actionName=name)))
                step()
            }
            fun cargo() = ctx.units.getValue("v").transportState!!.passengerIds
            act("fill")
            assertEquals(3,cargo().size)
            val last = cargo().last()
            act("prune")
            assertTrue(ctx.units[last]?.alive != true)
            assertEquals(2,cargo().size)
            act("cycle")
            repeat(2) { step() }
            assertEquals(1,cargo().size)
            verify("p1")
            repeat(2) { step() }
            assertTrue(cargo().isEmpty())
            verify(neutral)
        } finally { ctx.close() }
    }

    @Test fun namedMountOperationsAreScopedAndKeepReleasedUnitsAlive() = pack { root ->
        val base = "[core]\nmaxHp: 70\nmass: 100\nradius: 6\nname: "
        val skin = "\n[graphics]\nimage: unit.png\n[movement]\nmovementType: LAND\nmoveSpeed: 0.5\n"
        Files.writeString(root.resolve("pod.ini"),base+"pod"+skin+"[action_eject]\ndisconnectFromParent: true")
        Files.writeString(root.resolve("ship.ini"),base+"ship\nisPickableStartingUnit: true"+skin+"""
            [attachment_a]
            onCreateSpawnUnitOf: NONE
            x: 5
            height: 7
            lockDir: true
            isVisible: false
            unloadInCurrentPosition: true
            showAllActionsFrom: true
            [attachment_b]
            onCreateSpawnUnitOf: pod
            [action_fit]
            attachments_onlyOnSlots: a
            attachments_addNewUnits: pod*2
            [action_drop]
            attachments_onlyOnSlots: a
            attachments_unload: true
            [action_cut]
            attachments_onlyOnSlots: b
            attachments_disconnect: true
            [action_scrap]
            attachments_onlyOnSlots: a
            attachments_deleteNumUnits: 2
        """.trimIndent())
        val report = ContentLoader.diagnoseContentPacks(listOf(root))
        val defs = assertNotNull(report.content,report.issues.toString()).units
        val input = CombatTestContent.scenario().let { scene ->
            scene.copy(unitDefinitions=defs,units=listOf(scene.units[0].copy(typeId="ship"),scene.units[1].copy(typeId="pod")))
        }
        val init = SimulationContext.initialize(input)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            fun main() = ctx.units.getValue("a")
            var tick = 0L
            fun act(name: String) {
                val req = UnitAction("action$tick","p1","a",name,ctx.world)
                assertIs<ActionResult.Accepted>(ctx.submit(req))
                ctx.advance(Step(tick++,1.0,"sim-tick"))
            }
            val permanent = main().attachmentIds.getValue(2)
            act("fit")
            assertEquals(2,main().attachmentIds.size)
            val first = main().attachmentIds.getValue(1)
            val child = ctx.units.getValue(first)
            assertEquals(main().height + 7,child.height)
            assertEquals(main().heading,child.heading)
            assertFalse(assertNotNull(ctx.observePlayer(ctx.world,"p1").units.first { it.unitId == first }.attachment).visible)
            val point = child.position
            act("drop")
            assertEquals(mapOf(2 to permanent),main().attachmentIds)
            assertEquals(point,ctx.units.getValue(first).position)
            assertNull(ctx.units.getValue(first).attachment)
            act("fit")
            val replaced = main().attachmentIds.getValue(1)
            act("fit")
            val second = main().attachmentIds.getValue(1)
            assertNotEquals(replaced,second)
            assertTrue(ctx.units[replaced]?.alive != true)
            act("scrap")
            assertTrue(ctx.units[second]?.alive != true)
            assertEquals(mapOf(2 to permanent),main().attachmentIds)
            act("cut")
            assertNull(ctx.units.getValue(permanent).attachment)
            assertTrue(main().attachmentIds.isEmpty())
            act("fit")
            val last = main().attachmentIds.getValue(1)
            val menu = ctx.observePlayer(ctx.world,"p1").units.first { it.unitId=="a" }.unitActions!!
            act(menu.actions.single { it.name.contains("eject") }.name)
            assertNull(ctx.units.getValue(last).attachment)
            assertTrue(main().attachmentIds.isEmpty())
        } finally { ctx.close() }
    }

    @Test fun aSpawnBudgetIncludesDescendantsAndNeverRemovesTheUnfundedSlot() = pack { root ->
        val graphics = "[graphics]\nimage: unit.png\n"
        fun unit(name: String, extra: String) {
            val base = "[core]\nname: $name\nmass: 100\nradius: 6\nmaxHp: 100\n"
            Files.writeString(root.resolve("$name.ini"),base+extra+graphics)
        }
        fun slots(count: Int) = (1..count).joinToString("") { "[attachment_$it]\nonCreateSpawnUnitOf: leaf\n" }
        unit("leaf","")
        unit("rack",slots(128))
        unit("host","isPickableStartingUnit: true\n"+slots(2)+
            "[action_fit]\nattachments_onlyOnSlots: 1,2\nattachments_addNewUnits: rack*2\n")
        val audit = ContentLoader.diagnoseContentPacks(listOf(root))
        val defs = assertNotNull(audit.content,audit.issues.toString()).units
        val scene = CombatTestContent.scenario().let { base ->
            base.copy(unitDefinitions=defs,units=listOf(base.units[0].copy(typeId="host"),base.units[1].copy(typeId="leaf")))
        }
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            val kept = ctx.units.getValue("a").attachmentIds.getValue(2)
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("fit","p1","a","fit",ctx.world)))
            ctx.advance(Step(0,1.0,"sim-tick"))
            assertEquals(1,ctx.units.values.count { it.typeId=="rack" })
            assertEquals(kept,ctx.units.getValue("a").attachmentIds[2])
            assertTrue(ctx.units.getValue(kept).alive)
        } finally { ctx.close() }
    }

    @Test fun namedRulesSlotsAndShots() = pack { root ->
        val core = "[core]\nname: child\nmaxHp: 200\nmass: 250\nradius: 6\n[graphics]\nimage: unit.png"
        Files.write(root.resolve("child.ini"), core.toByteArray())
        val file = root.resolve("parent.ini")
        fun load(extra: String): ContentResult<LoadedContentPack> {
            val text = core.replace("child", "parent").replace("mass:", "isPickableStartingUnit: true\narmor: 8\narmourMinDamageToKeep: 2\nmass:")
            Files.write(file, (text + "\n" + extra).toByteArray())
            return ContentLoader.loadContentPack(root)
        }
        val pack = load("""
            [attachment_tower]
            onCreateSpawnUnitOf: child
            keepAliveWhenParentDies: true
            [projectile_main]
            directDamage: 9
            armorIgnoreAmount: 2
            spawnProjectilesOnHit: sub*2
            [projectile_sub]
            directDamage: 7
            tags: splinter
            [placementRule_power]
            searchTags: power
            searchDistance: 90
            minCount: 1
            cannotPlaceMessage: Missing power
            cannotPlaceMessage_zh: 缺少供电
        """.trimIndent())
        val unit = assertIs<ContentResult.Success<LoadedContentPack>>(pack, pack.toString()).value.units.getValue("parent")
        assertEquals(ArmorProfile(8.0, 2.0), unit.durability?.armor)
        assertEquals(2.0, unit.projectileTable.getValue("main").damageModifiers.piercing)
        assertEquals(setOf("splinter"), unit.projectileTable.getValue("sub").damageModifiers.effects?.tags)
        assertEquals("Missing power", unit.placementRules.single().message)
        assertEquals("缺少供电", unit.placementRules.single().messageZh)
        for (bad in listOf("[projectile_main]\nspawnProjectilesOnHit: missing", "[attachment_top]\nonCreateSpawnUnitOf: parent",
            "[placementRule_a]\nsearchDistance: -1", "[canBuild_bad]\nname: missing\nisLocked: if memory.unknown",
            "[canBuild_bad]\nname: child\nunknown: true"))
            assertIs<ContentResult.Failure>(load(bad), bad)
    }

    @Test fun dynamicBuilderAndFactoryUseNamedSections() = pack { root ->
        fun add(id: String, building: Boolean, extra: String) {
            val text = """
                [core]
                name: $id
                maxHp: 200
                radius: 8
                mass: 20
                price: 30
                buildSpeed: 0.1
                isBuilding: $building
                [graphics]
                image: unit.png
                [movement]
                movementType: ${if (building) "NONE" else "LAND"}
            """.trimIndent()
            Files.writeString(root.resolve("$id.ini"), text + "\n" + extra)
        }
        add("drone",false,"")
        add("yard",true,"[canBuild_anyTech]\nname: drone\npos: 2\ntech: 1\nisVisible: if self.hp > 0")
        add("worker",false,"[canBuild_modular]\nname: yard\npos: -1\nprice: 20\nisLocked: if self.hp < 30\nisLockedMessage: Low")
        val result = ContentLoader.loadContentPack(root)
        val defs = assertIs<ContentResult.Success<LoadedContentPack>>(result,result.toString()).value.units
        assertEquals(listOf("drone"),defs.getValue("yard").production?.unitTypeIds)
        assertEquals(listOf("yard"),defs.getValue("worker").builder?.buildingTypeIds)
        assertEquals(-1.0,defs.getValue("worker").buildOptions.getValue("yard").pos)
        assertEquals("Low",defs.getValue("worker").buildOptions.getValue("yard").message)
        val input = CombatTestContent.scenario().copy(unitDefinitions = defs,
            units = listOf(UnitSpawn("a","p1","worker",Position(110.0,210.0),90.0),
                UnitSpawn("b","p1","yard",Position(220.0,210.0),0.0)),
            economyContract = EconomyContract(mapOf("p1" to 1000L,"p2" to 0L)))
        val init = SimulationContext.initialize(input)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            val seat = ctx.observePlayer(ctx.world,"p1")
            assertTrue(seat.units.first { it.unitId == "b" }.buildGates.getValue("drone").visible)
            assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("forge","p1","b","drone","b".repeat(32),ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(BuildAction("site","p1","a","yard",Position(110.0,270.0),
                "a".repeat(32),ctx.world)))
        } finally { ctx.close() }
    }

    @Test fun alternateRoundAndImpactRules() = pack { root ->
        val file = root.resolve("walker.ini")
        val raw = """
            [core]
            name: walker
            mass: 60
            maxHp: 80
            radius: 7
            [graphics]
            image: unit.png
            [attack]
            canAttack: true
            isFixedFiring: true
            isMelee: true
            meleeEngangementDistance: 17
            setMainTurretAs: barrel
            [turret_barrel]
            x: 0
            y: 0
            projectile: bolt
            altProjectile: spark
            altProjectileCondition: if self.hp > 20
            aimOffsetSpread: 2
            onShoot_triggerActions: signal
            onShoot_freezeBodyMovementFor: 0.5s
            unloadUpToXUnitsAndGiveAttackOrder: 1
            canOnlyAttackUnitsWithoutTags: insulated
            [hiddenAction_signal]
            addResources: credits=1
            [projectile_bolt]
            directDamage: 3
            spawnProjectilesOnCreate: spark*2
            [projectile_spark]
            directDamage: 5
            areaDamage: 8
            areaRadius: 23
            explodeOnEndOfLife: true
            areaRadiusFromEdge: true
            areaDamageNoFalloff: true
            areaHitAirAndLandAtSameTime: true
            areaHitUnderwaterAlways: true
            retargetingInFlight: true
            retargetingInFlightSearchRange: 250
            pushVelocity: 3
            pushForce: 80
            mutator1_ifUnitWithTags: metal
            mutator1_directDamageMultiplier: 2
            mutator1_addResourcesAreaHit: credits=-3
            mutatorShield_ifUnitWithoutTags: shield
            mutatorShield_areaDamageMultiplier: 1.5
            [placementRule_support]
            searchDistance: 55
            minCount: 1
            checkEachTile: true
            excludeNonBuildings: true
        """.trimIndent()
        fun load(text: String): ContentResult<LoadedContentPack> {
            Files.writeString(file,text)
            return ContentLoader.loadContentPack(root)
        }
        for (key in listOf("meleeEngangementDistance", "meleeEngagementDistance")) {
            val result = load(raw.replace("meleeEngangementDistance",key))
            val unit = assertIs<ContentResult.Success<LoadedContentPack>>(result,result.toString()).value.units.getValue("walker")
            assertEquals(2,unit.projectileTable.size)
            assertEquals(1,unit.placementRules.size)
        }
        for (bad in listOf("mutator1_bogus: 2", "mutator3_directDamageMultiplier: 4",
            "spawnProjectilesOnCreate: absent", "mutator1_addResourcesDirectHit: absent=1"))
            assertIs<ContentResult.Failure>(load(raw.replace("pushVelocity: 3",bad)),bad)
        for (bad in listOf("altProjectile: spark","onShoot_triggerActions: signal","setMainTurretAs: barrel"))
            assertIs<ContentResult.Failure>(load(raw.replace(bad,bad.substringBefore(':')+": missing")),bad)
    }

    @Test fun mountActionsAreAuthorizedViaLiveRelationAndCargoIsRegistered() = pack { root ->
        val base = "[core]\nmaxHp: 80\nradius: 7\nmass: 150\n[graphics]\nimage: unit.png\n"
        fun unit(name: String, extra: String) {
            Files.writeString(root.resolve("$name.ini"),base.replace("[core]","[core]\nname: $name")+extra)
        }
        unit("pod","[action_ping]\ntext: Ping\naddResources: ammo=2\n[movement]\nmovementType: LAND\nmoveSpeed: 1")
        unit("rack","""
            [core]
            maxTransportingUnits: 2
            transportUnitsAddUnloadOption: false
            transportUnitsEachUnitAlwaysUsesSingleSlot: true
            transportUnitsKillOnDeath: false
            transportUnitsBlockAirAndWaterUnits: true
            [attachment_sensor]
            onCreateSpawnUnitOf: pod
            showAllActionsFrom: if self.hp > 40
            isUnselectable: false
            isUnselectableAsTarget: true
            setDrawLayerOnTop: true
            lockLegMovement: true
            deattachIfWantingToMove: true
            canAttack: false
            createIncompleteIfParentIs: true
            onParentTeamChangeKeepCurrentTeam: true
            [action_load]
            addUnitsIntoTransport: pod*2
            [movement]
            movementType: LAND
            moveSpeed: 1
            joinsGroupFormations: false
            ignoreMoveOrders: true
        """.trimIndent())
        val result = ContentLoader.loadContentPack(root)
        val defs = assertIs<ContentResult.Success<LoadedContentPack>>(result,result.toString()).value.units
        val input = CombatTestContent.scenario().let { scene ->
            scene.copy(unitDefinitions=defs,units=listOf(scene.units[0].copy(typeId="rack"),scene.units[1].copy(typeId="pod")))
        }
        val init = SimulationContext.initialize(input)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            val state = ctx.currentStepState
            val parent = ctx.units.getValue("a")
            val id = parent.attachmentIds.getValue(1)
            val child = ctx.units.getValue(id)
            val menu = ctx.observePlayer(ctx.world,"p1").units.first { it.unitId=="a" }.unitActions!!
            val button = menu.actions.single { it.title == "Ping" }
            val members = com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner
                .memberInputsFromObservations(ctx.observePlayer(ctx.world,"p1").units,defs)
            assertTrue(members.none { it.unitId == "a" })
            val request = UnitAction("pulse","p1","a",button.name,ctx.world)
            assertIs<ActionResult.Rejected>(ctx.submit(request.copy(actionId="forged",actionName=button.name+"x")))
            parent.health=32.0
            assertIs<ActionResult.Rejected>(ctx.submit(request.copy(actionId="locked")))
            parent.health=80.0
            child.ownerPlayerId="p2"
            assertIs<ActionResult.Rejected>(ctx.submit(request.copy(actionId="wrong")))
            child.ownerPlayerId="p1"
            assertIs<ActionResult.Accepted>(ctx.submit(request))
            assertIs<ActionResult.Accepted>(ctx.submit(request.copy(actionId="cargo",actionName="load")))
            ctx.advance(Step(0,1.0,"sim-tick"))
            val carrier = ctx.units.getValue("a")
            assertEquals(2.0,ctx.currentStepState.slots.overlay(ctx.units.getValue(id))?.progress?.ammo)
            assertEquals(2,carrier.transportState?.passengerIds?.size)
            assertIs<ActionResult.Rejected>(ctx.submit(UnloadAction("out","p1","a",true,ctx.world)))
            assertIs<ActionResult.Rejected>(ctx.submit(MoveAction("ignore","p1","a",Position(200.0,230.0),ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("detach","p1",id,Position(200.0,230.0),ctx.world)))
            assertNull(ctx.units.getValue(id).attachment)
            assertTrue(carrier.attachmentIds.isEmpty())
            assertIs<ActionResult.Rejected>(ctx.submit(request.copy(actionId="stale")))
            assertTrue(state !== ctx.currentStepState)
            ctx.advance(Step(1,1.0,"sim-tick"))
            val ship = ctx.units.getValue("a")
            val cargo = ship.transportState!!.passengerIds
            assertEquals(2,cargo.size)
            com.rustedwarfare.reforge.core.sim.units.Transport.onDeath(ship,ctx.units,input.map)
            for (unit in cargo) {
                val survivor = ctx.units.getValue(unit)
                assertNull(survivor.carriedBy)
                assertTrue(survivor.alive && survivor.health!! > 0)
            }
        } finally { ctx.close() }
    }
}
