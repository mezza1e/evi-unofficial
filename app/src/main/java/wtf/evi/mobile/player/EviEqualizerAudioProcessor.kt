package wtf.evi.mobile.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import wtf.evi.mobile.data.model.AppSettings
import wtf.evi.mobile.data.model.EqPreset
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure software PCM equalizer, low-shelf bass boost, and stereo width AudioProcessor.
 *
 * Runs directly on decoded PCM frames inside Media3's [DefaultAudioSink] rather than attaching
 * platform [android.media.audiofx.Equalizer] / [AudioEffect] HAL hooks to audioSessionId, so rapid
 * skips, seeks, codec switches, and player rebuilds cannot mute or corrupt AudioTrack output.
 */
@OptIn(UnstableApi::class)
class EviEqualizerAudioProcessor : BaseAudioProcessor() {

    data class EqualizerParams(
        val enabled: Boolean = false,
        val bandGainsDb: FloatArray = FloatArray(BAND_COUNT),
        val bassBoostStrength: Float = 0f,
        val virtualizerStrength: Float = 0f
    ) {
        val isUnityBypass: Boolean
            get() = !enabled || (
                bandGainsDb.all { abs(it) < 0.05f } &&
                    bassBoostStrength < 0.01f &&
                    virtualizerStrength < 0.01f
                )

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is EqualizerParams) return false
            return enabled == other.enabled &&
                bandGainsDb.contentEquals(other.bandGainsDb) &&
                bassBoostStrength == other.bassBoostStrength &&
                virtualizerStrength == other.virtualizerStrength
        }

        override fun hashCode(): Int {
            var res = enabled.hashCode()
            res = 31 * res + bandGainsDb.contentHashCode()
            res = 31 * res + bassBoostStrength.hashCode()
            res = 31 * res + virtualizerStrength.hashCode()
            return res
        }
    }

    internal data class BiquadCoeffs(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double
    ) {
        companion object {
            val IDENTITY = BiquadCoeffs(1.0, 0.0, 0.0, 0.0, 0.0)
        }
    }

    private class BiquadState {
        var z1: Double = 0.0
        var z2: Double = 0.0

        fun reset() {
            z1 = 0.0
            z2 = 0.0
        }

        fun process(x: Double, c: BiquadCoeffs): Double {
            val y = c.b0 * x + z1
            val nz1 = c.b1 * x - c.a1 * y + z2
            val nz2 = c.b2 * x - c.a2 * y
            z1 = if (abs(nz1) < 1e-18) 0.0 else nz1
            z2 = if (abs(nz2) < 1e-18) 0.0 else nz2
            return y
        }
    }

    private val targetParams = AtomicReference(EqualizerParams())
    private var appliedParams: EqualizerParams = EqualizerParams()

    // Biquad stages: 0..4 are peaking EQ bands, stage 5 is low-shelf bass boost
    private val stageCoeffs = Array(TOTAL_STAGES) { BiquadCoeffs.IDENTITY }
    private var channelStates: Array<Array<BiquadState>> = emptyArray()

    fun updateSettings(settings: AppSettings) {
        val weights = if (settings.eqPreset == EqPreset.CUSTOM) {
            settings.customEqBands
        } else {
            settings.eqPreset.bandWeights
        }
        val gainsDb = FloatArray(BAND_COUNT) { idx ->
            weights.getOrElse(idx) { 0f }.coerceIn(-1f, 1f) * MAX_BAND_DB
        }
        targetParams.set(
            EqualizerParams(
                enabled = settings.eqEnabled,
                bandGainsDb = gainsDb,
                bassBoostStrength = settings.bassBoostStrength.coerceIn(0f, 1f),
                virtualizerStrength = settings.virtualizerStrength.coerceIn(0f, 1f)
            )
        )
    }

    fun currentParams(): EqualizerParams = targetParams.get()

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) {
            return AudioFormat.NOT_SET
        }
        if (inputAudioFormat.channelCount <= 0 || inputAudioFormat.sampleRate <= 0) {
            return AudioFormat.NOT_SET
        }
        return inputAudioFormat
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onFlush() {
        ensureFilterStateLayout(inputAudioFormat.channelCount)
        resetFilterStates()
        recomputeCoeffs(targetParams.get(), force = true)
    }

    override fun onReset() {
        channelStates = emptyArray()
        for (i in stageCoeffs.indices) {
            stageCoeffs[i] = BiquadCoeffs.IDENTITY
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val params = targetParams.get()
        if (params != appliedParams || channelStates.size != inputAudioFormat.channelCount) {
            ensureFilterStateLayout(inputAudioFormat.channelCount)
            recomputeCoeffs(params, force = false)
        }

        val out = replaceOutputBuffer(remaining)
        if (params.isUnityBypass) {
            out.put(inputBuffer)
            out.flip()
            return
        }

        val orderInput = inputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        out.order(ByteOrder.LITTLE_ENDIAN)
        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        val encoding = inputAudioFormat.encoding
        val applyStereoWidth = channels == 2 && params.virtualizerStrength >= 0.01f
        val widthGain = 1.0 + 0.55 * params.virtualizerStrength.toDouble()

        if (encoding == C.ENCODING_PCM_16BIT) {
            val frameCount = remaining / (2 * channels)
            if (applyStereoWidth) {
                for (f in 0 until frameCount) {
                    val lIn = orderInput.getShort().toDouble() / 32768.0
                    val rIn = orderInput.getShort().toDouble() / 32768.0
                    var l = processChannelStages(lIn, 0)
                    var r = processChannelStages(rIn, 1)
                    val mid = 0.5 * (l + r)
                    val side = 0.5 * (l - r) * widthGain
                    l = softLimit(mid + side)
                    r = softLimit(mid - side)
                    out.putShort((l * 32767.0).toInt().coerceIn(-32768, 32767).toShort())
                    out.putShort((r * 32767.0).toInt().coerceIn(-32768, 32767).toShort())
                }
            } else {
                for (f in 0 until frameCount) {
                    for (ch in 0 until channels) {
                        val s = orderInput.getShort().toDouble() / 32768.0
                        val processed = softLimit(processChannelStages(s, ch))
                        out.putShort((processed * 32767.0).toInt().coerceIn(-32768, 32767).toShort())
                    }
                }
            }
            // Advance caller's buffer position past processed bytes
            inputBuffer.position(inputBuffer.position() + frameCount * 2 * channels)
            // Copy any trailing partial-frame byte cleanly if ever present
            while (inputBuffer.hasRemaining()) {
                out.put(inputBuffer.get())
            }
        } else if (encoding == C.ENCODING_PCM_FLOAT) {
            val frameCount = remaining / (4 * channels)
            if (applyStereoWidth) {
                for (f in 0 until frameCount) {
                    val lIn = sanitizeSample(orderInput.getFloat().toDouble())
                    val rIn = sanitizeSample(orderInput.getFloat().toDouble())
                    var l = processChannelStages(lIn, 0)
                    var r = processChannelStages(rIn, 1)
                    val mid = 0.5 * (l + r)
                    val side = 0.5 * (l - r) * widthGain
                    l = softLimit(mid + side)
                    r = softLimit(mid - side)
                    out.putFloat(l.toFloat())
                    out.putFloat(r.toFloat())
                }
            } else {
                for (f in 0 until frameCount) {
                    for (ch in 0 until channels) {
                        val s = sanitizeSample(orderInput.getFloat().toDouble())
                        val processed = softLimit(processChannelStages(s, ch))
                        out.putFloat(processed.toFloat())
                    }
                }
            }
            inputBuffer.position(inputBuffer.position() + frameCount * 4 * channels)
            while (inputBuffer.hasRemaining()) {
                out.put(inputBuffer.get())
            }
        } else {
            out.put(inputBuffer)
        }

        out.flip()
    }

    private fun processChannelStages(sample: Double, channel: Int): Double {
        var acc = sample
        val chStates = channelStates[channel]
        for (stage in 0 until TOTAL_STAGES) {
            val c = stageCoeffs[stage]
            if (c !== BiquadCoeffs.IDENTITY) {
                acc = chStates[stage].process(acc, c)
            }
        }
        return if (acc.isFinite()) acc else 0.0
    }

    private fun ensureFilterStateLayout(channels: Int) {
        val safeChannels = channels.coerceAtLeast(1)
        if (channelStates.size != safeChannels) {
            channelStates = Array(safeChannels) { Array(TOTAL_STAGES) { BiquadState() } }
        }
    }

    private fun resetFilterStates() {
        for (ch in channelStates) {
            for (st in ch) st.reset()
        }
    }

    private fun recomputeCoeffs(params: EqualizerParams, force: Boolean) {
        val fs = inputAudioFormat.sampleRate.takeIf { it > 0 }?.toDouble() ?: 48000.0
        val wasBypassed = appliedParams.isUnityBypass
        appliedParams = params.copy(bandGainsDb = params.bandGainsDb.copyOf())

        if (params.isUnityBypass) {
            for (i in stageCoeffs.indices) stageCoeffs[i] = BiquadCoeffs.IDENTITY
            if (!wasBypassed || force) resetFilterStates()
            return
        }

        for (band in 0 until BAND_COUNT) {
            val gainDb = params.bandGainsDb[band].toDouble()
            stageCoeffs[band] = if (abs(gainDb) < 0.05) {
                BiquadCoeffs.IDENTITY
            } else {
                designPeakingEq(BAND_FREQS_HZ[band], fs, Q_PEAK, gainDb)
            }
        }

        val bassDb = params.bassBoostStrength.toDouble() * MAX_BASS_BOOST_DB
        stageCoeffs[BAND_COUNT] = if (bassDb < 0.05) {
            BiquadCoeffs.IDENTITY
        } else {
            designLowShelf(BASS_SHELF_HZ, fs, SLOPE_SHELF, bassDb)
        }

        if (wasBypassed || force) {
            resetFilterStates()
        }
    }

    companion object {
        const val BAND_COUNT = 5
        private const val TOTAL_STAGES = BAND_COUNT + 1
        private const val MAX_BAND_DB = 10f
        private const val MAX_BASS_BOOST_DB = 9.0
        private val BAND_FREQS_HZ = doubleArrayOf(60.0, 230.0, 910.0, 3600.0, 14000.0)
        private const val BASS_SHELF_HZ = 95.0
        private const val Q_PEAK = 1.2
        private const val SLOPE_SHELF = 0.85

        internal fun sanitizeSample(v: Double): Double =
            if (v.isFinite()) v.coerceIn(-4.0, 4.0) else 0.0

        internal fun softLimit(x: Double): Double {
            if (!x.isFinite()) return 0.0
            val ax = abs(x)
            if (ax <= 0.88) return x
            val excess = (ax - 0.88) / 0.12
            val limited = 0.88 + 0.12 * tanh(excess)
            return if (x >= 0.0) limited else -limited
        }

        internal fun designPeakingEq(freqHz: Double, sampleRateHz: Double, q: Double, gainDb: Double): BiquadCoeffs {
            val safeFreq = freqHz.coerceIn(20.0, sampleRateHz * 0.44)
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * safeFreq / sampleRateHz
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)

            val b0 = 1.0 + alpha * a
            val b1 = -2.0 * cosW0
            val b2 = 1.0 - alpha * a
            val a0 = 1.0 + alpha / a
            val a1 = -2.0 * cosW0
            val a2 = 1.0 - alpha / a

            return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }

        internal fun designLowShelf(freqHz: Double, sampleRateHz: Double, slope: Double, gainDb: Double): BiquadCoeffs {
            val safeFreq = freqHz.coerceIn(20.0, sampleRateHz * 0.44)
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * safeFreq / sampleRateHz
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / 2.0 * sqrt((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha

            val b0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)
            val b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)
            val b2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)
            val a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
            val a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0)
            val a2 = (a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha

            return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }
    }
}
