package com.rustedwarfare.reforge.client.audio

import com.rustedwarfare.reforge.client.UserSettings
import com.rustedwarfare.reforge.client.UserSettingsStore
import com.rustedwarfare.reforge.client.assets.BgmAudioSource
import com.rustedwarfare.reforge.client.assets.BgmSlot
import com.rustedwarfare.reforge.client.assets.ResourceBgmComposer
import com.rustedwarfare.reforge.client.assets.ResourceBgmManifest
import com.rustedwarfare.reforge.client.assets.ResourceId
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.*

class EngP041004BgmStreamingAndLifecycleTest {

    // Keep the original ordering assumptions in the lifecycle scenarios.
    private val identityShuffle = object : java.util.Random() {
        override fun nextInt(bound: Int): Int = bound - 1
    }

    @TempDir
    lateinit var tempDir: Path

    private class FakePlaybackMusic(val source: BgmAudioSource) : PlaybackMusic {
        override var volume: Float = 0f
        override var isLooping: Boolean = false
        override var isPlaying: Boolean = false
            private set
        val seekHistory = ArrayList<Float>()
        override var positionSeconds: Float = 0f
            set(value) {
                field = value
                seekHistory += value
            }

        var playCalls: Int = 0
        var pauseCalls: Int = 0
        var stopCalls: Int = 0
        var closed: Boolean = false
            private set
        private var completionListener: (() -> Unit)? = null

        override fun play(): Boolean {
            check(!closed) { "play() on closed stream" }
            playCalls++
            isPlaying = true
            return true
        }

        override fun pause() {
            if (!closed) {
                pauseCalls++
                isPlaying = false
            }
        }

        override fun stop() {
            if (!closed) {
                stopCalls++
                isPlaying = false
                positionSeconds = 0f
            }
        }

        override fun setOnCompletionListener(listener: (() -> Unit)?) {
            completionListener = listener
        }

        fun captureCompletionListener(): (() -> Unit)? = completionListener

        fun simulateTrackEnded() {
            isPlaying = false
            completionListener?.invoke()
        }

        fun simulateStoppedWithoutCallback() {
            isPlaying = false
        }

        override fun close() {
            closed = true
            isPlaying = false
            completionListener = null
        }
    }

    private fun testFixtureOggBytes(): ByteArray {
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream("bgm-test/tiny-sample.ogg")) {
            "Missing tiny test .ogg fixture in src/test/resources/bgm-test/tiny-sample.ogg"
        }
        return stream.use { it.readBytes() }
    }

    @Test
    fun builtInBgmJsonIsValidEmptySilentNoOpAndMainResourcesContainZeroPlaceholderOggFiles() {
        val builtInBytes = checkNotNull(javaClass.classLoader.getResourceAsStream("sounds/bgm.json")) {
            "Built-in sounds/bgm.json must exist in client main resources"
        }.use { it.readBytes() }
        val manifest = ResourceBgmManifest.read(builtInBytes, "sounds/bgm.json")
        assertEquals(1, manifest.formatVersion)
        assertTrue(manifest.isAllEmpty, "Default bundled bgm.json must leave all 4 slots empty")
        for (slot in BgmSlot.entries) {
            assertEquals(emptyList(), manifest.declarationFor(slot)?.tracks)
        }

        val catalog = ResourceBgmComposer.loadFromSettings(UserSettings())
        assertTrue(catalog.isEmpty)

        var openCount = 0
        ClientBgmController(musicFactory = PlaybackMusicFactory { openCount++; FakePlaybackMusic(it) }).use { ctrl ->
            ctrl.applySettings(UserSettings())
            ctrl.applyCatalog(catalog)
            for (sc in BgmScene.entries) {
                ctrl.setScene(sc)
                ctrl.update(0.5f)
            }
            assertEquals(0, openCount, "Empty default bgm.json must be 100% silent no-op")
            assertFalse(ctrl.hasOpenStreams)
        }

        // Guard: ZERO .ogg placeholder BGM files in Engine/client/src/main/resources!
        val mainResources = listOf(
            Paths.get("client/src/main/resources"),
            Paths.get("Engine/client/src/main/resources"),
            Paths.get("src/main/resources"),
        ).firstOrNull { Files.isDirectory(it) }
        assertNotNull(mainResources, "Unable to locate client main/resources directory")
        val oggFiles = Files.walk(mainResources).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".ogg", ignoreCase = true) }
                .toList()
        }
        assertEquals(emptyList(), oggFiles, "Main resources must never contain placeholder .ogg files: $oggFiles")
    }

    @Test
    fun manifestValidationRejectsTraversalNonOggBadNumbersAndDuplicates() {
        val validJson = """
            {
              "formatVersion": 1,
              "slots": {
                "shell": [
                  { "id": "reforge:bgm/shell-main", "file": "shell-main.ogg", "gain": 0.9, "loopStartSec": 12.5, "stems": { "ambient": "stems/shell-ambient.ogg" } }
                ],
                "match": {
                  "append": true,
                  "tracks": [
                    { "id": "reforge:bgm/match-01", "file": "match/01.ogg" }
                  ]
                },
                "settlementVictory": [],
                "settlementDefeat": []
              }
            }
        """.trimIndent()
        val parsed = ResourceBgmManifest.read(validJson.toByteArray(Charsets.UTF_8), "bgm.json")
        assertEquals(1, parsed.declarationFor(BgmSlot.SHELL)?.tracks?.size)
        val shellTrack = parsed.declarationFor(BgmSlot.SHELL)!!.tracks.single()
        assertEquals(ResourceId.parse("reforge:bgm/shell-main"), shellTrack.id)
        assertEquals(0.9f, shellTrack.gain, 1e-5f)
        assertEquals(12.5, shellTrack.loopStartSec, 1e-6)
        assertEquals(mapOf("ambient" to "stems/shell-ambient.ogg"), shellTrack.stems)
        assertTrue(parsed.declarationFor(BgmSlot.MATCH)!!.append)

        val badManifests = listOf(
            // Traversal ..
            """{"formatVersion":1,"slots":{"shell":[{"id":"reforge:bgm/a","file":"../escape.ogg"}]}}""",
            // Absolute path
            """{"formatVersion":1,"slots":{"shell":[{"id":"reforge:bgm/a","file":"/abs/a.ogg"}]}}""",
            // Windows backslash / drive letter
            """{"formatVersion":1,"slots":{"shell":[{"id":"reforge:bgm/a","file":"C:\\music\\a.ogg"}]}}""",
            // Non-.ogg extension
            """{"formatVersion":1,"slots":{"shell":[{"id":"reforge:bgm/a","file":"track.wav"}]}}""",
            // Negative gain
            """{"formatVersion":1,"slots":{"shell":[{"id":"reforge:bgm/a","file":"a.ogg","gain":-0.1}]}}""",
            // Negative loopStartSec
            """{"formatVersion":1,"slots":{"shell":[{"id":"reforge:bgm/a","file":"a.ogg","loopStartSec":-1.0}]}}""",
            // Unsupported formatVersion
            """{"formatVersion":2,"slots":{"shell":[]}}""",
            // Unknown slot
            """{"formatVersion":1,"slots":{"credits":[]}}""",
            // Duplicate track ID in same slot
            """{"formatVersion":1,"slots":{"match":[{"id":"reforge:bgm/dup","file":"a.ogg"},{"id":"reforge:bgm/dup","file":"b.ogg"}]}}""",
            // Invalid stems traversal
            """{"formatVersion":1,"slots":{"shell":[{"id":"reforge:bgm/a","file":"a.ogg","stems":{"low":"../bad.ogg"}}]}}""",
            // Non-integer formatVersion 1.0
            """{"formatVersion":1.0,"slots":{"shell":[]}}""",
            // Bare ".ogg" filename
            """{"formatVersion":1,"slots":{"shell":[{"id":"reforge:bgm/a","file":".ogg"}]}}""",
            // Duplicate stem key
            """{"formatVersion":1,"slots":{"shell":[{"id":"reforge:bgm/a","file":"a.ogg","stems":{"low":"a.ogg","low":"b.ogg"}}]}}""",
        )
        for (bad in badManifests) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for: $bad") {
                ResourceBgmManifest.read(bad.toByteArray(Charsets.UTF_8), "bgm.json")
            }
        }
    }

    @Test
    fun composerLayersExternalPacksWithPriorityOverrideMatchAppendAndHotReload() {
        val oggBytes = testFixtureOggBytes()
        val lowPackDir = Files.createDirectories(tempDir.resolve("pack-low"))
        val lowSounds = Files.createDirectories(lowPackDir.resolve("sounds"))
        Files.write(lowSounds.resolve("shell-low.ogg"), oggBytes)
        Files.write(lowSounds.resolve("match-low.ogg"), oggBytes)
        Files.write(lowSounds.resolve("victory-low.ogg"), oggBytes)
        Files.writeString(
            lowSounds.resolve("bgm.json"),
            """
            {
              "formatVersion": 1,
              "slots": {
                "shell": [ { "id": "packlow:bgm/shell", "file": "shell-low.ogg", "gain": 0.9 } ],
                "match": [ { "id": "packlow:bgm/match1", "file": "match-low.ogg", "gain": 1.0 } ],
                "settlementVictory": [ { "id": "packlow:bgm/win", "file": "victory-low.ogg" } ],
                "settlementDefeat": []
              }
            }
            """.trimIndent(),
        )

        val highPackDir = Files.createDirectories(tempDir.resolve("pack-high"))
        val highSounds = Files.createDirectories(highPackDir.resolve("sounds"))
        Files.write(highSounds.resolve("shell-high.ogg"), oggBytes)
        Files.write(highSounds.resolve("match-high.ogg"), oggBytes)
        Files.writeString(
            highSounds.resolve("bgm.json"),
            """
            {
              "formatVersion": 1,
              "slots": {
                "shell": [ { "id": "packhigh:bgm/shell", "file": "shell-high.ogg", "loopStartSec": 4.25 } ],
                "match": {
                  "append": true,
                  "tracks": [ { "id": "packhigh:bgm/match2", "file": "match-high.ogg" } ]
                },
                "settlementVictory": [],
                "settlementDefeat": []
              }
            }
            """.trimIndent(),
        )

        val settings = UserSettings(
            enabledResourcePacks = listOf("pack:high", "pack:low", UserSettings.BASE_RESOURCE_PACK_ID),
            knownResourcePackPaths = mapOf(
                "pack:high" to highPackDir.resolve("pack.json").toString(),
                "pack:low" to lowPackDir.resolve("pack.json").toString(),
            ),
        )
        val composed = ResourceBgmComposer.loadFromSettings(settings)

        // Shell overridden by pack:high
        val shellTracks = composed.tracksFor(BgmSlot.SHELL)
        assertEquals(1, shellTracks.size)
        assertEquals("pack:high", shellTracks.single().providerPackId)
        assertEquals(4.25, shellTracks.single().loopStartSec, 1e-6)
        assertIs<BgmAudioSource.LocalFile>(shellTracks.single().source)

        // Match appended (low + high -> 2 tracks in rotation pool)
        val matchTracks = composed.tracksFor(BgmSlot.MATCH)
        assertEquals(listOf("packlow:bgm/match1", "packhigh:bgm/match2"), matchTracks.map { it.id.value })

        // Empty settlementVictory in high pack falls through to low pack!
        val winTracks = composed.tracksFor(BgmSlot.SETTLEMENT_VICTORY)
        assertEquals(1, winTracks.size)
        assertEquals("pack:low", winTracks.single().providerPackId)

        // settlementDefeat remains empty across all layers
        assertTrue(composed.tracksFor(BgmSlot.SETTLEMENT_DEFEAT).isEmpty())
    }

    @Test
    fun controllerCrossfadesDucksEmptySettlementLoopsIntroAndSuspendsOnMuteOrHostPause() {
        val opened = ArrayList<FakePlaybackMusic>()
        val factory = PlaybackMusicFactory { src -> FakePlaybackMusic(src).also(opened::add) }

        val oggFixture = BgmAudioSource.Classpath("bgm-test/tiny-sample.ogg")
        val shellManifest = ResourceBgmManifest.read(
            """
            {
              "formatVersion": 1,
              "slots": {
                "shell": [ { "id": "test:bgm/shell", "file": "shell.ogg", "gain": 1.0, "loopStartSec": 0.0 } ],
                "match": [ { "id": "test:bgm/match", "file": "match.ogg", "gain": 1.0, "loopStartSec": 8.5 } ],
                "settlementVictory": [ { "id": "test:bgm/victory", "file": "victory.ogg", "gain": 1.0, "loopStartSec": 0.0 } ],
                "settlementDefeat": []
              }
            }
            """.trimIndent().toByteArray(Charsets.UTF_8),
            "bgm.json",
        )
        val catalog = ResourceBgmComposer.compose(
            listOf(ResourceBgmComposer.Layer("test:pack", shellManifest) { oggFixture }),
        )

        ClientBgmController(musicFactory = factory, crossfadeSeconds = 1.2f, settlementDuckFactor = 0.55f).use { ctrl ->
            // Default settings: master=1.0, bgmVolume=0.70, muted=false -> effective 0.70
            ctrl.applySettings(UserSettings())
            assertEquals(0.70f, ctrl.effectiveMasterGain, 1e-4f)

            ctrl.applyCatalog(catalog)
            ctrl.setScene(BgmScene.SHELL)
            assertEquals(1, opened.size)
            val shellStream = opened[0]
            assertTrue(shellStream.isLooping, "loopStartSec == 0.0 must use native setLooping(true)")
            assertTrue(shellStream.isPlaying)
            assertEquals(0.70f, shellStream.volume, 1e-3f)

            // 1) Crossfade SHELL -> MATCH over 1.2s (check midpoint 0.6s and completion 1.2s)
            ctrl.setScene(BgmScene.MATCH)
            assertEquals(2, opened.size)
            val matchStream = opened[1]
            assertFalse(matchStream.isLooping, "loopStartSec > 0.0 must disable native looping and seek on completion")
            assertEquals(0.0f, matchStream.volume, 1e-3f)

            // Step 0.6s in 0.2s increments (halfway through 1.2s crossfade)
            repeat(3) { ctrl.update(0.2f) }
            assertEquals(0.35f, matchStream.volume, 0.02f)
            assertEquals(0.35f, shellStream.volume, 0.02f)
            assertFalse(shellStream.closed)

            // Finish remaining 0.6s -> match at full 0.70, shell closed cleanly
            repeat(3) { ctrl.update(0.2f) }
            assertEquals(0.70f, matchStream.volume, 1e-3f)
            assertTrue(shellStream.closed, "Outgoing stream must be disposed once crossfade completes")

            // 2) Dual-mode loopStartSec > 0.0: completion callback & frame-end fallback seek to 8.5s
            matchStream.simulateTrackEnded()
            assertTrue(matchStream.isPlaying)
            assertEquals(8.5f, matchStream.positionSeconds, 1e-3f)
            matchStream.positionSeconds = 0f
            matchStream.simulateStoppedWithoutCallback()
            ctrl.update(0.05f)
            assertTrue(matchStream.isPlaying)
            assertEquals(8.5f, matchStream.positionSeconds, 1e-3f)

            // 3) Empty settlementDefeat slot -> keep matchStream playing & duck smoothly to 55% over exact 1.2s (0.6s midpoint = 0.775)!
            ctrl.setScene(BgmScene.SETTLEMENT_DEFEAT)
            assertEquals(2, opened.size, "Empty settlement slot must NOT open a new track or cut match music")
            assertSame(matchStream, opened.last())
            repeat(3) { ctrl.update(0.2f) }
            assertEquals(0.775f, ctrl.currentDuckFactor, 1e-3f, "0.6s midpoint of 1.0 -> 0.55 ducking over 1.2s must equal 0.775")
            assertEquals(0.70f * 0.775f, matchStream.volume, 1e-3f)
            repeat(3) { ctrl.update(0.2f) }
            assertEquals(0.55f, ctrl.currentDuckFactor, 1e-3f)
            assertEquals(0.70f * 0.55f, matchStream.volume, 1e-3f)
            assertTrue(matchStream.isPlaying)

            // Return to MATCH from ducked state -> smoothly un-duck back to 1.0 over exact 1.2s (0.6s midpoint = 0.775)
            ctrl.setScene(BgmScene.MATCH)
            repeat(3) { ctrl.update(0.2f) }
            assertEquals(0.775f, ctrl.currentDuckFactor, 1e-3f)
            repeat(3) { ctrl.update(0.2f) }
            assertEquals(1.0f, ctrl.currentDuckFactor, 1e-3f)
            assertEquals(0.70f, matchStream.volume, 1e-3f)
            assertEquals(2, opened.size)

            // 4) Configured settlementVictory slot -> crossfade over 1.2s to victory track
            ctrl.setScene(BgmScene.SETTLEMENT_VICTORY)
            assertEquals(3, opened.size)
            val victoryStream = opened[2]
            repeat(6) { ctrl.update(0.2f) }
            assertTrue(matchStream.closed)
            assertEquals(0.70f, victoryStream.volume, 1e-3f)

            // 5) bgmVolume == 0f / muted / onHostPause immediately suspend streaming decoder
            ctrl.applySettings(UserSettings(bgmVolume = 0f))
            assertTrue(ctrl.isSuspended)
            assertFalse(victoryStream.isPlaying)
            assertEquals(0f, victoryStream.volume, 1e-5f)

            // Un-mute to 0.50f -> resumes immediately
            ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 0.50f))
            assertFalse(ctrl.isSuspended)
            assertTrue(victoryStream.isPlaying)
            assertEquals(0.50f, victoryStream.volume, 1e-3f)

            // Global mute suspends again
            ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 0.50f, muted = true))
            assertTrue(ctrl.isSuspended)
            assertFalse(victoryStream.isPlaying)
            ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 0.50f, muted = false))
            assertTrue(victoryStream.isPlaying)

            // Android/Host onPause suspends immediately, onResume resumes playback cleanly
            ctrl.onHostPause()
            assertTrue(ctrl.isSuspended)
            assertFalse(victoryStream.isPlaying)
            ctrl.onHostResume()
            assertFalse(ctrl.isSuspended)
            assertTrue(victoryStream.isPlaying)
            assertEquals(0.50f, victoryStream.volume, 1e-3f)
        }
        assertTrue(opened.all { it.closed }, "Closing controller must dispose every opened PlaybackMusic stream")
    }

    @Test
    fun userSettingsPersistsBgmVolumeWithDefaultFallbackAndMultiTrackRotationAdvancesPool() {
        val settingsFile = tempDir.resolve("settings.json")
        // Legacy settings.json without bgmVolume falls back cleanly to 0.70f
        Files.writeString(
            settingsFile,
            """{"schemaVersion":1,"language":"zh","masterVolume":0.8,"sfxVolume":0.6,"muted":false}""",
        )
        val store = UserSettingsStore(settingsFile)
        assertEquals(0.70f, store.effective.bgmVolume, 1e-4f)

        store.update { it.copy(bgmVolume = 0.35f) }
        val reloaded = UserSettingsStore(settingsFile).effective
        assertEquals(0.35f, reloaded.bgmVolume, 1e-4f)

        // Multi-track match rotation advances across tracks cleanly
        val opened = ArrayList<FakePlaybackMusic>()
        val manifest = ResourceBgmManifest.read(
            """
            {
              "formatVersion": 1,
              "slots": {
                "match": [
                  { "id": "test:bgm/m1", "file": "m1.ogg" },
                  { "id": "test:bgm/m2", "file": "m2.ogg" }
                ]
              }
            }
            """.trimIndent().toByteArray(Charsets.UTF_8),
            "bgm.json",
        )
        val catalog = ResourceBgmComposer.compose(
            listOf(ResourceBgmComposer.Layer("test:pack", manifest) { BgmAudioSource.Classpath("bgm-test/$it") }),
        )
        ClientBgmController(random = identityShuffle, musicFactory = PlaybackMusicFactory { FakePlaybackMusic(it).also(opened::add) }).use { ctrl ->
            ctrl.applySettings(UserSettings())
            ctrl.applyCatalog(catalog)
            ctrl.setScene(BgmScene.MATCH)
            assertEquals("test:bgm/m1", ctrl.activeTrack?.id?.value)
            assertFalse(opened[0].isLooping, "Multi-track pool must not hard-loop first track")

            opened[0].simulateTrackEnded()
            assertEquals("test:bgm/m2", ctrl.activeTrack?.id?.value)
            assertTrue(opened[0].closed)
        }
    }

    @Test
    fun hotCatalogSwapDuringDuckingSilentPauseResumeNoJumpFadeOutAndFallbackTrackOpen() {
        val opened = ArrayList<FakePlaybackMusic>()
        val manifestA = ResourceBgmManifest.read(
            """
            {
              "formatVersion": 1,
              "slots": {
                "shell": [ { "id": "packa:bgm/shell", "file": "shell-a.ogg" } ],
                "match": [ { "id": "packa:bgm/match", "file": "match-a.ogg" } ],
                "settlementVictory": [],
                "settlementDefeat": []
              }
            }
            """.trimIndent().toByteArray(Charsets.UTF_8),
            "bgm.json",
        )
        val manifestB = ResourceBgmManifest.read(
            """
            {
              "formatVersion": 1,
              "slots": {
                "shell": [ { "id": "packb:bgm/shell", "file": "shell-b.ogg" } ],
                "match": [ { "id": "packb:bgm/match", "file": "match-b.ogg" } ],
                "settlementVictory": [],
                "settlementDefeat": []
              }
            }
            """.trimIndent().toByteArray(Charsets.UTF_8),
            "bgm.json",
        )
        val catA = ResourceBgmComposer.compose(
            listOf(ResourceBgmComposer.Layer("pack:a", manifestA) { BgmAudioSource.Classpath("bgm-test/$it") }),
        )
        val catB = ResourceBgmComposer.compose(
            listOf(ResourceBgmComposer.Layer("pack:b", manifestB) { BgmAudioSource.Classpath("bgm-test/$it") }),
        )

        ClientBgmController(
            musicFactory = PlaybackMusicFactory { FakePlaybackMusic(it).also(opened::add) },
            crossfadeSeconds = 1.2f,
            settlementDuckFactor = 0.55f,
        ).use { ctrl ->
            ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 0.80f))
            ctrl.setScene(BgmScene.MATCH)
            ctrl.applyCatalog(catA)
            val matchA = opened[0]
            assertEquals(0.80f, matchA.volume, 1e-3f)

            // Enter ducked settlement (empty settlementVictory -> ducks matchA to 55%)
            ctrl.setScene(BgmScene.SETTLEMENT_VICTORY)
            repeat(6) { ctrl.update(0.2f) }
            assertEquals(0.80f * 0.55f, matchA.volume, 1e-3f)

            // 1) Hot-swap pack A -> pack B while ducked: old matchA stops & new matchB stays ducked at 55%!
            ctrl.applyCatalog(catB)
            assertEquals(2, opened.size)
            val matchB = opened[1]
            // matchA outgoing fade-out starts at <= 0.80 * 0.55 (never jumps back to 0.80!)
            assertTrue(matchA.volume <= 0.80f * 0.55f + 1e-3f, "Ducked outgoing stream must not jump up on fade-out")
            repeat(6) { ctrl.update(0.2f) }
            assertTrue(matchA.closed)
            assertEquals("packb:bgm/match", ctrl.activeTrack?.id?.value)
            assertEquals(0.80f * 0.55f, matchB.volume, 1e-3f)

            // 2) Transitioning from ducked settlement back to SHELL fades out matchB from <= 55% with zero level jump!
            ctrl.setScene(BgmScene.SHELL)
            val shellB = opened[2]
            assertTrue(matchB.volume <= 0.80f * 0.55f + 1e-3f, "Ducked match returning to shell must not jump back to 100%")
            repeat(6) { ctrl.update(0.2f) }
            assertTrue(matchB.closed)
            assertEquals(0.80f, shellB.volume, 1e-3f)

            // 3) Unloading all packs during ducked settlement immediately releases old match stream (zero stale playback)
            ctrl.setScene(BgmScene.MATCH)
            repeat(6) { ctrl.update(0.2f) }
            val matchB2 = opened[3]
            ctrl.setScene(BgmScene.SETTLEMENT_DEFEAT)
            repeat(6) { ctrl.update(0.2f) }
            ctrl.applyCatalog(ResourceBgmComposer.EMPTY)
            assertTrue(matchB2.closed, "Unloading active pack during ducked settlement must close stale stream")
            assertFalse(ctrl.hasOpenStreams)

            // 4) Muted state + onHostPause() + onHostResume() MUST stay suspended (never erroneously resume playback!)
            ctrl.applyCatalog(catA)
            ctrl.setScene(BgmScene.SHELL)
            val shellA = opened[4]
            assertTrue(shellA.isPlaying)
            ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 0.80f, muted = true))
            assertTrue(ctrl.isSuspended)
            assertFalse(shellA.isPlaying)
            ctrl.onHostPause()
            ctrl.onHostResume()
            assertTrue(ctrl.isSuspended, "Resuming host while muted must remain suspended")
            assertFalse(shellA.isPlaying, "Muted stream must never resume on host onResume")
        }

        // 5) GdxPlaybackMusicFactory degrades silently to null without audio backend / missing file
        assertNull(GdxPlaybackMusicFactory.open(BgmAudioSource.Classpath("sounds/nonexistent-track.ogg")))

        // 6) Multi-track pool skips first unopenable track and falls back to second valid track
        val poolManifest = ResourceBgmManifest.read(
            """
            {
              "formatVersion": 1,
              "slots": {
                "match": [
                  { "id": "test:bgm/missing", "file": "missing.ogg" },
                  { "id": "test:bgm/fallback", "file": "fallback.ogg" }
                ]
              }
            }
            """.trimIndent().toByteArray(Charsets.UTF_8),
            "bgm.json",
        )
        val poolCat = ResourceBgmComposer.compose(
            listOf(ResourceBgmComposer.Layer("test:pool", poolManifest) { BgmAudioSource.Classpath("bgm-test/$it") }),
        )
        val poolOpened = ArrayList<FakePlaybackMusic>()
        ClientBgmController(
            musicFactory = PlaybackMusicFactory { src ->
                if ((src as BgmAudioSource.Classpath).resourcePath.endsWith("missing.ogg")) null
                else FakePlaybackMusic(src).also(poolOpened::add)
            },
        ).use { ctrl ->
            ctrl.applySettings(UserSettings())
            ctrl.applyCatalog(poolCat)
            ctrl.setScene(BgmScene.MATCH)
            assertEquals("test:bgm/fallback", ctrl.activeTrack?.id?.value)
            assertEquals(1, poolOpened.size)
            assertTrue(poolOpened.single().isPlaying)
        }
    }

    @Test
    fun midFadeReversalDelayedCompletionDedupCrossThreadOwnerDrainAndOutgoingPackUnloadDisposal() {
        val opened = ArrayList<FakePlaybackMusic>()
        val manifest = ResourceBgmManifest.read(
            """
            {
              "formatVersion": 1,
              "slots": {
                "shell": [],
                "match": [ { "id": "test:bgm/match", "file": "match.ogg", "gain": 1.0, "loopStartSec": 8.5 } ],
                "settlementVictory": [],
                "settlementDefeat": []
              }
            }
            """.trimIndent().toByteArray(Charsets.UTF_8),
            "bgm.json",
        )
        val catalog = ResourceBgmComposer.compose(
            listOf(ResourceBgmComposer.Layer("test:pack", manifest) { BgmAudioSource.Classpath("bgm-test/$it") }),
        )

        ClientBgmController(
            musicFactory = PlaybackMusicFactory { FakePlaybackMusic(it).also(opened::add) },
            crossfadeSeconds = 1.2f,
            settlementDuckFactor = 0.55f,
        ).use { ctrl ->
            ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 1.0f))
            ctrl.setScene(BgmScene.MATCH)
            ctrl.applyCatalog(catalog)
            val match = opened.single()
            assertEquals(1.0f, match.volume, 1e-4f)

            // 1) Mid-fade reversal: 1.0 -> 0.55 for 0.4s reaches 0.85, then reversing back to MATCH takes full 1.2s (0.6s -> 0.925)!
            ctrl.setScene(BgmScene.SETTLEMENT_DEFEAT)
            repeat(2) { ctrl.update(0.2f) }
            assertEquals(0.85f, ctrl.currentDuckFactor, 1e-3f)
            ctrl.setScene(BgmScene.MATCH)
            repeat(3) { ctrl.update(0.2f) }
            assertEquals(0.925f, ctrl.currentDuckFactor, 1e-3f, "Midpoint of reversed 0.85 -> 1.0 ramp must be 0.925")
            repeat(3) { ctrl.update(0.2f) }
            assertEquals(1.0f, ctrl.currentDuckFactor, 1e-3f)

            // 2) Playback-generation completion deduplication:
            // Frame fallback detects !isPlaying first and restarts/seeks to 8.5f; late cycle-1 callback MUST NOT seek again!
            val staleCycle1Callback = checkNotNull(match.captureCompletionListener())
            match.seekHistory.clear()
            match.simulateStoppedWithoutCallback()
            ctrl.update(0.05f) // Frame fallback restarts cycle 2 and seeks once to 8.5f
            assertEquals(listOf(8.5f), match.seekHistory.toList())
            match.positionSeconds = 9.2f // Simulate normal playback progress in cycle 2
            match.seekHistory.clear()
            // Late cycle-1 callback fires both via captured listener AND current listener while cycle 2 is playing:
            staleCycle1Callback.invoke()
            match.captureCompletionListener()?.invoke()
            assertEquals(emptyList(), match.seekHistory.toList(), "Late completion callback from prior cycle must not re-seek active cycle")
            assertEquals(9.2f, match.positionSeconds, 1e-4f)

            // 3) Cross-thread Android Looper completion callback is queued onto audio owner thread and drained on update()
            match.seekHistory.clear()
            match.simulateStoppedWithoutCallback()
            val cycle2Callback = checkNotNull(match.captureCompletionListener())
            val bgThread = Thread { cycle2Callback.invoke() }
            bgThread.start()
            bgThread.join()
            assertEquals(emptyList(), match.seekHistory.toList(), "Foreign thread callback must not touch PlaybackMusic off owner thread")
            ctrl.update(0.02f)
            assertEquals(listOf(8.5f), match.seekHistory.toList(), "Queued completion must be applied on next owner-thread update()")

            // 4) Unloading pack while primary == null and outgoing != null immediately closes outgoing fade-out stream!
            ctrl.setScene(BgmScene.SETTLEMENT_DEFEAT)
            repeat(6) { ctrl.update(0.2f) }
            assertEquals(0.55f, match.volume, 1e-3f)
            // Switch to empty SHELL slot -> primary becomes null, ducked match moves to outgoing (0.55 -> 0.0 over 1.2s)
            ctrl.setScene(BgmScene.SHELL)
            assertNull(ctrl.activeTrack)
            assertTrue(ctrl.hasOpenStreams)
            repeat(3) { ctrl.update(0.2f) } // 0.6s into outgoing fade: midpoint of 0.55 -> 0.0 must still be alive at 0.275!
            assertFalse(match.closed, "Ducked outgoing fade-out must span full 1.2s, not terminate early at 0.66s")
            assertEquals(0.275f, match.volume, 1e-3f)
            // Now unload all packs while primary == null and outgoing == match -> MUST close outgoing immediately!
            ctrl.applyCatalog(ResourceBgmComposer.EMPTY)
            assertTrue(match.closed, "Unloading packs while primary == null must immediately close fading outgoing stream")
            assertFalse(ctrl.hasOpenStreams)
        }
    }

    @Test
    fun duckingPreservesProgressAcrossMultiTrackRotationsAndResumeConsumesQueuedCompletionsFirst() {
        val multiManifest = ResourceBgmManifest.read(
            """
            {
              "formatVersion": 1,
              "slots": {
                "shell": [],
                "match": [
                  { "id": "test:bgm/m1", "file": "m1.ogg", "gain": 1.0 },
                  { "id": "test:bgm/m2", "file": "m2.ogg", "gain": 1.0 },
                  { "id": "test:bgm/m3", "file": "m3.ogg", "gain": 1.0 },
                  { "id": "test:bgm/m4", "file": "m4.ogg", "gain": 1.0 }
                ],
                "settlementVictory": [],
                "settlementDefeat": []
              }
            }
            """.trimIndent().toByteArray(Charsets.UTF_8),
            "bgm.json",
        )
        val multiCatalog = ResourceBgmComposer.compose(
            listOf(ResourceBgmComposer.Layer("test:multi", multiManifest) { BgmAudioSource.Classpath("bgm-test/$it") }),
        )

        // 1) Natural multi-track rotations at 0.2s, 0.6s, 1.0s (and all three in one settlement) must NOT reset duckRamp elapsed!
        for (switchSteps in listOf(setOf(1), setOf(3), setOf(5), setOf(1, 3, 5))) {
            val opened = ArrayList<FakePlaybackMusic>()
            ClientBgmController(random = identityShuffle,
                musicFactory = PlaybackMusicFactory { FakePlaybackMusic(it).also(opened::add) },
                crossfadeSeconds = 1.2f,
                settlementDuckFactor = 0.55f,
            ).use { ctrl ->
                ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 1.0f))
                ctrl.setScene(BgmScene.MATCH)
                ctrl.applyCatalog(multiCatalog)
                assertEquals("test:bgm/m1", ctrl.activeTrack?.id?.value)

                ctrl.setScene(BgmScene.SETTLEMENT_VICTORY)
                for (step in 1..6) {
                    if (step in switchSteps) {
                        opened.last().simulateStoppedWithoutCallback()
                    }
                    ctrl.update(0.2f)
                    val expectedDuck = (1.0f + (0.55f - 1.0f) * (step * 0.2f / 1.2f)).coerceAtLeast(0.55f)
                    assertEquals(
                        expectedDuck,
                        ctrl.currentDuckFactor,
                        1e-3f,
                        "Ducking curve drifted at t=${step * 0.2f}s for switches=$switchSteps",
                    )
                    assertEquals(expectedDuck, ctrl.currentPrimaryVolume, 1e-3f)
                }
                assertEquals(0.55f, ctrl.currentDuckFactor, 1e-4f, "Must reach 0.55 at 1.2s for switches=$switchSteps")
                assertEquals(1 + switchSteps.size, opened.size)
            }
        }

        // 2) Queued cross-thread completion + onHostPause/onHostResume AND mute/unmute must consume completion ONCE before resuming!
        val introManifest = ResourceBgmManifest.read(
            """
            {
              "formatVersion": 1,
              "slots": {
                "match": [ { "id": "test:bgm/intro", "file": "intro.ogg", "gain": 1.0, "loopStartSec": 8.5 } ]
              }
            }
            """.trimIndent().toByteArray(Charsets.UTF_8),
            "bgm.json",
        )
        val introCatalog = ResourceBgmComposer.compose(
            listOf(ResourceBgmComposer.Layer("test:intro", introManifest) { BgmAudioSource.Classpath("bgm-test/$it") }),
        )
        val introOpened = ArrayList<FakePlaybackMusic>()
        ClientBgmController(
            musicFactory = PlaybackMusicFactory { FakePlaybackMusic(it).also(introOpened::add) },
        ).use { ctrl ->
            ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 1.0f))
            ctrl.setScene(BgmScene.MATCH)
            ctrl.applyCatalog(introCatalog)
            val stream = introOpened.single()

            // 2a) Foreign thread queues completion BEFORE onHostPause -> onHostResume
            stream.seekHistory.clear()
            stream.simulateStoppedWithoutCallback()
            val cb1 = checkNotNull(stream.captureCompletionListener())
            Thread { cb1.invoke() }.apply { start(); join() }
            ctrl.onHostPause()
            ctrl.onHostResume()
            ctrl.update(0.02f)
            assertEquals(listOf(8.5f), stream.seekHistory.toList(), "onHostPause/Resume must not swallow queued loopStartSec jump")
            assertTrue(stream.isPlaying)

            // 2b) Foreign thread queues completion BEFORE mute -> unmute
            stream.seekHistory.clear()
            stream.simulateStoppedWithoutCallback()
            val cb2 = checkNotNull(stream.captureCompletionListener())
            Thread { cb2.invoke() }.apply { start(); join() }
            ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 1.0f, muted = true))
            ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 1.0f, muted = false))
            ctrl.update(0.02f)
            assertEquals(listOf(8.5f), stream.seekHistory.toList(), "Mute/Unmute must not swallow queued loopStartSec jump")

            // 2c) Foreign thread delivers completion callback WHILE host is already paused -> consumed once on resume
            stream.seekHistory.clear()
            val cb3 = checkNotNull(stream.captureCompletionListener())
            ctrl.onHostPause()
            Thread { cb3.invoke() }.apply { start(); join() }
            ctrl.onHostResume()
            ctrl.update(0.02f)
            assertEquals(listOf(8.5f), stream.seekHistory.toList(), "Completion arriving during hostPause must jump once on resume")
        }

        // 2d) Multi-track pool: completion queued before onHostPause -> onHostResume advances immediately to track 2!
        val poolOpened = ArrayList<FakePlaybackMusic>()
        ClientBgmController(random = identityShuffle,
            musicFactory = PlaybackMusicFactory { FakePlaybackMusic(it).also(poolOpened::add) },
        ).use { ctrl ->
            ctrl.applySettings(UserSettings(masterVolume = 1.0f, bgmVolume = 1.0f))
            ctrl.setScene(BgmScene.MATCH)
            ctrl.applyCatalog(multiCatalog)
            val first = poolOpened.single()
            first.simulateStoppedWithoutCallback()
            val cb = checkNotNull(first.captureCompletionListener())
            Thread { cb.invoke() }.apply { start(); join() }
            ctrl.onHostPause()
            ctrl.onHostResume()
            assertEquals("test:bgm/m2", ctrl.activeTrack?.id?.value, "Resume after queued completion must advance to m2")
            assertTrue(poolOpened.last().isPlaying)
        }
    }
}
