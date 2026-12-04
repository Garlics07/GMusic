package com.gmusic.app.data.stream

import android.util.Log
import com.gmusic.app.data.innertube.InnerTubeClient
import com.gmusic.app.data.innertube.ResolvedAudioFormat
import com.gmusic.app.data.local.GMusicDao
import com.gmusic.app.data.local.SettingsDataStore
import com.gmusic.app.data.local.StreamUrlCacheEntity
import com.gmusic.app.di.ResolutionHttpClient
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo

interface StreamResolver {
    suspend fun resolveStreamUrl(videoId: String, forceRefresh: Boolean = false): String
    suspend fun invalidateCache(videoId: String)
    /** Scarta tutti gli URL in cache (es. dopo un cambio rete: gli URL googlevideo sono legati all'IP). */
    suspend fun invalidateAll()
    suspend fun preResolve(videoId: String)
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
        NEWPIPE,
        INNERTUBE,
        PIPED_INVIDIOUS
    }

    private val resolverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val memoryCache = ConcurrentHashMap<String, StreamUrlCacheEntity>()
    private val inFlightResolutions = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val lastResolvedTier = ConcurrentHashMap<String, ResolutionTier>()
    private val instanceFailureCounts = ConcurrentHashMap<String, Int>()
    private val pipedRoundRobin = AtomicInteger(0)
    private val invidiousRoundRobin = AtomicInteger(0)

    override suspend fun resolveStreamUrl(videoId: String, forceRefresh: Boolean): String =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()

            if (!forceRefresh) {
                memoryCache[videoId]?.takeIf { it.expiresAtMillis > now }?.let { cached ->
                    inferTier(cached.resolverSource)?.let { lastResolvedTier[videoId] = it }
                    Log.d(TAG, "Cache HIT (memory) per $videoId [${cached.resolverSource}, itag=${cached.itag}]")
                    return@withContext cached.streamUrl
                }
                dao.getValidStreamCache(videoId, now)?.let { roomCached ->
                    memoryCache[videoId] = roomCached
                    inferTier(roomCached.resolverSource)?.let { lastResolvedTier[videoId] = it }
                    Log.d(TAG, "Cache HIT (Room) per $videoId [${roomCached.resolverSource}, itag=${roomCached.itag}]")
                    return@withContext roomCached.streamUrl
                }
            } else {
                invalidateCache(videoId)
            }

            // SingleFlight deduplication: richieste concorrenti sullo stesso videoId condividono la risoluzione
            val flightKey = if (forceRefresh) "$videoId#refresh" else videoId
            inFlightResolutions[flightKey]?.let { existing ->
                return@withContext existing.await()
            }

            val created = CompletableDeferred<String>()
            val raced = inFlightResolutions.putIfAbsent(flightKey, created)
            if (raced != null) {
                return@withContext raced.await()
            }

            resolverScope.launch {
                try {
                    val resolvedUrl = resolveUncached(videoId, forceRefresh)
                    created.complete(resolvedUrl)
                } catch (t: Throwable) {
                    created.completeExceptionally(t)
                } finally {
                    inFlightResolutions.remove(flightKey, created)
                }
            }

            created.await()
        }

    private suspend fun resolveUncached(videoId: String, forceRefresh: Boolean): String {
        val failedTier = if (forceRefresh) lastResolvedTier[videoId] else null
        val allTiers = ResolutionTier.entries
        val tiersToTry = if (failedTier != null) {
            val startIdx = (failedTier.ordinal + 1) % allTiers.size
            (0 until allTiers.size - 1).map { offset ->
                allTiers[(startIdx + offset) % allTiers.size]
            }
        } else {
            allTiers
        }

        for (tier in tiersToTry) {
            val resolved = when (tier) {
                ResolutionTier.NEWPIPE -> {
                    withTimeoutOrNull(NEWPIPE_TIMEOUT_MS) {
                        runInterruptible(Dispatchers.IO) { resolveWithNewPipe(videoId) }
                    }
                }
                ResolutionTier.INNERTUBE -> innerTubeClient.resolveAudioStream(videoId)
                ResolutionTier.PIPED_INVIDIOUS -> resolveWithPipedOrInvidious(videoId)
            }
            if (resolved != null) {
                lastResolvedTier[videoId] = tier
                saveToCache(videoId, resolved)
                Log.i(TAG, "Risolto con ${resolved.source}: $videoId (itag=${resolved.itag}, mime=${resolved.mimeType})")
                return resolved.url
            }
        }

        lastResolvedTier.remove(videoId)
        throw IOException("Impossibile risolvere lo stream audio per videoId=$videoId su tutta la catena")
    }

    override suspend fun invalidateCache(videoId: String) = withContext(Dispatchers.IO) {
        memoryCache.remove(videoId)
        dao.invalidateStreamCache(videoId)
    }

    override suspend fun invalidateAll() = withContext(Dispatchers.IO) {
        memoryCache.clear()
        dao.clearStreamCache()
    }

    override suspend fun preResolve(videoId: String) {
        try {
            val url = resolveStreamUrl(videoId, forceRefresh = false)
            if (!probeRangePlayable(url)) {
                Log.w(TAG, "Pre-resolve probe fallito per $videoId, provo fallback successivo")
                resolveStreamUrl(videoId, forceRefresh = true)
            }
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
        memoryCache[videoId] = entity
        dao.upsertStreamCache(entity)
    }

    private fun inferTier(source: String): ResolutionTier? = when {
        source.startsWith("NewPipe", ignoreCase = true) -> ResolutionTier.NEWPIPE
        source.startsWith("InnerTube", ignoreCase = true) -> ResolutionTier.INNERTUBE
        source.startsWith("Piped", ignoreCase = true) ||
            source.startsWith("Invidious", ignoreCase = true) -> ResolutionTier.PIPED_INVIDIOUS
        else -> null
    }

    private fun resolveWithNewPipe(videoId: String): ResolvedAudioFormat? {
        return try {
            newPipeDownloader.ensureInitialized()
            val url = "https://www.youtube.com/watch?v=$videoId"
            val streamInfo = StreamInfo.getInfo(ServiceList.YouTube, url)
            val audioStreams: List<AudioStream> = streamInfo.audioStreams.orEmpty()
            if (audioStreams.isEmpty()) return null

            val best = audioStreams
                .filter { it.content.isNotBlank() }
                .sortedWith(
                    compareByDescending<AudioStream> { stream ->
                        InnerTubeClient.formatPriority(stream.itag, stream.format?.mimeType ?: "audio/webm")
                    }.thenByDescending { it.averageBitrate }
                )
                .firstOrNull()
                ?: return null

            val streamUrl = best.content
            val expireSec = Regex("[?&]expire=(\\d+)").find(streamUrl)?.groupValues?.getOrNull(1)?.toLongOrNull()
            val expiresAtMillis = if (expireSec != null) {
                (expireSec * 1000L) - 60_000L
            } else {
                System.currentTimeMillis() + FIVE_HOURS_MILLIS
            }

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

    private suspend fun resolveWithPipedOrInvidious(videoId: String): ResolvedAudioFormat? {
        val settings = settingsDataStore.settingsFlow.first()

        val pipedList = rotateByRoundRobin(settings.pipedInstances, pipedRoundRobin)
            .sortedBy { instanceFailureCounts[it] ?: 0 }
        probeFirstValid(pipedList) { baseUrl -> queryPipedInstance(baseUrl, videoId) }?.let { return it }

        val invidiousList = rotateByRoundRobin(settings.invidiousInstances, invidiousRoundRobin)
            .sortedBy { instanceFailureCounts[it] ?: 0 }
        return probeFirstValid(invidiousList) { baseUrl -> queryInvidiousInstance(baseUrl, videoId) }
    }

    private fun rotateByRoundRobin(instances: List<String>, counter: AtomicInteger): List<String> {
        if (instances.size <= 1) return instances
        val shift = (counter.getAndIncrement() and Int.MAX_VALUE) % instances.size
        return instances.drop(shift) + instances.take(shift)
    }

    private suspend fun probeFirstValid(
        instances: List<String>,
        probe: (String) -> ResolvedAudioFormat?
    ): ResolvedAudioFormat? = coroutineScope {
        val top = instances.take(MAX_PARALLEL_INSTANCE_PROBES)
        if (top.isEmpty()) return@coroutineScope null

        val channel = Channel<ResolvedAudioFormat?>(top.size)
        val jobs = top.map { baseUrl ->
            launch(Dispatchers.IO) {
                val result = try {
                    probe(baseUrl)
                } catch (_: Exception) {
                    null
                }
                if (result != null) {
                    instanceFailureCounts[baseUrl] = 0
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

    private fun queryPipedInstance(baseUrl: String, videoId: String): ResolvedAudioFormat? {
        val req = Request.Builder()
            .url("$baseUrl/streams/$videoId")
            .header("User-Agent", "GMusic/1.0")
            .build()
        okHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            val root = json.parseToJsonElement(body).jsonObject
            val audioStreams = root["audioStreams"]?.jsonArray ?: return null
            return audioStreams.mapNotNull { el ->
                val obj = el.jsonObject
                val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (!mime.startsWith("audio/")) return@mapNotNull null
                val streamUrl = obj["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val itag = obj["itag"]?.jsonPrimitive?.intOrNull ?: -1
                val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: 0
                ResolvedAudioFormat(
                    url = streamUrl,
                    itag = itag,
                    mimeType = mime,
                    bitrate = bitrate,
                    expiresAtMillis = System.currentTimeMillis() + FIVE_HOURS_MILLIS,
                    source = "Piped($baseUrl)"
                )
            }.sortedWith(
                compareByDescending<ResolvedAudioFormat> {
                    InnerTubeClient.formatPriority(it.itag, it.mimeType)
                }.thenByDescending { it.bitrate }
            ).firstOrNull()
        }
    }

    private fun queryInvidiousInstance(baseUrl: String, videoId: String): ResolvedAudioFormat? {
        val req = Request.Builder()
            .url("$baseUrl/api/v1/videos/$videoId")
            .header("User-Agent", "GMusic/1.0")
            .build()
        okHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            val root = json.parseToJsonElement(body).jsonObject
            val adaptive = root["adaptiveFormats"]?.jsonArray ?: return null
            return adaptive.mapNotNull { el ->
                val obj = el.jsonObject
                val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (!type.startsWith("audio/")) return@mapNotNull null
                val streamUrl = obj["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val itag = obj["itag"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: -1
                val bitrate = obj["bitrate"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                ResolvedAudioFormat(
                    url = streamUrl,
                    itag = itag,
                    mimeType = type.substringBefore(";"),
                    bitrate = bitrate,
                    expiresAtMillis = System.currentTimeMillis() + FIVE_HOURS_MILLIS,
                    source = "Invidious($baseUrl)"
                )
            }.sortedWith(
                compareByDescending<ResolvedAudioFormat> {
                    InnerTubeClient.formatPriority(it.itag, it.mimeType)
                }.thenByDescending { it.bitrate }
            ).firstOrNull()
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
            okHttpClient.newCall(req).execute().use { resp ->
                resp.code in 200..299 || resp.code == 416
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun markInstanceFailure(baseUrl: String) {
        instanceFailureCounts.compute(baseUrl) { _, old -> (old ?: 0) + 1 }
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val FIVE_HOURS_MILLIS = 5L * 60L * 60L * 1000L
        private const val NEWPIPE_TIMEOUT_MS = 6_000L
        private const val MAX_PARALLEL_INSTANCE_PROBES = 3
    }
}
