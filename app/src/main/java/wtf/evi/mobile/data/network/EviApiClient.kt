package wtf.evi.mobile.data.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import wtf.evi.mobile.data.model.Album
import wtf.evi.mobile.data.model.AlbumDetailResponse
import wtf.evi.mobile.data.model.ApiErrorBody
import wtf.evi.mobile.data.model.Artist
import wtf.evi.mobile.data.model.ArtistArtResponse
import wtf.evi.mobile.data.model.ArtistDetailResponse
import wtf.evi.mobile.data.model.AuthMeResponse
import wtf.evi.mobile.data.model.EVI_BASE_URL
import wtf.evi.mobile.data.model.FlairDef
import wtf.evi.mobile.data.model.FlairsResponse
import wtf.evi.mobile.data.model.FollowsResponse
import wtf.evi.mobile.data.model.FriendActionResponse
import wtf.evi.mobile.data.model.FriendItem
import wtf.evi.mobile.data.model.FriendSuggestion
import wtf.evi.mobile.data.model.FriendSuggestionsResponse
import wtf.evi.mobile.data.model.FriendsResponse
import wtf.evi.mobile.data.model.HistoryEntry
import wtf.evi.mobile.data.model.HistoryResponse
import wtf.evi.mobile.data.model.ImportResponse
import wtf.evi.mobile.data.model.LikesResponse
import wtf.evi.mobile.data.model.LyricsResponse
import wtf.evi.mobile.data.model.Mix
import wtf.evi.mobile.data.model.MixesResponse
import wtf.evi.mobile.data.model.NewReleasesResponse
import wtf.evi.mobile.data.model.Playlist
import wtf.evi.mobile.data.model.PlaylistSingleResponse
import wtf.evi.mobile.data.model.PlaylistsResponse
import wtf.evi.mobile.data.model.ProfileResponse
import wtf.evi.mobile.data.model.SearchResponse
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.model.SongsResponse
import wtf.evi.mobile.data.model.TicketPollResponse
import wtf.evi.mobile.data.model.TicketResponse
import wtf.evi.mobile.data.model.TrendingResponse
import wtf.evi.mobile.data.model.WeeklyPlaylist
import wtf.evi.mobile.data.model.WeeklyResponse
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Calendar
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

class EviApiClient(
    private val httpClient: OkHttpClient,
    private val cookieJar: SessionCookieJar,
    private val baseUrl: String = EVI_BASE_URL
) {
    private val importHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .readTimeout(90, TimeUnit.SECONDS)
            .build()
    }

    private val searchHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    // Never forward Evi session cookies to third-party domains when resolving shortlinks or public embeds.
    private val externalHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        encodeDefaults = true
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val albumCache = object : LinkedHashMap<String, AlbumDetailResponse>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AlbumDetailResponse>?): Boolean {
            return size > 64
        }
    }

    private val artistCache = object : LinkedHashMap<String, ArtistDetailResponse>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArtistDetailResponse>?): Boolean {
            return size > 64
        }
    }

    private val searchCache = object : LinkedHashMap<String, SearchResponse>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SearchResponse>?): Boolean {
            return size > 128
        }
    }

    fun clearCaches() {
        synchronized(albumCache) { albumCache.clear() }
        synchronized(artistCache) { artistCache.clear() }
        synchronized(searchCache) { searchCache.clear() }
    }

    private suspend inline fun <reified T> getJson(
        pathAndQuery: String,
        client: OkHttpClient = httpClient
    ): T {
        val url = if (pathAndQuery.startsWith("http")) pathAndQuery else "$baseUrl$pathAndQuery"
        val req = Request.Builder().url(url).get().build()
        return executeJson(req, client)
    }

    private suspend inline fun <reified T> postJson(
        path: String,
        body: JsonObject,
        client: OkHttpClient = httpClient
    ): T {
        val reqBody = json.encodeToString(JsonObject.serializer(), body).toRequestBody(jsonMediaType)
        val req = Request.Builder().url("$baseUrl$path").post(reqBody).build()
        return executeJson(req, client)
    }

    private suspend inline fun <reified T> executeJson(
        request: Request,
        client: OkHttpClient = httpClient
    ): T = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val parsedMessage = runCatching { json.decodeFromString<ApiErrorBody>(text) }
                    .getOrNull()
                    ?.let { it.error?.takeIf { msg -> msg.isNotBlank() } ?: it.message?.takeIf { msg -> msg.isNotBlank() } }
                val retryAfter = response.header("Retry-After")?.trim()?.toLongOrNull()
                throw ApiHttpException(
                    code = response.code,
                    message = parsedMessage ?: text.ifBlank { "HTTP ${response.code}" },
                    retryAfterSeconds = retryAfter
                )
            }
            json.decodeFromString<T>(text)
        }
    }

    private suspend fun postFireAndForget(path: String, body: JsonObject) {
        withContext(Dispatchers.IO) {
            runCatching {
                val reqBody = json.encodeToString(JsonObject.serializer(), body).toRequestBody(jsonMediaType)
                val req = Request.Builder().url("$baseUrl$path").post(reqBody).build()
                httpClient.newCall(req).execute().close()
            }
        }
    }

    // --- Auth ---

    suspend fun createTicket(): TicketResponse = postJson("/api/auth/ticket", buildJsonObject {})

    suspend fun pollTicket(ticketId: String): TicketPollResponse {
        val url = "$baseUrl/api/auth/ticket".toHttpUrl().newBuilder()
            .addQueryParameter("id", ticketId)
            .build()
            .toString()
        val res = getJson<TicketPollResponse>(url)
        val token = res.session ?: res.token
        if (res.ok && !token.isNullOrBlank()) {
            cookieJar.setSessionToken(token)
        }
        return res
    }

    suspend fun getAuthMe(): AuthMeResponse = getJson("/api/auth/me")

    suspend fun logout() {
        postFireAndForget("/api/auth/logout", buildJsonObject {})
        cookieJar.clear()
    }

    // --- Catalog & Discovery ---

    suspend fun getTrending(): TrendingResponse = getJson("/api/catalog/trending")

    suspend fun getNewReleases(): List<Album> = getJson<NewReleasesResponse>("/api/new-releases").albums

    suspend fun search(query: String): SearchResponse {
        val q = query.trim().lowercase()
        synchronized(searchCache) {
            searchCache[q]?.let { return it }
        }
        val url = "$baseUrl/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("ranked", "1")
            .build()
            .toString()
        val res = getJson<SearchResponse>(url, searchHttpClient)
        synchronized(searchCache) {
            searchCache[q] = res
        }
        return res
    }

    /** Queries `/api/search?q=...` without swallowing HTTP 429/5xx errors or caching empty misses. */
    suspend fun searchForImport(query: String, bypassCache: Boolean = false): List<Song> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val cacheKey = "import:${trimmed.lowercase()}"
        if (!bypassCache) {
            synchronized(searchCache) {
                searchCache[cacheKey]?.takeIf { it.results.isNotEmpty() }?.let { return it.results }
            }
        }
        val url = "$baseUrl/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", trimmed)
            .build()
            .toString()
        val res = getJson<SearchResponse>(url, searchHttpClient)
        if (res.results.isNotEmpty()) {
            synchronized(searchCache) {
                searchCache[cacheKey] = res
            }
        }
        return res.results
    }

    /** Loads top tracks and up to 2 albums for a discovered catalog artist without flooding upstream. */
    suspend fun getArtistCatalogSongs(artistId: String): List<Song> {
        if (artistId.isBlank()) return emptyList()
        val detail = runCatching { getArtist(artistId) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Song>(detail.topSongs.size + 25)
        out.addAll(detail.topSongs)
        val albums = detail.albums.take(2)
        for ((idx, album) in albums.withIndex()) {
            if (album.id.isBlank()) continue
            if (idx > 0) kotlinx.coroutines.delay(150L)
            val albumSongs = runCatching { getAlbum(album.id).songs }.getOrDefault(emptyList())
            out.addAll(albumSongs)
        }
        return out.distinctBy { it.id }
    }

    suspend fun getAlbum(albumId: String): AlbumDetailResponse {
        synchronized(albumCache) {
            albumCache[albumId]?.let { return it }
        }
        val url = "$baseUrl/api/catalog/albums/$albumId".toHttpUrl().newBuilder()
            .addQueryParameter("song_limit", "100")
            .build()
            .toString()
        val res = getJson<AlbumDetailResponse>(url, searchHttpClient)
        synchronized(albumCache) {
            albumCache[albumId] = res
        }
        return res
    }

    suspend fun getArtist(artistId: String): ArtistDetailResponse {
        synchronized(artistCache) {
            artistCache[artistId]?.let { return it }
        }
        val url = "$baseUrl/api/catalog/artists/$artistId".toHttpUrl().newBuilder()
            .addQueryParameter("album_limit", "25")
            .build()
            .toString()
        val res = getJson<ArtistDetailResponse>(url, searchHttpClient)
        synchronized(artistCache) {
            artistCache[artistId] = res
        }
        return res
    }

    suspend fun getArtistArt(artistName: String): ArtistArtResponse {
        val url = "$baseUrl/api/artist-art".toHttpUrl().newBuilder()
            .addQueryParameter("artist", artistName)
            .build()
            .toString()
        return getJson(url)
    }

    suspend fun getMixes(): List<Mix> {
        val url = "$baseUrl/api/mixes".toHttpUrl().newBuilder()
            .addQueryParameter("day", currentDayKey())
            .build()
            .toString()
        return runCatching { getJson<MixesResponse>(url).mixes }.getOrDefault(emptyList())
    }

    suspend fun getMixSongs(index: Int): List<Song> {
        val url = "$baseUrl/api/mixes/$index".toHttpUrl().newBuilder()
            .addQueryParameter("day", currentDayKey())
            .build()
            .toString()
        return runCatching { getJson<SongsResponse>(url).songs }.getOrDefault(emptyList())
    }

    suspend fun getWeekly(kind: String): WeeklyPlaylist? {
        val refreshDay = if (kind == "radar") 5 else 1
        val url = "$baseUrl/api/weekly/$kind".toHttpUrl().newBuilder()
            .addQueryParameter("week", currentWeekKey(refreshDay))
            .build()
            .toString()
        return runCatching { getJson<WeeklyResponse>(url).playlist }.getOrNull()
    }

    suspend fun getRecommendations(): List<Song> {
        val url = "$baseUrl/api/recommend".toHttpUrl().newBuilder()
            .addQueryParameter("daypart", currentDaypart())
            .addQueryParameter("limit", "20")
            .build()
            .toString()
        return runCatching { getJson<SongsResponse>(url).songs }.getOrDefault(emptyList())
    }

    suspend fun getFlowSongs(
        songIds: List<String>,
        limit: Int = 14,
        excludeKnown: Boolean = true
    ): List<Song> {
        val ids = songIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return emptyList()
        val builder = "$baseUrl/api/flow".toHttpUrl().newBuilder()
            .addQueryParameter("songIds", ids.joinToString(","))
            .addQueryParameter("limit", limit.toString())
        if (!excludeKnown) {
            builder.addQueryParameter("excludeKnown", "0")
        }
        return runCatching { getJson<SongsResponse>(builder.build().toString()).songs }
            .getOrDefault(emptyList())
    }

    suspend fun getNextSongs(currentSong: Song, recentSongs: List<Song>): List<Song> {
        val url = "$baseUrl/api/next".toHttpUrl().newBuilder()
            .addQueryParameter("songId", currentSong.id)
            .addQueryParameter("artists", recentSongs.map { it.artistId }.filter { it.isNotBlank() }.distinct().joinToString(","))
            .addQueryParameter("artist", currentSong.artistId)
            .addQueryParameter("artistName", currentSong.artist)
            .addQueryParameter("title", currentSong.title)
            .addQueryParameter("duration", currentSong.duration.toInt().toString())
            .addQueryParameter("recent", recentSongs.takeLast(3).joinToString(",") { it.id })
            .addQueryParameter("daypart", currentDaypart())
            .addQueryParameter("limit", "6")
            .build()
            .toString()
        return runCatching { getJson<SongsResponse>(url).songs }.getOrDefault(emptyList())
    }

    suspend fun getLyrics(song: Song): LyricsResponse {
        val url = "$baseUrl/api/lyrics".toHttpUrl().newBuilder()
            .addQueryParameter("id", song.id)
            .addQueryParameter("title", song.title)
            .addQueryParameter("artist", song.artist)
            .addQueryParameter("duration", song.duration.toInt().toString())
            .build()
            .toString()
        return getJson(url)
    }

    // --- Library & User Actions ---

    suspend fun getLikes(): List<Song> =
        runCatching { getJson<LikesResponse>("/api/likes").likes }.getOrDefault(emptyList())

    suspend fun likeSong(song: Song) {
        val body = buildJsonObject {
            put("action", "like")
            put("song", songToJson(song))
        }
        postFireAndForget("/api/likes", body)
    }

    suspend fun unlikeSong(songId: String) {
        val body = buildJsonObject {
            put("action", "unlike")
            put("id", songId)
        }
        postFireAndForget("/api/likes", body)
    }

    suspend fun getPlaylists(): List<Playlist> =
        runCatching { getJson<PlaylistsResponse>("/api/playlists").playlists }.getOrDefault(emptyList())

    suspend fun createPlaylist(name: String, initialSongs: List<Song> = emptyList()): Playlist? {
        val id = UUID.randomUUID().toString()
        val body = buildJsonObject {
            put("action", "save")
            put("playlist", buildJsonObject {
                put("id", id)
                put("name", name.trim().ifBlank { "New Playlist" })
                put("songs", buildJsonArray { initialSongs.forEach { add(songToJson(it)) } })
            })
        }
        return postJson<PlaylistSingleResponse>("/api/playlists", body, importHttpClient).playlist
    }

    suspend fun renamePlaylist(playlist: Playlist, newName: String): Playlist? {
        val body = buildJsonObject {
            put("action", "save")
            put("playlist", buildJsonObject {
                put("id", playlist.id)
                put("name", newName.trim().ifBlank { playlist.name })
                put("songs", buildJsonArray { playlist.songs.forEach { add(songToJson(it)) } })
                put("revision", playlist.revision)
            })
        }
        return postJson<PlaylistSingleResponse>("/api/playlists", body).playlist
    }

    suspend fun addSongsToPlaylist(playlist: Playlist, songs: List<Song>): Playlist? {
        val body = buildJsonObject {
            put("action", "tracks")
            put("id", playlist.id)
            if (playlist.isShared && !playlist.ownerId.isNullOrBlank()) {
                put("ownerId", playlist.ownerId)
            }
            put("add", buildJsonArray { songs.forEach { add(songToJson(it)) } })
        }
        return postJson<PlaylistSingleResponse>("/api/playlists", body).playlist
    }

    suspend fun removeSongFromPlaylist(playlist: Playlist, songId: String): Playlist? {
        val body = buildJsonObject {
            put("action", "tracks")
            put("id", playlist.id)
            if (playlist.isShared && !playlist.ownerId.isNullOrBlank()) {
                put("ownerId", playlist.ownerId)
            }
            put("remove", buildJsonArray { add(JsonPrimitive(songId)) })
        }
        return postJson<PlaylistSingleResponse>("/api/playlists", body).playlist
    }

    suspend fun deletePlaylist(playlistId: String) {
        val body = buildJsonObject {
            put("action", "delete")
            put("id", playlistId)
        }
        postFireAndForget("/api/playlists", body)
    }

    suspend fun importPlaylist(url: String): ImportResponse {
        val body = buildJsonObject {
            put("url", url.trim())
        }
        return postJson("/api/import", body, importHttpClient)
    }

    /** Resolves Spotify/SoundCloud mobile shortlinks via redirects or HTML meta links. */
    suspend fun resolveShortLink(url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", EXTERNAL_BROWSER_USER_AGENT)
            .get()
            .build()
        externalHttpClient.newCall(req).execute().use { response ->
            val finalUrl = response.request.url.toString()
            if (SpotifyUrlHelper.parseSpotifyResource(finalUrl) != null) return@use finalUrl
            if (PlaylistUrlHelper.isSoundCloudUrl(finalUrl) && !finalUrl.contains("on.soundcloud.com")) {
                return@use finalUrl
            }
            val body = response.body?.string().orEmpty()
            val openMatch = Regex("""https://open\.spotify\.com/(?:intl-[^/"\s]+/)?(?:playlist|album|track)/[A-Za-z0-9]+""")
                .find(body)?.value
            if (openMatch != null) return@use openMatch
            val scMatch = Regex("""https://(?:m\.)?soundcloud\.com/[^\s"'<>]+""")
                .find(body)?.value
            scMatch ?: finalUrl
        }
    }

    /** Fetches and parses a public Spotify embed page when upstream `/api/import` cannot read a public link. */
    internal suspend fun fetchSpotifyEmbedUrl(embedUrl: String): ImportResponse? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(embedUrl)
            .header("User-Agent", EXTERNAL_BROWSER_USER_AGENT)
            .get()
            .build()
        externalHttpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val html = response.body?.string().orEmpty()
            SpotifyEmbedParser.parseHtml(html)
        }
    }

    /** Fetches and parses a public YouTube playlist page (`ytInitialData`) when `/api/import` returns no tracks. */
    internal suspend fun fetchYouTubePlaylistUrl(playlistUrl: String): ImportResponse? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(playlistUrl)
            .header("User-Agent", EXTERNAL_BROWSER_USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "SOCS=CAISNQgDEitib3FfaWRlbnRpdHlmcm9udGVuZHVpc2VydmVyXzIwMjMxMTE0LjA3X3AxGgJlbiADGgYIgJnPqwY; CONSENT=YES+cb")
            .get()
            .build()
        externalHttpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val html = response.body?.string().orEmpty()
            YouTubePlaylistParser.parseHtml(html)
        }
    }

    /** Fetches and parses a public SoundCloud set/track HTML page, hydrating stub track IDs if present. */
    internal suspend fun fetchSoundCloudPlaylistUrl(
        soundCloudUrl: String,
        soundCloudApiBaseUrl: String = "https://api-v2.soundcloud.com"
    ): ImportResponse? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(soundCloudUrl)
            .header("User-Agent", EXTERNAL_BROWSER_USER_AGENT)
            .get()
            .build()
        val parsedPage = externalHttpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return@withContext null
            val html = response.body?.string().orEmpty()
            SoundCloudHtmlParser.parsePage(html)
        } ?: return@withContext null

        val allTracks = parsedPage.tracks.toMutableList()
        val cid = parsedPage.clientId
        if (!cid.isNullOrBlank() && parsedPage.unresolvedTrackIds.isNotEmpty()) {
            for (batch in parsedPage.unresolvedTrackIds.chunked(50)) {
                val idsParam = batch.joinToString(",")
                val apiUrl = "${soundCloudApiBaseUrl.trimEnd('/')}/tracks?ids=$idsParam&client_id=$cid"
                val extra = runCatching {
                    val apiReq = Request.Builder()
                        .url(apiUrl)
                        .header("User-Agent", EXTERNAL_BROWSER_USER_AGENT)
                        .get()
                        .build()
                    externalHttpClient.newCall(apiReq).execute().use { resp ->
                        if (!resp.isSuccessful) emptyList()
                        else SoundCloudHtmlParser.parseTracksApiJson(resp.body?.string().orEmpty())
                    }
                }.getOrDefault(emptyList())
                allTracks.addAll(extra)
            }
        }
        if (allTracks.isEmpty()) return@withContext null
        ImportResponse(name = parsedPage.playlistName, tracks = allTracks)
    }

    /**
     * Full playlist import pipeline: normalizes Spotify, YouTube / YouTube Music, and SoundCloud links,
     * reads tracks from `/api/import` (falling back to public page metadata only when non-auth upstream
     * reading fails), and matches every track against Evi's search catalog.
     */
    suspend fun importPlaylistFromUrl(
        rawUrl: String,
        onProgress: (ImportProgress) -> Unit = {},
        spotifyEmbedBaseUrl: String = "https://open.spotify.com",
        youtubePlaylistBaseUrl: String = "https://www.youtube.com",
        soundCloudApiBaseUrl: String = "https://api-v2.soundcloud.com",
        soundCloudWebBaseUrl: String? = null,
        concurrency: Int = 1,
        retryPassDelayMs: Long = 1_500L,
        serverBackoffMs: List<Long> = listOf(1_500L, 3_500L),
        rateLimitDefaultWaitMs: Long = 3_000L,
        maxRateLimitWaitMs: Long = 10_000L,
        maxJitterMs: Long = 1_000L,
        pacingDelayMs: Long = if (retryPassDelayMs < 100L) 0L else 350L
    ): ImportMatchResult {
        onProgress(ImportProgress.Reading)
        val canonicalUrl = PlaylistUrlHelper.canonicalizeForImport(rawUrl, ::resolveShortLink)
        val spotifyResource = SpotifyUrlHelper.parseSpotifyResource(canonicalUrl)
        val ytListId = PlaylistUrlHelper.parseYouTubePlaylistId(canonicalUrl)
        val isSoundCloud = PlaylistUrlHelper.isSoundCloudUrl(canonicalUrl)

        var importError: Throwable? = null
        var imported = try {
            importPlaylist(canonicalUrl)
        } catch (err: ApiHttpException) {
            if (err.code == 401 || err.code == 403) throw err
            importError = err
            null
        } catch (err: IOException) {
            importError = err
            null
        }

        val ytFallback = if (ytListId != null) {
            val ytTarget = if (youtubePlaylistBaseUrl != "https://www.youtube.com") {
                "${youtubePlaylistBaseUrl.trimEnd('/')}/playlist?list=${URLEncoder.encode(ytListId, StandardCharsets.UTF_8.name())}"
            } else {
                canonicalUrl
            }
            runCatching { fetchYouTubePlaylistUrl(ytTarget) }.getOrNull()
        } else {
            null
        }

        if (ytFallback != null && ytFallback.tracks.isNotEmpty()) {
            val ytByUrlOrTitle = ytFallback.tracks.associateBy {
                PlaylistImportMatcher.stripTitleDecorations(it.title)
            }
            if (imported == null || !imported.error.isNullOrBlank() || ytFallback.tracks.size > imported.tracks.size) {
                val preMatchedByTitle = imported?.tracks.orEmpty()
                    .filter { it.song != null }
                    .associateBy { PlaylistImportMatcher.stripTitleDecorations(it.title) }
                val mergedTracks = ytFallback.tracks.map { ytTrack ->
                    if (ytTrack.song != null) ytTrack
                    else {
                        val key = PlaylistImportMatcher.stripTitleDecorations(ytTrack.title)
                        preMatchedByTitle[key]?.song?.let { ytTrack.copy(song = it) } ?: ytTrack
                    }
                }
                val mergedName = imported?.name?.takeIf { it.isNotBlank() } ?: ytFallback.name
                imported = ImportResponse(
                    name = mergedName,
                    tracks = mergedTracks,
                    warning = imported?.warning
                )
                importError = null
            } else {
                // Keep server-returned matched songs while enriching unmatched items with YouTube sourceUrl/artworkUrl.
                val enrichedTracks = imported.tracks.mapIndexed { idx, track ->
                    if (track.sourceUrl.isNotBlank()) track
                    else {
                        val fallbackMatch = ytFallback.tracks.getOrNull(idx)?.takeIf {
                            PlaylistImportMatcher.stripTitleDecorations(it.title) ==
                                PlaylistImportMatcher.stripTitleDecorations(track.title)
                        } ?: ytByUrlOrTitle[PlaylistImportMatcher.stripTitleDecorations(track.title)]
                        if (fallbackMatch != null) {
                            track.copy(
                                sourceUrl = fallbackMatch.sourceUrl,
                                artworkUrl = fallbackMatch.artworkUrl
                            )
                        } else track
                    }
                }
                imported = imported.copy(tracks = enrichedTracks)
            }
        } else if (imported == null || !imported.error.isNullOrBlank() || imported.tracks.isEmpty()) {
            val fallback = when {
                spotifyResource != null -> {
                    val embedTarget = "${spotifyEmbedBaseUrl.trimEnd('/')}/embed/${spotifyResource.type}/${spotifyResource.id}"
                    runCatching { fetchSpotifyEmbedUrl(embedTarget) }.getOrNull()
                }
                isSoundCloud -> {
                    val scTarget = if (!soundCloudWebBaseUrl.isNullOrBlank()) {
                        val parsed = canonicalUrl.toHttpUrlOrNull()
                        val pathAndQuery = buildString {
                            append(parsed?.encodedPath.orEmpty().ifBlank { "/" })
                            val q = parsed?.encodedQuery
                            if (!q.isNullOrBlank()) append("?$q")
                        }
                        "${soundCloudWebBaseUrl.trimEnd('/')}$pathAndQuery"
                    } else {
                        canonicalUrl
                    }
                    runCatching { fetchSoundCloudPlaylistUrl(scTarget, soundCloudApiBaseUrl) }.getOrNull()
                }
                else -> null
            }
            if (fallback != null && fallback.tracks.isNotEmpty()) {
                imported = fallback
                importError = null
            }
        }

        if (imported == null) {
            throw (importError ?: ApiHttpException(502, "Couldn't read that playlist."))
        }
        val response = imported
        if (!response.error.isNullOrBlank()) {
            throw ApiHttpException(400, response.error)
        }
        if (response.tracks.isEmpty()) {
            val msg = response.warning?.takeIf { it.isNotBlank() } ?: "No tracks found in that playlist."
            throw ApiHttpException(422, msg)
        }

        val matchOutput = PlaylistImportMatcher.matchTracksDetailed(
            tracks = response.tracks,
            searchFn = { q -> searchForImport(q, bypassCache = false) },
            onProgress = { done, total -> onProgress(ImportProgress.Matching(done, total)) },
            concurrency = concurrency,
            retryPassDelayMs = retryPassDelayMs,
            serverBackoffMs = serverBackoffMs,
            rateLimitDefaultWaitMs = rateLimitDefaultWaitMs,
            maxRateLimitWaitMs = maxRateLimitWaitMs,
            maxJitterMs = maxJitterMs,
            pacingDelayMs = pacingDelayMs,
            forceSearchFn = { q -> searchForImport(q, bypassCache = true) },
            artistCatalogFn = ::getArtistCatalogSongs,
            onRetryProgress = { done, total -> onProgress(ImportProgress.Retrying(done, total)) }
        )
        val playlistName = response.name?.takeIf { it.isNotBlank() } ?: "Imported Playlist"
        return ImportMatchResult(
            playlistName = playlistName,
            matchedSongs = matchOutput.matchedSongs,
            totalTracks = response.tracks.size,
            unmatchedCount = matchOutput.unmatchedTracks.size,
            warning = response.warning,
            unmatchedTracks = matchOutput.unmatchedTracks
        )
    }

    suspend fun getFollows(): List<Artist> =
        runCatching { getJson<FollowsResponse>("/api/follows").artists }.getOrDefault(emptyList())

    suspend fun followArtist(artist: Artist) {
        val body = buildJsonObject {
            put("action", "follow")
            put("artist", buildJsonObject {
                put("id", artist.id)
                put("name", artist.name)
                put("image_url", artist.imageUrl)
            })
        }
        postFireAndForget("/api/follows", body)
    }

    suspend fun unfollowArtist(artistId: String) {
        val body = buildJsonObject {
            put("action", "unfollow")
            put("id", artistId)
        }
        postFireAndForget("/api/follows", body)
    }

    suspend fun getHistory(): List<HistoryEntry> =
        runCatching { getJson<HistoryResponse>("/api/history?recent=200").plays }.getOrDefault(emptyList())

    suspend fun getFriendsData(): FriendsResponse =
        runCatching { getJson<FriendsResponse>("/api/friends") }.getOrDefault(FriendsResponse())

    suspend fun getFriends(): List<FriendItem> = getFriendsData().friends

    suspend fun friendAction(action: String, target: String): FriendActionResponse {
        val body = buildJsonObject {
            put("action", action)
            put("target", target)
        }
        return postJson("/api/friends/action", body)
    }

    suspend fun getFriendSuggestions(): List<FriendSuggestion> =
        runCatching { getJson<FriendSuggestionsResponse>("/api/profile/suggestions").people }.getOrDefault(emptyList())

    suspend fun getProfile(codeOrId: String): ProfileResponse {
        val encoded = URLEncoder.encode(codeOrId.trim(), StandardCharsets.UTF_8.name()).replace("+", "%20")
        val tzOffsetMin = -(TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000)
        return getJson("/api/profile/$encoded?tz=$tzOffsetMin")
    }

    suspend fun getFlairs(userId: String): List<FlairDef> {
        val trimmed = userId.trim()
        if (trimmed.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name())
        return runCatching {
            getJson<FlairsResponse>("/api/flairs?userIds=$encoded").users[trimmed].orEmpty()
        }.getOrDefault(emptyList())
    }

    // --- Playback Telemetry & Social Activity ---

    suspend fun recordPlayed(song: Song) {
        val body = buildJsonObject {
            put("action", "played")
            put("song", songToJson(song))
            put("daypart", currentDaypart())
        }
        postFireAndForget("/api/history", body)
    }

    suspend fun recordSkipped(song: Song) {
        val body = buildJsonObject {
            put("action", "skipped")
            put("song", songToJson(song))
        }
        postFireAndForget("/api/history", body)
    }

    suspend fun recordListened(song: Song, fraction: Double) {
        val body = buildJsonObject {
            put("action", "listened")
            put("song", songToJson(song))
            put("fraction", fraction.coerceIn(0.0, 1.0))
        }
        postFireAndForget("/api/history", body)
    }

    suspend fun recordListenMs(ms: Long) {
        if (ms <= 0L) return
        val body = buildJsonObject { put("ms", ms) }
        postFireAndForget("/api/stats/listen", body)
    }

    suspend fun sendHeartbeat(song: Song?, positionMs: Long, playing: Boolean) {
        val body = buildJsonObject {
            if (song != null) put("song", songToJson(song))
            put("positionMs", positionMs)
            put("playing", playing)
        }
        postFireAndForget("/api/social/heartbeat", body)
    }

    private fun songToJson(song: Song): JsonObject = buildJsonObject {
        put("id", song.id)
        put("title", song.title)
        put("artist", song.artist)
        put("artist_id", song.artistId)
        put("album", song.album)
        put("album_id", song.albumId)
        put("duration", song.duration)
        put("year", song.year)
        put("explicit", song.explicit)
        put("cover_art", song.coverArt)
        put("cover_url", song.coverUrl.ifBlank { "/api/artwork?id=${song.id}" })
        put("cover_url_large", song.coverUrlLarge.ifBlank { "/api/artwork?id=${song.id}" })
        put("url", song.url.ifBlank { "/api/stream/${song.id}" })
    }

    companion object {
        private const val EXTERNAL_BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        fun currentDaypart(): String {
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            return when (hour) {
                in 5..11 -> "morning"
                in 12..16 -> "afternoon"
                in 17..20 -> "evening"
                else -> "night"
            }
        }

        fun currentDayKey(): String {
            val cal = Calendar.getInstance()
            return "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.MONTH)}-${cal.get(Calendar.DAY_OF_MONTH)}"
        }

        fun currentWeekKey(refreshDay: Int): String {
            val cal = Calendar.getInstance()
            val jsDay = cal.get(Calendar.DAY_OF_WEEK) - 1 // Sunday = 0 .. Saturday = 6
            val delta = (jsDay - refreshDay + 7) % 7
            cal.add(Calendar.DAY_OF_MONTH, -delta)
            return "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.MONTH)}-${cal.get(Calendar.DAY_OF_MONTH)}"
        }
    }
}

class ApiHttpException(
    val code: Int,
    override val message: String,
    val retryAfterSeconds: Long? = null
) : IOException(message)
