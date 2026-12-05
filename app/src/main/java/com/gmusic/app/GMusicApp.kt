package com.gmusic.app

import android.app.Application
import android.content.ComponentCallbacks2
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.gmusic.app.playback.cache.QueueMemoryBuffer
import dagger.hilt.android.HiltAndroidApp
import java.io.File
import javax.inject.Inject
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath

@HiltAndroidApp
class GMusicApp : Application(), SingletonImageLoader.Factory {

    @Inject lateinit var okHttpClient: OkHttpClient
    @Inject lateinit var queueMemoryBuffer: QueueMemoryBuffer

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { okHttpClient }))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, COIL_MEMORY_CACHE_PERCENT)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(context.cacheDir, COIL_DISK_CACHE_DIR).toOkioPath())
                    .maxSizeBytes(COIL_DISK_CACHE_MAX_BYTES)
                    .build()
            }
            .build()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::queueMemoryBuffer.isInitialized) {
            when {
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                    level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> queueMemoryBuffer.clear()
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> queueMemoryBuffer.trimToHalf()
            }
        }
    }

    companion object {
        private const val COIL_MEMORY_CACHE_PERCENT = 0.15
        private const val COIL_DISK_CACHE_DIR = "coil_image_cache"
        private const val COIL_DISK_CACHE_MAX_BYTES = 40L * 1024L * 1024L
    }
}
