package com.enigma.cinema.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class AudioDspPresetConfig(
    val lowShelfDb: Double,
    val lowMidDb: Double,
    val presenceDb: Double,
    val airDb: Double,
    val makeupGain: Float,
    val compThresholdDb: Double = -19.0,
    val compRatio: Double = 2.6
)

data class LiveAcousticSample(
    val tSec: Double,
    val rms: Float
)

/**
 * Pure-PCM Media3 AudioProcessor implementing exact ENIGMA Audio DSP Engine:
 * - High-pass 32Hz
 * - LowShelf 95Hz
 * - Peaking LowMid 310Hz (Q=1.1)
 * - Peaking Presence 3100Hz (Q=1.0)
 * - HighShelf Air 10500Hz
 * - Dynamic Normalizer (night: -26dB/5.5:1, others: -19dB/2.6:1, attack=6ms, release=240ms)
 * - Master Boost (0.8x - 1.5x)
 * - Hard Limiter (-0.8dB / 20:1)
 * - Parallel 380-2800Hz speech-bandpass RMS accumulator at 10Hz (`ACOUSTIC_BIN_HZ = 10`) for Live Sync
 */
@UnstableApi
class EnigmaAudioProcessor : BaseAudioProcessor() {

    companion object {
        val PRESETS = mapOf(
            "cinema" to AudioDspPresetConfig(1.8, -1.5, 2.2, 1.6, 1.12f, -19.0, 2.6),
            "vocal" to AudioDspPresetConfig(-1.5, -2.8, 4.5, 1.8, 1.12f, -19.0, 2.6),
            "bass" to AudioDspPresetConfig(4.2, -1.5, 2.0, 1.8, 1.06f, -19.0, 2.6),
            "night" to AudioDspPresetConfig(-2.0, -1.5, 3.2, 1.0, 1.08f, -26.0, 5.5),
            "original" to AudioDspPresetConfig(0.0, 0.0, 0.0, 0.0, 1.00f, -19.0, 2.6)
        )
    }

    @Volatile var profile: String = "cinema"
        private set
    @Volatile var normalizerEnabled: Boolean = true
        private set
    @Volatile var masterBoost: Float = 1.0f
        private set

    // Playback position anchor updated by ExoPlayer position tracker so live ring timestamps align with media clock
    @Volatile var currentPlaybackAnchorSec: Double = 0.0
    @Volatile var liveRingEnabled: Boolean = false
    @Volatile private var totalProcessedFrames: Long = 0L
    @Volatile private var anchorPair: Pair<Double, Long> = 0.0 to 0L
    @Volatile private var resetSpeechRequested: Boolean = false

    private val ringLock = Any()
    private val liveRing = ArrayDeque<LiveAcousticSample>(1500)
    private var frameScratch = DoubleArray(8)

    private class FilterBank(
        val channels: Int,
        val profile: String,
        val cfg: AudioDspPresetConfig,
        val hp: Array<Biquad>,
        val lowShelf: Array<Biquad>,
        val lowMid: Array<Biquad>,
        val presence: Array<Biquad>,
        val air: Array<Biquad>
    )

    private val filterLock = Any()

    @Volatile
    private var filterBank: FilterBank? = null

    @Volatile
    private var channels = 2

    @Volatile
    private var sampleRate = 48000

    // 380..2800Hz mono speech bandpass filters for acoustic sync live ring
    private val speechHp = Biquad()
    private val speechLp = Biquad()
    private var speechSumSq = 0.0
    private var speechSampleCount = 0
    @Volatile
    private var speechBinTarget = 4800
    private var processedFramesSinceAnchor = 0L

    private var compEnv = 0.0
    private var limEnv = 0.0
    @Volatile private var attackCoeff = 0.0
    @Volatile private var releaseCoeff = 0.0
    @Volatile private var limAttackCoeff = 0.0
    @Volatile private var limReleaseCoeff = 0.0

    fun configureDsp(profileName: String, normOn: Boolean, boost: Float) {
        val cleanProfile = if (PRESETS.containsKey(profileName)) profileName else "cinema"
        val changed = (profile != cleanProfile)
        profile = cleanProfile
        normalizerEnabled = normOn
        masterBoost = boost.coerceIn(0.8f, 1.5f)
        if ((changed || filterBank == null) && sampleRate > 0 && channels > 0) {
            rebuildFilters()
        }
    }

    @Volatile private var lastEmittedTSec: Double = -1.0

    fun updatePlaybackPositionSec(posSec: Double) {
        currentPlaybackAnchorSec = posSec
        val snap = anchorPair
        val srSafe = sampleRate.coerceAtLeast(8000).toDouble()
        val predicted = snap.first + ((totalProcessedFrames - snap.second).coerceAtLeast(0L).toDouble() / srSafe)
        // Re-anchor ONLY on startup or real seek/discontinuity (>0.65s); otherwise keep monotonic frame clock
        if (snap.second == 0L || totalProcessedFrames < snap.second || kotlin.math.abs(predicted - posSec) > 0.65) {
            anchorPair = posSec to totalProcessedFrames
            lastEmittedTSec = posSec - 0.1
        }
    }

    fun clearLiveRing() {
        synchronized(ringLock) {
            liveRing.clear()
        }
        resetSpeechRequested = true
        lastEmittedTSec = -1.0
        anchorPair = currentPlaybackAnchorSec to totalProcessedFrames
    }

    fun snapshotLiveRing(): List<LiveAcousticSample> = synchronized(ringLock) {
        liveRing.toList()
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8000)
        speechBinTarget = (sampleRate / 10).coerceAtLeast(1)
        if (frameScratch.size < channels) {
            frameScratch = DoubleArray(channels)
        }
        rebuildFilters()
        return inputAudioFormat
    }

    private fun rebuildFilters() {
        synchronized(filterLock) {
            val sr = sampleRate.coerceAtLeast(8000).toDouble()
            val ch = channels.coerceAtLeast(1)
            val prof = profile
            val cfg = PRESETS[prof] ?: PRESETS.getValue("cinema")

            // Build into a new immutable FilterBank and publish via @Volatile reference so audio-thread queueInput never sees half-rebuilt arrays.
            val bank = FilterBank(
                channels = ch,
                profile = prof,
                cfg = cfg,
                hp = Array(ch) { Biquad().apply { setHighPass(sr, 32.0, 0.7071) } },
                lowShelf = Array(ch) { Biquad().apply { setLowShelf(sr, 95.0, cfg.lowShelfDb, 0.7071) } },
                lowMid = Array(ch) { Biquad().apply { setPeaking(sr, 310.0, 1.1, cfg.lowMidDb) } },
                presence = Array(ch) { Biquad().apply { setPeaking(sr, 3100.0, 1.0, cfg.presenceDb) } },
                air = Array(ch) { Biquad().apply { setHighShelf(sr, 10500.0, cfg.airDb, 0.7071) } }
            )
            filterBank = bank

            speechHp.setHighPass(sr, 380.0, 0.7071)
            speechLp.setLowPass(sr, 2800.0, 0.7071)

            // Attack 6ms, release 240ms
            attackCoeff = kotlin.math.exp(-1.0 / (0.006 * sr))
            releaseCoeff = kotlin.math.exp(-1.0 / (0.240 * sr))
            limAttackCoeff = kotlin.math.exp(-1.0 / (0.001 * sr))
            limReleaseCoeff = kotlin.math.exp(-1.0 / (0.060 * sr))
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val remaining = inputBuffer.remaining()
        val bank = filterBank ?: run {
            rebuildFilters()
            filterBank
        }
        val chCount = inputAudioFormat.channelCount.takeIf { it > 0 } ?: bank?.channels ?: channels
        if (chCount <= 0) return

        val isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val bytesPerSample = if (isFloat) 4 else 2
        val frameBytes = bytesPerSample * chCount
        if (frameBytes <= 0) return
        val frames = remaining / frameBytes
        if (frames <= 0) {
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val out = replaceOutputBuffer(frames * frameBytes)
        out.order(ByteOrder.LITTLE_ENDIAN)

        val cfg = bank?.cfg ?: (PRESETS[profile] ?: PRESETS.getValue("cinema"))
        val eqBypass = (bank == null || bank.profile == "original" || chCount > bank.channels)
        val threshLin = 10.0.pow(cfg.compThresholdDb / 20.0)
        val limThreshLin = 10.0.pow(-0.8 / 20.0) // -0.8dB
        if (frameScratch.size < chCount) frameScratch = DoubleArray(chCount)
        val frameSamples = frameScratch
        if (resetSpeechRequested) {
            resetSpeechRequested = false
            speechSumSq = 0.0
            speechSampleCount = 0
            speechHp.reset()
            speechLp.reset()
        }

        for (f in 0 until frames) {
            var monoRaw = 0.0
            var peakFrame = 0.0

            for (ch in 0 until chCount) {
                val raw = if (isFloat) {
                    inputBuffer.float.toDouble()
                } else {
                    inputBuffer.short.toDouble() / 32768.0
                }
                monoRaw += raw

                var s = raw
                if (!eqBypass && bank != null) {
                    s = bank.hp[ch].process(s)
                    s = bank.lowShelf[ch].process(s)
                    s = bank.lowMid[ch].process(s)
                    s = bank.presence[ch].process(s)
                    s = bank.air[ch].process(s)
                }
                s *= cfg.makeupGain
                frameSamples[ch] = s
                val a = abs(s)
                if (a > peakFrame) peakFrame = a
            }
            monoRaw /= chCount
            totalProcessedFrames++

            // Speech bandpass accumulator for Live Acoustic Ring (independent of EQ bypass so original speech spectrum is preserved)
            if (liveRingEnabled) {
                val sp = speechLp.process(speechHp.process(monoRaw))
                speechSumSq += sp * sp
                speechSampleCount++
                if (speechSampleCount >= speechBinTarget) {
                    val rms = sqrt(speechSumSq / speechSampleCount).toFloat()
                    val snap = anchorPair
                    val srSafe = sampleRate.coerceAtLeast(8000).toDouble()
                    val rawTSec = snap.first + ((totalProcessedFrames - snap.second).coerceAtLeast(0L).toDouble() / srSafe)
                    val tSec = if (lastEmittedTSec >= 0.0 && rawTSec <= lastEmittedTSec && (lastEmittedTSec - rawTSec) < 0.5) {
                        lastEmittedTSec + 0.1
                    } else rawTSec
                    lastEmittedTSec = tSec
                    synchronized(ringLock) {
                        liveRing.addLast(LiveAcousticSample(tSec, rms))
                        while (liveRing.size > 1500) liveRing.removeFirst()
                    }
                    speechSumSq = 0.0
                    speechSampleCount = 0
                }
            }

            // Dynamic compressor normalizer (active even on 'original' profile when normalizer is enabled)
            var compGain = 1.0
            if (normalizerEnabled) {
                compEnv = if (peakFrame > compEnv) {
                    attackCoeff * compEnv + (1.0 - attackCoeff) * peakFrame
                } else {
                    releaseCoeff * compEnv + (1.0 - releaseCoeff) * peakFrame
                }
                if (compEnv > threshLin && compEnv > 1e-6) {
                    val overDb = 20.0 * kotlin.math.log10(compEnv / threshLin)
                    val reducedDb = overDb * (1.0 - 1.0 / cfg.compRatio)
                    compGain = 10.0.pow(-reducedDb / 20.0)
                }
            }

            // Apply normalizer + master boost + hard limiter (-0.8dB)
            val preLimitGain = compGain * masterBoost
            val postPeak = peakFrame * preLimitGain
            var limGain = 1.0
            limEnv = if (postPeak > limEnv) {
                limAttackCoeff * limEnv + (1.0 - limAttackCoeff) * postPeak
            } else {
                limReleaseCoeff * limEnv + (1.0 - limReleaseCoeff) * postPeak
            }
            if (limEnv > limThreshLin && limEnv > 1e-6) {
                val overDb = 20.0 * kotlin.math.log10(limEnv / limThreshLin)
                val reducedDb = overDb * (1.0 - 1.0 / 20.0)
                limGain = 10.0.pow(-reducedDb / 20.0)
            }
            val totalGain = preLimitGain * limGain

            for (ch in 0 until chCount) {
                val finalSample = (frameSamples[ch] * totalGain).coerceIn(-0.995, 0.995)
                if (isFloat) {
                    out.putFloat(finalSample.toFloat())
                } else {
                    out.putShort((finalSample * 32767.0).toInt().coerceIn(-32768, 32767).toShort())
                }
            }
        }
        out.flip()
    }

    override fun onFlush() {
        filterBank?.let { b ->
            b.hp.forEach { it.reset() }
            b.lowShelf.forEach { it.reset() }
            b.lowMid.forEach { it.reset() }
            b.presence.forEach { it.reset() }
            b.air.forEach { it.reset() }
        }
        speechHp.reset()
        speechLp.reset()
        compEnv = 0.0
        limEnv = 0.0
    }

    override fun onReset() {
        clearLiveRing()
        onFlush()
    }

    class Biquad {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun reset() {
            x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0
        }

        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            if (!y.isFinite()) {
                reset()
                return 0.0
            }
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }

        private fun safeOmega(sr: Double, freq: Double): Double {
            val safeSr = max(8000.0, sr)
            val safeFreq = freq.coerceIn(10.0, safeSr * 0.45)
            return 2.0 * PI * safeFreq / safeSr
        }

        fun setHighPass(sr: Double, freq: Double, q: Double) {
            val w0 = safeOmega(sr, freq)
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * max(0.1, q))
            val a0 = 1.0 + alpha
            b0 = ((1.0 + cosW) * 0.5) / a0
            b1 = (-(1.0 + cosW)) / a0
            b2 = ((1.0 + cosW) * 0.5) / a0
            a1 = (-2.0 * cosW) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setLowPass(sr: Double, freq: Double, q: Double) {
            val w0 = safeOmega(sr, freq)
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * max(0.1, q))
            val a0 = 1.0 + alpha
            b0 = ((1.0 - cosW) * 0.5) / a0
            b1 = (1.0 - cosW) / a0
            b2 = ((1.0 - cosW) * 0.5) / a0
            a1 = (-2.0 * cosW) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setPeaking(sr: Double, freq: Double, q: Double, gainDb: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = safeOmega(sr, freq)
            val cosW = cos(w0)
            val alpha = sin(w0) / (2.0 * max(0.1, q))
            val a0 = 1.0 + alpha / a
            b0 = (1.0 + alpha * a) / a0
            b1 = (-2.0 * cosW) / a0
            b2 = (1.0 - alpha * a) / a0
            a1 = (-2.0 * cosW) / a0
            a2 = (1.0 - alpha / a) / a0
        }

        fun setLowShelf(sr: Double, freq: Double, gainDb: Double, slopeQ: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = safeOmega(sr, freq)
            val cosW = cos(w0)
            val sinW = sin(w0)
            val alpha = sinW / (2.0 * max(0.1, slopeQ))
            val twoSqrtAAlpha = 2.0 * sqrt(max(1e-6, a)) * alpha
            val a0 = (a + 1.0) + (a - 1.0) * cosW + twoSqrtAAlpha
            b0 = (a * ((a + 1.0) - (a - 1.0) * cosW + twoSqrtAAlpha)) / a0
            b1 = (2.0 * a * ((a - 1.0) - (a + 1.0) * cosW)) / a0
            b2 = (a * ((a + 1.0) - (a - 1.0) * cosW - twoSqrtAAlpha)) / a0
            a1 = (-2.0 * ((a - 1.0) + (a + 1.0) * cosW)) / a0
            a2 = ((a + 1.0) + (a - 1.0) * cosW - twoSqrtAAlpha) / a0
        }

        fun setHighShelf(sr: Double, freq: Double, gainDb: Double, slopeQ: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = safeOmega(sr, freq)
            val cosW = cos(w0)
            val sinW = sin(w0)
            val alpha = sinW / (2.0 * max(0.1, slopeQ))
            val twoSqrtAAlpha = 2.0 * sqrt(max(1e-6, a)) * alpha
            val a0 = (a + 1.0) - (a - 1.0) * cosW + twoSqrtAAlpha
            b0 = (a * ((a + 1.0) + (a - 1.0) * cosW + twoSqrtAAlpha)) / a0
            b1 = (-2.0 * a * ((a - 1.0) + (a + 1.0) * cosW)) / a0
            b2 = (a * ((a + 1.0) + (a - 1.0) * cosW - twoSqrtAAlpha)) / a0
            a1 = (2.0 * ((a - 1.0) - (a + 1.0) * cosW)) / a0
            a2 = ((a + 1.0) - (a - 1.0) * cosW - twoSqrtAAlpha) / a0
        }
    }
}
