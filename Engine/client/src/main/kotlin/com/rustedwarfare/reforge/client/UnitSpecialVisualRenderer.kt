package com.rustedwarfare.reforge.client

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.VisibleProjectile
import com.rustedwarfare.reforge.core.sim.VisibleUnitWeapon
import java.nio.file.Path
import kotlin.math.cos
import kotlin.math.sin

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
 * Isolated helper renderer for unit/projectile special sprites so `SandboxGraphics` tactical wireframe
 * and screen routing classes stay isolated:
 * 1. Directional & isotropic shield overlay (`ShieldProfile.directional`)
 * 2. Turret charge/glow warmup sprites (`chargeEffectImage`)
 * 3. Hover/deployed mirrored wing-arm/door attachments (`arm1` / `arm2`)
 * 4. Custom projectile sprites (`ProjectileAppearance.imageKey`)
 */
internal class UnitSpecialVisualRenderer(private val projection: MapProjection) {
    private val chargeRegions = mutableMapOf<Path, TextureRegion>()
    private val projectileRegionsByKey = mutableMapOf<String, TextureRegion>()
    private val projectileRegionsByPath = mutableMapOf<Path, TextureRegion>()

    fun loadResources(resources: SandboxRenderResources, loadTexture: (Path) -> Texture) {
        chargeRegions.clear()
        projectileRegionsByKey.clear()
        projectileRegionsByPath.clear()
        for ((_, appearance) in resources.units) {
            for ((_, weapon) in appearance.weaponImages) {
                val path = SpecialVisualEffects.resolveEffectPath(weapon.chargeEffectImagePath, resources.sharedEffects)
                    ?: continue
                chargeRegions.getOrPut(path) { TextureRegion(loadTexture(path)) }
            }
            for ((key, rawPath) in appearance.projectileImages) {
                val path = SpecialVisualEffects.resolveEffectPath(rawPath, resources.sharedEffects) ?: continue
                val region = projectileRegionsByPath.getOrPut(path) { TextureRegion(loadTexture(path)) }
                projectileRegionsByKey[key] = region
                rawPath.fileName?.toString()?.let { projectileRegionsByKey[it] = region }
                path.fileName?.toString()?.let { projectileRegionsByKey[it] = region }
            }
        }
        for ((id, path) in resources.sharedEffects) {
            val region = projectileRegionsByPath.getOrPut(path) { TextureRegion(loadTexture(path)) }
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

    fun drawHoverArms(
        batch: SpriteBatch,
        unit: UnitObservation,
        definition: UnitAppearance,
        wings: Map<Pair<String, UnitImageSlot>, TextureRegion>,
    ) {
        if (!unit.alive || unit.nuclearDoors != null || unit.amphibiousJet != null) return
        val center = unit.displayedBodyPosition()
        if (definition.arms.isNotEmpty()) {
            val forwardAngle = Math.toRadians(unit.heading)
            val sideAngle = Math.toRadians(unit.heading + 90.0)
            for (arm in definition.arms) {
                if (arm.hidden) continue
                val region = wings[unit.typeId to arm.slot] ?: continue
                val size = definition.drawSize(arm.slot, region.regionWidth, region.regionHeight)
                val w = (size.width * projection.scale).toFloat()
                val h = (size.height * projection.scale).toFloat()
                val worldX = center.x + sin(forwardAngle) * arm.y + sin(sideAngle) * arm.x
                val worldY = center.y - cos(forwardAngle) * arm.y - cos(sideAngle) * arm.x
                batch.draw(
                    region,
                    projection.x(worldX) - w / 2f,
                    projection.y(worldY) - h / 2f,
                    w / 2f,
                    h / 2f,
                    w,
                    h,
                    1f,
                    1f,
                    -(unit.heading + arm.drawDirOffset).toFloat(),
                )
            }
            return
        }
        val arm1 = wings[unit.typeId to UnitImageSlot.ARM1]
        val arm2 = wings[unit.typeId to UnitImageSlot.ARM2]
        if (arm1 == null && arm2 == null) return
        val sideAngle = Math.toRadians(unit.heading + 90.0)
        val lateral = definition.displayRadius * 0.48
        for ((slot, region, sign) in listOfNotNull(
            arm1?.let { Triple(UnitImageSlot.ARM1, it, -1.0) },
            arm2?.let { Triple(UnitImageSlot.ARM2, it, 1.0) },
        )) {
            val size = definition.drawSize(slot, region.regionWidth, region.regionHeight)
            val w = (size.width * projection.scale).toFloat()
            val h = (size.height * projection.scale).toFloat()
            val worldX = center.x + sin(sideAngle) * lateral * sign
            val worldY = center.y - cos(sideAngle) * lateral * sign
            batch.draw(
                region,
                projection.x(worldX) - w / 2f,
                projection.y(worldY) - h / 2f,
                w / 2f,
                h / 2f,
                w,
                h,
                1f,
                1f,
                -unit.heading.toFloat(),
            )
        }
    }

    fun drawWeaponChargeEffects(
        batch: SpriteBatch,
        unit: UnitObservation,
        definition: UnitAppearance,
        weapons: List<VisibleUnitWeapon>,
        resources: SandboxRenderResources,
        tintR: Float,
        tintG: Float,
        tintB: Float,
        unitAlpha: Float,
        disablePlayerColor: () -> Unit,
    ) {
        if (!unit.alive || weapons.isEmpty()) return
        val verticalShift = if (unit.energy != null || unit.mechPose != null || unit.attachment != null) unit.height else 0.0
        var shaderDisabled = false
        for (weaponState in weapons) {
            val warmup = weaponState.warmup ?: continue
            if (warmup <= 0.0) continue
            val weaponApp = definition.weaponImages[weaponState.weaponName] ?: continue
            if (weaponApp.maxWarmup <= 0.0) continue
            val path = SpecialVisualEffects.resolveEffectPath(weaponApp.chargeEffectImagePath, resources.sharedEffects)
                ?: continue
            val region = chargeRegions[path] ?: continue
            if (!shaderDisabled) {
                disablePlayerColor()
                shaderDisabled = true
            }
            val frac = (warmup / weaponApp.maxWarmup).coerceIn(0.0, 1.0).toFloat()
            val glowScale = 0.35f + 0.65f * frac
            val w = (region.regionWidth * weaponApp.imageScale * projection.scale * glowScale).toFloat()
            val h = (region.regionHeight * weaponApp.imageScale * projection.scale * glowScale).toFloat()
            val mx = projection.x(weaponState.muzzle.x)
            val my = projection.y(weaponState.muzzle.y - verticalShift)
            batch.setColor(1f, 1f, 1f, (0.35f + 0.65f * frac).coerceIn(0f, 1f))
            batch.draw(
                region,
                mx - w / 2f,
                my - h / 2f,
                w / 2f,
                h / 2f,
                w,
                h,
                1f,
                1f,
                -weaponState.turretHeading.toFloat(),
            )
        }
        if (shaderDisabled) {
            batch.setColor(tintR, tintG, tintB, unitAlpha)
        }
    }

    fun drawShield(
        batch: SpriteBatch,
        unit: UnitObservation,
        definition: UnitAppearance,
        shields: Map<String, TextureRegion>,
        disablePlayerColor: () -> Unit,
    ) {
        val drawing = ShieldPresentation.image(unit, shields) ?: return
        disablePlayerColor()
        val shield = drawing.resource
        val shieldSize = definition.drawSize(UnitImageSlot.SHIELD, shield.regionWidth, shield.regionHeight)
        val sw = (shieldSize.width * projection.scale).toFloat()
        val sh = (shieldSize.height * projection.scale).toFloat()
        val center = unit.displayedBodyPosition()
        val sx = projection.x(center.x) - sw / 2f
        val sy = projection.y(center.y) - sh / 2f
        batch.setColor(1f, 1f, 1f, drawing.opacity)
        if (definition.directionalShield) {
            batch.draw(shield, sx, sy, sw / 2f, sh / 2f, sw, sh, 1f, 1f, -unit.heading.toFloat())
        } else {
            batch.draw(shield, sx, sy, sw, sh)
        }
        batch.color = Color.WHITE
    }

    fun drawProjectileSprites(batch: SpriteBatch, frame: SandboxFrame) {
        for (projectile in frame.observation.projectiles) {
            if (projectile.beam != null) continue
            val region = resolveProjectileRegion(projectile.appearance.imageKey) ?: continue
            val w = (region.regionWidth * projection.scale).toFloat()
            val h = (region.regionHeight * projection.scale).toFloat()
            val x = projection.x(projectile.position.x)
            val y = projection.y(projectile.position.y) + (projectile.height * projection.scale).toFloat()
            batch.color = Color.WHITE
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
