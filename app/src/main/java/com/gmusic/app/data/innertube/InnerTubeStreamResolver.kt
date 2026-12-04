package com.gmusic.app.data.innertube

import android.util.Log
import com.gmusic.app.data.network.awaitResponse
import com.gmusic.app.data.stream.StreamUserAgentProvider
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class ResolvedAudioFormat(
    val url: String,
    val itag: Int,
    val mimeType: String,
    val bitrate: Int,
    val expiresAtMillis: Long,
    val source: String
)

@Singleton
class InnerTubeStreamResolver @Inject constructor(
    private val httpClient: InnerTubeHttpClient
) {
    /**
     * Risolve lo stream audio tramite InnerTube (ANDROID_VR / IOS) restituendo URL diretti
     * senza signatureCipher, rispettando la preferenza `highAudioQuality`.
     */
    suspend fun resolveAudioStream(
        videoId: String,
        highAudioQuality: Boolean = true
    ): ResolvedAudioFormat? = withContext(Dispatchers.IO) {
        val clientsToTry = listOf(
            ClientProfile.ANDROID_VR,
            ClientProfile.IOS
        )

        for (profile in clientsToTry) {
            try {
                val (clientHl, clientGl) = httpClient.getClientLocale()
                val payload = buildJsonObject {
                    put("videoId", videoId)
                    put("racyCheckOk", true)
                    put("contentCheckOk", true)
                    putJsonObject("context") {
                        putJsonObject("client") {
                            put("clientName", profile.clientName)
                            put("clientVersion", profile.clientVersion)
                            put("hl", clientHl)
                            put("gl", clientGl)
                            if (profile.androidSdkVersion != null) {
                                put("androidSdkVersion", profile.androidSdkVersion)
                            }
                            if (profile.osName != null) put("osName", profile.osName)
                            if (profile.osVersion != null) put("osVersion", profile.osVersion)
                            if (profile.deviceMake != null) put("deviceMake", profile.deviceMake)
                            if (profile.deviceModel != null) put("deviceModel", profile.deviceModel)
                        }
                    }
                }

                val request = Request.Builder()
                    .url(PLAYER_ENDPOINT_URL)
                    .header("User-Agent", profile.userAgent)
                    .header("X-YouTube-Client-Name", profile.clientIdHeader)
                    .header("X-YouTube-Client-Version", profile.clientVersion)
                    .header("Origin", InnerTubeHttpClient.ORIGIN_YT)
                    .post(payload.toString().toRequestBody(InnerTubeHttpClient.JSON_MEDIA_TYPE))
                    .build()

                httpClient.okHttpClient.newCall(request).awaitResponse().use { response ->
                    if (!response.isSuccessful) return@use
                    val bodyStr = response.body?.string() ?: return@use
                    val root = httpClient.json.parseToJsonElement(bodyStr) as? JsonObject ?: return@use

                    val playabilityStatus = root["playabilityStatus"] as? JsonObject
                    val status = (playabilityStatus?.get("status") as? JsonPrimitive)?.contentOrNull
                    if (status != null && status != "OK") {
                        val reason = (playabilityStatus["reason"] as? JsonPrimitive)?.contentOrNull
                        Log.w(TAG, "InnerTube-${profile.clientName} playability=$status per $videoId: $reason")
                        if (status == "ERROR" || status == "VIDEO_UNAVAILABLE") {
                            return@withContext null
                        }
                        return@use
                    }

                    val adaptiveFormats = (root["streamingData"] as? JsonObject)
                        ?.get("adaptiveFormats") as? JsonArray
                        ?: return@use

                    val audioCandidate = selectBestAudioFormat(
                        formats = adaptiveFormats,
                        sourceName = "InnerTube-${profile.clientName}",
                        highAudioQuality = highAudioQuality
                    )
                    if (audioCandidate != null) {
                        return@withContext audioCandidate
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "InnerTube-${profile.clientName} errore per $videoId: ${e.message}")
            }
        }
        null
    }

    private data class AudioCandidate(
        val format: ResolvedAudioFormat,
        val isPreferredTrack: Boolean,
        val isAutoDubbed: Boolean,
        val isDrc: Boolean
    )

    private fun selectBestAudioFormat(
        formats: JsonArray,
        sourceName: String,
        highAudioQuality: Boolean
    ): ResolvedAudioFormat? {
        val candidates = mutableListOf<AudioCandidate>()
        val defaultExpiry = System.currentTimeMillis() + FIVE_HOURS_MILLIS

        for (element in formats) {
            val obj = element as? JsonObject ?: continue
            val mimeType = (obj["mimeType"] as? JsonPrimitive)?.contentOrNull ?: continue
            if (!mimeType.startsWith("audio/", ignoreCase = true)) continue

            val url = (obj["url"] as? JsonPrimitive)?.contentOrNull ?: continue
            val itag = (obj["itag"] as? JsonPrimitive)?.intOrNull ?: -1
            val bitrate = (obj["bitrate"] as? JsonPrimitive)?.intOrNull ?: 0

            val audioTrack = obj["audioTrack"] as? JsonObject
            val isAutoDubbed = (audioTrack?.get("isAutoDubbed") as? JsonPrimitive)?.booleanOrNull == true
            val audioIsDefault = (audioTrack?.get("audioIsDefault") as? JsonPrimitive)?.booleanOrNull
            val isDrc = (obj["isDrc"] as? JsonPrimitive)?.booleanOrNull == true
            val isPreferredTrack = (audioTrack == null || audioIsDefault == true) && !isAutoDubbed && !isDrc

            val expireSec = EXPIRE_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
            val expiresAtMillis = if (expireSec != null) {
                (expireSec * 1000L) - EXPIRY_SAFETY_MARGIN_MS
            } else {
                defaultExpiry
            }

            candidates.add(
                AudioCandidate(
                    format = ResolvedAudioFormat(
                        url = url,
                        itag = itag,
                        mimeType = mimeType,
                        bitrate = bitrate,
                        expiresAtMillis = expiresAtMillis,
                        source = sourceName
                    ),
                    isPreferredTrack = isPreferredTrack,
                    isAutoDubbed = isAutoDubbed,
                    isDrc = isDrc
                )
            )
        }

        if (candidates.isEmpty()) return null

        val pool = candidates.filter { it.isPreferredTrack }
            .ifEmpty { candidates.filter { !it.isAutoDubbed && !it.isDrc } }
            .ifEmpty { candidates.filter { !it.isAutoDubbed } }
            .ifEmpty { candidates }

        val comparator = if (highAudioQuality) {
            compareByDescending<AudioCandidate> {
                InnerTubeTrackParsers.formatPriority(it.format.itag, it.format.mimeType, highQuality = true)
            }.thenByDescending { it.format.bitrate }
        } else {
            compareByDescending<AudioCandidate> {
                InnerTubeTrackParsers.formatPriority(it.format.itag, it.format.mimeType, highQuality = false)
            }.thenBy { it.format.bitrate }
        }

        return pool.sortedWith(comparator).firstOrNull()?.format
    }

    private enum class ClientProfile(
        val clientName: String,
        val clientVersion: String,
        val clientIdHeader: String,
        val userAgent: String,
        val androidSdkVersion: Int?,
        val osName: String? = null,
        val osVersion: String? = null,
        val deviceMake: String? = null,
        val deviceModel: String? = null
    ) {
        ANDROID_VR(
            clientName = "ANDROID_VR",
            clientVersion = "1.62.27",
            clientIdHeader = "28",
            userAgent = StreamUserAgentProvider.USER_AGENT_ANDROID_VR,
            androidSdkVersion = 32,
            osName = "Android",
            osVersion = "12L",
            deviceMake = "Oculus",
            deviceModel = "Quest 3"
        ),
        IOS(
            clientName = "IOS",
            clientVersion = "20.03.02",
            clientIdHeader = "5",
            userAgent = StreamUserAgentProvider.USER_AGENT_IOS,
            androidSdkVersion = null,
            osName = "iPhone",
            osVersion = "18.2.1.22C161",
            deviceMake = "Apple",
            deviceModel = "iPhone16,2"
        )
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val PLAYER_ENDPOINT_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
        private const val FIVE_HOURS_MILLIS = 5L * 60L * 60L * 1000L
        private const val EXPIRY_SAFETY_MARGIN_MS = 10L * 60L * 1000L
        private val EXPIRE_REGEX = Regex("[?&]expire=(\\d+)")
    }
}
