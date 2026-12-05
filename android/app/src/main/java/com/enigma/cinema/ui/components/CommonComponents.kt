package com.enigma.cinema.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.enigma.cinema.R
import com.enigma.cinema.core.model.MediaItem
import com.enigma.cinema.ui.MainNavTab
import com.enigma.cinema.ui.theme.EnigmaColors
import com.enigma.cinema.ui.theme.PlusJakartaSans
import kotlinx.coroutines.delay

@Composable
fun EnigmaDesktopNavHeader(
    activeTab: MainNavTab,
    onSelectTab: (MainNavTab) -> Unit,
    showTabStrip: Boolean = true,
    showSettingsIcon: Boolean = true,
    modifier: Modifier = Modifier
) {
    val navLinks = listOf(
        MainNavTab.HOME,
        MainNavTab.ANIME,
        MainNavTab.MOVIES,
        MainNavTab.DRAKOR,
        MainNavTab.SERIES,
        MainNavTab.FAVORITES,
        MainNavTab.HISTORY
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(EnigmaColors.Bg.copy(alpha = 0.96f))
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.clickable { onSelectTab(MainNavTab.HOME) }
            ) {
                Image(
                    painter = painterResource(id = R.drawable.enigma_logo),
                    contentDescription = "ENIGMA",
                    modifier = Modifier.size(26.dp),
                    contentScale = ContentScale.Fit
                )
                Text(
                    text = "ENIGMA",
                    color = EnigmaColors.Primary,
                    fontWeight = FontWeight.Black,
                    fontSize = 20.sp,
                    letterSpacing = 1.sp
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(
                    onClick = { onSelectTab(MainNavTab.SEARCH) },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = "Cari",
                        tint = if (activeTab == MainNavTab.SEARCH) EnigmaColors.Primary else Color.White,
                        modifier = Modifier.size(21.dp)
                    )
                }
                if (showSettingsIcon) {
                    IconButton(
                        onClick = { onSelectTab(MainNavTab.SETTINGS) },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Pengaturan",
                            tint = if (activeTab == MainNavTab.SETTINGS) EnigmaColors.Primary else EnigmaColors.TextSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        if (showTabStrip) {
            // Scrollable category tabs for wide/landscape screens
            val navRowState = rememberLazyListState()
            LaunchedEffect(activeTab) {
                val idx = navLinks.indexOf(activeTab)
                if (idx >= 0) runCatching { navRowState.animateScrollToItem(idx) }
            }
            LazyRow(
                state = navRowState,
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(navLinks, key = { it.name }) { tab ->
                    val isAct = activeTab == tab
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .clickable { onSelectTab(tab) }
                            .padding(top = 2.dp)
                    ) {
                        Text(
                            text = tab.label,
                            fontSize = 13.sp,
                            fontWeight = if (isAct) FontWeight.Bold else FontWeight.Medium,
                            color = if (isAct) Color.White else EnigmaColors.TextSecondary,
                            modifier = Modifier.padding(bottom = 7.dp)
                        )
                        Box(
                            modifier = Modifier
                                .width(if (isAct) 26.dp else 0.dp)
                                .height(2.5.dp)
                                .background(if (isAct) EnigmaColors.Primary else Color.Transparent)
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = EnigmaColors.BorderSubtle, thickness = 1.dp)
    }
}

@Composable
fun EnigmaTopBar(
    title: String? = null,
    onSearchClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Image(
                painter = painterResource(id = R.drawable.enigma_logo),
                contentDescription = "ENIGMA",
                modifier = Modifier.height(26.dp),
                contentScale = ContentScale.FillHeight
            )
            if (!title.isNullOrBlank()) {
                Text(
                    text = "• $title",
                    style = MaterialTheme.typography.titleMedium,
                    color = EnigmaColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (onSearchClick != null) {
            IconButton(
                onClick = onSearchClick,
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.08f))
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = "Cari",
                    tint = EnigmaColors.TextPrimary
                )
            }
        }
    }
}

@Composable
fun CategoryPillStrip(
    selected: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(options, key = { it.first }) { (key, label) ->
            val isSelected = selected == key
            val bg by animateColorAsState(
                targetValue = if (isSelected) EnigmaColors.Primary else EnigmaColors.BgCard,
                label = "cat_bg"
            )
            val borderCol = if (isSelected) EnigmaColors.Primary else EnigmaColors.BorderSubtle
            Surface(
                color = bg,
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, borderCol),
                modifier = Modifier.clip(RoundedCornerShape(20.dp)).clickable { onSelect(key) }
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isSelected) Color.White else EnigmaColors.TextSecondary,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
        }
    }
}

@Composable
fun HeroBillboardPager(
    items: List<MediaItem>,
    isFavorite: (MediaItem) -> Boolean,
    onPlay: (MediaItem) -> Unit,
    onDetails: (MediaItem) -> Unit,
    onToggleFavorite: (MediaItem) -> Unit,
    modifier: Modifier = Modifier
) {
    if (items.isEmpty()) return
    val pagerState = rememberPagerState(pageCount = { items.size })

    LaunchedEffect(items.size) {
        while (items.size > 1) {
            delay(6800L)
            val next = (pagerState.currentPage + 1) % items.size
            pagerState.animateScrollToPage(next)
        }
    }

    Box(modifier = modifier.fillMaxWidth()) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .fillMaxWidth()
                .height(380.dp)
        ) { page ->
            val item = items[page]
            val fav = isFavorite(item)
            val heroImg = item.backdrop.ifBlank { item.poster }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable { onDetails(item) }
            ) {
                AsyncImage(
                    model = heroImg,
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                // ENIGMA Desktop dual scrim: left vignette + bottom fade into #141414
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.horizontalGradient(
                                0.0f to EnigmaColors.Bg.copy(alpha = 0.94f),
                                0.42f to EnigmaColors.Bg.copy(alpha = 0.56f),
                                0.85f to Color.Transparent
                            )
                        )
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to EnigmaColors.Bg.copy(alpha = 0.25f),
                                0.40f to Color.Transparent,
                                0.72f to EnigmaColors.Bg.copy(alpha = 0.78f),
                                1.0f to EnigmaColors.Bg
                            )
                        )
                )

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 30.dp)
                ) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.headlineLarge.copy(
                            fontWeight = FontWeight.ExtraBold,
                            shadow = Shadow(
                                color = Color.Black.copy(alpha = 0.8f),
                                offset = Offset(0f, 3f),
                                blurRadius = 12f
                            )
                        ),
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(Modifier.height(8.dp))

                    // Exact ENIGMA Hero Specs Row: ★ Rating, Year, Genres
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (item.rating.isNotBlank()) {
                            Text(
                                text = "★ ${item.rating}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = EnigmaColors.Gold
                            )
                        }
                        if (item.year.isNotBlank()) {
                            Text(
                                text = item.year,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFFE5E5E5)
                            )
                        }
                        val genresText = item.genres.take(2).joinToString(" • ").ifBlank {
                            formatMediaTypeLabel(item.type)
                        }
                        Text(
                            text = genresText,
                            fontSize = 12.sp,
                            color = EnigmaColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }

                    if (item.synopsis.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = item.synopsis,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFE5E5E5),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(Modifier.height(14.dp))

                    // Exact ENIGMA Desktop Buttons: White `Putar` + Charcoal `Selengkapnya` + Quick `+`
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = { onPlay(item) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.White,
                                contentColor = Color.Black
                            ),
                            shape = RoundedCornerShape(4.dp),
                            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.Black, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Putar",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = Color.Black
                            )
                        }

                        Button(
                            onClick = { onDetails(item) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF6D6D6E).copy(alpha = 0.72f),
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(4.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Rounded.Info, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Selengkapnya",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = Color.White
                            )
                        }

                        IconButton(
                            onClick = { onToggleFavorite(item) },
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.55f))
                                .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                        ) {
                            Icon(
                                imageVector = if (fav) Icons.Rounded.Check else Icons.Rounded.Add,
                                contentDescription = "Daftar Saya",
                                tint = if (fav) EnigmaColors.SuccessGreen else Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }

        if (items.size > 1) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                repeat(items.size) { i ->
                    val active = i == pagerState.currentPage
                    Box(
                        modifier = Modifier
                            .height(3.dp)
                            .width(if (active) 36.dp else 20.dp)
                            .background(if (active) Color.White else Color.White.copy(alpha = 0.32f))
                    )
                }
            }
        }
    }
}

@Composable
fun SectionHeaderRow(
    title: String,
    badge: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = EnigmaColors.TextPrimary,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (!badge.isNullOrBlank()) {
                Surface(
                    color = EnigmaColors.Primary.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(4.dp),
                    border = BorderStroke(1.dp, EnigmaColors.Primary.copy(alpha = 0.4f))
                ) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = EnigmaColors.PrimaryHover,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onAction)
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = EnigmaColors.TextSecondary,
                    softWrap = false,
                    maxLines = 1
                )
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = EnigmaColors.TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
fun MediaPosterCard(
    item: MediaItem,
    isFavorite: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 120.dp,
    progressPercent: Int? = null,
    subtitleOverride: String? = null,
    episodeTag: String? = null,
    showTypeBadge: Boolean = true
) {
    Column(
        modifier = modifier
            .width(width)
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(4.dp))
                .background(EnigmaColors.BgCard)
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(4.dp))
        ) {
            AsyncImage(
                model = item.poster.ifBlank { item.backdrop },
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )

            // Exact ENIGMA `.card-fav-btn` top-left bookmark toggle
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.72f))
                    .border(
                        width = 1.dp,
                        color = if (isFavorite) EnigmaColors.SuccessGreen.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.35f),
                        shape = CircleShape
                    )
                    .clickable(onClick = onToggleFavorite)
            ) {
                Icon(
                    imageVector = if (isFavorite) Icons.Rounded.Check else Icons.Rounded.Add,
                    contentDescription = if (isFavorite) "Di Daftar Saya" else "Tambah ke Daftar Saya",
                    tint = if (isFavorite) EnigmaColors.SuccessGreen else Color.White,
                    modifier = Modifier.size(15.dp)
                )
            }

            // Exact ENIGMA `.card-type-tag` top-right
            if (showTypeBadge) {
                Surface(
                    color = Color.Black.copy(alpha = 0.76f),
                    shape = RoundedCornerShape(3.dp),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                ) {
                    Text(
                        text = formatMediaTypeLabel(item.type).uppercase(),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            // Exact ENIGMA `.card-rating-tag` bottom-left (above progress bar if shown)
            if (item.rating.isNotBlank()) {
                Surface(
                    color = Color.Black.copy(alpha = 0.76f),
                    shape = RoundedCornerShape(3.dp),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 6.dp, bottom = if (progressPercent != null && progressPercent > 0) 8.dp else 6.dp)
                ) {
                    Text(
                        text = "★ ${item.rating}",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = EnigmaColors.Gold,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                    )
                }
            }

            // Exact ENIGMA `.netflix-progress-bar` at bottom of poster
            if (progressPercent != null && progressPercent > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(4.dp)
                        .background(Color(0xFF333333))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth((progressPercent.coerceIn(8, 100)) / 100f)
                            .height(4.dp)
                            .background(EnigmaColors.Primary)
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        Text(
            text = item.title,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 16.sp,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        if (subtitleOverride != null) {
            Text(
                text = subtitleOverride,
                style = MaterialTheme.typography.labelMedium,
                color = EnigmaColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        } else {
            val yearText = item.year.ifBlank { formatMediaTypeLabel(item.type) }
            Text(
                text = buildAnnotatedString {
                    append(yearText)
                    if (!episodeTag.isNullOrBlank()) {
                        append(" • ")
                        withStyle(SpanStyle(color = EnigmaColors.Primary, fontWeight = FontWeight.Bold)) {
                            append(episodeTag)
                        }
                    }
                },
                style = MaterialTheme.typography.labelMedium,
                color = EnigmaColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun HorizontalMediaRail(
    items: List<MediaItem>,
    favorites: List<MediaItem>,
    onItemClick: (MediaItem) -> Unit,
    onToggleFavorite: (MediaItem) -> Unit
) {
    val favKeys = favorites.map { "${it.type}_${it.id}" }.toSet()
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        itemsIndexed(items, key = { idx, it -> "${idx}_${it.type}_${it.id}" }) { _, item ->
            val isFav = favKeys.contains("${item.type}_${item.id}")
            MediaPosterCard(
                item = item,
                isFavorite = isFav,
                onClick = { onItemClick(item) },
                onToggleFavorite = { onToggleFavorite(item) }
            )
        }
    }
}

@Composable
fun Top10MediaRail(
    items: List<MediaItem>,
    favorites: List<MediaItem>,
    onItemClick: (MediaItem) -> Unit,
    onToggleFavorite: (MediaItem) -> Unit
) {
    val favKeys = favorites.map { "${it.type}_${it.id}" }.toSet()
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        itemsIndexed(items.take(10), key = { idx, it -> "top10_${idx}_${it.type}_${it.id}" }) { idx, item ->
            Box(
                modifier = Modifier.width(152.dp)
            ) {
                val rankStr = "${idx + 1}"
                val rankStyleBase = TextStyle(
                    fontFamily = PlusJakartaSans,
                    fontWeight = FontWeight.Black,
                    fontSize = 86.sp,
                    letterSpacing = (-4).sp
                )
                // Outlined #242424 + #8E8E8E stroke matching ENIGMA Desktop `.top10-giant-rank`
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(bottom = 20.dp)
                ) {
                    Text(
                        text = rankStr,
                        style = rankStyleBase.copy(
                            color = Color(0xFF8E8E8E),
                            drawStyle = Stroke(width = 5f)
                        )
                    )
                    Text(
                        text = rankStr,
                        style = rankStyleBase.copy(color = Color(0xFF1E1E1E))
                    )
                }

                MediaPosterCard(
                    item = item,
                    width = 108.dp,
                    isFavorite = favKeys.contains("${item.type}_${item.id}"),
                    onClick = { onItemClick(item) },
                    onToggleFavorite = { onToggleFavorite(item) },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = 0.dp)
                )
            }
        }
    }
}

@Composable
fun ShimmerLoadingRow(cardCount: Int = 5) {
    val inf = rememberInfiniteTransition(label = "shimmer")
    val alpha by inf.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.75f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse),
        label = "shimmer_alpha"
    )
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(cardCount) {
            Column(modifier = Modifier.width(122.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(EnigmaColors.BgCardHover.copy(alpha = alpha))
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.85f)
                        .height(12.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(EnigmaColors.BgCardHover.copy(alpha = alpha))
                )
            }
        }
    }
}

fun formatMediaTypeLabel(type: String): String = when (type) {
    "anime" -> "Anime"
    "movie" -> "Film"
    "drakor" -> "Drakor"
    "drachin" -> "Drachin"
    else -> "Series"
}
