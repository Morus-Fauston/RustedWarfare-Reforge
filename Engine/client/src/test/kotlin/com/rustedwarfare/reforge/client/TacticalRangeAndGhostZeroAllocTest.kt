package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.Position
import java.nio.file.Paths
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.render.*

class TacticalRangeAndGhostZeroAllocTest {
    @Test
    fun `clippedCircleSegmentsInto matches clippedCircleSegments for solid, dashed, and clipped circles`() {
        val cases = listOf(
            // Fully inside minimap box, solid
            Triple(120f, 120f, 45f) to Pair(64, false),
            // Clipped against bottom-left corner, solid
            Triple(18f, 22f, 50f) to Pair(96, false),
            // Clipped against top-right corner, dashed
            Triple(225f, 230f, 60f) to Pair(80, true),
            // Degenerate zero-radius circle
            Triple(120f, 120f, 0f) to Pair(64, false),
        )
        val scratch = FloatArray(144 * 4)
        for ((geom, opts) in cases) {
            val (cx, cy, radiusPx) = geom
            val (segments, dashed) = opts
            val expected = TacticalRangeClassifier.clippedCircleSegments(
                cx = cx,
                cy = cy,
                radiusPx = radiusPx,
                minX = 10f,
                minY = 10f,
                maxX = 240f,
                maxY = 240f,
                segments = segments,
                dashed = dashed,
            )
            val written = TacticalRangeClassifier.clippedCircleSegmentsInto(
                cx = cx,
                cy = cy,
                radiusPx = radiusPx,
                minX = 10f,
                minY = 10f,
                maxX = 240f,
                maxY = 240f,
                outCoords = scratch,
                segments = segments,
                dashed = dashed,
            )
            assertEquals(expected.size, written, "Float count mismatch for ($cx,$cy,r=$radiusPx,dashed=$dashed)")
            assertEquals(0, written % 4, "Written float count must be a multiple of 4")
            for (i in 0 until written) {
                assertTrue(abs(expected[i] - scratch[i]) < 1e-4f, "Coordinate mismatch at index $i")
            }
        }
    }

    @Test
    fun `classifyRings caches standard definition rings and preserves custom repair override`() {
        val dummyPath = Paths.get("dummy.png")
        val projectile = ProjectileProfile(directDamage = 10.0, life = 60.0, speed = 4.0)
        val weapon = NamedWeaponDefinition(
            name = "1",
            projectileName = "1",
            projectile = projectile,
            mount = TurretMount(0.0, 0.0),
            shootDelay = 30.0,
            turretSize = 4.0,
            turnSpeed = 4.0,
            turnAcceleration = 0.5,
            imagePath = null,
            imageScale = 1.0,
            canAttackLandUnits = true,
            canAttackFlyingUnits = true,
            canAttackUnderwaterUnits = false,
            canShoot = true,
        )
        val def = UnitDefinition(
            id = "test_aa_tank",
            className = "CustomUnitMetadata",
            radius = 12.0,
            displayRadius = 12.0,
            totalFrames = 1,
            imagePath = dummyPath,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.LAND, 1.0, 0.1, 0.1, 3.0, 0.2, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            combat = CombatProfile(
                maxHp = 200.0,
                attackRange = 180.0,
                shootDelay = 30.0,
                turretSize = 4.0,
                turretTurnSpeed = 4.0,
                turretTurnAcceleration = 0.5,
                projectile = projectile,
                turretImagePath = null,
                deadImagePath = null,
                turretImageScale = 1.0,
                namedWeapons = WeaponCatalog(listOf(weapon)),
            ),
        )
        val first = TacticalRangeClassifier.classifyRings(def)
        val second = TacticalRangeClassifier.classifyRings(def)
        assertSame(first, second, "Standard classifyRings calls should reuse cached ring list")
        assertTrue(first.isNotEmpty(), "Expected classified combat ring")

        val unarmedRepairDef = UnitDefinition(
            id = "test_repair_bay",
            className = "CustomUnitMetadata",
            radius = 20.0,
            displayRadius = 20.0,
            totalFrames = 1,
            imagePath = dummyPath,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 10,
            building = BuildingProfile(BuildingFootprint(-1, -1, 1, 1)),
        )
        val baseUnarmed = TacticalRangeClassifier.classifyRings(unarmedRepairDef)
        assertSame(baseUnarmed, TacticalRangeClassifier.classifyRings(unarmedRepairDef), "Unarmed def rings should cache")
        assertTrue(baseUnarmed.isEmpty(), "Unarmed building without repairRangeWorld should have no rings")

        val withRepair = TacticalRangeClassifier.classifyRings(unarmedRepairDef, repairRangeWorld = 240.0)
        assertEquals(1, withRepair.size, "Custom repairRangeWorld should emit repair support ring without mutating cache")
        assertEquals(SemanticRangeKind.REPAIR_SUPPORT, withRepair.single().kind)
        assertEquals(240.0, withRepair.single().maxRadiusWorld)
        assertTrue(TacticalRangeClassifier.classifyRings(unarmedRepairDef).isEmpty(), "Cache must stay unpolluted")
    }

    @Test
    fun `BuildingGhostProjection projectLayersInto matches projectLayers and clears scratch cleanly across calls`() {
        val projection = MapProjection(
            1000.0,
            1000.0,
            MapArea(0.0, 0.0, 1000.0, 1000.0),
            fillViewport = false,
        )
        val dummyPath = Paths.get("body.png")
        val factoryAppearance = UnitAppearance(
            displayRadius = 30.0,
            imagePath = dummyPath,
            imageScale = 1.0,
            totalFrames = 1,
            backImagePath = dummyPath,
        )
        val turretAppearance = UnitAppearance(
            displayRadius = 16.0,
            imagePath = dummyPath,
            imageScale = 1.0,
            totalFrames = 1,
            turretImagePath = dummyPath,
            turretMount = TurretMount(localX = 0.0, localY = 6.0),
        )
        val expectedFactory = BuildingGhostProjection.projectLayers(
            definition = factoryAppearance,
            worldPos = Position(200.0, 300.0),
            projection = projection,
        ) { slot, _ ->
            when (slot) {
                UnitImageSlot.BACK, UnitImageSlot.BODY -> 50 to 74
                else -> null
            }
        }
        val expectedTurret = BuildingGhostProjection.projectLayers(
            definition = turretAppearance,
            worldPos = Position(450.0, 260.0),
            projection = projection,
        ) { slot, _ ->
            when (slot) {
                UnitImageSlot.BODY -> 32 to 32
                UnitImageSlot.TURRET -> 24 to 24
                else -> null
            }
        }

        val sharedOut = ArrayList<BuildingGhostProjection.ProjectedGhostLayer>(5)
        val sizeScratch = IntArray(2)
        BuildingGhostProjection.projectLayersInto(
            definition = factoryAppearance,
            worldPos = Position(200.0, 300.0),
            projection = projection,
            out = sharedOut,
            sizeScratch = sizeScratch,
        ) { slot, _, outSize ->
            if (slot == UnitImageSlot.BACK || slot == UnitImageSlot.BODY) {
                outSize[0] = 50
                outSize[1] = 74
                true
            } else false
        }
        assertEquals(expectedFactory, sharedOut, "First projectLayersInto call must match projectLayers")

        // Reuse the exact same scratch list & IntArray on a second building without stale leakage
        BuildingGhostProjection.projectLayersInto(
            definition = turretAppearance,
            worldPos = Position(450.0, 260.0),
            projection = projection,
            out = sharedOut,
            sizeScratch = sizeScratch,
        ) { slot, _, outSize ->
            when (slot) {
                UnitImageSlot.BODY -> { outSize[0] = 32; outSize[1] = 32; true }
                UnitImageSlot.TURRET -> { outSize[0] = 24; outSize[1] = 24; true }
                else -> false
            }
        }
        assertEquals(expectedTurret, sharedOut, "Reused scratch buffer must match second building with zero cross-call leakage")
    }
}
