package com.enigma.cinema.engine

import android.util.Base64
import com.enigma.cinema.core.model.StreamCandidate
import com.enigma.cinema.core.model.SubtitleTrack
import com.enigma.cinema.core.network.EnigmaHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

data class MediaContext(
    val id: String,
    val mediaType: String, // "anime" | "movie" | "tv" | "drakor" | "series"
    val isMovie: Boolean,
    val isAnime: Boolean,
    val isAnimeMovie: Boolean = false,
    val isDrakor: Boolean,
    val season: Int,
    val ep: Int,
    val title: String,
    val altTitle: String = "",
    val origLang: String = "en",
    val tmdbId: String? = null,
    val imdbId: String? = null,
    val malId: Int? = null,
    val year: String = ""
)

class Extractors(private val http: EnigmaHttpClient) {

    private val kisskhDramaCache = ConcurrentHashMap<String, Pair<Long, JSONObject>>()
    @Volatile
    private var cachedOtakuNonce: Pair<Long, String> = 0L to ""

    fun clearCaches() {
        kisskhDramaCache.clear()
        cachedOtakuNonce = 0L to ""
    }

    /**
     * 1. Megaplay / HiAnime Extractor (Japanese Sub / Original Audio + English Dub if origLang==en)
     */
    suspend fun extractMegaplayAnime(ctx: MediaContext): Pair<List<StreamCandidate>, List<SubtitleTrack>> =
        withContext(Dispatchers.IO) {
            val malId = ctx.malId ?: return@withContext emptyList<StreamCandidate>() to emptyList()
            val origIso = ctx.origLang.lowercase().ifBlank { "ja" }
            val modeKind = if (origIso == "en") "dub" else "sub"
            val label = if (origIso == "en") "Megaplay Original (EN)" else "Megaplay Original (${origIso.uppercase()})"

            try {
                val pageUrl = "https://megaplay.buzz/stream/mal/$malId/${ctx.ep}/$modeKind"
                val html = http.getText(pageUrl, headers = mapOf("Referer" to pageUrl), timeoutMs = 5500L)
                val dataId = Regex("""data-id=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
                    ?: return@withContext emptyList<StreamCandidate>() to emptyList()

                val srcText = http.getText(
                    "https://megaplay.buzz/stream/getSources?id=${enc(dataId)}",
                    headers = mapOf(
                        "Referer" to pageUrl,
                        "Origin" to "https://megaplay.buzz",
                        "X-Requested-With" to "XMLHttpRequest"
                    ),
                    timeoutMs = 5500L
                )
                val srcJson = JSONObject(srcText)
                val sourcesOpt = srcJson.opt("sources")
                var fileUrl = when (sourcesOpt) {
                    is JSONObject -> sourcesOpt.optString("file")
                    is JSONArray -> sourcesOpt.optJSONObject(0)?.optString("file").orEmpty()
                    else -> ""
                }
                var tracksArr = srcJson.optJSONArray("tracks")
                var introObj = srcJson.optJSONObject("intro")
                var outroObj = srcJson.optJSONObject("outro")

                if (fileUrl.isBlank() && srcJson.optString("enc").isNotBlank()) {
                    val reqBody = JSONObject()
                        .put("text", srcJson.optString("enc"))
                        .put("agent", EnigmaHttpClient.DEFAULT_UA)
                        .toString()
                    val decResp = http.smartRequest(
                        url = "https://enc-dec.app/api/dec-megaplay",
                        method = "POST",
                        headers = mapOf("Content-Type" to "application/json"),
                        body = reqBody,
                        timeoutMs = 5500L
                    )
                    val res = runCatching { JSONObject(decResp.text()).optJSONObject("result") }.getOrNull()
                    if (res != null) {
                        fileUrl = res.optString("file")
                        res.optJSONArray("tracks")?.takeIf { it.length() > 0 }?.let { tracksArr = it }
                        res.optJSONObject("intro")?.let { introObj = it }
                        res.optJSONObject("outro")?.let { outroObj = it }
                    }
                }

                val introStart = introObj?.optDouble("start", Double.NaN)?.takeIf { it.isFinite() && it >= 0.0 }
                val introEnd = introObj?.optDouble("end", Double.NaN)?.takeIf {
                    it.isFinite() && introStart != null && it > introStart
                }
                val outroStart = outroObj?.optDouble("start", Double.NaN)?.takeIf { it.isFinite() && it >= 0.0 }
                val outroEnd = outroObj?.optDouble("end", Double.NaN)?.takeIf {
                    it.isFinite() && outroStart != null && it > outroStart
                }

                if (fileUrl.isBlank()) return@withContext emptyList<StreamCandidate>() to emptyList()
                val playHeaders = mapOf("Referer" to "https://megaplay.buzz/", "Origin" to "https://megaplay.buzz")

                val subs = mutableListOf<SubtitleTrack>()
                if (tracksArr != null) {
                    val eligible = (0 until tracksArr.length()).mapNotNull { tracksArr.optJSONObject(it) }
                        .filter { it.optString("kind") != "thumbnails" && it.optString("file").isNotBlank() }

                    val probed = coroutineScope {
                        eligible.map { t ->
                            async {
                                val file = t.optString("file")
                                val size = runCatching {
                                    val hResp = http.smartRequest(url = file, method = "HEAD", headers = playHeaders, timeoutMs = 3200L)
                                    if (hResp.status == 200) hResp.headers["content-length"]?.toLongOrNull() ?: 0L else 0L
                                }.getOrDefault(0L)
                                t to size
                            }
                        }.awaitAll()
                    }

                    fun langKeyOf(lbl: String): String = lbl.replace(Regex("""\s*\d+$"""), "").trim().lowercase().ifBlank { "en" }
                    val maxSizeByLang = probed.groupBy { langKeyOf(it.first.optString("label", "English")) }
                        .mapValues { (_, list) -> list.maxOfOrNull { it.second } ?: 0L }
                    val countByLang = probed.groupingBy { langKeyOf(it.first.optString("label", "English")) }.eachCount()
                    val sorted = probed.sortedByDescending { it.second }

                    for ((t, size) in sorted) {
                        val file = t.optString("file")
                        var lbl = t.optString("label", "English")
                        val lk = langKeyOf(lbl)
                        val langMax = maxSizeByLang[lk] ?: 0L
                        val langCount = countByLang[lk] ?: 1
                        if (size > 0 && langMax > 10000L) {
                            if (size < 7000L) {
                                lbl = "${lbl.replace(Regex("""\s*\d+$"""), "")} (Signs & Songs)"
                            } else if (size == langMax && (langCount > 1 || size >= 15000L)) {
                                lbl = "${lbl.replace(Regex("""\s*\d+$"""), "")} (Full Dialogue)"
                            }
                        }
                        subs.add(
                            SubtitleTrack(
                                url = file,
                                name = lbl,
                                label = lbl,
                                lang = lbl.take(2).lowercase(),
                                provider = "Megaplay",
                                sourceLabel = "Megaplay",
                                headers = playHeaders
                            )
                        )
                    }
                }

                val stream = StreamCandidate(
                    provider = "Megaplay",
                    name = label,
                    url = fileUrl,
                    rawUrl = fileUrl,
                    kind = "hls",
                    quality = "HD",
                    audioLang = origIso,
                    isOriginalAudio = true,
                    headers = playHeaders,
                    introStartSec = introStart?.takeIf { introEnd != null },
                    introEndSec = introEnd,
                    outroStartSec = outroStart?.takeIf { outroEnd != null },
                    outroEndSec = outroEnd
                )
                listOf(stream) to subs
            } catch (_: Exception) {
                emptyList<StreamCandidate>() to emptyList()
            }
        }

    /**
     * 2. KissKH Extractor (Asian Drama / K-Drama / Donghua / Anime with original Asian audio + .txt1/.txt subs)
     */
    suspend fun extractKissKH(ctx: MediaContext): Pair<List<StreamCandidate>, List<SubtitleTrack>> =
        withContext(Dispatchers.IO) {
            try {
                if (ctx.isAnime || ctx.isMovie || ctx.title.isBlank() || (ctx.origLang == "en" && !ctx.isDrakor) ||
                    MediaInspector.isAnimeFranchise(ctx.title) || MediaInspector.isAnimeFranchise(ctx.altTitle)) {
                    return@withContext emptyList<StreamCandidate>() to emptyList()
                }
                val dramaKey = "${ctx.mediaType}:${ctx.tmdbId ?: ctx.id}:${normTokens(ctx.title).joinToString(" ")}:${ctx.season}"
                val cached = kisskhDramaCache[dramaKey]
                var drama: JSONObject? = if (cached != null && System.currentTimeMillis() - cached.first < 1_800_000L) cached.second else null

                if (drama == null) {
                    val queries = listOf(
                        ctx.title,
                        ctx.title.replace(Regex("[:\\-\u2013\u2014].*$"), "").trim(),
                        ctx.altTitle
                    ).filter { it.isNotBlank() }.distinct()

                    var pickedId: String? = null
                    for (q in queries) {
                        val respText = runCatching {
                            http.getText(
                                "https://kisskh.ovh/api/DramaList/Search?q=${enc(q)}&type=0",
                                headers = mapOf("Referer" to "https://kisskh.ovh/"),
                                timeoutMs = 4500L
                            )
                        }.getOrNull() ?: continue
                        val list = runCatching { JSONArray(respText) }.getOrNull() ?: continue
                        pickedId = pickBestKissKhId(list, ctx)
                        if (pickedId != null) break
                    }
                    if (pickedId == null) return@withContext emptyList<StreamCandidate>() to emptyList()

                    drama = runCatching {
                        JSONObject(
                            http.getText(
                                "https://kisskh.ovh/api/DramaList/Drama/$pickedId?isq=false",
                                headers = mapOf("Referer" to "https://kisskh.ovh/"),
                                timeoutMs = 4500L
                            )
                        )
                    }.getOrNull()
                    if (drama != null && (drama.optJSONArray("episodes")?.length() ?: 0) > 0) {
                        kisskhDramaCache[dramaKey] = System.currentTimeMillis() to drama
                    }
                }

                val episodes = drama?.optJSONArray("episodes") ?: return@withContext emptyList<StreamCandidate>() to emptyList()
                var epId = ""
                for (i in 0 until episodes.length()) {
                    val e = episodes.optJSONObject(i) ?: continue
                    val n = e.optDouble("number", -1.0)
                    if (n.toInt() == ctx.ep) {
                        epId = e.opt("id")?.toString().orEmpty()
                        if (n == ctx.ep.toDouble()) break
                    }
                }
                if (epId.isBlank()) return@withContext emptyList<StreamCandidate>() to emptyList()

                val khHeaders = mapOf("Referer" to "https://kisskh.ovh/", "Origin" to "https://kisskh.ovh")
                coroutineScope {
                    val vidEncD = async {
                        runCatching {
                            JSONObject(http.getText("https://enc-dec.app/api/enc-kisskh?text=${enc(epId)}&type=vid", timeoutMs = 4500L))
                                .optString("result")
                        }.getOrNull()
                    }
                    val subEncD = async {
                        runCatching {
                            JSONObject(http.getText("https://enc-dec.app/api/enc-kisskh?text=${enc(epId)}&type=sub", timeoutMs = 4500L))
                                .optString("result")
                        }.getOrNull()
                    }
                    val vKey = vidEncD.await()
                    val sKey = subEncD.await()

                    val vidD = async {
                        if (vKey.isNullOrBlank()) null else {
                            val d1 = runCatching {
                                JSONObject(
                                    http.getText(
                                        "https://kisskh.ovh/api/DramaList/Episode/$epId.png?err=false&ts=&time=&kkey=${enc(vKey)}",
                                        headers = khHeaders,
                                        timeoutMs = 4800L
                                    )
                                )
                            }.getOrNull()
                            if (d1?.optString("Video")?.isNotBlank() == true) d1 else {
                                runCatching {
                                    JSONObject(
                                        http.getText(
                                            "https://kisskh.co/api/DramaList/Episode/$epId.png?err=false&ts=&time=&kkey=${enc(vKey)}",
                                            headers = khHeaders,
                                            timeoutMs = 4500L
                                        )
                                    )
                                }.getOrNull()
                            }
                        }
                    }
                    val subD = async {
                        if (sKey.isNullOrBlank()) null else {
                            runCatching {
                                JSONArray(
                                    http.getText(
                                        "https://kisskh.ovh/api/Sub/$epId?kkey=${enc(sKey)}",
                                        headers = khHeaders,
                                        timeoutMs = 4200L
                                    )
                                )
                            }.getOrNull()
                        }
                    }

                    val vidJson = vidD.await()
                    val subArr = subD.await()
                    val streams = mutableListOf<StreamCandidate>()
                    val subs = mutableListOf<SubtitleTrack>()

                    val videoUrl = normalizeUrl(vidJson?.optString("Video").orEmpty())
                    if (videoUrl.isNotBlank()) {
                        streams.add(
                            StreamCandidate(
                                provider = "KissKH",
                                name = "KissKH (${ctx.origLang.uppercase().ifBlank { "KO" }})",
                                url = videoUrl,
                                rawUrl = videoUrl,
                                kind = if (videoUrl.contains(".m3u8", true)) "hls" else "mp4",
                                quality = "HD",
                                audioLang = ctx.origLang.ifBlank { "ko" },
                                isOriginalAudio = true,
                                headers = khHeaders
                            )
                        )
                    }

                    if (subArr != null) {
                        for (i in 0 until subArr.length()) {
                            val s = subArr.optJSONObject(i) ?: continue
                            val src = normalizeUrl(s.optString("src"))
                            if (src.isBlank()) continue
                            val lbl = s.optString("label").ifBlank { s.optString("land", "en") }
                            val lang = s.optString("land", "en")
                            subs.add(
                                SubtitleTrack(
                                    url = src,
                                    name = lbl,
                                    label = lbl,
                                    lang = lang,
                                    provider = "KissKH",
                                    sourceLabel = "KissKH",
                                    headers = khHeaders
                                )
                            )
                        }
                    }
                    streams to subs
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList<StreamCandidate>() to emptyList()
            }
        }

    internal fun pickBestKissKhId(list: JSONArray, ctx: MediaContext): String? {
        fun cleanNorm(s: String): String = s.lowercase()
            .replace(Regex("""\(\s*(?:19\d{2}|20\d{2}|dub|sub|season\s*\d+)\s*\)""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""\bseason\s*\d+\b""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()
        val targetClean = cleanNorm(ctx.title)
        val altClean = cleanNorm(ctx.altTitle)
        val targetTokens = normTokens(ctx.title)
        val altTokens = normTokens(ctx.altTitle)
        val wantDub = ctx.origLang.equals("en", ignoreCase = true)
        var bestId: String? = null
        var bestScore = 0
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val id = item.opt("id")?.toString() ?: continue
            val title = item.optString("title")
            val isDubItem = Regex("""\((?:dub|dubbed)\)|\b(?:english|eng)\s+dub\b""", RegexOption.IGNORE_CASE).containsMatchIn(title)
            if (isDubItem && !wantDub) continue

            val itemClean = cleanNorm(title)
            val itemTokens = normTokens(title)

            // CRITICAL: Ensure at least one significant anchor token (>= 4 chars) matches
            val keyAnchors = targetTokens.filter { it.length >= 4 }
            if (keyAnchors.isNotEmpty() && !keyAnchors.any { it in itemTokens }) continue

            val matchRatio = if (targetTokens.isNotEmpty()) targetTokens.count { it in itemTokens }.toFloat() / targetTokens.size else 0f
            val altRatio = if (altTokens.isNotEmpty()) altTokens.count { it in itemTokens }.toFloat() / altTokens.size else 0f
            val bestRatio = maxOf(matchRatio, altRatio)

            // Short titles (<= 2 words) must have 100% token recall
            if (targetTokens.size <= 2 && matchRatio < 1.0f && (altTokens.isEmpty() || altRatio < 1.0f)) continue

            var score = 0
            if (targetClean.isNotBlank() && (itemClean == targetClean || (altClean.isNotBlank() && itemClean == altClean))) {
                score = 150
            } else if (targetClean.length >= 6 && itemClean.startsWith(targetClean)) {
                score = 110
            } else if (bestRatio >= 0.75f) {
                score = (bestRatio * 100).toInt()
            } else {
                // Reject completely if title tokens do not strongly match!
                continue
            }
            if (isDubItem) score -= 80

            val sNumMatch = Regex("""\b(?:season|part|cour)\s*(\d+)\b|\b(\d+)(?:nd|rd|th)\s+season\b|\bS(\d+)\b""", RegexOption.IGNORE_CASE).find(title)
            val listedSeason = sNumMatch?.let { m ->
                (m.groupValues[1].ifBlank { m.groupValues[2] }.ifBlank { m.groupValues[3] }).toIntOrNull()
            } ?: if (ctx.season > 1 && Regex("""(?:^|\s)${ctx.season}(?:$|\s)""").containsMatchIn(title)) ctx.season else null
            if (ctx.season > 1) {
                if (listedSeason == ctx.season) score += 80
                else score -= 60
            } else if (listedSeason != null && listedSeason >= 2) {
                score -= 120
            } else {
                score += 20
            }
            val targetYear = ctx.year.trim().take(4).toIntOrNull()
            if (targetYear != null) {
                val titleYears = Regex("""\b(19\d{2}|20\d{2})\b""").findAll(title).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
                if (titleYears.isNotEmpty()) {
                    if (titleYears.any { kotlin.math.abs(it - targetYear) <= 1 }) score += 40
                    else score -= 100
                }
            }
            if (item.optInt("episodesCount", 0) >= ctx.ep) score += 10
            if (score > bestScore) {
                bestScore = score
                bestId = id
            }
        }
        return if (bestScore > 0) bestId else null
    }

    /**
     * 3. Otakudesu Direct MP4 Extractor (Japanese Audio + Sub Indo Hardsub)
     */
    suspend fun extractOtakudesuDirect(ctx: MediaContext): Pair<List<StreamCandidate>, List<SubtitleTrack>> =
        withContext(Dispatchers.IO) {
            if (!ctx.isAnime || ctx.title.isBlank()) return@withContext emptyList<StreamCandidate>() to emptyList()
            try {
                val queries = listOf(ctx.title, ctx.altTitle).filter { it.isNotBlank() }.distinct()
                var animePageUrl: String? = null
                for (q in queries) {
                    val html = http.getText("https://otakudesu.blog/?s=${enc(q)}&post_type=anime", timeoutMs = 5500L)
                    val doc = Jsoup.parse(html)
                    val links = doc.select(".chivsrc li h2 a").filter { a ->
                        val href = a.attr("href").lowercase()
                        val txt = a.text().lowercase()
                        href.contains("/anime/") && !href.contains("/batch/") && !txt.contains("batch")
                    }
                    if (links.isNotEmpty()) {
                        val targetTokens = normTokens(q)
                        val targetSeason = ctx.season.coerceAtLeast(1)
                        val scored = links.mapNotNull { a ->
                            val txt = a.text()
                            val t = normTokens(txt)
                            val hits = targetTokens.count { it in t }
                            val recall = if (targetTokens.isNotEmpty()) hits.toDouble() / targetTokens.size else 0.0
                            val precision = if (t.isNotEmpty()) hits.toDouble() / t.size else 0.0

                            // Short titles (<= 2 words) must have 100% token recall
                            if (targetTokens.size <= 2 && recall < 1.0) return@mapNotNull null
                            if (recall < 0.75 || precision < 0.35) return@mapNotNull null

                            // Season validation
                            val sNumMatch = Regex("""\b(?:season|part|cour)\s*(\d+)\b|\b(\d+)(?:nd|rd|th)\s+season\b|\bS(\d+)\b""", RegexOption.IGNORE_CASE).find(txt)
                            val trailingS = if (targetSeason > 1 && !q.contains(targetSeason.toString()) && Regex("""(?:^|\s)$targetSeason(?:\s|$)""").containsMatchIn(txt)) targetSeason else null
                            val sNum = sNumMatch?.let { m ->
                                (m.groupValues[1].ifBlank { m.groupValues[2] }.ifBlank { m.groupValues[3] }).toIntOrNull()
                            } ?: trailingS ?: 1
                            if (targetSeason > 1 && sNum != targetSeason) return@mapNotNull null
                            if (targetSeason == 1 && sNum > 1) return@mapNotNull null

                            recall to a.attr("href")
                        }.maxByOrNull { it.first }
                        if (scored != null) {
                            animePageUrl = scored.second
                            break
                        }
                    }
                }
                if (animePageUrl.isNullOrBlank()) return@withContext emptyList<StreamCandidate>() to emptyList()

                val animeHtml = http.getText(animePageUrl, timeoutMs = 5500L)
                val epDoc = Jsoup.parse(animeHtml)
                val epRegex = Regex("""(?:Episode|Eps?)\s*0*${ctx.ep}\b""", RegexOption.IGNORE_CASE)
                val slugRegex = Regex("""-episode-0*${ctx.ep}(?:-|$)""", RegexOption.IGNORE_CASE)
                val epLink = epDoc.select(".episodelist a").firstOrNull { a ->
                    val txt = a.text()
                    val href = a.attr("href")
                    !href.contains("/batch/", true) &&
                        !href.contains("/lengkap/", true) &&
                        !txt.contains("batch", true) &&
                        !txt.contains("lengkap", true) &&
                        (epRegex.containsMatchIn(txt) || slugRegex.containsMatchIn(href))
                }?.attr("href") ?: return@withContext emptyList<StreamCandidate>() to emptyList()

                val epHtml = http.getText(epLink, timeoutMs = 5500L)
                val eDoc = Jsoup.parse(epHtml)
                val outStreams = mutableListOf<StreamCandidate>()

                coroutineScope {
                    val pdrainJobs = eDoc.select(".download a").mapNotNull { el ->
                        val txt = el.text().trim().lowercase()
                        val href = el.attr("href")
                        if (!txt.contains("pdrain") || !href.startsWith("http")) return@mapNotNull null
                        val qTxt = el.closest("li")?.select("strong")?.text()?.trim().orEmpty().ifBlank { "720p" }
                        async(Dispatchers.IO) {
                            val res = runCatching {
                                http.smartRequest(href, maxBytes = 4096, timeoutMs = 4500L)
                            }.getOrNull() ?: return@async null
                            val idMatch = Regex("""pixeldrain\.com/u/([a-zA-Z0-9]+)""").find(res.url) ?: return@async null
                            val qNum = MediaInspector.parseQualityNum(qTxt).takeIf { it > 0 } ?: 720
                            StreamCandidate(
                                provider = "Otakudesu",
                                name = "Otakudesu Pdrain ($qTxt, Sub Indo)",
                                url = "https://pixeldrain.com/api/file/${idMatch.groupValues[1]}",
                                rawUrl = "https://pixeldrain.com/api/file/${idMatch.groupValues[1]}",
                                kind = "mp4",
                                quality = "${qNum}p",
                                audioLang = "ja",
                                isOriginalAudio = true,
                                headers = mapOf("Referer" to "https://pixeldrain.com/")
                            )
                        }
                    }

                    val mirrorJob = async(Dispatchers.IO) {
                        val mirrors = eDoc.select(".mirrorstream a[data-content]").mapNotNull { el ->
                            val txt = el.text().trim().lowercase()
                            val cls = el.closest("ul")?.attr("class").orEmpty()
                            if (txt.contains("desu") && !txt.contains("yourupload")) {
                                (MediaInspector.parseQualityNum(cls).takeIf { it > 0 } ?: 480) to el.attr("data-content")
                            } else null
                        }.sortedByDescending { it.first }
                        if (mirrors.isEmpty()) return@async null
                        val nonce = getOtakudesuNonce(epLink)
                        if (nonce.isBlank()) return@async null

                        for ((qNum, dc) in mirrors.take(2)) {
                            val decoded = runCatching {
                                JSONObject(String(Base64.decode(dc, Base64.DEFAULT), Charsets.UTF_8))
                            }.getOrNull() ?: continue
                            val formBody = "id=${enc(decoded.optString("id"))}&i=${enc(decoded.optString("i"))}&q=${enc(decoded.optString("q"))}&nonce=${enc(nonce)}&action=2a3505c93b0035d3f455df82bf976b84"
                            val ajText = runCatching {
                                http.smartRequest(
                                    "https://otakudesu.blog/wp-admin/admin-ajax.php",
                                    method = "POST",
                                    headers = mapOf("Referer" to epLink),
                                    body = formBody,
                                    contentType = "application/x-www-form-urlencoded",
                                    timeoutMs = 5000L
                                ).text()
                            }.getOrNull() ?: continue
                            val dataB64 = runCatching { JSONObject(ajText).optString("data") }.getOrNull().orEmpty()
                            if (dataB64.isBlank()) continue
                            val iframeHtml = String(Base64.decode(dataB64, Base64.DEFAULT), Charsets.UTF_8)
                            val iframeSrc = Regex("""src=["']([^"']+)["']""").find(iframeHtml)?.groupValues?.get(1) ?: continue
                            val embedHtml = runCatching {
                                http.getText(iframeSrc, headers = mapOf("Referer" to "https://otakudesu.blog/"), timeoutMs = 5000L)
                            }.getOrNull() ?: continue
                            val mp4Url = Regex("""https://[^"'\s]+googlevideo\.com/videoplayback[^"'\s]+""").find(embedHtml)?.value?.replace("&amp;", "&")
                            if (!mp4Url.isNullOrBlank()) {
                                return@async StreamCandidate(
                                    provider = "Otakudesu",
                                    name = "Otakudesu Direct (${qNum}p, Sub Indo)",
                                    url = mp4Url,
                                    rawUrl = mp4Url,
                                    kind = "mp4",
                                    quality = "${qNum}p",
                                    audioLang = "ja",
                                    isOriginalAudio = true,
                                    headers = mapOf("Referer" to iframeSrc)
                                )
                            }
                        }
                        null
                    }

                    outStreams.addAll(pdrainJobs.awaitAll().filterNotNull())
                    mirrorJob.await()?.let { outStreams.add(it) }
                }
                outStreams to emptyList()
            } catch (_: Exception) {
                emptyList<StreamCandidate>() to emptyList()
            }
        }

    private suspend fun getOtakudesuNonce(referer: String): String {
        val now = System.currentTimeMillis()
        if (cachedOtakuNonce.second.isNotBlank() && now - cachedOtakuNonce.first < 600_000L) {
            return cachedOtakuNonce.second
        }
        val resp = runCatching {
            http.smartRequest(
                url = "https://otakudesu.blog/wp-admin/admin-ajax.php",
                method = "POST",
                headers = mapOf("Referer" to referer),
                body = "action=aa1208d27f29ca340c92c66d1926f13f",
                contentType = "application/x-www-form-urlencoded",
                timeoutMs = 4500L
            ).text()
        }.getOrNull() ?: return ""
        val nonce = runCatching { JSONObject(resp).optString("data") }.getOrNull().orEmpty()
        if (nonce.isNotBlank()) cachedOtakuNonce = now to nonce
        return nonce
    }

    /**
     * 4. Torrentio P2P Extractor (routed through local libtorrent4j + HTTP range proxy)
     */
    suspend fun extractTorrentio(ctx: MediaContext): Pair<List<StreamCandidate>, List<SubtitleTrack>> =
        withContext(Dispatchers.IO) {
            try {
                val imdb = ctx.imdbId ?: return@withContext emptyList<StreamCandidate>() to emptyList()
                val treatAsMovie = ctx.isMovie || ctx.isAnimeMovie
                val tType = if (treatAsMovie) "movie" else "series"
                val slug = if (treatAsMovie) imdb else "$imdb:${ctx.season}:${ctx.ep}"
                val json = runCatching {
                    JSONObject(http.getText("https://torrentio.strem.fun/sort=seeders/stream/$tType/$slug.json", timeoutMs = 5500L))
                }.getOrNull() ?: return@withContext emptyList<StreamCandidate>() to emptyList()

                val raw = json.optJSONArray("streams") ?: return@withContext emptyList<StreamCandidate>() to emptyList()
                val origIso = ctx.origLang.lowercase()
                data class ScoredTorrent(val score: Int, val stream: StreamCandidate)
                val list = mutableListOf<ScoredTorrent>()

                for (i in 0 until raw.length()) {
                    val s = raw.optJSONObject(i) ?: continue
                    val hash = s.optString("infoHash")
                    if (hash.isBlank()) continue
                    val title = s.optString("title")
                    if (Regex("\\.(?:avi|wmv|flv|ts|m2ts)\\b", RegexOption.IGNORE_CASE).containsMatchIn(title)) continue
                    val seeds = Regex("""(?:👤|\uD83D\uDC64)\s*(\d+)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""Seeds?:\s*(\d+)""", RegexOption.IGNORE_CASE).find(title)?.groupValues?.get(1)?.toIntOrNull()
                        ?: 0
                    if (seeds < 20) continue
                    val q = MediaInspector.parseQualityNum("${s.optString("name")} $title")
                    if (q > 1080) continue
                    val isMp4 = Regex("\\.mp4\\b", RegexOption.IGNORE_CASE).containsMatchIn(title)
                    val sizeMatch = Regex("""([\d.]+)\s*(GB|MB)""", RegexOption.IGNORE_CASE).find(title)
                    val sizeGb = if (sizeMatch != null) {
                        val v = sizeMatch.groupValues[1].toDoubleOrNull() ?: 2.0
                        if (sizeMatch.groupValues[2].equals("GB", true)) v else v / 1024.0
                    } else 2.0
                    if (sizeGb > 12.0) continue

                    val isDual = MediaInspector.DUAL_AUDIO_RE.containsMatchIn(title) && origIso != "hi"
                    val isForeignDub = MediaInspector.hasForeignDubTag(title, origIso) || isDual ||
                        (MediaInspector.FOREIGN_TORRENT_RE.containsMatchIn(title) && origIso.isNotBlank() &&
                            (origIso !in setOf("es", "fr", "it", "de", "ru", "pl", "pt", "tr") || !MediaInspector.matchesAudioLang(title, origIso, false)))

                    val isH264 = Regex("\\b(x264|h\\.?264|avc)\\b", RegexOption.IGNORE_CASE).containsMatchIn(title)
                    val isHevc = Regex("\\b(x265|h\\.?265|hevc|10bit|hi10p)\\b", RegexOption.IGNORE_CASE).containsMatchIn(title)
                    val isDolbyVision = Regex("\\b(dv|dovi|dolby\\.?vision|hdr10\\+)\\b", RegexOption.IGNORE_CASE).containsMatchIn(title)
                    val isAv1 = Regex("\\bav1\\b", RegexOption.IGNORE_CASE).containsMatchIn(title)
                    val fileIdx = if (s.has("fileIdx") && !s.isNull("fileIdx")) s.optInt("fileIdx") else null
                    val score = (if (seeds < 15) -380 else 0) +
                        (if (isMp4 && seeds >= 10) 680 else if (isMp4) 240 else 0) +
                        (if (isH264) 240 else 0) +
                        (if (isHevc) -420 else 0) +
                        (if (isDolbyVision) -650 else 0) +
                        (if (isAv1) -520 else 0) +
                        (if ((fileIdx ?: 0) > 60) -200 else 0) +
                        (if (sizeGb > 6.0) -320 else 0) +
                        (if (isForeignDub) -550 else 200) +
                        minOf(q, 1080) +
                        minOf(seeds, 500)

                    val extraTrackers = buildList {
                        val srcArr = s.optJSONArray("sources")
                        if (srcArr != null) {
                            for (si in 0 until srcArr.length()) {
                                val src = srcArr.optString(si).trim()
                                val tr = src.removePrefix("tracker:").trim()
                                if (TorrentEngine.isLiveTrackerUrl(tr)) {
                                    add(tr)
                                }
                            }
                        }
                    }
                    val allTrackers = (TorrentEngine.TRACKERS + extraTrackers).distinct()
                    val trackersQuery = allTrackers.joinToString("") { "&tr=${enc(it)}" }
                    val dn = "${ctx.title.ifBlank { "video" }}.${ctx.season}x${ctx.ep}"
                    val magnet = "magnet:?xt=urn:btih:$hash&dn=${enc(dn)}$trackersQuery"

                    list.add(
                        ScoredTorrent(
                            score,
                            StreamCandidate(
                                provider = "Torrentio P2P",
                                name = "WebTorrent ${if (q > 0) "${q}p" else "HD"} ($seeds seeds${if (isMp4) ", MP4" else ""}${if (isForeignDub) ", Multi/Dub" else ""})",
                                url = magnet,
                                rawUrl = magnet,
                                kind = "p2p",
                                quality = if (q > 0) "${q}p" else "1080p",
                                size = if (sizeMatch != null) "${sizeMatch.groupValues[1]} ${sizeMatch.groupValues[2]}" else "",
                                audioLang = if (isForeignDub) "multi" else ctx.origLang.ifBlank { "en" },
                                isOriginalAudio = !isForeignDub,
                                wrongDefaultAudio = isForeignDub,
                                isDub = isForeignDub,
                                isP2P = true,
                                infoHash = hash,
                                magnet = magnet,
                                fileIdx = fileIdx,
                                seeds = seeds
                            )
                        )
                    )
                }

                val cleanOrig = list.filter { !it.stream.wrongDefaultAudio && !it.stream.isDub }
                val pool = cleanOrig.ifEmpty { list }
                val topStreams = pool.sortedByDescending { it.score }.take(6).map { it.stream }
                topStreams to emptyList()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList<StreamCandidate>() to emptyList()
            }
        }

    private fun normTokens(s: String): Set<String> =
        s.lowercase().replace(Regex("[^\\p{L}\\p{Nd}\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 }
            .toSet()

    private fun normalizeUrl(u: String): String =
        if (u.trim().startsWith("//")) "https:${u.trim()}" else u.trim()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
