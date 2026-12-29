package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

/** Inspect effective rows before actions are consumed. There is no name or package allowlist. */
internal class NativeCountermeasures(private val reader: CoreUnitSectionReader) {
    private val rows = reader.loaded.values
    private val projectiles = rows.keys.filter { it.startsWith("projectile_") }
    private val primary = projectiles.firstOrNull()?.removePrefix("projectile_")
    private val stops = mutableMapOf<String,String>()

    fun translate(): Map<String,String> {
        if (!reader.native) return emptyMap()
        val session = checkNotNull(ContentPackReadSession.current())
        for ((section,row) in rows) {
            if (!section.startsWith("hiddenAction_")) continue
            val mount = row[ADD]?.let(::unsafeMount) == true
            val marker = row[TARGET]?.let { invalidPoint.matches(it.filterNot(Char::isWhitespace)) } == true
            if (!mount && !marker) continue
            if (!requiresTeamTag(OrdnanceReader.condition(reader,section,"autoTrigger"))) continue
            val key = if (mount) ADD else {
                val override = row[OVERRIDE] ?: continue
                if ("turret_${row[FIRE]}" !in rows || !oversized(rows["projectile_$override"]?.get("spawnUnit"))) continue
                TARGET
            }
            stops[section] = key
            session.noteTranslation(section,key,"A guarded mass spawn at invalid coordinates will abort this match before any effects.")
        }
        for (section in projectiles) {
            val name = section.removePrefix("projectile_")
            val row = rows.getValue(section)
            val cycle = row[CREATE]?.filterNot(Char::isWhitespace)?.let { runaway.matchEntire(it) }
            if (cycle != null && cycle.groupValues[1] == name && cycle.groupValues[2].large() && cycle.groupValues[3].large() &&
                !linked(name,section,false)) {
                session.noteTranslation(section,CREATE,"Isolated self-recursive projectile has no incoming launch or split reference.")
                rows.remove(section)
            } else if (stops.isNotEmpty() && oversized(row["spawnUnit"]) && !linked(name,section,true)) {
                session.noteTranslation(section,"spawnUnit","Mass payload has no executable launch after guard translation.")
                row.remove("spawnUnit")
            }
        }
        for ((section,key) in stops) rows.getValue(section).remove(key)
        return stops
    }

    private fun unsafeMount(raw: String): Boolean {
        val match = oversizedMount.matchEntire(raw.filterNot(Char::isWhitespace)) ?: return false
        if (!match.groupValues[1].large()) return false
        val team = match.groups[2]?.value ?: return true
        return try {
            LogicBoolean.compile(team, reader.symbols, LogicType.NUMBER)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun requiresTeamTag(node: LogicNode?): Boolean = when (node) {
        is LogicNode.Property -> node.key == "tags" && node.args["includes"]?.startsWith("@team/") == true
        is LogicNode.Operation -> node.op in setOf("and","&&") && (requiresTeamTag(node.left) || requiresTeamTag(node.right))
        else -> false
    }

    private fun linked(name: String, section: String, afterStop: Boolean): Boolean {
        fun matches(id: String?) = name.equals(id?.trim(),true)
        // The unit reader synthesizes turret_1 *after* action compilation. Like an
        // explicit turret without a projectile key, it binds the first declaration.
        if (matches(primary) && rows.keys.none { it.startsWith("turret_") } &&
            rows.values.any { it["fireTurretXAtSelfOnDeath"] == "1" || it[FIRE] == "1" && OVERRIDE !in it }) return true
        for ((key,row) in rows) {
            if (key == section && !afterStop) continue
            if (key.startsWith("turret_")) {
                if (matches(row["altProjectile"])) return true
                if (matches(row["projectile"] ?: primary)) {
                    if (!afterStop || !row["canShoot"].equals("false",true) || row.keys.any { it.startsWith("interceptProjectiles_") })
                        return true
                    val turret = key.substringAfter('_')
                    if (rows.values.any { it[FIRE].equals(turret,true) && OVERRIDE !in it ||
                            it["fireTurretXAtSelfOnDeath"].equals(turret,true) }) return true
                }
            }
            if (matches(row[OVERRIDE]) && (!afterStop || stops[key] != TARGET)) return true
            for ((field,value) in row) if (field.startsWith("spawnProjectilesOn") &&
                value.split(',').any { matches(it.substringBefore('(').substringBefore('*')) }) return true
        }
        return false
    }

    private fun String.large() = (toIntOrNull() ?: 0) > 10000
    private fun oversized(value: String?) = value != null && mass.matchEntire(value.trim())?.groupValues?.get(1)?.large() == true

    private companion object {
        const val ADD = "attachments_addNewUnits"
        const val FIRE = "fireTurretXAtGround"
        const val TARGET = "fireTurretXAtGround_withTarget"
        const val OVERRIDE = "fireTurretXAtGround_withProjectile"
        const val CREATE = "spawnProjectilesOnCreate"
        const val XY = """createMarker\(x=0/0,y=0/0"""
        val invalidPoint = Regex("""(?i)$XY\)""")
        val oversizedMount = Regex("""(?i)[^*,()]+\*([0-9]+)\(spawnSource=$XY(?:,teamid=(.+))?\)\)""")
        val mass = Regex("""[^*,()]+\*([0-9]+)""")
        val runaway = Regex("""([^*,()]+)\*([0-9]+)\(recursionLimit=([0-9]+)\)""")
    }
}
