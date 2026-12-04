package com.gmusic.app.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.CopyOnWriteArraySet
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Monitora la connettività di rete e i cambi di interfaccia/IP (Wi-Fi <-> 4G/5G, cambi cella)
 * tramite [ConnectivityManager.registerDefaultNetworkCallback].
 */
@Singleton
class NetworkChangeMonitor @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val stateLock = Any()

    private val _isOnline = MutableStateFlow(queryActiveNetworkOnline())
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private var hasSeenInitialNetwork = false
    private var hasSeenInitialLink = false
    private var lastNetworkHandle: Long? = null
    private var lastLinkFingerprint: String? = null
    private var debounceJob: Job? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val online = queryActiveNetworkOnline()
            _isOnline.value = online
            val handle = network.networkHandle
            val shouldNotify: Boolean
            synchronized(stateLock) {
                shouldNotify = hasSeenInitialNetwork && lastNetworkHandle != null && lastNetworkHandle != handle
                lastNetworkHandle = handle
                hasSeenInitialNetwork = true
            }
            if (shouldNotify) {
                Log.i(TAG, "Cambio rete attiva rilevato (handle=$handle)")
                scheduleNetworkChangeNotification()
            }
        }

        override fun onLost(network: Network) {
            val stillOnline = queryActiveNetworkOnline()
            _isOnline.value = stillOnline
            Log.d(TAG, "Rete persa (handle=${network.networkHandle}), online=$stillOnline")
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            _isOnline.value = hasInternet
        }

        override fun onLinkPropertiesChanged(
            network: Network,
            linkProperties: LinkProperties
        ) {
            val handle = network.networkHandle
            val addresses = linkProperties.linkAddresses
                .asSequence()
                .map { it.address }
                .filter { !it.isLinkLocalAddress && !it.isLoopbackAddress }
                .mapNotNull { addr ->
                    // Prefer IPv4 for fingerprint stability; avoid churn from temporary IPv6 rotation on LTE
                    if (addr is java.net.Inet4Address) addr.hostAddress else null
                }
                .sorted()
                .joinToString(",")
            val fingerprint = "${linkProperties.interfaceName.orEmpty()}|$addresses"

            val shouldNotify: Boolean
            synchronized(stateLock) {
                shouldNotify = hasSeenInitialLink && (
                    lastLinkFingerprint != fingerprint ||
                        (lastNetworkHandle != null && lastNetworkHandle != handle)
                    )
                lastLinkFingerprint = fingerprint
                lastNetworkHandle = handle
                hasSeenInitialLink = true
                hasSeenInitialNetwork = true
            }
            if (shouldNotify) {
                Log.i(TAG, "Cambio proprietà link/IP rilevato: ${linkProperties.interfaceName}")
                scheduleNetworkChangeNotification()
            }
        }
    }

    init {
        try {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "Impossibile registrare NetworkCallback (SecurityException): ${e.message}")
        } catch (e: RuntimeException) {
            Log.w(TAG, "Impossibile registrare NetworkCallback (RuntimeException): ${e.message}")
        }
    }

    fun isCurrentlyOnline(): Boolean {
        val online = queryActiveNetworkOnline()
        _isOnline.value = online
        return online
    }

    suspend fun awaitOnline(timeoutMs: Long = 60_000L): Boolean {
        if (isCurrentlyOnline()) return true
        return withTimeoutOrNull(timeoutMs) {
            isOnline.first { it }
        } ?: isCurrentlyOnline()
    }

    fun addNetworkChangeListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeNetworkChangeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun queryActiveNetworkOnline(): Boolean {
        val cm = connectivityManager ?: return true
        return try {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            true
        }
    }

    private fun scheduleNetworkChangeNotification() {
        synchronized(stateLock) {
            debounceJob?.cancel()
            debounceJob = scope.launch {
                delay(DEBOUNCE_MS)
                for (listener in listeners) {
                    try {
                        listener()
                    } catch (e: Exception) {
                        Log.w(TAG, "Errore listener cambio rete: ${e.message}")
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val DEBOUNCE_MS = 500L
    }
}
