package com.gmusic.app.data.network

import java.io.IOException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import kotlin.coroutines.resumeWithException

/**
 * Sospende in modo cancellabile in attesa della risposta OkHttp,
 * annullando la chiamata di rete se la coroutine viene cancellata.
 */
suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation {
        try {
            cancel()
        } catch (_: Throwable) {
        }
    }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            if (continuation.isActive) {
                continuation.resume(response) { _, res, _ ->
                    res.close()
                }
            } else {
                response.close()
            }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (!continuation.isCancelled && continuation.isActive) {
                continuation.resumeWithException(e)
            }
        }
    })
}
