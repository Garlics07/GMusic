# GMusic v3.1.0 — Piano di Ottimizzazione Architetturale, Performance & Fix Android Auto

> **Stato:** Implementazione completata tramite subagenti paralleli e APK Release **v3.1.0** compilato con successo (`assembleRelease` + `lintVitalRelease`).
>
> **Vincoli garantiti:**
> - **Zero rimozione di funzioni esistenti** e **nessuna modifica visiva alle schermate Mobile** (l'interfaccia mobile rimane identica).
> - **Aggiornamento 100% compatibile**: preservazione integrale di database Room (preferiti, playlist locali, cronologia, download), login/cookie cifrati e impostazioni in `SettingsDataStore`.

---

## 🎯 Riepilogo degli Interventi v3.1.0 (`versionCode = 41`, `versionName = "3.1.0"`)

1. **Velocità di caricamento brani & fine dei blocchi/perdite in caricamento** (`StreamResolver`, `ResolvingDataSource`, `CacheDataSource`, `preCacheNextTracks`, `onPlayerError`).
2. **Qualità delle code correlate (Ricerca & Home)** e **Mix reali avviabili da Mobile e Android Auto**.
3. **Android Auto completo**: Home 100% a griglia, comandi vocali funzionanti, auto-riproduzione / ripresa alla connessione (`onPlaybackResumption` + `MediaButtonReceiver`).
4. **Best practice Android & Modularizzazione architetturale**: scomposizione dei file monolitici (`GMusicMediaLibraryService` 2.274 righe, `InnerTubeClient` 1.875 righe, `LibraryScreen` 1.507 righe, `PlayerComponents` 1.270 righe, `MusicRepository` 1.227 righe, `SettingsModalBottomSheet` 1.069 righe, `HomeScreen` 875 righe, `PlayerViewModel` 710 righe, `GMusicRoot` 695 righe) + ottimizzazioni Compose.
5. **Pulizia codice morto, risorse inutilizzate, dipendenze Gradle e traduzioni mancanti**.

---

## 1. Velocità di Caricamento Brani & Affidabilità Audio

### 🔍 Problemi Identificati
1. **`CacheDataSource` dentro `ResolvingDataSource` (`GMusicMediaLibraryService.kt:264-295`):**
   - Oggi `ResolvingDataSource` avvolge `CacheDataSource`: anche per brani **100% scaricati o in `SimpleCache`**, ExoPlayer esegue `runBlocking(Dispatchers.IO) { streamResolver.resolveStreamUrl(...) }` prima che `CacheDataSource` possa controllare il disco. Se la cache URL (5h) è scaduta o sei offline/in galleria, il brano fallisce anche se l'audio è già su disco!
2. **Blocco di `onSetMediaItems` su max 100 download HTTP di copertine (`GMusicMediaLibraryService.kt:638-670, 1478-1714`):**
   - `toMediaItemsWithArtwork` scarica e comprime fino a 100 copertine (`maxRequestsPerHost = 5` in OkHttp) **prima** di restituire i `MediaItem` a `ExoPlayer`. L'avvio audio resta bloccato per decine di secondi su reti lente.
   - Anche `restoreSavedPlaybackStateIfNeeded()` (`L200-234`) scarica sequenzialmente le copertine di tutta la coda all'avvio.
3. **`StreamResolver.kt` lento e senza `SingleFlight` (`L50-98, 167-296`):**
   - Nessuna deduplicazione per `videoId`: `preCacheNextTracks()` ed `ExoPlayer` possono risolvere lo stesso brano in parallelo eseguendo tutta la catena due volte.
   - `verifyStreamPlayable` (`L70, 81, 271-296`) aggiunge 1 RTT TLS+HTTP sincrono in foreground e usa `Range: bytes=131072-135167`, ricevendo **HTTP 416** (e scartando stream validi!) su brani brevi < 128 KB.
   - `resolveWithPipedOrInvidious` (`L167-269`) prova tutte le istanze **una alla volta in sequenza** senza `callTimeout` configurato su `OkHttpClient` (`AppModule.kt:50-54`, `NewPipeOkHttpDownloader.kt:23-27`).
   - Ordine probe autenticato (`InnerTubeClient.kt:63-76, 108-115`): prova `WEB_REMIX_AUTH` con `Origin: https://www.youtube.com` e firma `SAPISIDHASH` per `https://music.youtube.com` prima di `ANDROID_VR`, sprecando un round-trip quasi sempre inutile.
4. **`preCacheNextTracks` contende `SimpleCache` (`GMusicMediaLibraryService.kt:383-386, 2187-2246`):**
   - Scarica `8 MB` interi per 2 brani consecutivi e la cancellazione del `Job` non chiama `CacheWriter.cancel()` né chiude il `DataSource`, lasciando il vecchio download attivo sullo stesso file/span di `SimpleCache` quando l'utente cambia brano!
5. **Race condition su `onPlayerError` (`GMusicMediaLibraryService.kt:428-459`) & mancanza `WakeMode`:**
   - Se l'utente cambia brano mentre `forceRefresh = true` sta girando in background, `onPlayerError` forza `player.seekTo(...)` + `play()` interrompendo il nuovo brano scelto.
   - `forceRefresh = true` riparte dal Tier 1 (`NewPipe`) invece di saltare al tier successivo.
   - Manca `.setWakeMode(C.WAKE_MODE_NETWORK)` in `ExoPlayer.Builder` (`L302-306`).
   - `persistCurrentPlaybackState()` viene invocato senza debounce ad ogni `onTimelineChanged` (`L321`).

### 🛠️ Interventi Previsti
- **Inversione `CacheDataSource` fuori da `ResolvingDataSource`:** hit locale istantaneo (< 1 ms) per download e brani in `SimpleCache`, zero `runBlocking` per file già in cache.
- **`SingleFlight` (`ConcurrentHashMap<String, CompletableDeferred<String>>`)** in `ChainedStreamResolver` per condividere una sola risoluzione tra player e pre-caching.
- **Rimozione `verifyStreamPlayable` dal percorso foreground** (mantenuto solo opzionalmente in pre-resolve con fix HTTP 416 / range `bytes=0-1023`), passando invece a `onPlayerError` un hint `skipFailedTier` per saltare subito al fallback successivo.
- **`OkHttpClient` dedicato alla risoluzione** con timeout stretti (`connect = 5s`, `read = 8s`, `call = 10s`), timeout su `NewPipe` (`withTimeoutOrNull(6_000L)`), probing **parallelo** delle top 3 istanze Piped/Invidious e priorità a `ANDROID_VR` / `IOS` prima di `WEB_REMIX_AUTH` (correggendo anche l'header `Origin`).
- **Sblocco immediato di `onSetMediaItems` e `restoreSavedPlaybackStateIfNeeded`:** nessuna attesa di decine di copertine prima di avviare `ExoPlayer` (solo item correnti / `toMediaItemsFast`, arricchimento asincrono successivo).
- **`preCacheNextTracks` snello e cancellabile:** pre-risoluzione parallela dei prossimi 2 URL + pre-cache solo dei primi **512 KB – 1 MB** (avvio istantaneo in galleria) con `CacheWriter.cancel()` agganciato a `invokeOnCompletion`.
- **Fix `onPlayerError`:** controllo `player.currentMediaItem?.mediaId == videoId` prima di riavviare il playback + retry diretto sul tier successivo.
- **`DefaultLoadControl` ottimizzato + `C.WAKE_MODE_NETWORK`** in `ExoPlayer` + `StreamUserAgentProvider` unificato (correggendo anche il branch `c=ANDROID` mancante in `GMusicDownloadService.kt:93-100`).

---

## 2. Qualità Coda da Ricerca & Home + Mix Reali (Mobile & Android Auto)

### 🔍 Problemi Identificati
1. **Riproduzione da Home (`HomeScreen.kt:278-285, 333-348, 381`):**
   - `RecentGridCard` (`L281`) accoda `recentTracks` (la tua cronologia in ordine inverso!) invece di creare una coda correlata al brano scelto.
   - `HomeItemType.SONG` (`L333-339`) accoda `section.tracks` (o solo `listOf(targetTrack)` da 1 brano se `section.tracks` è vuoto) invece di generare una coda correlata al brano selezionato.
2. **Qualità delle code correlate (`InnerTubeClient.kt:545-556, 939-1047`, `MusicRepository.kt:501-533`):**
   - `fetchRelatedQueueForTrack` / `fetchAutoplayRadioAddition` chiamano solo la prima pagina di `RDAMVM$videoId` senza supporto continuazione e ripiegano sul debole `searchSongs("${artistName} brani")`.
   - `collectPlaylistPanelVideoRenderers` (`L939-1000`) non filtra `isAudiobookOrPodcast()` e taglia i co-artisti (`firstOrNull()`).
   - `collectTwoRowItemTracks` (`L1002-1047`) non filtra `"Singolo • "`, `"Song • "`, `"EP • "` né `isAudiobookOrPodcast()`, e lascia `durationSeconds = 0L` / `albumTitle = null`.
   - I brani restituiti da ricerca/radio non sono idratati con `isLiked` / `isDownloaded` da Room.
3. **Mix reali rotti o finti su Mobile e Android Auto (`InnerTubeClient.kt:448-496, 623-631, 1136-1201`, `MusicRepository.kt:651-680, 989-1027`, `HomeScreen.kt:340-348`, `GMusicMediaLibraryService.kt:1251-1261, 1878-1895`):**
   - `collectMixShelfItems()` cerca solo stringhe limitate (`"mix"`, `"fatto per te"`) e ignora `playNavigationEndpoint` sulle copertine, restituendo `tracks = emptyList()` e id fittizi. Quando mancanti, `MusicRepository` genera 6 mix sintetici (`mix_for_you_1..6`).
   - I Mix reali di YouTube Music usano ID radio/watch (`RDTMAK...`, `RDMM`, `RDAMPL...`, `RD...`), ma `fetchAlbumOrPlaylistBrowse()` li trasforma in `"VLRDTMAK..."` chiamando `browse` (che fallisce!), poi NewPipe fallisce, e infine `fetchAlbumOrPlaylistDetail()` esegue `searchSongs(fallbackTitle)` (cercando letteralmente `"Il mio Supermix"` come testo!).
   - In **`HomeScreen.kt:340-348`**, `HomeItemType.MIX` non carica nemmeno il Mix via rete se `item.tracks` è vuoto: ripiega su `section.tracks` o apre `AlbumScreen`, e lo marca erroneamente `isPlaylistContext = true`.
   - Su **Android Auto (`PREFIX_MIX`, `GMusicMediaLibraryService.kt:1251-1261`)**, se `containerTracksCache` è vuota o dopo riavvio servizio, tutti i Mix diventano `searchSongs("Mix Italia")`! E `onGetItem` (`L1463`) usa `substringAfter(":")` invece del prefisso `_`, restituendo `"Raccolta"`.

### 🛠️ Interventi Previsti
- **Riproduzione brano da Home con coda correlata:**
  - `RecentGridCard` (`HomeScreen.kt:281`), `HomeItemType.SONG` (`L333-339`) e "Riproduci" singolo (`L381` / `ArtistScreen` singolo) avviano `playTrackFromSeed(track)` (stessa pipeline veloce e correlata della ricerca: parte subito `track` e accoda la radio `RDAMVM<track.id>`, con `isPlaylistContext = false`).
  - Lo stesso vale su **Android Auto Home**: toccando un singolo brano in Home (`quickGridItems` recentTracks, `shelf_recent_carousel`, `HomeItemType.SONG` / scaffali consigliati) viene generata la coda correlata basata su quel brano (mantenendo invece la coda classifica sulle **Tendenze** come già concordato).
- **Miglioramento qualità radio/correlati (`QueueRadioRepository`):**
  - Supporto paginazione `continuation` su `youtubei/v1/next` in `fetchRadioTracks` prima di ricorrere al fallback.
  - Filtro rigoroso `isAudiobookOrPodcast()` in `collectPlaylistPanelVideoRenderers` e `collectTwoRowItemTracks`, parsing corretto di co-artisti e prefissi `"Singolo • "` / `"Song • "` / `"EP • "`.
  - Idratazione rapida da Room dei flag `isLiked` e `isDownloaded` sui brani di ricerca e coda radio.
- **Mix reali end-to-end (Mobile & Android Auto):**
  - Estrazione completa dei Mix reali da `FEmusic_home` (in una sola chiamata condivisa con Home, senza doppio `browse("FEmusic_home")`!) supportando `watchPlaylistEndpoint` / `watchEndpoint` / `browseEndpoint` sia su `navigationEndpoint` sia su `thumbnailOverlay`.
  - Nuovo routing in `InnerTube`: tutti gli ID `RD...` / `RDTMAK...` / `RDMM` / `RDAMPL...` vengono risolti tramite **`youtubei/v1/next` (`playlistId`)** anziché `browse("VLRD...")`.
  - Su **Mobile (`HomeScreen`)**: toccando un Mix viene chiamato un metodo dedicato `playMix(mixItem)` che avvia subito il primo brano (se presente) o risolve in background i brani reali del Mix tramite `playlistId` (`fetchAlbumOrPlaylistDetail` via `next`), senza ripiegare su `section.tracks` o su `AlbumScreen`.
  - Su **Android Auto (`PREFIX_MIX`)**: `onGetChildren(PREFIX_MIX)` risolve il Mix reale dal `playlistId` (usando la cache se calda, altrimenti chiamando `fetchAlbumOrPlaylistDetail` via `next`, mai `"Mix Italia"`!), e `onGetItem` gestisce correttamente `removePrefix(PREFIX_MIX)` + `albumTitleHints`.
  - Per utenti guest/senza mix sufficienti da `FEmusic_home`, i mix di completamento vengono generati da radio reali multi-seed (`fetchRadioTracks`) con `playlistId = "RDAMVM${seed.id}"` così restano sempre avviabili come Mix reali su entrambi i client.

---

## 3. Android Auto: Home Tutto a Griglia, Comandi Vocali & Auto-Avvio

### 🔍 Problemi Identificati
1. **Home mista Lista/Griglia (`GMusicMediaLibraryService.kt:1021, 1419, 1754-1938`, `TrackMediaItemMapper.kt:42`):**
   - `NODE_TAB_HOME` imposta `playableHint = CONTENT_STYLE_LIST_ITEM_HINT_VALUE` (1).
   - `TrackMediaItemMapper.toMediaItem` hardcoda `CONTENT_STYLE_PLAYABLE_HINT = CONTENT_STYLE_LIST_ITEM_HINT_VALUE` (1).
   - Risultato: Playlist, Album, Mix e Artisti compaiono a **griglia**, mentre i singoli brani nella stessa Home compaiono a **lista**.
2. **Comandi vocali Android Auto / Google Assistant difettosi (`GMusicMediaLibraryService.kt:849-898, 1284-1395, 1488-1539`, `AndroidManifest.xml:97`):**
   - Query vocale vuota (`"Ok Google, riproduci musica"`): `voiceQuery` diventa `null` -> tenta `resolveFullMediaItem` con `mediaId = ""` e va in errore.
   - `searchSongs(voiceQuery)` intercetta tutto e ignora `MediaStore.EXTRA_MEDIA_FOCUS`, `EXTRA_MEDIA_ALBUM` e la combinazione `EXTRA_MEDIA_TITLE` + `EXTRA_MEDIA_ARTIST`.
   - `onSetMediaItems` scarica sincronamente fino a 50 copertine via HTTP prima di rispondere ad Assistant, causando timeout.
   - `onSearch` auto-riproduce indebitamente su `EXTRA_MEDIA_FOCUS != null`, `onGetSearchResult` restituisce `lastSearchResults` anche se cambia la query, e `onGetLibraryRoot` non espone `SEARCH_SUPPORTED = true`.
   - `<action android:name="android.media.action.MEDIA_PLAY_FROM_SEARCH" />` sul `<service>` nel Manifest non serve su Android moderno.
3. **Mancato auto-avvio / ripresa musica alla connessione dello smartphone ad Android Auto:**
   - Manca `onPlaybackResumption(...)` in `LibrarySessionCallback` (Media3 1.5.0 lancia `UnsupportedOperationException` quando AA o Bluetooth invia `PLAY` a player vuoto).
   - Manca `androidx.media3.session.MediaButtonReceiver` in `AndroidManifest.xml` per risvegliare il service su `MEDIA_BUTTON`.
   - `onGetLibraryRoot` ignora `params?.isRecent == true` (usato da AA per la card di ripresa rapida).
   - `restoreSavedPlaybackStateIfNeeded()` in `onCreate` impiega secondi a scaricare tutte le copertine in sequenza e forza `playWhenReady = false`.

### 🛠️ Interventi Previsti
- **Home 100% a Griglia su Android Auto:**
  - `NODE_TAB_HOME` con `playableHint = CONTENT_STYLE_GRID_ITEM_HINT_VALUE` (2) in `onGetChildren(NODE_ROOT)` e `onGetItem(NODE_TAB_HOME)`.
  - Parametro `playableHint: Int = CONTENT_STYLE_LIST_ITEM_HINT_VALUE` in `TrackMediaItemMapper.toMediaItem` e `toMediaItemsWithArtwork`, impostato a `CONTENT_STYLE_GRID_ITEM_HINT_VALUE` (2) per tutti i brani nella Home AA (`quickGridItems`, `shelf_recent_carousel`, `section.tracks`, `fallbackTracks`, `HomeItemType.SONG`), lasciando `LIST` dentro playlist/album/ricerca.
- **Comandi Vocali Android Auto affidabili:**
  - Parser dedicato per `MediaStore.EXTRA_MEDIA_FOCUS`:
    - `ARTIST`: avvia la discografia dell'artista (`isArtistPlayback = true`, `isPlaylistContext = true`).
    - `ALBUM` / `PLAYLIST`: cerca l'album/playlist corrispondente e avvia la riproduzione (`isPlaylistContext = true`).
    - `AUDIO` (o query generica): combina `EXTRA_MEDIA_TITLE` + `EXTRA_MEDIA_ARTIST`, cerca il brano e genera la coda dai correlati (`isPlaylistContext = false`).
    - Query vuota (`"Riproduci musica"`): riprende la coda salvata o avvia i brani Home/raccomandati senza mai creare un `MediaItem` vuoto.
  - Risposta immediata in `onSetMediaItems` con `toMediaItemsFast` (niente download di 50 copertine prima di avviare l'audio).
  - Fix contratto `onSearch` / `onGetSearchResult` (validazione query corrispondente, nessun side-effect di riproduzione in `onSearch`), aggiunta `SEARCH_SUPPORTED = true` in `onGetLibraryRoot`, pulizia `MEDIA_PLAY_FROM_SEARCH` dal `<service>` nel Manifest.
- **Auto-avvio / Ripresa alla connessione AA:**
  - Registrazione `androidx.media3.session.MediaButtonReceiver` in `AndroidManifest.xml`.
  - Implementazione `onPlaybackResumption(mediaSession, controller)` in `LibrarySessionCallback` che carica istantaneamente l'ultima coda salvata (o i brani recenti/Home se la coda salvata è vuota).
  - Supporto `params?.isRecent == true` in `onGetLibraryRoot` + `onGetChildren` per la card di ripresa rapida AA.
  - `restoreSavedPlaybackStateIfNeeded()` non-bloccante (zero download copertine in `onCreate`, nessuna sovrascrittura se `playWhenReady` è già attivo).

---

## 4. Architettura, Best Practice Android & Ottimizzazioni Performance

### A. Scomposizione dei File Monolitici (Best Practice SRP & Modularità)

1. **`playback/` (`GMusicMediaLibraryService.kt`: 2.274 righe → ~180 righe):**
   - `data/stream/StreamUserAgentProvider.kt` (UA condiviso unico).
   - `playback/player/GMusicPlayerFactory.kt` (`CacheDataSource` esterno + `ResolvingDataSource`, `DefaultLoadControl`, `WAKE_MODE_NETWORK`).
   - `playback/cache/TrackPreCacheManager.kt` (pre-resolve + `CacheWriter` cancellabile 512 KB–1 MB).
   - `playback/state/PlaybackStatePersistenceManager.kt` (ripristino fast + salvataggio debounced 500ms).
   - `playback/player/PlayerEventCoordinator.kt` (listener player, retry `onPlayerError` safe).
   - `playback/queue/QueueResolutionManager.kt` & `AutoplayController.kt` (coda correlata, voce, artista, autoplay).
   - `playback/auto/AutoMediaBrowser.kt`, `AutoArtworkCache.kt` (`LruCache` bounded), `AutoSearchAndVoiceHandler.kt`.
   - `playback/session/SessionControlsManager.kt` & `GMusicLibrarySessionCallback.kt`.

2. **`data/` (`InnerTubeClient.kt`: 1.875 righe & `MusicRepository.kt`: 1.227 righe):**
   - `data/innertube/`: `InnerTubeHttpClient`, `InnerTubeStreamResolver`, `InnerTubeTrackParsers`, `InnerTubeBrowseParsers`, `InnerTubeSearchDataSource`, `InnerTubeBrowseDataSource`, `InnerTubeAccountDataSource`.
   - `data/repository/`: `AccountSyncManager`, `LibraryRepository`, `HomeFeedRepository` (con cache TTL in memoria ed eliminazione doppio `FEmusic_home`), `SearchRepository`, `CatalogBrowseRepository` (scansione album artista in parallelo con `async`), `QueueRadioRepository`.
   - `MusicRepository` può restare temporaneamente come facade o essere sostituito progressivamente nei ViewModel.
   - Fix `LyricsRepository.kt` (`cachedAt` TTL di 7 giorni sui `hasLyrics = false` + nessun cache negativa su errori di rete).
   - Fix `GMusicDatabase.kt` & `LibraryRepository`: query unica JOIN per `observeLocalPlaylists()` (zero N+1 e reattività live su modifica tracce), `@Transaction` su `syncRemoteLibraryIfLoggedIn` (niente più lista artisti vuota durante la sync), **nessuna modifica distruttiva dello schema** (eventuale `Migration(3, 4)` solo con `CREATE INDEX IF NOT EXISTS` su `tracks`, `play_history`, `playlist_tracks`, `saved_albums`, `saved_artists` + pulizia righe `stream_url_cache` scadute).

3. **`ui/` (Mantenendo il layout UI invariato al 100%):**
   - **`PlayerViewModel.kt` (710 righe → ~220 righe) & Compose Performance:**
     - Separazione di `PlaybackProgressState(currentPositionMs, durationMs)` in un `StateFlow` dedicato dal `PlayerUiState`: elimina la ricomposizione ogni **300ms** dell'intera gerarchia `GMusicRoot` → `SharedTransitionLayout` → `FullScreenPlayerSheet`!
     - `PlayerControllerBridge.kt`, `PlayerStatePersistence.kt`, `ArtworkPaletteExtractor.kt` (con `inSampleSize` su `BitmapFactory`).
     - Fix `SyncedLyricsSheetContent` (`derivedStateOf` su `State<Long>` funzionante).
     - `GMusicRoot.kt` (695 righe) → `TopLevelDestination.kt`, `GMusicNavHost.kt` (con `saveState = true` / `restoreState = true` tra tab Home/Cerca/Libreria così i tab non si ricaricano da zero ad ogni cambio), `GMusicNavigationChrome.kt`.
     - `LibraryScreen.kt` (1.507 righe) → 1 file per schermata (`LibraryScreen`, `LibraryPlaylistsScreen`, `LibraryArtistsScreen`, `LibraryAlbumsScreen`, `LikedSongsScreen`, `DownloadedSongsScreen`, `PlaylistDetailScreen`, `HistoryScreen`, `LibraryComponents`), fix `PlaylistDetailScreen` `remember(localTracks)` e cancellazione `Job` in `LibraryViewModel`/`AlbumScreen`/`ArtistScreen`.
     - `PlayerComponents.kt` (1.270 righe) → `MiniPlayerBar`, `FullScreenPlayerSheet`, `PlayerPortraitLayout`, `PlayerLandscapeLayout`, `QueueBottomSheetContent` (key senza indice per animazioni corrette), `SyncedLyricsSheetContent`, `PlayerControlComponents`.
     - `HomeScreen.kt` (875 righe) → `HomeScreen`, `HomeQuickAccessHeader`, `HomeShelfSection`, `ShimmerShelfSkeleton` (pre-allocazione `Shape`/`Brush`).
     - `SettingsModalBottomSheet.kt` (1.069 righe) → `SettingsModalBottomSheet`, `SettingsMainSection`, `AudioQualitySection`, `EqualizerSection`, `CacheSection`, `AboutInfoSection` + `SettingsChangelogData` (data-driven con chiavi `LazyColumn`).

---

## 5. Rimozione Codice Morto, Risorse, Dipendenze & R8

### A. File Kotlin Morti da Eliminare (0 riferimenti attivi)
- `ui/explore/ExploreScreen.kt` + `ui/explore/ExploreViewModel.kt` (mantenendo `loadExploreItalyData()` e `MoodGenreChip` usati da Search e AA).
- `ui/settings/SettingsScreen.kt` + route morta `composable("settings")` in `GMusicRoot.kt`.

### B. Metodi, Proprietà, Costanti & Import Morti
- `core/designsystem/Color.kt`: 11 alias inutilizzati (`BrandGreenBright`, `DarkSurface`, `SpotifyGreen`, `DarkBackground`, ecc.; mantenuto `BrandGreen`).
- `core/designsystem/PlayerColorPalette.kt`: `extractSeedColor` inutilizzato.
- `ui/home/HomeViewModel.kt` & `HomeScreen.kt`: `SpotifyFilterChip`, `selectFilter`, `topDominantColor`, `observeTopRecentCoverPalette()`, `extractDominantTintColor()` (lavoro rete+Bitmap+Palette completamente inutile!), parametri `onOpenAccount`/`onOpenWebLogin` non usati.
- `ui/settings/SettingsViewModel.kt` & `SettingsDataStore.kt`: `setAppLanguage`, `setAdaptivePlayerColor` (`adaptiveColorEnabled`), `EqualizerPreset.labelIt`.
- `ui/settings/SettingsModalBottomSheet.kt`: `rememberModalBottomSheetState` inutilizzato.
- `ui/player/PlayerComponents.kt`: `accentColor` e `cardBgColor` inutilizzati in `MiniPlayerBar`.
- `ui/search/SearchScreen.kt` & `SearchViewModel.kt`: `isSearchFocused`, `exploreNewReleases`, `recentSearches` / `clearHistory` (inutilizzati in UI).
- `ui/auth/WebLoginScreen.kt`: `latestCookies` inutilizzato.
- `ui/library/LibraryViewModel.kt` / `MusicRepository.kt` / `GMusicDatabase.kt`: `reorderPlaylistTracks`, `replacePlaylistTrackOrder`, `GroupByArtistWithCover`, `Quadruple`, `hasPlayHistoryForTrack`.
- `data/innertube/InnerTubeClient.kt`: `fetchAccountAvatarUrl`.
- `data/auth/YtMusicSyncWorker.kt`: `enqueueCreatePlaylistSync` e azioni mai schedulate `ACTION_RENAME_PLAYLIST`, `ACTION_DELETE_PLAYLIST`, `ACTION_ADD_TRACK`.
- `GMusicMediaLibraryService.kt`: `PREFIX_ACTION_PLAY_ALL` mai emesso.
- Rimozione di tutti gli import inutilizzati segnalati nei vari file.

### C. Risorse, Stringhe & Dipendenze Gradle/R8
- **Drawable & XML morti:** `ic_aa_play.xml`, `splash_background.xml`, `splash_logo_with_text.png`, `Theme.GMusic.Splash` in `themes.xml`, `gmusic_green` in `colors.xml`.
- **Stringhe (`values`, `values-it`, `values-es`, `values-fr`):**
  - **Fix traduzioni mancanti in ES e FR** per 8 chiavi usate attivamente in UI (`action_delete`, `player_play`, `player_pause`, `player_skip_next`, `player_skip_previous`, `action_more_options`, `library_delete_playlist_confirm_message`, `search_no_results`).
  - Rimozione delle **42 chiavi stringa** verificate come non più referenziate in alcun file.
  - Aggiornamento changelog **v3.1.0** in tutte e 4 le lingue.
- **Gradle (`app/build.gradle.kts`, `libs.versions.toml`):**
  - Rimozione dipendenze inutilizzate: `androidx-media3-ui`, `androidx-media3-exoplayer-workmanager`, `androidx-hilt-work` + `androidx-hilt-compiler`, `androidx-compose-ui-tooling-preview` + `ui-tooling`, `androidx-appcompat` (dopo rimozione `setAppLanguage`).
  - Rimozione `vectorDrawables { useSupportLibrary = true }` (ridondante con `minSdk = 26`).
  - **ProGuard/R8 (`app/proguard-rules.pro`):** restringimento keep rule `Companion` / `serializer` da `com.gmusic.app.**` a `com.gmusic.app.domain.model.**` (riduzione dimensione APK release mantenendo intatte le regole `newpipe`/`rhino`).

---

## ✅ Stato Implementazione & Build v3.1.0

- [x] **Step 1 — Pulizia codice morto, risorse, dipendenze e R8:** rimossi `ExploreScreen.kt`, `ExploreViewModel.kt`, `SettingsScreen.kt`, route morta `"settings"`, risorse inutilizzate (`ic_aa_play.xml`, `splash_background.xml`, `splash_logo_with_text.png`, `Theme.GMusic.Splash`, `gmusic_green`), 42 chiavi `strings.xml` inutilizzate, dipendenze Gradle non usate (`media3-ui`, `media3-exoplayer-workmanager`, `hilt-work`, `ui-tooling*`, `appcompat`), aggiunte 8 traduzioni mancanti in ES/FR e ristretta regola R8 `Companion`/`serializer` a `com.gmusic.app.domain.model.**`.
- [x] **Step 2 — Split & ottimizzazione Data/Network/DB:** `InnerTubeClient` e `MusicRepository` scomposti in moduli specializzati (`data/innertube/*`, `data/repository/*`), `ChainedStreamResolver` con `SingleFlight` + skip tier fallito + probing parallelo Piped/Invidious + `StreamUserAgentProvider` condiviso, `FEmusic_home` unificato con cache TTL 5 min, Mix reali (`RD*`/`RDTMAK*`) risolti via `youtubei/v1/next`, radio paginata con filtro podcast/audiolibri e idratazione flag Room, `LyricsRepository` con TTL 7 giorni, `GMusicDatabase` `version = 4` con `MIGRATION_3_4` (`CREATE INDEX IF NOT EXISTS` zero perdita dati) e query `observePlaylistsWithThumbnails()` unica.
- [x] **Step 3 — Split & ottimizzazione Playback Service & Android Auto:** `GMusicMediaLibraryService` scomposto in componenti dedicati (`GMusicPlayerFactory` con `CacheDataSource` esterno a `ResolvingDataSource` + `DefaultLoadControl` + `WAKE_MODE_NETWORK`, `TrackPreCacheManager` 768 KB cancellabile, `PlaybackStatePersistenceManager` non bloccante + debounce, `PlayerEventCoordinator`, `QueueResolutionManager`, `AutoplayController`, `AutoArtworkCache`, `AutoMediaItemFactory`, `AndroidAutoBrowseTree`, `AutoSearchAndVoiceHandler`, `SessionControlsManager`, `GMusicLibrarySessionCallback`), Home AA 100% a griglia, comandi vocali AA/Assistant completi, `onPlaybackResumption` + `MediaButtonReceiver` + `isRecent` root per auto-riproduzione su AA, `PREFIX_MIX` reale su AA.
- [x] **Step 4 — Split & ottimizzazione UI/Compose/ViewModel:** separato `PlaybackProgressState` (eliminata ricomposizione ogni 300ms), fix `SyncedLyricsSheetContent` `derivedStateOf`, `saveState`/`restoreState` nei tab `GMusicNavHost`, coda correlata per tap da Home (`RecentGridCard`/`HomeItemType.SONG`) e Mix reali (`playMix`), `PlaylistDetailScreen` reattivo e downsampling bitmap `ArtworkPaletteExtractor`, scomposizione modulare di `LibraryScreen`, `PlayerComponents`, `PlayerViewModel`, `HomeScreen`, `GMusicRoot` e `SettingsModalBottomSheet`.
- [x] **Step 5 — Versioning & Build Release:** `versionCode = 41`, `versionName = "3.1.0"`, changelog v3.1.0 IT/EN/ES/FR, `assembleRelease` e `lintVitalRelease` superati (`GMusic 3.1.0.apk` in root e in `versioni/GMusic 3.1.0.apk`).
