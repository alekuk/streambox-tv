package com.streambox.tvonline

import android.text.Html
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

private const val TRANSLATION_ENDPOINT = "https://api.mymemory.translated.net/get"

const val MAX_TRANSLATION_CHARACTERS = 500

enum class TranslationLanguage(val label: String, val code: String) {
    RUSSIAN("Русский", "ru"),
    ENGLISH("Английский", "en"),
    KOREAN("Корейский", "ko"),
    KAZAKH("Казахский", "kk"),
    TURKISH("Турецкий", "tr"),
    GERMAN("Немецкий", "de"),
    FRENCH("Французский", "fr"),
    SPANISH("Испанский", "es"),
    JAPANESE("Японский", "ja")
}

object OnlineTranslator {
    fun translate(
        text: String,
        sourceLanguage: TranslationLanguage,
        targetLanguage: TranslationLanguage
    ): String {
        val trimmedText = text.trim()
        require(trimmedText.isNotEmpty()) { "Translation text is empty" }
        require(trimmedText.length <= MAX_TRANSLATION_CHARACTERS) { "Translation text is too long" }
        require(sourceLanguage != targetLanguage) { "Source and target languages must differ" }

        val query = URLEncoder.encode(trimmedText, Charsets.UTF_8.name())
        val languagePair = "${sourceLanguage.code}%7C${targetLanguage.code}"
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
