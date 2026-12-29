package com.rustedwarfare.reforge.client.render
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.rustedwarfare.reforge.core.sim.VisibleProjectile
import java.nio.file.Path
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Canonical registry of special visual effect slots introduced for Phase VI-B composite & experimental units:
 * - Four turret charge/glow textures (`lighting_charge.png`, `lighting_charge2.png`, `laser_tank_charge.png`, `light_25.png`)
 * - Directional shield texture (`experimental_hovertank_shield.png`)
 */
object SpecialVisualEffects {
    const val LIGHTING_CHARGE = "p6b-shared-lighting-charge"
    const val LIGHTING_CHARGE2 = "p6b-shared-lighting-charge2"
    const val LASER_TANK_CHARGE = "p6b-laser-tank-laser-tank-charge"
    const val LIGHT_25 = "p6b-shared-light-25"
    const val DIRECTIONAL_SHIELD = "p6b-experimental-hovertank-shield"

    val CHARGE_EFFECT_IDS: List<String> = listOf(
        LIGHTING_CHARGE,
        LIGHTING_CHARGE2,
        LASER_TANK_CHARGE,
        LIGHT_25,
    )

    val ALL_EFFECT_IDS: List<String> = CHARGE_EFFECT_IDS + listOf(DIRECTIONAL_SHIELD)

    private val FILE_STEM_TO_EFFECT_ID: Map<String, String> = mapOf(
        "lighting_charge" to LIGHTING_CHARGE,
        "shared-lighting-charge" to LIGHTING_CHARGE,
        "p6b-shared-lighting-charge" to LIGHTING_CHARGE,
        "lighting_charge2" to LIGHTING_CHARGE2,
        "shared-lighting-charge2" to LIGHTING_CHARGE2,
        "p6b-shared-lighting-charge2" to LIGHTING_CHARGE2,
        "laser_tank_charge" to LASER_TANK_CHARGE,
        "laser-tank-laser-tank-charge" to LASER_TANK_CHARGE,
        "p6b-laser-tank-laser-tank-charge" to LASER_TANK_CHARGE,
        "light_25" to LIGHT_25,
        "shared-light-25" to LIGHT_25,
        "p6b-shared-light-25" to LIGHT_25,
        "experimental_hovertank_shield" to DIRECTIONAL_SHIELD,
        "experimental-hovertank-shield" to DIRECTIONAL_SHIELD,
        "p6b-experimental-hovertank-shield" to DIRECTIONAL_SHIELD,
    )

    fun extractFromOutputs(outputs: Map<String, Path>): Map<String, Path> =
        ALL_EFFECT_IDS.mapNotNull { id -> outputs[id]?.let { id to it } }.toMap()

    fun canonicalEffectId(rawName: String?): String? {
        if (rawName.isNullOrBlank()) return null
        val cleaned = rawName.lowercase()
            .replace('\\', '/')
            .substringAfterLast('/')
            .substringAfterLast(':')
            .substringBeforeLast('.')
        return FILE_STEM_TO_EFFECT_ID[cleaned]
    }

    fun resolveEffectPath(declaredPath: Path?, sharedEffects: Map<String, Path>): Path? {
        val effectId = canonicalEffectId(declaredPath?.fileName?.toString())
        return effectId?.let { sharedEffects[it] } ?: declaredPath
    }
}

/**
 * Isolated helper renderer for unit/projectile special sprites backed by the shared runtime atlas
 * (`ENG-P021-005`):
 * 1. Directional & isotropic shield overlay (`ShieldProfile.directional`)
 * 2. Turret charge/glow warmup sprites (`chargeEffectImage`)
 * 3. Custom projectile sprites (`ProjectileAppearance.imageKey`)
 */
internal class UnitSpecialVisualRenderer(private val projection: MapProjection) {
    private val chargeRegions = mutableMapOf<Path, TextureRegion>()
    private val projectileRegionsByKey = mutableMapOf<String, TextureRegion>()
    private val projectileRegionsByPath = mutableMapOf<Path, TextureRegion>()

    private fun normalize(path: Path): Path = path.toAbsolutePath().normalize()

    fun loadResources(resources: SandboxRenderResources, only: String? = null, resolveRegion: (Path) -> TextureRegion) {
        if (only == null) clear()
        for ((id, appearance) in resources.units) {
            if (if (only == null) !appearance.preload else only != id) continue
            for ((_, weapon) in appearance.weaponImages) {
                val path = SpecialVisualEffects.resolveEffectPath(weapon.chargeEffectImagePath, resources.sharedEffects)
                    ?: continue
                val norm = normalize(path)
                val region = chargeRegions.getOrPut(norm) { resolveRegion(norm) }
                chargeRegions.putIfAbsent(path, region)
                weapon.chargeEffectImagePath?.let { raw -> chargeRegions.putIfAbsent(raw, region) }
            }
            for ((key, rawPath) in appearance.projectileImages) {
                val path = SpecialVisualEffects.resolveEffectPath(rawPath, resources.sharedEffects) ?: continue
                val norm = normalize(path)
                val region = projectileRegionsByPath.getOrPut(norm) { resolveRegion(norm) }
                projectileRegionsByKey[key] = region
                rawPath.fileName?.toString()?.let { projectileRegionsByKey[it] = region }
                path.fileName?.toString()?.let { projectileRegionsByKey[it] = region }
            }
        }
        if (only != null) return
        for ((id, path) in resources.sharedEffects) {
            val norm = normalize(path)
            val region = projectileRegionsByPath.getOrPut(norm) { resolveRegion(norm) }
            chargeRegions.putIfAbsent(norm, region)
            chargeRegions.putIfAbsent(path, region)
            projectileRegionsByKey.putIfAbsent(id, region)
        }
    }

    private fun resolveProjectileRegion(imageKey: String?): TextureRegion? {
        if (imageKey == null) return null
        return projectileRegionsByKey[imageKey]
            ?: SpecialVisualEffects.canonicalEffectId(imageKey)?.let(projectileRegionsByKey::get)
    }

    fun hasProjectileSprite(projectile: VisibleProjectile): Boolean =
        projectile.beam == null && resolveProjectileRegion(projectile.appearance.imageKey) != null

    /** Draws one pre-projected weapon warmup charge glow inside sub-pass C (no shader, zero Path.normalize()). */
    fun drawProjectedChargeEffect(batch: SpriteBatch, effect: UnitSceneProjector.ProjectedChargeEffect) {
        val region = chargeRegions[effect.effectPath] ?: chargeRegions[normalize(effect.effectPath)]?.also {
            chargeRegions[effect.effectPath] = it
        } ?: return
        val w = (region.regionWidth * effect.imageScale * projection.scale * effect.glowScale).toFloat()
        val h = (region.regionHeight * effect.imageScale * projection.scale * effect.glowScale).toFloat()
        batch.setColor(1f, 1f, 1f, effect.alpha)
        batch.draw(
            region,
            effect.x - w / 2f,
            effect.y - h / 2f,
            w / 2f,
            h / 2f,
            w,
            h,
            1f,
            1f,
            effect.rotation,
        )
    }

    /** Draws one pre-projected directional or isotropic shield inside sub-pass C (no shader). */
    fun drawProjectedShield(
        batch: SpriteBatch,
        unitTypeId: String,
        definition: UnitAppearance,
        shieldProj: UnitSceneProjector.ProjectedShield,
        shields: Map<String, TextureRegion>,
    ) {
        val shield = shields[unitTypeId] ?: return
        val shieldSize = definition.drawSize(UnitImageSlot.SHIELD, shield.regionWidth, shield.regionHeight)
        val sw = (shieldSize.width * projection.scale).toFloat()
        val sh = (shieldSize.height * projection.scale).toFloat()
        val sx = shieldProj.x - sw / 2f
        val sy = shieldProj.y - sh / 2f
        batch.setColor(1f, 1f, 1f, shieldProj.opacity)
        if (shieldProj.directional) {
            batch.draw(shield, sx, sy, sw / 2f, sh / 2f, sw, sh, 1f, 1f, shieldProj.rotation)
        } else {
            batch.draw(shield, sx, sy, sw, sh)
        }
    }

    fun drawProjectileSprites(
        batch: SpriteBatch,
        frame: SandboxFrame,
        viewportBounds: ViewportWorldBounds? = null,
    ) {
        val projectiles = frame.observation.projectiles
        if (projectiles.isEmpty()) return
        batch.color = Color.WHITE
        for (i in 0 until projectiles.size) {
            val projectile = projectiles[i]
            if (projectile.beam != null) continue
            val cullPad = projectile.height.coerceAtLeast(0.0) + 128.0
            if (viewportBounds != null && !viewportBounds.containsPoint(projectile.position.x, projectile.position.y, cullPad)) {
                continue
            }
            val region = resolveProjectileRegion(projectile.appearance.imageKey) ?: continue
            val w = (region.regionWidth * projection.scale).toFloat()
            val h = (region.regionHeight * projection.scale).toFloat()
            val x = projection.x(projectile.position.x)
            val y = projection.y(projectile.position.y) + (projectile.height * projection.scale).toFloat()
            batch.draw(
                region,
                x - w / 2f,
                y - h / 2f,
                w / 2f,
                h / 2f,
                w,
                h,
                1f,
                1f,
                -projectile.heading.toFloat(),
            )
        }
    }

    fun clear() {
        chargeRegions.clear()
        projectileRegionsByKey.clear()
        projectileRegionsByPath.clear()
    }
}
