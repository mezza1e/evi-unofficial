package wtf.evi.mobile.data.store

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.Player
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.player.PlaybackUiState

@Serializable
data class SavedPlaybackState(
    val queue: List<Song> = emptyList(),
    val currentIndex: Int = -1,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val updatedAtMs: Long = 0L
)

class PlaybackStateStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        encodeDefaults = true
    }

    private var lastPersistedSignature: String? = null
    private var lastPersistedPositionMs: Long = Long.MIN_VALUE

    @Synchronized
    fun load(): SavedPlaybackState? {
        val raw = prefs.getString(KEY_PLAYBACK_STATE, null) ?: return null
        val decoded = runCatching { json.decodeFromString<SavedPlaybackState>(raw) }.getOrNull()
            ?: return null
        val normalized = normalizeForStorage(decoded) ?: return null
        updateTrackingCache(normalized)
        return normalized
    }

    fun toInitialUiState(): PlaybackUiState {
        val saved = load() ?: return PlaybackUiState()
        val currentSong = saved.queue.getOrNull(saved.currentIndex) ?: return PlaybackUiState()
        val effectiveDuration = maxOf(saved.durationMs, currentSong.durationMs).coerceAtLeast(0L)
        return PlaybackUiState(
            currentSong = currentSong,
            queue = saved.queue,
            currentIndex = saved.currentIndex,
            isPlaying = false,
            isBuffering = false,
            positionMs = saved.positionMs,
            durationMs = effectiveDuration,
            bufferedMs = 0L,
            shuffleEnabled = saved.shuffleEnabled,
            repeatMode = saved.repeatMode
        )
    }

    @Synchronized
    fun save(
        state: SavedPlaybackState,
        forceSave: Boolean = false,
        forceCommit: Boolean = false
    ) {
        val normalized = normalizeForStorage(state)
        if (normalized == null) {
            clear(forceCommit = forceCommit)
            return
        }

        val signature = buildSignature(normalized)
        val posDelta = kotlin.math.abs(normalized.positionMs - lastPersistedPositionMs)
        if (!forceSave && !forceCommit && signature == lastPersistedSignature && posDelta < POSITION_SAVE_THRESHOLD_MS) {
            return
        }

        lastPersistedSignature = signature
        lastPersistedPositionMs = normalized.positionMs
        val encoded = json.encodeToString(normalized)
        val editor = prefs.edit().putString(KEY_PLAYBACK_STATE, encoded)
        if (forceCommit) {
            editor.commit()
        } else {
            editor.apply()
        }
    }

    @Synchronized
    fun clear(forceCommit: Boolean = false) {
        lastPersistedSignature = null
        lastPersistedPositionMs = Long.MIN_VALUE
        val editor = prefs.edit().remove(KEY_PLAYBACK_STATE)
        if (forceCommit) {
            editor.commit()
        } else {
            editor.apply()
        }
    }

    private fun updateTrackingCache(state: SavedPlaybackState) {
        lastPersistedSignature = buildSignature(state)
        lastPersistedPositionMs = state.positionMs
    }

    private fun buildSignature(state: SavedPlaybackState): String {
        val ids = state.queue.joinToString(",") { it.id }
        return "${state.currentIndex}|${state.shuffleEnabled}|${state.repeatMode}|${state.durationMs}|$ids"
    }

    companion object {
        private const val PREFS_NAME = "evi_playback_state_prefs"
        private const val KEY_PLAYBACK_STATE = "last_playback_state_json"
        private const val POSITION_SAVE_THRESHOLD_MS = 1_500L
        const val MAX_PERSISTED_QUEUE_SIZE = 200

        /**
         * Validates and compacts a [SavedPlaybackState] for storage and cold-start restoration.
         * Keeps a centered window around `currentIndex` if the queue exceeds [maxQueueSize].
         */
        fun normalizeForStorage(
            state: SavedPlaybackState,
            maxQueueSize: Int = MAX_PERSISTED_QUEUE_SIZE
        ): SavedPlaybackState? {
            if (state.queue.isEmpty() || state.currentIndex !in state.queue.indices) return null

            var mappedIndex = -1
            val cleaned = ArrayList<Song>(state.queue.size)
            state.queue.forEachIndexed { idx, song ->
                if (song.id.isNotBlank()) {
                    if (idx == state.currentIndex) {
                        mappedIndex = cleaned.size
                    }
                    cleaned.add(song)
                }
            }
            if (cleaned.isEmpty() || mappedIndex !in cleaned.indices) return null

            val safeCap = maxQueueSize.coerceAtLeast(1)
            val (finalQueue, finalIndex) = if (cleaned.size > safeCap) {
                val windowStart = (mappedIndex - safeCap / 2)
                    .coerceIn(0, cleaned.size - safeCap)
                cleaned.subList(windowStart, windowStart + safeCap).toList() to (mappedIndex - windowStart)
            } else {
                cleaned to mappedIndex
            }

            val currentSong = finalQueue[finalIndex]
            val safeDuration = maxOf(state.durationMs.coerceAtLeast(0L), currentSong.durationMs)
            val rawPos = state.positionMs.coerceAtLeast(0L)
            val safePosition = if (safeDuration > 0L) rawPos.coerceAtMost(safeDuration) else rawPos
            val safeRepeat = when (state.repeatMode) {
                Player.REPEAT_MODE_OFF,
                Player.REPEAT_MODE_ONE,
                Player.REPEAT_MODE_ALL -> state.repeatMode
                else -> Player.REPEAT_MODE_OFF
            }

            return SavedPlaybackState(
                queue = finalQueue,
                currentIndex = finalIndex,
                positionMs = safePosition,
                durationMs = safeDuration,
                shuffleEnabled = state.shuffleEnabled,
                repeatMode = safeRepeat,
                updatedAtMs = state.updatedAtMs.coerceAtLeast(0L)
            )
        }
    }
}
