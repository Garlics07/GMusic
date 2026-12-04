package com.gmusic.app.data.innertube

import android.util.Log
import com.gmusic.app.data.auth.AuthCredentialStore
import com.gmusic.app.data.network.awaitResponse
import com.gmusic.app.data.stream.StreamUserAgentProvider
import com.gmusic.app.di.ResolutionHttpClient
import java.io.IOException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class PermanentAuthException(
    val statusCode: Int,
    message: String
) : IOException(message)

@Singleton
class InnerTubeHttpClient @Inject constructor(
    @ResolutionHttpClient val okHttpClient: OkHttpClient,
    val authCredentialStore: AuthCredentialStore,
    val json: Json
) {
    data class DetailedResponse(
        val body: JsonObject?,
        val statusCode: Int,
        val isPermanentClientError: Boolean
    )

    fun isLoggedIn(): Boolean = authCredentialStore.hasValidCookie()

    fun getClientLocale(): Pair<String, String> {
        val locale = Locale.getDefault()
        val hl = locale.language.ifBlank { "en" }
        val gl = locale.country.ifBlank {
            when (hl.lowercase()) {
                "it" -> "IT"
                "es" -> "ES"
                "fr" -> "FR"
                else -> "US"
            }
        }
        return hl to gl
    }

    fun buildWebRemixPayload(builder: JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject {
            val (hl, gl) = getClientLocale()
            builder()
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", WEB_REMIX_CLIENT_NAME)
                    put("clientVersion", WEB_REMIX_CLIENT_VERSION)
                    put("hl", hl)
                    put("gl", gl)
                    authCredentialStore.getVisitorData()?.let { put("visitorData", it) }
                }
            }
        }

    suspend fun executeWebRemixPost(
        endpoint: String,
        payload: JsonObject,
        requireAuth: Boolean = true
    ): JsonObject? = executeWebRemixPostDetailed(endpoint, payload, requireAuth).body

    suspend fun executeWebRemixPostDetailed(
        endpoint: String,
        payload: JsonObject,
        requireAuth: Boolean = true
    ): DetailedResponse {
        return try {
            val (hl, gl) = getClientLocale()
            val reqBuilder = Request.Builder()
                .url("https://music.youtube.com/youtubei/v1/$endpoint?prettyPrint=false&hl=$hl&gl=$gl")
                .header("User-Agent", StreamUserAgentProvider.USER_AGENT_WEB_FIREFOX)
                .header("Accept-Language", "$hl-$gl,$hl;q=0.9,en;q=0.8")
                .header("X-YouTube-Client-Name", WEB_REMIX_CLIENT_ID)
                .header("X-YouTube-Client-Version", WEB_REMIX_CLIENT_VERSION)
                .header("Origin", ORIGIN_YTM)
                .header("Referer", "$ORIGIN_YTM/")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))

            authCredentialStore.getVisitorData()?.let {
                reqBuilder.header("X-Goog-Visitor-Id", it)
            }

            if (requireAuth && authCredentialStore.hasValidCookie()) {
                reqBuilder.header("X-Goog-AuthUser", "0")
                authCredentialStore.getRawCookies()?.let { reqBuilder.header("Cookie", it) }
                authCredentialStore.buildSapisidHashHeader(ORIGIN_YTM)?.let {
                    reqBuilder.header("Authorization", it)
                }
            }

            okHttpClient.newCall(reqBuilder.build()).awaitResponse().use { response ->
                val code = response.code
                if (!response.isSuccessful) {
                    Log.w(TAG, "InnerTube $endpoint HTTP $code")
                    val permanent = code == 401 || code == 403 || (code in 400..499 && code != 408 && code != 429)
                    return DetailedResponse(body = null, statusCode = code, isPermanentClientError = permanent)
                }
                val body = response.body?.string()
                    ?: return DetailedResponse(body = null, statusCode = code, isPermanentClientError = false)
                val parsed = json.parseToJsonElement(body) as? JsonObject
                DetailedResponse(
                    body = parsed,
                    statusCode = code,
                    isPermanentClientError = false
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube $endpoint error: ${e.message}")
            DetailedResponse(body = null, statusCode = -1, isPermanentClientError = false)
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
        const val ORIGIN_YTM = "https://music.youtube.com"
        const val ORIGIN_YT = "https://www.youtube.com"
        const val WEB_REMIX_CLIENT_NAME = "WEB_REMIX"
        const val WEB_REMIX_CLIENT_VERSION = "1.20260301.01.00"
        const val WEB_REMIX_CLIENT_ID = "67"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
