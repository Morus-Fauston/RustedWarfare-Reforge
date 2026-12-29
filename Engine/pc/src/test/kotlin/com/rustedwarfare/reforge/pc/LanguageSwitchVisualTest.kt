package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.math.Vector2
import com.rustedwarfare.reforge.client.UserSettingsStore
import com.rustedwarfare.reforge.client.assets.UiFontSet
import com.rustedwarfare.reforge.client.assets.UiStrings
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import kotlin.test.*

@Tag("gl-visual")
class LanguageSwitchVisualTest {
    @Test fun switchInGeneralAndReturnToMenu() = MenuGlHarness.run {
        ResourceImagePackApplicationFixture().use { fixture ->
            val dir = Files.createDirectories(fixture.root.resolve("lang"))
            Gdx.files.classpath(UiFontSet.MONO_FONT_PATH).read().use { Files.copy(it, dir.resolve("Test.ttf")) }
            Files.writeString(dir.resolve("pl.json"), """
                {"name":"Polski","base":"en","font":"Test.ttf","translations":{
                    "settings.language":"Język · Łódź · Мир",
                    "settings.title":"Ustawienia",
                    "settings.nav.general":"Ogólne",
                    "mainMenu.skirmish":"Potyczka",
                    "mainMenu.sandbox":"Piaskownica",
                    "mainMenu.settings":"Ustawienia",
                    "mainMenu.quit":"Wyjdź"
                }}
            """.trimIndent())
            val store = UserSettingsStore(fixture.root.resolve("settings.json"))
            MenuGlHarness.menu(fixture, store) {
                MenuGlHarness.click(this, "main-menu-settings")
                repeat(3) { render() }
                MenuGlHarness.click(this, "settings-language")
                render()
                assertTrue(settingsScreen.languageDropdown.isPopupOpen)
                MenuGlHarness.snap("01-language-options")
                val old = assertNotNull(themeController.fontSet)
                settingsScreen.languageDropdown.select("pl")
                repeat(3) { render() }
                assertEquals("pl", UserSettingsStore(store.file).effective.externalLanguageCode)
                assertEquals("Ustawienia", UiStrings.get("settings.title"))
                val fonts = assertNotNull(themeController.fontSet)
                assertTrue(old.closed)
                assertTrue(fonts.hasCompanion)
                for (font in listOf(fonts.body, fonts.title, fonts.menuItem)) {
                    for (ch in "ŁóźęМир简") {
                        assertEquals(ch.code, assertNotNull(font.data.getGlyph(ch)).id)
                    }
                }
                MenuGlHarness.snap("02-general-polish")
                val back = settingsScreen.topBar.backButtonActor
                val center = stage.stageToScreenCoordinates(back.localToStageCoordinates(Vector2(back.width / 2, back.height / 2)))
                MenuGlHarness.click(center.x.toInt(), center.y.toInt())
                repeat(3) { render() }
                MenuGlHarness.snap("03-menu-polish")
                MenuGlHarness.click(this, "main-menu-settings")
                repeat(3) { render() }
                settingsScreen.languageDropdown.select("en")
                repeat(3) { render() }
                assertTrue(fonts.closed)
                assertFalse(assertNotNull(themeController.fontSet).hasCompanion)
                assertEquals("Settings", UiStrings.get("settings.title"))
                MenuGlHarness.snap("04-general-english")
                Files.write(dir.resolve("Test.ttf"), byteArrayOf(0, 1, 0, 0, 2))
                settingsScreen.languageDropdown.select("pl")
                repeat(2) { render() }
                assertFalse(assertNotNull(themeController.fontSet).hasCompanion)
                assertEquals("Ustawienia", UiStrings.get("settings.title"))
            }
        }
    }
}
