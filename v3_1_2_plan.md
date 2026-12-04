# GMusic v3.1.2 — Riepilogo interventi e ottimizzazioni

> Versione: `versionCode = 43`, `versionName = "3.1.2"`

## 1. Fix errori di compilazione preesistenti
- **`InnerTubeBrowseParsers.kt`**: gestita nullabilità `flexColumns?.getOrNull(1)` nel parsing di artisti, album e playlist.
- **`LibraryRepository.kt` & `MusicRepository.kt`**:
  - Aggiunto `getLocalHistoryTrackIdsSince(sinceTimestamp)` per il caricamento della cronologia locale 24h in `GMusicMediaLibraryService`.
  - Gestito il ritorno nullable `List<PlaylistSummary>?` di `innerTubeClient.fetchAccountPlaylists()` in `createPlaylist`, `renamePlaylist` e `deletePlaylist`.
- **`StreamResolver.kt`**:
  - Corretto il tipo di ritorno `Unit` di `invalidateAllCachedUrls()`.
  - Risolta race condition cold-start su `highAudioQuality` (invalidazione automatica se il valore letto da DataStore differisce dal default).
  - Corretto il controllo di generazione `cacheGeneration` nel single-flight e rimosso `lastResolvedTier` prima del retry in `preResolve()` quando il probe fallisce.

## 2. Stabilità riproduzione in auto (`PlayerEventCoordinator`, `NetworkChangeMonitor`)
- **Recupero post-galleria > 45s (`PlayerEventCoordinator.kt`)**: dopo il timeout di attesa attiva (`45s`), invece di abbandonare il player in `STATE_IDLE`, il WakeLock viene rilasciato e la coroutine resta in attesa passiva del ritorno della connettività (`networkChangeMonitor.isOnline.first { it }`) per riprendere automaticamente dalla posizione salvata.
- **WakeLock e posizione (`PlayerEventCoordinator.kt`)**:
  - `RECOVERY_WAKE_LOCK_TIMEOUT_MS` esteso da `15s` a `60s` per coprire l'intera finestra di attesa rete + risoluzione URL.
  - Introdotto `pendingRecoveryPositions` per preservare la posizione di riproduzione tra tentativi consecutivi ed evitare ripartenze da `0:00`.
- **Rilevamento rete validata (`NetworkChangeMonitor.kt`)**:
  - Richiesto `NET_CAPABILITY_VALIDATED` oltre a `NET_CAPABILITY_INTERNET` in `queryActiveNetworkOnline()` e `onCapabilitiesChanged()` per evitare falsi "online" su reti captive o non instradate.
  - Fingerprint di `onLinkPropertiesChanged()` limitato a interfaccia + indirizzi IPv4 non link-local per evitare invalidazioni inutili causate dalla rotazione temporanea IPv6 su rete mobile.

## 3. Cache cronologia 24h e coda in memoria (`GMusicRetentionCacheEvictor`, `QueueMemoryBuffer`, `TrackPreCacheManager`)
- **Protezione cronologia 24h (`GMusicRetentionCacheEvictor.kt`, `LibraryRepository.kt`)**:
  - Aggiunto flag `historySeeded` per impedire che l'inizializzazione di `SimpleCache` all'avvio svuoti la cache oltre i `768 MB` prima che Room completi il seed della cronologia 24h.
  - Sostituito il set statico con `ConcurrentHashMap<String, Long>` (timestamp per brano) con scadenza automatica oltre le 24 ore (`pruneExpiredHistory`).
  - Aggiunto `clearHistory24hKeys()` collegato a `LibraryRepository.clearPlayHistory()`.
  - Corretto il controllo dei candidati in `evictCache()` verificando la permanenza in `leastRecentlyUsed` sotto `synchronized(lock)`.
- **Coda in RAM (`QueueMemoryBuffer.kt`)**:
  - Portato `MAX_BYTES` da `20 MB` a `24 MB` (`3 × 8 MB`) in modo che il pre-caricamento in RAM dei prossimi 3 brani non causi l'eviction del brano immediatamente successivo.
- **Pre-cache resiliente (`TrackPreCacheManager.kt`)**:
  - Collegato `RefreshingStreamDataSource` come upstream del `CacheDataSource` di pre-cache (refresh trasparente su HTTP `403`/`410` ed eviction span su `416`).
  - Reso thread-safe `writerRef` tramite `AtomicReference<CacheWriter?>`.
