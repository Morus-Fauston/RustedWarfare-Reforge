package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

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
