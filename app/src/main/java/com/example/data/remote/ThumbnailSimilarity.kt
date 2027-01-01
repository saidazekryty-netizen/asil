package com.example.data.remote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Computes real perceptual visual similarity between a YouTube thumbnail and a TikTok video cover.
 * Uses both full-frame and center-crop 64-bit dHash (so 16:9 -> 9:16 vertical TikTok reposts still match)
 * combined with a 3x3 average-color grid similarity.
 */
object ThumbnailSimilarity {

    data class ImageSignature(
        val fullHash: Long,
        val centerHash: Long,
        val gridRgb: IntArray
    )

    fun fetchAndComputeSignature(client: OkHttpClient, imageUrl: String): ImageSignature? {
        if (imageUrl.isBlank()) return null
        val bitmap = downloadSampledBitmap(client, imageUrl) ?: return null
        return try {
            computeSignature(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Returns calibrated similarity in 0.0..1.0 where random unrelated images map to ~0.0..0.15
     * and genuine matching frames / cropped reposts score 0.55..0.98.
     */
    fun compare(yt: ImageSignature, tt: ImageSignature): Double {
        val fullSim = dHashSimilarity(yt.fullHash, tt.fullHash)
        val centerSim = dHashSimilarity(yt.centerHash, tt.centerHash)
        val crossSimA = dHashSimilarity(yt.centerHash, tt.fullHash)
        val crossSimB = dHashSimilarity(yt.fullHash, tt.centerHash)
        val bestHash = maxOf(fullSim, centerSim, crossSimA, crossSimB)

        val colorSim = gridColorSimilarity(yt.gridRgb, tt.gridRgb)
        val rawCombined = bestHash * 0.68 + colorSim * 0.32

        // Suppress random noise baseline (unrelated images have ~50% random Hamming overlap)
        return ((rawCombined - 0.56) / 0.44).coerceIn(0.0, 1.0)
    }

    fun comparePercent(yt: ImageSignature, tt: ImageSignature): Int {
        return (compare(yt, tt) * 100.0).roundToInt().coerceIn(0, 100)
    }

    private fun downloadSampledBitmap(client: OkHttpClient, url: String): Bitmap? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                if (bytes.isEmpty()) return null

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

                var sample = 1
                while (bounds.outWidth / sample > 360 && bounds.outHeight / sample > 360) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun computeSignature(src: Bitmap): ImageSignature {
        val fullHash = computeDHash(src)
        val centerBitmap = cropCenter(src, widthFraction = 0.58f, heightFraction = 0.72f)
        val centerHash = try {
            computeDHash(centerBitmap)
        } finally {
            if (centerBitmap !== src) centerBitmap.recycle()
        }
        val gridRgb = computeColorGrid(src)
        return ImageSignature(fullHash = fullHash, centerHash = centerHash, gridRgb = gridRgb)
    }

    private fun cropCenter(src: Bitmap, widthFraction: Float, heightFraction: Float): Bitmap {
        val w = src.width
        val h = src.height
        val cw = (w * widthFraction).roundToInt().coerceIn(16, w)
        val ch = (h * heightFraction).roundToInt().coerceIn(16, h)
        val left = ((w - cw) / 2).coerceAtLeast(0)
        val top = ((h - ch) / 2).coerceAtLeast(0)
        return if (cw == w && ch == h) src else Bitmap.createBitmap(src, left, top, cw, ch)
    }

    private fun computeDHash(src: Bitmap): Long {
        val scaled = Bitmap.createScaledBitmap(src, 9, 8, true)
        var hash = 0L
        var bit = 0
        try {
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val leftLum = luminance(scaled.getPixel(x, y))
                    val rightLum = luminance(scaled.getPixel(x + 1, y))
                    if (leftLum > rightLum) {
                        hash = hash or (1L shl bit)
                    }
                    bit++
                }
            }
        } finally {
            if (scaled !== src) scaled.recycle()
        }
        return hash
    }

    private fun computeColorGrid(src: Bitmap): IntArray {
        val scaled = Bitmap.createScaledBitmap(src, 3, 3, true)
        val result = IntArray(9)
        try {
            var idx = 0
            for (y in 0 until 3) {
                for (x in 0 until 3) {
                    result[idx++] = scaled.getPixel(x, y)
                }
            }
        } finally {
            if (scaled !== src) scaled.recycle()
        }
        return result
    }

    private fun luminance(pixel: Int): Int {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return (r * 299 + g * 587 + b * 114) / 1000
    }

    private fun dHashSimilarity(a: Long, b: Long): Double {
        val dist = java.lang.Long.bitCount(a xor b)
        return 1.0 - (dist.toDouble() / 64.0)
    }

    private fun gridColorSimilarity(a: IntArray, b: IntArray): Double {
        var totalDiff = 0.0
        for (i in 0 until 9) {
            val dr = abs(Color.red(a[i]) - Color.red(b[i]))
            val dg = abs(Color.green(a[i]) - Color.green(b[i]))
            val db = abs(Color.blue(a[i]) - Color.blue(b[i]))
            totalDiff += (dr + dg + db) / (255.0 * 3.0)
        }
        return (1.0 - totalDiff / 9.0).coerceIn(0.0, 1.0)
    }
}
