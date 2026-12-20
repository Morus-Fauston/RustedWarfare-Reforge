// Test-only launcher and observer. No production configuration consumes these classes.
val ledgerLibraries = configurations.create("ledgerLibraries") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
    }
}
dependencies {
    add(ledgerLibraries.name, "org.apiguardian:apiguardian-api:1.1.2")
    add(ledgerLibraries.name, "org.junit.platform:junit-platform-launcher:1.10.1")
    add(ledgerLibraries.name, "org.junit.jupiter:junit-jupiter-params:5.10.1")
    add(ledgerLibraries.name, "org.junit.jupiter:junit-jupiter-engine:5.10.1")
}
val ledgerClasses = tasks.register<JavaCompile>("compileTestLedger") {
    source(fileTree("../SimulationTest/ci/junit") { include("**/*.java") })
    classpath = ledgerLibraries
    sourceCompatibility = "17"
    targetCompatibility = "17"
    options.release.set(17)
    options.encoding = "UTF-8"
    destinationDirectory.set(layout.buildDirectory.dir("ledger/classes"))
}
val observers = files(ledgerClasses.flatMap { it.destinationDirectory }, "../SimulationTest/ci/services", ledgerLibraries)
val invocation = providers.systemProperty("ledger.invocation").orNull
val runRoot = invocation?.let {
    require(it.matches(Regex("[a-f0-9]{32}")))
    layout.buildDirectory.dir("ledger/runs/$it").get().asFile
}
val ledgerTag = System.getProperty("ledger.tag", "regular")
val ledgerTags = setOf("heavy-bench", "long-scenario", "gl-visual")
require(ledgerTag == "regular" || ledgerTag in ledgerTags)

val quickModules = System.getProperty("ledger.quick")?.split(",").orEmpty()
val quickPlan = if (quickModules.isEmpty()) null else tasks.register<Exec>("prepareQuickSelection") {
    val run = requireNotNull(runRoot)
    require(quickModules.all { name -> rootProject.subprojects.any { it.name == name } })
    dependsOn(quickModules.map { ":$it:discoverTests" })
    workingDir(rootDir.resolve("../SimulationTest/ci"))
    commandLine(requireNotNull(System.getProperty("ledger.python")), "-B", "-c",
        "from public_batch import prepare_quick, Path, sys; prepare_quick(Path(sys.argv[1]))", run.path)
}

subprojects {
    val module = project
    configurations.matching { it.name == "testCompileOnly" }.all {
        module.dependencies.add(name, rootProject.files(ledgerClasses.flatMap { it.destinationDirectory }))
    }
    val taskName = if (module.name == "android") "testDebugUnitTest" else "test"
    // AGP assigns the final Debug classpath in its task creation action.
    gradle.projectsEvaluated { module.tasks.named<Test>(taskName).get().apply {
        if (runRoot == null) return@apply
        val dir = requireNotNull(runRoot).resolve(module.name)
        val classes = dir.resolve("classes.txt")
        val quick = module.name in quickModules
        if (quick) dependsOn(requireNotNull(quickPlan)) else if (!classes.isFile) return@apply
        classpath = classpath + observers
        systemProperty("junit.jupiter.extensions.autodetection.enabled", "true")
        systemProperty("ledger.invocation", requireNotNull(invocation))
        systemProperty("ledger.output", dir.resolve("actual").path)
        useJUnitPlatform {
            excludeTags.clear()
            includeTags.clear()
            if (ledgerTag == "regular") excludeTags(*ledgerTags.toTypedArray()) else includeTags(ledgerTag)
        }
        fun selectClasses() {
            val picked = classes.readLines().filter(String::isNotBlank)
            check(picked.isNotEmpty())
            filter.setIncludePatterns(*picked.toTypedArray())
        }
        if (!quick) selectClasses()
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Fresh invocation receipts") { true }
        doFirst {
            if (quick) {
                selectClasses()
                systemProperty("ledger.invocation", dir.parentFile.resolve("execution.txt").readText())
            }
            check(classpath.files.containsAll(observers.files)) { "Missing JUnit observer on $path" }
            check(dir.resolve("actual").mkdir())
        }
    } }
    tasks.register<JavaExec>("discoverTests") {
        val test = module.tasks.named<Test>(taskName).get()
        val dirs = test.testClassesDirs
        dependsOn(dirs, test.classpath, ledgerClasses)
        classpath = observers + test.classpath + dirs
        mainClass.set("verification.Inventory")
        maxHeapSize = "384m"
        jvmArgs("-XX:ActiveProcessorCount=2")
        doFirst {
            args = listOf(requireNotNull(runRoot).resolve("${module.name}/plan.tsv").path) + dirs.files.map { it.path }
        }
    }
}
