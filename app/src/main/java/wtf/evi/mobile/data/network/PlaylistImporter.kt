package wtf.evi.mobile.data.network

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import wtf.evi.mobile.data.model.ImportResponse
import wtf.evi.mobile.data.model.ImportedTrack
import wtf.evi.mobile.data.model.Song
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.random.Random

/**
 * Parsed external playlist provider kind for canonicalization and public fallback extraction.
 */
enum class ImportProvider {
    SPOTIFY,
    YOUTUBE,
    SOUNDCLOUD,
    OTHER
}

/**
 * Parsed Spotify resource identifier extracted from an `open.spotify.com` URL or `spotify:` URI.
 */
data class SpotifyResource(
    val type: String,
    val id: String
) {
    val canonicalUrl: String
        get() = "https://open.spotify.com/$type/$id"

    val embedUrl: String
        get() = "https://open.spotify.com/embed/$type/$id"
}

/**
 * Normalizes and routes external playlist URLs across Spotify, YouTube, YouTube Music,
 * SoundCloud, Apple Music, and Deezer, including mobile share shortlinks.
 */
object PlaylistUrlHelper {
    private val embeddedLinkRegex = Regex("""(https?://\S+|spotify:(?:user:[^:]+:)?[A-Za-z]+:[A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
    private val bareDomainRegex = Regex("""^(?:[a-z0-9-]+\.)+[a-z]{2,}(?:[/?#].*|$)""", RegexOption.IGNORE_CASE)
    private val youtubeHosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be")
    private val soundCloudHosts = setOf("soundcloud.com", "www.soundcloud.com", "m.soundcloud.com")
    private val soundCloudShortHosts = setOf("on.soundcloud.com", "soundcloud.app.goo.gl", "snd.sc")

    fun extractUrl(rawInput: String): String {
        val cleaned = rawInput.trim()
            .removePrefix("<")
            .removeSuffix(">")
            .trim()
        if (cleaned.isEmpty()) return ""
        val firstToken = cleaned.split(Regex("\\s+")).firstOrNull().orEmpty()
        val candidate = if (firstToken.startsWith("http://", ignoreCase = true) ||
            firstToken.startsWith("https://", ignoreCase = true) ||
            firstToken.startsWith("spotify:", ignoreCase = true)
        ) {
            firstToken.trimEnd(',', '.', ';', ')', ']', '>')
        } else {
            embeddedLinkRegex.find(cleaned)?.value?.trimEnd(',', '.', ';', ')', ']', '>') ?: cleaned
        }
        return when {
            candidate.startsWith("http://", ignoreCase = true) ->
                "https://" + candidate.substring(7)
            !candidate.contains("://") &&
                !candidate.startsWith("spotify:", ignoreCase = true) &&
                bareDomainRegex.matches(candidate) ->
                "https://$candidate"
            else -> candidate
        }
    }

    fun isShortLink(rawUrl: String): Boolean {
        if (SpotifyUrlHelper.isSpotifyShortLink(rawUrl)) return true
        val host = extractUrl(rawUrl).toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
        return host in soundCloudShortHosts
    }

    fun parseYouTubePlaylistId(rawUrl: String): String? {
        val httpUrl = extractUrl(rawUrl).toHttpUrlOrNull() ?: return null
        val host = httpUrl.host.lowercase(Locale.ROOT)
        if (host !in youtubeHosts) return null
        val listParam = httpUrl.queryParameter("list")?.trim()?.takeIf { it.isNotBlank() }
        if (listParam != null) return listParam
        // Handle YouTube Music browse URLs like /browse/VLPL...
        val segments = httpUrl.pathSegments
        if (segments.size >= 2 && segments[0].equals("browse", ignoreCase = true)) {
            val browseId = segments[1]
            if (browseId.startsWith("VL") && browseId.length > 4) {
                return browseId.removePrefix("VL")
            }
        }
        return null
    }

    fun isYouTubeUrl(rawUrl: String): Boolean {
        val host = extractUrl(rawUrl).toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
        return host in youtubeHosts
    }

    fun isSoundCloudUrl(rawUrl: String): Boolean {
        val host = extractUrl(rawUrl).toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
        return host in soundCloudHosts || host in soundCloudShortHosts
    }

    fun detectProvider(rawUrl: String): ImportProvider = when {
        SpotifyUrlHelper.parseSpotifyResource(rawUrl) != null -> ImportProvider.SPOTIFY
        isYouTubeUrl(rawUrl) -> ImportProvider.YOUTUBE
        isSoundCloudUrl(rawUrl) -> ImportProvider.SOUNDCLOUD
        else -> ImportProvider.OTHER
    }

    fun normalizeUrl(rawInput: String): String {
        val extracted = extractUrl(rawInput)
        SpotifyUrlHelper.parseSpotifyResource(extracted)?.let { return it.canonicalUrl }

        val httpUrl = extracted.toHttpUrlOrNull() ?: return extracted
        val host = httpUrl.host.lowercase(Locale.ROOT)
        if (host in youtubeHosts) {
            val listId = parseYouTubePlaylistId(extracted)
            if (listId != null) {
                return "https://www.youtube.com/playlist?list=$listId"
            }
            if (host == "youtu.be") {
                val videoId = httpUrl.pathSegments.firstOrNull { it.isNotBlank() }
                if (!videoId.isNullOrBlank()) {
                    return "https://www.youtube.com/watch?v=$videoId"
                }
            }
            val cleanHost = if (host == "m.youtube.com") "www.youtube.com" else host
            return httpUrl.newBuilder()
                .scheme("https")
                .host(cleanHost)
                .removeAllQueryParameters("si")
                .removeAllQueryParameters("feature")
                .build()
                .toString()
        }

        if (host in soundCloudHosts) {
            val builder = httpUrl.newBuilder()
                .scheme("https")
                .host("soundcloud.com")
            for (param in listOf("si", "ref", "utm_source", "utm_medium", "utm_campaign", "utm_content")) {
                builder.removeAllQueryParameters(param)
            }
            return builder.build().toString().trimEnd('?')
        }

        return extracted
    }

    suspend fun canonicalizeForImport(
        rawInput: String,
        resolveRedirect: suspend (String) -> String
    ): String {
        val extracted = extractUrl(rawInput)
        val resolved = if (isShortLink(extracted)) {
            runCatching { resolveRedirect(extracted) }.getOrDefault(extracted)
        } else {
            extracted
        }
        return normalizeUrl(resolved)
    }
}

/**
 * Result of resolving and deduplicating imported playlist tracks against Evi's search catalog.
 */
data class ImportMatchResult(
    val playlistName: String,
    val matchedSongs: List<Song>,
    val totalTracks: Int,
    val unmatchedCount: Int,
    val warning: String? = null,
    val unmatchedTracks: List<ImportedTrack> = emptyList()
)

/**
 * Deduplicated result of matching playlist entries against Evi's catalog, retaining
 * unmatched entries for optional on-device `yt-dlp` fallback resolution.
 */
data class PlaylistTrackMatchOutput(
    val matchedSongs: List<Song>,
    val unmatchedTracks: List<ImportedTrack>
)

/**
 * Live progress updates reported while reading a playlist URL, matching tracks,
 * and resolving remaining tracks via on-device `yt-dlp`.
 */
sealed interface ImportProgress {
    data object Reading : ImportProgress
    data class Matching(val completed: Int, val total: Int) : ImportProgress
    data class Retrying(val completed: Int, val total: Int) : ImportProgress
    data class DownloadingFallback(
        val completed: Int,
        val total: Int,
        val currentTitle: String = ""
    ) : ImportProgress
    data class Saving(val matched: Int, val total: Int) : ImportProgress
}

/**
 * Extracts, canonicalizes, and parses Spotify share links (`open.spotify.com`, `spotify:` URIs,
 * `/intl-xx/` localized links, `/embed/` links, and `spotify.link` / `spoti.fi` shortlinks).
 */
object SpotifyUrlHelper {
    private val spotifyUriRegex = Regex("""^spotify:(?:user:[^:]+:)?(playlist|album|track):([A-Za-z0-9]+)$""", RegexOption.IGNORE_CASE)
    private val spotifyPathRegex = Regex("""^/(?:embed/)?(?:intl-[^/]+/)?(playlist|album|track)/([A-Za-z0-9]+)/?$""", RegexOption.IGNORE_CASE)
    private val spotifyHosts = setOf("open.spotify.com", "play.spotify.com")
    private val shortLinkHosts = setOf("spotify.link", "spoti.fi", "spotify.app.link")

    /** Extracts the primary URL or Spotify URI from clipboard/share-sheet text. */
    fun extractUrl(rawInput: String): String = PlaylistUrlHelper.extractUrl(rawInput)

    /** Returns the [SpotifyResource] when [rawUrl] points to a Spotify playlist, album, or track. */
    fun parseSpotifyResource(rawUrl: String): SpotifyResource? {
        val extracted = extractUrl(rawUrl)
        spotifyUriRegex.matchEntire(extracted)?.let { match ->
            return SpotifyResource(
                type = match.groupValues[1].lowercase(Locale.ROOT),
                id = match.groupValues[2]
            )
        }
        val httpUrl = extracted.toHttpUrlOrNull() ?: return null
        val host = httpUrl.host.lowercase(Locale.ROOT)
        if (host !in spotifyHosts) return null
        val pathMatch = spotifyPathRegex.matchEntire(httpUrl.encodedPath) ?: return null
        return SpotifyResource(
            type = pathMatch.groupValues[1].lowercase(Locale.ROOT),
            id = pathMatch.groupValues[2]
        )
    }

    /** Returns true when [rawUrl] is a mobile Spotify shortlink needing redirect resolution. */
    fun isSpotifyShortLink(rawUrl: String): Boolean {
        val host = extractUrl(rawUrl).toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
        return host in shortLinkHosts
    }

    /** Converts Spotify URIs, localized URLs, and embed links to clean `open.spotify.com` URLs. */
    fun normalizeUrl(rawInput: String): String = PlaylistUrlHelper.normalizeUrl(rawInput)

    /**
     * Resolves mobile Spotify shortlinks via [resolveRedirect] and canonicalizes Spotify links
     * before sending to `/api/import`.
     */
    suspend fun canonicalizeForImport(
        rawInput: String,
        resolveRedirect: suspend (String) -> String
    ): String = PlaylistUrlHelper.canonicalizeForImport(rawInput, resolveRedirect)
}

/**
 * Parses Spotify's public embed HTML (`__NEXT_DATA__`) into an [ImportResponse] as a fallback
 * when upstream playlist reading returns no tracks for a public Spotify link.
 */
object SpotifyEmbedParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val nextDataRegex = Regex(
        """<script\b[^>]*\bid=["']__NEXT_DATA__["'][^>]*>(.*?)</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )

    fun parseHtml(html: String): ImportResponse? {
        val scriptMatch = nextDataRegex.find(html) ?: return null
        val root = runCatching { json.parseToJsonElement(scriptMatch.groupValues[1]).jsonObject }.getOrNull()
            ?: return null
        val entity = root["props"]?.asObjOrNull()
            ?.get("pageProps")?.asObjOrNull()
            ?.get("state")?.asObjOrNull()
            ?.get("data")?.asObjOrNull()
            ?.get("entity")?.asObjOrNull()
            ?: return null

        val entityType = entity["type"]?.strOrEmpty()?.lowercase(Locale.ROOT).orEmpty()
        val playlistName = cleanSpotifyText(
            entity["name"]?.strOrEmpty().orEmpty().ifBlank { entity["title"]?.strOrEmpty().orEmpty() }
        ).ifBlank { "Imported Playlist" }

        val rawTracks = entity["trackList"] as? JsonArray
        val tracks = if (rawTracks != null && rawTracks.isNotEmpty()) {
            rawTracks.mapNotNull { item ->
                val obj = item.asObjOrNull() ?: return@mapNotNull null
                parseTrackObject(
                    obj = obj,
                    albumFallback = if (entityType == "album") playlistName else ""
                )
            }
        } else if (entityType == "track") {
            listOfNotNull(parseTrackObject(entity, albumFallback = ""))
        } else {
            emptyList()
        }

        if (tracks.isEmpty()) return null
        return ImportResponse(name = playlistName, tracks = tracks)
    }

    private fun parseTrackObject(obj: JsonObject, albumFallback: String): ImportedTrack? {
        val title = cleanSpotifyText(
            obj["title"]?.strOrEmpty().orEmpty().ifBlank { obj["name"]?.strOrEmpty().orEmpty() }
        )
        if (title.isBlank()) return null

        val artistsFromArray = (obj["artists"] as? JsonArray)
            ?.mapNotNull { cleanSpotifyText(it.asObjOrNull()?.get("name")?.strOrEmpty().orEmpty()).ifBlank { null } }
            .orEmpty()
        val subtitle = cleanSpotifyText(obj["subtitle"]?.strOrEmpty().orEmpty())
        val artist = subtitle.ifBlank { artistsFromArray.joinToString(", ") }
        if (artist.isBlank()) return null

        val rawDuration = obj["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val durationSec = if (rawDuration > 1000.0) rawDuration / 1000.0 else rawDuration
        val externalIsrc = obj["external_ids"]?.asObjOrNull()?.get("isrc")?.strOrEmpty().orEmpty()
        val isrc = obj["isrc"]?.strOrEmpty().orEmpty().ifBlank { externalIsrc }

        return ImportedTrack(
            title = title,
            artist = artist,
            album = albumFallback,
            duration = durationSec,
            artists = artistsFromArray,
            isrc = isrc
        )
    }

    private fun cleanSpotifyText(value: String): String =
        value.replace('\u00A0', ' ')
            .replace("\u200B", "")
            .replace("\uFEFF", "")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun JsonElement.asObjOrNull(): JsonObject? = this as? JsonObject

    private fun JsonElement.strOrEmpty(): String =
        (this as? JsonPrimitive)?.contentOrNull.orEmpty()
}

/** Extracts a balanced `{...}` or `[...]` JSON payload starting at [startIndex] while respecting string escapes. */
internal fun extractBalancedJsonPayload(source: String, startIndex: Int): String? {
    if (startIndex !in source.indices) return null
    val openChar = source[startIndex]
    val closeChar = when (openChar) {
        '{' -> '}'
        '[' -> ']'
        else -> return null
    }
    var depth = 0
    var inString = false
    var escaped = false
    for (i in startIndex until source.length) {
        val ch = source[i]
        if (inString) {
            if (escaped) {
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '"') {
                inString = false
            }
            continue
        }
        when (ch) {
            '"' -> inString = true
            openChar -> depth++
            closeChar -> {
                depth--
                if (depth == 0) {
                    return source.substring(startIndex, i + 1)
                }
            }
        }
    }
    return null
}

/**
 * Parses public YouTube and YouTube Music playlist HTML (`ytInitialData`) into an [ImportResponse]
 * supporting both classic `playlistVideoRenderer` and modern `lockupViewModel` structures.
 */
object YouTubePlaylistParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val initialDataPrefixRegex = Regex(
        """(?:var\s+ytInitialData|window\[\s*["']ytInitialData["']\s*\])\s*=\s*(?=\{)"""
    )
    private val videoNoiseRegex = Regex(
        """\s*[(\[](?:official\s+(?:music\s+)?(?:video|audio|lyric(?:s)?\s+video|visualizer)|music\s+video|lyric(?:s)?(?:\s+video)?|audio|visualizer|hd|4k|hq|explicit|clean|mv)[)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val trailingTopicRegex = Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE)
    private val dashSplitRegex = Regex("""\s+[-–—]\s+""")

    fun parseHtml(html: String): ImportResponse? {
        val match = initialDataPrefixRegex.find(html) ?: return null
        val jsonText = extractBalancedJsonPayload(html, match.range.last + 1) ?: return null
        val root = runCatching { json.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return null

        val rawTitle = root["metadata"]?.objOrNull()
            ?.get("playlistMetadataRenderer")?.objOrNull()
            ?.get("title")?.strOrNull()
            ?: root["header"]?.objOrNull()
                ?.get("playlistHeaderRenderer")?.objOrNull()
                ?.get("title")?.let(::extractTextRuns)
            ?: root["header"]?.objOrNull()
                ?.get("pageHeaderRenderer")?.objOrNull()
                ?.get("pageTitle")?.strOrNull()
            ?: ""
        val playlistName = rawTitle.trim().ifBlank { "YouTube Playlist" }

        val tracks = mutableListOf<ImportedTrack>()
        collectTracks(root, tracks)
        if (tracks.isEmpty()) return null
        return ImportResponse(name = playlistName, tracks = tracks)
    }

    private fun collectTracks(element: JsonElement, out: MutableList<ImportedTrack>) {
        when (element) {
            is JsonObject -> {
                element["playlistVideoRenderer"]?.objOrNull()?.let { renderer ->
                    parseClassicVideoRenderer(renderer)?.let(out::add)
                    return
                }
                element["playlistPanelVideoRenderer"]?.objOrNull()?.let { renderer ->
                    parseClassicVideoRenderer(renderer)?.let(out::add)
                    return
                }
                element["lockupViewModel"]?.objOrNull()?.let { lockup ->
                    parseLockupViewModel(lockup)?.let(out::add)
                    return
                }
                element["musicResponsiveListItemRenderer"]?.objOrNull()?.let { item ->
                    parseYtMusicItem(item)?.let(out::add)
                    return
                }
                for (child in element.values) {
                    collectTracks(child, out)
                }
            }
            is JsonArray -> {
                for (child in element) {
                    collectTracks(child, out)
                }
            }
            else -> Unit
        }
    }

    private fun buildYouTubeSourceAndArt(videoId: String?): Pair<String, String> {
        val clean = videoId?.trim().orEmpty()
        if (clean.isBlank()) return "" to ""
        return "https://www.youtube.com/watch?v=$clean" to "https://i.ytimg.com/vi/$clean/hqdefault.jpg"
    }

    private fun parseClassicVideoRenderer(obj: JsonObject): ImportedTrack? {
        val rawTitle = extractTextRuns(obj["title"]).orEmpty()
        if (rawTitle.isBlank() ||
            rawTitle.equals("[Deleted video]", ignoreCase = true) ||
            rawTitle.equals("[Private video]", ignoreCase = true)
        ) {
            return null
        }
        val rawChannel = extractTextRuns(obj["shortBylineText"])
            ?: extractTextRuns(obj["longBylineText"])
            ?: ""
        val durationSec = obj["lengthSeconds"]?.strOrNull()?.toDoubleOrNull()
            ?: parseDurationClock(extractTextRuns(obj["lengthText"]).orEmpty())
        val (title, artist) = normalizeYouTubeTrackMetadata(rawTitle, rawChannel)
        if (title.isBlank() || artist.isBlank()) return null
        val (sourceUrl, artworkUrl) = buildYouTubeSourceAndArt(obj["videoId"]?.strOrNull())
        return ImportedTrack(
            title = title,
            artist = artist,
            duration = durationSec,
            sourceUrl = sourceUrl,
            artworkUrl = artworkUrl
        )
    }

    private fun parseLockupViewModel(obj: JsonObject): ImportedTrack? {
        val meta = obj["metadata"]?.objOrNull()
            ?.get("lockupMetadataViewModel")?.objOrNull()
            ?: obj["lockupMetadataViewModel"]?.objOrNull()
            ?: return null
        val rawTitle = meta["title"]?.objOrNull()?.get("content")?.strOrNull().orEmpty()
        if (rawTitle.isBlank()) return null

        val rows = meta["metadata"]?.objOrNull()
            ?.get("contentMetadataViewModel")?.objOrNull()
            ?.get("metadataRows") as? JsonArray
        val rawChannel = rows?.firstOrNull()?.objOrNull()
            ?.get("metadataParts")?.let { it as? JsonArray }
            ?.firstOrNull()?.objOrNull()
            ?.get("text")?.objOrNull()
            ?.get("content")?.strOrNull()
            .orEmpty()

        val durationText = findFirstBadgeDuration(obj["contentImage"])
        val durationSec = parseDurationClock(durationText)
        val (title, artist) = normalizeYouTubeTrackMetadata(rawTitle, rawChannel)
        if (title.isBlank() || artist.isBlank()) return null
        val (sourceUrl, artworkUrl) = buildYouTubeSourceAndArt(obj["contentId"]?.strOrNull())
        return ImportedTrack(
            title = title,
            artist = artist,
            duration = durationSec,
            sourceUrl = sourceUrl,
            artworkUrl = artworkUrl
        )
    }

    private fun parseYtMusicItem(obj: JsonObject): ImportedTrack? {
        val flex = obj["flexColumns"] as? JsonArray ?: return null
        val rawTitle = flex.getOrNull(0)?.objOrNull()
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.objOrNull()
            ?.get("text")?.let(::extractTextRuns).orEmpty()
        val rawArtist = flex.getOrNull(1)?.objOrNull()
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.objOrNull()
            ?.get("text")?.let { runsObj ->
                val runs = (runsObj.objOrNull()?.get("runs") as? JsonArray).orEmpty()
                runs.firstOrNull()?.objOrNull()?.get("text")?.strOrNull() ?: extractTextRuns(runsObj)
            }.orEmpty()
        val fixed = obj["fixedColumns"] as? JsonArray
        val durationText = fixed?.firstOrNull()?.objOrNull()
            ?.get("musicResponsiveListItemFixedColumnRenderer")?.objOrNull()
            ?.get("text")?.let(::extractTextRuns).orEmpty()
        val (title, artist) = normalizeYouTubeTrackMetadata(rawTitle, rawArtist)
        if (title.isBlank() || artist.isBlank()) return null
        val videoId = obj["playlistItemData"]?.objOrNull()?.get("videoId")?.strOrNull()
            ?: obj["overlay"]?.objOrNull()
                ?.get("musicItemThumbnailOverlayRenderer")?.objOrNull()
                ?.get("content")?.objOrNull()
                ?.get("musicPlayButtonRenderer")?.objOrNull()
                ?.get("playNavigationEndpoint")?.objOrNull()
                ?.get("watchEndpoint")?.objOrNull()
                ?.get("videoId")?.strOrNull()
        val (sourceUrl, artworkUrl) = buildYouTubeSourceAndArt(videoId)
        return ImportedTrack(
            title = title,
            artist = artist,
            duration = parseDurationClock(durationText),
            sourceUrl = sourceUrl,
            artworkUrl = artworkUrl
        )
    }

    private fun findFirstBadgeDuration(element: JsonElement?): String {
        if (element == null) return ""
        val overlays = element.objOrNull()
            ?.get("thumbnailViewModel")?.objOrNull()
            ?.get("overlays") as? JsonArray ?: return ""
        for (ov in overlays) {
            val badges = ov.objOrNull()
                ?.get("thumbnailBottomOverlayViewModel")?.objOrNull()
                ?.get("badges") as? JsonArray ?: continue
            for (badge in badges) {
                val txt = badge.objOrNull()
                    ?.get("thumbnailBadgeViewModel")?.objOrNull()
                    ?.get("text")?.strOrNull()
                if (!txt.isNullOrBlank() && txt.contains(':')) return txt
            }
        }
        return ""
    }

    internal fun normalizeYouTubeTrackMetadata(rawTitle: String, rawChannel: String): Pair<String, String> {
        var cleanedTitle = rawTitle.replace(videoNoiseRegex, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val cleanedChannel = rawChannel.replace(trailingTopicRegex, "")
            .replace(Regex("\\s+"), " ")
            .trim()

        val splitMatch = dashSplitRegex.find(cleanedTitle)
        if (splitMatch != null) {
            val left = cleanedTitle.substring(0, splitMatch.range.first).trim()
            val right = cleanedTitle.substring(splitMatch.range.last + 1).trim()
            if (left.isNotBlank() && right.isNotBlank()) {
                return right to left
            }
        }
        return cleanedTitle to cleanedChannel
    }

    internal fun parseDurationClock(raw: String): Double {
        val parts = raw.trim().split(':').mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60L + parts[1]).toDouble()
            3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]).toDouble()
            else -> 0.0
        }
    }

    private fun extractTextRuns(el: JsonElement?): String? {
        val obj = el?.objOrNull() ?: return null
        obj["simpleText"]?.strOrNull()?.let { return it }
        val runs = obj["runs"] as? JsonArray ?: return null
        return runs.mapNotNull { it.objOrNull()?.get("text")?.strOrNull() }
            .joinToString("")
            .trim()
            .takeIf { it.isNotBlank() }
    }

    private fun JsonElement.objOrNull(): JsonObject? = this as? JsonObject
    private fun JsonElement.strOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull
}

/** Result of parsing SoundCloud hydration HTML before optional batch track ID hydration. */
data class SoundCloudParsedPage(
    val playlistName: String,
    val tracks: List<ImportedTrack>,
    val clientId: String? = null,
    val unresolvedTrackIds: List<Long> = emptyList()
)

/**
 * Parses public SoundCloud playlist, album/set, likes, and track HTML (`window.__sc_hydration`)
 * into [ImportedTrack] entries.
 */
object SoundCloudHtmlParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val hydrationPrefixRegex = Regex("""window\.__sc_hydration\s*=\s*(?=\[)""")
    private val dashSplitRegex = Regex("""\s+[-–—]\s+""")

    fun parsePage(html: String): SoundCloudParsedPage? {
        val match = hydrationPrefixRegex.find(html) ?: return null
        val jsonText = extractBalancedJsonPayload(html, match.range.last + 1) ?: return null
        val entries = runCatching { json.parseToJsonElement(jsonText).jsonArray }.getOrNull() ?: return null

        var clientId: String? = null
        var playlistTitle: String? = null
        val tracks = mutableListOf<ImportedTrack>()
        val unresolvedIds = mutableListOf<Long>()

        for (entry in entries) {
            val obj = entry as? JsonObject ?: continue
            val kind = (obj["hydratable"] as? JsonPrimitive)?.contentOrNull ?: continue
            val data = obj["data"] as? JsonObject ?: continue
            when (kind) {
                "apiClient" -> {
                    clientId = (data["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                }
                "playlist" -> {
                    playlistTitle = (data["title"] as? JsonPrimitive)?.contentOrNull?.trim()
                    val rawTracks = data["tracks"] as? JsonArray ?: continue
                    for (t in rawTracks) {
                        val tObj = t as? JsonObject ?: continue
                        val parsed = parseTrackObject(tObj)
                        if (parsed != null) {
                            tracks.add(parsed)
                        } else {
                            val id = (tObj["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                            if (id != null) unresolvedIds.add(id)
                        }
                    }
                }
                "sound" -> {
                    if (tracks.isEmpty()) {
                        parseTrackObject(data)?.let {
                            tracks.add(it)
                            if (playlistTitle.isNullOrBlank()) {
                                playlistTitle = it.title
                            }
                        }
                    }
                }
            }
        }

        if (tracks.isEmpty() && unresolvedIds.isEmpty()) return null
        return SoundCloudParsedPage(
            playlistName = playlistTitle?.takeIf { it.isNotBlank() } ?: "SoundCloud Playlist",
            tracks = tracks,
            clientId = clientId,
            unresolvedTrackIds = unresolvedIds
        )
    }

    fun parseHtml(html: String): ImportResponse? {
        val page = parsePage(html) ?: return null
        if (page.tracks.isEmpty()) return null
        return ImportResponse(name = page.playlistName, tracks = page.tracks)
    }

    fun parseTracksApiJson(jsonArrayText: String): List<ImportedTrack> {
        val arr = runCatching { json.parseToJsonElement(jsonArrayText).jsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { (it as? JsonObject)?.let(::parseTrackObject) }
    }

    internal fun parseTrackObject(obj: JsonObject): ImportedTrack? {
        val rawTitle = (obj["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (rawTitle.isBlank()) return null
        val publisherArtist = (obj["publisher_metadata"] as? JsonObject)
            ?.get("artist")
            ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            .orEmpty()
        val uploader = (obj["user"] as? JsonObject)
            ?.get("username")
            ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            .orEmpty()
        val rawArtist = publisherArtist.ifBlank { uploader }

        val splitMatch = dashSplitRegex.find(rawTitle)
        val (title, artist) = if (publisherArtist.isBlank() && splitMatch != null) {
            val left = rawTitle.substring(0, splitMatch.range.first).trim()
            val right = rawTitle.substring(splitMatch.range.last + 1).trim()
            if (left.isNotBlank() && right.isNotBlank()) right to left else rawTitle to rawArtist
        } else {
            rawTitle to rawArtist
        }
        if (title.isBlank() || artist.isBlank()) return null

        val rawDurationMs = (obj["duration"] as? JsonPrimitive)?.doubleOrNull
            ?: (obj["full_duration"] as? JsonPrimitive)?.doubleOrNull
            ?: 0.0
        val durationSec = if (rawDurationMs > 1000.0) rawDurationMs / 1000.0 else rawDurationMs
        val isrc = (obj["publisher_metadata"] as? JsonObject)
            ?.get("isrc")
            ?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            .orEmpty()
        val permalinkUrl = (obj["permalink_url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val rawArtwork = (obj["artwork_url"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: (obj["user"] as? JsonObject)?.get("avatar_url")?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            ?: ""
        val artworkUrl = rawArtwork.replace("-large.", "-t500x500.")
        return ImportedTrack(
            title = title,
            artist = artist,
            duration = durationSec,
            isrc = isrc,
            sourceUrl = permalinkUrl,
            artworkUrl = artworkUrl
        )
    }
}

/**
 * Matches unresolved external playlist metadata against Evi's search results using the same
 * title, artist, variant, duration, and ISRC scoring rules as evi.wtf.
 */
object PlaylistImportMatcher {
    private val diacriticsRegex = Regex("\\p{M}")
    private val nonAlnumRegex = Regex("[^\\p{L}\\p{N}]+")
    private val variantRegex = Regex(
        """\b(live|acoustic|instrumental|karaoke|demo|remix|slowed|sped up|nightcore|extended|radio edit)\b"""
    )
    private val explicitTagRegex = Regex(
        """\s*[(\[]\s*(?:(?:explicit|clean|edited|dirty)(?:\s+(?:version|edit))?|bonus(?:\s+track)?)\s*[)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val trailingExplicitRegex = Regex(
        """\s+[-–—]\s+(?:explicit|clean|edited)(?:\s+version)?\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val soundtrackTagRegex = Regex(
        """\s*[(\[]\s*(?:taken\s+)?from\b[^)\]]*\b(?:album|soundtrack|score|ost|motion\s+picture|film|movie|series|game|musical)\b[^)\]]*[)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val discPrefixRegex = Regex(
        """^\s*(?:section|disc|cd)[\s-]*\d+\s+[-–—]\s+""",
        RegexOption.IGNORE_CASE
    )
    private val prodTagRegex = Regex(
        """\s*[(\[]\s*(?:&|prod\.?\s|produced\s+by\b|prod\s+by\b)[^)\]]*[)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val collabParenRegex = Regex(
        """\s*[(\[]\s*(?!.*\b(?:live|acoustic|instrumental|karaoke|demo|remix|slowed|sped\s+up|nightcore|extended|radio\s+edit|pt\.?|part|vol\.?)\b)[^)\]]*(?:\s+[xX&/+]\s+|\s+feat(?:uring)?\b|\s+ft\.?\b)[^)\]]*[)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val inlineWithArtistRegex = Regex(
        """\s+\bw/\s*[^\s(\[]+(?:\s+[^\s(\[]+){0,2}(?=\s*[(\[]|$)""",
        RegexOption.IGNORE_CASE
    )
    private val featWordParenRegex = Regex(
        """\s*[(\[][^)\]]*\b(?:feat(?:uring)?|ft)\b\.?[^)\]]*[)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val withParenRegex = Regex(
        """\s*[(\[](?:feat(?:uring)?|ft\.?|with)\b[^)\]]*[)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val trailingFeatRegex = Regex(
        """\s+(?:feat(?:uring)?|ft\.?)\s+.*$""",
        RegexOption.IGNORE_CASE
    )
    private val trailingProdRegex = Regex(
        """\s+[-–—]\s+(?:prod\.?|produced\s+by)\s.*$""",
        RegexOption.IGNORE_CASE
    )
    private val remasterRegex = Regex(
        """\s*[-–—(\[]\s*(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?\s*[)\]]?$""",
        RegexOption.IGNORE_CASE
    )
    private val versionRegex = Regex(
        """\s*[-–—(\[]\s*(?:album|original|lp)\s+version\s*[)\]]?$""",
        RegexOption.IGNORE_CASE
    )
    private val targetArtistSplitRegex = Regex(
        """\s+(?:&|feat\.?|featuring|ft\.?|with|x)\s+|,\s*""",
        RegexOption.IGNORE_CASE
    )
    private val candidateFeatSplitRegex = Regex(
        """\s+(?:feat\.?|featuring|ft\.?)\s+""",
        RegexOption.IGNORE_CASE
    )
    private val candidateCoArtistSplitRegex = Regex(
        """\s+(?:&|with|x)\s+|,\s*""",
        RegexOption.IGNORE_CASE
    )
    private val primarySearchArtistSplitRegex = Regex(
        """\s*(?:&|,|\bfeat\.?|\bft\.?|\bx\b)\s*""",
        RegexOption.IGNORE_CASE
    )
    private val parenGroupRegex = Regex("""\s*[(\[]([^)\]]*)[)\]]""")
    private val parenLeadConnectorRegex = Regex("""^\s*(?:and|with|&)\s+""", RegexOption.IGNORE_CASE)
    private val trailingDashSuffixRegex = Regex("""\s+[-–—]\s+.*$""")
    private val anyParenBracketRegex = Regex("""\s*[(\[][^)\]]*[)\]]""")
    private val multiSpaceRegex = Regex("\\s+")

    internal fun normalizeText(value: String): String {
        val decomposed = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return diacriticsRegex.replace(decomposed, "")
            .replace('ı', 'i')
            .replace('’', '\'')
            .replace('‘', '\'')
            .let { nonAlnumRegex.replace(it, " ") }
            .trim()
    }

    internal fun normalizeTextJoinedApostrophes(value: String): String {
        val decomposed = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return diacriticsRegex.replace(decomposed, "")
            .replace('ı', 'i')
            .replace("'", "")
            .replace("’", "")
            .replace("‘", "")
            .let { nonAlnumRegex.replace(it, " ") }
            .trim()
    }

    internal fun normOrCompact(value: String): String =
        normalizeText(value).ifEmpty { multiSpaceRegex.replace(value.lowercase(Locale.ROOT), "") }

    internal fun extractVariantTags(title: String): String =
        variantRegex.findAll(normalizeText(title))
            .map { it.value }
            .distinct()
            .sorted()
            .joinToString("|")

    internal fun stripTitleDecorations(title: String): String {
        val stripped = title
            .let { discPrefixRegex.replace(it, "") }
            .let { explicitTagRegex.replace(it, "") }
            .let { trailingExplicitRegex.replace(it, "") }
            .let { soundtrackTagRegex.replace(it, "") }
            .let { prodTagRegex.replace(it, "") }
            .let { collabParenRegex.replace(it, "") }
            .let { featWordParenRegex.replace(it, "") }
            .let { withParenRegex.replace(it, "") }
            .let { trailingFeatRegex.replace(it, "") }
            .let { trailingProdRegex.replace(it, "") }
            .let { inlineWithArtistRegex.replace(it, "") }
            .let { remasterRegex.replace(it, "") }
            .let { versionRegex.replace(it, "") }
        return normalizeText(stripped)
    }

    internal fun stripTitleDecorationsJoined(title: String): String {
        val stripped = title
            .let { discPrefixRegex.replace(it, "") }
            .let { explicitTagRegex.replace(it, "") }
            .let { trailingExplicitRegex.replace(it, "") }
            .let { soundtrackTagRegex.replace(it, "") }
            .let { prodTagRegex.replace(it, "") }
            .let { collabParenRegex.replace(it, "") }
            .let { featWordParenRegex.replace(it, "") }
            .let { withParenRegex.replace(it, "") }
            .let { trailingFeatRegex.replace(it, "") }
            .let { trailingProdRegex.replace(it, "") }
            .let { inlineWithArtistRegex.replace(it, "") }
            .let { remasterRegex.replace(it, "") }
            .let { versionRegex.replace(it, "") }
        return normalizeTextJoinedApostrophes(stripped)
    }

    /** Scores how accurately [candidate] matches [target]; 0 means the candidate is rejected. */
    fun scoreMatch(target: ImportedTrack, candidate: Song): Int {
        val targetArtist = target.resolvedArtist
        if (candidate.id.isBlank() ||
            candidate.url.isBlank() ||
            targetArtist.isBlank() ||
            candidate.artist.isBlank() ||
            target.title.isBlank() ||
            candidate.title.isBlank()
        ) {
            return 0
        }
        if (extractVariantTags(target.title) != extractVariantTags(candidate.title)) return 0

        val targetArtists = if (target.artists.isNotEmpty()) {
            target.artists
        } else {
            targetArtist.split(targetArtistSplitRegex)
        }
        val candidateMainArtist = normOrCompact(candidate.artist)
        val primaryTargetArtist = normOrCompact(targetArtists.firstOrNull().orEmpty())
        val candidateLead = candidate.artist.split(candidateFeatSplitRegex).firstOrNull().orEmpty()
        val candidateParts = (
            candidateLead.split(candidateCoArtistSplitRegex) +
                candidateLead.split(Regex(",\\s*"))
            ).map(::normOrCompact)

        val targetIsrc = target.resolvedIsrc
        val sameIsrc = targetIsrc.isNotEmpty() && targetIsrc == candidate.resolvedIsrc
        val durationDiff = if (target.duration > 0.0 && candidate.duration > 0.0) {
            abs(target.duration - candidate.duration)
        } else {
            0.0
        }

        if (primaryTargetArtist.isEmpty() ||
            (candidateMainArtist != primaryTargetArtist && !candidateParts.contains(primaryTargetArtist))
        ) {
            // Allow tightly verified SoundCloud/community reupload matches when duration matches within 5s
            // AND either the artist + title both appear inside `candidate.title` ("Artist - Title") or
            // the full title including producer tag matches verbatim.
            val candTitleNorm = normalizeText(candidate.title)
            val targetTitleClean = stripTitleDecorations(target.title)
            val tightDuration = target.duration > 0.0 && candidate.duration > 0.0 && durationDiff <= 5.0
            val artistAndTitleInCandTitle = targetTitleClean.isNotEmpty() &&
                candTitleNorm.contains(primaryTargetArtist) &&
                candTitleNorm.contains(targetTitleClean)
            val targetHasProdTag = prodTagRegex.containsMatchIn(target.title)
            val fullTitleVerbatimWithProd = targetHasProdTag &&
                normalizeText(target.title).let { normFull ->
                    normFull.isNotEmpty() && normFull == candTitleNorm
                }
            if ((tightDuration || sameIsrc) && (artistAndTitleInCandTitle || fullTitleVerbatimWithProd)) {
                return 85 + (if (sameIsrc) 180 else 0) + (if (durationDiff <= 2.0) 10 else 0)
            }
            return 0
        }

        val knownArtists = (targetArtists.map(::normOrCompact) + candidateParts)
            .filter { it.isNotEmpty() }
            .toSet()

        fun stripCoArtistParens(rawTitle: String): String =
            parenGroupRegex.replace(rawTitle) { match ->
                val inner = normOrCompact(parenLeadConnectorRegex.replace(match.groupValues[1], ""))
                if (inner in knownArtists) "" else match.value
            }

        val tDecorated = stripTitleDecorations(stripCoArtistParens(target.title))
        val cDecorated = stripTitleDecorations(stripCoArtistParens(candidate.title))
        val tJoined = stripTitleDecorationsJoined(stripCoArtistParens(target.title))
        val cJoined = stripTitleDecorationsJoined(stripCoArtistParens(candidate.title))

        if (tDecorated != cDecorated && tJoined != cJoined && !sameIsrc) {
            return 0
        }

        if (durationDiff > 12.0 && !sameIsrc) return 0

        return 100 +
            (if (sameIsrc) 180 else 0) +
            (if (candidateMainArtist == primaryTargetArtist) 20 else 0) +
            (if (durationDiff <= 3.0) 10 else 0) +
            (if (target.album.isNotBlank() && normalizeText(target.album) == normalizeText(candidate.album)) 5 else 0)
    }

    /** Returns the highest-scoring catalog match for [target], or null when none qualifies. */
    fun bestImportMatch(target: ImportedTrack, candidates: List<Song>): Song? {
        var best: Song? = null
        var bestScore = 0
        for (candidate in candidates) {
            val score = scoreMatch(target, candidate)
            if (score > bestScore) {
                best = candidate
                bestScore = score
            }
        }
        return best
    }

    /** Removes duplicate or equivalent versions of the same track while preserving playlist order. */
    fun dedupeImportSongs(songs: List<Song>): List<Song> {
        val seenIds = HashSet<String>()
        val byNormalizedTitle = HashMap<String, MutableList<Song>>()
        val out = ArrayList<Song>(songs.size)

        for (song in songs) {
            if (song.id.isBlank() || song.id in seenIds) continue
            val key = stripTitleDecorations(song.title)
            val existingForTitle = byNormalizedTitle.getOrPut(key) { mutableListOf() }
            val asTarget = ImportedTrack(
                title = song.title,
                artist = song.artist,
                duration = song.duration,
                isrc = song.isrc,
                externalIds = song.externalIds
            )
            val isDuplicate = existingForTitle.any { existing ->
                existing.id == song.id || scoreMatch(asTarget, existing) > 0
            }
            if (!isDuplicate) {
                seenIds.add(song.id)
                existingForTitle.add(song)
                out.add(song)
            }
        }
        return out
    }

    private data class TrackAttempt(
        val song: Song?,
        val failed: Boolean
    )

    /**
     * Resolves all [tracks] against Evi's catalog using bounded concurrency, polite request pacing,
     * multi-variant queries, artist catalog seeding, and automatic retries for soft-dropped/429 responses.
     */
    suspend fun matchTracks(
        tracks: List<ImportedTrack>,
        searchFn: suspend (String) -> List<Song>,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
        concurrency: Int = 2,
        retryPassDelayMs: Long = 3_000L,
        serverBackoffMs: List<Long> = listOf(1_500L, 3_500L),
        rateLimitDefaultWaitMs: Long = 3_000L,
        maxRateLimitWaitMs: Long = 10_000L,
        maxRateLimitAttempts: Int = 3,
        maxJitterMs: Long = 1_000L,
        pacingDelayMs: Long = 0L,
        forceSearchFn: (suspend (String) -> List<Song>)? = null,
        artistCatalogFn: (suspend (String) -> List<Song>)? = null,
        onRetryProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): List<Song> = matchTracksDetailed(
        tracks = tracks,
        searchFn = searchFn,
        onProgress = onProgress,
        concurrency = concurrency,
        retryPassDelayMs = retryPassDelayMs,
        serverBackoffMs = serverBackoffMs,
        rateLimitDefaultWaitMs = rateLimitDefaultWaitMs,
        maxRateLimitWaitMs = maxRateLimitWaitMs,
        maxRateLimitAttempts = maxRateLimitAttempts,
        maxJitterMs = maxJitterMs,
        pacingDelayMs = pacingDelayMs,
        forceSearchFn = forceSearchFn,
        artistCatalogFn = artistCatalogFn,
        onRetryProgress = onRetryProgress
    ).matchedSongs

    /**
     * Resolves all [tracks] against Evi's catalog and returns both deduplicated [Song] matches
     * and deduplicated unmatched [ImportedTrack] entries (retaining [ImportedTrack.sourceUrl]
     * for on-device `yt-dlp` fallback).
     */
    suspend fun matchTracksDetailed(
        tracks: List<ImportedTrack>,
        searchFn: suspend (String) -> List<Song>,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
        concurrency: Int = 2,
        retryPassDelayMs: Long = 3_000L,
        serverBackoffMs: List<Long> = listOf(1_500L, 3_500L),
        rateLimitDefaultWaitMs: Long = 3_000L,
        maxRateLimitWaitMs: Long = 10_000L,
        maxRateLimitAttempts: Int = 3,
        maxJitterMs: Long = 1_000L,
        pacingDelayMs: Long = 0L,
        forceSearchFn: (suspend (String) -> List<Song>)? = null,
        artistCatalogFn: (suspend (String) -> List<Song>)? = null,
        onRetryProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): PlaylistTrackMatchOutput {
        if (tracks.isEmpty()) return PlaylistTrackMatchOutput(emptyList(), emptyList())
        val total = tracks.size
        val attempts = arrayOfNulls<TrackAttempt>(total)
        val completedCount = AtomicInteger(0)
        val nextIndex = AtomicInteger(0)
        val catalogLock = Any()
        val discoveredCatalog = ArrayList<Song>()
        val discoveredIds = HashSet<String>()
        val fetchedArtistIds = java.util.Collections.synchronizedSet(HashSet<String>())
        val consecutiveRateLimited = AtomicInteger(0)
        val rateLimitCooldownTripped = AtomicBoolean(false)

        fun addToCatalog(songs: List<Song>) {
            synchronized(catalogLock) {
                for (s in songs) {
                    if (s.id.isNotBlank() && discoveredIds.add(s.id)) {
                        discoveredCatalog.add(s)
                    }
                }
            }
        }

        suspend fun seedArtistCatalogIfNeeded(matchedSong: Song) {
            val fetcher = artistCatalogFn ?: return
            if (rateLimitCooldownTripped.get() || fetchedArtistIds.size >= 4) return
            val artistId = matchedSong.artistId.trim()
            if (artistId.isBlank() || !fetchedArtistIds.add(artistId)) return
            val songs = runCatching { fetcher(artistId) }.getOrDefault(emptyList())
            if (songs.isNotEmpty()) addToCatalog(songs)
        }

        fun checkLocalCatalog(track: ImportedTrack): Song? {
            val snapshot = synchronized(catalogLock) { discoveredCatalog.toList() }
            return if (snapshot.isEmpty()) null else bestImportMatch(track, snapshot)
        }

        data class SearchCallResult(
            val songs: List<Song>? = null,
            val rateLimited: Boolean = false
        )

        suspend fun searchWithBackoff(query: String, bypassCache: Boolean): SearchCallResult {
            var rateLimitAttempts = 0
            var serverAttempts = 0
            val runner = if (bypassCache && forceSearchFn != null) forceSearchFn else searchFn
            while (true) {
                currentCoroutineContext().ensureActive()
                try {
                    if (pacingDelayMs > 0L) delay(pacingDelayMs)
                    val res = runner(query)
                    consecutiveRateLimited.set(0)
                    if (res.isNotEmpty()) addToCatalog(res)
                    return SearchCallResult(songs = res, rateLimited = false)
                } catch (err: ApiHttpException) {
                    if (err.code == 429) {
                        if (rateLimitAttempts < maxRateLimitAttempts) {
                            rateLimitAttempts++
                            val rawRetryMs = err.retryAfterSeconds?.takeIf { it > 0L }?.times(1000L)
                            val baseWait = rawRetryMs?.coerceAtMost(maxRateLimitWaitMs) ?: rateLimitDefaultWaitMs
                            val jitter = if (maxJitterMs > 0L) Random.nextLong(maxJitterMs) else 0L
                            delay(baseWait + jitter)
                            continue
                        }
                        return SearchCallResult(songs = null, rateLimited = true)
                    }
                    if (err.code >= 500 && serverAttempts < serverBackoffMs.size) {
                        val jitter = if (maxJitterMs > 0L) Random.nextLong(minOf(1_000L, maxJitterMs)) else 0L
                        delay(serverBackoffMs[serverAttempts++] + jitter)
                        continue
                    }
                    return SearchCallResult(songs = null, rateLimited = false)
                } catch (_: IOException) {
                    if (serverAttempts < serverBackoffMs.size) {
                        val jitter = if (maxJitterMs > 0L) Random.nextLong(minOf(1_000L, maxJitterMs)) else 0L
                        delay(serverBackoffMs[serverAttempts++] + jitter)
                        continue
                    }
                    return SearchCallResult(songs = null, rateLimited = false)
                }
            }
        }

        suspend fun matchSingle(track: ImportedTrack, isRetryPass: Boolean): TrackAttempt {
            checkLocalCatalog(track)?.let { localHit ->
                return TrackAttempt(localHit, failed = false)
            }

            // Fast-path valid server pre-matches returned by `/api/import` without extra `/api/search` calls.
            val preMatched = track.song?.takeIf {
                it.id.isNotBlank() && it.url.isNotBlank() && scoreMatch(track, it) > 0
            }
            if (preMatched != null) {
                seedArtistCatalogIfNeeded(preMatched)
                return TrackAttempt(preMatched, failed = false)
            }

            if (rateLimitCooldownTripped.get()) {
                return TrackAttempt(song = null, failed = true)
            }

            val primaryArtist = track.resolvedArtist
                .split(primarySearchArtistSplitRegex)
                .firstOrNull()
                ?.trim()
                .orEmpty()
            val simplifiedTitle = track.title
                .let { anyParenBracketRegex.replace(it, " ") }
                .let { trailingDashSuffixRegex.replace(it, "") }
                .let { inlineWithArtistRegex.replace(it, "") }
                .let { multiSpaceRegex.replace(it, " ") }
                .trim()

            val queries = buildList {
                if (isRetryPass) {
                    if (primaryArtist.isNotBlank() && simplifiedTitle.isNotBlank()) {
                        add("$primaryArtist $simplifiedTitle")
                    }
                    if (simplifiedTitle.isNotBlank() &&
                        (simplifiedTitle.contains(' ') || simplifiedTitle.length >= 4)
                    ) {
                        add(simplifiedTitle)
                    }
                    if (isEmpty() && track.title.isNotBlank()) add(track.title.trim())
                } else {
                    // Clean title + primary artist avoids upstream search poisoning by "(Prod. ...)" tags
                    if (simplifiedTitle.isNotBlank() || primaryArtist.isNotBlank()) {
                        add("$simplifiedTitle $primaryArtist".trim())
                    }
                }
            }.distinct().filter { it.isNotBlank() }

            var anyNetworkError = false
            var anyRateLimited = false
            for (q in queries) {
                val res = searchWithBackoff(q, bypassCache = isRetryPass)
                if (res.songs == null) {
                    anyNetworkError = true
                    if (res.rateLimited) {
                        anyRateLimited = true
                        if (consecutiveRateLimited.incrementAndGet() >= 3) {
                            rateLimitCooldownTripped.set(true)
                        }
                        break
                    }
                    continue
                }
                val match = bestImportMatch(track, res.songs)
                if (match != null) {
                    seedArtistCatalogIfNeeded(match)
                    return TrackAttempt(match, failed = false)
                }
            }

            val fallbackPreMatched = track.song?.takeIf { it.id.isNotBlank() && it.url.isNotBlank() }
            if (fallbackPreMatched != null && !anyRateLimited) {
                seedArtistCatalogIfNeeded(fallbackPreMatched)
                return TrackAttempt(fallbackPreMatched, failed = false)
            }
            return TrackAttempt(song = null, failed = anyNetworkError)
        }

        coroutineScope {
            val workerCount = concurrency.coerceIn(1, total)
            (0 until workerCount).map {
                async {
                    while (true) {
                        val index = nextIndex.getAndIncrement()
                        if (index >= total) break
                        attempts[index] = matchSingle(tracks[index], isRetryPass = false)
                        onProgress(completedCount.incrementAndGet(), total)
                    }
                }
            }.awaitAll()
        }

        val failedIndices = attempts.indices.filter { attempts[it]?.song == null }
        if (failedIndices.isNotEmpty() && !rateLimitCooldownTripped.get()) {
            if (retryPassDelayMs > 0L) delay(retryPassDelayMs)
            val retryTotal = failedIndices.size
            val retryDone = AtomicInteger(0)
            val retryCursor = AtomicInteger(0)
            onRetryProgress(0, retryTotal)
            coroutineScope {
                val retryWorkers = minOf(1, retryTotal)
                (0 until retryWorkers).map {
                    async {
                        while (true) {
                            val cursor = retryCursor.getAndIncrement()
                            if (cursor >= retryTotal) break
                            val trackIdx = failedIndices[cursor]
                            if (pacingDelayMs > 0L && !rateLimitCooldownTripped.get()) delay(pacingDelayMs / 2L)
                            attempts[trackIdx] = matchSingle(tracks[trackIdx], isRetryPass = true)
                            onRetryProgress(retryDone.incrementAndGet(), retryTotal)
                        }
                    }
                }.awaitAll()
            }
        }

        val matchedSongs = dedupeImportSongs(attempts.mapNotNull { it?.song })
        val matchedTitleKeys = matchedSongs
            .map { stripTitleDecorations(it.title) }
            .filter { it.isNotBlank() }
            .toHashSet()
        val seenUnmatchedKeys = HashSet<String>()
        val unmatchedTracks = buildList<ImportedTrack> {
            for (i in tracks.indices) {
                if (attempts[i]?.song != null) continue
                val track = tracks[i]
                val titleKey = stripTitleDecorations(track.title)
                if (titleKey.isNotBlank() && titleKey in matchedTitleKeys) continue
                val dedupeKey = track.sourceUrl.takeIf { it.isNotBlank() }
                    ?: "$titleKey|${normalizeText(track.resolvedArtist)}"
                if (seenUnmatchedKeys.add(dedupeKey)) {
                    add(track)
                }
            }
        }
        return PlaylistTrackMatchOutput(
            matchedSongs = matchedSongs,
            unmatchedTracks = unmatchedTracks
        )
    }
}
