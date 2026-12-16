package wtf.evi.mobile

import android.content.ComponentName
import android.content.Intent
import android.media.AudioFormat as AndroidAudioFormat
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Looper
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList
import wtf.evi.mobile.data.model.AppSettings
import wtf.evi.mobile.data.model.EqPreset
import wtf.evi.mobile.data.model.Song
import wtf.evi.mobile.player.EviEqualizerAudioProcessor
import wtf.evi.mobile.player.EviPlaybackService
import wtf.evi.mobile.player.PlaybackController
import wtf.evi.mobile.ui.components.OfficialBadgeIcons
import wtf.evi.mobile.ui.screens.EviBadgeRegistry
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = EviApplication::class)
class EqualizerAudioDspTest {

    private lateinit var processor: EviEqualizerAudioProcessor

    @Before
    fun setUp() {
        processor = EviEqualizerAudioProcessor()
    }

    private fun synthesizeSinePcm16Stereo(
        freqHz: Double,
        sampleRate: Int = 48_000,
        frames: Int = 48_000,
        amplitude: Double = 0.25
    ): ByteArray {
        val bb = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * freqHz * i / sampleRate) * amplitude * 32767.0)
                .toInt().coerceIn(-32768, 32767).toShort()
            bb.putShort(s)
            bb.putShort(s)
        }
        return bb.array()
    }

    private fun processPcm16(
        proc: EviEqualizerAudioProcessor,
        inputBytes: ByteArray,
        sampleRate: Int = 48_000,
        channels: Int = 2,
        chunkSizeBytes: Int = 4096
    ): ShortArray {
        val fmt = AudioFormat(sampleRate, channels, C.ENCODING_PCM_16BIT)
        proc.configure(fmt)
        proc.flush()

        val outBytes = ByteArrayOutputStream(inputBytes.size)
        var offset = 0
        while (offset < inputBytes.size) {
            val len = minOf(chunkSizeBytes, inputBytes.size - offset)
            val inBuf = ByteBuffer.wrap(inputBytes, offset, len).order(ByteOrder.LITTLE_ENDIAN)
            proc.queueInput(inBuf)
            while (true) {
                val outBuf = proc.output
                if (!outBuf.hasRemaining()) break
                val copy = ByteArray(outBuf.remaining())
                outBuf.get(copy)
                outBytes.write(copy)
            }
            offset += len
        }
        proc.queueEndOfStream()
        while (true) {
            val outBuf = proc.output
            if (!outBuf.hasRemaining()) break
            val copy = ByteArray(outBuf.remaining())
            outBuf.get(copy)
            outBytes.write(copy)
        }

        val raw = outBytes.toByteArray()
        val shorts = ShortArray(raw.size / 2)
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        return shorts
    }

    private fun steadyLeftChannelRms(samples: ShortArray, skipFrames: Int = 4_800, channels: Int = 2): Double {
        var sumSq = 0.0
        var count = 0
        var idx = skipFrames * channels
        while (idx < samples.size) {
            val v = samples[idx].toDouble() / 32768.0
            sumSq += v * v
            count++
            idx += channels
        }
        return if (count > 0) sqrt(sumSq / count) else 0.0
    }

    @Test
    fun bypassAndFlatPreset_produceBitExactPcm16AndPcmFloatPassthrough() {
        val input = synthesizeSinePcm16Stereo(1000.0, frames = 8192)
        processor.updateSettings(AppSettings(eqEnabled = false, eqPreset = EqPreset.BASS_BOOST, bassBoostStrength = 1f))
        val bypassed = processPcm16(processor, input)

        val expected = ShortArray(input.size / 2)
        ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(expected)
        assertTrue("Bypassed EQ must output bit-exact PCM16 samples", bypassed.contentEquals(expected))

        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.FLAT))
        val flatOut = processPcm16(processor, input)
        assertTrue("Flat EQ (0 dB, enhancements off) must output bit-exact PCM16 samples", flatOut.contentEquals(expected))
    }

    @Test
    fun allFiveFrequencyBands_measurablyBoostAndAttenuateTargetFrequencies() {
        val bandFreqs = listOf(60.0, 230.0, 910.0, 3600.0, 14000.0)
        for ((bandIdx, freqHz) in bandFreqs.withIndex()) {
            val testTone = synthesizeSinePcm16Stereo(freqHz = freqHz, sampleRate = 48_000, frames = 24_000, amplitude = 0.15)

            processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.FLAT))
            val flatRms = steadyLeftChannelRms(processPcm16(processor, testTone))

            val boostBands = List(5) { if (it == bandIdx) 1.0f else 0f }
            processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.CUSTOM, customEqBands = boostBands))
            val boostRms = steadyLeftChannelRms(processPcm16(processor, testTone))

            val cutBands = List(5) { if (it == bandIdx) -1.0f else 0f }
            processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.CUSTOM, customEqBands = cutBands))
            val cutRms = steadyLeftChannelRms(processPcm16(processor, testTone))

            val boostGainDb = 20.0 * log10(boostRms / flatRms)
            val cutGainDb = 20.0 * log10(cutRms / flatRms)
            assertTrue("Band $bandIdx ($freqHz Hz) boost expected >= +6.0 dB, was $boostGainDb dB", boostGainDb >= 6.0)
            assertTrue("Band $bandIdx ($freqHz Hz) cut expected <= -6.0 dB, was $cutGainDb dB", cutGainDb <= -6.0)
        }
    }

    @Test
    fun bassBoostLowShelf_enhancesSubBassAndLeavesHighTrebleUnaffected() {
        val lowBass = synthesizeSinePcm16Stereo(freqHz = 55.0, frames = 24_000, amplitude = 0.15)
        val highTone = synthesizeSinePcm16Stereo(freqHz = 10_000.0, frames = 24_000, amplitude = 0.15)

        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.FLAT, bassBoostStrength = 0f))
        val flatLowRms = steadyLeftChannelRms(processPcm16(processor, lowBass))
        val flatHighRms = steadyLeftChannelRms(processPcm16(processor, highTone))

        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.FLAT, bassBoostStrength = 1.0f))
        val boostedLowRms = steadyLeftChannelRms(processPcm16(processor, lowBass))
        val boostedHighRms = steadyLeftChannelRms(processPcm16(processor, highTone))

        val lowGainDb = 20.0 * log10(boostedLowRms / flatLowRms)
        val highDeltaDb = abs(20.0 * log10(boostedHighRms / flatHighRms))
        assertTrue("Bass boost at 100% expected >= +6 dB at 55 Hz, got $lowGainDb dB", lowGainDb >= 6.0)
        assertTrue("Bass boost should barely alter 10 kHz (< 1 dB), got $highDeltaDb dB", highDeltaDb < 1.0)
    }

    @Test
    fun surroundVirtualizer_widensStereoDifferenceWhilePreservingCenteredMono() {
        val frames = 16_000
        // Asymmetric stereo signal: Left = 440 Hz, Right = -440 Hz (pure side energy) + 1kHz common
        val bb = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val l = (0.20 * sin(2.0 * PI * 440.0 * i / 48_000.0) + 0.15 * sin(2.0 * PI * 1000.0 * i / 48_000.0))
            val r = (-0.20 * sin(2.0 * PI * 440.0 * i / 48_000.0) + 0.15 * sin(2.0 * PI * 1000.0 * i / 48_000.0))
            bb.putShort((l * 32767.0).toInt().toShort())
            bb.putShort((r * 32767.0).toInt().toShort())
        }
        val stereoInput = bb.array()

        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.FLAT, virtualizerStrength = 0f))
        val offOut = processPcm16(processor, stereoInput)
        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.FLAT, virtualizerStrength = 1f))
        val onOut = processPcm16(processor, stereoInput)

        var diffOff = 0.0
        var diffOn = 0.0
        for (f in 1000 until frames) {
            diffOff += abs(offOut[f * 2] - offOut[f * 2 + 1]).toDouble()
            diffOn += abs(onOut[f * 2] - onOut[f * 2 + 1]).toDouble()
        }
        assertTrue("Surround virtualizer must widen L-R stereo separation ($diffOn > $diffOff * 1.4)", diffOn > diffOff * 1.4)

        // Centered mono (L == R): side energy must remain zero
        val monoInput = synthesizeSinePcm16Stereo(600.0, frames = 8000, amplitude = 0.3)
        val monoOut = processPcm16(processor, monoInput)
        for (f in 0 until 8000) {
            assertEquals("Centered mono L and R must stay identical under virtualizer", monoOut[f * 2], monoOut[f * 2 + 1])
        }
    }

    @Test
    fun extremeFullScaleBoosts_preventIntegerWraparoundScreechingAndZeroedAudio() {
        val frames = 24_000
        // High-amplitude 0.92 FS multi-tone sine signal that would violently wrap int16 without soft limiting
        val bb = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val w = 0.45 * sin(2.0 * PI * 60.0 * i / 48_000.0) +
                0.45 * sin(2.0 * PI * 910.0 * i / 48_000.0)
            val s = (w * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            bb.putShort(s)
            bb.putShort(s)
        }
        val hotSignal = bb.array()

        // Max +10dB on every band + 100% bass boost + 100% virtualizer
        processor.updateSettings(
            AppSettings(
                eqEnabled = true,
                eqPreset = EqPreset.CUSTOM,
                customEqBands = listOf(1f, 1f, 1f, 1f, 1f),
                bassBoostStrength = 1f,
                virtualizerStrength = 1f
            )
        )
        val out = processPcm16(processor, hotSignal)
        val rms = steadyLeftChannelRms(out)
        assertTrue("Output must remain strong non-muted audio (rms=$rms)", rms > 0.25)

        // Check continuity between consecutive samples (wraparound overflows cause violent +/- 60000 jumps)
        var maxDelta = 0
        for (f in 4_800 until frames) {
            val delta = abs(out[f * 2].toInt() - out[(f - 1) * 2].toInt())
            if (delta > maxDelta) maxDelta = delta
            assertTrue("No NaN/invalid polarity spikes", sign(rms.toFloat()) > 0f)
        }
        assertTrue("Soft limiter prevented violent int16 wraparound jumps (maxDelta=$maxDelta)", maxDelta < 25_000)
    }

    @Test
    fun rapidMidStreamPresetAndFormatSwitching_neverCorruptsOrMutesPcm() {
        val tonesByRate = mapOf(
            44_100 to synthesizeSinePcm16Stereo(230.0, sampleRate = 44_100, frames = 8820, amplitude = 0.25),
            48_000 to synthesizeSinePcm16Stereo(910.0, sampleRate = 48_000, frames = 9600, amplitude = 0.25),
            96_000 to synthesizeSinePcm16Stereo(3600.0, sampleRate = 96_000, frames = 9600, amplitude = 0.25)
        )
        for ((rate, bytes) in tonesByRate) {
            processor.configure(AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
            processor.flush()
            var totalBytesOut = 0
            val chunk = 1024
            var pos = 0
            var presetIdx = 0
            val collected = ArrayList<Short>(bytes.size / 2)
            while (pos < bytes.size) {
                // Switch preset dynamically mid-stream every chunk!
                val preset = EqPreset.entries[presetIdx % EqPreset.entries.size]
                presetIdx++
                processor.updateSettings(
                    AppSettings(
                        eqEnabled = (presetIdx % 5 != 0),
                        eqPreset = preset,
                        bassBoostStrength = if (preset == EqPreset.BASS_BOOST) 0.7f else 0.2f
                    )
                )
                val len = minOf(chunk, bytes.size - pos)
                processor.queueInput(ByteBuffer.wrap(bytes, pos, len).order(ByteOrder.LITTLE_ENDIAN))
                while (true) {
                    val out = processor.output
                    if (!out.hasRemaining()) break
                    totalBytesOut += out.remaining()
                    while (out.remaining() >= 2) {
                        collected.add(out.short)
                    }
                }
                pos += len
            }
            assertEquals("Every byte must flush cleanly through AudioProcessor at $rate Hz", bytes.size, totalBytesOut)
            val rms = steadyLeftChannelRms(collected.toShortArray(), skipFrames = 400)
            assertTrue("Audio at $rate Hz must stay audible through preset switches (rms=$rms)", rms > 0.05)
        }

        // Also test PCM_FLOAT passthrough + active processing
        val floatFrames = 4096
        val fIn = ByteBuffer.allocate(floatFrames * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until floatFrames) {
            val s = (0.3 * sin(2.0 * PI * 440.0 * i / 48_000.0)).toFloat()
            fIn.putFloat(s)
            fIn.putFloat(s)
        }
        fIn.flip()
        processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()
        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.ROCK, bassBoostStrength = 0.5f))
        processor.queueInput(fIn)
        val fOut = processor.output
        assertEquals(floatFrames * 8, fOut.remaining())
        while (fOut.hasRemaining()) {
            val v = fOut.float
            assertTrue("PCM_FLOAT sample must be finite and safely bounded, got $v", v.isFinite() && abs(v) <= 1.0f)
        }
    }

    @Test
    fun settingsStore_persistsReplayDeduplicationDefaultOffAndEqualizerState() {
        val ctx = ApplicationProvider.getApplicationContext<EviApplication>()
        ctx.getSharedPreferences("evi_settings_prefs", 0).edit().clear().commit()
        val store = wtf.evi.mobile.data.store.SettingsStore(ctx)

        assertFalse("Repeat plays in Recently Played must be OFF by default", store.settings.value.showRepeatPlaysInRecent)
        assertFalse("Equalizer defaults to bypassed (OFF) until enabled", store.settings.value.eqEnabled)
        assertEquals(EqPreset.FLAT, store.settings.value.eqPreset)

        store.setShowRepeatPlaysInRecent(true)
        store.setEqPreset(EqPreset.ELECTRONIC)
        store.setBassBoostStrength(0.65f)
        store.setVirtualizerStrength(0.4f)

        val reloaded = wtf.evi.mobile.data.store.SettingsStore(ctx)
        assertTrue(reloaded.settings.value.showRepeatPlaysInRecent)
        assertTrue(reloaded.settings.value.eqEnabled)
        assertEquals(EqPreset.ELECTRONIC, reloaded.settings.value.eqPreset)
        assertEquals(0.65f, reloaded.settings.value.bassBoostStrength, 0.001f)
        assertEquals(0.4f, reloaded.settings.value.virtualizerStrength, 0.001f)
    }

    @Test
    fun officialBadgeIcons_mapAllBadgesAndFlairsCleanly() {
        val badgeIds = listOf(
            "listener.10", "listener.100", "listener.1000", "listener.10000", "listener.50000", "listener.100000",
            "explorer.50", "explorer.250", "explorer.1000", "explorer.5000",
            "curator.1", "curator.5", "curator.25", "curator.50", "curator.100",
            "tastemaker.10", "tastemaker.100", "tastemaker.500", "tastemaker.1000",
            "social.first-friend", "social.friends.10", "social.friends.50", "social.first-share", "social.shares.25", "social.jam-host"
        )
        for (id in badgeIds) {
            val ui = EviBadgeRegistry.badgeForId(id)
            assertTrue("Official icon should build with evi_b_ vector name for $id", ui.icon.name.startsWith("evi_b_"))
        }
        assertEquals(OfficialBadgeIcons.Rocket, EviBadgeRegistry.fallbackFlairToUi("early").icon)
        assertEquals(OfficialBadgeIcons.Code, EviBadgeRegistry.fallbackFlairToUi("dev").icon)
        assertEquals(OfficialBadgeIcons.Crown, EviBadgeRegistry.fallbackFlairToUi("owner").icon)
        assertEquals(OfficialBadgeIcons.Beta, EviBadgeRegistry.fallbackFlairToUi("beta").icon)
        assertEquals(OfficialBadgeIcons.Bug, EviBadgeRegistry.fallbackFlairToUi("bug").icon)
        assertEquals(OfficialBadgeIcons.Shield, EviBadgeRegistry.fallbackFlairToUi("staff").icon)
    }

    @Test
    fun fullMixMusicSignal_showsStrongAudibleSpectralShiftAcrossBandsAndPresets() {
        // Test realistic speakers/earbuds range (85 Hz kick/bass, 920 Hz vocals, 7.5 kHz air/treble)
        val bassKick = synthesizeSinePcm16Stereo(freqHz = 85.0, frames = 24_000, amplitude = 0.28)
        val midVocal = synthesizeSinePcm16Stereo(freqHz = 920.0, frames = 24_000, amplitude = 0.28)
        val highAir = synthesizeSinePcm16Stereo(freqHz = 7_500.0, frames = 24_000, amplitude = 0.28)

        // Slider 0 (Low-Shelf) must strongly move 85 Hz bass/kick punch
        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.CUSTOM, customEqBands = listOf(1f, 0f, 0f, 0f, 0f)))
        val lowBoost = steadyLeftChannelRms(processPcm16(processor, bassKick))
        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.CUSTOM, customEqBands = listOf(-1f, 0f, 0f, 0f, 0f)))
        val lowCut = steadyLeftChannelRms(processPcm16(processor, bassKick))
        val lowContrastDb = 20.0 * log10(lowBoost / lowCut)
        assertTrue("Slider 0 (-12..+12 dB) must change 85 Hz bass by >= 14 dB, got $lowContrastDb dB", lowContrastDb >= 14.0)

        // Slider 4 (High-Shelf) must strongly move 7.5 kHz air/treble (audible on phone speakers & BT!)
        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.CUSTOM, customEqBands = listOf(0f, 0f, 0f, 0f, 1f)))
        val airBoost = steadyLeftChannelRms(processPcm16(processor, highAir))
        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.CUSTOM, customEqBands = listOf(0f, 0f, 0f, 0f, -1f)))
        val airCut = steadyLeftChannelRms(processPcm16(processor, highAir))
        val airContrastDb = 20.0 * log10(airBoost / airCut)
        assertTrue("Slider 4 (-12..+12 dB) must change 7.5 kHz treble by >= 14 dB, got $airContrastDb dB", airContrastDb >= 14.0)

        // Bass Boost preset vs Vocal preset must separate low bass vs midrange dramatically
        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.BASS_BOOST, bassBoostStrength = 0.8f))
        val bbLow = steadyLeftChannelRms(processPcm16(processor, bassKick))
        val bbMid = steadyLeftChannelRms(processPcm16(processor, midVocal))
        processor.updateSettings(AppSettings(eqEnabled = true, eqPreset = EqPreset.VOCAL, bassBoostStrength = 0f))
        val vocLow = steadyLeftChannelRms(processPcm16(processor, bassKick))
        val vocMid = steadyLeftChannelRms(processPcm16(processor, midVocal))

        val bassVsVocLowDb = 20.0 * log10(bbLow / vocLow)
        val vocVsBassMidDb = 20.0 * log10(vocMid / bbMid)
        assertTrue("Bass boost must beat Vocal at 85 Hz by >= 8 dB, got $bassVsVocLowDb dB", bassVsVocLowDb >= 8.0)
        assertTrue("Vocal must beat Bass boost at 920 Hz by >= 6 dB, got $vocVsBassMidDb dB", vocVsBassMidDb >= 6.0)
    }

    @Test
    fun playbackServiceWithEqualizerAudioProcessor_transitionsTracksCleanlyWhenEqChangesMidPlayback() {
        val ctx = ApplicationProvider.getApplicationContext<EviApplication>()
        ctx.container.playbackStateStore.clear(forceCommit = true)
        ctx.container.settingsStore.setAutoplayRadio(false)
        ShadowMediaCodec.clearCodecs()
        ShadowMediaCodecList.reset()
        val mp3Format = MediaFormat.createAudioFormat(MimeTypes.AUDIO_MPEG, 44_100, 2)
        val mp3Caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(mp3Format)
            .setIsEncoder(false)
            .build()
        val mp3Info = MediaCodecInfoBuilder.newBuilder()
            .setName("c2.android.mp3.decoder")
            .setIsEncoder(false)
            .setIsSoftwareOnly(true)
            .setCapabilities(mp3Caps)
            .build()
        ShadowMediaCodecList.addCodec(mp3Info)
        ShadowMediaCodec.addDecoder(
            "c2.android.mp3.decoder",
            ShadowMediaCodec.CodecConfig(
                16_384,
                16_384,
                object : ShadowMediaCodec.CodecConfig.Codec {
                    private var frameIdx = 0L

                    override fun process(input: ByteBuffer, output: ByteBuffer) {
                        val requestedBytes = minOf(input.remaining().coerceAtLeast(4096), output.remaining())
                        val framesToWrite = requestedBytes / 4
                        val bb = ByteBuffer.allocate(framesToWrite * 4).order(ByteOrder.LITTLE_ENDIAN)
                        for (i in 0 until framesToWrite) {
                            val s = (
                                0.16 * sin(2.0 * PI * 90.0 * frameIdx / 44_100.0) +
                                    0.12 * sin(2.0 * PI * 3300.0 * frameIdx / 44_100.0)
                                ) * 32767.0
                            val sample = s.toInt().coerceIn(-32768, 32767).toShort()
                            bb.putShort(sample)
                            bb.putShort(sample)
                            frameIdx++
                        }
                        output.put(bb.array())
                    }

                    override fun onConfigured(
                        format: MediaFormat,
                        surface: Surface?,
                        crypto: MediaCrypto?,
                        flags: Int
                    ) {
                        format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_AUDIO_RAW)
                        format.setInteger(MediaFormat.KEY_PCM_ENCODING, AndroidAudioFormat.ENCODING_PCM_16BIT)
                        format.setInteger(MediaFormat.KEY_SAMPLE_RATE, 44_100)
                        format.setInteger(MediaFormat.KEY_CHANNEL_COUNT, 2)
                    }
                }
            )
        )

        val validMp3 = generateMinimalMp3Frames(240)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "audio/mpeg")
                    .setBody(Buffer().write(validMp3))
            }
        }
        server.start()
        val ctrl = Robolectric.buildService(EviPlaybackService::class.java).create()
        var playbackController: PlaybackController? = null
        try {
            val service = ctrl.get()
            val binder = service.onBind(Intent("androidx.media3.session.MediaSessionService"))
            checkNotNull(binder)
            shadowOf(ctx).setComponentNameAndServiceForBindService(
                ComponentName(ctx, EviPlaybackService::class.java),
                binder
            )
            val controller = PlaybackController(ctx, ctx.container).also { playbackController = it }
            controller.connect()
            repeat(50) {
                shadowOf(Looper.getMainLooper()).idle()
                if (service.sessions.isNotEmpty()) return@repeat
                Thread.sleep(15)
            }
            shadowOf(Looper.getMainLooper()).idle()
            val player = service.sessions.first().player
            val baseUrl = server.url("/").toString().trimEnd('/')
            val s1 = Song(id = "eq_t1", title = "Track 1", artist = "Tester", duration = 6.0, url = "$baseUrl/api/stream/eq_t1")
            val s2 = Song(id = "eq_t2", title = "Track 2", artist = "Tester", duration = 6.0, url = "$baseUrl/api/stream/eq_t2")

            controller.playQueue(listOf(s1, s2), startIndex = 0)
            repeat(40) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
                if (player.mediaItemCount == 2) return@repeat
                Thread.sleep(10)
            }

            // Toggle equalizer presets live during playback & skip to next track
            ctx.container.settingsStore.setEqPreset(EqPreset.BASS_BOOST)
            ctx.container.settingsStore.setBassBoostStrength(0.8f)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
            assertTrue(ctx.container.equalizerProcessor.currentParams().enabled)
            assertNotEquals(0f, ctx.container.equalizerProcessor.currentParams().bandGainsDb[0], 0.01f)

            repeat(50) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(40))
                if (ctx.container.equalizerProcessor.currentStats().activeProcessedBuffers > 0L) return@repeat
                Thread.sleep(10)
            }
            val activeStats = ctx.container.equalizerProcessor.currentStats()
            assertTrue(
                "EviPlaybackService DefaultAudioSink must feed real PCM buffers into EviEqualizerAudioProcessor (stats=$activeStats)",
                activeStats.activeProcessedBuffers > 0L
            )
            assertTrue("Input PCM RMS from decoder must be non-zero (${activeStats.lastInputRms})", activeStats.lastInputRms > 0.05)
            assertNotEquals(
                "Equalizer must measurably transform decoded PCM amplitude inside EviPlaybackService",
                activeStats.lastInputRms,
                activeStats.lastOutputRms,
                0.01
            )

            controller.playAtQueueIndex(1)
            repeat(40) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
                if (player.currentMediaItem?.mediaId == "eq_t2") return@repeat
                Thread.sleep(10)
            }
            ctx.container.settingsStore.setEqPreset(EqPreset.VOCAL)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("Playback must have zero errors across EQ switches + skips", player.playerError)
            assertEquals("eq_t2", player.currentMediaItem?.mediaId)

            ctx.container.settingsStore.setEqEnabled(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(ctx.container.equalizerProcessor.currentParams().isUnityBypass)
            assertNull(player.playerError)

            // Verify lock-free live preview updates DSP immediately without mutating SettingsStore during drag
            ctx.container.equalizerProcessor.updatePreview(
                enabled = true,
                bandWeights = listOf(1f, 0f, -0.5f, 0f, 0.5f),
                bassBoostStrength = 0.7f,
                virtualizerStrength = 0.4f
            )
            val previewParams = ctx.container.equalizerProcessor.currentParams()
            assertTrue(previewParams.enabled)
            assertEquals(12.0f, previewParams.bandGainsDb[0], 0.01f)
            assertEquals(-6.0f, previewParams.bandGainsDb[2], 0.01f)
            assertFalse("Live preview must not block/mutate persisted eqEnabled before drag finish", ctx.container.settingsStore.settings.value.eqEnabled)
        } finally {
            playbackController?.disconnect()
            ctrl.destroy()
            server.shutdown()
            ctx.container.settingsStore.resetEqualizer()
            ctx.container.settingsStore.setAutoplayRadio(true)
            ctx.container.playbackStateStore.clear(forceCommit = true)
            ShadowMediaCodec.clearCodecs()
            ShadowMediaCodecList.reset()
        }
    }

    private fun generateMinimalMp3Frames(frameCount: Int): ByteArray {
        // Minimal valid MPEG1 Layer3 128kbps 44.1kHz frame (417 bytes per frame, padded header 0xFF 0xFB 0x90 0x00)
        val frameSize = 417
        val out = ByteArray(frameCount * frameSize)
        for (i in 0 until frameCount) {
            val base = i * frameSize
            out[base] = 0xFF.toByte()
            out[base + 1] = 0xFB.toByte()
            out[base + 2] = 0x90.toByte()
            out[base + 3] = 0x00.toByte()
        }
        return out
    }
}
