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
    private var session: SessionManager? = null
    private var server: StreamServer? = null
    private var worker: Thread? = null
    private val dir = File(ctx.cacheDir, "stream")

    fun start() {
        worker = Thread {
            try {
                run()
            } catch (e: InterruptedException) {
                // закрыто пользователем
            } catch (e: Throwable) {
                if (!closed) state.value = StreamState("", 0f, null, "Ошибка: ${e.message ?: e.javaClass.simpleName}")
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun fail(msg: String) {
        state.value = StreamState("", 0f, null, msg)
    }

    private fun run() {
        dir.deleteRecursively()
        dir.mkdirs()

        val sp = SettingsPack()
        sp.setString(
            settings_pack.string_types.dht_bootstrap_nodes.swigValue(),
            "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.libtorrent.org:25401"
        )
        sp.setInteger(settings_pack.int_types.connections_limit.swigValue(), 400)
        sp.setInteger(settings_pack.int_types.active_downloads.swigValue(), 4)

        val s = SessionManager()
        s.addListener(object : AlertListener {
            override fun types(): IntArray? = null
            override fun alert(a: Alert<*>) {
                try {
                    when (a) {
                        is AddTorrentAlert -> alertHandle = a.handle()
                        is TorrentErrorAlert, is FileErrorAlert, is ListenFailedAlert -> lastProblem = a.message()
                        else -> {}
                    }
                } catch (e: Exception) {
                    // не мешаем работе сессии
                }
            }
        })
        s.start(SessionParams(sp))
        session = s
        state.value = StreamState("Подключаюсь к раздаче…", 0f, null)

        s.download(r.magnet(), dir, TorrentFlags.SEQUENTIAL_DOWNLOAD)
        val sha = Sha1Hash.parseHex(r.hash)

        var h: TorrentHandle? = null
        val t0 = System.currentTimeMillis()
        while (!closed && h == null) {
            h = alertHandle ?: try { s.find(sha) } catch (e: Exception) { null }
            if (h != null && !h.isValid) h = null
            if (h == null) {
                if (System.currentTimeMillis() - t0 > 30_000) {
                    return fail("Не удалось добавить раздачу. ${lastProblem ?: ""}")
                }
                Thread.sleep(300)
            }
        }
        if (closed || h == null) return

        // Метаданные
        var ti: TorrentInfo? = null
        val t1 = System.currentTimeMillis()
        while (!closed && ti == null) {
            val cand = try {
                h.torrentFile()
            } catch (e: Exception) {
                null
            }
            if (cand != null && try { cand.isValid && cand.numFiles() > 0 } catch (e: Exception) { false }) {
                ti = cand
            } else {
                val st = try { h.status() } catch (e: Exception) { null }
                val peers = st?.numPeers() ?: 0
                val seeds = st?.numSeeds() ?: 0
                val sec = (System.currentTimeMillis() - t1) / 1000
                if (sec > 180) {
                    return fail(
                        "Не удалось получить данные раздачи за 3 минуты (пиров: $peers). " +
                            "Возможно, трекеры и DHT блокируются провайдером — попробуйте VPN или другую раздачу. ${lastProblem ?: ""}"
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

        val n = fs.numFiles()
        val wanted = Priority.values().filter { it != Priority.IGNORE && it.name != "UNKNOWN" }
            .maxByOrNull { it.ordinal } ?: Priority.IGNORE
        val prios = Array(n) { if (it == idx) wanted else Priority.IGNORE }
        h.prioritizeFiles(prios)

        val pl = ti.pieceLength()
        val off = fs.fileOffset(idx)
        val size = fs.fileSize(idx)
        val first = (off / pl).toInt()
        val last = ((off + size - 1) / pl).toInt()
        val ext = fs.filePath(idx).substringAfterLast('.', "mp4").lowercase(Locale.ROOT)

        // Приоритет началу файла и концу (индекс контейнера)
        val headPieces = maxOf(4, ((8L shl 20) / pl).toInt())
        for (k in 0 until headPieces) {
            val p = first + k
            if (p <= last) h.setPieceDeadline(p, 200 + k * 150)
        }
        for (k in 0 until 2) {
            val p = last - k
            if (p >= first) h.setPieceDeadline(p, 3000 + k * 300)
        }

        // Ждём стартовый буфер (~5 МБ)
        val need = maxOf(3, ((5L shl 20) / pl).toInt()).coerceAtMost(last - first + 1)
        val t2 = System.currentTimeMillis()
        while (!closed) {
            var have = 0
            for (k in 0 until need) if (h.havePiece(first + k)) have++
            val st = h.status()
            val speed = st.downloadRate() / 1024
            val peers = st.numPeers()
            state.value = StreamState(
                "Буферизация ${have * 100 / need}% · пиров: $peers · $speed КБ/с" +
                    (lastProblem?.let { "\n$it" } ?: ""),
                have.toFloat() / need, null
            )
            if (have >= need) break
            if (System.currentTimeMillis() - t2 > 180_000) {
                return fail("Слишком медленная раздача: буфер не набрался. Попробуйте другую раздачу с большим числом сидов.")
            }
            Thread.sleep(500)
        }
        if (closed) return

        val file = File(dir, fs.filePath(idx))
        val srv = StreamServer(h, file, off, size, pl, last, ext)
        srv.start()
        server = srv
        state.value = StreamState("Запускаю плеер…", 1f, "http://127.0.0.1:${srv.port}/video.$ext")
    }

    fun close() {
        if (closed) return
        closed = true
        worker?.interrupt()
        val srv = server
        val s = session
        Thread {
            try { srv?.stop() } catch (e: Exception) {}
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
        // упреждающая загрузка вперёд
        for (k in 1..12) {
            val q = p0 + k
            if (q <= lastPiece && !h.havePiece(q)) h.setPieceDeadline(q, 1500 + k * 400)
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
