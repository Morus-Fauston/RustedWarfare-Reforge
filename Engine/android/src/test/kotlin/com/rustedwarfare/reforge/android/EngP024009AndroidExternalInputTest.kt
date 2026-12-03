package com.rustedwarfare.reforge.android

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Host unit tests for `ENG-P024-009` Android external mouse/keyboard detection.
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
}
