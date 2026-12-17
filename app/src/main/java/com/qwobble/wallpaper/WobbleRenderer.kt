package com.qwobble.wallpaper

import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

/**
 * 以「填滿螢幕並置中裁切」的方式畫出晃動中的照片。
 * 除了 sensorAX / sensorAY，其餘方法都必須在 GL 執行緒呼叫（透過 queueEvent）。
 */
class WobbleRenderer(private val requestRender: () -> Unit) : GLSurfaceView.Renderer {

    @Volatile var sensorAX = 0f
    @Volatile var sensorAY = 0f

    private var scene: Scene? = null
    private var sim: Simulation? = null
    private var swipeA = 0f

    private var program = 0
    private var aRest = 0
    private var aDyn = 0
    private var uSize = 0
    private var uScale = 0
    private var uOff = 0
    private var uTex = 0
    private val bufs = IntArray(3)
    private val texs = IntArray(1)
    private var uploaded = false
    private var indexCount = 0

    private var dynArr = FloatArray(0)
    private var dynBuf: FloatBuffer? = null

    private var sw = 1f
    private var sh = 1f
    private var coverScale = 1f
    private var offX = 0f
    private var offY = 0f
    private var lastNanos = 0L
    /** 桌面頁面位置：0 = 第一頁（照片靠左），0.5 = 置中，1 = 最後一頁（照片靠右）。 */
    private var pan = 0.5f

    fun setScene(sc: Scene?) {
        releaseGpu()
        scene = sc
        sim = sc?.let { Simulation(it) }
        lastNanos = 0L
        updateCover()
    }

    fun wake() { sim?.awake = true }

    /** 跟隨桌面頁面左右平移；照片比螢幕寬時才有效果。 */
    fun setPan(x: Float) {
        if (x.isNaN()) return
        pan = x.coerceIn(0f, 1f)
        updateCover()
    }

    fun addSwipe(v: Float) {
        swipeA = (swipeA + v).coerceIn(-60f, 60f)
        wake()
    }

    fun touchDown(id: Int, px: Float, py: Float) {
        val s = sim ?: return
        s.pointerDown(id, (px - offX) / coverScale, (py - offY) / coverScale)
    }

    fun touchMove(id: Int, px: Float, py: Float) {
        sim?.pointerMove(id, (px - offX) / coverScale, (py - offY) / coverScale)
    }

    fun touchUp(id: Int) { sim?.pointerUp(id) }

    fun touchCancel() { sim?.pointerCancelAll() }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = buildProgram()
        aRest = GLES20.glGetAttribLocation(program, "aRest")
        aDyn = GLES20.glGetAttribLocation(program, "aDyn")
        uSize = GLES20.glGetUniformLocation(program, "uSize")
        uScale = GLES20.glGetUniformLocation(program, "uScale")
        uOff = GLES20.glGetUniformLocation(program, "uOff")
        uTex = GLES20.glGetUniformLocation(program, "uTex")
        // 新的 EGL context：舊的 GPU 物件已失效
        uploaded = false
        lastNanos = 0L
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        sw = max(1, width).toFloat()
        sh = max(1, height).toFloat()
        updateCover()
    }

    private fun updateCover() {
        val sm = sim ?: return
        coverScale = max(sw / sm.width, sh / sm.height)
        // 照片比螢幕寬時，依頁面位置從靠左平移到靠右
        offX = (sw - sm.width * coverScale) * pan
        offY = (sh - sm.height * coverScale) / 2f
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClearColor(0.957f, 0.976f, 0.992f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val sc = scene ?: return
        val sm = sim ?: return
        if (!uploaded) upload(sc)

        val now = System.nanoTime()
        val el = if (lastNanos == 0L) 0f else ((now - lastNanos) / 1e9f).coerceIn(0f, 1f / 15f)
        swipeA *= exp(-10f * el)
        if (abs(swipeA) < 0.05f) swipeA = 0f

        if (sm.awake) {
            sm.update(el, sensorAX + swipeA, sensorAY)
        }
        sm.computeDisplay()
        draw(sc, sm)

        if (sm.awake || swipeA != 0f) {
            lastNanos = now
            requestRender()
        } else {
            lastNanos = 0L
        }
    }

    private fun draw(sc: Scene, sm: Simulation) {
        val cols = sc.cols
        val rows = sc.rows
        val cell = sc.cell
        val x = sm.outX
        val y = sm.outY
        var n = 0
        for (j in 0 until rows) for (i in 0 until cols) {
            val id = j * cols + i
            var shade = 0f
            if (i > 0 && j > 0 && i < cols - 1 && j < rows - 1) {
                shade = (x[id + 1] - x[id - 1] + y[id + cols] - y[id - cols]) / (2f * cell)
            }
            dynArr[n++] = x[id]
            dynArr[n++] = y[id]
            dynArr[n++] = shade
        }
        val buf = dynBuf ?: return
        buf.position(0)
        buf.put(dynArr)
        buf.position(0)

        GLES20.glUseProgram(program)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, bufs[0])
        GLES20.glEnableVertexAttribArray(aRest)
        GLES20.glVertexAttribPointer(aRest, 2, GLES20.GL_FLOAT, false, 0, 0)

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, bufs[1])
        GLES20.glBufferSubData(GLES20.GL_ARRAY_BUFFER, 0, dynArr.size * 4, buf)
        GLES20.glEnableVertexAttribArray(aDyn)
        GLES20.glVertexAttribPointer(aDyn, 3, GLES20.GL_FLOAT, false, 0, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texs[0])
        GLES20.glUniform1i(uTex, 0)
        GLES20.glUniform2f(uSize, sm.width, sm.height)
        GLES20.glUniform2f(uScale, 2f * coverScale / sw, 2f * coverScale / sh)
        GLES20.glUniform2f(uOff, 2f * offX / sw - 1f, 2f * offY / sh - 1f)

        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, bufs[2])
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, indexCount, GLES20.GL_UNSIGNED_SHORT, 0)
    }

    private fun upload(sc: Scene) {
        val cols = sc.cols
        val rows = sc.rows
        val nv = cols * rows

        GLES20.glGenTextures(1, texs, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texs[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, sc.bitmap, 0)

        val rest = FloatArray(nv * 2)
        var n = 0
        for (j in 0 until rows) for (i in 0 until cols) {
            rest[n++] = i / (cols - 1f)
            rest[n++] = j / (rows - 1f)
        }
        val idx = ShortArray((cols - 1) * (rows - 1) * 6)
        n = 0
        for (j in 0 until rows - 1) for (i in 0 until cols - 1) {
            val a = j * cols + i
            val b = a + 1
            val c = a + cols
            val d = c + 1
            idx[n++] = a.toShort(); idx[n++] = c.toShort(); idx[n++] = b.toShort()
            idx[n++] = b.toShort(); idx[n++] = c.toShort(); idx[n++] = d.toShort()
        }
        indexCount = n

        GLES20.glGenBuffers(3, bufs, 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, bufs[0])
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, rest.size * 4, floatBuf(rest), GLES20.GL_STATIC_DRAW)

        dynArr = FloatArray(nv * 3)
        dynBuf = floatBuf(dynArr)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, bufs[1])
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, dynArr.size * 4, dynBuf, GLES20.GL_DYNAMIC_DRAW)

        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, bufs[2])
        GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, idx.size * 2, shortBuf(idx), GLES20.GL_STATIC_DRAW)

        uploaded = true
    }

    private fun releaseGpu() {
        if (uploaded) {
            GLES20.glDeleteTextures(1, texs, 0)
            GLES20.glDeleteBuffers(3, bufs, 0)
        }
        uploaded = false
    }

    private fun buildProgram(): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Shader link failed: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "Shader compile failed: " + GLES20.glGetShaderInfoLog(sh) }
        return sh
    }

    private fun floatBuf(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(a); position(0)
        }

    private fun shortBuf(a: ShortArray): ShortBuffer =
        ByteBuffer.allocateDirect(a.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer().apply {
            put(a); position(0)
        }

    companion object {
        private const val VERTEX = """
            attribute vec2 aRest;
            attribute vec3 aDyn;
            uniform vec2 uSize;
            uniform vec2 uScale;
            uniform vec2 uOff;
            varying vec2 vUv;
            varying float vShade;
            void main() {
                vUv = aRest;
                vShade = aDyn.z;
                vec2 p = aRest * uSize + aDyn.xy;
                gl_Position = vec4(p.x * uScale.x + uOff.x, -(p.y * uScale.y + uOff.y), 0.0, 1.0);
            }
        """
        private const val FRAGMENT = """
            precision mediump float;
            uniform sampler2D uTex;
            varying vec2 vUv;
            varying float vShade;
            void main() {
                vec4 c = texture2D(uTex, vUv);
                float a = clamp(vShade, -1.0, 1.0);
                c.rgb += max(a, 0.0) * 0.05;
                c.rgb *= 1.0 + min(a, 0.0) * 0.08;
                gl_FragColor = c;
            }
        """
    }
}
