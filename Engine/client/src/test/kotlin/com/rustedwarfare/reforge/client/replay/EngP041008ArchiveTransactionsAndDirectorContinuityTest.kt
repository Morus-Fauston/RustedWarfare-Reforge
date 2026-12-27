package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.MapArea
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.save.writeLaunch
import com.rustedwarfare.reforge.client.save.readLaunchSummary
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointWriter
import com.rustedwarfare.reforge.core.sim.replay.*
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.*

class EngP041008ArchiveTransactionsAndDirectorContinuityTest {
    @TempDir lateinit var tempDir: Path

    private val corePack: ContentPackChoice by lazy {
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        ContentPackChoice(loaded, loaded.units.keys.first())
    }

    private fun sha256(file: Path): String =
        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") { "%02x".format(it) }

    private fun testMap(w: Int = 16, h: Int = 16, fillGid: Int = 1): MapDefinition {
        val total = w * h
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { fillGid },
            blocking = BlockingGrid(w, h, BooleanArray(total)),
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(total) { true }),
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(total)),
            overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(total)),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(total)),
            mapProperties = mapOf("disableAi" to "true"),
        )
    }

    private fun recordMinimalTape(
        map: MapDefinition = testMap(),
        steps: Long = 30L,
        mapId: String = "tmx:arena.tmx",
        seed: Long = 77L,
        subWorlds: List<ScenarioSubWorld> = emptyList(),
        defaultWorldId: String = Scenario.DEFAULT_SUB_WORLD_ID,
        launchWriter: (CheckpointWriter.() -> Unit)? = null,
    ): Pair<Scenario, ReplayTape> {
        val pack = corePack.content
        val unitType = pack.units.keys.first { pack.units.getValue(it).construction == null }
        val players = listOf(Player("p1", PlayerControl.AI, "1"), Player("p2", PlayerControl.AI, "2"))
        val scene = Scenario(
            scenarioId = "archive-test",
            map = map,
            unitDefinitions = pack.units,
            players = players,
            units = listOf(
                UnitSpawn("u1", "p1", unitType, Position(60.0, 60.0), heading = 0.0, worldId = defaultWorldId),
                UnitSpawn("u2", "p2", unitType, Position(240.0, 240.0), heading = 0.0, worldId = subWorlds.lastOrNull()?.worldId ?: defaultWorldId),
            ),
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            combatContract = CombatContract(41008, -1, mapOf("u1" to 10L, "u2" to 11L), 30L),
            economyContract = EconomyContract(players.associate { it.playerId to 5_000L }),
            maintenanceContract = MaintenanceContract(
                MaintenanceContract.requiredBuildingTypeIds(pack.units).associateWith {
                    pack.units.getValue(it).construction?.price ?: pack.units.getValue(it).build?.price ?: 500L
                },
            ),
            subWorlds = subWorlds,
            defaultWorldId = defaultWorldId,
        )
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.fingerprint, mapId)
        val tape = OfflineSandboxHost(scene).use { host ->
            val rec = if (launchWriter != null) {
                ReplayRecorder(host, id, interval = 14_400, seed = seed, launch = launchWriter)
            } else {
                ReplayRecorder(host, id, interval = 14_400, seed = seed)
            }
            for (s in 0L..steps) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        return scene to tape
    }

    @Test
    fun badNonEmptyLaunchIsCorruptedSameNameDifferentMapContentIsRejectedAndRenamedEntryKeepsMapTitle() {
        val archive = ReplayArchive(tempDir.resolve("diagnostics"))
        Files.createDirectories(archive.root)
        val riverTmxBytes = requireNotNull(javaClass.getResourceAsStream("/maps/skirmish/river_crossing.tmx")).use { it.readBytes() }
        val volcanoTmxBytes = requireNotNull(javaClass.getResourceAsStream("/maps/skirmish/volcanic_archipelago.tmx")).use { it.readBytes() }
        val mapPath = tempDir.resolve("arena.tmx")
        Files.write(mapPath, riverTmxBytes)
        val fallbackRoots = TmxSkirmishScenarioBuilder.tilesetFallbackRoots(null)
        val mapA = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(mapPath, fallbackRoots)).value

        // 1) Legal empty launch -> COMPATIBLE when matching map fingerprint is present on disk
        val (_, validNoLaunch) = recordMinimalTape(map = mapA, mapId = "tmx:arena.tmx")
        Files.write(archive.root.resolve("no-launch.rwrereplay"), validNoLaunch.encode())

        // 2) Non-empty bad launch cases (0 seats, mismatched launch.mapId, non-empty launch on 'pack', out-of-range spawnPoint) -> CORRUPTED!
        val (_, zeroSeatLaunch) = recordMinimalTape(map = mapA, mapId = "tmx:arena.tmx", seed = 77L) {
            string("tmx:arena.tmx")
            string("双界竞技场")
            int(2)
            string(SkirmishWinMode.STANDARD.name)
            string("")
            string(SkirmishFogMode.MEMORY.name)
            string(SkirmishStartingCredits.CREDITS_4000.name)
            string(SkirmishIncomeMultiplier.X1_0.name)
            boolean(true)
            string(SkirmishSpawnAssignment.FIXED.name)
            string(SkirmishStartingUnits.MAP_DEFAULT.name)
            boolean(false)
            boolean(false)
            boolean(false)
            boolean(false)
            long(77L)
            boolean(false)
            int(0) // Illegal 0 seats!
        }
        Files.write(archive.root.resolve("bad-launch.rwrereplay"), zeroSeatLaunch.encode())

        val baseConfig = SkirmishLaunchConfig(
            mapId = "tmx:arena.tmx",
            mapSlug = "arena",
            mapDisplayName = "双界竞技场",
            tmxPath = mapPath,
            catalogSceneId = null,
            maxSpawns = 2,
            winMode = SkirmishWinMode.STANDARD,
            winConditionFallbackNoticeKey = null,
            fogMode = SkirmishFogMode.MEMORY,
            startingCredits = SkirmishStartingCredits.CREDITS_4000,
            moreRules = MoreMatchRules(
                incomeMultiplier = SkirmishIncomeMultiplier.X1_0,
                sharedVision = true,
                spawnAssignment = SkirmishSpawnAssignment.FIXED,
                startingUnits = SkirmishStartingUnits.MAP_DEFAULT,
                noNukes = false,
                developerMode = false,
            ),
            fastBuild = false,
            isFreeSandbox = false,
            randomSeed = 88L,
            spectatorMode = false,
            seats = listOf(
                MatchSeatConfig(1, MatchSeatKind.LOCAL_HUMAN, 0, 1, null, SkirmishAiDifficulty.NORMAL, 0, 1, false, SkirmishAiPersonality.BALANCED),
                MatchSeatConfig(2, MatchSeatKind.AI, 1, 1, null, SkirmishAiDifficulty.NORMAL, 1, 2, false, SkirmishAiPersonality.BALANCED),
            ),
        )
        val (_, chosen) = recordMinimalTape(map = mapA, mapId = "tmx:arena.tmx", seed = 88L) {
            writeLaunch(baseConfig.copy(moreRules = baseConfig.moreRules.copy(startingUnitId = "fleetLeader")))
        }
        assertEquals("fleetLeader", ReplayTape.scanHeader(chosen.encode()).readLaunch { readLaunchSummary() }?.startingUnitId)
        val (_, wrongLaunchMapId) = recordMinimalTape(map = mapA, mapId = "tmx:arena.tmx", seed = 88L) {
            writeLaunch(baseConfig.copy(mapId = "custom:mismatched"))
        }
        Files.write(archive.root.resolve("bad-mapid-launch.rwrereplay"), wrongLaunchMapId.encode())

        val (_, badSpawnPointLaunch) = recordMinimalTape(map = mapA, mapId = "tmx:arena.tmx", seed = 88L) {
            string("tmx:arena.tmx"); string("双界竞技场"); int(2)
            string(SkirmishWinMode.STANDARD.name); string("")
            string(SkirmishFogMode.MEMORY.name); string(SkirmishStartingCredits.CREDITS_4000.name)
            string(SkirmishIncomeMultiplier.X1_0.name); boolean(true)
            string(SkirmishSpawnAssignment.FIXED.name); string(SkirmishStartingUnits.MAP_DEFAULT.name)
            boolean(false); boolean(false); boolean(false); boolean(false); long(88L); boolean(false)
            int(1)
            int(1); string(MatchSeatKind.LOCAL_HUMAN.name); int(0); int(1); boolean(false)
            string(SkirmishAiDifficulty.NORMAL.name); int(0); int(5) // spawnPoint 5 > maxSpawns 2!
            boolean(false); string(SkirmishAiPersonality.BALANCED.name)
        }
        Files.write(archive.root.resolve("bad-spawn-launch.rwrereplay"), badSpawnPointLaunch.encode())

        // 3) Valid launch replay renamed to custom alias -> keeps independent mapDisplayName AND launches via forReplay!
        val (_, validWithLaunch) = recordMinimalTape(map = mapA, mapId = "tmx:arena.tmx", seed = 88L) {
            writeLaunch(baseConfig)
        }
        val storedValid = archive.storeDirect(validWithLaunch)
        val renamedValid = archive.rename(storedValid, "总决赛第一局")

        // Stale eager in-memory MapPickerEntry holding mapA
        val localEntryA = MapPickerEntry(
            "custom:arena", "arena", "双界竞技场", false, mapPath,
            mapDefinition = mapA, spawnPointsNormalized = listOf(0.2f to 0.2f, 0.8f to 0.8f),
        )
        val scannedWithA = archive.scanEntries(
            expectedEngineVersion = ReforgeVersion.DISPLAY_VERSION,
            expectedContentHash = corePack.content.fingerprint,
            mapAvailable = { h -> isReplayMapAvailableLocally(h, listOf(localEntryA), includeDefaultCatalog = false) },
        ).associateBy { it.file.fileName.toString() }

        assertEquals(ReplayCompatibilityStatus.COMPATIBLE, scannedWithA.getValue("no-launch.rwrereplay").status)
        assertEquals(ReplayCompatibilityStatus.CORRUPTED, scannedWithA.getValue("bad-launch.rwrereplay").status)
        assertEquals(ReplayCompatibilityStatus.CORRUPTED, scannedWithA.getValue("bad-mapid-launch.rwrereplay").status)
        assertEquals(ReplayCompatibilityStatus.CORRUPTED, scannedWithA.getValue("bad-spawn-launch.rwrereplay").status)
        val renamedEntry = scannedWithA.getValue(renamedValid.fileName.toString())
        assertEquals(ReplayCompatibilityStatus.COMPATIBLE, renamedEntry.status)
        assertEquals("总决赛第一局", renamedEntry.displayName)
        assertEquals("双界竞技场", renamedEntry.mapDisplayName)

        val replayLaunchCfg = SandboxConfiguration(corePack.pack.root, SandboxOptions()).forReplay(
            tape = validWithLaunch,
            pack = corePack,
            maps = listOf(localEntryA),
            selection = VisualAssetSelection(),
            sourcePath = renamedValid,
        )
        assertEquals("双界竞技场", replayLaunchCfg.skirmishMapName)
        assertEquals(88L, assertNotNull(replayLaunchCfg.skirmishLaunchConfig).randomSeed)

        // Overwrite arena.tmx on disk with DIFFERENT map content while passing the SAME eager localEntryA in memory!
        // Must detect the on-disk change and flag MAP_MISSING rather than trusting stale in-memory localEntryA!
        Files.write(mapPath, volcanoTmxBytes)
        Files.setLastModifiedTime(mapPath, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000L))
        val scannedAfterDiskOverwrite = archive.scanEntries(
            expectedEngineVersion = ReforgeVersion.DISPLAY_VERSION,
            expectedContentHash = corePack.content.fingerprint,
            mapAvailable = { h -> isReplayMapAvailableLocally(h, listOf(localEntryA), includeDefaultCatalog = false) },
        ).associateBy { it.file.fileName.toString() }
        assertEquals(ReplayCompatibilityStatus.MAP_MISSING, scannedAfterDiskOverwrite.getValue("no-launch.rwrereplay").status)
        assertEquals(ReplayCompatibilityStatus.MAP_MISSING, scannedAfterDiskOverwrite.getValue(renamedValid.fileName.toString()).status)

        // Delete arena.tmx from disk -> eager localEntryA must also report MAP_MISSING!
        Files.deleteIfExists(mapPath)
        val scannedAfterDelete = archive.scanEntries(
            expectedEngineVersion = ReforgeVersion.DISPLAY_VERSION,
            expectedContentHash = corePack.content.fingerprint,
            mapAvailable = { h -> isReplayMapAvailableLocally(h, listOf(localEntryA), includeDefaultCatalog = false) },
        ).associateBy { it.file.fileName.toString() }
        assertEquals(ReplayCompatibilityStatus.MAP_MISSING, scannedAfterDelete.getValue("no-launch.rwrereplay").status)
    }

    @Test
    fun renamedToTimestampUuidShapeSurvivesEvictionAndCorruptLockTableFreezesEvictionAndOverwrite() {
        val archive = ReplayArchive(tempDir.resolve("diag-retention"))
        val (_, tape) = recordMinimalTape(mapId = "pack")

        fun storeWithPairedProfiler(tag: String): Path {
            val prof = LiveHotspotProfiler().apply { resetMatch(tag, 16, 16, null, null, null) }
            return assertNotNull(archive.store(prof, tape))
        }

        // Record via real store(profiler, tape) and rename to a valid 13-digit timestamp + 36-char UUID name matching autoPattern!
        val src = storeWithPairedProfiler("renamed-auto-shape")
        val uuidLikeStem = "1735200000123-12345678-1234-1234-8234-123456789abc"
        val renamedAutoShape = archive.rename(src, uuidLikeStem)
        assertTrue(archive.isUserPreserved(renamedAutoShape), "Renamed replay must stay user-preserved even with timestamp-UUID filename")
        assertTrue(Files.isRegularFile(archive.summary(renamedAutoShape)))

        val lockedAuto = storeWithPairedProfiler("locked-auto")
        archive.setLocked(lockedAuto, true)
        assertTrue(Files.isRegularFile(archive.summary(lockedAuto)))

        // Record 25 auto matches via real store(profiler, tape) -> auto rolling pool keeps 20 (with all 20 summaries intact!),
        // and BOTH renamedAutoShape and lockedAuto PLUS their paired hotspot summaries survive (no drop(9) premature deletion)!
        repeat(25) { idx -> storeWithPairedProfiler("auto-$idx") }
        assertTrue(Files.isRegularFile(renamedAutoShape), "Timestamp-UUID renamed replay must never be evicted")
        assertTrue(Files.isRegularFile(archive.summary(renamedAutoShape)), "Paired summary of renamed replay must survive >10 matches")
        assertTrue(Files.isRegularFile(lockedAuto), "Locked replay must never be evicted")
        assertTrue(Files.isRegularFile(archive.summary(lockedAuto)), "Paired summary of locked replay must survive >10 matches")

        // Corrupt replay-locks.json -> freeze auto eviction AND block overwriting corrupt lock table!
        val locksPath = archive.root.resolve("replay-locks.json")
        val brokenBytes = "{corrupt-json-payload".toByteArray(Charsets.UTF_8)
        Files.write(locksPath, brokenBytes)
        assertTrue(archive.isLockMetadataCorrupted)

        val beforeFiles = archive.allReplayFiles()
        val extra1 = storeWithPairedProfiler("frozen-1")
        val extra2 = storeWithPairedProfiler("frozen-2")
        assertTrue(Files.isRegularFile(extra1) && Files.isRegularFile(extra2))
        assertEquals(beforeFiles.size + 2, archive.allReplayFiles().size, "Corrupt lock table must freeze rolling eviction so zero files are lost")
        for (existing in beforeFiles) {
            assertTrue(Files.isRegularFile(archive.summary(existing)), "Summaries must also be frozen from deletion while lock table is corrupt")
        }
        assertFailsWith<IllegalStateException> { archive.setLocked(extra1, true) }
        assertContentEquals(brokenBytes, Files.readAllBytes(locksPath), "Corrupt lock table bytes must not be silently overwritten")
    }

    @Test
    fun slotScopedSummariesCaseFoldChecksAndStepInjectedRollbackLeaveZeroHalfState() {
        val diagDir = tempDir.resolve("diag-txn")
        val archive = ReplayArchive(diagDir)
        val (_, tape) = recordMinimalTape(mapId = "pack")

        // 1) Main archive replay with paired hotspot summary + cam sidecar + lock
        val prof = LiveHotspotProfiler().apply { resetMatch("m-txn", 16, 16, null, null, null) }
        val mainStored = assertNotNull(archive.store(prof, tape))
        val mainRenamed = archive.rename(mainStored, "SharedStem")
        val validTrack = ReplayDirectorTrack(
            replayFingerprint = ReplayDirectorTrack.pairingFingerprint(tape),
            mapContentHash = tape.terrainHash,
            replayLastStep = tape.lastStep,
            keyframes = listOf(DirectorKeyframe(0L, "main", 100.0, 100.0, 1.0)),
        )
        ReplayDirectorTrack.saveSidecar(mainRenamed, validTrack)
        archive.setLocked(mainRenamed, true)
        val mainSummaryPath = archive.summary(mainRenamed)
        assertTrue(Files.isRegularFile(mainSummaryPath))
        val origMainBytes = Files.readAllBytes(mainRenamed)
        val origCamBytes = Files.readAllBytes(ReplayArchive.sidecarCamPath(mainRenamed))
        val origSumBytes = Files.readAllBytes(mainSummaryPath)

        // Export and re-import a duplicate copy with the exact same basename "SharedStem.rwrereplay"
        val exported = archive.exportSingleReplay(mainRenamed)
        val importedCopy = ManagedFileImport(tempDir, null, ::readManagedResources).receive(
            BootstrapScreen.ExternalDocument(exported.fileName.toString(), { Files.newInputStream(exported) }),
        ).file
        assertNotEquals(mainSummaryPath, archive.summary(importedCopy), "Imported slot summary must be isolated from root summary")
        assertTrue(archive.delete(importedCopy))
        assertTrue(Files.isRegularFile(mainSummaryPath), "Deleting imported copy must NEVER delete root replay summary!")
        assertContentEquals(origSumBytes, Files.readAllBytes(mainSummaryPath))

        // 2) Case-fold collision & orphan sidecar precheck
        val other = archive.rename(archive.storeDirect(tape), "OtherMatch")
        assertFailsWith<IllegalArgumentException>("Case-fold collision against SharedStem must be rejected") {
            archive.rename(other, "sharedstem")
        }
        val orphanCamTarget = archive.root.resolve("OrphanTarget.cam.json")
        Files.write(orphanCamTarget, validTrack.encodeJson().toByteArray(Charsets.UTF_8))
        assertFailsWith<IllegalArgumentException>("Source without cam must reject target with orphan .cam.json") {
            archive.rename(other, "OrphanTarget")
        }
        Files.deleteIfExists(orphanCamTarget)

        // Self case-only rename when companion sidecar has uppercase .CAM.JSON extension succeeds cleanly
        // across both case-insensitive (Windows NTFS) and case-sensitive (Linux ext4) filesystems
        val upperSelf = archive.root.resolve("CASE_SELF.RWREREPLAY")
        val upperSelfCam = archive.root.resolve("CASE_SELF.CAM.JSON")
        Files.write(upperSelf, tape.encode())
        Files.write(upperSelfCam, validTrack.encodeJson().toByteArray(Charsets.UTF_8))
        assertEquals(
            "CASE_SELF.CAM.JSON",
            assertNotNull(ReplayArchive.findCompanionCamSidecarInDirectory(archive.root, "CASE_SELF")).fileName.toString(),
        )
        assertNull(
            ReplayArchive.findCompanionCamSidecarInDirectory(archive.root, "case_self"),
            "Companion lookup must require exact stem case while matching .CAM.JSON suffix case-insensitively",
        )
        assertTrue(archive.hasCamSidecar(upperSelf))
        val exportedUpperCam = assertNotNull(archive.exportCamSidecar(upperSelf))
        assertEquals("CASE_SELF.cam.json", exportedUpperCam.fileName.toString())
        val lowerSelf = archive.rename(upperSelf, "case_self")
        assertEquals("case_self.rwrereplay", lowerSelf.fileName.toString())
        assertTrue(Files.isRegularFile(ReplayArchive.sidecarCamPath(lowerSelf)))
        assertEquals("case_self.cam.json", assertNotNull(ReplayArchive.existingSidecarCamPath(lowerSelf)).fileName.toString())
        assertTrue(archive.delete(lowerSelf))
        assertNull(ReplayArchive.existingSidecarCamPath(lowerSelf))

        // 3) Step-by-step fault injection on rename and delete restores exact bytes & lock state
        val locksFile = archive.root.resolve("replay-locks.json")
        val origLocksBytes = Files.readAllBytes(locksFile)
        for (failPoint in listOf(
            "RENAME_STAGE_MAIN", "RENAME_STAGE_CAM", "RENAME_STAGE_SUMMARY",
            "RENAME_COMMIT_MAIN", "RENAME_COMMIT_CAM", "RENAME_COMMIT_SUMMARY", "RENAME_COMMIT_LOCKS",
        )) {
            archive.transactionStepHookForTest = { step ->
                if (step == failPoint) throw IOException("Simulated I/O failure at $step")
            }
            assertFailsWith<IOException>("Expected failure at $failPoint") {
                archive.rename(mainRenamed, "RolledBackName")
            }
            archive.transactionStepHookForTest = null
            assertTrue(Files.isRegularFile(mainRenamed), "Main file missing after rollback from $failPoint")
            assertContentEquals(origMainBytes, Files.readAllBytes(mainRenamed))
            assertContentEquals(origCamBytes, Files.readAllBytes(ReplayArchive.sidecarCamPath(mainRenamed)))
            assertContentEquals(origSumBytes, Files.readAllBytes(mainSummaryPath))
            assertContentEquals(origLocksBytes, Files.readAllBytes(locksFile))
            assertFalse(Files.exists(archive.root.resolve("RolledBackName.rwrereplay")))
            assertFalse(Files.exists(archive.root.resolve("RolledBackName.cam.json")))
        }

        for (failPoint in listOf(
            "DELETE_STAGE_MAIN", "DELETE_STAGE_CAM", "DELETE_STAGE_SUMMARY", "DELETE_COMMIT_LOCKS",
        )) {
            archive.transactionStepHookForTest = { step ->
                if (step == failPoint) throw IOException("Simulated delete failure at $step")
            }
            assertFailsWith<IOException>("Expected failure at $failPoint") {
                archive.delete(mainRenamed)
            }
            archive.transactionStepHookForTest = null
            assertTrue(Files.isRegularFile(mainRenamed), "Main file lost after delete rollback at $failPoint")
            assertContentEquals(origMainBytes, Files.readAllBytes(mainRenamed))
            assertContentEquals(origCamBytes, Files.readAllBytes(ReplayArchive.sidecarCamPath(mainRenamed)))
            assertContentEquals(origSumBytes, Files.readAllBytes(mainSummaryPath))
            assertContentEquals(origLocksBytes, Files.readAllBytes(locksFile))
            assertTrue(archive.isLocked(mainRenamed))
        }
    }

    @Test
    fun sidecarPairingQuotaWriteFailurePreservationAndCentripetalStepC1Continuity() {
        val diagDir = tempDir.resolve("diag-cam")
        val archive = ReplayArchive(diagDir)
        val mapA = testMap(16, 16, fillGid = 1)
        val mapB = testMap(16, 16, fillGid = 3)
        val (scene, tape) = recordMinimalTape(
            map = mapA,
            steps = 30L,
            mapId = "map:dual.map",
            subWorlds = listOf(ScenarioSubWorld("surface", mapA, false), ScenarioSubWorld("bunker", mapB, true)),
            defaultWorldId = "surface",
        )
        val replayFile = archive.rename(archive.storeDirect(tape), "DualCam")
        val initialReplaySha = sha256(replayFile)

        // 1) Reject out-of-range step (> 30), unknown worldId ("mars"), wrong mapContentHash, and empty track overwrite
        val goodTrack = ReplayDirectorTrack(
            replayFingerprint = ReplayDirectorTrack.pairingFingerprint(tape),
            mapContentHash = tape.terrainHash,
            replayLastStep = tape.lastStep,
            keyframes = listOf(
                DirectorKeyframe(0L, "surface", 100.0, 100.0, 1.0),
                DirectorKeyframe(20L, "bunker", 150.0, 150.0, 1.2),
            ),
        )
        archive.importCamSidecar(replayFile, goodTrack.encodeJson())
        assertEquals(goodTrack, ReplayDirectorTrack.loadSidecar(replayFile))

        assertFailsWith<IllegalArgumentException>("Empty sidecar via archive.importCamSidecar must be rejected") {
            archive.importCamSidecar(replayFile, ReplayDirectorTrack.EMPTY.encodeJson())
        }
        assertFailsWith<IllegalArgumentException>("Step > lastStep must be rejected") {
            archive.importCamSidecar(replayFile, goodTrack.upsert(DirectorKeyframe(99L, "surface", 10.0, 10.0, 1.0)).encodeJson())
        }
        assertFailsWith<IllegalArgumentException>("Unknown worldId must be rejected") {
            archive.importCamSidecar(replayFile, goodTrack.upsert(DirectorKeyframe(10L, "mars", 10.0, 10.0, 1.0)).encodeJson())
        }
        assertFailsWith<IllegalArgumentException>("Mismatched mapContentHash must be rejected") {
            val badHashTrack = ReplayDirectorTrack(
                replayFingerprint = ReplayDirectorTrack.pairingFingerprint(tape),
                mapContentHash = "f".repeat(64),
                replayLastStep = tape.lastStep,
                keyframes = listOf(DirectorKeyframe(0L, "surface", 100.0, 100.0, 1.0)),
            )
            archive.importCamSidecar(replayFile, badHashTrack.encodeJson())
        }
        assertEquals(goodTrack, ReplayDirectorTrack.loadSidecar(replayFile), "Rejected imports must preserve existing sidecar")

        // Ambiguous duplicate basename across root and import-* must be rejected by ManagedFileImport
        val exportedDup = archive.exportSingleReplay(replayFile)
        ManagedFileImport(tempDir, null, ::readManagedResources).receive(
            BootstrapScreen.ExternalDocument(exportedDup.fileName.toString(), { Files.newInputStream(exportedDup) }),
        )
        assertFailsWith<IllegalArgumentException>("Ambiguous same-stem replays across directories must be rejected") {
            ManagedFileImport(tempDir, null, ::readManagedResources).receive(
                BootstrapScreen.ExternalDocument("DualCam.cam.json", { goodTrack.encodeJson().byteInputStream(Charsets.UTF_8) }),
            )
        }

        // 2) Pre-write 4 MiB quota check & simulated disk write failure preserve old track and expose unsaved error
        val savedCamBytesBeforeFail = Files.readAllBytes(ReplayArchive.sidecarCamPath(replayFile))
        val oversizedRawJson = buildString {
            append("""{"formatVersion":1,"replayFingerprint":"""").append("x".repeat(4 * 1024 * 1024 + 64))
            append("""","keyframes":[{"stepIndex":0,"worldId":"surface","x":10,"y":10,"zoom":1.0}]}""")
        }
        assertFailsWith<IllegalArgumentException>("decodeJson must also reject > 4 MiB raw string") {
            ReplayDirectorTrack.decodeJson(oversizedRawJson)
        }
        val oversizedInMemory = ReplayDirectorTrack(
            replayFingerprint = "x".repeat(4 * 1024 * 1024 + 64),
            keyframes = listOf(DirectorKeyframe(0L, "surface", 10.0, 10.0, 1.0)),
        )
        assertFailsWith<IllegalArgumentException>("Pre-write > 4 MiB check must reject before touching existing sidecar") {
            ReplayDirectorTrack.saveSidecar(replayFile, oversizedInMemory)
        }
        assertContentEquals(savedCamBytesBeforeFail, Files.readAllBytes(ReplayArchive.sidecarCamPath(replayFile)))

        val controller = ReplayDirectorController()
        controller.bindForReplay(replayFile, tape.header, setOf("surface", "bunker"))
        assertFalse(controller.hasUnsavedChanges)
        controller.sidecarWriter = { _, _ -> throw IOException("Simulated disk full") }
        val projection = MapProjection(320.0, 320.0, MapArea(0.0, 0.0, 800.0, 600.0))
        SandboxSession(
            scene,
            playback = ReplayDriver(
                tape = tape,
                subWorldMaps = mapOf("surface" to mapA, "bunker" to mapB),
                defaultWorldId = "surface",
                definitions = scene.unitDefinitions,
                wakeOnEnterByWorld = mapOf("surface" to false, "bunker" to true),
            ),
        ).use { session ->
            session.tick()
            controller.recordCurrentKeyframe(session, projection)
            assertTrue(controller.hasUnsavedChanges, "Disk write failure must mark hasUnsavedChanges = true")
            assertNotNull(controller.statusNotice, "Disk write failure must surface unsaved statusNotice")
            assertContentEquals(
                savedCamBytesBeforeFail,
                Files.readAllBytes(ReplayArchive.sidecarCamPath(replayFile)),
                "Failed persist must leave previous on-disk .cam.json untouched",
            )
            // Exporting while disk persist still fails must NOT silently export stale on-disk sidecar!
            assertFailsWith<IOException> { controller.exportSidecar(archive) }
        }
        assertEquals(initialReplaySha, sha256(replayFile), ".rwrereplay binary SHA-256 must never change")

        // 3) Centripetal spline C1 step-velocity continuity across unequal distances & unequal durations + extreme +/-1e308 safety
        val unequalDistTrack = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "main", 100.0, 50.0, 1.0, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(100L, "main", 200.0, 120.0, 1.4, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(200L, "main", 600.0, 480.0, 2.2, DirectorTransitionMode.SPLINE),
            ),
        )
        val unequalTimeTrack = ReplayDirectorTrack(
            keyframes = listOf(
                DirectorKeyframe(0L, "main", 100.0, 50.0, 0.6, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(40L, "main", 250.0, 300.0, 1.8, DirectorTransitionMode.SPLINE),
                DirectorKeyframe(200L, "main", 600.0, 420.0, 2.4, DirectorTransitionMode.SPLINE),
            ),
        )
        val eps = 1e-3
        for ((trackCase, knotStep) in listOf(unequalDistTrack to 100.0, unequalTimeTrack to 40.0)) {
            val left = assertNotNull(trackCase.evaluate(knotStep - eps))
            val at = assertNotNull(trackCase.evaluate(knotStep))
            val right = assertNotNull(trackCase.evaluate(knotStep + eps))
            val vxL = (at.x - left.x) / eps
            val vxR = (right.x - at.x) / eps
            val vyL = (at.y - left.y) / eps
            val vyR = (right.y - at.y) / eps
            val vzL = (ln(at.zoom) - ln(left.zoom)) / eps
            val vzR = (ln(right.zoom) - ln(at.zoom)) / eps
            assertTrue(abs(vxL - vxR) < 1e-3, "dx/dstep jump at $knotStep: left=$vxL vs right=$vxR")
            assertTrue(abs(vyL - vyR) < 1e-3, "dy/dstep jump at $knotStep: left=$vyL vs right=$vyR")
            assertTrue(abs(vzL - vzR) < 1e-3, "d(ln zoom)/dstep jump at $knotStep: left=$vzL vs right=$vzR")
        }

        // Duplicate coordinates & extreme +/-1e308 finite inputs produce finite float-safe poses with zero NaN/Inf
        for (extremeTrack in listOf(
            ReplayDirectorTrack(
                keyframes = listOf(
                    DirectorKeyframe(0L, "main", 250.0, 250.0, 1.0),
                    DirectorKeyframe(50L, "main", 250.0, 250.0, 1.0),
                    DirectorKeyframe(100L, "main", 250.0, 250.0, 1.0),
                ),
            ),
            ReplayDirectorTrack(
                keyframes = listOf(
                    DirectorKeyframe(0L, "main", -1e308, 1e308, 0.05),
                    DirectorKeyframe(100L, "main", 1e308, -1e308, 20.0),
                ),
            ),
            ReplayDirectorTrack(
                keyframes = listOf(
                    DirectorKeyframe(0L, "main", -1e308, -1e308, 0.1),
                    DirectorKeyframe(50L, "main", 0.0, 0.0, 1.0),
                    DirectorKeyframe(150L, "main", 1e308, 1e308, 15.0),
                ),
            ),
        )) {
            for (probe in listOf(0.0, 25.0, 50.0, 75.0, 100.0, 125.0)) {
                val pose = assertNotNull(extremeTrack.evaluate(probe))
                assertTrue(pose.x.isFinite() && pose.x.toFloat().isFinite(), "Non-finite float x at $probe: ${pose.x}")
                assertTrue(pose.y.isFinite() && pose.y.toFloat().isFinite(), "Non-finite float y at $probe: ${pose.y}")
                assertTrue(pose.zoom.isFinite() && pose.zoom in DirectorKeyframe.MIN_ZOOM..DirectorKeyframe.MAX_ZOOM)
            }
        }
        // 4) Android lobby ReplayManagerControls EXPORT_CAM routes to shareCamSidecar (not shareReplay) and catches failures
        val androidDiagDir = tempDir.resolve("diag-android-ui")
        val androidArchive = ReplayArchive(androidDiagDir)
        val androidReplay = androidArchive.rename(androidArchive.storeDirect(tape), "双界导播分享")
        ReplayDirectorTrack.saveSidecar(androidReplay, goodTrack)
        val androidScreen = BootstrapScreen(
            isAndroidPlatform = true,
            diagnosticsDirectory = androidDiagDir,
        )
        var replayShareCalls = 0
        val camSharedPaths = mutableListOf<Path>()
        androidScreen.shareReplay = { replayShareCalls++ }
        androidScreen.shareCamSidecar = { p -> camSharedPaths.add(p) }
        val entriesForUi = androidArchive.scanEntries(
            expectedEngineVersion = ReforgeVersion.DISPLAY_VERSION,
            expectedContentHash = corePack.content.fingerprint,
            mapAvailable = { true },
        )
        androidScreen.replayControls.installMenuForHeadlessTest(
            ReplayManagerMenu(entriesForUi, 0, 20, entriesForUi.size),
        )
        androidScreen.replayControls.activate(ReplayMenuTarget(ReplayMenuAction.EXPORT_CAM, 0))
        assertEquals(0, replayShareCalls, "EXPORT_CAM must NOT invoke shareReplay")
        assertEquals(1, camSharedPaths.size, "EXPORT_CAM must route through shareCamSidecar")
        assertEquals("双界导播分享.cam.json", camSharedPaths.single().fileName.toString())

        // Simulate share staging / chooser failure -> UI catches cleanly without throwing!
        androidScreen.shareCamSidecar = { throw IllegalArgumentException("Simulated staging failure") }
        androidScreen.shareReplay = { throw IllegalArgumentException("Simulated replay staging failure") }
        androidScreen.replayControls.activate(ReplayMenuTarget(ReplayMenuAction.EXPORT_CAM, 0))
        androidScreen.replayControls.activate(ReplayMenuTarget(ReplayMenuAction.EXPORT, 0))
    }
}
