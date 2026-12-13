package ru.rin.tv

import android.graphics.Color as AColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ProxyManager.init(applicationContext)
        AppLog.log("APP", "Запуск. Сеть: ${AppLog.networkInfo(this)}")
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AColor.TRANSPARENT)
        )
        setContent {
            val themeIdx by vm.themeIdx.collectAsState()
            val fontIdx by vm.fontIdx.collectAsState()
            val ctx = LocalContext.current
            val family = remember(fontIdx) { FontCache.get(ctx, RinFonts[fontIdx]) }
            RinApp(RinThemes[themeIdx], family) { Root(vm) }
        }
    }
}

private class PlayRequest(val list: List<Entry>, val index: Int)

@Composable
private fun Root(vm: MainViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var play by remember { mutableStateOf<PlayRequest?>(null) }
    var stream by remember { mutableStateOf<TorrentResult?>(null) }
    val playlists by vm.playlists.collectAsState()
    val entries = remember(playlists) { buildEntries(playlists) }
    val watchList = rememberLazyListState()

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Rin-TV",
                    fontSize = 28.sp,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.headlineMedium
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "${entries.size} каналов",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            Box(Modifier.weight(1f)) {
                when (tab) {
                    0 -> WatchScreen(entries, watchList, onGoSearch = { tab = 1 }) { list, i ->
                        play = PlayRequest(list, i)
                    }
                    1 -> SearchScreen(vm)
                    2 -> MoviesScreen(vm) { stream = it }
                    3 -> PlaylistsScreen(vm)
                    4 -> StyleScreen(vm)
                    else -> LogScreen()
                }
            }

            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
                Row(
                    Modifier.fillMaxWidth().navigationBarsPadding().padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val items = listOf("📺" to "Смотреть", "🔍" to "Поиск", "🎬" to "Фильмы", "📋" to "Плейлисты", "🎨" to "Стиль", "🛠" to "Журнал")
                    items.forEachIndexed { i, (icon, label) ->
                        val sel = tab == i
                        var fs by remember(label) { mutableStateOf(11f) }
                        Column(
                            Modifier
                                .weight(1f)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) { tab = i }
                                .padding(horizontal = 1.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (sel) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.Transparent)
                                    .padding(horizontal = 14.dp, vertical = 2.dp)
                            ) { Text(icon, fontSize = 20.sp) }
                            Text(
                                label,
                                fontSize = fs.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Clip,
                                color = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                                onTextLayout = { r -> if (r.hasVisualOverflow && fs > 7f) fs -= 0.5f }
                            )
                        }
                    }
                }
            }
        }

        play?.let { req ->
            PlayerScreen(req.list, req.index) { play = null }
        }
        stream?.let { r ->
            TorrentStreamHost(r) { stream = null }
        }
    }
}
