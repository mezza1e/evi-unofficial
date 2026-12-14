package wtf.evi.mobile

import android.content.ComponentName
import android.content.Intent
import android.media.AudioFormat
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Looper
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.store.PlaybackStateStore
import wtf.evi.mobile.data.store.SavedPlaybackState
import wtf.evi.mobile.player.EviPlaybackService
import wtf.evi.mobile.player.PlaybackController
import java.io.ByteArrayOutputStream
import java.io.File

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = EviApplication::class)
class PlaybackStatePersistenceTest {

    private lateinit var app: EviApplication
    private lateinit var localAudioFiles: MutableList<File>

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.container.playbackStateStore.clear(forceCommit = true)
        app.container.settingsStore.setAutoplayRadio(false)
        localAudioFiles = mutableListOf()

        ShadowMediaCodec.clearCodecs()
        ShadowMediaCodecList.reset()
        val mp3Format = MediaFormat.createAudioFormat(MimeTypes.AUDIO_MPEG, 44_100, 2)
        val mp3Caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(mp3Format)
            .setIsEncoder(false)
            .build()
        val mp3Info = MediaCodecInfoBuilder.newBuilder()
            .setName("c2.android.mp3.decoder")
            .setIsEncoder(false)
            .setIsSoftwareOnly(true)
            .setCapabilities(mp3Caps)
            .build()
        ShadowMediaCodecList.addCodec(mp3Info)
        ShadowMediaCodec.addDecoder(
            "c2.android.mp3.decoder",
            ShadowMediaCodec.CodecConfig(
                16_384,
                16_384,
                object : ShadowMediaCodec.CodecConfig.Codec {
                    override fun process(input: java.nio.ByteBuffer, output: java.nio.ByteBuffer) {
                        val toWrite = minOf(input.remaining().coerceAtLeast(4096), output.remaining())
                        output.put(ByteArray(toWrite))
                    }

                    override fun onConfigured(
                        format: MediaFormat,
                        surface: Surface?,
                        crypto: MediaCrypto?,
                        flags: Int
                    ) {
                        format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_AUDIO_RAW)
                        format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        format.setInteger(MediaFormat.KEY_SAMPLE_RATE, 44_100)
                        format.setInteger(MediaFormat.KEY_CHANNEL_COUNT, 2)
                    }
                }
            )
        )
    }

    @After
    fun tearDown() {
        app.container.playbackStateStore.clear(forceCommit = true)
        app.container.settingsStore.setAutoplayRadio(true)
        listOf("song_1", "song_2", "song_3").forEach {
            app.container.downloadStore.removeDownloadedSong(it)
        }
        localAudioFiles.forEach { runCatching { it.delete() } }
        ShadowMediaCodec.clearCodecs()
        ShadowMediaCodecList.reset()
    }

    private fun generateCbrMp3(durationSeconds: Int): ByteArray {
        val frames = ((durationSeconds * 44100L) / 1152L).toInt().coerceAtLeast(1)
        val frameSize = 1044 // 320kbps 44.1kHz
        val frame = ByteArray(frameSize).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xFB.toByte()
            this[2] = 0xE0.toByte()
            this[3] = 0x04.toByte()
        }
        val out = ByteArrayOutputStream(frames * frameSize)
        repeat(frames) { out.write(frame) }
        return out.toByteArray()
    }

    private fun testSong(
        index: Int,
        durationSec: Double = 210.0,
        mp3Bytes: ByteArray? = null
    ): Song {
        val song = Song(
            id = "song_$index",
            title = "Track $index",
            artist = "Artist $index",
            album = "Album $index",
            duration = durationSec
        )
        if (mp3Bytes != null) {
            val f = app.container.downloadStore.getDownloadedAudioFile(song.id)!!
            f.parentFile?.mkdirs()
            f.writeBytes(mp3Bytes)
            localAudioFiles += f
            app.container.downloadStore.addDownloadedSong(song)
        }
        return song
    }

    private fun bindPlaybackControllerToService(
        serviceController: ServiceController<EviPlaybackService>
    ): Pair<EviPlaybackService, PlaybackController> {
        val service = serviceController.get()
        val binder = service.onBind(Intent("androidx.media3.session.MediaSessionService"))
        assertNotNull("EviPlaybackService.onBind must return a MediaSessionService binder", binder)
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, EviPlaybackService::class.java),
            binder!!
        )
        val controller = PlaybackController(app, app.container)
        controller.connect()
        drainMainLooperUntil {
            val sessionCount = service.sessions.firstOrNull()?.player?.mediaItemCount ?: 0
            sessionCount == controller.state.value.queue.size
        }
        return service to controller
    }

    private fun drainMainLooperUntil(maxIterations: Int = 60, predicate: () -> Boolean): Boolean {
        repeat(maxIterations) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return true
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return predicate()
    }

    @Test
    fun normalizeForStorage_filtersBlankIdsRemapsIndexAndCapsQueueWindow() {
        val rawSongs = (0..9).map { idx ->
            if (idx == 1 || idx == 3) Song(id = "", title = "Invalid $idx")
            else testSong(idx)
        }
        val state = SavedPlaybackState(
            queue = rawSongs,
            currentIndex = 6, // Song "song_6" (index 4 after removing invalid 1 and 3)
            positionMs = 999_000L, // > song duration (210_000ms) -> clamped
            durationMs = 0L,
            shuffleEnabled = true,
            repeatMode = Player.REPEAT_MODE_ONE
        )

        val normalized = PlaybackStateStore.normalizeForStorage(state, maxQueueSize = 5)
        assertNotNull(normalized)
        normalized!!
        assertEquals(5, normalized.queue.size)
        assertEquals("song_6", normalized.queue[normalized.currentIndex].id)
        assertEquals(210_000L, normalized.durationMs)
        assertEquals(210_000L, normalized.positionMs)
        assertTrue(normalized.shuffleEnabled)
        assertEquals(Player.REPEAT_MODE_ONE, normalized.repeatMode)
    }

    @Test
    fun normalizeForStorage_returnsNullForEmptyOrOutOfBoundsQueue() {
        assertNull(PlaybackStateStore.normalizeForStorage(SavedPlaybackState()))
        assertNull(
            PlaybackStateStore.normalizeForStorage(
                SavedPlaybackState(queue = listOf(testSong(1)), currentIndex = 4)
            )
        )
        assertNull(
            PlaybackStateStore.normalizeForStorage(
                SavedPlaybackState(queue = listOf(Song(id = "")), currentIndex = 0)
            )
        )
    }

    @Test
    fun saveAndLoad_roundTripsToInitialUiStatePausedWithoutAutoplay() {
        val queue = listOf(testSong(1, durationSec = 0.0), testSong(2, durationSec = 185.0), testSong(3))
        val store = PlaybackStateStore(app)
        store.save(
            SavedPlaybackState(
                queue = queue,
                currentIndex = 1,
                positionMs = 64_500L,
                durationMs = 185_000L,
                shuffleEnabled = true,
                repeatMode = Player.REPEAT_MODE_ALL,
                updatedAtMs = 123456L
            ),
            forceCommit = true
        )

        val reloadedStore = PlaybackStateStore(app)
        val uiState = reloadedStore.toInitialUiState()
        assertEquals("song_2", uiState.currentSong?.id)
        assertEquals(listOf("song_1", "song_2", "song_3"), uiState.queue.map { it.id })
        assertEquals(1, uiState.currentIndex)
        assertEquals(64_500L, uiState.positionMs)
        assertEquals(185_000L, uiState.durationMs)
        assertFalse(uiState.isPlaying)
        assertFalse(uiState.isBuffering)
        assertTrue(uiState.shuffleEnabled)
        assertEquals(Player.REPEAT_MODE_ALL, uiState.repeatMode)
    }

    @Test
    fun serviceAndControllerRestart_restoresLastSongQueuePositionModesAndSupportsResume() {
        val validMp3 = generateCbrMp3(240)
        val songs = listOf(
            testSong(1, durationSec = 240.0, mp3Bytes = validMp3),
            testSong(2, durationSec = 240.0, mp3Bytes = validMp3),
            testSong(3, durationSec = 240.0, mp3Bytes = validMp3)
        )

        // Session 1: play queue, select song 2, wait until ready, seek to 42_000ms, toggle shuffle/repeat, pause, destroy
        val serviceCtrl1 = Robolectric.buildService(EviPlaybackService::class.java).create()
        val (service1, pc1) = bindPlaybackControllerToService(serviceCtrl1)

        pc1.playQueue(songs, startIndex = 1, shuffle = true)
        val loaded = drainMainLooperUntil(150) {
            val player = service1.sessions.firstOrNull()?.player
            pc1.state.value.currentSong?.id == "song_2" &&
                pc1.state.value.queue.size == 3 &&
                pc1.state.value.bufferedMs > 0L &&
                player != null &&
                player.mediaItemCount == 3 &&
                player.isCurrentMediaItemSeekable &&
                player.duration >= 120_000L
        }
        val dbgPlayer = service1.sessions.firstOrNull()?.player
        assertTrue(
            "Expected song_2 in 3-song queue; ui=${pc1.state.value.currentSong?.id}/${pc1.state.value.queue.size} state=${dbgPlayer?.playbackState} err=${dbgPlayer?.playerError} ${dbgPlayer?.playerError?.cause}",
            loaded
        )
        pc1.seekTo(42_000L)
        shadowOf(Looper.getMainLooper()).idle()
        val afterSeekUiPos = pc1.state.value.positionMs
        val afterSeekPlayerPos = service1.sessions.firstOrNull()?.player?.currentPosition
        pc1.cycleRepeat() // OFF -> ALL
        if (pc1.state.value.isPlaying) {
            pc1.togglePlayPause()
        }
        val savedReady = drainMainLooperUntil(120) {
            val saved = app.container.playbackStateStore.load()
            saved != null &&
                saved.currentIndex == 1 &&
                saved.repeatMode == Player.REPEAT_MODE_ALL &&
                saved.positionMs >= 40_000L
        }
        val dbgSaved = app.container.playbackStateStore.load()
        val dbgP2 = service1.sessions.firstOrNull()?.player
        assertTrue(
            "Expected saved pos>=40000; afterSeekUiPos=$afterSeekUiPos afterSeekPlayerPos=$afterSeekPlayerPos canSeek=${dbgP2?.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)} saved=$dbgSaved pState=${dbgP2?.playbackState} pPos=${dbgP2?.currentPosition} pDur=${dbgP2?.duration} seekable=${dbgP2?.isCurrentMediaItemSeekable}",
            savedReady
        )

        // Destroy controller + service (simulates task removal / OS process death)
        pc1.disconnect()
        serviceCtrl1.destroy()
        shadowOf(Looper.getMainLooper()).idle()

        // Verify persisted store survived destruction
        val savedAfterKill = app.container.playbackStateStore.load()
        assertNotNull(savedAfterKill)
        assertEquals("song_2", savedAfterKill!!.queue[savedAfterKill.currentIndex].id)
        assertEquals(1, savedAfterKill.currentIndex)
        assertTrue(savedAfterKill.positionMs >= 40_000L)
        assertTrue(savedAfterKill.shuffleEnabled)
        assertEquals(Player.REPEAT_MODE_ALL, savedAfterKill.repeatMode)

        // Session 2: fresh PlaybackController immediately exposes last song before MediaController connects
        val serviceCtrl2 = Robolectric.buildService(EviPlaybackService::class.java).create()
        val service2 = serviceCtrl2.get()
        val binder2 = service2.onBind(Intent("androidx.media3.session.MediaSessionService"))!!
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, EviPlaybackService::class.java),
            binder2
        )

        val pc2 = PlaybackController(app, app.container)
        assertEquals("song_2", pc2.state.value.currentSong?.id)
        assertFalse(pc2.state.value.isPlaying)
        assertTrue(pc2.state.value.positionMs >= 40_000L)

        // Connect to restarted EviPlaybackService and verify restored state remains paused with full queue
        pc2.connect()
        assertTrue(drainMainLooperUntil { pc2.state.value.queue.size == 3 && pc2.state.value.currentSong?.id == "song_2" })
        val restoredState = pc2.state.value
        assertEquals("song_2", restoredState.currentSong?.id)
        assertEquals(listOf("song_1", "song_2", "song_3"), restoredState.queue.map { it.id })
        assertEquals(1, restoredState.currentIndex)
        assertTrue(restoredState.positionMs >= 40_000L)
        assertEquals(240_000L, restoredState.durationMs)
        assertFalse("App restart must NOT auto-play without user input", restoredState.isPlaying)
        assertTrue(restoredState.shuffleEnabled)
        assertEquals(Player.REPEAT_MODE_ALL, restoredState.repeatMode)

        // Tapping Play on the restored MiniPlayer prepares & leaves IDLE cleanly
        pc2.togglePlayPause()
        assertTrue(
            drainMainLooperUntil {
                val player = service2.sessions.firstOrNull()?.player
                player != null && player.playWhenReady && player.playbackState != Player.STATE_IDLE
            }
        )

        pc2.disconnect()
        serviceCtrl2.destroy()
    }
}
