package com.streambox.tvonline

import android.text.Html
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

private const val TRANSLATION_ENDPOINT = "https://api.mymemory.translated.net/get"

const val MAX_TRANSLATION_CHARACTERS = 500

/** Source languages available for manual selection; Android 14+ can also detect speech automatically. */
enum class TranslationLanguage(val label: String, val code: String) {
    AUTO("Автоопределение", "auto"),
    RUSSIAN("Русский", "ru"),
    ENGLISH("Английский", "en"),
    KOREAN("Корейский", "ko"),
    KAZAKH("Казахский", "kk"),
    TURKISH("Турецкий", "tr"),
    GERMAN("Немецкий", "de"),
    FRENCH("Французский", "fr"),
    SPANISH("Испанский", "es"),
    JAPANESE("Японский", "ja"),
    CHINESE_SIMPLIFIED("Китайский (упрощённый)", "zh-CN"),
    CHINESE_TRADITIONAL("Китайский (традиционный)", "zh-TW"),
    UKRAINIAN("Украинский", "uk"),
    BELARUSIAN("Белорусский", "be"),
    PORTUGUESE("Португальский", "pt"),
    ITALIAN("Итальянский", "it"),
    POLISH("Польский", "pl"),
    DUTCH("Нидерландский", "nl"),
    ARABIC("Арабский", "ar"),
    HINDI("Хинди", "hi"),
    VIETNAMESE("Вьетнамский", "vi"),
    THAI("Тайский", "th"),
    INDONESIAN("Индонезийский", "id"),
    PERSIAN("Персидский", "fa"),
    HEBREW("Иврит", "he"),
    GREEK("Греческий", "el"),
    SWEDISH("Шведский", "sv"),
    NORWEGIAN("Норвежский", "no"),
    FINNISH("Финский", "fi"),
    CZECH("Чешский", "cs"),
    ROMANIAN("Румынский", "ro"),
    SERBIAN("Сербский", "sr"),
    CROATIAN("Хорватский", "hr"),
    BULGARIAN("Болгарский", "bg"),
    URDU("Урду", "ur"),
    BENGALI("Бенгальский", "bn"),
    TAGALOG("Тагальский", "tl");

    companion object {
        fun fromLanguageTag(languageTag: String): TranslationLanguage? {
            val code = normalizeTranslationLanguageCode(languageTag)
            return values().firstOrNull { it.code.equals(code, ignoreCase = true) }
        }
    }
}

object OnlineTranslator {
    fun translateLongText(
        text: String,
        sourceLanguageCode: String,
        targetLanguageCode: String = "ru"
    ): String {
        val chunks = splitTranslationText(text.trim())
        val translatedChunks = chunks.map { chunk ->
            translate(chunk, sourceLanguageCode, targetLanguageCode)
        }
        val normalizedSource = normalizeTranslationLanguageCode(sourceLanguageCode)
        val separator = if (normalizedSource.startsWith("zh") || normalizedSource in setOf("ja", "th")) "" else " "
        return translatedChunks.joinToString(separator)
    }

    fun translate(
        text: String,
        sourceLanguageCode: String,
        targetLanguageCode: String = "ru"
    ): String {
        val trimmedText = text.trim()
        require(trimmedText.isNotEmpty()) { "Translation text is empty" }
        require(trimmedText.length <= MAX_TRANSLATION_CHARACTERS) { "Translation text is too long" }

        val sourceCode = normalizeTranslationLanguageCode(sourceLanguageCode)
        val targetCode = normalizeTranslationLanguageCode(targetLanguageCode)
        require(sourceCode != "auto") { "Source language must be detected or selected" }
        if (sourceCode.equals(targetCode, ignoreCase = true)) return trimmedText

        val query = URLEncoder.encode(trimmedText, Charsets.UTF_8.name())
        val languagePair = "${URLEncoder.encode(sourceCode, Charsets.UTF_8.name())}%7C" +
            URLEncoder.encode(targetCode, Charsets.UTF_8.name())
        val connection = URL("$TRANSLATION_ENDPOINT?q=$query&langpair=$languagePair")
            .openConnection() as HttpURLConnection

        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "StreamBoxTV/1.0")

            val httpStatus = connection.responseCode
            val responseStream = if (httpStatus in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            } ?: throw IOException("Translation service returned HTTP $httpStatus")
            val responseBody = responseStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (httpStatus !in 200..299) {
                throw IOException("Translation service returned HTTP $httpStatus")
            }

            val response = JSONObject(responseBody)
            val serviceStatus = response.optInt("responseStatus", httpStatus)
            if (serviceStatus !in 200..299) {
                throw IOException("Translation service returned status $serviceStatus")
            }

            val translatedText = response
                .optJSONObject("responseData")
                ?.optString("translatedText")
                .orEmpty()
            if (translatedText.isBlank()) {
                throw IOException("Translation service returned an empty result")
            }

            return Html.fromHtml(translatedText, Html.FROM_HTML_MODE_LEGACY)
                .toString()
                .trim()
                .ifBlank { throw IOException("Translation service returned an empty result") }
        } finally {
            connection.disconnect()
        }
    }
}

private fun splitTranslationText(text: String): List<String> {
    if (text.isBlank()) return emptyList()
    val chunks = mutableListOf<String>()
    var remaining = text
    while (remaining.length > MAX_TRANSLATION_CHARACTERS) {
        val limit = MAX_TRANSLATION_CHARACTERS
        val sentenceBreak = remaining.lastIndexOfAny(charArrayOf('.', '!', '?', '\n'), limit - 1)
            .takeIf { it >= limit / 2 }
            ?.plus(1)
        val wordBreak = remaining.lastIndexOf(' ', limit).takeIf { it > 0 }
        val splitAt = sentenceBreak ?: wordBreak ?: limit
        chunks += remaining.substring(0, splitAt).trim()
        remaining = remaining.substring(splitAt).trimStart()
    }
    if (remaining.isNotBlank()) chunks += remaining
    return chunks
}

private fun normalizeTranslationLanguageCode(languageTag: String): String {
    val normalizedTag = languageTag.trim().replace('_', '-').take(20)
    require(normalizedTag.isNotEmpty()) { "Language code is empty" }
    if (normalizedTag.equals("auto", ignoreCase = true)) return "auto"

    val locale = Locale.forLanguageTag(normalizedTag)
    val language = locale.language.lowercase(Locale.ROOT)
    require(language.matches(Regex("[a-z]{2,3}")) && language != "und") {
        "Unsupported language code"
    }

    return when {
        language == "zh" && (locale.country.equals("TW", ignoreCase = true) || locale.script.equals("Hant", ignoreCase = true)) -> "zh-TW"
        language == "zh" -> "zh-CN"
        else -> language
    }
}
