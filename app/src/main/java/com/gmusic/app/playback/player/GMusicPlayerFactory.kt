package com.gmusic.app.playback.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.gmusic.app.data.stream.StreamResolver
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient

/**
 * Constructs the [ExoPlayer] instance with [CacheDataSource] wrapping [ResolvingDataSource]
 * so cached/downloaded tracks hit disk immediately without blocking on stream URL resolution.
 */
@OptIn(UnstableApi::class)
class GMusicPlayerFactory(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val simpleCache: SimpleCache,
    private val streamResolver: StreamResolver
) {
    val cacheKeyFactory: CacheKeyFactory = CacheKeyFactory { dataSpec ->
        dataSpec.key ?: extractVideoIdOrUri(dataSpec.uri)
    }

    /** Client dedicato allo streaming: timeout stretti per non restare fermi su socket morti. */
    private val playerHttpClient: OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * Più retry di rete (6) ma fallimento immediato su 403/404/410: l'URL è scaduto/legato a un altro IP
     * e va ri-risolto da [PlayerEventCoordinator], non ritentato a vuoto.
     */
    private class StreamLoadErrorPolicy : DefaultLoadErrorHandlingPolicy(6) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val ex = loadErrorInfo.exception
            if (ex is HttpDataSource.InvalidResponseCodeException &&
                (ex.responseCode == 403 || ex.responseCode == 404 || ex.responseCode == 410)
            ) {
                return C.TIME_UNSET
            }
            return super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    fun create(): ExoPlayer {
        val okHttpFactory = OkHttpDataSource.Factory(playerHttpClient)
            .setDefaultRequestProperties(mapOf("User-Agent" to PlayerUserAgentHelper.DEFAULT_USER_AGENT))

        val resolvingFactory = ResolvingDataSource.Factory(okHttpFactory) { dataSpec: DataSpec ->
            val uri = dataSpec.uri
            if (uri.scheme == TrackMediaItemMapper.SCHEME_GMUSIC && uri.host == TrackMediaItemMapper.HOST_TRACK) {
                val videoId = uri.lastPathSegment
                    ?: throw IOException("VideoId mancante nell'URI $uri")
                val resolvedUrl = runBlocking(Dispatchers.IO) {
                    streamResolver.resolveStreamUrl(videoId, forceRefresh = false)
                }
                val ua = PlayerUserAgentHelper.forStreamUrl(resolvedUrl)
                dataSpec.buildUpon()
                    .setUri(Uri.parse(resolvedUrl))
                    .setHttpRequestHeaders(mapOf("User-Agent" to ua))
                    .setKey(videoId)
                    .build()
            } else {
                dataSpec
            }
        }

        // CacheDataSource sits outside ResolvingDataSource for instant local cache/download hits
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(resolvingFactory)
            .setCacheKeyFactory(cacheKeyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 60_000,
                /* maxBufferMs = */ 240_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 4_000
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(cacheDataSourceFactory)
                    .setLoadErrorHandlingPolicy(StreamLoadErrorPolicy())
            )
            .setLoadControl(loadControl)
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
