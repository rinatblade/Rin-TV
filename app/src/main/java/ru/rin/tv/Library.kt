package ru.rin.tv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Хранилище установленных плейлистов (файлы во внутренней памяти приложения). */
class Library(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("rintv_lib", Context.MODE_PRIVATE)

    private fun file(id: String) = File(ctx.filesDir, "pl_$id.json")

    fun loadAll(): List<LoadedPlaylist> {
        val out = ArrayList<LoadedPlaylist>()
        try {
            val index = JSONArray(prefs.getString("index", "[]"))
            for (i in 0 until index.length()) {
                val m = index.getJSONObject(i)
                val meta = InstalledPlaylist(
                    m.getString("id"),
                    m.getString("title"),
                    m.optString("source", ""),
                    m.optString("cat", "tv"),
                    m.optInt("count", 0)
                )
                val f = file(meta.id)
                if (!f.exists()) continue
                val arr = JSONArray(f.readText())
                val list = ArrayList<Channel>(arr.length())
                for (k in 0 until arr.length()) {
                    val o = arr.getJSONObject(k)
                    list.add(
                        Channel(
                            o.getString("n"),
                            o.getString("u"),
                            if (o.isNull("l")) null else o.optString("l"),
                            if (o.isNull("g")) null else o.optString("g"),
                            o.optInt("q", 0)
                        )
                    )
                }
                out.add(LoadedPlaylist(meta, list))
            }
        } catch (e: Exception) {
            // повреждённые данные пропускаем
        }
        return out
    }

    private fun writeIndex(items: List<InstalledPlaylist>) {
        val arr = JSONArray()
        for (m in items) {
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("title", m.title)
                    .put("source", m.source)
                    .put("cat", m.categoryId)
                    .put("count", m.count)
            )
        }
        prefs.edit().putString("index", arr.toString()).apply()
    }

    fun saveAll(all: List<LoadedPlaylist>, changed: LoadedPlaylist?) {
        if (changed != null) {
            val arr = JSONArray()
            for (c in changed.channels) {
                arr.put(
                    JSONObject()
                        .put("n", c.name)
                        .put("u", c.url)
                        .put("l", c.logo ?: JSONObject.NULL)
                        .put("g", c.group ?: JSONObject.NULL)
                        .put("q", c.quality)
                )
            }
            file(changed.meta.id).writeText(arr.toString())
        }
        writeIndex(all.map { it.meta })
    }

    fun deleteFile(id: String) {
        file(id).delete()
    }
}
