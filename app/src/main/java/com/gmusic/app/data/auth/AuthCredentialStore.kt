package com.gmusic.app.data.auth

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@Singleton
class AuthCredentialStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private data class AuthSnapshot(
        val rawCookies: String?,
        val sapisid: String?,
        val visitorData: String?
    )

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initLock = Any()

    @Volatile
    private var encryptedPrefs: SharedPreferences? = null

    @Volatile
    private var cachedSnapshot: AuthSnapshot? = null

    private val _isLoggedIn = MutableStateFlow(false)
    val isLoggedIn: StateFlow<Boolean> = _isLoggedIn.asStateFlow()

    init {
        ioScope.launch {
            ensureLoaded()
        }
    }

    private fun createEncryptedPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            ENCRYPTED_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun getOrInitPrefs(): SharedPreferences? {
        encryptedPrefs?.let { return it }
        return synchronized(initLock) {
            encryptedPrefs?.let { return it }
            // Rimuovi eventuali residui plaintext di versioni precedenti
            runCatching { context.deleteSharedPreferences(LEGACY_PLAINTEXT_PREFS_NAME) }
            val created = try {
                createEncryptedPrefs()
            } catch (e: Exception) {
                Log.w(TAG, "EncryptedSharedPreferences corrotto, ricreazione keystore: ${e.message}")
                runCatching { context.deleteSharedPreferences(ENCRYPTED_PREFS_NAME) }
                try {
                    createEncryptedPrefs()
                } catch (retryError: Exception) {
                    Log.e(TAG, "Impossibile inizializzare EncryptedSharedPreferences: ${retryError.message}")
                    null
                }
            }
            encryptedPrefs = created
            created
        }
    }

    private fun ensureLoaded(): AuthSnapshot {
        cachedSnapshot?.let { return it }
        return synchronized(initLock) {
            cachedSnapshot?.let { return it }
            val prefs = getOrInitPrefs()
            val rawCookies = prefs?.getString(KEY_COOKIES, null)?.takeIf { it.isNotBlank() }
            val visitorData = prefs?.getString(KEY_VISITOR_DATA, null)?.takeIf { it.isNotBlank() }
            val sapisid = rawCookies?.let { extractSapisid(it) }
            val loaded = AuthSnapshot(
                rawCookies = rawCookies,
                sapisid = sapisid,
                visitorData = visitorData
            )
            cachedSnapshot = loaded
            _isLoggedIn.value = sapisid != null
            loaded
        }
    }

    fun getRawCookies(): String? = ensureLoaded().rawCookies

    fun getVisitorData(): String? = ensureLoaded().visitorData

    fun saveCredentials(cookies: String, visitorData: String? = null) {
        val cleanCookies = cookies.trim().takeIf { it.isNotBlank() }
        val cleanVisitor = visitorData?.trim()?.takeIf { it.isNotBlank() }
        val sapisid = cleanCookies?.let { extractSapisid(it) }

        val updated = AuthSnapshot(
            rawCookies = cleanCookies,
            sapisid = sapisid,
            visitorData = cleanVisitor
        )
        cachedSnapshot = updated
        _isLoggedIn.value = sapisid != null

        ioScope.launch {
            synchronized(initLock) {
                val prefs = getOrInitPrefs() ?: return@synchronized
                prefs.edit().apply {
                    if (cleanCookies != null) {
                        putString(KEY_COOKIES, cleanCookies)
                    } else {
                        remove(KEY_COOKIES)
                    }
                    if (cleanVisitor != null) {
                        putString(KEY_VISITOR_DATA, cleanVisitor)
                    } else {
                        remove(KEY_VISITOR_DATA)
                    }
                }.apply()
            }
        }
    }

    fun clearCredentials() {
        cachedSnapshot = AuthSnapshot(rawCookies = null, sapisid = null, visitorData = null)
        _isLoggedIn.value = false

        ioScope.launch {
            synchronized(initLock) {
                getOrInitPrefs()?.edit()?.clear()?.apply()
            }
        }
    }

    fun hasValidCookie(): Boolean = ensureLoaded().sapisid != null

    private fun extractSapisid(rawCookie: String): String? {
        var secure3p: String? = null
        for (part in rawCookie.split(";")) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val key = part.substring(0, idx).trim()
            if (key == "SAPISID") {
                return part.substring(idx + 1).trim().takeIf { it.isNotEmpty() }
            } else if (key == "__Secure-3PAPISID" && secure3p == null) {
                secure3p = part.substring(idx + 1).trim().takeIf { it.isNotEmpty() }
            }
        }
        return secure3p
    }

    fun buildSapisidHashHeader(origin: String = "https://music.youtube.com"): String? {
        val sapisid = ensureLoaded().sapisid ?: return null
        val timestampSeconds = System.currentTimeMillis() / 1000L
        val input = "$timestampSeconds $sapisid $origin"
        val sha1 = MessageDigest.getInstance("SHA-1")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${timestampSeconds}_$sha1"
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val ENCRYPTED_PREFS_NAME = "gmusic_encrypted_auth"
        private const val LEGACY_PLAINTEXT_PREFS_NAME = "gmusic_auth_fallback"
        private const val KEY_COOKIES = "raw_cookies"
        private const val KEY_VISITOR_DATA = "visitor_data"
    }
}
