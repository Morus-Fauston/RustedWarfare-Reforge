package com.rustedwarfare.reforge.android

import com.rustedwarfare.reforge.client.InputControlMode
import com.rustedwarfare.reforge.client.UserSettingsStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Host unit tests for `ENG-P024-009` Android external mouse/keyboard detection and
 * `ENG-P041-005` unified physical-keyboard `settings.json` keybinding persistence on Android.
 */
class EngP024009AndroidExternalInputTest {

    @Test
    fun `detects physical mouse and alphabetic keyboard while ignoring virtual devices`() {
        val virtualKeyboard = AndroidInputDeviceSnapshot(
            id = -1,
            isVirtual = true,
            sources = AndroidExternalInputDetector.SOURCE_KEYBOARD,
            keyboardType = AndroidExternalInputDetector.KEYBOARD_TYPE_ALPHABETIC,
        )
        val hardwareVolumeButtons = AndroidInputDeviceSnapshot(
            id = 2,
            isVirtual = false,
            sources = AndroidExternalInputDetector.SOURCE_KEYBOARD,
            keyboardType = 1, // KEYBOARD_TYPE_NON_ALPHABETIC
        )
        assertFalse(AndroidExternalInputDetector.hasExternalMouseOrKeyboard(listOf(virtualKeyboard, hardwareVolumeButtons)))

        val usbMouse = AndroidInputDeviceSnapshot(
            id = 5,
            isVirtual = false,
            sources = AndroidExternalInputDetector.SOURCE_MOUSE,
            keyboardType = 0,
        )
        assertTrue(AndroidExternalInputDetector.hasExternalMouseOrKeyboard(listOf(virtualKeyboard, usbMouse)))

        val relativeMouse = AndroidInputDeviceSnapshot(
            id = 6,
            isVirtual = false,
            sources = AndroidExternalInputDetector.SOURCE_MOUSE_RELATIVE,
            keyboardType = 0,
        )
        assertTrue(AndroidExternalInputDetector.hasExternalMouseOrKeyboard(listOf(relativeMouse)))

        val bluetoothKeyboard = AndroidInputDeviceSnapshot(
            id = 7,
            isVirtual = false,
            sources = AndroidExternalInputDetector.SOURCE_KEYBOARD,
            keyboardType = AndroidExternalInputDetector.KEYBOARD_TYPE_ALPHABETIC,
        )
        assertTrue(AndroidExternalInputDetector.hasExternalMouseOrKeyboard(listOf(virtualKeyboard, bluetoothKeyboard)))
    }

    @Test
    fun `Android external physical keyboard disables touch controls and preserves custom keyBindings in settings_json`() {
        val bluetoothKeyboard = AndroidInputDeviceSnapshot(
            id = 9,
            isVirtual = false,
            sources = AndroidExternalInputDetector.SOURCE_KEYBOARD,
            keyboardType = AndroidExternalInputDetector.KEYBOARD_TYPE_ALPHABETIC,
        )
        val hasExternal = AndroidExternalInputDetector.hasExternalMouseOrKeyboard(listOf(bluetoothKeyboard))
        assertTrue(hasExternal)
        assertFalse(InputControlMode.AUTO.resolveTouchControls(isAndroidPlatform = true, hasExternalPointerOrKeyboard = hasExternal))
        assertFalse(InputControlMode.FORCE_DESKTOP.resolveTouchControls(isAndroidPlatform = true, hasExternalPointerOrKeyboard = false))

        // Verify persisted custom dual-scope keyBindings survive reload cleanly on Android UserSettingsStore.
        val tmpDir = Files.createTempDirectory("android-keybind-test-")
        try {
            val file = tmpDir.resolve("settings.json")
            Files.write(
                file,
                """
                {
                  "schemaVersion": 1,
                  "language": "zh",
                  "inputControlMode": "auto",
                  "keyBindings": {
                    "attack_move": "Z",
                    "replay_toggle_cinema": "F11"
                  }
                }
                """.trimIndent().toByteArray(Charsets.UTF_8),
            )
            val store = UserSettingsStore(file)
            assertEquals(null, store.lastLoadWarning)
            assertEquals(InputControlMode.AUTO, store.effective.inputControlMode)
            // Round-trip update preserves custom keyBindings intact in persisted JSON.
            store.update { it.copy(cameraPanSensitivity = 1.5f) }
            val savedJson = String(Files.readAllBytes(file), Charsets.UTF_8)
            assertTrue(savedJson.contains("\"attack_move\": \"Z\""), "Persisted settings.json must retain custom IN_MATCH binding")
            assertTrue(savedJson.contains("\"replay_toggle_cinema\": \"F11\""), "Persisted settings.json must retain custom REPLAY binding")
        } finally {
            Files.walk(tmpDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}
