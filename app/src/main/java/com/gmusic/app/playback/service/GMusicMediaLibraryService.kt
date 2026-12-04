package com.gmusic.app.playback.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.gmusic.app.MainActivity
import com.gmusic.app.data.local.SettingsDataStore
import com.gmusic.app.data.repository.MusicRepository
import com.gmusic.app.data.stream.StreamResolver
import com.gmusic.app.playback.auto.AndroidAutoBrowseTree
import com.gmusic.app.playback.auto.AutoArtworkCache
import com.gmusic.app.playback.auto.AutoMediaItemFactory
import com.gmusic.app.playback.auto.AutoSearchAndVoiceHandler
import com.gmusic.app.playback.cache.HistoryProtectedCacheEvictor
import com.gmusic.app.playback.cache.TrackPreCacheManager
import com.gmusic.app.playback.crossfade.CrossfadeController
import com.gmusic.app.playback.equalizer.GMusicEqualizerManager
import com.gmusic.app.playback.player.GMusicPlayerFactory
import com.gmusic.app.playback.player.PlayerEventCoordinator
import com.gmusic.app.playback.player.PlaybackNetworkMonitor
import com.gmusic.app.playback.queue.AutoplayController
import com.gmusic.app.playback.queue.QueueResolutionManager
import com.gmusic.app.playback.session.GMusicLibrarySessionCallback
import com.gmusic.app.playback.session.SessionControlsManager
import com.gmusic.app.playback.state.PlaybackStatePersistenceManager
import com.gmusic.app.widget.WidgetCommandActionCallback
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

@OptIn(UnstableApi::class)
@AndroidEntryPoint
class GMusicMediaLibraryService : MediaLibraryService() {

    @Inject lateinit var okHttpClient: OkHttpClient
    @Inject lateinit var simpleCache: SimpleCache
    @Inject lateinit var cacheEvictor: HistoryProtectedCacheEvictor
    @Inject lateinit var streamResolver: StreamResolver
    @Inject lateinit var musicRepository: MusicRepository
    @Inject lateinit var settingsDataStore: SettingsDataStore
    @Inject lateinit var equalizerManager: GMusicEqualizerManager
    @Inject lateinit var playbackEventBus: PlaybackEventBus

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var player: ExoPlayer
    private var mediaLibrarySession: MediaLibrarySession? = null
    private var crossfadeController: CrossfadeController? = null
    private var networkMonitor: PlaybackNetworkMonitor? = null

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

        val autoArtworkCache = AutoArtworkCache(okHttpClient)
        val queueResolutionManager = QueueResolutionManager(
            musicRepository = musicRepository,
            settingsDataStore = settingsDataStore,
            autoArtworkCache = autoArtworkCache
        )
        val autoplayController = AutoplayController(
            musicRepository = musicRepository,
            queueResolutionManager = queueResolutionManager,
            autoArtworkCache = autoArtworkCache
        )
        val playerFactory = GMusicPlayerFactory(
            context = this,
            okHttpClient = okHttpClient,
            simpleCache = simpleCache,
            streamResolver = streamResolver
        )
        player = playerFactory.create()

        preCacheManager = TrackPreCacheManager(
            serviceScope = serviceScope,
            okHttpClient = okHttpClient,
            simpleCache = simpleCache,
            streamResolver = streamResolver,
            cacheKeyFactory = playerFactory.cacheKeyFactory,
            cacheEvictor = cacheEvictor
        )
        persistenceManager = PlaybackStatePersistenceManager(
            serviceScope = serviceScope,
            settingsDataStore = settingsDataStore,
            queueResolutionManager = queueResolutionManager,
            autoArtworkCache = autoArtworkCache
        )
        sessionControlsManager = SessionControlsManager(
            context = this,
            player = player,
            serviceScope = serviceScope,
            musicRepository = musicRepository
        )
        val itemFactory = AutoMediaItemFactory(
            context = this,
            autoArtworkCache = autoArtworkCache,
            queueResolutionManager = queueResolutionManager
        )
        val browseTree = AndroidAutoBrowseTree(
            context = this,
            musicRepository = musicRepository,
            queueResolutionManager = queueResolutionManager,
            autoArtworkCache = autoArtworkCache,
            itemFactory = itemFactory
        )
        searchAndVoiceHandler = AutoSearchAndVoiceHandler(
            context = this,
            musicRepository = musicRepository,
            queueResolutionManager = queueResolutionManager,
            autoplayController = autoplayController,
            autoArtworkCache = autoArtworkCache,
            itemFactory = itemFactory
        )

        PlayerEventCoordinator(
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
            cacheEvictor = cacheEvictor
        ).attach()

        networkMonitor = PlaybackNetworkMonitor(
            context = this,
            scope = serviceScope,
            player = player,
            okHttpClient = okHttpClient,
            streamResolver = streamResolver
        ).also { it.start() }

        serviceScope.launch {
            persistenceManager.restoreSavedPlaybackStateIfNeeded(player) {
                sessionControlsManager.updateSessionCustomLayout()
            }
        }

        serviceScope.launch {
            settingsDataStore.settingsFlow.collect { settings ->
                currentCrossfadeSeconds = settings.crossfadeSeconds
                equalizerManager.applySettings(settings)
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
            Intent(this, MainActivity::class.java),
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
                    val result = searchAndVoiceHandler.resolveVoicePlayback(voiceRequest, player)
                    if (result.mediaItems.isNotEmpty()) {
                        player.setMediaItems(result.mediaItems, result.startIndex, result.startPositionMs)
                        player.prepare()
                        player.play()
                    }
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaLibrarySession

    override fun onTaskRemoved(rootIntent: Intent?) {
        persistenceManager.persistImmediately(player)
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        persistenceManager.persistImmediately(player)
        try {
            unregisterReceiver(widgetCommandReceiver)
        } catch (_: Exception) {
        }
        crossfadeController?.release()
        networkMonitor?.release()
        preCacheManager.cancel()
        persistenceManager.release()
        sessionControlsManager.release()
        equalizerManager.releaseEffects()
        mediaLibrarySession?.run {
            player.release()
            release()
            mediaLibrarySession = null
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_TOGGLE_LIKE = SessionControlsManager.ACTION_TOGGLE_LIKE
        const val ACTION_TOGGLE_SHUFFLE = SessionControlsManager.ACTION_TOGGLE_SHUFFLE
        const val ACTION_CYCLE_REPEAT = SessionControlsManager.ACTION_CYCLE_REPEAT
    }
}
