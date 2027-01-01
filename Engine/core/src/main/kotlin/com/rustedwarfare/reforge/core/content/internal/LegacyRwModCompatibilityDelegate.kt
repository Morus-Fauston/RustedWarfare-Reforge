package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path

/** Optional format dispatch. Structured packages never enter the permissive archive or INI paths. */
internal object LegacyRwModCompatibilityDelegate {
    const val MANIFEST = "mod-info.txt"
    fun manifestReader(path: Path, session: ContentPackReadSession): ModInfoReader? =
        if (path.fileName.toString() == MANIFEST) ModInfoReader(session) else null

    fun preprocessor(session: ContentPackReadSession) = NativeIniPreprocessor(session)
    fun isArchive(path: Path) = path.fileName.toString().endsWith(".rwmod", ignoreCase = true)

    private fun factoryProfileReader(expectedProfile: FactoryExitProfile): (Path, (Path) -> Unit) -> LoadedUnitContent =
        { input, validate ->
            FactoryContentReader.readWithSources(input, validate).also {
                if (it.definition.production?.exitProfile != expectedProfile) {
                    reject(ContentErrorCode.UNSUPPORTED_FEATURE, input, field = "format",
                        reason = "Expected the finite factory profile $expectedProfile")
                }
            }
        }

    val readers: Map<String, (Path, (Path) -> Unit) -> LoadedUnitContent> = mapOf(
        "modular-spider" to ModularSpiderContentReader::readWithSources,
        "nuclear-silo" to NuclearSiloContentReader::readWithSources,
        "nautilus" to NautilusContentReader::readWithSources,
        "scout-bot" to ScoutBotContentReader::readWithSources,
        "mech-engineer" to MechEngineerContentReader::readWithSources,
        "repair-bay" to RepairBayContentReader::readWithSources,
        "mech-bunker" to BunkerContentReader::readWithSources,
        "bomber" to BomberContentReader::readWithSources,
        "aa-beam-gunship" to AaBeamContentReader::readWithSources,
        "hovercraft" to HovercraftContentReader::readWithSources,
        "dropship" to DropshipContentReader::readWithSources,
        "amphibious-jet" to AmphibiousJetContentReader::readWithSources,
        "submarine" to SubmarineContentReader::readWithSources,
        "hover-tank" to CombatContentReader::readHoverTankWithSources,
        "command-center" to CommandCenterContentReader::readWithSources,
        "land-factory" to factoryProfileReader(FactoryExitProfile.NATIVE_LAND),
        "underwater-target" to UnderwaterTargetContentReader::readWithSources,
        "battleship" to CombatContentReader::readBattleshipWithSources,
        "water-combat" to CombatContentReader::readAuthorWaterWithSources,
        "sea-factory" to factoryProfileReader(FactoryExitProfile.NATIVE_SEA),
        "air-combat" to CombatContentReader::readAirWithSources,
        "static-combat" to CombatContentReader::readStaticWithSources,
        "helicopter" to CombatContentReader::readHelicopterWithSources,
        "air-factory" to factoryProfileReader(FactoryExitProfile.NATIVE_AIR),
        "mech" to CombatContentReader::readMechWithSources,
        "mech-flame" to MechFlameContentReader::readWithSources,
        "mech-heavy" to CombatContentReader::readHeavyMechWithSources,
        "mech-factory" to factoryProfileReader(FactoryExitProfile.CUSTOM_MECH),
        "experimental-factory" to ExperimentalFactoryContentReader::readWithSources,
        "builder" to BuilderContentReader::readWithSources,
        "economic-building" to { input, validate -> EconomyContentReader.readWithSources(input, enableUpgrades = true, validatePath = validate) },
        "author-economic-building" to AuthorEconomicContentReader::readWithSources,
        "authored-role" to AuthoredRoleContentReader::readWithSources,
        "ground-turret" to { input, validate -> TurretContentReader.readWithSources(input, enableUpgrades = true, enableConstruction = true, validatePath = validate) },
        "point-defense" to { input, validate -> PointDefenseContentReader.readWithSources(input, enableConstruction = true, validatePath = validate) },
        "constructor" to AuthorConstructionContentReader::readConstructorWithSources,
        "factory" to AuthorConstructionContentReader::readBuildingWithSources,
        "tank" to CombatContentReader::readDeclaredWithSources,
    )

    fun readSingle(capability: String, absolute: Path): LoadedUnitContent =
        when (capability) {
            "combat" -> CombatContentReader.readWithSources(absolute)
            "declared-tank", "tank" -> CombatContentReader.readDeclaredWithSources(absolute)
            "mech" -> CombatContentReader.readMechWithSources(absolute)
            "mech-heavy" -> CombatContentReader.readHeavyMechWithSources(absolute)
            "helicopter" -> CombatContentReader.readHelicopterWithSources(absolute)
            "hover-tank" -> CombatContentReader.readHoverTankWithSources(absolute)
            "battleship" -> CombatContentReader.readBattleshipWithSources(absolute)
            "water-combat" -> CombatContentReader.readAuthorWaterWithSources(absolute)
            "submarine" -> SubmarineContentReader.readWithSources(absolute) {}
            "amphibious-jet" -> AmphibiousJetContentReader.readWithSources(absolute) {}
            "hovercraft" -> HovercraftContentReader.readWithSources(absolute) {}
            "dropship" -> DropshipContentReader.readWithSources(absolute) {}
            "bomber" -> BomberContentReader.readWithSources(absolute) {}
            "aa-beam-gunship" -> AaBeamContentReader.readWithSources(absolute) {}
            "mech-bunker" -> BunkerContentReader.readWithSources(absolute) {}
            "mech-engineer" -> MechEngineerContentReader.readWithSources(absolute) {}
            "nautilus" -> NautilusContentReader.readWithSources(absolute) {}
            "scout-bot" -> ScoutBotContentReader.readWithSources(absolute) {}
            "nuclear-silo" -> NuclearSiloContentReader.readWithSources(absolute)
            "constructor" -> AuthorConstructionContentReader.readConstructorWithSources(absolute)
            "author-factory", "author-producer", "author-upgrading-producer", "author-building" ->
                AuthorConstructionContentReader.readBuildingWithSources(absolute)
            "underwater-target" -> UnderwaterTargetContentReader.readWithSources(absolute) {}
            "factory" -> FactoryContentReader.readWithSources(absolute)
            "builder" -> BuilderContentReader.readWithSources(absolute)
            "repair-bay" -> RepairBayContentReader.readWithSources(absolute)
            "command-center" -> CommandCenterContentReader.readWithSources(absolute)
            "turret" -> TurretContentReader.readWithSources(absolute, enableUpgrades = false, enableConstruction = false)
            "turret-upgrades" -> TurretContentReader.readWithSources(absolute, enableUpgrades = true, enableConstruction = false)
            "turret-construction-only" -> TurretContentReader.readWithSources(absolute, enableUpgrades = false, enableConstruction = true)
            "turret-construction" -> TurretContentReader.readWithSources(absolute, enableUpgrades = true, enableConstruction = true)
            "point-defense" -> PointDefenseContentReader.readWithSources(absolute, enableConstruction = false)
            "point-defense-construction" -> PointDefenseContentReader.readWithSources(absolute, enableConstruction = true)
            "economy" -> EconomyContentReader.readWithSources(absolute, enableUpgrades = false)
            "economy-upgrades" -> EconomyContentReader.readWithSources(absolute, enableUpgrades = true)
            else -> IniReader.readWithSources(absolute)
        }
}
