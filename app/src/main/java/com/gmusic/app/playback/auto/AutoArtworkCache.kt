package com.gmusic.app.playback.auto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import android.util.LruCache
import java.io.ByteArrayOutputStream
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Thread-safe bounded [LruCache] for compressed Android Auto artwork bytes and generated mood tiles.
 */
class AutoArtworkCache(
    private val okHttpClient: OkHttpClient
) {
    private val cache = object : LruCache<String, ByteArray>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    fun getCached(cacheKey: String, circular: Boolean = false): ByteArray? =
        cache.get(fullKey(cacheKey, circular))

    fun fetchOrGetCachedArtwork(
        cacheKey: String,
        rawUrl: String,
        circular: Boolean = false
    ): ByteArray? {
        val key = fullKey(cacheKey, circular)
        cache.get(key)?.let { return it }

        val url = rawUrl.ifBlank { "https://i.ytimg.com/vi/$cacheKey/hqdefault.jpg" }
        return try {
            val request = Request.Builder().url(url).build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val rawBytes = response.body?.bytes() ?: return null
                val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
                val scaled = Bitmap.createScaledBitmap(decoded, TARGET_ARTWORK_PX, TARGET_ARTWORK_PX, true)
                if (scaled !== decoded) decoded.recycle()

                val finalBitmap = if (circular) {
                    cropCircularBitmap(scaled).also { scaled.recycle() }
                } else {
                    scaled
                }

                val out = ByteArrayOutputStream()
                val format = if (circular) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                finalBitmap.compress(format, JPEG_QUALITY, out)
                finalBitmap.recycle()

                val compressed = out.toByteArray()
                if (compressed.isNotEmpty()) {
                    cache.put(key, compressed)
                }
                compressed
            }
        } catch (_: Exception) {
            null
        }
    }

    fun generateMoodTileBytes(title: String, colorHex: Long): ByteArray {
        val cacheKey = "mood_tile_$title"
        cache.get(cacheKey)?.let { return it }

        val bmp = Bitmap.createBitmap(MOOD_TILE_PX, MOOD_TILE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(colorHex.toInt())
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 28f
            isFakeBoldText = true
        }
        canvas.drawText(title.take(14), 16f, 110f, textPaint)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()

        val bytes = out.toByteArray()
        cache.put(cacheKey, bytes)
        return bytes
    }

    private fun cropCircularBitmap(source: Bitmap): Bitmap {
        val size = minOf(source.width, source.height)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        val radius = size / 2f
        canvas.drawCircle(radius, radius, radius, paint)
        return output
    }

    private fun fullKey(cacheKey: String, circular: Boolean): String =
        if (circular) "${cacheKey}_circle" else cacheKey

    companion object {
        private const val MAX_CACHE_BYTES = 8 * 1024 * 1024
        private const val TARGET_ARTWORK_PX = 220
        private const val MOOD_TILE_PX = 200
        private const val JPEG_QUALITY = 82
    }
}
