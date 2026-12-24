package com.fondoclima

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("fondo_clima_prefs", Context.MODE_PRIVATE)

        val scrollView = ScrollView(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#0B1020"), Color.parseColor("#111A2E"))
            )
            isFillViewport = true
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 72, 48, 72)
        }

        container.addView(TextView(this).apply {
            text = "FondoClima 3D (modo prueba)"
            textSize = 24f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })

        val switchCelestial = Switch(this).apply {
            text = "Mostrar Sol y Luna"
            setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean("show_celestial", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("show_celestial", checked).apply()
            }
        }
        container.addView(switchCelestial)

        var overlayEnabled = prefs.getBoolean("show_clock_overlay", true)
        lateinit var btnToggleOverlay: Button
        fun refreshOverlayText() {
            btnToggleOverlay.text = if (overlayEnabled) {
                "Hora y temperatura en fondo: ON"
            } else {
                "Hora y temperatura en fondo: OFF"
            }
        }
        btnToggleOverlay = Button(this).apply {
            refreshOverlayText()
            setOnClickListener {
                overlayEnabled = !overlayEnabled
                prefs.edit().putBoolean("show_clock_overlay", overlayEnabled).apply()
                refreshOverlayText()
                Toast.makeText(this@MainActivity, "Guardado: $overlayEnabled", Toast.LENGTH_SHORT).show()
            }
        }
        container.addView(btnToggleOverlay)

        val btnApply = Button(this).apply {
            text = "Aplicar fondo de pantalla"
            setOnClickListener {
                val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
                    putExtra(
                        WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                        ComponentName(this@MainActivity, WeatherWallpaperService::class.java)
                    )
                }
                startActivity(intent)
            }
        }
        container.addView(btnApply)

        scrollView.addView(container)
        setContentView(scrollView)
    }
}
