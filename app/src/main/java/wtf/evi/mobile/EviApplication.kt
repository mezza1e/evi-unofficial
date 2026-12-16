package wtf.evi.mobile

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder
import coil.decode.SvgDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import wtf.evi.mobile.data.download.DownloadManager
import wtf.evi.mobile.data.model.Artist
import wtf.evi.mobile.data.model.EVI_USER_AGENT
import wtf.evi.mobile.data.model.FriendActionResponse
import wtf.evi.mobile.data.model.FriendItem
import wtf.evi.mobile.data.model.FriendRequest
import wtf.evi.mobile.data.model.HistoryEntry
import wtf.evi.mobile.data.model.ImportedTrack
import wtf.evi.mobile.data.model.Playlist
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.model.User
import wtf.evi.mobile.data.network.EviApiClient
import wtf.evi.mobile.data.network.ImportProgress
import wtf.evi.mobile.data.network.PlaylistImportService
import wtf.evi.mobile.data.network.SessionCookieJar
import wtf.evi.mobile.data.network.YtDlpFallbackResolver
import wtf.evi.mobile.data.store.DownloadStore
import wtf.evi.mobile.data.store.LocalMp3ImportOutcome
import wtf.evi.mobile.data.store.LocalTracksStore
import wtf.evi.mobile.data.store.PlaybackStateStore
import wtf.evi.mobile.data.store.SettingsStore
import wtf.evi.mobile.player.EviEqualizerAudioProcessor
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class ListenAlongState(
    val targetCode: String = "",
    val targetId: String = "",
    val friendName: String = "",
    val friendAvatarUrl: String = "",
    val currentSong: Song? = null,
    val isPaused: Boolean = false
)

data class PlaylistImportUiState(
    val isImporting: Boolean = false,
    val urlInput: String = "",
    val mp3PlaylistName: String = LocalTracksStore.DEFAULT_MP3_PLAYLIST_NAME,
    val progressFraction: Float? = null,
    val statusMessage: String? = null,
    val completedPlaylist: Playlist? = null
)

class EviApplication : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient(container.httpClient)
            .components {
                if (Build.VERSION.SDK_INT >= 28) {
                    add(ImageDecoderDecoder.Factory())
                } else {
                    add(GifDecoder.Factory())
                }
                add(SvgDecoder.Factory())
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .strongReferencesEnabled(true)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "image_cache"))
                    .maxSizeBytes(128L * 1024L * 1024L)
                    .build()
            }
            .crossfade(true)
            .allowHardware(true)
            .allowRgb565(false)
            .dispatcher(Dispatchers.IO)
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            runCatching {
                coil.Coil.imageLoader(this).memoryCache?.clear()
            }
        }
    }
}

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val cacheDir: File = context.cacheDir
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val cookieJar = SessionCookieJar(context)
    val settingsStore = SettingsStore(context)
    val downloadStore = DownloadStore(context)
    val playbackStateStore = PlaybackStateStore(context)
    val localTracksStore = LocalTracksStore(context)
    val connectionPool = ConnectionPool(maxIdleConnections = 16, keepAliveDuration = 5, TimeUnit.MINUTES)
    private val streamingConnectionPool = ConnectionPool(maxIdleConnections = 12, keepAliveDuration = 5, TimeUnit.MINUTES)

    private val apiDispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 16
    }

    // Isolated Dispatcher + ConnectionPool for ExoPlayer audio streaming so track skips & seeks
    // are NEVER queued behind Coil artwork, lyrics, heartbeats, history, or offline downloads.
    private val streamingDispatcher = Dispatcher().apply {
        maxRequests = 32
        maxRequestsPerHost = 16
    }

    private val downloadDispatcher = Dispatcher().apply {
        maxRequests = 16
        maxRequestsPerHost = 4
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(apiDispatcher)
        .connectionPool(connectionPool)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .cookieJar(cookieJar)
        .cache(Cache(File(context.cacheDir, "http_cache"), 64L * 1024L * 1024L))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .header("User-Agent", EVI_USER_AGENT)
                .header("Connection", "keep-alive")
                .build()
            chain.proceed(req)
        }
        .build()

    val streamingHttpClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(streamingDispatcher)
        .connectionPool(streamingConnectionPool)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .cookieJar(cookieJar)
        .cache(null) // Bypass OkHttp HTTP disk cache so byte-range requests & streaming never conflict
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .header("User-Agent", EVI_USER_AGENT)
                .build()
            chain.proceed(req)
        }
        .build()

    private val downloadHttpClient: OkHttpClient = httpClient.newBuilder()
        .dispatcher(downloadDispatcher)
        .cache(null)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(75, TimeUnit.SECONDS)
        .build()

    val apiClient = EviApiClient(httpClient, cookieJar)
    val downloadManager = DownloadManager(context, downloadHttpClient, downloadStore)
    val ytDlpFallbackResolver = YtDlpFallbackResolver(appContext, downloadHttpClient)
    val equalizerProcessor = EviEqualizerAudioProcessor()

    init {
        equalizerProcessor.updateSettings(settingsStore.settings.value)
        settingsStore.onSettingsUpdated = { updated ->
            equalizerProcessor.updateSettings(updated)
        }
        appScope.launch {
            settingsStore.settings.collectLatest { updated ->
                equalizerProcessor.updateSettings(updated)
            }
        }
        // Purge all legacy ExoPlayer SimpleCache directories from older builds off the main thread
        // so corrupted spans/SQLite files never occupy storage; streaming now uses lock-free RAM caching.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                listOf("media_cache", "stream_cache_v2", "stream_cache_v3").forEach { oldName ->
                    val legacy = File(cacheDir, oldName)
                    if (legacy.exists()) {
                        legacy.deleteRecursively()
                    }
                }
            }
        }
    }

    // Shared reactive user & library state synchronized between Service and UI
    private val _currentUser = MutableStateFlow<User?>(null)
    val currentUser: StateFlow<User?> = _currentUser.asStateFlow()

    private val _likes = MutableStateFlow<List<Song>>(emptyList())
    val likes: StateFlow<List<Song>> = _likes.asStateFlow()

    private val _likedIds = MutableStateFlow<Set<String>>(emptySet())
    val likedIds: StateFlow<Set<String>> = _likedIds.asStateFlow()

    private var remotePlaylists: List<Playlist> = emptyList()
    private var remoteHistory: List<HistoryEntry> = emptyList()

    private val _playlists = MutableStateFlow<List<Playlist>>(localTracksStore.localPlaylists)
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()

    private val _follows = MutableStateFlow<List<Artist>>(emptyList())
    val follows: StateFlow<List<Artist>> = _follows.asStateFlow()

    private val _followedIds = MutableStateFlow<Set<String>>(emptySet())
    val followedIds: StateFlow<Set<String>> = _followedIds.asStateFlow()

    private val _history = MutableStateFlow<List<HistoryEntry>>(localTracksStore.localHistory)
    val history: StateFlow<List<HistoryEntry>> = _history.asStateFlow()

    private val _friends = MutableStateFlow<List<FriendItem>>(emptyList())
    val friends: StateFlow<List<FriendItem>> = _friends.asStateFlow()

    private val _friendRequests = MutableStateFlow<List<FriendRequest>>(emptyList())
    val friendRequests: StateFlow<List<FriendRequest>> = _friendRequests.asStateFlow()

    private val _sleepTimerRemainingMs = MutableStateFlow<Long?>(null)
    val sleepTimerRemainingMs: StateFlow<Long?> = _sleepTimerRemainingMs.asStateFlow()

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

    private val _playlistImportState = MutableStateFlow(PlaylistImportUiState())
    val playlistImportState: StateFlow<PlaylistImportUiState> = _playlistImportState.asStateFlow()
    private var activeImportJob: Job? = null

    private val _listenAlongState = MutableStateFlow<ListenAlongState?>(null)
    val listenAlongState: StateFlow<ListenAlongState?> = _listenAlongState.asStateFlow()
    private var listenAlongJob: Job? = null
    @Volatile
    var listenAlongSyncCallback: ((Song, Long, Boolean) -> Unit)? = null

    fun startListeningAlong(
        targetCode: String,
        targetId: String,
        friendName: String,
        friendAvatarUrl: String,
        initialSong: Song?,
        initialPlaying: Boolean = true,
        initialPositionMs: Long = 0L
    ) {
        val resolvedTarget = targetCode.ifBlank { targetId }
        if (resolvedTarget.isBlank()) return
        listenAlongJob?.cancel()
        _listenAlongState.value = ListenAlongState(
            targetCode = targetCode,
            targetId = targetId,
            friendName = friendName,
            friendAvatarUrl = friendAvatarUrl,
            currentSong = initialSong,
            isPaused = !initialPlaying
        )
        var lastSyncedSongId = initialSong?.id.orEmpty()
        if (initialSong != null) {
            listenAlongSyncCallback?.invoke(initialSong, initialPositionMs, true)
        }
        listenAlongJob = appScope.launch {
            emitToast("Listening along with $friendName")
            while (currentCoroutineContext().isActive) {
                delay(6_000L)
                val friendsResp = runCatching { apiClient.getFriendsData() }.getOrNull()
                if (friendsResp != null) {
                    _friends.value = friendsResp.friends
                    _friendRequests.value = friendsResp.requests
                }
                val matchedFriend = _friends.value.firstOrNull { fr ->
                    (targetId.isNotBlank() && fr.resolvedId == targetId) ||
                        (targetCode.isNotBlank() && fr.resolvedCode.equals(targetCode, ignoreCase = true))
                }
                var latestSong = matchedFriend?.takeIf { !it.isOffline }?.resolvedSong
                var latestPlaying = matchedFriend?.nowPlaying?.playing ?: (matchedFriend?.playing ?: false)
                var latestPosMs = matchedFriend?.nowPlaying?.positionMs ?: 0L

                if (latestSong == null || matchedFriend == null) {
                    val prof = runCatching { apiClient.getProfile(resolvedTarget) }.getOrNull()
                    val profSong = prof?.nowPlaying?.song?.takeIf { it.id.isNotBlank() }?.toSong()
                    if (profSong != null) {
                        latestSong = profSong
                        latestPlaying = prof.nowPlaying.playing
                        latestPosMs = prof.nowPlaying.positionMs
                    }
                }

                val nextSong = latestSong
                if (nextSong != null && nextSong.id.isNotBlank()) {
                    val changed = nextSong.id != lastSyncedSongId
                    _listenAlongState.value = _listenAlongState.value?.copy(
                        currentSong = nextSong,
                        isPaused = !latestPlaying
                    )
                    if (changed) {
                        lastSyncedSongId = nextSong.id
                        listenAlongSyncCallback?.invoke(nextSong, latestPosMs, true)
                    }
                } else if (matchedFriend?.isOffline == true) {
                    _listenAlongState.value = _listenAlongState.value?.copy(isPaused = true)
                }
            }
        }
    }

    fun stopListeningAlong(silent: Boolean = false) {
        val wasActive = _listenAlongState.value != null
        listenAlongJob?.cancel()
        listenAlongJob = null
        _listenAlongState.value = null
        if (wasActive && !silent) {
            emitToast("Stopped listening along")
        }
    }

    fun updateImportInputs(urlInput: String? = null, mp3PlaylistName: String? = null) {
        val cur = _playlistImportState.value
        _playlistImportState.value = cur.copy(
            urlInput = urlInput ?: cur.urlInput,
            mp3PlaylistName = mp3PlaylistName ?: cur.mp3PlaylistName,
            completedPlaylist = if (urlInput != null) null else cur.completedPlaylist
        )
    }

    fun clearPlaylistImportFeedback() {
        val cur = _playlistImportState.value
        if (cur.isImporting) return
        _playlistImportState.value = cur.copy(
            progressFraction = null,
            statusMessage = null,
            completedPlaylist = null
        )
    }

    fun cancelPlaylistImport() {
        activeImportJob?.cancel()
        activeImportJob = null
        ytDlpFallbackResolver.cancelActiveProcesses()
        PlaylistImportService.stop(appContext)
        _playlistImportState.value = _playlistImportState.value.copy(
            isImporting = false,
            progressFraction = null,
            statusMessage = "Import canceled."
        )
    }

    fun startUrlPlaylistImport(rawUrl: String) {
        val trimmedUrl = rawUrl.trim()
        if (trimmedUrl.isBlank()) return
        activeImportJob?.cancel()
        ytDlpFallbackResolver.cancelActiveProcesses()
        _playlistImportState.value = _playlistImportState.value.copy(
            isImporting = true,
            urlInput = trimmedUrl,
            progressFraction = null,
            statusMessage = "Reading playlist...",
            completedPlaylist = null
        )
        PlaylistImportService.start(appContext)

        activeImportJob = appScope.launch {
            try {
                val imported = apiClient.importPlaylistFromUrl(
                    rawUrl = trimmedUrl,
                    onProgress = { progress ->
                        when (progress) {
                            ImportProgress.Reading -> {
                                _playlistImportState.value = _playlistImportState.value.copy(
                                    progressFraction = null,
                                    statusMessage = "Reading playlist..."
                                )
                            }
                            is ImportProgress.Matching -> {
                                val frac = if (progress.total > 0) {
                                    (progress.completed.toFloat() / progress.total).coerceIn(0f, 1f)
                                } else null
                                _playlistImportState.value = _playlistImportState.value.copy(
                                    progressFraction = frac,
                                    statusMessage = "Matching songs (${progress.completed}/${progress.total})..."
                                )
                            }
                            is ImportProgress.Retrying -> {
                                val frac = if (progress.total > 0) {
                                    (progress.completed.toFloat() / progress.total).coerceIn(0f, 1f)
                                } else null
                                _playlistImportState.value = _playlistImportState.value.copy(
                                    progressFraction = frac,
                                    statusMessage = "Verifying unmatched tracks (${progress.completed}/${progress.total})..."
                                )
                            }
                            is ImportProgress.DownloadingFallback -> {
                                val frac = if (progress.total > 0) {
                                    (progress.completed.toFloat() / progress.total).coerceIn(0f, 1f)
                                } else null
                                val suffix = progress.currentTitle.trim().takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                                _playlistImportState.value = _playlistImportState.value.copy(
                                    progressFraction = frac,
                                    statusMessage = "Fetching remaining via yt-dlp (${progress.completed}/${progress.total})$suffix"
                                )
                            }
                            is ImportProgress.Saving -> {
                                _playlistImportState.value = _playlistImportState.value.copy(
                                    progressFraction = 1f,
                                    statusMessage = "Saving ${progress.matched} songs..."
                                )
                            }
                        }
                    }
                )

                val fallbackTargets = imported.unmatchedTracks.filter {
                    it.sourceUrl.isNotBlank() || it.title.isNotBlank()
                }
                if (imported.matchedSongs.isEmpty() && fallbackTargets.isEmpty()) {
                    val emptyMsg = imported.warning?.takeIf { it.isNotBlank() }
                        ?: "No matching songs found across ${imported.totalTracks} tracks."
                    _playlistImportState.value = _playlistImportState.value.copy(
                        isImporting = false,
                        progressFraction = null,
                        statusMessage = emptyMsg
                    )
                    return@launch
                }

                var createdRemotePlaylist: Playlist? = null
                if (imported.matchedSongs.isNotEmpty()) {
                    _playlistImportState.value = _playlistImportState.value.copy(
                        progressFraction = 1f,
                        statusMessage = "Saving ${imported.matchedSongs.size} songs..."
                    )
                    val saveRes = createPlaylistResult(imported.playlistName, imported.matchedSongs)
                    saveRes.onSuccess { playlist ->
                        createdRemotePlaylist = playlist
                    }.onFailure { err ->
                        if (fallbackTargets.isEmpty()) {
                            _playlistImportState.value = _playlistImportState.value.copy(
                                isImporting = false,
                                progressFraction = null,
                                statusMessage = err.message ?: "Couldn't save imported playlist."
                            )
                            return@launch
                        }
                    }
                }

                var ytDlpAddedCount = 0
                var ytDlpFailedCount = 0
                val targetPlaylistName = createdRemotePlaylist?.name ?: imported.playlistName
                if (fallbackTargets.isNotEmpty()) {
                    _playlistImportState.value = _playlistImportState.value.copy(
                        progressFraction = 0f,
                        statusMessage = "Warming up yt-dlp (${fallbackTargets.size} remaining)..."
                    )
                    ytDlpFallbackResolver.preWarm()

                    val nextCursor = AtomicInteger(0)
                    val finishedCount = AtomicInteger(0)
                    val succeededCount = AtomicInteger(0)
                    val failedCount = AtomicInteger(0)
                    val workerCount = minOf(4, fallbackTargets.size)
                    coroutineScope {
                        (0 until workerCount).map {
                            async {
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val idx = nextCursor.getAndIncrement()
                                    if (idx >= fallbackTargets.size) break
                                    val track = fallbackTargets[idx]
                                    val savedSong = importFallbackTrack(track, targetPlaylistName)
                                    currentCoroutineContext().ensureActive()
                                    if (savedSong != null) succeededCount.incrementAndGet() else failedCount.incrementAndGet()
                                    val doneNow = finishedCount.incrementAndGet()
                                    val nextPreview = if (doneNow < fallbackTargets.size) {
                                        track.title.trim().takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                                    } else ""
                                    _playlistImportState.value = _playlistImportState.value.copy(
                                        progressFraction = (doneNow.toFloat() / fallbackTargets.size).coerceIn(0f, 1f),
                                        statusMessage = "Fetching remaining via yt-dlp ($doneNow/${fallbackTargets.size})$nextPreview"
                                    )
                                }
                            }
                        }.awaitAll()
                    }
                    ytDlpAddedCount = succeededCount.get()
                    ytDlpFailedCount = failedCount.get()
                }

                val finalPlaylist = _playlists.value.firstOrNull {
                    it.name.trim().equals(targetPlaylistName.trim(), ignoreCase = true)
                } ?: createdRemotePlaylist

                if (finalPlaylist == null) {
                    val emptyMsg = imported.warning?.takeIf { it.isNotBlank() }
                        ?: "Couldn't save imported songs."
                    _playlistImportState.value = _playlistImportState.value.copy(
                        isImporting = false,
                        progressFraction = null,
                        statusMessage = emptyMsg
                    )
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
                val nextMp3Name = if (_playlistImportState.value.mp3PlaylistName == LocalTracksStore.DEFAULT_MP3_PLAYLIST_NAME) {
                    finalPlaylist.name
                } else _playlistImportState.value.mp3PlaylistName
                _playlistImportState.value = _playlistImportState.value.copy(
                    isImporting = false,
                    progressFraction = null,
                    statusMessage = summary,
                    completedPlaylist = finalPlaylist,
                    mp3PlaylistName = nextMp3Name
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Throwable) {
                _playlistImportState.value = _playlistImportState.value.copy(
                    isImporting = false,
                    progressFraction = null,
                    statusMessage = err.message ?: "Import failed"
                )
            } finally {
                PlaylistImportService.stop(appContext)
            }
        }
    }

    fun startMp3Import(uris: List<android.net.Uri>, playlistName: String) {
        if (uris.isEmpty()) return
        activeImportJob?.cancel()
        _playlistImportState.value = _playlistImportState.value.copy(
            isImporting = true,
            mp3PlaylistName = playlistName,
            progressFraction = null,
            statusMessage = "Importing ${uris.size} MP3 file(s)...",
            completedPlaylist = null
        )
        activeImportJob = appScope.launch {
            val result = importMp3Files(uris, playlistName)
            result.onSuccess { outcome ->
                val summary = if (outcome.skippedCount > 0) {
                    "Imported ${outcome.importedCount} MP3 file(s) into \"${outcome.playlist.name}\" (${outcome.skippedCount} couldn't be read)."
                } else {
                    "Imported ${outcome.importedCount} MP3 ${if (outcome.importedCount == 1) "file" else "files"} into \"${outcome.playlist.name}\"."
                }
                _playlistImportState.value = _playlistImportState.value.copy(
                    isImporting = false,
                    progressFraction = null,
                    statusMessage = summary,
                    completedPlaylist = outcome.playlist
                )
            }.onFailure { err ->
                _playlistImportState.value = _playlistImportState.value.copy(
                    isImporting = false,
                    progressFraction = null,
                    statusMessage = err.message ?: "MP3 import failed"
                )
            }
        }
    }

    fun emitToast(message: String) {
        _toastEvents.tryEmit(message)
    }

    fun preloadImage(url: String) {
        if (url.isBlank()) return
        val req = coil.request.ImageRequest.Builder(appContext)
            .data(url)
            .memoryCachePolicy(coil.request.CachePolicy.ENABLED)
            .diskCachePolicy(coil.request.CachePolicy.ENABLED)
            .build()
        coil.Coil.imageLoader(appContext).enqueue(req)
    }

    fun updateSleepTimerRemaining(ms: Long?) {
        _sleepTimerRemainingMs.value = ms
    }

    private val libraryPublishLock = Any()

    private fun publishLibraryState() {
        synchronized(libraryPublishLock) {
            val mergedPlaylists = LocalTracksStore.mergePlaylists(localTracksStore.localPlaylists, remotePlaylists)
            _playlists.value = mergedPlaylists
            _history.value = LocalTracksStore.mergeHistoryEntries(remoteHistory, localTracksStore.localHistory)
            reconcileDownloadedLocalSongs(mergedPlaylists)
        }
    }

    /**
     * Ensures already-downloaded playlists containing both matched Evi songs and local/yt-dlp
     * fallback songs register all of those offline-ready local tracks inside [downloadStore].
     */
    private fun reconcileDownloadedLocalSongs(mergedPlaylists: List<Playlist>) {
        val downloadedIds = downloadStore.downloadedSongIds.value
        val toRegister = mutableListOf<Song>()
        for (playlist in mergedPlaylists) {
            val hasDownloadedRemote = playlist.songs.any { song ->
                !LocalTracksStore.isLocalSong(song) && downloadedIds.contains(song.id)
            }
            if (!hasDownloadedRemote) continue
            for (song in playlist.songs) {
                if ((LocalTracksStore.isLocalSong(song) || song.url.startsWith("file://")) &&
                    !downloadedIds.contains(song.id) &&
                    downloadStore.resolveExistingLocalFile(song) != null
                ) {
                    toRegister += song
                }
            }
        }
        if (toRegister.isNotEmpty()) {
            downloadStore.addDownloadedSongs(toRegister)
        }
    }

    suspend fun importMp3Files(
        uris: List<android.net.Uri>,
        playlistName: String
    ): Result<LocalMp3ImportOutcome> {
        val result = localTracksStore.importMp3Uris(uris, playlistName)
        result.onSuccess { outcome ->
            publishLibraryState()
            emitToast("Imported ${outcome.importedCount} MP3 ${if (outcome.importedCount == 1) "file" else "files"} into \"${outcome.playlist.name}\"")
        }.onFailure { err ->
            emitToast(err.message ?: "MP3 import failed")
        }
        return result.map { outcome ->
            val merged = _playlists.value.firstOrNull {
                it.name.trim().equals(outcome.playlist.name.trim(), ignoreCase = true)
            }
            if (merged != null) outcome.copy(playlist = merged) else outcome
        }
    }

    suspend fun importFallbackTrack(
        track: ImportedTrack,
        playlistName: String
    ): Song? {
        val downloaded = ytDlpFallbackResolver.downloadTrack(track) ?: return null
        return try {
            localTracksStore.importLocalAudioFile(
                audioFile = downloaded.audioFile,
                titleInput = track.title.ifBlank { downloaded.title },
                artistInput = track.resolvedArtist.ifBlank { downloaded.artist },
                albumInput = track.album.ifBlank { playlistName },
                durationSecInput = if (track.duration > 0.0) track.duration else downloaded.durationSec,
                coverBytes = downloaded.coverBytes,
                playlistNameInput = playlistName
            )?.also { importedSong ->
                downloadStore.addDownloadedSong(importedSong)
                publishLibraryState()
            }
        } finally {
            downloaded.cleanupDir.deleteRecursively()
        }
    }

    fun recordSongPlay(song: Song) {
        localTracksStore.recordPlay(song)
        publishLibraryState()
    }

    suspend fun refreshSessionAndLibrary() {
        val me = runCatching { apiClient.getAuthMe() }.getOrNull()
        _currentUser.value = me?.user
        if (me?.user != null) {
            refreshLibraryOnly()
        } else {
            _likes.value = emptyList()
            _likedIds.value = emptySet()
            remotePlaylists = emptyList()
            _follows.value = emptyList()
            _followedIds.value = emptySet()
            remoteHistory = emptyList()
            _friends.value = emptyList()
            _friendRequests.value = emptyList()
            publishLibraryState()
        }
    }

    suspend fun refreshLibraryOnly() {
        val likesList = apiClient.getLikes()
        _likes.value = likesList
        _likedIds.value = likesList.map { it.id }.toSet()

        remotePlaylists = apiClient.getPlaylists()

        val followedList = apiClient.getFollows()
        _follows.value = followedList
        _followedIds.value = followedList.map { it.id }.toSet()

        remoteHistory = apiClient.getHistory()
        publishLibraryState()
        refreshFriends()
    }

    suspend fun refreshFriends() {
        val data = apiClient.getFriendsData()
        _friends.value = data.friends
        _friendRequests.value = data.requests
    }

    suspend fun sendFriendAction(action: String, target: String): FriendActionResponse {
        val resp = apiClient.friendAction(action, target)
        if (resp.ok) {
            refreshFriends()
            val message = when (action) {
                "request" -> if (resp.accepted) "Friend added" else "Friend request sent"
                "accept" -> "Friend request accepted"
                "decline" -> "Request declined"
                "cancel" -> "Request cancelled"
                "remove" -> "Friend removed"
                else -> "Updated"
            }
            emitToast(message)
        } else if (!resp.error.isNullOrBlank()) {
            emitToast(resp.error)
        }
        return resp
    }

    fun toggleLike(song: Song): Boolean {
        val wasLiked = _likedIds.value.contains(song.id)
        if (wasLiked) {
            _likes.value = _likes.value.filterNot { it.id == song.id }
            _likedIds.value = _likedIds.value - song.id
            appScope.launch { apiClient.unlikeSong(song.id) }
            emitToast("Removed from Liked Songs")
        } else {
            _likes.value = listOf(song) + _likes.value.filterNot { it.id == song.id }
            _likedIds.value = _likedIds.value + song.id
            appScope.launch { apiClient.likeSong(song) }
            emitToast("Added to Liked Songs")
        }
        return !wasLiked
    }

    fun toggleFollow(artist: Artist) {
        val wasFollowed = _followedIds.value.contains(artist.id)
        if (wasFollowed) {
            _follows.value = _follows.value.filterNot { it.id == artist.id }
            _followedIds.value = _followedIds.value - artist.id
            appScope.launch { apiClient.unfollowArtist(artist.id) }
            emitToast("Unfollowed ${artist.name}")
        } else {
            _follows.value = listOf(artist) + _follows.value.filterNot { it.id == artist.id }
            _followedIds.value = _followedIds.value + artist.id
            appScope.launch { apiClient.followArtist(artist) }
            emitToast("Following ${artist.name}")
        }
    }

    suspend fun createPlaylistResult(name: String, songs: List<Song> = emptyList()): Result<Playlist> {
        val attempt = runCatching {
            apiClient.createPlaylist(name, songs)
                ?: throw IllegalStateException("Playlist could not be saved.")
        }
        attempt.onSuccess { created ->
            remotePlaylists = listOf(created) + remotePlaylists.filterNot { it.id == created.id }
            publishLibraryState()
            emitToast("Created \"${created.name}\"")
        }.onFailure {
            refreshLibraryOnly()
        }
        return attempt
    }

    suspend fun createPlaylist(name: String, songs: List<Song> = emptyList()): Playlist? =
        createPlaylistResult(name, songs).getOrNull()

    suspend fun addSongToPlaylist(playlist: Playlist, song: Song) {
        if (LocalTracksStore.isLocalPlaylistId(playlist.id)) {
            localTracksStore.addSongToPlaylist(playlist.id, song)
            publishLibraryState()
            emitToast("Added to ${playlist.name}")
            return
        }
        if (LocalTracksStore.isLocalSong(song)) {
            localTracksStore.addSongToNamedPlaylist(playlist.name, song)
            publishLibraryState()
            emitToast("Added to ${playlist.name}")
            return
        }
        val updated = runCatching { apiClient.addSongsToPlaylist(playlist, listOf(song)) }.getOrNull()
        if (updated != null) {
            remotePlaylists = remotePlaylists.map { if (it.id == updated.id) updated else it }
            publishLibraryState()
            emitToast("Added to ${playlist.name}")
        } else {
            val localUpdated = playlist.copy(songs = playlist.songs.filterNot { it.id == song.id } + song)
            remotePlaylists = remotePlaylists.map { if (it.id == localUpdated.id) localUpdated else it }
            publishLibraryState()
            emitToast("Added to ${playlist.name}")
        }
    }

    suspend fun removeSongFromPlaylist(playlist: Playlist, songId: String) {
        if (LocalTracksStore.isLocalPlaylistId(playlist.id)) {
            localTracksStore.removeSongFromPlaylist(playlist.id, songId)
            publishLibraryState()
            emitToast("Removed from ${playlist.name}")
            return
        }
        if (LocalTracksStore.isLocalSongId(songId)) {
            localTracksStore.removeSongFromNamedPlaylist(playlist.name, songId)
            publishLibraryState()
            emitToast("Removed from ${playlist.name}")
            return
        }
        val remoteTarget = remotePlaylists.firstOrNull { it.id == playlist.id } ?: playlist
        val updated = runCatching { apiClient.removeSongFromPlaylist(remoteTarget, songId) }.getOrNull()
        if (updated != null) {
            remotePlaylists = remotePlaylists.map { if (it.id == updated.id) updated else it }
            publishLibraryState()
            emitToast("Removed from ${playlist.name}")
        } else {
            val localUpdated = remoteTarget.copy(songs = remoteTarget.songs.filterNot { it.id == songId })
            remotePlaylists = remotePlaylists.map { if (it.id == localUpdated.id) localUpdated else it }
            publishLibraryState()
            emitToast("Removed from ${playlist.name}")
        }
    }

    suspend fun renamePlaylist(playlist: Playlist, newName: String) {
        if (LocalTracksStore.isLocalPlaylistId(playlist.id)) {
            if (localTracksStore.renamePlaylist(playlist.id, newName) != null) {
                publishLibraryState()
                emitToast("Renamed playlist")
            }
            return
        }
        localTracksStore.renameNamedPlaylist(playlist.name, newName)
        val remoteTarget = remotePlaylists.firstOrNull { it.id == playlist.id } ?: playlist
        val updated = runCatching { apiClient.renamePlaylist(remoteTarget, newName) }.getOrNull()
        if (updated != null) {
            remotePlaylists = remotePlaylists.map { if (it.id == updated.id) updated else it }
            publishLibraryState()
            emitToast("Renamed playlist")
        }
    }

    suspend fun deletePlaylist(playlistId: String) {
        if (LocalTracksStore.isLocalPlaylistId(playlistId)) {
            localTracksStore.deletePlaylist(playlistId)
            publishLibraryState()
            emitToast("Playlist deleted")
            return
        }
        val targetName = remotePlaylists.firstOrNull { it.id == playlistId }?.name
        if (!targetName.isNullOrBlank()) {
            localTracksStore.deleteNamedPlaylist(targetName)
        }
        remotePlaylists = remotePlaylists.filterNot { it.id == playlistId }
        publishLibraryState()
        apiClient.deletePlaylist(playlistId)
        emitToast("Playlist deleted")
    }

    suspend fun signOut() {
        stopListeningAlong(silent = true)
        apiClient.logout()
        _currentUser.value = null
        _likes.value = emptyList()
        _likedIds.value = emptySet()
        remotePlaylists = emptyList()
        _follows.value = emptyList()
        _followedIds.value = emptySet()
        remoteHistory = emptyList()
        _friends.value = emptyList()
        _friendRequests.value = emptyList()
        publishLibraryState()
        emitToast("Signed out")
    }
}
