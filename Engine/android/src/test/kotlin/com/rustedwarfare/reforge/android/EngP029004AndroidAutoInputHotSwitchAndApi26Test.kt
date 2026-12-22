package com.rustedwarfare.reforge.android

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.assets.DeviceFormFactor
import com.rustedwarfare.reforge.client.InputControlMode
import com.rustedwarfare.reforge.client.UserSettingsStore
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Host unit tests for `ENG-P029-004`:
 * 1. `AndroidExternalInputDetector` constant alignment with Android framework SDK (`InputDevice`,
 *    `MotionEvent`, `KeyEvent`).
 * 2. `AndroidAutoInputSourceTracker` live native event-source hot-switching matrix (tablet magnetic
 *    keyboard / `SOURCE_MOUSE` stylus layer startup in touch mode, finger & active stylus touch
 *    classification, real external mouse & alphabetic keyboard non-system key takeover, system/volume/
 *    `BACK` key exclusion, physical unplug fallback, and `FORCE_TOUCH` / `FORCE_DESKTOP` locks).
 * 3. Unconditional `:Engine:android` compiled `.class` constant-pool `minSdk = 26` verification.
 */
class EngP029004AndroidAutoInputHotSwitchAndApi26Test {
    @Test fun hardwareSourcesExcludePersonalIdentifiers() {
        val types = listOf(AndroidPlatformBridge::class.java, Class.forName("com.rustedwarfare.reforge.android.AndroidPlatformBridgeKt"),
            Class.forName("com.rustedwarfare.reforge.client.DiagnosticEnvironmentKt"))
        for (type in types) {
            val bytes = checkNotNull(type.getResourceAsStream(type.simpleName + ".class")).use { it.readBytes() }
            val pool = String(bytes, Charsets.ISO_8859_1)
            for (key in listOf("user.name", "user.home", "HOSTNAME", "COMPUTERNAME", "device_name", "DEVICE_NAME",
                "getHostName", "getSerial", "SERIAL", "android_id", "ANDROID_ID", "BluetoothAdapter")) {
                assertFalse(pool.contains(key), "private source $key in ${type.simpleName}")
            }
        }
    }

    @Test fun factoryHardwareOnlyWithLegacyFallbacks() {
        val old = AndroidPlatformBridge(26)
        assertEquals("board", old.socName("unknown", "board"))
        assertEquals("hw", old.socName("hw", "board"))
        assertEquals("Xiaomi Pad 8 Pro", deviceName("Xiaomi Pad 8 Pro", "Xiaomi", "internal"))
        assertEquals("XIAOMI Pad", deviceName("unknown", "Xiaomi", "XIAOMI Pad"))
        assertEquals("Xiaomi 23049RAD8C", deviceName("", "Xiaomi", "23049RAD8C"))
        assertEquals("Qualcomm SM8750-AB", chipName("Qualcomm", "SM8750-AB", "hw", "board"))
        assertEquals("MediaTek MT6991", chipName("Mediatek", "MediaTek MT6991", "hw", "board"))
        assertEquals("hw", chipName("unknown", "MT6991", "hw", "board"))
        assertEquals("board", chipName("X", "", "unknown", "board"))
    }

    @Test fun bridgeDoesNotTouchNewPlatformServicesOnApi26() {
        val bridge = AndroidPlatformBridge(26)
        bridge.applyCutout(null)
        assertTrue(bridge.insets(null).contentEquals(IntArray(8)))
        bridge.requestMode(null, 120)
        assertTrue(bridge.prefer(119.9f, 60f, 120))
        assertTrue(bridge.prefer(144f, 120f, 0))
        assertFalse(bridge.prefer(120f, 60f, 30))
        bridge.observeThermal(null)
        bridge.beginWork(null, 8_333_333L)
        bridge.finishWork(4_000_000L)
        assertEquals(-1, bridge.thermalStatus)
        bridge.closeHints()
        bridge.closeThermal()
    }


    @Test
    fun `detector constants match official Android framework InputDevice MotionEvent and KeyEvent values`() {
        assertEquals(InputDevice.SOURCE_KEYBOARD, AndroidExternalInputDetector.SOURCE_KEYBOARD)
        assertEquals(InputDevice.SOURCE_TOUCHSCREEN, AndroidExternalInputDetector.SOURCE_TOUCHSCREEN)
        assertEquals(InputDevice.SOURCE_MOUSE, AndroidExternalInputDetector.SOURCE_MOUSE)
        assertEquals(InputDevice.SOURCE_STYLUS, AndroidExternalInputDetector.SOURCE_STYLUS)
        assertEquals(InputDevice.SOURCE_MOUSE_RELATIVE, AndroidExternalInputDetector.SOURCE_MOUSE_RELATIVE)
        assertEquals(InputDevice.KEYBOARD_TYPE_ALPHABETIC, AndroidExternalInputDetector.KEYBOARD_TYPE_ALPHABETIC)

        assertEquals(MotionEvent.TOOL_TYPE_UNKNOWN, AndroidExternalInputDetector.TOOL_TYPE_UNKNOWN)
        assertEquals(MotionEvent.TOOL_TYPE_FINGER, AndroidExternalInputDetector.TOOL_TYPE_FINGER)
        assertEquals(MotionEvent.TOOL_TYPE_STYLUS, AndroidExternalInputDetector.TOOL_TYPE_STYLUS)
        assertEquals(MotionEvent.TOOL_TYPE_MOUSE, AndroidExternalInputDetector.TOOL_TYPE_MOUSE)
        assertEquals(MotionEvent.TOOL_TYPE_ERASER, AndroidExternalInputDetector.TOOL_TYPE_ERASER)

        assertEquals(MotionEvent.ACTION_DOWN, AndroidExternalInputDetector.ACTION_DOWN)
        assertEquals(MotionEvent.ACTION_UP, AndroidExternalInputDetector.ACTION_UP)
        assertEquals(MotionEvent.ACTION_MOVE, AndroidExternalInputDetector.ACTION_MOVE)
        assertEquals(MotionEvent.ACTION_CANCEL, AndroidExternalInputDetector.ACTION_CANCEL)
        assertEquals(MotionEvent.ACTION_POINTER_DOWN, AndroidExternalInputDetector.ACTION_POINTER_DOWN)
        assertEquals(MotionEvent.ACTION_HOVER_MOVE, AndroidExternalInputDetector.ACTION_HOVER_MOVE)
        assertEquals(MotionEvent.ACTION_SCROLL, AndroidExternalInputDetector.ACTION_SCROLL)
        assertEquals(MotionEvent.ACTION_HOVER_ENTER, AndroidExternalInputDetector.ACTION_HOVER_ENTER)
        assertEquals(MotionEvent.ACTION_BUTTON_PRESS, AndroidExternalInputDetector.ACTION_BUTTON_PRESS)

        assertEquals(KeyEvent.KEYCODE_BACK, AndroidExternalInputDetector.KEYCODE_BACK)
        assertEquals(KeyEvent.KEYCODE_HOME, AndroidExternalInputDetector.KEYCODE_HOME)
        assertEquals(KeyEvent.KEYCODE_VOLUME_UP, AndroidExternalInputDetector.KEYCODE_VOLUME_UP)
        assertEquals(KeyEvent.KEYCODE_VOLUME_DOWN, AndroidExternalInputDetector.KEYCODE_VOLUME_DOWN)
        assertEquals(KeyEvent.KEYCODE_VOLUME_MUTE, AndroidExternalInputDetector.KEYCODE_VOLUME_MUTE)
        assertEquals(KeyEvent.KEYCODE_POWER, AndroidExternalInputDetector.KEYCODE_POWER)
        assertEquals(KeyEvent.KEYCODE_APP_SWITCH, AndroidExternalInputDetector.KEYCODE_APP_SWITCH)
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, AndroidExternalInputDetector.KEYCODE_MEDIA_PLAY_PAUSE)
    }

    @Test
    fun `AUTO live event-source tracker keeps magnetic keyboard and stylus tablet in touch mode until real mouse or keyboard action`() {
        val magneticKeyboardCover = AndroidInputDeviceSnapshot(
            id = 10,
            isVirtual = false,
            sources = InputDevice.SOURCE_KEYBOARD,
            keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC,
        )
        val permanentStylusMouseLayer = AndroidInputDeviceSnapshot(
            id = 11,
            isVirtual = false,
            sources = InputDevice.SOURCE_MOUSE or InputDevice.SOURCE_STYLUS,
            keyboardType = InputDevice.KEYBOARD_TYPE_NONE,
        )
        val builtInTouchscreen = AndroidInputDeviceSnapshot(
            id = 1,
            isVirtual = false,
            sources = InputDevice.SOURCE_TOUCHSCREEN,
            keyboardType = InputDevice.KEYBOARD_TYPE_NONE,
        )
        val virtualImeKeyboard = AndroidInputDeviceSnapshot(
            id = -1,
            isVirtual = true,
            sources = InputDevice.SOURCE_KEYBOARD,
            keyboardType = InputDevice.KEYBOARD_TYPE_ALPHABETIC,
        )

        val tracker = AndroidAutoInputSourceTracker()
        val tmpDir = Files.createTempDirectory("p029-004-android-tracker-")
        try {
            val store = UserSettingsStore(tmpDir.resolve("settings.json"))
            val bootstrap = BootstrapScreen(
                touchControls = true,
                openSetup = false,
                userSettingsStore = store,
                isAndroidPlatform = true,
            )
            bootstrap.setPlatformDeviceFormFactor(DeviceFormFactor.TABLET)

            // (1) Startup with static magnetic keyboard cover + SOURCE_MOUSE stylus layer stays in touch mode!
            assertFalse(
                tracker.onInputDevicesChanged(
                    listOf(builtInTouchscreen, magneticKeyboardCover, permanentStylusMouseLayer, virtualImeKeyboard),
                ),
            )
            bootstrap.setExternalPointerOrKeyboardConnected(tracker.desktopModeActive)
            assertTrue(bootstrap.effectiveTouchControls)
            assertEquals(DeviceFormFactor.TABLET, bootstrap.effectiveDeviceFormFactor)
            assertFalse(store.effective.touchPresetChosen, "First-launch touch onboarding flag remains eligible")

            // (2) Stylus hover/tap (even when tablet stylus driver reports SOURCE_MOUSE!) stays in touch mode
            assertFalse(
                tracker.onMotionEvent(
                    actionMasked = MotionEvent.ACTION_HOVER_MOVE,
                    source = InputDevice.SOURCE_MOUSE,
                    isVirtualDevice = false,
                    pointerToolTypes = intArrayOf(MotionEvent.TOOL_TYPE_STYLUS),
                ),
            )
            assertFalse(
                tracker.onMotionEvent(
                    actionMasked = MotionEvent.ACTION_DOWN,
                    source = InputDevice.SOURCE_MOUSE,
                    isVirtualDevice = false,
                    pointerToolTypes = intArrayOf(MotionEvent.TOOL_TYPE_ERASER),
                ),
            )

            // System/volume/media/power/BACK keys on hardware buttons or alphabetic keyboard must NOT switch to desktop mode
            for (sysKey in listOf(
                KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_MUTE,
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_POWER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_HOME,
                KeyEvent.KEYCODE_APP_SWITCH,
            )) {
                assertFalse(
                    tracker.onKeyDown(sysKey, magneticKeyboardCover),
                    "System/media/navigation key $sysKey must not trigger desktop mode",
                )
            }
            // Virtual keyboard typing must NOT switch to desktop mode
            assertFalse(tracker.onKeyDown(KeyEvent.KEYCODE_W, virtualImeKeyboard))
            // Virtual/injected mouse must NOT switch to desktop mode
            assertFalse(
                tracker.onMotionEvent(
                    actionMasked = MotionEvent.ACTION_HOVER_MOVE,
                    source = InputDevice.SOURCE_MOUSE,
                    isVirtualDevice = true,
                    pointerToolTypes = intArrayOf(MotionEvent.TOOL_TYPE_MOUSE),
                ),
            )

            // (3) Real external mouse hover/move/click/wheel switches immediately to desktop mode
            assertTrue(
                tracker.onMotionEvent(
                    actionMasked = MotionEvent.ACTION_HOVER_MOVE,
                    source = InputDevice.SOURCE_MOUSE,
                    isVirtualDevice = false,
                    pointerToolTypes = intArrayOf(MotionEvent.TOOL_TYPE_MOUSE),
                ),
            )
            bootstrap.setExternalPointerOrKeyboardConnected(tracker.desktopModeActive)
            assertFalse(bootstrap.effectiveTouchControls)
            assertEquals(DeviceFormFactor.DESKTOP, bootstrap.effectiveDeviceFormFactor)

            // Finger tap immediately switches back to touch mode
            assertFalse(
                tracker.onMotionEvent(
                    actionMasked = MotionEvent.ACTION_DOWN,
                    source = InputDevice.SOURCE_TOUCHSCREEN,
                    isVirtualDevice = false,
                    pointerToolTypes = intArrayOf(MotionEvent.TOOL_TYPE_FINGER),
                ),
            )
            bootstrap.setExternalPointerOrKeyboardConnected(tracker.desktopModeActive)
            assertTrue(bootstrap.effectiveTouchControls)
            assertEquals(DeviceFormFactor.TABLET, bootstrap.effectiveDeviceFormFactor)

            // Mouse wheel scroll (even with TOOL_TYPE_UNKNOWN on relative/scroll mouse events) switches to desktop mode
            assertTrue(
                tracker.onMotionEvent(
                    actionMasked = MotionEvent.ACTION_SCROLL,
                    source = InputDevice.SOURCE_MOUSE_RELATIVE,
                    isVirtualDevice = false,
                    pointerToolTypes = intArrayOf(MotionEvent.TOOL_TYPE_UNKNOWN),
                ),
            )

            // Active stylus touch immediately switches back from desktop mode to touch mode!
            assertFalse(
                tracker.onMotionEvent(
                    actionMasked = MotionEvent.ACTION_DOWN,
                    source = InputDevice.SOURCE_MOUSE,
                    isVirtualDevice = false,
                    pointerToolTypes = intArrayOf(MotionEvent.TOOL_TYPE_STYLUS),
                ),
            )

            // Physical alphabetic keyboard non-system key switches to desktop mode
            assertTrue(tracker.onKeyDown(KeyEvent.KEYCODE_B, magneticKeyboardCover))
            bootstrap.setExternalPointerOrKeyboardConnected(tracker.desktopModeActive)
            assertFalse(bootstrap.effectiveTouchControls)

            // (4) Physical detach of external mouse/keyboard automatically restores touch mode
            //     EVEN WHEN the tablet's permanent SOURCE_MOUSE|SOURCE_STYLUS driver layer stays attached!
            assertFalse(
                tracker.onInputDevicesChanged(
                    listOf(builtInTouchscreen, permanentStylusMouseLayer, virtualImeKeyboard),
                ),
                "Unplugging external mouse/keyboard must revert to touch mode despite permanent SOURCE_MOUSE|SOURCE_STYLUS stylus layer",
            )
            bootstrap.setExternalPointerOrKeyboardConnected(tracker.desktopModeActive)
            assertTrue(bootstrap.effectiveTouchControls)
            assertEquals(DeviceFormFactor.TABLET, bootstrap.effectiveDeviceFormFactor)

            // Also verify SOURCE_TOUCHSCREEN + TOOL_TYPE_UNKNOWN touchscreens revert from desktop mode to touch mode
            assertTrue(tracker.onKeyDown(KeyEvent.KEYCODE_W, magneticKeyboardCover))
            assertFalse(
                tracker.onMotionEvent(
                    actionMasked = MotionEvent.ACTION_DOWN,
                    source = InputDevice.SOURCE_TOUCHSCREEN,
                    isVirtualDevice = false,
                    pointerToolTypes = intArrayOf(MotionEvent.TOOL_TYPE_UNKNOWN),
                ),
            )

            // (5) FORCE_TOUCH and FORCE_DESKTOP override live event sources without interference
            store.update { it.copy(inputControlMode = InputControlMode.FORCE_TOUCH) }
            assertTrue(tracker.onKeyDown(KeyEvent.KEYCODE_SPACE, magneticKeyboardCover))
            bootstrap.setExternalPointerOrKeyboardConnected(tracker.desktopModeActive)
            assertTrue(bootstrap.effectiveTouchControls)

            store.update { it.copy(inputControlMode = InputControlMode.FORCE_DESKTOP) }
            assertFalse(
                tracker.onMotionEvent(
                    actionMasked = MotionEvent.ACTION_DOWN,
                    source = InputDevice.SOURCE_TOUCHSCREEN,
                    isVirtualDevice = false,
                    pointerToolTypes = intArrayOf(MotionEvent.TOOL_TYPE_FINGER),
                ),
            )
            bootstrap.setExternalPointerOrKeyboardConnected(tracker.desktopModeActive)
            assertFalse(bootstrap.effectiveTouchControls)
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `compiled android debug classes exist and strictly pass minSdk 26 constant-pool check`() {
        val repoRoot = findRepoRoot()
        val gzFile = repoRoot.resolve(
            "Engine/client/src/test/resources/com/rustedwarfare/reforge/client/android-api26-symbols.txt.gz",
        )
        assertTrue(Files.isRegularFile(gzFile), "Missing frozen API 26 symbol index: $gzFile")

        val classes = HashSet<String>(4500)
        val parents = HashMap<String, List<String>>(4500)
        val methods = HashMap<String, MutableSet<String>>(4500)
        val fields = HashMap<String, MutableSet<String>>(4500)
        var cur: String? = null
        GZIPInputStream(Files.newInputStream(gzFile)).bufferedReader(Charsets.UTF_8).useLines { seq ->
            for (raw in seq) {
                if (raw.isEmpty() || raw.startsWith('#')) continue
                when {
                    raw.startsWith("C\t") -> {
                        val t2 = raw.indexOf('\t', 2)
                        val cname = raw.substring(2, t2)
                        val pRaw = raw.substring(t2 + 1)
                        classes.add(cname)
                        parents[cname] = if (pRaw.isEmpty()) emptyList() else pRaw.split(',')
                        methods.putIfAbsent(cname, HashSet())
                        fields.putIfAbsent(cname, HashSet())
                        cur = cname
                    }
                    raw.startsWith("M\t") -> methods.getValue(checkNotNull(cur)).add(raw.substring(2))
                    raw.startsWith("F\t") -> fields.getValue(checkNotNull(cur)).add(raw.substring(2))
                }
            }
        }

        fun hasMethod(owner: String, sig: String, visited: MutableSet<String> = HashSet()): Boolean {
            if (!visited.add(owner)) return false
            if (methods[owner]?.contains(sig) == true) return true
            return parents[owner].orEmpty().any { hasMethod(it, sig, visited) }
        }
        fun hasField(owner: String, name: String, visited: MutableSet<String> = HashSet()): Boolean {
            if (!visited.add(owner)) return false
            if (fields[owner]?.contains(name) == true) return true
            return parents[owner].orEmpty().any { hasField(it, name, visited) }
        }

        val guardedPrefixes = listOf("java/", "javax/", "android/", "dalvik/", "org/w3c/dom/", "org/xml/sax/", "org/xmlpull/", "org/json/")
        val desugaredClasses = setOf("java/lang/invoke/LambdaMetafactory", "java/lang/invoke/StringConcatFactory")
        val desugaredBootstrapMethods = setOf(
            "java/lang/invoke/LambdaMetafactory.metafactory(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
            "java/lang/invoke/LambdaMetafactory.altMetafactory(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
            "java/lang/invoke/StringConcatFactory.makeConcatWithConstants(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
            "java/lang/invoke/StringConcatFactory.makeConcat(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
        )
        val sdkGatedAllowlist = setOf(
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "DescriptorType android/graphics/Insets",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Method android/view/WindowInsets.getMandatorySystemGestureInsets()Landroid/graphics/Insets;",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Class android/graphics/Insets",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "OwnerClass android/graphics/Insets (bottomI)",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Method android/os/PowerManager.getCurrentThermalStatus()I",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Class android/os/PowerManager\$OnThermalStatusChangedListener",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "DescriptorType android/os/PowerManager\$OnThermalStatusChangedListener",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Method android/os/PowerManager.addThermalStatusListener(Landroid/os/PowerManager\$OnThermalStatusChangedListener;)V",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Method android/os/PowerManager.removeThermalStatusListener(Landroid/os/PowerManager\$OnThermalStatusChangedListener;)V",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Class android/os/PerformanceHintManager",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "DescriptorType android/os/PerformanceHintManager\$Session",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "OwnerClass android/os/PerformanceHintManager (createHintSession([IJ)Landroid/os/PerformanceHintManager\$Session;)",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Class android/os/PerformanceHintManager\$Session",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "OwnerClass android/os/PerformanceHintManager\$Session (updateTargetWorkDuration(J)V)",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "OwnerClass android/os/PerformanceHintManager\$Session (reportActualWorkDuration(J)V)",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "OwnerClass android/os/PerformanceHintManager\$Session (close()V)",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Class android/view/DisplayCutout",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Class android/view/RoundedCorner",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "DescriptorType android/view/DisplayCutout",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "DescriptorType android/view/RoundedCorner",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Field android/os/Build.SOC_MANUFACTURER:Ljava/lang/String;",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Field android/os/Build.SOC_MODEL:Ljava/lang/String;",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Field android/view/WindowManager\$LayoutParams.layoutInDisplayCutoutMode:I",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Method android/view/WindowInsets.getDisplayCutout()Landroid/view/DisplayCutout;",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "Method android/view/WindowInsets.getRoundedCorner(I)Landroid/view/RoundedCorner;",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "OwnerClass android/view/DisplayCutout (getSafeInsetBottom()I)",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "OwnerClass android/view/DisplayCutout (getSafeInsetLeft()I)",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "OwnerClass android/view/DisplayCutout (getSafeInsetRight()I)",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "OwnerClass android/view/DisplayCutout (getSafeInsetTop()I)",
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class" to "OwnerClass android/view/RoundedCorner (getRadius()I)",
        )

        fun extractObjectTypes(descriptor: String, out: MutableSet<String>) {
            var idx = 0
            while (idx < descriptor.length) {
                if (descriptor[idx] == 'L') {
                    val semi = descriptor.indexOf(';', idx + 1)
                    if (semi > idx + 1) {
                        out.add(descriptor.substring(idx + 1, semi))
                        idx = semi + 1
                        continue
                    }
                }
                idx++
            }
        }

        fun scanBytes(rel: String, rawBytes: ByteArray): List<String> {
            val buf = ByteBuffer.wrap(rawBytes)
            assertEquals(0xCAFEBABE.toInt(), buf.int)
            buf.short; buf.short
            val cpCount = buf.short.toInt() and 0xFFFF
            val utf8 = arrayOfNulls<String>(cpCount)
            val single = IntArray(cpCount)
            val tagArr = IntArray(cpCount)
            val dualA = IntArray(cpCount)
            val dualB = IntArray(cpCount)
            var i = 1
            while (i < cpCount) {
                val tag = buf.get().toInt() and 0xFF
                tagArr[i] = tag
                when (tag) {
                    1 -> {
                        val len = buf.short.toInt() and 0xFFFF
                        val b = ByteArray(len); buf.get(b)
                        val tmp = ByteArrayOutputStream(len + 2)
                        DataOutputStream(tmp).writeShort(len); tmp.write(b)
                        utf8[i] = DataInputStream(tmp.toByteArray().inputStream()).readUTF()
                    }
                    3, 4 -> buf.int
                    5, 6 -> { buf.long; i++ }
                    7, 8, 16, 19, 20 -> single[i] = buf.short.toInt() and 0xFFFF
                    9, 10, 11, 12, 17, 18 -> {
                        dualA[i] = buf.short.toInt() and 0xFFFF
                        dualB[i] = buf.short.toInt() and 0xFFFF
                    }
                    15 -> { buf.get(); buf.short }
                    else -> error("Unknown CP tag $tag in $rel")
                }
                i++
            }
            val found = LinkedHashSet<String>()
            fun checkType(typeName: String, isDecl: Boolean) {
                if (guardedPrefixes.none { typeName.startsWith(it) } || typeName in desugaredClasses) return
                if (typeName !in classes) {
                    found.add("${if (isDecl) "DeclarationType" else "DescriptorType"} $typeName")
                }
            }
            // 1. Declaration signatures: super_class, interfaces[], fields[], methods[] (never allowlisted!)
            buf.short; buf.short
            val superIdx = buf.short.toInt() and 0xFFFF
            if (superIdx != 0) checkType(checkNotNull(utf8[single[superIdx]]), isDecl = true)
            repeat(buf.short.toInt() and 0xFFFF) {
                val ifaceIdx = buf.short.toInt() and 0xFFFF
                if (ifaceIdx != 0) checkType(checkNotNull(utf8[single[ifaceIdx]]), isDecl = true)
            }
            val declTypes = LinkedHashSet<String>()
            repeat(buf.short.toInt() and 0xFFFF) {
                buf.short; buf.short
                extractObjectTypes(checkNotNull(utf8[buf.short.toInt() and 0xFFFF]), declTypes)
                repeat(buf.short.toInt() and 0xFFFF) {
                    buf.short; val attrLen = buf.int; buf.position(buf.position() + attrLen)
                }
            }
            repeat(buf.short.toInt() and 0xFFFF) {
                buf.short; buf.short
                extractObjectTypes(checkNotNull(utf8[buf.short.toInt() and 0xFFFF]), declTypes)
                repeat(buf.short.toInt() and 0xFFFF) {
                    buf.short; val attrLen = buf.int; buf.position(buf.position() + attrLen)
                }
            }
            for (t in declTypes) checkType(t, isDecl = true)

            // 2. Constant-pool Class, MethodType, NameAndType, Fieldref, Methodref, InterfaceMethodref
            val descScratch = LinkedHashSet<String>()
            for (slot in 1 until cpCount) {
                when (tagArr[slot]) {
                    7 -> {
                        var cname = checkNotNull(utf8[single[slot]])
                        if (cname.startsWith('[')) {
                            val st = cname.trimStart('[')
                            if (st.startsWith('L') && st.endsWith(';')) cname = st.substring(1, st.length - 1) else continue
                        }
                        if (guardedPrefixes.any { cname.startsWith(it) } && cname !in desugaredClasses && cname !in classes) {
                            found.add("Class $cname")
                        }
                    }
                    16 -> {
                        descScratch.clear()
                        extractObjectTypes(checkNotNull(utf8[single[slot]]), descScratch)
                        for (t in descScratch) checkType(t, isDecl = false)
                    }
                    12 -> {
                        descScratch.clear()
                        extractObjectTypes(checkNotNull(utf8[dualB[slot]]), descScratch)
                        for (t in descScratch) checkType(t, isDecl = false)
                    }
                    9, 10, 11 -> {
                        val ownerRaw = checkNotNull(utf8[single[dualA[slot]]])
                        val mName = checkNotNull(utf8[dualA[dualB[slot]]])
                        val mDesc = checkNotNull(utf8[dualB[dualB[slot]]])
                        val owner = if (ownerRaw.startsWith('[')) "java/lang/Object" else ownerRaw
                        if (guardedPrefixes.none { owner.startsWith(it) }) continue
                        if (owner in desugaredClasses) {
                            val fq = "$owner.$mName$mDesc"
                            if (fq !in desugaredBootstrapMethods) found.add("UnsupportedBootstrap $fq")
                            continue
                        }
                        when {
                            owner !in classes -> found.add("OwnerClass $owner ($mName$mDesc)")
                            tagArr[slot] == 9 && !hasField(owner, mName) -> found.add("Field $owner.$mName:$mDesc")
                            tagArr[slot] != 9 && !hasMethod(owner, mName + mDesc) -> found.add("Method $owner.$mName$mDesc")
                        }
                    }
                }
            }
            return found.filterNot { (rel to it) in sdkGatedAllowlist }.map { "$rel -> $it" }
        }

        val androidBuild = Paths.get(System.getProperty("reforge.buildDir.android"))
        val androidKtDir = androidBuild.resolve("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")
        val androidJavaDir = androidBuild.resolve("intermediates/javac/debug/compileDebugJavaWithJavac/classes")
        assertTrue(Files.isDirectory(androidKtDir), "Missing compiled :android Kotlin classes: $androidKtDir")
        assertTrue(Files.isDirectory(androidJavaDir), "Missing compiled :android Java classes: $androidJavaDir")

        var totalScanned = 0
        val violations = ArrayList<String>()
        for (dir in listOf(androidKtDir, androidJavaDir)) {
            val files = Files.walk(dir).use { s ->
                s.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }.sorted().toList()
            }
            totalScanned += files.size
            for (f in files) {
                val rel = dir.relativize(f).toString().replace('\\', '/')
                violations += scanBytes(rel, Files.readAllBytes(f))
            }
        }
        assertTrue(totalScanned >= 15, "Expected >= 15 compiled :android .class files, scanned $totalScanned")
        assertTrue(violations.isEmpty(), ":android minSdk=26 bytecode violations:\n${violations.joinToString("\n")}")

        // Negative self-test: AndroidPlatformBridge exposing DisplayCutout in a field signature MUST be caught even on AndroidPlatformBridge.class
        val baos = ByteArrayOutputStream(128)
        DataOutputStream(baos).apply {
            writeInt(0xCAFEBABE.toInt()); writeShort(0); writeShort(61); writeShort(7)
            writeByte(1); writeUTF("com/rustedwarfare/reforge/android/AndroidPlatformBridge") // 1
            writeByte(7); writeShort(1) // 2
            writeByte(1); writeUTF("java/lang/Object") // 3
            writeByte(7); writeShort(3) // 4
            writeByte(1); writeUTF("leakedCutout") // 5
            writeByte(1); writeUTF("Landroid/view/DisplayCutout;") // 6
            writeShort(0x0021); writeShort(2); writeShort(4); writeShort(0)
            writeShort(1); writeShort(0x0002); writeShort(5); writeShort(6); writeShort(0)
            writeShort(0); writeShort(0); flush()
        }
        val declViolations = scanBytes("com/rustedwarfare/reforge/android/AndroidPlatformBridge.class", baos.toByteArray())
        assertTrue(
            declViolations.any { it.contains("DeclarationType android/view/DisplayCutout") },
            "Android scanner must reject DeclarationType android/view/DisplayCutout on AndroidPlatformBridge.class: $declViolations",
        )
    }

    private fun findRepoRoot(): Path {
        var dir = Paths.get("").toAbsolutePath().normalize()
        repeat(6) {
            if (Files.isDirectory(dir.resolve("Engine/android/src/main"))) return dir
            dir = dir.parent ?: return@repeat
        }
        error("Could not locate repository root from ${Paths.get("").toAbsolutePath()}")
    }
}
