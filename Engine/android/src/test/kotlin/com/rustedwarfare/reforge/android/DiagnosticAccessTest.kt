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
}
