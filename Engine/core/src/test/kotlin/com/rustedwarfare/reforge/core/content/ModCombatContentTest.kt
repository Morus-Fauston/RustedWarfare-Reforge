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
