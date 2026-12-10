package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.content.AmmoProductionProfile
import com.rustedwarfare.reforge.core.content.BlinkProfile
import com.rustedwarfare.reforge.core.content.BlinkWork
import com.rustedwarfare.reforge.core.content.CustomActionDefinition
import com.rustedwarfare.reforge.core.content.GroundLaunchProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.UpgradeActionProfile
import com.rustedwarfare.reforge.core.sim.FactoryQueueObservation
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.UnitActionObservation
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTask
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.UpgradeQueueObservation
import java.util.Collections
import java.util.Locale
import com.rustedwarfare.reforge.client.*

internal fun customActionDisplayTitle(name: String): String = when (name) {
    "afterBurn" -> "Afterburn"
    "cancelBurn" -> "Cancel burn"
    "deploy" -> "Deploy"
    "undeploy" -> "Undeploy"
    "surface" -> "Surface"
    "dive" -> "Dive"
    "buildNuke" -> "Build nuke"
    "launchNuke" -> "Launch nuke"
    "launchScoutBot" -> "Scout bot"
    "addBlink" -> "Add blink"
    "blink" -> "Blink"
    "buildAntiNuke" -> "Build interceptor"
    else -> name
}

internal fun buildCustomActionTooltipText(
    nukesEnabled: Boolean,
    action: UnitActionObservation,
    unitDefinition: UnitDefinition,
    definition: CustomActionDefinition?,
    launch: GroundLaunchProfile?,
    blink: BlinkProfile?,
    blinkWork: BlinkWork?,
    navalAmmo: AmmoProductionProfile?,
    ammoPrice: Long?,
    nuclear: Boolean,
    price: Long?,
    affordable: Boolean,
    stockpile: Int,
    ammoQueued: Int,
    stockFull: Boolean,
    title: String,
    authoredMobileConvert: Boolean,
    targetedBlink: Boolean,
): String {
    val status = if (action.queueIndex != null) "Queued ${(action.progress!! * 100f).toInt()}%" else if (action.cooldownRemaining > 0)
        String.format(Locale.ROOT, "Cooling %.1fs", action.cooldownRemaining / 1000f) else "Ready"
    val motion = when {
        authoredMobileConvert -> buildString {
            if (definition!!.cannotMove) append("Movement locked while converting\n")
            append(if (definition.canPlayerCancel) "Right on card: cancel" else "Cannot cancel")
        }
        else -> when (action.name) {
            "deploy" -> "Movement locked while deploying\nCannot cancel"
            "undeploy" -> "Fixed until undeployed\nCannot cancel"
            "surface", "dive" -> "Movement locked while converting\nRight: cancel"
            else -> "Movement orders continue"
        }
    }
    if (blinkWork != null && blink != null) {
        return if (targetedBlink && blink.locked) "$title\nMust be undeployed"
        else if (targetedBlink) "$title\n$status\nRange ${blink.range.toInt()}\nLeft: choose ground point\nRight on card: cancel charge"
        else "$title\n$status\n\$$price\n" + if (affordable) "Left: unlock Blink" else "Insufficient funds"
    }
    if (launch != null) {
        return "Launch scout bot\n$status\n\$${launch.price} / Range ${launch.range.toInt()}\n" +
            (if (affordable) "Left: choose ground point\nEsc / right: cancel selection" else "Insufficient funds") +
            "\nMovement locked while building\nRight on card: cancel one queued"
    }
    if (navalAmmo != null) {
        val speed = unitDefinition.production?.speedMultiplier ?: 1f
        val duration = String.format(Locale.ROOT, "%.1fs", 1.0 / (definition!!.rate * speed * 60.0))
        val admission = when {
            !nukesEnabled -> "Nukes disabled"
            stockFull -> "Stockpile limit reached"
            !affordable -> "Insufficient funds"
            else -> "Left: produce"
        }
        return "$title\nAmmo $stockpile / Queued $ammoQueued\n$status\n\$${navalAmmo.price} / $duration\n$admission\nRight on card: cancel one queued"
    }
    if (!nuclear) return "$title\n$status\n$motion"
    return "$title\nAmmo $stockpile\n$status\n" +
        (if (!nukesEnabled && (action.name == "buildNuke" || action.name == "launchNuke")) "Nukes disabled"
        else if (ammoPrice != null) "\$$ammoPrice / ${if (action.name == "buildNuke") "55.6" else "23.8"}s\n" +
            (if (affordable) "Left: produce" else "Insufficient funds")
        else "3.5s\nRange 260 - 9999 / blast 250\nLeft: choose ground point\nEsc / right: cancel selection") +
        "\nRight on card: cancel one queued"
}

/** The shared construction task also repairs completed units; show the player's current operation. */
internal fun taskLabel(task: UnitTask?, view: PlayerObservation): String =
    if (task?.kind == UnitTaskKind.CONSTRUCT && view.units.any {
        it.unitId == task.targetUnitId && it.constructionProgress >= 1f
    }) "Repair" else task?.kind?.name?.lowercase()?.replaceFirstChar { it.uppercase() } ?: "Idle"

internal fun <T> immutableActionList(items: List<T>): List<T> = Collections.unmodifiableList(ArrayList(items))

/** Published values never retain a mutable work list from a later refresh. */
internal enum class UpgradePresentationKind { ECONOMIC, ECONOMIC_BRANCH, DEFENSE, FACTORY }
internal data class UpgradeActionView(
    val profile: UpgradeActionProfile,
    val kind: UpgradePresentationKind,
    val title: String,
    val cardText: String,
    val progress: Float?,
    val affordable: Boolean,
    val durationSeconds: Double? = null,
    val incomeBefore: Float? = null,
    val incomeAfter: Float? = null,
    val shieldMax: Float? = null,
    val shieldDirectional: Boolean = false,
    val energyMax: Float? = null,
    val attackRange: Double? = null,
    val dps: Double? = null,
    val canTriggerAny: Boolean = (progress == null),
    val canCancelAny: Boolean = (progress != null),
    val queuedCount: Int = if (progress != null) 1 else 0,
) {
    private var tooltipBuilder: (() -> String)? = null
    private var cachedTooltip: String? = null

    constructor(
        profile: UpgradeActionProfile,
        kind: UpgradePresentationKind,
        title: String,
        cardText: String,
        tooltip: String,
        progress: Float?,
        affordable: Boolean,
        durationSeconds: Double? = null,
        incomeBefore: Float? = null,
        incomeAfter: Float? = null,
        shieldMax: Float? = null,
        shieldDirectional: Boolean = false,
        energyMax: Float? = null,
        attackRange: Double? = null,
        dps: Double? = null,
    ) : this(
        profile = profile,
        kind = kind,
        title = title,
        cardText = cardText,
        progress = progress,
        affordable = affordable,
        durationSeconds = durationSeconds,
        incomeBefore = incomeBefore,
        incomeAfter = incomeAfter,
        shieldMax = shieldMax,
        shieldDirectional = shieldDirectional,
        energyMax = energyMax,
        attackRange = attackRange,
        dps = dps,
    ) {
        cachedTooltip = tooltip
    }

    internal fun withLazyTooltip(builder: () -> String): UpgradeActionView = apply {
        tooltipBuilder = builder
        cachedTooltip = null
    }

    val tooltip: String
        get() = cachedTooltip ?: (tooltipBuilder?.invoke() ?: "").also { cachedTooltip = it }

    val actionKey: String get() = profile.actionKey
    val targetTypeId: String get() = profile.targetTypeId
    val price: Long get() = profile.price
    val completionCredits: Long get() = profile.completionCredits
}

data class ActionMenuView internal constructor(
    val credits: Double? = null,
    internal val production: List<ProductionActionView> = emptyList(),
    val construction: List<ConstructionActionView> = emptyList(),
    internal val upgrades: List<UpgradeActionView> = emptyList(),
    val factoryQueue: FactoryQueueObservation? = null,
    val upgradeQueue: UpgradeQueueObservation? = null,
    val canMaintain: Boolean = false,
    val selectedTitle: String? = null,
    val balance: Long? = null,
    internal val depthAction: SubmarineDepthActionView? = null,
    internal val flightAction: AmphibiousFlightActionView? = null,
    internal val transportAction: TransportUnloadActionView? = null,
    internal val unitActions: List<CustomUnitActionView> = emptyList(),
    val canRepair: Boolean = false,
    val repairRange: Double? = null,
) {
    fun isGroundTargetedUnitAction(actionName: String?): Boolean? =
        if (actionName == null) null else unitActions.singleOrNull { it.name == actionName }?.groundTargeted
    private var workerQueueTextBuilder: (() -> String?)? = null
    private var workerQueueTextComputed = false
    private var cachedWorkerQueueText: String? = null

    private var selectedUnitInfoBuilder: (() -> String?)? = null
    private var selectedUnitInfoComputed = false
    private var cachedSelectedUnitInfo: String? = null

    private var totalNominalIncomeBuilder: (() -> Float)? = null
    private var totalNominalIncomeComputed = false
    private var cachedTotalNominalIncome: Float = 0f

    private var upgradeQueueTextBuilder: (() -> String)? = null
    private var cachedUpgradeQueueText: String? = null

    internal fun withLazySummaries(
        workerQueueTextBuilder: (() -> String?)? = null,
        selectedUnitInfoBuilder: (() -> String?)? = null,
        totalNominalIncomeBuilder: (() -> Float)? = null,
        upgradeQueueTextBuilder: (() -> String)? = null,
    ): ActionMenuView = apply {
        this.workerQueueTextBuilder = workerQueueTextBuilder
        this.selectedUnitInfoBuilder = selectedUnitInfoBuilder
        this.totalNominalIncomeBuilder = totalNominalIncomeBuilder
        this.upgradeQueueTextBuilder = upgradeQueueTextBuilder
    }

    val workerQueueText: String?
        get() {
            if (!workerQueueTextComputed) {
                cachedWorkerQueueText = workerQueueTextBuilder?.invoke()
                workerQueueTextComputed = true
            }
            return cachedWorkerQueueText
        }

    val selectedUnitInfo: String?
        get() {
            if (!selectedUnitInfoComputed) {
                cachedSelectedUnitInfo = selectedUnitInfoBuilder?.invoke()
                selectedUnitInfoComputed = true
            }
            return cachedSelectedUnitInfo
        }

    val totalNominalIncome: Float
        get() {
            if (!totalNominalIncomeComputed) {
                cachedTotalNominalIncome = totalNominalIncomeBuilder?.invoke() ?: 0f
                totalNominalIncomeComputed = true
            }
            return cachedTotalNominalIncome
        }

    val upgradeQueueText: String
        get() = cachedUpgradeQueueText ?: (upgradeQueueTextBuilder?.invoke() ?: "").also { cachedUpgradeQueueText = it }

    val reclaimTooltip: String get() = if (canMaintain)
        "Reclaim own ${if (canRepair) "unit" else "building"}\nCredits returned on completion\nLeft: choose target\nEsc / right: cancel" else ""
    val repairTooltip: String get() = if (canRepair)
        "Repair unit\nNo credit cost\nRange ${(repairRange ?: 230.0).toInt()}\nLeft: choose target\nEsc / right: cancel" else ""
}

internal data class SubmarineDepthActionView(val surface: Boolean, val title: String, val tooltip: String)
internal data class AmphibiousFlightActionView(val flying: Boolean, val title: String, val tooltip: String, val available: Boolean)

internal data class TransportUnloadActionView(
    val unloading: Boolean,
    val title: String,
    val available: Boolean,
    val occupiedSlots: Int,
    val capacity: Int,
    val passengerCount: Int,
)

internal data class CustomUnitActionView(
    val name: String,
    val title: String,
    val queued: Boolean,
    val cooldownRemaining: Int,
    val available: Boolean,
    val cancellable: Boolean,
    val progress: Float? = null,
    val groundTargeted: Boolean = false,
    val iconTypeId: String? = null,
    val attachmentContext: Pair<String, String>? = null,
    val price: Long? = null,
    val durationSeconds: Double? = null,
    val refundCredits: Long? = null,
    val range: Double? = null,
    val minRange: Double? = null,
    val blastRadius: Double? = null,
    val stockpileCount: Int? = null,
    val stockpileLimit: Int? = null,
    val queuedCount: Int = 0,
    val requiresEnergy: Boolean = false,
    val chargingBlocked: Boolean = false,
    val stockpileFull: Boolean = false,
    val nukesDisabled: Boolean = false,
    val lockedMustUndeploy: Boolean = false,
    val slotNumber: Int? = null,
    val targetTypeId: String? = null,
    val installTargetTypeId: String? = null,
    val upgradeTargetTypeId: String? = null,
    val isModuleCancel: Boolean = false,
    val isModuleReclaim: Boolean = false,
    val isInterceptorToggle: Boolean = false,
    val interceptorOnline: Boolean? = null,
    val isNavalAmmo: Boolean = false,
    val cannotMoveWhileConverting: Boolean = false,
    val cannotCancel: Boolean = false,
    val offsetSlot: Int? = null,
    val offsetX: Float? = null,
    val offsetY: Float? = null,
    val hasExistingRally: Boolean = false,
    val shieldMax: Float? = null,
    val shieldDirectional: Boolean = false,
    val energyMax: Float? = null,
    val attackRange: Double? = null,
    val dps: Double? = null,
) {
    private var tooltipBuilder: (() -> String)? = null
    private var cachedTooltip: String? = null

    internal fun withLazyTooltip(builder: () -> String): CustomUnitActionView = apply {
        tooltipBuilder = builder
        cachedTooltip = null
    }

    internal fun copyPreservingTooltip(
        title: String = this.title,
        available: Boolean = this.available,
    ): CustomUnitActionView = copy(title = title, available = available).also { copyInstance ->
        copyInstance.tooltipBuilder = this.tooltipBuilder
        copyInstance.cachedTooltip = this.cachedTooltip
    }

    val tooltip: String
        get() = cachedTooltip ?: (tooltipBuilder?.invoke() ?: "").also { cachedTooltip = it }
}

/** The native onlyOneUnitAtATime launch flag selects one eligible member per command. */
internal fun nuclearLaunchMember(view: PlayerObservation, ids: Set<String>, cancelling: Boolean = false): UnitObservation? =
    view.units.filter {
        it.unitId in ids && it.alive && it.ownerPlayerId == view.playerId &&
            it.unitActions?.actions?.any { action -> action.name == "launchNuke" } == true &&
            it.constructionProgress >= 1f && it.carriedBy == null
    }
        .sortedBy { it.unitId }.let { members ->
            members.firstOrNull { unit ->
                unit.unitActions?.actions?.any {
                    it.name == "launchNuke" && if (cancelling) it.queueIndex != null else it.available
                } == true
            } ?: members.firstOrNull()
        }

internal data class BattleActionRow(
    val id: String,
    val title: String,
    val enabled: Boolean,
    val cancelId: String? = null,
    val cancelEnabled: Boolean = false,
    val target: Boolean = false,
    val attachment: Pair<String, String>? = null,
    val hint: String = "",
    val iconType: String? = null,
    val progress: Float? = null,
)

internal fun ActionMenuView.battleActions(): List<BattleActionRow> = buildList {
    for (entry in production) add(
        BattleActionRow(
            "produce:${entry.typeId}",
            "${entry.title}\n$${entry.price}" + if (entry.count > 0) " · ${entry.count}" else "",
            entry.affordable, "cancel-production:${entry.typeId}", entry.count > 0, hint = entry.tooltip,
            iconType = entry.typeId, progress = entry.progress,
        ),
    )
    for (entry in upgrades) add(
        BattleActionRow(
            "upgrade:${entry.actionKey}", entry.cardText.replace('\n', ' '),
            entry.affordable && entry.canTriggerAny, "cancel-upgrade:${entry.actionKey}", entry.canCancelAny, hint = entry.tooltip,
            iconType = entry.targetTypeId, progress = entry.progress,
        ),
    )
    for (entry in unitActions) {
        val status = entry.progress?.let { " · ${(it * 100).toInt()}%" }.orEmpty()
        add(
            BattleActionRow(
                "unit-action:${entry.name}", entry.title + status, entry.available,
                "cancel-unit-action:${entry.name}".takeIf { entry.cancellable }, entry.cancellable,
                target = entry.groundTargeted, attachment = entry.attachmentContext, hint = entry.tooltip,
                iconType = entry.iconTypeId, progress = entry.progress,
            ),
        )
    }
    for (entry in construction) add(
        BattleActionRow(
            "choose-construction:${entry.typeId}",
            "${entry.panelTitle}\n$${entry.price}", true, target = true, hint = entry.tooltip, iconType = entry.typeId,
        ),
    )
    depthAction?.let { add(BattleActionRow(if (it.surface) "submarine-surface" else "submarine-dive", it.title, true, hint = it.tooltip)) }
    flightAction?.let { add(BattleActionRow(if (it.flying) "amphibious-fly" else "amphibious-dive", it.title, it.available, hint = it.tooltip)) }
    transportAction?.let {
        add(
            BattleActionRow(
                if (it.unloading) "transport-unload" else "transport-cancel-unload",
                "${it.title}\n${it.occupiedSlots}/${it.capacity} · ${it.passengerCount}", it.available,
                hint = "${it.title}\nCargo ${it.occupiedSlots} / ${it.capacity}\nPassengers ${it.passengerCount}",
            ),
        )
    }
    if (canMaintain) add(BattleActionRow("choose-reclaim", "Reclaim", true, target = true, hint = reclaimTooltip))
    if (canRepair) add(BattleActionRow("choose-repair", "Repair", true, target = true, hint = repairTooltip))
}

internal fun desktopPrimaryHeading(
    menu: ActionMenuView,
    unit: UnitObservation?,
    selectedIds: Set<String>,
): String? = menu.selectedTitle?.let { title ->
    val hp = unit?.health
    val maximum = unit?.maxHealth
    val owner = if (selectedIds.size > 1 && unit != null) {
        val number = selectedIds.sorted().indexOf(unit.unitId) + 1
        "$title · Primary #$number"
    } else title
    val health = if (hp != null && maximum != null) "\n${hp.toInt()} / ${maximum.toInt()} HP" else ""
    val cargo = unit?.transport?.let { "\nCargo ${it.occupiedSlots}/${it.capacity} · ${it.passengerCount}" }.orEmpty()
    owner + health + cargo
}
