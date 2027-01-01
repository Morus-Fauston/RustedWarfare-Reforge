package com.rustedwarfare.reforge.client.render
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.utils.ScissorStack
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.drawCinemaScreenTextOnly
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.session.movementCollisionForView

/**
 * Battlefield render pipeline, modal overlay pass, camera joystick draw, and automation snapshot
 * extraction for [InGameMatchScreen].
 */
internal class InGameMatchRenderPipeline(private val screen: InGameMatchScreen) {
    private val battlefieldClipScratch = Rectangle()
    private val battlefieldAreaScratch = Rectangle()
    private val worldTextSafeBoundsScratch = Rectangle()
    private val hudObstaclePool = ArrayList<Rectangle>(24)
    private var hudObstaclePoolUsed = 0
    private val hudObstaclesScratch = ArrayList<Rectangle>(24)
    private val unitObstaclePool = ArrayList<Rectangle>(32)
    private var unitObstaclePoolUsed = 0
    private val unitObstaclesScratch = ArrayList<Rectangle>(32)
    internal val tacticalDisplays = MarkerDisplayOverlayRenderer()
    internal val campaignButtons = CampaignButtonRenderer()
    internal val worldTextOverlay = WorldTextOverlayRenderer()

    private fun obtainHudObstacleBf(
        stageX: Float,
        stageY: Float,
        stageW: Float,
        stageH: Float,
        invScaleX: Float,
        invScaleY: Float,
    ) {
        if (stageW <= 0f || stageH <= 0f) return
        val r = if (hudObstaclePoolUsed < hudObstaclePool.size) {
            hudObstaclePool[hudObstaclePoolUsed]
        } else {
            Rectangle().also(hudObstaclePool::add)
        }
        hudObstaclePoolUsed++
        r.set(stageX * invScaleX, stageY * invScaleY, stageW * invScaleX, stageH * invScaleY)
        hudObstaclesScratch.add(r)
    }

    private fun obtainUnitObstacleBf(x: Float, y: Float, w: Float, h: Float) {
        if (w <= 0f || h <= 0f) return
        val r = if (unitObstaclePoolUsed < unitObstaclePool.size) {
            unitObstaclePool[unitObstaclePoolUsed]
        } else {
            Rectangle().also(unitObstaclePool::add)
        }
        unitObstaclePoolUsed++
        r.set(x, y, w, h)
        unitObstaclesScratch.add(r)
    }

    private val bannerScratchStage = Rectangle()

    private fun syncSelectedUnitObstacles(
        current: com.rustedwarfare.reforge.client.session.SandboxSession,
        g: SandboxGraphics,
        viewport: ScreenViewport,
        cinemaMode: Boolean,
        effectiveSelectedIds: Set<String>,
        stagePerWorldX: Float,
        stagePerWorldY: Float,
    ) {
        unitObstaclePoolUsed = 0
        unitObstaclesScratch.clear()
        if (!screen.actorsInitialized) return
        val bannerOverlay = screen.hudOverlay.tacticalBannerOverlay
        val screenOverlay = screen.hudOverlay.screenTextOverlay
        bannerOverlay.beginObstacleSync()
        screenOverlay.beginBattlefieldObstacleSync()
        if (cinemaMode) return

        if (screen.effectiveDeveloperMode && screen.debugLayerState.enabled && screen.hudDebugOverlay.isVisible) {
            val debugPills = screen.hudDebugOverlay.pillBoundsStage
            for (pi in debugPills.indices) {
                val p = debugPills[pi]
                bannerOverlay.addObstacleStage(p.x, p.y, p.width, p.height)
                screenOverlay.addBattlefieldObstacleStage(p.x, p.y, p.width, p.height)
            }
        }

        val protectAll = current.observation.buttons.isNotEmpty()
        if (protectAll || effectiveSelectedIds.isNotEmpty()) {
            val units = current.observation.units
            val defs = current.scenario.unitDefinitions
            for (ui in 0 until units.size) {
                val u = units[ui]
                if (!u.alive || (!protectAll && u.unitId !in effectiveSelectedIds) || u.attachment?.empty == true || u.attachment?.visible == false) continue
                val def = defs[u.typeId] ?: continue
                val center = u.displayedBodyPosition()
                val ux = g.projection.x(center.x)
                val uy = g.projection.y(center.y)
                if (!ux.isFinite() || !uy.isFinite()) continue
                val radius = (def.displayRadius * g.projection.scale).toFloat()
                val ringR = radius + 5.5f
                val barW = (radius * 2f).coerceIn(18f, 68f)
                val halfW = maxOf(ringR, barW * 0.5f) + 3f
                val bottomExt = ringR + if (u.constructionProgress < 1f) 11f else 2f
                val topExt = maxOf(radius, (g.overhead.spriteTops[u.unitId] ?: uy) - uy) + if (u.shield != null && u.shield!!.maximum > 0f) 15f else 10.5f
                val rx = ux - halfW
                val ry = uy - bottomExt
                val rw = halfW * 2f
                val rh = bottomExt + topExt
                obtainUnitObstacleBf(rx, ry, rw, rh)
                val sx = rx * stagePerWorldX
                val sy = ry * stagePerWorldY
                val sw = rw * stagePerWorldX
                val sh = rh * stagePerWorldY
                bannerOverlay.addObstacleStage(sx, sy, sw, sh)
                screenOverlay.addBattlefieldObstacleStage(sx, sy, sw, sh)
            }
        }

        val bodyFont = screen.fontsProvider()?.body ?: screen.fallbackFontProvider()
        val boldFont = screen.fontsProvider()?.keyBold
        val safeInsets = screen.hudOverlay.activeSafeInsets
        val stageW = screen.hudOverlay.stageW.takeIf { it > 1f } ?: viewport.worldWidth
        val stageH = screen.hudOverlay.stageH.takeIf { it > 1f } ?: viewport.worldHeight
        val isMultiWorld = screen.hudOverlay.tacticalBannerMultiWorld
        val bannerRect = bannerOverlay.computeActiveBannerRect(
            bodyFont = bodyFont,
            boldFont = boldFont,
            stageWidth = stageW,
            stageHeight = stageH,
            safeInsets = safeInsets,
            isMultiWorld = isMultiWorld,
            fullWidthCinema = false,
            out = bannerScratchStage,
        )
        val bannerOffset = if (bannerRect != null) {
            screenOverlay.addBattlefieldObstacleStage(bannerRect.x, bannerRect.y, bannerRect.width, bannerRect.height)
            bannerOverlay.computeEffectiveHeightOffset(bannerRect, stageH, safeInsets, isMultiWorld, fullWidthCinema = false)
        } else {
            0f
        }
        screenOverlay.precomputePlacements(
            bodyFont = bodyFont,
            boldFont = boldFont,
            stageWidth = stageW,
            stageHeight = stageH,
            safeInsets = safeInsets,
            isMultiWorld = isMultiWorld,
            activeBannerHeightOffset = bannerOffset,
            fullWidthCinema = false,
            topLeftMaxTopY = screen.hudOverlay.topLeftClearanceY,
        )
    }

    private fun collectVisibleHudObstaclesAndBanner(
        current: com.rustedwarfare.reforge.client.session.SandboxSession,
        viewport: ScreenViewport,
        bodyFont: com.badlogic.gdx.graphics.g2d.BitmapFont,
        boldFont: com.badlogic.gdx.graphics.g2d.BitmapFont?,
        safeInsets: DisplaySafeInsets,
        invScaleX: Float,
        invScaleY: Float,
    ): Rectangle? {
        val hudLayout = screen.hudOverlay.layout
        val stageW = viewport.worldWidth
        val stageH = viewport.worldHeight
        val safeLeftStage = safeInsets.left.coerceAtLeast(0f)
        val bfStageW = (hudLayout.sidebarLeft - safeLeftStage).coerceAtLeast(1f)

        obtainHudObstacleBf(hudLayout.sidebarLeft, 0f, (stageW - hudLayout.sidebarLeft).coerceAtLeast(0f), stageH, invScaleX, invScaleY)
        obtainHudObstacleBf(hudLayout.minimapRect.x, hudLayout.minimapRect.y, hudLayout.minimapRect.width, hudLayout.minimapRect.height, invScaleX, invScaleY)
        obtainHudObstacleBf(hudLayout.creditsRect.x, hudLayout.creditsRect.y, hudLayout.creditsRect.width, hudLayout.creditsRect.height, invScaleX, invScaleY)

        obtainHudObstacleBf(hudLayout.systemBarRect.x, hudLayout.systemBarRect.y, hudLayout.systemBarRect.width, stageH - hudLayout.systemBarRect.y, invScaleX, invScaleY)
        val pBar = screen.hudOverlay.spectatorPerspectiveBarRect
        if (pBar.width > 0f && pBar.height > 0f) {
            obtainHudObstacleBf(pBar.x, pBar.y, pBar.width, pBar.height, invScaleX, invScaleY)
        }
        val sbRect = screen.hudOverlay.spectatorScoreboardRect
        if (sbRect.width > 0f && sbRect.height > 0f) {
            obtainHudObstacleBf(sbRect.x, sbRect.y, sbRect.width, sbRect.height, invScaleX, invScaleY)
        } else {
            screen.hudOverlay.spectatorScoreboardBottomY?.let { sbBottom ->
                obtainHudObstacleBf(safeLeftStage, sbBottom, minOf(320f, bfStageW), stageH - sbBottom, invScaleX, invScaleY)
            }
        }
        if (screen.hudSubWorldBar.isVisible) {
            val subChildren = screen.hudSubWorldBar.children
            var minSx = Float.POSITIVE_INFINITY
            var minSy = Float.POSITIVE_INFINITY
            var maxSx = Float.NEGATIVE_INFINITY
            var maxSy = Float.NEGATIVE_INFINITY
            for (ci in 0 until subChildren.size) {
                val ch = subChildren[ci]
                if (!ch.isVisible || ch.width <= 0f || ch.height <= 0f) continue
                minSx = minOf(minSx, ch.x)
                minSy = minOf(minSy, ch.y)
                maxSx = maxOf(maxSx, ch.x + ch.width)
                maxSy = maxOf(maxSy, ch.y + ch.height)
            }
            if (maxSx > minSx && maxSy > minSy) {
                obtainHudObstacleBf(minSx, minSy, maxSx - minSx, maxSy - minSy, invScaleX, invScaleY)
            } else {
                screen.hudSubWorldBar.bottomYIfSecondRow?.let { row2Bottom ->
                    obtainHudObstacleBf(safeLeftStage, row2Bottom, minOf(320f, bfStageW), stageH - row2Bottom, invScaleX, invScaleY)
                }
                screen.hudSubWorldBar.rightXIfFirstRow?.let { row1Right ->
                    obtainHudObstacleBf(safeLeftStage, hudLayout.systemBarRect.y, (row1Right - safeLeftStage).coerceAtLeast(1f), stageH - hudLayout.systemBarRect.y, invScaleX, invScaleY)
                }
            }
        }
        screen.settlementOverlay.collapsedBarBottomY?.let { colBottom ->
            obtainHudObstacleBf(safeLeftStage, colBottom, bfStageW, stageH - colBottom, invScaleX, invScaleY)
        }
        if (screen.effectiveDeveloperMode && screen.debugLayerState.enabled && screen.hudDebugOverlay.isVisible) {
            val debugPills = screen.hudDebugOverlay.pillBoundsStage
            if (debugPills.isNotEmpty()) {
                for (pi in debugPills.indices) {
                    val p = debugPills[pi]
                    obtainHudObstacleBf(p.x, p.y, p.width, p.height, invScaleX, invScaleY)
                }
            } else {
                val dbgBottom = screen.hudDebugOverlay.leftColumnBottomY
                if (dbgBottom < stageH) {
                    obtainHudObstacleBf(safeLeftStage, dbgBottom, minOf(360f, bfStageW), stageH - dbgBottom, invScaleX, invScaleY)
                }
            }
        }

        for (sr in screen.hudOverlay.screenTextOverlay.lastPlacedRectsForTest.values) {
            obtainHudObstacleBf(sr.x, sr.y, sr.width, sr.height, invScaleX, invScaleY)
        }
        if (screen.hudReplayBar.isVisible && screen.hudReplayBar.barTopY > 0f) {
            obtainHudObstacleBf(0f, 0f, hudLayout.sidebarLeft, screen.hudReplayBar.barTopY, invScaleX, invScaleY)
        }
        if (screen.hudReplayChartOverlay.isVisible) {
            val cr = screen.hudReplayChartOverlay.panelBoundsForTest()
            obtainHudObstacleBf(cr.x, cr.y, cr.width, cr.height, invScaleX, invScaleY)
        }
        if (screen.hudReplayDirectorDrawer.isVisible) {
            val dr = screen.hudReplayDirectorDrawer.panelBoundsForTest()
            obtainHudObstacleBf(dr.x, dr.y, dr.width, dr.height, invScaleX, invScaleY)
        }
        if (screen.commandConsoleOpen && screen.hudConsole.isVisible) {
            val conRect = com.rustedwarfare.reforge.client.hud.HudSandboxConsole.computePanelRect(
                stageWidth = stageW,
                hasFeedback = !screen.commandPickError.isNullOrBlank(),
                touchControls = screen.touchControls,
            )
            obtainHudObstacleBf(conRect.x, conRect.y, conRect.width, conRect.height, invScaleX, invScaleY)
        }

        return screen.hudOverlay.tacticalBannerOverlay.computeActiveBannerRect(
            bodyFont = bodyFont,
            boldFont = boldFont,
            stageWidth = stageW,
            stageHeight = stageH,
            safeInsets = safeInsets,
            isMultiWorld = screen.hudOverlay.tacticalBannerMultiWorld,
            fullWidthCinema = false,
        )?.also { r ->
            for (st in current.observation.screenTexts) {
                if (st.anchor == com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor.TOP_CENTER) {
                    screen.hudOverlay.screenTextOverlay.lastPlacedRectsForTest["scr:${st.id}"]?.let { sr ->
                        val minX = minOf(r.x, sr.x)
                        val maxX = maxOf(r.x + r.width, sr.x + sr.width)
                        val minY = minOf(r.y, sr.y)
                        r.set(minX, minY, maxX - minX, stageH - minY)
                    }
                }
            }
            r.height = (stageH - r.y).coerceAtLeast(r.height)
            r.set(r.x * invScaleX, r.y * invScaleY, r.width * invScaleX, r.height * invScaleY)
        }
    }

    fun renderBattlefieldAndChrome(
        batch: SpriteBatch,
        shapes: ShapeRenderer,
        viewport: ScreenViewport,
        battlefieldCamera: OrthographicCamera,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
        paused: Boolean,
        profilingMatchFrame: Boolean,
    ) {
        val current = screen.session ?: return
        val g = screen.graphics ?: return
        screen.syncRuntimeScriptedCamera()
        screen.applyReplayDirectorCameraIfActive()
        val clip = battlefieldClipScratch
        val area = g.projection.mapArea
        val stagePerWorldX = viewport.worldWidth / battlefieldWidth
        val stagePerWorldY = viewport.worldHeight / battlefieldHeight
        battlefieldAreaScratch.set(
            (area.left * stagePerWorldX).toFloat(),
            (area.bottom * stagePerWorldY).toFloat(),
            (area.width * stagePerWorldX).toFloat(),
            (area.height * stagePerWorldY).toFloat(),
        )
        screen.stage.calculateScissors(battlefieldAreaScratch, clip)
        batch.projectionMatrix = battlefieldCamera.combined
        shapes.projectionMatrix = battlefieldCamera.combined
        if (g.projection.hasPendingSmoothZoom) {
            screen.takeOverCamera("zoom")
            if (g.projection.stepSmoothZoom(Gdx.graphics.deltaTime.toDouble())) {
                screen.mapInput.refreshDragOverlayAfterCameraChange()
            }
        }
        if (screen.actorsInitialized && screen.touchControls && !paused &&
            !screen.hudMenuOpen && !screen.inMatchSettingsOpen && !screen.stepClock.isPaused
        ) {
            screen.mapInput.tickTouchGestures(Gdx.graphics.deltaTime)
        }
        val altHeld = Gdx.input != null &&
            (Gdx.input.isKeyPressed(Input.Keys.ALT_LEFT) || Gdx.input.isKeyPressed(Input.Keys.ALT_RIGHT))
        val settings = screen.userSettingsProvider()
        val alwaysShowHealthBars = altHeld || settings.healthBarDisplayMode == HealthBarDisplayMode.ALWAYS
        val simFrozen = paused || screen.stepClock.isPaused || screen.hudMenuOpen || screen.inMatchSettingsOpen
        val cinemaMode = screen.cinemaModeEnabled
        val frameDt = Gdx.graphics.deltaTime
        if (ScissorStack.pushScissors(clip)) try {
            val terStart = if (profilingMatchFrame) System.nanoTime() else 0L
            TacticalBattlefieldOverlay.drawOutOfBoundsVoidAndMapFogBase(shapes, g.projection)
            val linePreviewItems = screen.mapInput.touchLinePlacementPreview?.items.orEmpty()
            val singlePreviewForRender = if (cinemaMode || linePreviewItems.size > 1) null else screen.mapInput.constructionPreview
            val effectiveSelectedIds = if (cinemaMode) emptySet() else current.selectedIds
            val entStart: Long
            batch.shader = g.playerColorShader
            try {
                batch.begin()
                g.drawTerrain(batch, current.frame, settings.fogEffectMode, paused = simFrozen, deltaSec = frameDt)
                if (profilingMatchFrame) {
                    batch.flush()
                    screen.hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_TERRAIN, System.nanoTime() - terStart)
                }
                entStart = if (profilingMatchFrame) System.nanoTime() else 0L
                g.drawEntities(batch, current.frame, singlePreviewForRender, effectiveSelectedIds)
                renderTacticalSpriteOverlays(cinemaModeEnabled = cinemaMode) {
                    TacticalBattlefieldOverlay.drawConstructionGhosts(
                        batch = batch,
                        session = current,
                        projection = g.projection,
                        activePreview = singlePreviewForRender,
                        spriteProvider = { g.unitBodyRegion(it) },
                        stampPreview = screen.mapInput.blueprintStampPreview,
                        rebuildMode = screen.mapInput.blueprintRebuildMode,
                        ghostDrawer = g.createBuildingGhostDrawer(batch),
                        linePreviews = if (linePreviewItems.size > 1) linePreviewItems else emptyList(),
                    )
                    screen.mapInput.groundActionPreview?.takeIf { it.areaRadius > 0.0 }?.let { preview ->
                        batch.end()
                        g.drawGroundActionAreaFill(shapes, preview)
                        batch.begin()
                    }
                    g.drawHealthBarFills(batch, current.frame, effectiveSelectedIds, alwaysShowHealthBars = alwaysShowHealthBars)
                    g.drawOrderRipples(batch, current.activeOrderRipples(), System.nanoTime())
                }
                batch.end()
            } finally {
                batch.shader = null
            }
            Gdx.gl.glEnable(GL20.GL_BLEND)
            Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
            renderTacticalAndDebugLinePass(
                cinemaModeEnabled = cinemaMode,
                shapes = shapes,
                session = current,
                projection = g.projection,
                theme = screen.uiThemeProvider.currentTheme(),
                effectiveDeveloperMode = screen.effectiveDeveloperMode,
                debugLayerState = screen.debugLayerState,
                singlePreviewForRender = singlePreviewForRender,
                stampPreview = screen.mapInput.blueprintStampPreview,
                rebuildMode = screen.mapInput.blueprintRebuildMode,
                blueprintDragBox = screen.mapInput.blueprintDragBox,
                blueprintDragBoxKind = screen.mapInput.blueprintDragBoxKind,
                linePreviews = if (linePreviewItems.size > 1) linePreviewItems else emptyList(),
                formationDeployState = screen.mapInput.formationDeployState,
                drawBaseOverlay = {
                    g.drawOverlay(
                        shapes, current.frame, effectiveSelectedIds, screen.mapInput.box,
                        singlePreviewForRender, screen.mapInput.groundActionPreview,
                        current.selectedId.takeUnless { screen.touchControls },
                        drawLegacyRallyAndPatrol = false,
                        alwaysShowHealthBars = alwaysShowHealthBars,
                    )
                },
                drawSandboxPick = {
                    screen.mapInput.sandboxPickPreview?.let { g.drawSandboxPick(shapes, current.frame, it) }
                },
                touchLongPressRing = if (screen.actorsInitialized && screen.touchControls) screen.mapInput.touchLongPressRing else null,
            )
            g.drawEngineeringFx(shapes, current.frame, deltaSec = frameDt, paused = simFrozen)
            g.drawFlameEffects(shapes, current.frame)
            val worldTexts = current.observation.worldTexts
            val suppressWorldText = screen.cinemaModeEnabled && screen.cinemaHideMapText
            syncSelectedUnitObstacles(current, g, viewport, cinemaMode, effectiveSelectedIds, stagePerWorldX, stagePerWorldY)
            val drawButtons = current.observation.buttons.isNotEmpty() && !cinemaMode && !screen.hudMenuOpen &&
                !screen.inMatchSettingsOpen && !screen.settlementOverlay.blocksBattlefieldInput &&
                (!screen.stepClock.isPaused || current.isReplaySession)
            screen.mapInput.campaign.beginFrame(current.takeIf { drawButtons })
            campaignButtons.bounds.clear()
            campaignButtons.collapsed.clear()
            tacticalDisplays.clear()
            val drawCues = current.observation.markers.isNotEmpty() || current.observation.unitTexts.isNotEmpty()
            if ((worldTexts.isNotEmpty() || drawButtons || drawCues) && screen.actorsInitialized && !suppressWorldText) {
                val bodyFont = screen.fontsProvider()?.body ?: screen.fallbackFontProvider()
                val boldFont = screen.fontsProvider()?.keyBold
                val white = screen.hudOverlay.skin.getRegion("white")
                val invScaleX = if (stagePerWorldX > 1e-5f) 1f / stagePerWorldX else 1f
                val invScaleY = if (stagePerWorldY > 1e-5f) 1f / stagePerWorldY else 1f
                val safeInsets = screen.hudOverlay.activeSafeInsets
                val pauseModalOpen = screen.stepClock.isPaused && !current.isReplaySession
                val hudChromeActive = !cinemaMode && !screen.inMatchSettingsOpen &&
                    !screen.hudMenuOpen && !pauseModalOpen &&
                    !screen.settlementOverlay.blocksBattlefieldInput && screen.hudOverlay.isVisible

                hudObstaclePoolUsed = 0
                hudObstaclesScratch.clear()

                val safeLeftBf = safeInsets.left.coerceAtLeast(0f) * invScaleX + 6f
                val safeBottomBf = safeInsets.bottom.coerceAtLeast(0f) * invScaleY + 6f
                val safeTopBf = battlefieldHeight - safeInsets.top.coerceAtLeast(0f) * invScaleY - 6f
                val safeRightBf = if (hudChromeActive) {
                    screen.hudOverlay.layout.sidebarLeft * invScaleX - 6f
                } else {
                    battlefieldWidth - safeInsets.right.coerceAtLeast(0f) * invScaleX - 6f
                }
                worldTextSafeBoundsScratch.set(
                    safeLeftBf,
                    safeBottomBf,
                    (safeRightBf - safeLeftBf).coerceAtLeast(1f),
                    (safeTopBf - safeBottomBf).coerceAtLeast(1f),
                )

                val reservedBannerRect = if (hudChromeActive) {
                    collectVisibleHudObstaclesAndBanner(
                        current = current,
                        viewport = viewport,
                        bodyFont = bodyFont,
                        boldFont = boldFont,
                        safeInsets = safeInsets,
                        invScaleX = invScaleX,
                        invScaleY = invScaleY,
                    )
                } else {
                    null
                }

                batch.begin()
                worldTextOverlay.draw(
                    batch = batch,
                    white = white,
                    bodyFont = bodyFont,
                    boldFont = boldFont,
                    projection = g.projection,
                    theme = screen.uiThemeProvider.currentTheme(),
                    worldTexts = worldTexts,
                    battlefieldWidth = battlefieldWidth,
                    battlefieldHeight = battlefieldHeight,
                    reservedHudRect = reservedBannerRect,
                    safeBattlefieldBounds = worldTextSafeBoundsScratch,
                    hudObstacleRects = hudObstaclesScratch,
                    unitObstacleRects = unitObstaclesScratch,
                )
                if (drawCues) {
                    tacticalDisplays.draw(
                        batch, g.atlases.white, bodyFont, boldFont, g.projection, current.frame, g.overhead,
                        worldTextSafeBoundsScratch, hudObstaclesScratch, reservedBannerRect, if (simFrozen) 0f else frameDt,
                    )
                }
                if (drawButtons && hudChromeActive) {
                    val dp = Gdx.graphics.density * battlefieldHeight / viewport.screenHeight.coerceAtLeast(1)
                    campaignButtons.draw(
                        batch, g.atlases.white, bodyFont, boldFont, g.projection, current.observation, screen.mapInput.campaign,
                        worldTextSafeBoundsScratch, hudObstaclesScratch, unitObstaclesScratch,
                        worldTextOverlay.lastDrawnBoundsForTest.values, reservedBannerRect, dp.coerceAtLeast(1f), tacticalDisplays,
                    )
                }
                batch.end()
            } else if (worldTexts.isEmpty() || suppressWorldText) {
                worldTextOverlay.lastDrawnBoundsForTest.clear()
                worldTextOverlay.lastDrawnScalesForTest.clear()
                worldTextOverlay.lastDrawnLeaderLinesForTest.clear()
            }
            if (profilingMatchFrame) screen.hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_ENTITIES, System.nanoTime() - entStart)
        } finally {
            ScissorStack.popScissors()
        }
        batch.projectionMatrix = viewport.camera.combined
        shapes.projectionMatrix = viewport.camera.combined
        if (!screen.inMatchSettingsOpen && !screen.cinemaModeEnabled) {
            val miniStart = if (profilingMatchFrame) System.nanoTime() else 0L
            val pulseProgress = if (screen.minimapPulseElapsed >= 0f) {
                (screen.minimapPulseElapsed / InGameMatchScreen.MINIMAP_PULSE_DURATION_SEC).coerceIn(0f, 1f)
            } else -1f
            val holdProgress = if (screen.touchControls && screen.minimapCapturedPointer != -1 &&
                !screen.minimapTouchDragging && !screen.minimapTouchLongPressFired && screen.minimapTouchHoldElapsed > 0.04f
            ) {
                (screen.minimapTouchHoldElapsed / InGameMatchScreen.MINIMAP_LONG_PRESS_SEC).coerceIn(0f, 1f)
            } else -1f
            val linePreviewItems = screen.mapInput.touchLinePlacementPreview?.items.orEmpty()
            val singlePreviewForRender = if (linePreviewItems.size > 1) null else screen.mapInput.constructionPreview
            val strategicProjections = BattlefieldTacticalOverlayRenderer.collectMinimapStrategicProjections(current, singlePreviewForRender)
            val effectiveViewerId = when {
                !current.isAllAiSpectator -> current.localPlayerId
                else -> current.spectatorViewPlayerId
            }
            g.drawMinimapEnhanced(
                shapes = shapes,
                frame = current.frame,
                batch = batch,
                pulseWorld = screen.minimapPulseWorld,
                pulseProgress = pulseProgress,
                holdWorld = if (holdProgress > 0f) screen.minimapTouchPressWorld else null,
                holdProgress = holdProgress,
                colorMode = settings.minimapColorMode,
                viewerPlayerId = effectiveViewerId,
                isAlliedProvider = { pid -> current.isAlliedPlayer(pid) },
                strategicProjections = strategicProjections,
            )
            if (profilingMatchFrame) screen.hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_MINIMAP, System.nanoTime() - miniStart)
            if (screen.cameraJoystickActive(paused)) drawCameraJoystick(shapes)
        }
    }

    fun renderModalLayerAndEndFrame(
        batch: SpriteBatch,
        viewport: ScreenViewport,
        profilingMatchFrame: Boolean,
        hudDrawStartNanos: Long,
    ) {
        val current = screen.session
        val pauseModalOpen = screen.stepClock.isPaused && current?.isReplaySession != true
        val showHudModal = current != null && !screen.inMatchSettingsOpen && screen.actorsInitialized &&
            !screen.cinemaModeEnabled && (screen.hudMenuOpen || pauseModalOpen)
        val showCinemaMapText = current != null && !screen.inMatchSettingsOpen && screen.actorsInitialized &&
            screen.cinemaModeEnabled && !screen.cinemaHideMapText
        val showSettlementModal = current != null && !screen.inMatchSettingsOpen && screen.actorsInitialized &&
            screen.settlementOverlay.blocksBattlefieldInput
        if (showHudModal || showCinemaMapText || showSettlementModal) {
            batch.projectionMatrix = viewport.camera.combined
            batch.begin()
            if (showHudModal && !showSettlementModal) {
                screen.hudOverlay.drawModalLayer(batch, 1f)
            } else if (showCinemaMapText && !showSettlementModal) {
                screen.hudOverlay.drawCinemaScreenTextOnly(batch, 1f)
            }
            if (showSettlementModal) {
                screen.settlementOverlay.drawHighestModalLayer(batch, 1f)
            }
            batch.end()
        }
        screen.graphics?.let { g -> g.atlases.dynamic?.endFrame((g.modRenderer?.pool?.count ?: 0) > 0) }
        if (profilingMatchFrame && current != null) {
            val endNs = System.nanoTime()
            screen.hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_HUD, endNs - hudDrawStartNanos)
            (Gdx.gl as? FrameGlCounters)?.let { counts ->
                screen.hotspotProfiler.recordDraws(counts.draws, counts.textures, counts.shaders)
            }
            screen.hotspotProfiler.endMatchFrame(
                stepIndex = current.observation.stepIndex,
                executedSubsteps = screen.lastPacingFrame.executedSteps,
                pendingSteps = screen.lastPacingFrame.pendingSteps,
                requestedRate = screen.stepClock.rate.multiplier,
                actualMultiplier = screen.stepClock.actualMultiplier,
                liveUnits = current.liveUnitCountForProfiler,
                activeFlowFields = current.activeFlowFieldCountForProfiler,
                cachedFlowFields = current.cachedFlowFieldCountForProfiler,
                endNanos = endNs,
                projectiles = current.projectileCountForProfiler,
                active = !screen.stepClock.isPaused && !screen.hudMenuOpen && !screen.inMatchSettingsOpen &&
                    !screen.settlementOverlay.blocksBattlefieldInput && !current.isMatchFinished,
            )
        }
    }

    fun buildAutomationSnapshot(
        presentationReady: Boolean,
        viewport: ScreenViewport,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
    ): Map<String, Any?> {
        val current = screen.session?.takeIf { it.isOpen }
        val g = screen.graphics
        val w = Gdx.graphics?.width ?: 1
        val h = Gdx.graphics?.height ?: 1
        val worldToScreenMap = if (current != null && g != null && presentationReady && screen.actorsInitialized) {
            val stagePerWorldX = viewport.worldWidth / battlefieldWidth
            val stagePerWorldY = viewport.worldHeight / battlefieldHeight
            fun toScreen(wx: Double, wy: Double): Vector2 {
                val stX = g.projection.x(wx) * stagePerWorldX
                val stY = g.projection.y(wy) * stagePerWorldY
                return screen.stage.stageToScreenCoordinates(Vector2(stX, stY))
            }
            val p0 = toScreen(0.0, 0.0)
            val p1 = toScreen(100.0, 100.0)
            mapOf(
                "offsetX" to p0.x.toDouble(),
                "offsetY" to p0.y.toDouble(),
                "scaleX" to ((p1.x - p0.x) / 100.0),
                "scaleY" to ((p1.y - p0.y) / 100.0),
            )
        } else null

        val p1Entities = if (current != null && worldToScreenMap != null) {
            val ox = worldToScreenMap.getValue("offsetX")
            val oy = worldToScreenMap.getValue("offsetY")
            val scX = worldToScreenMap.getValue("scaleX")
            val scY = worldToScreenMap.getValue("scaleY")
            val aliveP1 = current.observation.units.filter { it.alive && it.ownerPlayerId == current.localPlayerId }
            val buildingsAndBuilders = aliveP1.filter { current.isBuilding(it.typeId) || current.scenario.unitDefinitions[it.typeId]?.builder != null }
            val mobiles = aliveP1.filter { !current.isBuilding(it.typeId) && current.scenario.unitDefinitions[it.typeId]?.builder == null }
            (buildingsAndBuilders.take(12) + mobiles.take(16)).distinctBy { it.unitId }.map { u ->
                val sx = kotlin.math.round(ox + u.position.x * scX).toInt().coerceIn(0, (w - 1).coerceAtLeast(0))
                val sy = kotlin.math.round(oy + u.position.y * scY).toInt().coerceIn(0, (h - 1).coerceAtLeast(0))
                mapOf(
                    "unitId" to u.unitId, "typeId" to u.typeId, "mobile" to !current.isBuilding(u.typeId),
                    "worldX" to u.position.x, "worldY" to u.position.y, "screenX" to sx, "screenY" to sy,
                )
            }
        } else emptyList()

        return mapOf(
            "hasSession" to (current != null),
            "activeWorldId" to current?.activeWorldId,
            "isMultiWorld" to (current?.isMultiWorld == true),
            "subWorldIds" to (current?.subWorldIds ?: emptyList<String>()),
            "stepIndex" to current?.observation?.stepIndex,
            "rate" to screen.stepClock.rate.multiplier,
            "actualMultiplier" to screen.stepClock.actualMultiplier,
            "pendingSteps" to screen.lastPacingFrame.pendingSteps,
            "selectedCount" to (current?.selectedIds?.size ?: 0),
            "p1AliveCount" to (current?.observation?.units?.count { it.alive && it.ownerPlayerId == current.localPlayerId } ?: 0),
            "debugLayer" to mapOf(
                "enabled" to screen.debugLayerState.enabled,
                "showBoxes" to screen.debugLayerState.showBoxes,
                "showRoutes" to screen.debugLayerState.showRoutes,
                "showDetails" to screen.debugLayerState.showDetails,
                "showGrid" to screen.debugLayerState.showGrid,
                "showHotspots" to screen.debugLayerState.showHotspots,
            ),
            "visualAssets" to screen.activeVisuals?.let {
                mapOf("source" to it.selection.source.value, "profile" to it.profileId, "identity" to it.identity)
            },
            "camera" to g?.projection?.let { map ->
                mapOf(
                    "centerX" to map.camera.center.x, "centerY" to map.camera.center.y, "zoom" to map.camera.zoom,
                    "minZoom" to map.minZoom, "maxZoom" to map.maxZoom,
                    "worldWidth" to map.worldWidth, "worldHeight" to map.worldHeight,
                )
            },
            "terrainCache" to g?.let { gfx ->
                mapOf(
                    "fullBuilds" to gfx.terrainSpriteCacheBuildCount,
                    "dirtyChunkRebuilds" to gfx.dirtyTerrainChunkRebuildCount,
                    "lastRebuiltChunks" to gfx.lastRebuiltTerrainChunks.map { "${it.first},${it.second}" },
                )
            },
            "settlementPhase" to (if (screen.actorsInitialized) screen.settlementOverlay.phase.name else "HIDDEN"),
            "surrenderConfirmOpen" to (if (screen.actorsInitialized) screen.settlementOverlay.surrenderConfirmOpen else false),
            "commandConsoleOpen" to screen.commandConsoleOpen,
            "effectiveDeveloperMode" to screen.effectiveDeveloperMode,
            "messageFeedCount" to screen.messageStreamState.allEntries.size,
            "worldToScreen" to worldToScreenMap,
            "p1Entities" to p1Entities,
            "passableLandAnchors" to screen.cachedPassableLandAnchors,
        )
    }

    private fun drawCameraJoystick(shapes: ShapeRenderer) {
        val area = screen.cameraJoystickArea
        val radius = area.width / 2f
        val x = area.x + radius
        val y = area.y + radius
        val direction = screen.cameraJoystick.direction
        Gdx.gl.glEnable(GL20.GL_BLEND)
        Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
        shapes.begin(ShapeRenderer.ShapeType.Filled)
        shapes.setColor(UiTokens.RAIL.r, UiTokens.RAIL.g, UiTokens.RAIL.b, 0.45f)
        shapes.circle(x, y, radius, 40)
        shapes.setColor(0.788f, 0.820f, 0.835f, 0.55f)
        shapes.circle(x + direction.x.toFloat() * radius * .58f, y + direction.y.toFloat() * radius * .58f, radius * .35f, 28)
        shapes.end()
        shapes.begin(ShapeRenderer.ShapeType.Line)
        shapes.setColor(UiTokens.LINE.r, UiTokens.LINE.g, UiTokens.LINE.b, 0.90f)
        shapes.circle(x, y, radius, 40)
        shapes.end()
        Gdx.gl.glDisable(GL20.GL_BLEND)
    }

    companion object {
        internal fun shouldRenderBattlefieldOverlays(cinemaModeEnabled: Boolean): Boolean =
            !cinemaModeEnabled

        internal inline fun renderTacticalSpriteOverlays(
            cinemaModeEnabled: Boolean,
            drawOverlays: () -> Unit,
        ) {
            if (shouldRenderBattlefieldOverlays(cinemaModeEnabled)) {
                drawOverlays()
            }
        }

        internal fun renderTacticalAndDebugLinePass(
            cinemaModeEnabled: Boolean,
            shapes: ShapeRenderer?,
            session: com.rustedwarfare.reforge.client.session.SandboxSession,
            projection: MapProjection,
            theme: UiTheme,
            effectiveDeveloperMode: Boolean,
            debugLayerState: com.rustedwarfare.reforge.client.hud.HudDebugLayerState,
            singlePreviewForRender: com.rustedwarfare.reforge.client.session.ConstructionPreview? = null,
            stampPreview: com.rustedwarfare.reforge.client.session.BlueprintStampPreview? = null,
            rebuildMode: Boolean = false,
            blueprintDragBox: Pair<Position, Position>? = null,
            blueprintDragBoxKind: com.rustedwarfare.reforge.client.input.BlueprintDragBoxKind? = null,
            linePreviews: List<com.rustedwarfare.reforge.client.session.ConstructionPreview> = emptyList(),
            formationDeployState: com.rustedwarfare.reforge.client.input.TargetSelectionState.FormationDeploy? = null,
            drawBaseOverlay: () -> Unit = {},
            drawSandboxPick: () -> Unit = {},
            touchLongPressRing: com.rustedwarfare.reforge.client.input.TouchLongPressRingOverlay? = null,
            onCollisionDebugPass: (() -> Unit)? = null,
        ) {
            if (!shouldRenderBattlefieldOverlays(cinemaModeEnabled)) return
            if (shapes == null) {
                drawBaseOverlay()
                drawSandboxPick()
                if (effectiveDeveloperMode && debugLayerState.enabled) {
                    onCollisionDebugPass?.invoke()
                }
                return
            }
            shapes.begin(ShapeRenderer.ShapeType.Line)
            drawBaseOverlay()
            TacticalBattlefieldOverlay.drawTacticalWireframes(
                shapes = shapes,
                session = session,
                projection = projection,
                constructionPreview = singlePreviewForRender,
                theme = theme,
                stampPreview = stampPreview,
                rebuildMode = rebuildMode,
                blueprintDragBox = blueprintDragBox,
                blueprintDragBoxKind = blueprintDragBoxKind,
                linePreviews = linePreviews,
            )
            com.rustedwarfare.reforge.client.overlay.FormationDeploymentOverlay.draw(
                shapes = shapes,
                projection = projection,
                state = formationDeployState,
                collisionShapeOf = { uid -> session.unitsById[uid]?.let { session.movementCollisionForView(it) } },
            )
            drawSandboxPick()
            if (effectiveDeveloperMode && debugLayerState.enabled) {
                onCollisionDebugPass?.invoke()
                CollisionBoxView.draw(
                    shapes,
                    session,
                    projection,
                    selectedIds = session.selectedIds,
                    showBoxes = debugLayerState.showBoxes,
                    showRoutes = debugLayerState.showRoutes,
                    showDetails = debugLayerState.showDetails,
                    showGrid = debugLayerState.showGrid,
                )
            }
            session.moveArrivalMarker?.let { arrival ->
                val tx = projection.x(arrival.originalTarget.x)
                val ty = projection.y(arrival.originalTarget.y)
                val sx = projection.x(arrival.stoppedAt.x)
                val sy = projection.y(arrival.stoppedAt.y)
                shapes.color = Color.YELLOW
                shapes.line(tx - 6f, ty - 6f, tx + 6f, ty + 6f)
                shapes.line(tx - 6f, ty + 6f, tx + 6f, ty - 6f)
                shapes.line(tx, ty, sx, sy)
                shapes.color = Color.GREEN
                shapes.circle(sx, sy, 7f)
            }
            touchLongPressRing?.let { ring ->
                val themeColors = theme.colors
                shapes.color = if (ring.isBoxCharge) themeColors.value else themeColors.amber
                val r = 16f + 10f * ring.progress
                val cx = ring.uiCenter.x.toFloat()
                val cy = ring.uiCenter.y.toFloat()
                val segments = 24
                val drawn = (segments * ring.progress).toInt().coerceAtLeast(1)
                var prevX = cx + r
                var prevY = cy
                for (i in 1..drawn) {
                    val angle = (i.toDouble() / segments) * Math.PI * 2.0
                    val nx = cx + (kotlin.math.cos(angle) * r).toFloat()
                    val ny = cy + (kotlin.math.sin(angle) * r).toFloat()
                    shapes.line(prevX, prevY, nx, ny)
                    prevX = nx
                    prevY = ny
                }
            }
            shapes.end()
        }

        internal fun computePassableLandAnchors(
            map: MapDefinition,
            obs: PlayerObservation,
        ): List<Map<String, Double>> {
            val w = map.widthTiles
            val h = map.heightTiles
            if (w < 12 || h < 12) return emptyList()
            fun isClearPad(cx: Int, cy: Int, halfSpan: Int): Boolean {
                if (cx - halfSpan < 1 || cx + halfSpan >= w - 1 || cy - halfSpan < 1 || cy + halfSpan >= h - 1) return false
                for (r in (cy - halfSpan)..(cy + halfSpan)) {
                    for (c in (cx - halfSpan)..(cx + halfSpan)) {
                        if (map.blocking.isBlocked(c, r) || map.isResourcePool(c, r)) return false
                    }
                }
                return true
            }
            val base = obs.units.firstOrNull { it.alive && it.ownerPlayerId == obs.playerId }?.position
                ?: Position(w * map.tileWidth * 0.5, h * map.tileHeight * 0.5)
            val baseCol = (base.x / map.tileWidth).toInt().coerceIn(0, w - 1)
            val baseRow = (base.y / map.tileHeight).toInt().coerceIn(0, h - 1)
            val nearPads = mutableListOf<Pair<Int, Int>>()
            for (ring in 6..48 step 3) {
                if (nearPads.size >= 4) break
                val candidates = listOf(
                    (baseCol + ring) to baseRow,
                    (baseCol - ring) to baseRow,
                    baseCol to (baseRow + ring),
                    baseCol to (baseRow - ring),
                    (baseCol + ring) to (baseRow + ring),
                    (baseCol - ring) to (baseRow + ring),
                    (baseCol + ring) to (baseRow - ring),
                    (baseCol - ring) to (baseRow - ring),
                )
                for ((cc, rr) in candidates) {
                    if (nearPads.size >= 4) break
                    if (isClearPad(cc, rr, 3) && nearPads.all { kotlin.math.hypot((it.first - cc).toDouble(), (it.second - rr).toDouble()) >= 7.0 }) {
                        nearPads += cc to rr
                    }
                }
            }
            val farTargets = mutableListOf<Pair<Int, Int>>()
            val stepCol = maxOf(6, w / 9)
            val stepRow = maxOf(6, h / 9)
            for (rr in stepRow until (h - stepRow) step stepRow) {
                for (cc in stepCol until (w - stepCol) step stepCol) {
                    if (isClearPad(cc, rr, 2)) {
                        val distFromBase = kotlin.math.hypot((cc - baseCol).toDouble(), (rr - baseRow).toDouble())
                        if (distFromBase >= 22.0 && farTargets.all { kotlin.math.hypot((it.first - cc).toDouble(), (it.second - rr).toDouble()) >= 20.0 }) {
                            farTargets += cc to rr
                        }
                    }
                }
            }
            val orderedFar = farTargets.sortedBy { kotlin.math.hypot((it.first - baseCol).toDouble(), (it.second - baseRow).toDouble()) }.take(6)
            return (nearPads + orderedFar).map { (c, r) ->
                mapOf("x" to (c + 0.5) * map.tileWidth, "y" to (r + 0.5) * map.tileHeight)
            }
        }
    }
}

/** Counts actual GL submissions across sprite, shape and stage batches without polling glGetError. */
internal class FrameGlCounters(val raw: GL20) : GL20 by raw {
    var draws = 0
        private set
    var textures = 0
        private set
    var shaders = 0
        private set
    private var program = -1
    private var unit = GL20.GL_TEXTURE0
    private val bound = IntArray(32) { -1 }

    fun begin() {
        draws = 0
        textures = 0
        shaders = 0
        program = -1
        unit = GL20.GL_TEXTURE0
        bound.fill(-1)
    }

    override fun glDrawArrays(mode: Int, first: Int, count: Int) {
        raw.glDrawArrays(mode, first, count)
        draws++
    }

    override fun glDrawElements(mode: Int, count: Int, type: Int, indices: Int) {
        raw.glDrawElements(mode, count, type, indices)
        draws++
    }

    override fun glDrawElements(mode: Int, count: Int, type: Int, indices: java.nio.Buffer?) {
        raw.glDrawElements(mode, count, type, indices)
        draws++
    }

    override fun glActiveTexture(texture: Int) {
        raw.glActiveTexture(texture)
        unit = texture
    }

    override fun glBindTexture(target: Int, texture: Int) {
        raw.glBindTexture(target, texture)
        val i = unit - GL20.GL_TEXTURE0
        if (target == GL20.GL_TEXTURE_2D && i in bound.indices && bound[i] != texture) {
            bound[i] = texture
            textures++
        }
    }

    override fun glUseProgram(program: Int) {
        raw.glUseProgram(program)
        if (this.program != program) shaders++
        this.program = program
    }
}
