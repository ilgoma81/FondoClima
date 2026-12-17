package com.example.fondoclima // <-- Si tu paquete tiene otro nombre, deja tu primera línea original

import android.content.Context
import android.content.SharedPreferences
import android.graphics.*
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class WeatherWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = WeatherEngine()

    inner class WeatherEngine : Engine(), SensorEventListener,
        SharedPreferences.OnSharedPreferenceChangeListener {

        private val handler = Handler(Looper.getMainLooper())
        private val prefs: SharedPreferences =
            getSharedPreferences("weather_prefs", Context.MODE_PRIVATE)

        private var sensorManager: SensorManager? = null
        private var accelerometer: Sensor? = null

        private var visible = false
        private var bgBitmap: Bitmap? = null
        private var scaledBitmap: Bitmap? = null
        private var lastW = 0
        private var lastH = 0

        // Estado del clima
        private var weatherCode = 0
        private var isDay = 1
        private var testMode = false
        private var testCode = 0
        private var testIsDay = 1

        // Paralaje por giroscopio/acelerómetro
        private var targetOffsetX = 0f
        private var targetOffsetY = 0f
        private var bgOffsetX = 0f
        private var bgOffsetY = 0f

        // Animación
        private var time = 0f
        private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 2.5f
            strokeCap = Paint.Cap.ROUND
        }
        private val snowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }
        private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Partículas
        private data class Drop(var x: Float, var y: Float, var speed: Float, var length: Float)
        private data class Flake(var x: Float, var y: Float, var radius: Float, var speed: Float, var drift: Float)
        private data class Star(val x: Float, val y: Float, val radius: Float, val phase: Float)

        private val rainDrops = mutableListOf<Drop>()
        private val snowFlakes = mutableListOf<Flake>()
        private val stars = mutableListOf<Star>()

        private val drawRunner = object : Runnable {
            override fun run() {
                if (visible) {
                    drawFrame()
                    handler.postDelayed(this, 16) // ~60 FPS
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder?) {
            super.onCreate(surfaceHolder)
            prefs.registerOnSharedPreferenceChangeListener(this)
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            loadPreferences()
            loadBackground()
            initParticles()
        }

        private fun loadPreferences() {
            weatherCode = prefs.getInt("weather_code", 0)
            isDay = prefs.getInt("is_day", 1)
            testMode = prefs.getBoolean("test_mode", false)
            testCode = prefs.getInt("test_code", 0)
            testIsDay = prefs.getInt("test_is_day", 1)
        }

        private fun loadBackground() {
            val uriString = prefs.getString("bg_uri", null)
            bgBitmap = try {
                if (uriString != null) {
                    val uri = android.net.Uri.parse(uriString)
                    contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                } else {
                    BitmapFactory.decodeResource(resources, R.drawable.default_bg)
                }
            } catch (e: Exception) {
                try {
                    BitmapFactory.decodeResource(resources, R.drawable.default_bg)
                } catch (_: Exception) {
                    null
                }
            }
            scaledBitmap = null
        }

        private fun initParticles() {
            rainDrops.clear()
            repeat(120) {
                rainDrops.add(
                    Drop(
                        x = Random.nextFloat(),
                        y = Random.nextFloat(),
                        speed = 0.025f + Random.nextFloat() * 0.02f,
                        length = 28f + Random.nextFloat() * 32f
                    )
                )
            }
            snowFlakes.clear()
            repeat(80) {
                snowFlakes.add(
                    Flake(
                        x = Random.nextFloat(),
                        y = Random.nextFloat(),
                        radius = 3f + Random.nextFloat() * 5f,
                        speed = 0.002f + Random.nextFloat() * 0.003f,
                        drift = Random.nextFloat() * 6.28f
                    )
                )
            }
            stars.clear()
            repeat(55) {
                stars.add(
                    Star(
                        x = Random.nextFloat(),
                        y = Random.nextFloat() * 0.55f,
                        radius = 1.2f + Random.nextFloat() * 2.2f,
                        phase = Random.nextFloat() * 6.28f
                    )
                )
            }
        }

        override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
            loadPreferences()
            if (key == "bg_uri") {
                loadBackground()
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            if (visible) {
                accelerometer?.let {
                    sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
                }
                handler.post(drawRunner)
            } else {
                sensorManager?.unregisterListener(this)
                handler.removeCallbacks(drawRunner)
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder?, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            lastW = width
            lastH = height
            scaledBitmap = null
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder?) {
            super.onSurfaceDestroyed(holder)
            visible = false
            handler.removeCallbacks(drawRunner)
            sensorManager?.unregisterListener(this)
        }

        override fun onDestroy() {
            super.onDestroy()
            prefs.unregisterOnSharedPreferenceChangeListener(this)
            handler.removeCallbacks(drawRunner)
            sensorManager?.unregisterListener(this)
        }

        override fun onSensorChanged(event: SensorEvent?) {
            if (event?.sensor?.type == Sensor.TYPE_ACCELEROMETER) {
                targetOffsetX = (event.values[0] * 4.5f).coerceIn(-45f, 45f)
                targetOffsetY = (event.values[1] * 2.5f).coerceIn(-25f, 25f)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        private fun prepareScaledBitmap(w: Int, h: Int) {
            val src = bgBitmap ?: return
            val margin = 1.08f
            val scale = maxOf((w * margin) / src.width, (h * margin) / src.height)
            val newW = (src.width * scale).toInt()
            val newH = (src.height * scale).toInt()
            scaledBitmap = Bitmap.createScaledBitmap(src, newW, newH, true)
        }

        private fun drawFrame() {
            val holder = surfaceHolder ?: return
            val canvas = try {
                holder.lockCanvas()
            } catch (_: Exception) {
                null
            } ?: return

            try {
                val w = canvas.width.toFloat()
                val h = canvas.height.toFloat()
                if (w <= 0f || h <= 0f) return

                time += 0.016f
                bgOffsetX += (targetOffsetX - bgOffsetX) * 0.08f
                bgOffsetY += (targetOffsetY - bgOffsetY) * 0.08f

                if (scaledBitmap == null || lastW != canvas.width || lastH != canvas.height) {
                    lastW = canvas.width
                    lastH = canvas.height
                    prepareScaledBitmap(canvas.width, canvas.height)
                }

                // 1. Fondo base con paralaje
                canvas.drawColor(Color.BLACK)
                scaledBitmap?.let { bmp ->
                    val left = (w - bmp.width) / 2f + bgOffsetX
                    val top = (h - bmp.height) / 2f + bgOffsetY
                    canvas.drawBitmap(bmp, left, top, null)
                }

                val activeCode = if (testMode) testCode else weatherCode
                val activeIsDay = if (testMode) testIsDay else isDay

                // 2. Atmósfera dinámica (Noche / Luna / Sol / Nubes / Lluvia / Nieve)
                if (activeIsDay == 0) {
                    // Tinte nocturno general
                    canvas.drawColor(Color.argb(120, 10, 16, 35))

                    // Estrellas suaves parpadeando
                    for (star in stars) {
                        val alpha = (90 + 130 * (0.5f + 0.5f * sin(time * 1.8f + star.phase))).toInt()
                        starPaint.color = Color.argb(alpha, 235, 240, 255)
                        canvas.drawCircle(
                            star.x * w + bgOffsetX * 0.2f,
                            star.y * h + bgOffsetY * 0.2f,
                            star.radius,
                            starPaint
                        )
                    }

                    // Luna bajada para NO solaparse con la hora
                    val moonX = w * 0.78f + bgOffsetX * 0.35f
                    val moonY = h * 0.34f + bgOffsetY * 0.35f
                    val moonGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        shader = RadialGradient(
                            moonX, moonY, w * 0.28f,
                            Color.argb(95, 210, 225, 255),
                            Color.TRANSPARENT,
                            Shader.TileMode.CLAMP
                        )
                    }
                    canvas.drawCircle(moonX, moonY, w * 0.28f, moonGlow)

                    val moonDisk = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.argb(235, 235, 240, 250)
                    }
                    canvas.drawCircle(moonX, moonY, w * 0.055f, moonDisk)
                }

                when {
                    // SOL DESPEJADO (con disco solar real, halo doble y rayos girando)
                    activeIsDay == 1 && (activeCode == 0 || activeCode == 1) -> {
                        val sunX = w * 0.78f + bgOffsetX * 0.4f
                        val sunY = h * 0.30f + bgOffsetY * 0.4f

                        // Baño de luz solar cálida en todo el cielo
                        tintPaint.shader = RadialGradient(
                            sunX, sunY, w * 1.15f,
                            intArrayOf(
                                Color.argb(120, 255, 238, 175),
                                Color.argb(55, 255, 200, 110),
                                Color.TRANSPARENT
                            ),
                            floatArrayOf(0f, 0.45f, 1f),
                            Shader.TileMode.CLAMP
                        )
                        canvas.drawRect(0f, 0f, w, h, tintPaint)

                        // Rayos solares suaves en diagonal
                        val rayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            strokeCap = Paint.Cap.ROUND
                        }
                        canvas.save()
                        canvas.translate(sunX, sunY)
                        canvas.rotate(time * 2.5f)
                        for (i in 0 until 8) {
                            canvas.save()
                            canvas.rotate(i * 45f)
                            rayPaint.shader = LinearGradient(
                                0f, 0f, w * 0.45f, 0f,
                                Color.argb(55, 255, 245, 200),
                                Color.TRANSPARENT,
                                Shader.TileMode.CLAMP
                            )
                            rayPaint.strokeWidth = 18f
                            canvas.drawLine(w * 0.06f, 0f, w * 0.45f, 0f, rayPaint)
                            canvas.restore()
                        }
                        canvas.restore()

                        // Halo solar intenso cercano al disco
                        val innerHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            shader = RadialGradient(
                                sunX, sunY, w * 0.24f,
                                Color.argb(190, 255, 248, 210),
                                Color.TRANSPARENT,
                                Shader.TileMode.CLAMP
                            )
                        }
                        canvas.drawCircle(sunX, sunY, w * 0.24f, innerHalo)

                        // Disco solar real (blanco-dorado nítido)
                        val sunCore = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = Color.argb(245, 255, 252, 235)
                        }
                        canvas.drawCircle(sunX, sunY, w * 0.055f, sunCore)
                    }

                    // Nublado / niebla
                    activeCode in listOf(2, 3, 45, 48) -> {
                        canvas.drawColor(Color.argb(65, 130, 145, 160))
                    }

                    // Lluvia / llovizna / tormenta
                    activeCode in listOf(51, 53, 55, 61, 63, 65, 80, 81, 82, 95, 96, 99) -> {
                        canvas.drawColor(Color.argb(80, 25, 35, 50))
                        rainPaint.color = Color.argb(165, 200, 220, 255)
                        for (drop in rainDrops) {
                            drop.y += drop.speed
                            drop.x -= drop.speed * 0.12f
                            if (drop.y > 1f) {
                                drop.y = -0.05f
                                drop.x = Random.nextFloat() * 1.1f
                            }
                            val startX = drop.x * w
                            val startY = drop.y * h
                            canvas.drawLine(startX, startY, startX - 6f, startY + drop.length, rainPaint)
                        }
                    }

                    // Nieve
                    activeCode in listOf(71, 73, 75, 77, 85, 86) -> {
                        canvas.drawColor(Color.argb(55, 200, 215, 235))
                        for (flake in snowFlakes) {
                            flake.y += flake.speed
                            val sway = sin(time * 1.2f + flake.drift) * 0.0008f
                            flake.x += sway
                            if (flake.y > 1.02f) {
                                flake.y = -0.02f
                                flake.x = Random.nextFloat()
                            }
                            canvas.drawCircle(flake.x * w, flake.y * h, flake.radius, snowPaint)
                        }
                    }
                }
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }
}
