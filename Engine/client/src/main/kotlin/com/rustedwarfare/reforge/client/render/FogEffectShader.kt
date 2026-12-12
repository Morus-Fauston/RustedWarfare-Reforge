package com.rustedwarfare.reforge.client.render
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.glutils.ShaderProgram
import com.rustedwarfare.reforge.client.*

/**
 * Pure headless-testable controller for dual-mode fog rendering (`DYNAMIC_MIST` vs `SMOOTH`),
 * handling pause-time freeze and silent fallback to `SMOOTH` if GLES 2.0 shader compilation fails.
 */
internal class FogEffectController {
    var mistTimeSec: Float = 0f
        private set
    var shaderFallbackActive: Boolean = false
        private set

    fun advance(deltaSec: Float, paused: Boolean, requestedMode: FogEffectMode): Float {
        if (!paused && requestedMode == FogEffectMode.DYNAMIC_MIST && !shaderFallbackActive) {
            val safeDt = if (deltaSec.isFinite() && deltaSec > 0f) deltaSec.coerceAtMost(0.25f) else 0f
            mistTimeSec = (mistTimeSec + safeDt) % MIST_TIME_WRAP_SEC
        }
        return mistTimeSec
    }

    fun markShaderFallback() {
        shaderFallbackActive = true
    }

    fun resolveEffectiveMode(requestedMode: FogEffectMode, shaderAvailable: Boolean): FogEffectMode {
        if (requestedMode != FogEffectMode.DYNAMIC_MIST) return FogEffectMode.SMOOTH
        if (shaderFallbackActive || !shaderAvailable) return FogEffectMode.SMOOTH
        return FogEffectMode.DYNAMIC_MIST
    }

    fun reset() {
        mistTimeSec = 0f
    }

    companion object {
        /** Wrap time cleanly at a large multiple to prevent mediump float drift on long matches. */
        const val MIST_TIME_WRAP_SEC: Float = 3600f
    }
}

/**
 * Single-pass GLES 2.0 / GLSL 100 shaders for:
 * 1. Dual-mode war-fog mask rendering (`DYNAMIC_MIST` 2-layer procedural drifting mist with strict
 *    zero-occlusion over visible cells; silent fallback to `SMOOTH` bilinear feathering on failure);
 * 2. Cold-grey monochrome silhouette rendering for explored-fog building ghosts (zero faction hue).
 */
internal class FogEffectShaderHolder(
    private val mistCompiler: () -> ShaderProgram? = { FogEffectShader.compileDynamicMistShader() },
) {
    private var mistShader: ShaderProgram? = null
    private var mistAttempted: Boolean = false
    val controller: FogEffectController = FogEffectController()

    fun resolveDynamicMistShader(requestedMode: FogEffectMode): ShaderProgram? {
        if (requestedMode != FogEffectMode.DYNAMIC_MIST || controller.shaderFallbackActive) return null
        if (!mistAttempted) {
            mistAttempted = true
            mistShader = try {
                mistCompiler()?.takeIf { it.isCompiled } ?: run {
                    controller.markShaderFallback()
                    null
                }
            } catch (failure: Exception) {
                Gdx.app?.log("FogEffectShader", "Dynamic mist shader unavailable; falling back to smooth fog: ${failure.message}")
                controller.markShaderFallback()
                null
            }
            if (mistShader == null) {
                controller.markShaderFallback()
            }
        }
        return mistShader
    }

    fun effectiveMode(requestedMode: FogEffectMode): FogEffectMode =
        controller.resolveEffectiveMode(requestedMode, resolveDynamicMistShader(requestedMode) != null)

    fun dispose(): Exception? {
        var err: Exception? = null
        mistShader?.let { sp ->
            try {
                sp.dispose()
            } catch (failure: Exception) {
                err = failure
            }
        }
        mistShader = null
        mistAttempted = false
        controller.reset()
        return err
    }
}

internal object FogEffectShader {
    const val UNIFORM_TIME: String = "u_time"
    const val UNIFORM_MAP_TILES: String = "u_mapTiles"

    val VERTEX_SHADER: String = """
        attribute vec4 ${ShaderProgram.POSITION_ATTRIBUTE};
        attribute vec4 ${ShaderProgram.COLOR_ATTRIBUTE};
        attribute vec2 ${ShaderProgram.TEXCOORD_ATTRIBUTE}0;
        uniform mat4 u_projTrans;
        varying vec4 v_color;
        varying vec2 v_texCoords;

        void main() {
            v_color = ${ShaderProgram.COLOR_ATTRIBUTE};
            v_color.a = v_color.a * (255.0 / 254.0);
            v_texCoords = ${ShaderProgram.TEXCOORD_ATTRIBUTE}0;
            gl_Position = u_projTrans * ${ShaderProgram.POSITION_ATTRIBUTE};
        }
    """.trimIndent()

    /**
     * Single-pass GLES 2.0 / GLSL 100 2-layer slow drifting procedural mist shader.
     * - Zero FBO, zero multi-iteration FBM loops;
     * - Strictly outputs `vec4(0.0)` over fully visible cells (`mask.a <= 0.004`);
     * - Smoothly blends bilinear fog edge with drifting cool-slate mist inside explored & unexplored fog.
     */
    val DYNAMIC_MIST_FRAGMENT_SHADER: String = """
        #ifdef GL_ES
        #define LOWP lowp
        precision mediump float;
        #else
        #define LOWP
        #endif
        varying LOWP vec4 v_color;
        varying vec2 v_texCoords;
        uniform sampler2D u_texture;
        uniform float $UNIFORM_TIME;
        uniform vec2 $UNIFORM_MAP_TILES;

        float mistWave(vec2 p) {
            float a = sin(p.x * 1.15 + cos(p.y * 0.92));
            float b = cos(p.y * 1.28 - sin(p.x * 0.84));
            float c = sin((p.x + p.y) * 0.72);
            return clamp((a + b + c * 0.6) * 0.22 + 0.5, 0.0, 1.0);
        }

        void main() {
            vec4 mask = texture2D(u_texture, v_texCoords);
            float fogWeight = mask.a;
            if (fogWeight <= 0.004) {
                gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
                return;
            }
            float mistMask = smoothstep(0.08, 0.58, fogWeight);
            vec2 tilePos = v_texCoords * $UNIFORM_MAP_TILES * 0.24;
            vec2 drift1 = tilePos + vec2($UNIFORM_TIME * 0.14, $UNIFORM_TIME * 0.09);
            float n1 = mistWave(drift1);
            vec2 drift2 = tilePos * 1.82 + vec2(-$UNIFORM_TIME * 0.10, $UNIFORM_TIME * 0.13) + vec2(n1 * 0.65, -n1 * 0.45);
            float n2 = mistWave(drift2);
            float mist = clamp(n1 * 0.62 + n2 * 0.38, 0.0, 1.0);

            float unexploredMix = smoothstep(0.76, 0.96, fogWeight);
            vec3 exploredBase = vec3(0.032, 0.044, 0.058);
            vec3 unexploredBase = vec3(0.024, 0.032, 0.042);
            vec3 baseRgb = mix(exploredBase, unexploredBase, unexploredMix);
            vec3 exploredMistTint = vec3(0.16, 0.21, 0.26) * (mist * 0.36);
            vec3 unexploredMistTint = vec3(0.11, 0.145, 0.185) * (mist * 0.44);
            vec3 mistTint = mix(exploredMistTint, unexploredMistTint, unexploredMix) * mistMask;

            float outAlpha = clamp(fogWeight + mistMask * (mist - 0.35) * 0.09, 0.0, 1.0);
            gl_FragColor = vec4(baseRgb + mistTint, outAlpha) * v_color;
        }
    """.trimIndent()

    /**
     * Single-pass GLES 2.0 / GLSL 100 cold-grey monochrome desaturation shader for fog building ghosts.
     * Strips all faction color hues and renders crisp translucent steel-grey silhouettes.
     */
    val FOG_GHOST_FRAGMENT_SHADER: String = """
        #ifdef GL_ES
        #define LOWP lowp
        precision mediump float;
        #else
        #define LOWP
        #endif
        varying LOWP vec4 v_color;
        varying vec2 v_texCoords;
        uniform sampler2D u_texture;

        void main() {
            vec4 tex = texture2D(u_texture, v_texCoords);
            if (tex.a <= 0.01) {
                gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
                return;
            }
            float lum = dot(tex.rgb, vec3(0.299, 0.587, 0.114));
            float lifted = clamp(lum * 1.12 + 0.10, 0.0, 1.0);
            vec3 coldGrey = mix(vec3(0.36, 0.43, 0.50), vec3(0.76, 0.83, 0.91), lifted);
            gl_FragColor = vec4(coldGrey * v_color.rgb, tex.a * v_color.a);
        }
    """.trimIndent()

    internal fun compileDynamicMistShader(): ShaderProgram? {
        if (Gdx.gl20 == null) return null
        val shader = ShaderProgram(VERTEX_SHADER, DYNAMIC_MIST_FRAGMENT_SHADER)
        if (!shader.isCompiled) {
            Gdx.app?.log("FogEffectShader", "Dynamic mist shader compile failed; falling back to smooth fog: ${shader.log}")
            shader.dispose()
            return null
        }
        return shader
    }

    internal fun compileFogGhostShader(): ShaderProgram? {
        if (Gdx.gl20 == null) return null
        val shader = ShaderProgram(VERTEX_SHADER, FOG_GHOST_FRAGMENT_SHADER)
        if (!shader.isCompiled) {
            Gdx.app?.log("FogEffectShader", "Fog ghost monochrome shader compile failed; using tinted fallback: ${shader.log}")
            shader.dispose()
            return null
        }
        return shader
    }
}
