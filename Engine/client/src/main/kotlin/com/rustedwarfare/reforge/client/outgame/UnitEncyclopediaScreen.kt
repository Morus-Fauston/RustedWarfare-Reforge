package com.rustedwarfare.reforge.client.outgame

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.utils.ScissorStack
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.assets.*
import com.badlogic.gdx.math.Matrix4
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.MatchPlayerColors
import com.rustedwarfare.reforge.core.content.*
import java.util.concurrent.FutureTask
import kotlin.math.*

/** A modal over the retained page. It owns no route, launch configuration or match. */
internal class UnitEncyclopediaScreen(private val host: BootstrapScreen) : InputAdapter(), AutoCloseable {
    private val theme get() = host.themeController.uiThemeProvider.currentTheme()
    private val ink get() = theme.outGame.railSolid
    private val surface get() = theme.colors.well
    private val raised get() = theme.colors.cell
    private val rule get() = theme.colors.line
    private val dim get() = theme.colors.dim
    private val accent get() = theme.colors.rust
    private val strong get() = theme.outGame.textStrong
    private val savedInk = Color()
    private val swatch = Color()
    private val clip = Rectangle()
    private val savedTransform = Matrix4()
    private val transform = Matrix4()
    private var topBar: SubPageTopBar? = null
    private var shell: OutGamePanelShell? = null
    private var safe = DisplaySafeInsets.ZERO
    private var visuals: PreparedVisualAssets? = null
    private var pending = false
    private val hitRects = ArrayList<Rectangle>(128).apply { repeat(128) { add(Rectangle()) } }
    private var hitCount = 0
    private val white get() = host.skin.getRegion("white")
    private val batch get() = host.batch
    private val body get() = host.themeController.fontSet?.body ?: host.hostPort.fallbackFont()
    private val bold get() = host.themeController.fontSet?.tooltipTitle ?: body
    private val heading get() = host.themeController.fontSet?.sectionTitle ?: bold
    private val small get() = host.themeController.fontSet?.small ?: body
    private val glyph = GlyphLayout()
    private val point = Vector2()
    private val start = Vector2()
    private var zoom = 1f
    private var left = 0f
    private var width = 0f
    private var height = 0f
    private var down: String? = null
    private var dragged = false
    var search = false
        private set
    private var menu = false
    var query = ""
        private set
    private var pack: String? = null
    private var domain = UnitDomain.ALL
    private var hidden = false
    private var ticks = 0f
    var seat = 0
        private set
    var angle = 0f
        private set
    var pose = PreviewPose.IDLE
        private set
    private var task: FutureTask<UnitEncyclopediaCatalog>? = null
    private var source: LoadedContentSet? = null
    private var catalog: UnitEncyclopediaCatalog? = null
    private var history: UnitHistory? = null
    private var result = emptyList<UnitEntry>()
    private var detail: UnitEncyclopediaDetailView? = null
    private var wrapped = emptyList<UnitEncyclopediaDetailView.Line>()
    private var wrapWidth = 0f
    var renderer: UnitEncyclopediaPreviewRenderer? = null
        private set
    val active get() = task != null
    val current get() = history?.current
    val count get() = result.size
    val boxes = linkedMapOf<String,Rectangle>()
    private val actions = mutableMapOf<String,()->Unit>()
    private val list = Scroll()
    private val info = Scroll()
    private var returningTo: Int? = null
    private val packs = Scroll()
    private var dragging: Scroll? = null
    private var dragOffset = 0
    private var thumb = false

    private class Scroll {
        val area = Rectangle()
        var first = 0
        var last = 0
        var row = 1f
        var rows = 1
        fun place(x: Float, y: Float, w: Float, h: Float, step: Float, size: Int) {
            area.set(x,y,w,h)
            row = step
            rows = max(1,(h/step).toInt())
            last = (size-rows).coerceAtLeast(0)
            first = first.coerceIn(0,last)
        }
        fun move(n: Int) { first = n.coerceIn(0,last) }
    }

    fun open() {
        if (active) return
        host.cancelStageFocusAndDropdownsInternal()
        topBar = SubPageTopBar(host.skin, "encyclopedia.title",
            themeProvider = host.themeController.uiThemeProvider, fontsProvider = { host.themeController.fontSet },
            fallbackFontProvider = { body }, onBack = ::close)
        shell = OutGamePanelShell(host.skin, themeProvider = host.themeController.uiThemeProvider)
        reload()
    }

    private fun reload() {
        task?.cancel(true)
        pending = true
        source = host.packState.composition
        val data = source
        val language = UiStrings.currentLanguage
        val job = FutureTask {
            val set = data ?: when (val core = ContentLoader.loadBuiltInCoreContentSet()) {
                is ContentResult.Success -> core.value
                is ContentResult.Failure -> error(core.error.describe())
            }
            UnitEncyclopediaCatalog(set,language)
        }
        task = job
        Thread(job,"unit-index").apply { isDaemon = true; start() }
    }

    private fun refresh(reset: Boolean = false, keepId: String? = null) {
        val index = catalog ?: return
        result = index.filter(pack,domain,query,hidden)
        list.first = 0
        info.first = 0
        if (reset || current !in result) {
            val previous = keepId?.let { index.entries[it] }
            history = UnitHistory(index, previous ?: result.firstOrNull())
            if (previous != null) list.first = result.indexOf(previous).coerceAtLeast(0)
        }
        if (reset) rebuildPreview(index)
    }

    private fun rebuildPreview(index: UnitEncyclopediaCatalog) {
        visuals = host.visualState?.latestPreparedAssets
        renderer?.close()
        renderer = UnitEncyclopediaPreviewRenderer(index.content, visuals)
    }

    fun focus(enable: Boolean) {
        if (enable != search) {
            search = enable
            host.textFocus.sync()
        }
    }

    override fun close() {
        focus(false)
        task?.cancel(true)
        task = null
        catalog = null
        source = null
        visuals = null
        topBar = null
        shell = null
        pending = false
        result = emptyList()
        history = null
        returningTo = null
        detail = null
        wrapped = emptyList()
        renderer?.close()
        renderer = null
        menu = false
        pack = null
        query = ""
        domain = UnitDomain.ALL
        hidden = false
        down = null
        dragging = null
        pose = PreviewPose.IDLE
        seat = 0
        angle = 0f
        actions.clear()
        boxes.clear()
    }

    private fun locate(x: Int, y: Int) {
        host.viewport.unproject(point.set(x.toFloat(),y.toFloat()))
        point.sub(safe.left, safe.bottom).scl(1f/zoom)
    }
    private fun hit() = boxes.entries.lastOrNull { it.value.contains(point) }?.key
    private fun scrolling() = when {
        menu -> packs
        list.area.contains(point) -> list
        info.area.contains(point) -> info
        else -> null
    }

    private fun slider() {
        val bar = boxes["angle"] ?: return
        angle = (360f*(point.x-bar.x-6f)/(bar.width-12f)).coerceIn(0f,360f)
    }

    override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!active) return false
        if (button == Input.Buttons.BACK) {
            returningTo = history?.back()
            return true
        }
        if (pointer != 0 || button != Input.Buttons.LEFT) return true
        locate(screenX,screenY)
        start.set(point)
        down = hit()
        if (down != "search") focus(false)
        dragged = false
        dragging = scrolling()
        dragging?.let {
            dragOffset = it.first
            thumb = point.x >= it.area.x+it.area.width-18f && it.area.contains(point)
        }
        if (!menu && down == "angle") slider()
        return true
    }

    override fun touchDragged(screenX: Int, screenY: Int, pointer: Int): Boolean {
        if (!active || pointer != 0) return active
        locate(screenX,screenY)
        if (point.dst2(start)>16f) dragged = true
        if (!menu && down == "angle") slider()
        else if (!menu && down == "model") {
            angle = ((angle+(point.x-start.x)*1.4f)%360f+360f)%360f
            start.set(point)
        } else dragging?.let {
            if (thumb) it.move(((1-(point.y-it.area.y)/it.area.height)*it.last).roundToInt())
            else it.move(dragOffset+((point.y-start.y)/it.row).roundToInt())
        }
        return true
    }

    override fun touchUp(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        if (!active || pointer != 0 || button != Input.Buttons.LEFT) return active
        locate(screenX,screenY)
        val key = down
        down = null
        dragging = null
        if (!dragged && key == hit()) {
            if (menu && key?.startsWith("pack:") != true) menu = false
            else actions[key]?.invoke()
        }
        return true
    }

    override fun touchCancelled(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
        down = null
        dragging = null
        return active
    }

    override fun mouseMoved(screenX: Int, screenY: Int): Boolean {
        if (active) locate(screenX,screenY)
        return active
    }

    override fun scrolled(amountX: Float, amountY: Float): Boolean {
        if (active) (scrolling() ?: if (point.x < left) list else info).let { it.move(it.first+(amountY*3).roundToInt()) }
        return active
    }

    override fun keyDown(keycode: Int): Boolean {
        if (!active) return false
        when (keycode) {
            Input.Keys.BACK, Input.Keys.ESCAPE -> when {
                search -> focus(false)
                else -> close()
            }
            Input.Keys.ENTER -> focus(false)
            Input.Keys.PAGE_DOWN, Input.Keys.PAGE_UP -> (scrolling() ?: list).let {
                it.move(it.first+if (keycode == Input.Keys.PAGE_DOWN) it.rows else -it.rows)
            }
            Input.Keys.V -> if (search && (Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT) ||
                    Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT))) {
                query = (query + Gdx.app.clipboard.contents.orEmpty().filterNot { it.isISOControl() }).take(128)
                refresh()
            }
        }
        return true
    }
    override fun keyUp(keycode: Int) = active
    override fun keyTyped(character: Char): Boolean {
        if (active && search) {
            if (character == '\b') query = query.dropLast(1)
            else if (!character.isISOControl() && query.length < 128) query += character
            refresh()
        }
        return active
    }

    private fun fill(x: Float,y: Float,w: Float,h: Float,c: Color) = OutGameDraw.fillRect(batch,white,x,y,w,h,c,1f)

    private fun text(value: String, x: Float, center: Float, w: Float, color: Color = strong,
                     font: BitmapFont = body, align: Float = 0f) {
        val saved = savedInk.set(font.color)
        font.color = color
        val single = value.replace('\n',' ').replace('\r',' ')
        glyph.setText(font,OutGameDraw.ellipsizeMiddle(font,single,w,glyph))
        font.draw(batch,glyph,x+(w-glyph.width)*align,center+glyph.height/2)
        font.color = saved
    }

    private fun area(id: String,x: Float,y: Float,w: Float,h: Float, action: ()->Unit = {}) {
        if (hitCount == hitRects.size) hitRects.add(Rectangle())
        boxes[id] = hitRects[hitCount++].set(x,y,w,h)
        actions[id] = action
    }

    private fun button(id: String, title: String,x: Float,y: Float,w: Float,h: Float, selected: Boolean = false,
                       font: BitmapFont = bold, action: ()->Unit) {
        area(id,x,y,w,h,action)
        fill(x,y,w,h,when { selected -> theme.outGame.segActiveBg; down == id -> theme.colors.cellHover; else -> raised })
        OutGameDraw.strokeRect(batch, white, x,y,w,h,1f,if (selected) theme.outGame.segActiveBg else rule)
        if (selected) fill(x,y,3f,h,accent)
        text(title,x+5,y+h/2,w-10,if (selected) theme.outGame.segActiveFg else strong,font,.5f)
    }

    private fun track(scroll: Scroll) {
        if (scroll.last == 0) return
        val r = scroll.area
        val h = max(24f,r.height*scroll.rows/(scroll.rows+scroll.last))
        fill(r.x+r.width-7,r.y,5f,r.height,raised)
        fill(r.x+r.width-8,r.y+(r.height-h)*(1f-scroll.first.toFloat()/scroll.last),7f,h,accent)
    }

    fun draw() {
        if (!active) return
        if (source !== host.packState.composition) reload()
        val job = task ?: return
        if (pending && job.isDone && !job.isCancelled) {
            pending = false
            runCatching { job.get() }.getOrNull()?.let { ready ->
                val keep = current?.id
                if (ready.content.packages.none { it.id == pack }) pack = null
                catalog = ready
                refresh(true, keep)
            }
        }
        if (visuals !== host.visualState?.latestPreparedAssets) catalog?.let(::rebuildPreview)
        val viewport = host.viewport
        viewport.apply()
        safe = host.displaySafeInsets
        val availableW = viewport.worldWidth - safe.left - safe.right
        val availableH = viewport.worldHeight - safe.top - safe.bottom
        zoom = minOf(1f,availableW/1090,availableH/680)
        if (zoom <= 0) return
        height = availableH/zoom
        width = availableW/zoom
        left = (width*.337f).coerceIn(388f,496f)
        savedTransform.set(batch.transformMatrix)
        val packed = batch.packedColor
        batch.projectionMatrix = viewport.camera.combined
        batch.transformMatrix = transform.set(savedTransform).translate(safe.left, safe.bottom, 0f).scale(zoom,zoom,1f)
        hitCount = 0
        actions.clear()
        boxes.clear()
        batch.begin()
        try {
            fill(-safe.left/zoom, -safe.bottom/zoom, viewport.worldWidth/zoom, viewport.worldHeight/zoom, ink)
            val bar = checkNotNull(topBar)
            bar.updateBounds(width,height)
            bar.draw(batch,1f)
            val back = bar.backButtonActor
            area("exit",bar.x + back.x,bar.y + back.y,back.width,back.height,::close)
            checkNotNull(shell).apply {
                updateShellBounds(this@UnitEncyclopediaScreen.width,this@UnitEncyclopediaScreen.height)
                draw(batch,1f)
            }
            fill(left-6,21f,1f,height-78,rule)
            val index = catalog
            if (index == null) text(book(if (job.isDone) "unavailable" else "loading"),20f,height/2,width-40,dim,body,.5f)
            else {
                renderer?.beginFrame()
                drawList(index)
                val selected = current
                if (selected != null) drawDetail(index,selected)
                else text(book("empty"),left,height/2,width-left,dim,body,.5f)
                if (menu) drawPacks(index)
            }
        } finally {
            batch.packedColor = packed
            batch.end()
            batch.transformMatrix = savedTransform
        }
    }

    private fun drawList(index: UnitEncyclopediaCatalog) {
        val w = left-60
        val x = 40f
        val top = height-77
        val label = index.content.packages.firstOrNull { it.id == pack }?.name ?: book("allPacks")
        button("packs","$label     ▼",x,top-38,w,38f) { menu = true; packs.first = 0 }
        val cell = (w-8)/3
        UnitDomain.entries.forEachIndexed { i, option ->
            button(option.name,book(option.name),x+(i%3)*(cell+4),top-79-36*(i/3),cell,32f,domain == option,small) {
                domain = option
                refresh()
            }
        }
        fill(x,top-163,w-72,40f,surface)
        area("search",x,top-163,w-72,40f) { focus(true) }
        if (search) fill(x,top-163,w-72,2f,accent)
        val value = if (search) host.textFocus.editLine(query, x + 10 + safe.left/zoom, top - 143 + safe.bottom/zoom, w - 88, body, zoom) else query.ifBlank { book("search") }
        text(value,x+10,top-143,w-88,if (search || query.isNotEmpty()) strong else dim)
        button("clear",book("clear"),x+w-68,top-163,68f,40f,false,small) { query = ""; refresh() }
        area("hidden",x,top-204,w-75,38f) { hidden = !hidden; refresh() }
        fill(x,top-195,19f,19f,if (hidden) accent else rule)
        if (!hidden) fill(x+2,top-193,15f,15f,ink)
        text(book("hidden"),x+28,top-185,w-105,dim,small)
        text(count.toString(),x+w-75,top-185,75f,accent,bold,1f)
        list.place(x,36f,w,top-244,49f,count)
        for (i in unitWindow(count,list.first,list.rows)) {
            if (i !in list.first until list.first+list.rows) continue
            val item = result[i]
            val y = top-208-(i-list.first+1)*list.row
            val chosen = current === item
            fill(x,y,w-14,46f,if (chosen) raised else surface)
            if (chosen) fill(x,y,4f,46f,accent)
            renderer?.thumbnail(batch,item.id,x+11,y+4,38f)
            text(item.title,x+60,y+23,w-84,if (chosen) strong else theme.colors.text,bold)
            area("unit:"+item.id,x,y,w-18,46f) { history?.visit(item.id, info.first); info.first = 0 }
        }
        track(list)
    }

    private fun drawPacks(index: UnitEncyclopediaCatalog) {
        val labels = listOf(null) + index.content.packages
        val top = height-117
        val h = min(labels.size*44f,top-40)
        packs.place(40f,top-h,left-60,h,44f,labels.size)
        fill(36f,top-h-5,left-52,h+10,rule)
        for (i in packs.first until min(labels.size,packs.first+packs.rows)) {
            val choice = labels[i]
            button("pack:$i",choice?.name ?: book("allPacks"),40f,top-(i-packs.first+1)*44,left-74,42f,pack == choice?.id) {
                menu = false
                if (pack != choice?.id) { pack = choice?.id; refresh(true) }
            }
        }
        track(packs)
    }

    private fun drawDetail(index: UnitEncyclopediaCatalog, item: UnitEntry) {
        val x = left+10
        val w = width-x-40
        val top = height-116
        val h = (height*.32f).coerceIn(198f,332f)
        val modelW = (w*.485f).coerceAtMost(w-328)
        val y = top-h
        val title = item.title + if (item.hidden) "    /    "+book("hiddenFlag") else ""
        val back = history?.hasPrevious == true
        fill(x,top+12,4f,32f,accent)
        text(title,x+14,top+28,w*.47f-14,strong,heading)
        text(item.id,x+w*.49f,top+28,w*.51f-if (back) 142 else 0,dim,small,1f)
        if (back) button("history",book("previousUnit"),x+w-132,top+9,132f,38f) { returningTo = history?.back() }
        fill(x,y,w,h,surface)
        area("model",x,y,modelW,h)
        val model = boxes.getValue("model")
        for (i in 1 until (modelW/24).toInt()+1) fill(x+i*24,y,1f,h,raised)
        for (i in 1 until (h/24).toInt()+1) fill(x,y+i*24,modelW,1f,raised)
        fill(x,y+h/2,modelW,1f,rule)
        fill(x+modelW/2,y,1f,h,rule)
        batch.flush()
        host.viewport.calculateScissors(batch.transformMatrix,model,clip)
        if (ScissorStack.pushScissors(clip)) try {
            ticks += Gdx.graphics.deltaTime.coerceIn(0f,.1f)*60
            if (renderer?.draw(batch,item.id,model,pose,seat,angle,ticks) != true)
                text(book("unavailable"),x+10,y+h/2,modelW-20,dim,small,.5f)
        } finally {
            batch.flush()
            ScissorStack.popScissors()
        }
        val controls = x+modelW+18
        val space = w-modelW-36
        text(book("team"),controls,top-22,space-48,dim,bold)
        text((seat+1).toString(),controls+space-48,top-22,48f,accent,bold,1f)
        val step = space/10
        MatchPlayerColors.activePaletteRgb().forEachIndexed { i, rgb ->
            if (i >= 10) return@forEachIndexed
            val px = controls+i*step
            area("seat:$i",px,top-74,step,38f) { seat = i }
            if (i == seat) fill(px,top-72,step-2,34f,strong)
            fill(px+3,top-69,step-8,28f,swatch.set((rgb shl 8) or 255))
        }
        val mid = y+h*.47f
        text(book("angle"),controls,mid+12,space-72,dim,bold)
        text(angle.roundToInt().toString()+"°",controls+space-72,mid+12,72f,accent,bold,1f)
        area("angle",controls,mid-31,space,32f)
        fill(controls,mid-17,space,4f,rule)
        val extent = (space-12)*angle/360
        fill(controls,mid-17,extent+6,4f,accent)
        fill(controls+extent,mid-26,12f,22f,accent)
        val cell = (space-12)/3
        PreviewPose.entries.forEachIndexed { i, option ->
            button(option.state,book(option.state),controls+i*(cell+6),y+14,cell,38f,pose == option) { pose = option }
        }
        val row = max(31f,body.lineHeight+5)
        if (detail?.entry !== item || wrapWidth != w) {
            detail = UnitEncyclopediaDetailView(item,index)
            wrapWidth = w
            wrapped = detail!!.lines.flatMap { line ->
                OutGameDraw.wrapTextCjk(if (line.heading) bold else body,line.text,w-60,glyph)
                    .map { line.copy(text = it) }
            }
            info.first = returningTo ?: 0
            returningTo = null
        }
        info.place(x,36f,w,y-48,row,wrapped.size)
        for (i in info.first until min(wrapped.size,info.first+info.rows)) {
            val line = wrapped[i]
            val bottom = y-12-(i-info.first+1)*row
            val target = line.target
            fill(x,bottom,w-16,row-1,if (line.heading || target != null) raised else surface)
            if (line.heading) fill(x,bottom,4f,row-1,accent)
            if (target != null) OutGameDraw.strokeRect(batch,white,x,bottom,w-16,row-1,1f,rule)
            if (target != null) {
                val id = if ("link:$target" in boxes) "chip:$i:$target" else "link:$target"
                area(id,x,bottom,w-18,row-1) { history?.visit(target, info.first) }
            }
            text(line.text,x+16,bottom+row/2,w-48,when {
                target != null -> theme.colors.value
                line.heading -> strong
                else -> strong
            }, if (line.heading) bold else body)
        }
        track(info)
    }
}
