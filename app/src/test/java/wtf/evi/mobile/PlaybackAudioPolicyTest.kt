package wtf.evi.mobile

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ToInt16PcmAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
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
import wtf.evi.mobile.player.AudioHealthTracker
import wtf.evi.mobile.player.PcmActivityTracker
import wtf.evi.mobile.player.PlaybackAudioPolicy
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

        // Rebuilding ExoPlayer for the SAME track ("track_2") must preserve the guard against loops!
        tracker.onMediaTransition("track_2")
        assertFalse(tracker.shouldRecoverOnSinkOrCodecError(Player.STATE_READY, playWhenReady = true))
        assertFalse(tracker.shouldRecoverForStalledAudioTrack(Player.STATE_READY, isPlaying = true, volume = 0.0f))

        // Skipping to track_3 clears it again
        tracker.onMediaTransition("track_3")
        assertTrue(tracker.hasHadPriorTransitions())
        assertTrue(tracker.shouldRecoverOnSinkOrCodecError(Player.STATE_READY, playWhenReady = true))
    }

    @Test
    fun pcmActivityTracker_detectsAllZeroSilentDecoderStallsAndTracksAmplitude() {
        val pcmTracker = PcmActivityTracker()
        val healthTracker = AudioHealthTracker()
        healthTracker.onMediaTransition("pretty_boy_v3")
        healthTracker.onAudioTrackInitialized()
        healthTracker.onAudioPositionAdvancing()

        // Feed >= 131,072 bytes of pure digital zero PCM -> silent decoder stall must fire even when AudioTrack advances
        val silentChunk = ByteBuffer.allocate(65_536)
        pcmTracker.onPcmBuffer(silentChunk.duplicate())
        assertFalse(
            healthTracker.shouldRecoverForStalledAudioTrack(
                playbackState = Player.STATE_READY,
                isPlaying = true,
                volume = 1.0f,
                observedNonZeroPcm = pcmTracker.observedNonZeroPcm,
                observedPcmBytes = pcmTracker.observedPcmBytes
            )
        )
        pcmTracker.onPcmBuffer(silentChunk.duplicate())
        assertFalse(pcmTracker.observedNonZeroPcm)
        assertTrue(pcmTracker.observedPcmBytes >= PlaybackAudioPolicy.MIN_SILENT_PCM_BYTES_FOR_STALL)
        assertTrue(
            healthTracker.shouldRecoverForStalledAudioTrack(
                playbackState = Player.STATE_READY,
                isPlaying = true,
                volume = 1.0f,
                observedNonZeroPcm = pcmTracker.observedNonZeroPcm,
                observedPcmBytes = pcmTracker.observedPcmBytes
            )
        )

        // Any non-zero PCM sample marks the track healthy and survives reset() separation on next song
        val audibleBuf = ByteBuffer.wrap(byteArrayOf(0, 0, 12, -8, 0, 0))
        pcmTracker.onPcmBuffer(audibleBuf)
        assertTrue(pcmTracker.observedNonZeroPcm)
        assertFalse(
            healthTracker.shouldRecoverForStalledAudioTrack(
                playbackState = Player.STATE_READY,
                isPlaying = true,
                volume = 1.0f,
                observedNonZeroPcm = pcmTracker.observedNonZeroPcm,
                observedPcmBytes = pcmTracker.observedPcmBytes
            )
        )

        pcmTracker.reset()
        assertFalse(pcmTracker.observedNonZeroPcm)
        assertEquals(0L, pcmTracker.observedPcmBytes)
    }

    @Test
    fun shouldApplyAutoplayRadioResult_blocksStaleInFlightFetchAfterQueueOrSongSwitch() {
        // Matching live queue, song, repeat off, autoplay on -> allowed
        assertTrue(
            PlaybackAudioPolicy.shouldApplyAutoplayRadioResult(
                requestGeneration = 4L,
                currentGeneration = 4L,
                requestSongId = "old_song",
                currentMediaId = "old_song",
                repeatMode = Player.REPEAT_MODE_OFF,
                forceJumpToNext = true,
                autoplayRadioEnabled = true
            )
        )

        // User opens Liked Songs and clicks "pretty boy v3" (queueGeneration incremented & current song changed)
        // -> stale forceJumpToNext=true response from old queue must NEVER play "TEETH! by ElyOtto"!
        assertFalse(
            PlaybackAudioPolicy.shouldApplyAutoplayRadioResult(
                requestGeneration = 4L,
                currentGeneration = 5L,
                requestSongId = "old_song",
                currentMediaId = "N8WcryoG3yD",
                repeatMode = Player.REPEAT_MODE_OFF,
                forceJumpToNext = true,
                autoplayRadioEnabled = true
            )
        )

        // Even within same generation, if user skipped to another track while request was in flight -> blocked
        assertFalse(
            PlaybackAudioPolicy.shouldApplyAutoplayRadioResult(
                requestGeneration = 5L,
                currentGeneration = 5L,
                requestSongId = "song_A",
                currentMediaId = "N8WcryoG3yD",
                repeatMode = Player.REPEAT_MODE_OFF,
                forceJumpToNext = false,
                autoplayRadioEnabled = true
            )
        )

        // Repeat modes block passive radio appends
        assertFalse(
            PlaybackAudioPolicy.shouldApplyAutoplayRadioResult(
                requestGeneration = 5L,
                currentGeneration = 5L,
                requestSongId = "N8WcryoG3yD",
                currentMediaId = "N8WcryoG3yD",
                repeatMode = Player.REPEAT_MODE_ONE,
                forceJumpToNext = false,
                autoplayRadioEnabled = true
            )
        )
    }

    @Test
    fun isAudioPipelineError_andHumanSpeedBurstCoalescingWorkCorrectly() {
        assertTrue(
            PlaybackAudioPolicy.isAudioPipelineError(
                PlaybackException("audio init", null, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED)
            )
        )
        assertTrue(
            PlaybackAudioPolicy.isAudioPipelineError(
                PlaybackException("decoder", null, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
            )
        )
        assertFalse(
            PlaybackAudioPolicy.isAudioPipelineError(
                PlaybackException("offline", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            )
        )

        // Human-paced rapid clicking (300ms apart <= 350ms threshold) must coalesce smoothly
        val humanBurst = PlaybackAudioPolicy.computeRapidSkipStep(
            currentIndex = 1,
            itemCount = 10,
            direction = +1,
            repeatMode = Player.REPEAT_MODE_OFF,
            shuffleEnabled = false,
            timeline = null,
            currentPositionMs = 0L,
            hasPendingCoalescedSkip = false,
            elapsedSinceLastSkipMs = 300L
        )
        assertEquals(PlaybackAudioPolicy.SKIP_COALESCE_SETTLE_MS, humanBurst?.coalesceDelayMs)

        // Unified queue/play burst coalescing keeps single clicks 0ms and rapid taps coalesced
        assertEquals(0L, PlaybackAudioPolicy.computeBurstCoalesceDelayMs(hasPendingBurst = false, elapsedSinceLastTapMs = 500L))
        assertEquals(
            PlaybackAudioPolicy.SKIP_COALESCE_SETTLE_MS,
            PlaybackAudioPolicy.computeBurstCoalesceDelayMs(hasPendingBurst = false, elapsedSinceLastTapMs = 300L)
        )
        assertEquals(
            PlaybackAudioPolicy.SKIP_COALESCE_SETTLE_MS,
            PlaybackAudioPolicy.computeBurstCoalesceDelayMs(hasPendingBurst = true, elapsedSinceLastTapMs = 900L)
        )
    }

    @Test
    fun audioHealthTracker_sustainedZeroPcmRecoverEvenWhenAudioTrackNeverInitialized() {
        val tracker = AudioHealthTracker()
        tracker.onMediaTransition("muted_zero_bytes_track")

        // Before sustained window elapses, 0 bytes without AudioTrack init is still starting up
        assertFalse(
            tracker.shouldRecoverForStalledAudioTrack(
                playbackState = Player.STATE_READY,
                isPlaying = true,
                volume = 1.0f,
                observedNonZeroPcm = false,
                observedPcmBytes = 0L,
                sustainedSilenceCheckElapsed = false
            )
        )

        // After 2.2s of active STATE_READY && isPlaying with zero non-zero PCM -> triggers recovery!
        assertTrue(
            tracker.shouldRecoverForStalledAudioTrack(
                playbackState = Player.STATE_READY,
                isPlaying = true,
                volume = 1.0f,
                observedNonZeroPcm = false,
                observedPcmBytes = 0L,
                sustainedSilenceCheckElapsed = true
            )
        )

        // Even without TeeAudioProcessor (observedNonZeroPcm = true default), uninitialized AudioTrack after timeout recovers!
        assertTrue(
            tracker.shouldRecoverForStalledAudioTrack(
                playbackState = Player.STATE_READY,
                isPlaying = true,
                volume = 1.0f,
                sustainedSilenceCheckElapsed = true
            )
        )
    }

    @Test
    fun preferSoftwareAudioDecoders_and_shouldReuseAudioCodec_preventNoiseAcrossTracks() {
        val hwFlac = MediaCodecInfo.newInstance(
            "OMX.qti.audio.decoder.flac", MimeTypes.AUDIO_FLAC, MimeTypes.AUDIO_FLAC,
            null, true, false, true, false, false
        )
        val swFlac = MediaCodecInfo.newInstance(
            "c2.android.flac.decoder", MimeTypes.AUDIO_FLAC, MimeTypes.AUDIO_FLAC,
            null, false, true, false, false, false
        )
        val hwVideo = MediaCodecInfo.newInstance(
            "c2.qti.avc.decoder", MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H264,
            null, true, false, true, false, false
        )
        val swVideo = MediaCodecInfo.newInstance(
            "c2.android.avc.decoder", MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H264,
            null, false, true, false, false, false
        )

        val selector = PlaybackAudioPolicy.preferSoftwareAudioDecoders(
            MediaCodecSelector { mimeType, _, _ ->
                if (mimeType == MimeTypes.AUDIO_FLAC) listOf(hwFlac, swFlac) else listOf(hwVideo, swVideo)
            }
        )

        val orderedAudio = selector.getDecoderInfos(MimeTypes.AUDIO_FLAC, false, false)
        assertEquals(listOf("c2.android.flac.decoder", "OMX.qti.audio.decoder.flac"), orderedAudio.map { it.name })

        // Non-audio codecs keep original priority order untouched
        val orderedVideo = selector.getDecoderInfos(MimeTypes.VIDEO_H264, false, false)
        assertEquals(listOf("c2.qti.avc.decoder", "c2.android.avc.decoder"), orderedVideo.map { it.name })

        val track1 = Format.Builder()
            .setId("1")
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setSampleRate(44_100)
            .setChannelCount(2)
            .setAverageBitrate(320_000)
            .setInitializationData(listOf(byteArrayOf(0x12, 0x10)))
            .build()
        val track1LoopRollover = track1.buildUpon().build()
        val track2SameCdsDifferentSong = track1.buildUpon().setAverageBitrate(256_000).build()

        // Same-item loop stays gapless; distinct song or forced reset gets a fresh decoder
        assertTrue(PlaybackAudioPolicy.shouldReuseAudioCodec(track1, track1LoopRollover, forceFreshDecoder = false))
        assertFalse(PlaybackAudioPolicy.shouldReuseAudioCodec(track1, track1LoopRollover, forceFreshDecoder = true))
        assertFalse(PlaybackAudioPolicy.shouldReuseAudioCodec(track1, track2SameCdsDifferentSong, forceFreshDecoder = false))

        // ToInt16PcmAudioProcessor converts 24-bit and 32-bit float PCM to clean signed 16-bit LE without noise
        val toInt16 = ToInt16PcmAudioProcessor()
        toInt16.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
        toInt16.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val floatInput = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).apply {
            putFloat(0.5f)
            putFloat(-0.5f)
            flip()
        }
        toInt16.queueInput(floatInput)
        val int16Out = toInt16.getOutput().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16383, int16Out.short.toInt())
        assertEquals(-16383, int16Out.short.toInt())
    }
}
