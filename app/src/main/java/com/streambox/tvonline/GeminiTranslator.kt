package com.streambox.tvonline

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.LinkedHashMap

/**
 * Configuration for the Gemini translation agent.
 *
 * @param apiKey         Google AI / Gemini Developer API key.
 * @param model          Gemini model id (v1beta).
 * @param targetLanguage Human-readable target language, e.g. "English", "Russian".
 */
data class GeminiConfig(
    val apiKey: String,
    val model: String = DEFAULT_MODEL,
    val targetLanguage: String
) {
    companion object {
        const val DEFAULT_MODEL = "gemini-2.5-flash"
    }
}

sealed class TranslationResult {
    data class Success(val text: String) : TranslationResult()
    data class Error(val message: String) : TranslationResult()
}

/**
 * Online translation agent backed by Google's Gemini API.
 *
 * Calls the generative-language REST endpoint directly over HTTPS (no extra
 * SDK dependency required — only the platform bundled `org.json` is used).
 * Results are memoised so identical inputs are not retranslated, which keeps
 * live channel switching cheap.
 */
class GeminiTranslator(private val config: GeminiConfig) {

    private val cache: LinkedHashMap<String, String> =
        object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean =
                size > MAX_CACHE
        }

    suspend fun translate(text: String): TranslationResult {
        val trimmed = text.trim()
        val cleanKey = config.apiKey.trim()
        if (cleanKey.isBlank()) return TranslationResult.Error("API-ключ Gemini пуст")
        if (trimmed.isBlank()) return TranslationResult.Success("")
        cache[trimmed]?.let { return TranslationResult.Success(it) }

        val result = withContext(Dispatchers.IO) {
            val primaryModel = config.model.trim().ifBlank { GeminiConfig.DEFAULT_MODEL }
            val candidates = (listOf(primaryModel) + FALLBACK_MODELS).distinct()
            var lastError: TranslationResult.Error? = null

            for (modelId in candidates) {
                val res = try {
                    callApi(trimmed, cleanKey, modelId)
                } catch (e: Exception) {
                    TranslationResult.Error(e.message ?: e::class.java.simpleName)
                }
                if (res is TranslationResult.Success) {
                    return@withContext res
                }
                lastError = res as TranslationResult.Error
                val msg = res.message
                val retryable = msg.startsWith("HTTP 503") ||
                    msg.startsWith("HTTP 429") ||
                    msg.startsWith("HTTP 404") ||
                    msg.contains("timeout", ignoreCase = true)
                if (!retryable) break
            }
            lastError ?: TranslationResult.Error("Не удалось получить перевод")
        }

        if (result is TranslationResult.Success && result.text.isNotBlank()) {
            cache[trimmed] = result.text
        }
        return result
    }

    private fun callApi(text: String, cleanKey: String, cleanModel: String): TranslationResult {
        val encodedKey = URLEncoder.encode(cleanKey, "UTF-8")
        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel" +
                ":generateContent?key=$encodedKey"

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connectTimeout = 20_000
            readTimeout = 30_000
            doOutput = true
        }

        val request = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().apply {
                    put(
                        "parts",
                        JSONArray().apply {
                            put(JSONObject().put("text", SYSTEM_INSTRUCTION))
                        }
                    )
                }
            )
            put(
                "contents",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("role", "user")
                            put(
                                "parts",
                                JSONArray().apply {
                                    put(JSONObject().put("text", buildPrompt(text)))
                                }
                            )
                        }
                    )
                }
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.2)
                    put("maxOutputTokens", 256)
                    put("topP", 0.95)
                }
            )
        }

        return try {
            conn.outputStream.use { it.write(request.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val raw = if (code in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            }

            if (code !in 200..299) {
                val apiMsg = runCatching {
                    JSONObject(raw).optJSONObject("error")?.optString("message")
                }.getOrNull()?.takeIf { it.isNotBlank() }
                return TranslationResult.Error(
                    if (apiMsg != null) "HTTP $code: $apiMsg" else "HTTP $code"
                )
            }

            val parsed = parseResponse(raw)
            if (parsed.isNullOrBlank()) {
                TranslationResult.Error("Пустой ответ от Gemini ($cleanModel)")
            } else {
                TranslationResult.Success(parsed)
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseResponse(raw: String): String? = runCatching {
        val json = JSONObject(raw)
        val candidates = json.optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null
        val parts = content.optJSONArray("parts") ?: return null
        val text = (0 until parts.length()).joinToString("") { i ->
            parts.getJSONObject(i).optString("text", "")
        }.trim()
        text.removeSurrounding("\"")
    }.getOrNull()

    private fun buildPrompt(text: String): String = buildString {
        append("Auto-detect the source language of the following text and translate it into ${config.targetLanguage}. ")
        append("Preserve the original meaning, tone and style. ")
        append("Keep brand names, channel callsigns and proper nouns recognisable. ")
        append("Respond with the translated text only — no quotes, no commentary, ")
        append("no explanations.\n\n")
        append("Text:\n")
        append(text)
    }

    companion object {
        const val SYSTEM_INSTRUCTION =
            "You are a professional, real-time translation agent embedded in a live " +
                "TV streaming application called StreamBoxTV. Your sole task is to translate " +
                "short texts — such as TV channel names, program titles and program " +
                "descriptions — accurately and fluently into the user's requested target " +
                "language. Never add commentary, never refuse benign translation requests, " +
                "and keep the output concise."

        private const val MAX_CACHE = 256

        private val FALLBACK_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite"
        )
    }
}
