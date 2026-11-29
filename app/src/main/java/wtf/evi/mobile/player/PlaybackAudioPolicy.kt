package wtf.evi.mobile.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import wtf.evi.mobile.data.model.AppSettings
import wtf.evi.mobile.data.model.EqPreset

/**
 * Audio-engine safety configuration, EQ activation gating, burst-skip coalescing math, and
 * silent-AudioTrack watchdog state used across [EviPlaybackService] and [PlaybackController].
 */
object PlaybackAudioPolicy {
    const val EFFECT_SETTLE_DEBOUNCE_MS = 280L
    const val EFFECT_LIVE_ADJUST_DEBOUNCE_MS = 50L
    const val AUDIO_HEALTH_CHECK_DELAY_MS = 1_800L
    const val SKIP_BURST_THRESHOLD_MS = 180L
    const val SKIP_COALESCE_SETTLE_MS = 150L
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

    /** Returns true when a custom or preset graphic EQ curve should be instantiated. */
    fun wantsEqualizer(settings: AppSettings): Boolean =
        settings.eqEnabled && settings.eqPreset != EqPreset.FLAT

    /** Resolves effective normalized BassBoost strength in `[0f, 1f]`. */
    fun effectiveBassBoostStrength(settings: AppSettings): Float {
        if (!settings.eqEnabled) return 0f
        val presetBassBoost = when (settings.eqPreset) {
            EqPreset.BASS_BOOST -> 0.85f
            EqPreset.HIP_HOP -> 0.60f
            EqPreset.ELECTRONIC, EqPreset.DANCE -> 0.55f
            EqPreset.ROCK -> 0.35f
            else -> 0f
        }
        return maxOf(settings.bassBoostStrength, presetBassBoost).coerceIn(0f, 1f)
    }

    /** Resolves effective normalized Virtualizer strength in `[0f, 1f]`. */
    fun effectiveVirtualizerStrength(settings: AppSettings): Float {
        if (!settings.eqEnabled) return 0f
        val presetVirtualizer = when (settings.eqPreset) {
            EqPreset.ELECTRONIC, EqPreset.DANCE -> 0.60f
            EqPreset.VOCAL, EqPreset.ACOUSTIC -> 0.40f
            EqPreset.ROCK -> 0.30f
            else -> 0f
        }
        return maxOf(settings.virtualizerStrength, presetVirtualizer).coerceIn(0f, 1f)
    }

    /**
     * Returns true only when at least one DSP effect is actually active; avoids broadcasting
     * unused `AudioEffect` sessions that race with rapid `AudioTrack` teardown on skip bursts.
     */
    fun hasActiveAudioEffects(settings: AppSettings): Boolean =
        wantsEqualizer(settings) ||
            effectiveBassBoostStrength(settings) > 0.05f ||
            effectiveVirtualizerStrength(settings) > 0.05f

    data class RapidSkipDecision(
        val targetIndex: Int,
        val restartCurrent: Boolean,
        val coalesceDelayMs: Long
    )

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
        val isBurst = hasPendingCoalescedSkip || elapsedSinceLastSkipMs in 0L..SKIP_BURST_THRESHOLD_MS
        val delayMs = if (isBurst) SKIP_COALESCE_SETTLE_MS else 0L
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
 * Tracks per-item `AudioTrack` initialization and PCM position progression so silent sink
 * failures (non-fatal sink errors, muted volumes, or hung AudioFlinger chains after rapid skips)
 * can trigger one bounded self-recovery without interrupting healthy playback.
 */
class AudioHealthTracker {
    var currentMediaKey: String? = null
        private set
    var audioTrackInitialized: Boolean = false
        private set
    var audioPositionAdvancing: Boolean = false
        private set
    var recoveryAttemptedForCurrentItem: Boolean = false
        private set

    fun onMediaTransition(mediaKey: String?) {
        currentMediaKey = mediaKey
        audioTrackInitialized = false
        audioPositionAdvancing = false
        recoveryAttemptedForCurrentItem = false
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
        volume: Float
    ): Boolean {
        if (recoveryAttemptedForCurrentItem) return false
        if (playbackState != Player.STATE_READY || !isPlaying || !audioTrackInitialized) return false
        return !audioPositionAdvancing || volume < 0.99f
    }

    fun markRecoveryAttempted() {
        recoveryAttemptedForCurrentItem = true
        audioTrackInitialized = false
        audioPositionAdvancing = false
    }
}
