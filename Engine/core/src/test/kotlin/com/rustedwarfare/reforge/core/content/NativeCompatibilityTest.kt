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

    @Test fun previewFailuresWithoutStartingUnitsDoNotPoisonOtherUnits() = fixture {
        write("start.ini", unit("decor"))
        write("draft.ini", unit("draft", "showInEditor: true\ncopyFrom: unknown.inc"))
        write("dependent.ini", unit("dependent", "action_1_spawnUnits: draft"))
        val orphan = report()
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,orphan.compatibility)
        assertEquals(setOf("decor"),pack().units.keys)
        assertTrue(orphan.issues.any { it.file == "draft.ini" && it.severity == PackSeverity.WARNING })
        write("start.ini",unit("builder","canBuild_1_name: dependent"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        write("start.ini",unit("decor"))
        write("draft.ini",unit("draft","copyFrom: unknown.inc\nisPickableStartingUnit: true"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun expressionErrorsRespectProductionEdgesBeforeRejectingThePackage() = fixture {
        write("draft.ini", unit("draft", "showInEditor: true").replace("radius: 7", "radius: \${0/0}"))
        write("prototype.ini", unit("prototype", "action_1_convertTo: draft"))
        write("start.ini",unit("flagship","isPickableStartingUnit: true") + "[template_unused]\nspawnUnits: draft\n")
        write("unused.ini",unit("unused","isPickableStartingUnit: 0").replace("radius: 7","radius: \${0/0}"))
        val isolated = report()
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, isolated.compatibility, isolated.issues.toString())
        assertEquals(setOf("flagship"), pack().units.keys)
        assertTrue(isolated.issues.any { it.file == "draft.ini" && it.field == "radius" && it.section == "core" })
        write("start.ini", unit("flagship", "isPickableStartingUnit: true\ncanBuild_1_name: prototype"))
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
        write("start.ini", unit("flagship", "isPickableStartingUnit: true"))
        write("draft.ini", unit("draft", "showInEditor: true\nbuiltFrom_1_name: flagship").replace("radius: 7", "radius: \${0/0}"))
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
    }

    @Test fun emptyAndPassengerSlotsAreNotMissingUnitTypes() = fixture {
        val slots = "[core]\nmaxTransportingUnits: 1\n[movement]\nmovementType: LAND\nmoveSpeed: 1\n[attachment_optional]\nonCreateSpawnUnitOf: NONE\n[attachment_cargo]\naddTransportedUnits: true\n"
        write("optional.ini",unit("optional") + slots)
        val option = pack().units.getValue("optional")
        val layout = assertNotNull(option.attachmentLayout)
        assertNotNull(option.transport)
        assertTrue(layout.slots.any { it.policy?.transported == true })
        assertTrue(layout.slots.any { it.initialTypeId == "NONE" })
        write("start.ini",unit("flagship","isPickableStartingUnit: true") + slots)
        write("draft.ini",unit("draft","action_1_spawnUnits: absent"))
        assertEquals(setOf("flagship","optional"),pack().units.keys)
        write("start.ini",unit("flagship","isPickableStartingUnit: true\naction_1_spawnUnits: draft") + slots)
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
    }

    @Test fun isolateMissingTargetsOnlyAfterCheckingEverySelectedPackage() = fixture {
        write("draft.ini", unit("draft","showInEditor: true\naction_1_spawnUnits: external"))
        write("optional.ini", unit("optional","action_1_convertTo: draft"))
        val isolated = report()
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,isolated.compatibility)
        val content = assertNotNull(isolated.content)
        assertEquals(setOf("flagship"), content.units.keys)
        assertEquals(content.units.keys,content.packages.single().units.keys)
        assertEquals(content.units.keys,content.provenance.keys)
        assertTrue(isolated.issues.any { it.file == "draft.ini" && it.severity == PackSeverity.WARNING })
        val mod = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(this)).value
        fixture {
            write("mod-info.txt","[mod]\ntitle: External")
            write("start.ini",unit("external"))
            val composed = ContentLoader.composeContentPacks(listOf(pack(),mod))
            assertEquals(setOf("flagship","draft","optional","external"),
                assertIs<ContentResult.Success<LoadedContentSet>>(composed,composed.toString()).value.units.keys)
        }
        write("start.ini",unit("flagship","isPickableStartingUnit: true\naction_1_spawnUnits: optional"))
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
    }

    @Test fun boundedDivisionRejectsIndeterminateResourceValues() = fixture {
        fun load(value: String) = write("start.ini",unit("flagship","isPickableStartingUnit: true") +
            "[action_fill]\nsetResourcesWithLogic: hp=$value")
        for (bad in listOf("0/0", "(2-2)/0", "sin(0)/0", "int(0.5)/0", "min(1,0)/max(0,-1)", "select(1==1,0,1)/0", "\${0/0}", "\${sqrt(-1)/0}")) {
            load(bad)
            assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility,bad)
        }
        for (good in listOf("3/0", "-2/(3-3)", "\${1/0}")) {
            load(good)
            val audit = report()
            assertEquals(PackCompatibility.PLAYABLE_DEGRADED,audit.compatibility,audit.issues.toString())
            assertTrue(audit.issues.any { it.field == "setResourcesWithLogic" })
        }
    }

    @Test fun zeroTimingAndBuildingAliasesDoNotCancelSpawnOffsets() = fixture {
        val declaration = unit("flagship", "isPickableStartingUnit: true\ngeneration_delay: 0\nprice: 0\nbuildSpeed: 0")
            .replace("radius: 7","radius: 0").replace("maxHp: 80","maxHp: 0") +
            "[movement]\nmovementType: Building\nfallingAccelerationDead: -1\n" +
            "[action_birth]\nbuildSpeed: 0\nspawnUnits: flagship(offsety=-4)\n" +
            "isActive: self.isInWater()\nisVisible: self.timeAlive(laterThanSeconds=1) and self.customTimer(withinSeconds=3)"
        write("start.ini", declaration)
        val ship = pack().units.getValue("flagship")
        assertEquals(0.0,ship.radius)
        assertEquals(MovementType.NONE,ship.movement.type)
        assertEquals(1.0,ship.rules?.delay)
        val action = assertNotNull(ship.modActions).actions.getValue("birth")
        assertEquals(0.0,action.buildTime)
        assertEquals(-4.0,action.spawns.single().y)
        assertNotNull(action.visible)
        for (bad in listOf("radius: -1","generation_delay: -1","maxHp: NaN")) {
            write("start.ini", declaration.replace(bad.substringBefore(':') + ": 0",bad))
            assertNull(report().content,bad)
        }
    }

    @Test fun resourcePricesAreAppliedToProductionUnlessExplicitlyOverridden() = fixture {
        val site = unit("factory", "isBuilding: true\nisPickableStartingUnit: true\n" +
            "canBuild_1_name: tender\n[resource_fuel]\ninitialValue: 7\n[global_resource_gr]\ninitialValue: 20")
        write("start.ini",site)
        fun product(price: String) = write("boat.ini",unit("tender","price: $price\nbuildSpeed: 0.02\n[movement]\nmovementType: LAND"))
        product("gr=10, fuel=2, credits=7")
        val types = pack().units
        write("start.ini", site.replace("canBuild_1_name","productionUnits"))
        assertEquals(10.0,pack().units.getValue("factory").buildOptions.getValue("tender").price?.get("gr"))
        assertEquals(7L,types.getValue("tender").build?.price)
        assertEquals(mapOf("gr" to 10.0,"fuel" to 2.0,"credits" to 7.0),types.getValue("factory").buildOptions.getValue("tender").price)
        write("start.ini",site.replace("canBuild_1_name", "canBuild_1_price: 8\ncanBuild_1_name"))
        assertEquals(mapOf("credits" to 8.0),pack().units.getValue("factory").buildOptions.getValue("tender").price)
        for (bad in listOf("missing=10","gr=-1","gr=2,gr=3","gr=NaN")) {
            product(bad)
            assertNull(report().content,bad)
        }
    }

    @Test fun sharedImagesHaveAnExplicitCatalogAndDoNotReadPackageFiles() = fixture {
        val names = listOf(
            "light_25.png", "light_50.png", "spark.png", "blank.png",
            "white_pixel.png", "glow_sharp.png", "glow_green.png", "shockwave_normal_128.png",
            "cone_inverted_normal_128.png", "ripple.png", "ripple_normal_128.png", "lighting_charge.png",
            "lighting_charge2.png", "lightning_shock.png", "beam1.png", "beam1_start.png",
            "beam1_end.png", "beam3.png", "area_guide.png", "debug_marker.png",
            "no_icon.png", "icon_on.png", "icon_off.png", "icon_build.png",
            "icon_upgrade.png", "icon_upgrade_top.png", "icon_downgrade.png", "icon_sell_top.png",
            "icon_nuke_stockpile.png", "icon_attack_point.png", "nano_turret.png", "turret_small.png",
            "small_laser_turret.png", "small_laser_turretT2.png", "large_turret.png", "mega_tank_turret.png",
            "mega_tank_turret2.png", "experimental_tank_turret3.png",
        )
        val source = unit("flagship","isPickableStartingUnit: true").replace("unit.png","SHARED:turret_small.png") +
            "image_shadow: AUTO\n[action_go]\naddResources: hp=1\niconImage: SHARED:icon_build.png\n"
        write("start.ini",source + names.mapIndexed { i, name -> "[effect_p$i]\nimage: SHARED:$name\n" }.joinToString(""))
        val content = pack()
        val ship = content.units.getValue("flagship")
        assertEquals(38,assertNotNull(ship.visuals).effects.size)
        assertEquals("turret_small.png",ship.imagePath.fileName.toString())
        assertNotNull(ship.shadowImagePath)
        assertTrue(content.sources.none { it.path.fileName.toString() in names })
        assertIs<ContentResult.Success<*>>(content.verifyStable())
        for (bad in listOf("missing.png","../blank.png","/blank.png","icon_build.png/..")) {
            write("start.ini",source.replace("icon_build.png",bad))
            assertNull(report().content,bad)
        }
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

    @Test fun deferredBuilderExpressionsRetainNativeArithmetic() = fixture {
        write("start.ini", unit("yard", "isBuilding: true\nprice: 80\nbuildSpeed: 0.1"))
        val base = pack()
        val core = LoadedContentPack(base.root, base.manifest, CoreModCatalog.CORE_PACK_ID, "Base", base.units, emptyList())
        for (value in listOf("0/0","1/0")) {
            write("start.ini",unit("helper","builtFrom_1_name: yard\nbuiltFrom_1_isVisible: if $value > 0\n" +
                "price: 40\nbuildSpeed: 0.1\n[movement]\nmovementType: LAND"))
            val mod = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(this)).value
            val result = ContentLoader.composeContentPacks(listOf(mod,core))
            if (value == "0/0") assertIs<ContentResult.Failure>(result)
            else assertTrue(assertIs<ContentResult.Success<LoadedContentSet>>(result).value.packages.any {
                it.degradation.any { issue -> issue.reason.contains("saturates") }
            })
        }
    }

    @Test fun zeroRadiusBuildingCanEnterScenario() = fixture {
        write("start.ini",unit("yard","isBuilding: true\nisPickableStartingUnit: true").replace("radius: 7","radius: 0"))
        val base = com.rustedwarfare.reforge.core.sim.CombatTestContent.scenario()
        val init = com.rustedwarfare.reforge.core.sim.SimulationContext.initialize(base.copy(unitDefinitions = base.unitDefinitions + pack().units))
        assertIs<com.rustedwarfare.reforge.core.sim.InitResult.Accepted>(init,init.toString()).context.close()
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

    @Test fun noneClearsReverseDependencyAndOptionalHintsRemainDiagnosed() = fixture {
        write("base.template",unit("base","builtFrom_1_name: missing\nbuiltFrom_1_pos: 0.5"))
        val flag = "copyFrom: base.template\nisPickableStartingUnit: true\nbuiltFrom_1_name: NONE"
        write("start.ini",unit("flagship",flag))
        assertNotNull(report().content)
        write("start.ini",unit("flagship",flag + "\nsoundOnMoveOrder: ping.ogg\nshowOnMinimapToEnemies: false") +
            "[attack]\nshowRangeUIGuide: true")
        val hints = report()
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,hints.compatibility,hints.issues.toString())
        for (key in listOf("soundOnMoveOrder","showOnMinimapToEnemies","showRangeUIGuide"))
            assertTrue(hints.issues.any { it.field == key })
        write("start.ini",unit("flagship",flag + "\nbuiltFrom_1_unknownPrice: 1"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        write("start.ini",unit("flagship",flag + "\nunknownPrice: 1"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun danglingReverseBuildIsQuarantinedOnlyWhileUnreachable() = fixture {
        write("draft.ini", unit("draft", "builtFrom_1_pos: 1"))
        assertEquals(setOf("flagship"), pack().units.keys)
        assertTrue(report().issues.any { it.file == "draft.ini" && it.severity == PackSeverity.WARNING })
        write("start.ini", unit("flagship", "isPickableStartingUnit: true\naction_1_spawnUnits: draft"))
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
    }

    @Test fun longPoseIsSparseAndScaledTimeMustBeFinite() = fixture {
        fun save(multiplier: String) = write("start.ini",unit("flagship","isPickableStartingUnit: true") +
            "[animation_idle]\nonActions: idle\nKeyframeTimeScale: $multiplier\nbody_100000s: {dir:0}\n")
        save("1")
        val clip = assertNotNull(pack().units.getValue("flagship").visuals).animations.single()
        assertEquals(6000000f,clip.duration)
        assertEquals(1,clip.tracks.single().keys.size)
        save("3e38")
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun blankArmKeepsItsDecalAnchorWithoutAFile() = fixture {
        fun scenario(image: String) = write("start.ini",unit("flagship","isPickableStartingUnit: true") +
            "[arm_1]\nx: 30\ny: 10\nimage_end: $image\n[decal_mark]\nimage: unit.png\nbasePositionFromLegEnd: arm1\n")
        scenario("SHARED:blank.png")
        val rig = assertNotNull(pack().units.getValue("flagship").visuals)
        assertEquals(30f,rig.limbs.single().x)
        assertNull(rig.limbs.single().image)
        assertEquals("arm1",rig.decals.single().anchor)
        scenario("SHARED:other.png")
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun abstractParentDoesNotDisableItsDescendants() = fixture {
        write("parent.ini",unit("parent","dont_load: true"))
        write("mid.template","[core]\ncopyFrom: parent.ini\n")
        write("start.ini","[core]\ncopyFrom: mid.template\nname: flagship\nisPickableStartingUnit: true")
        assertEquals(setOf("flagship"),pack().units.keys)
        write("parent.ini",unit("parent","dont_load: true\nunknownPower: true"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun validateCapabilitiesAndTreatZeroFitAsUnscaled() = fixture {
        for (key in listOf("nanoRangeForRepair: broken","nanoRangeForReclaim: 40",
                "transportUnitsBlockOtherTransports: maybe","transportUnitsOnTeamChangeKeepCurrentTeam: true")) {
            write("start.ini",unit("flagship","isPickableStartingUnit: true\n$key"))
            assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility,key)
        }
    }

    @Test fun zeroFitKeepsImageScaleAndLongSparseKeysStayFinite() = fixture {
        write("start.ini",unit("flagship") + "scaleImagesTo: 0\nimageScale: 1.5\n")
        assertEquals(1.5,pack().units.getValue("flagship").imageScale)
        write("start.ini",unit("flagship") + "[animation_pose]\nbody_1000000s: {dir:0}\n")
        assertEquals(60_000_000f,pack().units.getValue("flagship").visuals!!.animations.single().duration)
    }

}
