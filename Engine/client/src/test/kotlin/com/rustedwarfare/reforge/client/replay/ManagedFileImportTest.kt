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
