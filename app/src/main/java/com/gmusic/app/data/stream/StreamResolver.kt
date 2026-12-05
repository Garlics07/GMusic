package com.gmusic.app.data.stream

import android.util.Log
import android.util.LruCache
import com.gmusic.app.data.innertube.InnerTubeClient
import com.gmusic.app.data.innertube.ResolvedAudioFormat
import com.gmusic.app.data.local.GMusicDao
import com.gmusic.app.data.local.SettingsDataStore
import com.gmusic.app.data.local.StreamUrlCacheEntity
import com.gmusic.app.data.network.awaitResponse
import com.gmusic.app.di.ResolutionHttpClient
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo

interface StreamResolver {
    suspend fun resolveStreamUrl(videoId: String, forceRefresh: Boolean = false): String
    suspend fun invalidateCache(videoId: String)
    suspend fun invalidateAllCachedUrls()
    suspend fun preResolve(videoId: String)
    suspend fun preResolveStreamUrl(videoId: String) = preResolve(videoId)
}

@Singleton
class ChainedStreamResolver @Inject constructor(
    private val newPipeDownloader: NewPipeOkHttpDownloader,
    private val innerTubeClient: InnerTubeClient,
    private val dao: GMusicDao,
    private val settingsDataStore: SettingsDataStore,
    @ResolutionHttpClient private val okHttpClient: OkHttpClient,
    private val json: Json
) : StreamResolver {

    private enum class ResolutionTier {
        INNERTUBE,
        NEWPIPE,
        PIPED_INVIDIOUS
    }

    private data class InFlightEntry(
        val isForceRefresh: Boolean,
        val generation: Long,
        val deferred: CompletableDeferred<String>
    )

    private data class FailureRecord(
        val count: Int,
        val lastFailureMs: Long
    )

    private val resolverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val memoryCache = LruCache<String, StreamUrlCacheEntity>(MAX_MEMORY_CACHE_ENTRIES)
    private val lastResolvedTier = LruCache<String, ResolutionTier>(MAX_MEMORY_CACHE_ENTRIES)
    private val inFlightResolutions = ConcurrentHashMap<String, InFlightEntry>()
    private val instanceFailureRecords = ConcurrentHashMap<String, FailureRecord>()
    private val pipedRoundRobin = AtomicInteger(0)
    private val invidiousRoundRobin = AtomicInteger(0)
    private val cacheGeneration = AtomicLong(0L)
    private val flightLock = Any()

    @Volatile
    private var highAudioQuality: Boolean = true

    init {
        resolverScope.launch {
            var initialized = false
            settingsDataStore.settingsFlow
                .map { it.highAudioQuality }
                .distinctUntilChanged()
                .collect { high ->
                    val previous = highAudioQuality
                    highAudioQuality = high
                    if (initialized && high != previous) {
                        Log.i(TAG, "Cambio qualità audio (high=$high): invalidazione cache URL stream")
                        invalidateAllCachedUrls()
                    }
                    initialized = true
                }
        }
    }

    override suspend fun resolveStreamUrl(videoId: String, forceRefresh: Boolean): String =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()

            if (!forceRefresh) {
                memoryCache.get(videoId)?.takeIf { it.expiresAtMillis > now }?.let { cached ->
                    inferTier(cached.resolverSource)?.let { lastResolvedTier.put(videoId, it) }
                    Log.d(TAG, "Cache HIT (memory) per $videoId [${cached.resolverSource}, itag=${cached.itag}]")
                    return@withContext cached.streamUrl
                }
                dao.getValidStreamCache(videoId, now)?.let { roomCached ->
                    memoryCache.put(videoId, roomCached)
                    inferTier(roomCached.resolverSource)?.let { lastResolvedTier.put(videoId, it) }
                    Log.d(TAG, "Cache HIT (Room) per $videoId [${roomCached.resolverSource}, itag=${roomCached.itag}]")
                    return@withContext roomCached.streamUrl
                }
            } else {
                invalidateCache(videoId)
            }

            // SingleFlight con generazione: una risoluzione non-refresh vecchia non può mai
            // sovrascrivere una forceRefresh o un'invalidazione più recente.
            var entryToLaunch: InFlightEntry? = null
            val targetEntry: InFlightEntry = synchronized(flightLock) {
                val existing = inFlightResolutions[videoId]
                val currentGen = cacheGeneration.get()
                if (existing != null && existing.generation >= currentGen && (!forceRefresh || existing.isForceRefresh)) {
                    return@synchronized existing
                }
                val startGen = if (forceRefresh) cacheGeneration.incrementAndGet() else currentGen
                val created = InFlightEntry(
                    isForceRefresh = forceRefresh,
                    generation = startGen,
                    deferred = CompletableDeferred()
                )
                inFlightResolutions[videoId] = created
                entryToLaunch = created
                created
            }

            entryToLaunch?.let { created ->
                val qualitySnapshot = highAudioQuality
                resolverScope.launch {
                    try {
                        val resolvedUrl = resolveUncached(
                            videoId = videoId,
                            forceRefresh = forceRefresh,
                            startGeneration = created.generation,
                            highQuality = qualitySnapshot
                        )
                        created.deferred.complete(resolvedUrl)
                    } catch (t: Throwable) {
                        created.deferred.completeExceptionally(t)
                    } finally {
                        synchronized(flightLock) {
                            if (inFlightResolutions[videoId] === created) {
                                inFlightResolutions.remove(videoId)
                            }
                        }
                    }
                }
            }

            targetEntry.deferred.await()
        }

    private suspend fun resolveUncached(
        videoId: String,
        forceRefresh: Boolean,
        startGeneration: Long,
        highQuality: Boolean
    ): String {
        val previousTier = if (forceRefresh) lastResolvedTier.get(videoId) else null
        val allTiers = ResolutionTier.entries
        // Su forceRefresh (es. HTTP 403/410 o cambio IP) degrada il tier appena fallito in coda
        // così da passare immediatamente agli altri tier invece di ciclare sullo stesso URL rotto.
        val tiersToTry = if (forceRefresh && previousTier != null) {
            allTiers.filter { it != previousTier } + previousTier
        } else {
            allTiers
        }

        for (tier in tiersToTry) {
            val resolved = when (tier) {
                ResolutionTier.NEWPIPE -> {
                    withTimeoutOrNull(NEWPIPE_TIMEOUT_MS) {
                        runInterruptible(Dispatchers.IO) { resolveWithNewPipe(videoId, highQuality) }
                    }
                }
                ResolutionTier.INNERTUBE -> innerTubeClient.resolveAudioStream(videoId, highQuality)
                ResolutionTier.PIPED_INVIDIOUS -> resolveWithPipedOrInvidious(videoId, highQuality)
            }
            if (resolved != null) {
                if (cacheGeneration.get() == startGeneration) {
                    lastResolvedTier.put(videoId, tier)
                    saveToCache(videoId, resolved)
                }
                Log.i(
                    TAG,
                    "Risolto con ${resolved.source}: $videoId (itag=${resolved.itag}, mime=${resolved.mimeType}, highQ=$highQuality)"
                )
                return resolved.url
            }
        }

        lastResolvedTier.remove(videoId)
        throw IOException("Impossibile risolvere lo stream audio per videoId=$videoId su tutta la catena")
    }

    override suspend fun invalidateCache(videoId: String) = withContext(Dispatchers.IO) {
        cacheGeneration.incrementAndGet()
        memoryCache.remove(videoId)
        dao.invalidateStreamCache(videoId)
    }

    override suspend fun invalidateAllCachedUrls() {
        withContext(Dispatchers.IO) {
            cacheGeneration.incrementAndGet()
            memoryCache.evictAll()
            lastResolvedTier.evictAll()
            dao.clearAllStreamUrlCache()
            Log.i(TAG, "Cache URL stream invalidata completamente")
        }
    }

    override suspend fun preResolve(videoId: String) {
        try {
            val url = resolveStreamUrl(videoId, forceRefresh = false)
            if (!probeRangePlayable(url)) {
                Log.w(TAG, "Pre-resolve probe fallito per $videoId, provo fallback successivo")
                lastResolvedTier.remove(videoId)
                resolveStreamUrl(videoId, forceRefresh = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Pre-risoluzione fallita per $videoId: ${e.message}")
        }
    }

    private suspend fun saveToCache(videoId: String, format: ResolvedAudioFormat) {
        val entity = StreamUrlCacheEntity(
            videoId = videoId,
            streamUrl = format.url,
            itag = format.itag,
            mimeType = format.mimeType,
            bitrate = format.bitrate,
            expiresAtMillis = format.expiresAtMillis,
            resolverSource = format.source
        )
        memoryCache.put(videoId, entity)
        dao.upsertStreamCache(entity)
    }

    private fun inferTier(source: String): ResolutionTier? = when {
        source.startsWith("NewPipe", ignoreCase = true) -> ResolutionTier.NEWPIPE
        source.startsWith("InnerTube", ignoreCase = true) -> ResolutionTier.INNERTUBE
        source.startsWith("Piped", ignoreCase = true) ||
            source.startsWith("Invidious", ignoreCase = true) -> ResolutionTier.PIPED_INVIDIOUS
        else -> null
    }

    private fun resolveWithNewPipe(videoId: String, highQuality: Boolean): ResolvedAudioFormat? {
        return try {
            newPipeDownloader.ensureInitialized()
            val url = "https://www.youtube.com/watch?v=$videoId"
            val streamInfo = StreamInfo.getInfo(ServiceList.YouTube, url)
            val audioStreams: List<AudioStream> = streamInfo.audioStreams.orEmpty()
            if (audioStreams.isEmpty()) return null

            val comparator = if (highQuality) {
                compareByDescending<AudioStream> { stream ->
                    InnerTubeClient.formatPriority(
                        stream.itag,
                        stream.format?.mimeType ?: "audio/webm",
                        highQuality = true
                    )
                }.thenByDescending { it.averageBitrate }
            } else {
                compareByDescending<AudioStream> { stream ->
                    InnerTubeClient.formatPriority(
                        stream.itag,
                        stream.format?.mimeType ?: "audio/webm",
                        highQuality = false
                    )
                }.thenBy { it.averageBitrate }
            }

            val best = audioStreams
                .filter {
                    it.content.isNotBlank() &&
                        it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP
                }
                .sortedWith(comparator)
                .firstOrNull()
                ?: return null

            val streamUrl = best.content
            val expiresAtMillis = computeExpiryMillis(streamUrl, isProxyUrl = false)

            ResolvedAudioFormat(
                url = streamUrl,
                itag = best.itag,
                mimeType = best.format?.mimeType ?: "audio/webm",
                bitrate = best.averageBitrate,
                expiresAtMillis = expiresAtMillis,
                source = "NewPipeExtractor"
            )
        } catch (e: Exception) {
            Log.w(TAG, "NewPipeExtractor fallback per $videoId: ${e.message}")
            null
        }
    }

    private suspend fun resolveWithPipedOrInvidious(
        videoId: String,
        highQuality: Boolean
    ): ResolvedAudioFormat? {
        val settings = settingsDataStore.settingsFlow.first()

        val pipedList = rotateByRoundRobin(settings.pipedInstances, pipedRoundRobin)
            .sortedBy { effectiveFailureCount(it) }
        probeFirstValid(pipedList) { baseUrl ->
            queryPipedInstance(baseUrl, videoId, highQuality)
        }?.let { return it }

        val invidiousList = rotateByRoundRobin(settings.invidiousInstances, invidiousRoundRobin)
            .sortedBy { effectiveFailureCount(it) }
        return probeFirstValid(invidiousList) { baseUrl ->
            queryInvidiousInstance(baseUrl, videoId, highQuality)
        }
    }

    private fun rotateByRoundRobin(instances: List<String>, counter: AtomicInteger): List<String> {
        if (instances.size <= 1) return instances
        val shift = (counter.getAndIncrement() and Int.MAX_VALUE) % instances.size
        return instances.drop(shift) + instances.take(shift)
    }

    private suspend fun probeFirstValid(
        instances: List<String>,
        probe: suspend (String) -> ResolvedAudioFormat?
    ): ResolvedAudioFormat? = coroutineScope {
        val top = instances.take(MAX_PARALLEL_INSTANCE_PROBES)
        if (top.isEmpty()) return@coroutineScope null

        val channel = Channel<ResolvedAudioFormat?>(top.size)
        val jobs = top.map { baseUrl ->
            launch(Dispatchers.IO) {
                val result = try {
                    probe(baseUrl)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (result != null) {
                    instanceFailureRecords.remove(baseUrl)
                } else {
                    markInstanceFailure(baseUrl)
                }
                channel.trySend(result)
            }
        }

        var remaining = top.size
        var winner: ResolvedAudioFormat? = null
        while (remaining > 0) {
            val candidate = channel.receive()
            remaining--
            if (candidate != null) {
                winner = candidate
                break
            }
        }
        jobs.forEach { it.cancel() }
        channel.close()
        winner
    }

    private suspend fun queryPipedInstance(
        baseUrl: String,
        videoId: String,
        highQuality: Boolean
    ): ResolvedAudioFormat? {
        val req = Request.Builder()
            .url("$baseUrl/streams/$videoId")
            .header("User-Agent", "GMusic/1.0")
            .build()
        okHttpClient.newCall(req).awaitResponse().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            val root = json.parseToJsonElement(body) as? JsonObject ?: return null
            val audioStreams = root["audioStreams"] as? JsonArray ?: return null
            val candidates = audioStreams.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val mime = (obj["mimeType"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                if (!mime.startsWith("audio/", ignoreCase = true)) return@mapNotNull null
                val rawUrl = (obj["url"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val isRelative = rawUrl.startsWith("/")
                val streamUrl = if (isRelative) "${baseUrl.trimEnd('/')}$rawUrl" else rawUrl
                val itag = (obj["itag"] as? JsonPrimitive)?.intOrNull ?: -1
                val bitrate = (obj["bitrate"] as? JsonPrimitive)?.intOrNull ?: 0
                val isProxy = isRelative || !streamUrl.contains("googlevideo.com", ignoreCase = true)
                ResolvedAudioFormat(
                    url = streamUrl,
                    itag = itag,
                    mimeType = mime,
                    bitrate = bitrate,
                    expiresAtMillis = computeExpiryMillis(streamUrl, isProxyUrl = isProxy),
                    source = "Piped($baseUrl)"
                )
            }
            return selectBestFormat(candidates, highQuality)
        }
    }

    private suspend fun queryInvidiousInstance(
        baseUrl: String,
        videoId: String,
        highQuality: Boolean
    ): ResolvedAudioFormat? {
        val req = Request.Builder()
            .url("$baseUrl/api/v1/videos/$videoId")
            .header("User-Agent", "GMusic/1.0")
            .build()
        okHttpClient.newCall(req).awaitResponse().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            val root = json.parseToJsonElement(body) as? JsonObject ?: return null
            val adaptive = root["adaptiveFormats"] as? JsonArray ?: return null
            val candidates = adaptive.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val type = (obj["type"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                if (!type.startsWith("audio/", ignoreCase = true)) return@mapNotNull null
                val rawUrl = (obj["url"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val isRelative = rawUrl.startsWith("/")
                val streamUrl = if (isRelative) "${baseUrl.trimEnd('/')}$rawUrl" else rawUrl
                val itag = (obj["itag"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: -1
                val bitrate = (obj["bitrate"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
                val isProxy = isRelative || !streamUrl.contains("googlevideo.com", ignoreCase = true)
                ResolvedAudioFormat(
                    url = streamUrl,
                    itag = itag,
                    mimeType = type.substringBefore(";"),
                    bitrate = bitrate,
                    expiresAtMillis = computeExpiryMillis(streamUrl, isProxyUrl = isProxy),
                    source = "Invidious($baseUrl)"
                )
            }
            return selectBestFormat(candidates, highQuality)
        }
    }

    private fun selectBestFormat(
        candidates: List<ResolvedAudioFormat>,
        highQuality: Boolean
    ): ResolvedAudioFormat? {
        if (candidates.isEmpty()) return null
        val comparator = if (highQuality) {
            compareByDescending<ResolvedAudioFormat> {
                InnerTubeClient.formatPriority(it.itag, it.mimeType, highQuality = true)
            }.thenByDescending { it.bitrate }
        } else {
            compareByDescending<ResolvedAudioFormat> {
                InnerTubeClient.formatPriority(it.itag, it.mimeType, highQuality = false)
            }.thenBy { it.bitrate }
        }
        return candidates.sortedWith(comparator).firstOrNull()
    }

    private fun computeExpiryMillis(streamUrl: String, isProxyUrl: Boolean): Long {
        val now = System.currentTimeMillis()
        val expireSec = EXPIRE_REGEX.find(streamUrl)?.groupValues?.getOrNull(1)?.toLongOrNull()
        return if (expireSec != null) {
            (expireSec * 1000L) - EXPIRY_SAFETY_MARGIN_MS
        } else if (isProxyUrl) {
            now + ONE_HOUR_MILLIS
        } else {
            now + FIVE_HOURS_MILLIS
        }
    }

    private suspend fun probeRangePlayable(streamUrl: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val ua = StreamUserAgentProvider.userAgentForStreamUrl(streamUrl)
            val req = Request.Builder()
                .url(streamUrl)
                .header("User-Agent", ua)
                .header("Range", "bytes=0-1023")
                .get()
                .build()
            okHttpClient.newCall(req).awaitResponse().use { resp ->
                resp.code in 200..299 || resp.code == 416
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun effectiveFailureCount(baseUrl: String): Int {
        val rec = instanceFailureRecords[baseUrl] ?: return 0
        val now = System.currentTimeMillis()
        return if ((now - rec.lastFailureMs) >= INSTANCE_FAILURE_DECAY_MS) {
            instanceFailureRecords.remove(baseUrl, rec)
            0
        } else {
            rec.count
        }
    }

    private fun markInstanceFailure(baseUrl: String) {
        val now = System.currentTimeMillis()
        instanceFailureRecords.compute(baseUrl) { _, old ->
            val baseCount = if (old != null && (now - old.lastFailureMs) < INSTANCE_FAILURE_DECAY_MS) {
                old.count
            } else {
                0
            }
            FailureRecord(count = baseCount + 1, lastFailureMs = now)
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val MAX_MEMORY_CACHE_ENTRIES = 200
        private const val ONE_HOUR_MILLIS = 60L * 60L * 1000L
        private const val FIVE_HOURS_MILLIS = 5L * 60L * 60L * 1000L
        private const val EXPIRY_SAFETY_MARGIN_MS = 10L * 60L * 1000L
        private const val INSTANCE_FAILURE_DECAY_MS = 10L * 60L * 1000L
        private const val NEWPIPE_TIMEOUT_MS = 6_000L
        private const val MAX_PARALLEL_INSTANCE_PROBES = 3
        private val EXPIRE_REGEX = Regex("[?&]expire=(\\d+)")
    }
}
