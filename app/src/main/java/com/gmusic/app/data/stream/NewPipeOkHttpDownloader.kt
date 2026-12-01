package com.gmusic.app.data.stream

import com.gmusic.app.di.ResolutionHttpClient
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization

@Singleton
class NewPipeOkHttpDownloader @Inject constructor(
    @ResolutionHttpClient private val client: OkHttpClient
) : Downloader() {

    @Volatile
    private var initialized = false

    fun ensureInitialized() {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    NewPipe.init(this, Localization("it", "IT"), ContentCountry("IT"))
                    initialized = true
                }
            }
        }
    }

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val method = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val requestBody = if (dataToSend != null) {
            dataToSend.toRequestBody(null)
        } else if (method.equals("POST", ignoreCase = true)) {
            ByteArray(0).toRequestBody(null)
        } else {
            null
        }

        val okBuilder = okhttp3.Request.Builder()
            .url(url)
            .method(method, requestBody)
            .header("User-Agent", StreamUserAgentProvider.USER_AGENT_WEB_FIREFOX)

        for ((headerName, headerValueList) in headers) {
            okBuilder.removeHeader(headerName)
            for (headerValue in headerValueList) {
                okBuilder.addHeader(headerName, headerValue)
            }
        }

        client.newCall(okBuilder.build()).execute().use { okResponse ->
            if (okResponse.code == 429) {
                throw ReCaptchaException("reCAPTCHA Challenge requested", url)
            }
            val responseBodyString = okResponse.body?.string() ?: ""
            val latestUrl = okResponse.request.url.toString()
            return Response(
                okResponse.code,
                okResponse.message,
                okResponse.headers.toMultimap(),
                responseBodyString,
                latestUrl
            )
        }
    }
}
