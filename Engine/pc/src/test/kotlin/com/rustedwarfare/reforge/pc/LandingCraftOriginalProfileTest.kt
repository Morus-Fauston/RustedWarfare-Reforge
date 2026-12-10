package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.render.*

class LandingCraftOriginalProfileTest {
    @Test fun landing_craft_uses_complete_fixed_pc_body_dead_and_shadow_recipes() {
        val mapped = assertNotNull(PcOriginalResourceProfile.bundled().images.mappedImages)
        val bindings = assertNotNull(mapped.json.get("unitBindings").get("hovercraft"))
        assertEquals(setOf("body", "dead", "shadow"), bindings.map { it.name }.toSet())
        for ((slot, filename) in listOf("body" to "hovercraft.png", "dead" to "hovercraft_dead.png", "shadow" to "hovercraft_shadow.png")) {
            val recipe = mapped.recipes.getValue(bindings.getString(slot))
            val source = mapped.json.get("sources").single { it.getString("id") == recipe.getString("source") }
            assertEquals("res/drawable/$filename", source.getString("path"))
            assertEquals(listOf(0, 0, 20, 32), recipe.get("rect").asIntArray().toList())
            assertEquals(listOf(20, 32), recipe.get("target").asIntArray().toList())
            assertEquals(0, recipe.getInt("rotate", 0))
        }
    }

    @Test fun all_three_owned_content_baselines_accept_the_native_transport_layout() {
        for (format in listOf("ini", "json", "hjson")) ResourceImagePackApplicationFixture().use { fixture ->
            val root = Path.of(System.getProperty("public.fixtures.dir")).parent.resolve("inputs/transport-production/$format/production-package")
            val choice = ContentPackChoice(assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root)).value, "commandCenter")
            val layouts = listOf(OwnPackImage("reforge:units/hovercraft/body", 1, 20, 32),
                OwnPackImage("reforge:units/hovercraft/dead", 1, 20, 32), OwnPackImage("reforge:units/hovercraft/shadow", 1, 20, 32))
            val pack = fixture.create("owned:native-transport-layout", layouts)
            val backend = fixture.backend()
            val selection = backend.initialSelection.copy(packs = ResourcePackSelection(listOf(pack.catalogEntry), listOf(pack.catalogEntry.id)))
            val prepared = backend.prepareForContent(selection, choice)
            val images = assertNotNull(prepared.resolvedImages)
            for (layout in layouts) assertEquals(pack.metadata.id.value, images.providers[ResourceId.parse(layout.id)])
            prepared.verifyForPublication()
        }
    }
}
