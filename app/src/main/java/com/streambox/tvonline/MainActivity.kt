package com.streambox.tvonline

import android.app.PictureInPictureParams
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : ComponentActivity() {
    private var exoPlayer: ExoPlayer? = null
    private var onStepChannelCallback: ((Int) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                StreamBoxScreen(
                    onPlayerReady = { exoPlayer = it },
                    onRegisterChannelStepper = { onStepChannelCallback = it },
                    onEnterPip = { enterPip() }
                )
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_DPAD_UP -> {
                onStepChannelCallback?.invoke(-1)
                true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_DPAD_DOWN -> {
                onStepChannelCallback?.invoke(1)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                exoPlayer?.let { if (it.isPlaying) it.pause() else it.play() }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        exoPlayer?.release()
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun StreamBoxScreen(
    onPlayerReady: (ExoPlayer) -> Unit,
    onRegisterChannelStepper: ((Int) -> Unit) -> Unit,
    onEnterPip: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var channels by remember {
        mutableStateOf(
            listOf(
                TvChannel(
                    "1", 1, "Первый Информационный 24", "🇷🇺 Россия",
                    "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8",
                    listOf(EpgProgram("14:00 - 15:00", "Главные новости часа", "Прямой эфир информационной службы", 65))
                ),
                TvChannel(
                    "2", 2, "Red Bull TV HD Live", "🌍 Спорт",
                    "https://rbmn-live.akamaized.net/hls/live/590964/BoRB-AT/master.m3u8",
                    listOf(EpgProgram("LIVE", "Мировая серия: Прямая трансляция", "Международный спортивный эфир", 50))
                ),
                TvChannel(
                    "3", 3, "Qazaqstan / Khabar 24", "🇰🇿 Казахстан",
                    "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8",
                    listOf(EpgProgram("LIVE", "Новости Казахстана и мира", "Прямое вещание из Астаны", 75))
                ),
                TvChannel(
                    "4", 4, "Discovery & Space HD", "🇺🇸 США",
                    "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8",
                    listOf(EpgProgram("14:00 - 15:00", "Как устроена Вселенная", "Документальный цикл", 40))
                )
            )
        )
    }

    var currentChannel by remember { mutableStateOf(channels.first()) }
    var selectedCategory by remember { mutableStateOf("Все") }
    var searchQuery by remember { mutableStateOf("") }
    var favorites by remember { mutableStateOf(setOf<String>()) }
    var showCountryDialog by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("Готов к просмотру") }

    // --- Gemini online translation agent state ---
    var geminiApiKey by remember { mutableStateOf("") }
    var geminiModel by remember { mutableStateOf(GeminiConfig.DEFAULT_MODEL) }
    var translateEnabled by remember { mutableStateOf(false) }
    var showGeminiDialog by remember { mutableStateOf(false) }
    var targetLanguage by remember { mutableStateOf("Russian") }
    var translatedName by remember { mutableStateOf<String?>(null) }
    var translatedEpg by remember { mutableStateOf<String?>(null) }
    var translationError by remember { mutableStateOf<String?>(null) }
    var translating by remember { mutableStateOf(false) }
    var liveSubtitleRaw by remember { mutableStateOf("") }
    var liveSubtitleTranslated by remember { mutableStateOf<String?>(null) }
    var audioTranslateEnabled by remember { mutableStateOf(false) }
    var ttsEnabled by remember { mutableStateOf(false) }
    var lastSpokenText by remember { mutableStateOf("") }
    val audioBusy = remember { java.util.concurrent.atomic.AtomicBoolean(false) }

    val audioConfigRef = rememberUpdatedState(
        GeminiConfig(
            apiKey = geminiApiKey.trim(),
            model = geminiModel,
            targetLanguage = targetLanguage
        )
    )
    val audioEnabledRef = rememberUpdatedState(translateEnabled && audioTranslateEnabled && geminiApiKey.trim().isNotBlank())

    val targetLanguages = remember {
        listOf(
            "Russian", "English", "Spanish", "German",
            "French", "Chinese", "Turkish", "Arabic"
        )
    }

    val geminiModels = remember {
        listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-2.5-flash", "gemini-2.5-flash-lite")
    }

    val translator = remember(geminiApiKey, geminiModel, targetLanguage) {
        if (geminiApiKey.trim().isNotBlank()) {
            GeminiTranslator(
                GeminiConfig(
                    apiKey = geminiApiKey.trim(),
                    model = geminiModel,
                    targetLanguage = targetLanguage
                )
            )
        } else null
    }

    val countryList = remember {
        listOf(
            "ru" to "🇷🇺 Россия",
            "kz" to "🇰🇿 Казахстан",
            "by" to "🇧🇾 Беларусь",
            "ua" to "🇺🇦 Украина",
            "uz" to "🇺🇿 Узбекистан",
            "am" to "🇦🇲 Армения",
            "ge" to "🇬🇪 Грузия",
            "az" to "🇦🇿 Азербайджан",
            "tr" to "🇹🇷 Турция",
            "de" to "🇩🇪 Германия",
            "us" to "🇺🇸 США",
            "uk" to "🇬🇧 Британия",
            "fr" to "🇫🇷 Франция",
            "it" to "🇮🇹 Италия",
            "es" to "🇪🇸 Испания",
            "jp" to "🇯🇵 Япония",
            "kr" to "🇰🇷 Южная Корея"
        )
    }

    val categories = remember(channels) {
        listOf("Все", "Избранное") + channels.map { it.category }.distinct()
    }

    val filteredChannels = remember(channels, selectedCategory, searchQuery, favorites) {
        channels.filter { ch ->
            val matchCat = when (selectedCategory) {
                "Все" -> true
                "Избранное" -> favorites.contains(ch.id)
                else -> ch.category == selectedCategory
            }
            val matchQuery = searchQuery.isBlank() ||
                ch.name.contains(searchQuery, ignoreCase = true) ||
                (ch.epg.firstOrNull()?.title?.contains(searchQuery, ignoreCase = true) == true)
            matchCat && matchQuery
        }
    }

    val audioTapProcessor = remember {
        PcmAudioTapProcessor(chunkSeconds = 5) { wavBytes ->
            if (!audioEnabledRef.value) return@PcmAudioTapProcessor
            if (!audioBusy.compareAndSet(false, true)) return@PcmAudioTapProcessor
            scope.launch {
                try {
                    val res = GeminiAudioTranslator.translateAudioChunk(wavBytes, audioConfigRef.value)
                    when (res) {
                        is TranslationResult.Success -> {
                            if (res.text.isNotBlank()) {
                                liveSubtitleTranslated = res.text
                            }
                        }
                        is TranslationResult.Error -> {
                            translationError = res.message
                        }
                    }
                } finally {
                    audioBusy.set(false)
                }
            }
        }
    }

    LaunchedEffect(translateEnabled, audioTranslateEnabled, geminiApiKey) {
        audioTapProcessor.enabled = translateEnabled && audioTranslateEnabled && geminiApiKey.trim().isNotBlank()
    }

    val exoPlayer = remember {
        val renderersFactory = object : androidx.media3.exoplayer.DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                ctx: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink {
                return androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(ctx)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(audioTapProcessor))
                    .build()
            }
        }
        ExoPlayer.Builder(context, renderersFactory).build().apply {
            playWhenReady = true
            onPlayerReady(this)
        }
    }

    LaunchedEffect(Unit) {
        onRegisterChannelStepper { delta ->
            if (filteredChannels.isNotEmpty()) {
                val idx = filteredChannels.indexOfFirst { it.id == currentChannel.id }.coerceAtLeast(0)
                val nextIdx = (idx + delta + filteredChannels.size) % filteredChannels.size
                currentChannel = filteredChannels[nextIdx]
            }
        }
    }

    // Gemini online translation: re-translate whenever the channel or the
    // translation settings change.
    LaunchedEffect(currentChannel.id, currentChannel.name, currentChannel.streamUrl, translateEnabled, targetLanguage, geminiApiKey, geminiModel) {
        translatedName = null
        translatedEpg = null
        translationError = null
        val agent = translator
        if (!translateEnabled || agent == null) {
            translating = false
            return@LaunchedEffect
        }
        translating = true
        val ch = currentChannel
        val epg = ch.epg.firstOrNull()
        val epgText = buildString {
            append(epg?.title ?: "")
            if (!epg?.description.isNullOrBlank()) append("\n${epg?.description}")
        }
        val nameDeferred = async { agent.translate(ch.name) }
        val epgDeferred = async { agent.translate(epgText) }
        val nameRes = nameDeferred.await()
        val epgRes = epgDeferred.await()

        when (nameRes) {
            is TranslationResult.Success -> translatedName = nameRes.text
            is TranslationResult.Error -> translationError = nameRes.message
        }
        when (epgRes) {
            is TranslationResult.Success -> translatedEpg = epgRes.text.takeIf { it.isNotBlank() }
            is TranslationResult.Error -> if (translationError == null) translationError = epgRes.message
        }
        translating = false
    }

    DisposableEffect(exoPlayer) {
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
                val cueText = cueGroup.cues
                    .mapNotNull { it.text?.toString()?.trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString("\n")
                liveSubtitleRaw = cueText
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
        }
    }

    LaunchedEffect(liveSubtitleRaw, translateEnabled, targetLanguage, geminiApiKey, geminiModel) {
        val raw = liveSubtitleRaw.trim()
        if (raw.isEmpty()) {
            liveSubtitleTranslated = null
            return@LaunchedEffect
        }
        val agent = translator
        if (!translateEnabled || agent == null) {
            liveSubtitleTranslated = raw
            return@LaunchedEffect
        }
        when (val res = agent.translate(raw)) {
            is TranslationResult.Success -> liveSubtitleTranslated = res.text
            is TranslationResult.Error -> {
                liveSubtitleTranslated = raw
                translationError = res.message
            }
        }
    }

    val ttsRef = remember { mutableStateOf<android.speech.tts.TextToSpeech?>(null) }
    DisposableEffect(context) {
        var engine: android.speech.tts.TextToSpeech? = null
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        engine = android.speech.tts.TextToSpeech(context) { status ->
            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                engine?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        mainHandler.post { exoPlayer.volume = 0.2f }
                    }
                    override fun onDone(utteranceId: String?) {
                        mainHandler.post { exoPlayer.volume = 1.0f }
                    }
                    override fun onError(utteranceId: String?) {
                        mainHandler.post { exoPlayer.volume = 1.0f }
                    }
                })
                ttsRef.value = engine
            }
        }
        onDispose {
            engine?.stop()
            engine?.shutdown()
            ttsRef.value = null
            exoPlayer.volume = 1.0f
        }
    }

    LaunchedEffect(liveSubtitleTranslated, ttsEnabled, targetLanguage) {
        val text = liveSubtitleTranslated?.trim().orEmpty()
        val engine = ttsRef.value
        if (!ttsEnabled || engine == null || text.isBlank() || text == lastSpokenText) return@LaunchedEffect
        val locale = when (targetLanguage) {
            "Russian" -> java.util.Locale("ru", "RU")
            "English" -> java.util.Locale.US
            "Spanish" -> java.util.Locale("es", "ES")
            "German" -> java.util.Locale.GERMANY
            "French" -> java.util.Locale.FRANCE
            "Chinese" -> java.util.Locale.SIMPLIFIED_CHINESE
            "Turkish" -> java.util.Locale("tr", "TR")
            "Arabic" -> java.util.Locale("ar")
            else -> java.util.Locale("ru", "RU")
        }
        engine.language = locale
        lastSpokenText = text
        engine.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "streambox_tts_${System.currentTimeMillis()}")
    }

    LaunchedEffect(ttsEnabled) {
        if (!ttsEnabled) {
            ttsRef.value?.stop()
            exoPlayer.volume = 1.0f
        }
    }

    LaunchedEffect(currentChannel) {
        liveSubtitleRaw = ""
        liveSubtitleTranslated = null
        lastSpokenText = ""
        val item = MediaItem.Builder()
            .setUri(currentChannel.streamUrl)
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .build()
        exoPlayer.setMediaItem(item)
        exoPlayer.prepare()
        exoPlayer.play()
    }

    fun loadCountryChannels(isoCode: String, countryTitle: String) {
        showCountryDialog = false
        statusText = "Загрузка каналов: $countryTitle..."
        scope.launch {
            val url = "https://iptv-org.github.io/iptv/countries/${isoCode.lowercase()}.m3u"
            val loaded = withContext(Dispatchers.IO) {
                try {
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 8000
                    conn.readTimeout = 8000
                    val raw = conn.inputStream.bufferedReader().use { it.readText() }
                    M3uPlaylistParser.parse(raw).take(120).map { it.copy(category = countryTitle) }
                } catch (e: Exception) {
                    emptyList()
                }
            }
            if (loaded.isNotEmpty()) {
                channels = loaded + channels
                selectedCategory = countryTitle
                currentChannel = loaded.first()
                statusText = "Загружено каналов ($countryTitle): ${loaded.size}"
            } else {
                statusText = "Не удалось скачать список $countryTitle — проверьте интернет"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .padding(12.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .background(Color.Black)
        ) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = exoPlayer
                        useController = true
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
            liveSubtitleTranslated?.takeIf { it.isNotBlank() }?.let { subtitle ->
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 12.dp, vertical = 18.dp)
                        .background(Color(0xCC000000))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = subtitle,
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "CH ${currentChannel.number} • ${currentChannel.name}",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = statusText,
                color = Color(0xFF38BDF8),
                style = MaterialTheme.typography.bodySmall
            )
            if (translateEnabled && translator != null) {
                if (translating) {
                    Text(
                        text = "🌐 Перевод через Gemini ($targetLanguage)...",
                        color = Color(0xFFA78BFA),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                translatedName?.let {
                    Text(
                        text = "🌐 $it",
                        color = Color(0xFFC4B5FD),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                translatedEpg?.let {
                    Text(
                        text = it,
                        color = Color(0xFFA5B4FC),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                translationError?.let {
                    Text(
                        text = "⚠️ Ошибка Gemini: $it",
                        color = Color(0xFFF87171),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            } else if (translateEnabled && geminiApiKey.trim().isBlank()) {
                Text(
                    text = "🌐 Введите API-ключ Gemini в настройках перевода",
                    color = Color(0xFFFBBF24),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { showGeminiDialog = true },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = if (translateEnabled && translator != null) "🌐 Перевод: ВКЛ" else "🌐 Перевод",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(onClick = { showCountryDialog = true }) {
                    Text("🌍 Страны")
                }
                Button(onClick = onEnterPip) {
                    Text("PiP")
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Поиск канала или передачи...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(8.dp))

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(categories) { cat ->
                FilterChip(
                    selected = selectedCategory == cat,
                    onClick = { selectedCategory = cat },
                    label = { Text(cat) }
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(filteredChannels, key = { it.id }) { ch ->
                val isSelected = ch.id == currentChannel.id
                val isFav = favorites.contains(ch.id)
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { currentChannel = ch },
                    colors = CardDefaults.cardColors(
                        containerColor = if (isSelected) Color(0xFF0369A1) else Color(0xFF1E293B)
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "#${ch.number} ${ch.name}",
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "${ch.category} • ${ch.epg.firstOrNull()?.title ?: "Прямой эфир"}",
                                color = Color(0xFFCBD5E1),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        TextButton(
                            onClick = {
                                favorites = if (isFav) favorites - ch.id else favorites + ch.id
                            }
                        ) {
                            Text(if (isFav) "★" else "☆", color = Color(0xFFFBBF24))
                        }
                    }
                }
            }
        }
    }

    if (showCountryDialog) {
        AlertDialog(
            onDismissRequest = { showCountryDialog = false },
            title = { Text("🌍 Выберите страну (IPTV-ORG)") },
            text = {
                LazyColumn(modifier = Modifier.height(300.dp)) {
                    items(countryList) { (code, title) ->
                        TextButton(
                            onClick = { loadCountryChannels(code, title) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("$title (${code.uppercase()})", color = Color.White)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCountryDialog = false }) {
                    Text("Закрыть")
                }
            }
        )
    }

    if (showGeminiDialog) {
        AlertDialog(
            onDismissRequest = { showGeminiDialog = false },
            title = { Text("🌐 Агент перевода Gemini") },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Введите свой API-ключ Google AI (Gemini) и выберите язык перевода для прямого эфира.",
                        color = Color(0xFFCBD5E1),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = geminiApiKey,
                        onValueChange = { geminiApiKey = it },
                        placeholder = { Text("Gemini API Key") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Язык перевода:",
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(targetLanguages) { lang ->
                            FilterChip(
                                selected = targetLanguage == lang,
                                onClick = { targetLanguage = lang },
                                label = { Text(lang) }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Модель Gemini (можно ввести свою):",
                        color = Color.White,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = geminiModel,
                        onValueChange = { geminiModel = it },
                        placeholder = { Text("Например, gemini-2.5-flash") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(geminiModels) { model ->
                            FilterChip(
                                selected = geminiModel == model,
                                onClick = { geminiModel = model },
                                label = { Text(model) }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Переводить онлайн",
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Switch(
                            checked = translateEnabled,
                            onCheckedChange = { translateEnabled = it }
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Переводить звук (ASR)",
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Switch(
                            checked = audioTranslateEnabled,
                            onCheckedChange = { audioTranslateEnabled = it }
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Озвучивать перевод (TTS)",
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Switch(
                            checked = ttsEnabled,
                            onCheckedChange = { ttsEnabled = it }
                        )
                    }
                    translationError?.let {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "⚠️ $it",
                            color = Color(0xFFF87171),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showGeminiDialog = false }) {
                    Text("Готово")
                }
            }
        )
    }
}
