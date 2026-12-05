# GMusic v3.2.0 — Audit forense e piano di correzione (Android & Android Auto Best Practices)

> Versione target: `versionCode = 44`, `versionName = "3.2.0"`
> Obiettivo: ripristinare al 100% la riproduzione da Android Auto e in auto, eliminando i bug critici individuati dall'audit su Media3 `1.5.0`, ExoPlayer, DataSource, StreamResolver, Rete, Cache e Manifest/R8.

---

## 1. Cause radice individuate dall'audit (P0 — Bloccanti)

1. **`PriorityTaskManager` invertito (`GMusicPlayerFactory.kt`)**
   - `playbackCacheDataSourceFactory` configurava `setUpstreamPriorityTaskManager(priorityTaskManager)` con `C.PRIORITY_PLAYBACK` (`0`), ma `ExoPlayer.Builder` non registrava mai `setPriorityTaskManager(priorityTaskManager)`.
   - Appena `TrackPreCacheManager` registrava `C.PRIORITY_DOWNLOAD` (`-1000`), la riproduzione attiva lanciava `PriorityTooLowException(0, -1000)` e andava in errore.
   - **Fix**: registrare `.setPriorityTaskManager(priorityTaskManager)` su `ExoPlayer.Builder` e rimuovere `setUpstreamPriorityTaskManager` dal `CacheDataSource` di riproduzione (lasciando il gating solo sul pre-cache).

2. **`NET_CAPABILITY_VALIDATED` blocca il recovery su Android Auto / cambi rete (`NetworkChangeMonitor.kt`, `PlayerEventCoordinator.kt`)**
   - Su Android Auto wireless, Wi-Fi auto, VPN o handover LTE, `NET_CAPABILITY_VALIDATED` può essere `false` anche con traffico HTTPS funzionante, bloccando `onPlayerError` in attesa infinita su `isOnline.first { it }`.
   - Inoltre `onLinkPropertiesChanged` filtrava solo IPv4 (cieco su reti mobili IPv6-only) e `shouldResume` veniva catturato prima dell'attesa offline.
   - **Fix**: usare `NET_CAPABILITY_INTERNET` (+ `NET_CAPABILITY_NOT_SUSPENDED` API 28+, `!NET_CAPABILITY_CAPTIVE_PORTAL`), includere fallback IPv6 globale nel fingerprint, e riverificare `player.playWhenReady` prima di riprendere dopo un'attesa offline.

3. **`StreamResolver` bloccato in loop sul tier fallito + ordine tier subottimale (`StreamResolver.kt`, `InnerTubeStreamResolver.kt`)**
   - `NEWPIPE` era Tier 1 e `forceRefresh = true` riprovava sempre `previousTier` per primo senza degradarlo: su HTTP `403`/`410`, tutti i retry colpivano NewPipe senza mai scalare a InnerTube/Piped.
   - `InnerTubeStreamResolver` usciva su `ERROR`/`VIDEO_UNAVAILABLE` di `ANDROID_VR` senza provare `IOS`.
   - `ChainedStreamResolver.init` svuotava la cache URL ad ogni avvio con `highAudioQuality = false`.
   - `resolveWithNewPipe` non filtrava `DeliveryMethod.PROGRESSIVE_HTTP` (rischio `ParserException` su HLS/DASH).
   - **Fix**: `INNERTUBE` come Tier 1, `NEWPIPE` (solo `PROGRESSIVE_HTTP`) Tier 2, `PIPED_INVIDIOUS` Tier 3; su `forceRefresh = true` spostare `previousTier` in coda; fallback `ANDROID_VR` -> `IOS` in `InnerTubeStreamResolver`; correggere `init` su `highAudioQuality`.

4. **Android Auto: `STATE_ENDED` freeze, `CancellationException`, fallthrough `artist_`/`action_shuffle_` e `RequestMetadata.extras` (`GMusicLibrarySessionCallback.kt`, `TrackMediaItemMapper.kt`)**
   - `isRedundantActiveTrackSelection` bloccava il replay da `STATE_ENDED`, ignorava `startPositionMs == 0L`, e lanciava `CancellationException` interrompendo il completamento in `MediaSessionLegacyStub`.
   - `PREFIX_ARTIST` e `PREFIX_ACTION_SHUFFLE` vuoti ricadevano su `resolveTrackMetadata` tentando di riprodurre `"artist_..."` come videoId YouTube.
   - `TrackMediaItemMapper` leggeva solo `mediaMetadata.extras` ignorando `requestMetadata.extras` usato da Android Auto legacy.
   - `PREFIX_ARTIST` / `PREFIX_ACTION_SHUFFLE` mutavano globalmente `player.shuffleModeEnabled = true` dopo aver già mescolato la lista.
   - **Fix**: gestire `STATE_ENDED`/`STATE_IDLE` correttamente, mai lanciare `CancellationException` in `onSetMediaItems`, bloccare il fallthrough di prefissi non-brano, leggere anche `requestMetadata.extras`, non forzare `shuffleModeEnabled = true` su liste già pre-mescolate.

5. **Troncamento liste Android Auto e rischio `TransactionTooLargeException` (`AutoArtworkCache.kt`, `AutoArtworkContentProvider.kt`, `AndroidManifest.xml`, `AutoMediaItemFactory.kt`)**
   - Embeddare `artworkData` (`180x180`) in ogni `MediaItem` portava `MediaLibraryServiceLegacyStub` a decodificare bitmap `ARGB_8888` (~130 KB ciascuna), facendo troncare le liste da `truncateListBySize` (256 KB) a ~1-2 elementi e rischiando `TransactionTooLargeException` su `setQueue`.
   - **Fix (best practice Android Auto)**: esporre le copertine cachate tramite `AutoArtworkContentProvider` (`content://com.gmusic.app.artwork/...`, sola lettura confinata alla directory `auto_artwork_cache`) come `artworkUri` leggero (~80 byte in IPC) invece di allegare `artworkData` byte-array su ogni item di browse/coda.

6. **Manifest/R8 `PlatformSchedulerService`, Media3 `1.5.0` Notification & Lifecycle (`AndroidManifest.xml`, `proguard-rules.pro`, `GMusicMediaLibraryService.kt`, `SessionControlsManager.kt`)**
   - `PlatformScheduler$PlatformSchedulerService` mancava nel Manifest ed era offuscato da R8 (crash `JobScheduler` sui download offline).
   - `SessionControlsManager` usava `setCustomLayout` invece di `setMediaButtonPreferences` (richiesto da Media3 `1.5.0` per mostrare le azioni custom anche nella notifica) e mancava il check di coerenza `mediaId` dopo IO.
   - `onTaskRemoved` non verificava `playbackState` (`STATE_IDLE`/`STATE_ENDED`).
   - `restoreSavedPlaybackStateIfNeeded` in `onCreate` poteva gareggiare con `onSetMediaItems`/`onPlaybackResumption` e scatenare finti `recordTrackPlayed` / `reportPlayback` / pre-cache prima del Play dell'utente.

---

## 2. Altre correzioni ad alta priorità (P1/P2)

- **`PlayerStatePersistence.kt`**: leggere da `settingsDataStore.loadPlaybackState()` invece del campo legacy vuoto `settingsFlow.first().lastQueueJson`.
- **`GMusicRetentionCacheEvictor.kt`**: `setHistory24hKeys` in merge (senza `clear()` distruttivo in avvio); eviction di `PlaybackCache` e `QueueMemoryBuffer` in `PlayerEventCoordinator` su `ParserException` / `ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE`.
- **`GMusicApp.kt`**: non svuotare/dimezzare `QueueMemoryBuffer` su `TRIM_MEMORY_UI_HIDDEN` (quando l'utente passa ad Android Auto o un'altra app) e non forzare l'init di Coil in background.
- **`AutoSearchAndVoiceHandler.kt` & `AndroidAutoBrowseTree.kt`**:
  - Sincronizzare l'iterazione su `queueResolutionManager.knownTracks.values` (fix `ConcurrentModificationException`).
  - Correggere paginazione quando Android Auto passa `pageSize = Int.MAX_VALUE` (evitando troncamento silenzioso a 30 elementi) e `page.coerceAtLeast(0)`.
  - Evitare doppia chiamata di rete in `handleGetSearchResult` su risultato vuoto.
  - Restituire `LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)` invece di un item `dummy` invalido in `getItem`.
  - Non sovrascrivere `lastSearchTrackIds` su refresh background dei tab Home/Search.
- **`GMusicDownloadService.kt`**: usare `RefreshingStreamDataSource` anche nel `DownloadManager` per refresh automatico su 403/410 e preservare gli header HTTP.
- **`CrossfadeController.kt`**: applicare fade-in solo su `MEDIA_ITEM_TRANSITION_REASON_AUTO` (non su cold start/skip manuali) e fermare `fadeInJob` in pausa.

---

## 3. Piano di esecuzione e verifica
- [x] Audit forense multi-agente (Android Auto/Media3, ExoPlayer/R8, Rete/Cache/Stato)
- [x] Step 1 — Pipeline riproduzione, `PriorityTaskManager`, `NetworkChangeMonitor`, `StreamResolver`, `InnerTubeStreamResolver`, `PlayerEventCoordinator`
- [x] Step 2 — Android Auto: `AutoArtworkContentProvider`, `AutoArtworkCache`, `AutoMediaItemFactory`, `TrackMediaItemMapper`, `GMusicLibrarySessionCallback`, `AndroidAutoBrowseTree`, `AutoSearchAndVoiceHandler`
- [x] Step 3 — Service, Notification, `SessionControlsManager`, `PlaybackStatePersistenceManager`, `PlayerStatePersistence`, `GMusicRetentionCacheEvictor`, `GMusicDownloadService`, `GMusicApp`, `CrossfadeController`, Manifest & ProGuard
- [x] Step 4 — Versione `3.2.0` (`versionCode = 44`), build `assembleRelease`, verifica APK in root e `versioni/`
