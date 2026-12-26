package com.rustedwarfare.reforge.android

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
            assertEquals("MATCH_UPPER.rwrereplay", sanitizeReplayShareName("MATCH_UPPER.RWREREPLAY"))
            val encoded = "/$token/" + stagedName.replace(" ", "%20").replace("+", "%2B")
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
}
