package com.rustedwarfare.reforge.core.sim.script

enum class ScriptHazardKind { SIGNAL, FEEDBACK, POLL, BUDGET }

data class ScriptHazard(val kind: ScriptHazardKind, val chain: List<ScriptSourcePos>)
