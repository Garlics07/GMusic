package com.gmusic.app.data.innertube

import android.util.Log
import com.gmusic.app.data.network.awaitResponse
import com.gmusic.app.data.stream.StreamUserAgentProvider
import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.ArtistSummary
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.domain.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Request

data class UserAccountInfo(
    val name: String?,
    val photoUrl: String?
)

@Singleton
class InnerTubeAccountDataSource @Inject constructor(
    private val httpClient: InnerTubeHttpClient
) {
    /**
     * Restituisce `null` in caso di errore di rete/HTTP (così il chiamante non svuota il DB locale),
     * oppure una lista (eventualmente vuota) quando il server ha risposto correttamente.
     */
    suspend fun fetchAccountLikedTracks(): List<Track>? = withContext(Dispatchers.IO) {
        if (!httpClient.isLoggedIn()) return@withContext emptyList()
        val tracks = mutableListOf<Track>()
        var anySucceeded = false
        for (browseId in listOf("VLLM", "FEmusic_liked_videos")) {
            val payload = httpClient.buildWebRemixPayload {
                put("browseId", browseId)
            }
            val root = httpClient.executeWebRemixPost("browse", payload) ?: continue
            anySucceeded = true
            InnerTubeTrackParsers.collectMusicResponsiveListItems(root, tracks, onlyAudioSongs = false)
            if (tracks.isNotEmpty()) break
        }
        if (!anySucceeded) null else tracks.distinctBy { it.id }
    }

    suspend fun fetchAccountPlaylists(): List<PlaylistSummary>? = withContext(Dispatchers.IO) {
        if (!httpClient.isLoggedIn()) return@withContext emptyList()
        val playlists = mutableListOf<PlaylistSummary>()
        var anySucceeded = false
        for (browseId in listOf("FEmusic_liked_playlists", "FEmusic_library_landing")) {
            val payload = httpClient.buildWebRemixPayload {
                put("browseId", browseId)
            }
            val root = httpClient.executeWebRemixPost("browse", payload) ?: continue
            anySucceeded = true
            InnerTubeBrowseParsers.collectTwoRowItemPlaylists(root, playlists, isLocal = false)
            InnerTubeBrowseParsers.collectPlaylistItems(root, playlists, isLocal = false)
            if (playlists.isNotEmpty()) break
        }
        if (!anySucceeded) {
            null
        } else {
            playlists
                .filter { it.id != "VLLM" && it.id != "LM" && it.id != "VLSE" }
                .distinctBy { it.id }
        }
    }

    suspend fun fetchAccountHistoryTracks(): List<Track>? = withContext(Dispatchers.IO) {
        if (!httpClient.isLoggedIn()) return@withContext emptyList()
        val payload = httpClient.buildWebRemixPayload {
            put("browseId", "FEmusic_history")
        }
        val root = httpClient.executeWebRemixPost("browse", payload) ?: return@withContext null
        val tracks = mutableListOf<Track>()
        InnerTubeTrackParsers.collectMusicResponsiveListItems(root, tracks, onlyAudioSongs = false)
        InnerTubeTrackParsers.collectTwoRowItemTracks(root, tracks)
        tracks.distinctBy { it.id }
    }

    suspend fun fetchAccountSavedAlbums(): List<AlbumSummary>? = withContext(Dispatchers.IO) {
        if (!httpClient.isLoggedIn()) return@withContext emptyList()
        val albums = mutableListOf<AlbumSummary>()
        var anySucceeded = false
        for (browseId in listOf("FEmusic_liked_albums", "FEmusic_library_landing")) {
            val payload = httpClient.buildWebRemixPayload {
                put("browseId", browseId)
            }
            val root = httpClient.executeWebRemixPost("browse", payload) ?: continue
            anySucceeded = true
            InnerTubeBrowseParsers.collectTwoRowItemAlbums(root, albums)
            InnerTubeBrowseParsers.collectAlbumItems(root, albums)
            if (albums.isNotEmpty()) break
        }
        if (!anySucceeded) null else albums.distinctBy { it.id }
    }

    suspend fun fetchAccountSavedArtists(): List<ArtistSummary>? = withContext(Dispatchers.IO) {
        if (!httpClient.isLoggedIn()) return@withContext emptyList()
        val artists = mutableListOf<ArtistSummary>()
        var anySucceeded = false
        for (browseId in listOf(
            "FEmusic_library_corpus_artists",
            "FEmusic_subscribed_artists"
        )) {
            val payload = httpClient.buildWebRemixPayload {
                put("browseId", browseId)
            }
            val root = httpClient.executeWebRemixPost("browse", payload) ?: continue
            anySucceeded = true
            InnerTubeBrowseParsers.collectArtistItems(root, artists)
            InnerTubeBrowseParsers.collectTwoRowItemArtists(root, artists)
            if (artists.isNotEmpty()) break
        }
        if (!anySucceeded) null else artists.distinctBy { it.id }
    }

    suspend fun fetchAccountInfo(): UserAccountInfo = withContext(Dispatchers.IO) {
        if (!httpClient.isLoggedIn()) return@withContext UserAccountInfo(null, null)
        val payload = httpClient.buildWebRemixPayload {}
        val root = httpClient.executeWebRemixPost("account/account_menu", payload)
        if (root != null) {
            val photo = InnerTubeBrowseParsers.findAccountPhotoUrl(root)
            val name = InnerTubeBrowseParsers.findAccountName(root)
            return@withContext UserAccountInfo(name, photo)
        }
        UserAccountInfo(null, null)
    }

    suspend fun syncArtistSubscription(artistId: String, subscribe: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            if (!httpClient.isLoggedIn() || !artistId.startsWith("UC")) return@withContext false
            val endpoint = if (subscribe) "subscription/subscribe" else "subscription/unsubscribe"
            val payload = httpClient.buildWebRemixPayload {
                put("channelIds", JsonArray(listOf(JsonPrimitive(artistId))))
            }
            httpClient.executeWebRemixPost(endpoint, payload) != null
        }

    @Throws(PermanentAuthException::class)
    suspend fun syncLikeStatus(videoId: String, liked: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!httpClient.isLoggedIn()) return@withContext false
        val endpoint = if (liked) "like/like" else "like/removelike"
        val payload = httpClient.buildWebRemixPayload {
            putJsonObject("target") {
                put("videoId", videoId)
            }
        }
        val result = httpClient.executeWebRemixPostDetailed(endpoint, payload)
        if (result.isPermanentClientError) {
            throw PermanentAuthException(
                result.statusCode,
                "InnerTube $endpoint permanent HTTP ${result.statusCode}"
            )
        }
        result.body != null
    }

    suspend fun createRemotePlaylist(title: String): String? = withContext(Dispatchers.IO) {
        if (!httpClient.isLoggedIn()) return@withContext null
        val payload = httpClient.buildWebRemixPayload {
            put("title", title)
            put("privacyStatus", "PRIVATE")
        }
        val resp = httpClient.executeWebRemixPost("playlist/create", payload) ?: return@withContext null
        (resp["playlistId"] as? JsonPrimitive)?.contentOrNull
    }

    suspend fun renameRemotePlaylist(remotePlaylistId: String, newTitle: String): Boolean =
        withContext(Dispatchers.IO) {
            if (!httpClient.isLoggedIn()) return@withContext false
            val cleanId = remotePlaylistId.removePrefix("VL")
            val payload = httpClient.buildWebRemixPayload {
                put("playlistId", cleanId)
                put(
                    "actions",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("action", "ACTION_SET_PLAYLIST_NAME")
                                put("playlistName", newTitle)
                            }
                        )
                    )
                )
            }
            httpClient.executeWebRemixPost("browse/edit_playlist", payload) != null
        }

    suspend fun deleteRemotePlaylist(remotePlaylistId: String): Boolean = withContext(Dispatchers.IO) {
        if (!httpClient.isLoggedIn()) return@withContext false
        val cleanId = remotePlaylistId.removePrefix("VL")
        val payload = httpClient.buildWebRemixPayload {
            put("playlistId", cleanId)
        }
        httpClient.executeWebRemixPost("playlist/delete", payload) != null
    }

    suspend fun addTrackToRemotePlaylist(remotePlaylistId: String, videoId: String): Boolean =
        withContext(Dispatchers.IO) {
            if (!httpClient.isLoggedIn()) return@withContext false
            val cleanId = remotePlaylistId.removePrefix("VL")
            val payload = httpClient.buildWebRemixPayload {
                put("playlistId", cleanId)
                put(
                    "actions",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("action", "ACTION_ADD_VIDEO")
                                put("addedVideoId", videoId)
                            }
                        )
                    )
                )
            }
            httpClient.executeWebRemixPost("browse/edit_playlist", payload) != null
        }

    suspend fun removeTrackFromRemotePlaylist(remotePlaylistId: String, videoId: String): Boolean =
        withContext(Dispatchers.IO) {
            if (!httpClient.isLoggedIn()) return@withContext false
            val cleanId = remotePlaylistId.removePrefix("VL")
            val payload = httpClient.buildWebRemixPayload {
                put("playlistId", cleanId)
                put(
                    "actions",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("action", "ACTION_REMOVE_VIDEO_BY_VIDEO_ID")
                                put("removedVideoId", videoId)
                            }
                        )
                    )
                )
            }
            httpClient.executeWebRemixPost("browse/edit_playlist", payload) != null
        }

    suspend fun reportPlayback(videoId: String): Boolean = withContext(Dispatchers.IO) {
        if (!httpClient.isLoggedIn()) return@withContext false
        try {
            val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
            val cpn = (1..16).map { chars.random() }.joinToString("")
            val signatureTimestamp = (System.currentTimeMillis() / 1000 / 86400).toInt() - 1
            val playerPayload = httpClient.buildWebRemixPayload {
                put("videoId", videoId)
                put("cpn", cpn)
                putJsonObject("playbackContext") {
                    putJsonObject("contentPlaybackContext") {
                        put("html5Preference", "HTML5_PREF_WANTS")
                        put("signatureTimestamp", signatureTimestamp)
                    }
                }
            }
            val resp = httpClient.executeWebRemixPost("player", playerPayload)
            val tracking = resp?.get("playbackTracking") as? JsonObject
            val playbackUrl = ((tracking?.get("videostatsPlaybackUrl") as? JsonObject)?.get("baseUrl") as? JsonPrimitive)?.contentOrNull
            val watchtimeUrl = ((tracking?.get("videostatsWatchtimeUrl") as? JsonObject)?.get("baseUrl") as? JsonPrimitive)?.contentOrNull

            val cookie = httpClient.authCredentialStore.getRawCookies().orEmpty()
            val authHeader = httpClient.authCredentialStore.buildSapisidHashHeader(InnerTubeHttpClient.ORIGIN_YTM)

            val targetPlayback = if (!playbackUrl.isNullOrBlank()) {
                val sep = if (playbackUrl.contains("?")) "&" else "?"
                if (playbackUrl.contains("cpn=")) playbackUrl else "$playbackUrl${sep}ver=2&c=WEB_REMIX&cpn=$cpn"
            } else {
                "https://s.youtube.com/api/stats/playback?docid=$videoId&ns=yt&el=detailpage&ver=2&c=WEB_REMIX&cpn=$cpn"
            }

            val targetWatchtime = if (!watchtimeUrl.isNullOrBlank()) {
                val sep = if (watchtimeUrl.contains("?")) "&" else "?"
                if (watchtimeUrl.contains("cpn=")) watchtimeUrl else "$watchtimeUrl${sep}ver=2&c=WEB_REMIX&cpn=$cpn&cmt=15.0&state=playing"
            } else {
                "https://s.youtube.com/api/stats/watchtime?docid=$videoId&ns=yt&el=detailpage&ver=2&c=WEB_REMIX&cpn=$cpn&cmt=15.0&state=playing"
            }

            var anySuccess = false
            for (target in listOf(targetPlayback, targetWatchtime)) {
                val reqBuilder = Request.Builder()
                    .url(target)
                    .header("User-Agent", StreamUserAgentProvider.USER_AGENT_WEB_FIREFOX)
                    .header("Origin", InnerTubeHttpClient.ORIGIN_YTM)
                    .header("Referer", "${InnerTubeHttpClient.ORIGIN_YTM}/")
                if (cookie.isNotBlank()) {
                    reqBuilder.header("Cookie", cookie)
                }
                if (!authHeader.isNullOrBlank()) {
                    reqBuilder.header("Authorization", authHeader)
                }
                httpClient.okHttpClient.newCall(reqBuilder.build()).awaitResponse().use { callResp ->
                    val code = callResp.code
                    Log.d(TAG, "reportPlayback ping HTTP $code per $target")
                    if (code in 200..299) {
                        anySuccess = true
                    }
                }
            }
            Log.i(TAG, "Cronologia YouTube Music sincronizzata per brano $videoId (success: $anySuccess)")
            anySuccess
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Impossibile sincronizzare ascolto su YouTube Music: ${e.message}")
            false
        }
    }

    companion object {
        private const val TAG = "GMusicAudio"
    }
}
