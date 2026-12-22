package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class ManagedArchiveTest {
    @Test fun rootOrOneWrapperOnlyAndBoundedEvenWithoutLocalSizes() {
        val temp = Files.createTempDirectory("archives")
        val zip = temp.resolve("test.rwmod")
        fun archive(vararg names: String) {
            ZipOutputStream(Files.newOutputStream(zip)).use { out ->
                for (name in names) {
                    out.putNextEntry(ZipEntry(name))
                    if (!name.endsWith('/')) out.write(ByteArray(1024))
                    out.closeEntry()
                }
            }
        }
        fun extract() = ManagedArchive.extract(zip, Files.createTempDirectory(temp, "stage"), 3, 2048)
        try {
            for (path in listOf("pack.json", "one/pack.hjson")) {
                archive(path)
                assertEquals(1024L, Files.size(extract()))
            }
            archive("one/", "one/pack.json", "one/icon.png")
            assertEquals("pack.json", extract().fileName.toString())
            for (path in listOf("../evil", "/evil", "X:" + "/evil", "b\\evil", "a/../evil", "NUL", "a. ", "PACK.json", "pack.hjson", "pack.hjson/")) {
                archive("pack.json", path)
                assertFails { extract() }
            }
            assertFalse(Files.exists(temp.resolve("evil")))
            archive("a/b/pack.json")
            assertFails { extract() }
            archive("pack.json", "1/", "2/", "3/")
            assertFails { extract() }
            archive("pack.json", "foo", "bar")
            assertFails { extract() }
            archive("pack.json")
            val good = Files.readAllBytes(zip)
            Files.write(zip, good.copyOf(good.size - 1))
            assertFails { extract() }
            val central = good.indices.first { good[it] == 80.toByte() && good[it + 2] == 1.toByte() }
            good[central + 41] = 0xa0.toByte()
            Files.write(zip, good)
            assertFails { extract() }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }
}
