package com.gmusic.app.playback.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.PriorityTaskManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.gmusic.app.MainActivity
import com.gmusic.app.data.local.SettingsDataStore
import com.gmusic.app.data.network.NetworkChangeMonitor
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.data.stream.StreamResolver
import com.gmusic.app.di.DownloadCache
import com.gmusic.app.di.PlaybackCache
import com.gmusic.app.di.StreamingHttpClient
import com.gmusic.app.playback.auto.AndroidAutoBrowseTree
import com.gmusic.app.playback.auto.AutoArtworkCache
import com.gmusic.app.playback.auto.AutoMediaItemFactory
import com.gmusic.app.playback.auto.AutoSearchAndVoiceHandler
import com.gmusic.app.playback.cache.GMusicRetentionCacheEvictor
import com.gmusic.app.playback.cache.QueueMemoryBuffer
import com.gmusic.app.playback.cache.TrackPreCacheManager
import com.gmusic.app.playback.crossfade.CrossfadeController
import com.gmusic.app.playback.equalizer.GMusicEqualizerManager
import com.gmusic.app.playback.player.GMusicPlayerFactory
import com.gmusic.app.playback.player.PlayerEventCoordinator
import com.gmusic.app.playback.queue.AutoplayController
import com.gmusic.app.playback.queue.QueueResolutionManager
import com.gmusic.app.playback.session.GMusicLibrarySessionCallback
import com.gmusic.app.playback.session.SessionControlsManager
import com.gmusic.app.playback.state.PlaybackStatePersistenceManager
import com.gmusic.app.widget.WidgetCommandActionCallback
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

@OptIn(UnstableApi::class)
@AndroidEntryPoint
class GMusicMediaLibraryService : MediaLibraryService() {

    @Inject lateinit var okHttpClient: OkHttpClient
    @Inject @StreamingHttpClient lateinit var streamingHttpClient: OkHttpClient
    @Inject @PlaybackCache lateinit var playbackCache: SimpleCache
    @Inject @DownloadCache lateinit var downloadCache: SimpleCache
    @Inject lateinit var retentionEvictor: GMusicRetentionCacheEvictor
    @Inject lateinit var queueMemoryBuffer: QueueMemoryBuffer
    @Inject lateinit var priorityTaskManager: PriorityTaskManager
    @Inject lateinit var networkChangeMonitor: NetworkChangeMonitor
    @Inject lateinit var streamResolver: StreamResolver
    @Inject lateinit var musicRepository: MusicRepository
    @Inject lateinit var settingsDataStore: SettingsDataStore
    @Inject lateinit var equalizerManager: GMusicEqualizerManager
    @Inject lateinit var playbackEventBus: PlaybackEventBus

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var player: ExoPlayer
    private var mediaLibrarySession: MediaLibrarySession? = null
    private var crossfadeController: CrossfadeController? = null
    private var autoArtworkCache: AutoArtworkCache? = null
    private var playerEventCoordinator: PlayerEventCoordinator? = null
    private var networkChangeListener: (() -> Unit)? = null

    private lateinit var persistenceManager: PlaybackStatePersistenceManager
    private lateinit var preCacheManager: TrackPreCacheManager
    private lateinit var sessionControlsManager: SessionControlsManager
    private lateinit var searchAndVoiceHandler: AutoSearchAndVoiceHandler

    @Volatile private var currentCrossfadeSeconds: Int = 0

    private val widgetCommandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val cmd = intent?.getStringExtra(WidgetCommandActionCallback.EXTRA_WIDGET_COMMAND) ?: return
            sessionControlsManager.handleWidgetCommand(cmd)
        }
    }

    override fun onCreate() {
        super.onCreate()

        // Gracefully handle Android 12-15 background foreground-service restrictions without crashing
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                Log.w(TAG, "ForegroundServiceStartNotAllowedException intercettata in GMusicMediaLibraryService")
            }
        })

        val artworkCache = AutoArtworkCache(this, okHttpClient)
        autoArtworkCache = artworkCache

        val queueResolutionManager = QueueResolutionManager(
            musicRepository = musicRepository,
            settingsDataStore = settingsDataStore,
            autoArtworkCache = artworkCache
        )
        val autoplayController = AutoplayController(
            musicRepository = musicRepository,
            queueResolutionManager = queueResolutionManager,
            autoArtworkCache = artworkCache
        )
        val playerFactory = GMusicPlayerFactory(
            context = this,
            streamingHttpClient = streamingHttpClient,
            playbackCache = playbackCache,
            downloadCache = downloadCache,
            queueMemoryBuffer = queueMemoryBuffer,
            priorityTaskManager = priorityTaskManager,
            streamResolver = streamResolver
        )
        player = playerFactory.create()

        preCacheManager = TrackPreCacheManager(
            serviceScope = serviceScope,
            streamingHttpClient = streamingHttpClient,
            playbackCache = playbackCache,
            downloadCache = downloadCache,
            queueMemoryBuffer = queueMemoryBuffer,
            retentionEvictor = retentionEvictor,
            priorityTaskManager = priorityTaskManager,
            streamResolver = streamResolver,
            cacheKeyFactory = playerFactory.cacheKeyFactory
        )
        persistenceManager = PlaybackStatePersistenceManager(
            serviceScope = serviceScope,
            settingsDataStore = settingsDataStore,
            queueResolutionManager = queueResolutionManager,
            autoArtworkCache = artworkCache
        )
        sessionControlsManager = SessionControlsManager(
            context = this,
            player = player,
            serviceScope = serviceScope,
            musicRepository = musicRepository
        )
        val itemFactory = AutoMediaItemFactory(
            context = this,
            autoArtworkCache = artworkCache,
            queueResolutionManager = queueResolutionManager
        )
        val browseTree = AndroidAutoBrowseTree(
            context = this,
            musicRepository = musicRepository,
            queueResolutionManager = queueResolutionManager,
            autoArtworkCache = artworkCache,
            itemFactory = itemFactory
        )
        searchAndVoiceHandler = AutoSearchAndVoiceHandler(
            context = this,
            musicRepository = musicRepository,
            queueResolutionManager = queueResolutionManager,
            autoplayController = autoplayController,
            autoArtworkCache = artworkCache,
            itemFactory = itemFactory
        )

        playerEventCoordinator = PlayerEventCoordinator(
            context = this,
            player = player,
            serviceScope = serviceScope,
            musicRepository = musicRepository,
            streamResolver = streamResolver,
            equalizerManager = equalizerManager,
            playbackEventBus = playbackEventBus,
            sessionControlsManager = sessionControlsManager,
            persistenceManager = persistenceManager,
            preCacheManager = preCacheManager,
            queueResolutionManager = queueResolutionManager,
            autoplayController = autoplayController,
            retentionEvictor = retentionEvictor,
            networkChangeMonitor = networkChangeMonitor,
            playbackCache = playbackCache,
            queueMemoryBuffer = queueMemoryBuffer
        ).also { it.attach() }

        // Seed 24h local history protection into GMusicRetentionCacheEvictor
        serviceScope.launch(Dispatchers.IO) {
            try {
                val since = System.currentTimeMillis() - TWENTY_FOUR_HOURS_MS
                val historyIds = musicRepository.getLocalHistoryTrackIdsSince(since)
                retentionEvictor.setHistory24hKeys(historyIds.toSet())
                Log.d(TAG, "Cache 24h retention inizializzata con ${historyIds.size} brani locali")
            } catch (e: Exception) {
                Log.w(TAG, "Impossibile inizializzare chiavi cronologia 24h: ${e.message}")
            }
        }

        // On network/IP handover (Wi-Fi <-> 4G/5G or cell switch): drop stale sockets & IP-bound URLs
        val netListener: () -> Unit = {
            Log.i(TAG, "Cambio rete/IP: svuoto connectionPool streaming e invalido URL cache")
            runCatching { streamingHttpClient.connectionPool.evictAll() }
            serviceScope.launch(Dispatchers.IO) {
                runCatching { streamResolver.invalidateAllCachedUrls() }
            }
        }
        networkChangeListener = netListener
        networkChangeMonitor.addNetworkChangeListener(netListener)

        serviceScope.launch {
            persistenceManager.restoreSavedPlaybackStateIfNeeded(player) {
                sessionControlsManager.updateSessionCustomLayout()
            }
        }

        // Observe EQ + Crossfade only when relevant fields actually change
        serviceScope.launch {
            settingsDataStore.settingsFlow
                .distinctUntilChanged { old, new ->
                    old.crossfadeSeconds == new.crossfadeSeconds &&
                        old.eqEnabled == new.eqEnabled &&
                        old.eqPresetId == new.eqPresetId &&
                        old.eqBandsDb == new.eqBandsDb &&
                        old.bassBoostPercent == new.bassBoostPercent &&
                        old.virtualizerPercent == new.virtualizerPercent
                }
                .collect { settings ->
                    val crossfadeChanged = currentCrossfadeSeconds != settings.crossfadeSeconds
                    currentCrossfadeSeconds = settings.crossfadeSeconds
                    if (crossfadeChanged) {
                        crossfadeController?.onCrossfadeSettingChanged()
                    }
                    equalizerManager.applySettings(settings)
                }
        }

        // Observe queue pre-cache lookahead count (3 / 5 / 8)
        serviceScope.launch {
            settingsDataStore.settingsFlow
                .map { it.queuePreCacheCount }
                .distinctUntilChanged()
                .collect { count ->
                    preCacheManager.updatePreCacheCount(count, player)
                }
        }

        // Invalidate cached stream URLs when user toggles high audio quality
        serviceScope.launch {
            settingsDataStore.settingsFlow
                .map { it.highAudioQuality }
                .distinctUntilChanged()
                .drop(1)
                .collect { highQuality ->
                    Log.i(TAG, "Qualità audio cambiata (high=$highQuality): invalido cache URL stream")
                    withContext(Dispatchers.IO) {
                        runCatching { streamResolver.invalidateAllCachedUrls() }
                    }
                }
        }

        if (player.audioSessionId > 0) {
            equalizerManager.onAudioSessionIdChanged(player.audioSessionId)
        }
        crossfadeController = CrossfadeController(
            player = player,
            mainScope = serviceScope,
            crossfadeSecondsProvider = { currentCrossfadeSeconds }
        ).also { it.start() }

        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val sessionCallback = GMusicLibrarySessionCallback(
            context = this,
            player = player,
            serviceScope = serviceScope,
            musicRepository = musicRepository,
            sessionControlsManager = sessionControlsManager,
            browseTree = browseTree,
            searchAndVoiceHandler = searchAndVoiceHandler,
            queueResolutionManager = queueResolutionManager,
            autoplayController = autoplayController,
            itemFactory = itemFactory
        )
        mediaLibrarySession = MediaLibrarySession.Builder(this, player, sessionCallback)
            .setSessionActivity(sessionActivityPendingIntent)
            .build()
            .also { sessionControlsManager.attachSession(it) }

        ContextCompat.registerReceiver(
            this,
            widgetCommandReceiver,
            IntentFilter(WidgetCommandActionCallback.ACTION_WIDGET_MEDIA_COMMAND),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.let { incomingIntent ->
            searchAndVoiceHandler.parseVoiceIntent(incomingIntent)?.let { voiceRequest ->
                serviceScope.launch {
                    try {
                        val result = searchAndVoiceHandler.resolveVoicePlayback(voiceRequest, player)
                        if (result.mediaItems.isNotEmpty()) {
                            player.setMediaItems(result.mediaItems, result.startIndex, result.startPositionMs)
                            player.prepare()
                            player.play()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Errore gestione comando vocale in onStartCommand: ${e.message}", e)
                    }
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaLibrarySession

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                queueMemoryBuffer.clear()
                autoArtworkCache?.evictAll()
                Log.d(TAG, "onTrimMemory(level=$level): svuotati QueueMemoryBuffer e AutoArtworkCache")
            }
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> {
                queueMemoryBuffer.trimToHalf()
                autoArtworkCache?.trimToHalf()
                Log.d(TAG, "onTrimMemory(level=$level): dimezzati QueueMemoryBuffer e AutoArtworkCache")
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        persistenceManager.persistImmediately(player)
        val isPlaybackOngoing = player.playWhenReady &&
            player.mediaItemCount > 0 &&
            player.playbackState != Player.STATE_IDLE &&
            player.playbackState != Player.STATE_ENDED
        if (!isPlaybackOngoing) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        // Flush playback state synchronously before cancelling coroutine scopes
        persistenceManager.persistBlockingOnDestroy(player)
        networkChangeListener?.let { networkChangeMonitor.removeNetworkChangeListener(it) }
        networkChangeListener = null
        try {
            unregisterReceiver(widgetCommandReceiver)
        } catch (_: Exception) {
        }
        playerEventCoordinator?.release()
        playerEventCoordinator = null
        crossfadeController?.release()
        crossfadeController = null
        preCacheManager.cancel()
        persistenceManager.release()
        sessionControlsManager.release()
        equalizerManager.releaseEffects()
        autoArtworkCache?.evictAll()
        autoArtworkCache = null
        queueMemoryBuffer.clear()
        mediaLibrarySession?.run {
            player.release()
            release()
            mediaLibrarySession = null
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GMusicAudio"
        private const val TWENTY_FOUR_HOURS_MS = 24L * 60L * 60L * 1000L
        const val ACTION_TOGGLE_LIKE = SessionControlsManager.ACTION_TOGGLE_LIKE
        const val ACTION_TOGGLE_SHUFFLE = SessionControlsManager.ACTION_TOGGLE_SHUFFLE
        const val ACTION_CYCLE_REPEAT = SessionControlsManager.ACTION_CYCLE_REPEAT
    }
}
