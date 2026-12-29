package com.rustedwarfare.reforge.client.save

import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** A launch may only name a map already known to the local map picker. */
internal fun CheckpointWriter.writeLaunch(config: SkirmishLaunchConfig) = with(config) {
    string(mapId)
    string(mapDisplayName)
    int(maxSpawns)
    string(winMode.name)
    string(winConditionFallbackNoticeKey.orEmpty())
    string(fogMode.name)
    string(startingCredits.name)
    string(moreRules.incomeMultiplier.name)
    boolean(moreRules.sharedVision)
    string(moreRules.spawnAssignment.name)
    string(moreRules.startingUnits.name + moreRules.startingUnitId?.let { ":$it" }.orEmpty())
    boolean(moreRules.noNukes)
    boolean(moreRules.developerMode)
    boolean(fastBuild)
    boolean(isFreeSandbox)
    long(randomSeed)
    boolean(spectatorMode)
    list(immutableSeats) {
        int(it.seatId)
        string(it.kind.name)
        int(it.colorIndex)
        int(it.ordinalInKind)
        boolean(it.customName != null)
        it.customName?.let { name -> string(name) }
        string(it.aiDifficulty.name)
        int(it.teamIndex)
        int(it.spawnPoint)
        boolean(it.sandboxDummyName)
        string(it.aiPersonality.name)
    }
}

internal data class ReplayLaunchSummary(
    val mapId: String,
    val mapDisplayName: String,
    val winMode: SkirmishWinMode,
    val isFreeSandbox: Boolean,
    val spectatorMode: Boolean,
    val randomSeed: Long,
    val seatCount: Int,
    val aiCount: Int,
    val startingUnitId: String? = null,
) {
    val seatSummary: String get() = "${seatCount}P · ${aiCount}AI"
}

/**
 * Lightweight metadata-only launch reader that does not require the local map entry to exist,
 * allowing the replay manager to display map title, mode, and seat counts even for missing maps.
 */
internal fun CheckpointReader.readLaunchSummary(): ReplayLaunchSummary {
    val mapId = string()
    val mapDisplayName = string()
    val maxSpawns = int().also { require(it in 2..MatchSeatConfig.MAX_SEATS) }
    val winMode = SkirmishWinMode.valueOf(string())
    string() // winConditionFallbackNoticeKey
    SkirmishFogMode.valueOf(string())
    SkirmishStartingCredits.valueOf(string())
    SkirmishIncomeMultiplier.valueOf(string())
    boolean() // sharedVision
    SkirmishSpawnAssignment.valueOf(string())
    val opening = readOpening()
    boolean() // noNukes
    boolean() // developerMode
    boolean() // fastBuild
    val isFreeSandbox = boolean()
    val randomSeed = long()
    val spectatorMode = boolean()
    val seatCount = int().also { require(it in 1..MatchSeatConfig.MAX_SEATS) }
    var aiCount = 0
    repeat(seatCount) {
        int() // seatId
        val kind = MatchSeatKind.valueOf(string())
        if (kind == MatchSeatKind.AI) aiCount++
        int().also { require(it in 0 until MatchSeatConfig.MAX_PALETTE_COLORS) }
        int() // ordinalInKind
        if (boolean()) string() // customName
        SkirmishAiDifficulty.valueOf(string())
        int().also { require(it in 0 until MatchSeatConfig.MAX_TEAMS) }
        int().also { require(it in 1..maxSpawns) }
        boolean() // sandboxDummyName
        SkirmishAiPersonality.valueOf(string())
    }
    return ReplayLaunchSummary(
        mapId = mapId,
        mapDisplayName = mapDisplayName,
        winMode = winMode,
        isFreeSandbox = isFreeSandbox,
        spectatorMode = spectatorMode,
        randomSeed = randomSeed,
        seatCount = seatCount,
        aiCount = aiCount,
        startingUnitId = opening.second,
    )
}

private fun CheckpointReader.readOpening(): Pair<SkirmishStartingUnits, String?> {
    val token = string()
    val id = if (':' in token) token.substringAfter(':').also { require(it.matches(Regex("[A-Za-z][A-Za-z0-9_.-]*"))) } else null
    return SkirmishStartingUnits.valueOf(token.substringBefore(':')) to id
}

internal fun CheckpointReader.readLaunch(maps: Map<String, MapPickerEntry>): SkirmishLaunchConfig {
    val entry = maps.getValue(string())
    return SkirmishLaunchConfig(
        mapId = entry.id, mapSlug = entry.slug, mapDisplayName = string(),
        tmxPath = entry.tmxPath, catalogSceneId = entry.catalogSceneId,
        maxSpawns = int(), winMode = SkirmishWinMode.valueOf(string()),
        winConditionFallbackNoticeKey = string().ifEmpty { null },
        fogMode = SkirmishFogMode.valueOf(string()), startingCredits = SkirmishStartingCredits.valueOf(string()),
        moreRules = run {
            val income = SkirmishIncomeMultiplier.valueOf(string())
            val vision = boolean()
            val assignment = SkirmishSpawnAssignment.valueOf(string())
            val (mode, unitId) = readOpening()
            MoreMatchRules(income, vision, assignment, mode, boolean(), boolean(), unitId)
        },
        fastBuild = boolean(), isFreeSandbox = boolean(), randomSeed = long(), spectatorMode = boolean(),
        seats = List(int().also { require(it in 1..MatchSeatConfig.MAX_SEATS) }) {
            MatchSeatConfig(
                int(), MatchSeatKind.valueOf(string()), int(), int(), if (boolean()) string() else null,
                SkirmishAiDifficulty.valueOf(string()), int(), int(), boolean(), SkirmishAiPersonality.valueOf(string()),
            )
        },
    )
}

class SavedView internal constructor(
    internal val camera: MapCamera,
    internal val groups: List<List<String>>,
    internal val actionNumber: Long,
    internal val localPlayerId: String?,
    internal val spectatorViewPlayerId: String?,
    internal val unloads: Map<String, Position>,
    internal val activeWorldId: String = com.rustedwarfare.reforge.core.sim.Scenario.DEFAULT_SUB_WORLD_ID,
    internal val worldCameras: Map<String, MapCamera> = emptyMap(),
) {
    internal fun validate(restored: RestoredMatch) {
        val players = restored.scenario.players
        val validWorlds = restored.scenario.effectiveSubWorlds().mapTo(HashSet()) { it.worldId }
        require(activeWorldId in validWorlds) { "Saved activeWorldId '$activeWorldId' not in scenario worlds" }
        require(worldCameras.keys.all { it in validWorlds }) { "Saved worldCamera references unknown world" }
        if (restored.context.isPureAiSpectatorScenario) {
            require(localPlayerId == null && unloads.isEmpty())
            require(spectatorViewPlayerId == null || players.any {
                it.playerId == spectatorViewPlayerId && !it.playerId.equals("neutral", ignoreCase = true)
            })
        } else {
            require(spectatorViewPlayerId == null && players.any {
                it.playerId == localPlayerId && it.control == com.rustedwarfare.reforge.core.sim.PlayerControl.LOCAL
            })
        }
    }

    internal fun attachment(): ClientViewAttachment {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeDouble(camera.center.x)
            out.writeDouble(camera.center.y)
            out.writeDouble(camera.zoom)
            out.writeLong(actionNumber)
            out.writeUTF(localPlayerId.orEmpty())
            out.writeUTF(spectatorViewPlayerId.orEmpty())
            out.writeInt(unloads.size)
            for ((id, target) in unloads) {
                out.writeUTF(id)
                out.writeDouble(target.x)
                out.writeDouble(target.y)
            }
            require(groups.size == 10)
            for (members in groups) {
                out.writeInt(members.size)
                members.forEach(out::writeUTF)
            }
            out.writeUTF(activeWorldId)
            out.writeInt(worldCameras.size)
            for ((wid, cam) in worldCameras.toSortedMap()) {
                out.writeUTF(wid)
                out.writeDouble(cam.center.x)
                out.writeDouble(cam.center.y)
                out.writeDouble(cam.zoom)
            }
        }
        return ClientViewAttachment(buffer.toByteArray())
    }

    companion object {
        internal fun read(data: ClientViewAttachment): SavedView = DataInputStream(data.bytes.inputStream()).use { input ->
            val center = Position(input.readDouble(), input.readDouble())
            val zoom = input.readDouble()
            require(center.x.isFinite() && center.y.isFinite() && zoom.isFinite() && zoom > 0)
            val counter = input.readLong().also { require(it in 0 until Long.MAX_VALUE) }
            val player = input.readUTF().ifEmpty { null }
            val seat = input.readUTF().ifEmpty { null }
            val orders = linkedMapOf<String, Position>()
            repeat(input.readInt().also { require(it in 0..(input.available() / 18)) }) {
                val id = input.readUTF()
                val p = Position(input.readDouble(), input.readDouble())
                require(p.x.isFinite() && p.y.isFinite() && orders.put(id, p) == null)
            }
            val groups = List(10) {
                List(input.readInt().also { require(it in 0..(input.available() / 2)) }) { input.readUTF() }
            }
            val activeWorldId = input.readUTF().also { require(it.isNotBlank()) }
            val worldCameras = linkedMapOf<String, MapCamera>()
            repeat(input.readInt().also { require(it in 0..256) }) {
                val wid = input.readUTF()
                val wc = Position(input.readDouble(), input.readDouble())
                val wz = input.readDouble()
                require(wid.isNotBlank() && wc.x.isFinite() && wc.y.isFinite() && wz.isFinite() && wz > 0)
                require(worldCameras.put(wid, MapCamera(wc, wz)) == null)
            }
            require(input.read() == -1)
            SavedView(MapCamera(center, zoom), groups, counter, player, seat, orders, activeWorldId, worldCameras)
        }
    }
}
