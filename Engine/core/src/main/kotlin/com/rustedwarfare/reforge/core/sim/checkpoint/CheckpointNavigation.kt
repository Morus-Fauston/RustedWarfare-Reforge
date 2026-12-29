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

internal fun StateWriter.writeNavigation(state: StepState) {
    writeRoutes(state)
    stream.long(state.flowFields.lastCongestionStep)
    stream.list(state.flowFields.fields.values) { writeChunkedField(it) }
    val plan = state.movePlanning
    stream.list(plan.allOrdersSequence().toList()) { order ->
        writeOrder(order)
        optional(plan.workByOrder[order]) { work ->
            boolean(work.requestKey === order.requestKey)
            writeMovePlanningWork(work)
        }
    }
    stream.map(plan.tacticalJobs) { key, job -> string(key); writeTacticalJob(job) }
}

internal fun StateReader.readNavigation(state: StepState) {
    plan = state.movePlanning
    readRoutes(state)
    val lastStep = stream.long()
    val pool = state.flowFields.pagePool
    val fields = stream.list { readChunkedField(pool) }
    state.flowFields.clear()
    state.flowFields = ChunkedFlowFieldAdapter(fields.associateByTo(linkedMapOf()) { it.key }, lastStep, pool)
    stream.list {
        val order = readOrder()
        plan.add(order)
        optional {
            val bound = boolean()
            val work = readMovePlanningWork()
            if (bound) work.requestKey = order.requestKey
            plan.workByOrder[order] = work
        }
    }
    plan.tacticalJobs.putAll(stream.map { string() to readTacticalJob() })
}

internal fun StateWriter.writeRouteOccupancy(value: RouteOccupancy) {
    require(value is RouteObstacles)
    writeRouteObstacles(value)
}

internal fun StateReader.readRouteOccupancy(): RouteOccupancy = readRouteObstacles()

// Persist only live generation entries. Pooled backing capacity and stale heap tails are irrelevant.
internal fun StateWriter.writePrimitiveGridFrontier(value: PrimitiveGridFrontier) {
    stream.int(value.width)
    stream.int(value.height)
    for (i in value.seenGen.indices) if (value.hasCost(i)) {
        stream.int(i)
        stream.int(value.gCost[i])
        stream.int(value.parentState[i])
    }
    stream.int(-1)
    stream.int(value.heapSize)
    for (i in 0 until value.heapSize) {
        stream.int(value.heapState[i])
        stream.int(value.heapG[i])
        stream.int(value.heapF[i])
    }
}

private fun StateReader.dimensions(): Pair<Int, Int> {
    val width = stream.int()
    val height = stream.int()
    require(width > 0 && height > 0 && width.toLong() * height <= terrain.widthTiles.toLong() * terrain.heightTiles * 16)
    return width to height
}

internal fun StateReader.readPrimitiveGridFrontier(): PrimitiveGridFrontier {
    val (width, height) = dimensions()
    val result = PrimitiveGridFrontier(width, height)
    var previous = -1
    while (true) {
        val i = stream.int()
        if (i == -1) break
        require(i in (previous + 1) until result.stateCount)
        result.seenGen[i] = result.generation
        result.gCost[i] = stream.int()
        result.parentState[i] = stream.int()
        previous = i
    }
    val size = stream.int().also { require(it in 0..result.stateCount * 8) }
    result.heapSize = size
    result.heapState = IntArray(maxOf(16, size))
    result.heapG = IntArray(result.heapState.size)
    result.heapF = IntArray(result.heapState.size)
    for (i in 0 until size) {
        result.heapState[i] = stream.int()
        result.heapG[i] = stream.int()
        result.heapF[i] = stream.int()
    }
    return result
}

internal fun StateWriter.writeClearanceAStarPolicyFrontier(value: ClearanceAStarPolicy.Frontier) {
    stream.int(value.widthTiles)
    stream.int(value.heightTiles)
    stream.list(value.open) { writeNode(it) }
    stream.map(value.states.toSortedMap(compareBy({ it.col }, { it.row }, { it.heading }, { it.initialPose }, { it.cornerMode }))) {
        key, entry -> writePathGridKey(key); writeFrontierEntry(entry)
    }
    for (chunk in value.denseCosts.indices) {
        val costs = value.denseCosts[chunk] ?: continue
        val parents = checkNotNull(value.denseParents[chunk])
        for (index in costs.indices) {
            if (costs[index] == Int.MAX_VALUE) continue
            stream.int(chunk * costs.size + index)
            stream.int(costs[index])
            optional(parents[index]) { writePathGridKey(it) }
        }
    }
    stream.int(-1)
}

internal fun StateReader.readClearanceAStarPolicyFrontier(): ClearanceAStarPolicy.Frontier {
    val (width, height) = dimensions()
    val result = ClearanceAStarPolicy.Frontier(width, height)
    result.open.addAll(stream.list { readNode() })
    result.states.putAll(stream.map { readPathGridKey() to readFrontierEntry() })
    var previous = -1
    while (true) {
        val slot = stream.int()
        if (slot == -1) break
        require(slot in (previous + 1) until width * height * 8)
        result.setDense(slot, stream.int(), optional { readPathGridKey() })
        previous = slot
    }
    return result
}

// Only strong references can participate in subsequent decisions. Walking the weak table
// itself would depend on GC timing. Multiple alias cells can share one paid scan.
internal fun StateWriter.writeSurvey(survey: DriverPassageSurvey) {
    val cursors = stream.references<DriverPassageSurvey.Progress>()
    for (grid in grids) {
        val queries = survey.maps[grid].orEmpty().toSortedMap(compareBy({ it.x }, { it.y }, { it.width }))
        stream.map(queries) { key, cursor ->
            writeQuery(key)
            cursors.write(cursor) { writeProgress(it) }
        }
    }
}

internal fun StateReader.readSurvey(survey: DriverPassageSurvey) {
    val cursors = stream.references<DriverPassageSurvey.Progress>()
    for (grid in grids) {
        val queries = stream.map { readQuery() to cursors.read { readProgress() } }
        if (queries.isNotEmpty()) survey.maps[grid] = queries
    }
}

// Prefer already assigned references, then creation order among previously unseen cached maps.
// No process-local terrain number is written to the stream.
internal fun StateWriter.terrainOrder(terrain: PlanningTerrain): Long {
    val index = grids.indexOf(terrain)
    return if (index >= 0) Long.MIN_VALUE + index else terrain.terrainId
}

internal fun StateWriter.departureOrder(): Comparator<PathClearanceCache.DepartureSource> = compareBy(
    { terrainOrder(it.map) }, { it.shape.length }, { it.shape.width }, { it.radius }, { it.reverse },
    { it.canReverseAtFrom }, { it.origin.x }, { it.origin.y }, { it.from.x }, { it.from.y }, { it.heading }, { it.leverAtFrom },
)
