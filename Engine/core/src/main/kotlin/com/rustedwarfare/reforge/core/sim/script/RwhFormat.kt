package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapObjectPropValue
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveRegistry
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Parsed declaration from a user module's optional `scripts/<module>.rwh` contract header. */
data class RwhProcDecl(
    val name: String,
    val params: List<ProcParam>,
    val pos: ScriptSourcePos,
)

data class RwhSignalDecl(
    val name: String,
    val pos: ScriptSourcePos,
)

data class ParsedRwhModuleHeader(
    val path: String,
    val procs: List<RwhProcDecl>,
    val signals: List<RwhSignalDecl>,
)

/**
 * Parser for progressive user module `.rwh` headers (`scripts/<module>.rwh`).
 *
 * Accepts `export proc <name>(<p>: <type>, ...)` (or bare `proc ...`) and
 * `export signal <name>` (or bare `signal ...`), plus `#` / `//` comments.
 */
object RwhModuleHeaderParser {
    fun parse(file: String, source: String): Pair<ParsedRwhModuleHeader, List<ScriptCompileError>> {
        val (tokens, lexErrors) = RwcmdLexer.tokenize(file, source)
        val errors = ArrayList<ScriptCompileError>(lexErrors)
        val procs = ArrayList<RwhProcDecl>()
        val signals = ArrayList<RwhSignalDecl>()
        val seenProcs = HashSet<String>()
        val seenSignals = HashSet<String>()
        var idx = 0

        fun peek() = tokens[idx.coerceIn(0, tokens.lastIndex)]
        fun advance(): RwcmdToken {
            val t = peek()
            if (idx < tokens.lastIndex) idx++
            return t
        }
        fun skipSep() {
            while (peek().kind == RwcmdTokenKind.NEWLINE || peek().kind == RwcmdTokenKind.SEMI) advance()
        }
        fun syncLine() {
            while (peek().kind != RwcmdTokenKind.EOF && peek().kind != RwcmdTokenKind.NEWLINE && peek().kind != RwcmdTokenKind.SEMI) {
                advance()
            }
        }

        skipSep()
        while (peek().kind != RwcmdTokenKind.EOF) {
            var cur = peek()
            if (cur.kind == RwcmdTokenKind.IDENT && cur.text == "export") {
                advance()
                cur = peek()
            }
            if (cur.kind == RwcmdTokenKind.IDENT && cur.text == "proc") {
                val startPos = advance().pos
                if (peek().kind != RwcmdTokenKind.IDENT) {
                    errors.add(ScriptCompileError("rwh-expected-proc-name", "Expected proc name in .rwh header", peek().pos))
                    syncLine()
                    skipSep()
                    continue
                }
                val nameTok = advance()
                if (peek().kind != RwcmdTokenKind.LPAREN) {
                    errors.add(ScriptCompileError("rwh-expected-lparen", "Expected '(' after proc '${nameTok.text}'", peek().pos))
                    syncLine()
                    skipSep()
                    continue
                }
                advance()
                val params = ArrayList<ProcParam>()
                var ok = true
                if (peek().kind != RwcmdTokenKind.RPAREN) {
                    while (true) {
                        if (peek().kind != RwcmdTokenKind.IDENT) {
                            errors.add(ScriptCompileError("rwh-expected-param", "Expected parameter name in .rwh", peek().pos))
                            ok = false
                            break
                        }
                        val pName = advance()
                        if (peek().kind != RwcmdTokenKind.COLON) {
                            errors.add(ScriptCompileError("rwh-expected-colon", "Expected ':' after parameter '${pName.text}'", peek().pos))
                            ok = false
                            break
                        }
                        advance()
                        if (peek().kind != RwcmdTokenKind.IDENT) {
                            errors.add(ScriptCompileError("rwh-expected-type", "Expected parameter type in .rwh", peek().pos))
                            ok = false
                            break
                        }
                        val pTypeTok = advance()
                        val pType = ScriptType.fromWireName(pTypeTok.text)?.takeIf { it != ScriptType.VOID }
                        if (pType == null) {
                            errors.add(ScriptCompileError("rwh-invalid-type", "Unknown type '${pTypeTok.text}' in .rwh", pTypeTok.pos))
                            ok = false
                            break
                        }
                        params.add(ProcParam(pName.text, pType))
                        if (peek().kind == RwcmdTokenKind.COMMA) {
                            advance()
                        } else {
                            break
                        }
                    }
                }
                if (ok && peek().kind == RwcmdTokenKind.RPAREN) {
                    advance()
                    if (!seenProcs.add(nameTok.text)) {
                        errors.add(ScriptCompileError("rwh-duplicate-proc", "Duplicate proc '${nameTok.text}' in .rwh", nameTok.pos))
                    } else {
                        procs.add(RwhProcDecl(nameTok.text, params, startPos))
                    }
                } else if (ok) {
                    errors.add(ScriptCompileError("rwh-expected-rparen", "Expected ')' in .rwh proc declaration", peek().pos))
                    syncLine()
                } else {
                    syncLine()
                }
            } else if (cur.kind == RwcmdTokenKind.IDENT && cur.text == "signal") {
                val startPos = advance().pos
                if (peek().kind != RwcmdTokenKind.IDENT && peek().kind != RwcmdTokenKind.STRING) {
                    errors.add(ScriptCompileError("rwh-expected-signal-name", "Expected signal name in .rwh", peek().pos))
                    syncLine()
                } else {
                    val sigTok = advance()
                    if (!seenSignals.add(sigTok.text)) {
                        errors.add(ScriptCompileError("rwh-duplicate-signal", "Duplicate signal '${sigTok.text}' in .rwh", sigTok.pos))
                    } else {
                        signals.add(RwhSignalDecl(sigTok.text, startPos))
                    }
                }
            } else {
                errors.add(ScriptCompileError("rwh-unexpected-token", "Unexpected token '${cur.text}' in .rwh header", cur.pos))
                syncLine()
            }
            skipSep()
        }
        return ParsedRwhModuleHeader(file, procs, signals) to errors
    }
}

/**
 * Deterministic single-source three-layer `.rwh` (Reforge World Header) exporter (`ADR-031 §6` / `ENG-P040-004`).
 *
 * Layer 1: `defs/std.rwh` (engine triggers, 6-domain [WorldPrimitiveRegistry] commands, `rand.*` & builtins).
 * Layer 2: `defs/mods/<mod_id>.rwh` (authoritative unit types, weapons, and tags of a loaded content pack).
 * Layer 3: `defs/map_objects.rwh` (all sub-worlds, `@object` geometry kinds, and static `props` key types).
 */
object RwhExporter {
    /** Exports Layer 1 (`defs/std.rwh`) directly from single-source engine registries. */
    fun exportStdRwh(): String {
        val sb = StringBuilder(4096)
        sb.append("// Reforge World Header (std.rwh) - Single-Source Engine Standard Library\n")
        sb.append("// Format: rwh-v1 | Fixed Step Rate: ").append(SCRIPT_TICKS_PER_SECOND).append(" ticks/s\n\n")

        sb.append("// All triggers: [once=true] [cooldown=<time>]. Unit events with a binding or filter throttle per instance.\n")
        sb.append("// Unit filters: [unit=@placed] [owner=...] [type=...] [tag=...]. Second subjects optional.\n")
        sb.append("// by=p1 or by=team:1; missing sources are null. hp_pct in 0..100; hp_ratio in 0..1.\n")
        for ((name, type) in SCRIPT_UNIT_PROP_TYPES) sb.append("// u.$name : ${type.wireName}\n")
        sb.append("triggers {\n")
        for (tk in TriggerKind.entries) {
            sb.append("    event ").append(tk.wireName)
                .append(" // [").append(tk.category).append("] ")
                .append(tk.syntax).append("\n")
        }
        sb.append("}\n\n")

        sb.append("commands {\n")
        for (sig in WorldPrimitiveRegistry.SIGNATURES) {
            sb.append("    cmd ").append(sig.verb)
                .append(" // [").append(sig.domain).append("] ")
                .append(sig.syntax).append("\n")
        }
        sb.append("}\n\n")

        sb.append("builtins {\n")
        for (bi in ScriptBuiltinKind.entries) {
            sb.append("    fn ").append(bi.wireName)
                .append(" // ").append(bi.syntax).append("\n")
        }
        sb.append("}\n")
        return sb.toString()
    }

    /** Exports Layer 2 (`defs/mods/<sanitized_mod_id>.rwh`) from a live loaded content pack. */
    fun exportModRwh(pack: LoadedContentPack): String {
        val sb = StringBuilder(4096)
        sb.append("// Reforge World Header (mod) - Content Pack: ").append(pack.id).append("\n")
        sb.append("// Format: rwh-v1 | Name: ").append(pack.name).append("\n\n")
        sb.append("mod \"").append(pack.id).append("\" {\n")
        val sortedUnits = pack.units.values.sortedBy { it.id }
        for (u in sortedUnits) {
            val kind = if (u.building != null) "building" else "unit"
            val domain = u.movement.type.name.lowercase()
            val weaponNames = u.combat?.namedWeapons?.ordered?.map { it.name }?.sorted().orEmpty()
            sb.append("    unit_type ").append(u.id)
                .append(" // ").append(kind)
                .append(", domain=").append(domain)
                .append(", tech=").append(u.techLevel)
            if (weaponNames.isNotEmpty()) {
                sb.append(", weapons=[").append(weaponNames.joinToString(",")).append("]")
            }
            sb.append("\n")
        }
        sb.append("}\n")
        return sb.toString()
    }

    /** Exports Layer 3 (`defs/map_objects.rwh`) from a loaded `.map` package. */
    fun exportMapObjectsRwh(pkg: LoadedMapPackage): String {
        val sb = StringBuilder(2048)
        sb.append("// Reforge World Header (map_objects.rwh) - Map: ").append(pkg.id).append("\n")
        sb.append("// Format: rwh-v1 | Default World: ").append(pkg.defaultWorldId).append("\n\n")
        for (world in pkg.worlds.sortedBy { it.id }) {
            sb.append("world ").append(world.id)
                .append(" // ").append(world.widthTiles).append("x").append(world.heightTiles)
                .append(" tileSize=").append(world.tileSize)
                .append(" wakeOnEnter=").append(world.wakeOnEnter).append("\n")
            sb.append("{\n")
            val namedObjects = world.objects
                .filter { !it.name.isNullOrBlank() }
                .sortedWith(compareBy<com.rustedwarfare.reforge.core.content.MapObjectDefinition> { it.name!! }.thenBy { it.uid })
            for (obj in namedObjects) {
                val shapeName = when (obj.shape) {
                    is MapObjectShape.Point -> "point"
                    is MapObjectShape.Rect -> "rect"
                    is MapObjectShape.Circle -> "circle"
                    is MapObjectShape.Ellipse -> "ellipse"
                    is MapObjectShape.Polygon -> "polygon"
                    is MapObjectShape.Polyline -> "polyline"
                }
                val ref = if (world.id == pkg.defaultWorldId) "@${obj.name}" else "@${world.id}:${obj.name}"
                sb.append(if (obj.preplaced) "    unit " else "    object ").append(ref)
                    .append(" : ").append(obj.kind.wireName).append("/").append(shapeName)
                if (obj.props.isNotEmpty()) {
                    val propPairs = obj.props.entries.sortedBy { it.key }.joinToString(", ") { (k, v) ->
                        val t = when (v) {
                            is MapObjectPropValue.StringValue -> "string"
                            is MapObjectPropValue.NumberValue -> "float"
                            is MapObjectPropValue.BooleanValue -> "bool"
                            is MapObjectPropValue.ArrayValue -> "array"
                            is MapObjectPropValue.ObjectValue -> "object"
                            MapObjectPropValue.NullValue -> "null"
                        }
                        "$k: $t"
                    }
                    sb.append(" { ").append(propPairs).append(" }")
                }
                sb.append("\n")
            }
            sb.append("}\n\n")
        }
        return sb.toString()
    }

    /** Sanitizes a content pack ID (e.g. `reforge:core`) into a portable cross-platform filename stem. */
    fun sanitizeModFileStem(modId: String): String =
        modId.replace(Regex("[^A-Za-z0-9._-]"), "_")

    /** Writes all 3 `.rwh` layers deterministically under `<outDir>/` (default `<mapDir>/defs/`). */
    fun exportAllToDirectory(
        pkg: LoadedMapPackage,
        contentPacks: List<LoadedContentPack>,
        outDir: Path,
    ): List<Path> {
        Files.createDirectories(outDir)
        val written = ArrayList<Path>()

        val stdPath = outDir.resolve("std.rwh")
        Files.write(stdPath, exportStdRwh().toByteArray(StandardCharsets.UTF_8))
        written.add(stdPath)

        val mapObjPath = outDir.resolve("map_objects.rwh")
        Files.write(mapObjPath, exportMapObjectsRwh(pkg).toByteArray(StandardCharsets.UTF_8))
        written.add(mapObjPath)

        if (contentPacks.isNotEmpty()) {
            val modsDir = outDir.resolve("mods")
            Files.createDirectories(modsDir)
            for (pack in contentPacks.sortedBy { it.id }) {
                val modPath = modsDir.resolve("${sanitizeModFileStem(pack.id)}.rwh")
                Files.write(modPath, exportModRwh(pack).toByteArray(StandardCharsets.UTF_8))
                written.add(modPath)
            }
        }
        return written
    }

    /** Extracts declared names from an exported `std.rwh` document for bidirectional parity verification. */
    fun parseExportedStdRwhSymbols(stdContent: String): Triple<Set<String>, Set<String>, Set<String>> {
        val triggers = LinkedHashSet<String>()
        val commands = LinkedHashSet<String>()
        val builtins = LinkedHashSet<String>()
        for (rawLine in stdContent.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("event ") -> triggers.add(line.substring(6).substringBefore(' ').trim())
                line.startsWith("cmd ") -> commands.add(line.substring(4).substringBefore(' ').trim())
                line.startsWith("fn ") -> builtins.add(line.substring(3).substringBefore(' ').trim())
            }
        }
        return Triple(triggers, commands, builtins)
    }
}

/**
 * Headless CLI entry point exporting three-layer `.rwh` headers for any `.map` package.
 * Usage: `--map <path-to-.map> [--out <defs-dir>] [--std-only]`
 */
object RwhExportCli {
    @JvmStatic
    fun main(args: Array<String>) {
        val exitCode = run(args)
        if (exitCode != 0) {
            kotlin.system.exitProcess(exitCode)
        }
    }

    fun run(args: Array<String>): Int {
        var mapPath: Path? = null
        var outDir: Path? = null
        var stdOnly = false
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--map" -> if (i + 1 < args.size) { mapPath = Paths.get(args[++i]) } else return 2
                "--out" -> if (i + 1 < args.size) { outDir = Paths.get(args[++i]) } else return 2
                "--std-only" -> stdOnly = true
                else -> return 2
            }
            i++
        }
        if (stdOnly) {
            val target = outDir ?: Paths.get("defs")
            Files.createDirectories(target)
            Files.write(target.resolve("std.rwh"), RwhExporter.exportStdRwh().toByteArray(StandardCharsets.UTF_8))
            return 0
        }
        val mPath = mapPath ?: return 2
        val loaded = when (val r = ContentLoader.loadMapPackage(mPath)) {
            is ContentResult.Success -> r.value
            is ContentResult.Failure -> {
                System.err.println("Failed to load map package: ${r.error}")
                return 1
            }
        }
        val corePack = when (val p = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> listOf(p.value)
            is ContentResult.Failure -> emptyList()
        }
        val targetDir = outDir ?: if (Files.isDirectory(mPath)) {
            mPath.resolve("defs")
        } else {
            (mPath.toAbsolutePath().parent ?: Paths.get(".")).resolve("defs")
        }
        RwhExporter.exportAllToDirectory(loaded, corePack, targetDir)
        return 0
    }
}
