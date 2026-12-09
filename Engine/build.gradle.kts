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

val detectedHostMemoryGiB: Double? = run {
    val override = providers.systemProperty("reforge.host.memory.gib").orNull
        ?: providers.environmentVariable("REFORGE_HOST_MEMORY_GIB").orNull
    override?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        ?: osBean?.totalMemorySize?.takeIf { it > 0L }?.let { it / (1024.0 * 1024.0 * 1024.0) }
}
val detectedAvailMemoryGiB: Double? = run {
    val override = providers.systemProperty("reforge.host.avail.memory.gib").orNull
        ?: providers.environmentVariable("REFORGE_HOST_AVAIL_MEMORY_GIB").orNull
    override?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
        ?: osBean?.freeMemorySize?.takeIf { it >= 0L }?.let { it / (1024.0 * 1024.0 * 1024.0) }
}
val requestedTestIntensity: String = (
    providers.gradleProperty("reforge.test.intensity").orNull
        ?: providers.systemProperty("reforge.test.intensity").orNull
        ?: providers.environmentVariable("REFORGE_TEST_INTENSITY").orNull
        ?: "auto"
    ).trim().lowercase()
val onBattery: Boolean = parseTruthyFlag(providers.environmentVariable("REFORGE_HOST_ON_BATTERY").orNull)
val powerSaver: Boolean = parseTruthyFlag(providers.environmentVariable("REFORGE_HOST_POWER_SAVER").orNull)

val effectiveTestIntensity: String = when {
    isCloudCi -> "cloud"
    requestedTestIntensity in listOf("eco", "balanced", "full") -> requestedTestIntensity
    onBattery || powerSaver -> "eco"
    detectedHostMemoryGiB != null && detectedHostMemoryGiB <= 16.0 -> "eco"
    detectedAvailMemoryGiB != null && detectedAvailMemoryGiB < 8.0 -> "eco"
    else -> "balanced"
}

val maxConcurrentTestTasks: Int? = when (effectiveTestIntensity) {
    "cloud" -> null
    "eco" -> 1
    "full" -> 3
    else -> if (detectedHostMemoryGiB != null && detectedHostMemoryGiB <= 12.0) 1 else 2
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
        val moduleBaseline = detektConfigDir.resolve("baseline-${project.name}.xml")
        if (project.name != "research" && moduleBaseline.isFile) {
            baseline.set(moduleBaseline)
        }
        source.setFrom(
            files("src/main/kotlin", "src/main/java").filter { it.isDirectory },
        )
    }
    if (project.name != "research") {
        val moduleBaseline = detektConfigDir.resolve("baseline-${project.name}.xml")
        tasks.withType<dev.detekt.gradle.DetektCreateBaselineTask>().configureEach {
            baseline.set(moduleBaseline)
        }
    }
}
