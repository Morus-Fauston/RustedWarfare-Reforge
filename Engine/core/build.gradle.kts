import java.lang.management.ManagementFactory

plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation("org.hjson:hjson:3.1.0")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "768m"
    jvmArgs(
        "-XX:MaxMetaspaceSize=160m",
        "-XX:ReservedCodeCacheSize=160m",
        "-XX:ActiveProcessorCount=2",
        "-XX:ParallelGCThreads=2",
        "-XX:ConcGCThreads=1",
        "-XX:CICompilerCount=2",
    )
    val isCloudCi = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
    val osBean = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
    val hostMemoryGiB: Double? = run {
        val override = providers.systemProperty("reforge.host.memory.gib").orNull
            ?: providers.environmentVariable("REFORGE_HOST_MEMORY_GIB").orNull
        override?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            ?: osBean?.totalMemorySize?.takeIf { it > 0L }?.let { it / (1024.0 * 1024.0 * 1024.0) }
    }
    val availMemoryGiB: Double? = run {
        val override = providers.systemProperty("reforge.host.avail.memory.gib").orNull
            ?: providers.environmentVariable("REFORGE_HOST_AVAIL_MEMORY_GIB").orNull
        override?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
            ?: osBean?.freeMemorySize?.takeIf { it >= 0L }?.let { it / (1024.0 * 1024.0 * 1024.0) }
    }
    val requestedIntensity = (
        providers.gradleProperty("reforge.test.intensity").orNull
            ?: providers.systemProperty("reforge.test.intensity").orNull
            ?: providers.environmentVariable("REFORGE_TEST_INTENSITY").orNull
            ?: "auto"
        ).trim().lowercase()
    fun truthy(v: String?) = v?.trim()?.lowercase() in setOf("1", "true", "yes", "on")
    val effectiveIntensity = when {
        isCloudCi -> "cloud"
        requestedIntensity in setOf("eco", "balanced", "full") -> requestedIntensity
        truthy(providers.environmentVariable("REFORGE_HOST_ON_BATTERY").orNull) ||
            truthy(providers.environmentVariable("REFORGE_HOST_POWER_SAVER").orNull) -> "eco"
        hostMemoryGiB != null && hostMemoryGiB <= 16.0 -> "eco"
        availMemoryGiB != null && availMemoryGiB < 8.0 -> "eco"
        else -> "balanced"
    }
    val intensityCap = when (effectiveIntensity) {
        "cloud" -> 1
        "eco" -> if (hostMemoryGiB != null && hostMemoryGiB <= 12.0) 1 else 2
        "full" -> if (hostMemoryGiB != null && hostMemoryGiB < 28.0) 3 else 4
        else -> 2
    }
    val defaultForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, intensityCap)
    val configuredForks = providers.gradleProperty("core.test.maxParallelForks")
        .orElse(providers.systemProperty("core.test.maxParallelForks"))
        .map { it.toInt().coerceAtLeast(1) }
        .orElse(defaultForks)
    maxParallelForks = configuredForks.get()
    val repoRoot = rootProject.projectDir.parentFile
    val privateP001 = repoRoot.resolve("TestLab/local/P001-移动沙盒输入")
    val fallbackP001 = repoRoot.resolve("SimulationTest/public/inputs/content-movement-knowledge/P001-移动沙盒输入")
    systemProperty(
        "p001.inputs.dir",
        System.getProperty("p001.inputs.dir")
            ?: (if (privateP001.isDirectory) privateP001 else fallbackP001).absolutePath,
    )
    systemProperty(
        "public.fixtures.dir",
        System.getProperty("public.fixtures.dir")
            ?: repoRoot.resolve("SimulationTest/public/inputs").absolutePath,
    )
    systemProperty(
        "repo.root",
        System.getProperty("repo.root") ?: repoRoot.absolutePath,
    )
    System.getProperties().stringPropertyNames()
        .filter { it.startsWith("eng.p026.") }
        .forEach { key -> System.getProperty(key)?.let { systemProperty(key, it) } }
}
