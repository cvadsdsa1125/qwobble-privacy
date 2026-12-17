package com.qwobble.wallpaper

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.opengl.GLSurfaceView
import android.service.wallpaper.WallpaperService
import android.view.Display
import android.view.MotionEvent
import android.view.SurfaceHolder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class WobbleWallpaperService : WallpaperService() {

    private lateinit var loader: ExecutorService

    override fun onCreate() {
        super.onCreate()
        loader = Executors.newSingleThreadExecutor()
    }

    override fun onDestroy() {
        loader.shutdownNow()
        super.onDestroy()
    }

    override fun onCreateEngine(): Engine = WobbleEngine()

    inner class WobbleEngine : Engine(), SensorEventListener {

        /** 把 GLSurfaceView 畫在桌布的 Surface 上。 */
        private inner class WallpaperGLView(ctx: Context) : GLSurfaceView(ctx) {
            override fun getHolder(): SurfaceHolder = this@WobbleEngine.surfaceHolder
            fun destroy() = super.onDetachedFromWindow()
        }

        private lateinit var glView: WallpaperGLView
        private lateinit var renderer: WobbleRenderer
        private var destroyed = false
        private var loadedStamp = Long.MIN_VALUE

        private val sensorManager by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }
        private var sensorOn = false
        private var lowX = Float.NaN
        private var lowY = 0f
        private var rotationDeg = 0
        private var lastOffset = Float.NaN

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)
            glView = WallpaperGLView(this@WobbleWallpaperService)
            renderer = WobbleRenderer { if (!destroyed) glView.requestRender() }
            glView.setEGLContextClientVersion(2)
            glView.preserveEGLContextOnPause = true
            glView.setRenderer(renderer)
            glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
            reloadIfChanged()
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            if (visible) {
                glView.onResume()
                reloadIfChanged()
                startSensor()
                glView.requestRender()
            } else {
                stopSensor()
                glView.queueEvent { renderer.touchCancel() }
                glView.onPause()
            }
        }

        override fun onDestroy() {
            destroyed = true
            stopSensor()
            glView.destroy()
            super.onDestroy()
        }

        // ---------- 設定檔 ----------
        private fun reloadIfChanged() {
            val f = SceneStore.file(this@WobbleWallpaperService)
            val stamp = if (f.exists()) f.lastModified() * 31 + f.length() else 0L
            if (stamp == loadedStamp) return
            loadedStamp = stamp
            loader.execute {
                val sc = try {
                    if (f.exists()) SceneStore.parse(f.readText()) else null
                } catch (e: Exception) {
                    null
                }
                if (!destroyed) {
                    glView.queueEvent { renderer.setScene(sc) }
                    glView.requestRender()
                }
            }
        }

        // ---------- 觸控 ----------
        override fun onTouchEvent(event: MotionEvent) {
            val idx = event.actionIndex
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val id = event.getPointerId(idx)
                    val x = event.getX(idx)
                    val y = event.getY(idx)
                    glView.queueEvent { renderer.touchDown(id, x, y) }
                }
                MotionEvent.ACTION_MOVE -> {
                    for (i in 0 until event.pointerCount) {
                        val id = event.getPointerId(i)
                        val x = event.getX(i)
                        val y = event.getY(i)
                        glView.queueEvent { renderer.touchMove(id, x, y) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val id = event.getPointerId(idx)
                    glView.queueEvent { renderer.touchUp(id) }
                }
                MotionEvent.ACTION_CANCEL -> glView.queueEvent { renderer.touchCancel() }
            }
            glView.requestRender()
        }

        // ---------- 滑動桌面頁面時輕晃 ----------
        override fun onOffsetsChanged(
            xOffset: Float, yOffset: Float, xOffsetStep: Float, yOffsetStep: Float,
            xPixelOffset: Int, yPixelOffset: Int,
        ) {
            glView.queueEvent { renderer.setPan(xOffset) }
            glView.requestRender()
            if (!lastOffset.isNaN() && xOffsetStep > 0f) {
                val pages = (xOffset - lastOffset) / xOffsetStep
                if (pages != 0f) {
                    glView.queueEvent { renderer.addSwipe(-pages * 30f) }
                    glView.requestRender()
                }
            }
            lastOffset = xOffset
        }

        // ---------- 傾斜感應 ----------
        private fun startSensor() {
            val enabled = getSharedPreferences(SceneStore.PREFS, Context.MODE_PRIVATE)
                .getBoolean(SceneStore.KEY_TILT, true)
            if (!enabled || sensorOn) return
            val acc = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
            rotationDeg = (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(Display.DEFAULT_DISPLAY)?.rotation?.times(90) ?: 0
            lowX = Float.NaN
            sensorOn = sensorManager.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME)
        }

        private fun stopSensor() {
            if (sensorOn) sensorManager.unregisterListener(this)
            sensorOn = false
            renderer.sensorAX = 0f
            renderer.sensorAY = 0f
        }

        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values[0]
            val y = event.values[1]
            val rad = Math.toRadians(rotationDeg.toDouble())
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            val rx = -(x * c + y * s)
            val ry = -x * s + y * c
            if (lowX.isNaN()) { lowX = rx; lowY = ry }
            lowX += (rx - lowX) * 0.06f
            lowY += (ry - lowY) * 0.06f
            // 只取變化量：手機靜止時不持續運算，比較省電
            val ax = (rx - lowX) * 2f
            val ay = (ry - lowY) * 2f
            renderer.sensorAX = ax
            renderer.sensorAY = ay
            if (hypot(ax, ay) > 0.8f) {
                glView.queueEvent { renderer.wake() }
                glView.requestRender()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }
}
