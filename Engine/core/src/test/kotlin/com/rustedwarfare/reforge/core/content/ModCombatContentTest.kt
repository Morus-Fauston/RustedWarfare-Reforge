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
            val text = core.replace("child", "parent").replace("mass:", "armor: 8\narmourMinDamageToKeep: 2\nmass:")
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
}
