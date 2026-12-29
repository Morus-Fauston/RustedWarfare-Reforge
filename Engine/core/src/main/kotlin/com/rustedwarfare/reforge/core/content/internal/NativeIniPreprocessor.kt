package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path

/** Native INI lexical rules. Inheritance and expression resolution stay in UnitSourceReader. */
internal class NativeIniPreprocessor(private val session: ContentPackReadSession) {
    private val prose = Regex("""[\u3400-\u9fff\s，。！？、]+""")
    private val numbered = Regex("""(canBuild|action|builtFrom)_(\d+)_(.+)""")
    private val lang = Regex("""(text|description|displayName|displayNameShort|displayText|displayDescription|isLocked(?:Alt2?)?Message|cannotPlaceMessage)_([a-zA-Z]{2,3}(?:_[a-zA-Z]{2})?)""")
    private val namespaces = mutableSetOf<Pair<Path, String>>()
    private val positions = mutableMapOf<Triple<Path, String, String>, Int>()

    /** Only decides whether the file has a standalone entry. A copyFrom consumer
     * always goes through the complete parser, including errors in the template. */
    fun lineOf(path: Path, section: String, key: String) = positions[Triple(path,section,key)] ?: 1

    fun explicitlyAbstract(path: Path, text: String): Boolean {
        if ("\"\"\"" in text) return read(path, text).sections["core"]?.get("dont_load").equals("true", true)
        var core = false
        var abstract = false
        for (raw in text.removePrefix("\uFEFF").lineSequence()) {
            val line = raw.trim()
            if (line.startsWith('[')) core = line.endsWith(']') && line.drop(1).dropLast(1).trim() == "core"
            if (core && line.startsWith("dont_load")) {
                val separator = line.indexOfAny(charArrayOf(':', '='))
                if (separator > 0 && line.take(separator).trim() == "dont_load")
                    abstract = line.substring(separator + 1).trim().equals("true", true)
            }
        }
        return abstract
    }

    private val documents = mutableMapOf<Path, UnitSourceReader.Input>()

    fun read(path: Path, text: String): UnitSourceReader.Input = documents.getOrPut(path) { parse(path, text) }

    private fun parse(path: Path, text: String): UnitSourceReader.Input {
        val sections = linkedMapOf<String, MutableMap<String, String>>()
        val comments = mutableSetOf<String>()
        var section = ""
        fun warn(key: String, line: Int, reason: String) = session.degrade(path, section, key, line, reason)
        fun bad(line: Int): Nothing = reject(ContentErrorCode.MALFORMED_SYNTAX, path, section, reason = "Invalid INI at line $line")
        val lines = text.removePrefix("\uFEFF").lineSequence().iterator()
        var index = 0
        while (lines.hasNext()) {
            val line = lines.next().trim()
            index++
            if (line.isBlank() || line.startsWith('#') || line.startsWith("//") || line.startsWith("---")) continue
            if (line == "\"\"\"") {
                val start = index
                do {
                    if (!lines.hasNext()) bad(start)
                    index++
                } while (!lines.next().trimEnd().endsWith("\"\"\""))
                warn("-",start,"Standalone multiline comment")
                continue
            }
            if (line.startsWith('[')) {
                if (!line.endsWith(']') || line.count { it == '[' || it == ']' } != 2) bad(index)
                section = line.drop(1).dropLast(1).trim()
                if (section.isBlank()) bad(index)
                if (sections.putIfAbsent(section, linkedMapOf()) != null) warn("-", index, "Repeated section merged")
                continue
            }
            val pos = line.indexOfAny(charArrayOf(':', '=', '：'))
            if (pos > 0 && line[pos] == '：') warn(line.take(pos).trim(),index,"Fullwidth field separator")
            if (section.startsWith("comment_")) {
                comments += section
                warn(if (pos > 0) line.take(pos).trim() else "-", index, "Editor comment")
                continue
            }
            if (pos < 0 && section.isNotEmpty() && prose.matches(line)) {
                val notes = lines.asSequence().map { it.trim() }.filter { it.isNotEmpty() }
                var count = 0
                for (note in notes) {
                    if (!prose.matches(note)) bad(index)
                    count++
                }
                if (count == 0) bad(index)
                warn("-", index, "Unkeyed trailing prose outside INI assignments")
                break
            }
            if (section.isEmpty() && pos > 0 && line.take(pos).trim() == "copyFrom") section = "core"
            if (pos <= 0 || section.isEmpty()) bad(index)
            val raw = line.take(pos).trim()
            var value = line.substring(pos + 1).trim()
            val start = index
            if (value.startsWith("\"\"\"")) {
                val block = StringBuilder(value.substring(3))
                while (!block.endsWith("\"\"\"")) {
                    if (!lines.hasNext()) bad(start)
                    block.append('\n').append(lines.next().trimEnd())
                    index++
                }
                value = block.dropLast(3).toString().trim()
            }
            val match = if (section == "core") numbered.matchEntire(raw) else null
            val group = when {
                raw.startsWith("@global ") -> "@globals"
                match != null -> match.groupValues[1] + "_" + match.groupValues[2]
                else -> section
            }
            if (group == "@globals") namespaces += path to section
            val key = when {
                group == "@globals" -> "@define " + raw.substringAfter(' ').trim()
                match != null -> match.groupValues[3]
                raw == "copyFrom" && group != "core" -> "@copyFromSection"
                else -> raw
            }
            if (key.isEmpty() || key == "@copyFrom_skipThisSection" && value !in setOf("true", "false")) bad(start)
            if (key == "@copyFromSection" && group.startsWith("turret_")) {
                val prior = sections[group]?.get(key)
                if (prior != null) value = if (raw == "copyFrom") "$value,$prior" else "$prior,$value"
            }
            if (sections.getOrPut(group) { linkedMapOf() }.put(key, value) != null) warn(raw, start, "Repeated field replaced")
            positions[Triple(path, group, key)] = start
        }
        for ((name, row) in sections) {
            if (name.startsWith("comment_") && name !in comments)
                session.degrade(path, name, "-", 1, "Editor comment")
            for ((key, value) in row.toMap()) {
                val locale = lang.matchEntire(key)?.groupValues ?: continue
                if (locale[2] == "en") row[locale[1]] = value
            }
        }
        sections.keys.removeIf { it.startsWith("comment_") }
        val rawParents = sections["core"]?.remove("copyFrom")
        if (rawParents?.endsWith(',') == true)
            session.degrade(path, "core", "copyFrom", positions[Triple(path, "core", "copyFrom")] ?: 1,
                "Trailing separator in parent list")
        val parents = rawParents?.removeSuffix(",")?.split(',')?.map(String::trim).orEmpty()
        return UnitSourceReader.Input(sections, parents)
    }

    val unrecognized = mutableListOf<ContentError>()

    fun filter(path: Path, data: UnitSourceReader.EffectiveSections, known: (String) -> Boolean,
        accepts: (String, String) -> Boolean, optional: (String, String, String) -> Boolean) {
        unrecognized.clear()
        val rows = data.values
        val templates = rows.values.flatMap { it["@copyFromSection"].orEmpty().split(',').map(String::trim) }.toSet()
        for ((section, row) in rows.toMap()) {
            if (section == "@globals" || section.startsWith("template_") || section.startsWith("builtFrom_")) continue
            if (!known(section)) {
                if (section in templates || row.keys.all { it.startsWith("@define ") } && row.isNotEmpty() ||
                    row.isEmpty() && (path to section in namespaces || namespaces.any { it.second == section })) continue
                reject(ContentErrorCode.UNSUPPORTED_FIELD, path, section, reason = "Unsupported unit section")
            }
            for ((key, value) in row.toMap()) {
                if (value == "IGNORE" && accepts(section,key)) {
                    row.remove(key)
                    continue
                }
                if (value.isBlank() && key in setOf("spawnUnits","produceUnits","unitsSpawnedOnDeath") && accepts(section,key)) {
                    row.remove(key)
                    continue
                }
                if (CustomResourceReader.symbol(key) || key == "@copyFromSection") {
                    row.remove(key)
                    continue
                }
                if (key == "@copyFrom_skipThisSection" || section == "core" && key == "dont_load") continue
                if (section == "core" && key == "strictLevel" && value in setOf("0","1")) {
                    row.remove(key)
                    session.degrade(path,section,key,1,"Source lint setting does not override gameplay validation")
                    continue
                }
                if (section.substringBefore('_') in setOf("action","hiddenAction") &&
                    key in setOf("isLockedMessage","isLockedAltMessage","isLockedAlt2Message") && key.removeSuffix("Message") !in row) {
                    session.degrade(path,section,key,1,"Unused lock description without a condition")
                    row.remove(key)
                    continue
                }
                if (key == "iconImage" && section.substringBefore('_') in setOf("action", "hiddenAction")) continue
                if (accepts(section, key) && !hint(section, key)) continue
                val source = data.origins[section to key]?.path ?: path
                if (!optional(section, key, value) && !cosmetic(section, key)) {
                    if (unrecognized.size < 32) unrecognized += ContentError(ContentErrorCode.UNSUPPORTED_FIELD,
                        source.toString(), section, key, reason = "Unsupported unit field")
                    continue
                }
                session.degrade(source, section, key, positions[Triple(source, section, key)] ?: 1, "Optional presentation or AI metadata")
                row.remove(key)
            }
        }
        unrecognized.firstOrNull()?.let { throw ContentReadException(it) }
    }

    private fun hint(section: String, key: String) = section == "ai" || key.startsWith("ai_") ||
        key.startsWith("recommendedInEachBase") || key == "useAsBuilder" ||
        section.substringBefore('_') in setOf("action","hiddenAction") && key in actionFormatting

    private fun cosmetic(section: String, key: String): Boolean {
        if (key.startsWith('@') || key in typedHints || key.startsWith("damage", true)) return false
        if (section == "graphics" || section.substringBefore('_') in visual) return true
        val hints = when (section.substringBefore('_')) {
            "attack" -> key == "showRangeUIGuide"
            "turret" -> key in turretHints
            "attachment" -> key in attachmentHints
            "projectile" -> key in shotHints
            "core" -> key in unitHints
            "action", "hiddenAction" -> key in actionHints || key in messageKeys || key.matches(localMessage)
            "resource", "global" -> key in resourceHints || key.substringBefore('_') in resourceHints
            "movement" -> key in setOf("slowDeathFallSmoke", "fallingAcceleration", "fallingAccelerationDead", "moveYAxisScaling")
            else -> false
        }
        return hints || hint(section, key) || key in metadata || lang.matches(key) ||
            key.startsWith("showOnMinimap") || key.startsWith("descriptionAdd") ||
            key in audioHints
    }

    private val unitHints = setOf("soundOnDeath","soundOnMoveOrder","soundOnAttackOrder","soundOnNewSelection",
        "explodeOnDeathGroundCollosion","explodeOnDeathGroundCollision","effectOnDeathGroundCollosion",
        "effectOnDeathGroundCollision","displayFootprint","logIfCreditResourceUsed")
    private val turretHints = setOf("showRangeUIGuide","onShoot_playAnimation","image_applyTeamColors","warmupStartEffect")
    private val attachmentHints = setOf("smoothlyBlendPositionWhenExistingUnitAdded","showMiniHp","hideHp")
    private val shotHints = setOf("drawUnderUnits","shadowFrame","lightCastOnGround","trailEffectRate","explodeEffectOnShield","beamImageStart","beamImageEnd",
        "beamImageOffsetRate","beamImageStartRotated","teamColorRatio","teamColorRatio_sourceRatio","shadowImage","invisible")
    private val actionFormatting = setOf("displayType","descriptionAddUnitStats","pos","iconImage","iconExtraImage","iconExtraColor",
        "isGuiBlinking","alwaysSinglePress","unitShownInUI","textAddUnitName","iconExtraIsVisible")
    private val actionHints = setOf("unitShownInUIWithHpBar","displayRemainingStockpile","whenBuilding_playAnimation","isAlsoViewableByAllies",
        "isAlsoViewableByEnemies","fireTurretXAtGround_showGuideDecals","finishPlayingLastAnimation","aiUse",
        "textPostFix","stopLastAnimation","playAnimationIfNotPlaying","debugMessage")
    private val localMessage = Regex("""(?:showMessageToPlayer|showMessageToAllPlayers|showMessageToAllEnemyPlayers|showQuickWarLogToPlayer)_[a-zA-Z]{2,3}(?:_[a-zA-Z]{2})?""")
    private val messageKeys = setOf("showMessageToPlayer","showMessageToAllPlayers","showMessageToAllEnemyPlayers","showQuickWarLogToPlayer")
    private val resourceHints = setOf("valueInStats","displayNameHideWhenIconShownInHUD","displayNameHideWhenIconShownInText",
        "equivalentGlobalResourceForAI","iconImageUseInText","displayPos","displayTextPrefix","displayPrefixInHUD","appendResourceInHUD",
        "displayTextPostfix","displayPostfixInHUD","displayDigitGrouping","displayTextAppendResourceWithGap",
        "stackHorizontal","displayTextAppendResource")
    private val audioHints = setOf("hitSound", "alsoPlaySound", "playSoundAtUnit", "playSoundToPlayer",
        "playSoundGlobally", "playSoundToPlayerOnQueue", "playSoundAtUnitOnQueue", "playSoundOnQueue")
    private val typedHints = setOf("showInEditor", "showQueueBar", "showTransportBar", "icon_zoomed_out_neverShow",
        "disableLowHpFire", "disableLowHpSmoke", "teamColorsOnTurret", "animation_idle_pingPong", "animation_moving_pingPong",
        "atmospheric", "alwayStartDirAtZero", "priority", "dirOffsetRandom", "hOffset")
    private val visual = setOf("animation", "effect", "arm", "leg", "decal")
    private val metadata = setOf("pos", "iconImage", "iconExtraImage", "iconExtraIsVisible", "alwaysSinglePress",
        "unitShownInUI", "isGuiBlinking", "extraLagHidingInUI", "textAddUnitName", "availableInDemo", "experimental",
        "uiTargetRadius", "shieldDeflectionDisplayRate", "showActionsWithMixedSelectionIfOtherUnitsHaveTag",
        "shieldDisplayOnlyDeflection", "shieldRenderRadius", "editorDescription", "displayLocaleKey", "displayType",
        "showQuickWarLogToPlayer", "showMessageToPlayer", "showMessageToAllPlayers")
}
