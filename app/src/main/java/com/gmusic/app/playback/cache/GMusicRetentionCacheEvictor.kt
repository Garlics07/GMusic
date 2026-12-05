package com.gmusic.app.playback.cache

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Retention-aware LRU [CacheEvictor] for the playback audio cache.
 *
 * - Pass 1 (Soft cap = 768 MB): evicts oldest LRU spans NOT in 24h local play history
 *   and NOT in the active/upcoming queue.
 * - Pass 2 (Hard safety ceiling = 1.5 GB): only triggered if 24h listening exceeds 1.5 GB;
 *   evicts oldest LRU spans NOT in the active/upcoming queue so playback never stalls and
 *   storage cannot grow unbounded.
 */
@OptIn(UnstableApi::class)
@Singleton
class GMusicRetentionCacheEvictor @Inject constructor() : CacheEvictor {

    private val lock = Any()
    private val leastRecentlyUsed = TreeSet<CacheSpan>(::compareSpans)
    private var currentSize: Long = 0L

    @Volatile
    private var historySeeded: Boolean = false
    private val history24hTimestamps = ConcurrentHashMap<String, Long>()
    private val queueProtectedKeys = AtomicReference<Set<String>>(emptySet())

    fun setHistory24hKeys(keys: Set<String>) {
        val now = System.currentTimeMillis()
        for (key in keys) {
            if (key.isNotBlank()) {
                history24hTimestamps.putIfAbsent(key, now)
            }
        }
        pruneExpiredHistory(now)
        historySeeded = true
    }

    fun addHistory24hKey(trackId: String) {
        if (trackId.isBlank()) return
        val now = System.currentTimeMillis()
        history24hTimestamps[trackId] = now
        pruneExpiredHistory(now)
    }

    fun clearHistory24hKeys() {
        history24hTimestamps.clear()
    }

    fun setQueueProtectedKeys(keys: Set<String>) {
        queueProtectedKeys.set(keys.filterTo(HashSet(keys.size)) { it.isNotBlank() })
    }

    fun getProtectedCount(): Int {
        pruneExpiredHistory(System.currentTimeMillis())
        val queue = queueProtectedKeys.get()
        if (history24hTimestamps.isEmpty()) return queue.size
        if (queue.isEmpty()) return history24hTimestamps.size
        val combined = HashSet<String>(history24hTimestamps.size + queue.size)
        combined.addAll(history24hTimestamps.keys)
        combined.addAll(queue)
        return combined.size
    }

    private fun pruneExpiredHistory(now: Long) {
        val cutoff = now - TWENTY_FOUR_HOURS_MS
        val iter = history24hTimestamps.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value < cutoff) {
                iter.remove()
            }
        }
    }

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() {
        // Spans are registered via onSpanAdded during SimpleCache initialization.
    }

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) {
            evictCache(cache, length)
        }
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        synchronized(lock) {
            if (leastRecentlyUsed.add(span)) {
                currentSize += span.length
            }
        }
        evictCache(cache, 0L)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        synchronized(lock) {
            if (leastRecentlyUsed.remove(span)) {
                currentSize = (currentSize - span.length).coerceAtLeast(0L)
            }
        }
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }

    private fun evictCache(cache: Cache, requiredSpace: Long) {
        val safeRequired = requiredSpace.coerceAtLeast(0L)
        pruneExpiredHistory(System.currentTimeMillis())

        // Pass 1: Soft cap (768 MB) — skipped until 24h history is seeded from Room at startup
        // so initialization does not wipe 24h-protected spans before history24hTimestamps is populated.
        if (historySeeded) {
            val skippedPass1 = HashSet<CacheSpan>()
            while (true) {
                val queue = queueProtectedKeys.get()
                val candidate = synchronized(lock) {
                    if (currentSize + safeRequired <= SOFT_MAX_BYTES) return
                    leastRecentlyUsed.firstOrNull { span ->
                        !history24hTimestamps.containsKey(span.key) &&
                            span.key !in queue &&
                            span !in skippedPass1
                    }
                } ?: break

                cache.removeSpan(candidate)
                val stillPresent = synchronized(lock) { candidate in leastRecentlyUsed }
                if (stillPresent) {
                    skippedPass1.add(candidate)
                }
            }
        }

        // Pass 2: Hard ceiling (1.5 GB) — evict oldest spans outside active/upcoming queue
        val skippedPass2 = HashSet<CacheSpan>()
        while (true) {
            val queue = queueProtectedKeys.get()
            val candidate = synchronized(lock) {
                if (currentSize + safeRequired <= HARD_MAX_BYTES) return
                leastRecentlyUsed.firstOrNull { span ->
                    span.key !in queue && span !in skippedPass2
                }
            } ?: break

            cache.removeSpan(candidate)
            val stillPresent = synchronized(lock) { candidate in leastRecentlyUsed }
            if (stillPresent) {
                skippedPass2.add(candidate)
            }
        }
    }

    private fun compareSpans(lhs: CacheSpan, rhs: CacheSpan): Int {
        val lastTouchDelta = lhs.lastTouchTimestamp - rhs.lastTouchTimestamp
        if (lastTouchDelta == 0L) {
            return lhs.compareTo(rhs)
        }
        return if (lhs.lastTouchTimestamp < rhs.lastTouchTimestamp) -1 else 1
    }

    companion object {
        const val SOFT_MAX_BYTES: Long = 768L * 1024L * 1024L
        const val HARD_MAX_BYTES: Long = 1536L * 1024L * 1024L
        private const val TWENTY_FOUR_HOURS_MS: Long = 24L * 60L * 60L * 1000L
    }
}
