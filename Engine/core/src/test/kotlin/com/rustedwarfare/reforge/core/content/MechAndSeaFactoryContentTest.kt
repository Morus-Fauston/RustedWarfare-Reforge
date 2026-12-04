package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.nio.file.Path
import org.hjson.JsonValue
import kotlin.test.*

class MechAndSeaFactoryContentTest {
    // Merged from MechFactoryContentTest
    @Test
    fun all_three_complete_packages_retain_builder_factory_and_mech_production_references() {
        for (format in listOf("ini", "json", "hjson")) {
            val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
            val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(
                fixtures.resolve("mech-production/$format/production-package"))).value
            val set = assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.composeContentPacks(listOf(pack))).value
            assertEquals(setOf("mechGun", "mechFactory", "builder"), set.units.keys)
            val factory = set.units.getValue("mechFactory")
            assertEquals(DirectHitTargetKind.ORDINARY, factory.directHitTargetKind)
            assertEquals(1800.0, factory.maximumHealth)
            assertEquals(35.0, factory.radius)
            assertEquals(ConstructionProfile(1000L, .001f), factory.construction)
            assertEquals(BuildProfile(1000L, .001f), factory.build)
            assertEquals(BuildingFootprint(-1, -1, 1, 3), factory.building!!.placementFootprint)
            assertEquals(listOf("builder", "mechGun"), factory.production!!.unitTypeIds)
            assertEquals(listOf("mechFactory"), set.units.getValue("builder").builder!!.buildingTypeIds)
            assertEquals(BuildProfile(600L, .0012f), set.units.getValue("mechGun").build)
            val body = PngImages.inspect(Files.readAllBytes(factory.imagePath), allowRgb = true)
            val back = PngImages.inspect(Files.readAllBytes(factory.building!!.backImagePath!!), allowRgb = true)
            val dead = PngImages.inspect(Files.readAllBytes(factory.durability!!.deadImagePath!!), allowRgb = true)
            assertEquals(74 to 106, body.width to body.height)
            assertEquals(74 to 106, back.width to back.height)
            assertEquals(72 to 88, dead.width to dead.height)
            assertTrue(pack.sources.any { it.path.fileName.toString() == "factory_back.png" })
            assertTrue(pack.sources.any { it.path.fileName.toString() == "builder_dead.png" })
            assertIs<ContentResult.Success<Unit>>(pack.verifyStable())
        }
    }

    // Merged from MechFactoryReferencesTest
    @Test
    fun a_final_set_rejects_a_missing_mech_or_builder_instead_of_publishing_an_unusable_menu() {
        withCopy("production-package") { root ->
            val manifest = root.resolve("pack.json")
            val original = Files.readString(manifest)
            for ((index, missing) in listOf(0 to "mechGun", 2 to "builder")) {
                val document = JsonValue.readJSON(original).asObject()
                document.get("units").asArray().remove(index)
                Files.writeString(manifest, document.toString())
                val result = assertIs<ContentResult.Failure>(ContentLoader.loadContentPacks(listOf(root)))
                assertEquals(ContentErrorCode.BAD_REFERENCE, result.error.code)
                assertEquals(missing, result.error.objectRef)
                Files.writeString(manifest, original)
                assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadContentPacks(listOf(root)))
            }
        }
    }

    @Test
    fun this_shared_leg_image_profile_rejects_a_different_second_leg_image_and_can_reload_after_repair() {
        withCopy("package") { root ->
            val input = root.resolve("units/mech.ini")
            val original = Files.readString(input)
            Files.copy(root.resolve("units/leg.png"), root.resolve("units/other-leg.png"))
            Files.writeString(input, original.replace("[leg_2]", "[leg_2]\nimage_leg: other-leg.png"))
            val rejected = assertIs<ContentResult.Failure>(ContentLoader.loadContentPack(root))
            assertEquals(ContentErrorCode.UNSUPPORTED_FEATURE, rejected.error.code)
            assertEquals("leg_2", rejected.error.section)
            assertEquals("image_leg", rejected.error.field)
            Files.writeString(input, original)
            assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root))
        }
    }

    private fun withCopy(packageName: String, action: (Path) -> Unit) {
        val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        val source = fixtures.resolve("mech-production/ini/$packageName")
        val temporary = Files.createTempDirectory("p008-mech-reference-").toRealPath()
        require(temporary.parent == Path.of(System.getProperty("java.io.tmpdir")).toRealPath())
        try {
            Files.walk(source).use { paths -> paths.forEach { file ->
                val target = temporary.resolve(source.relativize(file)).normalize()
                require(target.startsWith(temporary))
                if (Files.isDirectory(file)) Files.createDirectories(target) else Files.copy(file, target)
            } }
            action(temporary)
        } finally {
            for (path in Files.walk(temporary).use { it.sorted(Comparator.reverseOrder()).toList() }) {
                require(path.normalize().startsWith(temporary)); Files.delete(path)
            }
        }
    }

    // Merged from SeaFactoryContentTest
    @Test
    fun all_formats_read_a_new_native_product_declaration_at_both_tiers() {
        val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        for (format in listOf("ini", "json", "hjson")) for (id in listOf("seaFactory", "seaFactoryT2")) {
            val files = fixtures.resolve("naval-production/$format/production-package/units")
            val original = files.resolve("$id.$format")
            val input = Files.readString(original)
            val temp = Files.createTempDirectory("reforge-declared-sea-")
            val declaration = temp.resolve(original.fileName)
            val images = Regex("sea_factory[^\\s\",]*\\.png").findAll(input).map { it.value }.distinct().toList()
            try {
                for (image in images) Files.copy(files.resolve(image), temp.resolve(image))
                val declared = input.replace("heavyBattleship,attackSubmarine", "spcorvette,attackSubmarine")
                    .let { if (id == "seaFactory") it.replace("attackSubmarine", "attackSubmarine,spcorvette") else it }
                Files.writeString(declaration, declared)
                val result = ContentLoader.loadLegacyUnit("factory", declaration)
                val factory = assertIs<ContentResult.Success<UnitDefinition>>(result, "$format $id: $result").value
                val products = if (id == "seaFactory") listOf("attackSubmarine", "spcorvette") else listOf("spcorvette", "attackSubmarine")
                assertEquals(products, factory.production?.unitTypeIds)
                assertEquals(FactoryExitProfile.NATIVE_SEA, factory.production?.exitProfile)
                for (malformed in listOf("spcorvette,spcorvette", "spcorvette,", "sp corvette")) {
                    Files.writeString(declaration, declared.replace(products.joinToString(","), malformed))
                    val error = assertIs<ContentResult.Failure>(ContentLoader.loadLegacyUnit("factory", declaration), "$format $id $malformed").error
                    assertEquals("productionUnits", error.field)
                }
            } finally {
                Files.deleteIfExists(declaration)
                for (image in images) Files.deleteIfExists(temp.resolve(image))
                Files.delete(temp)
            }
        }
    }

    @Test
    fun three_formats_load_explicit_t1_upgrade_and_t2_heavy_product_without_inventing_t1_products() {
        val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        for (format in listOf("ini", "json", "hjson")) for (tier in listOf(1, 2)) {
            val id = if (tier == 1) "seaFactory" else "seaFactoryT2"
            val factory = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadLegacyUnit("factory", fixtures.resolve("naval-production/$format/production-package/units/$id.$format"))).value
            assertEquals(id, factory.id)
            assertEquals(1000.0, factory.maximumHealth)
            assertEquals(45.0, factory.radius)
            assertEquals(DirectHitTargetKind.NATIVE_BUILDING, factory.directHitTargetKind)
            assertEquals(BuildProfile(if (tier == 1) 1000L else 3000L, .0007f), factory.build)
            assertEquals(ConstructionProfile(if (tier == 1) 1000L else 3000L, .0007f), factory.construction)
            assertEquals(BuildingFootprint(-1, -1, 1, 2), factory.building!!.footprint)
            assertEquals(BuildingFootprint(-2, -1, 2, 4), factory.building!!.placementFootprint)
            assertNull(factory.building!!.backImagePath)
            assertEquals("NATIVE_SEA", factory.production!!.exitProfile.name)
            assertEquals(if (tier == 1) listOf("attackSubmarine") else listOf("heavyBattleship", "attackSubmarine"), factory.production!!.unitTypeIds)
            assertEquals(if (tier == 1) listOf(UpgradeActionProfile("upgrade_t2", "seaFactoryT2", 2000L, .0004f)) else emptyList(),
                factory.upgrades?.actions.orEmpty())
            for (image in listOf(factory.imagePath, factory.durability!!.deadImagePath!!)) {
                val png = PngImages.inspect(Files.readAllBytes(image), allowRgb = true)
                assertEquals(90 to 99, png.width to png.height)
            }
        }
    }
}
