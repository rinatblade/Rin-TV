package ru.rin.tv

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun LogScreen() {
    val ctx = LocalContext.current
    val clip = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val ver by AppLog.version.collectAsState()
    val status by ProxyManager.status.collectAsState()
    val mode by ProxyManager.modeFlow.collectAsState()
    var manual by rememberSaveable { mutableStateOf(ProxyManager.manual?.let { (if (it.type == java.net.Proxy.Type.HTTP) "http://" else "socks5://") + it.host + ":" + it.port } ?: "") }
    var tzUrl by rememberSaveable { mutableStateOf(Sources.torznabUrl) }
    var tzKey by rememberSaveable { mutableStateOf(Sources.torznabKey) }
    var searching by remember { mutableStateOf(false) }

    val lines = remember(ver) { AppLog.text(300).lines().reversed() }

    fun fullText(): String = AppLog.header(ctx) + "\n" + AppLog.text()

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item { Text("Сеть и обход блокировок", style = MaterialTheme.typography.titleLarge) }
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Сейчас: $status", style = MaterialTheme.typography.titleMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(ProxyManager.Mode.values().toList()) { m ->
                            FilterChip(
                                selected = mode == m,
                                onClick = { ProxyManager.changeMode(m) },
                                label = { Text(m.title) }
                            )
                        }
                    }
                    Text(
                        "Авто — если трекеры или раздача не открываются, приложение само подберёт рабочий прокси " +
                            "и пустит через него поиск и торрент-загрузку. Это не полноценный VPN: публичные " +
                            "прокси бесплатны и часто медленные, зато без настройки. Для стабильной скорости " +
                            "укажите свой SOCKS5/HTTP-прокси или включите системный VPN.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = {
                            if (!searching) {
                                searching = true
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) { ProxyManager.findAndActivate("запрос из журнала") }
                                    searching = false
                                    Toast.makeText(ctx, if (ok) "Прокси включён" else "Рабочий прокси не найден", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        enabled = !searching && mode != ProxyManager.Mode.OFF,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (searching) "Ищу прокси…" else "Найти и включить прокси сейчас") }
                    if (ProxyManager.active != null) {
                        TextButton(onClick = { ProxyManager.deactivate() }) { Text("Отключить прокси") }
                    }
                    OutlinedTextField(
                        value = manual,
                        onValueChange = { manual = it },
                        singleLine = true,
                        label = { Text("Свой прокси (socks5://host:port)") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                    Button(
                        onClick = {
                            val ok = ProxyManager.saveManual(manual)
                            Toast.makeText(ctx, if (ok) "Сохранено" else "Неверный формат", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Сохранить свой прокси") }
                }
            }
        }

        item { Text("Источники", style = MaterialTheme.typography.titleLarge) }
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Jackett / Prowlarr: подключите свой сервер, и поиск пойдёт ещё и по RuTracker, Kinozal, " +
                            "NNM-Club и другим русским трекерам, на которых у вас есть аккаунт.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = tzUrl,
                        onValueChange = { tzUrl = it },
                        singleLine = true,
                        label = { Text("Адрес (http://192.168.1.5:9117)") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                    OutlinedTextField(
                        value = tzKey,
                        onValueChange = { tzKey = it },
                        singleLine = true,
                        label = { Text("API-ключ") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                    Button(
                        onClick = {
                            ProxyManager.saveTorznab(tzUrl, tzKey)
                            Toast.makeText(ctx, "Сохранено", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Сохранить") }
                }
            }
        }

        item { Text("Журнал диагностики", style = MaterialTheme.typography.titleLarge) }
        item {
            Text(
                "Если что-то не работает, нажмите «Поделиться» или «Копировать» и отправьте журнал разработчику.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        clip.setText(AnnotatedString(fullText().takeLast(300_000)))
                        Toast.makeText(ctx, "Журнал скопирован", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Копировать") }
                Button(
                    onClick = {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Журнал Rin-TV")
                            putExtra(Intent.EXTRA_TEXT, fullText().takeLast(150_000))
                        }
                        ctx.startActivity(Intent.createChooser(send, "Отправить журнал"))
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Поделиться") }
                OutlinedButton(onClick = { AppLog.clear() }, modifier = Modifier.weight(1f)) { Text("Очистить") }
            }
        }
        item { Text(AppLog.header(ctx), fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
        if (lines.isEmpty() || lines == listOf("")) {
            item { Text("Журнал пока пуст.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        } else {
            items(lines.size) { i ->
                Text(lines[i], fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp)
            }
        }
    }
}
