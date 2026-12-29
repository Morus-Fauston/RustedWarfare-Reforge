import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.FileVisitResult
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
    id("jvm-toolchains")
}

// Keep every private merge, packaging intermediate and APK outside public variant outputs.
providers.gradleProperty("privateBuildId").orNull?.let { id ->
    require(id.matches(Regex("rwre-private-[a-z0-9_]+")))
    layout.buildDirectory.set(layout.projectDirectory.dir("build/$id"))
}

val gdxVersion = "1.13.1"
val gdxAndroidNatives by configurations.creating {
    isTransitive = false
    isCanBeConsumed = false
}
val nativeAbis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")

abstract class ExtractGdxAndroidNatives : DefaultTask() {
    @get:InputFiles
    abstract val nativeJars: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun extract() {
        val abis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        nativeJars.files.forEach { nativeJar ->
            val abi = abis.single { nativeJar.name.endsWith("natives-$it.jar") }
            project.copy {
                from(project.zipTree(nativeJar))
                include("*.so")
                into(outputDirectory.get().dir(abi))
            }
        }
    }
}

abstract class StageSandboxAssets : DefaultTask() {
    @get:Input
    val relativePaths: List<String>
        get() = buildList {
            for (phase in listOf("P001-移动沙盒输入", "P002-知识沙盒输入")) {
                for (name in listOf("maps/p001-controlled.tmx", "tilesets/p001-ground.tsx",
                    "tilesets/p001-rock.tsx", "units/weaponless_tank.ini", "assets/ground.png", "assets/rock.png", "assets/unit.png")) {
                    add("$fixtureRoot/$phase/$name")
                }
            }
            add("$fixtureRoot/P002-知识沙盒输入/sandbox.properties")
        }

    private val fixtureRoot = "SimulationTest/public/inputs/content-movement-knowledge"

    @get:InputFiles
    abstract val inputFiles: ConfigurableFileCollection
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        val repository = project.rootProject.projectDir.parentFile.toPath().toRealPath()
        val sources = relativePaths.map { repository.resolve(it) }.toSet()
        require(inputFiles.files.map { it.toPath().toAbsolutePath().normalize() }.toSet() == sources) {
            "Expected the exact owned sandbox assets"
        }
        val root = outputDirectory.get().asFile.toPath().toAbsolutePath().normalize()
        val files = sources.associate { source ->
            checkPath(source)
            require(Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) { "Missing sandbox asset: $source" }
            root.resolve("p001/sandbox-inputs").resolve(repository.resolve(fixtureRoot).relativize(source)) to Files.readAllBytes(source)
        }
        val directories = mutableSetOf(root)
        files.keys.forEach { target ->
            var parent = target.parent
            while (parent.startsWith(root)) {
                directories.add(parent)
                parent = parent.parent
            }
        }
        checkPath(root)
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(directory: Path, attributes: BasicFileAttributes): FileVisitResult {
                    checkPath(directory)
                    require(directory in directories) { "Unknown sandbox directory: $directory" }
                    return FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    checkPath(file)
                    require(attributes.isRegularFile && files[file]?.contentEquals(Files.readAllBytes(file)) == true) {
                        "Unknown or changed sandbox file: $file"
                    }
                    return FileVisitResult.CONTINUE
                }
            })
        }
        // Validate the complete existing tree before creating any missing file.
        files.forEach { (target, bytes) ->
            checkPath(target)
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(target.parent)
                checkPath(target)
                Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS).use { it.write(bytes) }
            }
        }
    }

    private fun checkPath(path: Path) {
        var component: Path? = path
        while (component != null) {
            if (Files.exists(component, LinkOption.NOFOLLOW_LINKS)) {
                val attributes = Files.readAttributes(component, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                require(!attributes.isSymbolicLink && !attributes.isOther && component.toRealPath() == component) {
                    "Linked or noncanonical sandbox path: $component"
                }
            }
            component = component.parent
        }
    }
}

abstract class StageDefaultBaseContentAssets : DefaultTask() {
    private val packRelativeRoot = "Engine/core/src/main/resources/content/reforge-core"

    @get:InputFiles
    abstract val inputFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        val repository = project.rootProject.projectDir.parentFile.toPath().toRealPath()
        val sourceRoot = repository.resolve(packRelativeRoot)
        require(Files.isDirectory(sourceRoot, LinkOption.NOFOLLOW_LINKS)) {
            "Missing default base content pack directory: $sourceRoot"
        }
        val outRoot = outputDirectory.get().asFile.toPath().toAbsolutePath().normalize()
        if (Files.exists(outRoot, LinkOption.NOFOLLOW_LINKS)) {
            Files.walk(outRoot).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p ->
                    if (p != outRoot) Files.deleteIfExists(p)
                }
            }
        }
        Files.createDirectories(outRoot)
        val assetPackRoot = outRoot.resolve("default-base-pack/reforge-core")
        val manifestLines = mutableListOf<String>()
        val sourceFiles = Files.walk(sourceRoot).use { stream ->
            stream.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .sorted()
                .toList()
        }
        require(sourceFiles.isNotEmpty()) { "Expected non-empty default base content pack at $sourceRoot" }
        for (src in sourceFiles) {
            val rel = sourceRoot.relativize(src).toString().replace('\\', '/')
            require(!rel.contains("..") && !rel.contains("/Rusted Warfare/") && !rel.endsWith("/game-lib.jar")) {
                "Illegal default base pack path: $rel"
            }
            val bytes = Files.readAllBytes(src)
            val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val dest = assetPackRoot.resolve(rel).normalize()
            require(dest.startsWith(assetPackRoot)) { "Escaped default base asset path: $dest" }
            Files.createDirectories(dest.parent)
            Files.write(dest, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            manifestLines += "reforge-core/$rel\t${bytes.size}\t$sha256"
        }
        manifestLines.sort()
        val manifestFile = outRoot.resolve("default-base-pack/asset-manifest.txt")
        Files.createDirectories(manifestFile.parent)
        Files.writeString(manifestFile, manifestLines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
    }
}

/**
 * Opt-in local maintainer staging task for private original visual/map test APKs.
 * Default public builds leave `privateOriginalVisualsDir` unset and stage 0 files.
 */
abstract class StagePrivateOriginalVisualsAssets : DefaultTask() {
    @get:Input
    abstract val sourceDirPath: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun stage() {
        val outRoot = outputDirectory.get().asFile.toPath().toAbsolutePath().normalize()
        if (Files.exists(outRoot, LinkOption.NOFOLLOW_LINKS)) {
            Files.walk(outRoot).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p ->
                    if (p != outRoot) Files.deleteIfExists(p)
                }
            }
        }
        Files.createDirectories(outRoot)
        val rawPath = sourceDirPath.get().trim()
        if (rawPath.isEmpty()) return
        val sourceRoot = Path.of(rawPath).toAbsolutePath().normalize()
        require(Files.isDirectory(sourceRoot)) { "Missing privateOriginalVisualsDir: $sourceRoot" }
        val sourceFiles = Files.walk(sourceRoot).use { stream ->
            stream.filter { Files.isRegularFile(it) }
                .sorted()
                .toList()
        }
        require(sourceFiles.isNotEmpty()) { "Empty privateOriginalVisualsDir: $sourceRoot" }
        val zipFile = outRoot.resolve("bundled-original-visuals.zip")
        val md = MessageDigest.getInstance("SHA-256")
        ZipOutputStream(Files.newOutputStream(zipFile).buffered(65_536)).use { zos ->
            zos.setLevel(Deflater.BEST_SPEED)
            for (src in sourceFiles) {
                val rel = sourceRoot.relativize(src).toString().replace('\\', '/')
                require(!rel.contains("..") && !rel.endsWith("/game-lib.jar")) {
                    "Illegal private original visual path: $rel"
                }
                val bytes = Files.readAllBytes(src)
                md.update(rel.toByteArray(Charsets.UTF_8))
                md.update(0)
                md.update(bytes)
                val entry = ZipEntry(rel).apply { time = 0L }
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        val bundleSha = md.digest().joinToString("") { "%02x".format(it) }
        Files.writeString(outRoot.resolve("bundled-original-visuals.sha256"), bundleSha + "\n", Charsets.UTF_8)
    }
}

android {
    namespace = "com.rustedwarfare.reforge.android"
    compileSdk = 34
    buildToolsVersion = "36.0.0"

    buildTypes {
        getByName("debug") { isDebuggable = true }
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("profileable") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        applicationId = "com.rustedwarfare.reforge.android"
        providers.gradleProperty("androidAbi").orNull?.let { abi ->
            require(abi in nativeAbis)
            ndk.abiFilters.add(abi)
        }
        minSdk = 26
        targetSdk = 34
        versionCode = providers.gradleProperty("androidVersionCode").orNull?.toIntOrNull() ?: 1
        versionName = providers.gradleProperty("androidVersionName").orNull?.takeIf { it.isNotBlank() } ?: "0.1.0"
        testInstrumentationRunner = "com.rustedwarfare.reforge.android.XmlSecurityInstrumentation"
    }

}

dependencies {
    implementation(project(":client"))
    implementation("com.badlogicgames.gdx:gdx-backend-android:$gdxVersion")
    nativeAbis.forEach { abi ->
        add(gdxAndroidNatives.name, "com.badlogicgames.gdx:gdx-platform:$gdxVersion:natives-$abi")
        add(gdxAndroidNatives.name, "com.badlogicgames.gdx:gdx-freetype-platform:$gdxVersion:natives-$abi")
    }
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.10.1")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.10.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.1")
}

val extractGdxAndroidNatives by tasks.registering(ExtractGdxAndroidNatives::class) {
    nativeJars.from(gdxAndroidNatives)
    outputDirectory.set(layout.buildDirectory.dir("gdx-natives"))
}

// Use the same authored movement and knowledge fixtures as public host verification.
val stageSandboxAssets by tasks.registering(StageSandboxAssets::class) {
    inputFiles.from(relativePaths.map { rootProject.projectDir.parentFile.resolve(it) })
    outputDirectory.set(layout.buildDirectory.dir("owned-sandbox-inputs"))
    outputs.upToDateWhen { false }
}

val stageDefaultBaseContentAssets by tasks.registering(StageDefaultBaseContentAssets::class) {
    inputFiles.from(
        fileTree(
            rootProject.projectDir.parentFile.resolve(
                "Engine/core/src/main/resources/content/reforge-core",
            ),
        ),
    )
    outputDirectory.set(layout.buildDirectory.dir("default-base-content-assets"))
}

val stagePrivateOriginalVisuals by tasks.registering(StagePrivateOriginalVisualsAssets::class) {
    sourceDirPath.set(providers.gradleProperty("privateOriginalVisualsDir").orElse(""))
    outputDirectory.set(layout.buildDirectory.dir("private-original-visuals-assets"))
    outputs.upToDateWhen { false }
}

// JUnit and instrumentation exercise identical protocol code. Only the pure helpers
// are shared. The device entry points are never loaded by host discovery.
abstract class StageHostProtocols : DefaultTask() {
    @get:org.gradle.api.tasks.InputDirectory
    abstract val deviceSources: DirectoryProperty
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty
    @get:javax.inject.Inject
    abstract val files: org.gradle.api.file.FileSystemOperations

    @TaskAction fun stage() {
        files.sync {
            from(deviceSources)
            include("**/*.java")
            exclude("**/*Instrumentation.java")
            into(outputDirectory)
        }
    }
}

androidComponents {
    onVariants(selector().all()) { variant ->
        variant.hostTests.values.forEach { host ->
            val protocols = tasks.register<StageHostProtocols>("stageHostProtocols_" + host.name) {
                deviceSources.set(layout.projectDirectory.dir("src/androidTest/java"))
            }
            host.sources.java?.addGeneratedSourceDirectory(protocols, StageHostProtocols::outputDirectory)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(stageSandboxAssets, StageSandboxAssets::outputDirectory)
        variant.sources.assets?.addGeneratedSourceDirectory(
            stageDefaultBaseContentAssets,
            StageDefaultBaseContentAssets::outputDirectory,
        )
        variant.sources.assets?.addGeneratedSourceDirectory(
            stagePrivateOriginalVisuals,
            StagePrivateOriginalVisualsAssets::outputDirectory,
        )
        variant.sources.jniLibs?.addGeneratedSourceDirectory(
            extractGdxAndroidNatives,
            ExtractGdxAndroidNatives::outputDirectory,
        )
    }
}

// Allow Android unit tests (white-box GLES2/launcher verification) to inspect :client internals
// without widening the production :android/src/main API surface.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    if (name.contains("UnitTest")) {
        val clientMainClasses = project(":client").tasks.named("compileKotlin").map { it.outputs.files }
        val clientJar = project(":client").tasks.named("jar").map { it.outputs.files }
        friendPaths.from(clientMainClasses, clientJar)
    }
}

tasks.withType<Test>().configureEach { useJUnitPlatform() }
