plugins {
    kotlin("jvm")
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
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.10.1")
    testImplementation(project(":core"))
    testImplementation(project(":client"))
    testImplementation(project(":pc"))
    testImplementation(testFixtures(project(":core")))
    testImplementation(testFixtures(project(":client")))
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
}

tasks.withType<Test>().configureEach {
    dependsOn(":verifyFixturePlan")
    inputs.dir(rootProject.file("../SimulationTest/public"))
    useJUnitPlatform {
        when (providers.systemProperty("scenario.tier").getOrElse("short")) {
            "short" -> excludeTags("long-scenario")
            "long" -> includeTags("long-scenario")
            "all" -> Unit
            else -> error("Invalid scenario tier")
        }
    }
    maxHeapSize = "768m"
    maxParallelForks = providers.gradleProperty("scenario-test.test.maxParallelForks")
        .orElse(providers.systemProperty("scenario-test.test.maxParallelForks"))
        .map { it.toInt().coerceAtLeast(1) }.getOrElse(2)
    for (key in listOf("suite", "tier", "backend", "cases", "allFormats", "measureWrites", "shards", "shard")) {
        val name = "scenario.$key"
        providers.systemProperty(name).orNull?.let { systemProperty(name, it) }
    }
    systemProperty("factory.pressure", providers.systemProperty("factory.pressure").getOrElse("false"))
    testLogging.showStandardStreams = true
    jvmArgs("-XX:ActiveProcessorCount=2", "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1", "-XX:CICompilerCount=2")
    systemProperty("verify.cleanup.failure", providers.systemProperty("verify.cleanup.failure").getOrElse("false"))
}
