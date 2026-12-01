package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.internal.ContentPackReader
import org.hjson.JsonValue
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.*

class EngP021001ContentDeepeningTest {
    private fun pngBytes(width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, 0xFF336699.toInt())
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        return out.toByteArray()
    }

    @Test
    fun `reforge core pack declares 115 of 115 units with type unit and satisfies all high-tier rules and lazy AI introspection`() {
        val manifestUrl = requireNotNull(
            ContentLoader::class.java.classLoader.getResource(CoreModCatalog.CORE_PACK_RESOURCE_PATH),
        )
        val manifestText = manifestUrl.readText(Charsets.UTF_8)
        val parsed = JsonValue.readJSON(manifestText).asObject()
        val entries = parsed.get("units").asArray()
        assertEquals(115, entries.size())
        for (entry in entries) {
            val obj = entry.asObject()
            assertEquals("unit", obj.get("type").asString(), "Every reforge:core entry must use unified type=unit: ${obj.get("file")}")
        }

        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        assertEquals(115, pack.units.size)

        // Verify all 24 migrated high-tier units match their exact rule contracts and unvalidated fields like fogOfWarSightRange
        for (id in listOf("nautilusSubmarine", "nautilusSubmarineSurface", "nautilusSubmarineLand")) {
            val def = pack.units.getValue(id)
            assertTrue(NautilusRules.supports(def), "NautilusRules.supports failed for $id")
            assertEquals(24, def.fogOfWarSightRange, "$id fogOfWarSightRange")
            assertEquals(24, def.aiIntrospection().fogOfWarSightRange, "$id aiIntrospection fogOfWarSightRange")
        }
        for (id in listOf("robotCrab", "robotCrabWater")) {
            val def = pack.units.getValue(id)
            assertTrue(ScoutBotRules.supports(def), "ScoutBotRules.supports failed for $id")
            assertEquals(22, def.fogOfWarSightRange, "$id fogOfWarSightRange")
            assertEquals(22, def.aiIntrospection().fogOfWarSightRange, "$id aiIntrospection fogOfWarSightRange")
        }
        val spider = pack.units.getValue(ModularSpiderRules.ID)
        assertTrue(ModularSpiderRules.supportsChassis(spider), "ModularSpiderRules.supportsChassis failed")
        assertTrue(ModularSpiderRules.supportsWork(spider), "ModularSpiderRules.supportsWork failed")
        assertEquals(19, spider.fogOfWarSightRange)
        assertEquals(19, spider.aiIntrospection().fogOfWarSightRange)
        var spiderModuleCount = 0
        for ((id, def) in pack.units) {
            if (id.startsWith("modularSpider_")) {
                spiderModuleCount++
                assertTrue(ModularSpiderRules.supportsModule(def), "ModularSpiderRules.supportsModule failed for $id")
                assertEquals(5, def.fogOfWarSightRange, "$id fogOfWarSightRange must remain 5 (not default 15)")
                assertEquals(5, def.aiIntrospection().fogOfWarSightRange, "$id aiIntrospection fogOfWarSightRange")
            }
        }
        assertEquals(18, spiderModuleCount)

        // Verify lazy cached aiIntrospection() returns the exact same immutable instance across calls
        for (def in pack.units.values) {
            val first = def.aiIntrospection()
            val second = def.aiIntrospection()
            assertSame(first, second, "aiIntrospection() must be lazily cached for ${def.id}")
        }
    }

    @Test
    fun `custom non-vanilla PNG dimensions load cleanly for attachment, submersible, and ground-launch units`() {
        val dir = Files.createTempDirectory("p021-001-custom-dims-")
        try {
            val assets = dir.resolve("assets").createDirectories()
            // Deliberately non-vanilla odd dimensions (nothing like 81x113, 42x90, 24x21, 1x1)
            assets.resolve("body.png").writeBytes(pngBytes(73, 59))
            assets.resolve("dead.png").writeBytes(pngBytes(67, 53))
            assets.resolve("shadow.png").writeBytes(pngBytes(71, 61))
            assets.resolve("turret.png").writeBytes(pngBytes(19, 31))
            assets.resolve("slot-ui.png").writeBytes(pngBytes(97, 83))
            assets.resolve("leg.png").writeBytes(pngBytes(13, 47))
            assets.resolve("foot.png").writeBytes(pngBytes(23, 29))
            assets.resolve("mod.png").writeBytes(pngBytes(37, 41))

            // 1. Custom attachment chassis + empty slot + weapon module with non-vanilla PNG sizes
            dir.resolve("custom_slot.json").writeText(
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "mass": 1000, "name": "customEmptySlot", "price": 100, "maxHp": 500, "radius": 12,
                    "isUnselectable": true, "canNotBeDirectlyAttacked": true
                  },
                  "graphics": { "image": "assets/mod.png", "total_frames": 1 },
                  "actions": [
                    { "name": "installCannon", "convertTo": "customCannonMod", "price": 500, "buildSpeed": 0, "setBuilt": 0 }
                  ]
                }
                """.trimIndent(),
            )
            dir.resolve("custom_mod.json").writeText(
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "mass": 1000, "name": "customCannonMod", "price": 500, "maxHp": 800, "radius": 12,
                    "isUnselectable": true, "selfBuildRate": 0.002,
                    "attachmentParentSpeed": 0.5, "attachmentParentSpeedPriority": 1, "attachmentParentSpeedReadyOnly": false
                  },
                  "graphics": { "image": "assets/mod.png", "image_turret": "assets/turret.png", "total_frames": 1 },
                  "attack": { "canAttackLandUnits": true, "canAttackFlyingUnits": false, "maxAttackRange": 250, "shootDelay": 40, "turretSize": 12, "turretTurnSpeed": 3 },
                  "weapons": [ { "name": "1", "x": 0, "y": 0, "projectile": "1" } ],
                  "projectiles": [ { "name": "1", "directDamage": 50, "life": 60, "speed": 8 } ],
                  "actions": [
                    { "name": "cancel", "convertTo": "customEmptySlot", "refundCredits": 500, "addAllActionCooldownsTime": 60 },
                    { "name": "reclaim", "convertTo": "customEmptySlot", "refundCredits": 250, "buildSpeed": 90 }
                  ]
                }
                """.trimIndent(),
            )
            dir.resolve("custom_chassis.json").writeText(
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "mass": 20000, "name": "customCarrierWalker", "price": 12000, "buildSpeed": 0.0005,
                    "maxHp": 5000, "radius": 34, "fogOfWarSightRange": 16
                  },
                  "graphics": {
                    "image": "assets/body.png", "image_shadow": "assets/shadow.png",
                    "image_wreak": "assets/dead.png", "image_slotUi": "assets/slot-ui.png", "total_frames": 1
                  },
                  "movement": { "movementType": "OVER_CLIFF_WATER", "moveSpeed": 0.7, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.05, "maxTurnSpeed": 1.0, "turnAcceleration": 0.1 },
                  "attachment_slot1": { "x": 0, "y": 10, "idleDir": 0, "onCreateSpawnUnitOf": "customEmptySlot" },
                  "leg_1": { "x": -20, "y": 10, "attach_x": -8, "attach_y": 5, "moveSpeed": 2.0, "heightSpeed": 0.5, "image_leg": "assets/leg.png", "image_foot": "assets/foot.png" },
                  "leg_2": { "x": 20, "y": 10, "attach_x": 8, "attach_y": 5, "moveSpeed": 2.0, "heightSpeed": 0.5, "image_leg": "assets/leg.png", "image_foot": "assets/foot.png" }
                }
                """.trimIndent(),
            )
            // 2. Custom submersible + ground-launch payload unit with non-vanilla PNG sizes
            dir.resolve("custom_sub.json").writeText(
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "mass": 8000, "name": "customSubLauncher", "price": 5000, "buildSpeed": 0.001,
                    "maxHp": 2000, "radius": 24, "image": "assets/body.png", "image_dead": "assets/dead.png"
                  },
                  "movement": { "movementType": "WATER", "moveSpeed": 0.6, "maxTurnSpeed": 1.2, "targetHeight": -6 },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 200, "shootDelay": 60 },
                  "weapons": [
                    { "name": "1", "x": 0, "y": 10, "projectile": "torpedo" },
                    { "name": "launcher", "x": 0, "y": 5, "canShoot": false, "invisible": true, "projectile": "dropPod", "limitingRange": 360 }
                  ],
                  "projectiles": [
                    { "name": "torpedo", "directDamage": 40, "life": 120, "speed": 4 },
                    { "name": "dropPod", "directDamage": 0, "life": 0, "spawnProjectilesOnEndOfLife": "podPayload" },
                    { "name": "podPayload", "directDamage": 10, "life": 80, "speed": 3, "targetGround": true, "spawnUnit": "customCarrierWalker" }
                  ],
                  "actions": [
                    { "name": "dropWalker", "price": 100, "buildSpeed": "2s", "fireTurretXAtGround": "launcher", "fireTurretXAtGround_onlyOverPassableTileOf": "HOVER", "addActionCooldownTime": "10s" }
                  ]
                }
                """.trimIndent(),
            )
            val chassis = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadCoreUnit(dir.resolve("custom_chassis.json"))).value
            assertEquals(1, chassis.attachmentLayout?.slots?.size)
            assertEquals(2, chassis.mech?.legs?.size)

            val slot = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadCoreUnit(dir.resolve("custom_slot.json"))).value
            val slotModule = assertNotNull(slot.attachmentModule)
            assertTrue(slotModule.empty)
            assertEquals("customCannonMod", slotModule.installs.single().targetTypeId)

            val mod = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadCoreUnit(dir.resolve("custom_mod.json"))).value
            assertEquals(AttachmentSpeed(0.5, 1, false), mod.attachmentModule?.parentSpeed)

            val sub = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadCoreUnit(dir.resolve("custom_sub.json"))).value
            assertNotNull(sub.movement.submersible)
            val launch = sub.customActions?.actions?.single()?.groundLaunch
            assertNotNull(launch)
            assertEquals("customCarrierWalker", launch.payloadUnitTypeId)
            assertEquals(360.0, launch.range)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `single-pack read session deduplicates shared PNG decoding and preserves symlink and TOCTOU defenses`() {
        val dir = Files.createTempDirectory("p021-001-session-dedup-")
        try {
            val sharedPng = dir.resolve("shared.png")
            sharedPng.writeBytes(pngBytes(32, 32))
            val unitEntries = (1..10).map { idx ->
                val file = "u$idx.json"
                dir.resolve(file).writeText(
                    """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "mass": 100, "name": "unit$idx", "maxHp": 100, "radius": 10 },
                      "graphics": { "image": "shared.png", "image_wreak": "shared.png", "image_turret": "shared.png", "image_shadow": "shared.png", "total_frames": 1 },
                      "movement": { "movementType": "LAND", "moveSpeed": 1.0, "maxTurnSpeed": 2.0 },
                      "attack": { "canAttackLandUnits": true, "maxAttackRange": 120, "shootDelay": 40 },
                      "weapons": [ { "name": "1", "x": 0, "y": 0, "projectile": "1" } ],
                      "projectiles": [ { "name": "1", "directDamage": 10, "life": 40, "speed": 5 } ]
                    }
                    """.trimIndent(),
                )
                """{ "type": "unit", "file": "$file" }"""
            }
            dir.resolve("pack.json").writeText(
                """
                {
                  "format": "rw-reforge.content-pack.v2",
                  "id": "test:dedup",
                  "name": "Dedup Test Pack",
                  "units": [ ${unitEntries.joinToString(",")} ]
                }
                """.trimIndent(),
            )

            var decodes = -1
            var realPaths = -1
            val pack = ContentPackReader.read(dir, verifyFinalStability = true) { pngDecodes, realPathCalls ->
                decodes = pngDecodes
                realPaths = realPathCalls
            }
            assertEquals(10, pack.units.size)
            assertEquals(1, decodes, "10 units sharing 1 PNG across 4 slots (40 references) must decode PNG exactly once")
            assertTrue(realPaths <= 15, "Path checks must be deduplicated within a pack read (actual=$realPaths)")

            // Measure full reforge:core unique PNG decode deduplication
            val coreUrl = requireNotNull(ContentLoader::class.java.classLoader.getResource(CoreModCatalog.CORE_PACK_RESOURCE_PATH))
            if (coreUrl.toURI().scheme.equals("file", ignoreCase = true)) {
                var coreDecodes = -1
                val startNs = System.nanoTime()
                val corePack = ContentPackReader.read(Path.of(coreUrl.toURI()), verifyFinalStability = true) { pngDecodes, _ ->
                    coreDecodes = pngDecodes
                }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
                val uniquePngSources = corePack.sources.count { it.path.fileName.toString().endsWith(".png", ignoreCase = true) }
                assertEquals(uniquePngSources, coreDecodes, "Each unique PNG in reforge:core must be decoded exactly once (unique=$uniquePngSources, decodes=$coreDecodes)")
                assertTrue(coreDecodes < 300, "Deduplicated PNG decodes must stay far below legacy ~900 decodes (actual=$coreDecodes, elapsedMs=$elapsedMs)")
            }

            // TOCTOU tamper detection: modifying any captured source file after load must fail verifyStable()
            val originalBytes = Files.readAllBytes(sharedPng)
            sharedPng.writeBytes(pngBytes(32, 32).also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() })
            assertIs<ContentResult.Failure>(pack.verifyStable(), "TOCTOU tamper after load must fail verifyStable()")
            sharedPng.writeBytes(originalBytes)
            assertIs<ContentResult.Success<Unit>>(pack.verifyStable(), "Restored file must pass verifyStable()")

            // Path traversal rejection
            val escapeDir = Files.createTempDirectory("p021-001-escape-")
            try {
                escapeDir.resolve("pack.json").writeText(
                    """
                    {
                      "format": "rw-reforge.content-pack.v2",
                      "id": "test:escape",
                      "name": "Escape Test",
                      "units": [ { "type": "unit", "file": "../shared.png" } ]
                    }
                    """.trimIndent(),
                )
                val escapeResult = ContentLoader.loadContentPack(escapeDir)
                assertEquals(ContentErrorCode.BAD_REFERENCE, assertIs<ContentResult.Failure>(escapeResult).error.code)
            } finally {
                escapeDir.toFile().deleteRecursively()
            }

            // Symlink rejection (when OS allows creating symbolic links)
            val symDir = Files.createTempDirectory("p021-001-symlink-")
            try {
                val outside = Files.createTempFile("p021-001-outside-", ".png")
                outside.writeBytes(pngBytes(16, 16))
                val link = symDir.resolve("linked.png")
                val linkCreated = try {
                    Files.createSymbolicLink(link, outside)
                    true
                } catch (_: Exception) {
                    false
                }
                if (linkCreated) {
                    symDir.resolve("u.json").writeText(
                        """
                        {
                          "format": "rw-reforge.unit.v2",
                          "core": { "mass": 100, "name": "symUnit", "maxHp": 100, "radius": 10 },
                          "graphics": { "image": "linked.png", "total_frames": 1 },
                          "movement": { "movementType": "LAND", "moveSpeed": 1.0, "maxTurnSpeed": 2.0 }
                        }
                        """.trimIndent(),
                    )
                    symDir.resolve("pack.json").writeText(
                        """
                        {
                          "format": "rw-reforge.content-pack.v2",
                          "id": "test:sym",
                          "name": "Symlink Test",
                          "units": [ { "type": "unit", "file": "u.json" } ]
                        }
                        """.trimIndent(),
                    )
                    val symResult = ContentLoader.loadContentPack(symDir)
                    assertEquals(ContentErrorCode.BAD_REFERENCE, assertIs<ContentResult.Failure>(symResult).error.code)
                }
                Files.deleteIfExists(outside)
            } finally {
                symDir.toFile().deleteRecursively()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `built-in reforge core pack cache reuses immutable instances across directory and JAR modes`() {
        ContentLoader.resetBuiltInCoreCacheForTest()
        try {
            val firstPack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
            val secondPack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
            assertSame(firstPack, secondPack, "Directory-mode loadBuiltInCorePack() must reuse cached immutable pack")

            val firstSet = assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadBuiltInCoreContentSet()).value
            val secondSet = assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.composeContentPacks(listOf(firstPack))).value
            assertSame(firstSet, secondSet, "Single-pack composeContentPacks() must reuse cached immutable LoadedContentSet")

            // Immutability check
            assertFailsWith<UnsupportedOperationException> {
                @Suppress("UNCHECKED_CAST")
                (firstPack.units as MutableMap<String, UnitDefinition>).clear()
            }
            assertFailsWith<UnsupportedOperationException> {
                @Suppress("UNCHECKED_CAST")
                (firstSet.units as MutableMap<String, UnitDefinition>).clear()
            }

            // Package reforge:core into a temporary JAR and verify jar: URI staging & process-level caching
            val coreUrl = requireNotNull(ContentLoader::class.java.classLoader.getResource(CoreModCatalog.CORE_PACK_RESOURCE_PATH))
            if (coreUrl.toURI().scheme.equals("file", ignoreCase = true)) {
                val coreRoot = Path.of(coreUrl.toURI()).parent
                val jarFile = Files.createTempFile("p021-001-core-", ".jar")
                try {
                    ZipOutputStream(Files.newOutputStream(jarFile)).use { zos ->
                        Files.walk(coreRoot).use { stream ->
                            stream.filter { Files.isRegularFile(it) }.forEach { file ->
                                val rel = coreRoot.relativize(file).toString().replace('\\', '/')
                                zos.putNextEntry(ZipEntry("content/reforge-core/$rel"))
                                zos.write(Files.readAllBytes(file))
                                zos.closeEntry()
                            }
                        }
                    }
                    val jarManifestUri = URI("jar:${jarFile.toUri()}!/${CoreModCatalog.CORE_PACK_RESOURCE_PATH}")
                    ContentLoader.resetBuiltInCoreCacheForTest()
                    // Verify failed JAR URI does not poison cache and allows subsequent valid JAR load
                    val badJar = Files.createTempFile("p021-001-bad-", ".jar")
                    try {
                        ZipOutputStream(Files.newOutputStream(badJar)).use { zos ->
                            zos.putNextEntry(ZipEntry("content/reforge-core/pack.json"))
                            zos.write("{ invalid json".toByteArray(Charsets.UTF_8))
                            zos.closeEntry()
                        }
                        val badUri = URI("jar:${badJar.toUri()}!/${CoreModCatalog.CORE_PACK_RESOURCE_PATH}")
                        assertIs<ContentResult.Failure>(ContentLoader.loadBuiltInCorePackFromUriForTest(badUri))
                        assertTrue(Files.deleteIfExists(badJar), "Closed ZipFileSystem must allow immediate deletion of JAR on Windows")
                    } finally {
                        Files.deleteIfExists(badJar)
                    }

                    val jarPack1 = assertIs<ContentResult.Success<LoadedContentPack>>(
                        ContentLoader.loadBuiltInCorePackFromUriForTest(jarManifestUri),
                    ).value
                    val jarPack2 = assertIs<ContentResult.Success<LoadedContentPack>>(
                        ContentLoader.loadBuiltInCorePackFromUriForTest(jarManifestUri),
                    ).value
                    assertSame(jarPack1, jarPack2, "JAR-mode loadBuiltInCorePack() must reuse cached immutable pack without re-staging")
                    assertEquals(115, jarPack1.units.size)
                    assertEquals(jarPack1.root, jarPack2.root)
                    assertTrue(Files.deleteIfExists(jarFile), "Closed ZipFileSystem must release JAR file handle immediately after staging")
                } finally {
                    ContentLoader.resetBuiltInCoreCacheForTest()
                    Files.deleteIfExists(jarFile)
                }
            }
        } finally {
            ContentLoader.resetBuiltInCoreCacheForTest()
        }
    }
}
