package com.example.data.remote

import com.example.data.model.MonitorConstants
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

data class RssVideoItem(
    val videoId: String,
    val title: String,
    val publishedAt: Long,
    val thumbnailUrl: String,
    val authorName: String?,
    val views: Long? = null
)

data class RssFetchOutcome(
    val items: List<RssVideoItem>,
    val notModified: Boolean = false,
    val etag: String? = null,
    val lastModified: String? = null,
    val recentUploadsCount: Int = 0
)

private data class FeedHeaderCache(
    val etag: String?,
    val lastModified: String?
)

private data class ParsedFeedResult(
    val items: List<RssVideoItem>,
    val recentUploadsCount: Int
)

private data class CachedDnsEntry(
    val addresses: List<InetAddress>,
    val expiresAtMs: Long
)

class RssHttpException(
    val code: Int,
    val retryAfterMs: Long? = null
) : RuntimeException("RSS HTTP $code")

class YouTubeRssFetcher(
    private val client: OkHttpClient = sharedClient
) {
    /**
     * Offset (serverUtcMs - deviceSystemMs) derived from YouTube's authoritative HTTP Date header.
     * Guarantees accurate age calculations and 6-hour expiration even if the device/emulator clock drifts.
     */
    private val serverClockOffsetMs = AtomicLong(0L)
    private val headerCache = ConcurrentHashMap<String, FeedHeaderCache>(8_192)

    fun currentUtcNowMs(): Long = System.currentTimeMillis() + serverClockOffsetMs.get()

    suspend fun fetchLatestVideos(channelId: String): Result<List<RssVideoItem>> =
        fetchFeed(channelId = channelId, allowNotModified = false).map { it.items }

    /**
     * Ultra-fast non-blocking RSS fetch:
     * - Uses OkHttp async `enqueue()` + `suspendCancellableCoroutine` (never blocks Dispatchers.IO threads).
     * - Reuses warm HTTP/2 & HTTP/1.1 sockets with a 160-connection pool and 5-minute DNS cache.
     * - Uses a lightweight zero-pull-parser `indexOf` Atom scanner with early stop on known video IDs.
     * - Keeps ETag/Last-Modified conditional 304 cache sized for 80,000 channels.
     */
    suspend fun fetchFeed(
        channelId: String,
        allowNotModified: Boolean = true,
        etag: String? = null,
        lastModified: String? = null,
        knownVideoIds: Set<String> = emptySet(),
        uploadsWindowStartMs: Long = 0L
    ): Result<RssFetchOutcome> {
        val url = "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId"
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/atom+xml,application/xml;q=0.9,*/*;q=0.8")
            // OkHttp automatically sends Accept-Encoding: gzip and transparently decompresses.
            .get()

        val cached = if (allowNotModified) headerCache[channelId] else null
        val effectiveEtag = etag?.takeIf { it.isNotBlank() } ?: cached?.etag?.takeIf { it.isNotBlank() }
        val effectiveLastMod = lastModified?.takeIf { it.isNotBlank() } ?: cached?.lastModified?.takeIf { it.isNotBlank() }

        if (allowNotModified) {
            effectiveEtag?.let { builder.header("If-None-Match", it) }
            effectiveLastMod?.let { builder.header("If-Modified-Since", it) }
        }

        val call = client.newCall(builder.build())

        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resume(Result.failure(e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { resp ->
                            resp.headers.getDate("Date")?.let { serverDate ->
                                val offset = serverDate.time - System.currentTimeMillis()
                                if (kotlin.math.abs(offset) <= 48L * 3_600_000L) {
                                    serverClockOffsetMs.set(offset)
                                }
                            }
                            if (resp.code == 304) {
                                return@use Result.success(
                                    RssFetchOutcome(
                                        items = emptyList(),
                                        notModified = true,
                                        etag = effectiveEtag,
                                        lastModified = effectiveLastMod,
                                        recentUploadsCount = 0
                                    )
                                )
                            }
                            if (!resp.isSuccessful) {
                                val retryAfterSec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                                return@use Result.failure(
                                    RssHttpException(
                                        code = resp.code,
                                        retryAfterMs = retryAfterSec?.let { it * 1_000L }
                                    )
                                )
                            }
                            val newEtag = resp.header("ETag") ?: effectiveEtag
                            val newLastMod = resp.header("Last-Modified") ?: effectiveLastMod
                            if (!newEtag.isNullOrBlank() || !newLastMod.isNullOrBlank()) {
                                if (headerCache.size > HEADER_CACHE_MAX_SIZE) {
                                    headerCache.clear()
                                }
                                headerCache[channelId] = FeedHeaderCache(etag = newEtag, lastModified = newLastMod)
                            }
                            val body = resp.body ?: return@use Result.failure(IllegalStateException("Empty RSS body"))
                            val xml = body.string()
                            val parsed = parseAtomFeedFast(
                                xml = xml,
                                knownVideoIds = knownVideoIds,
                                uploadsWindowStartMs = uploadsWindowStartMs
                            )
                            Result.success(
                                RssFetchOutcome(
                                    items = parsed.items,
                                    notModified = false,
                                    etag = newEtag,
                                    lastModified = newLastMod,
                                    recentUploadsCount = parsed.recentUploadsCount
                                )
                            )
                        }
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                    if (cont.isActive) {
                        cont.resume(result)
                    }
                }
            })
        }
    }

    /**
     * Ultra-fast direct `indexOf` Atom XML parser:
     * - Avoids XmlPullParser instantiation, namespace processing, and per-tag virtual calls.
     * - Jumps straight across `<entry>` blocks, extracting only videoId, title, published, and views.
     * - Stops immediately when encountering a videoId already present in [knownVideoIds].
     * - Fast-paths entity unescaping (zero allocation when '&' is absent).
     */
    private fun parseAtomFeedFast(
        xml: String,
        knownVideoIds: Set<String>,
        uploadsWindowStartMs: Long
    ): ParsedFeedResult {
        val len = xml.length
        if (len == 0) return ParsedFeedResult(emptyList(), 0)

        val items = ArrayList<RssVideoItem>(15)
        var recentUploadsCount = 0
        var pos = 0

        while (pos < len) {
            val entryStart = xml.indexOf(TAG_ENTRY_OPEN, pos)
            if (entryStart == -1) break
            val contentStart = entryStart + TAG_ENTRY_OPEN_LEN
            val entryEnd = xml.indexOf(TAG_ENTRY_CLOSE, contentStart)
            if (entryEnd == -1) break

            val videoId = extractTagValue(xml, TAG_VIDEO_ID_OPEN, TAG_VIDEO_ID_CLOSE, contentStart, entryEnd)
            if (videoId.isNotEmpty() && videoId in knownVideoIds) {
                // RSS entries are ordered newest first: everything after an existing video is old.
                return ParsedFeedResult(items = items, recentUploadsCount = recentUploadsCount)
            }

            if (videoId.isNotEmpty()) {
                val pubRaw = extractTagValue(xml, TAG_PUBLISHED_OPEN, TAG_PUBLISHED_CLOSE, contentStart, entryEnd)
                val parsedPub = parseIso8601ToUtcMillis(pubRaw)
                if (parsedPub > 0L) {
                    if (uploadsWindowStartMs > 0L && parsedPub >= uploadsWindowStartMs) {
                        recentUploadsCount++
                    }
                    val titleRaw = extractTagValue(xml, TAG_TITLE_OPEN, TAG_TITLE_CLOSE, contentStart, entryEnd)
                    val title = unescapeXmlFast(titleRaw).ifBlank { "فيديو جديد" }
                    val views = extractViewsFast(xml, contentStart, entryEnd)
                    items.add(
                        RssVideoItem(
                            videoId = videoId,
                            title = title,
                            publishedAt = parsedPub,
                            thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
                            authorName = null,
                            views = views
                        )
                    )
                }
            }
            pos = entryEnd + TAG_ENTRY_CLOSE_LEN
        }

        return ParsedFeedResult(items = items, recentUploadsCount = recentUploadsCount)
    }

    private fun extractTagValue(
        xml: String,
        openTag: String,
        closeTag: String,
        from: Int,
        limit: Int
    ): String {
        val openIdx = xml.indexOf(openTag, from)
        if (openIdx == -1 || openIdx >= limit) return ""
        val valStart = openIdx + openTag.length
        val closeIdx = xml.indexOf(closeTag, valStart)
        if (closeIdx == -1 || closeIdx > limit) return ""
        return xml.substring(valStart, closeIdx).trim()
    }

    private fun extractViewsFast(xml: String, from: Int, limit: Int): Long? {
        val tagIdx = xml.indexOf(TAG_MEDIA_STATS, from)
        if (tagIdx == -1 || tagIdx >= limit) return null
        val viewsIdx = xml.indexOf(ATTR_VIEWS, tagIdx)
        if (viewsIdx == -1 || viewsIdx >= limit) return null
        var i = viewsIdx + ATTR_VIEWS_LEN
        var value = 0L
        var hasDigit = false
        while (i < limit) {
            val c = xml[i]
            if (c in '0'..'9') {
                value = value * 10L + (c - '0')
                hasDigit = true
                i++
            } else {
                break
            }
        }
        return if (hasDigit) value else null
    }

    private fun unescapeXmlFast(raw: String): String {
        val firstAmp = raw.indexOf('&')
        if (firstAmp == -1) return raw
        val len = raw.length
        val out = StringBuilder(len)
        out.append(raw, 0, firstAmp)
        var i = firstAmp
        while (i < len) {
            val c = raw[i]
            if (c == '&') {
                val semi = raw.indexOf(';', i + 1)
                if (semi != -1 && semi - i <= 10) {
                    val entity = raw.substring(i + 1, semi)
                    val decoded: String? = when (entity) {
                        "amp" -> "&"
                        "quot" -> "\""
                        "apos" -> "'"
                        "lt" -> "<"
                        "gt" -> ">"
                        else -> if (entity.startsWith("#x") || entity.startsWith("#X")) {
                            entity.substring(2).toIntOrNull(16)?.let { code -> String(Character.toChars(code)) }
                        } else if (entity.startsWith('#')) {
                            entity.substring(1).toIntOrNull(10)?.let { code -> String(Character.toChars(code)) }
                        } else {
                            null
                        }
                    }
                    if (decoded != null) {
                        out.append(decoded)
                        i = semi + 1
                        continue
                    }
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    companion object {
        private const val USER_AGENT = "Mozilla/5.0 (Android; YTMonitor RSS Reader)"
        private const val HEADER_CACHE_MAX_SIZE = 80_000
        private const val DNS_CACHE_TTL_MS = 5L * 60_000L

        private const val TAG_ENTRY_OPEN = "<entry>"
        private const val TAG_ENTRY_OPEN_LEN = TAG_ENTRY_OPEN.length
        private const val TAG_ENTRY_CLOSE = "</entry>"
        private const val TAG_ENTRY_CLOSE_LEN = TAG_ENTRY_CLOSE.length
        private const val TAG_VIDEO_ID_OPEN = "<yt:videoId>"
        private const val TAG_VIDEO_ID_CLOSE = "</yt:videoId>"
        private const val TAG_TITLE_OPEN = "<title>"
        private const val TAG_TITLE_CLOSE = "</title>"
        private const val TAG_PUBLISHED_OPEN = "<published>"
        private const val TAG_PUBLISHED_CLOSE = "</published>"
        private const val TAG_MEDIA_STATS = "<media:statistics"
        private const val ATTR_VIEWS = "views=\""
        private const val ATTR_VIEWS_LEN = ATTR_VIEWS.length

        private val dnsCache = ConcurrentHashMap<String, CachedDnsEntry>(8)

        private val cachedDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val now = System.currentTimeMillis()
                val cached = dnsCache[hostname]
                if (cached != null && now < cached.expiresAtMs) {
                    return cached.addresses
                }
                val resolved = Dns.SYSTEM.lookup(hostname)
                if (resolved.isNotEmpty()) {
                    dnsCache[hostname] = CachedDnsEntry(
                        addresses = resolved,
                        expiresAtMs = now + DNS_CACHE_TTL_MS
                    )
                }
                return resolved
            }
        }

        val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(cachedDns)
                .connectionPool(ConnectionPool(96, 5, TimeUnit.MINUTES))
                .dispatcher(
                    Dispatcher().apply {
                        maxRequests = 96
                        maxRequestsPerHost = 96
                    }
                )
                .connectTimeout(MonitorConstants.RSS_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(MonitorConstants.RSS_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .callTimeout(8, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        /**
         * Pure, locale-independent, timezone-exact ISO-8601 parser -> UTC epoch milliseconds.
         * Handles formats like:
         * - 2026-12-28T12:00:19+00:00
         * - 2026-12-28T12:00:19Z
         * - 2026-12-28T15:00:19+03:00
         * - 2026-12-28T04:00:19.123-08:00
         */
        fun parseIso8601ToUtcMillis(raw: String): Long {
            val s = raw.trim()
            if (s.length < 20) return 0L
            if (s[4] != '-' || s[7] != '-' || (s[10] != 'T' && s[10] != 't' && s[10] != ' ') ||
                s[13] != ':' || s[16] != ':'
            ) {
                return 0L
            }
            val year = parseDigits(s, 0, 4) ?: return 0L
            val month = parseDigits(s, 5, 2) ?: return 0L
            val day = parseDigits(s, 8, 2) ?: return 0L
            val hour = parseDigits(s, 11, 2) ?: return 0L
            val minute = parseDigits(s, 14, 2) ?: return 0L
            val second = parseDigits(s, 17, 2) ?: return 0L

            if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
                return 0L
            }

            var idx = 19
            var millis = 0L
            if (idx < s.length && s[idx] == '.') {
                idx++
                var fracWeight = 100
                while (idx < s.length && s[idx] in '0'..'9') {
                    if (fracWeight > 0) {
                        millis += (s[idx] - '0') * fracWeight
                        fracWeight /= 10
                    }
                    idx++
                }
            }

            val offsetMinutes: Int = when {
                idx >= s.length -> 0
                s[idx] == 'Z' || s[idx] == 'z' -> 0
                s[idx] == '+' || s[idx] == '-' -> {
                    val sign = if (s[idx] == '+') 1 else -1
                    idx++
                    val tzHour = parseDigits(s, idx, 2) ?: return 0L
                    idx += 2
                    if (idx < s.length && s[idx] == ':') idx++
                    val tzMin = if (idx + 2 <= s.length) parseDigits(s, idx, 2) ?: 0 else 0
                    sign * (tzHour * 60 + tzMin)
                }
                else -> return 0L
            }

            val epochDays = daysFromCivil(year, month, day)
            val totalSeconds = epochDays * 86_400L + hour * 3_600L + minute * 60L + second - offsetMinutes * 60L
            return totalSeconds * 1_000L + millis
        }

        private fun parseDigits(s: String, start: Int, len: Int): Int? {
            if (start + len > s.length) return null
            var result = 0
            for (i in start until start + len) {
                val c = s[i]
                if (c < '0' || c > '9') return null
                result = result * 10 + (c - '0')
            }
            return result
        }

        // Howard Hinnant's exact civil-date to Unix epoch days algorithm (proleptic Gregorian, UTC).
        private fun daysFromCivil(y: Int, m: Int, d: Int): Long {
            val adjY = (if (m <= 2) y - 1 else y).toLong()
            val era = if (adjY >= 0) adjY / 400 else (adjY - 399) / 400
            val yoe = adjY - era * 400
            val adjM = m.toLong()
            val doy = (153L * (if (adjM > 2) adjM - 3 else adjM + 9) + 2L) / 5L + d.toLong() - 1L
            val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
            return era * 146_097L + doe - 719_468L
        }
    }
}
