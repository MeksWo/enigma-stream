package com.enigma.cinema.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.ui.SearchUiState
import com.enigma.cinema.ui.components.HorizontalMediaRail
import com.enigma.cinema.ui.components.SectionHeaderRow
import com.enigma.cinema.ui.theme.EnigmaColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    state: SearchUiState,
    favorites: List<MediaItem>,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: (String) -> Unit = onQueryChange,
    onOpenDetails: (MediaItem) -> Unit,
    onToggleFavorite: (MediaItem) -> Unit
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val quickSuggestions = listOf(
        "Solo Leveling",
        "One Piece",
        "Attack on Titan",
        "Weak Hero",
        "Interstellar",
        "Breaking Bad",
        "Dune",
        "Demon Slayer"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(EnigmaColors.Bg)
    ) {
        Text(
            text = "Cari Anime, Film & Serial...",
            style = MaterialTheme.typography.titleLarge,
            color = Color.White,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        )

        OutlinedTextField(
            value = state.query,
            onValueChange = onQueryChange,
            singleLine = true,
            placeholder = {
                Text(
                    "Cari anime, film bioskop, drama Korea, serial...",
                    color = EnigmaColors.TextMuted,
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            leadingIcon = {
                Icon(Icons.Rounded.Search, contentDescription = null, tint = EnigmaColors.TextSecondary)
            },
            trailingIcon = {
                if (state.query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(Icons.Rounded.Clear, contentDescription = "Hapus", tint = EnigmaColors.TextSecondary)
                    }
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                onSearchSubmit(state.query)
                keyboard?.hide()
            }),
            shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = EnigmaColors.BgCard,
                unfocusedContainerColor = EnigmaColors.BgCard,
                focusedBorderColor = EnigmaColors.Primary,
                unfocusedBorderColor = EnigmaColors.BorderSubtle,
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                cursorColor = EnigmaColors.Primary
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
        )

        if (state.query.trim().length < 2) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Text(
                    "Pencarian Populer",
                    style = MaterialTheme.typography.titleMedium,
                    color = EnigmaColors.TextSecondary
                )
                Spacer(Modifier.height(10.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    quickSuggestions.forEach { term ->
                        Surface(
                            color = EnigmaColors.BgCard,
                            shape = RoundedCornerShape(18.dp),
                            border = BorderStroke(1.dp, EnigmaColors.BorderSubtle),
                            modifier = Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .clickable { onSearchSubmit(term) }
                        ) {
                            Text(
                                text = term,
                                style = MaterialTheme.typography.labelLarge,
                                color = EnigmaColors.TextPrimary,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }
            return@Column
        }

        if (state.isSearching) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(
                        color = EnigmaColors.Primary,
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.5.dp
                    )
                    Text("Mencari di AniList & TMDB...", color = EnigmaColors.TextSecondary)
                }
            }
            return@Column
        }

        val res = state.results
        if (res.anime.isEmpty() && res.movies.isEmpty() && res.series.isEmpty() && res.drakor.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "Tidak ditemukan hasil untuk \"${state.query}\"",
                    style = MaterialTheme.typography.bodyLarge,
                    color = EnigmaColors.TextSecondary
                )
            }
            return@Column
        }

        val cleanQ = remember(state.query) {
            state.query.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
        }
        fun bucketScore(items: List<MediaItem>): Double {
            val top = items.firstOrNull() ?: return -1.0
            val tNorm = top.title.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
            val rating = top.rating.toDoubleOrNull() ?: 0.0
            val match = when {
                cleanQ.isBlank() -> 0.0
                tNorm == cleanQ -> 120.0
                tNorm.startsWith(cleanQ) -> 80.0
                tNorm.contains(cleanQ) -> 50.0
                else -> 15.0
            }
            return match + rating * 3.0
        }

        val allBuckets = remember(res, cleanQ) {
            listOf(
                Triple("anime", "Anime", res.anime),
                Triple("movie", "Film Bioskop", res.movies),
                Triple("drakor", "Drama Korea & Asia", res.drakor),
                Triple("tv", "Serial TV Barat", res.series)
            ).filter { it.third.isNotEmpty() }
                .sortedByDescending { bucketScore(it.third) }
        }

        var selectedFilter by remember(state.query) { mutableStateOf("all") }
        val visibleBuckets = remember(allBuckets, selectedFilter) {
            if (selectedFilter == "all") allBuckets else allBuckets.filter { it.first == selectedFilter }
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                val totalAll = res.anime.size + res.movies.size + res.drakor.size + res.series.size
                val isAct = selectedFilter == "all"
                Surface(
                    color = if (isAct) EnigmaColors.Primary else EnigmaColors.BgCard,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, if (isAct) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
                    modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable { selectedFilter = "all" }
                ) {
                    Text(
                        "Semua ($totalAll)",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isAct) Color.White else EnigmaColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
            items(allBuckets, key = { it.first }) { (key, label, items) ->
                val isAct = selectedFilter == key
                Surface(
                    color = if (isAct) EnigmaColors.Primary else EnigmaColors.BgCard,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, if (isAct) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
                    modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable { selectedFilter = key }
                ) {
                    Text(
                        "$label (${items.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isAct) Color.White else EnigmaColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            items(visibleBuckets.size, key = { idx -> visibleBuckets[idx].first }) { idx ->
                val (_, label, items) = visibleBuckets[idx]
                SectionHeaderRow(title = "$label (${items.size})")
                HorizontalMediaRail(items, favorites, onOpenDetails, onToggleFavorite)
            }
        }
    }
}
