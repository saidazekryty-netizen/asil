package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

data class SeenVideoKey(
    val channelId: String,
    val videoId: String
)

data class ChannelTierCandidate(
    val channelId: String,
    val uploadsLast30Days: Int,
    val lastVideoPublishedAt: Long?,
    val tier: Int,
    val nextCheckAt: Long
)

@Dao
interface ChannelDao {
    @Query("SELECT * FROM channels WHERE channelId IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<ChannelEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertNew(channels: List<ChannelEntity>)

    @Update
    suspend fun updateExisting(channels: List<ChannelEntity>)

    @Query("SELECT COUNT(*) FROM channels")
    fun observeTotalCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM channels WHERE isPaused = 0")
    fun observeActiveCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM channels WHERE isPaused = 1")
    fun observePausedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM channels WHERE isInitialized = 1")
    fun observeInitializedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM channels WHERE isPaused = 0 AND isInitialized = 0")
    suspend fun getUninitializedCount(): Int

    @Query("SELECT COUNT(*) FROM channels WHERE isInitialized = 1")
    suspend fun getInitializedCount(): Int

    @Query("UPDATE channels SET isInitialized = 0, nextCheckAt = 0")
    suspend fun resetInitializedForBackfill()

    @Query(
        """
        SELECT DISTINCT country FROM channels
        WHERE country IS NOT NULL AND TRIM(country) != ''
        ORDER BY country ASC
        """
    )
    fun observeCountries(): Flow<List<String>>

    @Query(
        """
        SELECT * FROM channels
        WHERE (:query = '' OR name LIKE '%' || :query || '%' OR channelId LIKE '%' || :query || '%')
        ORDER BY addedAt DESC, name ASC
        LIMIT :limit
        """
    )
    fun observeChannels(query: String, limit: Int): Flow<List<ChannelEntity>>

    @Query(
        """
        SELECT COUNT(*) FROM channels
        WHERE (:query = '' OR name LIKE '%' || :query || '%' OR channelId LIKE '%' || :query || '%')
        """
    )
    fun observeMatchingCount(query: String): Flow<Int>

    @Query(
        """
        SELECT * FROM channels
        WHERE isPaused = 0 AND nextCheckAt <= :now
        ORDER BY nextCheckAt ASC, activityScore DESC
        LIMIT :batchSize
        """
    )
    suspend fun getNextDueBatch(now: Long, batchSize: Int): List<ChannelEntity>

    @Query(
        """
        SELECT * FROM channels
        WHERE isPaused = 0 AND lastCheckedAt < :sweepStartedAt
        ORDER BY isInitialized ASC, activityScore DESC, lastCheckedAt ASC
        LIMIT :limit
        """
    )
    suspend fun getNextSweepBatch(sweepStartedAt: Long, limit: Int): List<ChannelEntity>

    @Query(
        """
        SELECT * FROM channels
        WHERE isPaused = 0
        ORDER BY isInitialized ASC, activityScore DESC, lastCheckedAt ASC
        LIMIT :limit
        """
    )
    suspend fun getMostActiveForRefresh(limit: Int): List<ChannelEntity>

    @Query(
        """
        SELECT * FROM channels
        WHERE isPaused = 0 AND isInitialized = 0 AND channelId > :afterId
        ORDER BY channelId ASC
        LIMIT :limit
        """
    )
    suspend fun getUninitializedActivePageAfter(afterId: String, limit: Int): List<ChannelEntity>

    @Query(
        """
        SELECT * FROM channels
        WHERE isPaused = 0 AND isInitialized = 1 AND channelId > :afterId
        ORDER BY channelId ASC
        LIMIT :limit
        """
    )
    suspend fun getInitializedActivePageAfter(afterId: String, limit: Int): List<ChannelEntity>

    @Query(
        """
        SELECT * FROM channels
        WHERE isPaused = 0 AND nextCheckAt <= :now AND channelId > :afterId
        ORDER BY channelId ASC
        LIMIT :limit
        """
    )
    suspend fun getDuePageAfter(now: Long, afterId: String, limit: Int): List<ChannelEntity>

    @Query(
        """
        UPDATE channels SET isPaused = :paused, updatedAt = :now
        WHERE channelId = :channelId
        """
    )
    suspend fun setPaused(channelId: String, paused: Boolean, now: Long)

    @Query("DELETE FROM channels WHERE channelId = :channelId")
    suspend fun deleteById(channelId: String)

    @Query("DELETE FROM channels WHERE channelId IN (:ids)")
    suspend fun deleteByIds(ids: List<String>): Int

    @Query("DELETE FROM channels WHERE UPPER(TRIM(COALESCE(country, ''))) IN ('PAKISTAN', 'PK', 'باكستان')")
    suspend fun deletePakistaniChannels(): Int

    @Query("UPDATE channels SET lastCheckedAt = :checkedAt, nextCheckAt = :nextCheckAt, isInitialized = :initialized, lastVideoPublishedAt = :lastVideoPublishedAt, activityScore = :activityScore, consecutiveErrors = :errors WHERE channelId = :channelId")
    suspend fun updatePollState(
        channelId: String,
        checkedAt: Long,
        nextCheckAt: Long,
        initialized: Boolean,
        lastVideoPublishedAt: Long?,
        activityScore: Int,
        errors: Int
    )

    @Query(
        """
        SELECT * FROM channels
        WHERE isPaused = 0 AND (isInitialized = 0 OR nextCheckAt <= :now)
        ORDER BY isInitialized ASC, tier ASC, nextCheckAt ASC
        """
    )
    suspend fun getAllDueActiveChannels(now: Long): List<ChannelEntity>

    @Query("SELECT * FROM channels WHERE isPaused = 0 ORDER BY tier ASC, isInitialized ASC, lastCheckedAt ASC")
    suspend fun getAllActiveChannels(): List<ChannelEntity>

    @Query("SELECT COUNT(*) FROM channels WHERE isPaused = 0 AND tier = :tier")
    fun observeTierCount(tier: Int): Flow<Int>

    @Query("SELECT channelId, uploadsLast30Days, lastVideoPublishedAt, tier, nextCheckAt FROM channels WHERE isPaused = 0")
    suspend fun getActiveTierCandidates(): List<ChannelTierCandidate>

    @Query("UPDATE channels SET tier = :tier WHERE channelId = :channelId")
    suspend fun updateTier(channelId: String, tier: Int)

    @Query("UPDATE channels SET tier = :tier, nextCheckAt = :nextCheckAt WHERE channelId = :channelId")
    suspend fun updateTierAndSchedule(channelId: String, tier: Int, nextCheckAt: Long)

    @Query("SELECT * FROM channels ORDER BY channelId ASC LIMIT :limit OFFSET :offset")
    suspend fun getPage(limit: Int, offset: Int): List<ChannelEntity>

    @Query("SELECT COUNT(*) FROM channels")
    suspend fun getTotalCount(): Int
}

@Dao
interface VideoDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertVideos(videos: List<VideoEntity>)

    @Query("SELECT * FROM videos WHERE videoId IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<VideoEntity>

    @Query("SELECT channelId, videoId FROM videos WHERE channelId IN (:channelIds)")
    suspend fun getExistingByChannels(channelIds: List<String>): List<SeenVideoKey>

    @Query("SELECT * FROM videos WHERE publishedAt > :minPublishedAt ORDER BY lastStatsAt ASC LIMIT :limit")
    suspend fun getVideosNeedingStats(minPublishedAt: Long, limit: Int): List<VideoEntity>

    @Query(
        """
        UPDATE videos SET
            views = :views,
            prevViewsPerHour = :prevVelocity,
            viewsPerHour = :velocity,
            publishedAt = :publishedAt,
            lastStatsAt = :updatedAt,
            hasStats = 1
        WHERE videoId = :videoId
        """
    )
    suspend fun updateStats(
        videoId: String,
        views: Long,
        prevVelocity: Double?,
        velocity: Double,
        publishedAt: Long,
        updatedAt: Long
    )

    @Query("UPDATE videos SET publishedAt = :publishedAt WHERE videoId = :videoId")
    suspend fun updatePublishedAt(videoId: String, publishedAt: Long)

    @Query(
        """
        UPDATE videos SET
            prevViewsPerHour = CASE WHEN hasStats = 1 THEN viewsPerHour ELSE prevViewsPerHour END,
            views = :views,
            viewsPerHour = :velocity,
            publishedAt = :publishedAt,
            lastStatsAt = :updatedAt,
            hasStats = 1
        WHERE videoId = :videoId
        """
    )
    suspend fun updateRssStats(
        videoId: String,
        views: Long,
        velocity: Double,
        publishedAt: Long,
        updatedAt: Long
    )

    @Query("SELECT DISTINCT channelId FROM videos WHERE publishedAt > :minPublishedAt ORDER BY lastStatsAt ASC LIMIT :limit")
    suspend fun getLiveChannelIds(minPublishedAt: Long, limit: Int): List<String>

    @Query("SELECT * FROM videos ORDER BY lastStatsAt ASC LIMIT :limit")
    suspend fun getAllOrderedByLastStats(limit: Int): List<VideoEntity>

    @Query("SELECT COUNT(*) FROM videos WHERE publishedAt > :minPublishedAt")
    suspend fun getLiveCountNow(minPublishedAt: Long): Int

    @Query("SELECT * FROM videos WHERE publishedAt > :minPublishedAt ORDER BY publishedAt DESC, videoId ASC LIMIT :limit OFFSET :offset")
    suspend fun getLiveVideosPage(minPublishedAt: Long, limit: Int, offset: Int): List<VideoEntity>

    @Query(
        """
        SELECT COUNT(*) || ':' || COALESCE(MAX(lastStatsAt), 0) || ':' || COALESCE(MAX(discoveredAt), 0) || ':' || COALESCE(MAX(publishedAt), 0)
        FROM videos WHERE publishedAt > :minPublishedAt
        """
    )
    fun observeLiveSignature(minPublishedAt: Long): Flow<String>

    @Query("SELECT COUNT(*) FROM videos WHERE publishedAt > :minPublishedAt")
    fun observeLiveCount(minPublishedAt: Long): Flow<Int>

    @Query("DELETE FROM videos WHERE publishedAt <= :cutoffTimestamp")
    suspend fun deleteExpiredVideos(cutoffTimestamp: Long): Int

    @Query("DELETE FROM videos WHERE videoId IN (:ids)")
    suspend fun deleteByIds(ids: List<String>): Int

    @Query("DELETE FROM videos WHERE channelId IN (:channelIds)")
    suspend fun deleteByChannelIds(channelIds: List<String>): Int

    @Query("DELETE FROM videos WHERE UPPER(TRIM(COALESCE(channelCountry, ''))) IN ('PAKISTAN', 'PK', 'باكستان')")
    suspend fun deletePakistaniVideos(): Int

    @Query("DELETE FROM videos")
    suspend fun deleteAllVideos(): Int

    @Query(
        """
        UPDATE videos SET
            channelName = :name,
            channelSubs = :subs,
            channelCountry = :country
        WHERE channelId = :channelId
        """
    )
    suspend fun syncChannelMetadata(channelId: String, name: String, subs: Long?, country: String?)
}

@Dao
interface SeenVideoDao {
    @Query("SELECT videoId FROM seen_video_ids WHERE videoId IN (:ids)")
    suspend fun filterExisting(ids: List<String>): List<String>

    @Query("SELECT channelId, videoId FROM seen_video_ids WHERE channelId IN (:channelIds)")
    suspend fun getExistingByChannels(channelIds: List<String>): List<SeenVideoKey>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(items: List<SeenVideoEntity>)

    @Query("SELECT COUNT(*) FROM seen_video_ids")
    fun observeCount(): Flow<Int>
}

@Dao
interface UploadReportDao {
    @Insert
    suspend fun insert(report: UploadReportEntity): Long

    @Query("SELECT * FROM upload_reports ORDER BY timestamp DESC LIMIT 30")
    fun observeRecent(): Flow<List<UploadReportEntity>>
}

@Dao
interface BreakoutAlertDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(alert: BreakoutAlertEntity): Long

    @Query(
        """
        UPDATE breakout_alerts SET
            views = :views,
            viewsPerHour = :viewsPerHour,
            channelName = :channelName,
            channelSubs = :channelSubs,
            channelCountry = :channelCountry,
            publishedAt = :publishedAt
        WHERE videoId = :videoId
        """
    )
    suspend fun updateMetrics(
        videoId: String,
        views: Long,
        viewsPerHour: Double,
        channelName: String,
        channelSubs: Long?,
        channelCountry: String?,
        publishedAt: Long
    )

    @Query("SELECT * FROM breakout_alerts WHERE videoId = :videoId LIMIT 1")
    suspend fun getById(videoId: String): BreakoutAlertEntity?

    @Query(
        """
        UPDATE breakout_alerts SET
            tiktokProbability = :probability,
            tiktokMatchUrl = :matchUrl,
            tiktokMatchTitle = :matchTitle,
            tiktokReason = :reason,
            tiktokCheckedAt = :checkedAt
        WHERE videoId = :videoId
        """
    )
    suspend fun updateTikTokResult(
        videoId: String,
        probability: Int?,
        matchUrl: String?,
        matchTitle: String?,
        reason: String?,
        checkedAt: Long
    )

    @Query("SELECT * FROM breakout_alerts ORDER BY publishedAt DESC, alertedAt DESC LIMIT 200")
    fun observeRecent(): Flow<List<BreakoutAlertEntity>>

    @Query("DELETE FROM breakout_alerts WHERE videoId = :videoId")
    suspend fun deleteById(videoId: String)

    @Query("DELETE FROM breakout_alerts WHERE videoId IN (:videoIds)")
    suspend fun deleteByIds(videoIds: List<String>)

    @Query("DELETE FROM breakout_alerts WHERE channelId IN (:channelIds)")
    suspend fun deleteByChannelIds(channelIds: List<String>): Int

    @Query("DELETE FROM breakout_alerts WHERE UPPER(TRIM(COALESCE(channelCountry, ''))) IN ('PAKISTAN', 'PK', 'باكستان')")
    suspend fun deletePakistaniAlerts(): Int

    @Query(
        """
        DELETE FROM breakout_alerts
        WHERE publishedAt <= :cutoffTimestamp
          AND channelSubs IS NOT NULL
          AND channelSubs >= 0
          AND channelSubs < :greatMaxSubs
          AND viewsPerHour > :greatMinVelocity
        """
    )
    suspend fun deleteExpiredGreatAlarms(
        cutoffTimestamp: Long,
        greatMaxSubs: Long = 5_000L,
        greatMinVelocity: Double = 5_000.0
    ): Int

    @Query("DELETE FROM breakout_alerts")
    suspend fun clearAll()
}

