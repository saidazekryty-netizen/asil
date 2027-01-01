package com.example.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.MonitorApp
import com.example.R
import com.example.data.local.BreakoutAlertEntity
import com.example.data.local.ChannelEntity
import com.example.data.local.UploadReportEntity
import com.example.data.local.VideoEntity
import com.example.data.model.MonitorConstants
import com.example.data.model.PollSummary
import com.example.data.model.ScanProgress
import com.example.data.model.TrendDirection
import com.example.data.model.UploadProgress
import com.example.data.model.UploadResult
import com.example.data.model.VideoFilter
import com.example.data.model.VideoSortOption
import com.example.data.prefs.MonitorPrefsState
import com.example.data.remote.VideoStatsResponse
import com.example.ui.components.GREAT_TEST_VIDEO_ID
import com.example.ui.components.TEST_VIDEO_ID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Locale
import kotlin.math.pow

data class DisplayVideoItem(
    val entity: VideoEntity,
    val isDead: Boolean,
    val trend: TrendDirection,
    val isExpiringSoon: Boolean
)

data class FeedUiState(
    val videos: List<DisplayVideoItem> = emptyList(),
    val deadHiddenCount: Int = 0,
    val sortOption: VideoSortOption = VideoSortOption.HOT_NEW,
    val filter: VideoFilter = VideoFilter(),
    val countries: List<String> = emptyList(),
    val nowMs: Long = System.currentTimeMillis(),
    val isApiKeyConfigured: Boolean = false
)

data class ChannelsUiState(
    val items: List<ChannelEntity> = emptyList(),
    val totalCount: Int = 0,
    val activeCount: Int = 0,
    val pausedCount: Int = 0,
    val matchingCount: Int = 0,
    val searchQuery: String = "",
    val currentLimit: Int = 100
)

data class UploadUiState(
    val isUploading: Boolean = false,
    val progress: UploadProgress = UploadProgress(),
    val latestResult: UploadResult? = null,
    val errorMessage: String? = null,
    val history: List<UploadReportEntity> = emptyList()
)

data class StatusUiState(
    val totalChannels: Int = 0,
    val activeChannels: Int = 0,
    val pausedChannels: Int = 0,
    val initializedChannels: Int = 0,
    val liveVideosCount: Int = 0,
    val seenVideosCount: Int = 0,
    val prefs: MonitorPrefsState = MonitorPrefsState(),
    val isApiKeyConfigured: Boolean = false,
    val isCustomApiKeyActive: Boolean = false,
    val isTestingApiKey: Boolean = false,
    val appPackageName: String = "",
    val appSha1: String? = null,
    val isPollingNow: Boolean = false,
    val isRefreshingStats: Boolean = false,
    val isManualRefreshing: Boolean = false,
    val actionMessage: String? = null
)

data class BreakoutAlarmEntry(
    val video: VideoEntity,
    val alertedAt: Long,
    val isCurrentlyLive: Boolean,
    val tiktokProbability: Int? = null,
    val tiktokMatchUrl: String? = null,
    val tiktokMatchTitle: String? = null,
    val tiktokReason: String? = null,
    val tiktokCheckedAt: Long? = null,
    val isCheckingTikTok: Boolean = false
)

data class AlarmsUiState(
    val alerts: List<BreakoutAlarmEntry> = emptyList(),
    val alarmEnabled: Boolean = true,
    val isRinging: Boolean = false,
    val nowMs: Long = System.currentTimeMillis()
)

data class ActiveAlarmEvent(
    val video: VideoEntity,
    val isGreatAlarm: Boolean = false
)

@OptIn(ExperimentalCoroutinesApi::class)
class MonitorViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = (application as MonitorApp).repository

    private val nowTicker = MutableStateFlow(System.currentTimeMillis())
    private val sortOptionFlow = MutableStateFlow(VideoSortOption.HOT_NEW)
    private val filterFlow = MutableStateFlow(VideoFilter())
    private val channelQueryFlow = MutableStateFlow("")
    private val channelLimitFlow = MutableStateFlow(100)

    private val isUploadingFlow = MutableStateFlow(false)
    private val uploadProgressFlow = MutableStateFlow(UploadProgress())
    private val latestResultFlow = MutableStateFlow<UploadResult?>(null)
    private val uploadErrorFlow = MutableStateFlow<String?>(null)

    private val isPollingFlow = MutableStateFlow(false)
    private val isRefreshingStatsFlow = MutableStateFlow(false)
    private val isManualRefreshingFlow = MutableStateFlow(false)
    private val isTestingApiKeyFlow = MutableStateFlow(false)
    private val actionMessageFlow = MutableStateFlow<String?>(null)
    private val appSigningIdentity = repo.getAppSigningIdentity()
    val scanProgress: StateFlow<ScanProgress> = repo.scanProgress
    private var activeManualScanJob: Job? = null
    private var activeBackgroundScanJob: Job? = null
    private val activeBreakoutAlarmFlow = MutableStateFlow<ActiveAlarmEvent?>(null)
    val activeBreakoutAlarm: StateFlow<ActiveAlarmEvent?> = activeBreakoutAlarmFlow
    private val isAlarmRingingFlow = MutableStateFlow(false)
    private val checkingTikTokIdsFlow = MutableStateFlow<Set<String>>(emptySet())
    private val tikTokCheckSemaphore = Semaphore(2)
    @Volatile
    private var pauseBackgroundForManualSweep = false

    private var alarmRingingAutoClearJob: Job? = null

    init {
        viewModelScope.launch {
            repo.breakoutAlertEvents.collect { video ->
                markAlarmRingingTemporarily()
                checkAlarmTikTokPresence(video, forceRefresh = false)
            }
        }
        viewModelScope.launch {
            repo.greatAlarmEvents.collect { video ->
                markAlarmRingingTemporarily()
                checkAlarmTikTokPresence(video, forceRefresh = false)
            }
        }
        // Auto-check any saved breakout alarm videos that haven't been checked on TikTok yet
        viewModelScope.launch {
            repo.observeBreakoutAlerts().collect { savedAlerts ->
                for (alert in savedAlerts) {
                    val isLegacy = alert.tiktokReason?.let {
                        it.contains("يرفع احتمال") || it.contains("لم تظهر مطابقة مباشرة") || it.contains("محرك البحث لم يُرجع")
                    } == true
                    if ((alert.tiktokCheckedAt == null || isLegacy) && alert.videoId !in checkingTikTokIdsFlow.value) {
                        val video = VideoEntity(
                            videoId = alert.videoId,
                            channelId = alert.channelId,
                            channelName = alert.channelName,
                            channelSubs = alert.channelSubs,
                            channelCountry = alert.channelCountry,
                            title = alert.title,
                            thumbnailUrl = alert.thumbnailUrl,
                            publishedAt = alert.publishedAt,
                            discoveredAt = alert.alertedAt,
                            views = alert.views,
                            viewsPerHour = alert.viewsPerHour,
                            hasStats = true
                        )
                        checkAlarmTikTokPresence(video, forceRefresh = false)
                    }
                }
            }
        }
        // One-time automatic import of bundled channel files on first launch
        val seedJob = viewModelScope.launch {
            isUploadingFlow.value = true
            uploadErrorFlow.value = null
            try {
                val result = repo.importBundledAssetsIfNeeded { prog ->
                    uploadProgressFlow.value = prog
                }
                if (result != null) {
                    latestResultFlow.value = result
                }
            } catch (e: Exception) {
                uploadErrorFlow.value = e.message ?: "حدث خطأ أثناء استيراد ملفات القنوات المدمجة"
            } finally {
                isUploadingFlow.value = false
            }
        }
        // 15-second auto-cleanup + countdown ticker
        viewModelScope.launch {
            while (true) {
                repo.cleanupExpiredVideos()
                nowTicker.value = repo.currentUtcNowMs()
                delay(15_000L)
            }
        }
        // Full active-channel RSS background runner (off main thread, Semaphore(30), conditional 304)
        viewModelScope.launch {
            seedJob.join()
            repo.removePakistaniChannelsOnce()
            repo.removeNonReligious6kOnce()
            repo.removeNonReligious2731Once()
            repo.ensureLiveWindowBackfillOnce()
            while (true) {
                var checkedCount = 0
                if (!isPollingFlow.value && !pauseBackgroundForManualSweep) {
                    isPollingFlow.value = true
                    val job = launch {
                        val report = repo.runFullRssScan(
                            onProgressTick = { nowTicker.value = repo.currentUtcNowMs() }
                        )
                        checkedCount = report.requestsSent
                        if (checkedCount > 0) {
                            nowTicker.value = repo.currentUtcNowMs()
                        }
                    }
                    activeBackgroundScanJob = job
                    try {
                        job.join()
                    } finally {
                        if (activeBackgroundScanJob === job) {
                            activeBackgroundScanJob = null
                        }
                        isPollingFlow.value = false
                    }
                }
                val nextDelay = when {
                    pauseBackgroundForManualSweep -> 500L
                    repo.getUninitializedCount() > 0 && checkedCount > 0 -> 1_000L
                    else -> 20_000L
                }
                delay(nextDelay)
            }
        }
        // Foreground 30-minute stats refresh via videos.list (50 IDs/call, zero search.list)
        viewModelScope.launch {
            delay(15_000L)
            while (true) {
                repo.refreshLiveVideoStats()
                delay(MonitorConstants.THIRTY_MINUTES_MS)
            }
        }
    }

    private val liveVideosFlow = nowTicker.flatMapLatest { now ->
        repo.observeLiveVideos(now)
    }

    private val tickerAndKeyFlow = combine(
        nowTicker,
        repo.prefsStateFlow
    ) { now, prefs ->
        now to (prefs.customApiKey.isNotBlank() || repo.isBuildConfigApiKeyConfigured())
    }

    val feedState: StateFlow<FeedUiState> = combine(
        liveVideosFlow,
        sortOptionFlow,
        filterFlow,
        repo.observeCountries(),
        tickerAndKeyFlow
    ) { videos, sort, filter, countries, (now, isKeyConfigured) ->
        val queryLower = filter.query.trim().lowercase()
        val filtered = videos.filter { v ->
            val matchesQuery = queryLower.isEmpty() ||
                v.title.lowercase().contains(queryLower) ||
                v.channelName.lowercase().contains(queryLower)
            val matchesCountry = filter.country.isNullOrBlank() ||
                v.channelCountry.equals(filter.country, ignoreCase = true)
            val matchesMinSubs = filter.minSubs == null || (v.channelSubs != null && v.channelSubs >= filter.minSubs)
            val matchesMaxSubs = filter.maxSubs == null || (v.channelSubs != null && v.channelSubs <= filter.maxSubs)
            matchesQuery && matchesCountry && matchesMinSubs && matchesMaxSubs
        }

        val decorated = filtered.map { v ->
            val ageMs = (now - v.publishedAt).coerceAtLeast(0L)
            // Only mark as dead once stats are actually available so missing API key never hides videos falsely
            val isDead = v.hasStats &&
                ageMs >= MonitorConstants.DEAD_MIN_AGE_MS &&
                v.viewsPerHour < MonitorConstants.DEAD_MAX_VIEWS_PER_HOUR

            val trend = when {
                !v.hasStats || v.prevViewsPerHour == null -> TrendDirection.NONE
                v.viewsPerHour > v.prevViewsPerHour * 1.03 -> TrendDirection.UP
                v.viewsPerHour < v.prevViewsPerHour * 0.97 -> TrendDirection.DOWN
                else -> TrendDirection.FLAT
            }
            val remainingMs = (v.publishedAt + MonitorConstants.SIX_HOURS_MS) - now
            val isExpiringSoon = remainingMs in 1..MonitorConstants.ONE_HOUR_MS

            DisplayVideoItem(
                entity = v,
                isDead = isDead,
                trend = trend,
                isExpiringSoon = isExpiringSoon
            )
        }

        val deadCount = decorated.count { it.isDead }
        val visible = if (filter.showDeadVideos) decorated else decorated.filter { !it.isDead }

        val sorted = when (sort) {
            VideoSortOption.HOT_NEW -> visible.sortedWith(
                compareByDescending<DisplayVideoItem> { item ->
                    val v = item.entity
                    val ageHours = ((now - v.publishedAt).coerceAtLeast(60_000L)) / 3_600_000.0
                    val velocity = if (v.hasStats) v.viewsPerHour.coerceAtLeast(0.0) else 0.0
                    velocity / (ageHours + 0.5).pow(1.2)
                }
                    .thenByDescending { it.entity.publishedAt }
            )
            VideoSortOption.TRENDING -> visible.sortedWith(
                compareByDescending<DisplayVideoItem> { it.entity.hasStats }
                    .thenByDescending { it.entity.viewsPerHour }
                    .thenByDescending { it.entity.publishedAt }
            )
            VideoSortOption.NEWEST -> visible.sortedByDescending { it.entity.publishedAt }
            VideoSortOption.FEWEST_SUBS -> visible.sortedWith(
                compareBy<DisplayVideoItem> { it.entity.channelSubs ?: Long.MAX_VALUE }
                    .thenByDescending { it.entity.publishedAt }
            )
            VideoSortOption.HIGHEST_VIEWS -> visible.sortedWith(
                compareByDescending<DisplayVideoItem> { it.entity.views }
                    .thenByDescending { it.entity.publishedAt }
            )
        }

        FeedUiState(
            videos = sorted,
            deadHiddenCount = deadCount,
            sortOption = sort,
            filter = filter,
            countries = countries,
            nowMs = now,
            isApiKeyConfigured = isKeyConfigured
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), FeedUiState(isApiKeyConfigured = repo.isApiKeyConfigured()))

    private val channelItemsFlow = combine(channelQueryFlow, channelLimitFlow) { q, limit -> q to limit }
        .flatMapLatest { (q, limit) -> repo.observeChannels(q, limit) }

    private val matchingCountFlow = channelQueryFlow.flatMapLatest { q ->
        repo.observeMatchingChannelCount(q)
    }

    val channelsState: StateFlow<ChannelsUiState> = combine(
        channelItemsFlow,
        repo.observeTotalChannels(),
        repo.observeActiveChannels(),
        repo.observePausedChannels(),
        matchingCountFlow
    ) { items, total, active, paused, matching ->
        ChannelsUiState(
            items = items,
            totalCount = total,
            activeCount = active,
            pausedCount = paused,
            matchingCount = matching,
            searchQuery = channelQueryFlow.value,
            currentLimit = channelLimitFlow.value
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ChannelsUiState())

    val uploadState: StateFlow<UploadUiState> = combine(
        isUploadingFlow,
        uploadProgressFlow,
        latestResultFlow,
        uploadErrorFlow,
        repo.observeUploadReports()
    ) { busy, progress, result, error, history ->
        UploadUiState(
            isUploading = busy,
            progress = progress,
            latestResult = result,
            errorMessage = error,
            history = history
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UploadUiState())

    val statusState: StateFlow<StatusUiState> = combine(
        repo.observeTotalChannels(),
        repo.observeActiveChannels(),
        repo.observePausedChannels(),
        repo.observeInitializedChannels(),
        nowTicker.flatMapLatest { repo.observeLiveVideosCount(it) },
        repo.observeSeenVideoCount(),
        repo.prefsStateFlow,
        isPollingFlow,
        isRefreshingStatsFlow,
        isManualRefreshingFlow,
        actionMessageFlow,
        isTestingApiKeyFlow
    ) { args ->
        @Suppress("UNCHECKED_CAST")
        val prefs = args[6] as MonitorPrefsState
        val isCustom = prefs.customApiKey.isNotBlank()
        StatusUiState(
            totalChannels = args[0] as Int,
            activeChannels = args[1] as Int,
            pausedChannels = args[2] as Int,
            initializedChannels = args[3] as Int,
            liveVideosCount = args[4] as Int,
            seenVideosCount = args[5] as Int,
            prefs = prefs,
            isApiKeyConfigured = isCustom || repo.isBuildConfigApiKeyConfigured(),
            isCustomApiKeyActive = isCustom,
            isTestingApiKey = args[11] as Boolean,
            appPackageName = appSigningIdentity.first,
            appSha1 = appSigningIdentity.second,
            isPollingNow = args[7] as Boolean,
            isRefreshingStats = args[8] as Boolean,
            isManualRefreshing = args[9] as Boolean,
            actionMessage = args[10] as String?
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        StatusUiState(
            isApiKeyConfigured = repo.isApiKeyConfigured(),
            appPackageName = appSigningIdentity.first,
            appSha1 = appSigningIdentity.second
        )
    )

    val alarmsState: StateFlow<AlarmsUiState> = combine(
        repo.observeBreakoutAlerts(),
        liveVideosFlow,
        repo.prefsStateFlow,
        isAlarmRingingFlow,
        combine(nowTicker, checkingTikTokIdsFlow) { now, checking -> now to checking }
    ) { savedAlerts, liveVideos, prefs, isRinging, (now, checkingIds) ->
        val liveById = liveVideos.associateBy { it.videoId }
        val merged = LinkedHashMap<String, BreakoutAlarmEntry>()

        for (alert: BreakoutAlertEntity in savedAlerts) {
            val live = liveById[alert.videoId]
            val videoEntity = live ?: VideoEntity(
                videoId = alert.videoId,
                channelId = alert.channelId,
                channelName = alert.channelName,
                channelSubs = alert.channelSubs,
                channelCountry = alert.channelCountry,
                title = alert.title,
                thumbnailUrl = alert.thumbnailUrl,
                publishedAt = alert.publishedAt,
                discoveredAt = alert.alertedAt,
                views = alert.views,
                viewsPerHour = alert.viewsPerHour,
                hasStats = true
            )
            merged[alert.videoId] = BreakoutAlarmEntry(
                video = videoEntity,
                alertedAt = alert.alertedAt,
                isCurrentlyLive = live != null && live.publishedAt > now - MonitorConstants.SIX_HOURS_MS,
                tiktokProbability = alert.tiktokProbability,
                tiktokMatchUrl = alert.tiktokMatchUrl,
                tiktokMatchTitle = alert.tiktokMatchTitle,
                tiktokReason = alert.tiktokReason,
                tiktokCheckedAt = alert.tiktokCheckedAt,
                isCheckingTikTok = alert.videoId in checkingIds
            )
        }

        for (live in liveVideos) {
            if (live.videoId in merged) continue
            if (MonitorConstants.isBreakoutSmallChannel(
                    channelSubs = live.channelSubs,
                    hasStats = live.hasStats,
                    views = live.views,
                    viewsPerHour = live.viewsPerHour
                )
            ) {
                merged[live.videoId] = BreakoutAlarmEntry(
                    video = live,
                    alertedAt = live.discoveredAt,
                    isCurrentlyLive = true,
                    isCheckingTikTok = live.videoId in checkingIds
                )
            }
        }

        val sorted = merged.values.sortedWith(
            compareByDescending<BreakoutAlarmEntry> { it.video.publishedAt }
                .thenByDescending { it.alertedAt }
        )

        AlarmsUiState(
            alerts = sorted,
            alarmEnabled = prefs.breakoutAlarmEnabled,
            isRinging = isRinging,
            nowMs = now
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AlarmsUiState())

    val greatAlarmsState: StateFlow<AlarmsUiState> = combine(
        repo.observeBreakoutAlerts(),
        liveVideosFlow,
        repo.prefsStateFlow,
        isAlarmRingingFlow,
        combine(nowTicker, checkingTikTokIdsFlow) { now, checking -> now to checking }
    ) { savedAlerts, liveVideos, prefs, isRinging, (now, checkingIds) ->
        val liveCutoff = now - MonitorConstants.SIX_HOURS_MS
        val maxFuture = now + 5L * 60_000L
        val liveById = liveVideos
            .filter { it.publishedAt > liveCutoff && it.publishedAt <= maxFuture }
            .associateBy { it.videoId }
        val merged = LinkedHashMap<String, BreakoutAlarmEntry>()

        for (alert: BreakoutAlertEntity in savedAlerts) {
            val live = liveById[alert.videoId]
            val videoEntity = live ?: VideoEntity(
                videoId = alert.videoId,
                channelId = alert.channelId,
                channelName = alert.channelName,
                channelSubs = alert.channelSubs,
                channelCountry = alert.channelCountry,
                title = alert.title,
                thumbnailUrl = alert.thumbnailUrl,
                publishedAt = alert.publishedAt,
                discoveredAt = alert.alertedAt,
                views = alert.views,
                viewsPerHour = alert.viewsPerHour,
                hasStats = true
            )
            if (videoEntity.publishedAt <= liveCutoff || videoEntity.publishedAt > maxFuture) continue
            if (MonitorConstants.isGreatAlarmSmallChannel(
                    channelSubs = videoEntity.channelSubs,
                    hasStats = videoEntity.hasStats,
                    viewsPerHour = videoEntity.viewsPerHour
                )
            ) {
                merged[alert.videoId] = BreakoutAlarmEntry(
                    video = videoEntity,
                    alertedAt = alert.alertedAt,
                    isCurrentlyLive = true,
                    tiktokProbability = alert.tiktokProbability,
                    tiktokMatchUrl = alert.tiktokMatchUrl,
                    tiktokMatchTitle = alert.tiktokMatchTitle,
                    tiktokReason = alert.tiktokReason,
                    tiktokCheckedAt = alert.tiktokCheckedAt,
                    isCheckingTikTok = alert.videoId in checkingIds
                )
            }
        }

        for (live in liveById.values) {
            if (live.videoId in merged) continue
            if (MonitorConstants.isGreatAlarmSmallChannel(
                    channelSubs = live.channelSubs,
                    hasStats = live.hasStats,
                    viewsPerHour = live.viewsPerHour
                )
            ) {
                merged[live.videoId] = BreakoutAlarmEntry(
                    video = live,
                    alertedAt = live.discoveredAt,
                    isCurrentlyLive = true,
                    isCheckingTikTok = live.videoId in checkingIds
                )
            }
        }

        val sorted = merged.values.sortedWith(
            compareByDescending<BreakoutAlarmEntry> { it.video.publishedAt }
                .thenByDescending { it.video.viewsPerHour }
        )

        AlarmsUiState(
            alerts = sorted,
            alarmEnabled = prefs.greatAlarmEnabled,
            isRinging = isRinging,
            nowMs = now
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AlarmsUiState())

    fun setSortOption(option: VideoSortOption) {
        sortOptionFlow.value = option
    }

    fun updateFeedSearch(query: String) {
        filterFlow.value = filterFlow.value.copy(query = query)
    }

    fun applyFilter(country: String?, minSubs: Long?, maxSubs: Long?) {
        filterFlow.value = filterFlow.value.copy(
            country = country,
            minSubs = minSubs,
            maxSubs = maxSubs
        )
    }

    fun resetFilters() {
        filterFlow.value = VideoFilter(query = filterFlow.value.query, showDeadVideos = filterFlow.value.showDeadVideos)
    }

    fun toggleDeadVideos() {
        val current = filterFlow.value
        filterFlow.value = current.copy(showDeadVideos = !current.showDeadVideos)
    }

    fun updateChannelSearch(query: String) {
        channelQueryFlow.value = query
        channelLimitFlow.value = 100
    }

    fun loadMoreChannels() {
        channelLimitFlow.value += 100
    }

    fun toggleChannelPaused(channel: ChannelEntity) {
        viewModelScope.launch {
            repo.setChannelPaused(channel.channelId, !channel.isPaused)
        }
    }

    fun deleteChannel(channelId: String) {
        viewModelScope.launch {
            repo.deleteChannel(channelId)
        }
    }

    fun importFiles(uris: List<Uri>) {
        if (uris.isEmpty() || isUploadingFlow.value) return
        viewModelScope.launch {
            isUploadingFlow.value = true
            uploadErrorFlow.value = null
            uploadProgressFlow.value = UploadProgress("", 0)
            try {
                val result = repo.importFiles(uris) { prog ->
                    uploadProgressFlow.value = prog
                }
                latestResultFlow.value = result
            } catch (e: Exception) {
                uploadErrorFlow.value = e.message ?: "حدث خطأ غير متوقع أثناء قراءة الملف"
            } finally {
                isUploadingFlow.value = false
            }
        }
    }

    fun restoreBundledChannels() {
        if (isUploadingFlow.value) return
        viewModelScope.launch {
            isUploadingFlow.value = true
            uploadErrorFlow.value = null
            uploadProgressFlow.value = UploadProgress("", 0)
            try {
                val result = repo.restoreBundledAssets { prog ->
                    uploadProgressFlow.value = prog
                }
                latestResultFlow.value = result
            } catch (e: Exception) {
                uploadErrorFlow.value = e.message ?: "حدث خطأ غير متوقع أثناء استعادة القنوات المدمجة"
            } finally {
                isUploadingFlow.value = false
            }
        }
    }

    fun clearUploadError() {
        uploadErrorFlow.value = null
    }

    fun exportChannelsToUri(uri: Uri, asJson: Boolean, onDone: (Result<Int>) -> Unit) {
        viewModelScope.launch {
            val result = runCatching {
                val resolver = getApplication<Application>().contentResolver
                val stream = resolver.openOutputStream(uri) ?: error("تعذّر فتح مسار الحفظ")
                stream.use { out ->
                    repo.exportChannels(out, asJson)
                }
            }
            onDone(result)
        }
    }

    /**
     * Cancels whichever RSS scan coroutine job is currently active (manual or background).
     */
    fun cancelActiveScan() {
        activeManualScanJob?.cancel()
        activeBackgroundScanJob?.cancel()
        actionMessageFlow.value = "جارٍ إيقاف الفحص وحفظ ما تم فحصه…"
    }

    /**
     * Full conditional scan triggered by the Feed Refresh button:
     * Uses Semaphore(30), conditional ETag/Last-Modified 304 requests, streaming early-stop XML parsing,
     * and one single Room transaction on completion or cancellation.
     */
    fun triggerFeedRefresh() {
        if (isManualRefreshingFlow.value) return
        val job = viewModelScope.launch {
            isManualRefreshingFlow.value = true
            pauseBackgroundForManualSweep = true
            actionMessageFlow.value = null
            try {
                // Cancel any active background due scan cleanly so manual scan acquires lock immediately
                activeBackgroundScanJob?.cancel()
                activeBackgroundScanJob?.join()

                val report = repo.runFullRssScan(
                    onProgressTick = { nowTicker.value = repo.currentUtcNowMs() }
                )
                val refreshResult = repo.refreshLiveFeedStatsNow(onlyOlderThanMs = 2L * 60_000L)
                nowTicker.value = repo.currentUtcNowMs()

                actionMessageFlow.value = buildString {
                    append("اكتمل فحص ${report.requestsSent} قناة خلال ${String.format(Locale.US, "%.1f", report.durationMs / 1000.0)}ث")
                    append(" • 304: ${report.notModifiedCount}")
                    if (report.newVideosFound > 0) append(" • جديد: ${report.newVideosFound}")
                    if (refreshResult.updatedCount > 0) append(" • مشاهدات: ${refreshResult.updatedCount}")
                    if (report.failureCount > 0) append(" • أخطاء: ${report.failureCount}")
                }
            } catch (_: CancellationException) {
                actionMessageFlow.value = "تم إيقاف الفحص وحفظ القنوات المفحوصة بنجاح"
            } catch (e: Exception) {
                actionMessageFlow.value = "تعذّر التحديث: ${e.message ?: "خطأ شبكة"}"
            } finally {
                pauseBackgroundForManualSweep = false
                isManualRefreshingFlow.value = false
                if (activeManualScanJob === coroutineContext[Job]) {
                    activeManualScanJob = null
                }
            }
        }
        activeManualScanJob = job
    }

    fun runManualPollBatch() {
        if (isManualRefreshingFlow.value) return
        val job = viewModelScope.launch {
            isManualRefreshingFlow.value = true
            pauseBackgroundForManualSweep = true
            actionMessageFlow.value = null
            try {
                activeBackgroundScanJob?.cancel()
                activeBackgroundScanJob?.join()

                val report = repo.runFullRssScan(
                    onProgressTick = { nowTicker.value = repo.currentUtcNowMs() }
                )
                val res = repo.refreshLiveFeedStatsNow()
                actionMessageFlow.value = if (report.totalChannels == 0) {
                    "لا توجد قنوات نشطة للفحص حالياً"
                } else {
                    buildString {
                        append("تم فحص جميع القنوات (${report.requestsSent} قناة • ${String.format(Locale.US, "%.1f", report.requestsPerSecond)} طلب/ث)")
                        append(" • 304: ${report.notModifiedCount}")
                        append(" • جديد: ${report.newVideosFound}")
                        if (res.updatedCount > 0 || res.removedCount > 0) {
                            append(" • تحديث ${res.updatedCount} وحذف ${res.removedCount}")
                        }
                        if (report.failureCount > 0) append(" • فشل: ${report.failureCount}")
                    }
                }
                nowTicker.value = repo.currentUtcNowMs()
            } catch (_: CancellationException) {
                actionMessageFlow.value = "تم إيقاف الفحص وحفظ التقدم بنجاح"
            } finally {
                pauseBackgroundForManualSweep = false
                isManualRefreshingFlow.value = false
                if (activeManualScanJob === coroutineContext[Job]) {
                    activeManualScanJob = null
                }
            }
        }
        activeManualScanJob = job
    }

    fun saveAndTestApiKey(rawKey: String) {
        if (isTestingApiKeyFlow.value) return
        viewModelScope.launch {
            isTestingApiKeyFlow.value = true
            actionMessageFlow.value = null
            try {
                when (val resp = repo.saveAndTestApiKey(rawKey)) {
                    is VideoStatsResponse.Success -> {
                        val updated = repo.refreshLiveVideoStats()
                        nowTicker.value = repo.currentUtcNowMs()
                        actionMessageFlow.value = if (updated > 0) {
                            "تم التحقق من مفتاح YouTube API وحفظه بنجاح • حُدّث $updated فيديو"
                        } else {
                            "تم التحقق من مفتاح YouTube API وحفظه بنجاح ويعمل الآن"
                        }
                    }
                    VideoStatsResponse.MissingApiKey -> {
                        actionMessageFlow.value = "الرجاء إدخال مفتاح YouTube Data API v3 صحيح (يبدأ بـ AIza...)"
                    }
                    VideoStatsResponse.QuotaExceeded -> {
                        actionMessageFlow.value = "تم حفظ المفتاح لكن حصته اليومية ممتلئة حالياً (Quota Exceeded)"
                    }
                    is VideoStatsResponse.Failure -> {
                        actionMessageFlow.value = "فشل اختبار المفتاح: ${resp.message}"
                    }
                }
            } finally {
                isTestingApiKeyFlow.value = false
            }
        }
    }

    fun clearCustomApiKey() {
        if (isTestingApiKeyFlow.value) return
        viewModelScope.launch {
            repo.clearCustomApiKey()
            actionMessageFlow.value = "تمت إزالة المفتاح المحفوظ على الهاتف"
        }
    }

    fun runManualStatsRefresh() {
        if (isRefreshingStatsFlow.value) return
        viewModelScope.launch {
            isRefreshingStatsFlow.value = true
            actionMessageFlow.value = null
            try {
                if (!repo.isApiKeyConfigured()) {
                    actionMessageFlow.value = "أدخل مفتاح YouTube API في صفحة الحالة أو .env أولاً"
                } else {
                    val (updated, errorMsg) = repo.refreshLiveVideoStatsWithOutcome()
                    actionMessageFlow.value = when {
                        !errorMsg.isNullOrBlank() && updated > 0 ->
                            "حُدّثت إحصائيات $updated فيديو ثم توقف: $errorMsg"
                        !errorMsg.isNullOrBlank() ->
                            "تعذّر تحديث الإحصائيات: $errorMsg"
                        else ->
                            "تم تحديث إحصائيات $updated فيديو"
                    }
                }
                nowTicker.value = repo.currentUtcNowMs()
            } finally {
                isRefreshingStatsFlow.value = false
            }
        }
    }

    fun runManualCleanup() {
        viewModelScope.launch {
            val removed = repo.cleanupExpiredVideos()
            actionMessageFlow.value = "تم حذف $removed فيديو تجاوز 6 ساعات (دون مساس بالقنوات أو سجل منع التكرار)"
            nowTicker.value = repo.currentUtcNowMs()
        }
    }

    fun clearActionMessage() {
        actionMessageFlow.value = null
    }

    private fun markAlarmRingingTemporarily() {
        isAlarmRingingFlow.value = true
        alarmRingingAutoClearJob?.cancel()
        alarmRingingAutoClearJob = viewModelScope.launch {
            delay(18_500L)
            isAlarmRingingFlow.value = false
        }
    }

    fun dismissBreakoutAlarm() {
        alarmRingingAutoClearJob?.cancel()
        repo.stopBreakoutAlarm()
        activeBreakoutAlarmFlow.value = null
        isAlarmRingingFlow.value = false
    }

    fun setBreakoutAlarmEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repo.setBreakoutAlarmEnabled(enabled)
            if (!enabled && activeBreakoutAlarmFlow.value?.isGreatAlarm == false) {
                activeBreakoutAlarmFlow.value = null
                isAlarmRingingFlow.value = false
            }
        }
    }

    fun setGreatAlarmEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repo.setGreatAlarmEnabled(enabled)
            if (!enabled && activeBreakoutAlarmFlow.value?.isGreatAlarm == true) {
                activeBreakoutAlarmFlow.value = null
                isAlarmRingingFlow.value = false
            }
        }
    }

    fun deleteBreakoutAlert(videoId: String) {
        viewModelScope.launch {
            repo.deleteBreakoutAlert(videoId)
        }
    }

    fun clearBreakoutAlerts() {
        viewModelScope.launch {
            repo.clearBreakoutAlerts()
        }
    }

    fun clearGreatAlarms() {
        val ids = greatAlarmsState.value.alerts.map { it.video.videoId }
        viewModelScope.launch {
            repo.clearGreatAlarms(ids)
        }
    }

    fun checkAlarmTikTokPresence(video: VideoEntity, forceRefresh: Boolean = true) {
        if (video.videoId == TEST_VIDEO_ID || video.videoId == GREAT_TEST_VIDEO_ID) return
        if (video.videoId in checkingTikTokIdsFlow.value) return
        checkingTikTokIdsFlow.update { it + video.videoId }
        viewModelScope.launch {
            try {
                tikTokCheckSemaphore.withPermit {
                    repo.checkAlertTikTokPresence(video, forceRefresh = forceRefresh)
                }
            } finally {
                checkingTikTokIdsFlow.update { it - video.videoId }
            }
        }
    }

    fun buildTikTokSearchQuery(video: VideoEntity): String {
        return repo.buildTikTokSearchQuery(video.title, video.channelName)
    }

    fun verifyTikTokUrlsFromScanner(
        video: VideoEntity,
        discoveredUrls: List<String>,
        scannedCountTotal: Int
    ) {
        if (video.videoId == TEST_VIDEO_ID || video.videoId == GREAT_TEST_VIDEO_ID) return
        if (discoveredUrls.isEmpty() && scannedCountTotal == 0) return
        checkingTikTokIdsFlow.update { it + video.videoId }
        viewModelScope.launch {
            try {
                tikTokCheckSemaphore.withPermit {
                    repo.verifyAlarmTikTokCandidates(
                        video = video,
                        discoveredUrls = discoveredUrls,
                        scannedCountTotal = scannedCountTotal
                    )
                }
            } finally {
                checkingTikTokIdsFlow.update { it - video.videoId }
            }
        }
    }

    fun triggerTestBreakoutAlarm() {
        repo.alarmPlayer.startSiren()
        markAlarmRingingTemporarily()
    }

    fun triggerTestGreatAlarm() {
        repo.alarmPlayer.startSiren()
        markAlarmRingingTemporarily()
    }
}
