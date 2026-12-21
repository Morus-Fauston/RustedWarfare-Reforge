package com.rustedwarfare.reforge.android

import com.badlogic.gdx.backends.android.AndroidApplicationConfiguration
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.BuiltInUiThemeId
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.assets.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.outgame.OutGameRoute
import com.rustedwarfare.reforge.client.audio.PlaybackSound
import com.rustedwarfare.reforge.client.audio.PlaybackSoundFactory
import com.rustedwarfare.reforge.client.assets.ResourceId
import com.rustedwarfare.reforge.client.outgame.SkirmishMapSelectionState
import com.rustedwarfare.reforge.client.assets.TilesetAtlasResolver
import com.rustedwarfare.reforge.client.UserSettings
import com.rustedwarfare.reforge.client.session.ControlledScenario
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AndroidLauncherProductionConfigTest {

    private fun locateRepoRoot(): Path {
        val candidates = listOf(
            Paths.get("..", ".."),
            Paths.get(".."),
            Paths.get("."),
        ).map { it.toAbsolutePath().normalize() }
        return candidates.first { Files.isDirectory(it.resolve("Engine/core/src/main/resources/content/reforge-core")) }
    }

    private fun stageDefaultBasePackFromRepo(tempRoot: Path): Path {
        val repo = locateRepoRoot()
        val srcRoot = repo.resolve("Engine/core/src/main/resources/content/reforge-core")
        val assetBlobs = LinkedHashMap<String, ByteArray>()
        val manifestLines = ArrayList<String>()
        Files.walk(srcRoot).use { stream ->
            stream.filter { Files.isRegularFile(it) }.sorted().forEach { src ->
                val rel = "reforge-core/" + srcRoot.relativize(src).toString().replace('\\', '/')
                val bytes = Files.readAllBytes(src)
                val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                assetBlobs["default-base-pack/$rel"] = bytes
                manifestLines += "$rel\t${bytes.size}\t$sha"
            }
        }
        manifestLines.sort()
        assetBlobs["default-base-pack/asset-manifest.txt"] =
            manifestLines.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)

        return AndroidDefaultBasePackAssets.installFromStreams(
            destinationRoot = tempRoot.resolve("default-base-pack"),
            openAsset = { assetPath ->
                val bytes = checkNotNull(assetBlobs[assetPath]) { "Missing test asset: $assetPath" }
                ByteArrayInputStream(bytes)
            },
        )
    }

    @Test
    fun artRuntimeCountersAreMillisecondsAndUnavailableValuesRemainUnknown() {
        val stats = mutableMapOf("art.gc.gc-count" to "12", "art.gc.gc-time" to "300",
            "art.gc.blocking-gc-count" to "2", "art.gc.blocking-gc-time" to "40")
        val reader = ArtMemoryTelemetry { stats[it] }
        assertEquals(12L to 300L, reader.totalGcCountAndTimeMs())
        assertEquals(2L to 40L, reader.blockingGcCountAndTimeMs())
        assertNull(reader.currentThreadAllocatedBytes())
        stats["art.gc.gc-count"] = "invalid"
        stats["art.gc.blocking-gc-time"] = "-1"
        assertNull(reader.totalGcCountAndTimeMs())
        assertNull(reader.blockingGcCountAndTimeMs())
        assertNull(ArtMemoryTelemetry { error("stats disabled") }.totalGcCountAndTimeMs())
    }

    @Test
    fun productionDefaultEnablesAudioDisablesEvidenceFlushAndMountsUnifiedAppShellWithDefaultBasePack() {
        val tempRoot = Files.createTempDirectory("android-launcher-prod-test-").toAbsolutePath().normalize()
        try {
            val filesDir = tempRoot.resolve("files")
            val cacheDir = tempRoot.resolve("cache")
            val runsDir = tempRoot.resolve("external/runs")
            val legacyRoot = filesDir.resolve("owned-sandbox-v1/${DefaultBaseContentPack.LEGACY_ANDROID_ASSET_SUBPATH}")
            Files.createDirectories(legacyRoot)

            val stagedBaseRoot = stageDefaultBasePackFromRepo(filesDir)
            val plan = AndroidLaunchPlan.resolve(
                filesDir = filesDir,
                cacheDir = cacheDir,
                runsParentDir = runsDir,
                packagedBasePackRoot = stagedBaseRoot,
                legacySandboxRoot = legacyRoot,
                debuggable = false,
            )

            // 1. Audio enabled in production (disableAudio = false) + immersive mode enabled
            assertFalse(plan.disableAudio, "Production AndroidLauncher must enable audio (disableAudio = false)")
            assertTrue(plan.useImmersiveMode, "Production AndroidLauncher must keep useImmersiveMode = true")
            val gdxCfg = plan.applyGdxConfig(AndroidApplicationConfiguration())
            assertFalse(gdxCfg.disableAudio)
            assertTrue(gdxCfg.useImmersiveMode)

            // 2. Production default completely disables AndroidEvidence per-tick observation JSONL disk flushing
            assertSame(ClientEvidence.NONE, plan.evidence, "Production default must use ClientEvidence.NONE")
            assertNull(plan.androidEvidence)
            assertEquals(filesDir.resolve("diagnostics"), plan.diagnosticsDirectory)
            assertFalse(plan.evidence.capturesObservations)
            assertFalse(Files.exists(runsDir), "Production launch must not create runs/run-* diagnostic directories")

            // 3. Default base content pack aligned to shared DefaultBaseContentPack ("reforge:core") + playable .tmx maps
            assertEquals(stagedBaseRoot, plan.initialRoot)
            val other = AndroidLaunchPlan.resolve(
                filesDir = filesDir, cacheDir = cacheDir, runsParentDir = runsDir,
                packagedBasePackRoot = stagedBaseRoot, legacySandboxRoot = legacyRoot,
                debuggable = false, useLegacySandboxRootExtra = true,
            )
            assertEquals(legacyRoot.toAbsolutePath().normalize(), other.initialRoot)
            assertEquals(stagedBaseRoot, other.loadBenchmarkPack().pack.root)
            assertEquals(plan.loadBenchmarkPack().content.fingerprint, other.loadBenchmarkPack().content.fingerprint)
            assertTrue(Files.isRegularFile(plan.initialRoot.resolve("pack.json")))
            val packResult = ContentLoader.loadContentPack(plan.initialRoot)
            assertTrue(packResult is ContentResult.Success, "Expected DefaultBaseContentPack to load cleanly: $packResult")
            assertEquals("reforge:core", packResult.value.id)
            assertEquals(DefaultBaseContentPack.ID, plan.userSettingsStore.effective.enabledContentPacks.last())
            assertTrue(TilesetAtlasResolver.builtInSkirmishMaps().isNotEmpty(), "Expected bundled playable .tmx skirmish maps")

            // 4. VisualAssetSettings prepares both placeholder unit/terrain sprites AND all #1..#30 bundled sounds (incl. #22..#30 UI sounds)
            val preparedVisuals = plan.visualSettings.prepare(plan.visualSettings.initialSelection)
            assertTrue(preparedVisuals.units.containsKey("c_tank"))
            val sounds = assertNotNull(preparedVisuals.resolvedSounds)
            for (cueEvent in listOf(
                "reforge:events/tank-fire",
                "reforge:events/order-move",
                "reforge:events/order-attack",
                "reforge:events/order-attack-alt",
                "reforge:events/ui-click",
                "reforge:events/ui-queue-add",
                "reforge:events/ui-queue-remove",
                "reforge:events/ui-error",
                "reforge:events/alert-warning",
                "reforge:events/ui-message",
                "reforge:events/ui-tab-switch",
                "reforge:events/ui-modal-open",
                "reforge:events/ui-modal-close",
                "reforge:events/ui-match-start",
                "reforge:events/ui-match-victory",
                "reforge:events/ui-match-defeat",
            )) {
                assertNotNull(sounds.resolve(ResourceId.parse(cueEvent)), "Expected Android bundled sound event $cueEvent")
            }

            // Applying a theme selection persists into UserSettingsStore
            val boneSelection = plan.visualSettings.initialSelection.withPackOption(
                UserSettings.BASE_RESOURCE_PACK_ID,
                UserSettings.BASE_THEME_OPTION_ID,
                BuiltInUiThemeId.BONE.code,
            )
            val preparedBone = plan.visualSettings.prepare(boneSelection)
            plan.visualSettings.applyPrepared(preparedBone)
            assertEquals(BuiltInUiThemeId.BONE, plan.userSettingsStore.effective.themeId)

            // 5. Unified AppShell starts on MAIN_MENU (initialContent = false, openSetup = false) and default skirmish map launches cleanly
            assertFalse(plan.initialContent, "Production AndroidLauncher must set initialContent = false so default SkirmishLobby map selection & saved pack stacks activate")
            assertFalse(plan.openSetup)
            val noOpSoundFactory = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long = 1L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }
            val screen = plan.createBootstrapScreen(soundFactory = noOpSoundFactory)
            try {
                assertEquals(OutGameRoute.MAIN_MENU, screen.appShell.currentRoute)
                assertSame(plan.userSettingsStore, screen.userSettingsStore)
                assertEquals(BuiltInUiThemeId.BONE, screen.currentBuiltInThemeId)
                screen.appShell.push(OutGameRoute.SKIRMISH_LOBBY)
                assertEquals(OutGameRoute.SKIRMISH_LOBBY, screen.appShell.currentRoute)

                // Verify tapping Start in SkirmishLobby without manually opening MapPicker selects the default built-in .tmx map!
                val defaultLobbyCfg = screen.skirmishLobbyState.buildLaunchConfig()
                assertNotNull(defaultLobbyCfg.tmxPath, "Default SkirmishLobbyState must pre-select a built-in .tmx map")
                val prepMethod = BootstrapScreen::class.java.declaredMethods.first {
                    it.name.startsWith("prepareSkirmishLobbyLaunchOptionsForTest") && it.parameterCount == 1
                }.apply { isAccessible = true }
                prepMethod.invoke(screen, defaultLobbyCfg)
                val mapStateField = BootstrapScreen::class.java.getDeclaredField("skirmishMapState").apply { isAccessible = true }
                val mapState = mapStateField.get(screen) as SkirmishMapSelectionState
                val selectedTmx = assertNotNull(
                    mapState.selected,
                    "initialContent=false must bind default SkirmishLobby .tmx map on Start without requiring manual map picker change",
                )
                assertTrue(Files.isRegularFile(selectedTmx.path))
                assertEquals(115, packResult.value.units.size, "Default base pack must provide all 115 reforge:core declarations (112 skirmish identities + 3 T2 factory forms)")

                screen.appShell.push(OutGameRoute.SETTINGS)
                assertEquals(OutGameRoute.SETTINGS, screen.appShell.currentRoute)
            } finally {
                screen.dispose()
            }
        } finally {
            Files.walk(tempRoot).use { s ->
                s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    @Test
    fun explicitDiagnosticLaunchEnablesBufferedAndroidEvidenceAndFlushesCleanlyOnClose() {
        val tempRoot = Files.createTempDirectory("android-launcher-diag-test-").toAbsolutePath().normalize()
        try {
            val filesDir = tempRoot.resolve("files")
            val cacheDir = tempRoot.resolve("cache")
            val runsDir = tempRoot.resolve("external/runs")
            val legacyRoot = filesDir.resolve("owned-sandbox-v1/${DefaultBaseContentPack.LEGACY_ANDROID_ASSET_SUBPATH}")
            Files.createDirectories(legacyRoot)
            val stagedBaseRoot = stageDefaultBasePackFromRepo(filesDir)

            val plan = AndroidLaunchPlan.resolve(
                filesDir = filesDir,
                cacheDir = cacheDir,
                runsParentDir = runsDir,
                packagedBasePackRoot = stagedBaseRoot,
                legacySandboxRoot = legacyRoot,
                debuggable = true,
                developmentExtra = true,
                diagnosticsExtra = true,
            )

            val diag = assertNotNull(plan.androidEvidence, "diagnosticsExtra=true must create AndroidEvidence")
            assertFalse(diag.flushEachObservation, "Diagnostic AndroidEvidence must buffer per-tick observations by default")
            assertTrue(plan.evidence.capturesObservations)
            assertFalse(plan.initialContent)

            val legacyInstrumentationPlan = AndroidLaunchPlan.resolve(
                filesDir = filesDir,
                cacheDir = cacheDir,
                runsParentDir = runsDir,
                packagedBasePackRoot = stagedBaseRoot,
                legacySandboxRoot = legacyRoot,
                debuggable = true,
                diagnosticsExtra = true,
                flushEachObservationExtra = true,
                openSetupExtra = true,
                useLegacySandboxRootExtra = true,
            )
            try {
                assertTrue(legacyInstrumentationPlan.initialContent, "Legacy instrumentation extras must preserve initialContent = true")
                assertTrue(legacyInstrumentationPlan.openSetup)
                assertEquals(legacyRoot, legacyInstrumentationPlan.initialRoot)
            } finally {
                legacyInstrumentationPlan.androidEvidence?.close()
            }

            val scenario = ControlledScenario.load(
                locateRepoRoot().resolve("SimulationTest/public/inputs/production-combat/combat"),
            )
            SandboxSession(scenario).use { session ->
                // Single observation stays in the 64 KiB BufferedWriter until explicit flush/close!
                diag.recordObservation("step", session.observation, generation = 1L)
                assertEquals(0L, diag.logFile.length(), "Buffered observation must not force synchronous disk flush per tick")
            }

            diag.close()
            val written = diag.logFile.readText(Charsets.UTF_8)
            assertTrue(written.contains("\"kind\":\"observation\""), "Closing AndroidEvidence must flush buffered observations")
            assertTrue(written.contains("\"kind\":\"evidence-completed\""), "Closing AndroidEvidence must write evidence-completed")
        } finally {
            Files.walk(tempRoot).use { s ->
                s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    @Test
    fun bundledOriginalVisualsLoaderIsAbsentByDefaultAndPreparesWhenPresent() {
        val tempRoot = Files.createTempDirectory("android-bundled-orig-test-")
        try {
            val missing = AndroidBundledOriginalVisualsAssets.installFromStreamsIfPresent(
                destinationRoot = tempRoot.resolve("none"),
                openAsset = { null },
            )
            assertNull(missing, "Default public APK without bundled-original-visuals must return null")

            val store = com.rustedwarfare.reforge.client.UserSettingsStore(tempRoot.resolve("settings.json"))
            val defaultSettings = AndroidVisualAssetSettings(store, tempRoot.resolve("cache-default"), null)
            assertEquals(
                listOf(com.rustedwarfare.reforge.client.assets.VisualAssetSource.PLACEHOLDER.resourcePackId),
                defaultSettings.availableResourcePacks.map { it.id.value },
            )
            assertEquals(com.rustedwarfare.reforge.client.assets.VisualAssetSource.PLACEHOLDER, defaultSettings.initialSelection.source)

            val envDir = System.getenv("TEST_PRIVATE_ORIGINAL_VISUALS_DIR")?.takeIf { it.isNotBlank() }?.let(Path::of)
            if (envDir != null && Files.isRegularFile(envDir.resolve("manifest.json"))) {
                val origSettings = AndroidVisualAssetSettings(store, tempRoot.resolve("cache-orig"), envDir)
                assertTrue(
                    origSettings.availableResourcePacks.any { it.id.value == com.rustedwarfare.reforge.client.assets.VisualAssetSource.ORIGINAL.resourcePackId },
                )
                assertEquals(com.rustedwarfare.reforge.client.assets.VisualAssetSource.ORIGINAL, origSettings.initialSelection.source)
                val prepared = origSettings.prepare(origSettings.initialSelection)
                assertTrue(prepared.profileId.startsWith("rw.pc."), "Expected PC mapped original profileId, got ${prepared.profileId}")
                val resolved = prepared.resolvedImages
                assertNotNull(resolved)
                assertTrue(
                    resolved!!.providers.values.count { it == com.rustedwarfare.reforge.client.assets.VisualAssetSource.ORIGINAL.resourcePackId } >= 100,
                    "Expected >=100 original resource providers, got ${resolved.providers.values.count { it == com.rustedwarfare.reforge.client.assets.VisualAssetSource.ORIGINAL.resourcePackId }}",
                )
            }
        } finally {
            Files.walk(tempRoot).use { s ->
                s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    @Test
    fun androidManifestDeclaresOfficialAdaptiveAndRoundLauncherIconsWithoutSystemPlaceholder() {
        val repo = locateRepoRoot()
        val manifestPath = repo.resolve("Engine/android/src/main/AndroidManifest.xml")
        val manifest = String(Files.readAllBytes(manifestPath), Charsets.UTF_8)
        assertTrue(manifest.contains("""android:icon="@mipmap/ic_launcher""""), "Missing @mipmap/ic_launcher in AndroidManifest.xml")
        assertTrue(manifest.contains("""android:roundIcon="@mipmap/ic_launcher_round""""), "Missing @mipmap/ic_launcher_round in AndroidManifest.xml")
        assertFalse(manifest.contains("sym_def_app_icon"), "AndroidManifest.xml must not reference sym_def_app_icon")

        val resDir = repo.resolve("Engine/android/src/main/res")
        val requiredResources = listOf(
            "drawable/ic_launcher_background.xml",
            "drawable/ic_launcher_foreground.xml",
            "drawable/ic_launcher_monochrome.xml",
            "mipmap-anydpi-v26/ic_launcher.xml",
            "mipmap-anydpi-v26/ic_launcher_round.xml",
            "mipmap-mdpi/ic_launcher.png",
            "mipmap-mdpi/ic_launcher_round.png",
            "mipmap-hdpi/ic_launcher.png",
            "mipmap-hdpi/ic_launcher_round.png",
            "mipmap-xhdpi/ic_launcher.png",
            "mipmap-xhdpi/ic_launcher_round.png",
            "mipmap-xxhdpi/ic_launcher.png",
            "mipmap-xxhdpi/ic_launcher_round.png",
            "mipmap-xxxhdpi/ic_launcher.png",
            "mipmap-xxxhdpi/ic_launcher_round.png",
        )
        for (rel in requiredResources) {
            val f = resDir.resolve(rel)
            assertTrue(Files.isRegularFile(f) && Files.size(f) > 0, "Missing Android official icon resource: $rel")
        }
    }
}
