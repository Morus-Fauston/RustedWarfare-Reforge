package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

/** External producers and consumers are known only after package winners have been chosen. */
internal fun isolateMissingTargets(
    packs: List<LoadedContentPack>, units: MutableMap<String, UnitDefinition>,
    provenance: MutableMap<String, ContentProvenance>, aliases: MutableMap<String,String>,
): List<LoadedContentPack> {
    if (packs.none { it.modInfo != null }) return packs
    val roots = packs.flatMapTo(mutableSetOf()) { it.entryPoints }
    val consumers = mutableMapOf<String, MutableSet<String>>()
    val missing = mutableMapOf<String,String>()
    fun link(from: String, to: String) {
        if (to !in units) missing.putIfAbsent(from, to)
        else consumers.getOrPut(to) { linkedSetOf() } += from
    }
    for ((id, unit) in units) {
        unit.buildOptions.keys.forEach { if (!unit.nativeIni || it !in nativeCommands) link(id,it) }
        unit.production?.unitTypeIds?.forEach { link(id,it) }
        unit.builder?.buildingTypeIds?.forEach { link(id,it) }
        unit.attachmentLayout?.slots?.forEach { slot ->
            if (slot.policy == null || !slot.policy.transported && !slot.initialTypeId.equals("NONE",true))
                link(id,slot.initialTypeId)
        }
        unit.transportSettings?.cargo?.values?.forEach { loads -> loads.forEach { link(id,it.name) } }
        for (shot in unit.projectileTable.values)
            shot.damageModifiers.effects?.spawns?.units?.forEach { link(id,it.type) }
        unit.rules?.deathSpawns?.forEach { link(id,it.type) }
        unit.modActions?.actions?.values?.forEach { action ->
            action.placement?.let { link(id,it) }
            action.waypoint?.type?.let { link(id,it) }
            action.temporary?.let { link(id,it) }
            action.convert?.let { link(id,it) }
            action.mounts?.add?.forEach { link(id,it.type) }
            action.spawns.forEach { link(id,it.type) }
        }
    }
    for (pack in packs) for (build in pack.reverseBuilds) {
        val owner = CoreModCatalog.resolveUnitId(build.owner, units, aliases)
        if (owner != null) link(owner, build.product)
    }
    if (missing.isEmpty()) return packs
    val queue = ArrayDeque(missing.keys)
    while (queue.isNotEmpty()) {
        val id = queue.removeFirst()
        // Preserve the original diagnostic for any active chain or authored consumer.
        if (!units.getValue(id).nativeIni || id.lowercase() in roots) return packs
        for (from in consumers[id].orEmpty()) if (missing.putIfAbsent(from,id) == null) queue += from
    }
    if (missing.size == units.size) return packs
    val selected = packs.map { pack ->
        val skipped = missing.keys.filterTo(linkedSetOf()) { provenance[it]?.packageId == pack.id }
        if (skipped.isEmpty()) pack else pack.excluding(skipped, skipped.map { id ->
            val file = pack.root.relativize(provenance.getValue(id).entryPath).joinToString("/")
            PackIssue(PackSeverity.WARNING, null, pack.id, file,"core","name",1,missing[id],null,null,
                "Isolated unreachable unit $id with a missing reference","Check the target or enable its package.")
        })
    }
    units.keys.removeAll(missing.keys)
    provenance.keys.removeAll(missing.keys)
    aliases.values.removeAll(missing.keys)
    return selected
}
