import java.lang.management.ManagementFactory
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

plugins {
    kotlin("jvm") version "2.3.20"
    application
}

abstract class SimulationLowMemoryTestGateService : BuildService<BuildServiceParameters.None>

fun parseTruthyFlag(value: String?): Boolean {
    val cleaned = value?.trim()?.lowercase() ?: return false
    return cleaned == "1" || cleaned == "true" || cleaned == "yes" || cleaned == "on"
}

val simulationIsCloudCi: Boolean = providers.environmentVariable("GITHUB_ACTIONS").orNull == "true"
val simulationOsBean = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean

val simulationHostMemoryGiB: Double? = run {
    val override = providers.systemProperty("reforge.host.memory.gib").orNull
        ?: providers.environmentVariable("REFORGE_HOST_MEMORY_GIB").orNull
    override?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        ?: simulationOsBean?.totalMemorySize?.takeIf { it > 0L }?.let { it / (1024.0 * 1024.0 * 1024.0) }
}
val simulationAvailMemoryGiB: Double? = run {
    val override = providers.systemProperty("reforge.host.avail.memory.gib").orNull
        ?: providers.environmentVariable("REFORGE_HOST_AVAIL_MEMORY_GIB").orNull
    override?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
        ?: simulationOsBean?.freeMemorySize?.takeIf { it >= 0L }?.let { it / (1024.0 * 1024.0 * 1024.0) }
}
val simulationRequestedIntensity: String = (
    providers.gradleProperty("reforge.test.intensity").orNull
        ?: providers.systemProperty("reforge.test.intensity").orNull
        ?: providers.environmentVariable("REFORGE_TEST_INTENSITY").orNull
        ?: "auto"
    ).trim().lowercase()
val simulationOnBattery: Boolean = parseTruthyFlag(providers.environmentVariable("REFORGE_HOST_ON_BATTERY").orNull)
val simulationPowerSaver: Boolean = parseTruthyFlag(providers.environmentVariable("REFORGE_HOST_POWER_SAVER").orNull)

val simulationEffectiveIntensity: String = when {
    simulationIsCloudCi -> "cloud"
    simulationRequestedIntensity in listOf("eco", "balanced", "full") -> simulationRequestedIntensity
    simulationOnBattery || simulationPowerSaver -> "eco"
    simulationHostMemoryGiB != null && simulationHostMemoryGiB <= 16.0 -> "eco"
    simulationAvailMemoryGiB != null && simulationAvailMemoryGiB < 8.0 -> "eco"
    else -> "balanced"
}

val simulationMaxConcurrentTestTasks: Int? = when (simulationEffectiveIntensity) {
    "cloud" -> null
    "eco" -> 1
    "full" -> 3
    else -> if (simulationHostMemoryGiB != null && simulationHostMemoryGiB <= 12.0) 1 else 2
}
if (simulationMaxConcurrentTestTasks != null) {
    val lowMemGate = gradle.sharedServices.registerIfAbsent(
        "simulationLowMemoryTestGate",
        SimulationLowMemoryTestGateService::class.java,
    ) {
        maxParallelUsages.set(simulationMaxConcurrentTestTasks)
    }
    allprojects {
        tasks.withType<Test>().configureEach {
            usesService(lowMemGate)
        }
    }
}
kotlin {
    jvmToolchain(25)
    compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 }
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
dependencies {
    implementation(project(":core"))
    implementation(project(":client"))
    implementation(project(":pc"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation(kotlin("test"))
}
application {
    mainClass.set("com.rustedwarfare.reforge.testing.MainKt")
    applicationDefaultJvmArgs = listOf(
        "-Xmx512m",
        "-XX:MaxMetaspaceSize=128m",
        "-XX:ReservedCodeCacheSize=64m",
        "-XX:MaxDirectMemorySize=32m",
        "-XX:MaxHeapFreeRatio=35",
        "-XX:MinHeapFreeRatio=15",
        "-XX:ActiveProcessorCount=2",
        "-XX:ParallelGCThreads=2",
        "-XX:ConcGCThreads=1",
        "-XX:CICompilerCount=2",
    )
}
// Windows cmd expands every absolute JAR path before Java starts. Keep deep installs below its line limit.
tasks.named<org.gradle.jvm.application.tasks.CreateStartScripts>("startScripts") {
    doLast {
        val generated = windowsScript.readText()
        val assignment = Regex("(?m)^set CLASSPATH=[^\\r\\n]*")
        check(assignment.findAll(generated).count() == 1) { "Expected one Windows classpath assignment" }
        windowsScript.writeText(generated.replace(assignment) { "set CLASSPATH=%APP_HOME%\\lib\\*" })
    }
}
subprojects {
    layout.buildDirectory.set(rootProject.layout.buildDirectory.dir(name))
}
gradle.projectsEvaluated {
    val publicInputs = System.getProperty("public.inputs.dir")
    if (publicInputs != null) {
        allprojects {
            tasks.withType<Test>().configureEach {
                systemProperty("p001.inputs.dir", publicInputs)
                systemProperty("public.fixtures.dir", rootProject.file("public/inputs").absolutePath)
                systemProperty("repo.root", rootProject.projectDir.parentFile.absolutePath)
            }
        }
    }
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
    val intensityCap = when (simulationEffectiveIntensity) {
        "cloud" -> 1
        "eco" -> if (simulationHostMemoryGiB != null && simulationHostMemoryGiB <= 12.0) 1 else 2
        "full" -> if (simulationHostMemoryGiB != null && simulationHostMemoryGiB < 28.0) 3 else 4
        else -> 2
    }
    val defaultForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, intensityCap)
    val configuredForks = providers.gradleProperty("tools.test.maxParallelForks")
        .orElse(providers.systemProperty("tools.test.maxParallelForks"))
        .map { it.toInt().coerceAtLeast(1) }
        .orElse(defaultForks)
    maxParallelForks = configuredForks.get()
    systemProperty("repo.root", System.getProperty("repo.root") ?: projectDir.parentFile.absolutePath)
    System.getProperty("evidence.dir")?.let { systemProperty("evidence.dir", it) }
}

// Separate accepted P001 suite entry; the existing run/compare CLI stays unchanged.
tasks.register<JavaExec>("p001Suite") {
    group = "verification"
    description = "Run the accepted P001 self-behavior suite with explicit repo-root and immutable batches"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.rustedwarfare.reforge.testing.p001.P001SuiteMainKt")
    jvmArgs("-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
}

tasks.register<JavaExec>("diagnosticBaselineCapture") {
    group = "verification"
    description = "Run offline diagnostic baseline capture and render 2s stall-highlighted contact sheets"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.rustedwarfare.reforge.testing.DiagnosticBaselineCaptureMainKt")
    jvmArgs("-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
}

tasks.register<JavaExec>("movementProbe") {
    group = "verification"
    description = "Run second-level movement micro-benchmark & 2s stall-highlighted contact sheet probe"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.rustedwarfare.reforge.testing.MovementMicroProbeMainKt")
    jvmArgs("-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
}
