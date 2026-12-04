package com.gmusic.app.data.innertube

import com.gmusic.app.domain.model.Track
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

object InnerTubeTrackParsers {

    val ALLOWED_AUDIO_ITAGS = setOf(251, 250, 249, 140, 139)

    private val YEAR_REGEX = Regex("\\d{4}")

    private val TYPE_PREFIX_TOKENS = setOf(
        "brano", "song", "singolo", "single", "ep", "album", "video"
    )

    private fun JsonElement?.asObj(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asArr(): JsonArray? = this as? JsonArray
    private fun JsonElement?.asPrim(): JsonPrimitive? = this as? JsonPrimitive

    fun isAudiobookOrPodcast(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.lowercase()
        return lower.contains("audiolibro") ||
            lower.contains("audiolibri") ||
            lower.contains("audiobook") ||
            lower.contains("audiobooks") ||
            lower.contains("podcast") ||
            lower.contains("capitolo ") ||
            lower.contains("chapter ") ||
            lower.contains("storie della buonanotte") ||
            lower.contains("favole") ||
            lower.contains("racconti audio")
    }

    fun formatPriority(itag: Int, mimeType: String, highQuality: Boolean = true): Int =
        if (highQuality) {
            when {
                itag == 251 -> 100
                itag == 250 -> 90
                itag == 140 -> 80
                itag == 249 -> 70
                itag == 139 -> 65
                mimeType.contains("opus", ignoreCase = true) -> 60
                mimeType.contains("mp4a", ignoreCase = true) -> 50
                else -> 10
            }
        } else {
            // Modalità risparmio dati: preferisce Opus/AAC a bitrate compatto (~48-70 kbps)
            when {
                itag == 250 -> 100
                itag == 249 -> 95
                itag == 139 -> 85
                itag == 140 -> 70
                itag == 251 -> 60
                mimeType.contains("opus", ignoreCase = true) -> 55
                mimeType.contains("mp4a", ignoreCase = true) -> 45
                else -> 10
            }
        }

    fun collectPlaylistPanelVideoRenderers(element: JsonElement, out: MutableList<Track>) {
        when (element) {
            is JsonObject -> {
                val renderer = element["playlistPanelVideoRenderer"].asObj()
                if (renderer != null) {
                    val videoType = extractMusicVideoType(renderer)
                    if (videoType != null &&
                        videoType != "MUSIC_VIDEO_TYPE_ATV" &&
                        videoType != "MUSIC_VIDEO_TYPE_PRIVATELY_OWNED_TRACK"
                    ) {
                        return
                    }
                    val videoId = renderer["videoId"].asPrim()?.contentOrNull ?: return
                    val title = renderer["title"].asObj()?.get("runs").asArr()
                        ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                        ?: return

                    val artistRuns = renderer["longBylineText"].asObj()?.get("runs").asArr()
                        ?: renderer["shortBylineText"].asObj()?.get("runs").asArr()

                    val (artistName, artistId, albumInfo) = parseBylineRuns(artistRuns)
                    if (isAudiobookOrPodcast(title) || isAudiobookOrPodcast(artistName)) {
                        return
                    }

                    val lengthText = renderer["lengthText"].asObj()?.get("runs").asArr()
                        ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                    val durationSec = lengthText?.let { parseDurationText(it) } ?: 0L
                    val thumb = renderer["thumbnail"].asObj()?.get("thumbnails").asArr()
                        ?.lastOrNull().asObj()?.get("url").asPrim()?.contentOrNull
                        ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

                    out.add(
                        Track(
                            id = videoId,
                            title = title,
                            artistName = artistName,
                            artistId = artistId,
                            albumTitle = albumInfo?.second,
                            albumId = albumInfo?.first,
                            thumbnailUrl = thumb,
                            durationSeconds = durationSec
                        )
                    )
                } else {
                    for ((_, child) in element) {
                        collectPlaylistPanelVideoRenderers(child, out)
                    }
                }
            }
            is JsonArray -> element.forEach { collectPlaylistPanelVideoRenderers(it, out) }
            else -> Unit
        }
    }

    fun collectTwoRowItemTracks(element: JsonElement, out: MutableList<Track>) {
        when (element) {
            is JsonObject -> {
                val renderer = element["musicTwoRowItemRenderer"].asObj()
                if (renderer != null) {
                    val videoType = extractMusicVideoType(renderer)
                    if (videoType == "MUSIC_VIDEO_TYPE_OMV" || videoType == "MUSIC_VIDEO_TYPE_UGC") {
                        return
                    }
                    val videoId = renderer["navigationEndpoint"].asObj()
                        ?.get("watchEndpoint").asObj()
                        ?.get("videoId").asPrim()?.contentOrNull
                    if (!videoId.isNullOrBlank()) {
                        val title = renderer["title"].asObj()?.get("runs").asArr()
                            ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                            ?: return
                        val subtitleRuns = renderer["subtitle"].asObj()?.get("runs").asArr()
                        val (artistName, artistId, albumInfo) = parseTwoRowSubtitle(subtitleRuns)
                        if (isAudiobookOrPodcast(title) || isAudiobookOrPodcast(artistName)) {
                            return
                        }
                        val thumb = renderer["thumbnailRenderer"].asObj()
                            ?.get("musicThumbnailRenderer").asObj()
                            ?.get("thumbnail").asObj()
                            ?.get("thumbnails").asArr()
                            ?.lastOrNull().asObj()?.get("url").asPrim()?.contentOrNull
                            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                        out.add(
                            Track(
                                id = videoId,
                                title = title,
                                artistName = artistName,
                                artistId = artistId,
                                albumTitle = albumInfo?.second,
                                albumId = albumInfo?.first,
                                thumbnailUrl = thumb
                            )
                        )
                    }
                } else {
                    for ((_, child) in element) {
                        collectTwoRowItemTracks(child, out)
                    }
                }
            }
            is JsonArray -> element.forEach { collectTwoRowItemTracks(it, out) }
            else -> Unit
        }
    }

    fun collectMusicResponsiveListItems(
        element: JsonElement,
        out: MutableList<Track>,
        onlyAudioSongs: Boolean = true
    ) {
        when (element) {
            is JsonObject -> {
                val renderer = element["musicResponsiveListItemRenderer"].asObj()
                if (renderer != null) {
                    parseTrackFromRenderer(renderer, onlyAudioSongs)?.let { out.add(it) }
                } else {
                    for ((_, child) in element) {
                        collectMusicResponsiveListItems(child, out, onlyAudioSongs)
                    }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    collectMusicResponsiveListItems(item, out, onlyAudioSongs)
                }
            }
            else -> Unit
        }
    }

    private fun parseTrackFromRenderer(renderer: JsonObject, onlyAudioSongs: Boolean): Track? {
        if (onlyAudioSongs) {
            val videoType = extractMusicVideoType(renderer)
            if (videoType == "MUSIC_VIDEO_TYPE_OMV" || videoType == "MUSIC_VIDEO_TYPE_UGC") {
                return null
            }
        }

        val videoId = renderer["playlistItemData"]
            .asObj()
            ?.get("videoId")
            .asPrim()
            ?.contentOrNull
            ?: findWatchVideoId(renderer)
            ?: return null

        val flexColumns = renderer["flexColumns"].asArr() ?: return null
        val title = flexColumns.getOrNull(0)
            .asObj()
            ?.get("musicResponsiveListItemFlexColumnRenderer")
            .asObj()
            ?.get("text")
            .asObj()
            ?.get("runs")
            .asArr()
            ?.firstOrNull()
            .asObj()
            ?.get("text")
            .asPrim()
            ?.contentOrNull
            ?: return null

        val allSecondaryRuns = mutableListOf<JsonObject>()
        for (i in 1 until flexColumns.size) {
            val colRuns = flexColumns.getOrNull(i)
                .asObj()
                ?.get("musicResponsiveListItemFlexColumnRenderer")
                .asObj()
                ?.get("text")
                .asObj()
                ?.get("runs")
                .asArr()
            colRuns?.forEach { rEl -> rEl.asObj()?.let { allSecondaryRuns.add(it) } }
        }

        val firstRunText = allSecondaryRuns.firstOrNull()?.get("text").asPrim()?.contentOrNull
        if (onlyAudioSongs && firstRunText != null && firstRunText.equals("Video", ignoreCase = true)) {
            return null
        }

        val meaningfulRuns = allSecondaryRuns.filter { rObj ->
            val txt = rObj["text"].asPrim()?.contentOrNull?.trim() ?: ""
            txt.isNotEmpty() &&
                txt != "•" &&
                !txt.equals("Brano", ignoreCase = true) &&
                !txt.equals("Song", ignoreCase = true)
        }

        var albumTitle: String? = null
        var albumId: String? = null
        meaningfulRuns.forEach { rObj ->
            val browseId = extractBrowseId(rObj)
            if (browseId != null && (browseId.startsWith("MPREb_") || browseId.startsWith("OLAK5uy_"))) {
                albumId = browseId
                albumTitle = rObj["text"].asPrim()?.contentOrNull
            }
        }

        val artistRunObj = meaningfulRuns.firstOrNull { rObj ->
            val browseId = extractBrowseId(rObj)
            browseId != null && (browseId.startsWith("UC") || browseId.startsWith("MPLAUC"))
        } ?: meaningfulRuns.firstOrNull { rObj ->
            val browseId = extractBrowseId(rObj)
            val txt = rObj["text"].asPrim()?.contentOrNull ?: ""
            browseId == null &&
                !txt.contains(":") &&
                !txt.endsWith("visualizzazioni", ignoreCase = true) &&
                !txt.endsWith("views", ignoreCase = true) &&
                !txt.endsWith("riproduzioni", ignoreCase = true)
        } ?: meaningfulRuns.firstOrNull()

        val artistName = (artistRunObj?.get("text").asPrim()?.contentOrNull ?: "Artista")
            .removeSuffix(" - Topic")
            .trim()

        val artistId = artistRunObj?.let { extractBrowseId(it)?.removePrefix("MPLA") }

        var durationSec = 0L
        meaningfulRuns.lastOrNull()?.get("text").asPrim()?.contentOrNull?.let { lastText ->
            if (lastText.contains(":")) {
                durationSec = parseDurationText(lastText)
            }
        }
        if (durationSec == 0L) {
            val fixedCols = renderer["fixedColumns"].asArr()
            val fixedText = fixedCols?.firstOrNull().asObj()
                ?.get("musicResponsiveListItemFixedColumnRenderer").asObj()
                ?.get("text").asObj()?.get("runs").asArr()
                ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
            if (fixedText != null && fixedText.contains(":")) {
                durationSec = parseDurationText(fixedText)
            }
        }

        val rawThumb = renderer["thumbnail"]
            .asObj()
            ?.get("musicThumbnailRenderer")
            .asObj()
            ?.get("thumbnail")
            .asObj()
            ?.get("thumbnails")
            .asArr()
            ?.lastOrNull()
            .asObj()
            ?.get("url")
            .asPrim()
            ?.contentOrNull
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

        if (isAudiobookOrPodcast(title) || isAudiobookOrPodcast(artistName)) {
            return null
        }

        return Track(
            id = videoId,
            title = title,
            artistName = artistName,
            artistId = artistId,
            albumTitle = albumTitle,
            albumId = albumId,
            thumbnailUrl = rawThumb,
            durationSeconds = durationSec
        )
    }

    /**
     * Estrae tutti i co-artisti (es. "Geolier & Lazza") prima del separatore " • "
     * e l'eventuale album dai runs della byline del pannello coda.
     */
    private fun parseBylineRuns(runs: JsonArray?): Triple<String, String?, Pair<String, String>?> {
        if (runs == null || runs.isEmpty()) return Triple("Artista", null, null)

        val artistBuilder = StringBuilder()
        var artistId: String? = null
        var albumPair: Pair<String, String>? = null
        var reachedSeparator = false

        for (rEl in runs) {
            val rObj = rEl.asObj() ?: continue
            val text = rObj["text"].asPrim()?.contentOrNull ?: continue
            val browseId = extractBrowseId(rObj)

            if (browseId != null && (browseId.startsWith("MPREb_") || browseId.startsWith("OLAK5uy_"))) {
                albumPair = browseId to text
            }

            if (text.contains("•") || text.contains("·")) {
                val beforeDot = text.substringBefore("•").substringBefore("·").trim()
                if (!reachedSeparator && beforeDot.isNotEmpty()) {
                    artistBuilder.append(beforeDot)
                }
                reachedSeparator = true
                continue
            }

            if (!reachedSeparator) {
                if (artistId == null && browseId != null && (browseId.startsWith("UC") || browseId.startsWith("MPLAUC"))) {
                    artistId = browseId.removePrefix("MPLA")
                }
                if (browseId == null || !browseId.startsWith("MPREb_")) {
                    artistBuilder.append(text)
                }
            }
        }

        val cleanArtist = artistBuilder.toString()
            .removeSuffix(" - Topic")
            .trim()
            .ifBlank {
                runs.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                    ?.removeSuffix(" - Topic")?.trim() ?: "Artista"
            }

        return Triple(cleanArtist, artistId, albumPair)
    }

    /**
     * Estrae artisti (preservando co-artisti) da `musicTwoRowItemRenderer.subtitle.runs`,
     * rimuovendo prefissi tipo "Singolo • ", "Song • ", "EP • ", "Brano • ".
     */
    private fun parseTwoRowSubtitle(runs: JsonArray?): Triple<String, String?, Pair<String, String>?> {
        if (runs == null || runs.isEmpty()) return Triple("Artista", null, null)

        var artistId: String? = null
        var albumPair: Pair<String, String>? = null
        val fullTextBuilder = StringBuilder()

        for (rEl in runs) {
            val rObj = rEl.asObj() ?: continue
            val text = rObj["text"].asPrim()?.contentOrNull ?: continue
            val browseId = extractBrowseId(rObj)
            if (artistId == null && browseId != null && (browseId.startsWith("UC") || browseId.startsWith("MPLAUC"))) {
                artistId = browseId.removePrefix("MPLA")
            }
            if (albumPair == null && browseId != null && (browseId.startsWith("MPREb_") || browseId.startsWith("OLAK5uy_"))) {
                albumPair = browseId to text
            }
            fullTextBuilder.append(text)
        }

        val parts = fullTextBuilder.toString()
            .split("•", "·")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .dropWhile { it.lowercase() in TYPE_PREFIX_TOKENS }
            .filterNot { part ->
                YEAR_REGEX.matches(part) ||
                    part.contains(":") ||
                    part.endsWith("visualizzazioni", ignoreCase = true) ||
                    part.endsWith("views", ignoreCase = true) ||
                    part.endsWith("plays", ignoreCase = true) ||
                    part.endsWith("riproduzioni", ignoreCase = true)
            }

        val cleanArtist = (parts.firstOrNull() ?: "Artista")
            .removeSuffix(" - Topic")
            .trim()
            .ifBlank { "Artista" }

        return Triple(cleanArtist, artistId, albumPair)
    }

    private fun extractBrowseId(runObj: JsonObject): String? =
        runObj["navigationEndpoint"].asObj()
            ?.get("browseEndpoint").asObj()
            ?.get("browseId").asPrim()?.contentOrNull

    private fun extractMusicVideoType(element: JsonElement): String? {
        when (element) {
            is JsonObject -> {
                element["musicVideoType"].asPrim()?.contentOrNull?.let { return it }
                for ((key, child) in element) {
                    if (key == "menu") continue
                    extractMusicVideoType(child)?.let { return it }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    extractMusicVideoType(item)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    private fun findWatchVideoId(element: JsonElement): String? {
        when (element) {
            is JsonObject -> {
                element["watchEndpoint"].asObj()?.get("videoId").asPrim()?.contentOrNull?.let { return it }
                for ((key, child) in element) {
                    if (key == "menu") continue
                    findWatchVideoId(child)?.let { return it }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    findWatchVideoId(item)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    private fun parseDurationText(text: String): Long {
        val parts = text.trim().split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60L + parts[1]
            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
            else -> 0L
        }
    }
}
