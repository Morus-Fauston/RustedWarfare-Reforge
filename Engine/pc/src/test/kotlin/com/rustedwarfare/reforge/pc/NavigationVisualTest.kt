package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.math.Vector2
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.pc.MenuGlHarness.click
import com.rustedwarfare.reforge.pc.MenuGlHarness.snap
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

@Tag("gl-visual")
class NavigationVisualTest {
    private fun BootstrapScreen.frames() = repeat(5) { render() }

    private fun BootstrapScreen.until(note: String, ready: () -> Boolean) {
        val start = System.nanoTime()
        while (!ready()) {
            check(System.nanoTime() - start < 30_000_000_000L) {
                "$note / ${packState.reloadError} / ${visualState?.error} / ${encyclopedia.count}"
            }
            render()
            Thread.sleep(3)
        }
        frames()
    }

    @Test fun coldStartThemesAndSamples(@TempDir root: Path) = MenuGlHarness.run {
        referenceFleet(root)
        ResourceImagePackApplicationFixture().use { fixture ->
            val store = UserSettingsStore(fixture.root.resolve("settings.json"))
            MenuGlHarness.menu(fixture, store) {
                MenuGlHarness.settle(this)
                assertNull(packState.composition)
                click(this, "main-menu-encyclopedia")
                val book = encyclopedia
                until("base") { book.renderer != null }
                val selected = assertNotNull(book.current).id
                val first = assertNotNull(book.renderer)
                // The replacement pack also defines the selected ID, with its own sprite.
                java.nio.file.Files.writeString(root.resolve("carry.ini"),
                    "[core]\nname: $selected\nmaxHp: 300\nmass: 40\nradius: 14\n[graphics]\nimage: pod.png\ntotal_frames: 2")
                assertTrue(packSettings.reload.request(listOf(root)))
                until("content") {
                    check(packState.reloadError == null) { packState.reloadError.orEmpty() }
                    !packState.busy && book.count > 1200
                }
                assertTrue(book.active)
                assertEquals(selected, book.current?.id)
                assertTrue(first.resident.isEmpty())
                val second = assertNotNull(book.renderer)
                assertTrue(selected in second.resident)
                assertEquals(300.0, assertNotNull(book.current?.definition?.maximumHealth))
                val visual = assertNotNull(visualState)
                until("visual setup") { pollVisualStateForTest(); !visual.busy }
                val pack = fixture.create("owned:refresh", listOf(OwnPackImage("reforge:units/c_tank/body")))
                val previousAssets = visual.latestPreparedAssets
                visual.importImagePack(pack.manifest)
                until("import") { pollVisualStateForTest(); !visual.busy }
                assertNull(visual.error)
                visual.setEnabled("owned:refresh", true)
                visual.apply()
                until("apply") { pollVisualStateForTest(); !visual.busy }
                assertNull(visual.error)
                assertNotSame(previousAssets, visual.latestPreparedAssets)
                assertNotSame(second, book.renderer)
                assertTrue(second.resident.isEmpty())
                assertEquals(selected, book.current?.id)
                assertTrue(selected in assertNotNull(book.renderer).resident)
                click(this, book.boxes.getValue("exit"))
                frames()
                assertTrue(mainMenuScreen.isVisible)

                for (theme in BuiltInUiThemeId.entries) {
                    setBuiltInTheme(theme)
                    frames()
                    assertEquals(theme, currentBuiltInThemeId)
                    mainMenuScreen.selectMenuIndex(1)
                    frames()
                    val prefix = theme.code + "-"
                    snap(prefix + "home")
                    click(this, "main-menu-encyclopedia")
                    until("index") { book.renderer != null && book.count > 1200 }
                    val input = Gdx.input.inputProcessor
                    fun choose(id: String) {
                        click(this, book.boxes.getValue(id))
                        frames()
                    }
                    snap(prefix + "list")
                    choose("search")
                    "rangerX".forEach { input.keyTyped(it) }
                    frames()
                    choose("unit:sentinel")
                    assertTrue("sentinel" in assertNotNull(book.renderer).resident)
                    choose("attack")
                    snap(prefix + "cost")
                    val point = viewport.project(book.boxes.getValue("model").getCenter(Vector2()))
                    input.mouseMoved(point.x.toInt(), Gdx.graphics.height - 1 - point.y.toInt())
                    input.scrolled(0f, 2f)
                    frames()
                    snap(prefix + "weapons")
                    input.scrolled(0f, 100f)
                    frames()
                    snap(prefix + "links")
                    choose("link:shield")
                    input.touchDown(0, 0, 0, Input.Buttons.BACK)
                    frames()
                    assertEquals("sentinel", book.current?.id)
                    input.scrolled(0f, 100f)
                    frames()
                    choose("link:shield")
                    input.keyDown(Input.Keys.ESCAPE)
                    input.keyUp(Input.Keys.ESCAPE)
                    frames()
                    assertFalse(book.active)
                    assertTrue(mainMenuScreen.isVisible)

                    click(this, "skirmish-setup")
                    frames()
                    assertTrue(MapCategory.STANDARD.accepts(skirmishLobbyState.selectedMap))
                    assertFalse("lobby-encyclopedia" in (automationStatus()["uiButtons"] as Map<*, *>))
                    snap(prefix + "lobby")
                    click(this, "skirmish-maps")
                    frames()
                    val picker = mapPickerScreen
                    picker.categories.select(MapCategory.CAMPAIGN)
                    until("map tiles") { picker.visibleEntries().size == 6 && picker.uploadedHandles().size == 6 }
                    assertEquals(0, picker.companionCount)
                    assertTrue(picker.visibleEntries().all { it.sampleBadge != null })
                    snap(prefix + "maps")
                    click(this, "startup-back")
                    frames()
                    click(this, "startup-back")
                    frames()
                    assertTrue(mainMenuScreen.isVisible)
                }
                assertTrue(Gdx.graphics.setWindowedMode(960, 640))
                resize(Gdx.graphics.width, Gdx.graphics.height)
                setUserScaleMultiplier(1.5f)
                for (theme in BuiltInUiThemeId.entries) {
                    setBuiltInTheme(theme)
                    frames()
                    assertEquals(960, Gdx.graphics.width)
                    assertEquals(1.5f, currentUserScaleMultiplier)
                    assertTrue(mainMenuScreen.logoActor.top <= stage.height)
                    assertTrue(mainMenuScreen.logoActor.y > mainMenuScreen.rowActorForTest(0).top)
                    assertTrue(mainMenuScreen.logoActor.right + 16f <= mainMenuScreen.projectTitleLeft)
                    snap(theme.code + "-compact")
                }
            }
        }
    }
}
