package wtf.evi.mobile

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.analytics.AnalyticsListener
import wtf.evi.mobile.player.PlaybackAudioPolicy
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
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
import org.junit.Assert.assertFalse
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
import java.nio.ByteBuffer
import java.util.Collections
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
        EviMediaSourceSupport.clearAllTransientCaches()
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
        EviMediaSourceSupport.clearAllTransientCaches()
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

    private fun rangeResponse(
        data: ByteArray,
        range: String?,
        contentType: String = "audio/mpeg"
    ): MockResponse {
        if (range != null && range.startsWith("bytes=")) {
            val parts = range.removePrefix("bytes=").split("-")
            val start = parts[0].toInt()
            val end = (parts.getOrNull(1)?.toIntOrNull() ?: (data.size - 1)).coerceAtMost(data.size - 1)
            if (start > end) {
                return MockResponse().setResponseCode(416).addHeader("Content-Range", "bytes */${data.size}")
            }
            return MockResponse()
                .setResponseCode(206)
                .addHeader("Content-Type", contentType)
                .addHeader("Accept-Ranges", "bytes")
                .addHeader("Content-Range", "bytes $start-$end/${data.size}")
                .setBody(Buffer().write(data, start, end - start + 1))
        }
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", contentType)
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
            val clock = FakeClock(0L, false)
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
            val seenReqs = Collections.synchronizedList(mutableListOf<String>())
            server.dispatcher = object : MockDispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seenReqs += "${request.path} Range=${request.getHeader("Range")}"
                    val data = if (request.path.orEmpty().contains("vbr")) vbr120 else cbr120
                    return rangeResponse(data, request.getHeader("Range"))
                }
            }
            server.start()

            for (kind in listOf("cbr_ranged", "vbr_ranged")) {
                seenReqs.clear()
            val clock = FakeClock(0L, false)
            val player = buildPlayer(clock)
            val item = makeItem(kind, server.url("/api/stream/$kind?quality=320&direct=1").toString(), 120.0)
            player.setMediaItems(listOf(item))
            player.prepare()
            player.play()

            assertTrue("$kind initial ready", advanceUntil(clock) { player.playbackState == Player.STATE_READY })
            assertTrue("$kind duration must NOT inflate to 292s (got ${player.duration})",
                player.duration in 115_000L..125_000L)

            player.seekTo(75_000L)
            val ok75 = advanceUntil(clock) {
                player.playbackState == Player.STATE_READY && player.currentPosition >= 70_000L
            }
            assertTrue(
                "$kind ready after seek(75s) pos=${player.currentPosition} st=${player.playbackState} buf=${player.bufferedPosition} stack=${player.playerError?.cause?.stackTraceToString()} dur=${player.duration} reqs=$seenReqs",
                ok75
            )

            player.seekTo(20_000L)
            val ok20 = advanceUntil(clock) {
                player.playbackState == Player.STATE_READY && player.currentPosition in 15_000L..30_000L
            }
            assertTrue(
                "$kind ready after seek(20s) pos=${player.currentPosition} st=${player.playbackState} buf=${player.bufferedPosition} stack=${player.playerError?.cause?.stackTraceToString()} dur=${player.duration} reqs=$seenReqs",
                ok20
            )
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

        val clock = FakeClock(0L, false)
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

        val clock = FakeClock(0L, false)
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
        assertEquals(0, streamCache.getCachedSpans("redir1_320").size)
        player.release()
    }

    private fun generateAdtsAac(durationSeconds: Int): ByteArray {
        val frames = ((durationSeconds * 44100L) / 1024L).toInt().coerceAtLeast(1)
        val frameLen = 372
        val frame = ByteArray(frameLen).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xF1.toByte()
            this[2] = 0x50.toByte()
            this[3] = (0x80 or ((frameLen shr 11) and 0x03)).toByte()
            this[4] = ((frameLen shr 3) and 0xFF).toByte()
            this[5] = (((frameLen and 0x07) shl 5) or 0x1F).toByte()
            this[6] = 0xFC.toByte()
        }
        val out = ByteArrayOutputStream(frames * frameLen)
        repeat(frames) { out.write(frame) }
        return out.toByteArray()
    }

    private fun mp4Box(type: String, vararg children: ByteArray): ByteArray {
        val payloadOut = ByteArrayOutputStream()
        for (c in children) payloadOut.write(c)
        val payload = payloadOut.toByteArray()
        val buf = ByteBuffer.allocate(8 + payload.size)
        buf.putInt(8 + payload.size)
        buf.put(type.toByteArray(Charsets.US_ASCII))
        buf.put(payload)
        return buf.array()
    }

    private fun mp4FullBox(type: String, version: Int, flags: Int, vararg payloads: ByteArray): ByteArray {
        val h = ByteBuffer.allocate(4)
        h.put(version.toByte())
        h.put(((flags shr 16) and 0xFF).toByte())
        h.put(((flags shr 8) and 0xFF).toByte())
        h.put((flags and 0xFF).toByte())
        return mp4Box(type, h.array(), *payloads)
    }

    private fun generateFmp4NoSidx(durationSeconds: Int): ByteArray {
        val timescale = 44100
        val sampleCount = ((durationSeconds * 44100L) / 1024L).toInt().coerceAtLeast(1)
        val sampleSize = 128
        val ftyp = mp4Box("ftyp", "isom".toByteArray(), ByteBuffer.allocate(4).putInt(0).array(), "isomiso6mp41".toByteArray())
        val mvhd = mp4FullBox("mvhd", 0, 0, ByteBuffer.allocate(96).apply {
            position(8); putInt(timescale); putInt(sampleCount * 1024)
            position(16); putInt(0x00010000); putShort(0x0100)
            position(32); putInt(0x00010000); position(48); putInt(0x00010000); position(64); putInt(0x40000000)
            position(92); putInt(2)
        }.array())
        val tkhd = mp4FullBox("tkhd", 0, 3, ByteBuffer.allocate(80).apply {
            position(8); putInt(1); position(16); putInt(sampleCount * 1024)
            position(32); putShort(0x0100)
            position(36); putInt(0x00010000); position(52); putInt(0x00010000); position(68); putInt(0x40000000)
        }.array())
        val mdhd = mp4FullBox("mdhd", 0, 0, ByteBuffer.allocate(20).apply {
            position(8); putInt(timescale); putInt(sampleCount * 1024); position(16); putShort(0x55C4.toShort())
        }.array())
        val hdlr = mp4FullBox("hdlr", 0, 0, ByteBuffer.allocate(25).apply { position(4); put("soun".toByteArray()) }.array())
        val esds = mp4FullBox("esds", 0, 0, byteArrayOf(
            0x03, 0x19, 0x00, 0x01, 0x00,
            0x04, 0x11, 0x40, 0x15, 0x00, 0x00, 0x00, 0x00, 0x01, 0xF4.toByte(), 0x00, 0x00, 0x01, 0xF4.toByte(), 0x00,
            0x05, 0x02, 0x12, 0x10, 0x06, 0x01, 0x02
        ))
        val mp4a = mp4Box("mp4a", ByteBuffer.allocate(28).apply {
            position(6); putShort(1); position(16); putShort(2); putShort(16); position(24); putInt(timescale shl 16)
        }.array(), esds)
        val stsd = mp4FullBox("stsd", 0, 0, ByteBuffer.allocate(4).putInt(1).array(), mp4a)
        val stts = mp4FullBox("stts", 0, 0, ByteBuffer.allocate(4).putInt(0).array())
        val stsc = mp4FullBox("stsc", 0, 0, ByteBuffer.allocate(4).putInt(0).array())
        val stsz = mp4FullBox("stsz", 0, 0, ByteBuffer.allocate(8).apply { putInt(0); putInt(0) }.array())
        val stco = mp4FullBox("stco", 0, 0, ByteBuffer.allocate(4).putInt(0).array())
        val stbl = mp4Box("stbl", stsd, stts, stsc, stsz, stco)
        val smhd = mp4FullBox("smhd", 0, 0, ByteArray(4))
        val dref = mp4FullBox("dref", 0, 0, ByteBuffer.allocate(4).putInt(1).array(), mp4FullBox("url ", 0, 1, ByteArray(0)))
        val minf = mp4Box("minf", smhd, mp4Box("dinf", dref), stbl)
        val trak = mp4Box("trak", tkhd, mp4Box("mdia", mdhd, hdlr, minf))
        val trex = mp4FullBox("trex", 0, 0, ByteBuffer.allocate(20).apply {
            putInt(1); putInt(1); putInt(1024); putInt(sampleSize); putInt(0)
        }.array())
        val moov = mp4Box("moov", mvhd, trak, mp4Box("mvex", trex))

        val mfhd = mp4FullBox("mfhd", 0, 0, ByteBuffer.allocate(4).putInt(1).array())
        val tfhd = mp4FullBox("tfhd", 0, 0x020038, ByteBuffer.allocate(16).apply {
            putInt(1); putInt(1024); putInt(sampleSize); putInt(0x02000000)
        }.array())
        val tfdt = mp4FullBox("tfdt", 0, 0, ByteBuffer.allocate(4).putInt(0).array())
        val mdat = mp4Box("mdat", ByteArray(sampleCount * sampleSize))
        val trunSize = 12 + 8 + 4
        val moofSize = 8 + mfhd.size + (8 + tfhd.size + tfdt.size + trunSize)
        val trun = mp4FullBox("trun", 0, 0x000001, ByteBuffer.allocate(8).apply {
            putInt(sampleCount); putInt(moofSize + 8)
        }.array())
        val moof = mp4Box("moof", mfhd, mp4Box("traf", tfhd, tfdt, trun))
        return ftyp + moov + moof + mdat
    }

    @Test
    fun mediaController_chunkedAdtsAndFmp4NoSidx_exposeSeekCommandAndSeekCleanly() {
        val adts120 = generateAdtsAac(120)
        val fmp4_120 = generateFmp4NoSidx(120)
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return if (p.contains("adts")) {
                    MockResponse().setResponseCode(200)
                        .addHeader("Content-Type", "audio/aac")
                        .setChunkedBody(Buffer().write(adts120), 4096)
                } else {
                    val range = request.getHeader("Range")
                    if (range != null && range.startsWith("bytes=")) {
                        val parts = range.removePrefix("bytes=").split("-")
                        val start = parts[0].toInt()
                        val end = (parts.getOrNull(1)?.toIntOrNull() ?: (fmp4_120.size - 1)).coerceAtMost(fmp4_120.size - 1)
                        MockResponse().setResponseCode(206).addHeader("Content-Type", "audio/mp4")
                            .addHeader("Accept-Ranges", "bytes")
                            .addHeader("Content-Range", "bytes $start-$end/${fmp4_120.size}")
                            .setBody(Buffer().write(fmp4_120, start, end - start + 1))
                    } else {
                        MockResponse().setResponseCode(200).addHeader("Content-Type", "audio/mp4")
                            .addHeader("Accept-Ranges", "bytes").setBody(Buffer().write(fmp4_120))
                    }
                }
            }
        }
        server.start()

        for (kind in listOf("fmp4_nosidx", "adts_chunked")) {
            val clock = FakeClock(0L, false)
            val player = buildPlayer(clock)
            val session = MediaSession.Builder(context, object : ForwardingPlayer(player) {
                override fun getAvailableCommands(): Player.Commands {
                    val base = super.getAvailableCommands()
                    return if (mediaItemCount > 0) base.buildUpon()
                        .add(COMMAND_SEEK_TO_PREVIOUS).add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                        .add(COMMAND_SEEK_TO_NEXT).add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                        .build() else base
                }
            }).setId("mc_$kind").build()
            val mcFut = MediaController.Builder(context, session.token).buildAsync()
            assertTrue(advanceUntil(clock, 100, 10L) { mcFut.isDone })
            val mc = mcFut.get()

            val item = makeItem(kind, server.url("/api/stream/$kind?quality=320&direct=1").toString(), 120.0)
            mc.setMediaItems(listOf(item))
            mc.prepare()
            mc.play()

            assertTrue("$kind initial ready", advanceUntil(clock, 200, 25L) { player.playbackState == Player.STATE_READY })
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("$kind player must mark seekable", player.isCurrentMediaItemSeekable)
            assertTrue("$kind MediaController MUST expose COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM",
                mc.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))

            mc.seekTo(35_000L)
            assertTrue("$kind seek forward to 35s via MediaController must succeed", advanceUntil(clock, 150, 25L) {
                player.playbackState == Player.STATE_READY && player.currentPosition >= 30_000L
            })

            mc.seekTo(10_000L)
            assertTrue("$kind seek back to 10s via MediaController must succeed", advanceUntil(clock, 150, 25L) {
                player.playbackState == Player.STATE_READY && player.currentPosition in 5_000L..18_000L
            })
            assertNull("$kind no errors during MediaController seeks", player.playerError)

            mc.release()
            session.release()
            player.release()
        }
    }

    @Test
    fun skipAndBackwardScrub_onNonRangedAndSlowStreams_cancelBlockedSocketsAndStayInstant() {
        val cbr180 = generateCbrMp3(180)
        val reqPaths = Collections.synchronizedList(mutableListOf<String>())
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                val r = request.getHeader("Range")
                reqPaths += "$p|$r"
                return when {
                    p.contains("norange_slow") -> {
                        val rangeStart = r?.removePrefix("bytes=")?.substringBefore("-")?.toIntOrNull()
                        if (rangeStart != null && rangeStart >= 3_000_000) {
                            MockResponse().setResponseCode(200)
                                .addHeader("Content-Type", "audio/mpeg")
                                .setHeadersDelay(6_000, TimeUnit.MILLISECONDS)
                                .setBody(Buffer().write(cbr180))
                        } else {
                            // Deliver initial prefix briskly so >= 18s (~720KB) caches into RAM cleanly,
                            // while seeking to 140s (~5.6MB) triggers the 6,000ms stalled HTTP socket.
                            MockResponse().setResponseCode(200)
                                .addHeader("Content-Type", "audio/mpeg")
                                .throttleBody(2_000_000, 1, TimeUnit.SECONDS)
                                .setBody(Buffer().write(cbr180))
                        }
                    }
                    else -> rangeResponse(cbr180, r)
                }
            }
        }
        server.start()

        val clock = FakeClock(0L, false)
        val player = buildPlayer(clock)
        val session = MediaSession.Builder(context, ForwardingPlayer(player)).setId("skip_cancel").build()
        val mcFut = MediaController.Builder(context, session.token).buildAsync()
        assertTrue(advanceUntil(clock, 100, 10L) { mcFut.isDone })
        val mc = mcFut.get()

        val slowTrack = makeItem("norange_slow", server.url("/api/stream/norange_slow?quality=320&direct=1").toString(), 180.0)
        val normalTrack = makeItem("normal_ranged", server.url("/api/stream/normal_ranged?quality=320&direct=1").toString(), 180.0)
        mc.setMediaItems(listOf(slowTrack, normalTrack))
        mc.prepare()
        mc.play()
        assertTrue(advanceUntil(clock, 200, 25L) {
            player.playbackState == Player.STATE_READY && player.bufferedPosition >= 18_000L
        })

        // Seek far past buffer (~5.6MB) to trigger the 6,000ms stalled HTTP call, then skip immediately
        mc.seekTo(140_000L)
        Thread.sleep(60)
        shadowOf(Looper.getMainLooper()).idle()

        val skipStartMs = System.currentTimeMillis()
        mc.seekToNextMediaItem()
        assertTrue("Skipping away from blocked socket must become READY fast",
            advanceUntil(clock, 150, 25L) { player.currentMediaItemIndex == 1 && player.playbackState == Player.STATE_READY })
        val skipElapsedMs = System.currentTimeMillis() - skipStartMs
        assertTrue("Skip must NOT wait for 6,000ms stalled HTTP call (took ${skipElapsedMs}ms)", skipElapsedMs < 2_000L)

        // Now go back to track 0 at 10s (already in ActiveStreamMemoryCache RAM) -> instant!
        val beforeBackReqs = reqPaths.size
        val backStartMs = System.currentTimeMillis()
        mc.seekTo(0, 10_000L)
        assertTrue("Going back to buffered prefix of track 0 must be ready instantly",
            advanceUntil(clock, 150, 25L) {
                player.currentMediaItemIndex == 0 && player.playbackState == Player.STATE_READY && player.currentPosition in 5_000L..18_000L
            })
        val backElapsedMs = System.currentTimeMillis() - backStartMs
        assertTrue("Backward seek into RAM prefix must be instant (<1000ms, took ${backElapsedMs}ms)", backElapsedMs < 1_000L)
        val backReqsForPrefix = reqPaths.drop(beforeBackReqs).filter { it.contains("400") }
        assertTrue("Backward seek into RAM-cached track 0 must not re-fetch offset 10s (saw $backReqsForPrefix)", backReqsForPrefix.isEmpty())
        assertNull(player.playerError)

        mc.release()
        session.release()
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

    @Test
    fun rapidConsecutiveSkips_preserveAudioSafetyConfigAndSettlePlayingUnmuted() {
        val cbrMp3 = generateCbrMp3(40)
        val adtsAac = generateAdtsAac(40)
        val unseekableFmp4 = generateFmp4NoSidx(30)

        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                val range = request.getHeader("Range")
                return when {
                    p.contains("aac_") -> rangeResponse(adtsAac, range, "audio/aac")
                    p.contains("mp4_") -> rangeResponse(unseekableFmp4, range, "audio/mp4")
                    else -> rangeResponse(cbrMp3, range, "audio/mpeg")
                }
            }
        }
        server.start()

        val clock = FakeClock(0L, false)
        val player = buildPlayer(clock)
        PlaybackAudioPolicy.configureExoPlayerAudioSafety(player)

        val sinkOrCodecErrors = Collections.synchronizedList(mutableListOf<String>())
        val volumeEvents = Collections.synchronizedList(mutableListOf<Float>())
        val analyticsListener = object : AnalyticsListener {
            override fun onVolumeChanged(eventTime: AnalyticsListener.EventTime, volume: Float) {
                volumeEvents += volume
            }

            override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
                sinkOrCodecErrors += "sink:${audioSinkError.message}"
            }

            override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
                sinkOrCodecErrors += "codec:${audioCodecError.message}"
            }
        }
        player.addAnalyticsListener(analyticsListener)

        val items = (0 until 12).map { idx ->
            val prefix = when (idx % 3) {
                1 -> "aac"
                2 -> "mp4"
                else -> "mp3"
            }
            makeItem("${prefix}_$idx", server.url("/api/stream/${prefix}_$idx?quality=320&direct=1").toString(), 40.0)
        }
        player.setMediaItems(items)
        player.prepare()
        player.play()
        assertTrue(advanceUntil(clock) { player.playbackState == Player.STATE_READY })

        // Spam 15 rapid consecutive skips (mix of forward and backward) across mixed containers/codecs
        repeat(11) {
            player.seekToNextMediaItem()
            clock.advanceTime(25L)
            shadowOf(Looper.getMainLooper()).idle()
        }
        repeat(4) {
            player.seekToPreviousMediaItem()
            clock.advanceTime(25L)
            shadowOf(Looper.getMainLooper()).idle()
        }

        val settledIdx = player.currentMediaItemIndex
        assertTrue("Expected settled track index around 7, got $settledIdx", settledIdx in 5..9)

        assertTrue("Settled track after rapid skip burst must reach READY",
            advanceUntil(clock, 300, 50L) {
                player.playbackState == Player.STATE_READY && player.currentMediaItemIndex == settledIdx
            })
        assertNull("Rapid skip burst must produce zero player errors", player.playerError)
        assertTrue("No sink/codec errors expected, saw $sinkOrCodecErrors", sinkOrCodecErrors.isEmpty())
        assertEquals(
            TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED,
            player.trackSelectionParameters.audioOffloadPreferences.audioOffloadMode
        )
        assertFalse("skipSilenceEnabled must remain disabled", player.skipSilenceEnabled)
        assertEquals(1.0f, player.volume, 0.0001f)
        assertTrue("Volume must never be muted by playback pipeline ($volumeEvents)", volumeEvents.all { it >= 0.99f })

        val posBefore = player.currentPosition
        assertTrue("Settled track clock must advance smoothly after rapid skip burst",
            advanceUntil(clock, 120, 50L) { player.currentPosition > posBefore + 1_000L })

        player.removeAnalyticsListener(analyticsListener)
        player.release()
    }

    @Test
    fun stableUriDataSource_rejectsNonAudioErrorBodiesAndLengthMismatches() {
        val server = MockWebServer()
        server.dispatcher = object : MockDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.contains("html_err") -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "text/html; charset=utf-8")
                        .setBody("<html><body>Rate limited</body></html>")
                    p.contains("mismatch_stream") -> {
                        val range = request.getHeader("Range")
                        if (range == null) {
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "audio/mpeg")
                                .setBody(Buffer().write(ByteArray(2048) { 0x55 }))
                        } else {
                            // Conflicting total length (200000 vs 2048) -> must reject instead of splicing
                            MockResponse()
                                .setResponseCode(206)
                                .addHeader("Content-Type", "audio/mpeg")
                                .addHeader("Content-Range", "bytes 1024-2047/200000")
                                .setBody(Buffer().write(ByteArray(1024) { 0x66 }))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val context: Context = ApplicationProvider.getApplicationContext()
            val factory = EviMediaSourceSupport.buildDataSourceFactory(
                context = context,
                streamingHttpClient = OkHttpClient.Builder().build()
            )

            val dsHtml = factory.createDataSource()
            var invalidContentTypeThrown = false
            try {
                dsHtml.open(DataSpec.Builder().setUri(server.url("/api/stream/html_err").toString()).build())
            } catch (_: HttpDataSource.InvalidContentTypeException) {
                invalidContentTypeThrown = true
            } finally {
                dsHtml.close()
            }
            assertTrue("HTML/JSON responses must be rejected before decoding", invalidContentTypeThrown)

            // Populate 1024-byte prefix of a 2048-byte stream with declared Content-Length 2048
            val urlMismatch = server.url("/api/stream/mismatch_stream").toString()
            val dsPrefix = factory.createDataSource()
            val cacheKey = "mismatch_key"
            dsPrefix.open(DataSpec.Builder().setUri(urlMismatch).setKey(cacheKey).build())
            val scratch = ByteArray(1024)
            assertEquals(1024, dsPrefix.read(scratch, 0, scratch.size))
            dsPrefix.close()

            // Re-open inside prefix and drain past 1024 so continuation hits mismatched total length (200000 != 2048)
            val dsContinue = factory.createDataSource()
            dsContinue.open(DataSpec.Builder().setUri(urlMismatch).setKey(cacheKey).build())
            assertEquals(1024, dsContinue.read(scratch, 0, scratch.size))
            var mismatchThrown = false
            try {
                dsContinue.read(scratch, 0, scratch.size)
            } catch (_: java.io.IOException) {
                mismatchThrown = true
            } finally {
                dsContinue.close()
            }
            assertTrue("Continuation with conflicting stream total length must throw instead of splicing", mismatchThrown)
        } finally {
            server.shutdown()
        }
    }
}
