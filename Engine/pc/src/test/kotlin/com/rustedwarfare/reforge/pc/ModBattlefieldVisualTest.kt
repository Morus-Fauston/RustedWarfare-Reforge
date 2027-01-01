package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertTrue

import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.client.replay.RecordingPlan
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity

@Tag("gl-visual")
class ModBattlefieldVisualTest {
    private fun repoRoot(): Path = sequenceOf(Paths.get(""), Paths.get(".."), Paths.get("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first {
            Files.isRegularFile(
                it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
            )
        }

    private fun savePng(target: Path, width: Int, height: Int) {
        Files.createDirectories(target.parent)
        val pixmap = Pixmap.createFromFrameBuffer(0, 0, width, height)
        val png = PixmapIO.PNG(width * height * 2)
        try {
            png.setFlipY(true)
            png.setCompression(Deflater.BEST_SPEED)
            png.write(FileHandle(target.toFile()), pixmap)
        } finally {
            png.dispose()
            pixmap.dispose()
        }
    }

    @Test fun atlasMechsAndParticleReplay() {
        val tmp = Files.createTempDirectory("sentinel").toRealPath()
        try {
            val scenario = ModMechScene.prepare(tmp)
            val output = System.getenv("RTS_MOD_CAPTURE_DIR")?.let { Path.of(it) } ?: tmp
            Files.createDirectories(output)
            val config = Lwjgl3ApplicationConfiguration().apply {
                setWindowedMode(1440,960)
                setInitialVisible(false)
                disableAudio(true)
                useVsync(false)
            }
            val failure = AtomicReference<Throwable>()
            Lwjgl3Application(object : ApplicationAdapter() {
                override fun create() {
                    try {
                        System.getenv("RWRE_SCENE_PACK")?.let { harbour(Path.of(it), tmp, output) }
                        showcase(scenario,output)
                        exercise(scenario,output)
                    }
                    catch (error: Throwable) { failure.set(error) }
                    finally { Gdx.app.exit() }
                }
            },config)
            failure.get()?.let { throw it }
        } finally { tmp.toFile().deleteRecursively() }
    }

    private fun harbour(root: Path, tmp: Path, output: Path) {
        val content = when (val result = ContentLoader.loadContentPacks(listOf(root))) {
            is ContentResult.Success -> result.value
            is ContentResult.Failure -> error(result.error.describe())
        }
        check(content.packages.single().id == "test:harbour")
        val blank = PreparedVisualAssets(VisualAssetSelection(), "empty", "empty", emptyMap(), emptyMap())
        val visuals = BundledVisualPipeline.composeBaseLayer(blank, null, defaultContent = content).base
        visuals.verifyForPublication()
        check(visuals.units.keys == content.units.keys)
        val atlas = Pixmap(80, 20, Pixmap.Format.RGBA8888)
        try {
            for (x in 0 until 80) for (y in 0 until 20) {
                val grain = ((x * 27 + y * 37 + x * y) % 8) * 0x01010100
                val tile = when (x / 20) {
                    0 -> 0x35483bff
                    1 -> 0x425442ff
                    2 -> 0x636353ff
                    else -> 0x253e47ff
                }
                atlas.drawPixel(x, y, tile + grain)
            }
            PixmapIO.writePNG(FileHandle(tmp.resolve("dunes.png").toFile()), atlas)
        } finally { atlas.dispose() }
        val grid = IntArray(48 * 32) { i ->
            val x = i % 48
            val y = i / 48
            when {
                y in 15..16 -> 3
                x in (21 + y / 9)..(23 + y / 9) -> 4
                else -> 1 + ((x / 3 + y / 4 + x * y / 35) % 2)
            }
        }
        val tmx = tmp.resolve("harbour.tmx")
        Files.writeString(tmx, """
            <map orientation="orthogonal" width="48" height="32" tilewidth="20" tileheight="20">
              <tileset firstgid="1" name="dunes" tilewidth="20" tileheight="20" columns="4" tilecount="4">
                <image source="dunes.png" width="80" height="20"/>
              </tileset>
              <layer name="Ground" width="48" height="32"><data encoding="csv">${grid.joinToString(",")}</data></layer>
            </map>
        """.trimIndent())
        val scenario = TmxSkirmishScenarioBuilder.build(tmx, content.units).scenario
        val resources = SandboxRenderResources.from(scenario).bindVisuals(visuals, useScenarioTerrain = true)
        val batch = SpriteBatch()
        try {
            batch.projectionMatrix = com.badlogic.gdx.math.Matrix4().setToOrtho2D(0f,0f,960f,640f)
            SandboxGraphics.load(resources, repoRoot(), fullBattlefield = true).use { graphics ->
                SandboxSession(scenario, options = SandboxOptions(deploymentEnabled = true)).use { game ->
                    val worker = scenario.units.first { it.typeId == "welder" }.position
                    game.select(worker)
                    check(game.build("foundry", Position(worker.x, worker.y + 60), clearSelectionOnSingle = false) is ActionResult.Accepted)
                    repeat(180) { game.tick() }
                    check(game.observation.customResources.any { it.name == "ore" && it.amount > 0 })
                    val cmd = game.submitSandboxCommand("/spawn striker ${worker.x + 50} ${worker.y - 36} p1")
                    game.tick()
                    check((game.sandboxReceipt(cmd.sequence) ?: cmd).status == SandboxCommandStatus.APPLIED)
                    check(game.frame.observation.units.map { it.typeId }.containsAll(listOf("foundry","welder","citadel","striker")))
                    Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
                    batch.begin()
                    graphics.drawTerrain(batch, game.frame)
                    graphics.drawEntities(batch, game.frame, selectedIds = game.selectedIds)
                    batch.end()
                    check(Gdx.gl.glGetError() == GL20.GL_NO_ERROR)
                    savePng(output.resolve("harbour.png"), 1440, 960)
                }
            }
        } finally { batch.dispose() }
    }

    private fun showcase(base: Scenario, output: Path) {
        val scenario = base.copy(units = listOf(
            UnitSpawn("alpha","p1","titan",Position(84.0,120.0),90.0),
            UnitSpawn("beta","p2","shield",Position(380.0,120.0),270.0),
            UnitSpawn("sample","p1","sample",Position(200.0,246.0),90.0)),
            combatContract = CombatContract(90901,-1,mapOf("alpha" to 1L,"beta" to 2L,"sample" to 3L),4L))
        val batch = SpriteBatch(4096)
        try {
            batch.projectionMatrix = com.badlogic.gdx.math.Matrix4().setToOrtho2D(0f,0f,960f,640f)
            SandboxGraphics.load(SandboxRenderResources.from(scenario),repoRoot(),fullBattlefield = true).use { graphics ->
                SandboxSession(scenario).use { live ->
                    live.select(Position(84.0,120.0))
                    check(live.move(Position(204.0,120.0)) is ActionResult.Accepted)
                    var fired = false
                    for (index in 0..95) {
                        live.tick()
                        val frame = live.frame
                        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
                        batch.begin()
                        graphics.drawTerrain(batch,frame)
                        graphics.drawEntities(batch,frame)
                        batch.end()
                        fired = frame.observation.events.any { it.kind == "projectile-fired" && it.unitId == "alpha" }
                        val name = when {
                            fired -> "attack"
                            index == 3 || index == 10 -> "move-$index"
                            else -> continue
                        }
                        savePng(output.resolve("titan-$name.png"),1440,960)
                        if (fired) break
                    }
                    check(fired) { live.frame.observation.units.joinToString { "${it.unitId} ${it.position} ${it.moveTarget} ${it.speed}" } }
                }
            }
        } finally { batch.dispose() }
    }

    private fun exercise(scenario: Scenario, output: Path) {
        val batch = SpriteBatch(4096)
        batch.projectionMatrix = com.badlogic.gdx.math.Matrix4().setToOrtho2D(0f,0f,960f,640f)
        val log = StringBuilder(Gdx.gl.glGetString(GL20.GL_RENDERER)).appendLine()
        try {
            val resources = SandboxRenderResources.from(scenario.copy(subWorlds = listOf(
                ScenarioSubWorld(scenario.defaultWorldId,scenario.map),ScenarioSubWorld("other",scenario.map))))
            val graphics = SandboxGraphics.load(resources,repoRoot(),fullBattlefield = true)
            val store = graphics.atlases
            val textures = mutableSetOf<Texture>()
            graphics.use {
                val renderer = checkNotNull(graphics.modRenderer)
                check(store.units.keys == setOf("sentinel","shield")) { store.units.keys }
                check(store.decoded.none { it.fileName.toString().startsWith("ship") })
                check(store.bodies.getValue("sentinel").map { it.regionWidth } == listOf(80,80))
                log.appendLine("definitions=${resources.units.size} initial=${store.units.keys} unusedDecoded=0")
                checkNotNull(graphics.unitIcon("ship1"))
                check(store.units.size == 3)
                val extra = scenario.copy(units = scenario.units + UnitSpawn("scout","p1","ship2",Position(220.0,60.0),0.0),
                    combatContract = CombatContract(90901,-1,mapOf("alpha" to 1L,"beta" to 2L,"scout" to 3L),4L))
                SandboxSession(extra).use { live ->
                    batch.begin()
                    graphics.drawEntities(batch,live.frame)
                    batch.end()
                    check(store.units.size == 4 && store.units.getValue("ship2").regionWidth == 640)
                    val pages = graphics.entityGlTextureCount
                    batch.begin()
                    graphics.drawEntities(batch,live.frame)
                    batch.end()
                    check(pages == graphics.entityGlTextureCount)
                    log.appendLine("preview+spawn=${store.units.keys} cachedPages=$pages")
                }
                fun play(enabled: Boolean): ByteArray {
                    renderer.enabled = enabled
                    val plan = RecordingPlan(ReplayIdentity(ReforgeVersion.DISPLAY_VERSION,"a".repeat(64),"map:sentinel"),null,1)
                    SandboxSession(scenario,recording = plan).use { live ->
                        live.select(Position(84.0,160.0))
                        check(live.move(Position(204.0,160.0)) is ActionResult.Accepted)
                        var fire = -100
                        var impact = -100
                        repeat(115) { index ->
                            live.tick()
                            val frame = live.frame
                            val obs = frame.observation
                            if (index == 1) check(obs.units.map { it.visibleDecals }.toSet().size == 2) { obs.units.toString() }
                            if (fire < 0 && obs.events.any { it.kind == "projectile-fired" && it.unitId == "alpha" }) fire = index
                            if (impact < 0 && obs.projectileEvents.any { it.kind == "impact" }) impact = index
                            val name = when (index) {
                                2 -> "01-stride"
                                12 -> "02a-stride"
                                13 -> "02-stride"
                                fire + 1 -> "03-fire"
                                fire + 5 -> "04a-fire"
                                fire + 6 -> "04-fire"
                                impact + 2 -> "05-impact"
                                impact + 13 -> "06-fade"
                                else -> null
                            }
                            Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
                            batch.begin()
                            graphics.drawTerrain(batch,frame)
                            graphics.drawEntities(batch,frame)
                            batch.end()
                            if (name != null && enabled) {
                                check(batch.renderCalls == 1) { "Rig split: " + batch.renderCalls }
                                savePng(output.resolve("$name.png"),1440,960)
                                log.appendLine("$name step=${obs.stepIndex} masks=${obs.units.map { it.visibleDecals }} " +
                                    "emitted=${renderer.pool.emitted} alive=${renderer.pool.count} calls=${batch.renderCalls}")
                            }
                        }
                        check(fire in 14..92 && impact in 15..101) { "fire=$fire impact=$impact" }
                        val tape = live.recorder!!.snapshot()
                        check(tape.keySteps.size == 115) { tape.keySteps.size }
                        log.appendLine("enabled=$enabled anchors=${tape.keySteps.size} sha256=${tape.contentDigestSha256()}")
                        return tape.encode()
                    }
                }
                val off = play(false)
                check(renderer.pool.emitted == 0L)
                val on = play(true)
                check(renderer.pool.emitted > 10L)
                check(on.contentEquals(off))
                val flash = resources.units.getValue("sentinel").visuals!!.effects.getValue("flash")
                renderer.pool.spawn(flash,115f,0f,0f,0f,null)
                check(renderer.pool.count > 0 && graphics.switchActiveWorld("other"))
                check(renderer.pool.count == 0)
                check(graphics.switchActiveWorld(scenario.defaultWorldId))
                stress(graphics,batch,resources,log)
                textures.addAll(store.ownedTextures)
                for (atlas in store.extraAtlases + listOfNotNull(store.unitAtlas,store.iconAtlas))
                    for (texture in atlas.textures) textures.add(texture)
                check(Gdx.gl.glGetError() == GL20.GL_NO_ERROR)
            }
            check(textures.isNotEmpty() && textures.all { it.textureObjectHandle == 0 })
            check(store.ownedTextures.isEmpty() && store.strips.isEmpty() && store.extraAtlases.isEmpty())
            log.appendLine("disposed=${textures.size}")
            Files.writeString(output.resolve("mech.txt"),log.toString())
        } finally { batch.dispose() }
    }

    private fun stress(graphics: SandboxGraphics,batch: SpriteBatch,resources: SandboxRenderResources,log: StringBuilder) {
        val pool = BoundedModEffectPool(graphics.atlases)
        val style = resources.units.getValue("sentinel").visuals!!.effects.getValue("flash")
        val threads = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        threads.isThreadAllocatedMemoryEnabled = true
        val id = Thread.currentThread().id
        repeat(5200) { pool.spawn(style,0f,-800f,-600f,0f,null) }
        check(pool.count == 2048 && pool.oldest == 3153L)
        batch.shader = graphics.playerColorShader
        fun tick() {
            repeat(80) { pool.spawn(style,0f,-800f,-600f,0f,null) }
            pool.draw(batch,graphics.projection,5f,emptyMap(),false)
        }
        batch.begin()
        fun measure(): Long {
            val start = threads.getThreadAllocatedBytes(id)
            tick()
            val delta = threads.getThreadAllocatedBytes(id) - start
            batch.flush()
            return delta
        }
        val warmup = LongArray(128) { measure() }
        val samples = LongArray(48) { measure() }
        log.appendLine("warmup bytes=" + warmup.joinToString())
        val total = samples.sum()
        batch.end()
        batch.shader = null
        log.appendLine("stress=${pool.emitted} active=${pool.count} bytes/48frames=$total")
        check(total == 0L) { "Allocated $total bytes: " + samples.joinToString() }
    }
}
