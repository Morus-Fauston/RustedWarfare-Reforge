package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.ConstructionPlacement
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MaintenanceContract
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandRequest
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.SurrenderAction
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.observeMatchTimelineSeries
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayHotAnchor
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.util.Base64
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngP041011TransferZoneAndOpeningStepContinuityTest {
    @TempDir
    lateinit var tempDir: Path

    companion object {
        private val corePack by lazy {
            (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        }

        internal fun writeDeepMidZoneTransferMapArchive(targetFile: Path): Path {
            val sw = 48
            val sh = 32
            val surfaceTiles = TilesBinCodec.encode(
                sw,
                sh,
                listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, IntArray(sw * sh) { 1 })),
                ShortArray(sw * sh),
            )
            val bw = 32
            val bh = 20
            val bunkerTiles = TilesBinCodec.encode(
                bw,
                bh,
                listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, IntArray(bw * bh) { 2 })),
                ShortArray(bw * bh),
            )

            // west_zone covers x = 0..340. mid_zone covers x = 340..960.
            // mid_pad sits at x = 620..660, y = 260..340 -> even with max 240px radial search,
            // [380..900] remains 100% inside mid_zone and never touches west_zone!
            val surfaceObjects = """
                {
                  "formatVersion": 1,
                  "objects": [
                    {"uid": 1, "name": "west_zone", "kind": "region", "shape": {"type": "rect", "x": 0, "y": 0, "width": 340, "height": 640}},
                    {"uid": 2, "name": "mid_zone", "kind": "region", "shape": {"type": "rect", "x": 340, "y": 0, "width": 620, "height": 640}},
                    {"uid": 3, "name": "mid_pad", "kind": "region", "shape": {"type": "rect", "x": 620, "y": 260, "width": 40, "height": 80}}
                  ]
                }
            """.trimIndent()

            val bunkerObjects = """
                {
                  "formatVersion": 1,
                  "objects": [
                    {"uid": 11, "name": "exit_pad_a", "kind": "region", "shape": {"type": "rect", "x": 100, "y": 140, "width": 40, "height": 80}},
                    {"uid": 12, "name": "exit_pad_b", "kind": "region", "shape": {"type": "rect", "x": 240, "y": 140, "width": 40, "height": 80}}
                  ]
                }
            """.trimIndent()

            val mainRwcmd = """
                state arrived: int = 0

                on transfer_arrive @surface:mid_pad (u) {
                    set state.arrived = state.arrived + 1
                }
            """.trimIndent()

            val manifest = """
                {
                  "formatVersion": 1,
                  "id": "reforge:p041_011_dynamic_zone_transfer",
                  "title": "Dynamic Playable Zone Cross-World Transfer Map",
                  "dependencies": ["reforge:core"],
                  "defaultWorld": "surface",
                  "entryScript": "scripts/main.rwcmd",
                  "tilesets": [
                    {"firstGid": 1, "name": "grass", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1},
                    {"firstGid": 2, "name": "dirt", "image": "reforge:base/dirt.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1}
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
                      "wakeOnEnter": false
                    },
                    {
                      "id": "bunker",
                      "width": $bw,
                      "height": $bh,
                      "tileSize": 20,
                      "tilesFile": "worlds/bunker/tiles.bin",
                      "objectsFile": "worlds/bunker/objects.json",
                      "wakeOnEnter": false
                    }
                  ]
                }
            """.trimIndent()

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
                        crc = CRC32().also { it.update(data) }.value
                        lastModifiedTime = fixedTime
                    }
                    zos.putNextEntry(entry)
                    zos.write(data)
                    zos.closeEntry()
                }
            }
            return targetFile
        }

        internal fun buildDynamicTransferScenario(pkg: LoadedMapPackage): Scenario {
            val players = listOf(
                Player("p1", PlayerControl.AI, "alpha"),
                Player("p2", PlayerControl.AI, "beta"),
            )
            val ccAnchor = corePack.units.getValue("commandCenter").building?.anchor
            val spawns = listOf(
                UnitSpawn("p1-cc", "p1", "commandCenter", ConstructionPlacement.snap(Position(140.0, 180.0), ccAnchor), 0.0, worldId = "surface"),
                UnitSpawn("p2-cc", "p2", "commandCenter", ConstructionPlacement.snap(Position(140.0, 460.0), ccAnchor), 180.0, worldId = "surface"),
                UnitSpawn("probe-a", "p1", "c_tank", Position(120.0, 180.0), 0.0, worldId = "bunker"),
                UnitSpawn("probe-b", "p1", "c_tank", Position(260.0, 180.0), 0.0, worldId = "bunker"),
            )
            val objectIds = LinkedHashMap<String, Long>().apply {
                spawns.sortedBy { it.unitId }.forEachIndexed { idx, u -> put(u.unitId, (idx + 1).toLong()) }
            }
            return Scenario.fromMapPackage(
                scenarioId = "p041-011-dynamic-zone-transfer",
                mapPackage = pkg,
                unitDefinitions = corePack.units,
                players = players,
                units = spawns,
                coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                movementContract = MovementContract(pathPointRadius = 10.0, targetRadius = 10.0),
                combatContract = CombatContract(
                    worldSeed = 41011,
                    initialFrameCounter = -1,
                    unitObjectIds = objectIds,
                    nextObjectId = 100L,
                ),
                economyContract = EconomyContract(mapOf("p1" to 5_000L, "p2" to 5_000L)),
                maintenanceContract = MaintenanceContract(
                    MaintenanceContract.requiredBuildingTypeIds(corePack.units).associateWith {
                        corePack.units.getValue(it).construction?.price ?: corePack.units.getValue(it).build?.price ?: 500L
                    },
                ),
                automaticVision = KnowledgeRules(
                    retention = TerrainRetention.MEMORY,
                    pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                    shareAlliedVision = true,
                ),
                matchRulesContract = MatchRulesContract(MatchWinMode.ELIMINATION, 1.0f),
            )
        }

        private fun submitScheduledCommandsForStep(host: OfflineSandboxHost, step: Long) {
            val w = host.context.world
            val g = host.generation
            when (step) {
                // State 1 (pre-unlock): mid_zone is still locked -> transfer must be rejected.
                2L -> host.submit(SandboxCommandRequest(201L, w, g, "/tp @bunker:exit_pad_a @surface:mid_pad"))
                // Same-step ordering invariant: tp settles BEFORE zone unlock on step 5 -> tp rejected on 5, zone unlocks at end of 5.
                5L -> {
                    host.submit(SandboxCommandRequest(202L, w, g, "/tp @bunker:exit_pad_a @surface:mid_pad"))
                    host.submit(SandboxCommandRequest(203L, w, g, "/zone unlock @surface:mid_zone"))
                }
                // State 2 (next tick after unlock committed): transfer must succeed!
                6L -> host.submit(SandboxCommandRequest(204L, w, g, "/tp @bunker:exit_pad_a @surface:mid_pad"))
                // Commit zone re-lock on step 10.
                10L -> host.submit(SandboxCommandRequest(205L, w, g, "/zone lock @surface:mid_zone"))
                // State 3 (next tick after lock committed): second probe transfer must be rejected again!
                11L -> host.submit(SandboxCommandRequest(206L, w, g, "/tp @bunker:exit_pad_b @surface:mid_pad"))
                // Re-unlock on step 14 and transfer second probe on step 15 -> must succeed!
                14L -> host.submit(SandboxCommandRequest(207L, w, g, "/zone unlock @surface:mid_zone"))
                15L -> host.submit(SandboxCommandRequest(208L, w, g, "/tp @bunker:exit_pad_b @surface:mid_pad"))
            }
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val outDir = Paths.get(args[0])
            val mapPath = Paths.get(args[1])
            val saveStep = args[2].toLong()
            val pkg = (ContentLoader.loadMapPackage(mapPath) as ContentResult.Success).value
            val scene = buildDynamicTransferScenario(pkg)
            val saves = MatchSaveRepository(outDir)
            val header = SaveSlotHeader(
                "slot-1",
                SaveMatchMode.SKIRMISH,
                scene.scenarioId,
                "DynamicZoneTransfer",
                saveStep,
                (saveStep + 1) / 60.0,
                "2",
                1_800_000_000_000L,
                "v0.11.27",
                "d".repeat(64),
                listOf("base"),
            )
            OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
                for (s in 0L..saveStep) {
                    submitScheduledCommandsForStep(host, s)
                    host.advance(Step(s, 1.0, "sim-tick"), false)
                }
                saves.save(header) { writeWorld(host.context, host = host) }
            }
        }
    }

    private data class StepSnapshot(
        val step: Long,
        val completedTransfers: Long,
        val probeAWorld: String?,
        val probeAX: Double,
        val probeAY: Double,
        val probeBWorld: String?,
        val probeBX: Double,
        val probeBY: Double,
        val arrivedCount: Long,
        val surfaceUnitIds: List<String>,
        val bunkerUnitIds: List<String>,
    )

    private fun captureStepSnapshot(ctx: SimulationContext): StepSnapshot {
        val state = ctx.currentStepState
        val sw = checkNotNull(state.subWorlds)
        com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount.syncMounted(state)
        val surfaceUnits = sw.getValue("surface").state.units
        val bunkerUnits = sw.getValue("bunker").state.units
        val probeA = surfaceUnits["probe-a"] ?: bunkerUnits["probe-a"]!!
        val probeB = surfaceUnits["probe-b"] ?: bunkerUnits["probe-b"]!!
        val arrived = state.dynamicRules.currentScriptRuntimeStateOrNull()?.stateValues?.getOrNull(0)
            ?.let { (it as? com.rustedwarfare.reforge.core.sim.script.ScriptValue.IntVal)?.value } ?: 0L
        return StepSnapshot(
            step = ctx.stepIndex,
            completedTransfers = state.totalCompletedTransfers,
            probeAWorld = if ("probe-a" in surfaceUnits) "surface" else if ("probe-a" in bunkerUnits) "bunker" else null,
            probeAX = probeA.position.x,
            probeAY = probeA.position.y,
            probeBWorld = if ("probe-b" in surfaceUnits) "surface" else if ("probe-b" in bunkerUnits) "bunker" else null,
            probeBX = probeB.position.x,
            probeBY = probeB.position.y,
            arrivedCount = arrived,
            surfaceUnitIds = surfaceUnits.keys.sorted(),
            bunkerUnitIds = bunkerUnits.keys.sorted(),
        )
    }

    private fun spawnChildJvmSaveAtStep(saveDir: Path, mapFile: Path, saveStep: Long) {
        val home = File(System.getProperty("java.home"), "bin")
        val exe = home.resolve(if (File.separatorChar == '/') "java" else "java.exe")
        val cp = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<URLClassLoader>()
            .flatMap { it.urLs.asSequence() }
            .filter { it.protocol == "file" }
            .map { File(it.toURI()).path }
            .distinct()
            .joinToString(File.pathSeparator)
            .ifBlank { System.getProperty("java.class.path") }
        val logFile = saveDir.resolve("child-b26.log").toFile()
        val proc = ProcessBuilder(
            exe.absolutePath,
            "-Xmx512m",
            "-cp",
            cp,
            javaClass.name,
            saveDir.toString(),
            mapFile.toString(),
            saveStep.toString(),
        ).redirectErrorStream(true).redirectOutput(logFile).start()
        try {
            assertTrue(proc.waitFor(120, TimeUnit.SECONDS), "Child JVM save worker timed out")
            assertEquals(0, proc.exitValue(), logFile.readText().takeLast(2000))
        } finally {
            if (proc.isAlive) {
                proc.destroy()
                proc.waitFor()
            }
        }
    }

    @Test
    fun crossWorldTransferRespectsRuntimeDynamicPlayableZoneAcrossUnlockRelockCrossProcessSaveAndHotAnchor() {
        val mapFile = writeDeepMidZoneTransferMapArchive(tempDir.resolve("b26_dynamic_transfer.map"))
        val pkg = (ContentLoader.loadMapPackage(mapFile) as ContentResult.Success).value
        val scene = buildDynamicTransferScenario(pkg)
        val replayId = ReplayIdentity("v0.11.27", "d".repeat(64), "map:${pkg.id}")

        val straightSnapshots = LinkedHashMap<Long, StepSnapshot>()
        val tape = OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
            val recorder = ReplayRecorder(host, replayId, interval = 14_400, seed = 41011L)
            for (s in 0L..18L) {
                submitScheduledCommandsForStep(host, s)
                host.advance(Step(s, 1.0, "sim-tick"), false)
                recorder.committed()
                straightSnapshots[s] = captureStepSnapshot(host.context)
            }
            recorder.snapshot()
        }

        // Verify three-state transitions + same-tick handshake order:
        // 1) Pre-unlock (step 2) and same-tick tp-before-unlock (step 5): probe-a rejected and remains in bunker.
        assertEquals("bunker", straightSnapshots.getValue(2L).probeAWorld)
        assertEquals(0L, straightSnapshots.getValue(2L).completedTransfers)
        assertEquals("bunker", straightSnapshots.getValue(5L).probeAWorld)
        assertEquals(0L, straightSnapshots.getValue(5L).completedTransfers)

        // 2) Next tick after unlock committed (step 6): probe-a transfers into surface mid_pad!
        val afterFirstTransfer = straightSnapshots.getValue(6L)
        assertEquals("surface", afterFirstTransfer.probeAWorld, "Transfer into newly unlocked mid_zone must succeed on tick after unlock")
        assertEquals(1L, afterFirstTransfer.completedTransfers)
        assertEquals(1L, afterFirstTransfer.arrivedCount)
        assertTrue(afterFirstTransfer.probeAX in 600.0..680.0, "probe-a must land inside mid_pad in mid_zone, got ${afterFirstTransfer.probeAX}")

        // 3) Next tick after zone lock committed (step 11): probe-b transfer into re-locked mid_zone is rejected!
        val afterRelockAttempt = straightSnapshots.getValue(11L)
        assertEquals("bunker", afterRelockAttempt.probeBWorld, "Transfer into re-locked mid_zone must be rejected")
        assertEquals(1L, afterRelockAttempt.completedTransfers)

        // 4) Next tick after second unlock committed (step 15): probe-b transfers into surface mid_pad!
        val afterSecondTransfer = straightSnapshots.getValue(15L)
        assertEquals("surface", afterSecondTransfer.probeBWorld, "Transfer after re-unlock must succeed")
        assertEquals(2L, afterSecondTransfer.completedTransfers)
        assertEquals(2L, afterSecondTransfer.arrivedCount)

        // Cross-process RWRESAVE v3 checkpoint save at step 8 (mid-unlocked state) & restore through re-lock + re-unlock:
        val saveDir = Files.createDirectories(tempDir.resolve("b26-cross-jvm"))
        spawnChildJvmSaveAtStep(saveDir, mapFile, saveStep = 8L)
        val rules = SaveRequirements("v0.11.27", "d".repeat(64)) { it == scene.scenarioId }
        val loaded = MatchSaveRepository(saveDir).load("slot-1", rules) {
            readWorld(pkg, corePack.units)
        }
        assertEquals(SaveCompatibilityStatus.COMPATIBLE, loaded.status)
        val restored = assertNotNull(loaded.value)
        val restoredHost = assertNotNull(restored.host)
        restoredHost.use { rHost ->
            for (s in 9L..18L) {
                submitScheduledCommandsForStep(rHost, s)
                rHost.advance(Step(s, 1.0, "sim-tick"), false)
                assertEquals(straightSnapshots.getValue(s), captureStepSnapshot(rHost.context), "Cross-JVM restored mismatch at step $s")
            }
        }

        // Hot-anchor rewind parity across step 9 -> 18:
        ReplayDriver(tape, pkg, corePack.units, targetStep = -1L).use { driver ->
            var hotAnchor9: ReplayHotAnchor? = null
            while (!driver.ended) {
                driver.advance(false)
                val step = driver.currentStep
                assertEquals(straightSnapshots.getValue(step), captureStepSnapshot(driver.host.context), "Replay straight mismatch at step $step")
                if (step == 9L) {
                    hotAnchor9 = assertNotNull(driver.captureHotAnchor())
                }
            }
            driver.reopenAt(10L, listOf(assertNotNull(hotAnchor9))).use { rewound: ReplayDriver ->
                assertEquals(9L, rewound.restoredFromHotAnchorStep)
                assertEquals(straightSnapshots.getValue(10L), captureStepSnapshot(rewound.host.context))
                while (!rewound.ended) {
                    rewound.advance(false)
                    val step = rewound.currentStep
                    assertEquals(straightSnapshots.getValue(step), captureStepSnapshot(rewound.host.context), "Hot-anchor rewind mismatch at step $step")
                }
            }
        }
    }

    @Test
    fun arbitraryOpeningStepsZeroThrough600RoundTripSymmetricallyAndRejectTamperedTimelines() {
        val mapFile = writeDeepMidZoneTransferMapArchive(tempDir.resolve("b10_opening_steps.map"))
        val pkg = (ContentLoader.loadMapPackage(mapFile) as ContentResult.Success).value
        val baseScene = buildDynamicTransferScenario(pkg)
        val saves = MatchSaveRepository(Files.createDirectories(tempDir.resolve("b10-saves")))

        for (openingStep in listOf(0L, 1L, 299L, 300L, 301L, 600L)) {
            saves.delete("slot-2")
            val header = SaveSlotHeader(
                "slot-2",
                SaveMatchMode.SKIRMISH,
                baseScene.scenarioId,
                "OpeningStep$openingStep",
                openingStep,
                1.0 / 60.0,
                "2",
                1_800_000_000_000L,
                "v0.11.27",
                "e".repeat(64),
                listOf("base"),
            )
            val rules = SaveRequirements(header.engineVersion, header.contentDigestSha256) { it == header.mapId }

            val straightCtx = (SimulationContext.initialize(baseScene) as com.rustedwarfare.reforge.core.sim.InitResult.Accepted).context
            try {
                // First committed step is openingStep (including 301 and 600 > 300).
                straightCtx.advance(Step(openingStep, 1.0, "sim-tick"))
                saves.save(header) { writeWorld(straightCtx) }

                val loaded = saves.load("slot-2", rules) { readWorld(pkg, corePack.units) }
                assertEquals(
                    SaveCompatibilityStatus.COMPATIBLE,
                    loaded.status,
                    "Legitimate save with openingStep=$openingStep must load cleanly",
                )
                val restoredCtx = assertNotNull(loaded.value).context
                try {
                    val endStep = openingStep + 620L
                    for (s in (openingStep + 1L)..endStep) {
                        straightCtx.advance(Step(s, 1.0, "sim-tick"))
                        restoredCtx.advance(Step(s, 1.0, "sim-tick"))
                    }
                    val straightSeries = straightCtx.observeMatchTimelineSeries(straightCtx.world)
                    val restoredSeries = restoredCtx.observeMatchTimelineSeries(restoredCtx.world)
                    assertTrue(straightSeries.samples.isNotEmpty(), "Expected non-empty timeline samples")
                    assertEquals(openingStep, straightSeries.samples.first().stepIndex)
                    assertEquals(
                        straightSeries,
                        restoredSeries,
                        "Timeline series after restore must match straight run point-for-point for openingStep=$openingStep",
                    )
                } finally {
                    restoredCtx.close()
                }
            } finally {
                straightCtx.close()
            }
        }

        // Cross-domain & semantic bad-save rejection checks starting from openingStep = 301, saved at step 650:
        val guardCtx = (SimulationContext.initialize(baseScene) as com.rustedwarfare.reforge.core.sim.InitResult.Accepted).context
        try {
            guardCtx.advance(Step(301L, 1.0, "sim-tick"))
            for (s in 302L..650L) guardCtx.advance(Step(s, 1.0, "sim-tick"))
            val origTracker = assertNotNull(guardCtx.currentStepState.matchTimeline)
            assertEquals(listOf(301L, 600L), (0 until origTracker.sampleCount).map { origTracker.sampleSteps[it] })

            val badHeader = SaveSlotHeader(
                "slot-3",
                SaveMatchMode.SKIRMISH,
                baseScene.scenarioId,
                "TamperCheck",
                650L,
                350.0 / 60.0,
                "2",
                1_800_000_000_000L,
                "v0.11.27",
                "e".repeat(64),
                listOf("base"),
            )
            val badRules = SaveRequirements(badHeader.engineVersion, badHeader.contentDigestSha256) { it == badHeader.mapId }

            fun assertRejected(label: String, mutated: com.rustedwarfare.reforge.core.sim.economy.PostMatchTimelineTracker?) {
                saves.delete("slot-3")
                guardCtx.currentStepState.matchTimeline = mutated
                try {
                    saves.save(badHeader) { writeWorld(guardCtx) }
                } finally {
                    guardCtx.currentStepState.matchTimeline = origTracker
                }
                val scanned = saves.scan(badRules).single { it.slotId == "slot-3" }
                assertEquals(SaveCompatibilityStatus.COMPATIBLE, scanned.status, "Outer checksum must stay valid for $label")
                val res = saves.load("slot-3", badRules) { readWorld(pkg, corePack.units) }
                assertEquals(SaveCompatibilityStatus.CORRUPTED, res.status, "Tampered '$label' must be hard-rejected")
            }

            // 1) Cross-domain mismatch: first sample step forged to 250 (<= 300!) when ledger firstCommittedStep is 301
            assertRejected("forged-opening-sample-step-250-vs-ledger-301", origTracker.fork(null).also { it.sampleSteps[0] = 250L })
            // 2) Future sample step (> authoritative 650)
            assertRejected("future-sample-step-900", origTracker.fork(null).also { it.sampleSteps[1] = 900L })
            // 3) Non-monotonic reverse sample step (sampleSteps[1] <= sampleSteps[0])
            assertRejected("reverse-sample-step", origTracker.fork(null).also { it.sampleSteps[1] = 301L })
            // 4) Missing Domain 11
            assertRejected("missing-domain-11", null)
            // 5) Wrong participant seat
            assertRejected(
                "wrong-participant-seat",
                com.rustedwarfare.reforge.core.sim.economy.PostMatchTimelineTracker.restore(
                    scenario = baseScene,
                    participantIds = arrayOf("p1", "rogue_seat"),
                    cumulativeIncomeCredits = origTracker.cumulativeIncomeCredits.copyOf(),
                    cumulativeKillValueCredits = origTracker.cumulativeKillValueCredits.copyOf(),
                    eliminatedAtStep = origTracker.eliminatedAtStep.copyOf(),
                    sampleCount = origTracker.sampleCount,
                    sampleSteps = origTracker.sampleSteps.copyOf(),
                    sampleTimes = origTracker.sampleTimes.copyOf(),
                    incomeSeries = origTracker.incomeSeries.copyOf(),
                    armyValueSeries = origTracker.armyValueSeries.copyOf(),
                    killValueSeries = origTracker.killValueSeries.copyOf(),
                    unitCountSeries = origTracker.unitCountSeries.copyOf(),
                    finalSampleRecorded = false,
                ),
            )
            // 6) Ongoing match marked finalSampleRecorded=true
            assertRejected("ongoing-final-flag-conflict", origTracker.fork(null).also { it.finalSampleRecorded = true })
        } finally {
            guardCtx.close()
        }
    }

    @Test
    fun preFirstStepImmediateSurrenderFollowedByNonZeroOpeningStepRoundTripsAndRejectsTamperedSamples() {
        val mapFile = writeDeepMidZoneTransferMapArchive(tempDir.resolve("b10_pre_advance_surrender.map"))
        val pkg = (ContentLoader.loadMapPackage(mapFile) as ContentResult.Success).value
        val base = buildDynamicTransferScenario(pkg)
        val localPlayers = listOf(
            Player("p1", PlayerControl.LOCAL, "alpha"),
            Player("p2", PlayerControl.AI, "beta"),
        )
        val scene = base.copy(players = localPlayers)
        val saves = MatchSaveRepository(Files.createDirectories(tempDir.resolve("b10-pre-surrender-saves")))
        val header = SaveSlotHeader(
            "slot-1",
            SaveMatchMode.SKIRMISH,
            scene.scenarioId,
            "PreSurrender301",
            301L,
            1.0 / 60.0,
            "2",
            1_800_000_000_000L,
            "v0.11.27",
            "f".repeat(64),
            listOf("base"),
        )
        val rules = SaveRequirements(header.engineVersion, header.contentDigestSha256) { it == header.mapId }

        val ctx = (SimulationContext.initialize(scene) as com.rustedwarfare.reforge.core.sim.InitResult.Accepted).context
        try {
            val surrRes = ctx.submit(SurrenderAction("surr-before-step", "p1", ctx.world))
            assertTrue(surrRes is com.rustedwarfare.reforge.core.sim.ActionResult.Accepted)
            ctx.advance(Step(301L, 1.0, "sim-tick"))

            val origTracker = assertNotNull(ctx.currentStepState.matchTimeline)
            assertEquals(listOf(0L, 301L), (0 until origTracker.sampleCount).map { origTracker.sampleSteps[it] })

            saves.save(header) { writeWorld(ctx) }
            val loaded = saves.load("slot-1", rules) { readWorld(pkg, corePack.units) }
            assertEquals(SaveCompatibilityStatus.COMPATIBLE, loaded.status, "Pre-advance immediate surrender + Step(301) must load cleanly")
            val restoredCtx = assertNotNull(loaded.value).context
            try {
                assertEquals(
                    ctx.observeMatchTimelineSeries(ctx.world),
                    restoredCtx.observeMatchTimelineSeries(restoredCtx.world),
                )
            } finally {
                restoredCtx.close()
            }

            // Tampering either sampleSteps[0] or sampleSteps[1] must still be hard-rejected!
            for ((slotId, mutated) in listOf(
                "slot-2" to origTracker.fork(null).also { it.sampleSteps[0] = 1L },
                "slot-3" to origTracker.fork(null).also { it.sampleSteps[1] = 300L },
            )) {
                ctx.currentStepState.matchTimeline = mutated
                try {
                    saves.save(header.copy(slotId = slotId)) { writeWorld(ctx) }
                } finally {
                    ctx.currentStepState.matchTimeline = origTracker
                }
                assertEquals(SaveCompatibilityStatus.COMPATIBLE, saves.scan(rules).single { it.slotId == slotId }.status)
                assertEquals(SaveCompatibilityStatus.CORRUPTED, saves.load(slotId, rules) { readWorld(pkg, corePack.units) }.status)
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun transferIntoMountedSharedDormantWakeOnEnterDefaultWorldRollsBackCleanlyOnCandidateFailure() {
        val sw = 24
        val sh = 16
        val tiles = TilesBinCodec.encode(
            sw,
            sh,
            listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, IntArray(sw * sh) { 1 })),
            ShortArray(sw * sh),
        )
        val surfaceObjects = """
            {"formatVersion": 1, "objects": [
              {"uid": 1, "name": "landing_zone", "kind": "region", "shape": {"type": "rect", "x": 80, "y": 80, "width": 80, "height": 80}}
            ]}
        """.trimIndent()
        val bunkerObjects = """
            {"formatVersion": 1, "objects": [
              {"uid": 2, "name": "staging_zone", "kind": "region", "shape": {"type": "rect", "x": 80, "y": 80, "width": 80, "height": 80}}
            ]}
        """.trimIndent()
        val rwcmd = """
            every 1t warmup=2t {
                spawn c_tank @bunker:staging_zone p1
                tp @bunker:staging_zone @surface:landing_zone
            }
        """.trimIndent()
        val manifest = """
            {
              "formatVersion": 1,
              "id": "reforge:p041_011_shared_dormant_rollback",
              "title": "Shared Dormant Rollback Map",
              "dependencies": ["reforge:core"],
              "defaultWorld": "surface",
              "entryScript": "scripts/main.rwcmd",
              "tilesets": [
                {"firstGid": 1, "name": "grass", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "margin": 0, "spacing": 0, "columns": 1, "tileCount": 1}
              ],
              "worlds": [
                {"id": "surface", "width": $sw, "height": $sh, "tileSize": 20, "tilesFile": "worlds/surface/tiles.bin", "objectsFile": "worlds/surface/objects.json", "wakeOnEnter": true},
                {"id": "bunker", "width": $sw, "height": $sh, "tileSize": 20, "tilesFile": "worlds/bunker/tiles.bin", "objectsFile": "worlds/bunker/objects.json", "wakeOnEnter": true}
              ]
            }
        """.trimIndent()
        val mapFile = tempDir.resolve("shared_dormant_rollback.map")
        val minimalPng = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
        )
        val files = TreeMap<String, ByteArray>().apply {
            put("map.json", manifest.toByteArray(StandardCharsets.UTF_8))
            put("preview.png", minimalPng)
            put("worlds/surface/tiles.bin", tiles)
            put("worlds/surface/objects.json", surfaceObjects.toByteArray(StandardCharsets.UTF_8))
            put("worlds/bunker/tiles.bin", tiles)
            put("worlds/bunker/objects.json", bunkerObjects.toByteArray(StandardCharsets.UTF_8))
            put("scripts/main.rwcmd", rwcmd.toByteArray(StandardCharsets.UTF_8))
        }
        ZipOutputStream(Files.newOutputStream(mapFile)).use { zos ->
            val fixedTime = FileTime.fromMillis(1_700_000_000_000L)
            for ((name, data) in files) {
                val entry = ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    compressedSize = data.size.toLong()
                    crc = CRC32().also { it.update(data) }.value
                    lastModifiedTime = fixedTime
                }
                zos.putNextEntry(entry)
                zos.write(data)
                zos.closeEntry()
            }
        }
        val pkg = (ContentLoader.loadMapPackage(mapFile) as ContentResult.Success).value
        val players = listOf(Player("p1", PlayerControl.AI, "alpha"), Player("p2", PlayerControl.AI, "beta"))
        // Both surface and bunker start empty with wakeOnEnter = true so neither sub-world mounts during physics!
        val scene = Scenario.fromMapPackage(
            scenarioId = "p041-011-shared-dormant-rollback",
            mapPackage = pkg,
            unitDefinitions = corePack.units,
            players = players,
            units = emptyList(),
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(pathPointRadius = 10.0, targetRadius = 10.0),
            combatContract = CombatContract(
                worldSeed = 41011,
                initialFrameCounter = -1,
                unitObjectIds = emptyMap(),
                nextObjectId = 20L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 4_000L, "p2" to 4_000L)),
            maintenanceContract = MaintenanceContract(
                MaintenanceContract.requiredBuildingTypeIds(corePack.units).associateWith {
                    corePack.units.getValue(it).construction?.price ?: corePack.units.getValue(it).build?.price ?: 500L
                },
            ),
            automaticVision = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = true,
            ),
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
        )

        val ctx = (SimulationContext.initialize(scene) as com.rustedwarfare.reforge.core.sim.InitResult.Accepted).context
        try {
            // Advance steps 0 and 1: both sub-worlds remain empty dormant -> surfaceSlot.sharedDormant == true while mounted!
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            val preSlot = checkNotNull(ctx.currentStepState.subWorlds?.get("surface"))
            assertFalse(preSlot.awake)
            assertTrue(preSlot.sharedDormant, "surface slot must be in sharedDormant fast-path before step 2")
            assertTrue(preSlot.state.units.isEmpty())
            assertEquals("surface", ctx.currentStepState.activeSubWorldId)

            // Step 2 spawns in bunker (restoring activeSubWorldId = "surface" in finally) and transfers into mounted sharedDormant surface, then injects failure!
            var threw = false
            try {
                ctx.advanceWithInjectedFailureForTest(Step(2L, 1.0, "sim-tick"))
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw, "Expected injected candidate step failure")

            // Previous committed state at step 1 MUST have zero ghost units in both surface and bunker!
            assertEquals(1L, ctx.stepIndex)
            val rolledBackSurface = checkNotNull(ctx.currentStepState.subWorlds?.get("surface"))
            val rolledBackBunker = checkNotNull(ctx.currentStepState.subWorlds?.get("bunker"))
            assertFalse(rolledBackSurface.awake)
            assertTrue(rolledBackSurface.state.units.isEmpty(), "Rolled-back sharedDormant surface slot must have zero ghost units")
            assertTrue(ctx.currentStepState.units.isEmpty(), "Mounted outer units reference must also remain empty after rollback")
            assertTrue(rolledBackBunker.state.units.isEmpty(), "Rolled-back sharedDormant bunker slot must also remain empty after rollback")

            // Re-running step 2 cleanly must now succeed and land the newly spawned tank in surface!
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            val committedSurface = checkNotNull(ctx.currentStepState.subWorlds?.get("surface"))
            val committedBunker = checkNotNull(ctx.currentStepState.subWorlds?.get("bunker"))
            assertTrue(committedSurface.awake)
            assertEquals(1, committedSurface.state.units.size)
            assertTrue(committedBunker.state.units.isEmpty())
        } finally {
            ctx.close()
        }
    }
}
