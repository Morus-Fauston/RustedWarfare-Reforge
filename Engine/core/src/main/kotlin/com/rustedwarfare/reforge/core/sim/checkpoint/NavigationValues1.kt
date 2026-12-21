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

internal fun StateWriter.writeChunkedField(value: ChunkedField) {
    writeFieldKey(value.key)
    stream.int(value.width)
    stream.int(value.height)
    stream.boolean(value.anyCongestionActive)
    stream.boolean(value.hasReusedMask)
    stream.boolean(value.shadowActive)
    stream.flowGrid(value.width, value.height, value.cost, value.dirX, value.dirY)
    if (value.shadowActive) stream.flowGrid(value.width, value.height, value.shadowCost, value.shadowDirX, value.shadowDirY)
    stream.int(value.tileWidth)
    stream.int(value.tileHeight)
    stream.int(value.chunksX)
    stream.int(value.chunksY)
    stream.int(value.requiredRings)
    stream.int(value.wideCorridorRings)
    planning(value.terrain)
    writePosition(value.goalWorld)
    writePosition(value.effectiveGoalWorld)
    stream.boolean(value.goalWasNearestFallback)
    stream.long(value.lastAccessStep)
    stream.boolean(value.completed)
    stream.long(value.totalExpansions)
    stream.int(value.dirtyRebuildCount)
    stream.int(value.reusedTrunkChunks)
    stream.boolean(value.initialDiagnosticEmitted)
    stream.int(value.terrainRebuildCount)
    stream.int(value.reportedTerrainRebuilds)
    stream.boolean(value.liveValid)
    stream.values(value.chunkDirty)
    stream.values(value.chunkBuilt)
    writeTopologyBitMask(value.gateThroatMask)
    writeTopologyBitMask(value.wideYieldMask)
    if (value.anyCongestionActive) {
        stream.values(value.congestionPenalty)
        require(value.activeCongestionCount in 0..minOf(value.cellCount, value.activeCongestionCells.size))
        stream.int(value.activeCongestionCount)
        for (i in 0 until value.activeCongestionCount) stream.int(value.activeCongestionCells[i])
    }
    writeWavefrontHeap(value.liveHeap)
    if (value.hasReusedMask) stream.values(value.reusedMask)
    stream.float(value.shadowMinCut)
    if (value.shadowActive) {
        optional(value.shadowHeap) { item -> writeWavefrontHeap(item) }
    }
    stream.int(value.activeSubscribers)
    stream.boolean(value.anyModulatorTollActive)
    stream.boolean(value.forceFullGradRecompute)
    stream.int(value.pendingSubs)
}

internal fun StateReader.readChunkedField(): ChunkedField {
    val key = readFieldKey()
    val width = stream.int()
    val height = stream.int()
    require(width > 0 && height > 0 && width.toLong() * height <= 4_194_304)
    val cells = width * height
    val congestion = stream.boolean()
    val reused = stream.boolean()
    val shadow = stream.boolean()
    val live = stream.flowGrid(width, height)
    val pending = if (shadow) stream.flowGrid(width, height) else null
    var indices = ChunkedFlowFieldAdapter.EMPTY_INT_ARRAY
    fun penalties(): ShortArray {
        if (!congestion) return ShortArray(cells)
        val penalties = stream.readShortArray().also { require(it.size == cells) }
        val count = stream.int().also { require(it in 0..cells) }
        indices = IntArray(count) { stream.int().also { require(it in 0 until cells) } }
        return penalties
    }
    val tileWidth = stream.int()
    val tileHeight = stream.int()
    val chunksX = stream.int().also { require(it in 1..width) }
    val chunksY = stream.int().also { require(it in 1..height) }
    return ChunkedField(
        key = key,
        width = width,
        height = height,
        tileWidth = tileWidth,
        tileHeight = tileHeight,
        chunksX = chunksX,
        chunksY = chunksY,
        requiredRings = stream.int(),
        wideCorridorRings = stream.int(),
        terrain = planning(),
        goalWorld = readPosition(),
        effectiveGoalWorld = readPosition(),
        goalWasNearestFallback = stream.boolean(),
        lastAccessStep = stream.long(),
        completed = stream.boolean(),
        totalExpansions = stream.long(),
        dirtyRebuildCount = stream.int(),
        reusedTrunkChunks = stream.int(),
        initialDiagnosticEmitted = stream.boolean(),
        terrainRebuildCount = stream.int(),
        reportedTerrainRebuilds = stream.int(),
        cost = live.cost,
        dirX = live.x,
        dirY = live.y,
        liveValid = stream.boolean(),
        chunkDirty = stream.chunkFlags(chunksX * chunksY),
        chunkBuilt = stream.chunkFlags(chunksX * chunksY),
        gateThroatMask = readTopologyBitMask(),
        wideYieldMask = readTopologyBitMask(),
        congestionPenalty = penalties(),
        anyCongestionActive = congestion,
        liveHeap = readWavefrontHeap(cells),
        reusedMask = if (reused) stream.readBooleanArray().also { require(it.size == cells) }
            else ChunkedFlowFieldAdapter.EMPTY_BOOLEAN_ARRAY,
        hasReusedMask = reused,
        shadowActive = shadow,
        shadowMinCut = stream.float(),
        shadowCost = pending?.cost ?: ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY,
        shadowDirX = pending?.x ?: ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY,
        shadowDirY = pending?.y ?: ChunkedFlowFieldAdapter.EMPTY_FLOAT_ARRAY,
        shadowHeap = if (shadow) optional { readWavefrontHeap(cells) } else null,
        activeSubscribers = stream.int(),
        anyModulatorTollActive = stream.boolean(),
        forceFullGradRecompute = stream.boolean(),
    ).also { value ->
        value.activeCongestionCells = indices
        value.activeCongestionCount = indices.size
        value.pendingSubs = stream.int()
    }
}

internal fun StateWriter.writeAuthorizedTerrainSpace(value: AuthorizedTerrainSpace) {
    stream.map(value.noFogPlanning.toSortedMap()) { key, item -> stream.int(key.ordinal); writeCachedPlanningTerrain(item) }
    stream.map(value.playerPlanning.toSortedMap(compareBy({ it.owner }, { it.movementType }))) { key, item -> writePlayerPlanningKey(key); writeCachedPlanningTerrain(item) }
}

internal fun StateReader.readAuthorizedTerrainSpace(): AuthorizedTerrainSpace = AuthorizedTerrainSpace(
    noFogPlanning = stream.map { stream.ordinal(MovementType.entries) to readCachedPlanningTerrain() },
    playerPlanning = stream.map { readPlayerPlanningKey() to readCachedPlanningTerrain() },
)

internal fun StateWriter.writeSharedLandingSites(value: SharedLandingSites) {
    group(value.group)
    stream.double(value.spacing)
    optional(value.mixedBays) { item -> writeMixedLandingBays(item) }
    optional(value.slenderBerthPlan) { item -> writeSlenderParallelBerthPlan(item) }
    stream.list(value.cachedTopologies) { item -> writePocketTopology(item) }
    stream.int(value.searchCredit)
}

internal fun StateReader.readSharedLandingSites(): SharedLandingSites = SharedLandingSites(
    group = group(),
    spacing = stream.double(),
    mixedBays = optional { readMixedLandingBays() },
    slenderBerthPlan = optional { readSlenderParallelBerthPlan() },
    cachedTopologies = stream.list { readPocketTopology() },
).also { value ->
    value.searchCredit = stream.int()
}

internal fun StateWriter.writeProgress(value: DriverPassageSurvey.Progress) {
    writeScan(value.scan)
    stream.int(value.paid)
}

internal fun StateReader.readProgress(): DriverPassageSurvey.Progress = DriverPassageSurvey.Progress(
    scan = readScan(),
    paid = stream.int(),
)

internal fun StateWriter.writeOrder(value: MovePlanning.Order) {
    writeMoveAction(value.action)
    optional(value.repair) { item -> stream.int(item.ordinal) }
    stream.boolean(value.fastLaneEligible)
}

internal fun StateReader.readOrder(): MovePlanning.Order = MovePlanning.Order(
    action = readMoveAction(),
    repair = optional { stream.ordinal(ManeuverRepair.entries) },
    fastLaneEligible = stream.boolean(),
)

internal fun StateWriter.writeTacticalJob(value: MovePlanning.TacticalJob) {
    writeTacticalRouteRequest(value.request)
    writeExactPathSearch(value.search)
    writePathClearanceCache(value.cache)
    stream.long(value.searchNanos)
}

internal fun StateReader.readTacticalJob(): MovePlanning.TacticalJob = MovePlanning.TacticalJob(
    request = readTacticalRouteRequest(),
    search = readExactPathSearch(),
    cache = readPathClearanceCache(),
    searchNanos = stream.long(),
)

internal fun StateWriter.writeMovePlanningWork(value: MovePlanningWork) {
    writeMovePlanningInput(value.input)
    optional(value.searchedResult) { item -> stream.map(item) { key1, item1 -> stream.string(key1); writePlannedMove(item1) } }
    optional(value.search) { item -> writeExactPathSearch(item) }
    stream.boolean(value.searchingNearest)
    stream.list(value.localObstacles) { item -> writeMovePlanningOccupant(item) }
    stream.map(value.checkedPeers) { key, item -> stream.string(key); writeMovePlanningPose(item.first); stream.boolean(item.second) }
    stream.long(value.searchNanos)
    optional(value.checkingRoute) { item -> writePlannedMove(item) }
    stream.int(value.occupantIndex)
    optional(value.cache) { item -> writePathClearanceCache(item) }
}

internal fun StateReader.readMovePlanningWork(): MovePlanningWork = MovePlanningWork(
    input = readMovePlanningInput(),
    frontierPool = plan.sharedFrontierPool,
    rectangleChecks = plan.sharedRectangleChecks,
).also { value ->
    value.searchedResult = optional { stream.map { stream.string() to readPlannedMove() } }
    value.search = optional { readExactPathSearch() }
    value.searchingNearest = stream.boolean()
    value.localObstacles = stream.list { readMovePlanningOccupant() }
    value.checkedPeers = stream.map { stream.string() to Pair(readMovePlanningPose(), stream.boolean()) }
    value.searchNanos = stream.long()
    value.checkingRoute = optional { readPlannedMove() }
    value.occupantIndex = stream.int()
    value.cache = optional { readPathClearanceCache() }
}

internal fun StateWriter.writeRouteObstacles(value: RouteObstacles) {
    writeMovementCollisionShape(value.shape)
    stream.values(value.obsX)
    stream.values(value.obsY)
    stream.values(value.obsReach)
    stream.list(value.obsShapes.asList()) { item -> optional(item) { item1 -> writeMovementCollisionShape(item1) } }
    stream.values(value.obsHeadings)
}

internal fun StateReader.readRouteObstacles(): RouteObstacles = RouteObstacles(
    shape = readMovementCollisionShape(),
    obsX = stream.readDoubleArray(),
    obsY = stream.readDoubleArray(),
    obsReach = stream.readDoubleArray(),
    obsShapes = stream.list { optional { readMovementCollisionShape() } }.toTypedArray(),
    obsHeadings = stream.readDoubleArray(),
)

internal fun StateWriter.writeNode(value: ClearanceAStarPolicy.Node) {
    writePathGridKey(value.key)
    stream.int(value.g)
    stream.int(value.f)
}

internal fun StateReader.readNode(): ClearanceAStarPolicy.Node = ClearanceAStarPolicy.Node(
    key = readPathGridKey(),
    g = stream.int(),
    f = stream.int(),
)

internal fun StateWriter.writeFrontierEntry(value: ClearanceAStarPolicy.FrontierEntry) {
    stream.int(value.cost)
    optional(value.parent) { item -> writePathGridKey(item) }
}

internal fun StateReader.readFrontierEntry(): ClearanceAStarPolicy.FrontierEntry = ClearanceAStarPolicy.FrontierEntry(
    cost = stream.int(),
    parent = optional { readPathGridKey() },
)

internal fun StateWriter.writeFieldKey(value: ChunkedFlowFieldAdapter.FieldKey) {
    stream.string(value.ownerId)
    stream.int(value.movementType.ordinal)
    stream.int(value.clearanceBand)
    stream.int(value.goalCol)
    stream.int(value.goalRow)
    stream.boolean(value.smallYieldsWideCorridor)
    stream.int(value.sourceComponentId)
}

internal fun StateReader.readFieldKey(): ChunkedFlowFieldAdapter.FieldKey = ChunkedFlowFieldAdapter.FieldKey(
    ownerId = stream.string(),
    movementType = stream.ordinal(MovementType.entries),
    clearanceBand = stream.int(),
    goalCol = stream.int(),
    goalRow = stream.int(),
    smallYieldsWideCorridor = stream.boolean(),
    sourceComponentId = stream.int(),
)

internal fun StateWriter.writeTopologyBitMask(value: TopologyBitMask) {
    stream.int(value.size)
    stream.values(value.words)
}

internal fun StateReader.readTopologyBitMask(): TopologyBitMask = TopologyBitMask(
    size = stream.int(),
    words = stream.readLongArray(),
)

internal fun StateWriter.writeWavefrontHeap(value: WavefrontHeap) {
    val capacity = value.keys.size
    require(value.cells.size == capacity && capacity in 0..4_194_304 && value.size in 0..capacity)
    // Backing capacity is a pool detail. Bind allocation to the actual number of wire entries.
    stream.int(maxOf(16, value.size))
    stream.int(value.size)
    for (i in 0 until value.size) {
        stream.float(value.keys[i])
        stream.int(value.cells[i])
    }
}

internal fun StateReader.readWavefrontHeap(cellCount: Int): WavefrontHeap {
    val capacity = stream.int().also { require(it in 0..4_194_304) }
    val size = stream.int().also { require(it in 0..capacity) }
    require(capacity == maxOf(16, size))
    return WavefrontHeap(capacity).also { heap ->
        heap.size = size
        for (i in 0 until size) {
            heap.keys[i] = stream.float()
            heap.cells[i] = stream.int().also { require(it in 0 until cellCount) }
        }
    }
}

internal fun StateWriter.writeCachedPlanningTerrain(value: CachedPlanningTerrain) {
    require(value.world === world)
    writeMapIdentity(value.map)
    optional(value.knowledge) { item -> knowledge(item) }
    planning(value.terrain)
    optional(value.buildings) { item -> stream.list(item) { item1 -> stream.int(item1.first); stream.int(item1.second) } }
    stream.int(value.movementType.ordinal)
    optional(value.groundKnowledge) { item -> knowledge(item) }
    optional(value.ground) { item -> planning(item) }
}

internal fun StateReader.readCachedPlanningTerrain(): CachedPlanningTerrain = CachedPlanningTerrain(
    world = world,
    map = readMapIdentity(),
    knowledge = optional { knowledge() },
    terrain = planning(),
    buildings = optional { LinkedHashSet(stream.list { Pair(stream.int(), stream.int()) }) },
    movementType = stream.ordinal(MovementType.entries),
    groundKnowledge = optional { knowledge() },
    ground = optional { planning() },
)

internal fun StateWriter.writePlayerPlanningKey(value: PlayerPlanningKey) {
    stream.string(value.owner)
    stream.int(value.movementType.ordinal)
}

internal fun StateReader.readPlayerPlanningKey(): PlayerPlanningKey = PlayerPlanningKey(
    owner = stream.string(),
    movementType = stream.ordinal(MovementType.entries),
)

internal fun StateWriter.writeMixedLandingBays(value: MixedLandingBays) {
    writePosition(value.click)
    stream.boolean(value.horizontal)
    stream.double(value.reach)
    optional(value.ground) { item -> planning(item) }
    stream.int(value.next)
    stream.int(value.first)
    stream.list(value.openings) { item -> writePosition(item) }
    stream.boolean(value.complete)
    stream.list(value.bands) { item -> writeBand(item) }
    stream.int(value.bandIndex)
    stream.int(value.backward)
    stream.int(value.forward)
    stream.boolean(value.lowerDone)
    optional(value.lastServed) { item -> stream.string(item) }
    stream.map(value.trials) { key, item -> writeTrial(key); writeWitness(item) }
}

internal fun StateReader.readMixedLandingBays(): MixedLandingBays = MixedLandingBays(
    click = readPosition(),
    horizontal = stream.boolean(),
    reach = stream.double(),
).also { value ->
    value.ground = optional { planning() }
    value.next = stream.int()
    value.first = stream.int()
    value.openings = stream.list { readPosition() }
    value.complete = stream.boolean()
    value.bands = stream.list { readBand() }
    value.bandIndex = stream.int()
    value.backward = stream.int()
    value.forward = stream.int()
    value.lowerDone = stream.boolean()
    value.lastServed = optional { stream.string() }
    value.trials.clear()
    value.trials.putAll(stream.map { readTrial() to readWitness() })
}

internal fun StateWriter.writeSlenderParallelBerthPlan(value: SlenderParallelBerthPlan) {
    stream.map(value.entries.toSortedMap()) { key, item -> stream.string(key); writeBerthSlot(item) }
    stream.map(value.domainMembers.toSortedMap()) { key, item -> stream.int(key.ordinal); stream.list(item) { item1 -> stream.string(item1) } }
    stream.list(value.lockedDomains.sorted()) { item -> stream.int(item.ordinal) }
}

internal fun StateReader.readSlenderParallelBerthPlan(): SlenderParallelBerthPlan = SlenderParallelBerthPlan(
    entries = stream.map { stream.string() to readBerthSlot() },
    domainMembers = stream.map { stream.ordinal(MovementType.entries) to stream.list { stream.string() } },
    lockedDomains = LinkedHashSet(stream.list { stream.ordinal(MovementType.entries) }),
)

internal fun StateWriter.writePocketTopology(value: PocketTopology) {
    planning(value.terrain)
    stream.int(value.minCol)
    stream.int(value.minRow)
    stream.int(value.localW)
    stream.int(value.localH)
    stream.boolean(value.hasPocket)
    stream.int(value.mouthShellDist)
    stream.int(value.interiorCellCount)
    writePosition(value.mouthCenter)
    stream.values(value.topoDist)
    stream.values(value.interiorMask)
    stream.values(value.depthArr)
    stream.values(value.mouthBandMask)
}

internal fun StateReader.readPocketTopology(): PocketTopology = PocketTopology(
    terrain = planning(),
    minCol = stream.int(),
    minRow = stream.int(),
    localW = stream.int(),
    localH = stream.int(),
    hasPocket = stream.boolean(),
    mouthShellDist = stream.int(),
    interiorCellCount = stream.int(),
    mouthCenter = readPosition(),
    topoDist = stream.readIntArray(),
    interiorMask = stream.readBooleanArray(),
    depthArr = stream.readIntArray(),
    mouthBandMask = stream.readBooleanArray(),
)

internal fun StateWriter.writeScan(value: DriverPassageSurvey.Scan) {
    writeQuery(value.query)
    stream.list(value.throat) { item -> writePassageCell(item) }
    stream.int(value.produced)
    stream.boolean(value.finished)
    optional(value.result) { item -> writeNarrowPassage(item) }
    stream.int(value.phase)
    stream.int(value.axisIndex)
    stream.int(value.along)
    stream.int(value.cross)
    stream.double(value.pitch)
    stream.int(value.lo)
    stream.int(value.hi)
    stream.double(value.clearance)
    stream.int(value.mouthDir)
    stream.int(value.station)
    stream.int(value.scanB)
    stream.int(value.firstStation)
    stream.int(value.endStation)
    stream.int(value.buildA)
    stream.int(value.buildB)
    optional(value.cells) { item -> stream.list(item) { item1 -> writePassageCell(item1) } }
    optional(value.index) { item -> stream.list(item) { item1 -> writePassageCell(item1) } }
    stream.int(value.cellHash)
}

internal fun StateReader.readScan(): DriverPassageSurvey.Scan = DriverPassageSurvey.Scan(
    query = readQuery(),
).also { value ->
    value.throat = stream.list { readPassageCell() }
    value.produced = stream.int()
    value.finished = stream.boolean()
    value.result = optional { readNarrowPassage() }
    value.phase = stream.int()
    value.axisIndex = stream.int()
    value.along = stream.int()
    value.cross = stream.int()
    value.pitch = stream.double()
    value.lo = stream.int()
    value.hi = stream.int()
    value.clearance = stream.double()
    value.mouthDir = stream.int()
    value.station = stream.int()
    value.scanB = stream.int()
    value.firstStation = stream.int()
    value.endStation = stream.int()
    value.buildA = stream.int()
    value.buildB = stream.int()
    value.cells = optional { LinkedHashSet(stream.list { readPassageCell() }) }
    value.index = optional { ArrayList(stream.list { readPassageCell() }) }
    value.cellHash = stream.int()
}

internal fun StateWriter.writeTacticalRouteRequest(value: TacticalRouteRequest) {
    stream.string(value.unitId)
    stream.string(value.actionId)
    optional(value.atStep) { item -> stream.long(item) }
    writePosition(value.start)
    writePosition(value.target)
    stream.double(value.radius)
    stream.double(value.targetRange)
    planning(value.terrain)
    optional(value.hull) { item -> writeHullRoute(item) }
    optional(value.occupancy) { item -> writeRouteOccupancy(item) }
    stream.list(value.occupantIds) { item -> stream.string(item) }
    stream.int(value.reason.ordinal)
    stream.boolean(value.isRepair)
    stream.boolean(value.collectDiagnostics)
    stream.long(value.inputPreparationNanos)
    stream.list(value.preservedPrefix) { item -> writePosition(item) }
    stream.list(value.preservedSuffix) { item -> writePosition(item) }
    optional(value.fallbackFullTarget) { item -> writePosition(item) }
    stream.boolean(value.isCircleShape)
    stream.int(value.unreachablePolicy.ordinal)
}

internal fun StateReader.readTacticalRouteRequest(): TacticalRouteRequest = TacticalRouteRequest(
    unitId = stream.string(),
    actionId = stream.string(),
    atStep = optional { stream.long() },
    start = readPosition(),
    target = readPosition(),
    radius = stream.double(),
    targetRange = stream.double(),
    terrain = planning(),
    hull = optional { readHullRoute() },
    occupancy = optional { readRouteOccupancy() },
    occupantIds = stream.list { stream.string() },
    reason = stream.ordinal(PathSearchReason.entries),
    isRepair = stream.boolean(),
    collectDiagnostics = stream.boolean(),
    inputPreparationNanos = stream.long(),
    preservedPrefix = stream.list { readPosition() },
    preservedSuffix = stream.list { readPosition() },
    fallbackFullTarget = optional { readPosition() },
    isCircleShape = stream.boolean(),
    unreachablePolicy = stream.ordinal(TacticalUnreachablePolicy.entries),
)

internal fun StateWriter.writeExactPathSearch(value: ExactPathSearch) {
    when (value) {
        is ClearPathSearch -> { stream.int(0); writeClearPathSearch(value) }
        is RangePathSearch -> { stream.int(1); writeRangePathSearch(value) }
        else -> error("Unknown route search")
    }
}

internal fun StateReader.readExactPathSearch(): ExactPathSearch = when (stream.int()) {
    0 -> readClearPathSearch()
    1 -> readRangePathSearch()
    else -> error("Invalid ExactPathSearch tag")
}

internal fun StateWriter.writePathClearanceCache(value: PathClearanceCache) {
    stream.map(value.grids.toSortedMap(compareBy({ terrainOrder(it.first) }, { it.second }))) { key, item -> planning(key.first); stream.double(key.second); stream.values(item) }
    stream.boolean(value.reuseApproach)
    stream.map(value.departureNeighbors.toSortedMap(departureOrder())) { key, item -> writeDepartureSource(key); stream.list(item) { item1 -> writePathGridKey(item1) } }
    optional(value.approach) { item -> writeApproach(item) }
}

internal fun StateReader.readPathClearanceCache(): PathClearanceCache = PathClearanceCache(
    grids = stream.map { Pair(planning(), stream.double()) to stream.readBooleanArray() },
    reuseApproach = stream.boolean(),
    departureNeighbors = stream.map { readDepartureSource() to stream.list { readPathGridKey() } },
).also { value ->
    value.approach = optional { readApproach() }
}

internal fun StateWriter.writeMovePlanningInput(value: MovePlanningInput) {
    writeMapIdentity(value.map)
    stream.list(value.members) { item -> writeMovePlanningMember(item) }
    stream.list(value.occupants) { item -> writeMovePlanningOccupant(item) }
    stream.boolean(value.collectDiagnostics)
    optional(value.repair) { item -> stream.int(item.ordinal) }
    stream.list(value.segmentPeers) { item -> writeMovePlanningOccupant(item) }
}

internal fun StateReader.readMovePlanningInput(): MovePlanningInput = MovePlanningInput(
    map = readMapIdentity(),
    members = stream.list { readMovePlanningMember() },
    occupants = stream.list { readMovePlanningOccupant() },
    collectDiagnostics = stream.boolean(),
    repair = optional { stream.ordinal(ManeuverRepair.entries) },
    segmentPeers = stream.list { readMovePlanningOccupant() },
)

internal fun StateWriter.writePlannedMove(value: PlannedMove) {
    optional(value.route) { item -> writePlannedRoute(item) }
    optional(value.counters) { item -> writePathSearchCounters(item) }
    stream.long(value.searchNanos)
    stream.boolean(value.nearest)
}

internal fun StateReader.readPlannedMove(): PlannedMove = PlannedMove(
    route = optional { readPlannedRoute() },
    counters = optional { readPathSearchCounters() },
    searchNanos = stream.long(),
    nearest = stream.boolean(),
)

internal fun StateWriter.writeMovePlanningOccupant(value: MovePlanningOccupant) {
    writeMutableUnit(value.body)
    writeMovePlanningPose(value.pose)
    stream.boolean(value.idle)
    stream.boolean(value.obstructsRoute)
    stream.boolean(value.fixed)
}

internal fun StateReader.readMovePlanningOccupant(): MovePlanningOccupant = MovePlanningOccupant(
    body = readMutableUnit(),
    pose = readMovePlanningPose(),
    idle = stream.boolean(),
    obstructsRoute = stream.boolean(),
    fixed = stream.boolean(),
)

internal fun StateWriter.writeMovePlanningPose(value: MovePlanningPose) {
    writePosition(value.position)
    stream.double(value.heading)
    optional(value.layer) { item -> stream.int(item.ordinal) }
    writeMovementCollisionShape(value.shape)
}

internal fun StateReader.readMovePlanningPose(): MovePlanningPose = MovePlanningPose(
    position = readPosition(),
    heading = stream.double(),
    layer = optional { stream.ordinal(ContactLayer.entries) },
    shape = readMovementCollisionShape(),
)

internal fun StateWriter.writeMovementCollisionShape(value: MovementCollisionShape) {
    when (value) {
        is MovementCollisionShape.Circle -> { stream.int(0); writeBodyCircle(value) }
        is MovementCollisionShape.Capsule -> { stream.int(1); writeBodyCapsule(value) }
    }
}

internal fun StateReader.readMovementCollisionShape(): MovementCollisionShape = when (stream.int()) {
    0 -> readBodyCircle()
    1 -> readBodyCapsule()
    else -> error("Invalid MovementCollisionShape tag")
}

internal fun StateWriter.writePathGridKey(value: PathGridKey) {
    stream.int(value.col)
    stream.int(value.row)
    stream.double(value.heading)
    stream.boolean(value.initialPose)
    stream.int(value.cornerMode)
}

internal fun StateReader.readPathGridKey(): PathGridKey = PathGridKey(
    col = stream.int(),
    row = stream.int(),
    heading = stream.double(),
    initialPose = stream.boolean(),
    cornerMode = stream.int(),
)

internal fun StateWriter.writeBand(value: MixedLandingBays.Band) {
    stream.int(value.low)
    stream.int(value.high)
    stream.double(value.crossMid)
}

internal fun StateReader.readBand(): MixedLandingBays.Band = MixedLandingBays.Band(
    low = stream.int(),
    high = stream.int(),
    crossMid = stream.double(),
)

internal fun StateWriter.writeTrial(value: MixedLandingBays.Trial) {
    stream.string(value.id)
    writePosition(value.site)
}

internal fun StateReader.readTrial(): MixedLandingBays.Trial = MixedLandingBays.Trial(
    id = stream.string(),
    site = readPosition(),
)

internal fun StateWriter.writeWitness(value: MixedLandingBays.Witness) {
    planning(value.terrain)
    stream.list(value.traffic) { item -> writeObstacle(item) }
    writePose(value.origin)
    stream.int(value.stage.ordinal)
    optional(value.path) { item -> stream.list(item) { item1 -> writePosition(item1) } }
    stream.int(value.leg)
    writePose(value.from)
    optional(value.search) { item -> writeExactPathSearch(item) }
}

internal fun StateReader.readWitness(): MixedLandingBays.Witness = MixedLandingBays.Witness(
    terrain = planning(),
    traffic = stream.list { readObstacle() },
    origin = readPose(),
    stage = stream.ordinal(MixedLandingBays.Stage.entries),
    path = optional { stream.list { readPosition() } },
    leg = stream.int(),
    from = readPose(),
    search = optional { readExactPathSearch() },
)

internal fun StateWriter.writeBerthSlot(value: SlenderParallelBerthPlan.BerthSlot) {
    stream.double(value.lateralOffset)
    stream.double(value.rankOffset)
    stream.double(value.headingDeg)
    stream.double(value.fwdX)
    stream.double(value.fwdY)
    stream.double(value.rightX)
    stream.double(value.rightY)
    stream.double(value.lateralStep)
    stream.double(value.rankStep)
}

internal fun StateReader.readBerthSlot(): SlenderParallelBerthPlan.BerthSlot = SlenderParallelBerthPlan.BerthSlot(
    lateralOffset = stream.double(),
    rankOffset = stream.double(),
    headingDeg = stream.double(),
    fwdX = stream.double(),
    fwdY = stream.double(),
    rightX = stream.double(),
    rightY = stream.double(),
    lateralStep = stream.double(),
    rankStep = stream.double(),
)

internal fun StateWriter.writeQuery(value: DriverPassageSurvey.Query) {
    stream.int(value.x)
    stream.int(value.y)
    stream.double(value.width)
}

internal fun StateReader.readQuery(): DriverPassageSurvey.Query = DriverPassageSurvey.Query(
    x = stream.int(),
    y = stream.int(),
    width = stream.double(),
)

internal fun StateWriter.writeHullRoute(value: HullRoute) {
    when (value) {
        is HullRoute.Circle -> { stream.int(0); writeHullCircle(value) }
        is RectangularDeparture -> { stream.int(1); writeRectangularDeparture(value) }
    }
}

internal fun StateReader.readHullRoute(): HullRoute = when (stream.int()) {
    0 -> readHullCircle()
    1 -> readRectangularDeparture()
    else -> error("Invalid HullRoute tag")
}

internal fun StateWriter.writeClearPathSearch(value: ClearPathSearch) {
    require(value.policy === ClearanceAStarPolicy.DEFAULT)
    planning(value.map)
    writePosition(value.start)
    writePosition(value.target)
    stream.double(value.radius)
    optional(value.hull) { item -> writeHullRoute(item) }
    optional(value.occupancy) { item -> writeRouteOccupancy(item) }
    optional(value.counters) { item -> writePathSearchCounters(item) }
    stream.boolean(value.nearest)
    stream.boolean(value.preferWideCorridor)
    stream.boolean(value.usesCorridorFunnel)
    stream.boolean(value.usesPrimitiveFrontier)
    optional(value.targetDirectBlocked) { item -> stream.values(item) }
    stream.int(value.phase.ordinal)
    optional(value.startKey) { item -> writePathGridKey(item) }
    stream.int(value.startStateIndex)
    optional(value.goal) { item -> stream.int(item.first); stream.int(item.second) }
    optional(value.clearance) { item -> stream.values(item) }
    stream.int(value.cellsChecked)
    optional(value.frontier) { item -> writeClearanceAStarPolicyFrontier(item) }
    optional(value.primitiveFrontier) { item -> writePrimitiveGridFrontier(item) }
    optional(value.cursor) { item -> writePathGridKey(item) }
    stream.int(value.cursorState)
    stream.boolean(value.useDepartureLattice)
    optional(value.rawPoints) { item -> stream.list(item) { item1 -> writePosition(item1) } }
    optional(value.simplified) { item -> stream.list(item) { item1 -> writePosition(item1) } }
    writePosition(value.anchor)
    stream.int(value.simplifyStart)
    stream.int(value.simplifyProbe)
    optional(value.nearestKey) { item -> writePathGridKey(item) }
    stream.int(value.nearestState)
    writePosition(value.endpoint)
    stream.double(value.nearestDistance)
    stream.double(value.nearestCenterDistance)
    optional(value.boundaryKey) { item -> writePathGridKey(item) }
    stream.int(value.boundaryState)
    stream.int(value.boundaryIndex)
    stream.int(value.localExpanded)
    optional(value.path) { item -> stream.list(item) { item1 -> writePosition(item1) } }
    stream.boolean(value.hullGrid != null)
}

internal fun StateReader.readClearPathSearch(): ClearPathSearch = ClearPathSearch(
    policy = ClearanceAStarPolicy.DEFAULT,
    map = planning(),
    start = readPosition(),
    target = readPosition(),
    radius = stream.double(),
    hull = optional { readHullRoute() },
    occupancy = optional { readRouteOccupancy() },
    counters = optional { readPathSearchCounters() },
    nearest = stream.boolean(),
    preferWideCorridor = stream.boolean(),
).also { value ->
    value.usesCorridorFunnel = stream.boolean()
    value.usesPrimitiveFrontier = stream.boolean()
    value.targetDirectBlocked = optional { stream.readLongArray() }
    value.phase = stream.ordinal(ClearanceAStarPolicy.SearchPhase.entries)
    value.startKey = optional { readPathGridKey() }
    value.startStateIndex = stream.int()
    value.goal = optional { Pair(stream.int(), stream.int()) }
    value.clearance = optional { stream.readBooleanArray() }
    value.cellsChecked = stream.int()
    value.frontier = optional { readClearanceAStarPolicyFrontier() }
    value.primitiveFrontier = optional { readPrimitiveGridFrontier() }
    value.cursor = optional { readPathGridKey() }
    value.cursorState = stream.int()
    value.useDepartureLattice = stream.boolean()
    value.rawPoints = optional { stream.list { readPosition() }.toMutableList() }
    value.simplified = optional { stream.list { readPosition() }.toMutableList() }
    value.anchor = readPosition()
    value.simplifyStart = stream.int()
    value.simplifyProbe = stream.int()
    value.nearestKey = optional { readPathGridKey() }
    value.nearestState = stream.int()
    value.endpoint = readPosition()
    value.nearestDistance = stream.double()
    value.nearestCenterDistance = stream.double()
    value.boundaryKey = optional { readPathGridKey() }
    value.boundaryState = stream.int()
    value.boundaryIndex = stream.int()
    value.localExpanded = stream.int()
    value.path = optional { stream.list { readPosition() } }
    if (stream.boolean()) {
        value.hullGrid = HullTerrainGrid.authorized(value.map)
    }
}

internal fun StateWriter.writeRangePathSearch(value: RangePathSearch) {
    require(value.policy === ClearanceAStarPolicy.DEFAULT)
    planning(value.map)
    writePosition(value.start)
    writePosition(value.target)
    stream.double(value.radius)
    stream.double(value.range)
    optional(value.hull) { item -> writeHullRoute(item) }
    optional(value.occupancy) { item -> writeRouteOccupancy(item) }
    optional(value.counters) { item -> writePathSearchCounters(item) }
    stream.int(value.phase.ordinal)
    stream.int(value.startCellCol)
    stream.int(value.startCellRow)
    stream.int(value.startIdx)
    optional(value.primitiveFrontier) { item -> writePrimitiveGridFrontier(item) }
    stream.int(value.cursorIdx)
    optional(value.reachedGoalPos) { item -> writePosition(item) }
    optional(value.rawPoints) { item -> stream.list(item) { item1 -> writePosition(item1) } }
    optional(value.simplified) { item -> stream.list(item) { item1 -> writePosition(item1) } }
    writePosition(value.anchor)
    stream.int(value.simplifyStart)
    stream.int(value.simplifyProbe)
    optional(value.path) { item -> stream.list(item) { item1 -> writePosition(item1) } }
    stream.boolean(value.hullGrid != null)
}

internal fun StateReader.readRangePathSearch(): RangePathSearch = RangePathSearch(
    policy = ClearanceAStarPolicy.DEFAULT,
    map = planning(),
    start = readPosition(),
    target = readPosition(),
    radius = stream.double(),
    range = stream.double(),
    hull = optional { readHullRoute() },
    occupancy = optional { readRouteOccupancy() },
    counters = optional { readPathSearchCounters() },
).also { value ->
    value.phase = stream.ordinal(ClearanceAStarPolicy.SearchPhase.entries)
    value.startCellCol = stream.int()
    value.startCellRow = stream.int()
    value.startIdx = stream.int()
    value.primitiveFrontier = optional { readPrimitiveGridFrontier() }
    value.cursorIdx = stream.int()
    value.reachedGoalPos = optional { readPosition() }
    value.rawPoints = optional { stream.list { readPosition() }.toMutableList() }
    value.simplified = optional { stream.list { readPosition() }.toMutableList() }
    value.anchor = readPosition()
    value.simplifyStart = stream.int()
    value.simplifyProbe = stream.int()
    value.path = optional { stream.list { readPosition() } }
    if (stream.boolean()) {
        value.hullGrid = HullTerrainGrid.authorized(value.map)
        value.circle = CircularTerrain(value.terrainR, value.boundR)
        value.circleShape = MovementCollisionShape.Circle(value.terrainR)
    }
}

internal fun CheckpointReader.chunkFlags(expected: Int): BooleanArray {
    require(int() == expected) { "Invalid navigation chunk flags" }
    return BooleanArray(expected) { boolean() }
}
