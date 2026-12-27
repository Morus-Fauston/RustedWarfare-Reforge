package com.rustedwarfare.reforge.android

import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.ManagedFileImport
import com.rustedwarfare.reforge.client.assets.ManagedKind
import com.rustedwarfare.reforge.client.replay.DirectorKeyframe
import com.rustedwarfare.reforge.client.replay.ReplayArchive
import com.rustedwarfare.reforge.client.replay.ReplayDirectorTrack
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MaintenanceContract
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import java.nio.file.Files
import kotlin.test.*

class DiagnosticAccessTest {
    @Test fun onlyCanonicalReadOnlyIsolatedGrantsResolve() {
        val root = Files.createTempDirectory("diagnostics-")
        try {
            val name = "0.10.12 Phone (5G)+ 2026.12.22 14.22.28.zip"
            val source = Files.write(root.resolve(name), byteArrayOf(1))
            val old = stageShare(root, source)
            Files.write(source, byteArrayOf(2))
            val next = stageShare(root, source)
            assertNotEquals(old, next)
            val token = old.parent.fileName.toString()
            val encoded = "/$token/0.10.12%20Phone%20(5G)%2B%202026.12.22%2014.22.28.zip"
            assertEquals(old, diagnosticFile(root, encoded, "r"))
            assertEquals(name, old.fileName.toString())
            assertContentEquals(byteArrayOf(1), Files.readAllBytes(old))
            assertContentEquals(byteArrayOf(2), Files.readAllBytes(next))
            for (path in listOf(
                "/$name", "/$token/$name", "/other.zip", "/$token/environment.json",
                "/$token/../$name", "/$token/%2e%2e%2f$name", "/$encoded", "$encoded/..",
                encoded.replace("%20", "+"), encoded.replace("%2B", "%2b"), encoded.replace("%20", "%2520"),
                encoded.replace("Phone", "P..h"), encoded.replace(token, "1"), encoded.replace("Phone", "%2F"),
                encoded.replace("Phone", "%5C"), encoded.replace("Phone", "%50hone"),
            )) assertFails { diagnosticFile(root, path, "r") }
            for (mode in listOf("rw", "w", "rwt", "wa")) assertFails { diagnosticFile(root, encoded, mode) }
            val malformed = old.parent.resolve("environment.json")
            Files.write(malformed, byteArrayOf(0))
            assertFails { diagnosticFile(root, "/$token/environment.json", "r") }
            Files.delete(malformed)
            Files.delete(old)
            assertFails { diagnosticFile(root, encoded, "r") }
            Files.delete(old.parent)
            val empty = Files.createDirectory(root.resolve("e".repeat(32)))
            Files.setLastModifiedTime(empty, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 60_000))
            repeat(6) { stageShare(root, source) }
            assertTrue(Files.isDirectory(empty))
            assertEquals(5, Files.newDirectoryStream(root).use { entries -> entries.count { it != empty && Files.isDirectory(it) } })
            assertFails { stageShare(root, Files.createFile(root.resolve("other.zip"))) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun externalReceiptPairsOnlyWithRequestedRun() {
        val id = "a".repeat(32)
        assertFails { BenchmarkRun("../", "public", 60, 73, 6000) }
        assertFails { BenchmarkRun(id, "other", 60, 73, 6000) }
        assertFails { BenchmarkRun(id, "public", 360, 73, 6000) }
        assertFails { BenchmarkRun(id, "public", 60, 73, -1) }
        val run = BenchmarkRun(id, "public", 60, 73, 6000)
        val root = Files.createTempDirectory("receipt-")
        try {
            val input = Files.write(root.resolve("input.zip"), byteArrayOf(1, 2))
            run.publish(root, input)
            assertContentEquals(Files.readAllBytes(input), Files.readAllBytes(root.resolve("$id.zip")))
            assertTrue(String(Files.readAllBytes(root.resolve("$id.json"))).contains(id))
            assertFails { run.publish(root, input) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun singleFileReplayShareStagesIsolatedReadOnlyGrantAndRejectsTraversal() {
        val root = Files.createTempDirectory("replay-share-")
        try {
            val replays = Files.createDirectory(root.resolve("replays"))
            val source = Files.write(replays.resolve("战局 回放+01.rwrereplay"), byteArrayOf(9, 8, 7, 6))
            val staged = stageReplayShare(root, source)
            val token = staged.parent.fileName.toString()
            val stagedName = staged.fileName.toString()
            assertTrue(isReplayShareName(stagedName))
            assertEquals("战局 回放+01.rwrereplay", stagedName)
            assertEquals("MATCH_UPPER.rwrereplay", sanitizeReplayShareName("MATCH_UPPER.RWREREPLAY"))
            val encoded = "/$token/" + encodeDiagnosticPathSegment(stagedName)
            assertEquals(staged, diagnosticFile(root, encoded, "r"))
            assertContentEquals(byteArrayOf(9, 8, 7, 6), Files.readAllBytes(staged))
            assertFails { diagnosticFile(root, encoded, "rw") }
            assertFails { diagnosticFile(root, "/$token/../$stagedName", "r") }
            assertFails { stageReplayShare(root, Files.write(replays.resolve("bad.txt"), byteArrayOf(1))) }
            repeat(6) { stageReplayShare(root, source) }
            assertEquals(
                5,
                Files.newDirectoryStream(root).use { entries ->
                    entries.count { it != replays && Files.isDirectory(it) }
                },
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun singleFileCamSidecarShareSupportsChineseNameReadOnlyMimeAndRejectsTraversal() {
        val root = Files.createTempDirectory("cam-share-")
        try {
            val replays = Files.createDirectory(root.resolve("replays"))
            val payload = """{"formatVersion":1,"keyframes":[{"stepIndex":0,"worldId":"main","x":100.0,"y":200.0,"zoom":1.0,"transitionMode":"spline"}]}"""
                .toByteArray(Charsets.UTF_8)
            val source = Files.write(replays.resolve("双界决战 导播轨+01.CAM.JSON"), payload)
            val staged = stageCamSidecarShare(root, source)
            val token = staged.parent.fileName.toString()
            val stagedName = staged.fileName.toString()
            assertEquals("双界决战 导播轨+01.cam.json", stagedName)
            assertTrue(isCamSidecarShareName(stagedName))
            assertEquals("application/json", diagnosticMimeType(stagedName))
            assertEquals("application/octet-stream", diagnosticMimeType("match.rwrereplay"))

            val encodedSegment = encodeDiagnosticPathSegment(stagedName)
            val encodedPath = "/$token/$encodedSegment"
            // Receiver read-only resolution succeeds and reads exact bytes
            val resolved = diagnosticFile(root, encodedPath, "r")
            assertEquals(staged, resolved)
            assertContentEquals(payload, Files.readAllBytes(resolved))

            // 64-character CJK stem (585-char percent-encoded segment > 320) stages and resolves cleanly
            val longCjkSource = Files.write(replays.resolve("双".repeat(64) + ".cam.json"), payload)
            val longStaged = stageCamSidecarShare(root, longCjkSource)
            val longToken = longStaged.parent.fileName.toString()
            val longEncodedSeg = encodeDiagnosticPathSegment(longStaged.fileName.toString())
            assertTrue(longEncodedSeg.length > 500)
            assertEquals(longStaged, diagnosticFile(root, "/$longToken/$longEncodedSeg", "r"))

            // Reject write modes, wrong tokens, path traversal, overlong UTF-8, lowercase hex, unencoded space/+ or wrong suffix
            for (badMode in listOf("w", "rw", "wa", "rwt")) {
                assertFails { diagnosticFile(root, encodedPath, badMode) }
            }
            for (badPath in listOf(
                "/${"f".repeat(32)}/$encodedSegment",
                "/badtoken/$encodedSegment",
                "/$token/../$encodedSegment",
                "/$token/%2E%2E%2F$encodedSegment",
                "/$token/%C0%AF$encodedSegment",
                "/$token/$stagedName",
                encodedPath.replace("%20", "+"),
                encodedPath.replace("%2B", "%2b"),
                encodedPath.replace(".cam.json", "%2Ecam.json"),
            )) {
                assertFails("Expected rejection for $badPath") { diagnosticFile(root, badPath, "r") }
            }
            assertFails { stageCamSidecarShare(root, Files.write(replays.resolve("empty.cam.json"), byteArrayOf())) }
            assertFails { stageCamSidecarShare(root, Files.write(replays.resolve("wrong.json"), payload)) }

            // Rolling retention keeps latest 5 cam shares without evicting an existing replay share
            val replayShare = stageReplayShare(root, Files.write(replays.resolve("keep.rwrereplay"), byteArrayOf(1, 2, 3)))
            repeat(6) { stageCamSidecarShare(root, source) }
            assertTrue(Files.isRegularFile(replayShare), "Cam sidecar staging must not evict staged .rwrereplay grants")
            val camFolders = Files.newDirectoryStream(root).use { entries ->
                entries.count { dir ->
                    dir != replays && dir != replayShare.parent && Files.isDirectory(dir)
                }
            }
            assertEquals(5, camFolders)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun chineseReplayAndCamSidecarDualSharePreservesMatchingStemAndPairsInEmptyManagedLibrary() {
        val root = Files.createTempDirectory("dual-cjk-share-")
        try {
            val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
            val map = MapDefinition(
                widthTiles = 16,
                heightTiles = 16,
                tileWidth = 20,
                tileHeight = 20,
                tileSets = emptyList(),
                groundGids = IntArray(256) { 1 },
                blocking = BlockingGrid(16, 16, BooleanArray(256)),
                waterBlockingOverride = BlockingGrid(16, 16, BooleanArray(256) { true }),
                hoverBlockingOverride = BlockingGrid(16, 16, BooleanArray(256)),
                overCliffBlockingOverride = BlockingGrid(16, 16, BooleanArray(256)),
                overCliffWaterBlockingOverride = BlockingGrid(16, 16, BooleanArray(256)),
                mapProperties = mapOf("disableAi" to "true"),
            )
            val players = listOf(Player("p1", PlayerControl.AI, "1"), Player("p2", PlayerControl.AI, "2"))
            val spawns = listOf(
                UnitSpawn("u1", "p1", "c_tank", Position(60.0, 60.0), 0.0),
                UnitSpawn("u2", "p2", "c_tank", Position(260.0, 260.0), 180.0),
            )
            val scene = Scenario(
                scenarioId = "dual-cjk-share",
                map = map,
                unitDefinitions = pack.units,
                players = players,
                units = spawns,
                coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                movementContract = MovementContract(10.0, 10.0),
                combatContract = CombatContract(41012, -1, mapOf("u1" to 1L, "u2" to 2L), 20L),
                economyContract = EconomyContract(mapOf("p1" to 4_000L, "p2" to 4_000L)),
                maintenanceContract = MaintenanceContract(
                    MaintenanceContract.requiredBuildingTypeIds(pack.units).associateWith {
                        pack.units.getValue(it).construction?.price ?: pack.units.getValue(it).build?.price ?: 500L
                    },
                ),
            )
            val tape = OfflineSandboxHost(scene).use { host ->
                val rec = ReplayRecorder(host, ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, "a".repeat(64), "pack"), interval = 14_400)
                for (s in 0L..10L) {
                    host.advance(Step(s, 1.0, "sim-tick"), false)
                    rec.committed()
                }
                rec.snapshot()
            }
            val senderDir = Files.createDirectory(root.resolve("sender"))
            val providerRoot = Files.createDirectory(root.resolve("provider-diag"))
            val origReplayBytes = tape.encode()
            val senderReplay = Files.write(senderDir.resolve("决战.rwrereplay"), origReplayBytes)
            val track = ReplayDirectorTrack(
                keyframes = listOf(DirectorKeyframe(0L, "main", 120.0, 120.0, 1.2)),
            ).withReplayBinding(tape)
            val senderCam = ReplayDirectorTrack.saveSidecar(senderReplay, track)

            // Share both files via DiagnosticProvider and resolve them via canonical read-only grants
            val stagedReplay = stageReplayShare(providerRoot, senderReplay)
            val stagedCam = stageCamSidecarShare(providerRoot, senderCam)
            val resolvedReplay = diagnosticFile(
                providerRoot,
                "/${stagedReplay.parent.fileName}/${encodeDiagnosticPathSegment(stagedReplay.fileName.toString())}",
                "r",
            )
            val resolvedCam = diagnosticFile(
                providerRoot,
                "/${stagedCam.parent.fileName}/${encodeDiagnosticPathSegment(stagedCam.fileName.toString())}",
                "r",
            )
            assertEquals("决战.rwrereplay", resolvedReplay.fileName.toString())
            assertEquals("决战.cam.json", resolvedCam.fileName.toString())

            // Sequentially import both provider-delivered filenames into an empty receiver library
            val receiverLib = Files.createDirectory(root.resolve("receiver-lib"))
            val importer = ManagedFileImport(receiverLib, null, { error("unused") })
            val importedReplay = importer.receive(
                BootstrapScreen.ExternalDocument(resolvedReplay.fileName.toString(), { Files.newInputStream(resolvedReplay) }),
            )
            assertEquals(ManagedKind.REPLAY, importedReplay.kind)
            val importedCam = importer.receive(
                BootstrapScreen.ExternalDocument(resolvedCam.fileName.toString(), { Files.newInputStream(resolvedCam) }),
            )
            assertEquals(ManagedKind.REPLAY, importedCam.kind)
            assertEquals(ReplayArchive.sidecarCamPath(importedReplay.file), importedCam.file)
            assertContentEquals(origReplayBytes, Files.readAllBytes(importedReplay.file))
            assertEquals(track, ReplayDirectorTrack.loadSidecar(importedReplay.file))

            // Unified single 64-character stem cap across both sanitization AND validation/URI access (ASCII & CJK)
            val ascii64 = "a".repeat(64)
            val ascii65 = "a".repeat(65)
            val ascii80 = "a".repeat(80)
            val cjk64 = "战".repeat(64)
            val cjk65 = "战".repeat(65)
            val cjk80 = "战".repeat(80)

            assertTrue(isReplayShareName("$ascii64.rwrereplay"))
            assertTrue(isCamSidecarShareName("$ascii64.cam.json"))
            assertTrue(isReplayShareName("$cjk64.rwrereplay"))
            assertTrue(isCamSidecarShareName("$cjk64.cam.json"))

            for (overStem in listOf(ascii65, ascii80, cjk65, cjk80)) {
                assertFalse(isReplayShareName("$overStem.rwrereplay"), "Unsanitized ${overStem.length}-char replay stem must be rejected")
                assertFalse(isCamSidecarShareName("$overStem.cam.json"), "Unsanitized ${overStem.length}-char cam stem must be rejected")
                assertEquals(64, sanitizeReplayShareName("$overStem.rwrereplay").removeSuffix(".rwrereplay").length)
                assertEquals(64, sanitizeCamSidecarShareName("$overStem.cam.json").removeSuffix(".cam.json").length)
            }

            // Provider URI lookup accepts exact 64-char ASCII & CJK files, and hard-rejects unsanitized 65/80-char files even if present!
            val tokenDir = Files.createDirectory(providerRoot.resolve("0123456789abcdef0123456789abcdef"))
            for (okStem in listOf(ascii64, cjk64)) {
                val rFile = Files.write(tokenDir.resolve("$okStem.rwrereplay"), byteArrayOf(1, 2))
                val cFile = Files.write(tokenDir.resolve("$okStem.cam.json"), "{}".toByteArray())
                assertEquals(rFile, diagnosticFile(providerRoot, "/${tokenDir.fileName}/${encodeDiagnosticPathSegment(rFile.fileName.toString())}", "r"))
                assertEquals(cFile, diagnosticFile(providerRoot, "/${tokenDir.fileName}/${encodeDiagnosticPathSegment(cFile.fileName.toString())}", "r"))
            }
            for (badStem in listOf(ascii65, ascii80, cjk65, cjk80)) {
                val rFile = Files.write(tokenDir.resolve("$badStem.rwrereplay"), byteArrayOf(1, 2))
                val cFile = Files.write(tokenDir.resolve("$badStem.cam.json"), "{}".toByteArray())
                assertFailsWith<java.io.FileNotFoundException> {
                    diagnosticFile(providerRoot, "/${tokenDir.fileName}/${encodeDiagnosticPathSegment(rFile.fileName.toString())}", "r")
                }
                assertFailsWith<java.io.FileNotFoundException> {
                    diagnosticFile(providerRoot, "/${tokenDir.fileName}/${encodeDiagnosticPathSegment(cFile.fileName.toString())}", "r")
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
