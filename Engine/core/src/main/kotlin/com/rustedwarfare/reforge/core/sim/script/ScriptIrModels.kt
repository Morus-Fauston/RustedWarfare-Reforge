package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.sim.primitives.MapObjectRef
import com.rustedwarfare.reforge.core.sim.text.StyledTextSpan
import java.util.Collections

/** Authoritative fixed simulation step frequency used for compile-time time-literal folding. */
const val SCRIPT_TICKS_PER_SECOND: Long = 60L

/** Single-source property ID table shared by bytecode emitter and VM (`GET_UNIT_PROP`). */
internal val SCRIPT_UNIT_PROP_TYPES = linkedMapOf(
    "id" to ScriptType.STRING,
    "owner" to ScriptType.STRING,
    "type" to ScriptType.STRING,
    "world" to ScriptType.STRING,
    "hp" to ScriptType.FLOAT,
    "max_hp" to ScriptType.FLOAT,
    "hp_ratio" to ScriptType.FLOAT,
    "x" to ScriptType.FLOAT,
    "y" to ScriptType.FLOAT,
    "alive" to ScriptType.BOOL,
    "hp_pct" to ScriptType.FLOAT,
    "shield" to ScriptType.FLOAT,
    "energy" to ScriptType.FLOAT,
    "stockpile" to ScriptType.INT,
    "cargo_count" to ScriptType.INT,
    "tech_level" to ScriptType.INT,
    "is_ready" to ScriptType.BOOL,
)
val SCRIPT_UNIT_PROP_IDS: Map<String, Int> = SCRIPT_UNIT_PROP_TYPES.keys.withIndex().associate { it.value to it.index }

/** Exact source coordinates `<file>:<line>:<column>` (1-based) for compile & runtime diagnostics. */
data class ScriptSourcePos(
    val file: String,
    val line: Int,
    val column: Int,
) {
    override fun toString(): String = "$file:$line:$column"
}

/** Structured compile diagnostic returned when `.rwcmd` or `<module>.rwh` validation fails. */
data class ScriptCompileError(
    val code: String,
    val message: String,
    val pos: ScriptSourcePos,
) {
    override fun toString(): String = "[$code] $pos: $message"
}

sealed interface ScriptCompileResult {
    data class Ok(val program: CompiledMapScript) : ScriptCompileResult
    data class Err(val errors: List<ScriptCompileError>) : ScriptCompileResult
}

/** Static value types supported by `.rwcmd` variables, state declarations, and `proc` parameters. */
enum class ScriptType(val wireName: String) {
    INT("int"),
    FLOAT("float"),
    BOOL("bool"),
    STRING("string"),
    UNIT("unit"),
    OBJECT("object"),
    POINT("point"),
    VOID("void"),
    ;

    val isNumeric: Boolean get() = this == INT || this == FLOAT
    val isPersistableStateType: Boolean get() =
        this == INT || this == FLOAT || this == BOOL || this == STRING || this == UNIT

    companion object {
        private val byName: Map<String, ScriptType> = entries.associateBy { it.wireName }
        fun fromWireName(name: String): ScriptType? = byName[name.lowercase()]
    }
}

sealed interface ScriptLiteral {
    val type: ScriptType

    data class IntLit(val value: Long) : ScriptLiteral {
        override val type: ScriptType get() = ScriptType.INT
    }

    data class FloatLit(val value: Double) : ScriptLiteral {
        override val type: ScriptType get() = ScriptType.FLOAT
    }

    data class BoolLit(val value: Boolean) : ScriptLiteral {
        override val type: ScriptType get() = ScriptType.BOOL
    }

    data class StringLit(val value: String) : ScriptLiteral {
        override val type: ScriptType get() = ScriptType.STRING
    }

    data object NullLit : ScriptLiteral {
        override val type: ScriptType get() = ScriptType.UNIT
    }
}

/**
 * Single-source authoritative catalog of all 5-category trigger event headers (`ADR-031 §6`).
 * Shared directly by parser, compiler, runtime trigger bus (`006`), and `defs/std.rwh` export.
 */
enum class TriggerKind(
    val wireName: String,
    val category: String,
    val syntax: String,
    val summary: String,
    val defaultParamType: ScriptType? = null,
    val supportsOther: Boolean = false,
) {
    ON_START("start", "lifecycle_clock", "on start { ... }", "Fired once before step 0 simulation."),
    AFTER("after", "lifecycle_clock", "after <time> { ... }", "One-shot timer fired after <time> ticks (60t = 1s)."),
    EVERY("every", "lifecycle_clock", "every <time> [warmup=<time>] { ... }", "Periodic timer fired every <time> ticks."),
    ON_END("end", "lifecycle_clock", "on end { ... }", "Fired once on the step the match first becomes finished."),
    ON_ENTER("enter", "spatial_centroid", "on enter <@[world:]region> [owner=...] [type=...] [tag=...] [(u)] { ... }", "Fired when a unit centroid crosses into a region.", ScriptType.UNIT),
    ON_LEAVE("leave", "spatial_centroid", "on leave <@[world:]region> [owner=...] [type=...] [tag=...] [(u)] { ... }", "Fired when a unit centroid crosses out of a region.", ScriptType.UNIT),
    ON_AREA_HOLD("area_hold", "spatial_centroid", "on area_hold <@[world:]region> <time> [owner=...] [type=...] [tag=...] [(u)] { ... }", "Fired when matching unit(s) stay inside a region continuously for <time>.", ScriptType.UNIT),
    ON_AREA_CLEAR("area_clear", "spatial_centroid", "on area_clear <@[world:]region> [owner=...] [type=...] [tag=...] { ... }", "Fired when the last matching unit leaves or dies inside a region."),
    ON_UNIT_BORN("unit_born", "unit_combat", "on unit_born [owner=...] [type=...] [tag=...] [(u)] { ... }", "Fired when a new unit enters the battlefield.", ScriptType.UNIT),
    ON_UNIT_DAMAGED("unit_damaged", "unit_combat", "on unit_damaged [below_hp=<pct>%] [owner=...] [type=...] [tag=...] [(self, attacker)] { ... }", "Fired on damage or the first crossing of below_hp per unit.", ScriptType.UNIT, true),
    ON_UNIT_DIED("unit_died", "unit_combat", "on unit_died [owner=...] [type=...] [tag=...] [(victim, killer)] { ... }", "Fired when a unit is destroyed.", ScriptType.UNIT, true),
    ON_UNIT_KILL("unit_kill", "unit_edge", "on unit_kill [(self, victim)] { ... }", "Attributed kill.", ScriptType.UNIT, true),
    ON_UNIT_SPOTTED("unit_spotted", "unit_edge", "on unit_spotted [by=<player|team>] [(self, spotter)] { ... }", "Entered committed sight.", ScriptType.UNIT, true),
    ON_UNIT_HEALED("unit_healed", "unit_edge", "on unit_healed [above_hp=<pct>%] [(self, healer)] { ... }", "Reached threshold (default full).", ScriptType.UNIT, true),
    ON_UNIT_READY("unit_ready", "unit_edge", "on unit_ready [(self)] { ... }", "Construction finished.", ScriptType.UNIT),
    ON_UNIT_UPGRADED("unit_upgraded", "unit_edge", "on unit_upgraded [to_tech=<N>] [(self)] { ... }", "Advanced tech.", ScriptType.UNIT),
    ON_UNIT_STOCKPILE_REACH("unit_stockpile_reach", "unit_edge", "on unit_stockpile_reach [count=<N>] [(self)] { ... }", "Reached ammo threshold (default one).", ScriptType.UNIT),
    ON_UNIT_LOADED("unit_loaded", "unit_edge", "on unit_loaded [(passenger, carrier)] { ... }", "Entered transport.", ScriptType.UNIT, true),
    ON_UNIT_UNLOADED("unit_unloaded", "unit_edge", "on unit_unloaded [(passenger, carrier)] { ... }", "Exited transport.", ScriptType.UNIT, true),
    ON_UNIT_AGGRO("unit_aggro", "unit_edge", "on unit_aggro [(self, attacker)] { ... }", "Passive neutral became hostile.", ScriptType.UNIT, true),
    ON_UNIT_OWNER_CHANGED("unit_owner_changed", "unit_edge", "on unit_owner_changed [(self)] { ... }", "Changed ownership.", ScriptType.UNIT),
    ON_CREDITS_REACH("credits_reach", "economy_elimination", "on credits_reach <playerId> <amount> { ... }", "Fired when a seat's credits reach or exceed <amount>."),
    ON_PLAYER_ELIMINATED("player_eliminated", "economy_elimination", "on player_eliminated [playerId] [(p)] { ... }", "Fired when a seat is eliminated.", ScriptType.STRING),
    ON_BUTTON("button", "interaction", "on button <buttonId> [(clickerPlayer)] { ... }", "Activated by an accepted player click.", ScriptType.STRING),
    ON_SIGNAL("signal", "signal_transfer", "on signal <signalName> { ... }", "Fired when any script executes `emit <signalName>`."),
    ON_TRANSFER_ARRIVE("transfer_arrive", "signal_transfer", "on transfer_arrive [@[world:]target] [(u)] { ... }", "Fired at step end when a transferred unit arrives.", ScriptType.UNIT),
    ;

    companion object {
        private val byWire: Map<String, TriggerKind> = entries.associateBy { it.wireName }
        fun fromWireName(name: String): TriggerKind? = byWire[name.lowercase()]
    }
}

/** Single-source registry of script built-in pure/query/random functions (also exported to `std.rwh`). */
enum class ScriptBuiltinKind(
    val wireName: String,
    val syntax: String,
    val returnType: ScriptType,
    val minArgs: Int,
    val maxArgs: Int,
    val summary: String,
) {
    SPAWN("spawn", "spawn(typeId: string, x, y, owner: string [,count]) -> unit", ScriptType.UNIT, 3, 5,
        "Spawn at coordinates, point or @region and return the first born handle."),
    IS_ALIVE("is_alive", "is_alive(u: unit) -> bool", ScriptType.BOOL, 1, 1, "True if generational unit handle is still alive."),
    COUNT("count", "count(@e[...]) -> int", ScriptType.INT, 1, 1, "Count alive units matching a deterministic entity selector."),
    CREDITS_OF("credits_of", "credits_of(playerId: string) -> int", ScriptType.INT, 1, 1, "Current credits of a player seat."),
    RAND_INT("rand.int", "rand.int(min: int, max: int) -> int", ScriptType.INT, 2, 2, "Inclusive uniform integer from isolated Xoroshiro128++ mapLogicRng."),
    RAND_FLOAT("rand.float", "rand.float(min: float, max: float) -> float", ScriptType.FLOAT, 2, 2, "Uniform double in [min, max) from isolated mapLogicRng."),
    RAND_CHANCE("rand.chance", "rand.chance(probability: float) -> bool", ScriptType.BOOL, 1, 1, "Bernoulli trial using isolated mapLogicRng."),
    RAND_PICK("rand.pick", "rand.pick(a, b, ...) -> T", ScriptType.STRING, 1, 64, "Pick one argument uniformly from isolated mapLogicRng."),
    RAND_POINT("rand.point", "rand.point(@region, passable=land|water|hover|air) -> point", ScriptType.POINT, 1, 1, "Sample a legal unblocked coordinate inside a region using mapLogicRng."),
    MIN("min", "min(a: number, b: number) -> number", ScriptType.FLOAT, 2, 2, "Minimum of two numeric values."),
    MAX("max", "max(a: number, b: number) -> number", ScriptType.FLOAT, 2, 2, "Maximum of two numeric values."),
    ABS("abs", "abs(x: number) -> number", ScriptType.FLOAT, 1, 1, "Absolute value of a number."),
    FLOOR("floor", "floor(x: float) -> int", ScriptType.INT, 1, 1, "Floor float to 64-bit integer."),
    CEIL("ceil", "ceil(x: float) -> int", ScriptType.INT, 1, 1, "Ceiling float to 64-bit integer."),
    ROUND("round", "round(x: float) -> int", ScriptType.INT, 1, 1, "Round float to nearest 64-bit integer."),
    ;

    companion object {
        private val byName: Map<String, ScriptBuiltinKind> = entries.associateBy { it.wireName }
        fun fromWireName(name: String): ScriptBuiltinKind? = byName[name]
    }
}

/** Flat stack-machine opcodes executed by the bounded-quota VM (`ENG-P040-005`). */
enum class BytecodeOp {
    NOP,
    PUSH_INT,
    PUSH_FLOAT,
    PUSH_BOOL,
    PUSH_STRING,
    PUSH_OBJECT,
    PUSH_NULL,
    POP,
    LOAD_LOCAL,
    STORE_LOCAL,
    LOAD_STATE,
    STORE_STATE,
    ADD,
    SUB,
    MUL,
    DIV,
    MOD,
    NEG,
    EQ,
    NEQ,
    LT,
    LTE,
    GT,
    GTE,
    AND,
    OR,
    NOT,
    JUMP,
    JUMP_IF_FALSE,
    JUMP_IF_TRUE,
    CALL_PROC,
    RETURN,
    CALL_BUILTIN,
    GET_UNIT_PROP,
    GET_UNIT_VAR,
    SET_UNIT_VAR,
    PUSH_PREPLACED,
    GET_OBJECT_PROP,
    SELECT_UNITS,
    ITER_INIT,
    ITER_NEXT,
    FORMAT_STRING,
    EXEC_COMMAND,
    EMIT_SIGNAL,
    HALT,
}

/** Single compact immutable bytecode instruction (`a`, `b`, `c` are op-specific integer operands). */
data class ScriptInstr(
    val op: BytecodeOp,
    val a: Int = 0,
    val b: Int = 0,
    val c: Int = 0,
)

data class StateVarDecl(
    val slot: Int,
    val name: String,
    val type: ScriptType,
    val initialValue: ScriptLiteral,
    val pos: ScriptSourcePos,
)

data class ProcParam(
    val name: String,
    val type: ScriptType,
)

data class CompiledProc(
    val procIndex: Int,
    val qualifiedName: String,
    val modulePath: String,
    val name: String,
    val exported: Boolean,
    val params: List<ProcParam>,
    val entryPc: Int,
    val localCount: Int,
    val pos: ScriptSourcePos,
)

data class TriggerSpec(
    val id: String,
    val kind: TriggerKind,
    val modulePath: String,
    val worldId: String? = null,
    val objectRef: MapObjectRef? = null,
    val delayTicks: Long? = null,
    val intervalTicks: Long? = null,
    val warmupTicks: Long? = null,
    val ownerFilter: String? = null,
    val typeFilter: String? = null,
    val tagFilter: String? = null,
    val belowHpPercent: Double? = null,
    val otherName: String? = null,
    val aboveHpPercent: Double? = null,
    val observer: String? = null,
    val toTech: Int? = null,
    val count: Int? = null,
    val cooldownTicks: Long? = null,
    val unitFilter: String? = null,
    val once: Boolean = false,
    val creditsPlayerId: String? = null,
    val creditsThreshold: Long? = null,
    val signalName: String? = null,
    val paramName: String? = null,
    val paramType: ScriptType? = null,
    val entryPc: Int,
    val localCount: Int,
    val pos: ScriptSourcePos,
)

/**
 * Compiled command template evaluated at runtime by popping [exprCount] evaluated arguments
 * and substituting them into [parts] before dispatching directly to `WorldPrimitives`.
 */
sealed interface CommandArgPart {
    data class Literal(val text: String, val wasQuoted: Boolean) : CommandArgPart
    data class ExprSlot(val slotIndex: Int) : CommandArgPart
    data class InterpolatedString(
        val literalPieces: List<String>,
        val exprSlotIndices: List<Int>,
        val preParsedRichSpans: List<StyledTextSpan>? = null,
        val richPlaceholderSlots: List<Int> = emptyList(),
        val wasQuoted: Boolean = true,
    ) : CommandArgPart
}

data class CompiledCommandTemplate(
    val verb: String,
    val parts: List<CommandArgPart>,
    val exprCount: Int,
    val isRichTextCommand: Boolean,
)

/**
 * Immutable compiled `.rwcmd` flat bytecode program attached to `LoadedMapPackage` and `Scenario`
 * (`ADR-031 §6` / `ENG-P040-004`).
 */
class CompiledMapScript(
    val entryScript: String,
    moduleOrder: List<String>,
    stateVars: List<StateVarDecl>,
    procs: List<CompiledProc>,
    triggers: List<TriggerSpec>,
    instructions: List<ScriptInstr>,
    lineTable: List<ScriptSourcePos>,
    intPool: LongArray,
    floatPool: DoubleArray,
    stringPool: List<String>,
    objectPool: List<MapObjectRef>,
    selectorPool: List<String>,
    commandTemplates: List<CompiledCommandTemplate>,
    exportedSignalsByModule: Map<String, Set<String>>,
    val maxCallDepth: Int,
    val contentHash: String,
) {
    val moduleOrder: List<String> = Collections.unmodifiableList(ArrayList(moduleOrder))
    val stateVars: List<StateVarDecl> = Collections.unmodifiableList(ArrayList(stateVars))
    val procs: List<CompiledProc> = Collections.unmodifiableList(ArrayList(procs))
    val triggers: List<TriggerSpec> = Collections.unmodifiableList(ArrayList(triggers))
    val instructions: List<ScriptInstr> = Collections.unmodifiableList(ArrayList(instructions))
    val lineTable: List<ScriptSourcePos> = Collections.unmodifiableList(ArrayList(lineTable))
    private val _intPool: LongArray = intPool.copyOf()
    private val _floatPool: DoubleArray = floatPool.copyOf()
    val stringPool: List<String> = Collections.unmodifiableList(ArrayList(stringPool))
    val objectPool: List<MapObjectRef> = Collections.unmodifiableList(ArrayList(objectPool))
    val selectorPool: List<String> = Collections.unmodifiableList(ArrayList(selectorPool))
    val commandTemplates: List<CompiledCommandTemplate> = Collections.unmodifiableList(ArrayList(commandTemplates))
    val exportedSignalsByModule: Map<String, Set<String>> = Collections.unmodifiableMap(
        exportedSignalsByModule.mapValuesTo(LinkedHashMap()) { Collections.unmodifiableSet(LinkedHashSet(it.value)) },
    )

    /** Import diagnostics only. Never enter simulation identity or checkpoint state. */
    var hazards: List<ScriptHazard> = emptyList()
        internal set

    val intPoolSize: Int get() = _intPool.size
    val floatPoolSize: Int get() = _floatPool.size
    fun intConst(index: Int): Long = _intPool[index]
    fun floatConst(index: Int): Double = _floatPool[index]
    fun stateByName(name: String): StateVarDecl? = stateVars.firstOrNull { it.name == name }
    fun procByQualifiedName(qname: String): CompiledProc? = procs.firstOrNull { it.qualifiedName == qname }
    fun sourcePosAt(pc: Int): ScriptSourcePos =
        lineTable.getOrElse(pc) { ScriptSourcePos(entryScript, 1, 1) }

    override fun equals(other: Any?): Boolean =
        this === other || (other is CompiledMapScript && contentHash == other.contentHash && entryScript == other.entryScript)

    override fun hashCode(): Int = 31 * entryScript.hashCode() + contentHash.hashCode()
}
