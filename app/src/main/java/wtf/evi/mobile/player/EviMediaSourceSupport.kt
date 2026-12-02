package wtf.evi.mobile.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.mp3.Mp3Extractor
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import wtf.evi.mobile.data.model.EVI_USER_AGENT
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared Media3 data-source, extractor, call-cancellation, and duration-guard helpers used by
 * [EviPlaybackService] and integration tests.
 *
 * Key guarantees:
 * 1. Lock-free direct streaming without `SimpleCache` / `CacheDataSink` 2MB fragment splitting:
 *    - Initial track opens issue a single clean HTTP request (no artificial `Range: bytes=0-2MB`
 *      teardown every 2MB, no global SQLite monitor lock, no cross-restart corrupted `exo_len`).
 *    - A bounded RAM-only sequential prefix cache ([ActiveStreamMemoryCache]) lets backward seeks,
 *      in-song scrubs, and completed `REPEAT_MODE_ONE` ("Loop 1") replays read at memory speed with
 *      zero network/SQLite stalls — even on chunked or non-ranged (`200 OK`) HTTP streams.
 * 2. Out-of-band [SourceCallTracker] cancellation:
 *    - Aborting a track on skip (`releasePeriod`/`releaseSourceInternal`) or out-of-buffer seek
 *      immediately calls `Call.cancel()` on in-flight OkHttp sockets without waiting for `readTimeout`
 *      or synchronous `skipBytes()` drain loops to finish on the loader thread.
 * 3. Universal seekability ([SeekabilityEnsuringExtractorFactory]):
 *    - Keeps CBR/Xing/MP4/FLAC/ADTS fast range seeking when length is known, retains `IndexSeeker`
 *      for chunked MP3s, and wraps `SeekMap.Unseekable` containers (such as fragmented MP4 without
 *      `sidx` or chunked ADTS/AAC/FLAC) in a seekable map so `MediaController` exposes
 *      `COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM` and seeks inside buffered/RAM-cached audio never drop.
 * 4. [DurationGuardedMediaSource] protects timeline duration in BOTH directions (truncated ~10s
 *    segments AND inflated >1.35x VBR CBR estimates) and clears spurious `isLive` flags on finite
 *    chunked tracks.
 */
@OptIn(UnstableApi::class)
object EviMediaSourceSupport {

    internal const val MIN_GUARD_THRESHOLD_US = 15_000_000L // 15s
    internal const val MIN_VALID_DURATION_RATIO = 0.70
    internal const val MAX_VALID_DURATION_RATIO = 1.35

    private const val REDIRECT_CACHE_TTL_MS = 90_000L
    private const val MAX_REDIRECT_CACHE_ENTRIES = 64

    private const val MEMORY_BLOCK_SIZE = 65_536
    private const val MAX_MEMORY_ENTRY_BYTES = 16L * 1024L * 1024L
    private const val MAX_MEMORY_TOTAL_BYTES = 24L * 1024L * 1024L
    private const val MIN_COMPLETE_SANITY_BYTES = 32_768L

    private data class CachedRedirect(
        val targetUri: Uri,
        val expiresAtElapsedMs: Long
    )

    private val inMemoryRedirects = ConcurrentHashMap<String, CachedRedirect>()

    internal fun clearRedirectCache() {
        inMemoryRedirects.clear()
    }

    /**
     * Bounded RAM-only prefix cache storing sequential `[0 .. prefixLength)` bytes for active and
     * recently completed tracks so backward seeks and `REPEAT_MODE_ONE` loops stay instant and
     * completely free of SQLite locks or disk corruption.
     */
    internal class StreamMemoryEntry(val key: String) {
        private val blocks = ArrayList<ByteArray>(32)
        private var length: Long = 0L
        @Volatile var isComplete: Boolean = false
            private set
        @Volatile var knownContentLength: Long = C.LENGTH_UNSET.toLong()
        @Volatile var responseHeaders: Map<String, List<String>> = emptyMap()
        @Volatile var abortedByTruncation: Boolean = false

        @Synchronized
        fun prefixLength(): Long = length

        @Synchronized
        fun appendAt(offset: Long, buffer: ByteArray, off: Int, count: Int): Long {
            if (abortedByTruncation || isComplete || count <= 0) return 0L
            // Only extend the contiguous prefix from byte 0; overlap writes advance past existing prefix.
            if (offset > length) return 0L
            val startInBuf = (length - offset).toInt()
            if (startInBuf >= count) return 0L
            val toCopy = count - startInBuf
            if (length + toCopy > MAX_MEMORY_ENTRY_BYTES) {
                return 0L
            }
            var srcOff = off + startInBuf
            var remaining = toCopy
            while (remaining > 0) {
                val blockIdx = (length / MEMORY_BLOCK_SIZE).toInt()
                val blockOff = (length % MEMORY_BLOCK_SIZE).toInt()
                val block = if (blockIdx < blocks.size) {
                    blocks[blockIdx]
                } else {
                    ByteArray(MEMORY_BLOCK_SIZE).also { blocks.add(it) }
                }
                val chunk = minOf(remaining, MEMORY_BLOCK_SIZE - blockOff)
                System.arraycopy(buffer, srcOff, block, blockOff, chunk)
                srcOff += chunk
                length += chunk
                remaining -= chunk
            }
            return toCopy.toLong()
        }

        @Synchronized
        fun readAt(position: Long, dst: ByteArray, dstOffset: Int, maxLen: Int): Int {
            if (position < 0L || position >= length || maxLen <= 0) return 0
            val avail = (length - position).coerceAtMost(maxLen.toLong()).toInt()
            var pos = position
            var outOff = dstOffset
            var remaining = avail
            while (remaining > 0) {
                val blockIdx = (pos / MEMORY_BLOCK_SIZE).toInt()
                val blockOff = (pos % MEMORY_BLOCK_SIZE).toInt()
                val block = blocks.getOrNull(blockIdx) ?: break
                val chunk = minOf(remaining, MEMORY_BLOCK_SIZE - blockOff)
                System.arraycopy(block, blockOff, dst, outOff, chunk)
                pos += chunk
                outOff += chunk
                remaining -= chunk
            }
            return avail - remaining
        }

        @Synchronized
        fun markCompleteIfValid(expectedDurationUs: Long) {
            if (abortedByTruncation || length <= 0L) return
            val knownLen = knownContentLength
            if (knownLen > 0L && length != knownLen) {
                return
            }
            if (expectedDurationUs >= MIN_GUARD_THRESHOLD_US && length < MIN_COMPLETE_SANITY_BYTES) {
                return
            }
            isComplete = true
        }

        @Synchronized
        fun invalidate() {
            abortedByTruncation = true
            isComplete = false
            blocks.clear()
            length = 0L
        }
    }

    private object ActiveStreamMemoryCache {
        private val lru = object : LinkedHashMap<String, StreamMemoryEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StreamMemoryEntry>?): Boolean = false
        }
        private var approxTotalBytes = 0L

        @Synchronized
        fun get(key: String): StreamMemoryEntry? = lru[key]

        @Synchronized
        fun getOrCreate(key: String): StreamMemoryEntry {
            val existing = lru[key]
            if (existing != null) return existing
            trimToFit(0L)
            return StreamMemoryEntry(key).also { lru[key] = it }
        }

        @Synchronized
        fun recordAddedBytes(delta: Long) {
            if (delta <= 0L) return
            approxTotalBytes += delta
            if (approxTotalBytes > MAX_MEMORY_TOTAL_BYTES) {
                trimToFit(delta)
            }
        }

        private fun trimToFit(incoming: Long) {
            val it = lru.entries.iterator()
            while (it.hasNext() && (approxTotalBytes + incoming > MAX_MEMORY_TOTAL_BYTES || lru.size > 12)) {
                val entry = it.next().value
                approxTotalBytes = (approxTotalBytes - entry.prefixLength()).coerceAtLeast(0L)
                it.remove()
            }
        }

        @Synchronized
        fun remove(key: String) {
            val removed = lru.remove(key) ?: return
            approxTotalBytes = (approxTotalBytes - removed.prefixLength()).coerceAtLeast(0L)
            removed.invalidate()
        }

        @Synchronized
        fun clear() {
            lru.values.forEach { it.invalidate() }
            lru.clear()
            approxTotalBytes = 0L
        }
    }

    fun evictMemoryCache(cacheKey: String?) {
        if (!cacheKey.isNullOrBlank()) {
            ActiveStreamMemoryCache.remove(cacheKey)
        }
    }

    fun clearAllTransientCaches() {
        inMemoryRedirects.clear()
        ActiveStreamMemoryCache.clear()
    }

    /**
     * Tracks all active OkHttp [Call]s associated with a single [DurationGuardedMediaSource] so
     * track skips and out-of-buffer seeks can abort blocked HTTP sockets immediately out-of-band.
     */
    internal class SourceCallTracker {
        private val activeCalls = LinkedHashSet<Call>()

        fun wrapFactory(delegate: Call.Factory, perDataSourceActiveCall: AtomicReference<Call?>): Call.Factory {
            return Call.Factory { request ->
                val call = delegate.newCall(request)
                val prev = perDataSourceActiveCall.getAndSet(call)
                synchronized(activeCalls) {
                    if (prev != null) activeCalls.remove(prev)
                    activeCalls.add(call)
                }
                prev?.cancel()
                call
            }
        }

        fun unregister(call: Call?) {
            if (call == null) return
            synchronized(activeCalls) {
                activeCalls.remove(call)
            }
        }

        fun cancelAll() {
            val snapshot = synchronized(activeCalls) {
                if (activeCalls.isEmpty()) {
                    emptyList()
                } else {
                    ArrayList(activeCalls).also { activeCalls.clear() }
                }
            }
            for (call in snapshot) {
                runCatching { call.cancel() }
            }
        }
    }

    private class CancelableCallFactory(
        private val delegate: Call.Factory,
        private val sourceTracker: SourceCallTracker? = null
    ) : Call.Factory {
        private val activeCall = AtomicReference<Call?>(null)
        private val wrapped = sourceTracker?.wrapFactory(delegate, activeCall)

        override fun newCall(request: Request): Call {
            if (wrapped != null) {
                return wrapped.newCall(request)
            }
            val call = delegate.newCall(request)
            activeCall.getAndSet(call)?.cancel()
            return call
        }

        fun cancelActive() {
            val call = activeCall.getAndSet(null)
            sourceTracker?.unregister(call)
            call?.cancel()
        }

        fun releaseCompleted() {
            val call = activeCall.getAndSet(null)
            sourceTracker?.unregister(call)
        }
    }

    /**
     * Wraps an [OkHttpDataSource] with:
     * - Immediate call cancellation on abort or period/source release,
     * - In-memory short-TTL 302 redirect reuse (never persisted to disk),
     * - Stable [getUri] reporting returning the original request URI,
     * - Bounded in-memory prefix & completed-track replay via [ActiveStreamMemoryCache].
     */
    class StableUriDataSource(
        private val delegate: DataSource,
        private val onCloseCancel: (() -> Unit)? = null,
        private val onCloseCompleted: (() -> Unit)? = null,
        private val expectedDurationUs: Long = C.TIME_UNSET,
        private val enableMemoryCache: Boolean = true
    ) : DataSource {
        private var requestUri: Uri? = null
        private var activeDataSpec: DataSpec? = null
        private var activeCacheKey: String? = null
        private var memoryEntry: StreamMemoryEntry? = null
        private var readingFromMemoryOnly: Boolean = false
        private var upstreamOpen: Boolean = false
        private var currentReadPosition: Long = 0L
        private var memoryBytesRemaining: Long = C.LENGTH_UNSET.toLong()
        private var transferStartedNotified: Boolean = false
        private var reachedEof: Boolean = false
        private val transferListeners = mutableListOf<TransferListener>()

        override fun addTransferListener(transferListener: TransferListener) {
            transferListeners.add(transferListener)
            delegate.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val originalUri = dataSpec.uri
            requestUri = originalUri
            activeDataSpec = dataSpec
            currentReadPosition = dataSpec.position
            reachedEof = false
            readingFromMemoryOnly = false
            upstreamOpen = false
            transferStartedNotified = false

            val key = if (enableMemoryCache && isHttpUri(originalUri)) {
                dataSpec.key?.takeIf { it.isNotBlank() } ?: originalUri.toString()
            } else {
                null
            }
            activeCacheKey = key

            val entry = if (key != null) ActiveStreamMemoryCache.get(key) else null
            memoryEntry = entry

            // Fast path 1: completed track in RAM -> serve 100% from memory (0 network/SQLite locks!)
            if (entry != null && entry.isComplete) {
                val totalLen = entry.prefixLength()
                if (dataSpec.position > totalLen) {
                    throw HttpDataSource.InvalidResponseCodeException(
                        416,
                        "Range Not Satisfiable",
                        androidx.media3.datasource.DataSourceException(2008),
                        entry.responseHeaders,
                        dataSpec,
                        ByteArray(0)
                    )
                }
                val remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                    minOf(dataSpec.length, totalLen - dataSpec.position)
                } else {
                    totalLen - dataSpec.position
                }
                readingFromMemoryOnly = true
                memoryBytesRemaining = remaining
                notifyTransferStart(dataSpec, isNetwork = false)
                return remaining
            }

            // Fast path 2: in-progress prefix in RAM covers start offset -> avoid re-downloading [0..prefix)
            // on chunked/no-range backward scrubs; once prefix runs out we seamlessly continue upstream.
            if (entry != null && dataSpec.position < entry.prefixLength()) {
                val knownLen = entry.knownContentLength
                val remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                    dataSpec.length
                } else if (knownLen > 0L && knownLen >= dataSpec.position) {
                    knownLen - dataSpec.position
                } else {
                    C.LENGTH_UNSET.toLong()
                }
                memoryBytesRemaining = remaining
                notifyTransferStart(dataSpec, isNetwork = false)
                return remaining
            }

            val bytesToRead = openUpstream(dataSpec)
            return bytesToRead
        }

        private fun openUpstream(spec: DataSpec): Long {
            val originalUri = spec.uri
            val uriKey = originalUri.toString()
            val cachedRedirect = inMemoryRedirects[uriKey]
            val now = SystemClock.elapsedRealtime()
            val openedBytes = if (cachedRedirect != null && now < cachedRedirect.expiresAtElapsedMs) {
                val redirectedSpec = spec.buildUpon().setUri(cachedRedirect.targetUri).build()
                try {
                    delegate.open(redirectedSpec)
                } catch (e: IOException) {
                    inMemoryRedirects.remove(uriKey)
                    onCloseCancel?.invoke()
                    runCatching { delegate.close() }
                    if (e is java.io.InterruptedIOException ||
                        Thread.currentThread().isInterrupted ||
                        (e is HttpDataSource.InvalidResponseCodeException && e.responseCode == 416)
                    ) {
                        throw e
                    }
                    delegate.open(spec)
                }
            } else {
                if (cachedRedirect != null) inMemoryRedirects.remove(uriKey)
                delegate.open(spec)
            }

            val contentType = delegate.responseHeaders.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value?.firstOrNull()?.trim()?.lowercase().orEmpty()
            if (contentType.startsWith("text/html") || contentType.startsWith("application/json")) {
                inMemoryRedirects.remove(uriKey)
                memoryEntry?.invalidate()
                onCloseCancel?.invoke()
                runCatching { delegate.close() }
                upstreamOpen = false
                throw HttpDataSource.InvalidContentTypeException(contentType, spec)
            }

            upstreamOpen = true
            val resolvedUri = delegate.uri
            if (resolvedUri != null && resolvedUri != originalUri) {
                if (inMemoryRedirects.size >= MAX_REDIRECT_CACHE_ENTRIES) {
                    inMemoryRedirects.clear()
                }
                inMemoryRedirects[uriKey] = CachedRedirect(
                    targetUri = resolvedUri,
                    expiresAtElapsedMs = SystemClock.elapsedRealtime() + REDIRECT_CACHE_TTL_MS
                )
            }

            val cacheKey = activeCacheKey
            if (cacheKey != null) {
                val headers = delegate.responseHeaders
                val knownTotal = resolveTotalLengthFromHeaders(headers, spec.position, openedBytes)
                val existingEntry = memoryEntry
                if (spec.position > 0L &&
                    existingEntry != null &&
                    existingEntry.knownContentLength > 0L &&
                    knownTotal > 0L &&
                    knownTotal != existingEntry.knownContentLength
                ) {
                    val prevTotal = existingEntry.knownContentLength
                    inMemoryRedirects.remove(uriKey)
                    ActiveStreamMemoryCache.remove(cacheKey)
                    memoryEntry = null
                    onCloseCancel?.invoke()
                    runCatching { delegate.close() }
                    upstreamOpen = false
                    throw IOException("Upstream stream length mismatch ($knownTotal vs $prevTotal)")
                }
                val targetEntry = existingEntry ?: ActiveStreamMemoryCache.getOrCreate(cacheKey).also {
                    memoryEntry = it
                }
                if (knownTotal > 0L && targetEntry.knownContentLength <= 0L) {
                    targetEntry.knownContentLength = knownTotal
                }
                if (headers.isNotEmpty() && targetEntry.responseHeaders.isEmpty()) {
                    targetEntry.responseHeaders = headers
                }
            }
            return openedBytes
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (memoryBytesRemaining == 0L) {
                reachedEof = true
                return C.RESULT_END_OF_INPUT
            }

            val entry = memoryEntry
            if (!upstreamOpen && entry != null) {
                val toRead = if (memoryBytesRemaining > 0L) {
                    minOf(length.toLong(), memoryBytesRemaining).toInt()
                } else {
                    length
                }
                val fromMem = entry.readAt(currentReadPosition, buffer, offset, toRead)
                if (fromMem > 0) {
                    currentReadPosition += fromMem
                    if (memoryBytesRemaining > 0L) {
                        memoryBytesRemaining -= fromMem
                    }
                    notifyBytesTransferred(fromMem, isNetwork = false)
                    return fromMem
                }
                if (readingFromMemoryOnly || entry.isComplete) {
                    reachedEof = true
                    return C.RESULT_END_OF_INPUT
                }
                val knownTotal = entry.knownContentLength
                if (knownTotal > 0L && currentReadPosition >= knownTotal) {
                    if (currentReadPosition == entry.prefixLength()) {
                        entry.markCompleteIfValid(expectedDurationUs)
                    }
                    reachedEof = true
                    return C.RESULT_END_OF_INPUT
                }
                // Close out the non-network memory transfer segment cleanly before upstream HTTP opens
                // so BandwidthMeter/TransferListeners never observe overlapping open transfers.
                notifyTransferEndIfNeeded()
                // Prefix exhausted before completion -> seamlessly open upstream at currentReadPosition!
                val baseSpec = activeDataSpec ?: return C.RESULT_END_OF_INPUT
                val continuationSpec = baseSpec.buildUpon()
                    .setPosition(currentReadPosition)
                    .setLength(memoryBytesRemaining)
                    .build()
                openUpstream(continuationSpec)
            }

            val read = delegate.read(buffer, offset, length)
            if (read == C.RESULT_END_OF_INPUT) {
                reachedEof = true
                if (entry != null) {
                    // Mark completed only when sequential prefix covers the entire stream from byte 0.
                    if (currentReadPosition == entry.prefixLength()) {
                        entry.markCompleteIfValid(expectedDurationUs)
                    }
                }
                return C.RESULT_END_OF_INPUT
            }
            if (read > 0 && entry != null) {
                val added = entry.appendAt(currentReadPosition, buffer, offset, read)
                if (added > 0L) {
                    ActiveStreamMemoryCache.recordAddedBytes(added)
                }
            }
            if (read > 0) {
                currentReadPosition += read
                if (memoryBytesRemaining > 0L) {
                    memoryBytesRemaining = (memoryBytesRemaining - read).coerceAtLeast(0L)
                }
            }
            return read
        }

        override fun getUri(): Uri? = requestUri ?: delegate.uri

        override fun getResponseHeaders(): Map<String, List<String>> {
            val entry = memoryEntry
            return if (!upstreamOpen && entry != null && entry.responseHeaders.isNotEmpty()) {
                entry.responseHeaders
            } else {
                delegate.responseHeaders
            }
        }

        override fun close() {
            try {
                notifyTransferEndIfNeeded()
                if (upstreamOpen) {
                    // Cancel in-flight OkHttp call immediately when aborted mid-stream (e.g. seek/skip)
                    // to avoid draining remaining bytes; keep connection reusable when EOF was reached cleanly.
                    if (!reachedEof) {
                        onCloseCancel?.invoke()
                    } else {
                        onCloseCompleted?.invoke()
                    }
                    delegate.close()
                }
            } finally {
                upstreamOpen = false
                readingFromMemoryOnly = false
                activeDataSpec = null
                activeCacheKey = null
                memoryEntry = null
                requestUri = null
                reachedEof = false
            }
        }

        private fun notifyTransferEndIfNeeded() {
            if (!transferStartedNotified) return
            val spec = activeDataSpec
            if (spec != null) {
                for (i in transferListeners.indices) {
                    transferListeners[i].onTransferEnd(this, spec, false)
                }
            }
            transferStartedNotified = false
        }

        private fun notifyTransferStart(dataSpec: DataSpec, isNetwork: Boolean) {
            if (transferListeners.isEmpty()) return
            for (i in transferListeners.indices) {
                transferListeners[i].onTransferInitializing(this, dataSpec, isNetwork)
                transferListeners[i].onTransferStart(this, dataSpec, isNetwork)
            }
            transferStartedNotified = true
        }

        private fun notifyBytesTransferred(bytes: Int, isNetwork: Boolean) {
            val spec = activeDataSpec ?: return
            for (i in transferListeners.indices) {
                transferListeners[i].onBytesTransferred(this, spec, isNetwork, bytes)
            }
        }
    }

    private fun isHttpUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase()
        return scheme == "http" || scheme == "https"
    }

    private fun resolveTotalLengthFromHeaders(
        headers: Map<String, List<String>>,
        requestPosition: Long,
        openedBytes: Long
    ): Long {
        headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull()?.let { cr ->
                val slashIdx = cr.lastIndexOf('/')
                if (slashIdx >= 0 && slashIdx + 1 < cr.length) {
                    val total = cr.substring(slashIdx + 1).trim().toLongOrNull()
                    if (total != null && total > 0L) return total
                }
            }
        if (requestPosition == 0L && openedBytes > 0L) {
            return openedBytes
        }
        return C.LENGTH_UNSET.toLong()
    }

    fun buildDataSourceFactory(
        context: Context,
        streamingHttpClient: OkHttpClient,
        streamCache: SimpleCache? = null
    ): DataSource.Factory {
        // Note: streamCache parameter retained only for source compatibility with legacy callers/tests;
        // HTTP streams bypass SimpleCache/CacheDataSink to avoid 2MB range splits & SQLite lock contention.
        @Suppress("UNUSED_VARIABLE")
        val unusedCache = streamCache
        return buildDataSourceFactoryInternal(context, streamingHttpClient, null, C.TIME_UNSET)
    }

    internal fun buildDataSourceFactoryInternal(
        context: Context,
        streamingHttpClient: OkHttpClient,
        sourceTracker: SourceCallTracker? = null,
        expectedDurationUs: Long = C.TIME_UNSET
    ): DataSource.Factory {
        val upstreamHttpFactory = DataSource.Factory {
            val callFactory = CancelableCallFactory(streamingHttpClient, sourceTracker)
            val okDataSource = OkHttpDataSource.Factory(callFactory)
                .setUserAgent(EVI_USER_AGENT)
                .createDataSource()
            StableUriDataSource(
                delegate = okDataSource,
                onCloseCancel = { callFactory.cancelActive() },
                onCloseCompleted = { callFactory.releaseCompleted() },
                expectedDurationUs = expectedDurationUs,
                enableMemoryCache = true
            )
        }

        // DefaultDataSource routes file:// offline downloads directly to FileDataSource
        // and http(s):// streams directly to lock-free StableUriDataSource.
        return DefaultDataSource.Factory(context, upstreamHttpFactory)
    }

    /**
     * Wraps [SeekMap.Unseekable] emitted by containers without an upstream seek index (e.g. fMP4
     * without `sidx`, chunked ADTS AAC, chunked FLAC/Ogg, WebM without Cues) so `MediaController`
     * keeps `COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM` available and `ProgressiveMediaPeriod.seekToUs`
     * never clamps in-buffer / RAM-cached seeks back to `0:00`.
     */
    private class SeekableFallbackSeekMap(
        private val delegate: SeekMap,
        private val fallbackDurationUs: Long
    ) : SeekMap {
        override fun isSeekable(): Boolean = true

        override fun getDurationUs(): Long {
            val reported = delegate.durationUs
            return if (reported != C.TIME_UNSET && reported > 0L) reported else fallbackDurationUs
        }

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            return SeekMap.SeekPoints(SeekPoint.START)
        }
    }

    private class SeekabilityEnsuringExtractorOutput(
        private val delegate: ExtractorOutput,
        private val expectedDurationUs: Long
    ) : ExtractorOutput by delegate {
        override fun seekMap(seekMap: SeekMap) {
            val exposedMap = if (!seekMap.isSeekable) {
                SeekableFallbackSeekMap(seekMap, expectedDurationUs)
            } else {
                seekMap
            }
            delegate.seekMap(exposedMap)
        }
    }

    private class SeekabilityEnsuringExtractor(
        private val delegate: Extractor,
        private val expectedDurationUs: Long
    ) : Extractor {
        override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

        override fun getSniffFailureDetails() = delegate.sniffFailureDetails

        override fun init(output: ExtractorOutput) {
            delegate.init(SeekabilityEnsuringExtractorOutput(output, expectedDurationUs))
        }

        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            return delegate.read(input, seekPosition)
        }

        override fun seek(position: Long, timeUs: Long) {
            delegate.seek(position, timeUs)
        }

        override fun release() {
            delegate.release()
        }

        override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
    }

    private class SeekabilityEnsuringExtractorsFactory(
        private val delegate: ExtractorsFactory,
        private val expectedDurationUs: Long = C.TIME_UNSET
    ) : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> {
            return wrapAll(delegate.createExtractors())
        }

        override fun createExtractors(
            uri: Uri,
            responseHeaders: Map<String, List<String>>
        ): Array<Extractor> {
            return wrapAll(delegate.createExtractors(uri, responseHeaders))
        }

        private fun wrapAll(extractors: Array<Extractor>): Array<Extractor> {
            return Array(extractors.size) { i ->
                SeekabilityEnsuringExtractor(extractors[i], expectedDurationUs)
            }
        }
    }

    fun buildExtractorsFactory(expectedDurationUs: Long = C.TIME_UNSET): ExtractorsFactory {
        val base = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        return SeekabilityEnsuringExtractorsFactory(base, expectedDurationUs)
    }

    fun buildMediaSourceFactory(
        context: Context,
        streamingHttpClient: OkHttpClient,
        streamCache: SimpleCache? = null
    ): MediaSource.Factory {
        return DurationGuardedMediaSourceFactory(
            context = context.applicationContext,
            streamingHttpClient = streamingHttpClient,
            streamCache = streamCache
        )
    }

    internal fun computeSafeDurationUs(
        reportedDurationUs: Long,
        expectedDurationUs: Long,
        bestObservedDurationUs: Long
    ): Long {
        val anchorUs = when {
            expectedDurationUs > 0L && bestObservedDurationUs > 0L -> {
                if (expectedDurationUs >= MIN_GUARD_THRESHOLD_US &&
                    bestObservedDurationUs > (expectedDurationUs * MAX_VALID_DURATION_RATIO).toLong()
                ) {
                    expectedDurationUs
                } else {
                    maxOf(bestObservedDurationUs, expectedDurationUs)
                }
            }
            bestObservedDurationUs > 0L -> bestObservedDurationUs
            expectedDurationUs > 0L -> expectedDurationUs
            else -> C.TIME_UNSET
        }

        if (reportedDurationUs == C.TIME_UNSET || reportedDurationUs <= 0L) {
            return anchorUs
        }

        if (expectedDurationUs >= MIN_GUARD_THRESHOLD_US) {
            val minAcceptable = (expectedDurationUs * MIN_VALID_DURATION_RATIO).toLong()
            val maxAcceptable = (expectedDurationUs * MAX_VALID_DURATION_RATIO).toLong()
            if (reportedDurationUs < minAcceptable || reportedDurationUs > maxAcceptable) {
                return anchorUs
            }
        }

        if (bestObservedDurationUs >= MIN_GUARD_THRESHOLD_US &&
            reportedDurationUs < (bestObservedDurationUs * MIN_VALID_DURATION_RATIO).toLong()
        ) {
            return bestObservedDurationUs
        }

        return reportedDurationUs
    }

    internal fun resolveEffectiveDurationMs(
        playerDurationMs: Long,
        metadataDurationMs: Long,
        previousDurationMs: Long
    ): Long {
        val safeMeta = metadataDurationMs.coerceAtLeast(0L)
        val safePrev = previousDurationMs.coerceAtLeast(0L)
        val anchor = if (safeMeta >= 15_000L && safePrev > (safeMeta * MAX_VALID_DURATION_RATIO).toLong()) {
            safeMeta
        } else {
            maxOf(safeMeta, safePrev)
        }

        if (playerDurationMs <= 0L || playerDurationMs == C.TIME_UNSET) {
            return anchor
        }

        if (safeMeta >= 15_000L) {
            val minAcceptable = (safeMeta * MIN_VALID_DURATION_RATIO).toLong()
            val maxAcceptable = (safeMeta * MAX_VALID_DURATION_RATIO).toLong()
            if (playerDurationMs < minAcceptable || playerDurationMs > maxAcceptable) {
                return anchor
            }
        }

        if (safePrev >= 15_000L && playerDurationMs < (safePrev * MIN_VALID_DURATION_RATIO).toLong()) {
            return safePrev
        }

        return playerDurationMs
    }

    class DurationGuardedMediaSourceFactory(
        private val context: Context,
        private val streamingHttpClient: OkHttpClient,
        private val streamCache: SimpleCache? = null
    ) : MediaSource.Factory {

        private var drmSessionManagerProvider: DrmSessionManagerProvider? = null
        private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null
        private val supportedTypesDelegate by lazy {
            DefaultMediaSourceFactory(context).supportedTypes
        }

        override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory {
            this.drmSessionManagerProvider = drmSessionManagerProvider
            return this
        }

        override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory {
            this.loadErrorHandlingPolicy = loadErrorHandlingPolicy
            return this
        }

        override fun getSupportedTypes(): IntArray = supportedTypesDelegate

        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val expectedDurationUs = mediaItem.mediaMetadata.durationMs
                ?.takeIf { it > 0L }
                ?.times(1000L)
                ?: C.TIME_UNSET
            val expectedIsLive = mediaItem.liveConfiguration != MediaItem.LiveConfiguration.UNSET
            val sourceTracker = SourceCallTracker()
            val perSourceFactory = DefaultMediaSourceFactory(
                buildDataSourceFactoryInternal(
                    context = context,
                    streamingHttpClient = streamingHttpClient,
                    sourceTracker = sourceTracker,
                    expectedDurationUs = expectedDurationUs
                ),
                buildExtractorsFactory(expectedDurationUs)
            ).apply {
                drmSessionManagerProvider?.let { setDrmSessionManagerProvider(it) }
                loadErrorHandlingPolicy?.let { setLoadErrorHandlingPolicy(it) }
            }
            return DurationGuardedMediaSource(
                delegate = perSourceFactory.createMediaSource(mediaItem),
                expectedDurationUs = expectedDurationUs,
                expectedIsLive = expectedIsLive,
                sourceTracker = sourceTracker
            )
        }
    }

    private class CancelAwareMediaPeriod(
        val delegate: MediaPeriod,
        private val sourceTracker: SourceCallTracker
    ) : MediaPeriod {
        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            delegate.prepare(object : MediaPeriod.Callback {
                override fun onPrepared(mediaPeriod: MediaPeriod) {
                    callback.onPrepared(this@CancelAwareMediaPeriod)
                }

                override fun onContinueLoadingRequested(source: MediaPeriod) {
                    callback.onContinueLoadingRequested(this@CancelAwareMediaPeriod)
                }
            }, positionUs)
        }

        override fun maybeThrowPrepareError() = delegate.maybeThrowPrepareError()

        override fun getTrackGroups(): TrackGroupArray = delegate.getTrackGroups()

        override fun selectTracks(
            selections: Array<out ExoTrackSelection?>,
            mayRetainStreamFlags: BooleanArray,
            streams: Array<out SampleStream?>,
            streamResetFlags: BooleanArray,
            positionUs: Long
        ): Long = delegate.selectTracks(selections, mayRetainStreamFlags, streams, streamResetFlags, positionUs)

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) =
            delegate.discardBuffer(positionUs, toKeyframe)

        override fun readDiscontinuity(): Long = delegate.readDiscontinuity()

        override fun seekToUs(positionUs: Long): Long {
            val prevBuffered = delegate.bufferedPositionUs
            val actual = delegate.seekToUs(positionUs)
            val afterBuffered = delegate.bufferedPositionUs
            // Out-of-buffer seeks reset SampleQueues and cancel the loader; cancel any blocked OkHttp
            // socket immediately so the new seek load doesn't wait behind stale downloads or skipBytes.
            if (actual != C.TIME_UNSET && (actual > prevBuffered || afterBuffered < prevBuffered - 2_000_000L)) {
                sourceTracker.cancelAll()
            }
            return actual
        }

        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long =
            delegate.getAdjustedSeekPositionUs(positionUs, seekParameters)

        override fun getBufferedPositionUs(): Long = delegate.bufferedPositionUs

        override fun getNextLoadPositionUs(): Long = delegate.getNextLoadPositionUs()

        override fun continueLoading(loadingInfo: LoadingInfo): Boolean = delegate.continueLoading(loadingInfo)

        override fun isLoading(): Boolean = delegate.isLoading()

        override fun reevaluateBuffer(positionUs: Long) = delegate.reevaluateBuffer(positionUs)
    }

    private class DurationGuardedMediaSource(
        delegate: MediaSource,
        private val expectedDurationUs: Long,
        private val expectedIsLive: Boolean,
        private val sourceTracker: SourceCallTracker
    ) : WrappingMediaSource(delegate) {

        @Volatile
        private var bestObservedDurationUs: Long = C.TIME_UNSET
        private val activePeriodCount = AtomicInteger(0)

        override fun createPeriod(
            id: MediaSource.MediaPeriodId,
            allocator: Allocator,
            startPositionUs: Long
        ): MediaPeriod {
            activePeriodCount.incrementAndGet()
            return CancelAwareMediaPeriod(super.createPeriod(id, allocator, startPositionUs), sourceTracker)
        }

        override fun releasePeriod(mediaPeriod: MediaPeriod) {
            val inner = (mediaPeriod as? CancelAwareMediaPeriod)?.delegate ?: mediaPeriod
            super.releasePeriod(inner)
            // When skipping to another song, activePeriodCount drops to 0 -> abort stale sockets now.
            // During REPEAT_MODE_ONE rollover (Period 0 -> Period 1), Period 1 remains active (> 0).
            if (activePeriodCount.decrementAndGet() <= 0) {
                activePeriodCount.set(0)
                sourceTracker.cancelAll()
            }
        }

        override fun releaseSourceInternal() {
            sourceTracker.cancelAll()
            super.releaseSourceInternal()
        }

        override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
            if (newTimeline.isEmpty) {
                super.onChildSourceInfoRefreshed(newTimeline)
                return
            }
            val window = newTimeline.getWindow(0, Timeline.Window())
            val reportedUs = window.durationUs
            val safeDurationUs = computeSafeDurationUs(reportedUs, expectedDurationUs, bestObservedDurationUs)

            val withinExpectedBounds = expectedDurationUs < MIN_GUARD_THRESHOLD_US || (
                reportedUs >= (expectedDurationUs * MIN_VALID_DURATION_RATIO).toLong() &&
                    reportedUs <= (expectedDurationUs * MAX_VALID_DURATION_RATIO).toLong()
                )
            if (reportedUs != C.TIME_UNSET && reportedUs > 0L && withinExpectedBounds &&
                (bestObservedDurationUs == C.TIME_UNSET || reportedUs >= (bestObservedDurationUs * MIN_VALID_DURATION_RATIO).toLong())
            ) {
                bestObservedDurationUs = maxOf(bestObservedDurationUs.coerceAtLeast(0L), reportedUs)
            }

            // ProgressiveMediaPeriod sets isLive=true whenever HTTP uses Transfer-Encoding: chunked
            // (unknown Content-Length) before EOF. If metadata shows a finite track (!expectedIsLive),
            // clear the spurious live state and enforce safeDurationUs so seekbar & looping stay stable.
            val timelineToEmit = if (!expectedIsLive && !window.isPlaceholder &&
                safeDurationUs != C.TIME_UNSET &&
                (safeDurationUs != reportedUs || window.isLive || window.isDynamic)
            ) {
                DurationOverrideTimeline(newTimeline, safeDurationUs)
            } else {
                newTimeline
            }
            super.onChildSourceInfoRefreshed(timelineToEmit)
        }
    }

    private class DurationOverrideTimeline(
        timeline: Timeline,
        private val safeDurationUs: Long
    ) : ForwardingTimeline(timeline) {

        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window {
            super.getWindow(windowIndex, window, defaultPositionProjectionUs)
            if (windowIndex == 0) {
                window.durationUs = safeDurationUs
                window.isDynamic = false
                window.liveConfiguration = null
            }
            return window
        }

        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
            super.getPeriod(periodIndex, period, setIds)
            if (periodIndex == 0 && (period.durationUs == C.TIME_UNSET || period.durationUs != safeDurationUs)) {
                period.durationUs = safeDurationUs
            }
            return period
        }
    }
}
