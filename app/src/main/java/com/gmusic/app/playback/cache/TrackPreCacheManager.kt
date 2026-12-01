package com.gmusic.app.playback.cache

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.gmusic.app.data.stream.StreamResolver
import com.gmusic.app.playback.player.PlayerUserAgentHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Proactively resolves stream URLs for the next 2 queued tracks concurrently
 * and caches a 768 KB head into [SimpleCache] with clean cancellation support.
 */
@OptIn(UnstableApi::class)
class TrackPreCacheManager(
    private val serviceScope: CoroutineScope,
    private val okHttpClient: OkHttpClient,
    private val simpleCache: SimpleCache,
    private val streamResolver: StreamResolver,
    private val cacheKeyFactory: CacheKeyFactory
) {
    private var preCacheJob: Job? = null

    fun schedulePreCache(player: Player) {
        val currentIndex = player.currentMediaItemIndex
        val totalCount = player.mediaItemCount
        if (currentIndex == C.INDEX_UNSET || totalCount <= 1) {
            preCacheJob?.cancel()
            return
        }

        val targetMediaIds = listOf(currentIndex + 1, currentIndex + 2)
            .filter { it in 0 until totalCount }
            .mapNotNull { idx -> player.getMediaItemAt(idx).mediaId.takeIf { it.isNotBlank() } }
            .distinct()

        preCacheJob?.cancel()
        if (targetMediaIds.isEmpty()) return

        preCacheJob = serviceScope.launch(Dispatchers.IO) {
            preResolveAndCacheHeads(targetMediaIds)
        }
    }

    fun cancel() {
        preCacheJob?.cancel()
        preCacheJob = null
    }

    private suspend fun preResolveAndCacheHeads(targetMediaIds: List<String>) = withContext(Dispatchers.IO) {
        // 1. Pre-resolve upcoming stream URLs concurrently
        val resolvedUrls = coroutineScope {
            targetMediaIds.map { mediaId ->
                async {
                    mediaId to runCatching {
                        streamResolver.resolveStreamUrl(mediaId, forceRefresh = false)
                    }.getOrNull()
                }
            }.awaitAll()
        }

        val okHttpFactory = OkHttpDataSource.Factory(okHttpClient)
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(okHttpFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        // 2. Pre-cache only the initial 768 KB head for instant start without saturating SimpleCache
        for ((mediaId, resolvedUrl) in resolvedUrls) {
            if (!coroutineContext.isActive) break
            if (resolvedUrl.isNullOrBlank()) continue

            val cachedBytes = simpleCache.getCachedBytes(mediaId, 0L, PRECACHE_HEAD_BYTES)
            if (cachedBytes >= PRECACHE_HEAD_BYTES) {
                continue
            }

            val cacheDataSource = cacheDataSourceFactory.createDataSource()
            val ua = PlayerUserAgentHelper.forStreamUrl(resolvedUrl)
            val dataSpec = DataSpec.Builder()
                .setUri(Uri.parse(resolvedUrl))
                .setHttpRequestHeaders(mapOf("User-Agent" to ua))
                .setKey(mediaId)
                .setLength(PRECACHE_HEAD_BYTES)
                .build()

            val writer = CacheWriter(
                cacheDataSource,
                dataSpec,
                ByteArray(BUFFER_SIZE_BYTES),
                null
            )
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                writer.cancel()
                runCatching { cacheDataSource.close() }
            }
            try {
                Log.d(TAG, "Pre-caching 768KB head for $mediaId")
                writer.cache()
            } catch (e: CancellationException) {
                writer.cancel()
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Pre-cache partial or failed for $mediaId: ${e.message}")
            } finally {
                cancelHandle?.dispose()
                runCatching { cacheDataSource.close() }
            }
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val PRECACHE_HEAD_BYTES = 768L * 1024L
        private const val BUFFER_SIZE_BYTES = 64 * 1024
    }
}
