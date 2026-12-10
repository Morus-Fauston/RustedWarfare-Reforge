package com.rustedwarfare.reforge.core.sim.benchmarks
import com.rustedwarfare.reforge.core.navigation.CapsuleGeometry
import kotlin.math.abs
import kotlin.math.hypot
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Station 1–7 and global hard-core invariant assertions extracted from [PathfindingCorridor].
 */
internal object PathfindingCorridorAssertions {
    fun assertOutcome(seq: DiagnosticSequenceProjection): List<String> {
        val errs = mutableListOf<String>()
        val first = seq.frames.first()
        val last = seq.frames.last()
        val firstById = first.units.associateBy { it.unitId }
        val byId = last.units.associateBy { it.unitId }

        assertStations1To5(seq, byId, errs)
        assertStations6To7(seq, firstById, last, byId, errs)
        assertGlobalInvariants(seq, last, errs)
        return errs
    }

    private fun assertStations1To5(
        seq: DiagnosticSequenceProjection,
        byId: Map<String, DiagnosticUnitPrimitive>,
        errs: MutableList<String>,
    ) {
        val s1Units = (0 until PathfindingCorridor.S1_CROWD_COUNT).mapNotNull { byId[String.format("s1-tank-%02d", it)] }
        val s1Arrived = s1Units.count { it.target == null && it.center.x >= 980.0 }
        if (s1Arrived != PathfindingCorridor.S1_CROWD_COUNT) {
            errs += "Station 1 expected ${PathfindingCorridor.S1_CROWD_COUNT}/${PathfindingCorridor.S1_CROWD_COUNT} tanks arrived east of 3-gate wall, got $s1Arrived/${PathfindingCorridor.S1_CROWD_COUNT}"
        }
        val g1 = seq.gateSummaries.firstOrNull { it.gateId == "s1-gate-1tile" }?.sternExitedCount ?: 0
        val g3 = seq.gateSummaries.firstOrNull { it.gateId == "s1-gate-3tile" }?.sternExitedCount ?: 0
        val g5 = seq.gateSummaries.firstOrNull { it.gateId == "s1-gate-5tile" }?.sternExitedCount ?: 0
        if (g1 <= 0 || g3 <= 0 || g5 <= 0) {
            errs += "Station 1 expected dynamic crowd split through all 3 gates (1-tile=$g1, 3-tile=$g3, 5-tile=$g5)"
        }
        if (g1 + g3 + g5 < PathfindingCorridor.S1_CROWD_COUNT) {
            errs += "Station 1 expected total stern exits across 3 gates >= ${PathfindingCorridor.S1_CROWD_COUNT}, got ${g1 + g3 + g5} ($g1+$g3+$g5)"
        }

        val s2e = byId["s2-east-0"]
        if (s2e == null || s2e.target != null || s2e.center.x < 2180.0) {
            errs += "Station 2 eastbound s2-east-0 failed 1-tile bridge crossing: center=${s2e?.center}, target=${s2e?.target}"
        }
        val s2w = byId["s2-west-0"]
        if (s2w == null || s2w.target != null || s2w.center.x > 1880.0) {
            errs += "Station 2 westbound s2-west-0 failed 1-tile bridge yielding/crossing: center=${s2w?.center}, target=${s2w?.target}"
        }

        val s3OvertakeObserved = seq.frames.any { f ->
            val avgFastX = f.units.filter { it.unitId.startsWith("s3-scout-") || it.unitId.startsWith("s3-hover-") }.map { it.center.x }.average()
            val avgHeavyX = f.units.filter { it.unitId.startsWith("s3-heavy-") }.map { it.center.x }.average()
            avgFastX.isFinite() && avgHeavyX.isFinite() && avgHeavyX >= 420.0 && avgFastX > avgHeavyX + 45.0
        }
        if (!s3OvertakeObserved) {
            errs += "Station 3 fast scouts/hovers failed to overtake slow heavies inside corridor"
        }
        val s3Ids = (0 until 4).map { "s3-heavy-$it" } + (0 until 8).map { "s3-scout-$it" } + (0 until 4).map { "s3-hover-$it" }
        for (id in s3Ids) {
            val u = byId[id]
            if (u == null || u.target != null || hypot(u.center.x - 1060.0, u.center.y - 640.0) > 125.0) {
                errs += "Station 3 unit $id failed seedless centripetal settling: center=${u?.center}, target=${u?.target}"
            }
        }

        val s4Units = (0 until 100).mapNotNull { byId[String.format("s4-cds-%02d", it)] }
        val s4Settled = s4Units.count { it.target == null }
        val s4InsidePocket = s4Units.count { it.center.x >= 2120.0 }
        if (s4Settled != 100) {
            errs += "Station 4 expected 100/100 cul-de-sac overflow units settled, got $s4Settled/100"
        }
        if (s4InsidePocket !in 12..85) {
            errs += "Station 4 expected pocket interior saturated (12..85 inside) with clean exterior overflow, got inside=$s4InsidePocket/100"
        }

        val s5MidFrame = seq.frames.firstOrNull { f ->
            val heavies = f.units.filter { it.unitId.startsWith("s5-heavy-") }
            heavies.isNotEmpty() && heavies.map { it.center.x }.average() >= 680.0
        }
        if (s5MidFrame == null) {
            errs += "Station 5 heavy vanguard never exited canyon midline x=680"
        } else {
            val avgHeavyX = s5MidFrame.units.filter { it.unitId.startsWith("s5-heavy-") }.map { it.center.x }.average()
            val avgLightX = s5MidFrame.units.filter { it.unitId.startsWith("s5-light-") }.map { it.center.x }.average()
            if (avgHeavyX <= avgLightX + 20.0) {
                errs += "Station 5 expected heavy vanguard ahead of light escorts at canyon exit (heavyX=$avgHeavyX, lightX=$avgLightX)"
            }
        }
        for (i in 0 until 5) {
            for (prefix in listOf("s5-light-", "s5-heavy-")) {
                val u = byId["$prefix$i"]
                if (u == null || u.target != null || hypot(u.center.x - 1130.0, u.center.y - 1060.0) > 120.0) {
                    errs += "Station 5 escort unit $prefix$i failed reconvergence: center=${u?.center}, target=${u?.target}"
                }
            }
        }
    }

    private fun assertStations6To7(
        seq: DiagnosticSequenceProjection,
        firstById: Map<String, DiagnosticUnitPrimitive>,
        last: DiagnosticFrameScene,
        byId: Map<String, DiagnosticUnitPrimitive>,
        errs: MutableList<String>,
    ) {
        val s6Land = last.units.filter { it.unitId.startsWith("produced:p1:c0200061") }
        val s6Mech = last.units.filter { it.unitId.startsWith("produced:p1:c0200062") }
        val s6Sea = last.units.filter { it.unitId.startsWith("produced:p1:c0200063") }
        if (s6Land.size != 4 || s6Land.any { it.target != null }) {
            errs += "Station 6 expected 4 settled no-rally land factory units, got count=${s6Land.size}, moving=${s6Land.count { it.target != null }}"
        } else {
            val spanX = s6Land.maxOf { it.center.x } - s6Land.minOf { it.center.x }
            val spanY = s6Land.maxOf { it.center.y } - s6Land.minOf { it.center.y }
            if (spanX + spanY < 28.0) errs += "Station 6 land no-rally units failed to fan out (span=${spanX + spanY})"
        }
        if (s6Mech.size != 4 || s6Mech.any { it.target != null || hypot(it.center.x - 1890.0, it.center.y - 935.0) > 95.0 }) {
            errs += "Station 6 expected 4 settled rally-merged mech units at (1890, 935), got ${s6Mech.map { "${it.unitId}@${it.center}(t=${it.target})" }}"
        }
        if (s6Sea.size != 5 || s6Sea.any { it.target != null }) {
            errs += "Station 6 expected 5 settled harbor-berthed sea units, got count=${s6Sea.size}, moving=${s6Sea.count { it.target != null }}"
        }

        val f0KTurnX = firstById["s7-kturn-ship"]?.center?.x ?: 146.0
        val s7KTurnAstern = seq.frames.any { f ->
            f.stepIndex in 1L..260L && f.units.firstOrNull { it.unitId == "s7-kturn-ship" }?.let { u ->
                (u.velocityVector.x > 0.05 || u.center.x >= f0KTurnX + 14.0) && abs(ScreenPlane.difference(u.heading, 270.0)) < 85.0
            } == true
        }
        if (!s7KTurnAstern) {
            errs += "Station 7A s7-kturn-ship did not execute astern K-Turn retreat inside west cove"
        }
        val kShip = byId["s7-kturn-ship"]
        if (kShip == null || kShip.target != null || hypot(kShip.center.x - 410.0, kShip.center.y - 1590.0) > 65.0) {
            errs += "Station 7A s7-kturn-ship failed cove exit arrival: center=${kShip?.center}, target=${kShip?.target}"
        }

        val sweepShip = byId["s7-sweep-ship"]
        if (sweepShip == null || sweepShip.target != null || hypot(sweepShip.center.x - 860.0, sweepShip.center.y - 1600.0) > 65.0) {
            errs += "Station 7B s7-sweep-ship failed turn+transit: center=${sweepShip?.center}, target=${sweepShip?.target}"
        }
        val lightDisplaced = listOf("s7-light-0", "s7-light-1").maxOfOrNull { lid ->
            val p0 = firstById[lid]?.center
            val p1 = byId[lid]?.center
            if (p0 != null && p1 != null) hypot(p1.x - p0.x, p1.y - p0.y) else 0.0
        } ?: 0.0
        if (lightDisplaced < 1.5) {
            errs += "Station 7B expected heavy battleship turn to sweep adjacent light boat aside (>= 1.5px), got maxDisp=$lightDisplaced"
        }

        val f0Sub = firstById["s7-sub"]
        val endSub = byId["s7-sub"]
        if (f0Sub != null) {
            if (f0Sub.height > -7.5) errs += "Station 7C submarine expected to start submerged (<= -7.5), got ${f0Sub.height}"
            val surfaced = seq.frames.any { f ->
                f.stepIndex in 1L..180L && (f.units.firstOrNull { it.unitId == "s7-sub" }?.height ?: -8.0) >= -0.5
            }
            if (!surfaced) errs += "Station 7C submarine failed to surface beneath packed boats within 180 ticks"
            if (endSub == null || endSub.height < -0.5 || endSub.target != null || endSub.center.x < 920.0) {
                errs += "Station 7C submarine failed surface+transit: height=${endSub?.height}, center=${endSub?.center}, target=${endSub?.target}"
            }
        }
        for (id in listOf("s7-pack-0", "s7-pack-1", "s7-pack-2")) {
            val u = byId[id]
            if (u == null || u.target != null || u.center.x < 820.0) {
                errs += "Station 7C surface craft $id failed buoyant depenetration+transit: center=${u?.center}, target=${u?.target}"
            }
        }

        for (i in 0 until 3) {
            val u = byId["s7-fleet-$i"]
            if (u == null || u.target != null || u.center.x < 2240.0 || hypot(u.center.x - 2330.0, u.center.y - 1385.0) > 155.0) {
                errs += "Station 7D ship s7-fleet-$i failed 180° U-bend anchorage arrival: center=${u?.center}, target=${u?.target}"
            } else if (abs(ScreenPlane.difference(u.heading, 0.0)) > 55.0) {
                errs += "Station 7D ship s7-fleet-$i failed north-aligned parallel berth lock: heading=${u.heading}"
            }
        }
    }

    private fun assertGlobalInvariants(
        seq: DiagnosticSequenceProjection,
        last: DiagnosticFrameScene,
        errs: MutableList<String>,
    ) {
        val maxNonPocketStalled = seq.frames.maxOfOrNull { f ->
            f.units.count { it.stalledHighlight && !it.unitId.startsWith("s4-cds-") }
        } ?: 0
        if (maxNonPocketStalled > 0) {
            val worst = seq.frames.first { f -> f.units.count { it.stalledHighlight && !it.unitId.startsWith("s4-cds-") } == maxNonPocketStalled }
            val details = worst.units.filter { it.stalledHighlight && !it.unitId.startsWith("s4-cds-") }.joinToString("; ") { su ->
                "${su.unitId}@${su.center}(hdg=${su.heading}, disp=${su.windowDisplacement}, rt=${su.route.size})"
            }
            errs += "Expected 0 >2s stalls across Stations 1-3 & 5-7, got maxStalled=$maxNonPocketStalled at step=${worst.stepIndex} [$details]"
        }
        if (last.stalledCount != 0) {
            errs += "Expected 0 stalled units at end of pathfinding-corridor, got ${last.stalledCount}"
        }

        for (frame in seq.frames) {
            if (frame.stepIndex < 90L) continue
            val mobile = frame.units
            for (i in 0 until mobile.size) {
                val a = mobile[i]
                if (a.unitId.startsWith("produced:") && (a.center.y in 880.0..1045.0 || a.center.y in 1140.0..1265.0)) continue
                val aSub = a.height < -1.5
                val ca = a.hardCoreShape ?: a.shape
                for (j in i + 1 until mobile.size) {
                    val b = mobile[j]
                    if (b.unitId.startsWith("produced:") && (b.center.y in 880.0..1045.0 || b.center.y in 1140.0..1265.0)) continue
                    val bSub = b.height < -1.5
                    if (aSub != bSub) continue
                    if (abs(a.center.y - b.center.y) > a.boundingRadius + b.boundingRadius + 4.0) continue
                    if (abs(a.center.x - b.center.x) > a.boundingRadius + b.boundingRadius + 4.0) continue
                    val cb = b.hardCoreShape ?: b.shape
                    val pen = (-CapsuleGeometry.clearance(ca, a.center, a.heading, cb, b.center, b.heading)).coerceAtLeast(0.0)
                    if (pen > 0.5) {
                        errs += "Hard-core capsule penetration (${String.format("%.2f", pen)}px > 0.5px) between ${a.unitId} and ${b.unitId} at step=${frame.stepIndex}"
                        return
                    }
                }
            }
        }
    }
}
