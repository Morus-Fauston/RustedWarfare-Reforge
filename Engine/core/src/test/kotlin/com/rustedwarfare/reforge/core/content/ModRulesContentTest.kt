package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*

class ModRulesContentTest {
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

    @Test fun nativeTriggerCooldownGatesOnlyFollowingScansAcrossSaveAndManualOrders() = pack { root ->
        for ((config, period) in listOf("" to 60, "autoTriggerCooldownTime: 0.25s" to 15)) {
            Files.writeString(root.resolve("clock.ini"),"""
                [core]
                name: clock
                isPickableStartingUnit: true
                mass: 20
                radius: 7
                maxHp: 100
                $config
                [graphics]
                image: unit.png
                [resource_counter]
                displayName: Counter
                [action_pulse]
                autoTrigger: true
                addResources: counter=1
                [hiddenAction_second]
                autoTrigger: true
                addResources: counter=10
                [hiddenAction_follow]
                autoTrigger: if self.resource.counter >= 12
                addResources: counter=100
            """.trimIndent())
            val report = ContentLoader.diagnoseContentPacks(listOf(root))
            val scene = CombatTestContent.scenario().let { base ->
                base.copy(unitDefinitions=assertNotNull(report.content,report.issues.toString()).units,
                    units=base.units.map { it.copy(typeId="clock") })
            }
            fun SimulationContext.count() = currentStepState.balance(units.getValue("a"),"counter")
            OfflineSandboxHost(scene,false).use { host ->
                host.advance(Step(0,1.0,"sim-tick"))
                assertEquals(11.0,host.context.count())
                val ctx = host.context
                assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("manual","p1","a","pulse",ctx.world)))
                host.advance(Step(1,1.0,"sim-tick"))
                assertEquals(12.0,ctx.count())
                val bytes = java.io.ByteArrayOutputStream()
                java.io.DataOutputStream(bytes).use { CheckpointWriter(it).writeWorld(ctx,host=host) }
                val loaded = java.io.DataInputStream(bytes.toByteArray().inputStream()).use {
                    CheckpointReader(it).readWorld(scene.map,scene.unitDefinitions)
                }
                assertNotNull(loaded.host).use { restored ->
                    for (step in 2..period) {
                        restored.advance(Step(step.toLong(),1.0,"sim-tick"))
                        assertEquals(if (step == period) 123.0 else 12.0,restored.context.count())
                    }
                }
            }
        }
    }

    @Test fun constructionAndControlInputsShareAllThreeFormats() = pack { root ->
        val ini = """
            [core]
            name: test
            mass: 20
            radius: 7
            maxHp: 100
            dieOnConstruct: true
            autoTriggerCheckWhileNotBuilt: true
            isLockedIfGameModeNoNuke: true
            extraBuildRangeWhenBuildingThis: 15
            fogOfWarSightRangeWhileNotBuilt: 3
            onNewMapSpawn: mapCenter_asNeutral
            altNames: echo
            [graphics]
            image: unit.png
            [movement]
            movementType: LAND
            moveSpeed: 1
            [action_emit]
            id: test
            tags: unit
            whenBuilding_cannotMove: true
            whenBuilding_rotateTo: 12
            whenBuilding_rotateTo_waitTillRotated: true
            setBuilt: 1
            addActionCooldownFor: 4s
            addActionCooldownApplyToActions: test
            addAllActionCooldownsFor: 1
            resetToDefaultTags: true
            offsetSelfAbsolute: 1,-1
            setCustomTarget1: self
            setCustomTarget2: customTarget1
            alsoTriggerOrQueueActionWithTarget: self
            addWaypoint_type: move
            addWaypoint_unitType: test
            addWaypoint_target_randomUnit_team: own
            addWaypoint_target_mapMustBeReachable: true
        """.trimIndent()
        val json = """
            {
              "format": "rw-reforge.unit.v2",
              "core": {
                "name": "test",
                "mass": 20,
                "radius": 7,
                "maxHp": 100,
                "dieOnConstruct": true,
                "autoTriggerCheckWhileNotBuilt": true,
                "isLockedIfGameModeNoNuke": true,
                "extraBuildRangeWhenBuildingThis": 15,
                "fogOfWarSightRangeWhileNotBuilt": 3,
                "onNewMapSpawn": "mapCenter_asNeutral",
                "altNames": "echo"
              },
              "graphics": {
                "image": "unit.png"
              },
              "movement": {
                "movementType": "LAND",
                "moveSpeed": 1
              },
              "actions": [
                {
                  "name": "emit",
                  "id": "test",
                  "tags": "unit",
                  "whenBuilding_cannotMove": true,
                  "whenBuilding_rotateTo": 12,
                  "whenBuilding_rotateTo_waitTillRotated": true,
                  "setBuilt": 1,
                  "addActionCooldownFor": "4s",
                  "addActionCooldownApplyToActions": "test",
                  "addAllActionCooldownsFor": 1,
                  "resetToDefaultTags": true,
                  "offsetSelfAbsolute": "1,-1",
                  "setCustomTarget1": "self",
                  "setCustomTarget2": "customTarget1",
                  "alsoTriggerOrQueueActionWithTarget": "self",
                  "addWaypoint_type": "move",
                  "addWaypoint_unitType": "test",
                  "addWaypoint_target_randomUnit_team": "own",
                  "addWaypoint_target_mapMustBeReachable": true
                }
              ]
            }
        """.trimIndent()
        for ((ext,text) in listOf("ini" to ini, "json" to json, "hjson" to "# unit\n$json")) {
            val path = Files.writeString(root.resolve("sample.$ext"), text)
            val type = com.rustedwarfare.reforge.core.content.internal.CoreUnitContentReader.readWithSources(path).definition
            val action = assertNotNull(type.modActions).actions.getValue("emit")
            assertEquals(240.0,action.cooldown)
            assertTrue(action.control.wait)
            assertTrue(action.waypoint!!.reachable)
            verifyConstructionLimits(type)
        }
    }

    private fun verifyConstructionLimits(type: UnitDefinition) {
        val scene = CombatTestContent.scenario()
        val builder = UnitDefinition("builder",type.className,7.0,7.0,1,type.imagePath,1.0,type.movement,emptySet(),
            builder=BuilderProfile(listOf(type.id),range=50f,preparation=0f,independentNanoTurnSpeed=5f))
        val site = MutableUnit("site","p1",type.id,type,Position(165.0,100.0),90.0)
        site.constructionProgress = .5f
        assertEquals(3,MatchRuleEngine.effectiveFogSightRange(site))
        var approach: Double? = null
        val access = object : BuildingWorkAccess {
            override fun path(worker: MutableUnit, target: Position, range: Double, task: UnitTask, step: Long): BuildingRouteResolution {
                approach = range
                return BuildingRouteResolution.Pending
            }
            override fun construct(ownerPlayerId: String, typeId: String, position: Position, nonce: String,
                                   paidLedger: ProductionLedger): ConstructionRegistration = error("existing site")
        }
        fun reaches(x: Double): Boolean {
            val worker = MutableUnit("worker","p1","builder",builder,Position(x,100.0),90.0)
            worker.taskQueue = worker.taskQueue.append(UnitTask(UnitTaskKind.BUILD,"job",site.position))
            val frame = BuildingWorkFrame(scene,mapOf("site" to site,"worker" to worker),Step(0,1.0,"sim-tick"),null,access)
            return BuildingWork.initial().prepareTarget(worker,site,false,frame).ready
        }
        assertTrue(reaches(100.0))
        assertNull(approach)
        assertFalse(reaches(99.99))
        assertEquals(65.0,approach)
        site.constructionProgress = 1f
        assertEquals(type.fogOfWarSightRange,MatchRuleEngine.effectiveFogSightRange(site))
    }

    @Test fun aliasesBindBuildAndSpawnToOneCanonicalType() = pack { root ->
        Files.writeString(root.resolve("bot.ini"),"""
            [core]
            name: scoutOne
            altNames: patrol,oldScout
            mass: 20
            maxHp: 100
            radius: 7
            price: 25
            buildSpeed: 0.2
            [graphics]
            image: unit.png
            [movement]
            movementType: LAND
            moveSpeed: 1
        """.trimIndent())
        Files.writeString(root.resolve("factory.ini"),"""
            [core]
            name: yard
            isPickableStartingUnit: true
            mass: 100
            maxHp: 100
            radius: 10
            isBuilding: true
            [graphics]
            image: unit.png
            [canBuild_crew]
            name: patrol
            isLockedAlt: if self.hp < 10
            [action_raise]
            spawnUnits: oldScout*2
        """.trimIndent())
        val raw = ContentLoader.loadContentPacks(listOf(root))
        val set = assertIs<ContentResult.Success<LoadedContentSet>>(raw,raw.toString()).value
        assertEquals("scoutOne", set.resolveUnitId("PATROL"))
        assertSame(set.units["scoutOne"], set.resolveUnit("oldScout"))
        val yard = set.units.getValue("yard")
        assertNotNull(yard.buildOptions["scoutOne"])
        assertEquals("scoutOne",yard.modActions!!.actions.getValue("raise").spawns.single().type)
    }

    @Test fun borrowedResourcesFollowFormAndReturnOnDeath() = pack { root ->
        fun form(name: String, debt: String, action: String) {
            Files.writeString(root.resolve("$name.ini"),"""
                [core]
                name: $name
                mass: 100
                radius: 6
                maxHp: 80
                isPickableStartingUnit: true
                energyMax: 10
                startEnergyAtZero: true
                borrowResourcesWhileAlive: $debt
                resourceRate: 2
                generation_resources: ore=1
                generation_delay: 1
                [global_resource_ore]
                displayName: Ore
                initialValue: 20
                [resource_fuel]
                displayName: Fuel
                initialValue: 10
                [graphics]
                image: unit.png
                [action_shift]
                $action
            """.trimIndent())
        }
        form("one","ore=7,fuel=2","convertTo: two")
        form("two","ore=3,fuel=-4","deleteSelf: true")
        val audit = ContentLoader.diagnoseContentPacks(listOf(root))
        val defs = assertNotNull(audit.content,audit.issues.toString()).units
        val scene = CombatTestContent.scenario().let { base ->
            base.copy(unitDefinitions=defs,units=base.units.map { it.copy(typeId="one") })
        }
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            fun ore() = ctx.currentStepState.global("p1","ore")
            fun fuel() = ctx.currentStepState.balance(ctx.units.getValue("a"),"fuel")
            assertEquals(0f,ctx.units.getValue("a").energy)
            assertEquals(13.0,ore())
            assertEquals(8.0,fuel())
            val shift = UnitAction("shift","p1","a","shift",ctx.world)
            assertIs<ActionResult.Accepted>(ctx.submit(shift))
            ctx.advance(Step(0,1.0,"sim-tick"))
            assertEquals(19.0,ore())
            assertEquals(14.0,fuel())
            assertIs<ActionResult.Accepted>(ctx.submit(shift.copy(actionId="die")))
            ctx.advance(Step(1,1.0,"sim-tick"))
            assertEquals(24.0,ore())
        } finally { ctx.close() }
    }

    @Test fun equalBorrowingAcrossFormsDoesNotThrowAwayResourcesAtTheCap() = pack { root ->
        for (name in listOf("one","two")) Files.writeString(root.resolve("$name.ini"),"""
            [core]
            name: $name
            mass: 100
            radius: 6
            maxHp: 80
            isPickableStartingUnit: true
            borrowResourcesWhileAlive: ore=10${if (name=="one") ",fuel=2" else ""}
            ${if (name=="one") "[resource_fuel]\ninitialValue: 10" else ""}
            [global_resource_ore]
            displayName: Ore
            initialValue: 100
            maxValue: 100
            [graphics]
            image: unit.png
            [action_shift]
            addResources: ore=10
            convertTo: ${if (name=="one") "two" else "one"}
        """.trimIndent())
        val audit = ContentLoader.diagnoseContentPacks(listOf(root))
        val defs = assertNotNull(audit.content,audit.issues.toString()).units
        val scene = CombatTestContent.scenario().let { base ->
            base.copy(unitDefinitions=defs,units=base.units.map { it.copy(typeId="one") })
        }
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            assertEquals(90.0,ctx.currentStepState.global("p1","ore"))
            repeat(3) {
                assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("shift$it","p1","a","shift",ctx.world)))
                ctx.advance(Step(it.toLong(),1.0,"sim-tick"))
                assertEquals(100.0,ctx.currentStepState.global("p1","ore"))
                val a = ctx.units.getValue("a")
                assertEquals(if (a.typeId=="one") 8.0 else 10.0,ctx.currentStepState.slots.overlay(a)?.resources?.get("fuel"))
            }
        } finally { ctx.close() }
    }

    @Test fun carrierAndResourceInputsShareOneContractAcrossFormats() = pack { root ->
        val ini = """
            [core]
            name: tug
            mass: 40
            radius: 6
            maxHp: 30
            maxTransportingUnits: 3
            whileNeutralTransportAnyTeam: true
            transportUnitsHealBy: 2
            startEnergyAtZero: true
            energyMax: 10
            borrowResourcesWhileAlive: credits=1
            [graphics]
            image: unit.png
            [movement]
            movementType: LAND
            moveSpeed: 1
            [action_drop]
            forceUnloadTransportNow: true
            switchToNeutralTeam: true
            streamingCost: credits=15
            resourceAmount: energy
            resourceAmount_setValue: 5
        """.trimIndent()
        val json = """
            {"format":"rw-reforge.unit.v2",
            "core":{"name":"tug","mass":40,"radius":6,"maxHp":30,"maxTransportingUnits":3,
              "whileNeutralTransportAnyTeam":true,"transportUnitsHealBy":2,"startEnergyAtZero":true,
              "energyMax":10,"borrowResourcesWhileAlive":"credits=1"},
            "graphics":{"image":"unit.png"},"movement":{"movementType":"LAND","moveSpeed":1},
            "actions":[{"name":"drop","forceUnloadTransportNow":true,"switchToNeutralTeam":true,
              "streamingCost":"credits=15","resourceAmount":"energy","resourceAmount_setValue":5}]}
        """.trimIndent()
        for ((ext,text) in listOf("ini" to ini,"json" to json,"hjson" to "# tug\n$json")) {
            val path = Files.writeString(root.resolve("tug.$ext"),text)
            val type = com.rustedwarfare.reforge.core.content.internal.CoreUnitContentReader.readWithSources(path).definition
            assertEquals(2.0,type.transportSettings?.heal)
            assertTrue(type.transportSettings!!.neutralAny)
            assertEquals(1.0,type.rules?.balances?.alive?.get("credits"))
            assertTrue(type.rules!!.balances.emptyEnergy)
            val drop = type.modActions!!.actions.getValue("drop")
            assertEquals(15.0,drop.stream["credits"])
            assertTrue(drop.mounts!!.force)
            assertNotNull(drop.team)
            assertEquals("energy",drop.set.single().key)
        }
    }

    @Test fun periodicFieldsAreValidatedAtIntake() = pack { root ->
        fun load(extra: String): ContentResult<LoadedContentPack> {
            Files.writeString(root.resolve("probe.ini"), "[core]\nname: probe\nradius: 5\nmass: 100\nmaxHp: 100\n" +
                "@memory n: number\nupdateUnitMemory: n=memory.n+1\nupdateUnitMemoryRate: 2\n" +
                "generation_resources: credits=1\ngeneration_active: self.hp>0\n$extra\n[graphics]\nimage: unit.png")
            return ContentLoader.loadContentPack(root)
        }
        val ok = load("generation_delay: 5")
        assertIs<ContentResult.Success<LoadedContentPack>>(ok, ok.toString())
        val instant = assertIs<ContentResult.Success<LoadedContentPack>>(load("generation_delay: 0"))
        assertEquals(1.0, instant.value.units.getValue("probe").rules?.delay)
        for (bad in listOf("generation_delay: -1","[action_go]\naddResources: setFlag=32",
            "[action_go]\nsetResourcesWithLogic: nope=1","[action_go]\ntakeResources_includeReference: self\n" +
                "takeResources_searchOnly: true\ntakeResources_triggerActionForEach: missing"))
            assertIs<ContentResult.Failure>(load(bad), bad)
    }
}
