package com.example.data.parser

import android.util.JsonReader
import android.util.JsonToken
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale

data class ParsedChannelRecord(
    val channelId: String?,
    val name: String?,
    val subs: Long?,
    val videos: Int?,
    val country: String?,
    val joined: String?,
    val desc: String?,
    val tier: Int? = null,
    val rejectionReason: String? = null
)

object ChannelFileParser {

    private val CHANNEL_ID_REGEX = Regex("^UC[a-zA-Z0-9_-]{20,26}$")
    private val ID_KEYS = setOf("id", "channelid", "channel_id", "ytchannelid", "yt_channel_id")
    private val NAME_KEYS = setOf("name", "channelname", "channel_name", "title", "channeltitle")
    private val SUBS_KEYS = setOf("subs", "subscribers", "subscribercount", "channelsubscribercount", "channel_subscriber_count")
    private val VIDEOS_KEYS = setOf("videos", "videocount", "channelvideocount", "channel_video_count")
    private val COUNTRY_KEYS = setOf("country", "channelcountry", "channel_country")
    private val JOINED_KEYS = setOf("joined", "joinedat", "channeljoinedat", "channel_joined_at", "createdat")
    private val DESC_KEYS = setOf("desc", "description", "channeldescription", "channel_description")
    private val TIER_KEYS = setOf("tier", "channeltier")

    const val REASON_MISSING_ID = "معرّف القناة مفقود"
    const val REASON_INVALID_ID = "معرّف القناة غير صالح (يجب أن يبدأ بـ UC)"
    const val REASON_MISSING_NAME = "اسم القناة مفقود"
    const val REASON_MALFORMED_ROW = "سطر غير صالح أو تالف"
    const val REASON_DUPLICATE_IN_FILE = "مكرر داخل نفس الملف (تم الاحتفاظ بالنسخة الأحدث)"

    suspend fun parseStream(
        inputStream: InputStream,
        fileName: String,
        onRecord: suspend (ParsedChannelRecord) -> Unit
    ) {
        val buffered = BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8), 32 * 1024)
        buffered.mark(4096)
        var firstNonWs: Int
        do {
            firstNonWs = buffered.read()
        } while (firstNonWs == '\uFEFF'.code || (firstNonWs != -1 && firstNonWs.toChar().isWhitespace()))
        buffered.reset()

        val lowerName = fileName.lowercase(Locale.US)
        val isJson = firstNonWs == '['.code || firstNonWs == '{'.code || lowerName.endsWith(".json")
        if (isJson) {
            parseJson(buffered, onRecord)
        } else {
            parseCsv(buffered, onRecord)
        }
    }

    private suspend fun parseJson(reader: BufferedReader, onRecord: suspend (ParsedChannelRecord) -> Unit) {
        // Strip UTF-8 BOM if present at start
        reader.mark(4)
        val firstChar = reader.read()
        if (firstChar != '\uFEFF'.code && firstChar != -1) {
            reader.reset()
        }

        val jsonReader = JsonReader(reader)
        jsonReader.isLenient = true
        when (jsonReader.peek()) {
            JsonToken.BEGIN_ARRAY -> {
                jsonReader.beginArray()
                while (jsonReader.hasNext()) {
                    if (jsonReader.peek() == JsonToken.BEGIN_OBJECT) {
                        onRecord(readChannelObject(jsonReader))
                    } else {
                        jsonReader.skipValue()
                        onRecord(ParsedChannelRecord(null, null, null, null, null, null, null, rejectionReason = REASON_MALFORMED_ROW))
                    }
                }
                jsonReader.endArray()
            }
            JsonToken.BEGIN_OBJECT -> {
                jsonReader.beginObject()
                var handledArray = false
                val singleFields = mutableMapOf<String, String?>()
                while (jsonReader.hasNext()) {
                    val key = jsonReader.nextName()
                    val norm = normalizeKey(key)
                    if (jsonReader.peek() == JsonToken.BEGIN_ARRAY && (norm == "channels" || norm == "items" || norm == "data")) {
                        handledArray = true
                        jsonReader.beginArray()
                        while (jsonReader.hasNext()) {
                            if (jsonReader.peek() == JsonToken.BEGIN_OBJECT) {
                                onRecord(readChannelObject(jsonReader))
                            } else {
                                jsonReader.skipValue()
                                onRecord(ParsedChannelRecord(null, null, null, null, null, null, null, rejectionReason = REASON_MALFORMED_ROW))
                            }
                        }
                        jsonReader.endArray()
                    } else {
                        singleFields[norm] = readScalarAsString(jsonReader)
                    }
                }
                jsonReader.endObject()
                if (!handledArray && singleFields.isNotEmpty()) {
                    onRecord(buildRecord(singleFields))
                }
            }
            else -> throw IllegalArgumentException("بنية ملف JSON غير مدعومة")
        }
    }

    private fun readChannelObject(jsonReader: JsonReader): ParsedChannelRecord {
        val fields = mutableMapOf<String, String?>()
        jsonReader.beginObject()
        while (jsonReader.hasNext()) {
            val name = normalizeKey(jsonReader.nextName())
            fields[name] = readScalarAsString(jsonReader)
        }
        jsonReader.endObject()
        return buildRecord(fields)
    }

    private fun readScalarAsString(jsonReader: JsonReader): String? {
        return when (jsonReader.peek()) {
            JsonToken.NULL -> {
                jsonReader.nextNull()
                null
            }
            JsonToken.STRING -> jsonReader.nextString()
            JsonToken.NUMBER -> jsonReader.nextString()
            JsonToken.BOOLEAN -> jsonReader.nextBoolean().toString()
            else -> {
                jsonReader.skipValue()
                null
            }
        }
    }

    private suspend fun parseCsv(reader: BufferedReader, onRecord: suspend (ParsedChannelRecord) -> Unit) {
        var headerLine = readCsvLogicalLine(reader) ?: return
        headerLine = headerLine.removePrefix("\uFEFF")
        while (headerLine.isBlank()) {
            headerLine = readCsvLogicalLine(reader) ?: return
        }

        val delimiter = detectDelimiter(headerLine)
        val headers = splitCsvLine(headerLine, delimiter).map { normalizeKey(it) }
        if (headers.isEmpty()) return

        while (true) {
            val line = readCsvLogicalLine(reader) ?: break
            if (line.isBlank()) continue
            val values = splitCsvLine(line, delimiter)
            if (values.size == 1 && values[0].isBlank()) continue

            val map = HashMap<String, String?>(headers.size)
            for (i in headers.indices) {
                val value = if (i < values.size) values[i].trim() else ""
                map[headers[i]] = value.ifEmpty { null }
            }
            onRecord(buildRecord(map))
        }
    }

    private fun readCsvLogicalLine(reader: BufferedReader): String? {
        val first = reader.readLine() ?: return null
        var combined = first
        while (countUnescapedQuotes(combined) % 2 != 0) {
            val next = reader.readLine() ?: break
            combined = "$combined\n$next"
        }
        return combined
    }

    private fun countUnescapedQuotes(text: String): Int {
        var count = 0
        for (ch in text) {
            if (ch == '"') count++
        }
        return count
    }

    private fun detectDelimiter(header: String): Char {
        val semicolons = header.count { it == ';' }
        val commas = header.count { it == ',' }
        val tabs = header.count { it == '\t' }
        return when {
            semicolons >= commas && semicolons >= tabs && semicolons > 0 -> ';'
            tabs >= commas && tabs > 0 -> '\t'
            else -> ','
        }
    }

    private fun splitCsvLine(line: String, delimiter: Char): List<String> {
        val result = ArrayList<String>(12)
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        current.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == delimiter && !inQuotes -> {
                    result.add(current.toString())
                    current.setLength(0)
                }
                else -> current.append(ch)
            }
            i++
        }
        result.add(current.toString())
        return result
    }

    private fun normalizeKey(raw: String): String {
        return raw.removePrefix("\uFEFF")
            .trim()
            .trim('"')
            .lowercase(Locale.US)
            .replace("-", "")
            .replace(" ", "")
    }

    private fun findValue(map: Map<String, String?>, keys: Set<String>): String? {
        for (k in keys) {
            val v = map[k]?.trim()
            if (!v.isNullOrEmpty()) return v
        }
        return null
    }

    private fun buildRecord(map: Map<String, String?>): ParsedChannelRecord {
        val rawId = findValue(map, ID_KEYS)
        if (rawId.isNullOrBlank()) {
            return ParsedChannelRecord(null, null, null, null, null, null, null, rejectionReason = REASON_MISSING_ID)
        }
        val cleanId = rawId.trim()
        if (!CHANNEL_ID_REGEX.matches(cleanId)) {
            return ParsedChannelRecord(cleanId, null, null, null, null, null, null, rejectionReason = REASON_INVALID_ID)
        }
        val name = findValue(map, NAME_KEYS)
        if (name.isNullOrBlank()) {
            return ParsedChannelRecord(cleanId, null, null, null, null, null, null, rejectionReason = REASON_MISSING_NAME)
        }
        val subs = parseLong(findValue(map, SUBS_KEYS))
        val videos = parseInt(findValue(map, VIDEOS_KEYS))
        val country = findValue(map, COUNTRY_KEYS)?.uppercase(Locale.US)
        val joined = normalizeDate(findValue(map, JOINED_KEYS))
        val desc = findValue(map, DESC_KEYS)
        val tier = parseInt(findValue(map, TIER_KEYS))

        return ParsedChannelRecord(
            channelId = cleanId,
            name = name,
            subs = subs,
            videos = videos,
            country = country,
            joined = joined,
            desc = desc,
            tier = tier,
            rejectionReason = null
        )
    }

    private fun parseLong(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.replace(",", "").replace(" ", "").trim()
        cleaned.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
        return cleaned.toDoubleOrNull()?.toLong()?.coerceAtLeast(0L)
    }

    private fun parseInt(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.replace(",", "").replace(" ", "").trim()
        cleaned.toIntOrNull()?.let { return it.coerceAtLeast(0) }
        return cleaned.toDoubleOrNull()?.toInt()?.coerceAtLeast(0)
    }

    private fun normalizeDate(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        // Convert DD/MM/YYYY (e.g. 25/08/2025) to ISO YYYY-MM-DD
        val slashParts = trimmed.split('/')
        if (slashParts.size == 3 && slashParts[2].length == 4) {
            val day = slashParts[0].padStart(2, '0')
            val month = slashParts[1].padStart(2, '0')
            val year = slashParts[2]
            return "$year-$month-$day"
        }
        return trimmed
    }
}
