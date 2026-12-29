package com.rustedwarfare.reforge.core.content

import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*
import java.io.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.replay.*
import com.rustedwarfare.reforge.core.sim.*

abstract class NativeModFixture {
    protected fun fixture(test: Path.() -> Unit) {
        val root = Files.createTempDirectory("harbor").toRealPath()
        try {
            root.write("mod-info.txt", "[mod]\ntitle: Harbor")
            root.write("start.ini", unit("flagship", "isPickableStartingUnit: true"))
            root.sprite("png")
            root.test()
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    protected fun Path.write(file: String, data: String) = Files.writeString(resolve(file), data)
    protected fun Path.sprite(format: String) {
        check(ImageIO.write(BufferedImage(30, 20, BufferedImage.TYPE_INT_RGB), format, resolve("unit.png").toFile()))
    }
    protected fun unit(id: String, extra: String = "") =
        "[core]\nname: $id\nmaxHp: 80\nmass: 130\nradius: 7\n$extra\n[graphics]\nimage: unit.png\n"
    protected fun Path.report() = ContentLoader.diagnoseContentPacks(listOf(this))
    protected fun Path.pack(): LoadedContentPack {
        val audit = report()
        return assertNotNull(audit.content, audit.issues.toString()).packages.single()
    }

}

class NativeCompatibilityTest : NativeModFixture() {
    @Test fun nativeInheritedDecalsResolveInConsumerAndActionReferencesIgnoreCase() = fixture {
        Files.createDirectories(resolve("templates"))
        write("templates/art.template","[decal_stamp]\nimage: unit.png\n[hiddenAction_use]\nalsoQueueAction: Example")
        write("start.ini",unit("flagship","copyFrom: templates/art.template\nisPickableStartingUnit: true") +
            "[hiddenAction_example]\nsetUnitStats: IGNORE\nautoTrigger: if self.id>0\naddResources: ammo=1")
        val model = pack().units.getValue("flagship")
        assertEquals(resolve("unit.png"),model.visuals!!.decals.single().images.single().path)
        assertEquals(listOf("example"),model.modActions!!.actions.getValue("use").queued)
    }

    @Test fun nativeFrameWarningsUseDeclarationsForSharedAndOrdinaryAddresses() = fixture {
        for (path in listOf("SHARED:blank.png","unit.png")) {
            write("start.ini",unit("flagship","isPickableStartingUnit: true").replace("unit.png",path) + "total_frames: 4")
            val audit = report()
            assertEquals(PackCompatibility.PLAYABLE_DEGRADED,audit.compatibility,audit.issues.toString())
            assertTrue(audit.issues.any { it.file=="start.ini" && it.field=="total_frames" })
            assertEquals(4,audit.content!!.units.getValue("flagship").totalFrames)
        }
    }

    @Test fun transportConditionsAreCheckedAgainstCurrentCarrier() = fixture {
        write("start.ini",unit("flagship","isPickableStartingUnit: true\nmaxTransportingUnits: 2\n" +
            "transportUnitsCanUnloadUnits: if self.hp < 80\ntransportUnitsKillOnDeath: if self.overwater()"))
        write("pass.ini",unit("pass") + "[movement]\nmovementType: LAND\nmoveSpeed: 1\n[hiddenAction_exit]\nautoTriggerOnEvent: leftTransport\naddResources: ammo=1")
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=listOf(base.units[0].copy(typeId="flagship"),
            base.units[1].copy(ownerPlayerId="p1",position=Position(126.0,210.0),typeId="pass")))
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("board","p1","a","b",LoadDirection.UP,ctx.world)))
            assertIs<ActionResult.Rejected>(ctx.submit(UnloadAction("locked","p1","a",true,ctx.world)))
            ctx.combat.applyPrimitiveDamage(ctx.units.getValue("a"),5.0,"p2")
            assertIs<ActionResult.Accepted>(ctx.submit(UnloadAction("open","p1","a",true,ctx.world)))
            repeat(35) { host.advance(Step(it.toLong(),1.0,"sim-tick")) }
            val passenger = ctx.units.getValue("b")
            assertNull(passenger.carriedBy)
            assertEquals(1.0,ctx.currentStepState.slots.overlay(passenger)?.progress?.ammo)
        }
    }

    @Test fun inertBuilderDefaultsAndFoundationPredicatesUseTheirOwnDomains() = fixture {
        write("start.ini",unit("flagship","isPickableStartingUnit: true\nnanoRange: 0\nnanoRepairSpeed: 0") +
            "[hiddenAction_land]\nautoTrigger: if self.isOverPassableTile(type='BUILDING') and squareRoot(4)==2\naddResources: ammo=1")
        write("dock.ini",unit("dock","isBuilder: true\nnanoRange: 70") +
            "[attack]\ncanAttack: false\n[turret_arm]\nx: 0\ny: 0\nisMainNanoTurret: true")
        val loaded = pack().units
        val model = loaded.getValue("flagship")
        assertNull(model.builder)
        val dock = loaded.getValue("dock")
        assertEquals("arm",dock.builder?.mainNanoTurret)
        assertFalse(dock.combat!!.namedWeapons!!.byName.getValue("arm").canShoot)
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions = mapOf(model.id to model),units = base.units.map { it.copy(typeId=model.id) })
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            host.advance(Step(0,1.0,"sim-tick"))
            val unit = ctx.units.getValue("a")
            val blocked = scene.map.isFoundationBlocked(110 / scene.map.tileWidth,210 / scene.map.tileHeight,MovementType.LAND)
            assertEquals(if (blocked) 0.0 else 1.0,ctx.currentStepState.slots.overlay(unit)?.progress?.ammo ?: 0.0)
        }
    }

    @Test fun conditionalDefenseBarrelsUseOneEnergyPoolAndTheirOwnOffsets() = fixture {
        val start = unit("flagship", "isPickableStartingUnit: true\nenergyMax:10\nenergyRegen:0")
        fun laser(x: Int) = "[turret_l$x]\nx:$x\ny:0\ncanShoot:false\nlaserDefenceEnergyUse:2\nlimitingRange:10\n" +
            "canAttackCondition:if self.hp>$x\ninvisible:if self.isMoving()\nrecoilOutTime:0\nrecoilReturnTime:2s\n"
        write("start.ini",start+"[attack]\ncanAttack:true\n"+laser(0)+laser(40)+laser(90))
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })
        val mount = scene.unitDefinitions.getValue("flagship").combat!!.namedWeapons!!.ordered.first()
        assertEquals(0.0,mount.recoil.outTime)
        assertEquals(120.0,mount.recoil.returnTime)
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            val state = ctx.currentStepState
            val unit = ctx.units.getValue("a")
            val shots = listOf(0,40,90).map { x ->
                com.rustedwarfare.reforge.core.sim.runtime.MutableProjectile(
                    state.nextObjectId++,"b","a",Position(unit.position.x+x,unit.position.y),0.0,20.0,
                    Position(0.0,0.0),0f,1.0,1.0,age=9f
                ).also { ctx.combat.registerProjectile(it) }
            }
            ctx.combat.updatePointDefense(unit,1.0)
            assertEquals(listOf(true,true,false),shots.map { it.intercepted })
            assertEquals(6f,unit.energy)
            assertEquals(2,state.pendingProjectileEvents.size)
        }
    }

    @Test fun neverRechargingEnergyHasNoTimeToFullCalculation() = fixture {
        val source = unit("flagship","isPickableStartingUnit: true\nenergyMax: 0\nenergyRegen: 0") +
            "[hiddenAction_burst]\nautoTrigger: if self.isEnergyRecharging and 0/(0)>5\naddResources: ammo=1"
        write("start.ini",source)
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,report().compatibility)
        write("start.ini",source.replace("energyMax: 0","energyMax: 10\nenergyNeedsToRechargeToFull: true"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        write("start.ini",source.replace("isEnergyRecharging","isMoving"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun interceptorSelectsOnlyHostileMatchingRoundsAndPaysOnce() = fixture {
        write("start.ini",unit("flagship","isPickableStartingUnit: true") +
            "[attack]\ncanAttack:true\n[turret_guard]\nx:0\ny:0\ncanShoot:false\nprojectile:counter\n" +
            "resourceUsage: hp=3\ninterceptProjectiles_withTags: missile, bolt\ninterceptProjectiles_andUnderDistance:90\n" +
            "[projectile_counter]\nlife:40\nspeed:6\ninstant:true\n[projectile_rock]\ntags:bolt\nlife:20\nspeed:1")
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            val state = ctx.currentStepState
            val a = ctx.units.getValue("a")
            val round = a.definition.projectileTable.getValue("rock")
            fun shot(source: String, tagged: Boolean) = com.rustedwarfare.reforge.core.sim.runtime.MutableProjectile(
                state.nextObjectId++,source,"a",Position(175.0,210.0),0.0,20.0,Position(0.0,0.0),0f,1.0,1.0,
                damageModifiers=if (tagged) round.damageModifiers else ProjectileDamageModifiers()
            ).also { ctx.combat.registerProjectile(it) }
            val hostile = shot("b",true)
            val friendly = shot("a",true)
            val plain = shot("b",false)
            repeat(2) { ctx.combat.updateProjectileInterception(a,scene) }
            ctx.combat.updateProjectiles(1.0,state.nextObjectId)
            assertTrue(hostile.intercepted)
            assertFalse(friendly.intercepted || plain.intercepted)
            assertEquals(77.0,a.health)
        }
    }

    @Test fun weaponChecksUseSourceStateAndOnlySpendRandomDrawsWhenFiring() = fixture {
        val config = unit("flagship","isPickableStartingUnit: true") +
            "[attack]\ncanAttack: true\ncanAttackLandUnits: if self.teamId == 0\ncanAttackFlyingUnits: if self.height > 1\n" +
            "[turret_top]\nx: 0\ny: 0\nprojectile: bolt\ncanAttackCondition: if rnd(1,10) >= 1\n" +
            "[projectile_bolt]\nspeed: 8\nlife: 3s\ndirectDamage: 10"
        write("start.ini",config.replace("rnd(1,10)","self.unknownStat"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        write("start.ini",config)
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions = pack().units,units = base.units.mapIndexed { i,it ->
            it.copy(typeId="flagship",position=Position(110.0 + i * 60,210.0))
        })
        OfflineSandboxHost(scene).use { host ->
            repeat(56) { host.advance(Step(it.toLong(),1.0,"sim-tick")) }
            val ctx = host.context
            assertEquals(80.0,ctx.units.getValue("a").health)
            assertTrue(ctx.units.getValue("b").health!! < 80.0)
            assertNotEquals(0L,ctx.currentStepState.modBus?.randomState ?: 0L)
        }
    }

    @Test fun zeroCapsMultilineConditionsAndExplicitResourceLimitsStayFinite() = fixture {
        val id = "flagship[moored]"
        write("start.ini",unit(id,"isPickableStartingUnit: true\nmaxShield: 0\nenergyMax: 0\n@memory hold:number[]") +
            "[hiddenAction_refresh]\nautoTrigger: if self.hp < self.maxHp\n" +
            "setUnitMemory: hold[7]=12, hold=null\naddResources: hp=Infinity, ammo=Infinity")
        val audit = report()
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,audit.compatibility,audit.issues.toString())
        assertTrue(audit.issues.any { "Infinity" in it.reason })
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions = audit.content!!.units,units = base.units.map { it.copy(typeId=id) })
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            ctx.combat.applyPrimitiveDamage(ctx.units.getValue("a"),25.0,"p2",sourceId="b")
            host.advance(Step(0,1.0,"sim-tick"))
            val unit = ctx.units.getValue("a")
            assertEquals(80.0,unit.health)
            val data = ctx.currentStepState.slots.overlay(unit)!!
            assertEquals(0.0,data.arraySize("hold"))
            assertEquals(1e9,data.progress.ammo)
            assertEquals(0f,unit.shield)
            assertEquals(0f,unit.energy)
            assertEquals(LogicType.BOOLEAN,LogicBoolean.compile("if\n(self.hp > 0)",unit.definition.customSchema).type)
        }
    }

    @Test fun destructiveCountersStopBeforeEffectsAndOrdinaryBadMarkersRemainErrors() = fixture {
        val target = "createMarker(x=0/0,y=0/0)"
        val start = unit("flagship","isPickableStartingUnit: true")
        val cannon = "[turret_side]\nx:0\ny:0\ncanShoot:false\nprojectile:plain\n" +
            "[projectile_plain]\nlife:20\n[projectile_burst]\nspawnUnit:pod*12001\n"
        val fire = "fireTurretXAtGround:side\nfireTurretXAtGround_withProjectile:burst\nfireTurretXAtGround_withTarget:$target"
        val mount = "attachments_addNewUnits:pod*12001(spawnSource=$target)"
        val test = "[hiddenAction_check]\nautoTrigger:if self.globalTeamTags(includes='guard') and self.hp>0\n"
        write("pod.ini",unit("pod"))
        write("start.ini",start + cannon.replace("*12001","*1") + test + fire)
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        write("start.ini",start + "[hiddenAction_plain]\nautoTrigger:if self.hp>0\n" + mount)
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        val computed = mount.replace("y=0/0","y=0/0,teamid=customTarget1.readUnitMemory('owner',type='unit').teamId")
        write("start.ini",start + test + mount.replace("y=0/0","y=0/0,teamid=self.unknown"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        for (effect in listOf(test + mount,test + computed,cannon + test + fire)) {
            for (enabled in listOf(false,true)) {
                val enable = if (enabled) "[hiddenAction_arm]\nautoTriggerOnEvent:created\naddGlobalTeamTags:guard\n" else ""
                write("start.ini",start + enable + effect)
                val audit = report()
                assertEquals(PackCompatibility.PLAYABLE_DEGRADED,audit.compatibility,audit.issues.toString())
                assertTrue(audit.issues.any { it.section == "hiddenAction_check" && "abort" in it.reason })
                val base = CombatTestContent.scenario()
                val scene = base.copy(unitDefinitions = audit.content!!.units,units=base.units.map { it.copy(typeId="flagship") })
                OfflineSandboxHost(scene).use { host ->
                    fun advance() = repeat(6) { host.advance(Step(it.toLong(),1.0,"sim-tick")) }
                    if (enabled) {
                        val failure = assertFailsWith<IllegalStateException> { advance() }
                        assertContains(failure.message.orEmpty(),"unsafe")
                        assertTrue(host.context.isClosed)
                    } else {
                        advance()
                        assertEquals(2,host.context.units.size)
                    }
                }
            }
        }
    }

    @Test fun onlyUnreachableRunawayProjectileMayBeIsolated() = fixture {
        val base = unit("flagship","isPickableStartingUnit: true") +
            "[projectile_plain]\nlife:5\n[projectile_cycle]\nspawnProjectilesOnCreate:cycle*99999(recursionLimit=99999)\n"
        for (link in listOf("[turret_a]\nprojectile:cycle","[turret_a]\nprojectile:plain\naltProjectile:cycle\naltProjectileCondition:true",
            "[hiddenAction_call]\nfireTurretXAtGround:a\nfireTurretXAtGround_withProjectile:cycle",
            "[projectile_child]\nspawnProjectilesOnHit:cycle")) {
            write("start.ini",base + link)
            assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        }
        write("start.ini",base)
        assertTrue(report().issues.any { it.severity==PackSeverity.WARNING && it.field=="spawnProjectilesOnCreate" })
        assertFalse("cycle" in pack().units.getValue("flagship").projectileTable)
    }

    @Test fun conditionalProtectionIsLocalFiniteAndReplaysAcrossCheckpoints() = fixture {
        val effect = "shield=0/0, armour += 0 / 0, hp = (0/0), maxHp=0.0/0, maxShield=0/0"
        fun load(guard: String) = write("start.ini",unit("flagship","isPickableStartingUnit: true\nmaxShield: 15") +
            "[hiddenAction_protect]\n$guard\nsetUnitStats: $effect")
        load("")
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        load("autoTrigger: if self.teamId == 0\nrequireConditional: if self.hp > 10")
        val audit = report()
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,audit.compatibility,audit.issues.toString())
        assertTrue(audit.issues.any { it.field == "setUnitStats" && "invulnerable" in it.reason })
        assertFalse(audit.issues.any { "abort" in it.reason })
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions = audit.content!!.units, units = base.units.map { it.copy(typeId = "flagship") })
        fun snapshot(ctx: SimulationContext): ByteArray = ByteArrayOutputStream().also {
            CheckpointWriter(DataOutputStream(it)).writeWorld(ctx)
        }.toByteArray()
        fun hit(ctx: SimulationContext) {
            val a = ctx.units.getValue("a")
            val before = a.shield
            ctx.combat.applyPrimitiveDamage(a,200.0,"p2",sourceId="b")
            assertEquals(80.0,a.health)
            assertEquals(before,a.shield)
            val b = ctx.units.getValue("b")
            ctx.combat.applyPrimitiveDamage(b,25.0,"p1",sourceId="a")
            assertTrue(b.health!! < 80.0)
        }
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            ctx.combat.applyPrimitiveDamage(ctx.units.getValue("a"),5.0,"p2",sourceId="b")
            assertTrue(ctx.units.getValue("a").shield < 15f)
        }
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            val recorder = ReplayRecorder(host,ReplayIdentity("test","a".repeat(64),"map:test.map"),interval=3,seed=1L)
            val frames = (0L..3L).map {
                host.advance(Step(it,1.0,"sim-tick"))
                recorder.committed()
                snapshot(ctx)
            }
            val restored = CheckpointReader(DataInputStream(frames.first().inputStream())).readWorld(scene.map,scene.unitDefinitions).context
            try {
                for (i in 1..3) {
                    restored.advance(Step(i.toLong(),1.0,"sim-tick"))
                    assertContentEquals(frames[i],snapshot(restored))
                }
                hit(restored)
            } finally { restored.close() }
            val tape = ReplayTape.decode(recorder.snapshot().encode())
            ReplayDriver(tape,scene.map,scene.unitDefinitions,-1L).use { driver ->
                for (frame in frames) {
                    driver.advance()
                    assertContentEquals(frame,snapshot(driver.host.context))
                }
                hit(driver.host.context)
            }
            hit(ctx)
        }
    }

    @Test fun guardedStatFaultIsReportedBeforePlayAndTerminatesOnlyWhenTriggered() = fixture {
        fun load(prefix: String, assignment: String = "setUnitStats: maxHp=(2-2)/0") = write("start.ini",
            unit("flagship","isPickableStartingUnit: true") + "[hiddenAction_check]\n$prefix\n$assignment")
        load("")
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        load("autoTrigger: if self.hp > 40","setResourcesWithLogic: hp=0/0")
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        for (threshold in listOf(90,40)) {
            load("autoTrigger: if self.hp > $threshold")
            val audit = report()
            assertEquals(PackCompatibility.PLAYABLE_DEGRADED,audit.compatibility,audit.issues.toString())
            assertTrue(audit.issues.any { it.file == "start.ini" && it.section == "hiddenAction_check" &&
                it.field == "setUnitStats" && it.reason.contains("0/0") })
            val base = CombatTestContent.scenario()
            val scene = base.copy(unitDefinitions = audit.content!!.units, units = base.units.map { it.copy(typeId = "flagship") })
            val init = SimulationContext.initialize(scene)
            val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
            try {
                if (threshold == 90) ctx.advance(Step(0,1.0,"sim-tick")) else {
                    val failure = assertFailsWith<IllegalStateException> { ctx.advance(Step(0,1.0,"sim-tick")) }
                    assertContains(failure.message.orEmpty(),"0/0")
                    assertTrue(ctx.isClosed)
                }
            } finally { ctx.close() }
        }
    }

    @Test fun previewFailuresWithoutStartingUnitsDoNotPoisonOtherUnits() = fixture {
        write("start.ini", unit("decor"))
        write("draft.ini", unit("draft", "showInEditor: true\ncopyFrom: unknown.inc"))
        write("dependent.ini", unit("dependent", "action_1_spawnUnits: draft"))
        val orphan = report()
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,orphan.compatibility)
        assertEquals(setOf("decor"),pack().units.keys)
        assertTrue(orphan.issues.any { it.file == "draft.ini" && it.severity == PackSeverity.WARNING })
        write("start.ini",unit("builder","canBuild_1_name: dependent"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        write("start.ini",unit("decor"))
        write("draft.ini",unit("draft","copyFrom: unknown.inc\nisPickableStartingUnit: true"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun expressionErrorsRespectProductionEdgesBeforeRejectingThePackage() = fixture {
        write("draft.ini", unit("draft", "showInEditor: true").replace("radius: 7", "radius: \${0/0}"))
        write("prototype.ini", unit("prototype", "action_1_convertTo: draft"))
        write("start.ini",unit("flagship","isPickableStartingUnit: true") + "[template_unused]\nspawnUnits: draft\n")
        write("unused.ini",unit("unused","isPickableStartingUnit: 0").replace("radius: 7","radius: \${0/0}"))
        val isolated = report()
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, isolated.compatibility, isolated.issues.toString())
        assertEquals(setOf("flagship"), pack().units.keys)
        assertTrue(isolated.issues.any { it.file == "draft.ini" && it.field == "radius" && it.section == "core" })
        write("start.ini", unit("flagship", "isPickableStartingUnit: true\ncanBuild_1_name: prototype"))
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
        write("start.ini", unit("flagship", "isPickableStartingUnit: true"))
        write("draft.ini", unit("draft", "showInEditor: true\nbuiltFrom_1_name: flagship").replace("radius: 7", "radius: \${0/0}"))
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
    }

    @Test fun signedProjectilesMoveAwayWithoutSnappingToTheirTarget() = fixture {
        val body = unit("flagship","isPickableStartingUnit:true\ntransportSlotsNeeded:-1") +
            "[attack]\ncanAttack:true\nturretSize:-2\n[turret_left]\nx:0\ny:0\n" +
            "[projectile_1]\nlife:8\ndirectDamage:-2\nspeed:-60\ntargetSpeed:-5\ntargetSpeedAcceleration:-1\n"
        write("start.ini",body)
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            val state = ctx.currentStepState
            val target = ctx.units.getValue("b")
            val p = target.position
            val round = target.definition.projectileTable.getValue("1")
            val shot = com.rustedwarfare.reforge.core.sim.runtime.MutableProjectile(
                state.nextObjectId++,"a","b",Position(p.x-20,p.y),0.0,8.0,Position(0.0,0.0),0f,round.speed,round.directDamage,
                acceleration=round.acceleration,damageModifiers=round.damageModifiers
            )
            ctx.combat.registerProjectile(shot)
            host.advance(Step(0,1.0,"sim-tick"))
            val moved = ctx.currentStepState.projectiles.first { it.objectId == shot.objectId }
            assertEquals(-61.0,moved.speed)
            assertEquals(p.x-80,moved.position.x,1e-6)
            assertEquals(0.0,moved.height)
        }
        write("start.ini",body.replace("speed:-60","speed:-Infinity"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun directBuildPrecedesReverseAndRetainsAmmoCost() = fixture {
        write("start.ini",unit("flagship","isPickableStartingUnit:true\nisBuilding:true\nnanoFactorySpeed:1")+
            "[canBuild_a]\nname:pod,pod,\npos:1\n")
        val body = unit("pod","price:10,ammo=2,energy=-1\nbuildSpeed:1") + "[builtFrom_a]\nname:flagship\npos:2"
        write("pod.ini",body)
        val option = pack().units.getValue("flagship").buildOptions.getValue("pod")
        assertEquals(1.0,option.pos)
        assertEquals(mapOf("credits" to 10.0,"ammo" to 2.0,"energy" to -1.0),option.price)
        write("pod.ini",body.replace("ammo","missing"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun nativeNamesAndOptionalListsPreserveTypedGuards() = fixture {
        val body = unit("flagship","isPickableStartingUnit: true\ntags:ship,\n@memory 1x:float\nprice:8\nbuildSpeed:1") +
            "[attack]\nattackMovement:normal\n[projectile_delivery]\nspawnUnit:\n" +
            "[projectile_other]\nspawnUnit:flagship(spawnChance=2,gridAlign=true)\n" +
            "[hiddenAction_check]\nautoTriggerOnEvent:created\nalsoTriggerAction:\ntemporarilyRemoveTags:\n" +
            "requireConditional:if self.gound and not self.underwater and not self.inwater and self.playerName!='' " +
            "and not self.isAtTopSpeed and globalSearchForFirstUnit(withTag='ship',relation='enemy') != null\n" +
            "setUnitMemory:1x=self.priceCredits\naddResourcesWithLogic:ammo=self.priceCredits"
        write("start.ini",body)
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })
        OfflineSandboxHost(scene).use { host ->
            host.advance(Step(0,1.0,"sim-tick"))
            val ctx = host.context
            assertEquals(8.0,ctx.currentStepState.slots.overlay(ctx.units.getValue("a"))?.progress?.ammo)
        }
        write("start.ini",body.replace("self.gound","self.gorund"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun nativeDelayRingsUseBoundedFollowerIndicesAndStillRejectUnknownLeaders() = fixture {
        val body = unit("flagship","isPickableStartingUnit:true") +
            "[attack]\ncanAttack:true\n[turret_left]\nx:0\ny:0\nlinkDelayWithTurret:right\ndelay:3\n" +
            "[turret_right]\nx:0\ny:0\nlinkDelayWithTurret:left\ndelay:4\n[projectile_1]\nlife:10"
        write("start.ini",body)
        val ring = pack().units.getValue("flagship").combat!!.weaponAssembly
        assertContentEquals(intArrayOf(1),ring.followerIndices[0])
        assertContentEquals(intArrayOf(0),ring.followerIndices[1])
        write("start.ini",body.replace("WithTurret:left","WithTurret:absent"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun attachmentRewardsAndMarkerPoseSurviveCheckpoint() = fixture {
        write("pod.ini",unit("pod"))
        val start = unit("flagship","isPickableStartingUnit:true") +
            "[attachment_front]\nonCreateSpawnUnitOf:pod(addResources=ammo:4)\n" +
            "[attachment_back]\nonCreateSpawnUnitOf:pod(aggressiveTeam=true)\n" +
            "[attachment_top]\nlockRotation:true\nonCreateSpawnUnitOf:\n" +
            "[hiddenAction_launch]\nautoTriggerOnEvent:created\nattachments_onlyOnSlots:top\n" +
            "attachments_addNewUnits:pod(spawnSource=createMarker(x=self.x,y=self.y,teamid=self.teamid),offsetHeight=12,offsetDir=2)"
        write("start.ini",start.replace("ammo:4","unknown:4"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        write("start.ini",start)
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=pack().units,units=base.units.map { it.copy(typeId="flagship") })
        fun verify(ctx: SimulationContext) {
            val parent = ctx.units.getValue("a")
            fun slot(index: Int) = ctx.units.getValue(parent.attachmentIds.getValue(index))
            assertEquals(4.0,ctx.currentStepState.slots.overlay(slot(1))?.progress?.ammo)
            assertEquals("neutral_hostile",slot(2).ownerPlayerId)
            assertEquals(parent.height+12,slot(3).height)
            assertEquals(2.0,slot(3).heading-parent.heading,1e-6)
        }
        OfflineSandboxHost(scene).use { host ->
            repeat(2) { host.advance(Step(it.toLong(),1.0,"sim-tick")) }
            verify(host.context)
            val bytes = ByteArrayOutputStream().also { CheckpointWriter(DataOutputStream(it)).writeWorld(host.context) }
            val ctx = CheckpointReader(DataInputStream(bytes.toByteArray().inputStream())).readWorld(scene.map,scene.unitDefinitions).context
            try {
                ctx.advance(Step(2,1.0,"sim-tick"))
                verify(ctx)
            } finally { ctx.close() }
        }
    }

    @Test fun initialOccupantAndPassengerFallbackShareASlotWithoutLosingReferences() = fixture {
        val body = unit("flagship","isPickableStartingUnit: true\nmaxTransportingUnits: 10001") +
            "[attachment_front]\naddTransportedUnits: true\nkeepWaypointsNeedingMovement: true\nonCreateSpawnUnitOf: pod\n" +
            "[placementRule_range]\nsearchDistance: Infinity\nminCount: 1\n" +
            "[projectile_spark]\nspawnProjectilesOnEndOfLife:\n"
        write("start.ini",body.replace("image: unit.png","image: unit.png\nimage_shadow: AUTO_ANIMATED"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        write("pod.ini",unit("pod"))
        val loaded = pack()
        val ship = loaded.units.getValue("flagship")
        assertEquals(10001,ship.transportSettings?.capacity)
        val base = CombatTestContent.scenario()
        val scene = base.copy(unitDefinitions=loaded.units,units=base.units.map { it.copy(typeId=ship.id) })
        OfflineSandboxHost(scene).use { host ->
            val ctx = host.context
            host.advance(Step(0,1.0,"sim-tick"))
            val child = ctx.units.getValue(ctx.units.getValue("a").attachmentIds.getValue(1))
            assertEquals("pod",child.typeId)
            assertNull(child.carriedBy)
        }
    }

    @Test fun emptyAndPassengerSlotsAreNotMissingUnitTypes() = fixture {
        val slots = "[core]\nmaxTransportingUnits: 1\n[movement]\nmovementType: LAND\nmoveSpeed: 1\n[attachment_optional]\nonCreateSpawnUnitOf: NONE\n[attachment_cargo]\naddTransportedUnits: true\n"
        write("optional.ini",unit("optional") + slots)
        val option = pack().units.getValue("optional")
        val layout = assertNotNull(option.attachmentLayout)
        assertNotNull(option.transport)
        assertTrue(layout.slots.any { it.policy?.transported == true })
        assertTrue(layout.slots.any { it.initialTypeId == "NONE" })
        write("start.ini",unit("flagship","isPickableStartingUnit: true") + slots)
        write("draft.ini",unit("draft","action_1_spawnUnits: absent"))
        assertEquals(setOf("flagship","optional"),pack().units.keys)
        write("start.ini",unit("flagship","isPickableStartingUnit: true\naction_1_spawnUnits: draft") + slots)
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
    }

    @Test fun isolateMissingTargetsOnlyAfterCheckingEverySelectedPackage() = fixture {
        write("draft.ini", unit("draft","showInEditor: true\naction_1_spawnUnits: external"))
        write("optional.ini", unit("optional","action_1_convertTo: draft"))
        val isolated = report()
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,isolated.compatibility)
        val content = assertNotNull(isolated.content)
        assertEquals(setOf("flagship"), content.units.keys)
        assertEquals(content.units.keys,content.packages.single().units.keys)
        assertEquals(content.units.keys,content.provenance.keys)
        assertTrue(isolated.issues.any { it.file == "draft.ini" && it.severity == PackSeverity.WARNING })
        val mod = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(this)).value
        fixture {
            write("mod-info.txt","[mod]\ntitle: External")
            write("start.ini",unit("external"))
            val composed = ContentLoader.composeContentPacks(listOf(pack(),mod))
            assertEquals(setOf("flagship","draft","optional","external"),
                assertIs<ContentResult.Success<LoadedContentSet>>(composed,composed.toString()).value.units.keys)
        }
        write("start.ini",unit("flagship","isPickableStartingUnit: true\naction_1_spawnUnits: optional"))
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
    }

    @Test fun boundedDivisionRejectsIndeterminateResourceValues() = fixture {
        fun load(value: String) = write("start.ini",unit("flagship","isPickableStartingUnit: true") +
            "[action_fill]\nsetResourcesWithLogic: hp=$value")
        for (bad in listOf("0/0", "(2-2)/0", "sin(0)/0", "int(0.5)/0", "min(1,0)/max(0,-1)", "select(1==1,0,1)/0", "\${0/0}", "\${sqrt(-1)/0}")) {
            load(bad)
            assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility,bad)
        }
        for (good in listOf("3/0", "-2/(3-3)", "\${1/0}")) {
            load(good)
            val audit = report()
            assertEquals(PackCompatibility.PLAYABLE_DEGRADED,audit.compatibility,audit.issues.toString())
            assertTrue(audit.issues.any { it.field == "setResourcesWithLogic" })
        }
    }

    @Test fun zeroTimingAndBuildingAliasesDoNotCancelSpawnOffsets() = fixture {
        val declaration = unit("flagship", "isPickableStartingUnit: true\ngeneration_delay: 0\nprice: 0\nbuildSpeed: 0")
            .replace("radius: 7","radius: 0").replace("maxHp: 80","maxHp: 0") +
            "[movement]\nmovementType: Building\nfallingAccelerationDead: -1\n" +
            "[action_birth]\nbuildSpeed: 0\nspawnUnits: flagship(offsety=-4)\n" +
            "isActive: self.isInWater()\nisVisible: self.timeAlive(laterThanSeconds=1) and self.customTimer(withinSeconds=3)"
        write("start.ini", declaration)
        val ship = pack().units.getValue("flagship")
        assertEquals(0.0,ship.radius)
        assertEquals(MovementType.NONE,ship.movement.type)
        assertEquals(1.0,ship.rules?.delay)
        val action = assertNotNull(ship.modActions).actions.getValue("birth")
        assertEquals(0.0,action.buildTime)
        assertEquals(-4.0,action.spawns.single().y)
        assertNotNull(action.visible)
        write("start.ini",declaration.replace("radius: 0","radius:-1\ndisplayRadius:-1\nisUnselectable:true\ndisableAllUnitCollisions:true"))
        assertEquals(0.0,pack().units.getValue("flagship").displayRadius)
        for (bad in listOf("radius: -1","generation_delay: -1","maxHp: NaN")) {
            write("start.ini", declaration.replace(bad.substringBefore(':') + ": 0",bad))
            assertNull(report().content,bad)
        }
    }

    @Test fun resourcePricesAreAppliedToProductionUnlessExplicitlyOverridden() = fixture {
        val site = unit("factory", "isBuilding: true\nisPickableStartingUnit: true\n" +
            "canBuild_1_name: tender\n[resource_fuel]\ninitialValue: 7\n[global_resource_gr]\ninitialValue: 20")
        write("start.ini",site)
        fun product(price: String) = write("boat.ini",unit("tender","price: $price\nbuildSpeed: 0.02\n[movement]\nmovementType: LAND"))
        product("gr=10, fuel=2, credits=7")
        val types = pack().units
        write("start.ini", site.replace("canBuild_1_name","productionUnits"))
        assertEquals(10.0,pack().units.getValue("factory").buildOptions.getValue("tender").price?.get("gr"))
        assertEquals(7L,types.getValue("tender").build?.price)
        assertEquals(mapOf("gr" to 10.0,"fuel" to 2.0,"credits" to 7.0),types.getValue("factory").buildOptions.getValue("tender").price)
        write("start.ini",site.replace("canBuild_1_name", "canBuild_1_price: 8\ncanBuild_1_name"))
        assertEquals(mapOf("credits" to 8.0),pack().units.getValue("factory").buildOptions.getValue("tender").price)
        for (bad in listOf("missing=10","gr=-1","gr=2,gr=3","gr=NaN")) {
            product(bad)
            assertNull(report().content,bad)
        }
    }

    @Test fun sharedImagesHaveAnExplicitCatalogAndDoNotReadPackageFiles() = fixture {
        val names = listOf(
            "light_25.png", "light_50.png", "spark.png", "blank.png",
            "white_pixel.png", "glow_sharp.png", "glow_green.png", "shockwave_normal_128.png",
            "cone_inverted_normal_128.png", "ripple.png", "ripple_normal_128.png", "lighting_charge.png",
            "lighting_charge2.png", "lightning_shock.png", "beam1.png", "beam1_start.png",
            "beam1_end.png", "beam3.png", "area_guide.png", "debug_marker.png",
            "no_icon.png", "icon_on.png", "icon_off.png", "icon_build.png",
            "icon_upgrade.png", "icon_upgrade_top.png", "icon_downgrade.png", "icon_sell_top.png",
            "icon_nuke_stockpile.png", "icon_attack_point.png", "nano_turret.png", "turret_small.png",
            "small_laser_turret.png", "small_laser_turretT2.png", "large_turret.png", "mega_tank_turret.png",
            "mega_tank_turret2.png", "experimental_tank_turret3.png",
        )
        val source = unit("flagship","isPickableStartingUnit: true").replace("unit.png","SHARED:turret_small.png") +
            "image_shadow: AUTO\n[action_go]\naddResources: hp=1\niconImage: SHARED:icon_build.png\n"
        write("start.ini",source + names.mapIndexed { i, name -> "[effect_p$i]\nimage: SHARED:$name\n" }.joinToString(""))
        val content = pack()
        val ship = content.units.getValue("flagship")
        assertEquals(38,assertNotNull(ship.visuals).effects.size)
        assertEquals("turret_small.png",ship.imagePath.fileName.toString())
        assertNotNull(ship.shadowImagePath)
        assertTrue(content.sources.none { it.path.fileName.toString() in names })
        assertIs<ContentResult.Success<*>>(content.verifyStable())
        for (bad in listOf("missing.png","../blank.png","/blank.png","icon_build.png/..")) {
            write("start.ini",source.replace("icon_build.png",bad))
            assertNull(report().content,bad)
        }
    }

    @Test fun nativeSignaturesAndTrailingBytesAreBoundToActualReferences() = fixture {
        write("abandoned.png", "unreferenced")
        for (kind in listOf("gif", "jpg", "png")) {
            sprite(kind)
            assertEquals("flagship", pack().units.keys.single())
        }
        val path = resolve("unit.png")
        val png = Files.readAllBytes(path)
        Files.write(path, png + byteArrayOf(1, 2, 3))
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report().compatibility)
        assertFails { PngImages.inspect(Files.readAllBytes(path), true) }
        Files.write(path, png.copyOf(png.size - 1))
        assertNull(report().content)
    }

    @Test fun missingAndFusedFolderNamesDegradeLocally() = fixture {
        write("mod-info.txt", "[mod]\ntitle: Harbor\n[maps]\nsourceFolder: charts/addExtraMapsForPath: true\n[music]")
        assertTrue(pack().modInfo!!.maps.isEmpty())
        assertEquals(setOf("maps", "music"), report().issues.map { it.section }.toSet())
    }

    @Test fun effectiveTemplatesAndNumberedFieldsResolveBeforeInstantiation() = fixture {
        write("base.ini", "[core]\nmass: 120\nradius: 6\n[labels]\n@global prefix: .星")
        write("empty.ini", "[core]\ndont_load: true")
        write("second.ini", "[core]\ncopyFrom: empty.ini\nname: unused")
        write("start.ini", "[core]\ncopyFrom: base.ini\nname: \${prefix} 舰-A'\nmaxHp: 3\nmaxHp: 90\n" +
            "@memory level:number\nisPickableStartingUnit: true\n[core]\nradius: \${section.maxHp/10}\n" +
            "isBuilding: true\nprice: 50\nbuildSpeed: 0.1\ndisplayText: Star\ndisplayText_zh: 星舰\ncanBuild_1_name: .侦察\ncanBuild_1_pos: 3\n" +
            "action_2_setUnitStats: hp=8\n[graphics]\nimage: unit.png")
        write("child.ini", unit(".侦察", "price: 20\nbuildSpeed: 0.2\n[movement]\nmovementType: LAND"))
        write("escort.ini", unit("护航", "price: 20\nbuildSpeed: 0.2\nbuiltFrom_2_name: .星 舰-A'\nbuiltFrom_2_pos: 4\n[movement]\nmovementType: LAND"))
        val units = pack().units
        assertEquals(3, units.size)
        val ship = units.getValue(".星 舰-A'")
        assertEquals("星舰", ship.displayTextZh)
        assertEquals(9.0, ship.radius)
        assertNotNull(ship.modActions)
        assertEquals(3.0, ship.buildOptions.getValue(".侦察").pos)
        assertEquals(4.0, ship.buildOptions.getValue("护航").pos)
        assertTrue(report().issues.count { it.severity == PackSeverity.WARNING } >= 2)
    }

    @Test fun notesCannotHideFieldsOrMalformedAssignments() = fixture {
        val source = unit("flagship", "isPickableStartingUnit: true") + "[core]\n"
        write("start.ini", source + "手写注解\n备选 方案")
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report().compatibility)
        for (bad in listOf("手写注解\nphysicsUnknown: 20", "missingSeparator", "nextDamage 20",
            "physicsUnknown: 20", "unexpectedGameplaySoundDamage: 4")) {
            write("start.ini", source + bad)
            assertNull(report().content, bad)
        }
    }

    @Test fun skipOnlyOrphansAndDecoration() = fixture {
        val active = "isPickableStartingUnit: true\nshowOnMinimap: false"
        write("start.ini", unit("flagship", active) + "extraShadowTint: teal\n[ai]\nuseAsBuilder: false")
        write("draft.ini", unit("draft", "unknownDamage: 5"))
        assertEquals(setOf("flagship"), pack().units.keys)
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report().compatibility)
        assertEquals(report().content!!.fingerprint, report().content!!.fingerprint)
        for (edge in listOf("canBuild_2_name: draft", "action_1_spawnUnits: draft", "action_2_convertTo: draft",
            "unitsSpawnedOnDeath: draft", "unknownDamage: 3")) {
            write("start.ini", unit("flagship", "$active\n$edge"))
            assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility, edge)
            assertIs<ContentResult.Failure>(ContentLoader.loadContentPack(this))
        }
    }

    @Test fun packageSoundCandidatesCarryVolumeAndUseBoundedPaths() = fixture {
        val audio = java.io.ByteArrayOutputStream()
        val format = javax.sound.sampled.AudioFormat(8000f, 16, 1, true, false)
        javax.sound.sampled.AudioInputStream(ByteArray(200).inputStream(), format, 100).use {
            javax.sound.sampled.AudioSystem.write(it, javax.sound.sampled.AudioFileFormat.Type.WAVE, audio)
        }
        Files.write(resolve("bell.wav"), audio.toByteArray())
        fun sound(value: String) = write("start.ini", unit("flagship", "isPickableStartingUnit: true\ndeath_sound: $value"))
        sound("bell.wav:0.6, ROOT:bell.wav:0.2")
        val loaded = pack()
        val candidates = assertNotNull(loaded.units.getValue("flagship").deathSound).nativeChoices
        assertEquals(listOf(.6f, .2f), candidates.map { it.volume })
        assertEquals(listOf(100, 100), candidates.map { it.file?.frames })
        Files.write(resolve("sample.ogg"), audio.toByteArray())
        sound("sample.ogg:0.25")
        assertEquals(.25f, pack().units.getValue("flagship").deathSound!!.nativeChoices.single().volume)
        val unsupported = audio.toByteArray().apply { this[34] = 8 }
        Files.write(resolve("other.wav"), unsupported)
        sound("other.wav, bell.wav:0.6")
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report().compatibility)
        assertEquals(.6f, pack().units.getValue("flagship").deathSound!!.nativeChoices.single().volume)
        sound("bell.wav:0.6")
        Files.write(resolve("bell.wav"), audio.toByteArray() + byteArrayOf(3,4))
        assertTrue(report().issues.any { it.severity == PackSeverity.WARNING && "RIFF" in it.reason })
        pack()
        Files.write(resolve("bell.wav"), audio.toByteArray().dropLast(2).toByteArray())
        assertNull(report().content)
        Files.write(resolve("bell.wav"), byteArrayOf(1))
        assertIs<ContentResult.Failure>(loaded.verifyStable())
        assertNull(report().content)
        for (bad in listOf("bell.wav:NaN", "ROOT:../bell.wav", "missing.ogg")) {
            sound(bad)
            assertNull(report().content)
        }
    }

    @Test fun mapsAttachmentsAndReverseBuildersKeepInvalidUnitsActive() = fixture {
        val bad = unit("draft", "physicsUnknown: 5")
        write("draft.ini", bad)
        for (edge in listOf("[attachment_a]\nonCreateSpawnUnitOf: draft", "[projectile_1]\nspawnUnit: draft",
            "[action_more]\nproduceUnits: draft", "[action_more]\naddUnitsIntoTransport: draft",
            "[action_more]\nwhenBuilding_temporarilyConvertTo: draft")) {
            write("start.ini", unit("flagship", "isPickableStartingUnit: true") + edge)
            assertTrue(report().issues.any { it.field == "physicsUnknown" && it.severity == PackSeverity.ERROR }, edge)
        }
        write("start.ini", unit("flagship", "isPickableStartingUnit: true"))
        write("draft.ini", unit("draft", "builtFrom_1_name: flagship\nphysicsUnknown: 4"))
        assertNull(report().content)
        write("draft.ini", bad)
        Files.createDirectory(resolve("maps"))
        write("maps/harbor.tmx", """<map><objectgroup name="unitObjects"><object><properties>
            <property value="draft" name="customUnit"/></properties></object></objectgroup></map>""")
        write("mod-info.txt", "[mod]\ntitle: Harbor\n[maps]\nsourceFolder: maps")
        assertNull(report().content)
    }

    @Test fun laterUnitOverridesBySortedPathAndLocalTemplatesStayPrivate() = fixture {
        write("z.ini", "[core]\nname: flagship\n@copyFromSection: hull\n[graphics]\nimage: unit.png\n" +
            "[hull]\n@define size: 6\nmass: 10\nmaxHp: 140\nradius: \${int(size * 1.2)}")
        val unit = pack().units.getValue("flagship")
        assertEquals(140.0, unit.maximumHealth)
        assertEquals(7.0, unit.radius)
        assertTrue(report().issues.any { it.field == "name" && it.severity == PackSeverity.WARNING })
    }

    @Test fun deferredBuilderExpressionsRetainNativeArithmetic() = fixture {
        write("start.ini", unit("yard", "isBuilding: true\nprice: 80\nbuildSpeed: 0.1"))
        val base = pack()
        val core = LoadedContentPack(base.root, base.manifest, CoreModCatalog.CORE_PACK_ID, "Base", base.units, emptyList())
        for (value in listOf("0/0","1/0")) {
            write("start.ini",unit("helper","builtFrom_1_name: yard\nbuiltFrom_1_isVisible: if $value > 0\n" +
                "price: 40\nbuildSpeed: 0.1\n[movement]\nmovementType: LAND"))
            val mod = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(this)).value
            val result = ContentLoader.composeContentPacks(listOf(mod,core))
            if (value == "0/0") assertIs<ContentResult.Failure>(result)
            else assertTrue(assertIs<ContentResult.Success<LoadedContentSet>>(result).value.packages.any {
                it.degradation.any { issue -> issue.reason.contains("saturates") }
            })
        }
    }

    @Test fun zeroRadiusBuildingCanEnterScenario() = fixture {
        write("start.ini",unit("yard","isBuilding: true\nisPickableStartingUnit: true").replace("radius: 7","radius: 0"))
        val base = com.rustedwarfare.reforge.core.sim.CombatTestContent.scenario()
        val init = com.rustedwarfare.reforge.core.sim.SimulationContext.initialize(base.copy(unitDefinitions = base.unitDefinitions + pack().units))
        assertIs<com.rustedwarfare.reforge.core.sim.InitResult.Accepted>(init,init.toString()).context.close()
    }

    @Test fun reverseBuildAlsoExtendsAnImmutableBaseInComposition() = fixture {
        val api = com.rustedwarfare.reforge.core.content.internal.ContentPackComposer
        write("start.ini", unit("helper", "builtFrom_1_name: yard\nprice: 40\nbuildSpeed: 0.1\n[movement]\nmovementType: LAND"))
        val mod = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(this)).value
        write("start.ini", unit("yard", "isBuilding: true\nprice: 80\nbuildSpeed: 0.1"))
        val base = pack()
        val core = LoadedContentPack(base.root, base.manifest, CoreModCatalog.CORE_PACK_ID, "Base", base.units, emptyList())
        val merged = api.compose(listOf(mod, core), this)
        assertEquals(listOf("helper"), merged.units.getValue("yard").production?.unitTypeIds)
        assertNull(core.units.getValue("yard").production)
        val override = api.compose(listOf(base, core), this)
        assertEquals(listOf(core.id), override.provenance.getValue("yard").replacedPackageIds)
    }

    @Test fun reverseBuildNeverOverwritesExplicitOrPriorEdges() = fixture {
        fun link(file: String) = write("$file.ini", unit(file, "price: 2\nbuildSpeed: 0.1\nbuiltFrom_1_name: mid\n[movement]\nmovementType: LAND"))
        link("a")
        link("z")
        write("mid.ini", unit("mid", "isBuilding: true\nprice: 4\nbuildSpeed: 0.1\nbuiltFrom_1_name: flagship"))
        assertEquals(setOf("a", "z"), pack().units.getValue("mid").buildOptions.keys)
        write("mid.ini", unit("mid", "isBuilding: true\nprice: 4\nbuildSpeed: 0.1\nbuiltFrom_1_name: flagship") +
            "[canBuild_@reverse_4]\nname: a\nunknownDamage: 2")
        assertTrue(report().issues.any { it.field == "unknownDamage" && it.severity == PackSeverity.ERROR })
    }

    @Test fun fullyShadowedAnonymousParentAndDetachedAbstractInputAreNotUnits() = fixture {
        write("base.ini", "[core]\nmass: 10")
        write("start.ini", unit("ordinary", "copyFrom: base.ini"))
        assertEquals(PackCompatibility.PERFECT, report().compatibility)
        write("start.ini", unit("ordinary", "copyFrom: base.ini,"))
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED, report().compatibility)
        write("guide.ini", "[core]\ndont_load: true\nsampleKey  Documentation only")
        assertEquals(setOf("ordinary"), pack().units.keys)
        write("start.ini", unit("ordinary", "copyFrom: guide.ini\ndont_load: false"))
        assertNull(report().content)
        write("start.ini", unit("ordinary", "copyFrom: base.ini"))
        write("abstract.ini", "[core]\ndont_load: true\ncopyFrom: missing.template")
        assertEquals(setOf("ordinary"), pack().units.keys)
        write("start.ini", unit("ordinary", "copyFrom: abstract.ini\ndont_load: false"))
        assertNull(report().content)
    }

    @Test fun apostropheIsPartOfAnUnquotedUnitName() = fixture {
        write("escort.ini", unit("O'Brien"))
        write("start.ini", unit("flagship", "isPickableStartingUnit: true\naction_1_spawnUnits: O'Brien(offsetX=5), O'Brien\naction_1_produceUnits: O'Brien"))
        val action = pack().units.getValue("flagship").modActions!!.actions.getValue("1")
        assertEquals(List(3) { "O'Brien" }, action.spawns.map { it.type })
    }

    @Test fun noneClearsReverseDependencyAndOptionalHintsRemainDiagnosed() = fixture {
        write("base.template",unit("base","builtFrom_1_name: missing\nbuiltFrom_1_pos: 0.5"))
        val flag = "copyFrom: base.template\nisPickableStartingUnit: true\nbuiltFrom_1_name: NONE"
        write("start.ini",unit("flagship",flag))
        assertNotNull(report().content)
        write("start.ini",unit("flagship",flag + "\nsoundOnMoveOrder: ping.ogg\nshowOnMinimapToEnemies: false") +
            "[attack]\nshowRangeUIGuide: true")
        val hints = report()
        assertEquals(PackCompatibility.PLAYABLE_DEGRADED,hints.compatibility,hints.issues.toString())
        for (key in listOf("soundOnMoveOrder","showOnMinimapToEnemies","showRangeUIGuide"))
            assertTrue(hints.issues.any { it.field == key })
        write("start.ini",unit("flagship",flag + "\nbuiltFrom_1_unknownPrice: 1"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
        write("start.ini",unit("flagship",flag + "\nunknownPrice: 1"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun danglingReverseBuildIsQuarantinedOnlyWhileUnreachable() = fixture {
        write("draft.ini", unit("draft", "builtFrom_1_pos: 1"))
        assertEquals(setOf("flagship"), pack().units.keys)
        assertTrue(report().issues.any { it.file == "draft.ini" && it.severity == PackSeverity.WARNING })
        write("start.ini", unit("flagship", "isPickableStartingUnit: true\naction_1_spawnUnits: draft"))
        assertEquals(PackCompatibility.BLOCKED_ERROR, report().compatibility)
    }

    @Test fun longPoseIsSparseAndScaledTimeMustBeFinite() = fixture {
        fun save(multiplier: String) = write("start.ini",unit("flagship","isPickableStartingUnit: true") +
            "[animation_idle]\nonActions: idle\nKeyframeTimeScale: $multiplier\nbody_100000s: {dir:0}\n")
        save("1")
        val clip = assertNotNull(pack().units.getValue("flagship").visuals).animations.single()
        assertEquals(6000000f,clip.duration)
        assertEquals(1,clip.tracks.single().keys.size)
        save("3e38")
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun blankArmKeepsItsDecalAnchorWithoutAFile() = fixture {
        fun scenario(image: String) = write("start.ini",unit("flagship","isPickableStartingUnit: true") +
            "[arm_1]\nx: 30\ny: 10\nimage_end: $image\n[decal_mark]\nimage: unit.png\nbasePositionFromLegEnd: arm1\n")
        scenario("SHARED:blank.png")
        val rig = assertNotNull(pack().units.getValue("flagship").visuals)
        assertEquals(30f,rig.limbs.single().x)
        assertNull(rig.limbs.single().image)
        assertEquals("arm1",rig.decals.single().anchor)
        scenario("SHARED:other.png")
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun abstractParentDoesNotDisableItsDescendants() = fixture {
        write("parent.ini",unit("parent","dont_load: true"))
        write("mid.template","[core]\ncopyFrom: parent.ini\n")
        write("start.ini","[core]\ncopyFrom: mid.template\nname: flagship\nisPickableStartingUnit: true")
        assertEquals(setOf("flagship"),pack().units.keys)
        write("parent.ini",unit("parent","dont_load: true\nunknownPower: true"))
        assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility)
    }

    @Test fun validateCapabilitiesAndTreatZeroFitAsUnscaled() = fixture {
        for (key in listOf("nanoRangeForRepair: broken","nanoRangeForReclaim: 40",
                "transportUnitsBlockOtherTransports: maybe","transportUnitsOnTeamChangeKeepCurrentTeam: true")) {
            write("start.ini",unit("flagship","isPickableStartingUnit: true\n$key"))
            assertEquals(PackCompatibility.BLOCKED_ERROR,report().compatibility,key)
        }
    }

    @Test fun zeroFitKeepsImageScaleAndLongSparseKeysStayFinite() = fixture {
        write("start.ini",unit("flagship") + "scaleImagesTo: 0\nimageScale: 1.5\n")
        assertEquals(1.5,pack().units.getValue("flagship").imageScale)
        write("start.ini",unit("flagship") + "[animation_pose]\nbody_1000000s: {dir:0}\n")
        assertEquals(60_000_000f,pack().units.getValue("flagship").visuals!!.animations.single().duration)
    }

}
