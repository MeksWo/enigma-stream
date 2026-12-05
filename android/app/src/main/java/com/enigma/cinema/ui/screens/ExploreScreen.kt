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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.core.model.AnimeScheduleItem
import com.enigma.cinema.core.model.ScheduleDayInfo
import com.enigma.cinema.ui.ExploreUiState
import com.enigma.cinema.ui.components.HorizontalMediaRail
import com.enigma.cinema.ui.components.MediaPosterCard
import com.enigma.cinema.ui.components.SectionHeaderRow
import com.enigma.cinema.ui.theme.EnigmaColors

@Composable
fun ExploreScreen(
    state: ExploreUiState,
    favorites: List<MediaItem>,
    featuredNewItems: List<MediaItem> = emptyList(),
    featuredPopularItems: List<MediaItem> = emptyList(),
    onCategoryChange: (String) -> Unit,
    onGenreChange: (String) -> Unit,
    onSortChange: (String) -> Unit,
    onScheduleDayChange: (Int) -> Unit = {},
    onLoadMore: () -> Unit,
    onOpenDetails: (MediaItem) -> Unit,
    onToggleFavorite: (MediaItem) -> Unit,
    onRetry: () -> Unit = {}
) {
    val favKeys = favorites.map { "${it.type}_${it.id}" }.toSet()
    val gridCols = (LocalConfiguration.current.screenWidthDp / 128).coerceIn(2, 6)
    val catTitle = when (state.category) {
        "anime" -> "Koleksi Anime Lengkap"
        "movie" -> "Film Bioskop Blockbuster"
        "drachin" -> "Drama China Populer"
        "drakor" -> "Drama Korea & Asia"
        else -> "Series Barat Populer"
    }
    val catDesc = when (state.category) {
        "anime" -> "Koleksi anime pilihan HD, episode terbaru, dan rilis musiman Sub Indo."
        "movie" -> "Film layar lebar box office, aksi, thriller, hingga pemenang penghargaan."
        "drachin" -> "Drama China terpopuler & terbaru dengan audio asli + sinkronisasi subtitle otomatis."
        "drakor" -> "Drama Korea & Asia terhangat dengan audio asli + sinkronisasi subtitle otomatis."
        else -> "Serial TV Barat terpopuler lintas platform dalam kualitas HD & multi-server."
    }
    val (newRowTitle, popRowTitle) = when (state.category) {
        "anime" -> "Anime Rilis Baru & Sedang Tayang (Ongoing / Simulcast)" to "Anime Pilihan Terpopuler Sepanjang Masa"
        "movie" -> "Film Bioskop Rilis Baru (Digital HD)" to "Film Bioskop Blockbuster Terpopuler"
        "drachin" -> "Drama China Rilis Baru & On-Going" to "Drama China Terpopuler & Hits"
        "drakor" -> "Drama Korea Rilis Baru & On-Going" to "Drama Korea Terpopuler & Hits"
        else -> "Series Barat Rilis Baru & Update Musim" to "Series Barat Terpopuler & Trending"
    }
    val sortTabs = listOf(
        "popularity.desc" to "Paling Populer",
        "release_date.desc" to "Rilis Baru",
        "vote_average.desc" to "Rating Tertinggi"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(EnigmaColors.Bg)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            Text(catTitle, style = MaterialTheme.typography.headlineSmall, color = Color.White)
            Spacer(Modifier.height(2.dp))
            Text(catDesc, style = MaterialTheme.typography.bodySmall, color = EnigmaColors.TextSecondary)
        }

        // Genre chips
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                GenreFilterChip(
                    label = "Semua Genre",
                    selected = state.genre.isBlank(),
                    onClick = { onGenreChange("") }
                )
            }
            items(state.genreOptions.filter { it.slug.isNotBlank() }, key = { it.slug }) { g ->
                GenreFilterChip(
                    label = g.name,
                    selected = state.genre == g.slug,
                    onClick = { onGenreChange(if (state.genre == g.slug) "" else g.slug) }
                )
            }
        }

        // Sort + regional sub-category row
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            if (state.category == "drakor" || state.category == "drachin" || state.category == "series") {
                val isDrachin = state.category == "drachin"
                item(key = "drachin_toggle") {
                    GenreFilterChip(
                        label = "Drama China",
                        selected = isDrachin,
                        onClick = { onCategoryChange(if (isDrachin) "drakor" else "drachin") }
                    )
                }
            }
            items(sortTabs, key = { it.first }) { (key, label) ->
                val act = state.sort == key
                Surface(
                    color = if (act) Color.White else EnigmaColors.BgCard,
                    shape = RoundedCornerShape(4.dp),
                    border = BorderStroke(1.dp, if (act) Color.White else EnigmaColors.BorderSubtle),
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .clickable { onSortChange(key) }
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (act) Color.Black else EnigmaColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        if (state.isLoading && state.items.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = EnigmaColors.Primary)
            }
        } else if (!state.isLoading && state.items.isEmpty() && state.animeSchedule.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = state.error ?: "Tayangan tidak ditemukan atau gagal dimuat.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = EnigmaColors.TextSecondary
                )
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onRetry,
                    colors = ButtonDefaults.buttonColors(containerColor = EnigmaColors.Primary)
                ) {
                    Text("Muat Ulang", color = Color.White)
                }
            }
        } else {
            val showCuratedRails = state.genre.isBlank() && state.sort == "popularity.desc"
            val rowNew = if (showCuratedRails) featuredNewItems.ifEmpty { state.items.take(12) } else emptyList()
            val rowPop = if (showCuratedRails) featuredPopularItems.ifEmpty { state.items.take(12) } else emptyList()
            val gridRows = state.items.chunked(gridCols)

            LazyColumn(
                contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                if ((state.category == "anime" || state.category == "drakor") && (state.animeSchedule.isNotEmpty() || state.scheduleDays.isNotEmpty() || state.isScheduleLoading)) {
                    item(key = "schedule_section") {
                        AnimeScheduleRail(
                            title = if (state.category == "drakor") "Jadwal Tayang Drakor (On-Air Calendar)" else "Jadwal Tayang Anime (Live Simulcast)",
                            subtitle = if (state.category == "drakor") "Episode baru Drama Korea tvN, JTBC, SBS, Disney+ & Netflix (WIB)" else "Episode baru anime Crunchyroll & AniSchedule (WIB)",
                            emptyMessage = if (state.category == "drakor") "Tidak ada jadwal drama Korea pada hari ini" else "Tidak ada jadwal anime pada hari ini",
                            schedule = state.animeSchedule,
                            days = state.scheduleDays,
                            currentOffset = state.scheduleOffset,
                            isLoading = state.isScheduleLoading,
                            onDayChange = onScheduleDayChange,
                            onItemClick = onOpenDetails,
                            onToggleFavorite = onToggleFavorite,
                            favorites = favorites
                        )
                        Spacer(Modifier.height(14.dp))
                    }
                }
                if (rowNew.isNotEmpty()) {
                    item {
                        SectionHeaderRow(title = newRowTitle)
                        HorizontalMediaRail(rowNew, favorites, onOpenDetails, onToggleFavorite)
                        Spacer(Modifier.height(14.dp))
                    }
                }
                if (rowPop.isNotEmpty()) {
                    item {
                        SectionHeaderRow(title = popRowTitle)
                        HorizontalMediaRail(rowPop, favorites, onOpenDetails, onToggleFavorite)
                        Spacer(Modifier.height(14.dp))
                    }
                }
                item {
                    SectionHeaderRow(title = catTitle, badge = "Koleksi Lengkap")
                }
                if (state.items.isEmpty() && !state.isLoading) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = state.error ?: "Tayangan tidak ditemukan.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = EnigmaColors.TextSecondary
                            )
                            Spacer(Modifier.height(10.dp))
                            Button(
                                onClick = onRetry,
                                colors = ButtonDefaults.buttonColors(containerColor = EnigmaColors.Primary)
                            ) {
                                Text("Muat Ulang", color = Color.White)
                            }
                        }
                    }
                }

                itemsIndexed(gridRows, key = { rowIdx, row ->
                    "row_${rowIdx}_" + row.joinToString("_") { "${it.type}_${it.id}" }
                }) { rowIdx, rowItems ->
                    if (rowIdx >= gridRows.size - 2 && state.hasMore && !state.isAppending) {
                        LaunchedEffect(state.items.size) {
                            onLoadMore()
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        rowItems.forEach { item ->
                            Box(modifier = Modifier.weight(1f)) {
                                MediaPosterCard(
                                    item = item,
                                    width = 120.dp,
                                    isFavorite = favKeys.contains("${item.type}_${item.id}"),
                                    onClick = { onOpenDetails(item) },
                                    onToggleFavorite = { onToggleFavorite(item) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        repeat(gridCols - rowItems.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }

                if (state.isAppending) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(
                                color = EnigmaColors.Primary,
                                modifier = Modifier.size(28.dp),
                                strokeWidth = 2.5.dp
                            )
                        }
                    }
                } else if (state.hasMore && state.items.isNotEmpty()) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            OutlinedButton(
                                onClick = onLoadMore,
                                shape = RoundedCornerShape(4.dp),
                                border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = EnigmaColors.BgCard,
                                    contentColor = Color.White
                                )
                            ) {
                                Text("Muat Lebih Banyak", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GenreFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        color = if (selected) EnigmaColors.Gold.copy(alpha = 0.2f) else EnigmaColors.BgCard,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, if (selected) EnigmaColors.Gold else EnigmaColors.BorderSubtle),
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) EnigmaColors.Gold else EnigmaColors.TextSecondary,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun AnimeScheduleRail(
    schedule: List<AnimeScheduleItem>,
    days: List<ScheduleDayInfo>,
    currentOffset: Int,
    isLoading: Boolean,
    onDayChange: (Int) -> Unit,
    onItemClick: (MediaItem) -> Unit,
    onToggleFavorite: (MediaItem) -> Unit,
    favorites: List<MediaItem>,
    title: String = "Jadwal Tayang Anime (Live Simulcast)",
    subtitle: String = "Episode baru anime Crunchyroll & AniSchedule (WIB)",
    emptyMessage: String = "Tidak ada jadwal anime pada hari ini",
    modifier: Modifier = Modifier
) {
    val favKeys = remember(favorites) { favorites.map { "${it.type}_${it.id}" }.toSet() }

    Column(modifier = modifier.fillMaxWidth()) {
        // Section Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(Color(0xFFFF2A2A))
                    )
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White
                    )
                }
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = EnigmaColors.TextSecondary
                )
            }
        }

        // Days Selector Chips
        if (days.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(days, key = { it.offset }) { d ->
                    val act = d.offset == currentOffset
                    Surface(
                        color = if (act) EnigmaColors.Primary else EnigmaColors.BgCard,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, if (act) EnigmaColors.Primary else if (d.isToday) Color(0xFFFF4D4D) else EnigmaColors.BorderSubtle),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onDayChange(d.offset) }
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = d.dayName,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (act) Color.White else if (d.isToday) Color(0xFFFF6B6B) else Color.White
                            )
                            Text(
                                text = d.dateFormatted,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (act) Color.White.copy(alpha = 0.85f) else EnigmaColors.TextSecondary
                            )
                        }
                    }
                }
            }
        }

        // Airing Cards
        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = EnigmaColors.Primary, modifier = Modifier.size(28.dp))
            }
        } else if (schedule.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 18.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    emptyMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = EnigmaColors.TextSecondary
                )
            }
        } else {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(schedule, key = { idx, it -> "${idx}_${it.media.id}_${it.episode}" }) { _, s ->
                    val schedStatus = if (s.isStreamReady) "Sudah Tayang" else if (s.isAired) "Proses Rilis" else s.statusLabel
                    MediaPosterCard(
                        item = s.media,
                        isFavorite = favKeys.contains("${s.media.type}_${s.media.id}"),
                        onClick = { onItemClick(s.media) },
                        onToggleFavorite = { onToggleFavorite(s.media) },
                        episodeTag = "EP ${s.episode}",
                        subtitleOverride = "${s.airingTimeWib} • $schedStatus",
                        width = 128.dp
                    )
                }
            }
        }
    }
}
