package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.WidgetGroup
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.badlogic.gdx.utils.Align
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*

/**
 * Shared fullscreen map selector page (`MapPicker.open(currentMapId, filter, onMapSelected)`, UI Supplement §4.3).
 *
 * Structure:
 * - Symmetric wide sub-page layout ([SubPageTopBar] + [OutGamePanelShell]);
 * - Scrollable multi-column grid of **`1:1` square map cards** showing terrain, ore pools, and colored spawn markers;
 * - Bottom-right localized map title (`dark` theme bottom gradient shadow vs `white`/`bone` crisp label pill);
 * - `2px` `theme.colors.rust` selected highlight; cancelling via `← 返回` or `Esc`/`BACK` preserves previous selection.
 */
internal class MapPickerScreen(
    private val skin: Skin,
    private val themeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val onNavigateOpen: () -> Unit,
    private val onNavigateClose: () -> Unit,
    private val onImportFile: () -> Unit = {},
    private val onLoadCustomTmxPath: ((String) -> MapPickerEntry?)? = null,
    private val customTmxErrorProvider: () -> String? = { null },
    private val visualsProvider: () -> PreparedVisualAssets? = { null },
    private val originalDirectoryProvider: () -> java.nio.file.Path? = { OutGameMapCatalog.defaultOriginalDirectory },
    private val warning: MapHazardConfirmModal? = null,
    private val soundSink: UiSoundSink = UiSoundSink.NONE,
) : Group(), AutoCloseable {

    var selectedMapId: String = ""
        private set

    var activeFilter: MapPickerFilter = MapPickerFilter.SKIRMISH
        private set

    private var selectionCallback: ((MapPickerEntry) -> Unit)? = null
    private var entries: List<MapPickerEntry> = emptyList()
    private var directoryEntries: List<MapPickerEntry> = emptyList()
    val categories = SegmentedControl(
        skin = skin, themeProvider = themeProvider, fontsProvider = fontsProvider, fallbackFontProvider = fallbackFontProvider,
        options = MapCategory.entries, initialSelected = MapCategory.ALL, labelOf = { UiStrings.get(it.labelKey) },
        soundSink = soundSink, onSelected = { category ->
            activeCategory = category
            if (scan == null) {
                close()
                entries = directoryEntries.filter(category::accepts)
                scrollPane?.scrollY = 0f
                if (lastLayoutWidth > 0f) updateLayout(lastLayoutWidth, lastLayoutHeight)
            }
        },
    )
    private var activeCategory = MapCategory.ALL
    private val cardActors = mutableListOf<MapCardActor>()
    private var lastGridCols = -1
    private var lastGridCardSize = -1f
    private var rebuild = true
    private var lastAppliedScrollTheme: UiTheme? = null
    private var lastViewportHeight = 0f
    private var lastLayoutWidth = 0f
    private var lastLayoutHeight = 0f
    private var customTmxExpanded: Boolean = false
    private var customTmxError: String? = null
    private val footerMeasureGlyph = GlyphLayout()

    val topBar = SubPageTopBar(
        skin = skin,
        titleKey = "mapPicker.title",
        widthMode = OutGameWidthMode.SYMMETRIC_WIDE,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        soundSink = soundSink,
        onBack = { cancel() },
    )

    private val panelShell = OutGamePanelShell(
        skin = skin,
        widthMode = OutGameWidthMode.SYMMETRIC_WIDE,
        themeProvider = themeProvider,
    )

    private val importFileButton = OutGameButton(
        skin, themeProvider, fontsProvider, fallbackFontProvider, { UiStrings.get("import.button") },
        soundSink = soundSink, onClick = onImportFile,
    )
    val customTmxToggleButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = {
            val base = UiStrings.get("mapPicker.customTmxToggle")
            if (customTmxExpanded) "$base ▲" else "$base ▼"
        },
        variant = OutGameButton.Variant.SECONDARY,
        soundSink = soundSink,
        onClick = {
            customTmxExpanded = !customTmxExpanded
            if (!customTmxExpanded) customTmxError = null
            if (lastLayoutWidth > 0f && lastLayoutHeight > 0f) {
                updateLayout(lastLayoutWidth, lastLayoutHeight)
            }
        },
    )

    val customTmxPathInput = OutGameTextInput(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        placeholderKey = "lobby.tmxPathPlaceholder",
        onEnterPressed = { loadCustomTmxFromInput() },
    )

    val customTmxLoadButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = { UiStrings.get("common.load") },
        variant = OutGameButton.Variant.PRIMARY,
        soundSink = soundSink,
        clickSound = null,
        onClick = { loadCustomTmxFromInput() },
    )

    private val customTmxFooterActor = object : Actor() {
        private val footerGlyph = GlyphLayout()
        init {
            touchable = Touchable.disabled
        }
        override fun draw(batch: Batch, parentAlpha: Float) {
            if (onLoadCustomTmxPath == null) return
            val saved = batch.packedColor
            val theme = themeProvider.currentTheme()
            val white = skin.getRegion("white")
            OutGameDraw.fillRect(batch, white, x, y + height - 1f, width, 1f, theme.colors.line, parentAlpha)
            val err = customTmxError ?: MissionMapNotice.current()
            if (!err.isNullOrBlank()) {
                val font = fontsProvider()?.small ?: fallbackFontProvider()
                footerGlyph.setText(font, err)
                val prev = tint.set(font.color)
                val col = theme.colors.foe
                font.setColor(col.r, col.g, col.b, col.a * parentAlpha)
                val start = customTmxToggleButton.x + customTmxToggleButton.width + 12f
                font.draw(batch, err, x + start, y + height - 12f, 0, err.length, max(1f, importFileButton.x - start - 10f), Align.left, false, "…")
                font.color = prev
            }
            batch.packedColor = saved
        }
    }

    fun loadCustomTmxFromInput(): Boolean {
        val loader = onLoadCustomTmxPath ?: return false
        val raw = customTmxPathInput.text.trim()
        if (raw.isEmpty()) {
            soundSink.play(ClientUiSoundCue.UI_ERROR)
            return false
        }
        val loaded = loader.invoke(raw)
        return if (loaded != null) {
            soundSink.play(ClientUiSoundCue.UI_CLICK)
            customTmxError = null
            fun applyChoice() {
                selectedMapId = loaded.id
                val cb = selectionCallback
                clearPendingSelectionCallback()
                cb?.invoke(loaded)
                onNavigateClose()
            }
            warning?.select(loaded, ::applyChoice) ?: applyChoice()
            true
        } else {
            soundSink.play(ClientUiSoundCue.UI_ERROR)
            customTmxError = customTmxErrorProvider() ?: UiStrings.get("fallback.unknownReason")
            false
        }
    }

    fun setCustomTmxExpanded(expanded: Boolean) {
        if (onLoadCustomTmxPath == null) return
        customTmxExpanded = expanded
        if (lastLayoutWidth > 0f && lastLayoutHeight > 0f) {
            updateLayout(lastLayoutWidth, lastLayoutHeight)
        }
    }

    private var gridPrefWidth: Float = 400f
    private var gridPrefHeight: Float = 400f

    private val gridContainer = object : WidgetGroup() {
        override fun getPrefWidth(): Float = gridPrefWidth
        override fun getPrefHeight(): Float = gridPrefHeight

        override fun draw(batch: Batch, parentAlpha: Float) {
            validate()
            paintGrid(batch, parentAlpha * color.a)
        }
    }.apply {
        setTransform(false)
    }

    private val scrollPane: ScrollPane?

    private fun safeWhiteDrawable(color: Color, minW: Float = 0f, minH: Float = 0f): Drawable {
        val base = runCatching { skin.newDrawable("white", color) }.getOrElse { BaseDrawable() }
        if (minW > 0f) base.minWidth = minW
        if (minH > 0f) base.minHeight = minH
        return base
    }

    init {
        setTransform(false)
        val initTheme = themeProvider.currentTheme()
        scrollPane = if (Gdx.app != null) {
            ScrollPane(
                gridContainer,
                ScrollPane.ScrollPaneStyle().apply {
                    vScroll = safeWhiteDrawable(initTheme.colors.scrollTrack, minW = 6f)
                    vScrollKnob = safeWhiteDrawable(initTheme.colors.dim, minW = 6f, minH = 28f)
                },
            ).apply {
                setScrollingDisabled(true, false)
                setFadeScrollBars(false)
                setSmoothScrolling(true)
                setCancelTouchFocus(true)
                setOverscroll(false, false)
                addListener(object : InputListener() {
                    override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                        if (pointer == -1) stage?.scrollFocus = this@apply
                    }
                })
            }.also { panelShell.addActor(it) }
        } else {
            panelShell.addActor(gridContainer)
            null
        }
        if (onLoadCustomTmxPath != null) {
            panelShell.addActor(customTmxFooterActor)
            panelShell.addActor(importFileButton)
            panelShell.addActor(customTmxToggleButton)
            panelShell.addActor(customTmxPathInput)
            panelShell.addActor(customTmxLoadButton)
        }
        customTmxPathInput.isVisible = false
        customTmxLoadButton.isVisible = false
        panelShell.addActor(categories)
        addActor(panelShell)
        addActor(topBar)
    }

    /**
     * Public reusable `MapPicker.open(currentMapId, filter, onMapSelected)` contract (UI Supplement §4.3).
     */
    fun open(
        currentMapId: String?,
        filter: MapPickerFilter = MapPickerFilter.SKIRMISH,
        extraEntries: List<MapPickerEntry> = emptyList(),
        onMapSelected: (MapPickerEntry) -> Unit,
    ) {
        restore(PendingSelection(currentMapId.orEmpty(), filter, extraEntries, onMapSelected))
        onNavigateOpen()
    }

    internal class PendingSelection(
        val selectedId: String,
        val filter: MapPickerFilter,
        val extras: List<MapPickerEntry>,
        val select: (MapPickerEntry) -> Unit,
        val category: MapCategory = MapCategory.ALL,
    )

    internal fun pendingSelection() = selectionCallback?.let {
        PendingSelection(selectedMapId, activeFilter, extraMaps, it, activeCategory)
    }

    internal fun restore(selection: PendingSelection) {
        activeFilter = selection.filter
        activeCategory = selection.category
        categories.setSelectedSilently(activeCategory)
        extraMaps = selection.extras
        selectedMapId = selection.selectedId
        selectionCallback = selection.select
        refreshDirectory()
    }

    /** Selects [mapId] programmatically or via card click, invoking the registered callback and returning to caller. */
    fun selectMap(mapId: String): Boolean {
        val chosen = entries.firstOrNull { it.id == mapId || it.slug == mapId } ?: return false
        if (catalogRevision != OutGameMapCatalog.revision || scan != null) return false
        if (!chosen.selectable) {
            stream?.request(chosen.id, visible = true)
            return false
        }
        selectedMapId = chosen.id
        val cb = selectionCallback
        clearPendingSelectionCallback()
        cb?.invoke(chosen)
        onNavigateClose()
        return true
    }

    /** Cancels map selection without mutating the caller's previously selected map. */
    fun cancel() {
        clearPendingSelectionCallback()
        onNavigateClose()
    }

    /** Clears any pending selection callback when leaving `MAP_PICKER` via Esc / system Back without re-popping route. */
    fun clearPendingSelectionCallback() {
        selectionCallback = null
        close()
    }

    val hasPendingSelectionCallback: Boolean
        get() = selectionCallback != null

    fun visibleEntries(): List<MapPickerEntry> = entries

    fun updateLayout(stageWidth: Float, stageHeight: Float) {
        lastLayoutWidth = stageWidth
        lastLayoutHeight = stageHeight
        setBounds(0f, 0f, stageWidth, stageHeight)
        topBar.updateBounds(stageWidth, stageHeight)
        panelShell.updateShellBounds(stageWidth, stageHeight)

        val theme = themeProvider.currentTheme()
        if (lastAppliedScrollTheme !== theme && scrollPane != null) {
            lastAppliedScrollTheme = theme
            scrollPane.style = ScrollPane.ScrollPaneStyle(scrollPane.style).apply {
                vScroll = safeWhiteDrawable(theme.colors.scrollTrack, minW = 6f)
                vScrollKnob = safeWhiteDrawable(theme.colors.dim, minW = 6f, minH = 28f)
            }
        }

        val padX = if (panelShell.width >= 860f) 28f else 18f
        val padY = if (panelShell.height >= 540f) 24f else 16f
        val footerH = when {
            onLoadCustomTmxPath == null -> 0f
            customTmxExpanded -> 80f
            else -> 42f
        }
        if (onLoadCustomTmxPath != null) {
            customTmxFooterActor.isVisible = true
            customTmxFooterActor.setBounds(2f, 2f, max(120f, panelShell.width - 4f), footerH)
            customTmxToggleButton.isVisible = true
            val toggleFont = fontsProvider()?.command ?: fallbackFontProvider()
            footerMeasureGlyph.setText(toggleFont, customTmxToggleButton.labelProvider())
            val importW = 144f
            val maxToggleW = max(148f, panelShell.width - padX * 2f - importW - 10f)
            val toggleW = max(148f, (footerMeasureGlyph.width + 26f).roundToInt().toFloat()).coerceAtMost(maxToggleW)
            val toggleH = 28f
            val toggleY = if (customTmxExpanded) 46f else 8f
            importFileButton.setBounds(panelShell.width - padX - importW, toggleY, importW, toggleH)
            customTmxToggleButton.setBounds(padX, toggleY, toggleW, toggleH)
            customTmxPathInput.isVisible = customTmxExpanded
            customTmxLoadButton.isVisible = customTmxExpanded
            if (customTmxExpanded) {
                val loadW = 72f
                val innerW = max(160f, panelShell.width - padX * 2f)
                customTmxPathInput.setBounds(padX, 8f, max(96f, innerW - loadW - 8f), 30f)
                customTmxLoadButton.setBounds(padX + innerW - loadW, 8f, loadW, 30f)
            }
        } else {
            customTmxFooterActor.isVisible = false
            customTmxToggleButton.isVisible = false
            customTmxPathInput.isVisible = false
            customTmxLoadButton.isVisible = false
        }

        val viewportW = max(120f, panelShell.width - 4f)
        val tabWidth = minOf(550f, viewportW - padX * 2f)
        categories.setBounds((panelShell.width - tabWidth) * .5f, panelShell.height - 45f, tabWidth, 34f)
        val viewportH = max(120f, panelShell.height - 4f - footerH - 48f)
        val viewportY = 2f + footerH
        if (scrollPane != null) {
            scrollPane.setBounds(2f, viewportY, viewportW, viewportH)
        } else {
            gridContainer.setBounds(2f, viewportY, viewportW, viewportH)
        }

        val cols = if (activeCategory != MapCategory.CAMPAIGN && panelShell.width >= 800f) 4 else 3
        val gap = if (cols == 4) 20f else 14f
        val innerAvailW = max(180f, viewportW - padX * 2f - 10f)
        val across = floor((innerAvailW - gap * (cols - 1)) / cols.toFloat())
        val cardSize = (if (activeCategory == MapCategory.CAMPAIGN) minOf(across, floor((viewportH - 2 * padY - gap) / 2))
            else across).coerceAtLeast(110f)
        if (scan == null && entries.isNotEmpty() && stage != null && catalogRevision == OutGameMapCatalog.revision) {
            bindPage(theme)
        }
        val font = fontsProvider()?.tooltipTitle ?: fallbackFontProvider()

        if (cols != lastGridCols || cardSize != lastGridCardSize || rebuild || font !== boundFont || UiStrings.currentLanguage != boundLanguage ||
            viewportH != lastViewportHeight) {
            lastGridCols = cols
            lastGridCardSize = cardSize
            rebuild = false
            lastViewportHeight = viewportH
            if (entries.isNotEmpty()) bindFonts(theme)
            rebuildGrid(cols, cardSize, gap, padX, padY, viewportW, viewportH)
        }
    }

    private fun rebuildGrid(cols: Int, cardSize: Float, gap: Float, padX: Float, padY: Float, viewportW: Float, viewportH: Float) {
        gridContainer.clearChildren()
        cardActors.clear()

        if (entries.isEmpty()) {
            gridPrefWidth = viewportW
            gridPrefHeight = viewportH
            gridContainer.setSize(gridPrefWidth, gridPrefHeight)
            gridContainer.invalidateHierarchy()
            return
        }

        val rows = ceil(entries.size / cols.toDouble()).toInt().coerceAtLeast(1)
        val contentH = padY * 2f + rows * cardSize + (rows - 1) * gap
        gridPrefWidth = max(viewportW - 8f, padX * 2f + cols * cardSize + (cols - 1) * gap)
        gridPrefHeight = max(viewportH, contentH)
        gridContainer.setSize(gridPrefWidth, gridPrefHeight)

        entries.forEachIndexed { idx, entry ->
            val colIdx = idx % cols
            val rowIdx = idx / cols
            val card = MapCardActor(entry)
            val cx = (gridPrefWidth - cols * cardSize - (cols - 1) * gap) / 2f + colIdx * (cardSize + gap)
            val cy = gridPrefHeight - padY - cardSize - rowIdx * (cardSize + gap)
            card.setBounds(cx, cy, cardSize, cardSize)
            card.bind(themeProvider.currentTheme())
            cardActors += card
            gridContainer.addActor(card)
        }
        gridContainer.invalidateHierarchy()
        scrollPane?.layout()
    }

    private var source: PickerSource? = null
    private var stream: PickerStream<String, PickerImage, PickerTile>? = null
    private var boundFont: BitmapFont? = null
    private var boundLanguage: UiLanguage? = null
    private var catalogRevision = -1L
    private var extraMaps = emptyList<MapPickerEntry>()
    private var badgeColors = emptyList<Color>()
    private var badgeLabels = emptyList<GlyphLayout>()
    private lateinit var badgeFont: BitmapFont
    private lateinit var titleFont: BitmapFont
    private val tint = Color()
    internal var titleLayouts = 0
        private set
    internal val uploads get() = stream?.uploads ?: 0
    internal var synchronousLoads = 0
        private set

    override fun draw(batch: Batch, parentAlpha: Float) {
        val io = PickerIo.current
        val before = io.lookups + io.parses
        super.draw(batch, parentAlpha)
        synchronousLoads += io.lookups + io.parses - before
    }

    internal fun uploadedHandles(): List<Int> = cardActors.mapNotNull { stream?.get(it.entry.id)?.texture?.textureObjectHandle }
    internal val companionCount get() = cardActors.count { stream?.get(it.entry.id)?.companion == true }

    private var scan: java.util.concurrent.FutureTask<List<MapPickerEntry>>? = null

    fun noticeY(width: Float): Float? {
        if (customTmxExpanded || !customTmxToggleButton.isVisible) return null
        val center = (stage?.width ?: return null) * .5f
        val start = customTmxToggleButton.run {
            localToStageCoordinates(com.badlogic.gdx.math.Vector2(this.width, height * .5f))
        }
        val end = importFileButton.localToStageCoordinates(com.badlogic.gdx.math.Vector2())
        // The notice renderer uses stage coordinates, even inside a scaled, asymmetric page.
        if (center - width * .5f < start.x + 12f || center + width * .5f > end.x - 12f) return null
        return start.y
    }

    internal fun knownManagedMapPackageIds(): Set<String> =
        directoryEntries.mapNotNullTo(LinkedHashSet()) { it.packageId }

    fun refreshManaged() {
        if (isVisible && stage != null) refreshDirectory()
    }

    private fun refreshDirectory() {
        close()
        catalogRevision = OutGameMapCatalog.revision
        entries = emptyList()
        val filter = activeFilter
        // A controller without a stage has no render loop to deliver completion.
        if (stage == null) {
            acceptDirectory(OutGameMapCatalog.entries(filter))
            return
        }
        lateinit var job: java.util.concurrent.FutureTask<List<MapPickerEntry>>
        val directory = OutGameMapCatalog.defaultUserMapsDirectory
        val original = originalDirectoryProvider()
        job = java.util.concurrent.FutureTask {
            val base = OutGameMapCatalog.entries(filter, cancelled = { job.isCancelled })
            val additions = directory?.let { managedFiles(it, ".tmx", ".map") }.orEmpty().mapNotNull { file ->
                if (job.isCancelled) return@mapNotNull null
                val name = file.fileName.toString()
                if (name.endsWith(".map", ignoreCase = true)) {
                    when (val loaded = PickerIo.loadMapPackage(file)) {
                        is com.rustedwarfare.reforge.core.content.ContentResult.Success ->
                            OutGameMapCatalog.entryFromMapPackage(file, loaded.value)
                        is com.rustedwarfare.reforge.core.content.ContentResult.Failure -> null
                    }
                } else {
                    val stem = name.removeSuffix(".tmx")
                    when (val loaded = PickerIo.load(file, TmxSkirmishScenarioBuilder.tilesetFallbackRoots(original))) {
                        is com.rustedwarfare.reforge.core.content.ContentResult.Success ->
                            OutGameMapCatalog.entryFromCustomTmx(file, stem, loaded.value)
                        is com.rustedwarfare.reforge.core.content.ContentResult.Failure -> {
                            if (MissionMapNotice.waveError(loaded.error)) MissionMapNotice.rejectedEntry = name
                            null
                        }
                    }
                }
            }
            if (additions.isEmpty()) base else OutGameMapCatalog.ordered(additions + base)
        }
        scan = job
        Thread(job, "map-directory").apply {
            isDaemon = true
            start()
        }
    }

    private fun acceptDirectory(base: List<MapPickerEntry>) {
        val extras = extraMaps.filter { extra ->
            base.none { it.id == extra.id || (it.tmxPath != null && it.tmxPath == extra.tmxPath) }
        }
        directoryEntries = if (extras.isEmpty()) base else OutGameMapCatalog.ordered(extras + base)
        entries = directoryEntries.filter(activeCategory::accepts)
        selectedMapId = entries.firstOrNull { it.id == selectedMapId || it.slug == selectedMapId }?.id
            ?: selectedMapId.ifEmpty { entries.firstOrNull()?.id.orEmpty() }
        rebuild = true
    }

    private fun bindPage(theme: UiTheme) {
        val visuals = visualsProvider()
        if (source?.theme === theme && source?.visuals === visuals) return
        close()
        PickerIo.current.lookups++
        val context = PickerSource(theme, visuals, originalDirectoryProvider())
        val index = entries.associateBy { it.id }
        source = context
        stream = PickerStream<String, PickerImage, PickerTile>(
            capacity = 128,
            load = { context.load(index.getValue(it)) },
            discard = { it.pixels.dispose() },
            upload = { it.upload() },
            release = { it.texture.dispose() },
        ).also { loader -> entries.take(128).forEach { loader.request(it.id) } }
    }

    private fun bindFonts(theme: UiTheme) {
        titleFont = fontsProvider()?.tooltipTitle ?: fallbackFontProvider()
        badgeFont = fontsProvider()?.smallMono ?: fallbackFontProvider()
        boundFont = titleFont
        boundLanguage = UiStrings.currentLanguage
        // Preparing the whole character run warms the incremental atlas before any scrolling.
        GlyphLayout(titleFont, entries.joinToString(" ") { it.localizedTitle() })
        badgeColors = List(10) { theme.palettes.playerColor(it) }
        badgeLabels = List(10) { GlyphLayout(badgeFont, (it + 1).toString()) }
    }

    internal fun prepareFrame() {
        if (lastLayoutWidth <= 0f) return
        if (catalogRevision != OutGameMapCatalog.revision) {
            refreshDirectory()
            updateLayout(lastLayoutWidth, lastLayoutHeight)
            return
        }
        scan?.let { job ->
            if (!job.isDone) return
            scan = null
            val found = try {
                job.get()
            } catch (failure: java.util.concurrent.ExecutionException) {
                Gdx.app.error("maps", "Cannot scan map directory", failure.cause)
                emptyList()
            }
            if (catalogRevision != OutGameMapCatalog.revision) return
            acceptDirectory(found)
            updateLayout(lastLayoutWidth, lastLayoutHeight)
        }
        if (source?.visuals !== visualsProvider() && entries.isNotEmpty()) {
            updateLayout(lastLayoutWidth, lastLayoutHeight)
        }
        val loader = stream ?: return
        loader.pump()
        val clip = gridContainer.cullingArea
        for (card in cardActors) {
            if (clip != null && (card.y + card.height < clip.y || card.y > clip.y + clip.height)) continue
            val key = card.entry.id
            if (loader[key] == null) loader.request(key, visible = true)
        }
    }

    // The grid is untransformed. Preserve Scene2D hit targets and the ScrollPane scissor,
    // but submit all visible cards in material order instead of recursing per child.
    private val visibleCards = ArrayList<MapCardActor>(20)

    private fun paintGrid(batch: Batch, alpha: Float) {
        val loader = stream ?: return
        val theme = source?.theme ?: return
        val clip = gridContainer.cullingArea
        val saved = batch.packedColor
        val white = skin.getRegion("white")
        visibleCards.clear()
        for (card in cardActors) {
            if (clip != null && (card.y + card.height <= clip.y || card.y >= clip.y + clip.height)) continue
            card.tile = loader[card.entry.id]
            visibleCards.add(card)
            card.plate(batch, white, theme, alpha)
        }
        batch.setColor(1f, 1f, 1f, alpha)
        for (card in visibleCards) card.image(batch)
        // Pins must cover generated previews. They share a single white pass across the grid.
        for (card in visibleCards) card.pins(batch, white, theme, alpha)
        for (card in visibleCards) card.numbers(batch, alpha)
        for (card in visibleCards) card.label(batch, theme, alpha)
        batch.packedColor = saved
    }

    internal fun drawnActions(): List<DrawnAction> {
        if (!isVisible) return emptyList()
        val out = ArrayList<DrawnAction>(cardActors.size + 4)
        out += topBar.drawnBackAction()
        out += DrawnAction("map-categories", categories, UiStrings.get(activeCategory.labelKey), enabled = true)
        for (card in cardActors) {
            out += DrawnAction("map-picker-card:${card.entry.id}", card, card.entry.localizedTitle(), enabled = card.entry.selectable)
        }
        if (onLoadCustomTmxPath != null && customTmxToggleButton.isVisible) {
            out += DrawnAction("map-import-file", importFileButton, importFileButton.labelProvider(), enabled = true)
            out += DrawnAction("map-picker-tmx-toggle", customTmxToggleButton, customTmxToggleButton.labelProvider(), enabled = customTmxToggleButton.enabled)
            if (customTmxExpanded) {
                out += DrawnAction("map-picker-tmx-input", customTmxPathInput, customTmxPathInput.text, enabled = customTmxPathInput.enabled)
                out += DrawnAction("map-picker-tmx-load", customTmxLoadButton, UiStrings.get("common.load"), enabled = customTmxLoadButton.enabled)
            }
        }
        return out
    }

    override fun close() {
        // Cancel cooperatively between files: interrupting an NIO read can mimic a bad map.
        scan?.cancel(false)
        scan = null
        stream?.close()
        stream = null
        source = null
        visibleCards.clear()
        boundFont = null
        rebuild = true
    }

    private inner class MapCardActor(val entry: MapPickerEntry) : Actor() {
        private var downX = 0f
        private var downY = 0f
        private var hovered = false
        private var pressed = false

        init {
            touchable = Touchable.enabled
            addListener(object : InputListener() {
                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1) hovered = true
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) hovered = false
                }

                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (pointer != 0) return false
                    downX = event.stageX
                    downY = event.stageY
                    pressed = true
                    return true
                }

                override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                    if (pointer == 0 && moved(event)) pressed = false
                }

                private fun moved(event: InputEvent): Boolean {
                    val dx = event.stageX - downX
                    val dy = event.stageY - downY
                    return dx * dx + dy * dy > 12f * 12f
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != 0) return
                    val wasPressed = pressed
                    pressed = false
                    if (wasPressed && entry.selectable && !event.isTouchFocusCancel && !moved(event) && x in 0f..width && y in 0f..height) {
                        soundSink.play(ClientUiSoundCue.UI_CLICK)
                        if (entry.hazards.isNotEmpty() && y >= height - 38f) warning?.details(entry)
                        else selectMap(entry.id)
                    }
                }
            })
        }

        var tile: PickerTile? = null
        private val title = GlyphLayout()
        private val sample = GlyphLayout()
        private var pill = false
        private var inset = 0f
        private var band = 0f
        private var left = 0f
        private var bottom = 0f
        private var pinSize = 0f
        private val px = FloatArray(10)
        private val py = FloatArray(10)
        private var fit = MapPreviewFitRect(0f, 0f, 1f, 1f)

        fun bind(theme: UiTheme) {
            pill = isPillBadgeStyle(theme)
            inset = if (pill) 17f else 12f
            val available = (width - 2f * inset).coerceAtLeast(1f)
            val name = entry.localizedTitle()
            title.setText(titleFont, name, Color.WHITE, available, Align.right, true)
            if (title.height > height * 0.4f) {
                val short = OutGameDraw.ellipsizeMiddle(titleFont, name, available)
                title.setText(titleFont, short, Color.WHITE, available, Align.right, true)
            }
            entry.sampleBadge?.let { sample.setText(fontsProvider()?.small ?: titleFont, UiStrings.get(it)) }
            titleLayouts++
            band = title.height + if (pill) 26f else 20f
        }

        fun plate(batch: Batch, white: TextureRegion, theme: UiTheme, a: Float) {
            left = gridContainer.x + x
            bottom = gridContainer.y + y
            OutGameDraw.fillRect(batch, white, left, bottom, width, height, theme.colors.well, a)
            val bg = theme.outGame.mapCardLabelPillBg
            if (pill) {
                val w = title.width + 18f
                val h = title.height + 12f
                val x0 = left + width - w - 8f
                OutGameDraw.fillRect(batch, white, x0, bottom + 8f, w, h, bg, a)
                OutGameDraw.strokeRect(batch, white, x0, bottom + 8f, w, h, 1f, theme.outGame.mapCardLabelPillBorder, a)
            } else {
                val dy = band / 16f
                for (i in 0 until 16) {
                    val t = 1f - i / 16f
                    OutGameDraw.fillRect(batch, white, left, bottom + i * dy, width, dy + 0.5f, bg, t * t * a)
                }
            }
            val selected = selectedMapId == entry.id
            val line = when {
                selected -> theme.colors.rust
                hovered -> theme.colors.value
                else -> theme.colors.line
            }
            OutGameDraw.strokeRect(batch, white, left, bottom, width, height, if (selected) 2f else 1f, line, a)
        }

        fun image(batch: Batch) {
            val image = tile ?: return
            if (fitSource !== image) {
                fitSource = image
                fit = MapPreviewFitRect.compute(3f, band, width - 6f, height - band - 3f, image.worldWidth, image.worldHeight)
                pinSize = if (minOf(fit.width, fit.height) >= 160f) 16f else 14f
                image.spawns.forEachIndexed { i, (nx, ny) ->
                    px[i] = (fit.spawnCenterX(nx) - pinSize * 0.5f).roundToInt().toFloat().coerceIn(3f, width - pinSize - 3f)
                    py[i] = (fit.spawnCenterY(ny) - pinSize * 0.5f).roundToInt().toFloat().coerceIn(band, height - pinSize - 3f)
                }
            }
            batch.draw(image.texture, left + fit.x, bottom + fit.y, fit.width, fit.height)
        }

        private var fitSource: PickerTile? = null

        fun pins(batch: Batch, white: TextureRegion, theme: UiTheme, a: Float) {
            val image = tile ?: return
            for (i in image.spawns.indices) {
                val x0 = left + px[i]
                val y0 = bottom + py[i]
                OutGameDraw.fillRect(batch, white, x0 - 1f, y0 - 1f, pinSize + 2f, pinSize + 2f, theme.outGame.panelShadow, a)
                OutGameDraw.fillRect(batch, white, x0, y0, pinSize, pinSize, badgeColors[i], a)
                OutGameDraw.strokeRect(batch, white, x0, y0, pinSize, pinSize, 1f, theme.colors.ink, a)
            }
        }

        fun numbers(batch: Batch, a: Float) {
            val image = tile ?: return
            for (i in image.spawns.indices) {
                val c = badgeColors[i]
                val light = 0.2126f * c.r + 0.7152f * c.g + 0.0722f * c.b >= 0.44f
                val layout = badgeLabels[i]
                setInk(layout, if (light) Color.BLACK else Color.WHITE, a)
                badgeFont.draw(batch, layout, left + px[i] + (pinSize - layout.width) / 2f, bottom + py[i] + (pinSize + layout.height) / 2f)
            }
        }

        private fun setInk(layout: GlyphLayout, color: Color, alpha: Float) {
            tint.set(color)
            tint.a *= alpha
            if (layout.colors.size > 1) layout.colors.set(1, tint.toIntBits())
        }

        fun label(batch: Batch, theme: UiTheme, a: Float) {
            val tx = left + inset
            val ty = bottom + title.height + if (pill) 14f else 11f
            if (!pill) {
                setInk(title, theme.outGame.mapCardLabelPillBg, a)
                titleFont.draw(batch, title, tx + 1f, ty - 1f)
            }
            setInk(title, theme.outGame.mapCardLabelFg, a)
            titleFont.draw(batch, title, tx, ty)
            if (entry.sampleBadge != null) {
                val x = left + 6f
                val y = bottom + height - if (entry.hazards.isEmpty()) 30f else 62f
                val white = skin.getRegion("white")
                OutGameDraw.fillRect(batch, white, x, y, sample.width + 20f, 24f, theme.outGame.primaryBg, a)
                OutGameDraw.fillRect(batch, white, x, y, 3f, 24f, theme.colors.rust, a)
                setInk(sample, theme.outGame.primaryFg, a)
                (fontsProvider()?.small ?: titleFont).draw(batch, sample, x + 11f, y + 12f + sample.height * .5f)
            }
            if (entry.hazards.isNotEmpty()) {
                drawHazardBadge(batch, skin.getRegion("white"), fontsProvider()?.small ?: titleFont,
                    left + 6f, bottom + height - 34f, width - 12f, a)
            }
        }
    }

    companion object {
        /** True when [theme] styles map card labels as a bordered pill (`white`, `bone`), false for bottom gradient (`dark`). */
        fun isPillBadgeStyle(theme: UiTheme): Boolean = theme.outGame.mapCardLabelPillBorder.a >= 0.05f
    }
}
