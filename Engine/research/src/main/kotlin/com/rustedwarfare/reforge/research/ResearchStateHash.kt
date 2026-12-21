package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.Observation
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Deterministic canonical hashing and JSON formatting utilities shared across `:Engine:research`
 * (`ADR-024 §2.4` / `ENG-P027-007`).
 */
object ResearchStateHash {
    const val RESEARCH_ENGINE_VERSION: String = "v0.10.10"

    /** Hashes only the sorted unit motion/health and projectile coordinates listed below, plus step/time. */
    fun observationSha256(obs: Observation): String {
        val md = MessageDigest.getInstance("SHA-256")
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

        feedLong(obs.stepIndex)
        feedDouble(obs.simulationTime)
        val sortedUnits = obs.units.sortedBy { it.unitId }
        feedLong(sortedUnits.size.toLong())
        for (u in sortedUnits) {
            feedString(u.unitId)
            feedString(u.ownerPlayerId)
            feedString(u.typeId)
            feedLong(if (u.alive) 1L else 0L)
            feedDouble(u.position.x)
            feedDouble(u.position.y)
            feedDouble(u.heading)
            feedDouble(u.speed)
            feedDouble(u.height)
            feedDouble(u.health ?: Double.NaN)
            feedDouble(u.moveTarget?.x ?: Double.NaN)
            feedDouble(u.moveTarget?.y ?: Double.NaN)
        }
        val sortedProj = obs.projectiles.sortedBy { it.objectId }
        feedLong(sortedProj.size.toLong())
        for (p in sortedProj) {
            feedLong(p.objectId)
            feedDouble(p.position.x)
            feedDouble(p.position.y)
            feedDouble(p.height)
        }
        return digestHex(md)
    }

    /** Convenience helper hashing the authoritative [SimulationContext.observe] snapshot. */
    fun simulationStateSha256(ctx: SimulationContext): String = observationSha256(ctx.observe())

    /** Scenario and terrain only. Definitions are identified separately by contentSha256. */
    fun scenarioSha256(scenario: Scenario): String = sha256(InputCodec.scene(scenario).toString())

    fun contentSha256(definitions: Map<String, UnitDefinition>): String =
        sha256(InputCodec.definitions(definitions).toString())

    internal fun escapeJson(raw: String): String = buildString(raw.length + 8) {
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
    }

    internal fun digestHex(md: MessageDigest): String =
        md.digest().joinToString("") { "%02x".format(it) }
}
