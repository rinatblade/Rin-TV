package ru.rin.tv

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ProxyInfo(val type: Proxy.Type, val host: String, val port: Int) {
    val label: String get() = (if (type == Proxy.Type.SOCKS) "SOCKS5 " else "HTTP ") + "$host:$port"
}

/** Пользовательские источники (Jackett / Prowlarr для RuTracker, Kinozal, NNM-Club и т.д.). */
object Sources {
    @Volatile var torznabUrl = ""
    @Volatile var torznabKey = ""
}

/**
 * Встроенный обход блокировок. Весь сетевой трафик приложения (поиск, плейлисты, торрент-движок)
 * может идти через прокси: свой (SOCKS5/HTTP) или автоматически подобранный публичный.
 */
object ProxyManager {
    enum class Mode(val title: String) { AUTO("Авто"), ALWAYS("Всегда"), OFF("Выкл") }

    @Volatile var mode = Mode.AUTO
    @Volatile var active: ProxyInfo? = null
    @Volatile var manual: ProxyInfo? = null
    val status = MutableStateFlow("Напрямую")
    val modeFlow = MutableStateFlow(Mode.AUTO)
    val customSites = MutableStateFlow<List<String>>(emptyList())
    val listeners = CopyOnWriteArrayList<(ProxyInfo?) -> Unit>()

    private var prefs: SharedPreferences? = null
    private val busy = AtomicBoolean(false)

    val selector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            val a = active ?: return listOf(Proxy.NO_PROXY)
            val host = uri?.host ?: return listOf(Proxy.NO_PROXY)
            if (isLocal(host)) return listOf(Proxy.NO_PROXY)
            return listOf(Proxy(a.type, InetSocketAddress.createUnresolved(a.host, a.port)))
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
    }

    private fun isLocal(h: String): Boolean =
        h == "localhost" || h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") ||
            Regex("172\\.(1[6-9]|2\\d|3[01])\\..*").matches(h)

    fun init(ctx: Context) {
        val p = ctx.getSharedPreferences("rintv_net", Context.MODE_PRIVATE)
        prefs = p
        mode = try { Mode.valueOf(p.getString("mode", "AUTO") ?: "AUTO") } catch (e: Exception) { Mode.AUTO }
        modeFlow.value = mode
        manual = parse(p.getString("manual", "") ?: "")
        customSites.value = (p.getString("custom_sites", "") ?: "").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        Sources.torznabUrl = p.getString("tz_url", "") ?: ""
        Sources.torznabKey = p.getString("tz_key", "") ?: ""
        if (mode == Mode.ALWAYS) Thread { findAndActivate("режим «Всегда»") }.start()
    }

    fun parse(text: String): ProxyInfo? {
        var t = text.trim()
        if (t.isEmpty()) return null
        var type = Proxy.Type.SOCKS
        when {
            t.startsWith("http://", true) -> { type = Proxy.Type.HTTP; t = t.substring(7) }
            t.startsWith("https://", true) -> { type = Proxy.Type.HTTP; t = t.substring(8) }
            t.startsWith("socks5://", true) -> t = t.substring(9)
            t.startsWith("socks://", true) -> t = t.substring(8)
        }
        t = t.trimEnd('/')
        val host = t.substringBeforeLast(':', "")
        val port = t.substringAfterLast(':', "").toIntOrNull() ?: return null
        if (host.isBlank() || port !in 1..65535) return null
        return ProxyInfo(type, host, port)
    }

    fun changeMode(m: Mode) {
        mode = m
        modeFlow.value = m
        prefs?.edit()?.putString("mode", m.name)?.apply()
        AppLog.log("VPN", "Режим обхода блокировок: ${m.title}")
        if (m == Mode.OFF) deactivate()
        if (m == Mode.ALWAYS && active == null) Thread { findAndActivate("режим «Всегда»") }.start()
    }

    fun saveManual(text: String): Boolean {
        val p = parse(text)
        if (text.isNotBlank() && p == null) return false
        manual = p
        prefs?.edit()?.putString("manual", text.trim())?.apply()
        AppLog.log("VPN", if (p == null) "Свой прокси удалён" else "Свой прокси сохранён: ${p.label}")
        return true
    }

    private fun saveSites(list: List<String>) {
        customSites.value = list
        prefs?.edit()?.putString("custom_sites", list.joinToString("\n"))?.apply()
    }

    /** Добавляет свой торрент-трекер: адрес сайта или шаблон поиска с {q}. */
    fun addCustomSite(text: String): Boolean {
        val t = text.trim()
        if (t.length < 4 || t.contains(' ')) return false
        if (t in customSites.value) return true
        saveSites(customSites.value + t)
        AppLog.log("SOURCES", "Добавлен свой трекер: $t")
        return true
    }

    fun removeCustomSite(text: String) {
        saveSites(customSites.value.filter { it != text })
        AppLog.log("SOURCES", "Удалён свой трекер: $text")
    }

    fun saveTorznab(url: String, key: String) {
        Sources.torznabUrl = url.trim()
        Sources.torznabKey = key.trim()
        prefs?.edit()?.putString("tz_url", url.trim())?.putString("tz_key", key.trim())?.apply()
        AppLog.log("SOURCES", if (url.isBlank()) "Jackett/Prowlarr отключён" else "Jackett/Prowlarr: ${url.trim()}")
    }

    private fun activate(p: ProxyInfo) {
        active = p
        Net.client.connectionPool.evictAll()
        status.value = "Через ${p.label}"
        AppLog.log("VPN", "Обход блокировок включён: ${p.label}")
        listeners.forEach { try { it(p) } catch (e: Exception) {} }
    }

    fun deactivate() {
        if (active == null) return
        active = null
        Net.client.connectionPool.evictAll()
        status.value = "Напрямую"
        AppLog.log("VPN", "Обход блокировок выключен, трафик идёт напрямую")
        listeners.forEach { try { it(null) } catch (e: Exception) {} }
    }

    /** Блокирующий вызов: находит рабочий прокси и включает его. */
    fun findAndActivate(reason: String): Boolean {
        if (mode == Mode.OFF) {
            AppLog.log("VPN", "Обход выключен в настройках — пропускаю ($reason)")
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            while (busy.get()) Thread.sleep(300)
            return active != null
        }
        try {
            status.value = "Ищу рабочий прокси…"
            AppLog.log("VPN", "Запуск обхода блокировок: $reason")
            val m = manual
            if (m != null) {
                val t = test(m)
                if (t >= 0) {
                    activate(m)
                    return true
                }
                AppLog.log("VPN", "Ваш прокси ${m.label} не отвечает, ищу публичный")
            }
            val good = runBlocking(Dispatchers.IO) { findPublic() }
            if (good.isNotEmpty()) {
                activate(good.first())
                return true
            }
            status.value = if (active != null) "Через ${active!!.label}" else "Напрямую (рабочий прокси не найден)"
            AppLog.log("VPN", "Рабочий прокси не найден")
            return false
        } finally {
            busy.set(false)
        }
    }

    private fun test(p: ProxyInfo): Long {
        val t0 = System.currentTimeMillis()
        return try {
            val c = Net.direct.newBuilder()
                .proxy(Proxy(p.type, InetSocketAddress.createUnresolved(p.host, p.port)))
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .callTimeout(9, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder().url("https://apibay.org/q.php?q=test&cat=200").header("User-Agent", Net.UA).build()
            c.newCall(req).execute().use { r ->
                val body = r.body?.string() ?: ""
                if (r.code == 200 && body.startsWith("[")) System.currentTimeMillis() - t0 else -1L
            }
        } catch (e: Exception) {
            -1L
        }
    }

    private fun loadCandidates(): List<ProxyInfo> {
        val socks = listOf(
            "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt",
            "https://raw.githubusercontent.com/hookzof/socks5_list/master/proxy.txt",
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt",
            "https://api.proxyscrape.com/v2/?request=getproxies&protocol=socks5&timeout=6000&country=all"
        )
        val http = listOf(
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
            "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt"
        )
        val re = Regex("(\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{2,5})")
        val s5 = LinkedHashMap<String, ProxyInfo>()
        val h = LinkedHashMap<String, ProxyInfo>()
        for (u in socks) {
            val t = Net.getTextDirect(u, 3_000_000L)
            if (t == null) { AppLog.log("VPN", "Список недоступен: ${u.substringAfter("://").take(60)}"); continue }
            var n = 0
            re.findAll(t).forEach { m -> if (s5.putIfAbsent(m.value, ProxyInfo(Proxy.Type.SOCKS, m.groupValues[1], m.groupValues[2].toInt())) == null) n++ }
            AppLog.log("VPN", "SOCKS5 список: +$n (${u.substringAfter("://").take(40)})")
        }
        for (u in http) {
            val t = Net.getTextDirect(u, 3_000_000L) ?: continue
            var n = 0
            re.findAll(t).forEach { m -> if (h.putIfAbsent(m.value, ProxyInfo(Proxy.Type.HTTP, m.groupValues[1], m.groupValues[2].toInt())) == null) n++ }
            AppLog.log("VPN", "HTTP список: +$n (${u.substringAfter("://").take(40)})")
        }
        return (s5.values.shuffled().take(160) + h.values.shuffled().take(40)).shuffled()
    }

    private suspend fun findPublic(): List<ProxyInfo> {
        val cands = loadCandidates()
        AppLog.log("VPN", "Проверяю кандидатов: ${cands.size}")
        if (cands.isEmpty()) return emptyList()
        val gate = Semaphore(40)
        val good = CopyOnWriteArrayList<Pair<ProxyInfo, Long>>()
        withTimeoutOrNull(50_000) {
            coroutineScope {
                val jobs = cands.map { c ->
                    launch(Dispatchers.IO) {
                        gate.withPermit {
                            if (good.size < 3) {
                                val t = test(c)
                                if (t >= 0) {
                                    good.add(c to t)
                                    AppLog.log("VPN", "Рабочий: ${c.label} (${t} мс)")
                                }
                            }
                        }
                    }
                }
                while (isActive && jobs.any { it.isActive } && good.size < 3) delay(200)
                jobs.forEach { it.cancel() }
            }
        }
        return good.sortedBy { it.second }.map { it.first }
    }
}
