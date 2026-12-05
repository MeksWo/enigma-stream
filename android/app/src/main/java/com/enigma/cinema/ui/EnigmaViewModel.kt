package com.enigma.cinema.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.enigma.cinema.EnigmaApp
import com.enigma.cinema.core.model.AppUpdateInfo
import com.enigma.cinema.core.model.GenreOption
import com.enigma.cinema.core.model.HistoryItem
import com.enigma.cinema.core.model.MediaDetails
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.core.model.AnimeScheduleItem
import com.enigma.cinema.core.model.ScheduleDayInfo
import com.enigma.cinema.data.CatalogPage
import com.enigma.cinema.data.CatalogRepository
import com.enigma.cinema.data.SearchBundle
import com.enigma.cinema.player.EnigmaPlayerController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class MainNavTab(val label: String) {
    HOME("Beranda"),
    ANIME("Anime"),
    MOVIES("Film Bioskop"),
    DRAKOR("Drama Korea"),
    SERIES("Series Barat"),
    FAVORITES("Daftar Saya"),
    HISTORY("Riwayat"),
    SEARCH("Cari"),
    SETTINGS("Pengaturan")
}

data class HomeUiState(
    val isLoading: Boolean = true,
    val error: String? = null,
    val heroItems: List<MediaItem> = emptyList(),
    val trendingAll: List<MediaItem> = emptyList(),
    val trendingMovies: List<MediaItem> = emptyList(),
    val trendingTv: List<MediaItem> = emptyList(),
    val trendingFilter: String = "all", // "all" | "movie" | "tv"
    val categoryFilter: String = "all", // "all" | "anime" | "movie" | "drakor" | "tv"
    val animeList: List<MediaItem> = emptyList(),
    val movieList: List<MediaItem> = emptyList(),
    val drakorList: List<MediaItem> = emptyList(),
    val seriesList: List<MediaItem> = emptyList(),
    val top10List: List<MediaItem> = emptyList()
)

data class ExploreUiState(
    val category: String = "anime", // "anime" | "movie" | "drakor" | "series"
    val genre: String = "",
    val sort: String = "popularity.desc", // "popularity.desc" | "release_date.desc" | "vote_average.desc"
    val genreOptions: List<GenreOption> = CatalogRepository.GENRES_ANIME,
    val featuredNewItems: List<MediaItem> = emptyList(),
    val featuredPopItems: List<MediaItem> = emptyList(),
    val items: List<MediaItem> = emptyList(),
    val page: Int = 1,
    val hasMore: Boolean = true,
    val isLoading: Boolean = false,
    val isAppending: Boolean = false,
    val animeSchedule: List<AnimeScheduleItem> = emptyList(),
    val scheduleOffset: Int = 0,
    val scheduleDays: List<ScheduleDayInfo> = emptyList(),
    val isScheduleLoading: Boolean = false,
    val error: String? = null
)

data class SearchUiState(
    val query: String = "",
    val isSearching: Boolean = false,
    val results: SearchBundle = SearchBundle()
)

data class DetailUiState(
    val isOpen: Boolean = false,
    val isLoading: Boolean = false,
    val sourceItem: MediaItem? = null,
    val details: MediaDetails? = null,
    val selectedSeason: Int = 1,
    val selectedBatchIndex: Int = 0,
    val isFavorite: Boolean = false,
    val airingCountdownLabel: String = ""
)

data class SettingsUiState(
    val cacheSizeMb: String = "0.0 MB",
    val savedSubSyncCount: Int = 0,
    val isCheckingUpdate: Boolean = false,
    val updateInfo: AppUpdateInfo? = null,
    val feedbackToast: String? = null
)

@OptIn(FlowPreview::class)
class EnigmaViewModel(application: Application) : AndroidViewModel(application) {

    val services = (application as EnigmaApp).services
    val prefsStore = services.prefs
    val playerController = EnigmaPlayerController(application, services)

    val prefs = prefsStore.prefs
    val favorites: StateFlow<List<MediaItem>> = prefsStore.favorites
    val history: StateFlow<List<HistoryItem>> = prefsStore.history

    private val _currentTab = MutableStateFlow(MainNavTab.HOME)
    val currentTab: StateFlow<MainNavTab> = _currentTab.asStateFlow()

    private val _homeState = MutableStateFlow(HomeUiState())
    val homeState: StateFlow<HomeUiState> = _homeState.asStateFlow()

    private val _exploreState = MutableStateFlow(ExploreUiState())
    val exploreState: StateFlow<ExploreUiState> = _exploreState.asStateFlow()

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    private val _detailState = MutableStateFlow(DetailUiState())
    val detailState: StateFlow<DetailUiState> = _detailState.asStateFlow()

    private val _settingsState = MutableStateFlow(SettingsUiState())
    val settingsState: StateFlow<SettingsUiState> = _settingsState.asStateFlow()

    private val searchQueryFlow = MutableStateFlow("")
    private val immediateSearchFlow = MutableSharedFlow<String>(extraBufferCapacity = 4)
    private var lastImmediateSearchQ = ""
    private var lastImmediateSearchAt = 0L
    private var exploreJob: Job? = null
    private var detailJob: Job? = null
    private var toastJob: Job? = null

    init {
        loadHomeCatalog()
        loadExplore(reset = true)
        refreshCacheSize()

        viewModelScope.launch {
            merge(
                searchQueryFlow.debounce(280L)
                    .filter { q -> q != lastImmediateSearchQ || (System.currentTimeMillis() - lastImmediateSearchAt > 600L) }
                    .distinctUntilChanged(),
                immediateSearchFlow
            ).collectLatest { q ->
                val trimmed = q.trim()
                if (trimmed.length < 2) {
                    _searchState.update { it.copy(isSearching = false, results = SearchBundle()) }
                } else {
                    _searchState.update { it.copy(isSearching = true) }
                    val res = runCatching { services.catalog.searchAll(trimmed) }.getOrDefault(SearchBundle())
                    _searchState.update { it.copy(isSearching = false, results = res) }
                }
            }
        }

        // Countdown ticker for AniList / LiveChart & AnimeSchedule airing badge in Detail view
        viewModelScope.launch {
            while (true) {
                delay(1000L)
                val cur = _detailState.value
                val airing = cur.details?.nextAiring
                if (cur.isOpen && airing != null) {
                    val rem = airing.airingAtSec - (System.currentTimeMillis() / 1000L)
                    if (rem > 0) {
                        val d = rem / 86400
                        val h = (rem % 86400) / 3600
                        val m = (rem % 3600) / 60
                        val s = rem % 60
                        val txt = buildString {
                            append("Ep ${airing.episode} tayang dalam ")
                            if (d > 0) append("${d}h ")
                            append("${h}j ${m}m ${s}d • LiveChart & AnimeSchedule")
                        }
                        _detailState.update { it.copy(airingCountdownLabel = txt) }
                    } else {
                        _detailState.update {
                            it.copy(airingCountdownLabel = "Episode ${airing.episode} sudah tayang • LiveChart & AnimeSchedule")
                        }
                    }
                } else if (cur.isOpen && cur.airingCountdownLabel.isNotBlank()) {
                    _detailState.update { it.copy(airingCountdownLabel = "") }
                }
            }
        }
    }

    fun selectTab(tab: MainNavTab) {
        _currentTab.value = tab
        val catForTab = when (tab) {
            MainNavTab.ANIME -> "anime"
            MainNavTab.MOVIES -> "movie"
            MainNavTab.DRAKOR -> "drakor"
            MainNavTab.SERIES -> "series"
            else -> null
        }
        if (catForTab != null) {
            val cur = _exploreState.value
            if (cur.category != catForTab || cur.items.isEmpty()) {
                setExploreCategory(catForTab)
            }
        }
        if (tab == MainNavTab.SETTINGS) {
            refreshCacheSize()
        }
    }

    fun openExploreForCategory(cat: String) {
        val (cleanCat, targetTab) = when (cat) {
            "anime" -> "anime" to MainNavTab.ANIME
            "movie" -> "movie" to MainNavTab.MOVIES
            "drakor" -> "drakor" to MainNavTab.DRAKOR
            "drachin" -> "drachin" to MainNavTab.SERIES
            else -> "series" to MainNavTab.SERIES
        }
        val genres = when (cleanCat) {
            "anime" -> CatalogRepository.GENRES_ANIME
            "movie" -> CatalogRepository.GENRES_MOVIE
            else -> CatalogRepository.GENRES_TV
        }
        _exploreState.update {
            ExploreUiState(
                category = cleanCat,
                genre = "",
                sort = "popularity.desc",
                genreOptions = genres
            )
        }
        _currentTab.value = targetTab
        loadExplore(reset = true)
    }

    fun loadHomeCatalog() {
        viewModelScope.launch {
            _homeState.update { it.copy(isLoading = true, error = null) }
            try {
                coroutineScope {
                    val trendD = async { services.catalog.getTrending() }
                    val animeD = async { services.catalog.getAnime(page = 1, genre = "", sort = "popularity.desc") }
                    val movieD = async { services.catalog.getMovies(page = 1, genre = "", sort = "popularity.desc") }
                    val drakorD = async { services.catalog.getSeries(page = 1, genre = "", sort = "popularity.desc", category = "drakor") }
                    val seriesD = async { services.catalog.getSeries(page = 1, genre = "", sort = "popularity.desc", category = "series") }

                    val trend = trendD.await()
                    val anime = animeD.await()
                    val movies = movieD.await()
                    val drakor = drakorD.await()
                    val series = seriesD.await()

                    val combinedTop10 = buildList<MediaItem> {
                        val pools = listOf(trend.all, anime, movies, drakor)
                        var idx = 0
                        while (size < 10 && idx < 10) {
                            for (p in pools) {
                                val item = p.getOrNull(idx)
                                if (item != null && none { it.id == item.id && it.type == item.type }) {
                                    add(item)
                                    if (size >= 10) break
                                }
                            }
                            idx++
                        }
                    }

                    val allEmpty = trend.all.isEmpty() && trend.hero.isEmpty() && anime.isEmpty() && movies.isEmpty()
                    _homeState.update {
                        it.copy(
                            isLoading = false,
                            error = if (allEmpty) "Gagal memuat katalog. Periksa koneksi internet Anda." else null,
                            heroItems = trend.hero,
                            trendingAll = trend.all,
                            trendingMovies = trend.movies,
                            trendingTv = trend.tv,
                            animeList = anime,
                            movieList = movies,
                            drakorList = drakor,
                            seriesList = series,
                            top10List = combinedTop10
                        )
                    }
                }
            } catch (e: Exception) {
                _homeState.update {
                    it.copy(
                        isLoading = false,
                        error = "Gagal memuat katalog (${e.localizedMessage ?: "Periksa koneksi"})"
                    )
                }
            }
        }
    }

    fun setHomeCategoryFilter(cat: String) {
        _homeState.update { it.copy(categoryFilter = cat) }
    }

    fun setTrendingFilter(filter: String) {
        _homeState.update { it.copy(trendingFilter = filter) }
    }

    fun setExploreCategory(cat: String) {
        val genres = when (cat) {
            "anime" -> CatalogRepository.GENRES_ANIME
            "movie" -> CatalogRepository.GENRES_MOVIE
            else -> CatalogRepository.GENRES_TV
        }
        _exploreState.update {
            ExploreUiState(
                category = cat,
                genre = "",
                sort = "popularity.desc",
                genreOptions = genres
            )
        }
        loadExplore(reset = true)
    }

    fun setExploreGenre(slug: String) {
        _exploreState.update { it.copy(genre = slug) }
        loadExplore(reset = true)
    }

    fun setExploreSort(sort: String) {
        _exploreState.update { it.copy(sort = sort) }
        loadExplore(reset = true)
    }

    fun loadExplore(reset: Boolean) {
        val cur = _exploreState.value
        if (reset) {
            exploreJob?.cancel()
            _exploreState.update { it.copy(page = 1, hasMore = true, isLoading = true, isAppending = false, items = emptyList()) }
        } else {
            if (cur.isLoading || cur.isAppending || !cur.hasMore) return
            _exploreState.update { it.copy(isAppending = true) }
        }
        val reqCategory = cur.category
        val reqGenre = cur.genre
        val reqSort = cur.sort
        val targetPage = if (reset) 1 else cur.page + 1

        exploreJob = viewModelScope.launch {
            coroutineScope {
                val mainD = async {
                    runCatching {
                        when (reqCategory) {
                            "anime" -> services.catalog.getAnimePage(targetPage, reqGenre, reqSort)
                            "movie" -> services.catalog.getMoviesPage(targetPage, reqGenre, reqSort)
                            "drakor" -> services.catalog.getSeriesPage(targetPage, reqGenre, reqSort, category = "drakor")
                            "drachin" -> services.catalog.getSeriesPage(targetPage, reqGenre, reqSort, category = "drachin")
                            else -> services.catalog.getSeriesPage(targetPage, reqGenre, reqSort, category = "series")
                        }
                    }.getOrDefault(CatalogPage())
                }
                val newRailD = if (reset && reqGenre.isBlank() && reqSort == "popularity.desc") {
                    async {
                        runCatching {
                            when (reqCategory) {
                                "anime" -> services.catalog.getAnime(1, "", sort = "TRENDING_DESC", status = "RELEASING")
                                "movie" -> services.catalog.getMovies(1, "", sort = "newest")
                                "drakor" -> services.catalog.getSeries(1, "", sort = "newest", category = "drakor")
                                "drachin" -> services.catalog.getSeries(1, "", sort = "newest", category = "drachin")
                                else -> services.catalog.getSeries(1, "", sort = "newest", category = "series")
                            }
                        }.getOrDefault(emptyList())
                    }
                } else null

                val popRailD = if (reset && reqGenre.isBlank() && reqSort == "popularity.desc") {
                    async {
                        runCatching {
                            when (reqCategory) {
                                "anime" -> services.catalog.getAnime(1, "", sort = "SCORE_DESC")
                                "movie" -> services.catalog.getMovies(1, "", sort = "top_rated")
                                "drakor" -> services.catalog.getSeries(1, "", sort = "top_rated", category = "drakor")
                                "drachin" -> services.catalog.getSeries(1, "", sort = "top_rated", category = "drachin")
                                else -> services.catalog.getSeries(1, "", sort = "top_rated", category = "series")
                            }
                        }.getOrDefault(emptyList())
                    }
                } else null

                val schedD = if (reset && (reqCategory == "anime" || reqCategory == "drakor")) {
                    async {
                        runCatching {
                            if (reqCategory == "anime") services.catalog.getAnimeSchedule(0)
                            else services.catalog.getDrakorSchedule(0)
                        }.getOrDefault(emptyList<ScheduleDayInfo>() to emptyList<AnimeScheduleItem>())
                    }
                } else null

                val fetchedPage = mainD.await()
                val newRail = newRailD?.await()
                val popRail = popRailD?.await()
                val schedResult = schedD?.await()
                val fetched = fetchedPage.items

                _exploreState.update { st ->
                    if (st.category != reqCategory || st.genre != reqGenre || st.sort != reqSort) {
                        return@update st
                    }
                    val merged = if (reset) fetched else (st.items + fetched).distinctBy { "${it.type}_${it.id}" }
                    val isSchedCat = reqCategory == "anime" || reqCategory == "drakor"
                    st.copy(
                        featuredNewItems = newRail?.take(18) ?: st.featuredNewItems,
                        featuredPopItems = popRail?.takeIf { it.isNotEmpty() }?.take(18)
                            ?: if (reset && reqGenre.isBlank() && reqSort == "popularity.desc") fetched.take(18) else st.featuredPopItems,
                        animeSchedule = if (isSchedCat && schedResult != null) schedResult.second else (if (reset) emptyList() else st.animeSchedule),
                        scheduleDays = if (isSchedCat && schedResult != null) schedResult.first else (if (reset) emptyList() else st.scheduleDays),
                        scheduleOffset = if (reset && isSchedCat) 0 else st.scheduleOffset,
                        items = merged,
                        page = targetPage,
                        hasMore = fetchedPage.hasMore,
                        isLoading = false,
                        isAppending = false,
                        error = if (reset && merged.isEmpty()) "Gagal memuat katalog ($reqCategory). Periksa koneksi lalu coba lagi." else null
                    )
                }
            }
        }
    }

    private var scheduleJob: Job? = null

    fun switchAnimeScheduleDay(offset: Int) {
        val cat = _exploreState.value.category
        scheduleJob?.cancel()
        scheduleJob = viewModelScope.launch {
            _exploreState.update { it.copy(scheduleOffset = offset, isScheduleLoading = true) }
            val result = runCatching {
                if (cat == "drakor") services.catalog.getDrakorSchedule(offset)
                else services.catalog.getAnimeSchedule(offset)
            }.getOrNull()

            _exploreState.update { cur ->
                if (cur.category != cat) cur
                else {
                    val newDays = result?.first?.takeIf { it.isNotEmpty() } ?: cur.scheduleDays
                    val newItems = result?.second ?: cur.animeSchedule
                    cur.copy(
                        scheduleOffset = offset,
                        scheduleDays = newDays,
                        animeSchedule = newItems,
                        isScheduleLoading = false
                    )
                }
            }
        }
    }

    fun updateSearchQuery(q: String) {
        _searchState.update { it.copy(query = q) }
        searchQueryFlow.value = q
    }

    fun submitSearchNow(q: String) {
        _searchState.update { it.copy(query = q) }
        lastImmediateSearchQ = q
        lastImmediateSearchAt = System.currentTimeMillis()
        searchQueryFlow.value = q
        immediateSearchFlow.tryEmit(q)
    }

    fun openDetails(item: MediaItem, season: Int = 1) {
        val cleanSeason = if (item.type == "movie") 1 else season.coerceAtLeast(1)
        detailJob?.cancel()
        _detailState.update {
            DetailUiState(
                isOpen = true,
                isLoading = true,
                sourceItem = item,
                selectedSeason = cleanSeason,
                selectedBatchIndex = 0,
                isFavorite = prefsStore.isFavorite(item.id, item.type)
            )
        }
        detailJob = viewModelScope.launch {
            val det = runCatching {
                services.catalog.getDetails(item.type, item.id, cleanSeason, item.source, item.tmdbMediaType, seasonExplicit = season > 1)
            }.getOrNull()
            _detailState.update {
                if (!it.isOpen || it.sourceItem?.id != item.id || it.sourceItem?.type != item.type) it
                else it.copy(
                    isLoading = false,
                    details = det,
                    selectedSeason = det?.currentSeason ?: it.selectedSeason
                )
            }
        }
    }

    fun selectDetailSeason(seasonNum: Int) {
        val src = _detailState.value.sourceItem ?: return
        detailJob?.cancel()
        _detailState.update { it.copy(selectedSeason = seasonNum, selectedBatchIndex = 0, isLoading = true) }
        detailJob = viewModelScope.launch {
            val det = runCatching {
                services.catalog.getDetails(src.type, src.id, seasonNum, src.source, src.tmdbMediaType, seasonExplicit = true)
            }.getOrNull()
            _detailState.update {
                if (!it.isOpen || it.sourceItem?.id != src.id || it.sourceItem?.type != src.type) it
                else it.copy(isLoading = false, details = det)
            }
        }
    }

    fun selectDetailBatch(batchIndex: Int) {
        _detailState.update { it.copy(selectedBatchIndex = batchIndex) }
    }

    fun closeDetails() {
        detailJob?.cancel()
        _detailState.update { DetailUiState(isOpen = false) }
    }

    fun toggleFavorite(item: MediaItem): Boolean {
        val added = prefsStore.toggleFavorite(item)
        val cur = _detailState.value
        if (cur.isOpen && cur.sourceItem?.id == item.id && cur.sourceItem?.type == item.type) {
            _detailState.update { it.copy(isFavorite = added) }
        }
        return added
    }

    fun playFromItem(item: MediaItem, season: Int = 1, episode: Int = 1, details: MediaDetails? = null) {
        if (details != null) {
            playerController.openMedia(item, season, episode, details)
        } else {
            // Load details silently if starting from Hero/History card so next episodes & IMDb/AniList IDs are ready
            playerController.openMedia(item, season, episode, null)
            if (item.type != "movie") {
                viewModelScope.launch {
                    val det = runCatching {
                        services.catalog.getDetails(item.type, item.id, season, item.source, item.tmdbMediaType)
                    }.getOrNull()
                    if (det != null) {
                        playerController.attachMediaDetails(det)
                        _detailState.update {
                            if (it.sourceItem?.id == item.id && it.sourceItem?.type == item.type) it.copy(details = det) else it
                        }
                    }
                }
            }
        }
    }

    fun playHistoryItem(h: HistoryItem) {
        playFromItem(
            item = h.toMediaItem(),
            season = h.season ?: 1,
            episode = h.episode ?: 1,
            details = null
        )
    }

    fun removeHistoryItem(h: HistoryItem) {
        prefsStore.removeHistoryItem(h.id, h.type)
    }

    fun refreshCacheSize() {
        viewModelScope.launch {
            val (cacheMb, subCount) = withContext(Dispatchers.IO) {
                prefsStore.getCacheSizeMb() to prefsStore.getSavedSubSyncCount()
            }
            _settingsState.update {
                it.copy(cacheSizeMb = cacheMb, savedSubSyncCount = subCount)
            }
        }
    }

    fun clearAllCache() {
        viewModelScope.launch {
            val (cacheMb, subCount) = withContext(Dispatchers.IO) {
                services.clearAllRuntimeCaches()
                prefsStore.getCacheSizeMb() to prefsStore.getSavedSubSyncCount()
            }
            _settingsState.update { it.copy(cacheSizeMb = cacheMb, savedSubSyncCount = subCount) }
            showSettingsToast("Seluruh cache dibersihkan")
        }
    }

    fun clearHistoryOnly() {
        prefsStore.clearAllHistory()
        showSettingsToast("Riwayat tontonan & posisi resume dikosongkan")
    }

    fun clearSubSyncOffsets() {
        prefsStore.resetAllSubSyncs()
        refreshCacheSize()
        showSettingsToast("Seluruh offset sync subtitle tersimpan telah direset")
    }

    fun resetAllSettings() {
        prefsStore.resetAllPrefs()
        showSettingsToast("Pengaturan dikembalikan ke standar ENIGMA")
    }

    fun checkAppUpdate() {
        viewModelScope.launch {
            _settingsState.update { it.copy(isCheckingUpdate = true) }
            val info = services.updateChecker.checkForUpdates()
            _settingsState.update { it.copy(isCheckingUpdate = false, updateInfo = info) }
            showSettingsToast(info.message)
        }
    }

    private fun showSettingsToast(msg: String) {
        toastJob?.cancel()
        toastJob = viewModelScope.launch {
            _settingsState.update { it.copy(feedbackToast = msg) }
            delay(2800L)
            _settingsState.update { it.copy(feedbackToast = null) }
        }
    }

    override fun onCleared() {
        playerController.release()
        super.onCleared()
    }
}
