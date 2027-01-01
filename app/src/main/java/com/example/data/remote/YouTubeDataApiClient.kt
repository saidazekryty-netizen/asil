package com.example.data.remote

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

sealed class VideoStatsResponse {
    data class Success(
        val viewCounts: Map<String, Long>,
        val actualStartTimes: Map<String, Long>,
        val quotaUnitsUsed: Int
    ) : VideoStatsResponse()
    data object MissingApiKey : VideoStatsResponse()
    data object QuotaExceeded : VideoStatsResponse()
    data class Failure(val message: String) : VideoStatsResponse()
}

/**
 * Strictly calls ONLY YouTube Data API v3 `videos.list` (1 quota unit per batch of up to 50 video IDs).
 * Never calls `search.list`.
 * Attaches `X-Android-Package` and `X-Android-Cert` so Android-restricted API keys work on real phones.
 */
class YouTubeDataApiClient(
    private val context: Context? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    private val signingSha1Hex: String? by lazy { computeSigningSha1Hex() }

    fun isBuildConfigKeyConfigured(): Boolean {
        return isValidKey(normalizeKey(BuildConfig.YOUTUBE_API_KEY))
    }

    fun isApiKeyConfigured(overrideKey: String? = null): Boolean {
        return resolveEffectiveKey(overrideKey) != null
    }

    fun getPackageNameOrNull(): String? = context?.packageName?.takeIf { it.isNotBlank() }

    fun getSigningSha1ColonFormatted(): String? {
        val raw = signingSha1Hex ?: return null
        return raw.chunked(2).joinToString(":")
    }

    private fun normalizeKey(raw: String?): String {
        return raw.orEmpty().trim().trim('"', '\'').trim()
    }

    private fun isValidKey(key: String): Boolean {
        return key.isNotEmpty() &&
            key != "MY_YOUTUBE_API_KEY" &&
            !key.equals("null", ignoreCase = true)
    }

    private fun resolveEffectiveKey(overrideKey: String?): String? {
        val custom = normalizeKey(overrideKey)
        if (isValidKey(custom)) return custom
        val buildKey = normalizeKey(BuildConfig.YOUTUBE_API_KEY)
        if (isValidKey(buildKey)) return buildKey
        return null
    }

    suspend fun testApiKey(apiKey: String): VideoStatsResponse = withContext(Dispatchers.IO) {
        val normalized = normalizeKey(apiKey)
        if (!isValidKey(normalized)) return@withContext VideoStatsResponse.MissingApiKey
        executeVideosListRequest(
            videoIds = listOf("jNQXAC9IVRw"),
            apiKey = normalized,
            part = "statistics",
            fields = "items(id,statistics/viewCount)"
        )
    }

    suspend fun fetchVideoViewCounts(
        videoIds: List<String>,
        overrideKey: String? = null
    ): VideoStatsResponse = withContext(Dispatchers.IO) {
        val key = resolveEffectiveKey(overrideKey) ?: return@withContext VideoStatsResponse.MissingApiKey
        val batch = videoIds.distinct().take(50)
        if (batch.isEmpty()) return@withContext VideoStatsResponse.Success(emptyMap(), emptyMap(), 0)
        executeVideosListRequest(
            videoIds = batch,
            apiKey = key,
            part = "statistics,liveStreamingDetails",
            fields = "items(id,statistics/viewCount,liveStreamingDetails/actualStartTime)"
        )
    }

    private fun executeVideosListRequest(
        videoIds: List<String>,
        apiKey: String,
        part: String,
        fields: String
    ): VideoStatsResponse {
        return try {
            val url = "https://www.googleapis.com/youtube/v3/videos"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("part", part)
                .addQueryParameter("id", videoIds.joinToString(","))
                .addQueryParameter("fields", fields)
                .addQueryParameter("key", apiKey)
                .build()

            val requestBuilder = Request.Builder().url(url).get()
            getPackageNameOrNull()?.let { requestBuilder.addHeader("X-Android-Package", it) }
            signingSha1Hex?.let { requestBuilder.addHeader("X-Android-Cert", it) }

            client.newCall(requestBuilder.build()).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val (reason, detail) = parseGoogleApiError(bodyString, response.code)
                    if (response.code == 429 ||
                        reason.equals("quotaExceeded", ignoreCase = true) ||
                        reason.equals("dailyLimitExceeded", ignoreCase = true) ||
                        bodyString.contains("quotaExceeded", ignoreCase = true) ||
                        bodyString.contains("dailyLimitExceeded", ignoreCase = true)
                    ) {
                        return VideoStatsResponse.QuotaExceeded
                    }
                    return VideoStatsResponse.Failure(detail)
                }

                val root = JSONObject(bodyString)
                val items = root.optJSONArray("items")
                val viewsMap = HashMap<String, Long>(videoIds.size)
                val startsMap = HashMap<String, Long>()
                if (items != null) {
                    for (i in 0 until items.length()) {
                        val obj = items.optJSONObject(i) ?: continue
                        val id = obj.optString("id")
                        if (id.isBlank()) continue
                        val views = obj.optJSONObject("statistics")?.optString("viewCount")?.toLongOrNull()
                        if (views != null) {
                            viewsMap[id] = views
                        }
                        val actualStart = obj.optJSONObject("liveStreamingDetails")?.optString("actualStartTime")
                        if (!actualStart.isNullOrBlank()) {
                            val startMs = YouTubeRssFetcher.parseIso8601ToUtcMillis(actualStart)
                            if (startMs > 0L) startsMap[id] = startMs
                        }
                    }
                }
                VideoStatsResponse.Success(
                    viewCounts = viewsMap,
                    actualStartTimes = startsMap,
                    quotaUnitsUsed = 1
                )
            }
        } catch (e: Exception) {
            VideoStatsResponse.Failure(e.message ?: "Network error")
        }
    }

    private fun parseGoogleApiError(body: String, httpCode: Int): Pair<String, String> {
        return try {
            val errorObj = JSONObject(body).optJSONObject("error")
            val message = errorObj?.optString("message").orEmpty().trim()
            val firstError = errorObj?.optJSONArray("errors")?.optJSONObject(0)
            val reason = firstError?.optString("reason").orEmpty().trim()
            val label = when {
                reason.isNotEmpty() && message.isNotEmpty() -> "HTTP $httpCode ($reason): $message"
                message.isNotEmpty() -> "HTTP $httpCode: $message"
                reason.isNotEmpty() -> "HTTP $httpCode ($reason)"
                else -> "HTTP $httpCode"
            }
            reason to label
        } catch (_: Exception) {
            "" to "HTTP $httpCode"
        }
    }

    private fun computeSigningSha1Hex(): String? {
        val ctx = context ?: return null
        return try {
            val pm = ctx.packageManager
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                val signingInfo = info.signingInfo ?: return null
                if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners else signingInfo.signingCertificateHistory
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES).signatures
            }
            val certBytes = signatures?.firstOrNull()?.toByteArray() ?: return null
            val digest = MessageDigest.getInstance("SHA-1").digest(certBytes)
            digest.joinToString("") { byte -> String.format(Locale.US, "%02X", byte) }
        } catch (_: Exception) {
            null
        }
    }
}
