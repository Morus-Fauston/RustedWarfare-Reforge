package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random
import kotlin.test.*

class LanguageAndPlaylistTest {
    @TempDir lateinit var dir: Path

    @Test fun translationsPrewarmPersistRespectCliAndFallBackIndependently() {
        val lang = Files.createDirectories(dir.resolve("lang"))
        val json = lang.resolve("pl-PL.json")
        Files.writeString(json, """{"name":"Polski","base":"en","translations":{"settings.language":"Język łódź"}}""")
        Files.writeString(lang.resolve("ja.json"), """{"base":"zh","menu.settings":"設定"}""")
        val store = UserSettingsStore(dir.resolve("settings.json"))
        val previous = UiStrings.currentLanguage
        try {
            assertEquals(listOf("ja", "pl-PL"), store.languagePacks.keys.toList())
            store.chooseLanguage("pl-PL")
            assertEquals("Język łódź", UiStrings.get("settings.language"))
            assertTrue("ęłź".all { it in UiStrings.preloadCharacters() })
            assertEquals("Settings", UiStrings.get("menu.settings"))
            assertNotEquals("bogus", UiStrings.get("bogus"))
            store.update { it.copy(muted = true) }
            val cli = UserSettingsStore(store.file, UserSettingsStore.CliOverrides(language = UiLanguage.ZH))
            assertNull(cli.effective.externalLanguageCode)
            cli.update { it }
            assertEquals("pl-PL", UserSettingsStore(store.file).effective.externalLanguageCode)
            store.chooseLanguage("ja")
            assertEquals("設定", UiStrings.getOrNull("menu.settings"))
            assertEquals(UiLanguage.ZH, UiStrings.currentLanguage)
            store.chooseLanguage("pl-PL")
            Files.delete(json)
            assertEquals(UiLanguage.EN, store.reload().language)
            assertNull(store.effective.externalLanguageCode)
            assertTrue(store.effective.muted)
            assertNotNull(store.lastLoadWarning)
            store.activateLanguage()
            assertEquals("Language", UiStrings.get("settings.language"))
            assertEquals(UiStrings.keysEn(), UiStrings.keysZh())
        } finally { UiStrings.currentLanguage = previous }
    }

    @Test fun unsafeFontAndInvalidPackagesAreRejected() {
        val lang = Files.createDirectories(dir.resolve("lang"))
        val store = UserSettingsStore(dir.resolve("settings.json"))
        Files.write(lang.resolve("oversize.ttf"), ByteArray(17 * 1024 * 1024))
        val inputs = listOf("../bad.ttf", "X:" + "/bad.ttf", "/bad.ttf", "x/y.otf", "oversize.ttf", "x.dll").map {
            """{"font":"$it","menu.settings":"Test"}"""
        } + listOf("{", """{"name":4}""", """{"translations":{"a":false}}""", "[".repeat(100_000))
        inputs.forEachIndexed { i, input -> Files.writeString(lang.resolve("ext$i.json"), input) }
        store.reload()
        assertTrue(store.languagePacks.isEmpty())
    }

    private fun catalog(size: Int, title: String = "\"  Overture  \""): ResourceBgmComposer.Resolved {
        val tracks = (1..size).joinToString(",") {
            """{"id":"test:bgm/m$it","file":"m$it.ogg","title":$title,"artist":"  "}"""
        }
        val manifest = ResourceBgmManifest.read(
            """{"formatVersion":1,"slots":{"match":[$tracks]}}""".toByteArray(), "bgm.json",
        )
        return ResourceBgmComposer.compose(listOf(ResourceBgmComposer.Layer("test:base", manifest) {
            BgmAudioSource.Classpath(it)
        }))
    }

    private class Music(var fail: Boolean = false) : PlaybackMusic {
        override var volume = 0f
        override var isLooping = false
        override var isPlaying = false
        override var positionSeconds = 0f
        var closed = false
        var starts = 0
        override fun play(): Boolean { starts++; isPlaying = !fail; return isPlaying }
        override fun pause() { isPlaying = false }
        override fun stop() { isPlaying = false }
        override fun setOnCompletionListener(listener: (() -> Unit)?) = Unit
        override fun close() { closed = true }
    }

    @Test fun failedDecodersAreClosedOncePerCatalogAndPageScansAreCached() {
        val opened = mutableListOf<Music>()
        var scans = 0
        ClientBgmController(
            PlaybackMusicFactory { Music(true).also(opened::add) }, duration = { scans++; null },
        ).use { ctrl ->
            ctrl.setScene(BgmScene.MATCH)
            val tracks = catalog(2)
            ctrl.applyCatalog(tracks)
            repeat(120) { ctrl.update(1f / 60) }
            assertEquals(2, opened.size)
            assertTrue(opened.all { it.closed && it.starts == 1 })
            assertNull(ctrl.activeTrack)
            assertTrue(scans <= 2)
            ctrl.applyCatalog(tracks)
            assertEquals(2, opened.size)
            ctrl.applyCatalog(catalog(1))
            assertEquals(3, opened.size)
            assertTrue(opened.last().closed)
        }
    }

    @Test fun timingCacheIncludesSizeAndModificationTimeAndCachesUnreadableHeaders() {
        val file = Files.write(dir.resolve("same.ogg"), byteArrayOf(1))
        val manifest = ResourceBgmManifest.read(
            """{"formatVersion":1,"slots":{"match":[{"id":"a:bgm/a","file":"a.ogg"},{"id":"a:bgm/b","file":"b.ogg"}]}}""".toByteArray(),
            "bgm.json",
        )
        val tracks = ResourceBgmComposer.compose(listOf(ResourceBgmComposer.Layer("test:base", manifest) {
            BgmAudioSource.LocalFile(if (it == "a.ogg") file else dir.resolve("./same.ogg"))
        }))
        val opened = mutableListOf<Music>()
        var scans = 0
        ClientBgmController(PlaybackMusicFactory { Music().also(opened::add) }, duration = { scans++; null }).use { ctrl ->
            ctrl.setScene(BgmScene.MATCH)
            ctrl.applyCatalog(tracks)
            fun rotate() {
                opened.last().isPlaying = false
                ctrl.update(0.02f)
            }
            repeat(4) { rotate() }
            assertEquals(1, scans)
            val time = Files.getLastModifiedTime(file)
            Files.write(file, byteArrayOf(1, 2))
            Files.setLastModifiedTime(file, time)
            rotate()
            assertEquals(2, scans)
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(time.toMillis() + 5000))
            rotate()
            assertEquals(3, scans)
            ctrl.onHostPause()
            opened.last().fail = true
            ctrl.onHostResume()
            assertNull(ctrl.activeTrack)
            assertTrue(opened.all { it.closed })
        }
    }

    @Test fun fontHandleCannotMapAnUnrelatedFile() {
        val other = Files.write(dir.resolve("same.ttf"), byteArrayOf(12, 34))
        val valid = byteArrayOf(56, 78)
        val handle = CheckedFontHandle(other.toString(), valid)
        assertContentEquals(valid, handle.read().use { it.readBytes() })
        assertFailsWith<com.badlogic.gdx.utils.GdxRuntimeException> { handle.map() }
        assertFailsWith<com.badlogic.gdx.utils.GdxRuntimeException> { handle.map(java.nio.channels.FileChannel.MapMode.READ_ONLY) }
    }

    @Test fun shortTracksShareTheActualOverlapAndCanRotateTwiceInARow() {
        val opened = mutableListOf<Music>()
        val lengths = listOf(1f, 0.16f, 1f).iterator()
        ClientBgmController(
            PlaybackMusicFactory { Music().also(opened::add) }, duration = { lengths.next() },
        ).use { ctrl ->
            ctrl.applySettings(UserSettings(masterVolume = 1f, bgmVolume = 1f))
            ctrl.setScene(BgmScene.MATCH)
            ctrl.applyCatalog(catalog(2))
            opened.single().positionSeconds = 0.5f
            ctrl.update(0.01f)
            repeat(2) { i ->
                val old = opened[i]
                val next = opened[i + 1]
                next.positionSeconds = 0.04f
                ctrl.update(0.04f)
                assertEquals(0.5f, next.volume, 0.001f)
                assertEquals(0.5f, old.volume, 0.001f)
                next.positionSeconds = 0.08f
                ctrl.update(0.04f)
                assertTrue(old.closed)
                assertEquals(1f, next.volume, 0.001f)
            }
            assertEquals(3, opened.size)
        }
    }

    @Test fun creditsAndVorbisTiming() {
        val track = catalog(1).tracksFor(BgmSlot.MATCH).single()
        assertEquals("Overture", track.title)
        assertNull(track.artist)
        for (value in listOf("3", "\"A\\nB\"", "\"" + "a".repeat(256) + "\"")) {
            assertFailsWith<IllegalArgumentException> { catalog(1, value) }
        }
        val source = BgmAudioSource.Classpath("bgm-test/tiny-sample.ogg")
        assertTrue(assertNotNull(vorbisSeconds(source)) > 0f)
        assertNull(vorbisSeconds(track.source))
    }

    @Test fun overlapPausesBothStreamsAndEveryBagIsAPermutation() {
        for (size in 2..4) {
            val opened = mutableListOf<Music>()
            ClientBgmController(
                PlaybackMusicFactory { Music().also(opened::add) }, crossfadeSeconds = 0.5f,
                random = Random(48), duration = { 5f },
            ).use { ctrl ->
                ctrl.applySettings(UserSettings(masterVolume = 1f, bgmVolume = 1f))
                ctrl.setScene(BgmScene.MATCH)
                ctrl.applyCatalog(catalog(size))
                assertEquals(size, ctrl.credits.size)
                assertEquals("Overture", ctrl.credits.first().title)
                val ids = List(size * 12) {
                    val id = assertNotNull(ctrl.activeTrack).id
                    val old = opened.last()
                    old.positionSeconds = 4.5f
                    ctrl.update(0.1f)
                    val next = opened.last()
                    assertNotSame(old, next)
                    ctrl.update(0.25f)
                    assertEquals(0.5f, old.volume, 0.001f)
                    assertEquals(0.5f, next.volume, 0.001f)
                    ctrl.onHostPause()
                    assertFalse(old.isPlaying || next.isPlaying)
                    ctrl.onHostResume()
                    assertTrue(old.isPlaying && next.isPlaying)
                    ctrl.update(0.25f)
                    assertTrue(old.closed)
                    id
                }
                assertTrue(ids.zipWithNext().none { it.first == it.second })
                assertTrue(ids.chunked(size).all { it.distinct().size == size })
                if (size > 2) assertTrue(ids.chunked(size).distinct().size > 1)
            }
            assertTrue(opened.all { it.closed })
        }
    }
}
