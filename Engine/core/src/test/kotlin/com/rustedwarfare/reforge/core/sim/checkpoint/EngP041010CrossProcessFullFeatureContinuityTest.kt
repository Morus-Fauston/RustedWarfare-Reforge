package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import com.rustedwarfare.reforge.core.ai.BasicSkirmishAiController
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import com.rustedwarfare.reforge.core.sim.script.ScriptValue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Base64
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end cross-process (`ProcessBuilder` separate child JVM) `600`-step `RWRESAVE v4`
 * save/restore-to-endgame equivalence test exercising:
 * - Multi-subworld `.map` archive (`surface` + dormant `bunker` with `wakeOnEnter = true`);
 * - `.rwcmd` bytecode script (`on start`, `on enter`, `on transfer_arrive`, `every`, `on player_eliminated`, `on end`) + deterministic `rand.point`;
 * - `zone unlock` dynamic playable-zone expansion (both pre-`600` persisted unlock and post-`600` restored unlock);
 * - Cross-subworld `tp` transfers (`surface -> bunker` before step `600`, `bunker -> surface` after step `600`);
 * - Dual-mode `text` (`text world set` + `text screen set` + `objective set`);
 * - Authoritative `300`-step (`5s`) 4-metric timeline statistics + exact non-300-step elimination breakpoint;
 * - `@900`-step replay hot-anchor boundary catch-up and seek equivalence through endgame.
 */
class EngP041010CrossProcessFullFeatureContinuityTest {
    @TempDir lateinit var directory: Path

    companion object {
        private const val SAVE_STEP: Long = 600L
        private const val P3_ELIMINATE_STEP: Long = 785L
        private const val P2_ELIMINATE_STEP: Long = 932L
        private const val END_STEP: Long = 938L
        private const val SLOT_ID: String = "slot-1"
        private val ENGINE_VER: String by lazy {
            val refFile = sequenceOf(Paths.get(""), Paths.get(".."), Paths.get("../.."))
                .map {
                    it.toAbsolutePath().normalize()
                        .resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt")
                }
                .first { Files.isRegularFile(it) }
            val text = String(Files.readAllBytes(refFile), StandardCharsets.UTF_8)
            Regex("""DISPLAY_VERSION\s*:\s*String\s*=\s*"([^"]+)"""").find(text)?.groupValues?.get(1)
                ?: error("Missing DISPLAY_VERSION in $refFile")
        }

        private val COORD_MODEL = CoordinateModel(
            "public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
        )
        private val TIME_MODEL = TimeModel(
            "public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta",
        )

        private fun loadCorePack(): LoadedContentPack =
            (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value

        private fun writeMapArchive(targetFile: Path): LoadedMapPackage {
            val sw = 48
            val sh = 32
            val sGround = IntArray(sw * sh) { 1 }
            val sSem = ShortArray(sw * sh) { 0 }
            for ((c, r) in listOf(4 to 16, 22 to 16, 42 to 16)) {
                sSem[r * sw + c] = TilesBinCodec.SEM_RESOURCE_POOL.toShort()
            }
            val surfaceTiles = TilesBinCodec.encode(
                sw,
                sh,
                listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, sGround)),
                sSem,
            )

            val bw = 36
            val bh = 24
            val bGround = IntArray(bw * bh) { 2 }
            val bSem = ShortArray(bw * bh) { 0 }
            for (r in 0 until bh) {
                for (c in 0 until bw) {
                    if (r == 0 || r == bh - 1 || c == 0 || c == bw - 1) {
                        bGround[r * bw + c] = 5
                        bSem[r * bw + c] = (
                            TilesBinCodec.SEM_LAND_BLOCKED or
                                TilesBinCodec.SEM_WATER_BLOCKED or
                                TilesBinCodec.SEM_HOVER_BLOCKED or
                                TilesBinCodec.SEM_CLIFF_CELL
                            ).toShort()
                    }
                }
            }
            val bunkerTiles = TilesBinCodec.encode(
                bw,
                bh,
                listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, bGround)),
                bSem,
            )

            val surfaceObjects = """
                {
                  "formatVersion": 1,
                  "objects": [
                    {"uid": 1, "name": "west_zone", "kind": "region", "shape": {"type": "rect", "x": 0, "y": 0, "width": 340, "height": 640}},
                    {"uid": 2, "name": "mid_zone", "kind": "region", "shape": {"type": "rect", "x": 340, "y": 0, "width": 300, "height": 640}},
                    {"uid": 3, "name": "east_zone", "kind": "region", "shape": {"type": "rect", "x": 640, "y": 0, "width": 320, "height": 640}},
                    {"uid": 4, "name": "portal_alpha", "kind": "region", "shape": {"type": "rect", "x": 220, "y": 240, "width": 50, "height": 140}},
                    {"uid": 5, "name": "portal_beta", "kind": "region", "shape": {"type": "rect", "x": 260, "y": 430, "width": 50, "height": 140}},
                    {"uid": 6, "name": "reinforce_bay", "kind": "region", "shape": {"type": "rect", "x": 110, "y": 440, "width": 70, "height": 90}},
                    {"uid": 7, "name": "sign_west_gate", "kind": "text", "shape": {"type": "point", "x": 240, "y": 210}, "props": {"text": "[cyan]西翼跨界口", "visibility": "always"}},
                    {"uid": 8, "name": "sign_east_gate", "kind": "text", "shape": {"type": "point", "x": 700, "y": 210}, "props": {"text": "[gold]东翼奇袭口", "visibility": "always"}}
                  ]
                }
            """.trimIndent()

            val bunkerObjects = """
                {
                  "formatVersion": 1,
                  "objects": [
                    {"uid": 11, "name": "tunnel_west", "kind": "region", "shape": {"type": "rect", "x": 80, "y": 150, "width": 50, "height": 160}},
                    {"uid": 12, "name": "tunnel_east", "kind": "region", "shape": {"type": "rect", "x": 580, "y": 150, "width": 50, "height": 160}},
                    {"uid": 13, "name": "sign_bunker_hub", "kind": "text", "shape": {"type": "point", "x": 360, "y": 190}, "props": {"text": "[cyan]地下掩体中枢", "visibility": "always"}}
                  ]
                }
            """.trimIndent()

            val mainRwcmd = """
                state phase: int = 1
                state transfers: int = 0
                state waves: int = 0

                on start {
                    objective set obj_breach active "[gold]阶段一：穿越地下掩体并解锁全战区"
                    text screen set hud_phase top_center "[cyan]跨界推演 · 阶段 {state.phase} | 传送 {state.transfers} | 波次 {state.waves}"
                    text world set w_west_beacon @surface:portal_alpha "[gold]西翼传送入口就绪" visibility=always
                    msg * "[gold]跨界推演启动！" channel=banner duration=180
                }

                on enter @surface:portal_alpha (u) owner=p1 {
                    tp @surface:portal_alpha @bunker:tunnel_west
                }

                on enter @bunker:tunnel_east (u) owner=p1 {
                    tp @bunker:tunnel_east @surface:portal_beta
                }

                on transfer_arrive @bunker:tunnel_west (u) {
                    set state.transfers = state.transfers + 1
                    credits p1 +300
                    text world set w_bunker_live @bunker:sign_bunker_hub "[green]掩体已唤醒 · 推进东口" visibility=always
                    text screen set hud_phase top_center "[cyan]跨界推演 · 阶段 {state.phase} | 传送 {state.transfers} | 波次 {state.waves}"
                }

                on transfer_arrive @surface:portal_beta (u) {
                    set state.transfers = state.transfers + 1
                    objective set obj_breach done "[green]侧翼跨界穿插完成"
                    objective set obj_final active "[gold]摧毁东翼指挥中心"
                    text world set w_east_live @surface:portal_beta "[green]东翼出口已夺取" visibility=always
                    text screen set hud_phase top_center "[cyan]跨界推演 · 阶段 {state.phase} | 传送 {state.transfers} | 波次 {state.waves}"
                }

                every 180t warmup=180t {
                    set state.waves = state.waves + 1
                    let pt = rand.point(@surface:reinforce_bay)
                    spawn c_tank ${'$'}pt p1 tag=wave_tank
                    if state.waves == 2 && state.phase == 1 {
                        set state.phase = 2
                        zone unlock @surface:mid_zone
                        text world set w_mid_open @surface:sign_west_gate "[green]中段矿区已解锁" visibility=always
                    }
                    if state.waves == 4 && state.phase == 2 {
                        set state.phase = 3
                        zone unlock @surface:east_zone
                        text world set w_east_open @surface:sign_east_gate "[red]东翼决战区已解锁" visibility=always
                    }
                    text screen set hud_phase top_center "[cyan]跨界推演 · 阶段 {state.phase} | 传送 {state.transfers} | 波次 {state.waves}"
                }

                on player_eliminated p2 {
                    objective set obj_final done "[green]东翼主基地已摧毁"
                    outcome victory player:p1
                }

                on end {
                    text screen set hud_phase top_center "[gold]推演终局 · 阶段 {state.phase} | 传送 {state.transfers} | 波次 {state.waves}"
                }
            """.trimIndent()

            val manifest = """
                {
                  "formatVersion": 1,
                  "id": "reforge:p041_cross_jvm_continuity",
                  "title": "Cross-JVM Full-Feature Continuity Map",
                  "dependencies": ["reforge:core"],
                  "defaultWorld": "surface",
                  "entryScript": "scripts/main.rwcmd",
                  "tilesets": [
                    {"firstGid": 1, "name": "grass", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                    {"firstGid": 2, "name": "dirt", "image": "reforge:base/dirt.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                    {"firstGid": 5, "name": "mountain", "image": "reforge:base/mountain.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1}
                  ],
                  "worlds": [
                    {
                      "id": "surface",
                      "width": $sw,
                      "height": $sh,
                      "tileSize": 20,
                      "tilesFile": "worlds/surface/tiles.bin",
                      "objectsFile": "worlds/surface/objects.json",
                      "initialZones": ["west_zone"],
                      "wakeOnEnter": false,
                      "rulesOverride": {"title": "地表战区"}
                    },
                    {
                      "id": "bunker",
                      "width": $bw,
                      "height": $bh,
                      "tileSize": 20,
                      "tilesFile": "worlds/bunker/tiles.bin",
                      "objectsFile": "worlds/bunker/objects.json",
                      "wakeOnEnter": true,
                      "rulesOverride": {"title": "地下掩体"}
                    }
                  ]
                }
            """.trimIndent()

            // Minimal valid 1x1 PNG for preview.png
            val minimalPng = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
            )
            val files = TreeMap<String, ByteArray>().apply {
                put("map.json", manifest.toByteArray(StandardCharsets.UTF_8))
                put("preview.png", minimalPng)
                put("worlds/surface/tiles.bin", surfaceTiles)
                put("worlds/surface/objects.json", surfaceObjects.toByteArray(StandardCharsets.UTF_8))
                put("worlds/bunker/tiles.bin", bunkerTiles)
                put("worlds/bunker/objects.json", bunkerObjects.toByteArray(StandardCharsets.UTF_8))
                put("scripts/main.rwcmd", mainRwcmd.toByteArray(StandardCharsets.UTF_8))
            }
            Files.createDirectories(targetFile.parent)
            ZipOutputStream(Files.newOutputStream(targetFile)).use { zos ->
                val fixedTime = FileTime.fromMillis(1_700_000_000_000L)
                for ((name, data) in files) {
                    val entry = ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        compressedSize = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                        lastModifiedTime = fixedTime
                    }
                    zos.putNextEntry(entry)
                    zos.write(data)
                    zos.closeEntry()
                }
            }
            return (ContentLoader.loadMapPackage(targetFile) as ContentResult.Success).value
        }

        private fun buildScenario(pkg: LoadedMapPackage, pack: LoadedContentPack): Scenario {
            val extractorType = pack.units.keys.first {
                it == "extractor" || it == "c_extractor" || it.contains("extractor", ignoreCase = true)
            }
            val stock = pack.units.getValue("c_tank")
            val ore = CustomResourceDefinition("ore", "Ore", "O", 0xffffff, false, true, false,
                0.0, "", "-", null, 0.0, 500.0, 0.0)
            val probe = UnitDefinition("probe", stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
                stock.imagePath, stock.imageScale, stock.movement, emptySet(), combat = stock.combat,
                durability = stock.durability, mass = stock.mass,
                customSchema = CustomUnitSchema(mapOf("heat" to ore.copy(name = "heat")), mapOf("ore" to ore),
                    mapOf("ready" to LogicType.BOOLEAN, "fuel" to LogicType.NUMBER, "call" to LogicType.STRING, "hq" to LogicType.UNIT)))
            val units = listOf(
                UnitSpawn("hq_p1", "p1", "commandCenter", Position(110.0, 180.0), 0.0, worldId = "surface"),
                UnitSpawn("ext_p1_west", "p1", extractorType, Position(90.0, 330.0), 0.0, worldId = "surface"),
                UnitSpawn("vanguard_p1", "p1", "c_tank", Position(170.0, 320.0), 0.0, worldId = "surface"),
                UnitSpawn("hq_p3_mid", "p3", "commandCenter", Position(470.0, 180.0), 0.0, worldId = "surface"),
                UnitSpawn("ext_p3_mid", "p3", extractorType, Position(450.0, 330.0), 0.0, worldId = "surface"),
                UnitSpawn("hq_p2", "p2", "commandCenter", Position(830.0, 180.0), 0.0, worldId = "surface"),
                UnitSpawn("ext_p2_east", "p2", extractorType, Position(850.0, 330.0), 0.0, worldId = "surface"),
                UnitSpawn("probe", "p1", "probe", Position(60.0, 120.0), 0.0, worldId = "surface"),
            )
            val players = listOf(
                Player("p1", PlayerControl.AI, "1"),
                Player("p2", PlayerControl.AI, "2"),
                Player("p3", PlayerControl.AI, "3"),
            )
            return Scenario.fromMapPackage(
                scenarioId = "eng-p041-010-cross-jvm-full-feature",
                mapPackage = pkg,
                unitDefinitions = pack.units + ("probe" to probe),
                players = players,
                units = units,
                coordinateModel = COORD_MODEL,
                timeModel = TIME_MODEL,
                movementContract = MovementContract(8.0, 8.0),
                automaticVision = KnowledgeRules(
                    retention = TerrainRetention.MEMORY,
                    pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                    shareAlliedVision = true,
                ),
                combatContract = CombatContract(
                    worldSeed = 4101099,
                    initialFrameCounter = 0,
                    unitObjectIds = units.withIndex().associate { (i, u) -> u.unitId to (i + 1L) },
                    nextObjectId = units.size + 20L,
                ),
                economyContract = EconomyContract(players.associate { it.playerId to 4_000L }),
                maintenanceContract = MaintenanceContract(
                    MaintenanceContract.requiredBuildingTypeIds(pack.units).associateWith {
                        pack.units.getValue(it).construction?.price ?: pack.units.getValue(it).build?.price ?: 500L
                    },
                ),
                matchRulesContract = MatchRulesContract(MatchWinMode.ELIMINATION, 1.0f),
            )
        }

        private fun openHostWithAi(scenario: Scenario): OfflineSandboxHost {
            val host = OfflineSandboxHost(scenario, deploymentEnabled = true)
            val ctx = host.context
            val state = ctx.currentStepState
            val unit = state.units.getValue("probe")
            state.setGlobal("p1", "ore", 96.125)
            state.slots.setLocal(unit, "heat", 19.5)
            state.slots.edit(unit).apply {
                patch("shield", StatPatch(900.0, 300.0, 12.0, 0.7, 0.9, 1.5, 2.0, 9, "Atlas"))
                tags.add("leader")
                setMemory(unit.definition, "ready", UnitMemory.Flag(true))
                setMemory(unit.definition, "fuel", UnitMemory.Number(42.25))
                setMemory(unit.definition, "call", UnitMemory.Text("Alpha"))
                setMemory(unit.definition, "hq", UnitMemory.Target(state.slots.reference(state.units.getValue("hq_p1"))))
            }
            state.slots.edit(state.units.getValue("vanguard_p1")).tags.add("scout")
            ctx.enableStepDiagnostics(ctx.world)
            ctx.registerAiController(ctx.world, "p1", BasicSkirmishAiController(BasicAiDifficulty.NORMAL))
            ctx.registerAiController(ctx.world, "p2", BasicSkirmishAiController(BasicAiDifficulty.EASY))
            ctx.registerAiController(ctx.world, "p3", BasicSkirmishAiController(BasicAiDifficulty.EASY))
            return host
        }

        /**
         * Deterministic scheduled external inputs before step [step] commits:
         * - Step `90`: `MoveAction` sends `vanguard_p1` into `@surface:portal_alpha` -> transfers to `bunker`!
         * - Step `640` (after cross-JVM `600`-step restore): `/tp` + `MoveAction` sends `vanguard_p1` into `@bunker:tunnel_east` -> transfers to `@surface:portal_beta`!
         * - Step `785` (non-300 multiple): `/destroy hq_p3_mid` & `/destroy ext_p3_mid` eliminates `p3` -> exact elimination breakpoint at `785`!
         * - Step `932` (past `@900`-step hot anchor): `/destroy hq_p2` & `/destroy ext_p2_east` eliminates `p2` -> `TEAM_VICTORY` & `on end`!
         */
        private fun submitScheduledInputsForStep(host: OfflineSandboxHost, step: Long) {
            val ctx = host.context
            when (step) {
                90L -> {
                    ctx.submit(MoveAction("ext-move-west-portal", "p1", "vanguard_p1", Position(245.0, 320.0), ctx.world))
                }
                740L -> {
                    host.submit(SandboxCommandRequest(101L, ctx.world, host.generation, "/spawn c_tank bunker 578 220 p1 tag=bunker_breacher"))
                    host.submit(SandboxCommandRequest(106L, ctx.world, host.generation, "/order @e[world=bunker, tag=bunker_breacher] move @bunker:tunnel_east"))
                }
                P3_ELIMINATE_STEP -> {
                    host.submit(SandboxCommandRequest(102L, ctx.world, host.generation, "/destroy ext_p3_mid"))
                    host.submit(SandboxCommandRequest(103L, ctx.world, host.generation, "/destroy hq_p3_mid"))
                }
                P2_ELIMINATE_STEP -> {
                    host.submit(SandboxCommandRequest(104L, ctx.world, host.generation, "/destroy ext_p2_east"))
                    host.submit(SandboxCommandRequest(105L, ctx.world, host.generation, "/destroy hq_p2"))
                }
            }
        }

        private const val CONTENT_DIGEST: String = "f041010f041010f041010f041010f041010f041010f041010f041010f041010f"

        private fun saveHeader(stepIndex: Long, pack: LoadedContentPack): SaveSlotHeader = SaveSlotHeader(
            slotId = SLOT_ID,
            matchMode = SaveMatchMode.SKIRMISH,
            mapId = "map:p041_cross_jvm_continuity.map",
            mapTitle = "Cross-JVM Full-Feature Continuity Map",
            stepIndex = stepIndex,
            simSeconds = (stepIndex + 1L).toDouble() / 60.0,
            seatSummary = "3",
            savedEpochMillis = 1_800_000_000_000L,
            engineVersion = ENGINE_VER,
            contentDigestSha256 = CONTENT_DIGEST,
            activePackIds = listOf(pack.id),
        )

        /** Child JVM entrypoint invoked via `ProcessBuilder` to write `RWRESAVE v4` at step `600`. */
        @JvmStatic
        fun main(args: Array<String>) {
            val workDir = Paths.get(args[0])
            val mapPath = workDir.resolve("p041_cross_jvm_continuity.map")
            val pack = loadCorePack()
            val pkg = (ContentLoader.loadMapPackage(mapPath) as ContentResult.Success).value
            val scenario = buildScenario(pkg, pack)
            openHostWithAi(scenario).use { host ->
                for (s in 0L..SAVE_STEP) {
                    submitScheduledInputsForStep(host, s)
                    host.advance(Step(s, 1.0, "sim-tick"))
                }
                check(host.context.stepIndex == SAVE_STEP) { "Expected SAVE_STEP=$SAVE_STEP, got ${host.context.stepIndex}" }
                MatchSaveRepository(workDir.resolve("saves")).save(saveHeader(SAVE_STEP, pack)) {
                    writeWorld(host.context, host = host)
                }
            }
        }
    }

    private fun hashDomain(ctx: SimulationContext, encode: StateWriter.() -> Unit): String {
        val sink = ByteArrayOutputStream()
        StateWriter(CheckpointWriter(DataOutputStream(sink)), ctx.currentScenario!!.unitDefinitions).apply {
            world = ctx.world
            encode()
        }
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(sink.toByteArray()))
    }

    private fun sampleAllDomains(ctx: SimulationContext, scenario: Scenario, frame: Observation): Map<String, String> {
        val trace = ctx.drainStepDiagnostics(ctx.world)
        val actions = trace.submissions
        val state = ctx.currentStepState
        val rules = state.dynamicRules
        val rt = rules.currentScriptRuntimeStateOrNull()
        val rng = rules.currentMapLogicRngOrNull()
        val out = linkedMapOf<String, String>()
        out["custom"] = hashDomain(ctx) { writeCustomState(state, scenario) }
        out["poses"] = hashDomain(ctx) {
            for (sw in scenario.effectiveSubWorlds()) {
                val swSt = state.subWorlds?.get(sw.worldId)?.state ?: state
                stream.string(sw.worldId)
                stream.boolean(state.subWorlds?.get(sw.worldId)?.awake ?: true)
                for (u in swSt.units.values.sortedBy { it.unitId }) {
                    stream.string(u.unitId)
                    stream.string(u.worldId)
                    stream.string(u.ownerPlayerId)
                    writePosition(u.position)
                    stream.double(u.heading)
                    stream.double(u.speed)
                    stream.double(u.health ?: -1.0)
                }
            }
        }
        out["buckets"] = hashDomain(ctx) {
            stream.list(trace.buckets) { b -> int(b.capacity); list(b.keys) { long(it) } }
            stream.list(trace.slots) { string(it) }
        }
        out["world"] = hashDomain(ctx) {
            writeAllSubWorlds(ctx, scenario)
            writeMultiWorldTransfersAndLocks(state)
            writePublication(state)
        }
        out["vision"] = hashDomain(ctx) {
            for (seat in scenario.players) stream.long(ctx.visionSnapshot(world, seat.playerId).epoch)
        }
        out["knowledge"] = hashDomain(ctx) { writeSight(ctx) }
        out["economy"] = hashDomain(ctx) { writeLedger(state) }
        out["timeline"] = hashDomain(ctx) { writeMatchTimeline(state.matchTimeline) }
        out["missions"] = hashDomain(ctx) {
            writeCohortMissionRegistry(state.cohortMissions)
            frame.cohortMissionEvents.forEach { writeCohortMissionEvent(it) }
        }
        out["actions"] = hashDomain(ctx) {
            for (item in actions) {
                writeAction(item.action)
                optional(item.group) { group(it) }
                writeActionResult(item.result)
            }
        }
        out["random"] = hashDomain(ctx) { ctx.aiSession.seatRandom.values.forEach { it.writeTo(stream) } }
        out["strategy"] = hashDomain(ctx) { writeSeats(ctx.aiSession) }
        out["script_zones_texts"] = buildString {
            for (sw in scenario.effectiveSubWorlds()) {
                val swSt = state.subWorlds?.get(sw.worldId)?.state ?: state
                append("W=").append(sw.worldId)
                    .append(":pz=").append(swSt.playableZoneMask?.revision ?: -1L)
                    .append(":td=").append(swSt.tileDeltaTable.revision)
                    .append(":wt=").append(rules.worldTextTableFor(sw.worldId).values().joinToString(",") { "${it.id}=${it.rawText}" })
                    .append('|')
            }
            append("st=").append(rules.screenTextValues().joinToString(",") { "${it.id}=${it.rawText}" })
            append("|obj=").append(rules.objectivesSnapshot().joinToString(",") { "${it.id}:${it.status}:${it.text}" })
            append("|rng=").append(rng?.s0).append(',').append(rng?.s1)
            append("|vm=").append(rt?.status).append(':').append(rt?.stateValues?.joinToString(",") { it.formatForText() })
            append("|outcome=").append(state.matchRuntime?.outcomeKind).append(':').append(state.matchRuntime?.winningTeamId)
        }
        return out
    }

    private fun runChildJvmSaveAtStep600() {
        val home = File(System.getProperty("java.home"), "bin")
        val javaBin = home.resolve(if (File.separatorChar == '/') "java" else "java.exe")
        val classpath = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<java.net.URLClassLoader>()
            .flatMap { it.urLs.asSequence() }
            .filter { it.protocol == "file" }
            .map { File(it.toURI()).path }
            .distinct()
            .toList()
            .joinToString(File.pathSeparator)
            .ifBlank { System.getProperty("java.class.path") }
        val logFile = directory.resolve("child-jvm-save600.log").toFile()
        val proc = ProcessBuilder(
            javaBin.absolutePath,
            "-Xmx768m",
            "-XX:ActiveProcessorCount=4",
            "-cp",
            classpath,
            javaClass.name,
            directory.toString(),
        ).redirectErrorStream(true).redirectOutput(logFile).start()
        try {
            assertTrue(proc.waitFor(180, TimeUnit.SECONDS), "Child JVM save worker timed out")
            assertEquals(0, proc.exitValue(), logFile.readText().takeLast(2400))
        } finally {
            if (proc.isAlive) {
                proc.destroy()
                proc.waitFor()
            }
        }
    }

    @Test
    fun `cross-JVM 600-step save restore to endgame matches uninterrupted run across all 12 domains, 4D timeline breakpoints, and 900-step hot anchor`() {
        val pack = loadCorePack()
        val mapFile = directory.resolve("p041_cross_jvm_continuity.map")
        val pkg = writeMapArchive(mapFile)
        val scenario = buildScenario(pkg, pack)

        // 1. Uninterrupted reference run (0..938) + replay recording
        val referenceDomains = LinkedHashMap<Long, Map<String, String>>()
        lateinit var referenceTimeline: MatchTimelineSeries
        lateinit var encodedTape: ByteArray
        openHostWithAi(scenario).use { host ->
            val ctx = host.context
            val recorder = ReplayRecorder(
                host,
                ReplayIdentity(ENGINE_VER, CONTENT_DIGEST, "map:p041_cross_jvm_continuity.map"),
                interval = 14_400,
            )
            for (s in 0L..END_STEP) {
                submitScheduledInputsForStep(host, s)
                val obs = host.advance(Step(s, 1.0, "sim-tick"))
                recorder.committed()
                referenceDomains[s] = sampleAllDomains(ctx, scenario, obs)
            }
            val st = ctx.currentStepState
            // Confirm every required feature actually fired in the reference trajectory!
            val compiled = checkNotNull(pkg.compiledScript)
            val phaseSlot = compiled.stateByName("phase")!!.slot
            val transfersSlot = compiled.stateByName("transfers")!!.slot
            val wavesSlot = compiled.stateByName("waves")!!.slot
            val vm = st.dynamicRules.currentScriptRuntimeStateOrNull()!!
            val diag = "vm=${vm.stateValues} r101=${host.receipt(101L)} r106=${host.receipt(106L)} " +
                "bunkerUnits=${st.subWorlds?.get("bunker")?.state?.units?.values?.map { "${it.unitId}@${it.position}" }} " +
                "outcome=${st.matchRuntime?.outcomeKind}@${st.matchRuntime?.finishedAtStep}"
            assertEquals(3L, (vm.stateAt(phaseSlot) as ScriptValue.IntVal).value, "Both pre-600 mid_zone and post-600 east_zone unlocks must fire ($diag)")
            assertTrue((vm.stateAt(transfersSlot) as ScriptValue.IntVal).value >= 2L, "Both surface->bunker and bunker->surface cross-world tp transfers must fire ($diag)")
            assertTrue((vm.stateAt(wavesSlot) as ScriptValue.IntVal).value >= 5L, "Periodic .rwcmd reinforcement waves must fire across step 600 and 900 ($diag)")
            assertTrue(st.playableZoneMask!!.revision >= 2L, "Dynamic playable zone mask must record >= 2 zone unlocks ($diag)")
            assertTrue(st.subWorlds!!["bunker"]!!.awake, "Dormant bunker sub-world must wake on transfer arrival ($diag)")
            assertTrue(st.dynamicRules.screenTextValues().any { it.id == "hud_phase" && it.rawText.contains("推演终局") }, "End HUD missing ($diag)")
            assertTrue(st.dynamicRules.worldTextTableFor("surface").values().any { it.id == "w_east_open" }, "w_east_open missing ($diag)")
            assertTrue(st.dynamicRules.worldTextTableFor("surface").values().any { it.id == "w_east_live" }, "bunker->surface portal_beta transfer must fire ($diag)")
            assertTrue(st.dynamicRules.worldTextTableFor("bunker").values().any { it.id == "w_bunker_live" }, "surface->bunker tunnel_west transfer must fire ($diag)")
            assertEquals(MatchOutcomeKind.TEAM_VICTORY, st.matchRuntime?.outcomeKind)

            referenceTimeline = st.matchTimeline!!.toSeries()
            val sampleStepList = referenceTimeline.samples.map { it.stepIndex }
            assertTrue(sampleStepList.containsAll(listOf(0L, 300L, 600L, 900L)), "Expected periodic 300-step samples in $sampleStepList")
            assertEquals(P3_ELIMINATE_STEP, referenceTimeline.eliminatedAtSteps["p3"], "Exact non-300-step elimination step must be recorded for p3")
            val p3Bp = assertNotNull(referenceTimeline.eliminationBreakpoints["p3"])
            assertEquals(P3_ELIMINATE_STEP, p3Bp.stepIndex, "Exact non-300-step elimination breakpoint must be recorded for p3")

            encodedTape = recorder.snapshot().withEmbeddedMapPackage(pkg).encode()
        }

        // 2. Separate child JVM writes RWRESAVE v4 at step 600
        runChildJvmSaveAtStep600()

        // 3. Parent JVM restores slot-1.sav at step 600 and advances 601..938 to endgame
        val rules = SaveRequirements(ENGINE_VER, CONTENT_DIGEST) { mapId -> mapId == "map:p041_cross_jvm_continuity.map" }
        val loaded = MatchSaveRepository(directory.resolve("saves")).load(SLOT_ID, rules) {
            readWorld(pkg, scenario.unitDefinitions)
        }
        val restored = assertNotNull(loaded.value, "Failed to load child-JVM save: ${loaded.status}")
        try {
            val rHost = assertNotNull(restored.host, "Restored match must include OfflineSandboxHost")
            val rCtx = restored.context
            rCtx.enableStepDiagnostics(rCtx.world)
            assertEquals(SAVE_STEP, rCtx.stepIndex)
            val surface = rCtx.currentStepState.subWorlds!!.getValue("surface").state
            val overlay = assertNotNull(surface.slots.overlay(surface.units.getValue("probe")))
            assertEquals(19.5, overlay.resources["heat"])
            assertEquals(96.125, rCtx.currentStepState.global("p1", "ore"))
            assertEquals("Atlas", overlay.stats.displayName)
            val target = overlay.memory.getValue("hq") as UnitMemory.Target
            assertEquals("hq_p1", target.value?.resolve(surface.slots)?.unitId)
            for (s in (SAVE_STEP + 1L)..END_STEP) {
                submitScheduledInputsForStep(rHost, s)
                val obs = rHost.advance(Step(s, 1.0, "sim-tick"))
                val actualDomains = sampleAllDomains(rCtx, scenario, obs)
                val expectedDomains = referenceDomains.getValue(s)
                for ((domain, expectedHash) in expectedDomains) {
                    assertEquals(
                        expectedHash,
                        actualDomains[domain],
                        "Cross-JVM restore diverged at step $s in domain '$domain'",
                    )
                }
            }
            val restoredTimeline = rCtx.currentStepState.matchTimeline!!.toSeries()
            assertEquals(referenceTimeline.samples, restoredTimeline.samples, "4D timeline samples must match 100% point-for-point")
            assertEquals(referenceTimeline.eliminatedAtSteps, restoredTimeline.eliminatedAtSteps, "Elimination steps must match 100%")
            assertEquals(referenceTimeline.eliminationBreakpoints, restoredTimeline.eliminationBreakpoints, "Elimination breakpoints must match 100%")
            assertEquals(referenceTimeline, restoredTimeline)
        } finally {
            restored.host?.close() ?: restored.context.close()
        }

        // 4. @900-step hot-anchor boundary catch-up & seek restore equivalence through endgame
        val decodedTape = ReplayTape.decode(encodedTape)
        val embPkg = assertNotNull(decodedTape.embeddedMapPackage())
        ReplayDriver(decodedTape, embPkg, scenario.unitDefinitions, targetStep = -1L).use { baseDriver ->
            baseDriver.reopenAt(targetStep = 915L, collectHotAnchorInterval = 900L).use { caughtUp ->
                val hotAnchors = caughtUp.capturedHotAnchors
                assertTrue(hotAnchors.any { it.step == 899L }, "Expected @900-tick boundary hot anchor (step 899), got ${hotAnchors.map { it.step }}")
                caughtUp.reopenAt(targetStep = 925L, hotAnchors = hotAnchors).use { hotRestored ->
                    assertEquals(899L, hotRestored.restoredFromHotAnchorStep, "Seek past @900 boundary must restore directly from @900 hot anchor")
                    hotRestored.host.context.enableStepDiagnostics(hotRestored.host.context.world)
                    while (!hotRestored.ended) {
                        val obs = hotRestored.advance()
                        val s = hotRestored.host.context.stepIndex
                        val actual = sampleAllDomains(hotRestored.host.context, scenario, obs)
                        val expected = referenceDomains.getValue(s)
                        for ((domain, expectedHash) in expected) {
                            if (domain == "actions") continue // replay driver applies recorded actions prior to host diagnostic drain
                            assertEquals(expectedHash, actual[domain], "@900 hot-anchor replay diverged at step $s in domain '$domain'")
                        }
                    }
                    assertEquals(END_STEP, hotRestored.host.context.stepIndex)
                    val replayTimeline = hotRestored.host.context.currentStepState.matchTimeline!!.toSeries()
                    assertEquals(referenceTimeline, replayTimeline)
                }
            }
        }
    }
}
