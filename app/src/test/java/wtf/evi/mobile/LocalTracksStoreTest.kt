package wtf.evi.mobile

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import wtf.evi.mobile.data.model.AudioQuality
import wtf.evi.mobile.data.model.HistoryEntry
import wtf.evi.mobile.data.model.Playlist
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.store.LocalTracksStore
import wtf.evi.mobile.player.MediaItemMapper
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalTracksStoreTest {

    private lateinit var context: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "local_tracks_state_v1.json").delete()
        File(context.filesDir, "imported_mp3s").deleteRecursively()
    }

    @Test
    fun filenameExtractorHandlesArtistAndTitleCleanly() {
        val (title1, artist1) = LocalTracksStore.extractTitleAndArtistFromFilename("Daft Punk - Harder Better.mp3")
        assertEquals("Harder Better", title1)
        assertEquals("Daft Punk", artist1)

        val (title2, artist2) = LocalTracksStore.extractTitleAndArtistFromFilename("my_demo_beat.mp3")
        assertEquals("my demo beat", title2)
        assertEquals("Local MP3", artist2)
    }

    @Test
    fun importsMp3FilesPersistsPlaylistAndTracksPlayCounts() = runTest {
        val sourceMp3 = File(context.cacheDir, "Artist Test - Demo Song.mp3")
        sourceMp3.writeBytes(ByteArray(2048) { (it % 127).toByte() })

        try {
            val store = LocalTracksStore(context)
            val outcome = store.importMp3Uris(
                uris = listOf(Uri.fromFile(sourceMp3)),
                playlistNameInput = "My Local Mix"
            ).getOrThrow()

            assertEquals(1, outcome.importedCount)
            assertEquals("My Local Mix", outcome.playlist.name)
            assertTrue(LocalTracksStore.isLocalPlaylistId(outcome.playlist.id))

            val importedSong = outcome.playlist.songs.single()
            assertTrue(LocalTracksStore.isLocalSong(importedSong))
            assertEquals("Demo Song", importedSong.title)
            assertEquals("Artist Test", importedSong.artist)
            assertTrue(importedSong.url.startsWith("file://"))

            // MediaItemMapper preserves file:// URI cleanly for ExoPlayer
            val mediaItem = MediaItemMapper.toMediaItem(importedSong, AudioQuality.LOSSLESS)
            assertEquals("file", mediaItem.localConfiguration?.uri?.scheme)

            // Playing imported MP3 increments persistent play count & merges cleanly with remote history
            store.recordPlay(importedSong, timestampMs = 1000L)
            store.recordPlay(importedSong, timestampMs = 2000L)

            val reloadedStore = LocalTracksStore(context)
            assertEquals(1, reloadedStore.localPlaylists.size)
            assertEquals(1, reloadedStore.localHistory.size)
            assertEquals(2, reloadedStore.localHistory.single().plays)

            val merged = LocalTracksStore.mergeHistoryEntries(
                remote = listOf(HistoryEntry(song = Song(id = "remote_1", title = "Remote"), plays = 5, lastPlayedAt = 1500L)),
                local = reloadedStore.localHistory
            )
            assertNotNull(merged.firstOrNull { it.song.id == importedSong.id })
            assertEquals(importedSong.id, merged.first().song.id)

            // Same-named local supplement playlist merges cleanly with remote Evi playlist
            val remoteJwp = Playlist(
                id = "remote_jwp",
                name = "jwp",
                songs = listOf(Song(id = "evi_1", title = "Catalog Song", artist = "JustWarrenPeace"))
            )
            val localJwp = Playlist(
                id = "${LocalTracksStore.LOCAL_PLAYLIST_PREFIX}abc",
                name = "jwp",
                songs = listOf(importedSong)
            )
            val unified = LocalTracksStore.mergePlaylists(listOf(localJwp), listOf(remoteJwp))
            assertEquals(1, unified.size)
            assertEquals("remote_jwp", unified.single().id)
            assertEquals(listOf("evi_1", importedSong.id), unified.single().songs.map { it.id })
        } finally {
            sourceMp3.delete()
        }
    }

    @Test
    fun importsDownloadedM4aFallbackFileWithCoverAndDeduplicatesReimports() = runTest {
        val m4aFile = File(context.cacheDir, "fallback_rare.m4a")
        m4aFile.writeBytes(ByteArray(2048) { (it % 91).toByte() })
        val fakeCover = ByteArray(256) { 0x42.toByte() }
        try {
            val store = LocalTracksStore(context)
            val saved = store.importLocalAudioFile(
                audioFile = m4aFile,
                titleInput = "Rare Vault Track",
                artistInput = "JustWarrenPeace",
                albumInput = "jwp",
                durationSecInput = 145.0,
                coverBytes = fakeCover,
                playlistNameInput = "jwp"
            )
            assertNotNull(saved)
            assertTrue(saved!!.url.endsWith(".m4a"))
            assertTrue(saved.coverUrl.startsWith("file://"))
            assertEquals(145.0, saved.duration, 0.01)

            // Re-importing same title replaces rather than duplicating
            store.addSongToNamedPlaylist("jwp", saved)
            assertEquals(1, store.localPlaylists.single().songs.size)
        } finally {
            m4aFile.delete()
        }
    }
}
