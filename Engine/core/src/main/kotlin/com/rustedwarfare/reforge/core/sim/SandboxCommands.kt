package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

enum class SandboxInitialState { READY, DAMAGED }

/** Host identities for explicitly enabled offline test evidence only. */
data class SandboxProjectileEvidence(val objectId: Long, val kind: String, val position: Position,
    val interceptorUnitId: String? = null)

sealed interface SandboxCommand {
    data object Help : SandboxCommand
    data class Credits(val playerId: String, val amount: Long) : SandboxCommand
    data class Destroy(val unitId: String) : SandboxCommand
    data class Health(val unitId: String, val amount: Double) : SandboxCommand
    data class Spawn(val typeId: String, val position: Position, val ownerPlayerId: String,
                     val heading: Double = 0.0, val state: SandboxInitialState = SandboxInitialState.READY) : SandboxCommand
    data class Deployment(val alias: String, val spawn: Spawn)
    data class SpawnBatch(val entries: List<Deployment>) : SandboxCommand
    data class ProjectileDeployment(val alias: String, val sourceUnitId: String, val targetUnitId: String,
        val weapon: String?)
    data class ProjectileBatch(val entries: List<ProjectileDeployment>) : SandboxCommand

    sealed interface TeleportSource {
        data class UnitId(val unitId: String) : TeleportSource
        data class RegionObject(val worldId: String?, val objectName: String) : TeleportSource
    }

    sealed interface TeleportDestination {
        data class Coordinates(val worldId: String?, val position: Position) : TeleportDestination
        data class RegionObject(val worldId: String?, val objectName: String) : TeleportDestination
    }

    data class Teleport(
        val source: TeleportSource,
        val destination: TeleportDestination,
        val deadzoneTiles: Double = SandboxCommands.DEFAULT_TP_DEADZONE_TILES,
    ) : SandboxCommand

    data class Zone(
        val unlock: Boolean,
        val worldId: String?,
        val objectName: String,
    ) : SandboxCommand
}

sealed interface SandboxParseResult {
    data class Parsed(val command: SandboxCommand) : SandboxParseResult
    /** Character positions are one-based, including a missing argument just beyond the input. */
    data class Rejected(val code: String, val position: Int, val failedEntry: Int? = null) : SandboxParseResult
}

/** Finite author commands shared by local UI, headless callers and command replay. */
object SandboxCommands {
    const val DEFAULT_TP_DEADZONE_TILES: Double = 3.0
    const val HELP = "/help\n/spawn <type> <x> <y> <owner> [heading=<angle>] [state=ready|damaged]\n" +
        "/spawn-batch <alias> <type> <x> <y> <owner> [options] | <alias> …\n" +
        "/credits <player> <+amount|-amount>\n/destroy <unit-id>\n/health <unit-id> <+amount|-amount>\n" +
        "/tp <unit-id|@[world:]obj> <@[world:]obj|[world] x y> [deadzone=<tiles>]\n" +
        "/zone <unlock|lock> <@[world:]obj|[world:]obj>"
    internal const val MAX_BATCH_SIZE = 32
    private val identifier = Regex("[A-Za-z0-9._:-]+")
    private val objectNamePattern = Regex("[A-Za-z0-9._-]+")
    private val signedInteger = Regex("[+-][0-9]+")
    private val signedDecimal = Regex("[+-](?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
    private val token = Regex("\\S+")

    fun parse(text: String): SandboxParseResult {
        fun reject(code: String, position: Int, entry: Int? = null) = SandboxParseResult.Rejected(code, position, entry)
        if (text.length > 512) return reject("input-too-long", 513)
        val lineBreak = text.indexOfFirst { it == '\n' || it == '\r' }
        if (lineBreak >= 0) return reject("single-line-required", lineBreak + 1)
        val head = token.find(text)
        if (head?.value == "/spawn-batch") {
            val entries = mutableListOf<SandboxCommand.Deployment>()
            var offset = head.range.last + 1
            for ((index, part) in text.substring(offset).split('|').withIndex()) {
                val alias = token.find(part) ?: return reject("missing-deployment-entry", offset + 1, index)
                if (!validAlias(alias.value)) return reject("invalid-alias", offset + alias.range.first + 1, index)
                val args = part.substring(alias.range.last + 1)
                val spawn = parse("/spawn$args")
                if (spawn is SandboxParseResult.Rejected)
                    return reject(spawn.code, offset + alias.range.last + spawn.position - 5, index)
                val parsed = (spawn as SandboxParseResult.Parsed).command as SandboxCommand.Spawn
                entries += SandboxCommand.Deployment(alias.value, parsed)
                offset += part.length + 1
            }
            return SandboxParseResult.Parsed(SandboxCommand.SpawnBatch(entries))
        }
        val words = token.findAll(text).toList()
        if (words.isEmpty()) return reject("expected-command", 1)
        fun at(index: Int) = words[index].range.first + 1
        if (words[0].value == "/help") return if (words.size == 1)
            SandboxParseResult.Parsed(SandboxCommand.Help) else reject("unexpected-argument", at(1))
        if (words[0].value == "/credits") {
            if (words.size < 3) return reject("missing-argument", text.length + 1)
            if (words.size > 3) return reject("unexpected-argument", at(3))
            val owner = words[1].value
            if (!identifier.matches(owner)) return reject("invalid-owner-id", at(1))
            val amount = words[2].value
            if (!signedInteger.matches(amount)) return reject("invalid-signed-integer", at(2))
            return SandboxParseResult.Parsed(SandboxCommand.Credits(owner,
                amount.toLongOrNull() ?: return reject("amount-out-of-range", at(2))))
        }
        if (words[0].value == "/destroy" || words[0].value == "/health") {
            val destroy = words[0].value == "/destroy"
            val expected = if (destroy) 2 else 3
            if (words.size < expected) return reject("missing-argument", text.length + 1)
            if (words.size > expected) return reject("unexpected-argument", at(expected))
            val unitId = words[1].value
            if (!identifier.matches(unitId)) return reject("invalid-unit-id", at(1))
            if (destroy) return SandboxParseResult.Parsed(SandboxCommand.Destroy(unitId))
            val rawAmount = words[2].value
            val amount = rawAmount.takeIf(signedDecimal::matches)?.toDoubleOrNull()?.takeIf { it.isFinite() }
                ?: return reject("invalid-signed-number", at(2))
            return SandboxParseResult.Parsed(SandboxCommand.Health(unitId, amount))
        }
        if (words[0].value == "/tp") {
            return parseTeleport(text, words)
        }
        if (words[0].value == "/zone") {
            return parseZone(text, words)
        }
        if (words[0].value != "/spawn") return reject("unknown-command", at(0))
        if (words.size < 5) return reject("missing-argument", text.length + 1)
        if (!identifier.matches(words[1].value)) return reject("invalid-type-id", at(1))
        if (!identifier.matches(words[4].value)) return reject("invalid-owner-id", at(4))
        fun number(value: String) = value.toDoubleOrNull()?.takeIf { it.isFinite() }
        val x = number(words[2].value) ?: return reject("invalid-number", at(2))
        val y = number(words[3].value) ?: return reject("invalid-number", at(3))
        var heading = 0.0
        var state = SandboxInitialState.READY
        val seen = mutableSetOf<String>()
        for (index in 5 until words.size) {
            val option = words[index].value
            val key = option.substringBefore('=')
            if (key !in setOf("heading", "state")) return reject("unknown-field", at(index))
            if (!seen.add(key)) return reject("duplicate-field", at(index))
            val value = option.substringAfter('=', "")
            when (key) {
                "heading" -> heading = number(value) ?: return reject("invalid-number", at(index))
                "state" -> state = when (value) {
                    "ready" -> SandboxInitialState.READY
                    "damaged" -> SandboxInitialState.DAMAGED
                    else -> return reject("invalid-state", at(index))
                }
            }
        }
        return SandboxParseResult.Parsed(SandboxCommand.Spawn(words[1].value, Position(x, y), words[4].value, heading, state))
    }

    private fun parseTeleport(text: String, words: List<MatchResult>): SandboxParseResult {
        fun reject(code: String, position: Int) = SandboxParseResult.Rejected(code, position)
        fun at(index: Int) = words[index].range.first + 1
        fun number(value: String) = value.toDoubleOrNull()?.takeIf { it.isFinite() }
        fun parseObjectRef(raw: String, pos: Int): Pair<String?, String>? {
            if (!raw.startsWith('@') || raw.length <= 1) return null
            val body = raw.substring(1)
            val colon = body.indexOf(':')
            return if (colon < 0) {
                if (!objectNamePattern.matches(body)) null else (null to body)
            } else {
                val w = body.substring(0, colon)
                val obj = body.substring(colon + 1)
                if (w.isEmpty() || obj.isEmpty() || !objectNamePattern.matches(w) || !objectNamePattern.matches(obj)) {
                    null
                } else {
                    w to obj
                }
            }
        }
        if (words.size < 3) return reject("missing-argument", text.length + 1)
        val rawSource = words[1].value
        val source: SandboxCommand.TeleportSource = if (rawSource.startsWith('@')) {
            val (w, obj) = parseObjectRef(rawSource, at(1)) ?: return reject("invalid-object-ref", at(1))
            SandboxCommand.TeleportSource.RegionObject(w, obj)
        } else {
            if (!identifier.matches(rawSource)) return reject("invalid-unit-id", at(1))
            SandboxCommand.TeleportSource.UnitId(rawSource)
        }
        var optionStart: Int
        val destination: SandboxCommand.TeleportDestination
        val firstDst = words[2].value
        if (firstDst.startsWith('@')) {
            val (w, obj) = parseObjectRef(firstDst, at(2)) ?: return reject("invalid-object-ref", at(2))
            destination = SandboxCommand.TeleportDestination.RegionObject(w, obj)
            optionStart = 3
        } else {
            val firstNum = number(firstDst)
            if (firstNum != null) {
                if (words.size < 4) return reject("missing-argument", text.length + 1)
                val y = number(words[3].value) ?: return reject("invalid-number", at(3))
                destination = SandboxCommand.TeleportDestination.Coordinates(null, Position(firstNum, y))
                optionStart = 4
            } else {
                if (!objectNamePattern.matches(firstDst)) return reject("invalid-world-id", at(2))
                if (words.size < 5) return reject("missing-argument", text.length + 1)
                val x = number(words[3].value) ?: return reject("invalid-number", at(3))
                val y = number(words[4].value) ?: return reject("invalid-number", at(4))
                destination = SandboxCommand.TeleportDestination.Coordinates(firstDst, Position(x, y))
                optionStart = 5
            }
        }
        var deadzoneTiles = DEFAULT_TP_DEADZONE_TILES
        val seen = mutableSetOf<String>()
        for (index in optionStart until words.size) {
            val option = words[index].value
            val eq = option.indexOf('=')
            if (eq <= 0) return reject("unexpected-argument", at(index))
            val key = option.substring(0, eq)
            if (key != "deadzone") return reject("unknown-field", at(index))
            if (!seen.add(key)) return reject("duplicate-field", at(index))
            val value = number(option.substring(eq + 1)) ?: return reject("invalid-number", at(index))
            if (value < 0.0) return reject("invalid-deadzone", at(index))
            deadzoneTiles = value
        }
        return SandboxParseResult.Parsed(SandboxCommand.Teleport(source, destination, deadzoneTiles))
    }

    private fun parseZone(text: String, words: List<MatchResult>): SandboxParseResult {
        fun reject(code: String, position: Int) = SandboxParseResult.Rejected(code, position)
        fun at(index: Int) = words[index].range.first + 1
        if (words.size < 3) return reject("missing-argument", text.length + 1)
        if (words.size > 3) return reject("unexpected-argument", at(3))
        val unlock = when (words[1].value.lowercase()) {
            "unlock" -> true
            "lock" -> false
            else -> return reject("invalid-zone-operation", at(1))
        }
        val rawRef = words[2].value
        val body = if (rawRef.startsWith('@')) rawRef.substring(1) else rawRef
        if (body.isEmpty()) return reject("invalid-object-ref", at(2))
        val colon = body.indexOf(':')
        val (worldId, objectName) = if (colon < 0) {
            if (!objectNamePattern.matches(body)) return reject("invalid-object-ref", at(2))
            null to body
        } else {
            val w = body.substring(0, colon)
            val obj = body.substring(colon + 1)
            if (w.isEmpty() || obj.isEmpty() || !objectNamePattern.matches(w) || !objectNamePattern.matches(obj)) {
                return reject("invalid-object-ref", at(2))
            }
            w to obj
        }
        return SandboxParseResult.Parsed(SandboxCommand.Zone(unlock = unlock, worldId = worldId, objectName = objectName))
    }

    internal fun validAlias(value: String): Boolean = value.length <= 64 && identifier.matches(value)
}
