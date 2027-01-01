package com.rustedwarfare.reforge.client.replay
import com.rustedwarfare.reforge.client.BootstrapScreen.ExternalDocument

import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.UserSettings
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class NativeModImportTest {
    @TempDir lateinit var temp: Path
    private fun archive(files: Map<String, ByteArray>): ByteArray {
        val data = ByteArrayOutputStream()
        ZipOutputStream(data).use { zip ->
            files.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return data.toByteArray()
    }

    private fun receive(name: String, bytes: ByteArray, image: ByteArray? = null) =
        ManagedFileImport(temp, null, ::readManagedResources).receive(
            ExternalDocument(name, { bytes.inputStream() }, image?.let { { it.inputStream() } }),
        )

    @Test fun nativeModImportPreservesDeclaredMapsMusicAndUnitGraphics() {
        val jpg = ByteArrayOutputStream().also {
            val image = java.awt.image.BufferedImage(20, 15, java.awt.image.BufferedImage.TYPE_INT_RGB)
            check(javax.imageio.ImageIO.write(image, "jpg", it))
        }.toByteArray()
        val unit = "[core]\nname: fleetLeader\nmass: 240\nradius: 6\nmaxHp: 500\nisPickableStartingUnit: true\n[graphics]\nimage: leader.jpg"
        val manifest = "[mod]\ntitle: Fleet\n[maps]\nsourceFolder: islands\n[music]\nsourceFolder: tunes\n" +
            "whenUsingUnitsFromThisMod_playExclusively: true"
        val map = requireNotNull(javaClass.getResourceAsStream("/maps/skirmish/river_crossing.tmx")).use { it.readBytes() }
        val files = mapOf("leader.ini" to unit.toByteArray(), "leader.jpg/" to jpg, "mod-info.txt" to manifest.toByteArray(),
            "islands/bay.tmx" to map, "tunes/shore.ogg" to requireNotNull(javaClass.getResourceAsStream("/bgm-test/tiny-sample.ogg")).use { it.readBytes() })
        val pack = receive("fleet.rwmod", archive(files))
        val report = com.rustedwarfare.reforge.core.content.ContentLoader.diagnoseContentPacks(listOf(pack.file.parent))
        val content = assertNotNull(report.content, report.issues.toString())
        assertEquals(pack.id, content.packages.single().id)
        val info = assertNotNull(content.packages.single().modInfo)
        assertTrue(info.exclusiveMusic)
        assertTrue(content.units.getValue("fleetLeader").isPickableStartingUnit)
        assertEquals("bay.tmx", info.maps.single().fileName.toString())
        assertEquals("shore.ogg", info.tracks.single().fileName.toString())
        val baseline = ResourceBgmComposer.Resolved(listOf("base"), mapOf(BgmSlot.MATCH to listOf(
            ResolvedBgmTrack(ResourceId.parse("base:track"), BgmAudioSource.Classpath("test.ogg"), providerPackId = "base"))))
        val mix = ResourceBgmComposer.withContent(baseline, content)
        assertEquals(pack.id, mix.tracksFor(BgmSlot.MATCH).single().providerPackId)
        assertSame(baseline, ResourceBgmComposer.withContent(baseline, null))
        try {
            OutGameMapCatalog.mountContent(content)
            val entry = OutGameMapCatalog.entries().single { it.tmxPath == info.maps.single() }
            val lobby = SkirmishLobbyState(entry)
            lobby.moreRules = lobby.moreRules.copy(startingUnitId = "fleetLeader")
            val config = lobby.buildLaunchConfig()
            val built = TmxSkirmishScenarioBuilder.buildFromMap(info.maps.single(), entry.mapDefinition,
                content.units, launchConfig = config)
            assertEquals(config.seats.size, built.scenario.units.count { it.typeId == "fleetLeader" })
            lobby.moreRules = lobby.moreRules.copy(startingUnitId = "absent")
            assertFails { TmxSkirmishScenarioBuilder.buildFromMap(info.maps.single(), entry.mapDefinition,
                content.units, launchConfig = lobby.buildLaunchConfig()) }
        } finally {
            OutGameMapCatalog.mountContent(null)
        }
        assertTrue(OutGameMapCatalog.entries().none { it.tmxPath == info.maps.single() })
        val merged = receive("mix.rwmod", archive(files + ("mod-info.txt" to manifest.replace("true", "false").toByteArray())))
        val appended = com.rustedwarfare.reforge.core.content.ContentLoader.diagnoseContentPacks(listOf(merged.file.parent))
        assertEquals(2, ResourceBgmComposer.withContent(baseline, assertNotNull(appended.content)).tracksFor(BgmSlot.MATCH).size)
        ClientBgmController(musicFactory = PlaybackMusicFactory { source ->
            assertEquals(BgmAudioSource.LocalFile(info.tracks.single()), source)
            object : PlaybackMusic {
                override var volume = 0f
                override var positionSeconds = 0f
                override var isLooping = false
                override var isPlaying = false
                override fun play(): Boolean { isPlaying = true; return true }
                override fun pause() { isPlaying = false }
                override fun stop() { isPlaying = false }
                override fun close() { isPlaying = false }
                override fun setOnCompletionListener(listener: (() -> Unit)?) = Unit
            }
        }).use { controller ->
            controller.applySettings(UserSettings().copy(bgmVolume = 0.8f))
            controller.applyCatalog(mix)
            controller.setScene(BgmScene.MATCH)
            controller.update(1f)
            assertEquals(BgmSlot.MATCH, controller.activeSlot)
            assertEquals(pack.id, controller.activeTrack?.providerPackId)
            controller.applyCatalog(ResourceBgmComposer.EMPTY)
            controller.update(3f)
            assertFalse(controller.hasOpenStreams)
        }
        val sampled = unit.replace("mass:", "displayText: Base\ndisplayText_en: Harbor\ndisplayText_zh: 港湾\ndisplayDescription: Fallback\ndeath_sound: ROOT:tunes/shore.ogg:0.4\nmass:")
        val optional = receive("optional.rwmod", archive(files + mapOf("other.jpeg" to byteArrayOf(1, 2),
            "leader.ini" to sampled.toByteArray())))
        val admitted = com.rustedwarfare.reforge.core.content.ContentLoader.diagnoseContentPacks(listOf(optional.file.parent))
        val clip = assertNotNull(admitted.content, admitted.issues.toString()).units.getValue("fleetLeader")
            .deathSound!!.nativeChoices.single()
        assertEquals("shore.ogg", clip.file?.identity?.path?.fileName.toString())
        assertEquals(.4f, clip.volume)
        val actions = com.rustedwarfare.reforge.client.session.ActionCatalogue(assertNotNull(admitted.content).units)
        assertEquals("Harbor", actions.localizedTitle("fleetLeader", UiLanguage.EN))
        assertEquals("港湾", actions.localizedTitle("fleetLeader", UiLanguage.ZH))
        assertEquals("Fallback", actions.localizedDescription("fleetLeader", UiLanguage.ZH))
        for ((name, bad) in listOf("leader.jpg/" to byteArrayOf(1, 2), "extra.ini" to byteArrayOf(-1), "islands/bay.tmx" to byteArrayOf(-1))) {
            assertFails { receive("bad.rwmod", archive(files + (name to bad))) }
        }
        assertTrue(Files.newDirectoryStream(temp, ".incoming-*").use { !it.iterator().hasNext() })
    }

}
