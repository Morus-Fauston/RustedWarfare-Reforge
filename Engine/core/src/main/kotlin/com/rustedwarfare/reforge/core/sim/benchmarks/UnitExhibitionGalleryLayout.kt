package com.rustedwarfare.reforge.core.sim.benchmarks
import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NautilusRules
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.max
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

internal data class GalleryDummyRoster(
    val land: UnitDefinition,
    val waterSurface: UnitDefinition,
    val air: UnitDefinition,
    val underwater: UnitDefinition,
)

internal class GalleryCanvasBuilder(
    val totalWidthTiles: Int,
    val totalHeightTiles: Int,
    val hallWidthTiles: Int,
    val marginTiles: Int,
    val packDefs: Map<String, UnitDefinition>,
    val keyByDef: Map<UnitDefinition, String>,
    val dummies: GalleryDummyRoster,
    val byZone: Map<UnitExhibitionGallery.Zone, List<UnitExhibitionGallery.ExhibitedRow>>,
) {
    private val cellCount = totalWidthTiles * totalHeightTiles
    val groundGids = IntArray(cellCount) { 1 }
    val landBlocked = BooleanArray(cellCount)
    val waterBlocked = BooleanArray(cellCount) { true }
    val hoverBlocked = BooleanArray(cellCount)
    val waterCells = BooleanArray(cellCount)
    val resourcePools = BooleanArray(cellCount)
    val spawns = mutableListOf<UnitSpawn>()
    val zoneSummaries = mutableListOf<UnitExhibitionGallery.ZoneSummary>()
    val colAIds = mutableListOf<String>()
    val colBIds = mutableListOf<String>()
    val colCAttackerIds = mutableListOf<String>()
    val colCTargetIds = mutableListOf<String>()
    private var spawnSeq = 0

    fun nextId(prefix: String): String {
        spawnSeq += 1
        return String.format("%s-%03d", prefix, spawnSeq)
    }

    fun setTile(col: Int, row: Int, gid: Int, isWater: Boolean = false, isWall: Boolean = false, isPool: Boolean = false) {
        if (col !in 0 until totalWidthTiles || row !in 0 until totalHeightTiles) return
        val idx = row * totalWidthTiles + col
        groundGids[idx] = gid
        when {
            isWall -> {
                landBlocked[idx] = true
                waterBlocked[idx] = true
                hoverBlocked[idx] = true
                waterCells[idx] = false
            }
            isWater -> {
                landBlocked[idx] = true
                waterBlocked[idx] = false
                hoverBlocked[idx] = false
                waterCells[idx] = true
            }
            else -> {
                landBlocked[idx] = false
                waterBlocked[idx] = true
                hoverBlocked[idx] = false
                waterCells[idx] = false
                if (isPool) resourcePools[idx] = true
            }
        }
    }

    fun paintRect(c0: Int, r0: Int, c1: Int, r1: Int, gid: Int, isWater: Boolean = false, isWall: Boolean = false) {
        for (r in r0..r1) for (c in c0..c1) setTile(c, r, gid = gid, isWater = isWater, isWall = isWall)
    }

    fun paintBordersAndDivider(centerDividerStartCol: Int, dividerTiles: Int) {
        for (r in 0 until totalHeightTiles) {
            for (c in 0 until totalWidthTiles) {
                val border = c < marginTiles - 1 || c >= totalWidthTiles - (marginTiles - 1) ||
                    r < marginTiles - 1 || r >= totalHeightTiles - (marginTiles - 1)
                val midWall = c in centerDividerStartCol until (centerDividerStartCol + dividerTiles)
                if (border || midWall) {
                    setTile(c, r, gid = 5, isWall = true)
                }
            }
        }
    }

    fun layoutHall(zones: List<UnitExhibitionGallery.Zone>, hallStartCol: Int) {
        var cursorRow = marginTiles + 1
        val hallEndCol = hallStartCol + hallWidthTiles - 1
        val hallBaseX = hallStartCol * 20.0

        for (zone in zones) {
            val rows = byZone.getValue(zone)
            if (rows.isEmpty()) continue
            val zoneStartRow = cursorRow
            paintRect(hallStartCol, cursorRow, hallEndCol, cursorRow, gid = 2)
            cursorRow += 2

            val regularRows = rows.filter { !it.pedestalOnly }
            val pedestalRows = rows.filter { it.pedestalOnly }

            for (row in regularRows) {
                val hTiles = rowHeightTiles(row)
                layoutRegularRow(row, hallStartCol, hallEndCol, hallBaseX, cursorRow, hTiles)
                cursorRow += hTiles
            }

            if (pedestalRows.isNotEmpty()) {
                val gridRows = ceil(pedestalRows.size / 6.0).toInt()
                val startR = cursorRow
                val endR = cursorRow + gridRows * 4 + 1
                paintRect(hallStartCol, startR, hallEndCol, endR, gid = 2, isWater = false)
                pedestalRows.forEachIndexed { idx, pRow ->
                    val gx = idx % 6
                    val gy = idx / 6
                    val px = hallBaseX + 110.0 + gx * 120.0
                    val py = (startR + 2 + gy * 4) * 20.0
                    val pid = nextId("gal-ped-${pRow.typeKey}")
                    spawns += UnitSpawn(
                        unitId = pid, ownerPlayerId = "p1", typeId = pRow.typeKey,
                        position = Position(px, py), heading = 90.0,
                        exhibitionPedestal = true, pacifistShowcase = true,
                        exhibitionHoldPosition = true, exhibitionKeepAlive = true,
                    )
                    colAIds += pid
                }
                cursorRow = endR + 1
            }

            paintRect(hallStartCol, cursorRow, hallEndCol, cursorRow, gid = 2)
            val zoneEndRow = cursorRow
            cursorRow += 2

            zoneSummaries += UnitExhibitionGallery.ZoneSummary(
                zone = zone,
                minX = hallBaseX,
                maxX = (hallEndCol + 1) * 20.0,
                minY = zoneStartRow * 20.0,
                maxY = (zoneEndRow + 1) * 20.0,
                unitTypeIds = rows.map { it.typeKey }.distinct(),
            )
        }
    }

    private fun layoutRegularRow(
        row: UnitExhibitionGallery.ExhibitedRow,
        hallStartCol: Int,
        hallEndCol: Int,
        hallBaseX: Double,
        rowStartTile: Int,
        hTiles: Int,
    ) {
        val def = row.definition
        val rowEndTile = rowStartTile + hTiles - 1
        val centerY = ((rowStartTile + rowEndTile + 1) * 0.5) * 20.0
        val waterUnit = def.movement.type == MovementType.WATER ||
            def.foundationMovementType == MovementType.WATER ||
            def.production?.exitProfile == FactoryExitProfile.NATIVE_SEA ||
            def.fixedUnderwaterTarget != null ||
            SubmarineMotion.isSubmersible(def) ||
            def.transport == TransportProfile.NATIVE_HOVERCRAFT ||
            (def.transport == TransportProfile.NAUTILUS_SUBMERGED && def.movement.type != MovementType.OVER_CLIFF_WATER)
        if (waterUnit) {
            paintRect(hallStartCol, rowStartTile, hallEndCol, rowEndTile, gid = 4, isWater = true)
        } else {
            paintRect(hallStartCol, rowStartTile, hallEndCol, rowEndTile, gid = 1, isWater = false)
            paintRect(hallStartCol + 12, rowStartTile, hallStartCol + 12, rowEndTile, gid = 2)
            paintRect(hallStartCol + 34, rowStartTile, hallStartCol + 34, rowEndTile, gid = 2)
            if (def.amphibiousJet != null) {
                paintRect(hallStartCol + 7, rowStartTile + 1, hallStartCol + 11, rowEndTile - 1, gid = 4, isWater = true)
            }
        }
        val tag = if (row.suffix.isEmpty()) row.typeKey else "${row.typeKey}_${row.suffix}"
        spawnColumnA(row, def, tag, hallBaseX, centerY)
        spawnColumnB(row, def, tag, hallBaseX, centerY)
        spawnColumnC(row, def, tag, hallStartCol, hallEndCol, hallBaseX, rowStartTile, rowEndTile, hTiles, centerY, waterUnit)
    }

    private fun spawnColumnA(
        row: UnitExhibitionGallery.ExhibitedRow,
        def: UnitDefinition,
        tag: String,
        hallBaseX: Double,
        centerY: Double,
    ) {
        if (def.building != null) {
            val snapped = ConstructionPlacement.snap(Position(hallBaseX + 140.0, centerY), def.building.anchor)
            if (def.building.requiresResourcePool) {
                setTile(MapBounds.cell(snapped.x, 20, totalWidthTiles), MapBounds.cell(snapped.y, 20, totalHeightTiles), gid = 6, isPool = true)
            }
            val idA = nextId("gal-a-$tag")
            spawns += UnitSpawn(idA, "p1", row.typeKey, snapped, 90.0, pacifistShowcase = true, exhibitionKeepAlive = true)
            colAIds += idA
        } else if (SubmarineMotion.isSubmersible(def)) {
            val idSurf = nextId("gal-a-surf-$tag")
            spawns += UnitSpawn(idSurf, "p1", row.typeKey, Position(hallBaseX + 95.0, centerY), 90.0,
                initialSubmarineSurfaced = true, pacifistShowcase = true, exhibitionHoldPosition = true, exhibitionKeepAlive = true)
            colAIds += idSurf
            val idSub = nextId("gal-a-sub-$tag")
            spawns += UnitSpawn(idSub, "p1", row.typeKey, Position(hallBaseX + 185.0, centerY), 90.0,
                initialSubmarineSurfaced = false, pacifistShowcase = true, exhibitionHoldPosition = true, exhibitionKeepAlive = true)
            colAIds += idSub
        } else if (def.amphibiousJet != null) {
            val idAir = nextId("gal-a-air-$tag")
            spawns += UnitSpawn(idAir, "p1", row.typeKey, Position(hallBaseX + 90.0, centerY), 90.0,
                initialSubmarineSurfaced = true, pacifistShowcase = true, exhibitionHoldPosition = true, exhibitionKeepAlive = true)
            colAIds += idAir
            val idSub = nextId("gal-a-sub-$tag")
            spawns += UnitSpawn(idSub, "p1", row.typeKey, Position(hallBaseX + 185.0, centerY), 90.0,
                initialSubmarineSurfaced = false, pacifistShowcase = true, exhibitionHoldPosition = true, exhibitionKeepAlive = true)
            colAIds += idSub
        } else {
            val isSubmergedNautilus = NautilusRules.supports(def) && def.movement.type == MovementType.WATER &&
                def.transport == TransportProfile.NAUTILUS_SUBMERGED && def.customActions?.actions?.any {
                    it.name.contains("surface", ignoreCase = true)
                } == true
            val idA = nextId("gal-a-$tag")
            spawns += UnitSpawn(
                idA, "p1", row.typeKey, Position(hallBaseX + 130.0, centerY), 90.0,
                initialSubmarineSurfaced = if (isSubmergedNautilus) false else null,
                initialAttachmentOverrides = row.attachmentOverrides,
                pacifistShowcase = true, exhibitionHoldPosition = true, exhibitionKeepAlive = true,
            )
            colAIds += idA
        }
    }

    private fun spawnColumnB(
        row: UnitExhibitionGallery.ExhibitedRow,
        def: UnitDefinition,
        tag: String,
        hallBaseX: Double,
        centerY: Double,
    ) {
        val isPatrollable = def.building == null &&
            def.movement.type != MovementType.NONE &&
            def.movement.moveSpeed > 0.0 &&
            def.fixedUnderwaterTarget == null
        if (!isPatrollable) return
        val wpLeft = Position(hallBaseX + 330.0, centerY)
        val wpRight = Position(hallBaseX + 590.0, centerY)
        val idB = nextId("gal-b-$tag")
        spawns += UnitSpawn(
            unitId = idB, ownerPlayerId = "p1", typeId = row.typeKey, position = wpLeft, heading = 90.0,
            initialPatrolWaypoints = listOf(wpRight, wpLeft),
            initialAttachmentOverrides = row.attachmentOverrides,
            pacifistShowcase = true, exhibitionKeepAlive = true,
        )
        colBIds += idB
    }

    private fun spawnColumnC(
        row: UnitExhibitionGallery.ExhibitedRow,
        def: UnitDefinition,
        tag: String,
        hallStartCol: Int,
        hallEndCol: Int,
        hallBaseX: Double,
        rowStartTile: Int,
        rowEndTile: Int,
        hTiles: Int,
        centerY: Double,
        waterUnit: Boolean,
    ) {
        val effectiveCombatDef = if (row.attachmentOverrides.isNotEmpty()) {
            row.attachmentOverrides.values.mapNotNull { packDefs[it] }.firstOrNull { UnitExhibitionGallery.hasShootableWeapon(it) }
        } else {
            def.takeIf { UnitExhibitionGallery.hasShootableWeapon(it) }
        } ?: return
        if (dummies.land.maximumHealth == null) return
        val domain = UnitExhibitionGallery.chooseTargetDomain(effectiveCombatDef, waterUnit)
        val dummyDef = when (domain) {
            UnitExhibitionGallery.TargetDomain.AIR -> dummies.air
            UnitExhibitionGallery.TargetDomain.UNDERWATER -> dummies.underwater
            UnitExhibitionGallery.TargetDomain.WATER_SURFACE -> dummies.waterSurface
            UnitExhibitionGallery.TargetDomain.LAND -> dummies.land
        }
        val minR = UnitExhibitionGallery.effectiveMinRange(effectiveCombatDef, domain)
        val maxR = UnitExhibitionGallery.effectiveMaxRange(effectiveCombatDef, domain)
        val shooterX = hallBaseX + 780.0
        val lo = (minR + 48.0).coerceAtMost((maxR - 12.0).coerceAtLeast(24.0)).coerceAtLeast(24.0)
        val hi = maxOf(lo, minOf((maxR - 16.0).coerceAtLeast(lo), 380.0))
        val engageDist = ((minR + maxR) * 0.55).coerceIn(lo, hi)
        val targetX = (shooterX + engageDist).coerceAtMost(hallBaseX + hallWidthTiles * 20.0 - 70.0)
        val targetOffsetY = if (UnitExhibitionGallery.canRotateTurretFreely(effectiveCombatDef) && hTiles >= 6) -16.0 else 0.0
        val targetPos = Position(targetX, centerY + targetOffsetY)

        val tCol = MapBounds.cell(targetPos.x, 20, totalWidthTiles)
        val tRow = MapBounds.cell(targetPos.y, 20, totalHeightTiles)
        if (domain == UnitExhibitionGallery.TargetDomain.WATER_SURFACE || domain == UnitExhibitionGallery.TargetDomain.UNDERWATER) {
            paintRect((tCol - 2).coerceAtLeast(hallStartCol + 36), (tRow - 1).coerceAtLeast(rowStartTile),
                (tCol + 2).coerceAtMost(hallEndCol), (tRow + 1).coerceAtMost(rowEndTile), gid = 4, isWater = true)
        } else if (domain == UnitExhibitionGallery.TargetDomain.LAND && waterUnit) {
            paintRect((tCol - 2).coerceAtLeast(hallStartCol + 36), (tRow - 1).coerceAtLeast(rowStartTile),
                (tCol + 2).coerceAtMost(hallEndCol), (tRow + 1).coerceAtMost(rowEndTile), gid = 2, isWater = false)
        }

        val targetId = nextId("gal-target-$tag")
        val dummyTypeKey = keyByDef[dummyDef] ?: dummyDef.id
        spawns += UnitSpawn(
            unitId = targetId, ownerPlayerId = "p2", typeId = dummyTypeKey, position = targetPos, heading = 270.0,
            height = if (dummyDef.fixedUnderwaterTarget != null) dummyDef.fixedUnderwaterTarget.height else 0.0,
            initialSubmarineSurfaced = when {
                domain == UnitExhibitionGallery.TargetDomain.UNDERWATER && dummyDef.fixedUnderwaterTarget == null -> false
                domain == UnitExhibitionGallery.TargetDomain.WATER_SURFACE && SubmarineMotion.isSubmersible(dummyDef) -> true
                else -> null
            },
            immortalTarget = true, pacifistShowcase = true, exhibitionHoldPosition = true, exhibitionKeepAlive = true,
        )
        colCTargetIds += targetId

        val isBomber = def.attackMovement == AttackMovementProfile.BOMBER
        val shooterPos = if (def.building != null) {
            val snappedShooter = ConstructionPlacement.snap(Position(shooterX, centerY), def.building.anchor)
            if (def.building.requiresResourcePool) {
                setTile(MapBounds.cell(snappedShooter.x, 20, totalWidthTiles), MapBounds.cell(snappedShooter.y, 20, totalHeightTiles), gid = 6, isPool = true)
            }
            snappedShooter
        } else {
            Position(shooterX, centerY)
        }
        val shooterId = nextId("gal-c-$tag")
        spawns += UnitSpawn(
            unitId = shooterId, ownerPlayerId = "p1", typeId = row.typeKey, position = shooterPos, heading = 90.0,
            initialAttackTargetId = targetId, initialAttachmentOverrides = row.attachmentOverrides,
            exhibitionHoldPosition = !isBomber && def.building == null, exhibitionKeepAlive = true,
        )
        colCAttackerIds += shooterId
    }

    companion object {
        fun selectDummyRoster(standalone: List<UnitDefinition>): GalleryDummyRoster {
            val landDummyDef = standalone
                .filter {
                    it.building == null && it.attachmentLayout == null &&
                        it.movement.type in setOf(MovementType.LAND, MovementType.HOVER) &&
                        it.maximumHealth != null && it.fixedUnderwaterTarget == null &&
                        !SubmarineMotion.isSubmersible(it) && it.amphibiousJet == null
                }
                .minByOrNull { kotlin.math.abs(it.radius - 12.0) }
                ?: standalone.firstOrNull { it.maximumHealth != null }
                ?: standalone.first()

            val waterSurfaceDummyDef = standalone
                .filter {
                    it.building == null && it.movement.type == MovementType.WATER &&
                        it.maximumHealth != null && it.fixedUnderwaterTarget == null &&
                        !SubmarineMotion.isSubmersible(it)
                }
                .minByOrNull { kotlin.math.abs(it.radius - 15.0) }
                ?: standalone.firstOrNull {
                    it.building == null && it.movement.type == MovementType.HOVER && it.maximumHealth != null
                }
                ?: landDummyDef

            val airDummyDef = standalone
                .filter {
                    it.building == null && it.movement.type == MovementType.AIR &&
                        it.maximumHealth != null && it.amphibiousJet == null &&
                        it.attackMovement != AttackMovementProfile.BOMBER
                }
                .minByOrNull { kotlin.math.abs(it.radius - 12.0) }
                ?: standalone.firstOrNull { it.movement.type == MovementType.AIR && it.maximumHealth != null }
                ?: landDummyDef

            val underwaterDummyDef = standalone
                .firstOrNull { it.fixedUnderwaterTarget != null && it.maximumHealth != null }
                ?: standalone.firstOrNull { SubmarineMotion.isSubmersible(it) && it.maximumHealth != null }
                ?: waterSurfaceDummyDef

            return GalleryDummyRoster(landDummyDef, waterSurfaceDummyDef, airDummyDef, underwaterDummyDef)
        }

        fun rowHeightTiles(row: UnitExhibitionGallery.ExhibitedRow): Int {
            if (row.pedestalOnly) return 3
            val def = row.definition
            val boundR = max(def.radius, def.movementCollision.boundingRadius)
            val footprintPx = def.building?.footprint?.let { (it.bottom - it.top + 3) * 20.0 } ?: 0.0
            val turnRadiusPx = if (!def.movement.canTurnInPlace && def.movement.moveSpeed > 0.0 && def.movement.maxTurnSpeed > 0.0) {
                def.movement.moveSpeed / (def.movement.maxTurnSpeed * PI / 180.0)
            } else 0.0
            val neededPx = maxOf(footprintPx, boundR * 2.8 + 56.0, turnRadiusPx * 2.2 + boundR * 2.0 + 44.0)
            return ceil(neededPx / 20.0).toInt().coerceAtLeast(6)
        }

        fun hallHeightTiles(
            zones: List<UnitExhibitionGallery.Zone>,
            byZone: Map<UnitExhibitionGallery.Zone, List<UnitExhibitionGallery.ExhibitedRow>>,
            marginTiles: Int,
        ): Int {
            var tiles = marginTiles + 2
            for (z in zones) {
                val rows = byZone.getValue(z)
                if (rows.isEmpty()) continue
                val regularRows = rows.filter { !it.pedestalOnly }
                val pedestals = rows.filter { it.pedestalOnly }
                tiles += 2
                for (r in regularRows) tiles += rowHeightTiles(r)
                if (pedestals.isNotEmpty()) {
                    tiles += ceil(pedestals.size / 6.0).toInt() * 4 + 2
                }
                tiles += 2
            }
            return tiles + marginTiles
        }
    }
}
