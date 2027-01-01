package com.rustedwarfare.reforge.client.render

import com.badlogic.gdx.Application
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.rustedwarfare.reforge.client.session.SandboxFrame

/** Render-thread LRU. The current frame stays pinned even when it alone exceeds the soft limit. */
internal class ModTextureBudgetPool(limit: Long) {
    var limit: Long = limit
        internal set
    private class Allocation(val size: Long, var last: Long, val dispose: () -> Unit)
    private val active = LinkedHashMap<String, Allocation>(16, .75f, true)
    private var frame = 0L
    var bytes = 0L
        private set

    fun add(id: String, size: Long, dispose: () -> Unit) {
        require(size >= 0 && id !in active)
        active[id] = Allocation(size, frame, dispose)
        bytes += size
    }

    fun touch(id: String) {
        active[id]?.last = frame
    }

    fun endFrame(trim: Boolean = true) {
        if (trim && bytes > limit) {
            val iterator = active.values.iterator()
            while (bytes > limit && iterator.hasNext()) {
                val item = iterator.next()
                if (item.last == frame) break
                iterator.remove()
                bytes -= item.size
                item.dispose()
            }
        }
        frame++
    }

    fun clear() {
        val remaining = active.values.toList()
        active.clear()
        bytes = 0
        var failure: Exception? = null
        for (entry in remaining) {
            try { entry.dispose() } catch (error: Exception) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    companion object {
        fun limit(android: Boolean): Long = (if (android) 128L else 256L) shl 20
    }
}

/** Each pack sprite group owns its atlases, large standalone images and derived icons together. */
internal class ModAtlasBindings(
    private val target: BattlefieldAtlasStore,
    private val resources: SandboxRenderResources,
    private val effects: UnitSpecialVisualRenderer,
    private val upload: (SandboxRenderResources, BattlefieldAtlasStore) -> Unit,
) : AutoCloseable {
    private val owners = mutableMapOf<String, String>()
    private val parts = linkedMapOf<String, BattlefieldAtlasStore>()
    private val byAppearance = java.util.IdentityHashMap<UnitAppearance, String>()
    private val projectileOwners = mutableMapOf<String, MutableList<String>>()
    private val particleOwners = mutableSetOf<String>()
    private val originalSpark = if (resources.units.values.any { it.visuals != null }) target.spark else null
    private val originalBursts = target.bursts
    private val originalStrips = target.strips.toMap()
    private val originalBeams = target.beamImages.toMap()
    private val originalTrails = target.trailImages.toMap()
    private var specialDirty = false
    private var closing = false
    private var sampled = false
    val budget = ModTextureBudgetPool(ModTextureBudgetPool.limit(Gdx.app.type == Application.ApplicationType.Android))

    init {
        for ((id, image) in resources.units) if (!image.preload) {
            byAppearance[image] = id
            for (key in image.projectileImages.keys) {
                // One entry per type and key, even for aliases backed by different atlas groups.
                projectileOwners.getOrPut(key) { ArrayList() }.add(id)
            }
        }
    }

    fun ensureAppearance(image: UnitAppearance, batch: SpriteBatch) {
        byAppearance[image]?.let { target.ensure(it, batch) }
    }

    fun ensureProjectiles(frame: SandboxFrame, batch: SpriteBatch) {
        if (projectileOwners.isEmpty()) return
        val shots = frame.observation.projectiles
        for (i in shots.indices) {
            val key = shots[i].appearance.imageKey ?: continue
            val hosts = projectileOwners[key] ?: continue
            for (j in hosts.indices) target.ensure(hosts[j], batch)
        }
    }

    fun touch(id: String) { owners[id]?.let(budget::touch) }

    fun loadSpawns() {
        // Co-pack initially spawned variants sharing their body sheet, retaining a single draw for a shared rig.
        val initial = resources.units.filterValues { !it.preload && it.spawned }
        for (group in initial.keys.groupBy { initial.getValue(it).imagePath }.values) loadGroup(group)
    }

    fun load(id: String) {
        if (resources.units[id]?.preload == false) loadGroup(listOf(id))
    }

    private fun loadGroup(ids: List<String>) {
        val key = ids.first()
        val images = ids.associateWith { resources.units.getValue(it).copy(preload = true) }
        val group = resources.withUnits(images)
        val part = BattlefieldAtlasStore()
        try {
            upload(group, part)
        } catch (failure: Throwable) {
            part.dispose()?.let(failure::addSuppressed)
            throw failure
        }
        val pages = listOfNotNull(part.unitAtlas, part.iconAtlas)
        var size = 0L
        for (page in pages) for (texture in page.textures) size += texture.width * 4L * texture.height
        for (texture in part.ownedTextures) size += texture.width * 4L * texture.height
        // Particles keep the original arrays even if another unit later binds the same strip.
        // Their draw pass reads logical width before submitting a sprite. Pin the physical owner.
        fun track(frames: Array<TextureRegion>) {
            for (index in frames.indices) {
                val region = frames[index]
                val w = region.regionWidth
                val h = region.regionHeight
                frames[index] = object : TextureRegion(region) {
                    override fun getRegionWidth(): Int {
                        budget.touch(key)
                        return w
                    }
                    override fun getRegionHeight() = h
                }
            }
        }
        for (strip in part.strips.values) track(strip)
        for (row in part.bursts) track(row)
        parts[key] = part
        for (id in ids) owners[id] = key
        if (images.values.any { it.visuals?.effects?.isNotEmpty() == true }) {
            particleOwners.add(key)
            target.spark = part.spark
            if (part.bursts.isNotEmpty()) target.bursts = part.bursts
        }
        target.extraAtlases.addAll(pages)
        target.ownedTextures.addAll(part.ownedTextures)
        target.unitAtlasPageCount += part.unitAtlasPageCount
        target.iconAtlasPageCount += part.iconAtlasPageCount
        target.standaloneEntityTextureCount += part.standaloneEntityTextureCount
        target.shadowPixmapDecodeCount += part.shadowPixmapDecodeCount
        target.decoded.addAll(part.decoded)
        bind(part, true)
        budget.add(key, size) {
            parts.remove(key)
            for (id in ids) owners.remove(id)
            if (particleOwners.remove(key) && !closing) {
                val remaining = particleOwners.lastOrNull()?.let(parts::get)
                target.spark = remaining?.spark ?: checkNotNull(originalSpark)
                target.bursts = remaining?.bursts?.takeIf { it.isNotEmpty() } ?: originalBursts
            }
            target.extraAtlases.removeAll(pages)
            target.ownedTextures.removeAll(part.ownedTextures.toSet())
            target.unitAtlasPageCount -= part.unitAtlasPageCount
            target.iconAtlasPageCount -= part.iconAtlasPageCount
            target.standaloneEntityTextureCount -= part.standaloneEntityTextureCount
            if (!closing) {
                bind(part, false)
                if (part.special.isNotEmpty()) specialDirty = true
            }
            part.dispose()?.let { throw it }
        }
        bindSpecial(part)
    }

    private fun bindSpecial(part: BattlefieldAtlasStore) {
        if (part.special.isNotEmpty()) for (id in part.units.keys) {
            effects.loadResources(resources, id) { part.special.getValue(it.toAbsolutePath().normalize()) }
        }
    }

    private fun bind(part: BattlefieldAtlasStore, install: Boolean) {
        fun <K,V> update(dst: MutableMap<K,V>, src: Map<K,V>) {
            if (install) dst.putAll(src) else for (k in src.keys) dst.remove(k)
        }
        fun <K,V: Any> shared(original: Map<K,V>, table: (BattlefieldAtlasStore) -> MutableMap<K,V>) {
            val dst = table(target)
            for ((key, value) in table(part)) {
                if (install) dst[key] = value
                else if (dst[key] === value) {
                    val prior = parts.values.lastOrNull { key in table(it) }?.let { table(it)[key] } ?: original[key]
                    if (prior == null) dst.remove(key) else dst[key] = prior
                }
            }
        }
        shared(originalStrips) { it.strips }
        shared(originalBeams) { it.beamImages }
        shared(originalTrails) { it.trailImages }
        update(target.units, part.units)
        update(target.bodies, part.bodies)
        update(target.compositeUnitIcons, part.compositeUnitIcons)
        update(target.turrets, part.turrets)
        update(target.namedTurrets, part.namedTurrets)
        update(target.corpses, part.corpses)
        update(target.backs, part.backs)
        update(target.legs, part.legs)
        update(target.feet, part.feet)
        update(target.rotors, part.rotors)
        update(target.shadows, part.shadows)
        update(target.shadowAlphas, part.shadowAlphas)
        update(target.shields, part.shields)
        update(target.wings, part.wings)
    }

    fun particlesDrawn() { sampled = true }

    fun endFrame(particlesActive: Boolean = false) {
        // A suspended battlefield skips the particle pass. Defer eviction but still advance the frame.
        budget.endFrame(trim = !particlesActive || sampled)
        sampled = false
        if (specialDirty) {
            effects.loadResources(resources) { target.special.getValue(it.toAbsolutePath().normalize()) }
            for (part in parts.values) bindSpecial(part)
            specialDirty = false
        }
    }

    override fun close() {
        closing = true
        try { budget.clear() } finally { effects.clear() }
    }
}
