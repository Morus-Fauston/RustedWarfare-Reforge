package com.rustedwarfare.reforge.android

import android.content.pm.ApplicationInfo
import android.os.Bundle
import com.badlogic.gdx.backends.android.AndroidApplication
import com.badlogic.gdx.backends.android.AndroidApplicationConfiguration
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.UserSettingsStore
import java.io.File

class AndroidLauncher : AndroidApplication() {
    private var evidence: AndroidEvidence? = null
    private var sandbox: BootstrapScreen? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val run = AndroidEvidence(File(getExternalFilesDir(null) ?: filesDir, "runs"))
        evidence = run
        try {
            val content = File(filesDir.canonicalFile, "owned-sandbox-v1")
            SandboxAssets.copy(assets, content)
            val development = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
                intent.getBooleanExtra("com.rustedwarfare.reforge.DEVELOPMENT", false)
            run.record("launch", mapOf("package" to packageName, "sdk" to android.os.Build.VERSION.SDK_INT,
                "abis" to android.os.Build.SUPPORTED_ABIS.toList(), "content" to content.absolutePath,
                "restoredActivity" to (savedInstanceState != null), "lifecyclePolicy" to "pause-no-catchup-destroy-new-match",
                "development" to development))
            val userSettingsStore = UserSettingsStore(
                File(filesDir.canonicalFile, "settings.json").toPath(),
            )
            val packagedBaseDir = File(content, DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH)
            val initialRoot = if (File(packagedBaseDir, "pack.json").isFile &&
                userSettingsStore.effective.enabledContentPacks.lastOrNull() == DefaultBaseContentPack.ID
            ) {
                packagedBaseDir.toPath()
            } else {
                File(content, DefaultBaseContentPack.LEGACY_ANDROID_ASSET_SUBPATH).toPath()
            }
            val screen = BootstrapScreen(initialRoot, run, touchControls = true,
                development = development, userSettingsStore = userSettingsStore)
            sandbox = screen
            initialize(screen,
                AndroidApplicationConfiguration().apply { disableAudio = true; useImmersiveMode = true })
        } catch (failure: Throwable) {
            try { sandbox?.destroyPausedHost() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            sandbox = null
            try { run.record("launch-failed", mapOf("message" to failure.toString())) }
            finally { run.close(); evidence = null }
            throw failure
        }
    }

    override fun onDestroy() {
        try { super.onDestroy() }
        finally {
            try {
                sandbox?.destroyPausedHost()
                evidence?.record("activity-destroyed", mapOf("changingConfigurations" to isChangingConfigurations))
            } finally { evidence?.close() }
        }
    }
}
