package wtf.evi.mobile

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import wtf.evi.mobile.data.model.AppSettings
import wtf.evi.mobile.data.model.EqPreset
import wtf.evi.mobile.player.AudioHealthTracker
import wtf.evi.mobile.player.PlaybackAudioPolicy

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PlaybackAudioPolicyTest {

    @Test
    fun configureExoPlayerAudioSafety_disablesOffloadAndEnsuresFullGain() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val player = TestExoPlayerBuilder(context).build()
        try {
            player.volume = 0f
            player.skipSilenceEnabled = true

            PlaybackAudioPolicy.configureExoPlayerAudioSafety(player)

            assertEquals(
                TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED,
                player.trackSelectionParameters.audioOffloadPreferences.audioOffloadMode
            )
            assertFalse(player.skipSilenceEnabled)
            assertEquals(1.0f, player.volume, 0.0001f)
        } finally {
            player.release()
        }
    }

    @Test
    fun hasActiveAudioEffects_gatesSessionBroadcastsWhenEffectsInactive() {
        assertFalse(PlaybackAudioPolicy.hasActiveAudioEffects(AppSettings(eqEnabled = false, eqPreset = EqPreset.BASS_BOOST, bassBoostStrength = 0.8f)))
        assertFalse(PlaybackAudioPolicy.hasActiveAudioEffects(AppSettings(eqEnabled = true, eqPreset = EqPreset.FLAT, bassBoostStrength = 0.05f, virtualizerStrength = 0.05f)))

        assertTrue(PlaybackAudioPolicy.hasActiveAudioEffects(AppSettings(eqEnabled = true, eqPreset = EqPreset.ROCK)))
        assertTrue(PlaybackAudioPolicy.hasActiveAudioEffects(AppSettings(eqEnabled = true, eqPreset = EqPreset.FLAT, bassBoostStrength = 0.1f)))
        assertTrue(PlaybackAudioPolicy.hasActiveAudioEffects(AppSettings(eqEnabled = true, eqPreset = EqPreset.FLAT, virtualizerStrength = 0.2f)))
    }

    @Test
    fun computeRapidSkipStep_keepsSingleSkipInstantAndCoalescesBurstTaps() {
        val firstTap = PlaybackAudioPolicy.computeRapidSkipStep(
            currentIndex = 0,
            itemCount = 6,
            direction = +1,
            repeatMode = Player.REPEAT_MODE_OFF,
            shuffleEnabled = false,
            timeline = null,
            currentPositionMs = 5_000L,
            hasPendingCoalescedSkip = false,
            elapsedSinceLastSkipMs = 500L
        )
        assertNotNull(firstTap)
        assertEquals(1, firstTap!!.targetIndex)
        assertEquals(0L, firstTap.coalesceDelayMs)

        // Rapid second tap arrives 70ms later -> coalesced with 150ms settle window
        val burstTap1 = PlaybackAudioPolicy.computeRapidSkipStep(
            currentIndex = firstTap.targetIndex,
            itemCount = 6,
            direction = +1,
            repeatMode = Player.REPEAT_MODE_OFF,
            shuffleEnabled = false,
            timeline = null,
            currentPositionMs = 0L,
            hasPendingCoalescedSkip = false,
            elapsedSinceLastSkipMs = 70L
        )
        assertEquals(2, burstTap1!!.targetIndex)
        assertEquals(PlaybackAudioPolicy.SKIP_COALESCE_SETTLE_MS, burstTap1.coalesceDelayMs)

        // Rapid third tap continues advancing virtual index cleanly
        val burstTap2 = PlaybackAudioPolicy.computeRapidSkipStep(
            currentIndex = burstTap1.targetIndex,
            itemCount = 6,
            direction = +1,
            repeatMode = Player.REPEAT_MODE_OFF,
            shuffleEnabled = false,
            timeline = null,
            currentPositionMs = 0L,
            hasPendingCoalescedSkip = true,
            elapsedSinceLastSkipMs = 60L
        )
        assertEquals(3, burstTap2!!.targetIndex)
        assertEquals(PlaybackAudioPolicy.SKIP_COALESCE_SETTLE_MS, burstTap2.coalesceDelayMs)

        // End of non-repeating queue returns null so autoplay radio fallback can run
        val endTap = PlaybackAudioPolicy.computeRapidSkipStep(
            currentIndex = 5,
            itemCount = 6,
            direction = +1,
            repeatMode = Player.REPEAT_MODE_OFF,
            shuffleEnabled = false,
            timeline = null,
            currentPositionMs = 0L,
            hasPendingCoalescedSkip = true,
            elapsedSinceLastSkipMs = 50L
        )
        assertNull(endTap)

        // REPEAT_MODE_ONE wraps on explicit skipNext
        val repeatOneWrap = PlaybackAudioPolicy.computeRapidSkipStep(
            currentIndex = 5,
            itemCount = 6,
            direction = +1,
            repeatMode = Player.REPEAT_MODE_ONE,
            shuffleEnabled = false,
            timeline = null,
            currentPositionMs = 0L,
            hasPendingCoalescedSkip = true,
            elapsedSinceLastSkipMs = 50L
        )
        assertEquals(0, repeatOneWrap!!.targetIndex)
    }

    @Test
    fun computeRapidSkipStep_previousRestartsOnceThenStepsBackwardDuringBurst() {
        val restartCurrent = PlaybackAudioPolicy.computeRapidSkipStep(
            currentIndex = 3,
            itemCount = 6,
            direction = -1,
            repeatMode = Player.REPEAT_MODE_OFF,
            shuffleEnabled = false,
            timeline = null,
            currentPositionMs = 12_000L,
            hasPendingCoalescedSkip = false,
            elapsedSinceLastSkipMs = 900L
        )!!
        assertTrue(restartCurrent.restartCurrent)
        assertEquals(3, restartCurrent.targetIndex)
        assertEquals(0L, restartCurrent.coalesceDelayMs)

        // Once coalescing previous skips, step backward regardless of underlying track position
        val prevBurst = PlaybackAudioPolicy.computeRapidSkipStep(
            currentIndex = 3,
            itemCount = 6,
            direction = -1,
            repeatMode = Player.REPEAT_MODE_OFF,
            shuffleEnabled = false,
            timeline = null,
            currentPositionMs = 12_000L,
            hasPendingCoalescedSkip = true,
            elapsedSinceLastSkipMs = 80L
        )!!
        assertFalse(prevBurst.restartCurrent)
        assertEquals(2, prevBurst.targetIndex)
        assertEquals(PlaybackAudioPolicy.SKIP_COALESCE_SETTLE_MS, prevBurst.coalesceDelayMs)
    }

    @Test
    fun computeRapidSkipStep_followsTimelineShuffleOrder() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val player = TestExoPlayerBuilder(context).build()
        try {
            val items = (0 until 5).map { idx ->
                MediaItem.Builder().setMediaId("s$idx").setUri("https://example.invalid/$idx.mp3").build()
            }
            player.setMediaItems(items)
            player.shuffleModeEnabled = true

            val timeline: Timeline = player.currentTimeline
            val expectedNext = timeline.getNextWindowIndex(2, Player.REPEAT_MODE_ALL, true)
            assertTrue(expectedNext != C.INDEX_UNSET && expectedNext in 0 until 5)

            val decision = PlaybackAudioPolicy.computeRapidSkipStep(
                currentIndex = 2,
                itemCount = 5,
                direction = +1,
                repeatMode = Player.REPEAT_MODE_OFF,
                shuffleEnabled = true,
                timeline = timeline,
                currentPositionMs = 0L,
                hasPendingCoalescedSkip = true,
                elapsedSinceLastSkipMs = 60L
            )
            val expectedOffNext = timeline.getNextWindowIndex(2, Player.REPEAT_MODE_OFF, true)
            if (expectedOffNext == C.INDEX_UNSET) {
                assertNull(decision)
            } else {
                assertEquals(expectedOffNext, decision?.targetIndex)
            }
        } finally {
            player.release()
        }
    }

    @Test
    fun audioHealthTracker_detectsSilentStallsAndCapsRecoveryToOncePerTransition() {
        val tracker = AudioHealthTracker()
        tracker.onMediaTransition("track_1")

        // Before AudioTrack initialization -> no stall flagged
        assertFalse(tracker.shouldRecoverForStalledAudioTrack(Player.STATE_READY, isPlaying = true, volume = 1.0f))

        tracker.onAudioTrackInitialized()
        // AudioTrack initialized, position not advancing -> stall detected!
        assertTrue(tracker.shouldRecoverForStalledAudioTrack(Player.STATE_READY, isPlaying = true, volume = 1.0f))

        // Once PCM advances cleanly with full volume -> healthy!
        tracker.onAudioPositionAdvancing()
        assertFalse(tracker.shouldRecoverForStalledAudioTrack(Player.STATE_READY, isPlaying = true, volume = 1.0f))

        // If volume drifted down while playing -> stall detected
        assertTrue(tracker.shouldRecoverForStalledAudioTrack(Player.STATE_READY, isPlaying = true, volume = 0.0f))

        // Recover once -> capped against loops until next track transition
        tracker.markRecoveryAttempted()
        assertFalse(tracker.shouldRecoverForStalledAudioTrack(Player.STATE_READY, isPlaying = true, volume = 0.0f))
        assertFalse(tracker.shouldRecoverOnSinkOrCodecError(Player.STATE_READY, playWhenReady = true))

        // Skipping to track_2 resets the per-item recovery guard
        tracker.onMediaTransition("track_2")
        assertTrue(tracker.shouldRecoverOnSinkOrCodecError(Player.STATE_READY, playWhenReady = true))
        tracker.markRecoveryAttempted()
        assertFalse(tracker.shouldRecoverOnSinkOrCodecError(Player.STATE_READY, playWhenReady = true))
    }
}
