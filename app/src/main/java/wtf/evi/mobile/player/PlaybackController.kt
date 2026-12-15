package wtf.evi.mobile.player

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import wtf.evi.mobile.AppContainer
import wtf.evi.mobile.data.model.Song

data class PlaybackUiState(
    val currentSong: Song? = null,
    val queue: List<Song> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val seekPendingPositionMs: Long? = null
)

class PlaybackController(
    private val context: Context,
    private val container: AppContainer
) {
    private data class PendingQueueLoad(
        val songs: List<Song>,
        val startIndex: Int,
        val shuffle: Boolean
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var controller: MediaController? = null
    private var tickerJob: Job? = null
    private var pendingSeekTargetMs: Long? = null
    private var lastSeekTimestampMs: Long = 0L
    private var pendingSkipJob: Job? = null
    private var pendingSkipTargetIndex: Int? = null
    private var pendingQueueLoad: PendingQueueLoad? = null
    private var lastTrackChangeTapMs: Long = -PlaybackAudioPolicy.SKIP_BURST_THRESHOLD_MS - 1L
    private var cachedQueue: List<Song> = emptyList()

    private fun hasPendingTrackChange(): Boolean =
        pendingQueueLoad != null || pendingSkipTargetIndex != null

    private val _state = MutableStateFlow(container.playbackStateStore.toInitialUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    fun connect() {
        if (controller != null) return
        scope.launch {
            runCatching {
                val token = SessionToken(context, ComponentName(context, EviPlaybackService::class.java))
                val mc = MediaController.Builder(context, token).buildAsync().await()
                controller = mc
                mc.addListener(controllerListener)
                syncFromPlayer(mc, fullQueueRefresh = true)
                startPositionTicker()
            }
        }
    }

    fun disconnect() {
        tickerJob?.cancel()
        cancelPendingSkip(resetLastTap = true)
        controller?.removeListener(controllerListener)
        controller?.release()
        controller = null
        cachedQueue = emptyList()
    }

    private fun startPositionTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                val mc = controller
                if (mc != null && !hasPendingTrackChange() &&
                    (mc.isPlaying || mc.playbackState == Player.STATE_BUFFERING)
                ) {
                    val cur = _state.value
                    val targetMs = pendingSeekTargetMs
                    val now = System.currentTimeMillis()
                    val actualPos = mc.currentPosition.coerceAtLeast(0L)

                    val effectivePos = if (targetMs != null) {
                        val diff = kotlin.math.abs(actualPos - targetMs)
                        val elapsed = now - lastSeekTimestampMs
                        if (diff < 1500L || (mc.playbackState == Player.STATE_READY && elapsed > 1200L) || elapsed > 4000L) {
                            pendingSeekTargetMs = null
                            actualPos
                        } else {
                            targetMs
                        }
                    } else {
                        actualPos
                    }

                    val metaDur = cur.currentSong?.durationMs ?: 0L
                    val prevDur = if (cur.currentSong?.id == _state.value.currentSong?.id) cur.durationMs else 0L
                    val dur = EviMediaSourceSupport.resolveEffectiveDurationMs(
                        playerDurationMs = mc.duration,
                        metadataDurationMs = metaDur,
                        previousDurationMs = prevDur
                    )
                    _state.value = cur.copy(
                        positionMs = effectivePos,
                        seekPendingPositionMs = pendingSeekTargetMs,
                        durationMs = dur,
                        bufferedMs = mc.bufferedPosition.coerceAtLeast(0L)
                    )
                }
                delay(100L)
            }
        }
    }

    private fun syncFromPlayer(mc: MediaController, fullQueueRefresh: Boolean = false) {
        val stagedLoad = pendingQueueLoad
        if (stagedLoad != null) {
            val safeIdx = stagedLoad.startIndex.coerceIn(0, stagedLoad.songs.lastIndex)
            val stagedSong = stagedLoad.songs[safeIdx]
            _state.value = PlaybackUiState(
                currentSong = stagedSong,
                queue = stagedLoad.songs,
                currentIndex = safeIdx,
                isPlaying = true,
                isBuffering = true,
                positionMs = 0L,
                seekPendingPositionMs = null,
                durationMs = stagedSong.durationMs.coerceAtLeast(0L),
                bufferedMs = 0L,
                shuffleEnabled = stagedLoad.shuffle,
                repeatMode = mc.repeatMode
            )
            return
        }

        val queue = if (fullQueueRefresh || cachedQueue.size != mc.mediaItemCount || cachedQueue.isEmpty()) {
            val q = (0 until mc.mediaItemCount).mapNotNull { idx ->
                MediaItemMapper.fromMediaItem(mc.getMediaItemAt(idx))
            }
            cachedQueue = q
            q
        } else {
            cachedQueue
        }
        val actualIdx = mc.currentMediaItemIndex.takeIf { it in queue.indices } ?: -1
        val pendingIdx = pendingSkipTargetIndex?.takeIf { it in queue.indices }
        val currentIdx = pendingIdx ?: actualIdx
        val currentSong = if (pendingIdx != null) {
            queue[pendingIdx]
        } else {
            MediaItemMapper.fromMediaItem(mc.currentMediaItem)
        }
        val prevState = _state.value
        val prevDurForSameSong = if (prevState.currentSong?.id == currentSong?.id) prevState.durationMs else 0L
        val dur = if (pendingIdx != null && pendingIdx != actualIdx) {
            currentSong?.durationMs?.coerceAtLeast(0L) ?: 0L
        } else {
            EviMediaSourceSupport.resolveEffectiveDurationMs(
                playerDurationMs = mc.duration,
                metadataDurationMs = currentSong?.durationMs ?: 0L,
                previousDurationMs = prevDurForSameSong
            )
        }
        val effectivePos = if (pendingIdx != null && pendingIdx != actualIdx) {
            0L
        } else {
            val targetMs = pendingSeekTargetMs
            val now = System.currentTimeMillis()
            val actualPos = mc.currentPosition.coerceAtLeast(0L)
            if (targetMs != null) {
                val diff = kotlin.math.abs(actualPos - targetMs)
                val elapsed = now - lastSeekTimestampMs
                if (diff < 1500L || (mc.playbackState == Player.STATE_READY && elapsed > 1200L) || elapsed > 4000L) {
                    pendingSeekTargetMs = null
                    actualPos
                } else {
                    targetMs
                }
            } else {
                actualPos
            }
        }

        _state.value = PlaybackUiState(
            currentSong = currentSong,
            queue = queue,
            currentIndex = currentIdx,
            isPlaying = mc.isPlaying,
            isBuffering = mc.playbackState == Player.STATE_BUFFERING,
            positionMs = effectivePos,
            seekPendingPositionMs = if (pendingIdx != null && pendingIdx != actualIdx) null else pendingSeekTargetMs,
            durationMs = dur,
            bufferedMs = if (pendingIdx != null && pendingIdx != actualIdx) 0L else mc.bufferedPosition.coerceAtLeast(0L),
            shuffleEnabled = mc.shuffleModeEnabled,
            repeatMode = mc.repeatMode
        )
    }

    private val controllerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) ||
                events.contains(Player.EVENT_PLAYER_ERROR)
            ) {
                pendingSeekTargetMs = null
            } else if (events.contains(Player.EVENT_POSITION_DISCONTINUITY) &&
                player.playbackState == Player.STATE_READY
            ) {
                pendingSeekTargetMs = null
            }
            val needsQueueRefresh = events.contains(Player.EVENT_TIMELINE_CHANGED) ||
                events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)
            controller?.let { syncFromPlayer(it, fullQueueRefresh = needsQueueRefresh) }
        }
    }

    private fun toMediaItemWithOfflineCheck(song: Song): MediaItem {
        val quality = container.settingsStore.settings.value.audioQuality
        val audioFile = container.downloadStore.getDownloadedAudioFile(song.id)
        val thumbFile = container.downloadStore.getDownloadedThumbFile(song.id)
        return MediaItemMapper.toMediaItem(song, quality, audioFile, thumbFile)
    }

    private fun commitQueueLoad(
        mc: MediaController,
        songs: List<Song>,
        startIndex: Int,
        shuffle: Boolean,
        resumePlay: Boolean = true
    ) {
        cachedQueue = emptyList()
        val items = songs.map { toMediaItemWithOfflineCheck(it) }
        val safeIdx = startIndex.coerceIn(0, items.lastIndex)
        mc.shuffleModeEnabled = shuffle
        mc.setMediaItems(items, safeIdx, 0L)
        mc.prepare()
        if (resumePlay) mc.play()
        syncFromPlayer(mc, fullQueueRefresh = true)
    }

    fun playListenAlongTrack(song: Song, startPositionMs: Long = 0L) {
        val mc = controller ?: return
        val curId = _state.value.currentSong?.id
        if (curId == song.id && mc.playbackState != Player.STATE_IDLE) {
            if (!mc.isPlaying) mc.play()
            return
        }
        val safePos = startPositionMs.coerceAtLeast(0L)
        pendingSkipJob?.cancel()
        pendingSkipTargetIndex = null
        pendingQueueLoad = null
        cachedQueue = emptyList()
        val item = toMediaItemWithOfflineCheck(song)
        mc.shuffleModeEnabled = false
        mc.setMediaItems(listOf(item), 0, safePos)
        mc.prepare()
        mc.play()
        syncFromPlayer(mc, fullQueueRefresh = true)
    }

    private fun scheduleQueueLoad(songs: List<Song>, startIndex: Int, shuffle: Boolean, delayMs: Long) {
        val safeIdx = startIndex.coerceIn(0, songs.lastIndex)
        pendingSkipJob?.cancel()
        pendingSkipTargetIndex = null
        pendingQueueLoad = PendingQueueLoad(songs, safeIdx, shuffle)
        cachedQueue = songs

        val targetSong = songs[safeIdx]
        _state.value = _state.value.copy(
            currentSong = targetSong,
            queue = songs,
            currentIndex = safeIdx,
            isPlaying = true,
            isBuffering = true,
            positionMs = 0L,
            seekPendingPositionMs = null,
            durationMs = targetSong.durationMs.coerceAtLeast(0L),
            bufferedMs = 0L,
            shuffleEnabled = shuffle
        )

        pendingSkipJob = scope.launch {
            delay(delayMs)
            val load = pendingQueueLoad
            pendingQueueLoad = null
            pendingSkipJob = null
            val activeMc = controller ?: return@launch
            if (load != null) {
                commitQueueLoad(activeMc, load.songs, load.startIndex, load.shuffle)
            }
        }
    }

    private fun scheduleExistingQueueSeek(mc: MediaController, targetIndex: Int, restartCurrent: Boolean, delayMs: Long) {
        pendingSkipJob?.cancel()
        pendingQueueLoad = null
        pendingSkipTargetIndex = targetIndex

        val queue = _state.value.queue
        val targetSong = queue.getOrNull(targetIndex)
            ?: if (targetIndex in 0 until mc.mediaItemCount) {
                MediaItemMapper.fromMediaItem(mc.getMediaItemAt(targetIndex))
            } else {
                null
            }
        _state.value = _state.value.copy(
            currentSong = targetSong ?: _state.value.currentSong,
            currentIndex = if (targetIndex in queue.indices) targetIndex else _state.value.currentIndex,
            positionMs = 0L,
            seekPendingPositionMs = null,
            durationMs = targetSong?.durationMs?.takeIf { it > 0L } ?: 0L,
            bufferedMs = 0L
        )

        pendingSkipJob = scope.launch {
            delay(delayMs)
            val targetIdx = pendingSkipTargetIndex
            pendingSkipTargetIndex = null
            pendingSkipJob = null
            val activeMc = controller ?: return@launch
            if (targetIdx != null && targetIdx in 0 until activeMc.mediaItemCount) {
                executeSkipCommit(activeMc, targetIdx, restartCurrent)
            }
        }
    }

    fun playQueue(songs: List<Song>, startIndex: Int = 0, shuffle: Boolean = false) {
        val clean = songs.filter { it.id.isNotBlank() }
        if (clean.isEmpty()) return
        val mc = controller ?: return
        pendingSeekTargetMs = null
        val safeIdx = startIndex.coerceIn(0, clean.lastIndex)
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastTrackChangeTapMs
        lastTrackChangeTapMs = now

        val delayMs = PlaybackAudioPolicy.computeBurstCoalesceDelayMs(hasPendingTrackChange(), elapsed)
        if (delayMs <= 0L) {
            cancelPendingSkip(resetLastTap = false)
            commitQueueLoad(mc, clean, safeIdx, shuffle)
            return
        }
        scheduleQueueLoad(clean, safeIdx, shuffle, delayMs)
    }

    fun playAtQueueIndex(index: Int) {
        val mc = controller ?: return
        pendingSeekTargetMs = null
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastTrackChangeTapMs
        lastTrackChangeTapMs = now

        val stagedLoad = pendingQueueLoad
        val validRange = stagedLoad?.songs?.indices ?: (0 until mc.mediaItemCount)
        if (index !in validRange) return

        val delayMs = PlaybackAudioPolicy.computeBurstCoalesceDelayMs(hasPendingTrackChange(), elapsed)
        if (stagedLoad != null) {
            if (delayMs <= 0L) {
                cancelPendingSkip(resetLastTap = false)
                commitQueueLoad(mc, stagedLoad.songs, index, stagedLoad.shuffle)
            } else {
                scheduleQueueLoad(stagedLoad.songs, index, stagedLoad.shuffle, delayMs)
            }
            return
        }

        if (delayMs <= 0L) {
            cancelPendingSkip(resetLastTap = false)
            executeSkipCommit(mc, index, restartCurrent = false)
            return
        }
        scheduleExistingQueueSeek(mc, index, restartCurrent = false, delayMs = delayMs)
    }

    fun playNext(song: Song) {
        val mc = controller ?: return
        commitPendingSkipIfAny(mc, resumePlay = false)
        val item = toMediaItemWithOfflineCheck(song)
        if (mc.mediaItemCount == 0) {
            playQueue(listOf(song), 0)
            return
        }
        val insertIndex = (mc.currentMediaItemIndex + 1).coerceAtMost(mc.mediaItemCount)
        mc.addMediaItem(insertIndex, item)
        container.emitToast("Playing next: ${song.title}")
        syncFromPlayer(mc, fullQueueRefresh = true)
    }

    fun addToQueue(songs: List<Song>) {
        val clean = songs.filter { it.id.isNotBlank() }
        if (clean.isEmpty()) return
        val mc = controller ?: return
        commitPendingSkipIfAny(mc, resumePlay = false)
        if (mc.mediaItemCount == 0) {
            playQueue(clean, 0)
            return
        }
        mc.addMediaItems(clean.map { toMediaItemWithOfflineCheck(it) })
        val label = if (clean.size == 1) "Added \"${clean.first().title}\" to queue" else "Added ${clean.size} songs to queue"
        container.emitToast(label)
        syncFromPlayer(mc, fullQueueRefresh = true)
    }

    fun togglePlayPause() {
        val mc = controller ?: return
        commitPendingSkipIfAny(mc, resumePlay = false)
        if (mc.isPlaying) {
            mc.pause()
        } else {
            if (mc.playbackState == Player.STATE_IDLE && mc.mediaItemCount > 0) {
                mc.prepare()
            }
            mc.play()
        }
    }

    fun seekTo(positionMs: Long) {
        val mc = controller ?: return
        commitPendingSkipIfAny(mc, resumePlay = false)
        val safePos = positionMs.coerceAtLeast(0L)
        pendingSeekTargetMs = safePos
        lastSeekTimestampMs = System.currentTimeMillis()
        _state.value = _state.value.copy(
            positionMs = safePos,
            seekPendingPositionMs = safePos
        )
        mc.seekTo(safePos)
    }

    private fun cancelPendingSkip(resetLastTap: Boolean = false) {
        pendingSkipJob?.cancel()
        pendingSkipJob = null
        pendingSkipTargetIndex = null
        pendingQueueLoad = null
        if (resetLastTap) {
            lastTrackChangeTapMs = -PlaybackAudioPolicy.SKIP_BURST_THRESHOLD_MS - 1L
        }
    }

    private fun commitPendingSkipIfAny(mc: MediaController, resumePlay: Boolean) {
        val stagedLoad = pendingQueueLoad
        val targetIdx = pendingSkipTargetIndex
        if (stagedLoad == null && targetIdx == null) return
        cancelPendingSkip(resetLastTap = false)
        if (stagedLoad != null) {
            commitQueueLoad(mc, stagedLoad.songs, stagedLoad.startIndex, stagedLoad.shuffle, resumePlay)
            return
        }
        if (targetIdx != null && targetIdx in 0 until mc.mediaItemCount) {
            mc.seekTo(targetIdx, 0L)
            if (mc.playbackState == Player.STATE_IDLE) mc.prepare()
            if (resumePlay) mc.play()
        }
    }

    private fun executeSkipCommit(mc: MediaController, targetIndex: Int, restartCurrent: Boolean) {
        if (restartCurrent) {
            mc.seekTo(0L)
            if (mc.playbackState == Player.STATE_IDLE) mc.prepare()
            mc.play()
            return
        }
        mc.seekTo(targetIndex, 0L)
        if (mc.playbackState == Player.STATE_IDLE) mc.prepare()
        mc.play()
    }

    private fun performSkip(direction: Int) {
        val mc = controller ?: return
        pendingSeekTargetMs = null
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastTrackChangeTapMs
        lastTrackChangeTapMs = now

        val stagedLoad = pendingQueueLoad
        if (stagedLoad != null) {
            val decision = PlaybackAudioPolicy.computeRapidSkipStep(
                currentIndex = stagedLoad.startIndex,
                itemCount = stagedLoad.songs.size,
                direction = direction,
                repeatMode = mc.repeatMode,
                shuffleEnabled = stagedLoad.shuffle,
                timeline = null,
                currentPositionMs = 0L,
                hasPendingCoalescedSkip = true,
                elapsedSinceLastSkipMs = elapsed
            )
            if (decision != null) {
                scheduleQueueLoad(stagedLoad.songs, decision.targetIndex, stagedLoad.shuffle, PlaybackAudioPolicy.SKIP_COALESCE_SETTLE_MS)
                return
            }
            commitPendingSkipIfAny(mc, resumePlay = false)
            if (direction >= 0) mc.seekToNext() else mc.seekToPrevious()
            return
        }

        val baseIndex = pendingSkipTargetIndex ?: mc.currentMediaItemIndex
        val decision = PlaybackAudioPolicy.computeRapidSkipStep(
            currentIndex = baseIndex,
            itemCount = mc.mediaItemCount,
            direction = direction,
            repeatMode = mc.repeatMode,
            shuffleEnabled = mc.shuffleModeEnabled,
            timeline = mc.currentTimeline,
            currentPositionMs = mc.currentPosition.coerceAtLeast(0L),
            hasPendingCoalescedSkip = pendingSkipTargetIndex != null,
            elapsedSinceLastSkipMs = elapsed
        )

        if (decision == null) {
            commitPendingSkipIfAny(mc, resumePlay = false)
            if (direction >= 0) mc.seekToNext() else mc.seekToPrevious()
            return
        }

        if (decision.coalesceDelayMs <= 0L) {
            cancelPendingSkip(resetLastTap = false)
            executeSkipCommit(mc, decision.targetIndex, decision.restartCurrent)
            return
        }

        scheduleExistingQueueSeek(mc, decision.targetIndex, decision.restartCurrent, decision.coalesceDelayMs)
    }

    fun skipNext() {
        performSkip(direction = +1)
    }

    fun skipPrevious() {
        performSkip(direction = -1)
    }

    fun toggleShuffle() {
        val mc = controller ?: return
        commitPendingSkipIfAny(mc, resumePlay = true)
        mc.shuffleModeEnabled = !mc.shuffleModeEnabled
        syncFromPlayer(mc)
    }

    fun cycleRepeat() {
        val mc = controller ?: return
        commitPendingSkipIfAny(mc, resumePlay = true)
        mc.repeatMode = when (mc.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        syncFromPlayer(mc)
    }

    fun removeFromQueue(index: Int) {
        val mc = controller ?: return
        commitPendingSkipIfAny(mc, resumePlay = false)
        if (index in 0 until mc.mediaItemCount && index != mc.currentMediaItemIndex) {
            mc.removeMediaItem(index)
            syncFromPlayer(mc, fullQueueRefresh = true)
        }
    }

    fun clearUpcomingQueue() {
        val mc = controller ?: return
        commitPendingSkipIfAny(mc, resumePlay = false)
        val cur = mc.currentMediaItemIndex
        if (cur >= 0 && mc.mediaItemCount > cur + 1) {
            mc.removeMediaItems(cur + 1, mc.mediaItemCount)
            syncFromPlayer(mc, fullQueueRefresh = true)
        }
    }

    fun setSleepTimer(minutes: Int) {
        val mc = controller ?: return
        val args = Bundle().apply {
            putInt(EviPlaybackService.ARG_SLEEP_MINUTES, minutes)
        }
        mc.sendCustomCommand(SessionCommand(EviPlaybackService.ACTION_SET_SLEEP_TIMER, Bundle.EMPTY), args)
        if (minutes > 0) {
            container.emitToast("Sleep timer set for $minutes min")
        } else {
            container.emitToast("Sleep timer turned off")
        }
    }

    fun refreshStreamQuality() {
        val mc = controller ?: return
        commitPendingSkipIfAny(mc, resumePlay = false)
        val cur = _state.value
        if (cur.queue.isEmpty() || cur.currentIndex !in cur.queue.indices) return
        val wasPlaying = mc.isPlaying
        val wasPrepared = mc.playbackState != Player.STATE_IDLE
        val pos = mc.currentPosition.coerceAtLeast(0L)
        val items = cur.queue.map { toMediaItemWithOfflineCheck(it) }
        cachedQueue = emptyList()
        mc.setMediaItems(items, cur.currentIndex, pos)
        if (wasPlaying || wasPrepared) {
            mc.prepare()
        }
        if (wasPlaying) mc.play()
        syncFromPlayer(mc, fullQueueRefresh = true)
    }
}
