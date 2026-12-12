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
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

object Net {
    const val UA = "Mozilla/5.0 (Linux; Android 13) RinTV/1.0"

    val client: OkHttpClient = OkHttpClient.Builder()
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

    /** Блокирующая загрузка текста; вызывать только из фонового потока. */
    fun getText(url: String, maxBytes: Long = 12_000_000L): String? {
        return try {
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return null
                val body = r.body ?: return null
                readLimited(body.byteStream(), maxBytes)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Проверяет, что поток отдаёт данные (быстрая проба первых байт). */
    fun probe(url: String): Boolean {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Range", "bytes=0-2047")
                .build()
            probeClient.newCall(req).execute().use { r ->
                if (r.code != 200 && r.code != 206) return@use false
                val ct = r.header("Content-Type")?.lowercase() ?: ""
                if (ct.contains("text/html")) return@use false
                val stream = r.body?.byteStream() ?: return@use false
                val buf = ByteArray(2048)
                stream.read(buf) > 0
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
                out.add(Channel(n, line, logo, group))
                name = null
                logo = null
                group = null
            }
        }
        return out.distinctBy { it.url }
    }
}

/** Каталог каналов iptv-org: по нему строятся плейлисты под произвольный запрос. */
object Api {
    private val lock = Mutex()
    private var channels: JSONArray? = null
    private var streams: Map<String, String>? = null

    private suspend fun ensure() {
        lock.withLock {
            if (channels != null && streams != null) return
            val ch = Net.getText("https://iptv-org.github.io/api/channels.json", 60_000_000L)
                ?: throw IOException("Каталог каналов недоступен")
            val st = Net.getText("https://iptv-org.github.io/api/streams.json", 60_000_000L)
                ?: throw IOException("Каталог потоков недоступен")
            val chArr = JSONArray(ch)
            val stArr = JSONArray(st)
            val map = HashMap<String, String>()
            for (i in 0 until stArr.length()) {
                val s = stArr.optJSONObject(i) ?: continue
                if (s.isNull("channel")) continue
                if (!s.isNull("user_agent") || !s.isNull("referrer")) continue
                val url = s.optString("url", "")
                if (!url.startsWith("http")) continue
                val id = s.optString("channel", "")
                val old = map[id]
                if (old == null || (!old.contains(".m3u8") && url.contains(".m3u8"))) {
                    map[id] = url
                }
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
                val url = st[id] ?: continue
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
                out.add(Channel(o.optString("name", id), url, null, o.optString("country", "").ifBlank { null }))
                if (out.size >= 300) break
            }
            return out
        }

        var r = run(country)
        if (r.size < 3 && country != null) r = run(null)
        return r
    }
}

class Outcome(val found: List<Found>, val categoryId: String)

object Repository {
    private val probeGate = Semaphore(24)

    private class Spec(val title: String, val source: String, val load: suspend () -> List<Channel>?)

    private val stopWords = setOf(
        "каналы", "канал", "тв", "tv", "плейлист", "плейлисты", "найди", "хочу", "смотреть",
        "российские", "русские", "фильмы", "фильм", "для", "про", "все", "онлайн"
    )

    private fun loadM3u(url: String): List<Channel>? {
        val text = Net.getText(url) ?: return null
        return M3u.parse(text)
    }

    suspend fun search(query: String, onProgress: (String, Float) -> Unit): Outcome = coroutineScope {
        val q = query.trim()
        val lower = q.lowercase()
        val cat = Categories.detect(lower)
        var country = Countries.detect(lower)
        val cyrillic = lower.any { it in 'а'..'я' || it == 'ё' }
        if (country == null && cyrillic) country = Countries.byCode("ru")

        val tokens = lower.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 3 && it !in stopWords }

        val base = "https://iptv-org.github.io/iptv"
        val specs = ArrayList<Spec>()

        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val host = q.substringAfter("://").substringBefore('/')
            specs += Spec("Плейлист по ссылке ($host)", host) { loadM3u(q) }
        } else {
            if (cat == null) {
                val c = country
                if (c != null) {
                    specs += Spec("${c.title}: все каналы", "iptv-org") { loadM3u("$base/countries/${c.code}.m3u") }
                    specs += Spec("${c.title}: по языку", "iptv-org") { loadM3u("$base/languages/${c.lang}.m3u") }
                    if (c.code == "ru") {
                        specs += Spec("IPTVru: российские каналы", "smolnp (GitHub)") {
                            loadM3u("https://raw.githubusercontent.com/smolnp/IPTVru/master/IPTVru.m3u")
                        }
                    }
                }
                if (tokens.isNotEmpty() && !(cyrillic && tokens.all { Countries.detect(it) != null })) {
                    specs += Spec("Подборка по запросу «$q»", "iptv-org API") {
                        Api.generate(null, null, tokens)
                    }
                }
                specs += Spec("Free-TV: мировая подборка", "Free-TV (GitHub)") {
                    loadM3u("https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8")
                }
            } else {
                val slug = cat.slug
                if (slug != null) {
                    specs += Spec("${cat.title}: мировая подборка", "iptv-org") { loadM3u("$base/categories/$slug.m3u") }
                }
                val cc = country?.code
                specs += Spec("${cat.title}: подборка по каналам", "iptv-org API") {
                    Api.generate(cc, cat, tokens)
                }
                if (cc != null && slug != null) {
                    specs += Spec("${cat.title} (${country?.title ?: ""})", "iptv-org API") {
                        Api.generate(cc, cat, tokens)
                    }
                }
            }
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
                    null
                }
                val d = done.incrementAndGet()
                onProgress("Проверено источников: $d из $total", d / total.toFloat())
                r
            }
        }.awaitAll().filterNotNull()

        val ranked = results
            .distinctBy { it.title }
            .sortedByDescending { it.percent + minOf(it.channels.size, 400) / 8.0 }
            .take(5)

        Outcome(ranked, cat?.id ?: "tv")
    }

    private suspend fun evaluate(spec: Spec): Found? = coroutineScope {
        val channels = spec.load()?.distinctBy { it.url } ?: return@coroutineScope null
        if (channels.size < 3) return@coroutineScope null
        val sample = channels.shuffled(Random(1)).take(10)
        val alive = sample.map { c ->
            async(Dispatchers.IO) { probeGate.withPermit { Net.probe(c.url) } }
        }.awaitAll().count { it }
        if (alive == 0) return@coroutineScope null
        Found(spec.title, spec.source, channels, sample.size, alive)
    }
}
