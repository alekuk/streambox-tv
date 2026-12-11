package com.streambox.tvonline

import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.widget.Toast
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

private data class DoramaCatalog(
    val name: String,
    val url: String,
    val description: String
)

private val doramaCatalogs = listOf(
    DoramaCatalog(
        "Rakuten Viki",
        "https://www.viki.com/",
        "Каталог азиатских сериалов. Проверьте язык субтитров и доступность в вашем регионе."
    ),
    DoramaCatalog(
        "Иви",
        "https://www.ivi.ru/",
        "Откройте поиск сервиса и проверьте корейские сериалы с русской озвучкой или субтитрами."
    ),
    DoramaCatalog(
        "Кинопоиск",
        "https://www.kinopoisk.ru/",
        "Ищите корейские дорамы в каталоге и проверяйте доступные языковые дорожки."
    ),
    DoramaCatalog(
        "Wink",
        "https://wink.ru/",
        "Проверьте каталог сериала и наличие русской озвучки или субтитров."
    ),
    DoramaCatalog(
        "Okko",
        "https://okko.tv/",
        "Проверьте доступность корейских сериалов и русского перевода в каталоге."
    ),
    DoramaCatalog(
        "KION",
        "https://kion.ru/",
        "Откройте каталог и проверьте языки озвучки и субтитров выбранной дорамы."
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
    var showCountries by remember { mutableStateOf(false) }
    var showDramas by remember { mutableStateOf(false) }
    var isFullscreen by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var countryQuery by remember { mutableStateOf("") }
    var loadingCountry by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf("Готов к просмотру") }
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

    val exoPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            playWhenReady = true
            onPlayerReady(this)
        }
    }

    var isPlayingState by remember { mutableStateOf(true) }
    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                isPlayingState = isPlaying
            }
        }
        exoPlayer.addListener(listener)
        onDispose { exoPlayer.removeListener(listener) }
    }

    fun stepChannel(delta: Int) {
        if (filteredChannels.isNotEmpty()) {
            val idx = filteredChannels.indexOfFirst { it.id == currentChannel.id }.coerceAtLeast(0)
            val nextIdx = (idx + delta + filteredChannels.size) % filteredChannels.size
            currentChannel = filteredChannels[nextIdx]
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

    LaunchedEffect(isFullscreen, showControls) {
        if (isFullscreen && showControls) {
            fullscreenPlayFocusRequester.requestFocus()
        }
    }

    // Автоматически прятать панель управления в полном экране
    LaunchedEffect(isFullscreen, showControls, currentChannel, isPlayingState) {
        if (isFullscreen && showControls) {
            delay(3000)
            showControls = false
        }
    }

    // Кнопка «Назад»: из меню стран/дорам — назад к плееру, из полного экрана — свернуть
    LaunchedEffect(isFullscreen, showCountries, showDramas) {
        onRegisterBackHandler {
            when {
                showCountries -> {
                    showCountries = false
                    true
                }
                showDramas -> {
                    showDramas = false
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

    // В меню стран и каталоге дорам клавиши обрабатывают элементы экрана.
    // В полноэкранном режиме D-pad управляет панелью, а CH+/CH− переключают каналы.
    LaunchedEffect(showCountries, showDramas, isFullscreen, showControls, filteredChannels, currentChannel) {
        onRegisterRemoteKeyHandler { keyCode ->
            if (showCountries || showDramas) return@onRegisterRemoteKeyHandler false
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

    LaunchedEffect(currentChannel) {
        if (isFullscreen) showControls = true
        val item = MediaItem.Builder()
            .setUri(currentChannel.streamUrl)
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .build()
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

    when {
        // Отдельный каталог легальных сервисов с корейскими дорамами
        showDramas -> {
            DoramaScreen(onBack = { showDramas = false })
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
            }
        }

        // Обычный экран
        else -> {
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
                            color = Color(0xFF38BDF8),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = {
                                showDramas = false
                                showCountries = true
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("🌍 Страны")
                        }
                        OutlinedButton(
                            onClick = {
                                showCountries = false
                                showDramas = true
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("🇰🇷 Дорамы")
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = {
                                isFullscreen = true
                                showControls = true
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("⛶ На весь экран")
                        }
                        Button(
                            onClick = onEnterPip,
                            modifier = Modifier.weight(1f)
                        ) {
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

/** Экран с переходами на официальные каталоги сериалов. */
@Composable
fun DoramaScreen(onBack: () -> Unit) {
    val context = LocalContext.current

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
                text = "🇰🇷 Корейские дорамы",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleLarge
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Откройте официальный каталог и ищите «корейские дорамы». Наличие сериала, русской озвучки или субтитров зависит от сервиса и региона.",
            color = Color(0xFFCBD5E1),
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(modifier = Modifier.height(12.dp))

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(doramaCatalogs, key = { it.name }) { catalog ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp)
                    ) {
                        Text(
                            text = catalog.name,
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = catalog.description,
                            color = Color(0xFFCBD5E1),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                try {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(catalog.url))
                                    )
                                } catch (_: ActivityNotFoundException) {
                                    Toast.makeText(
                                        context,
                                        "Не найдено приложение для открытия сайта",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            },
                            modifier = Modifier.align(Alignment.End)
                        ) {
                            Text("Открыть каталог")
                        }
                    }
                }
            }
        }
    }
}
