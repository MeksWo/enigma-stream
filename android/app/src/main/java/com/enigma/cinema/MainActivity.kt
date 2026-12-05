package com.enigma.cinema

import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import com.enigma.cinema.ui.EnigmaViewModel
import com.enigma.cinema.ui.MainNavTab
import com.enigma.cinema.ui.components.EnigmaDesktopNavHeader
import com.enigma.cinema.ui.screens.DetailScreen
import com.enigma.cinema.ui.screens.ExploreScreen
import com.enigma.cinema.ui.screens.HomeScreen
import com.enigma.cinema.ui.screens.LibraryScreen
import com.enigma.cinema.ui.screens.PlayerScreen
import com.enigma.cinema.ui.screens.SearchScreen
import com.enigma.cinema.ui.screens.SettingsScreen
import com.enigma.cinema.ui.theme.EnigmaColors
import com.enigma.cinema.ui.theme.EnigmaTheme

class MainActivity : ComponentActivity() {

    private val viewModel: EnigmaViewModel by viewModels()
    private var isInPipMode by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        if (!EnigmaApp.isBrokenApi28Emu()) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            )
        }
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        setContent {
            EnigmaTheme {
                EnigmaRootScreen(
                    viewModel = viewModel,
                    isInPipMode = isInPipMode,
                    onEnterPip = { enterPipIfPossible() },
                    onSyncPipParams = { updatePipParams() }
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) {
            viewModel.playerController.pausePlayback()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val pState = viewModel.playerController.state.value
        if (pState.isOpen && pState.isPlaying) {
            enterPipIfPossible()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipMode = isInPictureInPictureMode
    }

    private fun buildPipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val st = viewModel.playerController.state.value
        val rawW = if (st.videoWidth > 0) st.videoWidth else 16
        val rawH = if (st.videoHeight > 0) st.videoHeight else 9
        val divisor = gcd(rawW, rawH).coerceAtLeast(1)
        val simpW = (rawW / divisor).coerceAtLeast(1)
        val simpH = (rawH / divisor).coerceAtLeast(1)
        val ratio = simpW.toFloat() / simpH.toFloat()
        val aspect = if (ratio in (100f / 239f)..(239f / 100f)) {
            Rational(simpW, simpH)
        } else {
            val clamped = ratio.coerceIn(100f / 239f, 239f / 100f)
            Rational((clamped * 1000f).roundToInt(), 1000)
        }
        val builder = PictureInPictureParams.Builder().setAspectRatio(aspect)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder
                .setAutoEnterEnabled(st.isOpen && st.isPlaying)
                .setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            buildPipParams()?.let { params ->
                runCatching { setPictureInPictureParams(params) }
            }
        }
    }

    private fun enterPipIfPossible() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            buildPipParams()?.let { params ->
                runCatching { enterPictureInPictureMode(params) }
            }
        }
    }

    private fun gcd(a: Int, b: Int): Int {
        var x = kotlin.math.abs(a)
        var y = kotlin.math.abs(b)
        while (y != 0) {
            val t = x % y
            x = y
            y = t
        }
        return if (x == 0) 1 else x
    }
}

@Composable
private fun EnigmaRootScreen(
    viewModel: EnigmaViewModel,
    isInPipMode: Boolean,
    onEnterPip: () -> Unit,
    onSyncPipParams: () -> Unit
) {
    val currentTab by viewModel.currentTab.collectAsStateWithLifecycle()
    val homeState by viewModel.homeState.collectAsStateWithLifecycle()
    val exploreState by viewModel.exploreState.collectAsStateWithLifecycle()
    val searchState by viewModel.searchState.collectAsStateWithLifecycle()
    val detailState by viewModel.detailState.collectAsStateWithLifecycle()
    val settingsState by viewModel.settingsState.collectAsStateWithLifecycle()
    val playerState by viewModel.playerController.state.collectAsStateWithLifecycle()
    val prefs by viewModel.prefs.collectAsStateWithLifecycle()
    val favorites by viewModel.favorites.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()

    var isPlayerLocked by remember(playerState.mediaItem?.id, playerState.mediaItem?.type) {
        mutableStateOf(false)
    }
    LaunchedEffect(playerState.isOpen) {
        if (!playerState.isOpen) isPlayerLocked = false
    }
    LaunchedEffect(playerState.isOpen, playerState.isPlaying, playerState.videoWidth, playerState.videoHeight) {
        onSyncPipParams()
    }

    if (playerState.isOpen) {
        BackHandler(enabled = !isInPipMode) {
            if (!isPlayerLocked) {
                viewModel.playerController.closePlayer()
            }
        }
        PlayerScreen(
            controller = viewModel.playerController,
            state = playerState,
            prefs = prefs,
            isInPipMode = isInPipMode,
            isLocked = isPlayerLocked,
            onLockChange = { isPlayerLocked = it },
            onUpdatePrefs = { viewModel.prefsStore.updatePrefs(it) },
            onEnterPip = onEnterPip,
            onClose = { viewModel.playerController.closePlayer() }
        )
        return
    }

    if (detailState.isOpen) {
        BackHandler {
            viewModel.closeDetails()
        }
        DetailScreen(
            state = detailState,
            favorites = favorites,
            history = history,
            onClose = { viewModel.closeDetails() },
            onSelectSeason = { viewModel.selectDetailSeason(it) },
            onSelectBatch = { viewModel.selectDetailBatch(it) },
            onToggleFavorite = { viewModel.toggleFavorite(it) },
            onPlay = { item, s, e, det -> viewModel.playFromItem(item, s, e, det) },
            onOpenSimilar = { viewModel.openDetails(it) }
        )
        return
    }

    if (currentTab != MainNavTab.HOME) {
        BackHandler {
            viewModel.selectTab(MainNavTab.HOME)
        }
    }

    val bottomTabs = listOf(
        MainNavTab.HOME to ("Beranda" to Icons.Rounded.Home),
        MainNavTab.ANIME to ("Anime" to Icons.Rounded.LiveTv),
        MainNavTab.MOVIES to ("Bioskop" to Icons.Rounded.Movie),
        MainNavTab.FAVORITES to ("Daftar Saya" to Icons.Rounded.Bookmark),
        MainNavTab.SETTINGS to ("Pengaturan" to Icons.Rounded.Settings)
    )

    val config = androidx.compose.ui.platform.LocalConfiguration.current
    val isWideScreen = config.screenWidthDp >= 700
    val showTopCatStrip = isWideScreen || currentTab in setOf(
        MainNavTab.HOME,
        MainNavTab.ANIME,
        MainNavTab.MOVIES,
        MainNavTab.DRAKOR,
        MainNavTab.SERIES
    )

    Scaffold(
        containerColor = EnigmaColors.Bg,
        topBar = {
            EnigmaDesktopNavHeader(
                activeTab = currentTab,
                onSelectTab = { viewModel.selectTab(it) },
                showTabStrip = showTopCatStrip,
                showSettingsIcon = isWideScreen
            )
        },
        bottomBar = {
            if (!isWideScreen) {
                androidx.compose.foundation.layout.Column(
                    modifier = Modifier.background(EnigmaColors.BgAlt)
                ) {
                    HorizontalDivider(color = EnigmaColors.BorderSubtle, thickness = 1.dp)
                    NavigationBar(
                        containerColor = EnigmaColors.BgAlt,
                        contentColor = Color.White,
                        tonalElevation = 0.dp
                    ) {
                        bottomTabs.forEach { (tab, pair) ->
                            val (shortLabel, icon) = pair
                            NavigationBarItem(
                                selected = currentTab == tab,
                                onClick = { viewModel.selectTab(tab) },
                                icon = { Icon(icon, contentDescription = shortLabel) },
                                label = {
                                    Text(
                                        text = shortLabel,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontSize = 11.sp
                                    )
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = EnigmaColors.Primary,
                                    selectedTextColor = Color.White,
                                    unselectedIconColor = EnigmaColors.TextSecondary,
                                    unselectedTextColor = EnigmaColors.TextSecondary,
                                    indicatorColor = EnigmaColors.Primary.copy(alpha = 0.14f)
                                )
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (currentTab) {
                MainNavTab.HOME -> HomeScreen(
                    state = homeState,
                    favorites = favorites,
                    history = history,
                    onCategoryChange = { viewModel.setHomeCategoryFilter(it) },
                    onTrendingFilterChange = { viewModel.setTrendingFilter(it) },
                    onOpenDetails = { viewModel.openDetails(it) },
                    onPlayItem = { viewModel.playFromItem(it) },
                    onPlayHistory = { viewModel.playHistoryItem(it) },
                    onToggleFavorite = { viewModel.toggleFavorite(it) },
                    onExploreCategory = { viewModel.openExploreForCategory(it) },
                    onOpenSearch = { viewModel.selectTab(MainNavTab.SEARCH) },
                    onClearHistory = { viewModel.clearHistoryOnly() },
                    onRetry = { viewModel.loadHomeCatalog() }
                )

                MainNavTab.ANIME,
                MainNavTab.MOVIES,
                MainNavTab.DRAKOR,
                MainNavTab.SERIES -> {
                    val catPool = when (exploreState.category) {
                        "anime" -> homeState.animeList
                        "movie" -> homeState.movieList
                        "drakor" -> homeState.drakorList
                        else -> homeState.seriesList
                    }
                    val catNew = exploreState.featuredNewItems.ifEmpty {
                        when (exploreState.category) {
                            "movie" -> homeState.trendingMovies
                            "series" -> homeState.trendingTv
                            else -> catPool.take(12)
                        }
                    }
                    val catPop = exploreState.featuredPopItems.ifEmpty { catPool }
                    ExploreScreen(
                        state = exploreState,
                        favorites = favorites,
                        featuredNewItems = catNew,
                        featuredPopularItems = catPop,
                        onCategoryChange = { viewModel.openExploreForCategory(it) },
                        onGenreChange = { viewModel.setExploreGenre(it) },
                        onSortChange = { viewModel.setExploreSort(it) },
                        onScheduleDayChange = { viewModel.switchAnimeScheduleDay(it) },
                        onLoadMore = { viewModel.loadExplore(reset = false) },
                        onOpenDetails = { viewModel.openDetails(it) },
                        onToggleFavorite = { viewModel.toggleFavorite(it) },
                        onRetry = { viewModel.loadExplore(reset = true) }
                    )
                }

                MainNavTab.SEARCH -> SearchScreen(
                    state = searchState,
                    favorites = favorites,
                    onQueryChange = { viewModel.updateSearchQuery(it) },
                    onSearchSubmit = { viewModel.submitSearchNow(it) },
                    onOpenDetails = { viewModel.openDetails(it) },
                    onToggleFavorite = { viewModel.toggleFavorite(it) }
                )

                MainNavTab.FAVORITES -> LibraryScreen(
                    initialSegment = 0,
                    favorites = favorites,
                    history = history,
                    onSegmentChange = { seg ->
                        viewModel.selectTab(if (seg == 0) MainNavTab.FAVORITES else MainNavTab.HISTORY)
                    },
                    onOpenDetails = { viewModel.openDetails(it) },
                    onPlayHistory = { viewModel.playHistoryItem(it) },
                    onRemoveHistory = { viewModel.removeHistoryItem(it) },
                    onToggleFavorite = { viewModel.toggleFavorite(it) },
                    onClearHistory = { viewModel.clearHistoryOnly() }
                )

                MainNavTab.HISTORY -> LibraryScreen(
                    initialSegment = 1,
                    favorites = favorites,
                    history = history,
                    onSegmentChange = { seg ->
                        viewModel.selectTab(if (seg == 0) MainNavTab.FAVORITES else MainNavTab.HISTORY)
                    },
                    onOpenDetails = { viewModel.openDetails(it) },
                    onPlayHistory = { viewModel.playHistoryItem(it) },
                    onRemoveHistory = { viewModel.removeHistoryItem(it) },
                    onToggleFavorite = { viewModel.toggleFavorite(it) },
                    onClearHistory = { viewModel.clearHistoryOnly() }
                )

                MainNavTab.SETTINGS -> SettingsScreen(
                    prefs = prefs,
                    settingsState = settingsState,
                    favorites = favorites,
                    history = history,
                    onUpdatePrefs = { viewModel.prefsStore.updatePrefs(it) },
                    onClearCache = { viewModel.clearAllCache() },
                    onClearHistory = { viewModel.clearHistoryOnly() },
                    onClearSubSyncs = { viewModel.clearSubSyncOffsets() },
                    onResetAll = { viewModel.resetAllSettings() },
                    onCheckUpdate = { viewModel.checkAppUpdate() }
                )
            }
        }
    }
}
