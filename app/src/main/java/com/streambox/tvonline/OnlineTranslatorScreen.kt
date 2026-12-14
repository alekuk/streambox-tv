package com.streambox.tvonline

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val DETECTED_LANGUAGE_KEY = "detected_language"
private const val MAX_VISIBLE_TRANSLATIONS = 12
private const val PLAYER_AUDIO_SESSION_WINDOW_MS = 15_000L

private data class VoiceTranslationLine(
    val id: Long,
    val sourceText: String,
    val sourceLanguageLabel: String,
    val translatedText: String? = null,
    val isLoading: Boolean = false,
    val errorMessage: String? = null
)

@Composable
fun OnlineTranslatorScreen(
    onBack: () -> Unit,
    playerAudioTap: PlayerAudioTap? = null,
    inPlayer: Boolean = false,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current
    val autoDetectionAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    val playerAudioMode = inPlayer &&
        playerAudioTap != null &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    val playerAudioUnavailableMessage = when {
        !inPlayer -> null
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ->
            "Для прямого перевода звука плеера нужна Android 13 или новее."
        playerAudioTap == null -> "Захват аудио плеера недоступен."
        else -> null
    }
    val defaultSourceLanguage = remember(autoDetectionAvailable) {
        if (autoDetectionAvailable) {
            TranslationLanguage.AUTO
        } else {
            TranslationLanguage.fromLanguageTag(Locale.getDefault().toLanguageTag())
                ?.takeIf { it != TranslationLanguage.AUTO }
                ?: TranslationLanguage.ENGLISH
        }
    }

    var sourceLanguage by remember { mutableStateOf(defaultSourceLanguage) }
    var hasMicrophonePermission by remember(context) {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var playerAudioInput by remember { mutableStateOf<PlayerAudioInput?>(null) }
    val latestPlayerAudioInput by rememberUpdatedState(playerAudioInput)
    var startAfterPermission by remember { mutableStateOf(false) }
    var recognitionRestartJob by remember { mutableStateOf<Job?>(null) }
    var playerAudioWatchdogJob by remember { mutableStateOf<Job?>(null) }
    val latestPlayerAudioWatchdogJob by rememberUpdatedState(playerAudioWatchdogJob)
    var isListening by remember { mutableStateOf(false) }
    var liveTranscript by remember { mutableStateOf("") }
    var detectedLanguageCode by remember { mutableStateOf<String?>(null) }
    var voiceStatus by remember(inPlayer) {
        mutableStateOf(
            if (inPlayer) "Нажмите «Начать перевод аудио», чтобы слушать канал."
            else "Нажмите «Начать», чтобы говорить."
        )
    }
    var isAutoSpeaking by remember { mutableStateOf(true) }
    var isSpeakingTranslation by remember { mutableStateOf(false) }
    var ttsReady by remember { mutableStateOf(false) }
    var ttsStatus by remember { mutableStateOf("Проверяю русскую озвучку…") }
    var ttsEngine by remember { mutableStateOf<TextToSpeech?>(null) }
    var nextLineId by remember { mutableStateOf(0L) }
    var pendingTranslations by remember { mutableStateOf(0) }
    var showManualInput by remember { mutableStateOf(false) }
    var manualInput by remember { mutableStateOf("") }
    var manualTranslation by remember { mutableStateOf("") }
    var manualStatus by remember { mutableStateOf<String?>(null) }
    var manualStatusIsError by remember { mutableStateOf(false) }
    var isTranslatingManualInput by remember { mutableStateOf(false) }
    val translationLines = remember { mutableStateListOf<VoiceTranslationLine>() }

    val speechRecognizer = remember(context) {
        runCatching {
            if (SpeechRecognizer.isRecognitionAvailable(context)) {
                SpeechRecognizer.createSpeechRecognizer(context)
            } else {
                null
            }
        }.getOrNull()
    }

    DisposableEffect(playerAudioTap) {
        onDispose {
            latestPlayerAudioWatchdogJob?.cancel()
            latestPlayerAudioInput?.close()
            playerAudioTap?.stopActiveSession()
        }
    }

    val microphonePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicrophonePermission = granted
        if (granted) {
            startAfterPermission = true
        } else {
            startAfterPermission = false
            voiceStatus = if (inPlayer) {
                "Чтобы использовать системное распознавание аудио, разрешите доступ к микрофону."
            } else {
                "Для голосового перевода нужно разрешить доступ к микрофону."
            }
        }
    }

    fun cancelPlayerAudioWatchdog() {
        playerAudioWatchdogJob?.cancel()
        playerAudioWatchdogJob = null
    }

    // A finite fallback window lets services that ignore segmented-session mode still return results.
    fun schedulePlayerAudioWatchdog() {
        if (!playerAudioMode) return
        cancelPlayerAudioWatchdog()
        playerAudioWatchdogJob = scope.launch {
            delay(PLAYER_AUDIO_SESSION_WINDOW_MS)
            playerAudioWatchdogJob = null
            if (!isListening || isSpeakingTranslation) return@launch
            val audioInput = playerAudioInput ?: return@launch
            playerAudioInput = null
            voiceStatus = "Обрабатываю фрагмент аудио плеера…"
            audioInput.close()
        }
    }

    fun startPlayerAudioSession() {
        val recognizer = speechRecognizer
        if (recognizer == null) {
            isListening = false
            voiceStatus = "Служба распознавания речи не найдена на устройстве."
            return
        }
        cancelPlayerAudioWatchdog()
        playerAudioInput?.close()
        playerAudioInput = null
        val audioInput = runCatching { playerAudioTap?.openAudioSource() }.getOrNull()
        if (audioInput == null) {
            isListening = false
            voiceStatus = "Не удалось получить звук плеера. Убедитесь, что канал воспроизводится и содержит аудио."
            return
        }

        playerAudioInput = audioInput
        try {
            detectedLanguageCode = null
            liveTranscript = ""
            recognizer.startListening(
                createSpeechRecognitionIntent(
                    context,
                    sourceLanguage,
                    autoDetectionAvailable,
                    audioInput
                )
            )
            voiceStatus = if (sourceLanguage == TranslationLanguage.AUTO && autoDetectionAvailable) {
                "Слушаю звук плеера. Язык определяется автоматически…"
            } else {
                "Перевожу звук плеера с языка «${sourceLanguage.label}»…"
            }
            schedulePlayerAudioWatchdog()
        } catch (_: Exception) {
            cancelPlayerAudioWatchdog()
            audioInput.close()
            playerAudioInput = null
            isListening = false
            voiceStatus = "Не удалось запустить распознавание аудио плеера."
        }
    }

    fun startRecognitionSession() {
        if (playerAudioMode) {
            startPlayerAudioSession()
            return
        }

        val recognizer = speechRecognizer
        if (recognizer == null) {
            isListening = false
            voiceStatus = "Служба распознавания речи не найдена на устройстве."
            return
        }
        try {
            isSpeakingTranslation = false
            detectedLanguageCode = null
            liveTranscript = ""
            recognizer.startListening(
                createSpeechRecognitionIntent(context, sourceLanguage, autoDetectionAvailable)
            )
            voiceStatus = if (sourceLanguage == TranslationLanguage.AUTO && autoDetectionAvailable) {
                "Слушаю. Язык определяется автоматически…"
            } else {
                "Слушаю речь на языке «${sourceLanguage.label}»…"
            }
        } catch (_: Exception) {
            isListening = false
            voiceStatus = "Не удалось запустить распознавание речи. Проверьте разрешение микрофона."
        }
    }

    fun startVoiceTranslation() {
        if (inPlayer && !playerAudioMode) {
            isListening = false
            voiceStatus = playerAudioUnavailableMessage
                ?: "Прямой перевод аудио плеера недоступен на этом устройстве."
            return
        }
        if (!hasMicrophonePermission) {
            startAfterPermission = true
            microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (speechRecognizer == null) {
            voiceStatus = "Служба распознавания речи не найдена на устройстве."
            return
        }
        isListening = true
        liveTranscript = ""
        if (playerAudioMode) {
            voiceStatus = "Подключаю звук текущего плеера…"
            startPlayerAudioSession()
        } else {
            voiceStatus = "Подключаю микрофон…"
            startRecognitionSession()
        }
    }

    fun stopVoiceTranslation() {
        isListening = false
        isSpeakingTranslation = false
        recognitionRestartJob?.cancel()
        recognitionRestartJob = null
        cancelPlayerAudioWatchdog()
        liveTranscript = ""
        speechRecognizer?.cancel()
        playerAudioInput?.close()
        playerAudioInput = null
        ttsEngine?.stop()
        voiceStatus = "Прослушивание остановлено."
    }

    fun scheduleRecognitionRestart(waitMillis: Long = 300L) {
        if (recognitionRestartJob?.isActive == true) return
        recognitionRestartJob = scope.launch {
            delay(waitMillis)
            recognitionRestartJob = null
            if (isListening && !isSpeakingTranslation) startRecognitionSession()
        }
    }

    fun updateTranslationLine(id: Long, update: (VoiceTranslationLine) -> VoiceTranslationLine) {
        val index = translationLines.indexOfFirst { it.id == id }
        if (index >= 0) translationLines[index] = update(translationLines[index])
    }

    fun resolveSourceLanguageCode(detectedTag: String?): String? =
        if (sourceLanguage == TranslationLanguage.AUTO) {
            normalizeDetectedLanguageCode(detectedTag ?: detectedLanguageCode)
        } else {
            sourceLanguage.code
        }

    fun translateRecognizedPhrase(
        text: String,
        detectedTag: String?,
        playerSessionEnded: Boolean = false
    ) {
        val sourceCode = resolveSourceLanguageCode(detectedTag)
        val sourceLabel = sourceCode
            ?.let { TranslationLanguage.fromLanguageTag(it)?.label ?: it.uppercase(Locale.ROOT) }
            ?: "язык не определён"
        val lineId = nextLineId + 1
        nextLineId = lineId
        translationLines.add(
            VoiceTranslationLine(
                id = lineId,
                sourceText = text,
                sourceLanguageLabel = sourceLabel,
                isLoading = sourceCode != null,
                errorMessage = if (sourceCode == null) {
                    "Не удалось определить язык. Выберите его вручную и повторите фразу."
                } else {
                    null
                }
            )
        )
        while (translationLines.size > MAX_VISIBLE_TRANSLATIONS) translationLines.removeAt(0)

        if (sourceCode == null) {
            voiceStatus = "Распознайте фразу ещё раз или выберите язык вручную."
            if (!playerAudioMode || playerSessionEnded) scheduleRecognitionRestart()
            return
        }

        val speakAutomatically = isAutoSpeaking && ttsReady
        if (!speakAutomatically && (!playerAudioMode || playerSessionEnded)) {
            scheduleRecognitionRestart()
        }
        pendingTranslations += 1
        voiceStatus = "Перевожу распознанную фразу на русский…"
        scope.launch {
            try {
                val translation = withContext(Dispatchers.IO) {
                    OnlineTranslator.translateLongText(text, sourceCode, "ru")
                }
                updateTranslationLine(lineId) {
                    it.copy(translatedText = translation, isLoading = false, errorMessage = null)
                }
                if (speakAutomatically && isListening) {
                    if (playerAudioMode) {
                        playerAudioInput?.close()
                        playerAudioInput = null
                    }
                    isSpeakingTranslation = true
                    voiceStatus = "Озвучиваю перевод на русском…"
                    val speakResult = ttsEngine?.speak(
                        translation,
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        "streambox-translation-$lineId"
                    )
                    if (speakResult == null || speakResult == TextToSpeech.ERROR) {
                        isSpeakingTranslation = false
                        ttsStatus = "Не удалось озвучить перевод."
                        scheduleRecognitionRestart()
                    }
                } else if (isListening) {
                    voiceStatus = if (playerAudioMode) {
                        "Слушаю звук плеера. Перевод появляется после каждой фразы."
                    } else {
                        "Слушаю. Перевод появляется после каждой фразы."
                    }
                } else {
                    voiceStatus = "Перевод готов."
                }
            } catch (_: Exception) {
                updateTranslationLine(lineId) {
                    it.copy(
                        isLoading = false,
                        errorMessage = "Не удалось перевести эту фразу. Проверьте интернет и повторите."
                    )
                }
                voiceStatus = if (playerAudioMode) {
                    "Ошибка онлайн-перевода. Продолжаю слушать звук плеера."
                } else {
                    "Ошибка онлайн-перевода. Продолжаю слушать."
                }
                if (speakAutomatically) {
                    isSpeakingTranslation = false
                    scheduleRecognitionRestart()
                }
            } finally {
                pendingTranslations = (pendingTranslations - 1).coerceAtLeast(0)
            }
        }
    }

    fun processRecognitionResults(results: Bundle?, playerSessionEnded: Boolean) {
        if (!isListening || isSpeakingTranslation) return
        if (playerAudioMode) {
            if (playerSessionEnded) cancelPlayerAudioWatchdog()
            else schedulePlayerAudioWatchdog()
        }

        val phrase = results
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
            ?.trim()
            .orEmpty()
        liveTranscript = ""
        if (playerAudioMode && playerSessionEnded) {
            playerAudioInput?.close()
            playerAudioInput = null
        }
        if (phrase.isBlank()) {
            if (!playerAudioMode || playerSessionEnded) scheduleRecognitionRestart()
            return
        }

        val detectedTag = results?.getString(DETECTED_LANGUAGE_KEY)
            ?.takeIf { it.isNotBlank() }
            ?: detectedLanguageCode
        val canSpeakAutomatically = isAutoSpeaking && ttsReady
        if (playerAudioMode && canSpeakAutomatically && resolveSourceLanguageCode(detectedTag) != null) {
            cancelPlayerAudioWatchdog()
            isSpeakingTranslation = true
            speechRecognizer?.cancel()
            playerAudioInput?.close()
            playerAudioInput = null
        }
        translateRecognizedPhrase(phrase, detectedTag, playerSessionEnded)
    }

    fun translateManualInput() {
        val text = manualInput.trim()
        if (text.isBlank()) return
        if (sourceLanguage == TranslationLanguage.AUTO) {
            manualStatus = "Выберите исходный язык вручную в списке выше."
            manualStatusIsError = true
            return
        }

        isTranslatingManualInput = true
        manualTranslation = ""
        manualStatus = "Перевожу текст на русский…"
        manualStatusIsError = false
        val sourceCode = sourceLanguage.code
        scope.launch {
            try {
                manualTranslation = withContext(Dispatchers.IO) {
                    OnlineTranslator.translateLongText(text, sourceCode, "ru")
                }
                manualStatus = "Перевод готов."
                manualStatusIsError = false
            } catch (_: Exception) {
                manualStatus = "Не удалось перевести текст. Проверьте интернет и язык источника."
                manualStatusIsError = true
            } finally {
                isTranslatingManualInput = false
            }
        }
    }

    fun finishSpeechPlayback() {
        scope.launch {
            isSpeakingTranslation = false
            if (isListening) {
                voiceStatus = if (playerAudioMode) {
                    "Возобновляю перевод аудио плеера…"
                } else {
                    "Возобновляю прослушивание…"
                }
                scheduleRecognitionRestart()
            }
        }
    }

    fun handlePlayerAudioFailure(message: String) {
        cancelPlayerAudioWatchdog()
        playerAudioInput?.close()
        playerAudioInput = null
        speechRecognizer?.cancel()
        isListening = false
        isSpeakingTranslation = false
        liveTranscript = ""
        voiceStatus = message
    }

    DisposableEffect(context) {
        val engineReference = arrayOfNulls<TextToSpeech>(1)
        val engine = TextToSpeech(context) { initializationStatus ->
            val initializedEngine = engineReference[0]
            if (initializationStatus == TextToSpeech.SUCCESS && initializedEngine != null) {
                val languageStatus = initializedEngine.setLanguage(Locale("ru", "RU"))
                ttsReady = languageStatus >= TextToSpeech.LANG_AVAILABLE
                ttsStatus = if (ttsReady) {
                    initializedEngine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) = finishSpeechPlayback()
                        override fun onError(utteranceId: String?) = finishSpeechPlayback()
                    })
                    "Русская озвучка готова."
                } else {
                    "Русский голос не установлен на устройстве."
                }
            } else {
                ttsReady = false
                ttsStatus = "Синтез речи недоступен на устройстве."
            }
        }
        engineReference[0] = engine
        ttsEngine = engine
        onDispose {
            ttsEngine = null
            ttsReady = false
            engine.stop()
            engine.shutdown()
        }
    }

    LaunchedEffect(hasMicrophonePermission, startAfterPermission) {
        if (hasMicrophonePermission && startAfterPermission) {
            startAfterPermission = false
            startVoiceTranslation()
        }
    }

    DisposableEffect(speechRecognizer) {
        val recognizer = speechRecognizer
        if (recognizer != null) {
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (isListening) {
                        voiceStatus = if (playerAudioMode) {
                            "Слушаю звук плеера…"
                        } else {
                            "Слушаю… Говорите."
                        }
                    }
                }

                override fun onBeginningOfSpeech() {
                    if (isListening) {
                        voiceStatus = if (playerAudioMode) {
                            "Распознаю речь из плеера…"
                        } else {
                            "Распознаю речь…"
                        }
                    }
                }

                override fun onRmsChanged(rmsdB: Float) = Unit

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    if (isListening) {
                        voiceStatus = if (playerAudioMode) {
                            "Обрабатываю фразу из плеера…"
                        } else {
                            "Обрабатываю фразу…"
                        }
                    }
                }

                override fun onError(error: Int) {
                    if (!isListening || isSpeakingTranslation) return
                    liveTranscript = ""
                    if (playerAudioMode) {
                        cancelPlayerAudioWatchdog()
                        playerAudioInput?.close()
                        playerAudioInput = null
                        when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                                voiceStatus = "Речь не распознана. Продолжаю слушать звук плеера…"
                                scheduleRecognitionRestart()
                            }
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                            SpeechRecognizer.ERROR_SERVER -> {
                                voiceStatus = "Служба речи временно недоступна. Повторяю подключение…"
                                scheduleRecognitionRestart(1_000L)
                            }
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                handlePlayerAudioFailure(
                                    "Системной службе не хватает разрешения на распознавание аудио."
                                )
                            }
                            SpeechRecognizer.ERROR_CLIENT -> {
                                handlePlayerAudioFailure(
                                    "Служба распознавания не приняла звук плеера. Нужна служба, поддерживающая аудиоисточник Android 13+."
                                )
                            }
                            else -> {
                                handlePlayerAudioFailure(
                                    "Не удалось распознать аудио плеера (код $error). Проверьте совместимость службы речи."
                                )
                            }
                        }
                        return
                    }
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            voiceStatus = "Не расслышал фразу. Продолжаю слушать…"
                            scheduleRecognitionRestart()
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                        SpeechRecognizer.ERROR_SERVER -> {
                            voiceStatus = "Служба речи временно недоступна. Повторяю подключение…"
                            scheduleRecognitionRestart(1_000L)
                        }
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            isListening = false
                            voiceStatus = "Нет разрешения на использование микрофона."
                        }
                        else -> {
                            isListening = false
                            voiceStatus = "Распознавание речи остановлено (код $error)."
                        }
                    }
                }

                override fun onResults(results: Bundle?) {
                    processRecognitionResults(
                        results = results,
                        playerSessionEnded = playerAudioMode
                    )
                }

                override fun onSegmentResults(segmentResults: Bundle) {
                    if (playerAudioMode) {
                        processRecognitionResults(
                            results = segmentResults,
                            playerSessionEnded = false
                        )
                    }
                }

                override fun onEndOfSegmentedSession() {
                    if (!isListening || !playerAudioMode || isSpeakingTranslation) return
                    cancelPlayerAudioWatchdog()
                    playerAudioInput?.close()
                    playerAudioInput = null
                    voiceStatus = "Продолжаю перевод звука плеера…"
                    scheduleRecognitionRestart()
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!isListening) return
                    liveTranscript = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onLanguageDetection(results: Bundle) {
                    val detectedTag = results.getString(DETECTED_LANGUAGE_KEY)
                    normalizeDetectedLanguageCode(detectedTag)?.let { detectedLanguageCode = it }
                }
            })
        }

        onDispose {
            if (recognizer != null) {
                recognizer.cancel()
                recognizer.destroy()
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                if (isListening) stopVoiceTranslation()
                onBack()
            }) {
                Text("← Назад")
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = if (inPlayer) "Перевод плеера" else "Голосовой переводчик",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleLarge
            )
        }

        Text(
            text = if (inPlayer) {
                "Перевожу звук текущего канала напрямую из плеера. Перевод появляется по мере распознавания речи."
            } else {
                "Говорите на выбранном языке — перевод будет появляться на русском после каждой фразы."
            },
            color = Color(0xFFCBD5E1),
            style = MaterialTheme.typography.bodyMedium
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LanguageSelector(
                selectedLanguage = sourceLanguage,
                autoDetectionAvailable = autoDetectionAvailable,
                enabled = !isListening,
                onSelect = {
                    sourceLanguage = it
                    detectedLanguageCode = null
                    voiceStatus = "Язык речи: ${it.label}."
                },
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "→ Русский",
                color = Color(0xFF38BDF8),
                fontWeight = FontWeight.SemiBold
            )
        }

        Button(
            onClick = {
                if (isListening) stopVoiceTranslation() else startVoiceTranslation()
            },
            enabled = speechRecognizer != null,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (isListening) {
                Text("■  Остановить перевод")
            } else {
                Text(if (inPlayer) "🎧  Начать перевод аудио плеера" else "🎙  Начать голосовой перевод")
            }
        }

        Text(
            text = when {
                playerAudioUnavailableMessage != null -> playerAudioUnavailableMessage
                speechRecognizer == null -> "На устройстве не найдена системная служба распознавания речи."
                else -> voiceStatus
            },
            color = if (playerAudioUnavailableMessage != null || speechRecognizer == null) {
                Color(0xFFFCA5A5)
            } else {
                Color(0xFF38BDF8)
            },
            style = MaterialTheme.typography.bodySmall
        )

        if (!autoDetectionAvailable) {
            Text(
                text = "Автоопределение языка речи зависит от Android 14 и службы распознавания. На этом устройстве выберите исходный язык вручную.",
                color = Color(0xFFFDE68A),
                style = MaterialTheme.typography.bodySmall
            )
        }

        if (liveTranscript.isNotBlank()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF172033))
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Слышу сейчас…",
                        color = Color(0xFF93C5FD),
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.labelLarge
                    )
                    Text(
                        text = liveTranscript,
                        color = Color.White,
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Озвучивать перевод автоматически",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = ttsStatus,
                    color = Color(0xFF94A3B8),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(
                checked = isAutoSpeaking,
                onCheckedChange = { isAutoSpeaking = it },
                enabled = ttsReady
            )
        }

        if (pendingTranslations > 0) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Перевожу…",
                    color = Color(0xFFCBD5E1),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        if (translationLines.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Перевод",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleMedium
                )
                TextButton(onClick = { translationLines.clear() }) {
                    Text("Очистить")
                }
            }
            translationLines.asReversed().forEach { line ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "${line.sourceLanguageLabel} → Русский",
                            color = Color(0xFF38BDF8),
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.labelLarge
                        )
                        SelectionContainer {
                            Text(
                                text = line.sourceText,
                                color = Color(0xFFCBD5E1),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        when {
                            line.isLoading -> Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Перевожу…", color = Color(0xFFCBD5E1))
                            }
                            line.errorMessage != null -> Text(
                                text = line.errorMessage,
                                color = Color(0xFFFCA5A5),
                                style = MaterialTheme.typography.bodySmall
                            )
                            line.translatedText != null -> {
                                val translation = line.translatedText
                                SelectionContainer {
                                    Text(
                                        text = translation,
                                        color = Color.White,
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = {
                                        clipboardManager.setText(AnnotatedString(translation))
                                        voiceStatus = "Перевод скопирован."
                                    }) {
                                        Text("Копировать")
                                    }
                                    if (ttsReady) {
                                        TextButton(onClick = {
                                            if (isListening) stopVoiceTranslation()
                                            val result = ttsEngine?.speak(
                                                translation,
                                                TextToSpeech.QUEUE_FLUSH,
                                                null,
                                                "streambox-voice-${line.id}"
                                            )
                                            voiceStatus = if (result == TextToSpeech.ERROR) {
                                                "Не удалось озвучить перевод."
                                            } else {
                                                "Озвучиваю перевод. Нажмите «Начать» для продолжения."
                                            }
                                        }) {
                                            Text("🔊 Озвучить")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            Text(
                text = "Распознанные фразы и их перевод появятся здесь.",
                color = Color(0xFF94A3B8),
                style = MaterialTheme.typography.bodySmall
            )
        }

        TextButton(onClick = { showManualInput = !showManualInput }) {
            Text(if (showManualInput) "Скрыть ручной ввод" else "Или перевести текст вручную")
        }
        if (showManualInput) {
            Text(
                text = "Ручной перевод на русский",
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.titleSmall
            )
            OutlinedTextField(
                value = manualInput,
                onValueChange = { value ->
                    manualInput = value.take(MAX_TRANSLATION_CHARACTERS)
                    manualTranslation = ""
                    manualStatus = null
                },
                enabled = !isTranslatingManualInput,
                label = { Text("Текст на языке «${sourceLanguage.label}»") },
                supportingText = { Text("${manualInput.length}/$MAX_TRANSLATION_CHARACTERS символов") },
                minLines = 2,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth()
            )
            if (sourceLanguage == TranslationLanguage.AUTO) {
                Text(
                    text = "Для ручного ввода выберите исходный язык в списке выше.",
                    color = Color(0xFFFDE68A),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Button(
                onClick = { translateManualInput() },
                enabled = manualInput.isNotBlank() &&
                    !isTranslatingManualInput &&
                    sourceLanguage != TranslationLanguage.AUTO
            ) {
                if (isTranslatingManualInput) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = Color.White,
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text(if (isTranslatingManualInput) "Перевожу…" else "Перевести текст")
            }
            manualStatus?.let { message ->
                Text(
                    text = message,
                    color = if (manualStatusIsError) Color(0xFFFCA5A5) else Color(0xFF38BDF8),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (manualTranslation.isNotBlank()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = manualTranslation,
                                color = Color.White,
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                clipboardManager.setText(AnnotatedString(manualTranslation))
                            }) {
                                Text("Копировать")
                            }
                            if (ttsReady) {
                                TextButton(onClick = {
                                    if (isListening) stopVoiceTranslation()
                                    ttsEngine?.speak(
                                        manualTranslation,
                                        TextToSpeech.QUEUE_FLUSH,
                                        null,
                                        "streambox-manual-voice"
                                    )
                                    voiceStatus = "Озвучиваю перевод. Нажмите «Начать» для продолжения."
                                }) {
                                    Text("🔊 Озвучить")
                                }
                            }
                        }
                    }
                }
            }
        }

        Text(
            text = if (inPlayer) {
                "Звук берётся из воспроизводимого аудио. Системная служба распознавания может обрабатывать его онлайн, а распознанный текст отправляется MyMemory для перевода. Требуется интернет; не используйте конфиденциальный контент. Поддержка источника аудио зависит от службы распознавания."
            } else {
                "Для распознавания нужен микрофон. Аудио обрабатывает системная служба речи, а распознанный текст отправляется MyMemory для перевода. Требуется интернет; не используйте конфиденциальные фразы."
            },
            color = Color(0xFF94A3B8),
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun LanguageSelector(
    selectedLanguage: TranslationLanguage,
    autoDetectionAvailable: Boolean,
    enabled: Boolean,
    onSelect: (TranslationLanguage) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "Язык: ${selectedLanguage.label}",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.heightIn(max = 420.dp)
        ) {
            TranslationLanguage.values()
                .filter { autoDetectionAvailable || it != TranslationLanguage.AUTO }
                .forEach { language ->
                    DropdownMenuItem(
                        text = { Text(language.label) },
                        onClick = {
                            onSelect(language)
                            expanded = false
                        }
                    )
                }
        }
    }
}

private fun createSpeechRecognitionIntent(
    context: Context,
    sourceLanguage: TranslationLanguage,
    autoDetectionAvailable: Boolean,
    playerAudioInput: PlayerAudioInput? = null
): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
    playerAudioInput?.let { audioInput ->
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audioInput.readDescriptor)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, audioInput.sampleRateHz)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, audioInput.channelCount)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, audioInput.encoding)
        putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
    }
    if (sourceLanguage == TranslationLanguage.AUTO && autoDetectionAvailable) {
        putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
    } else {
        val requestedLanguage = if (sourceLanguage == TranslationLanguage.AUTO) {
            Locale.getDefault().toLanguageTag()
        } else {
            sourceLanguage.code
        }
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, requestedLanguage)
    }
}

private fun normalizeDetectedLanguageCode(languageTag: String?): String? {
    if (languageTag.isNullOrBlank()) return null
    val locale = Locale.forLanguageTag(languageTag.trim().replace('_', '-'))
    val language = locale.language.lowercase(Locale.ROOT)
    if (language.isBlank() || language == "und") return null
    return when {
        language == "zh" && (locale.country.equals("TW", ignoreCase = true) || locale.script.equals("Hant", ignoreCase = true)) -> "zh-TW"
        language == "zh" -> "zh-CN"
        else -> language
    }
}
