package com.drujok.youtubeuu

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.io.OutputStreamWriter
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.StreamInfo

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

val PIPED_INSTANCES = listOf(
    "https://pipedapi.kavin.rocks",
    "https://pipedapi.adminforge.de",
    "https://api.piped.private.coffee"
)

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
    var region by remember { mutableStateOf(store.getString("region", "RU")) }

    var feedVideos by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    var favorites by remember { mutableStateOf(store.loadList("favorites")) }
    var history by remember { mutableStateOf(store.loadList("history")) }

    var isLoading by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var activeVideo by remember { mutableStateOf<VideoItem?>(null) }
    var webOverlayTitle by remember { mutableStateOf<String?>(null) }
    var webOverlayUrl by remember { mutableStateOf<String?>(null) }

    val categories = listOf("Тренды", "Музыка", "Игры", "Linux", "Наука")

    fun loadVideos(query: String? = null) {
        scope.launch {
            isLoading = true
            errorText = null
            try {
                feedVideos = if (query.isNullOrBlank() || query == "Тренды") {
                    fetchTrending(region)
                } else {
                    searchVideos(query)
                }
            } catch (e: Exception) {
                errorText = "Не удалось загрузить: ${e.message}"
            } finally {
                isLoading = false
            }
        }
    }

    fun openVideo(video: VideoItem) {
        activeVideo = video
        val updatedHistory = listOf(video) + history.filter { it.id != video.id }
        history = updatedHistory
        store.saveList("history", updatedHistory)
    }

    fun removeFromHistory(video: VideoItem) {
        val updated = history.filter { it.id != video.id }
        history = updated
        store.saveList("history", updated)
        Toast.makeText(context, "Удалено из истории", Toast.LENGTH_SHORT).show()
    }

    fun toggleFavorite(video: VideoItem) {
        val exists = favorites.any { it.id == video.id }
        val updated = if (exists) favorites.filter { it.id != video.id } else listOf(video) + favorites
        favorites = updated
        store.saveList("favorites", updated)
        Toast.makeText(context, if (exists) "Убрано из избранного" else "Добавлено в избранное", Toast.LENGTH_SHORT).show()
    }

    var showBetaDialog by remember { mutableStateOf(true) }

    LaunchedEffect(region) { loadVideos(selectedCategory) }

    if (showBetaDialog) {
        AlertDialog(
            onDismissRequest = { showBetaDialog = false },
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null) },
            title = { Text("YouTubeUU v1.0.0-beta") },
            text = {
                Text("Вы тестируете бета-версию приложения. Оно может работать нестабильно, а некоторые видео — не открываться.")
            },
            confirmButton = {
                Button(onClick = { showBetaDialog = false }) {
                    Text("Понятно")
                }
            }
        )
    }

    // Если открыт плеер — показываем полноэкранный экран как в YouTube
    if (webOverlayUrl != null) {
        BackHandler { webOverlayUrl = null }
        WebBrowserScreen(
            title = webOverlayTitle ?: "YouTube",
            startUrl = webOverlayUrl!!,
            onBack = { webOverlayUrl = null }
        )
        return
    }

    if (activeVideo != null) {
        val video = activeVideo!!
        BackHandler { activeVideo = null }
        YouTubePlayerScreen(
            video = video,
            isFavorite = favorites.any { it.id == video.id },
            upNext = feedVideos.filter { it.id != video.id },
            onBack = { activeVideo = null },
            onFavorite = { toggleFavorite(video) },
            onShare = { shareVideo(context, video) },
            onCopyLink = { copyVideoLink(context, video) },
            onOpenVideo = { openVideo(it) }
        )
        return
    }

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
                            }) { Icon(Icons.Rounded.DeleteSweep, "Очистить всё") }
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
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (currentTab == 3) {
                Column(Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                webOverlayTitle = "Вход в Google"
                                webOverlayUrl = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https://m.youtube.com/"
                            }
                        ) {
                            Icon(Icons.Rounded.Person, null)
                            Spacer(Modifier.width(6.dp))
                            Text("Войти")
                        }
                        OutlinedButton(
                            onClick = {
                                webOverlayTitle = "Мои рекомендации"
                                webOverlayUrl = "https://m.youtube.com/"
                            }
                        ) {
                            Text("Рекомендации")
                        }
                        OutlinedButton(
                            onClick = {
                                CookieManager.getInstance().removeAllCookies(null)
                                CookieManager.getInstance().flush()
                                Toast.makeText(context, "Вы вышли из аккаунта", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Icon(Icons.Rounded.Logout, "Выйти")
                        }
                    }
                    SettingsTab(themeMode, region, onThemeChange) { region = it; store.putString("region", it) }
                }
            } else {
                val listToShow = when (currentTab) { 0 -> feedVideos; 1 -> favorites; else -> history }
                when {
                    currentTab == 0 && isLoading -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                    currentTab == 0 && errorText != null -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(errorText!!, color = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.height(10.dp))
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
                                showDelete = (currentTab == 2),
                                onFavoriteClick = { toggleFavorite(video) },
                                onDeleteClick = { removeFromHistory(video) },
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
fun YouTubePlayerScreen(
    video: VideoItem,
    isFavorite: Boolean,
    upNext: List<VideoItem>,
    onBack: () -> Unit,
    onFavorite: () -> Unit,
    onShare: () -> Unit,
    onCopyLink: () -> Unit,
    onOpenVideo: (VideoItem) -> Unit
) {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // Плеер 16:9 на всю ширину, как в YouTube
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(MaterialTheme.colorScheme.scrim)) {
            YouTubeWebPlayer(videoId = video.id)
            IconButton(
                onClick = onBack,
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f), CircleShape)
            ) {
                Icon(Icons.Rounded.KeyboardArrowDown, "Свернуть", tint = MaterialTheme.colorScheme.onPrimary)
            }
        }

        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Column(Modifier.padding(16.dp)) {
                    Text(video.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    val ctx = LocalContext.current
                    Text(
                        "${video.author} • ${formatViews(video.views)}  → Канал",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable {
                            val q = URLEncoder.encode(video.author, "UTF-8")
                            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://m.youtube.com/results?search_query=$q&sp=EgIQAg%253D%253D")))
                        }
                    )
                    Spacer(Modifier.height(14.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            FilledTonalButton(onClick = onFavorite) {
                                Icon(if (isFavorite) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder, null)
                                Spacer(Modifier.width(6.dp))
                                Text(if (isFavorite) "Сохранено" else "Сохранить")
                            }
                        }
                        item {
                            val scope = rememberCoroutineScope()
                            var isDownloading by remember(video.id) { mutableStateOf(false) }
                            FilledTonalButton(
                                enabled = !isDownloading,
                                onClick = {
                                    isDownloading = true
                                    scope.launch {
                                        val (url, _) = fetchDirectStreamUrl(video.id)
                                        if (url != null) {
                                            downloadVideoFile(context, video.title, url)
                                        } else {
                                            Toast.makeText(context, "Не удалось получить ссылку для скачивания", Toast.LENGTH_SHORT).show()
                                        }
                                        isDownloading = false
                                    }
                                }
                            ) {
                                Icon(Icons.Rounded.Download, null)
                                Spacer(Modifier.width(6.dp))
                                Text(if (isDownloading) "Поиск..." else "Скачать")
                            }
                        }
                        item {
                            FilledTonalButton(onClick = onShare) {
                                Icon(Icons.Rounded.Share, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Поделиться")
                            }
                        }
                        item {
                            FilledTonalButton(onClick = onCopyLink) {
                                Icon(Icons.Rounded.Link, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Ссылка")
                            }
                        }
                        item {
                            FilledTonalButton(onClick = {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://youtu.be/${video.id}"))
                                context.startActivity(intent)
                            }) {
                                Icon(Icons.Rounded.OpenInNew, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Браузер")
                            }
                        }
                    }
                }
                HorizontalDivider()
                Text("Далее", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(16.dp))
            }

            items(upNext.take(15), key = { "next_${it.id}" }) { next ->
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { onOpenVideo(next) }.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AsyncImage(
                        model = next.thumbnailUrl, contentDescription = next.title, contentScale = ContentScale.Crop,
                        modifier = Modifier.width(140.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp))
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(next.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(4.dp))
                        Text(next.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun YouTubeWebPlayer(videoId: String) {
    val watchUrl = "https://m.youtube.com/watch?v=$videoId"
    val hideUiJs = """
        (function() {
            var style = document.getElementById(ytuu-clean) || document.createElement(style);
            style.id = ytuu-clean;
            style.innerHTML = css;
            document.head.appendChild(style);
        })();
    """.trimIndent()

    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(this, true)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                settings.userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        cm.flush()
                        view?.evaluateJavascript(hideUiJs, null)
                    }
                }
                loadUrl(watchUrl)
            }
        },
        update = { webView ->
            if (webView.url != watchUrl) {
                webView.loadUrl(watchUrl)
            }
        },
        modifier = Modifier.fillMaxSize()
    )
}

private class SimpleDownloader : Downloader() {
    override fun execute(request: Request): Response {
        val conn = (URL(request.url()).openConnection() as HttpURLConnection).apply {
            requestMethod = request.httpMethod()
            connectTimeout = 10000
            readTimeout = 10000
            request.headers().forEach { (k, vals) ->
                if (vals.isNotEmpty()) setRequestProperty(k, vals.joinToString(", "))
            }
            setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
            val cookie = CookieManager.getInstance().getCookie(request.url())
                ?: CookieManager.getInstance().getCookie("https://www.youtube.com")
            if (!cookie.isNullOrEmpty()) {
                setRequestProperty("Cookie", cookie)
            }
            if (request.dataToSend() != null) {
                doOutput = true
                outputStream.use { it.write(request.dataToSend()) }
            }
        }
        val code = conn.responseCode
        val body = try {
            (if (code >= 400) conn.errorStream else conn.inputStream)?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (_: Exception) { "" }
        val headers = conn.headerFields.filterKeys { it != null }
        val msg = conn.responseMessage ?: ""
        val latestUrl = conn.url.toString()
        conn.disconnect()
        return Response(code, msg, headers, body, latestUrl)
    }
}

private var newPipeInitialized = false

private suspend fun fetchDirectStreamUrl(videoId: String): Pair<String?, String?> = withContext(Dispatchers.IO) {
    try {
        if (!newPipeInitialized) {
            NewPipe.init(SimpleDownloader(), Localization("ru", "RU"))
            newPipeInitialized = true
        }
        val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
        // Сначала пробуем HLS (отлично работает в ExoPlayer)
        if (!info.hlsUrl.isNullOrEmpty()) return@withContext info.hlsUrl to null
        // Потом обычные MP4-потоки (видео + звук)
        val best = info.videoStreams.maxByOrNull { it.height } ?: info.videoStreams.firstOrNull()
        if (best != null && !best.content.isNullOrEmpty()) return@withContext best.content to null
        // Если есть только аудио
        val audio = info.audioStreams.firstOrNull()
        if (audio != null && !audio.content.isNullOrEmpty()) return@withContext audio.content to null
    } catch (e: Exception) {
        return@withContext null to "${e.javaClass.simpleName}: ${e.message}"
    }
    null to "Поток пустой"
}

@Composable
fun SettingsTab(themeMode: String, region: String, onThemeChange: (String) -> Unit, onRegionChange: (String) -> Unit) {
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
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))
            Text("О приложении", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text("Версия приложения: 1.0.0-beta", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Автор: drujok", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun VideoCard(
    video: VideoItem, isFavorite: Boolean, showDelete: Boolean,
    onFavoriteClick: () -> Unit, onDeleteClick: () -> Unit, onClick: () -> Unit
) {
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
                if (showDelete) {
                    IconButton(onClick = onDeleteClick) { Icon(Icons.Rounded.DeleteOutline, "Удалить из истории") }
                }
            }
        }
    }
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
        connectTimeout = 9000; readTimeout = 9000
        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
    }
    try { conn.inputStream.bufferedReader().use { it.readText() } } finally { conn.disconnect() }
}

private suspend fun fetchTrending(region: String): List<VideoItem> {
    for (host in PIPED_INSTANCES) {
        try {
            val list = parsePipedList(JSONArray(httpGet("$host/trending?region=$region")))
            if (list.isNotEmpty()) return list
        } catch (_: Exception) {}
    }
    for (host in INVIDIOUS_INSTANCES) {
        try {
            val list = parseInvidiousList(JSONArray(httpGet("$host/api/v1/trending?region=$region")))
            if (list.isNotEmpty()) return list
        } catch (_: Exception) {}
    }
    return searchVideos("trending music gaming")
}

private suspend fun searchVideos(query: String): List<VideoItem> {
    val q = URLEncoder.encode(query, "UTF-8")
    for (host in PIPED_INSTANCES) {
        try {
            val items = JSONObject(httpGet("$host/search?q=$q&filter=videos")).optJSONArray("items") ?: continue
            val list = parsePipedList(items)
            if (list.isNotEmpty()) return list
        } catch (_: Exception) {}
    }
    for (host in INVIDIOUS_INSTANCES) {
        try {
            val list = parseInvidiousList(JSONArray(httpGet("$host/api/v1/search?q=$q&type=video")))
            if (list.isNotEmpty()) return list
        } catch (_: Exception) {}
    }
    // Прямой резервный парсинг YouTube HTML
    val html = httpGet("https://www.youtube.com/results?search_query=$q")
    return parseYouTubeHtml(html)
}

private fun parseYouTubeHtml(html: String): List<VideoItem> = buildList {
    val regex = Regex("\"videoId\":\"([a-zA-Z0-9_-]{11})\".*?\"title\":\\{\"runs\":\\[\\{\"text\":\"(.*?)\"")
    val seen = mutableSetOf<String>()
    for (m in regex.findAll(html)) {
        val id = m.groupValues[1]
        if (!seen.add(id)) continue
        val title = m.groupValues[2].replace("\\u0026", "&").replace("\\\"", "\"")
        add(VideoItem(id, title, "YouTube", 0L, 0, "https://i.ytimg.com/vi/$id/hqdefault.jpg"))
        if (size >= 25) break
    }
}

private fun parsePipedList(arr: JSONArray): List<VideoItem> = buildList {
    for (i in 0 until arr.length()) {
        val o = arr.getJSONObject(i)
        val id = o.optString("url").substringAfter("v=").substringBefore("&")
        if (id.isEmpty()) continue
        add(VideoItem(id, o.optString("title", "Без названия"), o.optString("uploaderName", "Автор"), o.optLong("views", 0L), o.optInt("duration", 0), o.optString("thumbnail", "https://i.ytimg.com/vi/$id/hqdefault.jpg")))
    }
}

private fun parseInvidiousList(arr: JSONArray): List<VideoItem> = buildList {
    for (i in 0 until arr.length()) {
        val o = arr.getJSONObject(i)
        val id = o.optString("videoId")
        if (id.isEmpty()) continue
        val thumb = o.optJSONArray("videoThumbnails")?.optJSONObject(0)?.optString("url") ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        add(VideoItem(id, o.optString("title", "Без названия"), o.optString("author", "Автор"), o.optLong("viewCount"), o.optInt("lengthSeconds"), thumb))
    }
}

private fun formatDuration(sec: Int): String =
    if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)
    else "%d:%02d".format(sec / 60, sec % 60)

private fun formatViews(views: Long): String = when {
    views >= 1_000_000 -> "%.1f млн".format(views / 1_000_000.0)
    views >= 1_000 -> "${views / 1_000} тыс."
    views > 0 -> "$views"
    else -> "YouTube"
}

private fun downloadVideoFile(context: Context, title: String, streamUrl: String) {
    try {
        val safeName = title.replace(Regex("[^a-zA-Z0-9а-яА-ЯёЁ _-]"), "").trim().take(50).ifEmpty { "youtubeuu_video" }
        val ext = if (streamUrl.contains(".m3u8")) "m3u8" else "mp4"
        val request = DownloadManager.Request(Uri.parse(streamUrl))
            .setTitle(title)
            .setDescription("Скачивание из YouTubeUU")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "$safeName.$ext")
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.enqueue(request)
        Toast.makeText(context, "Скачивание началось → Загрузки", Toast.LENGTH_SHORT).show()
    } catch (e: Exception) {
        Toast.makeText(context, "Ошибка скачивания: ${e.message}", Toast.LENGTH_SHORT).show()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebBrowserScreen(title: String, startUrl: String, onBack: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Rounded.ArrowBack, "Назад")
            }
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                CookieManager.getInstance().flush()
                Toast.makeText(context, "Сессия сохранена", Toast.LENGTH_SHORT).show()
                onBack()
            }) {
                Text("Готово")
            }
        }
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.userAgentString = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                    webChromeClient = WebChromeClient()
                    webViewClient = WebViewClient()
                    loadUrl(startUrl)
                }
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}
