package com.rustedwarfare.reforge.testing

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.params.provider.MethodSource
import verification.CaseIds

abstract class DirectoryContract {
    @Test fun isolatedDirectory(@TempDir temp: Path) {
        assertTrue(Files.isDirectory(temp))
        Files.writeString(temp.resolve("proof"), "ok")
    }
}

class NativeDiscoveryTest : DirectoryContract() {
    companion object {
        @JvmStatic fun examples() = listOf("left", "right")
    }

    @ParameterizedTest
    @CaseIds("left", "right")
    @MethodSource("examples")
    fun namedProvider(caseId: String) {
        assertTrue(caseId in setOf("left", "right"))
    }

    @Nested
    inner class Localized {
        @DisplayName("本地化名称不参与对账")
        @ParameterizedTest(name = "shared display")
        @ValueSource(strings = ["north", "south"])
        fun orientations(caseId: String) {
            assertTrue(caseId in setOf("north", "south"))
        }
    }

    @Test
    @Tag("long-scenario")
    fun independentMethodTag() {
        assertEquals("long-scenario", javaClass.getDeclaredMethod("independentMethodTag").getAnnotation(Tag::class.java).value)
    }
}
