package com.gmusic.app.playback.player

/**
 * Resolves the appropriate HTTP User-Agent header for a resolved YouTube stream URL.
 */
internal object PlayerUserAgentHelper {

    private const val UA_IOS =
        "com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)"
    private const val UA_ANDROID_VR =
        "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val UA_ANDROID =
        "com.google.android.youtube/19.45.38 (Linux; U; Android 14) gzip"
    private const val UA_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:134.0) Gecko/20100101 Firefox/134.0"

    const val DEFAULT_USER_AGENT: String = UA_ANDROID_VR

    fun forStreamUrl(resolvedUrl: String): String = when {
        resolvedUrl.contains("c=IOS", ignoreCase = true) -> UA_IOS
        resolvedUrl.contains("c=ANDROID_VR", ignoreCase = true) -> UA_ANDROID_VR
        resolvedUrl.contains("c=ANDROID", ignoreCase = true) -> UA_ANDROID
        else -> UA_WEB
    }
}
