package com.fondoclima

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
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
            val segmenter = SubjectSegmentation.getClient(options)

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

    private fun blurSoftly(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        // Desenfoque rápido y universal mediante doble reducción/ampliación bilineal
        val w1 = (targetW / 6).coerceAtLeast(16)
        val h1 = (targetH / 6).coerceAtLeast(16)
        val w2 = (targetW / 12).coerceAtLeast(10)
        val h2 = (targetH / 12).coerceAtLeast(10)

        val step1 = Bitmap.createScaledBitmap(src, w1, h1, true)
        val step2 = Bitmap.createScaledBitmap(step1, w2, h2, true)
        val step3 = Bitmap.createScaledBitmap(step2, w1, h1, true)
        val result = Bitmap.createScaledBitmap(step3, targetW, targetH, true)

        if (step1 !== src) step1.recycle()
        step2.recycle()
        step3.recycle()
        return result
    }

    private fun buildDepthBitmap(w: Int, h: Int, mask: Bitmap?): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        // Base: gradiente vertical suave (evita contraste extremo entre cielo y primer plano)
        val basePaint = Paint().apply {
            shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                intArrayOf(
                    Color.rgb(35, 35, 35),
                    Color.rgb(70, 70, 70),
                    Color.rgb(120, 120, 120),
                    Color.rgb(165, 165, 165)
                ),
                floatArrayOf(0f, 0.42f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), basePaint)

        if (mask != null) {
            val scaledMask = if (mask.width != w || mask.height != h) {
                Bitmap.createScaledBitmap(mask, w, h, true)
            } else {
                mask
            }

            // Extraer alfa del sujeto en gris claro suave (no 255 puro)
            val whiteSubject = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val sCanvas = Canvas(whiteSubject)
            sCanvas.drawBitmap(scaledMask, 0f, 0f, null)
            val extractPaint = Paint().apply {
                color = Color.rgb(225, 225, 225)
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            }
            sCanvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), extractPaint)

            // Suavizar la silueta para que la transición sujeto -> fondo sea una rampa sin escalón
            val blurredSubject = blurSoftly(whiteSubject, w, h)
            val blendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                alpha = 215
            }
            canvas.drawBitmap(blurredSubject, 0f, 0f, blendPaint)

            if (scaledMask !== mask) scaledMask.recycle()
            whiteSubject.recycle()
            blurredSubject.recycle()
        } else {
            val radius = max(w, h) * 0.45f
            val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    w * 0.5f, h * 0.68f, radius,
                    Color.argb(150, 215, 215, 215),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawCircle(w * 0.5f, h * 0.68f, radius, fallbackPaint)
        }

        // Un toque final de suavizado global al mapa entero
        val finalSmooth = blurSoftly(out, w, h)
        out.recycle()
        return finalSmooth
    }

    private fun savePng(file: File, bmp: Bitmap) {
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
            out.flush()
        }
    }
}
