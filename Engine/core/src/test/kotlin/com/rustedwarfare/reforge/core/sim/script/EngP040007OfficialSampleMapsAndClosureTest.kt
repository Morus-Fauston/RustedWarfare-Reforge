package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandRequest
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointReader
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointWriter
import com.rustedwarfare.reforge.core.sim.checkpoint.readWorld
import com.rustedwarfare.reforge.core.sim.checkpoint.writeWorld
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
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
import java.nio.file.attribute.FileTime
import java.util.TreeMap
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Official playable sample `.map` generator verifier & full-stack end-to-end regression suite
 * for Phase 13 Wave B closure (`ENG-P040-007` / `v0.11.14`):
 * - `dual_front_transfer.map` (multi-world strip transfer + `wake_on_enter` + `.rwh` module contract + `defs/` headers)
 * - `corridor_breakthrough.map` (concave N-shape corridor + `area_hold -> zone unlock` + `-3 -> -2` neutral group +
 *   `tile set` bridge construction + `rand.*` waves + `protect_remove` + dual-mode rich text)
 */
class EngP040007OfficialSampleMapsAndClosureTest {
    private val coordModel = CoordinateModel(
        "screen-plane", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("fixed-sim-tick", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")

    private fun builtInPack(): LoadedContentPack =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value

    private fun repoRoot(): Path {
        val cwd = Paths.get("").toAbsolutePath().normalize()
        return when {
            Files.isDirectory(cwd.resolve("SimulationTest")) -> cwd
            Files.isDirectory(cwd.resolve("../SimulationTest").normalize()) -> cwd.resolve("../").normalize()
            Files.isDirectory(cwd.resolve("../../SimulationTest").normalize()) -> cwd.resolve("../../").normalize()
            else -> error("Could not locate repository root from $cwd")
        }
    }

    private fun combatContractFor(seed: Int, units: List<UnitSpawn>): CombatContract =
        CombatContract(
            worldSeed = seed,
            initialFrameCounter = 0,
            unitObjectIds = units.withIndex().associate { (i, u) -> u.unitId to (i + 1L) },
            nextObjectId = units.size + 1L,
        )

    private fun buildOfficialMapsIfRequested(pack: LoadedContentPack) {
        if (!java.lang.Boolean.getBoolean("reforge.generateOfficialMaps") &&
            System.getenv("RWRE_GENERATE_OFFICIAL_MAPS") != "1"
        ) return
        val root = repoRoot()
        val dualBytes = generateDualFrontTransferZip(pack)
        val corridorBytes = generateCorridorBreakthroughZip(pack)
        val targets = listOf(
            root.resolve("SimulationTest/public/inputs/p040-official-maps"),
            root.resolve("Engine/client/src/main/resources/maps/skirmish"),
        )
        for (dir in targets) {
            Files.createDirectories(dir)
            Files.write(dir.resolve("dual_front_transfer.map"), dualBytes)
            Files.write(dir.resolve("corridor_breakthrough.map"), corridorBytes)
        }
    }

    @Test
    fun officialSampleMapsExistAndMatchSingleSourceRwhAndZeroDefsDependency(@TempDir tempDir: Path) {
        val pack = builtInPack()
        buildOfficialMapsIfRequested(pack)
        val root = repoRoot()
        val inputDir = root.resolve("SimulationTest/public/inputs/p040-official-maps")
        val resDir = root.resolve("Engine/client/src/main/resources/maps/skirmish")

        for (name in listOf("dual_front_transfer.map", "corridor_breakthrough.map")) {
            val fInput = inputDir.resolve(name)
            val fRes = resDir.resolve(name)
            assertTrue(Files.isRegularFile(fInput), "Missing official sample map in public inputs: $fInput")
            assertTrue(Files.isRegularFile(fRes), "Missing official sample map in client resources: $fRes")
            val bInput = Files.readAllBytes(fInput)
            val bRes = Files.readAllBytes(fRes)
            assertArrayEquals(bInput, bRes, "Client resource copy of $name must match public input byte-for-byte")

            val loaded = ContentLoader.loadMapPackage(fInput)
            assertTrue(loaded is ContentResult.Success, "Failed to load $name: $loaded")
            val pkg = (loaded as ContentResult.Success).value
            assertNotNull(pkg.compiledScript, "$name must carry a compiled .rwcmd script")
            assertNotNull(pkg.previewImage, "$name must include a crisp preview.png")

            // Verify 3-layer defs/*.rwh inside archive match single-source RwhExporter
            val entries = readZipEntries(bInput)
            assertEquals(RwhExporter.exportStdRwh(), String(entries.getValue("defs/std.rwh"), StandardCharsets.UTF_8))
            assertEquals(
                RwhExporter.exportModRwh(pack),
                String(entries.getValue("defs/mods/reforge_core.rwh"), StandardCharsets.UTF_8),
            )
            assertEquals(
                RwhExporter.exportMapObjectsRwh(pkg),
                String(entries.getValue("defs/map_objects.rwh"), StandardCharsets.UTF_8),
            )

            // Deleting defs/ must have ZERO effect on loading and compiled bytecode hash!
            val stripped = tempDir.resolve("nodefs_$name")
            writeDeterministicZip(stripped, entries.filterKeys { !it.startsWith("defs/") })
            val loadedNoDefs = ContentLoader.loadMapPackage(stripped)
            assertTrue(loadedNoDefs is ContentResult.Success, "Stripping defs/ must not break $name: $loadedNoDefs")
            assertEquals(
                pkg.compiledScript!!.contentHash,
                (loadedNoDefs as ContentResult.Success).value.compiledScript!!.contentHash,
            )
        }
    }

    @Test
    fun dualFrontTransferEndToEndGameplaySaveV3AndReplayV2() {
        val pack = builtInPack()
        buildOfficialMapsIfRequested(pack)
        val mapFile = repoRoot().resolve("SimulationTest/public/inputs/p040-official-maps/dual_front_transfer.map")
        val pkg = (ContentLoader.loadMapPackage(mapFile) as ContentResult.Success).value
        assertEquals("reforge:dual_front_transfer", pkg.id)
        assertEquals(2, pkg.worlds.size)
        assertTrue(pkg.worldById("bunker")!!.wakeOnEnter)

        val units = listOf(
            UnitSpawn("hq_p1", "p1", "commandCenter", Position(100.0, 320.0), 0.0, worldId = "surface"),
            UnitSpawn("hq_p2", "p2", "commandCenter", Position(860.0, 320.0), 0.0, worldId = "surface"),
            UnitSpawn("vanguard_north", "p1", "c_tank", Position(190.0, 260.0), 0.0, worldId = "surface"),
            UnitSpawn("vanguard_south", "p1", "c_tank", Position(190.0, 360.0), 0.0, worldId = "surface"),
        )
        val scenario = Scenario.fromMapPackage(
            scenarioId = "official-dual-front-e2e",
            mapPackage = pkg,
            unitDefinitions = pack.units,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2")),
            units = units,
            coordinateModel = coordModel,
            timeModel = timeModel,
            movementContract = MovementContract(6.0, 6.0),
            combatContract = combatContractFor(20260701, units),
            economyContract = EconomyContract(mapOf("p1" to 1200L, "p2" to 1200L)),
            matchRulesContract = MatchRulesContract(MatchWinMode.ELIMINATION, 1.0f),
        )

        val host = OfflineSandboxHost(scenario, deploymentEnabled = true)
        val ctx = host.context
        val recorder = ReplayRecorder(
            host,
            ReplayIdentity("v0.11.14", "1".repeat(64), "map:dual_front_transfer.map"),
            interval = 80,
        )
        val golden = LinkedHashMap<Long, String>()
        lateinit var midSave: ByteArray
        lateinit var tapeBytes: ByteArray
        var step = 0L
        var actionSeq = 1L
        var cmdSeq = 1L
        var midStep = -1L
        var endStep = -1L
        var externalActionsSubmitted = 0
        try {
            fun stateInt(c: SimulationContext, name: String): Long {
                val slot = pkg.compiledScript!!.stateByName(name)!!.slot
                return (c.currentStepState.dynamicRules.currentScriptRuntimeStateOrNull()!!.stateAt(slot) as ScriptValue.IntVal).value
            }

            fun advanceOne() {
                host.advance(Step(step, 1.0, "sim-tick"))
                recorder.committed()
                golden[step] = canonicalDigest(ctx, scenario)
                step++
            }

            fun moveUnit(uid: String, x: Double, y: Double) {
                externalActionsSubmitted++
                ctx.submit(MoveAction("act-${actionSeq++}", "p1", uid, Position(x, y), ctx.world))
            }

            // Step 0: on start fires banner, objective, HUD, world texts; bunker starts dormant
            advanceOne()
            assertTrue(ctx.currentStepState.dynamicRules.screenTextValues().any { it.id == "hud_front" })
            assertTrue(ctx.currentStepState.dynamicRules.objectivesSnapshot().any { it.id == "obj_flank" })
            assertEquals(false, ctx.currentStepState.subWorlds!!["bunker"]!!.awake)

            // 1. Move two tanks with distinct Y coordinates into @surface:portal_alpha (x=220..260, y=240..400)
            //    to verify Rect->Rect relative (u,v) formation preservation + wake_on_enter!
            moveUnit("vanguard_north", 240.0, 260.0)
            moveUnit("vanguard_south", 240.0, 360.0)
            var arrivedStep = -1L
            repeat(60) {
                advanceOne()
                val bunkerUnits = ctx.currentStepState.subWorlds!!["bunker"]!!.state.units
                if (arrivedStep < 0L && "vanguard_north" in bunkerUnits && "vanguard_south" in bunkerUnits) {
                    arrivedStep = step - 1L
                }
            }
            assertTrue(arrivedStep >= 0L, "Both vanguard tanks must enter @surface:portal_alpha and land in bunker")
            assertEquals(true, ctx.currentStepState.subWorlds!!["bunker"]!!.awake, "Bunker must wake on legal landing")
            val bNorth = ctx.currentStepState.subWorlds!!["bunker"]!!.state.units["vanguard_north"]!!
            val bSouth = ctx.currentStepState.subWorlds!!["bunker"]!!.state.units["vanguard_south"]!!
            assertTrue(
                bSouth.position.y - bNorth.position.y >= 40.0,
                "Rect->Rect strip tp must preserve relative Y formation (north=${bNorth.position.y}, south=${bSouth.position.y})",
            )
            val transfersAfterEntry = stateInt(ctx, "transfers_total")
            assertTrue(transfersAfterEntry >= 2L, "Expected >=2 transfers on bunker arrival, got $transfersAfterEntry")

            // 2. Real 3-tile (60px) hysteresis proof on BIDIRECTIONAL @bunker:tunnel_west (x=80..120):
            //    Move vanguard_north out to x=145 (25px east of tunnel_west edge, INSIDE 60px deadzone) then back to x=100!
            moveUnit("vanguard_north", 145.0, bNorth.position.y)
            var exitedInsideDeadzone = false
            repeat(120) {
                advanceOne()
                val u = ctx.currentStepState.subWorlds!!["bunker"]!!.state.units["vanguard_north"]
                if (u != null && u.position.x in 126.0..175.0) {
                    exitedInsideDeadzone = true
                }
            }
            assertTrue(exitedInsideDeadzone, "vanguard_north must step outside tunnel_west edge (x>120) while staying inside 60px deadzone")
            moveUnit("vanguard_north", 100.0, bNorth.position.y)
            var reenteredInsideDeadzone = false
            repeat(120) {
                advanceOne()
                val u = ctx.currentStepState.subWorlds!!["bunker"]!!.state.units["vanguard_north"]
                if (u != null && u.position.x <= 115.0) {
                    reenteredInsideDeadzone = true
                }
            }
            assertTrue(reenteredInsideDeadzone, "vanguard_north must re-enter tunnel_west while locked")
            assertNotNull(
                ctx.currentStepState.subWorlds!!["bunker"]!!.state.units["vanguard_north"],
                "3-tile (60px) hysteresis lock must block ping-pong back through bidirectional @bunker:tunnel_west",
            )
            assertEquals(
                transfersAfterEntry,
                stateInt(ctx, "transfers_total"),
                "Zero ping-pong transfer count increments while inside 3-tile deadzone",
            )

            // 3. Clear 3-tile deadzone (>60px east of x=120 -> x>=200) then re-enter @bunker:tunnel_west -> bidirectional return to surface!
            moveUnit("vanguard_north", 215.0, bNorth.position.y)
            var clearedDeadzone = false
            for (i in 0 until 200) {
                advanceOne()
                val u = ctx.currentStepState.subWorlds!!["bunker"]!!.state.units["vanguard_north"]
                if (u != null && u.position.x >= 200.0) {
                    clearedDeadzone = true
                    break
                }
            }
            assertTrue(clearedDeadzone, "vanguard_north must travel past 3-tile (60px) deadzone (x>=200)")
            moveUnit("vanguard_north", 100.0, bNorth.position.y)
            var returnedToSurface = false
            for (i in 0 until 220) {
                advanceOne()
                if ("vanguard_north" in ctx.currentStepState.subWorlds!!["surface"]!!.state.units) {
                    returnedToSurface = true
                    break
                }
            }
            assertTrue(
                returnedToSurface,
                "After clearing 3-tile deadzone, re-entering @bunker:tunnel_west must bidirectionally transfer back to @surface:portal_alpha",
            )
            assertTrue(stateInt(ctx, "transfers_total") > transfersAfterEntry)

            // 4. Advance vanguard_south across bunker to @bunker:tunnel_east (x=600..640) -> arrives at @surface:portal_beta!
            externalActionsSubmitted++
            host.submit(SandboxCommandRequest(cmdSeq++, ctx.world, host.generation, "/tp vanguard_south bunker 575 240"))
            advanceOne()
            moveUnit("vanguard_south", 620.0, 240.0)
            var arrivedEast = false
            for (i in 0 until 120) {
                advanceOne()
                if ("vanguard_south" in ctx.currentStepState.subWorlds!!["surface"]!!.state.units) {
                    arrivedEast = true
                    break
                }
            }
            assertTrue(arrivedEast, "vanguard_south must exit @bunker:tunnel_east to @surface:portal_beta")
            assertTrue(ctx.currentStepState.dynamicRules.objectivesSnapshot().any { it.id == "obj_finish" })

            // Capture mid-battle RWRESAVE v3 right after returning to surface
            midStep = step - 1L
            val saveOut = ByteArrayOutputStream()
            DataOutputStream(saveOut).use { CheckpointWriter(it).writeWorld(ctx, host = host) }
            midSave = saveOut.toByteArray()

            // Finish match cleanly via authoritative dev command recorded in replay
            advanceOne()
            advanceOne()
            externalActionsSubmitted++
            host.submit(SandboxCommandRequest(cmdSeq++, ctx.world, host.generation, "/destroy hq_p2"))
            repeat(4) { advanceOne() }
            endStep = step - 1L

            assertEquals(MatchOutcomeKind.TEAM_VICTORY, ctx.currentStepState.matchRuntime?.outcomeKind)
            assertTrue(
                ctx.currentStepState.dynamicRules.screenTextValues()
                    .any { it.id == "hud_front" && it.rawText.contains("战役结束") },
                "on end must update top_center HUD",
            )

            // Replay tape contains ONLY external player actions/dev cmds (ZERO script-originated frames!)
            val rawTape = recorder.snapshot()
            assertEquals(
                externalActionsSubmitted,
                rawTape.commandCount,
                "Script-triggered primitives must add 0 extra frames to .rwrereplay v2",
            )
            tapeBytes = rawTape.withEmbeddedMapPackage(pkg).encode()
        } finally {
            host.close()
        }

        // Verify RWRESAVE v3 restore at midStep -> endStep bit-exact!
        val decoded = ReplayTape.decode(tapeBytes)
        val embPkg = decoded.embeddedMapPackage()!!
        val restored = DataInputStream(ByteArrayInputStream(midSave)).use { CheckpointReader(it).readWorld(embPkg, pack.units) }
        try {
            assertEquals(golden[midStep], canonicalDigest(restored.context, scenario))
            for (s in (midStep + 1)..(midStep + 2)) {
                restored.host!!.advance(Step(s, 1.0, "sim-tick"))
                assertEquals(golden[s], canonicalDigest(restored.context, scenario), "RWRESAVE v3 step $s diverged")
            }
        } finally {
            restored.host?.close() ?: restored.context.close()
        }

        // Verify stripped embedded .map .rwrereplay v2 from STEP 0 all the way through endStep (100% bit-exact)!
        ReplayDriver(decoded, embPkg, pack.units, targetStep = -1L).use { driver ->
            while (!driver.ended) {
                driver.advance()
                val s = driver.host.context.stepIndex
                assertEquals(golden[s], canonicalDigest(driver.host.context, scenario), "DualFront replay step $s diverged")
            }
            assertEquals(endStep, driver.host.context.stepIndex)
        }
    }

    @Test
    fun corridorBreakthroughEndToEndGameplaySaveV3AndReplayV2() {
        val pack = builtInPack()
        buildOfficialMapsIfRequested(pack)
        val mapFile = repoRoot().resolve("SimulationTest/public/inputs/p040-official-maps/corridor_breakthrough.map")
        val pkg = (ContentLoader.loadMapPackage(mapFile) as ContentResult.Success).value
        assertEquals("reforge:corridor_breakthrough", pkg.id)

        val units = listOf(
            UnitSpawn("hq_p1", "p1", "commandCenter", Position(160.0, 640.0), 0.0, worldId = "main"),
            UnitSpawn("hq_p2", "p2", "commandCenter", Position(920.0, 200.0), 0.0, worldId = "main"),
        )
        val scenario = Scenario.fromMapPackage(
            scenarioId = "official-corridor-e2e",
            mapPackage = pkg,
            unitDefinitions = pack.units,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "t1"),
                Player("p2", PlayerControl.AI, "t2"),
                Player(NeutralSeats.HOSTILE_ID, PlayerControl.NONE, null),
                Player(NeutralSeats.PASSIVE_ID, PlayerControl.NONE, null),
            ),
            units = units,
            coordinateModel = coordModel,
            timeModel = timeModel,
            movementContract = MovementContract(6.0, 6.0),
            combatContract = combatContractFor(20260702, units),
            economyContract = EconomyContract(mapOf("p1" to 1500L, "p2" to 1500L)),
            matchRulesContract = MatchRulesContract(MatchWinMode.ELIMINATION, 1.0f),
        )

        val host = OfflineSandboxHost(scenario, deploymentEnabled = true)
        val ctx = host.context
        val recorder = ReplayRecorder(
            host,
            ReplayIdentity("v0.11.14", "2".repeat(64), "map:corridor_breakthrough.map"),
            interval = 20,
        )
        val golden = LinkedHashMap<Long, String>()
        lateinit var midSave: ByteArray
        lateinit var tapeBytes: ByteArray
        val midStep = 36L
        val endStep = 48L
        var cmdSeq = 1L
        var externalCmds = 0
        try {
            fun stateInt(c: SimulationContext, name: String): Long {
                val slot = pkg.compiledScript!!.stateByName(name)!!.slot
                return (c.currentStepState.dynamicRules.currentScriptRuntimeStateOrNull()!!.stateAt(slot) as ScriptValue.IntVal).value
            }

            fun submitDev(cmd: String) {
                externalCmds++
                host.submit(SandboxCommandRequest(cmdSeq++, ctx.world, host.generation, cmd))
            }

            // Step 0: on start spawns VIP tank (protected), passive neutral sentries (-3), dormant east garrison, HUD & texts
            host.advance(Step(0, 1.0, "sim-tick")); recorder.committed()
            golden[0] = canonicalDigest(ctx, scenario)
            assertEquals(1L, stateInt(ctx, "phase"))
            assertEquals(0L, ctx.currentStepState.tileDeltaTable.revision)
            val hqP2Initial = ctx.currentStepState.units["hq_p2"]!!
            assertTrue(
                !ctx.currentStepState.playableZoneMask!!.isPlayableCell(
                    (hqP2Initial.position.x / 20.0).toInt(),
                    (hqP2Initial.position.y / 20.0).toInt(),
                ),
                "East garrison HQ must start dormant inside locked stage_two_n_east",
            )

            // Queue authoritative dev commands through OfflineSandboxHost so ReplayRecorder captures them cleanly:
            // 1) /remove @e[tag=vip_spearhead] -> skipped by rule protect_remove!
            // 2) /damage @e[tag=sentry, limit=1] 15 source=p1 -> entire gate_sentries group flips -3 -> -2!
            // 3) /tp @e[tag=vip_spearhead] 450 360 -> enters @main:beacon_hold to hold for 30t!
            val removeSeq = cmdSeq
            submitDev("/remove @e[tag=vip_spearhead]")
            submitDev("/damage @e[tag=sentry, limit=1] 15 source=p1")
            submitDev("/tp @e[tag=vip_spearhead] 450 360")

            for (s in 1L..endStep) {
                if (s == 45L) {
                    submitDev("/destroy hq_p2")
                }
                host.advance(Step(s, 1.0, "sim-tick")); recorder.committed()
                golden[s] = canonicalDigest(ctx, scenario)
                if (s == 1L) {
                    val removeReceipt = host.receipt(removeSeq)!!
                    assertTrue(removeReceipt.protectedSkippedCount >= 1, "VIP spearhead must be protected from silent /remove")
                    val sentries = ctx.currentStepState.units.values.filter { ctx.currentStepState.scriptSidecar.hasTag(it.unitId, "sentry") }
                    assertTrue(sentries.size >= 2 && sentries.all { it.ownerPlayerId == NeutralSeats.HOSTILE_ID })
                }
                if (s == midStep) {
                    val out = ByteArrayOutputStream()
                    DataOutputStream(out).use { CheckpointWriter(it).writeWorld(ctx, host = host) }
                    midSave = out.toByteArray()
                }
            }

            assertEquals(2L, stateInt(ctx, "phase"), "Holding beacon_hold 30t must advance corridor to phase 2")
            assertTrue(ctx.currentStepState.tileDeltaTable.revision >= 1L, "tile set must build bridge across canal")
            assertTrue(ctx.currentStepState.playableZoneMask!!.revision >= 1L, "zone unlock must unlock stage_two_n_east")
            assertTrue(
                ctx.currentStepState.playableZoneMask!!.isPlayableCell(
                    (hqP2Initial.position.x / 20.0).toInt(),
                    (hqP2Initial.position.y / 20.0).toInt(),
                ),
                "East garrison HQ cell must be unlocked after phase 2 zone unlock",
            )
            assertTrue(stateInt(ctx, "waves_spawned") >= 1L, "Reinforcement wave must spawn via rand.point")
            assertTrue(ctx.currentStepState.dynamicRules.objectivesSnapshot().any { it.id == "obj_phase2" })
            assertEquals(MatchOutcomeKind.TEAM_VICTORY, ctx.currentStepState.matchRuntime?.outcomeKind)
            assertTrue(
                ctx.currentStepState.dynamicRules.screenTextValues()
                    .any { it.id == "hud_score" && it.rawText.contains("突破胜利") },
                "on end must update top_center hud_score",
            )

            val rawTape = recorder.snapshot()
            assertEquals(externalCmds, rawTape.commandCount, "Script primitives must add 0 extra frames to replay")
            tapeBytes = rawTape.withEmbeddedMapPackage(pkg).encode()
        } finally {
            host.close()
        }

        // Verify RWRESAVE v3 cross-instance restore from midStep (step 36) -> step 44 (before external destroy) bit-exact!
        val decoded = ReplayTape.decode(tapeBytes)
        val embPkg = decoded.embeddedMapPackage()!!
        val restored = DataInputStream(ByteArrayInputStream(midSave)).use { CheckpointReader(it).readWorld(embPkg, pack.units) }
        try {
            assertEquals(golden[midStep], canonicalDigest(restored.context, scenario))
            for (s in (midStep + 1)..44L) {
                restored.host!!.advance(Step(s, 1.0, "sim-tick"))
                assertEquals(golden[s], canonicalDigest(restored.context, scenario), "Corridor RWRESAVE v3 step $s diverged")
            }
        } finally {
            restored.host?.close() ?: restored.context.close()
        }

        // Verify stripped embedded .map .rwrereplay v2 from STEP 0 all the way through endStep (100% bit-exact)!
        ReplayDriver(decoded, embPkg, pack.units, targetStep = -1L).use { driver ->
            while (!driver.ended) {
                driver.advance()
                val s = driver.host.context.stepIndex
                assertEquals(golden[s], canonicalDigest(driver.host.context, scenario), "Corridor step-0 replay step $s diverged")
            }
            assertEquals(endStep, driver.host.context.stepIndex)
        }

        // Also verify anchor keyframe jump (step 20) -> endStep bit-exact!
        val anchor = decoded.keySteps.first()
        ReplayDriver(decoded, embPkg, pack.units, targetStep = anchor).use { driver ->
            assertEquals(golden[anchor], canonicalDigest(driver.host.context, scenario))
            while (!driver.ended) {
                driver.advance()
                val s = driver.host.context.stepIndex
                assertEquals(golden[s], canonicalDigest(driver.host.context, scenario), "Corridor anchor replay step $s diverged")
            }
        }
    }

    private fun canonicalDigest(ctx: SimulationContext, scenario: Scenario): String {
        val st = ctx.currentStepState
        val rules = st.dynamicRules
        val rt = rules.currentScriptRuntimeStateOrNull()
        val rng = rules.currentMapLogicRngOrNull()
        val sb = StringBuilder()
        sb.append("s=").append(ctx.stepIndex)
        for (sw in scenario.effectiveSubWorlds()) {
            val swSt = st.subWorlds?.get(sw.worldId)?.state ?: st
            sb.append("|W:").append(sw.worldId)
                .append(":pz=").append(swSt.playableZoneMask?.revision ?: -1L)
                .append(":td=").append(swSt.tileDeltaTable.revision)
                .append(":wt=").append(rules.worldTextTableFor(sw.worldId).values().joinToString(",") { "${it.id}=${it.rawText}" })
            for (u in swSt.units.values.sortedBy { it.unitId }) {
                sb.append(";u=").append(u.unitId).append('@').append(u.worldId)
                    .append(':').append(u.ownerPlayerId)
                    .append(':').append(u.position.x.toRawBits()).append(',').append(u.position.y.toRawBits())
                    .append(':').append((u.health ?: -1.0).toRawBits())
            }
        }
        sb.append("|st=").append(rules.screenTextValues().joinToString(",") { "${it.id}=${it.rawText}" })
        sb.append("|obj=").append(rules.objectivesSnapshot().joinToString(",") { "${it.id}:${it.status}:${it.text}" })
        sb.append("|rng=").append(rng?.s0).append(',').append(rng?.s1)
        sb.append("|vm=").append(rt?.status).append(':').append(rt?.stateValues?.joinToString(",") { it.formatForText() })
        return sb.toString()
    }

    // ---- Official Self-Owned `.map` Package Deterministic Builders ----

    private fun generateDualFrontTransferZip(pack: LoadedContentPack): ByteArray {
        val sw = 48
        val sh = 32
        val sGround = IntArray(sw * sh) { 1 } // grass
        val sSem = ShortArray(sw * sh) { 0 }
        for (r in 0 until sh) {
            for (c in 0 until sw) {
                val idx = r * sw + c
                val isBorderCliff = (r == 0 || r == sh - 1) && c in 12..35
                val isRiver = c in 22..25 && r !in 7..9 && r !in 22..24
                val isBridge = c in 22..25 && (r in 7..9 || r in 22..24)
                val isPortalPad = (c in 11..12 || c in 35..36) && r in 12..19
                val isRoad = r == 16 && c in 6..41 && c !in 22..25
                when {
                    isBorderCliff -> {
                        sGround[idx] = 5
                        sSem[idx] = (TilesBinCodec.SEM_LAND_BLOCKED or TilesBinCodec.SEM_WATER_BLOCKED or TilesBinCodec.SEM_HOVER_BLOCKED or TilesBinCodec.SEM_CLIFF_CELL).toShort()
                    }
                    isRiver -> {
                        sGround[idx] = 3
                        sSem[idx] = (TilesBinCodec.SEM_LAND_BLOCKED or TilesBinCodec.SEM_WATER_CELL or TilesBinCodec.SEM_NATIVE_LIQUID_CELL).toShort()
                    }
                    isBridge -> {
                        sGround[idx] = 4
                        sSem[idx] = 0
                    }
                    isPortalPad -> {
                        sGround[idx] = 6
                        sSem[idx] = 0
                    }
                    isRoad -> {
                        sGround[idx] = 2
                        sSem[idx] = 0
                    }
                }
            }
        }
        // Resource pools near both HQs
        for ((c, r) in listOf(4 to 12, 4 to 20, 43 to 12, 43 to 20)) {
            sSem[r * sw + c] = TilesBinCodec.SEM_RESOURCE_POOL.toShort()
        }
        val surfaceTiles = TilesBinCodec.encode(sw, sh, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, sGround)), sSem)

        val bw = 36
        val bh = 24
        val bGround = IntArray(bw * bh) { 2 } // subterranean dirt
        val bSem = ShortArray(bw * bh) { 0 }
        for (r in 0 until bh) {
            for (c in 0 until bw) {
                val idx = r * bw + c
                if (r == 0 || r == bh - 1 || c == 0 || c == bw - 1) {
                    bGround[idx] = 5
                    bSem[idx] = (TilesBinCodec.SEM_LAND_BLOCKED or TilesBinCodec.SEM_WATER_BLOCKED or TilesBinCodec.SEM_HOVER_BLOCKED or TilesBinCodec.SEM_CLIFF_CELL).toShort()
                } else if ((c in 4..5 || c in 30..31) && r in 8..15) {
                    bGround[idx] = 6
                }
            }
        }
        val bunkerTiles = TilesBinCodec.encode(bw, bh, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, bGround)), bSem)

        val surfaceObjects = """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 1, "name": "spawn_p1", "kind": "spawn", "shape": {"type": "point", "x": 120, "y": 320}, "props": {"unitType": "commandCenter", "team": "0"}},
                {"uid": 2, "name": "spawn_p2", "kind": "spawn", "shape": {"type": "point", "x": 840, "y": 320}, "props": {"unitType": "commandCenter", "team": "1"}},
                {"uid": 3, "name": "portal_alpha", "kind": "region", "shape": {"type": "rect", "x": 220, "y": 240, "width": 40, "height": 160}},
                {"uid": 4, "name": "portal_beta", "kind": "region", "shape": {"type": "rect", "x": 700, "y": 240, "width": 40, "height": 160}},
                {"uid": 5, "name": "sign_portal_west", "kind": "text", "shape": {"type": "point", "x": 240, "y": 220}, "props": {"text": "[cyan]西翼传送带 <-> 地下掩体", "visibility": "always"}},
                {"uid": 6, "name": "sign_portal_east", "kind": "text", "shape": {"type": "point", "x": 720, "y": 220}, "props": {"text": "[gold]东翼掩体出口", "visibility": "always"}},
                {"uid": 7, "name": "cam_overview", "kind": "camera", "shape": {"type": "point", "x": 480, "y": 320}},
                {"uid": 8, "name": "reinforce_bay", "kind": "region", "shape": {"type": "rect", "x": 140, "y": 420, "width": 60, "height": 80}}
              ]
            }
        """.trimIndent()

        val bunkerObjects = """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 11, "name": "tunnel_west", "kind": "region", "shape": {"type": "rect", "x": 80, "y": 160, "width": 40, "height": 160}},
                {"uid": 12, "name": "tunnel_east", "kind": "region", "shape": {"type": "rect", "x": 600, "y": 160, "width": 40, "height": 160}},
                {"uid": 13, "name": "sign_bunker_hub", "kind": "text", "shape": {"type": "point", "x": 360, "y": 210}, "props": {"text": "[cyan]地下掩体通道 · 东口直通敌后", "visibility": "always"}},
                {"uid": 14, "name": "sign_bunker_west_arr", "kind": "waypoint", "shape": {"type": "point", "x": 115, "y": 136}}
              ]
            }
        """.trimIndent()

        val transferOpsRwh = """
            // Bidirectional contract header for scripts/transfer_ops.rwcmd
            export proc relay_west_to_bunker()
            export proc relay_bunker_to_west()
            export proc relay_bunker_to_east()
            export proc relay_east_to_bunker()
            export proc notify_arrival(zone_label: string)
            export signal transfer_milestone
        """.trimIndent()

        val transferOpsRwcmd = """
            export proc relay_west_to_bunker() {
                tp @surface:portal_alpha @bunker:tunnel_west
            }

            export proc relay_bunker_to_west() {
                tp @bunker:tunnel_west @surface:portal_alpha
            }

            export proc relay_bunker_to_east() {
                tp @bunker:tunnel_east @surface:portal_beta
            }

            export proc relay_east_to_bunker() {
                tp @surface:portal_beta @bunker:tunnel_east
            }

            export proc notify_arrival(zone_label: string) {
                msg * "[cyan]部队已跨界抵达 {zone_label}" channel=feed
                emit transfer_milestone
            }
        """.trimIndent()

        val mainRwcmd = """
            use "scripts/transfer_ops.rwcmd" as ops
            state transfers_total: int = 0
            state bunker_opened: bool = false

            on start {
                objective set obj_flank active "[gold]经西翼传送带进入地下掩体"
                text screen set hud_front top_center "[cyan]双界前线 · 跨图传送计数: {state.transfers_total}"
                msg * "[gold]双界前线：穿越西翼传送带经地下掩体奇袭敌后！" channel=banner duration=240
            }

            on enter @surface:portal_alpha (u) owner=p1 {
                call ops.relay_west_to_bunker()
            }

            on enter @bunker:tunnel_west (u) owner=p1 {
                call ops.relay_bunker_to_west()
            }

            on enter @bunker:tunnel_east (u) owner=p1 {
                call ops.relay_bunker_to_east()
            }

            on enter @surface:portal_beta (u) owner=p1 {
                call ops.relay_east_to_bunker()
            }

            on transfer_arrive @bunker:tunnel_west (u) {
                set state.transfers_total = state.transfers_total + 1
                set state.bunker_opened = true
                credits p1 +250
                text screen set hud_front top_center "[cyan]双界前线 · 跨图传送计数: {state.transfers_total}"
                text world set w_bunker_arr @bunker:sign_bunker_west_arr "[green]掩体已唤醒 · 前往东口" visibility=always
                call ops.notify_arrival("地下掩体西口")
            }

            on transfer_arrive @surface:portal_alpha (u) {
                set state.transfers_total = state.transfers_total + 1
                text screen set hud_front top_center "[cyan]双界前线 · 跨图传送计数: {state.transfers_total}"
                msg * "[cyan]部队已从地下掩体双向返回西翼地表" channel=feed
            }

            on transfer_arrive @surface:portal_beta (u) {
                set state.transfers_total = state.transfers_total + 1
                text screen set hud_front top_center "[cyan]双界前线 · 跨图传送计数: {state.transfers_total}"
                objective set obj_flank done "[green]侧翼跨界渗透就位"
                objective set obj_finish active "[gold]摧毁敌方东翼指挥中心"
                msg * "[gold]突击部队自东翼掩体出口奇袭敌后！" channel=banner duration=240
            }

            on transfer_arrive @bunker:tunnel_east (u) {
                set state.transfers_total = state.transfers_total + 1
                text screen set hud_front top_center "[cyan]双界前线 · 跨图传送计数: {state.transfers_total}"
            }

            on signal transfer_milestone {
                let pt = rand.point(@surface:reinforce_bay)
                spawn c_tank ${'$'}pt p1 tag=relay_support
            }

            on player_eliminated p2 {
                objective set obj_finish done "[green]敌方指挥中心已摧毁"
                outcome victory player:p1
            }

            on end {
                text screen set hud_front top_center "[gold]双界前线 · 战役结束 | 总传送: {state.transfers_total}"
            }
        """.trimIndent()

        val manifest = """
            {
              "formatVersion": 1,
              "id": "reforge:dual_front_transfer",
              "title": "双界前线 · Dual Front Transfer",
              "dependencies": ["reforge:core"],
              "defaultWorld": "surface",
              "entryScript": "scripts/main.rwcmd",
              "tilesets": [
                {"firstGid": 1, "name": "grass", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 2, "name": "dirt", "image": "reforge:base/dirt.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 3, "name": "shallow_water", "image": "reforge:base/shallow_water.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 4, "name": "bridge", "image": "reforge:base/bridge.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 5, "name": "mountain", "image": "reforge:base/mountain.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 6, "name": "sand", "image": "reforge:base/sand.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1}
              ],
              "worlds": [
                {"id": "surface", "width": $sw, "height": $sh, "tileSize": 20, "tilesFile": "worlds/surface/tiles.bin", "objectsFile": "worlds/surface/objects.json", "wakeOnEnter": false, "rulesOverride": {"title": "地表前线"}},
                {"id": "bunker", "width": $bw, "height": $bh, "tileSize": 20, "tilesFile": "worlds/bunker/tiles.bin", "objectsFile": "worlds/bunker/objects.json", "wakeOnEnter": true, "rulesOverride": {"title": "地下掩体"}}
              ]
            }
        """.trimIndent()

        val previewPng = renderConstructivistPreviewPng(sw, sh, sGround, listOf(6 to 16, 42 to 16), listOf(11..12 to 12..19, 35..36 to 12..19))
        val baseFiles = TreeMap<String, ByteArray>().apply {
            put("map.json", manifest.toByteArray(StandardCharsets.UTF_8))
            put("preview.png", previewPng)
            put("worlds/surface/tiles.bin", surfaceTiles)
            put("worlds/surface/objects.json", surfaceObjects.toByteArray(StandardCharsets.UTF_8))
            put("worlds/bunker/tiles.bin", bunkerTiles)
            put("worlds/bunker/objects.json", bunkerObjects.toByteArray(StandardCharsets.UTF_8))
            put("scripts/transfer_ops.rwh", transferOpsRwh.toByteArray(StandardCharsets.UTF_8))
            put("scripts/transfer_ops.rwcmd", transferOpsRwcmd.toByteArray(StandardCharsets.UTF_8))
            put("scripts/main.rwcmd", mainRwcmd.toByteArray(StandardCharsets.UTF_8))
        }
        return finalizeWithSingleSourceDefs(pack, baseFiles)
    }

    private fun generateCorridorBreakthroughZip(pack: LoadedContentPack): ByteArray {
        val w = 56
        val h = 40
        val ground = IntArray(w * h) { 1 }
        val sem = ShortArray(w * h) { 0 }
        for (r in 0 until h) {
            for (c in 0 until w) {
                val idx = r * w + c
                val isCanal = c in 26..28
                val isRoad = (c in 5..11 && r in 4..35) || (c in 42..48 && r in 4..35)
                val isBeaconPad = c in 21..24 && r in 16..20
                when {
                    isCanal -> {
                        ground[idx] = 3
                        sem[idx] = (TilesBinCodec.SEM_LAND_BLOCKED or TilesBinCodec.SEM_WATER_CELL or TilesBinCodec.SEM_NATIVE_LIQUID_CELL).toShort()
                    }
                    isBeaconPad -> ground[idx] = 6
                    isRoad -> ground[idx] = 2
                }
            }
        }
        for ((c, r) in listOf(5 to 30, 11 to 30, 44 to 10, 50 to 10)) {
            sem[r * w + c] = TilesBinCodec.SEM_RESOURCE_POOL.toShort()
        }
        val tiles = TilesBinCodec.encode(w, h, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, ground)), sem)

        val objectsJson = """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 1, "name": "spawn_p1", "kind": "spawn", "shape": {"type": "point", "x": 160, "y": 640}, "props": {"unitType": "commandCenter", "team": "0"}},
                {"uid": 2, "name": "spawn_p2", "kind": "spawn", "shape": {"type": "point", "x": 920, "y": 200}, "props": {"unitType": "commandCenter", "team": "1"}},
                {"uid": 3, "name": "stage_one_n_west", "kind": "region", "shape": {"type": "polygon", "points": [[40, 40], [280, 40], [540, 340], [540, 560], [280, 260], [280, 760], [40, 760]]}},
                {"uid": 4, "name": "stage_two_n_east", "kind": "region", "shape": {"type": "polygon", "points": [[540, 340], [760, 580], [760, 40], [1080, 40], [1080, 760], [760, 760], [540, 560]]}},
                {"uid": 5, "name": "beacon_hold", "kind": "region", "shape": {"type": "circle", "x": 450, "y": 360, "radius": 65}},
                {"uid": 6, "name": "gate_bridge", "kind": "region", "shape": {"type": "rect", "x": 520, "y": 360, "width": 60, "height": 140}},
                {"uid": 7, "name": "reinforce_pad", "kind": "region", "shape": {"type": "rect", "x": 100, "y": 140, "width": 120, "height": 120}},
                {"uid": 8, "name": "assault_target", "kind": "waypoint", "shape": {"type": "point", "x": 920, "y": 400}},
                {"uid": 9, "name": "outpost_sign", "kind": "text", "shape": {"type": "point", "x": 360, "y": 218}, "props": {"text": "[gold]中立警戒哨站 · 攻击即全组激怒", "visibility": "always"}},
                {"uid": 10, "name": "bridge_sign", "kind": "text", "shape": {"type": "point", "x": 505, "y": 470}, "props": {"text": "[red]断桥水道 · 占领信标架设浮桥", "visibility": "always"}},
                {"uid": 11, "name": "cam_bridge", "kind": "camera", "shape": {"type": "point", "x": 550, "y": 420}}
              ]
            }
        """.trimIndent()

        val waveDirRwh = """
            // Bidirectional contract header for scripts/wave_director.rwcmd
            export proc dispatch_reinforcement(wave_tag: string)
        """.trimIndent()

        val waveDirRwcmd = """
            export proc dispatch_reinforcement(wave_tag: string) {
                set state.waves_spawned = state.waves_spawned + 1
                let pt = rand.point(@main:reinforce_pad)
                spawn c_tank ${'$'}pt p1 tag=${'$'}wave_tag
                order @e[tag=wave_squad] attack-move @main:assault_target
                text screen set hud_score top_center "[cyan]破障长廊 · 阶段 {state.phase}/2 | 援军波次: {state.waves_spawned}"
            }
        """.trimIndent()

        val mainRwcmd = """
            use "scripts/wave_director.rwcmd" as wave
            state phase: int = 1
            state waves_spawned: int = 0
            state neutral_alerted: bool = false

            on start {
                spawn c_tank 180 540 p1 tag=vip_spearhead
                rule protect_remove add tag=vip_spearhead
                spawn c_tank 340 220 -3 neutral_group=gate_sentries tag=sentry
                spawn c_tank 380 260 -3 neutral_group=gate_sentries tag=sentry
                objective set obj_phase1 active "[gold]阶段一：占领信标开启东岸浮桥"
                text screen set hud_score top_center "[cyan]破障长廊 · 阶段 {state.phase}/2 | 援军波次: {state.waves_spawned}"
                text world set w_beacon @main:beacon_hold "[gold]占领信标 0.5s：架设东岸浮桥" visibility=always
                msg * "[gold]破障长廊：沿 N 字战区推进并占领信标解锁东岸要塞！" channel=banner duration=240
            }

            on unit_damaged (u) tag=sentry {
                if !state.neutral_alerted {
                    set state.neutral_alerted = true
                    text world set outpost_sign @main:outpost_sign "[red]中立哨站全组转敌！" visibility=always
                    msg * "[red]警告：被动中立哨站小队已成组激怒转敌！" channel=feed
                }
            }

            on area_hold @main:beacon_hold 30t (u) owner=p1 {
                if state.phase == 1 {
                    set state.phase = 2
                    zone unlock @main:stage_two_n_east
                    tile set @main:gate_bridge ground=bridge:0 semantics=land on_conflict=push
                    objective set obj_phase1 done "[green]阶段一：浮桥贯通、东岸解锁"
                    objective set obj_phase2 active "[gold]阶段二：突入东岸摧毁敌方基地"
                    text world clear w_beacon
                    text world set bridge_sign @main:bridge_sign "[green]浮桥已就绪 · 全军突击" visibility=always
                    msg * "[green]浮桥架设完成！东岸休眠守军已唤醒，我方援军出击！" channel=banner duration=240
                    call wave.dispatch_reinforcement("wave_squad")
                }
            }

            every 240t warmup=180t {
                if state.phase == 2 && state.waves_spawned < 3 {
                    call wave.dispatch_reinforcement("wave_squad")
                }
            }

            on player_eliminated p2 {
                objective set obj_phase2 done "[green]东岸要塞已攻克"
                outcome victory player:p1
            }

            on end {
                text screen set hud_score top_center "[gold]破障长廊 · 突破胜利 | 援军波次: {state.waves_spawned}"
            }
        """.trimIndent()

        val manifest = """
            {
              "formatVersion": 1,
              "id": "reforge:corridor_breakthrough",
              "title": "破障长廊 · Corridor Breakthrough",
              "dependencies": ["reforge:core"],
              "defaultWorld": "main",
              "entryScript": "scripts/main.rwcmd",
              "tilesets": [
                {"firstGid": 1, "name": "grass", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 2, "name": "dirt", "image": "reforge:base/dirt.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 3, "name": "shallow_water", "image": "reforge:base/shallow_water.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 4, "name": "bridge", "image": "reforge:base/bridge.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 5, "name": "mountain", "image": "reforge:base/mountain.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                {"firstGid": 6, "name": "sand", "image": "reforge:base/sand.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1}
              ],
              "worlds": [
                {
                  "id": "main",
                  "width": $w,
                  "height": $h,
                  "tileSize": 20,
                  "tilesFile": "worlds/main/tiles.bin",
                  "objectsFile": "worlds/main/objects.json",
                  "initialZones": ["stage_one_n_west"],
                  "wakeOnEnter": false,
                  "rulesOverride": {"title": "N字破障长廊"}
                }
              ]
            }
        """.trimIndent()

        val previewPng = renderConstructivistPreviewPng(w, h, ground, listOf(8 to 32, 46 to 10), listOf(21..24 to 16..20))
        val baseFiles = TreeMap<String, ByteArray>().apply {
            put("map.json", manifest.toByteArray(StandardCharsets.UTF_8))
            put("preview.png", previewPng)
            put("worlds/main/tiles.bin", tiles)
            put("worlds/main/objects.json", objectsJson.toByteArray(StandardCharsets.UTF_8))
            put("scripts/wave_director.rwh", waveDirRwh.toByteArray(StandardCharsets.UTF_8))
            put("scripts/wave_director.rwcmd", waveDirRwcmd.toByteArray(StandardCharsets.UTF_8))
            put("scripts/main.rwcmd", mainRwcmd.toByteArray(StandardCharsets.UTF_8))
        }
        return finalizeWithSingleSourceDefs(pack, baseFiles)
    }

    private fun finalizeWithSingleSourceDefs(pack: LoadedContentPack, files: TreeMap<String, ByteArray>): ByteArray {
        val tmp = Files.createTempFile("rwre-gen-official-", ".map")
        try {
            writeDeterministicZip(tmp, files)
            val loaded = ContentLoader.loadMapPackage(tmp)
            check(loaded is ContentResult.Success) { "Generated official map failed validation: $loaded" }
            val pkg = loaded.value
            val full = TreeMap(files)
            full["defs/std.rwh"] = RwhExporter.exportStdRwh().toByteArray(StandardCharsets.UTF_8)
            full["defs/mods/reforge_core.rwh"] = RwhExporter.exportModRwh(pack).toByteArray(StandardCharsets.UTF_8)
            full["defs/map_objects.rwh"] = RwhExporter.exportMapObjectsRwh(pkg).toByteArray(StandardCharsets.UTF_8)
            val out = ByteArrayOutputStream()
            writeDeterministicZipStream(out, full)
            return out.toByteArray()
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun writeDeterministicZip(path: Path, files: Map<String, ByteArray>) {
        val out = ByteArrayOutputStream()
        writeDeterministicZipStream(out, files)
        Files.write(path, out.toByteArray())
    }

    private fun writeDeterministicZipStream(out: ByteArrayOutputStream, files: Map<String, ByteArray>) {
        val fixedTime = FileTime.fromMillis(1_767_225_600_000L)
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in files.toSortedMap()) {
                val e = ZipEntry(name).apply {
                    lastModifiedTime = fixedTime
                    creationTime = fixedTime
                    lastAccessTime = fixedTime
                }
                zos.putNextEntry(e)
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    private fun readZipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                out[e.name] = zis.readBytes()
            }
        }
        return out
    }

    /** Generates a crisp 256x256 RGBA constructivist preview PNG using pure JDK zlib (zero AWT dependency). */
    private fun renderConstructivistPreviewPng(
        wTiles: Int,
        hTiles: Int,
        ground: IntArray,
        spawns: List<Pair<Int, Int>>,
        highlights: List<Pair<IntRange, IntRange>>,
    ): ByteArray {
        val imgW = 256
        val imgH = 256
        val raw = ByteArrayOutputStream(imgH * (1 + imgW * 4))
        for (py in 0 until imgH) {
            raw.write(0) // filter type 0
            val ty = (py * hTiles) / imgH
            for (px in 0 until imgW) {
                val tx = (px * wTiles) / imgW
                var rgb = when (ground[ty * wTiles + tx]) {
                    2 -> 0x4A5344 // tactical dirt road
                    3 -> 0x1A3D58 // deep/shallow water
                    4 -> 0xA89B7C // stone bridge
                    5 -> 0x262C33 // cliff ridge
                    6 -> 0x6E6A52 // portal/beacon pad
                    else -> 0x324634 // industrial grass
                }
                if (highlights.any { (xr, yr) -> tx in xr && ty in yr }) {
                    rgb = 0x2BB8D6 // cyan tactical zone highlight
                }
                for ((idx, sp) in spawns.withIndex()) {
                    val dx = kotlin.math.abs(tx - sp.first)
                    val dy = kotlin.math.abs(ty - sp.second)
                    if (dx + dy <= 2) {
                        rgb = if (idx == 0) 0x3AE06E else 0xE64848
                    }
                }
                if (px % 32 == 0 || py % 32 == 0) {
                    val r = (((rgb ushr 16) and 0xFF) * 85) / 100
                    val g = (((rgb ushr 8) and 0xFF) * 85) / 100
                    val b = ((rgb and 0xFF) * 85) / 100
                    rgb = (r shl 16) or (g shl 8) or b
                }
                raw.write((rgb ushr 16) and 0xFF)
                raw.write((rgb ushr 8) and 0xFF)
                raw.write(rgb and 0xFF)
                raw.write(0xFF)
            }
        }
        val idat = ByteArrayOutputStream().also { dst ->
            DeflaterOutputStream(dst).use { it.write(raw.toByteArray()) }
        }.toByteArray()
        val png = ByteArrayOutputStream()
        png.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
            val dos = DataOutputStream(png)
            dos.writeInt(data.size)
            dos.write(typeBytes)
            dos.write(data)
            val crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
            dos.writeInt(crc)
        }
        val ihdr = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).apply {
                writeInt(imgW); writeInt(imgH); writeByte(8); writeByte(6); writeByte(0); writeByte(0); writeByte(0)
            }
        }.toByteArray()
        chunk("IHDR", ihdr)
        chunk("IDAT", idat)
        chunk("IEND", ByteArray(0))
        return png.toByteArray()
    }
}
