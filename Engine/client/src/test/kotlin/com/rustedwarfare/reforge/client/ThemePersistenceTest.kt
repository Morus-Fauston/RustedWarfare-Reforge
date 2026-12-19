package com.rustedwarfare.reforge.client

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class ThemePersistenceTest {
    @Test fun onlyBasePackThemePersistsAcrossCliOverride(@TempDir root: Path) {
        val file = root.resolve("settings.json")
        UserSettingsStore(file).update { it.copy(themeId = BuiltInUiThemeId.WHITE) }
        val cli = UserSettingsStore(file, UserSettingsStore.CliOverrides(themeId = BuiltInUiThemeId.BONE))
        assertEquals(BuiltInUiThemeId.BONE, cli.effective.themeId)
        cli.update { cli.effective.copy(muted = true) }
        val json = Files.readString(file)
        assertFalse(json.contains("\"themeId\""))
        val saved = UserSettingsStore(file).saved
        assertTrue(saved.muted)
        assertEquals(BuiltInUiThemeId.WHITE, saved.themeId)
        assertEquals("white", saved.optionsForPack(UserSettings.BASE_RESOURCE_PACK_ID)[UserSettings.BASE_THEME_OPTION_ID])
    }
}
