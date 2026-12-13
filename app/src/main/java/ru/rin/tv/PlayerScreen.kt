@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package ru.rin.tv

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import java.util.Locale
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.delay

private fun qualityLabel(h: Int): String = when {
    h == 0 -> "Авто"
    h >= 2160 -> "4K (${h}p)"
    h >= 1080 -> "${h}p · Full HD"
    h >= 720 -> "${h}p · HD"
    else -> "${h}p"
}

class TrackOpt(val label: String, val group: Tracks.Group?, val index: Int, val selected: Boolean, val supported: Boolean)

private fun codecName(mime: String?, codecs: String?): String {
    val m = (mime ?: "").lowercase(Locale.ROOT)
    val c = (codecs ?: "").lowercase(Locale.ROOT)
    return when {
        "eac3-joc" in m || "ec-3" in c || "eac3" in m -> "E-AC3"
        "ac3" in m || "ac-3" in c -> "AC3"
        "truehd" in m -> "TrueHD"
        "vnd.dts.hd" in m -> "DTS-HD"
        "dts" in m -> "DTS"
        "mp4a" in c || "aac" in m -> "AAC"
        "opus" in m -> "Opus"
        "vorbis" in m -> "Vorbis"
        "flac" in m -> "FLAC"
        "mpeg" in m && "audio" in m -> "MP3"
        "alac" in m -> "ALAC"
        "raw" in m || "pcm" in m -> "PCM"
        else -> m.substringAfter('/').uppercase(Locale.ROOT)
    }
}

private fun langName(l: String?): String {
    if (l.isNullOrBlank() || l == "und") return ""
    return try {
        val n = Locale.forLanguageTag(l).getDisplayLanguage(Locale("ru"))
        if (n.isBlank() || n == l) l else n.replaceFirstChar { it.uppercase() }
    } catch (e: Exception) { l }
}

private fun buildOpts(tracks: Tracks, type: Int): List<TrackOpt> {
    val out = ArrayList<TrackOpt>()
    var n = 0
    for (g in tracks.groups) {
        if (g.type != type) continue
        for (i in 0 until g.length) {
            n++
            val f = g.getTrackFormat(i)
            val parts = ArrayList<String>()
            val lab = f.label?.takeIf { it.isNotBlank() }
            if (lab != null) parts.add(lab)
            val ln = langName(f.language)
            if (ln.isNotEmpty() && (lab == null || !lab.contains(ln, true))) parts.add(ln)
            if (type == C.TRACK_TYPE_AUDIO) {
                parts.add(codecName(f.sampleMimeType, f.codecs))
                if (f.channelCount > 0) parts.add(when (f.channelCount) { 1 -> "моно"; 2 -> "2.0"; 6 -> "5.1"; 8 -> "7.1"; else -> "${f.channelCount} кан." })
            }
            val title = if (parts.isEmpty()) "Дорожка $n" else parts.joinToString(" · ")
            out.add(TrackOpt(title, g, i, g.isTrackSelected(i), g.isTrackSupported(i)))
        }
    }
    return out
}

private fun fmtTime(ms: Long): String {
    val t = (ms / 1000).coerceAtLeast(0)
    val h = t / 3600
    val m = (t % 3600) / 60
    val sec = t % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
}

@Composable
fun PlayerScreen(list: List<Entry>, start: Int, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var idx by remember { mutableIntStateOf(start.coerceIn(0, (list.size - 1).coerceAtLeast(0))) }
    var error by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(true) }
    var showUi by remember { mutableStateOf(true) }
    var showQuality by remember { mutableStateOf(false) }
    var qualities by remember { mutableStateOf<List<Int>>(emptyList()) }
    var selectedQ by remember { mutableIntStateOf(0) }
    var curHeight by remember { mutableIntStateOf(0) }
    var errCode by remember { mutableStateOf("") }
    var posMs by remember { mutableLongStateOf(0L) }
    var durMs by remember { mutableLongStateOf(0L) }
    var bufMs by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var dragFrac by remember { mutableFloatStateOf(0f) }
    var audioOpts by remember { mutableStateOf<List<TrackOpt>>(emptyList()) }
    var textOpts by remember { mutableStateOf<List<TrackOpt>>(emptyList()) }
    var showAudio by remember { mutableStateOf(false) }
    var showPlayers by remember { mutableStateOf(false) }
    var external by remember { mutableStateOf(false) }
    var prefPlayer by remember { mutableStateOf(ExternalPlayers.preferred(ctx)) }

    val player = remember {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(Net.UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
        val rf = DefaultRenderersFactory(ctx)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
        val b = ExoPlayer.Builder(ctx, rf)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
        if (list.getOrNull(start)?.catId == "movies") {
            // Фильм из торрента: большой буфер, чтобы не останавливался при просмотре
            b.setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(40_000, 180_000, 3_000, 10_000)
                    .setTargetBufferBytes(96 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build()
            )
        }
        b.build()
    }

    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) error = false
            }

            override fun onPlayerError(e: PlaybackException) {
                errCode = e.errorCodeName
                AppLog.log(
                    "PLAYER",
                    "Ошибка воспроизведения ${e.errorCodeName}: ${e.message?.take(120)}; причина: ${e.cause?.javaClass?.simpleName} ${e.cause?.message?.take(120)}"
                )
                error = true
                buffering = false
            }

            override fun onTracksChanged(tracks: Tracks) {
                val hs = HashSet<Int>()
                for (g in tracks.groups) {
                    if (g.type != C.TRACK_TYPE_VIDEO) continue
                    for (i in 0 until g.length) {
                        val h = g.getTrackFormat(i).height
                        if (h > 0) hs.add(h)
                    }
                }
                qualities = hs.sortedDescending()
                audioOpts = buildOpts(tracks, C.TRACK_TYPE_AUDIO)
                textOpts = buildOpts(tracks, C.TRACK_TYPE_TEXT)
                if (audioOpts.isNotEmpty()) {
                    AppLog.log("PLAYER", "Аудиодорожки: " + audioOpts.joinToString("; ") {
                        it.label + (if (it.selected) " [играет]" else "") + (if (!it.supported) " [НЕ ПОДДЕРЖИВАЕТСЯ]" else "")
                    })
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                curHeight = videoSize.height
            }
        }
        player.addListener(l)
        onDispose {
            player.removeListener(l)
            player.release()
        }
    }

    val view = LocalView.current
    DisposableEffect(view) {
        val prev = view.keepScreenOn
        view.keepScreenOn = true
        val w = (ctx as? Activity)?.window
        w?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            view.keepScreenOn = prev
            w?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    DisposableEffect(Unit) {
        val window = (ctx as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { controller?.show(WindowInsetsCompat.Type.systemBars()) }
    }

    LaunchedEffect(idx) {
        if (list.isEmpty()) return@LaunchedEffect
        error = false
        buffering = true
        qualities = emptyList()
        curHeight = 0
        AppLog.log("PLAYER", "Открываю: ${list[idx].channel.name} (${list[idx].channel.url.substringAfter("://").take(60)})")
        val pf = ExternalPlayers.preferred(ctx)
        if (list[idx].catId == "movies" && pf != ExternalPlayers.BUILTIN) {
            external = ExternalPlayers.launch(ctx, pf, list[idx].channel.url, list[idx].channel.name)
            if (external) { buffering = false; return@LaunchedEffect }
        }
        external = false
        player.setMediaItem(MediaItem.fromUri(list[idx].channel.url))
        player.prepare()
        player.playWhenReady = true
    }

    LaunchedEffect(player) {
        while (true) {
            if (!dragging) {
                posMs = player.currentPosition.coerceAtLeast(0L)
                val d = player.duration
                durMs = if (d == C.TIME_UNSET || d < 0) 0L else d
                bufMs = player.bufferedPosition.coerceAtLeast(0L)
            }
            delay(400)
        }
    }

    LaunchedEffect(showUi, idx, showQuality, dragging) {
        if (showUi && !showQuality && !dragging) {
            delay(4500)
            showUi = false
        }
    }

    BackHandler(onBack = onClose)

    fun go(delta: Int) {
        if (list.isEmpty()) return
        idx = (idx + delta + list.size) % list.size
        showUi = true
    }

    fun seek(forward: Boolean) {
        showUi = true
        if (!player.isCurrentMediaItemSeekable) {
            Toast.makeText(ctx, "В прямом эфире перемотка недоступна", Toast.LENGTH_SHORT).show()
            return
        }
        if (forward) player.seekForward() else player.seekBack()
    }

    fun pickTrack(o: TrackOpt) {
        val g = o.group ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(g.type, false)
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, o.index))
            .build()
        AppLog.log("PLAYER", "Выбрана дорожка: ${o.label}")
    }

    fun textOff() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
    }

    fun choosePlayer(id: String) {
        ExternalPlayers.setPreferred(ctx, id)
        prefPlayer = id
        showPlayers = false
        val e = list.getOrNull(idx) ?: return
        if (id == ExternalPlayers.BUILTIN) {
            if (external) {
                external = false
                player.setMediaItem(MediaItem.fromUri(e.channel.url))
                player.prepare()
                player.playWhenReady = true
            }
        } else {
            player.pause()
            external = ExternalPlayers.launch(ctx, id, e.channel.url, e.channel.name)
            if (!external) {
                ExternalPlayers.setPreferred(ctx, ExternalPlayers.BUILTIN)
                prefPlayer = ExternalPlayers.BUILTIN
                player.play()
            }
        }
    }

    fun setQuality(h: Int) {
        selectedQ = h
        val b = player.trackSelectionParameters.buildUpon()
        if (h == 0) {
            b.clearVideoSizeConstraints().setForceHighestSupportedBitrate(false)
        } else {
            b.setMaxVideoSize(Int.MAX_VALUE, h).setForceHighestSupportedBitrate(true)
        }
        player.trackSelectionParameters = b.build()
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { c ->
                PlayerView(c).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    this.player = player
                }
            }
        )

        Box(
            Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { showUi = !showUi }
        )

        if (external) {
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Фильм открыт в плеере: ${ExternalPlayers.nameOf(prefPlayer)}", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Text(
                    "Загрузка идёт, пока этот экран открыт. Когда закончите смотреть, вернитесь сюда и нажмите «Назад».",
                    color = Color(0xB3FFFFFF), style = MaterialTheme.typography.bodySmall
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { choosePlayer(prefPlayer) }) { Text("Открыть снова") }
                    Button(onClick = { choosePlayer(ExternalPlayers.BUILTIN) }) { Text("Во встроенном") }
                }
            }
        }

        if (buffering && !error && !external) {
            CircularProgressIndicator(Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.primary)
        }

        if (error && !external) {
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val movie = list.getOrNull(idx)?.catId == "movies"
                Text(
                    if (movie) "Не удалось воспроизвести файл" else "Канал не отвечает",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium
                )
                if (movie) {
                    Text(
                        "Возможно, формат или звук (DTS/AC3, HEVC) не поддерживается устройством. Попробуйте раздачу в .mp4 / H.264.",
                        color = Color(0xB3FFFFFF),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (errCode.isNotEmpty()) {
                    Text(errCode, color = Color(0x80FFFFFF), style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = {
                        error = false
                        player.prepare()
                        player.playWhenReady = true
                    }) { Text("Повторить") }
                    Button(onClick = { go(1) }) { Text("Следующий канал") }
                }
            }
        }

        if (showUi && list.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0x99000000))
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onClose) { Text("← Назад", color = Color.White) }
                Column(Modifier.weight(1f)) {
                    Text(
                        list[idx].channel.name,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1
                    )
                    Text(
                        Categories.byId(list[idx].catId).title +
                            (if (curHeight > 0) " · сейчас ${curHeight}p" else ""),
                        color = Color(0xB3FFFFFF),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                TextButton(onClick = { showAudio = true; showUi = true }) { Text("🎧 Озвучка", color = Color.White) }
                TextButton(onClick = { showPlayers = true; showUi = true }) { Text("▶ Плеер", color = Color.White) }
            }
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color(0x99000000))
                    .navigationBarsPadding()
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (durMs > 0 && player.isCurrentMediaItemSeekable) {
                    val frac = if (dragging) dragFrac else (posMs.toFloat() / durMs).coerceIn(0f, 1f)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(fmtTime(if (dragging) (dragFrac * durMs).toLong() else posMs), color = Color.White, style = MaterialTheme.typography.labelMedium)
                        Slider(
                            value = frac,
                            onValueChange = { dragging = true; dragFrac = it; showUi = true },
                            onValueChangeFinished = {
                                player.seekTo((dragFrac * durMs).toLong())
                                posMs = (dragFrac * durMs).toLong()
                                dragging = false
                            },
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                        )
                        Text(fmtTime(durMs), color = Color.White, style = MaterialTheme.typography.labelMedium)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    FilledTonalButton(onClick = { seek(false) }) { Text("⏪ 10 с") }
                    FilledTonalButton(onClick = { showQuality = true; showUi = true }) {
                        Text("⚙ " + qualityLabel(selectedQ).substringBefore(" ·"))
                    }
                    FilledTonalButton(onClick = { seek(true) }) { Text("10 с ⏩") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    FilledTonalButton(onClick = { go(-1) }) { Text("⏮  Предыдущий") }
                    FilledTonalButton(onClick = { go(1) }) { Text("Следующий  ⏭") }
                }
            }
        }
    }

    if (showQuality) {
        AlertDialog(
            onDismissRequest = { showQuality = false },
            confirmButton = { TextButton(onClick = { showQuality = false }) { Text("Закрыть") } },
            title = { Text("Качество изображения") },
            text = {
                Column {
                    (listOf(0) + qualities).forEach { h ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { setQuality(h); showQuality = false }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = selectedQ == h, onClick = null)
                            Spacer(Modifier.width(10.dp))
                            Text(qualityLabel(h))
                        }
                    }
                    if (qualities.isEmpty()) {
                        Text(
                            "У этого канала один вариант качества или список ещё загружается.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        )
    }

    if (showAudio) {
        AlertDialog(
            onDismissRequest = { showAudio = false },
            confirmButton = { TextButton(onClick = { showAudio = false }) { Text("Закрыть") } },
            title = { Text("Озвучка и субтитры") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Звук (озвучка)", style = MaterialTheme.typography.titleSmall)
                    if (audioOpts.isEmpty()) {
                        Text(
                            "Дорожки ещё не загружены или в файле одна.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    audioOpts.forEach { o ->
                        Row(
                            Modifier.fillMaxWidth().clickable { pickTrack(o); showAudio = false }.padding(vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = o.selected, onClick = null)
                            Spacer(Modifier.width(10.dp))
                            Text(o.label + if (!o.supported) "  ⚠ не поддерживается" else "")
                        }
                    }
                    if (textOpts.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text("Субтитры", style = MaterialTheme.typography.titleSmall)
                        Row(
                            Modifier.fillMaxWidth().clickable { textOff(); showAudio = false }.padding(vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = textOpts.none { it.selected }, onClick = null)
                            Spacer(Modifier.width(10.dp))
                            Text("Выключены")
                        }
                        textOpts.forEach { o ->
                            Row(
                                Modifier.fillMaxWidth().clickable { pickTrack(o); showAudio = false }.padding(vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(selected = o.selected, onClick = null)
                                Spacer(Modifier.width(10.dp))
                                Text(o.label)
                            }
                        }
                    }
                }
            }
        )
    }

    if (showPlayers) {
        AlertDialog(
            onDismissRequest = { showPlayers = false },
            confirmButton = { TextButton(onClick = { showPlayers = false }) { Text("Закрыть") } },
            title = { Text("Чем воспроизводить") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val rows = buildList {
                        add(Triple(ExternalPlayers.BUILTIN, "Встроенный Rin-TV", true))
                        ExternalPlayers.known.forEach { add(Triple(it.id, it.title, ExternalPlayers.installed(ctx, it))) }
                        add(Triple(ExternalPlayers.CHOOSER, "Другой — выбрать из списка Android…", true))
                    }
                    rows.forEach { (id, name, ok) ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                if (ok) choosePlayer(id) else Toast.makeText(ctx, "$name не установлен", Toast.LENGTH_SHORT).show()
                            }.padding(vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = prefPlayer == id, onClick = null)
                            Spacer(Modifier.width(10.dp))
                            Text(
                                name + if (!ok) "  (не установлен)" else "",
                                color = if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Text(
                        "Выбор запоминается и применяется к фильмам из торрентов. Внешний плеер получает поток прямо из приложения.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )
    }
}
