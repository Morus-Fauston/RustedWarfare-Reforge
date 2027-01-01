package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.math.Vector2
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.pc.MenuGlHarness.click
import com.rustedwarfare.reforge.pc.MenuGlHarness.snap
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

@Tag("gl-visual")
class UnitEncyclopediaVisualTest {
    @Test fun bilingualInspection(@TempDir root: Path) = MenuGlHarness.run {
        val content = referenceFleet(root)
        val id = content.provenance.getValue("sentinel").packageId
        for (lang in UiLanguage.entries) ResourceImagePackApplicationFixture().use { fixture ->
            val store = UserSettingsStore(fixture.root.resolve("settings.json"))
            store.update { it.copy(language = lang) }
            MenuGlHarness.menu(fixture,store) {
                snap("01-menu-"+lang.code)
                click(this,"skirmish-setup")
                frames()
                val lobby = skirmishLobbyState
                val other = OutGameMapCatalog.entries().first { it.id != lobby.selectedMap.id && !it.mapDefinition.lobby.locked }
                skirmishLobbyScreen.applySelectedMap(other)
                lobby.assignSeatTeam(1,3)
                lobby.assignSeatColor(1,6)
                lobby.moreRules = lobby.moreRules.copy(sharedVision = false, startingUnits = SkirmishStartingUnits.STANDARD_BASE,noNukes = true)
                lobby.selectSeatIndex(1)
                frames()
                fun snapshot() = listOf(lobby.selectedMap.id,lobby.seats.toList(),lobby.moreRules,lobby.fogMode,lobby.winMode,
                    lobby.startingCredits,lobby.seatsLocked,lobby.effectiveSelectedSeatIndex(),lobby.buildLaunchConfig().randomSeed)
                val saved = snapshot()
                snap("02-lobby-"+lang.code)
                assertFalse("lobby-encyclopedia" in (automationStatus()["uiButtons"] as Map<*, *>))
                click(this,"startup-back")
                frames()
                click(this,"main-menu-encyclopedia")
                awaitCatalog()
                assertEquals(115,encyclopedia.count)
                choose("move")
                choose("seat:4")
                snap("03-core-"+lang.code)
                choose("exit")
                assertEquals(saved,snapshot())
                assertTrue(mainMenuScreen.isVisible)
                click(this,"skirmish-setup")
                frames()
                assertTrue(skirmishLobbyScreen.isVisible)
                click(this,"startup-back")
                frames()
            }
            store.update { it.copy(enabledContentPacks = listOf(id,DefaultBaseContentPack.ID),
                knownContentPackPaths = mapOf(id to root.toString())) }
            MenuGlHarness.menu(fixture,store) {
                MenuGlHarness.settle(this)
                checkNotNull(packState.composition) { packState.reloadError.orEmpty() }
                click(this,"main-menu-settings")
                frames()
                click(this,"content-tab")
                frames()
                snap("04-manager-"+lang.code)
                click(this,"settings-encyclopedia")
                awaitCatalog()
                val book = encyclopedia
                assertTrue(book.count >= 1500)
                val input = Gdx.input.inputProcessor
                val target = assertNotNull(book.boxes.entries.firstOrNull { it.key.startsWith("unit:") }).value
                val point = viewport.project(target.getCenter(Vector2()))
                input.mouseMoved(point.x.toInt(), Gdx.graphics.height-1-point.y.toInt())
                val started = System.nanoTime()
                repeat(90) {
                    input.scrolled(0f,if (it%2 == 0) 13f else -4f)
                    render()
                    assertTrue(book.boxes.keys.count { it.startsWith("unit:") } in 1..24)
                    assertTrue(book.renderer!!.thumbnailCount <= 64)
                }
                println("90 list frames ms " + (System.nanoTime()-started)/1e6)
                repeat(6) { render() }
                snap("05-scroll-"+lang.code)
                choose("search")
                "rangerX".forEach { input.keyTyped(it) }
                frames()
                assertEquals("sentinel",book.current?.id)
                choose("unit:sentinel")
                choose("seat:7")
                choose("idle")
                snap("06-cost-"+lang.code)
                choose("move")
                choose("angle")
                assertTrue(book.angle in 178f..182f)
                choose("clear")
                snap("07-walk-"+lang.code)
                choose("attack")
                choose("seat:1")
                val model = book.boxes.getValue("model")
                val right = viewport.project(model.getCenter(Vector2()))
                input.mouseMoved(right.x.toInt(),Gdx.graphics.height-1-right.y.toInt())
                input.scrolled(0f,2f)
                frames()
                snap("08-weapons-"+lang.code)
                input.scrolled(0f,100f)
                frames()
                snap("09-link-"+lang.code)
                choose("link:shield")
                assertEquals("shield",book.current?.id)
                assertTrue(book.current!!.hidden)
                snap("10-hidden-"+lang.code)
                input.scrolled(0f,100f)
                frames()
                choose("link:sample")
                assertEquals("sample",book.current?.id)
                choose("history")
                assertEquals("shield",book.current?.id)
                choose("history")
                assertEquals("sentinel",book.current?.id)
                choose("search")
                "yard".forEach { input.keyTyped(it) }
                frames()
                choose("unit:yard")
                input.mouseMoved(right.x.toInt(),Gdx.graphics.height-1-right.y.toInt())
                input.scrolled(0f,100f)
                frames()
                snap("11-factory-"+lang.code)
                val chips = book.boxes.keys.filter { it == "link:shield" || it == "link:helper" || it.startsWith("chip:") && it.endsWith(":shield") }
                assertEquals(3,chips.size)
                for (chip in chips) {
                    choose(chip)
                    assertTrue(book.current!!.hidden)
                    choose("history")
                    assertEquals("yard",book.current?.id)
                }
                choose("clear")
                val previous = book.renderer!!
                assertTrue(previous.resident.isNotEmpty() && previous.thumbnailCount > 0)
                choose("packs")
                snap("12-packs-"+lang.code)
                choose("pack:1")
                assertTrue(previous.resident.isEmpty() && previous.thumbnailCount == 0)
                val last = book.renderer!!
                choose("exit")
                assertFalse(book.active)
                assertTrue(last.resident.isEmpty() && last.thumbnailCount == 0)
                assertTrue(settingsScreen.isVisible)
            }
        }
    }

    private fun BootstrapScreen.frames() = repeat(4) { render() }

    private fun BootstrapScreen.awaitCatalog() {
        assertTrue(encyclopedia.active)
        val start = System.nanoTime()
        while (encyclopedia.renderer == null) {
            check(System.nanoTime()-start < 25_000_000_000L)
            render()
            Thread.sleep(3)
        }
        repeat(10) { render() }
    }

    private fun BootstrapScreen.choose(key: String) {
        val boxes = encyclopedia.boxes
        click(this,checkNotNull(boxes[key]) { "$key ${boxes.keys}" })
        frames()
    }
}
