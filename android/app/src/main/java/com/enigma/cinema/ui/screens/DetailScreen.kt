package com.enigma.cinema.ui.screens

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.enigma.cinema.core.model.EpisodeItem
import com.enigma.cinema.core.model.HistoryItem
import com.enigma.cinema.core.model.MediaDetails
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.ui.DetailUiState
import com.enigma.cinema.ui.components.HorizontalMediaRail
import com.enigma.cinema.ui.components.SectionHeaderRow
import com.enigma.cinema.ui.components.formatMediaTypeLabel
import com.enigma.cinema.ui.theme.EnigmaColors
import kotlin.math.min

private const val EP_BATCH_SIZE = 40

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(
    state: DetailUiState,
    favorites: List<MediaItem>,
    history: List<HistoryItem>,
    onClose: () -> Unit,
    onSelectSeason: (Int) -> Unit,
    onSelectBatch: (Int) -> Unit,
    onToggleFavorite: (MediaItem) -> Unit,
    onPlay: (MediaItem, Int, Int, MediaDetails?) -> Unit,
    onOpenSimilar: (MediaItem) -> Unit
) {
    val ctx = LocalContext.current
    val src = state.sourceItem ?: return
    val det = state.details
    val displayTitle = det?.title?.ifBlank { src.title } ?: src.title
    val originalTitle = det?.originalTitle?.takeIf { it.isNotBlank() && it != displayTitle }.orEmpty()
    val backdrop = det?.backdrop?.ifBlank { det.poster }?.ifBlank { src.backdrop.ifBlank { src.poster } }
        ?: src.backdrop.ifBlank { src.poster }
    val synopsis = det?.synopsis?.ifBlank { src.synopsis } ?: src.synopsis
    val genres = det?.genres?.ifEmpty { src.genres } ?: src.genres
    val rating = det?.rating?.ifBlank { src.rating } ?: src.rating
    val year = det?.year?.ifBlank { src.year } ?: src.year
    val runtimeText = det?.runtime.orEmpty()
    val studiosText = det?.studios.orEmpty()
    val castList = det?.cast.orEmpty()
    val similarList = det?.similar.orEmpty()
    val isMovie = src.type == "movie"
    val histMatch = history.firstOrNull { it.id == src.id && it.type == src.type }
    val resumeSeason = if (isMovie) 1 else state.selectedSeason
    val hasMatchingSeasonResume = histMatch != null && (histMatch.season ?: 1) == state.selectedSeason
    val resumeEpisode = if (isMovie) 1 else if (hasMatchingSeasonResume) (histMatch?.episode ?: 1) else 1

    var expandSynopsis by remember(src.id) { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF181818)),
        contentPadding = PaddingValues(bottom = 36.dp)
    ) {
        // Exact ENIGMA Desktop `.modal-hero-banner`: full-bleed 16:9 backdrop + title & white Putar CTA + circle (+)
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(296.dp)
            ) {
                AsyncImage(
                    model = backdrop,
                    contentDescription = displayTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Black.copy(alpha = 0.62f),
                                0.45f to Color.Transparent,
                                0.85f to Color(0xFF181818).copy(alpha = 0.88f),
                                1.0f to Color(0xFF181818)
                            )
                        )
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .padding(14.dp)
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF141414).copy(alpha = 0.78f))
                        .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "Tutup", tint = Color.White, modifier = Modifier.size(20.dp))
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Text(
                        text = displayTitle,
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (originalTitle.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = originalTitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = EnigmaColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.height(12.dp))

                    // Exact ENIGMA `.modal-actions`: White `Putar` button + circular `+` + subtle IMDb
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val heroContext = androidx.compose.ui.platform.LocalContext.current
                        val releasedEps = if (!isMovie) det?.episodes.orEmpty().filter { it.released } else emptyList()
                        val targetResumeEp = if (isMovie || det == null || det.episodes.isEmpty()) {
                            resumeEpisode
                        } else {
                            releasedEps.firstOrNull { it.episodeNumber == resumeEpisode }?.episodeNumber
                                ?: releasedEps.lastOrNull()?.takeIf { hasMatchingSeasonResume && resumeEpisode > it.episodeNumber }?.episodeNumber
                                ?: releasedEps.firstOrNull()?.episodeNumber
                        }
                        val hasPlayableEp = isMovie || det == null || det.episodes.isEmpty() || targetResumeEp != null
                        Button(
                            onClick = {
                                if (hasPlayableEp) {
                                    onPlay(src, resumeSeason, targetResumeEp ?: resumeEpisode, det)
                                } else {
                                    Toast.makeText(
                                        heroContext,
                                        "Season $resumeSeason belum memiliki episode yang rilis resmi.",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (hasPlayableEp) Color.White else EnigmaColors.BgCard,
                                contentColor = if (hasPlayableEp) Color.Black else EnigmaColors.WarningAmber
                            ),
                            shape = RoundedCornerShape(4.dp),
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp)
                        ) {
                            Icon(
                                if (hasPlayableEp) Icons.Rounded.PlayArrow else Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = if (hasPlayableEp) Color.Black else EnigmaColors.WarningAmber,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            val effectiveEp = targetResumeEp ?: resumeEpisode
                            val playLbl = if (!hasPlayableEp) {
                                "Belum Rilis"
                            } else if (isMovie) {
                                if (histMatch != null && histMatch.progress > 0) "Lanjutkan (${histMatch.progress}%)" else "Putar"
                            } else {
                                if (hasMatchingSeasonResume && targetResumeEp == resumeEpisode) "Lanjutkan Ep $effectiveEp"
                                else if (resumeSeason > 1) "Putar S$resumeSeason Ep $effectiveEp"
                                else "Putar Ep $effectiveEp"
                            }
                            Text(
                                playLbl,
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = if (hasPlayableEp) Color.Black else EnigmaColors.WarningAmber
                            )
                        }

                        IconButton(
                            onClick = { onToggleFavorite(src) },
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF2A2A2A).copy(alpha = 0.72f))
                                .border(
                                    1.5.dp,
                                    if (state.isFavorite) EnigmaColors.SuccessGreen else Color.White.copy(alpha = 0.5f),
                                    CircleShape
                                )
                        ) {
                            Icon(
                                imageVector = if (state.isFavorite) Icons.Rounded.Check else Icons.Rounded.Add,
                                contentDescription = "Daftar Saya",
                                tint = if (state.isFavorite) EnigmaColors.SuccessGreen else Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        val imdb = det?.imdbId ?: src.imdbId
                        if (!imdb.isNullOrBlank()) {
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.imdb.com/title/$imdb/")))
                                    }
                                },
                                shape = RoundedCornerShape(4.dp),
                                border = BorderStroke(1.dp, EnigmaColors.Gold.copy(alpha = 0.5f)),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = Color.Black.copy(alpha = 0.45f),
                                    contentColor = EnigmaColors.Gold
                                ),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Text("IMDb", fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
                                Spacer(Modifier.width(3.dp))
                                Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(13.dp))
                            }
                        }
                    }
                }
            }
        }

        // Exact ENIGMA Specs Strip + Synopsis + Cast/Genre Meta
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val taglineText = det?.tagline.orEmpty()
                if (taglineText.isNotBlank()) {
                    Text(
                        text = "“$taglineText”",
                        style = MaterialTheme.typography.bodySmall,
                        color = EnigmaColors.TextSecondary
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (rating.isNotBlank()) {
                        Text("★ $rating", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = EnigmaColors.Gold)
                    }
                    if (year.isNotBlank()) {
                        Text(year, fontSize = 13.sp, color = Color(0xFFD1D5DB))
                    }
                    if (runtimeText.isNotBlank()) {
                        Text(runtimeText, fontSize = 13.sp, color = EnigmaColors.TextSecondary)
                    } else if (!isMovie && (src.episodesCount ?: 0) > 0) {
                        Text("${src.episodesCount} Episode", fontSize = 13.sp, color = EnigmaColors.TextSecondary)
                    }
                    Surface(
                        color = EnigmaColors.Primary.copy(alpha = 0.22f),
                        shape = RoundedCornerShape(2.dp),
                        border = BorderStroke(1.dp, EnigmaColors.Primary)
                    ) {
                        Text(
                            text = "HD",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFFFF4D4D),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                    Surface(color = Color.White.copy(alpha = 0.1f), shape = RoundedCornerShape(3.dp)) {
                        Text(
                            text = "Sub Indo",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFE5E5E5),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Surface(color = EnigmaColors.BgCardHover, shape = RoundedCornerShape(3.dp)) {
                        Text(
                            text = formatMediaTypeLabel(src.type),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    val ageText = det?.ageRating.orEmpty()
                    if (ageText.isNotBlank()) {
                        Surface(
                            color = Color.White.copy(alpha = 0.08f),
                            shape = RoundedCornerShape(3.dp),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f))
                        ) {
                            Text(
                                text = ageText,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    val fmtText = det?.format.orEmpty()
                    if (fmtText.isNotBlank() && !fmtText.equals(formatMediaTypeLabel(src.type), ignoreCase = true)) {
                        Surface(color = Color.White.copy(alpha = 0.08f), shape = RoundedCornerShape(3.dp)) {
                            Text(
                                text = fmtText,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = EnigmaColors.TextSecondary,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                // Exact ENIGMA Crimson `.modal-airing-countdown`
                if (state.airingCountdownLabel.isNotBlank()) {
                    Surface(
                        color = EnigmaColors.Primary.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, EnigmaColors.Primary.copy(alpha = 0.42f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(EnigmaColors.Primary)
                            )
                            Text(
                                text = state.airingCountdownLabel,
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White
                            )
                        }
                    }
                }

                if (synopsis.isNotBlank()) {
                    Text(
                        text = synopsis,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFD1D5DB),
                        maxLines = if (expandSynopsis) 25 else 5,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { expandSynopsis = !expandSynopsis }
                    )
                }

                if (castList.isNotEmpty() || genres.isNotEmpty() || studiosText.isNotBlank()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (castList.isNotEmpty()) {
                            Text(
                                text = buildAnnotatedString {
                                    withStyle(SpanStyle(color = EnigmaColors.TextMuted)) { append("Pemeran: ") }
                                    withStyle(SpanStyle(color = Color(0xFFE5E5E5))) {
                                        append(castList.take(5).joinToString(", ") { it.name })
                                    }
                                },
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                        }
                        if (genres.isNotEmpty()) {
                            Text(
                                text = buildAnnotatedString {
                                    withStyle(SpanStyle(color = EnigmaColors.TextMuted)) { append("Genre: ") }
                                    withStyle(SpanStyle(color = Color(0xFFE5E5E5))) {
                                        append(genres.joinToString(", "))
                                    }
                                },
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                        }
                        if (studiosText.isNotBlank()) {
                            Text(
                                text = buildAnnotatedString {
                                    withStyle(SpanStyle(color = EnigmaColors.TextMuted)) { append("Studio: ") }
                                    withStyle(SpanStyle(color = Color(0xFFE5E5E5))) { append(studiosText) }
                                },
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                        }
                    }
                }
            }
            HorizontalDivider(
                color = Color.White.copy(alpha = 0.08f),
                thickness = 1.dp,
                modifier = Modifier.padding(vertical = 8.dp)
            )
        }

        if (state.isLoading && det == null) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = EnigmaColors.Primary)
                }
            }
        }

        // Cast row
        if (castList.isNotEmpty()) {
            item {
                SectionHeaderRow(title = "Pemeran Utama")
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    itemsIndexed(castList, key = { idx, it -> "${idx}_${it.name}_${it.character}" }) { _, member ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.width(74.dp)
                        ) {
                            AsyncImage(
                                model = member.profileUrl,
                                contentDescription = member.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(58.dp)
                                    .clip(CircleShape)
                                    .background(EnigmaColors.BgCard)
                                    .border(1.dp, EnigmaColors.BorderSubtle, CircleShape)
                            )
                            Spacer(Modifier.height(5.dp))
                            Text(
                                text = member.name,
                                style = MaterialTheme.typography.labelMedium,
                                color = EnigmaColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (member.character.isNotBlank()) {
                                Text(
                                    text = member.character,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = EnigmaColors.TextMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
        }

        // Seasons & Batched Episodes
        if (!isMovie && det != null) {
            if (det.seasons.size > 1) {
                item {
                    SectionHeaderRow(title = "Season")
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(det.seasons, key = { it.seasonNumber }) { s ->
                            val act = s.seasonNumber == state.selectedSeason
                            Surface(
                                color = if (act) Color.White else EnigmaColors.BgCard,
                                shape = RoundedCornerShape(4.dp),
                                border = BorderStroke(1.dp, if (act) Color.White else EnigmaColors.BorderSubtle),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable { onSelectSeason(s.seasonNumber) }
                            ) {
                                Text(
                                    text = s.name.ifBlank { "Season ${s.seasonNumber}" },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (act) Color.Black else EnigmaColors.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }

            val eps = det.episodes
            if (eps.isNotEmpty()) {
                val batchCount = (eps.size + EP_BATCH_SIZE - 1) / EP_BATCH_SIZE
                val safeBatch = state.selectedBatchIndex.coerceIn(0, (batchCount - 1).coerceAtLeast(0))
                val startIdx = safeBatch * EP_BATCH_SIZE
                val endIdx = min(eps.size, startIdx + EP_BATCH_SIZE)
                val sliced = eps.subList(startIdx, endIdx)

                item {
                    SectionHeaderRow(title = "Episode (${eps.size})")
                    if (batchCount > 1) {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(batchCount) { b ->
                                val fromEp = eps[b * EP_BATCH_SIZE].episodeNumber
                                val toEp = eps[min(eps.size - 1, (b + 1) * EP_BATCH_SIZE - 1)].episodeNumber
                                val act = b == safeBatch
                                Surface(
                                    color = if (act) EnigmaColors.Primary else EnigmaColors.BgCard,
                                    shape = RoundedCornerShape(4.dp),
                                    border = BorderStroke(1.dp, if (act) EnigmaColors.Primary else EnigmaColors.BorderSubtle),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .clickable { onSelectBatch(b) }
                                ) {
                                    Text(
                                        text = "$fromEp–$toEp",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (act) Color.White else EnigmaColors.TextSecondary,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }

                itemsIndexed(sliced, key = { idx, it -> "ep_${det.currentSeason}_${it.episodeNumber}_$idx" }) { _, ep ->
                    EpisodeRowCard(
                        ep = ep,
                        fallbackBackdrop = backdrop,
                        onPlay = {
                            if (ep.released) {
                                onPlay(src, det.currentSeason, ep.episodeNumber, det)
                            }
                        }
                    )
                }
            }
        }

        // Similar Titles — exact Desktop title `Koleksi Serupa` & zero !!
        if (similarList.isNotEmpty()) {
            item {
                Spacer(Modifier.height(16.dp))
                SectionHeaderRow(title = "Koleksi Serupa")
                HorizontalMediaRail(
                    items = similarList,
                    favorites = favorites,
                    onItemClick = onOpenSimilar,
                    onToggleFavorite = onToggleFavorite
                )
            }
        }
        item {
            Spacer(Modifier.navigationBarsPadding().height(20.dp))
        }
    }
}

@Composable
private fun EpisodeRowCard(
    ep: EpisodeItem,
    fallbackBackdrop: String,
    onPlay: () -> Unit
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Surface(
        color = EnigmaColors.BgCard,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (ep.released) EnigmaColors.BorderSubtle else EnigmaColors.WarningAmber.copy(alpha = 0.28f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 5.dp)
            .alpha(if (ep.released) 1f else 0.58f)
            .clip(RoundedCornerShape(10.dp))
            .clickable {
                if (ep.released) {
                    onPlay()
                } else {
                    val msg = if (ep.airDate.isNotBlank()) {
                        "Episode ${ep.episodeNumber} belum rilis resmi (Jadwal: ${ep.airDate})"
                    } else {
                        "Episode ${ep.episodeNumber} belum dirilis resmi"
                    }
                    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                }
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(116.dp)
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(7.dp))
                    .background(EnigmaColors.BgCardHover)
            ) {
                AsyncImage(
                    model = ep.stillUrl.ifBlank { fallbackBackdrop },
                    contentDescription = ep.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = if (ep.released) 0.25f else 0.65f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (ep.released) Icons.Rounded.PlayArrow else Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(26.dp)
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Episode ${ep.episodeNumber}" + if (ep.name.isNotBlank() && ep.name != "Episode ${ep.episodeNumber}") " • ${ep.name}" else "",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (ep.released) Color.White else EnigmaColors.TextMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val metaParts = buildList {
                    if (ep.airDate.isNotBlank()) {
                        add(if (ep.released) ep.airDate else "Tayang ${ep.airDate}")
                    } else if (!ep.released) {
                        add("Segera Tayang")
                    }
                    if (ep.duration.isNotBlank()) add(ep.duration)
                    if (ep.rating.isNotBlank()) add("★ ${ep.rating}")
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!ep.released) {
                        Surface(
                            color = EnigmaColors.WarningAmber.copy(alpha = 0.16f),
                            shape = RoundedCornerShape(4.dp)
                        ) {
                            Text(
                                text = "BELUM RILIS",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = EnigmaColors.WarningAmber,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                    if (metaParts.isNotEmpty()) {
                        Text(
                            text = metaParts.joinToString(" • "),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (ep.released) EnigmaColors.TextMuted else EnigmaColors.WarningAmber,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (ep.overview.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = ep.overview,
                        style = MaterialTheme.typography.bodyMedium,
                        color = EnigmaColors.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
