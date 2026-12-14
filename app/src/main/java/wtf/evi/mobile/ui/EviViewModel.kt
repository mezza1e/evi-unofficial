package wtf.evi.mobile.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
            }

            val cur = _homeState.value
            val finalTrendingSongs = trending?.songs.takeIf { !it.isNullOrEmpty() } ?: cur.trendingSongs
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
                trendingAlbums = finalTrendingAlbums,
                newReleases = finalNewReleases,
                mixes = finalMixes,
                discoverWeekly = finalDiscover,
                releaseRadar = finalRadar,
                recommendations = finalRecs,
                becauseYouListened = finalBecause,
                error = if (finalTrendingSongs.isEmpty() && finalNewReleases.isEmpty()) "Couldn't load Evi catalog" else null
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

    private var importJob: Job? = null

    fun cancelPlaylistImport() {
        importJob?.cancel()
        importJob = null
    }

    fun importPlaylistUrl(
        url: String,
        onProgress: (ImportProgress) -> Unit = {},
        onDone: (PlaylistImportOutcome) -> Unit
    ) {
        importJob?.cancel()
        importJob = viewModelScope.launch {
            try {
                val imported = container.apiClient.importPlaylistFromUrl(
                    rawUrl = url,
                    onProgress = { progress ->
                        viewModelScope.launch { onProgress(progress) }
                    }
                )
                if (imported.matchedSongs.isEmpty()) {
                    val emptyMsg = imported.warning?.takeIf { it.isNotBlank() }
                        ?: "No matching songs found across ${imported.totalTracks} tracks."
                    onDone(PlaylistImportOutcome(message = emptyMsg))
                    return@launch
                }

                onProgress(ImportProgress.Saving(imported.matchedSongs.size, imported.totalTracks))
                val saveRes = container.createPlaylistResult(imported.playlistName, imported.matchedSongs)
                saveRes.onSuccess { playlist ->
                    val summary = if (imported.unmatchedCount > 0) {
                        "Imported ${imported.matchedSongs.size} of ${imported.totalTracks} songs into \"${playlist.name}\" (${imported.unmatchedCount} couldn't be matched)."
                    } else {
                        "Imported ${imported.matchedSongs.size} ${if (imported.matchedSongs.size == 1) "song" else "songs"} into \"${playlist.name}\"."
                    }
                    onDone(PlaylistImportOutcome(message = summary, playlist = playlist))
                }.onFailure { err ->
                    onDone(PlaylistImportOutcome(message = err.message ?: "Couldn't save imported playlist."))
                }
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
