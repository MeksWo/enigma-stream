package com.enigma.cinema.subtitle

import com.enigma.cinema.core.model.SubtitleCue
import com.enigma.cinema.core.model.SubtitlePiecewiseSegment
import java.nio.charset.Charset
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Full ENIGMA Subtitle Parser, Decryptor, Cleaner & Indonesian Validator.
 * Matches desktop `server.js` parity:
 * - KissKH AES-128-CBC decryption (.txt1 and .txt keys)
 * - BOM & encoding auto-detection (UTF-16LE/BE, UTF-8, Windows-1252)
 * - Mojibake fixer + promo/ad/typing-streak cleaner
 * - SRT, WebVTT, ASS/SSA parsing
 * - `isValidIndonesianSubtitle`
 * - `bakeCueAlignment` (FPS scale + shift + piecewise commercial cut segments)
 */
object SubtitleParser {

    private const val KISSKH_TXT1_KEY = "AmSmZVcH93UQUezi"
    private const val KISSKH_TXT1_IV = "ReBKWW8cqdjPEnF6"
    private const val KISSKH_TXT_KEY = "8056483646328763"
    private const val KISSKH_TXT_IV = "6852612370185273"

    private val PROMO_REGEXES = listOf(
        Regex("opensubtitles|subscene|addic7ed|podnapisi|yify|subtitlist|engsub|download\\s+subtitles|support\\s+us\\s+and\\s+become\\s+vip", RegexOption.IGNORE_CASE),
        Regex("diterjemahkan\\s+oleh|alihteks|terjemahan\\s+oleh|subs?\\s+by|synced\\s+and\\s+corrected|Resynced|lebah\\s+ganteng|pein\\s+akatsuki|kurokawa|kopi\\s+sus|moenime|samehadaku|oploverz|otakudesu|kusonime", RegexOption.IGNORE_CASE),
        Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE)
    )

    private val INDONESIAN_COMMON_WORDS = setOf(
        "yang", "dan", "di", "itu", "ini", "tidak", "aku", "kamu", "dia", "kita",
        "kami", "mereka", "untuk", "dengan", "dari", "ke", "pada", "adalah", "akan",
        "bisa", "sudah", "belum", "harus", "tapi", "tetapi", "karena", "jika", "kalau",
        "apa", "kenapa", "mengapa", "siapa", "bagaimana", "dimana", "saja", "juga",
        "ada", "tak", "jangan", "bukan", "sangat", "lebih", "semua", "atau", "seperti",
        "kau", "ku", "nya", "nih", "sih", "dong", "deh", "ya", "iya", "enggak", "gak"
    )

    private val MALAY_EXCLUSIVE_RE = Regex(
        """\b(awak|encik|puan|cikgu|kerana|selepas|sahaja|bercakap|hendak|macam\s+mana|macam\s+tu|macam\s+ni|takde|takkan|korang|diorang|depa|kat\s+sini|kat\s+situ|kat\s+mana|kat\s+dalam|kat\s+luar|pasal\s+apa|bila\s+awak|boleh\s+tak|kenapa\s+awak|apa\s+hal|terima\s+kasih\s+kerana|kerajaan|polis|hospital|pejabat|bilik|kereta|lapangan\s+terbang|seronok|risau|pening|beritahu\s+awak|jumpa\s+awak|tengok\s+ni|jangan\s+risau|betul\s+ke|agaknya|sebenarnya\s+awak|khabar|perkataan|pelajar|kolej|universiti|semester\s+akhir|emak|bapa|datuk)\b""",
        RegexOption.IGNORE_CASE
    )
    private val INDO_EXCLUSIVE_RE = Regex(
        """\b(kamu|anda|kalian|karena|setelah|saja|bicara|ngomong|ingin|nggak|enggak|gak|udah|banget|gimana|kenapa\s+kamu|terima\s+kasih\s+karena|pemerintah|polisi|rumah\s+sakit|kantor|kamar|mobil|bandara|senang|khawatir|pusing|bilang|lihat\s+ini|jangan\s+khawatir|beneran|memangnya|sebenarnya\s+kamu|kabar|mahasiswa|kampus|universitas|semester\s+terakhir|ayah|ibu|kakek)\b""",
        RegexOption.IGNORE_CASE
    )

    fun decryptKissKhSubtitleIfNeeded(rawText: String, url: String): String {
        val low = url.lowercase()
        val isTxt1 = low.contains(".txt1")
        val isTxt = low.contains(".txt") && !low.contains(".srt") && !low.contains(".vtt") && !low.contains(".ass")
        val trimmedWhole = rawText.trim()
        val hasSubtitleMarkers = rawText.contains("-->") || rawText.contains("Dialogue:", ignoreCase = true)
        val looksLikeWholeCipher = !hasSubtitleMarkers && trimmedWhole.length >= 24 &&
            trimmedWhole.matches(Regex("^[A-Za-z0-9+/=\\r\\n]+$"))
        val looksLineCipher = !hasSubtitleMarkers && (rawText.contains("kisskh", true) || rawText.lineSequence().take(12).count {
            val t = it.trim()
            t.length >= 16 && !t.all { ch -> ch.isDigit() } && t.matches(Regex("^[A-Za-z0-9+/=]{16,}$"))
        } >= 3)
        if (!isTxt1 && !isTxt && !looksLikeWholeCipher && !looksLineCipher) return rawText

        val primary = if (isTxt1) (KISSKH_TXT1_KEY to KISSKH_TXT1_IV) else (KISSKH_TXT_KEY to KISSKH_TXT_IV)
        val secondary = if (isTxt1) (KISSKH_TXT_KEY to KISSKH_TXT_IV) else (KISSKH_TXT1_KEY to KISSKH_TXT1_IV)

        fun isValidDecoded(s: String?): Boolean {
            if (s.isNullOrBlank()) return false
            if (!s.contains("-->") && !s.contains("Dialogue:", ignoreCase = true)) return false
            val badChars = s.count { it == '\uFFFD' || (it.code in 0..8) || it.code == 11 || it.code == 12 || (it.code in 14..31) }
            return badChars * 5 <= s.length
        }

        fun tryDecryptWith(keyIv: Pair<String, String>): String {
            if (looksLikeWholeCipher) {
                val wholeDecoded = decryptAes128CbcLine(trimmedWhole.replace(Regex("\\s+"), ""), keyIv.first, keyIv.second)
                if (isValidDecoded(wholeDecoded)) return wholeDecoded!!
            }
            val lines = rawText.replace("\r\n", "\n").split('\n')
            val decodedLines = lines.map { line ->
                val trimmed = line.trim()
                val looksCipher = trimmed.length >= 16 &&
                    !trimmed.contains("-->") &&
                    !trimmed.all { it.isDigit() } &&
                    trimmed.matches(Regex("^[A-Za-z0-9+/=]{16,}$"))
                if (looksCipher) decryptAes128CbcLine(trimmed, keyIv.first, keyIv.second) ?: line else line
            }
            return decodedLines.joinToString("\n")
        }

        val attempt1 = tryDecryptWith(primary)
        if (isValidDecoded(attempt1)) return attempt1
        val attempt2 = tryDecryptWith(secondary)
        return if (isValidDecoded(attempt2)) attempt2 else rawText
    }

    private fun decryptAes128CbcLine(b64: String, keyStr: String, ivStr: String): String? {
        return try {
            val cipherBytes = decodeBase64Compat(b64)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            val secretKey = SecretKeySpec(keyStr.toByteArray(Charsets.UTF_8), "AES")
            val ivSpec = IvParameterSpec(ivStr.toByteArray(Charsets.UTF_8))
            cipher.init(Cipher.DECRYPT_MODE, secretKey, ivSpec)
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeBase64Compat(b64: String): ByteArray {
        return try {
            java.util.Base64.getMimeDecoder().decode(b64)
        } catch (_: Throwable) {
            android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
        }
    }

    fun decodeRawBytes(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) {
                return String(bytes, 2, bytes.size - 2, Charset.forName("UTF-16LE"))
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return String(bytes, 2, bytes.size - 2, Charset.forName("UTF-16BE"))
            }
            if (bytes.size >= 16 && bytes.size % 2 == 0) {
                var evenZeros = 0
                var oddZeros = 0
                val samplePairs = minOf(bytes.size / 2, 128)
                for (i in 0 until samplePairs) {
                    if (bytes[i * 2].toInt() == 0) evenZeros++
                    if (bytes[i * 2 + 1].toInt() == 0) oddZeros++
                }
                if (oddZeros > samplePairs / 3 && evenZeros < samplePairs / 8) {
                    return String(bytes, Charset.forName("UTF-16LE"))
                }
                if (evenZeros > samplePairs / 3 && oddZeros < samplePairs / 8) {
                    return String(bytes, Charset.forName("UTF-16BE"))
                }
            }
        }
        val start = if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) 3 else 0

        val utf8 = String(bytes, start, bytes.size - start, Charsets.UTF_8)
        // Fall back to Windows-1252 if any invalid UTF-8 replacement chars appear
        val badChars = utf8.count { it == '\uFFFD' }
        return if (badChars > 0) {
            String(bytes, start, bytes.size - start, Charset.forName("windows-1252"))
        } else {
            fixMojibake(utf8)
        }
    }

    private fun fixMojibake(s: String): String {
        return s.replace("â€™", "'")
            .replace("â€˜", "'")
            .replace("â€œ", "\"")
            .replace("â€\u009D", "\"")
            .replace("â€“", "-")
            .replace("â€”", "-")
            .replace("â€¦", "...")
            .replace("Â ", " ")
            .replace("Ã¡", "á")
            .replace("Ã ", "à")
            .replace("Ã©", "é")
            .replace("Ã¨", "è")
            .replace("Ãª", "ê")
            .replace("Ã­", "í")
            .replace("Ã³", "ó")
            .replace("Ãº", "ú")
            .replace("Ã¼", "ü")
            .replace("Ã±", "ñ")
            .replace("Ã§", "ç")
    }

    fun parseToCues(rawContent: String, urlHint: String = ""): List<SubtitleCue> {
        var text = decryptKissKhSubtitleIfNeeded(rawContent, urlHint)
        text = fixMojibake(text).replace("\r\n", "\n").replace("\r", "\n").trimStart('\uFEFF')

        val rawCues = when {
            text.contains("[Events]", ignoreCase = true) || text.contains("Dialogue:", ignoreCase = true) ->
                parseAssSsa(text)
            else -> parseSrtOrVtt(text)
        }

        // Filter promos & typing animation artifacts & dedup
        val cleaned = mutableListOf<SubtitleCue>()
        for (c in rawCues) {
            val cleanTxt = cleanCueText(c.text)
            if (cleanTxt.isBlank()) continue
            if (isPromoCue(cleanTxt)) continue
            if (cleaned.isNotEmpty()) {
                val prev = cleaned.last()
                if (prev.text == cleanTxt && kotlin.math.abs(c.start - prev.end) < 0.35) {
                    cleaned[cleaned.lastIndex] = prev.copy(end = maxOf(prev.end, c.end))
                    continue
                }
            }
            cleaned.add(c.copy(text = cleanTxt))
        }
        return collapseTypingStreaks(cleaned)
    }

    private fun parseSrtOrVtt(text: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        val timeRe = Regex("""(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{2}):(\d{2})[.,](\d{1,3})""")
        val lines = text.lines()
        var activeStart = -1.0
        var activeEnd = -1.0
        val bodyLines = mutableListOf<String>()

        fun flushCue(stripTrailingCueIndex: Boolean = false) {
            if (activeStart >= 0.0 && activeEnd > activeStart) {
                if (stripTrailingCueIndex) {
                    while (bodyLines.isNotEmpty() && bodyLines.last().all { it.isDigit() }) {
                        bodyLines.removeAt(bodyLines.lastIndex)
                    }
                }
                val body = bodyLines.joinToString("\n").trim()
                if (body.isNotEmpty()) {
                    cues.add(SubtitleCue(activeStart, activeEnd, body))
                }
            }
            activeStart = -1.0
            activeEnd = -1.0
            bodyLines.clear()
        }

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            val m = timeRe.find(trimmed)
            if (m != null) {
                // If previous cue forgot blank line, trailing pure digits were its next cue index
                flushCue(stripTrailingCueIndex = true)
                val s = parseTimestamp(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
                val e = parseTimestamp(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
                if (e > s) {
                    activeStart = s
                    activeEnd = e
                }
            } else if (trimmed.isEmpty()) {
                flushCue()
            } else if (activeStart >= 0.0) {
                bodyLines.add(rawLine.trimEnd())
            }
        }
        flushCue()
        return cues.sortedBy { it.start }
    }

    private fun parseAssSsa(text: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        var formatFields = listOf("Layer", "Start", "End", "Style", "Name", "MarginL", "MarginR", "MarginV", "Effect", "Text")
        var inEvents = false
        for (line in text.lines()) {
            val t = line.trim()
            if (t.startsWith("[")) {
                inEvents = t.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents && !t.startsWith("Dialogue:", ignoreCase = true)) continue
            if (t.startsWith("Format:", ignoreCase = true)) {
                formatFields = t.substringAfter(":").split(",").map { it.trim() }
                continue
            }
            if (t.startsWith("Dialogue:", ignoreCase = true)) {
                val payload = t.substringAfter(":")
                val parts = payload.split(",", limit = formatFields.size)
                if (parts.size < formatFields.size) continue
                val startIdx = formatFields.indexOfFirst { it.equals("Start", true) }.takeIf { it >= 0 } ?: 1
                val endIdx = formatFields.indexOfFirst { it.equals("End", true) }.takeIf { it >= 0 } ?: 2
                val textIdx = formatFields.indexOfFirst { it.equals("Text", true) }.takeIf { it >= 0 } ?: (parts.size - 1)
                val start = parseAssTime(parts[startIdx].trim())
                val end = parseAssTime(parts[endIdx].trim())
                if (end <= start) continue
                // Skip pure vector drawing commands `{\p1}`
                val rawBody = parts[textIdx]
                if (Regex("""\{[^}]*\\p[1-9][^}]*\}""").containsMatchIn(rawBody)) continue
                val cleanAss = rawBody
                    .replace(Regex("""\{[^}]*\}"""), "")
                    .replace("\\N", "\n")
                    .replace("\\n", "\n")
                    .replace("\\h", " ")
                    .trim()
                if (cleanAss.isNotEmpty()) cues.add(SubtitleCue(start, end, cleanAss))
            }
        }
        return cues.sortedBy { it.start }
    }

    private fun parseTimestamp(hStr: String, mStr: String, sStr: String, msStr: String): Double {
        val h = hStr.toDoubleOrNull() ?: 0.0
        val m = mStr.toDoubleOrNull() ?: 0.0
        val s = sStr.toDoubleOrNull() ?: 0.0
        val paddedMs = msStr.padEnd(3, '0').take(3).toDoubleOrNull() ?: 0.0
        return h * 3600.0 + m * 60.0 + s + paddedMs / 1000.0
    }

    private fun parseAssTime(ts: String): Double {
        val p = ts.split(':')
        if (p.size != 3) return 0.0
        val h = p[0].toDoubleOrNull() ?: 0.0
        val m = p[1].toDoubleOrNull() ?: 0.0
        val sc = p[2].replace(',', '.').toDoubleOrNull() ?: 0.0
        return h * 3600.0 + m * 60.0 + sc
    }

    private fun cleanCueText(raw: String): String {
        return raw
            .replace(Regex("""<[^>]+>"""), "")
            .replace(Regex("""\{\\[^}]+\}"""), "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&rsquo;", "'")
            .replace("&lsquo;", "'")
            .replace("&rdquo;", "\"")
            .replace("&ldquo;", "\"")
            .replace("&hellip;", "...")
            .replace("&ndash;", "-")
            .replace("&mdash;", "-")
            .replace("&nbsp;", " ")
            .replace("&rlm;", "")
            .replace("&lrm;", "")
            .replace("\u200F", "")
            .replace("\u200E", "")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .joinToString("\n")
            .trim()
    }

    private fun isPromoCue(text: String): Boolean =
        PROMO_REGEXES.any { it.containsMatchIn(text) }

    private fun collapseTypingStreaks(cues: List<SubtitleCue>): List<SubtitleCue> {
        if (cues.size < 4) return cues
        val out = mutableListOf<SubtitleCue>()
        var i = 0
        while (i < cues.size) {
            val cur = cues[i]
            var j = i
            while (j + 1 < cues.size &&
                cues[j + 1].start - cues[j].start <= 0.25 &&
                cues[j + 1].text.startsWith(cues[j].text.take(4)) &&
                cues[j + 1].text.length >= cues[j].text.length
            ) {
                j++
            }
            if (j - i >= 3) {
                out.add(SubtitleCue(cur.start, cues[j].end, cues[j].text))
                i = j + 1
            } else {
                out.add(cur)
                i++
            }
        }
        return out
    }

    fun isValidIndonesianSubtitle(cues: List<SubtitleCue>): Boolean {
        if (cues.size < 8) return false
        val maxSample = minOf(180, cues.size)
        val step = maxOf(1, cues.size / maxSample)
        val sampleParts = ArrayList<String>(maxSample)
        var i = 0
        while (i < cues.size && sampleParts.size < maxSample) {
            sampleParts.add(cues[i].text.lowercase())
            i += step
        }
        val sample = sampleParts.joinToString(" ")
        val words = sample.split(Regex("""[^a-zA-Z]+""")).filter { it.length >= 2 }
        if (words.size < 20) return false
        val hits = words.count { it in INDONESIAN_COMMON_WORDS }
        val ratio = hits.toDouble() / words.size.toDouble()
        if (hits < 6 || ratio < 0.045) return false

        val malayHits = MALAY_EXCLUSIVE_RE.findAll(sample).count()
        val indoExHits = INDO_EXCLUSIVE_RE.findAll(sample).count()
        if ((malayHits >= 3 && malayHits >= indoExHits) ||
            (malayHits >= 2 && indoExHits == 0) ||
            (malayHits >= 5 && malayHits > indoExHits * 0.75)
        ) {
            return false
        }
        return true
    }

    fun bakeCueAlignment(
        rawCues: List<SubtitleCue>,
        bakeScale: Double = 1.0,
        bakeOffset: Double = 0.0,
        piecewise: List<SubtitlePiecewiseSegment>? = null
    ): List<SubtitleCue> {
        return rawCues.mapNotNull { c ->
            var scale = bakeScale
            var off = bakeOffset
            if (!piecewise.isNullOrEmpty()) {
                val seg = piecewise.firstOrNull { c.start <= it.untilSec } ?: piecewise.last()
                scale = seg.bakeScale
                off = seg.bakeOffset
            }
            val rawStart = c.start * scale + off
            val rawEnd = c.end * scale + off
            if (!rawStart.isFinite() || !rawEnd.isFinite() || rawEnd <= 0.05) {
                return@mapNotNull null
            }
            val s = rawStart.coerceAtLeast(0.0)
            val e = rawEnd.coerceAtLeast(s + 0.15)
            SubtitleCue(s, e, c.text)
        }
    }
}
