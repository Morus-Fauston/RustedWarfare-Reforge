package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.UnitDefinition
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

internal object EngP027006MultiCoreAuditSupport {
    data class RunSummary(
        val perTickChainHash: String,
        val finalHash: String,
        val elapsedMs: Double,
        val prepared: Long,
        val hits: Long,
        val misses: Long,
        val parallelBatches: Long,
        val firstMiss: String?,
        val movedCount: Int,
        val aliveCount: Int,
        val separationInterventions: Long,
    )

    fun coreDefinitions(): Map<String, UnitDefinition> =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    fun feedWorldState(md: MessageDigest, ctx: SimulationContext) {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        fun feedLong(v: Long) {
            buf.clear()
            buf.putLong(v)
            md.update(buf.array(), 0, 8)
        }
        fun feedDouble(v: Double) = feedLong(v.toRawBits())
        fun feedString(s: String?) {
            if (s == null) {
                feedLong(-1L)
            } else {
                val bytes = s.toByteArray(Charsets.UTF_8)
                feedLong(bytes.size.toLong())
                md.update(bytes)
            }
        }

        feedLong(ctx.stepIndex)
        feedDouble(ctx.simulationTime)
        feedLong(ctx.trafficSeparationInterventions)
        val ordered = ctx.orderedUnits()
        feedLong(ordered.size.toLong())
        for (u in ordered) {
            feedString(u.unitId)
            feedLong(if (u.alive) 1L else 0L)
            feedDouble(u.position.x)
            feedDouble(u.position.y)
            feedDouble(u.heading)
            feedDouble(u.speed)
            feedDouble(u.angularVelocity)
            feedDouble(u.height)
            feedDouble(u.health ?: Double.NaN)
            feedDouble(u.moveTarget?.x ?: Double.NaN)
            feedDouble(u.moveTarget?.y ?: Double.NaN)
            feedDouble(u.lastAvoidHeadingDeg ?: Double.NaN)
            feedLong(u.hardContactLimitedTicks)
        }
    }

    fun worldStateSha256(ctx: SimulationContext): String {
        val md = MessageDigest.getInstance("SHA-256")
        feedWorldState(md, ctx)
        return digestHex(md)
    }

    fun digestHex(md: MessageDigest): String =
        md.digest().joinToString("") { "%02x".format(it) }

    fun liveAvoidanceWorkerThreads(): List<String> =
        Thread.getAllStackTraces().keys
            .map { it.name }
            .filter { it.startsWith("rw-avoid-worker-") }

    fun runMassBench(
        sceneId: String,
        steps: Int,
        config: KinematicsExperimentConfig,
    ): RunSummary {
        val entry = checkNotNull(ScenarioCatalog.byId(sceneId))
        val defs = coreDefinitions()
        val scenario = entry.buildScenario(defs)
        val initialPos = scenario.units.associate { it.unitId to it.position }
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario, config)).context
        try {
            entry.issueOrders(ctx)
            val chainMd = MessageDigest.getInstance("SHA-256")
            val t0 = System.nanoTime()
            for (s in 0L until steps.toLong()) {
                entry.onStep(ctx, s)
                ctx.advanceInternal(Step(s, 1.0, "sim-tick"), materializeObservation = false) {}
                feedWorldState(chainMd, ctx)
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            val perTickChainHash = digestHex(chainMd)
            val finalHash = worldStateSha256(ctx)
            val units = ctx.orderedUnits()
            var moved = 0
            var alive = 0
            for (u in units) {
                if (u.alive) alive++
                val p0 = initialPos[u.unitId] ?: continue
                if (hypot(u.position.x - p0.x, u.position.y - p0.y) >= 12.0) moved++
            }
            return RunSummary(
                perTickChainHash = perTickChainHash,
                finalHash = finalHash,
                elapsedMs = elapsedMs,
                prepared = ctx.shardedAvoidancePreparedCount,
                hits = ctx.shardedAvoidanceHitCount,
                misses = ctx.shardedAvoidanceMissCount,
                parallelBatches = ctx.shardedAvoidanceParallelBatches,
                firstMiss = ctx.shardedAvoidanceFirstMiss,
                movedCount = moved,
                aliveCount = alive,
                separationInterventions = ctx.trafficSeparationInterventions,
            )
        } finally {
            assertEquals(CloseResult.Closed, ctx.close())
        }
    }
}

@Tag("heavy-bench")
class EngP027006MultiCoreSoaHeavyStressTest {

    @Test
    fun `500-ship Bench-A and Bench-B are bit-identical across 1 2 4 8 threads over 1000 steps with zero leaked workers`() {
        val threadCounts = listOf(1, 2, 4, 8)
        for (sceneId in listOf(MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A, MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B)) {
            val base = EngP027006MultiCoreAuditSupport.runMassBench(sceneId, steps = 1_000, config = KinematicsExperimentConfig(avoidanceThreads = 1))
            assertEquals(500, base.aliveCount, "$sceneId must keep all 500 ships alive")
            assertTrue(base.movedCount >= 400, "$sceneId must advance substantially (moved=${base.movedCount}/500)")
            assertEquals(0L, base.parallelBatches, "Single-thread baseline must not launch parallel batches")

            for (threads in threadCounts.drop(1)) {
                val multi = EngP027006MultiCoreAuditSupport.runMassBench(sceneId, steps = 1_000, config = KinematicsExperimentConfig(avoidanceThreads = threads))
                assertEquals(
                    base.perTickChainHash,
                    multi.perTickChainHash,
                    "$sceneId per-tick rolling SHA-256 chain diverged for avoidanceThreads=$threads",
                )
                assertEquals(
                    base.finalHash,
                    multi.finalHash,
                    "$sceneId step-1000 final SHA-256 diverged for avoidanceThreads=$threads",
                )
                assertTrue(
                    multi.parallelBatches >= 900L,
                    "$sceneId threads=$threads must actually execute parallel batches (got ${multi.parallelBatches})",
                )
                val hitRate = if (multi.prepared > 0L) multi.hits.toDouble() / multi.prepared.toDouble() else 0.0
                assertTrue(
                    hitRate >= 0.90,
                    "$sceneId threads=$threads expected >=90% pre-solve hit rate (hits=${multi.hits}, prepared=${multi.prepared}, misses=${multi.misses}, firstMiss=${multi.firstMiss})",
                )
            }
        }
        assertTrue(
            EngP027006MultiCoreAuditSupport.liveAvoidanceWorkerThreads().isEmpty(),
            "Zero rw-avoid-worker-* threads may linger after SimulationContext.close()",
        )
    }

    @Test
    fun `500-ship 120-step orthogonal KinematicsExperimentConfig timing matrix runs cleanly`() {
        val configs = linkedMapOf(
            "ORCA+Soft(adaptive=true,K=24,1T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT,
            "ORCA+Soft(adaptive=false,K=24,1T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(adaptiveOpenWaterNeighbors = false),
            "ORCA+Soft(adaptive=false,K=16,1T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(adaptiveOpenWaterNeighbors = false, orcaMaxNeighbors = 16),
            "ORCA+Soft(adaptive=false,K=8,1T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(adaptiveOpenWaterNeighbors = false, orcaMaxNeighbors = 8),
            "ORCA-Only(1T)" to KinematicsExperimentConfig.ORCA_ONLY,
            "Soft-Only(1T)" to KinematicsExperimentConfig.SOFT_ONLY,
            "Flow-Only(1T)" to KinematicsExperimentConfig.FLOW_ONLY,
            "Strict-Hard-Hull(1T)" to KinematicsExperimentConfig.STRICT_HARD_HULL,
            "ORCA+Soft(congestion=false,1T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(enableFlowGateCongestion = false),
            "ORCA+Soft(adaptive=true,K=24,4T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(avoidanceThreads = 4),
        )
        EngP027006MultiCoreAuditSupport.runMassBench(
            MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A,
            steps = 40,
            config = KinematicsExperimentConfig.ORCA_PLUS_SOFT,
        )
        val results = linkedMapOf<String, EngP027006MultiCoreAuditSupport.RunSummary>()
        for ((label, cfg) in configs) {
            val summary = EngP027006MultiCoreAuditSupport.runMassBench(
                MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A,
                steps = 120,
                config = cfg,
            )
            assertEquals(500, summary.aliveCount, "$label must keep all 500 units alive")
            assertTrue(summary.movedCount >= 200, "$label must make real fleet progress (moved=${summary.movedCount}/500)")
            println(
                "config=$label steps=120 onStepAdvanceAndHashMs=${summary.elapsedMs} " +
                    "chain=${summary.perTickChainHash} final=${summary.finalHash}",
            )
            results[label] = summary
        }
        val full = results.getValue("ORCA+Soft(adaptive=true,K=24,1T)")
        val multi4 = results.getValue("ORCA+Soft(adaptive=true,K=24,4T)")
        val flowOnly = results.getValue("Flow-Only(1T)")
        assertEquals(full.perTickChainHash, multi4.perTickChainHash)
        assertEquals(0L, flowOnly.separationInterventions)
        assertNotEquals(full.finalHash, flowOnly.finalHash)
    }
}
