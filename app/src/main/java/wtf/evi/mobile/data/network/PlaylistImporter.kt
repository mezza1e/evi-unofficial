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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.random.Random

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
 * Result of resolving and deduplicating imported playlist tracks against Evi's search catalog.
 */
data class ImportMatchResult(
    val playlistName: String,
    val matchedSongs: List<Song>,
    val totalTracks: Int,
    val unmatchedCount: Int,
    val warning: String? = null
)

/**
 * Live progress updates reported while reading a playlist URL and matching tracks.
 */
sealed interface ImportProgress {
    data object Reading : ImportProgress
    data class Matching(val completed: Int, val total: Int) : ImportProgress
    data class Saving(val matched: Int, val total: Int) : ImportProgress
}

/**
 * Extracts, canonicalizes, and parses Spotify share links (`open.spotify.com`, `spotify:` URIs,
 * `/intl-xx/` localized links, `/embed/` links, and `spotify.link` / `spoti.fi` shortlinks).
 */
object SpotifyUrlHelper {
    private val embeddedLinkRegex = Regex("""(https?://\S+|spotify:[A-Za-z]+:[A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
    private val spotifyUriRegex = Regex("""^spotify:(playlist|album|track):([A-Za-z0-9]+)$""", RegexOption.IGNORE_CASE)
    private val spotifyPathRegex = Regex("""^/(?:embed/)?(?:intl-[^/]+/)?(playlist|album|track)/([A-Za-z0-9]+)/?$""", RegexOption.IGNORE_CASE)
    private val spotifyHosts = setOf("open.spotify.com", "play.spotify.com")
    private val shortLinkHosts = setOf("spotify.link", "spoti.fi", "spotify.app.link")

    /** Extracts the primary URL or Spotify URI from clipboard/share-sheet text. */
    fun extractUrl(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return ""
        val firstToken = trimmed.split(Regex("\\s+")).firstOrNull().orEmpty()
        if (firstToken.startsWith("http://", ignoreCase = true) ||
            firstToken.startsWith("https://", ignoreCase = true) ||
            firstToken.startsWith("spotify:", ignoreCase = true)
        ) {
            return firstToken.trimEnd(',', '.', ';', ')', ']')
        }
        return embeddedLinkRegex.find(trimmed)?.value?.trimEnd(',', '.', ';', ')', ']') ?: trimmed
    }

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
    fun normalizeUrl(rawInput: String): String {
        val extracted = extractUrl(rawInput)
        return parseSpotifyResource(extracted)?.canonicalUrl ?: extracted
    }

    /**
     * Resolves mobile Spotify shortlinks via [resolveRedirect] and canonicalizes Spotify links
     * before sending to `/api/import`.
     */
    suspend fun canonicalizeForImport(
        rawInput: String,
        resolveRedirect: suspend (String) -> String
    ): String {
        val extracted = extractUrl(rawInput)
        val resolved = if (isSpotifyShortLink(extracted)) {
            runCatching { resolveRedirect(extracted) }.getOrDefault(extracted)
        } else {
            extracted
        }
        return normalizeUrl(resolved)
    }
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
        """\s*[(\[]\s*(?:&|prod\.?\s|produced\s+by\b)[^)\]]*[)\]]""",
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
            .let { featWordParenRegex.replace(it, "") }
            .let { withParenRegex.replace(it, "") }
            .let { trailingFeatRegex.replace(it, "") }
            .let { trailingProdRegex.replace(it, "") }
            .let { remasterRegex.replace(it, "") }
            .let { versionRegex.replace(it, "") }
        return normalizeText(stripped)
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

        if (primaryTargetArtist.isEmpty() ||
            (candidateMainArtist != primaryTargetArtist && !candidateParts.contains(primaryTargetArtist))
        ) {
            return 0
        }

        val targetIsrc = target.resolvedIsrc
        val sameIsrc = targetIsrc.isNotEmpty() && targetIsrc == candidate.resolvedIsrc
        val knownArtists = (targetArtists.map(::normOrCompact) + candidateParts)
            .filter { it.isNotEmpty() }
            .toSet()

        fun stripCoArtistParens(rawTitle: String): String =
            parenGroupRegex.replace(rawTitle) { match ->
                val inner = normOrCompact(parenLeadConnectorRegex.replace(match.groupValues[1], ""))
                if (inner in knownArtists) "" else match.value
            }

        if (stripTitleDecorations(stripCoArtistParens(target.title)) !=
            stripTitleDecorations(stripCoArtistParens(candidate.title)) &&
            !sameIsrc
        ) {
            return 0
        }

        val durationDiff = if (target.duration > 0.0 && candidate.duration > 0.0) {
            abs(target.duration - candidate.duration)
        } else {
            0.0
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
     * Resolves all [tracks] against Evi's catalog using bounded concurrency and rate-limit retries,
     * reporting completed track counts through [onProgress].
     */
    suspend fun matchTracks(
        tracks: List<ImportedTrack>,
        searchFn: suspend (String) -> List<Song>,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
        concurrency: Int = 6,
        retryPassDelayMs: Long = 3_000L,
        serverBackoffMs: List<Long> = listOf(2_000L, 5_000L, 10_000L, 20_000L),
        rateLimitDefaultWaitMs: Long = 5_000L,
        maxJitterMs: Long = 1_500L
    ): List<Song> {
        if (tracks.isEmpty()) return emptyList()
        val total = tracks.size
        val attempts = arrayOfNulls<TrackAttempt>(total)
        val completedCount = AtomicInteger(0)
        val nextIndex = AtomicInteger(0)

        suspend fun searchWithBackoff(query: String): List<Song>? {
            var rateLimitAttempts = 0
            var serverAttempts = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                try {
                    return searchFn(query)
                } catch (err: ApiHttpException) {
                    if (err.code == 429 && rateLimitAttempts < 30) {
                        rateLimitAttempts++
                        val baseWait = (err.retryAfterSeconds?.takeIf { it > 0L }?.times(1000L))
                            ?: rateLimitDefaultWaitMs
                        val jitter = if (maxJitterMs > 0L) Random.nextLong(maxJitterMs) else 0L
                        delay(baseWait + jitter)
                        continue
                    }
                    if (err.code >= 500 && serverAttempts < serverBackoffMs.size) {
                        val jitter = if (maxJitterMs > 0L) Random.nextLong(minOf(1_000L, maxJitterMs)) else 0L
                        delay(serverBackoffMs[serverAttempts++] + jitter)
                        continue
                    }
                    return null
                } catch (_: IOException) {
                    if (serverAttempts < serverBackoffMs.size) {
                        val jitter = if (maxJitterMs > 0L) Random.nextLong(minOf(1_000L, maxJitterMs)) else 0L
                        delay(serverBackoffMs[serverAttempts++] + jitter)
                        continue
                    }
                    return null
                }
            }
        }

        suspend fun matchSingle(track: ImportedTrack): TrackAttempt {
            val primaryQuery = "${track.title} ${track.resolvedArtist}".trim()
            val primaryResults = if (primaryQuery.isNotBlank()) searchWithBackoff(primaryQuery) else emptyList()
            val primaryMatch = primaryResults?.let { bestImportMatch(track, it) }
            if (primaryMatch != null) return TrackAttempt(primaryMatch, failed = false)

            val primaryArtist = track.resolvedArtist
                .split(primarySearchArtistSplitRegex)
                .firstOrNull()
                ?.trim()
                .orEmpty()
            val simplifiedTitle = track.title
                .let { anyParenBracketRegex.replace(it, " ") }
                .let { trailingDashSuffixRegex.replace(it, "") }
                .let { multiSpaceRegex.replace(it, " ") }
                .trim()
            val fallbackQuery = "$simplifiedTitle $primaryArtist".trim()

            var fallbackResults: List<Song>? = null
            var fallbackRan = false
            var fallbackMatch: Song? = null
            if (fallbackQuery.isNotBlank() && fallbackQuery != primaryQuery) {
                fallbackRan = true
                fallbackResults = searchWithBackoff(fallbackQuery)
                fallbackMatch = fallbackResults?.let { bestImportMatch(track, it) }
            }

            val preMatched = fallbackMatch
                ?: track.song?.takeIf { it.id.isNotBlank() && it.url.isNotBlank() }
            return TrackAttempt(
                song = preMatched,
                failed = preMatched == null && primaryResults == null && (!fallbackRan || fallbackResults == null)
            )
        }

        coroutineScope {
            val workerCount = concurrency.coerceIn(1, total)
            (0 until workerCount).map {
                async {
                    while (true) {
                        val index = nextIndex.getAndIncrement()
                        if (index >= total) break
                        attempts[index] = matchSingle(tracks[index])
                        onProgress(completedCount.incrementAndGet(), total)
                    }
                }
            }.awaitAll()
        }

        val failedIndices = attempts.indices.filter { attempts[it]?.failed == true }
        if (failedIndices.isNotEmpty()) {
            if (retryPassDelayMs > 0L) delay(retryPassDelayMs)
            val retryCursor = AtomicInteger(0)
            coroutineScope {
                val retryWorkers = minOf(2, failedIndices.size)
                (0 until retryWorkers).map {
                    async {
                        while (true) {
                            val cursor = retryCursor.getAndIncrement()
                            if (cursor >= failedIndices.size) break
                            val trackIdx = failedIndices[cursor]
                            attempts[trackIdx] = matchSingle(tracks[trackIdx])
                        }
                    }
                }.awaitAll()
            }
        }

        return dedupeImportSongs(attempts.mapNotNull { it?.song })
    }
}
