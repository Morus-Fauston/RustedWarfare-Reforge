package com.rustedwarfare.reforge.core.content

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class ModArchiveTest {
    private fun archive(root: Path, name: String, count: Int): ByteBuffer {
        val file = root.resolve("fleet.rwmod")
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry(name))
            zip.write("[mod]\ntitle: Fleet".toByteArray())
            zip.closeEntry()
            if (count > 0) {
                zip.putNextEntry(ZipEntry("scout.ini"))
                zip.write("[core]\nname: scout\nmaxHp: 200\nmass: 250\nradius: 6\n[graphics]\nimage: hull.jpg".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("hull.jpg"))
                val image = java.awt.image.BufferedImage(12, 10, java.awt.image.BufferedImage.TYPE_INT_RGB)
                check(javax.imageio.ImageIO.write(image, "jpg", zip))
                zip.closeEntry()
            }
            repeat(count) {
                zip.putNextEntry(ZipEntry("d/$it"))
                zip.closeEntry()
            }
        }
        return ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun extract(root: Path, bytes: ByteBuffer): Path {
        val file = Files.write(root.resolve("fleet.rwmod"), bytes.array())
        return ManagedArchive.extract(file, Files.createTempDirectory(root, "stage"))
    }

    private fun central(bytes: ByteBuffer) = bytes.getInt(bytes.limit() - 6)

    @Test fun directoryDefinesPayloadAndAllowsLargePacks() {
        val root = Files.createTempDirectory("fleet").toRealPath()
        try {
            val bytes = archive(root, "mod-info.txt/", 4096)
            bytes.putShort(8, 0).putInt(14, 42).putLong(18, 0).putInt(central(bytes) + 16, 42)
            val manifest = extract(root, bytes)
            assertEquals("[mod]\ntitle: Fleet", String(Files.readAllBytes(manifest)))
            assertTrue(Files.isRegularFile(manifest.parent.resolve("d/4095")))
            assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(manifest))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun refusesUnsafePathsOversizedOrCorruptPayloads() {
        val root = Files.createTempDirectory("fleet").toRealPath()
        try {
            for (name in listOf("../mod-info.txt", "/mod-info.txt", "C:/mod-info.txt", "NUL/mod-info.txt",
                "bad\u0001/mod-info.txt", "COM1.txt/mod-info.txt")) {
                val bytes = archive(root, name, 0)
                assertFails { extract(root, bytes) }
            }
            val good = archive(root, "mod-info.txt", 0)
            fun reject(change: (ByteBuffer, Int) -> Unit) {
                val bytes = ByteBuffer.wrap(good.array().clone()).order(ByteOrder.LITTLE_ENDIAN)
                change(bytes, central(bytes))
                assertFails { extract(root, bytes) }
            }
            reject { b, c -> b.putShort(c + 40, 0xa000.toShort()) }
            reject { b, c -> b.putInt(c + 24, 512 * 1024 * 1024 + 1) }
            reject { b, c -> b.putInt(c + 24, 1) }
            reject { b, c -> b.putInt(c + 24, 50) }
            reject { b, _ -> b.put(42, 7) }
            reject { b, _ -> b.putShort(b.limit() - 12, 16385).putShort(b.limit() - 14, 16385) }
            assertFails { extract(root, ByteBuffer.wrap(good.array().copyOf(good.limit() - 10))) }
            val zip = Files.write(root.resolve("strict.zip"), good.array())
            assertFails { ManagedArchive.extract(zip, Files.createTempDirectory(root, "strict")) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun nativeManifestLoadsJpegAndDistinguishesCosmeticsFromUnknownGameplay() {
        val root = Files.createTempDirectory("fleet").toRealPath()
        try {
            val file = root.resolve("scout.ini")
            val jpg = root.resolve("scout.jpg")
            val image = java.awt.image.BufferedImage(18, 11, java.awt.image.BufferedImage.TYPE_INT_RGB)
            check(javax.imageio.ImageIO.write(image, "jpg", jpg.toFile()))
            val bytes = Files.readAllBytes(jpg)
            val unit = "[core]\nname: scout\nmaxHp: 200\nradius: 6\nmass: 250\nisPickableStartingUnit: true\n" +
                "startFalling: true\n[graphics]\nimage: scout.jpg\n"
            Files.write(file, unit.toByteArray())
            fun audit() = ContentLoader.diagnoseContentPacks(listOf(root))
            assertNotNull(audit().content, audit().issues.toString())
            Files.write(root.resolve("mod-info.txt"), "[mod]\ntitle: Fleet\nthumbnail: scout.jpg".toByteArray())
            val clean = audit()
            assertEquals("Fleet", assertNotNull(clean.content).packages.single().name)
            assertTrue(clean.issues.isEmpty())
            assertEquals(PngImageDimensions(18, 11), PngImages.inspect(bytes))
            assertFails { PngImages.inspect(bytes.copyOf(bytes.size - 3)) }
            fun marker(code: Int) = (0 until bytes.lastIndex).first {
                bytes[it].toInt() == -1 && (bytes[it + 1].toInt() and 255) == code
            }
            val badSampling = bytes.clone()
            badSampling[marker(0xc0) + 11] = 0
            assertFails { PngImages.inspect(badSampling) }
            val scan = marker(0xda) + 2
            val data = scan + ByteBuffer.wrap(bytes).getShort(scan)
            assertFails { PngImages.inspect(bytes.copyOf(data) + byteArrayOf(-1, -39)) }
            Files.write(file, (unit + "showEnergyBar: false\n[comment_notes]\nlabel: hint").toByteArray())
            val amber = audit()
            assertEquals(listOf(10, 12), amber.issues.map { it.line })
            assertEquals(listOf("showEnergyBar", "label"), amber.issues.map { it.field })
            assertEquals(assertNotNull(amber.content).fingerprint, assertNotNull(audit().content).fingerprint)
            val template = root.resolve("all-units.template")
            Files.write(file, unit.replace("mass: 250\n", "").toByteArray())
            Files.write(template, "[core]\nmass: 250\n[action_alpha]\nsetUnitStats: hp=5".toByteArray())
            assertNotNull(audit().content)
            Files.write(template, "[core]\nmass: 250\n[action_alpha]\nsetUnitStatsUnknown: hp=5".toByteArray())
            val denied = audit()
            assertNull(denied.content)
            assertTrue(denied.issues.any { it.file == "all-units.template" && it.severity == PackSeverity.ERROR })
            Files.write(template, "[core]\nmass: 250".toByteArray())
            assertNotNull(audit().content)
            Files.write(file, (unit + "[action_alpha]\nsetUnitStats: hp=5").toByteArray())
            assertNotNull(audit().content)
            for (bad in listOf("[action_alpha]\nsetUnitStatsUnknown: hp=5", "[action_alpha]\nsetUnitStats: bogus=5", "[broken", "damageX: 5", "@copyFromSection: absent")) {
                Files.write(file, (unit + bad).toByteArray())
                assertNull(audit().content)
                assertTrue(audit().issues.any { it.severity == PackSeverity.ERROR })
                assertIs<ContentResult.Failure>(ContentLoader.loadContentPack(root))
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
