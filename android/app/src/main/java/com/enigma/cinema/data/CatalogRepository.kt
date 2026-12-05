package com.enigma.cinema.data

import com.enigma.cinema.core.model.CastMember
import com.enigma.cinema.core.model.EpisodeItem
import com.enigma.cinema.core.model.GenreOption
import com.enigma.cinema.core.model.MediaDetails
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.core.model.NextAiringInfo
import com.enigma.cinema.core.model.SeasonItem
import com.enigma.cinema.core.model.AnimeScheduleItem
import com.enigma.cinema.core.model.ScheduleDayInfo
import com.enigma.cinema.core.network.EnigmaHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

data class TrendingBundle(
    val hero: List<MediaItem> = emptyList(),
    val all: List<MediaItem> = emptyList(),
    val movies: List<MediaItem> = emptyList(),
    val tv: List<MediaItem> = emptyList()
)

data class SearchBundle(
    val anime: List<MediaItem> = emptyList(),
    val movies: List<MediaItem> = emptyList(),
    val drakor: List<MediaItem> = emptyList(),
    val series: List<MediaItem> = emptyList()
)

data class CatalogPage(
    val items: List<MediaItem> = emptyList(),
    val hasMore: Boolean = false
)

/**
 * Full ENIGMA Catalog & Metadata Repository matching desktop `server.js`:
 * - TMDB v3 (`id-ID` + `en-US` fallback) for Film Bioskop, Drama Korea, Series Barat, Trending, Search, Details
 * - AniList GraphQL API for Anime (Popular, Airing, Movies, Top Rated, Genres, Search, Details, Countdown)
 * - ARM API (`arm.haglund.dev/api/v2/ids`) for AniList -> MAL/TMDB/IMDb mapping
 * - Release date guards (`isMovieReleased`, `isSeriesReleased`, `isAnimeReleased`)
 */
class CatalogRepository(private val http: EnigmaHttpClient) {

    companion object {
        const val TMDB_CATALOG_KEY = "4e44d9029b1270a757cddc766a1bcb63"
        const val TMDB_IMAGE_BASE = "https://image.tmdb.org/t/p/"
        const val ANILIST_URL = "https://graphql.anilist.co"

        val GENRES_MOVIE = listOf(
            GenreOption("Semua Genre", ""),
            GenreOption("Aksi", "28", 28),
            GenreOption("Petualangan", "12", 12),
            GenreOption("Animasi", "16", 16),
            GenreOption("Komedi", "35", 35),
            GenreOption("Kriminal", "80", 80),
            GenreOption("Drama", "18", 18),
            GenreOption("Fantasi", "14", 14),
            GenreOption("Horor", "27", 27),
            GenreOption("Misteri", "9648", 9648),
            GenreOption("Romantis", "10749", 10749),
            GenreOption("Fiksi Ilmiah", "878", 878),
            GenreOption("Thriller", "53", 53)
        )

        val GENRES_TV = listOf(
            GenreOption("Semua Genre", ""),
            GenreOption("Aksi & Petualangan", "10759", 10759),
            GenreOption("Animasi", "16", 16),
            GenreOption("Komedi", "35", 35),
            GenreOption("Kriminal", "80", 80),
            GenreOption("Drama", "18", 18),
            GenreOption("Sci-Fi & Fantasi", "10765", 10765),
            GenreOption("Misteri", "9648", 9648),
            GenreOption("Perang & Politik", "10768", 10768)
        )

        val GENRES_ANIME = buildList {
            add(GenreOption("Semua Genre", ""))
            add(GenreOption("Action", "Action"))
            add(GenreOption("Adventure", "Adventure"))
            add(GenreOption("Comedy", "Comedy"))
            add(GenreOption("Drama", "Drama"))
            add(GenreOption("Fantasy", "Fantasy"))
            add(GenreOption("Horror", "Horror"))
            add(GenreOption("Romance", "Romance"))
            add(GenreOption("Sci-Fi", "Sci-Fi"))
            add(GenreOption("Slice of Life", "Slice of Life"))
            add(GenreOption("Supernatural", "Supernatural"))
        }

        val TMDB_GENRE_ID_MAP = mapOf(
            28 to "Aksi", 12 to "Petualangan", 16 to "Animasi", 35 to "Komedi", 80 to "Kriminal",
            99 to "Dokumenter", 18 to "Drama", 10751 to "Keluarga", 14 to "Fantasi", 36 to "Sejarah",
            27 to "Horor", 10402 to "Musik", 9648 to "Misteri", 10749 to "Romantis", 878 to "Fiksi Ilmiah",
            10770 to "TV Movie", 53 to "Thriller", 10752 to "Perang", 37 to "Western",
            10759 to "Aksi & Petualangan", 10762 to "Anak", 10765 to "Sci-Fi & Fantasi", 10768 to "Perang & Politik"
        )

        fun mapMovieSort(sort: String): String = when (sort.lowercase()) {
            "newest", "latest", "release_date.desc", "primary_release_date.desc" -> "primary_release_date.desc"
            "rating", "top_rated", "score", "vote_average.desc" -> "vote_average.desc"
            else -> "popularity.desc"
        }

        fun movieMinVotes(sort: String): Int = when (sort.lowercase()) {
            "rating", "top_rated", "score", "vote_average.desc" -> 250
            "newest", "latest", "release_date.desc", "primary_release_date.desc" -> 25
            else -> 20
        }

        fun mapSeriesSort(sort: String): String = when (sort.lowercase()) {
            "newest", "latest", "release_date.desc", "first_air_date.desc" -> "first_air_date.desc"
            "rating", "top_rated", "score", "vote_average.desc" -> "vote_average.desc"
            else -> "popularity.desc"
        }

        fun seriesMinVotes(sort: String): Int = when (sort.lowercase()) {
            "rating", "top_rated", "score", "vote_average.desc" -> 150
            "newest", "latest", "release_date.desc", "first_air_date.desc" -> 10
            else -> 15
        }

        internal fun buildDiscoverMoviesUrl(page: Int, genre: String, sort: String, today: String): String {
            val sortParam = mapMovieSort(sort)
            val minVotes = movieMinVotes(sort)
            val genrePart = if (genre.isNotBlank()) "&with_genres=${enc(genre)}" else ""
            return "discover/movie?page=$page&sort_by=$sortParam&primary_release_date.lte=$today&vote_count.gte=$minVotes&include_adult=false$genrePart"
        }

        internal fun buildDiscoverSeriesUrl(
            page: Int,
            genre: String,
            sort: String,
            category: String,
            today: String
        ): String {
            val sortParam = mapSeriesSort(sort)
            val minVotes = seriesMinVotes(sort)
            val cleanGenre = genre.trim()
            val filterPart = when (category) {
                "drakor" -> {
                    val drakorGenres = if (cleanGenre.isNotBlank() && cleanGenre != "18") "18,${enc(cleanGenre)}" else "18"
                    "&with_genres=$drakorGenres&without_genres=16,10764,10767&with_original_language=ko&include_adult=false"
                }
                "drachin" -> {
                    val drachinGenres = if (cleanGenre.isNotBlank() && cleanGenre != "18") "18,${enc(cleanGenre)}" else "18"
                    "&with_genres=$drachinGenres&without_genres=16,10764,10767&with_original_language=zh&include_adult=false"
                }
                else -> {
                    val genrePart = if (cleanGenre.isNotBlank()) "&with_genres=${enc(cleanGenre)}" else ""
                    "&without_genres=16,10764,10767&with_original_language=en|es|fr|de&include_adult=false$genrePart"
                }
            }
            return "discover/tv?page=$page&sort_by=$sortParam&first_air_date.lte=$today&vote_count.gte=$minVotes$filterPart"
        }

        fun mapAnimeSort(sort: String): String = when (sort.lowercase()) {
            "newest", "latest", "release_date.desc", "start_date_desc" -> "START_DATE_DESC"
            "rating", "top_rated", "score", "vote_average.desc", "score_desc" -> "SCORE_DESC"
            "trending", "trending_desc" -> "TRENDING_DESC"
            else -> "POPULARITY_DESC"
        }

        internal fun JSONObject?.cleanStr(key: String): String {
            if (this == null || isNull(key)) return ""
            val raw = optString(key, "").trim()
            return if (raw.equals("null", ignoreCase = true)) "" else raw
        }

        internal fun isTmdbReleased(o: JSONObject, today: String): Boolean {
            if (o.optBoolean("adult", false)) return false
            val relDate = o.cleanStr("release_date").ifBlank { o.cleanStr("first_air_date") }
            if (relDate.isBlank() || relDate < "1920-01-01" || relDate > today) return false
            if (o.has("vote_count") && !o.isNull("vote_count") && o.optInt("vote_count", 0) < 3) return false
            return true
        }

        internal fun isTmdbEpisodeReleased(airDate: String, today: String): Boolean {
            val clean = airDate.trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
            return clean.isBlank() || clean <= today
        }

        internal fun isTmdbEpisodeReleased(
            epNum: Int,
            seasonNum: Int,
            airDate: String,
            today: String,
            nextUnAiredSeason: Int? = null,
            nextUnAiredEp: Int? = null,
            nextUnAiredDate: String = "",
            lastAiredSeason: Int? = null,
            lastAiredEp: Int? = null,
            seriesStatus: String = "",
            hasStillOrRuntime: Boolean = true
        ): Boolean {
            val clean = airDate.trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
            if (clean.isNotBlank() && clean > today) return false
            if (nextUnAiredSeason != null && nextUnAiredEp != null &&
                (nextUnAiredDate.isBlank() || nextUnAiredDate >= today)
            ) {
                if (seasonNum > nextUnAiredSeason) return false
                if (seasonNum == nextUnAiredSeason && epNum >= nextUnAiredEp && (clean.isBlank() || clean >= today)) {
                    return false
                }
            }
            val ended = seriesStatus.equals("Ended", ignoreCase = true) ||
                seriesStatus.equals("Canceled", ignoreCase = true)
            if (clean.isBlank() && !ended) {
                if (lastAiredSeason != null && lastAiredEp != null &&
                    (seasonNum > lastAiredSeason || (seasonNum == lastAiredSeason && epNum > lastAiredEp))
                ) {
                    return false
                }
                if (lastAiredEp == null &&
                    (seriesStatus.equals("Planned", ignoreCase = true) || seriesStatus.equals("In Production", ignoreCase = true))
                ) {
                    return false
                }
            }
            if (clean == today && !ended && !hasStillOrRuntime &&
                lastAiredSeason == seasonNum && lastAiredEp != null && epNum > lastAiredEp
            ) {
                return false
            }
            return true
        }

        internal fun isAnimeReleased(
            obj: JSONObject,
            today: String,
            nowSec: Long = System.currentTimeMillis() / 1000L
        ): Boolean {
            if (obj.optBoolean("isAdult", false)) return false
            val gArr = obj.optJSONArray("genres")
            val isAdultGenre = (0 until (gArr?.length() ?: 0)).any { idx ->
                val g = gArr?.optString(idx).orEmpty()
                g.equals("Hentai", true) || g.equals("Erotica", true)
            }
            if (isAdultGenre) return false
            val status = obj.cleanStr("status")
            if (status == "NOT_YET_RELEASED" || status == "CANCELLED") return false

            val startDate = obj.optJSONObject("startDate")
            if (startDate != null) {
                val sY = startDate.optInt("year", 0)
                val sM = startDate.optInt("month", 0)
                val sD = startDate.optInt("day", 0)
                val parts = today.split("-")
                val curY = parts.getOrNull(0)?.toIntOrNull() ?: 0
                val curM = parts.getOrNull(1)?.toIntOrNull() ?: 0
                val curD = parts.getOrNull(2)?.toIntOrNull() ?: 0
                if (sY > 0 && curY > 0) {
                    if (sY > curY) return false
                    if (sY == curY && sM > 0 && sM > curM) return false
                    if (sY == curY && sM == curM && sD > 0 && sD > curD) return false
                }
            }

            val nextAir = obj.optJSONObject("nextAiringEpisode")
            if (status == "RELEASING" && nextAir != null) {
                if (nextAir.optInt("episode", 0) == 1 && nextAir.optLong("airingAt", 0L) > nowSec) {
                    return false
                }
            }
            if (status == "FINISHED" && obj.optInt("episodes", 0) <= 0) return false
            return true
        }

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    }

    private val apiCache = ConcurrentHashMap<String, Pair<Long, Any>>()

    private fun todayIso(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("Asia/Jakarta")
        return sdf.format(Date())
    }

    fun clearCache() {
        apiCache.clear()
    }

    suspend fun getTrending(): TrendingBundle = withContext(Dispatchers.IO) {
        cached(
            "trending",
            600_000L,
            shouldCache = { it.all.isNotEmpty() || it.hero.isNotEmpty() || it.movies.isNotEmpty() || it.tv.isNotEmpty() }
        ) {
            val today = todayIso()
            coroutineScope {
                val blockbustersD = async {
                    fetchTmdbList(
                        "discover/movie?sort_by=popularity.desc&primary_release_date.gte=2018-01-01&primary_release_date.lte=$today&vote_count.gte=250&include_adult=false",
                        forcedType = "movie"
                    )
                }
                val moviesWeekD = async { fetchTmdbList("trending/movie/week", forcedType = "movie") }
                val westernTvD = async {
                    fetchTmdbList(
                        "discover/tv?with_original_language=en|es|fr|de&without_genres=16,10764,10767&sort_by=popularity.desc&vote_count.gte=50&first_air_date.lte=$today&include_adult=false",
                        forcedType = "tv"
                    )
                }
                val drakorD = async { getSeries(page = 1, genre = "", sort = "popular", category = "drakor") }
                val animeD = async { getAnime(page = 1, sort = "TRENDING_DESC") }

                val blockbusters = blockbustersD.await().filter { it.backdrop.isNotBlank() }
                val mov = (blockbusters + moviesWeekD.await()).distinctBy { it.id }
                val westernTv = westernTvD.await()
                val drakor = drakorD.await()
                val ani = animeD.await()

                val heroCandidates = (blockbusters.take(5) + ani.take(3))
                    .ifEmpty { mov.take(5) + ani.take(3) }
                    .distinctBy { "${it.type}_${it.id}" }
                    .take(8)
                val combinedTv = (westernTv + drakor + ani).distinctBy { "${it.type}_${it.id}" }
                val combinedAll = (blockbusters.take(8) + ani.take(8) + drakor.take(6) + westernTv.take(6))
                    .distinctBy { "${it.type}_${it.id}" }
                TrendingBundle(hero = heroCandidates, all = combinedAll, movies = mov, tv = combinedTv)
            }
        }
    }

    suspend fun getMovies(page: Int = 1, genre: String = "", sort: String = "popular"): List<MediaItem> =
        getMoviesPage(page, genre, sort).items

    suspend fun getMoviesPage(page: Int = 1, genre: String = "", sort: String = "popular"): CatalogPage =
        withContext(Dispatchers.IO) {
            val url = buildDiscoverMoviesUrl(page, genre, sort, todayIso())
            cached("movies_${page}_${genre}_$sort", 600_000L, shouldCache = { it.items.isNotEmpty() }) {
                fetchTmdbPage(url, page = page, forcedType = "movie")
            }
        }

    suspend fun getSeries(
        page: Int = 1,
        genre: String = "",
        sort: String = "popular",
        category: String = "series"
    ): List<MediaItem> = getSeriesPage(page, genre, sort, category).items

    suspend fun getSeriesPage(
        page: Int = 1,
        genre: String = "",
        sort: String = "popular",
        category: String = "series"
    ): CatalogPage = withContext(Dispatchers.IO) {
        val url = buildDiscoverSeriesUrl(page, genre, sort, category, todayIso())
        val forced = when (category) {
            "drakor" -> "drakor"
            "drachin" -> "drachin"
            else -> "tv"
        }
        cached("series_${category}_${page}_${genre}_$sort", 600_000L, shouldCache = { it.items.isNotEmpty() }) {
            fetchTmdbPage(url, page = page, forcedType = forced)
        }
    }

    suspend fun getAnime(
        page: Int = 1,
        genre: String = "",
        sort: String = "POPULARITY_DESC",
        format: String = "",
        status: String = ""
    ): List<MediaItem> = getAnimePage(page, genre, sort, format, status).items

    suspend fun getAnimePage(
        page: Int = 1,
        genre: String = "",
        sort: String = "POPULARITY_DESC",
        format: String = "",
        status: String = ""
    ): CatalogPage = withContext(Dispatchers.IO) {
        val aniSort = mapAnimeSort(sort)
        val genreClause = if (genre.isNotBlank()) ", genre_in: [\"${genre.replace("\"", "")}\"]" else ""
        val formatClause = if (format.equals("MOVIE", true)) ", format: MOVIE" else ", format_in: [TV, MOVIE, OVA, ONA]"
        val statusClause = when (status.uppercase()) {
            "RELEASING" -> "status: RELEASING"
            "FINISHED" -> "status: FINISHED"
            else -> "status_in: [RELEASING, FINISHED]"
        }
        val adultFilter = ", isAdult: false"
        val query = """
            query {
              Page(page: $page, perPage: 20) {
                pageInfo { hasNextPage currentPage lastPage }
                media(type: ANIME$adultFilter, sort: [$aniSort], $statusClause$genreClause$formatClause) {
                  id
                  idMal
                  isAdult
                  format
                  title { romaji english native }
                  coverImage { extraLarge large }
                  bannerImage
                  description(asHtml: false)
                  episodes
                  averageScore
                  seasonYear
                  genres
                  status
                  startDate { year month day }
                  nextAiringEpisode { episode airingAt }
                }
              }
            }
        """.trimIndent()
        cached("anime_${page}_${genre}_${sort}_${format}_$status", 600_000L, shouldCache = { it.items.isNotEmpty() }) {
            fetchAniListPage(query)
        }
    }

    suspend fun getAnimeSchedule(dayOffset: Int = 0): Pair<List<ScheduleDayInfo>, List<AnimeScheduleItem>> = withContext(Dispatchers.IO) {
        val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("GMT+7")).apply {
            timeInMillis = System.currentTimeMillis()
            add(java.util.Calendar.DAY_OF_YEAR, dayOffset)
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val startSec = cal.timeInMillis / 1000L
        val endSec = startSec + 86400L

        val dayNames = listOf("Minggu", "Senin", "Selasa", "Rabu", "Kamis", "Jumat", "Sabtu")
        val shortDays = listOf("Min", "Sen", "Sel", "Rab", "Kam", "Jum", "Sab")
        val monthNames = listOf("Jan", "Feb", "Mar", "Apr", "Mei", "Jun", "Jul", "Agu", "Sep", "Okt", "Nov", "Des")

        val daysList = listOf(0, 1, 2, 3, 4, 5, -1).map { off ->
            val dCal = java.util.Calendar.getInstance(TimeZone.getTimeZone("GMT+7")).apply {
                timeInMillis = System.currentTimeMillis()
                add(java.util.Calendar.DAY_OF_YEAR, off)
            }
            val dIdx = dCal.get(java.util.Calendar.DAY_OF_WEEK) - 1
            val dName = dayNames.getOrElse(dIdx) { "Hari" }
            val dShort = shortDays.getOrElse(dIdx) { "" }
            val dDay = dCal.get(java.util.Calendar.DAY_OF_MONTH)
            val dMonth = monthNames.getOrElse(dCal.get(java.util.Calendar.MONTH)) { "" }
            val formatted = "$dDay $dMonth"
            val label = if (off == 0) "Hari Ini ($dShort)" else if (off == -1) "Kemarin ($dShort)" else if (off == 1) "Besok ($dShort)" else "$dName ($dShort)"
            ScheduleDayInfo(
                offset = off,
                dayName = label,
                dateFormatted = formatted,
                isToday = off == 0,
                isActive = off == dayOffset
            )
        }

        val items = cached<List<AnimeScheduleItem>?>("anime_sched_v1_${dayOffset}_$startSec", 300_000L) {
            val query = """
                query {
                  Page(page: 1, perPage: 50) {
                    airingSchedules(airingAt_greater: $startSec, airingAt_lesser: $endSec, sort: TIME) {
                      id
                      airingAt
                      timeUntilAiring
                      episode
                      media {
                        id
                        idMal
                        isAdult
                        format
                        title { romaji english native }
                        coverImage { extraLarge large medium }
                        bannerImage
                        description(asHtml: false)
                        episodes
                        averageScore
                        seasonYear
                        genres
                        status
                        studios(isMain: true) { nodes { name } }
                      }
                    }
                  }
                }
            """.trimIndent()

            val resp = http.smartRequest(ANILIST_URL, method = "POST", body = JSONObject().put("query", query).toString(), timeoutMs = 8500L)
            if (resp.status !in 200..299) return@cached null
            val schedulesArr = JSONObject(resp.text()).optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("airingSchedules") ?: return@cached null

            val nowSec = System.currentTimeMillis() / 1000L
            val timeFmt = SimpleDateFormat("HH:mm", Locale("id", "ID")).apply {
                timeZone = TimeZone.getTimeZone("GMT+7")
            }

            buildList {
                for (i in 0 until schedulesArr.length()) {
                    val sObj = schedulesArr.optJSONObject(i) ?: continue
                    val mObj = sObj.optJSONObject("media") ?: continue
                    if (mObj.optBoolean("isAdult", false)) continue
                    val gArr = mObj.optJSONArray("genres")
                    val hasAdultGenre = (0 until (gArr?.length() ?: 0)).any { idx ->
                        val g = gArr?.optString(idx).orEmpty()
                        g.equals("Hentai", true) || g.equals("Erotica", true)
                    }
                    if (hasAdultGenre) continue

                    val airingAt = sObj.optLong("airingAt", 0L)
                    val ep = sObj.optInt("episode", 1)
                    val diff = airingAt - nowSec
                    val isAired = diff <= 0
                    val isStreamReady = diff <= -2400L
                    val airTimeWib = "${timeFmt.format(Date(airingAt * 1000L))} WIB"
                    val statusLabel = if (isStreamReady) {
                        "Sudah Tayang ($airTimeWib)"
                    } else if (isAired) {
                        val minsAgo = Math.abs(diff) / 60
                        "Sedang Tayang / Proses Upload (${minsAgo}m lalu)"
                    } else {
                        val hours = diff / 3600
                        val mins = (diff % 3600) / 60
                        if (hours > 0) "Tayang dlm ${hours}j ${mins}m ($airTimeWib)" else "Tayang dlm ${mins}m ($airTimeWib)"
                    }

                    val studio = mObj.optJSONObject("studios")?.optJSONArray("nodes")?.optJSONObject(0)?.optString("name", "") ?: ""
                    val media = parseAniListNode(mObj) ?: continue
                    add(
                        AnimeScheduleItem(
                            media = media,
                            episode = ep,
                            airingAt = airingAt,
                            airingTimeWib = airTimeWib,
                            timeUntilAiring = diff,
                            isAired = isAired,
                            isStreamReady = isStreamReady,
                            statusLabel = statusLabel,
                            studio = studio
                        )
                    )
                }
            }.distinctBy { "${it.media.id}_${it.episode}" }
        }

        daysList to (items ?: emptyList())
    }

    suspend fun getDrakorSchedule(dayOffset: Int = 0): Pair<List<ScheduleDayInfo>, List<AnimeScheduleItem>> = withContext(Dispatchers.IO) {
        val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("GMT+7")).apply {
            timeInMillis = System.currentTimeMillis()
            add(java.util.Calendar.DAY_OF_YEAR, dayOffset)
        }
        val targetDateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT+7")
        }
        val targetIso = targetDateFmt.format(cal.time)
        val todayIso = targetDateFmt.format(Date())
        val targetDayOfWeek = cal.get(java.util.Calendar.DAY_OF_WEEK) - 1

        val dayNames = listOf("Minggu", "Senin", "Selasa", "Rabu", "Kamis", "Jumat", "Sabtu")
        val shortDays = listOf("Min", "Sen", "Sel", "Rab", "Kam", "Jum", "Sab")
        val monthNames = listOf("Jan", "Feb", "Mar", "Apr", "Mei", "Jun", "Jul", "Agu", "Sep", "Okt", "Nov", "Des")

        val daysList = listOf(0, 1, 2, 3, 4, 5, -1).map { off ->
            val dCal = java.util.Calendar.getInstance(TimeZone.getTimeZone("GMT+7")).apply {
                timeInMillis = System.currentTimeMillis()
                add(java.util.Calendar.DAY_OF_YEAR, off)
            }
            val dIdx = dCal.get(java.util.Calendar.DAY_OF_WEEK) - 1
            val dName = dayNames.getOrElse(dIdx) { "Hari" }
            val dShort = shortDays.getOrElse(dIdx) { "" }
            val dDay = dCal.get(java.util.Calendar.DAY_OF_MONTH)
            val dMonth = monthNames.getOrElse(dCal.get(java.util.Calendar.MONTH)) { "" }
            val formatted = "$dDay $dMonth"
            val label = if (off == 0) "Hari Ini ($dShort)" else if (off == -1) "Kemarin ($dShort)" else if (off == 1) "Besok ($dShort)" else "$dName ($dShort)"
            ScheduleDayInfo(
                offset = off,
                dayName = label,
                dateFormatted = formatted,
                isToday = off == 0,
                isActive = off == dayOffset
            )
        }

        val items = cached<List<AnimeScheduleItem>?>("drakor_sched_v1_${dayOffset}_$targetIso", 300_000L) {
            val minDateCal = java.util.Calendar.getInstance(TimeZone.getTimeZone("GMT+7")).apply {
                timeInMillis = System.currentTimeMillis()
                add(java.util.Calendar.DAY_OF_YEAR, -10)
            }
            val maxDateCal = java.util.Calendar.getInstance(TimeZone.getTimeZone("GMT+7")).apply {
                timeInMillis = System.currentTimeMillis()
                add(java.util.Calendar.DAY_OF_YEAR, 14)
            }
            val minDate = targetDateFmt.format(minDateCal.time)
            val maxDate = targetDateFmt.format(maxDateCal.time)

            val discUrl = "https://api.themoviedb.org/3/discover/tv?api_key=$TMDB_CATALOG_KEY&with_original_language=ko&without_genres=16,10764,10767,10763&air_date.gte=$minDate&air_date.lte=$maxDate&sort_by=popularity.desc&page=1"
            val raw = runCatching { http.getText(discUrl, timeoutMs = 8000L) }.getOrNull() ?: return@cached null
            val discArr = JSONObject(raw).optJSONArray("results") ?: return@cached null

            coroutineScope {
                val candidateIds = (0 until minOf(discArr.length(), 14)).mapNotNull { idx ->
                    discArr.optJSONObject(idx)?.optInt("id")
                }
                val discTitleFallback = (0 until discArr.length()).mapNotNull { idx ->
                    val o = discArr.optJSONObject(idx) ?: return@mapNotNull null
                    o.optInt("id") to o.optString("name", "")
                }.toMap()
                val detailsDeferred = candidateIds.map { id ->
                    async {
                        runCatching {
                            val url = "https://api.themoviedb.org/3/tv/$id?api_key=$TMDB_CATALOG_KEY&language=id-ID&append_to_response=next_episode_to_air,last_episode_to_air,networks"
                            val idJson = JSONObject(http.getText(url, timeoutMs = 6000L))
                            val idName = idJson.optString("name", "")
                            if (idName.isBlank() || Regex("[\\uAC00-\\uD7AF]").containsMatchIn(idName)) {
                                val enJson = runCatching {
                                    JSONObject(http.getText("https://api.themoviedb.org/3/tv/$id?api_key=$TMDB_CATALOG_KEY&language=en-US", timeoutMs = 4500L))
                                }.getOrNull()
                                val enName = enJson?.optString("name", "").orEmpty()
                                if (enName.isNotBlank() && !Regex("[\\uAC00-\\uD7AF]").containsMatchIn(enName)) {
                                    idJson.put("name", enName)
                                }
                            }
                            idJson
                        }.getOrNull()
                    }
                }

                val showObjs = detailsDeferred.mapNotNull { it.await() }
                val out = mutableListOf<AnimeScheduleItem>()

                for (show in showObjs) {
                    val nextEp = show.optJSONObject("next_episode_to_air")
                    val lastEp = show.optJSONObject("last_episode_to_air")
                    val nextAirDate = nextEp?.optString("air_date", "") ?: ""
                    val lastAirDate = lastEp?.optString("air_date", "") ?: ""

                    var matchingEp: JSONObject? = null
                    var isAired = false

                    if (nextAirDate == targetIso) {
                        matchingEp = nextEp
                        isAired = false
                    } else if (lastAirDate == targetIso) {
                        matchingEp = lastEp
                        isAired = true
                    } else {
                        val seriesStatus = show.cleanStr("status")
                        val targetIsFuture = targetIso > todayIso
                        val isEnded = seriesStatus.equals("Ended", true) || seriesStatus.equals("Canceled", true)
                        if (!(targetIsFuture && (nextEp == null || isEnded))) {
                            val refEp = if (targetIsFuture) nextEp else lastEp
                            val refDateStr = refEp?.optString("air_date", "") ?: ""
                            if (refDateStr.isNotBlank() && (!targetIsFuture || refDateStr >= todayIso)) {
                                val parsed = runCatching { targetDateFmt.parse(refDateStr) }.getOrNull()
                                if (parsed != null) {
                                    val c = java.util.Calendar.getInstance(TimeZone.getTimeZone("GMT+7")).apply { time = parsed }
                                    if (c.get(java.util.Calendar.DAY_OF_WEEK) - 1 == targetDayOfWeek) {
                                        matchingEp = refEp
                                        isAired = targetIso < todayIso || (targetIso == todayIso && lastAirDate == targetIso)
                                    }
                                }
                            }
                        }
                    }

                    if (matchingEp != null) {
                        val epNum = matchingEp.optInt("episode_number", 1)
                        val posterPath = show.optString("poster_path", "")
                        val backdropPath = show.optString("backdrop_path", "")
                        val networksArr = show.optJSONArray("networks")
                        val network = networksArr?.optJSONObject(0)?.optString("name", "tvN")?.takeIf { it.isNotBlank() } ?: "tvN"
                        val defaultSlot = if (network == "JTBC") "20.30 WIB" else if (network == "SBS") "20.00 WIB" else "20.50 WIB"
                        val rawName = show.optString("name", "")
                        val enFb = discTitleFallback[show.optInt("id")]?.takeIf { it.isNotBlank() && !Regex("[\\uAC00-\\uD7AF]").containsMatchIn(it) }.orEmpty()
                        val title = when {
                            rawName.isNotBlank() && !Regex("[\\uAC00-\\uD7AF]").containsMatchIn(rawName) -> rawName
                            enFb.isNotBlank() -> enFb
                            rawName.isNotBlank() -> rawName
                            else -> show.optString("original_name", "Drama Korea")
                        }
                        val vote = show.optDouble("vote_average", 8.5)
                        val ratingStr = if (!vote.isNaN() && vote > 0) String.format(Locale.US, "%.1f", vote) else "8.5"

                        val statusLabel = if (targetIso < todayIso || isAired) {
                            "Sudah Tayang ($defaultSlot)"
                        } else if (targetIso == todayIso) {
                            "Tayang Hari Ini ($defaultSlot)"
                        } else {
                            "Tayang ($defaultSlot)"
                        }

                        val media = MediaItem(
                            id = show.optInt("id").toString(),
                            title = title,
                            type = "drakor",
                            poster = "${TMDB_IMAGE_BASE}w500$posterPath",
                            backdrop = if (backdropPath.startsWith("/")) "${TMDB_IMAGE_BASE}w1280$backdropPath" else "",
                            year = show.optString("first_air_date", "").take(4),
                            rating = ratingStr,
                            synopsis = show.optString("overview", ""),
                            genres = listOf("Drama", "Romance"),
                            tmdbId = show.optInt("id").toString(),
                            origLang = "ko",
                            isAdult = false
                        )

                        val readyFlag = targetIso < todayIso || isAired
                        out.add(
                            AnimeScheduleItem(
                                media = media,
                                episode = epNum,
                                airingAt = cal.timeInMillis / 1000L,
                                airingTimeWib = defaultSlot,
                                timeUntilAiring = 0L,
                                isAired = readyFlag,
                                isStreamReady = readyFlag,
                                statusLabel = statusLabel,
                                studio = network
                            )
                        )
                    }
                }
                out.distinctBy { "${it.media.id}_${it.episode}" }
                    .sortedByDescending { it.media.rating.toDoubleOrNull() ?: 0.0 }
            }
        }

        daysList to (items ?: emptyList())
    }

    private fun scoreSearchItem(item: MediaItem, query: String): Double {
        val qClean = query.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
        val tClean = item.title.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
        val ratingVal = item.rating.toDoubleOrNull() ?: 0.0
        var score = ratingVal * 2.0
        if (qClean.isNotBlank() && tClean.isNotBlank()) {
            when {
                tClean == qClean -> score += 100.0
                tClean.startsWith(qClean) -> score += 70.0
                tClean.contains(qClean) -> score += 45.0
                else -> {
                    val qToks = qClean.split(" ").filter { it.isNotEmpty() }
                    val tToks = tClean.split(" ").filter { it.isNotEmpty() }.toSet()
                    val hits = qToks.count { it in tToks }
                    if (qToks.isNotEmpty()) score += (hits.toDouble() / qToks.size) * 35.0
                }
            }
            // Prefer flagship main series over short OVAs/specials containing extra colon subtitles
            if (!tClean.contains(":") && item.title.contains(":") && !qClean.contains(":")) score -= 8.0
        }
        return score
    }

    suspend fun searchAll(q: String): SearchBundle = withContext(Dispatchers.IO) {
        val clean = q.trim()
        if (clean.length < 2) return@withContext SearchBundle()
        coroutineScope {
            val aniD = async { searchAniList(clean) }
            val tmdbD = async { fetchTmdbList("search/multi?include_adult=false&query=${enc(clean)}") }
            val ani = aniD.await()
            val tmdb = tmdbD.await()
            val tmdbAnime = tmdb.filter { it.type == "anime" }
            val tmdbByTitle = tmdbAnime.associateBy { it.title.trim().lowercase() }
            val aniMerged = ani.map { a ->
                val hit = tmdbByTitle[a.title.trim().lowercase()]
                if (hit != null && a.tmdbId == null) a.copy(tmdbId = hit.tmdbId ?: hit.id) else a
            }
            val anime = (aniMerged + tmdbAnime).distinctBy { it.title.trim().lowercase() }
                .sortedByDescending { scoreSearchItem(it, clean) }
            val movies = tmdb.filter { it.type == "movie" }
                .sortedByDescending { scoreSearchItem(it, clean) }
            val drakor = tmdb.filter {
                it.type != "movie" && it.type != "anime" &&
                    (it.type == "drakor" || it.type == "drachin" || it.origLang in setOf("ko", "zh", "th", "ja"))
            }.sortedByDescending { scoreSearchItem(it, clean) }
            val series = tmdb.filter {
                it.type != "movie" && it.type != "anime" && it.type != "drakor" && it.type != "drachin" &&
                    it.origLang !in setOf("ko", "zh", "th", "ja")
            }.sortedByDescending { scoreSearchItem(it, clean) }
            SearchBundle(anime = anime, movies = movies, drakor = drakor, series = series)
        }
    }

    suspend fun getDetails(
        type: String,
        id: String,
        season: Int = 1,
        source: String = "",
        tmdbMediaType: String = "",
        seasonExplicit: Boolean = false
    ): MediaDetails? = withContext(Dispatchers.IO) {
        if (type == "anime" && source != "tmdb") return@withContext getAnimeDetails(id, season, seasonExplicit)
        val tmdbType = if (type == "movie" || (type == "anime" && tmdbMediaType == "movie")) "movie" else "tv"
        val cacheKey = "det_${type}_${tmdbType}_${id}_$season"
        cached<MediaDetails?>(cacheKey, 600_000L) {
            val urlId = "https://api.themoviedb.org/3/$tmdbType/$id?api_key=$TMDB_CATALOG_KEY&language=id-ID&append_to_response=credits,recommendations,similar,external_ids,release_dates,content_ratings"
            val urlEn = "https://api.themoviedb.org/3/$tmdbType/$id?api_key=$TMDB_CATALOG_KEY&language=en-US&append_to_response=credits,recommendations,similar,external_ids,release_dates,content_ratings"
            coroutineScope {
                val idD = async { runCatching { JSONObject(http.getText(urlId, timeoutMs = 8000L)) }.getOrNull() }
                val enD = async { runCatching { JSONObject(http.getText(urlEn, timeoutMs = 8000L)) }.getOrNull() }
                val seasonD = if (tmdbType == "tv") {
                    async { fetchTmdbSeasonPair(id, season) }
                } else null

                val jId = idD.await()
                val jEn = enD.await()
                val base = jId ?: jEn ?: return@coroutineScope null
                val meta = jEn ?: base

                val idTitle = base.cleanStr("title").ifBlank { base.cleanStr("name") }
                val enTitle = jEn.cleanStr("title").ifBlank { jEn.cleanStr("name") }
                val idAscii = idTitle.count { it in 'a'..'z' || it in 'A'..'Z' }
                val idNonAscii = idTitle.count { it.code > 127 && Character.isLetter(it) }
                val idHasLatin = idAscii >= idNonAscii && Regex("[a-zA-Z]{2,}").containsMatchIn(idTitle)
                val enHasLatin = Regex("[a-zA-Z]{2,}").containsMatchIn(enTitle)
                val title = when {
                    idTitle.isBlank() -> enTitle
                    !idHasLatin && enHasLatin -> enTitle
                    else -> idTitle
                }
                val origTitle = base.cleanStr("original_title")
                    .ifBlank { base.cleanStr("original_name") }
                    .ifBlank { jEn.cleanStr("original_title") }
                    .ifBlank { jEn.cleanStr("original_name") }
                val tagline = base.cleanStr("tagline").ifBlank { jEn.cleanStr("tagline") }
                val synopsis = base.cleanStr("overview").ifBlank { jEn.cleanStr("overview") }
                val backdropPath = base.cleanStr("backdrop_path").ifBlank { jEn.cleanStr("backdrop_path") }
                val posterPath = base.cleanStr("poster_path").ifBlank { jEn.cleanStr("poster_path") }
                val releaseDate = base.cleanStr("release_date")
                    .ifBlank { base.cleanStr("first_air_date") }
                    .ifBlank { jEn.cleanStr("release_date") }
                    .ifBlank { jEn.cleanStr("first_air_date") }
                val year = releaseDate.take(4)
                val vote = meta.optDouble("vote_average", 0.0).takeIf { !it.isNaN() && it > 0.0 }
                    ?: base.optDouble("vote_average", 0.0)
                val rating = if (!vote.isNaN() && vote > 0) String.format(Locale.US, "%.1f", vote) else ""
                val origLang = meta.cleanStr("original_language").ifBlank { base.cleanStr("original_language") }.ifBlank { "en" }
                val imdbId = base.optJSONObject("external_ids").cleanStr("imdb_id").takeIf { it.startsWith("tt") }
                    ?: jEn?.optJSONObject("external_ids").cleanStr("imdb_id").takeIf { it.startsWith("tt") }
                    ?: base.cleanStr("imdb_id").takeIf { it.startsWith("tt") }

                val runtime = if (tmdbType == "movie") {
                    val m = meta.optInt("runtime", 0).takeIf { it > 0 } ?: base.optInt("runtime", 0)
                    if (m > 0) "$m Menit" else ""
                } else {
                    val arr = meta.optJSONArray("episode_run_time")
                    val m = if (arr != null && arr.length() > 0) arr.optInt(0) else 0
                    if (m > 0) "$m Min/Ep" else ""
                }

                val genresArr = meta.optJSONArray("genres") ?: base.optJSONArray("genres")
                val genres = buildList {
                    if (genresArr != null) {
                        for (i in 0 until genresArr.length()) {
                            val g = genresArr.optJSONObject(i) ?: continue
                            val gName = TMDB_GENRE_ID_MAP[g.optInt("id")] ?: g.cleanStr("name")
                            if (gName.isNotBlank()) add(gName)
                        }
                    }
                }

                val castArr = meta.optJSONObject("credits")?.optJSONArray("cast")
                val cast = buildList {
                    if (castArr != null) {
                        for (i in 0 until minOf(12, castArr.length())) {
                            val c = castArr.optJSONObject(i) ?: continue
                            val p = c.cleanStr("profile_path")
                            add(
                                CastMember(
                                    name = c.cleanStr("name"),
                                    character = c.cleanStr("character"),
                                    profileUrl = if (p.startsWith("/")) "${TMDB_IMAGE_BASE}w185$p" else ""
                                )
                            )
                        }
                    }
                }

                val seasons = mutableListOf<SeasonItem>()
                val today = todayIso()
                if (tmdbType == "tv") {
                    val sArr = meta.optJSONArray("seasons")
                    if (sArr != null) {
                        for (i in 0 until sArr.length()) {
                            val sObj = sArr.optJSONObject(i) ?: continue
                            val sNum = sObj.optInt("season_number", 0)
                            if (sNum > 0) {
                                val sName = sObj.cleanStr("name").ifBlank { "Season $sNum" }
                                seasons.add(
                                    SeasonItem(
                                        seasonNumber = sNum,
                                        name = sName,
                                        episodeCount = sObj.optInt("episode_count", 0)
                                    )
                                )
                            }
                        }
                    }
                }
                val episodes = if (seasonD != null) {
                    val (sId, sEn) = seasonD.await()
                    parseTmdbSeasonEpisodes(
                        sJsonId = sId,
                        sJsonEn = sEn,
                        today = today,
                        seasonNum = season,
                        tvMeta = meta
                    )
                } else emptyList()

                val recArr = meta.optJSONObject("recommendations")?.optJSONArray("results")
                val recItems = parseTmdbArray(recArr, forcedType = if (tmdbType == "movie") "movie" else type)
                val simItems = if (recItems.isNotEmpty()) {
                    recItems
                } else {
                    val simArr = meta.optJSONObject("similar")?.optJSONArray("results")
                    parseTmdbArray(simArr, forcedType = if (tmdbType == "movie") "movie" else type)
                }.take(12)

                MediaDetails(
                    id = id,
                    title = title,
                    originalTitle = origTitle,
                    tagline = tagline,
                    ageRating = extractTmdbAgeRating(meta, isMovie = (tmdbType == "movie")),
                    format = if (tmdbType == "movie") "MOVIE" else "TV",
                    type = type,
                    poster = if (posterPath.startsWith("/")) "${TMDB_IMAGE_BASE}w500$posterPath" else "",
                    backdrop = if (backdropPath.startsWith("/")) "${TMDB_IMAGE_BASE}w1280$backdropPath" else "",
                    year = year,
                    rating = rating,
                    runtime = runtime,
                    status = meta.cleanStr("status").ifBlank { base.cleanStr("status") },
                    synopsis = synopsis,
                    genres = genres,
                    tmdbId = id,
                    imdbId = imdbId,
                    origLang = origLang,
                    cast = cast,
                    seasons = seasons,
                    episodes = episodes,
                    similar = simItems,
                    currentSeason = season
                )
            }
        }
    }

    private suspend fun getAnimeDetails(
        aniId: String,
        season: Int,
        seasonExplicit: Boolean = false
    ): MediaDetails? = withContext(Dispatchers.IO) {
        val numId = aniId.toIntOrNull() ?: return@withContext null
        val cacheKey = "det_anime_${aniId}_${season}_${if (seasonExplicit) "x" else "a"}"
        cached<MediaDetails?>(cacheKey, 600_000L) {
            val gql = """
                query {
                  Media(id: $numId, type: ANIME) {
                    id
                    idMal
                    isAdult
                    format
                    title { romaji english native }
                    coverImage { extraLarge large }
                    bannerImage
                    description(asHtml: false)
                    episodes
                    duration
                    averageScore
                    seasonYear
                    genres
                    status
                    startDate { year month day }
                    studios(isMain: true) { nodes { name } }
                    nextAiringEpisode { episode airingAt timeUntilAiring }
                    streamingEpisodes { title thumbnail url site }
                    characters(perPage: 10, sort: [ROLE, RELEVANCE]) {
                      nodes { name { full } image { medium } }
                    }
                    recommendations(perPage: 10, sort: [RATING_DESC]) {
                      nodes {
                        mediaRecommendation {
                          id
                          idMal
                          isAdult
                          format
                          title { romaji english native }
                          coverImage { extraLarge large }
                          bannerImage
                          averageScore
                          seasonYear
                          genres
                          status
                          episodes
                          startDate { year month day }
                          nextAiringEpisode { episode airingAt }
                        }
                      }
                    }
                  }
                }
            """.trimIndent()
            val body = JSONObject().put("query", gql).toString()
            val m = runCatching {
                val resp = http.smartRequest(ANILIST_URL, method = "POST", body = body, timeoutMs = 9000L)
                JSONObject(resp.text()).optJSONObject("data")?.optJSONObject("Media")
            }.getOrNull() ?: return@cached null

            val tObj = m.optJSONObject("title")
            val title = tObj.cleanStr("english").ifBlank { tObj.cleanStr("romaji") }.ifBlank { tObj.cleanStr("native") }
            val origTitle = tObj.cleanStr("romaji").ifBlank { tObj.cleanStr("native") }
            val cov = m.optJSONObject("coverImage")
            val poster = cov.cleanStr("extraLarge").ifBlank { cov.cleanStr("large") }
            val backdrop = m.cleanStr("bannerImage").ifBlank { poster }
            val score = m.optInt("averageScore", 0)
            val rating = if (score > 0) String.format(Locale.US, "%.1f", score / 10.0) else ""
            val dur = m.optInt("duration", 0)
            val animeFormat = m.cleanStr("format").ifBlank { "TV" }
            val statusStr = m.cleanStr("status")
            val nextObj = m.optJSONObject("nextAiringEpisode")
            val nextAir = nextObj?.let {
                NextAiringInfo(
                    episode = it.optInt("episode", 0),
                    airingAtSec = it.optLong("airingAt", 0L),
                    timeUntilSec = it.optLong("timeUntilAiring", 0L)
                )
            }

            // Resolve TMDB + IMDb IDs via ARM API, with smart TMDB search fallback
            val arm = runCatching {
                JSONObject(http.getText("https://arm.haglund.dev/api/v2/ids?source=anilist&id=$numId", timeoutMs = 4500L))
            }.getOrNull()
            var tmdbId = if (!animeFormat.equals("MOVIE", true)) arm.cleanStr("themoviedb").takeIf { it.isNotBlank() } else null
            val imdbId = arm.cleanStr("imdb").takeIf { it.startsWith("tt") }
            val idMal = m.optInt("idMal", 0).takeIf { it > 0 }

            val aniYear = m.optInt("seasonYear", 0).takeIf { it > 0 }
                ?: m.optJSONObject("startDate")?.optInt("year", 0)?.takeIf { it > 0 }

            if (tmdbId.isNullOrBlank() && !animeFormat.equals("MOVIE", true)) {
                tmdbId = resolveAnimeTmdbTvId(title, origTitle, aniYear)
            }

            val today = todayIso()
            val nowSec = System.currentTimeMillis() / 1000L
            val nextEp = nextAir?.episode ?: 0
            val totalDeclared = m.optInt("episodes", 0)
            val isNotYetAired = statusStr == "NOT_YET_RELEASED" ||
                (statusStr == "RELEASING" && nextEp == 1 && (nextAir?.airingAtSec ?: 0L) > nowSec)

            var seasonsList: List<SeasonItem> = emptyList()
            var bridgedEpisodes: List<EpisodeItem> = emptyList()
            var tmdbAgeRating = ""
            var resolvedSeason = season

            if (!tmdbId.isNullOrBlank() && !animeFormat.equals("MOVIE", true)) {
                coroutineScope {
                    val tvMetaD = async {
                        runCatching {
                            JSONObject(
                                http.getText(
                                    "https://api.themoviedb.org/3/tv/$tmdbId?api_key=$TMDB_CATALOG_KEY&append_to_response=content_ratings",
                                    timeoutMs = 6000L
                                )
                            )
                        }.getOrNull()
                    }
                    val tvSeasonD = async { fetchTmdbSeasonPair(tmdbId!!, season) }

                    val tvMeta = tvMetaD.await()
                    val tmdbSeasonYears = HashMap<Int, String>()
                    if (tvMeta != null) {
                        tmdbAgeRating = extractTmdbAgeRating(tvMeta, isMovie = false)
                        val sArr = tvMeta.optJSONArray("seasons")
                        if (sArr != null) {
                            val validSeasons = buildList {
                                for (i in 0 until sArr.length()) {
                                    val sObj = sArr.optJSONObject(i) ?: continue
                                    val sNum = sObj.optInt("season_number", 0)
                                    if (sNum > 0) {
                                        val sAir = sObj.cleanStr("air_date")
                                        if (sAir.length >= 4) tmdbSeasonYears[sNum] = sAir.take(4)
                                        add(
                                            SeasonItem(
                                                seasonNumber = sNum,
                                                name = sObj.cleanStr("name").ifBlank { "Season $sNum" },
                                                episodeCount = sObj.optInt("episode_count", 0)
                                            )
                                        )
                                    }
                                }
                            }
                            if (validSeasons.isNotEmpty()) seasonsList = validSeasons
                        }
                    }

                    if (!seasonExplicit && season == 1 && seasonsList.size > 1) {
                        val tLow = "$title $origTitle".lowercase()
                        val byYear = aniYear?.let { yr ->
                            seasonsList.firstOrNull { tmdbSeasonYears[it.seasonNumber] == yr.toString() }?.seasonNumber
                        }
                        val seqMatch = Regex("(?:season|part|cour)\\s*(\\d+)|\\b(\\d+)(?:nd|rd|th)\\s+season\\b|\\b(ii|iii|iv|v)\\s*$", RegexOption.IGNORE_CASE).find(tLow)
                        val roman = mapOf("ii" to 2, "iii" to 3, "iv" to 4, "v" to 5)
                        val parsedSeq = seqMatch?.let { mRes ->
                            roman[mRes.groupValues[3].lowercase()]
                                ?: mRes.groupValues[1].toIntOrNull()
                                ?: mRes.groupValues[2].toIntOrNull()
                        }
                        resolvedSeason = when {
                            byYear != null && byYear > 1 -> byYear
                            parsedSeq != null && parsedSeq > 1 && seasonsList.any { it.seasonNumber == parsedSeq } -> parsedSeq
                            Regex("\\bfinal\\s+season\\b", RegexOption.IGNORE_CASE).containsMatchIn(tLow) -> seasonsList.last().seasonNumber
                            else -> season
                        }
                    }

                    val (sId, sEn) = if (resolvedSeason != season) {
                        fetchTmdbSeasonPair(tmdbId!!, resolvedSeason)
                    } else {
                        tvSeasonD.await()
                    }
                    val tmdbEps = parseTmdbSeasonEpisodes(
                        sJsonId = sId,
                        sJsonEn = sEn,
                        today = today,
                        fallbackStill = backdrop,
                        seasonNum = resolvedSeason,
                        tvMeta = tvMeta
                    )
                    if (tmdbEps.isNotEmpty()) {
                        val maxTmdbEp = tmdbEps.maxOfOrNull { it.episodeNumber } ?: 0
                        val canCompareCumulEp = nextAir != null && nextAir.episode <= maxTmdbEp + 2
                        bridgedEpisodes = tmdbEps.map { ep ->
                            val epRel = when {
                                statusStr == "FINISHED" -> ep.released
                                isNotYetAired -> false
                                ep.airDate.isNotBlank() -> ep.airDate <= today && ep.released
                                nextAir != null && canCompareCumulEp && nextAir.airingAtSec > nowSec && ep.episodeNumber >= nextAir.episode -> false
                                nextEp > 0 && canCompareCumulEp -> ep.episodeNumber < nextEp
                                else -> ep.released
                            }
                            ep.copy(
                                duration = ep.duration.ifBlank { if (dur > 0) "${dur}m" else "" },
                                released = epRel
                            )
                        }
                    }
                }
            }

            val streamingArr = m.optJSONArray("streamingEpisodes")
            val episodes = if (bridgedEpisodes.isNotEmpty()) {
                bridgedEpisodes
            } else if (isNotYetAired) {
                emptyList()
            } else {
                val epCount = when {
                    animeFormat.equals("MOVIE", true) -> 1
                    nextEp > 1 -> nextEp - 1
                    totalDeclared > 0 -> totalDeclared
                    streamingArr != null && streamingArr.length() > 0 -> streamingArr.length()
                    statusStr == "RELEASING" -> 1
                    else -> 0
                }.coerceAtMost(2500)
                (1..epCount).map { num ->
                    val sEp = streamingArr?.optJSONObject(num - 1)
                    val epTitle = sEp.cleanStr("title").ifBlank { "Episode $num" }
                    val epThumb = sEp.cleanStr("thumbnail").ifBlank { backdrop }
                    EpisodeItem(
                        episodeNumber = num,
                        name = epTitle,
                        stillUrl = epThumb,
                        duration = if (dur > 0) "${dur}m" else "",
                        released = true
                    )
                }
            }

            if (seasonsList.isEmpty()) {
                seasonsList = listOf(SeasonItem(1, "Season 1", episodes.size))
            }

            val castNodes = m.optJSONObject("characters")?.optJSONArray("nodes")
            val cast = buildList {
                if (castNodes != null) {
                    for (i in 0 until castNodes.length()) {
                        val c = castNodes.optJSONObject(i) ?: continue
                        add(
                            CastMember(
                                name = c.optJSONObject("name").cleanStr("full"),
                                profileUrl = c.optJSONObject("image").cleanStr("medium")
                            )
                        )
                    }
                }
            }

            val genresArr = m.optJSONArray("genres")
            val genres = buildList {
                if (genresArr != null) {
                    for (i in 0 until genresArr.length()) {
                        val g = genresArr.optString(i, "").trim()
                        if (g.isNotBlank() && !g.equals("null", true)) add(g)
                    }
                }
            }

            val studiosNodes = m.optJSONObject("studios")?.optJSONArray("nodes")
            val studiosText = buildList {
                if (studiosNodes != null) {
                    for (i in 0 until studiosNodes.length()) {
                        val n = studiosNodes.optJSONObject(i).cleanStr("name")
                        if (n.isNotBlank()) add(n)
                    }
                }
            }.distinct().joinToString(", ")

            val recNodes = m.optJSONObject("recommendations")?.optJSONArray("nodes")
            val similar = buildList {
                if (recNodes != null) {
                    for (i in 0 until recNodes.length()) {
                        val mr = recNodes.optJSONObject(i)?.optJSONObject("mediaRecommendation") ?: continue
                        if (isAnimeReleased(mr, today, nowSec)) {
                            parseAniListNode(mr)?.let { add(it) }
                        }
                    }
                }
            }

            MediaDetails(
                id = aniId,
                title = title,
                originalTitle = origTitle,
                tagline = "",
                ageRating = tmdbAgeRating.ifBlank { if (m.optBoolean("isAdult", false)) "18+" else "PG-13" },
                format = animeFormat,
                type = "anime",
                poster = poster,
                backdrop = backdrop,
                year = m.optInt("seasonYear", 0).takeIf { it > 0 }?.toString()
                    ?: m.optJSONObject("startDate")?.optInt("year", 0)?.takeIf { it > 0 }?.toString().orEmpty(),
                rating = rating,
                runtime = if (dur > 0) "$dur Min/Ep" else "",
                status = statusStr,
                synopsis = stripHtml(m.cleanStr("description")).replace(Regex("\\s*\\(Source:[^)]+\\)\\s*$", RegexOption.IGNORE_CASE), "").trim(),
                genres = genres,
                studios = studiosText,
                tmdbId = tmdbId,
                imdbId = imdbId,
                idMal = idMal,
                origLang = "ja",
                cast = cast,
                seasons = seasonsList,
                episodes = episodes,
                similar = similar,
                nextAiring = nextAir,
                currentSeason = resolvedSeason
            )
        }
    }

    private suspend fun searchAniList(q: String): List<MediaItem> {
        val safeQ = q.replace("\"", "\\\"")
        val adultFilter = ", isAdult: false"
        val gql = """
            query {
              Page(page: 1, perPage: 20) {
                pageInfo { hasNextPage currentPage lastPage }
                media(type: ANIME$adultFilter, search: "$safeQ") {
                  id
                  idMal
                  isAdult
                  format
                  title { romaji english native }
                  coverImage { extraLarge large }
                  bannerImage
                  description(asHtml: false)
                  episodes
                  averageScore
                  seasonYear
                  genres
                  status
                  startDate { year month day }
                  nextAiringEpisode { episode airingAt }
                }
              }
            }
        """.trimIndent()
        return runCatching { fetchAniListPage(gql).items }.getOrDefault(emptyList())
    }

    private suspend fun fetchAniListPage(query: String): CatalogPage {
        val body = JSONObject().put("query", query).toString()
        val resp = http.smartRequest(ANILIST_URL, method = "POST", body = body, timeoutMs = 8500L)
        if (resp.status !in 200..299) return CatalogPage()
        val pageObj = JSONObject(resp.text())
            .optJSONObject("data")
            ?.optJSONObject("Page") ?: return CatalogPage()
        val hasNext = pageObj.optJSONObject("pageInfo")?.optBoolean("hasNextPage", false) ?: false
        val arr = pageObj.optJSONArray("media") ?: return CatalogPage()
        val today = todayIso()
        val nowSec = System.currentTimeMillis() / 1000L
        val items = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (!isAnimeReleased(obj, today, nowSec)) continue
                parseAniListNode(obj)?.let { add(it) }
            }
        }
        return CatalogPage(items = items, hasMore = hasNext)
    }

    private fun parseAniListNode(obj: JSONObject): MediaItem? {
        val id = obj.optInt("id", 0)
        if (id <= 0) return null
        val tObj = obj.optJSONObject("title")
        val title = tObj.cleanStr("english")
            .ifBlank { tObj.cleanStr("romaji") }
            .ifBlank { tObj.cleanStr("native") }
        if (title.isBlank()) return null
        val cov = obj.optJSONObject("coverImage")
        val poster = cov.cleanStr("extraLarge").ifBlank { cov.cleanStr("large") }
        val banner = obj.cleanStr("bannerImage").ifBlank { poster }
        val score = obj.optInt("averageScore", 0)
        val rating = if (score > 0) String.format(Locale.US, "%.1f", score / 10.0) else ""
        val genres = mutableListOf<String>()
        obj.optJSONArray("genres")?.let { g ->
            for (k in 0 until g.length()) {
                val item = g.optString(k).takeUnless { it.equals("null", true) }.orEmpty()
                if (item.isNotBlank()) genres.add(item)
            }
        }
        val isAdult = obj.optBoolean("isAdult", false)
        val hasAdultGenre = genres.any { it.equals("Hentai", true) || it.equals("Erotica", true) }
        if (isAdult || hasAdultGenre) {
            return null
        }
        return MediaItem(
            id = id.toString(),
            title = title,
            type = "anime",
            poster = poster,
            backdrop = banner,
            year = obj.optInt("seasonYear", 0).takeIf { it > 0 }?.toString().orEmpty(),
            rating = rating,
            synopsis = stripHtml(obj.cleanStr("description")),
            genres = genres,
            status = obj.cleanStr("status"),
            episodesCount = obj.optInt("episodes", 0).takeIf { it > 0 },
            idMal = obj.optInt("idMal", 0).takeIf { it > 0 },
            origLang = "ja",
            isAdult = obj.optBoolean("isAdult", false)
        )
    }

    private suspend fun fetchTmdbSeasonPair(tvId: String, season: Int): Pair<JSONObject?, JSONObject?> = coroutineScope {
        val epUrlId = "https://api.themoviedb.org/3/tv/$tvId/season/$season?api_key=$TMDB_CATALOG_KEY&language=id-ID"
        val epUrlEn = "https://api.themoviedb.org/3/tv/$tvId/season/$season?api_key=$TMDB_CATALOG_KEY&language=en-US"
        val idD = async { runCatching { JSONObject(http.getText(epUrlId, timeoutMs = 6500L)) }.getOrNull() }
        val enD = async { runCatching { JSONObject(http.getText(epUrlEn, timeoutMs = 6500L)) }.getOrNull() }
        idD.await() to enD.await()
    }

    private fun parseTmdbSeasonEpisodes(
        sJsonId: JSONObject?,
        sJsonEn: JSONObject?,
        today: String,
        fallbackStill: String = "",
        seasonNum: Int = 1,
        tvMeta: JSONObject? = null
    ): List<EpisodeItem> {
        val baseArr = (sJsonEn ?: sJsonId)?.optJSONArray("episodes") ?: return emptyList()
        val idArr = sJsonId?.optJSONArray("episodes")
        val idMap = HashMap<Int, JSONObject>()
        if (idArr != null) {
            for (i in 0 until idArr.length()) {
                val obj = idArr.optJSONObject(i) ?: continue
                val num = obj.optInt("episode_number", 0)
                if (num > 0) idMap[num] = obj
            }
        }
        val nextObj = tvMeta?.optJSONObject("next_episode_to_air")
        val lastObj = tvMeta?.optJSONObject("last_episode_to_air")
        val nextUnAiredSeason = nextObj?.optInt("season_number", 0)?.takeIf { it > 0 }
        val nextUnAiredEp = nextObj?.optInt("episode_number", 0)?.takeIf { it > 0 }
        val nextUnAiredDate = nextObj.cleanStr("air_date")
        val lastAiredSeason = lastObj?.optInt("season_number", 0)?.takeIf { it > 0 }
        val lastAiredEp = lastObj?.optInt("episode_number", 0)?.takeIf { it > 0 }
        val seriesStatus = tvMeta.cleanStr("status")

        return buildList {
            for (i in 0 until baseArr.length()) {
                val e = baseArr.optJSONObject(i) ?: continue
                val epNum = e.optInt("episode_number", i + 1)
                val epId = idMap[epNum]
                val air = e.cleanStr("air_date").ifBlank { epId.cleanStr("air_date") }
                val still = e.cleanStr("still_path").ifBlank { epId.cleanStr("still_path") }
                val runtimeMin = e.optInt("runtime", 0)
                val released = isTmdbEpisodeReleased(
                    epNum = epNum,
                    seasonNum = seasonNum,
                    airDate = air,
                    today = today,
                    nextUnAiredSeason = nextUnAiredSeason,
                    nextUnAiredEp = nextUnAiredEp,
                    nextUnAiredDate = nextUnAiredDate,
                    lastAiredSeason = lastAiredSeason,
                    lastAiredEp = lastAiredEp,
                    seriesStatus = seriesStatus,
                    hasStillOrRuntime = still.startsWith("/") || runtimeMin > 0
                )
                val idName = epId.cleanStr("name")
                    .takeIf { it.isNotBlank() && !it.matches(Regex("^Episode\\s+\\d+$", RegexOption.IGNORE_CASE)) }
                    .orEmpty()
                val name = idName.ifBlank { e.cleanStr("name") }.ifBlank { "Episode $epNum" }
                val overview = epId.cleanStr("overview").ifBlank { e.cleanStr("overview") }
                val epVote = e.optDouble("vote_average", 0.0)
                add(
                    EpisodeItem(
                        episodeNumber = epNum,
                        name = name,
                        overview = overview,
                        stillUrl = if (still.startsWith("/")) "${TMDB_IMAGE_BASE}w500$still" else fallbackStill,
                        airDate = air,
                        released = released,
                        duration = if (runtimeMin > 0) "${runtimeMin}m" else "",
                        rating = if (!epVote.isNaN() && epVote > 0.0) String.format(Locale.US, "%.1f", epVote) else ""
                    )
                )
            }
        }
    }

    private fun extractTmdbAgeRating(obj: JSONObject?, isMovie: Boolean): String {
        if (obj == null) return ""
        if (isMovie) {
            val results = obj.optJSONObject("release_dates")?.optJSONArray("results") ?: return ""
            var firstCert = ""
            var usCert = ""
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                val iso = r.cleanStr("iso_3166_1")
                val arr = r.optJSONArray("release_dates") ?: continue
                var cert = ""
                for (j in 0 until arr.length()) {
                    val c = arr.optJSONObject(j).cleanStr("certification")
                    if (c.isNotBlank()) {
                        cert = c
                        break
                    }
                }
                if (cert.isNotBlank()) {
                    if (iso.equals("ID", true)) return cert
                    if (iso.equals("US", true) && usCert.isBlank()) usCert = cert
                    if (firstCert.isBlank()) firstCert = cert
                }
            }
            return usCert.ifBlank { firstCert }
        } else {
            val results = obj.optJSONObject("content_ratings")?.optJSONArray("results") ?: return ""
            var firstCert = ""
            var usCert = ""
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                val iso = r.cleanStr("iso_3166_1")
                val cert = r.cleanStr("rating")
                if (cert.isNotBlank()) {
                    if (iso.equals("ID", true)) return cert
                    if (iso.equals("US", true) && usCert.isBlank()) usCert = cert
                    if (firstCert.isBlank()) firstCert = cert
                }
            }
            return usCert.ifBlank { firstCert }
        }
    }

    private suspend fun resolveAnimeTmdbTvId(rawTitle: String, altTitle: String = "", targetYear: Int? = null): String? {
        val candidate = rawTitle
            .ifBlank { altTitle }
            .replace(Regex("(?:Season|S)\\s*\\d+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\d+(?:st|nd|rd|th)\\s*Season", RegexOption.IGNORE_CASE), "")
            .replace(Regex("Part\\s*\\d+", RegexOption.IGNORE_CASE), "")
            .trim()
        if (candidate.isBlank()) return null
        fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
        fun nums(s: String) = Regex("\\b\\d+\\b").findAll(s).map { it.value }.filter { it.toIntOrNull()?.let { n -> n < 1900 || n > 2050 } != false }.toSet()
        val targetNorms = listOf(candidate, altTitle).map(::norm).filter { it.isNotBlank() }.distinct()
        val url = "https://api.themoviedb.org/3/search/tv?api_key=$TMDB_CATALOG_KEY&query=${enc(candidate)}"
        return runCatching {
            val arr = JSONObject(http.getText(url, timeoutMs = 5500L)).optJSONArray("results") ?: return null
            var bestId: Int? = null
            var bestScore = -1_000_000.0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val isAnimeLike = o.cleanStr("original_language") == "ja" ||
                    (o.optJSONArray("genre_ids")?.let { g ->
                        (0 until g.length()).any { g.optInt(it) == 16 }
                    } == true)
                val cNames = listOf(o.cleanStr("name"), o.cleanStr("original_name")).map(::norm).filter { it.isNotBlank() }
                var titleScore = 0.0
                for (cn in cNames) {
                    for (tn in targetNorms) {
                        if (cn == tn) {
                            titleScore = maxOf(titleScore, 200_000.0)
                        } else if (nums(cn) == nums(tn)) {
                            val cTok = cn.split(" ").filter { it.length > 1 }
                            val tTok = tn.split(" ").filter { it.length > 1 }
                            val hits = tTok.count { it in cTok }
                            val rec = if (tTok.isNotEmpty()) hits.toDouble() / tTok.size else 0.0
                            val prec = if (cTok.isNotEmpty()) hits.toDouble() / cTok.size else 0.0
                            if (rec >= 0.75 && prec >= 0.6) {
                                titleScore = maxOf(titleScore, 140_000.0 * rec * prec)
                            }
                        }
                    }
                }
                val candYear = o.cleanStr("first_air_date").take(4).toIntOrNull()
                val yearAdj = if (targetYear != null && candYear != null) {
                    when (kotlin.math.abs(candYear - targetYear)) {
                        0 -> 120_000.0
                        1 -> 50_000.0
                        else -> -180_000.0
                    }
                } else 0.0
                val baseScore = o.optInt("vote_count", 0) * 10.0 + o.optDouble("popularity", 0.0)
                val weighted = titleScore + yearAdj + (if (isAnimeLike) 50_000.0 else 0.0) + baseScore
                if (weighted > bestScore) {
                    bestScore = weighted
                    bestId = o.optInt("id", 0).takeIf { it > 0 }
                }
            }
            bestId?.toString()
        }.getOrNull()
    }

    private suspend fun fetchTmdbList(pathWithQuery: String, forcedType: String? = null): List<MediaItem> =
        fetchTmdbPage(pathWithQuery, page = 1, forcedType = forcedType).items

    private suspend fun fetchTmdbPage(pathWithQuery: String, page: Int, forcedType: String? = null): CatalogPage {
        val sep = if ('?' in pathWithQuery) "&" else "?"
        val fullUrl = "https://api.themoviedb.org/3/$pathWithQuery${sep}api_key=$TMDB_CATALOG_KEY"
        return runCatching {
            val txt = http.getText(fullUrl, timeoutMs = 8000L)
            val json = JSONObject(txt)
            val arr = json.optJSONArray("results")
            val totalPages = json.optInt("total_pages", 1).coerceAtLeast(1)
            val items = parseTmdbArray(arr, forcedType)
            CatalogPage(items = items, hasMore = page < totalPages && arr != null && arr.length() > 0)
        }.getOrDefault(CatalogPage())
    }

    private fun isAnimeKeyword(str: String): Boolean = com.enigma.cinema.engine.MediaInspector.isAnimeFranchise(str)

    private fun parseTmdbArray(arr: JSONArray?, forcedType: String? = null): List<MediaItem> {
        if (arr == null) return emptyList()
        val today = todayIso()
        val out = mutableListOf<MediaItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val mediaType = o.cleanStr("media_type").ifBlank { forcedType ?: "movie" }
            if (mediaType == "person") continue
            if (!isTmdbReleased(o, today)) continue
            val title = o.cleanStr("title").ifBlank { o.cleanStr("name") }
            if (title.isBlank()) continue
            val posterPath = o.cleanStr("poster_path")
            if (!posterPath.startsWith("/")) continue
            val relDate = o.cleanStr("release_date").ifBlank { o.cleanStr("first_air_date") }

            val origTitle = o.cleanStr("original_title").ifBlank { o.cleanStr("original_name") }
            val origLang = o.cleanStr("original_language").ifBlank { "en" }
            val genreIds = o.optJSONArray("genre_ids")
            val isAnimGenre = genreIds != null && (0 until genreIds.length()).any { genreIds.optInt(it) == 16 }
            val isFranchiseAnime = isAnimeKeyword("$title $origTitle")
            val isAnime = isAnimGenre && (origLang == "ja" || origLang == "ko" || origLang == "zh" || isFranchiseAnime)

            val finalType = when {
                forcedType != null -> forcedType
                isAnime -> "anime"
                mediaType == "movie" -> "movie"
                origLang == "ko" || origLang == "ja" -> "drakor"
                origLang == "zh" -> "drachin"
                else -> "tv"
            }
            val backdropPath = o.cleanStr("backdrop_path")
            val vote = o.optDouble("vote_average", 0.0)
            val genres = buildList {
                if (genreIds != null) {
                    for (g in 0 until genreIds.length()) {
                        TMDB_GENRE_ID_MAP[genreIds.optInt(g)]?.let { add(it) }
                    }
                }
            }
            out.add(
                MediaItem(
                    id = o.optInt("id").toString(),
                    title = title,
                    type = finalType,
                    poster = "${TMDB_IMAGE_BASE}w500$posterPath",
                    backdrop = if (backdropPath.startsWith("/")) "${TMDB_IMAGE_BASE}w1280$backdropPath" else "",
                    year = relDate.take(4),
                    rating = if (!vote.isNaN() && vote > 0) String.format(Locale.US, "%.1f", vote) else "",
                    synopsis = o.cleanStr("overview"),
                    genres = genres,
                    tmdbId = o.optInt("id").toString(),
                    origLang = origLang,
                    isAdult = o.optBoolean("adult", false),
                    source = "tmdb",
                    tmdbMediaType = mediaType
                )
            )
        }
        return out
    }

    private fun stripHtml(s: String): String =
        s.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s{2,}"), " ").trim()

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> cached(
        key: String,
        ttlMs: Long,
        shouldCache: (T) -> Boolean = { true },
        block: suspend () -> T
    ): T {
        val now = System.currentTimeMillis()
        val hit = apiCache[key]
        if (hit != null && now - hit.first < ttlMs) return hit.second as T
        val fresh = block()
        if (fresh != null && shouldCache(fresh)) {
            apiCache[key] = now to fresh
            if (apiCache.size > 160) {
                val expiredKeys = apiCache.entries.filter { now - it.value.first >= ttlMs }.map { it.key }
                expiredKeys.forEach { apiCache.remove(it) }
                if (apiCache.size > 160) {
                    apiCache.entries.minByOrNull { it.value.first }?.key?.let { apiCache.remove(it) }
                }
            }
        }
        return fresh
    }
}
