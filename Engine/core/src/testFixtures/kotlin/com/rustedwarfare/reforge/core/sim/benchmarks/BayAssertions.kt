package com.rustedwarfare.reforge.core.sim.benchmarks
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.CapsuleGeometry
import kotlin.math.hypot
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.tactics.*

internal object BayAssertions {
    fun assertOutcome(seq: DiagnosticSequenceProjection): List<String> {
        val errs = mutableListOf<String>()
        val first = seq.frames.first()
        val last = seq.frames.last()
        val byId = last.units.associateBy { it.unitId }

        // 1. Station 1: All 6 narrow-bay ships spawned and berthed cleanly in the harbor without remaining active/stalled
        val producedShips = last.units.filter { it.unitId.startsWith("produced:p1:b020005") || it.unitId.startsWith("s1-fallback-ship-") }
        if (producedShips.size != 6) {
            errs += "Station 1 expected 6 narrow-bay ships launched, got ${producedShips.size}"
        } else if (producedShips.any { it.target != null }) {
            errs += "Station 1 expected all 6 narrow-bay ships settled in parallel berths, still moving=${producedShips.filter { it.target != null }.map { it.unitId }}"
        }

        // 2. Station 2: All 3 S-channel + U-bend warships arrived in east anchorage facing north (x > 1425, y < 210)
        for (i in 0 until 3) {
            val u = byId["s2-ship-$i"]
            if (u == null || u.target != null || u.center.x < 1425.0 || hypot(u.center.x - 1530.0, u.center.y - 115.0) > 150.0) {
                errs += "Station 2 ship s2-ship-$i failed U-bend arrival: center=${u?.center}, target=${u?.target}"
            } else if (kotlin.math.abs(ScreenPlane.difference(u.heading, 0.0)) > 48.0) {
                errs += "Station 2 ship s2-ship-$i failed north-aligned parallel anchorage lock: heading=${u.heading}"
            }
        }

        // 3. Station 3: Both opposed narrow-strait ships passed each other and arrived
        val s3East = byId["s3-east"]
        val s3West = byId["s3-west"]
        if (s3East == null || s3East.target != null || s3East.center.x < 700.0) {
            errs += "Station 3 s3-east failed opposed strait transit: center=${s3East?.center}, target=${s3East?.target}"
        }
        if (s3West == null || s3West.target != null || s3West.center.x > 270.0) {
            errs += "Station 3 s3-west failed opposed strait transit: center=${s3West?.center}, target=${s3West?.target}"
        }

        // 4. Station 4: All 6 tight-pack ships (一字/二字/丁字) escaped and arrived east (x >= 1620)
        for (id in listOf("s4-col-0", "s4-col-1", "s4-par-0", "s4-par-1", "s4-tbone-0", "s4-tbone-1")) {
            val u = byId[id]
            if (u == null || u.target != null || u.center.x < 1620.0) {
                errs += "Station 4 $id failed tight-pack escape & arrival: center=${u?.center}, target=${u?.target}"
            }
        }

        // 5. Station 5: Submarine started underwater, surfaced beneath packed warships, and all 4 vessels separated & arrived
        val f0Sub = first.units.firstOrNull { it.unitId == "s5-sub" }
        val s5Sub = byId["s5-sub"]
        if (f0Sub != null) {
            if (f0Sub.height > -7.5) {
                errs += "Station 5 submarine expected to start submerged (<= -7.5), got ${f0Sub.height}"
            }
            val surfacedBeneathFleet = seq.frames.any { f ->
                f.stepIndex in 1L..180L && (f.units.firstOrNull { it.unitId == "s5-sub" }?.height ?: -8.0) >= -0.5
            }
            if (!surfacedBeneathFleet) {
                errs += "Station 5 submarine failed to surface into surface contact layer within 180 ticks"
            }
            if (s5Sub == null || s5Sub.height < -0.5 || s5Sub.target != null || s5Sub.center.x < 920.0) {
                errs += "Station 5 submarine failed surface+transit: height=${s5Sub?.height}, center=${s5Sub?.center}, target=${s5Sub?.target}"
            }
        }
        for (id in listOf("s5-surf-0", "s5-surf-1", "s5-surf-2")) {
            val u = byId[id]
            if (u == null || u.target != null || u.center.x < 820.0) {
                errs += "Station 5 surface ship $id failed depenetration+transit: center=${u?.center}, target=${u?.target}"
            }
        }

        // 6. Station 6: Both slender land rigs completed canyon transit (including astern K-Turn retreat in dead-end pocket!)
        val kTurnAsternObserved = seq.frames.any { f ->
            f.stepIndex in 1L..280L && f.units.firstOrNull { it.unitId == "s6-rig-kturn" }?.let { u ->
                u.velocityVector.x > 0.05 && kotlin.math.abs(ScreenPlane.difference(u.heading, 270.0)) < 85.0
            } == true
        }
        if (!kTurnAsternObserved) {
            errs += "Station 6 s6-rig-kturn did not execute astern K-Turn retreat inside dead-end pocket"
        }
        for ((id, targetX) in listOf("s6-rig-kturn" to 1140.0, "s6-rig-arc" to 1220.0)) {
            val u = byId[id]
            if (u == null || u.target != null || u.center.x < targetX) {
                errs += "Station 6 land rig $id failed canyon K-turn/arc transit: center=${u?.center}, target=${u?.target}"
            }
        }

        // 7. Zero >2s stalls across the entire sequence
        val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
        if (maxStalled > 0) {
            val worst = seq.frames.first { it.stalledCount == maxStalled }
            val stalledDetails = worst.units.filter { it.stalledHighlight }.joinToString("; ") { su ->
                val f0 = seq.frames.firstOrNull { it.stepIndex == 0L }?.units?.firstOrNull { it.unitId == su.unitId }
                val f60 = seq.frames.firstOrNull { it.stepIndex == 60L }?.units?.firstOrNull { it.unitId == su.unitId }
                "${su.unitId}(f0=${f0?.center}/rt=${f0?.route?.size}, f60=${f60?.center}/vel=${f60?.velocityVector}, now=${su.center}/hdg=${su.heading}/vel=${su.velocityVector}/disp=${su.windowDisplacement}/rt=${su.route})"
            }
            errs += "Expected 0 >2s stalls across slender-bay-canyon-stress, got maxStalled=$maxStalled at step=${worst.stepIndex} [$stalledDetails]"
        }

        // 8. Zero illegal inner rigid-core penetrations on the same contact layer after initial tight-pack/surfacing separation window (step >= 90)
        for (frame in seq.frames) {
            if (frame.stepIndex < 90L) continue
            val mobileUnits = frame.units.filter { u -> !u.unitId.startsWith("s1-reserve-") }
            for (i in 0 until mobileUnits.size) {
                val a = mobileUnits[i]
                if (a.unitId.startsWith("produced:") && a.center.y < 205.0) continue
                val aSubmerged = a.height < -1.5
                for (j in i + 1 until mobileUnits.size) {
                    val b = mobileUnits[j]
                    if (b.unitId.startsWith("produced:") && b.center.y < 205.0) continue
                    val bSubmerged = b.height < -1.5
                    if (aSubmerged != bSubmerged) continue
                    // Band isolation check: units in different bands are separated by > 40px walls, skip fast
                    if (kotlin.math.abs(a.center.y - b.center.y) > a.boundingRadius + b.boundingRadius + 4.0) continue
                    if (kotlin.math.abs(a.center.x - b.center.x) > a.boundingRadius + b.boundingRadius + 4.0) continue
                    val pen = hardCorePenetrationDepth(a, b)
                    val surfacingGrace = (a.unitId == "s5-sub" || b.unitId == "s5-sub") && frame.stepIndex < 220L
                    val limit = if (surfacingGrace) 3.5 else 0.5
                    if (pen > limit) {
                        errs += "Hard-core capsule penetration (${String.format("%.2f", pen)}px > ${limit}px) between ${a.unitId} and ${b.unitId} at step=${frame.stepIndex}"
                        return errs
                    }
                }
            }
        }
        return errs
    }

    private fun coreShape(unit: DiagnosticUnitPrimitive): MovementCollisionShape =
        unit.hardCoreShape ?: unit.shape

    internal fun hardCorePenetrationDepth(a: DiagnosticUnitPrimitive, b: DiagnosticUnitPrimitive): Double =
        (-CapsuleGeometry.clearance(coreShape(a), a.center, a.heading, coreShape(b), b.center, b.heading)).coerceAtLeast(0.0)
}
