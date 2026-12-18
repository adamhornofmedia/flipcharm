package ai.musecharm.flip

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Plays the Muse's own avatar clips (MP4 from avatar.video_variants): "idle" while waiting,
 * "working" while Muse thinks. Muse only offers them on white, so a shader turns the
 * near-white, unsaturated backdrop to black, the cover screen's background.
 */
class ClipPlayer(ctx: Context) : GLSurfaceView(ctx), GLSurfaceView.Renderer {

    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var texture: SurfaceTexture? = null
    private var file = ""
    private var want = "idle"
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    private val texMatrix = FloatArray(16)
    private var program = 0
    private var texId = 0

    /** 1 = full brightness; lower when the screen is dimmed (idle, night). */
    @Volatile var dim = 1f
        set(v) { if (field != v) { field = v; requestRender() } }

    var clips: Map<String, String> = emptyMap()
        set(value) { field = value; show(want) }

    init {
        setEGLContextClientVersion(2)
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    private var oneShot = false

    /** Loop the clip for [kind] (falling back to idle); waits for a one-shot clip to finish. */
    fun show(kind: String) {
        want = kind
        if (oneShot) return
        val next = clips[kind] ?: clips["idle"] ?: return stop()
        if (next != file) play(next)
    }

    /** Play [kind] once (waking, milestone…), then go back to the looping clip. */
    fun once(kind: String) {
        val next = clips[kind] ?: return
        if (surface == null) return
        oneShot = true
        play(next, loop = false)
    }

    private fun play(next: String, loop: Boolean = true) {
        if (loop) oneShot = false
        val s = surface ?: run { file = ""; return }
        stop()
        file = next
        player = runCatching {
            MediaPlayer().apply {
                setDataSource(next)
                setSurface(s)
                setVolume(0f, 0f)
                isLooping = loop
                if (!loop) setOnCompletionListener { main.post { oneShot = false; file = ""; show(want) } }
                setOnVideoSizeChangedListener { _, w, h -> videoW = w; videoH = h }
                setOnErrorListener { _, what, extra -> Log.w("MuseCharm", "clip error $what/$extra"); true }
                prepare()
                start()
            }
        }.onFailure { Log.w("MuseCharm", "clip failed: ${it.message}") }.getOrNull()
    }

    fun stop() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        file = ""
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    // -- GL --------------------------------------------------------------------

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        program = link(VERTEX, FRAGMENT)
        val st = SurfaceTexture(texId).apply { setOnFrameAvailableListener { requestRender() } }
        texture = st
        val s = Surface(st)
        main.post {
            surface = s
            file = ""
            show(want)
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val st = texture ?: return
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)
        if (videoW == 0 || videoH == 0) return
        // Fit the video inside the view, centred.
        val k = minOf(width.toFloat() / videoW, height.toFloat() / videoH)
        val sx = videoW * k / width
        val sy = videoH * k / height
        GLES20.glUseProgram(program)
        val pos = GLES20.glGetAttribLocation(program, "aPos")
        GLES20.glEnableVertexAttribArray(pos)
        QUAD.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uScale"), sx, sy)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uFade"), 0.10f)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uDim"), dim)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTex"), 1, false, texMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun link(vs: String, fs: String): Int {
        fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src); GLES20.glCompileShader(it)
        }
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, shader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(it, shader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(it)
        }
    }

    companion object {
        private val QUAD = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

        private const val VERTEX = """
            attribute vec2 aPos;
            uniform vec2 uScale;
            uniform mat4 uTex;
            varying vec2 vUv;
            varying vec2 vPos;
            void main() {
                vec2 uv = aPos * 0.5 + 0.5;
                vPos = uv;
                vUv = (uTex * vec4(uv, 0.0, 1.0)).xy;
                gl_Position = vec4(aPos * uScale, 0.0, 1.0);
            }"""

        // Backdrop = bright and unsaturated. The avatar's cream fur and pink cheeks have a tint, so they stay.
        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTex;
            uniform float uFade;
            uniform float uDim;
            varying vec2 vUv;
            varying vec2 vPos;
            void main() {
                vec3 c = texture2D(sTex, vUv).rgb;
                // Fade into black near the frame's edges, so the clip has no hard border.
                float edge = smoothstep(0.0, uFade, vPos.x) * smoothstep(0.0, uFade, 1.0 - vPos.x)
                           * smoothstep(0.0, uFade * 2.2, vPos.y) * smoothstep(0.0, uFade * 0.5, 1.0 - vPos.y);
                float lo = min(c.r, min(c.g, c.b));
                float hi = max(c.r, max(c.g, c.b));
                float white = smoothstep(0.86, 0.95, lo) * (1.0 - smoothstep(0.04, 0.10, hi - lo));
                gl_FragColor = vec4(c * (1.0 - white) * edge * uDim, 1.0);
            }"""
    }
}
