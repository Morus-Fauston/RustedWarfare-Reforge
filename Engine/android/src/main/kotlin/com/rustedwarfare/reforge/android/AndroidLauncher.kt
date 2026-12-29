package com.rustedwarfare.reforge.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.badlogic.gdx.ApplicationAdapter
import com.rustedwarfare.reforge.client.BootstrapScreen.ExternalDocument
import com.rustedwarfare.reforge.client.BootstrapScreen.StartupTransition
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowInsets
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.android.AndroidApplication
import com.badlogic.gdx.backends.android.AndroidApplicationConfiguration
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.assets.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.assets.DeviceFormFactor
import com.rustedwarfare.reforge.client.assets.RawDisplayInsetsPx
import java.io.File

class AndroidLauncher : AndroidApplication() {
    private var evidence: AndroidEvidence? = null
    @Volatile private var sandbox: BootstrapScreen? = null
    private var inputManager: InputManager? = null
    private var inputDeviceListener: InputManager.InputDeviceListener? = null
    private val autoInputTracker = AndroidAutoInputSourceTracker()
    private var lastDispatchedDesktopActive = false
    private var cachedInputDeviceId: Int = Int.MIN_VALUE
    private var cachedInputDeviceSnapshot: AndroidInputDeviceSnapshot? = null

    private fun invalidateInputDeviceSnapshotCache() {
        cachedInputDeviceId = Int.MIN_VALUE
        cachedInputDeviceSnapshot = null
    }

    private fun resolveDeviceSnapshot(deviceId: Int): AndroidInputDeviceSnapshot? {
        if (deviceId < 0) return null
        if (deviceId == cachedInputDeviceId) return cachedInputDeviceSnapshot
        val dev = inputManager?.getInputDevice(deviceId) ?: InputDevice.getDevice(deviceId)
        val snap = dev?.let {
            AndroidInputDeviceSnapshot(
                id = it.id,
                isVirtual = it.isVirtual,
                sources = it.sources,
                keyboardType = it.keyboardType,
            )
        }
        cachedInputDeviceId = deviceId
        cachedInputDeviceSnapshot = snap
        return snap
    }

    private fun collectConnectedInputDevices(manager: InputManager): List<AndroidInputDeviceSnapshot> {
        val ids = manager.inputDeviceIds ?: return emptyList()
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
        return snapshots
    }

    private fun syncDesktopInputStateIfChanged(nextDesktopActive: Boolean) {
        if (nextDesktopActive == lastDispatchedDesktopActive) return
        lastDispatchedDesktopActive = nextDesktopActive
        val app = Gdx.app
        if (app != null) {
            app.postRunnable { sandbox?.setExternalPointerOrKeyboardConnected(nextDesktopActive) }
        } else {
            sandbox?.setExternalPointerOrKeyboardConnected(nextDesktopActive)
        }
    }

    private fun registerExternalInputListener(screen: BootstrapScreen) {
        autoInputTracker.reset()
        lastDispatchedDesktopActive = false
        invalidateInputDeviceSnapshotCache()
        screen.setExternalPointerOrKeyboardConnected(false)
        val manager = getSystemService(Context.INPUT_SERVICE) as? InputManager ?: return
        inputManager = manager
        autoInputTracker.onInputDevicesChanged(collectConnectedInputDevices(manager))
        val listener = object : InputManager.InputDeviceListener {
            private fun dispatchDeviceListChanged() {
                invalidateInputDeviceSnapshotCache()
                val nextDesktopActive = autoInputTracker.onInputDevicesChanged(collectConnectedInputDevices(manager))
                syncDesktopInputStateIfChanged(nextDesktopActive)
            }
            override fun onInputDeviceAdded(deviceId: Int) = dispatchDeviceListChanged()
            override fun onInputDeviceRemoved(deviceId: Int) = dispatchDeviceListChanged()
            override fun onInputDeviceChanged(deviceId: Int) = dispatchDeviceListChanged()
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
        invalidateInputDeviceSnapshotCache()
    }

    private fun observeMotionEventSource(ev: MotionEvent?) {
        if (ev == null) return
        val dev = resolveDeviceSnapshot(ev.deviceId)
        val isVirtual = ev.deviceId < 0 || dev?.isVirtual == true
        val nextDesktopActive = autoInputTracker.onMotionEvent(
            actionMasked = ev.actionMasked,
            source = ev.source,
            isVirtualDevice = isVirtual,
            pointerCount = ev.pointerCount,
        ) { idx -> ev.getToolType(idx) }
        syncDesktopInputStateIfChanged(nextDesktopActive)
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        observeMotionEventSource(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent?): Boolean {
        observeMotionEventSource(ev)
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event != null && event.action == KeyEvent.ACTION_DOWN) {
            val nextDesktopActive = autoInputTracker.onKeyDown(event.keyCode, resolveDeviceSnapshot(event.deviceId))
            syncDesktopInputStateIfChanged(nextDesktopActive)
        }
        return super.dispatchKeyEvent(event)
    }

    private fun detectPlatformFormFactor(config: Configuration = resources.configuration): DeviceFormFactor =
        if (config.smallestScreenWidthDp >= 600) DeviceFormFactor.TABLET else DeviceFormFactor.PHONE

    private val platform = AndroidPlatformBridge()

    private fun extractRawDisplayInsets(insets: WindowInsets?): RawDisplayInsetsPx {
        val p = platform.insets(insets)
        return RawDisplayInsetsPx(p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7])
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

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            platform.applyCutout(window)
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
        platform.applyCutout(window)
        val launchIntent = intent
        val transition = LaunchHost()
        preparation = LaunchPreparation({ prepareLaunch(launchIntent, savedInstanceState != null) }, { it.androidEvidence?.close() })
        try {
            initialize(transition, AndroidApplicationConfiguration().apply {
                disableAudio = false
                useImmersiveMode = true
            })
            platform.observeThermal(this)
            if (savedInstanceState == null) {
                receiveView(launchIntent)
                launchIntent?.let { receiveBenchmark(it) }
            }
        } catch (failure: Throwable) {
            preparation?.close()
            throw failure
        }
    }

    private var preparation: LaunchPreparation<ResolvedAndroidLaunch>? = null
    private val pendingImports = java.util.concurrent.ConcurrentLinkedQueue<Intent>()

    private fun prepareLaunch(srcIntent: Intent?, restored: Boolean): ResolvedAndroidLaunch {
        val canonicalFilesDir = filesDir.canonicalFile
        val runsParent = File(getExternalFilesDir(null) ?: canonicalFilesDir, "runs")
        val content = File(canonicalFilesDir, "owned-sandbox-v1")
        val apk = File(applicationInfo.sourceDir)
        SandboxAssets.copy(assets, content, "$apk:${apk.length()}:${apk.lastModified()}")
        val defaultBaseRoot = AndroidDefaultBasePackAssets.install(
            assets = assets,
            destinationRoot = File(canonicalFilesDir, "default-base-pack"),
        )
        val bundledOriginalRoot = AndroidBundledOriginalVisualsAssets.installIfPresent(
            assets = assets,
            destinationRoot = File(canonicalFilesDir, "bundled-original-visuals"),
        )
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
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
            environment = platform.environment(),
        )
        try {
            plan.androidEvidence?.record("launch") {
                mapOf(
                    "package" to packageName,
                    "sdk" to android.os.Build.VERSION.SDK_INT,
                    "abis" to android.os.Build.SUPPORTED_ABIS.toList(),
                    "content" to content.absolutePath,
                    "initialRoot" to plan.initialRoot.toString(),
                    "restoredActivity" to restored,
                    "lifecyclePolicy" to "pause-no-catchup-destroy-new-match",
                    "development" to plan.development,
                )
            }
            return plan
        } catch (failure: Throwable) {
            plan.androidEvidence?.close()
            throw failure
        }
    }

    private inner class LaunchHost : ApplicationAdapter() {
        private var transition: StartupTransition? = null
        private var failed = false
        private var first = true
        private var lastStart = 0L
        private var requested = -1
        private var refresh = 60
        private var nextSample = 0L

        private fun renderFrame(screen: BootstrapScreen) {
            val fps = screen.frameRateLimit.fps
            if (requested != fps) {
                requested = fps
                nextSample = 0L
                runOnUiThread { if (!isDestroyed) platform.requestMode(window, fps) }
            }
            val now = System.nanoTime()
            if (nextSample == 0L || now >= nextSample) {
                // AndroidGraphics.getDisplayMode allocates metrics and mode objects.
                refresh = Gdx.graphics.displayMode.refreshRate.takeIf { it > 0 } ?: 60
                nextSample = now + 500_000_000L
            }
            val target = if (fps == 0) refresh else minOf(fps, refresh)
            val period = 1_000_000_000L / target
            if (fps in 1 until refresh && lastStart != 0L) {
                val remaining = lastStart + period - System.nanoTime()
                if (remaining > 0) java.util.concurrent.locks.LockSupport.parkNanos(remaining)
            }
            platform.beginWork(this@AndroidLauncher, period)
            screen.thermalStatus = platform.thermalStatus.takeIf { it >= 0 }
            lastStart = System.nanoTime()
            screen.render()
            platform.finishWork(System.nanoTime() - lastStart)
        }

        override fun render() {
            if (sandbox == null) {
                val splash = transition ?: StartupTransition(java.util.Locale.getDefault().language == "zh").also { transition = it }
                splash.draw(failed)
                if (first) {
                    first = false
                    return
                }
                val ready = preparation?.poll() ?: return
                try {
                    val plan = ready.getOrThrow()
                    evidence = plan.androidEvidence
                    val screen = plan.createBootstrapScreen()
                    try {
                        screen.shareDiagnostics = ::shareZip
                        screen.shareReplay = ::shareReplay
                        screen.shareCamSidecar = ::shareCamSidecar
                        screen.chooseExternalFile = { runOnUiThread { chooseDocument() } }
                        screen.setPlatformDeviceFormFactor(detectPlatformFormFactor())
                        screen.create()
                        screen.resize(Gdx.graphics.width, Gdx.graphics.height)
                    } catch (failure: Throwable) {
                        screen.logException(failure)
                        screen.dispose()
                        throw failure
                    }
                    sandbox = screen
                    releaseSplash()
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && sandbox === screen) {
                            registerExternalInputListener(screen)
                            registerDisplayInsetsListener()
                        }
                    }
                } catch (failure: Throwable) {
                    failed = true
                    Gdx.app.error("launch", "Asset preparation failed", failure)
                    return
                }
            }
            sandbox?.let { screen ->
                pendingImports.poll()?.let { input -> screen.receiveExternalFile { openDocument(input) } }
                pollBenchmark(screen)
                try {
                    renderFrame(screen)
                } catch (failure: Throwable) {
                    screen.logException(failure)
                    throw failure
                }
            }
        }

        override fun resize(width: Int, height: Int) { sandbox?.resize(width, height) }
        override fun pause() { platform.closeHints(); requested = -1; lastStart = 0L; releaseSplash(); sandbox?.pause() }
        override fun resume() { sandbox?.resume() }
        override fun dispose() { platform.closeHints(); releaseSplash(); sandbox?.dispose() }
        private fun releaseSplash() {
            transition?.close()
            transition = null
        }
    }

    private fun chooseDocument() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            startActivityForResult(pick, PICK_DOCUMENT)
        } catch (_: android.content.ActivityNotFoundException) {
            pendingImports.offer(Intent())
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_DOCUMENT && resultCode == RESULT_OK && data != null) pendingImports.offer(data)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveView(intent)
        receiveBenchmark(intent)
    }

    private val benchmark = java.util.concurrent.atomic.AtomicReference<BenchmarkRun?>()

    private fun receiveBenchmark(input: Intent) {
        BenchmarkRun.parse(input, packageName)?.let { benchmark.compareAndSet(null, it) }
    }

    private fun pollBenchmark(screen: BootstrapScreen) {
        val run = benchmark.getAndSet(null) ?: return
        val root = getExternalFilesDir("diagnostics")?.toPath() ?: return
        screen.requestBenchmark(run.scene == "shore", run.seed, run.steps, run.fps) { bundle ->
            runCatching { run.publish(root, bundle) }.onFailure {
                Gdx.app.error("diagnostics", "Cannot publish benchmark receipt", it)
            }
        }
    }

    private fun receiveView(input: Intent?) {
        if (input?.action == Intent.ACTION_VIEW && input.data?.scheme == "content") {
            pendingImports.offer(Intent().setData(input.data))
        }
    }

    private fun displayName(uri: Uri): String {
        require(uri.scheme == "content")
        return contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { rows ->
            if (rows.moveToFirst()) rows.getString(0) else null
        } ?: requireNotNull(uri.lastPathSegment).substringAfterLast('/')
    }

    private fun openDocument(input: Intent): ExternalDocument {
        val clip = input.clipData
        val items = if (clip == null) listOf(requireNotNull(input.data)) else {
            require(clip.itemCount in 1..2)
            List(clip.itemCount) { requireNotNull(clip.getItemAt(it).uri) }
        }
        val named = items.map { it to displayName(it) }
        val (uri, name) = named.single { !it.second.endsWith(".png", true) }
        val document = documentStream(uri.scheme, { name }, { requireNotNull(contentResolver.openInputStream(uri)) })
        if (items.size == 1) return document
        require(name.endsWith(".tmx", true))
        val companion = named.single { it.second.equals(name.dropLast(4) + "_map.png", true) }.first
        return ExternalDocument(name, document.open) { requireNotNull(contentResolver.openInputStream(companion)) }
    }

    override fun onDestroy() {
        preparation?.close()
        unregisterExternalInputListener()
        platform.closeThermal()
        platform.closeHints()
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
        private const val PICK_DOCUMENT = 73
        const val EXTRA_DEVELOPMENT: String = "com.rustedwarfare.reforge.DEVELOPMENT"
        const val EXTRA_DIAGNOSTICS: String = "com.rustedwarfare.reforge.DIAGNOSTICS"
        const val EXTRA_FLUSH_EACH_OBSERVATION: String = "com.rustedwarfare.reforge.FLUSH_EACH_OBSERVATION"
        const val EXTRA_OPEN_SETUP: String = "com.rustedwarfare.reforge.OPEN_SETUP"
        const val EXTRA_USE_LEGACY_SANDBOX_ROOT: String = "com.rustedwarfare.reforge.USE_LEGACY_SANDBOX_ROOT"
    }
}

internal fun documentStream(
    scheme: String?,
    name: () -> String,
    open: () -> java.io.InputStream,
): ExternalDocument {
    require(scheme == "content")
    val display = name()
    val allowed = display.substringAfterLast('.', "").lowercase() in setOf("rwmod", "zip", "tmx", "map", "rwrereplay") ||
        display.endsWith(".cam.json", ignoreCase = true)
    require(allowed)
    return ExternalDocument(display, open)
}
