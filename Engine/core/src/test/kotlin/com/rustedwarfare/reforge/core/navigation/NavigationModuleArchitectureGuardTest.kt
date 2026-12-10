package com.rustedwarfare.reforge.core.navigation

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Static package-isolation and anti-whitelist architecture guard for `core.navigation`
 * (SPEC §2.1 / ADR-016 / ADR-012 / ENG-P017-006).
 */
class NavigationModuleArchitectureGuardTest {
    private val blockComments = Regex("/\\*[\\s\\S]*?\\*/")
    private val lineComments = Regex("//.*")

    private fun stripComments(source: String): String =
        source.replace(blockComments, "").replace(lineComments, "")

    private fun resolveCoreModuleRoot(): Path {
        val direct = Path.of("src/main/kotlin").toAbsolutePath().parent?.parent
        if (direct != null && Files.isDirectory(direct.resolve("src/main/kotlin/com/rustedwarfare/reforge/core"))) {
            return direct
        }
        val repoRoot = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull { Files.isDirectory(it.resolve("Engine/core/src/main/kotlin")) }
            ?: error("Could not locate Engine/core module root from working directory ${Path.of("").toAbsolutePath()}")
        return repoRoot.resolve("Engine/core")
    }

    @Test
    fun core_navigation_package_has_zero_business_task_or_unit_id_reverse_coupling() {
        val coreRoot = resolveCoreModuleRoot()
        val navDir = coreRoot.resolve("src/main/kotlin/com/rustedwarfare/reforge/core/navigation")
        assertTrue(Files.isDirectory(navDir), "core.navigation package directory must exist")

        val ktFiles = Files.walk(navDir).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.sorted().toList()
        }
        assertTrue(ktFiles.size >= 30, "core.navigation must consolidate navigation & pathing files (found ${ktFiles.size})")

        // Old core.path package must be physically removed in BOTH src/main and src/test.
        val legacyMainPathDir = coreRoot.resolve("src/main/kotlin/com/rustedwarfare/reforge/core/path")
        val legacyTestPathDir = coreRoot.resolve("src/test/kotlin/com/rustedwarfare/reforge/core/path")
        assertFalse(Files.exists(legacyMainPathDir), "Legacy src/main/.../core/path directory must be removed")
        assertFalse(Files.exists(legacyTestPathDir), "Legacy src/test/.../core/path directory must be removed")

        val forbiddenBusinessTokens = listOf(
            "UnitCombat",
            "SubmarineCombat",
            "OrdinaryWeapon",
            "NamedWeaponRuntime",
            "GroundWeapon",
            "PointDefense",
            "NuclearOrdnance",
            "ProjectileInterception",
            "ProjectileProjection",
            "BallisticFlight",
            "MissileTargetIndex",
            "CombatTargetQuery",
            "UnitShield",
            "WeaponEnergy",
            "BuildingWork",
            "ConstructionPlacement",
            "ConstructionRetryRules",
            "ProductionLedger",
            "OrdinaryUpgrades",
            "UpgradeQueues",
            "UpgradeRules",
            "MaintenanceRules",
            "RepairBay",
            "CustomUnitActions",
            "AaBeamGunship",
            "MechEngineer",
            "Bunker",
            "Blink",
            "UnitAttachments",
            "FactoryExit",
            "Transport",
            "SimulationContext",
            "BuildingTerrain",
            "CandidateStep",
            "StepState",
            "UnitTaskKind",
            "UnitTaskQueue",
        )
        val businessRegexes = forbiddenBusinessTokens.map { token -> token to Regex("\\b$token\\b") }

        val forbiddenUnitIdLiterals = listOf(
            "\"attackSubmarine\"",
            "\"amphibiousJet\"",
            "\"nautilusSubmarine\"",
            "\"nautilusSubmarineLand\"",
            "\"nautilusSubmarineSurface\"",
            "\"heavyBattleship\"",
            "\"hovercraft\"",
            "\"dropship\"",
            "\"seaFactory\"",
            "\"seaFactoryT2\"",
            "\"mechGun\"",
            "\"tank\"",
            "\"builder\"",
        )

        for (file in ktFiles) {
            val name = file.fileName.toString()
            val codeOnly = stripComments(Files.readString(file))
            assertTrue(
                codeOnly.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ==
                    "package com.rustedwarfare.reforge.core.navigation",
                "$name must declare package com.rustedwarfare.reforge.core.navigation",
            )
            for ((token, regex) in businessRegexes) {
                assertFalse(
                    regex.containsMatchIn(codeOnly),
                    "core.navigation/$name must not depend on upper business/simulation class '$token'",
                )
            }
            assertFalse(".tasks" in codeOnly, "core.navigation/$name must not inspect unit.tasks directly")
            assertFalse(".taskQueue" in codeOnly, "core.navigation/$name must not touch unit.taskQueue directly")
            for (literal in forbiddenUnitIdLiterals) {
                assertFalse(
                    literal in codeOnly,
                    "core.navigation/$name must not match specific unit ID literal $literal",
                )
            }
        }
    }

    @Test
    fun motion_controllers_contain_zero_runtime_unit_id_whitelists() {
        val coreRoot = resolveCoreModuleRoot()
        val simDir = coreRoot.resolve("src/main/kotlin/com/rustedwarfare/reforge/core/sim")
        val pureMotionFiles = listOf(
            "runtime/WaterBody.kt",
            "units/NautilusMotion.kt",
            "units/BodyMotion.kt",
            "units/HoverMotion.kt",
            "units/FlightMotion.kt",
        )
        val forbiddenUnitIdLiterals = listOf(
            "\"heavyBattleship\"",
            "\"nautilusSubmarineLand\"",
            "\"nautilusSubmarineSurface\"",
            "\"nautilusSubmarine\"",
            "\"hovercraft\"",
            "\"dropship\"",
            "\"attackSubmarine\"",
            "\"amphibiousJet\"",
        )
        for (name in pureMotionFiles) {
            val file = simDir.resolve(name)
            assertTrue(Files.isRegularFile(file), "Expected $name in core/sim")
            val codeOnly = stripComments(Files.readString(file))
            for (literal in forbiddenUnitIdLiterals) {
                assertFalse(literal in codeOnly, "$name must not hardcode unit ID literal $literal")
            }
        }
        // Runtime paths of SubmarineMotion & AmphibiousJetMotion (outside native marker qualification supports(...))
        // must also remain 100% free of unit-ID literals.
        for (name in listOf("units/SubmarineMotion.kt", "units/AmphibiousJetMotion.kt")) {
            val file = simDir.resolve(name)
            assertTrue(Files.isRegularFile(file), "Expected $name in core/sim")
            val codeOnly = stripComments(Files.readString(file))
            val runtimeOnly = codeOnly.replace(
                Regex("fun supports\\([\\s\\S]*?(?=\\n    (?:override )?fun |\\n\\})"),
                "",
            )
            for (literal in forbiddenUnitIdLiterals) {
                assertFalse(literal in runtimeOnly, "$name runtime methods must not hardcode unit ID literal $literal")
            }
        }
    }

    @Test
    fun core_navigation_files_stay_within_1000_line_deep_module_cap() {
        val coreRoot = resolveCoreModuleRoot()
        val navDir = coreRoot.resolve("src/main/kotlin/com/rustedwarfare/reforge/core/navigation")
        assertTrue(Files.isDirectory(navDir), "core.navigation package directory must exist")

        val maxLines = 1_000
        val oversized = mutableListOf<String>()
        Files.walk(navDir).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.sorted().forEach { file ->
                val lineCount = Files.readAllLines(file).size
                if (lineCount > maxLines) {
                    oversized += "${navDir.relativize(file)}: $lineCount lines (limit $maxLines)"
                }
            }
        }
        assertTrue(
            oversized.isEmpty(),
            "All core.navigation source files must stay <= $maxLines lines, but found:\n${oversized.joinToString("\n")}",
        )
    }

    @Test
    fun locomotion_split_files_contain_zero_upper_command_special_casing() {
        val coreRoot = resolveCoreModuleRoot()
        val navDir = coreRoot.resolve("src/main/kotlin/com/rustedwarfare/reforge/core/navigation")
        val forbidden = listOf(
            "landingMember",
            "groupMoveReservation",
            "nearestMoveTarget",
            "attackCommand",
            "primaryCombatTargetId",
            "sameLandingGroup",
            "allowContactPush",
            "host.units",
        )
        val locFiles = Files.list(navDir).use { stream ->
            stream.filter { it.fileName.toString().startsWith("Locomotion") && it.toString().endsWith(".kt") }.sorted().toList()
        }
        assertTrue(locFiles.size >= 5, "Expected decomposed Locomotion*.kt family, found ${locFiles.size}")
        for (file in locFiles) {
            val codeOnly = stripComments(Files.readString(file))
            for (token in forbidden) {
                assertFalse(
                    token in codeOnly,
                    "${file.fileName} must not reference upper-command or mutable-peer token '$token'",
                )
            }
        }
    }

    @Test
    fun pathfinding_split_files_retain_zero_unbudgeted_thread_local_frontier_state() {
        val coreRoot = resolveCoreModuleRoot()
        val navDir = coreRoot.resolve("src/main/kotlin/com/rustedwarfare/reforge/core/navigation")
        val pathfindingFamily = listOf(
            "Pathfinding.kt",
            "PathfindingContracts.kt",
            "ClearPathSearch.kt",
            "ClearPathSearchExpand.kt",
            "RangePathSearch.kt",
            "HullRoutes.kt",
        )
        for (name in pathfindingFamily) {
            val file = navDir.resolve(name)
            assertTrue(Files.isRegularFile(file), "Expected pathfinding family file in core/navigation: $name")
            val codeOnly = stripComments(Files.readString(file))
            assertFalse(
                "ThreadLocal" in codeOnly,
                "$name must not retain unbudgeted ThreadLocal frontier state",
            )
        }
    }

    @Test
    fun unit_movement_split_files_contain_zero_fabricated_propulsion_or_local_motion_remnants() {
        val coreRoot = resolveCoreModuleRoot()
        val navDir = coreRoot.resolve("src/main/kotlin/com/rustedwarfare/reforge/core/navigation")
        val forbidden = listOf(
            "maxOf(d2",
            "maxOf(propulsionDistance",
            "maxOf(distanceSquared",
            "maxOf(fallbackDistSq",
            "LocalMotion",
        )
        val movementFiles = Files.walk(navDir).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().startsWith("UnitMovement") && it.toString().endsWith(".kt") }
                .sorted()
                .toList()
        }
        assertTrue(movementFiles.size >= 5, "Expected decomposed UnitMovement*.kt family, found ${movementFiles.size}")
        for (file in movementFiles) {
            val codeOnly = stripComments(Files.readString(file))
            for (token in forbidden) {
                assertFalse(
                    token in codeOnly,
                    "${file.fileName} must contain zero fabricated propulsion distances or LocalMotion remnants: $token",
                )
            }
        }
    }
}
