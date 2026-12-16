package wtf.evi.mobile.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import wtf.evi.mobile.AppContainer
import wtf.evi.mobile.EviApplication
import wtf.evi.mobile.MainActivity
import wtf.evi.mobile.R
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.store.SavedPlaybackState
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(UnstableApi::class)
class EviPlaybackService : MediaSessionService() {

    private lateinit var container: AppContainer
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var sessionPlayer: EviForwardingPlayer
    private var mediaSession: MediaSession? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var radioFetchJob: Job? = null
    private var trimAutoplayJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var statsTickJob: Job? = null
    private var errorRetryJob: Job? = null
    private var audioRecoveryJob: Job? = null
    private var audioInitTimeoutJob: Job? = null
    private var rebuildJob: Job? = null
    private val audioHealthTracker = AudioHealthTracker()
    private val pendingForceFreshDecoder = AtomicBoolean(false)
    private var queueGeneration: Long = 0L
    private var isAppendingRadio: Boolean = false
    private var isRestoringPlaybackState: Boolean = false
    private var pendingRestoreMediaId: String? = null
    private var suppressNextRebuildTimeline: Boolean = false
    private var suppressNextRebuildTransition: Boolean = false
    private var accumulatedListenMs: Long = 0L
    private var lastReportedSongId: String? = null
    private var lastSongFractionRef: Song? = null
    private var lastSongPositionMs: Long = 0L

    private fun buildConfiguredExoPlayer(freshSessionId: Int?): ExoPlayer {
        val mediaSourceFactory = EviMediaSourceSupport.buildMediaSourceFactory(
            context = this,
            streamingHttpClient = container.streamingHttpClient
        )

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 45_000,
                /* bufferForPlaybackMs = */ 500,
                /* bufferForPlaybackAfterRebufferMs = */ 1_000
            )
            .setBackBuffer(
                /* backBufferDurationMs = */ 60_000,
                /* retainBackBufferFromKeyframe = */ true
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                val bufferSizeProvider = DefaultAudioTrackBufferSizeProvider.Builder()
                    .setMinPcmBufferDurationUs(100_000)
                    .setMaxPcmBufferDurationUs(220_000)
                    .setPcmBufferMultiplicationFactor(2)
                    .build()
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                    .setAudioTrackBufferSizeProvider(bufferSizeProvider)
                    .setAudioProcessors(arrayOf(container.equalizerProcessor))
                    .build()
            }

            override fun buildAudioRenderers(
                context: android.content.Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>
            ) {
                val renderer = object : MediaCodecAudioRenderer(
                    context,
                    codecAdapterFactory,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    audioSink
                ) {
                    override fun canReuseCodec(
                        codecInfo: MediaCodecInfo,
                        oldFormat: Format,
                        newFormat: Format
                    ): DecoderReuseEvaluation {
                        val forceFresh = pendingForceFreshDecoder.compareAndSet(true, false)
                        if (!PlaybackAudioPolicy.shouldReuseAudioCodec(oldFormat, newFormat, forceFresh)) {
                            return DecoderReuseEvaluation(
                                codecInfo.name,
                                oldFormat,
                                newFormat,
                                DecoderReuseEvaluation.REUSE_RESULT_NO,
                                DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE
                            )
                        }
                        return super.canReuseCodec(codecInfo, oldFormat, newFormat)
                    }
                }
                out.add(renderer)
            }
        }
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setMediaCodecSelector(PlaybackAudioPolicy.preferSoftwareAudioDecoders())
            .setEnableDecoderFallback(true)
            .setEnableAudioFloatOutput(false)

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        PlaybackAudioPolicy.configureExoPlayerAudioSafety(player)
        if (freshSessionId != null && freshSessionId > 0) {
            player.audioSessionId = freshSessionId
        }
        player.addListener(playerListener)
        player.addAnalyticsListener(audioHealthListener)
        return player
    }

    override fun onCreate() {
        super.onCreate()
        container = (application as EviApplication).container
        ensureNotificationChannel()

        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelId(CHANNEL_ID)
            .setNotificationId(NOTIFICATION_ID)
            .build()
        notificationProvider.setSmallIcon(R.drawable.ic_notification)
        setMediaNotificationProvider(notificationProvider)

        exoPlayer = buildConfiguredExoPlayer(freshSessionId = null)
        sessionPlayer = EviForwardingPlayer(exoPlayer)
        restorePersistedPlaybackState()

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_NOW_PLAYING, true)
        }
        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, sessionPlayer)
            .setSessionActivity(sessionActivity)
            .setBitmapLoader(OkHttpBitmapLoader(this, container.httpClient))
            .setCallback(SessionCallback())
            .build()

        refreshCustomLayout()

        serviceScope.launch {
            container.likedIds.collectLatest {
                refreshCustomLayout()
            }
        }

        startTelemetryLoop()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        persistCurrentPlaybackState(forceSave = true, forceCommit = true)
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        persistCurrentPlaybackState(forceSave = true, forceCommit = true)
        flushListenStats()
        errorRetryJob?.cancel()
        audioRecoveryJob?.cancel()
        audioInitTimeoutJob?.cancel()
        rebuildJob?.cancel()
        trimAutoplayJob?.cancel()
        sleepTimerJob?.cancel()
        cancelPendingRadioFetch()
        statsTickJob?.cancel()
        serviceScope.cancel()
        mediaSession?.release()
        mediaSession = null
        exoPlayer.removeAnalyticsListener(audioHealthListener)
        exoPlayer.removeListener(playerListener)
        exoPlayer.release()
        EviMediaSourceSupport.clearAllTransientCaches()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.playback_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = getString(R.string.playback_channel_description)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun toMediaItemWithOfflineCheck(song: Song, isAutoplay: Boolean = false): MediaItem {
        val quality = container.settingsStore.settings.value.audioQuality
        val localAudio = container.downloadStore.getDownloadedAudioFile(song.id)
        val localThumb = container.downloadStore.getDownloadedThumbFile(song.id)
        return MediaItemMapper.toMediaItem(song, quality, localAudio, localThumb, isAutoplay = isAutoplay)
    }

    private fun restorePersistedPlaybackState() {
        val saved = container.playbackStateStore.load() ?: return
        val items = saved.queue.mapIndexed { idx, song ->
            val hydratedSong = if (idx == saved.currentIndex && song.duration <= 0.0 && saved.durationMs > 0L) {
                song.copy(duration = saved.durationMs / 1000.0)
            } else {
                song
            }
            toMediaItemWithOfflineCheck(hydratedSong)
        }
        val restoredSong = saved.queue.getOrNull(saved.currentIndex)
        isRestoringPlaybackState = true
        pendingRestoreMediaId = restoredSong?.id
        try {
            exoPlayer.playWhenReady = false
            exoPlayer.shuffleModeEnabled = saved.shuffleEnabled
            exoPlayer.repeatMode = saved.repeatMode
            exoPlayer.setMediaItems(items, saved.currentIndex, saved.positionMs)
            lastSongFractionRef = restoredSong
            lastSongPositionMs = saved.positionMs
            lastReportedSongId = restoredSong?.id
        } finally {
            isRestoringPlaybackState = false
        }
        refreshCustomLayout()
    }

    private fun persistCurrentPlaybackState(
        forceSave: Boolean = false,
        forceCommit: Boolean = false
    ) {
        if (isRestoringPlaybackState || rebuildJob?.isActive == true) return
        val count = exoPlayer.mediaItemCount
        val idx = exoPlayer.currentMediaItemIndex
        if (count <= 0 || idx !in 0 until count) return

        val queue = buildList(count) {
            for (i in 0 until count) {
                MediaItemMapper.fromMediaItem(exoPlayer.getMediaItemAt(i))?.let { add(it) }
            }
        }
        if (idx !in queue.indices) return

        val currentSong = queue[idx]
        val rawPos = if (exoPlayer.playbackState == Player.STATE_ENDED) {
            0L
        } else {
            exoPlayer.currentPosition.coerceAtLeast(0L)
        }
        val effectiveDur = EviMediaSourceSupport.resolveEffectiveDurationMs(
            playerDurationMs = exoPlayer.duration,
            metadataDurationMs = currentSong.durationMs,
            previousDurationMs = 0L
        )
        container.playbackStateStore.save(
            SavedPlaybackState(
                queue = queue,
                currentIndex = idx,
                positionMs = rawPos,
                durationMs = effectiveDur,
                shuffleEnabled = exoPlayer.shuffleModeEnabled,
                repeatMode = exoPlayer.repeatMode,
                updatedAtMs = System.currentTimeMillis()
            ),
            forceSave = forceSave,
            forceCommit = forceCommit
        )
    }

    private fun refreshCustomLayout() {
        val session = mediaSession ?: return
        val currentSong = MediaItemMapper.fromMediaItem(exoPlayer.currentMediaItem)
        val isLiked = currentSong != null && container.likedIds.value.contains(currentSong.id)

        val likeButton = CommandButton.Builder(
            if (isLiked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
        )
            .setDisplayName(if (isLiked) "Unlike" else "Like")
            .setCustomIconResId(if (isLiked) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline)
            .setSessionCommand(SessionCommand(ACTION_TOGGLE_LIKE, Bundle.EMPTY))
            .build()

        session.setCustomLayout(listOf(likeButton))
    }

    private fun cancelPendingRadioFetch() {
        radioFetchJob?.cancel()
        radioFetchJob = null
    }

    private fun scheduleAudioHealthCheck() {
        audioRecoveryJob?.cancel()
        audioRecoveryJob = serviceScope.launch {
            delay(PlaybackAudioPolicy.AUDIO_HEALTH_CHECK_DELAY_MS)
            if (audioHealthTracker.shouldRecoverForStalledAudioTrack(
                    playbackState = exoPlayer.playbackState,
                    isPlaying = exoPlayer.isPlaying,
                    volume = exoPlayer.volume
                )
            ) {
                rebuildExoPlayerAndResume()
            }
        }
    }

    private fun scheduleAudioInitTimeoutCheck() {
        if (audioHealthTracker.audioPositionAdvancing) return
        audioInitTimeoutJob?.cancel()
        audioInitTimeoutJob = serviceScope.launch {
            delay(PlaybackAudioPolicy.PCM_SILENCE_CHECK_DELAY_MS)
            if (audioHealthTracker.shouldRecoverForStalledAudioTrack(
                    playbackState = exoPlayer.playbackState,
                    isPlaying = exoPlayer.isPlaying,
                    volume = exoPlayer.volume,
                    sustainedSilenceCheckElapsed = true
                )
            ) {
                rebuildExoPlayerAndResume()
            }
        }
    }

    /**
     * Tears down a wedged/muted `ExoPlayer`, `MediaCodecAudioRenderer`, `DefaultAudioSink`, and
     * OS `audioSessionId`, waiting briefly for `AudioTrackAudioOutput.releaseAudioTrackAsync()` to
     * finish releasing native AudioFlinger tracks before rebuilding cleanly at the exact position.
     */
    private fun rebuildExoPlayerAndResume() {
        if (!exoPlayer.playWhenReady || exoPlayer.mediaItemCount == 0 || rebuildJob?.isActive == true) return
        audioHealthTracker.markRecoveryAttempted()
        audioRecoveryJob?.cancel()
        audioRecoveryJob = null
        audioInitTimeoutJob?.cancel()
        audioInitTimeoutJob = null
        errorRetryJob?.cancel()
        errorRetryJob = null
        pendingForceFreshDecoder.set(true)

        val itemCount = exoPlayer.mediaItemCount
        val items = (0 until itemCount).map { exoPlayer.getMediaItemAt(it) }
        val targetIdx = exoPlayer.currentMediaItemIndex.coerceIn(0, items.lastIndex)
        val resumePosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
        val repeatMode = exoPlayer.repeatMode
        val shuffleMode = exoPlayer.shuffleModeEnabled

        val oldPlayer = exoPlayer
        oldPlayer.removeAnalyticsListener(audioHealthListener)
        oldPlayer.removeListener(playerListener)
        oldPlayer.release()

        // Bind a live player synchronously so MediaSession/MediaController never touch a released
        // ExoPlayer during the short wait for AudioTrackAudioOutput.releaseAudioTrackAsync().
        suppressNextRebuildTimeline = true
        suppressNextRebuildTransition = true
        val freshSessionId = PlaybackAudioPolicy.generateFreshAudioSessionId(this)
        val newPlayer = buildConfiguredExoPlayer(freshSessionId)
        exoPlayer = newPlayer
        sessionPlayer = EviForwardingPlayer(newPlayer)
        mediaSession?.player = sessionPlayer

        newPlayer.repeatMode = repeatMode
        newPlayer.shuffleModeEnabled = shuffleMode
        newPlayer.setMediaItems(items, targetIdx, resumePosMs)
        newPlayer.playWhenReady = true

        rebuildJob = serviceScope.launch {
            delay(PlaybackAudioPolicy.PLAYER_REBUILD_RELEASE_WAIT_MS)
            if (exoPlayer === newPlayer && newPlayer.playbackState == Player.STATE_IDLE) {
                newPlayer.prepare()
                newPlayer.play()
            }
        }
    }

    private fun startSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        if (minutes <= 0) {
            container.updateSleepTimerRemaining(null)
            return
        }
        val totalMs = minutes * 60_000L
        container.updateSleepTimerRemaining(totalMs)
        sleepTimerJob = serviceScope.launch {
            var remaining = totalMs
            while (remaining > 0L) {
                delay(1000L)
                remaining -= 1000L
                container.updateSleepTimerRemaining(remaining.coerceAtLeast(0L))
            }
            exoPlayer.pause()
            container.updateSleepTimerRemaining(null)
            container.emitToast("Sleep timer paused playback")
        }
    }

    private fun ensureAutoplayRadioIfNeeded(forceJumpToNext: Boolean = false) {
        if (!container.settingsStore.settings.value.autoplayRadio) return
        // When ANY loop/repeat mode is active (REPEAT_MODE_ALL or REPEAT_MODE_ONE),
        // NEVER fetch or append radio tracks. The playback queue MUST strictly stay within playlist bounds!
        if (exoPlayer.repeatMode != Player.REPEAT_MODE_OFF && !forceJumpToNext) return
        val current = MediaItemMapper.fromMediaItem(exoPlayer.currentMediaItem) ?: return
        val remaining = exoPlayer.mediaItemCount - 1 - exoPlayer.currentMediaItemIndex
        if (!forceJumpToNext && remaining > 1) return
        if (forceJumpToNext) {
            cancelPendingRadioFetch()
        } else if (radioFetchJob?.isActive == true) {
            return
        }

        val requestGen = queueGeneration
        val requestSongId = current.id
        radioFetchJob = serviceScope.launch {
            val recent = buildList {
                val start = (exoPlayer.currentMediaItemIndex - 3).coerceAtLeast(0)
                for (i in start..exoPlayer.currentMediaItemIndex) {
                    if (i in 0 until exoPlayer.mediaItemCount) {
                        MediaItemMapper.fromMediaItem(exoPlayer.getMediaItemAt(i))?.let { add(it) }
                    }
                }
            }
            val nextSongs = runCatching { container.apiClient.getNextSongs(current, recent) }.getOrDefault(emptyList())
            val existingIds = buildSet {
                for (i in 0 until exoPlayer.mediaItemCount) {
                    MediaItemMapper.fromMediaItem(exoPlayer.getMediaItemAt(i))?.id?.let { add(it) }
                }
            }
            var fresh = nextSongs.filter { it.id.isNotBlank() && it.id !in existingIds }
            if (fresh.isEmpty()) {
                val recs = runCatching { container.apiClient.getRecommendations() }.getOrDefault(emptyList())
                fresh = recs.filter { it.id.isNotBlank() && it.id !in existingIds }
            }
            if (fresh.isEmpty()) {
                val trending = runCatching { container.apiClient.getTrending() }.getOrNull()
                fresh = trending?.songs.orEmpty().filter { it.id.isNotBlank() && it.id !in existingIds }
            }

            radioFetchJob = null
            if (!PlaybackAudioPolicy.shouldApplyAutoplayRadioResult(
                    requestGeneration = requestGen,
                    currentGeneration = queueGeneration,
                    requestSongId = requestSongId,
                    currentMediaId = exoPlayer.currentMediaItem?.mediaId,
                    repeatMode = exoPlayer.repeatMode,
                    forceJumpToNext = forceJumpToNext,
                    autoplayRadioEnabled = container.settingsStore.settings.value.autoplayRadio
                )
            ) {
                return@launch
            }

            if (fresh.isNotEmpty()) {
                val insertStart = exoPlayer.mediaItemCount
                val items = fresh.map { song ->
                    toMediaItemWithOfflineCheck(song, isAutoplay = true)
                }
                isAppendingRadio = true
                try {
                    exoPlayer.addMediaItems(items)
                } finally {
                    isAppendingRadio = false
                }
                if (forceJumpToNext) {
                    exoPlayer.seekTo(insertStart, 0L)
                    exoPlayer.play()
                }
            } else if (forceJumpToNext && exoPlayer.mediaItemCount > 0) {
                exoPlayer.seekTo(0, 0L)
                exoPlayer.play()
            }
        }
    }

    private fun trimUpcomingAutoplayTracks() {
        runCatching {
            val total = exoPlayer.mediaItemCount
            val cur = exoPlayer.currentMediaItemIndex
            if (cur < 0 || total <= cur + 1) return

            var firstAutoplayIndex = -1
            for (i in (cur + 1) until total) {
                if (MediaItemMapper.isAutoplay(exoPlayer.getMediaItemAt(i))) {
                    firstAutoplayIndex = i
                    break
                }
            }
            if (firstAutoplayIndex != -1 && firstAutoplayIndex < total) {
                exoPlayer.removeMediaItems(firstAutoplayIndex, total)
            }
        }
    }

    private fun startTelemetryLoop() {
        statsTickJob = serviceScope.launch {
            var heartbeatCounter = 0
            var persistPosCounter = 0
            while (true) {
                delay(1000L)
                val current = MediaItemMapper.fromMediaItem(exoPlayer.currentMediaItem)
                if (exoPlayer.isPlaying) {
                    accumulatedListenMs += 1000L
                    lastSongPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                    if (accumulatedListenMs >= 30_000L) {
                        flushListenStats()
                    }
                    persistPosCounter++
                    if (persistPosCounter >= 5) {
                        persistPosCounter = 0
                        persistCurrentPlaybackState()
                    }
                } else {
                    persistPosCounter = 0
                }
                heartbeatCounter++
                if (heartbeatCounter >= 15) {
                    heartbeatCounter = 0
                    if (container.currentUser.value != null) {
                        launch {
                            container.apiClient.sendHeartbeat(
                                song = current,
                                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                                playing = exoPlayer.isPlaying
                            )
                        }
                    }
                }
            }
        }
    }

    private fun flushListenStats() {
        val ms = accumulatedListenMs
        accumulatedListenMs = 0L
        if (ms > 1000L && container.currentUser.value != null) {
            serviceScope.launch {
                container.apiClient.recordListenMs(ms)
            }
        }
    }

    private val playerListener = object : Player.Listener {
        private var errorRetryCount = 0

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (isRestoringPlaybackState) return
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED && !isAppendingRadio) {
                if (suppressNextRebuildTimeline) {
                    suppressNextRebuildTimeline = false
                    return
                }
                pendingRestoreMediaId = null
                queueGeneration++
                cancelPendingRadioFetch()
                rebuildJob?.cancel()
                rebuildJob = null
                audioRecoveryJob?.cancel()
                audioRecoveryJob = null
                audioInitTimeoutJob?.cancel()
                audioInitTimeoutJob = null
            }
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                persistCurrentPlaybackState(forceSave = true)
            }
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            if (!isRestoringPlaybackState) {
                persistCurrentPlaybackState(forceSave = true)
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            if (isRestoringPlaybackState) return
            trimAutoplayJob?.cancel()
            trimAutoplayJob = null
            if (repeatMode != Player.REPEAT_MODE_OFF) {
                cancelPendingRadioFetch()
            }
            if (repeatMode == Player.REPEAT_MODE_ALL) {
                trimAutoplayJob = serviceScope.launch {
                    delay(150L)
                    if (exoPlayer.repeatMode == Player.REPEAT_MODE_ALL) {
                        trimUpcomingAutoplayTracks()
                    }
                }
            } else if (repeatMode == Player.REPEAT_MODE_OFF) {
                ensureAutoplayRadioIfNeeded(forceJumpToNext = false)
            }
            persistCurrentPlaybackState(forceSave = true)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    errorRetryCount = 0
                    errorRetryJob?.cancel()
                    errorRetryJob = null
                    if (exoPlayer.volume < 0.99f) exoPlayer.volume = 1.0f
                    exoPlayer.skipSilenceEnabled = false
                    if (audioHealthTracker.audioTrackInitialized && !audioHealthTracker.audioPositionAdvancing) {
                        scheduleAudioHealthCheck()
                    }
                    if (exoPlayer.isPlaying && !audioHealthTracker.audioPositionAdvancing) {
                        scheduleAudioInitTimeoutCheck()
                    }
                    persistCurrentPlaybackState(forceSave = false)
                }
                Player.STATE_BUFFERING, Player.STATE_IDLE -> {
                    audioRecoveryJob?.cancel()
                    audioRecoveryJob = null
                    audioInitTimeoutJob?.cancel()
                    audioInitTimeoutJob = null
                }
                Player.STATE_ENDED -> {
                    audioRecoveryJob?.cancel()
                    audioRecoveryJob = null
                    audioInitTimeoutJob?.cancel()
                    audioInitTimeoutJob = null
                    persistCurrentPlaybackState(forceSave = true)
                }
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            // If an auto-transition happened far before a remote track's known duration (e.g. a
            // prematurely truncated stream around 10s), evict the cached spans so repeat/replay
            // fetches a clean stream instead of looping a truncated cache entry.
            if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                val oldItem = oldPosition.mediaItem
                val cacheKey = oldItem?.localConfiguration?.customCacheKey
                val isRemote = oldItem?.localConfiguration?.uri?.scheme != "file"
                val expectedMs = oldItem?.mediaMetadata?.durationMs ?: 0L
                if (isRemote && !cacheKey.isNullOrBlank() && expectedMs >= 15_000L &&
                    oldPosition.positionMs in 1L until (expectedMs * 0.65).toLong()
                ) {
                    EviMediaSourceSupport.evictMemoryCache(cacheKey)
                }
            } else if (reason == Player.DISCONTINUITY_REASON_SEEK && !isRestoringPlaybackState) {
                persistCurrentPlaybackState(forceSave = true)
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (isRestoringPlaybackState) return
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                mediaItem?.mediaId != null &&
                mediaItem.mediaId == pendingRestoreMediaId &&
                exoPlayer.playbackState == Player.STATE_IDLE &&
                !exoPlayer.playWhenReady
            ) {
                pendingRestoreMediaId = null
                refreshCustomLayout()
                return
            }
            pendingRestoreMediaId = null
            errorRetryJob?.cancel()
            errorRetryJob = null
            errorRetryCount = 0
            audioRecoveryJob?.cancel()
            audioRecoveryJob = null
            audioInitTimeoutJob?.cancel()
            audioInitTimeoutJob = null

            if (exoPlayer.volume < 0.99f) exoPlayer.volume = 1.0f
            exoPlayer.skipSilenceEnabled = false

            if (suppressNextRebuildTransition) {
                suppressNextRebuildTransition = false
                refreshCustomLayout()
                return
            }

            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                cancelPendingRadioFetch()
                val mediaKey = mediaItem?.mediaId?.takeIf { it.isNotBlank() }
                    ?: mediaItem?.localConfiguration?.uri?.toString()
                audioHealthTracker.onMediaTransition(mediaKey)
            }

            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                lastSongFractionRef?.let { repeatedSong ->
                    container.recordSongPlay(repeatedSong)
                    serviceScope.launch { container.apiClient.recordListened(repeatedSong, 1.0) }
                }
                lastSongPositionMs = 0L
                refreshCustomLayout()
                return
            }

            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK &&
                exoPlayer.playWhenReady &&
                exoPlayer.playbackState == Player.STATE_IDLE
            ) {
                exoPlayer.prepare()
            }

            // Report listened fraction for previous song
            val prevSong = lastSongFractionRef
            if (prevSong != null && prevSong.durationMs > 0L) {
                val fraction = lastSongPositionMs.toDouble() / prevSong.durationMs.toDouble()
                serviceScope.launch {
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK && fraction < 0.35) {
                        container.apiClient.recordSkipped(prevSong)
                    } else {
                        container.apiClient.recordListened(prevSong, fraction)
                    }
                }
            }

            val song = MediaItemMapper.fromMediaItem(mediaItem)
            lastSongFractionRef = song
            lastSongPositionMs = 0L
            refreshCustomLayout()
            persistCurrentPlaybackState(forceSave = true)

            if (song != null && song.id != lastReportedSongId) {
                lastReportedSongId = song.id
                container.recordSongPlay(song)
                serviceScope.launch {
                    container.apiClient.recordPlayed(song)
                    if (container.currentUser.value != null) {
                        container.apiClient.sendHeartbeat(song, 0L, exoPlayer.isPlaying)
                    }
                }
            }
            ensureAutoplayRadioIfNeeded(forceJumpToNext = false)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) {
                flushListenStats()
                audioInitTimeoutJob?.cancel()
                audioInitTimeoutJob = null
                if (!isRestoringPlaybackState) {
                    persistCurrentPlaybackState(forceSave = true)
                }
            } else if (exoPlayer.playbackState == Player.STATE_READY && !audioHealthTracker.audioPositionAdvancing) {
                scheduleAudioInitTimeoutCheck()
            }
            val current = MediaItemMapper.fromMediaItem(exoPlayer.currentMediaItem)
            if (container.currentUser.value != null) {
                serviceScope.launch {
                    container.apiClient.sendHeartbeat(
                        current,
                        exoPlayer.currentPosition.coerceAtLeast(0L),
                        isPlaying
                    )
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            errorRetryJob?.cancel()
            errorRetryJob = null

            val currentItem = exoPlayer.currentMediaItem
            val curIdx = exoPlayer.currentMediaItemIndex
            val isLocalFile = currentItem?.localConfiguration?.uri?.scheme == "file"

            // 1. If a local offline file is corrupted or unreadable, purge the bad file and fall back to server stream
            if (isLocalFile && curIdx in 0 until exoPlayer.mediaItemCount) {
                val song = MediaItemMapper.fromMediaItem(currentItem)
                if (song != null) {
                    container.downloadStore.removeDownloadedSong(song.id)
                    val streamingItem = toMediaItemWithOfflineCheck(
                        song = song,
                        isAutoplay = MediaItemMapper.isAutoplay(currentItem)
                    )
                    container.emitToast("Offline copy unreadable — streaming from Evi...")
                    exoPlayer.replaceMediaItem(curIdx, streamingItem)
                    exoPlayer.seekTo(curIdx, 0L)
                    exoPlayer.prepare()
                    exoPlayer.play()
                    return
                }
            }

            // 2. Evict any corrupted/partial in-memory cache spans for the failing remote stream
            currentItem?.localConfiguration?.customCacheKey?.let { key ->
                EviMediaSourceSupport.evictMemoryCache(key)
            }

            val isNetworkOrIo = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
                error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                error.cause is java.io.IOException

            if (isNetworkOrIo && errorRetryCount < 2 && currentItem != null) {
                errorRetryCount++
                val retryAttempt = errorRetryCount
                val failedMediaId = currentItem.mediaId
                val targetPos = exoPlayer.currentPosition.coerceAtLeast(lastSongPositionMs).coerceAtLeast(0L)
                errorRetryJob = serviceScope.launch {
                    delay(650L * retryAttempt)
                    if (exoPlayer.currentMediaItem?.mediaId == failedMediaId && exoPlayer.playWhenReady) {
                        exoPlayer.seekTo(targetPos)
                        exoPlayer.prepare()
                        exoPlayer.play()
                    }
                }
                return
            }
            errorRetryCount = 0

            if (PlaybackAudioPolicy.isAudioPipelineError(error) &&
                !audioHealthTracker.recoveryAttemptedForCurrentItem &&
                exoPlayer.playWhenReady
            ) {
                rebuildExoPlayerAndResume()
                return
            }

            // Pause cleanly in REPEAT_MODE_ONE if track permanently fails to prevent infinite loop
            if (exoPlayer.repeatMode == Player.REPEAT_MODE_ONE) {
                container.emitToast("Couldn't play this track")
                exoPlayer.pause()
                return
            }

            // Only auto-advance past an unavailable song into explicit user queue items;
            // never hijack playback into an unrequested autoplay radio track when a clicked song fails.
            val nextIdx = exoPlayer.nextMediaItemIndex
            val nextItem = if (nextIdx != C.INDEX_UNSET && nextIdx in 0 until exoPlayer.mediaItemCount) {
                exoPlayer.getMediaItemAt(nextIdx)
            } else {
                null
            }
            if (exoPlayer.mediaItemCount > 1 && nextItem != null && !MediaItemMapper.isAutoplay(nextItem)) {
                container.emitToast("Skipping unavailable track")
                sessionPlayer.seekToNext()
                exoPlayer.prepare()
                exoPlayer.play()
                return
            }

            val msg = error.cause?.message.orEmpty()
            val userMsg = when {
                msg.contains("403") || msg.contains("401") ->
                    "Sign in with your Evi account to play tracks"
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                    "Network error while streaming track"
                else -> "Couldn't play this track (${error.errorCodeName})"
            }
            container.emitToast(userMsg)
        }
    }

    private inner class EviForwardingPlayer(player: ExoPlayer) : ForwardingPlayer(player) {
        override fun getAvailableCommands(): Player.Commands {
            val base = super.getAvailableCommands()
            return if (mediaItemCount > 0) {
                base.buildUpon()
                    .add(COMMAND_SEEK_TO_PREVIOUS)
                    .add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .add(COMMAND_SEEK_TO_NEXT)
                    .add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .build()
            } else {
                base
            }
        }

        override fun isCommandAvailable(command: Int): Boolean {
            if (mediaItemCount > 0 && (
                    command == COMMAND_SEEK_TO_PREVIOUS ||
                        command == COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ||
                        command == COMMAND_SEEK_TO_NEXT ||
                        command == COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
                    )
            ) {
                return true
            }
            return super.isCommandAvailable(command)
        }

        override fun hasNextMediaItem(): Boolean {
            if (mediaItemCount <= 0) return false
            if (repeatMode == REPEAT_MODE_ALL || repeatMode == REPEAT_MODE_ONE) return true
            if (container.settingsStore.settings.value.autoplayRadio) return true
            return super.hasNextMediaItem()
        }

        override fun hasPreviousMediaItem(): Boolean {
            if (mediaItemCount <= 0) return false
            if (currentPosition > 3000L) return true
            if (repeatMode == REPEAT_MODE_ALL) return true
            return super.hasPreviousMediaItem()
        }

        override fun play() {
            if (playbackState == Player.STATE_IDLE && mediaItemCount > 0) {
                prepare()
            }
            super.play()
        }

        override fun seekToNext() {
            if (mediaItemCount <= 0) return
            errorRetryJob?.cancel()
            errorRetryJob = null
            audioRecoveryJob?.cancel()
            audioRecoveryJob = null
            if (exoPlayer.volume < 0.99f) exoPlayer.volume = 1.0f
            if (repeatMode == REPEAT_MODE_ONE && mediaItemCount > 1) {
                val nextIdx = wrappedPlayer.currentTimeline
                    .getNextWindowIndex(currentMediaItemIndex, REPEAT_MODE_ALL, shuffleModeEnabled)
                    .takeIf { it != C.INDEX_UNSET && it in 0 until mediaItemCount }
                    ?: ((currentMediaItemIndex + 1) % mediaItemCount)
                seekTo(nextIdx, 0L)
                play()
            } else if (super.hasNextMediaItem()) {
                super.seekToNextMediaItem()
            } else if (repeatMode == REPEAT_MODE_ALL) {
                val firstIdx = wrappedPlayer.currentTimeline
                    .getFirstWindowIndex(shuffleModeEnabled)
                    .takeIf { it in 0 until mediaItemCount } ?: 0
                seekTo(firstIdx, 0L)
                play()
            } else if (repeatMode == REPEAT_MODE_OFF && container.settingsStore.settings.value.autoplayRadio) {
                ensureAutoplayRadioIfNeeded(forceJumpToNext = true)
            }
        }

        override fun seekToNextMediaItem() {
            seekToNext()
        }

        override fun seekToPrevious() {
            if (mediaItemCount <= 0) return
            errorRetryJob?.cancel()
            errorRetryJob = null
            audioRecoveryJob?.cancel()
            audioRecoveryJob = null
            if (exoPlayer.volume < 0.99f) exoPlayer.volume = 1.0f
            if (currentPosition > 3000L) {
                seekTo(0L)
            } else if (super.hasPreviousMediaItem()) {
                super.seekToPreviousMediaItem()
            } else if (repeatMode == REPEAT_MODE_ALL && mediaItemCount > 1) {
                val lastIdx = wrappedPlayer.currentTimeline
                    .getLastWindowIndex(shuffleModeEnabled)
                    .takeIf { it in 0 until mediaItemCount } ?: (mediaItemCount - 1)
                seekTo(lastIdx, 0L)
                play()
            } else {
                seekTo(0L)
            }
        }

        override fun seekToPreviousMediaItem() {
            seekToPrevious()
        }
    }

    /** Monitors low-level AudioTrack health to catch silent/stalled output after rapid skips. */
    private val audioHealthListener = object : AnalyticsListener {
        override fun onAudioTrackInitialized(
            eventTime: AnalyticsListener.EventTime,
            audioTrackConfig: AudioSink.AudioTrackConfig
        ) {
            audioHealthTracker.onAudioTrackInitialized()
            scheduleAudioHealthCheck()
        }

        override fun onAudioPositionAdvancing(
            eventTime: AnalyticsListener.EventTime,
            playoutStartSystemTimeMs: Long
        ) {
            audioHealthTracker.onAudioPositionAdvancing()
            audioRecoveryJob?.cancel()
            audioRecoveryJob = null
            audioInitTimeoutJob?.cancel()
            audioInitTimeoutJob = null
        }

        override fun onVolumeChanged(eventTime: AnalyticsListener.EventTime, volume: Float) {
            if (volume < 0.99f && exoPlayer.playWhenReady) {
                exoPlayer.volume = 1.0f
            }
        }

        override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
            if (audioHealthTracker.shouldRecoverOnSinkOrCodecError(exoPlayer.playbackState, exoPlayer.playWhenReady)) {
                serviceScope.launch { rebuildExoPlayerAndResume() }
            }
        }

        override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
            if (audioHealthTracker.shouldRecoverOnSinkOrCodecError(exoPlayer.playbackState, exoPlayer.playWhenReady)) {
                serviceScope.launch { rebuildExoPlayerAndResume() }
            }
        }
    }

    private inner class SessionCallback : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(ACTION_TOGGLE_LIKE, Bundle.EMPTY))
                .add(SessionCommand(ACTION_SET_SLEEP_TIMER, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                ACTION_TOGGLE_LIKE -> {
                    val song = MediaItemMapper.fromMediaItem(exoPlayer.currentMediaItem)
                    if (song != null) {
                        container.toggleLike(song)
                        refreshCustomLayout()
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_SET_SLEEP_TIMER -> {
                    val minutes = args.getInt(ARG_SLEEP_MINUTES, 0)
                    startSleepTimer(minutes)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }
    }

    companion object {
        const val CHANNEL_ID = "evi_playback"
        const val NOTIFICATION_ID = 1001
        const val EXTRA_OPEN_NOW_PLAYING = "open_now_playing"
        const val ACTION_TOGGLE_LIKE = "wtf.evi.mobile.TOGGLE_LIKE"
        const val ACTION_SET_SLEEP_TIMER = "wtf.evi.mobile.SET_SLEEP_TIMER"
        const val ARG_SLEEP_MINUTES = "sleep_minutes"
    }
}
