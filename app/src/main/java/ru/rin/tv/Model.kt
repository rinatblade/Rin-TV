package ru.rin.tv

data class Channel(
    val name: String,
    val url: String,
    val logo: String?,
    val group: String?,
    val quality: Int = 0
)

data class InstalledPlaylist(
    val id: String,
    val title: String,
    val source: String,
    val categoryId: String,
    val count: Int
)

data class LoadedPlaylist(
    val meta: InstalledPlaylist,
    val channels: List<Channel>
)

/** Найденный и проверенный плейлист-кандидат. */
data class Found(
    val title: String,
    val source: String,
    val channels: List<Channel>,
    val tested: Int,
    val alive: Int
) {
    val percent: Int get() = if (tested == 0) 0 else alive * 100 / tested
    val hd: Int get() = channels.count { it.quality >= 1080 }
}

object Quality {
    private val px = Regex("(\\d{3,4})\\s*[pi]\\b")

    /** Высота картинки по названию канала (0 — неизвестно). */
    fun of(name: String): Int {
        val l = name.lowercase()
        px.find(l)?.let {
            val v = it.groupValues[1].toInt()
            if (v in 240..4320) return v
        }
        if (l.contains("4k") || l.contains("uhd") || l.contains("2160")) return 2160
        if (l.contains("fhd") || l.contains("full hd")) return 1080
        if (Regex("\\bhd\\b").containsMatchIn(l)) return 720
        return 0
    }
}

class Category(
    val id: String,
    val title: String,
    val slug: String?,
    val detectKeys: List<String>,
    val nameKeys: List<String>
)

object Categories {
    val all: List<Category> = listOf(
        Category("tv", "Каналы", null, emptyList(), emptyList()),
        Category("news", "Новости", "news", listOf("новост", "news"), emptyList()),
        Category("movies", "Фильмы", "movies", listOf("фильм", "кино", "movie", "film"), emptyList()),
        Category(
            "horror", "Ужасы", null,
            listOf("ужас", "хоррор", "horror", "страшн"),
            listOf("horror", "ужас", "хоррор", "scary", "fear", "thriller")
        ),
        Category(
            "action", "Боевики", null,
            listOf("боевик", "action", "экшн", "экшен"),
            listOf("action", "боевик", "экшн", "экшен", "fight", "combat")
        ),
        Category(
            "cartoons", "Мультфильмы", "animation",
            listOf("мульт", "cartoon", "anime", "аниме", "animation"),
            listOf("cartoon", "мульт", "anim", "аним", "nick", "disney", "карусель", "kids")
        ),
        Category("series", "Сериалы", "series", listOf("сериал", "series"), emptyList()),
        Category("kids", "Детям", "kids", listOf("детям", "детск", "дети", "kids", "children"), emptyList()),
        Category("sport", "Спорт", "sports", listOf("спорт", "sport", "футбол", "football", "хоккей"), emptyList()),
        Category("music", "Музыка", "music", listOf("музык", "music", "клип"), emptyList()),
        Category("docs", "Документальные", "documentary", listOf("документ", "documentary", "познава", "science"), emptyList()),
        Category("comedy", "Комедии", "comedy", listOf("комед", "comedy", "юмор"), emptyList()),
        Category("other", "Другое", null, emptyList(), emptyList())
    )

    private val detectOrder = listOf(
        "horror", "action", "cartoons", "series", "kids", "comedy",
        "news", "sport", "music", "docs", "movies"
    )

    fun byId(id: String): Category = all.firstOrNull { it.id == id } ?: all.first()

    /** Определяет раздел по тексту запроса (в нижнем регистре). */
    fun detect(lowerQuery: String): Category? {
        for (id in detectOrder) {
            val c = byId(id)
            if (c.detectKeys.any { lowerQuery.contains(it) }) return c
        }
        return null
    }
}

class Country(
    val code: String,
    val lang: String,
    val title: String,
    val words: List<String>
)

object Countries {
    val all: List<Country> = listOf(
        Country("ru", "rus", "Россия", listOf("росси", "russia", "русск")),
        Country("kz", "kaz", "Казахстан", listOf("казах", "kazakh")),
        Country("ua", "ukr", "Украина", listOf("украин", "ukrain")),
        Country("by", "bel", "Беларусь", listOf("беларус", "белорус", "belarus")),
        Country("us", "eng", "США", listOf("сша", "америк", "usa", "united states")),
        Country("gb", "eng", "Великобритания", listOf("британ", "англи", "england", "britain")),
        Country("de", "deu", "Германия", listOf("герман", "german")),
        Country("fr", "fra", "Франция", listOf("франц", "france", "french")),
        Country("it", "ita", "Италия", listOf("итали", "ital")),
        Country("es", "spa", "Испания", listOf("испан", "spain", "spanish")),
        Country("tr", "tur", "Турция", listOf("турц", "turk")),
        Country("pl", "pol", "Польша", listOf("польш", "polish", "poland")),
        Country("uz", "uzb", "Узбекистан", listOf("узбек")),
        Country("kg", "kir", "Кыргызстан", listOf("киргиз", "кыргыз")),
        Country("az", "aze", "Азербайджан", listOf("азербайдж")),
        Country("am", "hye", "Армения", listOf("армен")),
        Country("ge", "kat", "Грузия", listOf("грузи")),
        Country("md", "ron", "Молдова", listOf("молдав")),
        Country("lv", "lav", "Латвия", listOf("латви")),
        Country("lt", "lit", "Литва", listOf("литв")),
        Country("ee", "est", "Эстония", listOf("эстон"))
    )

    fun byCode(code: String): Country? = all.firstOrNull { it.code == code }

    fun detect(lowerQuery: String): Country? =
        all.firstOrNull { c -> c.words.any { lowerQuery.contains(it) } }
}

/** Канал вместе с определённой автоматически категорией. */
data class Entry(val channel: Channel, val catId: String, val playlist: String)

/**
 * Объединяет ВСЕ установленные плейлисты в один список и сам раскладывает каналы по категориям
 * (по названию канала и group-title; если не распознано — берётся категория, с которой плейлист установлен).
 */
fun buildEntries(lists: List<LoadedPlaylist>): List<Entry> {
    val seen = HashSet<String>()
    val out = ArrayList<Entry>()
    for (pl in lists) {
        for (ch in pl.channels) {
            if (!seen.add(ch.url)) continue
            val text = ((ch.group ?: "") + " " + ch.name).lowercase()
            val cat = Categories.detect(text)?.id ?: pl.meta.categoryId
            out.add(Entry(ch, cat, pl.meta.title))
        }
    }
    return out
}
