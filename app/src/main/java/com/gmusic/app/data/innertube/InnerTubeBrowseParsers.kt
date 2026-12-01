package com.gmusic.app.data.innertube

import com.gmusic.app.domain.model.AlbumSummary
import com.gmusic.app.domain.model.ArtistSummary
import com.gmusic.app.domain.model.HomeItemType
import com.gmusic.app.domain.model.HomeShelfItem
import com.gmusic.app.domain.model.PlaylistSummary
import com.gmusic.app.domain.model.Track
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

object InnerTubeBrowseParsers {

    private val MIX_SHELF_HEADER_KEYWORDS = listOf(
        "mix",
        "fatto per te",
        "mixed for you",
        "per te",
        "ascolta di nuovo",
        "scelte rapide",
        "supermix"
    )

    fun collectSearchSuggestions(element: JsonElement, out: MutableList<String>) {
        when (element) {
            is JsonObject -> {
                val suggestionRenderer = element["searchSuggestionRenderer"]?.jsonObject
                if (suggestionRenderer != null) {
                    val query = suggestionRenderer["navigationEndpoint"]
                        ?.jsonObject
                        ?.get("searchEndpoint")
                        ?.jsonObject
                        ?.get("query")
                        ?.jsonPrimitive
                        ?.contentOrNull
                    if (!query.isNullOrBlank()) {
                        out.add(query)
                    }
                } else {
                    for ((_, child) in element) {
                        collectSearchSuggestions(child, out)
                    }
                }
            }
            is JsonArray -> element.forEach { collectSearchSuggestions(it, out) }
            else -> Unit
        }
    }

    fun collectTwoRowItemAlbums(element: JsonElement, out: MutableList<AlbumSummary>) {
        when (element) {
            is JsonObject -> {
                val renderer = element["musicTwoRowItemRenderer"]?.jsonObject
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"]?.jsonObject
                        ?.get("browseEndpoint")?.jsonObject
                        ?.get("browseId")?.jsonPrimitive?.contentOrNull
                    if (browseId != null && (browseId.startsWith("MPREb_") || browseId.startsWith("OLAK5uy_"))) {
                        val title = renderer["title"]?.jsonObject?.get("runs")?.jsonArray
                            ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                            ?: return
                        val subtitleRuns = renderer["subtitle"]?.jsonObject?.get("runs")?.jsonArray
                        val artist = subtitleRuns?.lastOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                            ?: "Artista"
                        val thumb = extractTwoRowThumbnail(renderer)
                        out.add(
                            AlbumSummary(
                                id = browseId,
                                title = title,
                                artistName = artist,
                                thumbnailUrl = thumb
                            )
                        )
                    }
                } else {
                    for ((_, child) in element) {
                        collectTwoRowItemAlbums(child, out)
                    }
                }
            }
            is JsonArray -> element.forEach { collectTwoRowItemAlbums(it, out) }
            else -> Unit
        }
    }

    fun collectTwoRowItemPlaylists(
        element: JsonElement,
        out: MutableList<PlaylistSummary>,
        isLocal: Boolean
    ) {
        when (element) {
            is JsonObject -> {
                val renderer = element["musicTwoRowItemRenderer"]?.jsonObject
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"]?.jsonObject
                        ?.get("browseEndpoint")?.jsonObject
                        ?.get("browseId")?.jsonPrimitive?.contentOrNull
                    if (browseId != null && (browseId.startsWith("VL") || browseId.startsWith("RDCLAK"))) {
                        val title = renderer["title"]?.jsonObject?.get("runs")?.jsonArray
                            ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                            ?: return
                        val subtitle = renderer["subtitle"]?.jsonObject?.get("runs")?.jsonArray
                            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: "" }
                        val thumb = extractTwoRowThumbnail(renderer)
                        out.add(
                            PlaylistSummary(
                                id = browseId,
                                title = title,
                                author = subtitle ?: "YouTube Music",
                                trackCount = 0,
                                thumbnailUrls = if (thumb.isNotBlank()) listOf(thumb) else emptyList(),
                                isLocal = isLocal
                            )
                        )
                    }
                } else {
                    for ((_, child) in element) {
                        collectTwoRowItemPlaylists(child, out, isLocal)
                    }
                }
            }
            is JsonArray -> element.forEach { collectTwoRowItemPlaylists(it, out, isLocal) }
            else -> Unit
        }
    }

    fun collectMixShelfItems(element: JsonElement, out: MutableList<HomeShelfItem>) {
        when (element) {
            is JsonObject -> {
                val carousel = element["musicCarouselShelfRenderer"]?.jsonObject
                if (carousel != null) {
                    val headerTitle = carousel["header"]?.jsonObject
                        ?.get("musicCarouselShelfHeaderRenderer")?.jsonObject
                        ?.get("title")?.jsonObject?.get("runs")?.jsonArray
                        ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: "" }
                        ?: ""
                    val isMixShelf = MIX_SHELF_HEADER_KEYWORDS.any { kw ->
                        headerTitle.contains(kw, ignoreCase = true)
                    }

                    val contents = carousel["contents"]?.jsonArray
                    if (contents != null) {
                        for (item in contents) {
                            val renderer = item.jsonObject["musicTwoRowItemRenderer"]?.jsonObject ?: continue
                            val title = renderer["title"]?.jsonObject?.get("runs")?.jsonArray
                                ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                                ?: continue

                            val navEndpoint = renderer["navigationEndpoint"]?.jsonObject
                            val playOverlayEndpoint = renderer["thumbnailOverlay"]?.jsonObject
                                ?.get("musicItemThumbnailOverlayRenderer")?.jsonObject
                                ?.get("content")?.jsonObject
                                ?.get("musicPlayButtonRenderer")?.jsonObject
                                ?.get("playNavigationEndpoint")?.jsonObject

                            val (navPlaylistId, navSeedVideoId) = extractMixEndpointIds(navEndpoint)
                            val (overlayPlaylistId, overlaySeedVideoId) = extractMixEndpointIds(playOverlayEndpoint)

                            val rawPlaylistId = navPlaylistId ?: overlayPlaylistId
                            val seedVideoId = navSeedVideoId ?: overlaySeedVideoId

                            val looksLikeRealMixId = rawPlaylistId != null && isMixOrRadioPlaylistId(rawPlaylistId)
                            val looksLikeMixTitle = title.contains("mix", ignoreCase = true) ||
                                title.contains("supermix", ignoreCase = true) ||
                                title.contains("radio", ignoreCase = true)

                            if (!looksLikeRealMixId && !(isMixShelf && looksLikeMixTitle)) {
                                continue
                            }

                            val resolvedPlaylistId = when {
                                rawPlaylistId != null -> rawPlaylistId
                                !seedVideoId.isNullOrBlank() -> "RDAMVM$seedVideoId"
                                else -> continue
                            }

                            val subtitle = renderer["subtitle"]?.jsonObject?.get("runs")?.jsonArray
                                ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: "" }
                                ?.ifBlank { "YouTube Music" }
                                ?: "YouTube Music"

                            val thumb = extractTwoRowThumbnail(renderer)
                            val seedTrack = seedVideoId?.takeIf { it.isNotBlank() }?.let { vid ->
                                Track(
                                    id = vid,
                                    title = title,
                                    artistName = subtitle,
                                    thumbnailUrl = thumb.ifBlank { "https://i.ytimg.com/vi/$vid/hqdefault.jpg" }
                                )
                            }

                            out.add(
                                HomeShelfItem(
                                    id = resolvedPlaylistId,
                                    title = title,
                                    subtitle = subtitle,
                                    thumbnailUrl = thumb,
                                    type = HomeItemType.MIX,
                                    track = seedTrack
                                )
                            )
                        }
                    }
                } else {
                    for ((_, child) in element) {
                        collectMixShelfItems(child, out)
                    }
                }
            }
            is JsonArray -> element.forEach { collectMixShelfItems(it, out) }
            else -> Unit
        }
    }

    private fun extractMixEndpointIds(endpoint: JsonObject?): Pair<String?, String?> {
        if (endpoint == null) return null to null
        val watch = endpoint["watchEndpoint"]?.jsonObject
        val watchPlaylist = endpoint["watchPlaylistEndpoint"]?.jsonObject
        val browse = endpoint["browseEndpoint"]?.jsonObject

        val playlistId = watch?.get("playlistId")?.jsonPrimitive?.contentOrNull
            ?: watchPlaylist?.get("playlistId")?.jsonPrimitive?.contentOrNull
            ?: browse?.get("browseId")?.jsonPrimitive?.contentOrNull
        val videoId = watch?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: watchPlaylist?.get("videoId")?.jsonPrimitive?.contentOrNull
        return playlistId to videoId
    }

    private fun isMixOrRadioPlaylistId(id: String): Boolean {
        val clean = id.removePrefix("VL")
        return clean.startsWith("RDTMAK") ||
            clean.startsWith("RDMM") ||
            clean.startsWith("RDAMPL") ||
            clean.startsWith("RDAMVM") ||
            clean.startsWith("RDCLAK") ||
            clean.startsWith("RD") ||
            id.startsWith("VL")
    }

    fun collectTwoRowItemArtists(element: JsonElement, out: MutableList<ArtistSummary>) {
        when (element) {
            is JsonObject -> {
                val renderer = element["musicTwoRowItemRenderer"]?.jsonObject
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"]?.jsonObject
                        ?.get("browseEndpoint")?.jsonObject
                        ?.get("browseId")?.jsonPrimitive?.contentOrNull
                    if (browseId != null && (browseId.startsWith("UC") || browseId.startsWith("MPLAUC"))) {
                        val cleanId = browseId.removePrefix("MPLA")
                        val name = renderer["title"]?.jsonObject?.get("runs")?.jsonArray
                            ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                            ?: return
                        val sub = renderer["subtitle"]?.jsonObject?.get("runs")?.jsonArray
                            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: "" }
                        val thumb = extractTwoRowThumbnail(renderer)
                        out.add(
                            ArtistSummary(
                                id = cleanId,
                                name = name,
                                subscribersText = sub,
                                thumbnailUrl = thumb
                            )
                        )
                    }
                } else {
                    for ((_, child) in element) {
                        collectTwoRowItemArtists(child, out)
                    }
                }
            }
            is JsonArray -> element.forEach { collectTwoRowItemArtists(it, out) }
            else -> Unit
        }
    }

    fun collectArtistItems(element: JsonElement, out: MutableList<ArtistSummary>) {
        when (element) {
            is JsonObject -> {
                val renderer = element["musicResponsiveListItemRenderer"]?.jsonObject
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"]?.jsonObject
                        ?.get("browseEndpoint")?.jsonObject
                        ?.get("browseId")?.jsonPrimitive?.contentOrNull
                    if (browseId != null && (browseId.startsWith("UC") || browseId.startsWith("MPLAUC"))) {
                        val cleanId = browseId.removePrefix("MPLA")
                        val flexColumns = renderer["flexColumns"]?.jsonArray
                        val name = flexColumns?.getOrNull(0)?.jsonObject
                            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
                            ?.get("text")?.jsonObject?.get("runs")?.jsonArray
                            ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                            ?: return
                        val sub = flexColumns.getOrNull(1)?.jsonObject
                            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
                            ?.get("text")?.jsonObject?.get("runs")?.jsonArray
                            ?.lastOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                        val thumb = extractResponsiveThumbnail(renderer)
                        out.add(
                            ArtistSummary(
                                id = cleanId,
                                name = name,
                                subscribersText = sub,
                                thumbnailUrl = thumb
                            )
                        )
                    }
                } else {
                    for ((_, child) in element) {
                        collectArtistItems(child, out)
                    }
                }
            }
            is JsonArray -> element.forEach { collectArtistItems(it, out) }
            else -> Unit
        }
    }

    fun collectAlbumItems(element: JsonElement, out: MutableList<AlbumSummary>) {
        when (element) {
            is JsonObject -> {
                val renderer = element["musicResponsiveListItemRenderer"]?.jsonObject
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"]?.jsonObject
                        ?.get("browseEndpoint")?.jsonObject
                        ?.get("browseId")?.jsonPrimitive?.contentOrNull
                    if (browseId != null && (browseId.startsWith("MPREb_") || browseId.startsWith("OLAK5uy_"))) {
                        val flexColumns = renderer["flexColumns"]?.jsonArray
                        val title = flexColumns?.getOrNull(0)?.jsonObject
                            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
                            ?.get("text")?.jsonObject?.get("runs")?.jsonArray
                            ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                            ?: return
                        val secondRuns = flexColumns.getOrNull(1)?.jsonObject
                            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
                            ?.get("text")?.jsonObject?.get("runs")?.jsonArray
                        val artist = secondRuns
                            ?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                            ?.filter { it != "•" && it != "Album" && it != "Singolo" && it != "EP" }
                            ?.firstOrNull()
                            ?: "Artista"
                        val year = secondRuns
                            ?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                            ?.firstOrNull { it.matches(Regex("\\d{4}")) }
                        val thumb = extractResponsiveThumbnail(renderer)
                        out.add(
                            AlbumSummary(
                                id = browseId,
                                title = title,
                                artistName = artist,
                                year = year,
                                thumbnailUrl = thumb
                            )
                        )
                    }
                } else {
                    for ((_, child) in element) {
                        collectAlbumItems(child, out)
                    }
                }
            }
            is JsonArray -> element.forEach { collectAlbumItems(it, out) }
            else -> Unit
        }
    }

    fun collectPlaylistItems(
        element: JsonElement,
        out: MutableList<PlaylistSummary>,
        isLocal: Boolean
    ) {
        when (element) {
            is JsonObject -> {
                val renderer = element["musicResponsiveListItemRenderer"]?.jsonObject
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"]?.jsonObject
                        ?.get("browseEndpoint")?.jsonObject
                        ?.get("browseId")?.jsonPrimitive?.contentOrNull
                    if (browseId != null && (browseId.startsWith("VL") || browseId.startsWith("RDCLAK"))) {
                        val flexColumns = renderer["flexColumns"]?.jsonArray
                        val title = flexColumns?.getOrNull(0)?.jsonObject
                            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
                            ?.get("text")?.jsonObject?.get("runs")?.jsonArray
                            ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                            ?: return
                        val secondRuns = flexColumns.getOrNull(1)?.jsonObject
                            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
                            ?.get("text")?.jsonObject?.get("runs")?.jsonArray
                        val author = secondRuns
                            ?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                            ?.filter { it != "•" && it != "Playlist" }
                            ?.firstOrNull()
                        val thumb = extractResponsiveThumbnail(renderer)
                        out.add(
                            PlaylistSummary(
                                id = browseId,
                                title = title,
                                author = author ?: "YouTube Music",
                                trackCount = 0,
                                thumbnailUrls = if (thumb.isNotBlank()) listOf(thumb) else emptyList(),
                                isLocal = isLocal
                            )
                        )
                    }
                } else {
                    for ((_, child) in element) {
                        collectPlaylistItems(child, out, isLocal)
                    }
                }
            }
            is JsonArray -> element.forEach { collectPlaylistItems(it, out, isLocal) }
            else -> Unit
        }
    }

    fun findArtistMoreSongsBrowseEndpoint(element: JsonElement): Pair<String, String?>? {
        when (element) {
            is JsonObject -> {
                val shelfRenderer = element["musicShelfRenderer"]?.jsonObject
                    ?: element["musicCarouselShelfRenderer"]?.jsonObject
                if (shelfRenderer != null) {
                    val headerTitle = shelfRenderer["header"]?.jsonObject
                        ?.get("musicShelfHeaderRenderer")?.jsonObject
                        ?.get("title")?.jsonObject?.get("runs")?.jsonArray
                        ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: "" }
                        ?: shelfRenderer["header"]?.jsonObject
                            ?.get("musicCarouselShelfHeaderRenderer")?.jsonObject
                            ?.get("title")?.jsonObject?.get("runs")?.jsonArray
                            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: "" }
                        ?: ""

                    val isSongsShelf = headerTitle.contains("brani", ignoreCase = true) ||
                        headerTitle.contains("canzoni", ignoreCase = true) ||
                        headerTitle.contains("songs", ignoreCase = true)

                    val bottomEndpoint = shelfRenderer["bottomEndpoint"]?.jsonObject?.get("browseEndpoint")?.jsonObject
                    val headerButtonEndpoint = shelfRenderer["header"]?.jsonObject
                        ?.get("musicShelfHeaderRenderer")?.jsonObject
                        ?.get("title")?.jsonObject?.get("runs")?.jsonArray?.firstOrNull()
                        ?.jsonObject?.get("navigationEndpoint")?.jsonObject?.get("browseEndpoint")?.jsonObject
                        ?: shelfRenderer["header"]?.jsonObject
                            ?.get("musicCarouselShelfHeaderRenderer")?.jsonObject
                            ?.get("moreContentButton")?.jsonObject?.get("buttonRenderer")?.jsonObject
                            ?.get("navigationEndpoint")?.jsonObject?.get("browseEndpoint")?.jsonObject

                    val targetEndpoint = bottomEndpoint ?: (if (isSongsShelf) headerButtonEndpoint else null)
                    if (targetEndpoint != null) {
                        val bId = targetEndpoint["browseId"]?.jsonPrimitive?.contentOrNull
                        val params = targetEndpoint["params"]?.jsonPrimitive?.contentOrNull
                        if (bId != null && (bId == "FEmusic_artist_songs" || bId.startsWith("VL") || isSongsShelf)) {
                            return bId to params
                        }
                    }
                }

                for ((_, child) in element) {
                    findArtistMoreSongsBrowseEndpoint(child)?.let { return it }
                }
            }
            is JsonArray -> {
                for (child in element) {
                    findArtistMoreSongsBrowseEndpoint(child)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    fun findFirstHeaderTitle(element: JsonElement): String? {
        when (element) {
            is JsonObject -> {
                for (key in listOf(
                    "musicDetailHeaderRenderer",
                    "musicImmersiveHeaderRenderer",
                    "musicResponsiveHeaderRenderer",
                    "musicEditablePlaylistDetailHeaderRenderer"
                )) {
                    val header = element[key]?.jsonObject ?: continue
                    val title = header["title"]?.jsonObject?.get("runs")?.jsonArray
                        ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                        ?: header["header"]?.jsonObject?.get("musicResponsiveHeaderRenderer")?.jsonObject
                            ?.get("title")?.jsonObject?.get("runs")?.jsonArray
                            ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                    if (!title.isNullOrBlank()) return title
                }
                for ((_, child) in element) {
                    findFirstHeaderTitle(child)?.let { return it }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    findFirstHeaderTitle(item)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    fun findFirstHeaderThumbnail(element: JsonElement): String? {
        when (element) {
            is JsonObject -> {
                for (key in listOf(
                    "musicDetailHeaderRenderer",
                    "musicImmersiveHeaderRenderer",
                    "musicResponsiveHeaderRenderer"
                )) {
                    val header = element[key]?.jsonObject ?: continue
                    val thumb = header["thumbnail"]?.jsonObject
                        ?.let { th ->
                            th["croppedSquareThumbnailRenderer"]?.jsonObject?.get("thumbnail")?.jsonObject?.get("thumbnails")?.jsonArray
                                ?: th["musicThumbnailRenderer"]?.jsonObject?.get("thumbnail")?.jsonObject?.get("thumbnails")?.jsonArray
                        }?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                    if (!thumb.isNullOrBlank()) return thumb
                }
                for ((_, child) in element) {
                    findFirstHeaderThumbnail(child)?.let { return it }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    findFirstHeaderThumbnail(item)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    fun findNextContinuationToken(element: JsonElement): String? {
        when (element) {
            is JsonObject -> {
                element["nextContinuationData"]?.jsonObject
                    ?.get("continuation")?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
                element["nextRadioContinuationData"]?.jsonObject
                    ?.get("continuation")?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
                for ((_, child) in element) {
                    findNextContinuationToken(child)?.let { return it }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    findNextContinuationToken(item)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    fun findAccountPhotoUrl(element: JsonElement): String? {
        when (element) {
            is JsonObject -> {
                val photoObj = element["accountPhoto"]?.jsonObject ?: element["avatar"]?.jsonObject
                if (photoObj != null) {
                    val url = photoObj["thumbnails"]?.jsonArray
                        ?.lastOrNull()?.jsonObject
                        ?.get("url")?.jsonPrimitive?.contentOrNull
                    if (!url.isNullOrBlank()) return url
                }
                for ((_, child) in element) {
                    findAccountPhotoUrl(child)?.let { return it }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    findAccountPhotoUrl(item)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    fun findAccountName(element: JsonElement): String? {
        when (element) {
            is JsonObject -> {
                val nameObj = element["accountName"] ?: element["name"]
                if (nameObj != null) {
                    val text = extractSimpleOrRunsText(nameObj)
                    if (!text.isNullOrBlank()) return text
                }
                for ((_, child) in element) {
                    findAccountName(child)?.let { return it }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    findAccountName(item)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    private fun extractSimpleOrRunsText(element: JsonElement): String? {
        if (element is JsonPrimitive) return element.contentOrNull
        if (element is JsonObject) {
            element["simpleText"]?.jsonPrimitive?.contentOrNull?.let { return it }
            val runs = element["runs"]?.jsonArray
            if (runs != null && runs.isNotEmpty()) {
                val sb = StringBuilder()
                for (r in runs) {
                    val t = r.jsonObject["text"]?.jsonPrimitive?.contentOrNull
                    if (t != null) sb.append(t)
                }
                if (sb.isNotBlank()) return sb.toString()
            }
        }
        return null
    }

    private fun extractTwoRowThumbnail(renderer: JsonObject): String =
        renderer["thumbnailRenderer"]?.jsonObject
            ?.get("musicThumbnailRenderer")?.jsonObject
            ?.get("thumbnail")?.jsonObject
            ?.get("thumbnails")?.jsonArray
            ?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
            ?: ""

    private fun extractResponsiveThumbnail(renderer: JsonObject): String =
        renderer["thumbnail"]?.jsonObject
            ?.get("musicThumbnailRenderer")?.jsonObject
            ?.get("thumbnail")?.jsonObject
            ?.get("thumbnails")?.jsonArray
            ?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
            ?: ""
}
