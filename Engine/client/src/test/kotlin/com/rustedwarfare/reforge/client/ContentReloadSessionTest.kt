package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.outgame.ContentPackSelectionSession

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class ContentReloadSessionTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun fullReloadPublishesColdBytesAndKeepsLastGoodChoiceOnFailureAndCancellation() {
        val source = (System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: Path.of("../../SimulationTest/public/inputs")).resolve("content-packs/amber-scouts-json")
        Files.walk(source).use { files ->
            files.forEach { file ->
                val target = temp.resolve(source.relativize(file))
                if (Files.isDirectory(file)) Files.createDirectories(target) else Files.copy(file, target)
            }
        }
        val paths = listOf(temp)
        val unit = temp.resolve("units/scout.json")
        val original = Files.readString(unit)
        val stale = ContentLoader.diagnoseContentPacks(paths)
        ContentPackSelectionSession().use { session ->
            session.reload(paths)
            await(session)
            val before = assertNotNull(session.composition)
            assertEquals(250.0, before.units.getValue("amber_scout").maximumHealth)
            session.select("amber_scout")
            Files.writeString(unit, original.replace("250", "612"))
            session.reload()
            await(session)
            val after = assertNotNull(session.composition)
            val cold = assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadContentPacks(paths)).value
            assertNotEquals(before.fingerprint, after.fingerprint)
            assertEquals(cold.fingerprint, after.fingerprint)
            assertEquals(612.0, after.units.getValue("amber_scout").maximumHealth)
            assertEquals(cold.provenance.keys, after.provenance.keys)
            assertSame(after, session.choice()!!.content)
            Files.writeString(unit, "{")
            session.reload()
            await(session)
            assertTrue(session.lastReport!!.issues.any { it.file == "units/scout.json" })
            assertSame(after, session.choice()!!.content)
            assertSame(after.units, session.composition!!.units)
            Files.writeString(unit, original)
            val manifest = temp.resolve("pack.json")
            val metadata = Files.readString(manifest)
            Files.writeString(manifest, metadata.replaceFirst("{", """{"dependencies":["absent"],"""))
            session.reload()
            await(session)
            assertTrue(session.lastReport!!.issues.any { it.otherPackId == "absent" })
            assertSame(after, session.choice()!!.content)
            Files.writeString(manifest, metadata)
            val other = Files.createTempDirectory(temp, "duplicate")
            Files.writeString(other.resolve("pack.json"), metadata.replace("amber.scouts.json", "conflict"))
            Files.walk(temp.resolve("units")).use { files ->
                files.forEach { Files.copy(it, other.resolve(temp.relativize(it))) }
            }
            val previousFingerprint = after.fingerprint
            session.reload(paths + listOf(other))
            await(session)
            assertTrue(session.lastReport!!.issues.any { it.otherPackId == "amber.scouts.json" })
            assertSame(after, session.choice()!!.content)
            assertSame(after.units, session.composition!!.units)
            assertEquals(previousFingerprint, session.composition!!.fingerprint)
            session.reload()
            val cancelled = session.reloadGeneration
            session.cancel()
            assertTrue(session.reloadGeneration > cancelled)
            assertFalse(session.publishReload(cancelled, stale))
            assertSame(after, session.choice()!!.content)
            session.reload()
            val late = session.reloadGeneration
            Files.writeString(unit, original.replace("250", "741"))
            session.reload()
            assertTrue(session.busy)
            assertFalse(session.publishReload(late, stale))
            assertTrue(session.busy)
            assertSame(after, session.composition)
            await(session)
            assertFalse(session.publishReload(late, stale))
            assertEquals(741.0, session.choice()!!.content.units.getValue("amber_scout").maximumHealth)
        }
    }

    private fun await(session: ContentPackSelectionSession) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!session.poll()) {
            assertTrue(session.busy && System.nanoTime() < deadline, "Reload did not finish")
            Thread.sleep(5)
        }
    }
}
