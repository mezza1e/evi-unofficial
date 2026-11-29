package wtf.evi.mobile

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeClock
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher as MockDispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import wtf.evi.mobile.player.EviMediaSourceSupport
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SeekAndSkipStressTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var streamCache: SimpleCache
    private lateinit var apiHttpClient: OkHttpClient
    private lateinit var streamingHttpClient: OkHttpClient

    @Before
    fun setUp() {
        EviMediaSourceSupport.clearRedirectCache()
        context = ApplicationProvider.getApplicationContext()
        cacheDir = File(context.cacheDir, "seek_stress_${System.nanoTime()}").apply { mkdirs() }
        streamCache = SimpleCache(
            cacheDir,
            LeastRecentlyUsedCacheEvictor(64L * 1024L * 1024L),
            StandaloneDatabaseProvider(context)
        )
        apiHttpClient = OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequests = 32; maxRequestsPerHost = 5 })
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        streamingHttpClient = OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequests = 32; maxRequestsPerHost = 16 })
            .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        EviMediaSourceSupport.clearRedirectCache()
        runCatching { streamCache.release() }
        runCatching { server.shutdown() }
        cacheDir.deleteRecursively()
    }

    private fun generateCbrMp3(durationSeconds: Int): ByteArray {
        val frames = ((durationSeconds * 44100L) / 1152L).toInt().coerceAtLeast(1)
        val frameSize = 1044 // 320kbps 44.1kHz
        val frame = ByteArray(frameSize)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFB.toByte()
        frame[2] = 0xE0.toByte()
        frame[3] = 0x04.toByte()
        val out = ByteArrayOutputStream(frames * frameSize)
        repeat(frames) { out.write(frame) }
        return out.toByteArray()
    }

    /**
     * VBR MP3 with 5s of 128kbps intro frames followed by 320kbps frames (no Xing header),
     * reproducing inflated CBR duration estimates on quiet-intro tracks.
     */
    private fun generateVbrMp3NoXing(durationSeconds: Int): ByteArray {
        val totalFrames = ((durationSeconds * 44100L) / 1152L).toInt().coerceAtLeast(1)
        val introFrames = ((5 * 44100L) / 1152L).toInt()
        val frame128 = ByteArray(417).apply {
            this[0] = 0xFF.toByte(); this[1] = 0xFB.toByte(); this[2] = 0x90.toByte(); this[3] = 0x04.toByte()
        }
        val frame320 = ByteArray(1044).apply {
            this[0] = 0xFF.toByte(); this[1] = 0xFB.toByte(); this[2] = 0xE0.toByte(); this[3] = 0x04.toByte()
        }
        val out = ByteArrayOutputStream(totalFrames * 1000)
        for (i in 0 until totalFrames) {
            out.write(if (i < introFrames) frame128 else frame320)
        }
        return out.toByteArray()
    }

    private fun buildFastLoadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(15_000, 45_000, 500, 1_000)
        .setBackBuffer(60_000, true)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    private fun buildPlayer(clock: FakeClock): ExoPlayer {
        val msf = EviMediaSourceSupport.buildMediaSourceFactory(context, streamingHttpClient, streamCache)
        return TestExoPlayerBuilder(context)
            .setClock(clock)
            .setMediaSourceFactory(msf)
            .setLoadControl(buildFastLoadControl())
            .build()
    }

    private fun advanceUntil(clock: FakeClock, maxSteps: Int = 500, stepMs: Long = 50L, cond: () -> Boolean): Boolean {
        repeat(maxSteps) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return true
            clock.advanceTime(stepMs)
            Thread.sleep(4)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return cond()
    }

    private fun makeItem(id: String, url: String, durationSec: Double): MediaItem {
        return MediaItem.Builder()
            .setMediaId(id)
            .setUri(Uri.parse(url))
            .setCustomCacheKey("${id}_320")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Song $id")
                    .setDurationMs((durationSec * 1000.0).toLong())
                    .build()
            )
            .build()
    }

    private fun rangeResponse(data: ByteArray, range: String?): MockResponse {
        if (range != null && range.startsWith("bytes=")) {
            val parts = range.removePrefix("bytes=").split("-")
            val start = parts[0].toInt()
            val end = (parts.getOrNull(1)?.toIntOrNull() ?: (data.size - 1)).coerceAtMost(data.size - 1)
            if (start > end) {
                return MockResponse().setResponseCode(416).addHeader("Content-Range", "bytes */${data.size}")
            }
            return MockResponse()
                .setResponseCode(206)
                .addHeader("Content-Type", "audio/mpeg")
                .addHeader("Accept-Ranges", "bytes")
                .addHeader("Content-Range", "bytes $start-$end/${data.size}")
                .setBody(Buffer().write(data, start, end - start + 1))
        }
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "audio/mpeg")
            .addHeader("Accept-Ranges", "bytes")
            .setBody(Buffer().write(data))
    }

    @Test
    fun seekForwardAndBackward_onChunkedCbrAndVbrMp3_neverTimesOutOrStalls() {
        val cbr120 = generateCbrMp3(120)
        val vbr120 = generateVbrMp3NoXing(120)
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val data = if (request.path.orEmpty().contains("vbr")) vbr120 else cbr120
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "audio/mpeg")
                    .setChunkedBody(Buffer().write(data), 8192)
            }
        }
        server.start()

        for (kind in listOf("cbr_chunked", "vbr_chunked")) {
            val clock = FakeClock(0L, true)
            val player = buildPlayer(clock)
            val item = makeItem(kind, server.url("/api/stream/$kind?quality=320&direct=1").toString(), 120.0)
            player.setMediaItems(listOf(item))
            player.prepare()
            player.play()

            assertTrue("$kind initial ready", advanceUntil(clock) { player.playbackState == Player.STATE_READY })
            assertTrue("$kind must be seekable via IndexSeeker", player.isCurrentMediaItemSeekable)
            assertTrue("$kind initial duration ~120s (got ${player.duration})", player.duration in 115_000L..125_000L)

            // Forward seek to 80s
            player.seekTo(80_000L)
            assertTrue("$kind ready after seek(80s)", advanceUntil(clock) {
                player.playbackState == Player.STATE_READY && player.currentPosition >= 75_000L
            })
            assertNull("$kind no error after forward seek", player.playerError)

            // Backward seek to 25s
            player.seekTo(25_000L)
            assertTrue("$kind ready after seek(25s)", advanceUntil(clock) {
                player.playbackState == Player.STATE_READY && player.currentPosition in 20_000L..35_000L
            })
            assertNull("$kind no error after backward seek", player.playerError)

            // Forward seek to 100s, then back to 5s
            player.seekTo(100_000L)
            assertTrue("$kind ready after seek(100s)", advanceUntil(clock) {
                player.playbackState == Player.STATE_READY && player.currentPosition >= 95_000L
            })
            player.seekTo(5_000L)
            assertTrue("$kind ready after seek(5s)", advanceUntil(clock) {
                player.playbackState == Player.STATE_READY && player.currentPosition <= 15_000L
            })
            assertTrue("$kind duration must stay guarded around 120s (got ${player.duration})",
                player.duration in 115_000L..125_000L)
            assertNull("$kind must finish with no errors", player.playerError)
            player.release()
        }
    }

    @Test
    fun seekForwardAndBackward_onRangedVbrAndCbrMp3_accurateDurationAndInstantSeek() {
        val cbr120 = generateCbrMp3(120)
        val vbr120 = generateVbrMp3NoXing(120)
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val data = if (request.path.orEmpty().contains("vbr")) vbr120 else cbr120
                return rangeResponse(data, request.getHeader("Range"))
            }
        }
        server.start()

        for (kind in listOf("cbr_ranged", "vbr_ranged")) {
            val clock = FakeClock(0L, true)
            val player = buildPlayer(clock)
            val item = makeItem(kind, server.url("/api/stream/$kind?quality=320&direct=1").toString(), 120.0)
            player.setMediaItems(listOf(item))
            player.prepare()
            player.play()

            assertTrue("$kind initial ready", advanceUntil(clock) { player.playbackState == Player.STATE_READY })
            assertTrue("$kind duration must NOT inflate to 292s (got ${player.duration})",
                player.duration in 115_000L..125_000L)

            player.seekTo(75_000L)
            assertTrue("$kind ready after seek(75s)", advanceUntil(clock) {
                player.playbackState == Player.STATE_READY && player.currentPosition >= 70_000L
            })

            player.seekTo(20_000L)
            assertTrue("$kind ready after seek(20s)", advanceUntil(clock) {
                player.playbackState == Player.STATE_READY && player.currentPosition in 15_000L..30_000L
            })
            assertTrue("$kind duration remains ~120s (got ${player.duration})",
                player.duration in 115_000L..125_000L)
            assertNull(player.playerError)
            player.release()
        }
    }

    @Test
    fun rapidSkipAcross10OnlineSongs_whileApiDispatcherIsSaturated_remainsFastAndClean() {
        val trackBytes = generateCbrMp3(45)
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/api/artwork") || path.startsWith("/api/lyrics")) {
                    // Simulate slow artwork/lyrics calls saturating apiHttpClient
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeadersDelay(1500, TimeUnit.MILLISECONDS)
                        .setBody("ok")
                }
                return rangeResponse(trackBytes, request.getHeader("Range"))
            }
        }
        server.start()

        // Saturate apiHttpClient (maxRequestsPerHost=5) with 10 slow artwork/lyrics calls
        val slowCalls = mutableListOf<okhttp3.Call>()
        val doneLatch = CountDownLatch(10)
        repeat(10) { i ->
            val call = apiHttpClient.newCall(
                Request.Builder().url(server.url("/api/artwork?id=art$i")).build()
            )
            slowCalls += call
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) { doneLatch.countDown() }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.close()
                    doneLatch.countDown()
                }
            })
        }

        val clock = FakeClock(0L, true)
        val player = buildPlayer(clock)
        val queue = (0 until 10).map { i ->
            makeItem("skip_$i", server.url("/api/stream/skip_$i?quality=320&direct=1").toString(), 45.0)
        }
        player.setMediaItems(queue)
        player.prepare()
        player.play()
        assertTrue("Track 0 ready despite saturated API client", advanceUntil(clock) { player.playbackState == Player.STATE_READY })

        // Rapidly skip across all remaining 9 tracks and verify every skip starts cleanly with no errors
        val startWallMs = System.currentTimeMillis()
        for (idx in 1 until 10) {
            player.seekTo(idx, 0L)
            player.play()
            assertTrue("Track $idx must become READY quickly", advanceUntil(clock, 200, 50L) {
                player.currentMediaItemIndex == idx && player.playbackState == Player.STATE_READY
            })
            assertNull("Track $idx must have no playback error", player.playerError)
        }
        val elapsedWallMs = System.currentTimeMillis() - startWallMs
        assertTrue("Skipping 9 tracks on isolated streaming client should complete swiftly (took ${elapsedWallMs}ms)",
            elapsedWallMs < 6_000L)

        slowCalls.forEach { it.cancel() }
        player.release()
    }

    @Test
    fun seekOn302RedirectedStream_reusesInMemoryRedirectAndFallsBackOnExpiredToken() {
        val mp3Bytes = generateCbrMp3(90)
        val apiHits = AtomicInteger(0)
        val tok1Expired = AtomicBoolean(false)
        val tok2Hits = AtomicInteger(0)

        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/stream/redir1") -> {
                        val hit = apiHits.incrementAndGet()
                        val target = if (hit == 1) "/cdn/tok_1.mp3" else "/cdn/tok_2.mp3"
                        MockResponse().setResponseCode(302).addHeader("Location", server.url(target).toString())
                    }
                    path == "/cdn/tok_1.mp3" -> {
                        if (tok1Expired.get()) {
                            MockResponse().setResponseCode(403).setBody("expired")
                        } else {
                            rangeResponse(mp3Bytes, request.getHeader("Range"))
                        }
                    }
                    path == "/cdn/tok_2.mp3" -> {
                        tok2Hits.incrementAndGet()
                        rangeResponse(mp3Bytes, request.getHeader("Range"))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val clock = FakeClock(0L, true)
        val player = buildPlayer(clock)
        val item = makeItem("redir1", server.url("/api/stream/redir1?quality=320&direct=1").toString(), 90.0)
        player.setMediaItems(listOf(item))
        player.prepare()
        player.play()

        assertTrue(advanceUntil(clock) { player.playbackState == Player.STATE_READY })
        assertEquals("Initial open should hit /api/stream once", 1, apiHits.get())

        // Seek far ahead (past initial buffer) -> should reuse in-memory /cdn/tok_1.mp3 without re-hitting /api/stream!
        player.seekTo(70_000L)
        assertTrue(advanceUntil(clock) { player.playbackState == Player.STATE_READY && player.currentPosition >= 65_000L })
        assertEquals("Seek should reuse in-memory redirect without hitting /api/stream again", 1, apiHits.get())

        // Now expire tok_1 (403) and seek to uncached region -> must automatically fall back to /api/stream -> tok_2!
        tok1Expired.set(true)
        player.seekTo(45_000L)
        assertTrue(advanceUntil(clock) { player.playbackState == Player.STATE_READY && player.currentPosition in 40_000L..55_000L })
        assertTrue("Expired CDN token must fall back cleanly to /api/stream -> tok_2 (apiHits=${apiHits.get()}, tok2Hits=${tok2Hits.get()})",
            apiHits.get() >= 2 && tok2Hits.get() >= 1)
        assertNull("Fallback recovery must leave zero player errors", player.playerError)

        // Disk cache must NEVER store the ephemeral 302 redirect URI
        val storedRedir = ContentMetadata.getRedirectedUri(streamCache.getContentMetadata("redir1_320"))
        assertNull("SimpleCache must not persist expiring exo_redir URI", storedRedir)
        player.release()
    }

    @Test
    fun durationGuard_clampsBothTooShortAndInflatedVbrDurations() {
        val expectedUs = 120_000_000L // 120s
        val expectedMs = 120_000L

        // Truncated 10s -> guarded to 120s
        assertEquals(expectedUs, EviMediaSourceSupport.computeSafeDurationUs(10_000_000L, expectedUs, expectedUs))
        assertEquals(expectedMs, EviMediaSourceSupport.resolveEffectiveDurationMs(10_000L, expectedMs, expectedMs))

        // Inflated 292s VBR estimate -> guarded to 120s
        assertEquals(expectedUs, EviMediaSourceSupport.computeSafeDurationUs(292_208_000L, expectedUs, C.TIME_UNSET))
        assertEquals(expectedMs, EviMediaSourceSupport.resolveEffectiveDurationMs(292_208L, expectedMs, 0L))

        // Normal exact extracted duration (119.8s or 121.5s) -> preserved verbatim
        assertEquals(119_800_000L, EviMediaSourceSupport.computeSafeDurationUs(119_800_000L, expectedUs, C.TIME_UNSET))
        assertEquals(121_500L, EviMediaSourceSupport.resolveEffectiveDurationMs(121_500L, expectedMs, 0L))

        // Short interlude (<15s) -> preserved verbatim
        assertEquals(8_500_000L, EviMediaSourceSupport.computeSafeDurationUs(8_500_000L, 8_500_000L, C.TIME_UNSET))
        assertEquals(8_500L, EviMediaSourceSupport.resolveEffectiveDurationMs(8_500L, 8_500L, 0L))
    }
}
