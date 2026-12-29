package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.ContentErrorCode
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectPropValue
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveRegistry
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngP040004RwcmdCompilerAndRwhTest {

    @Test
    fun campaignButtonsAndStagesHaveTypedBindingsAndDeclaredTargets() {
        fun compile(source: String) = RwcmdCompiler.compile("scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to source), sampleCatalog())
        val result = compile("""
            on start {
                world select allow bunker label="Inner Gate"
                button screen set call top_center "Call" cooldown=2s hotkey=K disabled_hint="Not ready"
                button world set gate @bunker:entry_pad "Gate" audience=player:p1
            }
            on button call (clicker) {
                msg all "Player {clicker}"
                button disable call
            }
            on button gate {
                button clear *
            }
        """.trimIndent())
        val program = assertIs<ScriptCompileResult.Ok>(result, result.toString()).program
        assertEquals(ScriptType.STRING, program.triggers[1].paramType)
        for (command in listOf("world select set bunker,missing", "world sleep missing",
            "world destroy bunker fallback=missing", "world wake missing", "camera locate missing 1 1")) {
            val err = assertIs<ScriptCompileResult.Err>(compile("on start { $command }"), command)
            assertEquals("unknown-sub-world", err.errors.first().code)
        }
    }

    @Test
    fun dualSubjectsThresholdFiltersAndPropertyContracts() {
        fun compile(src: String) = RwcmdCompiler.compile("scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to src), sampleCatalog())
        val source = """
            on unit_healed above_hp=75% once=true tag=elite owner=p1 type=tank (u, healer) {
                let a: float = u.hp_pct + u.hp_ratio + u.hp + u.max_hp + u.shield + u.energy + u.x + u.y
                let b: int = u.stockpile + u.cargo_count + u.tech_level
                let c: bool = u.is_ready && is_alive(healer)
            }
            on unit_spotted by=team:1 (u, spotter) {}
            on unit_ready (u) {}
            on unit_upgraded to_tech=2 (u) {}
            on unit_stockpile_reach count=3 (u) {}
            on unit_loaded (u, carrier) {}
            on unit_unloaded (u, carrier) {}
            on unit_aggro (u, attacker) {}
            on unit_owner_changed (u) {}
            on unit_died (victim, killer) {}
            on unit_damaged below_hp=50% (u, attacker) {}
            on unit_kill cooldown=2t (killer, victim) {}
            on signal burst once=true {}
            every 5t cooldown=10t {}
        """.trimIndent()
        val result = compile(source)
        val ok = assertIs<ScriptCompileResult.Ok>(result, result.toString()).program
        assertEquals(14, ok.triggers.size)
        val modified = assertIs<ScriptCompileResult.Ok>(compile(source.replace("75%", "76%"))).program
        assertTrue(modified.contentHash != ok.contentHash)
        for (bad in listOf("unit_ready (x,y)", "unit_loaded (x,x)", "unit_healed above_hp=101%",
            "unit_born unit=@zone_west", "unit_spotted by=p1 by=p2", "unit_ready count=1", "unit_died (a) (b)",
            "button b (a,b)", "signal s tag=x", "unit_ready cooldown=0", "unit_ready once=yes",
            "unit_upgraded to_tech=0", "unit_stockpile_reach count=-1", "unit_died below_hp=25%")) {
            assertIs<ScriptCompileResult.Err>(compile("on $bad {}"), bad)
        }
        val std = RwhExporter.exportStdRwh()
        for (prop in SCRIPT_UNIT_PROP_IDS.keys) assertTrue("u.$prop :" in std, prop)
    }

    private fun sampleCatalog(): ScriptWorldCatalog = ScriptWorldCatalog(
        defaultWorldId = "main",
        objectsByWorldId = mapOf(
            "main" to listOf(
                MapObjectDefinition(
                    uid = 1,
                    name = "spawn_north",
                    kind = MapObjectKind.SPAWN,
                    shape = MapObjectShape.Rect(20.0, 20.0, 120.0, 100.0),
                    props = mapOf(
                        "bonus" to MapObjectPropValue.NumberValue(250.0),
                        "label" to MapObjectPropValue.StringValue("North Gate"),
                    ),
                ),
                MapObjectDefinition(
                    uid = 2,
                    name = "zone_west",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Rect(160.0, 20.0, 160.0, 160.0),
                    props = emptyMap(),
                ),
                MapObjectDefinition(
                    uid = 3,
                    name = "beacon_pt",
                    kind = MapObjectKind.WAYPOINT,
                    shape = MapObjectShape.Point(200.0, 200.0),
                    props = emptyMap(),
                ),
            ),
            "bunker" to listOf(
                MapObjectDefinition(
                    uid = 10,
                    name = "entry_pad",
                    kind = MapObjectKind.REGION,
                    shape = MapObjectShape.Circle(100.0, 100.0, 40.0),
                    props = emptyMap(),
                ),
            ),
        ),
    )

    @Test
    fun compilesFullRwcmdGrammarTimeLiteralsControlFlowInterpolationsAndProducesDeterministicBytecode() {
        val scripts = mapOf(
            "scripts/waves.rwcmd" to """
                # Helper module with exported proc
                export proc spawn_wave(count: int, title: string) {
                    let i = count
                    if i > 0 && count <= 10 {
                        spawn tank @spawn_north p2 heading=${'$'}(count * 15) tag=wave
                        text screen set wave_hud top_center "[gold][b]{title}: {state.wave}" priority=10
                    } else if i == 0 {
                        msg all "[cyan]No units spawned" channel=feed
                    } else {
                        msg all "[red]Wave capped" channel=banner duration=3s
                    }
                }
            """.trimIndent(),
            "scripts/main.rwcmd" to """
                use "scripts/waves.rwcmd" as waves
                state wave: int = 0
                state threat: float = 1.5
                state active: bool = true
                state banner_title: string = "Assault"

                on start {
                    let bonus = @spawn_north.props.bonus
                    let p = rand.point(@spawn_north, passable=land)
                    set state.wave += 1
                    set state.threat = state.threat + bonus
                    waves.spawn_wave(state.wave, state.banner_title)
                    /credits p1 +500
                    zone unlock @zone_west
                }

                after 10s {
                    emit wave_one
                }

                every 0.5s warmup=150t {
                    if state.active {
                        for u in @e[owner=p1,in=@zone_west] {
                            if is_alive(u) && u.hp_ratio < 0.5 {
                                heal ${'$'}u 50
                            }
                        }
                    }
                }

                on enter @bunker:entry_pad owner=p1 (u) {
                    msg all "[green]Entered bunker: {u.type}" channel=feed
                }

                on area_hold @zone_west 5s owner=p1 (u) {
                    outcome victory player:p1
                }

                on unit_damaged below_hp=40% tag=wave (u) {
                    order ${'$'}u stop
                }

                on signal wave_one {
                    set state.wave += 1
                    waves.spawn_wave(state.wave, "Reinforcement")
                }

                on transfer_arrive @bunker:entry_pad (u) {
                    text world set arrived @bunker:entry_pad "[#FFAA00]Arrived" visibility=always
                }

                on end {
                    text screen clear *
                }
            """.trimIndent(),
        )

        val raw1 = RwcmdCompiler.compile("scripts/main.rwcmd", scripts, sampleCatalog())
        val res1 = assertIs<ScriptCompileResult.Ok>(raw1, "Expected Ok, got: $raw1")
        val res2 = assertIs<ScriptCompileResult.Ok>(RwcmdCompiler.compile("scripts/main.rwcmd", scripts, sampleCatalog()))
        val prog = res1.program
        assertEquals(res1.program.contentHash, res2.program.contentHash, "Repeated compilation must be byte-deterministic")
        assertEquals(listOf("scripts/waves.rwcmd", "scripts/main.rwcmd"), prog.moduleOrder)
        assertEquals(4, prog.stateVars.size)
        assertEquals(1, prog.procs.size)
        assertEquals(1, prog.maxCallDepth)
        assertEquals(9, prog.triggers.size)
        assertEquals(prog.instructions.size, prog.lineTable.size, "Every bytecode instruction must map 1:1 to source line")

        // Verify deterministic 60 ticks = 1s time literal folding
        val afterTrig = prog.triggers.first { it.kind == TriggerKind.AFTER }
        assertEquals(600L, afterTrig.delayTicks)
        val everyTrig = prog.triggers.first { it.kind == TriggerKind.EVERY }
        assertEquals(30L, everyTrig.intervalTicks)
        assertEquals(150L, everyTrig.warmupTicks)
        val holdTrig = prog.triggers.first { it.kind == TriggerKind.ON_AREA_HOLD }
        assertEquals(300L, holdTrig.delayTicks)

        // Verify rich-text pre-segmented interpolation template was preserved on `text screen set`
        val screenCmd = prog.commandTemplates.first { it.verb == "text" && it.isRichTextCommand && it.exprCount == 2 }
        val interpPart = screenCmd.parts.filterIsInstance<CommandArgPart.InterpolatedString>().single()
        assertNotNull(interpPart.preParsedRichSpans, "Rich text template must be pre-segmented at compile time")
    }

    @Test
    fun rejectsBadObjectRefsRichTextTypeErrorsUseCyclesAndProcRecursionWithExactSourcePositions() {
        val cat = sampleCatalog()

        // 1. Typo in @object reference -> exact line & column
        val badObj = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf(
                    "scripts/main.rwcmd" to """
                        on start {
                            spawn tank @missing_gate p1
                        }
                    """.trimIndent(),
                ),
                cat,
            ),
        )
        assertEquals("unknown-map-object", badObj.errors.first().code)
        assertEquals(2, badObj.errors.first().pos.line)
        assertTrue(badObj.errors.first().pos.column > 1)

        // 2. Point object used in region trigger / zone unlock
        val badGeom = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf(
                    "scripts/main.rwcmd" to """
                        on enter @beacon_pt (u) {
                            zone unlock @beacon_pt
                        }
                    """.trimIndent(),
                ),
                cat,
            ),
        )
        assertTrue(badGeom.errors.all { it.code == "invalid-object-geometry" })
        assertEquals(2, badGeom.errors.size)

        // 3. Invalid / unclosed rich-text tag in command
        val badRich = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf(
                    "scripts/main.rwcmd" to """
                        on start {
                            msg all "[notacolor]Bad Tag" channel=banner
                        }
                    """.trimIndent(),
                ),
                cat,
            ),
        )
        assertEquals("invalid-rich-text", badRich.errors.first().code)
        assertEquals(2, badRich.errors.first().pos.line)

        // 4. Static type mismatch (`if` condition not bool, state init mismatch)
        val badTypes = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf(
                    "scripts/main.rwcmd" to """
                        state n: int = "wrong"
                        on start {
                            if 42 {
                                msg all "No"
                            }
                        }
                    """.trimIndent(),
                ),
                cat,
            ),
        )
        assertTrue(badTypes.errors.any { it.code == "type-mismatch" && it.pos.line == 1 })

        // 5. Circular `use` import
        val useCycle = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/a.rwcmd",
                mapOf(
                    "scripts/a.rwcmd" to """use "scripts/b.rwcmd"""",
                    "scripts/b.rwcmd" to """use "scripts/a.rwcmd"""",
                ),
                cat,
            ),
        )
        assertEquals("use-cycle", useCycle.errors.first().code)

        // 6. Direct self-recursion in proc
        val directRec = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf(
                    "scripts/main.rwcmd" to """
                        proc loop_me(n: int) {
                            loop_me(n - 1)
                        }
                    """.trimIndent(),
                ),
                cat,
            ),
        )
        assertEquals("proc-recursion-forbidden", directRec.errors.first().code)
        assertEquals(2, directRec.errors.first().pos.line)

        // 7. Indirect mutual recursion in imported module: pong -> pong_inner -> pong
        val indirectRec = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf(
                    "scripts/main.rwcmd" to """
                        use "scripts/helper.rwcmd" as h
                        export proc ping(n: int) {
                            h.pong(n)
                        }
                    """.trimIndent(),
                    "scripts/helper.rwcmd" to """
                        export proc pong(n: int) {
                            pong_inner(n)
                        }
                        proc pong_inner(n: int) {
                            pong(n)
                        }
                    """.trimIndent(),
                ),
                cat,
            ),
        )
        assertEquals("proc-recursion-forbidden", indirectRec.errors.first().code)
        assertEquals("scripts/helper.rwcmd", indirectRec.errors.first().pos.file)
    }

    @Test
    fun enforcesProgressiveModuleRwhContractStrictWhenPresentLightweightWhenAbsent() {
        val cat = sampleCatalog()

        // Case A: Sibling `.rwh` present and matched -> exported proc visible, unlisted helper proc hidden
        val okScripts = mapOf(
            "scripts/lib.rwh" to """
                export proc announce(title: string)
                export signal phase_done
            """.trimIndent(),
            "scripts/lib.rwcmd" to """
                proc internal_helper() {
                    msg all "internal"
                }
                proc announce(title: string) {
                    internal_helper()
                    msg all "{title}"
                    emit phase_done
                }
            """.trimIndent(),
            "scripts/main.rwcmd" to """
                use "scripts/lib.rwcmd" as lib
                on start {
                    lib.announce("Ready")
                }
            """.trimIndent(),
        )
        val okRes = assertIs<ScriptCompileResult.Ok>(RwcmdCompiler.compile("scripts/main.rwcmd", okScripts, cat))
        assertEquals(setOf("phase_done"), okRes.program.exportedSignalsByModule["scripts/lib.rwcmd"])

        // Case B: Calling unexported proc declared only in `.rwcmd` (not in `.rwh`) -> rejected
        val privateErr = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                okScripts + ("scripts/main.rwcmd" to """
                    use "scripts/lib.rwcmd" as lib
                    on start {
                        lib.internal_helper()
                    }
                """.trimIndent()),
                cat,
            ),
        )
        assertEquals("proc-not-exported", privateErr.errors.first().code)

        // Case C: Missing implementation of `.rwh`-declared proc -> rejected
        val missingImpl = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                okScripts + ("scripts/lib.rwh" to """
                    export proc announce(title: string)
                    export proc unimplemented(n: int)
                """.trimIndent()),
                cat,
            ),
        )
        assertEquals("rwh-missing-impl", missingImpl.errors.first().code)

        // Case D: Signature mismatch between `.rwh` and `.rwcmd` -> rejected
        val sigMismatch = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                okScripts + ("scripts/lib.rwh" to "export proc announce(count: int)\n"),
                cat,
            ),
        )
        assertEquals("rwh-signature-mismatch", sigMismatch.errors.first().code)

        // Case D2: Missing signal emission for `.rwh`-declared signal -> rejected
        val missingSig = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                okScripts + ("scripts/lib.rwh" to """
                    export proc announce(title: string)
                    export signal phase_done
                    export signal ghost_signal
                """.trimIndent()),
                cat,
            ),
        )
        assertEquals("rwh-missing-signal-impl", missingSig.errors.first().code)

        // Case E: Without `.rwh`, `export proc` works via lightweight import and private proc remains hidden
        val noRwhOk = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf(
                    "scripts/light.rwcmd" to """
                        proc secret() { msg all "no" }
                        export proc greet() { msg all "hi" }
                    """.trimIndent(),
                    "scripts/main.rwcmd" to """
                        use "scripts/light.rwcmd" as l
                        on start { l.greet() }
                    """.trimIndent(),
                ),
                cat,
            ),
        )
        assertEquals(1, noRwhOk.program.triggers.size)

        val noRwhPrivate = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf(
                    "scripts/light.rwcmd" to """
                        proc secret() { msg all "no" }
                        export proc greet() { msg all "hi" }
                    """.trimIndent(),
                    "scripts/main.rwcmd" to """
                        use "scripts/light.rwcmd" as l
                        on start { l.secret() }
                    """.trimIndent(),
                ),
                cat,
            ),
        )
        assertEquals("proc-not-exported", noRwhPrivate.errors.first().code)
    }

    @Test
    fun rwhThreeLayerExportIsByteDeterministicZeroDriftFromRegistriesAndOptionalAtRuntimeLoad() {
        // 1. Bidirectional zero-drift parity guard: WorldPrimitiveParser <-> WorldPrimitiveRegistry <-> std.rwh
        assertEquals(
            WorldPrimitiveParser.PARSER_VERBS,
            WorldPrimitiveRegistry.SUPPORTED_VERBS,
            "WorldPrimitiveParser and WorldPrimitiveRegistry verbs must match with zero drift",
        )
        val std1 = RwhExporter.exportStdRwh()
        val std2 = RwhExporter.exportStdRwh()
        assertEquals(std1, std2, "std.rwh export must be byte-deterministic")
        val (exportedTriggers, exportedCommands, exportedBuiltins) = RwhExporter.parseExportedStdRwhSymbols(std1)
        assertEquals(TriggerKind.entries.map { it.wireName }.toSet(), exportedTriggers)
        assertEquals(WorldPrimitiveRegistry.SUPPORTED_VERBS, exportedCommands)
        assertEquals(ScriptBuiltinKind.entries.map { it.wireName }.toSet(), exportedBuiltins)

        // 2. Full 3-layer export + CLI verification + map load with and without defs/*.rwh
        val tempDir = Files.createTempDirectory("eng-p040-004-rwh-")
        try {
            val mapDir = writeSampleMapDir(
                tempDir.resolve("demo.map"),
                scriptContent = """
                    state counter: int = 0
                    on start {
                        set state.counter += 1
                        text screen set hdr top_center "[gold]Counter {state.counter}"
                    }
                """.trimIndent(),
            )
            // CLI export writes defs/std.rwh, defs/map_objects.rwh, defs/mods/reforge_core.rwh
            val exitCode = RwhExportCli.run(arrayOf("--map", mapDir.toString()))
            assertEquals(0, exitCode)
            val defsDir = mapDir.resolve("defs")
            val stdFile = defsDir.resolve("std.rwh")
            val mapObjFile = defsDir.resolve("map_objects.rwh")
            val coreModFile = defsDir.resolve("mods/reforge_core.rwh")
            assertTrue(Files.isRegularFile(stdFile))
            assertTrue(Files.isRegularFile(mapObjFile))
            assertTrue(Files.isRegularFile(coreModFile))

            val firstMapObj = Files.readString(mapObjFile, StandardCharsets.UTF_8)
            val firstCoreMod = Files.readString(coreModFile, StandardCharsets.UTF_8)
            assertTrue("@gate_zone : region/rect" in firstMapObj)
            assertTrue("unit_type " in firstCoreMod)

            // Re-run export -> byte-identical output
            assertEquals(0, RwhExportCli.run(arrayOf("--map", mapDir.toString())))
            assertEquals(firstMapObj, Files.readString(mapObjFile, StandardCharsets.UTF_8))
            assertEquals(firstCoreMod, Files.readString(coreModFile, StandardCharsets.UTF_8))

            // Load map WITH defs/*.rwh present
            val loadedWithDefs = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(mapDir)).value
            assertNotNull(loadedWithDefs.compiledScript)

            // Delete defs/ completely -> release .map loads with identical compiled bytecode hash
            defsDir.toFile().deleteRecursively()
            val loadedWithoutDefs = assertIs<ContentResult.Success<LoadedMapPackage>>(ContentLoader.loadMapPackage(mapDir)).value
            assertEquals(loadedWithDefs.compiledScript!!.contentHash, loadedWithoutDefs.compiledScript!!.contentHash)

            // Bad script in `.map` is rejected deterministically at load time
            val badMapDir = writeSampleMapDir(
                tempDir.resolve("bad_script.map"),
                scriptContent = """
                    on start {
                        zone unlock @nonexistent_zone
                    }
                """.trimIndent(),
            )
            val failRes = assertIs<ContentResult.Failure>(ContentLoader.loadMapPackage(badMapDir))
            assertEquals(ContentErrorCode.BAD_REFERENCE, failRes.error.code)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun localShadowingIsolatesSlotsContentHashCoversTriggerMetadataAndRegistrySyntaxesParse() {
        val cat = sampleCatalog()

        // 1. B-2: Inner `if` & `for` shadowing allocates distinct local slots without clobbering outer slot
        val shadowOk = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf(
                    "scripts/main.rwcmd" to """
                        on start {
                            let x = 10
                            if true {
                                let x = "shadow"
                                msg all "{x}"
                            }
                            let y = x + 1
                            for x in @e[owner=p1] {
                                heal ${'$'}x 5
                            }
                            let z = x + y
                        }
                    """.trimIndent(),
                ),
                cat,
            ),
        ).program
        val stores = shadowOk.instructions.filter { it.op == BytecodeOp.STORE_LOCAL }.map { it.a }
        assertTrue(stores.size >= 4, "Expected >=4 STORE_LOCAL instructions")
        assertTrue(stores[0] != stores[1], "Inner shadowed 'let x' must not reuse outer 'x' slot")
        val iterNext = shadowOk.instructions.first { it.op == BytecodeOp.ITER_NEXT }
        assertTrue(iterNext.b != stores[0], "Loop variable 'for x' must not reuse outer 'x' slot")

        // 2. B-3: Different trigger filters / signals / warmup must produce distinct contentHash
        val trigA = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile("scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to "on enter @zone_west owner=p1 { }"), cat),
        ).program
        val trigB = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile("scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to "on enter @zone_west owner=p2 { }"), cat),
        ).program
        val sigA = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile("scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to "on signal alpha { }"), cat),
        ).program
        val sigB = assertIs<ScriptCompileResult.Ok>(
            RwcmdCompiler.compile("scripts/main.rwcmd", mapOf("scripts/main.rwcmd" to "on signal beta { }"), cat),
        ).program
        assertTrue(trigA.contentHash != trigB.contentHash, "Different trigger owner filters must yield different hashes")
        assertTrue(sigA.contentHash != sigB.contentHash, "Different signal names must yield different hashes")

        // 3. B-4: Representative commands matching WorldPrimitiveRegistry syntaxes parse cleanly
        val representativeCommands = listOf(
            "tag add @e[owner=p1] wave1",
            "ally p1 p2 allied",
            "tile set @zone_west ground=terrain:1,0 on_conflict=push",
            "camera pan main 100 100 zoom=1.2 duration=1s",
            "health @e[owner=p1] +50",
            "damage @e[owner=p1] 25 source=p2",
            "credits p1 +200",
        )
        for (cmd in representativeCommands) {
            val parsed = WorldPrimitiveParser.parse(cmd, requireLeadingSlash = false)
            assertIs<com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult.Parsed>(
                parsed,
                "Expected valid syntax for '$cmd', got $parsed",
            )
        }

        // 4. B-5b: Reject extra positional args on rand.point and unknown named args on any builtin
        val badPos = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf("scripts/main.rwcmd" to """on start { let p = rand.point(@zone_west, "water") }"""),
                cat,
            ),
        )
        assertEquals("arg-count-mismatch", badPos.errors.first().code)

        val badNamed1 = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf("scripts/main.rwcmd" to """on start { let p = rand.point(@zone_west, pasable=air) }"""),
                cat,
            ),
        )
        assertEquals("unknown-named-arg", badNamed1.errors.first().code)

        val badNamed2 = assertIs<ScriptCompileResult.Err>(
            RwcmdCompiler.compile(
                "scripts/main.rwcmd",
                mapOf("scripts/main.rwcmd" to """on start { let r = rand.int(1, 5, foo=bar) }"""),
                cat,
            ),
        )
        assertEquals("unknown-named-arg", badNamed2.errors.first().code)
    }

    @Test
    fun reportsOnlyReachableUnprotectedCyclesAndHeavyPollingWithSourceLocations() {
        fun analyze(script: String): List<ScriptHazard> {
            val modules = mapOf(
                "scripts/main.rwcmd" to "use \"scripts/actions.rwcmd\" as fx\n" + script,
                "scripts/actions.rwcmd" to "export proc go() { relay() }\nproc relay() { emit beta }",
            )
            val result = RwcmdCompiler.compile("scripts/main.rwcmd", modules, sampleCatalog())
            return assertIs<ScriptCompileResult.Ok>(result, result.toString()).program.hazards
        }
        val dense = analyze("on signal fan { emit fan }\n".repeat(1024))
        assertEquals(ScriptHazardKind.SIGNAL, dense.single().kind)
        val loop = analyze("on signal alpha { fx.go() }\non signal beta { emit alpha }").single()
        assertEquals(ScriptHazardKind.SIGNAL, loop.kind)
        assertEquals(loop.chain.first(), loop.chain.last())
        assertTrue(loop.chain.any { it.file == "scripts/actions.rwcmd" && it.line == 2 })
        assertTrue(loop.chain.any { it.file == "scripts/main.rwcmd" && it.line == 3 })
        for (script in listOf(
            "on unit_born type=c_tank { spawn tank @spawn_north p1 }",
            "on unit_born owner=neutral_hostile { spawn tank @spawn_north -2 }",
            "on unit_healed type=c_tank { heal @e[type=tank] 50 }",
            "on unit_born { spawn tank @spawn_north p1 }",
            "on unit_born type=tank { let u = spawn(\"tank\", 10, 20, \"p1\") }",
            "on unit_damaged { damage @e[owner=p2] 25 }",
            "on unit_healed { heal @e[type=tank] 50 }",
            "on transfer_arrive @zone_west { tp @zone_west @zone_west deadzone=0 }",
            "on enter @zone_west { tp @zone_west @bunker:entry_pad deadzone=0 }\n" +
                "on enter @bunker:entry_pad { tp @bunker:entry_pad @zone_west deadzone=0 }",
        )) assertEquals(ScriptHazardKind.FEEDBACK, analyze(script).single().kind, script)
        for (command in listOf(
            "tile SET @zone_west ground=terrain:1,0 on_conflict=push", "damage \"@e[owner=p1]\" 1",
            "spawn tank @spawn_north p1", "tile set @zone_west ground=terrain:1,0 on_conflict=push",
            "let n = count(@e[owner=p1])", "damage @e[owner=p1] 1", "for u in @e[limit=5] { emit next }",
        )) {
            val alarm = analyze("proc work() { $command }\nevery 5t { work() }").single()
            assertEquals(ScriptHazardKind.POLL, alarm.kind)
            assertEquals(3, alarm.chain.first().line)
            assertEquals(2, alarm.chain.last().line)
        }
        for (safe in listOf(
            "on signal alpha once=true { fx.go() }\non signal beta { emit alpha }",
            "on unit_born owner=p2 { spawn-batch wave c_tank 190 130 p1 }",
            "every 1t { msg all \"@e\" }",
            "on unit_born type=scout { spawn tank @spawn_north p1 }",
            "on unit_born owner=p2 { let u = spawn(\"tank\", 10, 20, \"p1\") }",
            "on unit_born tag=elite { spawn tank @spawn_north p1 tag=basic }",
            "on unit_damaged owner=p1 { damage @e[owner=p2] 25 }",
            "on unit_healed type=tank { heal @e[type=scout] 50 }",
            "on transfer_arrive @zone_west { tp @zone_west @zone_west deadzone=1 }",
            "every 1t cooldown=1t { spawn tank @spawn_north p1 }",
            "every 6t { let n = count(@e[owner=p1]) }",
        )) assertTrue(analyze(safe).isEmpty(), safe)
        // A shared procedure contributes one witness per effect, even with thousands of subscribers.
        for ((event, effect, kind) in listOf(
            Triple("signal burst", "emit burst", ScriptHazardKind.SIGNAL),
            Triple("unit_born", "spawn tank @spawn_north p1", ScriptHazardKind.FEEDBACK),
            Triple("transfer_arrive @zone_west", "tp @zone_west @zone_west deadzone=0", ScriptHazardKind.FEEDBACK),
        )) {
            val size = if (kind == ScriptHazardKind.SIGNAL) 4096 else 1024
            val source = "proc shared() {\n" + "$effect\n".repeat(size) + "}\n" + "on $event { shared() }\n".repeat(size)
            val cycle = analyze(source).single()
            assertEquals(kind, cycle.kind)
            assertEquals(cycle.chain.first(), cycle.chain.last())
            assertTrue(cycle.chain.any { it.line == 3 })
        }
        val crowded = analyze("on transfer_arrive @zone_west { tp @zone_west @zone_west deadzone=0 }\n".repeat(1024))
        assertEquals(1, crowded.size)
        val short = analyze(
            "proc unrelated() { emit other }\non start {\nfor u in @e[limit=4096] { emit tick }\nreturn\nunrelated()\n}",
        ).single()
        assertTrue(short.chain.all { it.line in 3..5 }, short.toString())
        assertTrue(short.chain.any { it.line == 4 })
        // Two iterator setup ops, 4094 * (next + emit + back edge), exhaustion, extra emits and HALT.
        val source = "on start {\nfor u in @e[limit=4094] { emit tick }\nemit one\n"
        assertTrue(analyze(source + "}").isEmpty())
        assertEquals(ScriptHazardKind.BUDGET, analyze(source + "emit two\n}").single().kind)
        assertEquals(ScriptHazardKind.BUDGET, analyze(
            "proc heavy() { for u in @e[limit=100] { emit tick } }\non start { for v in @e[limit=50] { heavy() } }",
        ).single().kind)
    }

    private fun writeSampleMapDir(mapDir: Path, scriptContent: String): Path {
        Files.createDirectories(mapDir.resolve("worlds/main"))
        Files.createDirectories(mapDir.resolve("scripts"))
        Files.write(
            mapDir.resolve("worlds/main/tiles.bin"),
            TilesBinCodec.encode(
                8, 8,
                listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, IntArray(64) { 1 })),
                ShortArray(64),
            ),
        )
        Files.writeString(
            mapDir.resolve("worlds/main/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 1, "name": "gate_zone", "kind": "region", "shape": {"type": "rect", "x": 20.0, "y": 20.0, "width": 80.0, "height": 80.0}, "props": {"tier": 2}}
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        Files.writeString(mapDir.resolve("scripts/main.rwcmd"), scriptContent, StandardCharsets.UTF_8)
        Files.writeString(
            mapDir.resolve("map.json"),
            """
            {
              "formatVersion": 1,
              "id": "rwh_demo_map",
              "title": "RWH Demo",
              "dependencies": ["reforge:core"],
              "defaultWorld": "main",
              "entryScript": "scripts/main.rwcmd",
              "tilesets": [{"firstGid": 1, "name": "t", "image": "reforge:base/grass.png", "tileWidth": 20, "tileHeight": 20, "columns": 1, "tileCount": 1}],
              "worlds": [{"id": "main", "width": 8, "height": 8, "tileSize": 20, "tilesFile": "worlds/main/tiles.bin", "objectsFile": "worlds/main/objects.json"}]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        return mapDir
    }
}
