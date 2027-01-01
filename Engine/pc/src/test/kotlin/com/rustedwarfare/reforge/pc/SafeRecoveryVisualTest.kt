package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.UserSettingsStore
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.pc.MenuGlHarness.click
import com.rustedwarfare.reforge.pc.MenuGlHarness.settle
import com.rustedwarfare.reforge.pc.MenuGlHarness.snap
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import kotlin.test.*

@Tag("gl-visual")
class SafeRecoveryVisualTest {
    @Test fun rebuildingPresentationIsNotAnotherColdStart() = MenuGlHarness.run {
        ResourceImagePackApplicationFixture().use { fixture ->
            val store = UserSettingsStore(fixture.root.resolve("settings.json"))
            val id = "phase-six-a.json"
            val path = MenuGlHarness.repo.resolve("SimulationTest/public/inputs/phase-six-a-sandbox/json/package").toString()
            store.update { it.copy(enabledContentPacks = listOf(id, DefaultBaseContentPack.ID), knownContentPackPaths = mapOf(id to path)) }
            val marker = fixture.root.resolve("mod-load.journal")
            ModLoadJournal(fixture.root).begin(listOf(ModLoadJournal.Item(id, id, path)))
            MenuGlHarness.menu(fixture, store, android = true) {
                assertTrue(safeRecovery.active)
                pause()
                resume()
                assertTrue(!packState.busy && Files.exists(marker))
                assertTrue(safeRecovery.active && packState.enabledPackages.isEmpty())
                repeat(2) { render() }
                click(this, safeRecovery.review)
                packSettings.reloadEnabled()
                assertTrue(Files.exists(marker))
                pause()
                resume()
                assertTrue(Files.exists(marker))
                assertFalse(safeRecovery.active)
                settle(this)
                assertEquals(listOf(id), packState.enabledPackages.map { it.id })
                assertFalse(Files.exists(marker))
            }
        }
    }

    @Test fun interruptedLoadKeepsGuardAcrossRestartsAndPersistsEditsImmediately() = MenuGlHarness.run {
        for (lang in UiLanguage.entries) ResourceImagePackApplicationFixture().use { fixture ->
            val file = fixture.root.resolve("settings.json")
            val store = UserSettingsStore(file)
            val good = "phase-six-a.json"
            val bad = "frontier.stations"
            val known = mapOf(good to MenuGlHarness.repo.resolve("SimulationTest/public/inputs/phase-six-a-sandbox/json/package").toString(),
                bad to fixture.root.resolve("missing").toString())
            val original = store.update { it.copy(language = lang, enabledContentPacks = known.keys.toList() + DefaultBaseContentPack.ID,
                knownContentPackPaths = known) }
            val marker = fixture.root.resolve("mod-load.journal")
            ModLoadJournal(fixture.root).begin(known.map { (id, path) ->
                ModLoadJournal.Item(id, if (id == good) "Sandbox" else "Frontier Stations", path)
            })
            MenuGlHarness.menu(fixture, store) {
                assertTrue(safeRecovery.active)
                assertTrue(packState.enabledPackages.isEmpty() && packState.composition == null && !packState.busy)
                assertTrue(Files.exists(marker))
            }
            MenuGlHarness.menu(fixture, UserSettingsStore(file)) {
                assertTrue(safeRecovery.active)
                assertTrue(packState.enabledPackages.isEmpty())
                snap("recovery-${lang.code}")
                click(this, safeRecovery.review)
                repeat(4) { render() }
                assertFalse(safeRecovery.active)
                assertEquals(original.enabledContentPacks, packSettings.buildSettingsContentPackEntries().filter { it.enabled }.map { it.id })
                snap("manager-${lang.code}")
                click(this, "content-pack-disable:$bad")
                repeat(3) { render() }
                assertFalse(packState.busy)
                assertEquals(listOf(good, DefaultBaseContentPack.ID), UserSettingsStore(file).effective.enabledContentPacks)
                assertEquals(known, UserSettingsStore(file).effective.knownContentPackPaths)
            }
            MenuGlHarness.menu(fixture, UserSettingsStore(file)) {
                assertTrue(safeRecovery.active && !packState.busy)
                click(this, safeRecovery.review)
                repeat(4) { render() }
                assertFalse(packSettings.buildSettingsContentPackEntries().single { it.id == bad }.enabled)
                click(this, "content-reload")
                assertTrue(Files.exists(marker))
                settle(this)
                assertNull(packState.reloadError)
                assertFalse(Files.exists(marker))
                assertEquals(listOf(good), packState.enabledPackages.map { it.id })
                assertEquals(listOf(good, DefaultBaseContentPack.ID), UserSettingsStore(file).effective.enabledContentPacks)
                assertEquals(known, UserSettingsStore(file).effective.knownContentPackPaths)
            }
            if (lang == UiLanguage.ZH) {
                MenuGlHarness.menu(fixture, UserSettingsStore(file)) {
                    settle(this)
                    assertFalse(safeRecovery.active)
                    assertEquals(listOf(good), packState.enabledPackages.map { it.id })
                    assertFalse(Files.exists(marker))
                    var summary = ""
                    offline.clipboard = { summary = it }
                    assertTrue(offline.copy())
                    assertContains(summary, "resources=" + com.rustedwarfare.reforge.client.UserSettings.BASE_RESOURCE_PACK_ID)
                    val mounted = summary.lineSequence().first { it.startsWith("compatibility=") }
                    assertFalse("BLOCKED_ERROR" in mounted)
                    packSettings.setSettingsContentPackEnabled(bad, true)
                    assertTrue(Files.exists(marker))
                    settle(this)
                    assertNotNull(packState.reloadError)
                    assertTrue(offline.copy())
                    assertContains(summary, mounted)
                    assertContains(summary, "latestAttempt=BLOCKED_ERROR")
                    assertFalse(Files.exists(marker))
                }
                ModLoadJournal(fixture.root).begin(listOf(ModLoadJournal.Item(good, good, known.getValue(good))))
                MenuGlHarness.menu(fixture, UserSettingsStore(file)) {
                    var summary = ""
                    offline.clipboard = { summary = it }
                    click(this, safeRecovery.review)
                    repeat(3) { render() }
                    assertTrue(offline.copy())
                    assertContains(summary, "recovery=true")
                    packSettings.setSettingsContentPackEnabled(bad, true)
                    packSettings.reloadEnabled()
                    settle(this)
                    assertNotNull(packState.reloadError)
                    assertTrue(offline.copy())
                    assertContains(summary, "recovery=true")
                    assertTrue(Files.exists(marker))
                    assertContains(summary, "latestAttempt=BLOCKED_ERROR")
                    packSettings.setSettingsContentPackEnabled(bad, false)
                    settingsScreen.refreshPackLists()
                    repeat(3) { render() }
                    click(this, "content-pack-disable:$good")
                    repeat(3) { render() }
                    click(this, "content-reload")
                    settle(this)
                    assertTrue(offline.copy())
                    assertContains(summary, "recovery=false")
                    assertContains(summary, "content=reforge:core")
                }
                store.update { original }
                MenuGlHarness.menu(fixture, UserSettingsStore(file)) {
                    settle(this)
                    assertNotNull(packState.reloadError)
                    assertFalse(safeRecovery.active || Files.exists(marker))
                }
            }
        }
    }
}
