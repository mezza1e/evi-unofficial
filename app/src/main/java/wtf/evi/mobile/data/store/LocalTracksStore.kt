package wtf.evi.mobile.data.store

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import wtf.evi.mobile.data.model.HistoryEntry
import wtf.evi.mobile.data.model.Playlist
import wtf.evi.mobile.data.model.Song
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@Serializable
data class LocalTracksState(
    val playlists: List<Playlist> = emptyList(),
    val history: List<HistoryEntry> = emptyList()
)

data class LocalMp3ImportOutcome(
    val playlist: Playlist,
    val importedCount: Int,
    val skippedCount: Int
)

/**
 * Manages locally imported MP3 files, extracted ID3 metadata & cover art,
 * persistent local playlists, and play-count/history tracking so imported MP3s
 * remain playable across restarts and count toward plays and listening history.
 */
class LocalTracksStore(context: Context) {

    companion object {
        const val LOCAL_PLAYLIST_PREFIX = "local_pl_"
        const val LOCAL_SONG_PREFIX = "local_mp3_"
        const val DEFAULT_MP3_PLAYLIST_NAME = "Imported MP3s"

        fun isLocalPlaylistId(id: String): Boolean = id.startsWith(LOCAL_PLAYLIST_PREFIX)

        fun isLocalSong(song: Song): Boolean =
            song.id.startsWith(LOCAL_SONG_PREFIX) || song.url.startsWith("file://")

        fun isLocalSongId(songId: String): Boolean = songId.startsWith(LOCAL_SONG_PREFIX)

        /**
         * Combines remote Evi playlists with same-named local MP3 supplement playlists so all
         * tracks (online catalog + local fallback files) appear seamlessly inside a single playlist.
         */
        internal fun mergePlaylists(
            local: List<Playlist>,
            remote: List<Playlist>
        ): List<Playlist> {
            if (local.isEmpty()) return remote
            if (remote.isEmpty()) return local
            val remoteByLowerName = HashMap<String, Int>(remote.size)
            remote.forEachIndexed { idx, pl ->
                val key = pl.name.trim().lowercase()
                if (key.isNotEmpty() && key !in remoteByLowerName) {
                    remoteByLowerName[key] = idx
                }
            }
            val mergedRemote = remote.toMutableList()
            val standaloneLocal = ArrayList<Playlist>(local.size)
            for (localPl in local) {
                val key = localPl.name.trim().lowercase()
                val remoteIdx = remoteByLowerName[key]
                if (remoteIdx != null) {
                    val rem = mergedRemote[remoteIdx]
                    val combinedSongs = (rem.songs + localPl.songs).distinctBy { it.id }
                    val existingCover = rem.cover?.takeIf { it.isNotBlank() }
                        ?: rem.songs.firstOrNull()?.resolvedCoverUrl(512)?.takeIf { it.isNotBlank() }
                        ?: localPl.cover
                    mergedRemote[remoteIdx] = rem.copy(
                        songs = combinedSongs,
                        cover = existingCover
                    )
                } else {
                    standaloneLocal.add(localPl)
                }
            }
            return (standaloneLocal + mergedRemote).distinctBy { it.id }
        }

        internal fun extractTitleAndArtistFromFilename(rawDisplayName: String): Pair<String, String> {
            val base = rawDisplayName
                .trim()
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("\\.(mp3|m4a|flac|wav|ogg|aac)$", RegexOption.IGNORE_CASE), "")
                .replace('_', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { "Untitled Track" }

            val dash = Regex("""\s+[-–—]\s+""").find(base)
            if (dash != null) {
                val left = base.substring(0, dash.range.first).trim()
                val right = base.substring(dash.range.last + 1).trim()
                if (left.isNotBlank() && right.isNotBlank()) {
                    return right to left
                }
            }
            return base to "Local MP3"
        }

        internal fun mergeHistoryEntries(
            remote: List<HistoryEntry>,
            local: List<HistoryEntry>
        ): List<HistoryEntry> {
            if (local.isEmpty()) return remote
            if (remote.isEmpty()) return local.sortedByDescending { it.lastPlayedAt }
            val byId = LinkedHashMap<String, HistoryEntry>(remote.size + local.size)
            for (entry in remote) {
                if (entry.song.id.isNotBlank()) {
                    byId[entry.song.id] = entry
                }
            }
            for (entry in local) {
                val id = entry.song.id
                if (id.isBlank()) continue
                val existing = byId[id]
                if (existing == null) {
                    byId[id] = entry
                } else {
                    byId[id] = existing.copy(
                        plays = maxOf(existing.plays, entry.plays),
                        lastPlayedAt = maxOf(existing.lastPlayedAt, entry.lastPlayedAt)
                    )
                }
            }
            return byId.values.sortedByDescending { it.lastPlayedAt }
        }
    }

    private val appContext = context.applicationContext
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val stateFile = File(appContext.filesDir, "local_tracks_state_v1.json")
    private val mp3Dir = File(appContext.filesDir, "imported_mp3s").apply { mkdirs() }
    private val lock = Any()

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<LocalTracksState> = _state.asStateFlow()

    val localPlaylists: List<Playlist>
        get() = _state.value.playlists

    val localHistory: List<HistoryEntry>
        get() = _state.value.history

    val localSongs: List<Song>
        get() = _state.value.playlists.flatMap { it.songs }.distinctBy { it.id }

    private fun loadState(): LocalTracksState {
        return runCatching {
            if (!stateFile.exists()) return@runCatching LocalTracksState()
            val decoded = json.decodeFromString<LocalTracksState>(stateFile.readText())
            // Prune missing local files cleanly
            val cleanedPlaylists = decoded.playlists.map { pl ->
                pl.copy(
                    songs = pl.songs.filter { song ->
                        val p = song.url.removePrefix("file://")
                        song.id.isNotBlank() && File(p).exists()
                    }
                )
            }
            decoded.copy(playlists = cleanedPlaylists)
        }.getOrDefault(LocalTracksState())
    }

    private fun persistStateLocked(next: LocalTracksState) {
        _state.value = next
        runCatching {
            val encoded = json.encodeToString(LocalTracksState.serializer(), next)
            val tmp = File(stateFile.parentFile, "${stateFile.name}.tmp")
            tmp.writeText(encoded)
            if (!tmp.renameTo(stateFile)) {
                stateFile.writeText(encoded)
                tmp.delete()
            }
        }
    }

    suspend fun importMp3Uris(
        uris: List<Uri>,
        playlistNameInput: String
    ): Result<LocalMp3ImportOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            if (uris.isEmpty()) throw IllegalArgumentException("No MP3 files selected.")
            val targetName = playlistNameInput.trim().ifBlank { DEFAULT_MP3_PLAYLIST_NAME }
            val importedSongs = mutableListOf<Song>()
            var skipped = 0

            for (uri in uris) {
                val song = runCatching { importSingleUri(uri) }.getOrNull()
                if (song != null) {
                    importedSongs += song
                } else {
                    skipped++
                }
            }

            if (importedSongs.isEmpty()) {
                throw IllegalStateException("Couldn't read the selected MP3 file(s).")
            }

            val updatedPlaylist = synchronized(lock) {
                val cur = _state.value
                val existingIdx = cur.playlists.indexOfFirst {
                    it.name.equals(targetName, ignoreCase = true)
                }
                val nextPlaylists = cur.playlists.toMutableList()
                val targetPlaylist = if (existingIdx >= 0) {
                    val prev = nextPlaylists[existingIdx]
                    val incomingTitles = importedSongs.map { it.title.trim().lowercase() }.toSet()
                    val keptPrev = prev.songs.filterNot { it.title.trim().lowercase() in incomingTitles }
                    val merged = (keptPrev + importedSongs).distinctBy { it.id }
                    prev.copy(songs = merged).also { nextPlaylists[existingIdx] = it }
                } else {
                    val newId = LOCAL_PLAYLIST_PREFIX + UUID.randomUUID().toString().take(8)
                    Playlist(
                        id = newId,
                        name = targetName,
                        songs = importedSongs.distinctBy { it.id },
                        cover = importedSongs.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl
                    ).also { nextPlaylists.add(0, it) }
                }
                persistStateLocked(cur.copy(playlists = nextPlaylists))
                targetPlaylist
            }

            LocalMp3ImportOutcome(
                playlist = updatedPlaylist,
                importedCount = importedSongs.size,
                skippedCount = skipped
            )
        }
    }

    private fun importSingleUri(uri: Uri): Song? {
        val resolver = appContext.contentResolver
        val displayName = resolveDisplayName(uri) ?: "track.mp3"
        val tempFile = File(mp3Dir, "tmp_${UUID.randomUUID()}.mp3")
        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L

        resolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().use { output ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                    output.write(buf, 0, n)
                    totalBytes += n
                }
            }
        } ?: return null

        if (totalBytes < 512L) {
            tempFile.delete()
            return null
        }

        val hashHex = digest.digest().joinToString("") { "%02x".format(it) }.take(16)
        val songId = "$LOCAL_SONG_PREFIX$hashHex"
        val destFile = File(mp3Dir, "$songId.mp3")
        if (destFile.exists() && destFile.length() > 512L) {
            tempFile.delete()
        } else if (!tempFile.renameTo(destFile)) {
            tempFile.copyTo(destFile, overwrite = true)
            tempFile.delete()
        }

        val (fallbackTitle, fallbackArtist) = extractTitleAndArtistFromFilename(displayName)
        var title = fallbackTitle
        var artist = fallbackArtist
        var album = "Imported MP3s"
        var durationSec = 0.0
        val artFile = File(mp3Dir, "$songId.jpg")
        var hasCover = artFile.exists() && artFile.length() > 0L

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(destFile.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.trim()?.takeIf { it.isNotBlank() }?.let { title = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.trim()?.takeIf { it.isNotBlank() }?.let { artist = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.trim()?.takeIf { it.isNotBlank() }?.let { album = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0L }?.let { durationSec = it / 1000.0 }
            if (!hasCover) {
                val pic = retriever.embeddedPicture
                if (pic != null && pic.isNotEmpty()) {
                    runCatching {
                        artFile.writeBytes(pic)
                        hasCover = true
                    }
                }
            }
        } catch (_: Throwable) {
            // Keep filename-derived fallback metadata if ID3 parsing fails
        } finally {
            runCatching { retriever.release() }
        }

        val coverUri = if (hasCover) Uri.fromFile(artFile).toString() else ""
        return Song(
            id = songId,
            title = title,
            artist = artist,
            album = album,
            duration = durationSec,
            coverUrl = coverUri,
            coverUrlLarge = coverUri,
            url = Uri.fromFile(destFile).toString()
        )
    }

    private fun resolveDisplayName(uri: Uri): String? {
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) {
                    return cursor.getString(idx)
                }
            }
        }
        return uri.lastPathSegment
    }

    fun recordPlay(song: Song, timestampMs: Long = System.currentTimeMillis()) {
        if (song.id.isBlank()) return
        synchronized(lock) {
            val cur = _state.value
            val existing = cur.history.firstOrNull { it.song.id == song.id }
            val nextEntry = if (existing != null) {
                existing.copy(
                    song = song,
                    plays = existing.plays + 1,
                    lastPlayedAt = maxOf(existing.lastPlayedAt, timestampMs)
                )
            } else {
                HistoryEntry(
                    song = song,
                    plays = 1,
                    lastPlayedAt = timestampMs
                )
            }
            val nextHistory = (listOf(nextEntry) + cur.history.filterNot { it.song.id == song.id }).take(200)
            persistStateLocked(cur.copy(history = nextHistory))
        }
    }

    fun addSongToNamedPlaylist(playlistName: String, song: Song): Playlist? = synchronized(lock) {
        val targetName = playlistName.trim().ifBlank { DEFAULT_MP3_PLAYLIST_NAME }
        val cur = _state.value
        val existingIdx = cur.playlists.indexOfFirst { it.name.trim().equals(targetName, ignoreCase = true) }
        val next = cur.playlists.toMutableList()
        val updated = if (existingIdx >= 0) {
            val prev = next[existingIdx]
            val incomingTitle = song.title.trim().lowercase()
            prev.copy(
                songs = prev.songs.filterNot {
                    it.id == song.id || (incomingTitle.isNotEmpty() && it.title.trim().lowercase() == incomingTitle)
                } + song
            ).also { next[existingIdx] = it }
        } else {
            val newId = LOCAL_PLAYLIST_PREFIX + UUID.randomUUID().toString().take(8)
            Playlist(
                id = newId,
                name = targetName,
                songs = listOf(song),
                cover = song.coverUrl.takeIf { it.isNotBlank() }
            ).also { next.add(0, it) }
        }
        persistStateLocked(cur.copy(playlists = next))
        updated
    }

    /**
     * Copies a locally downloaded audio file into [mp3Dir] using content-addressed storage,
     * attaches artwork & extracted duration metadata, and adds it to the named local playlist.
     */
    suspend fun importLocalAudioFile(
        audioFile: File,
        titleInput: String,
        artistInput: String,
        albumInput: String = "Imported Tracks",
        durationSecInput: Double = 0.0,
        coverBytes: ByteArray? = null,
        playlistNameInput: String
    ): Song? = withContext(Dispatchers.IO) {
        if (!audioFile.exists() || audioFile.length() < 512L) return@withContext null

        val digest = MessageDigest.getInstance("SHA-256")
        audioFile.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val hashHex = digest.digest().joinToString("") { "%02x".format(it) }.take(16)
        val songId = "$LOCAL_SONG_PREFIX$hashHex"
        val ext = audioFile.extension.trim().lowercase().takeIf {
            it in setOf("mp3", "m4a", "mp4", "webm", "opus", "ogg", "aac", "flac", "wav")
        } ?: "m4a"
        val destFile = File(mp3Dir, "$songId.$ext")
        if (!(destFile.exists() && destFile.length() > 512L)) {
            audioFile.copyTo(destFile, overwrite = true)
        }

        val artFile = File(mp3Dir, "$songId.jpg")
        var hasCover = artFile.exists() && artFile.length() > 0L
        if (!hasCover && coverBytes != null && coverBytes.size > 128) {
            runCatching {
                artFile.writeBytes(coverBytes)
                hasCover = true
            }
        }

        var durationSec = durationSecInput
        if (durationSec <= 0.0 || !hasCover) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(destFile.absolutePath)
                if (durationSec <= 0.0) {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.takeIf { it > 0L }?.let { durationSec = it / 1000.0 }
                }
                if (!hasCover) {
                    val pic = retriever.embeddedPicture
                    if (pic != null && pic.isNotEmpty()) {
                        runCatching {
                            artFile.writeBytes(pic)
                            hasCover = true
                        }
                    }
                }
            } catch (_: Throwable) {
                // Keep caller metadata if container metadata fails to parse
            } finally {
                runCatching { retriever.release() }
            }
        }

        val targetPlaylistName = playlistNameInput.trim().ifBlank { DEFAULT_MP3_PLAYLIST_NAME }
        val cleanTitle = titleInput.trim().ifBlank { "Untitled Track" }
        val cleanArtist = artistInput.trim().ifBlank { "Unknown Artist" }
        val cleanAlbum = albumInput.trim().ifBlank { targetPlaylistName }
        val coverUri = if (hasCover) Uri.fromFile(artFile).toString() else ""
        val song = Song(
            id = songId,
            title = cleanTitle,
            artist = cleanArtist,
            album = cleanAlbum,
            duration = durationSec,
            coverUrl = coverUri,
            coverUrlLarge = coverUri,
            url = Uri.fromFile(destFile).toString()
        )
        addSongToNamedPlaylist(targetPlaylistName, song)
        song
    }

    fun removeSongFromNamedPlaylist(playlistName: String, songId: String): Playlist? = synchronized(lock) {
        val targetName = playlistName.trim()
        val cur = _state.value
        val idx = cur.playlists.indexOfFirst { it.name.trim().equals(targetName, ignoreCase = true) }
        if (idx < 0) return@synchronized null
        val prev = cur.playlists[idx]
        val nextSongs = prev.songs.filterNot { it.id == songId }
        val next = cur.playlists.toMutableList()
        if (nextSongs.isEmpty()) {
            next.removeAt(idx)
            persistStateLocked(cur.copy(playlists = next))
            return@synchronized null
        } else {
            val updated = prev.copy(songs = nextSongs)
            next[idx] = updated
            persistStateLocked(cur.copy(playlists = next))
            return@synchronized updated
        }
    }

    fun renameNamedPlaylist(oldName: String, newName: String) = synchronized(lock) {
        val trimmed = newName.trim()
        if (trimmed.isBlank()) return@synchronized
        val cur = _state.value
        val idx = cur.playlists.indexOfFirst { it.name.trim().equals(oldName.trim(), ignoreCase = true) }
        if (idx >= 0) {
            val next = cur.playlists.toMutableList()
            next[idx] = next[idx].copy(name = trimmed)
            persistStateLocked(cur.copy(playlists = next))
        }
    }

    fun deleteNamedPlaylist(name: String) = synchronized(lock) {
        val cur = _state.value
        val next = cur.playlists.filterNot { it.name.trim().equals(name.trim(), ignoreCase = true) }
        if (next.size != cur.playlists.size) {
            persistStateLocked(cur.copy(playlists = next))
        }
    }

    fun addSongToPlaylist(playlistId: String, song: Song): Playlist? = synchronized(lock) {
        val cur = _state.value
        val target = cur.playlists.firstOrNull { it.id == playlistId } ?: return@synchronized null
        val updated = target.copy(songs = target.songs.filterNot { it.id == song.id } + song)
        val next = cur.playlists.map { if (it.id == playlistId) updated else it }
        persistStateLocked(cur.copy(playlists = next))
        updated
    }

    fun removeSongFromPlaylist(playlistId: String, songId: String): Playlist? = synchronized(lock) {
        val cur = _state.value
        val target = cur.playlists.firstOrNull { it.id == playlistId } ?: return@synchronized null
        val updated = target.copy(songs = target.songs.filterNot { it.id == songId })
        val next = cur.playlists.map { if (it.id == playlistId) updated else it }
        persistStateLocked(cur.copy(playlists = next))
        updated
    }

    fun renamePlaylist(playlistId: String, newName: String): Playlist? = synchronized(lock) {
        val trimmed = newName.trim()
        if (trimmed.isBlank()) return@synchronized null
        val cur = _state.value
        val target = cur.playlists.firstOrNull { it.id == playlistId } ?: return@synchronized null
        val updated = target.copy(name = trimmed)
        val next = cur.playlists.map { if (it.id == playlistId) updated else it }
        persistStateLocked(cur.copy(playlists = next))
        updated
    }

    fun deletePlaylist(playlistId: String) {
        synchronized(lock) {
            val cur = _state.value
            val next = cur.playlists.filterNot { it.id == playlistId }
            persistStateLocked(cur.copy(playlists = next))
        }
    }
}
