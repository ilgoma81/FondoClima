package com.fondoclima

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

object DepthMapGenerator {

    fun generateAndSave(
        context: Context,
        sourceBitmap: Bitmap,
        onComplete: (Boolean) -> Unit = {}
    ) {
        try {
            val outFile = File(context.filesDir, "wallpaper_depth.png")
            val maxSide = 720f
            val ratio = minOf(maxSide / sourceBitmap.width, maxSide / sourceBitmap.height, 1f)
            val workBmp = if (ratio < 1f) {
                Bitmap.createScaledBitmap(
                    sourceBitmap,
                    (sourceBitmap.width * ratio).toInt().coerceAtLeast(1),
                    (sourceBitmap.height * ratio).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                sourceBitmap
            }

            val options = SubjectSegmenterOptions.Builder()
                .enableForegroundBitmap()
                .build()
            val segmenter = SubjectSegmenterOptions.Builder().run {
                SubjectSegmentation.getClient(options)
            }

            val image = InputImage.fromBitmap(workBmp, 0)
            segmenter.process(image)
                .addOnSuccessListener { result ->
                    try {
                        val depthBmp = buildDepthBitmap(workBmp.width, workBmp.height, result.foregroundBitmap)
                        savePng(outFile, depthBmp)
                        depthBmp.recycle()
                        onComplete(true)
                    } catch (_: Exception) {
                        val fallback = buildDepthBitmap(workBmp.width, workBmp.height, null)
                        savePng(outFile, fallback)
                        fallback.recycle()
                        onComplete(false)
                    } finally {
                        segmenter.close()
                    }
                }
                .addOnFailureListener {
                    try {
                        val fallback = buildDepthBitmap(workBmp.width, workBmp.height, null)
                        savePng(outFile, fallback)
                        fallback.recycle()
                    } catch (_: Exception) {
                    } finally {
                        segmenter.close()
                        onComplete(false)
                    }
                }
        } catch (_: Exception) {
            onComplete(false)
        }
    }

    private fun buildDepthBitmap(w: Int, h: Int, mask: Bitmap?): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        // Base: gradiente vertical (suelo algo más cercano, cielo/horizonte lejos)
        val basePaint = Paint().apply {
            shader = android.graphics.LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(
                    Color.rgb(20, 20, 20),
                    Color.rgb(55, 55, 55),
                    Color.rgb(115, 115, 115),
                    Color.rgb(175, 175, 175)
                ),
                floatArrayOf(0f, 0.42f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), basePaint)

        // Suavizado radial para que el centro/sujeto tenga más presencia si no hay máscara
        if (mask != null) {
            val scaledMask = if (mask.width != w || mask.height != h) {
                Bitmap.createScaledBitmap(mask, w, h, true)
            } else {
                mask
            }
            val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(245, 245, 245)
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_OVER)
            }
            // Extraer alfa de la máscara pintando blanco donde haya sujeto
            val maskLayer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val mCanvas = Canvas(maskLayer)
            mCanvas.drawBitmap(scaledMask, 0f, 0f, null)
            val extractPaint = Paint().apply {
                color = Color.WHITE
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            }
            val whiteSubject = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val sCanvas = Canvas(whiteSubject)
            sCanvas.drawBitmap(maskLayer, 0f, 0f, null)
            sCanvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), extractPaint)

            // Halo suave alrededor del sujeto para evitar cortes duros en AGSL
            val softPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                alpha = 190
            }
            canvas.drawBitmap(whiteSubject, 0f, 0f, softPaint)

            val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(235, 255, 255, 255)
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OVER)
            }
            canvas.drawBitmap(whiteSubject, 0f, 0f, fgPaint)
            canvas.drawRect(0f, 0f, 0f, 0f, corePaint)

            if (scaledMask !== mask) scaledMask.recycle()
            maskLayer.recycle()
            whiteSubject.recycle()
        } else {
            val radius = max(w, h) * 0.45f
            val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    w * 0.5f, h * 0.68f, radius,
                    Color.argb(170, 230, 230, 230),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawCircle(w * 0.5f, h * 0.68f, radius, fallbackPaint)
        }

        return out
    }

    private fun savePng(file: File, bmp: Bitmap) {
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
            out.flush()
        }
    }
}
