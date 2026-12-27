package com.rustedwarfare.reforge.core.content

import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

class NativeCompatibilityTest {
    private fun fixture(test: Path.() -> Unit) {
        val root = Files.createTempDirectory("harbor").toRealPath()
        try {
            root.write("mod-info.txt", "[mod]\ntitle: Harbor")
            root.write("start.ini", unit("flagship", "isPickableStartingUnit: true"))
            root.sprite("png")
            root.test()
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun Path.write(file: String, data: String) = Files.writeString(resolve(file), data)
    private fun Path.sprite(format: String) {
        check(ImageIO.write(BufferedImage(30, 20, BufferedImage.TYPE_INT_RGB), format, resolve("unit.png").toFile()))
    }
    private fun unit(id: String, extra: String = "") =
        "[core]\nname: $id\nmaxHp: 80\nmass: 130\nradius: 7\n$extra\n[graphics]\nimage: unit.png\n"
    private fun Path.report() = ContentLoader.diagnoseContentPacks(listOf(this))
    private fun Path.pack(): LoadedContentPack {
        val audit = report()
        return assertNotNull(audit.content, audit.issues.toString()).packages.single()
    }

    @Test fun nativeSignaturesAndTrailingBytesAreBoundToActualReferences() = fixture {
        write("abandoned.png", "unreferenced")
        for (kind in listOf("gif", "jpg", "png")) {
            sprite(kind)
            assertEquals("flagship", pack().units.keys.single())
        }
        val path = resolve("unit.png")
        val png = Files.readAllBytes(path)
        Files.write(path, png + byteArrayOf(1, 2, 3))
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report().compatibility)
        assertFails { PngImages.inspect(Files.readAllBytes(path), true) }
        Files.write(path, png.copyOf(png.size - 1))
        assertNull(report().content)
    }

    @Test fun missingAndFusedFolderNamesDegradeLocally() = fixture {
        write("mod-info.txt", "[mod]\ntitle: Harbor\n[maps]\nsourceFolder: charts/addExtraMapsForPath: true\n[music]")
        assertTrue(pack().modInfo!!.maps.isEmpty())
        assertEquals(setOf("maps", "music"), report().issues.map { it.section }.toSet())
    }

    @Test fun effectiveTemplatesAndNumberedFieldsResolveBeforeInstantiation() = fixture {
        write("base.ini", "[core]\nmass: 120\nradius: 6\n[labels]\n@global prefix: .星")
        write("empty.ini", "[core]\ndont_load: true")
        write("second.ini", "[core]\ncopyFrom: empty.ini\nname: unused")
        write("start.ini", "[core]\ncopyFrom: base.ini\nname: \${prefix} 舰-A'\nmaxHp: 3\nmaxHp: 90\n" +
            "@memory level:number\nisPickableStartingUnit: true\n[core]\nradius: \${section.maxHp/10}\n" +
            "isBuilding: true\nprice: 50\nbuildSpeed: 0.1\ndisplayText: Star\ndisplayText_zh: 星舰\ncanBuild_1_name: .侦察\ncanBuild_1_pos: 3\n" +
            "action_2_setUnitStats: hp=8\n[graphics]\nimage: unit.png")
        write("child.ini", unit(".侦察", "price: 20\nbuildSpeed: 0.2\n[movement]\nmovementType: LAND"))
        write("escort.ini", unit("护航", "price: 20\nbuildSpeed: 0.2\nbuiltFrom_2_name: .星 舰-A'\nbuiltFrom_2_pos: 4\n[movement]\nmovementType: LAND"))
        val units = pack().units
        assertEquals(3, units.size)
        val ship = units.getValue(".星 舰-A'")
        assertEquals("星舰", ship.displayTextZh)
        assertEquals(9.0, ship.radius)
        assertNotNull(ship.modActions)
        assertEquals(3.0, ship.buildOptions.getValue(".侦察").pos)
        assertEquals(4.0, ship.buildOptions.getValue("护航").pos)
        assertTrue(report().issues.count { it.severity == PackSeverity.WARNING } >= 2)
    }

    @Test fun notesCannotHideFieldsOrMalformedAssignments() = fixture {
        val source = unit("flagship", "isPickableStartingUnit: true") + "[core]\n"
        write("start.ini", source + "手写注解\n备选 方案")
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report().compatibility)
        for (bad in listOf("手写注解\nphysicsUnknown: 20", "missingSeparator", "nextDamage 20",
            "physicsUnknown: 20", "unexpectedGameplaySoundDamage: 4")) {
            write("start.ini", source + bad)
            assertNull(report().content, bad)
        }
    }

    @Test fun skipOnlyOrphansAndDecoration() = fixture {
        val active = "isPickableStartingUnit: true\nshowOnMinimap: false"
        write("start.ini", unit("flagship", active) + "extraShadowTint: teal\n[ai]\nuseAsBuilder: false")
        write("draft.ini", unit("draft", "unknownDamage: 5"))
        assertEquals(setOf("flagship"), pack().units.keys)
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report().compatibility)
        assertEquals(report().content!!.fingerprint, report().content!!.fingerprint)
        for (edge in listOf("canBuild_2_name: draft", "action_1_spawnUnits: draft", "action_2_convertTo: draft",
            "unitsSpawnedOnDeath: draft", "unknownDamage: 3")) {
            write("start.ini", unit("flagship", "$active\n$edge"))
            assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility, edge)
            assertIs<ContentResult.Failure>(ContentLoader.loadContentPack(this))
        }
    }

    @Test fun packageSoundCandidatesCarryVolumeAndUseBoundedPaths() = fixture {
        val audio = java.io.ByteArrayOutputStream()
        val format = javax.sound.sampled.AudioFormat(8000f, 16, 1, true, false)
        javax.sound.sampled.AudioInputStream(ByteArray(200).inputStream(), format, 100).use {
            javax.sound.sampled.AudioSystem.write(it, javax.sound.sampled.AudioFileFormat.Type.WAVE, audio)
        }
        Files.write(resolve("bell.wav"), audio.toByteArray())
        fun sound(value: String) = write("start.ini", unit("flagship", "isPickableStartingUnit: true\ndeath_sound: $value"))
        sound("bell.wav:0.6, ROOT:bell.wav:0.2")
        val loaded = pack()
        val candidates = assertNotNull(loaded.units.getValue("flagship").deathSound).nativeChoices
        assertEquals(listOf(.6f, .2f), candidates.map { it.volume })
        assertEquals(listOf(100, 100), candidates.map { it.file?.frames })
        Files.write(resolve("sample.ogg"), audio.toByteArray())
        sound("sample.ogg:0.25")
        assertEquals(.25f, pack().units.getValue("flagship").deathSound!!.nativeChoices.single().volume)
        val unsupported = audio.toByteArray().apply { this[34] = 8 }
        Files.write(resolve("other.wav"), unsupported)
        sound("other.wav, bell.wav:0.6")
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report().compatibility)
        assertEquals(.6f, pack().units.getValue("flagship").deathSound!!.nativeChoices.single().volume)
        sound("bell.wav:0.6")
        Files.write(resolve("bell.wav"), byteArrayOf(1))
        assertIs<ContentResult.Failure>(loaded.verifyStable())
        assertNull(report().content)
        for (bad in listOf("bell.wav:NaN", "ROOT:../bell.wav", "missing.ogg")) {
            sound(bad)
            assertNull(report().content)
        }
    }

    @Test fun mapsAttachmentsAndReverseBuildersKeepInvalidUnitsActive() = fixture {
        val bad = unit("draft", "physicsUnknown: 5")
        write("draft.ini", bad)
        for (edge in listOf("[attachment_a]\nonCreateSpawnUnitOf: draft", "[projectile_1]\nspawnUnit: draft",
            "[action_more]\nproduceUnits: draft", "[action_more]\naddUnitsIntoTransport: draft",
            "[action_more]\nwhenBuilding_temporarilyConvertTo: draft")) {
            write("start.ini", unit("flagship", "isPickableStartingUnit: true") + edge)
            assertTrue(report().issues.any { it.field == "physicsUnknown" && it.severity == PackSeverity.ERROR }, edge)
        }
        write("start.ini", unit("flagship", "isPickableStartingUnit: true"))
        write("draft.ini", unit("draft", "builtFrom_1_name: flagship\nphysicsUnknown: 4"))
        assertNull(report().content)
        write("draft.ini", bad)
        Files.createDirectory(resolve("maps"))
        write("maps/harbor.tmx", """<map><objectgroup name="unitObjects"><object><properties>
            <property value="draft" name="customUnit"/></properties></object></objectgroup></map>""")
        write("mod-info.txt", "[mod]\ntitle: Harbor\n[maps]\nsourceFolder: maps")
        assertNull(report().content)
    }

    @Test fun laterUnitOverridesBySortedPathAndLocalTemplatesStayPrivate() = fixture {
        write("z.ini", "[core]\nname: flagship\n@copyFromSection: hull\n[graphics]\nimage: unit.png\n" +
            "[hull]\n@define size: 6\nmass: 10\nmaxHp: 140\nradius: \${int(size * 1.2)}")
        val unit = pack().units.getValue("flagship")
        assertEquals(140.0, unit.maximumHealth)
        assertEquals(7.0, unit.radius)
        assertTrue(report().issues.any { it.field == "name" && it.severity == PackSeverity.WARNING })
    }

    @Test fun reverseBuildAlsoExtendsAnImmutableBaseInComposition() = fixture {
        val api = com.rustedwarfare.reforge.core.content.internal.ContentPackComposer
        write("start.ini", unit("helper", "builtFrom_1_name: yard\nprice: 40\nbuildSpeed: 0.1\n[movement]\nmovementType: LAND"))
        val mod = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(this)).value
        write("start.ini", unit("yard", "isBuilding: true\nprice: 80\nbuildSpeed: 0.1"))
        val base = pack()
        val core = LoadedContentPack(base.root, base.manifest, CoreModCatalog.CORE_PACK_ID, "Base", base.units, emptyList())
        val merged = api.compose(listOf(mod, core), this)
        assertEquals(listOf("helper"), merged.units.getValue("yard").production?.unitTypeIds)
        assertNull(core.units.getValue("yard").production)
        val override = api.compose(listOf(base, core), this)
        assertEquals(listOf(core.id), override.provenance.getValue("yard").replacedPackageIds)
    }

    @Test fun reverseBuildNeverOverwritesExplicitOrPriorEdges() = fixture {
        fun link(file: String) = write("$file.ini", unit(file, "price: 2\nbuildSpeed: 0.1\nbuiltFrom_1_name: mid\n[movement]\nmovementType: LAND"))
        link("a")
        link("z")
        write("mid.ini", unit("mid", "isBuilding: true\nprice: 4\nbuildSpeed: 0.1\nbuiltFrom_1_name: flagship"))
        assertEquals(setOf("a", "z"), pack().units.getValue("mid").buildOptions.keys)
        write("mid.ini", unit("mid", "isBuilding: true\nprice: 4\nbuildSpeed: 0.1\nbuiltFrom_1_name: flagship") +
            "[canBuild_@reverse_4]\nname: a\nunknownDamage: 2")
        assertTrue(report().issues.any { it.field == "unknownDamage" && it.severity == PackSeverity.ERROR })
    }

    @Test fun fullyShadowedAnonymousParentAndDetachedAbstractInputAreNotUnits() = fixture {
        write("base.ini", "[core]\nmass: 10")
        write("start.ini", unit("ordinary", "copyFrom: base.ini"))
        assertEquals(PackCompatibility.PERFECT, report().compatibility)
        write("start.ini", unit("ordinary", "copyFrom: base.ini,"))
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report().compatibility)
        write("guide.ini", "[core]\ndont_load: true\nsampleKey  Documentation only")
        assertEquals(setOf("ordinary"), pack().units.keys)
        write("start.ini", unit("ordinary", "copyFrom: guide.ini\ndont_load: false"))
        assertNull(report().content)
        write("start.ini", unit("ordinary", "copyFrom: base.ini"))
        write("abstract.ini", "[core]\ndont_load: true\ncopyFrom: missing.template")
        assertEquals(setOf("ordinary"), pack().units.keys)
        write("start.ini", unit("ordinary", "copyFrom: abstract.ini\ndont_load: false"))
        assertNull(report().content)
    }

    @Test fun apostropheIsPartOfAnUnquotedUnitName() = fixture {
        write("escort.ini", unit("O'Brien"))
        write("start.ini", unit("flagship", "isPickableStartingUnit: true\naction_1_spawnUnits: O'Brien(offsetX=5), O'Brien\naction_1_produceUnits: O'Brien"))
        val action = pack().units.getValue("flagship").modActions!!.actions.getValue("1")
        assertEquals(List(3) { "O'Brien" }, action.spawns.map { it.type })
    }

    @Test fun danglingReverseBuildIsQuarantinedOnlyWhileUnreachable() = fixture {
        write("draft.ini", unit("draft", "builtFrom_1_pos: 1"))
        assertEquals(setOf("flagship"), pack().units.keys)
        assertTrue(report().issues.any { it.file == "draft.ini" && it.severity == PackSeverity.WARNING })
        write("start.ini", unit("flagship", "isPickableStartingUnit: true\naction_1_spawnUnits: draft"))
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
    }
}
