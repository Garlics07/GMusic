package com.gmusic.app.playback.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.media3.common.Player
import com.gmusic.app.data.stream.StreamResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Reagisce ai cambi di rete (Wi‑Fi ⇄ 4G/5G, uscita da gallerie): scarta connessioni e URL legati
 * al vecchio IP e, se dopo pochi secondi la riproduzione è ancora ferma, la riavvia dalla stessa posizione.
 * Va creato e usato sul thread principale ([scope] = Main).
 */
class PlaybackNetworkMonitor(
    context: Context,
    private val scope: CoroutineScope,
    private val player: Player,
    private val okHttpClient: OkHttpClient,
    private val streamResolver: StreamResolver
) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var lastNetwork: Network? = null
    private var wasLost = false
    private var recoveryJob: Job? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val previous = lastNetwork
            lastNetwork = network
            if (previous == null && !wasLost) return // callback iniziale
            if (previous == network && !wasLost) return
            wasLost = false
            scope.launch { onNetworkChanged() }
        }

        override fun onLost(network: Network) {
            if (network == lastNetwork) wasLost = true
        }
    }

    fun start() {
        try {
            connectivityManager.registerDefaultNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w(TAG, "Monitor rete non disponibile: ${e.message}")
        }
    }

    fun release() {
        recoveryJob?.cancel()
        try {
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
    }

    private fun onNetworkChanged() {
        recoveryJob?.cancel()
        recoveryJob = scope.launch {
            Log.i(TAG, "Cambio rete rilevato: invalido URL e connessioni")
            withContext(Dispatchers.IO) {
                okHttpClient.connectionPool.evictAll()
                runCatching { streamResolver.invalidateAll() }
            }
            delay(RECOVERY_DELAY_MS)
            val stuck = player.mediaItemCount > 0 && player.playWhenReady &&
                (player.playbackState == Player.STATE_BUFFERING ||
                    player.playbackState == Player.STATE_IDLE ||
                    player.playerError != null)
            if (stuck) {
                Log.w(TAG, "Riproduzione ferma dopo cambio rete: riavvio dalla posizione corrente")
                val pos = player.currentPosition.coerceAtLeast(0L)
                player.seekTo(player.currentMediaItemIndex, pos)
                player.prepare()
                player.play()
            }
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val RECOVERY_DELAY_MS = 3_000L
    }
}
