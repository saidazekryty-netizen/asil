package com.example.ui.screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PauseCircleOutline
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.ChannelEntity
import com.example.data.model.Formatters
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.TrendAmber
import com.example.ui.theme.TrendEmerald
import com.example.ui.viewmodel.ChannelsUiState

@Composable
fun ChannelsScreen(
    state: ChannelsUiState,
    onSearchChange: (String) -> Unit,
    onLoadMore: () -> Unit,
    onTogglePause: (ChannelEntity) -> Unit,
    onDeleteChannel: (String) -> Unit,
    onExport: (Uri, Boolean, (Result<Int>) -> Unit) -> Unit,
    isRestoring: Boolean = false,
    onRestoreBundled: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var pendingDelete by remember { mutableStateOf<ChannelEntity?>(null) }

    val exportJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            onExport(uri, true) { result ->
                val msg = result.fold(
                    onSuccess = { context.getString(R.string.export_success, Formatters.formatCount(it)) },
                    onFailure = { context.getString(R.string.export_failed, it.message ?: "") }
                )
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    val exportCsvLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri != null) {
            onExport(uri, false) { result ->
                val msg = result.fold(
                    onSuccess = { context.getString(R.string.export_success, Formatters.formatCount(it)) },
                    onFailure = { context.getString(R.string.export_failed, it.message ?: "") }
                )
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 760.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.channels_title),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = stringResource(
                            R.string.channels_total_format,
                            Formatters.formatCount(state.totalCount)
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = stringResource(
                            R.string.channels_active_paused_format,
                            Formatters.formatCount(state.activeCount),
                            Formatters.formatCount(state.pausedCount)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = { exportJsonLauncher.launch("youtube-channels-export.json") },
                    enabled = state.totalCount > 0,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("export_json_button")
                ) {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.channels_export_json))
                }
                OutlinedButton(
                    onClick = { exportCsvLauncher.launch("youtube-channels-export.csv") },
                    enabled = state.totalCount > 0,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("export_csv_button")
                ) {
                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.channels_export_csv))
                }
            }
        }

        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onSearchChange,
            placeholder = { Text(stringResource(R.string.channels_search_hint)) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (state.searchQuery.isNotEmpty()) {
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
                .testTag("channels_search_input")
        )

        Spacer(modifier = Modifier.height(10.dp))

        if (state.items.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(
                            if (isRestoring) R.string.channels_restoring_title else R.string.channels_empty_title
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    if (isRestoring) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = 260.dp)
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.channels_empty_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (state.searchQuery.isBlank() && state.totalCount == 0) {
                            OutlinedButton(
                                onClick = onRestoreBundled,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("channels_restore_bundled_button")
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.restore_bundled_channels_button))
                            }
                        }
                    }
                }
            }
        } else {
            val remaining = (state.matchingCount - state.items.size).coerceAtLeast(0)
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(state.items, key = { it.channelId }) { channel ->
                    ChannelRowCard(
                        channel = channel,
                        onTogglePause = { onTogglePause(channel) },
                        onDelete = { pendingDelete = channel }
                    )
                }
                if (remaining > 0) {
                    item {
                        OutlinedButton(
                            onClick = onLoadMore,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .padding(vertical = 8.dp)
                                .testTag("channels_load_more_button")
                        ) {
                            Text(stringResource(R.string.channels_load_more, remaining))
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.channel_delete_confirm_title)) },
            text = { Text(stringResource(R.string.channel_delete_confirm_body, target.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteChannel(target.channelId)
                        pendingDelete = null
                    },
                    modifier = Modifier.testTag("confirm_delete_channel_button")
                ) {
                    Text(
                        stringResource(R.string.confirm_delete),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun ChannelRowCard(
    channel: ChannelEntity,
    onTogglePause: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("channel_card_${channel.channelId}"),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = channel.name,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (channel.isPaused) {
                        Surface(
                            color = TrendAmber.copy(alpha = 0.2f),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.channel_paused_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = TrendAmber,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Text(
                    text = channel.channelId,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    channel.subs?.let {
                        Text(
                            text = stringResource(R.string.subs_format, Formatters.formatCompact(it)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    channel.country?.takeIf { it.isNotBlank() }?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                    Text(
                        text = stringResource(
                            if (channel.isInitialized) R.string.channel_baseline_ready else R.string.channel_baseline_pending
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (channel.isInitialized) TrendEmerald else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            IconButton(
                onClick = onTogglePause,
                modifier = Modifier.testTag("pause_channel_${channel.channelId}")
            ) {
                Icon(
                    imageVector = if (channel.isPaused) Icons.Default.PlayCircleOutline else Icons.Default.PauseCircleOutline,
                    contentDescription = stringResource(
                        if (channel.isPaused) R.string.channel_resume else R.string.channel_pause
                    ),
                    tint = if (channel.isPaused) TrendEmerald else TrendAmber
                )
            }

            IconButton(
                onClick = onDelete,
                modifier = Modifier.testTag("delete_channel_${channel.channelId}")
            ) {
                Icon(
                    imageVector = Icons.Default.DeleteOutline,
                    contentDescription = stringResource(R.string.channel_delete),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}
