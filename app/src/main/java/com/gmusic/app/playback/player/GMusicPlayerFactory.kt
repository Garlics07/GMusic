package com.gmusic.app.playback.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PriorityTaskManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.gmusic.app.data.stream.StreamResolver
import com.gmusic.app.playback.cache.MemoryQueueDataSource
import com.gmusic.app.playback.cache.QueueMemoryBuffer
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import okhttp3.OkHttpClient

/**
 * Constructs the [ExoPlayer] instance with a layered DataSource pipeline:
 * 1. Read-only `@DownloadCache` (offline downloads never evicted)
 * 2. [MemoryQueueDataSource] backed by [QueueMemoryBuffer] (<1 ms RAM hit for next 2-3 tracks)
 * 3. Read-write `@PlaybackCache` with [PriorityTaskManager] (`C.PRIORITY_PLAYBACK`)
 * 4. [RefreshingStreamDataSource] (URL resolution + transparent HTTP 403/410 mid-stream refresh)
 */
@OptIn(UnstableApi::class)
class GMusicPlayerFactory(
    private val context: Context,
    private val streamingHttpClient: OkHttpClient,
    private val playbackCache: SimpleCache,
    private val downloadCache: SimpleCache,
    private val queueMemoryBuffer: QueueMemoryBuffer,
    private val priorityTaskManager: PriorityTaskManager,
    private val streamResolver: StreamResolver
) {
    val cacheKeyFactory: CacheKeyFactory = CacheKeyFactory { dataSpec ->
        dataSpec.key ?: extractVideoIdOrUri(dataSpec.uri)
    }

    fun create(): ExoPlayer {
        // 4. Upstream self-healing streaming source (dedicated @StreamingHttpClient + 403/410 refresh)
        val refreshingUpstreamFactory = RefreshingStreamDataSource.Factory(
            streamingHttpClient = streamingHttpClient,
            streamResolver = streamResolver,
            playbackCache = playbackCache
        )

        // 3. Playback disk cache (24h history + queue retention)
        // ExoPlayer registers C.PRIORITY_PLAYBACK via Builder.setPriorityTaskManager() to preempt
        // TrackPreCacheManager (C.PRIORITY_DOWNLOAD); playback itself must never self-preempt.
        val playbackCacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(playbackCache)
            .setUpstreamDataSourceFactory(refreshingUpstreamFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        // 2. Bounded RAM hot-cache for upcoming queue tracks (<1 ms zero-I/O hit)
        val memoryQueueDataSourceFactory = MemoryQueueDataSource.Factory(
            memoryBuffer = queueMemoryBuffer,
            upstreamFactory = playbackCacheDataSourceFactory,
            cacheKeyFactory = cacheKeyFactory
        )

        // 1. Offline downloads cache (read-only so playback never writes to download store)
        val rootDataSourceFactory = CacheDataSource.Factory()
            .setCache(downloadCache)
            .setUpstreamDataSourceFactory(memoryQueueDataSourceFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 60_000,
                /* maxBufferMs = */ 180_000,
                /* bufferForPlaybackMs = */ 1_200,
                /* bufferForPlaybackAfterRebufferMs = */ 2_500
            )
            .setBackBuffer(
                /* backBufferDurationMs = */ 30_000,
                /* retainBackBufferFromKeyframe = */ false
            )
            .build()

        val mediaSourceFactory = DefaultMediaSourceFactory(rootDataSourceFactory)
            .setLoadErrorHandlingPolicy(GMusicLoadErrorHandlingPolicy())

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setPriorityTaskManager(priorityTaskManager)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
    }

    private fun extractVideoIdOrUri(uri: Uri): String {
        if (uri.scheme == TrackMediaItemMapper.SCHEME_GMUSIC && uri.host == TrackMediaItemMapper.HOST_TRACK) {
            uri.lastPathSegment?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return uri.toString()
    }
}
