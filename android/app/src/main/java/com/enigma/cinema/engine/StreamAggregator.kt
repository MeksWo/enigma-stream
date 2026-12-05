package com.enigma.cinema.engine

import com.enigma.cinema.core.model.MediaDetails
import com.enigma.cinema.core.model.ServerResponsePayload
import com.enigma.cinema.core.model.StreamCandidate
import com.enigma.cinema.core.model.SubtitleTrack
import com.enigma.cinema.core.network.EnigmaHttpClient
import com.enigma.cinema.data.CatalogRepository
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Orchestrates ENIGMA's full multi-source server pipeline (`getVerifiedStreams` parity):
 * 1. Resolves IDs & original language via TMDB + ARM (`arm.haglund.dev`).
 * 2. Runs MegaplayAnime, KissKH, OtakudesuDirect, Torrentio, and QuickJS Nuvio plugins in parallel.
 * 3. Probes HTTP/HLS/MP4/MKV candidates in parallel (resolution via HLS master or H264 SPS, TS PMT audio check,
 *    MKV EBML / MP4 mdhd audio check) while filtering dead links.
 * 4. Ranks Original Audio first, then proxies streams cleanly over `LocalMediaProxyServer`.
 */
class StreamAggregator(
    private val http: EnigmaHttpClient,
    private val extractors: Extractors,
    private val nuvio: NuvioQuickJsRunner,
    private val proxy: LocalMediaProxyServer
) {

    private data class CachedStreamResult(
        val tsMs: Long,
        val payload: ServerResponsePayload,
        val ctx: MediaContext
    )

    private val streamResultCache = ConcurrentHashMap<String, CachedStreamResult>()

    fun clearCache() {
        streamResultCache.clear()
    }

    companion object {
        private const val STREAM_CACHE_TTL_MS = 180_000L
        private val SEQUEL_NUM_RE = Regex(
            "(?:season|part|cour)\\s*(\\d+)|\\b(\\d+)(?:nd|rd|th)\\s+season\\b|\\b(ii|iii|iv|v)\\s*$",
            RegexOption.IGNORE_CASE
        )
        private val ROMAN_SEASON_MAP = mapOf("ii" to 2, "iii" to 3, "iv" to 4, "v" to 5)

        fun mapAnimeSequelSeason(
            title: String,
            altTitle: String,
            year: String,
            tmdbSeasons: JSONArray?
        ): Int {
            val tLower = "$title $altTitle".lowercase()
            val m = SEQUEL_NUM_RE.find(tLower)
            val parsedSeq = when {
                m == null -> 1
                m.groupValues[3].isNotBlank() -> ROMAN_SEASON_MAP[m.groupValues[3].lowercase()] ?: 1
                else -> (m.groupValues[1].ifBlank { m.groupValues[2] }.toIntOrNull() ?: 1).coerceAtLeast(1)
            }
            var bestSeason = parsedSeq
            if (tmdbSeasons != null && tmdbSeasons.length() > 0) {
                val regular = (0 until tmdbSeasons.length())
                    .mapNotNull { tmdbSeasons.optJSONObject(it) }
                    .filter { it.optInt("season_number", 0) > 0 }
                if (regular.size > 1) {
                    val byYear = year.takeIf { it.length >= 4 }?.let { y ->
                        regular.firstOrNull { it.optString("air_date").startsWith(y) }
                    }
                    val matched = byYear
                        ?: if (parsedSeq > 1) {
                            regular.firstOrNull { it.optInt("season_number", 0) == parsedSeq }
                        } else if (Regex("\\bfinal\\s+season\\b", RegexOption.IGNORE_CASE).containsMatchIn(tLower)) {
                            regular.lastOrNull()
                        } else null
                    val matchedNo = matched?.optInt("season_number", 0) ?: 0
                    if (matchedNo > 1) bestSeason = matchedNo
                }
            }
            return bestSeason.coerceAtLeast(1)
        }

        internal fun scoreTitleMatch(candidate: String, target: String): Int {
            fun clean(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
            val cNorm = clean(candidate)
            val tNorm = clean(target)
            if (cNorm.isBlank() || tNorm.isBlank()) return 0
            if (cNorm == tNorm) return 100
            // Distinguish series installments/suffix tokens (e.g. "Mobile Suit Gundam 00" vs "Mobile Suit Gundam", "Code Geass R2" vs "Code Geass")
            val installRe = Regex("\\b(?:[a-z]*\\d+(?:st|nd|rd|th)?|ii|iii|iv)\\b")
            val cNums = installRe.findAll(cNorm).map { it.value }.filter { it.toIntOrNull()?.let { n -> n < 1900 || n > 2050 } != false }.toSet()
            val tNums = installRe.findAll(tNorm).map { it.value }.filter { it.toIntOrNull()?.let { n -> n < 1900 || n > 2050 } != false }.toSet()
            if ((cNums.isNotEmpty() || tNums.isNotEmpty()) && cNums != tNums) return 0
            if (cNorm.startsWith(tNorm) || tNorm.startsWith(cNorm)) {
                val ratio = minOf(cNorm.length, tNorm.length).toDouble() / maxOf(cNorm.length, tNorm.length)
                return if (ratio >= 0.72) 90 else 60
            }
            val cToks = cNorm.split(" ").filter { it.length > 1 }
            val tToks = tNorm.split(" ").filter { it.length > 1 }
            if (tToks.isEmpty()) return 0
            val hits = tToks.count { it in cToks }
            val recall = hits.toDouble() / tToks.size
            val precision = if (cToks.isNotEmpty()) hits.toDouble() / cToks.size else 0.0
            if (tToks.size <= 2) {
                return if (recall == 1.0 && precision >= 0.5) 95 else 0
            }
            return if (recall >= 0.75 && precision >= 0.5) (recall * 100).toInt() else 0
        }
    }

    suspend fun getVerifiedStreams(
        id: String,
        type: String,
        season: Int,
        episode: Int,
        details: MediaDetails? = null,
        allowHighRes: Boolean = false
    ): ServerResponsePayload = withContext(Dispatchers.IO) {
        proxy.start()
        val cacheKey = "${type}:${id}:${season}:${episode}:${allowHighRes}"
        val now = System.currentTimeMillis()
        streamResultCache[cacheKey]?.let { hit ->
            if (now - hit.tsMs < STREAM_CACHE_TTL_MS && hit.payload.streams.isNotEmpty()) {
                val reproxied = rankAndProxifyStreams(hit.payload.streams, hit.ctx, allowHighRes)
                return@withContext hit.payload.copy(streams = reproxied)
            }
        }

        val ctx = resolveMediaContext(id, type, season, episode, details)

        val jobs = coroutineScope {
            val nuvioJob = async {
                if (ctx.tmdbId != null) {
                    val res = withTimeoutOrNull(16_000L) {
                        nuvio.runPlugins(
                            tmdbId = ctx.tmdbId,
                            mediaType = if (ctx.isMovie) "movie" else "tv",
                            season = ctx.season,
                            episode = ctx.ep,
                            origLang = ctx.origLang,
                            expectedTitle = ctx.title,
                            isAnime = ctx.isAnime,
                            expectedYear = ctx.year
                        )
                    }
                    if (res == null) {
                        Log.w("EnigmaStream", "nuvioJob timed out after 16s for tmdb=${ctx.tmdbId}")
                        emptyList<StreamCandidate>() to emptyList()
                    } else {
                        Log.i("EnigmaStream", "nuvioJob returned streams=${res.first.size}, subs=${res.second.size} for tmdb=${ctx.tmdbId}")
                        res
                    }
                } else emptyList<StreamCandidate>() to emptyList()
            }
            val megaplayJob = async {
                if (ctx.isAnime && ctx.malId != null) {
                    withTimeoutOrNull(10_000L) { extractors.extractMegaplayAnime(ctx) }
                        ?: (emptyList<StreamCandidate>() to emptyList())
                } else emptyList<StreamCandidate>() to emptyList()
            }
            val kissKhJob = async {
                if (!ctx.isAnime && !ctx.isMovie && (ctx.isDrakor || ctx.origLang in setOf("ko", "ja", "zh", "th"))) {
                    withTimeoutOrNull(10_000L) { extractors.extractKissKH(ctx) }
                        ?: (emptyList<StreamCandidate>() to emptyList())
                } else emptyList<StreamCandidate>() to emptyList()
            }
            val otakuJob = async {
                if (ctx.isAnime && !ctx.isAnimeMovie) {
                    withTimeoutOrNull(10_000L) { extractors.extractOtakudesuDirect(ctx) }
                        ?: (emptyList<StreamCandidate>() to emptyList())
                } else emptyList<StreamCandidate>() to emptyList()
            }
            val torrentioJob = async {
                if (ctx.imdbId != null) {
                    withTimeoutOrNull(9_000L) { extractors.extractTorrentio(ctx) }
                        ?: (emptyList<StreamCandidate>() to emptyList())
                } else emptyList<StreamCandidate>() to emptyList()
            }

            listOf(nuvioJob, megaplayJob, kissKhJob, otakuJob, torrentioJob).awaitAll()
        }

        val allRawStreams = jobs.flatMap { it.first }.distinctBy { it.url }
        val jobSubs = jobs.flatMap { it.second }

        val nonP2P = allRawStreams.filter { !it.isP2P }
            .sortedWith(
                compareByDescending<StreamCandidate> { !it.wrongDefaultAudio && !it.isDub && it.isOriginalAudio }
                    .thenByDescending { it.kind == "hls" }
                    .thenByDescending { MediaInspector.parseQualityNum(it.quality) }
            )
        val p2p = allRawStreams.filter {
            it.isP2P && it.seeds >= 20 && (allowHighRes || MediaInspector.parseQualityNum(it.quality) <= 1080)
        }
        if (p2p.isNotEmpty() && nonP2P.isEmpty()) {
            proxy.warmTorrentSession()
        }

        // Probe HTTP/HLS/MP4/MKV candidates with bounded socket concurrency so fast HLS providers never starve
        val probeSem = Semaphore(10)
        val probeResults = coroutineScope {
            nonP2P.map { cand ->
                async(Dispatchers.IO) {
                    probeSem.withPermit {
                        withTimeoutOrNull(12_500L) { verifyCandidate(cand, ctx.origLang) }
                    }
                }
            }.awaitAll().filterNotNull()
        }

        val verifiedHttp = probeResults.map { it.first }
        val verifiedSubs = probeResults.flatMap { it.second }
        val allSubs = (jobSubs + verifiedSubs).distinctBy { it.url }

        val verifiedAll = verifiedHttp + p2p
        val ranked = rankAndProxifyStreams(verifiedAll, ctx, allowHighRes)
        val payload = ServerResponsePayload(
            streams = ranked,
            subtitles = allSubs,
            origLang = ctx.origLang,
            imdbId = ctx.imdbId,
            tmdbId = ctx.tmdbId,
            resolvedSeason = ctx.season
        )
        if (ranked.isNotEmpty()) {
            if (streamResultCache.size > 40) {
                val oldestKey = streamResultCache.entries.minByOrNull { it.value.tsMs }?.key
                if (oldestKey != null) streamResultCache.remove(oldestKey)
            }
            streamResultCache[cacheKey] = CachedStreamResult(now, payload, ctx)
        }
        payload
    }

    private suspend fun resolveMediaContext(
        id: String,
        type: String,
        season: Int,
        episode: Int,
        details: MediaDetails?
    ): MediaContext {
        val isAnime = type == "anime"
        val isMovie = type == "movie"
        val isDrakor = type == "drakor" || details?.origLang == "ko"
        val detailsTmdb = details?.tmdbId?.takeIf { it.isNotBlank() }
        val isAnilistSource = isAnime && detailsTmdb != id &&
            (!details?.format.isNullOrBlank() || details?.idMal != null || id.all { it.isDigit() })
        var title = details?.title.orEmpty()
        var altTitle = details?.originalTitle.orEmpty()
        var year = details?.year.orEmpty()
        var origLang = details?.origLang.orEmpty().ifBlank { if (isAnime) "ja" else "" }
        var tmdbId = detailsTmdb ?: if (!isAnime || !isAnilistSource) id else null
        var imdbId = details?.imdbId
        var malId = details?.idMal

        var aniIsMovieFormat = false
        if (isAnime && (tmdbId == null || imdbId == null || malId == null || altTitle.isBlank())) {
            coroutineScope {
                var verifiedMedia: JSONObject? = null

                if (isAnilistSource) {
                    val armDeferred = async {
                        runCatching {
                            JSONObject(http.getText("https://arm.haglund.dev/api/v2/ids?source=anilist&id=${enc(id)}", timeoutMs = 5000L))
                        }.getOrNull()
                    }
                    val aniGqlDeferred = async {
                        val gql = JSONObject().apply {
                            put("query", """query(${'$'}id:Int){Media(id:${'$'}id,type:ANIME){id idMal format countryOfOrigin seasonYear title{romaji english native}}}""")
                            put("variables", JSONObject().put("id", id.toIntOrNull() ?: 0))
                        }.toString()
                        runCatching {
                            val r = http.smartRequest(
                                url = "https://graphql.anilist.co",
                                method = "POST",
                                body = gql,
                                contentType = "application/json",
                                timeoutMs = 5000L
                            )
                            if (r.status in 200..299) JSONObject(r.text()).optJSONObject("data")?.optJSONObject("Media") else null
                        }.getOrNull()
                    }
                    val arm = armDeferred.await()
                    verifiedMedia = aniGqlDeferred.await()
                    if (tmdbId == null) tmdbId = arm?.opt("themoviedb")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                    if (imdbId == null) imdbId = arm?.opt("imdb")?.toString()?.takeIf { it.startsWith("tt") }
                    if (malId == null) {
                        malId = arm?.optInt("myanimelist", 0)?.takeIf { it > 0 }
                            ?: verifiedMedia?.optInt("idMal", 0)?.takeIf { it > 0 }
                    }
                } else if (title.isNotBlank()) {
                    // Search AniList by title to avoid passing TMDB ID into Media(id: $id)
                    val searchDeferred = async {
                        val gql = JSONObject().apply {
                            put("query", """query(${'$'}s:String){Page(page:1,perPage:6){media(search:${'$'}s,type:ANIME){id idMal format countryOfOrigin seasonYear title{romaji english native}}}}""")
                            put("variables", JSONObject().put("s", title))
                        }.toString()
                        runCatching {
                            val r = http.smartRequest(
                                url = "https://graphql.anilist.co",
                                method = "POST",
                                body = gql,
                                contentType = "application/json",
                                timeoutMs = 5000L
                            )
                            if (r.status in 200..299) JSONObject(r.text()).optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media") else null
                        }.getOrNull()
                    }
                    val candArr = searchDeferred.await()
                    if (candArr != null && candArr.length() > 0) {
                        var bestScore = 0
                        var bestItem: JSONObject? = null
                        for (i in 0 until candArr.length()) {
                            val item = candArr.optJSONObject(i) ?: continue
                            val tObj = item.optJSONObject("title")
                            val engT = tObj?.optString("english").orEmpty()
                            val romT = tObj?.optString("romaji").orEmpty()
                            val s1 = scoreTitleMatch(engT, title)
                            val s2 = scoreTitleMatch(romT, title)
                            val maxS = maxOf(s1, s2)
                            if (maxS > bestScore) {
                                bestScore = maxS
                                bestItem = item
                            }
                        }
                        if (bestScore >= 75 && bestItem != null) {
                            verifiedMedia = bestItem
                            val matchedAniId = bestItem.optInt("id", 0).takeIf { it > 0 }
                            if (malId == null) malId = bestItem.optInt("idMal", 0).takeIf { it > 0 }
                            if (matchedAniId != null && (tmdbId == null || imdbId == null)) {
                                runCatching {
                                    val arm = JSONObject(http.getText("https://arm.haglund.dev/api/v2/ids?source=anilist&id=$matchedAniId", timeoutMs = 4500L))
                                    if (tmdbId == null) tmdbId = arm.opt("themoviedb")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                                    if (imdbId == null) imdbId = arm.opt("imdb")?.toString()?.takeIf { it.startsWith("tt") }
                                    if (malId == null) malId = arm.optInt("myanimelist", 0).takeIf { it > 0 }
                                }
                            }
                        }
                    }
                }

                if (verifiedMedia != null) {
                    val fmt = verifiedMedia.optString("format").uppercase()
                    if (fmt == "MOVIE") aniIsMovieFormat = true
                    val co = verifiedMedia.optString("countryOfOrigin").uppercase()
                    origLang = when (co) {
                        "KR" -> "ko"
                        "CN", "TW" -> "zh"
                        else -> origLang.ifBlank { "ja" }
                    }
                    if (year.isBlank()) {
                        verifiedMedia.optInt("seasonYear", 0).takeIf { it > 0 }?.let { year = it.toString() }
                    }
                    val tObj = verifiedMedia.optJSONObject("title")
                    val romT = tObj?.optString("romaji").orEmpty().takeIf { it != "null" }.orEmpty()
                    val natT = tObj?.optString("native").orEmpty().takeIf { it != "null" }.orEmpty()
                    if (altTitle.isBlank()) altTitle = romT.ifBlank { natT }
                }

                if (malId != null && (tmdbId == null || imdbId == null)) {
                    runCatching {
                        val malArm = JSONObject(http.getText("https://arm.haglund.dev/api/v2/ids?source=myanimelist&id=$malId", timeoutMs = 4500L))
                        if (tmdbId == null) tmdbId = malArm.opt("themoviedb")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                        if (imdbId == null) imdbId = malArm.opt("imdb")?.toString()?.takeIf { it.startsWith("tt") }
                    }
                }
            }
        }

        if (isAnime && tmdbId == null && title.isNotBlank()) {
            val sType = if (aniIsMovieFormat) "movie" else "tv"
            runCatching {
                val arr = JSONObject(
                    http.getText(
                        "https://api.themoviedb.org/3/search/$sType?api_key=${CatalogRepository.TMDB_CATALOG_KEY}&query=${enc(title)}",
                        timeoutMs = 4500L
                    )
                ).optJSONArray("results")
                var bestMatch: JSONObject? = null
                var bestScore = -1
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val cand = arr.optJSONObject(i) ?: continue
                        val t1 = cand.optString("name").ifBlank { cand.optString("title") }
                        val t2 = cand.optString("original_name").ifBlank { cand.optString("original_title") }
                        val matchScore = maxOf(scoreTitleMatch(t1, title), scoreTitleMatch(t2, title))
                        if (matchScore < 70) continue
                        val isJaOrAnim = cand.optString("original_language") == "ja" ||
                            (cand.optJSONArray("genre_ids")?.let { g -> (0 until g.length()).any { g.optInt(it) == 16 } } == true)
                        val candYr = cand.optString("first_air_date").ifBlank { cand.optString("release_date") }.take(4).toIntOrNull()
                        val targetYr = year.take(4).toIntOrNull()
                        val yearAdj = if (candYr != null && targetYr != null) {
                            when (kotlin.math.abs(candYr - targetYr)) {
                                0 -> 80
                                1 -> 40
                                else -> -120
                            }
                        } else 0
                        val weighted = matchScore + (if (isJaOrAnim) 50 else 0) + yearAdj
                        if (weighted > bestScore) {
                            bestScore = weighted
                            bestMatch = cand
                        }
                    }
                }
                val foundId = bestMatch?.optInt("id", 0)?.takeIf { it > 0 }?.toString()
                if (foundId != null) tmdbId = foundId
            }
        }

        val isMostlyLatin: (String) -> Boolean = { s ->
            val ascii = s.count { it in 'a'..'z' || it in 'A'..'Z' }
            val nonAscii = s.count { it.code > 127 && Character.isLetter(it) }
            ascii >= nonAscii && Regex("[a-zA-Z]{2,}").containsMatchIn(s)
        }
        val isAnimeMovie = isAnime && (aniIsMovieFormat || details?.format?.equals("MOVIE", ignoreCase = true) == true)
        var resolvedSeason = season.coerceAtLeast(1)
        val needTmdbLookup = tmdbId != null && (
            imdbId == null || origLang.isBlank() || title.isBlank() || !isMostlyLatin(title) ||
                (isAnime && !isMovie && !isAnimeMovie && resolvedSeason <= 1)
            )
        if (needTmdbLookup) {
            val tType = if (isMovie || isAnimeMovie) "movie" else "tv"
            var tmdbJson = runCatching {
                JSONObject(
                    http.getText(
                        "https://api.themoviedb.org/3/$tType/$tmdbId?api_key=${CatalogRepository.TMDB_CATALOG_KEY}&append_to_response=external_ids",
                        timeoutMs = 5000L
                    )
                )
            }.getOrNull()

            if (tmdbJson != null && title.isNotBlank()) {
                val tmdbT = tmdbJson.optString("title").ifBlank { tmdbJson.optString("name") }
                val tmdbOrig = tmdbJson.optString("original_title").ifBlank { tmdbJson.optString("original_name") }
                val s1 = scoreTitleMatch(tmdbT, title)
                val s2 = scoreTitleMatch(tmdbOrig, title)
                val tmdbYr = tmdbJson.optString("release_date").ifBlank { tmdbJson.optString("first_air_date") }.take(4).toIntOrNull()
                val targetYr = year.take(4).toIntOrNull()
                val badYear = tmdbYr != null && targetYr != null && kotlin.math.abs(tmdbYr - targetYr) > 2
                if (maxOf(s1, s2) < 70 || badYear) {
                    // TMDB ID was invalid or mismatched! Discard and search by title + year
                    val srArr = runCatching {
                        JSONObject(
                            http.getText(
                                "https://api.themoviedb.org/3/search/$tType?api_key=${CatalogRepository.TMDB_CATALOG_KEY}&query=${enc(title)}",
                                timeoutMs = 4500L
                            )
                        ).optJSONArray("results")
                    }.getOrNull()
                    var srBest: JSONObject? = null
                    var srBestScore = -1
                    if (srArr != null) {
                        for (i in 0 until srArr.length()) {
                            val cand = srArr.optJSONObject(i) ?: continue
                            val c1 = cand.optString("title").ifBlank { cand.optString("name") }
                            val c2 = cand.optString("original_title").ifBlank { cand.optString("original_name") }
                            val sc = maxOf(scoreTitleMatch(c1, title), scoreTitleMatch(c2, title))
                            if (sc < 70) continue
                            val cYr = cand.optString("release_date").ifBlank { cand.optString("first_air_date") }.take(4).toIntOrNull()
                            val yAdj = if (cYr != null && targetYr != null) (if (kotlin.math.abs(cYr - targetYr) <= 1) 80 else -120) else 0
                            if (sc + yAdj > srBestScore) {
                                srBestScore = sc + yAdj
                                srBest = cand
                            }
                        }
                    }
                    val realId = srBest?.optInt("id", 0)?.takeIf { it > 0 }?.toString()
                    if (realId != null) {
                        tmdbId = realId
                        tmdbJson = runCatching {
                            JSONObject(
                                http.getText(
                                    "https://api.themoviedb.org/3/$tType/$realId?api_key=${CatalogRepository.TMDB_CATALOG_KEY}&append_to_response=external_ids",
                                    timeoutMs = 5000L
                                )
                            )
                        }.getOrNull()
                    }
                }
            }

            if (tmdbJson != null) {
                val enTmdbTitle = tmdbJson.optString("title").ifBlank { tmdbJson.optString("name") }
                if (title.isBlank() || (!isMostlyLatin(title) && isMostlyLatin(enTmdbTitle))) {
                    if (altTitle.isBlank() && title.isNotBlank()) altTitle = title
                    if (enTmdbTitle.isNotBlank()) title = enTmdbTitle
                }
                if (altTitle.isBlank()) altTitle = tmdbJson.optString("original_title").ifBlank { tmdbJson.optString("original_name") }
                if (year.isBlank()) {
                    year = tmdbJson.optString("release_date").ifBlank { tmdbJson.optString("first_air_date") }.take(4)
                }
                if (!isAnime && origLang.isBlank()) origLang = tmdbJson.optString("original_language", "en")
                if (imdbId == null) imdbId = tmdbJson.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.startsWith("tt") }
                if (isAnime && !isMovie && !isAnimeMovie && resolvedSeason <= 1) {
                    resolvedSeason = mapAnimeSequelSeason(title, altTitle, year, tmdbJson.optJSONArray("seasons"))
                }
            } else if (isAnime && !isMovie && !isAnimeMovie && resolvedSeason <= 1) {
                resolvedSeason = mapAnimeSequelSeason(title, altTitle, year, null)
            }
        } else if (isAnime && !isMovie && !isAnimeMovie && resolvedSeason <= 1) {
            resolvedSeason = mapAnimeSequelSeason(title, altTitle, year, null)
        }

        if (origLang.isBlank()) origLang = if (isAnime) "ja" else "en"
        return MediaContext(
            id = id,
            mediaType = type,
            isMovie = isMovie,
            isAnime = isAnime,
            isAnimeMovie = isAnimeMovie,
            isDrakor = isDrakor,
            season = resolvedSeason,
            ep = episode.coerceAtLeast(1),
            title = title,
            altTitle = altTitle,
            origLang = origLang,
            tmdbId = tmdbId,
            imdbId = imdbId,
            malId = malId,
            year = year
        )
    }

    private suspend fun verifyCandidate(cand: StreamCandidate, origLang: String): Pair<StreamCandidate, List<SubtitleTrack>>? {
        val url = cand.url
        if (url.isBlank() || MediaInspector.JUNK_URL_RE.containsMatchIn(url) || MediaInspector.DUB_URL_RE.containsMatchIn(url)) {
            return null
        }

        val mightBeHls = cand.kind == "hls" || (!url.contains(".mp4", true) && !url.contains(".mkv", true))
        val bodyBytes: ByteArray
        val respCt: String
        val rawHead: String
        var totalSizeStr = cand.size

        if (cand.prefetchedMaster.contains("#EXTM3U")) {
            bodyBytes = cand.prefetchedMaster.toByteArray(Charsets.UTF_8)
            respCt = "application/vnd.apple.mpegurl"
            rawHead = cand.prefetchedMaster.take(4096)
        } else {
            val sendRange = !url.contains(".m3u8", true)
            val hdrs = if (sendRange) {
                cand.headers + mapOf("Range" to if (mightBeHls) "bytes=0-262143" else "bytes=0-131071")
            } else {
                cand.headers
            }
            var resp = runCatching {
                http.smartRequest(
                    url = url,
                    headers = hdrs,
                    timeoutMs = 5200L,
                    maxBytes = if (mightBeHls) 262_144 else 131_072,
                    maxTries = 2
                )
            }.getOrNull()

            if (sendRange && (resp == null || resp.status in setOf(400, 403, 405, 416))) {
                resp = runCatching {
                    http.smartRequest(
                        url = url,
                        headers = cand.headers,
                        timeoutMs = 5200L,
                        maxBytes = 262_144,
                        maxTries = 1
                    )
                }.getOrNull()
            }

            val validResp = resp ?: return null
            if (validResp.status !in 200..399 || validResp.body.size < 32) return null
            respCt = validResp.headers["content-type"].orEmpty().lowercase()
            if (totalSizeStr.isBlank()) {
                val crTotal = Regex("/(\\d+)$").find(validResp.headers["content-range"].orEmpty())?.groupValues?.get(1)?.toLongOrNull()
                    ?: validResp.headers["content-length"]?.toLongOrNull()?.takeIf { validResp.status == 200 }
                if (crTotal != null && crTotal > 10 * 1024 * 1024) {
                    totalSizeStr = String.format(java.util.Locale.US, "%.2f GB", crTotal / (1024.0 * 1024.0 * 1024.0))
                }
            }
            bodyBytes = validResp.body
            rawHead = bodyBytes.copyOfRange(0, minOf(bodyBytes.size, 4096)).toString(Charsets.UTF_8)
            val trim = rawHead.trimStart().lowercase()
            if (trim.startsWith("<!doctype") || trim.startsWith("<html") || respCt.contains("text/html")) return null
        }

        val isHls = rawHead.trimStart().startsWith("#EXTM3U") || respCt.contains("mpegurl")
        if (isHls) {
            val fullText = bodyBytes.toString(Charsets.UTF_8)
            val lines = fullText.lines()
            var maxPixels = 0L
            var maxH = 0
            var maxW = 0
            var maxBandwidth = 0
            var bestChildRel: String? = null
            var best1080Pixels = 0L
            var best1080W = 0
            var best1080H = 0
            var best1080Bw = 0
            var best1080ChildRel: String? = null
            var streamInfCount = 0
            val hlsAudioTracks = mutableListOf<Pair<String, String>>() // name to lang
            val embeddedSubs = mutableListOf<SubtitleTrack>()
            val baseUri = runCatching { URI(url) }.getOrNull()

            for (li in lines.indices) {
                val line = lines[li].trim()
                when {
                    line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO", true) -> {
                        val name = Regex("""NAME="([^"]+)"""").find(line)?.groupValues?.get(1).orEmpty()
                        val lang = Regex("""LANGUAGE="([^"]+)"""").find(line)?.groupValues?.get(1).orEmpty()
                        if (name.isNotBlank() || lang.isNotBlank()) hlsAudioTracks.add(name to lang)
                    }
                    line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=SUBTITLES", true) -> {
                        val uriRel = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1).orEmpty()
                        val forced = Regex("""FORCED=YES""", RegexOption.IGNORE_CASE).containsMatchIn(line)
                        if (uriRel.isNotBlank() && !forced) {
                            val absSub = runCatching { baseUri?.resolve(uriRel)?.toString() }.getOrNull()
                            if (!absSub.isNullOrBlank()) {
                                val name = Regex("""NAME="([^"]+)"""").find(line)?.groupValues?.get(1).orEmpty()
                                val lang = Regex("""LANGUAGE="([^"]+)"""").find(line)?.groupValues?.get(1).orEmpty()
                                val lbl = name.ifBlank { lang.ifBlank { "Subtitle" } }
                                embeddedSubs.add(
                                    SubtitleTrack(
                                        url = absSub,
                                        name = lbl,
                                        label = lbl,
                                        lang = lang.ifBlank { "und" },
                                        provider = cand.provider,
                                        sourceLabel = cand.provider,
                                        headers = cand.headers
                                    )
                                )
                            }
                        }
                    }
                    line.startsWith("#EXT-X-STREAM-INF:") -> {
                        streamInfCount++
                        val rm = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE).find(line)
                        val bw = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        val w = rm?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        val h = rm?.groupValues?.get(2)?.toIntOrNull() ?: 0
                        val pixels = w.toLong() * h.toLong()
                        var variantRel: String? = null
                        for (nj in li + 1 until lines.size) {
                            val nl = lines[nj].trim()
                            if (nl.isNotEmpty() && !nl.startsWith("#")) {
                                variantRel = nl
                                break
                            }
                        }
                        if (pixels in 1L..(1920L * 1088L) && (pixels > best1080Pixels || (pixels == best1080Pixels && bw > best1080Bw))) {
                            best1080Pixels = pixels
                            best1080W = w
                            best1080H = h
                            if (bw > 0) best1080Bw = bw
                            if (variantRel != null) best1080ChildRel = variantRel
                        }
                        if (pixels > maxPixels || (pixels == maxPixels && bw > maxBandwidth)) {
                            maxPixels = pixels
                            maxW = w
                            maxH = h
                            if (bw > 0) maxBandwidth = bw
                            if (variantRel != null) bestChildRel = variantRel
                        } else if (maxPixels == 0L && bw > maxBandwidth) {
                            maxBandwidth = bw
                        }
                    }
                }
            }

            var verifiedRes = MediaInspector.qualityFromDims(maxW, maxH)
            val playable1080Tier = MediaInspector.qualityFromDims(best1080W, best1080H)
            var isOrig = cand.isOriginalAudio
            var isDub = cand.isDub
            var wrongDef = cand.wrongDefaultAudio
            var audioLang = cand.audioLang
            var targetPid: Int? = null
            var dropPids: List<Int> = emptyList()
            val origIso = origLang.lowercase()
            var tsInfo: MpegTsInspectResult? = null

            val firstChildRel = best1080ChildRel ?: bestChildRel ?: lines.map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            val firstChildAbs = firstChildRel?.let { runCatching { baseUri?.resolve(it)?.toString() }.getOrNull() }

            var childPlaylistText = fullText
            var playlistBaseUri = baseUri
            if (firstChildAbs != null && (fullText.contains("#EXT-X-STREAM-INF") || firstChildAbs.contains(".m3u8", true))) {
                val subResp = runCatching {
                    http.smartRequest(firstChildAbs, headers = cand.headers, timeoutMs = 4200L, maxBytes = 65_536, maxTries = 2)
                }.getOrNull()
                if (subResp == null || subResp.status !in 200..399) return null
                val subTxt = subResp.text()
                if (!subTxt.contains("#EXTM3U")) return null
                childPlaylistText = subTxt
                playlistBaseUri = runCatching { URI(firstChildAbs) }.getOrNull() ?: baseUri
            }

            val firstSegRel = childPlaylistText.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") && !it.contains(".m3u8", true) }
            val segUrl = firstSegRel?.let { runCatching { playlistBaseUri?.resolve(it)?.toString() }.getOrNull() }

            if (segUrl != null) {
                val segResp = runCatching {
                    http.smartRequest(segUrl, headers = cand.headers, timeoutMs = 2800L, maxBytes = if (cand.needsPmtAudioCheck) 128 * 1024 else 96 * 1024)
                }.getOrNull()
                if (segResp != null && (segResp.status >= 400 || segResp.body.size < 188)) return null
                if (segResp != null && segResp.status in 200..399) {
                    val (cleanSeg, _) = MediaInspector.stripDecoyTsPrefix(segResp.body)
                    if (cleanSeg.size >= 188 && (cleanSeg[0].toInt() and 0xFF) == 0x47) {
                        tsInfo = MediaInspector.inspectMpegTsInfo(cleanSeg)
                        tsInfo.dims?.let { (w, h) ->
                            val spsQ = MediaInspector.qualityFromDims(w, h)
                            if (spsQ.isNotEmpty() && (streamInfCount <= 1 || verifiedRes.isBlank())) {
                                verifiedRes = spsQ
                                maxW = w; maxH = h
                            }
                        }
                    }
                }
            }

            if (origIso.isNotEmpty()) {
                if (hlsAudioTracks.isNotEmpty()) {
                    val hasOrigTrack = hlsAudioTracks.any { (n, l) -> MediaInspector.matchesAudioLang("$n $l", origIso, true) }
                    if (hasOrigTrack) {
                        isOrig = true; wrongDef = false; isDub = false; audioLang = origIso
                    } else {
                        isOrig = false; wrongDef = true; isDub = true
                        audioLang = hlsAudioTracks.firstOrNull()?.second?.ifBlank { hlsAudioTracks.firstOrNull()?.first } ?: "alt"
                    }
                } else if (tsInfo != null && tsInfo.audioStreams.size >= 2) {
                    val matchAud = tsInfo.audioStreams.firstOrNull { MediaInspector.matchesAudioLang(it.lang, origIso, false) }
                    if (matchAud != null) {
                        isOrig = true; wrongDef = false; isDub = false; audioLang = origIso
                        targetPid = matchAud.pid
                        dropPids = tsInfo.audioStreams.filter { it.pid != matchAud.pid }.map { it.pid }
                    } else {
                        isOrig = false; wrongDef = true; isDub = true
                        audioLang = tsInfo.audioStreams.first().lang.ifBlank { "multi" }
                    }
                } else if (tsInfo != null && tsInfo.audioStreams.size == 1) {
                    val aLang = tsInfo.audioStreams.first().lang.lowercase()
                    if (aLang.isNotEmpty() && aLang != "und") {
                        val hasExplicitMismatchTag = cand.wrongDefaultAudio &&
                            cand.audioLang.isNotBlank() &&
                            !Regex("^(?:multi|shared|unverified|alt)$", RegexOption.IGNORE_CASE).matches(cand.audioLang) &&
                            !MediaInspector.matchesAudioLang(cand.audioLang, origIso, false)
                        if (MediaInspector.matchesAudioLang(aLang, origIso, false) && !hasExplicitMismatchTag) {
                            isOrig = true; wrongDef = false; isDub = false; audioLang = origIso
                        } else if (!hasExplicitMismatchTag) {
                            isOrig = false; wrongDef = true; isDub = true; audioLang = aLang
                        }
                    } else if ((cand.needsPmtAudioCheck && origIso != "en") || (cand.provider == "Purstream" && origIso != "fr" && !MediaInspector.matchesAudioLang(cand.name, origIso, false))) {
                        isOrig = false; wrongDef = true; isDub = true
                        audioLang = if (cand.provider == "Purstream") "fr" else "unverified"
                    }
                }
            }

            val effRes = verifiedRes.ifBlank { cand.quality }
            return cand.copy(
                kind = "hls",
                verifiedRes = effRes,
                quality = effRes,
                playable1080Tier = playable1080Tier,
                bitrateBps = when {
                    best1080Bw > 0 && playable1080Tier == effRes -> best1080Bw
                    maxBandwidth > 0 -> maxBandwidth
                    else -> cand.bitrateBps
                },
                size = totalSizeStr,
                width = maxW,
                height = maxH,
                audioLang = audioLang,
                isOriginalAudio = isOrig,
                wrongDefaultAudio = wrongDef,
                isDub = isDub,
                targetAudioPid = targetPid,
                dropAudioPids = dropPids
            ) to embeddedSubs
        }

        // Binary MP4 / MKV check
        val isMkv = url.contains(".mkv", true) || respCt.contains("matroska") ||
            (bodyBytes.size >= 4 && (bodyBytes[0].toInt() and 0xFF) == 0x1A && (bodyBytes[1].toInt() and 0xFF) == 0x45 && (bodyBytes[2].toInt() and 0xFF) == 0xDF && (bodyBytes[3].toInt() and 0xFF) == 0xA3)
        val kind = if (isMkv) "mkv" else "mp4"
        val tracks = if (isMkv) MediaInspector.inspectMkvAudio(bodyBytes) else MediaInspector.inspectMp4Audio(bodyBytes)
        var isOrig = cand.isOriginalAudio
        var wrongDef = cand.wrongDefaultAudio
        var isDub = cand.isDub
        var audioLang = cand.audioLang
        var codecWarning = cand.codecWarning
        val origIso = origLang.lowercase()
        if (!tracks.isNullOrEmpty()) {
            val defTrack = tracks.firstOrNull { it.flagDefault } ?: tracks.first()
            if (isMkv && MediaInspector.AC3_CODEC_RE.containsMatchIn(defTrack.codec)) {
                codecWarning = "${defTrack.codec} audio"
            }
            if (origIso.isNotEmpty()) {
                if (defTrack.iso1.isNotEmpty() && defTrack.iso1 != "und") {
                    if (MediaInspector.matchesAudioLang(defTrack.iso1, origIso, true)) {
                        isOrig = true; wrongDef = false; isDub = false; audioLang = origIso
                    } else {
                        isOrig = false; wrongDef = true; isDub = true; audioLang = defTrack.iso1
                    }
                } else if (origIso != "en" && tracks.size >= 2) {
                    isOrig = false; wrongDef = true; isDub = true; audioLang = "multi"
                }
            }
        }
        return cand.copy(
            kind = kind,
            verifiedRes = cand.quality,
            size = totalSizeStr,
            audioLang = audioLang,
            isOriginalAudio = isOrig,
            wrongDefaultAudio = wrongDef,
            isDub = isDub,
            codecWarning = codecWarning
        ) to emptyList()
    }

    private fun rankAndProxifyStreams(
        streams: List<StreamCandidate>,
        ctx: MediaContext,
        allowHighRes: Boolean = false
    ): List<StreamCandidate> {
        val cleanOrig = streams.filter { !it.wrongDefaultAudio && !it.isDub && it.isOriginalAudio }
        val fallback = streams.filter { !it.wrongDefaultAudio && !it.isDub }
        var active = when {
            cleanOrig.isNotEmpty() -> cleanOrig
            fallback.isNotEmpty() -> fallback
            else -> streams
        }

        // Structural isolation:
        if (ctx.isAnime) {
            val nonAnimeProvs = setOf("kisskh", "castle", "4khdhub", "vidrock", "moviesdrive", "streamflix", "uhdmovies", "dahmermovies")
            active = active.filter { it.provider.lowercase() !in nonAnimeProvs }
        } else {
            val animeOnlyProvs = setOf("megaplay", "reanime", "kurage", "otakudesu")
            active = active.filter { it.provider.lowercase() !in animeOnlyProvs }
            if (ctx.isMovie || ctx.origLang == "en") {
                active = active.filter { !it.provider.equals("kisskh", true) }
            }
        }

        // Strict rejection of bad foreign dubs on Korean / Japanese content
        if ((ctx.origLang == "ko" || ctx.origLang == "ja") && active.isNotEmpty()) {
            val noBadDub = active.filter { !it.wrongDefaultAudio && !it.isDub }
            if (noBadDub.isNotEmpty()) active = noBadDub
        }

        // Cap resolution at 1080p unless allowHighRes is active, or stream has <=1080p variant, or only >1080p exists
        if (!allowHighRes) {
            val has1080OrLower = active.any {
                !it.isP2P && (it.playable1080Tier.isNotEmpty() || MediaInspector.parseQualityNum(it.quality) in 1..1080)
            }
            if (has1080OrLower) {
                active = active.filter { it.playable1080Tier.isNotEmpty() || MediaInspector.parseQualityNum(it.quality) <= 1080 }
            }
        }

        val hasHdHttp = active.any { !it.isP2P && it.codecWarning == null && MediaInspector.parseQualityNum(it.quality) >= 720 }
        if (hasHdHttp) {
            val filtered = active.filter {
                it.isP2P || it.codecWarning != null || MediaInspector.parseQualityNum(it.quality) == 0 || MediaInspector.parseQualityNum(it.quality) >= 720
            }
            if (filtered.isNotEmpty()) active = filtered
        }

        return active.map { s ->
            val q = MediaInspector.parseQualityNum(s.quality).takeIf { it > 0 } ?: 720
            val qBonus = when {
                q >= 2160 -> 2200
                q >= 1440 -> 2000
                q >= 1080 -> 1800
                q >= 720 -> 700
                else -> 0
            }
            val score = when {
                s.isP2P -> if (s.isOriginalAudio && s.seeds >= 15) {
                    6400 + minOf(qBonus, 1400) + minOf(s.seeds, 220) + if (s.name.contains("mp4", true)) 400 else 0
                } else if (s.isOriginalAudio) {
                    2400 + (qBonus * 0.3).toInt() + minOf(s.seeds * 10, 140)
                } else {
                    1200 + minOf(s.seeds, 100)
                }
                s.wrongDefaultAudio || s.isDub -> 2800 + (qBonus * 0.2).toInt()
                s.kind == "hls" && s.isOriginalAudio -> {
                    val provBonus = when (s.provider) {
                        "Megaplay" -> if (ctx.isAnime) 550 else 350
                        "VidRock" -> 320
                        "Purstream" -> 260
                        "KissKH" -> if (ctx.isAnime) 180 else 280
                        else -> 80
                    }
                    val base = when {
                        q >= 1080 -> 13000 + if (q >= 2160) 600 else if (q >= 1440) 400 else 0
                        q >= 720 -> 9600
                        else -> 5200 + q
                    }
                    val bitrateBonus = when {
                        q >= 1080 -> when {
                            s.bitrateBps >= 4_000_000 -> 450
                            s.bitrateBps >= 2_500_000 -> 180
                            s.bitrateBps in 1 until 2_200_000 -> -480
                            else -> 0
                        }
                        q >= 720 -> when {
                            s.bitrateBps >= 2_000_000 -> 220
                            s.bitrateBps in 1 until 1_200_000 -> -350
                            else -> 0
                        }
                        else -> 0
                    }
                    base + provBonus + bitrateBonus
                }
                s.kind == "mp4" && s.isOriginalAudio -> {
                    when {
                        q >= 1080 -> 11800 + if (q >= 2160) 400 else 0
                        q >= 720 -> 8800
                        else -> 4800
                    } - if (s.name.contains("Sub Indo", true)) 350 else 0
                }
                s.kind == "mkv" && s.isOriginalAudio -> {
                    (if (q >= 1080) 11400 else 8600) - if (s.codecWarning != null) 1800 else 0
                }
                else -> 6000 + qBonus
            }

            val finalPlayUrl = if (s.isP2P) {
                proxy.registerTorrentProxy(s.magnet, s.infoHash, s.fileIdx, ctx.ep, ctx.title)
            } else {
                proxy.registerHttpProxy(
                    targetUrl = s.rawUrl,
                    headers = s.headers,
                    forceHls = s.kind == "hls",
                    origLang = ctx.origLang,
                    tsPid = s.targetAudioPid,
                    dropPids = s.dropAudioPids.toSet()
                )
            }

            score to s.copy(url = finalPlayUrl)
        }.sortedByDescending { it.first }.map { it.second }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
