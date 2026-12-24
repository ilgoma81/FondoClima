package com.fondoclima

import android.Manifest
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var imgPreview: ImageView
    private lateinit var tvDepthStatus: TextView
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            try {
                val outFile = File(filesDir, "wallpaper_photo.jpg")
                contentResolver.openInputStream(uri)?.use { input ->
                    outFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                updatePreviews()
                Toast.makeText(this, "Foto guardada. Generando mapa 3D...", Toast.LENGTH_SHORT).show()
                generateDepthFromSavedPhoto()
            } catch (_: Exception) {
                Toast.makeText(this, "No se pudo guardar la foto", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val pickDepthMap = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    val outFile = File(filesDir, "wallpaper_depth.png")
                    outFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                updatePreviews()
                Toast.makeText(this, "Mapa 3D (Depth Map) externo guardado", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(this, "No se pudo guardar el mapa 3D", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val requestLocationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            val fineGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val coarseGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (!fineGranted && !coarseGranted) {
                requestLocationPermission.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }

            val rootBg = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.parseColor("#0B1020"),
                    Color.parseColor("#111A2E"),
                    Color.parseColor("#090E1A")
                )
            )

            val scrollView = ScrollView(this).apply {
                background = rootBg
                isFillViewport = true
            }

            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(28), dp(20), dp(36))
            }

            // --- CABECERA ---
            val tvTitle = TextView(this).apply {
                text = "FondoClima 3D"
                textSize = 28f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
            }
            val tvSubtitle = TextView(this).apply {
                text = "Fondo animado con clima en tiempo real y profundidad"
                textSize = 14f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, dp(4), 0, dp(20))
            }
            container.addView(tvTitle)
            container.addView(tvSubtitle)

            // --- TARJETA DE VISTA PREVIA ---
            val previewCard = createCard().apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(14), dp(14), dp(14))
            }

            imgPreview = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(210)
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundedRect("#1E293B", 16f)
                outlineProvider = ViewOutlineProvider.BACKGROUND
                clipToOutline = true
            }

            val statusRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(12), dp(4), dp(2))
            }

            val tvStatusLabel = TextView(this).apply {
                text = "Efecto 3D (Depth Map):"
                textSize = 13f
                setTextColor(Color.parseColor("#CBD5E1"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            tvDepthStatus = TextView(this).apply {
                text = "Modo normal"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(10), dp(4), dp(10), dp(4))
            }

            statusRow.addView(tvStatusLabel)
            statusRow.addView(tvDepthStatus)
            previewCard.addView(imgPreview)
            previewCard.addView(statusRow)
            container.addView(previewCard, marginParams(bottom = 18))

            // --- TARJETA DE IMÁGENES ---
            val mediaCard = createCard().apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }

            mediaCard.addView(sectionHeader("Imagen y profundidad"))

            val btnPickPhoto = styledButton(
                text = "Elegir foto principal",
                bgColor = "#2563EB",
                textColor = "#FFFFFF"
            ).apply {
                setOnClickListener { pickImage.launch("image/*") }
            }

            val btnAutoDepth = styledButton(
                text = "Generar mapa 3D automáticamente",
                bgColor = "#0F766E",
                textColor = "#FFFFFF"
            ).apply {
                setOnClickListener { generateDepthFromSavedPhoto() }
            }

            val btnPickDepth = styledButton(
                text = "Cargar mapa 3D externo (Manual)",
                bgColor = "#1E293B",
                textColor = "#E2E8F0",
                strokeColor = "#334155"
            ).apply {
                setOnClickListener { pickDepthMap.launch("image/*") }
            }

            val btnDeleteDepth = styledButton(
                text = "Quitar mapa 3D (fondo normal)",
                bgColor = "#2B1A22",
                textColor = "#FDA4AF",
                strokeColor = "#5A2431"
            ).apply {
                setOnClickListener {
                    val depthFile = File(filesDir, "wallpaper_depth.png")
                    if (depthFile.exists()) {
                        depthFile.delete()
                        updatePreviews()
                        Toast.makeText(
                            this@MainActivity,
                            "Mapa 3D borrado (modo fondo normal)",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "Ya estás en modo fondo normal",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }

            mediaCard.addView(btnPickPhoto, marginParams(top = 10, bottom = 10))
            mediaCard.addView(btnAutoDepth, marginParams(bottom = 10))
            mediaCard.addView(btnPickDepth, marginParams(bottom = 10))
            mediaCard.addView(btnDeleteDepth)
            container.addView(mediaCard, marginParams(bottom = 18))

            // --- TARJETA DE SOL, LUNA Y CLIMA ---
            val weatherCard = createCard().apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }
            weatherCard.addView(sectionHeader("Ciclo solar y clima"))

            val prefs = getSharedPreferences("fondo_clima_prefs", Context.MODE_PRIVATE)
            val showCelestial = prefs.getBoolean("show_celestial", true)

            val switchCelestial = Switch(this).apply {
                text = "Mostrar Sol y Luna en el cielo"
                textSize = 14f
                setTextColor(Color.parseColor("#E2E8F0"))
                isChecked = showCelestial
                setPadding(0, dp(10), 0, dp(10))
                setOnCheckedChangeListener { _, isChecked ->
                    prefs.edit().putBoolean("show_celestial", isChecked).apply()
                }
            }
            weatherCard.addView(switchCelestial)

            var overlayEnabled = prefs.getBoolean("show_clock_overlay", true)
            lateinit var btnToggleOverlay: Button
            fun refreshOverlayButton() {
                btnToggleOverlay.text = if (overlayEnabled) {
                    "Hora y temperatura en fondo: ON"
                } else {
                    "Hora y temperatura en fondo: OFF"
                }
            }
            btnToggleOverlay = styledButton(
                text = "",
                bgColor = "#1E293B",
                textColor = "#E2E8F0",
                strokeColor = "#38BDF8"
            ).apply {
                refreshOverlayButton()
                setOnClickListener {
                    overlayEnabled = !overlayEnabled
                    prefs.edit().putBoolean("show_clock_overlay", overlayEnabled).apply()
                    refreshOverlayButton()
                    Toast.makeText(
                        this@MainActivity,
                        if (overlayEnabled) "Hora y temperatura activadas en el fondo" else "Hora y temperatura ocultadas",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            weatherCard.addView(btnToggleOverlay, marginParams(top = 4, bottom = 10))

            val savedMode = prefs.getString("weather_mode", "auto") ?: "auto"

            val modes = listOf(
                "auto" to "Automático (clima y hora real)",
                "sun" to "Soleado / Día",
                "night" to "Noche despejada",
                "fog" to "Niebla 3D",
                "drizzle" to "Llovizna suave",
                "rain" to "Lluvia intensa",
                "storm" to "Tormenta eléctrica",
                "snow" to "Nieve"
            )

            val rgMode = RadioGroup(this).apply {
                orientation = RadioGroup.VERTICAL
                setPadding(0, dp(6), 0, 0)
            }

            modes.forEachIndexed { index, (key, label) ->
                val rb = RadioButton(this).apply {
                    id = View.generateViewId() + index
                    text = label
                    textSize = 15f
                    setTextColor(Color.parseColor("#E2E8F0"))
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#38BDF8"))
                    tag = key
                }
                rgMode.addView(rb)
                if (key == savedMode) {
                    rgMode.check(rb.id)
                }
            }

            rgMode.setOnCheckedChangeListener { group, checkedId ->
                val rb = group.findViewById<RadioButton>(checkedId)
                val mode = rb?.tag as? String ?: "auto"
                prefs.edit().putString("weather_mode", mode).apply()
            }

            weatherCard.addView(rgMode)
            container.addView(weatherCard, marginParams(bottom = 22))

            // --- BOTÓN PRINCIPAL APLICAR ---
            val btnSetWallpaper = styledButton(
                text = "Aplicar fondo de pantalla",
                bgColor = "#0EA5E9",
                textColor = "#FFFFFF"
            ).apply {
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(16), dp(16), dp(16), dp(16))
                setOnClickListener {
                    try {
                        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
                            putExtra(
                                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                                ComponentName(this@MainActivity, WeatherWallpaperService::class.java)
                            )
                        }
                        startActivity(intent)
                    } catch (_: Exception) {
                        Toast.makeText(
                            this@MainActivity,
                            "No se pudo abrir el selector de fondos",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            container.addView(btnSetWallpaper)

            scrollView.addView(container)
            setContentView(scrollView)

            updatePreviews()
        } catch (_: Exception) {
            Toast.makeText(this, "Error al iniciar la pantalla", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun generateDepthFromSavedPhoto() {
        val photoFile = File(filesDir, "wallpaper_photo.jpg")
        if (!photoFile.exists()) {
            Toast.makeText(this, "Primero elige una foto principal", Toast.LENGTH_SHORT).show()
            return
        }

        tvDepthStatus.text = "GENERANDO..."
        tvDepthStatus.setTextColor(Color.parseColor("#FACC15"))
        tvDepthStatus.background = roundedRect("#422006", 20f)

        ioExecutor.execute {
            try {
                val bmp = BitmapFactory.decodeFile(photoFile.absolutePath)
                if (bmp == null) {
                    runOnUiThread {
                        updatePreviews()
                        Toast.makeText(this, "No se pudo leer la foto", Toast.LENGTH_SHORT).show()
                    }
                    return@execute
                }

                DepthMapGenerator.generateAndSave(applicationContext, bmp) { ok ->
                    runOnUiThread {
                        updatePreviews()
                        val msg = if (ok) {
                            "Mapa 3D generado automáticamente"
                        } else {
                            "Mapa 3D generado en modo respaldo"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    updatePreviews()
                    Toast.makeText(this, "Error al generar el mapa 3D", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun updatePreviews() {
        try {
            val photoFile = File(filesDir, "wallpaper_photo.jpg")
            if (photoFile.exists()) {
                val bmp = BitmapFactory.decodeFile(photoFile.absolutePath)
                imgPreview.setImageBitmap(bmp)
            } else {
                imgPreview.setImageDrawable(null)
            }

            val depthFile = File(filesDir, "wallpaper_depth.png")
            if (depthFile.exists()) {
                tvDepthStatus.text = "ACTIVO"
                tvDepthStatus.setTextColor(Color.parseColor("#4ADE80"))
                tvDepthStatus.background = roundedRect("#14532D", 20f)
            } else {
                tvDepthStatus.text = "MODO NORMAL"
                tvDepthStatus.setTextColor(Color.parseColor("#94A3B8"))
                tvDepthStatus.background = roundedRect("#1E293B", 20f)
            }
        } catch (_: Exception) {
            tvDepthStatus.text = "MODO NORMAL"
        }
    }

    private fun createCard(): LinearLayout {
        return LinearLayout(this).apply {
            background = roundedRect("#131C31", 18f, "#22304D")
        }
    }

    private fun sectionHeader(title: String): TextView {
        return TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        }
    }

    private fun styledButton(
        text: String,
        bgColor: String,
        textColor: String,
        strokeColor: String? = null
    ): Button {
        return Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.parseColor(textColor))
            background = roundedRect(bgColor, 14f, strokeColor)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            stateListAnimator = null
        }
    }

    private fun roundedRect(fillHex: String, radiusDp: Float, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) {
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
        }
    }

    private fun marginParams(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdown()
    }
}
