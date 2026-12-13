package ru.rin.tv

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

class ExtPlayer(val id: String, val title: String, val pkg: String)

/** Сторонние плееры: Rin-TV отдаёт им адрес потока, а они сами воспроизводят. */
object ExternalPlayers {
    const val BUILTIN = "builtin"
    const val CHOOSER = "chooser"

    val known = listOf(
        ExtPlayer("vlc", "VLC", "org.videolan.vlc"),
        ExtPlayer("mx", "MX Player", "com.mxtech.videoplayer.ad"),
        ExtPlayer("mxpro", "MX Player Pro", "com.mxtech.videoplayer.pro"),
        ExtPlayer("mpv", "mpv", "is.xyz.mpv"),
        ExtPlayer("just", "Just Player", "com.brouken.player"),
        ExtPlayer("next", "Next Player", "dev.anilbeesetti.nextplayer"),
        ExtPlayer("nplayer", "nPlayer", "com.newin.nplayer.pro"),
        ExtPlayer("bs", "BSPlayer", "com.bsplayer.bspandroid.free"),
        ExtPlayer("kodi", "Kodi", "org.xbmc.kodi"),
        ExtPlayer("mpcbe", "MPC-BE", "com.mpcbe.player")
    )

    fun installed(ctx: Context, p: ExtPlayer): Boolean = try {
        ctx.packageManager.getPackageInfo(p.pkg, 0); true
    } catch (e: Exception) { false }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("rin_player", Context.MODE_PRIVATE)

    fun preferred(ctx: Context): String = try { prefs(ctx).getString("player", BUILTIN) ?: BUILTIN } catch (e: Exception) { BUILTIN }

    fun setPreferred(ctx: Context, id: String) {
        try { prefs(ctx).edit().putString("player", id).apply() } catch (e: Exception) {}
    }

    fun nameOf(id: String): String = when (id) {
        BUILTIN -> "Встроенный Rin-TV"
        CHOOSER -> "Выбор из списка Android"
        else -> known.firstOrNull { it.id == id }?.title ?: id
    }

    /** true — внешний плеер запущен. */
    fun launch(ctx: Context, id: String, url: String, title: String): Boolean {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), "video/*")
        i.putExtra("title", title)
        i.putExtra("android.intent.extra.TITLE", title)
        return try {
            if (id == CHOOSER) {
                val c = Intent.createChooser(i, "Открыть в плеере")
                ctx.startActivity(c)
            } else {
                val p = known.firstOrNull { it.id == id } ?: return false
                i.setPackage(p.pkg)
                ctx.startActivity(i)
            }
            AppLog.log("PLAYER", "Запущен внешний плеер: ${nameOf(id)}")
            true
        } catch (e: ActivityNotFoundException) {
            AppLog.log("PLAYER", "Внешний плеер ${nameOf(id)} не найден")
            Toast.makeText(ctx, "Плеер не установлен", Toast.LENGTH_SHORT).show()
            false
        } catch (e: Exception) {
            AppLog.log("PLAYER", "Не удалось запустить ${nameOf(id)}: ${e.message}")
            Toast.makeText(ctx, "Не удалось запустить плеер", Toast.LENGTH_SHORT).show()
            false
        }
    }
}
