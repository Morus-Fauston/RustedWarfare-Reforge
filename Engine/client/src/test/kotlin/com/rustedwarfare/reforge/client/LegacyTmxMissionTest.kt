package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.TmxSkirmishScenarioBuilder
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.client.save.*
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.checkpoint.MatchSaveRepository
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapPackageOutputFormat
import com.rustedwarfare.reforge.core.content.MapPackageTranspiler
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LegacyTmxMissionTest {

    private fun writeFakePng(path: Path, width: Int, height: Int) {
        DataOutputStream(Files.newOutputStream(path)).use { out ->
            out.writeLong(0x89504E470D0A1A0AuL.toLong())
            out.writeInt(13)
            out.writeInt(0x49484452)
            out.writeInt(width)
            out.writeInt(height)
            out.writeByte(8)
            out.writeByte(6)
            out.writeByte(0)
            out.writeByte(0)
            out.writeByte(0)
        }
    }

    private fun encodeZlibBase64(gids: IntArray): String {
        val raw = ByteBuffer.allocate(gids.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (g in gids) raw.putInt(g)
        val compressed = ByteArrayOutputStream().use { baos ->
            DeflaterOutputStream(baos).use { it.write(raw.array()) }
            baos.toByteArray()
        }
        return Base64.getEncoder().encodeToString(compressed)
    }

    private fun fixture(body: String, run: (Path) -> Unit) {
        val dir = Files.createTempDirectory("mission")
        try {
            writeFakePng(dir.resolve("sheet.png"), 20, 20)
            val source = dir.resolve("mission.tmx")
            Files.write(source, """
                <map orientation="orthogonal" width="20" height="20" tilewidth="20" tileheight="20">
                  <tileset firstgid="1" name="sheet" tilewidth="20" tileheight="20" tilecount="1" columns="1">
                    <image source="sheet.png" width="20" height="20"/>
                  </tileset>
                  <layer name="Ground" width="20" height="20">
                    <data encoding="base64" compression="zlib">${encodeZlibBase64(IntArray(400) { 1 })}</data>
                  </layer>
                  $body
                </map>
            """.trimIndent().toByteArray())
            run(source)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun missionSeatsAndScriptsTakeEffectThroughBothLoaders() = fixture("""
        <objectgroup name="unitObjects">
          <object x="112" y="106" rotation="135"><properties>
            <property name="unit" value="tank"/><property name="team" value="0"/>
          </properties></object>
        </objectgroup>
        <objectgroup name="Triggers">
          <object name="map_info"><properties><property name="winCondition" value="none"/></properties></object>
          <object type="team_info"><properties>
            <property name="team" value="0"/><property name="credits" value="827"/><property name="allyGroup" value="4"/>
          </properties></object>
          <object type="team_info"><properties>
            <property name="team" value="3"/><property name="disableAi" value="true"/><property name="allyGroup" value="4"/>
          </properties></object>
          <object name="go" type="basic" x="30" y="40"/>
        </objectgroup>
    """) { path ->
        val file = path.resolveSibling("mission.map")
        MapPackageTranspiler.transpile(path, file, MapPackageOutputFormat.ZIP)
        val defs = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units
        fun scene(p: Path) = TmxSkirmishScenarioBuilder.build(p, defs, null, "mission").scenario
        val s = scene(path)
        val disk = scene(file)
        assertEquals(827L, s.economyContract!!.initialBalances["p1"])
        assertEquals("team-4", s.players.first { it.playerId == "p4" }.teamId)
        assertEquals(45.0, s.units.single().heading)
        assertEquals(112.0, s.units.single().position.x)
        assertEquals("c_tank", s.units.single().typeId)
        assertEquals(MatchWinMode.SANDBOX, s.matchRulesContract!!.winMode)
        assertTrue("rule disableAi p4 on" in s.scriptSources.getValue("scripts/main.rwcmd"))
        assertEquals(disk.compiledScript!!.contentHash, s.compiledScript!!.contentHash)
        assertEquals(s.players, disk.players)
        assertEquals(s.units, disk.units)
    }

    @Test
    fun defaultWaveDiagnosticReachesSelectionUi() = fixture("""
        <objectgroup name="Triggers">
          <object name="map_info"><properties><property name="type" value="survival"/></properties></object>
          <object type="unitAdd"><properties>
            <property name="team" value="0"/><property name="spawnUnits" value="NONE"/>
          </properties></object>
        </objectgroup>
    """) { path ->
        val selection = com.rustedwarfare.reforge.client.outgame.SkirmishMapSelectionState()
        assertTrue(!selection.selectPath(path.toString(), null))
        val message = requireNotNull(selection.error)
        assertTrue(message.startsWith("survivalWaves") && path.toString() !in message, message)
    }

    @Test
    fun mapSystemOwnersSurviveDirectAndConfiguredStartsWithoutPlayerSeats() = fixture("""
        <objectgroup name="unitObjects">
          <object x="90" y="90"><properties>
            <property name="unit" value="tank"/><property name="team" value="0"/>
          </properties></object>
          <object x="270" y="290"><properties>
            <property name="unit" value="tank"/><property name="team" value="-2"/>
          </properties></object>
          <object x="310" y="210"><properties>
            <property name="unit" value="tank"/><property name="team" value="-3"/>
          </properties></object>
        </objectgroup>
        <objectgroup name="Triggers">
          <object name="map_info"><properties><property name="winCondition" value="none"/></properties></object>
        </objectgroup>
    """) { path ->
        val pack = builtInSavePack()
        val file = path.resolveSibling("seats.map")
        MapPackageTranspiler.transpile(path,file,MapPackageOutputFormat.ZIP)
        for (source in listOf(path,file)) {
            val map = (ContentLoader.loadMap(source) as ContentResult.Success).value
            val entry = OutGameMapCatalog.entryFromCustomTmx(path,"mission",map)
            for (config in listOf(null,SkirmishLobbyState(entry,false).buildLaunchConfig())) {
                val s = TmxSkirmishScenarioBuilder.build(source,pack.content.units,null,"mission",config).scenario
                assertEquals(setOf("p1","neutral_hostile","neutral_passive"),s.units.map { it.ownerPlayerId }.toSet())
                assertTrue(s.players.none { it.playerId.startsWith("neutral_") })
                com.rustedwarfare.reforge.core.sim.OfflineSandboxHost(s,false).use { host ->
                    host.advance(com.rustedwarfare.reforge.core.sim.Step(0,1.0,"sim-tick"))
                }
            }
        }
        Files.writeString(path,Files.readString(path).replace("-2","-9"))
        assertTrue(ContentLoader.loadMap(path) is ContentResult.Failure)
    }

    @Test
    fun configuredMissionSaveEnvelopeResumesWithScript() = fixture("""
        <objectgroup name="unitObjects">
          <object x="90" y="90" rotation="90"><properties>
            <property name="unit" value="tank"/><property name="team" value="0"/>
          </properties></object>
          <object x="310" y="310" rotation="90"><properties>
            <property name="unit" value="tank"/><property name="team" value="1"/>
          </properties></object>
        </objectgroup>
        <objectgroup name="Triggers">
          <object name="map_info"><properties><property name="winCondition" value="requiredObjectives"/></properties></object>
          <object type="team_info"><properties>
            <property name="team" value="1"/><property name="disabledAI" value=""/>
          </properties></object>
          <object name="reinforce" type="unitAdd" x="100" y="130"><properties>
            <property name="team" value="0"/><property name="delay" value="500"/><property name="spawnUnits" value="tank"/>
          </properties></object>
          <object name="later" type="objective"><properties><property name="delay" value="10s"/></properties></object>
        </objectgroup>
    """) { path ->
        val pack = builtInSavePack()
        val map = (ContentLoader.loadMap(path) as ContentResult.Success).value
        val entry = OutGameMapCatalog.entryFromCustomTmx(path, "mission", map)
        val config = SkirmishLobbyState(entry, false).buildLaunchConfig()
        val built = TmxSkirmishScenarioBuilder.build(path, pack.content.units, null, "mission", config)
        assertTrue(built.startupNotices.isEmpty())
        val options = config.applyToSandboxOptions(SandboxOptions(), false).copy(localPlayerId = built.localPlayerId)
        val files = MatchSaveRepository(path.resolveSibling("saves"))
        val saves = MatchSaves(files, pack, listOf(entry))
        SandboxSession(built.scenario, options = options).use { live ->
            assertEquals(MatchWinMode.SANDBOX, live.scenario.matchRulesContract!!.winMode)
            repeat(20) { live.tick() }
            saves.write("slot-1", live, MapCamera(Position(140.0, 140.0), 1.0), config)
            val saved = saves.read("slot-1")
            val load = requireNotNull(saved.value) { saved.status.toString() }
            SandboxSession(load.match.scenario, options = live.options, generation = 2,
                restored = load.match, restoredView = load.view).use { copy ->
                repeat(24) {
                    live.tick()
                    copy.tick()
                    assertEquals(live.observation.units.map { it.unitId to it.position }, copy.observation.units.map { it.unitId to it.position })
                }
                assertEquals(2, live.observation.units.count { it.ownerPlayerId == "p1" })
            }
        }
    }
}
