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

internal fun StateWriter.writeBuildingKnowledge(value: BuildingKnowledge) {
    stream.long(value.revision)
    stream.list(value.cells) { item -> stream.int(item.first); stream.int(item.second) }
}

internal fun StateReader.readBuildingKnowledge(): BuildingKnowledge = BuildingKnowledge(
    revision = stream.long(),
    cells = LinkedHashSet(stream.list { Pair(stream.int(), stream.int()) }),
)

internal fun StateWriter.writeStoredGhost(value: FogBuildingGhostMemory.StoredGhost) {
    writeFogBuildingGhost(value.ghost)
    stream.int(value.anchorCol)
    stream.int(value.anchorRow)
    stream.values(value.packedCells)
    stream.int(value.minCol)
    stream.int(value.maxCol)
    stream.int(value.minRow)
    stream.int(value.maxRow)
}

internal fun StateReader.readStoredGhost(): FogBuildingGhostMemory.StoredGhost = FogBuildingGhostMemory.StoredGhost(
    ghost = readFogBuildingGhost(),
    anchorCol = stream.int(),
    anchorRow = stream.int(),
    packedCells = stream.readLongArray(),
    minCol = stream.int(),
    maxCol = stream.int(),
    minRow = stream.int(),
    maxRow = stream.int(),
)

internal fun StateWriter.writeConstructionBlueprint(value: ConstructionBlueprint) {
    stream.string(value.blueprintId)
    stream.string(value.ownerPlayerId)
    writePosition(value.position)
    stream.string(value.desiredTypeId)
    stream.list(value.upgradeChainFromRoot) { item -> stream.string(item) }
    stream.int(value.recruitmentScope.ordinal)
    stream.long(value.createdAtStep)
}

internal fun StateReader.readConstructionBlueprint(): ConstructionBlueprint = ConstructionBlueprint(
    blueprintId = stream.string(),
    ownerPlayerId = stream.string(),
    position = readPosition(),
    desiredTypeId = stream.string(),
    upgradeChainFromRoot = immutable(stream.list { stream.string() }),
    recruitmentScope = stream.ordinal(BlueprintRecruitmentScope.entries),
    createdAtStep = stream.long(),
)

internal fun StateWriter.writeDestroyedBuildingRecord(value: DestroyedBuildingRecord) {
    stream.string(value.recordId)
    stream.string(value.ownerPlayerId)
    writePosition(value.position)
    stream.string(value.typeId)
    stream.long(value.destroyedAtStep)
}

internal fun StateReader.readDestroyedBuildingRecord(): DestroyedBuildingRecord = DestroyedBuildingRecord(
    recordId = stream.string(),
    ownerPlayerId = stream.string(),
    position = readPosition(),
    typeId = stream.string(),
    destroyedAtStep = stream.long(),
)

internal fun StateWriter.writeQuantizedVisionSource(value: QuantizedVisionSource) {
    stream.string(value.owner)
    stream.int(value.topRow)
    stream.values(value.packedRowSpans)
}

internal fun StateReader.readQuantizedVisionSource(): QuantizedVisionSource = QuantizedVisionSource(
    owner = stream.string(),
    topRow = stream.int(),
    packedRowSpans = stream.readLongArray(),
)

internal fun StateWriter.writeExactVisionSourceKey(value: ExactVisionSourceKey) {
    stream.string(value.owner)
    stream.long(value.xBits)
    stream.long(value.yBits)
    stream.int(value.radius)
}

internal fun StateReader.readExactVisionSourceKey(): ExactVisionSourceKey = ExactVisionSourceKey(
    owner = stream.string(),
    xBits = stream.long(),
    yBits = stream.long(),
    radius = stream.int(),
)

internal fun StateWriter.writeFogBuildingGhost(value: FogBuildingGhost) {
    stream.string(value.buildingUnitId)
    stream.string(value.typeId)
    stream.string(value.ownerPlayerId)
    writePosition(value.position)
    stream.double(value.heading)
    stream.list(value.footprintCells) { item -> stream.int(item.first); stream.int(item.second) }
}

internal fun StateReader.readFogBuildingGhost(): FogBuildingGhost = FogBuildingGhost(
    buildingUnitId = stream.string(),
    typeId = stream.string(),
    ownerPlayerId = stream.string(),
    position = readPosition(),
    heading = stream.double(),
    footprintCells = immutable(stream.list { Pair(stream.int(), stream.int()) }),
)
