package com.fondoclima

import android.Manifest
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            contentResolver.openInputStream(uri)?.use { input ->
                val outFile = File(filesDir, "wallpaper_photo.jpg")
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            Toast.makeText(this, "Foto principal guardada", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickDepthMap = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            contentResolver.openInputStream(uri)?.use { input ->
                val outFile = File(filesDir, "wallpaper_depth.png")
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            Toast.makeText(this, "Mapa 3D (Depth Map) guardado", Toast.LENGTH_SHORT).show()
        }
    }

    private val requestLocationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Pedir permiso de ubicación si aún no está concedido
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

        val btnPickPhoto = findViewById<Button>(R.id.btnPickPhoto)
        btnPickPhoto.setOnClickListener {
            pickImage.launch("image/*")
        }

        // Botón añadido dinámicamente justo debajo de "Elegir foto" (sin tocar el XML)
        val parent = btnPickPhoto.parent as? ViewGroup
        if (parent != null) {
            val btnPickDepth = Button(this).apply {
                text = "Cargar mapa 3D (Depth Map)"
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = 16
                    bottomMargin = 16
                }
                setOnClickListener {
                    pickDepthMap.launch("image/*")
                }
            }
            val photoIndex = parent.indexOfChild(btnPickPhoto)
            parent.addView(btnPickDepth, photoIndex + 1)
        }

        findViewById<Button>(R.id.btnSetWallpaper).setOnClickListener {
            val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
                putExtra(
                    WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    ComponentName(this@MainActivity, WeatherWallpaperService::class.java)
                )
            }
            startActivity(intent)
        }

        // Selector de modo de prueba
        val prefs = getSharedPreferences("fondo_clima_prefs", Context.MODE_PRIVATE)
        val rgMode = findViewById<RadioGroup>(R.id.rgWeatherMode)

        val savedMode = prefs.getString("weather_mode", "auto")
        val checkedId = when (savedMode) {
            "sun" -> R.id.rbSun
            "night" -> R.id.rbNight
            "fog" -> R.id.rbFog
            "drizzle" -> R.id.rbDrizzle
            "rain" -> R.id.rbRain
            "storm" -> R.id.rbStorm
            "snow" -> R.id.rbSnow
            else -> R.id.rbAuto
        }
        rgMode.check(checkedId)

        rgMode.setOnCheckedChangeListener { _, id ->
            val mode = when (id) {
                R.id.rbSun -> "sun"
                R.id.rbNight -> "night"
                R.id.rbFog -> "fog"
                R.id.rbDrizzle -> "drizzle"
                R.id.rbRain -> "rain"
                R.id.rbStorm -> "storm"
                R.id.rbSnow -> "snow"
                else -> "auto"
            }
            prefs.edit().putString("weather_mode", mode).apply()
        }
    }
}
