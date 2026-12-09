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
    implementation(project(":core"))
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
    val hostMemoryGiB: Double? = osBean?.totalMemorySize?.takeIf { it > 0L }?.let { it / (1024.0 * 1024.0 * 1024.0) }
    val defaultForks = when {
        isCloudCi -> 1
        hostMemoryGiB != null && hostMemoryGiB <= 16.0 -> 1
        else -> 2
    }
    maxParallelForks = defaultForks
    val repoRoot = rootProject.projectDir.parentFile
    systemProperty("repo.root", System.getProperty("repo.root") ?: repoRoot.absolutePath)
}

tasks.register("writeWorkerClasspath") {
    dependsOn(tasks.named("jar"))
    val runtimeCp = sourceSets.main.get().runtimeClasspath
    val outFile = layout.buildDirectory.file("research-worker.classpath")
    inputs.property("classpath", provider { runtimeCp.asPath })
    outputs.file(outFile)
    doLast {
        val target = outFile.get().asFile
        target.parentFile.mkdirs()
        target.writeText(runtimeCp.asPath, Charsets.UTF_8)
    }
}
