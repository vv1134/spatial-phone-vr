package com.spatialphone.vr.renderer

import android.opengl.GLES20

object SpatialShaders {

    const val PASSTHROUGH_VERT = """
        attribute vec2 aPosition;
        attribute vec2 aTexCoord;
        varying vec2 vTexCoord;
        void main() {
            vTexCoord = aTexCoord;
            gl_Position = vec4(aPosition, 0.999, 1.0);
        }
    """

    const val PASSTHROUGH_FRAG = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        uniform samplerExternalOES uTexture;
        uniform float uDimAlpha;
        varying vec2 vTexCoord;
        void main() {
            vec4 cam = texture2D(uTexture, vTexCoord);
            gl_FragColor = vec4(cam.rgb * (1.0 - uDimAlpha), 1.0);
        }
    """

    const val OES_PANEL_VERT = """
        uniform mat4 uMvpMatrix;
        uniform mat4 uTexMatrix;
        attribute vec4 aPosition;
        attribute vec2 aTexCoord;
        varying vec2 vTexCoord;
        varying vec2 vPanelUv;
        void main() {
            vPanelUv = aTexCoord;
            vTexCoord = (uTexMatrix * vec4(aTexCoord.x, 1.0 - aTexCoord.y, 0.0, 1.0)).xy;
            gl_Position = uMvpMatrix * aPosition;
        }
    """

    const val OES_PANEL_FRAG = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        uniform samplerExternalOES uTexture;
        uniform float uAlpha;
        varying vec2 vTexCoord;
        varying vec2 vPanelUv;
        void main() {
            vec4 color = texture2D(uTexture, vTexCoord);
            // Subtle rounded edge anti-aliasing in UV space
            vec2 dist = min(vPanelUv, 1.0 - vPanelUv);
            float edge = smoothstep(0.0, 0.008, min(dist.x, dist.y));
            gl_FragColor = vec4(color.rgb, uAlpha * edge);
        }
    """

    const val TEXTURE_2D_VERT = """
        uniform mat4 uMvpMatrix;
        attribute vec4 aPosition;
        attribute vec2 aTexCoord;
        varying vec2 vTexCoord;
        void main() {
            vTexCoord = aTexCoord;
            gl_Position = uMvpMatrix * aPosition;
        }
    """

    const val TEXTURE_2D_FRAG = """
        precision mediump float;
        uniform sampler2D uTexture;
        uniform float uAlpha;
        varying vec2 vTexCoord;
        void main() {
            vec4 c = texture2D(uTexture, vTexCoord);
            gl_FragColor = vec4(c.rgb, c.a * uAlpha);
        }
    """

    const val SOLID_VERT = """
        uniform mat4 uMvpMatrix;
        attribute vec4 aPosition;
        void main() {
            gl_Position = uMvpMatrix * aPosition;
        }
    """

    const val SOLID_FRAG = """
        precision mediump float;
        uniform vec4 uColor;
        void main() {
            gl_FragColor = uColor;
        }
    """

    fun linkProgram(vertSrc: String, fragSrc: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc)
        val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, v)
        GLES20.glAttachShader(prog, f)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw IllegalStateException("GL program link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("GL shader compile failed: $log")
        }
        return shader
    }
}
