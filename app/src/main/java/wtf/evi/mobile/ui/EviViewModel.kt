package wtf.evi.mobile.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import wtf.evi.mobile.AppContainer
import wtf.evi.mobile.data.model.Album
import wtf.evi.mobile.data.model.AlbumDetailResponse
import wtf.evi.mobile.data.model.Artist
import wtf.evi.mobile.data.model.ArtistArtResponse
import wtf.evi.mobile.data.model.ArtistDetailResponse
import wtf.evi.mobile.data.model.BecauseYouListenedShelf
import wtf.evi.mobile.data.model.FlairDef
import wtf.evi.mobile.data.model.FriendSuggestion
import wtf.evi.mobile.data.model.LyricsResponse
import wtf.evi.mobile.data.model.Mix
import wtf.evi.mobile.data.model.Playlist
import wtf.evi.mobile.data.model.ProfileResponse
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.model.User
import wtf.evi.mobile.data.model.WeeklyPlaylist
import wtf.evi.mobile.data.network.ImportProgress
import java.io.File

@Serializable
data class CachedHomePayload(
    val trendingSongs: List<Song> = emptyList(),
    val communityTrending: List<Song> = emptyList(),
    val radioTracks: List<Song> = emptyList(),
    val trendingSearchSongs: List<Song> = emptyList(),
    val trendingAlbums: List<Album> = emptyList(),
    val newReleases: List<Album> = emptyList(),
    val mixes: List<Mix> = emptyList(),
    val discoverWeekly: WeeklyPlaylist? = null,
    val releaseRadar: WeeklyPlaylist? = null,
    val recommendations: List<Song> = emptyList(),
    val becauseYouListened: List<BecauseYouListenedShelf> = emptyList()
)

data class PlaylistImportOutcome(
    val message: String,
    val playlist: Playlist? = null
)

data class HomeUiState(
    val loading: Boolean = true,
    val trendingSongs: List<Song> = emptyList(),
    val communityTrending: List<Song> = emptyList(),
    val radioTracks: List<Song> = emptyList(),
    val trendingSearchSongs: List<Song> = emptyList(),
    val trendingAlbums: List<Album> = emptyList(),
    val newReleases: List<Album> = emptyList(),
    val mixes: List<Mix> = emptyList(),
    val discoverWeekly: WeeklyPlaylist? = null,
    val releaseRadar: WeeklyPlaylist? = null,
    val recommendations: List<Song> = emptyList(),
    val becauseYouListened: List<BecauseYouListenedShelf> = emptyList(),
    val error: String? = null
)

data class SearchUiState(
    val query: String = "",
    val submittedQuery: String = "",
    val loading: Boolean = false,
    val songs: List<Song> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val error: String? = null
)

class EviViewModel(val container: AppContainer) : ViewModel() {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }

    private val homeCacheFile = File(container.cacheDir, "home_catalog_cache_v1.json")

    private fun readInitialCachedHome(): HomeUiState? {
        return runCatching {
            if (homeCacheFile.exists()) {
                val text = homeCacheFile.readText()
                val payload = json.decodeFromString<CachedHomePayload>(text)
                if (payload.trendingSongs.isNotEmpty() || payload.newReleases.isNotEmpty()) {
                    HomeUiState(
                        loading = false,
                        trendingSongs = payload.trendingSongs,
                        communityTrending = payload.communityTrending,
                        radioTracks = payload.radioTracks,
                        trendingSearchSongs = payload.trendingSearchSongs,
                        trendingAlbums = payload.trendingAlbums,
                        newReleases = payload.newReleases,
                        mixes = payload.mixes,
                        discoverWeekly = payload.discoverWeekly,
                        releaseRadar = payload.releaseRadar,
                        recommendations = payload.recommendations,
                        becauseYouListened = payload.becauseYouListened,
                        error = null
                    )
                } else null
            } else null
        }.getOrNull()
    }

    private val _homeState = MutableStateFlow(readInitialCachedHome() ?: HomeUiState(loading = true))
    val homeState: StateFlow<HomeUiState> = _homeState.asStateFlow()

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    private val _lyricsCache = mutableMapOf<String, LyricsResponse>()
    private val _currentLyrics = MutableStateFlow<LyricsResponse?>(null)
    val currentLyrics: StateFlow<LyricsResponse?> = _currentLyrics.asStateFlow()

    private val _lyricsLoading = MutableStateFlow(false)
    val lyricsLoading: StateFlow<Boolean> = _lyricsLoading.asStateFlow()

    private var searchJob: Job? = null
    private var lyricsJob: Job? = null

    init {
        // Speculatively preload first 8 cached covers into memory immediately on launch
        val initial = _homeState.value.trendingSongs
        if (initial.isNotEmpty()) {
            initial.take(8).forEach { song ->
                val cover = song.resolvedCoverUrl(256)
                if (cover.isNotBlank()) container.preloadImage(cover)
            }
        }
        refreshAll()
    }

    private fun persistCachedHome(state: HomeUiState) {
        if (state.trendingSongs.isEmpty() && state.newReleases.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val payload = CachedHomePayload(
                    trendingSongs = state.trendingSongs,
                    communityTrending = state.communityTrending,
                    radioTracks = state.radioTracks,
                    trendingSearchSongs = state.trendingSearchSongs,
                    trendingAlbums = state.trendingAlbums,
                    newReleases = state.newReleases,
                    mixes = state.mixes,
                    discoverWeekly = state.discoverWeekly,
                    releaseRadar = state.releaseRadar,
                    recommendations = state.recommendations,
                    becauseYouListened = state.becauseYouListened
                )
                val text = json.encodeToString(CachedHomePayload.serializer(), payload)
                homeCacheFile.writeText(text)
            }
        }
    }

    fun refreshAll() {
        viewModelScope.launch {
            // Only show full loading spinner if we don't already have cached items showing
            val hasContent = _homeState.value.trendingSongs.isNotEmpty() || _homeState.value.newReleases.isNotEmpty()
            if (!hasContent) {
                _homeState.value = _homeState.value.copy(loading = true, error = null)
            }
            val sessionJob = async { container.refreshSessionAndLibrary() }
            val trendingJob = async { runCatching { container.apiClient.getTrending() }.getOrNull() }
            val releasesJob = async { runCatching { container.apiClient.getNewReleases() }.getOrDefault(emptyList()) }

            sessionJob.await()
            val trending = trendingJob.await()
            val releases = releasesJob.await()

            val signedIn = container.currentUser.value != null
            var mixes = emptyList<Mix>()
            var discover: WeeklyPlaylist? = null
            var radar: WeeklyPlaylist? = null
            var recs = emptyList<Song>()
            var becauseYouListened = emptyList<BecauseYouListenedShelf>()
            var communityTrending = emptyList<Song>()
            var radioTracks = emptyList<Song>()
            var trendingSearchSongs = emptyList<Song>()

            if (signedIn) {
                val mixesJob = async { runCatching { container.apiClient.getMixes() }.getOrDefault(emptyList()) }
                val discoverJob = async { runCatching { container.apiClient.getWeekly("discover") }.getOrNull() }
                val radarJob = async { runCatching { container.apiClient.getWeekly("radar") }.getOrNull() }
                val recJob = async { runCatching { container.apiClient.getRecommendations() }.getOrDefault(emptyList()) }
                val flowJob = async { buildBecauseYouListenedShelves() }
                mixes = mixesJob.await()
                discover = discoverJob.await()
                radar = radarJob.await()
                recs = recJob.await()
                becauseYouListened = flowJob.await()
                val dynamicFeeds = buildCommunityTrendingAndRadio(
                    recommendations = recs,
                    catalogTrending = trending?.songs.orEmpty()
                )
                communityTrending = dynamicFeeds.first
                radioTracks = dynamicFeeds.second
                trendingSearchSongs = dynamicFeeds.third
            }

            val cur = _homeState.value
            val finalTrendingSongs = trending?.songs.takeIf { !it.isNullOrEmpty() } ?: cur.trendingSongs
            val finalCommunityTrending = if (signedIn) {
                communityTrending.takeIf { it.isNotEmpty() } ?: cur.communityTrending
            } else {
                emptyList()
            }
            val finalRadioTracks = if (signedIn) {
                radioTracks.takeIf { it.isNotEmpty() } ?: cur.radioTracks
            } else {
                emptyList()
            }
            val finalTrendingSearchSongs = if (signedIn) {
                trendingSearchSongs.takeIf { it.isNotEmpty() } ?: cur.trendingSearchSongs
            } else {
                emptyList()
            }
            val finalTrendingAlbums = trending?.albums.takeIf { !it.isNullOrEmpty() } ?: cur.trendingAlbums
            val finalNewReleases = releases.takeIf { it.isNotEmpty() } ?: cur.newReleases
            val finalMixes = if (signedIn) (mixes.takeIf { it.isNotEmpty() } ?: cur.mixes) else emptyList()
            val finalDiscover = if (signedIn) (discover ?: cur.discoverWeekly) else null
            val finalRadar = if (signedIn) (radar ?: cur.releaseRadar) else null
            val finalRecs = if (signedIn) (recs.takeIf { it.isNotEmpty() } ?: cur.recommendations) else emptyList()
            val finalBecause = if (signedIn) (becauseYouListened.takeIf { it.isNotEmpty() } ?: cur.becauseYouListened) else emptyList()

            val newState = HomeUiState(
                loading = false,
                trendingSongs = finalTrendingSongs,
                communityTrending = finalCommunityTrending,
                radioTracks = finalRadioTracks,
                trendingSearchSongs = finalTrendingSearchSongs,
                trendingAlbums = finalTrendingAlbums,
                newReleases = finalNewReleases,
                mixes = finalMixes,
                discoverWeekly = finalDiscover,
                releaseRadar = finalRadar,
                recommendations = finalRecs,
                becauseYouListened = finalBecause,
                error = if (finalTrendingSongs.isEmpty() && finalCommunityTrending.isEmpty() && finalNewReleases.isEmpty()) "Couldn't load Evi catalog" else null
            )
            _homeState.value = newState
            persistCachedHome(newState)
            finalTrendingSongs.take(8).forEach { s ->
                val c = s.resolvedCoverUrl(256)
                if (c.isNotBlank()) container.preloadImage(c)
            }
        }
    }

    fun onSearchQueryChange(newQuery: String) {
        val trimmed = newQuery.trim()
        if (trimmed.isEmpty()) {
            searchJob?.cancel()
            _searchState.value = SearchUiState(query = "")
        } else {
            // Only update the input field text; keep previous submitted results on screen until Enter is pressed
            _searchState.value = _searchState.value.copy(query = newQuery)
        }
    }

    fun submitSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            searchJob?.cancel()
            _searchState.value = SearchUiState(query = "")
            return
        }
        container.settingsStore.addRecentSearch(trimmed)
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _searchState.value = _searchState.value.copy(
                query = query,
                submittedQuery = trimmed,
                loading = true,
                error = null
            )
            val result = runCatching { container.apiClient.search(trimmed) }
            result.onSuccess { res ->
                _searchState.value = SearchUiState(
                    query = query,
                    submittedQuery = trimmed,
                    loading = false,
                    songs = res.results,
                    artists = res.artists,
                    error = null
                )
                // Speculative pre-fetching for ALL returned songs and artists:
                // Pre-warm thumbnails into memory cache so lower items load instantly upon scrolling
                res.results.forEach { song ->
                    val c = song.resolvedCoverUrl(128)
                    if (c.isNotBlank()) container.preloadImage(c)
                }
                res.artists.forEach { artist ->
                    val c = artist.resolvedImageUrl()
                    if (c.isNotBlank()) container.preloadImage(c)
                }
            }.onFailure { err ->
                _searchState.value = _searchState.value.copy(
                    query = query,
                    submittedQuery = trimmed,
                    loading = false,
                    error = err.message ?: "Search failed"
                )
            }
        }
    }

    fun loadLyricsFor(song: Song?) {
        lyricsJob?.cancel()
        if (song == null || song.id.isBlank()) {
            _currentLyrics.value = null
            _lyricsLoading.value = false
            return
        }
        val cached = _lyricsCache[song.id]
        if (cached != null) {
            _currentLyrics.value = cached
            _lyricsLoading.value = false
            return
        }
        _currentLyrics.value = null
        _lyricsLoading.value = true
        lyricsJob = viewModelScope.launch {
            val res = runCatching { container.apiClient.getLyrics(song) }.getOrNull()
            if (res != null) {
                _lyricsCache[song.id] = res
            }
            _currentLyrics.value = res
            _lyricsLoading.value = false
        }
    }

    suspend fun loadAlbumDetail(albumId: String): AlbumDetailResponse? =
        runCatching { container.apiClient.getAlbum(albumId) }.getOrNull()

    suspend fun loadArtistDetail(artistId: String, artistNameHint: String): Pair<ArtistDetailResponse?, ArtistArtResponse?> {
        val detail = runCatching { container.apiClient.getArtist(artistId) }.getOrNull()
        val name = detail?.artist?.name?.takeIf { it.isNotBlank() } ?: artistNameHint
        val art = if (name.isNotBlank()) {
            runCatching { container.apiClient.getArtistArt(name) }.getOrNull()
        } else null
        return detail to art
    }

    suspend fun loadMixSongs(index: Int): List<Song> =
        container.apiClient.getMixSongs(index)

    private suspend fun buildBecauseYouListenedShelves(): List<BecauseYouListenedShelf> {
        val recentSongs = container.history.value.map { it.song }
        val likedSongs = container.likes.value
        val candidatePool = (recentSongs.take(16) + likedSongs.take(16))
            .filter { it.id.isNotBlank() && it.title.isNotBlank() }
            .distinctBy { it.id }
        if (candidatePool.isEmpty()) return emptyList()

        val knownIds = (likedSongs.map { it.id } + recentSongs.map { it.id }).toSet()
        val chosenSeeds = mutableListOf<Song>()
        val usedArtists = mutableSetOf<String>()
        for (song in candidatePool) {
            val artistKey = song.artist.trim().lowercase()
            if (chosenSeeds.isEmpty() || artistKey !in usedArtists) {
                chosenSeeds += song
                if (artistKey.isNotEmpty()) usedArtists += artistKey
                if (chosenSeeds.size >= 2) break
            }
        }

        val shelves = mutableListOf<BecauseYouListenedShelf>()
        for (seed in chosenSeeds) {
            val flow = runCatching {
                container.apiClient.getFlowSongs(
                    songIds = listOf(seed.id),
                    limit = 16,
                    excludeKnown = true
                )
            }.getOrDefault(emptyList())
                .filter { it.id != seed.id && it.id !in knownIds }
                .distinctBy { it.id }

            val finalSongs = if (flow.size >= 4) {
                flow
            } else {
                // Retry without excluding known history if user has a small catalog overlap
                runCatching {
                    container.apiClient.getFlowSongs(
                        songIds = listOf(seed.id),
                        limit = 16,
                        excludeKnown = false
                    )
                }.getOrDefault(emptyList())
                    .filter { it.id != seed.id }
                    .distinctBy { it.id }
            }

            if (finalSongs.size >= 3) {
                shelves += BecauseYouListenedShelf(seed = seed, songs = finalSongs.take(14))
            }
        }
        return shelves
    }

    suspend fun loadProfile(codeOrId: String): Result<ProfileResponse> = runCatching {
        val target = codeOrId.trim().ifBlank { throw IllegalArgumentException("Missing profile target") }
        container.apiClient.getProfile(target)
            ?: throw IllegalStateException("Could not load profile.")
    }

    suspend fun loadOwnProfile(user: User): Result<ProfileResponse> = runCatching {
        val candidates = listOfNotNull(
            user.code?.takeIf { it.isNotBlank() },
            user.username.takeIf { it.isNotBlank() },
            user.id.takeIf { it.isNotBlank() },
            "me"
        ).distinct()
        var loaded: ProfileResponse? = null
        for (candidate in candidates) {
            loaded = runCatching { container.apiClient.getProfile(candidate) }.getOrNull()
            if (loaded != null) break
        }
        loaded ?: throw IllegalStateException("Could not load your profile.")
    }

    suspend fun loadFriendSuggestions(): List<FriendSuggestion> =
        runCatching { container.apiClient.getFriendSuggestions() }.getOrDefault(emptyList())

    suspend fun loadFlairs(userId: String): List<FlairDef> =
        runCatching { container.apiClient.getFlairs(userId) }.getOrDefault(emptyList())

    fun importMp3Files(
        uris: List<Uri>,
        playlistName: String,
        onDone: (PlaylistImportOutcome) -> Unit
    ) {
        importJob?.cancel()
        importJob = viewModelScope.launch {
            val result = container.importMp3Files(uris, playlistName)
            result.onSuccess { outcome ->
                val summary = if (outcome.skippedCount > 0) {
                    "Imported ${outcome.importedCount} MP3 file(s) into \"${outcome.playlist.name}\" (${outcome.skippedCount} couldn't be read)."
                } else {
                    "Imported ${outcome.importedCount} MP3 ${if (outcome.importedCount == 1) "file" else "files"} into \"${outcome.playlist.name}\"."
                }
                onDone(PlaylistImportOutcome(message = summary, playlist = outcome.playlist))
            }.onFailure { err ->
                onDone(PlaylistImportOutcome(message = err.message ?: "MP3 import failed"))
            }
        }
    }

    private suspend fun buildCommunityTrendingAndRadio(
        recommendations: List<Song>,
        catalogTrending: List<Song>
    ): Triple<List<Song>, List<Song>, List<Song>> = coroutineScope {
        data class WeightedTrack(val song: Song, val score: Double)

        val scores = LinkedHashMap<String, WeightedTrack>()
        fun addTrack(song: Song, delta: Double) {
            if (song.id.isBlank() || song.title.isBlank() || song.id.startsWith("local_mp3_")) return
            val existing = scores[song.id]
            scores[song.id] = WeightedTrack(song, (existing?.score ?: 0.0) + delta)
        }

        // 1. Live friend activity
        val friendsList = container.friends.value
        friendsList.forEach { friend ->
            friend.resolvedSong?.let { song ->
                addTrack(song, if (friend.isListeningNow) 35.0 else 18.0)
            }
        }

        // 2. Frequent listening profiles across friends & suggested community users on the app
        val friendCodes = friendsList
            .sortedByDescending { if (it.isListeningNow) 2 else if (!it.isOffline) 1 else 0 }
            .map { it.resolvedCode }
            .filter { it.isNotBlank() }
            .take(5)

        val suggestedPeople = if (friendCodes.size < 4) {
            loadFriendSuggestions()
                .map { it.user.code.ifBlank { it.user.id } }
                .filter { it.isNotBlank() }
                .take(4)
        } else {
            emptyList()
        }

        val profileCodes = (friendCodes + suggestedPeople).distinct().take(6)
        val listenerProfiles = profileCodes.map { code ->
            async { runCatching { container.apiClient.getProfile(code) }.getOrNull() }
        }.awaitAll().filterNotNull()

        listenerProfiles.forEach { profile ->
            profile.nowPlaying?.song?.takeIf { it.id.isNotBlank() }?.toSong()?.let { song ->
                addTrack(song, 25.0)
            }
            profile.taste?.tracks?.take(12)?.forEachIndexed { idx, ranked ->
                val weight = (ranked.plays.coerceAtLeast(1) * 3.0) + (12 - idx) * 1.5
                addTrack(ranked.song.toSong(), weight)
            }
            profile.recent.take(6).forEachIndexed { idx, rec ->
                addTrack(rec.song.toSong(), (6 - idx).toDouble())
            }
        }

        // 3. Current user's most frequently played tracks + recommendations
        val frequentUserHistory = container.history.value
            .filter { !it.song.id.startsWith("local_mp3_") && it.song.id.isNotBlank() }
            .sortedByDescending { it.plays }
        frequentUserHistory.take(15).forEach { entry ->
            addTrack(entry.song, (entry.plays.coerceAtLeast(1) * 2.0).coerceAtMost(24.0))
        }
        recommendations.forEachIndexed { idx, song ->
            addTrack(song, (16.0 - idx * 0.5).coerceAtLeast(4.0))
        }

        // 4. Community flow expansion seeded from the top ranked listener tracks
        val topSeeds = scores.values
            .sortedByDescending { it.score }
            .map { it.song }
            .take(3)
        if (topSeeds.isNotEmpty()) {
            val flowExpanded = runCatching {
                container.apiClient.getFlowSongs(
                    songIds = topSeeds.map { it.id },
                    limit = 16,
                    excludeKnown = false
                )
            }.getOrDefault(emptyList())
            flowExpanded.forEachIndexed { idx, song ->
                addTrack(song, (12.0 - idx * 0.4).coerceAtLeast(2.0))
            }
        }

        val rankedCommunity = scores.values
            .sortedByDescending { it.score }
            .map { it.song }
            .distinctBy { it.id }

        val communityTrending = if (rankedCommunity.isNotEmpty()) {
            rankedCommunity.take(24)
        } else {
            catalogTrending.take(24)
        }

        // 5. Dynamic Radio tracks from /api/next + /api/flow (distinct from static Trending now)
        val radioPool = LinkedHashMap<String, Song>()
        val radioSeeds = (rankedCommunity.take(4) + recommendations.take(3) + frequentUserHistory.take(2).map { it.song })
            .distinctBy { it.id }
            .take(2)

        if (radioSeeds.isNotEmpty()) {
            val nextDeferred = radioSeeds.map { seed ->
                async {
                    runCatching {
                        container.apiClient.getNextSongs(seed, frequentUserHistory.take(4).map { it.song })
                    }.getOrDefault(emptyList())
                }
            }
            val flowDeferred = async {
                runCatching {
                    container.apiClient.getFlowSongs(
                        songIds = radioSeeds.map { it.id },
                        limit = 18,
                        excludeKnown = true
                    )
                }.getOrDefault(emptyList())
            }
            nextDeferred.awaitAll().flatten().forEach { s ->
                if (s.id.isNotBlank()) radioPool[s.id] = s
            }
            flowDeferred.await().forEach { s ->
                if (s.id.isNotBlank() && s.id !in radioPool) radioPool[s.id] = s
            }
        }
        recommendations.asReversed().forEach { s ->
            if (s.id.isNotBlank() && s.id !in radioPool) radioPool[s.id] = s
        }
        val radioTracks = radioPool.values.toList().take(24)

        // 6. Trending searches: diverse artist-spread mix of community listens + recommendations
        val searchPool = mutableListOf<Song>()
        val seenArtists = mutableSetOf<String>()
        val candidatesForSearch = (rankedCommunity + radioTracks + recommendations)
            .distinctBy { it.id }
        for (song in candidatesForSearch) {
            val artistKey = song.artist.trim().lowercase()
            if (artistKey !in seenArtists) {
                searchPool += song
                seenArtists += artistKey
            }
            if (searchPool.size >= 16) break
        }
        if (searchPool.size < 12) {
            for (song in candidatesForSearch) {
                if (searchPool.none { it.id == song.id }) {
                    searchPool += song
                }
                if (searchPool.size >= 16) break
            }
        }
        val trendingSearchSongs = if (searchPool.isNotEmpty()) searchPool else catalogTrending.take(12)

        Triple(communityTrending, radioTracks, trendingSearchSongs)
    }

    private var importJob: Job? = null

    fun cancelPlaylistImport() {
        importJob?.cancel()
        importJob = null
        container.ytDlpFallbackResolver.cancelActiveProcess()
    }

    fun importPlaylistUrl(
        url: String,
        onProgress: (ImportProgress) -> Unit = {},
        onDone: (PlaylistImportOutcome) -> Unit
    ) {
        importJob?.cancel()
        container.ytDlpFallbackResolver.cancelActiveProcess()
        importJob = viewModelScope.launch {
            try {
                val imported = container.apiClient.importPlaylistFromUrl(
                    rawUrl = url,
                    onProgress = { progress ->
                        viewModelScope.launch { onProgress(progress) }
                    }
                )
                val fallbackTargets = imported.unmatchedTracks.filter {
                    it.sourceUrl.isNotBlank() || it.title.isNotBlank()
                }
                if (imported.matchedSongs.isEmpty() && fallbackTargets.isEmpty()) {
                    val emptyMsg = imported.warning?.takeIf { it.isNotBlank() }
                        ?: "No matching songs found across ${imported.totalTracks} tracks."
                    onDone(PlaylistImportOutcome(message = emptyMsg))
                    return@launch
                }

                var createdRemotePlaylist: Playlist? = null
                if (imported.matchedSongs.isNotEmpty()) {
                    onProgress(ImportProgress.Saving(imported.matchedSongs.size, imported.totalTracks))
                    val saveRes = container.createPlaylistResult(imported.playlistName, imported.matchedSongs)
                    saveRes.onSuccess { playlist ->
                        createdRemotePlaylist = playlist
                    }.onFailure { err ->
                        if (fallbackTargets.isEmpty()) {
                            onDone(PlaylistImportOutcome(message = err.message ?: "Couldn't save imported playlist."))
                            return@launch
                        }
                    }
                }

                var ytDlpAddedCount = 0
                var ytDlpFailedCount = 0
                val targetPlaylistName = createdRemotePlaylist?.name ?: imported.playlistName
                if (fallbackTargets.isNotEmpty()) {
                    for ((idx, track) in fallbackTargets.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        onProgress(
                            ImportProgress.DownloadingFallback(
                                completed = idx,
                                total = fallbackTargets.size,
                                currentTitle = track.title
                            )
                        )
                        val savedSong = container.importFallbackTrack(track, targetPlaylistName)
                        currentCoroutineContext().ensureActive()
                        if (savedSong != null) {
                            ytDlpAddedCount++
                        } else {
                            ytDlpFailedCount++
                        }
                    }
                    onProgress(
                        ImportProgress.DownloadingFallback(
                            completed = fallbackTargets.size,
                            total = fallbackTargets.size,
                            currentTitle = ""
                        )
                    )
                }

                val finalPlaylist = container.playlists.value.firstOrNull {
                    it.name.trim().equals(targetPlaylistName.trim(), ignoreCase = true)
                } ?: createdRemotePlaylist

                if (finalPlaylist == null) {
                    val emptyMsg = imported.warning?.takeIf { it.isNotBlank() }
                        ?: "Couldn't save imported songs."
                    onDone(PlaylistImportOutcome(message = emptyMsg))
                    return@launch
                }

                val totalSaved = finalPlaylist.songs.size
                val remainingMissing = if (fallbackTargets.isNotEmpty()) ytDlpFailedCount else imported.unmatchedCount
                val summary = buildString {
                    append("Imported $totalSaved ${if (totalSaved == 1) "song" else "songs"} into \"${finalPlaylist.name}\"")
                    if (ytDlpAddedCount > 0) {
                        append(" (${imported.matchedSongs.size} Evi, $ytDlpAddedCount yt-dlp)")
                    }
                    if (remainingMissing > 0) {
                        append(" · $remainingMissing unavailable")
                    }
                    append(".")
                }
                onDone(PlaylistImportOutcome(message = summary, playlist = finalPlaylist))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Throwable) {
                onDone(PlaylistImportOutcome(message = err.message ?: "Import failed"))
            }
        }
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return EviViewModel(container) as T
        }
    }
}
