package ru.rin.tv

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.FileErrorAlert
import org.libtorrent4j.alerts.ListenFailedAlert
import org.libtorrent4j.alerts.ListenSucceededAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale

class StreamState(
    val message: String,
    val progress: Float,
    val url: String?,
    val error: String? = null
)

/**
 * Потоковый просмотр торрента: файл качается последовательно во временную папку кэша,
 * а плееру отдаётся через локальный HTTP-сервер с поддержкой перемотки (Range).
 * После закрытия все временные файлы удаляются.
 */
class TorrentStreamer(private val ctx: Context, private val r: TorrentResult) {
    val state = MutableStateFlow(StreamState("Запуск…", 0f, null))

    @Volatile private var closed = false
    @Volatile private var alertHandle: TorrentHandle? = null
    @Volatile private var lastProblem: String? = null
    @Volatile private var listening = false
    @Volatile private var localMode = false
    private var localSocks: LocalSocks? = null
    private val sha: Sha1Hash by lazy { Sha1Hash.parseHex(r.hash) }
    private var session: SessionManager? = null
    private var server: StreamServer? = null
    private var worker: Thread? = null
    private val dir = File(ctx.cacheDir, "stream")
    private val alertCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val proxyListener: (ProxyInfo?) -> Unit = { p ->
        val s = session
        if (localMode) {
            AppLog.log("TORRENT", "Работаю через локальный SOCKS — внешний прокси к торренту не применяю")
        } else if (s != null) {
            try {
                val sp = SettingsPack()
                fillProxy(sp, p)
                s.applySettings(sp)
                AppLog.log("TORRENT", "Прокси применён к торрент-движку: ${p?.label ?: "выключен"}")
                try { s.find(sha)?.forceReannounce() } catch (e: Throwable) { AppLog.log("TORRENT", "forceReannounce: ${e.message}") }
            } catch (e: Throwable) {
                AppLog.log("TORRENT", "Не удалось применить прокси: ${e.javaClass.simpleName} ${e.message}")
            }
        }
    }

    private fun tuneInt(sp: SettingsPack, name: String, v: Int) {
        try {
            val e = settings_pack.int_types::class.java.getField(name).get(null) as settings_pack.int_types
            sp.setInteger(e.swigValue(), v)
        } catch (e: Throwable) { AppLog.log("TORRENT", "настройка $name недоступна") }
    }

    private fun tuneBool(sp: SettingsPack, name: String, v: Boolean) {
        try {
            val e = settings_pack.bool_types::class.java.getField(name).get(null) as settings_pack.bool_types
            sp.setBoolean(e.swigValue(), v)
        } catch (e: Throwable) { AppLog.log("TORRENT", "настройка $name недоступна") }
    }

    private fun fillProxy(sp: SettingsPack, p: ProxyInfo?) {
        if (p != null && p.type == java.net.Proxy.Type.SOCKS) {
            sp.setInteger(settings_pack.int_types.proxy_type.swigValue(), settings_pack.proxy_type_t.socks5.swigValue())
            sp.setString(settings_pack.string_types.proxy_hostname.swigValue(), p.host)
            sp.setInteger(settings_pack.int_types.proxy_port.swigValue(), p.port)
            sp.setBoolean(settings_pack.bool_types.proxy_peer_connections.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.proxy_tracker_connections.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.proxy_hostnames.swigValue(), true)
        } else {
            sp.setInteger(settings_pack.int_types.proxy_type.swigValue(), settings_pack.proxy_type_t.none.swigValue())
        }
    }

    fun start() {
        worker = Thread {
            try {
                run()
            } catch (e: InterruptedException) {
                // закрыто пользователем
            } catch (e: Throwable) {
                AppLog.log("TORRENT", "СБОЙ: ${e.javaClass.simpleName}: ${e.message}")
                if (!closed) state.value = StreamState("", 0f, null, "Ошибка: ${e.message ?: e.javaClass.simpleName}. Подробности во вкладке «Журнал».")
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun fail(msg: String) {
        AppLog.log("TORRENT", "ОШИБКА: $msg")
        state.value = StreamState("", 0f, null, msg + " Подробности во вкладке «Журнал».")
    }

    private fun run() {
        AppLog.log("TORRENT", "Старт: «${r.title}» [${r.site}] хэш=${r.hash} сиды=${r.seeders}")
        AppLog.log("TORRENT", "Сеть: ${AppLog.networkInfo(ctx)}; обход: ${ProxyManager.status.value}")
        dir.deleteRecursively()
        dir.mkdirs()

        val sp = SettingsPack()
        sp.setString(
            settings_pack.string_types.dht_bootstrap_nodes.swigValue(),
            "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.libtorrent.org:25401"
        )
        sp.setInteger(settings_pack.int_types.connections_limit.swigValue(), 800)
        sp.setInteger(settings_pack.int_types.active_downloads.swigValue(), 4)
        // Ускорение набора пиров и загрузки (имена проверяются на лету, чтобы не падать на разных версиях)
        tuneInt(sp, "connection_speed", 300)
        tuneInt(sp, "torrent_connect_boost", 100)
        tuneInt(sp, "max_peerlist_size", 6000)
        tuneInt(sp, "peer_connect_timeout", 6)
        tuneInt(sp, "request_timeout", 8)
        tuneInt(sp, "min_reconnect_time", 3)
        tuneInt(sp, "max_out_request_queue", 800)
        tuneInt(sp, "whole_pieces_threshold", 5)
        tuneBool(sp, "announce_to_all_trackers", true)
        tuneBool(sp, "announce_to_all_tiers", true)
        // error | storage | tracker | status | dht
        sp.setInteger(settings_pack.int_types.alert_mask.swigValue(), 0x459)
        sp.setString(settings_pack.string_types.listen_interfaces.swigValue(), "0.0.0.0:6881")
        fillProxy(sp, if (ProxyManager.mode == ProxyManager.Mode.ALWAYS) ProxyManager.active else null)

        val s = SessionManager()
        s.addListener(object : AlertListener {
            override fun types(): IntArray? = null
            override fun alert(a: Alert<*>) {
                try {
                    val name = a.javaClass.simpleName
                    when (a) {
                        is ListenSucceededAlert -> listening = true
                        is TorrentErrorAlert, is FileErrorAlert, is ListenFailedAlert -> lastProblem = a.message()
                        else -> {}
                    }
                    val n = (alertCounts[name] ?: 0) + 1
                    alertCounts[name] = n
                    if (n <= 12 || n % 100 == 0) AppLog.log("LT", "$name#$n: ${a.message().take(160)}")
                } catch (e: Exception) {
                    // не мешаем работе сессии
                }
            }
        })
        s.start(SessionParams(sp))
        session = s
        ProxyManager.listeners.add(proxyListener)
        state.value = StreamState("Подключаюсь к раздаче…", 0f, null)

        // На некоторых Android движок не может перечислить сетевые интерфейсы («enum_if: Permission denied»)
        // и не открывает порт. Сначала даём ему шанс, потом пробуем явный интерфейс, потом локальный SOCKS.
        var waited = 0
        var step = 0
        while (!closed && !listening && step < 3) {
            Thread.sleep(250)
            waited += 250
            if (listening) break
            if (waited >= 1500) {
                waited = 0
                step++
                if (step == 1) {
                    val spl = SettingsPack()
                    spl.setString(settings_pack.string_types.listen_interfaces.swigValue(), "0.0.0.0:6881")
                    s.applySettings(spl)
                    AppLog.log("TORRENT", "Порт не открылся, пробую listen_interfaces=0.0.0.0:6881")
                } else if (step == 2) {
                    try {
                        val ls = LocalSocks()
                        ls.start()
                        localSocks = ls
                        localMode = true
                        val spp = SettingsPack()
                        fillProxy(spp, ProxyInfo(java.net.Proxy.Type.SOCKS, "127.0.0.1", ls.port))
                        s.applySettings(spp)
                        AppLog.log("TORRENT", "Порт всё ещё закрыт — включаю локальный SOCKS5 127.0.0.1:${ls.port} (TCP+UDP)")
                    } catch (e: Throwable) {
                        AppLog.log("TORRENT", "Локальный SOCKS не запустился: ${e.javaClass.simpleName} ${e.message}")
                    }
                }
            }
        }
        if (!listening && localMode) {
            var w = 0
            while (!closed && !listening && w < 3000) { Thread.sleep(250); w += 250 }
        }
        AppLog.log(
            "TORRENT",
            if (listening) "Порт для входящих соединений открыт" + (if (localMode) " (через локальный SOCKS)" else "")
            else "Порт так и не открылся — работаю только на исходящих"
        )

        s.download(r.magnet(), dir, TorrentFlags.SEQUENTIAL_DOWNLOAD)
        AppLog.log("TORRENT", "Магнет добавлен, жду handle")

        var h: TorrentHandle? = null
        val t0 = System.currentTimeMillis()
        while (!closed && h == null) {
            h = try { s.find(sha) } catch (e: Exception) { null }
            if (h != null && !h.isValid) h = null
            if (h == null) {
                if (System.currentTimeMillis() - t0 > 30_000) {
                    return fail("Не удалось добавить раздачу. ${lastProblem ?: ""}")
                }
                Thread.sleep(300)
            }
        }
        if (closed || h == null) return
        AppLog.log("TORRENT", "Handle получен за ${System.currentTimeMillis() - t0} мс")

        // Метаданные
        var ti: TorrentInfo? = null
        val t1 = System.currentTimeMillis()
        var proxyTried = ProxyManager.mode == ProxyManager.Mode.ALWAYS && ProxyManager.active != null
        var lastLog = 0L
        while (!closed && ti == null) {
            val hh = try { s.find(sha) } catch (e: Exception) { null }
            if (hh == null || !hh.isValid) {
                AppLog.log("TORRENT", "Раздача пропала из сессии")
                return fail("Раздача была удалена движком. ${lastProblem ?: ""}")
            }
            h = hh
            val cand = try {
                hh.torrentFile()
            } catch (e: Exception) {
                null
            }
            if (cand != null && try { cand.isValid && cand.numFiles() > 0 } catch (e: Exception) { false }) {
                ti = cand
            } else {
                val st = try { h.status() } catch (e: Exception) { AppLog.log("TORRENT", "status(): ${e.message}"); null }
                val peers = st?.numPeers() ?: 0
                val seeds = st?.numSeeds() ?: 0
                val sec = (System.currentTimeMillis() - t1) / 1000
                if (System.currentTimeMillis() - lastLog > 5000) {
                    lastLog = System.currentTimeMillis()
                    AppLog.log("TORRENT", "Метаданные: ${sec} с, пиров=$peers, сидов=$seeds")
                }
                // Нет пиров — включаем обход блокировок автоматически
                if (!proxyTried && !localMode && sec >= 40 && peers == 0 && ProxyManager.mode == ProxyManager.Mode.AUTO) {
                    proxyTried = true
                    state.value = StreamState("Нет пиров — включаю обход блокировок…", 0f, null)
                    AppLog.log("TORRENT", "Нет пиров за ${sec} с — включаю обход блокировок")
                    if (ProxyManager.active != null) proxyListener(ProxyManager.active) else ProxyManager.findAndActivate("нет пиров у торрента")
                }
                if (sec > 180) {
                    return fail(
                        "Не удалось получить данные раздачи за 3 минуты (пиров: $peers). " +
                            "Возможно, трекеры и DHT блокируются провайдером. ${lastProblem ?: ""}"
                    )
                }
                state.value = StreamState(
                    "Получаю данные раздачи… пиров: $peers, сидов: $seeds · $sec с" +
                        (lastProblem?.let { "\n$it" } ?: ""),
                    0f, null
                )
                Thread.sleep(500)
            }
        }
        if (closed || ti == null) return
        val hnd: TorrentHandle = h ?: return
        AppLog.log("TORRENT", "Метаданные получены: файлов ${ti.numFiles()}, размер куска ${ti.pieceLength()}")

        // Выбор видеофайла
        val fs = ti.files()
        val videoExt = listOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "wmv")
        var idx = -1
        var best = -1L
        for (i in 0 until fs.numFiles()) {
            val path = fs.filePath(i).lowercase(Locale.ROOT)
            val ext = path.substringAfterLast('.', "")
            if (ext in videoExt && fs.fileSize(i) > best) {
                best = fs.fileSize(i)
                idx = i
            }
        }
        if (idx < 0) return fail("В этой раздаче нет видеофайла")
        AppLog.log("TORRENT", "Файл: ${fs.filePath(idx)} (${best / 1048576} МБ)")

        val n = fs.numFiles()
        val wanted = Priority.values().filter { it != Priority.IGNORE && it.name != "UNKNOWN" }
            .maxByOrNull { it.ordinal } ?: Priority.IGNORE
        val prios = Array(n) { if (it == idx) wanted else Priority.IGNORE }
        hnd.prioritizeFiles(prios)

        val pl = ti.pieceLength()
        val off = fs.fileOffset(idx)
        val size = fs.fileSize(idx)
        val first = (off / pl).toInt()
        val last = ((off + size - 1) / pl).toInt()
        val ext = fs.filePath(idx).substringAfterLast('.', "mp4").lowercase(Locale.ROOT)

        // Стартовый буфер ~30 МБ, приоритет началу файла и концу (индекс контейнера)
        val total = last - first + 1
        val need = maxOf(3, ((30L shl 20) / pl).toInt()).coerceAtMost(total)
        val minNeed = maxOf(2, ((10L shl 20) / pl).toInt()).coerceAtMost(need)
        for (k in 0 until need) {
            val p = first + k
            hnd.setPieceDeadline(p, 100 + k * 60)
        }
        val tailN = maxOf(2, ((3L shl 20) / pl).toInt())
        for (k in 0 until tailN) {
            val p = last - k
            if (p >= first + need) hnd.setPieceDeadline(p, 2000 + k * 200)
        }

        val t2 = System.currentTimeMillis()
        lastLog = 0L
        while (!closed) {
            var have = 0
            for (k in 0 until need) if (hnd.havePiece(first + k)) have++
            val st = hnd.status()
            val speed = st.downloadRate() / 1024
            val peers = st.numPeers()
            val sec = (System.currentTimeMillis() - t2) / 1000
            if (System.currentTimeMillis() - lastLog > 5000) {
                lastLog = System.currentTimeMillis()
                AppLog.log("TORRENT", "Буфер: $have/$need кусков, пиров=$peers, скорость=${speed} КБ/с, ${sec} с")
            }
            if (!proxyTried && !localMode && sec >= 60 && have == 0 && speed == 0 && ProxyManager.mode == ProxyManager.Mode.AUTO) {
                proxyTried = true
                state.value = StreamState("Данные не идут — включаю обход блокировок…", 0f, null)
                AppLog.log("TORRENT", "Данные не идут за $sec с — включаю обход блокировок")
                if (ProxyManager.active != null) proxyListener(ProxyManager.active) else ProxyManager.findAndActivate("данные торрента не идут")
            }
            val mb = have.toLong() * pl / 1048576
            val needMb = need.toLong() * pl / 1048576
            state.value = StreamState(
                "Буферизация $mb из $needMb МБ · пиров: $peers · ${if (speed >= 1024) "%.1f МБ/с".format(speed / 1024.0) else "$speed КБ/с"}" +
                    (lastProblem?.let { "\n$it" } ?: ""),
                have.toFloat() / need, null
            )
            if (have >= need) break
            // Если 30 МБ набираются слишком долго — стартуем с 10 МБ, остальное догрузится в фоне
            if (sec >= 75 && have >= minNeed) {
                AppLog.log("TORRENT", "Старт с неполным буфером: $have/$need кусков за $sec с")
                break
            }
            if (sec > 240) {
                return fail("Слишком медленная раздача: буфер не набрался.")
            }
            Thread.sleep(300)
        }
        if (closed) return

        val file = File(dir, fs.filePath(idx))
        val srv = StreamServer(hnd, file, off, size, pl, last, ext)
        srv.start()
        server = srv
        AppLog.log("TORRENT", "Буфер готов, локальный сервер на порту ${srv.port}, запускаю плеер")
        state.value = StreamState("Запускаю плеер…", 1f, "http://127.0.0.1:${srv.port}/video.$ext")
    }

    fun close() {
        if (closed) return
        closed = true
        worker?.interrupt()
        val srv = server
        val s = session
        ProxyManager.listeners.remove(proxyListener)
        AppLog.log("TORRENT", "Закрыто, временные файлы удаляются")
        Thread {
            try { srv?.stop() } catch (e: Exception) {}
            try { localSocks?.stop() } catch (e: Exception) {}
            try { s?.stop() } catch (e: Exception) {}
            try { dir.deleteRecursively() } catch (e: Exception) {}
        }.start()
    }
}

/** Локальный HTTP-сервер: отдаёт часть файла, дожидаясь, пока нужные куски будут скачаны. */
class StreamServer(
    private val h: TorrentHandle,
    private val file: File,
    private val fileOffset: Long,
    private val size: Long,
    private val pieceLen: Int,
    private val lastPiece: Int,
    private val ext: String
) {
    private val ss = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = ss.localPort
    @Volatile private var stopped = false
    @Volatile private var lastAhead = -1

    fun start() {
        Thread {
            while (!stopped) {
                val c = try { ss.accept() } catch (e: Exception) { break }
                Thread { handle(c) }.also { it.isDaemon = true }.start()
            }
        }.also { it.isDaemon = true }.start()
    }

    fun stop() {
        stopped = true
        try { ss.close() } catch (e: Exception) {}
    }

    private fun pieceOf(pos: Long): Int = ((fileOffset + pos) / pieceLen).toInt()

    private fun ensure(pos: Long, len: Int) {
        val p0 = pieceOf(pos)
        val p1 = minOf(pieceOf(pos + len - 1), lastPiece)
        for (p in p0..p1) {
            if (h.havePiece(p)) continue
            h.setPieceDeadline(p, 300)
            val t = System.currentTimeMillis()
            while (!stopped && !h.havePiece(p)) {
                if (System.currentTimeMillis() - t > 120_000) throw IOException("timeout piece $p")
                Thread.sleep(150)
            }
        }
        // упреждающая загрузка вперёд (~30 МБ)
        if (p0 != lastAhead) {
            lastAhead = p0
            val ahead = maxOf(8, ((30L shl 20) / pieceLen).toInt()).coerceAtMost(200)
            for (k in 1..ahead) {
                val q = p0 + k
                if (q <= lastPiece && !h.havePiece(q)) h.setPieceDeadline(q, 800 + k * 120)
            }
        }
    }

    private fun mime(): String = when (ext) {
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "ts", "m2ts" -> "video/mp2t"
        else -> "video/mp4"
    }

    private fun handle(sock: Socket) {
        try {
            sock.use {
                val input = sock.getInputStream().bufferedReader()
                val req = input.readLine() ?: return
                var range: String? = null
                while (true) {
                    val l = input.readLine() ?: break
                    if (l.isEmpty()) break
                    if (l.startsWith("Range:", true)) range = l.substring(6).trim()
                }
                var start = 0L
                var end = size - 1
                if (range != null) {
                    val m = Regex("bytes=(\\d*)-(\\d*)").find(range)
                    if (m != null) {
                        val a = m.groupValues[1]
                        val b = m.groupValues[2]
                        if (a.isNotEmpty()) {
                            start = a.toLong()
                            if (b.isNotEmpty()) end = minOf(b.toLong(), size - 1)
                        } else if (b.isNotEmpty()) {
                            start = maxOf(0L, size - b.toLong())
                        }
                    }
                }
                val out = sock.getOutputStream()
                if (start >= size || start > end) {
                    out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    return
                }
                val len = end - start + 1
                val head = StringBuilder()
                if (range != null) {
                    head.append("HTTP/1.1 206 Partial Content\r\n")
                    head.append("Content-Range: bytes $start-$end/$size\r\n")
                } else {
                    head.append("HTTP/1.1 200 OK\r\n")
                }
                head.append("Content-Type: ${mime()}\r\n")
                head.append("Accept-Ranges: bytes\r\n")
                head.append("Content-Length: $len\r\n")
                head.append("Connection: close\r\n\r\n")
                out.write(head.toString().toByteArray())
                out.flush()
                if (req.startsWith("HEAD")) return

                val buf = ByteArray(256 * 1024)
                var pos = start
                var raf: RandomAccessFile? = null
                try {
                    while (pos <= end && !stopped) {
                        val n = minOf(buf.size.toLong(), end - pos + 1).toInt()
                        ensure(pos, n)
                        if (raf == null) raf = RandomAccessFile(file, "r")
                        raf.seek(pos)
                        var read = 0
                        while (read < n) {
                            val x = raf.read(buf, read, n - read)
                            if (x < 0) break
                            read += x
                        }
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        pos += read
                    }
                    out.flush()
                } finally {
                    try { raf?.close() } catch (e: Exception) {}
                }
            }
        } catch (e: Exception) {
            // клиент закрыл соединение (перемотка) — это нормально
        }
    }
}
