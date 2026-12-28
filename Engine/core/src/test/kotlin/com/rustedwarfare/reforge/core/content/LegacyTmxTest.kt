package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointReader
import com.rustedwarfare.reforge.core.sim.checkpoint.CheckpointWriter
import com.rustedwarfare.reforge.core.sim.checkpoint.readWorld
import com.rustedwarfare.reforge.core.sim.checkpoint.writeWorld
import com.rustedwarfare.reforge.core.sim.replay.*
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.util.zip.ZipInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LegacyTmxTest {

    private fun writeFakePng(path: Path, width: Int, height: Int) {
        DataOutputStream(Files.newOutputStream(path)).use { out ->
            out.writeLong(0x89504E470D0A1A0AuL.toLong())
            out.writeInt(13)
            out.writeInt(0x49484452)
            out.writeInt(width)
            out.writeInt(height)
            out.writeByte(8)
            out.writeByte(6)
            out.writeByte(0)
            out.writeByte(0)
            out.writeByte(0)
        }
    }

    private fun encodeZlibBase64(gids: IntArray): String {
        val raw = ByteBuffer.allocate(gids.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (g in gids) raw.putInt(g)
        val compressed = ByteArrayOutputStream().use { baos ->
            DeflaterOutputStream(baos).use { it.write(raw.array()) }
            baos.toByteArray()
        }
        return Base64.getEncoder().encodeToString(compressed)
    }

    private fun fixture(body: String, run: (Path) -> Unit) {
        val dir = Files.createTempDirectory("mission")
        try {
            writeFakePng(dir.resolve("sheet.png"), 20, 20)
            val source = dir.resolve("mission.tmx")
            Files.write(source, """
                <map orientation="orthogonal" width="20" height="20" tilewidth="20" tileheight="20">
                  <tileset firstgid="1" name="sheet" tilewidth="20" tileheight="20" tilecount="1" columns="1">
                    <image source="sheet.png" width="20" height="20"/>
                  </tileset>
                  <layer name="Ground" width="20" height="20">
                    <data encoding="base64" compression="zlib">${encodeZlibBase64(IntArray(400) { 1 })}</data>
                  </layer>
                  $body
                </map>
            """.trimIndent().toByteArray())
            run(source)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun inlineAtlasTravelsWithBothMemoryAndExportedMaps() = fixture("") { path ->
        val bytes = ByteArrayOutputStream().also {
            val image = java.awt.image.BufferedImage(20,20,java.awt.image.BufferedImage.TYPE_INT_ARGB)
            check(javax.imageio.ImageIO.write(image,"png",it))
        }.toByteArray()
        val encoded = Base64.getEncoder().encodeToString(bytes).chunked(32).joinToString("\n")
        val original = Files.readString(path).replace("sheet.png","missing.png")
        fun save(property: String) {
            Files.writeString(path,original.replace("<image ","<properties>$property</properties><image "))
        }
        val body = """<property name="embedded_png">$encoded</property>"""
        for (property in listOf(body,"""<property name="embedded_png" value="$encoded"/>""")) {
            save(property)
            val plain = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(path)).value
            assertContentEquals(bytes,plain.tileSets.single().embeddedImageBytes())
            val memory = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(path)).value
            assertContentEquals(bytes,memory.defaultSubWorld.map.tileSets.single().embeddedImageBytes())
        }
        val dest = path.resolveSibling("export.map")
        MapPackageTranspiler.transpile(path,dest,MapPackageOutputFormat.ZIP)
        val packed = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(dest)).value
        assertContentEquals(bytes,packed.defaultSubWorld.map.tileSets.single().embeddedImageBytes())
        assertTrue(Files.notExists(path.resolveSibling("missing.png")))
        for (bad in listOf(body+body,body.replace(encoded,"!?"),body.replace(encoded,encoded.take(40)))) {
            save(bad)
            assertIs<ContentResult.Failure>(ContentLoader.loadMap(path))
        }
    }

    @Test
    fun pointRotationGeometryAndPackageParity() = fixture("""
        <objectgroup name="unitObjects">
          <object x="100" y="100" width="20" height="20" rotation="45"><properties>
            <property name="unit" value="tank"/><property name="team" value="0"/>
          </properties></object>
        </objectgroup>
        <objectgroup name="Triggers">
          <object name="map_info"><properties><property name="winCondition" value="mainBuilings"/></properties></object>
          <object name="watch" type="unitDetect" x="60" y="60" width="100" height="100"><ellipse/></object>
          <object name="end" type="objective" x="40" y="40"><polygon points="0,0 10,0 10,10"/><properties>
            <property name="activatedBy" value="watch"/><property name="text" value="Secure"/>
          </properties></object>
        </objectgroup>
    """) { path ->
        val read = ContentLoader.loadMapPackage(path)
        if (read is ContentResult.Failure) error(read.error.describe())
        val direct = assertIs<ContentResult.Success<LoadedMapPackage>>(read).value
        val file = path.resolveSibling("mission.map")
        MapPackageTranspiler.transpile(path, file, MapPackageOutputFormat.ZIP)
        val disk = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(file)).value
        val map = direct.defaultSubWorld.map
        assertEquals(disk.defaultSubWorld.objects, map.mapObjects)
        assertEquals(disk.defaultSubWorld.map.scriptSources, map.scriptSources)
        assertTrue(map.scriptSources.values.any { "15t" in it })
        assertEquals("unit", map.mapObjects.first().kind.wireName)
        assertEquals(110.0, map.startingUnits.single().worldX)
        assertEquals(-45.0, assertIs<MapObjectShape.Point>(map.mapObjects.first().shape).rotation)
        assertIs<MapObjectShape.Ellipse>(map.mapObjects[1].shape)
        assertIs<MapObjectShape.Polygon>(map.mapObjects.last().shape)
    }

    @Test
    fun unsupportedDefaultWaves() = fixture("""
        <objectgroup name="Triggers"><object name="map_info"><properties>
          <property name="type" value="survival"/><property name="survivalWaves" value="true"/>
        </properties></object></objectgroup>
    """) { path ->
        val err = assertIs<ContentResult.Failure>(ContentLoader.loadMap(path)).error
        assertEquals(ContentErrorCode.UNSUPPORTED_FEATURE, err.code)
        assertTrue("survivalWaves" in err.toString())
    }

    @Test
    fun noMissionNoScript() = fixture("") { path ->
        assertTrue(assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(path)).value.scriptSources.isEmpty())
    }

    private fun obj(name: String, type: String, vararg fields: String, x: Int = 30, y: Int = 30): String {
        val props = fields.joinToString("") {
            """<property name="${it.substringBefore('=')}" value="${it.substringAfter('=')}"/>"""
        }
        return """<object name="$name" type="$type" x="$x" y="$y" width="120" height="120"><properties>$props</properties></object>"""
    }

    private fun mission() = buildString {
        appendLine("""<objectgroup name="unitObjects">""")
        appendLine(obj("first", "", "unit=tank", "team=0"))
        appendLine(obj("second", "", "unit=tank", "team=1", x = 260, y = 260))
        appendLine("""</objectgroup><objectgroup name="Triggers">""")
        appendLine(obj("map_info", "", "winCondition=requiredObjectives"))
        appendLine(obj("seat", "team_info", "team=1", "disableAi=true"))
        appendLine(obj("watch", "unitDetect", "team=0", "unitType=tank", "onlyIdle=true", "minUnits=1", "maxUnits=1"))
        appendLine(obj("flag", "teamTags", "team=0", "addTeamTags=start", "activatedBy=watch"))
        appendLine(obj("seen", "teamTagDetect", "team=0", "teamTag=start"))
        appendLine(obj("later", "basic", "delay=1s"))
        appendLine(obj("funds", "changeCredits", "team=0", "set=200", "activatedBy=seen,later", "repeatCount=1"))
        appendLine(obj("payout", "changeCredits", "team=0", "add=17", "warmup=250ms", "repeatDelay=15t",
            "activatedBy=seen", "repeatCount=3"))
        appendLine(obj("wave", "unitAdd", "spawnUnits=tank*2(falling=true,offsetX=5,offsetRandomY=2),builder(spawnChance=0)",
            "team=0", "activatedBy=seen", "delay=500", "allToActivate=true", x=150))
        appendLine(obj("look", "moveCamera", "activatedBy=wave", "team=0"))
        appendLine(obj("marker", "mapText", "text=Wave", "textColor=#ffaa00", "activatedBy=wave"))
        appendLine(obj("goal", "point", x=230))
        appendLine(obj("go", "move", "team=0", "target=goal", "activatedBy=wave"))
        appendLine(obj("temporary", "objective", "text=First", "activatedBy=seen", "deactivatedBy=later"))
        appendLine(obj("timed", "objective", "text=Second", "delay=250", "resetActivationAfter=500", "repeatCount=1"))
        appendLine(obj("third", "objective", "text=Third", "activatedBy=later,seen", "allToActivate=true"))
        appendLine(obj("clean", "unitRemove", "team=0", "delay=1250", x=150))
        appendLine(obj("clear", "teamTags", "removeTeamTags=start", "team=0", "delay=1250"))
        appendLine("</objectgroup>")
    }

    @Test
    fun orderedGraphAndStrippedRoundTripEveryStep() = fixture(mission()) { path ->
        val file = path.resolveSibling("mission.map")
        MapPackageTranspiler.transpile(path, file, MapPackageOutputFormat.ZIP)
        fun load(p: Path) = when (val res = ContentLoader.loadMapPackage(p)) {
            is ContentResult.Success -> res.value
            is ContentResult.Failure -> error(res.error.describe())
        }
        val pkg = load(path)
        fun canonicalStateDigest(ctx: SimulationContext): String {
            val st = ctx.currentStepState
            val rules = st.dynamicRules
            val rt = rules.currentScriptRuntimeStateOrNull()
            val rng = rules.currentMapLogicRngOrNull()
            val sb = StringBuilder()
            sb.append("step=").append(ctx.stepIndex).append('|')
            for (sw in ctx.rootScenario!!.effectiveSubWorlds()) {
                val swSt = st.subWorlds?.get(sw.worldId)?.state ?: st
                sb.append("W:").append(sw.worldId)
                    .append(":pz=").append(swSt.playableZoneMask?.revision ?: -1L)
                    .append(":td=").append(swSt.tileDeltaTable.revision)
                    .append(":tdN=").append(swSt.tileDeltaTable.deltas().size)
                    .append(":wt=").append(rules.worldTextTableFor(sw.worldId).values().joinToString(",") { "${it.id}=${it.rawText}" })
                for (u in swSt.units.values.sortedBy { it.unitId }) {
                    sb.append(";u=").append(u.unitId)
                        .append('@').append(u.worldId)
                        .append(':').append(u.ownerPlayerId)
                        .append(':').append(u.position.x.toRawBits()).append(',').append(u.position.y.toRawBits())
                        .append(':').append((u.health ?: -1.0).toRawBits())
                        .append(":height=").append(u.height.toRawBits()).append(":heading=").append(u.heading.toRawBits())
                        .append(":tags=").append(st.scriptSidecar.tagsOf(u.unitId).sorted().joinToString("+"))
                }
                sb.append('|')
            }
            sb.append("st=").append(rules.screenTextValues().joinToString(",") { "${it.id}=${it.rawText}" })
            sb.append("|obj=").append(rules.objectivesSnapshot().joinToString(",") { "${it.id}:${it.status}:${it.text}" })
            sb.append("|rng=").append(rng?.s0).append(',').append(rng?.s1)
            sb.append("|vm=").append(rt?.status).append(':').append(rt?.stateValues?.joinToString(",") { it.formatForText() })
            sb.append("|tags=").append(st.modBus?.teamTags).append("|credits=").append(st.productionLedger?.balances)
            sb.append("|result=").append(st.matchRuntime?.outcomeKind)
            return sb.toString()
        }

        fun checkpoint(host: OfflineSandboxHost) = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { CheckpointWriter(it).writeWorld(host.context, host = host) }
        }.toByteArray()
        val golden = mutableMapOf<Long, String>()
        lateinit var tape: ReplayTape
        lateinit var save: ByteArray
        val direct = scenario(pkg)
        OfflineSandboxHost(direct, false).use { host ->
            val rec = ReplayRecorder(host, ReplayIdentity("mission", "a".repeat(64), "tmx:mission.tmx"), interval = 37)
            OfflineSandboxHost(scenario(load(file)), false).use { disk ->
                for (tick in 0L..105L) {
                    val step = Step(tick, 1.0, "sim-tick")
                    host.advance(step)
                    disk.advance(step)
                    rec.committed()
                    val digest = canonicalStateDigest(host.context)
                    golden[tick] = digest
                    assertEquals(digest, canonicalStateDigest(disk.context), "disk tick $tick")
                    val state = host.context.currentStepState
                    val rules = state.dynamicRules
                    val units = state.subWorlds?.get("main")?.state?.units ?: state.units
                    assertTrue(rules.isAiDisabled("p2", false))
                    assertEquals(when (tick) {
                        in 0L..14L -> 100L
                        in 15L..29L -> 200L
                        in 30L..44L -> 217L
                        in 45L..59L -> 234L
                        else -> 251L
                    }, state.productionLedger!!.balances["p1"], "funds $tick $digest")
                    when (tick) {
                        15L -> {
                            assertEquals(2, units.size)
                            assertEquals(2, rules.objectivesSnapshot().count { it.status.name == "COMPLETED" })
                        }
                        30L -> {
                            assertEquals(4, units.size, digest)
                            assertEquals(2, units.values.count { it.height == 170.0 })
                            val span = rules.worldTextTableFor("main").values().single().spans.single()
                            assertEquals("Wave", span.text)
                            assertEquals(0xffaa00, span.colorRgb)
                            assertTrue(state.nextCameraCueSeq > 1)
                        }
                        37L -> {
                            assertTrue(units.getValue("u0").position.x > 90.0)
                            save = checkpoint(host)
                            assertContentEquals(save, checkpoint(disk))
                        }
                        45L, 60L -> assertEquals(1, rules.objectivesSnapshot().count { it.status.name == "COMPLETED" })
                        75L -> {
                            assertTrue(units.size <= 2)
                            assertTrue(state.modBus!!.teamTags["p1"].isNullOrEmpty())
                        }
                    }
                    assertTrue(state.matchRuntime?.winningPlayerIds.isNullOrEmpty())
                }
            }
            tape = ReplayTape.decode(rec.snapshot().withEmbeddedScenario(direct).encode())
        }
        val embedded = requireNotNull(tape.embeddedMapPackage())
        ZipInputStream(ByteArrayInputStream(tape.rawEmbeddedStrippedZipForTest()!!)).use { zip ->
            val names = generateSequence { zip.nextEntry?.name }.toList()
            assertTrue(names.none { it.endsWith(".png") } && "scripts/effects.rwcmd" in names)
        }
        ReplayDriver(tape, embedded, defs, targetStep = -1L).use { driver ->
            while (!driver.ended) {
                driver.advance()
                val ctx = driver.host.context
                assertEquals(golden[ctx.stepIndex], canonicalStateDigest(ctx), "replay ${ctx.stepIndex}")
            }
        }
        val restored = DataInputStream(ByteArrayInputStream(save)).use { CheckpointReader(it).readWorld(embedded, defs) }
        restored.host!!.use { host ->
            for (tick in 38L..105L) {
                host.advance(Step(tick, 1.0, "sim-tick"))
                assertEquals(golden[tick], canonicalStateDigest(host.context), "restore $tick")
            }
        }
    }

    private val defs by lazy { (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units }

    private fun scenario(input: LoadedMapPackage, enemy: String = "c_tank"): Scenario {
        val units = input.defaultSubWorld.map.startingUnits.mapIndexed { i, u ->
            UnitSpawn("u$i", "p${i + 1}", if (i == 0) "c_tank" else enemy, Position(u.worldX, u.worldY), 0.0, worldId = "main")
        }
        return Scenario.fromMapPackage(
            "mission", input, defs, listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)), units,
            CoordinateModel("screen-plane", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("fixed-sim-tick", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(6.0, 6.0), combatContract = CombatContract(123, -1, mapOf("u0" to 8L, "u1" to 9L), 10L),
            economyContract = EconomyContract(mapOf("p1" to 100L, "p2" to 1500L)),
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX),
        )
    }
    @Test
    fun authoritativeVictoryFiltersAndUnboundedRepeat() {
        for ((win, expected) in mapOf(
            "none" to false, "allUnitsAndBuildings" to false, "allBuildings" to false,
            "mainBuildings" to true, "mainBuilings" to true, "commandCenter" to true, "requiredObjectives" to true,
        )) {
            val body = buildString {
                appendLine("""<objectgroup name="unitObjects">""")
                appendLine(obj("first", "", "unit=tank", "team=0"))
                appendLine(obj("second", "", "unit=turret", "team=1", x = 250, y = 250))
                appendLine("""</objectgroup><objectgroup name="Triggers">""")
                appendLine(obj("map_info", "", "winCondition=$win"))
                appendLine(obj("defense", "unitDetect", "onlyMainBuildings=true", "team=1", x = 250, y = 250))
                appendLine(obj("defended", "objective", "activatedBy=defense", "text=Hold"))
                appendLine(obj("income", "changeCredits", "team=0", "add=2", "repeatDelay=250"))
                appendLine("</objectgroup>")
            }
            fixture(body) { path ->
                val pkg = (ContentLoader.loadMapPackage(path) as ContentResult.Success).value
                OfflineSandboxHost(scenario(pkg, "c_turret_t1"), false).use { host ->
                    for (tick in 0L..if (expected) 15L else 75L) host.advance(Step(tick, 1.0, "sim-tick"))
                    val state = host.context.currentStepState
                    assertEquals("COMPLETED", state.dynamicRules.objectivesSnapshot().single().status.name, win)
                    assertEquals(expected, "p1" in state.matchRuntime?.winningPlayerIds.orEmpty(), win)
                    if (!expected) assertEquals(110L, state.productionLedger!!.balances["p1"])
                }
            }
        }
    }

    @Test
    fun invalidGraphOrGameplayOptionsFailAtLoad() {
        for (node in listOf(
            obj("bad", "unitAdd", "team=0", "spawnUnits=tank(futureMode=1)"),
            obj("bad", "basic", "activatedBy=missing"),
            obj("bad", "basic", "repeatCount=0"),
            obj("bad", "futureEffect", "team=0"),
            obj("bad", "unitDetect", "futurePredicate=true"),
        )) {
            fixture("""<objectgroup name="Triggers">$node</objectgroup>""") {
                assertIs<ContentResult.Failure>(ContentLoader.loadMap(it))
            }
        }
    }

    @Test
    fun resetKeepsSatisfiedWarmupAndMissingTeamTagNeverBroadensRemoval() {
        val body = battle("none", obj("grant", "changeCredits", "team=0", "add=1", "warmup=250ms", "resetActivationAfter=250ms"))
        fixture(body) { path ->
            val pkg = (ContentLoader.loadMapPackage(path) as ContentResult.Success).value
            OfflineSandboxHost(scenario(pkg), false).use { host ->
                val ctx = host.context
                host.advance(Step(0, 1.0, "sim-tick"))
                val parsed = com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser.parse("/remove @e[owner=p1,team_tag=missing]")
                val command = assertIs<com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult.Parsed>(parsed).command
                ctx.worldPrimitives.execute(command, 0L)
                assertTrue(ctx.currentStepState.units.getValue("u0").alive)
                for (tick in 1L..60L) {
                    host.advance(Step(tick, 1.0, "sim-tick"))
                    assertEquals(100L + (tick / 15 - 1).coerceAtLeast(0L), ctx.currentStepState.productionLedger!!.balances["p1"])
                }
            }
        }
    }

    private fun battle(win: String, effects: String) = buildString {
        appendLine("""<objectgroup name="unitObjects">""")
        appendLine(obj("first", "", "unit=tank", "team=0"))
        appendLine(obj("second", "", "unit=tank", "team=1", x = 250, y = 250))
        appendLine("""</objectgroup><objectgroup name="Triggers">""")
        appendLine(obj("map_info", "", "type=mission", "winCondition=$win"))
        appendLine(effects)
        appendLine("</objectgroup>")
    }

    @Test
    fun defeatAndSimultaneousVictoryRespectAllies() {
        val remove = obj("lose", "unitRemove", "team=0")
        val both = remove + obj("win", "unitRemove", "team=1", x = 250, y = 250)
        for ((effects, expected) in listOf(remove to "p2", both to "p1")) {
            fixture(battle("allUnitsAndBuildings", effects)) { path ->
                val pkg = (ContentLoader.loadMapPackage(path) as ContentResult.Success).value
                OfflineSandboxHost(scenario(pkg), false).use { host ->
                    for (tick in 0L..15L) host.advance(Step(tick, 1.0, "sim-tick"))
                    assertEquals(setOf(expected), host.context.currentStepState.matchRuntime!!.winningPlayerIds)
                }
            }
        }
        fixture(battle("none", remove)) { path ->
            val pkg = (ContentLoader.loadMapPackage(path) as ContentResult.Success).value
            val input = scenario(pkg)
            OfflineSandboxHost(input.copy(players = input.players.map { it.copy(teamId = "friends") }), false).use { host ->
                for (tick in 0L..15L) host.advance(Step(tick, 1.0, "sim-tick"))
                assertEquals(MatchOutcomeKind.ONGOING, host.context.currentStepState.matchRuntime!!.outcomeKind)
            }
        }
    }

    @Test
    fun defeatTargetsWholeAlliance() {
        val effects = obj("lose", "unitRemove", "team=0") + obj("ally", "unitRemove", "team=1", x = 250, y = 250)
        fixture(battle("allUnitsAndBuildings", effects)) { path ->
            val pkg = (ContentLoader.loadMapPackage(path) as ContentResult.Success).value
            val base = scenario(pkg)
            val input = base.copy(
                players = base.players.map { it.copy(teamId = "A") } + Player("p3", PlayerControl.NONE, "B"),
                units = base.units + UnitSpawn("u2", "p3", "c_tank", Position(310.0, 90.0), 0.0, worldId = "main"),
                combatContract = CombatContract(123, -1, mapOf("u0" to 8L, "u1" to 9L, "u2" to 10L), 11L),
                economyContract = EconomyContract(mapOf("p1" to 100L, "p2" to 1500L, "p3" to 100L)),
            )
            OfflineSandboxHost(input, false).use { host ->
                for (tick in 0L..15L) host.advance(Step(tick, 1.0, "sim-tick"))
                val result = host.context.currentStepState.matchRuntime!!
                assertEquals(setOf("p3"), result.winningPlayerIds)
                assertEquals("B", result.winningTeamId)
            }
        }
    }
}
