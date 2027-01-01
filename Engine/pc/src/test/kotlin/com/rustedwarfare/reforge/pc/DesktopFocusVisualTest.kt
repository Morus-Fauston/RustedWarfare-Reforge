package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input.Keys
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Graphics
import com.badlogic.gdx.utils.Os
import com.badlogic.gdx.utils.SharedLibraryLoader
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.UserSettings.DisplayMode
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.replay.*
import com.rustedwarfare.reforge.pc.MenuGlHarness.click
import com.rustedwarfare.reforge.pc.MenuGlHarness.snap
import org.junit.jupiter.api.Tag
import org.lwjgl.glfw.GLFW.*
import org.lwjgl.glfw.GLFWNativeWin32
import org.lwjgl.system.JNI
import org.lwjgl.system.windows.WindowsLibrary
import java.nio.file.Path
import kotlin.test.*

@Tag("gl-visual")
class DesktopFocusVisualTest {
    private val native get() = SharedLibraryLoader.os == Os.Windows
    private val input get() = Gdx.input.inputProcessor
    private val handle get() = (Gdx.graphics as Lwjgl3Graphics).window.windowHandle

    private fun originalContext(): Long {
        if (!native) return 0
        val lib = WindowsLibrary("imm32.dll")
        try {
            val hwnd = GLFWNativeWin32.glfwGetWin32Window(handle)
            val context = JNI.callPP(hwnd, lib.getFunctionAddress("ImmGetContext"))
            assertNotEquals(0L, context)
            JNI.callPPI(hwnd, context, lib.getFunctionAddress("ImmReleaseContext"))
            return context
        } finally { lib.free() }
    }

    private fun tap(key: Int) {
        input.keyDown(key)
        input.keyUp(key)
    }

    private fun BootstrapScreen.frames() = repeat(4) { render() }

    private fun BootstrapScreen.awaitReady(condition: () -> Boolean) {
        val start = System.nanoTime()
        while (!condition()) {
            check(System.nanoTime() - start < 30_000_000_000L) { launchCoordinator.loadError.toString() }
            render()
            Thread.sleep(4)
        }
        frames()
    }

    @Test fun platformAndLanguage() = MenuGlHarness.run {
        ResourceImagePackApplicationFixture().use { fixture ->
            val store = UserSettingsStore(fixture.root.resolve("settings.json"))
            for (android in listOf(false, true)) {
                store.update { it.copy(language = UiLanguage.EN, touchPresetChosen = true) }
                MenuGlHarness.menu(fixture, store, android) {
                    click(this, "main-menu-settings")
                    frames()
                    settingsScreen.selectCategory(SettingsCategory.VIDEO)
                    frames()
                    val widget = settingsScreen.sectionControls.displayMode
                    assertEquals(!android, widget.isVisible)
                    assertEquals(android, widget.parent == null)
                    if (!android) snap("settings-en")
                }
            }
        }
    }

    @Test fun nativeWindowAndEditors() = MenuGlHarness.run {
        PcWindowAndImeBridge(windows = false).use {
            it.focus(true, 50, 60, 18)
            it.focus(false, 0, 0, 0)
            assertEquals(0L, it.context())
        }
        val original = originalContext()
        val window = PcWindowAndImeBridge(exclusiveAvailable = { error("No video modes") })
        ResourceImagePackApplicationFixture().use { fixture ->
            val store = UserSettingsStore(fixture.root.resolve("settings.json"))
            MenuGlHarness.menu(fixture, store) {
                desktopWindow = window
                frames()
                assertEquals(0L, window.context())
                click(this, "main-menu-settings")
                frames()
                settingsScreen.selectCategory(SettingsCategory.VIDEO)
                frames()
                snap("settings-zh")
                val control = settingsScreen.sectionControls.displayMode
                assertEquals(DisplayMode.WINDOWED, control.selected)
                val before = window.bounds()
                tap(Keys.UNKNOWN)
                assertEquals(DisplayMode.WINDOWED, store.effective.displayMode)
                assertEquals(before, window.bounds())
                control.select(DisplayMode.EXCLUSIVE)
                assertEquals(DisplayMode.EXCLUSIVE, store.effective.displayMode)
                frames()
                assertEquals(DisplayMode.BORDERLESS, store.effective.displayMode)
                assertEquals(DisplayMode.BORDERLESS, control.selected)
                assertEquals(GLFW_FALSE, glfwGetWindowAttrib(handle, GLFW_DECORATED))
                input.keyDown(Keys.ALT_LEFT)
                input.keyDown(Keys.ENTER)
                input.keyTyped('\r')
                input.keyUp(Keys.ENTER)
                tap(Keys.ENTER)
                input.keyUp(Keys.ALT_LEFT)
                frames()
                assertEquals(before, window.bounds())
                assertEquals(DisplayMode.WINDOWED, store.effective.displayMode)
                settingsScreen.selectCategory(SettingsCategory.CONTENT_PACKS)
                val manager = settingsScreen.contentPackManager
                manager.showPathImportBar = true
                frames()
                val field = assertNotNull(manager.pathInput.textField)
                stage.keyboardFocus = field
                edit("path", original, window) { field.text }
                assertNull(stage.keyboardFocus)
                stage.keyboardFocus = field
                field.text = "地图".repeat(90)
                field.cursorPosition = field.text.length
                frames()
                val right = window.candidate?.first
                field.cursorPosition = 0
                frames()
                if (native) assertTrue(checkNotNull(right) > checkNotNull(window.candidate).first + 50)
                click(2, 2)
                assertNull(stage.keyboardFocus)
                assertEquals(0L, window.context())
                assertTrue(settingsScreen.isVisible)
                tap(Keys.ESCAPE)
                frames()
                assertFalse(settingsScreen.isVisible)

                val panel = ReplayManagerMenu(emptyList(), 0, 5, 0)
                val dialog = ReplayRenameDialogState(0, Path.of("match.rwrereplay"), "")
                panel.renameDialog = dialog
                replayControls.installMenuForHeadlessTest(panel)
                frames()
                edit("rename", original, window) { dialog.text }
                assertSame(dialog, panel.renameDialog)
                click(this, dialog.field)
                assertEquals(original, window.context())
                replayControls.close()
                assertEquals(0L, window.context())
                dialog.editing = false
                replayControls.installMenuForHeadlessTest(panel)
                tap(Keys.ESCAPE)
                assertNull(panel.renameDialog)
                replayControls.close()
                frames()

                click(this, "main-menu-encyclopedia")
                awaitReady { encyclopedia.renderer != null }
                click(this, encyclopedia.boxes.getValue("search"))
                edit("search", original, window) { encyclopedia.query }
                assertTrue(encyclopedia.active)
                tap(Keys.ESCAPE)
                assertFalse(encyclopedia.active)
                frames()
                assertTrue(mainMenuScreen.isVisible)
                click(this, "skirmish-setup")
                frames()
                val state = skirmishLobbyState
                state.moreRules = state.moreRules.copy(developerMode = true)
                launchCoordinator.launchFromSkirmishLobby(state.buildLaunchConfig())
                awaitReady { activeMatchSession?.canDeploy == true }
                assertEquals(0L, window.context())
                val received = mutableListOf<Int>()
                val monitor = object : com.badlogic.gdx.InputAdapter() {
                    override fun keyDown(keycode: Int): Boolean {
                        received.add(keycode)
                        return false
                    }
                }
                textFocus.addProcessor(0, monitor)
                for (key in "WASDBQCRFVDJ") {
                    tap(Keys.valueOf(key.toString()))
                    assertEquals(0L, window.context())
                }
                frames()
                textFocus.removeProcessor(monitor)
                assertEquals("WASDBQCRFVDJ".map { Keys.valueOf(it.toString()) }, received)
                snap("hud-before")
                tap(Keys.F11)
                frames()
                assertEquals(DisplayMode.BORDERLESS, store.effective.displayMode)
                assertEquals(window.bounds().width, viewport.screenWidth)
                assertEquals(window.bounds().height, viewport.screenHeight)
                snap("hud-borderless")
                tap(Keys.F11)
                frames()
                assertEquals(before, window.bounds())
                assertEquals(before.width, viewport.screenWidth)
                assertEquals(before.height, viewport.screenHeight)
                snap("hud-after")
                tap(Keys.SLASH)
                frames()
                assertTrue(inGameScreen.commandConsoleOpen)
                val command = inGameScreen.commandField
                input.keyTyped('测')
                resize(3200, 640)
                val wide = command.x
                resize(960, 640)
                assertTrue(command.x < wide && command.x >= 0f && command.right <= stage.width)
                assertSame(command, stage.keyboardFocus)
                resize(Gdx.graphics.width, Gdx.graphics.height)
                tap(Keys.F11)
                frames()
                assertSame(command, stage.keyboardFocus)
                assertEquals("测", command.text)
                tap(Keys.F11)
                frames()
                assertSame(command, stage.keyboardFocus)
                assertEquals("测", command.text)
                tap(Keys.BACKSPACE)
                edit("console", original, window) { inGameScreen.commandField.text }
                assertTrue(inGameScreen.commandConsoleOpen)
                tap(Keys.ESCAPE)
                assertFalse(inGameScreen.commandConsoleOpen)
                tap(Keys.SLASH)
                frames()
                pause()
                assertFalse(inGameScreen.commandConsoleOpen)
                assertEquals(0L, window.context())
            }
        }
        assertEquals(original, originalContext())
    }

    private fun BootstrapScreen.edit(
        name: String, original: Long, window: PcWindowAndImeBridge, text: () -> String,
    ) {
        frames()
        assertEquals(original, window.context(), name)
        "中文输入测试甲乙丙丁".forEach { input.keyTyped(it) }
        input.keyDown(Keys.BACKSPACE)
        input.keyTyped('\b')
        repeat(6) { textFocus.tick(0.08f) }
        input.keyUp(Keys.BACKSPACE)
        frames()
        assertTrue(text().contains("中文输入") && text().length in 5..8, "$name " + text())
        if (native) {
            val (x, y) = assertNotNull(window.candidate, name)
            assertTrue(x in 1..Gdx.graphics.width && y in 1..Gdx.graphics.height)
            println("$name candidate $x,$y")
        }
        snap(name)
        tap(Keys.ESCAPE)
        assertEquals(0L, window.context(), name)
        frames()
    }
}
