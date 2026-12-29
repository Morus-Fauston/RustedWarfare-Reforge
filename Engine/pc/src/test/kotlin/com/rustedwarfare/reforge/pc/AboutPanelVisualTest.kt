package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import org.junit.jupiter.api.Tag
import java.nio.file.Path
import kotlin.test.*

@Tag("gl-visual")
class AboutPanelVisualTest {
    @Test fun inspectScrollCopyAndUseInMatchLayout() = MenuGlHarness.run {
        ResourceImagePackApplicationFixture().use { fixture ->
            for (language in UiLanguage.entries) {
                val store = UserSettingsStore(fixture.root.resolve("settings.json"))
                store.update { it.copy(language = language, touchPresetChosen = true) }
                val mobile = language == UiLanguage.EN
                MenuGlHarness.menu(fixture, store, android = mobile) {
                    var copied = ""
                    var folder: Path? = null
                    openLogDirectory = { folder = it }
                    offline.clipboard = { copied = it }
                    MenuGlHarness.click(this, "main-menu-settings")
                    repeat(3) { render() }
                    MenuGlHarness.click(this, "settings-nav-about")
                    repeat(3) { render() }
                    val panel = settingsScreen.about
                    fun snap(id: String) {
                        repeat(2) { render() }
                        MenuGlHarness.snap("${language.code}-$id")
                    }
                    fun point(actor: Actor, y: Float): Vector2 = stage.stageToScreenCoordinates(
                        actor.localToStageCoordinates(Vector2(actor.width * 0.44f, y)),
                    )
                    assertTrue(panel.isVisible)
                    snap("01-empty")
                    val source = BgmAudioSource.Classpath("fixtures/credit-only.ogg")
                    val tracks = listOf("First Light", "Desert Crossing").mapIndexed { i, title ->
                        ResolvedBgmTrack(ResourceId.parse("demo:bgm/$i"), source,
                            providerPackId = "demo:music", title = title, artist = "Studio Demo")
                    }
                    bgmController.applyCatalog(ResourceBgmComposer.Resolved(listOf("demo:music"), mapOf(BgmSlot.MATCH to tracks)))
                    snap("02-credits")
                    assertEquals("Desert Crossing — Studio Demo", panel.creditLines().last())
                    val input = Gdx.input.inputProcessor
                    val p = point(panel, panel.listTop - 20f)
                    val px = p.x.toInt()
                    val py = p.y.toInt()
                    input.mouseMoved(px, py)
                    input.scrolled(0f, 6f)
                    assertTrue(panel.offset > 0)
                    val old = panel.offset
                    input.touchDown(px, py, 0, 0)
                    input.touchDragged(px, py - 85, 0)
                    input.touchUp(px, py - 85, 0, 0)
                    assertTrue(panel.offset > old)
                    snap("03-scroll")
                    MenuGlHarness.click(this, "settings-view-third-party")
                    snap("04-document")
                    assertTrue(panel.viewer.isVisible)
                    input.mouseMoved(720, 450)
                    input.scrolled(0f, 3f)
                    assertTrue(panel.viewer.offset > 0)
                    MenuGlHarness.click(this, "settings-about-doc-close")
                    snap("05-return")
                    assertFalse(panel.viewer.isVisible)
                    MenuGlHarness.click(this, "settings-copy-diagnostics")
                    snap("06-copied")
                    for (token in listOf("resources=", "content=", "compatibility=", "recovery=", "chip=", "recent:", "start ")) {
                        assertContains(copied, token)
                    }
                    assertFalse(copied.contains(System.getProperty("user.home")))
                    assertEquals(!mobile, panel.open.isVisible)
                    if (!mobile) {
                        MenuGlHarness.click(this, "settings-open-logs")
                        assertEquals(fixture.root.resolve("logs"), folder)
                    }
                    settingsScreen.inMatchMode = true
                    settingsScreen.syncControlsFromStore()
                    copied = ""
                    panel.copy.triggerClick()
                    assertContains(copied, ReforgeVersion.DISPLAY_VERSION)
                    assertTrue(settingsScreen.drawnActions().none { it.actionId == "settings-benchmark" })
                    snap("07-in-match-mode")
                }
            }
        }
    }
}
