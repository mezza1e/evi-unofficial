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
import wtf.evi.mobile.data.network.ImportProvider
import wtf.evi.mobile.data.network.PlaylistImportMatcher
import wtf.evi.mobile.data.network.PlaylistUrlHelper
import wtf.evi.mobile.data.network.SessionCookieJar
import wtf.evi.mobile.data.network.SoundCloudHtmlParser
import wtf.evi.mobile.data.network.SpotifyEmbedParser
import wtf.evi.mobile.data.network.SpotifyUrlHelper
import wtf.evi.mobile.data.network.YouTubePlaylistParser
import wtf.evi.mobile.data.network.YtDlpFallbackResolver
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

    @Test
    fun playlistUrlHelperNormalizesYouTubeAndSoundCloudLinks() {
        assertEquals(ImportProvider.YOUTUBE, PlaylistUrlHelper.detectProvider("https://youtube.com/playlist?list=PLP2JfWD0AyZI"))
        assertEquals("PLP2JfWD0AyZI", PlaylistUrlHelper.parseYouTubePlaylistId("https://youtube.com/playlist?list=PLP2JfWD0AyZI"))
        assertEquals(
            "https://www.youtube.com/playlist?list=PLP2JfWD0AyZI",
            PlaylistUrlHelper.normalizeUrl("https://youtube.com/playlist?list=PLP2JfWD0AyZI")
        )
        assertEquals(
            "https://www.youtube.com/playlist?list=PLP2JfWD0AyZI",
            PlaylistUrlHelper.normalizeUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLP2JfWD0AyZI&index=3")
        )
        assertEquals(
            "https://www.youtube.com/playlist?list=PL_ytm_99",
            PlaylistUrlHelper.normalizeUrl("https://music.youtube.com/playlist?list=PL_ytm_99&si=stripMe")
        )

        assertEquals(ImportProvider.SOUNDCLOUD, PlaylistUrlHelper.detectProvider("https://on.soundcloud.com/abcXYZ"))
        assertTrue(PlaylistUrlHelper.isShortLink("https://on.soundcloud.com/abcXYZ"))
        assertEquals(
            "https://soundcloud.com/artist-name/sets/night-drive",
            PlaylistUrlHelper.normalizeUrl("https://m.soundcloud.com/artist-name/sets/night-drive?si=tracker&utm_source=mobile")
        )
    }

    @Test
    fun youTubePlaylistParserExtractsClassicAndLockupTracks() {
        val html = """
            <html><head></head><body>
            <script>var ytInitialData = {
              "metadata": {"playlistMetadataRenderer": {"title": "Late Night Drive"}},
              "contents": {
                "items": [
                  {
                    "playlistVideoRenderer": {
                      "title": {"runs": [{"text": "The Weeknd - Blinding Lights (Official Audio)"}]},
                      "shortBylineText": {"runs": [{"text": "TheWeekndVEVO"}]},
                      "lengthSeconds": "200"
                    }
                  },
                  {
                    "lockupViewModel": {
                      "lockupMetadataViewModel": {
                        "title": {"content": "After Hours"},
                        "metadata": {
                          "contentMetadataViewModel": {
                            "metadataRows": [
                              {"metadataParts": [{"text": {"content": "The Weeknd - Topic"}}]}
                            ]
                          }
                        }
                      },
                      "contentImage": {
                        "thumbnailViewModel": {
                          "overlays": [
                            {"thumbnailBottomOverlayViewModel": {"badges": [{"thumbnailBadgeViewModel": {"text": "6:01"}}]}}
                          ]
                        }
                      }
                    }
                  }
                ]
              }
            };</script>
            </body></html>
        """.trimIndent()

        val parsed = YouTubePlaylistParser.parseHtml(html)
        assertNotNull(parsed)
        assertEquals("Late Night Drive", parsed!!.name)
        assertEquals(2, parsed.tracks.size)
        assertEquals("Blinding Lights", parsed.tracks[0].title)
        assertEquals("The Weeknd", parsed.tracks[0].artist)
        assertEquals(200.0, parsed.tracks[0].duration, 0.1)
        assertEquals("After Hours", parsed.tracks[1].title)
        assertEquals("The Weeknd", parsed.tracks[1].artist)
        assertEquals(361.0, parsed.tracks[1].duration, 0.1)
    }

    @Test
    fun youTubePlaylistParserHandlesRealNestedLockupMetadataViewModel() {
        val html = """
            <html><body>
            <script>window['ytInitialData'] = JSON.parse(el.textContent);</script>
            <script>var ytInitialData = {
              "metadata": {"playlistMetadataRenderer": {"title": "jwp"}},
              "contents": {
                "items": [
                  {
                    "lockupViewModel": {
                      "contentImage": {
                        "thumbnailViewModel": {
                          "overlays": [
                            {"thumbnailBottomOverlayViewModel": {"badges": [{"thumbnailBadgeViewModel": {"text": "2:45"}}]}}
                          ]
                        }
                      },
                      "metadata": {
                        "lockupMetadataViewModel": {
                          "title": {"content": "The Climax (Prod. Jvst X)"},
                          "metadata": {
                            "contentMetadataViewModel": {
                              "metadataRows": [
                                {"metadataParts": [{"text": {"content": "JustWarrenPeace"}}]}
                              ]
                            }
                          }
                        }
                      }
                    }
                  }
                ]
              }
            };</script>
            </body></html>
        """.trimIndent()

        val parsed = YouTubePlaylistParser.parseHtml(html)
        assertNotNull(parsed)
        assertEquals("jwp", parsed!!.name)
        assertEquals(1, parsed.tracks.size)
        assertEquals("The Climax (Prod. Jvst X)", parsed.tracks[0].title)
        assertEquals("JustWarrenPeace", parsed.tracks[0].artist)
        assertEquals(165.0, parsed.tracks[0].duration, 0.1)
    }

    @Test
    fun soundCloudHtmlParserExtractsHydrationPlaylistAndStubTrackIds() {
        val html = """
            <html><body>
            <script>window.__sc_hydration = [
              {"hydratable":"apiClient","data":{"id":"sc_client_123"}},
              {"hydratable":"playlist","data":{
                "title":"Cloud Vibes",
                "tracks":[
                  {"id":111,"title":"Artist One - Neon Lights","duration":185000,"user":{"username":"uploader_one"}},
                  {"id":987654}
                ]
              }}
            ];</script>
            </body></html>
        """.trimIndent()

        val page = SoundCloudHtmlParser.parsePage(html)
        assertNotNull(page)
        assertEquals("Cloud Vibes", page!!.playlistName)
        assertEquals("sc_client_123", page.clientId)
        assertEquals(1, page.tracks.size)
        assertEquals("Neon Lights", page.tracks[0].title)
        assertEquals("Artist One", page.tracks[0].artist)
        assertEquals(listOf(987654L), page.unresolvedTrackIds)

        val hydrated = SoundCloudHtmlParser.parseTracksApiJson(
            """[{"id":987654,"title":"Midnight City","duration":243000,"user":{"username":"M83"}}]"""
        )
        assertEquals(1, hydrated.size)
        assertEquals("Midnight City", hydrated[0].title)
        assertEquals("M83", hydrated[0].artist)
        assertEquals(243.0, hydrated[0].duration, 0.1)
    }

    @Test
    fun importPlaylistFromUrlFallsBackToYouTubeHtmlEndToEnd() = runTest {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/import") -> MockResponse()
                        .setResponseCode(502)
                        .setBody("""{"error":"Upstream failed"}""")
                    path.startsWith("/playlist?list=PLP2JfWD0AyZI") -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            <html><body><script>var ytInitialData = {
                              "metadata":{"playlistMetadataRenderer":{"title":"YT Mix"}},
                              "contents":{"playlistVideoRenderer":{"title":{"runs":[{"text":"Jamie Miller - Babydoll [Official Video]"}]},"shortBylineText":{"runs":[{"text":"Jamie Miller"}]},"lengthSeconds":"179"}}
                            };</script></body></html>
                            """.trimIndent()
                        )
                    path.startsWith("/api/search") -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """{"results":[{"id":"yt_match_1","title":"Babydoll","artist":"Jamie Miller","duration":179,"url":"/api/stream/yt_match_1"}]}"""
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = newApiClient(baseUrl)
            val result = client.importPlaylistFromUrl(
                rawUrl = "https://youtube.com/playlist?list=PLP2JfWD0AyZI",
                youtubePlaylistBaseUrl = baseUrl,
                retryPassDelayMs = 1L,
                serverBackoffMs = listOf(1L),
                rateLimitDefaultWaitMs = 1L,
                maxJitterMs = 0L
            )
            assertEquals("YT Mix", result.playlistName)
            assertEquals(listOf("yt_match_1"), result.matchedSongs.map { it.id })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun importPlaylistFromUrlFallsBackToSoundCloudHydrationAndApiV2EndToEnd() = runTest {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/import") -> MockResponse()
                        .setResponseCode(502)
                        .setBody("""{"error":"SoundCloud unsupported on upstream"}""")
                    path == "/dj-evi/sets/evening" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            <html><body><script>window.__sc_hydration = [
                              {"hydratable":"apiClient","data":{"id":"cid_test"}},
                              {"hydratable":"playlist","data":{"title":"Evening SC Set","tracks":[{"id":555001}]}}
                            ];</script></body></html>
                            """.trimIndent()
                        )
                    path.startsWith("/tracks?ids=555001&client_id=cid_test") -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""[{"id":555001,"title":"Blinding Lights","duration":200000,"user":{"username":"The Weeknd"}}]""")
                    path.startsWith("/api/search") -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """{"results":[{"id":"sc_match_1","title":"Blinding Lights","artist":"The Weeknd","duration":200,"url":"/api/stream/sc_match_1"}]}"""
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = newApiClient(baseUrl)
            val result = client.importPlaylistFromUrl(
                rawUrl = "https://soundcloud.com/dj-evi/sets/evening",
                soundCloudApiBaseUrl = baseUrl,
                soundCloudWebBaseUrl = baseUrl,
                retryPassDelayMs = 1L,
                serverBackoffMs = listOf(1L),
                rateLimitDefaultWaitMs = 1L,
                maxJitterMs = 0L
            )
            assertEquals("Evening SC Set", result.playlistName)
            assertEquals(listOf("sc_match_1"), result.matchedSongs.map { it.id })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun matchesCollabProducerTagsCurlyApostrophesAndUploaderReuploads() {
        val speedTarget = ImportedTrack(
            title = "Speed (coupe x serafim)",
            artist = "JustWarrenPeace",
            duration = 117.0
        )
        val speedCatalog = Song(
            id = "VSdgHlMXg8j",
            title = "Speed (Prod. coupe)",
            artist = "JustWarrenPeace",
            duration = 120.0,
            url = "/api/stream/VSdgHlMXg8j"
        )
        assertEquals("VSdgHlMXg8j", PlaylistImportMatcher.bestImportMatch(speedTarget, listOf(speedCatalog))?.id)

        val veraTarget = ImportedTrack(
            title = "Vera’s Ambition (Prod. Skeyez)",
            artist = "JustWarrenPeace",
            duration = 218.0
        )
        val veraCatalog = Song(
            id = "vera_1",
            title = "Veras Ambition",
            artist = "JustWarrenPeace",
            duration = 218.0,
            url = "/api/stream/vera_1"
        )
        assertEquals("vera_1", PlaylistImportMatcher.bestImportMatch(veraTarget, listOf(veraCatalog))?.id)

        val shibuyaTarget = ImportedTrack(
            title = "7AM In Shibuya (Prod. Skeyez)",
            artist = "JustWarrenPeace",
            duration = 170.0
        )
        val shibuyaCatalog = Song(
            id = "OwuAMzj03DV",
            title = "7AM In Shibuya (Prod. Skeyez)",
            artist = "死Káţzléîñ死",
            duration = 170.0,
            url = "/api/stream/OwuAMzj03DV"
        )
        assertEquals("OwuAMzj03DV", PlaylistImportMatcher.bestImportMatch(shibuyaTarget, listOf(shibuyaCatalog))?.id)

        val ebabeTarget = ImportedTrack(
            title = "e-babe",
            artist = "PiNKII",
            duration = 201.0
        )
        val ebabeCatalog = Song(
            id = "V54KS8ovhO1",
            title = "PiNKII & JustWarrenPeace - e-babe",
            artist = "死Káţzléîñ死",
            duration = 201.0,
            url = "/api/stream/V54KS8ovhO1"
        )
        assertEquals("V54KS8ovhO1", PlaylistImportMatcher.bestImportMatch(ebabeTarget, listOf(ebabeCatalog))?.id)
    }

    @Test
    fun importPlaylistRecoversFromEmptyHttp200DropsSeedsArtistCatalogAndMergesLargerYouTubeHtml() = runTest {
        val server = MockWebServer()
        val brokenHeartsHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/import") -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"name":"jwp","tracks":[{"title":"Thank You","artist":"JustWarrenPeace","duration":137}]}""")
                    path.startsWith("/playlist?list=PLP2JfWD0AyZI") -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            <html><body><script>var ytInitialData = {
                              "metadata":{"playlistMetadataRenderer":{"title":"jwp"}},
                              "contents":{"items":[
                                {"playlistVideoRenderer":{"title":{"runs":[{"text":"Thank You"}]},"shortBylineText":{"runs":[{"text":"JustWarrenPeace"}]},"lengthSeconds":"137"}},
                                {"playlistVideoRenderer":{"title":{"runs":[{"text":"Broken Hearts (Prod. benna)"}]},"shortBylineText":{"runs":[{"text":"JustWarrenPeace"}]},"lengthSeconds":"75"}},
                                {"playlistVideoRenderer":{"title":{"runs":[{"text":"Human (Prod. Skeyez)"}]},"shortBylineText":{"runs":[{"text":"JustWarrenPeace"}]},"lengthSeconds":"161"}}
                              ]}
                            };</script></body></html>
                            """.trimIndent()
                        )
                    path == "/api/catalog/artists/L7b2U20zdB6?album_limit=25" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """
                            {
                              "artist":{"id":"L7b2U20zdB6","name":"JustWarrenPeace"},
                              "albums":[],
                              "top_songs":[
                                {"id":"human_1","title":"Human (Prod. Skeyez)","artist":"JustWarrenPeace","artist_id":"L7b2U20zdB6","duration":160,"url":"/api/stream/human_1"}
                              ]
                            }
                            """.trimIndent()
                        )
                    path.startsWith("/api/search") -> {
                        val query = URLDecoder.decode(path.substringAfter("q="), StandardCharsets.UTF_8.name())
                        when {
                            query == "Thank You JustWarrenPeace" -> MockResponse().setResponseCode(200).setBody(
                                """{"results":[{"id":"ty_1","title":"Thank You","artist":"JustWarrenPeace","artist_id":"L7b2U20zdB6","duration":137,"url":"/api/stream/ty_1"}]}"""
                            )
                            query.contains("Broken Hearts") -> {
                                if (brokenHeartsHits.getAndIncrement() == 0) {
                                    // First attempt simulates upstream empty HTTP 200 soft-drop
                                    MockResponse().setResponseCode(200).setBody("""{"results":[]}""")
                                } else {
                                    MockResponse().setResponseCode(200).setBody(
                                        """{"results":[{"id":"bh_1","title":"Broken Hearts (Prod. benna)","artist":"JustWarrenPeace","artist_id":"L7b2U20zdB6","duration":76,"url":"/api/stream/bh_1"}]}"""
                                    )
                                }
                            }
                            else -> MockResponse().setResponseCode(200).setBody("""{"results":[]}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = newApiClient(baseUrl)
            val result = client.importPlaylistFromUrl(
                rawUrl = "https://youtube.com/playlist?list=PLP2JfWD0AyZI",
                youtubePlaylistBaseUrl = baseUrl,
                retryPassDelayMs = 1L,
                serverBackoffMs = listOf(1L),
                rateLimitDefaultWaitMs = 1L,
                maxJitterMs = 0L
            )
            assertEquals("jwp", result.playlistName)
            assertEquals(listOf("ty_1", "bh_1", "human_1"), result.matchedSongs.map { it.id })
            assertEquals(0, result.unmatchedCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun retainsSourceUrlAndArtworkOnUnmatchedYouTubeAndSoundCloudTracksForYtDlpFallback() = runTest {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/import") -> MockResponse().setResponseCode(200).setBody(
                        """{"name":"jwp","tracks":[{"title":"Matched Track","artist":"JustWarrenPeace","duration":120},{"title":"Rare Vault Track","artist":"JustWarrenPeace","duration":145}]}"""
                    )
                    path.startsWith("/playlist?list=PLTEST123") -> MockResponse().setResponseCode(200).setBody(
                        """
                        <html><body><script>var ytInitialData = {
                          "metadata":{"playlistMetadataRenderer":{"title":"jwp"}},
                          "contents":{"items":[
                            {"lockupViewModel":{"contentId":"vidMatched1","metadata":{"lockupMetadataViewModel":{"title":{"content":"Matched Track"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"JustWarrenPeace"}}]}]}}}}}},
                            {"lockupViewModel":{"contentId":"vidRare9999","metadata":{"lockupMetadataViewModel":{"title":{"content":"Rare Vault Track (Prod. Skeyez)"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"JustWarrenPeace"}}]}]}}}}}}
                          ]}
                        };</script></body></html>
                        """.trimIndent()
                    )
                    path.startsWith("/api/search") -> {
                        val query = URLDecoder.decode(path.substringAfter("q="), StandardCharsets.UTF_8.name())
                        if (query.contains("Matched Track")) {
                            MockResponse().setResponseCode(200).setBody(
                                """{"results":[{"id":"m1","title":"Matched Track","artist":"JustWarrenPeace","duration":120,"url":"/api/stream/m1"}]}"""
                            )
                        } else {
                            MockResponse().setResponseCode(200).setBody("""{"results":[]}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = newApiClient(baseUrl)
            val result = client.importPlaylistFromUrl(
                rawUrl = "https://youtube.com/playlist?list=PLTEST123",
                youtubePlaylistBaseUrl = baseUrl,
                retryPassDelayMs = 1L,
                serverBackoffMs = listOf(1L),
                rateLimitDefaultWaitMs = 1L,
                maxJitterMs = 0L
            )
            assertEquals(listOf("m1"), result.matchedSongs.map { it.id })
            assertEquals(1, result.unmatchedTracks.size)
            val rare = result.unmatchedTracks.single()
            assertEquals("https://www.youtube.com/watch?v=vidRare9999", rare.sourceUrl)
            assertEquals("https://i.ytimg.com/vi/vidRare9999/hqdefault.jpg", rare.artworkUrl)
            assertEquals("https://www.youtube.com/watch?v=vidRare9999", YtDlpFallbackResolver.buildTargetForTrack(rare))

            val spotifyTrack = ImportedTrack(title = "Midnight", artist = "PiNKII")
            assertEquals("ytsearch1:PiNKII - Midnight", YtDlpFallbackResolver.buildTargetForTrack(spotifyTrack))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun tripsRateLimitCircuitBreakerInsteadOfStallingOnPersistent429AndFastPathsPreMatched() = runTest {
        val searchHits = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/import") -> {
                        val tracksJson = (0 until 20).joinToString(",") { idx ->
                            if (idx == 0) {
                                """{"title":"PreMatched Hit","artist":"Artist 0","duration":120,"song":{"id":"pre0","title":"PreMatched Hit","artist":"Artist 0","duration":120,"url":"/api/stream/pre0"}}"""
                            } else {
                                """{"title":"Track $idx","artist":"Artist $idx","duration":120,"sourceUrl":"https://www.youtube.com/watch?v=vid$idx"}"""
                            }
                        }
                        MockResponse().setResponseCode(200).setBody("""{"name":"Rate Limit Test","tracks":[$tracksJson]}""")
                    }
                    path.startsWith("/api/search") -> {
                        val query = URLDecoder.decode(path.substringAfter("q="), StandardCharsets.UTF_8.name())
                        val idx = Regex("""Track (\d+)""").find(query)?.groupValues?.get(1)?.toIntOrNull()
                        val hit = searchHits.incrementAndGet()
                        if (idx != null && idx < 14) {
                            MockResponse().setResponseCode(200).setBody(
                                """{"results":[{"id":"s$idx","title":"Track $idx","artist":"Artist $idx","duration":120,"url":"/api/stream/s$idx"}]}"""
                            )
                        } else {
                            // Persistent HTTP 429 with huge Retry-After header starting at track 14
                            MockResponse()
                                .setResponseCode(429)
                                .addHeader("Retry-After", "120")
                                .setBody("""{"error":"Rate limit hit #$hit"}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val client = newApiClient(baseUrl)
            val result = client.importPlaylistFromUrl(
                rawUrl = "https://youtube.com/playlist?list=PLRATELIMIT",
                retryPassDelayMs = 1L,
                serverBackoffMs = listOf(1L),
                rateLimitDefaultWaitMs = 1L,
                maxRateLimitWaitMs = 5L,
                maxJitterMs = 0L
            )
            // Track 0 fast-pathed (0 /api/search calls), tracks 1..13 matched, tracks 14..19 handed to yt-dlp fallback
            assertEquals(14, result.matchedSongs.size)
            assertEquals("pre0", result.matchedSongs.first().id)
            assertEquals(6, result.unmatchedTracks.size)
            assertEquals("https://www.youtube.com/watch?v=vid14", result.unmatchedTracks.first().sourceUrl)
            // Circuit breaker stopped flooding search after 3 rate-limited tracks (14,15,16) instead of retrying all 6 * 30 times
            assertTrue("Expected bounded search calls <= 30, got ${searchHits.get()}", searchHits.get() <= 30)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun buildsYtDlpTargetForExplicitUrlAndMetadataFallbackTracks() {
        val explicitTrack = ImportedTrack(
            title = "The Climax",
            artist = "JustWarrenPeace",
            sourceUrl = "  https://www.youtube.com/watch?v=38MYfrJH2Tc  "
        )
        assertEquals(
            "https://www.youtube.com/watch?v=38MYfrJH2Tc",
            YtDlpFallbackResolver.buildTargetForTrack(explicitTrack)
        )

        val spotifyMetaTrack = ImportedTrack(
            title = "Pretty Boy v3",
            artist = "joji",
            sourceUrl = ""
        )
        assertEquals(
            "ytsearch1:joji - Pretty Boy v3",
            YtDlpFallbackResolver.buildTargetForTrack(spotifyMetaTrack)
        )

        assertEquals(75L, YtDlpFallbackResolver.TRACK_TIMEOUT_SECONDS)
    }
}
