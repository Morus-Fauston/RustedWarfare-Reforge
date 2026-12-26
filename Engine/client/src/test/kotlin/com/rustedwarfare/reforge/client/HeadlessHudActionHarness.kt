package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Application
import com.badlogic.gdx.ApplicationListener
import com.badlogic.gdx.ApplicationLogger
import com.badlogic.gdx.Audio
import com.badlogic.gdx.Files
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Graphics
import com.badlogic.gdx.Input
import com.badlogic.gdx.LifecycleListener
import com.badlogic.gdx.Net
import com.badlogic.gdx.Preferences
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Cursor
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.GL30
import com.badlogic.gdx.graphics.GL31
import com.badlogic.gdx.graphics.GL32
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.GLVersion
import com.badlogic.gdx.math.Affine2
import com.badlogic.gdx.math.Matrix4
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.badlogic.gdx.graphics.glutils.ShaderProgram
import com.badlogic.gdx.utils.Clipboard
import com.badlogic.gdx.utils.viewport.Viewport
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Zero-GL headless harness driving the real [HudActionPanel] + [HudActionProjection] +
 * [InGameMatchScreen] dispatchers for unit tests after legacy `nativePanel` input classes were removed.
 */
internal class HeadlessHudActionHarness(
    private val sessionProvider: () -> SandboxSession?,
    private val mapInputProvider: () -> SandboxInput? = { null },
    private val activeProvider: () -> Boolean = { true },
    private val touchControls: Boolean = false,
    private val languageProvider: () -> UiLanguage = { UiLanguage.EN },
    private val onExclusiveOverride: ((HudActionKeyModel, Boolean) -> Unit)? = null,
) {
    private val skin = object : Skin() {
        override fun newDrawable(name: String?, tint: Color?): Drawable =
            com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable()
    }.apply {
        val dummyRegion = TextureRegion()
        add("white", dummyRegion, TextureRegion::class.java)
        add("white", com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable(), Drawable::class.java)
    }
    private val fallbackFont = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
    private val viewport = object : Viewport() {
        override fun apply(centerCamera: Boolean) = Unit
        override fun update(screenWidth: Int, screenHeight: Int, centerCamera: Boolean) {
            setScreenBounds(0, 0, screenWidth, screenHeight)
        }
    }.apply {
        camera = object : OrthographicCamera() {
            override fun update() = Unit
            override fun update(updateFrustum: Boolean) = Unit
        }
        setWorldSize(960f, 2400f)
        setScreenBounds(0, 0, 960, 2400)
    }
    val stage = withHeadlessGdx {
        Stage(viewport, HeadlessNoOpBatch())
    }
    val events = HudEventStream()

    private var syncing = false
    private var lastPressedActor: Actor? = null
    private var lastPressedBaseStagePos = Vector2()

    val panel = withHeadlessGdx {
        HudActionPanel(
            skin = skin,
            stage = stage,
            touchControls = touchControls,
            fontsProvider = { null },
            fallbackFontProvider = { fallbackFont },
            unitIconProvider = { null },
            commandIconProvider = { null },
            onCommonCommand = { cmdId ->
                val current = sessionProvider() ?: return@HudActionPanel
                InGameMatchScreen.dispatchCommonCommand(current, mapInputProvider(), events, cmdId)
            },
            onExclusiveAction = { key, cancel ->
                val override = onExclusiveOverride
                if (override != null) {
                    override(key, cancel)
                } else {
                    val current = sessionProvider() ?: return@HudActionPanel
                    InGameMatchScreen.dispatchExclusiveAction(current, mapInputProvider(), events, key, cancel)
                }
            },
            onDisabledFlash = { key ->
                when (key.state) {
                    HudActionKeyState.SHORT_FUNDS -> events.pushWarning(UiStrings.get("noFunds"))
                    HudActionKeyState.DISABLED -> key.noteText?.let { events.pushWarning(it) }
                    else -> Unit
                }
            },
            onSelectSlot = { slotNum ->
                val current = sessionProvider() ?: return@HudActionPanel
                InGameMatchScreen.dispatchSelectSlot(current, mapInputProvider(), slotNum)
            },
            activeGuard = { activeProvider() && sessionProvider()?.isOpen == true },
            onSyncBeforeRelease = { sync() },
        )
    }

    private fun computeSelectionToken(current: SandboxSession?): Any? {
        if (current == null || !current.isOpen) return null
        val selectedUnit = current.observation.units.firstOrNull { it.unitId == current.selectedId }
        val modeRev = mapInputProvider()?.modeRevision ?: 0L
        return listOf(
            System.identityHashCode(current),
            current.generation,
            current.selectionRevision,
            current.selectedIds,
            current.selectedId,
            selectedUnit?.typeId,
            selectedUnit?.attachmentOverview?.selectedSlot,
            modeRev,
        )
    }

    fun sync() {
        if (syncing) return
        syncing = true
        try {
            withHeadlessGdx {
                val current = sessionProvider()?.takeIf { it.isOpen }
                val input = mapInputProvider()
                val lang = languageProvider()
                val actionSnap = if (current != null) {
                    HudActionProjection.projectActionList(
                        session = current,
                        activeConstructionTypeId = input?.constructionTypeId,
                        reclaimMode = input?.reclaimMode == true,
                        repairMode = input?.repairMode == true,
                        patrolMode = input?.patrolMode == true,
                        activeGroundActionName = input?.groundActionName,
                        touchControls = touchControls,
                        language = lang,
                        attackMoveMode = input?.attackMoveMode == true,
                        guardMode = input?.guardMode == true,
                    )
                } else null
                panel.update(
                    stageWidth = 960f,
                    stageHeight = 2400f,
                    sidebarLeft = 728f,
                    actionsTopY = 2300f,
                    sidebarWidth = UiTokens.SIDEBAR_WIDTH,
                    actionsMaxHeight = 2200f,
                    actionSnapshot = actionSnap,
                    targetModeCard = null,
                    primaryUnitId = current?.selectedId,
                    language = lang,
                    selectionToken = computeSelectionToken(current),
                )
            }
        } finally {
            syncing = false
        }
    }

    fun cancel() {
        panel.cancelActivePresses()
        lastPressedActor = null
    }

    fun isPressed(actionId: String): Boolean {
        sync()
        return panel.isKeyPressedForTest(actionId)
    }

    /**
     * Fires a Scene2D [InputEvent] on an exclusive key (or attachment slot when [actionId] is
     * `unit-action:selectSlot<N>` or `select-slot:<N>`), using real [HudActionPanel] actors.
     */
    fun fireKey(
        actionId: String,
        type: InputEvent.Type,
        button: Int = Input.Buttons.LEFT,
        pointer: Int = 0,
        offsetX: Float = 10f,
        offsetY: Float = 10f,
    ): Boolean = withHeadlessGdx {
        if (type == InputEvent.Type.touchDown) {
            sync()
        }
        val slotNumber = when {
            actionId.startsWith("select-slot:") -> actionId.removePrefix("select-slot:").toIntOrNull()
            actionId.startsWith("unit-action:selectSlot") -> actionId.removePrefix("unit-action:selectSlot").toIntOrNull()
            else -> null
        }
        val targetActor: Actor? = if (type == InputEvent.Type.touchDown) {
            val found = if (slotNumber != null) panel.slotActorForTest(slotNumber) else panel.exclusiveKeyActorForTest(actionId)
            lastPressedActor = found
            if (found != null) {
                lastPressedBaseStagePos = found.localToStageCoordinates(Vector2(0f, 0f))
            }
            found
        } else {
            lastPressedActor ?: (if (slotNumber != null) panel.slotActorForTest(slotNumber) else panel.exclusiveKeyActorForTest(actionId))
        }
        if (targetActor == null) return@withHeadlessGdx false
        val basePos = if (targetActor === lastPressedActor && type != InputEvent.Type.touchDown) {
            lastPressedBaseStagePos
        } else {
            targetActor.localToStageCoordinates(Vector2(0f, 0f))
        }
        val event = InputEvent().apply {
            this.type = type
            this.button = button
            this.pointer = pointer
            this.stage = this@HeadlessHudActionHarness.stage
            this.stageX = basePos.x + offsetX
            this.stageY = basePos.y + offsetY
            this.touchFocus = false
            this.bubbles = false
        }
        targetActor.fire(event)
        val handled = event.isHandled
        if (type == InputEvent.Type.touchUp) {
            lastPressedActor = null
        }
        handled
    }

    fun clickKey(actionId: String, button: Int = Input.Buttons.LEFT): Boolean {
        val down = fireKey(actionId, InputEvent.Type.touchDown, button = button)
        fireKey(actionId, InputEvent.Type.touchUp, button = button)
        return down
    }
}

internal inline fun <T> withHeadlessGdx(block: () -> T): T {
    val prevApp = Gdx.app
    val prevGraphics = Gdx.graphics
    if (prevApp == null) Gdx.app = HeadlessStubApplication
    if (prevGraphics == null) Gdx.graphics = HeadlessStubGraphics
    return try {
        block()
    } finally {
        if (prevGraphics == null) Gdx.graphics = null
        if (prevApp == null) Gdx.app = null
    }
}

@PublishedApi
internal object HeadlessStubApplication : Application {
    private var logger: ApplicationLogger? = null
    private var level: Int = Application.LOG_INFO
    override fun getApplicationListener(): ApplicationListener? = null
    override fun getGraphics(): Graphics = HeadlessStubGraphics
    override fun getAudio(): Audio? = null
    override fun getInput(): Input? = null
    override fun getFiles(): Files? = null
    override fun getNet(): Net? = null
    override fun log(tag: String?, message: String?) = Unit
    override fun log(tag: String?, message: String?, exception: Throwable?) = Unit
    override fun error(tag: String?, message: String?) = Unit
    override fun error(tag: String?, message: String?, exception: Throwable?) = Unit
    override fun debug(tag: String?, message: String?) = Unit
    override fun debug(tag: String?, message: String?, exception: Throwable?) = Unit
    override fun setLogLevel(logLevel: Int) { level = logLevel }
    override fun getLogLevel(): Int = level
    override fun setApplicationLogger(applicationLogger: ApplicationLogger?) { logger = applicationLogger }
    override fun getApplicationLogger(): ApplicationLogger? = logger
    override fun getType(): Application.ApplicationType = Application.ApplicationType.HeadlessDesktop
    override fun getVersion(): Int = 0
    override fun getJavaHeap(): Long = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
    override fun getNativeHeap(): Long = 0L
    override fun getPreferences(name: String?): Preferences? = null
    override fun getClipboard(): Clipboard? = null
    override fun postRunnable(runnable: Runnable?) = Unit
    override fun exit() = Unit
    override fun addLifecycleListener(listener: LifecycleListener?) = Unit
    override fun removeLifecycleListener(listener: LifecycleListener?) = Unit
}

internal class HeadlessNoOpBatch : Batch {
    private val colorVal = Color(1f, 1f, 1f, 1f)
    private val proj = Matrix4()
    private val trans = Matrix4()
    private var drawing = false
    override fun begin() { drawing = true }
    override fun end() { drawing = false }
    override fun setColor(tint: Color) { colorVal.set(tint) }
    override fun setColor(r: Float, g: Float, b: Float, a: Float) { colorVal.set(r, g, b, a) }
    override fun getColor(): Color = colorVal
    override fun setPackedColor(packedColor: Float) { Color.abgr8888ToColor(colorVal, packedColor) }
    override fun getPackedColor(): Float = colorVal.toFloatBits()
    override fun draw(texture: Texture?, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int, flipX: Boolean, flipY: Boolean) = Unit
    override fun draw(texture: Texture?, x: Float, y: Float, width: Float, height: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int, flipX: Boolean, flipY: Boolean) = Unit
    override fun draw(texture: Texture?, x: Float, y: Float, srcX: Int, srcY: Int, srcWidth: Int, srcHeight: Int) = Unit
    override fun draw(texture: Texture?, x: Float, y: Float, width: Float, height: Float, u: Float, v: Float, u2: Float, v2: Float) = Unit
    override fun draw(texture: Texture?, x: Float, y: Float) = Unit
    override fun draw(texture: Texture?, x: Float, y: Float, width: Float, height: Float) = Unit
    override fun draw(texture: Texture?, spriteVertices: FloatArray?, offset: Int, count: Int) = Unit
    override fun draw(region: TextureRegion?, x: Float, y: Float) = Unit
    override fun draw(region: TextureRegion?, x: Float, y: Float, width: Float, height: Float) = Unit
    override fun draw(region: TextureRegion?, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float) = Unit
    override fun draw(region: TextureRegion?, x: Float, y: Float, originX: Float, originY: Float, width: Float, height: Float, scaleX: Float, scaleY: Float, rotation: Float, clockwise: Boolean) = Unit
    override fun draw(region: TextureRegion?, width: Float, height: Float, transform: Affine2?) = Unit
    override fun flush() = Unit
    override fun disableBlending() = Unit
    override fun enableBlending() = Unit
    override fun setBlendFunction(srcFunc: Int, dstFunc: Int) = Unit
    override fun setBlendFunctionSeparate(srcFuncColor: Int, dstFuncColor: Int, srcFuncAlpha: Int, dstFuncAlpha: Int) = Unit
    override fun getBlendSrcFunc(): Int = 0
    override fun getBlendDstFunc(): Int = 0
    override fun getBlendSrcFuncAlpha(): Int = 0
    override fun getBlendDstFuncAlpha(): Int = 0
    override fun getProjectionMatrix(): Matrix4 = proj
    override fun getTransformMatrix(): Matrix4 = trans
    override fun setProjectionMatrix(projection: Matrix4) { proj.set(projection) }
    override fun setTransformMatrix(transform: Matrix4) { trans.set(transform) }
    override fun setShader(shader: ShaderProgram?) = Unit
    override fun getShader(): ShaderProgram? = null
    override fun isBlendingEnabled(): Boolean = true
    override fun isDrawing(): Boolean = drawing
    override fun dispose() = Unit
}

@PublishedApi
internal object HeadlessStubGraphics : Graphics {
    override fun isGL30Available(): Boolean = false
    override fun isGL31Available(): Boolean = false
    override fun isGL32Available(): Boolean = false
    override fun getGL20(): GL20? = null
    override fun getGL30(): GL30? = null
    override fun getGL31(): GL31? = null
    override fun getGL32(): GL32? = null
    override fun setGL20(gl20: GL20?) = Unit
    override fun setGL30(gl30: GL30?) = Unit
    override fun setGL31(gl31: GL31?) = Unit
    override fun setGL32(gl32: GL32?) = Unit
    override fun getWidth(): Int = 960
    override fun getHeight(): Int = 2400
    override fun getBackBufferWidth(): Int = 960
    override fun getBackBufferHeight(): Int = 2400
    override fun getBackBufferScale(): Float = 1f
    override fun getSafeInsetLeft(): Int = 0
    override fun getSafeInsetTop(): Int = 0
    override fun getSafeInsetBottom(): Int = 0
    override fun getSafeInsetRight(): Int = 0
    override fun getFrameId(): Long = 0L
    override fun getDeltaTime(): Float = 1f / 60f
    @Deprecated("Deprecated in LibGDX")
    override fun getRawDeltaTime(): Float = 1f / 60f
    override fun getFramesPerSecond(): Int = 60
    override fun getType(): Graphics.GraphicsType = Graphics.GraphicsType.Mock
    override fun getGLVersion(): GLVersion? = null
    override fun getPpiX(): Float = 96f
    override fun getPpiY(): Float = 96f
    override fun getPpcX(): Float = 38f
    override fun getPpcY(): Float = 38f
    override fun getDensity(): Float = 1f
    override fun supportsDisplayModeChange(): Boolean = false
    override fun getPrimaryMonitor(): Graphics.Monitor? = null
    override fun getMonitor(): Graphics.Monitor? = null
    override fun getMonitors(): Array<Graphics.Monitor> = emptyArray()
    override fun getDisplayModes(): Array<Graphics.DisplayMode> = emptyArray()
    override fun getDisplayModes(monitor: Graphics.Monitor?): Array<Graphics.DisplayMode> = emptyArray()
    override fun getDisplayMode(): Graphics.DisplayMode? = null
    override fun getDisplayMode(monitor: Graphics.Monitor?): Graphics.DisplayMode? = null
    override fun setFullscreenMode(displayMode: Graphics.DisplayMode?): Boolean = false
    override fun setWindowedMode(width: Int, height: Int): Boolean = false
    override fun setTitle(title: String?) = Unit
    override fun setUndecorated(undecorated: Boolean) = Unit
    override fun setResizable(resizable: Boolean) = Unit
    override fun setVSync(vsync: Boolean) = Unit
    override fun setForegroundFPS(fps: Int) = Unit
    override fun getBufferFormat(): Graphics.BufferFormat? = null
    override fun supportsExtension(extension: String?): Boolean = false
    override fun setContinuousRendering(isContinuous: Boolean) = Unit
    override fun isContinuousRendering(): Boolean = true
    override fun requestRendering() = Unit
    override fun isFullscreen(): Boolean = false
    override fun newCursor(pixmap: Pixmap?, xHotspot: Int, yHotspot: Int): Cursor? = null
    override fun setCursor(cursor: Cursor?) = Unit
    override fun setSystemCursor(systemCursor: Cursor.SystemCursor?) = Unit
}
