package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.Position
import java.util.Collections

enum class DecisionReason {
    UNKNOWN, PREPARE, DEVELOP, REPOSITION, SCOUT, PATROL, RALLY, ADVANCE, ENGAGE, REPAIR, RECALL,
    STALLED_ASSAULT, LOST_ASSAULT, SCOUT_FLANK, FLANK_ADVANCE, DIRECT_ROUTE_REOPENED,
}

enum class SquadPhase { STAGING, RALLYING, ADVANCING, ENGAGING, PATROLLING, REPAIRING, RECALLING }

/** A smaller cost is preferred among candidates of the same class. */
data class DecisionCandidate(val position: Position, val cost: Double)

/** No live units, observations, world handles or unfiltered engine events cross the audit boundary. */
@ConsistentCopyVisibility
data class DecisionAuditRecord internal constructor(
    val step: Long, val observedStep: Long, val playerId: String, val difficulty: BasicAiDifficulty?, val personality: AiPersonality?,
    val ownUnits: Int, val visibleEnemies: Int, val credits: Double?,
    val phases: Map<SquadPhase, Int>, val reason: DecisionReason, val reasons: List<DecisionReason>,
    val target: Position?, val candidates: List<DecisionCandidate>, val actionIds: List<String>,
    val accepted: Int, val rejected: Int, val commands: Int, val deferred: Int,
)

interface AuditedAiController : AiController {
    val latestDecision: DecisionAuditRecord?
    fun decisionHistory(): List<DecisionAuditRecord>
}

class DecisionHistory {
    private val entries = ArrayDeque<DecisionAuditRecord>(CAPACITY)
    val latest: DecisionAuditRecord? get() = entries.lastOrNull()

    fun clear() = entries.clear()

    fun add(record: DecisionAuditRecord) {
        if (entries.size == CAPACITY) entries.removeFirst()
        entries.addLast(record)
    }

    fun snapshot(): List<DecisionAuditRecord> = Collections.unmodifiableList(entries.toList())

    companion object {
        const val CAPACITY = 64
    }
}
