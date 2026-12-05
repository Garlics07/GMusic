package com.gmusic.app.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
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
            if (connectivityManager?.activeNetwork != network) return
            _isOnline.value = isUsableNetwork(networkCapabilities)
        }

        override fun onLinkPropertiesChanged(
            network: Network,
            linkProperties: LinkProperties
        ) {
            val handle = network.networkHandle
            val nonLocal = linkProperties.linkAddresses
                .asSequence()
                .map { it.address }
                .filter { !it.isLinkLocalAddress && !it.isLoopbackAddress }
                .toList()
            val ipv4 = nonLocal.filterIsInstance<java.net.Inet4Address>()
            val selected = if (ipv4.isNotEmpty()) ipv4 else nonLocal
            val addresses = selected
                .mapNotNull { it.hostAddress }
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

    private fun isUsableNetwork(caps: NetworkCapabilities): Boolean {
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        ) {
            return false
        }
        return true
    }

    private fun queryActiveNetworkOnline(): Boolean {
        val cm = connectivityManager ?: return true
        return try {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            isUsableNetwork(caps)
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
