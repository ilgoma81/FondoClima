package com.fondoclima

import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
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
        private var lastFetch = 0L

        private val drops = List(90) {
            floatArrayOf(Random.nextFloat(), Random.nextFloat(), 12f + Random.nextFloat() * 18f)
        }

        private val drawRunnable = object : Runnable {
            override fun run() {
                drawFrame()
                if (visible) {
                    handler.postDelayed(this, 33) // ~30 FPS para ahorrar batería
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

        private fun fetchWeatherIfNeeded() {
            val now = System.currentTimeMillis()
            if (now - lastFetch < 30 * 60 * 1000) return // Actualizar cada 30 min
            lastFetch = now

            executor.execute {
                try {
                    // Coordenadas por defecto (Elche).
                    val urlStr = "https://api.open-meteo.com/v1/forecast?latitude=38.2622&longitude=-0.7011&current=weather_code,is_day"
                    val conn = URL(urlStr).openConnection() as HttpURLConnection
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    val response = conn.inputStream.bufferedReader().readText()
                    val current = JSONObject(response).getJSONObject("current")
                    weatherCode = current.getInt("weather_code")
                    isDay = current.getInt("is_day")
                } catch (_: Exception) {
                    // Si no hay internet, mantiene el último estado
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

                // 1. Dibujar foto de fondo escalada para llenar la pantalla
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
                if (isDay == 0) {
                    tintPaint.color = Color.argb(120, 10, 20, 50) // Tono nocturno azulado
                    canvas.drawRect(0f, 0f, w, h, tintPaint)
                } else if (weatherCode == 0 || weatherCode == 1) {
                    // Resplandor solar sutil arriba a la derecha
                    val sunShader = RadialGradient(
                        w * 0.85f, h * 0.12f, w * 0.7f,
                        Color.argb(90, 255, 220, 120),
                        Color.TRANSPARENT,
                        Shader.TileMode.CLAMP
                    )
                    tintPaint.shader = sunShader
                    canvas.drawRect(0f, 0f, w, h, tintPaint)
                }

                // 3. Efecto de lluvia / tormenta (códigos WMO 51-67, 80-82, 95-99)
                val isRaining = weatherCode in 51..67 || weatherCode in 80..82 || weatherCode >= 95
                if (isRaining) {
                    val rainPaint = Paint().apply {
                        color = Color.argb(170, 200, 220, 255)
                        strokeWidth = 3f
                        isAntiAlias = true
                    }
                    for (d in drops) {
                        val x = d[0] * w
                        val y = d[1] * h
                        val len = d[2]
                        canvas.drawLine(x, y, x - 3f, y + len, rainPaint)
                        d[1] += 0.022f + (len / 1200f)
                        if (d[1] > 1.05f) {
                            d[1] = -0.05f
                            d[0] = Random.nextFloat()
                        }
                    }
                }

                // 4. Efecto nublado / niebla (códigos WMO 2, 3, 45, 48)
                val isCloudy = weatherCode in listOf(2, 3, 45, 48)
                if (isCloudy) {
                    val fogPaint = Paint().apply {
                        color = Color.argb(55, 180, 190, 205)
                    }
                    canvas.drawRect(0f, 0f, w, h, fogPaint)
                }
            } finally {
                if (canvas != null) {
                    holder.unlockCanvasAndPost(canvas)
                }
            }
        }
    }
}
