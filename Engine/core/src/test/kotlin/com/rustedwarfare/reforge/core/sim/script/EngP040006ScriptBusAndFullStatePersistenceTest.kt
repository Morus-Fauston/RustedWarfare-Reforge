package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.MapObjectVertex
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointReader
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointWriter
import com.rustedwarfare.reforge.core.sim.checkpoint.StateReader
import com.rustedwarfare.reforge.core.sim.checkpoint.readDynamicWorldAndScriptState
import com.rustedwarfare.reforge.core.sim.checkpoint.readSubWorldTileDeltaTable
import com.rustedwarfare.reforge.core.sim.checkpoint.readWorld
import com.rustedwarfare.reforge.core.sim.checkpoint.writeWorld
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import com.rustedwarfare.reforge.core.sim.replay.replayMapPackageHash
import com.rustedwarfare.reforge.core.sim.replay.replayScenarioMapHash
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipInputStream

/**
 * Comprehensive verification suite for `ENG-P040-006`:
 * - Zero remaining `FRONTIER-STUB: replaced by ENG-P040` markers across production sources;
 * - Native pure-rational centroid bitmap differ (`0` bytecode & `0 B/step` steady-state dwelling);
 * - All 5-category 12-item triggers + 4-phase single-step handshake + `/trigger` debug command;
 * - `RWRESAVE FORMAT = 3` and stripped embedded `.map` `.rwrereplay FORMAT = 2` bit-exact
 *   continuity across dual-world `tp`, `zone unlock`, multi-layer `tile set`, `-3 -> -2`
 *   neutral provocation, dual-mode `Text Display` + `objective`, `state`, timers, handles & `rand.*`;
 * - Deterministic fault-injection detection on tampered persisted script/world fields.
 */
class EngP040006ScriptBusAndFullStatePersistenceTest {
    private val coordModel = CoordinateModel(
        "screen-plane", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("fixed-sim-tick", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")

    private fun coreUnits() = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    private fun combatContractFor(seed: Int, units: List<UnitSpawn>): CombatContract =
        CombatContract(
            worldSeed = seed,
            initialFrameCounter = 0,
            unitObjectIds = units.withIndex().associate { (i, u) -> u.unitId to (i + 1L) },
            nextObjectId = units.size + 1L,
        )

    private fun writeDualWorldMapPackageDir(
        dir: Path,
        entryScript: String?,
        scripts: Map<String, String>,
        includeDummyPngAssets: Boolean = false,
        singleWorldOnly: Boolean = false,
    ): LoadedMapPackage {
        val pkgDir = dir.resolve("test_scripted.map")
        Files.createDirectories(pkgDir.resolve("worlds/main"))
        if (!singleWorldOnly) Files.createDirectories(pkgDir.resolve("worlds/sub"))

        val w = 32
        val h = 32
        val ground = IntArray(w * h) { 1 }
        val sem = ShortArray(w * h) { 0 }
        val tilesBytes = TilesBinCodec.encode(
            w, h,
            listOf(
                com.rustedwarfare.reforge.core.content.MapVisualLayer(
                    "Ground", com.rustedwarfare.reforge.core.content.MapVisualLayerKind.GROUND, ground,
                ),
            ),
            sem,
        )
        Files.write(pkgDir.resolve("worlds/main/tiles.bin"), tilesBytes)
        if (!singleWorldOnly) Files.write(pkgDir.resolve("worlds/sub/tiles.bin"), tilesBytes)

        val mainObjects = """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 1, "name": "west_zone", "kind": "region", "shape": {"type": "rect", "x": 0, "y": 0, "width": 440, "height": 640}},
                {"uid": 2, "name": "east_zone", "kind": "region", "shape": {"type": "rect", "x": 440, "y": 0, "width": 200, "height": 640}},
                {"uid": 3, "name": "gate_a", "kind": "region", "shape": {"type": "rect", "x": 140, "y": 140, "width": 60, "height": 60}},
                {"uid": 4, "name": "hold_circle", "kind": "region", "shape": {"type": "circle", "x": 240, "y": 240, "radius": 45}},
                {"uid": 5, "name": "bridge_patch", "kind": "region", "shape": {"type": "rect", "x": 180, "y": 60, "width": 40, "height": 20}},
                {"uid": 6, "name": "poly_arena", "kind": "region", "shape": {"type": "polygon", "points": [[40, 40], [420, 40], [420, 420], [40, 420]]}},
                {"uid": 7, "name": "spawn_pt", "kind": "waypoint", "shape": {"type": "point", "x": 100, "y": 100}},
                {"uid": 8, "name": "sign_1", "kind": "text", "shape": {"type": "point", "x": 80, "y": 80}, "props": {"text": "Initial Sign", "visibility": "always"}}
              ]
            }
        """.trimIndent()
        Files.write(pkgDir.resolve("worlds/main/objects.json"), mainObjects.toByteArray(StandardCharsets.UTF_8))

        if (!singleWorldOnly) {
            val subObjects = """
                {
                  "formatVersion": 1,
                  "objects": [
                    {"uid": 11, "name": "landing", "kind": "region", "shape": {"type": "rect", "x": 100, "y": 100, "width": 80, "height": 80}},
                    {"uid": 12, "name": "sub_spawn", "kind": "waypoint", "shape": {"type": "point", "x": 260, "y": 260}}
                  ]
                }
            """.trimIndent()
            Files.write(pkgDir.resolve("worlds/sub/objects.json"), subObjects.toByteArray(StandardCharsets.UTF_8))
        }

        val worldsJson = if (singleWorldOnly) {
            """
            [
              {"id": "main", "width": $w, "height": $h, "tileSize": 20, "tilesFile": "worlds/main/tiles.bin", "objectsFile": "worlds/main/objects.json", "initialZones": ["west_zone"]}
            ]
            """.trimIndent()
        } else {
            """
            [
              {"id": "main", "width": $w, "height": $h, "tileSize": 20, "tilesFile": "worlds/main/tiles.bin", "objectsFile": "worlds/main/objects.json", "initialZones": ["west_zone"]},
              {"id": "sub", "width": $w, "height": $h, "tileSize": 20, "tilesFile": "worlds/sub/tiles.bin", "objectsFile": "worlds/sub/objects.json", "wakeOnEnter": true}
            ]
            """.trimIndent()
        }
        val entryLine = if (entryScript != null) """"entryScript": "$entryScript",""" else ""
        val manifest = """
            {
              "formatVersion": 1,
              "id": "reforge:test_p040_006",
              "title": "P040-006 Test Map",
              "dependencies": ["reforge:core"],
              "defaultWorld": "main",
              $entryLine
              "tilesets": [
                {"firstGid": 1, "name": "terrain", "image": "reforge:base/terrain.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 8, "tileCount": 64}
              ],
              "worlds": $worldsJson
            }
        """.trimIndent()
        Files.write(pkgDir.resolve("map.json"), manifest.toByteArray(StandardCharsets.UTF_8))

        for ((rel, src) in scripts) {
            val out = pkgDir.resolve(rel)
            Files.createDirectories(out.parent)
            Files.write(out, src.toByteArray(StandardCharsets.UTF_8))
        }
        if (includeDummyPngAssets) {
            // Minimal valid 1x1 RGBA PNG so MapPackageReader IHDR header validation succeeds
            val dummyPng = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
                0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte(),
                0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41, 0x54,
                0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00, 0x05, 0x00, 0x01,
                0x0D, 0x0A, 0x2D, 0xB4.toByte(),
                0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
                0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
            )
            Files.write(pkgDir.resolve("preview.png"), dummyPng)
            Files.createDirectories(pkgDir.resolve("assets"))
            Files.write(pkgDir.resolve("assets/secret_decal.png"), dummyPng)
        }
        val res = ContentLoader.loadMapPackage(pkgDir)
        assertTrue(res is ContentResult.Success, "Failed loading .map package: $res")
        return (res as ContentResult.Success).value
    }

    @Test
    fun zeroFrontierStubsRemainingForPhase13B() {
        val repoRoot = Paths.get("").toAbsolutePath().normalize()
        val roots = listOf(
            repoRoot.resolve("src/main/kotlin"),
            repoRoot.resolve("../client/src/main/kotlin").normalize(),
            repoRoot.resolve("core/src/main/kotlin"),
            repoRoot.resolve("client/src/main/kotlin"),
            repoRoot.resolve("Engine/core/src/main/kotlin"),
            repoRoot.resolve("Engine/client/src/main/kotlin"),
        ).filter { Files.isDirectory(it) }.distinct()
        assertTrue(roots.isNotEmpty(), "Could not locate Engine Kotlin source roots from $repoRoot")
        val hits = ArrayList<String>()
        for (root in roots) {
            Files.walk(root).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.forEach { file ->
                    val text = String(Files.readAllBytes(file), StandardCharsets.UTF_8)
                    if (text.contains("FRONTIER-STUB: replaced by ENG-P040")) {
                        hits.add(file.toString())
                    }
                }
            }
        }
        assertTrue(hits.isEmpty(), "Residual ENG-P040 FRONTIER-STUB markers found in: $hits")
    }

    @Test
    fun allTwelveTriggersFourPhaseHandshakeAndTriggerDebugCommand(@TempDir tempDir: Path) {
        val mainScript = """
            state start_count: int = 0
            state after_count: int = 0
            state every_count: int = 0
            state enter_count: int = 0
            state leave_count: int = 0
            state hold_count: int = 0
            state clear_count: int = 0
            state born_count: int = 0
            state dmg_count: int = 0
            state died_count: int = 0
            state credits_count: int = 0
            state elim_count: int = 0
            state sig_count: int = 0
            state arrive_count: int = 0
            state end_count: int = 0
            state toggle_count: int = 0

            on start id=t_start {
                set state.start_count = state.start_count + 1
                emit boot_done
                objective set obj_main active "[gold]Test Objective"
                text screen set hud_1 top_center "[cyan]Started"
            }

            on signal boot_done id=t_sig {
                set state.sig_count = state.sig_count + 1
            }

            after 2t id=t_after {
                set state.after_count = state.after_count + 1
            }

            every 3t warmup=1t id=t_every {
                set state.every_count = state.every_count + 1
            }

            on enter @main:gate_a (u) owner=p1 id=t_enter {
                set state.enter_count = state.enter_count + 1
                tp ${'$'}u @sub:landing
            }

            on leave @main:gate_a (u) id=t_leave {
                set state.leave_count = state.leave_count + 1
            }

            on transfer_arrive @sub:landing (u) id=t_arrive {
                set state.arrive_count = state.arrive_count + 1
                // Second tp on arrival MUST defer to next tick (never same-step ping-pong!)
                tp ${'$'}u @main:gate_a
            }

            on area_hold @main:hold_circle 2t (u) owner=p1 id=t_hold {
                set state.hold_count = state.hold_count + 1
            }

            on area_clear @main:hold_circle 2t id=t_clear {
                set state.clear_count = state.clear_count + 1
            }

            on unit_born (u) owner=p1 id=t_born {
                set state.born_count = state.born_count + 1
            }

            on unit_damaged (u) owner=p1 below_hp=50% id=t_dmg {
                set state.dmg_count = state.dmg_count + 1
            }

            on unit_died (u) owner=p1 id=t_died {
                set state.died_count = state.died_count + 1
            }

            on credits_reach p1 2500 id=t_credits {
                set state.credits_count = state.credits_count + 1
            }

            on player_eliminated p2 id=t_elim {
                set state.elim_count = state.elim_count + 1
            }

            on end id=t_end {
                set state.end_count = state.end_count + 1
            }

            every 1t id=t_toggle {
                set state.toggle_count = state.toggle_count + 1
            }
        """.trimIndent()

        val pkg = writeDualWorldMapPackageDir(tempDir, "scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to mainScript))
        val defs = coreUnits()
        val trigUnits = listOf(
            UnitSpawn("u_runner", "p1", "c_tank", Position(110.0, 170.0), 0.0, worldId = "main"),
            UnitSpawn("u_holder", "p1", "c_tank", Position(240.0, 240.0), 0.0, worldId = "main"),
            UnitSpawn("u_victim", "p1", "c_tank", Position(60.0, 60.0), 0.0, worldId = "main"),
            UnitSpawn("u_remove_me", "p1", "c_tank", Position(60.0, 100.0), 0.0, worldId = "main"),
            UnitSpawn("u_p2_hq", "p2", "commandCenter", Position(100.0, 400.0), 0.0, worldId = "main"),
            UnitSpawn("u_p1_hq", "p1", "commandCenter", Position(100.0, 320.0), 0.0, worldId = "main"),
        )
        val scenario = Scenario.fromMapPackage(
            scenarioId = "p040-006-triggers",
            mapPackage = pkg,
            unitDefinitions = defs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2")),
            units = trigUnits,
            coordinateModel = coordModel,
            timeModel = timeModel,
            movementContract = MovementContract(6.0, 6.0),
            combatContract = combatContractFor(42, trigUnits),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 1000L)),
            matchRulesContract = MatchRulesContract(MatchWinMode.ELIMINATION, 1.0f),
        )

        val host = OfflineSandboxHost(scenario, deploymentEnabled = true)
        val ctx = host.context
        val recorder = ReplayRecorder(
            host,
            ReplayIdentity("v0.11.13", "0".repeat(64), "map:test_scripted.map"),
            interval = 5,
        )
        try {
            fun step(idx: Long) {
                host.advance(Step(idx, 1.0, "sim-tick"))
                recorder.committed()
            }
            fun stateInt(name: String): Long {
                val prog = scenario.compiledScript!!
                val slot = prog.stateByName(name)!!.slot
                val v = ctx.currentStepState.dynamicRules.currentScriptRuntimeStateOrNull()!!.stateAt(slot)
                return (v as ScriptValue.IntVal).value
            }

            // Step 0: on start + signal + toggle_count=1
            step(0)
            assertEquals(1L, stateInt("start_count"))
            assertEquals(1L, stateInt("sig_count"))
            assertEquals(0L, stateInt("after_count"))
            assertEquals(0L, stateInt("born_count"), "Pre-placed units must not trigger on unit_born")
            assertEquals(0, recorder.snapshot().commandCount, "Script primitives must produce 0 replay action frames")

            // Step 1: every warmup=1t fires, area_hold holds for 2nd tick -> fires!
            step(1)
            assertEquals(1L, stateInt("every_count"))
            assertEquals(1L, stateInt("hold_count"))
            assertEquals(0L, stateInt("clear_count"))

            // Move u_runner into @main:gate_a AND remove u_holder so hold_circle becomes clear,
            // also silently remove u_remove_me (MUST NOT fire on unit_died!)
            ctx.currentStepState.units["u_runner"]!!.position = Position(170.0, 170.0)
            ctx.worldPrimitives.execute(
                (WorldPrimitiveParser.parse("/remove u_holder", true) as WorldPrimitiveParseResult.Parsed).command,
                stepIndex = 2L,
            )
            ctx.worldPrimitives.execute(
                (WorldPrimitiveParser.parse("/remove u_remove_me", true) as WorldPrimitiveParseResult.Parsed).command,
                stepIndex = 2L,
            )
            // Spawn a fresh p1 unit (fires unit_born), damage u_victim below 50% (fires once), add credits to 3000
            ctx.worldPrimitives.execute(
                (WorldPrimitiveParser.parse("/spawn c_tank 80 120 p1", true) as WorldPrimitiveParseResult.Parsed).command,
                stepIndex = 2L,
            )
            val victimMaxHp = ctx.currentStepState.units["u_victim"]!!.health!!
            ctx.worldPrimitives.execute(
                (WorldPrimitiveParser.parse("/damage u_victim ${(victimMaxHp * 0.6).toInt()}", true) as WorldPrimitiveParseResult.Parsed).command,
                stepIndex = 2L,
            )
            ctx.worldPrimitives.execute(
                (WorldPrimitiveParser.parse("/credits p1 +2000", true) as WorldPrimitiveParseResult.Parsed).command,
                stepIndex = 2L,
            )

            // Step 2: after 2t, enter gate_a -> tp to sub:landing -> SAME STEP on transfer_arrive (queues return tp to step 3!)
            step(2)
            assertEquals(1L, stateInt("after_count"))
            assertEquals(1L, stateInt("enter_count"))
            assertEquals(1L, stateInt("arrive_count"), "on transfer_arrive must fire on the same step as landing")
            assertEquals(
                "sub",
                ctx.currentStepState.subWorlds!!["sub"]!!.state.units["u_runner"]?.worldId,
                "Secondary tp inside on transfer_arrive must defer to next step (zero same-step ping-pong)",
            )
            assertEquals(1L, stateInt("born_count"))
            assertEquals(1L, stateInt("dmg_count"))
            assertEquals(0L, stateInt("died_count"), "Silent /remove must NOT fire on unit_died")
            assertEquals(1L, stateInt("credits_count"))

            // Second hit on u_victim below 50% MUST NOT re-fire below_hp=50% edge trigger
            ctx.worldPrimitives.execute(
                (WorldPrimitiveParser.parse("/damage u_victim 5", true) as WorldPrimitiveParseResult.Parsed).command,
                stepIndex = 3L,
            )
            // Step 3: deferred tp lands u_runner back in @main:gate_a WITH 3-tile hysteresis lock (so enter_count stays 1!),
            // and hold_circle has been clear for 2 consecutive ticks -> on area_clear fires!
            step(3)
            assertEquals(1L, stateInt("dmg_count"), "below_hp must be first-crossing edge triggered only")
            assertEquals(1L, stateInt("clear_count"))
            assertEquals("main", ctx.currentStepState.subWorlds!!["main"]!!.state.units["u_runner"]?.worldId)

            // Step 4: u_runner sits inside @main:gate_a under hysteresis lock -> enter_count MUST remain 1 (zero ping-pong!)
            step(4)
            assertEquals(1L, stateInt("enter_count"), "Hysteresis lock must prevent re-entering gate_a")
            assertEquals(2L, stateInt("every_count"))

            // Test /trigger disable, list, fire, enable via WorldPrimitives
            val toggleBefore = stateInt("toggle_count")
            val rDis = ctx.worldPrimitives.execute(WorldPrimitiveCommand.TriggerDebug("disable", "t_toggle"), 5L)
            assertEquals(SandboxCommandStatus.APPLIED, rDis.status)
            step(5)
            assertEquals(toggleBefore, stateInt("toggle_count"), "/trigger disable must pause trigger")

            val rFire = ctx.worldPrimitives.execute(WorldPrimitiveCommand.TriggerDebug("fire", "t_toggle"), 6L)
            assertEquals(SandboxCommandStatus.APPLIED, rFire.status)
            assertEquals(toggleBefore + 1L, stateInt("toggle_count"), "/trigger fire must execute immediately")

            val rList = ctx.worldPrimitives.execute(WorldPrimitiveCommand.TriggerDebug("list", null), 6L)
            assertEquals(SandboxCommandStatus.APPLIED, rList.status)
            assertTrue(
                ctx.currentStepState.recentAuthoritativeMessages.any { it.observation.text.contains("Triggers (") },
                "/trigger list must emit trigger diagnostic summary",
            )

            val rEna = ctx.worldPrimitives.execute(WorldPrimitiveCommand.TriggerDebug("enable", "t_toggle"), 6L)
            assertEquals(SandboxCommandStatus.APPLIED, rEna.status)

            // Move u_runner out of gate_a to verify on leave, and /destroy u_victim (fires on unit_died) + u_p2_hq (eliminates p2 & triggers on end!)
            ctx.currentStepState.subWorlds!!["main"]!!.state.units["u_runner"]!!.position = Position(60.0, 200.0)
            ctx.worldPrimitives.execute(
                (WorldPrimitiveParser.parse("/destroy u_victim", true) as WorldPrimitiveParseResult.Parsed).command,
                stepIndex = 6L,
            )
            ctx.worldPrimitives.execute(
                (WorldPrimitiveParser.parse("/destroy u_p2_hq", true) as WorldPrimitiveParseResult.Parsed).command,
                stepIndex = 6L,
            )
            step(6)
            assertTrue(stateInt("leave_count") >= 1L, "Leaving @main:gate_a must trigger on leave")
            assertEquals(1L, stateInt("died_count"), "/destroy must trigger on unit_died")
            assertEquals(1L, stateInt("elim_count"), "Eliminating p2 must trigger on player_eliminated")
            assertEquals(1L, stateInt("end_count"), "Match finish transition must trigger on end once")
            assertEquals(toggleBefore + 2L, stateInt("toggle_count"))

            // Step 7: on end must NOT re-fire after match already finished
            step(7)
            assertEquals(1L, stateInt("end_count"))
        } finally {
            host.close()
        }
    }

    @Test
    fun hundredUnitsDwellingInWatchedRegionsExecutesZeroBytecodeAndZeroSteadyStateAlloc(@TempDir tempDir: Path) {
        val script = """
            state enter_hits: int = 0
            on enter @main:poly_arena (u) {
                set state.enter_hits = state.enter_hits + 1
            }
            on leave @main:poly_arena (u) {
                set state.enter_hits = state.enter_hits - 1
            }
        """.trimIndent()
        val pkg = writeDualWorldMapPackageDir(
            tempDir, "scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to script), singleWorldOnly = true,
        )
        val defs = coreUnits()
        val spawns = ArrayList<UnitSpawn>(102)
        for (i in 0 until 100) {
            val col = i % 10
            val row = i / 10
            spawns.add(UnitSpawn("dwell_$i", "p1", "c_tank", Position(60.0 + col * 36.0, 60.0 + row * 36.0), 0.0))
        }
        spawns.add(UnitSpawn("hq_1", "p1", "commandCenter", Position(120.0, 520.0), 0.0))
        spawns.add(UnitSpawn("hq_2", "p2", "commandCenter", Position(320.0, 520.0), 0.0))

        val scenario = Scenario.fromMapPackage(
            scenarioId = "p040-006-dwell-zero-alloc",
            mapPackage = pkg,
            unitDefinitions = defs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2")),
            units = spawns,
            coordinateModel = coordModel,
            timeModel = timeModel,
            movementContract = MovementContract(6.0, 6.0),
            combatContract = combatContractFor(7, spawns),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 1000L)),
        )
        val initRes = SimulationContext.initialize(scenario)
        assertTrue(initRes is InitResult.Accepted, "Init failed: $initRes")
        val ctx = (initRes as InitResult.Accepted).context
        try {
            // Warm up step 0 & 1
            ctx.advance(Step(0, 1.0, "sim-tick"))
            ctx.advance(Step(1, 1.0, "sim-tick"))
            val rt = ctx.currentStepState.dynamicRules.currentScriptRuntimeStateOrNull()!!
            val instrBefore = rt.totalInstructionsExecuted

            // Run 15 steady-state dwelling steps; units stay inside poly_arena
            for (s in 2L..16L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            assertEquals(instrBefore, rt.totalInstructionsExecuted, "Dwelling units must execute 0 bytecode instructions")

            // Direct steady-state bus diff allocation check via ThreadMXBean (if available on JVM)
            val mx = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
            if (mx != null && mx.isThreadAllocatedMemorySupported && mx.isThreadAllocatedMemoryEnabled) {
                // Warm up one direct call
                ctx.scriptBus.onPostPhysicsPreMailbox(ctx, scenario, 16L)
                val tid = Thread.currentThread().id
                val b0 = mx.getThreadAllocatedBytes(tid)
                ctx.scriptBus.onPostPhysicsPreMailbox(ctx, scenario, 16L)
                val b1 = mx.getThreadAllocatedBytes(tid)
                assertEquals(0L, b1 - b0, "Steady-state dwelling bitmap diff must allocate 0 B/step")
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun fullDynamicWorldSaveV3AndStrippedReplayV2BitExactAndFaultInjection(@TempDir tempDir: Path) {
        val helperScript = """
            export proc bump_wave(tag_name: string) {
                set state.wave = state.wave + 1
                let pt = rand.point(@main:west_zone)
                spawn c_tank ${'$'}pt p1 tag=${'$'}tag_name
                text world set w_banner @main:spawn_pt "[gold]Wave {state.wave}" visibility=always
                text screen set hud_wave top_center "[cyan]Wave {state.wave} | Roll {state.last_roll}"
                objective set obj_wave active "[white]Survive Wave {state.wave}"
            }
        """.trimIndent()
        val mainScript = """
            use "scripts/helper.rwcmd" as h
            state wave: int = 0
            state last_roll: int = 0
            state hero: unit = null
            state hero_alive_checks: int = 0
            state arrived: int = 0
            state gate_events: int = 0

            on start {
                spawn c_tank @main:spawn_pt p1 tag=hero_unit
                spawn c_tank 120 260 -3 neutral_group=guard_squad tag=guard
                spawn c_tank 150 260 -3 neutral_group=guard_squad tag=guard
                spawn c_tank 170 170 p1 tag=watcher_unit
                rule protect_remove add tag=hero_unit
                rule disableAi p2 on
                text world set w_intro @main:spawn_pt "[green]Boot" visibility=always
            }

            on enter @main:gate_a (u) {
                set state.gate_events = state.gate_events + 1
            }

            after 2t {
                zone unlock @main:east_zone
                tile set @main:bridge_patch ground=terrain:2 details=terrain:3 semantics=water on_conflict=push
                damage @e[tag=guard, limit=1] 10 source=p1
                tp @e[tag=hero_unit, limit=1] @sub:landing
            }

            on transfer_arrive @sub:landing (u) {
                set state.hero = u
                set state.arrived = state.arrived + 1
                set state.last_roll = rand.int(100, 999)
                call h.bump_wave("wave_alpha")
            }

            every 4t warmup=5t {
                if is_alive(state.hero) {
                    set state.hero_alive_checks = state.hero_alive_checks + 1
                }
                set state.last_roll = rand.int(100, 999)
                call h.bump_wave("wave_loop")
            }
        """.trimIndent()

        val scriptsMap = linkedMapOf(
            "scripts/main.rwcmd" to mainScript,
            "scripts/helper.rwcmd" to helperScript,
        )
        val pkg = writeDualWorldMapPackageDir(
            tempDir,
            entryScript = "scripts/main.rwcmd",
            scripts = scriptsMap,
            includeDummyPngAssets = true,
        )
        // Verify single-world scripted map hash differs from raw terrain digest & changes on 1-char script edit
        val singleScripted = writeDualWorldMapPackageDir(
            tempDir.resolve("s1"), "scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to "state x: int = 1\non start { set state.x = 2 }"),
            singleWorldOnly = true,
        )
        val singleScriptedEdited = writeDualWorldMapPackageDir(
            tempDir.resolve("s2"), "scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to "state x: int = 1\non start { set state.x = 3 }"),
            singleWorldOnly = true,
        )
        assertNotEquals(replayMapPackageHash(singleScripted), replayMapPackageHash(singleScriptedEdited))

        val defs = coreUnits()
        val persistUnits = listOf(
            UnitSpawn("hq_p1", "p1", "commandCenter", Position(80.0, 380.0), 0.0, worldId = "main"),
            UnitSpawn("hq_p2", "p2", "commandCenter", Position(260.0, 380.0), 0.0, worldId = "main"),
        )
        val scenario = Scenario.fromMapPackage(
            scenarioId = "p040-006-full-persist",
            mapPackage = pkg,
            unitDefinitions = defs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "t1"),
                Player("p2", PlayerControl.AI, "t2"),
                Player(NeutralSeats.HOSTILE_ID, PlayerControl.NONE, null),
                Player(NeutralSeats.PASSIVE_ID, PlayerControl.NONE, null),
            ),
            units = persistUnits,
            coordinateModel = coordModel,
            timeModel = timeModel,
            movementContract = MovementContract(6.0, 6.0),
            combatContract = combatContractFor(2026, persistUnits),
            economyContract = EconomyContract(mapOf("p1" to 1500L, "p2" to 1500L)),
            matchRulesContract = MatchRulesContract(MatchWinMode.ELIMINATION, 1.0f),
        )
        assertEquals(replayMapPackageHash(pkg), replayScenarioMapHash(scenario))

        fun canonicalStateDigest(ctx: SimulationContext): String {
            val st = ctx.currentStepState
            val rules = st.dynamicRules
            val rt = rules.currentScriptRuntimeStateOrNull()
            val rng = rules.currentMapLogicRngOrNull()
            val sb = StringBuilder()
            sb.append("step=").append(ctx.stepIndex).append('|')
            for (sw in scenario.effectiveSubWorlds()) {
                val swSt = st.subWorlds?.get(sw.worldId)?.state ?: st
                sb.append("W:").append(sw.worldId)
                    .append(":pz=").append(swSt.playableZoneMask?.revision ?: -1L)
                    .append(":td=").append(swSt.tileDeltaTable.revision)
                    .append(":tdN=").append(swSt.tileDeltaTable.deltas().size)
                    .append(":wt=").append(rules.worldTextTableFor(sw.worldId).values().joinToString(",") { "${it.id}=${it.rawText}" })
                for (u in swSt.units.values.sortedBy { it.unitId }) {
                    sb.append(";u=").append(u.unitId)
                        .append('@').append(u.worldId)
                        .append(':').append(u.ownerPlayerId)
                        .append(':').append(u.position.x.toRawBits()).append(',').append(u.position.y.toRawBits())
                        .append(':').append((u.health ?: -1.0).toRawBits())
                        .append(":tags=").append(st.scriptSidecar.tagsOf(u.unitId).sorted().joinToString("+"))
                }
                sb.append('|')
            }
            sb.append("st=").append(rules.screenTextValues().joinToString(",") { "${it.id}=${it.rawText}" })
            sb.append("|obj=").append(rules.objectivesSnapshot().joinToString(",") { "${it.id}:${it.status}:${it.text}" })
            sb.append("|rng=").append(rng?.s0).append(',').append(rng?.s1)
            sb.append("|vm=").append(rt?.status).append(':').append(rt?.stateValues?.joinToString(",") { it.formatForText() })
            return sb.toString()
        }

        val host = OfflineSandboxHost(scenario, deploymentEnabled = false)
        val ctx = host.context
        val recorder = ReplayRecorder(
            host,
            ReplayIdentity("v0.11.13", "a".repeat(64), "map:test_scripted.map"),
            interval = 6,
        )
        val goldenDigests = LinkedHashMap<Long, String>()
        val midStep = 6L
        val endStep = 18L
        lateinit var midSaveBytes: ByteArray
        lateinit var encodedTape: ByteArray
        try {
            for (s in 0L..endStep) {
                host.advance(Step(s, 1.0, "sim-tick"))
                recorder.committed()
                goldenDigests[s] = canonicalStateDigest(ctx)
                if (s == midStep) {
                    val out = ByteArrayOutputStream()
                    DataOutputStream(out).use { CheckpointWriter(it).writeWorld(ctx, host = host) }
                    midSaveBytes = out.toByteArray()
                }
            }
            // Verify rich gameplay state actually happened
            val finalMain = ctx.currentStepState.subWorlds!!["main"]!!.state
            assertTrue(finalMain.tileDeltaTable.revision >= 1L, "Tile Delta must be applied")
            assertTrue(finalMain.playableZoneMask!!.revision >= 1L, "Zone unlock must be applied")
            assertTrue(
                finalMain.units.values.filter { ctx.currentStepState.scriptSidecar.hasTag(it.unitId, "guard") }
                    .all { it.ownerPlayerId == NeutralSeats.HOSTILE_ID },
                "Passive neutral squad must provoke -3 -> -2 together",
            )
            val rawTape = recorder.snapshot()
            assertEquals(0, rawTape.commandCount, "Scripted match with no player orders must have 0 replay action frames")
            val embeddedTape = rawTape.withEmbeddedMapPackage(pkg)
            // Verify stripped embedded .map ZIP contains scripts & ZERO .png entries
            val zipBytes = embeddedTape.rawEmbeddedStrippedZipForTest()
            assertNotNull(zipBytes)
            val zipEntries = ArrayList<String>()
            ZipInputStream(ByteArrayInputStream(zipBytes!!)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    zipEntries.add(e.name)
                }
            }
            assertTrue("scripts/main.rwcmd" in zipEntries && "scripts/helper.rwcmd" in zipEntries)
            assertTrue(zipEntries.none { it.endsWith(".png", ignoreCase = true) }, "Stripped .map must omit all PNG assets: $zipEntries")
            encodedTape = embeddedTape.encode()
        } finally {
            host.close()
        }

        // 1. Decode stripped replay tape & verify zero-external-file replay from step 0 AND from mid-match keyframe!
        val decodedTape = ReplayTape.decode(encodedTape)
        val embeddedPkg = decodedTape.embeddedMapPackage()
        assertNotNull(embeddedPkg)
        assertTrue(decodedTape.keySteps.isNotEmpty(), "Tape must include at least one keyframe anchor")

        ReplayDriver(decodedTape, embeddedPkg!!, defs, targetStep = -1L).use { driver ->
            while (!driver.ended) {
                driver.advance()
                val s = driver.host.context.stepIndex
                assertEquals(goldenDigests[s], canonicalStateDigest(driver.host.context), "Step $s replay diverged from golden")
            }
        }
        val anchorStep = decodedTape.keySteps.first()
        ReplayDriver(decodedTape, embeddedPkg, defs, targetStep = anchorStep).use { driver ->
            assertEquals(goldenDigests[anchorStep], canonicalStateDigest(driver.host.context), "Anchor step $anchorStep diverged")
            while (!driver.ended) {
                driver.advance()
                val s = driver.host.context.stepIndex
                assertEquals(goldenDigests[s], canonicalStateDigest(driver.host.context), "Post-anchor step $s diverged")
            }
        }

        // 2. Restore RWRESAVE FORMAT = 3 mid-battle checkpoint into fresh context & verify bit-exact continuation
        val restoredMatch = DataInputStream(ByteArrayInputStream(midSaveBytes)).use {
            CheckpointReader(it).readWorld(embeddedPkg, defs)
        }
        try {
            assertEquals(goldenDigests[midStep], canonicalStateDigest(restoredMatch.context))
            val restoredHost = restoredMatch.host!!
            for (s in (midStep + 1)..endStep) {
                restoredHost.advance(Step(s, 1.0, "sim-tick"))
                assertEquals(goldenDigests[s], canonicalStateDigest(restoredMatch.context), "RWRESAVE v3 resumed step $s diverged")
            }
        } finally {
            restoredMatch.host?.close() ?: restoredMatch.context.close()
        }

        // 3. Fault-injection checks: tampering with state / mapLogicRng / TileDelta / TextDisplay / occupancy MUST diverge!
        fun assertTamperCausesDivergence(label: String, tamper: (SimulationContext) -> Unit) {
            val m = DataInputStream(ByteArrayInputStream(midSaveBytes)).use { CheckpointReader(it).readWorld(embeddedPkg, defs) }
            try {
                tamper(m.context)
                val h = m.host!!
                var diverged = false
                for (s in (midStep + 1)..(midStep + 5)) {
                    h.advance(Step(s, 1.0, "sim-tick"))
                    if (canonicalStateDigest(m.context) != goldenDigests[s]) {
                        diverged = true
                        break
                    }
                }
                assertTrue(diverged, "Fault injection '$label' must be detected as deterministic divergence")
            } finally {
                m.host?.close() ?: m.context.close()
            }
        }
        assertTamperCausesDivergence("state-var") { c ->
            c.currentStepState.dynamicRules.currentScriptRuntimeStateOrNull()!!.setStateAt(0, ScriptValue.IntVal(9999L))
        }
        assertTamperCausesDivergence("mapLogicRng") { c ->
            c.currentStepState.dynamicRules.restoreMapLogicRng(12345L, 67890L)
        }
        assertTamperCausesDivergence("tileDelta") { c ->
            c.currentStepState.tileDeltaTable = com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable.EMPTY
            c.currentStepState.subWorlds!!["main"]!!.state.tileDeltaTable =
                com.rustedwarfare.reforge.core.sim.primitives.SubWorldTileDeltaTable.EMPTY
        }
        assertTamperCausesDivergence("textDisplay") { c ->
            c.currentStepState.dynamicRules.clearScreenText("*")
        }
        assertTamperCausesDivergence("regionOccupancyBitmap") { c ->
            val bus = c.currentStepState.dynamicRules.currentScriptBusStateOrNull()!!
            assertTrue(bus.prevOccupancyWords.isNotEmpty(), "Expected watched region occupancy bitmap")
            bus.prevOccupancyWords[0].fill(0L)
        }
    }

    @Test
    fun reviewRegressionGuardsForRebuildSlotsRollbackAllyAndMalformedCheckpoint(@TempDir tempDir: Path) {
        val script = """
            state enter_cnt: int = 0
            state leave_cnt: int = 0
            state leave_order: string = ""
            state spawned_cnt: int = 0

            on start {
                ally p1 p2 allied
            }

            on enter @main:gate_a (u) {
                set state.enter_cnt = state.enter_cnt + 1
            }

            on leave @main:gate_a (u) {
                set state.leave_cnt = state.leave_cnt + 1
                set state.leave_order = state.leave_order + u.id + ","
            }

            after 1t {
                // Teleport aaa_mover (lowest updateKey) out of main -> shifts zzz_bystander's slotIndex!
                tp aaa_mover @sub:landing
                spawn c_tank 100 100 p1 tag=rb_test
                set state.spawned_cnt = state.spawned_cnt + 1
            }
        """.trimIndent()

        val pkg = writeDualWorldMapPackageDir(tempDir, "scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to script))
        val defs = coreUnits()
        val units = listOf(
            UnitSpawn("aaa_mover", "p1", "c_tank", Position(160.0, 160.0), 0.0, worldId = "main"),
            UnitSpawn("mmm_leaver_a", "p1", "c_tank", Position(170.0, 185.0), 0.0, worldId = "main"),
            UnitSpawn("nnn_leaver_b", "p1", "c_tank", Position(185.0, 165.0), 0.0, worldId = "main"),
            UnitSpawn("zzz_bystander", "p1", "c_tank", Position(185.0, 185.0), 0.0, worldId = "main"),
            UnitSpawn("hq_p1", "p1", "commandCenter", Position(80.0, 420.0), 0.0, worldId = "main"),
            UnitSpawn("hq_p2", "p2", "commandCenter", Position(260.0, 420.0), 0.0, worldId = "main"),
        )
        val scenario = Scenario.fromMapPackage(
            scenarioId = "p040-006-review-guards",
            mapPackage = pkg,
            unitDefinitions = defs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2")),
            units = units,
            coordinateModel = coordModel,
            timeModel = timeModel,
            movementContract = MovementContract(6.0, 6.0),
            combatContract = combatContractFor(99, units),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 1000L)),
            matchRulesContract = MatchRulesContract(MatchWinMode.ELIMINATION, 1.0f),
        )

        val ctx = (SimulationContext.initialize(scenario) as InitResult.Accepted).context
        try {
            fun stateVal(c: SimulationContext, name: String): ScriptValue {
                val slot = scenario.compiledScript!!.stateByName(name)!!.slot
                return c.currentStepState.dynamicRules.currentScriptRuntimeStateOrNull()!!.stateAt(slot)
            }

            // Step 0: on start runs ally p1 p2 allied
            ctx.advance(Step(0, 1.0, "sim-tick"))
            assertEquals(0L, ctx.currentStepState.scriptSpawnSequence)

            // Blocking #2: inject candidate step failure on step 1 -> scriptSpawnSequence MUST roll back to 0!
            var failed = false
            try {
                ctx.advanceWithInjectedFailureForTest(Step(1, 1.0, "sim-tick"))
            } catch (_: IllegalStateException) {
                failed = true
            }
            assertTrue(failed, "Injected candidate step failure must throw")
            assertEquals(0L, ctx.currentStepState.scriptSpawnSequence, "scriptSpawnSequence must roll back on failed step")

            // Now cleanly execute step 1 (tp aaa_mover main->sub shifts zzz_bystander slotIndex, spawn seq -> 1)
            ctx.advance(Step(1, 1.0, "sim-tick"))
            assertEquals(1L, ctx.currentStepState.scriptSpawnSequence)
            assertEquals(0L, (stateVal(ctx, "enter_cnt") as ScriptValue.IntVal).value)

            // Save RWRESAVE v3 on the exact step cross-subworld tp happened!
            val saveBuf = ByteArrayOutputStream()
            DataOutputStream(saveBuf).use { CheckpointWriter(it).writeWorld(ctx) }
            val saveBytes = saveBuf.toByteArray()

            // Move both mmm_leaver_a and nnn_leaver_b out of gate_a simultaneously on step 2 (keep zzz_bystander inside!)
            val restored = DataInputStream(ByteArrayInputStream(saveBytes)).use { CheckpointReader(it).readWorld(pkg, defs) }
            try {
                // Blocking #4: dynamic ally team map must be synced into spatialIndex across all sub-worlds
                val mainTeams = restored.context.currentStepState.subWorlds!!["main"]!!.state.spatialIndex.teamByPlayerId
                val subTeams = restored.context.currentStepState.subWorlds!!["sub"]!!.state.spatialIndex.teamByPlayerId
                assertEquals(mainTeams["p1"], mainTeams["p2"], "Restored main spatialIndex must reflect dynamic ally")
                assertEquals(subTeams["p1"], subTeams["p2"], "Restored sub spatialIndex must reflect dynamic ally")

                // Move both leavers out in BOTH live & restored contexts and advance step 2
                for (c in listOf(ctx, restored.context)) {
                    val mainUnits = c.currentStepState.subWorlds!!["main"]!!.state.units
                    mainUnits["mmm_leaver_a"]!!.position = Position(60.0, 260.0)
                    mainUnits["nnn_leaver_b"]!!.position = Position(60.0, 300.0)
                    c.advance(Step(2, 1.0, "sim-tick"))
                }

                // Blocking #1: stationary zzz_bystander MUST NOT fire spurious enter/leave after rebuildSlots!
                assertEquals(0L, (stateVal(ctx, "enter_cnt") as ScriptValue.IntVal).value, "Bystander must not spuriously re-enter")
                assertEquals(0L, (stateVal(restored.context, "enter_cnt") as ScriptValue.IntVal).value)
                // Blocking #1 + #3: aaa_mover (departed via tp) + mmm_leaver_a + nnn_leaver_b -> exact ascending objectId order!
                val liveLeaveOrder = (stateVal(ctx, "leave_order") as ScriptValue.StrVal).value
                val restoredLeaveOrder = (stateVal(restored.context, "leave_order") as ScriptValue.StrVal).value
                assertEquals("aaa_mover,mmm_leaver_a,nnn_leaver_b,", liveLeaveOrder)
                assertEquals(liveLeaveOrder, restoredLeaveOrder, "Multi-unit on leave order must match across save/load")
            } finally {
                restored.context.close()
            }

            // Blocking #6: mismatched script hash & malformed/NaN/OOB dynamic checkpoint payloads must be rejected
            val tamperedScriptPkg = writeDualWorldMapPackageDir(
                tempDir.resolve("tampered_script"),
                "scripts/main.rwcmd",
                mapOf("scripts/main.rwcmd" to "state x: int = 1\non start { set state.x = 2 }"),
            )
            var rejectedMismatch = false
            try {
                DataInputStream(ByteArrayInputStream(saveBytes)).use { CheckpointReader(it).readWorld(tamperedScriptPkg, defs) }
            } catch (_: IllegalArgumentException) {
                rejectedMismatch = true
            }
            assertTrue(rejectedMismatch, "Checkpoint restored against mismatched compiled script must be rejected")

            // Direct malformed TileDelta (OOB col), negative sequence, and mismatched state valCount rejection checks
            val oobDeltaBytes = ByteArrayOutputStream().also { out ->
                DataOutputStream(out).use { dos ->
                    val w = CheckpointWriter(dos)
                    w.long(1L) // rev
                    w.int(1) // count
                    w.int(9999) // OOB col
                    w.int(0)
                    w.int(1); w.int(0); w.int(0); w.int(0); w.int(0)
                }
            }.toByteArray()
            var rejectedOobDelta = false
            try {
                DataInputStream(ByteArrayInputStream(oobDeltaBytes)).use { dis ->
                    StateReader(CheckpointReader(dis), pkg.defaultSubWorld.map, defs).readSubWorldTileDeltaTable()
                }
            } catch (_: IllegalArgumentException) {
                rejectedOobDelta = true
            }
            assertTrue(rejectedOobDelta, "Out-of-bounds TileDelta col must be rejected")

            val negSeqBytes = ByteArrayOutputStream().also { out ->
                DataOutputStream(out).use { dos ->
                    CheckpointWriter(dos).long(-1L)
                }
            }.toByteArray()
            var rejectedNegSeq = false
            try {
                DataInputStream(ByteArrayInputStream(negSeqBytes)).use { dis ->
                    StateReader(CheckpointReader(dis), pkg.defaultSubWorld.map, defs)
                        .readDynamicWorldAndScriptState(ctx, ctx.currentStepState, scenario)
                }
            } catch (_: IllegalArgumentException) {
                rejectedNegSeq = true
            }
            assertTrue(rejectedNegSeq, "Negative nextOrderActionSeq in RWRESAVE v3 must be rejected")

            // Malformed script VM state valCount (1 != 4) rejected cleanly without ArrayIndexOutOfBoundsException
            val badValCountBytes = ByteArrayOutputStream().also { out ->
                DataOutputStream(out).use { dos ->
                    val w = CheckpointWriter(dos)
                    w.long(0L); w.long(1L); w.long(0L) // seqs
                    w.int(0) // pendingTileMutations
                    w.int(0) // scriptSidecar
                    w.int(0) // removeProtectionRules
                    w.boolean(false) // dynamicRules
                    w.boolean(true) // hasRt
                    w.int(0) // ACTIVE
                    w.boolean(false) // no fault
                    w.long(0L); w.long(0L) // noop, instr
                    w.int(1) // mismatched valCount (script has 4 state vars!)
                }
            }.toByteArray()
            var rejectedBadValCount = false
            try {
                DataInputStream(ByteArrayInputStream(badValCountBytes)).use { dis ->
                    StateReader(CheckpointReader(dis), pkg.defaultSubWorld.map, defs)
                        .readDynamicWorldAndScriptState(ctx, ctx.currentStepState, scenario)
                }
            } catch (_: IllegalArgumentException) {
                rejectedBadValCount = true
            }
            assertTrue(rejectedBadValCount, "Mismatched script state valCount in RWRESAVE v3 must be rejected")
        } finally {
            ctx.close()
        }
    }
}
