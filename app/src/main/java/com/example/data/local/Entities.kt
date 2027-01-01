package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "channels",
    indices = [
        Index(value = ["isPaused", "nextCheckAt"]),
        Index(value = ["isPaused", "tier", "nextCheckAt"]),
        Index(value = ["name"]),
        Index(value = ["country"]),
        Index(value = ["subs"])
    ]
)
data class ChannelEntity(
    @PrimaryKey val channelId: String,
    val name: String,
    val subs: Long? = null,
    val videos: Int? = null,
    val country: String? = null,
    val joined: String? = null,
    val desc: String? = null,
    val isPaused: Boolean = false,
    val isInitialized: Boolean = false,
    val lastCheckedAt: Long = 0L,
    val nextCheckAt: Long = 0L,
    val lastVideoPublishedAt: Long? = null,
    val activityScore: Int = 1,
    val consecutiveErrors: Int = 0,
    val addedAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val tier: Int = 3,
    val etag: String? = null,
    val lastModified: String? = null,
    val uploadsLast30Days: Int = 0
)

@Entity(
    tableName = "videos",
    indices = [
        Index(value = ["videoId"]),
        Index(value = ["channelId"]),
        Index(value = ["publishedAt"]),
        Index(value = ["viewsPerHour"]),
        Index(value = ["channelCountry"]),
        Index(value = ["channelSubs"])
    ]
)
data class VideoEntity(
    @PrimaryKey val videoId: String,
    val channelId: String,
    val channelName: String,
    val channelSubs: Long? = null,
    val channelCountry: String? = null,
    val title: String,
    val thumbnailUrl: String,
    val publishedAt: Long,
    val discoveredAt: Long,
    val views: Long = 0L,
    val viewsPerHour: Double = 0.0,
    val prevViewsPerHour: Double? = null,
    val lastStatsAt: Long = 0L,
    val hasStats: Boolean = false
)

@Entity(
    tableName = "seen_video_ids",
    indices = [Index(value = ["channelId"])]
)
data class SeenVideoEntity(
    @PrimaryKey val videoId: String,
    val channelId: String,
    val seenAt: Long
)

@Entity(tableName = "upload_reports")
data class UploadReportEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestamp: Long,
    val fileNames: String,
    val addedCount: Int,
    val updatedCount: Int,
    val rejectedCount: Int,
    val reasonsSummary: String
)

@Entity(
    tableName = "breakout_alerts",
    indices = [Index(value = ["alertedAt"])]
)
data class BreakoutAlertEntity(
    @PrimaryKey val videoId: String,
    val channelId: String,
    val channelName: String,
    val channelSubs: Long? = null,
    val channelCountry: String? = null,
    val title: String,
    val thumbnailUrl: String,
    val publishedAt: Long,
    val alertedAt: Long,
    val views: Long,
    val viewsPerHour: Double,
    val tiktokProbability: Int? = null,
    val tiktokMatchUrl: String? = null,
    val tiktokMatchTitle: String? = null,
    val tiktokReason: String? = null,
    val tiktokCheckedAt: Long? = null
)

