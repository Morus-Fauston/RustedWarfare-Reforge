package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class ModActionContentTest {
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

    @Test fun compiledActionsRejectBadReferencesAndUnconsumedEffects() = pack { root ->
        val unit = "[core]\nname: scout\nmaxHp: 200\nmass: 250\nradius: 6\n[graphics]\nimage: unit.png"
        val file = root.resolve("scout.ini")
        fun load(effect: String): ContentResult<LoadedContentPack> {
            Files.write(file, (unit + "\n[hiddenAction_start]\nautoTriggerOnEvent: created\n" + effect).toByteArray())
            return ContentLoader.loadContentPack(root)
        }
        val loaded = load("alsoTriggerAction: go\n[action_go]\nspawnUnits: scout*2(offsetX=30,spawnChance=0.5)")
        assertIs<ContentResult.Success<LoadedContentPack>>(loaded, loaded.toString())
        for (bad in listOf("alsoTriggerAction: absent", "spawnUnits: scout(unknown=true)", "addResources: unknown=1",
            "setUnitMemory: invalid=2", "setUnitStats: foo=3", "addWaypoint_type: ghost", "unhandled: true",
            "requireConditional: 1", "sendMessageWithData: value=1")) {
            assertIs<ContentResult.Failure>(load(bad), bad)
        }
    }
}
