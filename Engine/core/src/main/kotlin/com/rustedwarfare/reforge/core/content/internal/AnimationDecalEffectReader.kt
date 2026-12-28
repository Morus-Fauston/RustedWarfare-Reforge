package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*

internal class AnimationDecalEffectReader(private val reader: CoreUnitSectionReader, private val schema: CustomUnitSchema) {
    companion object {
        // Sparse timestamps retain single-precision visual timing without per-tick storage.
        private val MAX_POSE_TICK = Int.MAX_VALUE.toFloat()
        val actionKeys = setOf("playAnimation", "alsoPlayAnimation", "spawnEffects", "alsoPlayEffect")
        val graphics = setOf("scaleImagesTo", "scaleTurretImagesTo") + listOf("idle","moving","attack").flatMap { mode ->
            listOf("start","end","speed","pingPong").map { "animation_${mode}_$it" }
        }
        val jitter = setOf("dirOffsetRandom","lifeRandom","xOffsetRelativeRandom","yOffsetRelativeRandom",
            "xSpeedRelativeRandom","ySpeedRelativeRandom","hSpeedRandom","hOffsetRandom","animateFrameSpeedRandom",
            "xSpeedAbsoluteRandom","ySpeedAbsoluteRandom","xOffsetAbsoluteRandom","yOffsetAbsoluteRandom",
            "scaleFromRandom","scaleToRandom","scaleRandom","frameIndexRandom","animateFrameStartRandomAdd","dirSpeedRandom")
        val effectsFields = jitter + setOf("stripIndex","frameIndex","animateFrameStart","animateFrameEnd",
            "animateFrameSpeed","animateFramePingPong","animateFrameLooping","frame_width","frame_height")
        val track = Regex("""(effect|arm\w+|leg\w+|body|turret\w+)_([0-9.]+s?)""")
        private val presets = setOf("small", "large", "smoke", "explosion", "smallExplosion", "largeExplosion",
            "resourcePoolSmoke", "shockwave", "light", "spark", "fire", "true", "flame", "normal", "big",
            "smallExplosion2", "largeExplosion2", "dust", "lavaPebble", "explosionLarge", "explosionSmall")
    }

    private val native = ContentPackReadSession.current()?.nativeMod == true
    private val rows = reader.loaded.values
    private val effects = linkedMapOf<String, VisualEffect>()
    private val hooks = linkedMapOf<String, List<String>>()
    private val actions = linkedMapOf<String, String>()
    private val parts = mutableMapOf("body" to reader.integer("graphics","total_frames",1,positive = true))
    private fun sections(prefix: String) = rows.keys.filter { it.startsWith(prefix + "_") }
    private fun bad(s: String, key: String, reason: String): Nothing =
        reader.invalid(ContentErrorCode.BAD_REFERENCE, s, key, rows[s]?.get(key), reason)

    private inner class Row(val s: String) {
        val name = s.substringAfter('_')
        val row = rows.getValue(s)
        fun number(key: String, default: Float = 0f, signed: Boolean = true): Float =
            reader.number(s,key,default.toDouble(),signed = signed).toFloat().also {
                if (!it.isFinite() || kotlin.math.abs(it) > 1e6f) bad(s,key,"Invalid visual value")
            }
        fun alpha() = if (native) number("alpha",1f).coerceIn(0f,1f) else number("alpha",1f).also { if (it !in 0f..1f) bad(s,"alpha","Invalid opacity") }
        fun flag(key: String, default: Boolean = false) = reader.optionalBoolean(s,key,default)
        fun time(key: String, default: Float = 0f): Float {
            val raw = row[key] ?: return default
            val value = raw.removeSuffix("s").toFloatOrNull() ?: bad(s,key,"Invalid visual time")
            val ticks = if (raw.endsWith('s')) value * 60f else value
            if (native && key == "life" && ticks.isFinite() && ticks <= 0f) return 1f
            if (ticks !in 0f..1e6f) bad(s,key,"Invalid visual time")
            return ticks
        }
        fun image(key: String, value: String = reader.required(s,key)): SpriteStrip {
            val original = row.put(key,value)
            val path = try { reader.resolveImage(s,key)!! } finally {
                if (original != null) row[key] = original else row.remove(key)
            }
            val count = reader.integer(s, if ("totalFrames" in row) "totalFrames" else "total_frames",1,positive = true)
            val size = readPngMetadataInSession(path,reader.validatePath,allowIndexed = true,allowGrayAlpha = true)
            if ("frame_width" in row || "frame_height" in row) {
                val width = reader.integer(s,"frame_width",size.width,positive = true)
                val height = reader.integer(s,"frame_height",size.height,positive = true)
                val frames = (size.width / width).toLong() * (size.height / height)
                if (size.width % width != 0 || size.height % height != 0 || frames !in 1..16384)
                    bad(s,key,"Invalid sprite grid")
                return SpriteStrip(path,frames.toInt(),size.width / width)
            }
            if (count > 16384 || size.width % count != 0 && !(native && s.startsWith("effect_"))) bad(s,key,"Invalid sprite frame width")
            return SpriteStrip(path,count)
        }
        fun limb(first: Row?): VisualLimb {
            fun inherited(key: String): SpriteStrip? = when {
                row[key].equals("NONE",true) -> null
                key in row -> image(key)
                first == null || key != "image_leg" && key != "image_foot" -> null
                key in rows["core"].orEmpty() -> Row("core").image(key)
                key in first.row && !first.row[key].equals("NONE",true) -> first.image(key)
                else -> null
            }
            val shaft = inherited("image_leg")
            val end = if (reader.isBlankArm(s,"image_end")) null else inherited("image_end") ?: inherited("image") ?: inherited("image_foot") ?: shaft
                ?: if (native && s.startsWith("leg_")) null else bad(s,"image_end","Missing limb image")
            val id = s.substringBefore('_') + name
            parts[id] = end?.frames ?: 1
            return VisualLimb(id,end,shaft?.takeUnless { it === end },
                number("x"),number("y"),number("attach_x"),number("attach_y"),number("drawDirOffset"),
                number("imageScale",1f,false),if (flag("hidden")) 0f else alpha(),
                flag("drawUnderUnits",s.startsWith("leg_")) && !flag("drawOverBody"),flag("teamColors",true))
        }
        fun decal(): VisualDecal {
            val layer = row["layer"] ?: "afterBody"
            val z = DecalLayer.entries.firstOrNull { it.name.replace("_","").equals(layer,true) }
                ?: bad(s,"layer","Unknown decal layer")
            val anchor = row["basePositionFromTurret"]?.let { "turret" + it.removePrefix("turret_") }
                ?: row["basePositionFromLegEnd"]?.replace("_","") ?: "body"
            if (anchor !in parts) bad(s,if (anchor.startsWith("turret")) "basePositionFromTurret"
                else "basePositionFromLegEnd","Missing anchor")
            val images = buildList {
                if ("image" in row) add(image("image"))
                row["imageStack"]?.split(',')?.forEach { entry ->
                    val count = if ('*' in entry) entry.substringAfter('*').trim().toIntOrNull() ?: 0 else 1
                    if (count !in 1..64 || size + count > 64) bad(s,"imageStack","Invalid stack size")
                    val strip = image("imageStack",entry.substringBefore('*').trim())
                    repeat(count) { add(strip) }
                }
            }
            if (images.isEmpty()) bad(s,"image","Empty decal")
            val frame = row["frame"]?.let { reader.integer(s,"frame") }
            if (frame != null && images.any { frame !in 0 until it.frames }) bad(s,"frame","Invalid frame")
            val condition = row["isVisible"]?.let {
                try { LogicBoolean.compile(it,schema) } catch (error: IllegalArgumentException) {
                    bad(s,"isVisible",error.message ?: "Expected boolean")
                }
            }
            val expressions = mutableMapOf<String, LogicNode>()
            fun scalar(key: String): Float {
                val raw = row[key] ?: return 1f
                if (!native || raw.toFloatOrNull() != null)
                    return if (key == "alpha") alpha() else number(key,1f,native)
                expressions[key] = try {
                    LogicBoolean.compile(raw, schema, LogicType.NUMBER)
                } catch (error: IllegalArgumentException) {
                    bad(s,key,error.message ?: "Expected number")
                }
                return 1f
            }
            return VisualDecal(images,z,number("order"),condition,flag("onlyWhileAlive"),flag("onlyOnNonPreview"),anchor,
                number("xOffsetRelative"),number("yOffsetRelative"),number("xOffsetAbsolute"),number("yOffsetAbsolute"),
                number("dirOffset"),scalar("imageScale"),scalar("alpha"),flag("teamColors"),frame,
                scalar("imageScaleX"),scalar("imageScaleY"),expressions)
        }

        fun refs(key: String, value: String? = row[key]): List<String> = buildList {
            for (raw in value?.split(',').orEmpty()) {
                val item = raw.trim()
                if (item.equals("none",true) || item == "false") continue
                val count = if ('*' in item) item.substringAfter('*').toIntOrNull() ?: 0 else 1
                if (count !in 1..64 || size + count > 64) bad(s,key,"Invalid emission count")
                val token = item.substringBefore('*').trim()
                val requested = if (token.startsWith("CUSTOM:",true) || token.startsWith("CUSTOM|",true))
                    token.drop(7).trim() else token
                val id = if (!native || "effect_$requested" in rows) requested else
                    sections("effect").singleOrNull { it.substringAfter('_').equals(requested,true) }?.substringAfter('_')
                        ?: presets.firstOrNull { it.equals(requested,true) } ?: requested
                if ("effect_$id" !in rows) {
                    if (token != requested || id !in presets) bad(s,key,"Unknown effect $id")
                    effects.putIfAbsent(id, if (id.contains("smoke",true)) VisualEffect(rgb = 0xbbc6ca) else VisualEffect())
                }
                repeat(count) { add(id) }
            }
        }

        private fun sequence(strip: SpriteStrip?): EffectFrames? {
            if (row.keys.none { it in effectsFields }) return null
            val base = reader.integer(s,"frameIndex",0)
            val start = reader.integer(s,"animateFrameStart",base)
            val end = reader.integer(s,"animateFrameEnd",if ("animateFrameStart" in row) (strip?.frames ?: 32)-1 else start)
            if (start < 0 || end < start || end >= (strip?.frames ?: 256)) bad(s,"animateFrameEnd","Invalid effect sequence")
            return EffectFrames(row["stripIndex"],start,end,number("animateFrameSpeed",1f,false),
                flag("animateFramePingPong"),flag("animateFrameLooping"),
                row.keys.filter { it in jitter }.associateWith { kotlin.math.abs(number(it,0f,native)) })
        }

        fun effect(): VisualEffect {
            val color = (row["color"] ?: "ffffff").removePrefix("#").removePrefix("0x")
            val rgb = color.toLongOrNull(16)?.takeIf { color.length == 6 || color.length == 8 }
                ?: bad(s,"color","Expected RGB or ARGB")
            val life = time("life",30f)
            if (life <= 0f) bad(s,"life","Expected positive duration")
            val strip = row["image"]?.let { image("image") }
            return VisualEffect(strip,life,number("scaleFrom",1f,false),
                number("scaleTo",1f,false),alpha() * (if (color.length == 8) (rgb shr 24) / 255f else 1f),
                rgb.toInt() and 0xffffff,time("fadeInTime"),flag("fadeOut",true),number("xOffsetRelative"),
                number("yOffsetRelative"),number("xSpeedRelative"),number("ySpeedRelative"),number("hSpeed"),
                number("dirOffset"),flag("attachedToUnit"),flag("drawUnderUnits"),refs("alsoEmitEffects"),sequence(strip))
        }

        fun clip(): VisualClip {
            val states = row["onActions"]?.split(',')?.map { it.trim().lowercase() }?.toSet().orEmpty()
            val cues = mutableListOf<EffectCue>()
            val multiplier = number("KeyframeTimeScale",1f,false)
            if (multiplier <= 0f) bad(s,"KeyframeTimeScale","Expected positive time scale")
            val tracks = linkedMapOf<Pair<String,String>,MutableList<KeyPoint>>()
            fun append(key: String, part: String, channel: String, t: Float, v: Float) {
                val frames = parts[part] ?: bad(s,key,"Unknown part $part")
                val height = channel == "height" && (part.startsWith("arm") || part.startsWith("leg"))
                if (!height && channel !in listOf("x","y","dir","frame","scale","alpha") || !v.isFinite() || t * multiplier !in 0f..MAX_POSE_TICK ||
                    channel == "frame" && (v % 1f != 0f || v < 0f || v >= frames) ||
                    channel == "scale" && v < 0f || channel == "alpha" && v !in 0f..1f) bad(s,key,"Invalid channel or value")
                val points = tracks.getOrPut(part to channel) { mutableListOf() }
                if (points.any { it.time == t * multiplier }) bad(s,key,"Duplicate keyframe")
                points.add(KeyPoint(t * multiplier,v))
            }
            for ((key,value) in row) {
                val match = track.matchEntire(key) ?: continue
                val (part,raw) = match.destructured
                val t = raw.removeSuffix("s").toFloatOrNull()?.times(if (raw.endsWith('s')) 60f else 1f)
                    ?: bad(s,key,"Invalid time")
                if (!value.startsWith('{') || !value.endsWith('}')) bad(s,key,"Expected keyframe object")
                if (part == "effect") {
                    val params = value.drop(1).dropLast(1).split(',').associate {
                        it.substringBefore(':').trim() to it.substringAfter(':').trim()
                    }
                    fun offset(axis: String) = params[axis]?.let { it.toFloatOrNull()?.takeIf(Float::isFinite)
                        ?: bad(s,key,"Invalid emission offset") } ?: 0f
                    val names = refs(key,params["name"] ?: bad(s,key,"Missing effect"))
                    if (t * multiplier !in 0f..MAX_POSE_TICK) bad(s,key,"Invalid emission time")
                    cues.add(EffectCue(t * multiplier,names,offset("x"),offset("y")))
                    continue
                }
                for (entry in value.drop(1).dropLast(1).split(',')) {
                    val v = entry.substringAfter(':').trim().toFloatOrNull() ?: bad(s,key,"Invalid value")
                    append(key,part,entry.substringBefore(':').trim(),t,v)
                }
            }
            if ("end" in row) {
                append("start","body","frame",0f,number("start"))
                val end = number("end")
                append("end","body","frame",time("speed",1f) * kotlin.math.abs(end-number("start")),end)
            }
            if (tracks.isEmpty() && cues.isEmpty()) bad(s,"onActions","Empty animation")
            val channels = tracks.map { (k,v) -> AnimationTrack(k.first,k.second,v.sortedBy { it.time }) }
            return VisualClip(name,states,channels,maxOf(channels.maxOfOrNull { it.keys.last().time } ?: 0f,
                cues.maxOfOrNull { it.time } ?: 0f,1f), flag("pingPong"),time("blendIn"),time("blendOut"),cues.sortedBy { it.time })
        }

        fun ranges(): List<VisualClip> = listOf("idle", "moving", "attack").mapNotNull { state ->
            val key = "animation_${state}_"
            if (row.keys.none { it.startsWith(key) }) return@mapNotNull null
            val start = reader.integer(s,key+"start",0)
            val end = reader.integer(s,key+"end",start)
            val duration = time(key+"speed",1f)
            val count = parts.getValue("body")
            if (duration <= 0f || end !in start until count || end - start >= 16384)
                bad(s,key+"end","Invalid animation range")
            val keys = (start..end).map { KeyPoint((it-start)*duration,it.toFloat()) }
            VisualClip(key,setOf(state),listOf(AnimationTrack("body","frame",keys)),
                (end-start+1)*duration,flag(key+"pingPong"),0f,0f)
        }

        fun action(clips: List<VisualClip>) {
            for (key in actionKeys) {
                val value = row[key] ?: continue
                if (key.endsWith("Animation")) {
                    if (clips.none { it.name == value }) bad(s,key,"Unknown animation")
                    actions[name] = value
                } else hooks["mod-action:$name"] = refs(key)
                row.remove(key)
                row.putIfAbsent("requireConditional","true")
            }
        }
    }

    fun read(): UnitVisuals? {
        val arms = sections("arm") + sections("leg")
        val ranges = if ("graphics" in rows) Row("graphics").ranges() else emptyList()
        val custom = ranges.isNotEmpty() || sections("animation").isNotEmpty() || sections("decal").isNotEmpty() || sections("effect").isNotEmpty()
        val actionRows = sections("action") + sections("hiddenAction")
        if (!native && !custom && actionRows.none { rows.getValue(it).keys.any(actionKeys::contains) }) return null
        val projectiles = mutableMapOf<String,String>()
        for (s in sections("turret")) {
            val row = Row(s)
            parts["turret" + row.name] = 1
            projectiles[row.name] = row.row["projectile"] ?: "1"
            if ("shoot_flame" in row.row) hooks["fire:" + row.name] = row.refs("shoot_flame")
        }
        for (s in sections("projectile")) {
            val row = Row(s)
            for (key in row.row.keys) if (key.startsWith("mutator") && key.endsWith("_changedExplodeEffect")) {
                val name = row.row.getValue(key).removePrefix("CUSTOM:").removePrefix("CUSTOM|")
                if ("effect_$name" !in rows) effects.putIfAbsent(name, VisualEffect(rgb = 0xb8ffff))
            }
            for (key in listOf("trailEffect","explodeEffect","effectOnCreate"))
                if (key in row.row) hooks["$key:" + row.name] = row.refs(key)
        }
        if (rows["core"]?.containsKey("effectOnDeath") == true) hooks["death"] = Row("core").refs("effectOnDeath")
        for (s in sections("effect")) effects[s.substringAfter('_')] = Row(s).effect()
        val legs = sections("leg")
        val first = legs.minByOrNull { it.substringAfter('_').toIntOrNull() ?: Int.MAX_VALUE }?.let(::Row)
        val extended = native && legs.any { "image_leg" !in rows.getValue(it) && "image_foot" !in rows.getValue(it) } ||
            arms.any { "total_frames" in rows.getValue(it) || "image" in rows.getValue(it) } ||
            legs.any { "image_end" in rows.getValue(it) }
        val limbs = if (extended || sections("animation").isNotEmpty() || sections("decal").isNotEmpty())
            arms.map { Row(it).limb(if (it.startsWith("leg_")) first else null) } else emptyList()
        val supported = setOf("idle","move","moving","attack","shoot","fire") +
            actionRows.map { it.substringAfter('_').lowercase() }
        val clips = sections("animation").map { section ->
            Row(section).clip().also { clip ->
                for (state in clip.states) if (state !in supported) bad(section,"onActions","Unknown animation action $state")
            }
        } + ranges
        for (s in actionRows) Row(s).action(clips)
        val layers = sections("decal").map { Row(it).decal() }.sortedWith(compareBy({ it.layer },{ it.order }))
        if (layers.size > 64) bad(sections("decal")[64],"layer","At most 64 conditional decals")
        val icons = linkedMapOf<String, java.nio.file.Path>()
        if (native) for (s in actionRows) {
            reader.resolveImage(s, "iconImage", optional = true)?.let { icons[s.substringAfter('_')] = it }
            rows.getValue(s).remove("iconImage")
        }
        val autoShadow = native && rows["graphics"]?.get("image_shadow").equals("AUTO", true)
        if (!autoShadow && icons.isEmpty() && limbs.isEmpty() && clips.isEmpty() && layers.isEmpty() &&
            effects.isEmpty() && hooks.isEmpty()) return null
        return UnitVisuals(limbs,clips,layers,effects.toMap(),actions.toMap(),hooks.toMap(),projectiles.toMap(),icons,autoShadow)
    }
}
