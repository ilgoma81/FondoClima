package com.fondoclima

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.sin
import kotlin.random.Random

class WeatherWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = WeatherEngine()

    inner class WeatherEngine : Engine(), SensorEventListener {
        private val handler = Handler(Looper.getMainLooper())
        private val executor = Executors.newSingleThreadExecutor()
        private var visible = false

        private var backgroundBitmap: Bitmap? = null
        private var subjectMask: Bitmap? = null
        private var lastPhotoModified = 0L
        private var isSegmenting = false

        private var weatherCode = 0
        private var isDay = 1
        private var precipitation = 0.0
        private var lastFetch = 0L

        // Segmentador inteligente ML Kit (offline)
        private val segmenter by lazy {
            val options = SubjectSegmenterOptions.Builder()
                .enableForegroundBitmap()
                .build()
            SubjectSegmentation.getClient(options)
        }

        // Sensores: Giroscopio (Rotation Vector) con respaldo a Acelerómetro
        private val sensorManager by lazy {
            getSystemService(Context.SENSOR_SERVICE) as SensorManager
        }
        private val rotationSensor by lazy {
            sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        }
        private val accelerometer by lazy {
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        }
        private var tiltX = 0f
        private var tiltY = 0f
        private val rotationMatrix = FloatArray(9)
        private val orientationAngles = FloatArray(3)
        private var basePitch = 0f
        private var baseRoll = 0f
        private var hasBaseOrientation = false

        // Cámara 3D para dar perspectiva real al inclinar
        private val camera3D = Camera()

        // Hasta 180 gotas cayendo: [x, y, longitud, grosor]
        private val drops = List(180) {
            val depth = Random.nextFloat()
            floatArrayOf(
                Random.nextFloat(),
                Random.nextFloat(),
                26f + depth * 44f,
                2.5f + depth * 3.5f
            )
        }

        // 28 gotas resbalando por el cristal: [x, y, radio, velocidad, longitud_estela]
        private val glassDrops = List(28) {
            floatArrayOf(
                Random.nextFloat(),
                Random.nextFloat(),
                4f + Random.nextFloat() * 7f,
                0.0012f + Random.nextFloat() * 0.0035f,
                18f + Random.nextFloat() * 50f
            )
        }

        // Salpicaduras inteligentes sobre la silueta: [x(0..1), y(0..1), vida(0..1), radioMax]
        private val splashes = MutableList(35) {
            floatArrayOf(-1f, -1f, 0f, 10f)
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

        // Bancos de niebla en 3 capas (3D parallax): [x, y, radio, velocidad, capa]
        private val fogBanks = List(18) { i ->
            val layer = i % 3
            val speed = when (layer) {
                0 -> 0.0025f + Random.nextFloat() * 0.0015f
                1 -> 0.0065f + Random.nextFloat() * 0.0030f
                else -> 0.0130f + Random.nextFloat() * 0.0055f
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

        // 60 estrellas parpadeando para el modo noche
        private val stars = List(60) {
            floatArrayOf(
                Random.nextFloat(),
                Random.nextFloat() * 0.58f,
                1.5f + Random.nextFloat() * 2.8f,
                Random.nextFloat() * 6.28f,
                0.8f + Random.nextFloat() * 2.2f
            )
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

        override fun onSensorChanged(event: SensorEvent?) {
            if (event == null) return
            when (event.sensor.type) {
                Sensor.TYPE_ROTATION_VECTOR -> {
                    SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                    SensorManager.getOrientation(rotationMatrix, orientationAngles)
                    val pitch = orientationAngles[1]
                    val roll = orientationAngles[2]

                    if (!hasBaseOrientation) {
                        basePitch = pitch
                        baseRoll = roll
                        hasBaseOrientation = true
                    } else {
                        // Recalibración suave para que no se quede "torcido" si cambias de postura
                        basePitch += (pitch - basePitch) * 0.015f
                        baseRoll += (roll - baseRoll) * 0.015f
                    }

                    val targetX = ((roll - baseRoll) / 0.45f).coerceIn(-1f, 1f)
                    val targetY = ((pitch - basePitch) / 0.45f).coerceIn(-1f, 1f)
                    tiltX += (targetX - tiltX) * 0.20f
                    tiltY += (targetY - tiltY) * 0.20f
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    val targetX = (event.values[0] / 4f).coerceIn(-1f, 1f)
                    val targetY = ((event.values[1] - 4f) / 4f).coerceIn(-1f, 1f)
                    tiltX += (targetX - tiltX) * 0.20f
                    tiltY += (targetY - tiltY) * 0.20f
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            if (visible) {
                hasBaseOrientation = false
                val sensor = rotationSensor ?: accelerometer
                sensor?.let {
                    sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
                }
                loadPhoto()
                fetchWeatherIfNeeded()
                handler.post(drawRunnable)
            } else {
                sensorManager.unregisterListener(this)
                handler.removeCallbacks(drawRunnable)
            }
        }

        override fun onDestroy() {
            super.onDestroy()
            sensorManager.unregisterListener(this)
            handler.removeCallbacks(drawRunnable)
            executor.shutdown()
            segmenter.close()
        }

        private fun loadPhoto() {
            val file = File(filesDir, "wallpaper_photo.jpg")
            if (file.exists()) {
                val modified = file.lastModified()
                if (backgroundBitmap == null || modified != lastPhotoModified) {
                    lastPhotoModified = modified
                    val bmp = BitmapFactory.decodeFile(file.absolutePath)
                    backgroundBitmap = bmp
                    subjectMask = null
                    if (bmp != null) {
                        detectSubject(bmp)
                    }
                }
            }
        }

        // Analiza la foto una sola vez con ML Kit para detectar la moto o persona
        private fun detectSubject(bmp: Bitmap) {
            if (isSegmenting) return
            isSegmenting = true
            try {
                val maxSide = 720f
                val ratio = minOf(maxSide / bmp.width, maxSide / bmp.height, 1f)
                val scaledBmp = if (ratio < 1f) {
                    Bitmap.createScaledBitmap(
                        bmp,
                        (bmp.width * ratio).toInt().coerceAtLeast(1),
                        (bmp.height * ratio).toInt().coerceAtLeast(1),
                        true
                    )
                } else {
                    bmp
                }

                val image = InputImage.fromBitmap(scaledBmp, 0)
                segmenter.process(image)
                    .addOnSuccessListener { result ->
                        subjectMask = result.foregroundBitmap
                        isSegmenting = false
                    }
                    .addOnFailureListener {
                        isSegmenting = false
                    }
            } catch (_: Exception) {
                isSegmenting = false
            }
        }

        // Comprueba si un punto normalizado (0..1) cae dentro de la silueta detectada
        private fun isPointOnSubject(nx: Float, ny: Float): Boolean {
            val mask = subjectMask ?: return ny > 0.55f
            val px = (nx * (mask.width - 1)).toInt().coerceIn(0, mask.width - 1)
            val py = (ny * (mask.height - 1)).toInt().coerceIn(0, mask.height - 1)
            return Color.alpha(mask.getPixel(px, py)) > 110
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
                    val urlStr = "
