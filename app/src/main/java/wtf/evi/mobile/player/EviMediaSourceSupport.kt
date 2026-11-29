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
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import wtf.evi.mobile.data.model.EVI_USER_AGENT
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared Media3 data-source, extractor, and duration-guard helpers used by [EviPlaybackService]
 * and integration tests.
 *
 * Key guarantees:
 * 1. [CacheDataSource] does NOT set `FLAG_IGNORE_CACHE_FOR_UNSET_LENGTH_REQUESTS`, because
 *    `ProgressiveMediaPeriod` always opens requests with `DataSpec.length == C.LENGTH_UNSET`.
 *    Omitting that flag ensures progressive audio streams cache to [SimpleCache] and subsequent
 *    `REPEAT_MODE_ONE` loops read from disk instead of reopening upstream HTTP streams.
 * 2. [StableUriDataSource] wraps a cancelable [OkHttpDataSource]:
 *    - `getUri()` always returns the original request URI so expiring CDN 302 targets are never
 *      persisted into `SimpleCache`'s `exo_redir` metadata on disk.
 *    - An in-memory short-TTL redirect cache reuses resolved CDN targets across rapid seeks within
 *      the same playback session (avoiding redundant Next.js `/api/stream` redirects on every scrub),
 *      automatically falling back to the original URI if a cached redirect fails.
 *    - Closing or re-opening immediately cancels any in-flight OkHttp [Call], preventing zombie
 *      downloads from stalling subsequent seeks or track skips.
 * 3. [DefaultExtractorsFactory] uses `setConstantBitrateSeekingEnabled(true)` combined with
 *    `Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING` (without `setConstantBitrateSeekingAlwaysEnabled`):
 *    - Ranged/cached/offline CBR & Xing MP3s seek instantaneously via byte range / TOC.
 *    - Chunked streams (unknown `Content-Length`) use `IndexSeeker` so backward/forward seeks do
 *      not hang in `OkHttpDataSource.skipFully()` downloading megabytes on non-range responses, and
 *      toggling `REPEAT_MODE_ONE` never clamps `seekToCurrentPosition` back to `0:00`.
 * 4. [DurationGuardedMediaSource] protects timeline duration in BOTH directions (blocking truncated
 *    ~10s durations from premature EOF / secondary periods AND inflated >1.35x VBR CBR estimates)
 *    and clears spurious `isLive` flags on finite chunked tracks.
 */
@OptIn(UnstableApi::class)
object EviMediaSourceSupport {

    internal const val MIN_GUARD_THRESHOLD_US = 15_000_000L // 15s
    internal const val MIN_VALID_DURATION_RATIO = 0.70
    internal const val MAX_VALID_DURATION_RATIO = 1.35
    private const val REDIRECT_CACHE_TTL_MS = 90_000L
    private const val MAX_REDIRECT_CACHE_ENTRIES = 64

    private data class CachedRedirect(
        val targetUri: Uri,
        val expiresAtElapsedMs: Long
    )

    private val inMemoryRedirects = ConcurrentHashMap<String, CachedRedirect>()

    internal fun clearRedirectCache() {
        inMemoryRedirects.clear()
    }

    private class CancelableCallFactory(
        private val delegate: Call.Factory
    ) : Call.Factory {
        private val activeCall = AtomicReference<Call?>(null)

        override fun newCall(request: Request): Call {
            val call = delegate.newCall(request)
            activeCall.getAndSet(call)?.cancel()
            return call
        }

        fun cancelActive() {
            activeCall.getAndSet(null)?.cancel()
        }
    }

    /**
     * Wraps an [OkHttpDataSource] with immediate call cancellation, in-memory short-TTL 302
     * redirect reuse for fast seeking, and stable [getUri] reporting so [CacheDataSource] never
     * persists expiring redirect URLs (`exo_redir`) into `SimpleCache`.
     */
    class StableUriDataSource(
        private val delegate: DataSource,
        private val onCloseCancel: (() -> Unit)? = null
    ) : DataSource {
        private var requestUri: Uri? = null
        private var reachedEof: Boolean = false

        override fun addTransferListener(transferListener: TransferListener) {
            delegate.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val originalUri = dataSpec.uri
            requestUri = originalUri
            reachedEof = false
            val key = originalUri.toString()

            val cached = inMemoryRedirects[key]
            val now = SystemClock.elapsedRealtime()
            if (cached != null) {
                if (now < cached.expiresAtElapsedMs) {
                    val redirectedSpec = dataSpec.buildUpon().setUri(cached.targetUri).build()
                    try {
                        return delegate.open(redirectedSpec)
                    } catch (e: IOException) {
                        inMemoryRedirects.remove(key)
                        onCloseCancel?.invoke()
                        runCatching { delegate.close() }
                        // Propagate cancellations and 416 range errors immediately; retry original URI on expired CDN URLs
                        if (e is java.io.InterruptedIOException ||
                            Thread.currentThread().isInterrupted ||
                            (e is HttpDataSource.InvalidResponseCodeException && e.responseCode == 416)
                        ) {
                            throw e
                        }
                    }
                } else {
                    inMemoryRedirects.remove(key)
                }
            }

            val bytes = delegate.open(dataSpec)
            val resolvedUri = delegate.uri
            if (resolvedUri != null && resolvedUri != originalUri) {
                if (inMemoryRedirects.size >= MAX_REDIRECT_CACHE_ENTRIES) {
                    inMemoryRedirects.clear()
                }
                inMemoryRedirects[key] = CachedRedirect(
                    targetUri = resolvedUri,
                    expiresAtElapsedMs = SystemClock.elapsedRealtime() + REDIRECT_CACHE_TTL_MS
                )
            }
            return bytes
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = delegate.read(buffer, offset, length)
            if (read == C.RESULT_END_OF_INPUT) {
                reachedEof = true
            }
            return read
        }

        override fun getUri(): Uri? = requestUri ?: delegate.uri

        override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

        override fun close() {
            try {
                // Cancel in-flight OkHttp call immediately when aborted mid-stream (e.g. seek/skip)
                // to avoid draining remaining bytes; keep connection reusable when EOF was reached cleanly.
                if (!reachedEof) {
                    onCloseCancel?.invoke()
                }
                delegate.close()
            } finally {
                requestUri = null
                reachedEof = false
            }
        }
    }

    fun buildDataSourceFactory(
        context: Context,
        streamingHttpClient: OkHttpClient,
        streamCache: SimpleCache
    ): DataSource.Factory {
        val upstreamHttpFactory = DataSource.Factory {
            val callFactory = CancelableCallFactory(streamingHttpClient)
            val okDataSource = OkHttpDataSource.Factory(callFactory)
                .setUserAgent(EVI_USER_AGENT)
                .createDataSource()
            StableUriDataSource(okDataSource) { callFactory.cancelActive() }
        }

        val cacheWriteSinkFactory = CacheDataSink.Factory()
            .setCache(streamCache)
            .setFragmentSize(2L * 1024L * 1024L)

        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(streamCache)
            .setUpstreamDataSourceFactory(upstreamHttpFactory)
            .setCacheWriteDataSinkFactory(cacheWriteSinkFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        // Outer DefaultDataSource routes file:// offline downloads directly to FileDataSource
        // and http(s):// streams to CacheDataSource.
        return DefaultDataSource.Factory(context, cacheDataSourceFactory)
    }

    fun buildExtractorsFactory(): DefaultExtractorsFactory {
        return DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
    }

    fun buildMediaSourceFactory(
        context: Context,
        streamingHttpClient: OkHttpClient,
        streamCache: SimpleCache
    ): MediaSource.Factory {
        val delegate = DefaultMediaSourceFactory(
            buildDataSourceFactory(context, streamingHttpClient, streamCache),
            buildExtractorsFactory()
        )
        return DurationGuardedMediaSourceFactory(delegate)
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
        private val delegate: MediaSource.Factory
    ) : MediaSource.Factory {

        override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory {
            delegate.setDrmSessionManagerProvider(drmSessionManagerProvider)
            return this
        }

        override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory {
            delegate.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            return this
        }

        override fun getSupportedTypes(): IntArray = delegate.supportedTypes

        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val expectedDurationUs = mediaItem.mediaMetadata.durationMs
                ?.takeIf { it > 0L }
                ?.times(1000L)
                ?: C.TIME_UNSET
            val expectedIsLive = mediaItem.liveConfiguration != MediaItem.LiveConfiguration.UNSET
            return DurationGuardedMediaSource(
                delegate = delegate.createMediaSource(mediaItem),
                expectedDurationUs = expectedDurationUs,
                expectedIsLive = expectedIsLive
            )
        }
    }

    private class DurationGuardedMediaSource(
        delegate: MediaSource,
        private val expectedDurationUs: Long,
        private val expectedIsLive: Boolean
    ) : WrappingMediaSource(delegate) {

        @Volatile
        private var bestObservedDurationUs: Long = C.TIME_UNSET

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
