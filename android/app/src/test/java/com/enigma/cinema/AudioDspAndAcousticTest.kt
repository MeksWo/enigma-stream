package com.enigma.cinema

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.enigma.cinema.core.model.SubtitleCue
import com.enigma.cinema.player.EnigmaAudioProcessor
import com.enigma.cinema.player.LiveAcousticSample
import com.enigma.cinema.subtitle.AcousticSyncEngine
import com.enigma.cinema.subtitle.AcousticWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AudioDspAndAcousticTest {

    @Test
    fun dspProcessesPcmLimitsClippingAndFeedsLiveAcousticRing() {
        val proc = EnigmaAudioProcessor()
        proc.configureDsp("vocal", normOn = true, boost = 1.4f)
        proc.liveRingEnabled = true
        proc.updatePlaybackPositionSec(10.0)

        val fmt = AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT)
        val outFmt = proc.configure(fmt)
        assertEquals(48000, outFmt.sampleRate)
        proc.flush()

        // Generate 0.5s of loud 1000Hz stereo speech-band sine wave (92% full scale)
        val frames = 24000
        val inBuf = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * 1000.0 * i / 48000.0) * 30000.0).toInt().toShort()
            inBuf.putShort(s)
            inBuf.putShort(s)
        }
        inBuf.flip()

        proc.queueInput(inBuf)
        val outBuf = proc.getOutput().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(frames * 4, outBuf.remaining())

        // Verify limiter guarantees no 16-bit integer overflow / wrap
        var maxSample = 0
        while (outBuf.remaining() >= 2) {
            val s = abs(outBuf.short.toInt())
            if (s > maxSample) maxSample = s
        }
        assertTrue("Expected bounded limiter output, got $maxSample", maxSample <= 32767)

        // 0.5s at 10Hz bin rate -> 5 samples in live acoustic ring
        val ring = proc.snapshotLiveRing()
        assertEquals(5, ring.size)
        assertTrue(ring[0].tSec in 10.0..10.2)
        assertTrue("Expected 1kHz speech bandpass RMS > 0.05", ring.all { it.rms > 0.05f })
    }

    @Test
    fun acousticSolverDetectsTrueOffsetAndLiveRingAlignment() {
        val engine = AcousticSyncEngine(
            http = com.enigma.cinema.core.network.EnigmaHttpClient(File(System.getProperty("java.io.tmpdir"), "enigma_test_cache")),
            cacheDir = File(System.getProperty("java.io.tmpdir"), "enigma_test_cache")
        )

        // Generate realistic non-periodic dialogue cues across 30..250s
        val durations = doubleArrayOf(1.9, 3.2, 1.4, 2.8, 1.1, 3.6, 2.2, 1.7, 2.9, 1.3, 3.4, 2.0)
        val gaps = doubleArrayOf(2.4, 5.7, 1.8, 7.3, 3.1, 4.9, 1.5, 6.2, 2.7, 5.1, 1.9, 4.3)
        var tCur = 34.0
        val cues = (0 until 32).map { idx ->
            val st = tCur
            val d = durations[idx % durations.size]
            tCur = st + d + gaps[idx % gaps.size]
            SubtitleCue(start = st, end = st + d, text = "Ini adalah kalimat dialog ke-$idx dalam film.")
        }

        val trueShift = 3.2 // audio happens 3.2s later than subtitle timestamp -> cue.start == audioT - 3.2 -> off = -3.2
        val windowStarts = listOf(60.0, 95.0, 130.0, 170.0, 205.0)
        val wins = windowStarts.map { ws ->
            val nb = 300 // 30s at 10Hz
            val rms = FloatArray(nb) { b ->
                val audioT = ws + (b + 0.5) / 10.0
                val subT = audioT - trueShift
                val active = cues.any { subT >= it.start && subT <= it.end }
                if (active) 0.12f else 0.004f
            }
            val (env, std) = engine.normalizeRmsToSpeechEnv(rms)
            AcousticWindow(start = ws, dur = 30.0, env = env, std = std)
        }

        val res = engine.solveAcousticAlignment(cues, wins, mediaDur = 300.0)
        assertTrue(res.ok)
        assertTrue("Expected acoustic lock, r=${res.bestR}, margin=${res.margin}", res.locked)
        assertEquals(-3.2, res.bestOffset, 0.25)

        // Also verify Tier-2 Live Ring Alignment recovers the same shift!
        val ringSamples = (0 until 280).map { b ->
            val audioT = 80.0 + (b + 0.5) / 10.0
            val subT = audioT - trueShift
            val active = cues.any { subT >= it.start && subT <= it.end }
            LiveAcousticSample(tSec = audioT, rms = if (active) 0.14f else 0.005f)
        }
        val liveRes = engine.solveLiveRingAlignment(cues, ringSamples, appliedSyncOffset = 0.0)
        assertTrue("Expected live ring lock, r=${liveRes.bestR}, margin=${liveRes.margin}", liveRes.locked)
        assertEquals(-3.2, liveRes.bestOffset, 0.35)
    }

    @Test
    fun nyquistClampKeepsBiquadAndPcm16AndFloatFiniteAtLowSampleRate() {
        val bq = EnigmaAudioProcessor.Biquad()
        // Air shelf is 10.5kHz which exceeds 4kHz Nyquist at 8kHz sample rate
        bq.setHighShelf(8000.0, 10500.0, 6.0, 0.7071)
        for (i in 0 until 200) {
            val out = bq.process(if (i % 2 == 0) 0.8 else -0.8)
            assertTrue("Biquad output non-finite at sample $i: $out", out.isFinite())
        }

        val proc = EnigmaAudioProcessor()
        proc.configureDsp("bass", normOn = true, boost = 1.5f)
        proc.configure(AudioProcessor.AudioFormat(8000, 2, C.ENCODING_PCM_FLOAT))
        proc.flush()

        val frames = 1000
        val inFloat = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = sin(2.0 * PI * 3500.0 * i / 8000.0).toFloat()
            inFloat.putFloat(s)
            inFloat.putFloat(s)
        }
        inFloat.flip()
        proc.queueInput(inFloat)
        val outFloat = proc.getOutput().order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(frames * 8, outFloat.remaining())
        while (outFloat.remaining() >= 4) {
            val v = outFloat.float
            assertTrue("Float DSP sample must stay finite & bounded: $v", v.isFinite() && abs(v) <= 1.0f)
        }
    }
}
