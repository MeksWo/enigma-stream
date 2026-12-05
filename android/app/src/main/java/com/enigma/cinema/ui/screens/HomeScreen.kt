package com.enigma.cinema.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.enigma.cinema.core.model.HistoryItem
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.ui.HomeUiState
import com.enigma.cinema.ui.components.CategoryPillStrip
import com.enigma.cinema.ui.components.EnigmaTopBar
import com.enigma.cinema.ui.components.HeroBillboardPager
import com.enigma.cinema.ui.components.HorizontalMediaRail
import com.enigma.cinema.ui.components.MediaPosterCard
import com.enigma.cinema.ui.components.SectionHeaderRow
import com.enigma.cinema.ui.components.ShimmerLoadingRow
import com.enigma.cinema.ui.components.Top10MediaRail
import com.enigma.cinema.ui.theme.EnigmaColors

@Composable
fun HomeScreen(
    state: HomeUiState,
    favorites: List<MediaItem>,
    history: List<HistoryItem>,
    onCategoryChange: (String) -> Unit,
    onTrendingFilterChange: (String) -> Unit,
    onOpenDetails: (MediaItem) -> Unit,
    onPlayItem: (MediaItem) -> Unit,
    onPlayHistory: (HistoryItem) -> Unit,
    onToggleFavorite: (MediaItem) -> Unit,
    onExploreCategory: (String) -> Unit,
    onOpenSearch: () -> Unit,
    onClearHistory: () -> Unit,
    onRetry: () -> Unit
) {
    val homeCategories = listOf(
        "all" to "Semua",
        "anime" to "Anime",
        "movie" to "Film Bioskop",
        "drakor" to "Drama Korea",
        "tv" to "Series Barat"
    )
    val favKeys = favorites.map { "${it.type}_${it.id}" }.toSet()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(EnigmaColors.Bg),
        contentPadding = PaddingValues(bottom = 28.dp)
    ) {
        if (state.isLoading && state.heroItems.isEmpty()) {
            item {
                Column(modifier = Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                            .padding(horizontal = 16.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(EnigmaColors.BgCard)
                    )
                    ShimmerLoadingRow()
                    ShimmerLoadingRow()
                }
            }
            return@LazyColumn
        }

        if ((!state.error.isNullOrBlank() || (!state.isLoading && state.animeList.isEmpty() && state.movieList.isEmpty())) && state.heroItems.isEmpty()) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(state.error ?: "Katalog belum berhasil dimuat.", style = MaterialTheme.typography.bodyLarge, color = EnigmaColors.TextSecondary)
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = onRetry,
                        colors = ButtonDefaults.buttonColors(containerColor = EnigmaColors.Primary)
                    ) {
                        Text("Muat Ulang Katalog", color = Color.White)
                    }
                }
            }
            return@LazyColumn
        }

        val heroForCat = when (state.categoryFilter) {
            "anime" -> state.animeList.filter { it.backdrop.isNotBlank() }.ifEmpty { state.animeList }.take(5)
            "movie" -> state.movieList.filter { it.backdrop.isNotBlank() }.ifEmpty { state.movieList }.take(5)
            "drakor" -> state.drakorList.filter { it.backdrop.isNotBlank() }.ifEmpty { state.drakorList }.take(5)
            "tv" -> state.seriesList.filter { it.backdrop.isNotBlank() }.ifEmpty { state.seriesList }.take(5)
            else -> state.heroItems
        }

        if (heroForCat.isNotEmpty()) {
            item {
                HeroBillboardPager(
                    items = heroForCat,
                    isFavorite = { favKeys.contains("${it.type}_${it.id}") },
                    onPlay = onPlayItem,
                    onDetails = onOpenDetails,
                    onToggleFavorite = onToggleFavorite
                )
                Spacer(Modifier.height(14.dp))
            }
        }

        // Continue Watching rail — exact Desktop title & red `Ep X` subline
        val filteredHistory = if (state.categoryFilter == "all") history else history.filter {
            it.type == state.categoryFilter || (state.categoryFilter == "tv" && it.type == "series")
        }
        if (filteredHistory.isNotEmpty()) {
            item {
                SectionHeaderRow(
                    title = "Lanjutkan Menonton",
                    actionLabel = "Hapus Riwayat",
                    onAction = onClearHistory
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filteredHistory.size, key = { idx ->
                        val h = filteredHistory[idx]
                        "${idx}_hist_${h.type}_${h.id}"
                    }) { idx ->
                        val h = filteredHistory[idx]
                        val item = h.toMediaItem()
                        val epTag = if (h.type != "movie" && h.episode != null) "Ep ${h.episode}" else null
                        MediaPosterCard(
                            item = item,
                            isFavorite = favKeys.contains("${h.type}_${h.id}"),
                            progressPercent = h.progress,
                            episodeTag = epTag,
                            onClick = { onPlayHistory(h) },
                            onToggleFavorite = { onToggleFavorite(item) }
                        )
                    }
                }
                Spacer(Modifier.height(18.dp))
            }
        }

        if (state.categoryFilter == "all") {
            // Trending + Filter toggle — exact Desktop title & pills
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Sedang Tren Sekarang",
                        style = MaterialTheme.typography.titleLarge,
                        color = EnigmaColors.TextPrimary,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("all" to "Semua", "movie" to "Film", "tv" to "Series").forEach { (k, lbl) ->
                            val act = state.trendingFilter == k
                            Surface(
                                color = if (act) EnigmaColors.Primary else EnigmaColors.BgCard,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, if (act) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { onTrendingFilterChange(k) }
                            ) {
                                Text(
                                    text = lbl,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (act) Color.White else EnigmaColors.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }
                }
                val trendItems = when (state.trendingFilter) {
                    "movie" -> state.trendingMovies
                    "tv" -> state.trendingTv
                    else -> state.trendingAll
                }
                HorizontalMediaRail(
                    items = trendItems,
                    favorites = favorites,
                    onItemClick = onOpenDetails,
                    onToggleFavorite = onToggleFavorite
                )
                Spacer(Modifier.height(18.dp))
            }

            if (state.top10List.isNotEmpty()) {
                item {
                    SectionHeaderRow(title = "Top 10 Hari Ini di Indonesia")
                    Top10MediaRail(
                        items = state.top10List,
                        favorites = favorites,
                        onItemClick = onOpenDetails,
                        onToggleFavorite = onToggleFavorite
                    )
                    Spacer(Modifier.height(18.dp))
                }
            }

            if (state.animeList.isNotEmpty()) {
                item {
                    SectionHeaderRow(
                        title = "Anime Pilihan & Rilis Baru",
                        actionLabel = "Jelajahi Semua",
                        onAction = { onExploreCategory("anime") }
                    )
                    HorizontalMediaRail(state.animeList, favorites, onOpenDetails, onToggleFavorite)
                    Spacer(Modifier.height(18.dp))
                }
            }

            if (state.movieList.isNotEmpty()) {
                item {
                    SectionHeaderRow(
                        title = "Film Bioskop Terpopuler",
                        actionLabel = "Jelajahi Semua",
                        onAction = { onExploreCategory("movie") }
                    )
                    HorizontalMediaRail(state.movieList, favorites, onOpenDetails, onToggleFavorite)
                    Spacer(Modifier.height(18.dp))
                }
            }

            if (state.drakorList.isNotEmpty()) {
                item {
                    SectionHeaderRow(
                        title = "Drama Korea & Asia Terhangat",
                        actionLabel = "Jelajahi Semua",
                        onAction = { onExploreCategory("drakor") }
                    )
                    HorizontalMediaRail(state.drakorList, favorites, onOpenDetails, onToggleFavorite)
                    Spacer(Modifier.height(18.dp))
                }
            }

            if (state.seriesList.isNotEmpty()) {
                item {
                    SectionHeaderRow(
                        title = "Series Barat Terpopuler",
                        actionLabel = "Jelajahi Semua",
                        onAction = { onExploreCategory("series") }
                    )
                    HorizontalMediaRail(state.seriesList, favorites, onOpenDetails, onToggleFavorite)
                    Spacer(Modifier.height(18.dp))
                }
            }

            if (favorites.isNotEmpty()) {
                item {
                    SectionHeaderRow(title = "Daftar Saya")
                    HorizontalMediaRail(favorites, favorites, onOpenDetails, onToggleFavorite)
                }
            }
        } else {
            val activeList = when (state.categoryFilter) {
                "anime" -> state.animeList
                "movie" -> state.movieList
                "drakor" -> state.drakorList
                else -> state.seriesList
            }
            val title = when (state.categoryFilter) {
                "anime" -> "Rekomendasi Anime"
                "movie" -> "Film Bioskop Terbaru & Populer"
                "drakor" -> "Drama Korea Pilihan"
                else -> "Serial TV Barat"
            }
            item {
                SectionHeaderRow(
                    title = title,
                    actionLabel = "Buka Filter Lengkap",
                    onAction = {
                        val exploreKey = if (state.categoryFilter == "tv") "series" else state.categoryFilter
                        onExploreCategory(exploreKey)
                    }
                )
                HorizontalMediaRail(activeList.take(12), favorites, onOpenDetails, onToggleFavorite)
                Spacer(Modifier.height(14.dp))
            }
            if (activeList.size > 12) {
                item {
                    SectionHeaderRow(title = "Lebih Banyak")
                    HorizontalMediaRail(activeList.drop(12), favorites, onOpenDetails, onToggleFavorite)
                }
            }
        }
    }
}
