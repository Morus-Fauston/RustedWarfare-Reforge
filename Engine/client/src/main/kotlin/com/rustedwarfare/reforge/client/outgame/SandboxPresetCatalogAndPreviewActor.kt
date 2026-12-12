package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.core.content.MapDefinition
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.input.*

internal enum class TestSandboxMode(val labelKey: String) {
    FREE_SANDBOX("sandbox.mode.free"),
    TEST_SCENES("sandbox.mode.scenes"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)
}

internal enum class SandboxCameraMode(val labelKey: String) {
    SCRIPTED("sandbox.camera.scripted"),
    FREE("sandbox.camera.free"),
    ;

    fun localizedLabel(language: UiLanguage = UiStrings.currentLanguage): String =
        UiStrings.get(labelKey, language)
}

internal data class PresetSceneSpec(
    val actionId: String,
    val codeProvider: () -> String,
    val titleProvider: () -> String,
    val enabledProvider: () -> Boolean,
    val isActiveProvider: () -> Boolean,
    val onTrigger: () -> Unit,
)

/**
 * Preview actor for locked SHA-256 test scenario seeds (`TEST_SCENES` mode, UI Supplement §5.2).
 * Renders the selected scenario's locked [MapDefinition] and starting unit formation pips colored by owner.
 */
internal class LockedScenePreviewActor(
    private val skin: Skin,
    private val themeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val choiceProvider: () -> TestScenarioChoice?,
    private val errorProvider: () -> String?,
    private val fallbackMapProvider: () -> MapDefinition,
) : Actor(), AutoCloseable {

    private data class SceneTexKey(
        val id: String,
        val widthTiles: Int,
        val heightTiles: Int,
        val themeId: String,
        val wellBits: Int,
        val boneHiBits: Int,
        val allyBits: Int,
    )

    private val glyphLayout = GlyphLayout()
    private var cachedKey: SceneTexKey? = null
    private var cachedTexture: Texture? = null

    init {
        touchable = Touchable.disabled
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        if (width <= 0f || height <= 0f) return
        val saved = batch.packedColor
        val theme = themeProvider.currentTheme()
        val white = skin.getRegion("white")
        val choice = choiceProvider()
        val err = errorProvider()

        OutGameDraw.fillRect(batch, white, x, y, width, height, theme.colors.well, parentAlpha)

        val mapDef = choice?.scenario?.map ?: fallbackMapProvider()
        val mapId = choice?.id ?: "fallback-preview"
        val tex = ensureTexture(mapId, mapDef, theme)
        if (tex != null) {
            val mapAlpha = if (choice != null) parentAlpha else parentAlpha * 0.36f
            batch.setColor(1f, 1f, 1f, mapAlpha)
            batch.draw(tex, x, y, width, height)
        }

        if (choice != null) {
            val worldW = (mapDef.widthTiles * mapDef.tileWidth).toDouble().coerceAtLeast(1.0)
            val worldH = (mapDef.heightTiles * mapDef.tileHeight).toDouble().coerceAtLeast(1.0)
            val playerIndexById = choice.scenario.players.mapIndexed { idx, p -> p.playerId to idx }.toMap()
            val pipSize = if (min(width, height) >= 320f) 10f else 8f
            val frameCol = if (theme.colors.well.r < theme.colors.boneHi.r) theme.colors.well else theme.colors.boneHi

            for (unit in choice.scenario.units) {
                val nx = (unit.position.x / worldW).toFloat().coerceIn(0.02f, 0.98f)
                val ny = (unit.position.y / worldH).toFloat().coerceIn(0.02f, 0.98f)
                val px = (x + nx * width - pipSize * 0.5f).roundToInt().toFloat()
                // Core world Y increases downward in TMX space
                val py = (y + (1f - ny) * height - pipSize * 0.5f).roundToInt().toFloat()
                val pIdx = playerIndexById[unit.ownerPlayerId] ?: 0
                val pCol = theme.palettes.playerColor(pIdx)
                OutGameDraw.fillRect(batch, white, px - 1f, py - 1f, pipSize + 2f, pipSize + 2f, frameCol, parentAlpha)
                OutGameDraw.fillRect(batch, white, px, py, pipSize, pipSize, pCol, parentAlpha)
            }
        } else {
            val msg = err?.takeIf { it.isNotBlank() } ?: UiStrings.get("sandbox.scene.pickPrompt")
            val font = fontsProvider()?.body ?: fallbackFontProvider()
            glyphLayout.setText(font, msg, if (err != null) theme.colors.foe else theme.colors.dim, width - 36f, com.badlogic.gdx.utils.Align.center, true)
            val boxH = (glyphLayout.height + 24f).coerceAtLeast(44f)
            val boxY = y + (height - boxH) * 0.5f
            OutGameDraw.fillRect(batch, white, x + 14f, boxY, width - 28f, boxH, theme.outGame.railSolid, parentAlpha * 0.92f)
            OutGameDraw.strokeRect(batch, white, x + 14f, boxY, width - 28f, boxH, 1f, theme.colors.line, parentAlpha)
            font.draw(batch, glyphLayout, x + 18f, boxY + (boxH + glyphLayout.height) * 0.5f)
        }

        if (choice != null && !err.isNullOrBlank()) {
            val font = fontsProvider()?.small ?: fontsProvider()?.body ?: fallbackFontProvider()
            glyphLayout.setText(font, err)
            val prev = font.color.cpy()
            font.setColor(theme.colors.foe.r, theme.colors.foe.g, theme.colors.foe.b, theme.colors.foe.a * parentAlpha)
            font.draw(batch, err, x + 10f, y + 18f)
            font.color = prev
        }

        OutGameDraw.strokeRect(batch, white, x, y, width, height, 1f, theme.colors.line, parentAlpha)
        batch.packedColor = saved
    }

    private fun ensureTexture(mapId: String, map: MapDefinition, theme: UiTheme): Texture? {
        if (Gdx.gl == null) return null
        val key = SceneTexKey(
            id = mapId,
            widthTiles = map.widthTiles,
            heightTiles = map.heightTiles,
            themeId = theme.id,
            wellBits = Color.rgba8888(theme.colors.well),
            boneHiBits = Color.rgba8888(theme.colors.boneHi),
            allyBits = Color.rgba8888(theme.outGame.ally),
        )
        if (cachedKey == key && cachedTexture != null) return cachedTexture
        cachedTexture?.let { runCatching { it.dispose() } }
        val pm = OutGameMapPreviewRenderer.renderTacticalPixmap(map, 512, 384, theme)
        val tex = try {
            Texture(pm).also { it.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest) }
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

/** Interactive row item for a preset locked test scenario in [TestAndSandboxScreen]. */
internal class PresetSceneRowActor(
    private val ordinal: Int,
    val spec: PresetSceneSpec,
    private val skin: Skin,
    private val themeProvider: UiThemeProvider,
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val glyphLayout: GlyphLayout,
    private val soundSink: UiSoundSink,
) : Actor() {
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
                if (!spec.enabledProvider()) {
                    soundSink.play(ClientUiSoundCue.UI_ERROR)
                    return false
                }
                pressed = true
                return true
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (pointer != 0) return
                val wasPressed = pressed
                pressed = false
                if (wasPressed && spec.enabledProvider() && x in 0f..width && y in 0f..height) {
                    soundSink.play(ClientUiSoundCue.UI_CLICK)
                    spec.onTrigger()
                }
            }
        })
    }

    override fun draw(batch: Batch, parentAlpha: Float) {
        val saved = batch.packedColor
        val theme = themeProvider.currentTheme()
        val white = skin.getRegion("white")
        val isEnabled = spec.enabledProvider()
        val isActive = spec.isActiveProvider()
        val isHover = isEnabled && (hovered || pressed)

        val bg = when {
            isActive -> theme.colors.cellHover
            isHover -> theme.colors.cell
            else -> theme.colors.well
        }
        val border = when {
            isActive -> theme.colors.rust
            isHover -> theme.colors.value
            else -> theme.colors.hair
        }

        OutGameDraw.fillRect(batch, white, x, y, width, height, bg, parentAlpha)
        OutGameDraw.strokeRect(batch, white, x, y, width, height, 1f, border, parentAlpha)
        if (isActive) {
            OutGameDraw.fillRect(batch, white, x, y, 3f, height, theme.colors.rust, parentAlpha)
        }

        val rnText = String.format(Locale.ROOT, "%02d", ordinal)
        val monoFont = fontsProvider()?.countMono ?: fontsProvider()?.smallMono ?: fallbackFontProvider()
        glyphLayout.setText(monoFont, rnText)
        val prevM = monoFont.color.cpy()
        val rnCol = if (isActive) theme.colors.rust else theme.colors.dim
        monoFont.setColor(rnCol.r, rnCol.g, rnCol.b, rnCol.a * parentAlpha)
        monoFont.draw(batch, rnText, x + 12f, y + (height + glyphLayout.height) * 0.5f)

        val codeText = spec.codeProvider()
        glyphLayout.setText(monoFont, codeText)
        val codeCol = if (!isEnabled) theme.colors.dim else theme.colors.value
        monoFont.setColor(codeCol.r, codeCol.g, codeCol.b, codeCol.a * parentAlpha)
        val codeX = x + 42f
        monoFont.draw(batch, codeText, codeX, y + (height + glyphLayout.height) * 0.5f)
        val codeEndX = codeX + glyphLayout.width + 14f
        monoFont.color = prevM

        val titleFont = fontsProvider()?.body ?: fallbackFontProvider()
        val titleText = spec.titleProvider()
        glyphLayout.setText(titleFont, titleText)
        val prevT = titleFont.color.cpy()
        val titleCol = when {
            !isEnabled -> theme.colors.dim
            isActive -> theme.colors.boneHi
            else -> theme.colors.text
        }
        titleFont.setColor(titleCol.r, titleCol.g, titleCol.b, titleCol.a * parentAlpha)
        titleFont.draw(batch, titleText, codeEndX.coerceAtLeast(x + 178f), y + (height + glyphLayout.height) * 0.5f)
        titleFont.color = prevT

        batch.packedColor = saved
    }
}
