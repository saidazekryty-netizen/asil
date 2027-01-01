package com.example.data.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.abs

enum class VideoSortOption {
    HOT_NEW,
    TRENDING,
    NEWEST,
    FEWEST_SUBS,
    HIGHEST_VIEWS
}

enum class TrendDirection {
    UP,
    DOWN,
    FLAT,
    NONE
}

data class VideoFilter(
    val query: String = "",
    val country: String? = null,
    val minSubs: Long? = null,
    val maxSubs: Long? = null,
    val showDeadVideos: Boolean = false
)

data class UploadProgress(
    val fileName: String = "",
    val processedCount: Int = 0
)

data class UploadResult(
    val fileNames: String,
    val addedCount: Int,
    val updatedCount: Int,
    val rejectedCount: Int,
    val reasons: Map<String, Int>
)

data class PollSummary(
    val checkedChannels: Int,
    val initializedChannels: Int,
    val newVideosFound: Int,
    val errors: Int,
    val wasBusy: Boolean = false,
    val hitRateLimit: Boolean = false,
    val sampleError: String? = null
)

data class ManualRefreshResult(
    val updatedCount: Int,
    val removedCount: Int
)

data class ScanProgress(
    val isScanning: Boolean = false,
    val checkedChannels: Int = 0,
    val totalChannels: Int = 0,
    val newVideosFound: Int = 0,
    val notModifiedCount: Int = 0,
    val failureCount: Int = 0,
    val startedAtMs: Long = 0L,
    val elapsedMs: Long = 0L,
    val estimatedRemainingMs: Long? = null,
    val requestsPerSecond: Double = 0.0
)

data class ScanBenchmarkReport(
    val totalChannels: Int = 0,
    val requestsSent: Int = 0,
    val notModifiedCount: Int = 0,
    val failureCount: Int = 0,
    val newVideosFound: Int = 0,
    val durationMs: Long = 0L,
    val requestsPerSecond: Double = 0.0,
    val timestampMs: Long = 0L,
    val wasCancelled: Boolean = false
)

object MonitorConstants {
    const val SIX_HOURS_MS: Long = 6L * 60L * 60L * 1000L
    const val ONE_HOUR_MS: Long = 60L * 60L * 1000L
    const val THIRTY_MINUTES_MS: Long = 30L * 60L * 1000L
    const val THIRTY_DAYS_MS: Long = 30L * 24L * 60L * 60L * 1000L
    const val TIER_1_MAX_CHANNELS: Int = 500
    const val TIER_2_MAX_CHANNELS: Int = 5_000
    const val TIER_1_INTERVAL_MS: Long = 15L * 60L * 1000L
    const val TIER_2_INTERVAL_MS: Long = 60L * 60L * 1000L
    const val TIER_3_INTERVAL_MS: Long = 24L * 60L * 60L * 1000L
    const val TIER_4_INTERVAL_MS: Long = 3L * 24L * 60L * 60L * 1000L
    const val TIER_5_INTERVAL_MS: Long = 7L * 24L * 60L * 60L * 1000L
    const val ACTIVE_INTERVAL_MS: Long = TIER_1_INTERVAL_MS
    const val DORMANT_INTERVAL_MS: Long = TIER_3_INTERVAL_MS
    const val DEAD_MIN_AGE_MS: Long = 60L * 60L * 1000L
    const val DEAD_MAX_VIEWS_PER_HOUR: Double = 10.0
    const val VIDEOS_LIST_BATCH_SIZE: Int = 50
    const val RSS_BATCH_SIZE: Int = 1_000
    const val RSS_MAX_CONCURRENT_REQUESTS: Int = 64
    const val RSS_CONCURRENCY: Int = RSS_MAX_CONCURRENT_REQUESTS
    const val RSS_CONNECT_TIMEOUT_MS: Long = 3_500L
    const val RSS_READ_TIMEOUT_MS: Long = 3_500L
    const val IMPORT_CHUNK_SIZE: Int = 2_000
    const val BREAKOUT_MAX_SUBS: Long = 5_000L
    const val BREAKOUT_MIN_VELOCITY: Double = 300.0
    const val BREAKOUT_MIN_VIEWS: Long = 1_500L
    const val BREAKOUT_MIN_RATIO_VIEWS: Long = 500L
    const val BREAKOUT_RATIO_MULTIPLIER: Double = 1.5
    const val GREAT_ALARM_MAX_SUBS_EXCLUSIVE: Long = 5_000L
    const val GREAT_ALARM_MIN_VELOCITY_EXCLUSIVE: Double = 5_000.0

    fun isBreakoutSmallChannel(
        channelSubs: Long?,
        hasStats: Boolean,
        views: Long,
        viewsPerHour: Double
    ): Boolean {
        if (!hasStats) return false
        val subs = channelSubs ?: return false
        if (subs < 0L || subs > BREAKOUT_MAX_SUBS) return false
        return viewsPerHour >= BREAKOUT_MIN_VELOCITY ||
            views >= BREAKOUT_MIN_VIEWS ||
            (subs > 0L && views >= BREAKOUT_MIN_RATIO_VIEWS && views >= subs * BREAKOUT_RATIO_MULTIPLIER)
    }

    fun isGreatAlarmSmallChannel(
        channelSubs: Long?,
        hasStats: Boolean,
        viewsPerHour: Double
    ): Boolean {
        if (!hasStats) return false
        val subs = channelSubs ?: return false
        if (subs < 0L || subs >= GREAT_ALARM_MAX_SUBS_EXCLUSIVE) return false
        return viewsPerHour > GREAT_ALARM_MIN_VELOCITY_EXCLUSIVE
    }
}

object Formatters {
    fun formatCompact(value: Long): String {
        val absVal = abs(value)
        return when {
            absVal >= 1_000_000_000L -> String.format(Locale.US, "%.1fB", value / 1_000_000_000.0).replace(".0B", "B")
            absVal >= 1_000_000L -> String.format(Locale.US, "%.1fM", value / 1_000_000.0).replace(".0M", "M")
            absVal >= 1_000L -> String.format(Locale.US, "%.1fK", value / 1_000.0).replace(".0K", "K")
            else -> value.toString()
        }
    }

    fun formatVelocity(value: Double): String {
        return when {
            value >= 1_000_000.0 -> String.format(Locale.US, "%.1fM", value / 1_000_000.0).replace(".0M", "M")
            value >= 1_000.0 -> String.format(Locale.US, "%.1fK", value / 1_000.0).replace(".0K", "K")
            value >= 100.0 -> value.toInt().toString()
            value >= 10.0 -> String.format(Locale.US, "%.0f", value)
            else -> String.format(Locale.US, "%.1f", value)
        }
    }

    fun formatAge(publishedAt: Long, now: Long): String {
        val diff = (now - publishedAt).coerceAtLeast(0L)
        val totalMinutes = TimeUnit.MILLISECONDS.toMinutes(diff)
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return when {
            totalMinutes < 1 -> "الآن"
            hours == 0L -> "منذ ${minutes} د"
            minutes == 0L -> "منذ ${hours} س"
            else -> "منذ ${hours} س ${minutes} د"
        }
    }

    fun formatClockTime(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        return SimpleDateFormat("HH:mm", Locale.US).apply {
            this.timeZone = timeZone
        }.format(Date(epochMs))
    }

    fun formatAgeWithClock(publishedAt: Long, now: Long): String {
        return "${formatAge(publishedAt, now)} • ${formatClockTime(publishedAt)}"
    }

    fun formatRemaining(publishedAt: Long, now: Long): String {
        val expiresAt = publishedAt + MonitorConstants.SIX_HOURS_MS
        val remaining = (expiresAt - now).coerceAtLeast(0L)
        val totalMinutes = TimeUnit.MILLISECONDS.toMinutes(remaining)
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return when {
            remaining <= 0L -> "0 د"
            hours == 0L -> "${minutes} د"
            else -> "${hours}س ${minutes}د"
        }
    }

    fun formatCount(value: Int): String = String.format(Locale.US, "%,d", value)

    fun formatDurationMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
