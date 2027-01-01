package com.example.data.repository

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.room.withTransaction
import com.example.data.local.AppDatabase
import com.example.data.local.BreakoutAlertEntity
import com.example.data.local.ChannelEntity
import com.example.data.local.SeenVideoEntity
import com.example.data.local.UploadReportEntity
import com.example.data.local.VideoEntity
import com.example.data.model.ManualRefreshResult
import com.example.data.model.MonitorConstants
import com.example.data.model.PollSummary
import com.example.data.model.ScanBenchmarkReport
import com.example.data.model.ScanProgress
import com.example.data.model.UploadProgress
import com.example.data.model.UploadResult
import com.example.data.parser.ChannelFileParser
import com.example.data.parser.ParsedChannelRecord
import com.example.data.prefs.MonitorPreferences
import com.example.data.remote.RssFetchOutcome
import com.example.data.remote.RssHttpException
import com.example.data.remote.RssVideoItem
import com.example.data.remote.TikTokPresenceChecker
import com.example.data.remote.TikTokPresenceResult
import com.example.data.remote.VideoStatsResponse
import com.example.data.remote.YouTubeDataApiClient
import com.example.data.remote.YouTubeRssFetcher
import com.example.data.remote.YouTubeWatchTimeVerifier
import com.example.worker.BreakoutAlarmPlayer
import com.example.worker.VideoNotificationHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MonitorRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val preferences: MonitorPreferences,
    private val rssFetcher: YouTubeRssFetcher = YouTubeRssFetcher(),
    private val apiClient: YouTubeDataApiClient = YouTubeDataApiClient(context),
    private val watchTimeVerifier: YouTubeWatchTimeVerifier = YouTubeWatchTimeVerifier(),
    private val tikTokChecker: TikTokPresenceChecker = TikTokPresenceChecker(),
    private val notificationHelper: VideoNotificationHelper = VideoNotificationHelper(context),
    val alarmPlayer: BreakoutAlarmPlayer = BreakoutAlarmPlayer(context)
) {
    private val channelDao = database.channelDao()
    private val videoDao = database.videoDao()
    private val seenVideoDao = database.seenVideoDao()
    private val reportDao = database.uploadReportDao()
    private val breakoutAlertDao = database.breakoutAlertDao()

    private val importMutex = Mutex()
    private val pollMutex = Mutex()
    private val forcePollMutex = Mutex()
    private val statsMutex = Mutex()

    // Adaptive AIMD rate controller for legacy batch compatibility
    private val adaptiveConcurrency = AtomicInteger(MonitorConstants.RSS_MAX_CONCURRENT_REQUESTS)
    private val pacingIntervalMs = AtomicLong(0L)
    private val nextDispatchSlotMs = AtomicLong(0L)
    private val globalCooldownUntilMs = AtomicLong(0L)
    private val cleanStreak = AtomicInteger(0)

    private val _scanProgress = MutableStateFlow(ScanProgress())
    val scanProgress: StateFlow<ScanProgress> = _scanProgress.asStateFlow()

    // Pipelined background watch-page verification so RSS scans never stall waiting for HTML pages
    private val verifyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val verifyChainMutex = Mutex()
    @Volatile
    private var latestVerifyJob: Job? = null
    private val pendingSweepDiscovered = AtomicInteger(0)
    @Volatile
    private var cachedCustomApiKey: String = ""

    init {
        verifyScope.launch {
            preferences.stateFlow.collect { state ->
                cachedCustomApiKey = state.customApiKey
            }
        }
    }

    fun resetPendingSweepDiscovered() {
        pendingSweepDiscovered.set(0)
    }

    fun getPendingSweepDiscovered(): Int = pendingSweepDiscovered.get()

    suspend fun awaitPendingVerifications(): Int {
        latestVerifyJob?.join()
        return pendingSweepDiscovered.get()
    }

    private fun reserveRssDispatchWaitMs(extraSpacingMs: Long = 0L): Long {
        val now = System.currentTimeMillis()
        val cooldown = globalCooldownUntilMs.get()
        val spacing = (pacingIntervalMs.get() + extraSpacingMs).coerceAtLeast(0L)
        if (spacing == 0L && now >= cooldown) {
            return 0L
        }
        while (true) {
            val prevSlot = nextDispatchSlotMs.get()
            val base = maxOf(now, cooldown)
            val targetSlot = maxOf(base, prevSlot + spacing).coerceAtMost(base + 10_000L)
            if (nextDispatchSlotMs.compareAndSet(prevSlot, targetSlot)) {
                return (targetSlot - now).coerceAtLeast(0L)
            }
        }
    }

    private fun onRssSuccess() {
        if (cleanStreak.incrementAndGet() >= 50) {
            cleanStreak.set(0)
            val prevSpacing = pacingIntervalMs.get()
            if (prevSpacing > 0L) {
                pacingIntervalMs.updateAndGet { cur -> if (cur <= 1L) 0L else cur / 2L }
            } else {
                adaptiveConcurrency.updateAndGet { cur -> (cur + 8).coerceAtMost(MonitorConstants.RSS_CONCURRENCY) }
            }
        }
    }

    private fun onRssRateLimited(retryAfterMs: Long?) {
        cleanStreak.set(0)
        val cooldown = (retryAfterMs ?: 1_500L).coerceIn(1_000L, 12_000L)
        val until = System.currentTimeMillis() + cooldown
        globalCooldownUntilMs.updateAndGet { cur -> maxOf(cur, until) }
        adaptiveConcurrency.updateAndGet { cur -> ((cur * 2) / 3).coerceAtLeast(12) }
        pacingIntervalMs.updateAndGet { cur -> (if (cur == 0L) 3L else cur * 2L).coerceAtMost(25L) }
    }

    private val _breakoutAlertEvents = MutableSharedFlow<VideoEntity>(extraBufferCapacity = 8)
    val breakoutAlertEvents: SharedFlow<VideoEntity> = _breakoutAlertEvents.asSharedFlow()

    private val _greatAlarmEvents = MutableSharedFlow<VideoEntity>(extraBufferCapacity = 8)
    val greatAlarmEvents: SharedFlow<VideoEntity> = _greatAlarmEvents.asSharedFlow()

    suspend fun setBreakoutAlarmEnabled(enabled: Boolean) {
        preferences.setBreakoutAlarmEnabled(enabled)
        if (!enabled && !preferences.getSnapshot().greatAlarmEnabled) {
            alarmPlayer.stopSiren()
        }
    }

    suspend fun setGreatAlarmEnabled(enabled: Boolean) {
        preferences.setGreatAlarmEnabled(enabled)
        if (!enabled && !preferences.getSnapshot().breakoutAlarmEnabled) {
            alarmPlayer.stopSiren()
        }
    }

    fun stopBreakoutAlarm() {
        alarmPlayer.stopSiren()
    }

    private suspend fun checkAndTriggerBreakoutAlarm(video: VideoEntity) {
        val nowMs = currentUtcNowMs()
        val liveCutoff = nowMs - MonitorConstants.SIX_HOURS_MS
        val maxFuture = nowMs + 5L * 60_000L
        if (video.publishedAt <= liveCutoff || video.publishedAt > maxFuture) return

        val isBreakout = MonitorConstants.isBreakoutSmallChannel(
            channelSubs = video.channelSubs,
            hasStats = video.hasStats,
            views = video.views,
            viewsPerHour = video.viewsPerHour
        )
        val isGreatAlarm = MonitorConstants.isGreatAlarmSmallChannel(
            channelSubs = video.channelSubs,
            hasStats = video.hasStats,
            viewsPerHour = video.viewsPerHour
        )
        if (!isBreakout && !isGreatAlarm) return

        // Persist/refresh in dedicated breakout_alerts table so user can inspect all alerted videos later
        val insertedRow = breakoutAlertDao.insertIgnore(
            BreakoutAlertEntity(
                videoId = video.videoId,
                channelId = video.channelId,
                channelName = video.channelName,
                channelSubs = video.channelSubs,
                channelCountry = video.channelCountry,
                title = video.title,
                thumbnailUrl = video.thumbnailUrl,
                publishedAt = video.publishedAt,
                alertedAt = nowMs,
                views = video.views,
                viewsPerHour = video.viewsPerHour
            )
        )
        if (insertedRow == -1L) {
            breakoutAlertDao.updateMetrics(
                videoId = video.videoId,
                views = video.views,
                viewsPerHour = video.viewsPerHour,
                channelName = video.channelName,
                channelSubs = video.channelSubs,
                channelCountry = video.channelCountry,
                publishedAt = video.publishedAt
            )
        }

        val prefs = preferences.getSnapshot()
        if (isGreatAlarm && prefs.greatAlarmEnabled && preferences.tryMarkGreatAlarmAlerted(video.videoId)) {
            preferences.tryMarkBreakoutAlerted(video.videoId)
            notificationHelper.notifyGreatAlarm(video)
            alarmPlayer.startSiren()
            _greatAlarmEvents.tryEmit(video)
            return
        }

        if (isBreakout && prefs.breakoutAlarmEnabled && preferences.tryMarkBreakoutAlerted(video.videoId)) {
            notificationHelper.notifyBreakoutAlarm(video)
            alarmPlayer.startSiren()
            _breakoutAlertEvents.tryEmit(video)
        }
    }

    fun observeBreakoutAlerts(): Flow<List<BreakoutAlertEntity>> = breakoutAlertDao.observeRecent()

    suspend fun deleteBreakoutAlert(videoId: String) = withContext(Dispatchers.IO) {
        breakoutAlertDao.deleteById(videoId)
    }

    suspend fun clearBreakoutAlerts() = withContext(Dispatchers.IO) {
        breakoutAlertDao.clearAll()
    }

    suspend fun clearGreatAlarms(videoIds: List<String>) = withContext(Dispatchers.IO) {
        if (videoIds.isEmpty()) return@withContext
        for (chunk in videoIds.chunked(200)) {
            breakoutAlertDao.deleteByIds(chunk)
        }
    }

    suspend fun checkAlertTikTokPresence(
        video: VideoEntity,
        forceRefresh: Boolean = false
    ): TikTokPresenceResult = withContext(Dispatchers.IO) {
        val existing = breakoutAlertDao.getById(video.videoId)
        val isLegacyGuess = existing?.tiktokReason?.let {
            it.contains("يرفع احتمال") || it.contains("لم تظهر مطابقة مباشرة") || it.contains("محرك البحث لم يُرجع")
        } == true
        if (!forceRefresh && !isLegacyGuess && existing?.tiktokCheckedAt != null && existing.tiktokProbability != null) {
            return@withContext TikTokPresenceResult(
                probability = existing.tiktokProbability,
                matchedUrl = existing.tiktokMatchUrl,
                matchedTitle = existing.tiktokMatchTitle,
                reason = existing.tiktokReason.orEmpty(),
                isSuccess = true,
                checkedAtMs = existing.tiktokCheckedAt
            )
        }

        // Ensure alarm entry row exists in breakout_alerts before storing TikTok result
        if (existing == null) {
            breakoutAlertDao.insertIgnore(
                BreakoutAlertEntity(
                    videoId = video.videoId,
                    channelId = video.channelId,
                    channelName = video.channelName,
                    channelSubs = video.channelSubs,
                    channelCountry = video.channelCountry,
                    title = video.title,
                    thumbnailUrl = video.thumbnailUrl,
                    publishedAt = video.publishedAt,
                    alertedAt = video.discoveredAt,
                    views = video.views,
                    viewsPerHour = video.viewsPerHour
                )
            )
        }

        val result = tikTokChecker.checkVideo(
            videoId = video.videoId,
            title = video.title,
            channelId = video.channelId,
            channelName = video.channelName
        )

        breakoutAlertDao.updateTikTokResult(
            videoId = video.videoId,
            probability = result.probability,
            matchUrl = result.matchedUrl,
            matchTitle = result.matchedTitle,
            reason = result.reason,
            checkedAt = result.checkedAtMs
        )
        result
    }

    fun buildTikTokSearchQuery(title: String, channelName: String): String {
        return tikTokChecker.buildSearchQueryForVideo(title, channelName)
    }

    suspend fun verifyAlarmTikTokCandidates(
        video: VideoEntity,
        discoveredUrls: List<String>,
        scannedCountTotal: Int
    ): TikTokPresenceResult = withContext(Dispatchers.IO) {
        val existing = breakoutAlertDao.getById(video.videoId)
        if (existing == null) {
            breakoutAlertDao.insertIgnore(
                BreakoutAlertEntity(
                    videoId = video.videoId,
                    channelId = video.channelId,
                    channelName = video.channelName,
                    channelSubs = video.channelSubs,
                    channelCountry = video.channelCountry,
                    title = video.title,
                    thumbnailUrl = video.thumbnailUrl,
                    publishedAt = video.publishedAt,
                    alertedAt = video.discoveredAt,
                    views = video.views,
                    viewsPerHour = video.viewsPerHour
                )
            )
        }

        val result = tikTokChecker.verifyDiscoveredUrls(
            videoId = video.videoId,
            title = video.title,
            channelId = video.channelId,
            channelName = video.channelName,
            discoveredUrls = discoveredUrls,
            scannedCountTotal = scannedCountTotal
        )

        val prevProb = existing?.tiktokProbability ?: 0
        val newProb = result.probability ?: 0
        // Keep the strongest verified match if multiple pages are scanned
        if (newProb >= prevProb || existing?.tiktokCheckedAt == null) {
            breakoutAlertDao.updateTikTokResult(
                videoId = video.videoId,
                probability = result.probability,
                matchUrl = result.matchedUrl ?: existing?.tiktokMatchUrl,
                matchTitle = result.matchedTitle ?: existing?.tiktokMatchTitle,
                reason = result.reason,
                checkedAt = result.checkedAtMs
            )
        }
        result
    }

    fun isBuildConfigApiKeyConfigured(): Boolean = apiClient.isBuildConfigKeyConfigured()

    fun isApiKeyConfigured(): Boolean = apiClient.isApiKeyConfigured(cachedCustomApiKey)

    fun getAppSigningIdentity(): Pair<String, String?> {
        val pkg = apiClient.getPackageNameOrNull() ?: context.packageName
        return pkg to apiClient.getSigningSha1ColonFormatted()
    }

    suspend fun saveAndTestApiKey(rawKey: String): VideoStatsResponse = withContext(Dispatchers.IO) {
        val cleaned = MonitorPreferences.normalizeApiKey(rawKey)
        val result = apiClient.testApiKey(cleaned)
        if (result is VideoStatsResponse.Success || result is VideoStatsResponse.QuotaExceeded) {
            preferences.setCustomApiKey(cleaned)
            cachedCustomApiKey = cleaned
        }
        result
    }

    suspend fun clearCustomApiKey() = withContext(Dispatchers.IO) {
        preferences.setCustomApiKey("")
        cachedCustomApiKey = ""
    }

    fun currentUtcNowMs(): Long = rssFetcher.currentUtcNowMs()

    fun observeTotalChannels(): Flow<Int> = channelDao.observeTotalCount()
    fun observeActiveChannels(): Flow<Int> = channelDao.observeActiveCount()
    fun observePausedChannels(): Flow<Int> = channelDao.observePausedCount()
    fun observeInitializedChannels(): Flow<Int> = channelDao.observeInitializedCount()
    suspend fun getUninitializedCount(): Int = channelDao.getUninitializedCount()
    suspend fun getInitializedCount(): Int = channelDao.getInitializedCount()
    suspend fun getLiveCountNow(): Int = videoDao.getLiveCountNow(currentUtcNowMs() - MonitorConstants.SIX_HOURS_MS)
    fun observeCountries(): Flow<List<String>> = channelDao.observeCountries()
    fun observeChannels(query: String, limit: Int): Flow<List<ChannelEntity>> =
        channelDao.observeChannels(query.trim(), limit)
    fun observeMatchingChannelCount(query: String): Flow<Int> =
        channelDao.observeMatchingCount(query.trim())

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeLiveVideos(now: Long): Flow<List<VideoEntity>> {
        val cutoff = now - MonitorConstants.SIX_HOURS_MS
        return videoDao.observeLiveSignature(cutoff).mapLatest {
            val pageSize = 400
            val all = ArrayList<VideoEntity>()
            var offset = 0
            while (offset < 4_000) {
                val page = videoDao.getLiveVideosPage(cutoff, pageSize, offset)
                if (page.isEmpty()) break
                all.addAll(page)
                if (page.size < pageSize) break
                offset += page.size
            }
            all
        }.flowOn(Dispatchers.IO)
    }
    fun observeLiveVideosCount(now: Long): Flow<Int> =
        videoDao.observeLiveCount(now - MonitorConstants.SIX_HOURS_MS)

    fun observeSeenVideoCount(): Flow<Int> = seenVideoDao.observeCount()
    fun observeUploadReports(): Flow<List<UploadReportEntity>> = reportDao.observeRecent()
    val prefsStateFlow = preferences.stateFlow

    suspend fun setChannelPaused(channelId: String, paused: Boolean) {
        channelDao.setPaused(channelId, paused, System.currentTimeMillis())
    }

    suspend fun deleteChannel(channelId: String) {
        channelDao.deleteById(channelId)
    }

    suspend fun ensureLiveWindowBackfillOnce() = withContext(Dispatchers.IO) {
        if (!preferences.isLiveBackfillDone()) {
            channelDao.resetInitializedForBackfill()
            preferences.markLiveBackfillDone()
        }
        if (!preferences.isTimestampFixV2Done()) {
            database.withTransaction {
                videoDao.deleteAllVideos()
                channelDao.resetInitializedForBackfill()
            }
            preferences.markTimestampFixV2Done()
        }
        if (!preferences.isTimestampFixV3Done()) {
            // One-time repair: drop previously unverified live/premiere RSS entries and re-scan
            // with watch-page timestamp verification so only genuinely <6h aired videos appear.
            database.withTransaction {
                videoDao.deleteAllVideos()
                channelDao.resetInitializedForBackfill()
            }
            preferences.markTimestampFixV3Done()
        }
    }

    suspend fun removePakistaniChannelsOnce(): Int = withContext(Dispatchers.IO) {
        if (preferences.isPakistaniChannelsRemoved()) return@withContext 0

        val removedIds = runCatching {
            context.assets.open("removed_pakistani_ids.txt").bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
            }
        }.getOrDefault(emptyList())

        var deletedChannels = 0
        database.withTransaction {
            deletedChannels += channelDao.deletePakistaniChannels()
            videoDao.deletePakistaniVideos()
            breakoutAlertDao.deletePakistaniAlerts()

            for (chunk in removedIds.chunked(500)) {
                deletedChannels += channelDao.deleteByIds(chunk)
                videoDao.deleteByChannelIds(chunk)
                breakoutAlertDao.deleteByChannelIds(chunk)
            }
        }

        preferences.markPakistaniChannelsRemoved()
        if (deletedChannels > 0) {
            Log.i("MonitorRepository", "Removed $deletedChannels Pakistani channels from local database")
        }
        deletedChannels
    }

    suspend fun removeNonReligious6kOnce(): Int = withContext(Dispatchers.IO) {
        if (preferences.isNonReligious6kRemoved()) return@withContext 0

        val removedIds = runCatching {
            context.assets.open("removed_non_religious_ids.txt").bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
            }
        }.getOrDefault(emptyList())

        var deletedChannels = 0
        database.withTransaction {
            for (chunk in removedIds.chunked(500)) {
                deletedChannels += channelDao.deleteByIds(chunk)
                videoDao.deleteByChannelIds(chunk)
                breakoutAlertDao.deleteByChannelIds(chunk)
            }
        }

        preferences.markNonReligious6kRemoved()
        if (deletedChannels > 0) {
            Log.i("MonitorRepository", "Removed $deletedChannels non-religious/foreign channels from local database")
        }
        deletedChannels
    }

    suspend fun removeNonReligious2731Once(): Int = withContext(Dispatchers.IO) {
        if (preferences.isNonReligious2731Removed()) return@withContext 0

        val removedIds = runCatching {
            context.assets.open("removed_non_religious_2731_ids.txt").bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
            }
        }.getOrDefault(emptyList())

        var deletedChannels = 0
        database.withTransaction {
            for (chunk in removedIds.chunked(500)) {
                deletedChannels += channelDao.deleteByIds(chunk)
                videoDao.deleteByChannelIds(chunk)
                breakoutAlertDao.deleteByChannelIds(chunk)
            }
        }

        preferences.markNonReligious2731Removed()
        if (deletedChannels > 0) {
            Log.i("MonitorRepository", "Removed $deletedChannels RSS-verified non-Islamic channels from local database")
        }
        deletedChannels
    }

    suspend fun importBundledAssetsIfNeeded(
        onProgress: (UploadProgress) -> Unit = {}
    ): UploadResult? = withContext(Dispatchers.IO) {
        importMutex.withLock {
            val available = runCatching { context.assets.list("")?.toSet().orEmpty() }.getOrDefault(emptySet())
            if (channelDao.getTotalCount() == 0) {
                preferences.clearBundledAssetsImported()
            }
            val alreadyImported = preferences.getImportedBundledAssets(BUNDLED_LEGACY_ASSET_FILES)
            val pendingNames = BUNDLED_ASSET_FILES.filter { it in available && it !in alreadyImported }
            if (pendingNames.isEmpty()) return@withContext null

            val sources = pendingNames.map { assetName ->
                assetName to { runCatching { context.assets.open(assetName) }.getOrNull() }
            }
            val result = importSourcesLocked(sources, onProgress)
            if (result.addedCount > 0 || result.updatedCount > 0) {
                preferences.markBundledAssetsImported(
                    importedNow = pendingNames,
                    legacyAssets = BUNDLED_LEGACY_ASSET_FILES
                )
            }
            result
        }
    }

    suspend fun restoreBundledAssets(
        onProgress: (UploadProgress) -> Unit = {}
    ): UploadResult = withContext(Dispatchers.IO) {
        importMutex.withLock {
            preferences.clearBundledAssetsImported()
            val available = runCatching { context.assets.list("")?.toSet().orEmpty() }.getOrDefault(emptySet())
            val names = BUNDLED_ASSET_FILES.filter { it in available }
            val sources = names.map { assetName ->
                assetName to { runCatching { context.assets.open(assetName) }.getOrNull() }
            }
            val result = importSourcesLocked(sources, onProgress)
            if (result.addedCount > 0 || result.updatedCount > 0) {
                preferences.markBundledAssetsImported(
                    importedNow = names,
                    legacyAssets = BUNDLED_LEGACY_ASSET_FILES
                )
            }
            result
        }
    }

    suspend fun importFiles(
        uris: List<Uri>,
        onProgress: (UploadProgress) -> Unit
    ): UploadResult = withContext(Dispatchers.IO) {
        importMutex.withLock {
            val resolver = context.contentResolver
            val sources = uris.map { uri ->
                val displayName = resolveFileName(uri)
                displayName to { resolver.openInputStream(uri) }
            }
            importSourcesLocked(sources, onProgress)
        }
    }

    private suspend fun importSourcesLocked(
        sources: List<Pair<String, () -> InputStream?>>,
        onProgress: (UploadProgress) -> Unit
    ): UploadResult {
        var totalAdded = 0
        var totalUpdated = 0
        var totalRejected = 0
        val reasons = linkedMapOf<String, Int>()
        val fileNames = mutableListOf<String>()

        var processedTotal = 0
        val chunk = ArrayList<ParsedChannelRecord>(MonitorConstants.IMPORT_CHUNK_SIZE)

        suspend fun flushChunk() {
            if (chunk.isEmpty()) return
            val result = upsertChunk(chunk)
            totalAdded += result.first
            totalUpdated += result.second
            chunk.clear()
        }

        for ((displayName, openStream) in sources) {
            fileNames.add(displayName)
            openStream()?.use { stream ->
                ChannelFileParser.parseStream(stream, displayName) { record ->
                    processedTotal++
                    if (record.rejectionReason != null) {
                        totalRejected++
                        reasons[record.rejectionReason] = (reasons[record.rejectionReason] ?: 0) + 1
                    } else {
                        chunk.add(record)
                        if (chunk.size >= MonitorConstants.IMPORT_CHUNK_SIZE) {
                            flushChunk()
                        }
                    }
                    if (processedTotal % 200 == 0) {
                        onProgress(UploadProgress(displayName, processedTotal))
                    }
                }
            } ?: run {
                totalRejected++
                val key = "تعذّر فتح الملف: $displayName"
                reasons[key] = (reasons[key] ?: 0) + 1
            }
            onProgress(UploadProgress(displayName, processedTotal))
        }
        flushChunk()

        val joinedNames = fileNames.joinToString("، ")
        val reasonsSummary = reasons.entries.joinToString("\n") { "• ${it.key}: ${it.value}" }
        reportDao.insert(
            UploadReportEntity(
                timestamp = System.currentTimeMillis(),
                fileNames = joinedNames,
                addedCount = totalAdded,
                updatedCount = totalUpdated,
                rejectedCount = totalRejected,
                reasonsSummary = reasonsSummary
            )
        )

        return UploadResult(
            fileNames = joinedNames,
            addedCount = totalAdded,
            updatedCount = totalUpdated,
            rejectedCount = totalRejected,
            reasons = reasons
        )
    }

    private suspend fun upsertChunk(records: List<ParsedChannelRecord>): Pair<Int, Int> {
        val now = System.currentTimeMillis()
        // Deduplicate within this chunk while preserving the richest/latest metadata
        val mergedById = LinkedHashMap<String, ParsedChannelRecord>(records.size)
        var intraChunkUpdates = 0
        for (r in records) {
            val id = r.channelId ?: continue
            val prev = mergedById[id]
            if (prev != null) {
                intraChunkUpdates++
                mergedById[id] = ParsedChannelRecord(
                    channelId = id,
                    name = r.name ?: prev.name,
                    subs = r.subs ?: prev.subs,
                    videos = r.videos ?: prev.videos,
                    country = r.country ?: prev.country,
                    joined = r.joined ?: prev.joined,
                    desc = r.desc ?: prev.desc,
                    tier = r.tier ?: prev.tier
                )
            } else {
                mergedById[id] = r
            }
        }

        val ids = mergedById.keys.toList()
        val existingMap = HashMap<String, ChannelEntity>(ids.size)
        for (idChunk in ids.chunked(200)) {
            for (ch in channelDao.getByIds(idChunk)) {
                existingMap[ch.channelId] = ch
            }
        }
        val toInsert = ArrayList<ChannelEntity>()
        val toUpdate = ArrayList<ChannelEntity>()

        for ((id, rec) in mergedById) {
            val existing = existingMap[id]
            if (existing == null) {
                toInsert.add(
                    ChannelEntity(
                        channelId = id,
                        name = rec.name ?: id,
                        subs = rec.subs,
                        videos = rec.videos,
                        country = rec.country,
                        joined = rec.joined,
                        desc = rec.desc,
                        isPaused = false,
                        isInitialized = false,
                        lastCheckedAt = 0L,
                        nextCheckAt = 0L,
                        addedAt = now,
                        updatedAt = now,
                        tier = rec.tier ?: 3
                    )
                )
            } else {
                val updated = existing.copy(
                    name = rec.name ?: existing.name,
                    subs = rec.subs ?: existing.subs,
                    videos = rec.videos ?: existing.videos,
                    country = rec.country ?: existing.country,
                    joined = rec.joined ?: existing.joined,
                    desc = rec.desc ?: existing.desc,
                    tier = rec.tier ?: existing.tier,
                    updatedAt = now
                )
                toUpdate.add(updated)
            }
        }

        database.withTransaction {
            if (toInsert.isNotEmpty()) channelDao.insertNew(toInsert)
            if (toUpdate.isNotEmpty()) {
                channelDao.updateExisting(toUpdate)
                for (updated in toUpdate) {
                    videoDao.syncChannelMetadata(
                        channelId = updated.channelId,
                        name = updated.name,
                        subs = updated.subs,
                        country = updated.country
                    )
                }
            }
        }
        return Pair(toInsert.size, toUpdate.size + intraChunkUpdates)
    }

    private data class PollChannelUpdate(
        val channelId: String,
        val checkedAt: Long,
        val nextCheckAt: Long,
        val initialized: Boolean,
        val lastVideoPublishedAt: Long?,
        val activityScore: Int,
        val errors: Int
    )

    private data class FetchedChannelResult(
        val channel: ChannelEntity,
        val checkedAt: Long,
        val items: List<RssVideoItem>?,
        val notModified: Boolean = false,
        val error: Throwable? = null
    )

    private data class CandidateVideo(
        val channel: ChannelEntity,
        val item: RssVideoItem,
        val checkedAt: Long,
        val isBaseline: Boolean,
        val isNewAlert: Boolean,
        val isExistingRefresh: Boolean
    )

    suspend fun pollNextBatch(
        batchSize: Int = MonitorConstants.RSS_BATCH_SIZE,
        onProgressTick: () -> Unit = {}
    ): PollSummary =
        withContext(Dispatchers.IO) {
            if (!pollMutex.tryLock()) {
                return@withContext PollSummary(0, 0, 0, 0, wasBusy = true)
            }
            try {
                val dueChannels = channelDao.getNextDueBatch(System.currentTimeMillis(), batchSize)
                if (dueChannels.isEmpty()) {
                    return@withContext PollSummary(0, 0, 0, 0)
                }
                executePollForChannels(dueChannels, onProgressTick)
            } finally {
                pollMutex.unlock()
            }
        }

    /**
     * Sweeps the next batch of active channels that have NOT yet been checked since [sweepStartedAt],
     * prioritizing uninitialized and most active channels first (ignoring `nextCheckAt` cooldown).
     */
    suspend fun forcePollSweepBatch(
        sweepStartedAt: Long,
        batchSize: Int = MonitorConstants.RSS_BATCH_SIZE,
        onProgressTick: () -> Unit = {}
    ): PollSummary =
        withContext(Dispatchers.IO) {
            if (!forcePollMutex.tryLock()) {
                return@withContext PollSummary(0, 0, 0, 0, wasBusy = true)
            }
            try {
                val batch = channelDao.getNextSweepBatch(sweepStartedAt, batchSize)
                if (batch.isEmpty()) {
                    return@withContext PollSummary(0, 0, 0, 0)
                }
                executePollForChannels(batch, onProgressTick)
            } finally {
                forcePollMutex.unlock()
            }
        }

    /**
     * Immediately polls the most active channels for brand-new recent uploads regardless of
     * `nextCheckAt` cooldown or whether the background poll loop is currently running.
     */
    suspend fun forcePollRecentChannels(
        batchSize: Int = MonitorConstants.RSS_BATCH_SIZE,
        onProgressTick: () -> Unit = {}
    ): PollSummary =
        withContext(Dispatchers.IO) {
            if (!forcePollMutex.tryLock()) {
                return@withContext PollSummary(0, 0, 0, 0, wasBusy = true)
            }
            try {
                val activeChannels = channelDao.getMostActiveForRefresh(batchSize)
                if (activeChannels.isEmpty()) {
                    return@withContext PollSummary(0, 0, 0, 0)
                }
                executePollForChannels(activeChannels, onProgressTick)
            } finally {
                forcePollMutex.unlock()
            }
        }

    /**
     * Ultra-fast, cancellable full-channel RSS scanner across ALL active channels:
     * 1) Lean fixed worker pool of [MonitorConstants.RSS_MAX_CONCURRENT_REQUESTS] (128) coroutines
     *    pulling from an AtomicInteger index (zero 52k coroutine/Deferred allocations, zero Semaphore stalls).
     * 2) Non-blocking OkHttp async enqueue + warm 160-connection pool + 5-min DNS cache + 80k ETag 304 cache.
     * 3) Fast direct `indexOf` Atom XML parser stopping immediately on already-known videoIds.
     * 4) Pipelined async Room commits every 500 channels on a dedicated writer coroutine (zero network stalls,
     *    flat memory footprint, progress persisted incrementally even if cancelled).
     * 5) Pure time-throttled ScanProgress updates (<= 5/sec) so Compose never steals CPU from scanning.
     */
    suspend fun runFullRssScan(
        onProgressTick: () -> Unit = {}
    ): ScanBenchmarkReport = withContext(Dispatchers.IO) {
        if (!pollMutex.tryLock()) {
            return@withContext ScanBenchmarkReport()
        }
        val startedAtMs = System.currentTimeMillis()
        val checkedCounter = AtomicInteger(0)
        val notModifiedCounter = AtomicInteger(0)
        val failureCounter = AtomicInteger(0)
        val newVideosCounter = AtomicInteger(0)
        val lastProgressEmitMs = AtomicLong(0L)
        val sampleErrorRef = java.util.concurrent.atomic.AtomicReference<String?>(null)

        val committedVideosList = ConcurrentLinkedQueue<VideoEntity>()
        val committedAlertVideosList = ConcurrentLinkedQueue<VideoEntity>()

        class ChannelScanResult(
            val updatedChannel: ChannelEntity,
            val newVideos: List<VideoEntity>?,
            val newSeen: List<SeenVideoEntity>?,
            val alertVideos: List<VideoEntity>?
        )

        var targetsSize = 0
        var wasCancelled = false

        val commitChannel = Channel<ChannelScanResult>(capacity = 2_048)

        try {
            removePakistaniChannelsOnce()
            removeNonReligious6kOnce()
            removeNonReligious2731Once()
            val targets = channelDao.getAllActiveChannels()
            targetsSize = targets.size
            if (targets.isEmpty()) {
                _scanProgress.value = ScanProgress(isScanning = false)
                return@withContext ScanBenchmarkReport(timestampMs = startedAtMs)
            }

            Log.i(
                "RssScanBenchmark",
                "BEFORE_SCAN mode=TURBO_POOLED_PIPELINE " +
                    "channels=$targetsSize concurrency=${MonitorConstants.RSS_MAX_CONCURRENT_REQUESTS} " +
                    "connectTimeoutMs=${MonitorConstants.RSS_CONNECT_TIMEOUT_MS} readTimeoutMs=${MonitorConstants.RSS_READ_TIMEOUT_MS}"
            )

            _scanProgress.value = ScanProgress(
                isScanning = true,
                checkedChannels = 0,
                totalChannels = targetsSize,
                startedAtMs = startedAtMs
            )

            // Preload known video IDs ONLY for already-initialized channels (skips uninitialized bulk adds!).
            val initializedIds = ArrayList<String>(targetsSize)
            for (ch in targets) {
                if (ch.isInitialized) {
                    initializedIds.add(ch.channelId)
                }
            }
            val knownIdsByChannel = HashMap<String, HashSet<String>>(initializedIds.size)
            for (chunk in initializedIds.chunked(900)) {
                ensureActive()
                for (entry in seenVideoDao.getExistingByChannels(chunk)) {
                    knownIdsByChannel.getOrPut(entry.channelId) { HashSet(16) }.add(entry.videoId)
                }
                for (entry in videoDao.getExistingByChannels(chunk)) {
                    knownIdsByChannel.getOrPut(entry.channelId) { HashSet(16) }.add(entry.videoId)
                }
            }

            val uploadsWindowStart = rssFetcher.currentUtcNowMs() - MonitorConstants.THIRTY_DAYS_MS
            val nextIndex = AtomicInteger(0)
            val workerCount = targetsSize.coerceAtMost(MonitorConstants.RSS_MAX_CONCURRENT_REQUESTS)

            coroutineScope {
                // Dedicated pipelined Room writer commits batches of 500 channels without stalling network workers.
                val writerJob = launch(Dispatchers.IO) {
                    val chBuf = ArrayList<ChannelEntity>(500)
                    val vidBuf = ArrayList<VideoEntity>(64)
                    val seenBuf = ArrayList<SeenVideoEntity>(2_000)

                    suspend fun flushBuffers() {
                        if (chBuf.isEmpty() && vidBuf.isEmpty() && seenBuf.isEmpty()) return
                        withContext(NonCancellable) {
                            database.withTransaction {
                                if (vidBuf.isNotEmpty()) {
                                    videoDao.insertVideos(vidBuf)
                                }
                                if (seenBuf.isNotEmpty()) {
                                    seenVideoDao.insertAll(seenBuf)
                                }
                                if (chBuf.isNotEmpty()) {
                                    channelDao.updateExisting(chBuf)
                                }
                            }
                        }
                        chBuf.clear()
                        vidBuf.clear()
                        seenBuf.clear()
                    }

                    for (res in commitChannel) {
                        chBuf.add(res.updatedChannel)
                        res.newVideos?.let {
                            vidBuf.addAll(it)
                            committedVideosList.addAll(it)
                        }
                        res.alertVideos?.let { committedAlertVideosList.addAll(it) }
                        res.newSeen?.let { seenBuf.addAll(it) }

                        while (chBuf.size < 500) {
                            val next = commitChannel.tryReceive().getOrNull() ?: break
                            chBuf.add(next.updatedChannel)
                            next.newVideos?.let {
                                vidBuf.addAll(it)
                                committedVideosList.addAll(it)
                            }
                            next.alertVideos?.let { committedAlertVideosList.addAll(it) }
                            next.newSeen?.let { seenBuf.addAll(it) }
                        }

                        if (chBuf.size >= 500 || seenBuf.size >= 4_000) {
                            flushBuffers()
                        }
                    }
                    flushBuffers()
                }

                // Clamp starting concurrency to current ceiling in case constants changed.
                adaptiveConcurrency.updateAndGet { cur -> cur.coerceIn(12, MonitorConstants.RSS_CONCURRENCY) }

                val retryQueue1 = ConcurrentLinkedQueue<ChannelEntity>()
                val retryQueue2 = ConcurrentLinkedQueue<ChannelEntity>()

                suspend fun processOneChannel(
                    channel: ChannelEntity,
                    retrySink: ConcurrentLinkedQueue<ChannelEntity>?,
                    extraSpacingMs: Long = 0L
                ) {
                    val waitMs = reserveRssDispatchWaitMs(extraSpacingMs)
                    if (waitMs > 0L) delay(waitMs)

                    val knownIds = if (channel.isInitialized) {
                        knownIdsByChannel[channel.channelId].orEmpty()
                    } else {
                        emptySet()
                    }

                    val result = try {
                        rssFetcher.fetchFeed(
                            channelId = channel.channelId,
                            allowNotModified = channel.isInitialized,
                            etag = channel.etag,
                            lastModified = channel.lastModified,
                            knownVideoIds = knownIds,
                            uploadsWindowStartMs = uploadsWindowStart
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }

                    val checkedAtUtc = rssFetcher.currentUtcNowMs()
                    val localNow = System.currentTimeMillis()
                    val outcome = result.getOrNull()
                    val err = result.exceptionOrNull()

                    val commitItem = if (outcome != null) {
                        onRssSuccess()
                        if (outcome.notModified) {
                            notModifiedCounter.incrementAndGet()
                            val decayedUploads = if (
                                channel.lastVideoPublishedAt != null &&
                                channel.lastVideoPublishedAt < uploadsWindowStart
                            ) {
                                0
                            } else {
                                channel.uploadsLast30Days
                            }
                            ChannelScanResult(
                                updatedChannel = channel.copy(
                                    isInitialized = true,
                                    lastCheckedAt = localNow,
                                    nextCheckAt = localNow,
                                    consecutiveErrors = 0,
                                    uploadsLast30Days = decayedUploads,
                                    etag = outcome.etag ?: channel.etag,
                                    lastModified = outcome.lastModified ?: channel.lastModified,
                                    updatedAt = localNow
                                ),
                                newVideos = null,
                                newSeen = null,
                                alertVideos = null
                            )
                        } else {
                            val items = outcome.items
                            val cutoff = checkedAtUtc - MonitorConstants.SIX_HOURS_MS
                            val maxFuture = checkedAtUtc + 5L * 60_000L
                            var latestPubVal = channel.lastVideoPublishedAt ?: 0L
                            for (it in items) {
                                if (it.publishedAt > latestPubVal) latestPubVal = it.publishedAt
                            }
                            val latestPub = latestPubVal.takeIf { it > 0L }

                            val uploads30d = if (!channel.isInitialized) {
                                outcome.recentUploadsCount
                            } else {
                                val prevCount = if (
                                    channel.lastVideoPublishedAt != null &&
                                    channel.lastVideoPublishedAt < uploadsWindowStart
                                ) {
                                    0
                                } else {
                                    channel.uploadsLast30Days
                                }
                                (prevCount + outcome.recentUploadsCount).coerceAtLeast(outcome.recentUploadsCount)
                            }
                            val activityScore = when {
                                uploads30d >= 8 -> 3
                                uploads30d >= 2 -> 2
                                else -> 1
                            }

                            var seenList: ArrayList<SeenVideoEntity>? = null
                            var vidList: ArrayList<VideoEntity>? = null
                            var alertList: ArrayList<VideoEntity>? = null
                            var channelNewCount = 0

                            for (item in items) {
                                if (item.videoId in knownIds) continue
                                if (seenList == null) seenList = ArrayList(items.size)
                                seenList.add(
                                    SeenVideoEntity(
                                        videoId = item.videoId,
                                        channelId = channel.channelId,
                                        seenAt = checkedAtUtc
                                    )
                                )
                                if (item.publishedAt > cutoff && item.publishedAt <= maxFuture) {
                                    val entity = buildVideoEntity(
                                        channel = channel,
                                        item = item,
                                        discoveredAt = checkedAtUtc
                                    )
                                    if (vidList == null) vidList = ArrayList(4)
                                    vidList.add(entity)
                                    if (channel.isInitialized) {
                                        if (alertList == null) alertList = ArrayList(4)
                                        alertList.add(entity)
                                    }
                                    channelNewCount++
                                }
                            }
                            if (channelNewCount > 0) {
                                newVideosCounter.addAndGet(channelNewCount)
                            }

                            ChannelScanResult(
                                updatedChannel = channel.copy(
                                    isInitialized = true,
                                    lastCheckedAt = localNow,
                                    nextCheckAt = localNow,
                                    lastVideoPublishedAt = latestPub,
                                    activityScore = activityScore,
                                    consecutiveErrors = 0,
                                    etag = outcome.etag ?: channel.etag,
                                    lastModified = outcome.lastModified ?: channel.lastModified,
                                    uploadsLast30Days = uploads30d,
                                    updatedAt = localNow
                                ),
                                newVideos = vidList,
                                newSeen = seenList,
                                alertVideos = alertList
                            )
                        }
                    } else {
                        val is429 = err is RssHttpException && err.code == 429
                        if (is429) {
                            onRssRateLimited((err as RssHttpException).retryAfterMs)
                        }
                        val isRetryable = is429 || err is IOException ||
                            (err is RssHttpException && err.code in 500..599)
                        if (isRetryable && retrySink != null) {
                            // Re-queue for automatic recovery instead of skipping this channel!
                            retrySink.add(channel)
                            return
                        }

                        failureCounter.incrementAndGet()
                        val errMsg = err?.message?.takeIf { it.isNotBlank() }
                            ?: err?.javaClass?.simpleName
                            ?: "RSS error"
                        sampleErrorRef.compareAndSet(null, errMsg)
                        val nextErrors = channel.consecutiveErrors + 1
                        val backoff = if (is429) {
                            ((err as RssHttpException).retryAfterMs ?: (3L * 60_000L * nextErrors.coerceAtMost(3)))
                                .coerceAtMost(15L * 60_000L)
                        } else {
                            (MonitorConstants.TIER_1_INTERVAL_MS * nextErrors.coerceAtMost(3))
                                .coerceAtMost(MonitorConstants.TIER_2_INTERVAL_MS)
                        }
                        ChannelScanResult(
                            updatedChannel = channel.copy(
                                lastCheckedAt = localNow,
                                nextCheckAt = localNow + backoff,
                                consecutiveErrors = nextErrors,
                                updatedAt = localNow
                            ),
                            newVideos = null,
                            newSeen = null,
                            alertVideos = null
                        )
                    }

                    commitChannel.send(commitItem)

                    val checkedNow = checkedCounter.incrementAndGet()
                    val nowTick = System.currentTimeMillis()
                    val prevTick = lastProgressEmitMs.get()
                    if (checkedNow == targetsSize || (nowTick - prevTick) >= 200L) {
                        if (lastProgressEmitMs.compareAndSet(prevTick, nowTick) || checkedNow == targetsSize) {
                            val elapsed = (nowTick - startedAtMs).coerceAtLeast(1L)
                            val rps = checkedNow.toDouble() / (elapsed / 1000.0)
                            val remaining = if (checkedNow >= 5) {
                                ((targetsSize - checkedNow).toDouble() * elapsed / checkedNow)
                                    .toLong()
                                    .coerceAtLeast(0L)
                            } else {
                                null
                            }
                            _scanProgress.value = ScanProgress(
                                isScanning = true,
                                checkedChannels = checkedNow,
                                totalChannels = targetsSize,
                                newVideosFound = newVideosCounter.get(),
                                notModifiedCount = notModifiedCounter.get(),
                                failureCount = failureCounter.get(),
                                startedAtMs = startedAtMs,
                                elapsedMs = elapsed,
                                estimatedRemainingMs = remaining,
                                requestsPerSecond = rps
                            )
                        }
                    }
                }

                // Pass 1: Adaptive AIMD fixed worker pool (throttles automatically on HTTP 429).
                val workers = List(workerCount) { workerIdx ->
                    launch {
                        while (true) {
                            ensureActive()
                            while (workerIdx >= adaptiveConcurrency.get()) {
                                ensureActive()
                                delay(25L)
                            }
                            val idx = nextIndex.getAndIncrement()
                            if (idx >= targetsSize) break
                            processOneChannel(targets[idx], retrySink = retryQueue1)
                        }
                    }
                }
                workers.joinAll()

                // Pass 2: Gentle automatic retry for any HTTP 429 / transient IOException channels.
                if (retryQueue1.isNotEmpty()) {
                    Log.i("RssScanBenchmark", "RETRY_PASS_1 count=${retryQueue1.size}")
                    delay(1_800L)
                    val retryWorkers1 = List(minOf(16, retryQueue1.size)) {
                        launch {
                            while (true) {
                                ensureActive()
                                val ch = retryQueue1.poll() ?: break
                                processOneChannel(ch, retrySink = retryQueue2, extraSpacingMs = 35L)
                            }
                        }
                    }
                    retryWorkers1.joinAll()
                }

                // Pass 3: Final slow retry for stubborn HTTP 429 channels.
                if (retryQueue2.isNotEmpty()) {
                    Log.i("RssScanBenchmark", "RETRY_PASS_2 count=${retryQueue2.size}")
                    delay(4_000L)
                    val retryWorkers2 = List(minOf(8, retryQueue2.size)) {
                        launch {
                            while (true) {
                                ensureActive()
                                val ch = retryQueue2.poll() ?: break
                                processOneChannel(ch, retrySink = null, extraSpacingMs = 80L)
                            }
                        }
                    }
                    retryWorkers2.joinAll()
                }

                commitChannel.close()
                writerJob.join()
            }
        } catch (ce: CancellationException) {
            wasCancelled = true
            commitChannel.close()
            throw ce
        } finally {
            commitChannel.close()
            withContext(NonCancellable) {
                val finishedAtMs = System.currentTimeMillis()
                val durationMs = (finishedAtMs - startedAtMs).coerceAtLeast(1L)
                val requestsSent = checkedCounter.get()
                val notModCount = notModifiedCounter.get()
                val failures = failureCounter.get()
                val foundVideos = committedVideosList.toList()
                val alertVideos = committedAlertVideosList.toList()
                val rps = requestsSent.toDouble() / (durationMs / 1000.0)

                preferences.recordPollBatch(
                    checkedCount = requestsSent,
                    newVideosCount = foundVideos.size,
                    errorCount = failures,
                    sampleError = sampleErrorRef.get(),
                    timestamp = finishedAtMs
                )
                preferences.recordScanBenchmark(
                    durationMs = durationMs,
                    totalChannels = targetsSize,
                    requestsPerSecond = rps,
                    notModifiedCount = notModCount,
                    failureCount = failures,
                    newVideosFound = foundVideos.size
                )

                Log.i(
                    "RssScanBenchmark",
                    "AFTER_SCAN durationMs=$durationMs durationSec=${String.format(Locale.US, "%.2f", durationMs / 1000.0)} " +
                        "checked=$requestsSent/$targetsSize reqPerSec=${String.format(Locale.US, "%.2f", rps)} " +
                        "http304=$notModCount failures=$failures newVideos=${foundVideos.size} cancelled=$wasCancelled"
                )

                _scanProgress.value = ScanProgress(isScanning = false)
                onProgressTick()

                if (!wasCancelled && foundVideos.isNotEmpty()) {
                    val insertedIds = foundVideos.map { it.videoId }
                    verifyScope.launch {
                        var notifiedCount = 0
                        for (video in alertVideos) {
                            if (notifiedCount >= 10) break
                            notificationHelper.notifyNewVideo(video)
                            notifiedCount++
                        }
                        for (video in foundVideos) {
                            checkAndTriggerBreakoutAlarm(video)
                        }
                        if (apiClient.isApiKeyConfigured(preferences.getSnapshot().customApiKey)) {
                            refreshStatsForIds(insertedIds)
                        }
                        onProgressTick()
                    }
                }
            }
            pollMutex.unlock()
        }

        val endMs = System.currentTimeMillis()
        val durationMs = (endMs - startedAtMs).coerceAtLeast(1L)
        val requestsSent = checkedCounter.get()
        ScanBenchmarkReport(
            totalChannels = targetsSize,
            requestsSent = requestsSent,
            notModifiedCount = notModifiedCounter.get(),
            failureCount = failureCounter.get(),
            newVideosFound = newVideosCounter.get(),
            durationMs = durationMs,
            requestsPerSecond = requestsSent.toDouble() / (durationMs / 1000.0),
            timestampMs = endMs,
            wasCancelled = wasCancelled
        )
    }

    /**
     * Continuous, zero-stall streaming sweep across all active (or only due) channels.
     * Eliminates per-batch tail-latency stalls, pipelines Room commits and Watch-Page HTML verification
     * asynchronously, and isolates any transient 429/IO retries into a gentle side queue.
     */
    suspend fun runStreamingSweep(
        onlyDue: Boolean,
        shouldStop: () -> Boolean = { false },
        onProgressTick: () -> Unit = {},
        onBatchCommitted: (checkedTotal: Int, errorsTotal: Int, hitRateLimit: Boolean) -> Unit = { _, _, _ -> }
    ): PollSummary = withContext(Dispatchers.IO) {
        val lock = if (onlyDue) pollMutex else forcePollMutex
        if (!lock.tryLock()) {
            return@withContext PollSummary(0, 0, 0, 0, wasBusy = true)
        }
        try {
            var totalChecked = 0
            var totalInitialized = 0
            var totalErrors = 0
            var anyRateLimit = false
            var firstSampleError: String? = null

            coroutineScope {
                val workQueue = Channel<ChannelEntity>(capacity = 512)
                val retryQueue = Channel<ChannelEntity>(capacity = Channel.UNLIMITED)
                val completedQueue = Channel<FetchedChannelResult>(capacity = Channel.UNLIMITED)

                val feederJob = launch {
                    try {
                        var afterId = ""
                        while (!shouldStop()) {
                            val page = channelDao.getUninitializedActivePageAfter(afterId, 1_500)
                            if (page.isEmpty()) break
                            for (ch in page) {
                                if (shouldStop()) break
                                workQueue.send(ch)
                                afterId = ch.channelId
                            }
                        }

                        val nowSnapshot = System.currentTimeMillis()
                        afterId = ""
                        while (!shouldStop()) {
                            val page = if (onlyDue) {
                                channelDao.getDuePageAfter(nowSnapshot, afterId, 3_000)
                            } else {
                                channelDao.getInitializedActivePageAfter(afterId, 3_000)
                            }
                            if (page.isEmpty()) break
                            for (ch in page) {
                                if (shouldStop()) break
                                workQueue.send(ch)
                                afterId = ch.channelId
                            }
                        }
                    } finally {
                        workQueue.close()
                    }
                }

                val workersJob = launch {
                    val workers = (0 until MonitorConstants.RSS_CONCURRENCY).map { idx ->
                        async {
                            for (channel in workQueue) {
                                if (shouldStop()) continue
                                while (idx >= adaptiveConcurrency.get() && !shouldStop()) {
                                    delay(15L)
                                }
                                if (shouldStop()) continue

                                val waitMs = reserveRssDispatchWaitMs()
                                if (waitMs > 0L) delay(waitMs)

                                val nowUtcApprox = rssFetcher.currentUtcNowMs()
                                val allow304 = channel.isInitialized &&
                                    (channel.lastVideoPublishedAt == null || (nowUtcApprox - channel.lastVideoPublishedAt) > MonitorConstants.SIX_HOURS_MS)
                                val res = rssFetcher.fetchFeed(channel.channelId, allowNotModified = allow304)
                                val checkedAt = rssFetcher.currentUtcNowMs()
                                val outcome = res.getOrNull()
                                val err = res.exceptionOrNull()

                                if (outcome != null) {
                                    onRssSuccess()
                                    completedQueue.trySend(
                                        FetchedChannelResult(
                                            channel = channel,
                                            checkedAt = checkedAt,
                                            items = outcome.items,
                                            notModified = outcome.notModified,
                                            error = null
                                        )
                                    )
                                } else if ((err is RssHttpException && err.code == 429) || err is IOException) {
                                    if (err is RssHttpException && err.code == 429) {
                                        onRssRateLimited(err.retryAfterMs)
                                    }
                                    retryQueue.trySend(channel)
                                } else {
                                    completedQueue.trySend(
                                        FetchedChannelResult(
                                            channel = channel,
                                            checkedAt = checkedAt,
                                            items = null,
                                            notModified = false,
                                            error = err
                                        )
                                    )
                                }
                            }
                        }
                    }
                    workers.awaitAll()
                    retryQueue.close()
                }

                val retryJob = launch {
                    val retryWorkers = List(12) {
                        async {
                            for (channel in retryQueue) {
                                if (shouldStop()) continue
                                val waitMs = reserveRssDispatchWaitMs(extraSpacingMs = 20L)
                                delay(maxOf(waitMs, 300L))
                                val nowUtcApprox = rssFetcher.currentUtcNowMs()
                                val allow304 = channel.isInitialized &&
                                    (channel.lastVideoPublishedAt == null || (nowUtcApprox - channel.lastVideoPublishedAt) > MonitorConstants.SIX_HOURS_MS)
                                var res = rssFetcher.fetchFeed(channel.channelId, allowNotModified = allow304)
                                var checkedAt = rssFetcher.currentUtcNowMs()
                                var outcome = res.getOrNull()
                                var err = res.exceptionOrNull()

                                if (outcome == null && err is RssHttpException && err.code == 429 && !shouldStop()) {
                                    onRssRateLimited(err.retryAfterMs)
                                    delay(1_800L)
                                    res = rssFetcher.fetchFeed(channel.channelId, allowNotModified = allow304)
                                    checkedAt = rssFetcher.currentUtcNowMs()
                                    outcome = res.getOrNull()
                                    err = res.exceptionOrNull()
                                }

                                if (outcome != null) {
                                    onRssSuccess()
                                    completedQueue.trySend(
                                        FetchedChannelResult(
                                            channel = channel,
                                            checkedAt = checkedAt,
                                            items = outcome.items,
                                            notModified = outcome.notModified,
                                            error = null
                                        )
                                    )
                                } else {
                                    if (err is RssHttpException && err.code == 429) {
                                        onRssRateLimited(err.retryAfterMs)
                                    }
                                    completedQueue.trySend(
                                        FetchedChannelResult(
                                            channel = channel,
                                            checkedAt = checkedAt,
                                            items = null,
                                            notModified = false,
                                            error = err
                                        )
                                    )
                                }
                            }
                        }
                    }
                    retryWorkers.awaitAll()
                    completedQueue.close()
                }

                val collectorJob = launch {
                    val buffer = ArrayList<FetchedChannelResult>(500)
                    for (item in completedQueue) {
                        buffer.add(item)
                        while (buffer.size < 500) {
                            val next = completedQueue.tryReceive().getOrNull() ?: break
                            buffer.add(next)
                        }
                        if (buffer.size >= 400) {
                            val chunkSummary = commitFetchedChunk(buffer, onProgressTick)
                            totalChecked += chunkSummary.checkedChannels
                            totalInitialized += chunkSummary.initializedChannels
                            totalErrors += chunkSummary.errors
                            if (chunkSummary.hitRateLimit) anyRateLimit = true
                            if (firstSampleError == null) firstSampleError = chunkSummary.sampleError
                            buffer.clear()
                            onBatchCommitted(totalChecked, totalErrors, anyRateLimit)
                        }
                    }
                    if (buffer.isNotEmpty()) {
                        val chunkSummary = commitFetchedChunk(buffer, onProgressTick)
                        totalChecked += chunkSummary.checkedChannels
                        totalInitialized += chunkSummary.initializedChannels
                        totalErrors += chunkSummary.errors
                        if (chunkSummary.hitRateLimit) anyRateLimit = true
                        if (firstSampleError == null) firstSampleError = chunkSummary.sampleError
                        buffer.clear()
                        onBatchCommitted(totalChecked, totalErrors, anyRateLimit)
                    }
                }

                feederJob.join()
                workersJob.join()
                retryJob.join()
                collectorJob.join()
            }

            PollSummary(
                checkedChannels = totalChecked,
                initializedChannels = totalInitialized,
                newVideosFound = 0,
                errors = totalErrors,
                wasBusy = false,
                hitRateLimit = anyRateLimit,
                sampleError = firstSampleError
            )
        } finally {
            lock.unlock()
        }
    }

    private suspend fun fetchAdaptiveBatch(
        channels: List<ChannelEntity>,
        maxWorkersOverride: Int? = null,
        extraSpacingMs: Long = 0L
    ): List<FetchedChannelResult> = coroutineScope {
        if (channels.isEmpty()) return@coroutineScope emptyList()
        val workerCount = (maxWorkersOverride ?: adaptiveConcurrency.get())
            .coerceIn(1, channels.size.coerceAtMost(MonitorConstants.RSS_CONCURRENCY))
        val queue = Channel<ChannelEntity>(channels.size)
        for (ch in channels) {
            queue.trySend(ch)
        }
        queue.close()

        val results = java.util.Collections.synchronizedList(ArrayList<FetchedChannelResult>(channels.size))
        val workers = List(workerCount) {
            async {
                for (channel in queue) {
                    val waitMs = reserveRssDispatchWaitMs(extraSpacingMs)
                    if (waitMs > 0L) delay(waitMs)
                    val nowUtcApprox = rssFetcher.currentUtcNowMs()
                    val allow304 = channel.isInitialized &&
                        (channel.lastVideoPublishedAt == null || (nowUtcApprox - channel.lastVideoPublishedAt) > MonitorConstants.SIX_HOURS_MS)
                    val res = rssFetcher.fetchFeed(channel.channelId, allowNotModified = allow304)
                    val checkedAt = rssFetcher.currentUtcNowMs()
                    val outcome = res.getOrNull()
                    val err = res.exceptionOrNull()
                    if (outcome != null) {
                        onRssSuccess()
                        results.add(
                            FetchedChannelResult(
                                channel = channel,
                                checkedAt = checkedAt,
                                items = outcome.items,
                                notModified = outcome.notModified,
                                error = null
                            )
                        )
                    } else {
                        if (err is RssHttpException && err.code == 429) {
                            onRssRateLimited(err.retryAfterMs)
                        }
                        results.add(
                            FetchedChannelResult(
                                channel = channel,
                                checkedAt = checkedAt,
                                items = null,
                                notModified = false,
                                error = err
                            )
                        )
                    }
                }
            }
        }
        workers.awaitAll()
        results.toList()
    }

    private suspend fun executePollForChannels(
        dueChannels: List<ChannelEntity>,
        onProgressTick: () -> Unit
    ): PollSummary = coroutineScope {
        // Step 1: Adaptive, smoothly paced parallel RSS fetch + gentle automatic retries on 429/transient errors
        var resultsMap = fetchAdaptiveBatch(dueChannels)
            .associateBy { it.channel.channelId }
            .toMutableMap()

        val retry1Targets = resultsMap.values
            .filter { it.items == null && (it.error is RssHttpException && it.error.code == 429 || it.error is IOException) }
            .map { it.channel }
        if (retry1Targets.isNotEmpty()) {
            delay(300L)
            val retried1 = fetchAdaptiveBatch(
                channels = retry1Targets,
                maxWorkersOverride = minOf(20, adaptiveConcurrency.get()),
                extraSpacingMs = 15L
            )
            for (r in retried1) {
                resultsMap[r.channel.channelId] = r
            }
        }

        val retry2Targets = resultsMap.values
            .filter { it.items == null && it.error is RssHttpException && it.error.code == 429 }
            .map { it.channel }
        if (retry2Targets.isNotEmpty()) {
            delay(1_800L)
            val retried2 = fetchAdaptiveBatch(
                channels = retry2Targets,
                maxWorkersOverride = 10,
                extraSpacingMs = 45L
            )
            for (r in retried2) {
                resultsMap[r.channel.channelId] = r
            }
        }

        val fetchedResults = dueChannels.mapNotNull { resultsMap[it.channelId] }
        commitFetchedChunk(fetchedResults, onProgressTick)
    }

    private suspend fun commitFetchedChunk(
        fetchedResults: List<FetchedChannelResult>,
        onProgressTick: () -> Unit
    ): PollSummary {
        if (fetchedResults.isEmpty()) return PollSummary(0, 0, 0, 0)

        // Step 2: Prepare all candidate checks & state updates in memory
        val seenToInsert = ArrayList<SeenVideoEntity>(fetchedResults.size * 4)
        val candidates = ArrayList<CandidateVideo>()
        val stateUpdates = ArrayList<PollChannelUpdate>(fetchedResults.size)

        // Batch lookup already-seen video IDs for already-initialized channels with modified feeds
        val initializedCandidateIds = fetchedResults
            .asSequence()
            .filter { it.channel.isInitialized && !it.notModified && !it.items.isNullOrEmpty() }
            .flatMap { it.items!!.asSequence().map { item -> item.videoId } }
            .distinct()
            .toList()
        val existingSeenSet = HashSet<String>()
        for (idChunk in initializedCandidateIds.chunked(900)) {
            existingSeenSet.addAll(seenVideoDao.filterExisting(idChunk))
        }

        var initializedCount = 0
        var errorCount = 0
        var hitRateLimit = false
        var sampleError: String? = null

        for (entry in fetchedResults) {
            val channel = entry.channel
            val checkedAt = entry.checkedAt
            val items = entry.items
            if (items == null) {
                val ex = entry.error
                val is429 = ex is RssHttpException && ex.code == 429
                if (is429) {
                    hitRateLimit = true
                }
                val errMsg = if (is429) {
                    "تقييد مؤقت من يوتيوب (429) — جارٍ التهدئة تلقائياً"
                } else {
                    ex?.message?.takeIf { it.isNotBlank() } ?: ex?.javaClass?.simpleName ?: "RSS error"
                }
                val nextErrors = channel.consecutiveErrors + 1
                val localNow = System.currentTimeMillis()
                val backoff = if (is429) {
                    (3L * 60_000L * nextErrors.coerceAtMost(3)).coerceAtMost(15L * 60_000L)
                } else {
                    (MonitorConstants.ACTIVE_INTERVAL_MS * nextErrors.coerceAtMost(2))
                        .coerceAtMost(MonitorConstants.THIRTY_MINUTES_MS)
                }
                stateUpdates.add(
                    PollChannelUpdate(
                        channelId = channel.channelId,
                        checkedAt = localNow,
                        nextCheckAt = localNow + backoff,
                        initialized = channel.isInitialized,
                        lastVideoPublishedAt = channel.lastVideoPublishedAt,
                        activityScore = channel.activityScore,
                        errors = nextErrors
                    )
                )
                errorCount++
                if (sampleError == null) sampleError = errMsg
                continue
            }

            if (entry.notModified) {
                val localNow = System.currentTimeMillis()
                val latestPub = channel.lastVideoPublishedAt
                val isActive = latestPub != null && (checkedAt - latestPub) < 7L * 24L * 3600L * 1000L
                val nextInterval = if (isActive) {
                    MonitorConstants.ACTIVE_INTERVAL_MS
                } else {
                    when (channel.tier) {
                        4 -> MonitorConstants.TIER_4_INTERVAL_MS
                        5 -> MonitorConstants.TIER_5_INTERVAL_MS
                        else -> MonitorConstants.DORMANT_INTERVAL_MS
                    }
                }
                val activityScore = when {
                    latestPub != null && (checkedAt - latestPub) < 24L * 3600L * 1000L -> 3
                    isActive -> 2
                    else -> 1
                }
                stateUpdates.add(
                    PollChannelUpdate(
                        channelId = channel.channelId,
                        checkedAt = localNow,
                        nextCheckAt = localNow + nextInterval,
                        initialized = true,
                        lastVideoPublishedAt = latestPub,
                        activityScore = activityScore,
                        errors = 0
                    )
                )
                continue
            }

            val latestPub = items.maxOfOrNull { it.publishedAt } ?: channel.lastVideoPublishedAt
            val isActive = latestPub != null && (checkedAt - latestPub) < 7L * 24L * 3600L * 1000L
            val nextInterval = if (isActive) {
                MonitorConstants.ACTIVE_INTERVAL_MS
            } else {
                when (channel.tier) {
                    4 -> MonitorConstants.TIER_4_INTERVAL_MS
                    5 -> MonitorConstants.TIER_5_INTERVAL_MS
                    else -> MonitorConstants.DORMANT_INTERVAL_MS
                }
            }
            val activityScore = when {
                latestPub != null && (checkedAt - latestPub) < 24L * 3600L * 1000L -> 3
                isActive -> 2
                else -> 1
            }
            val localNow = System.currentTimeMillis()
            val cutoff = checkedAt - MonitorConstants.SIX_HOURS_MS
            val maxFuture = checkedAt + 5L * 60_000L

            if (!channel.isInitialized) {
                if (items.isNotEmpty()) {
                    for (it in items) {
                        val inWindow = it.publishedAt > cutoff && it.publishedAt <= maxFuture
                        if (inWindow) {
                            candidates.add(
                                CandidateVideo(
                                    channel = channel,
                                    item = it,
                                    checkedAt = checkedAt,
                                    isBaseline = true,
                                    isNewAlert = false,
                                    isExistingRefresh = false
                                )
                            )
                        } else {
                            seenToInsert.add(
                                SeenVideoEntity(
                                    videoId = it.videoId,
                                    channelId = channel.channelId,
                                    seenAt = checkedAt
                                )
                            )
                        }
                    }
                }
                initializedCount++
            } else {
                for (it in items) {
                    val inWindow = it.publishedAt > cutoff && it.publishedAt <= maxFuture
                    if (it.videoId !in existingSeenSet) {
                        existingSeenSet.add(it.videoId)
                        if (inWindow) {
                            candidates.add(
                                CandidateVideo(
                                    channel = channel,
                                    item = it,
                                    checkedAt = checkedAt,
                                    isBaseline = false,
                                    isNewAlert = true,
                                    isExistingRefresh = false
                                )
                            )
                        } else {
                            seenToInsert.add(
                                SeenVideoEntity(
                                    videoId = it.videoId,
                                    channelId = channel.channelId,
                                    seenAt = checkedAt
                                )
                            )
                        }
                    } else if (inWindow) {
                        candidates.add(
                            CandidateVideo(
                                channel = channel,
                                item = it,
                                checkedAt = checkedAt,
                                isBaseline = false,
                                isNewAlert = false,
                                isExistingRefresh = true
                            )
                        )
                    }
                }
            }

            stateUpdates.add(
                PollChannelUpdate(
                    channelId = channel.channelId,
                    checkedAt = localNow,
                    nextCheckAt = localNow + nextInterval,
                    initialized = true,
                    lastVideoPublishedAt = latestPub,
                    activityScore = activityScore,
                    errors = 0
                )
            )
        }

        // Commit non-window seen IDs + channel poll state immediately so progress advances right away
        database.withTransaction {
            if (seenToInsert.isNotEmpty()) {
                for (chunk in seenToInsert.chunked(500)) {
                    seenVideoDao.insertAll(chunk)
                }
            }
            for (u in stateUpdates) {
                channelDao.updatePollState(
                    channelId = u.channelId,
                    checkedAt = u.checkedAt,
                    nextCheckAt = u.nextCheckAt,
                    initialized = u.initialized,
                    lastVideoPublishedAt = u.lastVideoPublishedAt,
                    activityScore = u.activityScore,
                    errors = u.errors
                )
            }
        }

        preferences.recordPollBatch(
            checkedCount = fetchedResults.size,
            newVideosCount = 0,
            errorCount = errorCount,
            sampleError = sampleError,
            timestamp = System.currentTimeMillis()
        )

        // Step 3: Pipeline watch-page verification in background so the next RSS batch starts IMMEDIATELY!
        if (candidates.isNotEmpty()) {
            val prevJob = latestVerifyJob
            val job = verifyScope.launch {
                prevJob?.join()
                verifyChainMutex.withLock {
                    verifyAndCommitCandidates(candidates, onProgressTick)
                }
            }
            latestVerifyJob = job
        }

        return PollSummary(
            checkedChannels = fetchedResults.size,
            initializedChannels = initializedCount,
            newVideosFound = 0,
            errors = errorCount,
            wasBusy = false,
            hitRateLimit = hitRateLimit,
            sampleError = sampleError
        )
    }

    private suspend fun verifyAndCommitCandidates(
        candidates: List<CandidateVideo>,
        onProgressTick: () -> Unit
    ) {
        var totalNewVideosCount = 0
        var notifiedCount = 0
        val newlyInsertedIds = ArrayList<String>()

        val verifySemaphore = Semaphore(16)
        val groupedByVideoId = candidates.groupBy { it.item.videoId }
        val orderedIds = groupedByVideoId.entries
            .sortedByDescending { (_, group) -> group.maxOf { it.item.publishedAt } }
            .map { it.key }
        val videoIdChunks = orderedIds.chunked(35)

        for (idChunk in videoIdChunks) {
            val verifiedMap = coroutineScope {
                idChunk.map { vid ->
                    val rep = groupedByVideoId[vid]!!.first()
                    async {
                        verifySemaphore.withPermit {
                            vid to watchTimeVerifier.verifyTiming(
                                videoId = vid,
                                rssPublishedAtMs = rep.item.publishedAt,
                                nowUtcMs = rep.checkedAt
                            )
                        }
                    }
                }.awaitAll().toMap()
            }

            val chunkSeen = ArrayList<SeenVideoEntity>()
            val chunkInsert = ArrayList<VideoEntity>()
            val chunkStats = ArrayList<VideoEntity>()
            val chunkTimestamps = ArrayList<Pair<String, Long>>()
            val chunkDelete = HashSet<String>()
            val chunkNotify = ArrayList<VideoEntity>()

            for (vid in idChunk) {
                val candGroup = groupedByVideoId[vid] ?: continue
                val verified = verifiedMap[vid]
                for (cand in candGroup) {
                    val effectivePub = verified?.publishedAtMs ?: cand.item.publishedAt
                    val cutoff = cand.checkedAt - MonitorConstants.SIX_HOURS_MS
                    val maxFuture = cand.checkedAt + 5L * 60_000L
                    val isUpcoming = verified?.shouldExclude == true
                    val isOutsideWindow = effectivePub <= cutoff || effectivePub > maxFuture

                    if (isUpcoming || isOutsideWindow) {
                        if (!isUpcoming && (cand.isBaseline || cand.isNewAlert)) {
                            chunkSeen.add(
                                SeenVideoEntity(
                                    videoId = cand.item.videoId,
                                    channelId = cand.channel.channelId,
                                    seenAt = cand.checkedAt
                                )
                            )
                        }
                        chunkDelete.add(cand.item.videoId)
                        continue
                    }

                    if (cand.isBaseline || cand.isNewAlert) {
                        chunkSeen.add(
                            SeenVideoEntity(
                                videoId = cand.item.videoId,
                                channelId = cand.channel.channelId,
                                seenAt = cand.checkedAt
                            )
                        )
                    }

                    val verifiedViews = verified?.views ?: cand.item.views
                    val entity = buildVideoEntity(
                        channel = cand.channel,
                        item = cand.item,
                        discoveredAt = cand.checkedAt,
                        overridePublishedAt = effectivePub,
                        overrideViews = verifiedViews
                    )

                    when {
                        cand.isBaseline -> {
                            chunkInsert.add(entity)
                            if (entity.hasStats) chunkStats.add(entity)
                        }
                        cand.isNewAlert -> {
                            chunkInsert.add(entity)
                            chunkNotify.add(entity)
                        }
                        cand.isExistingRefresh -> {
                            chunkInsert.add(entity)
                            if (entity.hasStats) {
                                chunkStats.add(entity)
                            } else {
                                chunkTimestamps.add(entity.videoId to entity.publishedAt)
                            }
                        }
                    }
                }
            }

            if (chunkDelete.isNotEmpty() || chunkSeen.isNotEmpty() || chunkInsert.isNotEmpty() ||
                chunkStats.isNotEmpty() || chunkTimestamps.isNotEmpty()
            ) {
                database.withTransaction {
                    if (chunkDelete.isNotEmpty()) {
                        videoDao.deleteByIds(chunkDelete.toList())
                    }
                    if (chunkSeen.isNotEmpty()) {
                        seenVideoDao.insertAll(chunkSeen)
                    }
                    if (chunkInsert.isNotEmpty()) {
                        videoDao.insertVideos(chunkInsert)
                    }
                    for (stat in chunkStats) {
                        videoDao.updateRssStats(
                            videoId = stat.videoId,
                            views = stat.views,
                            velocity = stat.viewsPerHour,
                            publishedAt = stat.publishedAt,
                            updatedAt = stat.discoveredAt
                        )
                    }
                    for ((vid, pubMs) in chunkTimestamps) {
                        videoDao.updatePublishedAt(vid, pubMs)
                    }
                }
            }

            if (chunkInsert.isNotEmpty()) {
                totalNewVideosCount += chunkInsert.size
                pendingSweepDiscovered.addAndGet(chunkInsert.size)
                newlyInsertedIds.addAll(chunkInsert.map { it.videoId })
            }

            for (video in chunkNotify) {
                if (notifiedCount >= 10) break
                notificationHelper.notifyNewVideo(video)
                notifiedCount++
            }

            for (video in chunkInsert) {
                checkAndTriggerBreakoutAlarm(video)
            }
            for (video in chunkStats) {
                checkAndTriggerBreakoutAlarm(video)
            }

            if (chunkInsert.isNotEmpty() || chunkDelete.isNotEmpty()) {
                onProgressTick()
            }
        }

        if (totalNewVideosCount > 0) {
            preferences.addDiscoveredVideosToday(totalNewVideosCount)
        }

        if (newlyInsertedIds.isNotEmpty() &&
            apiClient.isApiKeyConfigured(preferences.getSnapshot().customApiKey)
        ) {
            refreshStatsForIds(newlyInsertedIds)
        }
    }

    private fun buildVideoEntity(
        channel: ChannelEntity,
        item: RssVideoItem,
        discoveredAt: Long,
        overridePublishedAt: Long = item.publishedAt,
        overrideViews: Long? = item.views
    ): VideoEntity {
        val effectiveViews = overrideViews?.coerceAtLeast(0L)
        val hasStats = effectiveViews != null
        val ageHours = ((discoveredAt - overridePublishedAt).coerceAtLeast(60_000L)) / 3_600_000.0
        val velocity = if (hasStats) effectiveViews.toDouble() / ageHours else 0.0
        return VideoEntity(
            videoId = item.videoId,
            channelId = channel.channelId,
            channelName = channel.name,
            channelSubs = channel.subs,
            channelCountry = channel.country,
            title = item.title,
            thumbnailUrl = item.thumbnailUrl,
            publishedAt = overridePublishedAt,
            discoveredAt = discoveredAt,
            views = effectiveViews ?: 0L,
            viewsPerHour = velocity,
            prevViewsPerHour = null,
            lastStatsAt = 0L,
            hasStats = hasStats
        )
    }

    suspend fun refreshLiveVideoStats(): Int = withContext(Dispatchers.IO) {
        val now = currentUtcNowMs()
        val liveCutoff = now - MonitorConstants.SIX_HOURS_MS
        val candidates = videoDao.getVideosNeedingStats(liveCutoff, 250)
        if (candidates.isEmpty()) return@withContext 0
        refreshStatsForIds(candidates.map { it.videoId })
    }

    suspend fun refreshLiveVideoStatsWithOutcome(): Pair<Int, String?> = withContext(Dispatchers.IO) {
        val now = currentUtcNowMs()
        val liveCutoff = now - MonitorConstants.SIX_HOURS_MS
        val candidates = videoDao.getVideosNeedingStats(liveCutoff, 250)
        if (candidates.isEmpty()) {
            val anyLive = videoDao.getAllOrderedByLastStats(50)
            if (anyLive.isEmpty()) return@withContext 0 to null
            return@withContext refreshStatsForIdsWithOutcome(anyLive.map { it.videoId })
        }
        refreshStatsForIdsWithOutcome(candidates.map { it.videoId })
    }

    /**
     * Immediately cleans expired videos and verifies the TRUE publish/stream time and view count
     * of stored videos directly by `videoId` (no blind 48-channel RSS slice).
     * Never blocks on pollMutex, so the Refresh button ALWAYS responds immediately and clears stale videos.
     */
    suspend fun refreshLiveFeedStatsNow(onlyOlderThanMs: Long = 0L): ManualRefreshResult = withContext(Dispatchers.IO) {
        var totalRemoved = cleanupExpiredVideos()
        var totalUpdated = 0

        if (apiClient.isApiKeyConfigured(preferences.getSnapshot().customApiKey)) {
            totalUpdated += refreshLiveVideoStats()
        }

        val now = currentUtcNowMs()
        val liveCutoff = now - MonitorConstants.SIX_HOURS_MS
        val maxFuture = now + 5L * 60_000L

        val allStored = videoDao.getAllOrderedByLastStats(100)
        val storedVideos = if (onlyOlderThanMs > 0L) {
            allStored.filter { (now - it.lastStatsAt) >= onlyOlderThanMs }
        } else {
            allStored
        }
        if (storedVideos.isEmpty()) {
            return@withContext ManualRefreshResult(
                updatedCount = totalUpdated,
                removedCount = totalRemoved
            )
        }

        val verifySemaphore = Semaphore(48)
        val verifiedPairs = coroutineScope {
            storedVideos.map { video ->
                async {
                    verifySemaphore.withPermit {
                        video to watchTimeVerifier.verifyTiming(
                            videoId = video.videoId,
                            rssPublishedAtMs = video.publishedAt,
                            nowUtcMs = now,
                            forceRefresh = true
                        )
                    }
                }
            }.awaitAll()
        }

        val updates = ArrayList<VideoEntity>()
        val timestampsToUpdate = ArrayList<Pair<String, Long>>()
        val toDelete = ArrayList<String>()

        for ((video, verified) in verifiedPairs) {
            val effectivePub = verified.publishedAtMs
            if (verified.shouldExclude || effectivePub <= liveCutoff || effectivePub > maxFuture) {
                toDelete.add(video.videoId)
                continue
            }
            val effectiveViews = (verified.views ?: if (video.hasStats) video.views else null)?.coerceAtLeast(0L)
            if (effectiveViews != null) {
                val ageHours = ((now - effectivePub).coerceAtLeast(60_000L)) / 3_600_000.0
                val velocity = effectiveViews.toDouble() / ageHours
                updates.add(
                    video.copy(
                        publishedAt = effectivePub,
                        views = effectiveViews,
                        viewsPerHour = velocity,
                        discoveredAt = now,
                        hasStats = true
                    )
                )
            } else {
                timestampsToUpdate.add(video.videoId to effectivePub)
            }
        }

        if (toDelete.isNotEmpty() || updates.isNotEmpty() || timestampsToUpdate.isNotEmpty()) {
            database.withTransaction {
                if (toDelete.isNotEmpty()) {
                    for (chunk in toDelete.chunked(500)) {
                        videoDao.deleteByIds(chunk)
                    }
                    breakoutAlertDao.deleteExpiredGreatAlarms(liveCutoff)
                }
                for (u in updates) {
                    videoDao.updateRssStats(u.videoId, u.views, u.viewsPerHour, u.publishedAt, now)
                }
                for ((vid, pubMs) in timestampsToUpdate) {
                    videoDao.updatePublishedAt(vid, pubMs)
                }
            }
            for (u in updates) {
                checkAndTriggerBreakoutAlarm(u)
            }
        }

        totalRemoved += toDelete.size
        totalUpdated += updates.size + timestampsToUpdate.size
        ManualRefreshResult(
            updatedCount = totalUpdated,
            removedCount = totalRemoved
        )
    }

    private suspend fun refreshStatsForIds(videoIds: List<String>): Int {
        return refreshStatsForIdsWithOutcome(videoIds).first
    }

    private suspend fun refreshStatsForIdsWithOutcome(videoIds: List<String>): Pair<Int, String?> {
        val prefs = preferences.getSnapshot()
        if (!apiClient.isApiKeyConfigured(prefs.customApiKey)) return 0 to "مفتاح YouTube API غير مضاف"
        if (prefs.statsPausedByQuota) return 0 to "تم الوصول للحد اليومي لحصة YouTube API"

        if (!statsMutex.tryLock()) return 0 to null
        return try {
            val now = currentUtcNowMs()
            var totalUpdated = 0
            var failureMessage: String? = null
            val chunks = videoIds.distinct().chunked(MonitorConstants.VIDEOS_LIST_BATCH_SIZE)
            for (batch in chunks) {
                val latestPrefs = preferences.getSnapshot()
                if (latestPrefs.statsPausedByQuota) {
                    failureMessage = "تم الوصول للحد اليومي لحصة YouTube API"
                    break
                }

                when (val resp = apiClient.fetchVideoViewCounts(batch, overrideKey = latestPrefs.customApiKey)) {
                    is VideoStatsResponse.Success -> {
                        preferences.recordQuotaUsage(resp.quotaUnitsUsed)
                        val existing = videoDao.getByIds(batch).associateBy { it.videoId }
                        val liveCutoff = now - MonitorConstants.SIX_HOURS_MS
                        val expiredByActualStart = ArrayList<String>()
                        for ((id, views) in resp.viewCounts) {
                            val video = existing[id] ?: continue
                            val effectivePub = resp.actualStartTimes[id] ?: video.publishedAt
                            if (effectivePub <= liveCutoff) {
                                expiredByActualStart.add(id)
                                continue
                            }
                            val ageHours = ((now - effectivePub).coerceAtLeast(60_000L)) / 3_600_000.0
                            val velocity = views.toDouble() / ageHours
                            val prev = if (video.hasStats) video.viewsPerHour else null
                            videoDao.updateStats(
                                videoId = id,
                                views = views,
                                prevVelocity = prev,
                                velocity = velocity,
                                publishedAt = effectivePub,
                                updatedAt = now
                            )
                            totalUpdated++
                            val updatedVideo = video.copy(
                                views = views,
                                prevViewsPerHour = prev,
                                viewsPerHour = velocity,
                                publishedAt = effectivePub,
                                lastStatsAt = now,
                                hasStats = true
                            )
                            checkAndTriggerBreakoutAlarm(updatedVideo)
                        }
                        if (expiredByActualStart.isNotEmpty()) {
                            videoDao.deleteByIds(expiredByActualStart)
                            breakoutAlertDao.deleteExpiredGreatAlarms(liveCutoff)
                        }
                    }
                    VideoStatsResponse.QuotaExceeded -> {
                        preferences.markQuotaExhausted()
                        failureMessage = "انتهت الحصة اليومية لمفتاح YouTube API (Quota Exceeded)"
                        break
                    }
                    VideoStatsResponse.MissingApiKey -> {
                        failureMessage = "مفتاح YouTube API غير مضاف"
                        break
                    }
                    is VideoStatsResponse.Failure -> {
                        failureMessage = resp.message
                        break
                    }
                }
            }
            totalUpdated to failureMessage
        } finally {
            statsMutex.unlock()
        }
    }

    suspend fun cleanupExpiredVideos(): Int = withContext(Dispatchers.IO) {
        val cutoff = currentUtcNowMs() - MonitorConstants.SIX_HOURS_MS
        // Strictly deletes expired video rows and expired Great Alarm rows (> 6 hours). Channels and seen_video_ids remain untouched.
        breakoutAlertDao.deleteExpiredGreatAlarms(cutoff)
        videoDao.deleteExpiredVideos(cutoff)
    }

    suspend fun exportChannels(outputStream: OutputStream, asJson: Boolean): Int = withContext(Dispatchers.IO) {
        var offset = 0
        var totalExported = 0
        val pageSize = 200

        BufferedWriter(OutputStreamWriter(outputStream, StandardCharsets.UTF_8)).use { writer ->
            if (asJson) {
                writer.write("[\n")
                var first = true
                while (true) {
                    val page = channelDao.getPage(pageSize, offset)
                    if (page.isEmpty()) break
                    for (ch in page) {
                        if (!first) writer.write(",\n")
                        first = false
                        val obj = JSONObject().apply {
                            put("id", ch.channelId)
                            put("name", ch.name)
                            put("subs", ch.subs ?: JSONObject.NULL)
                            put("videos", ch.videos ?: JSONObject.NULL)
                            put("country", ch.country ?: JSONObject.NULL)
                            put("joined", ch.joined ?: JSONObject.NULL)
                            put("desc", ch.desc ?: JSONObject.NULL)
                            put("paused", ch.isPaused)
                        }
                        writer.write(obj.toString())
                        totalExported++
                    }
                    offset += page.size
                }
                writer.write("\n]")
            } else {
                // UTF-8 BOM for proper Arabic display in Excel
                writer.write("\uFEFF")
                writer.write("channel_id;name;subs;videos;country;joined;desc;paused\r\n")
                while (true) {
                    val page = channelDao.getPage(pageSize, offset)
                    if (page.isEmpty()) break
                    for (ch in page) {
                        val row = listOf(
                            ch.channelId,
                            escapeCsv(ch.name),
                            ch.subs?.toString().orEmpty(),
                            ch.videos?.toString().orEmpty(),
                            ch.country.orEmpty(),
                            ch.joined.orEmpty(),
                            escapeCsv(ch.desc.orEmpty()),
                            ch.isPaused.toString()
                        ).joinToString(";")
                        writer.write(row)
                        writer.write("\r\n")
                        totalExported++
                    }
                    offset += page.size
                }
            }
            writer.flush()
        }
        totalExported
    }

    private fun escapeCsv(value: String): String {
        return if (value.contains(';') || value.contains('"') || value.contains('\n') || value.contains('\r')) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else {
            value
        }
    }

    private fun resolveFileName(uri: Uri): String {
        val cursor = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = it.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    data class DeltaSyncResult(
        val addedCount: Int = 0,
        val skippedCount: Int = 0,
        val notModified: Boolean = false,
        val configured: Boolean = true,
        val error: String? = null
    )

    /**
     * Downloads `data/channels_delta.json` from the repository raw URL and inserts only
     * net-new channels using Room `OnConflictStrategy.IGNORE` on `channelId` primary key.
     * Existing channels, tiers, pause states, and alert data are never modified.
     */
    suspend fun syncRemoteDeltaChannels(rawUrlOverride: String? = null): DeltaSyncResult =
        withContext(Dispatchers.IO) {
            val prefs = preferences.getSnapshot()
            val url = (rawUrlOverride ?: prefs.deltaSyncRawUrl.ifBlank { DEFAULT_DELTA_RAW_URL }).trim()
            if (url.isBlank() || url.contains("<YOUR_GITHUB_USER>") || !url.startsWith("https://")) {
                return@withContext DeltaSyncResult(configured = false)
            }

            try {
                val requestBuilder = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .get()
                if (rawUrlOverride == null && prefs.deltaLastEtag.isNotBlank()) {
                    requestBuilder.header("If-None-Match", prefs.deltaLastEtag)
                }

                YouTubeRssFetcher.sharedClient.newCall(requestBuilder.build()).execute().use { response ->
                    val now = System.currentTimeMillis()
                    if (response.code == 304) {
                        preferences.recordDeltaSync(timestampMs = now, addedCount = 0, etag = prefs.deltaLastEtag)
                        return@withContext DeltaSyncResult(notModified = true)
                    }
                    if (!response.isSuccessful) {
                        return@withContext DeltaSyncResult(error = "HTTP ${response.code}")
                    }

                    val body = response.body ?: return@withContext DeltaSyncResult(error = "Empty delta body")
                    val excludedIds = loadExcludedDeltaIds()
                    val chunk = ArrayList<ParsedChannelRecord>(500)
                    var addedCount = 0
                    var skippedCount = 0

                    suspend fun flushDeltaChunk() {
                        if (chunk.isEmpty()) return
                        val dedupById = LinkedHashMap<String, ParsedChannelRecord>(chunk.size)
                        for (rec in chunk) {
                            val id = rec.channelId ?: continue
                            if (id in excludedIds) {
                                skippedCount++
                                continue
                            }
                            if (dedupById.containsKey(id)) {
                                skippedCount++
                                continue
                            }
                            dedupById[id] = rec
                        }
                        if (dedupById.isNotEmpty()) {
                            val ids = dedupById.keys.toList()
                            val existingIds = HashSet<String>(ids.size)
                            for (idBatch in ids.chunked(500)) {
                                for (existing in channelDao.getByIds(idBatch)) {
                                    existingIds.add(existing.channelId)
                                }
                            }
                            val toInsert = ArrayList<ChannelEntity>(dedupById.size)
                            for ((id, rec) in dedupById) {
                                if (id in existingIds) {
                                    skippedCount++
                                    continue
                                }
                                toInsert.add(
                                    ChannelEntity(
                                        channelId = id,
                                        name = rec.name ?: id,
                                        subs = rec.subs,
                                        videos = rec.videos,
                                        country = rec.country,
                                        joined = rec.joined,
                                        desc = rec.desc,
                                        isPaused = false,
                                        isInitialized = false,
                                        lastCheckedAt = 0L,
                                        nextCheckAt = 0L,
                                        addedAt = now,
                                        updatedAt = now,
                                        tier = rec.tier ?: 3
                                    )
                                )
                            }
                            if (toInsert.isNotEmpty()) {
                                // Final layer of dedup protection: OnConflictStrategy.IGNORE on channelId PK
                                channelDao.insertNew(toInsert)
                                addedCount += toInsert.size
                            }
                        }
                        chunk.clear()
                    }

                    body.byteStream().use { stream ->
                        ChannelFileParser.parseStream(stream, "channels_delta.json") { rec ->
                            if (rec.rejectionReason != null) {
                                skippedCount++
                            } else {
                                chunk.add(rec)
                                if (chunk.size >= 500) {
                                    flushDeltaChunk()
                                }
                            }
                        }
                    }
                    flushDeltaChunk()

                    val newEtag = response.header("ETag")
                    preferences.recordDeltaSync(timestampMs = now, addedCount = addedCount, etag = newEtag)
                    Log.i("DeltaSync", "Synced delta: added=$addedCount skipped=$skippedCount etag=${newEtag.orEmpty()}")
                    DeltaSyncResult(addedCount = addedCount, skippedCount = skippedCount)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w("DeltaSync", "Delta sync error", t)
                DeltaSyncResult(error = t.message ?: t.javaClass.simpleName)
            }
        }

    private fun loadExcludedDeltaIds(): HashSet<String> {
        val excluded = HashSet<String>(20_000)
        val exclusionFiles = listOf(
            "removed_pakistani_ids.txt",
            "removed_non_religious_ids.txt",
            "removed_non_religious_2731_ids.txt"
        )
        for (fileName in exclusionFiles) {
            try {
                context.assets.open(fileName).bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val id = line.trim()
                        if (id.isNotEmpty()) excluded.add(id)
                    }
                }
            } catch (_: Exception) {
                // Skip optional exclusion file if absent
            }
        }
        return excluded
    }

    companion object {
        // Replace with your GitHub repository raw URL for data/channels_delta.json after pushing.
        const val DEFAULT_DELTA_RAW_URL =
            "https://raw.githubusercontent.com/<YOUR_GITHUB_USER>/<YOUR_REPO>/main/data/channels_delta.json"

        private val BUNDLED_LEGACY_ASSET_FILES = listOf(
            "youtube-channels-trial.json",
            "aq1.txt"
        )

        private val BUNDLED_ASSET_FILES = listOf(
            "youtube-channels-trial.json",
            "aq1.txt",
            "channels_batch_3.json",
            "channels_batch_4.json",
            "channels_batch_5.json",
            "channels_batch_6.json",
            "moroccan_religious_channels.json",
            "channels_arab_batch_7.json",
            "channels_arab_batch_8.json",
            "channels_arab_batch_9.json",
            "channels_tiagozip.json",
            "channels_arabic_religious_csv.json",
            "channels_tiagozip_40k_verified.json"
        )
    }
}
