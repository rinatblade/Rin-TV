package ru.rin.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ---------------------------------------------------------------- Фильмы

@Composable
fun MoviesScreen(vm: MainViewModel, onWatch: (TorrentResult) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var qf by rememberSaveable { mutableStateOf("all") }
    val state by vm.movies.collectAsState()
    val net by ProxyManager.status.collectAsState()
    val sites by ProxyManager.customSites.collectAsState()
    var showSites by rememberSaveable { mutableStateOf(false) }
    var newSite by rememberSaveable { mutableStateOf("") }
    val ctx = LocalContext.current

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                label = { Text("Название фильма") },
                placeholder = { Text("например: Интерстеллар") },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { vm.searchMovies(query) })
            )
        }
        item {
            Button(
                onClick = { vm.searchMovies(query) },
                enabled = query.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) { Text("Искать на торрент-трекерах") }
        }

        item {
            TextButton(onClick = { showSites = !showSites }) {
                Text((if (showSites) "▾" else "▸") + " Свои торрент-трекеры (${sites.size})")
            }
        }
        if (showSites) {
            item {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Введите адрес сайта трекера (например rutor.info) или шаблон поиска с {q}, " +
                                "например https://site.org/search?q={q}. Поиск по такому сайту будет идти вместе с остальными. " +
                                "Нужны сайты, где в результатах видны magnet-ссылки; закрытым трекерам лучше подойдёт Jackett во вкладке «Журнал».",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = newSite,
                            onValueChange = { newSite = it },
                            singleLine = true,
                            label = { Text("Адрес трекера или шаблон с {q}") },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        )
                        Button(
                            onClick = {
                                if (ProxyManager.addCustomSite(newSite)) {
                                    newSite = ""
                                } else {
                                    android.widget.Toast.makeText(ctx, "Неверный адрес", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Добавить") }
                        sites.forEach { site ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(site, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                TextButton(onClick = { ProxyManager.removeCustomSite(site) }) {
                                    Text("Удалить", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }

        when (val s = state) {
            is MovieState.Idle -> item {
                Text(
                    "Введите название фильма, и приложение найдёт раздачи на нескольких трекерах " +
                        "(YTS, The Pirate Bay, Rutor, BTDigg, Nyaa, а также Jackett/Prowlarr, если подключён). Выберите нужный формат: фильм будет " +
                        "загружаться потоком, а смотреть его можно сразу, без полного скачивания. " +
                        "Лучше брать раздачи с большим числом сидов 👤 — так буферизация быстрее.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            is MovieState.Loading -> item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(s.message)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            is MovieState.Failed -> item { Text(s.message, color = MaterialTheme.colorScheme.error) }
            is MovieState.Done -> {
                item {
                    Text(
                        "Сеть: " + net + "\n" + s.outcome.sites.joinToString("  ·  ") {
                            "${it.site}: " + (it.count?.toString() ?: "недоступен")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                item {
                    val opts = listOf("all" to "Все", "2160" to "4K", "1080" to "1080p", "720" to "720p", "low" to "480p и ниже")
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(opts) { (k, label) ->
                            FilterChip(selected = qf == k, onClick = { qf = k }, label = { Text(label) })
                        }
                    }
                }
                val list = s.outcome.results.filter {
                    when (qf) {
                        "2160" -> it.quality >= 2160
                        "1080" -> it.quality in 1080..2159
                        "720" -> it.quality in 720..1079
                        "low" -> it.quality < 720
                        else -> true
                    }
                }
                if (list.isEmpty()) {
                    item {
                        Text(
                            if (s.outcome.results.isEmpty()) "Раздач с сидами не найдено. Попробуйте другое название (оригинальное или русское)."
                            else "В этом качестве раздач нет — выберите другой фильтр.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    item { Text("Найдено раздач: ${list.size}", style = MaterialTheme.typography.titleMedium) }
                    items(list, key = { it.hash }) { t -> TorrentRow(t) { onWatch(t) } }
                }
            }
        }
    }
}

@Composable
private fun TorrentRow(t: TorrentResult, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                t.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (t.quality > 0) {
                    Text(
                        "${t.quality}p",
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
                Text("💾 ${t.sizeText.ifBlank { "?" }}", style = MaterialTheme.typography.bodySmall)
                Text("👤 ${if (t.seeders < 0) "?" else t.seeders.toString()}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Text("🌐 ${t.site}", style = MaterialTheme.typography.bodySmall)
            }
            if (t.tags.isNotEmpty()) {
                Text(
                    t.tags.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text("▶ Смотреть онлайн", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
        }
    }
}

// ---------------------------------------------------------------- Потоковый просмотр

@Composable
fun TorrentStreamHost(r: TorrentResult, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val streamer = remember(r.hash) { TorrentStreamer(ctx.applicationContext, r) }
    DisposableEffect(streamer) {
        streamer.start()
        onDispose { streamer.close() }
    }
    val st by streamer.state.collectAsState()
    val url = st.url

    if (url != null) {
        val entry = remember(url) { Entry(Channel(r.title, url, null, null, r.quality), "movies", "Торрент") }
        PlayerScreen(listOf(entry), 0, onClose)
    } else {
        BackHandler(onBack = onClose)
        Box(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding().padding(24.dp)) {
            Column(
                Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    r.title,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                if (st.error != null) {
                    Text(st.error!!, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                } else {
                    if (st.progress > 0f) {
                        LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    Text(st.message, color = Color(0xCCFFFFFF), textAlign = TextAlign.Center)
                    Text(
                        "Фильм загружается потоком во временную папку и удалится после просмотра.",
                        color = Color(0x99FFFFFF),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )
                }
                OutlinedButton(onClick = onClose) { Text(if (st.error != null) "Закрыть" else "Отмена") }
            }
        }
    }
}
