plugins {
    kotlin("jvm")
    application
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
    implementation(project(":client"))
    implementation("com.badlogicgames.gdx:gdx-backend-lwjgl3:1.13.1")
    runtimeOnly("com.badlogicgames.gdx:gdx-platform:1.13.1:natives-desktop")
    runtimeOnly("com.badlogicgames.gdx:gdx-freetype-platform:1.13.1:natives-desktop")
    testImplementation(kotlin("test"))
}

// White-box GL/desktop test suites live in :pc solely for LWJGL3 backend access; keep production
// :pc/src/main strictly isolated from :client internals while allowing :pc/src/test white-box access.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    val clientMainClasses = project(":client").tasks.named("compileKotlin").map { it.outputs.files }
    val clientJar = project(":client").tasks.named("jar").map { it.outputs.files }
    friendPaths.from(clientMainClasses, clientJar)
}

application {
    mainClass.set("com.rustedwarfare.reforge.pc.WindowsLauncherKt")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

// Java expands this JAR wildcard itself, avoiding cmd's limit for deeply nested Windows installs.
tasks.named<org.gradle.jvm.application.tasks.CreateStartScripts>("startScripts") {
    doLast {
        val generated = windowsScript.readText()
        val assignment = Regex("(?m)^set CLASSPATH=[^\\r\\n]*")
        check(assignment.findAll(generated).count() == 1) { "Expected one Windows classpath assignment" }
        windowsScript.writeText(generated.replace(assignment) { "set CLASSPATH=%APP_HOME%\\lib\\*" })
    }
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir.parentFile
}

tasks.test {
    useJUnitPlatform {
        val includeGl = providers.systemProperty("includeGlVisual").orNull
        val enableGlVisual = includeGl != null && !includeGl.equals("false", ignoreCase = true)
        if (System.getProperty("development.selection") == null && !enableGlVisual) {
            excludeTags("gl-visual")
        }
    }
    maxHeapSize = "768m"
    jvmArgs(
        "-XX:MaxMetaspaceSize=160m",
        "-XX:ReservedCodeCacheSize=160m",
        "-XX:ActiveProcessorCount=2",
        "-XX:ParallelGCThreads=2",
        "-XX:ConcGCThreads=1",
        "-XX:CICompilerCount=2",
    )
    // PC tests stay serial to avoid shared desktop/audio/resource-pack fixture contention.
    // Recycle the worker periodically so cumulative LWJGL3/GLFW/FreeType & Steam-pack tests stay within 768m.
    maxParallelForks = 1
    forkEvery = 25L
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
        .filter {
            it.startsWith("eng.p026.") ||
                it.startsWith("eng.p025.") ||
                it.startsWith("eng.p024.") ||
                it.startsWith("eng.p023.") ||
                it.startsWith("cohort.visual.")
        }
        .forEach { key ->
            System.getProperty(key)?.takeIf { it.isNotBlank() }?.let { systemProperty(key, it) }
        }
}

// Self-owned, paired scene inputs travel with the installed PC application.
distributions {
    create("engineOnly") {
        distributionBaseName.set("reforge-engine")
        contents {
            from(tasks.named("startScripts")) { into("bin") }
            from(tasks.named("jar")) { into("lib") }
            from(configurations.runtimeClasspath) { into("lib") }
        }
    }
    main {
        contents {
            from(rootProject.projectDir.parentFile.resolve("SimulationTest/public/scenarios")) {
                include("phase-five-*.json")
                include("phase-six-a-*.json")
                include("phase-seven-camera.json")
                into("test-scenarios/scenarios")
            }
            from(rootProject.projectDir.parentFile.resolve("SimulationTest/public/inputs/phase-five-sandbox")) {
                into("test-scenarios/inputs/phase-five-sandbox")
            }
            from(rootProject.projectDir.parentFile.resolve("SimulationTest/public/inputs/phase-six-a-sandbox")) {
                into("test-scenarios/inputs/phase-six-a-sandbox")
            }
            from(rootProject.projectDir.parentFile.resolve("Engine/core/src/main/resources/content/reforge-core")) {
                into("test-scenarios/inputs/reforge-core")
            }
            from(rootProject.projectDir.parentFile.resolve("SimulationTest/public/inputs/phase-seven-sandbox")) {
                into("test-scenarios/inputs/phase-seven-sandbox")
            }
            from(rootProject.projectDir.parentFile.resolve("SimulationTest/public/contracts")) {
                include("phase-five-*.json")
                include("phase-six-a-*.json")
                into("test-scenarios/contracts")
            }
            from(rootProject.projectDir.parentFile.resolve("SimulationTest/public/scenarios/dual-ship-production.json")) {
                into("test-scenarios/scenarios")
            }
            from(rootProject.projectDir.parentFile.resolve("SimulationTest/public/contracts/dual-ship-production.json")) {
                into("test-scenarios/contracts")
            }
            from(rootProject.projectDir.parentFile.resolve("SimulationTest/public/inputs/author-naval-chain/json")) {
                into("test-scenarios/inputs/author-naval-chain/json")
            }
        }
    }
}
