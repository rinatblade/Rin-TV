package ru.rin.tv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object Net {
    const val UA = "Mozilla/5.0 (Linux; Android 13) RinTV/1.0"

    /** Клиент без прокси: для загрузки списков прокси и проверок. */
    val direct: OkHttpClient = OkHttpClient.Builder()
        .proxy(java.net.Proxy.NO_PROXY)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** Основной клиент: идёт через встроенный обход блокировок, когда он включён. */
    val client: OkHttpClient = OkHttpClient.Builder()
        .proxySelector(ProxyManager.selector)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    val probeClient: OkHttpClient = client.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private fun readLimited(stream: InputStream, max: Long): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
            if (total > max) break
        }
        return out.toString("UTF-8")
    }

    private fun shortUrl(u: String) = u.substringAfter("://").replace(Regex("apikey=[^&]+"), "apikey=***").take(80)

    /** Блокирующая загрузка текста; вызывать только из фонового потока. */
    fun getText(url: String, maxBytes: Long = 12_000_000L): String? = fetch(client, url, maxBytes)

    fun getTextDirect(url: String, maxBytes: Long = 12_000_000L): String? = fetch(direct, url, maxBytes)

    private fun fetch(c: OkHttpClient, url: String, maxBytes: Long): String? {
        return try {
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            c.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    AppLog.log("NET", "HTTP ${r.code} ${shortUrl(url)}")
                    return null
                }
                val body = r.body ?: return null
                readLimited(body.byteStream(), maxBytes)
            }
        } catch (e: Exception) {
            AppLog.log("NET", "ОШИБКА ${shortUrl(url)}: ${e.javaClass.simpleName} ${e.message?.take(80) ?: ""}")
            null
        }
    }

    /** Проверяет, что поток реально отдаёт видео-данные (для HLS — что это настоящий манифест). */
    fun probe(url: String): Boolean {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Range", "bytes=0-4095")
                .build()
            probeClient.newCall(req).execute().use { r ->
                if (r.code != 200 && r.code != 206) return@use false
                val ct = (r.header("Content-Type") ?: "").lowercase()
                if (ct.contains("text/html")) return@use false
                val stream = r.body?.byteStream() ?: return@use false
                val buf = ByteArray(4096)
                val n = stream.read(buf)
                if (n <= 0) return@use false
                val hls = url.lowercase().contains(".m3u8") || ct.contains("mpegurl")
                if (hls) String(buf, 0, n, Charsets.UTF_8).contains("#EXTM3U") else true
            }
        } catch (e: Exception) {
            false
        }
    }
}

object M3u {
    private val attrRe = Regex("([\\w-]+)=\"([^\"]*)\"")

    fun parse(text: String): List<Channel> {
        val out = ArrayList<Channel>()
        var name: String? = null
        var logo: String? = null
        var group: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF")) {
                val attrs = attrRe.findAll(line).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                logo = attrs["tvg-logo"]?.takeIf { it.startsWith("http") }
                group = attrs["group-title"]?.takeIf { it.isNotBlank() }
                val title = line.substringAfterLast(',').trim()
                name = if (title.isNotBlank() && !title.startsWith("#EXTINF")) title else attrs["tvg-name"]
            } else if (line.startsWith("#")) {
                continue
            } else if (line.startsWith("http://") || line.startsWith("https://")) {
                val n = name?.takeIf { it.isNotBlank() } ?: line.substringAfterLast('/').substringBefore('?')
                out.add(Channel(n, line, logo, group, Quality.of(n)))
                name = null
                logo = null
                group = null
            }
        }
        return out.distinctBy { it.url }
    }
}

/** Каталог каналов iptv-org (с метаданными о качестве потока). */
object Api {
    private class Stream(val url: String, val q: Int)

    private val lock = Mutex()
    private var channels: JSONArray? = null
    private var streams: Map<String, Stream>? = null

    private fun qOf(s: String): Int {
        val l = s.lowercase()
        if (l.contains("4k")) return 2160
        return Regex("(\\d{3,4})").find(l)?.value?.toIntOrNull() ?: 0
    }

    private suspend fun ensure() {
        lock.withLock {
            if (channels != null && streams != null) return
            val ch = Net.getText("https://iptv-org.github.io/api/channels.json", 60_000_000L)
                ?: throw IOException("Каталог каналов недоступен")
            val st = Net.getText("https://iptv-org.github.io/api/streams.json", 60_000_000L)
                ?: throw IOException("Каталог потоков недоступен")
            val chArr = JSONArray(ch)
            val stArr = JSONArray(st)
            val map = HashMap<String, Stream>()
            for (i in 0 until stArr.length()) {
                val s = stArr.optJSONObject(i) ?: continue
                if (s.isNull("channel")) continue
                if (!s.isNull("user_agent") || !s.isNull("referrer")) continue
                val url = s.optString("url", "")
                if (!url.startsWith("http")) continue
                val id = s.optString("channel", "")
                val q = if (s.isNull("quality")) 0 else qOf(s.optString("quality", ""))
                val old = map[id]
                val better = old == null || q > old.q ||
                    (q == old.q && !old.url.contains(".m3u8") && url.contains(".m3u8"))
                if (better) map[id] = Stream(url, q)
            }
            channels = chArr
            streams = map
        }
    }

    suspend fun generate(country: String?, cat: Category?, tokens: List<String>): List<Channel> {
        ensure()
        val arr = channels ?: return emptyList()
        val st = streams ?: return emptyList()

        fun run(cc: String?): List<Channel> {
            val out = ArrayList<Channel>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (!o.isNull("closed")) continue
                if (o.optBoolean("is_nsfw", false)) continue
                val cats = ArrayList<String>()
                o.optJSONArray("categories")?.let { ca ->
                    for (k in 0 until ca.length()) cats.add(ca.optString(k, ""))
                }
                if (cats.contains("xxx")) continue
                if (cc != null && !o.optString("country", "").equals(cc, ignoreCase = true)) continue

                val id = o.optString("id", "")
                val stream = st[id] ?: continue
                val nameBuilder = StringBuilder(o.optString("name", ""))
                o.optJSONArray("alt_names")?.let { an ->
                    for (k in 0 until an.length()) nameBuilder.append(' ').append(an.optString(k, ""))
                }
                val lowName = nameBuilder.toString().lowercase()

                val ok = when {
                    cat != null -> {
                        (cat.slug != null && cats.contains(cat.slug)) ||
                            cat.nameKeys.any { lowName.contains(it) }
                    }
                    cc != null -> true
                    tokens.isNotEmpty() -> tokens.any { lowName.contains(it) }
                    else -> false
                }
                if (!ok) continue
                out.add(
                    Channel(
                        o.optString("name", id), stream.url, null,
                        o.optString("country", "").ifBlank { null }, stream.q
                    )
                )
            }
            return out.sortedByDescending { it.quality }.take(500)
        }

        var r = run(country)
        if (r.size < 3 && country != null) r = run(null)
        return r
    }
}

class Outcome(val found: List<Found>, val categoryId: String)

object Repository {
    private val probeGate = Semaphore(32)

    private class Spec(val title: String, val source: String, val load: suspend () -> List<Channel>?)

    private val stopWords = setOf(
        "каналы", "канал", "тв", "tv", "плейлист", "плейлисты", "найди", "хочу", "смотреть",
        "российские", "русские", "фильмы", "фильм", "для", "про", "все", "онлайн", "лучшие"
    )

    private val enCountry = mapOf(
        "ru" to "russia", "kz" to "kazakhstan", "ua" to "ukraine", "by" to "belarus", "us" to "usa",
        "gb" to "uk", "de" to "germany", "fr" to "france", "it" to "italy", "es" to "spain",
        "tr" to "turkey", "pl" to "poland", "uz" to "uzbekistan", "kg" to "kyrgyzstan",
        "az" to "azerbaijan", "am" to "armenia", "ge" to "georgia", "md" to "moldova",
        "lv" to "latvia", "lt" to "lithuania", "ee" to "estonia"
    )

    private val enCat = mapOf(
        "horror" to "horror movies", "action" to "action movies", "cartoons" to "cartoons animation",
        "series" to "series", "kids" to "kids", "comedy" to "comedy", "news" to "news",
        "sport" to "sports", "music" to "music", "docs" to "documentary", "movies" to "movies"
    )

    private fun m3u(url: String, f: (List<Channel>) -> List<Channel> = { it }): List<Channel>? {
        val text = Net.getText(url) ?: return null
        return f(M3u.parse(text))
    }

    private fun matchesCat(c: Channel, cat: Category): Boolean {
        val t = ((c.group ?: "") + " " + c.name).lowercase()
        return cat.detectKeys.any { t.contains(it) } || cat.nameKeys.any { t.contains(it) }
    }

    private fun hasCyrillic(s: String) = s.any { it in 'а'..'я' || it in 'А'..'Я' || it == 'ё' || it == 'Ё' }

    private fun filterFor(
        list: List<Channel>, cat: Category?, country: Country?, tokens: List<String>, tokenFilter: Boolean
    ): List<Channel> {
        if (cat != null) return list.filter { matchesCat(it, cat) }
        if (tokenFilter && tokens.isNotEmpty()) {
            return list.filter { c ->
                val t = (c.name + " " + (c.group ?: "")).lowercase()
                tokens.any { t.contains(it) }
            }
        }
        if (country != null) {
            val words = country.words + listOfNotNull(enCountry[country.code])
            return list.filter { c ->
                val t = ((c.group ?: "") + " " + c.name).lowercase()
                (country.code == "ru" && hasCyrillic(c.name)) || words.any { t.contains(it) }
            }
        }
        return list
    }

    /** Ищет на GitHub свежие популярные репозитории с плейлистами по запросу. */
    private fun discoverGithub(terms: String, f: (List<Channel>) -> List<Channel>): List<Spec> {
        val enc = URLEncoder.encode("iptv m3u $terms", "UTF-8")
        val json = Net.getText(
            "https://api.github.com/search/repositories?q=$enc&sort=stars&order=desc&per_page=8", 3_000_000L
        ) ?: return emptyList()
        val items = try {
            JSONObject(json).optJSONArray("items")
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        val specs = ArrayList<Spec>()
        for (i in 0 until minOf(items.length(), 5)) {
            val full = items.optJSONObject(i)?.optString("full_name", "") ?: continue
            if (full.isBlank()) continue
            val listing = Net.getText("https://api.github.com/repos/$full/contents/", 2_000_000L) ?: continue
            val arr = try {
                JSONArray(listing)
            } catch (e: Exception) {
                continue
            }
            var added = 0
            for (k in 0 until arr.length()) {
                val file = arr.optJSONObject(k) ?: continue
                if (file.optString("type") != "file") continue
                val n = file.optString("name", "")
                if (!(n.endsWith(".m3u", true) || n.endsWith(".m3u8", true))) continue
                if (file.optLong("size") > 20_000_000L) continue
                val dl = file.optString("download_url", "")
                if (dl.isBlank()) continue
                specs.add(Spec("GitHub: $full/$n", "github.com/$full") { m3u(dl, f) })
                if (++added >= 2) break
            }
        }
        return specs
    }

    suspend fun search(query: String, onProgress: (String, Float) -> Unit): Outcome = coroutineScope {
        val q = query.trim()
        val lower = q.lowercase()
        val cat = Categories.detect(lower)
        var country = Countries.detect(lower)
        val cyrillic = hasCyrillic(lower)
        if (country == null && cyrillic) country = Countries.byCode("ru")

        val tokens = lower.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 3 && it !in stopWords && Countries.detect(it) == null }

        val base = "https://iptv-org.github.io/iptv"
        val cc = country?.code
        val specs = ArrayList<Spec>()
        fun add(title: String, source: String, load: suspend () -> List<Channel>?) {
            specs.add(Spec(title, source, load))
        }

        val isUrl = lower.startsWith("http://") || lower.startsWith("https://")
        if (isUrl) {
            val host = q.substringAfter("://").substringBefore('/')
            add("Плейлист по ссылке ($host)", host) { m3u(q) }
        } else {
            val tokenSearch = cat == null && country == null
            val flt: (List<Channel>) -> List<Channel> = { filterFor(it, cat, country, tokens, tokenSearch) }
            val fltCat: (List<Channel>) -> List<Channel> = { filterFor(it, cat, null, tokens, tokenSearch) }
            val cName = country?.title ?: ""

            // iptv-org: готовые списки и зеркало
            if (cat?.slug != null) {
                add("${cat.title}: мировая подборка", "iptv-org") { m3u("$base/categories/${cat.slug}.m3u") }
            }
            if (country != null) {
                add("$cName: ${cat?.title ?: "все каналы"}", "iptv-org") {
                    m3u("$base/countries/$cc.m3u", fltCat)
                }
                add("$cName: по языку ${if (cat != null) "· ${cat.title}" else ""}", "iptv-org") {
                    m3u("$base/languages/${country.lang}.m3u", fltCat)
                }
                add("$cName: зеркало jsDelivr ${if (cat != null) "· ${cat.title}" else ""}", "cdn.jsdelivr.net") {
                    m3u("https://cdn.jsdelivr.net/gh/iptv-org/iptv@master/streams/$cc.m3u", fltCat)
                }
                val en = enCountry[cc]
                if (en != null) {
                    add("$cName: Free-TV ${if (cat != null) "· ${cat.title}" else ""}", "Free-TV (GitHub)") {
                        m3u("https://raw.githubusercontent.com/Free-TV/IPTV/master/lists/$en.m3u8", fltCat)
                    }
                }
                if (cc == "ru") {
                    add("IPTVru: российские каналы ${if (cat != null) "· ${cat.title}" else ""}", "smolnp (GitHub)") {
                        m3u("https://raw.githubusercontent.com/smolnp/IPTVru/master/IPTVru.m3u", fltCat)
                    }
                }
            }
            add("iptv-org API: подборка ${if (cat != null) cat.title else (country?.title ?: q)}", "iptv-org API") {
                Api.generate(cc, cat, tokens)
            }
            if (cat != null && cc != null) {
                add("${cat.title}: весь мир (iptv-org API)", "iptv-org API") { Api.generate(null, cat, tokens) }
            }

            // Бесплатные ТВ-сервисы с каналами высокого качества
            if (country == null || cat != null) {
                add("Free-TV: общая подборка", "Free-TV (GitHub)") {
                    m3u("https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8", flt)
                }
                add("Pluto TV", "i.mjh.nz") { m3u("https://i.mjh.nz/PlutoTV/all.m3u8", flt) }
                add("Samsung TV Plus", "i.mjh.nz") { m3u("https://i.mjh.nz/SamsungTVPlus/all.m3u8", flt) }
                add("Plex", "i.mjh.nz") { m3u("https://i.mjh.nz/Plex/all.m3u8", flt) }
                add("Roku", "i.mjh.nz") { m3u("https://i.mjh.nz/Roku/all.m3u8", flt) }
                add("iptv-org: общий каталог", "iptv-org") { m3u("$base/index.m3u", flt) }
            }

            // Поиск по GitHub
            onProgress("Ищу плейлисты на GitHub…", 0.02f)
            val terms = listOfNotNull(
                enCountry[cc],
                cat?.let { enCat[it.id] },
                if (cat == null && country == null) tokens.joinToString(" ") else null
            ).joinToString(" ")
            val gh = withContext(Dispatchers.IO) {
                try {
                    discoverGithub(terms, flt)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
            }
            specs.addAll(gh)
        }

        val total = specs.size
        val done = AtomicInteger(0)
        onProgress("Проверяю источники: 0 из $total", 0.05f)

        val results = specs.map { spec ->
            async(Dispatchers.IO) {
                val r = try {
                    evaluate(spec)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
                val d = done.incrementAndGet()
                onProgress("Проверено источников: $d из $total", d / total.toFloat())
                r
            }
        }.awaitAll().flatten()

        val ranked = results
            .distinctBy { it.title }
            .sortedByDescending { score(it) }

        // 1) только заметно живые списки без дубликатов, 2) добираем до минимум 5
        val chosen = ArrayList<Found>()
        val skipped = ArrayList<Found>()
        for (f in ranked) {
            if (chosen.size >= 8) break
            if (f.percent >= 30 && chosen.none { overlap(it, f) > 0.85 }) chosen.add(f) else skipped.add(f)
        }
        for (f in skipped) {
            if (chosen.size >= 5) break
            chosen.add(f)
        }

        Outcome(chosen.sortedByDescending { score(it) }, cat?.id ?: "tv")
    }

    private fun score(f: Found): Double {
        val hdShare = if (f.channels.isEmpty()) 0.0 else f.hd * 100.0 / f.channels.size
        return f.percent + hdShare * 0.5 + minOf(f.channels.size, 500) / 25.0
    }

    private fun overlap(a: Found, b: Found): Double {
        val small = if (a.channels.size <= b.channels.size) a else b
        val big = if (small === a) b else a
        val set = big.channels.map { it.url }.toHashSet()
        if (small.channels.isEmpty()) return 0.0
        return small.channels.count { it.url in set }.toDouble() / small.channels.size
    }

    private suspend fun probeSample(list: List<Channel>, n: Int): Pair<Int, Int> = coroutineScope {
        val sample = list.shuffled().take(n)
        val alive = sample.map { c ->
            async(Dispatchers.IO) { probeGate.withPermit { Net.probe(c.url) } }
        }.awaitAll().count { it }
        sample.size to alive
    }

    /** Загружает источник, проверяет живость потоков и (если есть) отдельно выделяет срез 1080p+. */
    private suspend fun evaluate(spec: Spec): List<Found> = coroutineScope {
        val list = spec.load()?.distinctBy { it.url } ?: return@coroutineScope emptyList()
        if (list.size < 3) return@coroutineScope emptyList()
        val sorted = list.sortedByDescending { it.quality }
        val hd = sorted.filter { it.quality >= 1080 }

        val baseJob = async { probeSample(sorted, 12) }
        val hdJob = if (hd.size >= 3 && hd.size < sorted.size) async { probeSample(hd, 8) } else null

        val out = ArrayList<Found>()
        val (t, a) = baseJob.await()
        if (a > 0) out.add(Found(spec.title, spec.source, sorted, t, a))
        val hdRes = hdJob?.await()
        if (hdRes != null && hdRes.second > 0) {
            out.add(Found(spec.title + " · 1080p", spec.source, hd, hdRes.first, hdRes.second))
        }
        out
    }
}
