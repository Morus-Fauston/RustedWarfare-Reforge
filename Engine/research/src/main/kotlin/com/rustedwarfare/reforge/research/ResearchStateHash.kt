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
    const val RESEARCH_ENGINE_VERSION: String = "v0.9.13"

    /** Computes a bit-exact canonical SHA-256 fingerprint of an authoritative [Observation]. */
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

    /** Computes a deterministic SHA-256 fingerprint of a [Scenario]'s map, players, spawns, and seeds. */
    fun scenarioSha256(scenario: Scenario): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        fun feedLong(v: Long) {
            buf.clear()
            buf.putLong(v)
            md.update(buf.array(), 0, 8)
        }
        fun feedDouble(v: Double) = feedLong(v.toRawBits())
        fun feedString(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            feedLong(bytes.size.toLong())
            md.update(bytes)
        }

        feedString(scenario.scenarioId)
        feedLong(scenario.map.widthTiles.toLong())
        feedLong(scenario.map.heightTiles.toLong())
        feedLong(scenario.map.tileWidth.toLong())
        feedLong(scenario.map.tileHeight.toLong())
        val groundGids = scenario.map.groundGids
        feedLong(groundGids.size.toLong())
        for (g in groundGids) feedLong(g.toLong())
        for (r in 0 until scenario.map.heightTiles) {
            for (c in 0 until scenario.map.widthTiles) {
                feedLong(if (scenario.map.blocking.isBlocked(c, r)) 1L else 0L)
            }
        }
        for (p in scenario.players.sortedBy { it.playerId }) {
            feedString(p.playerId)
            feedString(p.teamId ?: "")
            feedString(p.control.name)
        }
        for (u in scenario.units.sortedBy { it.unitId }) {
            feedString(u.unitId)
            feedString(u.ownerPlayerId)
            feedString(u.typeId)
            feedDouble(u.position.x)
            feedDouble(u.position.y)
            feedDouble(u.heading)
        }
        feedLong(scenario.combatContract?.worldSeed?.toLong() ?: -1L)
        return digestHex(md)
    }

    /** Computes a deterministic SHA-256 fingerprint of a loaded unit-definition catalog. */
    fun contentSha256(definitions: Map<String, UnitDefinition>): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        fun feedLong(v: Long) {
            buf.clear()
            buf.putLong(v)
            md.update(buf.array(), 0, 8)
        }
        fun feedDouble(v: Double) = feedLong(v.toRawBits())
        fun feedString(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            feedLong(bytes.size.toLong())
            md.update(bytes)
        }

        for (id in definitions.keys.sorted()) {
            val d = definitions.getValue(id)
            feedString(id)
            feedDouble(d.radius)
            feedDouble(d.effectiveHardCoreScale)
            feedLong(if (d.strictExteriorWall) 1L else 0L)
            feedDouble(d.movement.moveSpeed)
            feedDouble(d.movement.maxTurnSpeed)
            feedString(d.movement.type.name)
        }
        return digestHex(md)
    }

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
