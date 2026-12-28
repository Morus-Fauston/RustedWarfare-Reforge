package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*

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
