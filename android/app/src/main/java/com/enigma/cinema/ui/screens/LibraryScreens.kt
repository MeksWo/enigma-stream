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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.enigma.cinema.core.model.HistoryItem
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.ui.components.MediaPosterCard
import com.enigma.cinema.ui.theme.EnigmaColors

@Composable
fun LibraryScreen(
    favorites: List<MediaItem>,
    history: List<HistoryItem>,
    onOpenDetails: (MediaItem) -> Unit,
    onPlayHistory: (HistoryItem) -> Unit,
    onToggleFavorite: (MediaItem) -> Unit,
    onClearHistory: () -> Unit,
    onRemoveHistory: (HistoryItem) -> Unit = {},
    initialSegment: Int = 0,
    onSegmentChange: (Int) -> Unit = {}
) {
    var selectedSegment by remember(initialSegment) { mutableIntStateOf(initialSegment) } // 0 = Daftar Saya, 1 = Riwayat
    val favKeys = favorites.map { "${it.type}_${it.id}" }.toSet()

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
            Text(
                text = if (selectedSegment == 0) "Daftar Saya" else "Riwayat Menonton",
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = if (selectedSegment == 0) "Koleksi anime, film, dan serial pilihanmu." else "Tayangan terakhir dan progres menit akhirmu.",
                style = MaterialTheme.typography.bodySmall,
                color = EnigmaColors.TextSecondary
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf(
                0 to "Daftar Saya (${favorites.size})",
                1 to "Riwayat (${history.size})"
            ).forEach { (idx, label) ->
                val act = selectedSegment == idx
                Surface(
                    color = if (act) Color.White else EnigmaColors.BgCard,
                    shape = RoundedCornerShape(4.dp),
                    border = BorderStroke(1.dp, if (act) Color.White else EnigmaColors.BorderSubtle),
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(4.dp))
                        .clickable {
                            selectedSegment = idx
                            onSegmentChange(idx)
                        }
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (act) Color.Black else EnigmaColors.TextSecondary,
                        modifier = Modifier.padding(vertical = 10.dp, horizontal = 12.dp)
                    )
                }
            }
        }

        if (selectedSegment == 0) {
            if (favorites.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(28.dp)) {
                        Icon(
                            Icons.Rounded.BookmarkBorder,
                            contentDescription = null,
                            tint = EnigmaColors.TextMuted,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "Daftar Saya Masih Kosong",
                            style = MaterialTheme.typography.titleMedium,
                            color = EnigmaColors.TextPrimary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Tekan tombol + di poster atau detail film untuk menyimpannya di sini.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = EnigmaColors.TextMuted
                        )
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(112.dp),
                    contentPadding = PaddingValues(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    itemsIndexed(favorites, key = { i, it -> "${i}_fav_${it.type}_${it.id}" }) { _, item ->
                        MediaPosterCard(
                            item = item,
                            width = 120.dp,
                            isFavorite = true,
                            onClick = { onOpenDetails(item) },
                            onToggleFavorite = { onToggleFavorite(item) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        } else {
            if (history.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(28.dp)) {
                        Icon(
                            Icons.Rounded.History,
                            contentDescription = null,
                            tint = EnigmaColors.TextMuted,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "Belum Ada Riwayat Menonton",
                            style = MaterialTheme.typography.titleMedium,
                            color = EnigmaColors.TextPrimary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Tontonan terakhir dan posisi menit terakhir akan muncul otomatis di sini.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = EnigmaColors.TextMuted
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    OutlinedButton(
                        onClick = onClearHistory,
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, Color(0xFFFF6B6B).copy(alpha = 0.4f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF6B6B)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Kosongkan Riwayat", style = MaterialTheme.typography.labelMedium)
                    }
                }

                LazyVerticalGrid(
                    columns = GridCells.Adaptive(112.dp),
                    contentPadding = PaddingValues(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    itemsIndexed(history, key = { i, it -> "${i}_hist_grid_${it.type}_${it.id}" }) { _, h ->
                        val item = h.toMediaItem()
                        val epTag = if (h.type != "movie" && h.episode != null) "Ep ${h.episode}" else null
                        Column(modifier = Modifier.fillMaxWidth()) {
                            MediaPosterCard(
                                item = item,
                                width = 120.dp,
                                isFavorite = favKeys.contains("${h.type}_${h.id}"),
                                progressPercent = h.progress,
                                episodeTag = epTag,
                                onClick = { onPlayHistory(h) },
                                onToggleFavorite = { onToggleFavorite(item) },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Detail",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = EnigmaColors.TextSecondary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable { onOpenDetails(item) }
                                        .padding(horizontal = 4.dp, vertical = 2.dp)
                                )
                                Text(
                                    text = "Hapus",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFFF8A8A),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable { onRemoveHistory(h) }
                                        .padding(horizontal = 4.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
