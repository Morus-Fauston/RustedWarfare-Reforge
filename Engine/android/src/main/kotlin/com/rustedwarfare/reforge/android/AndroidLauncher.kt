package com.rustedwarfare.reforge.android

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Bundle
import android.view.InputDevice
import android.view.WindowInsets
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.android.AndroidApplication
import com.badlogic.gdx.backends.android.AndroidApplicationConfiguration
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.DeviceFormFactor
import com.rustedwarfare.reforge.client.RawDisplayInsetsPx
import com.rustedwarfare.reforge.client.record
import java.io.File

class AndroidLauncher : AndroidApplication() {
    private var evidence: AndroidEvidence? = null
    private var sandbox: BootstrapScreen? = null
    private var inputManager: InputManager? = null
    private var inputDeviceListener: InputManager.InputDeviceListener? = null

    private fun scanExternalPointerOrKeyboard(manager: InputManager): Boolean {
        val ids = manager.inputDeviceIds ?: return false
        val snapshots = ArrayList<AndroidInputDeviceSnapshot>(ids.size)
        for (id in ids) {
            val dev = manager.getInputDevice(id) ?: continue
            snapshots += AndroidInputDeviceSnapshot(
                id = dev.id,
                isVirtual = dev.isVirtual,
                sources = dev.sources,
                keyboardType = dev.keyboardType,
            )
        }
        return AndroidExternalInputDetector.hasExternalMouseOrKeyboard(snapshots)
    }

    private fun registerExternalInputListener(screen: BootstrapScreen) {
        val manager = getSystemService(Context.INPUT_SERVICE) as? InputManager ?: return
        inputManager = manager
        screen.setExternalPointerOrKeyboardConnected(scanExternalPointerOrKeyboard(manager))
        val listener = object : InputManager.InputDeviceListener {
            private fun dispatchSync() {
                val connected = scanExternalPointerOrKeyboard(manager)
                val app = Gdx.app
                if (app != null) {
                    app.postRunnable { sandbox?.setExternalPointerOrKeyboardConnected(connected) }
                } else {
                    sandbox?.setExternalPointerOrKeyboardConnected(connected)
                }
            }
            override fun onInputDeviceAdded(deviceId: Int) = dispatchSync()
            override fun onInputDeviceRemoved(deviceId: Int) = dispatchSync()
            override fun onInputDeviceChanged(deviceId: Int) = dispatchSync()
        }
        inputDeviceListener = listener
        manager.registerInputDeviceListener(listener, null)
    }

    private fun unregisterExternalInputListener() {
        val manager = inputManager
        val listener = inputDeviceListener
        if (manager != null && listener != null) {
            runCatching { manager.unregisterInputDeviceListener(listener) }
        }
        inputDeviceListener = null
        inputManager = null
    }

    private fun detectPlatformFormFactor(config: Configuration = resources.configuration): DeviceFormFactor =
        if (config.smallestScreenWidthDp >= 600) DeviceFormFactor.TABLET else DeviceFormFactor.PHONE

    private fun extractRawDisplayInsets(insets: WindowInsets?): RawDisplayInsetsPx {
        if (insets == null) return RawDisplayInsetsPx.ZERO
        var cutL = 0
        var cutR = 0
        var cutT = 0
        var cutB = 0
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val cutout = insets.displayCutout
            if (cutout != null) {
                cutL = cutout.safeInsetLeft
                cutR = cutout.safeInsetRight
                cutT = cutout.safeInsetTop
                cutB = cutout.safeInsetBottom
            }
        }
        var cTL = 0
        var cTR = 0
        var cBL = 0
        var cBR = 0
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            cTL = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
            cTR = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0
            cBL = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0
            cBR = insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0
        }
        return RawDisplayInsetsPx(
            cutoutLeftPx = cutL,
            cutoutRightPx = cutR,
            cutoutTopPx = cutT,
            cutoutBottomPx = cutB,
            cornerTopLeftRadiusPx = cTL,
            cornerTopRightRadiusPx = cTR,
            cornerBottomLeftRadiusPx = cBL,
            cornerBottomRightRadiusPx = cBR,
        )
    }

    private fun dispatchDisplayInsets(raw: RawDisplayInsetsPx) {
        val app = Gdx.app
        if (app != null) {
            app.postRunnable { sandbox?.setRawDisplayInsetsPx(raw) }
        } else {
            sandbox?.setRawDisplayInsetsPx(raw)
        }
    }

    private fun dispatchPlatformFormFactor(factor: DeviceFormFactor) {
        val app = Gdx.app
        if (app != null) {
            app.postRunnable { sandbox?.setPlatformDeviceFormFactor(factor) }
        } else {
            sandbox?.setPlatformDeviceFormFactor(factor)
        }
    }

    private fun registerDisplayInsetsListener() {
        val decor = window?.decorView ?: return
        decor.rootWindowInsets?.let { dispatchDisplayInsets(extractRawDisplayInsets(it)) }
        decor.setOnApplyWindowInsetsListener { view, insets ->
            dispatchDisplayInsets(extractRawDisplayInsets(insets))
            view.onApplyWindowInsets(insets)
        }
        decor.requestApplyInsets()
    }

    private fun applyDisplayCutoutEdgeToEdge() {
        val win = window ?: return
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val desiredMode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            val attrs = win.attributes
            if (attrs.layoutInDisplayCutoutMode != desiredMode) {
                attrs.layoutInDisplayCutoutMode = desiredMode
                win.attributes = attrs
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyDisplayCutoutEdgeToEdge()
            window?.decorView?.requestApplyInsets()
        }
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        dispatchPlatformFormFactor(detectPlatformFormFactor(config))
        window?.decorView?.requestApplyInsets()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyDisplayCutoutEdgeToEdge()
        val canonicalFilesDir = filesDir.canonicalFile
        val runsParent = File(getExternalFilesDir(null) ?: canonicalFilesDir, "runs")
        try {
            val content = File(canonicalFilesDir, "owned-sandbox-v1")
            SandboxAssets.copy(assets, content)
            val defaultBaseRoot = AndroidDefaultBasePackAssets.install(
                assets = assets,
                destinationRoot = File(canonicalFilesDir, "default-base-pack"),
            )
            val bundledOriginalRoot = AndroidBundledOriginalVisualsAssets.installIfPresent(
                assets = assets,
                destinationRoot = File(canonicalFilesDir, "bundled-original-visuals"),
            )
            val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val srcIntent = intent
            val plan = AndroidLaunchPlan.resolve(
                filesDir = canonicalFilesDir.toPath(),
                cacheDir = cacheDir.canonicalFile.toPath(),
                runsParentDir = runsParent.toPath(),
                packagedBasePackRoot = defaultBaseRoot,
                legacySandboxRoot = File(content, DefaultBaseContentPack.LEGACY_ANDROID_ASSET_SUBPATH).toPath(),
                debuggable = debuggable,
                developmentExtra = srcIntent?.getBooleanExtra(EXTRA_DEVELOPMENT, false) == true,
                diagnosticsExtra = srcIntent?.getBooleanExtra(EXTRA_DIAGNOSTICS, false) == true,
                flushEachObservationExtra = srcIntent?.getBooleanExtra(EXTRA_FLUSH_EACH_OBSERVATION, false) == true,
                openSetupExtra = srcIntent?.getBooleanExtra(EXTRA_OPEN_SETUP, false) == true,
                useLegacySandboxRootExtra = srcIntent?.getBooleanExtra(EXTRA_USE_LEGACY_SANDBOX_ROOT, false) == true,
                bundledOriginalVisualsRoot = bundledOriginalRoot,
            )
            evidence = plan.androidEvidence
            plan.androidEvidence?.record("launch") {
                mapOf(
                    "package" to packageName,
                    "sdk" to android.os.Build.VERSION.SDK_INT,
                    "abis" to android.os.Build.SUPPORTED_ABIS.toList(),
                    "content" to content.absolutePath,
                    "initialRoot" to plan.initialRoot.toString(),
                    "restoredActivity" to (savedInstanceState != null),
                    "lifecyclePolicy" to "pause-no-catchup-destroy-new-match",
                    "development" to plan.development,
                )
            }
            val screen = plan.createBootstrapScreen()
            screen.setPlatformDeviceFormFactor(detectPlatformFormFactor())
            sandbox = screen
            registerExternalInputListener(screen)
            initialize(screen, plan.applyGdxConfig(AndroidApplicationConfiguration()))
            registerDisplayInsetsListener()
        } catch (failure: Throwable) {
            unregisterExternalInputListener()
            try { sandbox?.destroyPausedHost() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            sandbox = null
            val activeEvidence = evidence
            if (activeEvidence != null) {
                try { activeEvidence.record("launch-failed") { mapOf("message" to failure.toString()) } }
                finally { activeEvidence.close(); evidence = null }
            }
            throw failure
        }
    }

    override fun onDestroy() {
        unregisterExternalInputListener()
        runCatching { window?.decorView?.setOnApplyWindowInsetsListener(null) }
        try { super.onDestroy() }
        finally {
            try {
                sandbox?.destroyPausedHost()
                evidence?.record("activity-destroyed") { mapOf("changingConfigurations" to isChangingConfigurations) }
            } finally {
                evidence?.close()
                evidence = null
            }
        }
    }

    companion object {
        const val EXTRA_DEVELOPMENT: String = "com.rustedwarfare.reforge.DEVELOPMENT"
        const val EXTRA_DIAGNOSTICS: String = "com.rustedwarfare.reforge.DIAGNOSTICS"
        const val EXTRA_FLUSH_EACH_OBSERVATION: String = "com.rustedwarfare.reforge.FLUSH_EACH_OBSERVATION"
        const val EXTRA_OPEN_SETUP: String = "com.rustedwarfare.reforge.OPEN_SETUP"
        const val EXTRA_USE_LEGACY_SANDBOX_ROOT: String = "com.rustedwarfare.reforge.USE_LEGACY_SANDBOX_ROOT"
    }
}
