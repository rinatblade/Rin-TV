package ru.rin.tv

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

// ---------------------------------------------------------------- Смотреть

@Composable
fun WatchScreen(
    entries: List<Entry>,
    listState: LazyListState,
    onGoSearch: () -> Unit,
    onPlay: (List<Entry>, Int) -> Unit
) {
    var cat by rememberSaveable { mutableStateOf("all") }
    var query by rememberSaveable { mutableStateOf("") }

    if (entries.isEmpty()) {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("📺", fontSize = 56.sp)
            Spacer(Modifier.height(12.dp))
            Text("Пока нет каналов", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(8.dp))
            Text(
                "Откройте вкладку «Поиск», введите например «российские каналы» или «фильмы ужасов» " +
                    "и установите найденный плейлист — каналы появятся здесь сами.",
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onGoSearch) { Text("Найти плейлист") }
        }
        return
    }

    val counts = remember(entries) { entries.groupingBy { it.catId }.eachCount() }
    val cats = remember(counts) { Categories.all.filter { (counts[it.id] ?: 0) > 0 } }
    if (cat != "all" && (counts[cat] ?: 0) == 0) cat = "all"

    val filtered = remember(entries, cat, query) {
        val q = query.trim().lowercase()
        entries.filter { (cat == "all" || it.catId == cat) && (q.isEmpty() || it.channel.name.lowercase().contains(q)) }
    }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            placeholder = { Text("Поиск по каналам") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            shape = RoundedCornerShape(14.dp)
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                FilterChip(
                    selected = cat == "all",
                    onClick = { cat = "all" },
                    label = { Text("Все (${entries.size})") }
                )
            }
            items(cats) { c ->
                FilterChip(
                    selected = cat == c.id,
                    onClick = { cat = c.id },
                    label = { Text("${c.title} (${counts[c.id]})") }
                )
            }
        }
        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Ничего не найдено", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(filtered, key = { _, e -> e.channel.url }) { i, e ->
                    ChannelRow(e) { onPlay(filtered, i) }
                }
            }
        }
    }
}

@Composable
private fun ChannelRow(e: Entry, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(48.dp).clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center
            ) {
                if (e.channel.logo != null) {
                    AsyncImage(
                        model = e.channel.logo,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().padding(4.dp)
                    )
                } else {
                    Text(
                        e.channel.name.take(1).uppercase(),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleLarge
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    e.channel.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    Categories.byId(e.catId).title +
                        (if (e.channel.quality >= 720) " · ${e.channel.quality}p" else ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text("▶", color = MaterialTheme.colorScheme.primary, fontSize = 20.sp)
        }
    }
}

// ---------------------------------------------------------------- Поиск

private val suggestions = listOf(
    "Российские каналы", "Фильмы ужасов", "Мультфильмы", "Боевики",
    "Новости", "Спорт", "Сериалы", "Детям", "Музыка", "Казахстан"
)

@Composable
fun SearchScreen(vm: MainViewModel) {
    var query by rememberSaveable { mutableStateOf("") }
    val state by vm.search.collectAsState()
    val playlists by vm.playlists.collectAsState()

    fun run(q: String) {
        query = q
        vm.startSearch(q)
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                label = { Text("Что хотите смотреть?") },
                placeholder = { Text("например: российские каналы") },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { run(query) })
            )
        }
        item {
            Button(
                onClick = { run(query) },
                enabled = query.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) { Text("Найти плейлисты") }
        }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(suggestions) { s ->
                    SuggestionChip(onClick = { run(s) }, label = { Text(s) })
                }
            }
        }

        when (val s = state) {
            is SearchState.Idle -> item {
                Text(
                    "Приложение ищет плейлисты на множестве сайтов и в GitHub, проверяет, что каналы реально открываются, " +
                        "отдаёт приоритет качеству 1080p и показывает не меньше 5 вариантов. " +
                        "Выберите нужный — он сразу установится, а каналы разложатся по категориям.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            is SearchState.Loading -> item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(s.message)
                    LinearProgressIndicator(progress = { s.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Text(
                        "Проверяю, что каналы реально открываются…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            is SearchState.Failed -> item {
                Text(s.message, color = MaterialTheme.colorScheme.error)
            }
            is SearchState.Done -> {
                item {
                    Text("Найдено вариантов: ${s.results.size}", style = MaterialTheme.typography.titleMedium)
                }
                items(s.results) { f ->
                    val installed = playlists.any { it.meta.title == f.title && it.meta.source == f.source }
                    ResultCard(f, installed) { vm.install(f) }
                }
            }
        }
    }
}

@Composable
private fun ResultCard(f: Found, installed: Boolean, onInstall: () -> Unit) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(f.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "${f.channels.size} каналов · источник: ${f.source}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "Работает ${f.alive} из ${f.tested} проверенных (${f.percent}%)",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
            if (f.hd > 0) {
                Text(
                    "В качестве 1080p и выше: ${f.hd} каналов",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Spacer(Modifier.height(4.dp))
            if (installed) {
                OutlinedButton(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
                    Text("✓ Установлен")
                }
            } else {
                Button(onClick = onInstall, modifier = Modifier.fillMaxWidth()) { Text("Установить") }
            }
        }
    }
}

// ---------------------------------------------------------------- Плейлисты

@Composable
fun PlaylistsScreen(vm: MainViewModel) {
    val playlists by vm.playlists.collectAsState()
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text(
                "Все установленные плейлисты работают одновременно: каналы объединяются и сами раскладываются по категориям.",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (playlists.isEmpty()) {
            item { Text("Установленных плейлистов пока нет.", style = MaterialTheme.typography.titleMedium) }
        }
        items(playlists, key = { it.meta.id }) { pl ->
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(pl.meta.title, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${pl.meta.count} каналов · ${pl.meta.source}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { vm.remove(pl.meta.id) }) {
                        Text("Удалить", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Стиль

@Composable
fun StyleScreen(vm: MainViewModel) {
    val themeIdx by vm.themeIdx.collectAsState()
    val fontIdx by vm.fontIdx.collectAsState()
    val ctx = LocalContext.current

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item { Text("Тема оформления", style = MaterialTheme.typography.titleLarge) }
        items(RinThemes.indices.toList().chunked(3)) { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { i ->
                    ThemeSwatch(RinThemes[i], i == themeIdx, Modifier.weight(1f)) { vm.setTheme(i) }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
        item { Text("Шрифт", style = MaterialTheme.typography.titleLarge) }
        items(RinFonts.indices.toList()) { i ->
            val f = RinFonts[i]
            val family = remember(i) { FontCache.get(ctx, f) }
            val sel = i == fontIdx
            Card(
                onClick = { vm.setFont(i) },
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(
                    if (sel) 2.dp else 1.dp,
                    if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                )
            ) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.title, fontFamily = family, fontSize = 20.sp)
                        Text(
                            "Смотреть ТВ — Фильмы, Новости 0123",
                            fontFamily = family,
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (sel) Text("✓", color = MaterialTheme.colorScheme.primary, fontSize = 22.sp)
                }
            }
        }
    }
}

@Composable
private fun ThemeSwatch(t: RinTheme, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier
            .height(84.dp)
            .clip(shape)
            .background(Brush.verticalGradient(listOf(t.cBg1, t.cBg2)))
            .texture(t.texture, t.cText.copy(alpha = 0.08f))
            .border(if (selected) 2.dp else 1.dp, if (selected) t.cAccent else t.cText.copy(alpha = 0.15f), shape)
            .clickable(onClick = onClick)
            .padding(10.dp)
    ) {
        Box(Modifier.size(14.dp).clip(RoundedCornerShape(7.dp)).background(t.cAccent))
        Text(
            t.name,
            color = t.cText,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.BottomStart)
        )
        if (selected) {
            Text("✓", color = t.cAccent, modifier = Modifier.align(Alignment.TopEnd))
        }
    }
}
