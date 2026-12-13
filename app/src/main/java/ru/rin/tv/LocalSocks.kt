package ru.rin.tv

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress

/**
 * Локальный SOCKS5-прокси на 127.0.0.1 (TCP CONNECT и UDP ASSOCIATE напрямую в интернет).
 * Нужен как запасной путь для торрент-движка на Android, где он не может сам перечислить
 * сетевые интерфейсы («enum_if: Permission denied») и из-за этого не открывает порты.
 */
class LocalSocks {
    private val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = ss.localPort
    @Volatile private var stopped = false

    fun start() {
        Thread {
            while (!stopped) {
                val c = try { ss.accept() } catch (e: Exception) { break }
                Thread { serve(c) }.also { it.isDaemon = true }.start()
            }
        }.also { it.isDaemon = true }.start()
    }

    fun stop() {
        stopped = true
        try { ss.close() } catch (e: Exception) {}
    }

    private fun readFully(i: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var o = 0
        while (o < n) {
            val r = i.read(b, o, n - o)
            if (r < 0) throw EOFException()
            o += r
        }
        return b
    }

    private fun readHost(i: InputStream, atyp: Int): String? = when (atyp) {
        1 -> InetAddress.getByAddress(readFully(i, 4)).hostAddress
        3 -> {
            val len = readFully(i, 1)[0].toInt() and 0xff
            String(readFully(i, len))
        }
        4 -> InetAddress.getByAddress(readFully(i, 16)).hostAddress
        else -> null
    }

    private fun serve(c: Socket) {
        try {
            c.tcpNoDelay = true
            val inp = c.getInputStream()
            val out = c.getOutputStream()
            // приветствие
            val g = readFully(inp, 2)
            readFully(inp, g[1].toInt() and 0xff)
            out.write(byteArrayOf(5, 0))
            out.flush()
            // запрос
            val h = readFully(inp, 4)
            val cmd = h[1].toInt()
            val host = readHost(inp, h[3].toInt() and 0xff)
            val pb = readFully(inp, 2)
            val port = ((pb[0].toInt() and 0xff) shl 8) or (pb[1].toInt() and 0xff)
            when (cmd) {
                1 -> connect(c, inp, out, host ?: return, port)
                3 -> udp(c, inp, out)
                else -> {
                    out.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0))
                    out.flush()
                }
            }
        } catch (e: Exception) {
            // соединение закрыто
        } finally {
            try { c.close() } catch (e: Exception) {}
        }
    }

    private fun pipe(i: InputStream, o: OutputStream) {
        val buf = ByteArray(32 * 1024)
        try {
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
                o.flush()
            }
        } catch (e: Exception) {
        }
    }

    private fun connect(c: Socket, inp: InputStream, out: OutputStream, host: String, port: Int) {
        val remote = Socket()
        try {
            remote.connect(InetSocketAddress(host, port), 10_000)
        } catch (e: Exception) {
            out.write(byteArrayOf(5, 4, 0, 1, 0, 0, 0, 0, 0, 0))
            out.flush()
            try { remote.close() } catch (x: Exception) {}
            return
        }
        remote.tcpNoDelay = true
        out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        out.flush()
        val t = Thread { pipe(remote.getInputStream(), out); try { c.close() } catch (e: Exception) {} }
        t.isDaemon = true
        t.start()
        pipe(inp, remote.getOutputStream())
        try { remote.close() } catch (e: Exception) {}
    }

    private fun udp(c: Socket, inp: InputStream, out: OutputStream) {
        val relay = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val net = DatagramSocket()
        val rp = relay.localPort
        out.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, (rp shr 8).toByte(), (rp and 0xff).toByte()))
        out.flush()
        val client = java.util.concurrent.atomic.AtomicReference<SocketAddress?>(null)

        val up = Thread {
            val buf = ByteArray(65535)
            try {
                while (true) {
                    val p = DatagramPacket(buf, buf.size)
                    relay.receive(p)
                    client.set(p.socketAddress)
                    val d = p.data
                    if (p.length < 10 || d[2].toInt() != 0) continue
                    var off = 4
                    val host: String = when (d[3].toInt() and 0xff) {
                        1 -> { val a = InetAddress.getByAddress(d.copyOfRange(off, off + 4)); off += 4; a.hostAddress }
                        3 -> { val l = d[off].toInt() and 0xff; val s = String(d, off + 1, l); off += 1 + l; s }
                        4 -> { val a = InetAddress.getByAddress(d.copyOfRange(off, off + 16)); off += 16; a.hostAddress }
                        else -> continue
                    }
                    val port = ((d[off].toInt() and 0xff) shl 8) or (d[off + 1].toInt() and 0xff)
                    off += 2
                    try {
                        val target = InetSocketAddress(host, port)
                        if (!target.isUnresolved) {
                            net.send(DatagramPacket(d.copyOfRange(off, p.length), p.length - off, target))
                        }
                    } catch (e: Exception) {
                    }
                }
            } catch (e: Exception) {
            }
        }
        val down = Thread {
            val buf = ByteArray(65535)
            try {
                while (true) {
                    val p = DatagramPacket(buf, buf.size)
                    net.receive(p)
                    val cl = client.get() ?: continue
                    val addr = p.address
                    val ab = addr.address
                    val head = if (addr is Inet4Address) byteArrayOf(0, 0, 0, 1) else byteArrayOf(0, 0, 0, 4)
                    val pt = byteArrayOf((p.port shr 8).toByte(), (p.port and 0xff).toByte())
                    val data = head + ab + pt + buf.copyOfRange(0, p.length)
                    relay.send(DatagramPacket(data, data.size, cl))
                }
            } catch (e: Exception) {
            }
        }
        up.isDaemon = true
        down.isDaemon = true
        up.start()
        down.start()
        try {
            // пока открыто управляющее TCP-соединение — ретранслируем
            while (inp.read() >= 0) { /* ждём закрытия */ }
        } catch (e: Exception) {
        }
        try { relay.close() } catch (e: Exception) {}
        try { net.close() } catch (e: Exception) {}
    }
}
