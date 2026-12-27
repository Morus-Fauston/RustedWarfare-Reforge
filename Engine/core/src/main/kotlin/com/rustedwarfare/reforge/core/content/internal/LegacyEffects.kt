package com.rustedwarfare.reforge.core.content.internal

internal class LegacyEffects(private val nodes: List<LegacyNode>) {
    private fun token(value: String?): String {
        require(value != null && identifier.matches(value)) { "Invalid or missing identifier: $value" }
        return value
    }

    private fun quoted(raw: String): String {
        val text = raw.replace('\n', ' ').replace('\r', ' ').replace("\\n", " ")
            .replace('\\', '＼').replace('"', '＂').replace('{', '｛').replace('}', '｝')
        return "\"$text\""
    }

    fun label(n: LegacyNode) = quoted(n["text"] ?: n.id)

    private fun selection(n: LegacyNode) = with(n) {
        val filters = mutableListOf("in=@$name")
        owner?.let { filters += "owner=$it" }
        get("unitType")?.let { filters += "type=${token(it)}" }
        for ((field, tag) in predicates) if (flag(field)) filters += "filter=$tag"
        if (kind == "unitdetect" && !flag("includeIncomplete")) filters += "filter=complete"
        get("onlyTechLevel")?.let { filters += "tech=${it.toInt()}" }
        for (tag in links("onlyWithTag")) filters += "tag=${token(tag)}"
        "@e[${filters.joinToString(",")}]"
    }

    fun condition(n: LegacyNode): String? = with(n) {
        when (kind) {
            "unitdetect" -> {
                val count = "count(${selection(n)})"
                val max = get("maxUnits")?.toInt()
                val min = get("minUnits")?.toInt() ?: if (max != null) 0 else 1
                "$count >= $min" + if (max == null) "" else " && $count <= $max"
            }
            "teamtagdetect" -> {
                val tag = token(get("teamTag") ?: get("tag")).lowercase()
                "count(@e[owner=${token(owner)},team_tag=$tag]) > 0"
            }
            else -> null
        }
    }

    fun emit(n: LegacyNode) = with(n) {
        val allowed = keys[kind] ?: throw IllegalArgumentException("Unknown trigger $kind: $id")
        for (k in fields.keys) require(k in common || k in allowed || k.startsWith("text_") || k.startsWith("globalmessage_")) {
            "Unsupported $kind.$k ($id)"
        }
        buildString {
            get("globalMessage")?.let { appendLine("msg all ${quoted(it)} channel=feed") }
            when (kind) {
                "objective" -> appendLine("objective set obj$index completed ${label(n)}")
                "move" -> {
                    val target = nodes.firstOrNull { it.id == get("target")?.lowercase() }
                    require(target != null) { "$id: unknown move target" }
                    appendLine("order ${selection(n)} move @${target.name}")
                }
                "changecredits" -> {
                    val pid = token(owner)
                    get("set")?.let { appendLine("credits $pid set=${it.toLong().also { v -> require(v >= 0) }}") }
                    get("add")?.toLong()?.let { appendLine("credits $pid ${if (it >= 0) "+" else ""}$it") }
                }
                "teamtags" -> {
                    for (op in listOf("add", "remove")) {
                        for (tag in links("${op}TeamTags") + links(op)) appendLine("tag $op player=${token(owner)} ${token(tag)}")
                    }
                }
                "unitadd" -> append(LegacySpawn.generate(n, token(owner)))
                "unitremove" -> appendLine("remove ${selection(n)}")
                "maptext" -> {
                    val color = get("textColor")?.let {
                        require(colorPattern.matches(it)) { "Invalid textColor" }
                        val rgb = if (it.startsWith('#') && it.length == 9) "#" + it.takeLast(6) else it
                        "[$rgb]"
                    }.orEmpty()
                    val scale = get("textSize")?.let {
                        val factor = it.toDouble() / 20.0
                        require(factor.isFinite() && factor > 0.0)
                        " scale=$factor"
                    }.orEmpty()
                    val place = if (flag("screen")) "screen set txt$index top_center" else "world set txt$index @$name"
                    val style = when (get("style")?.lowercase()) {
                        null, "normal" -> ""
                        "arrow" -> "▼ "
                        else -> throw IllegalArgumentException("Unsupported mapText style")
                    }
                    val body = quoted(color + style + (get("text") ?: id))
                    appendLine("text $place $body" + if (flag("screen")) "" else " visibility=always$scale")
                }
                "movecamera", "camera_start" -> appendLine("camera locate @$name player=${owner ?: "p1"}")
            }
        }
    }

    companion object {
        private val identifier = Regex("[A-Za-z0-9._:-]+")
        private val colorPattern = Regex("#[A-Fa-f0-9]{6}(?:[A-Fa-f0-9]{2})?|[a-zA-Z]+")
        private val predicates = mapOf(
            "onlybuildings" to "building", "onlymainbuildings" to "main", "onlyair" to "air",
            "onlyairunits" to "air", "onlyidle" to "idle", "onlybuilders" to "builder",
            "onlyemptyqueue" to "unqueued", "onlyonresourcepool" to "resource", "onlyifempty" to "empty",
            "onlyattack" to "armed", "onlyattackair" to "antiair", "onlybuildingswithqueue" to "queued",
        )
        private val common = setOf(
            "id", "team", "delay", "warmup", "repeatdelay", "repeatcount", "resetactivationafter", "activatedby",
            "whenactivatedids", "activateids", "alsoactivate", "deactivatedby", "deactivateids", "alltoactivate",
            "globalmessage", "comment", "debugmessage", "text",
        )
        private val filters = predicates.keys + setOf("onlytechlevel", "onlywithtag", "unittype")
        private val keys = mapOf(
            "objective" to emptySet(), "basic" to emptySet(), "move" to filters + "target",
            "teamtags" to setOf("addteamtags", "removeteamtags", "add", "remove"),
            "teamtagdetect" to setOf("teamtag", "tag"), "changecredits" to setOf("set", "add"),
            "unitdetect" to filters + setOf("minunits", "maxunits", "includeincomplete"),
            "unitadd" to setOf("spawnunits", "falling"), "unitremove" to filters,
            "maptext" to setOf("textcolor", "screen", "textsize", "style"),
            "movecamera" to emptySet(), "camera_start" to emptySet(),
        )
    }
}
