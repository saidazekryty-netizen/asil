package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Subscriptions
import androidx.compose.material.icons.filled.Whatshot
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.screens.BreakoutAlarmsScreen
import com.example.ui.screens.ChannelsScreen
import com.example.ui.screens.GreatAlarmScreen
import com.example.ui.screens.StatusScreen
import com.example.ui.screens.UploadScreen
import com.example.ui.screens.VideosFeedScreen
import com.example.ui.theme.InkDark
import com.example.ui.theme.TrendAmber
import com.example.ui.theme.TrendRose
import com.example.ui.theme.YTMonitorTheme
import com.example.ui.viewmodel.MonitorViewModel

enum class AppTab(
    val route: String,
    val labelRes: Int,
    val icon: ImageVector,
    val testTag: String
) {
    FEED("feed", R.string.nav_feed, Icons.Default.Whatshot, "nav_tab_feed"),
    ALARMS("alarms", R.string.nav_alarms, Icons.Default.Campaign, "nav_tab_alarms"),
    GREAT_ALARM("great_alarm", R.string.nav_great_alarm, Icons.Default.Bolt, "nav_tab_great_alarm"),
    CHANNELS("channels", R.string.nav_channels, Icons.Default.Subscriptions, "nav_tab_channels"),
    UPLOAD("upload", R.string.nav_upload, Icons.Default.CloudUpload, "nav_tab_upload"),
    STATUS("status", R.string.nav_status, Icons.Default.MonitorHeart, "nav_tab_status")
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            YTMonitorTheme {
                YTMonitorRoot()
            }
        }
    }
}

@Composable
fun YTMonitorRoot(
    viewModel: MonitorViewModel = viewModel()
) {
    val context = LocalContext.current
    var currentTab by remember { mutableStateOf(AppTab.FEED) }

    val feedState by viewModel.feedState.collectAsStateWithLifecycle()
    val alarmsState by viewModel.alarmsState.collectAsStateWithLifecycle()
    val greatAlarmsState by viewModel.greatAlarmsState.collectAsStateWithLifecycle()
    val channelsState by viewModel.channelsState.collectAsStateWithLifecycle()
    val uploadState by viewModel.uploadState.collectAsStateWithLifecycle()
    val statusState by viewModel.statusState.collectAsStateWithLifecycle()
    val scanProgress by viewModel.scanProgress.collectAsStateWithLifecycle()

    // Android 13+ notification permission state
    var hasNotifPermission by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        )
    }

    val notifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotifPermission = granted
    }

    // Handle back button from secondary tabs
    BackHandler(enabled = currentTab != AppTab.FEED) {
        currentTab = AppTab.FEED
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                if (!useRail) {
                    NavigationBar {
                        AppTab.entries.forEach { tab ->
                            NavigationBarItem(
                                selected = currentTab == tab,
                                onClick = { currentTab = tab },
                                icon = {
                                    TabIconWithBadge(
                                        tab = tab,
                                        alarmCount = alarmsState.alerts.size,
                                        greatAlarmCount = greatAlarmsState.alerts.size
                                    )
                                },
                                label = {
                                    Text(
                                        text = stringResource(tab.labelRes),
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontSize = 10.sp,
                                            lineHeight = 12.sp
                                        ),
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        softWrap = true,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        modifier = Modifier.windowInsetsPadding(WindowInsets(0, 0, 0, 0))
                    ) {
                        AppTab.entries.forEach { tab ->
                            NavigationRailItem(
                                selected = currentTab == tab,
                                onClick = { currentTab = tab },
                                icon = {
                                    TabIconWithBadge(
                                        tab = tab,
                                        alarmCount = alarmsState.alerts.size,
                                        greatAlarmCount = greatAlarmsState.alerts.size
                                    )
                                },
                                label = {
                                    Text(
                                        text = stringResource(tab.labelRes),
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        softWrap = true,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (!hasNotifPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.NotificationsActive,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.notif_permission_title),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    Text(
                                        text = stringResource(R.string.notif_permission_body),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                                Button(
                                    onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("grant_notifications_button")
                                ) {
                                    Text(stringResource(R.string.notif_permission_allow))
                                }
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        when (currentTab) {
                            AppTab.FEED -> VideosFeedScreen(
                                state = feedState,
                                isPolling = statusState.isPollingNow,
                                isManualRefreshing = statusState.isManualRefreshing,
                                scanProgress = scanProgress,
                                actionMessage = statusState.actionMessage,
                                totalChannels = statusState.totalChannels,
                                initializedChannels = statusState.initializedChannels,
                                lastPollError = statusState.prefs.lastPollError,
                                lastPollErrorCount = statusState.prefs.lastPollErrorCount,
                                onSortChange = viewModel::setSortOption,
                                onSearchChange = viewModel::updateFeedSearch,
                                onApplyFilter = viewModel::applyFilter,
                                onResetFilter = viewModel::resetFilters,
                                onToggleDeadVideos = viewModel::toggleDeadVideos,
                                onGoToUpload = { currentTab = AppTab.UPLOAD },
                                onPollNow = viewModel::triggerFeedRefresh,
                                onCancelScan = viewModel::cancelActiveScan,
                                onClearActionMessage = viewModel::clearActionMessage
                            )
                            AppTab.ALARMS -> BreakoutAlarmsScreen(
                                state = alarmsState,
                                isRefreshing = statusState.isManualRefreshing,
                                actionMessage = statusState.actionMessage,
                                onRefresh = viewModel::triggerFeedRefresh,
                                onClearActionMessage = viewModel::clearActionMessage,
                                onToggleAlarm = viewModel::setBreakoutAlarmEnabled,
                                onTestAlarm = viewModel::triggerTestBreakoutAlarm,
                                onSilenceAlarm = viewModel::dismissBreakoutAlarm,
                                onDeleteAlert = viewModel::deleteBreakoutAlert,
                                onClearAlerts = viewModel::clearBreakoutAlerts,
                                onCheckTikTok = { video -> viewModel.checkAlarmTikTokPresence(video, forceRefresh = true) },
                                onBuildTikTokQuery = viewModel::buildTikTokSearchQuery,
                                onVerifyScannedUrls = viewModel::verifyTikTokUrlsFromScanner
                            )
                            AppTab.GREAT_ALARM -> GreatAlarmScreen(
                                state = greatAlarmsState,
                                isRefreshing = statusState.isManualRefreshing,
                                actionMessage = statusState.actionMessage,
                                onRefresh = viewModel::triggerFeedRefresh,
                                onClearActionMessage = viewModel::clearActionMessage,
                                onToggleAlarm = viewModel::setGreatAlarmEnabled,
                                onTestAlarm = viewModel::triggerTestGreatAlarm,
                                onSilenceAlarm = viewModel::dismissBreakoutAlarm,
                                onDeleteAlert = viewModel::deleteBreakoutAlert,
                                onClearAlerts = viewModel::clearGreatAlarms,
                                onCheckTikTok = { video -> viewModel.checkAlarmTikTokPresence(video, forceRefresh = true) },
                                onBuildTikTokQuery = viewModel::buildTikTokSearchQuery,
                                onVerifyScannedUrls = viewModel::verifyTikTokUrlsFromScanner
                            )
                            AppTab.CHANNELS -> ChannelsScreen(
                                state = channelsState,
                                onSearchChange = viewModel::updateChannelSearch,
                                onLoadMore = viewModel::loadMoreChannels,
                                onTogglePause = viewModel::toggleChannelPaused,
                                onDeleteChannel = viewModel::deleteChannel,
                                onExport = viewModel::exportChannelsToUri,
                                isRestoring = uploadState.isUploading,
                                onRestoreBundled = viewModel::restoreBundledChannels
                            )
                            AppTab.UPLOAD -> UploadScreen(
                                state = uploadState,
                                onFilesPicked = viewModel::importFiles,
                                onClearError = viewModel::clearUploadError,
                                onRestoreBundled = viewModel::restoreBundledChannels
                            )
                            AppTab.STATUS -> StatusScreen(
                                state = statusState,
                                scanProgress = scanProgress,
                                onPollNow = viewModel::runManualPollBatch,
                                onCancelScan = viewModel::cancelActiveScan,
                                onRefreshStats = viewModel::runManualStatsRefresh,
                                onRunCleanup = viewModel::runManualCleanup,
                                onToggleBreakoutAlarm = viewModel::setBreakoutAlarmEnabled,
                                onTestBreakoutAlarm = viewModel::triggerTestBreakoutAlarm,
                                onSaveAndTestApiKey = viewModel::saveAndTestApiKey,
                                onClearCustomApiKey = viewModel::clearCustomApiKey
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TabIconWithBadge(
    tab: AppTab,
    alarmCount: Int,
    greatAlarmCount: Int
) {
    val icon = @Composable {
        Icon(
            imageVector = tab.icon,
            contentDescription = stringResource(tab.labelRes)
        )
    }
    when {
        tab == AppTab.ALARMS && alarmCount > 0 -> {
            BadgedBox(
                badge = {
                    Badge(containerColor = TrendRose) {
                        Text(
                            text = if (alarmCount > 99) "99+" else alarmCount.toString(),
                            color = androidx.compose.ui.graphics.Color.White
                        )
                    }
                }
            ) {
                icon()
            }
        }
        tab == AppTab.GREAT_ALARM && greatAlarmCount > 0 -> {
            BadgedBox(
                badge = {
                    Badge(containerColor = TrendAmber, contentColor = InkDark) {
                        Text(
                            text = if (greatAlarmCount > 99) "99+" else greatAlarmCount.toString(),
                            color = InkDark
                        )
                    }
                }
            ) {
                icon()
            }
        }
        else -> icon()
    }
}
