package com.example.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class VerifiedVideoTiming(
    val publishedAtMs: Long,
    val views: Long? = null,
    val shouldExclude: Boolean = false,
    val isLiveNow: Boolean = false,
    val isVerified: Boolean = true
)

private data class CachedVerification(
    val result: VerifiedVideoTiming,
    val cachedAtMs: Long,
    val ttlMs: Long
)

/**
 * Verifies a candidate video's TRUE publish / stream start time directly against YouTube's
 * watch-page metadata. Free Atom RSS `<published>` is inaccurate for live streams and
 * scheduled premieres (e.g., showing "3 hours ago" for a stream that aired 18 hours ago,
 * or flagging an upcoming premiere as already published).
 *
 * Includes:
 * - EU/UK consent cookie (`SOCS`) so cloud/emulator IPs never hit a consent interstitial.
 * - Scoped `ytInitialPlayerResponse` parsing so sidebar recommendations never cause false exclusions.
 * - Bounded in-memory caching so aged-out (>6h) videos are never re-downloaded redundantly.
 * - Support for `publishDate.simpleText` fallback and `"a/an <unit> ago"` phrasing.
 */
class YouTubeWatchTimeVerifier(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(64, 3, TimeUnit.MINUTES))
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 96
                maxRequestsPerHost = 64
            }
        )
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
) {
    private val cache = ConcurrentHashMap<String, CachedVerification>()

    suspend fun verifyTiming(
        videoId: String,
        rssPublishedAtMs: Long,
        nowUtcMs: Long,
        forceRefresh: Boolean = false
    ): VerifiedVideoTiming = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            val cached = cache[videoId]
            if (cached != null && (nowUtcMs - cached.cachedAtMs) < cached.ttlMs) {
                return@withContext cached.result
            }
        }

        // One lightweight retry on transient IO errors
        for (attempt in 0..1) {
            try {
                val request = Request.Builder()
                    .url("https://www.youtube.com/watch?v=$videoId")
                    .header("User-Agent", USER_AGENT)
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Cookie", CONSENT_COOKIE)
                    .get()
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext VerifiedVideoTiming(
                            publishedAtMs = rssPublishedAtMs,
                            isVerified = false
                        )
                    }
                    val html = response.body?.string()
                        ?: return@withContext VerifiedVideoTiming(
                            publishedAtMs = rssPublishedAtMs,
                            isVerified = false
                        )

                    val result = parseWatchHtml(html, rssPublishedAtMs, nowUtcMs)
                    if (result.isVerified) {
                        val isTooOld = (nowUtcMs - result.publishedAtMs) >= SIX_HOURS_MS
                        val ttl = when {
                            isTooOld && !result.shouldExclude -> EXPIRED_CACHE_TTL_MS
                            result.shouldExclude -> UPCOMING_CACHE_TTL_MS
                            else -> LIVE_CACHE_TTL_MS
                        }
                        storeInCache(videoId, result, nowUtcMs, ttl)
                    }
                    return@withContext result
                }
            } catch (_: IOException) {
                // retry once
            } catch (_: Exception) {
                break
            }
        }
        VerifiedVideoTiming(
            publishedAtMs = rssPublishedAtMs,
            isVerified = false
        )
    }

    private fun storeInCache(
        videoId: String,
        result: VerifiedVideoTiming,
        nowUtcMs: Long,
        ttlMs: Long
    ) {
        if (cache.size > MAX_CACHE_ENTRIES) {
            val cutoff = nowUtcMs
            val it = cache.entries.iterator()
            var removed = 0
            while (it.hasNext() && removed < 500) {
                val entry = it.next()
                if ((cutoff - entry.value.cachedAtMs) >= entry.value.ttlMs) {
                    it.remove()
                    removed++
                }
            }
            if (cache.size > MAX_CACHE_ENTRIES) {
                cache.clear()
            }
        }
        cache[videoId] = CachedVerification(result, nowUtcMs, ttlMs)
    }

    private fun parseWatchHtml(
        html: String,
        rssPublishedAtMs: Long,
        nowUtcMs: Long
    ): VerifiedVideoTiming {
        val playerSection = extractPlayerResponseSection(html)
        val dateText = DATE_TEXT_REGEX.find(html)?.groupValues?.getOrNull(1).orEmpty()
            .ifBlank { PUBLISH_DATE_TEXT_REGEX.find(html)?.groupValues?.getOrNull(1).orEmpty() }
        val relLabel = RELATIVE_LABEL_REGEX.find(html)?.groupValues?.getOrNull(1).orEmpty()
        val views = ORIGINAL_VIEW_COUNT_REGEX.find(html)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: VIEW_COUNT_REGEX.find(playerSection)?.groupValues?.getOrNull(1)?.toLongOrNull()

        val isLiveNow = playerSection.contains("\"isLive\":true") ||
            playerSection.contains("\"isLiveNow\":true") ||
            dateText.startsWith("Started streaming", ignoreCase = true)
        val isUpcomingFlag = playerSection.contains("\"isUpcoming\":true") ||
            dateText.startsWith("Premieres ", ignoreCase = true) ||
            dateText.startsWith("Scheduled for", ignoreCase = true) ||
            dateText.startsWith("Waiting for", ignoreCase = true)

        if (isUpcomingFlag) {
            return VerifiedVideoTiming(
                publishedAtMs = rssPublishedAtMs,
                views = views,
                shouldExclude = true,
                isVerified = true
            )
        }

        // If startTimestamp exists in the main player response and is still in the future, it has not aired yet
        val startRaw = START_TIMESTAMP_REGEX.find(playerSection)?.groupValues?.getOrNull(1)
        if (!startRaw.isNullOrBlank()) {
            val startMs = YouTubeRssFetcher.parseIso8601ToUtcMillis(startRaw)
            if (startMs > nowUtcMs + 5L * 60_000L) {
                return VerifiedVideoTiming(
                    publishedAtMs = startMs,
                    views = views,
                    shouldExclude = true,
                    isVerified = true
                )
            }
            if (startMs > 0L) {
                return VerifiedVideoTiming(
                    publishedAtMs = startMs,
                    views = views,
                    isLiveNow = isLiveNow,
                    isVerified = true
                )
            }
        }

        val dateTextAgeMs = parseRelativeAgeMs(dateText)
        val relLabelAgeMs = parseRelativeAgeMs(relLabel)
        val isStreamOrPremiere = dateText.contains("stream", ignoreCase = true) ||
            dateText.contains("premier", ignoreCase = true) ||
            relLabel.contains("stream", ignoreCase = true) ||
            relLabel.contains("premier", ignoreCase = true)

        val chosenAgeMs = when {
            isStreamOrPremiere && dateTextAgeMs != null -> dateTextAgeMs
            isStreamOrPremiere && relLabelAgeMs != null -> relLabelAgeMs
            relLabelAgeMs != null -> relLabelAgeMs
            dateTextAgeMs != null -> dateTextAgeMs
            else -> null
        }

        if (chosenAgeMs != null) {
            val estimatedPubMs = nowUtcMs - chosenAgeMs
            val finalPubMs = when {
                // For streams/premieres, ALWAYS trust the watch page's real start/air time
                isStreamOrPremiere -> estimatedPubMs
                // For standard uploads, keep RSS's exact seconds if within 90 min of watch page
                abs(rssPublishedAtMs - estimatedPubMs) <= 90L * 60_000L -> rssPublishedAtMs
                else -> estimatedPubMs
            }
            return VerifiedVideoTiming(
                publishedAtMs = finalPubMs,
                views = views,
                isLiveNow = isLiveNow,
                isVerified = true
            )
        }

        // If we got neither dateText nor relLabel, the response may have been a consent/interstitial page
        val gotRealMetadata = dateText.isNotBlank() || views != null || playerSection.isNotBlank()
        return VerifiedVideoTiming(
            publishedAtMs = rssPublishedAtMs,
            views = views,
            isLiveNow = isLiveNow,
            isVerified = gotRealMetadata
        )
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private const val CONSENT_COOKIE = "SOCS=CAESEwgDEgk2MTQ0OTQzODQaAmVuIAEaBgiA_LyaBg"

        private const val SIX_HOURS_MS = 6L * 60L * 60L * 1000L
        private const val EXPIRED_CACHE_TTL_MS = 6L * 60L * 60L * 1000L
        private const val UPCOMING_CACHE_TTL_MS = 15L * 60L * 1000L
        private const val LIVE_CACHE_TTL_MS = 5L * 60L * 1000L
        private const val MAX_CACHE_ENTRIES = 12_000

        private val DATE_TEXT_REGEX = Regex(""""dateText":\{"simpleText":"([^"]+)"""")
        private val PUBLISH_DATE_TEXT_REGEX = Regex(""""publishDate":\{"simpleText":"([^"]+)"""")
        private val RELATIVE_LABEL_REGEX = Regex(""""relativeDateText":\{"accessibility":\{"accessibilityData":\{"label":"([^"]+)"""")
        private val START_TIMESTAMP_REGEX = Regex(""""startTimestamp":"([^"]+)"""")
        private val ORIGINAL_VIEW_COUNT_REGEX = Regex(""""originalViewCount":"(\d+)"""")
        private val VIEW_COUNT_REGEX = Regex(""""viewCount":"(\d+)"""")
        private val REL_AGE_REGEX = Regex(
            """(\d+|a|an)\s+(second|minute|hour|day|week|month|year)s?\s+ago""",
            RegexOption.IGNORE_CASE
        )

        private fun extractPlayerResponseSection(html: String): String {
            val markers = listOf("var ytInitialPlayerResponse =", "ytInitialPlayerResponse =")
            for (marker in markers) {
                val start = html.indexOf(marker)
                if (start >= 0) {
                    val end = html.indexOf("</script>", start)
                    if (end > start) {
                        return html.substring(start, end)
                    }
                }
            }
            return ""
        }

        fun parseRelativeAgeMs(text: String): Long? {
            if (text.isBlank()) return null
            if (text.contains("just now", ignoreCase = true) || text.contains("moments ago", ignoreCase = true)) {
                return 30_000L
            }
            val match = REL_AGE_REGEX.find(text) ?: return null
            val rawAmt = match.groupValues[1].lowercase()
            val amount = if (rawAmt == "a" || rawAmt == "an") 1L else (rawAmt.toLongOrNull() ?: return null)
            val unitMs = when (match.groupValues[2].lowercase()) {
                "second" -> 1_000L
                "minute" -> 60_000L
                "hour" -> 3_600_000L
                "day" -> 86_400_000L
                "week" -> 7L * 86_400_000L
                "month" -> 30L * 86_400_000L
                "year" -> 365L * 86_400_000L
                else -> return null
            }
            return amount * unitMs
        }
    }
}
