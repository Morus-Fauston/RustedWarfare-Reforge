package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

/** Optional production line for external INI builders. No implicit core, start unit or reverse-only producer. */
internal object NativeInsectCatalog {
    val structures = listOf("bugExtractor","bugNest","bugGenerator","bugTurret")
    private val workers = listOf("bugSpore","bugFly")
    val names = structures + workers + listOf("ladybug","bugMeleeSmall")

    fun link(packs: MutableMap<String,LoadedContentPack>) {
        val core = packs[CoreModCatalog.CORE_PACK_ID] ?: return
        val mods = packs.values.filter { it.modInfo != null }
        if (mods.isEmpty()) return
        val declared = mutableMapOf<String,String>()
        val requested = sortedSetOf<String>()
        for (pack in packs.values) for ((id,unit) in pack.units) {
            for (alias in unit.overrideAndReplace + unit.rules?.construction?.aliases.orEmpty())
                declared[alias.lowercase()] = id
            if (pack.modInfo == null) continue
            requested.addAll(unit.builder?.buildingTypeIds.orEmpty())
            requested.addAll(unit.production?.unitTypeIds.orEmpty())
        }
        for (pack in packs.values) for (id in pack.units.keys) declared[id.lowercase()] = id
        val additions = linkedMapOf<String,UnitDefinition>()
        fun resolve(id: String) = declared[id.lowercase()] ?: id
        val pending = ArrayDeque(requested.filter { it in names })
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id.lowercase() in declared || id in additions) continue
            val targets = when (id) {
                in workers -> structures
                "bugNest" -> workers
                else -> emptyList()
            }
            additions[id] = definition(id,targets.map(::resolve).distinct())
            pending.addAll(targets)
        }
        if (additions.isEmpty()) return
        packs[core.id] = core.including(additions, additions.keys.map { id ->
            PackIssue(PackSeverity.WARNING,null,core.id,core.manifest.fileName.toString(),"core","name",null,id,null,null,
                "Enabled core insect unit $id with procedural artwork and simplified animation.",
                "Review its build options and appearance before starting.")
        })
    }

    private fun definition(id: String, targets: List<String>): UnitDefinition {
        val site = id in structures
        val fly = id == "bugFly"
        val beetle = id == "ladybug"
        val nest = id == "bugNest"
        val price = when (id) {
            "bugExtractor" -> 1200L
            "bugGenerator","bugTurret" -> 1000L
            "bugNest" -> 600L
            "bugSpore" -> 100L
            "bugFly","ladybug" -> 400L
            "bugMeleeSmall" -> 200L
            else -> error("Unknown core insect")
        }
        val hp = when {
            site -> 800.0
            beetle -> 130.0
            id in workers -> 160.0
            else -> 80.0
        }
        val radius = when {
            nest -> 18.0
            site -> 16.0
            beetle -> 5.0
            else -> 8.0
        }
        val move = when {
            site -> MovementProfile(MovementType.NONE,0.0,0.0,0.0,0.0,0.0,false,false)
            beetle -> MovementProfile(MovementType.LAND,1.7,.07,.12,5.5,.5,false,false)
            id in workers -> MovementProfile(if (fly) MovementType.AIR else MovementType.LAND,1.4,.07,.12,6.5,.4,false,false,
                flight=if (fly) FlightProfile(15.0,1.0,-1.0,0.0) else null)
            else -> MovementProfile(MovementType.LAND,1.4,.07,.12,8.5,.5,false,false)
        }
        val building = when (id) {
            "bugNest" -> BuildingProfile(BuildingFootprint(-1,-1,1,1),placementFootprint=BuildingFootprint(-1,-1,1,3))
            "bugGenerator" -> BuildingProfile(BuildingFootprint(0,0,1,1))
            "bugExtractor","bugTurret" -> BuildingProfile(BuildingFootprint(0,0,0,0),requiresResourcePool=id=="bugExtractor")
            else -> null
        }
        val income = when (id) {
            "bugGenerator" -> IncomeProfile(40f,2f)
            "bugExtractor" -> IncomeProfile(40f,10f)
            else -> null
        }
        val weapon = when (id) {
            "ladybug","bugMeleeSmall" -> CombatProfile(hp,if (beetle) 43.0 else 9.0,if (beetle) 17.0 else 30.0,0.0,8.0,1.0,
                ProjectileProfile(if (beetle) 14.0 else 15.0,50.0,5.0,instant=true),null,null,1.0)
            "bugTurret" -> {
                val shot = ProjectileProfile(40.0,70.0,7.0)
                val gun = NamedWeaponDefinition("1","1",shot,TurretMount(),30.0,0.0,6.0,1.0,null,1.0,canAttackFlyingUnits=true)
                CombatProfile(hp,210.0,30.0,0.0,6.0,1.0,shot,null,null,1.0,namedWeapons=WeaponCatalog(listOf(gun)))
            }
            else -> null
        }
        return UnitDefinition(id,"CustomUnitMetadata",radius,if (site || beetle) radius else 10.0,1,
            SharedProceduralSprites.insect(id),radius / 18.0,move,emptySet(),combat=weapon,
            durability=if (weapon == null) DurabilityProfile(hp,null) else null,building=building,
            production=if (nest) ProductionProfile(targets,rallyEnabled=true) else null,
            build=if (site) null else BuildProfile(price,if (beetle) .004f else .005f),
            income=income,builder=if (id in workers) BuilderProfile(targets,range=12f) else null,
            construction=if (site) ConstructionProfile(price,.002f) else null,
            selfRegenRate=if (beetle) 0f else .1f,isBio=true,mass=if (site) 9000.0 else 500.0,
            buildOptions=targets.mapIndexed { index,target ->
                target to BuildOption(target,index.toDouble(),null,false,null,null,null,"")
            }.toMap(),modActions=ModActionSet(emptyMap(),ModRules(bug=true,explode=false)),nativeIni=true)
    }
}
