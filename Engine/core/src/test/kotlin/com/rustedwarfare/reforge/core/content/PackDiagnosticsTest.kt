package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*

class PackDiagnosticsTest {
    @TempDir
    lateinit var temp: Path

    private fun pack(id: String, format: String = "json", extra: String = ""): Path {
        val root = temp.resolve(id)
        val inputs = System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: Path.of("../../SimulationTest/public/inputs")
        val source = inputs.resolve("content-packs/amber-scouts-$format/units")
        Files.createDirectories(root.resolve("units"))
        Files.list(source).use { files ->
            files.forEach { Files.copy(it, root.resolve("units").resolve(it.fileName)) }
        }
        Files.writeString(root.resolve("pack.json"), """
            {
              "format":"rw-reforge.content-pack.v1",
              "id":"$id", "name":"Scout",
              "units":[{"type":"tank","file":"units/scout.$format"}]
              $extra
            }
        """.trimIndent())
        return root
    }

    @Test
    fun invalidMetadataAndIndependentUnitFieldsAreAllReported() {
        val path = pack("mixed", "ini", ""","extraA":1,"extraB":2""")
        val file = path.resolve("units/scout.ini")
        Files.writeString(file, Files.readString(file) + "\nunknownOne: 2\nprice: -1\nreclaimPrice: -1\n")
        val issues = ContentLoader.diagnoseContentPacks(listOf(path)).issues
        assertTrue(issues.map { it.field }.containsAll(listOf("extraA", "extraB", "unknownOne", "price", "reclaimPrice")),
            issues.toString())
    }

    @Test
    fun invalidInlineFieldsAreNotMissingAndDoNotMaskLaterEntries() {
        val path = pack("inline")
        Files.writeString(path.resolve("units/scout.json"), """
            {"format":"rw-reforge.unit.v2","core":{"name":"example"},
             "weapons":[{"name":"left","projectile":{"directDamage":false}},
                        {"name":"right","projectile":{"directDamage":false}}]}
        """.trimIndent())
        val issues = ContentLoader.diagnoseContentPacks(listOf(path)).issues.filter { it.field == "projectile.directDamage" }
        assertEquals(listOf("turret_left", "turret_right"), issues.map { it.section })
        assertEquals(listOf(2, 3), issues.map { it.line })
        assertTrue(issues.all { it.code == ContentErrorCode.MALFORMED_SYNTAX })
    }

    @Test
    fun brokenManifestFilenamesAreNotPackageIdentities() {
        val inputs = listOf("one", "two").map { pack(it).resolve("pack.json").also { file -> Files.writeString(file, "{") } }
        val issues = ContentLoader.diagnoseContentPacks(inputs + listOf(pack("valid"))).issues
        assertFalse(issues.any { it.code == ContentErrorCode.IDENTITY_CONFLICT })
        assertTrue(issues.any { it.packId == "valid" && it.severity == PackSeverity.SKIPPED_DOWNSTREAM })
    }

    @Test
    fun eachInvalidProductionTargetIsReported() {
        val data = assertNotNull(ContentLoader.diagnoseContentPacks(listOf(pack("factory"))).content)
        val u = data.units.values.single()
        val producer = UnitDefinition(u.id, u.className, u.radius, u.displayRadius, u.totalFrames, u.imagePath,
            u.imageScale, u.movement, emptySet(), production = ProductionProfile(listOf("absent1", "absent2")))
        val failures = mutableListOf<ContentError>()
        assertFailsWith<ContentReadException> {
            ContentSetValidator.validateCompositionAndSeal(mapOf(u.id to producer), data.provenance,
                data.packages.associateBy { it.id }, failures::add)
        }
        assertEquals(listOf("absent1", "absent2"), failures.filter { it.field == "productionUnits" }.map { it.objectRef })
    }

    @Test
    fun manifestShapeAndIndependentSectionScalarsDoNotMaskOneAnother() {
        val path = pack("multiple", "ini", ""","dependencies":false,"replacements":false""")
        val manifest = path.resolve("pack.json")
        Files.writeString(manifest, Files.readString(manifest).replace("\"Scout\"", "false"))
        val unit = path.resolve("units/scout.ini")
        Files.writeString(unit, Files.readString(unit) +
            "\n[graphics]\nimageScale: -1\nturretImageScale: -1\n[movement]\nmoveSpeed: -1\nmoveAccelerationSpeed: -2\n")
        val report = ContentLoader.diagnoseContentPacks(listOf(path))
        assertNull(report.content)
        val fields = report.issues.filter { it.severity == PackSeverity.ERROR }.map { it.field }.toSet()
        assertEquals(setOf("name", "dependencies", "replacements", "imageScale", "turretImageScale",
            "moveSpeed", "moveAccelerationSpeed"), fields, report.issues.toString())
    }

    @Test
    fun uncertainFormatAndSpecializedValuesNeverAcquireUnrelatedConstraints() {
        val path = pack("special", "ini")
        val meta = path.resolve("pack.json")
        Files.writeString(meta, Files.readString(meta).replace("\"tank\"", "\"battleship\""))
        Files.writeString(path.resolve("units/scout.ini"), """
            [core]
            name: example
            unknown: true
            [turret_side]
            turnSpeedAcceleration: -1
            [projectile_side]
            deflectionPower: -1
        """.trimIndent())
        val issues = ContentLoader.diagnoseContentPacks(listOf(path)).issues
        assertTrue(issues.any { it.field == "unknown" })
        assertFalse(issues.any { it.field in listOf("turnSpeedAcceleration", "deflectionPower") }, issues.toString())
        Files.writeString(meta, """{"format":"unknown","name":"Test","id":"special","units":[]}""")
        val invalid = ContentLoader.diagnoseContentPacks(listOf(path)).issues
        assertTrue(invalid.any { it.field == "format" })
        assertFalse(invalid.any { it.field == "units" })
    }

    private fun depends(id: String) = ""","dependencies":["$id"]"""
    private fun replaces(id: String) = depends(id) +
        ""","replacements":[{"contentId":"amber_scout","targetPackId":"$id","targetContentId":"amber_scout"}]"""

    @Test
    fun selectedOrderIsIndependentOfTheValidatedThreeFormatChain() {
        val base = pack("scout.base", "ini")
        val mid = pack("scout.middle", "json", replaces("scout.base"))
        val top = pack("scout.top", "hjson", replaces("scout.middle"))
        val paths = listOf(top, base, mid)
        val report = ContentLoader.diagnoseContentPacks(paths)
        val result = assertNotNull(report.content, report.issues.toString())
        assertEquals(listOf("scout.top", "scout.base", "scout.middle"), report.selectedOrder)
        assertEquals(listOf("scout.base", "scout.middle", "scout.top"), report.effectiveOrder)
        assertEquals("scout.top", report.winningSourcePackId["amber_scout"])
        assertEquals(report.effectiveOrder.dropLast(1), result.provenance.getValue("amber_scout").replacedPackageIds)
        assertEquals(assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadContentPacks(paths))
            .value.fingerprint, result.fingerprint)
        assertTrue(report.issues.any { it.severity == PackSeverity.WARNING })
        val fork = pack("scout.fork", extra = replaces("scout.base"))
        val rejected = ContentLoader.diagnoseContentPacks(paths + listOf(fork))
        assertNull(rejected.content)
        assertTrue(rejected.issues.any { it.code == ContentErrorCode.IDENTITY_CONFLICT && it.otherPackId != null &&
            it.field == "replacements[0].targetPackId" && it.file == "pack.json" && it.line == 5 })
    }

    @Test
    fun independentValueErrorsAndBadEntriesAreReportedTogether() {
        val root = pack("invalid", "ini")
        val file = root.resolve("units/scout.ini")
        Files.writeString(file, Files.readString(file).replace("250", "-1") + "\nradius: notNumeric\n")
        val report = ContentLoader.diagnoseContentPacks(listOf(root))
        assertNull(report.content)
        assertEquals(setOf("maxHp", "radius"), report.issues.filter { it.severity == PackSeverity.ERROR }
            .map { it.field }.toSet())
        val meta = root.resolve("pack.json")
        Files.writeString(meta, Files.readString(meta).replace("}]", """},
            {"type":"tank","file":"units/not-found.ini"},{"type":"unknown","file":"other.txt"}]"""))
        val entries = ContentLoader.diagnoseContentPacks(listOf(root))
        assertTrue(entries.issues.any { it.file == "units/not-found.ini" })
        assertTrue(entries.issues.any { it.severity == PackSeverity.UNSUPPORTED && it.field == "units[2].type" && it.line == 5 })
        Files.writeString(meta, Files.readString(meta).replaceFirst("{", """{"dependencies":["Invalid","also BAD"],"""))
        val mixed = ContentLoader.diagnoseContentPacks(listOf(root))
        assertTrue(mixed.issues.map { it.field }.containsAll(listOf("dependencies[0]", "dependencies[1]", "maxHp", "radius")))
    }

    @Test
    fun independentGraphFailuresAndBadFieldsDoNotProducePhantomReferences() {
        val a = pack("a", extra = depends("b"))
        val b = pack("b", extra = depends("a"))
        val child = pack("child", extra = depends("b"))
        val absent = pack("missing", extra = depends("absent"))
        val x = pack("x")
        val y = pack("y")
        val broken = pack("broken", "ini")
        val ini = broken.resolve("units/scout.ini")
        Files.writeString(ini, "[core]\nname: scout\nunknownOne: 7\nunknownTwo: 5\n")
        val json = broken.resolve("units/other.json")
        Files.writeString(json, "{\"format\":\"rw-reforge.unit.v2\",\"core\":{\n\"maxHp\":false,\n\"name\":42}}")
        Files.writeString(broken.resolve("units/error.hjson"), "{\n bad:")
        val manifest = broken.resolve("pack.json")
        Files.writeString(manifest, Files.readString(manifest).replace("}]", """},
            {"type":"tank","file":"units/other.json"},{"type":"tank","file":"units/error.hjson"}]"""))
        val report = ContentLoader.diagnoseContentPacks(listOf(a, b, child, absent, x, y, broken))
        assertNull(report.content)
        val issues = report.issues
        assertTrue(issues.all { it.suggestion.isNotBlank() && !Path.of(it.file).isAbsolute }, issues.toString())
        assertTrue(issues.any { it.packId == "missing" && it.otherPackId == "absent" && it.line == 5 })
        assertTrue(issues.any { it.packId == "a" && it.otherPackId == "b" && it.severity == PackSeverity.ERROR })
        assertTrue(issues.any { it.packId == "child" && it.severity == PackSeverity.SKIPPED_DOWNSTREAM })
        assertFalse(issues.any { it.packId == "child" && it.severity == PackSeverity.ERROR })
        assertTrue(issues.any { it.packId == "y" && it.otherPackId == "x" && it.file == "units/scout.json" &&
            it.field == "name" && it.section == "core" && it.line == 7 })
        val fields = issues.filter { it.packId == "broken" }.associateBy { it.field }
        assertEquals(3, fields.getValue("unknownOne").line)
        assertEquals(4, fields.getValue("unknownTwo").line)
        assertEquals(PackSeverity.UNSUPPORTED, fields.getValue("unknownTwo").severity)
        assertEquals(2, fields.getValue("maxHp").line)
        assertEquals(3, fields.getValue("name").line)
        assertTrue(issues.any { it.file == "units/error.hjson" && it.line != null })
    }

    @Test
    fun duplicatePackageDoesNotHideCycleAndAllOrphanRowsHaveExactLines() {
        val cycle = pack("first", extra = depends("second"))
        val second = pack("second", extra = depends("first"))
        val other = pack("other")
        val manifest = other.resolve("pack.json")
        Files.writeString(manifest, Files.readString(manifest).replace("\"other\"", "\"first\""))
        val graph = ContentLoader.diagnoseContentPacks(listOf(cycle, second, other)).issues
        assertEquals(setOf("first", "second"), graph.filter { it.reason.contains("Cyclic") }.map { it.packId }.toSet())
        val broken = pack("broken", extra = depends("base") + ""","replacements":[
{"contentId":"lost1","targetPackId":"base","targetContentId":"lost1"},
{"contentId":"lost2","targetPackId":"base","targetContentId":"lost2"}]""")
        val bad = ContentLoader.diagnoseContentPacks(listOf(pack("base"), broken)).issues
        val fields = bad.filter { it.field?.endsWith(".contentId") == true }
        assertEquals(listOf("replacements[0].contentId", "replacements[1].contentId"), fields.map { it.field })
        assertEquals(listOf(6, 7), fields.map { it.line })
        val file = broken.resolve("pack.json")
        Files.writeString(file, Files.readString(file).replace("\"replacements\"", "\"opening\":{},\"replacements\""))
        val combined = ContentLoader.diagnoseContentPacks(listOf(temp.resolve("base"), broken)).issues
        assertTrue(combined.any { it.field == "opening" })
        assertEquals(fields, combined.filter { it.field?.endsWith(".contentId") == true })
    }

    @Test
    fun referencesRefundAndEconomicErrorsAreCollectedBeforeThrowingFirst() {
        val data = assertNotNull(ContentLoader.diagnoseContentPacks(listOf(pack("pay"))).content)
        val u = data.units.values.single()
        fun form(id: String, module: AttachmentModuleProfile? = null, type: String = u.className) =
            UnitDefinition(id, type, u.radius, u.displayRadius, u.totalFrames, u.imagePath, u.imageScale,
                u.movement, emptySet(), attachmentModule = module,
                production = if (id == "prod") ProductionProfile(listOf("missing")) else null)
        val units = listOf(form("prod"),
            form("empty", AttachmentModuleProfile(true, installs = listOf(AttachmentInstall("add", "gun", 1)))),
            form("gun", AttachmentModuleProfile(false, cancel = AttachmentRemoval("empty", 99, 1f))),
            form("eco", type = "AuthoredEconomicBuilding")).associateBy { it.id }
        val failures = mutableListOf<ContentError>()
        val thrown = assertFailsWith<ContentReadException> {
            ContentSetValidator.validateCompositionAndSeal(units, units.mapValues { data.provenance.getValue(u.id) },
                data.packages.associateBy { it.id }, failures::add)
        }
        assertEquals(failures.first(), thrown.error)
        assertTrue(failures.any { it.field == "productionUnits" })
        assertTrue(failures.any { it.field == "refundCredits" })
        assertEquals(1, failures.count { it.field == "name" && it.objectRef == "eco" })
    }

    @Test
    fun iniLineLookupSkipsCommentsAndFoldsSectionCase() {
        val input = temp.resolve("case.ini")
        val scan = com.rustedwarfare.reforge.core.content.internal.PackInspection(input)
        scan.sources[input] = "[left]\nname: first\n[CoRe] # selected\n# name: disabled\nname: second"
        scan.record(ContentError(ContentErrorCode.IDENTITY_CONFLICT, input.toString(), "core", "name", "second", "duplicate"))
        assertEquals(5, scan.issues.single().line)
    }
}
