package com.gmusic.app.data.innertube

import com.gmusic.app.data.stream.StreamUserAgentProvider
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
     * Risolve lo stream audio tramite InnerTube (ANDROID_VR / IOS / WEB_REMIX / ANDROID_TESTSUITE).
     * Da loggato prova prima ANDROID_VR e IOS (URL diretti senza signatureCipher), poi WEB_REMIX_AUTH
     * con Origin allineato a https://music.youtube.com.
     */
    suspend fun resolveAudioStream(
        videoId: String,
        requireAuthenticated: Boolean = false
    ): ResolvedAudioFormat? = withContext(Dispatchers.IO) {
        val isLoggedIn = httpClient.authCredentialStore.hasValidCookie()
        if (requireAuthenticated && !isLoggedIn) {
            return@withContext null
        }

        val clientsToTry = if (isLoggedIn) {
            listOf(
                ClientProfile.ANDROID_VR,
                ClientProfile.IOS,
                ClientProfile.WEB_REMIX_AUTH,
                ClientProfile.ANDROID_TESTSUITE
            )
        } else {
            listOf(
                ClientProfile.ANDROID_VR,
                ClientProfile.IOS,
                ClientProfile.ANDROID_TESTSUITE
            )
        }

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
                            httpClient.authCredentialStore.getVisitorData()?.let { put("visitorData", it) }
                        }
                    }
                }

                val isAuthRequest = profile.sendAuth && isLoggedIn
                val origin = if (isAuthRequest) InnerTubeHttpClient.ORIGIN_YTM else InnerTubeHttpClient.ORIGIN_YT
                val endpointUrl = if (isAuthRequest) {
                    "https://music.youtube.com/youtubei/v1/player?prettyPrint=false"
                } else {
                    "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
                }

                val requestBuilder = Request.Builder()
                    .url(endpointUrl)
                    .header("User-Agent", profile.userAgent)
                    .header("X-YouTube-Client-Name", profile.clientIdHeader)
                    .header("X-YouTube-Client-Version", profile.clientVersion)
                    .header("Origin", origin)
                    .post(payload.toString().toRequestBody(InnerTubeHttpClient.JSON_MEDIA_TYPE))

                if (isAuthRequest) {
                    requestBuilder.header("Referer", "${InnerTubeHttpClient.ORIGIN_YTM}/")
                    requestBuilder.header("X-Goog-AuthUser", "0")
                    httpClient.authCredentialStore.getRawCookies()?.let { requestBuilder.header("Cookie", it) }
                    httpClient.authCredentialStore.buildSapisidHashHeader(InnerTubeHttpClient.ORIGIN_YTM)?.let {
                        requestBuilder.header("Authorization", it)
                    }
                }

                httpClient.okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val bodyStr = response.body?.string() ?: return@use
                    val root = httpClient.json.parseToJsonElement(bodyStr).jsonObject
                    val adaptiveFormats = root["streamingData"]
                        ?.jsonObject
                        ?.get("adaptiveFormats")
                        ?.jsonArray
                        ?: return@use

                    val audioCandidate = selectBestAudioFormat(
                        formats = adaptiveFormats,
                        sourceName = "InnerTube-${profile.clientName}"
                    )
                    if (audioCandidate != null) {
                        return@withContext audioCandidate
                    }
                }
            } catch (_: Exception) {
            }
        }
        null
    }

    private fun selectBestAudioFormat(
        formats: JsonArray,
        sourceName: String
    ): ResolvedAudioFormat? {
        val candidates = mutableListOf<ResolvedAudioFormat>()
        val defaultExpiry = System.currentTimeMillis() + FIVE_HOURS_MILLIS

        for (element in formats) {
            val obj = element.jsonObject
            val mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull ?: continue
            if (!mimeType.startsWith("audio/", ignoreCase = true)) continue

            val url = obj["url"]?.jsonPrimitive?.contentOrNull ?: continue
            val itag = obj["itag"]?.jsonPrimitive?.intOrNull ?: -1
            if (itag !in InnerTubeTrackParsers.ALLOWED_AUDIO_ITAGS && !mimeType.startsWith("audio/")) continue

            val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: 0
            val expireSec = Regex("[?&]expire=(\\d+)").find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
            val expiresAtMillis = if (expireSec != null) {
                (expireSec * 1000L) - 60_000L
            } else {
                defaultExpiry
            }

            candidates.add(
                ResolvedAudioFormat(
                    url = url,
                    itag = itag,
                    mimeType = mimeType,
                    bitrate = bitrate,
                    expiresAtMillis = expiresAtMillis,
                    source = sourceName
                )
            )
        }

        if (candidates.isEmpty()) return null

        return candidates.sortedWith(
            compareByDescending<ResolvedAudioFormat> {
                InnerTubeTrackParsers.formatPriority(it.itag, it.mimeType)
            }.thenByDescending { it.bitrate }
        ).firstOrNull()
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
        val deviceModel: String? = null,
        val sendAuth: Boolean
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
            deviceModel = "Quest 3",
            sendAuth = false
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
            deviceModel = "iPhone16,2",
            sendAuth = false
        ),
        ANDROID_TESTSUITE(
            clientName = "ANDROID_TESTSUITE",
            clientVersion = "1.9",
            clientIdHeader = "30",
            userAgent = StreamUserAgentProvider.USER_AGENT_ANDROID_TESTSUITE,
            androidSdkVersion = 34,
            osName = "Android",
            osVersion = "14",
            sendAuth = false
        ),
        WEB_REMIX_AUTH(
            clientName = InnerTubeHttpClient.WEB_REMIX_CLIENT_NAME,
            clientVersion = InnerTubeHttpClient.WEB_REMIX_CLIENT_VERSION,
            clientIdHeader = InnerTubeHttpClient.WEB_REMIX_CLIENT_ID,
            userAgent = StreamUserAgentProvider.USER_AGENT_WEB_FIREFOX,
            androidSdkVersion = null,
            sendAuth = true
        )
    }

    companion object {
        private const val FIVE_HOURS_MILLIS = 5L * 60L * 60L * 1000L
    }
}
