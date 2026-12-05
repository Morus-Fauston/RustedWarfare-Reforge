package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import com.rustedwarfare.reforge.core.content.*
import java.security.MessageDigest
import kotlin.math.hypot

/**
 * Unified scenario & map catalog deep module (ADR-012 / ENG-P016-010).
 *
 * Single source of truth shared by:
 * - Client startup map/scenario selector (`SkirmishMapPanel` / `BootstrapScreen`)
 * - Headless benchmark, assertion & 2-second contact-sheet CLI (`SimulationTest --scene <id>`)
 * - Independent frozen-candidate holdout validation (explicit C-F loader; dev default is strictly A/B)
 */
enum class ScenarioCategory(val id: String, val label: String) {
    SKIRMISH_TMX("skirmish", "Skirmish (.tmx)"),
    BENCHMARK_P016("p016-benchmark", "P016 Benchmarks"),
    SANDBOX_PRESET("sandbox", "Sandbox Presets"),
    EXTERNAL_HOLDOUT("holdout", "Holdout (C-F)"),
}

/**
 * Deterministic fingerprint of active movement / flow-field / landing constants so every CLI
 * receipt and frozen-candidate handoff carries an immutable parameter identity hash.
 */
object MovementParameterFingerprint {
    fun canonicalParameters(): LinkedHashMap<String, String> = linkedMapOf(
        "schema" to "p016-movement-params-v1",
        "flow.chunkSize" to ChunkedFlowFieldAdapter.CHUNK_SIZE.toString(),
        "flow.minGroupSize" to ChunkedFlowFieldAdapter.MIN_GROUP_SIZE.toString(),
        "flow.maxCachedFields" to ChunkedFlowFieldAdapter.MAX_CACHED_FIELDS.toString(),
        "flow.baseStepCost" to ChunkedFlowFieldAdapter.BASE_STEP_COST.toString(),
        "flow.wideCorridorYieldSurcharge" to ChunkedFlowFieldAdapter.WIDE_CORRIDOR_YIELD_SURCHARGE.toString(),
        "flow.maxCongestionPenalty" to ChunkedFlowFieldAdapter.MAX_CONGESTION_PENALTY.toString(),
        "flow.hysteresisUpStep" to ChunkedFlowFieldAdapter.HYSTERESIS_UP_STEP.toString(),
        "flow.hysteresisDownStep" to ChunkedFlowFieldAdapter.HYSTERESIS_DOWN_STEP.toString(),
        "flow.hysteresisDeadband" to ChunkedFlowFieldAdapter.HYSTERESIS_DEADBAND.toString(),
        "flow.freeFlowSpeedFraction" to ChunkedFlowFieldAdapter.FREE_FLOW_SPEED_FRACTION.toString(),
        "flow.congestionRefreshInterval" to ChunkedFlowFieldAdapter.CONGESTION_REFRESH_INTERVAL.toString(),
        "flow.trunkReuseRadiusTiles" to ChunkedFlowFieldAdapter.TRUNK_REUSE_RADIUS_TILES.toString(),
        "flow.trunkReuseLocalHaloTiles" to ChunkedFlowFieldAdapter.TRUNK_REUSE_LOCAL_HALO_TILES.toString(),
    )

    fun sha256Hex(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val canonical = canonicalParameters().entries.joinToString("\n") { (k, v) -> "$k=$v" }
        return digest.digest(canonical.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

data class ScenarioCatalogEntry(
    val id: String,
    val displayName: String,
    val category: ScenarioCategory,
    val family: String,
    val group: String,
    val seed: Long,
    val description: String,
    val defaultSteps: Int,
    val playerCount: Int,
    val startingUnitCount: Int,
    val knownLimitation: String? = null,
    val gates: List<DiagnosticGateLine> = emptyList(),
    val buildMap: () -> MapDefinition,
    val buildScenario: (Map<String, UnitDefinition>) -> Scenario,
    val issueOrders: (SimulationContext) -> Unit = {},
    val onStep: (SimulationContext, Long) -> Unit = { _, _ -> },
    val assertOutcome: (DiagnosticSequenceProjection) -> List<String> = { emptyList() },
    val autoIssueOrdersInLiveSandbox: Boolean = false,
)

object ScenarioCatalog {
    const val DEFAULT_WORLD_SEED: Long = 12345L

    private val rockGateLines: List<DiagnosticGateLine> = listOf(
        DiagnosticGateLine("wall1-narrow-y12", axisX = true, entryThreshold = 24.0 * 20.0, exitThreshold = 26.0 * 20.0, minOrtho = 11.5 * 20.0, maxOrtho = 13.5 * 20.0),
        DiagnosticGateLine("wall1-wide-y23..28", axisX = true, entryThreshold = 24.0 * 20.0, exitThreshold = 26.0 * 20.0, minOrtho = 22.5 * 20.0, maxOrtho = 29.5 * 20.0),
        DiagnosticGateLine("wall2-narrow-y15", axisX = true, entryThreshold = 34.0 * 20.0, exitThreshold = 36.0 * 20.0, minOrtho = 14.5 * 20.0, maxOrtho = 16.5 * 20.0),
        DiagnosticGateLine("wall2-wide-y20..25", axisX = true, entryThreshold = 34.0 * 20.0, exitThreshold = 36.0 * 20.0, minOrtho = 19.5 * 20.0, maxOrtho = 26.5 * 20.0),
        DiagnosticGateLine("wall3-narrow-y11", axisX = true, entryThreshold = 44.0 * 20.0, exitThreshold = 46.0 * 20.0, minOrtho = 10.5 * 20.0, maxOrtho = 12.5 * 20.0),
        DiagnosticGateLine("wall3-wide-y25..30", axisX = true, entryThreshold = 44.0 * 20.0, exitThreshold = 46.0 * 20.0, minOrtho = 24.5 * 20.0, maxOrtho = 31.5 * 20.0),
    )

    private val entriesList: List<ScenarioCatalogEntry> = listOf(
        ScenarioCatalogEntry(
            id = "rocks-small-100",
            displayName = "Rocks Small 100 (Dual-Gate Split)",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "flowfield-split",
            group = "A",
            seed = DEFAULT_WORLD_SEED,
            description = "100 homogeneous small tanks crossing 3 staggered walls (1-tile narrow + 6-tile wide gates) with dynamic queue splitting.",
            defaultSteps = 2900,
            playerCount = 2,
            startingUnitCount = 100,
            gates = rockGateLines,
            buildMap = ::buildRocksMap,
            buildScenario = { defs -> buildRocksScenario("rocks-small-100", defs, mixed = false) },
            issueOrders = { ctx ->
                val ids = (0 until 100).map { String.format("tank-%02d", it) }
                val click = Position(1260.0, 400.0)
                val group = checkNotNull(ctx.requestGroupMove("p1", ids, click))
                for (id in ids) {
                    check(ctx.submitGroupMove(MoveAction("rocks100-$id", "p1", id, click, ctx.world), group) is ActionResult.Accepted)
                }
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 100) errs += "Expected 100/100 arrived, got ${last.arrivedCount}/100"
                val w3n = seq.gateSummaries.firstOrNull { it.gateId == "wall3-narrow-y11" }?.sternExitedCount ?: 0
                val w3w = seq.gateSummaries.firstOrNull { it.gateId == "wall3-wide-y25..30" }?.sternExitedCount ?: 0
                if (w3n <= 0) errs += "Expected true multi-gate split through wall3-narrow-y11 (>0), got $w3n"
                if (w3n + w3w != 100) errs += "Expected wall3 total stern exits == 100, got $w3n + $w3w"
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "rocks-mixed-100",
            displayName = "Rocks Mixed 100 (75 Small + 25 Heavy)",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "flowfield-split",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "75 small tanks + 25 slow heavy units crossing 3 staggered walls; small units yield wide gates and split through narrow pinholes.",
            defaultSteps = 4200,
            playerCount = 2,
            startingUnitCount = 100,
            gates = rockGateLines,
            buildMap = ::buildRocksMap,
            buildScenario = { defs -> buildRocksScenario("rocks-mixed-100", defs, mixed = true) },
            issueOrders = { ctx ->
                val ids = (0 until 100).map { String.format("tank-%02d", it) }
                val click = Position(1260.0, 400.0)
                val group = checkNotNull(ctx.requestGroupMove("p1", ids, click))
                for (id in ids) {
                    check(ctx.submitGroupMove(MoveAction("rocksmix-$id", "p1", id, click, ctx.world), group) is ActionResult.Accepted)
                }
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 100) errs += "Expected 100/100 arrived, got ${last.arrivedCount}/100"
                val w3n = seq.gateSummaries.firstOrNull { it.gateId == "wall3-narrow-y11" }?.sternExitedCount ?: 0
                val w3w = seq.gateSummaries.firstOrNull { it.gateId == "wall3-wide-y25..30" }?.sternExitedCount ?: 0
                if (w3n <= 0) errs += "Expected small units to split through wall3-narrow-y11 (>0), got $w3n"
                if (w3n + w3w != 100) errs += "Expected wall3 total stern exits == 100, got $w3n + $w3w"
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "opposed-open-25v25",
            displayName = "Opposed Open 25v25 (Right-Hand Lanes)",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "avoidance-opposed",
            group = "A",
            seed = DEFAULT_WORLD_SEED,
            description = "25 Eastbound vs 25 Westbound tanks colliding head-on in open ground, forming clean right-hand passing lanes.",
            defaultSteps = 2400,
            playerCount = 2,
            startingUnitCount = 50,
            gates = listOf(
                DiagnosticGateLine("midline-eastbound", axisX = true, entryThreshold = 460.0, exitThreshold = 500.0, minOrtho = 0.0, maxOrtho = 600.0, positiveDirection = true),
                DiagnosticGateLine("midline-westbound", axisX = true, entryThreshold = 540.0, exitThreshold = 500.0, minOrtho = 0.0, maxOrtho = 600.0, positiveDirection = false),
            ),
            buildMap = ::buildOpposedOpenMap,
            buildScenario = { defs -> buildOpposedOpenScenario("opposed-open-25v25", defs) },
            issueOrders = { ctx ->
                val eastIds = (0 until 25).map { String.format("east-%02d", it) }
                val westIds = (0 until 25).map { String.format("west-%02d", it) }
                val gEast = checkNotNull(ctx.requestGroupMove("p1", eastIds, Position(780.0, 300.0)))
                for (id in eastIds) check(ctx.submitGroupMove(MoveAction("east-$id", "p1", id, Position(780.0, 300.0), ctx.world), gEast) is ActionResult.Accepted)
                val gWest = checkNotNull(ctx.requestGroupMove("p2", westIds, Position(220.0, 300.0)))
                for (id in westIds) check(ctx.submitGroupMove(MoveAction("west-$id", "p2", id, Position(220.0, 300.0), ctx.world), gWest) is ActionResult.Accepted)
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 50) errs += "Expected 50/50 arrived, got ${last.arrivedCount}/50"
                val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
                if (maxStalled > 0) errs += "Expected 0 stalled units, got maxStalled=$maxStalled"
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "opposed-corridor-8v8",
            displayName = "Opposed Corridor 8v8 (3-Tile Dual Lane)",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "bottleneck-handoff",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "8 Eastbound vs 8 Westbound tanks passing simultaneously through a 3-tile wide corridor without head-on lockups.",
            defaultSteps = 1800,
            playerCount = 2,
            startingUnitCount = 16,
            gates = listOf(
                DiagnosticGateLine("corridor-exit-east", axisX = true, entryThreshold = 580.0, exitThreshold = 620.0, minOrtho = 175.0, maxOrtho = 245.0, positiveDirection = true),
                DiagnosticGateLine("corridor-exit-west", axisX = true, entryThreshold = 320.0, exitThreshold = 280.0, minOrtho = 175.0, maxOrtho = 245.0, positiveDirection = false),
            ),
            buildMap = ::buildOpposedCorridorMap,
            buildScenario = { defs -> buildOpposedCorridorScenario("opposed-corridor-8v8", defs) },
            issueOrders = { ctx ->
                val eastIds = (0 until 8).map { String.format("ceast-%02d", it) }
                val westIds = (0 until 8).map { String.format("cwest-%02d", it) }
                val gEast = checkNotNull(ctx.requestGroupMove("p1", eastIds, Position(760.0, 200.0)))
                for (id in eastIds) check(ctx.submitGroupMove(MoveAction("ceast-$id", "p1", id, Position(760.0, 200.0), ctx.world), gEast) is ActionResult.Accepted)
                val gWest = checkNotNull(ctx.requestGroupMove("p2", westIds, Position(140.0, 200.0)))
                for (id in westIds) check(ctx.submitGroupMove(MoveAction("cwest-$id", "p2", id, Position(140.0, 200.0), ctx.world), gWest) is ActionResult.Accepted)
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 16) errs += "Expected 16/16 arrived, got ${last.arrivedCount}/16"
                val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
                if (maxStalled > 0) errs += "Expected 0 stalled units, got maxStalled=$maxStalled"
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "narrow-bridge-yield",
            displayName = "Narrow Bridge Yield (1-Tile Single File)",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "bottleneck-handoff",
            group = "A",
            seed = DEFAULT_WORLD_SEED,
            description = "2 opposing tanks meeting at a true 1-tile bridge; outside-mouth yield waits until stern clears before handoff.",
            defaultSteps = 900,
            playerCount = 2,
            startingUnitCount = 2,
            gates = listOf(
                DiagnosticGateLine("bridge-east-exit", axisX = true, entryThreshold = 380.0, exitThreshold = 420.0, minOrtho = 195.0, maxOrtho = 225.0, positiveDirection = true),
                DiagnosticGateLine("bridge-west-exit", axisX = true, entryThreshold = 340.0, exitThreshold = 300.0, minOrtho = 195.0, maxOrtho = 225.0, positiveDirection = false),
            ),
            buildMap = ::buildNarrowBridgeMap,
            buildScenario = { defs -> buildNarrowBridgeYieldScenario("narrow-bridge-yield", defs) },
            issueOrders = { ctx ->
                check(ctx.submit(MoveAction("nb-east", "p1", "east-0", Position(580.0, 210.0), ctx.world)) is ActionResult.Accepted)
                check(ctx.submit(MoveAction("nb-west", "p2", "west-0", Position(140.0, 210.0), ctx.world)) is ActionResult.Accepted)
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 2) errs += "Expected 2/2 arrived, got ${last.arrivedCount}/2"
                val maxContacts = seq.frames.maxOfOrNull { it.hardContactCount } ?: 0
                if (maxContacts > 0) errs += "Expected 0 hard contacts on single-file bridge, got $maxContacts"
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "mixed-overtake-wide",
            displayName = "Mixed Overtake Wide (8 Scouts + 3 Heavies)",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "avoidance-overtake",
            group = "A",
            seed = DEFAULT_WORLD_SEED,
            description = "8 fast scouts overtaking 3 slow heavy tanks inside a 10-tile wide corridor via real-time 2D ORCA passing.",
            defaultSteps = 1300,
            playerCount = 2,
            startingUnitCount = 11,
            gates = listOf(
                DiagnosticGateLine("overtake-line-x540", axisX = true, entryThreshold = 500.0, exitThreshold = 540.0, minOrtho = 110.0, maxOrtho = 330.0, positiveDirection = true),
            ),
            buildMap = ::buildMixedOvertakeMap,
            buildScenario = { defs -> buildMixedOvertakeScenario("mixed-overtake-wide", defs) },
            issueOrders = { ctx ->
                val ids = listOf("heavy-0", "heavy-1", "heavy-2") + (0 until 8).map { "scout-$it" }
                val click = Position(780.0, 220.0)
                val group = checkNotNull(ctx.requestGroupMove("p1", ids, click))
                for (id in ids) check(ctx.submitGroupMove(MoveAction("ov-$id", "p1", id, click, ctx.world), group) is ActionResult.Accepted)
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 11) errs += "Expected 11/11 arrived, got ${last.arrivedCount}/11"
                val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
                if (maxStalled > 0) errs += "Expected 0 stalled units, got maxStalled=$maxStalled"
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "mixed-overtake-single-pull",
            displayName = "Mixed Overtake + Mid-Route Single Pull",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "avoidance-overtake",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "8 fast scouts overtaking 3 slow heavies; at step 90 scout-0 is pulled mid-route to a flank waypoint without stalling the column.",
            defaultSteps = 1300,
            playerCount = 2,
            startingUnitCount = 11,
            gates = listOf(
                DiagnosticGateLine("overtake-line-x540", axisX = true, entryThreshold = 500.0, exitThreshold = 540.0, minOrtho = 110.0, maxOrtho = 330.0, positiveDirection = true),
            ),
            buildMap = ::buildMixedOvertakeMap,
            buildScenario = { defs -> buildMixedOvertakeScenario("mixed-overtake-single-pull", defs) },
            issueOrders = { ctx ->
                val ids = listOf("heavy-0", "heavy-1", "heavy-2") + (0 until 8).map { "scout-$it" }
                val click = Position(780.0, 220.0)
                val group = checkNotNull(ctx.requestGroupMove("p1", ids, click))
                for (id in ids) check(ctx.submitGroupMove(MoveAction("ovp-$id", "p1", id, click, ctx.world), group) is ActionResult.Accepted)
            },
            onStep = { ctx, step ->
                if (step == 90L) {
                    check(ctx.submit(MoveAction("pull-scout-0", "p1", "scout-0", Position(620.0, 145.0), ctx.world)) is ActionResult.Accepted)
                }
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 11) errs += "Expected 11/11 arrived after mid-route single pull, got ${last.arrivedCount}/11"
                val scout0 = last.units.firstOrNull { it.unitId == "scout-0" }
                if (scout0 == null || hypot(scout0.center.x - 620.0, scout0.center.y - 145.0) > 24.0) {
                    errs += "Expected scout-0 to settle at pulled flank target (620, 145), got ${scout0?.center}"
                }
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "air-flock-rally",
            displayName = "Air Flock Rally (16 Choppers Soft Separation)",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "air-separation",
            group = "A",
            seed = DEFAULT_WORLD_SEED,
            description = "16 airborne helicopters converging on a single shared rally point with smooth air-layer soft separation.",
            defaultSteps = 600,
            playerCount = 2,
            startingUnitCount = 16,
            gates = emptyList(),
            buildMap = ::buildAirFlockMap,
            buildScenario = { defs -> buildAirFlockScenario("air-flock-rally", defs) },
            issueOrders = { ctx ->
                val click = Position(540.0, 240.0)
                for (i in 0 until 16) check(ctx.submit(MoveAction("air-$i", "p1", "chopper-$i", click, ctx.world)) is ActionResult.Accepted)
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 16) errs += "Expected 16/16 choppers arrived, got ${last.arrivedCount}/16"
                if (last.hardContactCount != 0) errs += "Expected 0 hard contacts in air layer, got ${last.hardContactCount}"
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "open-50-217-166",
            displayName = "Open Ground 50 Tanks (217, 166)",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "terminal-landing",
            group = "A",
            seed = DEFAULT_WORLD_SEED,
            description = "50 tanks converging tightly onto (217, 166) in open ground with continuous centripetal + tangential landing.",
            defaultSteps = 1400,
            playerCount = 2,
            startingUnitCount = 50,
            gates = emptyList(),
            buildMap = ::buildOpen50Map,
            buildScenario = { defs -> buildOpen50Scenario("open-50-217-166", defs) },
            issueOrders = { ctx ->
                val ids = (0 until 50).map { String.format("u-%02d", it) }
                val click = Position(217.0, 166.0)
                val group = checkNotNull(ctx.requestGroupMove("p1", ids, click))
                for (id in ids) check(ctx.submitGroupMove(MoveAction("open50-$id", "p1", id, click, ctx.world), group) is ActionResult.Accepted)
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 50) errs += "Expected 50/50 arrived, got ${last.arrivedCount}/50"
                val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
                if (maxStalled > 0) errs += "Expected 0 stalled units in open-50, got maxStalled=$maxStalled"
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "culdesac-overflow-100",
            displayName = "Cul-de-sac Overflow 100",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "terminal-landing",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "100 tanks ordered deep into an undersized single-mouth cul-de-sac pocket; interior fills deepest-first and overflow fans and settles cleanly outside the mouth.",
            defaultSteps = 2200,
            playerCount = 2,
            startingUnitCount = 100,
            knownLimitation = null,
            gates = listOf(
                DiagnosticGateLine("pocket-mouth-x560", axisX = true, entryThreshold = 520.0, exitThreshold = 560.0, minOrtho = 215.0, maxOrtho = 305.0, positiveDirection = true),
            ),
            buildMap = ::buildCulDeSacMap,
            buildScenario = { defs -> buildCulDeSacScenario("culdesac-overflow-100", defs) },
            issueOrders = { ctx ->
                val ids = (0 until 100).map { String.format("cds-%02d", it) }
                val click = Position(710.0, 260.0)
                val group = checkNotNull(ctx.requestGroupMove("p1", ids, click))
                for (id in ids) check(ctx.submitGroupMove(MoveAction("cds100-$id", "p1", id, click, ctx.world), group) is ActionResult.Accepted)
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 100) errs += "Expected 100/100 arrived in culdesac-overflow-100, got ${last.arrivedCount}/100"
                if (last.activeMoveCount != 0) errs += "Expected 0 active movers at end of culdesac-overflow-100, got ${last.activeMoveCount}"
                if (last.stalledCount != 0) errs += "Expected 0 stalled units at end of culdesac-overflow-100, got ${last.stalledCount}"
                val mouthExited = seq.gateSummaries.firstOrNull { it.gateId == "pocket-mouth-x560" }?.sternExitedCount ?: 0
                if (mouthExited < 50) {
                    errs += "Expected >= 50 units settled inside cul-de-sac pocket, got $mouthExited"
                }
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "cohort-island-naval-escort",
            displayName = "Cohort Island Naval Escort (Alt North Channel)",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "cohort-escort",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "1 slow battleship + 6 fast gunboats on an island map (2-tile south strait vs 8-tile north channel) executing explicit Alt cohort escort through the shared wide north channel.",
            defaultSteps = 2800,
            playerCount = 2,
            startingUnitCount = 7,
            gates = listOf(
                DiagnosticGateLine("north-wide-channel", axisX = true, entryThreshold = 520.0, exitThreshold = 580.0, minOrtho = 20.0, maxOrtho = 220.0, positiveDirection = true),
                DiagnosticGateLine("south-narrow-strait", axisX = true, entryThreshold = 520.0, exitThreshold = 580.0, minOrtho = 560.0, maxOrtho = 620.0, positiveDirection = true),
            ),
            buildMap = ::buildCohortIslandNavalMap,
            buildScenario = { defs -> buildCohortIslandNavalScenario("cohort-island-naval-escort", defs) },
            issueOrders = { ctx ->
                val ids = listOf("bs-0") + (0 until 6).map { "gb-$it" }
                val click = Position(960.0, 480.0)
                val group = checkNotNull(ctx.requestGroupMove("p1", ids, click, cohortEscort = true))
                for (id in ids) {
                    check(ctx.submitGroupMove(MoveAction("escort-nav-$id", "p1", id, click, ctx.world, cohortEscort = true), group) is ActionResult.Accepted)
                }
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 7) errs += "Expected 7/7 ships arrived in cohort-island-naval-escort, got ${last.arrivedCount}/7"
                val northExits = seq.gateSummaries.firstOrNull { it.gateId == "north-wide-channel" }?.sternExitedCount ?: 0
                val southExits = seq.gateSummaries.firstOrNull { it.gateId == "south-narrow-strait" }?.sternExitedCount ?: 0
                if (northExits != 7) errs += "Expected all 7 ships to transit north-wide-channel together under Alt escort, got $northExits"
                if (southExits != 0) errs += "Expected 0 ships shortcutting south-narrow-strait under Alt escort, got $southExits"
                val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
                if (maxStalled > 0) errs += "Expected 0 false-positive 2s stalled highlights during escort, got maxStalled=$maxStalled"
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = "cohort-vanguard-escort-march",
            displayName = "Cohort Vanguard Escort March (Heavy Overtake)",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "cohort-escort",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "5 fast fragile light units start ahead of 5 slow heavy vanguards under explicit Alt escort; heavy units overtake to the front while light units pace behind without false stalls.",
            defaultSteps = 2200,
            playerCount = 2,
            startingUnitCount = 10,
            gates = listOf(
                DiagnosticGateLine("march-midline-x640", axisX = true, entryThreshold = 620.0, exitThreshold = 660.0, minOrtho = 40.0, maxOrtho = 440.0, positiveDirection = true),
            ),
            buildMap = ::buildCohortVanguardMap,
            buildScenario = { defs -> buildCohortVanguardScenario("cohort-vanguard-escort-march", defs) },
            issueOrders = { ctx ->
                val ids = (0 until 5).map { "light-$it" } + (0 until 5).map { "heavy-$it" }
                val click = Position(1120.0, 240.0)
                val group = checkNotNull(ctx.requestGroupMove("p1", ids, click, cohortEscort = true))
                for (id in ids) {
                    check(ctx.submitGroupMove(MoveAction("escort-van-$id", "p1", id, click, ctx.world, cohortEscort = true), group) is ActionResult.Accepted)
                }
            },
            assertOutcome = { seq ->
                val errs = mutableListOf<String>()
                val last = seq.frames.last()
                if (last.arrivedCount != 10) errs += "Expected 10/10 units arrived in cohort-vanguard-escort-march, got ${last.arrivedCount}/10"
                val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
                if (maxStalled > 0) errs += "Expected 0 false-positive 2s stalled highlights during vanguard escort, got maxStalled=$maxStalled"
                val midFrame = seq.frames.firstOrNull { frame ->
                    val heavies = frame.units.filter { it.unitId.startsWith("heavy-") }
                    heavies.isNotEmpty() && heavies.map { it.center.x }.average() >= 660.0
                }
                if (midFrame == null) {
                    errs += "Heavy vanguard never reached midline x=660"
                } else {
                    val avgHeavyX = midFrame.units.filter { it.unitId.startsWith("heavy-") }.map { it.center.x }.average()
                    val avgLightX = midFrame.units.filter { it.unitId.startsWith("light-") }.map { it.center.x }.average()
                    if (avgHeavyX <= avgLightX + 20.0) {
                        errs += "Expected heavy vanguard ahead of light escorts at midline (heavyX=$avgHeavyX, lightX=$avgLightX)"
                    }
                }
                errs
            },
        ),
        ScenarioCatalogEntry(
            id = UnitExhibitionGallery.SCENE_ID,
            displayName = "展览长廊 · Unit Exhibition Gallery (All Units A/B/C)",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "exhibition-gallery",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "数据驱动全量单位三联检视场（A列静态多态陈列 / B列往复巡航步态与圆弧转向 / C列不死靶实弹射击与脱战回正，零硬编码自动适配全量单位包）。",
            defaultSteps = 360,
            playerCount = 2,
            startingUnitCount = -1,
            buildMap = UnitExhibitionGallery::buildDefaultMap,
            buildScenario = UnitExhibitionGallery::buildScenario,
        ),
        ScenarioCatalogEntry(
            id = SlenderBayCanyonStress.SCENE_ID,
            displayName = "复杂海湾与峡谷压测图 · Slender Bay & Canyon Stress",
            category = ScenarioCategory.BENCHMARK_P016,
            family = "capsule-funnel-stress",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "集成窄湾海厂6船连续下水并排落位、连续S水道与180° U型急弯、窄峡双船对头交会、一/二/丁字紧贴解套、潜艇船底上浮排挤及陆地修长车死胡同K-Turn调头。",
            defaultSteps = SlenderBayCanyonStress.DEFAULT_STEPS,
            playerCount = 2,
            startingUnitCount = -1,
            buildMap = SlenderBayCanyonStress::buildMap,
            buildScenario = SlenderBayCanyonStress::buildScenario,
            issueOrders = SlenderBayCanyonStress::issueOrders,
            assertOutcome = SlenderBayCanyonStress::assertOutcome,
        ),
        ScenarioCatalogEntry(
            id = PathfindingCorridor.SCENE_ID,
            displayName = "寻路回廊 · Pathfinding Corridor (7-Station Interactive & Tour)",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "pathfinding-corridor",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "同图7工位综合导航试验场（①三门拥堵分流 ②单车道窄桥错车 ③快慢超车与向心收拢 ④百车死胡同饱和外溢 ⑤重甲Alt编队护航 ⑥陆/机甲/海厂连续扇形出厂与并线 ⑦复杂海湾长船U弯切弯/K-Turn/旋转扫艇/潜艇上浮排挤；正常进图全员列队待命，巡检自动激活全工位）。",
            defaultSteps = PathfindingCorridor.DEFAULT_STEPS,
            playerCount = 2,
            startingUnitCount = -1,
            gates = PathfindingCorridor.GATES,
            buildMap = PathfindingCorridor::buildMap,
            buildScenario = PathfindingCorridor::buildScenario,
            issueOrders = PathfindingCorridor::issueOrders,
            assertOutcome = PathfindingCorridor::assertOutcome,
        ),
    )

    private val massBenchmarkList: List<ScenarioCatalogEntry> = listOf(
        ScenarioCatalogEntry(
            id = MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A,
            displayName = "大规模绕岛压测 · Bench-A 500 单位单编队绕岛航行",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "mass-nav-p026",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "200×160 Beach Landing 拓扑等价自有镜像图：500 单位整编舰队（480 常规圆形快艇 + 20 大型胶囊战列舰）连续顺时针绕中岛多航点环行，用于观测大编队流场共享、贴岸长弦 LOS 与绕岛帧率。",
            defaultSteps = MassNavBeachLandingBenchmark.DEFAULT_STEPS_BENCH_A,
            playerCount = 2,
            startingUnitCount = 500,
            buildMap = MassNavBeachLandingBenchmark::mirrorMap,
            buildScenario = MassNavBeachLandingBenchmark::buildBenchAScenario,
            issueOrders = { ctx -> MassNavBeachLandingBenchmark.issueBenchAOrders(ctx) },
            onStep = { ctx, step -> MassNavBeachLandingBenchmark.onBenchAStep(ctx, step) },
            autoIssueOrdersInLiveSandbox = true,
        ),
        ScenarioCatalogEntry(
            id = MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B,
            displayName = "大规模对穿压测 · Bench-B 500 单位双向来回穿插",
            category = ScenarioCategory.SANDBOX_PRESET,
            family = "mass-nav-p026",
            group = "B",
            seed = DEFAULT_WORLD_SEED,
            description = "200×160 Beach Landing 拓扑等价自有镜像图：东西双海湾各 250 单位（共 500 单位，同盟零减员）执行多轮双向往返绕中岛对向穿插，专压 NarrowPassage 对向扫盒、ORCA 避让与 UnitContact 推挤链。",
            defaultSteps = MassNavBeachLandingBenchmark.DEFAULT_STEPS_BENCH_B,
            playerCount = 2,
            startingUnitCount = 500,
            buildMap = MassNavBeachLandingBenchmark::mirrorMap,
            buildScenario = MassNavBeachLandingBenchmark::buildBenchBScenario,
            issueOrders = { ctx -> MassNavBeachLandingBenchmark.issueBenchBOrders(ctx) },
            onStep = { ctx, step -> MassNavBeachLandingBenchmark.onBenchBStep(ctx, step) },
            autoIssueOrdersInLiveSandbox = true,
        ),
    )

    private val rawPackByDerived: MutableMap<Map<String, UnitDefinition>, Map<String, UnitDefinition>> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap())

    fun authenticPackDefinitions(definitions: Map<String, UnitDefinition>): Map<String, UnitDefinition> =
        rawPackByDerived[definitions] ?: definitions

    private val byIdMap: Map<String, ScenarioCatalogEntry> = (entriesList + massBenchmarkList).associateBy { it.id }

    /** All built-in A/B development benchmark entries (strictly excludes C-F holdouts & 500-unit mass benchmarks). */
    fun devBenchmarkEntries(): List<ScenarioCatalogEntry> = entriesList

    /** Large-scale 500-unit mass navigation benchmarks exposed in the in-game Test & Sandbox selector (`ENG-P026-003`). */
    fun massBenchmarkEntries(): List<ScenarioCatalogEntry> = massBenchmarkList

    fun byId(id: String): ScenarioCatalogEntry? = byIdMap[id]

    fun allIds(): List<String> = entriesList.map { it.id }

    /** Computes a deterministic SHA-256 identity hash over map dimensions and passability grids. */
    fun mapHash(map: MapDefinition): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("${map.widthTiles}x${map.heightTiles}@${map.tileWidth}x${map.tileHeight}\n".toByteArray(Charsets.UTF_8))
        val buf = ByteArray(map.widthTiles * map.heightTiles)
        for (r in 0 until map.heightTiles) {
            val base = r * map.widthTiles
            for (c in 0 until map.widthTiles) {
                var bits = 0
                if (map.blocking.isBlocked(c, r)) bits = bits or 1
                if (map.waterBlocking.isBlocked(c, r)) bits = bits or 2
                if (map.hoverBlocking.isBlocked(c, r)) bits = bits or 4
                buf[base + c] = bits.toByte()
            }
        }
        digest.update(buf)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Derives the standardized benchmark unit definitions (`c_tank`, `fast_scout`, `slow_heavy`, `helicopter`)
     * from any loaded base content pack while preserving all existing definitions in [baseDefs].
     */
    fun deriveBenchmarkDefinitions(baseDefs: Map<String, UnitDefinition>): Map<String, UnitDefinition> {
        val loadedTank = baseDefs["c_tank"]
            ?: baseDefs["tank"]
            ?: baseDefs.values.firstOrNull { it.building == null && it.movement.type == MovementType.LAND }
            ?: error("No land mobile unit definition found in content pack (${baseDefs.keys})")
        val smallTank = UnitDefinition(
            id = "c_tank", className = loadedTank.className, radius = 6.0, displayRadius = 6.0,
            totalFrames = loadedTank.totalFrames, imagePath = loadedTank.imagePath, imageScale = loadedTank.imageScale,
            movement = loadedTank.movement.copy(maxTurnSpeed = 4.1, turnAcceleration = 0.25),
            retainedUnconsumed = emptySet(), fogOfWarSightRange = 18,
            combat = loadedTank.combat, durability = loadedTank.durability, build = loadedTank.build,
            movementCollision = MovementCollisionShape.Circle(6.0), mass = 3000.0,
        )
        val fastScout = UnitDefinition(
            id = "fast_scout", className = loadedTank.className, radius = 6.0, displayRadius = 6.0,
            totalFrames = loadedTank.totalFrames, imagePath = loadedTank.imagePath, imageScale = loadedTank.imageScale,
            movement = loadedTank.movement.copy(moveSpeed = 1.65, maxTurnSpeed = 8.0, turnAcceleration = 1.2),
            retainedUnconsumed = emptySet(), fogOfWarSightRange = 18,
            combat = loadedTank.combat, durability = loadedTank.durability, build = loadedTank.build,
            movementCollision = MovementCollisionShape.Circle(6.0), mass = 2200.0,
        )
        val slowHeavy = UnitDefinition(
            id = "slow_heavy", className = loadedTank.className, radius = 14.0, displayRadius = 14.0,
            totalFrames = loadedTank.totalFrames, imagePath = loadedTank.imagePath, imageScale = loadedTank.imageScale,
            movement = loadedTank.movement.copy(moveSpeed = 0.55, maxTurnSpeed = 2.0, turnAcceleration = 0.2),
            retainedUnconsumed = emptySet(), fogOfWarSightRange = 18,
            combat = loadedTank.combat, durability = loadedTank.durability, build = loadedTank.build,
            movementCollision = MovementCollisionShape.Circle(14.0), mass = 36000.0,
        )
        val airChopper = baseDefs["helicopter"]
            ?: baseDefs.values.firstOrNull { it.building == null && it.movement.type == MovementType.AIR }
            ?: UnitDefinition(
                id = "helicopter", className = loadedTank.className, radius = 9.0, displayRadius = 9.0,
                totalFrames = loadedTank.totalFrames, imagePath = loadedTank.imagePath, imageScale = loadedTank.imageScale,
                movement = loadedTank.movement.copy(
                    type = MovementType.AIR,
                    moveSpeed = 1.8,
                    slidingMode = true,
                    ignoringBody = true,
                    reverseSpeedPercentage = 0.1,
                    flight = FlightProfile(targetHeight = 20.0, heightDrift = 0.0, heightChangeRate = 1.0, startingHeightOffset = 20.0),
                ),
                retainedUnconsumed = emptySet(), fogOfWarSightRange = 18,
                combat = loadedTank.combat, durability = loadedTank.durability, build = loadedTank.build,
                rotor = RotorDefinition(loadedTank.imagePath, 18.0),
                movementCollision = MovementCollisionShape.Circle(9.0), mass = 1200.0,
            )
        val escortGunboat = UnitDefinition(
            id = "escort_gunboat", className = loadedTank.className, radius = 7.0, displayRadius = 7.0,
            totalFrames = loadedTank.totalFrames, imagePath = loadedTank.imagePath, imageScale = loadedTank.imageScale,
            movement = loadedTank.movement.copy(type = MovementType.WATER, moveSpeed = 1.65, maxTurnSpeed = 6.5, turnAcceleration = 0.8),
            retainedUnconsumed = emptySet(), fogOfWarSightRange = 18,
            combat = loadedTank.combat?.copy(maxHp = 140.0), durability = DurabilityProfile(140.0, null), build = loadedTank.build,
            movementCollision = MovementCollisionShape.Circle(7.0), mass = 2400.0,
        )
        val escortBattleship = UnitDefinition(
            id = "escort_battleship", className = loadedTank.className, radius = 18.0, displayRadius = 18.0,
            totalFrames = loadedTank.totalFrames, imagePath = loadedTank.imagePath, imageScale = loadedTank.imageScale,
            movement = loadedTank.movement.copy(type = MovementType.WATER, moveSpeed = 0.62, maxTurnSpeed = 2.4, turnAcceleration = 0.25),
            retainedUnconsumed = emptySet(), fogOfWarSightRange = 18,
            combat = loadedTank.combat?.copy(maxHp = 2200.0), durability = DurabilityProfile(2200.0, null), build = loadedTank.build,
            movementCollision = MovementCollisionShape.Circle(18.0), mass = 42000.0,
        )
        val fastRangedLight = UnitDefinition(
            id = "fast_ranged_light", className = loadedTank.className, radius = 6.0, displayRadius = 6.0,
            totalFrames = loadedTank.totalFrames, imagePath = loadedTank.imagePath, imageScale = loadedTank.imageScale,
            movement = loadedTank.movement.copy(moveSpeed = 1.65, maxTurnSpeed = 7.5, turnAcceleration = 1.0),
            retainedUnconsumed = emptySet(), fogOfWarSightRange = 18,
            combat = loadedTank.combat?.copy(maxHp = 95.0, attackRange = 210.0), durability = DurabilityProfile(95.0, null), build = loadedTank.build,
            movementCollision = MovementCollisionShape.Circle(6.0), mass = 2200.0,
        )
        val heavyVanguard = UnitDefinition(
            id = "heavy_vanguard", className = loadedTank.className, radius = 14.0, displayRadius = 14.0,
            totalFrames = loadedTank.totalFrames, imagePath = loadedTank.imagePath, imageScale = loadedTank.imageScale,
            movement = loadedTank.movement.copy(moveSpeed = 0.60, maxTurnSpeed = 2.4, turnAcceleration = 0.25),
            retainedUnconsumed = emptySet(), fogOfWarSightRange = 18,
            combat = loadedTank.combat?.copy(maxHp = 1800.0, attackRange = 110.0), durability = DurabilityProfile(1800.0, null), build = loadedTank.build,
            movementCollision = MovementCollisionShape.Circle(14.0), mass = 36000.0,
        )
        return LinkedHashMap(baseDefs).apply {
            put("c_tank", smallTank)
            put("fast_scout", fastScout)
            put("slow_heavy", slowHeavy)
            put("helicopter", airChopper)
            put("escort_gunboat", escortGunboat)
            put("escort_battleship", escortBattleship)
            put("fast_ranged_light", fastRangedLight)
            put("heavy_vanguard", heavyVanguard)
        }.also { derived ->
            rawPackByDerived[derived] = baseDefs
        }
    }

    fun proceduralWaterMap(w: Int, h: Int, waterBlocked: BooleanArray, tileWidth: Int = 20, tileHeight: Int = 20): MapDefinition {
        require(w > 0 && h > 0 && tileWidth > 0 && tileHeight > 0) { "Map dimensions must be positive: ${w}x${h}@${tileWidth}x${tileHeight}" }
        val ground = IntArray(w * h) { idx -> if (waterBlocked[idx]) 2 else 1 }
        val grid = BlockingGrid(w, h, waterBlocked)
        val waterCells = BooleanArray(w * h) { !waterBlocked[it] }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = tileWidth,
            tileHeight = tileHeight,
            tileSets = emptyList(),
            groundGids = ground,
            blocking = grid,
            waterBlockingOverride = grid,
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = waterCells,
        )
    }

    fun proceduralMap(w: Int, h: Int, blocked: BooleanArray, tileWidth: Int = 20, tileHeight: Int = 20): MapDefinition {
        require(w > 0 && h > 0 && tileWidth > 0 && tileHeight > 0) { "Map dimensions must be positive: ${w}x${h}@${tileWidth}x${tileHeight}" }
        // GID 1 = passable ground, GID 2 = blocked rock/wall (rendered procedurally when tileSets is empty)
        val ground = IntArray(w * h) { idx -> if (blocked[idx]) 2 else 1 }
        return MapDefinition(w, h, tileWidth, tileHeight, emptyList(), ground, BlockingGrid(w, h, blocked))
    }

    fun buildRocksMap(): MapDefinition {
        val w = 74
        val h = 40
        val gates = listOf(Triple(24, 12, 23), Triple(34, 15, 20), Triple(44, 11, 25))
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else gates.any { (start, narrow, wide) ->
                x in start until (start + 2) && y != narrow && y !in wide until (wide + 6)
            }
        }
        return proceduralMap(w, h, blocked)
    }

    private fun buildRocksScenario(id: String, definitions: Map<String, UnitDefinition>, mixed: Boolean): Scenario {
        val map = buildRocksMap()
        val units = (0 until 100).map { index ->
            val x = 420.0 - 36.0 * (index / 10)
            val y = 180.0 + 36.0 * (index % 10)
            val type = if (mixed && index % 4 == 3) "slow_heavy" else "c_tank"
            UnitSpawn(String.format("tank-%02d", index), "p1", type, Position(x, y), 90.0)
        }
        return baseScenario(id, map, definitions, units)
    }

    fun buildOpposedOpenMap(): MapDefinition {
        val w = 50; val h = 30
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        return proceduralMap(w, h, blocked)
    }

    private fun buildOpposedOpenScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildOpposedOpenMap()
        val units = buildList {
            for (i in 0 until 25) {
                add(UnitSpawn(String.format("east-%02d", i), "p1", "c_tank",
                    Position(240.0 - (i / 5) * 28.0, 244.0 + (i % 5) * 28.0), 90.0))
            }
            for (i in 0 until 25) {
                add(UnitSpawn(String.format("west-%02d", i), "p2", "c_tank",
                    Position(760.0 + (i / 5) * 28.0, 244.0 + (i % 5) * 28.0), 270.0))
            }
        }
        return baseScenario(id, map, definitions, units)
    }

    fun buildOpposedCorridorMap(): MapDefinition {
        val w = 45; val h = 20
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else (x in 14..30) && (y !in 9..11)
        }
        return proceduralMap(w, h, blocked)
    }

    private fun buildOpposedCorridorScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildOpposedCorridorMap()
        val units = buildList {
            for (i in 0 until 8) {
                add(UnitSpawn(String.format("ceast-%02d", i), "p1", "c_tank",
                    Position(220.0 - (i / 2) * 26.0, 192.0 + (i % 2) * 16.0), 90.0))
            }
            for (i in 0 until 8) {
                add(UnitSpawn(String.format("cwest-%02d", i), "p2", "c_tank",
                    Position(680.0 + (i / 2) * 26.0, 192.0 + (i % 2) * 16.0), 270.0))
            }
        }
        return baseScenario(id, map, definitions, units)
    }

    fun buildMixedOvertakeMap(): MapDefinition {
        val w = 44; val h = 22
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else (y < 6 || y > 15)
        }
        return proceduralMap(w, h, blocked)
    }

    private fun buildMixedOvertakeScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildMixedOvertakeMap()
        val units = buildList {
            add(UnitSpawn("heavy-0", "p1", "slow_heavy", Position(340.0, 220.0), 90.0))
            add(UnitSpawn("heavy-1", "p1", "slow_heavy", Position(280.0, 190.0), 90.0))
            add(UnitSpawn("heavy-2", "p1", "slow_heavy", Position(280.0, 250.0), 90.0))
            for (i in 0 until 8) {
                add(UnitSpawn("scout-$i", "p1", "fast_scout", Position(190.0 - (i / 4) * 24.0, 185.0 + (i % 4) * 24.0), 90.0))
            }
        }
        return baseScenario(id, map, definitions, units)
    }

    fun buildNarrowBridgeMap(): MapDefinition {
        val w = 36; val h = 21
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else (x in 15..20) && (y != 10)
        }
        return proceduralMap(w, h, blocked)
    }

    private fun buildNarrowBridgeYieldScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildNarrowBridgeMap()
        val units = listOf(
            UnitSpawn("east-0", "p1", "c_tank", Position(330.0, 210.0), 90.0),
            UnitSpawn("west-0", "p2", "c_tank", Position(440.0, 210.0), 270.0),
        )
        return baseScenario(id, map, definitions, units)
    }

    fun buildAirFlockMap(): MapDefinition {
        val w = 36; val h = 24
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        return proceduralMap(w, h, blocked)
    }

    private fun buildAirFlockScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildAirFlockMap()
        val units = (0 until 16).map { i ->
            UnitSpawn("chopper-$i", "p1", "helicopter", Position(100.0 + (i / 4) * 34.0, 160.0 + (i % 4) * 34.0), 90.0)
        }
        return baseScenario(id, map, definitions, units)
    }

    fun buildOpen50Map(): MapDefinition {
        val w = 40; val h = 30
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        return proceduralMap(w, h, blocked)
    }

    private fun buildOpen50Scenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildOpen50Map()
        val units = (0 until 50).map { i ->
            val col = i % 10; val row = i / 10
            UnitSpawn(String.format("u-%02d", i), "p1", "c_tank", Position(420.0 + col * 24.0, 260.0 + row * 24.0), 270.0)
        }
        return baseScenario(id, map, definitions, units)
    }

    fun buildCulDeSacMap(): MapDefinition {
        val w = 44; val h = 26
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w; val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            else x >= 28 && (y < 11 || y > 14 || x > 37)
        }
        return proceduralMap(w, h, blocked)
    }

    private fun buildCulDeSacScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildCulDeSacMap()
        val units = (0 until 100).map { i ->
            UnitSpawn(String.format("cds-%02d", i), "p1", "c_tank", Position(420.0 - (i / 10) * 24.0, 160.0 + (i % 10) * 22.0), 90.0)
        }
        return baseScenario(id, map, definitions, units)
    }

    fun buildCohortIslandNavalMap(): MapDefinition {
        val w = 56
        val h = 32
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) true
            // Central island leaving a 2-tile narrow south strait (y=29..30, clearanceRings=1 only)
            // and an 8-tile wide north channel (y=1..8, clearanceRings>=3 for large ships).
            else x in 20..35 && y in 9..28
        }
        return proceduralWaterMap(w, h, blocked)
    }

    private fun buildCohortIslandNavalScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildCohortIslandNavalMap()
        val units = buildList {
            add(UnitSpawn("bs-0", "p1", "escort_battleship", Position(180.0, 480.0), 90.0))
            for (i in 0 until 6) {
                val col = i / 3
                val row = i % 3
                add(UnitSpawn("gb-$i", "p1", "escort_gunboat", Position(255.0 + col * 24.0, 456.0 + row * 24.0), 90.0))
            }
        }
        return baseScenario(id, map, definitions, units)
    }

    fun buildCohortVanguardMap(): MapDefinition {
        val w = 64
        val h = 24
        val blocked = BooleanArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            x == 0 || x == w - 1 || y == 0 || y == h - 1
        }
        return proceduralMap(w, h, blocked)
    }

    private fun buildCohortVanguardScenario(id: String, definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildCohortVanguardMap()
        val units = buildList {
            // 5 fast fragile light units intentionally start 130px ahead of 5 slow durable heavy units.
            for (i in 0 until 5) {
                add(UnitSpawn("light-$i", "p1", "fast_ranged_light", Position(310.0, 176.0 + i * 32.0), 90.0))
            }
            for (i in 0 until 5) {
                add(UnitSpawn("heavy-$i", "p1", "heavy_vanguard", Position(165.0, 140.0 + i * 50.0), 90.0))
            }
        }
        return baseScenario(id, map, definitions, units)
    }

    fun baseScenario(
        id: String,
        map: MapDefinition,
        definitions: Map<String, UnitDefinition>,
        units: List<UnitSpawn>,
        worldSeed: Long = DEFAULT_WORLD_SEED,
        players: List<Player> = listOf(Player("p1", PlayerControl.LOCAL, "allies"), Player("p2", PlayerControl.LOCAL, "allies")),
    ): Scenario = Scenario(
        scenarioId = id,
        map = map,
        unitDefinitions = definitions,
        players = players,
        units = units,
        coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
        timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
        movementContract = MovementContract(16.0, 4.0),
        economyContract = EconomyContract(players.associate { it.playerId to 30000L }),
        combatContract = CombatContract(
            worldSeed = worldSeed.toInt(),
            initialFrameCounter = -1,
            unitObjectIds = units.mapIndexed { idx, u -> u.unitId to (8L + idx) }.toMap(),
            nextObjectId = 8L + units.size,
        ),
    )
}
