package com.rustedwarfare.reforge.client.replay
import com.rustedwarfare.reforge.client.BootstrapScreen.ExternalDocument

import com.rustedwarfare.reforge.client.assets.*
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class ManagedFileImportTest {
    @TempDir lateinit var temp: Path
    private val fixtures get() = Paths.get(System.getProperty("public.fixtures.dir"))
    private val png get() = Files.readAllBytes(fixtures.resolve("three-format-tanks/ini/units/tank.png"))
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

    @Test fun hazardApprovalIsBoundToStagingAndTranspiledMap() {
        val original = requireNotNull(javaClass.getResourceAsStream("/maps/skirmish/river_crossing.tmx")).use { it.readBytes() }
        val effect = """<objectgroup name="triggers">
            <object id="899" name="spam" type="teamTags" x="10" y="10" width="20" height="20"><properties>
            <property name="team" value="0"/><property name="delay" value="1s"/>
            <property name="addTeamTags" value="${"abc,".repeat(12288)}"/>
            </properties></object></objectgroup>"""
        val tmx = String(original).replace("</map>", "$effect</map>").toByteArray()
        val source = temp.resolve("legacy.tmx")
        Files.write(source, tmx)
        val zip = temp.resolve("legacy.map")
        com.rustedwarfare.reforge.core.content.MapPackageTranspiler.transpile(
            source, zip, com.rustedwarfare.reforge.core.content.MapPackageOutputFormat.ZIP,
            com.rustedwarfare.reforge.core.content.MapTranspileOptions(packageId = "test:hazard", title = "Storm",
                tilesetFallbackRoots = listOf(TilesetAtlasResolver.placeholderTilesetDir()),
            ),
        )
        for ((name, data) in listOf("risk.tmx" to tmx, "risk.map" to Files.readAllBytes(zip))) {
            val root = Files.createDirectory(temp.resolve("store-$name"))
            fun staged() = Files.newDirectoryStream(root, ".incoming-*").use { it.toList() }
            var prompted = 0
            var allowed = false
            val importer = ManagedFileImport(root, null, ::readManagedResources, confirmHazards = { hazards ->
                prompted++
                assertFalse(Files.exists(root.resolve("maps")))
                assertTrue(Files.isDirectory(staged().single()))
                assertEquals("BUDGET", hazards.single().kind.name)
                assertTrue(hazards.single().chain.any { it.file == "scripts/effects.rwcmd" && it.line > 1 })
                allowed
            })
            val document = ExternalDocument(name, { data.inputStream() })
            assertFailsWith<ImportCancelled> { importer.receive(document) }
            assertEquals(1, prompted)
            assertTrue(staged().isEmpty())
            assertFalse(Files.exists(root.resolve("maps")))
            val swap = ManagedFileImport(root, null, ::readManagedResources, confirmHazards = {
                Files.write(staged().single().resolve("payload").resolve(name), byteArrayOf(0))
                true
            })
            assertFailsWith<IllegalArgumentException> { swap.receive(document) }
            assertTrue(staged().isEmpty())
            assertFalse(Files.exists(root.resolve("maps")))
            allowed = true
            val result = importer.receive(document)
            assertEquals(2, prompted)
            assertTrue(staged().isEmpty())
            assertContentEquals(data, Files.readAllBytes(result.file))
            val entry = com.rustedwarfare.reforge.client.outgame.OutGameMapCatalog.entryFromCustomTmx(
                result.file, "Storm", checkNotNull(result.map),
            )
            assertEquals("BUDGET", entry.hazards.single().kind.name)
        }
    }

    @Test fun nativeSpriteTrailerOnBoundImageSurvivesClientComposition() {
        val sprite = png + "|1|10|2|i1\u0002n1w12h10sprite\u000e".toByteArray()
        val files = mapOf(
            "mod-info.txt" to "[mod]\ntitle: Foxtrot".toByteArray(),
            "fox.ini" to "[core]\nname: fox\nmaxHp: 180\nradius: 8\nmass: 250\n[graphics]\nimage: fox.png".toByteArray(),
            "fox.png" to sprite,
        )
        assertFails { com.rustedwarfare.reforge.core.content.PngImages.inspect(sprite) }
        val incomplete = png.copyOf(png.size - 1)
        assertFails { receive("invalid.rwmod",archive(files + ("fox.png" to incomplete))) }
        val annotated = png + "bad".toByteArray()
        val extra = receive("annotated.rwmod",archive(files + ("fox.png" to annotated)))
        val diagnostics = com.rustedwarfare.reforge.core.content.ContentLoader.diagnoseContentPacks(listOf(extra.file))
        assertEquals(com.rustedwarfare.reforge.core.content.PackCompatibility.PLAYABLE_DEGRADED,diagnostics.compatibility)
        val note = diagnostics.issues.single()
        assertEquals(com.rustedwarfare.reforge.core.content.PackSeverity.WARNING,note.severity)
        assertEquals("fox.png",note.file)
        assertEquals("Ignored 3 bytes after PNG IEND",note.reason)
        assertContentEquals(annotated,Files.readAllBytes(extra.file.parent.resolve("fox.png")))
        val entry = receive("fox.rwmod", archive(files))
        val report = com.rustedwarfare.reforge.core.content.ContentLoader.diagnoseContentPacks(listOf(entry.file))
        val choice = ContentPackChoice(assertNotNull(report.content), "fox")
        val empty = PreparedVisualAssets(VisualAssetSelection(), "test", "test", emptyMap(), emptyMap())
        val prepared = BundledVisualPipeline.composeBaseLayer(empty, choice)
        val foxBody = prepared.base.resourcePack.unitBindings.getValue("fox").body
        val images = prepared.baseImages.images
        assertTrue(prepared.builtinImages.images.isNotEmpty())
        assertEquals(prepared.builtinImages.images, images - foxBody)
        assertEquals(entry.file.parent.resolve("fox.png"), images.getValue(foxBody).path)
        prepared.base.verifyForPublication()
        val resolved = empty.withResourceImages(ResourceImageComposer.compose(prepared.builtinImages, emptyList()))
        val rebound = ContentPackChoice.visuals(resolved, choice)
        assertTrue(rebound.isBoundTo(choice))
        rebound.verifyForPublication()
    }

    @Test fun importsBothPackKindsAndNeverMutatesTheLastGoodCopy() {
        val content = fixtures.resolve("authored-roles/package")
        val good = archive(Files.walk(content).use { files ->
            files.iterator().asSequence().filter { Files.isRegularFile(it) }.associate {
                "example/" + content.relativize(it).toString().replace('\\', '/') to Files.readAllBytes(it)
            }
        })
        val pack = receive("example.rwmod", good)
        assertEquals("mods", pack.kind.folder)
        val manifest = Files.readAllBytes(pack.file)
        val dimensions = com.rustedwarfare.reforge.core.content.PngImages.inspect(png)
        val resource = mapOf(
            "pack.json" to """{"formatVersion":1,"requiresResourceFormat":1,"id":"amber:scouts","name":"Amber","description":"Scout","icon":"amber:tank"}""".toByteArray(),
            "images.json" to """{"formatVersion":1,"images":{"amber:tank":{"file":"icon.png","frameWidth":${dimensions.width},"frameHeight":${dimensions.height},"totalFrames":1}}}""".toByteArray(),
            "icon.png" to png,
        )
        var published = 0
        fun importVisual(known: Set<String>) = ManagedFileImport(
            temp, null, { published++; readManagedResources(it) }, resourceIds = known, inspectResource = ::readManagedResources,
        ).receive(ExternalDocument("scout.zip", { archive(resource).inputStream() }))
        val visual = importVisual(emptySet())
        assertFailsWith<DuplicatePack> { importVisual(setOf("amber:scouts")) }
        assertEquals(1, published)
        assertEquals("resourcepacks", visual.kind.folder)
        assertEquals("amber:scouts", assertNotNull(visual.resource).catalogEntry.id)
        for (bad in listOf(good.copyOf(good.size - 2), archive(resource - "icon.png"), archive(resource + ("../bad" to png)))) {
            assertFails { receive("example.rwmod", bad) }
        }
        assertContentEquals(manifest, Files.readAllBytes(pack.file))
        assertEquals(1, Files.newDirectoryStream(temp.resolve("mods")).use { it.count() })
        assertEquals(1, Files.newDirectoryStream(temp.resolve("resourcepacks")).use { it.count() })
        assertClean()
    }

    @Test fun companionAndMapCommitTogetherAndInvalidInputsLeaveNoStagingTree() {
        val data = requireNotNull(javaClass.getResourceAsStream("/maps/skirmish/river_crossing.tmx")).use { it.readBytes() }
        val map = receive("Delta.tmx", data, png)
        assertEquals("maps", map.kind.folder)
        assertContentEquals(png, Files.readAllBytes(map.file.resolveSibling("Delta_map.png")))
        assertNotNull(map.map)
        assertFails { receive("Delta.tmx", data, data) }
        for (name in listOf("bad.tmx", "bad.rwrereplay", "../bad.tmx", "bad.jpg")) assertFails { receive(name, png) }
        assertEquals(1, Files.newDirectoryStream(temp.resolve("maps")).use { it.count() })
        assertClean()
    }

    @Test fun importsValidMapPackagesAndRejectsCorruptOversizedAndDuplicateMapPackages() {
        val builtIn = TilesetAtlasResolver.builtInSkirmishMaps().first()
        val roots = listOf(TilesetAtlasResolver.placeholderTilesetDir())
        val work = Files.createTempDirectory(temp, "src-map-")
        val validMap = work.resolve("Frontier.map")
        com.rustedwarfare.reforge.core.content.MapPackageTranspiler.transpile(
            sourcePath = builtIn.path,
            outputPath = validMap,
            format = com.rustedwarfare.reforge.core.content.MapPackageOutputFormat.ZIP,
            options = com.rustedwarfare.reforge.core.content.MapTranspileOptions(
                packageId = "owned:frontier",
                title = "Frontier",
                tilesetFallbackRoots = roots,
            ),
        )
        val validBytes = Files.readAllBytes(validMap)
        val imported = receive("Frontier.map", validBytes)
        assertEquals("maps", imported.kind.folder)
        assertEquals("owned:frontier", imported.id)
        assertNotNull(imported.map)
        assertTrue(managedFiles(temp.resolve("maps"), ".tmx", ".map").contains(imported.file))

        // Back-to-back duplicate .map import WITHOUT caller-supplied mapIds MUST still be rejected by library scan!
        assertFailsWith<DuplicatePack> {
            receive("FrontierCopy.map", validBytes)
        }
        assertEquals(1, Files.newDirectoryStream(temp.resolve("maps")).use { it.count() })

        // .zip archive containing map.json is also routed as ManagedKind.MAP
        val zipMap = work.resolve("ZipFrontier.map")
        com.rustedwarfare.reforge.core.content.MapPackageTranspiler.transpile(
            sourcePath = builtIn.path,
            outputPath = zipMap,
            format = com.rustedwarfare.reforge.core.content.MapPackageOutputFormat.ZIP,
            options = com.rustedwarfare.reforge.core.content.MapTranspileOptions(
                packageId = "owned:zip_frontier",
                title = "Zip Frontier",
                tilesetFallbackRoots = roots,
            ),
        )
        val importedFromZip = receive("ZipFrontier.zip", Files.readAllBytes(zipMap))
        assertEquals(ManagedKind.MAP, importedFromZip.kind)
        assertEquals("owned:zip_frontier", importedFromZip.id)

        // Malformed / path-traversal / corrupted tiles.bin .map archives are atomically rejected
        val traversalMap = archive(mapOf("map.json" to "{}".toByteArray(), "../evil.txt" to "x".toByteArray()))
        val corruptTilesMap = archive(
            mapOf(
                "map.json" to """{"formatVersion":1,"id":"bad:t","title":"Bad","defaultWorld":"main","worlds":[{"id":"main","width":4,"height":4,"tilesFile":"worlds/main/tiles.bin"}]}""".toByteArray(),
                "worlds/main/tiles.bin" to byteArrayOf(0, 1, 2, 3),
            ),
        )

        // Isolate oversized preview.png (>1024px) on top of an otherwise 100% VALID transpiled .map package!
        val validEntries = linkedMapOf<String, ByteArray>()
        java.util.zip.ZipInputStream(validBytes.inputStream()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                validEntries[e.name] = zis.readBytes()
                zis.closeEntry()
            }
        }
        val hugePreviewPng = ByteArrayOutputStream().use { baos ->
            java.io.DataOutputStream(baos).use { out ->
                out.writeLong(0x89504E470D0A1A0AuL.toLong())
                out.writeInt(13)
                out.writeInt(0x49484452)
                out.writeInt(2048)
                out.writeInt(2048)
                out.writeByte(8); out.writeByte(6); out.writeByte(0); out.writeByte(0); out.writeByte(0)
            }
            baos.toByteArray()
        }
        val oversizedPreviewMap = archive(
            validEntries + ("map.json" to String(validEntries.getValue("map.json"), Charsets.UTF_8)
                .replace("\"owned:frontier\"", "\"owned:huge_preview\"")
                .toByteArray(Charsets.UTF_8)) + ("preview.png" to hugePreviewPng),
        )
        val previewErr = assertFails { receive("OversizedPreview.map", oversizedPreviewMap) }
        assertTrue(previewErr.message.orEmpty().contains("1024") || previewErr.message.orEmpty().contains("preview"), previewErr.message)

        // Over-quota negative cases: >2048 entries (.map & .zip) and >64 MiB decompressed zip bomb (.map)
        val tooManyEntries = LinkedHashMap<String, ByteArray>(2050).apply {
            put("map.json", validEntries.getValue("map.json"))
            for (i in 1..2048) put("extra/f$i.txt", byteArrayOf(1))
        }
        val tooManyArchive = archive(tooManyEntries)
        assertFails { receive("TooMany.map", tooManyArchive) }
        assertFails { receive("TooMany.zip", tooManyArchive) }

        val bombBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zip ->
                zip.putNextEntry(ZipEntry("map.json"))
                zip.write(validEntries.getValue("map.json"))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("worlds/bomb.bin"))
                val zeros = ByteArray(1024 * 1024)
                repeat(65) { zip.write(zeros) } // 65 MiB uncompressed (> 64 MiB .map quota)
                zip.closeEntry()
            }
            baos.toByteArray()
        }
        assertFails { receive("Bomb.map", bombBytes) }

        for (bad in listOf(traversalMap, corruptTilesMap, byteArrayOf(1, 2, 3))) {
            assertFails { receive("Broken.map", bad) }
        }
        assertEquals(2, Files.newDirectoryStream(temp.resolve("maps")).use { it.count() })
        assertClean()
    }

    @Test fun interruptedStreamAndLinkedLibraryCannotPublish() {
        val broken = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("read failed")
        }
        val importer = ManagedFileImport(temp, null, ::readManagedResources)
        assertFails { importer.receive(ExternalDocument("bad.rwmod", { broken })) }
        assertClean()
        val outside = Files.createDirectory(temp.resolve("outside"))
        val maps = temp.resolve("maps")
        if (runCatching { Files.createSymbolicLink(maps, outside) }.isSuccess) {
            val data = requireNotNull(javaClass.getResourceAsStream("/maps/skirmish/river_crossing.tmx")).use { it.readBytes() }
            assertFails { receive("Delta.tmx", data) }
            assertTrue(Files.newDirectoryStream(outside).use { it.none() })
            assertClean()
        }
    }

    private fun assertClean() {
        assertTrue(Files.newDirectoryStream(temp).use { roots -> roots.none { it.fileName.toString().startsWith(".incoming-") } })
    }
}
