package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.client.assets.DefaultBaseContentPack
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import java.nio.file.Files
import kotlin.test.assertNotNull
import kotlin.test.assertIs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CampaignPlayTest {
    @Test
    fun filterAndSeatLockApplyToLobbyMutationsAndResetOnLeaving() {
        val all = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, null, null)
        val demos = all.filter(MapCategory.CAMPAIGN::accepts)
        assertEquals(6, demos.size)
        assertEquals(demos, all.takeLast(6))
        assertEquals(3, demos.count { it.sampleBadge == "maps.storyBadge" })
        assertEquals(3, demos.count { it.sampleBadge == "maps.demoBadge" })
        val standard = all.dropLast(6)
        assertTrue(standard.isNotEmpty() && standard.zipWithNext().all { (a, b) -> a.maxPlayers <= b.maxPlayers })
        assertEquals(standard.first().id, OutGameMapCatalog.defaultEntry(null, null).id)
        assertTrue(all.filter(MapCategory.STANDARD::accepts).none { it in demos })
        val sandbox = OutGameMapCatalog.entries(MapPickerFilter.FREE_SANDBOX, null, null)
        assertTrue(sandbox.any { it.catalogSceneId != null })
        assertTrue(all.none { it.catalogSceneId != null })
        val locked = demos.first { it.slug == "elevator_extraction" }
        val lobby = SkirmishLobbyState(all.first { it !in demos })
        lobby.addAiSeat()
        lobby.selectMapEntry(locked)
        assertTrue(lobby.seatsLocked)
        val before = lobby.seats
        assertEquals(listOf(0, 1), before.map { it.teamIndex })
        assertEquals(listOf(MatchSeatKind.LOCAL_HUMAN, MatchSeatKind.AI), before.map { it.kind })
        assertFalse(lobby.removeOrKickSeat(1))
        assertNull(lobby.addAiSeat())
        assertNull(lobby.addRemoteHumanSeat())
        assertFalse(lobby.toggleSpectatorMode())
        lobby.assignSeatColor(0, 1)
        lobby.assignSeatTeam(0, 3)
        lobby.assignSeatSpawnPoint(0, 2)
        lobby.assignSeatAiDifficulty(1, SkirmishAiDifficulty.HARD)
        lobby.applyTwoTeamsSplit()
        lobby.applyFreeForAllTeams()
        assertEquals(before, lobby.buildLaunchConfig().seats)
        val swapped = lobby.buildLaunchConfig().copy(seats = before.map { it.copy(spawnPoint = 3 - it.spawnPoint) })
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            com.rustedwarfare.reforge.client.assets.TmxSkirmishScenarioBuilder.buildFromMap(
                assertNotNull(locked.tmxPath), locked.mapDefinition, emptyMap(), launchConfig = swapped,
            )
        }
        lobby.selectMapEntry(all.first { it !in demos })
        assertFalse(lobby.seatsLocked)
        assertTrue(lobby.addAiSeat() != null)
    }

    @Test
    fun copiesOfLegacyPackagesRemainCampaigns(@org.junit.jupiter.api.io.TempDir tmp: Path) {
        val official = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, null, null)
        for (slug in listOf("dual_front_transfer", "corridor_breakthrough")) {
            Files.copy(assertNotNull(official.single { it.slug == slug }.tmxPath), tmp.resolve("copy-$slug.map"))
        }
        try {
            val all = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, null, tmp)
            assertEquals(6, all.count { it.packageId != null })
            assertTrue(MapCategory.STANDARD.accepts(all.first()))
            assertTrue(all.takeLast(6).all { it.sampleBadge != null })
            assertEquals(6, all.count(MapCategory.CAMPAIGN::accepts))
        } finally {
            OutGameMapCatalog.invalidateCache()
        }
    }

    @Test
    fun briefingsWithoutSeatsPreserveCustomRoster(@org.junit.jupiter.api.io.TempDir tmp: Path) {
        val official = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, null, null)
        val old = official.single { it.slug == "dual_front_transfer" }
        val folder = Files.createDirectory(tmp.resolve("story.map"))
        java.util.zip.ZipFile(assertNotNull(old.tmxPath).toFile()).use { zip ->
            for (entry in zip.entries()) {
                if (entry.isDirectory) continue
                val out = folder.resolve(entry.name).normalize()
                require(out.startsWith(folder))
                Files.createDirectories(out.parent)
                zip.getInputStream(entry).use { Files.copy(it, out) }
            }
        }
        val manifest = folder.resolve("map.json")
        val text = Files.readString(manifest).replaceFirst("{", """{"category":"campaign_demo","briefing":"Go",""")
        Files.writeString(manifest, text)
        val result = com.rustedwarfare.reforge.core.content.ContentLoader.loadMapPackage(folder)
        assertTrue(result is com.rustedwarfare.reforge.core.content.ContentResult.Success, result.toString())
        val lobby = SkirmishLobbyState(old)
        assertNotNull(lobby.addAiSeat())
        lobby.assignSeatTeam(2, 4)
        val saved = lobby.seats
        lobby.selectMapEntry(OutGameMapCatalog.entryFromMapPackage(folder, result.value))
        assertEquals(saved, lobby.seats)
    }

    private class Run(val host: OfflineSandboxHost, var stage: String) {
        val ctx = host.context
        var step = 0L
        fun tick(n: Int = 1) = repeat(n) { host.advance(Step(step++, 1.0, "sim-tick")) }
        fun view() = ctx.observePlayer(ctx.world, "p1", stage)
        fun units() = ctx.observe().units.filter { it.alive }
        fun unit(type: String) = units().single { it.typeId == type }
        fun hud() = view().screenTexts.single().text
        fun button(id: String) = view().buttons.singleOrNull { it.id == id }
        fun press(id: String) {
            assertNotNull(button(id), describe())
            val command = ScriptButtonAction("press-$step", "p1", id, ctx.world, step, stage)
            assertIs<ActionResult.Accepted>(ctx.submit(command))
            tick()
        }
        fun describe() = "$step $stage ${view().buttons.map { it.id }} ${view().screenTexts.map { it.text }} " +
            units().map { "${it.ownerPlayerId}/${it.typeId}/${it.health}/${it.position}" } + " ${view().stages}"
        fun await(n: Int, predicate: () -> Boolean) {
            repeat(n) {
                if (predicate()) return
                tick()
            }
            assertTrue(predicate(), describe())
        }
        fun won() = assertEquals(setOf("p1"), view().matchOutcome?.winningPlayerIds, describe())
    }

    private fun runMap(name: String, block: Run.() -> Unit) {
        val entry = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, null, null).single { it.slug == name }
        val path = assertNotNull(entry.tmxPath)
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { Files.isDirectory(it.resolve("SimulationTest")) }
        val pack = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val config = SkirmishLobbyState(entry).buildLaunchConfig().copy(randomSeed = 73L)
        val scenario = SandboxLoader().use { loader ->
            loader.requestSkirmishMap(mapPath = path, root = pack, contentPack = null, skirmishLaunchConfig = config)
            var result: Result<LoadedSandbox>? = null
            val deadline = System.nanoTime() + 30_000_000_000L
            while (result == null && System.nanoTime() < deadline) {
                result = loader.pollPrepared()
                if (result == null) Thread.sleep(5)
            }
            assertNotNull(result).getOrThrow().scenario
        }
        OfflineSandboxHost(scenario, deploymentEnabled = true).use { host ->
            with(Run(host, scenario.defaultWorldId)) {
                tick()
                assertTrue(view().screenTexts.isNotEmpty() && view().objectives.isNotEmpty(), describe())
                block()
            }
        }
    }

    @Test
    fun liftTransfersPartyThenFreezesAndRetiresOldStages() = runMap("elevator_extraction") {
        assertEquals(listOf(stage), view().stages.choices.map { it.worldId })
        assertNull(button("descend"))
        await(600) { button("descend") != null }
        press("descend")
        stage = "underground_vault"
        await(8) { button("ascend") != null }
        assertEquals(listOf(stage), view().stages.choices.map { it.worldId })
        assertEquals(stage, ctx.observeStages(ctx.world, "p1", "surface_drop").fallback)
        assertEquals(2, view().units.count { it.typeId == "c_tank" })
        val credits = view().balance
        tick(240)
        assertEquals(credits, view().balance)
        press("ascend")
        stage = "extraction_pad"
        await(8) { button("extract") != null }
        assertTrue("underground_vault" in view().stages.destroyed)
        assertEquals(2, view().units.count { it.typeId == "c_tank" })
        assertFalse(view().matchOutcome?.isFinished == true)
        press("extract")
        won()
    }

    @Test
    fun repairCapturesRelicThenShieldLocksUntilRageWindow() = runMap("colossus_awakening") {
        val boss = "c_mammothTank"
        assertEquals(600.0, unit("c_experimentalTank").health)
        press("repair")
        await(8) { button("lance") != null }
        assertEquals("p1", unit("c_experimentalTank").ownerPlayerId)
        press("lance")
        await(8) { "锁血" in hud() }
        assertEquals(160f, unit(boss).shield?.maximum)
        assertTrue(assertNotNull(unit(boss).modifiedStats).damageFactor > 2.5)
        val health = assertNotNull(unit(boss).health)
        tick(125)
        press("lance")
        assertTrue(assertNotNull(unit(boss).health) in 1.0..2.0 && health > 2.0, describe())
        tick(125)
        assertTrue("破绽" in hud())
        assertNull(unit(boss).shield)
        press("lance")
        tick(125)
        if (view().matchOutcome?.isFinished != true) press("lance")
        won()
    }

    @Test
    fun doctrinesGrantSupportAndThreeCombatPromotions() {
        for (choice in listOf("attack", "defense", "speed")) runMap("veteran_bastion_defense") {
            assertEquals(3, view().buttons.size)
            val delay = assertNotNull(unit("c_tank").modifiedStats?.reloadTicks)
            press(choice)
            if (choice == "speed") {
                val v = units().single { it.typeId == "c_tank" && it.ownerPlayerId == "p1" }
                assertTrue(assertNotNull(v.modifiedStats?.reloadTicks) < delay)
            }
            assertEquals(2, view().buttons.size)
            press("strike")
            assertTrue(assertNotNull(button("strike")).cooldownUntilStep > step)
            press("supply")
            assertEquals("p1", unit("dropship").ownerPlayerId)
            for (rank in 1..3) await(600) { "$rank 次击杀" in hud() }
            won()
            assertTrue(assertNotNull(units().single { it.typeId == "c_tank" && it.ownerPlayerId == "p1" }.modifiedStats).damageFactor > 4.5)
        }
    }

    @Test
    fun galleryStationsChangeTerrainRosterAndCounters() = runMap("reforge_feature_gallery") {
        val sample = "c_mammothTank"
        assertEquals(4, view().buttons.size, describe())
        assertTrue(view().markers.isNotEmpty() && view().unitTexts.isNotEmpty())
        assertFalse(assertNotNull(view().playableZone).isFullOpen)
        press("build")
        assertTrue(assertNotNull(view().playableZone).isFullOpen)
        assertTrue(view().tileDeltas.isNotEmpty())
        press("target")
        assertEquals("p2", unit("c_tank").ownerPlayerId)
        press("service")
        assertEquals(770.0, unit(sample).health)
        press("toggle")
        assertEquals(10.0, unit(sample).modifiedStats?.armor)
        tick(65)
        assertTrue("阵营 1" in hud() && "修复 0" !in hud(), describe())
        press("toggle")
        assertTrue(unit(sample).modifiedStats?.armor != 10.0)
        press("target")
        assertEquals(1, units().count { it.typeId == "c_tank" })
    }
}
