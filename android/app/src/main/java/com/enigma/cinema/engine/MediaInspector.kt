package com.enigma.cinema.engine

import java.net.URI

data class TsAudioStream(val pid: Int, val stype: Int, val lang: String)
data class TsVideoStream(val pid: Int, val stype: Int, val lang: String)
data class MpegTsInspectResult(
    val isTs: Boolean,
    val audioStreams: List<TsAudioStream> = emptyList(),
    val videoStreams: List<TsVideoStream> = emptyList(),
    val dims: Pair<Int, Int>? = null
)

data class ContainerAudioTrack(
    val flagDefault: Boolean,
    val codec: String,
    val lang: String,
    val bcp47: String,
    val iso1: String,
    val name: String
)

/**
 * Binary container/playlist inspector and audio/language classifier.
 * 1:1 port of ENIGMA `lib/doh.js` & `lib/providers.js` inspection utilities:
 * - MPEG-TS PAT/PMT parser + H.264 SPS Annex-B resolution parser + decoy image prefix stripper
 * - MPEG-TS in-band audio PID filter (`filterMpegTsAudioPids`)
 * - Matroska/MKV EBML `Tracks` parser
 * - ISOBMFF MP4 `moov -> trak -> mdia` parser
 * - Original-audio vs foreign dub detection
 */
object MediaInspector {

    val TS_AUDIO_STREAM_TYPES = setOf(0x03, 0x04, 0x0F, 0x11, 0x81, 0x82, 0x83, 0x86, 0x87)
    val TS_VIDEO_STREAM_TYPES = setOf(0x01, 0x02, 0x10, 0x1B, 0x24)

    val ORIG_AUDIO_ALIASES: Map<String, Set<String>> = mapOf(
        "ja" to setOf("ja", "jp", "jpn", "jap", "japanese", "nippon", "jepang", "japonais", "日本語"),
        "ko" to setOf("ko", "kr", "kor", "korean", "korea", "coreen", "한국어"),
        "zh" to setOf("zh", "cn", "chi", "zho", "cmn", "yue", "chinese", "mandarin", "cantonese", "mand", "中文"),
        "en" to setOf("en", "eng", "english", "inggris", "anglais", "us", "uk"),
        "id" to setOf("id", "in", "ind", "indonesian", "indonesia", "indo", "bahasa"),
        "hi" to setOf("hi", "hin", "hindi"),
        "th" to setOf("th", "tha", "thai", "thailand"),
        "fr" to setOf("fr", "fre", "fra", "french", "francais", "français"),
        "es" to setOf("es", "spa", "esp", "spanish", "espanol", "español", "castellano", "latino"),
        "de" to setOf("de", "ger", "deu", "german", "deutsch", "allemand"),
        "it" to setOf("it", "ita", "italian", "italiano", "italien"),
        "ru" to setOf("ru", "rus", "russian", "russe"),
        "pt" to setOf("pt", "por", "portuguese", "dublado", "portugais"),
        "tr" to setOf("tr", "tur", "turkish", "turc"),
        "ar" to setOf("ar", "ara", "arabic", "arabe"),
        "pl" to setOf("pl", "pol", "polish"),
        "nl" to setOf("nl", "dut", "nld", "dutch", "nederlands"),
        "sv" to setOf("sv", "swe", "swedish", "svenska"),
        "vi" to setOf("vi", "vie", "vietnamese"),
        "tl" to setOf("tl", "tgl", "fil", "tagalog", "filipino")
    )

    val ISO_639_2_TO_1 = mapOf(
        "jpn" to "ja", "jap" to "ja", "kor" to "ko", "chi" to "zh", "zho" to "zh",
        "cmn" to "zh", "yue" to "zh", "eng" to "en", "ind" to "id", "msa" to "ms",
        "may" to "ms", "hin" to "hi", "tam" to "ta", "tel" to "te", "tha" to "th",
        "vie" to "vi", "fre" to "fr", "fra" to "fr", "spa" to "es", "ger" to "de",
        "deu" to "de", "ita" to "it", "rus" to "ru", "por" to "pt", "tur" to "tr",
        "ara" to "ar", "pol" to "pl", "ukr" to "uk", "dut" to "nl", "nld" to "nl",
        "swe" to "sv", "fil" to "tl", "tgl" to "tl"
    )

    val JUNK_URL_RE = Regex("(?:hubcloud|hubdrive|gdflix|vcloud\\.lol|ouo\\.io|shrink|shorturl|linkvertise|\\.html?(?:[?#]|$))", RegexOption.IGNORE_CASE)
    val DUB_URL_RE = Regex("(?:\\/tran-audio\\/|\\/dub(?:bed)?\\/|[._-]dubbed[._-])", RegexOption.IGNORE_CASE)
    val HINDI_FIRST_RE = Regex("\\b(hindi|hin|tamil|tam|telugu|tel|malayalam|mal|kannada|kan|bengali|ben|punjabi|marathi|bhojpuri|desi)\\b", RegexOption.IGNORE_CASE)
    val DUAL_AUDIO_RE = Regex("\\b(dual[\\s._-]*audio|multi[\\s._-]*audio|multi[\\s._-]*lang(?:uage)?)\\b|\\b(?:dual|multi)\\b(?![\\s._-]*(?:sub|subs|subtitle|subtitles))", RegexOption.IGNORE_CASE)
    val ENG_DUB_RE = Regex("\\b(eng(?:lish)?[\\s._-]*dub|dubbed[\\s._-]*en(?:g)?|english[\\s._-]*audio|\\[dub(?:\\s+en)?\\]|\\(dub\\))\\b", RegexOption.IGNORE_CASE)
    val AC3_CODEC_RE = Regex("\\b(ac-?3|e-?ac-?3|ddp\\d|dd5\\.?1|dts(?:-?hd)?|truehd|atmos)\\b|dd\\+", RegexOption.IGNORE_CASE)
    val FOREIGN_TORRENT_RE = Regex("\\b(dual[\\s.-]*lat|latino|castellano|cinecalidad|spanish|espanol|french|francais|vostfr|truefrench|vff|vfq|italian|german|deutsch|russian|polish|portuguese|dublado|turkish|arabic|tagalog|dvo|mvo|avo|softbox)\\b|(?:\\b|\\[)vf(?:\\]|\\b)|(?:\\.|\\[|\\b)(?:rus|ukr|ita|ger|spa|fre|por)(?:\\.|\\]|\\b(?=[\\s._-]*(?:eng|sub|dub|ac3|aac|dts)))|🇷🇺", RegexOption.IGNORE_CASE)

    private val FOREIGN_LANG_MAP = listOf(
        "es" to Regex("\\b(dual[\\s.-]*lat|latino|castellano|cinecalidad|spanish|espanol)\\b|(?:\\.|\\[|\\b)spa(?:\\.|\\]|\\b(?=[\\s._-]*(?:eng|sub|dub|ac3|aac|dts)))", RegexOption.IGNORE_CASE),
        "fr" to Regex("\\b(french|francais|truefrench|vff|vfq)\\b|(?:\\b|\\[)vf(?:\\]|\\b)|(?:\\.|\\[|\\b)fre(?:\\.|\\]|\\b(?=[\\s._-]*(?:eng|sub|dub|ac3|aac|dts)))", RegexOption.IGNORE_CASE),
        "it" to Regex("\\b(italian|italiano)\\b|(?:\\.|\\[|\\b)ita(?:\\.|\\]|\\b(?=[\\s._-]*(?:eng|sub|dub|ac3|aac|dts)))", RegexOption.IGNORE_CASE),
        "de" to Regex("\\b(german|deutsch)\\b|(?:\\.|\\[|\\b)ger(?:\\.|\\]|\\b(?=[\\s._-]*(?:eng|sub|dub|ac3|aac|dts)))", RegexOption.IGNORE_CASE),
        "ru" to Regex("\\b(russian|dvo|mvo|avo|softbox|dubljazh)\\b|(?:\\.|\\[|\\b)(?:rus|ukr)(?:\\.|\\]|\\b(?=[\\s._-]*(?:eng|sub|dub|ac3|aac|dts)))|🇷🇺", RegexOption.IGNORE_CASE),
        "pt" to Regex("\\b(portuguese|dublado)\\b|(?:\\.|\\[|\\b)por(?:\\.|\\]|\\b(?=[\\s._-]*(?:eng|sub|dub|ac3|aac|dts)))", RegexOption.IGNORE_CASE),
        "pl" to Regex("\\b(polish)\\b", RegexOption.IGNORE_CASE),
        "tr" to Regex("\\b(turkish)\\b", RegexOption.IGNORE_CASE),
        "ar" to Regex("\\b(arabic)\\b", RegexOption.IGNORE_CASE),
        "tl" to Regex("\\b(tagalog)\\b", RegexOption.IGNORE_CASE)
    )

    fun matchesAudioLang(labelOrLang: String?, origIso: String?, allowVo: Boolean = true): Boolean {
        if (labelOrLang.isNullOrBlank() || origIso.isNullOrBlank()) return false
        val low = labelOrLang.lowercase().trim()
        val iso = origIso.lowercase().trim()
        val aliases = ORIG_AUDIO_ALIASES[iso] ?: setOf(iso)
        if (allowVo && Regex("\\b(?:ost|vo|vost|vostfr|orig|original)\\b", RegexOption.IGNORE_CASE).containsMatchIn(low)) {
            return true
        }
        val tokens = low.split(Regex("[\\s\\-_()\\[\\],./:;]+")).filter { it.isNotEmpty() }
        if (tokens.any { it in aliases }) return true
        return aliases.any { it.length >= 4 && low.contains(it) }
    }

    fun hasForeignDubTag(text: String?, origLang: String = ""): Boolean {
        val s = text ?: return false
        if (s.isBlank()) return false
        val orig = origLang.lowercase().trim()
        if (orig !in setOf("hi", "ta", "te", "ml", "kn", "bn") && HINDI_FIRST_RE.containsMatchIn(s)) {
            return true
        }
        for ((code, re) in FOREIGN_LANG_MAP) {
            if (code != orig && re.containsMatchIn(s)) return true
        }
        if (orig.isNotEmpty() && orig != "en") {
            if (ENG_DUB_RE.containsMatchIn(s)) return true
            val strippedSubs = s.replace(
                Regex("\\b(?:eng(?:lish)?[\\s._-]*(?:sub|subs|subbed|subtitle|subtitles)|e[\\s._-]*sub(?:s)?|multi[\\s._-]*sub(?:s)?|sub[\\s._-]*eng(?:lish)?)\\b", RegexOption.IGNORE_CASE),
                " "
            )
            if (Regex("\\benglish\\b", RegexOption.IGNORE_CASE).containsMatchIn(strippedSubs) &&
                !Regex("\\b(?:kor|korean|jpn|japanese|original)\\b", RegexOption.IGNORE_CASE).containsMatchIn(strippedSubs)
            ) {
                return true
            }
        }
        return false
    }

    fun classifyVideoTierHeight(w: Int, h: Int): Int {
        if (w <= 0 && h <= 0) return 0
        val pixels = w.toLong() * h.toLong()
        return when {
            w >= 3800 || h >= 2000 || pixels >= 5_800_000L -> 2160
            w >= 2480 || h >= 1380 || pixels >= 2_900_000L -> 1440
            (w >= 1880 && h >= 760) || h >= 1000 || pixels >= 1_420_000L -> 1080
            (w >= 1240 && h >= 520) || h >= 680 || pixels >= 680_000L -> 720
            (w >= 940 && h >= 390) || h >= 520 || pixels >= 460_000L -> 540
            (w >= 800 && h >= 340) || h >= 440 || pixels >= 280_000L -> 480
            h in 1..390 -> 360
            else -> if (h > 0) h else 360
        }
    }

    /** Computes exact centered video surface dimensions (px) from encoded size, PAR, and resizeMode (0=Fit, 1=Zoom, 2=Fill). */
    fun computeDisplayVideoBox(
        maxW: Float,
        maxH: Float,
        videoWidth: Int,
        videoHeight: Int,
        pixelRatio: Float,
        resizeMode: Int
    ): Pair<Float, Float> {
        val safeMaxW = maxW.coerceAtLeast(1f)
        val safeMaxH = maxH.coerceAtLeast(1f)
        if (videoWidth <= 0 || videoHeight <= 0 || resizeMode == 2) return safeMaxW to safeMaxH
        val safePar = if (pixelRatio > 0f && pixelRatio.isFinite()) pixelRatio else 1.0f
        val dar = ((videoWidth.toFloat() * safePar) / videoHeight.toFloat()).coerceIn(0.25f, 4.0f)
        val containerAspect = safeMaxW / safeMaxH
        return if (resizeMode == 1) {
            if (containerAspect > dar) safeMaxW to (safeMaxW / dar) else (safeMaxH * dar) to safeMaxH
        } else {
            if (containerAspect > dar) (safeMaxH * dar) to safeMaxH else safeMaxW to (safeMaxW / dar)
        }
    }

    fun qualityFromDims(w: Int, h: Int): String {
        val tier = classifyVideoTierHeight(w, h)
        return if (tier > 0) "${tier}p" else ""
    }

    fun parseQualityNum(q: String?): Int {
        val s = (q ?: "").lowercase()
        return when {
            "2160" in s || "4k" in s -> 2160
            "1440" in s || "2k" in s -> 1440
            "1080" in s || "fhd" in s -> 1080
            "720" in s || "hd" in s -> 720
            "540" in s -> 540
            "480" in s || "sd" in s -> 480
            "360" in s -> 360
            else -> 0
        }
    }

    fun stripEmoji(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return text.replace(Regex("[\\uD83C-\\uDBFF\\uDC00-\\uDFFF\\u2600-\\u27BF]+"), " ")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
    }

    fun findDecoyTsOffset(payload: ByteArray, length: Int = payload.size): Int {
        val len = minOf(length, payload.size)
        if (len < 378 || (payload[0].toInt() and 0xFF) == 0x47) return 0
        val b0 = payload[0].toInt() and 0xFF
        val b1 = payload[1].toInt() and 0xFF
        val b2 = payload[2].toInt() and 0xFF
        val b3 = payload[3].toInt() and 0xFF
        val startsFake = (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) ||
            (b0 == 0x47 && b1 == 0x49 && b2 == 0x46) ||
            (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) ||
            (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46) ||
            (b0 == 0x42 && b1 == 0x4D)
        if (!startsFake) return 0
        val limit = minOf(len - 377, 1536)
        for (i in 1 until limit) {
            if ((payload[i].toInt() and 0xFF) == 0x47 &&
                (payload[i + 188].toInt() and 0xFF) == 0x47 &&
                (payload[i + 376].toInt() and 0xFF) == 0x47
            ) {
                return i
            }
        }
        return 0
    }

    fun stripDecoyTsPrefix(payload: ByteArray): Pair<ByteArray, Boolean> {
        val offset = findDecoyTsOffset(payload)
        return if (offset > 0) payload.copyOfRange(offset, payload.size) to true else payload to false
    }

    fun inspectMpegTsInfo(buf: ByteArray): MpegTsInspectResult {
        if (buf.size < 376) return MpegTsInspectResult(false)
        var start = -1
        for (i in 0 until (buf.size - 376)) {
            if ((buf[i].toInt() and 0xFF) == 0x47 &&
                (buf[i + 188].toInt() and 0xFF) == 0x47 &&
                (buf[i + 376].toInt() and 0xFF) == 0x47
            ) {
                start = i
                break
            }
        }
        if (start < 0) return MpegTsInspectResult(false)

        var pmtPid: Int? = null
        var h264Pid: Int? = null
        val audioStreams = mutableListOf<TsAudioStream>()
        val videoStreams = mutableListOf<TsVideoStream>()
        val videoChunks = mutableListOf<ByteArray>()

        var off = start
        while (off + 188 <= buf.size) {
            if ((buf[off].toInt() and 0xFF) == 0x47) {
                val pusi = (buf[off + 1].toInt() and 0x40) != 0
                val pid = ((buf[off + 1].toInt() and 0x1F) shl 8) or (buf[off + 2].toInt() and 0xFF)
                val afc = (buf[off + 3].toInt() and 0x30) ushr 4
                if (afc != 0 && afc != 2) {
                    val adapt = if (afc == 3) 1 + (buf[off + 4].toInt() and 0xFF) else 0
                    val p = off + 4 + adapt
                    if (p < off + 188) {
                        if (pid == 0 && pusi && pmtPid == null) {
                            val tbl = p + 1 + (buf[p].toInt() and 0xFF)
                            if (tbl + 12 < off + 188 && (buf[tbl].toInt() and 0xFF) == 0x00) {
                                val secLen = ((buf[tbl + 1].toInt() and 0x0F) shl 8) or (buf[tbl + 2].toInt() and 0xFF)
                                val end = minOf(off + 188, tbl + 3 + secLen - 4)
                                var k = tbl + 8
                                while (k + 4 <= end) {
                                    val prog = ((buf[k].toInt() and 0xFF) shl 8) or (buf[k + 1].toInt() and 0xFF)
                                    if (prog != 0) {
                                        pmtPid = ((buf[k + 2].toInt() and 0x1F) shl 8) or (buf[k + 3].toInt() and 0xFF)
                                        break
                                    }
                                    k += 4
                                }
                            }
                        } else if (pmtPid != null && pid == pmtPid && pusi && audioStreams.isEmpty() && videoStreams.isEmpty()) {
                            val tbl = p + 1 + (buf[p].toInt() and 0xFF)
                            if (tbl + 12 < off + 188 && (buf[tbl].toInt() and 0xFF) == 0x02) {
                                val pil = ((buf[tbl + 10].toInt() and 0x0F) shl 8) or (buf[tbl + 11].toInt() and 0xFF)
                                val secLen = ((buf[tbl + 1].toInt() and 0x0F) shl 8) or (buf[tbl + 2].toInt() and 0xFF)
                                val end = minOf(off + 188, tbl + 3 + secLen - 4)
                                var k = tbl + 12 + pil
                                while (k + 5 <= end) {
                                    val stype = buf[k].toInt() and 0xFF
                                    val epid = ((buf[k + 1].toInt() and 0x1F) shl 8) or (buf[k + 2].toInt() and 0xFF)
                                    val eil = ((buf[k + 3].toInt() and 0x0F) shl 8) or (buf[k + 4].toInt() and 0xFF)
                                    var lang = ""
                                    var d = k + 5
                                    val dend = minOf(end, d + eil)
                                    while (d + 2 <= dend) {
                                        val dlen = buf[d + 1].toInt() and 0xFF
                                        if ((buf[d].toInt() and 0xFF) == 0x0A && dlen >= 3 && d + 5 <= dend) {
                                            lang = String(buf, d + 2, 3, Charsets.US_ASCII).lowercase()
                                        }
                                        d += 2 + dlen
                                    }
                                    if (stype in TS_AUDIO_STREAM_TYPES) {
                                        audioStreams.add(TsAudioStream(epid, stype, lang))
                                    } else if (stype in TS_VIDEO_STREAM_TYPES) {
                                        videoStreams.add(TsVideoStream(epid, stype, lang))
                                        if (stype == 0x1B && h264Pid == null) h264Pid = epid
                                    }
                                    k += 5 + eil
                                }
                            }
                        } else if (h264Pid != null && pid == h264Pid && videoChunks.size < 32) {
                            videoChunks.add(buf.copyOfRange(p, off + 188))
                        }
                    }
                }
            }
            off += 188
        }

        val dims = if (videoChunks.isNotEmpty()) parseH264SpsSizeFromAnnexB(concat(videoChunks)) else null
        return MpegTsInspectResult(true, audioStreams, videoStreams, dims)
    }

    /**
     * Null out unwanted audio PID packets (`0x1FFF`) AND strip dropped elementary streams from PMT + recompute CRC32
     * when a stream bundles multiple in-band audio tracks without `#EXT-X-MEDIA` declarations.
     */
    fun filterMpegTsAudioPids(buf: ByteArray, targetPid: Int, dropPids: Set<Int> = emptySet()): ByteArray {
        if (buf.size < 188) return buf
        var start = -1
        for (i in 0 until (buf.size - 376)) {
            if ((buf[i].toInt() and 0xFF) == 0x47 &&
                (buf[i + 188].toInt() and 0xFF) == 0x47 &&
                (buf[i + 376].toInt() and 0xFF) == 0x47
            ) {
                start = i
                break
            }
        }
        if (start < 0) return buf

        val info = inspectMpegTsInfo(buf)
        val dropSet = dropPids.toMutableSet()
        val auds = info.audioStreams
        if (auds.any { it.pid == targetPid }) {
            auds.filter { it.pid != targetPid }.forEach { dropSet.add(it.pid) }
        }
        if (dropSet.isEmpty()) return buf

        val out = buf.copyOf()
        var pmtPid: Int? = null
        var off = start
        while (off + 188 <= out.size) {
            if ((out[off].toInt() and 0xFF) == 0x47) {
                val pusi = (out[off + 1].toInt() and 0x40) != 0
                val pid = ((out[off + 1].toInt() and 0x1F) shl 8) or (out[off + 2].toInt() and 0xFF)
                val afc = (out[off + 3].toInt() and 0x30) ushr 4
                val adapt = if (afc == 3) 1 + (out[off + 4].toInt() and 0xFF) else 0
                val p = off + 4 + adapt
                if (pid in dropSet) {
                    out[off + 1] = 0x1F
                    out[off + 2] = 0xFF.toByte()
                    out[off + 3] = 0x10
                    for (j in off + 4 until off + 188) out[j] = 0xFF.toByte()
                } else if (afc != 0 && afc != 2 && p < off + 188) {
                    if (pid == 0 && pusi && pmtPid == null) {
                        val tbl = p + 1 + (out[p].toInt() and 0xFF)
                        if (tbl + 12 < off + 188 && (out[tbl].toInt() and 0xFF) == 0x00) {
                            val secLen = ((out[tbl + 1].toInt() and 0x0F) shl 8) or (out[tbl + 2].toInt() and 0xFF)
                            val end = minOf(off + 188, tbl + 3 + secLen - 4)
                            var k = tbl + 8
                            while (k + 4 <= end) {
                                val prog = ((out[k].toInt() and 0xFF) shl 8) or (out[k + 1].toInt() and 0xFF)
                                if (prog != 0) {
                                    pmtPid = ((out[k + 2].toInt() and 0x1F) shl 8) or (out[k + 3].toInt() and 0xFF)
                                    break
                                }
                                k += 4
                            }
                        }
                    } else if (pmtPid != null && pid == pmtPid && pusi) {
                        rewritePmtDroppingPids(out, off, p, dropSet)
                    }
                }
            }
            off += 188
        }
        return out
    }

    private fun rewritePmtDroppingPids(pkt: ByteArray, pktOff: Int, payloadOff: Int, dropSet: Set<Int>) {
        val tbl = payloadOff + 1 + (pkt[payloadOff].toInt() and 0xFF)
        if (tbl + 12 >= pktOff + 188 || (pkt[tbl].toInt() and 0xFF) != 0x02) return
        val secLen = ((pkt[tbl + 1].toInt() and 0x0F) shl 8) or (pkt[tbl + 2].toInt() and 0xFF)
        val secEnd = tbl + 3 + secLen
        if (secEnd > pktOff + 188 || secLen < 13) return
        val pil = ((pkt[tbl + 10].toInt() and 0x0F) shl 8) or (pkt[tbl + 11].toInt() and 0xFF)
        val esStart = tbl + 12 + pil
        val crcOff = secEnd - 4
        if (esStart > crcOff) return

        val kept = ByteArrayOutputStreamSafe(crcOff - esStart)
        var k = esStart
        var removedAny = false
        while (k + 5 <= crcOff) {
            val epid = ((pkt[k + 1].toInt() and 0x1F) shl 8) or (pkt[k + 2].toInt() and 0xFF)
            val eil = ((pkt[k + 3].toInt() and 0x0F) shl 8) or (pkt[k + 4].toInt() and 0xFF)
            val entryLen = 5 + eil
            if (k + entryLen > crcOff) break
            if (epid in dropSet) {
                removedAny = true
            } else {
                kept.write(pkt, k, entryLen)
            }
            k += entryLen
        }
        if (!removedAny) return
        val keptBytes = kept.toByteArray()
        val newSecLen = (esStart - (tbl + 3)) + keptBytes.size + 4
        pkt[tbl + 1] = ((pkt[tbl + 1].toInt() and 0xF0) or ((newSecLen ushr 8) and 0x0F)).toByte()
        pkt[tbl + 2] = (newSecLen and 0xFF).toByte()
        System.arraycopy(keptBytes, 0, pkt, esStart, keptBytes.size)
        val newCrcOff = esStart + keptBytes.size
        val crc = crc32Mpeg2(pkt, tbl, newCrcOff - tbl)
        pkt[newCrcOff] = ((crc ushr 24) and 0xFF).toByte()
        pkt[newCrcOff + 1] = ((crc ushr 16) and 0xFF).toByte()
        pkt[newCrcOff + 2] = ((crc ushr 8) and 0xFF).toByte()
        pkt[newCrcOff + 3] = (crc and 0xFF).toByte()
        for (pad in newCrcOff + 4 until pktOff + 188) {
            pkt[pad] = 0xFF.toByte()
        }
    }

    private fun crc32Mpeg2(data: ByteArray, offset: Int, len: Int): Int {
        var crc = -0x1
        for (i in offset until offset + len) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if ((crc and Int.MIN_VALUE) != 0) (crc shl 1) xor 0x04C11DB7 else (crc shl 1)
            }
        }
        return crc
    }

    private class ByteArrayOutputStreamSafe(initial: Int) : java.io.ByteArrayOutputStream(initial)

    fun inspectMkvAudio(buf: ByteArray): List<ContainerAudioTrack>? {
        if (buf.size < 32) return null
        fun readVint(pos: Int, keepMarker: Boolean): Pair<Long, Int>? {
            if (pos >= buf.size) return null
            val b0 = buf[pos].toInt() and 0xFF
            if (b0 == 0) return null
            var len = 1
            var mask = 0x80
            while (len <= 8 && (b0 and mask) == 0) {
                mask = mask ushr 1
                len++
            }
            if (len > 8 || pos + len > buf.size) return null
            var v = if (keepMarker) b0.toLong() else (b0 and (mask - 1)).toLong()
            for (i in 1 until len) {
                v = (v shl 8) or (buf[pos + i].toLong() and 0xFFL)
            }
            return v to len
        }

        // Scan for EBML Tracks element ID 0x1654AE6B
        var tracksStart = -1
        var tracksEnd = buf.size
        for (i in 0 until (buf.size - 8)) {
            if ((buf[i].toInt() and 0xFF) == 0x16 &&
                (buf[i + 1].toInt() and 0xFF) == 0x54 &&
                (buf[i + 2].toInt() and 0xFF) == 0xAE &&
                (buf[i + 3].toInt() and 0xFF) == 0x6B
            ) {
                val sz = readVint(i + 4, false)
                if (sz != null) {
                    tracksStart = i + 4 + sz.second
                    if (sz.first in 1L..(buf.size - tracksStart).toLong()) {
                        tracksEnd = tracksStart + sz.first.toInt()
                    }
                    break
                }
            }
        }
        if (tracksStart < 0) return null

        val tracks = mutableListOf<ContainerAudioTrack>()
        var pos = tracksStart
        val limit = minOf(buf.size, tracksEnd)
        while (pos < limit) {
            val id = readVint(pos, true) ?: break
            pos += id.second
            val sz = readVint(pos, false) ?: break
            pos += sz.second
            val szInt = sz.first.coerceIn(0L, (limit - pos).toLong()).toInt()
            val entryEnd = minOf(limit, pos + szInt)
            if (id.first == 0xAEL) {
                var cPos = pos
                var trackType = 0
                var flagDefault = true
                var codec = ""
                var lang = ""
                var bcp47 = ""
                var name = ""
                while (cPos < entryEnd) {
                    val cId = readVint(cPos, true) ?: break
                    cPos += cId.second
                    val cSz = readVint(cPos, false) ?: break
                    cPos += cSz.second
                    val cSzInt = cSz.first.coerceIn(0L, (entryEnd - cPos).toLong()).toInt()
                    val cEnd = minOf(entryEnd, cPos + cSzInt)
                    when (cId.first) {
                        0x83L -> if (cPos < cEnd) trackType = buf[cPos].toInt() and 0xFF
                        0x88L -> if (cPos < cEnd) flagDefault = (buf[cPos].toInt() and 0xFF) != 0
                        0x86L -> codec = String(buf, cPos, cEnd - cPos, Charsets.US_ASCII).trimEnd('\u0000').trim()
                        0x22B59CL -> lang = String(buf, cPos, cEnd - cPos, Charsets.US_ASCII).trimEnd('\u0000').trim().lowercase()
                        0x22B59DL -> bcp47 = String(buf, cPos, cEnd - cPos, Charsets.US_ASCII).trimEnd('\u0000').trim().lowercase()
                        0x536EL -> name = String(buf, cPos, cEnd - cPos, Charsets.UTF_8).trimEnd('\u0000').trim()
                    }
                    if (cSzInt == 0 && cSz.first > 0L) break
                    cPos += cSzInt
                }
                if (trackType == 2) {
                    val iso1 = bcp47.split('-').firstOrNull()?.takeIf { it.isNotEmpty() } ?: ISO_639_2_TO_1[lang] ?: lang
                    tracks.add(ContainerAudioTrack(flagDefault, codec, lang, bcp47, iso1, name))
                }
            } else if (id.first == 0x1F43B675L) { // Cluster starts
                break
            }
            if (szInt == 0 && sz.first > 0L) break
            pos += szInt
        }
        return tracks.takeIf { it.isNotEmpty() }
    }

    fun inspectMp4Audio(buf: ByteArray): List<ContainerAudioTrack>? {
        if (buf.size < 32) return null
        val tracks = mutableListOf<ContainerAudioTrack>()

        fun u32(p: Int): Long =
            ((buf[p].toLong() and 0xFF) shl 24) or
                ((buf[p + 1].toLong() and 0xFF) shl 16) or
                ((buf[p + 2].toLong() and 0xFF) shl 8) or
                (buf[p + 3].toLong() and 0xFF)

        fun readBoxes(start: Int, end: Int, fn: (String, Int, Int) -> Unit) {
            var p = start
            while (p + 8 <= end) {
                var sz = u32(p)
                val typ = String(buf, p + 4, 4, Charsets.US_ASCII)
                var hdr = 8
                if (sz == 1L && p + 16 <= end) {
                    sz = (u32(p + 8) shl 32) or u32(p + 12)
                    hdr = 16
                } else if (sz == 0L) {
                    sz = (end - p).toLong()
                }
                if (sz < hdr || sz > (end - p).toLong()) break
                val boxEnd = p + sz.toInt()
                fn(typ, p + hdr, boxEnd)
                p = boxEnd
            }
        }

        readBoxes(0, buf.size) { topTyp, topStart, topEnd ->
            if (topTyp != "moov") return@readBoxes
            readBoxes(topStart, topEnd) { mTyp, mStart, mEnd ->
                if (mTyp != "trak") return@readBoxes
                var isSoun = false
                var lang = ""
                var codec = ""
                readBoxes(mStart, mEnd) { tTyp, tStart, tEnd ->
                    if (tTyp != "mdia") return@readBoxes
                    readBoxes(tStart, tEnd) { mdTyp, mdStart, mdEnd ->
                        when {
                            mdTyp == "mdhd" && mdStart + 22 <= mdEnd -> {
                                val ver = buf[mdStart].toInt() and 0xFF
                                val langOff = mdStart + if (ver == 1) 32 else 20
                                if (langOff + 2 <= mdEnd) {
                                    val packed = ((buf[langOff].toInt() and 0xFF) shl 8) or (buf[langOff + 1].toInt() and 0xFF)
                                    val c1 = ((packed ushr 10) and 0x1f) + 0x60
                                    val c2 = ((packed ushr 5) and 0x1f) + 0x60
                                    val c3 = (packed and 0x1f) + 0x60
                                    if (c1 in 0x61..0x7a && c2 in 0x61..0x7a && c3 in 0x61..0x7a) {
                                        lang = String(charArrayOf(c1.toChar(), c2.toChar(), c3.toChar())).lowercase()
                                    }
                                }
                            }
                            mdTyp == "hdlr" && mdStart + 12 <= mdEnd -> {
                                if (String(buf, mdStart + 8, 4, Charsets.US_ASCII) == "soun") isSoun = true
                            }
                            mdTyp == "minf" -> {
                                readBoxes(mdStart, mdEnd) { miTyp, miStart, miEnd ->
                                    if (miTyp != "stbl") return@readBoxes
                                    readBoxes(miStart, miEnd) { stTyp, stStart, stEnd ->
                                        if (stTyp == "stsd" && stStart + 16 <= stEnd) {
                                            codec = String(buf, stStart + 12, 4, Charsets.US_ASCII).trim()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (isSoun) {
                    val iso1 = ISO_639_2_TO_1[lang] ?: lang
                    tracks.add(ContainerAudioTrack(tracks.isEmpty(), codec, lang, "", iso1, ""))
                }
            }
        }
        return tracks.takeIf { it.isNotEmpty() }
    }

    fun parseH264SpsSizeFromAnnexB(buf: ByteArray): Pair<Int, Int>? {
        var searchFrom = 0
        while (searchFrom < buf.size - 5) {
            var spsStart = -1
            for (i in searchFrom until (buf.size - 5)) {
                val b0 = buf[i].toInt() and 0xFF
                val b1 = buf[i + 1].toInt() and 0xFF
                val b2 = buf[i + 2].toInt() and 0xFF
                if (b0 == 0 && b1 == 0 && b2 == 1 && ((buf[i + 3].toInt() and 0x1F) == 7)) {
                    spsStart = i + 4
                    break
                }
            }
            if (spsStart < 0 || spsStart + 4 >= buf.size) return null
            searchFrom = spsStart

            val rbsp = ArrayList<Int>(96)
            var i = spsStart
            while (i < buf.size && rbsp.size < 96) {
                if (i + 2 < buf.size &&
                    (buf[i].toInt() and 0xFF) == 0 &&
                    (buf[i + 1].toInt() and 0xFF) == 0 &&
                    (buf[i + 2].toInt() and 0xFF) == 1
                ) break
                if (i + 2 < buf.size &&
                    (buf[i].toInt() and 0xFF) == 0 &&
                    (buf[i + 1].toInt() and 0xFF) == 0 &&
                    (buf[i + 2].toInt() and 0xFF) == 3
                ) {
                    rbsp.add(0); rbsp.add(0); i += 3; continue
                }
                rbsp.add(buf[i].toInt() and 0xFF)
                i++
            }
            if (rbsp.size < 4) continue

            var bitPos = 24
            fun readBit(): Int {
                if (bitPos / 8 >= rbsp.size) return 0
                val b = (rbsp[bitPos / 8] ushr (7 - (bitPos % 8))) and 1
                bitPos++
                return b
            }
            fun readBits(n: Int): Int {
                var v = 0
                repeat(n) { v = (v shl 1) or readBit() }
                return v
            }
            fun readUe(): Int {
                var zeros = 0
                while (readBit() == 0 && zeros < 20) zeros++
                if (zeros == 0) return 0
                return (1 shl zeros) - 1 + readBits(zeros)
            }
            fun readSe(): Int {
                val ue = readUe()
                return if ((ue and 1) == 1) (ue + 1) / 2 else -(ue / 2)
            }

            val profileIdc = rbsp[0]
            readUe()
            if (profileIdc in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                val chroma = readUe()
                if (chroma == 3) readBit()
                readUe(); readUe(); readBit()
                if (readBit() == 1) {
                    val cnt = if (chroma != 3) 8 else 12
                    for (idx in 0 until cnt) {
                        if (readBit() == 1) {
                            val sizeOfList = if (idx < 6) 16 else 64
                            var lastScale = 8
                            var nextScale = 8
                            repeat(sizeOfList) {
                                if (nextScale != 0) nextScale = (lastScale + readSe() + 256) % 256
                                lastScale = if (nextScale == 0) lastScale else nextScale
                            }
                        }
                    }
                }
            }
            readUe()
            val picOrderType = readUe()
            if (picOrderType == 0) readUe()
            else if (picOrderType == 1) {
                readBit(); readSe(); readSe()
                val cnt = readUe()
                repeat(cnt.coerceAtMost(64)) { readSe() }
            }
            readUe(); readBit()
            val picWidthMbsMinus1 = readUe()
            val picHeightMapUnitsMinus1 = readUe()
            val frameMbsOnly = readBit()
            if (frameMbsOnly == 0) readBit()
            readBit()
            var cropL = 0; var cropR = 0; var cropT = 0; var cropB = 0
            if (readBit() == 1) {
                cropL = readUe(); cropR = readUe(); cropT = readUe(); cropB = readUe()
            }
            val w = (picWidthMbsMinus1 + 1) * 16 - (cropL + cropR) * 2
            val h = (2 - frameMbsOnly) * (picHeightMapUnitsMinus1 + 1) * 16 - (cropT + cropB) * 2
            if (w in 160..8192 && h in 90..4320) return w to h
        }
        return null
    }

    private fun resolvePlaylistUri(base: URI?, raw: String): String {
        if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) return raw
        if (base == null) return raw
        return runCatching { base.resolve(raw).toString() }.recoverCatching {
            val encoded = raw.replace(" ", "%20").replace("[", "%5B").replace("]", "%5D")
            base.resolve(encoded).toString()
        }.getOrDefault(raw)
    }

    fun rewriteHlsPlaylist(
        text: String,
        baseUrl: String,
        origLang: String = "",
        stripSubtitles: Boolean = true,
        makeProxyUrl: (absUrl: String, isSegment: Boolean) -> String
    ): String {
        val uriRegex = Regex("""URI="([^"]+)"""")
        val isMediaPlaylist = text.contains("#EXTINF:") || text.contains("#EXT-X-TARGETDURATION") || text.contains("#EXT-X-BYTERANGE")
        val base = runCatching { URI(baseUrl) }.getOrNull()

        val rawLines = text.lines()
        val processedLines = if (!isMediaPlaylist && origLang.isNotBlank()) {
            reorderMasterAudioForOrigLang(rawLines, origLang)
        } else {
            rawLines
        }

        val out = ArrayList<String>(processedLines.size)
        for (line in processedLines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                out.add(line)
                continue
            }
            if (trimmed.startsWith("#")) {
                if (stripSubtitles && trimmed.startsWith("#EXT-X-MEDIA:") && trimmed.contains("TYPE=SUBTITLES", ignoreCase = true)) {
                    continue
                }
                var updated = line
                if (stripSubtitles && trimmed.startsWith("#EXT-X-STREAM-INF:")) {
                    updated = updated.replace(Regex(""",?SUBTITLES="[^"]*""""), "")
                }
                out.add(
                    uriRegex.replace(updated) { m ->
                        val abs = resolvePlaylistUri(base, m.groupValues[1])
                        """URI="${makeProxyUrl(abs, false)}""""
                    }
                )
            } else {
                val abs = resolvePlaylistUri(base, trimmed)
                out.add(makeProxyUrl(abs, isMediaPlaylist))
            }
        }
        return out.joinToString("\n")
    }

    private fun reorderMasterAudioForOrigLang(lines: List<String>, origLang: String): List<String> {
        val origAudioLines = mutableListOf<String>()
        val otherAudioLines = mutableListOf<String>()
        val passthrough = mutableListOf<String>()
        var firstAudioPos = -1

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("#EXT-X-MEDIA:") && trimmed.contains("TYPE=AUDIO", ignoreCase = true)) {
                if (firstAudioPos < 0) firstAudioPos = passthrough.size
                val lang = Regex("""LANGUAGE="([^"]+)"""").find(line)?.groupValues?.get(1).orEmpty()
                val name = Regex("""NAME="([^"]+)"""").find(line)?.groupValues?.get(1).orEmpty()
                val combinedAudioLabel = "$lang $name".trim()
                val isOrig = matchesAudioLang(combinedAudioLabel, origLang, allowVo = false) && !hasForeignDubTag(combinedAudioLabel, origLang)
                if (isOrig) origAudioLines.add(line) else otherAudioLines.add(line)
            } else {
                passthrough.add(line)
            }
        }
        if (origAudioLines.isEmpty() || firstAudioPos < 0) return lines

        fun setAttr(line: String, key: String, value: String): String {
            val re = Regex("""$key=(YES|NO)""", RegexOption.IGNORE_CASE)
            return if (re.containsMatchIn(line)) re.replace(line, "$key=$value") else "$line,$key=$value"
        }

        val promoted = origAudioLines.mapIndexed { idx, l ->
            val v = if (idx == 0) "YES" else "NO"
            setAttr(setAttr(l, "DEFAULT", v), "AUTOSELECT", v)
        } + otherAudioLines.map { l ->
            setAttr(setAttr(l, "DEFAULT", "NO"), "AUTOSELECT", "NO")
        }

        val merged = ArrayList<String>(lines.size)
        merged.addAll(passthrough.subList(0, firstAudioPos))
        merged.addAll(promoted)
        merged.addAll(passthrough.subList(firstAudioPos, passthrough.size))
        return merged
    }

    private fun concat(parts: List<ByteArray>): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var off = 0
        for (p in parts) {
            p.copyInto(out, off)
            off += p.size
        }
        return out
    }

    private val ANIME_FRANCHISE_RE = Regex(
        """\b(gundam|naruto|one piece|bleach|dragon ball|jujutsu|kimetsu|demon slayer|chainsaw man|evangelion|shingeki|attack on titan|frieren|isekai|sword art online|doraemon|detective conan|boruto|inuyasha|haikyuu|boku no hero|my hero academia|sailor moon|yu-gi-oh|pokemon|digimon|slam dunk|death note|hunter x hunter|berserk|vinland saga|code geass|fullmetal alchemist|overlord|mushoku tensei|solo leveling|fate/|danmachi|black clover|blue lock|tokyo ghoul|spy x family|dr\. stone|kaiju no\. 8|sousou no frieren|bocchi the rock|bungou stray dogs|steins;gate|cowboy bebop|monster|clannad|toradora|kaguya-sama|oshi no ko|dan da dan|wind breaker)\b""",
        RegexOption.IGNORE_CASE
    )

    fun isAnimeFranchise(str: String?): Boolean = !str.isNullOrBlank() && ANIME_FRANCHISE_RE.containsMatchIn(str)

    private val TRAILING_RELEASE_TAGS_RE = Regex(
        """(?:\[(?:[^\]]*)]|\((?:(?:19|20)\d{2}|(?:season|series|s)\s*\d+[^)]*|[^)]*(?:1080p|720p|2160p|4k|web|bluray|bdrip|hdrip|sub|dub|complete)[^)]*)\)|\b(?:season\s*\d+(?:\s*(?:-|–|to|&|,|\s)\s*(?:season\s*)?\d+)*|s\d{1,2}(?:e\d{1,3}|[-–]s?\d{1,2})?|complete(?:\s+series)?|1080p|720p|480p|2160p|4k|uhd|web[-.\s]*dl|webrip|bluray|bdrip|hdrip|remux|x264|x265|hevc|10bit|aac|ddp?5\.1|dual[-.\s]*audio|multi[-.\s]*audio)\b.*)$""",
        RegexOption.IGNORE_CASE
    )
    private val YEAR_EXTRACT_RE = Regex("""(?:^|[^\d])((?:19|20)\d{2})(?:$|[^\d])""")
    private val STOP_TITLE_WORDS = setOf("the", "a", "an", "of", "and", "in", "on", "at", "to", "for", "movie", "film", "series")
    private val ROMAN_INSTALLMENT_MAP = mapOf("ii" to "2", "iii" to "3", "iv" to "4", "v" to "5", "vi" to "6")
    private val INSTALLMENT_NUM_RE = Regex("""^(?:00|[2-9]|[1-9]\d)$""")
    private val ANIME_EP_PREFIX_RE = Regex("""^(.+?)\s*(?:-|–|:|\|)?\s*(?:episode|ep\.?|epsiode|#)\s*\d+\b""", RegexOption.IGNORE_CASE)
    private val WP_SEASON_RANGE_RE = Regex("""(?:season|s)\s*0*(\d{1,2})\s*(?:-|–|to|&|,)\s*(?:season|s)?\s*0*(\d{1,2})\b""", RegexOption.IGNORE_CASE)
    private val WP_SEASON_SINGLE_RE = Regex("""\b(?:season\s*0*(\d{1,2})|s0*(\d{1,2})(?=e\d{1,3}|\b))""", RegexOption.IGNORE_CASE)

    fun normMatchTitle(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("""^\s*download\s+""", RegexOption.IGNORE_CASE), "")
        // Strip repeated trailing tags like "(1978)", "(Season 1-2)", or "1080p WEB-DL"
        for (i in 0..4) {
            val next = s.replace(TRAILING_RELEASE_TAGS_RE, "").trim()
            if (next == s || next.isBlank()) break
            s = next
        }
        return s.lowercase()
            .replace("&", " and ")
            .replace("+", " and ")
            .replace(Regex("['’`\"]"), "")
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun extractInstallmentTokens(rawTitle: String): Set<String> {
        val norm = normMatchTitle(rawTitle)
        if (norm.isBlank()) return emptySet()
        val out = LinkedHashSet<String>()
        for (tok in norm.split(' ')) {
            if (tok.isBlank()) continue
            val roman = ROMAN_INSTALLMENT_MAP[tok]
            if (roman != null) {
                out.add(roman)
                continue
            }
            if (INSTALLMENT_NUM_RE.matches(tok)) {
                out.add(tok)
            }
        }
        return out
    }

    fun scoreTitleMatch(candTitle: String, targetTitle: String): Int {
        val cNorm = normMatchTitle(candTitle)
        val tNorm = normMatchTitle(targetTitle)
        if (cNorm.isBlank() || tNorm.isBlank()) return 0
        if (cNorm == tNorm) return 100

        val cInst = extractInstallmentTokens(candTitle)
        val tInst = extractInstallmentTokens(targetTitle)
        if (cInst != tInst) return 15

        val cAll = cNorm.split(' ').filter { it.isNotBlank() }
        val tAll = tNorm.split(' ').filter { it.isNotBlank() }
        val cTokens = cAll.filterNot { it in STOP_TITLE_WORDS }.ifEmpty { cAll }.toSet()
        val tTokens = tAll.filterNot { it in STOP_TITLE_WORDS }.ifEmpty { tAll }.toSet()
        if (cTokens.isEmpty() || tTokens.isEmpty()) return 0
        if (cTokens == tTokens) return 96

        val overlap = cTokens.intersect(tTokens).size
        if (overlap == 0) return 0
        val unionSize = cTokens.size + tTokens.size - overlap
        val jaccard = (100.0 * overlap) / unionSize
        // Only boost clean contiguous multi-word suffix matches (e.g. "Gundam 00" matching "Mobile Suit Gundam 00")
        val suffixBoost = if (
            minOf(cTokens.size, tTokens.size) >= 2 &&
            (tNorm.endsWith(" $cNorm") || cNorm.endsWith(" $tNorm"))
        ) 28 else 0
        return (jaccard + suffixBoost).toInt().coerceIn(0, 100)
    }

    fun isValidTitleMatch(candidateTitle: String, expectedTitles: List<String>): Boolean {
        val nonBlank = expectedTitles.filter { it.isNotBlank() }
        if (nonBlank.isEmpty() || candidateTitle.isBlank()) return true
        return nonBlank.any { scoreTitleMatch(candidateTitle, it) >= 70 }
    }

    fun extractYearsFromText(text: String): List<Int> {
        if (text.isBlank()) return emptyList()
        return YEAR_EXTRACT_RE.findAll(text)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .filter { it in 1920..2035 }
            .distinct()
            .toList()
    }

    fun isValidYearMatch(
        candidateYear: Int?,
        expectedYear: String,
        mediaType: String,
        season: Int?
    ): Boolean {
        val expYr = expectedYear.trim().take(4).toIntOrNull() ?: return true
        val candYr = candidateYear ?: return true
        return if (mediaType.equals("tv", ignoreCase = true) && (season ?: 1) > 1) {
            candYr in (expYr - 1)..(expYr + 12)
        } else {
            kotlin.math.abs(candYr - expYr) <= 1
        }
    }

    fun isValidWpPageForMedia(
        pageUrl: String,
        pageHeadingOrTitle: String,
        expectedTitles: List<String>,
        expectedYear: String,
        mediaType: String,
        season: Int?,
        episode: Int?
    ): Boolean {
        val slug = runCatching { URI(pageUrl).path.trim('/').substringAfterLast('/') }.getOrDefault("")
            .replace('-', ' ')
            .replace('_', ' ')
        val cleanTitle = pageHeadingOrTitle.ifBlank { slug }
        if (expectedTitles.isNotEmpty() && cleanTitle.isNotBlank()) {
            val titleOk = isValidTitleMatch(cleanTitle, expectedTitles) ||
                (slug.isNotBlank() && isValidTitleMatch(slug, expectedTitles))
            if (!titleOk) return false
        }

        val combinedText = "$pageHeadingOrTitle $slug"
        val expYr = expectedYear.trim().take(4).toIntOrNull()
        val titleYears = expectedTitles.flatMap { extractYearsFromText(it) }.toSet()
        val years = extractYearsFromText(combinedText).filterNot { it in titleYears && it != expYr }
        if (expYr != null && years.isNotEmpty()) {
            val anyYearOk = years.any { isValidYearMatch(it, expectedYear, mediaType, season) }
            if (!anyYearOk) return false
        }

        if (mediaType.equals("tv", ignoreCase = true) && season != null && season > 0) {
            if (Regex("""\b(complete\s+series|all\s+seasons)\b""", RegexOption.IGNORE_CASE).containsMatchIn(combinedText)) {
                return true
            }
            val coveredSeasons = HashSet<Int>()
            WP_SEASON_RANGE_RE.findAll(combinedText).forEach { m ->
                val a = m.groupValues[1].toIntOrNull()
                val b = m.groupValues[2].toIntOrNull()
                if (a != null && b != null && a in 1..b && (b - a) <= 15) {
                    for (s in a..b) coveredSeasons.add(s)
                }
            }
            WP_SEASON_SINGLE_RE.findAll(combinedText).forEach { m ->
                val s = (m.groupValues[1].ifBlank { m.groupValues[2] }).toIntOrNull()
                if (s != null && s in 1..50) coveredSeasons.add(s)
            }
            if (coveredSeasons.isNotEmpty() && season !in coveredSeasons) {
                return false
            }
        }
        return true
    }

    fun isValidCastleDetailForMedia(
        castleTitle: String,
        publishTimeRaw: Long?,
        castleMovieType: Int?,
        expectedTitles: List<String>,
        expectedYear: String,
        mediaType: String
    ): Boolean {
        if (castleTitle.isNotBlank() && expectedTitles.isNotEmpty()) {
            if (!isValidTitleMatch(castleTitle, expectedTitles)) return false
        }
        if (castleMovieType != null && castleMovieType > 0) {
            if (castleMovieType == 2 && mediaType.equals("tv", ignoreCase = true)) return false
        }
        if (publishTimeRaw != null && publishTimeRaw > 0L) {
            val ms = if (publishTimeRaw > 10_000_000_000L) publishTimeRaw else publishTimeRaw * 1000L
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply { timeInMillis = ms }
            val pubYear = cal.get(java.util.Calendar.YEAR)
            if (pubYear in 1920..2035 && !isValidYearMatch(pubYear, expectedYear, mediaType, null)) {
                return false
            }
        }
        return true
    }

    fun isValidPurstreamSheetForMedia(
        sheetTmdbId: String?,
        sheetType: String?,
        sheetTitle: String?,
        sheetYear: String?,
        expectedTmdbId: String,
        mediaType: String,
        expectedTitles: List<String>,
        expectedYear: String
    ): Boolean {
        val cleanSheetTmdb = sheetTmdbId?.trim().takeIf { !it.isNullOrBlank() && it != "0" && it != "null" }
        val cleanExpectedTmdb = expectedTmdbId.trim()
        if (cleanSheetTmdb != null && cleanExpectedTmdb.isNotBlank() && cleanSheetTmdb != cleanExpectedTmdb) {
            return false
        }
        val cleanType = sheetType?.trim()?.lowercase().orEmpty()
        if (cleanType.isNotBlank()) {
            val expMovie = mediaType.equals("movie", ignoreCase = true)
            val sheetIsMovie = cleanType == "movie" || cleanType == "film"
            val sheetIsTv = cleanType in setOf("tv", "series", "serie", "show", "anime")
            if (expMovie && sheetIsTv) return false
            if (!expMovie && sheetIsMovie) return false
        }
        if (cleanSheetTmdb == null) {
            if (!sheetTitle.isNullOrBlank() && expectedTitles.isNotEmpty() && !isValidTitleMatch(sheetTitle, expectedTitles)) {
                return false
            }
            val sYr = sheetYear?.trim()?.take(4)?.toIntOrNull()
            if (sYr != null && !isValidYearMatch(sYr, expectedYear, mediaType, null)) {
                return false
            }
        }
        return true
    }

    fun isValidAnimeEpisodeStreamTitle(
        streamNameOrTitle: String,
        expectedTitles: List<String>
    ): Boolean {
        if (streamNameOrTitle.isBlank() || expectedTitles.isEmpty()) return true
        val cleaned = streamNameOrTitle
            .replace(Regex("""^(?:reanime|kurage|megaplay)\s*(?:-|•|:|\|)\s*""", RegexOption.IGNORE_CASE), "")
            .trim()
        val m = ANIME_EP_PREFIX_RE.find(cleaned) ?: return true
        val showPrefix = m.groupValues[1].trim()
        if (showPrefix.length < 3) return true
        if (Regex("""^(?:server|stream|source|episode|sub|dub|raw|vostfr|hd|sd)$""", RegexOption.IGNORE_CASE).matches(showPrefix)) {
            return true
        }
        return isValidTitleMatch(showPrefix, expectedTitles)
    }
}
