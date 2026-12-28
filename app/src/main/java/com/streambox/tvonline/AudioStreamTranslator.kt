package com.streambox.tvonline

import android.util.Base64
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lightweight ExoPlayer [AudioProcessor] that passes audio through untouched
 * while capturing periodic 16-bit PCM chunks for live speech translation.
 *
 * @param chunkSeconds Duration of each captured audio chunk in seconds.
 * @param onChunkReady Invoked on a background/audio thread with a complete WAV
 *                     byte array whenever a chunk finishes filling.
 */
@UnstableApi
class PcmAudioTapProcessor(
    private val chunkSeconds: Int = 5,
    private val onChunkReady: (wavBytes: ByteArray) -> Unit
) : AudioProcessor {

    @Volatile
    var enabled: Boolean = false

    private var inputFormat: AudioFormat = AudioFormat.NOT_SET
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var inputEnded: Boolean = false

    private val lock = Any()
    private val buffer = ByteArrayOutputStream()
    private var targetBytes: Int = 0
    private var sampleRate: Int = 44100
    private var channelCount: Int = 2

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            return AudioFormat.NOT_SET
        }
        inputFormat = inputAudioFormat
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        // 16-bit = 2 bytes per sample
        targetBytes = sampleRate * channelCount * 2 * chunkSeconds
        synchronized(lock) {
            buffer.reset()
        }
        return inputAudioFormat
    }

    override fun isActive(): Boolean = inputFormat != AudioFormat.NOT_SET

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        // Always pass audio straight through to ExoPlayer unchanged.
        val copy = ByteArray(remaining)
        inputBuffer.get(copy)
        outputBuffer = ByteBuffer.wrap(copy).order(ByteOrder.nativeOrder())

        if (!enabled || targetBytes <= 0) return

        var readyWav: ByteArray? = null
        synchronized(lock) {
            buffer.write(copy)
            if (buffer.size() >= targetBytes) {
                val pcm = buffer.toByteArray()
                buffer.reset()
                readyWav = wrapPcmAsWav(pcm, sampleRate, channelCount, 16)
            }
        }
        readyWav?.let(onChunkReady)
    }

    override fun queueEndOfStream() {
        inputEnded = true
    }

    override fun getOutput(): ByteBuffer {
        val out = outputBuffer
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        return out
    }

    override fun isEnded(): Boolean = inputEnded && outputBuffer === AudioProcessor.EMPTY_BUFFER

    override fun flush() {
        outputBuffer = AudioProcessor.EMPTY_BUFFER
        inputEnded = false
        synchronized(lock) {
            buffer.reset()
        }
    }

    override fun reset() {
        flush()
        inputFormat = AudioFormat.NOT_SET
    }

    private fun wrapPcmAsWav(
        pcmData: ByteArray,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int
    ): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = pcmData.size
        val totalSize = 36 + dataSize

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1.toShort()) // PCM format
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()

        return ByteArray(44 + dataSize).also { out ->
            System.arraycopy(header, 0, out, 0, 44)
            System.arraycopy(pcmData, 0, out, 44, dataSize)
        }
    }
}

/**
 * Sends captured WAV audio chunks directly to Gemini's multimodal endpoint
 * to transcribe and translate live TV speech in a single request.
 */
object GeminiAudioTranslator {

    private val FALLBACK_MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite"
    )

    suspend fun translateAudioChunk(
        wavBytes: ByteArray,
        config: GeminiConfig
    ): TranslationResult {
        val cleanKey = config.apiKey.trim()
        if (cleanKey.isBlank()) return TranslationResult.Error("API-ключ Gemini пуст")

        val base64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val primaryModel = config.model.trim().ifBlank { GeminiConfig.DEFAULT_MODEL }
        val candidates = (listOf(primaryModel) + FALLBACK_MODELS).distinct()

        return withContext(Dispatchers.IO) {
            var lastError: TranslationResult.Error? = null
            for (modelId in candidates) {
                val res = try {
                    callAudioApi(base64Audio, cleanKey, modelId, config.targetLanguage)
                } catch (e: Exception) {
                    TranslationResult.Error(e.message ?: e::class.java.simpleName)
                }
                if (res is TranslationResult.Success) return@withContext res
                lastError = res as TranslationResult.Error
                val msg = res.message
                val retryable = msg.startsWith("HTTP 503") ||
                    msg.startsWith("HTTP 429") ||
                    msg.startsWith("HTTP 404") ||
                    msg.contains("timeout", ignoreCase = true)
                if (!retryable) break
            }
            lastError ?: TranslationResult.Error("Не удалось распознать аудиопоток")
        }
    }

    private fun callAudioApi(
        base64Audio: String,
        cleanKey: String,
        modelId: String,
        targetLanguage: String
    ): TranslationResult {
        val encodedKey = URLEncoder.encode(cleanKey, "UTF-8")
        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$modelId" +
                ":generateContent?key=$encodedKey"

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connectTimeout = 20_000
            readTimeout = 30_000
            doOutput = true
        }

        val prompt =
            "Listen to this short live TV audio clip. Auto-detect the spoken language, " +
                "transcribe any intelligible speech, and translate it concisely into $targetLanguage. " +
                "Respond ONLY with the translated text — no quotes, no commentary. " +
                "If there is only silence, music, or no intelligible speech, respond with NONE."

        val request = JSONObject().apply {
            put(
                "contents",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("role", "user")
                            put(
                                "parts",
                                JSONArray().apply {
                                    put(JSONObject().put("text", prompt))
                                    put(
                                        JSONObject().put(
                                            "inlineData",
                                            JSONObject().apply {
                                                put("mimeType", "audio/wav")
                                                put("data", base64Audio)
                                            }
                                        )
                                    )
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
                    put("maxOutputTokens", 160)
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
            val text = parseText(raw)?.trim().orEmpty()
            if (text.isBlank() || text.equals("NONE", ignoreCase = true)) {
                TranslationResult.Success("")
            } else {
                TranslationResult.Success(text)
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseText(raw: String): String? = runCatching {
        val json = JSONObject(raw)
        val candidates = json.optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null
        val parts = content.optJSONArray("parts") ?: return null
        (0 until parts.length()).joinToString("") { i ->
            parts.getJSONObject(i).optString("text", "")
        }.trim().removeSurrounding("\"")
    }.getOrNull()
}
