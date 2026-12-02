package wtf.evi.mobile

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import wtf.evi.mobile.data.model.ExternalIds
import wtf.evi.mobile.data.model.ImportResponse
import wtf.evi.mobile.data.model.ImportedTrack
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.network.ApiHttpException
import wtf.evi.mobile.data.network.EviApiClient
import wtf.evi.mobile.data.network.ImportProgress
import wtf.evi.mobile.data.network.PlaylistImportMatcher
import wtf.evi.mobile.data.network.SessionCookieJar
import wtf.evi.mobile.data.network.SpotifyEmbedParser
import wtf.evi.mobile.data.network.SpotifyUrlHelper
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PlaylistImportTest {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private fun newApiClient(baseUrl: String): EviApiClient {
        val context = RuntimeEnvironment.getApplication()
        return EviApiClient(
            httpClient = OkHttpClient.Builder().build(),
            cookieJar = SessionCookieJar(context),
            baseUrl = baseUrl
        )
    }

    @Test
    fun normalizesAllSpotifyLinkFormatsAndExtractsFromShareText() {
        assertEquals(
            "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
            SpotifyUrlHelper.normalizeUrl("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=abc123&pi=xyz")
        )
        assertEquals(
            "https://open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy",
            SpotifyUrlHelper.normalizeUrl("https://open.spotify.com/intl-en/album/4aawyAB9vmqN3uQ7FjRGTy?si=foo")
        )
        assertEquals(
            "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
            SpotifyUrlHelper.normalizeUrl("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M")
        )
        assertEquals(
            "https://open.spotify.com/track/1o9mAOmNm3wT2NdyGV1Ard",
            SpotifyUrlHelper.normalizeUrl("https://open.spotify.com/embed/track/1o9mAOmNm3wT2NdyGV1Ard")
        )
        assertEquals(
            "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
            SpotifyUrlHelper.normalizeUrl("Check out this playlist https://open.spotify.com/intl-fr/playlist/37i9dQZF1DXcBWIGoYBM5M?si=123")
        )
        assertEquals(
            "https://music.apple.com/us/playlist/top-100/pl.123?l=en",
            SpotifyUrlHelper.normalizeUrl("https://music.apple.com/us/playlist/top-100/pl.123?l=en")
        )
        assertTrue(SpotifyUrlHelper.isSpotifyShortLink("https://spotify.link/abc123XYZ"))
        assertFalse(SpotifyUrlHelper.isSpotifyShortLink("https://open.spotify.com/playlist/123"))
    }

    @Test
    fun parsesImportResponseWithUnresolvedMetadataAndPreMatchedFallback() {
        val payload = """
            {
              "name": "Late Night Drives",
              "tracks": [
                {
                  "title": "Babydoll",
                  "artist": "Jamie Miller",
                  "album": "Babydoll",
                  "duration": 178.8,
                  "isrc": "us-abc-26-00001"
                },
                {
                  "title": "Hidden Gem",
                  "artists": ["Indie Artist", "Guest"],
                  "external_ids": {"isrc": "gb999123"},
                  "song": {
                    "id": "prematched1",
                    "title": "Hidden Gem",
                    "artist": "Indie Artist",
                    "url": "/api/stream/prematched1",
                    "duration": 200
                  }
                }
              ],
              "warning": "2 tracks imported"
            }
        """.trimIndent()

        val parsed = json.decodeFromString<ImportResponse>(payload)
        assertEquals("Late Night Drives", parsed.name)
        assertEquals(2, parsed.tracks.size)
        assertEquals("USABC2600001", parsed.tracks[0].resolvedIsrc)
        assertEquals("Indie Artist, Guest", parsed.tracks[1].resolvedArtist)
        assertEquals("GB999123", parsed.tracks[1].resolvedIsrc)
        assertEquals("prematched1", parsed.tracks[1].song?.id)
    }

    @Test
    fun bestImportMatchScoresVariantsRemastersIsrcAndDurationAccurately() {
        val target = ImportedTrack(
            title = "Global Warming (feat. Sensato) - 2012 Remaster (Explicit)",
            artist = "Pitbull, Sensato",
            album = "Global Warming",
            duration = 85.4,
            isrc = "US-SM1-12-00111"
        )

        val wrongRemix = Song(
            id = "s_remix",
            title = "Global Warming (Club Remix)",
            artist = "Pitbull feat. Sensato",
            duration = 86.0,
            url = "/api/stream/s_remix"
        )
        val wrongDuration = Song(
            id = "s_long",
            title = "Global Warming",
            artist = "Pitbull",
            duration = 210.0,
            url = "/api/stream/s_long"
        )
        val goodMatch = Song(
            id = "s_good",
            title = "Global Warming",
            artist = "Pitbull feat. Sensato",
            album = "Global Warming",
            duration = 86.0,
            url = "/api/stream/s_good",
            isrc = "USSM11200111"
        )
        val secondaryCandidate = Song(
            id = "s_second",
            title = "Global Warming",
            artist = "Sensato & Pitbull",
            duration = 86.0,
            url = "/api/stream/s_second"
        )

        val match = PlaylistImportMatcher.bestImportMatch(
            target,
            listOf(wrongRemix, wrongDuration, secondaryCandidate, goodMatch)
        )
        assertEquals("s_good", match?.id)
    }

    @Test
    fun dedupeImportSongsDropsEquivalentDuplicatesAndKeepsVariants() {
        val first = Song(
            id = "id1",
            title = "Blinding Lights",
            artist = "The Weeknd",
            duration = 200.0,
            url = "/api/stream/id1"
        )
        val duplicateTitleSameTrack = Song(
            id = "id2",
            title = "Blinding Lights (Explicit)",
            artist = "The Weeknd",
            duration = 201.0,
            url = "/api/stream/id2"
        )
        val acousticVariant = Song(
            id = "id3",
            title = "Blinding Lights (Acoustic)",
            artist = "The Weeknd",
            duration = 202.0,
            url = "/api/stream/id3"
        )

        val deduped = PlaylistImportMatcher.dedupeImportSongs(
            listOf(first, first, duplicateTitleSameTrack, acousticVariant)
        )
        assertEquals(listOf("id1", "id3"), deduped.map { it.id })
    }

    @Test
    fun parsesSpotifyPublicEmbedHtmlForPlaylistAlbumAndSingleTrack() {
        val playlistHtml = """
            <html><body>
            <script id="__NEXT_DATA__" type="application/json">
            {
              "props": {
                "pageProps": {
                  "state": {
                    "data": {
                      "entity": {
                        "type": "album",
                        "name": "Global Warming",
                        "trackList": [
                          {
                            "title": "Global Warming (feat. Sensato)",
                            "subtitle": "Pitbull,\u00A0Sensato",
                            "duration": 85400
                          },
                          {
                            "title": "Feel This Moment (feat. Christina Aguilera)",
                            "subtitle": "Pitbull, Christina Aguilera",
                            "duration": 229500
                          }
                        ]
                      }
                    }
                  }
                }
              }
            }
            </script>
            </body></html>
        """.trimIndent()

        val parsed = SpotifyEmbedParser.parseHtml(playlistHtml)
        assertNotNull(parsed)
        assertEquals("Global Warming", parsed!!.name)
        assertEquals(2, parsed.tracks.size)
        assertEquals("Pitbull, Sensato", parsed.tracks[0].artist)
        assertEquals("Global Warming", parsed.tracks[0].album)
        assertEquals(85.4, parsed.tracks[0].duration, 0.01)

        val trackHtml = """
            <script type="application/json" id="__NEXT_DATA__">
            {"props":{"pageProps":{"state":{"data":{"entity":{"type":"track","name":"Babydoll","artists":[{"name":"Jamie Miller"}],"duration":178822}}}}}}
            </script>
        """.trimIndent()
        val parsedTrack = SpotifyEmbedParser.parseHtml(trackHtml)
        assertNotNull(parsedTrack)
        assertEquals("Babydoll", parsedTrack!!.tracks.single().title)
        assertEquals("Jamie Miller", parsedTrack.tracks.single().artist)
        assertEquals(178.822, parsedTrack.tracks.single().duration, 0.01)
    }

    @Test
    fun importPlaylistFromUrlMatchesTracksRetries429AndDeduplicatesEndToEnd() = runTest {
        val server = MockWebServer()
        val rateLimitOnce = AtomicInteger(0)
        var capturedImportBody = ""

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/import") -> {
                        capturedImportBody = request.body.readUtf8()
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                """
                                {
                                  "name": "Spotify Favorites",
                                  "tracks": [
                                    {
                                      "title": "Global Warming (feat. Sensato) - 2012 Remaster",
                                      "artist": "Pitbull, Sensato",
                                      "duration": 85.4
                                    },
                                    {
                                      "title": "Babydoll",
                                      "artist": "Jamie Miller",
                                      "duration": 179
                                    },
                                    {
                                      "title": "Babydoll (Explicit)",
                                      "artist": "Jamie Miller",
                                      "duration": 179
                                    },
                                    {
                                      "title": "Fallback Song",
                                      "artist": "Fallback Artist",
                                      "song": {
                                        "id": "fallback1",
                                        "title": "Fallback Song",
                                        "artist": "Fallback Artist",
                                        "url": "/api/stream/fallback1",
                                        "duration": 190
                                      }
                                    }
                                  ]
                                }
                                """.trimIndent()
                            )
                    }
                    path.startsWith("/api/search") -> {
                        val query = URLDecoder.decode(
                            path.substringAfter("q="),
                            StandardCharsets.UTF_8.name()
                        )
                        if (query.contains("Babydoll") && rateLimitOnce.getAndIncrement() == 0) {
                            return MockResponse()
                                .setResponseCode(429)
                                .addHeader("Retry-After", "0")
                                .setBody("""{"error":"Slow down"}""")
                        }
                        if (query == "Global Warming Pitbull") {
                            return MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "results": [
                                    {
                                      "id": "gw_id",
                                      "title": "Global Warming",
                                      "artist": "Pitbull feat. Sensato",
                                      "duration": 86,
                                      "url": "/api/stream/gw_id"
                                    }
                                  ]
                                }
                                """.trimIndent()
                            )
                        }
                        if (query.contains("Babydoll")) {
                            return MockResponse().setResponseCode(200).setBody(
                                """
                                {
                                  "results": [
                                    {
                                      "id": "bd_id",
                                      "title": "Babydoll",
                                      "artist": "Jamie Miller",
                                      "duration": 179,
                                      "url": "/api/stream/bd_id"
                                    }
                                  ]
                                }
                                """.trimIndent()
                            )
                        }
                        MockResponse().setResponseCode(200).setBody("""{"results":[]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val client = newApiClient(server.url("/").toString().trimEnd('/'))
            val progressEvents = mutableListOf<ImportProgress>()
            val result = client.importPlaylistFromUrl(
                rawUrl = "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M",
                onProgress = { progressEvents.add(it) },
                spotifyEmbedBaseUrl = server.url("/").toString().trimEnd('/'),
                retryPassDelayMs = 1L,
                serverBackoffMs = listOf(1L),
                rateLimitDefaultWaitMs = 1L,
                maxJitterMs = 0L
            )

            assertTrue(capturedImportBody.contains("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"))
            assertEquals("Spotify Favorites", result.playlistName)
            assertEquals(listOf("gw_id", "bd_id", "fallback1"), result.matchedSongs.map { it.id })
            assertTrue(progressEvents.any { it is ImportProgress.Reading })
            assertTrue(progressEvents.any { it is ImportProgress.Matching && it.total == 4 })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun importPlaylistFallsBackToSpotifyPublicEmbedWhenUpstreamFails() = runTest {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/import") -> MockResponse()
                        .setResponseCode(502)
                        .setBody("""{"error":"Spotify upstream temporarily unavailable"}""")
                    path == "/embed/playlist/37i9dQZF1DXcBWIGoYBM5M" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            <html><body>
                            <script id="__NEXT_DATA__" type="application/json">
                            {"props":{"pageProps":{"state":{"data":{"entity":{"type":"playlist","name":"Today Top Hits","trackList":[{"title":"Babydoll","subtitle":"Jamie Miller","duration":178822}]}}}}}}
                            </script>
                            </body></html>
                            """.trimIndent()
                        )
                    path.startsWith("/api/search") -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            {
                              "results": [
                                {
                                  "id": "bd_embed",
                                  "title": "Babydoll",
                                  "artist": "Jamie Miller",
                                  "duration": 179,
                                  "url": "/api/stream/bd_embed"
                                }
                              ]
                            }
                            """.trimIndent()
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val client = newApiClient(server.url("/").toString().trimEnd('/'))
            val result = client.importPlaylistFromUrl(
                rawUrl = "https://open.spotify.com/intl-en/playlist/37i9dQZF1DXcBWIGoYBM5M?si=xyz",
                spotifyEmbedBaseUrl = server.url("/").toString().trimEnd('/'),
                retryPassDelayMs = 1L,
                serverBackoffMs = listOf(1L),
                rateLimitDefaultWaitMs = 1L,
                maxJitterMs = 0L
            )
            assertEquals("Today Top Hits", result.playlistName)
            assertEquals(listOf("bd_embed"), result.matchedSongs.map { it.id })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun importPlaylistRespects401AuthErrorWithoutEmbedFallback() = runTest {
        val server = MockWebServer()
        val embedHit = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/import") -> MockResponse()
                        .setResponseCode(401)
                        .setBody("""{"error":"Sign in to import playlists."}""")
                    path.startsWith("/embed/") -> {
                        embedHit.incrementAndGet()
                        MockResponse().setResponseCode(200)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val client = newApiClient(server.url("/").toString().trimEnd('/'))
            var thrown: ApiHttpException? = null
            try {
                client.importPlaylistFromUrl(
                    rawUrl = "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
                    spotifyEmbedBaseUrl = server.url("/").toString().trimEnd('/')
                )
            } catch (err: ApiHttpException) {
                thrown = err
            }
            assertNotNull(thrown)
            assertEquals(401, thrown!!.code)
            assertEquals("Sign in to import playlists.", thrown.message)
            assertEquals(0, embedHit.get())
        } finally {
            server.shutdown()
        }
    }
}
