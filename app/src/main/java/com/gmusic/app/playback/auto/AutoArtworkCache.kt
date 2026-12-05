package com.gmusic.app.playback.auto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Thread-safe bounded cache for Android Auto artwork, backed by disk files exposed via
 * [AutoArtworkContentProvider] (`content://com.gmusic.app.artwork/...`) to keep Binder IPC small.
 */
class AutoArtworkCache(
    context: Context,
    private val okHttpClient: OkHttpClient
) {
    private val cacheDir: File = File(context.cacheDir, AutoArtworkContentProvider.CACHE_DIR_NAME).apply {
        mkdirs()
    }
    private val cache = object : LruCache<String, ByteArray>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    private val downloadSemaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)

    // Shares OkHttpClient's connection pool & dispatcher while bounding per-artwork call latency
    private val artworkClient: OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(ARTWORK_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(ARTWORK_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(ARTWORK_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    fun getCached(cacheKey: String, circular: Boolean = false): ByteArray? =
        cache.get(fullKey(cacheKey, circular))

    fun getCachedContentUri(cacheKey: String, circular: Boolean = false): Uri? {
        val file = fileFor(fullKey(cacheKey, circular), circular)
        return if (file.isFile && file.length() > 0L) {
            AutoArtworkContentProvider.buildContentUri(file.name)
        } else {
            null
        }
    }

    fun fetchOrGetCachedArtworkUri(
        cacheKey: String,
        rawUrl: String,
        circular: Boolean = false
    ): Uri? {
        getCachedContentUri(cacheKey, circular)?.let { return it }
        val bytes = fetchOrGetCachedArtwork(cacheKey, rawUrl, circular) ?: return null
        if (bytes.isEmpty()) return null
        return getCachedContentUri(cacheKey, circular)
    }

    fun generateMoodTileUri(title: String, colorHex: Long): Uri {
        val cacheKey = "mood_tile_$title"
        val existing = fileFor(cacheKey, circular = false)
        if (existing.isFile && existing.length() > 0L) {
            return AutoArtworkContentProvider.buildContentUri(existing.name)
        }
        generateMoodTileBytes(title, colorHex)
        return AutoArtworkContentProvider.buildContentUri(existing.name)
    }

    fun evictAll() {
        cache.evictAll()
        runCatching {
            cacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    fun trimToHalf() {
        cache.trimToSize(MAX_CACHE_BYTES / 2)
    }

    fun fetchOrGetCachedArtwork(
        cacheKey: String,
        rawUrl: String,
        circular: Boolean = false
    ): ByteArray? {
        val key = fullKey(cacheKey, circular)
        cache.get(key)?.let { return it }

        val acquired = try {
            downloadSemaphore.tryAcquire(SEMAPHORE_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        if (!acquired) return null

        try {
            // Re-check after acquiring permit in case another worker populated this key
            cache.get(key)?.let { return it }

            val rawOrFallback = rawUrl.ifBlank { "https://i.ytimg.com/vi/$cacheKey/hqdefault.jpg" }
            val url = downsizeArtworkUrl(rawOrFallback)
            val request = Request.Builder().url(url).build()
            artworkClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val rawBytes = response.body?.bytes() ?: return null
                if (rawBytes.isEmpty()) return null

                val decoded = decodeDownsampledBitmap(rawBytes, circular) ?: return null
                val scaled = if (decoded.width != TARGET_ARTWORK_PX || decoded.height != TARGET_ARTWORK_PX) {
                    Bitmap.createScaledBitmap(decoded, TARGET_ARTWORK_PX, TARGET_ARTWORK_PX, true).also {
                        if (it !== decoded) decoded.recycle()
                    }
                } else {
                    decoded
                }

                val finalBitmap = if (circular) {
                    cropCircularBitmap(scaled).also { scaled.recycle() }
                } else {
                    scaled
                }

                val out = ByteArrayOutputStream()
                val format = if (circular) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    }
                } else {
                    Bitmap.CompressFormat.JPEG
                }
                finalBitmap.compress(format, JPEG_QUALITY, out)
                finalBitmap.recycle()

                val compressed = out.toByteArray()
                if (compressed.isNotEmpty()) {
                    cache.put(key, compressed)
                    writeToDisk(key, circular, compressed)
                }
                return compressed
            }
        } catch (_: Exception) {
            return null
        } finally {
            downloadSemaphore.release()
        }
    }

    fun generateMoodTileBytes(title: String, colorHex: Long): ByteArray {
        val cacheKey = "mood_tile_$title"
        cache.get(cacheKey)?.let { return it }

        val bmp = Bitmap.createBitmap(MOOD_TILE_PX, MOOD_TILE_PX, Bitmap.Config.RGB_565)
        val canvas = Canvas(bmp)
        canvas.drawColor(colorHex.toInt())
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            isFakeBoldText = true
        }
        canvas.drawText(title.take(14), 14f, MOOD_TILE_PX * 0.56f, textPaint)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        bmp.recycle()

        val bytes = out.toByteArray()
        cache.put(cacheKey, bytes)
        writeToDisk(cacheKey, circular = false, bytes)
        return bytes
    }

    private fun decodeDownsampledBitmap(rawBytes: ByteArray, circular: Boolean): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        val halfWidth = bounds.outWidth / 2
        val halfHeight = bounds.outHeight / 2
        while ((halfWidth / sampleSize) >= TARGET_ARTWORK_PX &&
            (halfHeight / sampleSize) >= TARGET_ARTWORK_PX
        ) {
            sampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = if (circular) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOptions)
    }

    private fun downsizeArtworkUrl(url: String): String {
        if (!GOOGLE_ARTWORK_SIZE_REGEX.containsMatchIn(url)) return url
        return GOOGLE_ARTWORK_SIZE_REGEX.replace(url, AUTO_ARTWORK_SIZE_SUFFIX)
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

    private fun fileFor(key: String, circular: Boolean): File {
        val ext = if (circular) "webp" else "jpg"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)
        return File(cacheDir, "$digest.$ext")
    }

    private fun writeToDisk(key: String, circular: Boolean, bytes: ByteArray) {
        runCatching {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val target = fileFor(key, circular)
            val tmp = File(cacheDir, "${target.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val MAX_CACHE_BYTES = 8 * 1024 * 1024
        private const val TARGET_ARTWORK_PX = 180
        private const val MOOD_TILE_PX = 180
        private const val JPEG_QUALITY = 75
        private const val MAX_CONCURRENT_DOWNLOADS = 4
        private const val SEMAPHORE_WAIT_TIMEOUT_MS = 1_500L
        private const val ARTWORK_CONNECT_TIMEOUT_MS = 1_500L
        private const val ARTWORK_READ_TIMEOUT_MS = 1_500L
        private const val ARTWORK_CALL_TIMEOUT_MS = 2_000L
        private const val AUTO_ARTWORK_SIZE_SUFFIX = "=w300-h300-l90-rj"
        private val GOOGLE_ARTWORK_SIZE_REGEX = Regex("=(?:w\\d+-h\\d+|s\\d+)[^&?]*")
    }
}
