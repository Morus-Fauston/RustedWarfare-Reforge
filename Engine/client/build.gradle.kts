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
    api(project(":core"))
    api("com.badlogicgames.gdx:gdx:1.13.1")
    api("com.badlogicgames.gdx:gdx-freetype:1.13.1")
    implementation("org.hjson:hjson:3.1.0")
    testImplementation(kotlin("test"))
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
    val configuredForks = providers.gradleProperty("client.test.maxParallelForks")
        .orElse(providers.systemProperty("client.test.maxParallelForks"))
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
}
