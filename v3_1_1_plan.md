# GMusic v3.1.1 — Piano: stabilità riproduzione in auto, cronologia 24h in cache, coda pre-caricata

> Vincoli: nessuna funzione rimossa, UI invariata, DB/login/impostazioni compatibili (nessuna migrazione Room).

## 1. Problemi (audit su `playback/**`, `data/stream/**`, `di/AppModule.kt`)

| # | Causa | File |
|---|-------|------|
| A | Il client OkHttp del player usa `readTimeout = 25s`: con socket morti (cambio Wi‑Fi→4G, gallerie) la riproduzione resta ferma ~25s e poi riparte da sola. | `AppModule.kt`, `GMusicPlayerFactory.kt` |
| B | Gli URL googlevideo sono legati all'IP e restano in cache (memoria + Room) dopo un cambio rete → HTTP 403 a metà brano o al brano successivo. | `StreamResolver.kt` |
| C | `onPlayerError` ritenta UNA sola volta per brano; su errori di rete (assenza di campo) il secondo errore salta il brano. Nessun backoff. | `PlayerEventCoordinator.kt` |
| D | Nessun monitor di rete: al ritorno della connettività il player resta in BUFFERING/IDLE su connessioni vecchie. | (assente) |
| E | `DefaultLoadControl` 15s/50s e rebuffer 2s: buffer troppo corto per tratti con copertura scarsa. Retry di caricamento ExoPlayer = 3 (default). | `GMusicPlayerFactory.kt` |
| F | `LeastRecentlyUsedCacheEvictor` 512 MB: espelle anche i brani ascoltati nelle ultime ore; i brani riprodotti sono cache solo parziale (ExoPlayer legge solo ~50s avanti). | `AppModule.kt`, `TrackPreCacheManager.kt` |
| G | Pre-cache solo 768 KB di 2 brani: in galleria il brano successivo non è disponibile. | `TrackPreCacheManager.kt` |

## 2. Interventi

1. **Client HTTP del player dedicato** (`connect 8s`, `read 10s`, `retryOnConnectionFailure`, stesso pool/dispatcher del client base).
2. **`LoadErrorHandlingPolicy`** con 6 retry + `LoadControl` 30s/120s, `bufferForPlaybackAfterRebuffer = 4s`, `prioritizeTimeOverSizeThresholds`.
3. **`PlaybackNetworkMonitor`** (nuovo): su cambio/ritorno rete → `StreamResolver.invalidateAll()`, `connectionPool.evictAll()`, e se dopo 3s il player è ancora in BUFFERING/errore → `prepare()` alla stessa posizione.
4. **Retry intelligente in `PlayerEventCoordinator`**: errori di rete → fino a 5 tentativi con backoff (1,2,4,8s) mantenendo la posizione; refresh URL dal 2° tentativo e su HTTP 403/410; reset contatori al `STATE_READY`.
5. **Cronologia 24h in cache**: nuovo `HistoryProtectedCacheEvictor` (LRU che non espelle i brani con `play_history` ≥ now‑24h); limite cache 512 MB → 1 GB; `PlaybackCacheProtection` carica gli ID da Room all'avvio e li aggiorna ad ogni brano riprodotto. Il brano in corso viene scaricato per intero in background.
6. **Coda in memoria**: pre‑cache completa dei prossimi 3 brani della coda (+ head 1 MB del 4° e 5°), pre‑risoluzione URL dei prossimi 5. La coda resta persistita (già presente) e protetta dall'eviction.

## 3. Fuori scopo (non toccato)
UI, Android Auto browse tree, Room schema, login. Cache impostazioni: il pulsante "Svuota cache" continua a svuotare tutto (azione esplicita dell'utente).

## 4. Release
`versionCode = 42`, `versionName = "3.1.1"`, build `assembleRelease`, APK in root e in `versioni/`.

## Stato
- [x] Step 1 — HTTP/LoadControl/ErrorPolicy
- [x] Step 2 — Retry + monitor rete + invalidateAll
- [x] Step 3 — Evictor 24h + pre-cache coda
- [x] Step 4 — Versione, build
