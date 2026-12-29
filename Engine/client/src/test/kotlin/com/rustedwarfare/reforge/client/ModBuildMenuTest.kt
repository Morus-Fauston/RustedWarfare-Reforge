package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import kotlin.test.*

class ModBuildMenuTest {
    @Test fun namedOptionsAreSortedHiddenAndLockedForBothMenus() {
        val defs = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units
        val worker = defs.values.first { it.builder?.buildingTypeIds.orEmpty().count { id -> defs[id]?.building != null } >= 3 }
        val ids = worker.builder!!.buildingTypeIds.filter { defs[it]?.building != null }
        val gates = mapOf(ids[0] to BuildGate(1.0,false,null,null,true),
            ids[1] to BuildGate(-2.0,true,"Requires a relay",42L,true),
            ids[2] to BuildGate(-1.0,true,null,null,true))
        val w = UnitObservation("worker","p1",worker.id,Position(100.0,100.0),0.0,0.0,0.0,null,
            emptyList(),MovementState.IDLE,buildGates = gates)
        val hidden = w.copy(attachment = AttachedUnitObservation("parent",1,false,attackable = false))
        val exposed = w.copy(attachment = AttachedUnitObservation("parent",2,false,attackable = true))
        assertFalse(hidden.canPickMount(false))
        assertTrue(exposed.canPickMount(false))
        assertFalse(exposed.canPickMount(true))
        assertTrue(w.canPickMount(true))
        val root = java.nio.file.Path.of(checkNotNull(System.getProperty("public.fixtures.dir"))).resolve("production-combat")
        val base = ControlledScenario.load(root.resolve("combat"))
        val factory = defs.values.first { it.production?.unitTypeIds.orEmpty().size >= 3 && it.building != null }
        val scene = base.copy(unitDefinitions = defs,
            units = listOf(UnitSpawn(w.unitId,"p1",factory.id,Position(210.0,210.0),0.0)),
            combatContract = CombatContract(12345,-1,mapOf(w.unitId to 8L),9L),
            economyContract = EconomyContract(mapOf("p1" to 100000L,"p2" to 0L)),
            maintenanceContract = MaintenanceContract(MaintenanceContract.requiredBuildingTypeIds(defs).associateWith {
                val d = defs.getValue(it)
                d.construction?.price ?: d.build?.price ?: 0L
            }))
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
        val seat = try { ctx.observePlayer(ctx.world,"p1") } finally { ctx.close() }
        val menu = ActionCatalogue(defs)
        val selected = menu.menu(seat,setOf(w.unitId),w.unitId,true,false,mapOf(w.unitId to w))
        val actionsForProbe = UnitActionsObservation(listOf(
            UnitActionObservation("strike",null,null,0,true,groundTargeted=true,modAction=true,title="Strike"),
            UnitActionObservation("locked",null,null,0,false,lockMessage="Requires backup",modAction=true)),0f)
        val actor = w.copy(unitActions=actionsForProbe)
        val custom = menu.menu(seat,setOf(w.unitId),w.unitId,true,false,mapOf(w.unitId to actor)).unitActions
        assertTrue(custom.single { it.name == "strike" }.groundTargeted)
        assertEquals("Requires backup",custom.single { it.name == "locked" }.tooltip)
        val global = BlueprintPlanningModel.globalBuildCatalog(listOf(w),emptySet(),"p1",defs) { it }
        for (items in listOf(selected.construction,global)) {
            assertEquals(ids.slice(1..2),items.take(2).map { it.typeId })
            assertTrue(items.none { it.typeId == ids[0] })
            assertEquals("Requires a relay",items.first().gate?.locked)
            assertEquals(42L,items.first().price)
        }
        val products = factory.production!!.unitTypeIds
        val f = w.copy(typeId = factory.id,buildGates = products.take(3).zip(gates.values).toMap())
        val actions = menu.menu(seat,setOf(f.unitId),f.unitId,true,false,mapOf(f.unitId to f)).production
        assertEquals(products.slice(1..2),actions.take(2).map { it.typeId })
        assertFalse(actions.first().affordable)
        assertContains(actions.first().tooltip,"Requires a relay")
        assertTrue(actions.none { it.typeId == products[0] })
    }
}
