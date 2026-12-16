package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.EnergyProfile
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.ShieldProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class EngP018006HudAdaptiveAndTooltipTest {

    private fun publicFixturesDir(): Path =
        System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: listOf(
                Paths.get("../../SimulationTest/public/inputs"),
                Paths.get("../SimulationTest/public/inputs"),
                Paths.get("SimulationTest/public/inputs"),
            ).map { it.toAbsolutePath().normalize() }.first { Files.isDirectory(it) }

    private fun loadPhaseSevenPack(): LoadedContentPack {
        val res = ContentLoader.loadContentPack(publicFixturesDir().resolve("phase-seven-sandbox/json/package"))
        check(res is ContentResult.Success<LoadedContentPack>) { "Failed to load phase-seven-sandbox pack: $res" }
        return res.value
    }

    private fun buildScenario(
        definitions: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        credits: Long = 50_000L,
    ): Scenario {
        val p001Root = System.getProperty("p001.inputs.dir")?.let(Path::of)
            ?: publicFixturesDir().resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        return base.copy(
            unitDefinitions = definitions,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "A"),
                Player("p2", PlayerControl.LOCAL, "A"),
                Player("p3", PlayerControl.LOCAL, "B"),
            ),
            units = spawns,
            combatContract = CombatContract(
                12345,
                -1,
                spawns.mapIndexed { i, u -> u.unitId to (i + 10L) }.toMap(),
                (spawns.size + 20).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to credits, "p2" to credits, "p3" to credits)),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(definitions),
        )
    }

    private fun clientSourceFile(fileName: String): Path {
        val candidates = listOf(
            Path.of("src", "main", "kotlin", "com", "rustedwarfare", "reforge", "client", fileName),
            Path.of("Engine", "client", "src", "main", "kotlin", "com", "rustedwarfare", "reforge", "client", fileName),
        )
        return candidates.map { it.toAbsolutePath().normalize() }.first { Files.isRegularFile(it) }
    }

    @Test
    fun staticAuditConfirmsZeroTooltipRegexScrapingAndZeroFakeUnitHardcoding() {
        val hudModelsSrc = Files.readString(clientSourceFile("hud/HudActionModels.kt"))
        val actionPresSrc = Files.readString(clientSourceFile("session/ActionPresentation.kt"))
        val hudPanelSrc = Files.readString(clientSourceFile("hud/HudActionPanel.kt"))

        assertFalse(hudModelsSrc.contains("Regex("), "HudActionModels.kt must not contain Regex scraping")
        assertFalse(hudModelsSrc.contains("parseActionCost"), "HudActionModels.kt must not contain parseActionCost")
        assertFalse(hudModelsSrc.contains("cleanDescription"), "HudActionModels.kt must not contain cleanDescription")
        assertFalse(hudModelsSrc.contains(".tooltip"), "HudActionModels.kt must not scrape English .tooltip strings")

        assertFalse(actionPresSrc.contains("Names(\"Unit\""), "ActionPresentation.kt must not hardcode \"Unit\" fake names")
        assertFalse(actionPresSrc.contains("nominalSeconds"), "ActionPresentation.kt must not hardcode nominalSeconds table")

        assertFalse(hudPanelSrc.contains("List(3)"), "HudActionPanel.kt must not hardcode List(3) common buttons")
    }

    @Test
    fun commonCommandGridCoversAll1To6KeyBranchesAndLongTextTouchWrapping() {
        fun cmds(vararg labels: String): List<HudCommonCommandModel> =
            labels.mapIndexed { idx, label ->
                HudCommonCommandModel(
                    id = "cmd-$idx",
                    iconName = "rw-stop",
                    label = label,
                    hotkey = "K",
                    active = idx == 0,
                    enabled = true,
                )
            }

        val measureByChars: (HudCommonCommandModel) -> Float = { m ->
            // Mirrors 17px icon+gap + ~13px per CJK char + 11.5px hotkey + 8px pad
            17f + m.label.length * 13f + 11.5f + 8f
        }

        // 1 key -> 1x1 (width 212, height 28)
        val g1 = HudActionPanel.computeCommonCommandGrid(cmds("停止"), 212f, 28f, 5f, false, measureByChars)
        assertEquals(listOf(1), g1.rowSizes)
        assertEquals(28f, g1.totalHeight, 0.01f)
        assertEquals(212f, g1.bounds[0].width, 0.01f)

        // 2 keys -> 1x2 (width 103.5 each)
        val g2 = HudActionPanel.computeCommonCommandGrid(cmds("停止", "巡逻"), 212f, 28f, 5f, false, measureByChars)
        assertEquals(listOf(2), g2.rowSizes)
        assertEquals(28f, g2.totalHeight, 0.01f)
        assertEquals(103.5f, g2.bounds[0].width, 0.01f)
        assertEquals(108.5f, g2.bounds[1].x, 0.01f)

        // 3 keys (builder: 2-char labels ~62.5px <= 67.33f) -> single row 1x3 (width 67.333f)
        val g3Single = HudActionPanel.computeCommonCommandGrid(cmds("停止", "巡逻", "守卫"), 212f, 28f, 5f, false, measureByChars)
        assertEquals(listOf(3), g3Single.rowSizes)
        assertEquals(28f, g3Single.totalHeight, 0.01f)
        assertEquals(67.333f, g3Single.bounds[0].width, 0.02f)

        // 3 keys with 4-char "攻击移动" (~88.5px > 67.33f) -> wraps to 2+1 (103.5f + 212f)
        val g3WrapLong = HudActionPanel.computeCommonCommandGrid(cmds("停止", "攻击移动", "巡逻"), 212f, 28f, 5f, false, measureByChars)
        assertEquals(listOf(2, 1), g3WrapLong.rowSizes)
        assertEquals(61f, g3WrapLong.totalHeight, 0.01f)
        assertEquals(103.5f, g3WrapLong.bounds[0].width, 0.01f)
        assertEquals(212f, g3WrapLong.bounds[2].width, 0.01f)

        // 3 keys on narrow touch width (col3W < 64f comfort minimum) -> wraps to 2+1 with touch height 34f
        val g3WrapTouch = HudActionPanel.computeCommonCommandGrid(cmds("停止", "巡逻", "守卫"), 190f, 34f, 5f, true) { 50f }
        assertEquals(listOf(2, 1), g3WrapTouch.rowSizes)
        assertEquals(73f, g3WrapTouch.totalHeight, 0.01f)

        // 4 keys (combat tank: Stop / Attack-Move / Patrol / Guard) -> 2x2 (width 103.5f >= 88.5f, zero truncation)
        val g4Pc = HudActionPanel.computeCommonCommandGrid(cmds("停止", "攻击移动", "巡逻", "守卫"), 212f, 28f, 5f, false, measureByChars)
        assertEquals(listOf(2, 2), g4Pc.rowSizes)
        assertEquals(61f, g4Pc.totalHeight, 0.01f)
        g4Pc.bounds.forEach { b ->
            assertEquals(103.5f, b.width, 0.01f)
            assertEquals(28f, b.height, 0.01f)
        }
        val g4Touch = HudActionPanel.computeCommonCommandGrid(cmds("停止", "攻击移动", "巡逻", "守卫"), 212f, 34f, 5f, true, measureByChars)
        assertEquals(listOf(2, 2), g4Touch.rowSizes)
        assertEquals(73f, g4Touch.totalHeight, 0.01f)

        // 5 keys -> 3+2 when top 3 fit, 2+3 when top contains "攻击移动" and bottom 3 fit, 2+2+1 when all long
        val g5Top3 = HudActionPanel.computeCommonCommandGrid(cmds("停止", "巡逻", "守卫", "攻击移动", "驻守"), 212f, 28f, 5f, false, measureByChars)
        assertEquals(listOf(3, 2), g5Top3.rowSizes)
        assertEquals(67.333f, g5Top3.bounds[0].width, 0.02f)
        assertEquals(103.5f, g5Top3.bounds[3].width, 0.01f)

        val g5Bot3 = HudActionPanel.computeCommonCommandGrid(cmds("停止", "攻击移动", "巡逻", "守卫", "跟随"), 212f, 28f, 5f, false, measureByChars)
        assertEquals(listOf(2, 3), g5Bot3.rowSizes)
        assertEquals(103.5f, g5Bot3.bounds[1].width, 0.01f)
        assertEquals(67.333f, g5Bot3.bounds[2].width, 0.02f)

        val g5ThreeRows = HudActionPanel.computeCommonCommandGrid(cmds("攻击移动", "编队推进", "巡逻警戒", "区域守卫", "原地驻守"), 212f, 28f, 5f, false, measureByChars)
        assertEquals(listOf(2, 2, 1), g5ThreeRows.rowSizes)
        assertEquals(94f, g5ThreeRows.totalHeight, 0.01f)

        // 6 keys -> 2x3 when compact, 3x2 when long labels exceed 67.33f
        val g6Compact = HudActionPanel.computeCommonCommandGrid(cmds("停止", "巡逻", "守卫", "跟随", "散开", "驻守"), 212f, 28f, 5f, false, measureByChars)
        assertEquals(listOf(3, 3), g6Compact.rowSizes)
        assertEquals(67.333f, g6Compact.bounds[5].width, 0.02f)

        val g6Long = HudActionPanel.computeCommonCommandGrid(cmds("停止", "攻击移动", "巡逻", "守卫", "跟随", "散开"), 212f, 28f, 5f, false, measureByChars)
        assertEquals(listOf(2, 2, 2), g6Long.rowSizes)
        assertEquals(103.5f, g6Long.bounds[1].width, 0.01f)
    }

    @Test
    fun selectionCapabilitiesProject3KeysForBuilder4KeysForTankUnionForMixedAndDispatchHudClicks() {
        val pack = loadPhaseSevenPack()
        val spawns = listOf(
            UnitSpawn("fac-1", "p1", "landFactory", Position(120.0, 140.0), 0.0),
            UnitSpawn("b-1", "p1", "builder", Position(260.0, 140.0), 0.0),
            UnitSpawn("t-1", "p1", "c_tank", Position(340.0, 140.0), 0.0),
        )
        val scene = buildScenario(pack.units, spawns)
        SandboxSession(scene, options = SandboxOptions(mode = SandboxMode.NO_FOG, deploymentEnabled = true)).use { session ->
            val map = MapProjection(960.0, 640.0)
            val input = SandboxInput(
                { session },
                { map },
                { x, y -> Position(x.toDouble(), y.toDouble()) },
                { true },
                { false },
                { false },
            )
            val harness = HeadlessHudActionHarness(
                sessionProvider = { session },
                mapInputProvider = { input },
                languageProvider = { UiLanguage.ZH },
            )

            // 1. Immobile factory -> 0 common commands
            session.select(Position(120.0, 140.0))
            harness.sync()
            assertTrue(harness.panel.commonButtonBoundsForTest().isEmpty())

            // 2. Unarmed builder -> 4 keys (stop, choose-patrol, choose-guard, hold-position) in 2x2 (width 103.5f)
            session.select(Position(260.0, 140.0))
            harness.sync()
            val builderBounds = harness.panel.commonButtonBoundsForTest()
            assertEquals(listOf("stop", "choose-patrol", "choose-guard", "hold-position"), builderBounds.map { it.first })
            builderBounds.forEach { (_, rect) ->
                assertEquals(103.5f, rect.width, 0.05f)
            }

            // 3. Armed tank -> 5 keys (stop, choose-attack-move, choose-patrol, choose-guard, hold-position)
            session.select(Position(340.0, 140.0))
            harness.sync()
            val tankBounds = harness.panel.commonButtonBoundsForTest()
            assertEquals(listOf("stop", "choose-attack-move", "choose-patrol", "choose-guard", "hold-position"), tankBounds.map { it.first })
            assertTrue(tankBounds.all { (_, rect) -> rect.width >= 56f })

            // 4. Mixed selection (builder + tank) -> union of capabilities + multi-unit cohort deploy/rally -> 7 keys + localized owner subtitle
            session.selectBox(Position(240.0, 120.0), Position(360.0, 160.0))
            assertEquals(setOf("b-1", "t-1"), session.selectedIds)
            assertTrue(session.selectPrimary("b-1"))
            val mixedSnap = HudActionProjection.projectActionList(session, null, false, false, false, null, false, UiLanguage.ZH)
            assertEquals(
                listOf("stop", "choose-attack-move", "choose-formation-deploy", "choose-rally-wait", "choose-patrol", "choose-guard", "hold-position"),
                mixedSnap.commonCommands.map { it.id },
            )
            assertNotNull(mixedSnap.ownerSubtitle)
            assertTrue(mixedSnap.ownerSubtitle!!.endsWith("的动作"))

            // 5. Click "choose-attack-move" on HUD -> enters attackMoveMode -> left-click dispatches AttackMove
            session.select(Position(340.0, 140.0))
            harness.sync()
            clickCommonActor(harness, "choose-attack-move")
            assertTrue(input.attackMoveMode)
            val amCard = HudActionProjection.projectTargetModeCard(
                session, null, null, false, false, false, 0, null, null, null, false, UiLanguage.ZH,
                attackMoveMode = input.attackMoveMode, guardMode = input.guardMode,
            )
            assertNotNull(amCard)
            assertEquals("攻击移动", amCard!!.title)

            val ax = map.x(460.0).toInt()
            val ay = map.y(140.0).toInt()
            input.touchDown(ax, ay, 0, Input.Buttons.LEFT)
            input.touchUp(ax, ay, 0, Input.Buttons.LEFT)
            assertFalse(input.attackMoveMode)
            val tankAfterAm = session.observation.units.first { it.unitId == "t-1" }
            assertTrue(tankAfterAm.tasks.any { it.kind == UnitTaskKind.ATTACK_MOVE })

            // 6. Click "choose-guard" on HUD -> enters guardMode -> left-click friendly builder dispatches Guard(targetUnitId)
            harness.sync()
            clickCommonActor(harness, "choose-guard")
            assertTrue(input.guardMode)
            val guardCard = HudActionProjection.projectTargetModeCard(
                session, null, null, false, false, false, 0, null, null, null, false, UiLanguage.ZH,
                attackMoveMode = input.attackMoveMode, guardMode = input.guardMode,
            )
            assertNotNull(guardCard)
            assertEquals("守卫", guardCard!!.title)

            val bx = map.x(260.0).toInt()
            val by = map.y(140.0).toInt()
            input.touchDown(bx, by, 0, Input.Buttons.LEFT)
            input.touchUp(bx, by, 0, Input.Buttons.LEFT)
            assertFalse(input.guardMode)
            val tankAfterGuard = session.observation.units.first { it.unitId == "t-1" }
            assertTrue(tankAfterGuard.tasks.any { it.kind == UnitTaskKind.GUARD && it.targetUnitId == "b-1" })
        }
    }

    private fun clickCommonActor(harness: HeadlessHudActionHarness, commandId: String) {
        val actor = checkNotNull(harness.panel.commonCommandActorForTest(commandId)) { "Missing common actor $commandId" }
        val stageOrigin = actor.localToStageCoordinates(Vector2(0f, 0f))
        for (type in listOf(InputEvent.Type.touchDown, InputEvent.Type.touchUp)) {
            val ev = InputEvent().apply {
                this.type = type
                this.button = Input.Buttons.LEFT
                this.pointer = 0
                this.stage = harness.stage
                this.stageX = stageOrigin.x + 8f
                this.stageY = stageOrigin.y + 8f
            }
            actor.fire(ev)
        }
    }

    @Test
    fun bilingualProjectionAndPackDisplayTextZhHaveZeroEnglishLeakAcrossRepresentativeUnits() {
        assertEquals(UiStrings.keysEn(), UiStrings.keysZh())

        val pack = loadPhaseSevenPack()
        val customZhTexts = mapOf(
            "c_tank" to LocalizedUnitText(
                titleZh = "自定义重坦",
                titleEn = "Custom Tank",
                descriptionZh = "来自内容包的中文描述",
                descriptionEn = "Pack EN desc",
            ),
        )

        // 1. Verify all 65 units (including former "Unit" fake-name victims & naval/air/spider units) resolve cleanly in ZH & EN
        // Keycap names (Esc, Shift, Tab, Ctrl, Alt) & tech tiers (T1..T3, AI, HP) are explicitly allowed per UI Supplement §8.5
        val disallowedEnglishWord = Regex("""\b(?!T1\b|T2\b|T3\b|AI\b|HP\b|Esc\b|Shift\b|Tab\b|Ctrl\b|Alt\b)[A-Za-z]{2,}\b""")
        val singleScene = buildScenario(
            pack.units,
            listOf(UnitSpawn("u-0", "p1", "builder", Position(180.0, 180.0), 0.0)),
        )
        SandboxSession(
            singleScene,
            options = SandboxOptions(
                mode = SandboxMode.NO_FOG,
                deploymentEnabled = true,
                nukesEnabled = false,
                matchRulesContract = MatchRulesContract(incomeMultiplier = 2.0f),
                seatDisplayNames = mapOf("p2" to "AI 2", "p3" to "指挥官丙"),
                unitLocalizedTexts = customZhTexts,
            ),
        ).use { session ->
            assertEquals("自定义重坦", session.localizedUnitTitle("c_tank", UiLanguage.ZH))
            assertEquals("来自内容包的中文描述", session.localizedUnitDescription("c_tank", UiLanguage.ZH))
            assertEquals("Custom Tank", session.localizedUnitTitle("c_tank", UiLanguage.EN))

            for (typeId in pack.units.keys) {
                val zh = session.localizedUnitTitle(typeId, UiLanguage.ZH)
                val en = session.localizedUnitTitle(typeId, UiLanguage.EN)
                assertFalse(zh.equals("Unit", ignoreCase = true), "$typeId leaked Unit in ZH: $zh")
                assertFalse(en.equals("Unit", ignoreCase = true), "$typeId leaked Unit in EN: $en")
                assertFalse(disallowedEnglishWord.containsMatchIn(zh), "$typeId ZH title leaked English: $zh")
                val descZh = session.localizedUnitDescription(typeId, UiLanguage.ZH)
                assertFalse(disallowedEnglishWord.containsMatchIn(descZh), "$typeId ZH desc leaked English: $descZh")
            }

            assertEquals("AI 2 · 盟友", HudSidebarProjection.formatForeignOwnerSubtitle("p2", "p1", UiLanguage.ZH, session.seatDisplayNames, isAlly = true))
            assertEquals("指挥官丙 · 敌方", HudSidebarProjection.formatForeignOwnerSubtitle("p3", "p1", UiLanguage.ZH, session.seatDisplayNames, isAlly = false))
            assertEquals("AI 2 · Ally", HudSidebarProjection.formatForeignOwnerSubtitle("p2", "p1", UiLanguage.EN, session.seatDisplayNames, isAlly = true))
        }

        // 2. Spawn each land/air representative unit at verified open coordinate (180, 180) and audit every HUD string in ZH
        val landAndAirTypes = listOf(
            "commandCenter", "builder", "landFactory", "mechFactory", "airFactory",
            "experimentalLandFactory", "fabricatorT1", "fabricatorT2", "fabricatorT3",
            "c_turret_t1", "c_turret_t2_gun", "c_turret_t1_artillery", "laserDefence",
            "nukeLauncherC", "antiNukeLauncherC",
            "amphibiousJet", "aaBeamGunship", "dropship", "modularSpider", "mechBunker",
        ).filter { it in pack.units }

        for (typeId in landAndAirTypes) {
            val scene = buildScenario(
                pack.units,
                listOf(UnitSpawn("rep-1", "p1", typeId, Position(180.0, 180.0), 0.0)),
            )
            SandboxSession(
                scene,
                options = SandboxOptions(
                    mode = SandboxMode.NO_FOG,
                    deploymentEnabled = true,
                    nukesEnabled = false,
                    matchRulesContract = MatchRulesContract(incomeMultiplier = 2.0f),
                    unitLocalizedTexts = customZhTexts,
                ),
            ).use { session ->
                if (typeId == "modularSpider") repeat(100) { session.tick() }
                val spawned = session.observation.units.first { it.unitId == "rep-1" }
                session.select(spawned.displayedBodyPosition())
                val sideZh = HudSidebarProjection.project(session, false, false, OfflineRate.NORMAL, UiLanguage.ZH)
                val actZh = HudActionProjection.projectActionList(session, null, false, false, false, null, false, UiLanguage.ZH)
                val card = checkNotNull(sideZh.selectionCard) { "Missing selectionCard for $typeId" }
                assertFalse(disallowedEnglishWord.containsMatchIn(card.displayName), "English leaked in ZH displayName for $typeId: ${card.displayName}")
                card.subtitleText?.let { sub ->
                    assertFalse(disallowedEnglishWord.containsMatchIn(sub), "English leaked in ZH subtitle for $typeId: $sub")
                }
                for (key in actZh.exclusiveKeys) {
                    assertFalse(disallowedEnglishWord.containsMatchIn(key.title), "English leaked in ZH key.title ($typeId/${key.id}): ${key.title}")
                    assertFalse(disallowedEnglishWord.containsMatchIn(key.tooltip.title), "English leaked in ZH tip.title ($typeId/${key.id}): ${key.tooltip.title}")
                    assertFalse(disallowedEnglishWord.containsMatchIn(key.tooltip.description), "English leaked in ZH tip.desc ($typeId/${key.id}): ${key.tooltip.description}")
                    assertFalse(disallowedEnglishWord.containsMatchIn(key.tooltip.footnote), "English leaked in ZH tip.footnote ($typeId/${key.id}): ${key.tooltip.footnote}")
                    for (row in key.tooltip.rows) {
                        assertFalse(disallowedEnglishWord.containsMatchIn(row.label), "English leaked in ZH row.label ($typeId/${key.id}): ${row.label}")
                        assertFalse(disallowedEnglishWord.containsMatchIn(row.value), "English leaked in ZH row.value ($typeId/${key.id}): ${row.value}")
                    }
                }

                if (typeId == "fabricatorT1") {
                    // Base nominalIncome +$2 * incomeMultiplier 2.0 = +$4; T2 base +$7 * 2.0 = +$14
                    assertEquals("+$4", card.subtitleText)
                    val upgTip = actZh.exclusiveKeys.first { it.id.startsWith("upgrade:") }.tooltip
                    assertTrue(upgTip.rows.any { it.label == "收入" && it.value == "+$4 → +$14" }, "Expected scaled income row, got ${upgTip.rows}")
                }
                if (typeId == "nukeLauncherC") {
                    val buildNukeKey = actZh.exclusiveKeys.first { it.id == "unit-action:buildNuke" }
                    assertEquals(HudActionKeyState.DISABLED, buildNukeKey.state)
                    assertEquals("已停用", buildNukeKey.noteText)
                    assertEquals(UiStrings.get("nukesDisabled", UiLanguage.ZH), buildNukeKey.tooltip.description)
                }
            }
        }
    }

    @Test
    fun genericShieldAndEnergyBarsAndActionRechargeProgressBindWithoutUnitIdHardcoding() {
        val pack = loadPhaseSevenPack()
        val beamDef = pack.units.getValue("aaBeamGunship")
        val shieldModDef = pack.units.getValue("modularSpider_shieldGen")

        // 1. Construct a brand-new synthetic HOVER unit ID ("custom_p019_guardian_v99") with generic Shield + PointDefense Energy
        val hoverDef = pack.units.getValue("hoverTank")
        val laserDef = pack.units.getValue("laserDefence")
        val syntheticId = "custom_p019_guardian_v99"
        val syntheticDef = UnitDefinition(
            id = syntheticId,
            className = hoverDef.className,
            radius = hoverDef.radius,
            displayRadius = hoverDef.displayRadius,
            totalFrames = hoverDef.totalFrames,
            imagePath = hoverDef.imagePath,
            imageScale = hoverDef.imageScale,
            movement = hoverDef.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = hoverDef.fogOfWarSightRange,
            combat = hoverDef.combat,
            durability = hoverDef.durability,
            build = hoverDef.build,
            shadowImagePath = hoverDef.shadowImagePath,
            pointDefense = checkNotNull(laserDef.pointDefense).copy(authored = true, attachedBarrel = null),
            shield = ShieldProfile(maximum = 500f, regeneration = 0.2f),
            shieldImagePath = shieldModDef.shieldImagePath,
        )
        // Also verify ActionCatalogue structured shieldMax / energyMax (> 2.0f absolute pool = 240f) without ScenarioValidation pre-P019 gate
        val syntheticEnergy240Def = UnitDefinition(
            id = "custom_p019_energy240",
            className = beamDef.className,
            radius = beamDef.radius,
            displayRadius = beamDef.displayRadius,
            totalFrames = beamDef.totalFrames,
            imagePath = beamDef.imagePath,
            imageScale = beamDef.imageScale,
            movement = beamDef.movement,
            retainedUnconsumed = emptySet(),
            durability = beamDef.durability,
            build = hoverDef.build,
            shield = ShieldProfile(maximum = 500f, regeneration = 0.2f),
            energy = EnergyProfile(maximum = 240f, regeneration = 0.5f, rechargingRegeneration = 0.5f, needsFullRecharge = true),
        )
        val facDef = pack.units.getValue("landFactory")
        val customFacDef = UnitDefinition(
            id = "landFactory",
            className = facDef.className,
            radius = facDef.radius,
            displayRadius = facDef.displayRadius,
            totalFrames = facDef.totalFrames,
            imagePath = facDef.imagePath,
            imageScale = facDef.imageScale,
            movement = facDef.movement,
            retainedUnconsumed = emptySet(),
            durability = facDef.durability,
            building = facDef.building,
            production = com.rustedwarfare.reforge.core.content.ProductionProfile(listOf("custom_p019_energy240")),
        )
        val cat = ActionCatalogue(mapOf("landFactory" to customFacDef, "custom_p019_energy240" to syntheticEnergy240Def))

        val spawns = listOf(
            UnitSpawn("fac-1", "p1", "landFactory", Position(90.0, 180.0), 0.0),
            UnitSpawn("syn-1", "p1", syntheticId, Position(190.0, 180.0), 0.0),
        )
        val scene = buildScenario(pack.units + (syntheticId to syntheticDef), spawns)
        SandboxSession(
            scene,
            options = SandboxOptions(
                mode = SandboxMode.NO_FOG,
                deploymentEnabled = true,
                unitLocalizedTexts = mapOf(
                    syntheticId to LocalizedUnitText(
                        titleZh = "未来护盾卫士",
                        descriptionZh = "零硬编码护盾与充能验证单位",
                    ),
                ),
            ),
        ).use { session ->
            val catMenu = cat.menu(session.observation, setOf("fac-1"), "fac-1", localControl = true, maintenance = false)
            assertEquals(500f, catMenu.production.single().shieldMax)
            assertEquals(240f, catMenu.production.single().energyMax)

            session.select(Position(190.0, 180.0))
            val synSnap = HudSidebarProjection.project(session, false, false, OfflineRate.NORMAL, UiLanguage.ZH)
            val synCard = checkNotNull(synSnap.selectionCard)
            assertEquals("未来护盾卫士", synCard.displayName)
            assertEquals(listOf("hp", "shield", "energy"), synCard.statBars.map { it.labelKey })
            val shieldBar = synCard.statBars.first { it.labelKey == "shield" }
            assertEquals("500", shieldBar.currentText)
            assertEquals("/500", shieldBar.maxText)
            assertEquals(1.0f, shieldBar.ratio, 0.01f)
            val energyBar = synCard.statBars.first { it.labelKey == "energy" }
            assertEquals("100", energyBar.currentText)
            assertEquals("/100", energyBar.maxText)
        }

        // 2. Install modularSpider_shieldGen on an eligible rear slot -> chassis card surfaces attached shield bar!
        val spiderRoot = publicFixturesDir().resolve("modular-spider-start/hjson")
        val spiderPack = (ContentLoader.loadContentPack(spiderRoot.resolve("opening-package")) as ContentResult.Success<LoadedContentPack>).value
        val spiderScene = contentPackScenario(spiderRoot, ContentPackChoice(spiderPack, "modularSpider")).let { base ->
            base.copy(economyContract = EconomyContract(mapOf("p1" to 50_000L, "p2" to 50_000L)))
        }
        SandboxSession(spiderScene).use { session ->
            repeat(100) { session.tick() }
            val spider = session.observation.units.single { it.typeId == "modularSpider" }
            session.select(spider.position)
            val hud = HeadlessHudActionHarness({ session }, languageProvider = { UiLanguage.ZH })
            var installed = false
            for (slotNum in 1..6) {
                assertTrue(hud.clickKey("select-slot:$slotNum", Input.Buttons.LEFT))
                val buildShield = session.actionMenu.unitActions.firstOrNull { it.name == "buildShieldGen" && it.available }
                if (buildShield != null) {
                    assertTrue(hud.clickKey("unit-action:buildShieldGen", Input.Buttons.LEFT))
                    installed = true
                    break
                }
            }
            assertTrue(installed, "Expected an eligible slot on modularSpider for buildShieldGen")
            repeat(900) { session.tick() }
            val spiderDone = session.observation.units.single { it.typeId == "modularSpider" }
            session.select(spiderDone.position)
            val spiderSnap = HudSidebarProjection.project(session, false, false, OfflineRate.NORMAL, UiLanguage.ZH)
            val spiderBars = checkNotNull(spiderSnap.selectionCard).statBars
            assertTrue(spiderBars.any { it.labelKey == "shield" }, "Expected modularSpider with shieldGen slot to show shield bar, got $spiderBars")
        }

        // 3. Verify aaBeamGunship 6-pool energy -> 6 /6 + recharging progress bar on disabled action key
        val aaLoaded = AaBeamSandboxScene.load()
        val aaBase = aaLoaded.scenario
        val gunship = UnitSpawn("gunship-1", "p1", "aaBeamGunship", Position(200.0, 200.0), 90.0, 0.0)
        val enemy = UnitSpawn("enemy-1", "p2", "aaBeamGunship", Position(360.0, 200.0), 270.0, 0.0)
        val aaScene = aaBase.copy(
            units = listOf(gunship, enemy),
            combatContract = aaBase.combatContract!!.copy(unitObjectIds = mapOf("gunship-1" to 1L, "enemy-1" to 2L), nextObjectId = 3L),
        )
        SandboxSession(aaScene).use { session ->
            session.select(gunship.position)
            val beamInitial = HudSidebarProjection.project(session, false, false, OfflineRate.NORMAL, UiLanguage.ZH)
            val beamInitEnergy = checkNotNull(beamInitial.selectionCard).statBars.first { it.labelKey == "energy" }
            assertEquals("6", beamInitEnergy.currentText)
            assertEquals("/6", beamInitEnergy.maxText)

            var sawRechargingProgress = false
            for (step in 0 until 400) {
                session.tick()
                val u = session.observation.units.firstOrNull { it.unitId == "gunship-1" } ?: break
                if (u.energy?.recharging == true) {
                    val beamRechargingSnap = HudSidebarProjection.project(session, false, false, OfflineRate.NORMAL, UiLanguage.ZH)
                    val beamRechCard = checkNotNull(beamRechargingSnap.selectionCard)
                    assertEquals("▲ 充能中", beamRechCard.subtitleText)
                    assertTrue(beamRechCard.subtitleIsWarning)
                    val beamRechBar = beamRechCard.statBars.first { it.labelKey == "energy" }
                    assertEquals(HudStatStyle.WARNING_AMBER, beamRechBar.style)

                    val beamActions = HudActionProjection.projectActionList(session, null, false, false, false, null, false, UiLanguage.ZH)
                    val afterBurnKey = beamActions.exclusiveKeys.first { it.id == "unit-action:afterBurn" }
                    assertEquals(HudActionKeyState.DISABLED, afterBurnKey.state)
                    assertEquals("充能中", afterBurnKey.noteText)
                    assertNotNull(afterBurnKey.progress)
                    sawRechargingProgress = true
                    break
                }
            }
            assertTrue(sawRechargingProgress, "Expected aaBeamGunship to enter recharging state with progress bar")
        }
    }

    @Test
    fun reviewRegressionCoversTouchBackCommonToggleTacticalPressGuardsPackFallbackAndNavalAmmo() {
        val pack = loadPhaseSevenPack()
        val spawns = listOf(
            UnitSpawn("b-1", "p1", "builder", Position(180.0, 160.0), 0.0),
            UnitSpawn("t-1", "p1", "c_tank", Position(260.0, 160.0), 0.0),
            UnitSpawn("naut-1", "p1", "nautilusSubmarineLand", Position(360.0, 160.0), 0.0),
        )
        val thirdPartyTexts = mapOf(
            "c_tank" to LocalizedUnitText(
                titleEn = "Siege Tank Mk2",
                descriptionEn = "Original English mod description without zh field",
            ),
        )
        val scene = buildScenario(pack.units, spawns)
        SandboxSession(
            scene,
            options = SandboxOptions(
                mode = SandboxMode.NO_FOG,
                deploymentEnabled = true,
                unitLocalizedTexts = thirdPartyTexts,
            ),
        ).use { session ->
            // M2: Unresolved "i:..." localization keys are filtered out; third-party pack description falls back to original in ZH
            val extractedI18n = LocalizedMetadata.extractUnitLocalization(
                mapOf(
                    "displayText" to "i:units.extractor.name",
                    "displayDescription" to "i:units.extractor.upgrade.description",
                ),
            )
            assertEquals(null, extractedI18n)
            assertEquals(
                "Original English mod description without zh field",
                session.localizedUnitDescription("c_tank", UiLanguage.ZH),
            )

            // m1: Nautilus submarine naval ammo uses navalAmmoDesc ("制造舰载弹药补充储备"), not silo "存入发射井"
            session.select(Position(360.0, 160.0))
            val nautActions = HudActionProjection.projectActionList(session, null, false, false, false, null, false, UiLanguage.ZH)
            val navalAmmoKey = nautActions.exclusiveKeys.first { it.id == "unit-action:buildAntiNuke" }
            assertEquals(UiStrings.get("navalAmmoDesc", UiLanguage.ZH), navalAmmoKey.tooltip.description)

            // B1 (part 1): Clicking already-active common target-mode button toggles it OFF cleanly
            val map = MapProjection(960.0, 640.0)
            val input = SandboxInput(
                { session },
                { map },
                { x, y -> Position(x.toDouble(), y.toDouble()) },
                { true },
                { false },
                { false },
            )
            val harness = HeadlessHudActionHarness(
                sessionProvider = { session },
                mapInputProvider = { input },
                languageProvider = { UiLanguage.ZH },
            )
            session.select(Position(260.0, 160.0))
            harness.sync()

            clickCommonActor(harness, "choose-attack-move")
            assertTrue(input.attackMoveMode)
            harness.sync()
            clickCommonActor(harness, "choose-attack-move")
            assertFalse(input.attackMoveMode, "Second click on choose-attack-move must toggle mode off")

            clickCommonActor(harness, "choose-guard")
            assertTrue(input.guardMode)
            harness.sync()
            clickCommonActor(harness, "choose-guard")
            assertFalse(input.guardMode, "Second click on choose-guard must toggle mode off")

            clickCommonActor(harness, "choose-patrol")
            assertTrue(input.patrolMode)
            harness.sync()
            clickCommonActor(harness, "choose-patrol")
            assertFalse(input.patrolMode, "Second click on choose-patrol must toggle mode off")

            // M1: TacticalTargetPress guards against drag-cancel, mid-press selection change, and moving friendly ward drift
            assertTrue(input.beginAttackMove())
            val sx1 = map.x(380.0).toInt()
            val sy1 = map.y(160.0).toInt()
            val sxFar = map.x(520.0).toInt()
            input.touchDown(sx1, sy1, 0, Input.Buttons.LEFT)
            input.touchDragged(sxFar, sy1, 0)
            input.touchUp(sxFar, sy1, 0, Input.Buttons.LEFT)
            assertTrue(session.observation.units.first { it.unitId == "t-1" }.tasks.isEmpty(), "Dragging far must cancel click without issuing AttackMove")
            assertTrue(input.attackMoveMode, "Cancelled drag must keep attackMoveMode active")

            // Mid-press selection mutation must invalidate tacticalPress
            input.touchDown(sx1, sy1, 0, Input.Buttons.LEFT)
            session.select(Position(180.0, 160.0), SelectionMode.ADD)
            input.touchUp(sx1, sy1, 0, Input.Buttons.LEFT)
            assertTrue(session.observation.units.first { it.unitId == "t-1" }.tasks.isEmpty(), "Selection change mid-press must abort stale AttackMove")

            // Guard friendly ward drift mid-press must NOT silently downgrade to ground guard
            session.select(Position(260.0, 160.0))
            assertTrue(input.beginGuard())
            val bx = map.x(180.0).toInt()
            val by = map.y(160.0).toInt()
            input.touchDown(bx, by, 0, Input.Buttons.LEFT)
            // Move friendly builder away before touchUp while keeping tank's selectionRevision intact
            session.submitSandboxCommand("/destroy b-1")
            session.tick()
            input.touchUp(bx, by, 0, Input.Buttons.LEFT)
            assertTrue(session.observation.units.first { it.unitId == "t-1" }.tasks.isEmpty(), "Ward disappearing mid-press must not silently issue ground Guard")
            input.cancelGuard()

            // B1 (part 2) & M1 (HudSyncSlice): Touch BACK cancels active attackMoveMode/guardMode instead of leaving match
            var outGameBackCalled = false
            withHeadlessGdx {
                val dummySkin = object : com.badlogic.gdx.scenes.scene2d.ui.Skin() {
                    override fun newDrawable(name: String?, tint: com.badlogic.gdx.graphics.Color?) =
                        com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable()
                }.apply {
                    add("white", com.badlogic.gdx.graphics.g2d.TextureRegion(), com.badlogic.gdx.graphics.g2d.TextureRegion::class.java)
                    add("white", com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable(), com.badlogic.gdx.scenes.scene2d.utils.Drawable::class.java)
                    add("default", com.badlogic.gdx.scenes.scene2d.ui.TextField.TextFieldStyle().apply {
                        font = com.badlogic.gdx.graphics.g2d.BitmapFont(com.badlogic.gdx.graphics.g2d.BitmapFont.BitmapFontData(), com.badlogic.gdx.graphics.g2d.TextureRegion(), true)
                        fontColor = com.badlogic.gdx.graphics.Color.WHITE
                    })
                }
                val fallbackFont = com.badlogic.gdx.graphics.g2d.BitmapFont(com.badlogic.gdx.graphics.g2d.BitmapFont.BitmapFontData(), com.badlogic.gdx.graphics.g2d.TextureRegion(), true)
                val matchScreen = InGameMatchScreen(
                    touchControls = true,
                    development = false,
                    evidence = ClientEvidence.NONE,
                    soundFactory = PlaybackSoundFactory {
                        object : PlaybackSound {
                            override fun play(volume: Float, pitch: Float): Long = 1L
                            override fun stop() = Unit
                            override fun close() = Unit
                        }
                    },
                    hotspotProfiler = LiveHotspotProfiler(),
                    hotspotSummaryPath = null,
                    uiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
                    fontsProvider = { null },
                    fallbackFontProvider = { fallbackFont },
                    commandIconProvider = { null },
                    effectiveAudioVolumeProvider = { 1f },
                    touchCameraJoystickEnabledProvider = { false },
                    onRequestRestartMatch = {},
                    onRequestLeaveMatch = { outGameBackCalled = true },
                    onOpenInMatchSettings = {},
                    onCloseInMatchSettings = {},
                    onCloseOutGameDropdowns = { false },
                    hasActiveShellModal = { false },
                    onCloseShellModal = {},
                    onHudDirty = {},
                )
                val vp = com.badlogic.gdx.utils.viewport.ScreenViewport(
                    object : com.badlogic.gdx.graphics.OrthographicCamera() {
                        override fun update() = Unit
                        override fun update(updateFrustum: Boolean) = Unit
                    },
                )
                matchScreen.createActors(
                    skin = dummySkin,
                    stage = harness.stage,
                    viewport = vp,
                    battlefieldWidthProvider = { 960f },
                    battlefieldHeightProvider = { 640f },
                    isHostPaused = { false },
                    isHostLoading = { false },
                    activeGenerationProvider = { 1L },
                )
                // Attach active session via reflection for unit-level preStageProcessor & HudSyncSlice check
                val sessionField = InGameMatchScreen::class.java.getDeclaredField("session").apply { isAccessible = true }
                sessionField.set(matchScreen, session)
                session.select(Position(260.0, 160.0))

                val sliceIdle = matchScreen.buildHudSyncSlice()
                assertTrue(matchScreen.mapInput.beginAttackMove())
                val sliceAm = matchScreen.buildHudSyncSlice()
                assertTrue(sliceAm.attackMoveMode)
                assertFalse(sliceIdle == sliceAm, "HudSyncSlice must distinguish attackMoveMode transitions")

                val preProc = matchScreen.createPreStageInputProcessor(
                    viewport = vp,
                    battlefieldWidthProvider = { 960f },
                    battlefieldHeightProvider = { 640f },
                    isHostPaused = { false },
                    isHostLoading = { false },
                    activeGenerationProvider = { 1L },
                    onOutGameEscapeOrBack = { outGameBackCalled = true; true },
                    onOutGameKeyDown = { false },
                )
                assertTrue(preProc.keyDown(Input.Keys.BACK), "Touch BACK must be consumed by preStageProcessor to cancel target mode")
                assertFalse(matchScreen.mapInput.attackMoveMode, "Touch BACK must cancel attackMoveMode")
                assertFalse(outGameBackCalled, "Touch BACK must NOT leave the match while cancelling target mode")
                sessionField.set(matchScreen, null)
            }
        }

        // m2: Multi-slot attached shield summation (zero firstOrNull truncation) + modularSpider shield regeneration
        val templateUnit = spiderCheckTemplateUnit(pack)
        val modA = templateUnit.copy(unitId = "slot-a", shield = com.rustedwarfare.reforge.core.sim.ShieldObservation(current = 300f, maximum = 400f))
        val modB = templateUnit.copy(unitId = "slot-b", shield = com.rustedwarfare.reforge.core.sim.ShieldObservation(current = 250f, maximum = 600f))
        val summedShield = checkNotNull(HudSidebarProjection.resolveEffectiveShield(primaryShield = null, attachedUnits = listOf(modA, modB)))
        assertEquals(550f, summedShield.current, 0.01f)
        assertEquals(1000f, summedShield.maximum, 0.01f)

        val spiderRoot = publicFixturesDir().resolve("modular-spider-start/hjson")
        val spiderPack = (ContentLoader.loadContentPack(spiderRoot.resolve("opening-package")) as ContentResult.Success<LoadedContentPack>).value
        val spiderScene = contentPackScenario(spiderRoot, ContentPackChoice(spiderPack, "modularSpider")).let { base ->
            base.copy(economyContract = EconomyContract(mapOf("p1" to 80_000L, "p2" to 80_000L)))
        }
        SandboxSession(spiderScene).use { session ->
            repeat(100) { session.tick() }
            val spider = session.observation.units.single { it.typeId == "modularSpider" }
            session.select(spider.position)
            val hud = HeadlessHudActionHarness({ session }, languageProvider = { UiLanguage.ZH })
            var installedCount = 0
            for (slotNum in 1..6) {
                assertTrue(hud.clickKey("select-slot:$slotNum", Input.Buttons.LEFT))
                if (session.actionMenu.unitActions.any { it.name == "buildShieldGen" && it.available }) {
                    assertTrue(hud.clickKey("unit-action:buildShieldGen", Input.Buttons.LEFT))
                    repeat(900) { session.tick() }
                    installedCount++
                    if (installedCount == 2) break
                }
            }
            assertEquals(2, installedCount, "Expected 2 rear slots eligible for buildShieldGen")
            repeat(120) { session.tick() }
            val spiderDone = session.observation.units.single { it.typeId == "modularSpider" }
            session.select(spiderDone.position)
            val spiderSnap = HudSidebarProjection.project(session, false, false, OfflineRate.NORMAL, UiLanguage.ZH)
            val shieldBar = checkNotNull(spiderSnap.selectionCard).statBars.first { it.labelKey == "shield" }
            assertEquals("/5000", shieldBar.maxText)
            assertTrue(shieldBar.ratio > 0f, "Expected completed shieldGen modules to charge modularSpider shield > 0")
        }
    }

    private fun spiderCheckTemplateUnit(pack: LoadedContentPack): com.rustedwarfare.reforge.core.sim.UnitObservation {
        val scene = buildScenario(pack.units, listOf(UnitSpawn("tmp-1", "p1", "builder", Position(120.0, 120.0), 0.0)))
        SandboxSession(scene).use { s ->
            return s.observation.units.single()
        }
    }
}
