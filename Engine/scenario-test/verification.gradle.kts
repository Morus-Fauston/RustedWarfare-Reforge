import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import org.gradle.process.JavaForkOptions

// Only paths below the owning build directory are disposable.
fun checkedDirectory(build: File, taskName: String): File {
    val parent = build.toPath().toAbsolutePath().normalize().resolve("test-tmp")
    val path = parent.resolve(taskName).normalize()
    require(path.parent == parent && path.fileName.toString() == taskName)
    for (part in listOf(build.toPath(), parent, path)) {
        if (Files.exists(part, LinkOption.NOFOLLOW_LINKS)) {
            require(!Files.isSymbolicLink(part) && part.toRealPath() == part.toAbsolutePath().normalize()) {
                "Refusing redirected build directory: $part"
            }
        }
    }
    return path.toFile().canonicalFile
}

fun Project.manageScratch(task: Task) {
    val build = layout.buildDirectory.get().asFile
    val dir = checkedDirectory(build, task.name)
    fun clean() {
        check(checkedDirectory(build, task.name) == dir)
        delete(dir)
        check(!dir.exists()) { "Failed to clean $dir" }
    }
    val cleanup = tasks.register("cleanScratchFor" + task.name.replaceFirstChar { it.uppercase() }) {
        onlyIf { dir.exists() }
        doLast { clean() }
    }
    task.finalizedBy(cleanup)
    val fork = task as JavaForkOptions
    fork.systemProperty("java.io.tmpdir", dir.path)
    listOf("TEMP", "TMP", "TMPDIR").forEach { fork.environment(it, dir.path) }
    task.doFirst {
        clean()
        check(dir.mkdirs() && dir.toPath().toRealPath() == dir.toPath())
    }
}

data class FixturePlan(val scope: String, val suite: String, val root: File, val digest: String)

val platform = "content-movement-knowledge/P001-移动沙盒输入"
val formats = "three-format-tanks/ini"
val suites = mapOf("platform-basics" to platform, "content-three-formats" to formats)

// Workers read both a selected suite directory and sibling content through public.fixtures.dir.
data class FixtureSnapshot(val root: File, val members: Set<String>, val digest: String)

fun snapshot(root: File): FixtureSnapshot {
    val canonical = root.toPath().toRealPath()
    require(canonical == root.toPath().toAbsolutePath().normalize()) { "Redirected fixture $root" }
    val files = Files.walk(canonical).use { stream ->
        stream.iterator().asSequence().onEach {
            require(!Files.isSymbolicLink(it) && it.toRealPath() == it) { "Redirected fixture member $it" }
        }.filter { Files.isRegularFile(it) }.associateBy { it.toFile().relativeTo(root).invariantSeparatorsPath }
    }
    val hash = MessageDigest.getInstance("SHA-256")
    val content = MessageDigest.getInstance("SHA-256")
    files.toSortedMap().forEach { (name, file) ->
        hash.update(name.toByteArray())
        hash.update(0.toByte())
        hash.update(content.digest(Files.readAllBytes(file)))
    }
    return FixtureSnapshot(root, files.keys, hash.digest().joinToString("") { "%02x".format(it) })
}

val platformFiles = listOf(
    "maps/p001-controlled.tmx", "units/weaponless_tank.ini",
    "tilesets/p001-ground.tsx", "tilesets/p001-rock.tsx", "assets/unit.png", "assets/rock.png", "assets/ground.png",
    "negative/L01.ini", "negative/L02a.tmx", "negative/L02b.ini", "negative/L03a.ini",
    "negative/L03b.tmx", "negative/L03c.tmx", "negative/L03c.tsx",
)
val images = listOf("units/tank_dead.png", "units/tank_turret.png", "units/tank.png")
fun tankFiles(format: String) = images + listOf(
    "combat.properties", "maps/p001-controlled.tmx", "assets/terrain.png", "units/tank.$format",
)
val formatFiles = listOf("ini", "json", "hjson").flatMap { format ->
    tankFiles(format).map { "three-format-tanks/$format/$it" }
} + images.map { "production-combat/combat/$it" }

fun fixturePlan(inputs: FixtureSnapshot, scope: String, suite: String, requested: File?): FixturePlan {
    val relative = suites.getValue(suite)
    val expected = inputs.root.resolve(relative)
    if (scope == "PUBLIC") {
        require(requested == null || requested.absoluteFile.normalize() == expected) { "Public fixture outside suite $suite" }
        val required = if (relative == platform) platformFiles.map { "$relative/$it" } else formatFiles
        require(inputs.members.containsAll(required)) { "Missing $suite fixtures: ${required - inputs.members}" }
        return FixturePlan(scope, suite, expected, inputs.digest)
    }
    require(scope == "PRIVATE")
    val privateInputs = snapshot(requireNotNull(requested) { "Private scope requires an explicit fixture root" })
    val required = if (relative == platform) platformFiles else tankFiles("ini")
    require(privateInputs.members.containsAll(required)) { "Missing $suite private fixtures" }
    val digest = MessageDigest.getInstance("SHA-256").digest((inputs.digest + privateInputs.digest).toByteArray())
    return FixturePlan(scope, suite, privateInputs.root, digest.joinToString("") { "%02x".format(it) })
}

val repository = rootDir.parentFile.canonicalFile
val publicInputs = repository.resolve("SimulationTest/public/inputs")
// The planner enumerates the public tree again with the same nanosecond clock as
// the launcher. Java FileTime can truncate NTFS timestamps on some JDKs.
fun quickSnapshot(run: String): FixtureSnapshot {
    require(run.matches(Regex("[a-f0-9]{32}")))
    require(System.getenv("CI").isNullOrBlank() && System.getenv("GITHUB_ACTIONS").isNullOrBlank())
    require(System.getProperty("fixture.scope") == "PUBLIC")
    val file = layout.buildDirectory.file("ledger/runs/$run/inputs.txt").get().asFile
    val rows = file.readLines()
    require(rows[0] == System.getProperty("fixture.metadata") && rows[1] == System.getProperty("fixture.digest"))
    require(rows.take(2).all { it.matches(Regex("[a-f0-9]{64}")) })
    return FixtureSnapshot(publicInputs, rows.drop(2).toSet(), rows[1])
}

val quickRun = System.getProperty("fixture.metadata")?.let { requireNotNull(System.getProperty("ledger.invocation")) }
val publicSnapshot by lazy { quickRun?.let { quickSnapshot(it) } ?: snapshot(publicInputs) }
val verifyPublicInputs = tasks.register("verifyPublicInputsAfterTests") {
    doLast {
        check(snapshot(publicInputs).digest == publicSnapshot.digest) { "Public fixtures changed during execution" }
    }
}

fun Test.bindFixtures() {
    // Bytecode guards and scratch checks must inspect this build, including isolated runs.
    for (module in rootProject.subprojects) {
        systemProperty("reforge.buildDir." + module.name, module.layout.buildDirectory.get().asFile.path)
    }
    val injected = systemProperties["p001.inputs.dir"]?.toString()
    val workflow = repository.resolve("SimulationTest/tools/workflow_gradle.init.gradle")
    val privateWorkflow = project.name == "core" && injected != null &&
        gradle.startParameter.initScripts.any { it.canonicalFile == workflow } &&
        System.getProperty("workflow.root")?.let { File(it).canonicalFile } == repository &&
        System.getProperty("workflow.run.dir") != null
    val scope = System.getProperty("fixture.scope", if (privateWorkflow) "PRIVATE" else "PUBLIC")
    require(scope in setOf("PUBLIC", "PRIVATE")) { "Unknown fixture scope $scope" }
    val privateDir = System.getProperty("fixture.private.dir")
    require(scope == "PUBLIC" || (System.getenv("CI") != "true" && System.getenv("GITHUB_ACTIONS") != "true"))
    require(scope == "PRIVATE" || privateDir == null) { "Private fixture root requires private scope" }
    val publicDir = System.getProperty("public.inputs.dir")
    require(scope == "PUBLIC" || publicDir == null) { "Public input supplied to private task" }
    val overrides = listOfNotNull(
        publicDir, System.getProperty("p001.inputs.dir"), injected, privateDir,
    ).map { File(it).absoluteFile.normalize() }.distinct()
    require(overrides.size <= 1) { "Conflicting fixture roots" }
    val requested = overrides.singleOrNull()
    systemProperty("reforge.testTaskName", name)
    val suite = systemProperties["fixture.suite"]?.toString() ?: System.getProperty("fixture.suite") ?: if (requested == publicInputs.resolve(formats)) {
        "content-three-formats"
    } else "platform-basics"
    for ((key, expected) in mapOf("public.fixtures.dir" to publicInputs, "repo.root" to repository)) {
        listOfNotNull(System.getProperty(key), systemProperties[key]?.toString()).forEach {
            require(File(it).absoluteFile.normalize() == expected) { "Unexpected $key" }
        }
        systemProperty(key, expected.path)
    }
    if (quickRun == null && System.getProperty("ledger.invocation") != null) finalizedBy(verifyPublicInputs)
    val plan by lazy { fixturePlan(publicSnapshot, scope, suite, requested) }
    inputs.property("fixture.identity", project.provider { plan.toString() })
    systemProperty("p001.inputs.dir", (requested ?: publicInputs.resolve(suites.getValue(suite))).path)
    systemProperty("fixture.scope", scope)
    systemProperty("fixture.suite", suite)
    val receipt = project.layout.buildDirectory.file("reports/fixtures/$name.txt")
    outputs.file(receipt)
    doFirst {
        check(publicInputs.toPath().toRealPath() == publicInputs.toPath())
        check(systemProperties["repo.root"] == repository.path)
        check(systemProperties["public.fixtures.dir"] == publicInputs.path)
        check(systemProperties["p001.inputs.dir"] == plan.root.path)
        systemProperty("fixture.digest", plan.digest)
        val file = receipt.get().asFile
        file.parentFile.mkdirs()
        file.writeText("$plan\n")
        logger.lifecycle("$path $plan")
    }
}

gradle.projectsEvaluated {
    rootProject.allprojects.forEach { module ->
        module.tasks.withType<Test>().toList().forEach {
            it.bindFixtures()
            module.manageScratch(it)
        }
        module.tasks.withType<JavaExec>().toList().forEach { module.manageScratch(it) }
    }
}

tasks.register("verifyFixturePlan") {
    group = "verification"
    doLast {
        val sandbox = Files.createTempDirectory(temporaryDir.toPath(), "fixtures-").toFile().canonicalFile
        try {
            val inputs = sandbox.resolve("SimulationTest/public/inputs")
            val target = inputs.resolve(platform)
            val other = sandbox.resolve("private")
            val sample = "units/weaponless_tank.ini"
            fun seed(file: File) {
                file.parentFile.mkdirs()
                file.writeText(file.name)
            }
            platformFiles.forEach { seed(target.resolve(it)); seed(other.resolve(it)) }
            formatFiles.forEach { seed(inputs.resolve(it)) }
            other.resolve(sample).appendText("# private")
            fun resolve(request: File?) = fixturePlan(snapshot(inputs), "PUBLIC", "platform-basics", request)
            val public = resolve(null)
            val privatePlan = fixturePlan(snapshot(inputs), "PRIVATE", "platform-basics", other)
            check(public.root == target && privatePlan.root == other && public.digest != privatePlan.digest)
            fun rejected(block: () -> Unit) {
                val failure = runCatching(block).exceptionOrNull()
                check(failure is IllegalArgumentException || failure is NoSuchFileException)
            }
            rejected { resolve(other) }
            fun threeFormats() = fixturePlan(snapshot(inputs), "PUBLIC", "content-three-formats", null)
            val first = threeFormats()
            val json = inputs.resolve("three-format-tanks/json/units/tank.json")
            json.appendText(" ")
            check(first.digest != threeFormats().digest) { "Sibling fixture change went undetected" }
            check(json.delete())
            rejected { threeFormats() }
            Files.createSymbolicLink(json.toPath(), other.resolve(sample).toPath())
            rejected { threeFormats() }
            Files.delete(json.toPath())
            check(target.resolve(sample).delete())
            rejected { resolve(null) }
            delete(target)
            rejected { resolve(null) }
        } finally {
            delete(sandbox)
        }
    }
}
