package com.example.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Context.monitorDataStore: DataStore<Preferences> by preferencesDataStore(name = "monitor_prefs")

data class MonitorPrefsState(
    val lastCheckAt: Long = 0L,
    val statsDate: String = "",
    val channelsCheckedToday: Int = 0,
    val newVideosFoundToday: Int = 0,
    val quotaDate: String = "",
    val quotaUsedToday: Int = 0,
    val dailyQuotaLimit: Int = 10_000,
    val statsPausedByQuota: Boolean = false,
    val lastPollError: String = "",
    val lastPollErrorCount: Int = 0,
    val breakoutAlarmEnabled: Boolean = true,
    val greatAlarmEnabled: Boolean = true,
    val customApiKey: String = "",
    val lastScanDurationMs: Long = 0L,
    val lastScanTotalChannels: Int = 0,
    val lastScanReqPerSec: Float = 0f,
    val lastScan304Count: Int = 0,
    val lastScanFailures: Int = 0,
    val lastScanNewVideos: Int = 0,
    val deltaSyncRawUrl: String = "",
    val deltaLastSyncAt: Long = 0L,
    val deltaLastAddedCount: Int = 0,
    val deltaLastEtag: String = ""
)

class MonitorPreferences(private val context: Context) {

    private object Keys {
        val LAST_CHECK_AT = longPreferencesKey("last_check_at")
        val STATS_DATE = stringPreferencesKey("stats_date")
        val CHANNELS_CHECKED_TODAY = intPreferencesKey("channels_checked_today")
        val NEW_VIDEOS_FOUND_TODAY = intPreferencesKey("new_videos_found_today")
        val QUOTA_DATE = stringPreferencesKey("quota_date")
        val QUOTA_USED_TODAY = intPreferencesKey("quota_used_today")
        val DAILY_QUOTA_LIMIT = intPreferencesKey("daily_quota_limit")
        val STATS_PAUSED_BY_QUOTA = booleanPreferencesKey("stats_paused_by_quota")
        val BUNDLED_SEED_DONE = booleanPreferencesKey("bundled_seed_done")
        val IMPORTED_BUNDLED_ASSETS = stringSetPreferencesKey("imported_bundled_assets")
        val LIVE_BACKFILL_V1_DONE = booleanPreferencesKey("live_backfill_v1_done")
        val TIMESTAMP_FIX_V2_DONE = booleanPreferencesKey("timestamp_fix_v2_done")
        val TIMESTAMP_FIX_V3_DONE = booleanPreferencesKey("timestamp_fix_v3_done")
        val PAKISTANI_CHANNELS_REMOVED_V1 = booleanPreferencesKey("pakistani_channels_removed_v1")
        val NON_RELIGIOUS_6K_REMOVED_V1 = booleanPreferencesKey("non_religious_6k_removed_v1")
        val NON_RELIGIOUS_2731_REMOVED_V1 = booleanPreferencesKey("non_religious_2731_removed_v1")
        val LAST_POLL_ERROR = stringPreferencesKey("last_poll_error")
        val LAST_POLL_ERROR_COUNT = intPreferencesKey("last_poll_error_count")
        val BREAKOUT_ALARM_ENABLED = booleanPreferencesKey("breakout_alarm_enabled")
        val ALERTED_BREAKOUT_IDS = stringSetPreferencesKey("alerted_breakout_ids")
        val GREAT_ALARM_ENABLED = booleanPreferencesKey("great_alarm_enabled")
        val ALERTED_GREAT_ALARM_IDS = stringSetPreferencesKey("alerted_great_alarm_ids")
        val CUSTOM_YOUTUBE_API_KEY = stringPreferencesKey("custom_youtube_api_key")
        val LAST_SCAN_DURATION_MS = longPreferencesKey("last_scan_duration_ms")
        val LAST_SCAN_TOTAL_CHANNELS = intPreferencesKey("last_scan_total_channels")
        val LAST_SCAN_REQ_PER_SEC = stringPreferencesKey("last_scan_req_per_sec")
        val LAST_SCAN_304_COUNT = intPreferencesKey("last_scan_304_count")
        val LAST_SCAN_FAILURES = intPreferencesKey("last_scan_failures")
        val LAST_SCAN_NEW_VIDEOS = intPreferencesKey("last_scan_new_videos")
        val DELTA_SYNC_RAW_URL = stringPreferencesKey("delta_sync_raw_url")
        val DELTA_LAST_SYNC_AT = longPreferencesKey("delta_last_sync_at")
        val DELTA_LAST_ADDED_COUNT = intPreferencesKey("delta_last_added_count")
        val DELTA_LAST_ETAG = stringPreferencesKey("delta_last_etag")
    }

    val stateFlow: Flow<MonitorPrefsState> = context.monitorDataStore.data.map { prefs ->
        val today = todayKey()
        val storedStatsDate = prefs[Keys.STATS_DATE] ?: today
        val storedQuotaDate = prefs[Keys.QUOTA_DATE] ?: today
        val sameStatsDay = storedStatsDate == today
        val sameQuotaDay = storedQuotaDate == today
        MonitorPrefsState(
            lastCheckAt = prefs[Keys.LAST_CHECK_AT] ?: 0L,
            statsDate = today,
            channelsCheckedToday = if (sameStatsDay) prefs[Keys.CHANNELS_CHECKED_TODAY] ?: 0 else 0,
            newVideosFoundToday = if (sameStatsDay) prefs[Keys.NEW_VIDEOS_FOUND_TODAY] ?: 0 else 0,
            quotaDate = today,
            quotaUsedToday = if (sameQuotaDay) prefs[Keys.QUOTA_USED_TODAY] ?: 0 else 0,
            dailyQuotaLimit = prefs[Keys.DAILY_QUOTA_LIMIT] ?: DEFAULT_QUOTA_LIMIT,
            statsPausedByQuota = if (sameQuotaDay) prefs[Keys.STATS_PAUSED_BY_QUOTA] ?: false else false,
            lastPollError = prefs[Keys.LAST_POLL_ERROR].orEmpty(),
            lastPollErrorCount = prefs[Keys.LAST_POLL_ERROR_COUNT] ?: 0,
            breakoutAlarmEnabled = prefs[Keys.BREAKOUT_ALARM_ENABLED] ?: true,
            greatAlarmEnabled = prefs[Keys.GREAT_ALARM_ENABLED] ?: true,
            customApiKey = normalizeApiKey(prefs[Keys.CUSTOM_YOUTUBE_API_KEY]),
            lastScanDurationMs = prefs[Keys.LAST_SCAN_DURATION_MS] ?: 0L,
            lastScanTotalChannels = prefs[Keys.LAST_SCAN_TOTAL_CHANNELS] ?: 0,
            lastScanReqPerSec = prefs[Keys.LAST_SCAN_REQ_PER_SEC]?.toFloatOrNull() ?: 0f,
            lastScan304Count = prefs[Keys.LAST_SCAN_304_COUNT] ?: 0,
            lastScanFailures = prefs[Keys.LAST_SCAN_FAILURES] ?: 0,
            lastScanNewVideos = prefs[Keys.LAST_SCAN_NEW_VIDEOS] ?: 0,
            deltaSyncRawUrl = prefs[Keys.DELTA_SYNC_RAW_URL].orEmpty(),
            deltaLastSyncAt = prefs[Keys.DELTA_LAST_SYNC_AT] ?: 0L,
            deltaLastAddedCount = prefs[Keys.DELTA_LAST_ADDED_COUNT] ?: 0,
            deltaLastEtag = prefs[Keys.DELTA_LAST_ETAG].orEmpty()
        )
    }

    suspend fun getSnapshot(): MonitorPrefsState = stateFlow.first()

    suspend fun getImportedBundledAssets(legacyAssets: Collection<String>): Set<String> {
        val prefs = context.monitorDataStore.data.first()
        val stored = prefs[Keys.IMPORTED_BUNDLED_ASSETS]
        if (!stored.isNullOrEmpty()) return stored
        return if (prefs[Keys.BUNDLED_SEED_DONE] == true) legacyAssets.toSet() else emptySet()
    }

    suspend fun markBundledAssetsImported(
        importedNow: Collection<String>,
        legacyAssets: Collection<String>
    ) {
        context.monitorDataStore.edit { prefs ->
            val current = prefs[Keys.IMPORTED_BUNDLED_ASSETS]
            val next = LinkedHashSet<String>()
            if (!current.isNullOrEmpty()) {
                next.addAll(current)
            } else if (prefs[Keys.BUNDLED_SEED_DONE] == true) {
                next.addAll(legacyAssets)
            }
            next.addAll(importedNow)
            prefs[Keys.IMPORTED_BUNDLED_ASSETS] = next
            prefs[Keys.BUNDLED_SEED_DONE] = true
        }
    }

    suspend fun clearBundledAssetsImported() {
        context.monitorDataStore.edit { prefs ->
            prefs.remove(Keys.IMPORTED_BUNDLED_ASSETS)
            prefs.remove(Keys.BUNDLED_SEED_DONE)
        }
    }

    suspend fun isLiveBackfillDone(): Boolean {
        return context.monitorDataStore.data.first()[Keys.LIVE_BACKFILL_V1_DONE] ?: false
    }

    suspend fun markLiveBackfillDone() {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.LIVE_BACKFILL_V1_DONE] = true
        }
    }

    suspend fun isTimestampFixV2Done(): Boolean {
        return context.monitorDataStore.data.first()[Keys.TIMESTAMP_FIX_V2_DONE] ?: false
    }

    suspend fun markTimestampFixV2Done() {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.TIMESTAMP_FIX_V2_DONE] = true
        }
    }

    suspend fun isTimestampFixV3Done(): Boolean {
        return context.monitorDataStore.data.first()[Keys.TIMESTAMP_FIX_V3_DONE] ?: false
    }

    suspend fun markTimestampFixV3Done() {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.TIMESTAMP_FIX_V3_DONE] = true
        }
    }

    suspend fun isPakistaniChannelsRemoved(): Boolean {
        return context.monitorDataStore.data.first()[Keys.PAKISTANI_CHANNELS_REMOVED_V1] ?: false
    }

    suspend fun markPakistaniChannelsRemoved() {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.PAKISTANI_CHANNELS_REMOVED_V1] = true
        }
    }

    suspend fun isNonReligious6kRemoved(): Boolean {
        return context.monitorDataStore.data.first()[Keys.NON_RELIGIOUS_6K_REMOVED_V1] ?: false
    }

    suspend fun markNonReligious6kRemoved() {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.NON_RELIGIOUS_6K_REMOVED_V1] = true
        }
    }

    suspend fun isNonReligious2731Removed(): Boolean {
        return context.monitorDataStore.data.first()[Keys.NON_RELIGIOUS_2731_REMOVED_V1] ?: false
    }

    suspend fun markNonReligious2731Removed() {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.NON_RELIGIOUS_2731_REMOVED_V1] = true
        }
    }

    suspend fun setBreakoutAlarmEnabled(enabled: Boolean) {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.BREAKOUT_ALARM_ENABLED] = enabled
        }
    }

    suspend fun setGreatAlarmEnabled(enabled: Boolean) {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.GREAT_ALARM_ENABLED] = enabled
        }
    }

    suspend fun setCustomApiKey(rawKey: String) {
        val cleaned = normalizeApiKey(rawKey)
        context.monitorDataStore.edit { prefs ->
            val previous = normalizeApiKey(prefs[Keys.CUSTOM_YOUTUBE_API_KEY])
            if (cleaned.isEmpty()) {
                prefs.remove(Keys.CUSTOM_YOUTUBE_API_KEY)
            } else {
                prefs[Keys.CUSTOM_YOUTUBE_API_KEY] = cleaned
            }
            if (cleaned != previous) {
                prefs[Keys.STATS_PAUSED_BY_QUOTA] = false
                prefs[Keys.QUOTA_USED_TODAY] = 0
            }
        }
    }

    suspend fun tryMarkBreakoutAlerted(videoId: String): Boolean {
        return tryMarkAlertedId(Keys.ALERTED_BREAKOUT_IDS, videoId)
    }

    suspend fun tryMarkGreatAlarmAlerted(videoId: String): Boolean {
        return tryMarkAlertedId(Keys.ALERTED_GREAT_ALARM_IDS, videoId)
    }

    private suspend fun tryMarkAlertedId(
        key: Preferences.Key<Set<String>>,
        videoId: String
    ): Boolean {
        var wasNew = false
        context.monitorDataStore.edit { prefs ->
            val current = prefs[key].orEmpty()
            if (videoId !in current) {
                wasNew = true
                val next = LinkedHashSet<String>(current.size + 1)
                next.addAll(current)
                next.add(videoId)
                // Keep bounded to the latest 300 IDs
                while (next.size > 300) {
                    val first = next.first()
                    next.remove(first)
                }
                prefs[key] = next
            }
        }
        return wasNew
    }

    suspend fun recordPollBatch(
        checkedCount: Int,
        newVideosCount: Int,
        errorCount: Int,
        sampleError: String?,
        timestamp: Long
    ) {
        val today = todayKey()
        context.monitorDataStore.edit { prefs ->
            val currentDate = prefs[Keys.STATS_DATE] ?: ""
            val checked = if (currentDate == today) (prefs[Keys.CHANNELS_CHECKED_TODAY] ?: 0) else 0
            val found = if (currentDate == today) (prefs[Keys.NEW_VIDEOS_FOUND_TODAY] ?: 0) else 0
            prefs[Keys.STATS_DATE] = today
            prefs[Keys.CHANNELS_CHECKED_TODAY] = checked + checkedCount
            prefs[Keys.NEW_VIDEOS_FOUND_TODAY] = found + newVideosCount
            prefs[Keys.LAST_CHECK_AT] = timestamp
            prefs[Keys.LAST_POLL_ERROR_COUNT] = errorCount
            prefs[Keys.LAST_POLL_ERROR] = if (errorCount > 0 && !sampleError.isNullOrBlank()) sampleError else ""
        }
    }

    suspend fun recordScanBenchmark(
        durationMs: Long,
        totalChannels: Int,
        requestsPerSecond: Double,
        notModifiedCount: Int,
        failureCount: Int,
        newVideosFound: Int
    ) {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.LAST_SCAN_DURATION_MS] = durationMs
            prefs[Keys.LAST_SCAN_TOTAL_CHANNELS] = totalChannels
            prefs[Keys.LAST_SCAN_REQ_PER_SEC] = String.format(Locale.US, "%.2f", requestsPerSecond)
            prefs[Keys.LAST_SCAN_304_COUNT] = notModifiedCount
            prefs[Keys.LAST_SCAN_FAILURES] = failureCount
            prefs[Keys.LAST_SCAN_NEW_VIDEOS] = newVideosFound
        }
    }

    suspend fun addDiscoveredVideosToday(count: Int) {
        if (count <= 0) return
        val today = todayKey()
        context.monitorDataStore.edit { prefs ->
            val currentDate = prefs[Keys.STATS_DATE] ?: ""
            val found = if (currentDate == today) (prefs[Keys.NEW_VIDEOS_FOUND_TODAY] ?: 0) else 0
            prefs[Keys.STATS_DATE] = today
            prefs[Keys.NEW_VIDEOS_FOUND_TODAY] = found + count
        }
    }

    suspend fun recordQuotaUsage(units: Int) {
        val today = todayKey()
        context.monitorDataStore.edit { prefs ->
            val currentDate = prefs[Keys.QUOTA_DATE] ?: ""
            val limit = prefs[Keys.DAILY_QUOTA_LIMIT] ?: DEFAULT_QUOTA_LIMIT
            val used = if (currentDate == today) (prefs[Keys.QUOTA_USED_TODAY] ?: 0) else 0
            val updated = used + units
            prefs[Keys.QUOTA_DATE] = today
            prefs[Keys.QUOTA_USED_TODAY] = updated
            if (updated >= (limit * PAUSE_THRESHOLD_RATIO).toInt()) {
                prefs[Keys.STATS_PAUSED_BY_QUOTA] = true
            }
        }
    }

    suspend fun markQuotaExhausted() {
        val today = todayKey()
        context.monitorDataStore.edit { prefs ->
            val limit = prefs[Keys.DAILY_QUOTA_LIMIT] ?: DEFAULT_QUOTA_LIMIT
            prefs[Keys.QUOTA_DATE] = today
            prefs[Keys.QUOTA_USED_TODAY] = limit
            prefs[Keys.STATS_PAUSED_BY_QUOTA] = true
        }
    }

    suspend fun recordDeltaSync(
        timestampMs: Long,
        addedCount: Int,
        etag: String?
    ) {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.DELTA_LAST_SYNC_AT] = timestampMs
            prefs[Keys.DELTA_LAST_ADDED_COUNT] = addedCount
            if (!etag.isNullOrBlank()) {
                prefs[Keys.DELTA_LAST_ETAG] = etag
            }
        }
    }

    suspend fun setDeltaSyncRawUrl(url: String) {
        context.monitorDataStore.edit { prefs ->
            prefs[Keys.DELTA_SYNC_RAW_URL] = url.trim()
            prefs[Keys.DELTA_LAST_ETAG] = ""
        }
    }

    companion object {
        const val DEFAULT_QUOTA_LIMIT = 10_000
        const val PAUSE_THRESHOLD_RATIO = 0.95

        fun todayKey(): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        }

        fun normalizeApiKey(raw: String?): String {
            return raw.orEmpty().trim().trim('"', '\'').trim()
        }
    }
}
