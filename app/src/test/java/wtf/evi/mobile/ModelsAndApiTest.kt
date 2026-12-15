package wtf.evi.mobile

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.evi.mobile.data.model.AppTheme
import wtf.evi.mobile.data.model.AudioQuality
import wtf.evi.mobile.data.model.BecauseYouListenedShelf
import wtf.evi.mobile.data.model.FlairsResponse
import wtf.evi.mobile.data.model.FriendsResponse
import wtf.evi.mobile.data.model.LyricsResponse
import wtf.evi.mobile.data.model.Mix
import wtf.evi.mobile.data.model.ProfileResponse
import wtf.evi.mobile.data.model.SearchResponse
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.model.TicketResponse
import wtf.evi.mobile.data.model.TrendingResponse
import wtf.evi.mobile.data.network.EviApiClient

class ModelsAndApiTest {

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    @Test
    fun songResolvesCoverAndStreamUrls() {
        val song = Song(
            id = "RmNS51PihtL",
            title = "Blinding Lights",
            artist = "The Weeknd",
            duration = 200.0,
            coverUrl = "/api/artwork?id=RmNS51PihtL",
            url = "/api/stream/RmNS51PihtL"
        )
        assertEquals(
            "https://evi.wtf/api/artwork?id=RmNS51PihtL&size=512&v=3",
            song.resolvedCoverUrl(512)
        )
        assertEquals(
            "https://evi.wtf/api/stream/RmNS51PihtL?quality=lossless&direct=1",
            song.resolvedStreamUrl(AudioQuality.LOSSLESS)
        )
        assertEquals(
            "https://evi.wtf/api/stream/RmNS51PihtL?quality=320&direct=1",
            song.resolvedStreamUrl(AudioQuality.HIGH)
        )
        assertEquals("3:20", song.formattedDuration)
    }

    @Test
    fun songStreamUrlSanitizesExistingQueryParamsWithoutDuplicates() {
        val songWithExistingParams = Song(
            id = "test123",
            title = "Test",
            artist = "Artist",
            url = "https://evi.wtf/api/stream/test123?quality=128&direct=1"
        )
        assertEquals(
            "https://evi.wtf/api/stream/test123?quality=lossless&direct=1",
            songWithExistingParams.resolvedStreamUrl(AudioQuality.LOSSLESS)
        )

        val songWithExtraParams = Song(
            id = "test456",
            title = "Test 2",
            artist = "Artist 2",
            url = "https://evi.wtf/api/stream/test456?token=sec_abc&quality=high&direct=0&other=true"
        )
        assertEquals(
            "https://evi.wtf/api/stream/test456?token=sec_abc&other=true&quality=320&direct=1",
            songWithExtraParams.resolvedStreamUrl(AudioQuality.HIGH)
        )
    }

    @Test
    fun parsesLyricsJson() {
        val payload = """
            {
              "lines": [
                {
                  "words": [
                    {"word": "I ", "startTime": 27395, "endTime": 27549},
                    {"word": "been ", "startTime": 27549, "endTime": 27740}
                  ],
                  "startTime": 27395,
                  "endTime": 28960
                }
              ],
              "source": "binimum"
            }
        """.trimIndent()
        val parsed = json.decodeFromString<LyricsResponse>(payload)
        assertEquals(1, parsed.lines.size)
        assertEquals("I been", parsed.lines.first().fullText)
        assertEquals(27395L, parsed.lines.first().startTime)
    }

    @Test
    fun parsesTrendingSearchAndTicketJson() {
        val ticket = json.decodeFromString<TicketResponse>("""{"id":"abc123","code":"BK2S-KF"}""")
        assertEquals("abc123", ticket.id)
        assertEquals("BK2S-KF", ticket.code)

        val trending = json.decodeFromString<TrendingResponse>("""{"albums":[],"songs":[],"country":"US"}""")
        assertEquals("US", trending.country)

        val search = json.decodeFromString<SearchResponse>(
            """{"query":"weeknd","results":[{"id":"RmNS51PihtL","title":"Blinding Lights","artist":"The Weeknd","duration":200}],"artists":[]}"""
        )
        assertEquals(1, search.results.size)
        assertEquals("RmNS51PihtL", search.results.first().id)
    }

    @Test
    fun dateKeysHaveExpectedFormat() {
        val dayKey = EviApiClient.currentDayKey()
        assertTrue(dayKey.matches(Regex("""\d{4}-\d{1,2}-\d{1,2}""")))
        val weekKey = EviApiClient.currentWeekKey(1)
        assertTrue(weekKey.matches(Regex("""\d{4}-\d{1,2}-\d{1,2}""")))
        assertTrue(EviApiClient.currentDaypart() in setOf("morning", "afternoon", "evening", "night"))
    }

    @Test
    fun parsesNestedFriendsAndProfileJsonAndMixHelpers() {
        val friendsJson = """
            {
              "friends": [
                {
                  "user": {"id":"u1","username":"alex","displayName":"Alex","code":"ALEX-99"},
                  "status": "online",
                  "nowPlaying": {
                    "song": {"id":"s1","title":"Starboy","artist":"The Weeknd","duration":230},
                    "playing": true,
                    "positionMs": 12000
                  }
                },
                {
                  "user": {"id":"u2","username":"sam","displayName":"Sam","code":"SAM-12"},
                  "status": "offline",
                  "nowPlaying": null
                }
              ],
              "requests": [
                {"user": {"id":"u3","username":"mira","displayName":"Mira","code":"MIRA-7"}, "direction": "incoming"}
              ]
            }
        """.trimIndent()
        val friendsResp = json.decodeFromString<FriendsResponse>(friendsJson)
        assertEquals(2, friendsResp.friends.size)
        assertEquals("Alex", friendsResp.friends[0].resolvedDisplayName)
        assertEquals("Starboy", friendsResp.friends[0].resolvedSong?.title)
        assertTrue(friendsResp.friends[0].isListeningNow)
        assertTrue(friendsResp.friends[1].isOffline)
        assertEquals(1, friendsResp.requests.size)
        assertEquals("incoming", friendsResp.requests[0].direction)

        val profileJson = """
            {
              "user": {"id":"u1","username":"alex","displayName":"Alex","code":"ALEX-99"},
              "prefs": {"bio":"Night listener"},
              "stats": {"friends":12,"following":8,"uniqueTracks":340,"totalPlays":9076},
              "listening": {"seconds":36000,"month":{"plays":5000,"artists":42,"daily":[1,5,3]}},
              "taste": {
                "range":"month",
                "tracks":[{"song":{"id":"s1","title":"Starboy","artist":"The Weeknd","duration":230},"plays":24}],
                "artists":[{"id":"a1","name":"The Weeknd","plays":60}]
              },
              "playlists":[{"id":"pl1","name":"Favorites","count":15}],
              "viewer":{"self":false,"friends":true}
            }
        """.trimIndent()
        val profile = json.decodeFromString<ProfileResponse>(profileJson)
        assertEquals(10.0, profile.totalHoursListened, 0.01)
        assertEquals(340, profile.stats.uniqueTracks)
        assertEquals(9076, profile.stats.totalPlays)
        assertEquals(9076, profile.resolvedTotalPlays)
        assertEquals(5000, profile.listening.month?.plays)
        assertEquals("Starboy", profile.taste?.tracks?.firstOrNull()?.song?.title)
        assertTrue(profile.viewer.friends)

        val mix = Mix(index = 1, artistNames = listOf("The Weeknd", "Daft Punk"))
        assertEquals("Daily Mix 1", mix.resolvedTitle())
        assertTrue(mix.resolvedSubtitle().contains("The Weeknd, Daft Punk"))
        val shelf = BecauseYouListenedShelf(seed = Song(id = "s1", title = "Starboy"))
        assertEquals("Starboy", shelf.seed.title)
    }

    @Test
    fun lightThemeLocalCoverUrlAndBadgesDeserializeCleanly() {
        assertTrue(AppTheme.LIGHT.isLight)
        assertEquals("Light", AppTheme.LIGHT.label)

        val localSong = Song(
            id = "local_mp3_deadbeef",
            title = "My Demo",
            artist = "Local MP3",
            coverUrl = "file:///data/user/0/wtf.evi.mobile/files/imported_mp3s/local_mp3_deadbeef.jpg",
            url = "file:///data/user/0/wtf.evi.mobile/files/imported_mp3s/local_mp3_deadbeef.mp3"
        )
        assertEquals(
            "file:///data/user/0/wtf.evi.mobile/files/imported_mp3s/local_mp3_deadbeef.jpg",
            localSong.resolvedCoverUrl(512)
        )

        val profileWithBadgesJson = """
            {
              "user": {"id":"u1","username":"alex","displayName":"Alex","code":"ALEX-99","premium":true,"flairs":["early"]},
              "prefs": {"bio":"Night listener","featuredBadges":["listener.100","airtime.10"]},
              "badges": {"earned":["listener.10","listener.100","airtime.10"]},
              "stats": {"friends":1,"following":2,"uniqueTracks":50}
            }
        """.trimIndent()
        val profile = json.decodeFromString<ProfileResponse>(profileWithBadgesJson)
        assertTrue(profile.user.premium)
        assertEquals(listOf("early"), profile.user.flairs)
        assertEquals(listOf("listener.10", "listener.100", "airtime.10"), profile.badges.earned)
        assertEquals(listOf("listener.100", "airtime.10"), profile.prefs.featuredBadges)

        val flairsJson = """{"users":{"u1":[{"id":"early","label":"Early Access","desc":"Joined during the early-access period.","icon":"rocket","color":"sky"}]}}"""
        val flairs = json.decodeFromString<FlairsResponse>(flairsJson)
        assertEquals("Early Access", flairs.users["u1"]?.firstOrNull()?.label)
    }
}
