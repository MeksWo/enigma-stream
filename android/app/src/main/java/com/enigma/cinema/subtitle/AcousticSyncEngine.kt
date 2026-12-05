package com.enigma.cinema.subtitle

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.enigma.cinema.core.model.SubtitleCue
import com.enigma.cinema.core.model.SubtitlePiecewiseSegment
import com.enigma.cinema.core.network.EnigmaHttpClient
import com.enigma.cinema.player.EnigmaAudioProcessor
import com.enigma.cinema.player.LiveAcousticSample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class AcousticWindow(
    val start: Double,
    val dur: Double,
    val env: FloatArray,
    val std: Float
)

data class AcousticSolveResult(
    val ok: Boolean,
    val locked: Boolean,
    val isPiecewise: Boolean = false,
    val piecewiseSegments: List<SubtitlePiecewiseSegment>? = null,
    val bestOffset: Double = 0.0,
    val bestScale: Double = 1.0,
    val bestR: Double = 0.0,
    val zeroR: Double = 0.0,
    val margin: Double = 0.0,
    val bins: Int = 0
)

/**
 * Dual-Tier Acoustic Audio-to-Subtitle Sync Engine (exact ENIGMA port):
 * - Tier 1: Downloads distributed HLS audio/TS/fMP4 dialogue windows, decrypts AES-128-CBC if encrypted,
 *   demuxes TS audio PES / ADTS AAC or init-mapped fMP4, decodes via Android MediaExtractor + MediaCodec,
 *   filters 380-2800Hz speech band, computes 10Hz log-SNR RMS envelopes, and cross-correlates
 *   across offsets [-90s..+90s], PAL/NTSC FPS drift scales, and piecewise commercial cut breaks.
 * - Tier 2: Analyzes live 10Hz speech-bandpass RMS ring captured directly inside `EnigmaAudioProcessor`
 *   for P2P torrents and direct MKV/MP4 streams.
 */
class AcousticSyncEngine(
    private val http: EnigmaHttpClient,
    private val cacheDir: File
) {
    private val acousticWindowCache = ConcurrentHashMap<String, Pair<Double, List<AcousticWindow>>>()

    fun clearCache() {
        acousticWindowCache.clear()
    }

    companion object {
        const val BIN_HZ = 10
        val SCALES = doubleArrayOf(
            1.0,
            23.976 / 25.0,
            25.0 / 23.976,
            24.0 / 25.0,
            25.0 / 24.0,
            23.976 / 24.0,
            24.0 / 23.976
        )

        fun acousticToBakeTransform(bestScale: Double, bestOffset: Double): Pair<Double, Double> {
            val sc = if (bestScale in 0.85..1.15) bestScale else 1.0
            return (1.0 / sc) to (-bestOffset / sc)
        }

        fun formatLabel(bestOffset: Double, bestScale: Double, bestR: Double, isPiecewise: Boolean = false): String {
            val sign = if (bestOffset >= 0) "+" else ""
            val fmt = String.format(java.util.Locale.US, "%s%.1fs", sign, bestOffset)
            val fpsTag = when {
                abs(bestScale - 1.0) >= 0.002 -> if (bestScale < 1.0) ", 25fps→24fps" else ", 24fps→25fps"
                abs(bestScale - 1.0) >= 0.0005 -> ", 23.976↔24"
                else -> ""
            }
            val rFmt = String.format(java.util.Locale.US, "%.2f", bestR)
            if (!isPiecewise && abs(bestOffset) < 0.20 && abs(bestScale - 1.0) < 0.0006) {
                return String.format(java.util.Locale.US, "Audio Terverifikasi (±%.1fs, r=%s)", abs(bestOffset), rFmt)
            }
            return if (isPiecewise) {
                "Audio Lock Multi-Seg ($fmt$fpsTag, r=$rFmt)"
            } else {
                "Audio Lock ($fmt$fpsTag, r=$rFmt)"
            }
        }
    }

    data class HlsKeyInfo(val method: String, val uri: String, val ivHex: String)
    data class HlsSegment(
        val url: String,
        val start: Double,
        val duration: Double,
        val mapUri: String?,
        val keyInfo: HlsKeyInfo?,
        val seq: Int,
        val discId: Int,
        val byteRange: String? = null
    )

    data class HlsAudioTrack(val lang: String, val name: String, val isDef: Boolean, val url: String)
    data class HlsVariant(val height: Int, val bw: Int, val url: String)
    data class ParsedHls(
        val isMaster: Boolean,
        val variants: List<HlsVariant> = emptyList(),
        val audioTracks: List<HlsAudioTrack> = emptyList(),
        val segments: List<HlsSegment> = emptyList(),
        val totalDur: Double = 0.0,
        val unsupportedKey: Boolean = false
    )

    fun extractSpeechCuesForAlign(cues: List<SubtitleCue>): List<SubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        val nonMusic = cues.filter { !Regex("""^[\[(\u266A].*[\])\u266A]$""").matches(it.text.trim()) }
        var list = if (nonMusic.size >= 10) nonMusic else cues
        if (list.size >= 25 && list[0].start < 15.0 && (list[1].start - list[0].end) >= 10.0) {
            list = list.drop(1)
        }
        if (list.size >= 25 && (list.last().start - list[list.size - 2].end) >= 15.0) {
            list = list.dropLast(1)
        }
        return list
    }

    fun normalizeRmsToSpeechEnv(rms: FloatArray): Pair<FloatArray, Float> {
        val nb = rms.size
        val env = FloatArray(nb)
        if (nb == 0) return env to 0f
        var mean = 0.0
        val scratch = FloatArray(51)
        for (b in 0 until nb) {
            val l = max(0, b - 25)
            val r = min(nb - 1, b + 25)
            val cnt = r - l + 1
            for (j in 0 until cnt) scratch[j] = rms[l + j]
            scratch.sort(0, cnt)
            val bg = scratch[(cnt * 0.20).toInt().coerceIn(0, cnt - 1)]
            val v = ln(1.0 + max(0.0, ((rms[b] - bg) / max(1e-5f, bg + 0.002f)).toDouble())).toFloat()
            env[b] = v
            mean += v
        }
        mean /= max(1, nb)
        var sumSq = 0.0
        for (b in 0 until nb) {
            env[b] = (env[b] - mean).toFloat()
            sumSq += env[b] * env[b]
        }
        return env to sqrt(sumSq).toFloat()
    }

    fun pickDialogueCenters(cues: List<SubtitleCue>, maxDur: Double, k: Int = 7): List<Double> {
        val candidates = mutableListOf<Pair<Double, Double>>()
        val minT = max(70.0, maxDur * 0.08)
        val maxT = maxDur * 0.87
        if (cues.size >= 20) {
            var c = minT
            while (c <= maxT) {
                val near = cues.filter { it.end >= c - 15 && it.start <= c + 15 }
                if (near.size >= 4) {
                    val cov = near.sumOf { min(c + 15, it.end) - max(c - 15, it.start) } / 30.0
                    if (cov in 0.23..0.74) {
                        candidates.add(c to (near.size * (1.0 - abs(cov - 0.48))))
                    }
                }
                c += 25.0
            }
        }
        if (candidates.size < k) {
            return listOf(0.14, 0.30, 0.48, 0.65, 0.80).map { maxDur * it }
        }
        return (0 until k).map { i ->
            val lo = (i * candidates.size) / k
            val hi = ((i + 1) * candidates.size) / k
            var best = candidates[lo]
            for (j in lo until hi) {
                if (candidates[j].second > best.second) best = candidates[j]
            }
            best.first
        }
    }

    fun solveAcousticAlignment(
        cues: List<SubtitleCue>,
        wins: List<AcousticWindow>,
        mediaDur: Double = 0.0
    ): AcousticSolveResult {
        if (cues.size < 20 || wins.size < 2) return AcousticSolveResult(ok = false, locked = false)
        val clean = extractSpeechCuesForAlign(cues)
        val src = if (clean.size >= 15) clean else cues
        val maxCueEnd = src.lastOrNull()?.end ?: 0.0
        val clampedSec = max(mediaDur, maxCueEnd).coerceIn(10.0, 28_800.0)
        val maskLen = ceil((clampedSec + 400.0) * BIN_HZ).toInt()
        val mask = ByteArray(maskLen)
        for (c in src) {
            val b0 = max(0, floor(c.start * BIN_HZ).toInt())
            val b1 = min(maskLen - 1, ceil(c.end * BIN_HZ).toInt())
            for (b in b0..b1) mask[b] = 1
        }

        val minPosWins = max(2, ceil(wins.size * 0.55).toInt())
        val midSpan = if (wins.size >= 2) (wins.first().start + wins.last().start) * 0.5 else 0.0

        data class DetailEval(val r: Double, val usedWins: Int, val posWins: Int, val spanOk: Boolean)

        fun evalModel(sc: Double, off: Double): DetailEval {
            var sumR = 0.0
            var usedWins = 0
            var posWins = 0
            var firstHalfPos = false
            var secondHalfPos = false
            for (w in wins) {
                val nb = w.env.size
                var s = 0
                var aSum = 0.0
                for (b in 0 until nb) {
                    val mi = (((w.start + (b + 0.5) / BIN_HZ) * sc + off) * BIN_HZ).roundToInt()
                    if (mi in 0 until maskLen && mask[mi].toInt() == 1) {
                        s++
                        aSum += w.env[b]
                    }
                }
                val varS = s - (s * s.toDouble()) / nb
                if (varS >= 6.0 && s >= 8) {
                    val rw = aSum / (w.std * sqrt(varS))
                    sumR += rw
                    usedWins++
                    if (rw >= 0.12) {
                        posWins++
                        if (w.start <= midSpan) firstHalfPos = true
                        if (w.start >= midSpan) secondHalfPos = true
                    }
                }
            }
            if (usedWins < max(2, wins.size / 2)) return DetailEval(-1.0, usedWins, 0, false)
            val spanOk = if (wins.size <= 2) posWins >= 2 else (firstHalfPos && secondHalfPos)
            return DetailEval(sumR / wins.size, usedWins, posWins, spanOk)
        }

        data class ScaleSearch(
            val scale: Double,
            val off: Double,
            val r: Double,
            val posWins: Int,
            val usedWins: Int,
            val spanOk: Boolean,
            val margin: Double
        )

        fun searchScale(sc: Double, step: Double): ScaleSearch {
            val grid = mutableListOf<Pair<Double, Double>>()
            var bestOff = 0.0
            var bestR = -99.0
            var bestDet = DetailEval(-99.0, 0, 0, false)
            var off = -90.0
            while (off <= 90.001) {
                val d = evalModel(sc, off)
                grid.add(off to d.r)
                val eligible = (sc == 1.0) || (d.spanOk && d.posWins >= minPosWins)
                if (eligible && d.r > bestR) {
                    bestR = d.r
                    bestOff = off
                    bestDet = d
                }
                off += step
            }
            var secondR = -99.0
            for ((gOff, gR) in grid) {
                if (abs(gOff - bestOff) >= 2.5 && gR > secondR) secondR = gR
            }
            return ScaleSearch(
                scale = sc,
                off = bestOff,
                r = bestR,
                posWins = bestDet.posWins,
                usedWins = bestDet.usedWins,
                spanOk = bestDet.spanOk,
                margin = bestR - max(0.0, secondR)
            )
        }

        val s1 = searchScale(1.0, 0.25)
        var bestAlt: ScaleSearch? = null
        for (sc in SCALES) {
            if (sc == 1.0) continue
            val alt = searchScale(sc, 0.5)
            if (!alt.spanOk || alt.posWins < minPosWins) continue
            if (bestAlt == null || alt.r > bestAlt.r) bestAlt = alt
        }

        bestAlt = bestAlt?.let { alt ->
            var bfO = alt.off
            var bfD = evalModel(alt.scale, alt.off)
            var o = alt.off - 0.6
            while (o <= alt.off + 0.601) {
                val d = evalModel(alt.scale, o)
                if (d.r > bfD.r) {
                    bfD = d
                    bfO = ((o * 100.0).roundToInt() / 100.0)
                }
                o += 0.05
            }
            alt.copy(
                off = bfO,
                margin = max(0.0, alt.margin + (bfD.r - alt.r)),
                r = bfD.r,
                posWins = bfD.posWins,
                usedWins = bfD.usedWins,
                spanOk = bfD.spanOk
            )
        }

        val isSubtleFps = bestAlt != null && abs(bestAlt.scale - 1.0) < 0.005
        val isExtremeAlt = bestAlt != null && abs(bestAlt.off) > 55.0
        val reqMargin = if (isExtremeAlt) 0.08 else if (isSubtleFps) 0.03 else 0.055
        val altAllowed = bestAlt != null &&
            bestAlt.posWins >= s1.posWins &&
            bestAlt.r >= 0.215 &&
            bestAlt.margin >= 0.045 &&
            (!isExtremeAlt || (bestAlt.posWins >= max(3, ceil(wins.size * 0.75).toInt()) && bestAlt.margin >= 0.06)) &&
            bestAlt.r >= s1.r + reqMargin

        val chosen = if (altAllowed && bestAlt != null) bestAlt else s1

        var fineOff = chosen.off
        var fineDet = evalModel(chosen.scale, chosen.off)
        var o = chosen.off - 0.8
        while (o <= chosen.off + 0.801) {
            val d = evalModel(chosen.scale, o)
            if (d.r > fineDet.r) {
                fineDet = d
                fineOff = ((o * 100.0).roundToInt() / 100.0)
            }
            o += 0.05
        }

        val zeroDet = evalModel(1.0, 0.0)
        val marginVal = ((max(0.0, chosen.margin + (fineDet.r - chosen.r)) * 1000.0).roundToInt() / 1000.0)
        val bestRVal = ((fineDet.r * 1000.0).roundToInt() / 1000.0)
        val isExtremeShift = abs(fineOff) > 55.0
        val unanimousStrong = fineDet.posWins >= wins.size && wins.size >= 4 && marginVal >= 0.055
        val strongHighCov = wins.size >= 6 && fineDet.posWins >= wins.size - 1 && marginVal >= 0.055 && fineDet.spanOk
        val reqR = when {
            isExtremeShift -> 0.265
            unanimousStrong -> 0.19
            strongHighCov -> 0.215
            else -> 0.235
        }
        val reqMarginLock = if (isExtremeShift) 0.055 else 0.04
        var locked = wins.size >= 3 &&
            bestRVal >= reqR &&
            marginVal >= reqMarginLock &&
            fineDet.posWins >= minPosWins &&
            fineDet.spanOk

        // Piecewise commercial act-break detection
        var piecewiseSegments: List<SubtitlePiecewiseSegment>? = null
        var isPiecewise = false
        var outBestR = bestRVal
        if (wins.size >= 4 && abs(chosen.scale - 1.0) < 0.0005) {
            fun evalWinOff(w: AcousticWindow, off: Double): Double {
                val nb = w.env.size
                var s = 0
                var aSum = 0.0
                for (b in 0 until nb) {
                    val mi = ((w.start + (b + 0.5) / BIN_HZ + off) * BIN_HZ).roundToInt()
                    if (mi in 0 until maskLen && mask[mi].toInt() == 1) {
                        s++
                        aSum += w.env[b]
                    }
                }
                val varS = s - (s * s.toDouble()) / nb
                return if (varS >= 10.0 && s >= 12) (aSum / (w.std * sqrt(varS))) else -1.0
            }

            data class WinFit(val w: AcousticWindow, val rg: Double, val fO: Double, val fR: Double, val divergent: Boolean)

            val perWin = wins.map { w ->
                val rg = evalWinOff(w, fineOff)
                var bO = fineOff
                var bR = -99.0
                val gList = mutableListOf<Pair<Double, Double>>()
                var curO = fineOff - 9.0
                while (curO <= fineOff + 9.001) {
                    val r = evalWinOff(w, curO)
                    gList.add(curO to r)
                    if (r > bR) { bR = r; bO = curO }
                    curO += 0.2
                }
                var sR = -99.0
                for ((go, gr) in gList) {
                    if (abs(go - bO) >= 2.5 && gr > sR) sR = gr
                }
                var fO = bO
                var fR = bR
                var fScan = bO - 0.6
                while (fScan <= bO + 0.601) {
                    val r = evalWinOff(w, fScan)
                    if (r > fR) { fR = r; fO = (fScan * 100.0).roundToInt() / 100.0 }
                    fScan += 0.05
                }
                val lm = fR - max(0.0, sR)
                val divergent = fR >= 0.34 && lm >= 0.08 &&
                    abs(fO - fineOff) in 0.8..8.5 &&
                    (fR - max(0.0, rg)) >= 0.12
                WinFit(w, rg, fO, fR, divergent)
            }

            if (perWin.count { it.divergent } >= 2) {
                val trustOff = perWin.map { if (it.divergent) it.fO else fineOff }
                val pwR = perWin.indices.sumOf { i ->
                    if (trustOff[i] == fineOff) perWin[i].rg else perWin[i].fR
                } / perWin.size
                if (pwR >= max(0.32, bestRVal + 0.06)) {
                    fun buildGapSplit(tStart: Double, tEnd: Double): Double {
                        val mid = (tStart + tEnd) * 0.5
                        var bestSplit = mid
                        var bestScore = -1.0
                        for (ci in 0 until src.size - 1) {
                            val gStart = src[ci].end
                            val gEnd = src[ci + 1].start
                            val gap = gEnd - gStart
                            val gMid = (gStart + gEnd) * 0.5
                            if (gap >= 1.5 && gMid in tStart..tEnd) {
                                val distPen = abs(gMid - mid) / max(60.0, (tEnd - tStart) * 0.5)
                                val sc = gap - distPen
                                if (sc > bestScore) { bestScore = sc; bestSplit = gMid }
                            }
                        }
                        return bestSplit
                    }

                    data class RawSeg(val mid: Double, var midEnd: Double, var off: Double)
                    val merged = mutableListOf(
                        RawSeg(perWin[0].w.start + perWin[0].w.dur * 0.5, perWin[0].w.start + perWin[0].w.dur * 0.5, trustOff[0])
                    )
                    for (i in 1 until perWin.size) {
                        val mid = perWin[i].w.start + perWin[i].w.dur * 0.5
                        val prev = merged.last()
                        if (abs(trustOff[i] - prev.off) < 0.45) {
                            prev.off = (((prev.off + trustOff[i]) * 0.5) * 100.0).roundToInt() / 100.0
                            prev.midEnd = mid
                        } else {
                            merged.add(RawSeg(mid, mid, trustOff[i]))
                        }
                    }
                    if (merged.size >= 2) {
                        piecewiseSegments = merged.mapIndexed { idx, m ->
                            val untilSec = if (idx == merged.lastIndex) 1e9 else buildGapSplit(m.midEnd, merged[idx + 1].mid)
                            val tf = acousticToBakeTransform(1.0, m.off)
                            SubtitlePiecewiseSegment(untilSec, tf.first, tf.second, m.off)
                        }
                        isPiecewise = true
                        locked = true
                        outBestR = (pwR * 1000.0).roundToInt() / 1000.0
                    }
                }
            }
        }

        return AcousticSolveResult(
            ok = true,
            locked = locked,
            isPiecewise = isPiecewise,
            piecewiseSegments = piecewiseSegments,
            bestOffset = fineOff,
            bestScale = (chosen.scale * 100000.0).roundToInt() / 100000.0,
            bestR = outBestR,
            zeroR = (zeroDet.r * 1000.0).roundToInt() / 1000.0,
            margin = marginVal,
            bins = wins.sumOf { it.env.size }
        )
    }

    fun solveLiveRingAlignment(
        rawCues: List<SubtitleCue>,
        ring: List<LiveAcousticSample>,
        appliedSyncOffset: Double = 0.0
    ): AcousticSolveResult {
        if (rawCues.size < 20 || ring.size < 160) return AcousticSolveResult(ok = false, locked = false)
        val runs = mutableListOf<List<LiveAcousticSample>>()
        var cur = mutableListOf(ring[0])
        for (i in 1 until ring.size) {
            val prev = ring[i - 1]
            val next = ring[i]
            if (next.tSec >= prev.tSec && next.tSec - prev.tSec <= 0.45) {
                cur.add(next)
            } else {
                if (cur.size >= 40) runs.add(cur)
                cur = mutableListOf(next)
            }
        }
        if (cur.size >= 40) runs.add(cur)

        data class LiveWin(val run: List<LiveAcousticSample>, val env: FloatArray, val std: Float)
        val windows = mutableListOf<LiveWin>()
        var totalBins = 0
        for (r in runs) {
            val rms = FloatArray(r.size) { r[it].rms }
            val (env, std) = normalizeRmsToSpeechEnv(rms)
            if (std > 1e-4f) {
                windows.add(LiveWin(r, env, std))
                totalBins += r.size
            }
        }
        if (totalBins < 150 || windows.isEmpty()) return AcousticSolveResult(ok = false, locked = false)

        val clean = extractSpeechCuesForAlign(rawCues)
        val src = if (clean.size >= 15) clean else rawCues
        val maxCueEnd = src.lastOrNull()?.end ?: 0.0
        val maxT = max(maxCueEnd, (ring.lastOrNull()?.tSec ?: 0.0) + abs(appliedSyncOffset)).coerceIn(10.0, 28_800.0)
        val maskLen = ceil((maxT + 200.0) * BIN_HZ).toInt()
        val mask = ByteArray(maskLen)
        for (c in src) {
            val b0 = max(0, floor(c.start * BIN_HZ).toInt())
            val b1 = min(maskLen - 1, ceil(c.end * BIN_HZ).toInt())
            for (b in b0..b1) mask[b] = 1
        }

        fun evalOff(off: Double): Double {
            var weightedSum = 0.0
            var totalW = 0
            var totalS = 0
            for (w in windows) {
                val nb = w.run.size
                var s = 0
                var aSum = 0.0
                for (b in 0 until nb) {
                    val mi = ((w.run[b].tSec + appliedSyncOffset + off) * BIN_HZ).roundToInt()
                    if (mi in 0 until maskLen && mask[mi].toInt() == 1) {
                        s++
                        aSum += w.env[b]
                    }
                }
                val varS = s - (s * s.toDouble()) / nb
                if (varS >= 14.0 && s >= 16) {
                    val r = aSum / (w.std * sqrt(varS))
                    weightedSum += r * nb
                    totalW += nb
                    totalS += s
                }
            }
            return if (totalW >= 180 && totalS >= 24) weightedSum / totalW else -1.0
        }

        val grid = mutableListOf<Pair<Double, Double>>()
        var bestOff = 0.0
        var bestR = -99.0
        var off = -45.0
        while (off <= 45.001) {
            val r = evalOff(off)
            grid.add(off to r)
            if (r > bestR) { bestR = r; bestOff = off }
            off += 0.25
        }
        var secondR = -99.0
        for ((go, gr) in grid) {
            if (abs(go - bestOff) >= 2.5 && gr > secondR) secondR = gr
        }
        var fineOff = bestOff
        var fineR = bestR
        var scan = bestOff - 0.8
        while (scan <= bestOff + 0.801) {
            val r = evalOff(scan)
            if (r > fineR) {
                fineR = r
                fineOff = (scan * 100.0).roundToInt() / 100.0
            }
            scan += 0.05
        }
        val zeroR = evalOff(0.0)
        val marginVal = ((max(0.0, fineR - max(0.0, secondR)) * 1000.0).roundToInt() / 1000.0)
        val bestRVal = ((fineR * 1000.0).roundToInt() / 1000.0)
        val zeroOk = zeroR > -0.5
        val liveLocked = if (zeroOk) {
            bestRVal >= 0.30 && marginVal >= 0.070 && (bestRVal - max(0.0, zeroR)) >= 0.07 && totalBins >= 210
        } else {
            bestRVal >= 0.36 && marginVal >= 0.090 && totalBins >= 260
        }

        return AcousticSolveResult(
            ok = true,
            locked = liveLocked,
            bestOffset = fineOff,
            bestScale = 1.0,
            bestR = bestRVal,
            zeroR = ((zeroR * 1000.0).roundToInt() / 1000.0),
            margin = marginVal,
            bins = totalBins
        )
    }

    /**
     * Tier 1: Fetch HLS master -> media playlist, decode up to 5 dialogue-dense segment groups
     * via Android MediaExtractor + MediaCodec, extract 380-2800Hz speech envelopes, and solve.
     */
    suspend fun runTier1HlsSync(
        masterUrl: String,
        headers: Map<String, String>,
        cues: List<SubtitleCue>,
        cacheKey: String = masterUrl,
        forceFresh: Boolean = false,
        anchorTimeSec: Double = -1.0
    ): AcousticSolveResult? = withContext(Dispatchers.IO) {
        try {
            if (!forceFresh) {
                acousticWindowCache[cacheKey]?.let { (dur, cachedWins) ->
                    if (cachedWins.size >= 3) {
                        return@withContext solveAcousticAlignment(cues, cachedWins, dur)
                    }
                }
            }
            val masterTxt = runCatching { http.getText(masterUrl, headers = headers, timeoutMs = 6500L) }.getOrNull()
                ?: return@withContext null
            val masterPl = parseHlsPlaylist(masterTxt, masterUrl)
            val mediaPl: ParsedHls = if (masterPl.isMaster) {
                val candUrls = mutableListOf<String>()
                masterPl.audioTracks.firstOrNull { it.isDef && !Regex("fr|es|de|ru|hi|ita|por", RegexOption.IGNORE_CASE).containsMatchIn(it.lang) }
                    ?.let { candUrls.add(it.url) }
                masterPl.audioTracks.forEach { if (it.url !in candUrls) candUrls.add(it.url) }
                masterPl.variants.forEach { if (it.url !in candUrls) candUrls.add(it.url) }
                var found: ParsedHls? = null
                for (u in candUrls.take(3)) {
                    val txt = runCatching { http.getText(u, headers = headers, timeoutMs = 5500L) }.getOrNull() ?: continue
                    val parsed = parseHlsPlaylist(txt, u)
                    if (parsed.segments.size >= 4 && !parsed.unsupportedKey && parsed.totalDur >= 90.0) {
                        found = parsed
                        break
                    }
                }
                found ?: return@withContext null
            } else {
                if (masterPl.segments.size < 4 || masterPl.unsupportedKey || masterPl.totalDur < 90.0) {
                    return@withContext null
                }
                masterPl
            }

            val centers = pickDialogueCenters(cues, mediaPl.totalDur, k = 6).toMutableList()
            if (anchorTimeSec > 12.0 && anchorTimeSec < mediaPl.totalDur - 20.0 && centers.none { kotlin.math.abs(it - anchorTimeSec) < 28.0 }) {
                centers.add(0, anchorTimeSec)
            }
            val decodeGate = Semaphore(2)
            val windows = coroutineScope {
                centers.map { cSec ->
                    async(Dispatchers.IO) {
                        decodeGate.withPermit {
                            runCatching { decodeHlsSegmentWindow(mediaPl, cSec, headers) }.getOrNull()
                        }
                    }
                }.awaitAll().filterNotNull().sortedBy { it.start }
            }
            if (windows.size < 3) return@withContext null
            if (acousticWindowCache.size > 8) acousticWindowCache.clear()
            acousticWindowCache[cacheKey] = mediaPl.totalDur to windows
            solveAcousticAlignment(cues, windows, mediaPl.totalDur)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseHlsPlaylist(text: String, baseUrl: String): ParsedHls {
        val base = runCatching { URI(baseUrl) }.getOrNull()
        fun resolveU(u: String): String = runCatching { base?.resolve(u)?.toString() ?: u }.getOrDefault(u)

        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val audioTracks = mutableListOf<HlsAudioTrack>()
        val variants = mutableListOf<HlsVariant>()

        for (i in lines.indices) {
            val l = lines[i]
            if (l.startsWith("#EXT-X-MEDIA:") && l.contains("TYPE=AUDIO", ignoreCase = true)) {
                val lang = Regex("""LANGUAGE="([^"]+)"""").find(l)?.groupValues?.get(1) ?: ""
                val name = Regex("""NAME="([^"]+)"""").find(l)?.groupValues?.get(1) ?: ""
                val isDef = l.contains("DEFAULT=YES", ignoreCase = true)
                val uri = Regex("""URI="([^"]+)"""").find(l)?.groupValues?.get(1) ?: ""
                if (uri.isNotEmpty()) audioTracks.add(HlsAudioTrack(lang, name, isDef, resolveU(uri)))
            } else if (l.startsWith("#EXT-X-STREAM-INF:")) {
                val h = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE).find(l)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val bw = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE).find(l)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val next = lines.getOrNull(i + 1)
                if (!next.isNullOrEmpty() && !next.startsWith("#")) {
                    variants.add(HlsVariant(h, bw, resolveU(next)))
                }
            }
        }
        if (variants.isNotEmpty()) {
            variants.sortWith(compareBy<HlsVariant> { it.height }.thenBy { it.bw })
            return ParsedHls(isMaster = true, variants = variants, audioTracks = audioTracks)
        }

        val segments = mutableListOf<HlsSegment>()
        var dur = 0.0
        var t = 0.0
        var mapUri: String? = null
        var keyInfo: HlsKeyInfo? = null
        var mediaSeq = 0
        var discId = 0
        var pendingRangeHeader: String? = null
        var lastByteRangeEnd = -1L
        var unsupportedKey = false

        for (l in lines) {
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> mediaSeq = l.substringAfter(':').trim().toIntOrNull() ?: 0
                l.startsWith("#EXT-X-DISCONTINUITY") -> discId++
                l.startsWith("#EXT-X-MAP:") -> {
                    val m = Regex("""URI="([^"]+)"""").find(l)
                    if (m != null) mapUri = resolveU(m.groupValues[1])
                }
                l.startsWith("#EXT-X-KEY:") -> {
                    val method = Regex("""METHOD=([^,\s]+)""", RegexOption.IGNORE_CASE).find(l)?.groupValues?.get(1)?.uppercase() ?: "NONE"
                    if (method == "NONE") {
                        keyInfo = null
                    } else {
                        if (method != "AES-128") unsupportedKey = true
                        val uri = Regex("""URI="([^"]+)"""").find(l)?.groupValues?.get(1)?.let { resolveU(it) } ?: ""
                        val iv = Regex("""IV=(0x[0-9a-fA-F]+|[0-9a-fA-F]+)""", RegexOption.IGNORE_CASE).find(l)?.groupValues?.get(1) ?: ""
                        keyInfo = HlsKeyInfo(method, uri, iv)
                    }
                }
                l.startsWith("#EXT-X-BYTERANGE:") -> {
                    val spec = l.substringAfter(':').trim()
                    val len = spec.substringBefore('@').toLongOrNull() ?: 0L
                    if (len > 0L) {
                        val off = if (spec.contains('@')) {
                            spec.substringAfter('@').toLongOrNull() ?: (lastByteRangeEnd + 1L)
                        } else {
                            lastByteRangeEnd + 1L
                        }
                        val end = off + len - 1L
                        lastByteRangeEnd = end
                        pendingRangeHeader = "bytes=$off-$end"
                    }
                }
                l.startsWith("#EXTINF:") -> dur = l.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                !l.startsWith("#") -> {
                    segments.add(HlsSegment(resolveU(l), t, dur, mapUri, keyInfo, mediaSeq + segments.size, discId, pendingRangeHeader))
                    pendingRangeHeader = null
                    t += dur
                    dur = 0.0
                }
            }
        }
        return ParsedHls(isMaster = false, segments = segments, totalDur = t, unsupportedKey = unsupportedKey)
    }

    private suspend fun decodeHlsSegmentWindow(
        mediaPl: ParsedHls,
        cSec: Double,
        headers: Map<String, String>
    ): AcousticWindow? {
        val idx0 = mediaPl.segments.indexOfFirst { it.start + it.duration >= cSec }
        if (idx0 < 0) return null
        val baseDisc = mediaPl.segments[idx0].discId
        val baseMap = mediaPl.segments[idx0].mapUri
        val group = mutableListOf<HlsSegment>()
        var dAcc = 0.0
        var k = idx0
        while (k < mediaPl.segments.size && dAcc < 26.0 && group.size < 4) {
            val s = mediaPl.segments[k]
            if (s.discId != baseDisc || s.mapUri != baseMap) break
            group.add(s)
            dAcc += s.duration
            k++
        }
        if (group.isEmpty()) return null

        val ext = if (baseMap != null) ".mp4" else ".aac"
        val tempFile = File.createTempFile("acoustic_", ext, cacheDir)
        var bytesWritten = 0L
        try {
            BufferedOutputStream(FileOutputStream(tempFile), 32 * 1024).use { fos ->
                if (baseMap != null) {
                    val mapBytes = http.smartRequest(baseMap, headers = headers, timeoutMs = 5500L, maxBytes = 1024 * 1024).body
                    fos.write(mapBytes)
                    bytesWritten += mapBytes.size
                }
                val aesKeyCache = HashMap<String, ByteArray>()
                for (sg in group) {
                    val segHdrs = if (sg.byteRange != null) headers + mapOf("Range" to sg.byteRange) else headers
                    val resp = http.smartRequest(sg.url, headers = segHdrs, timeoutMs = 6800L, maxBytes = 6 * 1024 * 1024)
                    if (resp.status !in 200..299 || resp.body.size < 64) break
                    var bytes = resp.body
                    if (sg.keyInfo != null && sg.keyInfo.method == "AES-128" && sg.keyInfo.uri.isNotEmpty()) {
                        val rawKey = aesKeyCache[sg.keyInfo.uri] ?: run {
                            val fetched = http.smartRequest(sg.keyInfo.uri, headers = headers, timeoutMs = 5500L, maxBytes = 1024).body
                            if (fetched.size == 16) aesKeyCache[sg.keyInfo.uri] = fetched
                            fetched
                        }
                        if (rawKey.size != 16) break
                        bytes = decryptAes128(bytes, rawKey, sg.keyInfo.ivHex, sg.seq)
                    }
                    if (sg.mapUri != null) {
                        fos.write(bytes)
                        bytesWritten += bytes.size
                    } else {
                        val es = extractAudioFromSegment(bytes) ?: break
                        fos.write(es)
                        bytesWritten += es.size
                    }
                }
            }
            if (bytesWritten < 128L) return null
            val (rms, durSec) = decodeAudioToSpeechRms(tempFile.absolutePath) ?: return null
            if (rms.size < 30 || durSec < 3.0) return null
            val (env, std) = normalizeRmsToSpeechEnv(rms)
            if (std <= 1e-4f) return null
            return AcousticWindow(group.first().start, durSec, env, std)
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun decryptAes128(data: ByteArray, keyBytes: ByteArray, ivHex: String, seq: Int): ByteArray {
        val iv = ByteArray(16)
        if (ivHex.isNotBlank()) {
            val clean = ivHex.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
            for (i in 0 until 16) {
                iv[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } else {
            var n = seq
            for (i in 15 downTo 8) {
                iv[i] = (n and 0xFF).toByte()
                n = n ushr 8
            }
        }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    private fun extractAudioFromSegment(u8: ByteArray): ByteArray? {
        if (u8.size < 32) return null
        var startOff = 0
        if (u8.size > 10 && u8[0].toInt() == 0x49 && u8[1].toInt() == 0x44 && u8[2].toInt() == 0x33) {
            val id3Len = ((u8[6].toInt() and 0x7f) shl 21) or
                ((u8[7].toInt() and 0x7f) shl 14) or
                ((u8[8].toInt() and 0x7f) shl 7) or
                (u8[9].toInt() and 0x7f)
            if (10 + id3Len < u8.size) startOff = 10 + id3Len
        }
        val work = if (startOff > 0) u8.copyOfRange(startOff, u8.size) else u8
        if (work.size > 16 && (work[0].toInt() and 0xFF) == 0xFF && (work[1].toInt() and 0xF6) == 0xF0) {
            val fl = ((work[3].toInt() and 0x03) shl 11) or ((work[4].toInt() and 0xFF) shl 3) or ((work[5].toInt() and 0xE0) ushr 5)
            if (fl > 7 && fl + 1 < work.size && (work[fl].toInt() and 0xFF) == 0xFF && (work[fl + 1].toInt() and 0xF6) == 0xF0) {
                return work
            }
        }

        // MPEG-TS demux for elementary audio PES
        var tsStart = -1
        for (i in 0 until min(4096, u8.size - 376)) {
            if ((u8[i].toInt() and 0xFF) == 0x47 && (u8[i + 188].toInt() and 0xFF) == 0x47 && (u8[i + 376].toInt() and 0xFF) == 0x47) {
                tsStart = i; break
            }
        }
        if (tsStart < 0) return null

        val pidStreams = HashMap<Int, Pair<Boolean, ByteArrayOutputStream>>()
        val audActive = HashMap<Int, Boolean>()
        val pmtPids = HashSet<Int>()
        val pmtAudioPids = HashSet<Int>()

        var pos = tsStart
        while (pos + 188 <= u8.size) {
            if ((u8[pos].toInt() and 0xFF) != 0x47) {
                var rs = -1
                for (j in pos until min(pos + 512, u8.size - 188)) {
                    if ((u8[j].toInt() and 0xFF) == 0x47 && (u8[j + 188].toInt() and 0xFF) == 0x47) { rs = j; break }
                }
                if (rs < 0) break
                pos = rs
            }
            val pusi = (u8[pos + 1].toInt() and 0x40) != 0
            val pid = ((u8[pos + 1].toInt() and 0x1F) shl 8) or (u8[pos + 2].toInt() and 0xFF)
            val afc = (u8[pos + 3].toInt() and 0x30) ushr 4
            if (afc == 0 || afc == 2) { pos += 188; continue }
            val off = if (afc == 3) 5 + (u8[pos + 4].toInt() and 0xFF) else 4
            if (off >= 188) { pos += 188; continue }

            if (pid == 0 && pusi) {
                val sec = pos + off + 1 + (u8[pos + off].toInt() and 0xFF)
                if (sec + 12 < pos + 188 && (u8[sec].toInt() and 0xFF) == 0) {
                    val sl = ((u8[sec + 1].toInt() and 0x0F) shl 8) or (u8[sec + 2].toInt() and 0xFF)
                    var p = sec + 8
                    val end = min(pos + 188, sec + 3 + sl - 4)
                    while (p + 4 <= end) {
                        if (((u8[p].toInt() and 0xFF) shl 8) or (u8[p + 1].toInt() and 0xFF) != 0) {
                            pmtPids.add(((u8[p + 2].toInt() and 0x1F) shl 8) or (u8[p + 3].toInt() and 0xFF))
                        }
                        p += 4
                    }
                }
                pos += 188; continue
            }

            if (pid in pmtPids && pusi) {
                val sec = pos + off + 1 + (u8[pos + off].toInt() and 0xFF)
                if (sec + 12 < pos + 188 && (u8[sec].toInt() and 0xFF) == 2) {
                    val sl = ((u8[sec + 1].toInt() and 0x0F) shl 8) or (u8[sec + 2].toInt() and 0xFF)
                    var p = sec + 12 + (((u8[sec + 10].toInt() and 0x0F) shl 8) or (u8[sec + 11].toInt() and 0xFF))
                    val end = min(pos + 188, sec + 3 + sl - 4)
                    while (p + 5 <= end) {
                        val st = u8[p].toInt() and 0xFF
                        val ep = ((u8[p + 1].toInt() and 0x1F) shl 8) or (u8[p + 2].toInt() and 0xFF)
                        val eil = ((u8[p + 3].toInt() and 0x0F) shl 8) or (u8[p + 4].toInt() and 0xFF)
                        if (st in setOf(0x0F, 0x03, 0x04, 0x11)) pmtAudioPids.add(ep)
                        p += 5 + eil
                    }
                }
                pos += 188; continue
            }

            var payStart = pos + off
            val payEnd = pos + 188
            if (pusi && payStart + 9 <= payEnd &&
                u8[payStart].toInt() == 0 && u8[payStart + 1].toInt() == 0 && u8[payStart + 2].toInt() == 1
            ) {
                val streamId = u8[payStart + 3].toInt() and 0xFF
                val isAud = streamId in 0xC0..0xDF
                audActive[pid] = isAud
                val pesHdrLen = 9 + (u8[payStart + 8].toInt() and 0xFF)
                payStart = min(payEnd, payStart + pesHdrLen)
            }
            if (audActive[pid] == true && payStart < payEnd) {
                val pair = pidStreams.getOrPut(pid) { true to ByteArrayOutputStream() }
                pair.second.write(u8, payStart, payEnd - payStart)
            }
            pos += 188
        }

        val chosen = pmtAudioPids.firstOrNull { (pidStreams[it]?.second?.size() ?: 0) > 0 }
            ?: pidStreams.maxByOrNull { it.value.second.size() }?.key
            ?: return null
        val bytes = pidStreams[chosen]?.second?.toByteArray() ?: return null
        if (bytes.size < 16) return null

        // Snap to first valid ADTS or MP3 sync frame (reject non-AAC/MP3 payloads)
        var trim = -1
        for (i in 0 until min(bytes.size - 7, 4096)) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xF6) == 0xF0) {
                val fl = ((bytes[i + 3].toInt() and 0x03) shl 11) or ((bytes[i + 4].toInt() and 0xFF) shl 3) or ((bytes[i + 5].toInt() and 0xE0) ushr 5)
                if (fl > 7 && i + fl + 1 < bytes.size &&
                    (bytes[i + fl].toInt() and 0xFF) == 0xFF && (bytes[i + fl + 1].toInt() and 0xF6) == 0xF0
                ) {
                    trim = i; break
                }
            } else if (b0 == 0xFF && (b1 and 0xE0) == 0xE0 && (b1 and 0x06) != 0) {
                trim = i; break
            }
        }
        if (trim < 0) return null
        return if (trim > 0) bytes.copyOfRange(trim, bytes.size) else bytes
    }

    private fun decodeAudioToSpeechRms(path: String): Pair<FloatArray, Double>? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    trackIdx = i; format = fmt; break
                }
            }
            if (trackIdx < 0 || format == null) return null
            extractor.selectTrack(trackIdx)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var sr = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            var ch = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2

            val hp = EnigmaAudioProcessor.Biquad()
            val lp = EnigmaAudioProcessor.Biquad()
            var step = 1
            fun configureFilters(sampleRate: Int) {
                val safeSr = max(8000, sampleRate)
                hp.setHighPass(safeSr.toDouble(), 380.0, 0.7071)
                lp.setLowPass(safeSr.toDouble(), 2800.0, 0.7071)
                step = max(1, (safeSr.toDouble() / BIN_HZ).roundToInt())
            }
            configureFilters(sr)

            var codec: MediaCodec? = null
            var codecStarted = false

            val info = MediaCodec.BufferInfo()
            var bins = FloatArray(512)
            var binCount = 0
            var binEnergy = 0.0
            var binSamples = 0
            var totalFrames = 0L
            var inputDone = false
            var outputDone = false

            val deadlineMs = System.currentTimeMillis() + 6500L
            try {
                val activeCodec = MediaCodec.createDecoderByType(mime)
                codec = activeCodec
                activeCodec.configure(format, null, null, 0)
                activeCodec.start()
                codecStarted = true
                while (!outputDone && System.currentTimeMillis() < deadlineMs) {
                    if (!inputDone) {
                        val inIdx = activeCodec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = activeCodec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                val sz = extractor.readSampleData(inBuf, 0)
                                if (sz < 0) {
                                    activeCodec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    activeCodec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    var draining = true
                    while (draining && !outputDone && System.currentTimeMillis() < deadlineMs) {
                        val outIdx = activeCodec.dequeueOutputBuffer(info, 5_000)
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val outFmt = activeCodec.outputFormat
                                val nextSr = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sr
                                if (nextSr != sr) {
                                    sr = nextSr
                                    configureFilters(sr)
                                    binEnergy = 0.0
                                    binSamples = 0
                                }
                                if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) ch = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                            outIdx >= 0 -> {
                                val outBuf = activeCodec.getOutputBuffer(outIdx)
                                if (outBuf != null && info.size > 0) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    val sb = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                    val c = max(1, ch)
                                    val frames = sb.remaining() / c
                                    for (f in 0 until frames) {
                                        var sum = 0f
                                        for (k in 0 until c) sum += sb.get() / 32768f
                                        val filtered = lp.process(hp.process((sum / c).toDouble()))
                                        binEnergy += filtered * filtered
                                        binSamples++
                                        totalFrames++
                                        if (binSamples >= step) {
                                            if (binCount >= bins.size) bins = bins.copyOf(bins.size * 2)
                                            bins[binCount++] = sqrt(binEnergy / step).toFloat()
                                            binEnergy = 0.0
                                            binSamples = 0
                                        }
                                    }
                                }
                                activeCodec.releaseOutputBuffer(outIdx, false)
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    outputDone = true
                                }
                            }
                            else -> draining = false
                        }
                    }
                }
            } finally {
                if (codecStarted) runCatching { codec?.stop() }
                runCatching { codec?.release() }
            }

            if (binCount < 30) return null
            val dur = if (sr > 0) totalFrames.toDouble() / sr.toDouble() else 0.0
            return bins.copyOf(binCount) to dur
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { extractor.release() }
        }
    }
}
