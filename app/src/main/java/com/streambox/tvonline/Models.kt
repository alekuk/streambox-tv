package com.streambox.tvonline

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private const val XMLTV_RELEVANT_HOURS = 48L
private const val XMLTV_MAX_PROGRAMS_PER_CHANNEL = 32

data class EpgProgram(
    val timeRange: String,
    val title: String,
    val description: String,
    val progressPercent: Int = 50,
    val startTimeMillis: Long? = null,
    val endTimeMillis: Long? = null
)

data class TvChannel(
    val id: String,
    val number: Int,
    val name: String,
    val category: String,
    val streamUrl: String,
    val epg: List<EpgProgram> = emptyList(),
    val epgId: String? = null,
    val logoUrl: String? = null
)

data class XmlTvGuide(
    val channelNames: Map<String, List<String>>,
    val programsByChannel: Map<String, List<EpgProgram>>
) {
    fun programsFor(channel: TvChannel): List<EpgProgram> {
        channel.epgId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { id -> programsByChannel[id]?.takeIf { it.isNotEmpty() } }
            ?.let { return it }

        val normalizedName = normalizeChannelName(channel.name)
        if (normalizedName.length < 3) return emptyList()

        val matchedId = channelNames.entries.firstOrNull { (_, names) ->
            names.any { displayName ->
                val normalizedDisplayName = normalizeChannelName(displayName)
                normalizedDisplayName.length >= 3 &&
                    (normalizedDisplayName == normalizedName ||
                        normalizedDisplayName.contains(normalizedName) ||
                        normalizedName.contains(normalizedDisplayName))
            }
        }?.key

        return matchedId?.let { programsByChannel[it] }.orEmpty()
    }

    private fun normalizeChannelName(value: String): String =
        value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
}

private fun parseXmlTvTime(value: String): Long? {
    val match = Regex("""^\s*(\d{14})(?:\s*([+-]\d{4}))?""").find(value) ?: return null
    val date = match.groupValues[1]
    val offset = match.groupValues[2]
    val pattern = if (offset.isEmpty()) "yyyyMMddHHmmss" else "yyyyMMddHHmmss Z"
    val dateValue = if (offset.isEmpty()) date else "$date $offset"
    val formatter = SimpleDateFormat(pattern, Locale.US).apply {
        isLenient = false
        if (offset.isEmpty()) timeZone = TimeZone.getDefault()
    }
    return runCatching { formatter.parse(dateValue)?.time }.getOrNull()
}

object XmlTvGuideParser {
    fun parse(input: InputStream, nowMillis: Long = System.currentTimeMillis()): XmlTvGuide {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, null)

        val channelNames = mutableMapOf<String, MutableSet<String>>()
        val programs = mutableMapOf<String, MutableList<EpgProgram>>()
        var currentChannelId: String? = null
        var currentProgram: ProgrammeBuilder? = null
        var event = parser.eventType

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name.lowercase(Locale.ROOT)) {
                    "channel" -> {
                        currentChannelId = parser.getAttributeValue(null, "id")?.trim()
                    }
                    "display-name" -> {
                        val displayName = parser.nextText().trim()
                        currentChannelId
                            ?.takeIf { displayName.isNotEmpty() }
                            ?.let { channelNames.getOrPut(it) { linkedSetOf() }.add(displayName) }
                    }
                    "programme" -> {
                        currentProgram = ProgrammeBuilder(
                            channelId = parser.getAttributeValue(null, "channel")?.trim().orEmpty(),
                            start = parser.getAttributeValue(null, "start").orEmpty(),
                            stop = parser.getAttributeValue(null, "stop").orEmpty()
                        )
                    }
                    "title" -> currentProgram?.title = parser.nextText().trim()
                    "desc" -> currentProgram?.description = parser.nextText().trim()
                }

                XmlPullParser.END_TAG -> when (parser.name.lowercase(Locale.ROOT)) {
                    "channel" -> currentChannelId = null
                    "programme" -> {
                        val finishedProgram = currentProgram
                        if (finishedProgram != null && finishedProgram.channelId.isNotEmpty()) {
                            finishedProgram.toEpgProgram(nowMillis)?.let { program ->
                                programs.getOrPut(finishedProgram.channelId) { mutableListOf() }
                                    .add(program)
                            }
                        }
                        currentProgram = null
                    }
                }
            }
            event = parser.next()
        }

        return XmlTvGuide(
            channelNames = channelNames.mapValues { (_, names) -> names.toList() },
            programsByChannel = programs.mapValues { (_, items) ->
                items.sortedBy { it.startTimeMillis ?: Long.MAX_VALUE }
                    .take(XMLTV_MAX_PROGRAMS_PER_CHANNEL)
            }
        )
    }

    private data class ProgrammeBuilder(
        val channelId: String,
        val start: String,
        val stop: String,
        var title: String = "",
        var description: String = ""
    ) {
        fun toEpgProgram(nowMillis: Long): EpgProgram? {
            val startMillis = parseXmlTvTime(start) ?: return null
            val endMillis = parseXmlTvTime(stop) ?: return null
            if (endMillis <= startMillis) return null
            if (endMillis < nowMillis || startMillis > nowMillis + XMLTV_RELEVANT_HOURS * 60 * 60 * 1000) {
                return null
            }

            val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
            val progress = if (nowMillis in startMillis until endMillis) {
                (((nowMillis - startMillis) * 100) / (endMillis - startMillis)).toInt().coerceIn(0, 100)
            } else {
                0
            }

            return EpgProgram(
                timeRange = "${timeFormat.format(startMillis)}–${timeFormat.format(endMillis)}",
                title = title.ifBlank { "Передача без названия" },
                description = description,
                progressPercent = progress,
                startTimeMillis = startMillis,
                endTimeMillis = endMillis
            )
        }
    }

}

object M3uPlaylistParser {
    fun parse(rawM3u: String): List<TvChannel> {
        val channels = mutableListOf<TvChannel>()
        val lines = rawM3u.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var currentTitle = "ТВ Канал"
        var currentCategory = "Общие"
        var currentEpgId: String? = null
        var currentLogoUrl: String? = null
        var index = 1

        for (line in lines) {
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                val groupMatch = Regex("""group-title="([^"]+)"""").find(line)
                if (groupMatch != null) {
                    currentCategory = groupMatch.groupValues[1]
                }
                currentEpgId = Regex("""tvg-id="([^"]+)"""").find(line)
                    ?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                currentLogoUrl = Regex("""tvg-logo="([^"]+)"""").find(line)
                    ?.groupValues?.get(1)
                    ?.takeIf { it.startsWith("https://", ignoreCase = true) }
                val commaIndex = line.lastIndexOf(',')
                if (commaIndex != -1 && commaIndex + 1 < line.length) {
                    currentTitle = line.substring(commaIndex + 1).trim()
                }
            } else if (line.startsWith("http://") || line.startsWith("https://")) {
                channels.add(
                    TvChannel(
                        id = "m3u_$index",
                        number = index,
                        name = currentTitle,
                        category = currentCategory,
                        streamUrl = line,
                        epg = listOf(
                            EpgProgram("LIVE", "Прямой эфир • $currentTitle", "Потоковое вещание HLS/M3U8", 50)
                        ),
                        epgId = currentEpgId,
                        logoUrl = currentLogoUrl
                    )
                )
                index++
                currentTitle = "ТВ Канал $index"
                currentEpgId = null
                currentLogoUrl = null
            }
        }
        return channels
    }
}
