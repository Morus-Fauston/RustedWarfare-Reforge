package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.rustedwarfare.reforge.client.assets.PreparedVisualAssets
import com.rustedwarfare.reforge.client.render.SandboxGraphics
import com.rustedwarfare.reforge.client.session.SandboxMode
import com.rustedwarfare.reforge.client.session.SandboxOptions
import com.rustedwarfare.reforge.client.render.SandboxRenderResources
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.render.SpecialVisualEffects
import com.rustedwarfare.reforge.client.assets.VisualAssetSelection
import com.rustedwarfare.reforge.client.assets.VisualAssetSource
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.Deflater
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Tag("gl-visual")
class EngP019005DualTrackVisualAssetsTest {
    @Test
    fun `placeholder profile extracts all four charge effects and directional shield cleanly`() {
        val root = Files.createTempDirectory("p019-005-placeholder-")
        try {
            val selection = VisualAssetSelection(VisualAssetSource.PLACEHOLDER, root.resolve("missing"))
            val prepared = PcPlaceholderVisualAssets().prepare(selection)
            assertEquals(
                SpecialVisualEffects.ALL_EFFECT_IDS.toSet(),
                prepared.sharedEffects.keys,
                "Placeholder visual assets must prepare all P019-005 charge effects + directional shield",
            )
            for ((id, path) in prepared.sharedEffects) {
                assertTrue(Files.isRegularFile(path), "Missing prepared placeholder texture for $id at $path")
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `when local Steam original assets exist, bundled PC profile extracts all charge effects and directional shield cleanly`() {
        val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
        if (!Files.isRegularFile(steamRoot.resolve("game-lib.jar"))) return
        ResourceImagePackApplicationFixture().use { fixture ->
            val options = WindowsLaunchOptions.parse(
                arrayOf("--mode", "sandbox", "--original-assets", steamRoot.toString()),
                fixture.root,
            )
            val backend = PcVisualAssetSettings(
                fixture.store,
                fixture.cache,
                fixture.root,
                options,
            )
            val prepared = backend.prepare(backend.initialSelection)
            prepared.verifyForPublication()
            assertEquals(
                SpecialVisualEffects.ALL_EFFECT_IDS.toSet(),
                prepared.sharedEffects.keys,
                "Original Steam visual assets must extract all P019-005 charge effects + directional shield",
            )
            for ((id, path) in prepared.sharedEffects) {
                assertTrue(Files.isRegularFile(path), "Missing prepared original texture for $id at $path")
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "P019_GL_OUT_DIR", matches = ".+")
    fun `render 005 special visual effects in real GL across placeholder and original tracks`() {
        val outDir = Path.of(System.getenv("P019_GL_OUT_DIR"))
        Files.createDirectories(outDir)
        val (pack, tempDir) = buildShowcasePack()
        try {
            val scenario = buildShowcaseScenario(pack)

            val phRoot = Files.createTempDirectory("p019-005-gl-ph-")
            try {
                val phAssets = PcPlaceholderVisualAssets().prepare(
                    VisualAssetSelection(VisualAssetSource.PLACEHOLDER, phRoot.resolve("missing")),
                )
                renderTrackShowcase(scenario, phAssets, tempDir, outDir.resolve("placeholder-005-specials.png"))
            } finally {
                phRoot.toFile().deleteRecursively()
            }

            val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
            if (Files.isRegularFile(steamRoot.resolve("game-lib.jar"))) {
                ResourceImagePackApplicationFixture().use { fixture ->
                    val options = WindowsLaunchOptions.parse(
                        arrayOf("--mode", "sandbox", "--original-assets", steamRoot.toString()),
                        fixture.root,
                    )
                    val origAssets = PcVisualAssetSettings(
                        fixture.store,
                        fixture.cache,
                        fixture.root,
                        options,
                    ).prepare(
                        PcVisualAssetSettings(fixture.store, fixture.cache, fixture.root, options).initialSelection,
                    )
                    renderTrackShowcase(scenario, origAssets, tempDir, outDir.resolve("original-005-specials.png"))
                }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun renderTrackShowcase(
        scenario: Scenario,
        visuals: PreparedVisualAssets,
        packDir: Path,
        outFile: Path,
    ) {
        val renderResources = SandboxRenderResources.from(scenario).withVisuals(visuals)
        var capturedError: Throwable? = null
        val config = Lwjgl3ApplicationConfiguration().apply {
            setInitialVisible(false)
            setWindowedMode(1280, 720)
            disableAudio(true)
            setTitle("P019-005 GL Showcase")
        }
        Lwjgl3Application(
            object : ApplicationAdapter() {
                private var rendered = false
                private var batch: SpriteBatch? = null
                private var graphics: SandboxGraphics? = null
                private var session: SandboxSession? = null

                override fun create() {
                    try {
                        val s = SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG))
                        for (t in 0 until 45) {
                            s.tick(publishRenderFrame = true)
                            val obs = s.frame.observation
                            if (t >= 22 && obs.weapons.count { (it.warmup ?: 0.0) > 10.0 } >= 3 &&
                                obs.projectiles.any { it.appearance.imageKey != null }
                            ) {
                                break
                            }
                        }
                        val debugObs = s.frame.observation
                        require(debugObs.weapons.count { (it.warmup ?: 0.0) > 10.0 } >= 3) {
                            "Expected >=3 warming weapons, got weapons=${debugObs.weapons.map { "${it.unitId}:${it.weaponName}=${it.warmup}/${it.cooldown}" }}"
                        }
                        require(debugObs.projectiles.any { it.appearance.imageKey != null }) {
                            "Expected custom-sprite projectile in flight, got projectiles=${debugObs.projectiles}"
                        }
                        val g = SandboxGraphics.load(renderResources, packDir, fullBattlefield = true)
                        g.projection.zoomAt(640.0, 360.0, scroll = -2.6, keepCenter = true)
                        g.projection.centerOn(Position(460.0, 415.0))
                        session = s
                        graphics = g
                        batch = SpriteBatch()
                    } catch (t: Throwable) {
                        capturedError = t
                        Gdx.app.exit()
                    }
                }

                override fun render() {
                    if (rendered || capturedError != null) {
                        Gdx.app.exit()
                        return
                    }
                    rendered = true
                    try {
                        val s = checkNotNull(session)
                        val g = checkNotNull(graphics)
                        val b = checkNotNull(batch)
                        val cam = OrthographicCamera().apply {
                            setToOrtho(false, 1280f, 720f)
                            update()
                        }
                        Gdx.gl.glClearColor(0.06f, 0.11f, 0.08f, 1f)
                        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
                        b.projectionMatrix = cam.combined
                        b.begin()
                        g.drawTerrain(b, s.frame)
                        g.drawEntities(b, s.frame, null, emptySet())
                        b.end()
                        val pixmap = Pixmap.createFromFrameBuffer(0, 0, 1280, 720)
                        try {
                            PixmapIO.writePNG(
                                Gdx.files.absolute(outFile.toAbsolutePath().toString()),
                                pixmap,
                                Deflater.DEFAULT_COMPRESSION,
                                true,
                            )
                        } finally {
                            pixmap.dispose()
                        }
                    } catch (t: Throwable) {
                        capturedError = t
                    } finally {
                        Gdx.app.exit()
                    }
                }

                override fun dispose() {
                    batch?.dispose()
                    graphics?.close()
                    session?.close()
                }
            },
            config,
        )
        capturedError?.let { throw AssertionError("GL showcase render failed for $outFile", it) }
        assertTrue(Files.isRegularFile(outFile) && Files.size(outFile) > 4096L, "Expected non-empty GL PNG at $outFile")
    }

    private fun buildShowcasePack(): Pair<LoadedContentPack, Path> {
        val dir = Files.createTempDirectory("p019-005-showcase-")
        val sampleImg = BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB)
        for (name in listOf(
            "body.png", "dead.png", "turret.png", "arm1.png", "arm2.png", "leg.png", "foot.png",
            "shield.png", "lighting_charge.png", "lighting_charge2.png", "laser_tank_charge.png", "light_25.png",
        )) {
            ImageIO.write(sampleImg, "png", dir.resolve(name).toFile())
        }
        val files = mapOf(
            "experimentalHoverTank.json" to """
            {
              "format": "rw-reforge.unit.v2",
              "core": { "name": "experimentalHoverTank", "maxHp": 6000, "mass": 6000, "radius": 24, "price": 8000, "buildSpeed": 0.001 },
              "abilities": [{ "name": "shield", "type": "shield", "maximum": 1200, "directional": true }],
              "graphics": { "image": "body.png", "image_wreak": "dead.png", "image_turret": "turret.png", "image_shield": "shield.png", "total_frames": 1 },
              "movement": { "movementType": "HOVER", "moveSpeed": 0.8, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.05, "maxTurnSpeed": 1.5, "turnAcceleration": 0.1 },
              "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 450, "shootDelay": 40, "turretSize": 10, "turretTurnSpeed": 99 },
              "weapons": [{ "name": "main", "x": 0, "y": 8, "projectile": "heavy", "chargeEffectImage": "lighting_charge2.png", "warmup": 28 }],
              "projectiles": [{ "name": "heavy", "directDamage": 10, "life": 60, "speed": 6.0 }]
            }
            """,
            "experimentalGunship.json" to """
            {
              "format": "rw-reforge.unit.v2",
              "core": { "name": "experimentalGunship", "maxHp": 7000, "mass": 7000, "radius": 26, "price": 9000, "buildSpeed": 0.001 },
              "graphics": { "image": "body.png", "image_wreak": "dead.png", "image_turret": "turret.png", "image_arm1": "arm1.png", "image_arm2": "arm2.png", "total_frames": 1 },
              "arms": [
                { "name": "1", "x": -29, "y": -22, "image_end": "arm1.png" },
                { "name": "2", "x": -34, "y": 19, "copyFrom": "1" },
                { "name": "3", "x": 29, "y": -22, "copyFrom": "1", "drawDirOffset": 180 },
                { "name": "4", "x": 34, "y": 19, "copyFrom": "1", "drawDirOffset": 180 },
                { "name": "7", "x": 0, "y": -17, "image_end": "arm2.png" }
              ],
              "movement": { "movementType": "HOVER", "moveSpeed": 1.2, "moveAccelerationSpeed": 0.06, "moveDecelerationSpeed": 0.06, "maxTurnSpeed": 2.0, "turnAcceleration": 0.1, "targetHeight": 20 },
              "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 450, "shootDelay": 40, "turretSize": 12, "turretTurnSpeed": 99 },
              "weapons": [{ "name": "main", "x": 0, "y": 10, "projectile": "heavy", "chargeEffectImage": "lighting_charge2.png", "warmup": 28 }],
              "projectiles": [{ "name": "heavy", "directDamage": 10, "life": 60, "speed": 6.0 }]
            }
            """,
            "experimentalSpider.json" to """
            {
              "format": "rw-reforge.unit.v2",
              "core": { "name": "experimentalSpider", "maxHp": 8000, "mass": 8000, "radius": 28, "price": 10000, "buildSpeed": 0.001 },
              "graphics": { "image": "body.png", "image_wreak": "dead.png", "image_turret": "turret.png", "total_frames": 1 },
              "movement": { "movementType": "OVER_CLIFF", "moveSpeed": 0.8, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.05, "maxTurnSpeed": 1.5, "turnAcceleration": 0.1 },
              "legs": [
                { "name": "1", "x": -52, "y": 42, "attach_x": -20, "attach_y": 16, "image_leg": "leg.png", "image_foot": "foot.png", "moveWarmUp": "0.1s" },
                { "name": "2", "x": 52, "y": 42, "attach_x": 20, "attach_y": 16 },
                { "name": "3", "x": -60, "y": 0, "attach_x": -22, "attach_y": 0 },
                { "name": "4", "x": 60, "y": 0, "attach_x": 22, "attach_y": 0 },
                { "name": "5", "x": -52, "y": -42, "attach_x": -20, "attach_y": -16 },
                { "name": "6", "x": 52, "y": -42, "attach_x": 20, "attach_y": -16 }
              ],
              "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 450, "shootDelay": 40, "turretSize": 12, "turretTurnSpeed": 99 },
              "weapons": [{ "name": "mainCannon", "x": 0, "y": 10, "projectile": "heavy", "chargeEffectImage": "lighting_charge.png", "warmup": 28 }],
              "projectiles": [{ "name": "heavy", "directDamage": 10, "life": 60, "speed": 6.0 }]
            }
            """,
            "c_laserTank.json" to """
            {
              "format": "rw-reforge.unit.v2",
              "core": { "name": "c_laserTank", "maxHp": 1200, "mass": 2500, "radius": 16, "price": 1800, "buildSpeed": 0.002 },
              "graphics": { "image": "body.png", "image_wreak": "dead.png", "image_turret": "turret.png", "total_frames": 1 },
              "movement": { "movementType": "LAND", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.05, "maxTurnSpeed": 2.0, "turnAcceleration": 0.1 },
              "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 450, "shootDelay": 8, "turretSize": 8, "turretTurnSpeed": 99 },
              "weapons": [
                { "name": "barrel", "x": 0, "y": 8, "projectile": "laser", "chargeEffectImage": "laser_tank_charge.png", "warmup": 28 },
                { "name": "laserBolt", "x": 0, "y": 10, "projectile": "laser" }
              ],
              "projectiles": [{ "name": "laser", "directDamage": 5, "life": 80, "speed": 5.5, "image": "light_25.png" }]
            }
            """,
            "c_tank.json" to """
            {
              "format": "rw-reforge.unit.v2",
              "core": { "name": "c_tank", "maxHp": 50000, "mass": 5000, "radius": 16, "price": 500, "buildSpeed": 0.002 },
              "graphics": { "image": "body.png", "image_wreak": "dead.png", "image_turret": "turret.png", "total_frames": 1 },
              "movement": { "movementType": "LAND", "moveSpeed": 0.0, "moveAccelerationSpeed": 0.0, "moveDecelerationSpeed": 0.0, "maxTurnSpeed": 0.0, "turnAcceleration": 0.0 },
              "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 380, "shootDelay": 6, "turretSize": 8, "turretTurnSpeed": 99 },
              "weapons": [{ "name": "main", "x": 0, "y": 4, "projectile": "tap" }],
              "projectiles": [{ "name": "tap", "directDamage": 60, "life": 80, "speed": 18.0 }]
            }
            """,
        )
        for ((name, content) in files) {
            Files.writeString(dir.resolve(name), content.trimIndent())
        }
        val unitEntries = files.keys.joinToString(",\n") { """{ "type": "unit", "file": "$it" }""" }
        Files.writeString(
            dir.resolve("pack.json"),
            """
            {
              "format": "rw-reforge.content-pack.v2",
              "id": "test:p019-005-showcase",
              "name": "P019-005 Showcase",
              "units": [$unitEntries]
            }
            """.trimIndent(),
        )
        val result = ContentLoader.loadContentPack(dir)
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(result, "Failed to load showcase pack: $result").value
        return pack to dir
    }

    private fun buildShowcaseScenario(pack: LoadedContentPack): Scenario {
        val w = 60
        val h = 40
        val empty = BooleanArray(w * h)
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h) { 1 },
            blocking = BlockingGrid(w, h, empty),
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { true }),
            hoverBlockingOverride = BlockingGrid(w, h, empty),
            overCliffBlockingOverride = BlockingGrid(w, h, empty),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, empty),
            resourcePoolsOverride = empty,
            waterCellsOverride = empty,
            nativeLiquidCellsOverride = empty,
        )
        return Scenario(
            "p019-005-gl-showcase",
            map,
            pack.units,
            listOf(Player("p1", PlayerControl.LOCAL, "Alliance"), Player("p2", PlayerControl.LOCAL, "Coalition")),
            listOf(
                UnitSpawn("hoverTank", "p1", "experimentalHoverTank", Position(340.0, 215.0), 90.0),
                UnitSpawn("gunship", "p1", "experimentalGunship", Position(340.0, 325.0), 90.0),
                UnitSpawn("spider", "p1", "experimentalSpider", Position(340.0, 480.0), 90.0),
                UnitSpawn("laserTank", "p1", "c_laserTank", Position(340.0, 605.0), 90.0),
                UnitSpawn("dummyNorth", "p2", "c_tank", Position(560.0, 300.0), 270.0),
                UnitSpawn("dummySouth", "p2", "c_tank", Position(560.0, 520.0), 270.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(202, -1, mapOf("hoverTank" to 1L, "gunship" to 2L, "spider" to 3L, "laserTank" to 4L, "dummyNorth" to 5L, "dummySouth" to 6L), 10L),
            EconomyContract(mapOf("p1" to 10000L, "p2" to 10000L)),
        )
    }
}
