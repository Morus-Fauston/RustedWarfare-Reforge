package com.rustedwarfare.reforge.android

import com.rustedwarfare.reforge.client.render.FogEffectShader
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Android OpenGL ES 2.0 / GLSL ES 1.00 static compliance verification for the dual-mode war-fog
 * dynamic mist shader and cold-grey fog building ghost silhouette shader.
 */
class UiP008005FogAndGhostShaderGles2Test {
    private val forbiddenGlsl300OrDesktopTokens = listOf(
        "#version",
        "texelFetch",
        "textureSize",
        "dFdx(",
        "dFdy(",
        "fwidth(",
        "inverse(",
        "round(",
        "layout(",
        "out vec4",
        "in vec2",
    )

    @Test
    fun `vertex and fragment shaders strictly conform to Android GLES 2_0 GLSL 100`() {
        val vertex = FogEffectShader.VERTEX_SHADER
        assertTrue(vertex.contains("attribute vec4 a_position"), "Vertex shader must bind LibGDX a_position")
        assertTrue(vertex.contains("attribute vec4 a_color"), "Vertex shader must bind LibGDX a_color")
        assertTrue(vertex.contains("attribute vec2 a_texCoord0"), "Vertex shader must bind LibGDX a_texCoord0")
        assertTrue(vertex.contains("uniform mat4 u_projTrans"), "Vertex shader must declare u_projTrans")
        assertFalse(vertex.contains("#version"), "Vertex shader must omit desktop #version")

        val fragments = mapOf(
            "DYNAMIC_MIST" to FogEffectShader.DYNAMIC_MIST_FRAGMENT_SHADER,
            "FOG_GHOST" to FogEffectShader.FOG_GHOST_FRAGMENT_SHADER,
        )
        for ((name, src) in fragments) {
            assertTrue(src.contains("#ifdef GL_ES"), "$name missing #ifdef GL_ES guard")
            assertTrue(src.contains("precision mediump float;"), "$name missing GLES 2.0 float precision qualifier")
            assertTrue(src.contains("uniform sampler2D u_texture;"), "$name missing u_texture sampler")
            assertTrue(src.contains("texture2D(u_texture"), "$name must sample with GLSL 100 texture2D")
            assertTrue(src.contains("gl_FragColor"), "$name must output via gl_FragColor")
            for (forbidden in forbiddenGlsl300OrDesktopTokens) {
                assertFalse(src.contains(forbidden), "$name contains non-GLES-2.0 token '$forbidden'")
            }
        }
    }
}
