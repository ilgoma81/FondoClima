package com.fondoclima

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.sin
import kotlin.random.Random

class WeatherWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = WeatherEngine()

    inner class WeatherEngine : Engine() {
        private val handler = Handler(Looper.getMainLooper())
        private val executor = Executors.newSingleThreadExecutor()
        private var visible = false

        private var backgroundBitmap: Bitmap? = null
        private var weatherCode = 0
        private var isDay = 1
        private var precipitation = 0.0
        private var lastFetch = 0L

        // Hasta 180 gotas: [x, y, longitud, grosor]
        private val drops = List(180) {
            val depth = Random.nextFloat()
            floatArrayOf(
                Random.nextFloat(),
                Random.nextFloat(),
                26f + depth * 44f,
                2.5f + depth * 3.5f
            )
        }

        // Copos de nieve: [x, y, radio, fase_viento]
        private val snowflakes = List(80) {
            floatArrayOf(
                Random.nextFloat(),
                Random.nextFloat(),
                3.5f + Random.nextFloat() * 5.5f,
                Random.nextFloat() * 6.28f
            )
        }

                // Bancos de niebla en 3 capas (3D parallax): [x, y, radio, velocidad, capa(0=lejos,1=medio,2=cerca)]
        private val fogBanks = List(18) { i ->
            val layer = i % 3 // Reparte en 3 profundidades
            val speed = when (layer) {
                0 -> 0.0025f + Random.nextFloat() * 0.0015f // Lejos: lenta
                1 -> 0.0065f + Random.nextFloat() * 0.0030f // Media: normal
                else -> 0.0130f + Random.nextFloat() * 0.0055f // Cerca: rápida
            }
            val radius = when (layer) {
                0 -> 0.35f + Random.nextFloat() * 0.15f
                1 -> 0.22f + Random.nextFloat() * 0.12f
                else -> 0.14f + Random.nextFloat() * 0.10f
            }
            floatArrayOf(
                Random.nextFloat() * 1.4f - 0.2f,
                0.10f + Random.nextFloat() * 0.85f,
                radius,
                speed,
                layer.toFloat()
            )
        }

        }

        private var lightningAlpha = 0f
        private var time = 0f

        private val drawRunnable = object : Runnable {
            override fun run() {
                drawFrame()
                if (visible) {
                    handler.postDelayed(this, 33) // ~30 FPS
                }
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            if (visible) {
                loadPhoto()
                fetchWeatherIfNeeded()
                handler.post(drawRunnable)
            } else {
                handler.removeCallbacks(drawRunnable)
            }
        }

        override fun onDestroy() {
            super.onDestroy()
            handler.removeCallbacks(drawRunnable)
            executor.shutdown()
        }

        private fun loadPhoto() {
            val file = File(filesDir, "wallpaper_photo.jpg")
            if (file.exists()) {
                backgroundBitmap = BitmapFactory.decodeFile(file.absolutePath)
            }
        }

        private fun getCoordinates(): Pair<Double, Double> {
            val defaultCoords = Pair(38.2622, -0.7011)
            val fineGranted = ContextCompat.checkSelfPermission(
                this@WeatherWallpaperService, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val coarseGranted = ContextCompat.checkSelfPermission(
                this@WeatherWallpaperService, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (!fineGranted && !coarseGranted) return defaultCoords

            return try {
                val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val providers = listOf(
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER,
                    LocationManager.PASSIVE_PROVIDER
                )
                var bestLocation: Location? = null
                for (provider in providers) {
                    val loc = lm.getLastKnownLocation(provider) ?: continue
                    if (bestLocation == null || loc.time > bestLocation.time) {
                        bestLocation = loc
                    }
                }
                if (bestLocation != null) {
                    Pair(bestLocation.latitude, bestLocation.longitude)
                } else {
                    defaultCoords
                }
            } catch (_: SecurityException) {
                defaultCoords
            }
        }

        private fun fetchWeatherIfNeeded() {
            val now = System.currentTimeMillis()
            if (now - lastFetch < 30 * 60 * 1000) return
            lastFetch = now

            executor.execute {
                try {
                    val (lat, lon) = getCoordinates()
                    val urlStr = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=weather_code,is_day,precipitation"
                    val conn = URL(urlStr).openConnection() as HttpURLConnection
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    val response = conn.inputStream.bufferedReader().readText()
                    val current = JSONObject(response).getJSONObject("current")
                    weatherCode = current.getInt("weather_code")
                    isDay = current.getInt("is_day")
                    precipitation = current.optDouble("precipitation", 0.0)
                } catch (_: Exception) {
                    // Mantiene el último estado si falla la red
                }
            }
        }

        private fun drawFrame() {
            val holder: SurfaceHolder = surfaceHolder
            var canvas: Canvas? = null
            try {
                canvas = holder.lockCanvas() ?: return
                val w = canvas.width.toFloat()
                val h = canvas.height.toFloat()
                time += 0.05f

                // Comprobar si hay un modo de prueba activo
                val prefs = getSharedPreferences("fondo_clima_prefs", Context.MODE_PRIVATE)
                val mode = prefs.getString("weather_mode", "auto") ?: "auto"

                val activeCode: Int
                val activeIsDay: Int
                val activePrecip: Double

                when (mode) {
                    "sun" -> { activeCode = 0; activeIsDay = 1; activePrecip = 0.0 }
                    "night" -> { activeCode = 0; activeIsDay = 0; activePrecip = 0.0 }
                    "fog" -> { activeCode = 45; activeIsDay = 1; activePrecip = 0.0 }
                    "drizzle" -> { activeCode = 51; activeIsDay = 1; activePrecip = 0.4 }
                    "rain" -> { activeCode = 65; activeIsDay = 1; activePrecip = 5.0 }
                    "storm" -> { activeCode = 95; activeIsDay = 0; activePrecip = 6.0 }
                    "snow" -> { activeCode = 73; activeIsDay = 1; activePrecip = 0.0 }
                    else -> { activeCode = weatherCode; activeIsDay = isDay; activePrecip = precipitation }
                }

                // 1. Foto de fondo
                val bmp = backgroundBitmap
                if (bmp != null) {
                    val scale = maxOf(w / bmp.width, h / bmp.height)
                    val dx = (w - bmp.width * scale) / 2f
                    val dy = (h - bmp.height * scale) / 2f
                    val matrix = Matrix().apply {
                        setScale(scale, scale)
                        postTranslate(dx, dy)
                    }
                    canvas.drawBitmap(bmp, matrix, null)
                } else {
                    canvas.drawColor(Color.parseColor("#1a1f2c"))
                }

                // 2. Filtro día / noche
                val tintPaint = Paint()
                if (activeIsDay == 0) {
                    tintPaint.color = Color.argb(120, 10, 20, 50)
                    canvas.drawRect(0f, 0f, w, h, tintPaint)
                } else if (activeCode == 0 || activeCode == 1) {
                    val sunShader = RadialGradient(
                        w * 0.85f, h * 0.12f, w * 0.7f,
                        Color.argb(90, 255, 220, 120),
                        Color.TRANSPARENT,
                        Shader.TileMode.CLAMP
                    )
                    tintPaint.shader = sunShader
                    canvas.drawRect(0f, 0f, w, h, tintPaint)
                }

                val isStorm = activeCode >= 95
                val isRaining = activeCode in 51..67 || activeCode in 80..82 || isStorm || activePrecip > 0.0
                val isSnowing = activeCode in 71..77 || activeCode in 85..86
                val isFoggy = activeCode == 45 || activeCode == 48
                val isCloudy = activeCode == 2 || activeCode == 3

                // 3. Nublado suave
                if (isCloudy) {
                    val cloudPaint = Paint().apply {
                        color = Color.argb(45, 175, 185, 200)
                    }
                    canvas.drawRect(0f, 0f, w, h, cloudPaint)
                }

                                // 4. Niebla 3D multicapa (efecto parallax con nubes alargadas)
                if (isFoggy) {
                    val baseFog = Paint().apply {
                        color = Color.argb(35, 195, 205, 218)
                    }
                    canvas.drawRect(0f, 0f, w, h, baseFog)

                    val bankPaint = Paint().apply { isAntiAlias = true }
                    // Dibujamos en orden de atrás (0) hacia delante (2) para dar volumen 3D
                    for (layer in 0..2) {
                        for (b in fogBanks) {
                            if (b[4].toInt() != layer) continue

                            val cx = b[0] * w
                            val cy = b[1] * h
                            val r = b[2] * maxOf(w, h)

                            val alpha = when (layer) {
                                0 -> 55  // Fondo suave
                                1 -> 90  // Capa media
                                else -> 120 // Primer plano más marcado
                            }

                            canvas.save()
                            // Estira el círculo en horizontal para darle forma de nube/bruma real
                            canvas.translate(cx, cy)
                            canvas.scale(1.9f, 0.72f)
                            bankPaint.shader = RadialGradient(
                                0f, 0f, r,
                                Color.argb(alpha, 232, 238, 246),
                                Color.TRANSPARENT,
                                Shader.TileMode.CLAMP
                            )
                            canvas.drawCircle(0f, 0f, r, bankPaint)
                            canvas.restore()

                            b[0] += b[3]
                            if (b[0] > 1.55f) {
                                b[0] = -0.55f
                                b[1] = 0.10f + Random.nextFloat() * 0.85f
                            }
                        }
                    }
                }

                        }
                    }
                }

                // 5. Lluvia graduada según intensidad real
                if (isRaining && !isSnowing) {
                    val (activeDrops, speedFactor) = when {
                        isStorm || activePrecip >= 4.0 || activeCode in listOf(65, 82) -> Pair(drops.size, 1.35f)
                        activePrecip >= 1.0 || activeCode in listOf(61, 63, 80, 81) -> Pair(95, 1.0f)
                        else -> Pair(45, 0.7f)
                    }

                    val rainPaint = Paint().apply {
                        isAntiAlias = true
                        strokeCap = Paint.Cap.ROUND
                    }
                    for (i in 0 until activeDrops) {
                        val d = drops[i]
                        val x = d[0] * w
                        val y = d[1] * h
                        val len = d[2]
                        val stroke = d[3]

                        val alpha = (140 + (stroke / 6f) * 95).toInt().coerceIn(0, 235)
                        rainPaint.color = Color.argb(alpha, 215, 235, 255)
                        rainPaint.strokeWidth = stroke

                        canvas.drawLine(x, y, x - 6f, y + len, rainPaint)

                        d[1] += (0.025f + (len / 1000f)) * speedFactor
                        if (d[1] > 1.08f) {
                            d[1] = -0.08f
                            d[0] = Random.nextFloat()
                        }
                    }
                }

                // 6. Rayos / relámpagos en tormenta
                if (isStorm) {
                    if (lightningAlpha <= 0f && Random.nextFloat() < 0.015f) {
                        lightningAlpha = 180f
                    }
                    if (lightningAlpha > 0f) {
                        val flashPaint = Paint().apply {
                            color = Color.argb(lightningAlpha.toInt(), 240, 248, 255)
                        }
                        canvas.drawRect(0f, 0f, w, h, flashPaint)
                        lightningAlpha = (lightningAlpha - 25f).coerceAtLeast(0f)
                    }
                }

                // 7. Nieve con balanceo lateral
                if (isSnowing) {
                    val snowPaint = Paint().apply {
                        color = Color.argb(225, 255, 255, 255)
                        isAntiAlias = true
                    }
                    for (s in snowflakes) {
                        val x = s[0] * w + sin((time + s[3]).toDouble()).toFloat() * 14f
                        val y = s[1] * h
                        val r = s[2]
                        canvas.drawCircle(x, y, r, snowPaint)

                        s[1] += 0.004f + (r / 1800f)
                        if (s[1] > 1.05f) {
                            s[1] = -0.05f
                            s[0] = Random.nextFloat()
                        }
                    }
                }
            } finally {
                if (canvas != null) {
                    holder.unlockCanvasAndPost(canvas)
                }
            }
        }
    }
}
