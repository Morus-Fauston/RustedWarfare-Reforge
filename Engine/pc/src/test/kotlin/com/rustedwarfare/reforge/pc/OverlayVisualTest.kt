package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.math.Vector2
import com.rustedwarfare.reforge.client.replay.*
import com.rustedwarfare.reforge.client.outgame.SkirmishWinMode
import com.rustedwarfare.reforge.client.save.ReplayLaunchSummary
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.core.sim.script.*
import com.rustedwarfare.reforge.pc.MenuGlHarness.click
import com.rustedwarfare.reforge.pc.MenuGlHarness.snap
import org.junit.jupiter.api.Tag
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.*

@Tag("gl-visual")
class OverlayVisualTest {
    @Test fun modalOwnershipAndTheme() = MenuGlHarness.run {
        ResourceImagePackApplicationFixture().use { fixture ->
            val store = UserSettingsStore(fixture.root.resolve("settings.json"))
            MenuGlHarness.menu(fixture, store) {
                MenuGlHarness.settle(this)
                val input = Gdx.input.inputProcessor
                fun step() = repeat(3) { render() }
                fun key(code: Int) {
                    assertTrue(input.keyDown(code))
                    input.keyUp(code)
                    step()
                }
                fun warning(): CompletableFuture<Boolean> {
                    val risk = ScriptHazard(ScriptHazardKind.FEEDBACK,
                        listOf(ScriptSourcePos("mission.rwcmd", 17, 1), ScriptSourcePos("defense.rwh", 51, 2)))
                    val response = CompletableFuture.supplyAsync { imports.modal.awaitImport(listOf(risk)) }
                    val start = System.nanoTime()
                    while (!imports.modal.active) {
                        render()
                        check(System.nanoTime() - start < 5_000_000_000L)
                    }
                    step()
                    return response
                }
                for (theme in BuiltInUiThemeId.entries) {
                    setBuiltInTheme(theme)
                    val prefix = theme.code + "-"
                    step()
                    click(this, "main-menu-encyclopedia")
                    step()
                    val deadline = System.nanoTime() + 10_000_000_000L
                    while (encyclopedia.renderer == null || "search" !in encyclopedia.boxes) {
                        render()
                        check(System.nanoTime() < deadline)
                    }
                    click(this, encyclopedia.boxes.getValue("search"))
                    assertTrue(encyclopedia.search)
                    val first = warning()
                    assertFalse(encyclopedia.search)
                    click(this, encyclopedia.boxes.getValue("exit"))
                    assertTrue(encyclopedia.active && imports.modal.active)
                    snap(prefix + "hazard")
                    key(Input.Keys.ENTER)
                    assertFalse(first.get(2, TimeUnit.SECONDS))
                    val second = warning()
                    key(Input.Keys.TAB)
                    key(Input.Keys.ENTER)
                    assertTrue(second.get(2, TimeUnit.SECONDS))
                    val third = warning()
                    key(Input.Keys.ESCAPE)
                    assertFalse(third.get(2, TimeUnit.SECONDS))
                    assertTrue(encyclopedia.active)
                    key(Input.Keys.ESCAPE)
                    safeRecovery.show(listOf(ModLoadJournal.Item("sandbox", "Sandbox", "content")))
                    step()
                    snap(prefix + "recovery")
                    key(Input.Keys.ESCAPE)
                    assertFalse(safeRecovery.active)
                    saveControls.show(false)
                    step()
                    assertTrue(saveControls.open)
                    snap(prefix + "save")
                    replayControls.show()
                    step()
                    assertTrue(replayControls.open)
                    assertTrue(input.touchDown(1, 1, 1, Input.Buttons.LEFT))
                    assertTrue(input.touchUp(1, 1, 1, Input.Buttons.LEFT))
                    key(Input.Keys.ESCAPE)
                    assertTrue(saveControls.open && !replayControls.open)
                    key(Input.Keys.ESCAPE)
                    assertFalse(saveControls.open)

                    val files = List(20) { n ->
                        val name = "海滩登陆 " + (n + 1)
                        ReplayListEntry(fixture.root.resolve("$name.rwrereplay"), name, null,
                            ReplayLaunchSummary("beach", "Beach landing", SkirmishWinMode.STANDARD, false, false, 1L, 2, 1),
                            1735689600000L, 128000L, ReplayCompatibilityStatus.COMPATIBLE,
                            true, false, n == 1, false, n == 1, "Beach landing")
                    }
                    val menu = ReplayManagerMenu(files, 19, 20, 1)
                    replayControls.installMenuForHeadlessTest(menu)
                    step()
                    snap(prefix + "replays")
                    val up = assertNotNull(replayControls.targetRectForTest(ReplayMenuTarget(ReplayMenuAction.SCROLL_DOWN)))
                    val point = stage.stageToScreenCoordinates(Vector2(up.x + up.width * .5f, up.y + 400f))
                    fun drag(p: Vector2) {
                        val x = p.x.toInt()
                        val y = p.y.toInt()
                        input.mouseMoved(x, y)
                        input.touchDown(x, y, 0, Input.Buttons.LEFT)
                        input.touchDragged(x, y + 120, 0)
                        input.touchUp(x, y + 120, 0, Input.Buttons.LEFT)
                        step()
                    }
                    drag(point)
                    assertTrue(menu.scrollIndex > 0)
                    click(this, assertNotNull(replayControls.targetRectForTest(
                        ReplayMenuTarget(ReplayMenuAction.RENAME, menu.scrollIndex))))
                    step()
                    assertNotNull(menu.renameDialog)
                    snap(prefix + "rename")
                    key(Input.Keys.ESCAPE)
                    assertNotNull(menu.renameDialog)
                    key(Input.Keys.ESCAPE)
                    key(Input.Keys.ESCAPE)
                    assertFalse(replayControls.open)
                    click(this, "main-menu-settings")
                    step()
                    click(this, "settings-nav-about")
                    step()
                    val panel = settingsScreen.about
                    assertTrue(panel.isVisible)
                    val start = panel.offset
                    assertEquals(0, start)
                    val track = stage.stageToScreenCoordinates(
                        panel.localToStageCoordinates(Vector2(panel.width - 9f, panel.listTop - 6f)))
                    drag(track)
                    check(panel.offset > start) { "panel=${panel.x},${panel.y} track=$track offset=${panel.offset}" }
                    assertFalse(panel.viewer.isVisible)
                    snap(prefix + "about")
                    input.mouseMoved(track.x.toInt(), track.y.toInt())
                    input.scrolled(0f, -100f)
                    step()
                    assertEquals(0, panel.offset)
                    key(Input.Keys.ESCAPE)
                    assertTrue(mainMenuScreen.isVisible)
                }
            }
        }
    }
}
