package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

internal fun referenceFleet(root: Path): LoadedContentSet {
    ModMechScene.prepare(root)
    // Keep distinct large JPEGs for scrolling, with actual art instead of the budget fixture's blank payload.
    val pod = javax.imageio.ImageIO.read(root.resolve("pod.png").toFile())
    val ship = java.awt.image.BufferedImage(640,640,java.awt.image.BufferedImage.TYPE_INT_RGB)
    val g = ship.createGraphics()
    try {
        g.color = java.awt.Color(23,38,48)
        g.fillRect(0,0,640,640)
        g.drawImage(pod,0,48,640,592,0,0,80,68,null)
    } finally { g.dispose() }
    val shipping = java.io.ByteArrayOutputStream()
    check(javax.imageio.ImageIO.write(ship,"jpeg",shipping))
    val payload = shipping.toByteArray()
    repeat(320) { Files.write(root.resolve("ship$it.jpg"),payload) }
    Files.writeString(root.resolve("yard.ini"),"""
        [core]
        name: yard
        mass: 100
        maxHp: 100
        radius: 10
        isBuilding: true
        [graphics]
        image: pod.png
        total_frames: 2
        [canBuild_crew]
        name: shield
        [action_shift]
        convertTo: shield
        [action_raise]
        spawnUnits: helper
    """.trimIndent())
    Files.writeString(root.resolve("helper.ini"), Files.readString(root.resolve("sample.ini"))
        .replace("name: sample","name: helper\nshowInEditor: false"))
    val source = Files.readString(root.resolve("one.ini"))
        .replace("onActions: attack","onActions: shoot")
        .replace("canShoot: true", "canShoot: true\ncanAttackCondition: if self.overWater")
    val extra = """
        displayText: Frontier walker
        displayText_zh: 边境步行机
        tags: armored, scout
        altNames: rangerX
        price: credits=540,ore=7,fuel=2
        buildSpeed: 12s
        isPickableStartingUnit: true
        [global_resource_ore]
        displayName: Ore
        [resource_fuel]
        displayName: Fuel
        [action_fold]
        convertTo: shield
    """.trimIndent()
    Files.writeString(root.resolve("one.ini"), source.replace("[graphics]", "$extra\n[graphics]")
        .replace("[projectile_1]", "[turret_2]\nx: 15\ny: -12\nprojectile: 2\n[projectile_2]\ndirectDamage: 18\nlife: 60\nspeed: 9\n[projectile_1]"))
    Files.writeString(root.resolve("two.ini"), source.replace("sentinel","shield")
        .replace("[graphics]", "showInEditor: false\nprice: 25\nbuildSpeed: 0.2\n[action_fold]\nconvertTo: sample\n[graphics]"))
    repeat(1200) { i ->
        Files.writeString(root.resolve("patrol$i.ini"),
            "[core]\nname: patrol$i\nmaxHp: 120\nmass: 25\nradius: 9\n[graphics]\nimage: pod.png\ntotal_frames: 2")
    }
    val core = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
    val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root)).value
    val result = ContentLoader.composeContentPacks(listOf(core, pack))
    return assertIs<ContentResult.Success<LoadedContentSet>>(result, result.toString()).value
}

class UnitEncyclopediaTest {
    @Test fun nativeFieldsAndInheritedVisibility(@TempDir root: Path) {
        Files.writeString(root.resolve("mod-info.txt"),"[mod]\ntitle: Field variants")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(8,8,2),"png",root.resolve("body.png").toFile())
        Files.writeString(root.resolve("base.template"),"[core]\nshowInEditor: true\n")
        Files.writeString(root.resolve("forms.template"),"[core]\nshowInEditor = false\n")
        Files.writeString(root.resolve("child.ini"),"""
            copyFrom = base.template, forms.template
            [ core ]
            name = child
            mass = 100
            maxHp = 90
            radius = 8
            [graphics]
            image = body.png
        """.trimIndent())
        Files.writeString(root.resolve("own.template"),"[core]\n@copyFrom_skipThisSection = true\nshowInEditor = false\n")
        Files.writeString(root.resolve("own.ini"), Files.readString(root.resolve("child.ini"))
            .replace("forms.template","own.template").replace("name = child","name = own"))
        Files.writeString(root.resolve("skip.ini"), Files.readString(root.resolve("child.ini"))
            .replace("name = child","name = skip\n@copyFrom_skipThisSection = true"))
        Files.writeString(root.resolve("unit.ini"),"""
            [ core ]
            name = scout
            mass = 50
            maxHp = 90
            radius = 6
            isPickableStartingUnit = true
            price=credits=540,ore=7
            buildSpeed = 5s
            tags：fast
            [global_resource_ore]
            displayName = Ore
            [graphics]
            image = body.png
            [ action_change ]
            convertTo=child
        """.trimIndent())
        val loaded = ContentLoader.loadContentPacks(listOf(root))
        val catalog = UnitEncyclopediaCatalog(assertIs<ContentResult.Success<LoadedContentSet>>(loaded,loaded.toString()).value,UiLanguage.EN)
        val unit = catalog.entries.getValue("scout")
        assertTrue(catalog.entries.getValue("own").hidden)
        assertEquals(setOf("scout","skip"),catalog.filter().map { it.id }.toSet())
        assertEquals(listOf(unit),catalog.filter(query = "fast"))
        assertEquals("credits=540,ore=7",unit.price)
        assertContains(unit.links.getValue("transform"),"child")
    }

    @Test fun attackAliasesTakePriorityOverIdle() {
        fun clip(state: String) = VisualClip(state,setOf(state),emptyList(),12f,false,0f,0f)
        for (key in listOf("shoot","fire","attack")) {
            val active = clip(key)
            assertSame(active,com.rustedwarfare.reforge.client.render.previewClip(listOf(clip("idle"),active),"attack"))
        }
    }

    @Test fun indexAndHistory(@TempDir root: Path) {
        val content = referenceFleet(root)
        val catalog = UnitEncyclopediaCatalog(content, UiLanguage.ZH)
        assertEquals(115, catalog.filter(pack = DefaultBaseContentPack.ID, hidden = true).size)
        val all = catalog.filter(hidden = true)
        assertTrue(all.size > 1500)
        assertEquals(all.size, UnitDomain.entries.drop(1).sumOf { catalog.filter(domain = it, hidden = true).size })
        for (domain in UnitDomain.entries) assertTrue(catalog.filter(domain = domain).isNotEmpty(), domain.name)
        val unit = catalog.entries.getValue("sentinel")
        for (query in listOf("边境", "SentINel", "rangerx", "armored")) assertContains(catalog.filter(query = query), unit)
        assertTrue(catalog.entries.getValue("shield").hidden)
        assertFalse(catalog.filter().any { it.id == "shield" })
        assertContains(unit.links.getValue("transform"), "shield")
        assertEquals(2, unit.definition.combat!!.namedWeapons!!.ordered.size)
        assertEquals("credits=540,ore=7,fuel=2", unit.price)
        val cannon = unit.definition.combat!!.namedWeapons!!.ordered.first()
        assertEquals(WeaponCondition.OVER_WATER,cannon.condition)
        val mask = UnitEncyclopediaDetailView(unit,catalog).lines.first { book("target") in it.text }
        assertTrue(book("LAND") in mask.text && book("SEA") in mask.text)
        val yard = catalog.entries.getValue("yard")
        assertContains(yard.links.getValue("build"),"shield")
        assertContains(catalog.entries.getValue("shield").links.getValue("factory"),"yard")
        assertContains(yard.links.getValue("mount"),"helper")
        assertTrue(catalog.entries.getValue("helper").hidden)
        val history = UnitHistory(catalog, unit)
        history.visit("shield")
        history.visit("sample")
        assertEquals("sample", history.current?.id)
        history.back()
        assertEquals("shield", history.current?.id)
        history.back()
        assertEquals("sentinel", history.current?.id)
        assertFalse(history.hasPrevious)
        for (offset in 0..all.size) assertTrue(unitWindow(all.size, offset, 12).count() <= 14)
    }
}
