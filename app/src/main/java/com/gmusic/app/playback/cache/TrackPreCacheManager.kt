package com.gmusic.app.playback.cache

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.PriorityTaskManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.gmusic.app.data.stream.StreamResolver
import com.gmusic.app.playback.player.RefreshingStreamDataSource
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Full-track queue pre-cacher + bounded RAM hot-cache loader.
 *
 * - Walks actual playback order via [androidx.media3.common.Timeline.getNextWindowIndex]
 *   so Shuffle and Repeat modes are respected accurately.
 * - Protects current + upcoming queue keys in [GMusicRetentionCacheEvictor].
 * - Skips network completely when a track is already 100% present in `@DownloadCache` or `@PlaybackCache`.
 * - Pre-caches full tracks (up to 25 MB; falls back to 2 MB head for multi-hour mixes) guarded
 *   by [PriorityTaskManager] (`C.PRIORITY_DOWNLOAD`) so active playback always preempts.
 * - Loads the next 2-3 upcoming fully-cached tracks (<= 8 MB) from disk into [QueueMemoryBuffer]
 *   for instant <1 ms transitions with zero extra network traffic.
 */
@OptIn(UnstableApi::class)
class TrackPreCacheManager(
    private val serviceScope: CoroutineScope,
    private val streamingHttpClient: OkHttpClient,
    private val playbackCache: SimpleCache,
    private val downloadCache: SimpleCache,
    private val queueMemoryBuffer: QueueMemoryBuffer,
    private val retentionEvictor: GMusicRetentionCacheEvictor,
    private val priorityTaskManager: PriorityTaskManager,
    private val streamResolver: StreamResolver,
    private val cacheKeyFactory: CacheKeyFactory
) {
    private var preCacheJob: Job? = null
    private var activeTargetIds: List<String> = emptyList()

    @Volatile
    private var queuePreCacheCount: Int = DEFAULT_PRECACHE_COUNT

    fun updatePreCacheCount(count: Int, player: Player? = null) {
        val clamped = count.coerceIn(MIN_PRECACHE_COUNT, MAX_PRECACHE_COUNT)
        if (queuePreCacheCount == clamped) return
        queuePreCacheCount = clamped
        if (player != null) {
            schedulePreCache(player)
        }
    }

    fun schedulePreCache(player: Player) {
        val currentIndex = player.currentMediaItemIndex
        val timeline = player.currentTimeline
        val totalCount = player.mediaItemCount
        if (currentIndex == C.INDEX_UNSET || timeline.isEmpty || totalCount == 0) {
            retentionEvictor.setQueueProtectedKeys(emptySet())
            queueMemoryBuffer.clear()
            cancel()
            return
        }

        val currentId = player.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() }
        val targetCount = queuePreCacheCount
        val targetIds = ArrayList<String>(targetCount)
        val seenIndices = HashSet<Int>(targetCount + 1).apply { add(currentIndex) }
        var cursor = currentIndex

        while (targetIds.size < targetCount) {
            val nextIdx = timeline.getNextWindowIndex(
                cursor,
                player.repeatMode,
                player.shuffleModeEnabled
            )
            if (nextIdx == C.INDEX_UNSET || !seenIndices.add(nextIdx)) break
            if (nextIdx in 0 until totalCount) {
                val mediaId = player.getMediaItemAt(nextIdx).mediaId
                if (mediaId.isNotBlank() && mediaId != currentId && mediaId !in targetIds) {
                    targetIds.add(mediaId)
                }
            }
            cursor = nextIdx
        }

        // Immediately protect current + upcoming queue in evictor and trim RAM buffer
        val protectedKeys = LinkedHashSet<String>(targetIds.size + 1)
        currentId?.let { protectedKeys.add(it) }
        protectedKeys.addAll(targetIds)
        retentionEvictor.setQueueProtectedKeys(protectedKeys)

        val ramRetainKeys = LinkedHashSet<String>(RAM_HOT_TRACK_COUNT + 1)
        currentId?.let { ramRetainKeys.add(it) }
        ramRetainKeys.addAll(targetIds.take(RAM_HOT_TRACK_COUNT))
        queueMemoryBuffer.retainOnly(ramRetainKeys)

        if (targetIds.isEmpty()) {
            cancel()
            return
        }

        // Diff-based scheduling: avoid cancelling/restarting when exact same targets are active
        if (preCacheJob?.isActive == true && activeTargetIds == targetIds) {
            return
        }

        preCacheJob?.cancel()
        activeTargetIds = targetIds
        preCacheJob = serviceScope.launch(Dispatchers.IO) {
            preCacheTargets(targetIds)
        }
    }

    fun cancel() {
        preCacheJob?.cancel()
        preCacheJob = null
        activeTargetIds = emptyList()
    }

    private suspend fun preCacheTargets(targetMediaIds: List<String>) = withContext(Dispatchers.IO) {
        val okHttpFactory = OkHttpDataSource.Factory(streamingHttpClient)
        val refreshingFactory = DataSource.Factory {
            RefreshingStreamDataSource(
                okHttpDataSource = okHttpFactory.createDataSource() as OkHttpDataSource,
                streamResolver = streamResolver,
                playbackCache = playbackCache
            )
        }
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(playbackCache)
            .setUpstreamDataSourceFactory(refreshingFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setUpstreamPriorityTaskManager(priorityTaskManager)
            .setUpstreamPriority(C.PRIORITY_DOWNLOAD)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        targetMediaIds.forEachIndexed { index, mediaId ->
            if (!coroutineContext.isActive) return@withContext

            // 1. Zero-network check: already 100% cached in @DownloadCache or @PlaybackCache?
            val downloadCachedLen = getCompleteCachedLength(downloadCache, mediaId)
            val playbackCachedLen = if (downloadCachedLen > 0L) {
                -1L
            } else {
                getCompleteCachedLength(playbackCache, mediaId)
            }

            if (downloadCachedLen <= 0L && playbackCachedLen <= 0L) {
                // 2. Resolve URL & pre-cache full track (up to 25 MB; 2 MB head for longer audio)
                val resolvedUrl = try {
                    streamResolver.resolveStreamUrl(mediaId, forceRefresh = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Pre-cache URL resolution failed for $mediaId: ${e.message}")
                    null
                }

                if (!resolvedUrl.isNullOrBlank() && coroutineContext.isActive) {
                    cacheFullTrackWithPriority(
                        mediaId = mediaId,
                        cacheDataSourceFactory = cacheDataSourceFactory
                    )
                }
            }

            // 3. For the next 2-3 upcoming tracks, warm RAM QueueMemoryBuffer from local disk
            if (index < RAM_HOT_TRACK_COUNT && coroutineContext.isActive && !queueMemoryBuffer.contains(mediaId)) {
                warmRamBufferFromDisk(mediaId)
            }
        }
    }

    private suspend fun cacheFullTrackWithPriority(
        mediaId: String,
        cacheDataSourceFactory: CacheDataSource.Factory
    ) = withContext(Dispatchers.IO) {
        priorityTaskManager.add(C.PRIORITY_DOWNLOAD)
        try {
            var attempts = 0
            while (coroutineContext.isActive && attempts < MAX_PRIORITY_YIELD_RETRIES) {
                attempts++
                runInterruptible(Dispatchers.IO) {
                    priorityTaskManager.proceed(C.PRIORITY_DOWNLOAD)
                }
                if (!coroutineContext.isActive) break

                val cacheDataSource = cacheDataSourceFactory.createDataSource()
                val writerRef = AtomicReference<CacheWriter?>(null)
                var cappedLongTrack = false
                // Thread-safe cancellation: ONLY cancel the CacheWriter; never close DataSource here.
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion {
                    writerRef.get()?.cancel()
                }
                try {
                    val knownLength = ContentMetadata.getContentLength(
                        playbackCache.getContentMetadata(mediaId)
                    )
                    val specLength = if (knownLength > MAX_FULL_PRECACHE_BYTES) {
                        FALLBACK_LONG_TRACK_HEAD_BYTES
                    } else {
                        C.LENGTH_UNSET.toLong()
                    }
                    val streamUri = Uri.parse(
                        "${TrackMediaItemMapper.SCHEME_GMUSIC}://${TrackMediaItemMapper.HOST_TRACK}/$mediaId"
                    )
                    val dataSpec = DataSpec.Builder()
                        .setUri(streamUri)
                        .setKey(mediaId)
                        .setLength(specLength)
                        .build()

                    val writer = CacheWriter(
                        cacheDataSource,
                        dataSpec,
                        ByteArray(BUFFER_SIZE_BYTES)
                    ) { requestLength, bytesCached, _ ->
                        if (requestLength > MAX_FULL_PRECACHE_BYTES &&
                            bytesCached >= FALLBACK_LONG_TRACK_HEAD_BYTES
                        ) {
                            cappedLongTrack = true
                            writerRef.get()?.cancel()
                        }
                    }
                    writerRef.set(writer)
                    Log.d(
                        TAG,
                        "Pre-caching $mediaId (${if (specLength == C.LENGTH_UNSET.toLong()) "full" else "${specLength / 1024}KB"})"
                    )
                    writer.cache()
                    break
                } catch (_: PriorityTaskManager.PriorityTooLowException) {
                    Log.d(TAG, "Pre-cache yielded to active playback for $mediaId (attempt $attempts)")
                } catch (e: CancellationException) {
                    writerRef.get()?.cancel()
                    throw e
                } catch (e: Exception) {
                    if (cappedLongTrack) {
                        Log.d(TAG, "Pre-cache capped at 2MB head for long track $mediaId")
                    } else {
                        Log.w(TAG, "Pre-cache partial or failed for $mediaId: ${e.message}")
                    }
                    break
                } finally {
                    cancelHandle?.dispose()
                    runCatching { cacheDataSource.close() }
                }
            }
        } finally {
            priorityTaskManager.remove(C.PRIORITY_DOWNLOAD)
        }
    }

    private fun warmRamBufferFromDisk(mediaId: String) {
        val dlLen = getCompleteCachedLength(downloadCache, mediaId)
        val sourceCache: SimpleCache
        val totalLen: Long
        if (dlLen in 1L..QueueMemoryBuffer.MAX_SINGLE_TRACK_BYTES.toLong()) {
            sourceCache = downloadCache
            totalLen = dlLen
        } else {
            val pbLen = getCompleteCachedLength(playbackCache, mediaId)
            if (pbLen in 1L..QueueMemoryBuffer.MAX_SINGLE_TRACK_BYTES.toLong()) {
                sourceCache = playbackCache
                totalLen = pbLen
            } else {
                return
            }
        }

        val readOnlySource = CacheDataSource.Factory()
            .setCache(sourceCache)
            .setUpstreamDataSourceFactory(null)
            .setCacheWriteDataSinkFactory(null)
            .setCacheKeyFactory(cacheKeyFactory)
            .createDataSource()

        try {
            val spec = DataSpec.Builder()
                .setUri(Uri.parse("${TrackMediaItemMapper.SCHEME_GMUSIC}://${TrackMediaItemMapper.HOST_TRACK}/$mediaId"))
                .setKey(mediaId)
                .setPosition(0L)
                .setLength(totalLen)
                .build()
            val openedLen = readOnlySource.open(spec)
            val targetSize = if (openedLen > 0L) openedLen.toInt() else totalLen.toInt()
            if (targetSize <= 0 || targetSize > QueueMemoryBuffer.MAX_SINGLE_TRACK_BYTES) return

            val bytes = ByteArray(targetSize)
            var offset = 0
            while (offset < targetSize) {
                val read = readOnlySource.read(bytes, offset, targetSize - offset)
                if (read == C.RESULT_END_OF_INPUT) break
                offset += read
            }
            if (offset == targetSize) {
                queueMemoryBuffer.put(mediaId, bytes)
                Log.d(TAG, "RAM hot-cache warmed for $mediaId (${targetSize / 1024}KB)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to warm RAM buffer for $mediaId: ${e.message}")
        } finally {
            runCatching { readOnlySource.close() }
        }
    }

    private fun getCompleteCachedLength(cache: SimpleCache, key: String): Long {
        return try {
            val contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(key))
            if (contentLength > 0L && cache.getCachedBytes(key, 0L, contentLength) >= contentLength) {
                contentLength
            } else {
                -1L
            }
        } catch (_: Exception) {
            -1L
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val DEFAULT_PRECACHE_COUNT = 5
        private const val MIN_PRECACHE_COUNT = 1
        private const val MAX_PRECACHE_COUNT = 10
        private const val RAM_HOT_TRACK_COUNT = 3
        private const val MAX_FULL_PRECACHE_BYTES = 25L * 1024L * 1024L
        private const val FALLBACK_LONG_TRACK_HEAD_BYTES = 2L * 1024L * 1024L
        private const val BUFFER_SIZE_BYTES = 64 * 1024
        private const val MAX_PRIORITY_YIELD_RETRIES = 12
    }
}
