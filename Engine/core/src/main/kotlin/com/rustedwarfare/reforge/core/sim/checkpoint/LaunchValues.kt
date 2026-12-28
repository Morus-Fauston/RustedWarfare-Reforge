package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

internal fun StateWriter.writeScenario(value: Scenario) {
    stream.string(value.scenarioId)
    writeMapIdentity(value.map)
    stream.list(value.unitDefinitions.keys) { stream.string(it) }
    stream.list(value.players) { item -> writePlayer(item) }
    stream.list(value.units) { item -> writeUnitSpawn(item) }
    writeCoordinateModel(value.coordinateModel)
    writeTimeModel(value.timeModel)
    optional(value.movementContract) { item -> writeMovementContract(item) }
    optional(value.automaticVision) { item -> writeKnowledgeRules(item) }
    optional(value.combatContract) { item -> writeCombatContract(item) }
    optional(value.economyContract) { item -> writeEconomyContract(item) }
    optional(value.maintenanceContract) { item -> writeMaintenanceContract(item) }
    stream.boolean(value.nukesEnabled)
    optional(value.matchRulesContract) { item -> writeMatchRulesContract(item) }
    stream.string(value.defaultWorldId)
    stream.list(value.subWorlds) { sw ->
        string(sw.worldId)
        boolean(sw.wakeOnEnter)
        boolean(sw.initiallySelectable)
        optional(sw.displayName) { string(it) }
        writeMapIdentity(sw.map)
    }
    optional(value.scriptEntry) { stream.string(it) }
    stream.map(value.scriptSources.toSortedMap()) { k, v -> string(k); string(v) }
    optional(value.compiledScript?.contentHash) { stream.string(it) }
}

internal fun StateReader.readScenario(): Scenario {
    val scenarioId = stream.string()
    val map = readMapIdentity()
    val unitDefinitions = stream.list { stream.string() }.associateWith(definitions::getValue)
    val players = stream.list { readPlayer() }
    val units = stream.list { readUnitSpawn() }
    val coordinateModel = readCoordinateModel()
    val timeModel = readTimeModel()
    val movementContract = optional { readMovementContract() }
    val automaticVision = optional { readKnowledgeRules() }
    val combatContract = optional { readCombatContract() }
    val economyContract = optional { readEconomyContract() }
    val maintenanceContract = optional { readMaintenanceContract() }
    val nukesEnabled = stream.boolean()
    val matchRulesContract = optional { readMatchRulesContract() }
    val defaultWorldId = stream.string()
    val subWorlds = stream.list {
        val wid = string()
        val wake = boolean()
        val selectable = boolean()
        val label = optional { string() }
        val swMap = readSubWorldMapIdentity(wid, defaultWorldId)
        ScenarioSubWorld(wid, swMap, wake, label, selectable)
    }
    val savedEntry = optional { stream.string() }
    val savedSources = stream.map { string() to string() }
    val savedScriptHash = optional { stream.string() }
    val effectiveEntry = savedEntry ?: scriptEntry
    val effectiveSources = if (savedSources.isNotEmpty()) savedSources else scriptSources
    val resolvedCompiled = when {
        compiledScript != null -> {
            require(savedScriptHash == null || savedScriptHash == compiledScript.contentHash) {
                "Map script content hash changed"
            }
            compiledScript
        }
        effectiveEntry != null && effectiveSources.isNotEmpty() -> {
            val objectsByWorld = if (subWorlds.isNotEmpty()) {
                subWorlds.associateTo(LinkedHashMap()) { it.worldId to it.map.mapObjects }
            } else {
                linkedMapOf(defaultWorldId to map.mapObjects)
            }
            val catalog = com.rustedwarfare.reforge.core.sim.script.ScriptWorldCatalog(defaultWorldId, objectsByWorld)
            val res = com.rustedwarfare.reforge.core.sim.script.RwcmdCompiler.compile(effectiveEntry, effectiveSources, catalog)
            val compiled = (res as? com.rustedwarfare.reforge.core.sim.script.ScriptCompileResult.Ok)?.program
                ?: throw IllegalArgumentException(
                    "Failed to restore map script: ${(res as? com.rustedwarfare.reforge.core.sim.script.ScriptCompileResult.Err)?.errors?.firstOrNull()?.message}",
                )
            require(savedScriptHash == null || savedScriptHash == compiled.contentHash) {
                "Restored map script hash mismatch"
            }
            compiled
        }
        else -> null
    }
    require((savedScriptHash != null) == (resolvedCompiled != null)) {
        "Checkpoint script presence mismatch"
    }
    return Scenario(
        scenarioId = scenarioId,
        map = map,
        unitDefinitions = unitDefinitions,
        players = players,
        units = units,
        coordinateModel = coordinateModel,
        timeModel = timeModel,
        movementContract = movementContract,
        automaticVision = automaticVision,
        combatContract = combatContract,
        economyContract = economyContract,
        maintenanceContract = maintenanceContract,
        nukesEnabled = nukesEnabled,
        matchRulesContract = matchRulesContract,
        defaultWorldId = defaultWorldId,
        subWorlds = subWorlds,
        compiledScript = resolvedCompiled,
        scriptEntry = effectiveEntry,
        scriptSources = effectiveSources,
    )
}

internal fun StateWriter.writePlayer(value: Player) {
    stream.string(value.playerId)
    stream.int(value.control.ordinal)
    optional(value.teamId) { item -> stream.string(item) }
}

internal fun StateReader.readPlayer(): Player = Player(
    playerId = stream.string(),
    control = stream.ordinal(PlayerControl.entries),
    teamId = optional { stream.string() },
)

internal fun StateWriter.writeUnitSpawn(value: UnitSpawn) {
    stream.string(value.unitId)
    stream.string(value.ownerPlayerId)
    stream.string(value.typeId)
    writePosition(value.position)
    stream.double(value.heading)
    stream.double(value.height)
    stream.list(value.initialPatrolWaypoints) { item -> writePosition(item) }
    optional(value.initialAttackTargetId) { item -> stream.string(item) }
    optional(value.initialSubmarineSurfaced) { item -> stream.boolean(item) }
    stream.map(value.initialAttachmentOverrides) { key, item -> stream.int(key); stream.string(item) }
    stream.boolean(value.immortalTarget)
    stream.boolean(value.exhibitionPedestal)
    stream.boolean(value.pacifistShowcase)
    stream.boolean(value.exhibitionHoldPosition)
    stream.boolean(value.exhibitionKeepAlive)
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readUnitSpawn(): UnitSpawn = UnitSpawn(
    unitId = stream.string(),
    ownerPlayerId = stream.string(),
    typeId = stream.string(),
    position = readPosition(),
    heading = stream.double(),
    height = stream.double(),
    initialPatrolWaypoints = stream.list { readPosition() },
    initialAttackTargetId = optional { stream.string() },
    initialSubmarineSurfaced = optional { stream.boolean() },
    initialAttachmentOverrides = stream.map { stream.int() to stream.string() },
    immortalTarget = stream.boolean(),
    exhibitionPedestal = stream.boolean(),
    pacifistShowcase = stream.boolean(),
    exhibitionHoldPosition = stream.boolean(),
    exhibitionKeepAlive = stream.boolean(),
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeCoordinateModel(value: CoordinateModel) {
    stream.string(value.id)
    stream.string(value.space)
    stream.string(value.xAxis)
    stream.string(value.yAxis)
    stream.string(value.origin)
    stream.string(value.unit)
    stream.string(value.valueType)
    stream.string(value.precision)
}

internal fun StateReader.readCoordinateModel(): CoordinateModel = CoordinateModel(
    id = stream.string(),
    space = stream.string(),
    xAxis = stream.string(),
    yAxis = stream.string(),
    origin = stream.string(),
    unit = stream.string(),
    valueType = stream.string(),
    precision = stream.string(),
)

internal fun StateWriter.writeTimeModel(value: TimeModel) {
    stream.string(value.id)
    stream.string(value.deltaUnit)
    stream.string(value.precision)
    stream.string(value.stepRule)
}

internal fun StateReader.readTimeModel(): TimeModel = TimeModel(
    id = stream.string(),
    deltaUnit = stream.string(),
    precision = stream.string(),
    stepRule = stream.string(),
)

internal fun StateWriter.writeMovementContract(value: MovementContract) {
    stream.double(value.pathPointRadius)
    stream.double(value.targetRadius)
}

internal fun StateReader.readMovementContract(): MovementContract = MovementContract(
    pathPointRadius = stream.double(),
    targetRadius = stream.double(),
)

internal fun StateWriter.writeKnowledgeRules(value: KnowledgeRules) {
    stream.int(value.retention.ordinal)
    stream.int(value.pathSource.ordinal)
    stream.boolean(value.shareAlliedVision)
    stream.boolean(value.initialTerrainKnown)
}

internal fun StateReader.readKnowledgeRules(): KnowledgeRules = KnowledgeRules(
    retention = stream.ordinal(TerrainRetention.entries),
    pathSource = stream.ordinal(PathInformationSource.entries),
    shareAlliedVision = stream.boolean(),
    initialTerrainKnown = stream.boolean(),
)

internal fun StateWriter.writeCombatContract(value: CombatContract) {
    stream.int(value.worldSeed)
    stream.int(value.initialFrameCounter)
    stream.map(value.unitObjectIds) { key, item -> stream.string(key); stream.long(item) }
    stream.long(value.nextObjectId)
}

internal fun StateReader.readCombatContract(): CombatContract = CombatContract(
    worldSeed = stream.int(),
    initialFrameCounter = stream.int(),
    unitObjectIds = stream.map { stream.string() to stream.long() },
    nextObjectId = stream.long(),
)

internal fun StateWriter.writeEconomyContract(value: EconomyContract) {
    stream.map(value.initialBalances) { key, item -> stream.string(key); stream.long(item) }
}

internal fun StateReader.readEconomyContract(): EconomyContract = EconomyContract(
    initialBalances = stream.map { stream.string() to stream.long() },
)

internal fun StateWriter.writeMaintenanceContract(value: MaintenanceContract) {
    stream.map(value.basePrices) { key, item -> stream.string(key); stream.long(item) }
}

internal fun StateReader.readMaintenanceContract(): MaintenanceContract = MaintenanceContract(
    basePrices = stream.map { stream.string() to stream.long() },
)

internal fun StateWriter.writeMatchRulesContract(value: MatchRulesContract) {
    stream.int(value.winMode.ordinal)
    stream.float(value.incomeMultiplier)
}

internal fun StateReader.readMatchRulesContract(): MatchRulesContract = MatchRulesContract(
    winMode = stream.ordinal(MatchWinMode.entries),
    incomeMultiplier = stream.float(),
)

internal fun StateWriter.writePosition(value: Position) {
    stream.double(value.x)
    stream.double(value.y)
}

internal fun StateReader.readPosition(): Position = Position(
    x = stream.double(),
    y = stream.double(),
)
