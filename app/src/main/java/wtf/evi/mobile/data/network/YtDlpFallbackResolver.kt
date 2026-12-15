package wtf.evi.mobile.data.network

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import wtf.evi.mobile.data.model.EVI_USER_AGENT
import wtf.evi.mobile.data.model.ImportedTrack
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class DownloadedFallbackTrack(
    val audioFile: File,
    val title: String,
    val artist: String,
    val durationSec: Double,
    val coverBytes: ByteArray?,
    val cleanupDir: File
)

/**
 * Resolves and downloads unmatched external playlist tracks on-device via `yt-dlp`
 * (`youtubedl-android`), caching update checks across imports and isolating per-track
 * timeouts cleanly so one stalled URL cannot abort the playlist import.
 */
class YtDlpFallbackResolver(
    context: Context,
    private val httpClient: OkHttpClient
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val coverHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
    }
    private val tmpRootDir = File(appContext.cacheDir, "ytdlp_fallback_tmp").apply { mkdirs() }
    private val initMutex = Mutex()
    private val initialized = AtomicBoolean(false)
    private val attemptedSelfUpdate = AtomicBoolean(false)
    private val activeProcessIds = ConcurrentHashMap.newKeySet<String>()
    private val ioExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "evi-ytdlp-worker").apply { isDaemon = true }
    }
    private val watchdogExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "evi-ytdlp-watchdog").apply { isDaemon = true }
    }

    companion object {
        private const val TAG = "EviYtDlp"
        private const val PREFS_NAME = "evi_ytdlp_prefs"
        private const val KEY_LAST_UPDATE_MS = "last_ytdlp_update_ms"
        private const val UPDATE_INTERVAL_MS = 24L * 60L * 60L * 1000L
        internal const val TRACK_TIMEOUT_SECONDS = 75L
        private val AUDIO_EXTENSIONS = setOf("m4a", "mp4", "webm", "opus", "ogg", "aac", "mp3", "flac", "wav")
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

        /**
         * Builds the `yt-dlp` input target: exact URL when available (YouTube / SoundCloud),
         * or a scoped `ytsearch1:` query for metadata-only sources such as Spotify.
         */
        internal fun buildTargetForTrack(track: ImportedTrack): String {
            val explicit = track.sourceUrl.trim()
            if (explicit.isNotBlank()) return explicit
            val query = listOf(track.resolvedArtist, track.title)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .joinToString(" - ")
            return if (query.isNotBlank()) "ytsearch1:$query" else ""
        }
    }

    fun cancelActiveProcess() {
        cancelActiveProcesses()
    }

    fun cancelActiveProcesses() {
        val ids = activeProcessIds.toList()
        activeProcessIds.clear()
        for (id in ids) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        }
    }

    suspend fun preWarm(): Boolean = ensureInitialized()

    private suspend fun ensureInitialized(): Boolean = withContext(Dispatchers.IO) {
        if (initialized.get()) return@withContext true
        initMutex.withLock {
            if (initialized.get()) return@withLock true
            val res = runCatching {
                YoutubeDL.getInstance().init(appContext)
            }
            if (res.isSuccess) {
                val now = System.currentTimeMillis()
                val lastUpdateMs = prefs.getLong(KEY_LAST_UPDATE_MS, 0L)
                if (now - lastUpdateMs >= UPDATE_INTERVAL_MS && attemptedSelfUpdate.compareAndSet(false, true)) {
                    val upd = runCatching {
                        YoutubeDL.getInstance().updateYoutubeDL(appContext, YoutubeDL.UpdateChannel.STABLE)
                    }
                    if (upd.isSuccess) {
                        prefs.edit().putLong(KEY_LAST_UPDATE_MS, now).apply()
                    }
                    Log.i(TAG, "YoutubeDL update check status=${upd.getOrNull()} err=${upd.exceptionOrNull()?.message}")
                }
                initialized.set(true)
                Log.i(TAG, "YoutubeDL initialized; version=${runCatching { YoutubeDL.getInstance().version(appContext) }.getOrNull()}")
                true
            } else {
                Log.e(TAG, "YoutubeDL init failed", res.exceptionOrNull())
                false
            }
        }
    }

    /** Downloads audio + cover art for [track] via `yt-dlp`. */
    suspend fun downloadTrack(track: ImportedTrack): DownloadedFallbackTrack? = withContext(Dispatchers.IO) {
        val target = buildTargetForTrack(track)
        if (target.isBlank()) return@withContext null
        if (!ensureInitialized()) return@withContext null

        val jobDir = File(tmpRootDir, UUID.randomUUID().toString()).apply { mkdirs() }
        try {
            executeDownload(track, target, jobDir, allowSelfUpdateRetry = true)
        } catch (err: Throwable) {
            jobDir.deleteRecursively()
            throw err
        }
    }

    private suspend fun executeDownload(
        track: ImportedTrack,
        target: String,
        jobDir: File,
        allowSelfUpdateRetry: Boolean
    ): DownloadedFallbackTrack? {
        val attempt = runBlockingCancellable(target, jobDir)
        if (attempt.audioFile != null) {
            val coverBytes = resolveCoverBytes(track.artworkUrl, jobDir)
            return DownloadedFallbackTrack(
                audioFile = attempt.audioFile,
                title = track.title.ifBlank { "Untitled Track" },
                artist = track.resolvedArtist.ifBlank { "Unknown Artist" },
                durationSec = track.duration,
                coverBytes = coverBytes,
                cleanupDir = jobDir
            )
        }

        if (attempt.hadExtractorError && allowSelfUpdateRetry && attemptedSelfUpdate.compareAndSet(false, true)) {
            Log.i(TAG, "Attempting YoutubeDL self-update after failure on $target")
            val updateRes = runCatching {
                YoutubeDL.getInstance().updateYoutubeDL(appContext, YoutubeDL.UpdateChannel.STABLE)
            }
            if (updateRes.isSuccess) {
                prefs.edit().putLong(KEY_LAST_UPDATE_MS, System.currentTimeMillis()).apply()
                Log.i(TAG, "YoutubeDL self-update status=${updateRes.getOrNull()}")
                jobDir.listFiles()?.forEach { it.deleteRecursively() }
                return executeDownload(track, target, jobDir, allowSelfUpdateRetry = false)
            } else {
                Log.w(TAG, "YoutubeDL self-update failed", updateRes.exceptionOrNull())
            }
        }

        jobDir.deleteRecursively()
        return null
    }

    private data class ExecutionAttempt(
        val audioFile: File? = null,
        val hadExtractorError: Boolean = false
    )

    private suspend fun runBlockingCancellable(target: String, jobDir: File): ExecutionAttempt {
        return suspendCancellableCoroutine { cont ->
            val processId = "evi_ytdlp_${UUID.randomUUID()}"
            val timedOut = AtomicBoolean(false)
            activeProcessIds.add(processId)
            val watchdog = watchdogExecutor.schedule({
                if (activeProcessIds.remove(processId)) {
                    timedOut.set(true)
                    Log.w(TAG, "YoutubeDL timed out after ${TRACK_TIMEOUT_SECONDS}s for $target; destroying $processId")
                    runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
                }
            }, TRACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)

            cont.invokeOnCancellation {
                watchdog.cancel(false)
                activeProcessIds.remove(processId)
                runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
                runCatching { jobDir.deleteRecursively() }
            }

            ioExecutor.execute {
                try {
                    val outputTemplate = File(jobDir, "track.%(ext)s").absolutePath
                    val request = YoutubeDLRequest(target).apply {
                        addOption("-f", "bestaudio[ext=m4a]/bestaudio[ext=mp4]/bestaudio[ext=webm]/bestaudio")
                        addOption("-o", outputTemplate)
                        addOption("--no-playlist")
                        addOption("--no-mtime")
                        addOption("--no-warnings")
                        addOption("--socket-timeout", "20")
                        addOption("--retries", "2")
                        addOption("--max-filesize", "45M")
                        if (target.startsWith("ytsearch1:")) {
                            addOption("--write-thumbnail")
                            addOption("--match-filter", "duration < 600")
                        }
                    }

                    val response = YoutubeDL.getInstance().execute(request, processId)
                    val downloadedFile = findDownloadedAudioFile(jobDir)
                    val succeeded = downloadedFile != null && downloadedFile.length() > 512L
                    if (!succeeded) {
                        Log.w(TAG, "YoutubeDL no audio file for $target (exit=${response.exitCode}): err=${response.err.take(400)} out=${response.out.take(200)}")
                    }
                    if (cont.isActive) {
                        cont.resume(
                            ExecutionAttempt(
                                audioFile = if (succeeded) downloadedFile else null,
                                hadExtractorError = !succeeded && response.exitCode != 0
                            )
                        )
                    }
                } catch (err: Throwable) {
                    val canceledByWatchdog = timedOut.get()
                    if (!cont.isActive || ((err is YoutubeDL.CanceledException || err is InterruptedException) && !canceledByWatchdog)) {
                        if (cont.isActive) cont.resumeWithException(err)
                    } else {
                        if (canceledByWatchdog) {
                            Log.w(TAG, "YoutubeDL aborted after ${TRACK_TIMEOUT_SECONDS}s timeout for $target")
                        } else {
                            Log.w(TAG, "YoutubeDL exception for $target: ${err.message}", err)
                        }
                        val isExtractorErr = !canceledByWatchdog && err is YoutubeDLException
                        if (cont.isActive) {
                            cont.resume(ExecutionAttempt(audioFile = null, hadExtractorError = isExtractorErr))
                        }
                    }
                } finally {
                    watchdog.cancel(false)
                    activeProcessIds.remove(processId)
                }
            }
        }
    }

    private fun findDownloadedAudioFile(jobDir: File): File? =
        jobDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in AUDIO_EXTENSIONS && it.length() > 512L }
            ?.maxByOrNull { it.length() }

    private fun resolveCoverBytes(artworkUrl: String, jobDir: File): ByteArray? {
        val cleanUrl = artworkUrl.trim()
        if (cleanUrl.isNotBlank()) {
            val fetched = runCatching {
                val req = Request.Builder()
                    .url(cleanUrl)
                    .header("User-Agent", EVI_USER_AGENT)
                    .get()
                    .build()
                coverHttpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.bytes() else null
                }
            }.getOrNull()
            if (fetched != null && fetched.size > 128) return fetched
        }

        val thumbFile = jobDir.listFiles()
            ?.firstOrNull { it.isFile && it.extension.lowercase() in IMAGE_EXTENSIONS && it.length() > 128L }
            ?: return null

        return runCatching {
            val bmp = BitmapFactory.decodeFile(thumbFile.absolutePath) ?: return@runCatching thumbFile.readBytes()
            try {
                ByteArrayOutputStream().use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                    out.toByteArray()
                }
            } finally {
                bmp.recycle()
            }
        }.getOrNull()
    }
}
