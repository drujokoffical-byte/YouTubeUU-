package com.drujok.youtubeuu

import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class VideoItem(
    val id: String,
    val title: String,
    val author: String,
    val views: Long,
    val lengthSeconds: Int,
    val thumbnailUrl: String
)

data class StreamOption(val quality: String, val url: String, val isAudio: Boolean = false)

val INVIDIOUS_INSTANCES = listOf(
    "https://inv.nadeko.net",
    "https://invidious.nerdvpn.de",
    "https://yt.artemislena.eu"
)

class LocalStore(context: Context) {
    private val prefs = context.getSharedPreferences("youtubeuu_store", Context.MODE_PRIVATE)

    fun loadList(key: String): List<VideoItem> {
        val raw = prefs.getString(key, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                VideoItem(
                    o.getString("id"), o.getString("title"), o.getString("author"),
                    o.optLong("views", 0L), o.optInt("len", 0), o.getString("thumb")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun saveList(key: String, list: List<VideoItem>) {
        val arr = JSONArray()
        list.take(100).forEach { v ->
            arr.put(JSONObject().apply {
                put("id", v.id); put("title", v.title); put("author", v.author)
                put("views", v.views); put("len", v.lengthSeconds); put("thumb", v.thumbnailUrl)
            })
        }
        prefs.edit().putString(key, arr.toString()).apply()
    }

    fun getString(key: String, default: String): String = prefs.getString(key, default) ?: default
    fun putString(key: String, value: String) = prefs.edit().putString(key, value).apply()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val context = LocalContext.current
            val store = remember { LocalStore(context) }
            var themeMode by remember { mutableStateOf(store.getString("theme", "system")) }
            val darkTheme = when (themeMode) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            val colorScheme = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
                }
                darkTheme -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colorScheme) {
                YouTubeUUScreen(themeMode = themeMode, onThemeChange = {
                    themeMode = it
                    store.putString("theme", it)
                })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YouTubeUUScreen(themeMode: String, onThemeChange: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { LocalStore(context) }

    var currentTab by remember { mutableStateOf(0) } // 0=Лента, 1=Избранное, 2=История, 3=Настройки
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf("Тренды") }
    var region by remember { mutableStateOf(store.getString("region", "UA")) }
    var preferredHost by remember { mutableStateOf(store.getString("host", INVIDIOUS_INSTANCES.first())) }

    var feedVideos by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    var favorites by remember { mutableStateOf(store.loadList("favorites")) }
    var history by remember { mutableStateOf(store.loadList("history")) }

    var isLoading by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }

    var activeVideo by remember { mutableStateOf<VideoItem?>(null) }
    var streamOptions by remember { mutableStateOf<List<StreamOption>>(emptyList()) }
    var selectedStream by remember { mutableStateOf<StreamOption?>(null) }
    var playbackSpeed by remember { mutableStateOf(1f) }
    var isStreamLoading by remember { mutableStateOf(false) }

    val categories = listOf("Тренды", "Музыка", "Игры", "Код", "Linux", "Наука")
    val hostsOrder = remember(preferredHost) { listOf(preferredHost) + INVIDIOUS_INSTANCES.filter { it != preferredHost } }

    fun loadVideos(query: String? = null) {
        scope.launch {
            isLoading = true
            errorText = null
            try {
                feedVideos = if (query.isNullOrBlank() || query == "Тренды") {
                    fetchTrending(hostsOrder, region)
                } else {
                    searchVideos(hostsOrder, query)
                }
            } catch (e: Exception) {
                errorText = "Ошибка сети: ${e.message}"
            } finally {
                isLoading = false
            }
        }
    }

    fun openVideo(video: VideoItem) {
        activeVideo = video
        streamOptions = emptyList()
        selectedStream = null
        playbackSpeed = 1f
        isStreamLoading = true
        val updatedHistory = listOf(video) + history.filter { it.id != video.id }
        history = updatedHistory
        store.saveList("history", updatedHistory)
        scope.launch {
            val opts = fetchStreamOptions(hostsOrder, video.id)
            streamOptions = opts
            selectedStream = opts.firstOrNull { !it.isAudio } ?: opts.firstOrNull()
            isStreamLoading = false
        }
    }

    fun toggleFavorite(video: VideoItem) {
        val exists = favorites.any { it.id == video.id }
        val updated = if (exists) favorites.filter { it.id != video.id } else listOf(video) + favorites
        favorites = updated
        store.saveList("favorites", updated)
        Toast.makeText(context, if (exists) "Убрано из избранного" else "Добавлено в избранное", Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(region, preferredHost) { loadVideos(selectedCategory) }

    Scaffold(
        topBar = {
            if (currentTab == 0) {
                Column(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Поиск в YouTubeUU...") },
                        singleLine = true,
                        shape = CircleShape,
                        leadingIcon = { Icon(Icons.Rounded.Search, null) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = ""; loadVideos(selectedCategory) }) {
                                    Icon(Icons.Rounded.Close, "Очистить")
                                }
                            } else {
                                IconButton(onClick = { loadVideos(searchQuery) }) {
                                    Icon(Icons.Rounded.ArrowForward, "Найти")
                                }
                            }
                        }
                    )
                    Spacer(Modifier.height(10.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(categories) { cat ->
                            FilterChip(
                                selected = selectedCategory == cat,
                                onClick = {
                                    selectedCategory = cat
                                    searchQuery = if (cat == "Тренды") "" else cat
                                    loadVideos(cat)
                                },
                                label = { Text(cat) },
                                shape = RoundedCornerShape(12.dp)
                            )
                        }
                    }
                }
            } else {
                TopAppBar(
                    title = {
                        Text(when (currentTab) { 1 -> "Избранное"; 2 -> "История"; else -> "Настройки" })
                    },
                    actions = {
                        if (currentTab == 2 && history.isNotEmpty()) {
                            IconButton(onClick = {
                                history = emptyList()
                                store.saveList("history", emptyList())
                                Toast.makeText(context, "История очищена", Toast.LENGTH_SHORT).show()
                            }) { Icon(Icons.Rounded.DeleteSweep, "Очистить") }
                        }
                    }
                )
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(selected = currentTab == 0, onClick = { currentTab = 0 }, icon = { Icon(Icons.Rounded.Home, null) }, label = { Text("Лента") })
                NavigationBarItem(selected = currentTab == 1, onClick = { currentTab = 1 }, icon = { Icon(Icons.Rounded.Bookmark, null) }, label = { Text("Избранное") })
                NavigationBarItem(selected = currentTab == 2, onClick = { currentTab = 2 }, icon = { Icon(Icons.Rounded.History, null) }, label = { Text("История") })
                NavigationBarItem(selected = currentTab == 3, onClick = { currentTab = 3 }, icon = { Icon(Icons.Rounded.Settings, null) }, label = { Text("Настройки") })
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            activeVideo?.let { video ->
                val isFav = favorites.any { it.id == video.id }
                Card(modifier = Modifier.fillMaxWidth().padding(12.dp), shape = RoundedCornerShape(20.dp)) {
                    Column {
                        Box(
                            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(MaterialTheme.colorScheme.scrim),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                isStreamLoading -> CircularProgressIndicator()
                                selectedStream != null -> ExoPlayerBox(selectedStream!!.url, playbackSpeed)
                                else -> Text("Поток недоступен", color = MaterialTheme.colorScheme.onPrimary)
                            }
                        }
                        LazyRow(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(streamOptions) { opt ->
                                FilterChip(
                                    selected = selectedStream?.url == opt.url,
                                    onClick = { selectedStream = opt },
                                    label = { Text(opt.quality) }
                                )
                            }
                            items(listOf(0.75f, 1f, 1.25f, 1.5f, 2f)) { spd ->
                                AssistChip(
                                    onClick = { playbackSpeed = spd },
                                    label = { Text(if (spd == 1f) "1x" else "${spd}x") },
                                    colors = AssistChipDefaults.assistChipColors(
                                        containerColor = if (playbackSpeed == spd) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
                                    )
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(video.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(video.author, style = MaterialTheme.typography.bodySmall)
                            }
                            IconButton(onClick = { toggleFavorite(video) }) {
                                Icon(if (isFav) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder, "Избранное")
                            }
                            IconButton(onClick = { shareVideo(context, video) }) {
                                Icon(Icons.Rounded.Share, "Поделиться")
                            }
                            IconButton(onClick = { selectedStream?.let { downloadVideo(context, it.url, video.title, it.isAudio) } }) {
                                Icon(Icons.Rounded.Download, "Скачать")
                            }
                            IconButton(onClick = { activeVideo = null; selectedStream = null }) {
                                Icon(Icons.Rounded.Close, "Закрыть")
                            }
                        }
                    }
                }
            }

            if (currentTab == 3) {
                SettingsTab(
                    themeMode = themeMode,
                    region = region,
                    host = preferredHost,
                    onThemeChange = onThemeChange,
                    onRegionChange = { region = it; store.putString("region", it) },
                    onHostChange = { preferredHost = it; store.putString("host", it) }
                )
            } else {
                val listToShow = when (currentTab) { 0 -> feedVideos; 1 -> favorites; else -> history }
                when {
                    currentTab == 0 && isLoading -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                    currentTab == 0 && errorText != null -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(errorText!!, color = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = { loadVideos(selectedCategory) }) { Text("Повторить") }
                        }
                    }
                    listToShow.isEmpty() -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                        Text(when (currentTab) { 1 -> "В избранном пока пусто"; 2 -> "История пуста"; else -> "Видео не найдены" })
                    }
                    else -> LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(listToShow, key = { "${currentTab}_${it.id}" }) { video ->
                            VideoCard(
                                video = video,
                                isFavorite = favorites.any { it.id == video.id },
                                onFavoriteClick = { toggleFavorite(video) },
                                onCopyLink = { copyVideoLink(context, video) },
                                onClick = { openVideo(video) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsTab(
    themeMode: String, region: String, host: String,
    onThemeChange: (String) -> Unit, onRegionChange: (String) -> Unit, onHostChange: (String) -> Unit
) {
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Text("Тема оформления", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("system" to "Авто", "light" to "Светлая", "dark" to "Тёмная").forEach { (id, label) ->
                    FilterChip(selected = themeMode == id, onClick = { onThemeChange(id) }, label = { Text(label) })
                }
            }
        }
        item {
            Text("Регион трендов", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listOf("UA", "US", "PL", "DE", "KZ")) { r ->
                    FilterChip(selected = region == r, onClick = { onRegionChange(r) }, label = { Text(r) })
                }
            }
        }
        item {
            Text("Основной сервер Invidious", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            INVIDIOUS_INSTANCES.forEach { h ->
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { onHostChange(h) }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = host == h, onClick = { onHostChange(h) })
                    Spacer(Modifier.width(8.dp))
                    Text(h.removePrefix("https://"))
                }
            }
        }
    }
}

@Composable
fun VideoCard(video: VideoItem, isFavorite: Boolean, onFavoriteClick: () -> Unit, onCopyLink: () -> Unit, onClick: () -> Unit) {
    ElevatedCard(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick), shape = RoundedCornerShape(20.dp)) {
        Column {
            Box {
                AsyncImage(
                    model = video.thumbnailUrl, contentDescription = video.title, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                )
                if (video.lengthSeconds > 0) {
                    Surface(
                        color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.78f), shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
                    ) {
                        Text(formatDuration(video.lengthSeconds), color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(video.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    Text("${video.author} • ${formatViews(video.views)}", style = MaterialTheme.typography.bodySmall)
                }
                IconButton(onClick = onFavoriteClick) { Icon(if (isFavorite) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder, "Избранное") }
                IconButton(onClick = onCopyLink) { Icon(Icons.Rounded.Link, "Копировать ссылку") }
            }
        }
    }
}

@Composable
fun ExoPlayerBox(url: String, speed: Float) {
    val context = LocalContext.current
    val exoPlayer = remember(url) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(url))
            prepare()
            playWhenReady = true
        }
    }
    LaunchedEffect(speed) { exoPlayer.playbackParameters = PlaybackParameters(speed) }
    DisposableEffect(exoPlayer) { onDispose { exoPlayer.release() } }
    AndroidView(factory = { PlayerView(it).apply { player = exoPlayer } }, modifier = Modifier.fillMaxSize())
}

private fun downloadVideo(context: Context, url: String, title: String, isAudio: Boolean) {
    val safeName = title.replace(Regex("[^a-zA-Z0-9а-яА-Я._- ]"), "_").take(60)
    val ext = if (isAudio) "m4a" else "mp4"
    val request = DownloadManager.Request(Uri.parse(url))
        .setTitle(title)
        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "$safeName.$ext")
    (context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
    Toast.makeText(context, "Загрузка начата в Downloads ($ext)", Toast.LENGTH_SHORT).show()
}

private fun shareVideo(context: Context, video: VideoItem) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, "${video.title}\nhttps://youtu.be/${video.id}")
    }
    context.startActivity(Intent.createChooser(intent, "Поделиться видео"))
}

private fun copyVideoLink(context: Context, video: VideoItem) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("YouTubeUU", "https://youtu.be/${video.id}"))
    Toast.makeText(context, "Ссылка скопирована", Toast.LENGTH_SHORT).show()
}

private suspend fun httpGet(urlString: String): String = withContext(Dispatchers.IO) {
    val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
        connectTimeout = 8000; readTimeout = 8000; setRequestProperty("User-Agent", "Mozilla/5.0")
    }
    try { conn.inputStream.bufferedReader().use { it.readText() } } finally { conn.disconnect() }
}

private val PIPED_INSTANCES = listOf(
    "https://pipedapi.kavin.rocks",
    "https://pipedapi.adminforge.de",
    "https://api.piped.private.coffee"
)

private suspend fun fetchTrending(hosts: List<String>, region: String): List<VideoItem> {
    var lastError: Exception? = null
    // 1. Сначала пробуем Piped API
    for (host in PIPED_INSTANCES) {
        try {
            val arr = JSONArray(httpGet("$host/trending?region=$region"))
            val list = parsePipedList(arr)
            if (list.isNotEmpty()) return list
        } catch (e: Exception) { lastError = e }
    }
    // 2. Резерв: Invidious
    for (host in hosts) {
        try { return parseVideoList(JSONArray(httpGet("$host/api/v1/trending?region=$region"))) }
        catch (e: Exception) { lastError = e }
    }
    throw lastError ?: Exception("Все серверы (Piped и Invidious) недоступны")
}

private suspend fun searchVideos(hosts: List<String>, query: String): List<VideoItem> {
    val q = URLEncoder.encode(query, "UTF-8")
    var lastError: Exception? = null
    for (host in PIPED_INSTANCES) {
        try {
            val obj = JSONObject(httpGet("$host/search?q=$q&filter=videos"))
            val items = obj.optJSONArray("items") ?: continue
            val list = parsePipedList(items)
            if (list.isNotEmpty()) return list
        } catch (e: Exception) { lastError = e }
    }
    for (host in hosts) {
        try { return parseVideoList(JSONArray(httpGet("$host/api/v1/search?q=$q&type=video"))) }
        catch (e: Exception) { lastError = e }
    }
    throw lastError ?: Exception("Ошибка поиска")
}

private suspend fun fetchStreamOptions(hosts: List<String>, videoId: String): List<StreamOption> {
    for (host in PIPED_INSTANCES) {
        try {
            val obj = JSONObject(httpGet("$host/streams/$videoId"))
            val list = mutableListOf<StreamOption>()
            val videos = obj.optJSONArray("videoStreams")
            if (videos != null) {
                for (i in 0 until videos.length()) {
                    val v = videos.getJSONObject(i)
                    if (!v.optBoolean("videoOnly", true)) {
                        val url = v.optString("url")
                        if (url.isNotEmpty()) list.add(StreamOption(v.optString("quality", "MP4"), url, false))
                    }
                }
            }
            val audios = obj.optJSONArray("audioStreams")
            if (audios != null && audios.length() > 0) {
                val url = audios.getJSONObject(0).optString("url")
                if (url.isNotEmpty()) list.add(StreamOption("Аудио", url, true))
            }
            if (list.isNotEmpty()) return list
        } catch (_: Exception) {}
    }
    for (host in hosts) {
        try {
            val obj = JSONObject(httpGet("$host/api/v1/videos/$videoId"))
            val list = mutableListOf<StreamOption>()
            val streams = obj.optJSONArray("formatStreams")
            if (streams != null) {
                for (i in 0 until streams.length()) {
                    val s = streams.getJSONObject(i)
                    val url = s.optString("url")
                    if (url.isNotEmpty()) list.add(StreamOption(s.optString("qualityLabel", "MP4"), url, false))
                }
            }
            if (list.isNotEmpty()) return list
        } catch (_: Exception) {}
    }
    return emptyList()
}

private fun parsePipedList(arr: JSONArray): List<VideoItem> = buildList {
    for (i in 0 until arr.length()) {
        val o = arr.getJSONObject(i)
        val rawUrl = o.optString("url")
        val id = rawUrl.substringAfter("v=").substringBefore("&")
        if (id.isEmpty()) continue
        add(VideoItem(
            id = id,
            title = o.optString("title", "Без названия"),
            author = o.optString("uploaderName", "Автор"),
            views = o.optLong("views", 0L),
            lengthSeconds = o.optInt("duration", 0),
            thumbnailUrl = o.optString("thumbnail", "https://i.ytimg.com/vi/$id/hqdefault.jpg")
        ))
    }
}

private fun parseVideoList(arr: JSONArray): List<VideoItem> = buildList {
    for (i in 0 until arr.length()) {
        val o = arr.getJSONObject(i)
        val id = o.optString("videoId")
        if (id.isEmpty()) continue
        val thumb = o.optJSONArray("videoThumbnails")?.optJSONObject(0)?.optString("url")
            ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        add(VideoItem(id, o.optString("title", "Без названия"), o.optString("author", "Автор"), o.optLong("viewCount"), o.optInt("lengthSeconds"), thumb))
    }
}

private fun formatDuration(sec: Int): String =
    if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)
    else "%d:%02d".format(sec / 60, sec % 60)

private fun formatViews(views: Long): String = when {
    views >= 1_000_000 -> "%.1f млн".format(views / 1_000_000.0)
    views >= 1_000 -> "${views / 1_000} тыс."
    else -> "$views"
}
