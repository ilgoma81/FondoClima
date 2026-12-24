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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan
import kotlin.random.Random

class WeatherWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = WeatherEngine()

    inner class WeatherEngine : Engine(), SensorEventListener {
        private val handler = Handler(Looper.getMainLooper())
        private val executor = Executors.newSingleThreadExecutor()
        private var visible = false

        private var backgroundBitmap: Bitmap? = null
        private var depthBitmap: Bitmap? = null
        private var cachedScaledDepth: Bitmap? = null
        private var subjectMask: Bitmap? = null
        private var lastPhotoModified = 0L
        private var lastDepthModified = 0L
        private var isSegmenting = false

        private var weatherCode = 0
        private var isDay = 1
        private var precipitation = 0.0
        private var cloudCover = 0.0
        private var temperatureC: Double? = null
        private var meteoSunriseHour: Float? = null
        private var meteoSunsetHour: Float? = null
        private var lastLat = 38.2622
        private var lastLon = -0.7011
        private var lastFetch = 0L

        // Humedad progresiva de la silueta (0f = seco, 1f = empapado)
        private var wetness = 0f

        // Shader espacial AGSL con paralaje visible (32px) y muestreo suavizado
        private var depthRuntimeShader: Any? = null
        private val depthShaderCode = """
            uniform shader uImage;
            uniform shader uDepth;
            uniform float2 uOffset;
            uniform float2 uResolution;
            uniform float2 uImageSize;

            float sampleSoftDepth(float2 coord, float2 maxCoord, float radius) {
                float d0 = uDepth.eval(clamp(coord, float2(0.0), maxCoord)).r;
                float d1 = uDepth.eval(clamp(coord + float2(radius, 0.0), float2(0.0), maxCoord)).r;
                float d2 = uDepth.eval(clamp(coord - float2(radius, 0.0), float2(0.0), maxCoord)).r;
                float d3 = uDepth.eval(clamp(coord + float2(0.0, radius), float2(0.0), maxCoord)).r;
                float d4 = uDepth.eval(clamp(coord - float2(0.0, radius), float2(0.0), maxCoord)).r;
                return (d0 * 0.36 + (d1 + d2 + d3 + d4) * 0.16);
            }

            half4 main(float2 fragCoord) {
                float scale = max(uResolution.x / uImageSize.x, uResolution.y / uImageSize.y) * 1.10;
                float2 scaledSize = uImageSize * scale;
                float2 origin = (uResolution - scaledSize) * 0.5;
                float2 baseCoord = (fragCoord - origin) / scale;
                float2 maxCoord = uImageSize - float2(1.0);

                float2 maxShift = uOffset * 32.0;
                float blurRadius = max(uImageSize.x, uImageSize.y) * 0.016;

                float dCenter = sampleSoftDepth(baseCoord, maxCoord, blurRadius);
                float2 currentCoord = baseCoord + maxShift * (dCenter - 0.5);

                float dRefined = sampleSoftDepth(currentCoord, maxCoord, blurRadius);
                float smoothD = mix(dCenter, dRefined, 0.5);
                currentCoord = clamp(baseCoord + maxShift * (smoothD - 0.5), float2(0.0), maxCoord);

                return uImage.eval(currentCoord);
            }
        """.trimIndent()

        private val segmenter by lazy {
            val options = SubjectSegmenterOptions.Builder()
                .enableForegroundBitmap()
                .build()
            SubjectSegmentation.getClient(options)
        }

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

        private val camera3D = Camera()

        private val drops = List(180) {
            val depth = Random.nextFloat()
            floatArrayOf(
                Random.nextFloat(),
                Random.nextFloat(),
                26f + depth * 44f,
                2.5f + depth * 3.5f
            )
        }

        private val glassDrops = List(28) {
            floatArrayOf(
                Random.nextFloat(),
                Random.nextFloat(),
                4f + Random.nextFloat() * 7f,
                0.0012f + Random.nextFloat() * 0.0035f,
                18f + Random.nextFloat() * 50f
            )
        }

        private val subjectDrips = MutableList(30) {
            floatArrayOf(-1f, -1f, 0f, 0.003f, 3.5f, 16f)
        }

        private val splashes = MutableList(35) {
            floatArrayOf(-1f, -1f, 0f, 10f)
        }

        private val snowflakes = List(95) { i ->
            val layer = when {
                i < 45 -> 0
                i < 80 -> 1
                else -> 2
            }
            val radius = when (layer) {
                0 -> 2.0f + Random.nextFloat() * 2.2f
                1 -> 4.5f + Random.nextFloat() * 3.5f
                else -> 12f + Random.nextFloat() * 14f
            }
            floatArrayOf(
                Random.nextFloat(),
                Random.nextFloat(),
                radius,
                Random.nextFloat() * 6.28f,
                layer.toFloat()
            )
        }

        // Bancos de niebla en 3 capas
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

        // Cúmulos de nubes superiores en 3 capas (0=lejos suave, 1=medio, 2=cerca definido) con paso visible
        private val cloudBanks = List(15) { i ->
            val layer = i % 3
            val speed = when (layer) {
                0 -> 0.0012f + Random.nextFloat() * 0.0008f
                1 -> 0.0024f + Random.nextFloat() * 0.0014f
                else -> 0.0038f + Random.nextFloat() * 0.0018f
            }
            val radius = when (layer) {
                0 -> 0.16f + Random.nextFloat() * 0.045f
                1 -> 0.12f + Random.nextFloat() * 0.035f
                else -> 0.092f + Random.nextFloat() * 0.030f
            }
            val yPos = when (layer) {
                0 -> 0.035f + Random.nextFloat() * 0.075f
                1 -> 0.075f + Random.nextFloat() * 0.085f
                else -> 0.115f + Random.nextFloat() * 0.080f
            }
            floatArrayOf(
                Random.nextFloat() * 1.6f - 0.3f,
                yPos,
                radius,
                speed,
                layer.toFloat()
            )
        }

        private val stars = List(85) {
            floatArrayOf(
                Random.nextFloat(),
                Random.nextFloat() * 0.38f,
                0.8f + Random.nextFloat() * 1.4f,
                Random.nextFloat() * 6.28f,
                0.5f + Random.nextFloat() * 1.8f
            )
        }

        private var lightningAlpha = 0f
        private var time = 0f

        private val dateLocale = Locale("es", "ES")
        private val dateFormatter = SimpleDateFormat("EEE, d MMM", dateLocale)
        private val timeFormatter = SimpleDateFormat("HH:mm", dateLocale)

        private val drawRunnable = object : Runnable {
            override fun run() {
                drawFrame()
                if (visible) {
                    handler.postDelayed(this, 33)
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
                loadPhotoAndDepth()
                fetchWeatherIfNeeded(force = true)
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

        private fun loadPhotoAndDepth() {
            val file = File(filesDir, "wallpaper_photo.jpg")
            if (file.exists()) {
                val modified = file.lastModified()
                if (backgroundBitmap == null || modified != lastPhotoModified) {
                    lastPhotoModified = modified
                    val bmp = BitmapFactory.decodeFile(file.absolutePath)
                    backgroundBitmap = bmp
                    subjectMask = null
                    cachedScaledDepth = null
                    depthRuntimeShader = null
                    wetness = 0f
                    if (bmp != null) {
                        detectSubjectMask(bmp)
                    }
                }
            }

            val depthFile = File(filesDir, "wallpaper_depth.png")
            if (depthFile.exists()) {
                val dMod = depthFile.lastModified()
                if (depthBitmap == null || dMod != lastDepthModified) {
                    lastDepthModified = dMod
                    depthBitmap = BitmapFactory.decodeFile(depthFile.absolutePath)
                    cachedScaledDepth = null
                    depthRuntimeShader = null
                }
            } else {
                depthBitmap = null
                cachedScaledDepth = null
                lastDepthModified = 0L
                depthRuntimeShader = null
            }
        }

        private fun detectSubjectMask(originalBmp: Bitmap) {
            if (isSegmenting) return
            isSegmenting = true
            try {
                val maxSide = 720f
                val ratio = minOf(maxSide / originalBmp.width, maxSide / originalBmp.height, 1f)
                val scaledBmp = if (ratio < 1f) {
                    Bitmap.createScaledBitmap(
                        originalBmp,
                        (originalBmp.width * ratio).toInt().coerceAtLeast(1),
                        (originalBmp.height * ratio).toInt().coerceAtLeast(1),
                        true
                    )
                } else {
                    originalBmp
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

        private fun isPointOnSubject(nx: Float, ny: Float): Boolean {
            val mask = subjectMask ?: return ny > 0.55f
            val px = (nx * (mask.width - 1)).toInt().coerceIn(0, mask.width - 1)
            val py = (ny * (mask.height - 1)).toInt().coerceIn(0, mask.height - 1)
            return Color.alpha(mask.getPixel(px, py)) > 110
        }

        @RequiresApi(Build.VERSION_CODES.TIRAMISU)
        private fun drawWithDepthShader(
            canvas: Canvas,
            img: Bitmap,
            depth: Bitmap,
            w: Float,
            h: Float
        ) {
            val scaledDepth = cachedScaledDepth ?: (
                if (depth.width != img.width || depth.height != img.height) {
                    Bitmap.createScaledBitmap(depth, img.width, img.height, true)
                } else {
                    depth
                }
            ).also { cachedScaledDepth = it }

            val shader = (depthRuntimeShader as? RuntimeShader) ?: RuntimeShader(depthShaderCode).also {
                it.setInputShader(
                    "uImage",
                    BitmapShader(img, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                )
                it.setInputShader(
                    "uDepth",
                    BitmapShader(scaledDepth, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                )
                it.setFloatUniform("uImageSize", img.width.toFloat(), img.height.toFloat())
                depthRuntimeShader = it
            }

            shader.setFloatUniform("uResolution", w, h)
            shader.setFloatUniform("uOffset", -tiltX, -tiltY)

            val paint = Paint().apply {
                this.shader = shader
            }
            canvas.drawRect(0f, 0f, w, h, paint)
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

        private fun parseIsoTimeToHour(iso: String): Float? {
            val idx = iso.indexOf('T')
            if (idx < 0 || iso.length < idx + 6) return null
            val hh = iso.substring(idx + 1, idx + 3).toFloatOrNull() ?: return null
            val mm = iso.substring(idx + 4, idx + 6).toFloatOrNull() ?: return null
            return hh + mm / 60f
        }

        private fun fetchWeatherIfNeeded(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && now - lastFetch < 10 * 60 * 1000) return
            if (force && now - lastFetch < 5_000L) return
            lastFetch = now

            executor.execute {
                try {
                    val (lat, lon) = getCoordinates()
                    lastLat = lat
                    lastLon = lon
                    val urlStr =
                        "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                            "&current=weather_code,is_day,precipitation,cloud_cover,temperature_2m" +
                            "&daily=sunrise,sunset&timezone=auto"
                    val conn = URL(urlStr).openConnection() as HttpURLConnection
                    conn.connectTimeout = 5000
                    conn.readTimeout = 5000
                    val response = conn.inputStream.bufferedReader().readText()
                    val root = JSONObject(response)
                    val current = root.getJSONObject("current")
                    weatherCode = current.getInt("weather_code")
                    isDay = current.getInt("is_day")
                    precipitation = current.optDouble("precipitation", 0.0)
                    cloudCover = current.optDouble("cloud_cover", 0.0)
                    val tempVal = current.optDouble("temperature_2m", Double.NaN)
                    if (!tempVal.isNaN()) {
                        temperatureC = tempVal
                    }

                    val daily = root.optJSONObject("daily")
                    val sunriseArr = daily?.optJSONArray("sunrise")
                    val sunsetArr = daily?.optJSONArray("sunset")
                    if (sunriseArr != null && sunriseArr.length() > 0 && sunsetArr != null && sunsetArr.length() > 0) {
                        meteoSunriseHour = parseIsoTimeToHour(sunriseArr.getString(0))
                        meteoSunsetHour = parseIsoTimeToHour(sunsetArr.getString(0))
                    }
                } catch (_: Exception) {
                }
            }
        }

        private fun computeSolarWindow(
            latDeg: Double,
            lonDeg: Double,
            cal: Calendar,
            solarMode: String
        ): Pair<Float, Float> {
            if (solarMode == "fixed") {
                return Pair(6.0f, 20.5f)
            }
            if (solarMode == "auto" && meteoSunriseHour != null && meteoSunsetHour != null) {
                return Pair(meteoSunriseHour!!, meteoSunsetHour!!)
            }

            val dayOfYear = when (solarMode) {
                "winter_solstice" -> if (latDeg >= 0.0) 355 else 172
                "summer_solstice" -> if (latDeg >= 0.0) 172 else 355
                "equinox" -> 80
                else -> cal.get(Calendar.DAY_OF_YEAR)
            }

            val tzOffsetHours = cal.timeZone.getOffset(cal.timeInMillis) / 3600000.0
            val bRad = (2.0 * PI / 365.0) * (dayOfYear - 81)
            val eqTimeMin = 9.87 * sin(2.0 * bRad) - 7.53 * cos(bRad) - 1.5 * sin(bRad)
            val declRad = Math.toRadians(23.44) * sin((2.0 * PI / 365.0) * (dayOfYear - 81))
            val latRad = Math.toRadians(latDeg)

            val zenithRad = Math.toRadians(90.833)
            val cosHa = ((cos(zenithRad) / (cos(latRad) * cos(declRad))) - tan(latRad) * tan(declRad))
                .coerceIn(-1.0, 1.0)
            val haDeg = Math.toDegrees(acos(cosHa))

            val lstmDeg = 15.0 * tzOffsetHours
            val solarNoonMin = 720.0 - 4.0 * (lonDeg - lstmDeg) - eqTimeMin
            val halfDayMin = haDeg * 4.0

            val sunriseHour = ((solarNoonMin - halfDayMin) / 60.0).toFloat().coerceIn(3.5f, 10.5f)
            val sunsetHour = ((solarNoonMin + halfDayMin) / 60.0).toFloat().coerceIn(14.5f, 22.5f)
            return Pair(sunriseHour, sunsetHour)
        }

        private fun drawWeatherIcon(
            canvas: Canvas,
            cx: Float,
            cy: Float,
            size: Float,
            code: Int,
            isDayNow: Boolean,
            alpha: Int,
            darkBacking: Boolean
        ) {
            val strokeColor = if (darkBacking) {
                Color.argb(alpha, 255, 255, 255)
            } else {
                Color.argb(alpha, 232, 240, 250)
            }
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = strokeColor
                style = Paint.Style.STROKE
                strokeWidth = size * 0.105f
                strokeCap = Paint.Cap.ROUND
                setShadowLayer(size * 0.18f, 0f, size * 0.06f, Color.argb(185, 0, 0, 0))
            }
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = strokeColor
                style = Paint.Style.FILL
                setShadowLayer(size * 0.18f, 0f, size * 0.06f, Color.argb(185, 0, 0, 0))
            }

            val r = size * 0.44f
            when {
                code >= 95 -> {
                    canvas.drawCircle(cx, cy - r * 0.15f, r * 0.52f, fillPaint)
                    val path = Path().apply {
                        moveTo(cx + r * 0.08f, cy + r * 0.05f)
                        lineTo(cx - r * 0.25f, cy + r * 0.52f)
                        lineTo(cx + r * 0.04f, cy + r * 0.52f)
                        lineTo(cx - r * 0.16f, cy + r * 0.98f)
                        lineTo(cx + r * 0.34f, cy + r * 0.40f)
                        lineTo(cx + r * 0.06f, cy + r * 0.40f)
                        close()
                    }
                    canvas.drawPath(path, fillPaint)
                }
                code in 71..77 || code in 85..86 -> {
                    canvas.drawCircle(cx, cy - r * 0.2f, r * 0.48f, fillPaint)
                    canvas.drawCircle(cx - r * 0.3f, cy + r * 0.45f, r * 0.12f, fillPaint)
                    canvas.drawCircle(cx + r * 0.28f, cy + r * 0.55f, r * 0.12f, fillPaint)
                }
                code in 51..67 || code in 80..82 -> {
                    canvas.drawCircle(cx, cy - r * 0.2f, r * 0.48f, fillPaint)
                    canvas.drawLine(cx - r * 0.25f, cy + r * 0.32f, cx - r * 0.35f, cy + r * 0.72f, strokePaint)
                    canvas.drawLine(cx + r * 0.22f, cy + r * 0.32f, cx + r * 0.12f, cy + r * 0.72f, strokePaint)
                }
                code in 2..3 || code == 45 || code == 48 -> {
                    canvas.drawCircle(cx - r * 0.28f, cy + r * 0.08f, r * 0.38f, fillPaint)
                    canvas.drawCircle(cx + r * 0.26f, cy + r * 0.12f, r * 0.32f, fillPaint)
                    canvas.drawRoundRect(
                        cx - r * 0.55f, cy + r * 0.05f,
                        cx + r * 0.55f, cy + r * 0.44f,
                        r * 0.2f, r * 0.2f, fillPaint
                    )
                }
                isDayNow -> {
                    canvas.drawCircle(cx, cy, r * 0.46f, strokePaint)
                    for (i in 0 until 8) {
                        val ang = i * PI / 4.0
                        val x1 = cx + (cos(ang) * r * 0.68f).toFloat()
                        val y1 = cy + (sin(ang) * r * 0.68f).toFloat()
                        val x2 = cx + (cos(ang) * r * 0.98f).toFloat()
                        val y2 = cy + (sin(ang) * r * 0.98f).toFloat()
                        canvas.drawLine(x1, y1, x2, y2, strokePaint)
                    }
                }
                else -> {
                    canvas.drawCircle(cx, cy, r * 0.54f, strokePaint)
                    val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.argb((alpha * 0.85f).toInt(), 10, 16, 30)
                    }
                    canvas.drawCircle(cx + r * 0.28f, cy - r * 0.18f, r * 0.44f, maskPaint)
                }
            }
        }

        private fun drawDiscreteOverlay(
            canvas: Canvas,
            w: Float,
            h: Float,
            nowDate: Date,
            activeCode: Int,
            isDayNow: Boolean,
            moonIntensity: Float
        ) {
            val isBrightDay = isDayNow && moonIntensity < 0.35f
            val baseAlpha = if (isBrightDay) 222 else 196
            val secondaryAlpha = if (isBrightDay) 212 else 184

            val dateText = dateFormatter.format(nowDate).lowercase(dateLocale)
            val tempText = temperatureC?.let { "${it.roundToInt()}°" } ?: "--°"
            val timeText = timeFormatter.format(nowDate)

            val centerX = w * 0.5f
            val topY = h * 0.24f

            val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(secondaryAlpha, 255, 255, 255)
                textSize = w * 0.056f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setShadowLayer(w * 0.028f, 0f, w * 0.008f, Color.argb(195, 0, 0, 0))
            }

            val iconSize = w * 0.072f
            val gap = w * 0.028f
            val dateWidth = metaPaint.measureText(dateText)
            val tempWidth = metaPaint.measureText(tempText)
            val metaTotalWidth = dateWidth + gap + iconSize + gap + tempWidth

            val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(baseAlpha, 255, 255, 255)
                textSize = w * 0.195f
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                letterSpacing = 0.02f
                setShadowLayer(w * 0.042f, 0f, w * 0.012f, Color.argb(210, 0, 0, 0))
            }

            val clockY = topY + w * 0.215f
            val pillLeft = centerX - w * 0.42f
            val pillRight = centerX + w * 0.42f
            val pillTop = topY - metaPaint.textSize * 1.15f
            val pillBottom = clockY + w * 0.035f

            val backingAlpha = if (isBrightDay) 78 else 54
            val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(backingAlpha, 8, 14, 24)
            }
            canvas.drawRoundRect(pillLeft, pillTop, pillRight, pillBottom, w * 0.06f, w * 0.06f, pillPaint)

            val metaStartX = centerX - metaTotalWidth * 0.5f
            canvas.drawText(dateText, metaStartX, topY, metaPaint)

            val iconCenterX = metaStartX + dateWidth + gap + iconSize * 0.5f
            val iconCenterY = topY - metaPaint.textSize * 0.34f
            drawWeatherIcon(canvas, iconCenterX, iconCenterY, iconSize, activeCode, isDayNow, secondaryAlpha, isBrightDay)

            val tempStartX = iconCenterX + iconSize * 0.5f + gap
            canvas.drawText(tempText, tempStartX, topY, metaPaint)

            canvas.drawText(timeText, centerX, clockY, clockPaint)
        }

        private fun drawFrame() {
            val holder: SurfaceHolder = surfaceHolder
            var canvas: Canvas? = null
            try {
                canvas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    holder.lockHardwareCanvas()
                } else {
                    holder.lockCanvas()
                } ?: return

                val w = canvas.width.toFloat()
                val h = canvas.height.toFloat()
                time += 0.05f

                val bgOffsetX = tiltX * 28f
                val bgOffsetY = -tiltY * 22f
                val fgOffsetX = -tiltX * 70f
                val fgOffsetY = tiltY * 52f

                val prefs = getSharedPreferences("fondo_clima_prefs", Context.MODE_PRIVATE)
                val mode = prefs.getString("weather_mode", "auto") ?: "auto"
                val showCelestial = prefs.getBoolean("show_celestial", true)
                val showClockOverlay = prefs.getBoolean("show_clock_overlay", true)
                val manualCloudIntensity = prefs.getFloat("cloud_intensity", 0.65f).coerceIn(0f, 1f)
                val solarMode = prefs.getString("solar_mode", "auto") ?: "auto"

                val activeCode: Int
                val activePrecip: Double

                when (mode) {
                    "sun" -> { activeCode = 0; activePrecip = 0.0 }
                    "night" -> { activeCode = 0; activePrecip = 0.0 }
                    "fog" -> { activeCode = 45; activePrecip = 0.0 }
                    "drizzle" -> { activeCode = 51; activePrecip = 0.4 }
                    "rain" -> { activeCode = 65; activePrecip = 5.0 }
                    "storm" -> { activeCode = 95; activePrecip = 6.0 }
                    "snow" -> { activeCode = 73; activePrecip = 0.0 }
                    "cloudy", "clouds" -> { activeCode = 3; activePrecip = 0.0 }
                    else -> { activeCode = weatherCode; activePrecip = precipitation }
                }

                val isStorm = activeCode >= 95
                val isRaining = activeCode in 51..67 || activeCode in 80..82 || isStorm || activePrecip > 0.0
                val isSnowing = activeCode in 71..77 || activeCode in 85..86
                val isFoggy = activeCode == 45 || activeCode == 48
                val isCloudy = activeCode == 2 || activeCode == 3

                // Factor de nubosidad (0f..1f) para graduar densidad y ambiente
                val cloudFactor: Float = when {
                    mode == "cloudy" || mode == "clouds" -> manualCloudIntensity.coerceIn(0.35f, 1f)
                    mode == "auto" -> {
                        val raw = (cloudCover / 100.0).toFloat().coerceIn(0f, 1f)
                        when (activeCode) {
                            2 -> raw.coerceIn(0.30f, 0.65f)
                            3 -> raw.coerceIn(0.70f, 1.0f)
                            else -> raw
                        }
                    }
                    else -> 0.55f
                }

                val isHeavy = isStorm || activePrecip >= 4.0 || activeCode in listOf(65, 82)
                if (isRaining && !isSnowing) {
                    val wetRate = if (isHeavy) 0.0045f else 0.0022f
                    wetness = (wetness + wetRate).coerceIn(0f, 1f)
                } else {
                    wetness = (wetness - 0.0018f).coerceIn(0f, 1f)
                }

                val camMatrix = Matrix()
                camera3D.save()
                camera3D.rotateY(-tiltX * 4.5f)
                camera3D.rotateX(-tiltY * 3.5f)
                camera3D.getMatrix(camMatrix)
                camera3D.restore()
                camMatrix.preTranslate(-w / 2f, -h / 2f)
                camMatrix.postTranslate(w / 2f, h / 2f)

                val bmp = backgroundBitmap
                val depth = depthBitmap

                // 1. Foto principal con Shader Espacial o respaldo limpio con zoom 1.10f
                if (bmp != null) {
                    var usedShader = false
                    if (depth != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        try {
                            drawWithDepthShader(canvas, bmp, depth, w, h)
                            usedShader = true
                        } catch (_: Exception) {
                            usedShader = false
                        }
                    }

                    if (!usedShader) {
                        val scale = maxOf(w / bmp.width, h / bmp.height) * 1.10f
                        val dx = (w - bmp.width * scale) / 2f + bgOffsetX
                        val dy = (h - bmp.height * scale) / 2f + bgOffsetY

                        canvas.save()
                        canvas.concat(camMatrix)
                        val bgMatrix = Matrix().apply {
                            setScale(scale, scale)
                            postTranslate(dx, dy)
                        }
                        canvas.drawBitmap(bmp, bgMatrix, null)
                        canvas.restore()
                    }

                    // Sombra de contacto suave detrás de la inclinación
                    val mask = subjectMask
                    if (mask != null) {
                        val maskScale = maxOf(w / mask.width, h / mask.height) * 1.10f
                        val shadowDx = (w - mask.width * maskScale) / 2f + bgOffsetX - tiltX * 16f
                        val shadowDy = (h - mask.height * maskScale) / 2f + bgOffsetY + tiltY * 12f
                        val shadowMatrix = Matrix().apply {
                            setScale(maskScale, maskScale)
                            postTranslate(shadowDx, shadowDy)
                        }
                        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            alpha = 32
                            colorFilter = PorterDuffColorFilter(
                                Color.rgb(6, 10, 18),
                                PorterDuff.Mode.SRC_IN
                            )
                        }
                        canvas.drawBitmap(mask, shadowMatrix, shadowPaint)
                    }

                    if (wetness > 0.02f) {
                        val wetTint = Paint().apply {
                            color = Color.argb((wetness * 42f).toInt(), 10, 22, 38)
                        }
                        canvas.drawRect(0f, 0f, w, h, wetTint)
                    }
                } else {
                    canvas.drawColor(Color.parseColor("#1a1f2c"))
                }

                // 2. CICLO SOLAR Y LUNAR ASTRONÓMICO / ESTACIONAL CON LENS FLARE ÓPTICO REAL
                val cal = Calendar.getInstance(TimeZone.getDefault())
                val hourFloat = cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60f
                val (sunriseHour, sunsetHour) = computeSolarWindow(lastLat, lastLon, cal, solarMode)
                val daySpan = (sunsetHour - sunriseHour).coerceAtLeast(4f)
                val twilightSpan = 1.15f

                val sunProgress = ((hourFloat - sunriseHour) / daySpan).coerceIn(0f, 1f)
                val nightSpan = (24f - daySpan).coerceAtLeast(4f)
                val nightHour = if (hourFloat >= sunsetHour) {
                    hourFloat - sunsetHour
                } else {
                    (24f - sunsetHour) + hourFloat
                }
                val moonProgress = (nightHour / nightSpan).coerceIn(0f, 1f)

                val sunIntensity: Float = when (mode) {
                    "sun" -> 1.0f
                    "night" -> 0.0f
                    else -> {
                        when {
                            hourFloat <= sunriseHour - twilightSpan || hourFloat >= sunsetHour + twilightSpan -> 0.0f
                            hourFloat < sunriseHour + twilightSpan * 0.6f ->
                                ((hourFloat - (sunriseHour - twilightSpan)) / (twilightSpan * 1.6f)).coerceIn(0f, 1f)
                            hourFloat <= sunsetHour - twilightSpan * 0.6f -> 1.0f
                            else ->
                                ((sunsetHour + twilightSpan - hourFloat) / (twilightSpan * 1.6f)).coerceIn(0f, 1f)
                        }
                    }
                }
                val moonIntensity = (1.0f - sunIntensity * 1.8f).coerceIn(0f, 1f)
                val isDayNow = when (mode) {
                    "sun" -> true
                    "night" -> false
                    else -> sunIntensity > 0.35f
                }

                val tintPaint = Paint()

                // --- CAPA NOCTURNA ---
                if (moonIntensity > 0.01f) {
                    tintPaint.shader = LinearGradient(
                        0f, 0f, 0f, h,
                        intArrayOf(
                            Color.argb((235 * moonIntensity).toInt(), 3, 6, 18),
                            Color.argb((200 * moonIntensity).toInt(), 6, 12, 30),
                            Color.argb((110 * moonIntensity).toInt(), 10, 16, 36)
                        ),
                        floatArrayOf(0f, 0.50f, 1f),
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, 0f, w, h, tintPaint)

                    if (!isFoggy && !isStorm) {
                        val starPaint = Paint().apply { isAntiAlias = true }
                        for (s in stars) {
                            if (isPointOnSubject(s[0], s[1])) continue

                            val sx = s[0] * w + fgOffsetX * 0.25f
                            val sy = s[1] * h + fgOffsetY * 0.25f
                            val horizonFade = (1f - ((s[1] - 0.22f) / 0.16f).coerceIn(0f, 1f))
                            val twinkle = (sin((time * s[4] + s[3]).toDouble()).toFloat() + 1f) * 0.5f
                            val cloudStarScale = if (isCloudy) (1f - cloudFactor * 0.75f).coerceIn(0.15f, 1f) else 1f
                            val alpha = ((75 + twinkle * 180) * horizonFade * moonIntensity * cloudStarScale).toInt().coerceIn(0, 255)

                            if (alpha > 8) {
                                starPaint.color = Color.argb(alpha, 240, 248, 255)
                                canvas.drawCircle(sx, sy, s[2], starPaint)
                            }
                        }

                        if (showCelestial) {
                            val moonScale = if (isCloudy) (0.72f - cloudFactor * 0.42f).coerceIn(0.25f, 0.85f) else 1.0f
                            val mp = if (mode == "night") 0.30f else moonProgress
                            val moonX = w * (1.06f - 1.12f * mp) + bgOffsetX * 0.35f
                            val moonArc = sin(mp * PI).toFloat()
                            val moonY = h * (0.42f - 0.20f * moonArc) + bgOffsetY * 0.35f

                            val moonHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                shader = RadialGradient(
                                    moonX, moonY, w * 0.25f,
                                    Color.argb((95 * moonIntensity * moonScale).toInt(), 200, 225, 255),
                                    Color.TRANSPARENT,
                                    Shader.TileMode.CLAMP
                                )
                            }
                            canvas.drawCircle(moonX, moonY, w * 0.25f, moonHalo)

                            val moonCore = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = Color.argb((245 * moonIntensity * moonScale).toInt(), 245, 250, 255)
                            }
                            canvas.drawCircle(moonX, moonY, w * 0.048f, moonCore)
                        }
                    }
                }

                // --- CAPA DIURNA (Cielo azul solo si NO está nublado) ---
                if (sunIntensity > 0.01f && !isFoggy && !isStorm && !isCloudy) {
                    val isClearForSun = mode == "sun" || activeCode == 0 || activeCode == 1
                    val skyAlphaScale = if (isRaining) sunIntensity * 0.45f else sunIntensity

                    val skyPaint = Paint().apply {
                        shader = LinearGradient(
                            0f, 0f, 0f, h * 0.68f,
                            intArrayOf(
                                Color.argb((220 * skyAlphaScale).toInt().coerceIn(0, 220), 56, 152, 236),
                                Color.argb((165 * skyAlphaScale).toInt().coerceIn(0, 165), 125, 198, 250),
                                Color.argb(0, 200, 230, 255)
                            ),
                            floatArrayOf(0f, 0.52f, 1f),
                            Shader.TileMode.CLAMP
                        )
                    }
                    canvas.drawRect(0f, 0f, w, h, skyPaint)

                    if (isClearForSun && !isRaining) {
                        val sp = if (mode == "sun") 0.30f else sunProgress
                        val sunX = w * (1.06f - 1.12f * sp) + bgOffsetX * 0.4f
                        val sunArc = sin(sp * PI).toFloat()
                        val sunY = h * (0.42f - 0.18f * sunArc) + bgOffsetY * 0.4f

                        tintPaint.shader = RadialGradient(
                            if (showCelestial) sunX else w * 0.5f,
                            if (showCelestial) sunY else h * 0.25f,
                            w * 1.25f,
                            intArrayOf(
                                Color.argb((145 * sunIntensity).toInt(), 255, 245, 195),
                                Color.argb((60 * sunIntensity).toInt(), 255, 210, 125),
                                Color.TRANSPARENT
                            ),
                            floatArrayOf(0f, 0.45f, 1f),
                            Shader.TileMode.CLAMP
                        )
                        canvas.drawRect(0f, 0f, w, h, tintPaint)

                        if (showCelestial) {
                            val pulse = 1.0f + sin(time * 0.6f) * 0.03f

                            val coronaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                shader = RadialGradient(
                                    sunX, sunY, w * 0.48f * pulse,
                                    intArrayOf(
                                        Color.argb((190 * sunIntensity).toInt(), 255, 255, 250),
                                        Color.argb((110 * sunIntensity).toInt(), 220, 238, 255),
                                        Color.argb((45 * sunIntensity).toInt(), 160, 205, 255),
                                        Color.TRANSPARENT
                                    ),
                                    floatArrayOf(0f, 0.18f, 0.48f, 1f),
                                    Shader.TileMode.CLAMP
                                )
                            }
                            canvas.drawCircle(sunX, sunY, w * 0.48f * pulse, coronaPaint)

                            val flareStreakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                strokeCap = Paint.Cap.ROUND
                                strokeWidth = 5.5f * sunIntensity
                                shader = LinearGradient(
                                    -w * 0.55f, 0f, w * 0.55f, 0f,
                                    intArrayOf(
                                        Color.TRANSPARENT,
                                        Color.argb((22 * sunIntensity).toInt(), 225, 240, 255),
                                        Color.argb((95 * sunIntensity).toInt(), 255, 255, 245),
                                        Color.argb((22 * sunIntensity).toInt(), 225, 240, 255),
                                        Color.TRANSPARENT
                                    ),
                                    floatArrayOf(0f, 0.30f, 0.50f, 0.70f, 1f),
                                    Shader.TileMode.CLAMP
                                )
                            }
                            canvas.save()
                            canvas.translate(sunX, sunY)
                            canvas.rotate(-26f + tiltX * 1.5f)
                            canvas.drawLine(-w * 0.55f, 0f, w * 0.55f, 0f, flareStreakPaint)
                            canvas.restore()

                            val sunCoreSoft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                shader = RadialGradient(
                                    sunX, sunY, w * 0.088f * pulse,
                                    intArrayOf(
                                        Color.argb((255 * sunIntensity).toInt(), 255, 255, 255),
                                        Color.argb((240 * sunIntensity).toInt(), 255, 253, 238),
                                        Color.argb((120 * sunIntensity).toInt(), 255, 245, 210),
                                        Color.TRANSPARENT
                                    ),
                                    floatArrayOf(0f, 0.38f, 0.65f, 1f),
                                    Shader.TileMode.CLAMP
                                )
                            }
                            canvas.drawCircle(sunX, sunY, w * 0.088f * pulse, sunCoreSoft)

                            val centerX = w * 0.5f
                            val centerY = h * 0.5f
                            val vx = centerX - sunX
                            val vy = centerY - sunY

                            val flarePaint = Paint(Paint.ANTI_ALIAS_FLAG)

                            val f1x = sunX + vx * 0.32f
                            val f1y = sunY + vy * 0.32f
                            val r1 = w * 0.12f
                            flarePaint.style = Paint.Style.FILL
                            flarePaint.shader = RadialGradient(
                                f1x, f1y, r1,
                                intArrayOf(
                                    Color.argb((6 * sunIntensity).toInt(), 255, 255, 255),
                                    Color.argb((18 * sunIntensity).toInt(), 255, 235, 200),
                                    Color.argb((34 * sunIntensity).toInt(), 210, 235, 255),
                                    Color.TRANSPARENT
                                ),
                                floatArrayOf(0f, 0.72f, 0.90f, 1f),
                                Shader.TileMode.CLAMP
                            )
                            canvas.drawCircle(f1x, f1y, r1, flarePaint)

                            val f2x = centerX + vx * 0.55f
                            val f2y = centerY + vy * 0.55f
                            val r2 = w * 0.19f
                            flarePaint.shader = RadialGradient(
                                f2x, f2y, r2,
                                intArrayOf(
                                    Color.argb((10 * sunIntensity).toInt(), 180, 220, 255),
                                    Color.argb((26 * sunIntensity).toInt(), 200, 235, 255),
                                    Color.TRANSPARENT
                                ),
                                floatArrayOf(0f, 0.80f, 1f),
                                Shader.TileMode.CLAMP
                            )
                            canvas.drawCircle(f2x, f2y, r2, flarePaint)

                            val f3x = centerX + vx * 0.62f
                            val f3y = centerY + vy * 0.62f
                            val r3 = w * 0.048f
                            flarePaint.shader = RadialGradient(
                                f3x, f3y, r3,
                                intArrayOf(
                                    Color.argb((12 * sunIntensity).toInt(), 180, 255, 235),
                                    Color.argb((38 * sunIntensity).toInt(), 220, 250, 255),
                                    Color.TRANSPARENT
                                ),
                                floatArrayOf(0f, 0.75f, 1f),
                                Shader.TileMode.CLAMP
                            )
                            canvas.drawCircle(f3x, f3y, r3, flarePaint)

                            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                shader = RadialGradient(
                                    f3x - w * 0.01f, f3y + w * 0.008f, w * 0.016f,
                                    Color.argb((150 * sunIntensity).toInt(), 170, 255, 235),
                                    Color.TRANSPARENT,
                                    Shader.TileMode.CLAMP
                                )
                            }
                            canvas.drawCircle(f3x - w * 0.01f, f3y + w * 0.008f, w * 0.016f, dotPaint)
                        }
                    }
                }

                // 3. Cúmulos de nubes graduados por cloudFactor en la parte superior (sin velo de niebla)
                if (isCloudy && !isFoggy && !isStorm) {
                    val densityScale = (0.45f + cloudFactor * 0.75f).coerceIn(0.45f, 1.20f)

                    if (sunIntensity > 0.05f) {
                        val overcastTint = Paint().apply {
                            shader = LinearGradient(
                                0f, 0f, 0f, h * 0.34f,
                                intArrayOf(
                                    Color.argb((cloudFactor * 48f * sunIntensity).toInt().coerceIn(0, 56), 115, 128, 145),
                                    Color.TRANSPARENT
                                ),
                                floatArrayOf(0f, 1f),
                                Shader.TileMode.CLAMP
                            )
                        }
                        canvas.drawRect(0f, 0f, w, h * 0.34f, overcastTint)
                    }

                    if (showCelestial && sunIntensity > 0.05f && !isRaining) {
                        val sp = sunProgress
                        val sunX = w * (1.06f - 1.12f * sp) + bgOffsetX * 0.35f
                        val sunArc = sin(sp * PI).toFloat()
                        val sunY = h * (0.25f - 0.09f * sunArc) + bgOffsetY * 0.35f
                        val sunDimFactor = (1.15f - cloudFactor * 0.65f).coerceIn(0.35f, 1.0f)
                        val sunDimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            shader = RadialGradient(
                                sunX, sunY, w * 0.21f,
                                Color.argb((98 * sunIntensity * sunDimFactor).toInt(), 255, 245, 215),
                                Color.TRANSPARENT,
                                Shader.TileMode.CLAMP
                            )
                        }
                        canvas.drawCircle(sunX, sunY, w * 0.21f, sunDimPaint)
                    }

                    val lobePaint = Paint(Paint.ANTI_ALIAS_FLAG)
                    for (layer in 0..2) {
                        val layerParallax = when (layer) {
                            0 -> 0.22f
                            1 -> 0.48f
                            else -> 0.80f
                        }
                        val bobAmp = when (layer) {
                            0 -> 2.5f
                            1 -> 4.0f
                            else -> 5.5f
                        }
                        val topAlpha = (when (layer) {
                            0 -> 66f
                            1 -> 108f
                            else -> 146f
                        } * densityScale).toInt().coerceIn(0, 210)
                        val baseAlpha = (when (layer) {
                            0 -> 44f
                            1 -> 74f
                            else -> 104f
                        } * densityScale).toInt().coerceIn(0, 170)

                        for (c in cloudBanks) {
                            if (c[4].toInt() != layer) continue

                            val bobY = sin((time * (0.16f + layer * 0.05f) + c[0] * 4f).toDouble()).toFloat() * bobAmp
                            val cx = c[0] * w + fgOffsetX * layerParallax
                            val cy = c[1] * h + bobY + fgOffsetY * layerParallax
                            val r = c[2] * w * (0.92f + cloudFactor * 0.22f)

                            lobePaint.shader = RadialGradient(
                                cx, cy + r * 0.28f, r * 1.48f,
                                Color.argb(baseAlpha, 158, 170, 186),
                                Color.TRANSPARENT,
                                Shader.TileMode.CLAMP
                            )
                            canvas.drawOval(
                                cx - r * 1.58f, cy - r * 0.15f,
                                cx + r * 1.58f, cy + r * 0.88f,
                                lobePaint
                            )

                            val offsets = arrayOf(
                                Pair(-r * 0.84f, r * 0.08f),
                                Pair(-r * 0.18f, -r * 0.26f),
                                Pair(r * 0.48f, -r * 0.08f),
                                Pair(r * 0.98f, r * 0.14f)
                            )
                            val scales = floatArrayOf(0.90f, 1.16f, 0.98f, 0.78f)

                            for (k in offsets.indices) {
                                val lx = cx + offsets[k].first
                                val ly = cy + offsets[k].second
                                val lr = r * scales[k]
                                lobePaint.shader = RadialGradient(
                                    lx, ly - lr * 0.12f, lr * 1.16f,
                                    intArrayOf(
                                        Color.argb(topAlpha, 238, 243, 249),
                                        Color.argb((topAlpha * 0.46f).toInt(), 198, 208, 222),
                                        Color.TRANSPARENT
                                    ),
                                    floatArrayOf(0f, 0.56f, 1f),
                                    Shader.TileMode.CLAMP
                                )
                                canvas.drawCircle(lx, ly, lr, lobePaint)
                            }

                            c[0] += c[3] * (0.85f + cloudFactor * 0.35f)
                            if (c[0] > 1.55f) {
                                c[0] = -0.55f
                                c[1] = when (layer) {
                                    0 -> 0.035f + Random.nextFloat() * 0.075f
                                    1 -> 0.075f + Random.nextFloat() * 0.085f
                                    else -> 0.115f + Random.nextFloat() * 0.080f
                                }
                            }
                        }
                    }
                }

                // 4. Efecto MOJADO PROGRESIVO sobre la silueta
                val mask = subjectMask
                if (bmp != null && mask != null && wetness > 0.01f) {
                    val maskScale = maxOf(w / mask.width, h / mask.height) * 1.10f
                    val mdx = (w - mask.width * maskScale) / 2f + bgOffsetX
                    val mdy = (h - mask.height * maskScale) / 2f + bgOffsetY
                    val subjectMatrix = Matrix().apply {
                        setScale(maskScale, maskScale)
                        postTranslate(mdx, mdy)
                    }

                    canvas.save()
                    if (depth == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        canvas.concat(camMatrix)
                    }

                    val darkenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        alpha = (wetness * 65f).toInt().coerceIn(0, 75)
                        colorFilter = PorterDuffColorFilter(
                            Color.rgb(15, 25, 38),
                            PorterDuff.Mode.SRC_IN
                        )
                    }
                    canvas.drawBitmap(mask, subjectMatrix, darkenPaint)

                    val wetSheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        alpha = (wetness * 36f).toInt().coerceIn(0, 44)
                        colorFilter = PorterDuffColorFilter(
                            Color.rgb(210, 232, 255),
                            PorterDuff.Mode.SRC_IN
                        )
                    }
                    canvas.drawBitmap(mask, subjectMatrix, wetSheenPaint)
                    canvas.restore()
                }

                // 5. Niebla 3D multicapa
                if (isFoggy) {
                    val baseFog = Paint().apply {
                        color = Color.argb(35, 195, 205, 218)
                    }
                    canvas.drawRect(0f, 0f, w, h, baseFog)

                    val bankPaint = Paint().apply { isAntiAlias = true }
                    for (layer in 0..2) {
                        val layerParallax = (layer + 1) * 0.6f
                        for (b in fogBanks) {
                            if (b[4].toInt() != layer) continue

                            val cx = b[0] * w + fgOffsetX * layerParallax
                            val cy = b[1] * h + fgOffsetY * layerParallax
                            val r = b[2] * maxOf(w, h)

                            val alpha = when (layer) {
                                0 -> 55
                                1 -> 90
                                else -> 120
                            }

                            canvas.save()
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

                // 6. Lluvia graduada + Salpicaduras + Gotas escurriendo sobre la silueta + Gotas en cristal
                if (isRaining && !isSnowing) {
                    val (activeDrops, speedFactor) = when {
                        isHeavy -> Pair(drops.size, 1.35f)
                        activePrecip >= 1.0 || activeCode in listOf(61, 63, 80, 81) -> Pair(95, 1.0f)
                        else -> Pair(45, 0.7f)
                    }

                    val rainPaint = Paint().apply {
                        isAntiAlias = true
                        strokeCap = Paint.Cap.ROUND
                    }
                    for (i in 0 until activeDrops) {
                        val d = drops[i]
                        val x = d[0] * w + fgOffsetX
                        val y = d[1] * h + fgOffsetY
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

                    val dripTrailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        strokeCap = Paint.Cap.ROUND
                    }
                    val dripDropPaint = Paint(Paint.ANTI_ALIAS_FLAG)
                    val dripHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.argb(210, 255, 255, 255)
                    }
                    val activeDrips = if (isHeavy) subjectDrips.size else 16
                    for (i in 0 until activeDrips) {
                        val dr = subjectDrips[i]
                        if (dr[2] <= 0f) {
                            if (wetness > 0.12f && Random.nextFloat() < (0.04f + wetness * 0.10f)) {
                                val nx = Random.nextFloat()
                                val ny = 0.18f + Random.nextFloat() * 0.58f
                                if (isPointOnSubject(nx, ny)) {
                                    dr[0] = nx
                                    dr[1] = ny
                                    dr[2] = 1.0f
                                    dr[3] = 0.0022f + Random.nextFloat() * 0.0038f
                                    dr[4] = 2.8f + Random.nextFloat() * 3.8f
                                    dr[5] = 10f + Random.nextFloat() * 24f
                                }
                            }
                        } else {
                            val nx = dr[0]
                            val ny = dr[1]
                            if (!isPointOnSubject(nx, ny)) {
                                dr[2] = 0f
                            } else {
                                val dx = nx * w + bgOffsetX
                                val dy = ny * h + bgOffsetY
                                val r = dr[4]
                                val lifeAlpha = (dr[2] * (0.4f + wetness * 0.6f)).coerceIn(0f, 1f)

                                dripTrailPaint.color = Color.argb((lifeAlpha * 70f).toInt(), 215, 238, 255)
                                dripTrailPaint.strokeWidth = r * 0.65f
                                canvas.drawLine(dx, dy - dr[5], dx, dy, dripTrailPaint)

                                dripDropPaint.shader = RadialGradient(
                                    dx - r * 0.2f, dy - r * 0.2f, r * 1.2f,
                                    Color.argb((lifeAlpha * 140f).toInt(), 235, 248, 255),
                                    Color.argb((lifeAlpha * 35f).toInt(), 15, 30, 50),
                                    Shader.TileMode.CLAMP
                                )
                                canvas.drawOval(
                                    dx - r * 0.8f, dy - r * 1.1f,
                                    dx + r * 0.8f, dy + r * 1.1f,
                                    dripDropPaint
                                )
                                canvas.drawCircle(dx - r * 0.25f, dy - r * 0.35f, r * 0.25f, dripHighlightPaint)

                                dr[1] += dr[3] * speedFactor
                                dr[2] -= 0.012f
                            }
                        }
                    }

                    val splashPaint = Paint().apply {
                        isAntiAlias = true
                        style = Paint.Style.STROKE
                    }
                    for (sp in splashes) {
                        if (sp[2] <= 0f) {
                            val spawnChance = if (isHeavy) 0.25f else 0.10f
                            if (Random.nextFloat() < spawnChance) {
                                val nx = Random.nextFloat()
                                val ny = 0.20f + Random.nextFloat() * 0.78f
                                if (isPointOnSubject(nx, ny)) {
                                    sp[0] = nx
                                    sp[1] = ny
                                    sp[2] = 1.0f
                                    sp[3] = 8f + Random.nextFloat() * 14f
                                }
                            }
                        } else {
                            val progress = 1f - sp[2]
                            val radius = sp[3] * progress
                            val sx = sp[0] * w + bgOffsetX
                            val sy = sp[1] * h + bgOffsetY
                            val alpha = (sp[2] * 185).toInt().coerceIn(0, 255)

                            splashPaint.color = Color.argb(alpha, 225, 242, 255)
                            splashPaint.strokeWidth = 2.2f * sp[2] + 0.8f
                            canvas.drawOval(
                                sx - radius, sy - radius * 0.38f,
                                sx + radius, sy + radius * 0.38f,
                                splashPaint
                            )

                            sp[2] -= 0.09f
                        }
                    }

                    val activeGlassDrops = if (isHeavy) glassDrops.size else 14
                    val glassBodyPaint = Paint().apply { isAntiAlias = true }
                    val glassHighlightPaint = Paint().apply {
                        isAntiAlias = true
                        color = Color.argb(200, 255, 255, 255)
                    }
                    val trailPaint = Paint().apply {
                        isAntiAlias = true
                        strokeCap = Paint.Cap.ROUND
                    }

                    for (i in 0 until activeGlassDrops) {
                        val g = glassDrops[i]
                        val gx = g[0] * w + fgOffsetX * 0.35f
                        val gy = g[1] * h + fgOffsetY * 0.35f
                        val gr = g[2]

                        trailPaint.color = Color.argb(50, 220, 240, 255)
                        trailPaint.strokeWidth = gr * 0.75f
                        canvas.drawLine(gx, gy - g[4], gx, gy, trailPaint)

                        glassBodyPaint.shader = RadialGradient(
                            gx - gr * 0.2f, gy - gr * 0.2f, gr * 1.2f,
                            Color.argb(95, 230, 245, 255),
                            Color.argb(25, 10, 25, 45),
                            Shader.TileMode.CLAMP
                        )
                        canvas.drawOval(
                            gx - gr * 0.85f, gy - gr * 1.15f,
                            gx + gr * 0.85f, gy + gr * 1.15f,
                            glassBodyPaint
                        )

                        canvas.drawCircle(gx - gr * 0.28f, gy - gr * 0.38f, gr * 0.26f, glassHighlightPaint)

                        g[1] += g[3] * speedFactor
                        if (g[1] > 1.1f) {
                            g[1] = -0.05f
                            g[0] = Random.nextFloat()
                        }
                    }
                }

                // 7. Rayos / relámpagos en tormenta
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

                // 8. Nieve realista en 3 capas
                if (isSnowing) {
                    val snowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
                    for (s in snowflakes) {
                        val layer = s[4].toInt()
                        val r = s[2]
                        val parallax = when (layer) {
                            0 -> 0.45f
                            1 -> 1.0f
                            else -> 1.55f
                        }
                        val swayAmp = when (layer) {
                            0 -> 8f
                            1 -> 16f
                            else -> 26f
                        }
                        val x = s[0] * w + sin((time * (0.7f + layer * 0.2f) + s[3]).toDouble()).toFloat() * swayAmp + fgOffsetX * parallax
                        val y = s[1] * h + fgOffsetY * parallax

                        when (layer) {
                            0 -> {
                                snowPaint.shader = null
                                snowPaint.color = Color.argb(130, 235, 245, 255)
                                canvas.drawCircle(x, y, r, snowPaint)
                            }
                            1 -> {
                                snowPaint.shader = RadialGradient(
                                    x, y, r * 1.4f,
                                    Color.argb(215, 255, 255, 255),
                                    Color.argb(0, 255, 255, 255),
                                    Shader.TileMode.CLAMP
                                )
                                canvas.drawCircle(x, y, r * 1.4f, snowPaint)
                            }
                            else -> {
                                snowPaint.shader = RadialGradient(
                                    x, y, r * 1.8f,
                                    Color.argb(145, 245, 250, 255),
                                    Color.argb(0, 245, 250, 255),
                                    Shader.TileMode.CLAMP
                                )
                                canvas.drawCircle(x, y, r * 1.8f, snowPaint)
                            }
                        }

                        val speed = when (layer) {
                            0 -> 0.0028f + (r / 3000f)
                            1 -> 0.0052f + (r / 2000f)
                            else -> 0.0095f + (r / 1800f)
                        }
                        s[1] += speed
                        if (s[1] > 1.08f) {
                            s[1] = -0.08f
                            s[0] = Random.nextFloat()
                        }
                    }
                }

                // 9. Bloque fijo de fecha, icono de clima, temperatura y hora
                if (showClockOverlay) {
                    drawDiscreteOverlay(
                        canvas = canvas,
                        w = w,
                        h = h,
                        nowDate = cal.time,
                        activeCode = activeCode,
                        isDayNow = isDayNow,
                        moonIntensity = moonIntensity
                    )
                }
            } finally {
                if (canvas != null) {
                    holder.unlockCanvasAndPost(canvas)
                }
            }
        }
    }
}
