package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Properties
import java.util.zip.GZIPInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.w3c.dom.Element
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Automated Android `minSdk = 26` bytecode & source compatibility guard plus `InputControlMode.AUTO`
 * live event-source onboarding and state-cleanup verification (`ENG-P029-004`).
 */
class AndroidMinSdk26BytecodeApiGuardTest {

    data class Api26SymbolIndex(
        val classes: Set<String>,
        val parents: Map<String, List<String>>,
        val methodsByClass: Map<String, Set<String>>,
        val fieldsByClass: Map<String, Set<String>>,
    ) {
        fun hasMethod(ownerClass: String, methodNameAndDesc: String): Boolean {
            val visited = HashSet<String>(8)
            fun dfs(cls: String): Boolean {
                if (!visited.add(cls)) return false
                if (methodsByClass[cls]?.contains(methodNameAndDesc) == true) return true
                val sups = parents[cls] ?: return false
                for (p in sups) {
                    if (dfs(p)) return true
                }
                return false
            }
            return dfs(ownerClass)
        }

        fun hasField(ownerClass: String, fieldName: String): Boolean {
            val visited = HashSet<String>(8)
            fun dfs(cls: String): Boolean {
                if (!visited.add(cls)) return false
                if (fieldsByClass[cls]?.contains(fieldName) == true) return true
                val sups = parents[cls] ?: return false
                for (p in sups) {
                    if (dfs(p)) return true
                }
                return false
            }
            return dfs(ownerClass)
        }
    }

    object Api26BytecodeScanner {
        const val MIN_SDK: Int = 26
        private const val SYMBOL_RESOURCE = "android-api26-symbols.txt.gz"
        private const val PLATFORM_BRIDGE_CLASS = "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class"

        private val GUARDED_PREFIXES = listOf(
            "java/",
            "javax/",
            "android/",
            "dalvik/",
            "org/w3c/dom/",
            "org/xml/sax/",
            "org/xmlpull/",
            "org/json/",
        )

        /**
         * Compile-time `invokedynamic` bootstrap helpers desugared by Android's D8 compiler
         * into `StringBuilder` and synthetic lambda classes when targeting `minSdk = 26`.
         */
        private val D8_DESUGARED_BOOTSTRAP_CLASSES = setOf(
            "java/lang/invoke/LambdaMetafactory",
            "java/lang/invoke/StringConcatFactory",
        )

        private val D8_DESUGARED_BOOTSTRAP_METHODS = setOf(
            "java/lang/invoke/LambdaMetafactory.metafactory(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
            "java/lang/invoke/LambdaMetafactory.altMetafactory(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
            "java/lang/invoke/StringConcatFactory.makeConcatWithConstants(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
            "java/lang/invoke/StringConcatFactory.makeConcat(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
        )

        /**
         * Strict `(classFile, finding)` allowlist for framework APIs explicitly protected behind
         * `sdk = Build.VERSION.SDK_INT, API 28 / 29 / 30 / 31` inside `AndroidPlatformBridge`.
         * Note: `DeclarationType` findings (`super_class`, `interfaces`, `fields[]`, `methods[]`
         * signatures) are NEVER allowlisted even in `AndroidPlatformBridge.class`, ensuring ART class
         * verification on Android 8.0 (API 26–27) never encounters an unresolved signature type.
         */
        val EXPLICIT_SDK_GATED_ALLOWLIST: Set<Pair<String, String>> = setOf(
            PLATFORM_BRIDGE_CLASS to "DescriptorType android/graphics/Insets",
            PLATFORM_BRIDGE_CLASS to "Method android/view/WindowInsets.getMandatorySystemGestureInsets()Landroid/graphics/Insets;",
            PLATFORM_BRIDGE_CLASS to "Class android/graphics/Insets",
            PLATFORM_BRIDGE_CLASS to "OwnerClass android/graphics/Insets (bottomI)",
            PLATFORM_BRIDGE_CLASS to "Method android/os/PowerManager.getCurrentThermalStatus()I",
            PLATFORM_BRIDGE_CLASS to "Class android/os/PowerManager\$OnThermalStatusChangedListener",
            PLATFORM_BRIDGE_CLASS to "DescriptorType android/os/PowerManager\$OnThermalStatusChangedListener",
            PLATFORM_BRIDGE_CLASS to "Method android/os/PowerManager.addThermalStatusListener(Landroid/os/PowerManager\$OnThermalStatusChangedListener;)V",
            PLATFORM_BRIDGE_CLASS to "Method android/os/PowerManager.removeThermalStatusListener(Landroid/os/PowerManager\$OnThermalStatusChangedListener;)V",
            PLATFORM_BRIDGE_CLASS to "Class android/os/PerformanceHintManager",
            PLATFORM_BRIDGE_CLASS to "DescriptorType android/os/PerformanceHintManager\$Session",
            PLATFORM_BRIDGE_CLASS to "OwnerClass android/os/PerformanceHintManager (createHintSession([IJ)Landroid/os/PerformanceHintManager\$Session;)",
            PLATFORM_BRIDGE_CLASS to "Class android/os/PerformanceHintManager\$Session",
            PLATFORM_BRIDGE_CLASS to "OwnerClass android/os/PerformanceHintManager\$Session (updateTargetWorkDuration(J)V)",
            PLATFORM_BRIDGE_CLASS to "OwnerClass android/os/PerformanceHintManager\$Session (reportActualWorkDuration(J)V)",
            PLATFORM_BRIDGE_CLASS to "OwnerClass android/os/PerformanceHintManager\$Session (close()V)",
            PLATFORM_BRIDGE_CLASS to "Class android/view/DisplayCutout",
            PLATFORM_BRIDGE_CLASS to "Class android/view/RoundedCorner",
            PLATFORM_BRIDGE_CLASS to "DescriptorType android/view/DisplayCutout",
            PLATFORM_BRIDGE_CLASS to "DescriptorType android/view/RoundedCorner",
            PLATFORM_BRIDGE_CLASS to "Field android/os/Build.SOC_MANUFACTURER:Ljava/lang/String;",
            PLATFORM_BRIDGE_CLASS to "Field android/os/Build.SOC_MODEL:Ljava/lang/String;",
            PLATFORM_BRIDGE_CLASS to "Field android/view/WindowManager\$LayoutParams.layoutInDisplayCutoutMode:I",
            PLATFORM_BRIDGE_CLASS to "Method android/view/WindowInsets.getDisplayCutout()Landroid/view/DisplayCutout;",
            PLATFORM_BRIDGE_CLASS to "Method android/view/WindowInsets.getRoundedCorner(I)Landroid/view/RoundedCorner;",
            PLATFORM_BRIDGE_CLASS to "OwnerClass android/view/DisplayCutout (getSafeInsetBottom()I)",
            PLATFORM_BRIDGE_CLASS to "OwnerClass android/view/DisplayCutout (getSafeInsetLeft()I)",
            PLATFORM_BRIDGE_CLASS to "OwnerClass android/view/DisplayCutout (getSafeInsetRight()I)",
            PLATFORM_BRIDGE_CLASS to "OwnerClass android/view/DisplayCutout (getSafeInsetTop()I)",
            PLATFORM_BRIDGE_CLASS to "OwnerClass android/view/RoundedCorner (getRadius()I)",
        )

        fun isGuardedPlatformClass(internalName: String): Boolean =
            GUARDED_PREFIXES.any { internalName.startsWith(it) }

        fun loadFrozenIndex(): Api26SymbolIndex {
            val stream = checkNotNull(
                AndroidMinSdk26BytecodeApiGuardTest::class.java.getResourceAsStream(SYMBOL_RESOURCE),
            ) { "Missing frozen API 26 symbol index resource: $SYMBOL_RESOURCE" }
            val classes = LinkedHashSet<String>(4500)
            val parents = HashMap<String, List<String>>(4500)
            val methods = HashMap<String, MutableSet<String>>(4500)
            val fields = HashMap<String, MutableSet<String>>(4500)
            var currentClass: String? = null
            GZIPInputStream(stream).bufferedReader(Charsets.UTF_8).useLines { seq ->
                for (raw in seq) {
                    if (raw.isEmpty() || raw.startsWith('#')) continue
                    when {
                        raw.startsWith("C\t") -> {
                            val firstTab = 1
                            val secondTab = raw.indexOf('\t', firstTab + 1)
                            require(secondTab > firstTab + 1) { "Malformed C entry: $raw" }
                            val cname = raw.substring(firstTab + 1, secondTab)
                            val pRaw = raw.substring(secondTab + 1)
                            classes.add(cname)
                            parents[cname] = if (pRaw.isEmpty()) emptyList() else pRaw.split(',')
                            methods.putIfAbsent(cname, HashSet())
                            fields.putIfAbsent(cname, HashSet())
                            currentClass = cname
                        }
                        raw.startsWith("M\t") -> {
                            val owner = checkNotNull(currentClass) { "Method before C entry: $raw" }
                            methods.getValue(owner).add(raw.substring(2))
                        }
                        raw.startsWith("F\t") -> {
                            val owner = checkNotNull(currentClass) { "Field before C entry: $raw" }
                            fields.getValue(owner).add(raw.substring(2))
                        }
                        else -> error("Unknown symbol index record: $raw")
                    }
                }
            }
            return Api26SymbolIndex(classes, parents, methods, fields)
        }

        private sealed interface CpEntry {
            data class Utf8(val text: String) : CpEntry
            data class SingleIndex(val tag: Int, val index: Int) : CpEntry
            data class DualIndex(val tag: Int, val first: Int, val second: Int) : CpEntry
            data class MethodHandleEntry(val refKind: Int, val refIndex: Int) : CpEntry
            data object Ignored : CpEntry
        }

        private fun extractObjectTypesFromDescriptor(descriptor: String, out: MutableSet<String>) {
            var idx = 0
            val len = descriptor.length
            while (idx < len) {
                if (descriptor[idx] == 'L') {
                    val semi = descriptor.indexOf(';', idx + 1)
                    if (semi > idx + 1) {
                        out.add(descriptor.substring(idx + 1, semi))
                        idx = semi + 1
                        continue
                    }
                }
                idx++
            }
        }

        fun scanClassBytes(
            relativeClassPath: String,
            bytes: ByteArray,
            index: Api26SymbolIndex,
            honorSdkGatedAllowlist: Boolean = true,
        ): List<String> {
            val buf = ByteBuffer.wrap(bytes)
            require(bytes.size >= 10) { "Truncated .class file: $relativeClassPath (${bytes.size} bytes)" }
            val magic = buf.int
            require(magic == 0xCAFEBABE.toInt()) {
                "Invalid JVM .class magic in $relativeClassPath: 0x${Integer.toHexString(magic)}"
            }
            /* minor = */ buf.short
            /* major = */ buf.short
            val cpCount = buf.short.toInt() and 0xFFFF
            val cp = arrayOfNulls<CpEntry>(cpCount)
            var slot = 1
            while (slot < cpCount) {
                val tag = buf.get().toInt() and 0xFF
                when (tag) {
                    1 -> { // CONSTANT_Utf8
                        val utfLen = buf.short.toInt() and 0xFFFF
                        val slice = ByteArray(utfLen)
                        buf.get(slice)
                        cp[slot] = CpEntry.Utf8(DataInputStream( (ByteArrayOutputStream(utfLen + 2).also {
                            DataOutputStream(it).writeShort(utfLen)
                            it.write(slice)
                        }).toByteArray().inputStream() ).readUTF())
                    }
                    3, 4 -> { // CONSTANT_Integer, CONSTANT_Float
                        buf.int
                        cp[slot] = CpEntry.Ignored
                    }
                    5, 6 -> { // CONSTANT_Long, CONSTANT_Double (occupy 2 constant-pool slots per JVM spec §4.4.5)
                        buf.long
                        cp[slot] = CpEntry.Ignored
                        slot++
                    }
                    7, 8, 16, 19, 20 -> { // Class, String, MethodType, Module, Package
                        val idx = buf.short.toInt() and 0xFFFF
                        cp[slot] = CpEntry.SingleIndex(tag, idx)
                    }
                    9, 10, 11, 12, 17, 18 -> { // Fieldref, Methodref, InterfaceMethodref, NameAndType, Dynamic, InvokeDynamic
                        val a = buf.short.toInt() and 0xFFFF
                        val b = buf.short.toInt() and 0xFFFF
                        cp[slot] = CpEntry.DualIndex(tag, a, b)
                    }
                    15 -> { // CONSTANT_MethodHandle (u1 reference_kind + u2 reference_index)
                        val kind = buf.get().toInt() and 0xFF
                        val refIdx = buf.short.toInt() and 0xFFFF
                        cp[slot] = CpEntry.MethodHandleEntry(kind, refIdx)
                    }
                    else -> error("Unknown JVM Constant Pool tag $tag at slot $slot in $relativeClassPath")
                }
                slot++
            }

            fun utf8At(idx: Int): String =
                (cp[idx] as? CpEntry.Utf8)?.text
                    ?: error("Expected CONSTANT_Utf8 at slot $idx in $relativeClassPath")

            fun classNameAt(idx: Int): String? {
                if (idx == 0) return null
                val entry = cp[idx] as? CpEntry.SingleIndex
                    ?: error("Expected CONSTANT_Class at slot $idx in $relativeClassPath")
                return utf8At(entry.index)
            }

            val rawFindings = LinkedHashSet<String>()

            fun checkDescriptorType(typeName: String, asDeclarationSignature: Boolean) {
                if (!isGuardedPlatformClass(typeName) || typeName in D8_DESUGARED_BOOTSTRAP_CLASSES) return
                if (typeName !in index.classes) {
                    val kind = if (asDeclarationSignature) "DeclarationType" else "DescriptorType"
                    rawFindings.add("$kind $typeName")
                }
            }

            // 1. Inspect class declaration signatures (super_class, interfaces, fields[], methods[])
            /* accessFlags = */ buf.short
            /* thisClass = */ buf.short
            val superIdx = buf.short.toInt() and 0xFFFF
            classNameAt(superIdx)?.let { checkDescriptorType(it, asDeclarationSignature = true) }
            val interfacesCount = buf.short.toInt() and 0xFFFF
            repeat(interfacesCount) {
                val ifaceIdx = buf.short.toInt() and 0xFFFF
                classNameAt(ifaceIdx)?.let { checkDescriptorType(it, asDeclarationSignature = true) }
            }
            val declTypes = LinkedHashSet<String>()
            val fieldsCount = buf.short.toInt() and 0xFFFF
            repeat(fieldsCount) {
                /* fAccess = */ buf.short
                /* fName = */ buf.short
                val fDescIdx = buf.short.toInt() and 0xFFFF
                extractObjectTypesFromDescriptor(utf8At(fDescIdx), declTypes)
                val attrCount = buf.short.toInt() and 0xFFFF
                repeat(attrCount) {
                    /* attrName = */ buf.short
                    val attrLen = buf.int
                    buf.position(buf.position() + attrLen)
                }
            }
            val methodsCount = buf.short.toInt() and 0xFFFF
            repeat(methodsCount) {
                /* mAccess = */ buf.short
                /* mName = */ buf.short
                val mDescIdx = buf.short.toInt() and 0xFFFF
                extractObjectTypesFromDescriptor(utf8At(mDescIdx), declTypes)
                val attrCount = buf.short.toInt() and 0xFFFF
                repeat(attrCount) {
                    /* attrName = */ buf.short
                    val attrLen = buf.int
                    buf.position(buf.position() + attrLen)
                }
            }
            for (dt in declTypes) {
                checkDescriptorType(dt, asDeclarationSignature = true)
            }

            // 2. Inspect all constant-pool Class, Fieldref, Methodref, InterfaceMethodref, MethodType & NameAndType entries
            val descScratch = LinkedHashSet<String>()
            for (i in 1 until cpCount) {
                when (val entry = cp[i]) {
                    is CpEntry.SingleIndex -> {
                        if (entry.tag == 7) {
                            var cname = utf8At(entry.index)
                            if (cname.startsWith('[')) {
                                val stripped = cname.trimStart('[')
                                if (stripped.startsWith('L') && stripped.endsWith(';')) {
                                    cname = stripped.substring(1, stripped.length - 1)
                                } else {
                                    continue
                                }
                            }
                            if (isGuardedPlatformClass(cname) &&
                                cname !in D8_DESUGARED_BOOTSTRAP_CLASSES &&
                                cname !in index.classes
                            ) {
                                rawFindings.add("Class $cname")
                            }
                        } else if (entry.tag == 16) {
                            descScratch.clear()
                            extractObjectTypesFromDescriptor(utf8At(entry.index), descScratch)
                            for (t in descScratch) checkDescriptorType(t, asDeclarationSignature = false)
                        }
                    }
                    is CpEntry.DualIndex -> {
                        if (entry.tag == 12) {
                            descScratch.clear()
                            extractObjectTypesFromDescriptor(utf8At(entry.second), descScratch)
                            for (t in descScratch) checkDescriptorType(t, asDeclarationSignature = false)
                        } else if (entry.tag == 9 || entry.tag == 10 || entry.tag == 11) {
                            val ownerRaw = checkNotNull(classNameAt(entry.first))
                            val nt = cp[entry.second] as? CpEntry.DualIndex
                                ?: error("Expected CONSTANT_NameAndType at slot ${entry.second} in $relativeClassPath")
                            val memberName = utf8At(nt.first)
                            val memberDesc = utf8At(nt.second)
                            val effOwner = if (ownerRaw.startsWith('[')) "java/lang/Object" else ownerRaw
                            if (!isGuardedPlatformClass(effOwner)) continue
                            if (effOwner in D8_DESUGARED_BOOTSTRAP_CLASSES) {
                                val fq = "$effOwner.$memberName$memberDesc"
                                if (fq !in D8_DESUGARED_BOOTSTRAP_METHODS) {
                                    rawFindings.add("UnsupportedBootstrap $fq")
                                }
                                continue
                            }
                            if (effOwner !in index.classes) {
                                rawFindings.add("OwnerClass $effOwner ($memberName$memberDesc)")
                            } else if (entry.tag == 9) {
                                if (!index.hasField(effOwner, memberName)) {
                                    rawFindings.add("Field $effOwner.$memberName:$memberDesc")
                                }
                            } else {
                                if (!index.hasMethod(effOwner, memberName + memberDesc)) {
                                    rawFindings.add("Method $effOwner.$memberName$memberDesc")
                                }
                            }
                        }
                    }
                    else -> Unit
                }
            }

            return rawFindings.filterNot { finding ->
                honorSdkGatedAllowlist && (relativeClassPath to finding) in EXPLICIT_SDK_GATED_ALLOWLIST
            }.map { finding -> "$relativeClassPath -> $finding" }
        }

        fun scanClassDirectory(
            classRoot: Path,
            index: Api26SymbolIndex,
        ): Pair<Int, List<String>> {
            val classFiles = Files.walk(classRoot).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }
                    .sorted()
                    .toList()
            }
            val violations = ArrayList<String>()
            for (file in classFiles) {
                val rel = classRoot.relativize(file).toString().replace('\\', '/')
                violations += scanClassBytes(rel, Files.readAllBytes(file), index)
            }
            return classFiles.size to violations
        }
    }

    private fun findRepoRoot(): Path {
        var dir = Paths.get("").toAbsolutePath().normalize()
        repeat(6) {
            if (Files.isDirectory(dir.resolve("Engine/core/src/main")) &&
                Files.isDirectory(dir.resolve("Engine/client/src/main"))
            ) {
                return dir
            }
            dir = dir.parent ?: return@repeat
        }
        error("Could not locate repository root from ${Paths.get("").toAbsolutePath()}")
    }

    private fun stripCommentsAndStrings(source: String): String {
        val sb = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                }
                c == '/' && next == '*' -> {
                    i += 2
                    while (i + 1 < n && !(source[i] == '*' && source[i + 1] == '/')) {
                        if (source[i] == '\n') sb.append('\n')
                        i++
                    }
                    i += 2
                }
                c == '"' && next == '"' && i + 2 < n && source[i + 2] == '"' -> {
                    sb.append("\"\"")
                    i += 3
                    while (i + 2 < n && !(source[i] == '"' && source[i + 1] == '"' && source[i + 2] == '"')) {
                        if (source[i] == '\n') sb.append('\n')
                        i++
                    }
                    i += 3
                }
                c == '"' -> {
                    sb.append("\"\"")
                    i++
                    while (i < n && source[i] != '"') {
                        if (source[i] == '\\' && i + 1 < n) i += 2 else i++
                    }
                    i++
                }
                c == '\'' -> {
                    sb.append("''")
                    i++
                    while (i < n && source[i] != '\'' && source[i] != '\n') {
                        if (source[i] == '\\' && i + 1 < n) i += 2 else i++
                    }
                    if (i < n && source[i] == '\'') i++
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString()
    }

    @Test
    fun `production sources of core client and android contain zero API 27+ stdlib calls`() {
        val repoRoot = findRepoRoot()
        val forbiddenRegexes = listOf(
            "Path.of / Path::of" to Regex("""\bPath\s*(?:\.\s*of\s*\(|::\s*of\b)"""),
            "List/Set/Map.copyOf" to Regex("""\b(?:List|Set|Map)\s*(?:\.\s*copyOf\s*\(|::\s*copyOf\b)"""),
            "1-arg InputStream.readNBytes" to Regex("""(?:\.\s*readNBytes\s*\(\s*[^,\)]+\)|::\s*readNBytes\b)"""),
            "0-arg InputStream.readAllBytes" to Regex("""\.\s*readAllBytes\s*\(\s*\)"""),
            "Files.readString / writeString" to Regex("""\bFiles\s*(?:\.|::)\s*(?:readString|writeString)\b"""),
        )
        val hits = ArrayList<String>()
        for (mod in listOf("core", "client", "android")) {
            val mainDir = repoRoot.resolve("Engine/$mod/src/main")
            assertTrue(Files.isDirectory(mainDir), "Expected production source root: $mainDir")
            val sourceFiles = Files.walk(mainDir).use { s ->
                s.filter {
                    Files.isRegularFile(it) &&
                        (it.fileName.toString().endsWith(".kt") || it.fileName.toString().endsWith(".java"))
                }.sorted().toList()
            }
            assertTrue(sourceFiles.isNotEmpty(), "No source files found in $mainDir")
            for (file in sourceFiles) {
                val stripped = stripCommentsAndStrings(Files.readAllBytes(file).toString(Charsets.UTF_8))
                stripped.lineSequence().forEachIndexed { idx, line ->
                    for ((label, regex) in forbiddenRegexes) {
                        if (regex.containsMatchIn(line)) {
                            val rel = repoRoot.relativize(file).toString().replace('\\', '/')
                            hits += "$rel:${idx + 1} [$label]: ${line.trim()}"
                        }
                    }
                }
            }
        }
        assertTrue(hits.isEmpty(), "Found API 27+ stdlib calls in cross-platform production sources:\n${hits.joinToString("\n")}")

        // Verify AndroidPlatformBridge preserves explicit SDK_INT >= P and SDK_INT >= S version gates
        val bridgeSource = Files.readAllBytes(
            repoRoot.resolve("Engine/android/src/main/kotlin/com/rustedwarfare/reforge/android/AndroidPlatformBridge.kt"),
        ).toString(Charsets.UTF_8)
        assertTrue(bridgeSource.contains("private val sdk: Int = android.os.Build.VERSION.SDK_INT"))
        assertTrue(bridgeSource.contains("sdk >= android.os.Build.VERSION_CODES.P"))
        for ((method, threshold) in mapOf(
            "insets" to 28, "requestMode" to 28, "observeThermal" to 29, "closeThermal" to 29,
            "beginWork" to 31, "finishWork" to 31, "closeHints" to 31,
        )) {
            val body = bridgeSource.substringAfter("fun $method(").substringAfter('{').trimStart()
            assertTrue(body.startsWith("if (sdk < $threshold"), "$method must start with its SDK gate")
        }
        assertTrue(bridgeSource.contains("sdk >= android.os.Build.VERSION_CODES.S"))
        val soc = bridgeSource.substringAfter("fun socName(").substringAfter('{').trimStart()
        assertTrue(soc.startsWith("if (sdk >= 31)"))
        for (field in listOf("Build.SOC_MODEL", "Build.SOC_MANUFACTURER")) {
            assertTrue(soc.substringBefore('}').contains(field))
        }
    }

    @Test
    fun `compiled class constant pools of core client and android pass minSdk 26 symbol guard`() {
        val repoRoot = findRepoRoot()
        val index = Api26BytecodeScanner.loadFrozenIndex()
        assertTrue(index.classes.size >= 4_000, "Expected >= 4,000 API 26 platform classes, got ${index.classes.size}")
        assertFalse(index.hasMethod("java/nio/file/Path", "of(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;"))
        assertFalse(index.hasMethod("java/io/InputStream", "readNBytes(I)[B"))
        assertFalse(index.hasMethod("java/util/List", "copyOf(Ljava/util/Collection;)Ljava/util/List;"))
        assertTrue(index.hasMethod("java/nio/file/Paths", "get(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;"))
        assertTrue(index.hasMethod("java/lang/StringBuilder", "setLength(I)V"))

        // Cross-check against local Android SDK platform api-versions.xml (highest API >= 26) when installed on host
        discoverLocalAndroidSdkRoot(repoRoot)?.let { sdkRoot ->
            val platformsDir = sdkRoot.resolve("platforms")
            if (Files.isDirectory(platformsDir)) {
                val apiXml = Files.list(platformsDir).use { s ->
                    s.map { dir ->
                        val apiLevel = Regex("""^android-(\d+)$""").matchEntire(dir.fileName.toString())
                            ?.groupValues?.get(1)?.toIntOrNull() ?: -1
                        apiLevel to dir.resolve("data/api-versions.xml")
                    }.filter { (api, xml) -> api >= Api26BytecodeScanner.MIN_SDK && Files.isRegularFile(xml) }
                        .sorted { a, b -> b.first.compareTo(a.first) }
                        .map { it.second }
                        .findFirst()
                        .orElse(null)
                }
                if (apiXml != null) {
                    val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(apiXml.toFile())
                    val classNodes = doc.documentElement.getElementsByTagName("class")
                    var checked = 0
                    for (i in 0 until classNodes.length) {
                        val el = classNodes.item(i) as Element
                        val cname = el.getAttribute("name")
                        if (!Api26BytecodeScanner.isGuardedPlatformClass(cname)) continue
                        val since = el.getAttribute("since").ifEmpty { "1" }.toInt()
                        val removed = el.getAttribute("removed").takeIf { it.isNotEmpty() }?.toInt()
                        val shouldExist = since <= 26 && (removed == null || removed > 26)
                        assertEquals(shouldExist, cname in index.classes, "SDK api-versions.xml class mismatch for $cname")
                        checked++
                    }
                    assertTrue(checked >= 4_000)
                }
            }
        }

        fun resolveCompiledClassesDir(moduleName: String): Path =
            Path.of(System.getProperty("reforge.buildDir.$moduleName")).resolve("classes/kotlin/main")

        val coreDir = resolveCompiledClassesDir("core")
        val clientDir = resolveCompiledClassesDir("client")
        assertTrue(Files.isDirectory(coreDir), "Missing compiled :core classes directory: $coreDir")
        assertTrue(Files.isDirectory(clientDir), "Missing compiled :client classes directory: $clientDir")

        val (coreCount, coreViolations) = Api26BytecodeScanner.scanClassDirectory(coreDir, index)
        val (clientCount, clientViolations) = Api26BytecodeScanner.scanClassDirectory(clientDir, index)
        assertTrue(coreCount >= 1_000, "Expected >= 1,000 :core .class files, scanned $coreCount")
        assertTrue(clientCount >= 800, "Expected >= 800 :client .class files, scanned $clientCount")

        val allViolations = ArrayList<String>()
        allViolations += coreViolations.map { "[core] $it" }
        allViolations += clientViolations.map { "[client] $it" }

        val androidBuild = Paths.get(System.getProperty("reforge.buildDir.android"))
        val androidKtDir = androidBuild.resolve("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")
        val androidJavaDir = androidBuild.resolve("intermediates/javac/debug/compileDebugJavaWithJavac/classes")
        if (Files.isDirectory(androidKtDir)) {
            val (aktCount, aktViolations) = Api26BytecodeScanner.scanClassDirectory(androidKtDir, index)
            assertTrue(aktCount >= 10, "Expected >= 10 :android Kotlin .class files, scanned $aktCount")
            allViolations += aktViolations.map { "[android-kt] $it" }
        }
        if (Files.isDirectory(androidJavaDir)) {
            val (_, ajViolations) = Api26BytecodeScanner.scanClassDirectory(androidJavaDir, index)
            allViolations += ajViolations.map { "[android-java] $it" }
        }

        assertTrue(
            allViolations.isEmpty(),
            "Android minSdk=26 bytecode API guard failed with ${allViolations.size} violation(s):\n" +
                allViolations.joinToString("\n"),
        )
    }

    @Test
    fun `negative self-test catches synthetic Path_of readNBytes List_copyOf and unguarded API 28 field descriptors`() {
        val index = Api26BytecodeScanner.loadFrozenIndex()

        // 1. Valid synthetic Java 17 .class referencing Paths.get(...) + Long (2-slot) + MethodHandle + InvokeDynamic passes
        val validPathsGetClass = synthesizeJava17ClassBytes(
            thisClassName = "com/rustedwarfare/reforge/synth/ValidApi26Probe",
            refTag = 10, // CONSTANT_Methodref
            refOwner = "java/nio/file/Paths",
            refName = "get",
            refDesc = "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;",
            fieldDescriptor = "Ljava/nio/file/Path;",
        )
        assertTrue(
            Api26BytecodeScanner.scanClassBytes("com/rustedwarfare/reforge/synth/ValidApi26Probe.class", validPathsGetClass, index).isEmpty(),
        )

        // 2. Synthetic Java 17 .class calling Path.of(...) (API 34) MUST be caught accurately after Long + InvokeDynamic entries
        val badPathOfClass = synthesizeJava17ClassBytes(
            thisClassName = "com/rustedwarfare/reforge/synth/BadPathOfProbe",
            refTag = 10,
            refOwner = "java/nio/file/Path",
            refName = "of",
            refDesc = "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;",
            fieldDescriptor = "Ljava/nio/file/Path;",
        )
        val pathOfFindings = Api26BytecodeScanner.scanClassBytes(
            "com/rustedwarfare/reforge/synth/BadPathOfProbe.class",
            badPathOfClass,
            index,
        )
        assertTrue(
            pathOfFindings.any { it.contains("Method java/nio/file/Path.of(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;") },
            "Expected synthetic Path.of Methodref violation, got: $pathOfFindings",
        )

        // 3. Synthetic InputStream.readNBytes(I)[B (API 33) and List.copyOf (API 31) MUST be caught
        val badReadNBytesClass = synthesizeJava17ClassBytes(
            thisClassName = "com/rustedwarfare/reforge/synth/BadReadNBytesProbe",
            refTag = 10,
            refOwner = "java/io/InputStream",
            refName = "readNBytes",
            refDesc = "(I)[B",
            fieldDescriptor = "Ljava/io/InputStream;",
        )
        assertTrue(
            Api26BytecodeScanner.scanClassBytes("BadReadNBytesProbe.class", badReadNBytesClass, index)
                .any { it.contains("Method java/io/InputStream.readNBytes(I)[B") },
        )

        val badListCopyOfClass = synthesizeJava17ClassBytes(
            thisClassName = "com/rustedwarfare/reforge/synth/BadListCopyOfProbe",
            refTag = 11, // CONSTANT_InterfaceMethodref
            refOwner = "java/util/List",
            refName = "copyOf",
            refDesc = "(Ljava/util/Collection;)Ljava/util/List;",
            fieldDescriptor = "Ljava/util/List;",
        )
        assertTrue(
            Api26BytecodeScanner.scanClassBytes("BadListCopyOfProbe.class", badListCopyOfClass, index)
                .any { it.contains("Method java/util/List.copyOf(Ljava/util/Collection;)Ljava/util/List;") },
        )

        // 4. Even on AndroidPlatformBridge.class, exposing an API 28 type (DisplayCutout) in a field signature MUST be caught!
        val badLauncherFieldSig = synthesizeJava17ClassBytes(
            thisClassName = "com/rustedwarfare/reforge/android/AndroidPlatformBridge",
            refTag = 10,
            refOwner = "java/lang/Object",
            refName = "<init>",
            refDesc = "()V",
            fieldDescriptor = "Landroid/view/DisplayCutout;",
        )
        val launcherDeclFindings = Api26BytecodeScanner.scanClassBytes(
            "com/rustedwarfare/reforge/android/AndroidPlatformBridge.class",
            badLauncherFieldSig,
            index,
        )
        assertTrue(
            launcherDeclFindings.any { it.contains("DeclarationType android/view/DisplayCutout") },
            "DeclarationType on AndroidPlatformBridge.class must never be exempted by SDK_INT local code allowlist: $launcherDeclFindings",
        )
    }

    @Test
    fun `AUTO mode tablet touch onboarding and live mouse-touch hot-switch clear dangling gestures and hover`() = withHeadlessGdx {
        val tmpDir = Files.createTempDirectory("p029-004-auto-switch-")
        val font = BitmapFont(
            BitmapFont.BitmapFontData(),
            com.badlogic.gdx.utils.Array.with(TextureRegion()),
            true,
        )
        val skin = object : Skin() {
            override fun newDrawable(name: String?, tint: com.badlogic.gdx.graphics.Color?): Drawable = BaseDrawable()
        }.apply {
            val d = BaseDrawable()
            add("default", font, BitmapFont::class.java)
            add("white", TextureRegion(), TextureRegion::class.java)
            add("white", d, Drawable::class.java)
            add("default", com.badlogic.gdx.scenes.scene2d.ui.Label.LabelStyle(font, com.badlogic.gdx.graphics.Color.WHITE))
            add("default", com.badlogic.gdx.scenes.scene2d.ui.TextButton.TextButtonStyle(d, d, d, font))
            add("default", com.badlogic.gdx.scenes.scene2d.ui.TextField.TextFieldStyle(font, com.badlogic.gdx.graphics.Color.WHITE, d, d, d))
            add("default", com.badlogic.gdx.scenes.scene2d.ui.CheckBox.CheckBoxStyle(d, d, font, com.badlogic.gdx.graphics.Color.WHITE))
            add(
                "default",
                com.badlogic.gdx.scenes.scene2d.ui.SelectBox.SelectBoxStyle(
                    font,
                    com.badlogic.gdx.graphics.Color.WHITE,
                    d,
                    com.badlogic.gdx.scenes.scene2d.ui.ScrollPane.ScrollPaneStyle(),
                    com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle(
                        font,
                        com.badlogic.gdx.graphics.Color.WHITE,
                        com.badlogic.gdx.graphics.Color.LIGHT_GRAY,
                        d,
                    ),
                ),
            )
        }
        val headlessViewport = object : com.badlogic.gdx.utils.viewport.Viewport() {
            override fun apply(centerCamera: Boolean) = Unit
            override fun update(screenWidth: Int, screenHeight: Int, centerCamera: Boolean) {
                setScreenBounds(0, 0, screenWidth, screenHeight)
            }
            override fun unproject(screenCoords: com.badlogic.gdx.math.Vector2): com.badlogic.gdx.math.Vector2 =
                screenCoords.set(screenCoords.x, screenHeight - screenCoords.y)
        }.apply {
            camera = object : com.badlogic.gdx.graphics.OrthographicCamera() {
                override fun update() = Unit
                override fun update(updateFrustum: Boolean) = Unit
            }
            setWorldSize(960f, 2400f)
            setScreenBounds(0, 0, 960, 2400)
        }
        val stage = Stage(headlessViewport, HeadlessNoOpBatch())
        try {
            val store = UserSettingsStore(tmpDir.resolve("settings.json"))
            assertEquals(InputControlMode.AUTO, store.effective.inputControlMode)
            assertFalse(store.effective.touchPresetChosen)

            val androidScreen = BootstrapScreen(
                touchControls = true,
                openSetup = false,
                userSettingsStore = store,
                isAndroidPlatform = true,
            )
            androidScreen.setPlatformDeviceFormFactor(DeviceFormFactor.TABLET)
            androidScreen.stage = stage

            // 1. Tablet initial startup defaults to touch mode (externalPointerOrKeyboardConnected = false),
            //    so MainMenuScreen shows the first-time touch preset onboarding dual-card modal!
            assertTrue(androidScreen.effectiveTouchControls)
            assertEquals(DeviceFormFactor.TABLET, androidScreen.effectiveDeviceFormFactor)
            val mainMenu = MainMenuScreen(
                skin = skin,
                appShell = androidScreen.appShell,
                themeProvider = { UiTheme.DEFAULT },
                assetResolverProvider = { UiThemeAssetResolver() },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                scaleProvider = { 1f },
                touchControlsProvider = { androidScreen.effectiveTouchControls },
                touchPresetChosenProvider = { store.effective.touchPresetChosen },
                onChooseTouchPreset = { preset -> store.update { it.withTouchPreset(preset, markChosen = true) } },
                onSelectSkirmish = {},
                onSelectSandbox = {},
                onSelectSettings = {},
                onSelectQuit = {},
            )
            assertTrue(mainMenu.touchPresetOnboardingVisible, "Tablet AUTO startup must display first-time touch onboarding modal")

            // Track stage hover actor to prove mode transitions clean up Scene2D hover state
            var hoverActive = false
            val hoverProbe = Actor().apply {
                setBounds(100f, 100f, 200f, 80f)
                addListener(object : InputListener() {
                    override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                        if (pointer == -1) hoverActive = true
                    }
                    override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                        if (pointer == -1) hoverActive = false
                    }
                })
            }
            stage.addActor(hoverProbe)

            // Seed active touch ownership + camera joystick + minimap touch state before mouse takeover
            assertTrue(androidScreen.inGameScreen.touchOwnership.claim(0, TouchPointerOwner.BATTLEFIELD_SINGLE))
            androidScreen.inGameScreen.minimapCapturedPointer = 1
            assertTrue(androidScreen.inGameScreen.cameraJoystick.press(2, 0.5, 0.5))
            assertNotNull(androidScreen.inGameScreen.cameraJoystickPointerForTest)

            // 2. Real mouse/keyboard event flips to desktop mode -> hides onboarding, hides touch UI, clears dangling pointers
            androidScreen.setExternalPointerOrKeyboardConnected(true)
            assertFalse(androidScreen.effectiveTouchControls)
            assertEquals(DeviceFormFactor.DESKTOP, androidScreen.effectiveDeviceFormFactor)
            assertFalse(mainMenu.touchPresetOnboardingVisible)
            assertNull(androidScreen.inGameScreen.touchOwnership.ownerOf(0))
            assertEquals(-1, androidScreen.inGameScreen.minimapCapturedPointerForTest)
            assertNull(androidScreen.inGameScreen.cameraJoystickPointerForTest)

            // Simulate desktop mouse hover on stage actor (with ApplicationType.Desktop enabled so Scene2D updates mouseOverActor)
            val prevApp = com.badlogic.gdx.Gdx.app
            com.badlogic.gdx.Gdx.app = java.lang.reflect.Proxy.newProxyInstance(
                com.badlogic.gdx.Application::class.java.classLoader,
                arrayOf(com.badlogic.gdx.Application::class.java),
            ) { _, method, args ->
                if (method.name == "getType") {
                    com.badlogic.gdx.Application.ApplicationType.Desktop
                } else {
                    method.invoke(prevApp, *(args ?: emptyArray()))
                }
            } as com.badlogic.gdx.Application
            try {
                stage.mouseMoved(150, 2400 - 140)
                stage.act(0f)
                assertTrue(hoverActive, "Expected desktop mouse hover to enter probe actor")

                // 3. Finger / active stylus touch switches back to touch mode -> restores TABLET form factor, clears hover, re-shows onboarding
                androidScreen.setExternalPointerOrKeyboardConnected(false)
                assertTrue(androidScreen.effectiveTouchControls)
                assertEquals(DeviceFormFactor.TABLET, androidScreen.effectiveDeviceFormFactor)
                assertFalse(hoverActive, "Switching from desktop back to touch must clear lingering Scene2D mouse hover state")
                assertEquals(-1, androidScreen.inGameScreen.shortcutRouter.lastMouseMovedScreenX)
                assertNull(androidScreen.inGameScreen.shortcutRouter.lastCursorWorld)
                assertTrue(mainMenu.touchPresetOnboardingVisible)
            } finally {
                com.badlogic.gdx.Gdx.app = prevApp
            }

            // 4. SandboxInput active target mode & held modifiers are cleanly cancelled on mode switch
            val fixtures = resolveFixturesDir(findRepoRoot())
            val pack = assertIs<ContentResult.Success<LoadedContentPack>>(
                ContentLoader.loadContentPack(fixtures.resolve("phase-seven-sandbox/json/package")),
            ).value
            val base = ControlledScenario.load(fixtures.resolve("production-combat/combat"))
            val spawns = listOf(
                UnitSpawn("p1-builder", "p1", "builder", Position(200.0, 200.0), 0.0),
                UnitSpawn("p2-cc", "p2", "commandCenter", Position(900.0, 900.0), 0.0),
            )
            val scenario = base.copy(
                map = MapDefinition(60, 60, 20, 20, emptyList(), IntArray(3600), BlockingGrid(60, 60, BooleanArray(3600))),
                unitDefinitions = pack.units,
                players = listOf(Player("p1", PlayerControl.LOCAL, "team-A"), Player("p2", PlayerControl.AI, "team-B")),
                units = spawns,
                combatContract = CombatContract(12345, -1, mapOf("p1-builder" to 10L, "p2-cc" to 11L), 30L),
                economyContract = EconomyContract(mapOf("p1" to 4000L, "p2" to 4000L)),
                matchRulesContract = MatchRulesContract(winMode = MatchWinMode.SANDBOX),
            )
            SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG, localPlayerId = "p1")).use { session ->
                val mapInput = SandboxInput(
                    session = { session },
                    projection = { MapProjection(1200.0, 1200.0) },
                    uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
                    active = { true },
                    editing = { false },
                    pressed = { false },
                    touchControlsProvider = { androidScreen.effectiveTouchControls },
                )
                assertTrue(mapInput.beginBlueprintCopyArea())
                assertTrue(mapInput.hasActiveTargetState)
                mapInput.cancel()
                assertFalse(mapInput.hasActiveTargetState)
            }

            // 5. First manual settings switch (AUTO -> FORCE_DESKTOP) cleans up Stage hover even before any event-source flip
            val manualStore = UserSettingsStore(tmpDir.resolve("manual-settings.json"))
            val manualScreen = BootstrapScreen(
                touchControls = true,
                openSetup = false,
                userSettingsStore = manualStore,
                isAndroidPlatform = true,
            )
            manualScreen.stage = stage
            manualScreen.skin = skin
            val manualCreated = ArrayList<() -> Unit>()
            val prevApp2 = com.badlogic.gdx.Gdx.app
            val prevFiles2 = com.badlogic.gdx.Gdx.files
            com.badlogic.gdx.Gdx.files = java.lang.reflect.Proxy.newProxyInstance(
                com.badlogic.gdx.Files::class.java.classLoader,
                arrayOf(com.badlogic.gdx.Files::class.java),
            ) { _, method, _ ->
                when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    else -> null
                }
            } as com.badlogic.gdx.Files
            com.badlogic.gdx.Gdx.app = java.lang.reflect.Proxy.newProxyInstance(
                com.badlogic.gdx.Application::class.java.classLoader,
                arrayOf(com.badlogic.gdx.Application::class.java),
            ) { _, method, args ->
                if (method.name == "getType") {
                    com.badlogic.gdx.Application.ApplicationType.Desktop
                } else {
                    method.invoke(prevApp2, *(args ?: emptyArray()))
                }
            } as com.badlogic.gdx.Application
            try {
                manualScreen.outGameFactory.buildOutGameScreensAndPanels(manualCreated)
                // Re-add hoverProbe on top of built screens so stage hit resolves hoverProbe cleanly
                stage.addActor(hoverProbe)
                hoverProbe.toFront()
                assertEquals(true, manualScreen.lastObservedTouchControls, "Settings screen construction must initialize lastObservedTouchControls")
                stage.mouseMoved(150, 2400 - 140)
                stage.act(0f)
                assertTrue(hoverActive, "Expected hover active before first manual Settings mode switch")

                // Trigger first manual AUTO -> FORCE_DESKTOP change through real SettingsScreen control callback
                manualScreen.outGameShell.settingsScreen.sectionControls.inputControlModeSegmented.select(InputControlMode.FORCE_DESKTOP)
                assertFalse(manualScreen.effectiveTouchControls)
                assertFalse(hoverActive, "First manual Settings AUTO -> FORCE_DESKTOP switch must clear Stage hover state")
            } finally {
                com.badlogic.gdx.Gdx.app = prevApp2
                com.badlogic.gdx.Gdx.files = prevFiles2
                manualCreated.asReversed().forEach { runCatching { it() } }
            }

            // 6. FORCE_TOUCH and FORCE_DESKTOP remain strictly locked against live event-source changes
            store.update { it.copy(inputControlMode = InputControlMode.FORCE_TOUCH) }
            androidScreen.setExternalPointerOrKeyboardConnected(true)
            assertTrue(androidScreen.effectiveTouchControls)
            assertEquals(DeviceFormFactor.TABLET, androidScreen.effectiveDeviceFormFactor)

            store.update { it.copy(inputControlMode = InputControlMode.FORCE_DESKTOP) }
            androidScreen.setExternalPointerOrKeyboardConnected(false)
            assertFalse(androidScreen.effectiveTouchControls)
            assertEquals(DeviceFormFactor.DESKTOP, androidScreen.effectiveDeviceFormFactor)

            mainMenu.close()
        } finally {
            stage.dispose()
            font.dispose()
            skin.dispose()
            tmpDir.toFile().deleteRecursively()
        }
    }

    private fun resolveFixturesDir(repoRoot: Path): Path =
        System.getProperty("public.fixtures.dir")?.let { Paths.get(it) }
            ?: repoRoot.resolve("SimulationTest/public/inputs")

    private fun discoverLocalAndroidSdkRoot(repoRoot: Path): Path? {
        for (envKey in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            val raw = System.getenv(envKey)?.trim().orEmpty()
            if (raw.isNotEmpty()) {
                val p = runCatching { Paths.get(raw) }.getOrNull()
                if (p != null && Files.isDirectory(p)) return p
            }
        }
        val localPropsFile = repoRoot.resolve("Engine/local.properties")
        if (Files.isRegularFile(localPropsFile)) {
            val props = Properties()
            Files.newInputStream(localPropsFile).use { props.load(it) }
            val sdkDir = props.getProperty("sdk.dir")?.trim().orEmpty()
            if (sdkDir.isNotEmpty()) {
                val p = runCatching { Paths.get(sdkDir) }.getOrNull()
                if (p != null && Files.isDirectory(p)) return p
            }
        }
        return null
    }

    /**
     * Synthesizes a minimal, spec-compliant Java 17 (`major = 61`) `.class` binary containing:
     * - a 2-slot `CONSTANT_Long` (`tag = 5`),
     * - a `CONSTANT_MethodHandle` (`tag = 15`) + `CONSTANT_InvokeDynamic` (`tag = 18`) referencing
     *   D8-desugared `LambdaMetafactory.metafactory`,
     * - the caller-specified `Methodref` (`tag = 10`) or `InterfaceMethodref` (`tag = 11`), and
     * - one field with [fieldDescriptor].
     */
    private fun synthesizeJava17ClassBytes(
        thisClassName: String,
        refTag: Int,
        refOwner: String,
        refName: String,
        refDesc: String,
        fieldDescriptor: String,
    ): ByteArray {
        val baos = ByteArrayOutputStream(512)
        val out = DataOutputStream(baos)
        out.writeInt(0xCAFEBABE.toInt())
        out.writeShort(0)  // minor
        out.writeShort(61) // major = Java 17

        // Constant pool slots:
        // 1: Utf8 thisClassName
        // 2: Class #1
        // 3: Utf8 "java/lang/Object"
        // 4: Class #3
        // 5..6: Long (2 slots!)
        // 7: Utf8 "java/lang/invoke/LambdaMetafactory"
        // 8: Class #7
        // 9: Utf8 "metafactory"
        // 10: Utf8 "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;"
        // 11: NameAndType #9:#10
        // 12: Methodref #8.#11
        // 13: MethodHandle kind=6 (REF_invokeStatic) -> #12
        // 14: Utf8 "run"
        // 15: Utf8 "()Ljava/lang/Runnable;"
        // 16: NameAndType #14:#15
        // 17: InvokeDynamic bsm=0, nt=#16
        // 18: Utf8 refOwner
        // 19: Class #18
        // 20: Utf8 refName
        // 21: Utf8 refDesc
        // 22: NameAndType #20:#21
        // 23: Methodref / InterfaceMethodref #19.#22
        // 24: Utf8 "probeField"
        // 25: Utf8 fieldDescriptor
        out.writeShort(26) // constant_pool_count = 26 (slots 1..25)

        fun writeUtf8(s: String) {
            out.writeByte(1)
            out.writeUTF(s)
        }
        fun writeClass(nameIdx: Int) {
            out.writeByte(7)
            out.writeShort(nameIdx)
        }
        fun writeNameAndType(nIdx: Int, dIdx: Int) {
            out.writeByte(12)
            out.writeShort(nIdx)
            out.writeShort(dIdx)
        }

        writeUtf8(thisClassName) // 1
        writeClass(1) // 2
        writeUtf8("java/lang/Object") // 3
        writeClass(3) // 4
        out.writeByte(5) // 5..6 CONSTANT_Long
        out.writeLong(0x0102030405060708L)
        writeUtf8("java/lang/invoke/LambdaMetafactory") // 7
        writeClass(7) // 8
        writeUtf8("metafactory") // 9
        writeUtf8("(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;") // 10
        writeNameAndType(9, 10) // 11
        out.writeByte(10); out.writeShort(8); out.writeShort(11) // 12 Methodref
        out.writeByte(15); out.writeByte(6); out.writeShort(12) // 13 MethodHandle
        writeUtf8("run") // 14
        writeUtf8("()Ljava/lang/Runnable;") // 15
        writeNameAndType(14, 15) // 16
        out.writeByte(18); out.writeShort(0); out.writeShort(16) // 17 InvokeDynamic
        writeUtf8(refOwner) // 18
        writeClass(18) // 19
        writeUtf8(refName) // 20
        writeUtf8(refDesc) // 21
        writeNameAndType(20, 21) // 22
        out.writeByte(refTag); out.writeShort(19); out.writeShort(22) // 23
        writeUtf8("probeField") // 24
        writeUtf8(fieldDescriptor) // 25

        out.writeShort(0x0021) // ACC_PUBLIC | ACC_SUPER
        out.writeShort(2) // this_class
        out.writeShort(4) // super_class
        out.writeShort(0) // interfaces_count
        out.writeShort(1) // fields_count = 1
        out.writeShort(0x0002) // ACC_PRIVATE
        out.writeShort(24) // field name_index
        out.writeShort(25) // field descriptor_index
        out.writeShort(0) // field attributes_count
        out.writeShort(0) // methods_count = 0
        out.writeShort(0) // class attributes_count = 0
        out.flush()
        return baos.toByteArray()
    }
}
