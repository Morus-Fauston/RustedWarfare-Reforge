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

    @Test fun zeroedLocalHeaderStillNeedsIntactPayloadAndExactBounds() {
        val root = Files.createTempDirectory("archive").toRealPath()
        try {
            val bytes = archive(root, "mod-info.txt", 0)
            val end = central(bytes)
            val compressed = bytes.getInt(end + 20)
            val payload = 30 + bytes.getShort(26) + bytes.getShort(28)
            java.util.Arrays.fill(bytes.array(), 0, payload, 0.toByte())
            assertEquals("[mod]\ntitle: Fleet", Files.readString(extract(root, bytes)))
            java.util.Arrays.fill(bytes.array(), payload, payload + compressed, 0.toByte())
            assertFails { extract(root, bytes) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun editorAndDecorationHintsAreTypedAndDiagnosedOnlyInTheirOwnSections() {
        val dir = Files.createTempDirectory("archive").toRealPath()
        try {
            val manifest = extract(dir, archive(dir, "mod-info.txt", 1))
            val path = manifest.parent.resolve("scout.ini")
            val source = Files.readString(path).replace("name:", "showInEditor: false\nname:") +
                "\nshowQueueBar: false\n[effect_flash]\nlife: 12\npriority: high\natmospheric: true\ndirOffsetRandom: 90"
            fun report(data: String): PackReport {
                Files.writeString(path, data)
                return ContentLoader.diagnoseContentPacks(listOf(manifest))
            }
            val amber = report(source)
            assertEquals(PackCompatibility.PLAYABLE_DEGRADED, amber.compatibility, amber.issues.toString())
            assertEquals(setOf("showInEditor", "showQueueBar", "priority", "atmospheric"),
                amber.issues.map { it.field }.toSet())
            val scout = assertNotNull(amber.content).packages.single().units.getValue("scout")
            val flash = assertNotNull(scout.visuals).effects.getValue("flash")
            assertEquals(mapOf("dirOffsetRandom" to 90f), assertNotNull(flash.sequence).jitter)
            for (bad in listOf("showInEditor: 1", "showQueueBar: later", "priority: unknown", "atmospheric: 0",
                "dirOffsetRandom: NaN", "dirOffsetRandom: 1e999")) {
                val change = source.replace(Regex(bad.substringBefore(':') + ": .*"), bad)
                assertNull(report(change).content, bad)
            }
            assertNull(report(source + "\n[projectile_main]\ndirectDamage: 10\npriority: high").content)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun nativeRootResolvesTemplatesAndSpritesWithoutLeavingTheManagedTree() {
        val dir = Files.createTempDirectory("archive").toRealPath()
        try {
            val root = Files.createDirectory(dir.resolve("root"))
            val sub = Files.createDirectory(root.resolve("units"))
            val sprite = root.resolve("icon.png")
            val image = java.awt.image.BufferedImage(12, 10, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            check(javax.imageio.ImageIO.write(image, "png", sprite.toFile()))
            Files.writeString(root.resolve("base.template"), "[core]\nmass: 90\nmaxHp: 80\nradius: 6")
            val unit = sub.resolve("unit.ini")
            fun audit(parent: String, body: String) = run {
                Files.writeString(unit, "[core]\nname: lance\ncopyFrom: $parent\n[graphics]\nimage: $body")
                ContentLoader.diagnoseContentPacks(listOf(root))
            }
            val report = audit("ROOT:base.template", "ROOT:/icon.png")
            val pack = assertNotNull(report.content, report.issues.toString()).packages.single()
            assertEquals(sprite, pack.units.getValue("lance").imagePath)
            assertEquals(6.0, pack.units.getValue("lance").radius)
            Files.copy(root.resolve("base.template"), sub.resolve("base.template"))
            assertNotNull(audit("ROOT:units\\base.template", "ROOT:\\icon.png").content)
            Files.copy(sprite, dir.resolve("icon.png"))
            Files.copy(root.resolve("base.template"), dir.resolve("base.template"))
            assertNotNull(audit("ROOT://base.template", "ROOT://icon.png").content)
            for (invalid in listOf("ROOT:../", "ROOT://../", "ROOT:///", "ROOT:C:/", "ROOT:\\\\", "ROOT:\\..\\", "CORE:")) {
                assertNull(audit(invalid + "base.template", "ROOT:icon.png").content)
                assertNull(audit("ROOT:/base.template", invalid + "icon.png").content)
            }
            assertNull(audit("ROOT:units/unit.ini", "ROOT:icon.png").content)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun nativeImagesUseTheValidatedEncodingAndBoundedSpriteMetadata() {
        val dir = Files.createTempDirectory("archive").toRealPath()
        try {
            val manifest = extract(dir, archive(dir, "mod-info.txt", 1))
            val png = manifest.parent.resolve("icon.png")
            Files.copy(manifest.parent.resolve("hull.jpg"), png)
            fun audit() = ContentLoader.diagnoseContentPacks(listOf(manifest))
            assertNotNull(audit().content)
            val image = java.awt.image.BufferedImage(12, 10, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            check(javax.imageio.ImageIO.write(image, "png", png.toFile()))
            val base = Files.readAllBytes(png)
            Files.write(png, base + "|1|10|2|i1\u0002n1w12h10sprite\u000e".toByteArray())
            assertNotNull(audit().content)
            Files.write(png, base + "bad".toByteArray())
            assertNotNull(audit().content)
            Files.writeString(manifest.parent.resolve("scout.ini"), Files.readString(manifest.parent.resolve("scout.ini")).replace("hull.jpg", "icon.png"))
            assertEquals(PackCompatibility.PLAYABLE_DEGRADED, audit().compatibility)
            Files.write(png, base.copyOf(base.size - 1))
            assertNull(audit().content)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun emptyStoredFolderCanDeclareAnAbsentDeflateMarkerOnlyAtNextHeader() {
        val dir = Files.createTempDirectory("archive").toRealPath()
        try {
            val stream = java.io.ByteArrayOutputStream()
            ZipOutputStream(stream).use { zip ->
                zip.putNextEntry(ZipEntry("folder/").apply { method = ZipEntry.STORED; size = 0; crc = 0 })
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("mod-info.txt"))
                zip.write("[mod]\ntitle: Fleet".toByteArray())
                zip.closeEntry()
            }
            val bytes = ByteBuffer.wrap(stream.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
            bytes.putInt(central(bytes) + 20, 2)
            assertTrue(Files.isDirectory(extract(dir, bytes).parent.resolve("folder")))
            bytes.putInt(central(bytes) + 20, 3)
            assertFails { extract(dir, bytes) }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun metadataMusicAndAdditionalMapsStayInsidePackage() {
        val root = Files.createTempDirectory("archive").toRealPath()
        try {
            val manifest = extract(root, archive(root, "mod-info.txt", 1))
            val dir = manifest.parent
            Files.write(Files.createDirectory(dir.resolve("audio")).resolve("one.ogg"), byteArrayOf(1))
            Files.writeString(Files.createDirectory(dir.resolve("maps")).resolve("one.tmx"), "<map/>")
            val info = "[mod]\ntitle: Fleet\ntags: science\n[music]\nsourceFolder: /audio/\n[maps]\nsourceFolder: maps/\naddExtraMapsForPath: true"
            Files.writeString(manifest, info)
            val report = ContentLoader.diagnoseContentPacks(listOf(dir))
            assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report.compatibility, report.issues.toString())
            val metadata = assertNotNull(assertNotNull(report.content).packages.single().modInfo)
            assertEquals(1, metadata.maps.size)
            assertEquals(1, metadata.tracks.size)
            Files.writeString(manifest, info.replace("sourceFolder: maps/\n", ""))
            val inferred = ContentLoader.diagnoseContentPacks(listOf(dir))
            assertEquals(metadata.maps, assertNotNull(inferred.content).packages.single().modInfo?.maps)
            Files.writeString(manifest, info.replace("/audio/", "/../audio/"))
            assertNull(ContentLoader.diagnoseContentPacks(listOf(dir)).content)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
