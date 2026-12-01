package com.gmusic.app.data.stream

/**
 * Sorgente unica di verità per gli User-Agent usati da InnerTube, NewPipe, StreamResolver,
 * ExoPlayer e DownloadManager in base al client dello stream YouTube.
 */
object StreamUserAgentProvider {
    const val USER_AGENT_IOS =
        "com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)"

    const val USER_AGENT_ANDROID_VR =
        "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

    const val USER_AGENT_ANDROID =
        "com.google.android.youtube/19.45.38 (Linux; U; Android 14) gzip"

    const val USER_AGENT_ANDROID_TESTSUITE =
        "com.google.android.youtube/1.9 (Linux; U; Android 14) gzip"

    const val USER_AGENT_WEB_FIREFOX =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:134.0) Gecko/20100101 Firefox/134.0"

    fun userAgentForStreamUrl(streamUrl: String): String = when {
        streamUrl.contains("c=IOS", ignoreCase = true) -> USER_AGENT_IOS
        streamUrl.contains("c=ANDROID_VR", ignoreCase = true) -> USER_AGENT_ANDROID_VR
        streamUrl.contains("c=ANDROID", ignoreCase = true) -> USER_AGENT_ANDROID
        else -> USER_AGENT_WEB_FIREFOX
    }
}
