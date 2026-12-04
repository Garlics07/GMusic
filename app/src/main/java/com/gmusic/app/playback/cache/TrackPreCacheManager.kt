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
import androidx.media3.datasource.cache.ContentMetadata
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
import java.util.concurrent.TimeUnit

/**
 * Tiene "in memoria" i prossimi brani della coda: pre-risolve gli URL dei prossimi
 * [FULL_CACHE_COUNT] + [HEAD_CACHE_COUNT] brani, scarica per intero i primi [FULL_CACHE_COUNT]
 * in [SimpleCache] e solo la testa (1 MB) dei successivi. I brani della coda sono protetti
 * dall'eviction per [HistoryProtectedCacheEvictor.QUEUE_PROTECTION_MS].
 * Il job è cancellabile a ogni cambio brano ([CacheWriter.cancel]).
 */
@OptIn(UnstableApi::class)
class TrackPreCacheManager(
    private val serviceScope: CoroutineScope,
    private val okHttpClient: OkHttpClient,
    private val simpleCache: SimpleCache,
    private val streamResolver: StreamResolver,
    private val cacheKeyFactory: CacheKeyFactory,
    private val cacheEvictor: HistoryProtectedCacheEvictor
) {
    private var preCacheJob: Job? = null

    private val preCacheHttpClient: OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    fun schedulePreCache(player: Player) {
        val currentIndex = player.currentMediaItemIndex
        val totalCount = player.mediaItemCount
        if (currentIndex == C.INDEX_UNSET || totalCount <= 1) {
            preCacheJob?.cancel()
            return
        }

        val targets = (1..(FULL_CACHE_COUNT + HEAD_CACHE_COUNT))
            .map { currentIndex + it }
            .filter { it in 0 until totalCount }
            .mapNotNull { idx ->
                player.getMediaItemAt(idx).mediaId.takeIf { it.isNotBlank() }
            }
            .distinct()
            .mapIndexed { order, id -> id to (order < FULL_CACHE_COUNT) }

        preCacheJob?.cancel()
        if (targets.isEmpty()) return

        val protectUntil = System.currentTimeMillis() + HistoryProtectedCacheEvictor.QUEUE_PROTECTION_MS
        targets.forEach { (id, _) -> cacheEvictor.protect(id, protectUntil) }

        preCacheJob = serviceScope.launch(Dispatchers.IO) {
            preResolveAndCache(targets)
        }
    }

    fun cancel() {
        preCacheJob?.cancel()
        preCacheJob = null
    }

    private suspend fun preResolveAndCache(targets: List<Pair<String, Boolean>>) = withContext(Dispatchers.IO) {
        val resolved = coroutineScope {
            targets.map { (mediaId, full) ->
                async {
                    Triple(
                        mediaId,
                        full,
                        runCatching { streamResolver.resolveStreamUrl(mediaId, forceRefresh = false) }.getOrNull()
                    )
                }
            }.awaitAll()
        }

        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(OkHttpDataSource.Factory(preCacheHttpClient))
            .setCacheKeyFactory(cacheKeyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        for ((mediaId, full, resolvedUrl) in resolved) {
            if (!isActive) break
            if (resolvedUrl.isNullOrBlank()) continue
            if (isAlreadyCached(mediaId, full)) continue

            val cacheDataSource = cacheDataSourceFactory.createDataSource()
            val dataSpec = DataSpec.Builder()
                .setUri(Uri.parse(resolvedUrl))
                .setHttpRequestHeaders(mapOf("User-Agent" to PlayerUserAgentHelper.forStreamUrl(resolvedUrl)))
                .setKey(mediaId)
                .setLength(if (full) C.LENGTH_UNSET.toLong() else HEAD_BYTES)
                .build()

            val writer = CacheWriter(cacheDataSource, dataSpec, ByteArray(BUFFER_SIZE_BYTES), null)
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                writer.cancel()
                runCatching { cacheDataSource.close() }
            }
            try {
                Log.d(TAG, "Pre-cache ${if (full) "completa" else "testa 1MB"} per $mediaId")
                writer.cache()
            } catch (e: CancellationException) {
                writer.cancel()
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Pre-cache parziale o fallita per $mediaId: ${e.message}")
            } finally {
                cancelHandle?.dispose()
                runCatching { cacheDataSource.close() }
            }
        }
    }

    private fun isAlreadyCached(mediaId: String, full: Boolean): Boolean {
        val contentLength = ContentMetadata.getContentLength(simpleCache.getContentMetadata(mediaId))
        if (full) {
            return contentLength != C.LENGTH_UNSET.toLong() &&
                simpleCache.getCachedBytes(mediaId, 0L, contentLength) >= contentLength
        }
        return simpleCache.getCachedBytes(mediaId, 0L, HEAD_BYTES) >= HEAD_BYTES
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val FULL_CACHE_COUNT = 3
        private const val HEAD_CACHE_COUNT = 2
        private const val HEAD_BYTES = 1024L * 1024L
        private const val BUFFER_SIZE_BYTES = 64 * 1024
    }
}
