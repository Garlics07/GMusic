package com.gmusic.app.playback.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.Loader
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Car-resilient [LoadErrorHandlingPolicy]:
 * - Fails fast (`C.TIME_UNSET`) on HTTP 403/410 (already handled by [RefreshingStreamDataSource])
 *   and HTTP 404 or non-retryable parser/cleartext errors.
 * - Retries transient network errors (timeouts, DNS, connection resets, IOException, HTTP 5xx/429)
 *   up to 6 times with capped exponential backoff (500ms → 1000ms → 2000ms → 4000ms).
 */
@OptIn(UnstableApi::class)
class GMusicLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy(MAX_RETRIES) {

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = MAX_RETRIES

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val exception = loadErrorInfo.exception

        if (exception is ParserException ||
            exception is FileNotFoundException ||
            exception is HttpDataSource.CleartextNotPermittedException ||
            exception is Loader.UnexpectedLoaderException ||
            DataSourceException.isCausedByPositionOutOfRange(exception)
        ) {
            return C.TIME_UNSET
        }

        if (exception is HttpDataSource.InvalidResponseCodeException) {
            val code = exception.responseCode
            if (code == 403 || code == 404 || code == 410) {
                return C.TIME_UNSET
            }
            if (code == 429 || code in 500..599) {
                return computeBackoffMs(loadErrorInfo.errorCount)
            }
            if (code in 400..499) {
                return C.TIME_UNSET
            }
        }

        if (exception is SocketTimeoutException ||
            exception is UnknownHostException ||
            exception is ConnectException ||
            exception is IOException
        ) {
            return computeBackoffMs(loadErrorInfo.errorCount)
        }

        return C.TIME_UNSET
    }

    private fun computeBackoffMs(errorCount: Int): Long {
        if (errorCount > MAX_RETRIES) return C.TIME_UNSET
        val shift = minOf((errorCount - 1).coerceAtLeast(0), 3)
        return minOf(500L * (1L shl shift), MAX_BACKOFF_MS)
    }

    companion object {
        private const val MAX_RETRIES = 6
        private const val MAX_BACKOFF_MS = 4_000L
    }
}
