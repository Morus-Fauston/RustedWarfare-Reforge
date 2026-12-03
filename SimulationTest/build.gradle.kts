import java.lang.management.ManagementFactory
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

plugins {
    kotlin("jvm") version "2.3.20"
    application
}

abstract class SimulationLowMemoryTestGateService : BuildService<BuildServiceParameters.None>

val simulationHostMemoryGiB: Double? = run {
    val override = providers.systemProperty("reforge.host.memory.gib").orNull
        ?: providers.environmentVariable("REFORGE_HOST_MEMORY_GIB").orNull
    override?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        ?: (ManagementFactory.getOperatingSystemMXBean()
            as? com.sun.management.OperatingSystemMXBean)
            ?.totalMemorySize
            ?.takeIf { it > 0L }
            ?.let { it / (1024.0 * 1024.0 * 1024.0) }
}
val simulationMaxConcurrentTestTasks: Int? = when {
    simulationHostMemoryGiB != null && simulationHostMemoryGiB <= 18.0 -> 1
    simulationHostMemoryGiB != null && simulationHostMemoryGiB < 28.0 -> 2
    else -> null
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
    jvmArgs("-XX:MaxMetaspaceSize=160m", "-XX:ReservedCodeCacheSize=160m")
    val hostMemoryGiB: Double? = run {
        val override = providers.systemProperty("reforge.host.memory.gib").orNull
            ?: providers.environmentVariable("REFORGE_HOST_MEMORY_GIB").orNull
        override?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            ?: (ManagementFactory.getOperatingSystemMXBean()
                as? com.sun.management.OperatingSystemMXBean)
                ?.totalMemorySize
                ?.takeIf { it > 0L }
                ?.let { it / (1024.0 * 1024.0 * 1024.0) }
    }
    val memCap = when {
        hostMemoryGiB != null && hostMemoryGiB <= 12.0 -> 1
        hostMemoryGiB != null && hostMemoryGiB <= 18.0 -> 2
        hostMemoryGiB != null && hostMemoryGiB < 28.0 -> 3
        else -> 4
    }
    val defaultForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, memCap)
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
