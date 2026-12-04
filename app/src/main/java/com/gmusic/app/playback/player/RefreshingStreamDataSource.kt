package com.gmusic.app.playback.player

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.gmusic.app.data.stream.StreamResolver
import com.gmusic.app.data.stream.StreamUserAgentProvider
import com.gmusic.app.playback.queue.TrackMediaItemMapper
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient

/**
 * Self-healing [DataSource] wrapping [OkHttpDataSource] and [StreamResolver].
 *
 * Resolves `gmusic://track/<videoId>` URIs on open, applies the matching User-Agent via
 * [StreamUserAgentProvider], and transparently catches HTTP 403/410 mid-stream URL
 * expirations (e.g. cell/IP handovers while driving) by force-refreshing the URL and
 * retrying the exact byte range without dropping ExoPlayer into [androidx.media3.common.Player.STATE_IDLE].
 * If a refreshed format causes HTTP 416 (Range Not Satisfiable), evicts the incompatible
 * partial cache entry from [playbackCache] so ExoPlayer cleanly reloads from byte 0.
 */
@OptIn(UnstableApi::class)
class RefreshingStreamDataSource(
    private val okHttpDataSource: OkHttpDataSource,
    private val streamResolver: StreamResolver,
    private val playbackCache: SimpleCache
) : DataSource {

    override fun addTransferListener(transferListener: TransferListener) {
        okHttpDataSource.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val videoId = extractVideoId(dataSpec)
        if (videoId == null) {
            val urlStr = dataSpec.uri.toString()
            val spec = if (dataSpec.httpRequestHeaders.containsKey(HEADER_USER_AGENT)) {
                dataSpec
            } else {
                val ua = StreamUserAgentProvider.userAgentForStreamUrl(urlStr)
                dataSpec.buildUpon()
                    .setHttpRequestHeaders(dataSpec.httpRequestHeaders + (HEADER_USER_AGENT to ua))
                    .build()
            }
            return okHttpDataSource.open(spec)
        }

        val initialUrl = resolveUrlBlocking(videoId, forceRefresh = false)
        val initialSpec = buildResolvedSpec(dataSpec, videoId, initialUrl)

        return try {
            okHttpDataSource.open(initialSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            when (e.responseCode) {
                403, 410 -> {
                    Log.w(
                        TAG,
                        "HTTP ${e.responseCode} mid-stream for $videoId at pos=${dataSpec.position}; refreshing URL transparently"
                    )
                    runCatching { okHttpDataSource.close() }
                    val refreshedUrl = resolveUrlBlocking(videoId, forceRefresh = true)
                    val retrySpec = buildResolvedSpec(dataSpec, videoId, refreshedUrl)
                    try {
                        okHttpDataSource.open(retrySpec)
                    } catch (retryEx: HttpDataSource.InvalidResponseCodeException) {
                        if (retryEx.responseCode == 416) {
                            Log.w(
                                TAG,
                                "HTTP 416 after refresh for $videoId (format/length changed); evicting partial playback cache"
                            )
                            runCatching { playbackCache.removeResource(videoId) }
                        }
                        throw retryEx
                    }
                }
                416 -> {
                    Log.w(TAG, "HTTP 416 for $videoId; evicting partial playback cache")
                    runCatching { playbackCache.removeResource(videoId) }
                    throw e
                }
                else -> throw e
            }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        okHttpDataSource.read(buffer, offset, length)

    override fun getUri(): Uri? = okHttpDataSource.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        okHttpDataSource.responseHeaders

    override fun close() {
        okHttpDataSource.close()
    }

    private fun extractVideoId(dataSpec: DataSpec): String? {
        val uri = dataSpec.uri
        if (uri.scheme == TrackMediaItemMapper.SCHEME_GMUSIC &&
            uri.host == TrackMediaItemMapper.HOST_TRACK
        ) {
            return uri.lastPathSegment?.takeIf { it.isNotBlank() }
                ?: dataSpec.key?.takeIf { it.isNotBlank() }
                ?: throw IOException("VideoId mancante nell'URI $uri")
        }
        return null
    }

    private fun buildResolvedSpec(original: DataSpec, videoId: String, resolvedUrl: String): DataSpec {
        val ua = StreamUserAgentProvider.userAgentForStreamUrl(resolvedUrl)
        return original.buildUpon()
            .setUri(Uri.parse(resolvedUrl))
            .setHttpRequestHeaders(original.httpRequestHeaders + (HEADER_USER_AGENT to ua))
            .setKey(videoId)
            .build()
    }

    private fun resolveUrlBlocking(videoId: String, forceRefresh: Boolean): String {
        return try {
            runBlocking(Dispatchers.IO) {
                streamResolver.resolveStreamUrl(videoId, forceRefresh = forceRefresh)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Risoluzione stream interrotta per $videoId").apply { initCause(e) }
        } catch (e: CancellationException) {
            throw InterruptedIOException("Risoluzione stream cancellata per $videoId").apply { initCause(e) }
        }
    }

    class Factory(
        streamingHttpClient: OkHttpClient,
        private val streamResolver: StreamResolver,
        private val playbackCache: SimpleCache
    ) : DataSource.Factory {

        private val okHttpFactory = OkHttpDataSource.Factory(streamingHttpClient)
            .setDefaultRequestProperties(
                mapOf(HEADER_USER_AGENT to StreamUserAgentProvider.USER_AGENT_ANDROID_VR)
            )

        override fun createDataSource(): DataSource = RefreshingStreamDataSource(
            okHttpDataSource = okHttpFactory.createDataSource(),
            streamResolver = streamResolver,
            playbackCache = playbackCache
        )
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val HEADER_USER_AGENT = "User-Agent"
    }
}
