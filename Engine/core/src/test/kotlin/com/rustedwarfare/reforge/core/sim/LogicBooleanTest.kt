package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.economy.CustomUnitActions
import java.io.*

class LogicBooleanTest {
    private val resource = CustomResourceDefinition("heat", "Heat", "H", 0xffffff, true, true, false,
        1.0, "", "-", null, 0.0, 8.0, 0.0)
    private val schema = CustomUnitSchema(mapOf("heat" to resource), mapOf("ore" to resource.copy(name = "ore")),
        mapOf("friend" to LogicType.UNIT, "ready" to LogicType.BOOLEAN, "label" to LogicType.STRING), setOf("tank"))

    @Test fun conversionCarriesTypedFieldsAndDisallowsAmbiguousContracts() {
        val base = CombatTestContent.scenario()
        val stock = base.unitDefinitions.getValue("c_tank")
        fun form(name: String, next: String, schema: CustomUnitSchema) =
            UnitDefinition(name, "CustomUnitMetadata", stock.radius, stock.displayRadius,
                stock.totalFrames, stock.imagePath, stock.imageScale, stock.movement, emptySet(),
                combat = stock.combat, durability = stock.durability, mass = stock.mass, customSchema = schema,
                customActions = CustomActionsProfile(listOf(CustomActionDefinition("change", "change", next, 1f, null,
                    automatic = AutomaticActionCondition.ENERGY_EMPTY)), 0f))
        val start = form("first", "second", schema)
        fun forms(other: CustomUnitSchema) = mapOf("first" to start, "second" to form("second", "first", other))
        for (bad in listOf(CustomUnitSchema(local = mapOf("heat" to resource.copy(maximum = 5.0))),
            CustomUnitSchema(memory = mapOf("label" to LogicType.NUMBER)))) {
            assertFailsWith<IllegalArgumentException> { globalResources(forms(bad).values) }
        }
        val definitions = forms(CustomUnitSchema())
        val input = base.copy(unitDefinitions = definitions, units = emptyList())
        val state = StepState()
        val unit = MutableUnit("u", "p1", "first", start, Position(60.0, 60.0), 0.0)
        state.units["u"] = unit
        state.slots.bind(unit, input.players)
        state.slots.setLocal(unit, "heat", 8.0)
        state.slots.edit(unit).setMemory(start, "label", UnitMemory.Text("stable"))
        for (expected in listOf("second", "first")) {
            assertTrue(CustomUnitActions.advanceAutomatic(unit, definitions, input.map, 1.0))
            assertEquals(expected, unit.typeId)
            val bytes = ByteArrayOutputStream()
            StateWriter(CheckpointWriter(DataOutputStream(bytes)), definitions).writeCustomState(state, input)
            state.slots.install(unit, null)
            StateReader(CheckpointReader(DataInputStream(bytes.toByteArray().inputStream())), input.map, definitions)
                .readCustomState(state, input)
            val restored = assertNotNull(state.slots.overlay(unit))
            assertEquals(8.0, restored.resources["heat"])
            assertEquals(UnitMemory.Text("stable"), restored.memory["label"])
        }
    }

    @Test fun queryUsesFlyingThresholdAndExcludesUnplayableOrCarriedTargets() {
        val input = CombatTestContent.scenario()
        val original = input.unitDefinitions.getValue("c_tank")
        val air = UnitDefinition("air", "CustomUnitMetadata", 5.0, 5.0, 1, original.imagePath, 1.0,
            original.movement.copy(type = MovementType.AIR), emptySet())
        val state = StepState()
        val actor = MutableUnit("a", "p1", "air", air, Position(60.0, 60.0), 0.0, height = 2.0)
        val other = MutableUnit("b", "neutral_passive", "air", air, Position(110.0, 60.0), 0.0)
        state.units.putAll(mapOf("a" to actor, "b" to other))
        state.rebuildSlots(input.players)
        val flying = LogicBoolean.compile("self.isFlying", schema)
        assertFalse(flying.test(state, input, actor))
        actor.height = 4.0
        assertTrue(flying.test(state, input, actor))
        val neutral = LogicBoolean.compile("nearestUnit(withinRange=100, relation=neutral) != null", schema)
        assertTrue(neutral.test(state, input, actor))
        other.ownerPlayerId = "neutral_hostile"
        assertTrue(neutral.test(state, input, actor))
        other.ownerPlayerId = "p2"
        val enemy = LogicBoolean.compile("nearestUnit(withinRange=100, relation=enemy) != null", schema)
        assertTrue(enemy.test(state, input, actor))
        other.carriedBy = "carrier"
        assertFalse(enemy.test(state, input, actor))
        other.carriedBy = null
        val map = input.map
        val closed = BooleanArray(map.widthTiles * map.heightTiles)
        closed[60 / map.tileHeight * map.widthTiles + 110 / map.tileWidth] = true
        val mask = PlayableZoneMask.fullOpen(map.widthTiles, map.heightTiles).subtract(closed)
        assertFalse(enemy.test(state, input.copy(map = map.withPlayableZoneMask(mask)), actor))
    }

    @Test fun invalidTypesAndReferencesAreRejectedBeforePlay() {
        for (bad in listOf("self.hp", "if 1", "not 1", "self.hp = 1", "self.memory.ready + 1 == 1",
            "self.resource.invalid > 0", "global_resource.none == 0", "memory.fake", "self.random()",
            "parent.hp > 'test'", "nearestUnit(relation=other).hp > 0", "self.tags(nope=1)", "true and")) {
            assertFailsWith<IllegalArgumentException>(bad) { LogicBoolean.compile(bad, schema) }
        }
        assertFailsWith<IllegalArgumentException> { LogicBoolean.assignment("ready", "3", schema) }
    }

    @Test fun typedReferencesTagsResourcesAndTimersUseTheCurrentCandidateOnly() {
        val base = CombatTestContent.scenario()
        val stock = base.unitDefinitions.getValue("c_tank")
        val probe = UnitDefinition("probe", stock.className, stock.radius, stock.displayRadius, stock.totalFrames,
            stock.imagePath, stock.imageScale, stock.movement, emptySet(), combat = stock.combat,
            durability = stock.durability, mass = stock.mass, customSchema = schema)
        val scene = base.copy(unitDefinitions = base.unitDefinitions + ("probe" to probe),
            units = listOf(UnitSpawn("a", "p1", "probe", Position(60.0, 60.0), 0.0),
                UnitSpawn("b", "p1", "probe", Position(100.0, 60.0), 0.0),
                UnitSpawn("c", "p2", "probe", Position(60.0, 100.0), 0.0)),
            combatContract = CombatContract(1234, -1, mapOf("a" to 1L, "b" to 2L, "c" to 3L), 4L))
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val state = ctx.currentStepState
            val a = state.units.getValue("a")
            val b = state.units.getValue("b")
            val slots = state.slots
            fun checkLogic(source: String) = assertTrue(LogicBoolean.compile(source, schema).test(state, scene, a), source)
            checkLogic("self.resource.heat == 0 and global_resource.ore == 0")
            checkLogic("true or 1 / 0 > 0")
            checkLogic("not (false and 1 / 0 > 0)")
            assertFailsWith<IllegalArgumentException> { LogicBoolean.compile("1 / 0 > 0", schema).test(state, scene, a) }
            val ref = slots.reference(b)
            slots.edit(a).apply {
                setMemory(probe, "friend", UnitMemory.Target(ref))
                setMemory(probe, "ready", UnitMemory.Flag(true))
                setMemory(probe, "label", UnitMemory.Text("Nice"))
                customTarget1 = ref
                patch("b", StatPatch(maxHp = 200.0, damage = 2.0))
                patch("a", StatPatch(maxHp = 100.0, damage = 1.5))
                assertEquals(3.0, stats.damage)
            }
            slots.edit(b).tags.add("ally")
            slots.setLocal(a, "heat", 12.0)
            state.setGlobal("p1", "ore", 3.0)
            checkLogic("if memory.ready and memory.label == 'Nice' and not self.isMoving")
            checkLogic("self.resource.heat + 2 * global_resource.ore == 14 and self.maxHp == 200")
            checkLogic("memory.friend.tags(includes='ally') and self.customTarget1.hp == memory.friend.hp")
            checkLogic("self.tags(includes=tank) and numberOfUnitsInTeam(withTag='ally') == 1")
            checkLogic("nearestUnit(withinRange=42, withTag='ally', relation=own) == memory.friend")
            checkLogic("parent == null and self.attacking == null and transporting(slot=0) == null and customTarget2 == null")
            checkLogic("self.customTimer(lessThan=1) and self.energy >= 0 and ammo >= 0 and shield >= 0")
            assertEquals(3.0, ctx.observePlayer(ctx.world, "p1").customResources.single().amount)
            state.setGlobal("p1", "ore", 7.0)
            assertEquals(7.0, ctx.observePlayer(ctx.world, "p1").customResources.single().amount)
            assertEquals(0.0, ctx.observePlayer(ctx.world, "p2").customResources.single().amount)
            val dark = scene.copy(automaticVision = com.rustedwarfare.reforge.core.knowledge.KnowledgeRules(
                com.rustedwarfare.reforge.core.knowledge.TerrainRetention.MEMORY,
                com.rustedwarfare.reforge.core.knowledge.PathInformationSource.PLAYER_KNOWLEDGE, false))
            val enemy = LogicBoolean.compile("nearestUnit(withinRange=90, relation=enemy) != null", schema)
            assertTrue(enemy.test(state, scene.copy(automaticVision = null), a))
            assertFalse(enemy.test(state, dark, a))
            slots.release(b)
            slots.bind(b, scene.players)
            assertNull(ref.resolve(slots))
            assertNull(slots.overlay(b))
            checkLogic("memory.friend == null")
            slots.edit(a).customTarget2 = slots.reference(a)
            state.rebuildSlots(scene.players)
            checkLogic("memory.friend == null and self.customTarget1 == null and self.customTarget2 == self")
        } finally {
            ctx.close()
        }
    }
}
