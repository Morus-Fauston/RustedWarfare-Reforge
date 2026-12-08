package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import com.rustedwarfare.reforge.core.sim.MapBounds
import com.rustedwarfare.reforge.core.sim.MutableUnit

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.PI


internal class PushResolutionContext(
    internal val translations: UnitContact.Translations,
    internal val unit: MutableUnit,
    internal val requested: Position,
    internal val map: MapDefinition,
    internal val unitsById: Map<String, MutableUnit>,
    internal val canPush: (MutableUnit, MutableUnit) -> Boolean,
    internal val ground: MapDefinition,
    internal val freeBlockedTurn: Boolean,
    internal val support: Set<String>?,
    internal val origin: Position,
    internal val ownLimit: Double?,
    internal val target: Position,
    internal val moverMass: Double,
    internal val hardFraction: Double,
    internal val clipped: Position,
    internal val softContact: UnitContact.Contact?,
    internal val contacts: List<UnitContact.Contact>,
    internal val pressureTravel: Double,
    internal val drift: Position,
    internal val driftLen: Double,
    internal val rootDirX: Double,
    internal val rootDirY: Double,
) {
    internal var producerId: String? = null
    internal var departingFactory: Boolean = false
    internal var clearingFactoryDoorway: Boolean = false
    internal lateinit var rootBody: UnitContact.Body
    internal var separatingBirthIds: Set<String> = emptySet()
    internal var rootTerrain: MovementType = MovementType.LAND
    internal var cachedRootGrid: HullTerrainGrid? = null
}

internal fun UnitContact.Translations.resolveImpl(unit: MutableUnit, requested: Position, map: MapDefinition,
            unitsById: Map<String, MutableUnit>, canPush: ((MutableUnit, MutableUnit) -> Boolean)?,
            ground: MapDefinition, freeBlockedTurn: Boolean = false,
            canBuffer: ((MutableUnit) -> Boolean)? = null): UnitContact.Translation {
    if (unit.factoryExitPhasing) return UnitContact.Translation(requested)
    val support = if (canPush == null) null else UnitContact.gatheringGoal(unit, movePending)?.let { goal ->
        val bodies = gatheringSupport ?: UnitContact.supportedGatherings(spatialIndex, movePending).also { gatheringSupport = it }
        bodies[goal]
    }
    if (support != null && unit.unitId in support) return UnitContact.Translation(unit.position, supported = true)
    if (unit.position == requested) return UnitContact.Translation(requested)
    val origin = startPositionOf(unit)
    val ownLimitVal = effectiveOwnLimitOf(unit)
    val ownLimit: Double? = if (ownLimitVal.isNaN()) null else ownLimitVal
    val target = if (ownLimit == null) {
        requested
    } else {
        val rawT = UnitContact.analyticDiskTravelFraction(
            origin.x, origin.y, unit.position.x, unit.position.y,
            requested.x - unit.position.x, requested.y - unit.position.y,
            ownLimit,
        )
        if (rawT >= 1.0) {
            requested
        } else if (rawT <= 0.0) {
            unit.position
        } else {
            // Match exact 48-bit dyadic lower-bound precision in O(1) without repeat(48) bisection,
            // guarding power-of-2 coordinate boundary roundoff shifts with a bounded local retreat.
            val scale = 281474976710656.0 // 2^48
            val invScale = 1.0 / scale
            var q = kotlin.math.floor(rawT * scale)
            var clipped = UnitContact.pointAt(unit.position, requested, q * invScale)
            var step = 1.0
            var retries = 0
            while (UnitContact.exceedsDistancePrim(origin.x, origin.y, clipped.x, clipped.y, ownLimit) && q > 0.0 && retries < 8) {
                q = (q - step).coerceAtLeast(0.0)
                clipped = UnitContact.pointAt(unit.position, requested, q * invScale)
                step *= 2.0
                retries++
            }
            clipped
        }
    }
    val moverMass = if (canPush == null || isSettled(unit.unitId)) null else UnitContact.positiveMass(unit)
    val contactLayerForMerge = if (canPush != null && moverMass != null) UnitContact.layer(unit) else null
    val mayNeedSoftContact = contactLayerForMerge != null && (
        unit.definition.contactBufferCollision != unit.definition.movementCollision ||
            spatialIndex.hasExtraBuffer(SpatialLayer.fromContact(contactLayerForMerge))
        )
    val hardContacts: List<UnitContact.Contact>
    var precomputedSoft: UnitContact.Contact? = null
    if (mayNeedSoftContact) {
        val merged = UnitContact.translationHardAndSoftContacts(unit, target, spatialIndex, canBuffer)
        hardContacts = merged.hard
        precomputedSoft = merged.soft
        merged.hard = emptyList()
        merged.soft = null
    } else {
        hardContacts = UnitContact.translationContacts(unit, target, spatialIndex, simultaneous = moverMass != null)
    }
    if (hardContacts.isNotEmpty() || target != requested) markHardLimited(unit.unitId)
    val hardFraction = hardContacts.minOfOrNull { it.fraction } ?: 1.0
    val clipped = UnitContact.pointAt(unit.position, target, hardFraction)
    if (canPush == null || moverMass == null) {
        if (hardContacts.size == 1) {
            capsuleGrazingTangentSlip(unit, target, clipped, origin, hardContacts[0].blocker, unitsById, map, ground)?.let { return it }
        }
        return UnitContact.Translation(clipped)
    }
    val canHaveSoftContact = hardContacts.isEmpty() && mayNeedSoftContact
    val softContact = if (canHaveSoftContact) precomputedSoft
        ?: if (freeBlockedTurn) {
            val contactLayer = UnitContact.layer(unit)
            val bufRadius = UnitContact.boundingRadius(unit.definition.contactBufferCollision)
            val nearby = if (contactLayer == null) emptyList() else spatialIndex.queryBounds(
                SpatialLayer.fromContact(contactLayer),
                target.x - bufRadius, target.x + bufRadius,
                target.y - bufRadius, target.y + bufRadius,
                useBufferRadius = true,
            )
            nearby.firstOrNull { other -> other !== unit && !other.factoryExitPhasing && UnitContact.shareLayer(unit, other) && (canBuffer == null || canBuffer(other)) &&
                UnitContact.distance(target, other.position) < UnitContact.distance(unit.position, other.position) &&
                UnitContact.bufferPressure(unit, other, target) > 0.0
            }?.let { UnitContact.Contact(0.0, it) }
        } else null else null
    val contacts = if (softContact == null) hardContacts else listOf(softContact)
    if (contacts.isEmpty()) return UnitContact.Translation(target)
    for (contact in contacts) {
        parkedPeerTangentSlide(unit, target, origin, contact.blocker, unitsById, map, ground)?.let { return it }
    }
    if (softContact == null && !freeBlockedTurn && contacts.size == 1) {
        val primaryBlocker = contacts[0].blocker
        val ownIsCapsule = unit.definition.movementCollision is MovementCollisionShape.Rectangle
        val blockerIsCapsule = primaryBlocker.definition.movementCollision is MovementCollisionShape.Rectangle
        if (ownIsCapsule || blockerIsCapsule) {
            val bMass = UnitContact.positiveMass(primaryBlocker)
            val unpushable = bMass == null || bMass / moverMass > UnitContact.PROVISIONAL_PUSH_MASS_RATIO ||
                isSettled(primaryBlocker.unitId) || support?.contains(primaryBlocker.unitId) == true ||
                !canPush(unit, primaryBlocker)
            val nToBlocker = CapsuleGeometry.contactNormalFirstToSecond(
                unit.definition.movementCollision, clipped, unit.heading,
                primaryBlocker.definition.movementCollision, primaryBlocker.position, primaryBlocker.heading,
            )
            val remX = target.x - unit.position.x
            val remY = target.y - unit.position.y
            val remLen = hypot(remX, remY)
            val headOnCos = if (remLen > 1e-9) (remX * nToBlocker.x + remY * nToBlocker.y) / remLen else 1.0
            // Unpushable blocker OR shallow grazing capsule-vs-capsule contact (< 65 deg from tangent):
            // preserve 100% tangential velocity without lateral friction!
            if (unpushable || (ownIsCapsule && blockerIsCapsule && headOnCos < 0.42)) {
                capsuleGrazingTangentSlip(unit, target, clipped, origin, primaryBlocker, unitsById, map, ground)?.let { return it }
            }
        }
    }
    val pressureTravel = if (softContact == null) 1.0 - hardFraction
        else (1.0 - softContact.fraction) * UnitContact.bufferPressure(unit, softContact.blocker, target)
    if (pressureTravel == 0.0) return UnitContact.Translation(clipped)
    val drift = UnitContact.subtract(target, unit.position)
    val driftLen = hypot(drift.x, drift.y)
    if (driftLen <= 1e-12) return UnitContact.Translation(clipped)
    val rootDirX = drift.x / driftLen
    val rootDirY = drift.y / driftLen

    val ctx = PushResolutionContext(
        translations = this,
        unit = unit,
        requested = requested,
        map = map,
        unitsById = unitsById,
        canPush = canPush,
        ground = ground,
        freeBlockedTurn = freeBlockedTurn,
        support = support,
        origin = origin,
        ownLimit = ownLimit,
        target = target,
        moverMass = moverMass,
        hardFraction = hardFraction,
        clipped = clipped,
        softContact = softContact,
        contacts = contacts,
        pressureTravel = pressureTravel,
        drift = drift,
        driftLen = driftLen,
        rootDirX = rootDirX,
        rootDirY = rootDirY,
    )
    return ctx.resolvePush()
}

internal fun PushResolutionContext.resolvePush(): UnitContact.Translation {
    // Independent point-target movers inside the canonical 41px near-target relaxation disk
    // (non-factory-exit) dock axially into the 36px capture radius instead of scattering the
    // already-translations.settled core sideways past capture.
    val moveGoal = unit.moveTarget
    val independentTerminalDock = unit.landingMember == null &&
        unit.productionOrigin == null &&
        moveGoal != null &&
        UnitContact.distance(unit.position, moveGoal) <= UnitContact.INDEPENDENT_TERMINAL_DOCK_RADIUS
    val useSheetPhysics = !independentTerminalDock
    val initialBuilt = buildPushChain(usePairwiseNormal = useSheetPhysics) ?: return UnitContact.Translation(clipped)
    // 2D sheet normal-drift physics applies when pushing into or immediately behind stationary/idle
    // units; purely active moving-on-moving traffic chains in open transit stay strictly axial so
    // corridor streams do not scatter.
    val activeOnlyTransit = useSheetPhysics &&
        unit.landingMember == null &&
        unit.productionOrigin == null &&
        initialBuilt.members.none {
            it.unit.landingMember != null || (it.unit.moveTarget == null && !translations.movePending(it.unit.unitId))
        } &&
        run {
            val cLayer = UnitContact.layer(unit) ?: return@run true
            val sLayer = SpatialLayer.fromContact(cLayer)
            var idleAdjacent = false
            for (link in initialBuilt.members) {
                val pushed = link.unit
                val reach = UnitContact.boundingRadius(pushed.definition.movementCollision) * 3.5
                translations.spatialIndex.forEachInBoundsUnordered(
                    sLayer,
                    pushed.position.x - reach, pushed.position.x + reach,
                    pushed.position.y - reach, pushed.position.y + reach,
                ) { other ->
                    if (other !== unit && other !== pushed && other.alive &&
                        other.moveTarget == null && !translations.movePending(other.unitId) &&
                        UnitContact.layer(other) == cLayer
                    ) {
                        idleAdjacent = true
                        return@forEachInBoundsUnordered true
                    }
                    false
                }
                if (idleAdjacent) break
            }
            !idleAdjacent
        }
    val builtNormal = if (activeOnlyTransit) {
        buildPushChain(usePairwiseNormal = false) ?: initialBuilt
    } else initialBuilt
    var members = builtNormal.members
    var connected = builtNormal.connected
    var freeShare = builtNormal.freeShare
    var pinned = builtNormal.pinned
    var pinnedByImmovable = builtNormal.pinnedByImmovable
    var pressureShare = builtNormal.pressureShare
    var requestedShare = builtNormal.requestedShare

    // Rule 2 (ENG-P017-008 / ENG-P020-001): Collinear multi-body compression lateral buckling (2D sheet expansion).
    // Triggered when a circle or capsule pusher presses idle units in a >= 2-body compressed stack
    // near-collinearly; strictly bypassed for isolated 1-on-1 pairs to preserve exact mass-transfer contracts.
    val allIdleBodies = useSheetPhysics &&
        softContact == null &&
        contacts.size == 1 &&
        members.all { link ->
            link.unit.moveTarget == null && !translations.movePending(link.unit.unitId)
        }
    val firstLink = members.first()
    val firstCross = abs(rootDirX * firstLink.pushDrift.y - rootDirY * firstLink.pushDrift.x)
    val crossLimit = if (members.size >= 2) driftLen * 0.58 else driftLen * 0.38
    val axiallyPinnedColumn = allIdleBodies && members.size >= 2 && requestedShare < pressureShare * 0.15
    val collinearCompressed = allIdleBodies && (
        axiallyPinnedColumn ||
            (unit.hardContactLimitedTicks >= 1 && firstCross < crossLimit &&
                (members.size >= 2 || hasRearCompressedPeer(unit, firstLink.unit, rootDirX, rootDirY)))
        )

    producerId = unit.productionOrigin?.producerId
    departingFactory = producerId != null && translations.isSeparatingBirth(unit)
    val omid = unit.originMoveId
    val isProductionRallyMove = omid != null &&
        omid.length == 17 + unit.unitId.length &&
        omid.startsWith("production-rally:") &&
        omid.regionMatches(17, unit.unitId, 0, unit.unitId.length)
    clearingFactoryDoorway = departingFactory || unit.centrifugalEjecting || (
        producerId != null &&
            isProductionRallyMove &&
            unitsById[producerId]?.let { producer ->
                producer.alive &&
                    producer.definition.building != null &&
                    UnitContact.distance(unit.position, producer.position) <=
                    producer.definition.radius + UnitContact.boundingRadius(unit.definition.movementCollision) + 120.0
            } == true
        )
    var chain = members.map {
        translations.constrainedLink(
            it,
            map,
            sameProducer = producerId != null && it.unit.productionOrigin?.producerId == producerId,
            allowIdleYield = clearingFactoryDoorway && it.unit.ownerPlayerId == unit.ownerPlayerId,
        )
    }
    rootBody = UnitContact.Body(unit.definition.movementCollision, unit.heading)

    separatingBirthIds = collectSeparatingBirthIds(chain)

    rootTerrain = UnitLocomotion.movement(unit).type.let {
        if (it != MovementType.AIR) it else if (unit.flightLandedInWater) MovementType.WATER else MovementType.LAND
    }

    fun solveChain(
        rootMoveDrift: Position,
        linkDrifts: List<Position>,
        maxShare: Double = requestedShare,
    ): Pair<Double, List<UnitContact.Adjustment>> = solveSubChain(chain, connected, rootMoveDrift, linkDrifts, maxShare)

    var chosenRootDrift = drift
    var chosenShare = 0.0
    var axialAdjustments: List<UnitContact.Adjustment> = emptyList()
    var buckledApplied = false
    if (collinearCompressed && separatingBirthIds.isEmpty() && pressureShare > 0.0) {
        val relFirstX = firstLink.unit.position.x - unit.position.x
        val relFirstY = firstLink.unit.position.y - unit.position.y
        val firstLat = relFirstX * (-rootDirY) + relFirstY * rootDirX
        val prefSign = if (abs(firstLat) > 0.35) {
            if (firstLat > 0.0) +1 else -1
        } else {
            chooseBuckleSign(firstLink.unit, rootDirX, rootDirY, depth = 1)
        }
        val headChain = listOf(chain.first())
        val headConnected = setOf(unit.unitId, firstLink.unit.unitId)
        val headPressureShare = UnitContact.shareForPressure(pressureTravel, listOf(firstLink))
        val subChains = buildList {
            add(Triple(chain, connected, pressureShare))
            if (chain.size > 2) {
                val pair = chain.take(2)
                val pairConn = setOf(unit.unitId, pair[0].link.unit.unitId, pair[1].link.unit.unitId)
                val pairShare = UnitContact.shareForPressure(pressureTravel, pair.map { it.link })
                add(Triple(pair, pairConn, pairShare))
            }
            if (chain.size > 1) {
                add(Triple(headChain, headConnected, headPressureShare))
            }
        }
        val angles = arrayOf(
            0.6427876096865393 to 0.766044443118978, // 50 deg forward-lateral
            0.0 to 1.0,                               // 90 deg pure lateral Euler pop-out
        )
        outer@ for ((targetChain, targetConnected, targetMaxShare) in subChains) {
            for ((cosA, sinMag) in angles) {
                for (sign in intArrayOf(prefSign, -prefSign)) {
                    val candLinks = targetChain.map { m ->
                        val linkSign = if ((m.link.depth and 1) == 1) sign else -sign
                        rotateDrift(drift, linkSign, cosA, sinMag)
                    }
                    val rootCandidates = if (abs(firstLat) > 0.35) {
                        arrayOf(drift, rotateDrift(drift, -sign, cosA, sinMag))
                    } else {
                        arrayOf(rotateDrift(drift, -sign, cosA, sinMag), drift)
                    }
                    for (candRoot in rootCandidates) {
                        val (bShare, bAdj) = solveSubChain(
                            targetChain, targetConnected, candRoot, candLinks, targetMaxShare,
                            minRequiredShare = targetMaxShare * 0.15,
                        )
                        if (bAdj.isNotEmpty() && bShare >= targetMaxShare * 0.15) {
                            chosenRootDrift = candRoot
                            chosenShare = bShare
                            axialAdjustments = bAdj
                            buckledApplied = true
                            break@outer
                        }
                    }
                }
            }
        }
    }
    if (!buckledApplied && useSheetPhysics && softContact == null &&
        requestedShare < pressureShare * 0.25 && unit.hardContactLimitedTicks >= 2L &&
        members.any { it.unit.moveTarget == null && !translations.movePending(it.unit.unitId) }
    ) {
        val builtAxial = buildPushChain(usePairwiseNormal = false)
        if (builtAxial != null && builtAxial.requestedShare > requestedShare + 1e-9) {
            members = builtAxial.members
            connected = builtAxial.connected
            freeShare = builtAxial.freeShare
            pinned = builtAxial.pinned
            pinnedByImmovable = builtAxial.pinnedByImmovable
            pressureShare = builtAxial.pressureShare
            requestedShare = builtAxial.requestedShare
            chain = members.map {
                translations.constrainedLink(
                    it,
                    map,
                    sameProducer = producerId != null && it.unit.productionOrigin?.producerId == producerId,
                    allowIdleYield = clearingFactoryDoorway && it.unit.ownerPlayerId == unit.ownerPlayerId,
                )
            }
            separatingBirthIds = collectSeparatingBirthIds(chain)
        }
    }
    val anyNonAxial = chain.any { it.link.pushDrift != drift }
    if (!buckledApplied) {
        val normalLinks = chain.map { it.link.pushDrift }
        val (nShare, nAdj) = solveChain(drift, normalLinks)
        if (anyNonAxial && nShare < requestedShare * 0.25) {
            val (aShare, aAdj) = solveChain(drift, List(chain.size) { drift })
            if (aShare > nShare + 1e-9) {
                chosenShare = aShare
                axialAdjustments = aAdj
            } else {
                chosenShare = nShare
                axialAdjustments = nAdj
            }
        } else {
            chosenShare = nShare
            axialAdjustments = nAdj
        }
    }

    fun moverEnd(share: Double): Position = when {
        separatingBirthIds.isNotEmpty() -> clipped
        softContact == null -> UnitContact.offsetAlong(clipped, chosenRootDrift, share)
        else -> UnitContact.offsetAlong(target, drift, -members.sumOf { it.massRatio * it.travel(share) })
    }
    val actualShare = chosenShare
    // Sliding under forward pressure can clear a grazing hull where an axial push cannot.
    val sideRelease = if (freeBlockedTurn && chain.size == 1 && pressureShare > 0.0)
        translations.slide(unit, target, clipped, origin, drift, pressureShare, chain.single(),
            unitsById, map, ground, chargeMass = true).takeIf { it.displaced.isNotEmpty() } else null
    val axialTranslation = if (axialAdjustments.isNotEmpty()) UnitContact.Translation(moverEnd(actualShare), axialAdjustments) else null
    val slideMember = pinned?.let { link -> chain.firstOrNull { it.link == link } } ?: chain.last()
    val chokedWallIdle = axialTranslation != null &&
        slideMember.link.unit.moveTarget == null && !translations.movePending(slideMember.link.unit.unitId) &&
        UnitContact.distance(unit.position, axialTranslation.position) <= 1e-6
    val chokedSlide = if (sideRelease == null && softContact == null &&
        (axialTranslation == null || chokedWallIdle) &&
        (requestedShare > 0.0 || pinned != null)
    ) {
        translations.slide(
            unit, target, clipped, origin, drift, pressureShare, slideMember,
            unitsById, map, ground, allowIdleSelfTravel = pinnedByImmovable,
        )
    } else null
    val translation = sideRelease ?: when {
        chokedSlide != null && chokedSlide.displaced.isNotEmpty() &&
            (axialTranslation == null ||
                UnitContact.distance(unit.position, chokedSlide.position) > UnitContact.distance(unit.position, axialTranslation.position) + 1e-6) ->
            chokedSlide
        axialTranslation != null -> axialTranslation
        chokedSlide != null -> chokedSlide
        else -> UnitContact.Translation(clipped)
    }
    if (translation.displaced.isEmpty()) return translation
    translations.markSettled(unit.unitId)
    val distMoved = UnitContact.distance(origin, translation.position)
    for (adjustment in translation.displaced) {
        translations.markSettled(adjustment.unit.unitId)
        translations.setPushLimit(adjustment.unit.unitId, distMoved)
    }
    return translation
}
