package com.rustedwarfare.reforge.client.session
import com.badlogic.gdx.graphics.Color
import com.rustedwarfare.reforge.client.render.BuildingGhostProjection
import com.rustedwarfare.reforge.client.render.BuildingGhostProjection.GhostTint
import com.badlogic.gdx.graphics.glutils.ShaderProgram
import kotlin.math.abs
import kotlin.math.max
import com.rustedwarfare.reforge.client.*

/**
 * 固定 10 色对局玩家色板与纯绿通道对局玩家着色规则（UI-P002 补充规格 §4.1–§4.2 & 八期规格 §6.1）。
 *
 * - 统一供战场单位纯绿通道着色、小地图单位点与敌方选中卡左侧 4px 色条读取。
 * - 严格按对局玩家槽位序映射，中立玩家统一使用 `#9AA3A8`。
 * - 着色器同时兼容桌面 OpenGL（LWJGL3）与 Android OpenGL ES 2.0/3.0，无 `#version` 桌面限定语法。
 */
internal object MatchPlayerColors {
    /** 中立对局玩家灰 `#9AA3A8`。 */
    const val NEUTRAL_RGB: Int = 0x9AA3A8

    /** 固定 10 色对局玩家色板（槽位 0..9 对应 P1..P10，八期规格 §6.1）。 */
    val PALETTE_RGB: List<Int> = listOf(
        0x2ECC40, // P1 绿（原版经典己方绿）
        0xE0463E, // P2 红
        0x3B82F6, // P3 蓝
        0xEAB308, // P4 黄
        0x06B6D4, // P5 青
        0xA855F7, // P6 紫
        0xF97316, // P7 橙
        0xEC4899, // P8 粉
        0x6366F1, // P9 靛蓝
        0xE2E8F0, // P10 亮银白
    )

    /**
     * 10-seat colorblind-safe high-contrast industrial palette (`ENG-P041-006` / Okabe-Ito + Paul Tol
     * dual luminance & hue separation for Deuteranopia / Protanopia / Tritanopia clarity).
     */
    val COLORBLIND_PALETTE_RGB: List<Int> = listOf(
        0x0072B2, // P1 高对比钴蓝
        0xE69F00, // P2 高明度琥珀橙
        0x56B4E9, // P3 亮天蓝
        0xD55E00, // P4 朱砂红橙
        0xF0E442, // P5 柠檬黄
        0xCC79A7, // P6 洋红紫粉
        0x009E73, // P7 碧青绿
        0x882255, // P8 深酒红紫
        0xAA4499, // P9 紫罗兰
        0xE8EEF5, // P10 亮银白
    )

    /** Live client-side toggle synchronized with [UserSettings.colorblindPalette]. */
    @Volatile
    var colorblindModeEnabled: Boolean = false

    fun activePaletteRgb(colorblind: Boolean = colorblindModeEnabled): List<Int> =
        if (colorblind) COLORBLIND_PALETTE_RGB else PALETTE_RGB

    /** Maps a standard-palette slot RGB to the active (standard or colorblind) palette RGB for live switching. */
    fun resolveEffectiveRgb(rawRgb: Int, colorblind: Boolean = colorblindModeEnabled): Int {
        if (!colorblind) return rawRgb
        val standardIdx = PALETTE_RGB.indexOf(rawRgb)
        return if (standardIdx >= 0) COLORBLIND_PALETTE_RGB[standardIdx] else rawRgb
    }

    /** 固定 10 支队伍语义色板（Team A..J，供遭遇战大厅与沙盒队伍底色使用）。 */
    val TEAM_PALETTE_RGB: List<Int> = listOf(
        0x2ECC40, // A
        0xE0463E, // B
        0x3B82F6, // C
        0xEAB308, // D
        0x06B6D4, // E
        0xA855F7, // F
        0xF97316, // G
        0xEC4899, // H
        0x6366F1, // I
        0x94A3B8, // J
    )

    /** 敌方单层选中圈色（沿用 UiTokens.FOE `#E0564A`）。 */
    const val FOE_SELECTION_RGB: Int = 0xE0564A

    /** 纯绿通道判定阈值（与原版 `pureGreenTeamColor.frag` 一致，兼容缩小时线性过滤偏差）。 */
    const val PURE_GREEN_THRESHOLD: Float = 0.04f

    // SpriteBatch packs ordinary Color values with even alpha bytes. Small odd bytes are
    // finite ABGR floats and carry a material index. RGB retains all 24 owner bits.
    val materials = with(BuildingGhostProjection) {
        listOf(
            GhostTint(1f, 1f, 1f, 1f), GhostTint(1f, 1f, 1f, 0.45f),
            GhostTint(0.36f, 0.62f, 0.92f, 0.62f), GhostTint(0.36f, 0.62f, 0.92f, 0.45f * 0.62f),
            BLUEPRINT_UNSELECTED_TINT, BLUEPRINT_SELECTED_TINT, QUEUED_GHOST_TINT,
            PREVIEW_CLEAR_TINT, PREVIEW_BLOCKED_TINT, PREVIEW_UNEXPLORED_TINT, RUIN_NORMAL_TINT, RUIN_REBUILD_TINT,
        )
    }

    fun teamVertex(rgb: Int, tint: GhostTint): Float {
        val index = materials.indexOf(tint)
        require(index in 0..62)
        return Float.fromBits((Integer.reverseBytes(rgb) ushr 8) or ((index * 2 + 1) shl 24))
    }

    private val decodeTint = materials.mapIndexed { i, tint ->
        val bits = Color.toFloatBits(tint.r, tint.g, tint.b, tint.a).toRawBits()
        val rgba = (0..3).joinToString { ((bits ushr (it * 8)) and 255).toString() + ".0" }
        "if (code == ${2 * i + 1}.0) v_color = vec4($rgba) / vec4(255.0, 255.0, 255.0, 254.0);"
    }.joinToString("\n")

    val VERTEX_SHADER: String = """
        attribute vec4 ${ShaderProgram.POSITION_ATTRIBUTE};
        attribute vec4 ${ShaderProgram.COLOR_ATTRIBUTE};
        attribute vec2 ${ShaderProgram.TEXCOORD_ATTRIBUTE}0;
        uniform mat4 u_projTrans;
        #ifdef GL_ES
        #define LOWP lowp
        #define TEAM_PRECISION mediump
        #else
        #define LOWP
        #define TEAM_PRECISION
        #endif
        varying LOWP vec4 v_color;
        varying TEAM_PRECISION vec4 v_team;
        varying vec2 v_texCoords;

        void main() {
            float code = floor(${ShaderProgram.COLOR_ATTRIBUTE}.a * 255.0 + 0.5);
            float team = mod(code, 2.0);
            v_team = vec4(${ShaderProgram.COLOR_ATTRIBUTE}.rgb, team);
            v_color = ${ShaderProgram.COLOR_ATTRIBUTE};
            v_color.a = ${ShaderProgram.COLOR_ATTRIBUTE}.a * (255.0 / 254.0);
            if (team > 0.5) {
                $decodeTint
            }
            v_texCoords = ${ShaderProgram.TEXCOORD_ATTRIBUTE}0;
            gl_Position = u_projTrans * ${ShaderProgram.POSITION_ATTRIBUTE};
        }
    """.trimIndent()

    val FRAGMENT_SHADER: String = """
        #ifdef GL_ES
        #define LOWP lowp
        #define TEAM_PRECISION mediump
        precision mediump float;
        #else
        #define LOWP
        #define TEAM_PRECISION
        #endif
        varying LOWP vec4 v_color;
        varying vec2 v_texCoords;
        uniform sampler2D u_texture;
        varying TEAM_PRECISION vec4 v_team;

        void main() {
            vec4 color = texture2D(u_texture, v_texCoords);
            if (v_team.a > 0.5 && color.g > 0.0 && abs(color.r - color.b) <= 0.04) {
                float lightness = color.r;
                float greenness = max(0.0, color.g - lightness);
                color.rgb = clamp(lightness + v_team.rgb * greenness, 0.0, 1.0);
            }
            gl_FragColor = color * v_color;
        }
    """.trimIndent()

    fun createPlayerColorShader(): ShaderProgram {
        val shader = ShaderProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (!shader.isCompiled) {
            val log = shader.log
            shader.dispose()
            throw IllegalStateException("PLAYER_COLOR_SHADER_COMPILE_FAILED: $log")
        }
        return shader
    }

    /** 判断玩家 ID 是否为中立玩家。 */
    fun isNeutralPlayer(playerId: String): Boolean {
        val lower = playerId.trim().lowercase()
        return lower == "neutral" || lower.startsWith("neutral-") || lower == "none" || lower == "-1"
    }

    /**
     * 解析对局玩家槽位序对应的 24-bit RGB。
     *
     * 优先按显式编号 `p1..pN`（1-based -> 槽位 `N - 1`）映射，使 `p1` 恒为绿、`p2` 恒为红、`p3` 恒为蓝；
     * 若玩家 ID 非 `p<N>` 形式，则按 `orderedPlayerIds` 中的非中立顺序槽位映射；中立玩家固定返回 `#9AA3A8`。
     */
    fun rgbForPlayer(
        playerId: String,
        orderedPlayerIds: List<String> = emptyList(),
        colorblind: Boolean = colorblindModeEnabled,
    ): Int {
        if (isNeutralPlayer(playerId)) return NEUTRAL_RGB
        val palette = activePaletteRgb(colorblind)
        parseIndexedPlayerSlot(playerId)?.let { slot ->
            return palette[Math.floorMod(slot, palette.size)]
        }
        val nonNeutral = orderedPlayerIds.filterNot(::isNeutralPlayer)
        val slot = nonNeutral.indexOf(playerId)
        if (slot >= 0) {
            return palette[Math.floorMod(slot, palette.size)]
        }
        return NEUTRAL_RGB
    }

    fun colorForPlayer(playerId: String, orderedPlayerIds: List<String> = emptyList(), alpha: Float = 1f): Color =
        rgbToColor(rgbForPlayer(playerId, orderedPlayerIds), alpha)

    fun rgbToColor(rgb: Int, alpha: Float = 1f): Color = Color(
        ((rgb ushr 16) and 0xFF) / 255f,
        ((rgb ushr 8) and 0xFF) / 255f,
        (rgb and 0xFF) / 255f,
        alpha,
    )

    internal fun parseIndexedPlayerSlot(playerId: String): Int? {
        val trimmed = playerId.trim()
        if (trimmed.length < 2) return null
        val prefix = trimmed[0]
        if (prefix != 'p' && prefix != 'P') return null
        val num = trimmed.substring(1).toIntOrNull() ?: return null
        if (num < 1) return null
        return num - 1
    }

    /**
     * CPU 端纯绿通道着色参考实现（与片元着色器逐像素等价）。
     * 用于单元测试验证以及后续复合多图层图标的离线 CPU 着色。
     */
    fun applyPureGreenTint(
        r: Float,
        g: Float,
        b: Float,
        a: Float,
        playerR: Float,
        playerG: Float,
        playerB: Float,
        tintR: Float = 1f,
        tintG: Float = 1f,
        tintB: Float = 1f,
        tintA: Float = 1f,
    ): FloatArray {
        var outR = r
        var outG = g
        var outB = b
        if (g > 0f && abs(r - b) <= PURE_GREEN_THRESHOLD) {
            val lightness = r
            val greenness = max(0f, g - lightness)
            outR = (lightness + playerR * greenness).coerceIn(0f, 1f)
            outG = (lightness + playerG * greenness).coerceIn(0f, 1f)
            outB = (lightness + playerB * greenness).coerceIn(0f, 1f)
        }
        return floatArrayOf(
            (outR * tintR).coerceIn(0f, 1f),
            (outG * tintG).coerceIn(0f, 1f),
            (outB * tintB).coerceIn(0f, 1f),
            (a * tintA).coerceIn(0f, 1f),
        )
    }

    /**
     * 按需状态条与选中圈可见性判定（UI-P002 补充规格 §4.3）。
     */
    fun shouldDrawSelectionRing(unitId: String, selectedIds: Set<String>): Boolean = unitId in selectedIds

    fun shouldDrawHealthBar(
        alive: Boolean,
        emptyAttachment: Boolean,
        health: Double?,
        maxHealth: Double?,
        selected: Boolean,
        alwaysShow: Boolean = false,
    ): Boolean {
        if (!alive || emptyAttachment || health == null || maxHealth == null || maxHealth <= 0.0) return false
        return alwaysShow || selected || health < maxHealth - 1e-6
    }

    fun shouldDrawShieldBar(alive: Boolean, current: Float, maximum: Float, selected: Boolean): Boolean {
        if (!alive || maximum <= 0f) return false
        return selected || current < maximum - 1e-4f
    }

    fun shouldDrawConstructionBar(alive: Boolean, constructionProgress: Float): Boolean =
        alive && constructionProgress < 1f

    fun shouldDrawPointDefenseBar(alive: Boolean, energy: Float, exhausted: Boolean, selected: Boolean): Boolean {
        if (!alive) return false
        return selected || exhausted || energy < 1f - 1e-4f
    }

    fun shouldDrawEnergyBar(alive: Boolean, current: Float, maximum: Float, recharging: Boolean, selected: Boolean): Boolean {
        if (!alive || maximum <= 0f) return false
        return selected || recharging || current < maximum - 1e-4f
    }
}
