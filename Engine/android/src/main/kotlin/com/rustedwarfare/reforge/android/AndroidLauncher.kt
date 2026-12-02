package com.rustedwarfare.reforge.android

import android.content.pm.ApplicationInfo
import android.os.Bundle
import com.badlogic.gdx.backends.android.AndroidApplication
import com.badlogic.gdx.backends.android.AndroidApplicationConfiguration
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.record
import java.io.File

class AndroidLauncher : AndroidApplication() {
    private var evidence: AndroidEvidence? = null
    private var sandbox: BootstrapScreen? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val canonicalFilesDir = filesDir.canonicalFile
        val runsParent = File(getExternalFilesDir(null) ?: canonicalFilesDir, "runs")
        try {
            val content = File(canonicalFilesDir, "owned-sandbox-v1")
            SandboxAssets.copy(assets, content)
            val defaultBaseRoot = AndroidDefaultBasePackAssets.install(
                assets = assets,
                destinationRoot = File(canonicalFilesDir, "default-base-pack"),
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
            sandbox = screen
            initialize(screen, plan.applyGdxConfig(AndroidApplicationConfiguration()))
        } catch (failure: Throwable) {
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
