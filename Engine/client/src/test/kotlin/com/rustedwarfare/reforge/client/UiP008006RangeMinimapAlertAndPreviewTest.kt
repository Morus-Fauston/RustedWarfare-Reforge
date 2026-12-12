package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.badlogic.gdx.utils.viewport.Viewport
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.content.NuclearSiloProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.ConstructionPlacement
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MovementState
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class UiP008006RangeMinimapAlertAndPreviewTest {

    private fun cloneDefWithCapabilities(
        template: UnitDefinition,
        customId: String,
        building: Boolean = template.building != null,
        sightTiles: Int = template.fogOfWarSightRange,
        attackRange: Double? = null,
        airOnly: Boolean = false,
        seaOnly: Boolean = false,
        nuclearKind: NuclearSiloKind? = null,
        buildingTemplate: UnitDefinition? = null,
    ): UnitDefinition {
        val baseCombat = template.combat
        val combat = when {
            attackRange == null -> null
            baseCombat != null -> baseCombat.copy(attackRange = attackRange, namedWeapons = null)
            else -> fail("Template ${template.id} has no combat profile")
        }
        return UnitDefinition(
            id = customId,
            className = template.className,
            radius = template.radius,
            displayRadius = template.displayRadius,
            totalFrames = template.totalFrames,
            imagePath = template.imagePath,
            imageScale = template.imageScale,
            movement = template.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = sightTiles,
            combat = combat,
            building = if (building) (buildingTemplate?.building ?: template.building) else null,
            nuclearSilo = nuclearKind?.let { NuclearSiloProfile(Path.of("a1.png"), Path.of("a2.png"), it) },
            authoredAirCombat = airOnly,
            authoredWaterCombat = seaOnly,
        )
    }

    @Test
    fun `semantic range classifier distinguishes ground air sea recon and projects strategic buildings with zero id hardcoding`() {
        val pack = when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> fail("Failed to load core pack: ${loaded.error}")
        }
        val defs = pack.units

        // 1. Built-in content pack capability introspection (zero unit ID hardcoding!)
        val aaOnlyBld = defs.values.firstOrNull { d ->
            d.building != null && d.canAttackUnits && d.canAttackFlyingUnits && !d.canAttackLandUnits && !d.canAttackUnderwaterUnits
        }
        if (aaOnlyBld != null) {
            val aaRings = TacticalRangeClassifier.classifyRings(aaOnlyBld, tileWidth = 20, isPlacementPreview = true)
            assertTrue(aaRings.any { it.kind == SemanticRangeKind.AIR_ONLY }, "Pure AA building ${aaOnlyBld.id} must classify as AIR_ONLY")
        }

        val groundTurret = defs.values.firstOrNull { d ->
            d.building != null && d.combat != null && d.canAttackUnits && d.canAttackLandUnits && d.effectiveMaxAttackRange in 120.0..350.0
        }
        assertNotNull(groundTurret, "Expected a short-range ground turret in core pack")
        val turretRings = TacticalRangeClassifier.classifyRings(groundTurret, tileWidth = 20, isPlacementPreview = true)
        assertTrue(turretRings.any { it.kind == SemanticRangeKind.GROUND_GENERAL })
        assertTrue(
            TacticalRangeClassifier.strategicMinimapProjections(groundTurret, Position(500.0, 500.0)).isEmpty(),
            "Short-range turret ${groundTurret.id} (${groundTurret.effectiveMaxAttackRange}) must NOT project onto minimap",
        )

        // 2. Ordinary mobile combat unit MUST NEVER emit a recon sight ring (anti-clutter)
        val mobileTemplate = defs.values.first { it.building == null && it.combat != null }
        val mobileTank = cloneDefWithCapabilities(
            template = mobileTemplate,
            customId = "custom_mod_tank_x9",
            building = false,
            sightTiles = 26,
            attackRange = 220.0,
        )
        val mobileRings = TacticalRangeClassifier.classifyRings(mobileTank, tileWidth = 20, isPlacementPreview = false)
        assertTrue(mobileRings.none { it.kind == SemanticRangeKind.SIGHT_RECON }, "Ordinary mobile unit must never draw recon sight ring")
        assertTrue(TacticalRangeClassifier.strategicMinimapProjections(mobileTank, Position(200.0, 200.0)).isEmpty())

        // 3. Synthetic custom-mod IDs prove zero ID hardcoding for strategic artillery, radar, and nuclear silos
        val modRadar = cloneDefWithCapabilities(
            template = groundTurret,
            customId = "totally_custom_mod_dish_77",
            building = true,
            sightTiles = 25,
            attackRange = null,
        )
        val radarRings = TacticalRangeClassifier.classifyRings(modRadar, tileWidth = 20, isPlacementPreview = true)
        assertEquals(listOf(SemanticRangeKind.SIGHT_RECON), radarRings.map { it.kind })
        assertTrue(radarRings.single().dashed, "Recon sight ring must be dashed")
        val radarProj = TacticalRangeClassifier.strategicMinimapProjections(modRadar, Position(600.0, 600.0), tileWidth = 20)
        assertEquals(1, radarProj.size)
        assertEquals(SemanticRangeKind.SIGHT_RECON, radarProj.single().kind)
        assertEquals(500.0, radarProj.single().radiusWorld)

        val modArtillery = cloneDefWithCapabilities(
            template = groundTurret,
            customId = "totally_custom_mod_railgun_88",
            building = true,
            sightTiles = 14,
            attackRange = 640.0,
        )
        val artProj = TacticalRangeClassifier.strategicMinimapProjections(modArtillery, Position(400.0, 400.0), tileWidth = 20)
        assertEquals(1, artProj.size)
        assertEquals(SemanticRangeKind.GROUND_GENERAL, artProj.single().kind)
        assertEquals(640.0, artProj.single().radiusWorld)

        val modAntiNuke = cloneDefWithCapabilities(
            template = groundTurret,
            customId = "totally_custom_mod_interceptor_99",
            building = true,
            sightTiles = 16,
            attackRange = null,
            nuclearKind = NuclearSiloKind.INTERCEPTOR,
        )
        val antiProj = TacticalRangeClassifier.strategicMinimapProjections(modAntiNuke, Position(400.0, 400.0), tileWidth = 20)
        assertEquals(1, antiProj.size)
        assertEquals(SemanticRangeKind.AIR_ONLY, antiProj.single().kind)
        assertEquals(1600.0, antiProj.single().radiusWorld)

        // 3b. Fallback (namedWeapons == null) pure air-only & pure sea/ASW-only classification + built-in sea/ASW check
        val modAirFallback = cloneDefWithCapabilities(
            template = groundTurret,
            customId = "totally_custom_mod_sam_fallback",
            building = true,
            sightTiles = 14,
            attackRange = 360.0,
            airOnly = true,
            seaOnly = false,
        )
        assertEquals(
            listOf(SemanticRangeKind.AIR_ONLY),
            TacticalRangeClassifier.classifyRings(modAirFallback, tileWidth = 20, isPlacementPreview = true).map { it.kind },
            "Fallback (namedWeapons == null) air-only unit must classify as AIR_ONLY, not GROUND_GENERAL",
        )
        val modSeaFallback = cloneDefWithCapabilities(
            template = groundTurret,
            customId = "totally_custom_mod_asw_torpedo",
            building = true,
            sightTiles = 14,
            attackRange = 460.0,
            airOnly = false,
            seaOnly = true,
        )
        assertEquals(
            listOf(SemanticRangeKind.SEA_ASW_ONLY),
            TacticalRangeClassifier.classifyRings(modSeaFallback, tileWidth = 20, isPlacementPreview = true).map { it.kind },
            "Fallback (namedWeapons == null) sea/ASW-only unit must classify as SEA_ASW_ONLY",
        )
        val seaProj = TacticalRangeClassifier.strategicMinimapProjections(modSeaFallback, Position(300.0, 300.0), tileWidth = 20)
        assertEquals(1, seaProj.size)
        assertEquals(SemanticRangeKind.SEA_ASW_ONLY, seaProj.single().kind)

        // 3c. Built-in namedWeapons pure sea/ASW unit (if present in pack) also classifies as SEA_ASW_ONLY
        val seaOnlyPackUnit = defs.values.firstOrNull { d ->
            d.canAttackUnits && d.canAttackUnderwaterUnits && !d.canAttackLandUnits && !d.canAttackFlyingUnits
        }
        if (seaOnlyPackUnit != null) {
            val seaRings = TacticalRangeClassifier.classifyRings(seaOnlyPackUnit, tileWidth = 20)
            assertTrue(seaRings.any { it.kind == SemanticRangeKind.SEA_ASW_ONLY }, "Built-in pure sea unit ${seaOnlyPackUnit.id} must classify as SEA_ASW_ONLY")
        }

        // 3d. Multi-select range circle cap strictly preserves MAX_MULTI_SELECT_RANGE_CIRCLES limit
        val sampleUnits = (1..10).map { idx ->
            UnitObservation(
                unitId = "u-$idx",
                ownerPlayerId = "p1",
                typeId = groundTurret.id,
                position = Position(100.0 * idx, 100.0),
                heading = 0.0,
                speed = 0.0,
                angularVelocity = 0.0,
                moveTarget = null,
                pathPoints = emptyList(),
                movementState = MovementState.IDLE,
                health = 100.0,
                maxHealth = 100.0,
                alive = true,
            )
        }
        assertEquals(
            BattlefieldOverlayRenderer.MAX_MULTI_SELECT_RANGE_CIRCLES,
            BattlefieldTacticalOverlayRenderer.filterRangeCircleUnits(
                sampleUnits.take(BattlefieldOverlayRenderer.MAX_MULTI_SELECT_RANGE_CIRCLES),
                primaryUnitId = "u-2",
            ).size,
        )
        val capped = BattlefieldTacticalOverlayRenderer.filterRangeCircleUnits(sampleUnits, primaryUnitId = "u-4")
        assertEquals(listOf("u-4"), capped.map { it.unitId }, "Selection above multi-select cap must collapse to primary unit only")

        // 4. Liang-Barsky circle clipping strictly confines every vertex inside minimap viewport
        val segs = TacticalRangeClassifier.clippedCircleSegments(
            cx = 10f, cy = 10f, radiusPx = 80f,
            minX = 0f, minY = 0f, maxX = 100f, maxY = 100f,
            segments = 72,
        )
        assertTrue(segs.isNotEmpty())
        var i = 0
        while (i + 3 < segs.size) {
            assertTrue(segs[i] in -0.01f..100.01f)
            assertTrue(segs[i + 1] in -0.01f..100.01f)
            assertTrue(segs[i + 2] in -0.01f..100.01f)
            assertTrue(segs[i + 3] in -0.01f..100.01f)
            i += 4
        }
    }

    @Test
    fun `minimap color mode persists round trip resolves friend-foe colors and toggles cleanly`() {
        val tempDir = Files.createTempDirectory("rwre-ui-p008-006-minimap-")
        try {
            val file = tempDir.resolve("settings.json")
            val store = UserSettingsStore(file)
            assertEquals(MinimapColorMode.FACTION, store.effective.minimapColorMode)
            assertEquals(MinimapColorMode.FRIEND_FOE, MinimapColorMode.FACTION.toggled())
            assertEquals(MinimapColorMode.FACTION, MinimapColorMode.FRIEND_FOE.toggled())

            store.update { it.copy(minimapColorMode = MinimapColorMode.FRIEND_FOE) }
            assertEquals(MinimapColorMode.FRIEND_FOE, UserSettingsStore(file).effective.minimapColorMode)

            val legacyJson = UserSettingsStore.serializeJson(UserSettings())
                .replace(Regex("""\s*"minimapColorMode"\s*:\s*"[^"]*",?"""), "")
            assertEquals(MinimapColorMode.FACTION, UserSettingsStore.parseJson(legacyJson.toByteArray(Charsets.UTF_8)).minimapColorMode)

            // Color resolution: faction mode keeps factionRgb; friend-foe maps self/ally/enemy/neutral
            assertEquals(0x112233, MinimapRenderer.resolveUnitDotRgb("p2", "p1", false, MinimapColorMode.FACTION, 0x112233))
            assertEquals(MinimapRenderer.FRIEND_FOE_SELF_RGB, MinimapRenderer.resolveUnitDotRgb("p1", "p1", true, MinimapColorMode.FRIEND_FOE, 0x112233))
            assertEquals(MinimapRenderer.FRIEND_FOE_ALLY_RGB, MinimapRenderer.resolveUnitDotRgb("p3", "p1", true, MinimapColorMode.FRIEND_FOE, 0x112233))
            assertEquals(MinimapRenderer.FRIEND_FOE_ENEMY_RGB, MinimapRenderer.resolveUnitDotRgb("p2", "p1", false, MinimapColorMode.FRIEND_FOE, 0x112233))
            assertEquals(MinimapRenderer.FRIEND_FOE_NEUTRAL_RGB, MinimapRenderer.resolveUnitDotRgb("neutral", "p1", false, MinimapColorMode.FRIEND_FOE, 0x112233))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `message feed merges same-zone 6s damage alerts and cycles recent coordinates on Backspace`() {
        val state = MatchMessageStreamState()
        val pA = Position(200.0, 200.0)
        val pANear = Position(260.0, 220.0) // dist ~63.2 <= 6*20 (120)
        val pB = Position(900.0, 300.0) // distant zone
        val pC = Position(1500.0, 900.0)

        state.pushEntry(1L, "基地遭受攻击！", MatchFeedCategory.ALERT_BASE_UNDER_ATTACK, worldJump = pA, isAlert = true)
        state.update(2.0f)
        state.pushEntry(2L, "基地遭受攻击！", MatchFeedCategory.ALERT_BASE_UNDER_ATTACK, worldJump = pANear, isAlert = true)
        assertEquals(1, state.allEntries.size, "Same-zone damage alert within 6s must merge into 1 entry")
        assertEquals(2, state.allEntries.single().mergeCount)
        assertEquals(pANear, state.allEntries.single().worldJump)

        // Distant zone creates a distinct entry
        state.update(1.0f)
        state.pushEntry(3L, "单位遭受攻击！", MatchFeedCategory.ALERT_UNIT_UNDER_ATTACK, worldJump = pB, isAlert = true)
        assertEquals(2, state.allEntries.size)

        // After > 6s cooldown expires, same zone creates a new entry
        state.update(6.5f)
        state.pushEntry(4L, "基地遭受攻击！", MatchFeedCategory.ALERT_BASE_UNDER_ATTACK, worldJump = pC, isAlert = true)
        assertEquals(3, state.allEntries.size)

        // Rapid Backspace presses cycle reverse-chronologically: pC -> pB -> pANear -> pC
        assertEquals(pC, state.nextAlertJumpPosition())
        state.update(0.4f)
        assertEquals(pB, state.nextAlertJumpPosition())
        state.update(0.4f)
        assertEquals(pANear, state.nextAlertJumpPosition())
        state.update(0.4f)
        assertEquals(pC, state.nextAlertJumpPosition())

        // After cycle window expires (> 3.5s), next Backspace resets to newest alert (pC)
        state.update(0.4f)
        assertEquals(pB, state.nextAlertJumpPosition())
        state.update(4.0f)
        assertEquals(pC, state.nextAlertJumpPosition())
    }

    @Test
    fun `alt right click prioritizes cancelling blueprints then erases stale own destroyed ruins`() {
        val pack = when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> fail("Failed to load core pack: ${loaded.error}")
        }
        val defs = pack.units
        val base = NautilusSandboxScene.scenario()
        val origMap = base.map
        val openMap = MapDefinition(
            origMap.widthTiles,
            origMap.heightTiles,
            origMap.tileWidth,
            origMap.tileHeight,
            origMap.tileSets,
            origMap.groundGids,
            BlockingGrid(origMap.widthTiles, origMap.heightTiles, BooleanArray(origMap.widthTiles * origMap.heightTiles) { false }),
        )
        val bldDef = defs.getValue("landFactory")
        val bldType = bldDef.id
        val posA = ConstructionPlacement.snap(Position(260.0, 260.0), bldDef.building?.anchor)
        val posB = ConstructionPlacement.snap(Position(360.0, 260.0), bldDef.building?.anchor)
        val attackerDef = defs.values.first { d ->
            d.building == null && d.canAttackLandUnits && d.combat != null && d.effectiveMaxAttackRange >= 120.0
        }
        val spawns = listOf(
            UnitSpawn("p1-hq", "p1", "commandCenter", ConstructionPlacement.snap(Position(120.0, 560.0), defs.getValue("commandCenter").building?.anchor), 90.0),
            UnitSpawn("p1-builder", "p1", "builder", Position(180.0, 520.0), 0.0),
            UnitSpawn("p1-tank", "p1", attackerDef.id, Position(200.0, 440.0), 0.0),
            UnitSpawn("p1-bld-a", "p1", bldType, posA, 90.0),
            UnitSpawn("p1-bld-b", "p1", bldType, posB, 90.0),
            UnitSpawn("p2-attacker-a", "p2", attackerDef.id, Position(posA.x, posA.y - 70.0), 90.0),
            UnitSpawn("p2-attacker-b", "p2", attackerDef.id, Position(posB.x, posB.y - 70.0), 90.0),
            UnitSpawn("p2-hq", "p2", "commandCenter", ConstructionPlacement.snap(Position(640.0, 560.0), defs.getValue("commandCenter").building?.anchor), 90.0),
        )
        val scene = base.copy(
            map = openMap,
            unitDefinitions = defs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
            units = spawns,
            economyContract = EconomyContract(mapOf("p1" to 20_000L, "p2" to 20_000L)),
            combatContract = CombatContract(20260086, -1, spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap(), 50L),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(defs),
        )
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG, deploymentEnabled = true)).use { session ->
            // Weaken both own buildings so hostile p2 units destroy them via real combat -> records 2 destroyed building ruins
            val maxHp = (bldDef.maximumHealth ?: 1000.0)
            session.submitSandboxCommand("/health p1-bld-a -${(maxHp - 5.0).toInt()}")
            session.submitSandboxCommand("/health p1-bld-b -${(maxHp - 5.0).toInt()}")
            for (step in 0 until 80) {
                session.tick()
                if (session.observation.destroyedBuildings.size == 2) break
            }
            assertEquals(2, session.observation.destroyedBuildings.size, "Expected 2 destroyed building records after hostile destruction")
            // Remove attackers so they don't interfere with subsequent placement/erase checks
            session.submitSandboxCommand("/destroy p2-attacker-a")
            session.submitSandboxCommand("/destroy p2-attacker-b")
            repeat(2) { session.tick() }

            // Place a pending blueprint near posA (distinct from posA/posB so placing blueprint does not consume ruin A)
            val posBp = ConstructionPlacement.snap(Position(posA.x, posA.y + 120.0), bldDef.building?.anchor)
            val placeRes = session.placeBlueprints(listOf(BlueprintPlacementRequest(bldType, posBp)))
            assertTrue(placeRes is ActionResult.Accepted, "Expected blueprint placement accepted: $placeRes")
            assertEquals(1, session.observation.constructionBlueprints.size)
            assertEquals(2, session.observation.destroyedBuildings.size)

            val proj = MapProjection(
                openMap.widthTiles * openMap.tileWidth.toDouble(),
                openMap.heightTiles * openMap.tileHeight.toDouble(),
                MapArea(0.0, 0.0, 960.0, 640.0),
                fillViewport = true,
            )
            var altHeld = true
            val input = SandboxInput(
                session = { session },
                projection = { proj },
                uiPoint = { sx, sy -> Position(sx.toDouble(), 640.0 - sy.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { key -> altHeld && (key == Input.Keys.ALT_LEFT || key == Input.Keys.ALT_RIGHT) },
                touchControls = false,
            )

            fun screenFor(world: Position): Pair<Int, Int> {
                val sx = proj.x(world.x).toInt()
                val sy = (640.0 - proj.y(world.y)).toInt()
                return sx to sy
            }

            // 1. Alt+Right drag covering BOTH blueprint (posBp) AND ruin A (posA) MUST cancel blueprint FIRST and leave ruins intact
            val (d0x, d0y) = screenFor(Position(posA.x - 45.0, posA.y - 45.0))
            val (d1x, d1y) = screenFor(Position(posBp.x + 45.0, posBp.y + 45.0))
            assertTrue(input.touchDown(d0x, d0y, 0, Input.Buttons.RIGHT))
            input.touchDragged(d1x, d1y, 0)
            assertTrue(input.touchUp(d1x, d1y, 0, Input.Buttons.RIGHT))
            assertEquals(0, session.observation.constructionBlueprints.size, "Drag hitting both blueprint & ruin must cancel blueprint first")
            assertEquals(2, session.observation.destroyedBuildings.size, "Ruins must remain untouched when drag hit blueprints")

            // 1b. With combat unit selected in Idle state, single Alt+Right click on ruin A MUST preserve formation escort & NOT erase ruin A
            val tankUnit = checkNotNull(session.observation.units.firstOrNull { it.unitId == "p1-tank" && it.alive })
            session.select(tankUnit.position, SelectionMode.REPLACE)
            assertTrue("p1-tank" in session.selectedIds)
            val (ax, ay) = screenFor(posA)
            assertTrue(input.touchDown(ax, ay, 0, Input.Buttons.RIGHT))
            assertTrue(input.touchUp(ax, ay, 0, Input.Buttons.RIGHT))
            assertEquals(2, session.observation.destroyedBuildings.size, "Combat unit selected in Idle must keep formation move priority over ruin erase")

            // 1c. Explicitly in R rebuild mode (BlueprintRebuild), single Alt+Right click on ruin A MUST erase ruin A even with combat unit selected
            assertTrue(input.beginBlueprintRebuild(), "Expected BlueprintRebuild mode to activate when ruins exist")
            assertTrue(input.touchDown(ax, ay, 0, Input.Buttons.RIGHT))
            assertTrue(input.touchUp(ax, ay, 0, Input.Buttons.RIGHT))
            assertEquals(1, session.observation.destroyedBuildings.size, "Explicit R rebuild mode must allow single Alt+Right click to erase ruin A")
            input.cancel()
            session.clearSelection()

            // 2. Alt+Right drag box around posB (no blueprint hit) MUST erase remaining ruin B
            val (bx0, by0) = screenFor(Position(posB.x - 45.0, posB.y - 45.0))
            val (bx1, by1) = screenFor(Position(posB.x + 45.0, posB.y + 45.0))
            assertTrue(input.touchDown(bx0, by0, 0, Input.Buttons.RIGHT))
            input.touchDragged(bx1, by1, 0)
            assertTrue(input.touchUp(bx1, by1, 0, Input.Buttons.RIGHT))
            assertEquals(0, session.observation.destroyedBuildings.size, "Alt+Right drag with no blueprints must erase ruins in box")
            altHeld = false
        }
    }

    @Test
    fun `minimap color toggle actor remains above minimap across pause and menu transitions without steady-state z churn`() {
        withHeadlessGdx {
            val vp = object : Viewport() {
                override fun apply(centerCamera: Boolean) = Unit
                override fun update(screenWidth: Int, screenHeight: Int, centerCamera: Boolean) {
                    setScreenBounds(0, 0, screenWidth, screenHeight)
                }
            }.apply {
                camera = OrthographicCamera()
                setWorldSize(960f, 640f)
                setScreenBounds(0, 0, 960, 640)
            }
            val stage = Stage(vp, HeadlessNoOpBatch())
            try {
                val hudOverlay = Actor().also(stage::addActor)
                val cameraJoystickArea = Actor().also(stage::addActor)
                val minimapActor = Actor().also(stage::addActor)
                val minimapColorToggleActor = Actor().also(stage::addActor)
                val hudDebugOverlay = Actor().also(stage::addActor)
                val hudGroupBar = Actor().also(stage::addActor)
                val messageFeedOverlay = Actor().also(stage::addActor)
                val settlementOverlay = Actor().also(stage::addActor)
                val actionCommon = Actor().also(stage::addActor)
                val actionScroll = Actor().also(stage::addActor)
                val actionFloating = Actor().also(stage::addActor)
                val hudConsole = Actor().also(stage::addActor)
                val settingsActor = Actor().also { it.isVisible = false; stage.addActor(it) }

                val coordinator = InGameHudCoordinator(
                    touchControlsProvider = { false },
                    developmentProvider = { false },
                    uiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
                    fontsProvider = { null },
                    hotspotProfiler = LiveHotspotProfiler(),
                    hudEvents = HudEventStream(),
                )

                fun sync(simPaused: Boolean, hudMenuOpen: Boolean) {
                    minimapColorToggleActor.isVisible = !hudMenuOpen
                    coordinator.syncZOrderActors(
                        stage = stage,
                        hasSession = true,
                        sessionId = 1,
                        generation = 1L,
                        settlementBlocks = false,
                        hudMenuOpen = hudMenuOpen,
                        simPaused = simPaused,
                        inMatchSettingsOpen = false,
                        debugOpen = false,
                        showConsole = false,
                        hudOverlay = hudOverlay,
                        cameraJoystickArea = cameraJoystickArea,
                        minimapActor = minimapActor,
                        hudDebugOverlay = hudDebugOverlay,
                        hudGroupBar = hudGroupBar,
                        messageFeedOverlay = messageFeedOverlay,
                        settlementOverlay = settlementOverlay,
                        actionCommonActor = actionCommon,
                        actionScrollActor = actionScroll,
                        actionFloatingActor = actionFloating,
                        hudConsole = hudConsole,
                        settingsActor = settingsActor,
                        minimapColorToggleActor = minimapColorToggleActor,
                    )
                }

                // 1. Initial normal play
                sync(simPaused = false, hudMenuOpen = false)
                assertTrue(minimapColorToggleActor.zIndex > minimapActor.zIndex, "Toggle must sit above minimap initially")

                // 2. SPACE pause -> toggle remains above minimap
                sync(simPaused = true, hudMenuOpen = false)
                assertTrue(minimapColorToggleActor.zIndex > minimapActor.zIndex, "Toggle must stay above minimap when paused")

                // 3. Resume from pause -> toggle stays above minimap & hudOverlay
                sync(simPaused = false, hudMenuOpen = false)
                assertTrue(minimapColorToggleActor.zIndex > minimapActor.zIndex, "Toggle must stay above minimap after resuming from pause")
                assertTrue(minimapColorToggleActor.zIndex > hudOverlay.zIndex, "Toggle must stay above hudOverlay after resuming")

                // 4. ESC menu open -> hudOverlay covers everything, then ESC menu close -> toggle restored above minimap!
                sync(simPaused = false, hudMenuOpen = true)
                assertTrue(hudOverlay.zIndex > minimapActor.zIndex)
                sync(simPaused = false, hudMenuOpen = false)
                assertTrue(minimapColorToggleActor.zIndex > minimapActor.zIndex, "Toggle must be restored above minimap after menu close")

                // 5. Steady-state identical frames must incur ZERO toFront churn
                val beforeSteady = coordinator.toFrontCallCountForTest
                repeat(5) { sync(simPaused = false, hudMenuOpen = false) }
                assertEquals(beforeSteady, coordinator.toFrontCallCountForTest, "Steady-state frames must not trigger extra toFront calls")
            } finally {
                stage.dispose()
            }
        }
    }

    @Test
    fun `shortcut router dispatches Alt+F Backspace and SPACE pause independently without conflicts`() {
        val base = NautilusSandboxScene.scenario()
        SandboxSession(base, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            withHeadlessGdx {
                val skin = object : com.badlogic.gdx.scenes.scene2d.ui.Skin() {
                    override fun newDrawable(name: String?, tint: com.badlogic.gdx.graphics.Color?): com.badlogic.gdx.scenes.scene2d.utils.Drawable =
                        com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable()
                }.apply {
                    val whiteTex = com.badlogic.gdx.graphics.g2d.TextureRegion()
                    add("white", whiteTex, com.badlogic.gdx.graphics.g2d.TextureRegion::class.java)
                    add("white", com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable(), com.badlogic.gdx.scenes.scene2d.utils.Drawable::class.java)
                    add("default", TextField.TextFieldStyle().apply {
                        font = com.badlogic.gdx.graphics.g2d.BitmapFont(com.badlogic.gdx.graphics.g2d.BitmapFont.BitmapFontData(), whiteTex, true)
                        fontColor = com.badlogic.gdx.graphics.Color.WHITE
                    })
                }
                val screenVp = ScreenViewport(OrthographicCamera())
                val stageVp = object : Viewport() {
                    override fun apply(centerCamera: Boolean) = Unit
                    override fun update(screenWidth: Int, screenHeight: Int, centerCamera: Boolean) {
                        setScreenBounds(0, 0, screenWidth, screenHeight)
                    }
                }.apply {
                    camera = OrthographicCamera()
                    setWorldSize(960f, 640f)
                    setScreenBounds(0, 0, 960, 640)
                }
                val stage = Stage(stageVp, HeadlessNoOpBatch())
                try {
                    val msgState = MatchMessageStreamState()
                    val stepClock = OfflineStepClock()
                    val uiAudio = ClientUiAudioRouter(
                        soundFactory = PlaybackSoundFactory {
                            object : PlaybackSound {
                                override fun play(volume: Float, pitch: Float): Long = 1L
                                override fun stop() = Unit
                                override fun close() = Unit
                            }
                        },
                        effectiveVolumeProvider = { 1f },
                    )
                    val dummyInput = SandboxInput(
                        session = { session },
                        projection = { null },
                        uiPoint = { sx, sy -> Position(sx.toDouble(), sy.toDouble()) },
                        active = { true },
                        editing = { false },
                        pressed = { false },
                    )
                    val feedOverlay = MatchMessageFeedOverlay(
                        skin = skin,
                        state = msgState,
                        fontsProvider = { null },
                        fallbackFontProvider = { skin.get(TextField.TextFieldStyle::class.java).font },
                        tileSizeProvider = { 20 to 20 },
                        onJumpToWorld = {},
                    )
                    val settlementOverlay = MatchSettlementOverlay(
                        skin = skin,
                        fontsProvider = { null },
                        fallbackFontProvider = { skin.get(TextField.TextFieldStyle::class.java).font },
                        onSpectateChosen = {},
                        onRestartMatch = {},
                        onReturnToLobby = {},
                        onConfirmSurrender = {},
                    )
                    val actionPanel = HudActionPanel(
                        skin = skin,
                        stage = stage,
                        touchControlsProvider = { false },
                        fontsProvider = { null },
                        fallbackFontProvider = { skin.get(TextField.TextFieldStyle::class.java).font },
                        unitIconProvider = { null },
                        commandIconProvider = { null },
                        onCommonCommand = {},
                        onExclusiveAction = { _, _ -> },
                        onDisabledFlash = {},
                        onSelectSlot = {},
                    )

                    var altDown = false
                    var pauseCount = 0
                    var colorToggleCount = 0
                    var alertJumpCount = 0
                    val host = object : InGameShortcutHost {
                        override val touchControls: Boolean = false
                        override val development: Boolean = false
                        override val actorsInitialized: Boolean = true
                        override val stage: Stage = stage
                        override val session: SandboxSession = session
                        override val graphics: SandboxGraphics? = null
                        override val stepClock: OfflineStepClock = stepClock
                        override val hudMenuOpen: Boolean = false
                        override val inMatchSettingsOpen: Boolean = false
                        override val commandConsoleOpen: Boolean = false
                        override val debugLayerState: HudDebugLayerState = HudDebugLayerState()
                        override val messageStreamState: MatchMessageStreamState = msgState
                        override val uiAudio: ClientUiAudioRouter = uiAudio
                        override val hudActionPanel: HudActionPanel = actionPanel
                        override val messageFeedOverlay: MatchMessageFeedOverlay = feedOverlay
                        override val settlementOverlay: MatchSettlementOverlay = settlementOverlay
                        override val minimapActor: Actor = Actor()
                        override val mapInput: SandboxInput = dummyInput
                        override val commandField: TextField = TextField("", skin)
                        override fun cameraJoystickActive(paused: Boolean): Boolean = false
                        override fun clearCameraJoystick(event: String, generation: Long, systemPointer: Int?) = Unit
                        override fun toggleDebugLayer(generation: Long) = Unit
                        override fun toggleDebugSubLayer(layer: String, generation: Long) = Unit
                        override fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean) = Unit
                        override fun closeCommandConsole(generation: Long) = Unit
                        override fun submitCommandConsoleLine() = Unit
                        override fun togglePauseInternal(generation: Long) { pauseCount++ }
                        override fun setHudMenuOpen(open: Boolean) = Unit
                        override fun resumeFromPause(generation: Long) = Unit
                        override fun cancelInput(generation: Long) = Unit
                        override fun closeOutGameDropdowns(): Boolean = false
                        override fun hasActiveShellModal(): Boolean = false
                        override fun closeShellModal() = Unit
                        override fun closeInMatchSettings() = Unit
                        override fun toggleMinimapColorMode() { colorToggleCount++ }
                        override fun jumpToRecentAlert(): Boolean { alertJumpCount++; return true }
                        override fun notifyHudDirty() = Unit
                    }

                    val router = InGameShortcutRouter(host, altPressedProvider = { altDown })
                    val proc = router.createPreStageInputProcessor(
                        viewport = screenVp,
                        battlefieldWidthProvider = { 960f },
                        battlefieldHeightProvider = { 640f },
                        isHostPaused = { false },
                        isHostLoading = { false },
                        activeGenerationProvider = { 1L },
                        onOutGameEscapeOrBack = { false },
                        onOutGameKeyDown = { false },
                    )

                    assertTrue(proc.keyDown(Input.Keys.SPACE), "SPACE must trigger pause toggle")
                    assertEquals(1, pauseCount)
                    assertEquals(0, alertJumpCount)
                    assertEquals(0, colorToggleCount)

                    assertTrue(proc.keyDown(Input.Keys.BACKSPACE), "BACKSPACE must trigger recent alert jump without affecting SPACE pause")
                    assertEquals(1, pauseCount)
                    assertEquals(1, alertJumpCount)
                    assertEquals(0, colorToggleCount)

                    // Plain F without Alt must NOT toggle minimap color mode
                    assertFalse(proc.keyDown(Input.Keys.F))
                    assertEquals(0, colorToggleCount)

                    // Alt+F MUST toggle minimap color mode
                    altDown = true
                    assertTrue(proc.keyDown(Input.Keys.F), "Alt+F must toggle minimap color mode")
                    assertEquals(1, colorToggleCount)
                    assertEquals(1, pauseCount)
                    assertEquals(1, alertJumpCount)
                } finally {
                    stage.dispose()
                }
            }
        }
    }

    @Test
    fun `real biome map preview shrinks golden resource pool markers to ~60 percent with small card readability floor`() {
        val base = NautilusSandboxScene.scenario().map
        val w = 40
        val h = 40
        val poolCol = 20
        val poolRow = 20
        val pools = BooleanArray(w * h) { idx -> idx == poolRow * w + poolCol }
        val customMap = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = base.tileSets,
            groundGids = IntArray(w * h) { base.groundGids.firstOrNull { g -> g != 0 } ?: 1 },
            blocking = BlockingGrid(w, h, BooleanArray(w * h) { false }),
            resourcePoolsOverride = pools,
        )

        val stubSampler: (RealBiomeMapPreviewSynthesizer.TilesetPaletteKey) -> RealBiomeMapPreviewSynthesizer.CachedTilesetColors = {
            RealBiomeMapPreviewSynthesizer.CachedTilesetColors(
                availCols = 16,
                availRows = 16,
                tileColors = Array(256) { TileAverageColor(0x4A, 0x6B, 0x42, 1f) },
            )
        }

        // Large lobby preview (384px): legacy markerHalf=6 (14x14 total) -> new markerHalf=3 (8x8 total = 57.1%, shine present)
        assertEquals(3, RealBiomeMapPreviewSynthesizer.computeResourcePoolMarkerHalf(384, 384))
        val largeBuf = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(
            map = customMap, maxEdgePx = 384, theme = UiTheme.DEFAULT, tilesetSampler = stubSampler,
        )
        assertTrue(largeBuf.usedTilesetSampling)
        val bgRgba = largeBuf.pixels[0]
        val largeBounds = measureNonTerrainBounds(largeBuf.pixels, largeBuf.width, largeBuf.height, bgRgba)
        assertEquals(8, largeBounds.width, "Large preview pool marker width (core+1px border) should be 8px (~57% of legacy 14px)")
        assertEquals(8, largeBounds.height)
        assertTrue(largeBuf.pixels.any { it == 0xFFF3B0FF.toInt() }, "Large preview marker (half >= 2) must include highlight pixel")

        // Small map-picker card (128px): legacy markerHalf=2 (6x6 total) -> new markerHalf=1 (4x4 total >= 3x3 floor, no highlight)
        assertEquals(1, RealBiomeMapPreviewSynthesizer.computeResourcePoolMarkerHalf(128, 128))
        val smallBuf = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(
            map = customMap, maxEdgePx = 128, theme = UiTheme.DEFAULT, tilesetSampler = stubSampler,
        )
        val smallBounds = measureNonTerrainBounds(smallBuf.pixels, smallBuf.width, smallBuf.height, smallBuf.pixels[0])
        assertTrue(smallBounds.width >= 3 && smallBounds.height >= 3, "Small card pool marker must stay >= 3x3 px")
        assertEquals(4, smallBounds.width, "Small card pool marker width should be 4px (2x2 gold core + 1px dark border)")
        assertEquals(4, smallBounds.height)
        assertFalse(smallBuf.pixels.any { it == 0xFFF3B0FF.toInt() }, "Small card marker (half < 2) must omit shine pixel for crisp core")
        assertNotEquals(largeBounds.width, smallBounds.width)
        assertTrue(abs(largeBounds.width / 14.0 - 0.60) <= 0.10)
    }

    private data class PixelBox(val width: Int, val height: Int)

    private fun measureNonTerrainBounds(pixels: IntArray, w: Int, h: Int, bgRgba: Int): PixelBox {
        var minX = w
        var maxX = -1
        var minY = h
        var maxY = -1
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                if (pixels[rowOff + x] != bgRgba) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX < minX || maxY < minY) PixelBox(0, 0) else PixelBox(maxX - minX + 1, maxY - minY + 1)
    }
}
