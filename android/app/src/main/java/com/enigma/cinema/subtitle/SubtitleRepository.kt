package com.enigma.cinema.subtitle

import android.content.ContentResolver
import android.net.Uri
import com.enigma.cinema.core.model.SubtitleCue
import com.enigma.cinema.core.model.SubtitleTrack
import com.enigma.cinema.core.network.EnigmaHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import org.jsoup.Jsoup

/**
 * Full ENIGMA Multi-Source Subtitle & Google Translate Engine:
 * - Queries OpenSubtitles REST (`rest.opensubtitles.org` -> `subs5.strem.io`), Stremio OpenSubtitles v3 (`opensubtitles-v3.strem.io`),
 *   and merges provider WEB-DL / Vidlink / KissKH / Megaplay tracks.
 * - Scores Indonesian subtitles (`isValidIndonesianSubtitle`) & release group sync hints.
 * - Translates English/Foreign subtitles batch-by-batch to Indonesian via dual Google Translate backends
 *   (`translate.google.com/_/TranslateWebserverUi/data/batchexecute` MkEWBc + `translate.googleapis.com/translate_a/single?client=gtx`).
 * - Imports local `.srt`/`.vtt`/`.ass` files picked via Android SAF (`ContentResolver`).
 */
class SubtitleRepository(private val http: EnigmaHttpClient) {

    companion object {
        private val EP_TAG_RE = Regex("\\bS0*(\\d{1,2})[._\\s-]*E0*(\\d{1,3})\\b|\\b0*(\\d{1,2})x0*(\\d{1,3})\\b", RegexOption.IGNORE_CASE)
        private val WEBDL_RE = Regex("\\b(?:web[-_. ]?dl|web[-_. ]?rip|nf|netflix|amzn|amazon|dsnp|disney\\+?|hmax|atvp|hulu|k-?web)\\b", RegexOption.IGNORE_CASE)
        private val BLURAY_RE = Regex("\\b(?:blu[-_. ]?ray|bdrip|brrip|remux)\\b", RegexOption.IGNORE_CASE)
        private val HDTV_RE = Regex("\\b(?:hdtv|tvrip)\\b", RegexOption.IGNORE_CASE)
        private val CAM_RE = Regex("\\b(?:hd)?cam(?:[-_. ]?rip)?\\b|\\b(?:telesync|hdts|telecine|screener|workprint)\\b", RegexOption.IGNORE_CASE)
        private val MALAY_LABEL_RE = Regex("\\b(?:malay|melayu|malaysia|bahasa\\s*melayu|bahasa\\s*malaysia|sub\\s*melayu|may|ms|msa|zsm|bm)\\b", RegexOption.IGNORE_CASE)
        private val INDO_HINT_RE = Regex("\\b(?:indonesian|bahasa\\s+indonesia|sub\\s*indo|indo|indonesia|ind|id)\\b", RegexOption.IGNORE_CASE)

        fun isMalayLabelOrCode(langOrCode: String, nameOrLabel: String = ""): Boolean {
            val code = langOrCode.trim().lowercase()
            if (code in setOf("ms", "may", "msa", "zsm")) return true
            return MALAY_LABEL_RE.containsMatchIn("$langOrCode $nameOrLabel")
        }

        fun isWrongEpisodeTag(name: String, targetSeason: Int, targetEp: Int, isSeries: Boolean): Boolean {
            if (!isSeries || name.isBlank()) return false
            val matches = EP_TAG_RE.findAll(name).toList()
            if (matches.isEmpty()) return false
            var hasExact = false
            for (m in matches) {
                val s = (m.groupValues[1].ifBlank { m.groupValues[3] }).toIntOrNull() ?: continue
                val e = (m.groupValues[2].ifBlank { m.groupValues[4] }).toIntOrNull() ?: continue
                if (s == targetSeason && e == targetEp) hasExact = true
            }
            return !hasExact
        }

        fun classifyRelease(name: String): Pair<String?, Int> {
            return when {
                CAM_RE.containsMatchIn(name) -> "CAM" to -80
                WEBDL_RE.containsMatchIn(name) -> "WEB-DL" to 28
                BLURAY_RE.containsMatchIn(name) -> "BluRay" to 22
                HDTV_RE.containsMatchIn(name) -> "HDTV" to 6
                else -> null to 0
            }
        }

        fun getImplicitHeaders(url: String): Map<String, String> {
            val u = url.lowercase()
            return when {
                u.contains("mysubsplay.com") || u.contains("megaplay.buzz") ->
                    mapOf("Referer" to "https://megaplay.buzz/", "Origin" to "https://megaplay.buzz")
                u.contains("kisskh.") ->
                    mapOf("Referer" to "https://kisskh.ovh/", "Origin" to "https://kisskh.ovh")
                u.contains("hakunaymatata.com") || u.contains("vidlink.pro") ->
                    mapOf("Referer" to "https://vidlink.pro/")
                u.contains("yifysubtitles.ch") || u.contains("yts-subs") ->
                    mapOf("Referer" to "https://yifysubtitles.ch/")
                u.contains("hianime.to") ->
                    mapOf("Referer" to "https://hianime.to/")
                u.contains("subf2m.co") ->
                    mapOf("Referer" to url.substringBefore("#").substringBefore("?").removeSuffix("/download"))
                else -> emptyMap()
            }
        }

        internal fun extractEpisodeNumFromZipName(filename: String): Triple<Int, Int, Boolean>? {
            val base = filename.substringAfterLast('/').replace(Regex("""\.(?:srt|vtt|ass|ssa)$""", RegexOption.IGNORE_CASE), "")
            val seMatch = Regex("""(?:s0*(\d{1,2})[\s._-]*e0*(\d{1,3})|(?<![a-z0-9])(\d{1,2})x0*(\d{1,3})(?![a-z0-9]))""", RegexOption.IGNORE_CASE).find(base)
            if (seMatch != null) {
                val s = (seMatch.groupValues[1].ifBlank { seMatch.groupValues[3] }).toIntOrNull() ?: 1
                val e = (seMatch.groupValues[2].ifBlank { seMatch.groupValues[4] }).toIntOrNull() ?: return null
                return Triple(s, e, true)
            }
            val stripped = base.replace(Regex("""\b(?:19\d{2}|20\d{2}|2160p?|1080p?|720p?|480p?|360p?|x26[45]|h\.?26[45]|hevc|10bit|aac\d*|ddp?5\.?1|dts|avc|nf|amzn|web[-_.]?dl|bdrip|bluray|track\d*)\b""", RegexOption.IGNORE_CASE), " ")
            val mEp = Regex("""(?:^|[\s._\-\[\(])(?:ep?|episode)?[\s._-]*0*([1-9]\d{0,2})(?:v\d+)?(?=[\s._\-\]\)]|$)""", RegexOption.IGNORE_CASE).findAll(stripped).lastOrNull()
            val num = mEp?.groupValues?.get(1)?.toIntOrNull() ?: return null
            return Triple(0, num, false)
        }

        private fun readBounded(stream: java.io.InputStream, maxBytes: Int = 4 * 1024 * 1024): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16384)
            var total = 0
            while (total < maxBytes) {
                val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            return out.toByteArray()
        }

        internal fun extractSubtitleFromZipBytes(bytes: ByteArray, season: Int = 1, ep: Int = 0): String? {
            if (bytes.size < 30 || (bytes[0].toInt() and 0xFF) != 0x50 || (bytes[1].toInt() and 0xFF) != 0x4B) return null
            val entries = mutableListOf<Pair<String, ByteArray>>()
            runCatching {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null && entries.size < 64) {
                        val name = entry.name.orEmpty()
                        if (!entry.isDirectory && !name.startsWith("__MACOSX") && !name.contains("/.") &&
                            Regex("""\.(?:srt|vtt|ass|ssa)$""", RegexOption.IGNORE_CASE).containsMatchIn(name)
                        ) {
                            val data = readBounded(zis)
                            if (data.isNotEmpty()) entries.add(name to data)
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
            if (entries.isEmpty()) return null
            val chosen = if (ep > 0 && entries.size > 1) {
                val scored = entries.map { (name, _) ->
                    val info = extractEpisodeNumFromZipName(name)
                    var sc = 0
                    if (info != null) {
                        sc = when {
                            info.third && info.first == season && info.second == ep -> 1000
                            info.second == ep && (info.first == 0 || info.first == season) -> 600
                            info.second != ep -> -500
                            else -> 0
                        }
                    }
                    if (name.endsWith(".srt", true)) sc += 20 else if (name.endsWith(".ass", true)) sc += 15
                    if (Regex("""forced|comment|signs""", RegexOption.IGNORE_CASE).containsMatchIn(name)) sc -= 120
                    sc
                }
                val bestIdx = scored.indices.maxByOrNull { scored[it] }
                if (bestIdx != null && scored[bestIdx] >= 0) entries[bestIdx] else null
            } else null

            val picked = chosen ?: entries.sortedWith(
                compareByDescending<Pair<String, ByteArray>> {
                    when {
                        it.first.endsWith(".srt", true) -> 3
                        it.first.endsWith(".ass", true) -> 2
                        else -> 1
                    }
                }.thenBy { it.first }
            ).first()
            return SubtitleParser.decodeRawBytes(picked.second)
        }
    }

    @Volatile
    private var gtxCooldownUntil = 0L

    private val translatedCache = ConcurrentHashMap<String, List<SubtitleCue>>()
    private val inflightTranslations = ConcurrentHashMap<String, Deferred<List<SubtitleCue>>>()
    private val searchCache = ConcurrentHashMap<String, Pair<Long, List<SubtitleTrack>>>()

    fun clearCache() {
        translatedCache.clear()
        inflightTranslations.clear()
        searchCache.clear()
        gtxCooldownUntil = 0L
    }

    suspend fun searchSubtitlesByQuery(
        query: String,
        season: Int = 1,
        episode: Int = 1,
        isSeries: Boolean = false
    ): List<SubtitleTrack> = withContext(Dispatchers.IO) {
        val cleanQ = query.trim()
        if (cleanQ.length < 2) return@withContext emptyList()
        val encodedQ = URLEncoder.encode(cleanQ, "UTF-8").replace("+", "%20")
        val merged = linkedMapOf<String, SubtitleTrack>()
        fun upsert(t: SubtitleTrack) {
            val prev = merged[canonicalTrackKey(t)]
            if (prev == null || t.score > prev.score) merged[canonicalTrackKey(t)] = t
        }
        val epSeg = if (isSeries) "/episode-$episode" else ""
        val seasonSeg = if (isSeries) "/season-$season" else ""
        try {
            coroutineScope {
                listOf("ind", "eng").map { subLang ->
                    async {
                        runCatching {
                            val resp = http.smartRequest(
                                url = "https://rest.opensubtitles.org/search$epSeg/query-$encodedQ$seasonSeg/sublanguageid-$subLang",
                                headers = mapOf("X-User-Agent" to "TemporaryUserAgent", "Accept" to "application/json"),
                                timeoutMs = 5500L
                            )
                            if (resp.status in 200..299) {
                                parseOpenSubRestArray(resp.text(), season, episode, isSeries = isSeries, checkEpTag = isSeries)
                            } else emptyList()
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten().forEach { upsert(it) }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }
        merged.values.sortedByDescending { it.score }
    }

    private fun canonicalTrackKey(track: SubtitleTrack): String {
        val osFileId = Regex("/file/(\\d+)").find(track.url)?.groupValues?.get(1)
        if (!osFileId.isNullOrBlank()) return "os:$osFileId"
        return "${track.provider.lowercase()}_${track.url}"
    }

    suspend fun searchSubtitles(
        type: String,
        imdbId: String?,
        season: Int,
        episode: Int,
        providerSubs: List<SubtitleTrack>,
        isAnimeMovie: Boolean = false,
        title: String? = null,
        altTitle: String? = null,
        year: String = ""
    ): List<SubtitleTrack> = withContext(Dispatchers.IO) {
        val merged = linkedMapOf<String, SubtitleTrack>()
        fun upsert(track: SubtitleTrack) {
            val key = canonicalTrackKey(track)
            val prev = merged[key]
            if (prev == null || track.score > prev.score) {
                merged[key] = track
            }
        }

        try {
            val isMovie = (type == "movie") || isAnimeMovie
            val cleanImdb = imdbId?.takeIf { it.startsWith("tt") }
            val imdbNum = cleanImdb?.removePrefix("tt")
            val extCacheKey = "$type|${cleanImdb.orEmpty()}|$season|$episode|$isMovie|${title?.lowercase()?.trim().orEmpty()}"

            // 1. Add already extracted provider tracks (WEB-DL / KissKH / Megaplay / Vidlink / Castle)
            providerSubs.forEach { s ->
                val info = "${s.lang} ${s.label} ${s.name}".lowercase()
                if (isMalayLabelOrCode(s.lang, info)) return@forEach
                val isIndo = Regex("\\b(?:ind|id|indo|indonesian)\\b").containsMatchIn(info)
                val isEng = Regex("\\b(?:eng|en|english)\\b").containsMatchIn(info)
                if (!isIndo && !isEng) return@forEach
                val isFullDialogue = info.contains("full dialogue") || info.contains("english 2")
                val isSignsSongs = info.contains("signs & songs") || info.contains("signs and songs") || info.contains("signs")
                val bonus = when {
                    isIndo -> 120
                    isEng -> 70 + (if (isFullDialogue) 40 else if (isSignsSongs) -60 else 0)
                    else -> 20
                }
                upsert(
                    s.copy(
                        isIndo = isIndo,
                        needsTranslation = !isIndo,
                        sourceType = if (isIndo) "id" else "ext",
                        score = bonus + if (s.provider.equals("Vidlink", true) || s.provider.equals("WEB-DL", true)) 30 else 25
                    )
                )
            }

            val cachedExt = searchCache[extCacheKey]?.takeIf {
                System.currentTimeMillis() - it.first < 5 * 60 * 1000L && it.second.isNotEmpty()
            }
            if (cachedExt != null) {
                cachedExt.second.forEach { upsert(it) }
                return@withContext merged.values.sortedByDescending { it.score }
            }

            val extMerged = linkedMapOf<String, SubtitleTrack>()
            fun upsertExt(track: SubtitleTrack) {
                upsert(track)
                val key = canonicalTrackKey(track)
                val prev = extMerged[key]
                if (prev == null || track.score > prev.score) {
                    extMerged[key] = track
                }
            }

            // 2. Query OpenSubtitles REST + Stremio + YIFY (movie) + Subf2m (all types + classic packs) in parallel
            coroutineScope {
                val restIdD = if (cleanImdb != null && imdbNum != null) async { runCatching { fetchOpenSubRest(imdbNum, isMovie, season, episode, "ind") }.getOrDefault(emptyList()) } else null
                val restEnD = if (cleanImdb != null && imdbNum != null) async { runCatching { fetchOpenSubRest(imdbNum, isMovie, season, episode, "eng") }.getOrDefault(emptyList()) } else null
                val stremD = if (cleanImdb != null) async { runCatching { fetchStremioSubs(cleanImdb, isMovie, season, episode, isAnimeSeries = (type == "anime" && !isMovie)) }.getOrDefault(emptyList()) } else null
                val yifyD = if (isMovie && cleanImdb != null) async { runCatching { withTimeoutOrNull(4500L) { fetchYifySubtitles(cleanImdb) } }.getOrNull().orEmpty() } else null
                val subf2mD = if (!title.isNullOrBlank()) async { runCatching { withTimeoutOrNull(4800L) { fetchSubf2mSubtitles(title, altTitle, year, isMovie, season, episode) } }.getOrNull().orEmpty() } else null

                (restIdD?.await().orEmpty() + restEnD?.await().orEmpty() + stremD?.await().orEmpty() + yifyD?.await().orEmpty() + subf2mD?.await().orEmpty())
                    .forEach { row -> upsertExt(row) }
            }

            // 3. Fallback: Query OpenSubtitles by title if Indonesian subtitle is absent or IMDb ID is missing
            val hasIndo = merged.values.any { it.isIndo }
            if ((!hasIndo || cleanImdb == null) && !title.isNullOrBlank()) {
                val byTitle = runCatching {
                    searchSubtitlesByQuery(title, season, episode, isSeries = !isMovie)
                }.getOrDefault(emptyList())
                byTitle.forEach { row -> upsertExt(row) }
            }

            // 4. Verify top Indonesian candidates to reject Malay/fake tracks & demote glitched tracks (bounded 5.2s)
            val topIndoCheck = merged.values.filter { it.isIndo }.sortedByDescending { it.score }.take(10)
            if (topIndoCheck.isNotEmpty()) {
                val updates = withTimeoutOrNull(5200L) {
                    coroutineScope {
                        topIndoCheck.map { tr ->
                            async(Dispatchers.IO) {
                                val key = canonicalTrackKey(tr)
                                val cues = runCatching { withTimeoutOrNull(4000L) { loadAndParseSubtitle(tr) } }.getOrNull()
                                    ?: return@async null
                                if (cues.isEmpty() || !SubtitleParser.isValidIndonesianSubtitle(cues)) {
                                    return@async key to null
                                }
                                var dupOverlap = 0
                                for (i in 1 until cues.size) {
                                    val prevT = cues[i - 1].text.trim()
                                    val curT = cues[i].text.trim()
                                    if (prevT.isEmpty() || curT.isEmpty()) continue
                                    if (curT == prevT) {
                                        dupOverlap++
                                    } else {
                                        val pLines = prevT.lines().map { it.trim() }.filter { it.length >= 8 }
                                        val cLines = curT.lines().map { it.trim() }.filter { it.length >= 8 }
                                        if (cLines.any { cl -> pLines.any { pl -> cl == pl || (pl.length >= 12 && (cl.contains(pl) || pl.contains(cl))) } }) {
                                            dupOverlap++
                                        }
                                    }
                                }
                                if (dupOverlap > 10 || (cues.size > 25 && dupOverlap.toDouble() / cues.size > 0.12)) {
                                    key to tr.copy(score = tr.score - 220, sourceLabel = "${tr.sourceLabel} (Glitch)")
                                } else {
                                    null
                                }
                            }
                        }.awaitAll().filterNotNull()
                    }
                }.orEmpty()
                for ((key, updatedTrack) in updates) {
                    if (updatedTrack == null) {
                        merged.remove(key)
                        extMerged.remove(key)
                    } else {
                        merged[key] = updatedTrack
                        if (extMerged.containsKey(key)) extMerged[key] = updatedTrack
                    }
                }
            }
            if (extMerged.isNotEmpty()) {
                if (searchCache.size >= 40) {
                    val firstKey = searchCache.keys.firstOrNull()
                    if (firstKey != null) searchCache.remove(firstKey)
                }
                searchCache[extCacheKey] = System.currentTimeMillis() to extMerged.values.toList()
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }

        merged.values.sortedByDescending { it.score }
    }

    private suspend fun fetchOpenSubRest(
        imdbNum: String,
        isMovie: Boolean,
        season: Int,
        episode: Int,
        subLang: String
    ): List<SubtitleTrack> {
        val url = if (isMovie) {
            "https://rest.opensubtitles.org/search/imdbid-$imdbNum/sublanguageid-$subLang"
        } else {
            "https://rest.opensubtitles.org/search/episode-$episode/imdbid-$imdbNum/season-$season/sublanguageid-$subLang"
        }
        return try {
            val resp = http.smartRequest(
                url = url,
                headers = mapOf("X-User-Agent" to "TemporaryUserAgent", "Accept" to "application/json"),
                timeoutMs = 5000L
            )
            if (resp.status !in 200..299) return emptyList()
            parseOpenSubRestArray(resp.text(), season, episode, isSeries = !isMovie, checkEpTag = true)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseOpenSubRestArray(
        rawJson: String,
        season: Int,
        episode: Int,
        isSeries: Boolean,
        checkEpTag: Boolean
    ): List<SubtitleTrack> {
        val arr = JSONArray(rawJson)
        return buildList {
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val fileId = s.optString("IDSubtitleFile")
                if (fileId.isBlank() || s.optString("SubBad") == "1") continue
                val fileName = s.optString("SubFileName").ifBlank { s.optString("MovieReleaseName") }
                if (Regex("\\.(txt|nfo|sub|idx)$", RegexOption.IGNORE_CASE).containsMatchIn(fileName)) continue
                val checkStr = "$fileName ${s.optString("MovieReleaseName")}"
                if (checkEpTag && isWrongEpisodeTag(checkStr, season, episode, isSeries)) continue
                val iso = s.optString("ISO639").lowercase()
                val langRaw = s.optString("LanguageName")
                if (isMalayLabelOrCode(iso, "$fileName $langRaw")) continue
                val isIndo = iso == "id" || iso == "ind" || INDO_HINT_RE.containsMatchIn("$fileName $langRaw")
                val isEng = iso == "en" || iso == "eng"
                if (!isIndo && !isEng) continue
                val dlCount = s.optString("SubDownloadsCnt").toIntOrNull() ?: 0
                val dlScore = (dlCount / 200).coerceAtMost(35)
                val (relTag, relScore) = classifyRelease(checkStr)
                val score = (if (isIndo) 100 else if (isEng) 55 else 15) + dlScore + relScore
                val subUrl = "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/$fileId"
                add(
                    SubtitleTrack(
                        url = subUrl,
                        name = fileName.ifBlank { "OpenSubtitles #$fileId" },
                        label = if (isIndo) "Indonesia • OpenSubtitles" else "English • OpenSubtitles",
                        lang = if (isIndo) "id" else if (isEng) "en" else iso,
                        provider = "OpenSubtitles",
                        sourceLabel = relTag ?: "OpenSubtitles",
                        sourceType = "ext",
                        isIndo = isIndo,
                        needsTranslation = !isIndo,
                        score = score
                    )
                )
            }
        }
    }

    private suspend fun fetchStremioSubs(
        imdbId: String,
        isMovie: Boolean,
        season: Int,
        episode: Int,
        isAnimeSeries: Boolean = false
    ): List<SubtitleTrack> {
        suspend fun fetchUrl(url: String): JSONArray? {
            val resp = http.smartRequest(url = url, timeoutMs = 4500L)
            if (resp.status !in 200..299) return null
            return JSONObject(resp.text()).optJSONArray("subtitles")
        }

        val url = if (isMovie) {
            "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
        } else {
            "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$season:$episode.json"
        }
        return try {
            var arr = fetchUrl(url)
            if ((arr == null || arr.length() == 0) && isAnimeSeries && season == 1 && episode == 1) {
                arr = fetchUrl("https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json")
            }
            if (arr == null) return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val subUrl = s.optString("url")
                    if (subUrl.isBlank()) continue
                    val code = s.optString("lang").lowercase()
                    val name = s.optString("subtitleFileName").ifBlank { s.optString("movieReleaseName") }
                    val relGroup = s.optString("releaseGroup")
                    if (isWrongEpisodeTag("$name $relGroup", season, episode, isSeries = !isMovie)) continue
                    if (isMalayLabelOrCode(code, "$name $relGroup")) continue
                    val isIndo = code == "ind" || code == "id" || INDO_HINT_RE.containsMatchIn(name)
                    val isEng = code == "eng" || code == "en"
                    if (!isIndo && !isEng) continue
                    val (relTag, relScore) = classifyRelease(name)
                    add(
                        SubtitleTrack(
                            url = subUrl,
                            name = name.ifBlank { "Stremio OpenSub (${code.uppercase()})" },
                            label = if (isIndo) "Indonesia • Stremio" else "English • Stremio",
                            lang = if (isIndo) "id" else "en",
                            provider = "OpenSubtitles",
                            sourceLabel = relTag ?: "OpenSubtitles v3",
                            sourceType = "ext",
                            isIndo = isIndo,
                            needsTranslation = !isIndo,
                            score = (if (isIndo) 95 else 50) + relScore
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun maybeGunzipBytes(bytes: ByteArray): ByteArray {
        if (bytes.size >= 3 && (bytes[0].toInt() and 0xFF) == 0x1F && (bytes[1].toInt() and 0xFF) == 0x8B) {
            runCatching {
                GZIPInputStream(ByteArrayInputStream(bytes)).use { return readBounded(it) }
            }
        }
        return bytes
    }

    suspend fun loadAndParseSubtitle(track: SubtitleTrack): List<SubtitleCue> = withContext(Dispatchers.IO) {
        val reqHeaders = getImplicitHeaders(track.url) + track.headers
        val resp = http.smartRequest(url = track.url, headers = reqHeaders, timeoutMs = 9500L, maxBytes = 4 * 1024 * 1024)
        if (resp.status !in 200..299 || resp.body.size < 12) return@withContext emptyList()
        val raw = extractSubtitleFromZipBytes(resp.body, track.zipSeason, track.zipEp)
            ?: SubtitleParser.decodeRawBytes(maybeGunzipBytes(resp.body))
        if (raw.trimStart().startsWith("#EXTM3U") || track.url.contains(".m3u8", true) && raw.contains("#EXTINF:")) {
            return@withContext loadHlsVttPlaylistCues(raw, track.url, reqHeaders)
        }
        SubtitleParser.parseToCues(raw, track.url)
    }

    private suspend fun fetchYifySubtitles(imdbId: String): List<SubtitleTrack> {
        if (!imdbId.startsWith("tt")) return emptyList()
        return try {
            val resp = http.smartRequest(url = "https://yifysubtitles.ch/movie-imdb/$imdbId", timeoutMs = 4500L)
            if (resp.status !in 200..299) return emptyList()
            val doc = Jsoup.parse(resp.text())
            buildList {
                for (tr in doc.select("tr")) {
                    val lang = tr.selectFirst(".sub-lang")?.text()?.trim()?.lowercase().orEmpty()
                    val a = tr.selectFirst("td:nth-child(3) a") ?: continue
                    val href = a.attr("href")
                    if (href.isBlank()) continue
                    val isIndo = lang == "indonesian"
                    val isEng = lang == "english"
                    if (!isIndo && !isEng) continue
                    val releaseName = a.text().trim().replace(Regex("subtitle\\s+", RegexOption.IGNORE_CASE), "")
                    if (isIndo && isMalayLabelOrCode(lang, releaseName)) continue
                    val rating = tr.selectFirst(".rating-cell")?.text()?.trim()?.toIntOrNull() ?: 0
                    val zipUrl = "https://yifysubtitles.ch${href.replace(Regex("^/subtitles/"), "/subtitle/")}.zip"
                    val (_, relScore) = classifyRelease(releaseName)
                    add(
                        SubtitleTrack(
                            url = zipUrl,
                            name = releaseName.ifBlank { "YIFY ($lang)" },
                            label = if (isIndo) "Indonesia • YIFY" else "English • YIFY",
                            lang = if (isIndo) "id" else "en",
                            provider = "YIFY",
                            sourceLabel = "YIFY Subtitles",
                            sourceType = "ext",
                            isIndo = isIndo,
                            needsTranslation = !isIndo,
                            headers = mapOf("Referer" to "https://yifysubtitles.ch/"),
                            score = (if (isIndo) 108 else 58) + rating.coerceAtMost(20) + relScore
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchSubf2mSubtitles(
        title: String,
        altTitle: String?,
        year: String,
        isMovie: Boolean,
        season: Int,
        ep: Int
    ): List<SubtitleTrack> {
        val queries = listOfNotNull(title.trim().takeIf { it.isNotBlank() }, altTitle?.trim()?.takeIf { it.isNotBlank() }).distinct().take(2)
        if (queries.isEmpty()) return emptyList()
        fun toks(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim().split(' ').filter { it.isNotBlank() }
        val targetYear = year.trim().take(4).toIntOrNull()

        return try {
            var bestShowHref = ""
            var bestScore = -999
            for (q in queries) {
                val sr = http.smartRequest(
                    url = "https://subf2m.co/subtitles/searchbytitle?query=${URLEncoder.encode(q, "UTF-8")}",
                    timeoutMs = 3200L
                )
                if (sr.status !in 200..299) continue
                val doc = Jsoup.parse(sr.text())
                val qToks = toks(q)
                for (a in doc.select(".title a")) {
                    val href = a.attr("href").trim()
                    val lbl = a.text().trim()
                    if (!href.startsWith("/subtitles/") || lbl.isBlank()) continue
                    if (Regex("""\b(xxx|porn|parody|hentai)\b""", RegexOption.IGNORE_CASE).containsMatchIn(lbl)) continue
                    val yM = Regex("""\((\d{4})\)\s*$""").find(lbl)
                    val candYear = yM?.groupValues?.get(1)?.toIntOrNull()
                    val cToks = toks(lbl.replace(Regex("""\(\d{4}\)\s*$"""), "").trim())
                    val hits = qToks.count { it in cToks }
                    val recall = if (qToks.isNotEmpty()) hits.toDouble() / qToks.size else 0.0
                    if (recall < 0.6) continue
                    var sc = (recall * 100).toInt()
                    if (cToks.size == qToks.size && recall == 1.0) sc += 30
                    if (targetYear != null && candYear != null) {
                        val diff = kotlin.math.abs(candYear - targetYear)
                        if (diff == 0) sc += 80 else if (diff == 1) sc += 35 else if (diff >= 2) sc -= 120
                    }
                    if (!isMovie) {
                        if (season == 1 && Regex("""\bfirst\s*season|\bseason\s*1\b""", RegexOption.IGNORE_CASE).containsMatchIn(lbl)) sc += 30
                        else if (season == 2 && Regex("""\bsecond\s*season|\bseason\s*2\b""", RegexOption.IGNORE_CASE).containsMatchIn(lbl)) sc += 35
                        else if (season == 1 && Regex("""\bsecond\s*season|\bseason\s*[2-9]\b""", RegexOption.IGNORE_CASE).containsMatchIn(lbl)) sc -= 90
                    }
                    if (sc > bestScore) {
                        bestScore = sc
                        bestShowHref = href
                    }
                }
                if (bestScore >= 110) break
            }
            if (bestShowHref.isBlank() || bestScore < 45) return emptyList()

            coroutineScope {
                listOf("indonesian" to true, "english" to false).map { (slug, isIndo) ->
                    async {
                        runCatching {
                            val pageResp = http.smartRequest(url = "https://subf2m.co$bestShowHref/$slug", timeoutMs = 3200L)
                            if (pageResp.status !in 200..299) return@runCatching emptyList<SubtitleTrack>()
                            val doc = Jsoup.parse(pageResp.text())
                            val re = Regex("""^/subtitles/[^/]+/$slug/\d+$""", RegexOption.IGNORE_CASE)
                            val seen = HashSet<String>()
                            buildList {
                                for (a in doc.select("a")) {
                                    val href = a.attr("href").trim()
                                    if (!re.matches(href) || !seen.add(href)) continue
                                    val liText = (a.closest("li.item, li, tr")?.text() ?: a.text())
                                        .replace(Regex("\\s+"), " ").trim()
                                        .replace(Regex("^(?:Indonesian|English)\\s+", RegexOption.IGNORE_CASE), "")
                                        .take(140)
                                    if (!isMovie) {
                                        if (isWrongEpisodeTag(liText, season, ep, isSeries = true)) continue
                                        val sM = Regex("""\bseason\s*(\d+)\b""", RegexOption.IGNORE_CASE).find(liText)
                                        if (sM != null && sM.groupValues[1].toIntOrNull() != season) continue
                                        val rngM = Regex("""\b(?:episode|ep|eps)\.?\s*0*(\d+)\s*(?:-|s/d|to)\s*0*(\d+)\b""", RegexOption.IGNORE_CASE).find(liText)
                                        if (rngM != null) {
                                            val r1 = rngM.groupValues[1].toIntOrNull() ?: 1
                                            val r2 = rngM.groupValues[2].toIntOrNull() ?: 999
                                            if (ep < r1 || ep > r2) continue
                                        }
                                    }
                                    val (_, relScore) = classifyRelease(liText)
                                    add(
                                        SubtitleTrack(
                                            url = "https://subf2m.co$href/download",
                                            name = liText.ifBlank { "Subf2m ($slug)" },
                                            label = if (isIndo) "Indonesia • Subf2m" else "English • Subf2m",
                                            lang = if (isIndo) "id" else "en",
                                            provider = "Subf2m",
                                            sourceLabel = "Subf2m",
                                            sourceType = if (isIndo) "id" else "ext",
                                            isIndo = isIndo,
                                            needsTranslation = !isIndo,
                                            headers = mapOf("Referer" to "https://subf2m.co$href"),
                                            score = (if (isIndo) 128 else 62) + relScore,
                                            zipSeason = season,
                                            zipEp = if (!isMovie) ep else 0
                                        )
                                    )
                                    if (size >= 8) break
                                }
                            }
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun loadHlsVttPlaylistCues(
        playlistText: String,
        playlistUrl: String,
        headers: Map<String, String>
    ): List<SubtitleCue> = coroutineScope {
        val base = runCatching { URI(playlistUrl) }.getOrNull()
        val segUrls = playlistText.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .take(1500)
            .mapNotNull { rel ->
                val cleanRel = rel.replace(" ", "%20").replace("[", "%5B").replace("]", "%5D")
                runCatching { base?.resolve(cleanRel)?.toString() ?: rel }.getOrNull()
            }
        if (segUrls.isEmpty()) return@coroutineScope emptyList()

        val allCues = segUrls.chunked(6).flatMap { chunk ->
            chunk.map { segUrl ->
                async(Dispatchers.IO) {
                    val r = runCatching {
                        http.smartRequest(url = segUrl, headers = headers, timeoutMs = 5000L, maxBytes = 1024 * 1024)
                    }.getOrNull()
                    if (r != null && r.status in 200..299 && r.body.size >= 8) {
                        val txt = SubtitleParser.decodeRawBytes(maybeGunzipBytes(r.body))
                        SubtitleParser.parseToCues(txt, segUrl)
                    } else emptyList()
                }
            }.awaitAll().flatten()
        }
        val sorted = allCues.sortedBy { it.start }
        val deduped = mutableListOf<SubtitleCue>()
        for (c in sorted) {
            val prev = deduped.lastOrNull()
            if (prev != null && prev.text == c.text && kotlin.math.abs(prev.start - c.start) < 0.25) {
                deduped[deduped.lastIndex] = prev.copy(end = maxOf(prev.end, c.end))
            } else {
                deduped.add(c)
            }
        }
        deduped
    }

    suspend fun loadLocalSubtitle(contentResolver: ContentResolver, uri: Uri): List<SubtitleCue> =
        withContext(Dispatchers.IO) {
            val bytes = contentResolver.openInputStream(uri)?.use { readBounded(it) } ?: return@withContext emptyList()
            val raw = SubtitleParser.decodeRawBytes(maybeGunzipBytes(bytes))
            SubtitleParser.parseToCues(raw, uri.lastPathSegment ?: "local.srt")
        }

    internal fun isTranslatedCached(url: String): Boolean = translatedCache.containsKey(url)

    suspend fun translateSubtitleToIndo(track: SubtitleTrack, sourceCues: List<SubtitleCue>? = null): List<SubtitleCue> =
        translateSubtitleToIndoWith(track, sourceCues, ::translateOneBatch)

    internal suspend fun translateSubtitleToIndoWith(
        track: SubtitleTrack,
        sourceCues: List<SubtitleCue>? = null,
        batchTranslator: suspend (List<SubtitleCue>) -> Pair<List<SubtitleCue>, Boolean>
    ): List<SubtitleCue> =
        withContext(Dispatchers.IO) {
            translatedCache[track.url]?.let { return@withContext it }
            val existing = inflightTranslations[track.url]
            if (existing != null && existing.isActive) {
                val joined = runCatching { existing.await() }
                if (joined.isSuccess) return@withContext joined.getOrThrow()
                if (!coroutineContext.isActive) throw (joined.exceptionOrNull() ?: CancellationException())
            }

            val job = async {
                val rawCues = sourceCues ?: loadAndParseSubtitle(track)
                if (rawCues.isEmpty()) return@async emptyList()
                if (SubtitleParser.isValidIndonesianSubtitle(rawCues)) {
                    if (translatedCache.size >= 24) translatedCache.clear()
                    translatedCache[track.url] = rawCues
                    return@async rawCues
                }

                val (translated, succeededBatches, totalBatches) = translateCueBatches(
                    cues = rawCues,
                    batchSize = 35,
                    batchTranslator = batchTranslator
                )
                if (succeededBatches > 0 && succeededBatches * 2 >= totalBatches) {
                    if (translatedCache.size >= 24) translatedCache.clear()
                    translatedCache[track.url] = translated
                    translated
                } else {
                    emptyList()
                }
            }
            inflightTranslations[track.url] = job
            try {
                job.await()
            } finally {
                inflightTranslations.remove(track.url, job)
            }
        }

    private suspend fun translateCueBatches(
        cues: List<SubtitleCue>,
        batchSize: Int = 35,
        batchTranslator: suspend (List<SubtitleCue>) -> Pair<List<SubtitleCue>, Boolean> = ::translateOneBatch
    ): Triple<List<SubtitleCue>, Int, Int> = coroutineScope {
        val batches = cues.chunked(batchSize)
        var succeeded = 0
        val out = mutableListOf<SubtitleCue>()
        val groups = batches.chunked(2)
        for (gi in groups.indices) {
            val results = groups[gi].map { batch -> async { batchTranslator(batch) } }.awaitAll()
            for ((translatedBatch, ok) in results) {
                if (ok) succeeded++
                out.addAll(translatedBatch)
            }
            if (gi + 1 < groups.size) delay(160L)
        }
        Triple(out, succeeded, batches.size)
    }

    private suspend fun translateOneBatch(batch: List<SubtitleCue>): Pair<List<SubtitleCue>, Boolean> {
        val joined = batch.mapIndexed { idx, cue ->
            "<<<$idx>>> ${cue.text.replace('\n', ' ')}"
        }.joinToString("\n")

        for (attempt in 0..1) {
            translateViaGoogleWeb(joined, batch)?.let { out ->
                val changed = out.indices.any { i -> out[i].text.trim() != batch[i].text.trim() }
                if (changed) return out to true
            }
            translateViaGtx(joined, batch)?.let { out ->
                val changed = out.indices.any { i -> out[i].text.trim() != batch[i].text.trim() }
                if (changed) return out to true
            }
            if (attempt == 0) delay(350L)
        }
        return batch to false
    }

    private suspend fun translateViaGoogleWeb(joined: String, batch: List<SubtitleCue>): List<SubtitleCue>? {
        return try {
            val inner = JSONArray()
                .put(JSONArray().put(joined).put("auto").put("id").put(true))
                .put(JSONArray().put(JSONObject.NULL))
                .toString()
            val outer = JSONArray().put(
                JSONArray().put(
                    JSONArray().put("MkEWBc").put(inner).put(JSONObject.NULL).put("generic")
                )
            ).toString()

            val resp = http.smartRequest(
                url = "https://translate.google.com/_/TranslateWebserverUi/data/batchexecute",
                method = "POST",
                headers = mapOf(
                    "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36"
                ),
                body = "f.req=" + URLEncoder.encode(outer, "UTF-8"),
                contentType = "application/x-www-form-urlencoded",
                timeoutMs = 10_000L
            )
            if (resp.status !in 200..299) return null
            val line = resp.text().lines().firstOrNull { it.startsWith("[[\"wrb.fr\"") } ?: return null
            val parsedOuter = JSONArray(line)
            val innerStr = parsedOuter.optJSONArray(0)?.optString(2) ?: return null
            val segs = JSONArray(innerStr).optJSONArray(1)?.optJSONArray(0)?.optJSONArray(0)?.optJSONArray(5) ?: return null
            val sb = StringBuilder()
            for (i in 0 until segs.length()) {
                val piece = segs.optJSONArray(i)?.optString(0).orEmpty()
                if (piece.isNotEmpty()) sb.append(piece).append('\n')
            }
            parseIndexedTranslation(sb.toString(), batch)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun translateViaGtx(joined: String, batch: List<SubtitleCue>): List<SubtitleCue>? {
        if (System.currentTimeMillis() < gtxCooldownUntil) return null
        return try {
            val body = "client=gtx&sl=auto&tl=id&dt=t&q=${URLEncoder.encode(joined, "UTF-8")}"
            val resp = http.smartRequest(
                url = "https://translate.googleapis.com/translate_a/single",
                method = "POST",
                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                body = body,
                contentType = "application/x-www-form-urlencoded",
                timeoutMs = 6000L
            )
            if (resp.status == 429 || resp.status == 403) {
                gtxCooldownUntil = System.currentTimeMillis() + 600_000L
                return null
            }
            val raw = resp.text().trimStart()
            if (raw.startsWith("<")) {
                gtxCooldownUntil = System.currentTimeMillis() + 600_000L
                return null
            }
            if (!raw.startsWith("[")) return null
            val arr = JSONArray(raw).optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                sb.append(arr.optJSONArray(i)?.optString(0).orEmpty())
            }
            parseIndexedTranslation(sb.toString(), batch)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseIndexedTranslation(translatedFull: String, batch: List<SubtitleCue>): List<SubtitleCue>? {
        if (translatedFull.isBlank()) return null
        val byIdx = HashMap<Int, String>()
        val tagRe = Regex("(?:<<<|<<)\\s*(\\d+)\\s*(?:>>>|>>)\\s*")
        val matches = tagRe.findAll(translatedFull).toList()
        if (matches.isNotEmpty()) {
            for (i in matches.indices) {
                val idx = matches[i].groupValues[1].toIntOrNull() ?: continue
                val start = matches[i].range.last + 1
                val end = if (i + 1 < matches.size) matches[i + 1].range.first else translatedFull.length
                val slice = translatedFull.substring(start, end).trim()
                if (slice.isNotEmpty()) byIdx[idx] = slice
            }
            if (byIdx.isNotEmpty()) {
                return batch.mapIndexed { i, c -> c.copy(text = byIdx[i] ?: c.text) }
            }
        }
        val lines = translatedFull.lines().map { it.replace(tagRe, "").trim() }.filter { it.isNotEmpty() }
        return if (lines.size == batch.size) {
            batch.mapIndexed { i, c -> c.copy(text = lines[i]) }
        } else null
    }
}
