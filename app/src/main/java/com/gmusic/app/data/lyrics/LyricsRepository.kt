package com.gmusic.app.data.lyrics

import com.gmusic.app.data.local.GMusicDao
import com.gmusic.app.data.local.LyricsCacheEntity
import com.gmusic.app.data.network.awaitResponse
import com.gmusic.app.di.ResolutionHttpClient
import com.gmusic.app.domain.model.Track
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

data class LyricLine(
    val timeMs: Long,
    val text: String
)

data class TrackLyrics(
    val trackId: String,
    val lines: List<LyricLine>,
    val isSynced: Boolean
)

@Singleton
class LyricsRepository @Inject constructor(
    private val dao: GMusicDao,
    @ResolutionHttpClient private val okHttpClient: OkHttpClient,
    private val json: Json
) {
    private sealed interface LrclibFetchResult {
        data class Found(val entity: LyricsCacheEntity) : LrclibFetchResult
        data object NotFound : LrclibFetchResult
        data object NetworkError : LrclibFetchResult
    }

    private val inFlightRequests = ConcurrentHashMap<String, CompletableDeferred<TrackLyrics?>>()

    /**
     * Recupera il testo sincronizzato da LRCLIB con caching in Room (`lyrics_cache`)
     * e deduplica SingleFlight per evitare richieste duplicate sullo stesso brano.
     */
    suspend fun getLyricsForTrack(track: Track): TrackLyrics? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        dao.getLyricsCache(track.id)?.let { cached ->
            if (cached.hasLyrics) {
                return@withContext parseCachedEntity(cached)
            }
            if ((now - cached.cachedAt) < NEGATIVE_CACHE_TTL_MS) {
                return@withContext null
            }
        }

        inFlightRequests[track.id]?.let { existing ->
            return@withContext existing.await()
        }

        val created = CompletableDeferred<TrackLyrics?>()
        val raced = inFlightRequests.putIfAbsent(track.id, created)
        if (raced != null) {
            return@withContext raced.await()
        }

        try {
            val result = fetchAndCacheLyrics(track)
            created.complete(result)
            result
        } catch (e: CancellationException) {
            created.cancel(e)
            throw e
        } catch (t: Throwable) {
            created.complete(null)
            null
        } finally {
            inFlightRequests.remove(track.id, created)
        }
    }

    private suspend fun fetchAndCacheLyrics(track: Track): TrackLyrics? {
        val cleanTitle = cleanTrackTitle(track.title)
        val cleanArtist = track.artistName.replace(TOPIC_SUFFIX_REGEX, "").trim()

        val encodedTitle = URLEncoder.encode(cleanTitle, "UTF-8")
        val encodedArtist = URLEncoder.encode(cleanArtist, "UTF-8")

        // 1. Tentativo diretto /api/get
        val getUrl = buildString {
            append("https://lrclib.net/api/get?track_name=").append(encodedTitle)
            append("&artist_name=").append(encodedArtist)
            if (track.durationSeconds > 0L) {
                append("&duration=").append(track.durationSeconds)
            }
        }
        val getResult = fetchFromLrclibGet(getUrl, track.id)
        if (getResult is LrclibFetchResult.Found) {
            dao.upsertLyricsCache(getResult.entity)
            return parseCachedEntity(getResult.entity)
        }

        // 2. Fallback /api/search?q= filtrato per durata (<= 12s) e match titolo/artista
        val searchQ = URLEncoder.encode("$cleanArtist $cleanTitle", "UTF-8")
        val searchUrl = "https://lrclib.net/api/search?q=$searchQ"
        val searchResult = fetchFromLrclibSearch(
            url = searchUrl,
            trackId = track.id,
            expectedTitle = cleanTitle,
            expectedArtist = cleanArtist,
            expectedDurationSec = track.durationSeconds
        )
        if (searchResult is LrclibFetchResult.Found) {
            dao.upsertLyricsCache(searchResult.entity)
            return parseCachedEntity(searchResult.entity)
        }

        // Salva cache negativa solo se entrambe le chiamate non hanno fallito per errori di rete/IO
        if (getResult !is LrclibFetchResult.NetworkError && searchResult !is LrclibFetchResult.NetworkError) {
            dao.upsertLyricsCache(
                LyricsCacheEntity(
                    trackId = track.id,
                    syncedLrc = null,
                    plainLyrics = null,
                    hasLyrics = false,
                    cachedAt = System.currentTimeMillis()
                )
            )
        }
        return null
    }

    private suspend fun fetchFromLrclibGet(url: String, trackId: String): LrclibFetchResult {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", LRCLIB_USER_AGENT)
                .build()
            okHttpClient.newCall(req).awaitResponse().use { resp ->
                if (resp.code == 404) return LrclibFetchResult.NotFound
                if (!resp.isSuccessful) {
                    return if (resp.code >= 500 || resp.code == 429 || resp.code == 408) {
                        LrclibFetchResult.NetworkError
                    } else {
                        LrclibFetchResult.NotFound
                    }
                }
                val body = resp.body?.string() ?: return LrclibFetchResult.NotFound
                val obj = json.parseToJsonElement(body) as? JsonObject ?: return LrclibFetchResult.NotFound
                val synced = (obj["syncedLyrics"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                val plain = (obj["plainLyrics"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                if (synced == null && plain == null) return LrclibFetchResult.NotFound
                LrclibFetchResult.Found(
                    LyricsCacheEntity(
                        trackId = trackId,
                        syncedLrc = synced,
                        plainLyrics = plain,
                        hasLyrics = true
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            LrclibFetchResult.NetworkError
        }
    }

    private suspend fun fetchFromLrclibSearch(
        url: String,
        trackId: String,
        expectedTitle: String,
        expectedArtist: String,
        expectedDurationSec: Long
    ): LrclibFetchResult {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", LRCLIB_USER_AGENT)
                .build()
            okHttpClient.newCall(req).awaitResponse().use { resp ->
                if (resp.code == 404) return LrclibFetchResult.NotFound
                if (!resp.isSuccessful) {
                    return if (resp.code >= 500 || resp.code == 429 || resp.code == 408) {
                        LrclibFetchResult.NetworkError
                    } else {
                        LrclibFetchResult.NotFound
                    }
                }
                val body = resp.body?.string() ?: return LrclibFetchResult.NotFound
                val arr = json.parseToJsonElement(body) as? JsonArray ?: return LrclibFetchResult.NotFound
                if (arr.isEmpty()) return LrclibFetchResult.NotFound

                val normExpectedTitle = normalizeForMatch(expectedTitle)
                val normExpectedArtist = normalizeForMatch(expectedArtist)

                val matchingObjects = arr.mapNotNull { it as? JsonObject }.filter { obj ->
                    val hasText = !(obj["syncedLyrics"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank() ||
                        !(obj["plainLyrics"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()
                    if (!hasText) return@filter false

                    // Controllo durata (tolleranza <= 12s)
                    val candidateDuration = (obj["duration"] as? JsonPrimitive)?.doubleOrNull
                    if (expectedDurationSec > 0L && candidateDuration != null && candidateDuration > 0.0) {
                        if (abs(candidateDuration - expectedDurationSec.toDouble()) > MAX_DURATION_DELTA_SEC) {
                            return@filter false
                        }
                    }

                    // Controllo titolo & artista
                    val candidateTitle = normalizeForMatch(
                        cleanTrackTitle((obj["trackName"] as? JsonPrimitive)?.contentOrNull.orEmpty())
                    )
                    val candidateArtist = normalizeForMatch(
                        (obj["artistName"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    )
                    titlesMatch(normExpectedTitle, candidateTitle) &&
                        artistsMatch(normExpectedArtist, candidateArtist)
                }

                val bestObj = matchingObjects.firstOrNull {
                    !(it["syncedLyrics"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()
                } ?: matchingObjects.firstOrNull()
                    ?: return LrclibFetchResult.NotFound

                val synced = (bestObj["syncedLyrics"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                val plain = (bestObj["plainLyrics"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                if (synced == null && plain == null) return LrclibFetchResult.NotFound
                LrclibFetchResult.Found(
                    LyricsCacheEntity(
                        trackId = trackId,
                        syncedLrc = synced,
                        plainLyrics = plain,
                        hasLyrics = true
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            LrclibFetchResult.NetworkError
        }
    }

    private fun normalizeForMatch(raw: String): String =
        raw.lowercase()
            .replace(NON_ALNUM_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()

    private fun titlesMatch(expected: String, candidate: String): Boolean {
        if (expected.isEmpty() || candidate.isEmpty()) return false
        if (expected == candidate || expected.contains(candidate) || candidate.contains(expected)) {
            return true
        }
        val expectedTokens = expected.split(" ").filter { it.length >= 2 }.toSet()
        val candidateTokens = candidate.split(" ").filter { it.length >= 2 }.toSet()
        if (expectedTokens.isEmpty() || candidateTokens.isEmpty()) return false
        val overlap = expectedTokens.intersect(candidateTokens).size
        val minSize = minOf(expectedTokens.size, candidateTokens.size)
        return overlap.toDouble() / minSize.toDouble() >= 0.6
    }

    private fun artistsMatch(expected: String, candidate: String): Boolean {
        if (expected.isEmpty() || candidate.isEmpty()) return true
        if (expected == candidate || expected.contains(candidate) || candidate.contains(expected)) {
            return true
        }
        val expectedTokens = expected.split(" ").filter { it.length >= 2 }.toSet()
        val candidateTokens = candidate.split(" ").filter { it.length >= 2 }.toSet()
        return expectedTokens.intersect(candidateTokens).isNotEmpty()
    }

    private fun parseCachedEntity(entity: LyricsCacheEntity): TrackLyrics? {
        if (!entity.syncedLrc.isNullOrBlank()) {
            val syncedLines = parseSyncedLrc(entity.syncedLrc)
            if (syncedLines.isNotEmpty()) {
                return TrackLyrics(
                    trackId = entity.trackId,
                    lines = syncedLines,
                    isSynced = true
                )
            }
        }
        if (!entity.plainLyrics.isNullOrBlank()) {
            val plainLines = entity.plainLyrics.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapIndexed { idx, line -> LyricLine(timeMs = idx * 4000L, text = line) }
            if (plainLines.isNotEmpty()) {
                return TrackLyrics(
                    trackId = entity.trackId,
                    lines = plainLines,
                    isSynced = false
                )
            }
        }
        return null
    }

    private fun parseSyncedLrc(lrc: String): List<LyricLine> {
        val list = mutableListOf<LyricLine>()
        for (rawLine in lrc.lines()) {
            val match = LRC_LINE_REGEX.find(rawLine.trim()) ?: continue
            val min = match.groupValues[1].toLongOrNull() ?: 0L
            val sec = match.groupValues[2].toLongOrNull() ?: 0L
            val fracStr = match.groupValues[3]
            val millis = when (fracStr.length) {
                1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
                2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
                3 -> fracStr.toLongOrNull() ?: 0L
                else -> 0L
            }
            val text = match.groupValues[4].trim()
            if (text.isNotEmpty()) {
                list.add(
                    LyricLine(
                        timeMs = min * 60_000L + sec * 1_000L + millis,
                        text = text
                    )
                )
            }
        }
        return list.sortedBy { it.timeMs }
    }

    private fun cleanTrackTitle(raw: String): String =
        raw.replace(PAREN_TAG_REGEX, "")
            .replace(BRACKET_TAG_REGEX, "")
            .trim()

    companion object {
        private const val LRCLIB_USER_AGENT = "GMusic/3.1 (https://github.com/gmusic)"
        private const val NEGATIVE_CACHE_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        private const val MAX_DURATION_DELTA_SEC = 12.0

        private val TOPIC_SUFFIX_REGEX = Regex("(?i)\\s*-\\s*topic$")
        private val LRC_LINE_REGEX = Regex("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?](.*)")
        private val PAREN_TAG_REGEX = Regex("(?i)\\((official|lyric|audio|video|remastered|hd|hq)[^)]*\\)")
        private val BRACKET_TAG_REGEX = Regex("(?i)\\[(official|lyric|audio|video|remastered|hd|hq)[^]]*]")
        private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}\\s]")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
    }
}
