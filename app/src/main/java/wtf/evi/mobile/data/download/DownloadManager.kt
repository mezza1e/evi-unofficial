package wtf.evi.mobile.data.download

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import wtf.evi.mobile.data.model.AudioQuality
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.data.store.DownloadStore
import wtf.evi.mobile.data.store.LocalTracksStore
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

class DownloadManager(
    private val context: Context,
    private val httpClient: OkHttpClient,
    val downloadStore: DownloadStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadSemaphore = Semaphore(6) // Up to 6 parallel downloads
    private val activeJobs = ConcurrentHashMap<String, Job>()

    fun downloadSong(song: Song, quality: AudioQuality = AudioQuality.HIGH) {
        if (LocalTracksStore.isLocalSong(song) || song.url.startsWith("file://")) {
            if (downloadStore.resolveExistingLocalFile(song) != null && !downloadStore.isDownloaded(song.id)) {
                downloadStore.addDownloadedSong(song)
            }
            downloadStore.updateProgress(song.id, null)
            return
        }
        if (downloadStore.isDownloaded(song.id)) return
        if (activeJobs.containsKey(song.id)) return

        val job = scope.launch {
            try {
                downloadSemaphore.withPermit {
                    runDownload(song, quality)
                }
            } finally {
                activeJobs.remove(song.id)
                downloadStore.updateProgress(song.id, null)
            }
        }
        activeJobs[song.id] = job
    }

    fun downloadSongs(songs: List<Song>, quality: AudioQuality = AudioQuality.HIGH) {
        val localReady = songs.filter { song ->
            (LocalTracksStore.isLocalSong(song) || song.url.startsWith("file://")) &&
                downloadStore.resolveExistingLocalFile(song) != null &&
                !downloadStore.isDownloaded(song.id)
        }
        if (localReady.isNotEmpty()) {
            downloadStore.addDownloadedSongs(localReady)
        }
        songs.forEach { song ->
            if (!LocalTracksStore.isLocalSong(song) && !song.url.startsWith("file://")) {
                downloadSong(song, quality)
            }
        }
    }

    fun cancelDownload(songId: String) {
        activeJobs.remove(songId)?.cancel()
        downloadStore.updateProgress(songId, null)
        downloadStore.getTempAudioFile(songId).delete()
    }

    fun deleteDownload(songId: String) {
        cancelDownload(songId)
        downloadStore.removeDownloadedSong(songId)
    }

    fun deleteDownloads(songs: List<Song>) {
        songs.forEach { deleteDownload(it.id) }
    }

    fun deleteAllDownloads() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        downloadStore.removeAllDownloads()
    }

    private suspend fun runDownload(song: Song, quality: AudioQuality) = withContext(Dispatchers.IO) {
        val streamUrl = song.resolvedStreamUrl(quality)
        val tempFile = downloadStore.getTempAudioFile(song.id)
        val finalAudioFile = downloadStore.getDownloadedAudioFile(song.id) ?: return@withContext

        try {
            downloadStore.updateProgress(song.id, 0.05f)

            // 1. Download stream audio
            val request = Request.Builder()
                .url(streamUrl)
                .build()

            httpClient.newCall(request).execute().use { response ->
                val contentType = response.header("Content-Type")?.lowercase().orEmpty()
                val isErrorPayload = contentType.contains("text/html") || contentType.contains("application/json")
                if (!response.isSuccessful || isErrorPayload) {
                    Log.w("EviDownload", "Rejected HTTP ${response.code} contentType=$contentType for ${song.id} (${song.title})")
                    downloadStore.updateProgress(song.id, null)
                    tempFile.delete()
                    return@withContext
                }

                val body = response.body ?: run {
                    downloadStore.updateProgress(song.id, null)
                    tempFile.delete()
                    return@withContext
                }

                val totalBytes = body.contentLength().coerceAtLeast(1L)
                var bytesRead = 0L
                var lastReported = 0.05f

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            bytesRead += read
                            val progress = (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.95f)
                            if (progress - lastReported >= 0.02f) {
                                lastReported = progress
                                downloadStore.updateProgress(song.id, progress)
                            }
                        }
                        output.flush()
                    }
                }
            }

            // Verify integrity
            if (tempFile.exists() && tempFile.length() > 1024L) {
                if (finalAudioFile.exists()) finalAudioFile.delete()
                tempFile.renameTo(finalAudioFile)

                // 2. Download thumbnail
                val thumbUrl = song.resolvedCoverUrl(256)
                if (thumbUrl.isNotBlank() && !thumbUrl.startsWith("file://")) {
                    runCatching {
                        val thumbReq = Request.Builder().url(thumbUrl).build()
                        httpClient.newCall(thumbReq).execute().use { tResp ->
                            if (tResp.isSuccessful) {
                                tResp.body?.byteStream()?.use { tIn ->
                                    downloadStore.getDownloadedThumbFile(song.id)?.let { tFile ->
                                        FileOutputStream(tFile).use { tOut ->
                                            tIn.copyTo(tOut)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                downloadStore.addDownloadedSong(song)
            } else {
                Log.w("EviDownload", "Downloaded file invalid/too small for ${song.id} (${song.title})")
                tempFile.delete()
                downloadStore.updateProgress(song.id, null)
            }
        } catch (e: CancellationException) {
            tempFile.delete()
            downloadStore.updateProgress(song.id, null)
            throw e
        } catch (e: Throwable) {
            Log.w("EviDownload", "Failed downloading ${song.id} (${song.title}): ${e.message}")
            tempFile.delete()
            downloadStore.updateProgress(song.id, null)
        }
    }
}
