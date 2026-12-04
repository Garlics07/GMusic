package com.gmusic.app.ui.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.Color
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Extracts a WCAG AA accessible dominant/vibrant color from track artwork using downsampled bitmaps.
 */
@Singleton
class ArtworkPaletteExtractor @Inject constructor(
    private val okHttpClient: OkHttpClient
) {
    private val colorCache = LruCache<String, Color>(CACHE_MAX_ENTRIES)

    suspend fun extractAccessibleColor(imageUrl: String): Color? = withContext(Dispatchers.IO) {
        if (imageUrl.isBlank()) return@withContext null
        colorCache.get(imageUrl)?.let { return@withContext it }
        try {
            val request = Request.Builder().url(imageUrl).build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val bytes = response.body?.bytes() ?: return@withContext null

                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
                val maxDim = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
                var sampleSize = 1
                while (maxDim / (sampleSize * 2) >= TARGET_PALETTE_DIM_PX) {
                    sampleSize *= 2
                }

                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                    ?: return@withContext null

                try {
                    val palette = Palette.from(bitmap).generate()
                    val rawArgb = palette.getVibrantColor(
                        palette.getDominantColor(FALLBACK_GREEN_ARGB)
                    )
                    val hsl = FloatArray(3)
                    ColorUtils.colorToHSL(rawArgb, hsl)
                    // Keep lightness within [0.52, 0.72] for WCAG AA contrast on dark surfaces and primary buttons
                    hsl[1] = hsl[1].coerceAtLeast(0.45f)
                    hsl[2] = hsl[2].coerceIn(0.52f, 0.72f)
                    val color = Color(ColorUtils.HSLToColor(hsl))
                    colorCache.put(imageUrl, color)
                    color
                } finally {
                    bitmap.recycle()
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val CACHE_MAX_ENTRIES = 64
        const val TARGET_PALETTE_DIM_PX = 128
        const val FALLBACK_GREEN_ARGB = 0xFF1DB954.toInt()
    }
}
