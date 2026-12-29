package com.rustedwarfare.reforge.core.content

object MapUnitNames {
    private val aliases: Map<String, String> = mapOf(
        "commandcenter" to "commandCenter",
        "builder" to "builder",
        "tank" to "c_tank",
        "c_tank" to "c_tank",
        "turret" to "c_turret_t1",
        "turret_t1" to "c_turret_t1",
        "c_turret_t1" to "c_turret_t1",
        "turret_artillery" to "c_turret_t1_artillery",
        "turret_t2" to "c_turret_t2_gun",
        "laserdefence" to "laserDefence",
        "laserdefense" to "laserDefence",
        "repairbay" to "repairbay",
        "extractor" to "extractorT1",
        "extractort1" to "extractorT1",
        "extractort2" to "extractorT2",
        "extractort3" to "extractorT3",
        "fabricator" to "fabricatorT1",
        "fabricatort1" to "fabricatorT1",
        "fabricatort2" to "fabricatorT2",
        "fabricatort3" to "fabricatorT3",
        "landfactory" to "landFactory",
        "airfactory" to "airFactory",
        "airfactoryt2" to "airFactoryT2",
        "seafactory" to "seaFactory",
        "seafactoryt2" to "seaFactoryT2",
        "mechfactory" to "mechFactory",
        "mechfactoryt2" to "mechFactoryT2",
        "experimentallandfactory" to "experimentalLandFactory",
        "hovertank" to "hoverTank",
        "helicopter" to "helicopter",
        "amphibiousjet" to "amphibiousJet",
        "dropship" to "dropship",
        "hovercraft" to "hovercraft",
        "gunboat" to "gunboat",
        "battleship" to "heavyBattleship",
        "heavybattleship" to "heavyBattleship",
        "attacksubmarine" to "attackSubmarine",
        "modularspider" to "modularSpider",
        "experimentalspider" to "modularSpider",
        "bomber" to "bomber",
        "aabeamgunship" to "aaBeamGunship",
        "mechbunker" to "mechBunker",
        "mechengineer" to "mechEngineer",
        "mechflame" to "mechFlame",
        "heavymech" to "mechHeavyMissile",
        "scoutbot" to "robotCrab",
        "nautilussubmarine" to "nautilusSubmarine",
        "nukelauncher" to "nukeLauncherC",
        "antinukelauncher" to "antiNukeLauncherC",
    )

    fun resolve(raw: String, ids: Set<String>): String? {
        if (raw in ids) return raw
        aliases[raw.trim().lowercase()]?.takeIf { it in ids }?.let { return it }
        return ids.firstOrNull { it.equals(raw.trim(), true) }
    }
}
