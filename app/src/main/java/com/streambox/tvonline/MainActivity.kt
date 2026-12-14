package com.streambox.tvonline

import android.app.PictureInPictureParams
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.io.InputStream
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

private const val DORAMA_CATEGORY = "🇰🇷 Корейские дорамы"
private const val ADULT_CATEGORY = "🔞 18+"
private const val MAX_ADULT_PLAYLIST_BYTES = 5 * 1024 * 1024
private const val EPG_REFRESH_INTERVAL_MS = 6L * 60 * 60 * 1000
private const val FAVORITES_PREF_KEY = "favorite_channel_ids"
private const val SORT_PREF_KEY = "channel_sort"
private const val SECURE_EPG_URL_KEY = "epg_xmltv_url"
private const val SECURE_ADULT_M3U_KEY = "adult_m3u_url"

private enum class ChannelSort(val label: String) {
    NUMBER("По номеру"),
    NAME("По названию"),
    CATEGORY("По категории")
}

private fun InputStream.readUtf8Limited(maxBytes: Int): String {
    val output = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
    val buffer = ByteArray(8 * 1024)
    var totalBytes = 0
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (totalBytes > maxBytes - count) throw IOException("Playlist exceeds size limit")
        output.write(buffer, 0, count)
        totalBytes += count
    }
    return output.toString(Charsets.UTF_8.name())
}

private fun isHttpsUrl(value: String): Boolean = runCatching {
    URL(value).let { it.protocol.equals("https", ignoreCase = true) && it.host.isNotBlank() }
}.getOrDefault(false)

private fun formatClockTime(timeMillis: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timeMillis))

private fun friendlyPlaybackError(error: PlaybackException): String {
    val code = error.errorCodeName
    return when {
        code.contains("IO_NETWORK", ignoreCase = true) -> "Проблема с интернетом или сервером канала."
        code.contains("IO_BAD_HTTP_STATUS", ignoreCase = true) -> "Сервер отклонил запрос. Ссылка могла истечь."
        code.contains("IO_FILE_NOT_FOUND", ignoreCase = true) -> "Поток не найден или ссылка больше не действует."
        code.contains("DECODING_FORMAT_UNSUPPORTED", ignoreCase = true) -> "Формат потока не поддерживается плеером."
        code.contains("PARSING_CONTAINER_MALFORMED", ignoreCase = true) -> "Поток повреждён или имеет неверный формат."
        else -> "Не удалось воспроизвести канал ($code). Проверьте ссылку и повторите попытку."
    }
}

// Публичные потоки из списка IPTV-ORG для России; адреса могут измениться.
private val doramaIptvChannels = listOf(
    TvChannel(
        id = "iptv_dorama",
        number = 5,
        name = "Dorama",
        category = DORAMA_CATEGORY,
        streamUrl = "https://fs.uplink.kz/dorama/mono.m3u8?token=onlinetv",
        epgId = "Dorama.ru@SD",
        epg = listOf(
            EpgProgram("LIVE", "Dorama", "IPTV-эфир корейских сериалов", 50)
        )
    ),
    TvChannel(
        id = "iptv_antenna_korean",
        number = 6,
        name = "ANTENNA Korean Cinema",
        category = DORAMA_CATEGORY,
        streamUrl = "https://live.antenna-tv.com/koreyskoe/index.m3u8",
        epgId = "ANTENNAKoreanCinema.ru@HD",
        epg = listOf(
            EpgProgram("LIVE", "Korean Cinema", "IPTV-эфир корейского кино и сериалов", 50)
        )
    )
)

class MainActivity : ComponentActivity() {
    private var exoPlayer: ExoPlayer? = null
    private var onRemoteKeyCallback: ((Int) -> Boolean)? = null
    private var onBackCallback: (() -> Boolean)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (onBackCallback?.invoke() != true) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                StreamBoxScreen(
                    onPlayerReady = { exoPlayer = it },
                    onRegisterRemoteKeyHandler = { onRemoteKeyCallback = it },
                    onRegisterBackHandler = { onBackCallback = it },
                    onEnterPip = { enterPip() },
                    onFullscreenChanged = { fullscreen -> setFullscreen(fullscreen) }
                )
            }
        }
    }

    private fun setFullscreen(fullscreen: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (fullscreen) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (onRemoteKeyCallback?.invoke(keyCode) == true) return true
        return super.onKeyDown(keyCode, event)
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

@OptIn(UnstableApi::class)
@Composable
fun StreamBoxScreen(
    onPlayerReady: (ExoPlayer) -> Unit,
    onRegisterRemoteKeyHandler: ((Int) -> Boolean) -> Unit,
    onRegisterBackHandler: (() -> Boolean) -> Unit,
    onEnterPip: () -> Unit,
    onFullscreenChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val preferences = remember(context) {
        context.getSharedPreferences("streambox_settings", Context.MODE_PRIVATE)
    }
    val initialEpgUrl = remember(context, preferences) {
        val secureUrl = SecureLocalSettings.getString(context, SECURE_EPG_URL_KEY)
        val legacyUrl = preferences.getString(SECURE_EPG_URL_KEY, "").orEmpty()
        when {
            !secureUrl.isNullOrBlank() -> {
                if (legacyUrl.isNotBlank()) preferences.edit().remove(SECURE_EPG_URL_KEY).apply()
                secureUrl
            }
            legacyUrl.isNotBlank() -> {
                SecureLocalSettings.putString(context, SECURE_EPG_URL_KEY, legacyUrl)
                preferences.edit().remove(SECURE_EPG_URL_KEY).apply()
                legacyUrl
            }
            else -> ""
        }
    }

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
            ) + doramaIptvChannels
        )
    }

    var currentChannel by remember { mutableStateOf(channels.first()) }
    var selectedCategory by remember { mutableStateOf("Все") }
    var searchQuery by remember { mutableStateOf("") }
    var favorites by remember(context) {
        mutableStateOf(preferences.getStringSet(FAVORITES_PREF_KEY, mutableSetOf<String>()).orEmpty().toSet())
    }
    var channelSort by remember(context) {
        val storedSort = preferences.getString(SORT_PREF_KEY, ChannelSort.NUMBER.name).orEmpty()
        mutableStateOf(runCatching { ChannelSort.valueOf(storedSort) }.getOrDefault(ChannelSort.NUMBER))
    }
    var showMainMenu by remember { mutableStateOf(false) }
    var showCountries by remember { mutableStateOf(false) }
    var showDramas by remember { mutableStateOf(false) }
    var showAdultMenu by remember { mutableStateOf(false) }
    var adultM3uUrl by remember(context) {
        mutableStateOf(SecureLocalSettings.getString(context, SECURE_ADULT_M3U_KEY).orEmpty())
    }
    var adultChannels by remember { mutableStateOf(emptyList<TvChannel>()) }
    var adultPreviousChannel by remember { mutableStateOf<TvChannel?>(null) }
    var isAdultPlayback by remember { mutableStateOf(false) }
    var isLoadingAdultPlaylist by remember { mutableStateOf(false) }
    var adultPlaylistStatus by remember { mutableStateOf<String?>(null) }
    var adultPlaylistStatusIsError by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var showTranslator by remember { mutableStateOf(false) }
    var showPlayerTranslator by remember { mutableStateOf(false) }
    var epgUrl by remember(context) { mutableStateOf(initialEpgUrl) }
    var activeEpgUrl by remember(context) { mutableStateOf(initialEpgUrl) }
    var epgLastUpdatedAtMillis by remember { mutableStateOf<Long?>(null) }
    var epgProgramsByChannelId by remember { mutableStateOf<Map<String, List<EpgProgram>>>(emptyMap()) }
    var isLoadingEpg by remember { mutableStateOf(false) }
    var epgStatus by remember { mutableStateOf<String?>(null) }
    var epgStatusIsError by remember { mutableStateOf(false) }
    var isFullscreen by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var countryQuery by remember { mutableStateOf("") }
    var loadingCountry by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf("Готов к просмотру") }
    var playbackError by remember { mutableStateOf<String?>(null) }
    var streamRetryRequest by remember { mutableStateOf(0) }
    val fullscreenPlayFocusRequester = remember { FocusRequester() }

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

    val filteredCountries = remember(countryList, countryQuery) {
        if (countryQuery.isBlank()) countryList
        else countryList.filter {
            it.second.contains(countryQuery, ignoreCase = true) ||
                it.first.equals(countryQuery, ignoreCase = true)
        }
    }

    val categories = remember(channels) {
        listOf("Все", "Избранное") + channels.map { it.category }.distinct()
    }

    val filteredChannels = remember(channels, selectedCategory, searchQuery, favorites, channelSort) {
        val matchingChannels = channels.filter { ch ->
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
        when (channelSort) {
            ChannelSort.NUMBER -> matchingChannels.sortedBy { it.number }
            ChannelSort.NAME -> matchingChannels.sortedBy { it.name.lowercase(Locale.ROOT) }
            ChannelSort.CATEGORY -> matchingChannels.sortedWith(
                compareBy<TvChannel> { it.category.lowercase(Locale.ROOT) }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )
        }
    }

    LaunchedEffect(favorites) {
        preferences.edit().putStringSet(FAVORITES_PREF_KEY, favorites.toMutableSet()).apply()
    }

    LaunchedEffect(channelSort) {
        preferences.edit().putString(SORT_PREF_KEY, channelSort.name).apply()
    }

    val playerAudioTap = remember { PlayerAudioTap() }
    val renderersFactory = remember(context, playerAudioTap) {
        object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(false)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(playerAudioTap.audioProcessor))
                .build()
        }
    }
    val exoPlayer = remember(context, renderersFactory) {
        ExoPlayer.Builder(context, renderersFactory).build().apply {
            playWhenReady = true
            onPlayerReady(this)
        }
    }

    DisposableEffect(playerAudioTap) {
        onDispose { playerAudioTap.stopActiveSession() }
    }

    var isPlayingState by remember { mutableStateOf(true) }
    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                isPlayingState = isPlaying
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    playbackError = null
                    statusText = "В эфире: ${currentChannel.name}"
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val message = friendlyPlaybackError(error)
                playbackError = message
                statusText = message
                if (isFullscreen) showControls = true
            }
        }
        exoPlayer.addListener(listener)
        onDispose { exoPlayer.removeListener(listener) }
    }

    fun stepChannel(delta: Int) {
        val channelList = if (isAdultPlayback && adultChannels.isNotEmpty()) adultChannels else filteredChannels
        if (channelList.isNotEmpty()) {
            val idx = channelList.indexOfFirst { it.id == currentChannel.id }.coerceAtLeast(0)
            val nextIdx = (idx + delta + channelList.size) % channelList.size
            currentChannel = channelList[nextIdx]
        }
    }

    fun togglePlayPause() {
        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
    }

    // Полный экран: скрыть/показать системные панели, держать экран включённым
    DisposableEffect(isFullscreen) {
        onFullscreenChanged(isFullscreen)
        onDispose { onFullscreenChanged(false) }
    }

    // При входе в полный экран показать панель управления
    LaunchedEffect(isFullscreen) {
        if (isFullscreen) showControls = true
    }

    LaunchedEffect(isFullscreen, isAdultPlayback) {
        if (!isFullscreen && isAdultPlayback) {
            currentChannel = adultPreviousChannel ?: channels.first()
            adultPreviousChannel = null
            isAdultPlayback = false
            selectedCategory = "Все"
        }
    }

    LaunchedEffect(isFullscreen, showControls) {
        if (isFullscreen && showControls) {
            fullscreenPlayFocusRequester.requestFocus()
        }
    }

    // Автоматически прятать панель управления в полном экране
    LaunchedEffect(isFullscreen, showControls, currentChannel, isPlayingState, playbackError) {
        if (isFullscreen && showControls && playbackError == null) {
            delay(3000)
            showControls = false
        }
    }

    // Кнопка «Назад»: закрывает отдельные меню, а из полного экрана возвращает к плееру
    LaunchedEffect(isFullscreen, showMainMenu, showCountries, showDramas, showAdultMenu, showGuide, showTranslator, showPlayerTranslator) {
        onRegisterBackHandler {
            when {
                showMainMenu -> {
                    showMainMenu = false
                    true
                }
                showCountries -> {
                    showCountries = false
                    true
                }
                showDramas -> {
                    showDramas = false
                    true
                }
                showAdultMenu -> {
                    showAdultMenu = false
                    true
                }
                showGuide -> {
                    showGuide = false
                    true
                }
                showPlayerTranslator -> {
                    showPlayerTranslator = false
                    true
                }
                showTranslator -> {
                    showTranslator = false
                    true
                }
                isFullscreen -> {
                    isFullscreen = false
                    true
                }
                else -> false
            }
        }
    }

    // В меню, странах, IPTV, EPG и переводчике клавиши обрабатывают элементы экрана.
    // В полноэкранном режиме D-pad управляет панелью, а CH+/CH− переключают каналы.
    LaunchedEffect(showMainMenu, showCountries, showDramas, showAdultMenu, showGuide, showTranslator, showPlayerTranslator, isFullscreen, showControls, filteredChannels, currentChannel) {
        onRegisterRemoteKeyHandler { keyCode ->
            if (showMainMenu || showCountries || showDramas || showAdultMenu || showGuide || showTranslator || showPlayerTranslator) return@onRegisterRemoteKeyHandler false
            when (keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP -> {
                    if (isFullscreen) showControls = true
                    stepChannel(-1)
                    true
                }
                KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    if (isFullscreen) showControls = true
                    stepChannel(1)
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (isFullscreen && showControls) {
                        false
                    } else {
                        if (isFullscreen) showControls = true
                        stepChannel(if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                        true
                    }
                }
                KeyEvent.KEYCODE_DPAD_CENTER -> {
                    if (isFullscreen && !showControls) {
                        showControls = true
                        true
                    } else {
                        false
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (isFullscreen) {
                        showControls = true
                        togglePlayPause()
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

    LaunchedEffect(currentChannel.id, currentChannel.streamUrl, streamRetryRequest) {
        playbackError = null
        statusText = "Подключение к каналу: ${currentChannel.name}"
        if (isFullscreen) showControls = true
        val itemBuilder = MediaItem.Builder().setUri(currentChannel.streamUrl)
        val streamPath = runCatching { URL(currentChannel.streamUrl).path }.getOrNull()
        if (streamPath?.endsWith(".m3u8", ignoreCase = true) == true) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        val item = itemBuilder.build()
        exoPlayer.setMediaItem(item)
        exoPlayer.prepare()
        exoPlayer.play()
    }

    fun loadCountryChannels(isoCode: String, countryTitle: String) {
        showCountries = false
        loadingCountry = countryTitle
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
            loadingCountry = null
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

    fun loadEpg(sourceUrl: String) {
        val url = sourceUrl.trim()
        if (!isHttpsUrl(url)) {
            epgStatus = "Укажите HTTPS-ссылку на XMLTV-файл от IPTV-провайдера."
            epgStatusIsError = true
            return
        }

        epgUrl = url
        activeEpgUrl = url
        val urlStoredSecurely = SecureLocalSettings.putString(context, SECURE_EPG_URL_KEY, url)
        preferences.edit().remove(SECURE_EPG_URL_KEY).apply()
        epgStatus = "Загружаю программу передач..."
        epgStatusIsError = false
        isLoadingEpg = true

        scope.launch {
            try {
                val guide = withContext(Dispatchers.IO) {
                    val connection = URL(url).openConnection() as HttpURLConnection
                    try {
                        connection.connectTimeout = 15000
                        connection.readTimeout = 30000
                        connection.setRequestProperty("Accept", "application/xml,text/xml,*/*")
                        connection.setRequestProperty("Accept-Encoding", "gzip")
                        val responseCode = connection.responseCode
                        if (responseCode !in 200..299) {
                            throw IOException("HTTP $responseCode")
                        }

                        val response = connection.inputStream
                        val isGzip = connection.contentEncoding?.contains("gzip", ignoreCase = true) == true ||
                            URL(url).path.endsWith(".gz", ignoreCase = true)
                        val xmlStream = if (isGzip) GZIPInputStream(response) else response
                        xmlStream.use { XmlTvGuideParser.parse(it) }
                    } finally {
                        connection.disconnect()
                    }
                }

                val matchedPrograms = channels.mapNotNull { channel ->
                    guide.programsFor(channel)
                        .takeIf { it.isNotEmpty() }
                        ?.let { channel.id to it }
                }.toMap()
                epgProgramsByChannelId = matchedPrograms
                val updatedChannels = channels.map { channel ->
                    matchedPrograms[channel.id]?.let { programs ->
                        channel.copy(epg = programs)
                    } ?: if (channel.epg.any { it.startTimeMillis != null }) {
                        channel.copy(epg = channel.epg.filter { it.startTimeMillis == null })
                    } else {
                        channel
                    }
                }
                channels = updatedChannels
                currentChannel = updatedChannels.firstOrNull { it.id == currentChannel.id } ?: currentChannel

                epgLastUpdatedAtMillis = System.currentTimeMillis()
                val mappingStatus = if (matchedPrograms.isEmpty()) {
                    "XMLTV загружен, но каналы не сопоставлены. Проверьте tvg-id в плейлисте."
                } else {
                    "EPG загружен: найдено каналов ${matchedPrograms.size} из ${channels.size}."
                }
                val saveStatus = if (urlStoredSecurely) "" else " Ссылку не удалось сохранить зашифрованно."
                epgStatus = "$mappingStatus$saveStatus Автообновление — каждые 6 часов."
                epgStatusIsError = matchedPrograms.isEmpty() || !urlStoredSecurely
            } catch (_: Exception) {
                epgStatus = "Не удалось загрузить или разобрать XMLTV. Проверьте HTTPS-ссылку и формат файла."
                epgStatusIsError = true
            } finally {
                isLoadingEpg = false
            }
        }
    }

    fun loadAdultPlaylist(sourceUrl: String) {
        val url = sourceUrl.trim()
        if (!isHttpsUrl(url)) {
            adultPlaylistStatus = "Укажите HTTPS-ссылку на M3U-плейлист провайдера."
            adultPlaylistStatusIsError = true
            return
        }

        isLoadingAdultPlaylist = true
        adultChannels = emptyList()
        adultPlaylistStatus = "Загружаю плейлист..."
        adultPlaylistStatusIsError = false
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val connection = URL(url).openConnection() as HttpURLConnection
                    try {
                        connection.connectTimeout = 12000
                        connection.readTimeout = 25000
                        connection.setRequestProperty("Accept", "audio/x-mpegurl,application/vnd.apple.mpegurl,*/*")
                        val responseCode = connection.responseCode
                        if (responseCode !in 200..299) throw IOException("HTTP $responseCode")
                        if (!connection.url.protocol.equals("https", ignoreCase = true)) {
                            throw IOException("Insecure playlist redirect")
                        }
                        val playlist = connection.inputStream.use { it.readUtf8Limited(MAX_ADULT_PLAYLIST_BYTES) }
                        val parsedChannels = M3uPlaylistParser.parse(playlist).take(300)
                        parsedChannels to parsedChannels.filter { isHttpsUrl(it.streamUrl) }
                    } finally {
                        connection.disconnect()
                    }
                }
                val parsedChannels = result.first
                val secureChannels = result.second

                if (secureChannels.isEmpty()) {
                    adultPlaylistStatus = when {
                        parsedChannels.isEmpty() -> "В плейлисте не найдено каналов M3U."
                        else -> "В плейлисте нет поддерживаемых HTTPS-потоков. HTTP-ссылки не загружаются."
                    }
                    adultPlaylistStatusIsError = true
                    return@launch
                }

                adultChannels = secureChannels.mapIndexed { index, channel ->
                    channel.copy(
                        id = "adult_${channel.id}",
                        number = index + 1,
                        category = ADULT_CATEGORY
                    )
                }
                val urlStoredSecurely = SecureLocalSettings.putString(context, SECURE_ADULT_M3U_KEY, url)
                val importedStatus = if (secureChannels.size < parsedChannels.size) {
                    "Каналов загружено: ${adultChannels.size}; неподдерживаемые ссылки пропущены."
                } else {
                    "Каналов загружено: ${adultChannels.size}."
                }
                adultPlaylistStatus = if (urlStoredSecurely) {
                    "$importedStatus Ссылка сохранена зашифрованно на устройстве."
                } else {
                    "$importedStatus Не удалось сохранить ссылку зашифрованно."
                }
                adultPlaylistStatusIsError = !urlStoredSecurely
            } catch (_: Exception) {
                adultPlaylistStatus = "Не удалось загрузить M3U. Проверьте HTTPS-адрес и формат плейлиста."
                adultPlaylistStatusIsError = true
            } finally {
                isLoadingAdultPlaylist = false
            }
        }
    }

    LaunchedEffect(Unit) {
        if (activeEpgUrl.isNotBlank()) loadEpg(activeEpgUrl)
        while (true) {
            delay(EPG_REFRESH_INTERVAL_MS)
            val urlToRefresh = activeEpgUrl
            if (urlToRefresh.isNotBlank() && !isLoadingEpg) loadEpg(urlToRefresh)
        }
    }

    LaunchedEffect(showAdultMenu) {
        if (showAdultMenu && adultChannels.isEmpty() && adultM3uUrl.isNotBlank() && !isLoadingAdultPlaylist) {
            loadAdultPlaylist(adultM3uUrl)
        }
    }

    when {
        showMainMenu -> {
            MainMenuScreen(
                onBack = { showMainMenu = false },
                onOpenCountries = {
                    showMainMenu = false
                    showCountries = true
                },
                onOpenDramas = {
                    showMainMenu = false
                    showDramas = true
                },
                onOpenAdult = {
                    showMainMenu = false
                    showAdultMenu = true
                },
                onOpenEpg = {
                    showMainMenu = false
                    showGuide = true
                },
                onOpenTranslator = {
                    showMainMenu = false
                    showTranslator = true
                }
            )
        }

        showAdultMenu -> {
            AdultIptvScreen(
                playlistUrl = adultM3uUrl,
                onPlaylistUrlChange = { adultM3uUrl = it },
                channels = adultChannels,
                isLoading = isLoadingAdultPlaylist,
                status = adultPlaylistStatus,
                statusIsError = adultPlaylistStatusIsError,
                onLoadPlaylist = { url -> loadAdultPlaylist(url) },
                onClearPlaylist = {
                    SecureLocalSettings.remove(context, SECURE_ADULT_M3U_KEY)
                    adultM3uUrl = ""
                    adultChannels = emptyList()
                    favorites = favorites.filterNot { it.startsWith("adult_") }.toSet()
                    adultPlaylistStatus = "Сохранённая ссылка удалена с устройства."
                    adultPlaylistStatusIsError = false
                },
                onBack = { showAdultMenu = false },
                onWatch = { channel ->
                    adultPreviousChannel = currentChannel
                    isAdultPlayback = true
                    currentChannel = channel
                    statusText = "Подключение к 18+ IPTV: ${channel.name}"
                    showAdultMenu = false
                    isFullscreen = true
                    showControls = true
                }
            )
        }

        // Отдельный экран IPTV-каналов с корейскими сериалами
        showDramas -> {
            DoramaScreen(
                channels = channels.filter { it.category == DORAMA_CATEGORY },
                onBack = { showDramas = false },
                onWatch = { channel ->
                    currentChannel = channel
                    selectedCategory = DORAMA_CATEGORY
                    searchQuery = ""
                    statusText = "Подключение к IPTV: ${channel.name}"
                    showDramas = false
                }
            )
        }

        // Отдельное меню выбора стран (полноэкранный экран)
        showCountries -> {
            CountriesScreen(
                countries = filteredCountries,
                query = countryQuery,
                onQueryChange = { countryQuery = it },
                loadingTitle = loadingCountry,
                onBack = { showCountries = false },
                onCountryClick = { code, title -> loadCountryChannels(code, title) }
            )
        }

        showGuide -> {
            EpgGuideScreen(
                channels = channels,
                programsByChannelId = epgProgramsByChannelId,
                url = epgUrl,
                onUrlChange = { epgUrl = it },
                isLoading = isLoadingEpg,
                status = epgStatus,
                statusIsError = epgStatusIsError,
                lastUpdatedAtMillis = epgLastUpdatedAtMillis,
                onLoad = { url -> loadEpg(url) },
                onClearUrl = {
                    SecureLocalSettings.remove(context, SECURE_EPG_URL_KEY)
                    preferences.edit().remove(SECURE_EPG_URL_KEY).apply()
                    epgUrl = ""
                    activeEpgUrl = ""
                    epgProgramsByChannelId = emptyMap()
                    epgLastUpdatedAtMillis = null
                    val clearedChannels = channels.map { channel ->
                        if (channel.epg.any { it.startTimeMillis != null }) {
                            channel.copy(epg = channel.epg.filter { it.startTimeMillis == null })
                        } else {
                            channel
                        }
                    }
                    channels = clearedChannels
                    currentChannel = clearedChannels.firstOrNull { it.id == currentChannel.id } ?: currentChannel
                    epgStatus = "Сохранённая XMLTV-ссылка удалена."
                    epgStatusIsError = false
                },
                onBack = { showGuide = false },
                onWatch = { channel ->
                    currentChannel = channel
                    selectedCategory = channel.category
                    searchQuery = ""
                    statusText = "Подключение к каналу: ${channel.name}"
                    showGuide = false
                }
            )
        }

        showTranslator -> {
            OnlineTranslatorScreen(onBack = { showTranslator = false })
        }

        // Полноэкранный просмотр
        isFullscreen -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            player = exoPlayer
                            useController = false
                            setOnClickListener { showControls = !showControls }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                if (showControls) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                                .padding(10.dp)
                        ) {
                            Column {
                                Text(
                                    text = "CH ${currentChannel.number} • ${currentChannel.name}",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = currentChannel.epg.firstOrNull()?.title ?: "Прямой эфир",
                                    color = Color(0xFFCBD5E1),
                                    style = MaterialTheme.typography.bodySmall
                                )
                                if (playbackError != null) {
                                    Text(
                                        text = playbackError.orEmpty(),
                                        color = Color(0xFFFCA5A5),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(
                                    onClick = { stepChannel(-1) },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("◀ Канал")
                                }
                                OutlinedButton(
                                    onClick = { togglePlayPause() },
                                    modifier = Modifier
                                        .weight(1f)
                                        .focusRequester(fullscreenPlayFocusRequester)
                                ) {
                                    Text(if (isPlayingState) "⏸ Пауза" else "▶ Играть")
                                }
                                OutlinedButton(
                                    onClick = { stepChannel(1) },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Канал ▶")
                                }
                            }
                            if (playbackError != null) {
                                OutlinedButton(
                                    onClick = { streamRetryRequest += 1 },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("↻ Повторить подключение")
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(
                                    onClick = onEnterPip,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("PiP")
                                }
                                OutlinedButton(
                                    onClick = { showPlayerTranslator = true },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("🌐 Перевод")
                                }
                                Button(
                                    onClick = { isFullscreen = false },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("⛶ Свернуть")
                                }
                            }
                        }
                    }
                }
                if (showPlayerTranslator) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.38f))
                    ) {
                        OnlineTranslatorScreen(
                            onBack = { showPlayerTranslator = false },
                            playerAudioTap = playerAudioTap,
                            inPlayer = true,
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .widthIn(max = 520.dp)
                                .fillMaxHeight()
                        )
                    }
                }
            }
        }

        // Обычный экран
        else -> {
            Box(modifier = Modifier.fillMaxSize()) {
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
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Column {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "CH ${currentChannel.number} • ${currentChannel.name}",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = statusText,
                                color = if (playbackError != null) Color(0xFFFCA5A5) else Color(0xFF38BDF8),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        if (playbackError != null) {
                            OutlinedButton(
                                onClick = { streamRetryRequest += 1 },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("↻ Повторить подключение")
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = { showMainMenu = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("☰ Меню")
                            }
                            OutlinedButton(
                                onClick = {
                                    isFullscreen = true
                                    showControls = true
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("⛶ На весь экран")
                            }
                            OutlinedButton(
                                onClick = onEnterPip,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("PiP")
                            }
                            OutlinedButton(
                                onClick = { showPlayerTranslator = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("🌐 Перевод")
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

                    Spacer(modifier = Modifier.height(4.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(ChannelSort.values().toList()) { sort ->
                            FilterChip(
                                selected = channelSort == sort,
                                onClick = { channelSort = sort },
                                label = { Text(sort.label) }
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
                                    ChannelLogo(ch, modifier = Modifier.size(44.dp))
                                    Spacer(modifier = Modifier.width(10.dp))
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

                if (showPlayerTranslator) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.38f))
                    ) {
                        OnlineTranslatorScreen(
                            onBack = { showPlayerTranslator = false },
                            playerAudioTap = playerAudioTap,
                            inPlayer = true,
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .widthIn(max = 520.dp)
                                .fillMaxHeight()
                        )
                    }
                }
            }
        }
    }
}

/**
 * Отдельное меню выбора стран: полноэкранный экран со списком стран,
 * поиском и кнопкой «Назад». Плеер продолжает играть в фоне.
 */
@Composable
fun CountriesScreen(
    countries: List<Pair<String, String>>,
    query: String,
    onQueryChange: (String) -> Unit,
    loadingTitle: String?,
    onBack: () -> Unit,
    onCountryClick: (String, String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .padding(12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(onClick = onBack) {
                Text("← Назад")
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = "🌍 Страны (IPTV-ORG)",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleLarge
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = { Text("Поиск страны...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        if (loadingTitle != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "Загрузка каналов: $loadingTitle...",
                    color = Color(0xFF38BDF8),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (countries.isEmpty()) {
            Text(
                text = "Страны не найдены",
                color = Color(0xFFCBD5E1),
                style = MaterialTheme.typography.bodyMedium
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(countries, key = { it.first }) { (code, title) ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onCountryClick(code, title) },
                        colors = CardDefaults.cardColors(
                            containerColor = Color(0xFF1E293B)
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = title,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.titleMedium
                            )
                            AssistChip(
                                onClick = { onCountryClick(code, title) },
                                label = { Text(code.uppercase()) }
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Экран IPTV-потоков с корейскими сериалами. */
@Composable
fun DoramaScreen(
    channels: List<TvChannel>,
    onBack: () -> Unit,
    onWatch: (TvChannel) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack) {
                Text("← Назад")
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = "🇰🇷 IPTV: корейские дорамы",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleLarge
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Потоки из публичного IPTV-списка для России. Адреса могут измениться; язык эфира зависит от вещателя.",
            color = Color(0xFFCBD5E1),
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(modifier = Modifier.height(12.dp))

        if (channels.isEmpty()) {
            Text(
                text = "В подборке пока нет каналов",
                color = Color(0xFFCBD5E1),
                style = MaterialTheme.typography.bodyMedium
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(channels, key = { it.id }) { channel ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ChannelLogo(channel, modifier = Modifier.size(56.dp))
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = channel.name,
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = channel.epg.firstOrNull()?.description ?: "IPTV-поток",
                                    color = Color(0xFFCBD5E1),
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Button(
                                    onClick = { onWatch(channel) },
                                    modifier = Modifier.align(Alignment.End)
                                ) {
                                    Text("Смотреть")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Телепрограмма XMLTV: текущая передача и следующая для сопоставленных каналов. */
@Composable
fun EpgGuideScreen(
    channels: List<TvChannel>,
    programsByChannelId: Map<String, List<EpgProgram>>,
    url: String,
    onUrlChange: (String) -> Unit,
    isLoading: Boolean,
    status: String?,
    statusIsError: Boolean,
    lastUpdatedAtMillis: Long?,
    onLoad: (String) -> Unit,
    onClearUrl: () -> Unit,
    onBack: () -> Unit,
    onWatch: (TvChannel) -> Unit
) {
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }

    LaunchedEffect(programsByChannelId) {
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(60_000)
        }
    }

    val channelsWithEpg = remember(channels, programsByChannelId) {
        channels.filter { !programsByChannelId[it.id].isNullOrEmpty() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack) {
                Text("← Назад")
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = "📅 Программа передач EPG",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleLarge
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Укажите HTTPS XMLTV-ссылку провайдера. Каналы сопоставляются по tvg-id или имени; ссылка хранится зашифрованно, обновление — каждые 6 часов при открытом приложении.",
            color = Color(0xFFCBD5E1),
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = url,
                onValueChange = onUrlChange,
                placeholder = { Text("https://.../epg.xml") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = { onLoad(url) },
                enabled = url.isNotBlank() && !isLoading
            ) {
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                } else {
                    Text("Загрузить")
                }
            }
        }
        if (url.isNotBlank()) {
            TextButton(onClick = onClearUrl) {
                Text("Удалить сохранённую XMLTV-ссылку")
            }
        }

        if (status != null) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = status,
                color = if (statusIsError) Color(0xFFFCA5A5) else Color(0xFF38BDF8),
                style = MaterialTheme.typography.bodySmall
            )
        }
        if (lastUpdatedAtMillis != null) {
            Text(
                text = "Последнее успешное обновление: ${formatClockTime(lastUpdatedAtMillis)}",
                color = Color(0xFF94A3B8),
                style = MaterialTheme.typography.bodySmall
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (channelsWithEpg.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (programsByChannelId.isEmpty()) {
                        "Загрузите XMLTV-файл, чтобы увидеть текущие и следующие передачи."
                    } else {
                        "Нет каналов с EPG. Проверьте, совпадают ли tvg-id в плейлисте и XMLTV."
                    },
                    color = Color(0xFFCBD5E1),
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        } else {
            Text(
                text = "Каналов с программой: ${channelsWithEpg.size}",
                color = Color(0xFF38BDF8),
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(modifier = Modifier.height(6.dp))

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(channelsWithEpg, key = { it.id }) { channel ->
                    val programs = programsByChannelId[channel.id].orEmpty()
                    val currentProgram = programs.firstOrNull { program ->
                        val start = program.startTimeMillis
                        val end = program.endTimeMillis
                        start != null && end != null && nowMillis in start until end
                    }
                    val nextProgram = programs.firstOrNull { program ->
                        val start = program.startTimeMillis
                        start != null && start > nowMillis
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ChannelLogo(channel, modifier = Modifier.size(44.dp))
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = "CH ${channel.number} • ${channel.name}",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.weight(1f)
                                )
                            }

                            if (currentProgram != null) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "СЕЙЧАС · ${currentProgram.timeRange}",
                                    color = Color(0xFF38BDF8),
                                    style = MaterialTheme.typography.labelMedium
                                )
                                Text(
                                    text = currentProgram.title,
                                    color = Color.White,
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                val start = currentProgram.startTimeMillis ?: nowMillis
                                val end = currentProgram.endTimeMillis ?: nowMillis
                                val progress = if (end > start) {
                                    ((nowMillis - start).toFloat() / (end - start).toFloat())
                                        .coerceIn(0f, 1f)
                                } else {
                                    0f
                                }
                                LinearProgressIndicator(
                                    progress = progress,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                if (currentProgram.description.isNotBlank()) {
                                    Text(
                                        text = currentProgram.description,
                                        color = Color(0xFFCBD5E1),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            } else if (nextProgram != null) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Сейчас программа не указана",
                                    color = Color(0xFFCBD5E1),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }

                            if (nextProgram != null) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "ДАЛЕЕ · ${nextProgram.timeRange}",
                                    color = Color(0xFF38BDF8),
                                    style = MaterialTheme.typography.labelMedium
                                )
                                Text(
                                    text = nextProgram.title,
                                    color = Color.White,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }

                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = { onWatch(channel) },
                                modifier = Modifier.align(Alignment.End)
                            ) {
                                Text("Смотреть")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelLogo(channel: TvChannel, modifier: Modifier = Modifier) {
    val logoUrl = channel.logoUrl?.takeIf { it.startsWith("https://", ignoreCase = true) }
    val badge = channel.name.trim()
        .split(Regex("\\s+"))
        .firstOrNull()
        .orEmpty()
        .take(2)
        .uppercase(Locale.ROOT)
        .ifBlank { "TV" }

    Box(
        modifier = modifier.background(Color(0xFF334155), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center
    ) {
        if (logoUrl != null) {
            AsyncImage(
                model = logoUrl,
                contentDescription = "Логотип ${channel.name}",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(3.dp)
            )
        } else {
            Text(
                text = badge,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelLarge
            )
        }
    }
}

/** Главное меню навигации для Android TV и пульта управления. */
@Composable
fun MainMenuScreen(
    onBack: () -> Unit,
    onOpenCountries: () -> Unit,
    onOpenDramas: () -> Unit,
    onOpenAdult: () -> Unit,
    onOpenEpg: () -> Unit,
    onOpenTranslator: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = painterResource(id = R.drawable.ic_streambox_logo),
                contentDescription = "Логотип StreamBox TV",
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(44.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            OutlinedButton(onClick = onBack) {
                Text("← Назад")
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = "Меню StreamBox TV",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleLarge
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Выберите раздел",
            color = Color(0xFFCBD5E1),
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(modifier = Modifier.height(12.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MainMenuItem(
                title = "🌍 Страны",
                description = "Открытые IPTV-каналы по странам",
                onClick = onOpenCountries,
                modifier = Modifier.weight(1f)
            )
            MainMenuItem(
                title = "🇰🇷 Корейские дорамы",
                description = "Доступные корейские IPTV-каналы",
                onClick = onOpenDramas,
                modifier = Modifier.weight(1f)
            )
            MainMenuItem(
                title = "🔞 18+",
                description = "Подключите свой HTTPS M3U-плейлист",
                onClick = onOpenAdult,
                modifier = Modifier.weight(1f)
            )
            MainMenuItem(
                title = "📅 EPG — программа передач",
                description = "Расписание из XMLTV-файла провайдера",
                onClick = onOpenEpg,
                modifier = Modifier.weight(1f)
            )
            MainMenuItem(
                title = "🌐 Онлайн-переводчик",
                description = "Перевод текста через интернет",
                onClick = onOpenTranslator,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun MainMenuItem(
    title: String,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Button(
        onClick = onClick,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = title,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

/** Раздел 18+ использует только предоставленный пользователем IPTV-плейлист. */
@Composable
fun AdultIptvScreen(
    playlistUrl: String,
    onPlaylistUrlChange: (String) -> Unit,
    channels: List<TvChannel>,
    isLoading: Boolean,
    status: String?,
    statusIsError: Boolean,
    onLoadPlaylist: (String) -> Unit,
    onClearPlaylist: () -> Unit,
    onBack: () -> Unit,
    onWatch: (TvChannel) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack) {
                Text("← Назад")
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = "🔞 IPTV 18+",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleLarge
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Загрузите отдельный M3U-плейлист 18+ вашего IPTV-провайдера. Встроенных потоков нет; принимаются только HTTPS-ссылки.",
            color = Color(0xFFCBD5E1),
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = playlistUrl,
                onValueChange = onPlaylistUrlChange,
                placeholder = { Text("https://провайдер/playlist.m3u") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = { onLoadPlaylist(playlistUrl) },
                enabled = playlistUrl.isNotBlank() && !isLoading
            ) {
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                } else {
                    Text("Загрузить")
                }
            }
        }
        Text(
            text = "Принимаются только HTTPS-плейлисты и HTTPS-потоки. Ссылка хранится зашифрованно на устройстве.",
            color = Color(0xFF94A3B8),
            style = MaterialTheme.typography.bodySmall
        )
        if (playlistUrl.isNotBlank()) {
            TextButton(onClick = onClearPlaylist) {
                Text("Удалить сохранённую ссылку и каналы")
            }
        }

        if (status != null) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = status,
                color = if (statusIsError) Color(0xFFFCA5A5) else Color(0xFF38BDF8),
                style = MaterialTheme.typography.bodySmall
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        if (channels.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "После загрузки плейлиста его каналы появятся здесь.",
                    color = Color(0xFFCBD5E1),
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(channels, key = { it.id }) { channel ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ChannelLogo(channel, modifier = Modifier.size(44.dp))
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "${channel.number}. ${channel.name}",
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f)
                            )
                            Button(onClick = { onWatch(channel) }) {
                                Text("Смотреть")
                            }
                        }
                    }
                }
            }
        }
    }
}
