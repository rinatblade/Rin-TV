package ru.rin.tv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

object Trackers {
    val list = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "http://tracker.opentrackr.org:1337/announce",
        "udp://open.tracker.cl:1337/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://open.stealth.si:80/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "udp://tracker.moeking.me:6969/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://opentracker.i2p.rocks:6969/announce",
        "udp://p4p.arenabg.com:1337/announce",
        "udp://tracker.tiny-vps.com:6969/announce",
        "https://tracker.tamersunion.org:443/announce",
        "http://tracker.bt4g.com:2095/announce",
        // российские (RuTracker) трекеры: их раздачи доступны по http
        "http://bt.t-ru.org/ann?magnet",
        "http://bt2.t-ru.org/ann?magnet",
        "http://bt3.t-ru.org/ann?magnet",
        "http://bt4.t-ru.org/ann?magnet"
    )
}

data class TorrentResult(
    val title: String,
    val site: String,
    val seeders: Int,
    val sizeText: String,
    val hash: String,
    val quality: Int,
    val tags: List<String>
) {
    fun magnet(): String {
        val dn = URLEncoder.encode(title, "UTF-8")
        val tr = Trackers.list.joinToString("") { "&tr=" + URLEncoder.encode(it, "UTF-8") }
        return "magnet:?xt=urn:btih:$hash&dn=$dn$tr"
    }
}

class SiteStatus(val site: String, val count: Int?)

class MovieOutcome(val results: List<TorrentResult>, val sites: List<SiteStatus>)

object TorrentSearch {
    private val tagKeys = listOf(
        "BluRay" to listOf("bluray", "blu-ray", "bdremux", "remux"),
        "BDRip" to listOf("bdrip", "brrip"),
        "WEB-DL" to listOf("web-dl", "webdl"),
        "WEBRip" to listOf("webrip", "web-rip"),
        "HDRip" to listOf("hdrip"),
        "DVDRip" to listOf("dvdrip", "dvd-rip", "dvd5", "dvd9"),
        "HDTV" to listOf("hdtv", "tvrip", "satrip"),
        "HEVC x265" to listOf("x265", "hevc", "h.265", "h265"),
        "x264" to listOf("x264", "h.264", "h264", "avc"),
        "HDR" to listOf("hdr"),
        "Dolby Vision" to listOf("dolby vision", " dv "),
        "10-bit" to listOf("10bit", "10-bit"),
        "Дубляж" to listOf("дубляж", "dub", "dubbed"),
        "Озвучка" to listOf("mvo", "dvo", "avo", "многоголос", "двухголос", "одноголос"),
        "Рус. субтитры" to listOf("rus sub", "rusub", "subs"),
        "3D" to listOf("3d")
    )
    private val camRe = Regex("\\b(cam|camrip|hdcam|ts|telesync|hdts|tc|telecine)\\b", RegexOption.IGNORE_CASE)

    fun tagsOf(title: String): List<String> {
        val l = " " + title.lowercase(Locale.ROOT) + " "
        val out = ArrayList<String>()
        if (camRe.containsMatchIn(title)) out.add("⚠ экранка (CAM/TS)")
        for ((label, keys) in tagKeys) if (keys.any { l.contains(it) }) out.add(label)
        return out
    }

    private fun unescape(s: String) = s
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&#039;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&#160;", " ")
        .replace(Regex("<[^>]+>"), "").trim()

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", bytes / (1024.0 * 1024))
        else -> "$bytes B"
    }

    private fun make(title: String, site: String, seeds: Int, size: String, hash: String): TorrentResult {
        val clean = unescape(title)
        return TorrentResult(clean, site, seeds, size, hash.lowercase(Locale.ROOT), Quality.of(clean), tagsOf(clean))
    }

    private fun firstOk(urls: List<String>): String? {
        for (u in urls) {
            val t = Net.getText(u, 6_000_000L)
            if (!t.isNullOrBlank()) return t
        }
        return null
    }

    private fun base32ToHex(s: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var bits = 0L
        var count = 0
        val sb = StringBuilder()
        for (ch in s.uppercase(Locale.ROOT)) {
            val v = alphabet.indexOf(ch)
            if (v < 0) return null
            bits = (bits shl 5) or v.toLong()
            count += 5
            if (count >= 8) {
                count -= 8
                sb.append(String.format("%02x", (bits shr count) and 0xFF))
            }
        }
        return sb.toString().takeIf { it.length == 40 }
    }

    // ---------------------------------------------------------------- YTS

    private fun yts(q: String, enc: String): List<TorrentResult>? {
        val path = "/api/v2/list_movies.json?query_term=$enc&limit=20&sort_by=seeds"
        val json = firstOk(
            listOf("https://yts.mx$path", "https://movies-api.accel.li$path", "https://yts.lt$path", "https://yts.am$path")
        ) ?: return null
        val movies = JSONObject(json).optJSONObject("data")?.optJSONArray("movies") ?: return emptyList()
        val out = ArrayList<TorrentResult>()
        for (i in 0 until movies.length()) {
            val m = movies.optJSONObject(i) ?: continue
            val name = m.optString("title_long", m.optString("title"))
            val ts = m.optJSONArray("torrents") ?: continue
            for (k in 0 until ts.length()) {
                val t = ts.optJSONObject(k) ?: continue
                val hash = t.optString("hash")
                if (hash.isBlank()) continue
                val quality = t.optString("quality")
                val type = t.optString("type")
                val codec = t.optString("video_codec")
                val title = "$name [$quality ${type.uppercase(Locale.ROOT)} $codec]".replace("  ", " ")
                val r = make(title, "YTS", t.optInt("seeds"), t.optString("size"), hash)
                val qh = Quality.of(quality).let { if (it == 0 && quality.contains("2160")) 2160 else it }
                out.add(r.copy(quality = if (qh > 0) qh else r.quality))
            }
        }
        return out
    }

    // ---------------------------------------------------------------- The Pirate Bay (apibay)

    private fun apibay(q: String, enc: String): List<TorrentResult>? {
        val json = firstOk(listOf("https://apibay.org/q.php?q=$enc&cat=200")) ?: return null
        val arr = JSONArray(json)
        val out = ArrayList<TorrentResult>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val hash = o.optString("info_hash")
            if (hash.isBlank() || hash.all { it == '0' }) continue
            out.add(
                make(
                    o.optString("name"), "The Pirate Bay", o.optString("seeders", "0").toIntOrNull() ?: 0,
                    fmtSize(o.optString("size", "0").toLongOrNull() ?: 0L), hash
                )
            )
        }
        return out
    }

    // ---------------------------------------------------------------- Rutor

    private fun rutor(q: String, enc: String): List<TorrentResult>? {
        val e = enc.replace("+", "%20")
        val rowRe = Regex("<tr class=\"(?:gai|tum)\">(.*?)</tr>", RegexOption.DOT_MATCHES_ALL)
        val magnetRe = Regex("magnet:\\?xt=urn:btih:([0-9A-Za-z]{32,40})")
        val titleRe = Regex("<a href=\"/torrent/\\d+/[^\"]*\">(.*?)</a>", RegexOption.DOT_MATCHES_ALL)
        val sizeRe = Regex("<td align=\"right\">([^<]*(?:GB|MB|KB|TB|ГБ|МБ|КБ|ТБ)[^<]*)</td>")
        val seedRe = Regex("class=\"green\"[^>]*>(?:<[^>]+>|&nbsp;|\\s)*(\\d+)")
        val out = ArrayList<TorrentResult>()
        var any = false
        for (page in 0..1) {
            val tail = "/search/$page/0/000/0/$e"
            val html = firstOk(
                listOf("http://rutor.info$tail", "http://rutor.is$tail", "https://rutor.info$tail", "https://rutor.is$tail")
            )
            if (html == null) {
                AppLog.log("SEARCH", "Rutor: страница $page недоступна")
                continue
            }
            any = true
            var n = 0
            for (m in rowRe.findAll(html)) {
                val row = m.groupValues[1]
                var hash = magnetRe.find(row)?.groupValues?.get(1) ?: continue
                if (hash.length == 32) hash = base32ToHex(hash) ?: continue
                val title = titleRe.find(row)?.groupValues?.get(1) ?: continue
                val size = unescape(sizeRe.find(row)?.groupValues?.get(1) ?: "")
                val seeds = seedRe.find(row)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                out.add(make(title, "Rutor", seeds, size, hash))
                n++
            }
            AppLog.log("SEARCH", "Rutor: страница $page, строк разобрано $n (html ${html.length} симв.)")
            if (n < 50) break
        }
        return if (any) out else null
    }

    // ---------------------------------------------------------------- BTDigg (поиск по DHT, много русских раздач)

    private fun btdig(q: String, enc: String): List<TorrentResult>? {
        val html = firstOk(listOf("https://btdig.com/search?q=$enc&order=0")) ?: return null
        val magnetRe = Regex("magnet:\\?xt=urn:btih:([0-9a-fA-F]{40})")
        val nameRe = Regex("class=\"torrent_name\"[^>]*>\\s*<a[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL)
        val sizeRe = Regex("class=\"torrent_size\"[^>]*>(.*?)</span>", RegexOption.DOT_MATCHES_ALL)
        val out = ArrayList<TorrentResult>()
        for (blk in html.split("class=\"one_result\"").drop(1)) {
            val hash = magnetRe.find(blk)?.groupValues?.get(1) ?: continue
            val name = nameRe.find(blk)?.groupValues?.get(1) ?: continue
            val size = unescape(sizeRe.find(blk)?.groupValues?.get(1) ?: "")
            // у DHT-поиска число сидов неизвестно: -1
            out.add(make(name, "BTDigg (DHT)", -1, size, hash))
        }
        return out
    }

    // ---------------------------------------------------------------- Jackett / Prowlarr (RuTracker, Kinozal, NNM-Club...)

    private fun torznab(q: String, enc: String): List<TorrentResult>? {
        val base = Sources.torznabUrl.trim()
        val key = Sources.torznabKey.trim()
        if (base.isEmpty()) return null
        val url = if (base.contains("/api")) {
            base + (if (base.contains("?")) "&" else "?") + "t=search&q=$enc" +
                (if (key.isNotEmpty() && !base.contains("apikey=")) "&apikey=$key" else "")
        } else {
            base.trimEnd('/') + "/api/v2.0/indexers/all/results/torznab/api?apikey=$key&t=search&q=$enc"
        }
        val xml = Net.getText(url, 10_000_000L) ?: return null
        val itemRe = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
        val out = ArrayList<TorrentResult>()
        for (m in itemRe.findAll(xml)) {
            val item = m.groupValues[1]
            val title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL).find(item)?.groupValues?.get(1) ?: continue
            fun attr(name: String) = Regex("name=\"$name\"\\s+value=\"([^\"]*)\"").find(item)?.groupValues?.get(1)
            var hash = attr("infohash")
            if (hash.isNullOrBlank()) {
                val mag = attr("magneturl") ?: Regex("url=\"(magnet:[^\"]+)\"").find(item)?.groupValues?.get(1)
                hash = mag?.let { Regex("btih:([0-9A-Za-z]{32,40})").find(unescape(it))?.groupValues?.get(1) }
            }
            if (hash == null) continue
            if (hash.length == 32) hash = base32ToHex(hash) ?: continue
            if (hash.length != 40) continue
            val seeds = attr("seeders")?.toIntOrNull() ?: 0
            val size = Regex("<size>(\\d+)</size>").find(item)?.groupValues?.get(1)?.toLongOrNull()?.let { fmtSize(it) } ?: ""
            val indexer = Regex("<jackettindexer[^>]*>(.*?)</jackettindexer>").find(item)?.groupValues?.get(1)?.let { unescape(it) }
            val site = "Jackett" + (if (!indexer.isNullOrBlank()) " · $indexer" else "")
            out.add(make(title.removePrefix("<![CDATA[").removeSuffix("]]>"), site, seeds, size, hash))
        }
        return out
    }

    // ---------------------------------------------------------------- Nyaa (аниме)

    private fun nyaa(q: String, enc: String): List<TorrentResult>? {
        val xml = firstOk(listOf("https://nyaa.si/?page=rss&q=$enc&c=0_0&f=0&s=seeders&o=desc")) ?: return null
        val itemRe = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
        val out = ArrayList<TorrentResult>()
        for (m in itemRe.findAll(xml)) {
            val it = m.groupValues[1]
            val title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL).find(it)?.groupValues?.get(1) ?: continue
            val hash = Regex("<nyaa:infoHash>([0-9a-fA-F]{40})</nyaa:infoHash>").find(it)?.groupValues?.get(1) ?: continue
            val seeds = Regex("<nyaa:seeders>(\\d+)</nyaa:seeders>").find(it)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val size = Regex("<nyaa:size>(.*?)</nyaa:size>").find(it)?.groupValues?.get(1) ?: ""
            out.add(make(title.removePrefix("<![CDATA[").removeSuffix("]]>"), "Nyaa", seeds, size, hash))
        }
        return out
    }

    suspend fun search(query: String): MovieOutcome = coroutineScope {
        val q = query.trim()
        val enc = URLEncoder.encode(q, "UTF-8")
        val sources = ArrayList<Pair<String, () -> List<TorrentResult>?>>()
        sources.add("YTS" to { yts(q, enc) })
        sources.add("The Pirate Bay" to { apibay(q, enc) })
        sources.add("Rutor" to { rutor(q, enc) })
        sources.add("BTDigg" to { btdig(q, enc) })
        sources.add("Nyaa" to { nyaa(q, enc) })
        if (Sources.torznabUrl.isNotBlank()) sources.add("Jackett" to { torznab(q, enc) })

        AppLog.log("SEARCH", "Фильм: «$q», источников: ${sources.size}, прокси: ${ProxyManager.status.value}")
        val parts = sources.map { (name, f) ->
            async(Dispatchers.IO) {
                val t0 = System.currentTimeMillis()
                val r = try {
                    f()
                } catch (e: Exception) {
                    AppLog.log("SEARCH", "$name: сбой разбора: ${e.javaClass.simpleName} ${e.message?.take(100) ?: ""}")
                    null
                }
                AppLog.log("SEARCH", "$name: ${r?.size?.toString() ?: "недоступен"} за ${System.currentTimeMillis() - t0} мс")
                name to r
            }
        }.awaitAll()

        val sites = parts.map { SiteStatus(it.first, it.second?.size) }
        val all = parts.flatMap { it.second ?: emptyList() }
            .filter { it.hash.length == 40 && it.seeders != 0 }
            .distinctBy { it.hash }
            .sortedWith(
                compareByDescending<TorrentResult> { maxOf(it.seeders, 0).coerceAtMost(500) / 50 }
                    .thenByDescending { it.quality }
                    .thenByDescending { it.seeders }
            )
        AppLog.log("SEARCH", "Итого раздач: ${all.size}")
        MovieOutcome(all, sites)
    }
}
