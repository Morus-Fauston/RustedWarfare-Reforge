package com.rustedwarfare.reforge.core.sim.primitives

import com.rustedwarfare.reforge.core.sim.MatchMessageChannel
import com.rustedwarfare.reforge.core.sim.ObjectiveStatus
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.roundToInt

/**
 * Extended parsers for `ENG-P040-002` primitives (`order`, `ally`, `rule disableAi/forbid_build`,
 * `tile set`, `camera`, `msg`, `objective`, `outcome`), keeping [WorldPrimitiveParser] concise.
 */
internal object WorldPrimitiveParserAdvanced {
    private val IDENTIFIER = Regex("[A-Za-z0-9._:-]+")
    private val OBJECT_NAME = Regex("[A-Za-z0-9._-]+")

    fun parseOrder(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        fun reject(code: String, pos: Int) = WorldPrimitiveParseResult.Rejected(code, pos)
        fun at(index: Int) = tokens[index].startIndex + 1
        if (tokens.size < 3) return reject("missing-argument", text.length + 1)
        val (target, err) = WorldPrimitiveParser.parseTargetSpecInternal(tokens[1].text)
        if (target == null) return reject(err ?: "invalid-unit-id", at(1))

        val kind = when (tokens[2].text.lowercase()) {
            "move" -> OrderKind.MOVE
            "attack-move", "attack_move" -> OrderKind.ATTACK_MOVE
            "patrol" -> OrderKind.PATROL
            "guard" -> OrderKind.GUARD
            "stop" -> OrderKind.STOP
            else -> return reject("invalid-order-kind", at(2))
        }
        if (kind == OrderKind.STOP) {
            if (tokens.size > 3) return reject("unexpected-argument", at(3))
            return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Order(target, kind))
        }
        if (tokens.size < 4) return reject("missing-argument", text.length + 1)

        val dest: OrderTargetSpec
        val optStart: Int
        val tok3 = tokens[3].text
        if (tok3 == "@e" || tok3.startsWith("@e[")) {
            val (sel, sErr) = WorldPrimitiveParser.parseEntitySelector(tok3)
            if (sel == null) return reject(sErr ?: "invalid-selector", at(3))
            dest = OrderTargetSpec.UnitTarget(TargetSpec.Selector(sel))
            optStart = 4
        } else if (tok3.startsWith('@')) {
            val ref = WorldPrimitiveParser.parseObjectRef(tok3, requireAtPrefix = true)
                ?: return reject("invalid-object-ref", at(3))
            dest = OrderTargetSpec.AnchorObject(ref)
            optStart = 4
        } else {
            val firstNum = parseFiniteDouble(tok3)
            if (firstNum != null) {
                if (tokens.size < 5) return reject("missing-argument", text.length + 1)
                val y = parseFiniteDouble(tokens[4].text) ?: return reject("invalid-number", at(4))
                dest = OrderTargetSpec.Coordinates(null, Position(firstNum, y))
                optStart = 5
            } else if (tokens.size >= 6 && OBJECT_NAME.matches(tok3) &&
                parseFiniteDouble(tokens[4].text) != null && parseFiniteDouble(tokens[5].text) != null
            ) {
                val x = checkNotNull(parseFiniteDouble(tokens[4].text))
                val y = checkNotNull(parseFiniteDouble(tokens[5].text))
                dest = OrderTargetSpec.Coordinates(tok3, Position(x, y))
                optStart = 6
            } else if (kind == OrderKind.GUARD && IDENTIFIER.matches(tok3)) {
                dest = OrderTargetSpec.UnitTarget(TargetSpec.UnitId(tok3))
                optStart = 4
            } else {
                return reject("invalid-order-target", at(3))
            }
        }
        var append = false
        var cohort = false
        for (i in optStart until tokens.size) {
            val opt = tokens[i].text
            val eq = opt.indexOf('=')
            if (eq <= 0) return reject("unexpected-argument", at(i))
            val k = opt.substring(0, eq).lowercase()
            val v = opt.substring(eq + 1).lowercase()
            when (k) {
                "append" -> append = parseBooleanToken(v) ?: return reject("invalid-boolean", at(i))
                "cohort" -> cohort = parseBooleanToken(v) ?: return reject("invalid-boolean", at(i))
                else -> return reject("unknown-field", at(i))
            }
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Order(target, kind, dest, append, cohort))
    }

    fun parseAlly(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        if (tokens.size < 4) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 4) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[4].startIndex + 1)
        val a = tokens[1].text
        val b = tokens[2].text
        if (!IDENTIFIER.matches(a)) return WorldPrimitiveParseResult.Rejected("invalid-owner-id", tokens[1].startIndex + 1)
        if (!IDENTIFIER.matches(b)) return WorldPrimitiveParseResult.Rejected("invalid-owner-id", tokens[2].startIndex + 1)
        val allied = when (tokens[3].text.lowercase()) {
            "allied", "ally" -> true
            "hostile", "enemy" -> false
            else -> return WorldPrimitiveParseResult.Rejected("invalid-alliance-relation", tokens[3].startIndex + 1)
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Ally(a, b, allied))
    }

    fun parseRuleDisableAi(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        if (tokens.size < 4) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 4) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[4].startIndex + 1)
        val target = tokens[2].text
        if (target != "*" && !IDENTIFIER.matches(target)) {
            return WorldPrimitiveParseResult.Rejected("invalid-owner-id", tokens[2].startIndex + 1)
        }
        val disabled = parseBooleanToken(tokens[3].text.lowercase())
            ?: return WorldPrimitiveParseResult.Rejected("invalid-boolean", tokens[3].startIndex + 1)
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.RuleDisableAi(target, disabled))
    }

    fun parseRuleForbidBuild(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        if (tokens.size < 3) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        val op = when (tokens[2].text.lowercase()) {
            "add" -> ForbidBuildOperation.ADD
            "remove" -> ForbidBuildOperation.REMOVE
            "clear" -> ForbidBuildOperation.CLEAR
            else -> return WorldPrimitiveParseResult.Rejected("invalid-rule-operation", tokens[2].startIndex + 1)
        }
        var scopePlayer: String? = null
        var typeId: String? = null
        for (i in 3 until tokens.size) {
            val tok = tokens[i].text
            val eq = tok.indexOf('=')
            if (eq > 0) {
                val key = tok.substring(0, eq).lowercase()
                val value = tok.substring(eq + 1)
                when (key) {
                    "owner", "player" -> {
                        if (value != "*" && !IDENTIFIER.matches(value)) {
                            return WorldPrimitiveParseResult.Rejected("invalid-owner-id", tokens[i].startIndex + 1)
                        }
                        scopePlayer = value
                    }
                    "type" -> {
                        if (value != "*" && !IDENTIFIER.matches(value)) {
                            return WorldPrimitiveParseResult.Rejected("invalid-type-id", tokens[i].startIndex + 1)
                        }
                        typeId = value
                    }
                    else -> return WorldPrimitiveParseResult.Rejected("unknown-field", tokens[i].startIndex + 1)
                }
            } else {
                if (tok != "*" && !IDENTIFIER.matches(tok)) {
                    return WorldPrimitiveParseResult.Rejected("invalid-type-id", tokens[i].startIndex + 1)
                }
                if (typeId == null && (i == tokens.size - 1 || scopePlayer != null)) {
                    typeId = tok
                } else if (scopePlayer == null) {
                    scopePlayer = tok
                } else {
                    return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[i].startIndex + 1)
                }
            }
        }
        if (op != ForbidBuildOperation.CLEAR && (typeId == null || typeId == "*")) {
            return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.RuleForbidBuild(op, scopePlayer, typeId))
    }

    fun parseTile(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        fun reject(code: String, pos: Int) = WorldPrimitiveParseResult.Rejected(code, pos)
        fun at(index: Int) = tokens[index].startIndex + 1
        if (tokens.size < 4) return reject("missing-argument", text.length + 1)
        if (!tokens[1].text.equals("set", ignoreCase = true)) {
            return reject("invalid-tile-operation", at(1))
        }
        val target: TileSetTargetSpec
        val specStart: Int
        val loc = tokens[2].text
        if (loc.startsWith('@')) {
            val ref = WorldPrimitiveParser.parseObjectRef(loc, requireAtPrefix = true)
                ?: return reject("invalid-object-ref", at(2))
            target = TileSetTargetSpec.Region(ref)
            specStart = 3
        } else {
            val colon = loc.indexOf(':')
            if (colon > 0) {
                val wid = loc.substring(0, colon)
                val col = loc.substring(colon + 1).toIntOrNull() ?: return reject("invalid-number", at(2))
                if (!OBJECT_NAME.matches(wid)) return reject("invalid-world-id", at(2))
                if (tokens.size < 5) return reject("missing-argument", text.length + 1)
                val row = tokens[3].text.toIntOrNull() ?: return reject("invalid-number", at(3))
                target = TileSetTargetSpec.Cell(wid, col, row)
                specStart = 4
            } else {
                val col = loc.toIntOrNull() ?: return reject("invalid-number", at(2))
                if (tokens.size < 5) return reject("missing-argument", text.length + 1)
                val row = tokens[3].text.toIntOrNull() ?: return reject("invalid-number", at(3))
                target = TileSetTargetSpec.Cell(null, col, row)
                specStart = 4
            }
        }
        if (specStart >= tokens.size) return reject("missing-argument", text.length + 1)

        var ground: TileLayerValueSpec? = null
        var details: TileLayerValueSpec? = null
        var details2: TileLayerValueSpec? = null
        var items: TileLayerValueSpec? = null
        var semantics: String? = null
        var conflict = TileSetConflictPolicy.REJECT
        val seen = HashSet<String>()

        for (i in specStart until tokens.size) {
            val tok = tokens[i].text
            val eq = tok.indexOf('=')
            if (eq < 0) {
                // Shorthand positional `<tileset>:<id|col,row>` or `clear` -> ground
                if (!seen.add("ground")) return reject("duplicate-field", at(i))
                ground = parseTileLayerValue(tok) ?: return reject("invalid-tile-spec", at(i))
                continue
            }
            val key = tok.substring(0, eq).lowercase()
            val value = tok.substring(eq + 1)
            if (value.isEmpty()) return reject("invalid-tile-spec", at(i))
            if (!seen.add(key)) return reject("duplicate-field", at(i))
            when (key) {
                "ground" -> ground = parseTileLayerValue(value) ?: return reject("invalid-tile-spec", at(i))
                "details", "ground_details" -> details = parseTileLayerValue(value) ?: return reject("invalid-tile-spec", at(i))
                "details2", "ground_details_2" -> details2 = parseTileLayerValue(value) ?: return reject("invalid-tile-spec", at(i))
                "items" -> items = parseTileLayerValue(value) ?: return reject("invalid-tile-spec", at(i))
                "semantics" -> {
                    if (com.rustedwarfare.reforge.core.content.TilesBinCodec.overrideSemanticsShort(value) == null) {
                        return reject("invalid-tile-semantics", at(i))
                    }
                    semantics = value.lowercase()
                }
                "on_conflict" -> conflict = when (value.lowercase()) {
                    "reject" -> TileSetConflictPolicy.REJECT
                    "push" -> TileSetConflictPolicy.PUSH
                    "destroy" -> TileSetConflictPolicy.DESTROY
                    else -> return reject("invalid-conflict-policy", at(i))
                }
                else -> return reject("unknown-field", at(i))
            }
        }
        if (ground == null && details == null && details2 == null && items == null && semantics == null) {
            return reject("empty-tile-spec", text.length + 1)
        }
        return WorldPrimitiveParseResult.Parsed(
            WorldPrimitiveCommand.TileSet(target, ground, details, details2, items, semantics, conflict),
        )
    }

    private fun parseTileLayerValue(raw: String): TileLayerValueSpec? {
        if (raw.equals("clear", ignoreCase = true)) return TileLayerValueSpec.Clear
        val colon = raw.indexOf(':')
        if (colon <= 0 || colon == raw.lastIndex) return null
        val tsName = raw.substring(0, colon)
        if (!OBJECT_NAME.matches(tsName)) return null
        val coord = raw.substring(colon + 1)
        val comma = coord.indexOf(',')
        return if (comma < 0) {
            val localId = coord.toIntOrNull()?.takeIf { it >= 0 } ?: return null
            TileLayerValueSpec.TileRef(tsName, localId = localId, col = null, row = null)
        } else {
            val col = coord.substring(0, comma).toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val row = coord.substring(comma + 1).toIntOrNull()?.takeIf { it >= 0 } ?: return null
            TileLayerValueSpec.TileRef(tsName, localId = null, col = col, row = row)
        }
    }

    fun parseCamera(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        fun reject(code: String, pos: Int) = WorldPrimitiveParseResult.Rejected(code, pos)
        fun at(index: Int) = tokens[index].startIndex + 1
        if (tokens.size < 3) return reject("missing-argument", text.length + 1)
        val kind = when (tokens[1].text.lowercase()) {
            "locate" -> CameraCommandKind.LOCATE
            "pan" -> CameraCommandKind.PAN
            "follow" -> CameraCommandKind.FOLLOW
            "activate" -> CameraCommandKind.ACTIVATE
            else -> return reject("invalid-camera-operation", at(1))
        }
        val target: CameraTargetSpec
        val optStart: Int
        val tok2 = tokens[2].text
        if (kind == CameraCommandKind.ACTIVATE) {
            val ref = WorldPrimitiveParser.parseObjectRef(tok2, requireAtPrefix = false)
                ?: return reject("invalid-object-ref", at(2))
            target = CameraTargetSpec.AnchorObject(ref)
            optStart = 3
        } else if (kind == CameraCommandKind.FOLLOW) {
            val (tSpec, err) = WorldPrimitiveParser.parseTargetSpecInternal(tok2)
            if (tSpec == null) return reject(err ?: "invalid-unit-id", at(2))
            target = CameraTargetSpec.UnitTarget(tSpec)
            optStart = 3
        } else if (tok2.startsWith('@')) {
            val ref = WorldPrimitiveParser.parseObjectRef(tok2, requireAtPrefix = true)
                ?: return reject("invalid-object-ref", at(2))
            target = CameraTargetSpec.AnchorObject(ref)
            optStart = 3
        } else {
            val colon = tok2.indexOf(':')
            if (colon > 0) {
                val wid = tok2.substring(0, colon)
                val x = parseFiniteDouble(tok2.substring(colon + 1)) ?: return reject("invalid-number", at(2))
                if (!OBJECT_NAME.matches(wid)) return reject("invalid-world-id", at(2))
                if (tokens.size < 4) return reject("missing-argument", text.length + 1)
                val y = parseFiniteDouble(tokens[3].text) ?: return reject("invalid-number", at(3))
                target = CameraTargetSpec.Coordinates(wid, Position(x, y))
                optStart = 4
            } else {
                val x = parseFiniteDouble(tok2)
                if (x != null) {
                    if (tokens.size < 4) return reject("missing-argument", text.length + 1)
                    val y = parseFiniteDouble(tokens[3].text) ?: return reject("invalid-number", at(3))
                    target = CameraTargetSpec.Coordinates(null, Position(x, y))
                    optStart = 4
                } else if (tokens.size >= 5 && OBJECT_NAME.matches(tok2) &&
                    parseFiniteDouble(tokens[3].text) != null && parseFiniteDouble(tokens[4].text) != null
                ) {
                    val wx = checkNotNull(parseFiniteDouble(tokens[3].text))
                    val wy = checkNotNull(parseFiniteDouble(tokens[4].text))
                    target = CameraTargetSpec.Coordinates(tok2, Position(wx, wy))
                    optStart = 5
                } else {
                    return reject("invalid-camera-target", at(2))
                }
            }
        }
        var durationTicks = 60
        var zoom: Double? = null
        var audience: AudienceSpec = AudienceSpec.All
        val seen = HashSet<String>()
        for (i in optStart until tokens.size) {
            val opt = tokens[i].text
            val eq = opt.indexOf('=')
            if (eq <= 0) return reject("unexpected-argument", at(i))
            val k = opt.substring(0, eq).lowercase()
            val v = opt.substring(eq + 1)
            if (!seen.add(k)) return reject("duplicate-field", at(i))
            when (k) {
                "duration", "ticks" -> durationTicks = parseDurationTicks(v) ?: return reject("invalid-duration", at(i))
                "zoom" -> zoom = parseFiniteDouble(v)?.takeIf { it > 0.0 } ?: return reject("invalid-zoom", at(i))
                "audience", "player" -> audience = parseAudience(v) ?: return reject("invalid-audience", at(i))
                else -> return reject("unknown-field", at(i))
            }
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Camera(kind, target, durationTicks, zoom, audience))
    }

    fun parseMessage(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        fun reject(code: String, pos: Int) = WorldPrimitiveParseResult.Rejected(code, pos)
        fun at(index: Int) = tokens[index].startIndex + 1
        if (tokens.size < 3) return reject("missing-argument", text.length + 1)
        val audience = parseAudience(tokens[1].text) ?: return reject("invalid-audience", at(1))
        var channel = MatchMessageChannel.FEED
        var durationTicks = 180
        val bodyParts = ArrayList<String>()
        for (i in 2 until tokens.size) {
            val tok = tokens[i]
            if (!tok.wasQuoted) {
                val eq = tok.text.indexOf('=')
                if (eq > 0) {
                    val k = tok.text.substring(0, eq).lowercase()
                    val v = tok.text.substring(eq + 1)
                    if (k == "channel") {
                        channel = when (v.lowercase()) {
                            "feed" -> MatchMessageChannel.FEED
                            "banner" -> MatchMessageChannel.BANNER
                            else -> return reject("invalid-message-channel", at(i))
                        }
                        continue
                    } else if (k == "duration") {
                        durationTicks = parseDurationTicks(v) ?: return reject("invalid-duration", at(i))
                        continue
                    }
                }
            }
            bodyParts.add(tok.text)
        }
        val body = bodyParts.joinToString(" ").trim()
        if (body.isEmpty()) return reject("missing-argument", text.length + 1)
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Message(audience, body, channel, durationTicks))
    }

    fun parseObjective(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        fun reject(code: String, pos: Int) = WorldPrimitiveParseResult.Rejected(code, pos)
        fun at(index: Int) = tokens[index].startIndex + 1
        if (tokens.size < 3) return reject("missing-argument", text.length + 1)
        return when (tokens[1].text.lowercase()) {
            "clear" -> {
                if (tokens.size > 3) return reject("unexpected-argument", at(3))
                val id = tokens[2].text
                if (id != "*" && !IDENTIFIER.matches(id)) return reject("invalid-objective-id", at(2))
                WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Objective(clear = true, id = id))
            }
            "set" -> {
                if (tokens.size < 5) return reject("missing-argument", text.length + 1)
                val id = tokens[2].text
                if (!IDENTIFIER.matches(id)) return reject("invalid-objective-id", at(2))
                val status = when (tokens[3].text.lowercase()) {
                    "active" -> ObjectiveStatus.ACTIVE
                    "completed", "done" -> ObjectiveStatus.COMPLETED
                    "failed", "fail" -> ObjectiveStatus.FAILED
                    else -> return reject("invalid-objective-status", at(3))
                }
                val body = tokens.subList(4, tokens.size).joinToString(" ") { it.text }.trim()
                if (body.isEmpty()) return reject("missing-argument", text.length + 1)
                WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Objective(clear = false, id = id, status = status, text = body))
            }
            else -> reject("invalid-objective-operation", at(1))
        }
    }

    fun parseOutcome(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        if (tokens.size < 2) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        val kind = when (tokens[1].text.lowercase()) {
            "victory", "win" -> OutcomeDirectiveKind.VICTORY
            "defeat", "lose" -> OutcomeDirectiveKind.DEFEAT
            "draw" -> OutcomeDirectiveKind.DRAW
            else -> return WorldPrimitiveParseResult.Rejected("invalid-outcome-kind", tokens[1].startIndex + 1)
        }
        if (kind == OutcomeDirectiveKind.DRAW) {
            if (tokens.size > 2) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[2].startIndex + 1)
            return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Outcome(kind, null))
        }
        if (tokens.size < 3) return WorldPrimitiveParseResult.Rejected("missing-argument", text.length + 1)
        if (tokens.size > 3) return WorldPrimitiveParseResult.Rejected("unexpected-argument", tokens[3].startIndex + 1)
        val target = tokens[2].text
        if (!IDENTIFIER.matches(target)) {
            return WorldPrimitiveParseResult.Rejected("invalid-owner-id", tokens[2].startIndex + 1)
        }
        return WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.Outcome(kind, target))
    }

    fun parseText(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        fun reject(code: String, pos: Int) = WorldPrimitiveParseResult.Rejected(code, pos)
        fun at(index: Int) = tokens[index].startIndex + 1
        if (tokens.size < 4) return reject("missing-argument", text.length + 1)
        return when (tokens[1].text.lowercase()) {
            "world" -> parseWorldText(text, tokens)
            "screen" -> parseScreenText(text, tokens)
            else -> reject("invalid-text-mode", at(1))
        }
    }

    private fun parseWorldText(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        fun reject(code: String, pos: Int) = WorldPrimitiveParseResult.Rejected(code, pos)
        fun at(index: Int) = tokens[index].startIndex + 1
        return when (tokens[2].text.lowercase()) {
            "clear" -> {
                if (tokens.size < 4) return reject("missing-argument", text.length + 1)
                val id = tokens[3].text
                if (id != "*" && !IDENTIFIER.matches(id)) return reject("invalid-text-id", at(3))
                var worldId: String? = null
                if (tokens.size == 5) {
                    val opt = tokens[4].text
                    if (opt.startsWith("world=", ignoreCase = true)) {
                        val w = opt.substring(6)
                        if (!OBJECT_NAME.matches(w)) return reject("invalid-sub-world", at(4))
                        worldId = w
                    } else if (OBJECT_NAME.matches(opt)) {
                        worldId = opt
                    } else {
                        return reject("unexpected-argument", at(4))
                    }
                } else if (tokens.size > 5) {
                    return reject("unexpected-argument", at(5))
                }
                WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.WorldTextClear(id, worldId))
            }
            "set" -> {
                if (tokens.size < 6) return reject("missing-argument", text.length + 1)
                val id = tokens[3].text
                if (!IDENTIFIER.matches(id)) return reject("invalid-text-id", at(3))
                val locTok = tokens[4].text
                val target: WorldTextTargetSpec
                val bodyStart: Int
                if (locTok.startsWith('@')) {
                    val ref = WorldPrimitiveParser.parseObjectRef(locTok, requireAtPrefix = true)
                        ?: return reject("invalid-object-ref", at(4))
                    target = WorldTextTargetSpec.AnchorObject(ref)
                    bodyStart = 5
                } else {
                    val firstNum = parseFiniteDouble(locTok)
                    if (firstNum != null) {
                        if (tokens.size < 7) return reject("missing-argument", text.length + 1)
                        val y = parseFiniteDouble(tokens[5].text) ?: return reject("invalid-number", at(5))
                        target = WorldTextTargetSpec.Coordinates(null, Position(firstNum, y))
                        bodyStart = 6
                    } else if (tokens.size >= 8 && OBJECT_NAME.matches(locTok) &&
                        parseFiniteDouble(tokens[5].text) != null && parseFiniteDouble(tokens[6].text) != null
                    ) {
                        val wx = checkNotNull(parseFiniteDouble(tokens[5].text))
                        val wy = checkNotNull(parseFiniteDouble(tokens[6].text))
                        target = WorldTextTargetSpec.Coordinates(locTok, Position(wx, wy))
                        bodyStart = 7
                    } else {
                        return reject("invalid-text-target", at(4))
                    }
                }
                var visibility = com.rustedwarfare.reforge.core.sim.text.WorldTextVisibility.FOG
                var colorSpec: String? = null
                var scale = 1.0
                var offsetY = 0.0
                val bodyParts = ArrayList<String>()
                for (i in bodyStart until tokens.size) {
                    val tok = tokens[i]
                    if (!tok.wasQuoted) {
                        val eq = tok.text.indexOf('=')
                        if (eq > 0) {
                            val k = tok.text.substring(0, eq).lowercase()
                            val v = tok.text.substring(eq + 1)
                            when (k) {
                                "visibility" -> {
                                    visibility = com.rustedwarfare.reforge.core.sim.text.WorldTextVisibility.fromWireName(v)
                                        ?: return reject("invalid-text-visibility", at(i))
                                    continue
                                }
                                "color" -> {
                                    if (com.rustedwarfare.reforge.core.sim.text.RichTextParser.parseColorSpec(v) == null) {
                                        return reject("invalid-text-color", at(i))
                                    }
                                    colorSpec = v
                                    continue
                                }
                                "scale" -> {
                                    scale = parseFiniteDouble(v)?.takeIf { it > 0.0 }
                                        ?: return reject("invalid-text-scale", at(i))
                                    continue
                                }
                                "offsety", "offset_y" -> {
                                    offsetY = parseFiniteDouble(v) ?: return reject("invalid-number", at(i))
                                    continue
                                }
                            }
                        }
                    }
                    bodyParts.add(if (tok.wasQuoted) tok.text else unescapeNewlines(tok.text))
                }
                val body = bodyParts.joinToString(" ").trim()
                if (body.isEmpty()) return reject("missing-argument", text.length + 1)
                WorldPrimitiveParseResult.Parsed(
                    WorldPrimitiveCommand.WorldTextSet(
                        id = id,
                        target = target,
                        text = body,
                        visibility = visibility,
                        colorSpec = colorSpec,
                        scale = scale,
                        offsetY = offsetY,
                    ),
                )
            }
            else -> reject("invalid-text-operation", at(2))
        }
    }

    private fun parseScreenText(text: String, tokens: List<WorldPrimitiveParser.Token>): WorldPrimitiveParseResult {
        fun reject(code: String, pos: Int) = WorldPrimitiveParseResult.Rejected(code, pos)
        fun at(index: Int) = tokens[index].startIndex + 1
        return when (tokens[2].text.lowercase()) {
            "clear" -> {
                if (tokens.size < 4) return reject("missing-argument", text.length + 1)
                if (tokens.size > 4) return reject("unexpected-argument", at(4))
                val id = tokens[3].text
                if (id != "*" && !IDENTIFIER.matches(id)) return reject("invalid-text-id", at(3))
                WorldPrimitiveParseResult.Parsed(WorldPrimitiveCommand.ScreenTextClear(id))
            }
            "set" -> {
                if (tokens.size < 6) return reject("missing-argument", text.length + 1)
                val id = tokens[3].text
                if (!IDENTIFIER.matches(id)) return reject("invalid-text-id", at(3))
                val anchor = com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor.fromWireName(tokens[4].text)
                    ?: return reject("invalid-text-anchor", at(4))
                var audience: AudienceSpec = AudienceSpec.All
                var colorSpec: String? = null
                var priority = 0
                val bodyParts = ArrayList<String>()
                for (i in 5 until tokens.size) {
                    val tok = tokens[i]
                    if (!tok.wasQuoted) {
                        val eq = tok.text.indexOf('=')
                        if (eq > 0) {
                            val k = tok.text.substring(0, eq).lowercase()
                            val v = tok.text.substring(eq + 1)
                            when (k) {
                                "audience" -> {
                                    audience = parseAudience(v) ?: return reject("invalid-audience", at(i))
                                    continue
                                }
                                "color" -> {
                                    if (com.rustedwarfare.reforge.core.sim.text.RichTextParser.parseColorSpec(v) == null) {
                                        return reject("invalid-text-color", at(i))
                                    }
                                    colorSpec = v
                                    continue
                                }
                                "priority" -> {
                                    priority = v.toIntOrNull() ?: return reject("invalid-number", at(i))
                                    continue
                                }
                            }
                        }
                    }
                    bodyParts.add(if (tok.wasQuoted) tok.text else unescapeNewlines(tok.text))
                }
                val body = bodyParts.joinToString(" ").trim()
                if (body.isEmpty()) return reject("missing-argument", text.length + 1)
                WorldPrimitiveParseResult.Parsed(
                    WorldPrimitiveCommand.ScreenTextSet(
                        id = id,
                        anchor = anchor,
                        text = body,
                        audience = audience,
                        colorSpec = colorSpec,
                        priority = priority,
                    ),
                )
            }
            else -> reject("invalid-text-operation", at(2))
        }
    }

    private fun unescapeNewlines(raw: String): String =
        if ("\\n" in raw) raw.replace("\\n", "\n") else raw

    fun parseAudience(raw: String): AudienceSpec? {
        val t = raw.trim()
        if (t.equals("all", ignoreCase = true) || t == "*") return AudienceSpec.All
        if (t.startsWith("team:", ignoreCase = true)) {
            val team = t.substring(5).trim()
            return if (team.isNotEmpty() && IDENTIFIER.matches(team)) AudienceSpec.Team(team) else null
        }
        if (t.startsWith("player:", ignoreCase = true)) {
            val pid = t.substring(7).trim()
            return if (pid.isNotEmpty() && IDENTIFIER.matches(pid)) AudienceSpec.PlayerId(pid) else null
        }
        return if (IDENTIFIER.matches(t)) AudienceSpec.PlayerId(t) else null
    }

    fun parseDurationTicks(raw: String): Int? {
        val s = raw.trim().lowercase()
        if (s.isEmpty()) return null
        return when {
            s.endsWith("t") -> s.dropLast(1).toIntOrNull()?.takeIf { it > 0 }
            s.endsWith("s") -> {
                val secs = s.dropLast(1).toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return null
                (secs * 60.0).roundToInt().coerceAtLeast(1)
            }
            else -> s.toIntOrNull()?.takeIf { it > 0 }
        }
    }

    private fun parseFiniteDouble(value: String): Double? =
        value.toDoubleOrNull()?.takeIf { it.isFinite() }

    private fun parseBooleanToken(value: String): Boolean? = when (value) {
        "true", "1", "yes", "on" -> true
        "false", "0", "no", "off" -> false
        else -> null
    }
}
