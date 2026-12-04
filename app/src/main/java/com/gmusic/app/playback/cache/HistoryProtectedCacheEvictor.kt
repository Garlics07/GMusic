package com.gmusic.app.playback.cache

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap

/**
 * LRU evictor che NON espelle:
 *  - i brani riprodotti nelle ultime 24 ore (cronologia),
 *  - i brani scaricati,
 *  - i brani della coda corrente (protezione temporanea).
 *
 * Se la quota protetta supera [HARD_LIMIT_FACTOR] x [maxBytes] viene comunque applicato l'LRU
 * anche ai brani protetti, così la cache non cresce all'infinito.
 */
@OptIn(UnstableApi::class)
class HistoryProtectedCacheEvictor(private val maxBytes: Long) : CacheEvictor {

    private val protectedUntil = ConcurrentHashMap<String, Long>()
    private val downloadedKeys = ConcurrentHashMap.newKeySet<String>()

    private val spans = TreeSet<CacheSpan> { lhs, rhs ->
        val delta = lhs.lastTouchTimestamp - rhs.lastTouchTimestamp
        if (delta == 0L) lhs.compareTo(rhs) else if (lhs.lastTouchTimestamp < rhs.lastTouchTimestamp) -1 else 1
    }
    private var currentSize = 0L

    /** Protegge [key] fino a [untilMillis] (epoch ms). */
    fun protect(key: String, untilMillis: Long) {
        if (key.isBlank()) return
        protectedUntil.merge(normalize(key), untilMillis) { old, new -> maxOf(old, new) }
    }

    /** Registra un ascolto avvenuto a [playedAtMillis]: protetto per 24h da quel momento. */
    fun markPlayed(key: String, playedAtMillis: Long = System.currentTimeMillis()) {
        protect(key, playedAtMillis + HISTORY_PROTECTION_MS)
    }

    fun setDownloaded(key: String, downloaded: Boolean) {
        val k = normalize(key)
        if (downloaded) downloadedKeys.add(k) else downloadedKeys.remove(k)
    }

    fun loadInitialState(history: Map<String, Long>, downloadedIds: Collection<String>) {
        history.forEach { (id, playedAt) -> markPlayed(id, playedAt) }
        downloadedIds.forEach { downloadedKeys.add(normalize(it)) }
    }

    private fun normalize(key: String): String =
        if (key.startsWith("gmusic://")) key.substringAfterLast('/') else key

    private fun isProtected(span: CacheSpan, now: Long): Boolean {
        val k = normalize(span.key)
        if (k in downloadedKeys) return true
        val until = protectedUntil[k] ?: return false
        if (until <= now) {
            protectedUntil.remove(k, until)
            return false
        }
        return true
    }

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() = Unit

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) {
            evict(cache, length)
        }
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        spans.add(span)
        currentSize += span.length
        evict(cache, 0)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        if (spans.remove(span)) currentSize -= span.length
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }

    private fun evict(cache: Cache, requiredSpace: Long) {
        if (currentSize + requiredSpace <= maxBytes) return
        val now = System.currentTimeMillis()

        // Passo 1: solo brani non protetti, dal meno recente.
        for (span in spans.toList()) {
            if (currentSize + requiredSpace <= maxBytes) return
            if (isProtected(span, now)) continue
            removeQuietly(cache, span)
        }

        // Passo 2: limite rigido, evita crescita illimitata.
        val hardLimit = (maxBytes * HARD_LIMIT_FACTOR).toLong()
        for (span in spans.toList()) {
            if (currentSize + requiredSpace <= hardLimit) return
            removeQuietly(cache, span)
        }
    }

    private fun removeQuietly(cache: Cache, span: CacheSpan) {
        try {
            cache.removeSpan(span)
        } catch (_: Cache.CacheException) {
            // già rimosso o in uso: ignora
        }
    }

    companion object {
        const val HISTORY_PROTECTION_MS = 24L * 60L * 60L * 1000L
        const val QUEUE_PROTECTION_MS = 6L * 60L * 60L * 1000L
        private const val HARD_LIMIT_FACTOR = 1.5
    }
}
