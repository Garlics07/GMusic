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

object InnerTubeBrowseParsers {

    private val YEAR_REGEX = Regex("\\d{4}")

    private val MIX_SHELF_HEADER_KEYWORDS = listOf(
        "mix",
        "fatto per te",
        "mixed for you",
        "per te",
        "ascolta di nuovo",
        "scelte rapide",
        "supermix"
    )

    private fun JsonElement?.asObj(): JsonObject? = this as? JsonObject
    private fun JsonElement?.asArr(): JsonArray? = this as? JsonArray
    private fun JsonElement?.asPrim(): JsonPrimitive? = this as? JsonPrimitive

    fun collectSearchSuggestions(element: JsonElement, out: MutableList<String>) {
        when (element) {
            is JsonObject -> {
                val suggestionRenderer = element["searchSuggestionRenderer"].asObj()
                if (suggestionRenderer != null) {
                    val query = suggestionRenderer["navigationEndpoint"]
                        .asObj()
                        ?.get("searchEndpoint")
                        .asObj()
                        ?.get("query")
                        .asPrim()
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
                val renderer = element["musicTwoRowItemRenderer"].asObj()
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"].asObj()
                        ?.get("browseEndpoint").asObj()
                        ?.get("browseId").asPrim()?.contentOrNull
                    if (browseId != null && (browseId.startsWith("MPREb_") || browseId.startsWith("OLAK5uy_"))) {
                        val title = renderer["title"].asObj()?.get("runs").asArr()
                            ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                            ?: return
                        val subtitleRuns = renderer["subtitle"].asObj()?.get("runs").asArr()
                        val artist = subtitleRuns?.lastOrNull().asObj()?.get("text").asPrim()?.contentOrNull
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
                val renderer = element["musicTwoRowItemRenderer"].asObj()
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"].asObj()
                        ?.get("browseEndpoint").asObj()
                        ?.get("browseId").asPrim()?.contentOrNull
                    if (browseId != null && (browseId.startsWith("VL") || browseId.startsWith("RDCLAK"))) {
                        val title = renderer["title"].asObj()?.get("runs").asArr()
                            ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                            ?: return
                        val subtitle = renderer["subtitle"].asObj()?.get("runs").asArr()
                            ?.joinToString("") { it.asObj()?.get("text").asPrim()?.contentOrNull ?: "" }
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
                val carousel = element["musicCarouselShelfRenderer"].asObj()
                if (carousel != null) {
                    val headerTitle = carousel["header"].asObj()
                        ?.get("musicCarouselShelfHeaderRenderer").asObj()
                        ?.get("title").asObj()?.get("runs").asArr()
                        ?.joinToString("") { it.asObj()?.get("text").asPrim()?.contentOrNull ?: "" }
                        ?: ""
                    val isMixShelf = MIX_SHELF_HEADER_KEYWORDS.any { kw ->
                        headerTitle.contains(kw, ignoreCase = true)
                    }

                    val contents = carousel["contents"].asArr()
                    if (contents != null) {
                        for (item in contents) {
                            val renderer = item.asObj()?.get("musicTwoRowItemRenderer").asObj() ?: continue
                            val title = renderer["title"].asObj()?.get("runs").asArr()
                                ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                                ?: continue

                            val navEndpoint = renderer["navigationEndpoint"].asObj()
                            val playOverlayEndpoint = renderer["thumbnailOverlay"].asObj()
                                ?.get("musicItemThumbnailOverlayRenderer").asObj()
                                ?.get("content").asObj()
                                ?.get("musicPlayButtonRenderer").asObj()
                                ?.get("playNavigationEndpoint").asObj()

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

                            val subtitle = renderer["subtitle"].asObj()?.get("runs").asArr()
                                ?.joinToString("") { it.asObj()?.get("text").asPrim()?.contentOrNull ?: "" }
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
        val watch = endpoint["watchEndpoint"].asObj()
        val watchPlaylist = endpoint["watchPlaylistEndpoint"].asObj()
        val browse = endpoint["browseEndpoint"].asObj()

        val playlistId = watch?.get("playlistId").asPrim()?.contentOrNull
            ?: watchPlaylist?.get("playlistId").asPrim()?.contentOrNull
            ?: browse?.get("browseId").asPrim()?.contentOrNull
        val videoId = watch?.get("videoId").asPrim()?.contentOrNull
            ?: watchPlaylist?.get("videoId").asPrim()?.contentOrNull
        return playlistId to videoId
    }

    private fun isMixOrRadioPlaylistId(id: String): Boolean {
        val clean = id.removePrefix("VL")
        return clean.startsWith("RDTMAK") ||
            clean.startsWith("RDMM") ||
            clean.startsWith("RDAMPL") ||
            clean.startsWith("RDAMVM") ||
            clean.startsWith("RDCLAK") ||
            clean.startsWith("RD")
    }

    fun collectTwoRowItemArtists(element: JsonElement, out: MutableList<ArtistSummary>) {
        when (element) {
            is JsonObject -> {
                val renderer = element["musicTwoRowItemRenderer"].asObj()
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"].asObj()
                        ?.get("browseEndpoint").asObj()
                        ?.get("browseId").asPrim()?.contentOrNull
                    if (browseId != null && (browseId.startsWith("UC") || browseId.startsWith("MPLAUC"))) {
                        val cleanId = browseId.removePrefix("MPLA")
                        val name = renderer["title"].asObj()?.get("runs").asArr()
                            ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                            ?: return
                        val sub = renderer["subtitle"].asObj()?.get("runs").asArr()
                            ?.joinToString("") { it.asObj()?.get("text").asPrim()?.contentOrNull ?: "" }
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
                val renderer = element["musicResponsiveListItemRenderer"].asObj()
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"].asObj()
                        ?.get("browseEndpoint").asObj()
                        ?.get("browseId").asPrim()?.contentOrNull
                    if (browseId != null && (browseId.startsWith("UC") || browseId.startsWith("MPLAUC"))) {
                        val cleanId = browseId.removePrefix("MPLA")
                        val flexColumns = renderer["flexColumns"].asArr()
                        val name = flexColumns?.getOrNull(0).asObj()
                            ?.get("musicResponsiveListItemFlexColumnRenderer").asObj()
                            ?.get("text").asObj()?.get("runs").asArr()
                            ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                            ?: return
                        val sub = flexColumns?.getOrNull(1).asObj()
                            ?.get("musicResponsiveListItemFlexColumnRenderer").asObj()
                            ?.get("text").asObj()?.get("runs").asArr()
                            ?.lastOrNull().asObj()?.get("text").asPrim()?.contentOrNull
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
                val renderer = element["musicResponsiveListItemRenderer"].asObj()
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"].asObj()
                        ?.get("browseEndpoint").asObj()
                        ?.get("browseId").asPrim()?.contentOrNull
                    if (browseId != null && (browseId.startsWith("MPREb_") || browseId.startsWith("OLAK5uy_"))) {
                        val flexColumns = renderer["flexColumns"].asArr()
                        val title = flexColumns?.getOrNull(0).asObj()
                            ?.get("musicResponsiveListItemFlexColumnRenderer").asObj()
                            ?.get("text").asObj()?.get("runs").asArr()
                            ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                            ?: return
                        val secondRuns = flexColumns?.getOrNull(1).asObj()
                            ?.get("musicResponsiveListItemFlexColumnRenderer").asObj()
                            ?.get("text").asObj()?.get("runs").asArr()
                        val artist = secondRuns
                            ?.mapNotNull { it.asObj()?.get("text").asPrim()?.contentOrNull }
                            ?.filter { it != "•" && it != "Album" && it != "Singolo" && it != "EP" }
                            ?.firstOrNull()
                            ?: "Artista"
                        val year = secondRuns
                            ?.mapNotNull { it.asObj()?.get("text").asPrim()?.contentOrNull }
                            ?.firstOrNull { YEAR_REGEX.matches(it) }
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
                val renderer = element["musicResponsiveListItemRenderer"].asObj()
                if (renderer != null) {
                    val browseId = renderer["navigationEndpoint"].asObj()
                        ?.get("browseEndpoint").asObj()
                        ?.get("browseId").asPrim()?.contentOrNull
                    if (browseId != null && (browseId.startsWith("VL") || browseId.startsWith("RDCLAK"))) {
                        val flexColumns = renderer["flexColumns"].asArr()
                        val title = flexColumns?.getOrNull(0).asObj()
                            ?.get("musicResponsiveListItemFlexColumnRenderer").asObj()
                            ?.get("text").asObj()?.get("runs").asArr()
                            ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                            ?: return
                        val secondRuns = flexColumns?.getOrNull(1).asObj()
                            ?.get("musicResponsiveListItemFlexColumnRenderer").asObj()
                            ?.get("text").asObj()?.get("runs").asArr()
                        val author = secondRuns
                            ?.mapNotNull { it.asObj()?.get("text").asPrim()?.contentOrNull }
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
                val shelfRenderer = element["musicShelfRenderer"].asObj()
                    ?: element["musicCarouselShelfRenderer"].asObj()
                if (shelfRenderer != null) {
                    val headerTitle = shelfRenderer["header"].asObj()
                        ?.get("musicShelfHeaderRenderer").asObj()
                        ?.get("title").asObj()?.get("runs").asArr()
                        ?.joinToString("") { it.asObj()?.get("text").asPrim()?.contentOrNull ?: "" }
                        ?: shelfRenderer["header"].asObj()
                            ?.get("musicCarouselShelfHeaderRenderer").asObj()
                            ?.get("title").asObj()?.get("runs").asArr()
                            ?.joinToString("") { it.asObj()?.get("text").asPrim()?.contentOrNull ?: "" }
                        ?: ""

                    val isSongsShelf = headerTitle.contains("brani", ignoreCase = true) ||
                        headerTitle.contains("canzoni", ignoreCase = true) ||
                        headerTitle.contains("songs", ignoreCase = true)

                    val bottomEndpoint = shelfRenderer["bottomEndpoint"].asObj()?.get("browseEndpoint").asObj()
                    val headerButtonEndpoint = shelfRenderer["header"].asObj()
                        ?.get("musicShelfHeaderRenderer").asObj()
                        ?.get("title").asObj()?.get("runs").asArr()?.firstOrNull()
                        .asObj()?.get("navigationEndpoint").asObj()?.get("browseEndpoint").asObj()
                        ?: shelfRenderer["header"].asObj()
                            ?.get("musicCarouselShelfHeaderRenderer").asObj()
                            ?.get("moreContentButton").asObj()?.get("buttonRenderer").asObj()
                            ?.get("navigationEndpoint").asObj()?.get("browseEndpoint").asObj()

                    val targetEndpoint = bottomEndpoint ?: (if (isSongsShelf) headerButtonEndpoint else null)
                    if (targetEndpoint != null) {
                        val bId = targetEndpoint["browseId"].asPrim()?.contentOrNull
                        val params = targetEndpoint["params"].asPrim()?.contentOrNull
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
                for (key in HEADER_TITLE_KEYS) {
                    val header = element[key].asObj() ?: continue
                    val title = header["title"].asObj()?.get("runs").asArr()
                        ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
                        ?: header["header"].asObj()?.get("musicResponsiveHeaderRenderer").asObj()
                            ?.get("title").asObj()?.get("runs").asArr()
                            ?.firstOrNull().asObj()?.get("text").asPrim()?.contentOrNull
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
                for (key in HEADER_THUMB_KEYS) {
                    val header = element[key].asObj() ?: continue
                    val thumb = header["thumbnail"].asObj()
                        ?.let { th ->
                            th["croppedSquareThumbnailRenderer"].asObj()?.get("thumbnail").asObj()?.get("thumbnails").asArr()
                                ?: th["musicThumbnailRenderer"].asObj()?.get("thumbnail").asObj()?.get("thumbnails").asArr()
                        }?.lastOrNull().asObj()?.get("url").asPrim()?.contentOrNull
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
                element["nextContinuationData"].asObj()
                    ?.get("continuation").asPrim()?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?.let { return it }
                element["nextRadioContinuationData"].asObj()
                    ?.get("continuation").asPrim()?.contentOrNull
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
                val photoObj = element["accountPhoto"].asObj() ?: element["avatar"].asObj()
                if (photoObj != null) {
                    val url = photoObj["thumbnails"].asArr()
                        ?.lastOrNull().asObj()
                        ?.get("url").asPrim()?.contentOrNull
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
        return findTextByKey(element, "accountName") ?: findTextByKey(element, "name")
    }

    private fun findTextByKey(element: JsonElement, targetKey: String): String? {
        when (element) {
            is JsonObject -> {
                val matched = element[targetKey]
                if (matched != null) {
                    val text = extractSimpleOrRunsText(matched)
                    if (!text.isNullOrBlank()) return text
                }
                for ((_, child) in element) {
                    findTextByKey(child, targetKey)?.let { return it }
                }
            }
            is JsonArray -> {
                for (item in element) {
                    findTextByKey(item, targetKey)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    private fun extractSimpleOrRunsText(element: JsonElement): String? {
        if (element is JsonPrimitive) return element.contentOrNull
        if (element is JsonObject) {
            element["simpleText"].asPrim()?.contentOrNull?.let { return it }
            val runs = element["runs"].asArr()
            if (runs != null && runs.isNotEmpty()) {
                val sb = StringBuilder()
                for (r in runs) {
                    val t = r.asObj()?.get("text").asPrim()?.contentOrNull
                    if (t != null) sb.append(t)
                }
                if (sb.isNotBlank()) return sb.toString()
            }
        }
        return null
    }

    private fun extractTwoRowThumbnail(renderer: JsonObject): String =
        renderer["thumbnailRenderer"].asObj()
            ?.get("musicThumbnailRenderer").asObj()
            ?.get("thumbnail").asObj()
            ?.get("thumbnails").asArr()
            ?.lastOrNull().asObj()?.get("url").asPrim()?.contentOrNull
            ?: ""

    private fun extractResponsiveThumbnail(renderer: JsonObject): String =
        renderer["thumbnail"].asObj()
            ?.get("musicThumbnailRenderer").asObj()
            ?.get("thumbnail").asObj()
            ?.get("thumbnails").asArr()
            ?.lastOrNull().asObj()?.get("url").asPrim()?.contentOrNull
            ?: ""

    private val HEADER_TITLE_KEYS = listOf(
        "musicDetailHeaderRenderer",
        "musicImmersiveHeaderRenderer",
        "musicResponsiveHeaderRenderer",
        "musicEditablePlaylistDetailHeaderRenderer"
    )

    private val HEADER_THUMB_KEYS = listOf(
        "musicDetailHeaderRenderer",
        "musicImmersiveHeaderRenderer",
        "musicResponsiveHeaderRenderer"
    )
}
