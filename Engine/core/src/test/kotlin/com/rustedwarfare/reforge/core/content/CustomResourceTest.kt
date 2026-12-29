package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class CustomResourceTest {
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

    @Test fun unknownResourceOrMemoryInsideAConditionBlocksThePack() = pack { root ->
        val unit = "[core]\nname: scout\nmaxHp: 200\nmass: 250\nradius: 6\n[graphics]\nimage: unit.png"
        val file = root.resolve("scout.ini")
        for (bad in listOf("isActive: if self.resource.ghost > 1", "isLocked: if memory.ready",
            "autoTrigger: if global_resource.gold > 0", "addResources: unknown=1")) {
            Files.write(file, (unit + "\n[action_go]\n$bad").toByteArray())
            assertIs<ContentResult.Failure>(ContentLoader.loadContentPack(root), bad)
        }
    }

    @Test fun plainVariableExpansionPreservesLeadingZeroesInImagePaths() = pack { root ->
        Files.copy(root.resolve("unit.png"), root.resolve("001.png"))
        val text = "[core]\nname: drone\nradius: 8\nmass: 10\nmaxHp: 20\n[graphics]\n@define frame: 001\nimage: \${frame}.png"
        Files.write(root.resolve("drone.ini"), text.toByteArray())
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root))
    }

    @Test fun templatesAndLocalSymbolsAcrossFiles() = pack { root ->
        fun write(name: String, text: String) = Files.write(root.resolve(name), text.replace('~', '$').toByteArray())
        write("all-units.template", "[core]\nmass: 200\n[graphics]\nimage: unit.png\n[global_resource_ore]\ndisplayName: Ore")
        write("a.inc", "[core]\nradius: 2\n[resource_heat]\ninitialValue: 6")
        write("b.inc", "[core]\nradius: 4\n[template_base]\n@define cap: 40\nmaxHp: ~{cap * 2}")
        write("miner.ini", "[core]\nname: miner\ncopyFrom: a.inc,b.inc\n@copyFromSection: template_base\n" +
            "defineUnitMemory: boolean ready, number score, string name, unit buddy\n" +
            "[resource_heat]\n@copyFrom_skipThisSection: true\nmaxValue: ~{core.maxHp}")
        val result = ContentLoader.loadContentPack(root)
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(result, result.toString())
        assertEquals(4.0, loaded.value.units.getValue("miner").radius)
        val schema = loaded.value.units.getValue("miner").customSchema
        assertEquals(0.0, schema.local.getValue("heat").initial)
        assertEquals(80.0, schema.local.getValue("heat").maximum)
        assertEquals("Ore", schema.global.getValue("ore").displayName)
        assertEquals(4, schema.memory.size)
        for (bad in listOf("~{oops", "~{missing}", "~{core.radius}")) {
            write("broken.ini", "[core]\nname: broken\nisPickableStartingUnit: true\nmaxHp: 100\nradius: $bad")
            assertIs<ContentResult.Failure>(ContentLoader.loadContentPack(root))
        }
        for (index in 1..11) write("$index.inc", "[core]\ncopyFrom: ${index + 1}.inc")
        write("12.inc", "[core]\nradius: 4")
        write("broken.ini", "[core]\nname: broken\nisPickableStartingUnit: true\nmaxHp: 100\ncopyFrom: 1.inc")
        assertIs<ContentResult.Failure>(ContentLoader.loadContentPack(root))
        write("2.inc", "[core]\ncopyFrom: 1.inc")
        assertIs<ContentResult.Failure>(ContentLoader.loadContentPack(root))
    }
}
