package com.rustedwarfare.reforge.testing

import java.math.BigDecimal
import kotlinx.serialization.json.*

/**
 * Single-pass stream trace header/envelope validation, observation body validation,
 * and player-scoped knowledge/projection verification extracted from [TraceComparator].
 */
internal object TraceStreamValidation {
    private val RESERVED_RAW_RECORD_KEYS = setOf("source", "layer", "coordinateModel", "timeModel", "angleUnit")

    @Volatile
    private var lastGridKeyEntry: Pair<Pair<Long, Long>, Set<String>>? = null

    fun normalizeTraceException(failure: RuntimeException): RuntimeException = when (failure) {
        is TraceFailure -> failure
        is InputError -> {
            if (failure.message?.contains("schema version") == true ||
                failure.message?.contains("identity mismatch") == true ||
                failure.message == "Recorded input error"
            ) failure
            else Incomplete("missing-or-invalid-field", failure.message ?: "Invalid trace field")
        }
        is IllegalArgumentException -> Incomplete("missing-or-invalid-field", failure.message ?: "Invalid trace field")
        else -> failure
    }

    fun validateTraceStream(scenario: JsonObject, contract: JsonObject, source: TraceSource): Int {
        val validator = StreamTraceValidator(scenario, contract)
        source.openIterator().use { iter ->
            while (iter.hasNext()) {
                validator.accept(iter.next())
            }
        }
        return validator.finish()
    }

    private fun cachedGridKeys(width: Long, height: Long): Set<String> {
        val cached = lastGridKeyEntry
        val dims = width to height
        if (cached != null && cached.first == dims) return cached.second
        val built = HashSet<String>((width * height).toInt())
        for (r in 0 until height) {
            for (c in 0 until width) {
                built.add("c${c}r${r}")
            }
        }
        lastGridKeyEntry = dims to built
        return built
    }

    internal fun validatePlayerSamples(scenario: JsonObject, observation: JsonObject, knownIds: Set<String>,
        profile: TraceSampleValidators.UnitProfile = TraceSampleValidators.UnitProfile(scenario)) {
        val declaration = scenario["automaticVision"] as? JsonObject ?: return
        val expected = declaration.arrayAt("observers").map { it.jsonPrimitive.content }.toSet()
        val players = observation["players"] as? JsonObject
            ?: throw Incomplete("missing-player-sample", "Missing declared player observation")
        if (players.keys != expected) throw Incomplete("missing-player-sample", "Missing or extra player observation")
        val grid = declaration.objectAt("grid")
        val expectedWidth = grid.integer("width"); val expectedHeight = grid.integer("height")
        for ((id, element) in players) {
            val player = element.jsonObject
            if (player.text("playerId") != id || listOf("worldId", "stepIndex", "simulationTime").any { player[it] != observation[it] })
                throw Incomplete("player-boundary", "Player observation is from another world or boundary")
            val visible = player.arrayAt("visibleUnitIds").map { it.jsonPrimitive.content }
            if (visible.distinct().size != visible.size || visible.any { it !in knownIds })
                throw Incomplete("player-units", "Unknown or duplicate visible unit")
            player.arrayAt("events"); player.arrayAt("actionResults")
            if (scenario.containsKey("combatContract") || scenario.containsKey("economyContract")) {
                player.required("balance").let { if (scenario.containsKey("economyContract") || it != JsonNull) player.integer("balance") }
                player.required("credits").let { if (it != JsonNull) player.number("credits") }
                val factoryQueues = player.objectAt("factoryQueues")
                val upgradeQueues = player.objectAt("upgradeQueues")
                val units = player.arrayAt("units").map { it.jsonObject }
                if (units.map { it.id("unitId") }.toSet() != visible.toSet() || units.size != visible.size)
                    throw Incomplete("player-units", "Incomplete visible unit samples")
                if (TraceSampleValidators.typesLoadedBy(scenario, setOf("hovercraft", "dropship", "nautilus")).isNotEmpty()) {
                    val authoritative = observation.arrayAt("units").map { it.jsonObject }.associateBy { it.id("unitId") }
                    for (unit in units) {
                        val host = authoritative[unit.id("unitId")]
                            ?: throw Incomplete("transport-player", "Unknown projected passenger or carrier")
                        if (host["carriedBy"] != JsonNull || unit["carriedBy"] != JsonNull)
                            throw Incomplete("transport-player", "Carried passenger in player units")
                        if (unit.id("ownerPlayerId") == id) {
                            if (unit["transport"] != host["transport"] || unit["transportExit"] != host["transportExit"])
                                throw Incomplete("transport-player", "Missing or altered owner transport state")
                        } else if (listOf("transport", "transportExit").any { unit[it] != null && unit[it] != JsonNull })
                            throw Incomplete("transport-player", "Enemy transport controls must be redacted")
                    }
                }
                units.forEach { TraceSampleValidators.validateUnitSample(it, scenario, id, observation.number("simulationTime") == 0.0, profile) }
                if (TraceSampleValidators.typesLoadedBy(scenario, setOf("aa-beam-gunship", "mech-bunker")).isNotEmpty()) {
                    val hosts = observation.arrayAt("units").map { it.jsonObject }.associateBy { it.id("unitId") }
                    for (unit in units) {
                        val host = hosts.getValue(unit.id("unitId"))
                        if (host.id("typeId") !in UnitActionDeclaration.types(scenario)) continue
                        if (unit["typeId"] != host["typeId"] ||
                            unit.id("ownerPlayerId") == id && unit["unitActions"] != host["unitActions"])
                            throw Incomplete("unit-action-player", "Projected form or owner action state differs from authority")
                    }
                }
                TraceSampleValidators.validateAmphibiousProjectiles(player, scenario, units, player = true)
                TraceSampleValidators.validateAaBeamProjectiles(player, scenario, units, player = true)
                if (TraceSampleValidators.typesLoadedBy(scenario, setOf("submarine")).isNotEmpty()) {
                    for (field in listOf("projectiles", "projectileEvents")) for (element in player.arrayAt(field)) {
                        val shot = element.jsonObject
                        val style = shot["appearance"] as? JsonPrimitive
                        if (style?.isString != true || style.content !in TraceSampleValidators.submarineCoexistingAppearances(scenario))
                            throw Incomplete("submarine-projectile", "Missing or unknown authorized launch appearance")
                        // Public projectile rows deliberately omit hidden source identity; never infer it from depth.
                        val source = (shot["sourceUnitId"] as? JsonPrimitive)?.content
                        if (source != null) {
                            val unit = units.singleOrNull { it["unitId"] == s(source) }
                            if (unit != null &&
                                (unit.id("typeId") in TraceSampleValidators.typesLoadedBy(scenario, setOf("submarine"))) !=
                                TraceSampleValidators.isSubmarineLaunchAppearance(style.content)
                            )
                                throw Incomplete("submarine-projectile", "Authorized source and launch appearance differ")
                        }
                    }
                }
                val local = scenario.arrayAt("players").map { it.jsonObject }.single { it.id("playerId") == id }.text("control") == "local"
                val factoryTypes = TraceSampleValidators.typesLoadedBy(scenario, setOf("factory", "command-center", "author-producer", "author-upgrading-producer", "nautilus"))
                val factories = units.filter { local && it.id("ownerPlayerId") == id && it["alive"] == b(true) && it.id("typeId") in factoryTypes }
                    .map { it.id("unitId") }.toSet()
                if (factoryQueues.keys != factories) throw Incomplete("player-queues", "Missing or extra authorized factory queue")
                factoryQueues.values.forEach { queue -> queue.jsonArray.forEach { element ->
                    val item = element.jsonObject
                    item.id("typeId"); item.number("progress")
                } }
                val upgradeTypes = TraceSampleValidators.upgradeTypes(scenario)
                val upgrades = units.filter { local && it.id("ownerPlayerId") == id && it["alive"] == b(true) && it.id("typeId") in upgradeTypes }
                    .map { it.id("unitId") }.toSet()
                if (upgradeQueues.keys != upgrades) throw Incomplete("player-queues", "Missing or extra authorized upgrade queue")
                TraceSampleValidators.validateUpgradeItems(upgradeQueues, false)
            }
            val knowledge = player.objectAt("knowledge")
            val width = knowledge.integer("width"); val height = knowledge.integer("height")
            val cells = knowledge.objectAt("cells")
            if (width != expectedWidth || height != expectedHeight || width * height != cells.size.toLong() ||
                cells.keys != cachedGridKeys(width, height))
                throw Incomplete("player-knowledge", "Incomplete player knowledge grid")
            cells.values.forEach { cell ->
                val value = cell.jsonObject
                if (value.required("visible").jsonPrimitive.booleanOrNull == null ||
                    value.required("lastKnownBlocked").let { it != JsonNull && it.jsonPrimitive.booleanOrNull == null })
                    throw Incomplete("player-knowledge", "Invalid player knowledge cell")
                value.required("lastKnownGroundGid")
            }
        }
    }

    internal class StreamTraceValidator(
        private val scenario: JsonObject,
        contract: JsonObject,
        private val live: Boolean = false,
    ) {
        private val steps = scenario.objectAt("termination").arrayAt("steps").map { it.jsonObject }
        private var rowCount = 0
        private var firstRow: JsonObject? = null
        private var pendingMiddleRow: JsonObject? = null

        private var headerError: RuntimeException? = null
        private var nautilusError: RuntimeException? = null
        private var nuclearError: RuntimeException? = null
        private var bodyError: RuntimeException? = null

        private val nautilusSession: NautilusTraceValidator.Session? = try {
            NautilusTraceValidator.Session(scenario, contract) { throw Incomplete("nautilus-transition", it) }
        } catch (failure: RuntimeException) {
            nautilusError = normalizeTraceException(failure)
            null
        }

        private val nuclearSession: NuclearTraceValidator.Session? = try {
            NuclearTraceValidator.Session(scenario, contract) { throw Incomplete("nuclear-history", it) }
        } catch (failure: RuntimeException) {
            nuclearError = normalizeTraceException(failure)
            null
        }

        private val bodySession: BodyValidatorSession? = try {
            BodyValidatorSession(
                scenario = scenario,
                contract = contract,
                steps = steps,
                live = live,
                nautilusTransitions = nautilusSession?.identities.orEmpty(),
                nuclearTransitions = nuclearSession?.ids.orEmpty(),
            )
        } catch (failure: RuntimeException) {
            bodyError = normalizeTraceException(failure)
            null
        }

        fun checkStream() {
            (headerError ?: nautilusError ?: nuclearError ?: bodyError)?.let { throw it }
        }

        fun hasFailure(): Boolean =
            headerError != null || nautilusError != null || nuclearError != null || bodyError != null

        fun accept(row: JsonObject) {
            if (headerError == null) {
                try {
                    if (row.integer("schemaVersion") != 1L) throw InputError("Unknown trace schema version")
                    TraceSampleValidators.finite(row)
                    if (row.keys.any { it in RESERVED_RAW_RECORD_KEYS }) {
                        throw Incomplete("reserved-field", "Raw record contains normalized-layer metadata")
                    }
                } catch (failure: RuntimeException) {
                    headerError = normalizeTraceException(failure)
                }
            }
            if (nautilusError == null) {
                try {
                    nautilusSession?.accept(row)
                } catch (failure: RuntimeException) {
                    nautilusError = normalizeTraceException(failure)
                }
            }
            if (nuclearError == null) {
                try {
                    nuclearSession?.accept(row)
                } catch (failure: RuntimeException) {
                    nuclearError = normalizeTraceException(failure)
                }
            }
            if (rowCount == 0) {
                firstRow = row
            } else {
                if (bodyError == null) {
                    try {
                        if (pendingMiddleRow?.get("kind") == s("run-end"))
                            throw Incomplete("extra-row", "Record after completion")
                        if (row["kind"] != s("run-end")) bodySession?.acceptMiddleRow(row)
                    } catch (failure: RuntimeException) {
                        bodyError = normalizeTraceException(failure)
                    }
                }
                pendingMiddleRow = row
            }
            rowCount++
        }

        fun finish(): Int {
            if (rowCount == 0) throw Incomplete("missing-start", "Empty trace")
            headerError?.let { throw it }
            try {
                val startRow = firstRow!!
                val end = if (rowCount == 1) startRow else pendingMiddleRow!!
                if (startRow.text("kind") != "run-start") throw Incomplete("missing-start", "Missing run-start")
                startRow.id("runId"); startRow.text("startedAt")
                if (end.text("kind") != "run-end") throw Incomplete("missing-completion", "Missing run-end or truncated trace")
                val status = end.text("status")
                val exit = end.integer("exitCode")
                if (status == "execution-failed" || exit == 4L) throw ExecutionFailure("Recorded execution failed")
                if (exit == 64L) throw InputError("Recorded input error")
                if (status !in setOf("completed", "assertion-failed", "evidence-insufficient", "cancelled") ||
                    (status == "completed" && exit != 0L) || (status == "assertion-failed" && exit != 2L) ||
                    (status in setOf("evidence-insufficient", "cancelled") && exit != 3L)
                ) {
                    throw Incomplete("invalid-completion", "Inconsistent completion status and exit code")
                }
                if (end.required("complete") != b(true) || status == "cancelled") throw Incomplete("incomplete", "Collection is incomplete")
                if (status == "evidence-insufficient") throw Incomplete("producer-evidence-insufficient", "Producer did not establish sufficient evidence")
                if (steps.isEmpty() || end.integer("requiredSteps") != steps.size.toLong() || end.integer("observedSteps") != steps.size.toLong()) {
                    throw Incomplete("missing-step", "Completion counters do not match the independent schedule")
                }
            } catch (failure: RuntimeException) {
                throw normalizeTraceException(failure)
            }
            nautilusError?.let { throw it }
            nuclearError?.let { throw it }
            bodyError?.let { throw it }
            try {
                bodySession!!.finishBody()
            } catch (failure: RuntimeException) {
                throw normalizeTraceException(failure)
            }
            val total = rowCount
            firstRow = null
            pendingMiddleRow = null
            return total
        }
    }

    private class BodyValidatorSession(
        private val scenario: JsonObject,
        contract: JsonObject,
        private val steps: List<JsonObject>,
        private val live: Boolean,
        private val nautilusTransitions: Set<String>,
        private val nuclearTransitions: Set<String>,
    ) {
        private var eventIndex = 0
        private val samples = mutableSetOf<String>()
        private val eventIds = mutableSetOf<String>()
        private val actionIds = mutableSetOf<String>()
        private val declaredActions = scenario.arrayAt("actions").map { it.jsonObject }
        private val declaredActionIds = declaredActions.map { it.id("actionId") }.toSet()
        private val spawnedUnits = scenario.arrayAt("units").map { it.jsonObject }
        private val unitIds = spawnedUnits.map { it.id("unitId") }.toSet()
        private val products = ProductionDeclaration.products(scenario, contract)
        private val buildings = ConstructionDeclaration.buildings(scenario, contract)
        private val conversions = UpgradeDeclaration.conversions(scenario, contract)
        private val conversionsByUnitId = conversions.groupBy { it.id("unitId") }
        private val allConversions = conversions + UnitActionDeclaration.conversions(scenario, contract)
        private val unitConversions = UnitActionDeclaration.conversions(scenario, contract)
        private val unitActionTypes = UnitActionDeclaration.types(scenario)
        private val blinkCompletions = TraceSampleValidators.blinkCompletions(scenario, contract)
        private val fixedActions = declaredActions.associateBy { it.id("actionId") }
        private val boostedTypes = UnitActionDeclaration.afterburnPairs(scenario).values
        private var actionClock = 0
        private val cooldownEnds = mutableMapOf<String, Int>()
        private val automatic = (spawnedUnits + products + buildings)
            .filter { (it["typeId"] ?: it["type"])?.jsonPrimitive?.content in unitActionTypes }
            .associate { declared ->
                val id = declared.id("unitId")
                val type = (declared["typeId"] ?: declared.required("type")).jsonPrimitive.content
                val changes = unitConversions.filter { it.id("unitId") == id }.associateBy { it.integer("completionStepIndex") }
                id to AutomaticClock(type, declared["birthStepIndex"]?.jsonPrimitive?.long ?: -1L, changes)
            }

        private class AutomaticClock(var type: String, val birth: Long, val changes: Map<Long, JsonObject>) {
            var remaining = 0f
        }

        private fun advanceClocks(step: Long) {
            val delta = steps[step.toInt()].number("delta").toFloat()
            actionClock = (actionClock.toFloat() + delta * 16.666666f).toInt()
            for ((id, clock) in automatic) {
                val change = clock.changes[step]
                if (change != null && change["actionId"] != JsonNull &&
                    fixedActions[change.id("actionId")]?.get("actionName") == s("afterBurn")) {
                    cooldownEnds[id] = actionClock + 25000
                }
                if (step <= clock.birth) continue
                if (change != null) clock.type = change.id("targetTypeId")
                if (clock.type in boostedTypes) clock.remaining = maxOf(0f, clock.remaining - delta)
                if (change?.get("actionId") == JsonNull) clock.remaining = 60f
            }
        }

        private val removals = ReclaimDeclaration.removals(scenario, contract)
        private val profile = TraceSampleValidators.UnitProfile(scenario)
        private val incomeTypes = TraceSampleValidators.typesLoadedBy(scenario, setOf("command-center", "economy", "economy-upgrades", "mech-engineer"))
        private val upgradeTypes = TraceSampleValidators.upgradeTypes(scenario)
        private val authorTypes = TraceSampleValidators.typesLoadedBy(scenario, setOf("author-upgrading-producer"))
        private val factoryTypes = TraceSampleValidators.typesLoadedBy(scenario, setOf("factory", "command-center", "author-producer", "author-upgrading-producer", "nautilus"))
        private val hasConstructionFlag = TraceSampleValidators.hasConstruction(scenario)
        private val scenarioId = scenario.id("scenarioId")

        private val acceptedActions = mutableSetOf<String>()
        private var sampleCount = 0
        private var time = BigDecimal.ZERO
        private var world: String? = null
        private val pendingActions = mutableListOf<JsonObject>()
        private val pendingEvents = ArrayDeque<JsonObject>()
        private var hasCurrentSample = false
        private var currentSampleId: JsonElement? = null
        private var currentStepIndex: JsonElement? = null
        private val wreckDiedAtStep = mutableMapOf<String, Long>()
        private val decayedWreckIds = mutableSetOf<String>()

        fun acceptMiddleRow(row: JsonObject) {
            if (row.text("kind") != "event" && pendingEvents.isNotEmpty()) {
                throw Incomplete("missing-event", "Missing exported event")
            }
            when (row.text("kind")) {
                "action-result" -> acceptAction(row)
                "observation" -> {
                    val observation = row.objectAt("observation")
                    val initial = sampleCount == 0
                    if (row.text("phase") != if (initial) "initial" else "after-advance") throw Incomplete("sample-order", "Wrong sample phase")
                    val id = observation.id("worldId")
                    val sample = observation.id("sampleId")
                    if (live) {
                        // The validated step sequence makes these prefixes unique without retaining a global set.
                        val mark = if (initial) "initial" else "step" + observation.integer("stepIndex")
                        if (!sample.startsWith("$id:$mark:")) throw Incomplete("sample-identity", "Unexpected sample $sample")
                        eventIndex = 0
                    } else if (!samples.add(sample)) throw Incomplete("duplicate-sample", "Duplicate sample ID")
                    if (world != null && world != id) throw Incomplete("world-identity", "World changed within a run")
                    world = id
                    if (observation.id("scenarioId") != scenarioId) throw InputError("Scenario identity mismatch in observation")
                    val step = if (initial) 0L else steps.getOrNull(sampleCount - 1)?.integer("stepIndex")
                        ?: throw Incomplete("extra-step", "Unexpected sample beyond schedule")
                    if (observation.integer("stepIndex") != step) throw Incomplete("missing-step", "Missing, duplicate or reordered step")
                    if (!initial) advanceClocks(step)
                    if (!initial) time += TraceSampleValidators.decimal(steps[sampleCount - 1].required("delta"))
                    if (TraceSampleValidators.decimal(observation.required("simulationTime")).compareTo(time) != 0) throw Incomplete("time-alignment", "Simulation time differs from explicit schedule")
                    val born = ProductionDeclaration.born(products, row)
                    val built = ProductionDeclaration.born(buildings, row)
                    val removed = ProductionDeclaration.born(removals, row, "removalStepIndex")
                    val removedIds = removed.map { it.id("unitId") }.toSet()
                    val units = observation.arrayAt("units").map { it.jsonObject }
                    val observedIds = units.map { it.id("unitId") }.toSet()
                    for (u in units) {
                        if (u["alive"] == JsonPrimitive(false)) {
                            wreckDiedAtStep.putIfAbsent(u.id("unitId"), step)
                        }
                    }
                    // Battlefield wrecks deterministically decay after 45s (2,700 ticks).
                    for ((uid, diedAt) in wreckDiedAtStep) {
                        if (uid !in observedIds && step - diedAt >= 2_700L) {
                            decayedWreckIds += uid
                        }
                    }
                    val expectedIds = (unitIds + born.map { it.id("unitId") } + built.map { it.id("unitId") }) - removedIds - decayedWreckIds
                    if (scenario.containsKey("maintenanceContract")) {
                        val registered = observation.arrayAt("reclaimedUnitIds").map { it.jsonPrimitive.content }
                        if (registered.size != removedIds.size || registered.toSet() != removedIds ||
                            removed.any { it.id("reclaimActionId") !in acceptedActions }
                        ) {
                            throw Incomplete("reclaim-identity", "Missing, premature or unknown reclaim registration")
                        }
                        for (removal in removed.filter { it.integer("removalStepIndex") == step && !initial }) {
                            if (observation.arrayAt("events").none {
                                    it.jsonObject["kind"] == s("building-reclaimed") &&
                                        it.jsonObject["unitId"] == removal["unitId"]
                                }) {
                                throw Incomplete("reclaim-event", "Removal has no formal reclaim event at its declared boundary")
                            }
                        }
                    }
                    validatePlayerSamples(scenario, observation, expectedIds, profile)
                    if (observedIds != expectedIds || units.size != expectedIds.size) {
                        throw Incomplete("missing-object", "Missing, duplicate, early or unknown unit")
                    }
                    val unitsById = units.associateBy { it.id("unitId") }
                    if (products.isNotEmpty()) {
                        val births = observation.objectAt("production").arrayAt("units").map { it.jsonObject }
                        val expectedBorn = born.filter { it.id("unitId") !in decayedWreckIds }
                        if (births.map { it.id("unitId") }.toSet() != expectedBorn.map { it.id("unitId") }.toSet() || births.size != expectedBorn.size) {
                            throw Incomplete("production-identity", "Missing or unexpected formal production result")
                        }
                        val birthsById = births.associateBy { it.id("unitId") }
                        for (product in expectedBorn) {
                            val pid = product.id("unitId")
                            val birth = birthsById.getValue(pid)
                            if (product.id("productionActionId") !in acceptedActions || birth.id("producerId") != product.id("producerId")) {
                                throw Incomplete("production-identity", "Product differs from its accepted producer")
                            }
                            if (pid in removedIds) continue
                            val unit = unitsById.getValue(pid)
                            if (unit.id("ownerPlayerId") != product.id("owner") ||
                                unit.id("typeId") != UpgradeDeclaration.typeAt(pid, product.id("typeId"), allConversions, row)
                            ) {
                                throw Incomplete("production-identity", "Product differs from its accepted producer, owner or type")
                            }
                        }
                    }
                    if (buildings.isNotEmpty()) {
                        for (building in built) {
                            val bid = building.id("unitId")
                            if (bid in removedIds || bid in decayedWreckIds) continue
                            val unit = unitsById.getValue(bid)
                            if (building.id("buildActionId") !in acceptedActions || unit.id("ownerPlayerId") != building.id("owner") ||
                                unit.id("typeId") != UpgradeDeclaration.typeAt(bid, building.id("typeId"), conversions, row)
                            ) {
                                throw Incomplete("construction-identity", "Building differs from its accepted command")
                            }
                        }
                    }
                    for ((uid, changes) in conversionsByUnitId) {
                        val unit = unitsById[uid] ?: continue
                        val first = changes.minBy { it.integer("completionStepIndex") }
                        val completed = ProductionDeclaration.born(changes, row, "completionStepIndex")
                        if (completed.any { it.id("upgradeActionId") !in acceptedActions } || unit.id("typeId") !=
                            UpgradeDeclaration.typeAt(uid, first.id("sourceTypeId"), conversions, row)
                        ) {
                            throw Incomplete("conversion-identity", "Converted unit differs from its accepted ordinary upgrade")
                        }
                    }
                    if (unitActionTypes.isNotEmpty()) {
                        val actionObjects = (spawnedUnits + born + built)
                            .filter { (it["typeId"] ?: it["type"])?.jsonPrimitive?.content in unitActionTypes }
                        for (declared in actionObjects) {
                            val unitId = declared.id("unitId")
                            val unit = unitsById[unitId] ?: continue
                            val initialType = (declared["typeId"] ?: declared.required("type")).jsonPrimitive.content
                            val changes = unitConversions.filter { it.id("unitId") == unitId }
                            if (unit.id("typeId") != UpgradeDeclaration.typeAt(unitId, initialType, changes, row)) {
                                throw Incomplete("unit-action-identity", "Unit form differs from its independent conversion boundary")
                            }
                            val completed = ProductionDeclaration.born(changes, row, "completionStepIndex")
                            if (completed.any { it["actionId"] != JsonNull && it.id("actionId") !in acceptedActions }) {
                                throw Incomplete("unit-action-identity", "Conversion has no accepted unit action")
                            }
                            if (initialType.startsWith("mechBunker")) {
                                TraceSampleValidators.validateBunkerQueue(unit, declaredActions, acceptedActions, changes, step, initial)
                                continue
                            }
                            val remaining = maxOf(0, (cooldownEnds[unitId] ?: actionClock) - actionClock)
                            if (unit.objectAt("unitActions").objectAt("actions").objectAt("afterBurn")["cooldownRemaining"] != n(remaining)) {
                                throw Incomplete("unit-action-cooldown", "Cooldown differs from the independent integer action clock")
                            }
                            val expectedTimer = automatic.getValue(unitId).remaining.toDouble()
                            if (unit.objectAt("unitActions").number("automaticCooldown") != expectedTimer) {
                                throw Incomplete("unit-action-cooldown", "Automatic cooldown differs from the declared conversion and input schedule")
                            }
                        }
                    }
                    val blinkAtStep = if (initial) emptyList() else blinkCompletions[step].orEmpty()
                    var expectedActionEvents = if (initial) emptyList() else unitConversions.filter {
                        it.integer("completionStepIndex") == step
                    }.map {
                        it.id("unitId") to if (it["actionId"] == JsonNull) "unit-action-automatic" else "unit-action-completed"
                    }
                    expectedActionEvents += blinkAtStep.map { it.id("unitId") to "unit-action-completed" }
                    for (declared in blinkAtStep) {
                        val actionId = declared.id("actionId")
                        if (actionId !in acceptedActions) {
                            throw Incomplete("blink-completion", "A Blink completion has no accepted command")
                        }
                        val action = fixedActions.getValue(actionId)
                        if (action["actionName"] == s("blink")) {
                            val caster = unitsById.getValue(action.id("unitId"))
                            val target = action.objectAt("target")
                            val location = caster.objectAt("position")
                            if (listOf("x", "y").any { location.number(it).toFloat() != target.number(it).toFloat() } ||
                                observation.arrayAt("events").none {
                                    it.jsonObject["kind"] == s("teleported") && it.jsonObject["unitId"] == action["unitId"]
                                }) {
                                throw Incomplete("blink-completion", "The unit did not teleport to the declared ground point")
                            }
                        }
                    }
                    val actualActionEvents = observation.arrayAt("events").map { it.jsonObject }.filter {
                        it["unitId"]?.jsonPrimitive?.content !in nautilusTransitions + nuclearTransitions &&
                            it["kind"] in setOf(s("unit-action-completed"), s("unit-action-automatic"))
                    }.map { it.id("unitId") to it.text("kind") }
                    if (expectedActionEvents.sortedBy { it.first } != actualActionEvents.sortedBy { it.first }) {
                        throw Incomplete("unit-action-event", "Missing, premature or undeclared unit action completion")
                    }
                    units.forEach { TraceSampleValidators.validateUnitSample(it, scenario, initial = row["phase"] == s("initial"), profile = profile) }
                    TraceSampleValidators.validateTransportSamples(units, scenario)
                    TraceSampleValidators.validateBallisticSamples(observation, scenario, units)
                    TraceSampleValidators.validateSubmarineProjectiles(observation, scenario, units)
                    TraceSampleValidators.validateAmphibiousProjectiles(observation, scenario, units)
                    TraceSampleValidators.validateAaBeamProjectiles(observation, scenario, units)
                    if (hasConstructionFlag) TraceSampleValidators.validateConstructionSample(scenario, observation, units, built)
                    if (incomeTypes.isNotEmpty()) {
                        val incomes = observation.arrayAt("incomeStates").map { it.jsonObject }
                        val registered = spawnedUnits + born + built
                        val expectedIncome = registered.filter {
                            val type = (it["typeId"] ?: it.required("type")).jsonPrimitive.content
                            UpgradeDeclaration.typeAt(it.id("unitId"), type, conversions, row) in incomeTypes
                        }.map { it.id("unitId") }.toSet() - decayedWreckIds
                        if (incomes.size != expectedIncome.size || incomes.map { it.id("unitId") }.toSet() != expectedIncome) {
                            throw Incomplete("income-state", "Missing or extra income phase")
                        }
                        incomes.forEach { it.number("elapsed") }
                    }
                    if (upgradeTypes.isNotEmpty()) {
                        val queues = observation.objectAt("upgrades")
                        val registered = spawnedUnits
                            .filter { it.id("type") in upgradeTypes - authorTypes }.map { it.id("unitId") }.toSet() +
                            built.filter { it.id("typeId") in upgradeTypes - authorTypes }.map { it.id("unitId") } +
                            units.filter { it.id("typeId") in authorTypes }.map { it.id("unitId") }
                        if (queues.keys != registered) throw Incomplete("missing-upgrades", "Missing or extra registered upgrade queue")
                        TraceSampleValidators.validateUpgradeItems(queues, true)
                    }
                    if (scenario.containsKey("economyContract")) {
                        val state = observation.objectAt("economy")
                        val balances = state.objectAt("balances")
                        if (balances.keys != scenario.objectAt("economyContract").objectAt("initialBalances").keys) {
                            throw Incomplete("missing-economy", "Missing player balance")
                        }
                        balances.keys.forEach { balances.integer(it) }
                        if (incomeTypes.isNotEmpty()) {
                            val precise = state.objectAt("preciseBalances")
                            if (precise.keys != balances.keys) throw Incomplete("missing-economy", "Missing precise account")
                            precise.keys.forEach { precise.number(it) }
                        }
                        val queues = state.objectAt("queues")
                        val registeredFactories = (spawnedUnits.filter { it.id("type") in factoryTypes }.map { it.id("unitId") } +
                            (born + built).filter { it.id("typeId") in factoryTypes }.map { it.id("unitId") }).toSet()
                        if (queues.keys != registeredFactories) throw Incomplete("missing-economy", "Missing or extra registered factory queue")
                        queues.values.forEach { queue ->
                            queue.jsonArray.forEach { element ->
                                val item = element.jsonObject
                                item.id("typeId"); item.id("unitNonce"); item.number("progress"); item.integer("cost"); item.number("rate")
                            }
                        }
                    }
                    val results = observation.arrayAt("actionResults").map { it.jsonObject.also(TraceSampleValidators::actionResult) }
                    if (results != pendingActions) throw Incomplete("action-order", "Observation action results differ from submitted records")
                    pendingActions.clear()
                    pendingEvents.clear()
                    observation.arrayAt("events").forEach { pendingEvents.addLast(it.jsonObject.also(TraceSampleValidators::event)) }
                    hasCurrentSample = true
                    currentSampleId = observation.required("sampleId")
                    currentStepIndex = observation.required("stepIndex")
                    sampleCount++
                }
                "event" -> acceptEvent(row)
                else -> throw Incomplete("record-order", "Unknown, repeated or misplaced record kind")
            }
        }

        private fun acceptAction(row: JsonObject) {
            if (sampleCount == 0 || sampleCount > steps.size) throw Incomplete("action-order", "Action outside sampling boundary")
            row.integer("atStep")
            val action = row.objectAt("action")
            val id = action.id("actionId")
            if (!actionIds.add(id) || id !in declaredActionIds) throw Incomplete("action-identity", "Duplicate or unknown action")
            action.integer("atStep"); action.id("actor"); action.id("unitId"); action.text("kind")
            if (action.text("kind") == "move") TraceSampleValidators.point(action.objectAt("target"))
            val result = row.objectAt("result")
            TraceSampleValidators.actionResult(result)
            if (result.text("status") == "accepted") acceptedActions += id
            if (result.id("actionId") != id) throw Incomplete("action-identity", "Action/result ID mismatch")
            pendingActions += result
        }

        private fun acceptEvent(row: JsonObject) {
            if (live) {
                val expected = "${currentSampleId?.jsonPrimitive?.content}:event:${eventIndex++}"
                if (row.id("eventId") != expected) throw Incomplete("event-order", "Expected $expected")
            } else if (!eventIds.add(row.id("eventId"))) throw Incomplete("duplicate-event", "Duplicate event ID")
            if (!hasCurrentSample || row.required("sampleId") != currentSampleId || row.required("stepIndex") != currentStepIndex) {
                throw Incomplete("event-order", "Event does not reference the current sample")
            }
            val value = row.objectAt("event").also(TraceSampleValidators::event)
            if (pendingEvents.firstOrNull() != value) throw Incomplete("event-order", "Unexpected or reordered exported event")
            pendingEvents.removeFirst()
        }

        fun finishBody() {
            if (sampleCount != steps.size + 1 || pendingActions.isNotEmpty()) {
                throw Incomplete("missing-step", "Sampling plan or action collection is incomplete")
            }
            if (pendingEvents.isNotEmpty()) throw Incomplete("missing-event", "Missing exported event at end")
            if (actionIds != declaredActionIds) throw Incomplete("missing-action", "Missing declared action result")
        }
    }
}
