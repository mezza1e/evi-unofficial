package wtf.evi.mobile.data.store

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import wtf.evi.mobile.data.model.AccentColor
import wtf.evi.mobile.data.model.AppSettings
import wtf.evi.mobile.data.model.AppTheme
import wtf.evi.mobile.data.model.AudioQuality
import wtf.evi.mobile.data.model.EqPreset

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("evi_settings_prefs", Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    @Volatile
    var onSettingsUpdated: ((AppSettings) -> Unit)? = null

    private fun load(): AppSettings {
        val raw = prefs.getString(KEY_SETTINGS, null) ?: return AppSettings()
        return runCatching { json.decodeFromString<AppSettings>(raw) }.getOrDefault(AppSettings())
    }

    private fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        onSettingsUpdated?.invoke(next)
        _settings.value = next
        prefs.edit().putString(KEY_SETTINGS, json.encodeToString(next)).apply()
    }

    fun setTheme(theme: AppTheme) = update { it.copy(theme = theme) }
    fun setAccent(accent: AccentColor) = update { it.copy(accent = accent) }
    fun setAudioQuality(quality: AudioQuality) = update { it.copy(audioQuality = quality) }
    fun setAutoplayRadio(enabled: Boolean) = update { it.copy(autoplayRadio = enabled) }
    fun setShowRepeatPlaysInRecent(enabled: Boolean) = update { it.copy(showRepeatPlaysInRecent = enabled) }

    fun setEqEnabled(enabled: Boolean) = update { it.copy(eqEnabled = enabled) }

    fun setEqPreset(preset: EqPreset) = update { cur ->
        if (preset == EqPreset.CUSTOM) {
            cur.copy(eqEnabled = true, eqPreset = preset)
        } else {
            cur.copy(eqEnabled = true, eqPreset = preset, customEqBands = preset.bandWeights)
        }
    }

    fun setEqBand(bandIndex: Int, weight: Float) {
        if (bandIndex !in 0 until 5) return
        val clamped = weight.coerceIn(-1f, 1f)
        update { cur ->
            val base = if (cur.eqPreset == EqPreset.CUSTOM) cur.customEqBands else cur.eqPreset.bandWeights
            val nextBands = List(5) { idx ->
                if (idx == bandIndex) clamped else base.getOrElse(idx) { 0f }.coerceIn(-1f, 1f)
            }
            cur.copy(eqEnabled = true, eqPreset = EqPreset.CUSTOM, customEqBands = nextBands)
        }
    }

    fun setBassBoostStrength(strength: Float) = update {
        it.copy(eqEnabled = true, bassBoostStrength = strength.coerceIn(0f, 1f))
    }

    fun setVirtualizerStrength(strength: Float) = update {
        it.copy(eqEnabled = true, virtualizerStrength = strength.coerceIn(0f, 1f))
    }

    fun resetEqualizer() = update {
        it.copy(
            eqPreset = EqPreset.FLAT,
            customEqBands = EqPreset.FLAT.bandWeights,
            bassBoostStrength = 0f,
            virtualizerStrength = 0f
        )
    }

    fun addRecentSearch(query: String) {
        val q = query.trim()
        if (q.isBlank()) return
        update { cur ->
            val updated = (listOf(q) + cur.recentSearches.filterNot { it.equals(q, ignoreCase = true) }).take(10)
            cur.copy(recentSearches = updated)
        }
    }

    fun clearRecentSearches() = update { it.copy(recentSearches = emptyList()) }

    companion object {
        private const val KEY_SETTINGS = "settings_json"
    }
}
