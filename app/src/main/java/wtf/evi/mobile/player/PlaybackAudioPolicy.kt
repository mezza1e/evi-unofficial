package wtf.evi.mobile.player

import android.content.Context
import android.media.AudioManager
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Audio-engine safety configuration, burst-skip coalescing math, autoplay radio generation guards,
 * PCM silence detection, and AudioTrack stall watchdog state across [EviPlaybackService] and
 * [PlaybackController].
 */
object PlaybackAudioPolicy {
    const val AUDIO_HEALTH_CHECK_DELAY_MS = 1_800L
    const val PCM_SILENCE_CHECK_DELAY_MS = 2_200L
    const val PLAYER_REBUILD_RELEASE_WAIT_MS = 60L
    const val MIN_SILENT_PCM_BYTES_FOR_STALL = 131_072L // ~0.75s+ of 44.1kHz stereo 16-bit PCM
    const val SKIP_BURST_THRESHOLD_MS = 350L
    const val SKIP_COALESCE_SETTLE_MS = 180L
    private const val PREVIOUS_RESTART_THRESHOLD_MS = 3_000L

    /** Applies defensive ExoPlayer audio defaults to avoid silent offload and gain drift. */
    @OptIn(UnstableApi::class)
    fun configureExoPlayerAudioSafety(player: ExoPlayer) {
        val offloadPrefs = TrackSelectionParameters.AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setAudioOffloadPreferences(offloadPrefs)
            .build()
        player.skipSilenceEnabled = false
        player.volume = 1.0f
    }

    /** Allocates a fresh platform AudioTrack session ID (`> 0`), or `null` if unavailable. */
    fun generateFreshAudioSessionId(context: Context): Int? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return runCatching { am.generateAudioSessionId() }
            .getOrNull()
            ?.takeIf { it != AudioManager.ERROR && it > 0 }
    }

    /** Returns true when a MediaCodec name belongs to AOSP's deterministic software decoder suite. */
    fun isSoftwareDecoderName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.startsWith("c2.android.") ||
            lower.startsWith("omx.google.") ||
            lower.startsWith("c2.google.")
    }

    /**
     * Wraps [delegate] so audio MIME types prioritize AOSP software decoders (`c2.android.*` /
     * `OMX.google.*` / `softwareOnly`) over vendor hardware codecs that can emit mis-scaled
     * 24-bit/float PCM or retain stale SBR/filterbank noise across track changes.
     */
    @OptIn(UnstableApi::class)
    fun preferSoftwareAudioDecoders(
        delegate: MediaCodecSelector = MediaCodecSelector.DEFAULT
    ): MediaCodecSelector {
        return MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val infos = delegate.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            if (!MimeTypes.isAudio(mimeType) || infos.size <= 1) {
                infos
            } else {
                val (software, hardware) = infos.partition { info ->
                    (Build.VERSION.SDK_INT >= 29 && info.softwareOnly) || isSoftwareDecoderName(info.name)
                }
                software + hardware
            }
        }
    }

    /**
     * Allows reusing an open audio codec only on seamless same-item loops (`oldFormat == newFormat`)
     * when no decoder reset is pending; distinct tracks always get a clean decoder instance so
     * leftover filterbank, SBR, or bit-reservoir state cannot bleed noise into the next song.
     */
    @OptIn(UnstableApi::class)
    fun shouldReuseAudioCodec(
        oldFormat: Format,
        newFormat: Format,
        forceFreshDecoder: Boolean
    ): Boolean = !forceFreshDecoder && oldFormat == newFormat

    /** Returns true when [error] is an audio sink or audio decoder failure recoverable via player reset. */
    fun isAudioPipelineError(error: PlaybackException): Boolean {
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> true
            else -> false
        }
    }

    /**
     * Guards async autoplay radio responses so stale in-flight `/api/next` calls from an earlier
     * queue or skipped song can never hijack a newly chosen queue (e.g. clicking a song in Liked Songs).
     */
    fun shouldApplyAutoplayRadioResult(
        requestGeneration: Long,
        currentGeneration: Long,
        requestSongId: String,
        currentMediaId: String?,
        repeatMode: Int,
        forceJumpToNext: Boolean,
        autoplayRadioEnabled: Boolean
    ): Boolean {
        if (!autoplayRadioEnabled) return false
        if (requestGeneration != currentGeneration) return false
        if (requestSongId.isBlank() || requestSongId != currentMediaId) return false
        if (repeatMode != Player.REPEAT_MODE_OFF && !forceJumpToNext) return false
        return true
    }

    data class RapidSkipDecision(
        val targetIndex: Int,
        val restartCurrent: Boolean,
        val coalesceDelayMs: Long
    )

    /**
     * Returns `0L` for isolated single play/skip clicks and [SKIP_COALESCE_SETTLE_MS] when clicks
     * arrive within [SKIP_BURST_THRESHOLD_MS] so AudioTrack/MediaCodec are never churned mid-release.
     */
    fun computeBurstCoalesceDelayMs(
        hasPendingBurst: Boolean,
        elapsedSinceLastTapMs: Long
    ): Long = if (hasPendingBurst || elapsedSinceLastTapMs in 0L..SKIP_BURST_THRESHOLD_MS) {
        SKIP_COALESCE_SETTLE_MS
    } else {
        0L
    }

    /**
     * Computes the target queue index and settle delay for next/previous taps.
     * Normal single taps ([elapsedSinceLastSkipMs] > [SKIP_BURST_THRESHOLD_MS]) execute with
     * `coalesceDelayMs = 0L`; rapid burst taps advance UI immediately and coalesce the player
     * seek by [SKIP_COALESCE_SETTLE_MS] so ExoPlayer/AudioFlinger are not thrashed mid-flush.
     */
    fun computeRapidSkipStep(
        currentIndex: Int,
        itemCount: Int,
        direction: Int,
        repeatMode: Int,
        shuffleEnabled: Boolean,
        timeline: Timeline?,
        currentPositionMs: Long,
        hasPendingCoalescedSkip: Boolean,
        elapsedSinceLastSkipMs: Long
    ): RapidSkipDecision? {
        if (itemCount <= 0) return null
        val safeCurrent = currentIndex.coerceIn(0, itemCount - 1)
        val delayMs = computeBurstCoalesceDelayMs(hasPendingCoalescedSkip, elapsedSinceLastSkipMs)
        val usableTimeline = timeline?.takeIf { !it.isEmpty && it.windowCount == itemCount }

        if (direction >= 0) {
            val effectiveRepeat = if (repeatMode == Player.REPEAT_MODE_ONE) {
                Player.REPEAT_MODE_ALL
            } else {
                repeatMode
            }
            val nextIdx = usableTimeline?.getNextWindowIndex(safeCurrent, effectiveRepeat, shuffleEnabled)
                ?: when {
                    safeCurrent + 1 < itemCount -> safeCurrent + 1
                    effectiveRepeat == Player.REPEAT_MODE_ALL -> 0
                    else -> C.INDEX_UNSET
                }
            if (nextIdx == C.INDEX_UNSET || nextIdx !in 0 until itemCount) return null
            return RapidSkipDecision(
                targetIndex = nextIdx,
                restartCurrent = false,
                coalesceDelayMs = delayMs
            )
        }

        if (!hasPendingCoalescedSkip && currentPositionMs > PREVIOUS_RESTART_THRESHOLD_MS) {
            return RapidSkipDecision(
                targetIndex = safeCurrent,
                restartCurrent = true,
                coalesceDelayMs = 0L
            )
        }

        val effectivePrevRepeat = if (repeatMode == Player.REPEAT_MODE_ALL) {
            Player.REPEAT_MODE_ALL
        } else {
            Player.REPEAT_MODE_OFF
        }
        val prevIdx = usableTimeline?.getPreviousWindowIndex(safeCurrent, effectivePrevRepeat, shuffleEnabled)
            ?: when {
                safeCurrent > 0 -> safeCurrent - 1
                effectivePrevRepeat == Player.REPEAT_MODE_ALL -> itemCount - 1
                else -> C.INDEX_UNSET
            }
        if (prevIdx == C.INDEX_UNSET || prevIdx !in 0 until itemCount) {
            return RapidSkipDecision(
                targetIndex = safeCurrent,
                restartCurrent = true,
                coalesceDelayMs = delayMs
            )
        }
        return RapidSkipDecision(
            targetIndex = prevIdx,
            restartCurrent = false,
            coalesceDelayMs = delayMs
        )
    }
}

/**
 * Zero-allocation PCM activity tracker invoked from ExoPlayer's audio thread via `TeeAudioProcessor`.
 * Once non-zero samples are observed on the current track, subsequent buffers return immediately.
 */
class PcmActivityTracker {
    @Volatile
    var observedNonZeroPcm: Boolean = false
        private set

    @Volatile
    var observedPcmBytes: Long = 0L
        private set

    fun reset() {
        observedNonZeroPcm = false
        observedPcmBytes = 0L
    }

    fun onPcmBuffer(buffer: ByteBuffer) {
        if (observedNonZeroPcm) return
        val start = buffer.position()
        val limit = buffer.limit()
        val len = (limit - start).coerceAtLeast(0)
        if (len <= 0) return
        observedPcmBytes += len
        for (i in start until limit) {
            if (buffer.get(i) != 0.toByte()) {
                observedNonZeroPcm = true
                break
            }
        }
    }
}

/**
 * Tracks per-item `AudioTrack` initialization, PCM playback progression, and decoder non-silence so
 * wedged decoders/sinks trigger one bounded full player rebuild without disturbing healthy tracks.
 */
class AudioHealthTracker {
    var currentMediaKey: String? = null
        private set
    private var lastRecoveredMediaKey: String? = null
    var audioTrackInitialized: Boolean = false
        private set
    var audioPositionAdvancing: Boolean = false
        private set
    var recoveryAttemptedForCurrentItem: Boolean = false
        private set
    var transitionCount: Int = 0
        private set

    fun hasHadPriorTransitions(): Boolean = transitionCount > 1

    fun onMediaTransition(mediaKey: String?) {
        val sameRecoveredKey = mediaKey != null && mediaKey == lastRecoveredMediaKey
        if (!sameRecoveredKey) {
            lastRecoveredMediaKey = null
        }
        currentMediaKey = mediaKey
        audioTrackInitialized = false
        audioPositionAdvancing = false
        recoveryAttemptedForCurrentItem = sameRecoveredKey
        transitionCount++
    }

    fun onAudioTrackInitialized() {
        audioTrackInitialized = true
    }

    fun onAudioPositionAdvancing() {
        audioPositionAdvancing = true
    }

    fun shouldRecoverOnSinkOrCodecError(playbackState: Int, playWhenReady: Boolean): Boolean {
        if (recoveryAttemptedForCurrentItem) return false
        return playWhenReady && playbackState != Player.STATE_ENDED
    }

    fun shouldRecoverForStalledAudioTrack(
        playbackState: Int,
        isPlaying: Boolean,
        volume: Float,
        observedNonZeroPcm: Boolean = true,
        observedPcmBytes: Long = 0L,
        sustainedSilenceCheckElapsed: Boolean = false
    ): Boolean {
        if (recoveryAttemptedForCurrentItem) return false
        if (playbackState != Player.STATE_READY || !isPlaying) return false
        if (volume < 0.99f) return true
        if (audioTrackInitialized && !audioPositionAdvancing) return true
        if (!audioTrackInitialized && sustainedSilenceCheckElapsed) return true
        if (!observedNonZeroPcm &&
            (observedPcmBytes >= PlaybackAudioPolicy.MIN_SILENT_PCM_BYTES_FOR_STALL ||
                sustainedSilenceCheckElapsed)
        ) {
            return true
        }
        return false
    }

    fun markRecoveryAttempted() {
        recoveryAttemptedForCurrentItem = true
        lastRecoveredMediaKey = currentMediaKey
        audioTrackInitialized = false
        audioPositionAdvancing = false
    }
}
