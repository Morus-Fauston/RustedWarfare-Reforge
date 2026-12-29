import java.lang.management.ManagementFactory
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.testing.Test

plugins {
    kotlin("jvm") version "2.3.20" apply false
    id("com.android.application") version "9.1.1" apply false
    id("dev.detekt") version "2.0.0-alpha.7" apply false
}
group = "com.rustedwarfare.reforge"
version = Regex("""DISPLAY_VERSION\s*:\s*String\s*=\s*"v?([^"]+)"""").find(file("client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt").readText())?.groupValues?.get(1) ?: error("Missing DISPLAY_VERSION in ReforgeVersion.kt")

/**
 * Shared adaptive intensity Gradle BuildService capping concurrent `Test` tasks across subprojects
 * for all local memory tiers (`ADR-021`, `TEST-P015-001`).
 * Controlled via `-Preforge.test.intensity` / `REFORGE_TEST_INTENSITY` (`eco`/`balanced`/`full`/`auto`),
 * `REFORGE_HOST_MEMORY_GIB`, `REFORGE_HOST_AVAIL_MEMORY_GIB`, `REFORGE_HOST_ON_BATTERY`,
 * and `REFORGE_HOST_POWER_SAVER`.
 */
abstract class LowMemoryTestGateService : BuildService<BuildServiceParameters.None>

fun parseTruthyFlag(value: String?): Boolean {
    val cleaned = value?.trim()?.lowercase() ?: return false
    return cleaned == "1" || cleaned == "true" || cleaned == "yes" || cleaned == "on"
}

val isCloudCi: Boolean = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
val osBean = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean

val hostMemoryOverrideGiB: Double? = (
    providers.systemProperty("reforge.host.memory.gib").orNull
        ?: providers.environmentVariable("REFORGE_HOST_MEMORY_GIB").orNull
    )?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
val availMemoryOverrideGiB: Double? = (
    providers.systemProperty("reforge.host.avail.memory.gib").orNull
        ?: providers.environmentVariable("REFORGE_HOST_AVAIL_MEMORY_GIB").orNull
    )?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
val detectedHostMemoryGiB: Double? = hostMemoryOverrideGiB
    ?: osBean?.totalMemorySize?.takeIf { it > 0L }?.let { it / (1024.0 * 1024.0 * 1024.0) }
val detectedAvailMemoryGiB: Double? = when {
    availMemoryOverrideGiB != null -> availMemoryOverrideGiB
    hostMemoryOverrideGiB != null -> null
    else -> osBean?.freeMemorySize?.takeIf { it >= 0L }?.let { it / (1024.0 * 1024.0 * 1024.0) }
}
val requestedTestIntensity: String = (
    providers.gradleProperty("reforge.test.intensity").orNull
        ?: providers.systemProperty("reforge.test.intensity").orNull
        ?: providers.environmentVariable("REFORGE_TEST_INTENSITY").orNull
        ?: "auto"
    ).trim().lowercase()
val onBattery: Boolean = parseTruthyFlag(providers.environmentVariable("REFORGE_HOST_ON_BATTERY").orNull)
val powerSaver: Boolean = parseTruthyFlag(providers.environmentVariable("REFORGE_HOST_POWER_SAVER").orNull)
val allowMemoryOvercommit: Boolean = parseTruthyFlag(
    providers.gradleProperty("reforge.allow.memory.overcommit").orNull
        ?: providers.systemProperty("reforge.allow.memory.overcommit").orNull
        ?: providers.environmentVariable("REFORGE_ALLOW_MEMORY_OVERCOMMIT").orNull,
)

fun computeHardMaxResidentJvms(totalGiB: Double?, availGiB: Double?): Int {
    val caps = buildList {
        if (totalGiB != null) add(Math.floor((totalGiB - 8.0) / 1.25).toInt())
        if (availGiB != null) add(Math.floor((availGiB - 2.0) / 1.15).toInt())
    }
    return if (caps.isEmpty()) 8 else caps.min().coerceIn(1, 8)
}

val hardMaxResidentJvms: Int = if (isCloudCi || allowMemoryOvercommit) {
    8
} else {
    computeHardMaxResidentJvms(detectedHostMemoryGiB, detectedAvailMemoryGiB)
}

val effectiveTestIntensity: String = when {
    isCloudCi -> "cloud"
    requestedTestIntensity in listOf("eco", "balanced", "full") -> requestedTestIntensity
    onBattery || powerSaver -> "eco"
    detectedHostMemoryGiB != null && detectedHostMemoryGiB <= 16.5 -> "eco"
    detectedAvailMemoryGiB != null && detectedAvailMemoryGiB < 8.0 -> "eco"
    else -> "balanced"
}

val intensityTaskLimit: Int? = when {
    isCloudCi -> null
    !allowMemoryOvercommit && detectedHostMemoryGiB != null && detectedHostMemoryGiB <= 16.5 -> 1
    effectiveTestIntensity == "eco" -> 1
    effectiveTestIntensity == "full" -> 3
    else -> if (detectedHostMemoryGiB != null && detectedHostMemoryGiB <= 12.0) 1 else 2
}

val requestedTaskLimit = providers.gradleProperty("reforge.test.maxConcurrentTasks")
    .orNull?.toInt()?.coerceAtLeast(1)
val maxConcurrentTestTasks = intensityTaskLimit?.let {
    minOf(it, hardMaxResidentJvms, requestedTaskLimit ?: it)
}

if (maxConcurrentTestTasks != null) {
    val lowMemoryTestGate = gradle.sharedServices.registerIfAbsent(
        "engineLowMemoryTestGate",
        LowMemoryTestGateService::class.java,
    ) {
        maxParallelUsages.set(maxConcurrentTestTasks)
    }
    subprojects {
        tasks.withType<Test>().configureEach {
            usesService(lowMemoryTestGate)
        }
    }
}

val detektConfigDir = rootProject.projectDir.resolve("config/detekt")
val detektConfigFile = detektConfigDir.resolve("detekt.yml")

subprojects {
    apply(plugin = "dev.detekt")
    extensions.configure<dev.detekt.gradle.extensions.DetektExtension>("detekt") {
        buildUponDefaultConfig.set(false)
        allRules.set(false)
        parallel.set(true)
        if (detektConfigFile.isFile) {
            config.setFrom(detektConfigFile)
        }
        source.setFrom(
            files("src/main/kotlin", "src/main/java").filter { it.isDirectory },
            when (project.name) {
                "scenario-test" -> files("src/test/kotlin")
                "core", "client" -> files("src/testFixtures/kotlin")
                else -> files()
            },
        )
    }
}

apply(from = "../SimulationTest/ci/ledger.gradle.kts")
apply(from = "scenario-test/verification.gradle.kts")

// Recheck the actual graph against the daemon's own memory reading. Tasks in one project
// are serialized, so at most one fork count from that project can contribute to the peak.
gradle.taskGraph.whenReady {
    val selected = allTasks.filterIsInstance<Test>()
    val tests = selected.ifEmpty { subprojects.flatMap { it.tasks.withType<Test>().toList() } }
    val slots = maxConcurrentTestTasks ?: 4
    val resident = minOf(hardMaxResidentJvms, when (effectiveTestIntensity) {
        "eco" -> 2
        "balanced" -> 4
        else -> 8
    })
    val lowMemory = !isCloudCi && !allowMemoryOvercommit &&
        detectedHostMemoryGiB != null && detectedHostMemoryGiB <= 16.5
    val memoryCap = when {
        !lowMemory -> hardMaxResidentJvms
        requireNotNull(detectedHostMemoryGiB) <= 12.0 || (detectedAvailMemoryGiB ?: 9.0) < 9.0 -> 1
        else -> 2
    }
    val perTask = when (effectiveTestIntensity) {
        "cloud" -> 1
        "eco" -> 2
        "balanced" -> 3
        else -> 4
    }
    val limits = tests.groupBy { it.project.path }.mapValues { (_, group) ->
        minOf(group.maxOf { it.maxParallelForks }, perTask, memoryCap)
    }.toMutableMap()
    while (limits.values.sortedDescending().take(slots).sum() > resident) {
        val key = limits.keys.sorted().maxBy { limits.getValue(it) }
        limits[key] = limits.getValue(key) - 1
    }
    tests.forEach { it.maxParallelForks = minOf(it.maxParallelForks, limits.getValue(it.project.path)) }
}

tasks.register("printTestMemoryBudget") {
    doLast {
        val forksByModule = subprojects.flatMap { sub ->
            val taskName = if (sub.name == "android") "testDebugUnitTest" else "test"
            sub.tasks.withType<Test>().filter { it.name == taskName || it.name.startsWith("ledgerTest") }.map { task ->
                val key = if (task.name == "test") sub.name else task.path
                "\"$key\":${task.maxParallelForks}"
            }
        }.sorted().joinToString(",")
        println(
            "{\"effectiveIntensity\":\"$effectiveTestIntensity\"," +
                "\"hostMemoryGiB\":${detectedHostMemoryGiB ?: "null"}," +
                "\"availMemoryGiB\":${detectedAvailMemoryGiB ?: "null"}," +
                "\"allowMemoryOvercommit\":$allowMemoryOvercommit," +
                "\"hardMaxResidentJvms\":$hardMaxResidentJvms," +
                "\"maxConcurrentTestTasks\":${maxConcurrentTestTasks ?: "null"}," +
                "\"moduleForks\":{$forksByModule}}",
        )
    }
}

// Check resolved variants too: a project's test fixtures share the production component ID.
val runtimeChecks = listOf("core", "client", "pc", "android", "research").map { module ->
    val target = project(":$module")
    val scopes = if (module == "android") {
        listOf("debugRuntimeClasspath", "releaseRuntimeClasspath", "profileableRuntimeClasspath")
    } else {
        listOf("runtimeClasspath")
    }
    target.tasks.register("checkProductionDependencies") {
        group = "verification"
        doLast {
            val forbidden = Regex(
                "test[-_]?fixtures|scenario[-_]test|junit|opentest4j|kotlin-test|mockito|org.testng|io.kotest|org.hamcrest",
                RegexOption.IGNORE_CASE,
            )
            for (scope in scopes) {
                val graph = target.configurations.getByName(scope).incoming.resolutionResult
                val unresolved = graph.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.UnresolvedDependencyResult>()
                check(unresolved.isEmpty()) { "$module:$scope unresolved: $unresolved" }
                val variants = graph.allComponents.flatMap { component ->
                    component.variants.map { variant ->
                        "${component.id.displayName} ${variant.displayName} ${variant.capabilities.map { it.name }}"
                    }
                }
                check(variants.isNotEmpty()) { "No variants for $module:$scope" }
                val unexpected = variants.filter(forbidden::containsMatchIn)
                check(unexpected.isEmpty()) { "$module:$scope unexpected test dependencies: $unexpected" }
                logger.lifecycle("$module:$scope verified ${variants.size} runtime variants")
            }
        }
    }
}
tasks.register("verifyRuntimePurity") {
    group = "verification"
    dependsOn(runtimeChecks)
    dependsOn(":core:testFixturesJar", ":client:testFixturesJar")
}

// Capture actual selected coordinates (including transitives) for the packaged notice guard.
val licenseSnapshots = mapOf(
    "pc" to listOf("runtimeClasspath"),
    "android" to listOf("debugRuntimeClasspath", "releaseRuntimeClasspath", "gdxAndroidNatives"),
).map { (module, names) ->
    val target = project(":$module")
    val snapshot = target.layout.buildDirectory.file("reports/runtime-licenses.txt")
    val task = target.tasks.register("snapshotRuntimeLicenses") {
        group = "verification"
        outputs.file(snapshot)
        outputs.upToDateWhen { false }
        doLast {
            val rows = sortedSetOf<String>()
            for (name in names) {
                val graph = target.configurations.getByName(name).incoming.resolutionResult
                val unresolved = graph.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.UnresolvedDependencyResult>()
                check(unresolved.isEmpty()) { "$module:$name unresolved: $unresolved" }
                for (component in graph.allComponents) {
                    val id = component.id
                    if (id is org.gradle.api.artifacts.component.ProjectComponentIdentifier) continue
                    check(id is org.gradle.api.artifacts.component.ModuleComponentIdentifier) { "Unregistered runtime $id" }
                    rows += "$module:$name ${id.group}:${id.module}:${id.version}"
                }
            }
            val file = snapshot.get().asFile
            file.parentFile.mkdirs()
            file.writeText(rows.joinToString("\n", postfix = "\n"))
        }
    }
    task to snapshot
}
project(":pc").tasks.withType<Test>().configureEach {
    licenseSnapshots.forEach { (task, snapshot) ->
        dependsOn(task)
        inputs.file(snapshot)
    }
    systemProperty("reforge.runtimeSnapshot", licenseSnapshots.joinToString(File.pathSeparator) { it.second.get().asFile.absolutePath })
}
