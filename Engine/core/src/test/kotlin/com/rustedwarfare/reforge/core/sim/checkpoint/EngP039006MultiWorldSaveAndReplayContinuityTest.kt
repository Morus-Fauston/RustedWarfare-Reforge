package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import com.rustedwarfare.reforge.core.ai.BasicSkirmishAiController
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.EmbeddedTerrain
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Authoritative `ENG-P039-006` (`RWRESAVE FORMAT = 3` & `.rwrereplay FORMAT = 2`) contract tests:
 * 1. Public self-owned `.map` fixtures (`dual_world_strip_tp.map`, `n_corridor_two_stage_zones.map`)
 *    load identically in ZIP and unpacked directory dual-mode.
 * 2. Combined multi-world + `3`-tile spatial hysteresis deadzone + `/zone unlock` + AI mid-match
 *    `RWRESAVE FORMAT = 3` restore achieves 100% tick-for-tick bit-exact continuity, with
 *    missing-field fault injection proving first-step detection on tampered `PlayableZoneMask` or
 *    cleared `transferHysteresisLocks`.
 * 3. `.rwrereplay FORMAT = 2` strips all private `assets` PNGs & `preview.png` from embedded `.map`
 *    payloads (rejecting legacy `FORMAT = 1`), and replays 100% bit-exact from both step 0 and
 *    mid-match `RWRESAVE v3` anchor with zero external map files on disk.
 */
class EngP039006MultiWorldSaveAndReplayContinuityTest {
    @TempDir
    lateinit var tempDir: Path

    private val coreDefinitions by lazy {
        val loaded = ContentLoader.loadBuiltInCoreContentSet()
        check(loaded is ContentResult.Success) { "Built-in reforge:core failed: $loaded" }
        loaded.value.units
    }

    private fun repoRoot(): Path = sequenceOf(Paths.get(""), Paths.get(".."), Paths.get("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first { Files.isDirectory(it.resolve("SimulationTest/public/inputs/p039-multiworld-and-zones")) }

    private fun unpackZip(zipPath: Path, targetDir: Path) {
        Files.createDirectories(targetDir)
        ZipInputStream(Files.newInputStream(zipPath)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val dest = targetDir.resolve(entry.name).normalize()
                require(dest.startsWith(targetDir))
                Files.createDirectories(dest.parent)
                Files.write(dest, zis.readAllBytes())
            }
        }
    }

    private fun createSyntheticPng(width: Int, height: Int): ByteArray {
        val img = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until height) for (x in 0 until width) {
            img.setRGB(x, y, (0xFF shl 24) or ((60 + (x % 40)) shl 16) or ((110 + (y % 40)) shl 8) or 55)
        }
        val out = java.io.ByteArrayOutputStream()
        javax.imageio.ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    private fun buildCombinedMultiWorldMapPackage(withPrivatePngs: Boolean): Path {
        val pkgDir = tempDir.resolve(if (withPrivatePngs) "combined_with_pngs.map" else "combined.map")
        Files.createDirectories(pkgDir.resolve("worlds/alpha"))
        Files.createDirectories(pkgDir.resolve("worlds/beta"))
        if (withPrivatePngs) {
            Files.createDirectories(pkgDir.resolve("assets"))
            Files.write(pkgDir.resolve("assets/custom_ground.png"), createSyntheticPng(20, 20))
            Files.write(pkgDir.resolve("preview.png"), createSyntheticPng(64, 64))
        }
        val w = 36
        val h = 24
        val gids = IntArray(w * h) { 1 }
        val sem = ShortArray(w * h) { TilesBinCodec.SEM_WATER_BLOCKED.toShort() }
        val tilesBin = TilesBinCodec.encode(w, h, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, gids)), sem)
        Files.write(pkgDir.resolve("worlds/alpha/tiles.bin"), tilesBin)
        Files.write(pkgDir.resolve("worlds/beta/tiles.bin"), tilesBin)

        val alphaObjs = """
            {"objects":[
              {"uid":1,"name":"zone_west","kind":"region","shape":{"type":"rect","x":0.0,"y":0.0,"width":360.0,"height":480.0}},
              {"uid":2,"name":"zone_east","kind":"region","shape":{"type":"rect","x":360.0,"y":0.0,"width":360.0,"height":480.0}},
              {"uid":3,"name":"strip_east","kind":"region","shape":{"type":"rect","x":640.0,"y":80.0,"width":80.0,"height":320.0}},
              {"uid":4,"name":"sp_p1_hq","kind":"spawn","shape":{"type":"point","x":120.0,"y":240.0},"props":{"unit":"commandCenter","team":"0"}},
              {"uid":5,"name":"sp_p2_hq","kind":"spawn","shape":{"type":"point","x":540.0,"y":240.0},"props":{"unit":"commandCenter","team":"1"}}
            ]}
        """.trimIndent()
        val betaObjs = """
            {"objects":[
              {"uid":1,"name":"strip_west","kind":"region","shape":{"type":"rect","x":0.0,"y":80.0,"width":80.0,"height":320.0}}
            ]}
        """.trimIndent()
        Files.writeString(pkgDir.resolve("worlds/alpha/objects.json"), alphaObjs)
        Files.writeString(pkgDir.resolve("worlds/beta/objects.json"), betaObjs)

        val imageRef = if (withPrivatePngs) "assets/custom_ground.png" else "reforge:base/grass.png"
        val previewField = if (withPrivatePngs) ""","preview":"preview.png"""" else ""
        val manifest = """
            {
              "formatVersion": 1,
              "id": "reforge:p039_006_combined",
              "title": "P039-006 Combined MultiWorld",
              "dependencies": ["reforge:core"],
              "defaultWorld": "alpha"$previewField,
              "tilesets": [{"firstGid":1,"name":"custom_ground","image":"$imageRef","tileWidth":20,"tileHeight":20,"margin":0,"spacing":0,"columns":1,"tileCount":1}],
              "worlds": [
                {"id":"alpha","width":$w,"height":$h,"tileSize":20,"tilesFile":"worlds/alpha/tiles.bin","objectsFile":"worlds/alpha/objects.json","initialZones":["zone_west"],"wakeOnEnter":false},
                {"id":"beta","width":$w,"height":$h,"tileSize":20,"tilesFile":"worlds/beta/tiles.bin","objectsFile":"worlds/beta/objects.json","wakeOnEnter":true}
              ]
            }
        """.trimIndent()
        Files.writeString(pkgDir.resolve("map.json"), manifest)
        return pkgDir
    }

    private fun buildCombinedScenario(pkg: LoadedMapPackage): Scenario {
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "a"),
            Player("p2", PlayerControl.AI, teamId = "b"),
        )
        val spawns = listOf(
            UnitSpawn("p1_hq", "p1", "commandCenter", Position(120.0, 240.0), heading = 0.0, worldId = "alpha"),
            UnitSpawn("p1_tank_1", "p1", "c_tank", Position(300.0, 200.0), heading = 0.0, worldId = "alpha"),
            UnitSpawn("p1_tank_2", "p1", "c_tank", Position(300.0, 260.0), heading = 0.0, worldId = "alpha"),
            UnitSpawn("p2_dormant_hq", "p2", "commandCenter", Position(520.0, 240.0), heading = 180.0, worldId = "alpha"),
            UnitSpawn("p2_dormant_tank", "p2", "c_tank", Position(460.0, 240.0), heading = 180.0, worldId = "alpha"),
        )
        val ids = spawns.sortedBy { it.unitId }.mapIndexed { i, u -> u.unitId to (i + 1L) }.toMap()
        return Scenario(
            scenarioId = "p039-006-combined",
            map = pkg.defaultSubWorld.map,
            unitDefinitions = coreDefinitions,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
            combatContract = CombatContract(worldSeed = 42, initialFrameCounter = 0, unitObjectIds = ids, nextObjectId = ids.size + 1L),
            economyContract = EconomyContract(mapOf("p1" to 4000L, "p2" to 4000L)),
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX),
            subWorlds = pkg.worlds.map { ScenarioSubWorld(it.id, it.map, it.wakeOnEnter, it.id) },
            defaultWorldId = pkg.defaultWorldId,
        )
    }

    private fun snapshotDigest(ctx: SimulationContext): String {
        val obs = ctx.observe()
        val st = ctx.currentStepState
        val md = MessageDigest.getInstance("SHA-256")
        val sb = StringBuilder()
        sb.append("step=").append(obs.stepIndex)
            .append("|tp=").append(st.totalCompletedTransfers)
            .append("|skips=").append(st.totalHysteresisSkips)
            .append("|locks=").append(st.transferHysteresisLocks.keys.sorted().joinToString(","))
            .append("|bal=").append(obs.economy?.balances?.toSortedMap())
            .append("|awake=").append(
                checkNotNull(ctx.rootScenario).effectiveSubWorlds().joinToString(",") { sw ->
                    "${sw.worldId}=${ctx.isSubWorldAwake(sw.worldId)}"
                },
            )
        for (sw in checkNotNull(ctx.rootScenario).subWorlds) {
            val mask = ctx.observePlayer(ctx.world, "p1", sw.worldId).playableZone
            sb.append("|pz:").append(sw.worldId).append('=').append(mask?.revision).append(':').append(mask?.isFullOpen)
        }
        for (u in obs.units.sortedBy { it.unitId }) {
            sb.append("|u:").append(u.unitId)
                .append('@').append(u.worldId)
                .append(':').append(u.position.x.toRawBits())
                .append(',').append(u.position.y.toRawBits())
                .append(',').append(u.heading.toRawBits())
                .append(',').append(u.health?.toRawBits())
                .append(',').append(u.alive)
        }
        return md.digest(sb.toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun publicSelfOwnedMapFixturesLoadIdenticallyInZipAndDirectoryModes() {
        val fixturesDir = repoRoot().resolve("SimulationTest/public/inputs/p039-multiworld-and-zones")
        for (fileName in listOf("dual_world_strip_tp.map", "n_corridor_two_stage_zones.map")) {
            val zipPath = fixturesDir.resolve(fileName)
            assertTrue(Files.isRegularFile(zipPath), "Missing public fixture: $zipPath")
            val zipRes = ContentLoader.loadMapPackage(zipPath)
            assertTrue(zipRes is ContentResult.Success, "ZIP fixture load failed ($fileName): $zipRes")
            val dirPath = tempDir.resolve(fileName)
            unpackZip(zipPath, dirPath)
            val dirRes = ContentLoader.loadMapPackage(dirPath)
            assertTrue(dirRes is ContentResult.Success, "Directory fixture load failed ($fileName): $dirRes")
            assertEquals(zipRes.value, dirRes.value, "ZIP and directory dual-mode load must be field-for-field equal ($fileName)")
            assertTrue(zipRes.value.privateAssets.isEmpty(), "Pure self-owned fixture must have 0 third-party private assets")
        }
    }

    @Test
    fun rwresaveV3MultiWorldHysteresisAndZoneUnlockBitExactContinuityWithFaultInjection() {
        val pkgDir = buildCombinedMultiWorldMapPackage(withPrivatePngs = false)
        val pkg = (ContentLoader.loadMapPackage(pkgDir) as ContentResult.Success).value
        val scenario = buildCombinedScenario(pkg)

        val baselineHost = OfflineSandboxHost(scenario, deploymentEnabled = true)
        val baseline = baselineHost.context
        val world = baseline.world
        try {
            baseline.registerAiController(world, "p2", BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            baseline.registerBidirectionalStripTransfer(
                world = world,
                linkIdPrefix = "ab_strip",
                worldA = "alpha",
                objectA = "strip_east",
                worldB = "beta",
                objectB = "strip_west",
                deadzoneTiles = 3.0,
            )

            // 1. Unlock zone_east at step 1 and teleport p1_tank_1 into beta@strip_west at step 2
            //    (waking beta & placing p1_tank_1 inside the 3-tile hysteresis deadzone on beta!).
            assertEquals(
                SandboxCommandStatus.QUEUED,
                baselineHost.submit(SandboxCommandRequest(1L, world, 1L, "/zone unlock @alpha:zone_east")).status,
            )
            baselineHost.advance(Step(1L, 1.0, "sim-tick"))
            assertEquals(
                SandboxCommandStatus.QUEUED,
                baselineHost.submit(SandboxCommandRequest(2L, world, 1L, "/tp p1_tank_1 @beta:strip_west deadzone=3")).status,
            )
            baselineHost.advance(Step(2L, 1.0, "sim-tick"))

            // Confirm beta woke up, p1_tank_1 is in beta with an active 3-tile hysteresis lock, and zone_east is unlocked!
            assertTrue(baseline.isSubWorldAwake("beta"), "beta must wake upon transfer")
            assertTrue(baseline.currentStepState.transferHysteresisLocks.containsKey("p1_tank_1"), "Active 3-tile hysteresis lock must exist")
            assertTrue(assertNotNull(baseline.observePlayer(world, "p1", "alpha").playableZone).isFullOpen)

            // Advance 10 ticks while p1_tank_1 sits inside beta@strip_west (confirming hysteresis skips accumulate).
            for (s in 3L..12L) baselineHost.advance(Step(s, 1.0, "sim-tick"))
            assertTrue(baseline.currentStepState.totalHysteresisSkips > 0L, "Hysteresis deadzone must skip re-entry ping-pong")

            // 2. Save RWRESAVE FORMAT = 3 mid-match right while hysteresis lock & unlocked zone are active!
            val repo = MatchSaveRepository(tempDir.resolve("saves"))
            val hdr = SaveSlotHeader(
                "slot-1", SaveMatchMode.FREE_SANDBOX, "combined", "Combined",
                12L, 12.0 / 60.0, "2P", 1800000000000L, "v0.11.5", "a".repeat(64), listOf("reforge:core"),
            )
            val rules = SaveRequirements(hdr.engineVersion, hdr.contentDigestSha256) { it == hdr.mapId }
            repo.save(hdr) { writeWorld(baseline, host = baselineHost) }

            // 3. Restore via readWorld(pkg, defs) and verify 100% tick-for-tick bit-exact continuity for 80 ticks!
            val restoredMatch = assertNotNull(repo.load("slot-1", rules) { readWorld(pkg, coreDefinitions) }.value)
            val resumedHost = assertNotNull(restoredMatch.host)
            val resumed = restoredMatch.context
            try {
                assertEquals(snapshotDigest(baseline), snapshotDigest(resumed), "Immediate post-restore state must match bit-for-bit")
                // Issue identical move order on both so p1_tank_1 exits the 3-tile deadzone and fights/moves.
                assertTrue(baseline.submit(MoveAction("m-exit", "p1", "p1_tank_1", Position(260.0, 240.0), baseline.world, worldId = "beta")) is ActionResult.Accepted)
                assertTrue(resumed.submit(MoveAction("m-exit", "p1", "p1_tank_1", Position(260.0, 240.0), resumed.world, worldId = "beta")) is ActionResult.Accepted)

                for (s in 13L..92L) {
                    baselineHost.advance(Step(s, 1.0, "sim-tick"))
                    resumedHost.advance(Step(s, 1.0, "sim-tick"))
                    assertEquals(
                        snapshotDigest(baseline),
                        snapshotDigest(resumed),
                        "RWRESAVE v3 restored simulation diverged from baseline at step $s",
                    )
                }
            } finally {
                resumedHost.close()
            }

            // 4. Fault Injection A: clear transferHysteresisLocks on a freshly restored instance -> must diverge at step 13!
            val faultLockMatch = assertNotNull(repo.load("slot-1", rules) { readWorld(pkg, coreDefinitions) }.value)
            val faultLockHost = assertNotNull(faultLockMatch.host)
            try {
                val freshRefMatch = assertNotNull(repo.load("slot-1", rules) { readWorld(pkg, coreDefinitions) }.value)
                val freshRefHost = assertNotNull(freshRefMatch.host)
                try {
                    faultLockMatch.context.currentStepState.transferHysteresisLocks.clear()
                    freshRefHost.advance(Step(13L, 1.0, "sim-tick"))
                    faultLockHost.advance(Step(13L, 1.0, "sim-tick"))
                    assertNotEquals(
                        snapshotDigest(freshRefMatch.context),
                        snapshotDigest(faultLockMatch.context),
                        "Fault injection clearing transferHysteresisLocks must be detected on the exact first step (step 13)",
                    )
                } finally {
                    freshRefHost.close()
                }
            } finally {
                faultLockHost.close()
            }

            // 5. Fault Injection B: tamper restored PlayableZoneMask back to locked zone_west -> must diverge immediately!
            val faultMaskMatch = assertNotNull(repo.load("slot-1", rules) { readWorld(pkg, coreDefinitions) }.value)
            val faultMaskHost = assertNotNull(faultMaskMatch.host)
            try {
                val freshRefMatch = assertNotNull(repo.load("slot-1", rules) { readWorld(pkg, coreDefinitions) }.value)
                val freshRefHost = assertNotNull(freshRefMatch.host)
                try {
                    val alphaSlot = checkNotNull(faultMaskMatch.context.currentStepState.subWorlds?.get("alpha"))
                    alphaSlot.state.playableZoneMask = pkg.defaultSubWorld.map.playableZoneMask
                    if (faultMaskMatch.context.currentStepState.activeSubWorldId == "alpha") {
                        faultMaskMatch.context.currentStepState.playableZoneMask = pkg.defaultSubWorld.map.playableZoneMask
                    }
                    faultMaskMatch.context.subWorldCoordinator.syncViewsWithCurrentState()
                    assertNotEquals(
                        snapshotDigest(freshRefMatch.context),
                        snapshotDigest(faultMaskMatch.context),
                        "Fault injection tampering PlayableZoneMask must be detected immediately",
                    )
                } finally {
                    freshRefHost.close()
                }
            } finally {
                faultMaskHost.close()
            }
        } finally {
            baselineHost.close()
        }
    }

    @Test
    fun replayV2StrippedPngInlineMapPackageZeroPngAndBitExactFromStep0AndMidAnchor() {
        val pkgDir = buildCombinedMultiWorldMapPackage(withPrivatePngs = true)
        val pkg = (ContentLoader.loadMapPackage(pkgDir) as ContentResult.Success).value
        assertTrue(pkg.privateAssets.isNotEmpty(), "Source package must contain private assets/custom_ground.png")
        assertNotNull(pkg.previewImage, "Source package must contain preview.png")

        val scenario = buildCombinedScenario(pkg)
        val host = OfflineSandboxHost(scenario, deploymentEnabled = true)
        val ctx = host.context
        val world = ctx.world
        val identity = ReplayIdentity("v0.11.5", "b".repeat(64), "map:combined_with_pngs.map")
        val expectedByStep = LinkedHashMap<Long, String>()
        try {
            ctx.registerAiController(world, "p2", BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            val recorder = ReplayRecorder(host, identity, interval = 10, seed = 42L, mode = SaveMatchMode.FREE_SANDBOX)
            host.submit(SandboxCommandRequest(1L, world, 1L, "/zone unlock @alpha:zone_east"))
            host.advance(Step(0L, 1.0, "sim-tick"))
            recorder.committed()
            expectedByStep[0L] = snapshotDigest(ctx)

            host.submit(SandboxCommandRequest(2L, world, 1L, "/tp p1_tank_1 @beta:strip_west deadzone=3"))
            for (step in 1L..25L) {
                if (step == 14L) {
                    assertTrue(ctx.submit(MoveAction("m1", "p1", "p1_tank_1", Position(280.0, 240.0), world, worldId = "beta")) is ActionResult.Accepted)
                }
                host.advance(Step(step, 1.0, "sim-tick"))
                recorder.committed()
                expectedByStep[step] = snapshotDigest(ctx)
            }

            val rawTape = recorder.snapshot()
            val portableTape = rawTape.withEmbeddedMapPackage(pkg)
            val wireBytes = portableTape.encode()

            // Verify .rwrereplay FORMAT = 2 wire header & rejection of legacy FORMAT = 1!
            assertEquals("RWREREPL", String(wireBytes, 0, 8, Charsets.US_ASCII))
            assertEquals(2, ByteBuffer.wrap(wireBytes).getInt(8))
            val legacyV1 = wireBytes.copyOf().also { ByteBuffer.wrap(it).putInt(8, 1) }
            val end = legacyV1.size - 36
            val crc = CRC32().apply { update(legacyV1, 0, end) }.value.toInt()
            ByteBuffer.wrap(legacyV1).putInt(end, crc)
            MessageDigest.getInstance("SHA-256").digest(legacyV1.copyOf(end)).copyInto(legacyV1, end + 4)
            assertFailsWith<IllegalArgumentException>("Legacy FORMAT = 1 replay must be rejected") {
                ReplayTape.decode(legacyV1)
            }

            // Inspect raw embedded stripped .map ZIP: strictly ZERO .png, ZERO assets/, ZERO preview.png!
            val decodedTape = ReplayTape.decode(wireBytes, identity)
            val embeddedZip = assertNotNull(decodedTape.rawEmbeddedStrippedZipForTest())
            val entryNames = mutableListOf<String>()
            ZipInputStream(ByteArrayInputStream(embeddedZip)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    entryNames.add(e.name)
                }
            }
            assertTrue("map.json" in entryNames, "Embedded stripped .map must contain map.json")
            assertTrue("worlds/alpha/tiles.bin" in entryNames)
            assertTrue("worlds/beta/tiles.bin" in entryNames)
            assertTrue(
                entryNames.none { it.endsWith(".png", ignoreCase = true) || it.startsWith("assets/") || it == "preview.png" },
                "Embedded .map must strip ALL private PNGs and preview.png, found: $entryNames",
            )

            // Decode stripped package on clean host with ZERO disk access to original pkgDir!
            val strippedPkg = assertNotNull(decodedTape.embeddedMapPackage())
            assertTrue(strippedPkg.privateAssets.isEmpty(), "Decoded stripped package must have 0 private PNG assets")
            assertEquals(null, strippedPkg.previewImage, "Decoded stripped package must have null previewImage")
            assertTrue(decodedTape.matches(strippedPkg))

            // 1. Replay from step 0 -> 100% bit-exact match on every tick!
            ReplayDriver(decodedTape, strippedPkg, coreDefinitions, targetStep = -1L).use { driver ->
                for (step in 0L..25L) {
                    driver.advance()
                    assertEquals(expectedByStep[step], snapshotDigest(driver.host.context), "Step-0 replay diverged at step $step")
                }
            }

            // 2. Mid-match anchor jump (anchor at step 9 -> seek straight to step 15 -> run through 25) -> 100% bit-exact!
            assertTrue(decodedTape.keySteps.contains(9L), "Expected mid-match RWRESAVE v3 anchor at step 9: ${decodedTape.keySteps}")
            ReplayDriver(decodedTape, strippedPkg, coreDefinitions, targetStep = 15L).use { driver ->
                assertEquals(expectedByStep[15L], snapshotDigest(driver.host.context), "Anchor-jump replay diverged at step 15")
                for (step in 16L..25L) {
                    driver.advance()
                    assertEquals(expectedByStep[step], snapshotDigest(driver.host.context), "Post-anchor replay diverged at step $step")
                }
            }
        } finally {
            host.close()
        }
    }

    @Test
    fun singleSubWorldWithCustomDefaultWorldIdRoundTripsSaveAndStrippedReplay() {
        val dir = tempDir.resolve("single_surface.map")
        Files.createDirectories(dir.resolve("worlds/surface"))
        val w = 24
        val h = 16
        Files.write(
            dir.resolve("worlds/surface/tiles.bin"),
            TilesBinCodec.encode(w, h, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, IntArray(w * h) { 1 })), ShortArray(w * h)),
        )
        Files.writeString(
            dir.resolve("worlds/surface/objects.json"),
            """{"formatVersion":1,"objects":[{"uid":1,"name":"p1_hq","kind":"spawn","shape":{"type":"point","x":120.0,"y":120.0},"props":{"unitType":"commandCenter","team":"0"}}]}""",
            Charsets.UTF_8,
        )
        Files.writeString(
            dir.resolve("map.json"),
            """
            {
              "formatVersion": 1,
              "id": "single_surface",
              "title": "Single Surface",
              "dependencies": [],
              "defaultWorld": "surface",
              "tilesets": [{"firstGid": 1, "name": "grass", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "columns": 4, "tileCount": 4}],
              "worlds": [{"id": "surface", "width": $w, "height": $h, "tileSize": 20, "tilesFile": "worlds/surface/tiles.bin", "objectsFile": "worlds/surface/objects.json", "wakeOnEnter": false}]
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )
        val pkg = (ContentLoader.loadMapPackage(dir) as ContentResult.Success).value
        assertEquals(1, pkg.worlds.size)
        assertEquals("surface", pkg.defaultWorldId)
        val scenario = Scenario(
            scenarioId = "single-surface-test",
            map = pkg.defaultSubWorld.map,
            unitDefinitions = coreDefinitions,
            players = listOf(Player("p1", PlayerControl.LOCAL, "a")),
            units = listOf(UnitSpawn("hq1", "p1", "commandCenter", Position(120.0, 120.0), 0.0, worldId = "surface")),
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            automaticVision = null,
            combatContract = CombatContract(1, 0, mapOf("hq1" to 1L), 2L),
            economyContract = EconomyContract(mapOf("p1" to 1000L)),
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX),
            subWorlds = pkg.worlds.map { ScenarioSubWorld(it.id, it.map, it.wakeOnEnter, it.id) },
            defaultWorldId = pkg.defaultWorldId,
        )
        val host = OfflineSandboxHost(scenario, deploymentEnabled = true)
        val saves = MatchSaveRepository(tempDir.resolve("single-surface-saves"))
        val header = SaveSlotHeader("slot-1", SaveMatchMode.FREE_SANDBOX, "map:single_surface.map", "Single Surface", 2L, 3.0 / 60.0, "1", 1_800_000_000_000L, "v0.11.5", "a".repeat(64), listOf("reforge:core"))
        val rules = SaveRequirements(header.engineVersion, header.contentDigestSha256) { it == header.mapId }
        val recorder = ReplayRecorder(host, ReplayIdentity("v0.11.5", "a".repeat(64), "map:single_surface.map"), interval = 2, seed = 7L)
        try {
            for (s in 0L..2L) {
                host.advance(Step(s, 1.0, "sim-tick"))
                recorder.committed()
            }
            saves.save(header) { writeWorld(host.context, host = host) }
            val loadedSingleOverload = saves.load("slot-1", rules) { readWorld(pkg.defaultSubWorld.map, coreDefinitions) }
            assertEquals(SaveCompatibilityStatus.COMPATIBLE, loadedSingleOverload.status)
            assertNotNull(loadedSingleOverload.value).also { it.host?.close() ?: it.context.close() }

            val tape = ReplayTape.decode(recorder.snapshot().withEmbeddedMapPackage(pkg).encode())
            assertTrue(tape.matches(pkg))
            val embeddedMap = assertNotNull(tape.embeddedMap())
            assertEquals(pkg.defaultSubWorld.map.widthTiles, embeddedMap.widthTiles)
            ReplayDriver(tape, assertNotNull(tape.embeddedMapPackage()), coreDefinitions, targetStep = -1L).use { driver ->
                for (s in 0L..2L) driver.advance()
                assertEquals(snapshotDigest(host.context), snapshotDigest(driver.host.context))
            }
        } finally {
            host.close()
        }
    }

    @Test
    fun embeddedMapRejectsTamperedTag1StrippedPackageAndCheckpointRejectsMalformedGeometryAndDuplicateWorlds() {
        // 1. ReplayTape.embeddedMap() MUST enforce terrainHash check on Tag-1 stripped .map payloads.
        val pkgDir = buildCombinedMultiWorldMapPackage(withPrivatePngs = false)
        val pkg = (ContentLoader.loadMapPackage(pkgDir) as ContentResult.Success).value
        val scenario = buildCombinedScenario(pkg)
        val host = OfflineSandboxHost(scenario, deploymentEnabled = true)
        val wire = try {
            val recorder = ReplayRecorder(host, ReplayIdentity("v0.11.5", "c".repeat(64), "map:test.map"), seed = 1L)
            host.advance(Step(0L, 1.0, "sim-tick"))
            recorder.committed()
            recorder.snapshot().withEmbeddedMapPackage(pkg).encode()
        } finally {
            host.close()
        }
        val decoded = ReplayTape.decode(wire)
        val tampered = ReplayTape(
            identity = decoded.identity,
            terrainHash = "0".repeat(64),
            seed = decoded.seed,
            lastStep = decoded.lastStep,
            launch = byteArrayOf(),
            initial = decoded.initial,
            frames = decoded.frames,
            anchors = decoded.anchors,
            embedded = EmbeddedTerrain.encodeMapPackage(pkg),
        )
        assertFailsWith<IllegalArgumentException> { tampered.embeddedMap() }
        assertFailsWith<IllegalArgumentException> { tampered.embeddedMapPackage() }

        // 2. readMapObjectShapeRaw rejects non-finite coordinates, non-positive dims, and degenerate polygons.
        fun encodeShape(write: CheckpointWriter.() -> Unit): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            CheckpointWriter(java.io.DataOutputStream(out)).write()
            return out.toByteArray()
        }
        assertFailsWith<IllegalArgumentException> {
            CheckpointReader(java.io.DataInputStream(encodeShape { int(0); double(Double.NaN); double(0.0); double(0.0) }.inputStream())).readMapObjectShapeRaw()
        }
        assertFailsWith<IllegalArgumentException> {
            CheckpointReader(java.io.DataInputStream(encodeShape { int(1); double(0.0); double(0.0); double(0.0); double(10.0) }.inputStream())).readMapObjectShapeRaw()
        }
        assertFailsWith<IllegalArgumentException> {
            CheckpointReader(java.io.DataInputStream(encodeShape { int(4); int(2); double(0.0); double(0.0); double(10.0); double(10.0) }.inputStream())).readMapObjectShapeRaw()
        }

        // 3. Duplicate sub-world id in RWRESAVE v3 payload is rejected as CORRUPTED (cannot silently skip peer world).
        val dupHost = OfflineSandboxHost(scenario, deploymentEnabled = true)
        try {
            dupHost.advance(Step(0L, 1.0, "sim-tick"))
            val rawPayload = java.io.ByteArrayOutputStream().also { baos ->
                CheckpointWriter(java.io.DataOutputStream(baos)).writeWorld(dupHost.context, host = dupHost)
            }.toByteArray()
            // Tamper the second sub-world marker string "beta" -> "alpha" (length-prefixed UTF-8: 00 04 "beta") at its last occurrence.
            val needle = byteArrayOf(0x00, 0x04, 'b'.code.toByte(), 'e'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte())
            var lastIdx = -1
            for (i in 0..rawPayload.size - needle.size) {
                var ok = true
                for (j in needle.indices) if (rawPayload[i + j] != needle[j]) { ok = false; break }
                if (ok) lastIdx = i
            }
            assertTrue(lastIdx > 0, "Expected sub-world id 'beta' in RWRESAVE v3 payload")
            // Replace with duplicate 5-byte string "alpha" by splicing rawPayload at the sub-world header entry.
            val spliced = rawPayload.copyOfRange(0, lastIdx) +
                byteArrayOf(0x00, 0x05, 'a'.code.toByte(), 'l'.code.toByte(), 'p'.code.toByte(), 'h'.code.toByte(), 'a'.code.toByte()) +
                rawPayload.copyOfRange(lastIdx + needle.size, rawPayload.size)
            assertFailsWith<Exception> {
                CheckpointReader(java.io.DataInputStream(spliced.inputStream())).readWorld(pkg, coreDefinitions)
            }
        } finally {
            dupHost.close()
        }
    }
}
