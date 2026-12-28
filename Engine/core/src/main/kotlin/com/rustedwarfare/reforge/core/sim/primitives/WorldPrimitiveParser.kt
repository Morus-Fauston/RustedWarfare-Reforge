package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommands
import com.rustedwarfare.reforge.core.sim.SandboxInitialState
import com.rustedwarfare.reforge.core.sim.SandboxParseResult

/**
 * Shared command parser for both `/` developer console shell and `.rwcmd` script shell
 * (`ADR-031 §4` / `ENG-P040-001`).
 */
object WorldPrimitiveParser {
    private val IDENTIFIER = Regex("[A-Za-z0-9._:-]+")
    private val OBJECT_NAME = Regex("[A-Za-z0-9._-]+")
    private val TAG_NAME = Regex("[A-Za-z0-9._:-]+")
    private val SIGNED_INTEGER = Regex("[+-][0-9]+")
    private val SIGNED_DECIMAL = Regex("[+-](?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")

    internal data class Token(
        val text: String,
        val startIndex: Int,
        val endExclusive: Int,
        val wasQuoted: Boolean = false,
    )

    private const val MAX_COMMAND_LINE_CHARS = 2048

    /** Exact set of command verbs handled by [parse] (verified in bidirectional parity guard against [WorldPrimitiveRegistry]). */
    val PARSER_VERBS: Set<String> = setOf(
        "help", "spawn-batch", "credits", "spawn", "destroy", "remove", "damage", "heal",
        "health", "owner", "tag", "tp", "zone", "rule", "order", "ally", "tile",
        "camera", "msg", "objective", "outcome", "text", "stat", "trait", "uvar", "marker", "sfx", "button", "world", "trigger",
    )

    fun parse(text: String, requireLeadingSlash: Boolean = true): WorldPrimitiveParseResult {
        fun reject(code: String, position: Int, entry: Int? = null) =
            WorldPrimitiveParseResult.Rejected(code, position, entry)

        if (text.length > MAX_COMMAND_LINE_CHARS) {
            return reject("input-too-long", MAX_COMMAND_LINE_CHARS + 1)
        }
        val lineBreak = text.indexOfFirst { it == '\n' || it == '\r' }
        if (lineBreak >= 0) return reject("single-line-required", lineBreak + 1)

        val tokens = tokenize(text) ?: return reject("unclosed-selector", text.length)
        if (tokens.isEmpty()) return reject("expected-command", 1)

        val headToken = tokens[0]
        val rawVerb = headToken.text
        if (requireLeadingSlash && !rawVerb.startsWith('/')) {
            return reject("unknown-command", headToken.startIndex + 1)
        }
        val verb = if (rawVerb.startsWith('/')) rawVerb.substring(1) else rawVerb
        fun at(index: Int): Int = tokens[index].startIndex + 1

        return when (verb) {
            "help" -> if (tokens.size == 1) {
                WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Help)
            } else {
                reject("unexpected-argument", at(1))
            }
            "spawn-batch" -> parseLegacySpawnBatch(text, headToken)
            "credits" -> parseCredits(text, tokens)
            "spawn" -> parseSpawn(text, tokens)
            "destroy" -> parseSingleTarget(text, tokens) { WorldPrimitiveCommand.Destroy(it) }
            "remove" -> parseSingleTarget(text, tokens) { WorldPrimitiveCommand.Remove(it) }
            "damage" -> parseDamage(text, tokens)
            "heal" -> parseHeal(text, tokens)
            "health" -> parseHealth(text, tokens)
            "owner" -> parseOwner(text, tokens)
            "tag" -> parseTag(text, tokens)
            "tp" -> parseTeleport(text, tokens)
            "zone" -> parseZone(text, tokens)
            "rule" -> parseRule(text, tokens)
            "order" -> WorldPrimitiveParserAdvanced.parseOrder(text, tokens)
            "ally" -> WorldPrimitiveParserAdvanced.parseAlly(text, tokens)
            "tile" -> WorldPrimitiveParserAdvanced.parseTile(text, tokens)
            "camera" -> WorldPrimitiveParserAdvanced.parseCamera(text, tokens)
            "msg" -> WorldPrimitiveParserAdvanced.parseMessage(text, tokens)
            "objective" -> WorldPrimitiveParserAdvanced.parseObjective(text, tokens)
            "outcome" -> WorldPrimitiveParserAdvanced.parseOutcome(text, tokens)
            "text" -> if (tokens.getOrNull(1)?.text == "unit") CampaignCommandParser.display(tokens, true)
                else WorldPrimitiveParserAdvanced.parseText(text, tokens)
            "stat", "trait", "uvar" -> UnitModifiers.parse(verb, tokens)
            "marker" -> CampaignCommandParser.display(tokens, false)
            "sfx" -> CampaignCommandParser.sound(tokens)
            "button" -> CampaignCommandParser.button(tokens)
            "world" -> CampaignCommandParser.world(tokens)
            "trigger" -> parseTrigger(text, tokens)
            else -> reject("unknown-command", at(0))
        }
    }

    fun parseObjectRef(raw: String, requireAtPrefix: Boolean = true): MapObjectRef? {
        val body = if (raw.startsWith('@')) {
            raw.substring(1)
        } else if (requireAtPrefix) {
            return null
        } else {
            raw
        }
        if (body.isEmpty()) return null
        val colon = body.indexOf(':')
        return if (colon < 0) {
            if (!OBJECT_NAME.matches(body)) null else MapObjectRef(null, body)
        } else {
            val worldId = body.substring(0, colon)
            val objectName = body.substring(colon + 1)
            if (worldId.isEmpty() || objectName.isEmpty() ||
                !OBJECT_NAME.matches(worldId) || !OBJECT_NAME.matches(objectName)
            ) {
                null
            } else {
                MapObjectRef(worldId, objectName)
            }
        }
    }

    fun parseEntitySelector(raw: String): Pair<EntitySelector?, String?> {
        if (raw == "@e") return EntitySelector() to null
        if (!raw.startsWith("@e[") || !raw.endsWith(']')) {
            return null to "invalid-selector"
        }
        val body = raw.substring(3, raw.length - 1).trim()
        if (body.isEmpty()) return EntitySelector() to null

        var worldId: String? = null
        var inObject: MapObjectRef? = null
        var owner: String? = null
        var typeId: String? = null
        val tags = ArrayList<String>()
        var sort = SelectorSort.BIRTH
        var limit: Int? = null
        var refX: Double? = null
        var refY: Double? = null
        val filters = mutableListOf<String>()
        var ally: String? = null
        var enemy: String? = null
        var teamTag: String? = null
        var tech: Int? = null
        val seenSingle = HashSet<String>()

        for (rawPart in body.split(',')) {
            val part = rawPart.trim()
            if (part.isEmpty()) return null to "invalid-selector"
            val eq = part.indexOf('=')
            if (eq <= 0) return null to "invalid-selector"
            val key = part.substring(0, eq).trim()
            val value = part.substring(eq + 1).trim()
            if (value.isEmpty()) return null to "invalid-selector"
            when (key) {
                "filter" -> if (value in FILTERS) filters += value else return null to "invalid-filter"
                "tech" -> tech = value.toIntOrNull() ?: return null to "invalid-tech"
                "ally" -> ally = value.takeIf { isValidOwnerToken(it) } ?: return null to "invalid-owner-id"
                "enemy" -> enemy = value.takeIf { isValidOwnerToken(it) } ?: return null to "invalid-owner-id"
                "team_tag" -> teamTag = value.takeIf(TAG_NAME::matches) ?: return null to "invalid-tag"
                "world" -> {
                    if (!seenSingle.add(key)) return null to "duplicate-selector-key"
                    if (value != "*" && !OBJECT_NAME.matches(value)) return null to "invalid-world-id"
                    worldId = value
                }
                "in" -> {
                    if (!seenSingle.add(key)) return null to "duplicate-selector-key"
                    val ref = parseObjectRef(value, requireAtPrefix = true) ?: return null to "invalid-object-ref"
                    inObject = ref
                }
                "owner" -> {
                    if (!seenSingle.add(key)) return null to "duplicate-selector-key"
                    if (!isValidOwnerToken(value)) return null to "invalid-owner-id"
                    owner = NeutralSeats.normalizeOwnerId(value)
                }
                "type" -> {
                    if (!seenSingle.add(key)) return null to "duplicate-selector-key"
                    if (!IDENTIFIER.matches(value)) return null to "invalid-type-id"
                    typeId = value
                }
                "tag" -> {
                    if (!TAG_NAME.matches(value)) return null to "invalid-tag"
                    tags.add(value)
                }
                "sort" -> {
                    if (!seenSingle.add(key)) return null to "duplicate-selector-key"
                    sort = when (value) {
                        "birth" -> SelectorSort.BIRTH
                        "nearest" -> SelectorSort.NEAREST
                        "furthest" -> SelectorSort.FURTHEST
                        "lowest_hp" -> SelectorSort.LOWEST_HP
                        "random" -> SelectorSort.RANDOM
                        else -> return null to "invalid-sort"
                    }
                }
                "limit" -> {
                    if (!seenSingle.add(key)) return null to "duplicate-selector-key"
                    val parsed = value.toIntOrNull() ?: return null to "invalid-limit"
                    if (parsed <= 0) return null to "invalid-limit"
                    limit = parsed
                }
                "x" -> {
                    if (!seenSingle.add(key)) return null to "duplicate-selector-key"
                    refX = parseFiniteDouble(value) ?: return null to "invalid-number"
                }
                "y" -> {
                    if (!seenSingle.add(key)) return null to "duplicate-selector-key"
                    refY = parseFiniteDouble(value) ?: return null to "invalid-number"
                }
                else -> return null to "unknown-selector-key"
            }
        }
        if ((refX == null) != (refY == null)) return null to "invalid-selector"
        if (teamTag != null && (owner == null || body.count { it == ',' } != 1)) return null to "invalid-selector"
        val refPos = if (refX != null && refY != null) Position(refX, refY) else null
        return EntitySelector(
            worldId = worldId,
            inObject = inObject,
            owner = owner,
            typeId = typeId,
            tags = tags.toList(),
            sort = sort,
            limit = limit,
            referencePosition = refPos,
            filters = filters, tech = tech, enemy = enemy, ally = ally, teamTag = teamTag,
        ) to null
    }

    internal fun parseTargetSpecInternal(raw: String): Pair<TargetSpec?, String?> = parseTargetSpec(raw)

    private fun parseTargetSpec(raw: String): Pair<TargetSpec?, String?> {
        if (raw == "@e" || raw.startsWith("@e[")) {
            val (sel, err) = parseEntitySelector(raw)
            return if (sel != null) TargetSpec.Selector(sel) to null else null to (err ?: "invalid-selector")
        }
        if (!IDENTIFIER.matches(raw)) return null to "invalid-unit-id"
        return TargetSpec.UnitId(raw) to null
    }

    private fun parseLegacySpawnBatch(text: String, head: Token): WorldPrimitiveParseResult {
        val entries = mutableListOf<SandboxCommand.Deployment>()
        var offset = head.endExclusive
        for ((index, part) in text.substring(offset).split('|').withIndex()) {
            val alias = Regex("\\S+").find(part)
                ?: return WorldPrimitiveParseResult.Rejected("missing-deployment-entry", offset + 1, index)
            if (!SandboxCommands.validAlias(alias.value)) {
                return WorldPrimitiveParseResult.Rejected("invalid-alias", offset + alias.range.first + 1, index)
            }
            val args = part.substring(alias.range.last + 1)
            when (val spawn = SandboxCommands.parse("/spawn$args")) {
                is SandboxParseResult.Rejected -> {
                    return WorldPrimitiveParseResult.Rejected(
                        spawn.code,
                        offset + alias.range.last + spawn.position - 5,
                        index,
                    )
                }
                is SandboxParseResult.Parsed -> {
                    val parsed = spawn.command as? SandboxCommand.Spawn
                        ?: return WorldPrimitiveParseResult.Rejected("invalid-spawn-entry", offset + 1, index)
                    entries += SandboxCommand.Deployment(alias.value, parsed)
                }
            }
            offset += part.length + 1
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.SpawnBatch(SandboxCommand.SpawnBatch(entries)))
    }

    private fun parseCredits(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        if (tokens.size < 3) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 3) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[3].startIndex + 1)
        val owner = tokens[1].text
        if (!IDENTIFIER.matches(owner)) return WorldPrimitiveParseResult.Rejected("invalid-owner-id", tokens[1].startIndex + 1)
        val amount = tokens[2].text
        if (amount.startsWith("set=")) {
            val balance = amount.substringAfter('=').toLongOrNull()?.takeIf { it >= 0 }
                ?: return WorldPrimitiveParseResult.Rejected("invalid-balance", tokens[2].startIndex + 1)
            return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Credits(owner, balance, absolute = true))
        }
        if (!SIGNED_INTEGER.matches(amount)) {
            return WorldPrimitiveParseResult.Rejected("invalid-signed-integer", tokens[2].startIndex + 1)
        }
        val parsed = amount.toLongOrNull()
            ?: return WorldPrimitiveParseResult.Rejected("amount-out-of-range", tokens[2].startIndex + 1)
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Credits(owner, parsed))
    }

    private fun parseSpawn(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        fun reject(code: String, pos: Int) = WorldPrimitiveParseResult.Rejected(code, pos)
        fun at(index: Int) = tokens[index].startIndex + 1
        if (tokens.size < 4) return reject("missing-argument", text.length + 1)
        val typeId = tokens[1].text
        if (!IDENTIFIER.matches(typeId)) return reject("invalid-type-id", at(1))

        val placement: SpawnPlacement
        val ownerIndex: Int
        val locToken = tokens[2].text
        if (locToken.startsWith('@')) {
            val ref = parseObjectRef(locToken, requireAtPrefix = true) ?: return reject("invalid-object-ref", at(2))
            placement = SpawnPlacement.RegionObject(ref)
            ownerIndex = 3
        } else {
            val firstNum = parseFiniteDouble(locToken)
            if (firstNum != null) {
                if (tokens.size < 5) return reject("missing-argument", text.length + 1)
                val y = parseFiniteDouble(tokens[3].text) ?: return reject("invalid-number", at(3))
                placement = SpawnPlacement.Coordinates(null, Position(firstNum, y))
                ownerIndex = 4
            } else {
                // `<world> <x> <y> <owner>` vs invalid x number (keep legacy error `invalid-number` when < 6 tokens).
                if (tokens.size >= 6 && OBJECT_NAME.matches(locToken) &&
                    parseFiniteDouble(tokens[3].text) != null && parseFiniteDouble(tokens[4].text) != null
                ) {
                    val x = checkNotNull(parseFiniteDouble(tokens[3].text))
                    val y = checkNotNull(parseFiniteDouble(tokens[4].text))
                    placement = SpawnPlacement.Coordinates(locToken, Position(x, y))
                    ownerIndex = 5
                } else {
                    if (tokens.size < 5) return reject("missing-argument", text.length + 1)
                    return reject("invalid-number", at(2))
                }
            }
        }
        if (tokens.size <= ownerIndex) return reject("missing-argument", text.length + 1)
        val rawOwner = tokens[ownerIndex].text
        if (!isValidOwnerToken(rawOwner)) return reject("invalid-owner-id", at(ownerIndex))
        val owner = NeutralSeats.normalizeOwnerId(rawOwner)

        var heading = 0.0
        var height = 0.0
        var state = SandboxInitialState.READY
        var hpRatio: Double? = null
        val tags = ArrayList<String>()
        var neutralGroup: String? = null
        val stats = linkedMapOf<String,String>()
        val seen = HashSet<String>()
        for (index in (ownerIndex + 1) until tokens.size) {
            val option = tokens[index].text
            val eq = option.indexOf('=')
            val key = if (eq >= 0) option.substring(0, eq) else option
            val value = if (eq >= 0) option.substring(eq + 1) else ""
            if (key != "tag" && !seen.add(key)) return reject("duplicate-field", at(index))
            when (key) {
                "height" -> height = parseFiniteDouble(value) ?: return reject("invalid-number", at(index))
                "heading" -> heading = parseFiniteDouble(value) ?: return reject("invalid-number", at(index))
                "state" -> state = when (value) {
                    "ready" -> SandboxInitialState.READY
                    "damaged" -> SandboxInitialState.DAMAGED
                    else -> return reject("invalid-state", at(index))
                }
                "hp_ratio" -> {
                    val ratio = parseFiniteDouble(value) ?: return reject("invalid-number", at(index))
                    if (ratio <= 0.0 || ratio > 1.0) return reject("invalid-hp-ratio", at(index))
                    hpRatio = ratio
                }
                "tag" -> {
                    if (value.isEmpty()) return reject("invalid-tag", at(index))
                    for (t in value.split(',')) {
                        if (t.isEmpty() || !TAG_NAME.matches(t)) return reject("invalid-tag", at(index))
                        if (t !in tags) tags.add(t)
                    }
                }
                "neutral_group" -> {
                    if (value.isEmpty() || !TAG_NAME.matches(value)) return reject("invalid-neutral-group", at(index))
                    neutralGroup = value
                }
                else -> {
                    stats[key] = value
                    if (!UnitModifiers.valid("stat", stats)) return reject("unknown-field", at(index))
                }
            }
        }
        return WorldPrimitiveParseResult.Parsed(
            WorldPrimitiveCommand.Spawn(
                typeId = typeId,
                placement = placement,
                ownerPlayerId = owner,
                heading = heading, height = height,
                state = state,
                hpRatio = hpRatio,
                tags = tags.toList(),
                neutralGroup = neutralGroup, stats = stats.toMap(),
            ),
        )
    }

    private fun parseSingleTarget(
        text: String,
        tokens: List<Token>,
        build: (TargetSpec) -> WorldPrimitiveCommand,
    ): WorldPrimitiveParseResult {
        if (tokens.size < 2) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 2) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[2].startIndex + 1)
        val (target, err) = parseTargetSpec(tokens[1].text)
        if (target == null) return WorldPrimitiveParseResult.Rejected(err ?: "invalid-unit-id", tokens[1].startIndex + 1)
        return WorldPrimitiveParseResult.Parsed(build(target))
    }

    private fun parseDamage(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        if (tokens.size < 3) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 4) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[4].startIndex + 1)
        val (target, err) = parseTargetSpec(tokens[1].text)
        if (target == null) return WorldPrimitiveParseResult.Rejected(err ?: "invalid-unit-id", tokens[1].startIndex + 1)
        val amount = parseFiniteDouble(tokens[2].text)?.takeIf { it >= 0.0 }
            ?: return WorldPrimitiveParseResult.Rejected("invalid-number", tokens[2].startIndex + 1)
        var sourceOwner: String? = null
        if (tokens.size == 4) {
            val opt = tokens[3].text
            if (!opt.startsWith("source=")) {
                return WorldPrimitiveParseResult.Rejected("unknown-field", tokens[3].startIndex + 1)
            }
            val raw = opt.substringAfter('=')
            if (!isValidOwnerToken(raw)) {
                return WorldPrimitiveParseResult.Rejected("invalid-owner-id", tokens[3].startIndex + 1)
            }
            sourceOwner = NeutralSeats.normalizeOwnerId(raw)
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Damage(target, amount, sourceOwner))
    }

    private fun parseHeal(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        if (tokens.size < 3) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 3) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[3].startIndex + 1)
        val (target, err) = parseTargetSpec(tokens[1].text)
        if (target == null) return WorldPrimitiveParseResult.Rejected(err ?: "invalid-unit-id", tokens[1].startIndex + 1)
        val amount = parseFiniteDouble(tokens[2].text)?.takeIf { it >= 0.0 }
            ?: return WorldPrimitiveParseResult.Rejected("invalid-number", tokens[2].startIndex + 1)
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Heal(target, amount))
    }

    private fun parseHealth(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        if (tokens.size < 3) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 3) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[3].startIndex + 1)
        val (target, err) = parseTargetSpec(tokens[1].text)
        if (target == null) return WorldPrimitiveParseResult.Rejected(err ?: "invalid-unit-id", tokens[1].startIndex + 1)
        val rawAmount = tokens[2].text
        val amount = rawAmount.takeIf(SIGNED_DECIMAL::matches)?.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: return WorldPrimitiveParseResult.Rejected("invalid-signed-number", tokens[2].startIndex + 1)
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Health(target, amount))
    }

    private fun parseOwner(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        if (tokens.size < 3) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 3) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[3].startIndex + 1)
        val (target, err) = parseTargetSpec(tokens[1].text)
        if (target == null) return WorldPrimitiveParseResult.Rejected(err ?: "invalid-unit-id", tokens[1].startIndex + 1)
        val rawOwner = tokens[2].text
        if (!isValidOwnerToken(rawOwner)) {
            return WorldPrimitiveParseResult.Rejected("invalid-owner-id", tokens[2].startIndex + 1)
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Owner(target, NeutralSeats.normalizeOwnerId(rawOwner)))
    }

    private fun parseTag(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        if (tokens.size < 4) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 4) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[4].startIndex + 1)
        val add = when (tokens[1].text.lowercase()) {
            "add" -> true
            "remove" -> false
            else -> return WorldPrimitiveParseResult.Rejected("invalid-tag-operation", tokens[1].startIndex + 1)
        }
        val tagName = tokens[3].text
        if (!TAG_NAME.matches(tagName)) {
            return WorldPrimitiveParseResult.Rejected("invalid-tag", tokens[3].startIndex + 1)
        }
        val raw = tokens[2].text
        if (raw.startsWith("player=")) {
            val player = raw.substringAfter('=')
            if (!IDENTIFIER.matches(player)) return WorldPrimitiveParseResult.Rejected("invalid-owner-id", tokens[2].startIndex + 1)
            return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.TeamTag(player, tagName.lowercase(), add))
        }
        val (target, err) = parseTargetSpec(raw)
        if (target == null) return WorldPrimitiveParseResult.Rejected(err ?: "invalid-unit-id", tokens[2].startIndex + 1)
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Tag(add, target, tagName))
    }

    private fun parseTeleport(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        fun reject(code: String, pos: Int) = WorldPrimitiveParseResult.Rejected(code, pos)
        fun at(index: Int) = tokens[index].startIndex + 1
        if (tokens.size < 3) return reject("missing-argument", text.length + 1)
        val rawSource = tokens[1].text
        val source: WorldPrimitiveCommand.TeleportSource = when {
            rawSource == "@e" || rawSource.startsWith("@e[") -> {
                val (sel, err) = parseEntitySelector(rawSource)
                if (sel == null) return reject(err ?: "invalid-selector", at(1))
                WorldPrimitiveCommand.TeleportSource.Selector(sel)
            }
            rawSource.startsWith('@') -> {
                val ref = parseObjectRef(rawSource, requireAtPrefix = true) ?: return reject("invalid-object-ref", at(1))
                WorldPrimitiveCommand.TeleportSource.RegionObject(ref)
            }
            else -> {
                if (!IDENTIFIER.matches(rawSource)) return reject("invalid-unit-id", at(1))
                WorldPrimitiveCommand.TeleportSource.UnitId(rawSource)
            }
        }
        val optionStart: Int
        val destination: WorldPrimitiveCommand.TeleportDestination
        val firstDst = tokens[2].text
        if (firstDst.startsWith('@')) {
            val ref = parseObjectRef(firstDst, requireAtPrefix = true) ?: return reject("invalid-object-ref", at(2))
            destination = WorldPrimitiveCommand.TeleportDestination.RegionObject(ref)
            optionStart = 3
        } else {
            val firstNum = parseFiniteDouble(firstDst)
            if (firstNum != null) {
                if (tokens.size < 4) return reject("missing-argument", text.length + 1)
                val y = parseFiniteDouble(tokens[3].text) ?: return reject("invalid-number", at(3))
                destination = WorldPrimitiveCommand.TeleportDestination.Coordinates(null, Position(firstNum, y))
                optionStart = 4
            } else {
                if (!OBJECT_NAME.matches(firstDst)) return reject("invalid-world-id", at(2))
                if (tokens.size < 5) return reject("missing-argument", text.length + 1)
                val x = parseFiniteDouble(tokens[3].text) ?: return reject("invalid-number", at(3))
                val y = parseFiniteDouble(tokens[4].text) ?: return reject("invalid-number", at(4))
                destination = WorldPrimitiveCommand.TeleportDestination.Coordinates(firstDst, Position(x, y))
                optionStart = 5
            }
        }
        var deadzoneTiles = SandboxCommands.DEFAULT_TP_DEADZONE_TILES
        val seen = HashSet<String>()
        for (index in optionStart until tokens.size) {
            val option = tokens[index].text
            val eq = option.indexOf('=')
            if (eq <= 0) return reject("unexpected-argument", at(index))
            val key = option.substring(0, eq)
            if (key != "deadzone") return reject("unknown-field", at(index))
            if (!seen.add(key)) return reject("duplicate-field", at(index))
            val value = parseFiniteDouble(option.substring(eq + 1)) ?: return reject("invalid-number", at(index))
            if (value < 0.0) return reject("invalid-deadzone", at(index))
            deadzoneTiles = value
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Teleport(source, destination, deadzoneTiles))
    }

    private fun parseZone(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        if (tokens.size < 3) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 3) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[3].startIndex + 1)
        val unlock = when (tokens[1].text.lowercase()) {
            "unlock" -> true
            "lock" -> false
            else -> return WorldPrimitiveParseResult.Rejected("invalid-zone-operation", tokens[1].startIndex + 1)
        }
        val ref = parseObjectRef(tokens[2].text, requireAtPrefix = false)
            ?: return WorldPrimitiveParseResult.Rejected("invalid-object-ref", tokens[2].startIndex + 1)
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Zone(unlock, ref))
    }

    private fun parseRule(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        if (tokens.size < 3) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        when (tokens[1].text.lowercase()) {
            "disableai", "disable_ai" -> return WorldPrimitiveParserAdvanced.parseRuleDisableAi(text, tokens)
            "forbid_build", "forbidbuild" -> return WorldPrimitiveParserAdvanced.parseRuleForbidBuild(text, tokens)
            "protect_remove" -> Unit
            else -> return WorldPrimitiveParseResult.Rejected("unknown-rule", tokens[1].startIndex + 1)
        }
        val add = when (tokens[2].text.lowercase()) {
            "add" -> true
            "clear" -> false
            else -> return WorldPrimitiveParseResult.Rejected("invalid-rule-operation", tokens[2].startIndex + 1)
        }
        var owner: String? = null
        var team: String? = null
        var typeId: String? = null
        var tag: String? = null
        val seen = HashSet<String>()
        for (index in 3 until tokens.size) {
            val opt = tokens[index].text
            val eq = opt.indexOf('=')
            if (eq <= 0) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[index].startIndex + 1)
            val key = opt.substring(0, eq)
            val value = opt.substring(eq + 1)
            if (value.isEmpty()) return WorldPrimitiveParseResult.Rejected("invalid-rule-value", tokens[index].startIndex + 1)
            if (!seen.add(key)) return WorldPrimitiveParseResult.Rejected("duplicate-field", tokens[index].startIndex + 1)
            when (key) {
                "owner" -> {
                    if (!isValidOwnerToken(value)) return WorldPrimitiveParseResult.Rejected("invalid-owner-id", tokens[index].startIndex + 1)
                    owner = NeutralSeats.normalizeOwnerId(value)
                }
                "team" -> {
                    if (!IDENTIFIER.matches(value)) return WorldPrimitiveParseResult.Rejected("invalid-team-id", tokens[index].startIndex + 1)
                    team = value
                }
                "type" -> {
                    if (!IDENTIFIER.matches(value)) return WorldPrimitiveParseResult.Rejected("invalid-type-id", tokens[index].startIndex + 1)
                    typeId = value
                }
                "tag" -> {
                    if (!TAG_NAME.matches(value)) return WorldPrimitiveParseResult.Rejected("invalid-tag", tokens[index].startIndex + 1)
                    tag = value
                }
                else -> return WorldPrimitiveParseResult.Rejected("unknown-field", tokens[index].startIndex + 1)
            }
        }
        val predicate = if (owner != null || team != null || typeId != null || tag != null) {
            RemoveProtectionPredicate(owner = owner, team = team, typeId = typeId, tag = tag)
        } else null
        if (add && predicate == null) {
            return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.ProtectRemove(add, predicate))
    }

    private fun parseTrigger(text: String, tokens: List<Token>): WorldPrimitiveParseResult {
        if (tokens.size < 2) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        val op = tokens[1].text.lowercase()
        if (op !in setOf("list", "fire", "enable", "disable")) {
            return WorldPrimitiveParseResult.Rejected("invalid-trigger-operation", tokens[1].startIndex + 1)
        }
        if (op == "list") {
            if (tokens.size > 2) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[2].startIndex + 1)
            return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.TriggerDebug("list", null))
        }
        if (tokens.size < 3) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 3) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[3].startIndex + 1)
        val triggerId = tokens[2].text
        if (!IDENTIFIER.matches(triggerId)) {
            return WorldPrimitiveParseResult.Rejected("invalid-trigger-id", tokens[2].startIndex + 1)
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.TriggerDebug(op, triggerId))
    }

    private fun tokenize(text: String): List<Token>? {
        val out = ArrayList<Token>()
        var i = 0
        val n = text.length
        while (i < n) {
            while (i < n && text[i].isWhitespace()) i++
            if (i >= n) break
            val start = i
            val prefix = if (text.startsWith("display_name=\"", i) || text.startsWith("label=\"", i) || text.startsWith("disabled_hint=\"", i)) {
                text.substring(i, text.indexOf('=', i) + 1)
            } else ""
            i += prefix.length
            if (text[i] == '"') {
                i++
                val sb = StringBuilder(prefix)
                var closed = false
                while (i < n) {
                    val c = text[i]
                    if (c == '\\' && i + 1 < n) {
                        val next = text[i + 1]
                        sb.append(
                            when (next) {
                                'n' -> '\n'
                                't' -> '\t'
                                '\\' -> '\\'
                                '"' -> '"'
                                else -> next
                            },
                        )
                        i += 2
                    } else if (c == '"') {
                        i++
                        closed = true
                        break
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                if (!closed) return null
                out.add(Token(sb.toString(), start, i, wasQuoted = prefix.isEmpty()))
                continue
            }
            var bracketDepth = 0
            while (i < n) {
                val c = text[i]
                if (c == '[') {
                    bracketDepth++
                } else if (c == ']' && bracketDepth > 0) {
                    bracketDepth--
                } else if (c.isWhitespace() && bracketDepth == 0) {
                    break
                }
                i++
            }
            if (bracketDepth != 0) return null
            out.add(Token(text.substring(start, i), start, i, wasQuoted = false))
        }
        return out
    }

    private fun parseFiniteDouble(value: String): Double? =
        value.toDoubleOrNull()?.takeIf { it.isFinite() }

    private fun isValidOwnerToken(value: String): Boolean =
        value == NeutralSeats.PASSIVE_ALIAS || value == NeutralSeats.HOSTILE_ALIAS || IDENTIFIER.matches(value)

    private val FILTERS = setOf(
        "building", "main", "base", "command", "complete", "builder", "idle", "empty", "resource", "air",
        "armed", "antiair", "queued", "unqueued",
    )
}
