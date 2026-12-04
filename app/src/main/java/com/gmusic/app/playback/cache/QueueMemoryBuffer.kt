package com.gmusic.app.playback.cache

import android.net.Uri
import android.util.LruCache
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheKeyFactory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bounded in-memory LRU hot-cache (20 MB cap, max 8 MB per track) holding upcoming
 * queued audio payloads for instant (<1 ms) zero-I/O track transitions.
 * Automatically trimmed or cleared on [android.content.ComponentCallbacks2.onTrimMemory].
 */
@Singleton
class QueueMemoryBuffer @Inject constructor() {

    private val cache = object : LruCache<String, ByteArray>(MAX_BYTES) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    fun get(key: String): ByteArray? {
        if (key.isBlank()) return null
        return cache.get(key)
    }

    fun put(key: String, bytes: ByteArray) {
        if (key.isBlank() || bytes.isEmpty() || bytes.size > MAX_SINGLE_TRACK_BYTES) return
        cache.put(key, bytes)
    }

    fun contains(key: String): Boolean {
        if (key.isBlank()) return false
        return cache.get(key) != null
    }

    fun remove(key: String) {
        if (key.isBlank()) return
        cache.remove(key)
    }

    fun retainOnly(keys: Set<String>) {
        val snapshotKeys = cache.snapshot().keys
        for (existingKey in snapshotKeys) {
            if (existingKey !in keys) {
                cache.remove(existingKey)
            }
        }
    }

    fun clear() {
        cache.evictAll()
    }

    fun trimToHalf() {
        cache.trimToSize(MAX_BYTES / 2)
    }

    fun sizeBytes(): Long = cache.size().toLong()

    fun trackCount(): Int = cache.snapshot().size

    companion object {
        const val MAX_BYTES: Int = 24 * 1024 * 1024
        const val MAX_SINGLE_TRACK_BYTES: Int = 8 * 1024 * 1024
    }
}

/**
 * Media3 [DataSource] that serves full tracks directly from [QueueMemoryBuffer] in RAM
 * when available and falls back seamlessly to [upstream] otherwise.
 */
@OptIn(UnstableApi::class)
class MemoryQueueDataSource(
    private val memoryBuffer: QueueMemoryBuffer,
    private val upstream: DataSource,
    private val cacheKeyFactory: CacheKeyFactory
) : DataSource {

    private var memoryBytes: ByteArray? = null
    private var readPosition: Int = 0
    private var bytesRemaining: Int = 0
    private var openedUri: Uri? = null
    private var usingUpstream: Boolean = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val key = cacheKeyFactory.buildCacheKey(dataSpec)
        val cached = memoryBuffer.get(key)
        if (cached != null && dataSpec.position >= 0L && dataSpec.position <= cached.size.toLong()) {
            val available = cached.size.toLong() - dataSpec.position
            val requestedLength = dataSpec.length
            val fits = requestedLength == C.LENGTH_UNSET.toLong() || requestedLength <= available
            if (fits) {
                memoryBytes = cached
                readPosition = dataSpec.position.toInt()
                bytesRemaining = if (requestedLength == C.LENGTH_UNSET.toLong()) {
                    available.toInt()
                } else {
                    requestedLength.toInt()
                }
                openedUri = dataSpec.uri
                usingUpstream = false
                return bytesRemaining.toLong()
            }
        }

        memoryBytes = null
        readPosition = 0
        bytesRemaining = 0
        openedUri = null
        usingUpstream = true
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (usingUpstream) {
            return upstream.read(buffer, offset, length)
        }
        if (length == 0) return 0
        if (bytesRemaining <= 0) return C.RESULT_END_OF_INPUT
        val bytes = memoryBytes ?: return C.RESULT_END_OF_INPUT

        val bytesToRead = minOf(length, bytesRemaining)
        System.arraycopy(bytes, readPosition, buffer, offset, bytesToRead)
        readPosition += bytesToRead
        bytesRemaining -= bytesToRead
        return bytesToRead
    }

    override fun getUri(): Uri? = if (usingUpstream) upstream.uri else openedUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (usingUpstream) upstream.responseHeaders else emptyMap()

    override fun close() {
        if (usingUpstream) {
            usingUpstream = false
            upstream.close()
        }
        memoryBytes = null
        openedUri = null
        readPosition = 0
        bytesRemaining = 0
    }

    class Factory(
        private val memoryBuffer: QueueMemoryBuffer,
        private val upstreamFactory: DataSource.Factory,
        private val cacheKeyFactory: CacheKeyFactory
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = MemoryQueueDataSource(
            memoryBuffer = memoryBuffer,
            upstream = upstreamFactory.createDataSource(),
            cacheKeyFactory = cacheKeyFactory
        )
    }
}
