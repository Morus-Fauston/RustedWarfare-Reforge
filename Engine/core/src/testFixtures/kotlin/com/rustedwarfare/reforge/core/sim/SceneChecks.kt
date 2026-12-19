package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.sim.benchmarks.*
import kotlin.math.hypot

/** Fail closed for every ID without a registered sequence judge. */
class SceneChecks private constructor(
    val gates: List<DiagnosticGateLine>,
    val evaluate: (DiagnosticSequenceProjection) -> List<String>,
) {
    companion object {
        private val rockGateLines: List<DiagnosticGateLine> = listOf(
            DiagnosticGateLine("wall1-narrow-y12", axisX = true, entryThreshold = 24.0 * 20.0, exitThreshold = 26.0 * 20.0, minOrtho = 11.5 * 20.0, maxOrtho = 13.5 * 20.0),
            DiagnosticGateLine("wall1-wide-y23..28", axisX = true, entryThreshold = 24.0 * 20.0, exitThreshold = 26.0 * 20.0, minOrtho = 22.5 * 20.0, maxOrtho = 29.5 * 20.0),
            DiagnosticGateLine("wall2-narrow-y15", axisX = true, entryThreshold = 34.0 * 20.0, exitThreshold = 36.0 * 20.0, minOrtho = 14.5 * 20.0, maxOrtho = 16.5 * 20.0),
            DiagnosticGateLine("wall2-wide-y20..25", axisX = true, entryThreshold = 34.0 * 20.0, exitThreshold = 36.0 * 20.0, minOrtho = 19.5 * 20.0, maxOrtho = 26.5 * 20.0),
            DiagnosticGateLine("wall3-narrow-y11", axisX = true, entryThreshold = 44.0 * 20.0, exitThreshold = 46.0 * 20.0, minOrtho = 10.5 * 20.0, maxOrtho = 12.5 * 20.0),
            DiagnosticGateLine("wall3-wide-y25..30", axisX = true, entryThreshold = 44.0 * 20.0, exitThreshold = 46.0 * 20.0, minOrtho = 24.5 * 20.0, maxOrtho = 31.5 * 20.0),
        )

        private val corridorGates: List<DiagnosticGateLine> = listOf(
            // Station 1: 3 unequal-width gates at col 36 (x = 720..740): 1-tile (row 7), 3-tile (rows 10..12), 5-tile (rows 15..19)
            DiagnosticGateLine("s1-gate-1tile", axisX = true, entryThreshold = 720.0, exitThreshold = 744.0, minOrtho = 138.0, maxOrtho = 162.0, positiveDirection = true),
            DiagnosticGateLine("s1-gate-3tile", axisX = true, entryThreshold = 720.0, exitThreshold = 744.0, minOrtho = 198.0, maxOrtho = 262.0, positiveDirection = true),
            DiagnosticGateLine("s1-gate-5tile", axisX = true, entryThreshold = 720.0, exitThreshold = 744.0, minOrtho = 298.0, maxOrtho = 402.0, positiveDirection = true),
            // Station 2: 1-tile bridge exits at cols 98..102 (x = 1960..2060, row 10 y = 200..220)
            DiagnosticGateLine("s2-bridge-east-exit", axisX = true, entryThreshold = 2025.0, exitThreshold = 2065.0, minOrtho = 195.0, maxOrtho = 225.0, positiveDirection = true),
            DiagnosticGateLine("s2-bridge-west-exit", axisX = true, entryThreshold = 1995.0, exitThreshold = 1955.0, minOrtho = 195.0, maxOrtho = 225.0, positiveDirection = false),
            // Station 3: Corridor overtake midline at x = 640
            DiagnosticGateLine("s3-overtake-x640", axisX = true, entryThreshold = 600.0, exitThreshold = 640.0, minOrtho = 515.0, maxOrtho = 765.0, positiveDirection = true),
            // Station 4: Cul-de-sac pocket mouth at col 106 (x = 2120, rows 30..33 y = 600..680)
            DiagnosticGateLine("s4-pocket-mouth-x2120", axisX = true, entryThreshold = 2080.0, exitThreshold = 2125.0, minOrtho = 595.0, maxOrtho = 685.0, positiveDirection = true),
            // Station 5: Canyon escort exit at col 35 (x = 700, rows 47..59 y = 940..1200)
            DiagnosticGateLine("s5-canyon-exit-x700", axisX = true, entryThreshold = 660.0, exitThreshold = 705.0, minOrtho = 935.0, maxOrtho = 1205.0, positiveDirection = true),
        )

        fun required(id: String): SceneChecks = when (id) {
            "rocks-small-100" -> SceneChecks(
                rockGateLines,
                { seq ->
                    val errs = mutableListOf<String>()
                    val last = seq.frames.last()
                    if (last.arrivedCount != 100) errs += "Expected 100/100 arrived, got ${last.arrivedCount}/100"
                    val w3n = seq.gateSummaries.firstOrNull { it.gateId == "wall3-narrow-y11" }?.sternExitedCount ?: 0
                    val w3w = seq.gateSummaries.firstOrNull { it.gateId == "wall3-wide-y25..30" }?.sternExitedCount ?: 0
                    if (w3n <= 0) errs += "Expected true multi-gate split through wall3-narrow-y11 (>0), got $w3n"
                    if (w3n + w3w != 100) errs += "Expected wall3 total stern exits == 100, got $w3n + $w3w"
                    errs
                },
            )
            "rocks-mixed-100" -> SceneChecks(
                rockGateLines,
                { seq ->
                    val errs = mutableListOf<String>()
                    val last = seq.frames.last()
                    if (last.arrivedCount != 100) errs += "Expected 100/100 arrived, got ${last.arrivedCount}/100"
                    val w3n = seq.gateSummaries.firstOrNull { it.gateId == "wall3-narrow-y11" }?.sternExitedCount ?: 0
                    val w3w = seq.gateSummaries.firstOrNull { it.gateId == "wall3-wide-y25..30" }?.sternExitedCount ?: 0
                    if (w3n <= 0) errs += "Expected small units to split through wall3-narrow-y11 (>0), got $w3n"
                    if (w3n + w3w != 100) errs += "Expected wall3 total stern exits == 100, got $w3n + $w3w"
                    errs
                },
            )
            "opposed-open-25v25" -> SceneChecks(
                listOf(
                    DiagnosticGateLine("midline-eastbound", axisX = true, entryThreshold = 460.0, exitThreshold = 500.0, minOrtho = 0.0, maxOrtho = 600.0, positiveDirection = true),
                    DiagnosticGateLine("midline-westbound", axisX = true, entryThreshold = 540.0, exitThreshold = 500.0, minOrtho = 0.0, maxOrtho = 600.0, positiveDirection = false),
                ),
                { seq ->
                    val errs = mutableListOf<String>()
                    val last = seq.frames.last()
                    if (last.arrivedCount != 50) errs += "Expected 50/50 arrived, got ${last.arrivedCount}/50"
                    val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
                    if (maxStalled > 0) errs += "Expected 0 stalled units, got maxStalled=$maxStalled"
                    errs
                },
            )
            "opposed-corridor-8v8" -> SceneChecks(
                listOf(
                    DiagnosticGateLine("corridor-exit-east", axisX = true, entryThreshold = 580.0, exitThreshold = 620.0, minOrtho = 175.0, maxOrtho = 245.0, positiveDirection = true),
                    DiagnosticGateLine("corridor-exit-west", axisX = true, entryThreshold = 320.0, exitThreshold = 280.0, minOrtho = 175.0, maxOrtho = 245.0, positiveDirection = false),
                ),
                { seq ->
                    val errs = mutableListOf<String>()
                    val last = seq.frames.last()
                    if (last.arrivedCount != 16) errs += "Expected 16/16 arrived, got ${last.arrivedCount}/16"
                    val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
                    if (maxStalled > 0) errs += "Expected 0 stalled units, got maxStalled=$maxStalled"
                    errs
                },
            )
            "narrow-bridge-yield" -> SceneChecks(
                listOf(
                    DiagnosticGateLine("bridge-east-exit", axisX = true, entryThreshold = 380.0, exitThreshold = 420.0, minOrtho = 195.0, maxOrtho = 225.0, positiveDirection = true),
                    DiagnosticGateLine("bridge-west-exit", axisX = true, entryThreshold = 340.0, exitThreshold = 300.0, minOrtho = 195.0, maxOrtho = 225.0, positiveDirection = false),
                ),
                { seq ->
                    val errs = mutableListOf<String>()
                    val last = seq.frames.last()
                    if (last.arrivedCount != 2) errs += "Expected 2/2 arrived, got ${last.arrivedCount}/2"
                    val maxContacts = seq.frames.maxOfOrNull { it.hardContactCount } ?: 0
                    if (maxContacts > 0) errs += "Expected 0 hard contacts on single-file bridge, got $maxContacts"
                    errs
                },
            )
            "mixed-overtake-wide" -> SceneChecks(
                listOf(
                    DiagnosticGateLine("overtake-line-x540", axisX = true, entryThreshold = 500.0, exitThreshold = 540.0, minOrtho = 110.0, maxOrtho = 330.0, positiveDirection = true),
                ),
                { seq ->
                    val errs = mutableListOf<String>()
                    val last = seq.frames.last()
                    if (last.arrivedCount != 11) errs += "Expected 11/11 arrived, got ${last.arrivedCount}/11"
                    val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
                    if (maxStalled > 0) errs += "Expected 0 stalled units, got maxStalled=$maxStalled"
                    errs
                },
            )
            "mixed-overtake-single-pull" -> SceneChecks(
                listOf(
                    DiagnosticGateLine("overtake-line-x540", axisX = true, entryThreshold = 500.0, exitThreshold = 540.0, minOrtho = 110.0, maxOrtho = 330.0, positiveDirection = true),
                ),
                { seq ->
                    val errs = mutableListOf<String>()
                    val last = seq.frames.last()
                    if (last.arrivedCount != 11) errs += "Expected 11/11 arrived after mid-route single pull, got ${last.arrivedCount}/11"
                    val scout0 = last.units.firstOrNull { it.unitId == "scout-0" }
                    if (scout0 == null || hypot(scout0.center.x - 620.0, scout0.center.y - 145.0) > 24.0) {
                        errs += "Expected scout-0 to settle at pulled flank target (620, 145), got ${scout0?.center}"
                    }
                    errs
                },
            )
            "air-flock-rally" -> SceneChecks(
                emptyList(),
                { seq ->
                    val errs = mutableListOf<String>()
                    val last = seq.frames.last()
                    if (last.arrivedCount != 16) errs += "Expected 16/16 choppers arrived, got ${last.arrivedCount}/16"
                    if (last.hardContactCount != 0) errs += "Expected 0 hard contacts in air layer, got ${last.hardContactCount}"
                    errs
                },
            )
            "open-50-217-166" -> SceneChecks(
                emptyList(),
                { seq ->
                    val errs = mutableListOf<String>()
                    val last = seq.frames.last()
                    if (last.arrivedCount != 50) errs += "Expected 50/50 arrived, got ${last.arrivedCount}/50"
                    val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
                    if (maxStalled > 0) errs += "Expected 0 stalled units in open-50, got maxStalled=$maxStalled"
                    errs
                },
            )
            "culdesac-overflow-100" -> SceneChecks(
                listOf(
                    DiagnosticGateLine("pocket-mouth-x560", axisX = true, entryThreshold = 520.0, exitThreshold = 560.0, minOrtho = 215.0, maxOrtho = 305.0, positiveDirection = true),
                ),
                { seq ->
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
            )
            "cohort-island-naval-escort" -> SceneChecks(
                listOf(
                    DiagnosticGateLine("north-wide-channel", axisX = true, entryThreshold = 520.0, exitThreshold = 580.0, minOrtho = 20.0, maxOrtho = 220.0, positiveDirection = true),
                    DiagnosticGateLine("south-narrow-strait", axisX = true, entryThreshold = 520.0, exitThreshold = 580.0, minOrtho = 560.0, maxOrtho = 620.0, positiveDirection = true),
                ),
                { seq ->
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
            )
            "cohort-vanguard-escort-march" -> SceneChecks(
                listOf(
                    DiagnosticGateLine("march-midline-x640", axisX = true, entryThreshold = 620.0, exitThreshold = 660.0, minOrtho = 40.0, maxOrtho = 440.0, positiveDirection = true),
                ),
                { seq ->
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
            )
            SlenderBayCanyonStress.SCENE_ID -> SceneChecks(
                emptyList(),
                BayAssertions::assertOutcome,
            )
            PathfindingCorridor.SCENE_ID -> SceneChecks(
                corridorGates,
                PathfindingCorridorAssertions::assertOutcome,
            )
            else -> error("No sequence checks registered for $id")
        }
    }
}

val ScenarioCatalogEntry.gates: List<DiagnosticGateLine> get() = SceneChecks.required(id).gates

fun ScenarioCatalogEntry.assertOutcome(sequence: DiagnosticSequenceProjection): List<String> =
    SceneChecks.required(id).evaluate(sequence)
