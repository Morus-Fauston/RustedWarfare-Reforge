package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.sim.primitives.MapObjectRef

internal data class ParsedScriptModule(
    val path: String,
    val uses: List<UseDeclAst>,
    val states: List<StateDeclAst>,
    val procs: List<ProcDeclAst>,
    val triggers: List<TriggerDeclAst>,
)

internal data class UseDeclAst(
    val targetPath: String,
    val alias: String?,
    val pos: ScriptSourcePos,
)

internal data class StateDeclAst(
    val name: String,
    val type: ScriptType,
    val initialValue: ScriptLiteral,
    val pos: ScriptSourcePos,
)

internal data class ProcDeclAst(
    val name: String,
    val exported: Boolean,
    val params: List<ProcParam>,
    val body: List<StmtAst>,
    val pos: ScriptSourcePos,
)

internal data class TriggerDeclAst(
    val explicitId: String?,
    val kind: TriggerKind,
    val objectRefRaw: String? = null,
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
    val unitRef: String? = null,
    val once: Boolean = false,
    val creditsPlayerId: String? = null,
    val creditsThreshold: Long? = null,
    val signalName: String? = null,
    val paramName: String? = null,
    val body: List<StmtAst>,
    val pos: ScriptSourcePos,
)

internal enum class AssignOp { SET, ADD_ASSIGN, SUB_ASSIGN }
internal enum class UnaryOp { NEG, NOT }
internal enum class BinaryOp {
    ADD, SUB, MUL, DIV, MOD,
    EQ, NEQ, LT, LTE, GT, GTE,
    AND, OR,
}

internal sealed interface StmtAst {
    val pos: ScriptSourcePos

    data class LetStmt(
        val name: String,
        val explicitType: ScriptType?,
        val initializer: ExprAst,
        override val pos: ScriptSourcePos,
    ) : StmtAst

    data class SetStmt(
        val isState: Boolean,
        val targetName: String,
        val op: AssignOp,
        val unitKey: String?,
        val value: ExprAst,
        override val pos: ScriptSourcePos,
    ) : StmtAst

    data class IfBranch(val condition: ExprAst, val body: List<StmtAst>, val pos: ScriptSourcePos)

    data class IfStmt(
        val branches: List<IfBranch>,
        val elseBody: List<StmtAst>?,
        override val pos: ScriptSourcePos,
    ) : StmtAst

    data class ForEachStmt(
        val itemVar: String,
        val selectorRaw: String,
        val body: List<StmtAst>,
        override val pos: ScriptSourcePos,
    ) : StmtAst

    data class ProcCallStmt(
        val moduleAlias: String?,
        val procName: String,
        val args: List<ExprAst>,
        override val pos: ScriptSourcePos,
    ) : StmtAst

    data class EmitStmt(
        val signalName: String,
        override val pos: ScriptSourcePos,
    ) : StmtAst

    data class ReturnStmt(override val pos: ScriptSourcePos) : StmtAst

    data class CommandStmt(
        val verb: String,
        val args: List<CommandArgAst>,
        override val pos: ScriptSourcePos,
    ) : StmtAst
}

internal sealed interface CommandArgAst {
    val pos: ScriptSourcePos

    data class RawLiteral(
        val text: String,
        val wasQuoted: Boolean,
        val isObjectRef: Boolean = false,
        val isSelector: Boolean = false,
        override val pos: ScriptSourcePos,
    ) : CommandArgAst

    data class VarRef(val expr: ExprAst, override val pos: ScriptSourcePos) : CommandArgAst

    data class InterpolatedString(
        val rawTemplate: String,
        val literalPieces: List<String>,
        val exprs: List<ExprAst>,
        override val pos: ScriptSourcePos,
    ) : CommandArgAst
}

internal sealed interface ExprAst {
    val pos: ScriptSourcePos

    data class LiteralExpr(val literal: ScriptLiteral, override val pos: ScriptSourcePos) : ExprAst
    data class VarExpr(val name: String, override val pos: ScriptSourcePos) : ExprAst
    data class StateVarExpr(val name: String, override val pos: ScriptSourcePos) : ExprAst
    data class ObjectRefExpr(val rawRef: String, override val pos: ScriptSourcePos) : ExprAst
    data class SelectorExpr(val rawSelector: String, override val pos: ScriptSourcePos) : ExprAst
    data class MemberAccessExpr(val receiver: ExprAst, val member: String, override val pos: ScriptSourcePos) : ExprAst {
        var unitVarType: ScriptType? = null
        var unitProperty = false
    }
    data class ObjectPropExpr(val rawRef: String, val propKey: String, override val pos: ScriptSourcePos) : ExprAst
    data class UnaryExpr(val op: UnaryOp, val operand: ExprAst, override val pos: ScriptSourcePos) : ExprAst
    data class BinaryExpr(val op: BinaryOp, val left: ExprAst, val right: ExprAst, override val pos: ScriptSourcePos) : ExprAst
    data class BuiltinCallExpr(
        val builtinName: String,
        val positionalArgs: List<ExprAst>,
        val namedArgs: Map<String, String>,
        override val pos: ScriptSourcePos,
    ) : ExprAst
}

/** Resolved `@object` info used during compilation and `.rwh` export. */
internal data class ResolvedScriptObject(
    val ref: MapObjectRef,
    val worldId: String,
    val objectName: String,
)
