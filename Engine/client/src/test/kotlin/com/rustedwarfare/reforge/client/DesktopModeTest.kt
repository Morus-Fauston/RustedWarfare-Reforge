package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.UserSettings.DisplayMode
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopModeTest {
    @Test fun coldStartAndToggleRememberTheChosenMode() {
        val file = Files.createTempDirectory("display").resolve("settings.json")
        val store = UserSettingsStore(file)
        assertEquals(DisplayMode.WINDOWED, store.effective.displayMode)
        assertEquals(DisplayMode.BORDERLESS, store.effective.toggleDisplay().displayMode)
        for (mode in listOf(DisplayMode.EXCLUSIVE, DisplayMode.BORDERLESS)) {
            store.update { it.withDisplayMode(mode) }
            assertEquals(mode, UserSettingsStore(file).effective.displayMode)
            store.update { it.toggleDisplay() }
            val reopened = UserSettingsStore(file).effective
            assertEquals(DisplayMode.WINDOWED, reopened.displayMode)
            assertEquals(mode, reopened.toggleDisplay().displayMode)
        }
    }
}
