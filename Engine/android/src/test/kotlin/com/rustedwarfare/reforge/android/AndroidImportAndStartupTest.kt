package com.rustedwarfare.reforge.android

import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class AndroidImportAndStartupTest {
    @Test fun stampSkipsEveryAssetAndFailureDoesNotCommitTheNextStamp() {
        val temp = Files.createTempDirectory("stamp")
        try {
            val path = temp.toRealPath().resolve("owned")
            var reads = 0
            val payload = SandboxAssetFiles.paths().associateWith { it.toByteArray() }
            repeat(2) { SandboxAssets.install(path, "apk1") { reads++; payload } }
            assertEquals(1, reads)
            assertFails { SandboxAssets.install(path, "apk2") { error("cancel") } }
            val name = payload.keys.first()
            val file = path.resolve(name)
            val changed = payload + (name to byteArrayOf(1, 2, 3))
            assertContentEquals(payload.getValue(name), Files.readAllBytes(file))
            SandboxAssets.install(path, "apk2") { reads++; changed }
            assertContentEquals(changed.getValue(name), Files.readAllBytes(file))
            Files.write(file, byteArrayOf(99))
            assertFails { SandboxAssets.install(path, "apk3") { payload } }
            assertContentEquals(byteArrayOf(99), Files.readAllBytes(file))
            assertEquals(2, reads)
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test fun noMainThreadWaitAndNoLatePublicationAfterActivityExit() {
        val caller = Thread.currentThread()
        val entered = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val released = CountDownLatch(1)
        val job = LaunchPreparation({
            assertNotSame(caller, Thread.currentThread())
            entered.countDown()
            try {
                stopped.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                stopped.countDown()
            }
            "old"
        }, { released.countDown() })
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertNull(job.poll())
        job.close()
        assertTrue(stopped.await(2, TimeUnit.SECONDS))
        assertTrue(released.await(2, TimeUnit.SECONDS))
        assertNull(job.poll())
    }

    @Test fun importedVisualsCanBeEnabledAndRestoredWithTheSameIdentity() {
        val temp = Files.createTempDirectory("mobile-pack").toRealPath()
        try {
            val store = com.rustedwarfare.reforge.client.UserSettingsStore(temp.resolve("settings.json"))
            fun backend() = AndroidVisualAssetSettings(store, temp.resolve("cache"))
            val assets = backend()
            val pack = Files.createDirectories(temp.resolve("resourcepacks/import-1"))
            val png = Files.readAllBytes(Paths.get(System.getProperty("public.fixtures.dir")).resolve("three-format-tanks/ini/units/tank.png"))
            val dims = com.rustedwarfare.reforge.core.content.PngImages.inspect(png)
            Files.write(pack.resolve("icon.png"), png)
            Files.write(pack.resolve("pack.json"), """{"formatVersion":1,"requiresResourceFormat":1,"id":"sample:scout","name":"Scout","description":"Test","icon":"sample:icon"}""".toByteArray())
            Files.write(pack.resolve("images.json"), """{"formatVersion":1,"images":{"sample:icon":{"file":"icon.png","frameWidth":${dims.width},"frameHeight":${dims.height},"totalFrames":1}}}""".toByteArray())
            val entry = assets.checkImagePack(pack).catalogEntry
            val packs = com.rustedwarfare.reforge.client.assets.ResourcePackSelection(listOf(entry), listOf(entry.id))
            val prepared = assets.prepare(assets.initialSelection.copy(packs = packs))
            assertEquals(entry.id, assertNotNull(prepared.resolvedImages).layers.first().metadata.id.value)
            assets.applyPrepared(prepared)
            assertEquals(packs, assets.loadSavedSelection().packs)
            assertEquals(packs, backend().initialSelection.packs)
            Files.write(pack.resolve("icon.png"), byteArrayOf(1))
            assertFails { prepared.verifyForPublication() }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test fun manifestRoutesContentAndSafOpensLazily() {
        val root = listOf(Paths.get("src/main"), Paths.get("android/src/main"), Paths.get("Engine/android/src/main"))
            .first { Files.exists(it.resolve("AndroidManifest.xml")) }
        val xml = String(Files.readAllBytes(root.resolve("AndroidManifest.xml")))
        assertFalse(xml.contains("MANAGE_EXTERNAL_STORAGE"))
        // Exercise each filter as a unit. Android SIMPLE_GLOB stops .* at the first literal dot.
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(xml.byteInputStream())
        fun routes(scheme: String, path: String, mime: String?): Boolean {
            val filters = doc.getElementsByTagName("intent-filter")
            return (0 until filters.length).any { index ->
                val filter = filters.item(index) as org.w3c.dom.Element
                fun values(tag: String, field: String): List<String> {
                    val nodes = filter.getElementsByTagName(tag)
                    return (0 until nodes.length).map { (nodes.item(it) as org.w3c.dom.Element).getAttribute("android:$field") }
                        .filter { it.isNotEmpty() }
                }
                val types = values("data", "mimeType")
                val patterns = values("data", "pathPattern")
                val typeMatch = if (mime == null) types.isEmpty() else mime in types || "*/*" in types
                val pathMatch = patterns.isEmpty() || patterns.any { pattern ->
                    val literalDot = """.*\\."""
                    val suffix = pattern.substringAfterLast(literalDot)
                    path.count { it == '.' } == pattern.split(literalDot).size - 1 && path.endsWith(".$suffix")
                }
                "android.intent.action.VIEW" in values("action", "name") &&
                    "android.intent.category.DEFAULT" in values("category", "name") &&
                    scheme in values("data", "scheme") && typeMatch && pathMatch
            }
        }
        assertTrue(routes("content", "/document/948", "application/zip"))
        assertTrue(routes("content", "/document/949", "application/x-rwmap"))
        assertTrue(routes("content", "/file/82", "application/octet-stream"))
        assertFalse(routes("file", "/foo.zip", "application/zip"))
        assertFalse(routes("file", "/foo.map", "application/x-rwmap"))
        assertFalse(routes("content", "/wall.png", "image/png"))
        assertFalse(routes("content", "/wall.zip.jpg", "image/jpeg"))
        assertTrue(xml.contains("""android:scheme="content""""))
        assertTrue(xml.contains("android.intent.category.DEFAULT"))
        for (suffix in listOf("rwmod", "zip", "tmx", "map", "rwrereplay")) {
            assertTrue(routes("content", "/packs/test.$suffix", null))
            assertTrue(routes("content", "/packs/test.2.0.$suffix", "application/x-extra"))
            var opened = false
            val document = documentStream("content", { "test.$suffix" }, {
                opened = true
                byteArrayOf(4).inputStream()
            })
            assertFalse(opened)
            assertEquals(4, document.open().use { it.read() })
            assertTrue(opened)
        }
        var camOpened = false
        val camDoc = documentStream("content", { "match.cam.json" }, {
            camOpened = true
            "{}".toByteArray().inputStream()
        })
        assertFalse(camOpened)
        assertEquals("{}", String(camDoc.open().use { it.readBytes() }))
        assertTrue(camOpened)
        assertFails { documentStream("content", { "plain.json" }, { error("never") }) }
        assertFails { documentStream("content", { "text.txt" }, { error("never") }) }
        assertFails { documentStream("file", { "fake.zip" }, { error("never") }) }
        val launcher = String(Files.readAllBytes(root.resolve("kotlin/com/rustedwarfare/reforge/android/AndroidLauncher.kt")))
        for (token in listOf("ACTION_OPEN_DOCUMENT", "onNewIntent", "ACTION_VIEW", "openInputStream", "CATEGORY_OPENABLE")) {
            assertTrue(token in launcher, token)
        }
    }
}
