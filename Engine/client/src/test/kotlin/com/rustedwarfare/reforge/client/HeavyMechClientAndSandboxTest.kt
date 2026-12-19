package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class HeavyMechClientAndSandboxTest {
    // Merged from HeavyMechAppearanceTest
    @Test fun authorized_four_weapon_states_draw_only_the_small_laser_and_parent_with_their_own_images_and_offsets() {
        val scene = HeavyMechClientScene.scenario()
        val appearance = SandboxRenderResources.from(scene).units.getValue("mechHeavyMissile")
        SandboxSession(scene).use { session ->
            val view = session.observation
            val unit = view.units.single()
            assertEquals(listOf("smallLaser", "1", "2", "3"), view.weapons.map { it.weaponName })
            val drawings = appearance.turretDrawings(unit, view.weapons)
            assertEquals(listOf("smallLaser", "1"), drawings.map { it.weaponName }, "Invisible missile children retain state but draw no turret")
            val small = drawings.first()
            val parent = drawings.last()
            assertEquals("small_turret.png", small.imagePath.fileName.toString())
            assertEquals("turret.png", parent.imagePath.fileName.toString())
            assertEquals(1.0, small.imageScale)
            assertEquals(1.0, parent.imageScale)
            assertEquals(Position(205.0, 187.0), view.weapons.first().pivot, "The physical mount remains unchanged")
            assertEquals(200.0, small.pivot.x, 1e-10, "drawOffsetY5 follows the small turret's westward heading")
            assertEquals(187.0, small.pivot.y, 1e-10)
            assertEquals(view.weapons.single { it.weaponName == "1" }.pivot, parent.pivot)
            assertEquals(27.5, appearance.drawSize(UnitImageSlot.BODY, 25, 39).width, 1e-10)
            assertEquals(42.9, appearance.drawSize(UnitImageSlot.BODY, 25, 39).height, 1e-10)
            val projection = MapProjection(600.0, 400.0, MapArea(0.0, 0.0, 600.0, 400.0))
            val body = MechPresentation.project(view, projection).single()
            assertEquals(4, body.legs.size)
            assertEquals(-0f, body.rotation)
            assertEquals(200f, body.bodyX)
            assertEquals(200f, body.bodyY)
        }
    }

    // Merged from HeavyMechLegDrawingTest
    @Test fun four_leg_shafts_crop_the_vertical_source_about_the_foot_and_preserve_world_size_at_both_view_scales() {
        val base = HeavyMechClientScene.scenario()
        val source = base.unitDefinitions.getValue("mechHeavyMissile")
        val mech = assertNotNull(source.mech)
        for ((distance, halfSpan) in listOf(0.0 to 0, 2.9 to 3, 32.0 to 34, 33.0 to 34, 40.0 to 34)) {
            // Explicit shoulder-spacing mechanism variant, retaining the declared finite vertical artwork.
            val unit = UnitDefinition(source.id, source.className, source.radius, source.displayRadius,
                source.totalFrames, source.imagePath, source.imageScale, source.movement, source.retainedUnconsumed,
                source.fogOfWarSightRange, combat = source.combat, mech = MechDefinition(mech.body,
                    mech.legs.map { it.copy(attachX = it.x + distance, attachY = it.y) }, mech.kind))
            val scene = base.copy(unitDefinitions = mapOf(unit.id to unit))
            val resources = SandboxRenderResources.from(scene)
            SandboxSession(scene).use { session ->
                session.tick() // Ground the initial .1-height feet before the fixed crop witnesses.
                val view = session.observation
                val foot = view.units.single().mechPose!!.legs.first().foot
                for (scale in listOf(1.0, .5)) {
                    val projection = MapProjection(600.0, 400.0, MapArea(0.0, 0.0, 600.0 * scale, 400.0 * scale))
                    val frame = MechPresentation.project(view, projection, resources).single().legs.first()
                    val shaft = assertNotNull(frame.shaft, "A declared four-leg body needs the vertical crop layout")
                    assertEquals(34 - halfSpan, shaft.sourceY, "distance=$distance")
                    assertEquals(halfSpan * 2, shaft.sourceHeight, "distance=$distance")
                    assertEquals((17.6 * scale).toFloat(), shaft.width, 1e-4f)
                    assertEquals((halfSpan * 2.2 * scale).toFloat(), shaft.height, 1e-4f)
                    assertEquals(projection.x(foot.x), shaft.x)
                    assertEquals(projection.y(foot.y), shaft.y)
                    if (distance > 0.0) assertEquals(-90f, shaft.rotation, 1e-4f)
                }
            }
        }
    }

    // Merged from HeavyMechNativePanelTest
    @Test fun the_real_native_panel_supports_paid_factory_upgrade_and_the_third_product_on_release_and_cancel() {
        val fixtures = Path.of(checkNotNull(System.getProperty("public.fixtures.dir")))
        val root = fixtures.resolve("heavy-mech-production/json")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root.resolve("production-package"))).value
        val scene = contentPackScenario(root, ContentPackChoice(pack, "builder"))
        SandboxSession(scene).use { session ->
            val hud = HeadlessHudActionHarness({ session })
            session.select(Position(190.0, 150.0))
            assertIs<ActionResult.Accepted>(session.build("mechFactory", Position(270.0, 150.0)))
            repeat(1201) { session.tick() }
            session.select(Position(270.0, 150.0))
            assertEquals(listOf("builder", "mechGun"), session.productionActions.map { it.typeId })
            hud.fireKey("upgrade:upgrade_t2", InputEvent.Type.touchDown)
            assertEquals(15000L, session.observation.balance)
            hud.fireKey("upgrade:upgrade_t2", InputEvent.Type.touchUp)
            assertEquals(11000L, session.observation.balance)
            hud.clickKey("upgrade:upgrade_t2", Input.Buttons.RIGHT)
            assertEquals(15000L, session.observation.balance)
            hud.clickKey("upgrade:upgrade_t2", Input.Buttons.LEFT)
            repeat(2600) { session.tick() }
            assertEquals(listOf("builder", "mechGun", "mechHeavyMissile"), session.productionActions.map { it.typeId })
            val hudKeys = HudActionProjection.projectActionList(session, null, false, false, false, null, false).exclusiveKeys
            assertTrue(hudKeys.map { it.id }.containsAll(listOf("produce:builder", "produce:mechGun", "produce:mechHeavyMissile")))
            hud.fireKey("produce:mechHeavyMissile", InputEvent.Type.touchDown)
            assertEquals(11000L, session.observation.balance)
            hud.fireKey("produce:mechHeavyMissile", InputEvent.Type.touchUp)
            assertEquals(2500L, session.observation.balance)
            assertEquals(listOf("mechHeavyMissile"), session.observation.factoryQueues.single().items.map { it.typeId })
            hud.fireKey("produce:mechHeavyMissile", InputEvent.Type.touchDown, button = Input.Buttons.RIGHT)
            assertEquals(2500L, session.observation.balance)
            hud.fireKey("produce:mechHeavyMissile", InputEvent.Type.touchUp, button = Input.Buttons.RIGHT)
            assertEquals(11000L, session.observation.balance)
            assertTrue(session.observation.factoryQueues.single().items.isEmpty())
        }
    }

    // Merged from HeavyMechProductionSandboxTest
    @Test fun the_large_cliff_band_uses_the_existing_rock_atlas_instead_of_the_tree_strip() {
        for (format in listOf("ini", "json", "hjson")) {
            val loaded = load(format, "builder")
            val map = loaded.scenario.map
            val cliffs = map.groundGids.filter { GroundRules.cliff(map.tileSets, it) }.distinct()
            assertTrue(cliffs.isNotEmpty())
            for (gid in cliffs) assertEquals("controlled-rock-35",
                checkNotNull(loaded.renderResources.tileSets.last { it.firstGid <= gid }.legacyLayoutOrNull()))
        }
    }

    @Test
    fun checked_heavy_choices_open_the_same_builder_first_scene_without_a_free_factory_or_hero() {
        for (format in listOf("ini", "json", "hjson")) for (choice in listOf("builder", "mechFactory", "mechFactoryT2", "mechHeavyMissile")) {
            val loaded = load(format, choice)
            assertEquals("p008-heavy-mech-production", loaded.scenario.scenarioId)
            assertEquals(16000L, loaded.scenario.economyContract!!.initialBalances.getValue("p1"))
            assertEquals(listOf("builder"), loaded.scenario.units.filter { it.ownerPlayerId == "p1" }.map { it.typeId })
            assertEquals(setOf("mechGun", "helicopter"), loaded.scenario.units.filter { it.ownerPlayerId == "p2" }.map { it.typeId }.toSet())
            assertTrue(loaded.scenario.units.all { it.position.x in 22.0..578.0 && it.position.y in 22.0..378.0 })
        }
    }

    @Test
    fun real_cards_upgrade_in_place_produce_four_legs_and_reopen_with_clean_funds_queues_and_selection() {
        for (format in listOf("ini", "json", "hjson")) {
            val loaded = load(format, "builder")
            SandboxSession(loaded.scenario).use { session ->
                session.select(Position(190.0, 150.0))
                val card = session.constructionActions.single()
                assertEquals("mechFactory", card.typeId)
                assertEquals(1000L, card.price)
                assertIs<ActionResult.Accepted>(session.build(card.typeId, Position(270.0, 150.0)))
                session.tick()
                assertEquals(15000L, session.observation.balance)
                repeat(1200) { session.tick() }
                val factory = session.observation.units.single { it.typeId == "mechFactory" }
                assertEquals(1f, factory.constructionProgress)
                session.select(factory.position)
                assertEquals(listOf("builder", "mechGun"), session.productionActions.map { it.typeId })
                val upgrade = session.actionMenu.upgrades.single()
                assertEquals("upgrade_t2", upgrade.profile.actionKey)
                assertEquals("Mech factory T2", upgrade.title)
                assertEquals(4000L, upgrade.profile.price)
                assertIs<ActionResult.Accepted>(session.upgrade("upgrade_t2"))
                assertEquals(11000L, session.observation.balance)
                repeat(2600) { session.tick() }
                val converted = session.observation.units.single { it.unitId == factory.unitId }
                assertEquals("mechFactoryT2", converted.typeId)
                assertEquals(factory.position, converted.position)
                assertEquals(factory.unitId, session.selectedId)
                assertTrue(session.selectedUpgrades.isEmpty())
                assertEquals(listOf("builder", "mechGun", "mechHeavyMissile"), session.productionActions.map { it.typeId })
                val heavyCard = session.productionActions.single { it.typeId == "mechHeavyMissile" }
                assertEquals("Heavy missile mech", heavyCard.title)
                assertEquals(8500L, heavyCard.price)
                assertIs<ActionResult.Accepted>(session.produce(heavyCard.typeId))
                assertEquals(2500L, session.observation.balance)
                repeat(1900) { session.tick() }
                val product = session.observation.units.single { it.typeId == "mechHeavyMissile" && it.ownerPlayerId == "p1" }
                assertEquals(4, product.mechPose!!.legs.size)
                assertTrue(product.position.y > 200.0)
                session.select(product.position)
                assertEquals(product.unitId, session.selectedId)
                assertIs<ActionResult.Accepted>(session.move(Position(410.0, 270.0)))
                var cliffSpeed = false
                repeat(400) {
                    session.tick()
                    val moving = session.observation.units.single { it.unitId == product.unitId }
                    if (moving.position.x in 342.0..378.0 && kotlin.math.abs(moving.speed - .427) < 1e-10) cliffSpeed = true
                }
                assertTrue(cliffSpeed, "Normal produced heavy must use the reviewed large-cliff speed")
                assertTrue(session.observation.units.single { it.unitId == product.unitId }.position.x > 400.0)
                assertIs<ActionResult.Accepted>(session.move(Position(270.0, 270.0)))
                repeat(400) { session.tick() }
                assertTrue(session.observation.units.single { it.unitId == product.unitId }.position.x < 300.0)
                assertIs<ActionResult.Accepted>(session.stop())
                assertNull(session.observation.units.single { it.unitId == product.unitId }.moveTarget)
            }
            SandboxSession(load(format, "builder").scenario).use { reopened ->
                assertNull(reopened.selectedId)
                assertEquals(16000L, reopened.observation.balance)
                assertEquals(listOf("builder"), reopened.observation.units.filter { it.ownerPlayerId == "p1" }.map { it.typeId })
                assertTrue(reopened.observation.factoryQueues.isEmpty())
                assertTrue(reopened.observation.upgradeQueues.isEmpty())
            }
        }
    }

    private fun load(format: String, choice: String): LoadedSandbox {
        val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        val root = fixtures.resolve("heavy-mech-production/$format")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root.resolve("production-package"))).value
        return SandboxLoader().use { loader ->
            loader.requestPack(root, ContentPackChoice(pack, choice))
            val deadline = System.nanoTime() + 30_000_000_000L
            while (System.nanoTime() < deadline) {
                loader.pollPrepared()?.let { return@use it.getOrThrow() }
                Thread.sleep(5)
            }
            error("The actual heavy production scene did not load")
        }
    }

    // Merged from HeavyMechResourceBindingTest
    @Test fun a_partial_hd_pack_replaces_the_small_turret_independently_and_keeps_its_original_draw_size() {
        val root = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(
            root.resolve("heavy-mech-production/json/package"))).value
        val scene = HeavyMechClientScene.scenario()
        val resources = SandboxRenderResources.from(scene)
        val empty = PreparedVisualAssets(VisualAssetSelection(), "heavy-owned", "heavy-owned", emptyMap(),
            resources.tileSets.associate { checkNotNull(it.legacyLayoutOrNull()) to it.imagePath }) {}
        val prepared = contentPackVisuals(empty, ContentPackChoice(pack, "mechHeavyMissile"))
        val id = ResourceId.parse("reforge:units/mechheavymissile/weapons/smalllaser/turret")
        val parentId = ResourceId.parse("reforge:units/mechheavymissile/turret")
        assertTrue(id in prepared.resourcePack.resources, "The named small turret needs its own stable binding")
        val base = ResourceImagePreparation.baseLayer(prepared, BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER))
        val small = base.images.getValue(id)
        assertEquals(11, small.declaration.frameWidth)
        assertEquals(24, small.declaration.frameHeight)
        val metadata = ResourcePackMetadata.read("""{"formatVersion":1,"requiresResourceFormat":1,"id":"owned:heavy-hd","name":"Heavy HD","description":"Owned independent turret check","icon":"reforge:units/mechheavymissile/body"}""".toByteArray(), "pack.json")
        val hd = small.copy(path = Path.of("no-io/heavy-small-hd.png").toAbsolutePath(), pixelWidth = 22, pixelHeight = 48)
        val resolved = ResourceImageComposer.compose(base, listOf(ResourceImageLayer(metadata, mapOf(id to hd))))
        val mapped = prepared.withResourceImages(resolved)
        val appearance = resources.withVisuals(mapped).units.getValue("mechHeavyMissile")
        SandboxSession(scene).use { session ->
            val view = session.observation
            val drawings = appearance.turretDrawings(view.units.single(), view.weapons)
            val smallDrawing = drawings.single { it.weaponName == "smallLaser" }
            val parent = drawings.single { it.weaponName == "1" }
            assertEquals(hd.path, smallDrawing.imagePath)
            assertEquals(ImageDrawSize(11.0, 24.0), smallDrawing.drawSize(22, 48))
            assertEquals(base.images.getValue(parentId).path, parent.imagePath)
            assertEquals(ImageDrawSize(35.0, 28.0), parent.drawSize(35, 28))
            assertEquals(listOf("smallLaser", "1"), drawings.map { it.weaponName })
        }
        val bad = hd.copy(declaration = hd.declaration.copy(frameWidth = 12))
        assertFailsWith<IllegalArgumentException> { ResourceImageComposer.compose(base, listOf(ResourceImageLayer(metadata, mapOf(id to bad)))) }
        assertEquals(small.path, prepared.resourcePack.resolve(id), "A failed layer leaves the original generation intact")
    }
}

internal object HeavyMechClientScene {
    fun scenario(): Scenario {
        val root = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        val loaded = ContentLoader.loadContentPack(root.resolve("heavy-mech-production/json/package"))
        val unit = assertIs<ContentResult.Success<LoadedContentPack>>(loaded).value.units.getValue("mechHeavyMissile")
        return ControlledScenario.load(root.resolve("mech-production/json")).copy(
            scenarioId = "heavy-client-appearance", unitDefinitions = mapOf(unit.id to unit),
            units = listOf(UnitSpawn("a", "p1", unit.id, Position(200.0, 200.0), 0.0)),
            combatContract = CombatContract(12345, -1, mapOf("a" to 8L), 9L),
            economyContract = null, maintenanceContract = null, automaticVision = null)
    }
}
