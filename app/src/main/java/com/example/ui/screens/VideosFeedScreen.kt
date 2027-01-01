package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.model.Formatters
import com.example.data.model.ScanProgress
import com.example.data.model.VideoSortOption
import com.example.ui.components.VideoCard
import com.example.ui.theme.TrendRose
import com.example.ui.viewmodel.FeedUiState
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideosFeedScreen(
    state: FeedUiState,
    isPolling: Boolean,
    isManualRefreshing: Boolean,
    scanProgress: ScanProgress,
    actionMessage: String?,
    totalChannels: Int,
    initializedChannels: Int,
    lastPollError: String,
    lastPollErrorCount: Int,
    onSortChange: (VideoSortOption) -> Unit,
    onSearchChange: (String) -> Unit,
    onApplyFilter: (country: String?, minSubs: Long?, maxSubs: Long?) -> Unit,
    onResetFilter: () -> Unit,
    onToggleDeadVideos: () -> Unit,
    onGoToUpload: () -> Unit,
    onPollNow: () -> Unit,
    onCancelScan: () -> Unit,
    onClearActionMessage: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showFilterSheet by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    // Always jump to top when sort order or filter changes so new #1 results are unmistakable
    LaunchedEffect(
        state.sortOption,
        state.filter.country,
        state.filter.minSubs,
        state.filter.maxSubs,
        state.filter.showDeadVideos
    ) {
        if (state.videos.isNotEmpty()) {
            listState.scrollToItem(0)
        }
    }

    val hasActiveFilter = !state.filter.country.isNullOrBlank() ||
        state.filter.minSubs != null ||
        state.filter.maxSubs != null

    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 760.dp)
    ) {
        // Header row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.feed_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = stringResource(R.string.feed_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(
                onClick = onPollNow,
                enabled = !isManualRefreshing,
                modifier = Modifier.testTag("feed_poll_button")
            ) {
                if (isManualRefreshing) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp),
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.empty_feed_poll_cta),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
            IconButton(
                onClick = { showFilterSheet = true },
                modifier = Modifier.testTag("feed_filter_button")
            ) {
                Icon(
                    imageVector = Icons.Default.FilterList,
                    contentDescription = stringResource(R.string.filter_button),
                    tint = if (hasActiveFilter) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                )
            }
        }

        // Local title search
        OutlinedTextField(
            value = state.filter.query,
            onValueChange = onSearchChange,
            placeholder = { Text(stringResource(R.string.feed_search_hint)) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (state.filter.query.isNotEmpty()) {
                    IconButton(onClick = { onSearchChange("") }) {
                        Icon(Icons.Default.Close, contentDescription = "مسح البحث")
                    }
                }
            },
            singleLine = true,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .testTag("feed_search_input")
        )

        Spacer(modifier = Modifier.height(10.dp))

        // Sort chips + dead toggle
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            item {
                FilterChip(
                    selected = state.sortOption == VideoSortOption.HOT_NEW,
                    onClick = { onSortChange(VideoSortOption.HOT_NEW) },
                    label = { Text(stringResource(R.string.sort_hot_new)) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("sort_hot_new_chip")
                )
            }
            item {
                FilterChip(
                    selected = state.sortOption == VideoSortOption.TRENDING,
                    onClick = { onSortChange(VideoSortOption.TRENDING) },
                    label = { Text(stringResource(R.string.sort_trending)) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("sort_trending_chip")
                )
            }
            item {
                FilterChip(
                    selected = state.sortOption == VideoSortOption.NEWEST,
                    onClick = { onSortChange(VideoSortOption.NEWEST) },
                    label = { Text(stringResource(R.string.sort_newest)) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("sort_newest_chip")
                )
            }
            item {
                FilterChip(
                    selected = state.sortOption == VideoSortOption.FEWEST_SUBS,
                    onClick = { onSortChange(VideoSortOption.FEWEST_SUBS) },
                    label = { Text(stringResource(R.string.sort_fewest_subs)) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("sort_fewest_subs_chip")
                )
            }
            item {
                FilterChip(
                    selected = state.sortOption == VideoSortOption.HIGHEST_VIEWS,
                    onClick = { onSortChange(VideoSortOption.HIGHEST_VIEWS) },
                    label = { Text(stringResource(R.string.sort_highest_views)) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("sort_highest_views_chip")
                )
            }
            if (state.deadHiddenCount > 0) {
                item {
                    FilterChip(
                        selected = state.filter.showDeadVideos,
                        onClick = onToggleDeadVideos,
                        leadingIcon = {
                            Icon(
                                imageVector = if (state.filter.showDeadVideos) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        label = {
                            Text(
                                if (state.filter.showDeadVideos) {
                                    stringResource(R.string.dead_videos_hide, state.deadHiddenCount)
                                } else {
                                    stringResource(R.string.dead_videos_show, state.deadHiddenCount)
                                }
                            )
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("toggle_dead_videos_chip")
                    )
                }
            }
        }

        // Active sort + count summary strip so switching Trending vs Newest is unmistakable
        if (state.videos.isNotEmpty()) {
            val activeSortLabel = stringResource(
                when (state.sortOption) {
                    VideoSortOption.HOT_NEW -> R.string.sort_hot_new
                    VideoSortOption.TRENDING -> R.string.sort_trending
                    VideoSortOption.NEWEST -> R.string.sort_newest
                    VideoSortOption.FEWEST_SUBS -> R.string.sort_fewest_subs
                    VideoSortOption.HIGHEST_VIEWS -> R.string.sort_highest_views
                }
            )
            Text(
                text = stringResource(R.string.feed_sort_summary, state.videos.size, activeSortLabel),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }

        if (!actionMessage.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = actionMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onClearActionMessage) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "إغلاق",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                }
            }
        }

        if (scanProgress.isScanning || isPolling || (totalChannels > 0 && initializedChannels < totalChannels)) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (scanProgress.isScanning && scanProgress.totalChannels > 0) {
                        val elapsedText = Formatters.formatDurationMs(scanProgress.elapsedMs)
                        val etaText = scanProgress.estimatedRemainingMs?.let { Formatters.formatDurationMs(it) } ?: "--:--"
                        val rpsText = String.format(Locale.US, "%.1f", scanProgress.requestsPerSecond)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.feed_scan_live_header,
                                        Formatters.formatCount(scanProgress.checkedChannels),
                                        Formatters.formatCount(scanProgress.totalChannels),
                                        Formatters.formatCount(scanProgress.newVideosFound)
                                    ),
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    text = stringResource(
                                        R.string.feed_scan_live_timing,
                                        elapsedText,
                                        etaText,
                                        rpsText,
                                        scanProgress.notModifiedCount
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.88f)
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = onCancelScan,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("cancel_scan_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(stringResource(R.string.feed_scan_cancel_button))
                            }
                        }

                        LinearProgressIndicator(
                            progress = {
                                (scanProgress.checkedChannels.toFloat() / scanProgress.totalChannels.toFloat())
                                    .coerceIn(0f, 1f)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.feed_live_scan_progress,
                                    Formatters.formatCount(initializedChannels),
                                    Formatters.formatCount(totalChannels)
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            if (isPolling || isManualRefreshing) {
                                Spacer(modifier = Modifier.width(8.dp))
                                OutlinedButton(
                                    onClick = onCancelScan,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("cancel_scan_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.feed_scan_cancel_button))
                                }
                            }
                        }
                        if (totalChannels > 0) {
                            LinearProgressIndicator(
                                progress = {
                                    (initializedChannels.toFloat() / totalChannels.toFloat()).coerceIn(0f, 1f)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                            )
                        }
                    }
                }
            }
        }

        if (lastPollErrorCount > 0 && lastPollError.isNotBlank()) {
            Surface(
                color = TrendRose.copy(alpha = 0.14f),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Text(
                    text = stringResource(R.string.feed_rss_error_banner, lastPollErrorCount, lastPollError),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }

        if (!state.isApiKeyConfigured) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.stats_no_key_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
        } else {
            Spacer(modifier = Modifier.height(6.dp))
        }

        if (state.videos.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.widthIn(max = 420.dp)
                ) {
                    Image(
                        painter = painterResource(R.drawable.hero_radar_banner_1798459821682),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(150.dp)
                            .clip(MaterialTheme.shapes.large)
                    )
                    val isScanningChannels = totalChannels > 0 && (isPolling || initializedChannels < totalChannels)
                    Text(
                        text = stringResource(
                            if (isScanningChannels) R.string.empty_feed_scanning_title else R.string.empty_feed_title
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = if (isScanningChannels) {
                            stringResource(
                                R.string.empty_feed_scanning_body,
                                Formatters.formatCount(initializedChannels),
                                Formatters.formatCount(totalChannels)
                            )
                        } else {
                            stringResource(R.string.empty_feed_body)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        Button(
                            onClick = onGoToUpload,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("empty_upload_cta")
                        ) {
                            Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.empty_feed_upload_cta))
                        }
                        OutlinedButton(
                            onClick = onPollNow,
                            enabled = !isManualRefreshing,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("empty_poll_cta")
                        ) {
                            Text(
                                stringResource(
                                    if (isManualRefreshing) R.string.status_polling_busy else R.string.empty_feed_poll_cta
                                )
                            )
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(state.videos, key = { _, item -> item.entity.videoId }) { index, item ->
                    VideoCard(
                        item = item,
                        nowMs = state.nowMs,
                        rank = if (state.sortOption != VideoSortOption.NEWEST) index + 1 else null,
                        onOpenVideo = { videoId ->
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("https://www.youtube.com/watch?v=$videoId")
                            )
                            context.startActivity(intent)
                        }
                    )
                }
            }
        }
    }

    if (showFilterSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        var selectedCountry by remember { mutableStateOf(state.filter.country) }
        var minSubsText by remember { mutableStateOf(state.filter.minSubs?.toString().orEmpty()) }
        var maxSubsText by remember { mutableStateOf(state.filter.maxSubs?.toString().orEmpty()) }

        ModalBottomSheet(
            onDismissRequest = { showFilterSheet = false },
            sheetState = sheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.filter_title),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    )
                    TextButton(
                        onClick = {
                            selectedCountry = null
                            minSubsText = ""
                            maxSubsText = ""
                            onResetFilter()
                            showFilterSheet = false
                        },
                        modifier = Modifier.testTag("filter_reset_button")
                    ) {
                        Text(stringResource(R.string.filter_reset))
                    }
                }

                Text(
                    text = stringResource(R.string.filter_country_label),
                    style = MaterialTheme.typography.titleSmall
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        FilterChip(
                            selected = selectedCountry == null,
                            onClick = { selectedCountry = null },
                            label = { Text(stringResource(R.string.filter_country_all)) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                    items(state.countries) { code ->
                        FilterChip(
                            selected = selectedCountry == code,
                            onClick = { selectedCountry = code },
                            label = { Text(code) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.filter_subs_label),
                    style = MaterialTheme.typography.titleSmall
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = minSubsText,
                        onValueChange = { minSubsText = it.filter(Char::isDigit) },
                        label = { Text(stringResource(R.string.filter_subs_min)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("filter_min_subs_input")
                    )
                    OutlinedTextField(
                        value = maxSubsText,
                        onValueChange = { maxSubsText = it.filter(Char::isDigit) },
                        label = { Text(stringResource(R.string.filter_subs_max)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("filter_max_subs_input")
                    )
                }

                Button(
                    onClick = {
                        onApplyFilter(
                            selectedCountry,
                            minSubsText.toLongOrNull(),
                            maxSubsText.toLongOrNull()
                        )
                        showFilterSheet = false
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("filter_apply_button")
                ) {
                    Text(stringResource(R.string.filter_apply))
                }
            }
        }
    }
}
