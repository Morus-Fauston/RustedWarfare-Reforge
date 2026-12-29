package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import java.nio.file.Path
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*

/**
 * Reusable large battlefield map preview box rendering real-time terrain, ore pools,
 * player-colored numbered spawn pins (`1..N`), and dashed empty spawn slots (UI Supplement §4.1 & §5).
 */
internal class TacticalBattlefieldPreviewActor(
    private val skin: Skin,
    private val themeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val mapEntryProvider: () -> MapPickerEntry,
    private val seatsProvider: () -> List<MatchSeatConfig>,
    private val maxSpawnsProvider: () -> Int,
    private val onSpawnPointClicked: ((Int) -> Unit)? = null,
    private val selectedSeatIdProvider: (() -> Int?)? = null,
    private val visualsProvider: () -> PreparedVisualAssets? = { null },
    private val originalDirectoryProvider: () -> Path? = { OutGameMapCatalog.defaultOriginalDirectory },
) : Actor(), AutoCloseable {

    internal data class SpawnPinRect(
        val spawnIndex: Int,
        val localX: Float,
        val localY: Float,
        val size: Float,
    )

    private data class PreviewTexKey(
        val mapId: String,
        val widthTiles: Int,
        val heightTiles: Int,
        val visualContext: String,
        val themeId: String,
        val wellBits: Int,
        val boneHiBits: Int,
        val allyBits: Int,
    )

    private data class SyntheticSpawnCacheKey(
        val mapId: String,
        val mapRef: com.rustedwarfare.reforge.core.content.MapDefinition,
        val totalSpawns: Int,
        val baseSpawnCount: Int,
    )

    private val glyphLayout = GlyphLayout()
    private var cachedKey: PreviewTexKey? = null
    private var cachedTexture: Texture? = null
    private var hoveredSpawnIndex: Int? = null
    private var cachedSyntheticKey: SyntheticSpawnCacheKey? = null
    private var cachedSyntheticSpawns: Map<Int, Pair<Float, Float>> = emptyMap()

    init {
        touchable = if (onSpawnPointClicked != null) Touchable.enabled else Touchable.disabled
        if (onSpawnPointClicked != null) {
            addListener(object : InputListener() {
                override fun mouseMoved(event: InputEvent, x: Float, y: Float): Boolean {
                    hoveredSpawnIndex = hitSpawnPoint(x, y)
                    return false
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) hoveredSpawnIndex = null
                }

                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (pointer != 0 || button != 0) return false
                    return hitSpawnPoint(x, y) != null
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != 0 || button != 0) return
                    val hit = hitSpawnPoint(x, y) ?: return
                    onSpawnPointClicked.invoke(hit)
                }
            })
        }
    }

    internal fun computeFitRect(): MapPreviewFitRect {
        val entry = mapEntryProvider()
        return MapPreviewFitRect.forMap(0f, 0f, width, height, entry.mapDefinition)
    }

    internal fun computeSpawnPinRects(): List<SpawnPinRect> {
        if (width <= 0f || height <= 0f) return emptyList()
        val entry = mapEntryProvider()
        val seats = seatsProvider()
        val fit = MapPreviewFitRect.forMap(0f, 0f, width, height, entry.mapDefinition)
        val totalSpawns = maxOf(
            maxSpawnsProvider(),
            seats.maxOfOrNull { it.spawnPoint } ?: 0,
            seats.size,
        ).coerceIn(2, MatchSeatConfig.MAX_SEATS)
        val baseSpawns = entry.spawnPointsNormalized
        val synthKey = SyntheticSpawnCacheKey(entry.id, entry.mapDefinition, totalSpawns, baseSpawns.size)
        val syntheticMap = if (cachedSyntheticKey == synthKey) {
            cachedSyntheticSpawns
        } else {
            val computed = HashMap<Int, Pair<Float, Float>>()
            for (spawnIdx in (baseSpawns.size + 1)..totalSpawns) {
                computed[spawnIdx] = TmxSkirmishScenarioBuilder.resolveNormalizedSyntheticSpawn(
                    map = entry.mapDefinition,
                    indexZeroBased = spawnIdx - 1,
                    totalSpawns = totalSpawns,
                )
            }
            cachedSyntheticKey = synthKey
            cachedSyntheticSpawns = computed
            computed
        }
        val pinSize = if (min(fit.width, fit.height) >= 300f) 24f else 20f
        val out = ArrayList<SpawnPinRect>(totalSpawns)
        for (spawnIdx in 1..totalSpawns) {
            val (nx, ny) = if (spawnIdx - 1 < baseSpawns.size) {
                baseSpawns[spawnIdx - 1]
            } else {
                syntheticMap[spawnIdx] ?: TmxSkirmishScenarioBuilder.resolveNormalizedSyntheticSpawn(
                    map = entry.mapDefinition,
                    indexZeroBased = spawnIdx - 1,
                    totalSpawns = totalSpawns,
                )
            }
            val px = (fit.spawnCenterX(nx) - pinSize * 0.5f).roundToInt().toFloat()
            val py = (fit.spawnCenterY(ny) - pinSize * 0.5f).roundToInt().toFloat()
            out += SpawnPinRect(spawnIdx, px, py, pinSize)
        }
        return out
    }

    internal fun hitSpawnPoint(localX: Float, localY: Float, pad: Float = 5f): Int? {
        val pins = computeSpawnPinRects()
        for (pin in pins) {
            if (localX in (pin.localX - pad)..(pin.localX + pin.size + pad) &&
                localY in (pin.localY - pad)..(pin.localY + pin.size + pad)
            ) {
                return pin.spawnIndex
            }
        }
        return null
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (width <= 0f || height <= 0f) return
        val saved = batch.packedColor
        val theme = themeProvider.currentTheme()
        val white = skin.getRegion("white")
        val entry = mapEntryProvider()

        OutGameDraw.fillRect(batch, white, x, y, width, height, theme.colors.well, parentAlpha)

        val tex = ensureTexture(entry, theme)
        val fit = MapPreviewFitRect.forMap(x, y, width, height, entry.mapDefinition)

        if (tex != null) {
            batch.setColor(1f, 1f, 1f, parentAlpha)
            batch.draw(tex, fit.x, fit.y, fit.width, fit.height)
        }

        // Resolve normalized spawn coordinates for `1..maxSpawns` inside aspect-fitted map rect
        val seatsBySpawn = seatsProvider().associateBy { it.spawnPoint }
        val pinRects = computeSpawnPinRects()
        val font = fontsProvider()?.keyBold ?: fontsProvider()?.smallMono ?: fallbackFontProvider()

        for (pin in pinRects) {
            val spawnIdx = pin.spawnIndex
            val px = x + pin.localX
            val py = y + pin.localY
            val pinSize = pin.size
            val holder = seatsBySpawn[spawnIdx]
            val isHovered = onSpawnPointClicked != null && hoveredSpawnIndex == spawnIdx

            if (holder != null) {
                val pCol = theme.palettes.playerColor(holder.colorIndex)
                val isSelectedHolder = onSpawnPointClicked != null && selectedSeatIdProvider?.invoke() == holder.seatId
                val frameDark = if (theme.colors.well.r < theme.colors.boneHi.r) theme.colors.well else theme.colors.boneHi
                OutGameDraw.fillRect(batch, white, px - 1f, py - 2f, pinSize + 2f, pinSize + 2f, theme.outGame.panelShadow, parentAlpha)
                OutGameDraw.fillRect(batch, white, px, py, pinSize, pinSize, pCol, parentAlpha)
                if (isSelectedHolder) {
                    OutGameDraw.strokeRect(batch, white, px - 3f, py - 3f, pinSize + 6f, pinSize + 6f, 2f, theme.colors.rust, parentAlpha)
                    OutGameDraw.strokeRect(batch, white, px, py, pinSize, pinSize, 1.5f, theme.colors.boneHi, parentAlpha)
                } else {
                    val borderCol = if (isHovered) theme.colors.rust else frameDark
                    OutGameDraw.strokeRect(batch, white, px, py, pinSize, pinSize, if (isHovered) 2.5f else 1.5f, borderCol, parentAlpha)
                }

                val numText = spawnIdx.toString()
                glyphLayout.setText(font, numText)
                val luma = 0.2126f * pCol.r + 0.7152f * pCol.g + 0.0722f * pCol.b
                val darkInk = if (theme.colors.ink.r < 0.3f) theme.colors.ink else theme.outGame.textStrong
                val lightInk = if (theme.colors.ink.r > 0.7f) theme.colors.ink else theme.outGame.textStrong
                val numColor = if (luma >= 0.44f) darkInk else lightInk
                val prev = font.color.cpy()
                font.setColor(numColor.r, numColor.g, numColor.b, numColor.a * parentAlpha)
                font.draw(batch, numText, px + (pinSize - glyphLayout.width) * 0.5f, py + (pinSize + glyphLayout.height) * 0.5f)
                font.color = prev
            } else {
                val emptyBg = theme.colors.well.cpy().apply { a = if (isHovered) 0.78f else 0.56f }
                OutGameDraw.fillRect(batch, white, px, py, pinSize, pinSize, emptyBg, parentAlpha)
                if (isHovered) {
                    OutGameDraw.strokeRect(batch, white, px, py, pinSize, pinSize, 2f, theme.colors.rust, parentAlpha)
                } else {
                    OutGameButton.drawDashedRect(batch, white, px, py, pinSize, pinSize, theme.colors.dim, parentAlpha, dash = 4f, gap = 3f)
                }
                val numText = spawnIdx.toString()
                glyphLayout.setText(font, numText)
                val prev = font.color.cpy()
                val fg = if (isHovered) theme.outGame.textStrong else theme.colors.dim
                font.setColor(fg.r, fg.g, fg.b, fg.a * parentAlpha)
                font.draw(batch, numText, px + (pinSize - glyphLayout.width) * 0.5f, py + (pinSize + glyphLayout.height) * 0.5f)
                font.color = prev
            }
        }

        if (onSpawnPointClicked != null && !entry.mapDefinition.lobby.locked) {
            val hintFont = fontsProvider()?.small ?: font
            val hint = UiStrings.get("lobby.spawnClickHint")
            glyphLayout.setText(hintFont, hint)
            val padX = 7f
            val padY = 4f
            val pillW = glyphLayout.width + padX * 2f
            val pillH = glyphLayout.height + padY * 2f
            val pillX = x + 8f
            val pillY = y + 8f
            val bg = theme.colors.well.cpy().apply { a = 0.72f }
            OutGameDraw.fillRect(batch, white, pillX, pillY, pillW, pillH, bg, parentAlpha)
            val prev = hintFont.color.cpy()
            hintFont.setColor(theme.colors.dim.r, theme.colors.dim.g, theme.colors.dim.b, 0.92f * parentAlpha)
            hintFont.draw(batch, hint, pillX + padX, pillY + (pillH + glyphLayout.height) * 0.5f)
            hintFont.color = prev
        }

        OutGameDraw.strokeRect(batch, white, x, y, width, height, 1f, theme.colors.line, parentAlpha)
        batch.packedColor = saved
    }

    private fun ensureTexture(entry: MapPickerEntry, theme: UiTheme): Texture? {
        if (com.badlogic.gdx.Gdx.gl == null) return null
        val visuals = visualsProvider()
        val origDir = originalDirectoryProvider()
        val key = PreviewTexKey(
            mapId = entry.id,
            widthTiles = entry.mapDefinition.widthTiles,
            heightTiles = entry.mapDefinition.heightTiles,
            visualContext = RealBiomeMapPreviewSynthesizer.visualContextSignature(visuals, origDir),
            themeId = theme.id,
            wellBits = Color.rgba8888(theme.colors.well),
            boneHiBits = Color.rgba8888(theme.colors.boneHi),
            allyBits = Color.rgba8888(theme.outGame.ally),
        )
        if (cachedKey == key && cachedTexture != null) return cachedTexture
        cachedTexture?.let { runCatching { it.dispose() } }
        val pm = RealBiomeMapPreviewSynthesizer.renderPreviewPixmap(
            map = entry.mapDefinition,
            maxEdgePx = 512,
            theme = theme,
            visuals = visuals,
            originalDirectory = origDir,
        )
        val tex = try {
            Texture(pm).also { it.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear) }
        } finally {
            pm.dispose()
        }
        cachedKey = key
        cachedTexture = tex
        return tex
    }

    override fun close() {
        cachedTexture?.let { runCatching { it.dispose() } }
        cachedTexture = null
        cachedKey = null
    }
}

/**
 * Left-narrow / right-wide Skirmish Lobby screen (`遭遇战`, UI Supplement §4.1–§4.2).
 *
 * Preserves full configuration across `MAIN_MENU` round-trips and post-match `returnToLobby()`.
 */
internal class SkirmishLobbyScreen(
    private val skin: Skin,
    private val appShell: AppShell,
    val lobbyState: SkirmishLobbyState,
    private val themeProvider: UiThemeProvider,
    private val iconsProvider: () -> OutGameControlIcons?,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val canStartProvider: () -> Boolean = { true },
    private val statusMessageProvider: () -> String? = { null },
    private val onNavigateBack: () -> Unit,
    private val onOpenMapPicker: (currentMapId: String, onChosen: (MapPickerEntry) -> Unit) -> Unit,
    private val onStartMatch: (SkirmishLaunchConfig) -> Unit,
    private val onConfigMutated: () -> Unit = {},
    private val visualsProvider: () -> PreparedVisualAssets? = { null },
    private val originalDirectoryProvider: () -> Path? = { OutGameMapCatalog.defaultOriginalDirectory },
    private val warning: MapHazardConfirmModal? = null,
    private val soundSink: UiSoundSink = UiSoundSink.NONE,
) : Group(), AutoCloseable {

    var onLoadMatch: () -> Unit = {}
    var onOpenReplays: () -> Unit = {}
    val replaysButton = OutGameButton(
        skin = skin, themeProvider = themeProvider, fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider, labelProvider = { UiStrings.get("replay.lobby") },
        variant = OutGameButton.Variant.SECONDARY, soundSink = soundSink,
        onClick = { onOpenReplays() },
    )
    val loadMatchButton = OutGameButton(
        skin = skin, themeProvider = themeProvider, fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider, labelProvider = { UiStrings.get("save.lobby") },
        variant = OutGameButton.Variant.SECONDARY, soundSink = soundSink,
        onClick = { onLoadMatch() },
    )

    private val glyphLayout = GlyphLayout()

    var onEncyclopedia: () -> Unit = {}
    private val encyclopedia = OutGameButton(
        skin, themeProvider, fontsProvider, fallbackFontProvider, { book("title") },
        OutGameButton.Variant.PRIMARY, soundSink = soundSink, onClick = { onEncyclopedia() },
    )

    val topBar = SubPageTopBar(
        skin = skin,
        titleKey = "lobby.title",
        widthMode = OutGameWidthMode.FULL_INSET,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        soundSink = soundSink,
        onBack = {
            UnifiedDropdown.closeAllOpenDropdowns(stage)
            stage?.unfocusAll()
            onNavigateBack()
        },
    )

    private val panelShell = OutGamePanelShell(
        skin = skin,
        widthMode = OutGameWidthMode.FULL_INSET,
        themeProvider = themeProvider,
    )

    val winModeSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = SkirmishWinMode.entries,
        initialSelected = lobbyState.winMode,
        labelOf = { it.localizedLabel() },
        soundSink = soundSink,
        onSelected = { mode ->
            lobbyState.updateWinMode(mode)
            onConfigMutated()
        },
    )

    val fogModeSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = SkirmishFogMode.entries,
        initialSelected = lobbyState.fogMode,
        labelOf = { it.localizedLabel() },
        soundSink = soundSink,
        onSelected = { mode ->
            lobbyState.fogMode = mode
            onConfigMutated()
        },
    )

    val startingCreditsDropdown = UnifiedDropdown(
        skin = skin,
        themeProvider = themeProvider,
        iconsProvider = iconsProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = SkirmishStartingCredits.SKIRMISH_OPTIONS,
        initialSelected = lobbyState.startingCredits,
        labelOf = { it.localizedLabel() },
        useMonoFont = true,
        soundSink = soundSink,
        onSelected = { credits ->
            lobbyState.startingCredits = credits
            onConfigMutated()
        },
    )

    val moreSettingsButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = { UiStrings.get("lobby.moreSettings") },
        variant = OutGameButton.Variant.SECONDARY,
        indicatorDotProvider = { lobbyState.moreRules.hasNonDefault },
        soundSink = soundSink,
        clickSound = null,
        onClick = { moreSettingsModal.open() },
    )

    val spectatorToggleButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = { UiStrings.get("lobby.spectatorToggle") },
        variant = OutGameButton.Variant.SECONDARY,
        indicatorDotProvider = { lobbyState.spectatorMode },
        soundSink = soundSink,
        onClick = {
            lobbyState.toggleSpectatorMode()
            slotTableView.syncRows(forceRebuild = true)
            onConfigMutated()
        },
    )

    val slotTableView = MatchSlotTableView(
        skin = skin,
        lobbyState = lobbyState,
        themeProvider = themeProvider,
        iconsProvider = iconsProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        onStateChanged = { onConfigMutated() },
        isOnlineMultiplayer = false,
        soundSink = soundSink,
    )

    private val briefing = object : Actor() {
        private val body = GlyphLayout()
        override fun draw(batch: Batch, parentAlpha: Float) {
            val plan = lobbyState.selectedMap.mapDefinition.lobby
            val label = when {
                plan.locked -> "maps.locked"
                plan.teams.isNotEmpty() -> "maps.suggested"
                else -> "maps.briefing"
            }
            val theme = themeProvider.currentTheme()
            val white = skin.getRegion("white")
            OutGameDraw.fillRect(batch, white, x, y, width, height, theme.colors.well, parentAlpha)
            OutGameDraw.fillRect(batch, white, x, y, 4f, height, theme.colors.rust, parentAlpha)
            val font = fontsProvider()?.body ?: fallbackFontProvider()
            val message = UiStrings.get(label) + "  /  " + plan.briefing
            body.setText(font, message, theme.outGame.textStrong, width - 28f, com.badlogic.gdx.utils.Align.left, true)
            if (body.height > height - 8f) {
                body.setText(font, OutGameDraw.ellipsizeMiddle(font, message, width - 28f), theme.outGame.textStrong,
                    width - 28f, com.badlogic.gdx.utils.Align.left, false)
            }
            font.draw(batch, body, x + 14f, y + (height + body.height) * .5f)
        }
    }

    private val warningBadge = object : Actor() {
        init {
            addListener(object : com.badlogic.gdx.scenes.scene2d.utils.ClickListener() {
                override fun clicked(event: InputEvent, x: Float, y: Float) {
                    warning?.details(lobbyState.selectedMap)
                }
            })
        }
        override fun draw(batch: Batch, parentAlpha: Float) {
            drawHazardBadge(batch, skin.getRegion("white"), fontsProvider()?.small ?: fallbackFontProvider(),
                x, y, width, parentAlpha)
        }
    }

    val previewActor = TacticalBattlefieldPreviewActor(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        mapEntryProvider = { lobbyState.selectedMap },
        seatsProvider = { lobbyState.seats },
        maxSpawnsProvider = { lobbyState.availableSpawnCount },
        onSpawnPointClicked = { spawnIdx ->
            if (lobbyState.clickSpawnPointOnPreview(spawnIdx)) {
                soundSink.play(ClientUiSoundCue.UI_CLICK)
                slotTableView.syncRows(forceRebuild = false)
                onConfigMutated()
            }
        },
        selectedSeatIdProvider = { lobbyState.seats.getOrNull(lobbyState.effectiveSelectedSeatIndex())?.seatId },
        visualsProvider = visualsProvider,
        originalDirectoryProvider = originalDirectoryProvider,
    )

    val selectMapButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = { UiStrings.get("lobby.selectMap") },
        variant = OutGameButton.Variant.SECONDARY,
        soundSink = soundSink,
        clickSound = ClientUiSoundCue.UI_MODAL_OPEN,
        onClick = {
            UnifiedDropdown.closeAllOpenDropdowns(stage)
            stage?.unfocusAll()
            onOpenMapPicker(lobbyState.selectedMap.id) { chosen ->
                applySelectedMap(chosen)
            }
        },
    )

    val startMatchButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = {
            if (lobbyState.spectatorMode) UiStrings.get("lobby.startSpectate") else UiStrings.get("lobby.startMatch")
        },
        variant = OutGameButton.Variant.PRIMARY,
        soundSink = soundSink,
        clickSound = null,
        disabledClickSound = ClientUiSoundCue.UI_ERROR,
        onClick = {
            UnifiedDropdown.closeAllOpenDropdowns(stage)
            stage?.unfocusAll()
            if (canStartProvider()) {
                soundSink.play(ClientUiSoundCue.UI_MATCH_START)
                onStartMatch(lobbyState.buildLaunchConfig())
            } else {
                soundSink.play(ClientUiSoundCue.UI_ERROR)
            }
        },
    )

    val moreSettingsModal = MoreMatchSettingsModal(
        skin = skin,
        appShell = appShell,
        lobbyState = lobbyState,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        onRulesUpdated = { onConfigMutated() },
        soundSink = soundSink,
    )

    // Cached layout coordinates inside panelShell
    private var leftColW = 572f
    private var rulesDividerY = 0f
    private var winLabelX = 0f
    private var winLabelY = 0f
    private var fogLabelX = 0f
    private var fogLabelY = 0f
    private var fundsLabelX = 0f
    private var fundsLabelY = 0f
    private var rightPadX = 0f
    private var rightInnerW = 400f
    private var rightHeaderBaselineY = 0f

    private val panelOverlayLabels = object : Actor() {
        init {
            touchable = Touchable.disabled
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            val saved = batch.packedColor
            val theme = themeProvider.currentTheme()
            val white = skin.getRegion("white")
            val ox = x
            val oy = y

            // Vertical divider between left narrow column and right wide preview column
            OutGameDraw.fillRect(batch, white, ox + leftColW, oy + 1f, 1f, panelShell.height - 2f, theme.colors.line, parentAlpha)
            // Horizontal divider beneath top rules row in left column
            OutGameDraw.fillRect(batch, white, ox + 20f, oy + rulesDividerY, leftColW - 40f, 1f, theme.colors.line, parentAlpha)

            // Top rule labels (`胜负模式`, `战争迷雾`, `初始资金`)
            val lblFont = fontsProvider()?.small ?: fontsProvider()?.body ?: fallbackFontProvider()
            val prevLbl = lblFont.color.cpy()
            val dim = theme.colors.dim
            lblFont.setColor(dim.r, dim.g, dim.b, dim.a * parentAlpha)
            lblFont.draw(batch, UiStrings.get("lobby.winMode"), ox + winLabelX, oy + winLabelY)
            lblFont.draw(batch, UiStrings.get("lobby.fog"), ox + fogLabelX, oy + fogLabelY)
            lblFont.draw(batch, UiStrings.get("lobby.startingFunds"), ox + fundsLabelX, oy + fundsLabelY)
            lblFont.color = prevLbl

            // Right column header: left `战场地图` + right `{NAME} · {N}P`
            val secFont = fontsProvider()?.sectionTitle ?: fontsProvider()?.title ?: fallbackFontProvider()
            val prevSec = secFont.color.cpy()
            val strong = theme.outGame.textStrong
            val mapHeaderTitle = UiStrings.get("lobby.battlefieldMap")
            glyphLayout.setText(secFont, mapHeaderTitle)
            val mapTitleW = glyphLayout.width
            secFont.setColor(strong.r, strong.g, strong.b, strong.a * parentAlpha)
            secFont.draw(batch, mapHeaderTitle, ox + rightPadX, oy + rightHeaderBaselineY)
            secFont.color = prevSec

            val infoFont = fontsProvider()?.keyBold ?: fontsProvider()?.command ?: fallbackFontProvider()
            val mapSummary = UiStrings.format(
                "lobby.mapPlayersFormat",
                "NAME" to lobbyState.selectedMap.localizedTitle(),
                "N" to lobbyState.availableSpawnCount,
            )
            val fittedSummary = OutGameDraw.ellipsizeMiddle(infoFont, mapSummary, (rightInnerW - mapTitleW - 14f).coerceAtLeast(48f), glyphLayout)
            glyphLayout.setText(infoFont, fittedSummary)
            val prevInfo = infoFont.color.cpy()
            infoFont.setColor(strong.r, strong.g, strong.b, strong.a * parentAlpha)
            infoFont.draw(batch, fittedSummary, ox + rightPadX + rightInnerW - glyphLayout.width, oy + rightHeaderBaselineY)
            infoFont.color = prevInfo

            // Optional fallback/error banner (`requiredObjectives` fallback or invalid `.tmx` path)
            val bannerMsg = statusMessageProvider()?.takeIf { it.isNotBlank() }
                ?: lobbyState.winConditionFallbackNoticeKey?.let { UiStrings.get(it) }
            if (!bannerMsg.isNullOrBlank()) {
                val noteFont = fontsProvider()?.small ?: lblFont
                glyphLayout.setText(noteFont, bannerMsg)
                val prevN = noteFont.color.cpy()
                val col = theme.colors.amber
                noteFont.setColor(col.r, col.g, col.b, col.a * parentAlpha)
                noteFont.draw(batch, bannerMsg, ox + rightPadX + 8f, oy + previewActor.y + 18f)
                noteFont.color = prevN
            }

            batch.packedColor = saved
        }
    }

    init {
        setTransform(false)
        panelShell.addActor(panelOverlayLabels)
        panelShell.addActor(winModeSegmented)
        panelShell.addActor(fogModeSegmented)
        panelShell.addActor(startingCreditsDropdown)
        panelShell.addActor(moreSettingsButton)
        panelShell.addActor(slotTableView)
        panelShell.addActor(spectatorToggleButton)
        panelShell.addActor(previewActor)
        panelShell.addActor(warningBadge)
        panelShell.addActor(briefing)
        panelShell.addActor(selectMapButton)
        panelShell.addActor(startMatchButton)

        addActor(panelShell)
        addActor(topBar)
        addActor(encyclopedia)
        addActor(replaysButton)
        addActor(loadMatchButton)
        addActor(moreSettingsModal)
    }

    fun applySelectedMap(entry: MapPickerEntry) {
        lobbyState.selectMapEntry(entry)
        winModeSegmented.setSelectedSilently(lobbyState.winMode)
        slotTableView.syncRows(forceRebuild = true)
        onConfigMutated()
    }

    fun syncControlsFromState() {
        winModeSegmented.setOptionsAndSelection(SkirmishWinMode.entries, lobbyState.winMode)
        fogModeSegmented.setOptionsAndSelection(SkirmishFogMode.entries, lobbyState.fogMode)
        startingCreditsDropdown.setOptionsAndSelection(SkirmishStartingCredits.SKIRMISH_OPTIONS, lobbyState.startingCredits)
        slotTableView.syncRows(forceRebuild = true)
        if (moreSettingsModal.isVisible) {
            moreSettingsModal.syncFromState()
        }
    }

    fun updateLayout(stageWidth: Float, stageHeight: Float) {
        setBounds(0f, 0f, stageWidth, stageHeight)
        topBar.updateBounds(stageWidth, stageHeight)
        encyclopedia.setBounds(topBar.x + topBar.backButtonActor.width + 10f, topBar.y + 2f, 192f, 32f)
        val topBtnW = 128f
        loadMatchButton.setBounds(topBar.x + topBar.width - topBtnW, topBar.y + 2f, topBtnW, 32f)
        replaysButton.setBounds(loadMatchButton.x - 8f - topBtnW, topBar.y + 2f, topBtnW, 32f)
        panelShell.updateShellBounds(stageWidth, stageHeight)
        moreSettingsModal.updateModalBounds(stageWidth, stageHeight)

        startMatchButton.enabled = canStartProvider()
        slotTableView.enabled = !lobbyState.seatsLocked
        spectatorToggleButton.enabled = !lobbyState.seatsLocked
        moreSettingsButton.enabled = !lobbyState.seatsLocked

        val shellW = panelShell.width
        val shellH = panelShell.height
        panelOverlayLabels.setBounds(0f, 0f, shellW, shellH)

        // Left narrow column (`612px` on 1280x720+, proportional on 960x640; keeps right preview wider)
        leftColW = when {
            shellW >= 1220f -> 612f
            shellW >= 1120f -> 584f
            else -> (shellW * 0.56f).roundToInt().toFloat().coerceIn(488f, 584f)
        }
        val leftPad = 20f
        val leftInnerW = leftColW - leftPad * 2f

        val font = fontsProvider()?.keyBold ?: fontsProvider()?.command ?: fallbackFontProvider()
        fun measureSegmentedWidth(labels: List<String>, extraPerSeg: Float = 14f): Float {
            var sum = 0f
            for (l in labels) {
                glyphLayout.setText(font, l)
                sum += glyphLayout.width + extraPerSeg
            }
            return sum.roundToInt().toFloat()
        }

        val winW = measureSegmentedWidth(SkirmishWinMode.entries.map { it.localizedLabel() }, extraPerSeg = 14f)
        val fogW = measureSegmentedWidth(SkirmishFogMode.entries.map { it.localizedLabel() }, extraPerSeg = 22f)
        val fundsW = 84f
        glyphLayout.setText(font, UiStrings.get("lobby.moreSettings"))
        val moreW = max(78f, (glyphLayout.width + if (lobbyState.moreRules.hasNonDefault) 28f else 20f).roundToInt().toFloat())
        val ctrlH = 30f
        val gap = 8f

        if (winW + fogW + fundsW + moreW + gap * 3f <= leftInnerW) {
            // Standard widescreen single-row top rules bar (exact mockup layout)
            val ctrlY = shellH - 18f - 18f - ctrlH
            val lblY = ctrlY + ctrlH + 15f
            var cx = leftPad
            winLabelX = cx
            winLabelY = lblY
            winModeSegmented.setBounds(cx, ctrlY, winW, ctrlH)
            cx += winW + gap

            fogLabelX = cx
            fogLabelY = lblY
            fogModeSegmented.setBounds(cx, ctrlY, fogW, ctrlH)
            cx += fogW + gap

            fundsLabelX = cx
            fundsLabelY = lblY
            startingCreditsDropdown.setBounds(cx, ctrlY, fundsW, ctrlH)

            moreSettingsButton.setBounds(leftPad + leftInnerW - moreW, ctrlY, moreW, ctrlH)
            rulesDividerY = ctrlY - 14f
        } else {
            // Compact narrow-window (`960x640` / long English labels) 2-row fallback with zero overlap
            val row1CtrlY = shellH - 16f - 16f - ctrlH
            val row1LblY = row1CtrlY + ctrlH + 13f
            winLabelX = leftPad
            winLabelY = row1LblY
            winModeSegmented.setBounds(leftPad, row1CtrlY, winW.coerceAtMost(leftInnerW - fundsW - moreW - 16f), ctrlH)

            fundsLabelX = winModeSegmented.x + winModeSegmented.width + gap
            fundsLabelY = row1LblY
            startingCreditsDropdown.setBounds(fundsLabelX, row1CtrlY, fundsW, ctrlH)
            moreSettingsButton.setBounds(leftPad + leftInnerW - moreW, row1CtrlY, moreW, ctrlH)

            val row2CtrlY = row1CtrlY - 24f - ctrlH
            fogLabelX = leftPad
            fogLabelY = row2CtrlY + ctrlH + 14f
            fogModeSegmented.setBounds(leftPad, row2CtrlY, fogW.coerceAtMost(leftInnerW), ctrlH)
            rulesDividerY = row2CtrlY - 12f
        }

        val tableBottomPad = 14f
        val tableTopY = rulesDividerY - 14f
        slotTableView.setBounds(leftPad, tableBottomPad, leftInnerW, max(140f, tableTopY - tableBottomPad))

        // Place `观战席 (全 AI)` button cleanly in the seat section header bar to the left of `混战`
        val specFont = fontsProvider()?.command ?: fallbackFontProvider()
        glyphLayout.setText(specFont, UiStrings.get("lobby.spectatorToggle"))
        val specBtnW = max(108f, (glyphLayout.width + if (lobbyState.spectatorMode) 30f else 22f).roundToInt().toFloat())
        val specBtnH = 27f
        val specBtnX = (leftPad + slotTableView.ffaButton.x - 8f - specBtnW).coerceAtLeast(leftPad + 92f)
        val specBtnY = tableBottomPad + slotTableView.height - specBtnH
        spectatorToggleButton.setBounds(specBtnX, specBtnY, specBtnW, specBtnH)

        // Right wide column: header + large tactical map preview + `选择地图` + `开始对局 / 开始观战`
        // (Custom external `.tmx` path input is now tucked inside `MapPickerScreen` per ENG-P024-009)
        val rPad = 22f
        rightPadX = leftColW + rPad
        rightInnerW = max(220f, shellW - leftColW - rPad * 2f)
        rightHeaderBaselineY = shellH - 18f

        val startBtnH = 42f
        val startBtnY = 18f
        startMatchButton.setBounds(rightPadX, startBtnY, rightInnerW, startBtnH)

        val selectMapBtnH = 34f
        val selectMapBtnY = startBtnY + startBtnH + 10f
        selectMapButton.setBounds(rightPadX, selectMapBtnY, rightInnerW, selectMapBtnH)

        warningBadge.isVisible = lobbyState.selectedMap.hazards.isNotEmpty()
        warningBadge.setBounds(rightPadX, shellH - 70f, rightInnerW, 28f)
        val plan = lobbyState.selectedMap.mapDefinition.lobby
        briefing.isVisible = plan.teams.isNotEmpty() || plan.briefing.isNotBlank()
        val bannerTop = shellH - if (warningBadge.isVisible) 76f else 42f
        briefing.setBounds(rightPadX, bannerTop - 60f, rightInnerW, 60f)
        val previewTopY = bannerTop - if (briefing.isVisible) 66f else 0f
        val previewBottomY = selectMapBtnY + selectMapBtnH + 12f
        previewActor.setBounds(rightPadX, previewBottomY, rightInnerW, max(120f, previewTopY - previewBottomY))
    }

    internal fun drawnActions(): List<DrawnAction> {
        if (!isVisible) return emptyList()
        if (moreSettingsModal.isVisible) {
            return moreSettingsModal.drawnActions()
        }
        val out = ArrayList<DrawnAction>(48)
        out += topBar.drawnBackAction()
        if (encyclopedia.isVisible) out += DrawnAction("lobby-encyclopedia", encyclopedia, book("title"), enabled = true)
        out += DrawnAction("lobby-replays", replaysButton, UiStrings.get("replay.lobby"), enabled = true)
        out += DrawnAction("lobby-load", loadMatchButton, UiStrings.get("save.lobby"), enabled = true)
        out += DrawnAction("lobby-win-mode", winModeSegmented, lobbyState.winMode.localizedLabel(), enabled = winModeSegmented.enabled)
        out += DrawnAction("match-vision-mode", fogModeSegmented, lobbyState.fogMode.localizedLabel(), enabled = fogModeSegmented.enabled)
        out += DrawnAction("lobby-starting-credits", startingCreditsDropdown, lobbyState.startingCredits.localizedLabel(), enabled = startingCreditsDropdown.enabled)
        out += DrawnAction("lobby-more-settings", moreSettingsButton, UiStrings.get("lobby.moreSettings"), enabled = moreSettingsButton.enabled)
        out += DrawnAction("lobby-spectator-toggle", spectatorToggleButton, UiStrings.get("lobby.spectatorToggle"), enabled = spectatorToggleButton.enabled)
        out += slotTableView.drawnActions("lobby")
        out += DrawnAction("skirmish-maps", selectMapButton, UiStrings.get("lobby.selectMap"), enabled = selectMapButton.enabled)
        out += DrawnAction("start-match", startMatchButton, startMatchButton.labelProvider(), enabled = startMatchButton.enabled)
        return out
    }

    override fun close() {
        UnifiedDropdown.closeAllOpenDropdowns(stage)
        previewActor.close()
    }
}
